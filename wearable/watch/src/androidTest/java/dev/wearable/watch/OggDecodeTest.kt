package dev.wearable.watch

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class OggDecodeTest {
    private fun latestSession(): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return File(context.filesDir, "recordings").listFiles()?.filter { it.isDirectory }
            ?.maxByOrNull { it.lastModified() } ?: error("No saved recordings")
    }

    @Test
    fun fullSegmentsDecodeWithoutLosingTheirDuration() {
        val session = latestSession()
        val segments = session.listFiles()?.filter { it.name.endsWith(".ogg") }
            ?.sortedBy { it.name } ?: error("No Ogg segments")
        assertTrue("Record at least two segments first", segments.size >= 2)

        segments.take(2).forEach { file ->
            val extractor = MediaExtractor()
            extractor.setDataSource(file.absolutePath)
            extractor.selectTrack(0)
            val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            val outputInfo = MediaCodec.BufferInfo()
            var inputFinished = false
            var outputFinished = false
            var decodedBytes = 0L
            var queuedPackets = 0
            var started = false
            try {
                decoder.configure(extractor.getTrackFormat(0), null, null, 0)
                decoder.start()
                started = true
                val deadline = SystemClock.elapsedRealtime() + 45_000
                while (!outputFinished && SystemClock.elapsedRealtime() < deadline) {
                    if (!inputFinished) {
                        val inputIndex = decoder.dequeueInputBuffer(100_000)
                        if (inputIndex >= 0) {
                            val inputBuffer = decoder.getInputBuffer(inputIndex)!!
                            inputBuffer.clear()
                            val count = extractor.readSampleData(inputBuffer, 0)
                            if (count < 0) {
                                decoder.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputFinished = true
                            } else {
                                decoder.queueInputBuffer(inputIndex, 0, count, extractor.sampleTime, 0)
                                queuedPackets++
                                extractor.advance()
                            }
                        }
                    }
                    val outputIndex = decoder.dequeueOutputBuffer(outputInfo, 100_000)
                    if (outputIndex >= 0) {
                        decodedBytes += outputInfo.size
                        outputFinished = outputInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        decoder.releaseOutputBuffer(outputIndex, false)
                    }
                }
                assertTrue(
                    "Opus decoder stalled: queued=$queuedPackets outputBytes=$decodedBytes inputFinished=$inputFinished",
                    outputFinished,
                )
                val format = decoder.outputFormat
                val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val decodedMs = decodedBytes * 1_000 / (sampleRate * channelCount * 2)
                android.util.Log.i("WatchOggDecode", "file=${file.name} decodedMs=$decodedMs")
                assertTrue("Segment decodes too little audio: $decodedMs ms", decodedMs >= 9_980)
            } finally {
                if (started) decoder.stop()
                decoder.release()
                extractor.release()
            }
        }
    }

    @Test
    fun segmentManifestMatchesFilesAndHashes() {
        val session = latestSession()
        val metadata = JSONObject(File(session, "session.json").readText())
        val segments = metadata.getJSONArray("segments")
        assertTrue(segments.length() > 1)
        assertEquals(metadata.getInt("segment_count"), segments.length())

        for (index in 0 until segments.length()) {
            val entry = segments.getJSONObject(index)
            val file = File(session, "%06d.ogg".format(index))
            assertEquals(index, entry.getInt("index"))
            assertEquals(file.name, entry.getString("file"))
            assertEquals(index * 10_000L, entry.getLong("start_ms"))
            assertTrue(entry.getLong("duration_ms") in 1..10_000)
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(8_192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            assertEquals(digest.digest().joinToString("") { "%02x".format(it) }, entry.getString("sha256"))
        }
    }
}