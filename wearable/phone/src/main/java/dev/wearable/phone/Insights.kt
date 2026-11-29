package dev.wearable.phone

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** A recording as recap and automations cite it; it may exist only in server memory (demo data). */
data class SessionCard(val id: UUID, val recordedAt: OffsetDateTime, val durationMs: Long, val summary: String?, val tags: List<String>)

data class RecapItem(val text: String, val owner: String?, val due: String?, val sessionId: UUID?)
data class RecapEvent(val title: String, val whenText: String, val sessionId: UUID?)

data class Recap(
    val headline: String,
    val highlights: List<String>,
    val decisions: List<String>,
    val openItems: List<RecapItem>,
    val upcoming: List<RecapEvent>,
)

/** Recap of a period (ADR 0046); `recap` is null when there were no recordings in it. */
data class RecapResult(val period: String, val sessions: List<SessionCard>, val recap: Recap?, val loadedOn: LocalDate)

/** A recurring pattern found in memory and checked against the recording dates. */
data class Automation(
    val kind: String,
    val title: String,
    val rrule: String,
    val time: String?,
    val durationMinutes: Int?,
    val items: List<String>,
    val reason: String,
    val nextStart: OffsetDateTime?,
    val evidence: List<SessionCard>,
)

/** A recording read from server memory for the read-only view. */
data class MemorySession(
    val card: SessionCard,
    val language: String?,
    val summary: Summary?,
    val segments: List<Pair<Long, String>>,
)

sealed interface Loadable<out T> {
    data object Idle : Loadable<Nothing>
    data object Loading : Loadable<Nothing>
    data class Ready<T>(val value: T) : Loadable<T>
    /** `unavailable`: the server has no memory or no LLM configured, as opposed to a network error. */
    data class Failed(val unavailable: Boolean) : Loadable<Nothing>
}

/**
 * Recap and automations from the server, cached for the day (ADR 0046). Screens call `refresh*`;
 * a recap already loaded today is shown at once and reloaded only when forced or when recordings
 * were added since.
 */
object Insights {
    private val _recaps = MutableStateFlow<Map<String, Loadable<RecapResult>>>(emptyMap())
    val recaps: StateFlow<Map<String, Loadable<RecapResult>>> = _recaps.asStateFlow()

    private val _automations = MutableStateFlow<Loadable<List<Automation>>>(Loadable.Idle)
    val automations: StateFlow<Loadable<List<Automation>>> = _automations.asStateFlow()

    /** Sessions version (PhoneEvents.sessions) seen by the last load: new recordings invalidate the cache. */
    private val loadedAt = mutableMapOf<String, Long>()

    suspend fun refreshRecap(context: Context, period: String, force: Boolean = false) {
        val version = PhoneEvents.sessions.value
        val current = _recaps.value[period]
        val fresh = current is Loadable.Ready && current.value.loadedOn == LocalDate.now() && loadedAt[period] == version
        if ((fresh && !force) || current is Loadable.Loading) return
        _recaps.update { it + (period to (if (current is Loadable.Ready) current else Loadable.Loading)) }
        val result = load { api -> parseRecap(api(context).recap(period, zone(), language())) }
        if (result is Loadable.Ready) loadedAt[period] = version
        // Keep the previous recap on screen when a refresh fails.
        _recaps.update { it + (period to if (result is Loadable.Failed && current is Loadable.Ready) current else result) }
    }

    suspend fun refreshAutomations(context: Context, force: Boolean = false) {
        val current = _automations.value
        if ((current is Loadable.Ready && !force) || current is Loadable.Loading) return
        _automations.value = Loadable.Loading
        _automations.value = load { api -> parseAutomations(api(context).automations(zone(), language())) }
    }

    suspend fun memorySession(context: Context, id: UUID): Loadable<MemorySession> =
        load { api -> api(context).memorySession(id)?.let(::parseMemorySession) ?: throw IOException("Unknown session") }

    private fun api(context: Context): HttpsJobsApi {
        val config = ServerConfigStore(context).get() ?: throw IllegalStateException("No server")
        return HttpsJobsApi(config.server, config.token)
    }

    private suspend fun <T> load(block: ((Context) -> HttpsJobsApi) -> T): Loadable<T> = withContext(Dispatchers.IO) {
        try {
            Loadable.Ready(block(::api))
        } catch (error: IOException) {
            Loadable.Failed(unavailable = error.message?.contains("HTTP 503") == true || error.message?.startsWith("Server has no") == true)
        } catch (error: IllegalStateException) {
            Loadable.Failed(unavailable = true)
        } catch (error: Exception) {
            android.util.Log.w("WearableInsights", "Insights request failed: ${error.javaClass.simpleName}")
            Loadable.Failed(unavailable = false)
        }
    }

    private fun zone(): String = TimeZone.getDefault().id

