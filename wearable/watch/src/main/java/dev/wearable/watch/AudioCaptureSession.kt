package dev.wearable.watch

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal class AudioCaptureSession(
    private val context: Context,
    private val onFinished: (String) -> Unit,
) {
    companion object {
        const val MAX_DURATION_MS = 30 * 60 * 1000L
        private const val SAMPLE_RATE = 16_000
        private const val FRAME_SAMPLES = 320
        private const val FRAME_BYTES = FRAME_SAMPLES * 2
        private const val SEGMENT_US = 10_000_000L

        fun recover(context: Context): Int {
            if (AudioCaptureService.isRunning) return 0
            val root = File(context.filesDir, "recordings")
            var incompleteSessions = 0
            root.listFiles()?.filter { it.isDirectory }?.forEach { directory ->
                val metadataFile = File(directory, "session.json")
                val metadata = runCatching { JSONObject(metadataFile.readText()) }.getOrNull()
                val partialFiles = directory.listFiles()?.filter { it.name.matches(Regex("[0-9]{6}\\.partial")) }
                    .orEmpty()
                if (metadata?.optBoolean("incomplete") == false && partialFiles.isEmpty() && metadataMatchesFiles(metadata, directory)) {
                    return@forEach
                }

                partialFiles.forEach { partial ->
                    val completed = File(directory, partial.name.removeSuffix(".partial") + ".ogg")
                    if (!completed.exists() && runCatching { validatedDurationMs(partial) }.isSuccess) {
                        runCatching {
                            FileOutputStream(partial, true).use { it.fd.sync() }
                            Files.move(partial.toPath(), completed.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        }.onFailure { Log.w("WatchAudio", "Recovered segment could not be published") }
                    }
                }

                val segments = directory.listFiles()?.filter { it.name.matches(Regex("[0-9]{6}\\.ogg")) }
                    .orEmpty()
                val count = (segments.maxOfOrNull { it.name.substringBefore('.').toInt() } ?: -1) + 1
                val durationMs = maxOf(
                    metadata?.optLong("duration_ms") ?: 0,
                    segments.maxOfOrNull { segment ->
                        segment.name.substringBefore('.').toLong() * 10_000 +
                            runCatching { validatedDurationMs(segment) }.getOrDefault(0)
                    } ?: 0,
                )
                if (metadata == null || partialFiles.isNotEmpty() || !metadataMatchesFiles(metadata, directory)) {
                    runCatching {
                        val reason = metadata?.takeIf { it.optBoolean("incomplete") }
                            ?.optString("status")?.takeIf { it.isNotBlank() } ?: "Stored segment validation failed"
                        writeMetadata(directory, count, durationMs, true, reason)
                    }.onFailure { Log.w("WatchAudio", "Recovery metadata could not be saved") }
                }
                incompleteSessions++
            }
            return incompleteSessions
        }

        private fun validatedDurationMs(file: File): Long {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.absolutePath)
                if (extractor.trackCount != 1 ||
                    extractor.getTrackFormat(0).getString(MediaFormat.KEY_MIME) != MediaFormat.MIMETYPE_AUDIO_OPUS
                ) {
                    throw IllegalStateException("Invalid Ogg/Opus segment")
                }
                extractor.selectTrack(0)
                val sample = ByteBuffer.allocateDirect(4_096)
                var lastTimeUs = -1L
                var packetCount = 0
                while (extractor.readSampleData(sample, 0) > 0) {
                    val timeUs = extractor.sampleTime
                    if (timeUs < lastTimeUs) throw IllegalStateException("Invalid sample timestamps")
                    lastTimeUs = timeUs
                    packetCount++
                    extractor.advance()
                    sample.clear()
                }
                if (lastTimeUs < 0) throw IllegalStateException("Empty Ogg/Opus segment")
                return OpusTimeline.durationMs(packetCount)
            } finally {
                extractor.release()
            }
        }

        private fun writeMetadata(
            directory: File, count: Int, durationMs: Long, incomplete: Boolean, status: String,
        ) {
            val staged = File(directory, "session.json.tmp")
            val segments = JSONArray()
            directory.listFiles()?.filter { it.name.matches(Regex("[0-9]{6}\\.ogg")) }
                ?.sortedBy { it.name }
                ?.forEach { segment ->
                    val index = segment.name.substringBefore('.').toInt()
                    segments.put(JSONObject()
                        .put("index", index)
                        .put("file", segment.name)
                        .put("start_ms", index * 10_000L)
                        .put("duration_ms", validatedDurationMs(segment))
                        .put("sha256", sha256(segment)))
                }
            val metadata = JSONObject()
                .put("session_id", directory.name)
                .put("segment_count", count)
                .put("duration_ms", durationMs)
                .put("incomplete", incomplete)
                .put("status", status)
                .put("segments", segments)
                .toString()
            FileOutputStream(staged).use { output ->
                output.write(metadata.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            Files.move(
                staged.toPath(), File(directory, "session.json").toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        }

        private fun metadataMatchesFiles(metadata: JSONObject?, directory: File): Boolean = runCatching {
            val entries = metadata?.getJSONArray("segments") ?: return false
            if (metadata.getInt("segment_count") != entries.length()) return false
            for (position in 0 until entries.length()) {
                val entry = entries.getJSONObject(position)
                val index = entry.getInt("index")
                val segment = File(directory, "%06d.ogg".format(index))
                if (index != position || !segment.isFile || entry.getString("file") != segment.name ||
                    entry.getString("sha256") != sha256(segment) ||
                    entry.getLong("duration_ms") != validatedDurationMs(segment)
                ) return false
            }
            true
        }.getOrDefault(false)

        private fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(8_192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }

    private val active = AtomicBoolean(true)
    @Volatile private var recorder: AudioRecord? = null
    private val worker = Thread({ record() }, "watch-audio-capture")

    fun start() = worker.start()

    fun stop() {
        active.set(false)
        try {
            recorder?.stop()
        } catch (_: IllegalStateException) {
        }
    }

    private fun record() {
        val root = File(context.filesDir, "recordings").apply { mkdirs() }
        val sessionId = UUID.randomUUID().toString()
        val directory = File(root, sessionId).apply { mkdirs() }
        var usedBytes = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        var audioRecord: AudioRecord? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var partialFile: File? = null
        var track = -1
        var segmentIndex = 0
        var segmentStartUs = 0L
        var framesSubmitted = 0L
        var lastEndUs = 0L
        var reason = "Stopped"
        var complete = false
        val pcm = ByteArray(FRAME_BYTES)
        val bufferInfo = MediaCodec.BufferInfo()
        val sampleInfo = MediaCodec.BufferInfo()

        fun hasSpace(): Boolean = RecordingBudget.allows(
            usedBytes, partialFile?.length() ?: 0, 1, StatFs(root.path).availableBytes,
        )

        fun finishSegment() {
            val currentMuxer = muxer ?: return
            val currentFile = partialFile ?: return
            currentMuxer.stop()
            currentMuxer.release()
            muxer = null
            FileOutputStream(currentFile, true).use { it.fd.sync() }
            val durationMs = validatedDurationMs(currentFile)
            val completed = File(directory, "%06d.ogg".format(segmentIndex))
            Files.move(currentFile.toPath(), completed.toPath(), StandardCopyOption.ATOMIC_MOVE)
            usedBytes += completed.length()
            lastEndUs = segmentStartUs + durationMs * 1_000
            segmentIndex++
            partialFile = null
            track = -1
        }

        fun drain(endOfStream: Boolean): Boolean {
            val codec = encoder ?: return false
            val deadline = SystemClock.elapsedRealtime() + 2_000
            while (true) {
                val outputIndex = codec.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000 else 0)
                when (outputIndex) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) return false
                        if (SystemClock.elapsedRealtime() >= deadline) {
                            throw IllegalStateException("Opus encoder did not finish")
                        }
                    }
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (muxer != null) throw IllegalStateException("Unexpected codec format change")
                    }
                    else -> if (outputIndex >= 0) {
                        try {
                            val encoded = codec.getOutputBuffer(outputIndex)
                                ?: throw IllegalStateException("Missing encoded output")
                            val isConfig = bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            val isLast = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            if (bufferInfo.size > 0 && !isConfig) {
                                if (!RecordingBudget.fitsQuota(
                                    usedBytes, partialFile?.length() ?: 0, bufferInfo.size.toLong(),
                                )) {
                                    throw IllegalStateException("Recording storage full")
                                }
                                val timestampUs = bufferInfo.presentationTimeUs
                                if (muxer != null && timestampUs - segmentStartUs >= SEGMENT_US) {
                                    finishSegment()
                                }
                                if (muxer == null) {
                                    if (!hasSpace()) throw IllegalStateException("Recording storage full")
                                    segmentStartUs = timestampUs
                                    partialFile = File(directory, "%06d.partial".format(segmentIndex))
                                    muxer = MediaMuxer(
                                        partialFile!!.absolutePath,
                                        MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG,
                                    ).also {
                                        track = it.addTrack(codec.outputFormat)
                                        it.start()
                                    }
                                }
                                sampleInfo.set(
                                    bufferInfo.offset, bufferInfo.size,
                                    timestampUs - segmentStartUs, bufferInfo.flags,
                                )
                                muxer!!.writeSampleData(track, encoded, sampleInfo)
                                lastEndUs = timestampUs + 20_000
                            }
                            if (isLast) return true
                        } finally {
                            codec.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }
        }

        try {
            if (!hasSpace()) throw IllegalStateException("Recording storage full")
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("Microphone permission revoked")
            }
            val minimum = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minimum <= 0) throw IllegalStateException("16 kHz input unavailable")
            audioRecord = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build())
                .setBufferSizeInBytes(maxOf(minimum, FRAME_BYTES * 8))
                .build()
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED || audioRecord.sampleRate != SAMPLE_RATE) {
                throw IllegalStateException("Audio input initialization failed")
            }
            recorder = audioRecord
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            encoder.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, 1)
                .apply { setInteger(MediaFormat.KEY_BIT_RATE, 16_000) },
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            audioRecord.startRecording()
            val startedAt = SystemClock.elapsedRealtime()
            while (active.get() && SystemClock.elapsedRealtime() - startedAt < MAX_DURATION_MS) {
                if (framesSubmitted % 50L == 0L &&
                    context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                ) {
                    throw SecurityException("Microphone permission revoked")
                }
                var filled = 0
                while (filled < FRAME_BYTES && active.get()) {
                    val count = audioRecord.read(pcm, filled, FRAME_BYTES - filled, AudioRecord.READ_BLOCKING)
                    if (count <= 0) {
                        if (!active.get()) break
                        throw IllegalStateException("Audio read failed: $count")
                    }
                    filled += count
                }
                if (filled != FRAME_BYTES) break
                var inputIndex = encoder.dequeueInputBuffer(10_000)
                val deadline = SystemClock.elapsedRealtime() + 1_000
                while (inputIndex < 0 && SystemClock.elapsedRealtime() < deadline) {
                    drain(false)
                    inputIndex = encoder.dequeueInputBuffer(10_000)
                }
                if (inputIndex < 0) throw IllegalStateException("Opus encoder stalled")
                encoder.getInputBuffer(inputIndex)!!.apply { clear(); put(pcm) }
                encoder.queueInputBuffer(inputIndex, 0, FRAME_BYTES, framesSubmitted * 20_000, 0)
                framesSubmitted++
                drain(false)
            }
            if (active.get()) reason = "30-minute limit reached"
            if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) audioRecord.stop()
            recorder = null
            var inputIndex = encoder.dequeueInputBuffer(10_000)
            val eosDeadline = SystemClock.elapsedRealtime() + 2_000
            while (inputIndex < 0 && SystemClock.elapsedRealtime() < eosDeadline) {
                drain(false)
                inputIndex = encoder.dequeueInputBuffer(10_000)
            }
            if (inputIndex < 0) throw IllegalStateException("Opus encoder cannot finish")
            encoder.queueInputBuffer(inputIndex, 0, 0, framesSubmitted * 20_000, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
            finishSegment()
            complete = true
        } catch (exception: Exception) {
            reason = exception.message ?: "Recording failed"
            Log.w("WatchAudio", "Recording stopped", exception)
        } finally {
            recorder = null
            try { audioRecord?.stop() } catch (_: IllegalStateException) { }
            audioRecord?.release()
            try { muxer?.stop() } catch (_: Exception) { }
            muxer?.release()
            try { encoder?.stop() } catch (_: Exception) { }
            encoder?.release()
            val keepSession = segmentIndex > 0 || partialFile?.exists() == true
            if (keepSession) {
                runCatching { writeMetadata(directory, segmentIndex, lastEndUs / 1000, !complete, reason) }
                    .onFailure { Log.w("WatchAudio", "Session metadata could not be saved") }
            } else {
                directory.deleteRecursively()
            }
            Handler(Looper.getMainLooper()).post { onFinished(reason) }
        }
    }
}