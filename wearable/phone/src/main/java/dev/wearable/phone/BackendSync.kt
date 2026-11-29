package dev.wearable.phone

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

internal data class JobResult(
    val status: String,
    val incomplete: Boolean,
    val transcript: String?,
    /** pending, completed, failed, skipped, disabled; null from servers without enrichment. */
    val enrichmentStatus: String? = null,
    /** Enrichment JSON object (summary, action_items, topics) as text. */
    val enrichment: String? = null,
)

internal class UnauthorizedException : IOException("Server token rejected")

internal interface JobsApi {
    /** `recordedAt`: local start of the recording, ISO 8601 with offset (ADR 0046); null when unknown. */
    fun submit(archive: ByteArray, recordedAt: String? = null): UUID
    /** Returns null when the server no longer knows the job. */
    fun result(jobId: UUID): JobResult?
    /** Returns false when the server has nothing left to acknowledge. */
    fun acknowledge(jobId: UUID): Boolean
}

internal class HttpsJobsApi(
    endpoint: String,
    private val token: String,
    /** ISO 639-1 code sent as `X-Speech-Language`; null lets the server detect the language. */
    private val language: String? = null,
) : JobsApi {
    private val base = URI(endpoint.trim()).also { uri ->
        require(uri.scheme.equals("https", ignoreCase = true) && uri.host != null && uri.userInfo == null &&
            uri.query == null && uri.fragment == null && (uri.path.isNullOrEmpty() || uri.path == "/")) {
            "HTTPS server address required"
        }
    }

    init {
        require(token.isNotBlank() && token.none { it == '\r' || it == '\n' }) { "Invalid API token" }
        require(language == null || language.matches(Regex("[a-z]{2,3}"))) { "Invalid language" }
    }

    override fun submit(archive: ByteArray, recordedAt: String?): UUID {
        require(archive.size in 1..(16 * 1024 * 1024))
        val headers = buildMap {
            language?.let { put("X-Speech-Language", it) }
            recordedAt?.let { put("X-Recorded-At", it) }
        }
        val json = request("POST", "jobs", archive, 202, "application/zip", headers) ?: throw IOException("Server rejected upload")
        return UUID.fromString(json.getString("job_id"))
    }

    override fun result(jobId: UUID): JobResult? {
        val json = request("GET", "jobs/$jobId", null, 200) ?: return null
        require(UUID.fromString(json.getString("job_id")) == jobId) { "Wrong job response" }
        return JobResult(json.getString("status"), json.getBoolean("incomplete"),
            if (json.isNull("result")) null else json.getString("result"),
            if (json.isNull("enrichment_status")) null else json.optString("enrichment_status").ifBlank { null },
            json.optJSONObject("enrichment")?.toString())
    }

    override fun acknowledge(jobId: UUID): Boolean = request("POST", "jobs/$jobId/ack", null, 204) != null

    /** Cheap reachability check for the status chip; throws IOException when the server is down. */
    fun health(): Boolean = request("GET", "health", null, 200) != null

    /** Recap of today or this week from server memory (ADR 0046); the LLM may need up to a minute. */
    fun recap(period: String, timezone: String, language: String?): JSONObject =
        postJson("recap", JSONObject().put("period", period).put("timezone", timezone).put("language", language ?: JSONObject.NULL))

    /** Recurring patterns found in memory, each verified against recording dates. */
    fun automations(timezone: String, language: String?): JSONObject =
        postJson("automations", JSONObject().put("timezone", timezone).put("language", language ?: JSONObject.NULL))

    /** A recording kept in server memory (demo data or another phone's); null when unknown. */
    fun memorySession(id: UUID): JSONObject? = request("GET", "sessions/$id", null, 200)

    /** Removes a deleted recording from server memory; a server without memory (404) has nothing to remove. */
    fun deleteFromMemory(id: UUID) {
        request("DELETE", "sessions/$id", null, 204, allowMissing = true)
    }

    private fun postJson(path: String, body: JSONObject): JSONObject =
        request("POST", path, body.toString().toByteArray(Charsets.UTF_8), 200, "application/json", emptyMap(), readTimeoutMs = 100_000)
            ?: throw IOException("Server has no $path")

    private fun request(
        method: String,
        path: String,
        body: ByteArray?,
        expectedCode: Int,
        contentType: String = "application/zip",
        headers: Map<String, String> = emptyMap(),
        readTimeoutMs: Int = 30_000,
        allowMissing: Boolean = false,
    ): JSONObject? {
        val url = URI("https", null, base.host, base.port, "/$path", null, null).toURL()
        val connection = url.openConnection() as HttpsURLConnection
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = readTimeoutMs
            connection.setRequestProperty("Authorization", "Bearer $token")
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (body != null) {
                connection.setRequestProperty("Content-Type", contentType)
                connection.setFixedLengthStreamingMode(body.size)
                connection.doOutput = true
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            if (code == 401) throw UnauthorizedException()
            if (code == 404 && (body == null || allowMissing)) return if (allowMissing) JSONObject() else null
            if (code != expectedCode) throw IOException("Server returned HTTP $code")
            if (expectedCode == 204) return JSONObject()
            val output = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8_192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > 1_048_576) throw IOException("Server response too large")
                    output.write(buffer, 0, count)
                }
            }
            return JSONObject(output.toString(Charsets.UTF_8.name()))
        } catch (e: Exception) {
            android.util.Log.w("WearableSync", "HTTPS request failed: $method ${path.substringBefore('/')}: ${e.javaClass.simpleName}")
            throw e
        } finally {
            connection.disconnect()
        }
    }
}

