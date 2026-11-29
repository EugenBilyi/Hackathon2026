package dev.wearable.phone

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Where the phone is in finding, pairing and authorizing the watch. */
enum class WatchPhase {
    /** No watch was ever authorized on this phone. */
    NotSetUp,
    /** A watch is set up but not connected, and no scan is running (Bluetooth off or no permission). */
    Offline,
    Searching,
    Connecting,
    NeedsPairing,
    Pairing,
    NeedsAuthorization,
    Authorizing,
    Ready,
}

data class WatchLinkState(
    val phase: WatchPhase = WatchPhase.NotSetUp,
    /** Last low-level status line, shown as secondary text. */
    val detail: String = "",
    /** Segments of the recording currently arriving from the watch; null when idle. */
    val receivingSegments: Int? = null,
)

enum class ServerHealth { NotConfigured, Unknown, Ok, Unreachable, Rejected }

/** App-wide observable state shared by the BLE scanner, the sync worker and the UI. */
object PhoneEvents {
    private val _link = MutableStateFlow(WatchLinkState())
    val link: StateFlow<WatchLinkState> = _link.asStateFlow()

    /** Bumped whenever stored sessions or transcripts change. */
    private val _sessions = MutableStateFlow(0L)
    val sessions: StateFlow<Long> = _sessions.asStateFlow()

    private val _server = MutableStateFlow(ServerHealth.Unknown)
    val server: StateFlow<ServerHealth> = _server.asStateFlow()

    internal fun publishLink(state: WatchLinkState) {
        _link.value = state
    }

    fun sessionsChanged() = _sessions.update { it + 1 }

    internal fun serverResult(context: Context, health: ServerHealth) {
        _server.value = health
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(SERVER_HEALTH, health.name).apply()
    }

    internal fun restoreServer(context: Context) {
        val configured = ServerConfigStore(context).get() != null
        val saved = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString(SERVER_HEALTH, null)
        _server.value = when {
            !configured -> ServerHealth.NotConfigured
            saved == ServerHealth.Rejected.name -> ServerHealth.Rejected
            saved == ServerHealth.Ok.name -> ServerHealth.Ok
            else -> ServerHealth.Unknown
        }
    }

    private const val SERVER_HEALTH = "server_health"
}

internal class AppSettings(context: Context) {
    private val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var onboarded: Boolean
        get() = preferences.getBoolean(ONBOARDED, false)
        set(value) = check(preferences.edit().putBoolean(ONBOARDED, value).commit())

    private companion object {
        const val ONBOARDED = "onboarded"
    }
}

data class ActionItem(val text: String, val owner: String?, val dueDate: String?, val startMs: Long?)

/**
 * Something the user may do with a recording in another app (ADR 0046): `calendar_event`, `todo` or
 * `list`. Times are ISO 8601; a start without a time (or at 00:00 without an end) is an all-day event.
 */
data class SuggestedAction(
    val type: String,
    val title: String,
    val items: List<String>,
    val start: String?,
    val end: String?,
    val due: String?,
    val rrule: String?,
    val location: String?,
    val reason: String,
) {
    companion object {
        fun parse(json: JSONObject): SuggestedAction? = runCatching {
            val items = json.optJSONArray("items")
            SuggestedAction(
                type = json.getString("type"),
                title = json.getString("title").trim(),
                items = (0 until (items?.length() ?: 0)).map { items!!.getString(it).trim() }.filter { it.isNotEmpty() },
                start = json.text("start"),
                end = json.text("end"),
                due = json.text("due"),
                rrule = json.text("rrule"),
                location = json.text("location"),
                reason = json.optString("reason").trim(),
            ).takeIf { it.type in TYPES && it.title.isNotEmpty() }
        }.getOrNull()

        private val TYPES = setOf("calendar_event", "todo", "list")
    }
}

/** A string field, or null when it is absent, JSON null or blank. */
internal fun JSONObject.text(name: String): String? = if (isNull(name)) null else optString(name).trim().ifEmpty { null }

/** LLM enrichment of a transcript (ADR 0038, 0044, 0046). */
data class Summary(
    val summary: String,
    val actionItems: List<ActionItem>,
    val topics: List<String>,
    val suggestedActions: List<SuggestedAction> = emptyList(),
) {
    companion object {
        fun parse(json: String?): Summary? = runCatching {
            val root = JSONObject(json ?: return null)
            val items = root.optJSONArray("action_items")
            val topics = root.optJSONArray("topics")
            Summary(
                summary = root.getString("summary").trim(),
                actionItems = (0 until (items?.length() ?: 0)).map { index ->
                    val item = items!!.getJSONObject(index)
                    ActionItem(
                        text = item.getString("text").trim(),
                        owner = item.optString("owner").takeIf { !item.isNull("owner") && it.isNotBlank() },
                        dueDate = item.optString("due_date").takeIf { !item.isNull("due_date") && it.isNotBlank() },
                        startMs = if (item.isNull("start_ms")) null else item.optLong("start_ms"),
                    )
                },
                topics = (0 until (topics?.length() ?: 0)).map { topics!!.getString(it).trim() }.filter { it.isNotEmpty() },
                suggestedActions = root.optJSONArray("suggested_actions").let { actions ->
                    (0 until (actions?.length() ?: 0)).mapNotNull { SuggestedAction.parse(actions!!.getJSONObject(it)) }
                },
            ).takeIf { it.summary.isNotEmpty() }
        }.getOrNull()
    }
}

/** One recording as shown in the app. */
data class Conversation(
    val id: UUID,
    val capturedAt: Long,
    val durationMs: Long,
    val segments: Int,
    val transcript: String?,
    val incomplete: Boolean,
    /** The server confirmed the transcript and the audio was released on the phone. */
    val released: Boolean,
    /** pending, completed, failed, skipped, disabled, none (old server), or null (saved before enrichment). */
    val enrichmentStatus: String? = null,
    val summary: Summary? = null,
)

internal object Conversations {
    fun load(context: Context): List<Conversation> {
        val store = PhoneQueueStore(context)
        return try {
            store.readySessions().mapNotNull { id -> read(context, store, id) }.sortedByDescending { it.capturedAt }
        } finally {
            store.close()
        }
    }

    fun find(context: Context, id: UUID): Conversation? {
        val store = PhoneQueueStore(context)
        return try { read(context, store, id) } finally { store.close() }
    }

    private fun read(context: Context, store: PhoneQueueStore, id: UUID): Conversation? {
        val manifest = File(context.filesDir, "pending-audio/$id/manifest.json")
        if (!manifest.isFile) return null
        val json = runCatching { JSONObject(manifest.readText()) }.getOrNull()
        val segments = json?.optJSONArray("segments")
        var duration = 0L
        if (segments != null) for (index in 0 until segments.length()) {
            duration += segments.getJSONObject(index).optLong("duration_ms", 0L)
        }
        return Conversation(
            id = id,
            capturedAt = manifest.lastModified(),
            durationMs = duration,
            segments = segments?.length() ?: 0,
            transcript = store.transcript(id),
            incomplete = store.transcriptIncomplete(id) ?: (json?.optBoolean("incomplete") == true),
            released = store.isReleased(id),
            enrichmentStatus = store.enrichment(id)?.first,
            summary = Summary.parse(store.enrichment(id)?.second),
        )
    }
}
