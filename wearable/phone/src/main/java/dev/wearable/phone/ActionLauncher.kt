package dev.wearable.phone

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Hands a suggested action to another app (ADR 0046). Nothing is created silently: the calendar
 * opens its own "new event" screen and sharing opens the chooser, so the user confirms there.
 * n8n can later become one more target behind the same buttons.
 */
internal object ActionLauncher {
    /** Opens the calendar's new-event screen; returns false when no calendar app is installed. */
    fun calendar(
        context: Context,
        title: String,
        begins: String,
        end: String?,
        rrule: String?,
        location: String?,
        description: String?,
        defaultMinutes: Long = 60,
    ): Boolean {
        val (begin, allDay) = parseStart(begins) ?: return false
        val finish = end?.let { parseStart(it)?.first }?.takeIf { it.isAfter(begin) }
            ?: if (allDay) begin.plusDays(1) else begin.plusMinutes(defaultMinutes)
        val intent = Intent(Intent.ACTION_INSERT)
            .setData(CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, title)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin.toInstant().toEpochMilli())
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, finish.toInstant().toEpochMilli())
            .putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, allDay)
        location?.let { intent.putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
        description?.let { intent.putExtra(CalendarContract.Events.DESCRIPTION, it) }
        rrule?.let { intent.putExtra(CalendarContract.Events.RRULE, it) }
        return launch(context, intent)
    }

    /** Shares text through the chooser (to-do apps, notes, messengers). */
    fun share(context: Context, title: String, text: String): Boolean {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, title)
            .putExtra(Intent.EXTRA_TITLE, title)
            .putExtra(Intent.EXTRA_TEXT, text)
        return launch(context, Intent.createChooser(send, title))
    }

    fun run(context: Context, action: SuggestedAction): Boolean {
        if (action.type != "calendar_event") return share(context, action.title, listText(action))
        val start = action.start ?: return false
        return calendar(context, action.title, start, action.end, action.rrule, action.location, action.reason.ifBlank { null })
    }

    /** "Title" and the entries as a checklist; a due date goes on its own line. */
    fun listText(action: SuggestedAction): String = buildString {
        append(action.title)
        action.due?.let { append(" (").append(it.take(16).replace('T', ' ')).append(')') }
        append('\n')
        val entries = action.items.ifEmpty { listOf(action.title) }
        entries.forEach { append("☐ ").append(it).append('\n') }
    }.trimEnd()

    /** Next occurrence of a recurring automation as a calendar event with its rule. */
    fun recurring(context: Context, automation: Automation): Boolean {
        val start = automation.nextStart ?: return false
        if (automation.kind == "recurring_task" && automation.time == null) {
            return calendar(context, automation.title, start.toLocalDate().toString(), null, automation.rrule, null,
                (listOf(automation.reason) + automation.items.map { "☐ $it" }).joinToString("\n"))
        }
        return calendar(context, automation.title, start.toString(), null, automation.rrule, null,
            (listOf(automation.reason) + automation.items.map { "☐ $it" }).joinToString("\n"),
            defaultMinutes = (automation.durationMinutes ?: 30).toLong())
    }

    private fun launch(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

    /** ISO date (all day), date-time with offset, or local date-time; midnight without a time is all day too. */
    internal fun parseStart(text: String): Pair<ZonedDateTime, Boolean>? {
        val zone = ZoneId.systemDefault()
        runCatching { return LocalDate.parse(text).atStartOfDay(zone) to true }
        val moment = runCatching { OffsetDateTime.parse(text).atZoneSameInstant(zone) }.getOrNull()
            ?: runCatching { LocalDateTime.parse(text).atZone(zone) }.getOrNull()
            ?: return null
        return if (moment.toLocalTime() == LocalTime.MIDNIGHT) moment.toLocalDate().atStartOfDay(zone) to true else moment to false
    }
}
