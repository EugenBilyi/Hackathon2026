package dev.wearable.phone.ui

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.wearable.phone.ActionLauncher
import dev.wearable.phone.Automation
import dev.wearable.phone.Insights
import dev.wearable.phone.Loadable
import dev.wearable.phone.MemorySession
import dev.wearable.phone.R
import dev.wearable.phone.Recap
import dev.wearable.phone.RecapResult
import dev.wearable.phone.SessionCard
import dev.wearable.phone.SuggestedAction
import kotlinx.coroutines.launch
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.UUID

internal const val PERIOD_TODAY = "today"
internal const val PERIOD_WEEK = "week"

// ------------------------------------------------------------------ Recap tab content

/** Period switch, the recap, its source recordings and suggested automations (ADR 0046). */
@Composable
internal fun RecapContent(period: String, onPeriod: (String) -> Unit, onOpenSession: (UUID) -> Unit) {
    val context = LocalContext.current
    val recaps by Insights.recaps.collectAsState()
    val automations by Insights.automations.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(period) { Insights.refreshRecap(context, period) }
    LaunchedEffect(Unit) { Insights.refreshAutomations(context) }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SingleChoiceSegmentedButtonRow(Modifier.weight(1f)) {
                listOf(PERIOD_TODAY to R.string.recap_today, PERIOD_WEEK to R.string.recap_week).forEachIndexed { index, (value, label) ->
                    SegmentedButton(
                        selected = period == value,
                        onClick = { onPeriod(value) },
                        shape = SegmentedButtonDefaults.itemShape(index, 2),
                    ) { Text(stringResource(label)) }
                }
            }
            IconButton(onClick = {
                scope.launch { Insights.refreshRecap(context, period, force = true) }
                scope.launch { Insights.refreshAutomations(context, force = true) }
            }) { Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.refresh)) }
        }
        when (val state = recaps[period] ?: Loadable.Loading) {
            Loadable.Idle, Loadable.Loading -> Waiting(stringResource(R.string.recap_loading))
            is Loadable.Failed -> Note(stringResource(if (state.unavailable) R.string.recap_unavailable else R.string.recap_failed))
            is Loadable.Ready -> RecapBody(state.value, onOpenSession)
        }
        AutomationsSection(automations, onOpenSession)
    }
}

@Composable
private fun RecapBody(result: RecapResult, onOpenSession: (UUID) -> Unit) {
    val recap = result.recap
    if (recap == null) {
        Note(stringResource(if (result.period == PERIOD_TODAY) R.string.recap_empty_today else R.string.recap_empty_week))
        return
    }
    RecapCard(recap, result.sessions.size, onOpenSession)
    Section(pluralStringResource(R.plurals.recap_sources, result.sessions.size, result.sessions.size)) {
        result.sessions.asReversed().forEach { SessionRow(it) { onOpenSession(it.id) } }
    }
}

