package dev.wearable.phone

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.StatFs
import dev.wearable.protocol.BleProtocol
import dev.wearable.protocol.SessionMetadata
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal class PhoneQueueStore(context: Context, private val maxBytes: Long = MAX_BYTES) {
    companion object {
        const val MAX_BYTES = 500L * 1024 * 1024
        private const val MAX_ARCHIVE_BYTES = 16 * 1024 * 1024
    }

    private val root = File(context.filesDir, "pending-audio").apply { mkdirs() }
    private val database = QueueDatabase(context)

    sealed interface StoreResult {
        data object Stored : StoreResult
        data object AlreadyStored : StoreResult
    }

    fun put(sessionId: UUID, index: Int, durationMs: Int, bytes: ByteArray, expectedHash: ByteArray): StoreResult {
        require(index in 0..0xffff && durationMs in 1..10_000 && bytes.isNotEmpty() && bytes.size <= BleProtocol.MAX_SEGMENT_BYTES)
        require(expectedHash.size == 32 && sha256(bytes).contentEquals(expectedHash)) { "Segment hash mismatch" }
        val expectedHex = expectedHash.toHex()
        database.find(sessionId, index)?.let { existing ->
            require(existing.hash == expectedHex && (existing.durationMs == 0 || existing.durationMs == durationMs)) {
                "Segment identity conflict"
            }
            val storedFile = File(File(root, sessionId.toString()), existing.fileName)
            require(storedFile.isFile && storedFile.length() == bytes.size.toLong() &&
                sha256(storedFile).contentEquals(expectedHash)) { "Stored segment missing or corrupt" }
            if (existing.durationMs == 0) database.setDuration(sessionId, index, durationMs)
            return StoreResult.AlreadyStored
        }
        val used = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val available = StatFs(root.path).availableBytes
        require(used + bytes.size <= maxBytes && available > bytes.size) { "Phone queue full" }

        val directory = File(root, sessionId.toString()).apply { mkdirs() }
        val finalFile = File(directory, "%06d.ogg".format(index))
        if (finalFile.exists()) {
            require(sha256(finalFile).toHex() == expectedHex) { "Segment identity conflict" }
            database.insert(sessionId, index, durationMs, expectedHex, finalFile.length(), finalFile.name)
            return StoreResult.AlreadyStored
        }
        val staged = File(directory, "%06d.tmp".format(index))
        FileOutputStream(staged).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        Files.move(staged.toPath(), finalFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
        database.insert(sessionId, index, durationMs, expectedHex, finalFile.length(), finalFile.name)
        return StoreResult.Stored
    }

    fun reconcile(): Int {
        root.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.forEach(File::delete)
        var valid = 0
        database.all().forEach { entry ->
            val file = File(File(root, entry.sessionId), entry.fileName)
            if (!file.isFile || sha256(file).toHex() != entry.hash) {
                database.delete(entry.sessionId, entry.index)
            } else {
                valid++
            }
        }
        return valid
    }

    fun finish(finished: SessionMetadata.Finished): Boolean {
        val entries = database.forSession(finished.sessionId)
        if (finished.segmentCount !in 1..180 || entries.size != finished.segmentCount) return false
        val directory = File(root, finished.sessionId.toString())
        val segments = JSONArray()
        entries.forEachIndexed { position, entry ->
            val file = File(directory, "%06d.ogg".format(position))
            if (entry.index != position || entry.durationMs !in 1..10_000 ||
                entry.fileName != file.name || !file.isFile || sha256(file).toHex() != entry.hash
            ) return false
            segments.put(JSONObject()
                .put("index", position)
                .put("file", file.name)
                .put("start_ms", position * 10_000L)
                .put("duration_ms", entry.durationMs)
                .put("sha256", entry.hash))
        }
        val manifest = JSONObject()
            .put("version", 1)
            .put("session_id", finished.sessionId.toString())
            .put("incomplete", finished.incomplete)
            .put("segments", segments)
        val staged = File(directory, "manifest.json.tmp")
        FileOutputStream(staged).use { output ->
            output.write(manifest.toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        Files.move(staged.toPath(), File(directory, "manifest.json").toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return true
    }

    fun archive(sessionId: UUID): ByteArray {
        val directory = File(root, sessionId.toString())
        val manifestFile = File(directory, "manifest.json")
        require(manifestFile.isFile) { "Session is not ready" }
        val manifest = JSONObject(manifestFile.readText())
        require(manifest.getString("session_id") == sessionId.toString())
        val segments = manifest.getJSONArray("segments")
        require(finish(SessionMetadata.Finished(sessionId, manifest.getBoolean("incomplete"), segments.length()))) {
            "Session files are incomplete"
        }
        val verifiedManifest = manifestFile.readBytes()
        val entries = database.forSession(sessionId)
        require(entries.size == segments.length() && verifiedManifest.size < MAX_ARCHIVE_BYTES)
        val result = ByteArrayOutputStream()
        ZipOutputStream(result).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(verifiedManifest)
            zip.closeEntry()
            var expandedBytes = verifiedManifest.size.toLong()
            entries.forEach { entry ->
                val file = File(directory, entry.fileName)
                expandedBytes += file.length()
                require(expandedBytes <= MAX_ARCHIVE_BYTES && file.length() <= BleProtocol.MAX_SEGMENT_BYTES) {
                    "Session exceeds archive limit"
                }
                val bytes = file.readBytes()
                require(sha256(bytes).toHex() == entry.hash) { "Segment changed during packaging" }
                zip.putNextEntry(ZipEntry(entry.fileName))
                zip.write(bytes)
                zip.closeEntry()
                require(result.size() <= MAX_ARCHIVE_BYTES) { "Archive exceeds 16 MiB" }
            }
        }
        require(result.size() <= MAX_ARCHIVE_BYTES) { "Archive exceeds 16 MiB" }
        return result.toByteArray()
    }

    fun saveTranscript(sessionId: UUID, transcript: String, incomplete: Boolean) {
        require(transcript.isNotBlank() && transcript.length <= 1_000_000) { "Invalid transcript" }
        require(File(root, "$sessionId/manifest.json").isFile) { "Session is not ready" }
        database.saveTranscript(sessionId, transcript, incomplete)
    }

    fun transcript(sessionId: UUID): String? = database.transcript(sessionId)

    fun transcriptIncomplete(sessionId: UUID): Boolean? = database.transcriptIncomplete(sessionId)

    /** Stores the server's enrichment state; [enrichment] is the JSON object or null. */
    fun saveEnrichment(sessionId: UUID, status: String, enrichment: String?) {
        require(enrichment == null || enrichment.length <= 1_000_000) { "Enrichment too large" }
        database.saveEnrichment(sessionId, status, enrichment)
    }

    /** (status, JSON) for a saved transcript, or null when there is no transcript yet. */
    fun enrichment(sessionId: UUID): Pair<String?, String?>? = database.enrichment(sessionId)

    fun markAcknowledged(sessionId: UUID) = database.markAcknowledged(sessionId)

    fun isReleased(sessionId: UUID): Boolean = database.isAcknowledged(sessionId)

    /** Deletes session audio once the server has the transcript; the manifest stays as the session record. */
    fun releaseAudio(sessionId: UUID) {
        require(database.isAcknowledged(sessionId)) { "Transcript not acknowledged" }
        File(root, sessionId.toString()).listFiles()?.filter { it.name.endsWith(".ogg") || it.name.endsWith(".tmp") }
            ?.forEach { check(it.delete() || !it.exists()) }
        database.deleteSegments(sessionId)
    }

    fun releaseAcknowledgedAudio() = readySessions().filter { database.isAcknowledged(it) }.forEach(::releaseAudio)

    fun deleteTranscript(sessionId: UUID) {
        require(database.isAcknowledged(sessionId)) { "Audio still pending" }
        releaseAudio(sessionId)
        File(root, sessionId.toString()).deleteRecursively()
        database.deleteTranscript(sessionId)
    }

    fun deleteSession(sessionId: UUID) {
        File(root, sessionId.toString()).deleteRecursively()
        database.deleteSegments(sessionId)
        database.deleteTranscript(sessionId)
    }

    fun deleteAllSessions() {
        readySessions().forEach(::deleteSession)
    }

    fun unnotifiedTranscripts(): List<UUID> = database.unnotifiedTranscripts()

    fun markWatchNotified(sessionId: UUID) = database.markWatchNotified(sessionId)

    fun pendingSync(): List<UUID> = readySessions().filterNot { database.isAcknowledged(it) }

    /**
     * Local start of the recording as ISO 8601 with offset, for `X-Recorded-At` (ADR 0046): the
     * manifest arrives right after the watch stops, so its time minus the audio length is the start.
     */
    fun recordedAt(sessionId: UUID): String? {
        val manifest = File(root, "$sessionId/manifest.json")
        if (!manifest.isFile) return null
        val duration = runCatching {
            val segments = JSONObject(manifest.readText()).getJSONArray("segments")
            (0 until segments.length()).sumOf { segments.getJSONObject(it).optLong("duration_ms", 0L) }
        }.getOrDefault(0L)
        val start = java.time.Instant.ofEpochMilli(manifest.lastModified() - duration)
        return java.time.OffsetDateTime.ofInstant(start, java.time.ZoneId.systemDefault())
            .truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()
    }

    fun readySessions(): List<UUID> = root.listFiles()?.filter { it.isDirectory && File(it, "manifest.json").isFile }
        ?.mapNotNull { runCatching { UUID.fromString(it.name) }.getOrNull() }
        ?.sortedBy { it.toString() }.orEmpty()

    fun close() = database.close()

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun sha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(8_192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private data class Entry(val sessionId: String, val index: Int, val durationMs: Int, val hash: String, val fileName: String)

    private class QueueDatabase(context: Context) : SQLiteOpenHelper(context, "pending-audio.db", null, 6) {
        override fun onCreate(database: SQLiteDatabase) {
            database.execSQL(
                "CREATE TABLE segments(session_id TEXT NOT NULL, segment_index INTEGER NOT NULL, hash TEXT NOT NULL, size INTEGER NOT NULL, file_name TEXT NOT NULL, duration_ms INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(session_id, segment_index))",
            )
            database.execSQL("CREATE TABLE transcripts(session_id TEXT PRIMARY KEY, result TEXT NOT NULL, incomplete INTEGER NOT NULL, acknowledged INTEGER NOT NULL DEFAULT 0, watch_notified INTEGER NOT NULL DEFAULT 0, enrichment_status TEXT, enrichment TEXT)")
        }

        override fun onUpgrade(database: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) database.execSQL("ALTER TABLE segments ADD COLUMN duration_ms INTEGER NOT NULL DEFAULT 0")
            if (oldVersion < 3) database.execSQL("CREATE TABLE transcripts(session_id TEXT PRIMARY KEY, result TEXT NOT NULL, incomplete INTEGER NOT NULL)")
            if (oldVersion < 4) database.execSQL("ALTER TABLE transcripts ADD COLUMN acknowledged INTEGER NOT NULL DEFAULT 0")
            if (oldVersion < 5) database.execSQL("ALTER TABLE transcripts ADD COLUMN watch_notified INTEGER NOT NULL DEFAULT 0")
            if (oldVersion < 6) {
                // NULL status = saved before enrichment existed; treated as final.
                database.execSQL("ALTER TABLE transcripts ADD COLUMN enrichment_status TEXT")
                database.execSQL("ALTER TABLE transcripts ADD COLUMN enrichment TEXT")
            }
        }

        fun find(sessionId: UUID, index: Int): Entry? = readableDatabase.query(
            "segments", arrayOf("hash", "file_name", "duration_ms"), "session_id = ? AND segment_index = ?",
            arrayOf(sessionId.toString(), index.toString()), null, null, null,
        ).use { cursor ->
            if (!cursor.moveToFirst()) null else Entry(sessionId.toString(), index, cursor.getInt(2), cursor.getString(0), cursor.getString(1))
        }

        fun insert(sessionId: UUID, index: Int, durationMs: Int, hash: String, size: Long, fileName: String) {
            writableDatabase.insertOrThrow(
                "segments", null, ContentValues().apply {
                    put("session_id", sessionId.toString())
                    put("segment_index", index)
                    put("hash", hash)
                    put("size", size)
                    put("file_name", fileName)
                    put("duration_ms", durationMs)
                },
            )
        }

        fun setDuration(sessionId: UUID, index: Int, durationMs: Int) {
            check(writableDatabase.update("segments", ContentValues().apply { put("duration_ms", durationMs) },
                "session_id = ? AND segment_index = ?", arrayOf(sessionId.toString(), index.toString())) == 1)
        }

        fun all(): List<Entry> = readableDatabase.query(
            "segments", arrayOf("session_id", "segment_index", "hash", "file_name", "duration_ms"), null, null, null, null, null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(Entry(cursor.getString(0), cursor.getInt(1), cursor.getInt(4), cursor.getString(2), cursor.getString(3)))
            }
        }

        fun forSession(sessionId: UUID): List<Entry> = readableDatabase.query(
            "segments", arrayOf("session_id", "segment_index", "hash", "file_name", "duration_ms"),
            "session_id = ?", arrayOf(sessionId.toString()), null, null, "segment_index ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(Entry(cursor.getString(0), cursor.getInt(1), cursor.getInt(4), cursor.getString(2), cursor.getString(3)))
            }
        }

        fun delete(sessionId: String, index: Int) {
            writableDatabase.delete("segments", "session_id = ? AND segment_index = ?", arrayOf(sessionId, index.toString()))
        }

        fun saveTranscript(sessionId: UUID, transcript: String, incomplete: Boolean) {
            writableDatabase.insertWithOnConflict("transcripts", null, ContentValues().apply {
                put("session_id", sessionId.toString())
                put("result", transcript)
                put("incomplete", if (incomplete) 1 else 0)
            }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) }
        }

        fun transcript(sessionId: UUID): String? = readableDatabase.query("transcripts", arrayOf("result"),
            "session_id = ?", arrayOf(sessionId.toString()), null, null, null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

        fun transcriptIncomplete(sessionId: UUID): Boolean? = readableDatabase.query("transcripts", arrayOf("incomplete"),
            "session_id = ?", arrayOf(sessionId.toString()), null, null, null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) != 0 else null
        }

        fun saveEnrichment(sessionId: UUID, status: String, enrichment: String?) {
            check(writableDatabase.update("transcripts", ContentValues().apply {
                put("enrichment_status", status)
                put("enrichment", enrichment)
            }, "session_id = ?", arrayOf(sessionId.toString())) == 1)
        }

        fun enrichment(sessionId: UUID): Pair<String?, String?>? = readableDatabase.query("transcripts",
            arrayOf("enrichment_status", "enrichment"), "session_id = ?", arrayOf(sessionId.toString()),
            null, null, null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) to cursor.getString(1) else null
        }

        fun markAcknowledged(sessionId: UUID) {
            check(writableDatabase.update("transcripts", ContentValues().apply { put("acknowledged", 1) },
                "session_id = ?", arrayOf(sessionId.toString())) == 1)
        }

        fun isAcknowledged(sessionId: UUID): Boolean = readableDatabase.query("transcripts", arrayOf("acknowledged"),
            "session_id = ?", arrayOf(sessionId.toString()), null, null, null).use { cursor ->
            cursor.moveToFirst() && cursor.getInt(0) != 0
        }

        fun deleteSegments(sessionId: UUID) {
            writableDatabase.delete("segments", "session_id = ?", arrayOf(sessionId.toString()))
        }

        fun deleteTranscript(sessionId: UUID) {
            writableDatabase.delete("transcripts", "session_id = ?", arrayOf(sessionId.toString()))
        }

        fun unnotifiedTranscripts(): List<UUID> = readableDatabase.query("transcripts", arrayOf("session_id"),
            "watch_notified = 0", null, null, null, null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(UUID.fromString(cursor.getString(0))) }
        }

        fun markWatchNotified(sessionId: UUID) {
            writableDatabase.update("transcripts", ContentValues().apply { put("watch_notified", 1) },
                "session_id = ?", arrayOf(sessionId.toString()))
        }
    }
}