internal class BackendSync(private val store: PhoneQueueStore, private val jobs: JobsApi) {
    /**
     * Returns the transcript once the session is finished on the server, or null while the server is
     * still working on it. The transcript is saved (and shown) as soon as it exists; the job is
     * acknowledged only when enrichment reached a final state, because the ACK deletes it on the server.
     */
    fun sync(sessionId: UUID): String? {
        store.transcript(sessionId)?.let { saved ->
            if (store.enrichment(sessionId)?.first == PENDING) {
                val result = jobs.result(sessionId)
                when {
                    // The server lost the job (expired or restarted); the transcript is safe here.
                    result == null -> store.saveEnrichment(sessionId, FAILED, null)
                    result.enrichmentStatus == PENDING -> return null
                    else -> store.saveEnrichment(sessionId, result.enrichmentStatus ?: NONE, result.enrichment)
                }
            }
            jobs.acknowledge(sessionId)
            store.markAcknowledged(sessionId)
            store.releaseAudio(sessionId)
            return saved
        }
        var result = jobs.result(sessionId)
        if (result == null || result.status in RESUBMIT) {
            require(jobs.submit(store.archive(sessionId), store.recordedAt(sessionId)) == sessionId) { "Backend returned a different session" }
            result = jobs.result(sessionId) ?: return null
        }
        if (result.status != "completed") return null
        // Silence gives an empty transcript; store a marker so the session completes instead of retrying forever.
        val transcript = result.transcript?.ifBlank { NO_SPEECH } ?: return null
        store.saveTranscript(sessionId, transcript, result.incomplete)
        store.saveEnrichment(sessionId, result.enrichmentStatus ?: NONE, result.enrichment)
        if (result.enrichmentStatus == PENDING) return null
        jobs.acknowledge(sessionId)
        store.markAcknowledged(sessionId)
        store.releaseAudio(sessionId)
        return transcript
    }

    companion object {
        /** Stored when the server found no speech; shown by the UI as a localized note. */
        const val NO_SPEECH = "[no speech]"
        const val PENDING = "pending"
        const val FAILED = "failed"
        /** The server does not support enrichment. */
        const val NONE = "none"
        private val RESUBMIT = setOf("interrupted", "failed", "expired")
    }
}