@Composable
private fun RecapCard(recap: Recap, sessions: Int, onOpenSession: (UUID) -> Unit) {
    val context = LocalContext.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(recap.headline, style = MaterialTheme.typography.titleMedium)
            recap.highlights.forEach { Bullet(it) }
            if (recap.decisions.isNotEmpty()) {
                Label(stringResource(R.string.recap_decisions))
                recap.decisions.forEach { Bullet(it) }
            }
            if (recap.openItems.isNotEmpty()) {
                Label(stringResource(R.string.recap_open_items))
                recap.openItems.forEach { item ->
                    Bullet(
                        item.text,
                        meta = listOfNotNull(item.owner, item.due?.let(::readableWhen)).joinToString(" · "),
                        onClick = item.sessionId?.let { id -> { onOpenSession(id) } },
                    )
                }
            }
            if (recap.upcoming.isNotEmpty()) {
                Label(stringResource(R.string.recap_upcoming))
                recap.upcoming.forEach { event ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            Bullet(event.title, meta = readableWhen(event.whenText),
                                onClick = event.sessionId?.let { id -> { onOpenSession(id) } })
                        }
                        if (ActionLauncher.parseStart(event.whenText) != null) {
                            IconButton(onClick = {
                                report(context, ActionLauncher.calendar(context, event.title, event.whenText, null, null, null, null))
                            }) { Icon(Icons.Default.DateRange, contentDescription = stringResource(R.string.action_add_calendar)) }
                        }
                    }
                }
            }
            Text(
                pluralStringResource(R.plurals.recap_based_on, sessions, sessions),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun AutomationsSection(state: Loadable<List<Automation>>, onOpenSession: (UUID) -> Unit) {
    val items = (state as? Loadable.Ready)?.value ?: return
    if (items.isEmpty()) return
    Section(stringResource(R.string.automations_title)) {
        Text(
            stringResource(R.string.automations_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        items.forEach { AutomationCard(it, onOpenSession) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AutomationCard(automation: Automation, onOpenSession: (UUID) -> Unit) {
    val context = LocalContext.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(if (automation.kind == "recurring_event") Icons.Default.DateRange else Icons.Default.CheckCircle,
                    contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
                Spacer(Modifier.width(10.dp))
                Text(automation.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            }
            Text(repeatLabel(context, automation), style = MaterialTheme.typography.bodyMedium)
            if (automation.reason.isNotBlank()) {
                Text(automation.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (automation.items.isNotEmpty()) {
                Text(automation.items.joinToString(", "), style = MaterialTheme.typography.bodySmall)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                automation.evidence.takeLast(4).forEach { card ->
                    SuggestionChip(onClick = { onOpenSession(card.id) }, label = { Text(shortDate(card.recordedAt)) })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { report(context, ActionLauncher.recurring(context, automation)) }) {
                    Icon(Icons.Default.DateRange, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.automation_add_recurring))
                }
                if (automation.items.isNotEmpty()) {
                    OutlinedButton(onClick = {
                        report(context, ActionLauncher.share(context, automation.title,
                            automation.items.joinToString("\n", prefix = automation.title + "\n") { "☐ $it" }))
                    }) { Text(stringResource(R.string.action_share_list)) }
                }
            }
        }
    }
}

/** "Every Monday at 07:45 · next: Mon 30 Nov" from the rule, in the phone's language. */
private fun repeatLabel(context: Context, automation: Automation): String {
    val rule = automation.rrule.split(";").associate { it.substringBefore("=") to it.substringAfter("=", "") }
    val interval = rule["INTERVAL"]?.toIntOrNull() ?: 1
    val days = rule["BYDAY"]?.split(",")?.mapNotNull { dayName(it.takeLast(2)) }.orEmpty().joinToString(", ")
    val base = when (rule["FREQ"]) {
        "WEEKLY" -> if (interval == 2) context.getString(R.string.repeat_biweekly, days) else context.getString(R.string.repeat_weekly, days)
        "MONTHLY" -> context.getString(R.string.repeat_monthly)
        "DAILY" -> context.getString(R.string.repeat_daily)
        else -> automation.rrule
    }.trim()
    val time = automation.time?.let { " · $it" }.orEmpty()
    val next = automation.nextStart?.let { " · " + context.getString(R.string.repeat_next, shortDate(it)) }.orEmpty()
    return base + time + next
}

private fun dayName(code: String): String? = mapOf(
    "MO" to java.time.DayOfWeek.MONDAY, "TU" to java.time.DayOfWeek.TUESDAY, "WE" to java.time.DayOfWeek.WEDNESDAY,
    "TH" to java.time.DayOfWeek.THURSDAY, "FR" to java.time.DayOfWeek.FRIDAY, "SA" to java.time.DayOfWeek.SATURDAY,
    "SU" to java.time.DayOfWeek.SUNDAY,
)[code]?.getDisplayName(java.time.format.TextStyle.FULL_STANDALONE, java.util.Locale.getDefault())

// ------------------------------------------------------------------ Today card on Conversations

/** Daily recap on top of the conversation list once there are recordings today (loaded automatically). */
@Composable
internal fun TodayRecapCard(hasRecordingsToday: Boolean, version: Long, onOpen: () -> Unit) {
    val context = LocalContext.current
    val recaps by Insights.recaps.collectAsState()
    LaunchedEffect(hasRecordingsToday, version) { if (hasRecordingsToday) Insights.refreshRecap(context, PERIOD_TODAY) }
    if (!hasRecordingsToday) return
    val state = recaps[PERIOD_TODAY]
    val recap = (state as? Loadable.Ready)?.value?.recap
    if (recap == null && state !is Loadable.Loading) return
    Card(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(R.string.recap_today_title), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(6.dp))
            if (recap == null) {
                Waiting(stringResource(R.string.recap_loading))
            } else {
                Text(recap.headline, style = MaterialTheme.typography.bodyLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (recap.openItems.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        pluralStringResource(R.plurals.recap_open_count, recap.openItems.size, recap.openItems.size),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

// ------------------------------------------------------------------ Suggested actions in a conversation

/** What the user can do with this recording, by its content; each one needs a tap and confirmation. */
@Composable
internal fun SuggestedActionsSection(actions: List<SuggestedAction>) {
    if (actions.isEmpty()) return
    val context = LocalContext.current
    Section(stringResource(R.string.actions_title)) {
        actions.forEach { action ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)),
            ) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(actionIcon(action), contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(action.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        val detail = actionDetail(action)
                        if (detail.isNotEmpty()) {
                            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = { report(context, ActionLauncher.run(context, action)) }) {
                        Text(stringResource(when (action.type) {
                            "calendar_event" -> R.string.action_add_calendar
                            "todo" -> R.string.action_add_todo
                            else -> R.string.action_share_list
                        }))
                    }
                }
            }
        }
    }
}

private fun actionIcon(action: SuggestedAction): ImageVector = when (action.type) {
    "calendar_event" -> Icons.Default.DateRange
    "todo" -> Icons.Default.CheckCircle
    else -> Icons.Default.ShoppingCart
}

private fun actionDetail(action: SuggestedAction): String = when (action.type) {
    "calendar_event" -> listOfNotNull(action.start?.let(::readableWhen), action.location, action.rrule?.let { "↻" })
        .joinToString(" · ")
    else -> listOfNotNull(action.due?.let(::readableWhen), action.items.takeIf { it.isNotEmpty() }?.joinToString(", "))
        .joinToString(" · ")
}

// ------------------------------------------------------------------ Recording from server memory

/** Read-only view of a recording that exists only in server memory (demo data). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MemorySessionScreen(id: UUID, onBack: () -> Unit) {
    val context = LocalContext.current
    BackHandler(onBack = onBack)
    val state by produceState<Loadable<MemorySession>>(Loadable.Loading, id) { value = Insights.memorySession(context, id) }
    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = {
                    Text((state as? Loadable.Ready)?.value?.card?.recordedAt?.let(::longDate) ?: stringResource(R.string.memory_session))
                },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back)) }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            when (val current = state) {
                Loadable.Idle, Loadable.Loading -> item { Waiting(stringResource(R.string.loading)) }
                is Loadable.Failed -> item { Note(stringResource(R.string.memory_session_failed)) }
                is Loadable.Ready -> {
                    val session = current.value
                    item {
                        Text(
                            listOfNotNull(formatDuration(session.card.durationMs), languageLabel(session.language).ifEmpty { null },
                                context.getString(R.string.memory_session_note)).joinToString(" · "),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    item { SummaryBlock(session.summary, null) }
                    session.summary?.let { summary -> item { SuggestedActionsSection(summary.suggestedActions) } }
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            session.segments.forEach { (start, text) ->
                                Row {
                                    Text(formatDuration(start), style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(44.dp).padding(top = 3.dp))
                                    Text(text, style = MaterialTheme.typography.bodyLarge)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ small pieces

@Composable
private fun SessionRow(card: SessionCard, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp)) {
        Text(shortDate(card.recordedAt), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(96.dp).padding(top = 2.dp))
        Text(card.summary ?: card.tags.joinToString(", "), style = MaterialTheme.typography.bodyMedium,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Label(title)
        content()
    }
}

@Composable
private fun Label(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Bullet(text: String, meta: String = "", onClick: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        verticalAlignment = Alignment.Top,
    ) {
        Box(Modifier.padding(top = 8.dp).size(6.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
        Spacer(Modifier.width(10.dp))
        Column {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            if (meta.isNotEmpty()) {
                Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun Waiting(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 8.dp))
}

private fun report(context: Context, opened: Boolean) {
    if (!opened) Toast.makeText(context, R.string.action_no_app, Toast.LENGTH_SHORT).show()
}

private fun shortDate(moment: OffsetDateTime): String =
    moment.atZoneSameInstant(java.time.ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", java.util.Locale.getDefault()))

private fun longDate(moment: OffsetDateTime): String =
    moment.atZoneSameInstant(java.time.ZoneId.systemDefault()).format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT))

/** An ISO date or date-time shown as a local date (and time); any other phrase as spoken. */
internal fun readableWhen(text: String): String {
    val (moment, allDay) = ActionLauncher.parseStart(text) ?: return text
    val pattern = if (allDay) "EEE d MMM" else "EEE d MMM, HH:mm"
    return moment.format(DateTimeFormatter.ofPattern(pattern, java.util.Locale.getDefault()))
}
