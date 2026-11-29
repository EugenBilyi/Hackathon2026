package dev.wearable.phone.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.wearable.phone.Conversation
import dev.wearable.phone.R
import dev.wearable.phone.ServerHealth
import dev.wearable.phone.SpeechLanguageStore
import dev.wearable.phone.WatchLinkState
import dev.wearable.phone.WatchPhase
import java.util.Calendar
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConversationsScreen(
    conversations: List<Conversation>,
    link: WatchLinkState,
    server: ServerHealth,
    syncing: Boolean,
    actions: PhoneActions,
    onOpen: (UUID) -> Unit,
    onFixWatch: () -> Unit,
    onOpenRecap: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val today = dayStart(System.currentTimeMillis())
    // Recordings of today whose summary is settled; a new one refreshes the daily recap.
    val settledToday = conversations.count {
        dayStart(it.capturedAt) == today && it.transcript != null && it.enrichmentStatus != SUMMARY_PENDING
    }
    Scaffold(
        modifier = modifier,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = syncing,
            onRefresh = { actions.syncNow(null) },
            modifier = Modifier.padding(padding).fillMaxSize(),
        ) {
            LazyColumn(
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                item { StatusRow(link, server, onFixWatch) }
                if (server == ServerHealth.Ok || server == ServerHealth.Unknown) {
                    item { TodayRecapCard(settledToday > 0, settledToday.toLong(), onOpenRecap) }
                }
                link.receivingSegments?.let { segments ->
                    item {
                        InfoCard(
                            icon = R.drawable.ic_watch,
                            title = stringResource(R.string.receiving_title),
                            body = stringResource(R.string.receiving_body, formatDuration(segments * 10_000L)),
                            tone = Tone.Busy,
                        ) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    }
                }
                if (server == ServerHealth.Rejected) {
                    item {
                        InfoCard(
                            icon = R.drawable.ic_cloud,
                            title = stringResource(R.string.server_rejected),
                            body = stringResource(R.string.server_rejected_body),
                            tone = Tone.Warning,
                        ) { TextButton(onClick = actions::scanServerQr) { Text(stringResource(R.string.scan_setup_qr)) } }
                    }
                }
                if (conversations.isEmpty()) {
                    item { EmptyConversations(link) }
                }
                conversations.groupBy { dayStart(it.capturedAt) }.forEach { (day, items) ->
                    item(key = "day-$day") {
                        Text(
                            formatDay(day),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 10.dp, start = 4.dp),
                        )
                    }
                    items(items, key = { it.id }) { conversation ->
                        ConversationCard(conversation, stageOf(conversation, server)) { onOpen(conversation.id) }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusRow(link: WatchLinkState, server: ServerHealth, onFix: () -> Unit) {
    val context = LocalContext.current
    val (watchLabel, watchTone) = watchStatus(link)
    val (serverLabel, serverTone) = serverStatus(server)
    val language = remember(link, server) { SpeechLanguageStore(context).get() }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusChip(R.drawable.ic_watch, watchLabel, watchTone, onFix)
        StatusChip(R.drawable.ic_cloud, serverLabel, serverTone, onFix)
        StatusChip(R.drawable.ic_mic, stringResource(R.string.language_chip, languageLabel(language)), Tone.Neutral, onFix)
    }
}

@Composable
private fun EmptyConversations(link: WatchLinkState) {
    Column(
        Modifier.fillMaxWidth().padding(top = 72.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            painterResource(R.drawable.ic_mic), contentDescription = null,
            tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(56.dp),
        )
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.empty_title), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(if (link.phase == WatchPhase.Ready) R.string.empty_body_ready else R.string.empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ConversationCard(conversation: Conversation, stage: ConversationStage, onClick: () -> Unit) {
    val context = LocalContext.current
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
    ) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(Modifier.widthIn(min = 48.dp)) {
                Text(formatTime(context, conversation.capturedAt), style = MaterialTheme.typography.titleSmall)
                Text(
                    formatDuration(conversation.durationMs),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Column(Modifier.weight(1f)) {
                // The LLM summary is the best title; until it exists, the opening of the transcript.
                val summary = conversation.summary
                val text = summary?.summary ?: conversation.transcript?.let { plainText(it) ?: stringResource(R.string.no_speech) }
                Text(
                    text ?: stringResource(R.string.new_recording),
                    style = if (text == null) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (summary != null && (summary.actionItems.isNotEmpty() || summary.topics.isNotEmpty())) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        listOfNotNull(
                            summary.actionItems.size.takeIf { it > 0 }?.let {
                                pluralStringResource(R.plurals.action_items_count, it, it)
                            },
                            summary.topics.take(3).joinToString(", ").ifEmpty { null },
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (stage != ConversationStage.Ready) {
                    Spacer(Modifier.height(8.dp))
                    StageBadge(stage)
                } else if (conversation.enrichmentStatus == SUMMARY_PENDING) {
                    Spacer(Modifier.height(8.dp))
                    SummarizingBadge()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConversationScreen(
    conversation: Conversation,
    link: WatchLinkState,
    server: ServerHealth,
    syncing: Boolean,
    actions: PhoneActions,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val stage = stageOf(conversation, server)
    var menu by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val transcript = conversation.transcript
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                title = {
                    Column {
                        Text(formatDay(conversation.capturedAt), style = MaterialTheme.typography.titleMedium)
                        Text(
                            formatTime(context, conversation.capturedAt),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    val shareable = transcript?.let(::plainText)?.let { text -> shareText(conversation.summary, text) }
                    if (shareable != null) {
                        IconButton(onClick = { actions.copy(shareable) }) {
                            Icon(painterResource(R.drawable.ic_copy), contentDescription = stringResource(R.string.copy))
                        }
                        IconButton(onClick = { actions.share(shareable) }) {
                            Icon(Icons.Default.Share, contentDescription = stringResource(R.string.share_transcript))
                        }
                    }
                    IconButton(onClick = { menu = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.more))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        if (transcript == null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.retry_upload)) },
                                leadingIcon = { Icon(Icons.Default.Refresh, contentDescription = null) },
                                onClick = { menu = false; actions.syncNow(conversation.id) },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.delete_conversation)) },
                            leadingIcon = { Icon(painterResource(R.drawable.ic_delete), contentDescription = null) },
                            onClick = { menu = false; confirmDelete = true },
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    pluralStringResource(R.plurals.conversation_meta, conversation.segments, formatDuration(conversation.durationMs), conversation.segments),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(10.dp))
                StageBadge(stage)
            }
            if (transcript == null) {
                PendingTranscript(stage, syncing) { actions.syncNow(conversation.id) }
            } else {
                if (conversation.incomplete) {
                    InfoCard(
                        icon = R.drawable.ic_mic,
                        title = stringResource(R.string.incomplete_title),
                        body = stringResource(R.string.incomplete_body),
                        tone = Tone.Warning,
                    )
                }
                SummarySection(conversation)
                if (plainText(transcript) == null) {
                    InfoCard(icon = R.drawable.ic_mic, title = stringResource(R.string.no_speech), body = stringResource(R.string.no_speech_body))
                } else SelectionContainer {
                    Text(
                        transcriptText(transcript),
                        style = MaterialTheme.typography.bodyLarge.copy(lineHeight = MaterialTheme.typography.bodyLarge.lineHeight * 1.15f),
                    )
                }
                if (conversation.released) {
                    Text(
                        stringResource(R.string.audio_released),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            icon = { Icon(painterResource(R.drawable.ic_delete), contentDescription = null) },
            title = { Text(stringResource(R.string.delete_conversation_title)) },
            text = {
                Text(stringResource(if (conversation.released) R.string.delete_conversation_body else R.string.delete_pending_body))
            },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; actions.delete(conversation.id); onBack() }) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun PendingTranscript(stage: ConversationStage, syncing: Boolean, onRetry: () -> Unit) {
    val (title, body) = when (stage) {
        ConversationStage.NeedsServer -> R.string.pending_needs_server_title to R.string.pending_needs_server_body
        ConversationStage.WaitingForServer -> R.string.pending_waiting_title to R.string.pending_waiting_body
        else -> R.string.pending_transcribing_title to R.string.pending_transcribing_body
    }
    InfoCard(
        icon = R.drawable.ic_cloud,
        title = stringResource(title),
        body = stringResource(body),
        tone = if (stage == ConversationStage.Transcribing) Tone.Busy else Tone.Warning,
    ) {
        if (syncing) {
            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        } else {
            FilledTonalButton(onClick = onRetry) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.retry_now))
            }
        }
    }
}

/** Shows `[gap]` markers from the server as a visible, non-alarming note inside the text. */
@Composable
private fun transcriptText(transcript: String): AnnotatedString {
    val gapLabel = stringResource(R.string.gap_marker)
    val gapStyle = SpanStyle(color = StatusColors.warning, fontStyle = FontStyle.Italic)
    return buildAnnotatedString {
        transcript.split(GAP_MARKER).forEachIndexed { index, part ->
            if (index > 0) withStyle(gapStyle) { append(" $gapLabel ") }
            append(part.trim())
        }
    }
}

private fun dayStart(timestamp: Long): Long = Calendar.getInstance().apply {
    timeInMillis = timestamp
    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis
