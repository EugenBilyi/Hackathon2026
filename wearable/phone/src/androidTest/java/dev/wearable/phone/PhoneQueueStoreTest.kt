package dev.wearable.phone

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.database.sqlite.SQLiteDatabase
import dev.wearable.protocol.BleProtocol
import dev.wearable.protocol.SessionMetadata
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

@RunWith(AndroidJUnit4::class)
class PhoneQueueStoreTest {
    @Test
    fun storesSegmentOnceAndReconcilesIt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.createDeviceProtectedStorageContext()
        context.deleteDatabase("pending-audio.db")
        context.getDatabasePath("pending-audio.db").parentFile?.mkdirs()
        File(context.filesDir, "pending-audio").deleteRecursively()
        val store = PhoneQueueStore(context)
        val session = UUID.randomUUID()
        val bytes = ByteArray(128) { it.toByte() }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
        try {
            assertEquals(PhoneQueueStore.StoreResult.Stored, store.put(session, 0, 10_000, bytes, hash))
            assertEquals(PhoneQueueStore.StoreResult.AlreadyStored, store.put(session, 0, 10_000, bytes, hash))
            assertEquals(1, store.reconcile())
            assertTrue(File(context.filesDir, "pending-audio/$session/000000.ogg").isFile)
        } finally {
            store.close()
        }
    }

    @Test
    fun rejectsDuplicateWhenStoredFileIsCorrupt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.createDeviceProtectedStorageContext()
        context.deleteDatabase("pending-audio.db")
        context.getDatabasePath("pending-audio.db").parentFile?.mkdirs()
        File(context.filesDir, "pending-audio").deleteRecursively()
        val store = PhoneQueueStore(context)
        val session = UUID.randomUUID()
        val bytes = ByteArray(128) { it.toByte() }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
        try {
            assertEquals(PhoneQueueStore.StoreResult.Stored, store.put(session, 0, 10_000, bytes, hash))
            File(context.filesDir, "pending-audio/$session/000000.ogg").writeBytes(ByteArray(128))
            try {
                store.put(session, 0, 10_000, bytes, hash)
                throw AssertionError("Corrupt duplicate was accepted")
            } catch (expected: IllegalArgumentException) {
                assertEquals("Stored segment missing or corrupt", expected.message)
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun finishesOnlyWhenEverySegmentHasValidMetadataAndBytes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.createDeviceProtectedStorageContext()
        context.deleteDatabase("pending-audio.db")
        context.getDatabasePath("pending-audio.db").parentFile?.mkdirs()
        File(context.filesDir, "pending-audio").deleteRecursively()
        val store = PhoneQueueStore(context)
        val session = UUID.randomUUID()
        val first = ByteArray(128) { it.toByte() }
        val second = ByteArray(64) { (it + 1).toByte() }
        val finished = SessionMetadata.Finished(session, false, 2)
        try {
            store.put(session, 0, 10_000, first, MessageDigest.getInstance("SHA-256").digest(first))
            assertEquals(false, store.finish(finished))
            val manifest = File(context.filesDir, "pending-audio/$session/manifest.json")
            assertEquals(false, manifest.exists())
            store.put(session, 1, 6_000, second, MessageDigest.getInstance("SHA-256").digest(second))
            assertTrue(store.finish(finished))
            val json = JSONObject(manifest.readText())
            assertEquals(1, json.getInt("version"))
            assertEquals(session.toString(), json.getString("session_id"))
            assertEquals(false, json.getBoolean("incomplete"))
            assertEquals(2, json.getJSONArray("segments").length())
            assertEquals(10_000L, json.getJSONArray("segments").getJSONObject(1).getLong("start_ms"))
            assertEquals(6_000, json.getJSONArray("segments").getJSONObject(1).getInt("duration_ms"))
            store.saveTranscript(session, "Test transcript for 2 segment(s).", false)
            assertEquals("Test transcript for 2 segment(s).", store.transcript(session))
            assertEquals(false, store.transcriptIncomplete(session))
            ZipInputStream(ByteArrayInputStream(store.archive(session))).use { archive ->
                assertEquals("manifest.json", archive.nextEntry.name)
                assertEquals(session.toString(), JSONObject(archive.readBytes().toString(Charsets.UTF_8)).getString("session_id"))
                assertEquals("000000.ogg", archive.nextEntry.name)
                assertTrue(archive.readBytes().contentEquals(first))
                assertEquals("000001.ogg", archive.nextEntry.name)
                assertTrue(archive.readBytes().contentEquals(second))
                assertEquals(null, archive.nextEntry)
            }
            File(context.filesDir, "pending-audio/$session/000001.ogg").writeBytes(ByteArray(64))
            try {
                store.archive(session)
                throw AssertionError("Corrupt session was packaged")
            } catch (expected: IllegalArgumentException) {
                assertEquals("Session files are incomplete", expected.message)
            }
        } finally {
            store.close()
        }
        val reopened = PhoneQueueStore(context)
        try {
            assertEquals("Test transcript for 2 segment(s).", reopened.transcript(session))
            assertEquals(false, reopened.transcriptIncomplete(session))
            assertTrue(File(context.filesDir, "pending-audio/$session/000000.ogg").isFile)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun upgradesPreviousQueueWithoutDroppingAudio() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.createDeviceProtectedStorageContext()
        context.deleteDatabase("pending-audio.db")
        context.getDatabasePath("pending-audio.db").parentFile?.mkdirs()
        File(context.filesDir, "pending-audio").deleteRecursively()
        val session = UUID.randomUUID()
        val bytes = ByteArray(128) { it.toByte() }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
        val directory = File(context.filesDir, "pending-audio/$session").apply { mkdirs() }
        File(directory, "000000.ogg").writeBytes(bytes)
        SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath("pending-audio.db"), null).use { database ->
            database.execSQL("CREATE TABLE segments(session_id TEXT NOT NULL, segment_index INTEGER NOT NULL, hash TEXT NOT NULL, size INTEGER NOT NULL, file_name TEXT NOT NULL, PRIMARY KEY(session_id, segment_index))")
            database.execSQL("INSERT INTO segments VALUES (?, 0, ?, ?, '000000.ogg')",
                arrayOf(session.toString(), hash.joinToString("") { "%02x".format(it) }, bytes.size))
            database.version = 1
        }
        val store = PhoneQueueStore(context)
        try {
            assertEquals(PhoneQueueStore.StoreResult.AlreadyStored, store.put(session, 0, 7_000, bytes, hash))
            assertTrue(store.finish(SessionMetadata.Finished(session, true, 1)))
            assertTrue(File(directory, "000000.ogg").readBytes().contentEquals(bytes))
        } finally {
            store.close()
        }
    }

    @Test
    fun retriesBackendAcknowledgementAfterSavingTranscript() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.createDeviceProtectedStorageContext()
        context.deleteDatabase("pending-audio.db")
        context.getDatabasePath("pending-audio.db").parentFile?.mkdirs()
        File(context.filesDir, "pending-audio").deleteRecursively()
        val store = PhoneQueueStore(context)
        val session = UUID.randomUUID()
        val audio = ByteArray(128) { it.toByte() }
        val hash = MessageDigest.getInstance("SHA-256").digest(audio)
        store.put(session, 0, 10_000, audio, hash)
        assertTrue(store.finish(SessionMetadata.Finished(session, false, 1)))
        val backend = object : JobsApi {
            var shouldFailAck = true
            override fun submit(archive: ByteArray, recordedAt: String?): UUID = session
            override fun result(jobId: UUID) = JobResult("completed", false, "Test transcript for 1 segment(s).")
            override fun acknowledge(jobId: UUID): Boolean {
                if (shouldFailAck) throw IOException("Temporary network failure")
                assertEquals("Test transcript for 1 segment(s).", store.transcript(session))
                return true
            }
        }
        try {
            try {
                BackendSync(store, backend).sync(session)
                throw AssertionError("Failed ACK was ignored")
            } catch (_: IOException) {
                assertEquals("Test transcript for 1 segment(s).", store.transcript(session))
            }
            File(context.filesDir, "pending-audio/$session/000000.ogg").writeBytes(ByteArray(128))
            backend.shouldFailAck = false
            assertEquals("Test transcript for 1 segment(s).", BackendSync(store, backend).sync(session))
            assertTrue(session in store.readySessions())
        } finally {
            store.close()
        }
    }

    @Test
    fun showsTranscriptAtOnceButAcknowledgesOnlyAfterEnrichmentFinished() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.createDeviceProtectedStorageContext()
        context.deleteDatabase("pending-audio.db")
        context.getDatabasePath("pending-audio.db").parentFile?.mkdirs()
        File(context.filesDir, "pending-audio").deleteRecursively()
        val store = PhoneQueueStore(context)
        val session = UUID.randomUUID()
        val audio = ByteArray(128) { it.toByte() }
        store.put(session, 0, 10_000, audio, MessageDigest.getInstance("SHA-256").digest(audio))
        assertTrue(store.finish(SessionMetadata.Finished(session, false, 1)))
        val summary = """{"summary":"Plan","action_items":[],"topics":["demo"]}"""
        val backend = object : JobsApi {
            var known = JobResult("completed", false, "text", "pending", null)
            var acks = 0
            override fun submit(archive: ByteArray, recordedAt: String?) = session
            override fun result(jobId: UUID) = known
            override fun acknowledge(jobId: UUID): Boolean { acks++; return true }
        }
        try {
            // First poll: transcript saved and visible, enrichment pending, no ACK, audio kept.
            assertEquals(null, BackendSync(store, backend).sync(session))
            assertEquals("text", store.transcript(session))
            assertEquals("pending", store.enrichment(session)?.first)
            assertEquals(0, backend.acks)
            assertTrue(File(context.filesDir, "pending-audio/$session/000000.ogg").isFile)
            // Still pending on the next poll.
            assertEquals(null, BackendSync(store, backend).sync(session))
            assertEquals(0, backend.acks)
            // Enrichment done: stored, then ACK and audio release.
            backend.known = JobResult("completed", false, "text", "completed", summary)
            assertEquals("text", BackendSync(store, backend).sync(session))
            assertEquals("completed" to summary, store.enrichment(session))
            assertEquals(1, backend.acks)
            assertTrue(store.isReleased(session))
            assertTrue(!File(context.filesDir, "pending-audio/$session/000000.ogg").exists())
        } finally {
            store.close()
        }
    }

    @Test
    fun reuploadsWhenServerLostJobAndKeepsAudioUntilResultSaved() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.createDeviceProtectedStorageContext()
        context.deleteDatabase("pending-audio.db")
        context.getDatabasePath("pending-audio.db").parentFile?.mkdirs()
        File(context.filesDir, "pending-audio").deleteRecursively()
        val store = PhoneQueueStore(context)
        val session = UUID.randomUUID()
        val audio = ByteArray(128) { it.toByte() }
        store.put(session, 0, 10_000, audio, MessageDigest.getInstance("SHA-256").digest(audio))
        assertTrue(store.finish(SessionMetadata.Finished(session, false, 1)))
        val backend = object : JobsApi {
            var known: JobResult? = JobResult("interrupted", false, null)
            var uploads = 0
            override fun submit(archive: ByteArray, recordedAt: String?): UUID {
                uploads++
                known = JobResult("processing", false, null)
                return session
            }
            override fun result(jobId: UUID) = known
            override fun acknowledge(jobId: UUID) = known?.status == "completed"
        }
        try {
            assertEquals(null, BackendSync(store, backend).sync(session))
            assertEquals(1, backend.uploads)
            assertEquals(null, BackendSync(store, backend).sync(session))
            assertEquals(1, backend.uploads)
            backend.known = null
            assertEquals(null, BackendSync(store, backend).sync(session))
            assertEquals(2, backend.uploads)
            assertTrue(File(context.filesDir, "pending-audio/$session/000000.ogg").isFile)
            backend.known = JobResult("completed", false, "done")
            assertEquals("done", BackendSync(store, backend).sync(session))
            assertEquals(2, backend.uploads)
            assertEquals("done", store.transcript(session))
        } finally {
            store.close()
        }
    }

    @Test
    fun releasesAudioOnlyAfterServerAcknowledgement() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.createDeviceProtectedStorageContext()
        context.deleteDatabase("pending-audio.db")
        context.getDatabasePath("pending-audio.db").parentFile?.mkdirs()
        File(context.filesDir, "pending-audio").deleteRecursively()
        val store = PhoneQueueStore(context)
        val session = UUID.randomUUID()
        val audio = ByteArray(128) { it.toByte() }
        val directory = File(context.filesDir, "pending-audio/$session")
        store.put(session, 0, 10_000, audio, MessageDigest.getInstance("SHA-256").digest(audio))
        assertTrue(store.finish(SessionMetadata.Finished(session, false, 1)))
        val backend = object : JobsApi {
            var ackFails = true
            override fun submit(archive: ByteArray, recordedAt: String?) = session
            override fun result(jobId: UUID) = JobResult("completed", false, "text")
            override fun acknowledge(jobId: UUID): Boolean {
                if (ackFails) throw IOException("offline")
                return true
            }
        }
        try {
            try { BackendSync(store, backend).sync(session) } catch (_: IOException) { }
            assertTrue(File(directory, "000000.ogg").isFile)
            try {
                store.deleteTranscript(session)
                throw AssertionError("Transcript deleted while audio pending")
            } catch (_: IllegalArgumentException) { }
            assertEquals(listOf(session), store.unnotifiedTranscripts())
            backend.ackFails = false
            assertEquals("text", BackendSync(store, backend).sync(session))
            assertEquals(listOf("manifest.json"), directory.list()!!.toList())
            assertTrue(store.isReleased(session))
            assertTrue(session !in store.pendingSync())
            store.markWatchNotified(session)
            assertTrue(store.unnotifiedTranscripts().isEmpty())
            store.deleteTranscript(session)
            assertEquals(null, store.transcript(session))
            assertTrue(!directory.exists())
        } finally {
            store.close()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsCleartextBackendEndpoint() {
        HttpsJobsApi("http://localhost:8000", "temporary-test-token")
    }

    @Test
    fun acceptsHttpsAddressWithTrailingSlash() {
        HttpsJobsApi("https://example.com/", "temporary-test-token")
    }

    @Test
    fun uploadsExistingSessionOverPinnedLocalHttpsAndPersistsTranscript() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Local HTTPS backend not configured", listOf("sessionId", "backendUrl", "backendToken", "backendCertSha256")
            .all { !args.getString(it).isNullOrBlank() })
        val sessionId = UUID.fromString(requireNotNull(args.getString("sessionId")))
        val fingerprint = requireNotNull(args.getString("backendCertSha256"))
        require(fingerprint.matches(Regex("[0-9a-f]{64}")))
        val backendUrl = requireNotNull(args.getString("backendUrl"))
        val backendToken = requireNotNull(args.getString("backendToken"))
        val expectedHash = fingerprint.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val trustManager = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                throw CertificateException("Client certificates not supported")
            }
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (chain.size != 1 || !MessageDigest.isEqual(
                        MessageDigest.getInstance("SHA-256").digest(chain[0].encoded), expectedHash,
                    )) throw CertificateException("Test server certificate mismatch")
            }
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), SecureRandom())
        }
        val originalFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            HttpsURLConnection.setDefaultSSLSocketFactory(sslContext.socketFactory)
            val store = PhoneQueueStore(context)
            val sessionDir = File(context.filesDir, "pending-audio/$sessionId")
            val segments = JSONObject(File(sessionDir, "manifest.json").readText()).getJSONArray("segments").length()
            val expected = "Test transcript for $segments segment(s)."
            try {
                assertTrue(sessionId in store.readySessions())
                val sync = BackendSync(store, HttpsJobsApi(backendUrl, backendToken))
                var transcript: String? = null
                repeat(50) { if (transcript == null) transcript = sync.sync(sessionId) ?: null.also { Thread.sleep(100) } }
                assertEquals(expected, transcript)
            } finally {
                store.close()
            }
            val reopened = PhoneQueueStore(context)
            try {
                assertEquals(expected, reopened.transcript(sessionId))
                assertEquals(false, reopened.transcriptIncomplete(sessionId))
                assertEquals(listOf("manifest.json"), sessionDir.list()!!.toList())
            } finally {
                reopened.close()
            }
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(originalFactory)
        }
    }

    @Test
    fun fullQueueRejectsSegmentWithoutWritingIt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.createDeviceProtectedStorageContext()
        context.deleteDatabase("pending-audio.db")
        context.getDatabasePath("pending-audio.db").parentFile?.mkdirs()
        File(context.filesDir, "pending-audio").deleteRecursively()
        val store = PhoneQueueStore(context, maxBytes = 200)
        val session = UUID.randomUUID()
        val first = ByteArray(128) { it.toByte() }
        val second = ByteArray(128) { (it + 1).toByte() }
        try {
            store.put(session, 0, 10_000, first, MessageDigest.getInstance("SHA-256").digest(first))
            try {
                store.put(session, 1, 10_000, second, MessageDigest.getInstance("SHA-256").digest(second))
                throw AssertionError("Segment accepted over queue cap")
            } catch (expected: IllegalArgumentException) {
                assertEquals("Phone queue full", expected.message)
            }
            assertEquals(listOf("000000.ogg"), File(context.filesDir, "pending-audio/$session").list()!!.sorted())
            assertEquals(1, store.reconcile())
        } finally {
            store.close()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsSegmentOverBleMemoryLimit() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.createDeviceProtectedStorageContext()
        val store = PhoneQueueStore(context)
        try {
            val bytes = ByteArray(BleProtocol.MAX_SEGMENT_BYTES.toInt() + 1)
            store.put(UUID.randomUUID(), 0, 10_000, bytes, MessageDigest.getInstance("SHA-256").digest(bytes))
        } finally {
            store.close()
        }
    }
}