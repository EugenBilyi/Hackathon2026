package dev.wearable.watch

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Link to the phone as the user sees it. */
enum class PhoneLink { Unavailable, Waiting, Connected, Ready }

data class TransferProgress(val sessionId: UUID, val sent: Int, val total: Int) {
    val fraction: Float get() = if (total <= 0) 0f else sent.coerceIn(0, total).toFloat() / total
}

/** Observable state for the UI; written by the BLE peripheral and the capture service. */
object WatchState {
    private val _link = MutableStateFlow(PhoneLink.Waiting)
    val link: StateFlow<PhoneLink> = _link.asStateFlow()

    private val _transfer = MutableStateFlow<TransferProgress?>(null)
    val transfer: StateFlow<TransferProgress?> = _transfer.asStateFlow()

    /** Bumped whenever recordings are created, sent or deleted. */
    private val _recordingsVersion = MutableStateFlow(0L)
    val recordingsVersion: StateFlow<Long> = _recordingsVersion.asStateFlow()

    internal fun setLink(link: PhoneLink) {
        _link.value = link
        if (link != PhoneLink.Ready) _transfer.value = null
    }

    internal fun setTransfer(progress: TransferProgress?) {
        _transfer.value = progress
    }

    internal fun recordingsChanged() = _recordingsVersion.update { it + 1 }
}

/** A stored recording on the watch, waiting to be delivered to the phone. */
data class Recording(
    val id: UUID,
    val createdAt: Long,
    val durationMs: Long,
    val segmentCount: Int,
    val incomplete: Boolean,
    /** All segment files are described; the recording can be sent. */
    val sendable: Boolean,
)

internal object Recordings {
    fun root(context: Context) = File(context.filesDir, "recordings")

    /** Newest first. The session being recorded has no `session.json` yet and is skipped. */
    fun list(context: Context): List<Recording> =
        root(context).listFiles()?.filter { it.isDirectory }?.mapNotNull { read(it) }
            ?.sortedByDescending { it.createdAt }.orEmpty()

    /** Oldest sendable recording, excluding [except]. */
    fun nextToSend(context: Context, except: UUID? = null): UUID? =
        list(context).filter { it.sendable && it.id != except }.minByOrNull { it.createdAt }?.id

    fun find(context: Context, id: UUID): Recording? = read(File(root(context), id.toString()))

    private fun read(directory: File): Recording? {
        val id = runCatching { UUID.fromString(directory.name) }.getOrNull() ?: return null
        val metadata = runCatching { JSONObject(File(directory, "session.json").readText()) }.getOrNull() ?: return null
        val segments = metadata.optJSONArray("segments")?.length() ?: 0
        return Recording(
            id = id,
            createdAt = directory.lastModified(),
            durationMs = metadata.optLong("duration_ms"),
            segmentCount = segments,
            incomplete = metadata.optBoolean("incomplete", true),
            sendable = segments > 0 && metadata.optInt("segment_count", -1) == segments,
        )
    }
}

internal class WatchSettings(context: Context) {
    private val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var autoSend: Boolean
        get() = preferences.getBoolean(AUTO_SEND, true)
        set(value) = check(preferences.edit().putBoolean(AUTO_SEND, value).commit())

    private companion object {
        const val AUTO_SEND = "auto_send"
    }
}
