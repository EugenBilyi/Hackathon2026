package dev.wearable.watch

import android.content.Context
import java.util.UUID

/** Survives disconnects and process death so a transfer resumes after the last ACKed segment. */
internal class TransferJournal(context: Context) {
    private val preferences = context.getSharedPreferences("transfer", Context.MODE_PRIVATE)

    var active: UUID?
        get() = preferences.getString(ACTIVE, null)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        set(value) = check(preferences.edit().apply { if (value == null) remove(ACTIVE) else putString(ACTIVE, value.toString()) }.commit())

    fun acknowledged(sessionId: UUID): Set<Int> =
        preferences.getStringSet(key(sessionId), emptySet()).orEmpty().mapNotNull { it.toIntOrNull() }.toSet()

    fun acknowledge(sessionId: UUID, index: Int) {
        val updated = acknowledged(sessionId).map(Int::toString).toSet() + index.toString()
        check(preferences.edit().putStringSet(key(sessionId), updated).commit())
    }

    fun forget(sessionId: UUID) {
        val editor = preferences.edit().remove(key(sessionId))
        if (active == sessionId) editor.remove(ACTIVE)
        check(editor.commit())
    }

    private fun key(sessionId: UUID) = "acked:$sessionId"

    private companion object {
        const val ACTIVE = "active"
    }
}