    /** The reader's language: recap is written in the phone's language when the server knows it. */
    private fun language(): String? = Locale.getDefault().language.takeIf { it.matches(Regex("[a-z]{2,3}")) }
}

internal fun parseCard(json: JSONObject): SessionCard? = runCatching {
    SessionCard(
        id = UUID.fromString(json.getString("session_id")),
        recordedAt = OffsetDateTime.parse(json.getString("recorded_at")),
        durationMs = json.optLong("duration_ms"),
        summary = json.text("summary"),
        tags = json.optJSONArray("tags").strings(),
    )
}.getOrNull()

private fun JSONArray?.strings(): List<String> =
    (0 until (this?.length() ?: 0)).mapNotNull { this!!.optString(it).trim().ifEmpty { null } }

private fun JSONArray?.objects(): List<JSONObject> = (0 until (this?.length() ?: 0)).mapNotNull { this!!.optJSONObject(it) }

private fun JSONObject.uuid(name: String): UUID? = text(name)?.let { runCatching { UUID.fromString(it) }.getOrNull() }

internal fun parseRecap(json: JSONObject): RecapResult {
    val recap = json.optJSONObject("recap")?.let { body ->
        Recap(
            headline = body.optString("headline").trim(),
            highlights = body.optJSONArray("highlights").strings(),
            decisions = body.optJSONArray("decisions").strings(),
            openItems = body.optJSONArray("open_items").objects().map {
                RecapItem(it.optString("text").trim(), it.text("owner"), it.text("due"), it.uuid("session_id"))
            }.filter { it.text.isNotEmpty() },
            upcoming = body.optJSONArray("upcoming").objects().map {
                RecapEvent(it.optString("title").trim(), it.optString("when").trim(), it.uuid("session_id"))
            }.filter { it.title.isNotEmpty() },
        )
    }
    return RecapResult(
        period = json.getString("period"),
        sessions = json.optJSONArray("sessions").objects().mapNotNull(::parseCard),
        recap = recap?.takeIf { it.headline.isNotEmpty() },
        loadedOn = LocalDate.now(),
    )
}

internal fun parseAutomations(json: JSONObject): List<Automation> = json.optJSONArray("suggestions").objects().mapNotNull {
    runCatching {
        Automation(
            kind = it.getString("kind"),
            title = it.getString("title").trim(),
            rrule = it.getString("rrule"),
            time = it.text("time"),
            durationMinutes = if (it.isNull("duration_minutes")) null else it.optInt("duration_minutes"),
            items = it.optJSONArray("items").strings(),
            reason = it.optString("reason").trim(),
            nextStart = it.text("next_start")?.let(OffsetDateTime::parse),
            evidence = it.optJSONArray("evidence").objects().mapNotNull(::parseCard),
        )
    }.getOrNull()
}

internal fun parseMemorySession(json: JSONObject): MemorySession? {
    val card = parseCard(json) ?: return null
    // Memory stores action items free-form; map them onto the job enrichment shape for the shared UI.
    val enrichment = JSONObject()
        .put("summary", json.text("summary") ?: "")
        .put("topics", json.optJSONArray("tags") ?: JSONArray())
        .put("action_items", JSONArray(json.optJSONArray("action_items").objects().map { item ->
            JSONObject()
                .put("text", item.text("text") ?: item.text("task") ?: "")
                .put("owner", item.text("owner") ?: JSONObject.NULL)
                .put("due_date", item.text("due_date") ?: item.text("due") ?: JSONObject.NULL)
                .put("start_ms", if (item.has("start_ms") && !item.isNull("start_ms")) item.getLong("start_ms") else JSONObject.NULL)
        }))
    return MemorySession(
        card = card,
        language = json.text("language"),
        summary = Summary.parse(enrichment.toString()),
        segments = json.optJSONArray("segments").objects().map { it.optLong("start_ms") to it.optString("text") },
    )
}

/**
 * Recordings deleted on the phone that server memory must forget (ADR 0043): kept until the server
 * confirms, so an offline delete is not lost. The sync worker drains it.
 */
internal object MemoryDeletes {
    private const val KEY = "memory_deletes"

    fun add(context: Context, ids: Collection<UUID>) {
        if (ids.isEmpty()) return
        val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        synchronized(this) {
            val pending = preferences.getStringSet(KEY, emptySet()).orEmpty() + ids.map(UUID::toString)
            check(preferences.edit().putStringSet(KEY, pending).commit())
        }
    }

    fun pending(context: Context): List<UUID> = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        .getStringSet(KEY, emptySet()).orEmpty().mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }

    fun done(context: Context, id: UUID) {
        val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        synchronized(this) {
            val pending = preferences.getStringSet(KEY, emptySet()).orEmpty() - id.toString()
            check(preferences.edit().putStringSet(KEY, pending).commit())
        }
    }
}
