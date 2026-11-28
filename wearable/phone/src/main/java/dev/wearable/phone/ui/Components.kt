package dev.wearable.phone.ui

import android.content.Context
import android.text.format.DateUtils
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.wearable.phone.BackendSync
import dev.wearable.phone.Conversation
import dev.wearable.phone.R
import dev.wearable.phone.ServerHealth
import dev.wearable.phone.SpeechLanguageStore
import dev.wearable.phone.WatchLinkState
import dev.wearable.phone.WatchPhase
import java.util.Locale

internal enum class Tone { Ok, Busy, Warning, Neutral }

@Composable
internal fun toneColor(tone: Tone): Color = when (tone) {
    Tone.Ok -> StatusColors.ok
    Tone.Busy -> MaterialTheme.colorScheme.primary
    Tone.Warning -> StatusColors.warning
    Tone.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
}

/** Short user-facing label and tone for the watch link. */
@Composable
internal fun watchStatus(link: WatchLinkState): Pair<String, Tone> = when (link.phase) {
    WatchPhase.Ready -> link.receivingSegments?.let {
        stringResource(R.string.watch_receiving, it) to Tone.Busy
    } ?: (stringResource(R.string.watch_connected) to Tone.Ok)
    WatchPhase.Searching, WatchPhase.Offline -> stringResource(R.string.watch_not_nearby) to Tone.Neutral
    WatchPhase.Connecting, WatchPhase.Authorizing -> stringResource(R.string.watch_connecting) to Tone.Busy
    WatchPhase.NeedsPairing, WatchPhase.Pairing, WatchPhase.NeedsAuthorization ->
        stringResource(R.string.watch_needs_setup) to Tone.Warning
    WatchPhase.NotSetUp -> stringResource(R.string.watch_not_set_up) to Tone.Warning
}

@Composable
internal fun serverStatus(server: ServerHealth): Pair<String, Tone> = when (server) {
    ServerHealth.Ok -> stringResource(R.string.server_ready) to Tone.Ok
    ServerHealth.Unknown -> stringResource(R.string.server_configured) to Tone.Neutral
    ServerHealth.Unreachable -> stringResource(R.string.server_unreachable) to Tone.Warning
    ServerHealth.Rejected -> stringResource(R.string.server_rejected) to Tone.Warning
    ServerHealth.NotConfigured -> stringResource(R.string.server_not_set_up) to Tone.Warning
}

@Composable
internal fun StatusChip(@DrawableRes icon: Int, label: String, tone: Tone, onClick: () -> Unit) {
    AssistChip(
        onClick = onClick,
        label = { Text(label, maxLines = 1) },
        leadingIcon = {
            Box(contentAlignment = Alignment.BottomEnd) {
                Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(AssistChipDefaults.IconSize))
                Box(
                    Modifier.size(7.dp).background(toneColor(tone), CircleShape),
                )
            }
        },
    )
}

/** What the user should understand about a conversation in one or two words. */
internal enum class ConversationStage { Ready, Incomplete, Transcribing, WaitingForServer, NeedsServer }

internal fun stageOf(conversation: Conversation, server: ServerHealth): ConversationStage = when {
    conversation.transcript != null && conversation.incomplete -> ConversationStage.Incomplete
    conversation.transcript != null -> ConversationStage.Ready
    server == ServerHealth.NotConfigured || server == ServerHealth.Rejected -> ConversationStage.NeedsServer
    server == ServerHealth.Unreachable -> ConversationStage.WaitingForServer
    else -> ConversationStage.Transcribing
}

@Composable
internal fun stageLabel(stage: ConversationStage): Pair<String, Tone> = when (stage) {
    ConversationStage.Ready -> stringResource(R.string.stage_ready) to Tone.Ok
    ConversationStage.Incomplete -> stringResource(R.string.stage_incomplete) to Tone.Warning
    ConversationStage.Transcribing -> stringResource(R.string.stage_transcribing) to Tone.Busy
    ConversationStage.WaitingForServer -> stringResource(R.string.stage_waiting_server) to Tone.Warning
    ConversationStage.NeedsServer -> stringResource(R.string.stage_needs_server) to Tone.Warning
}

@Composable
internal fun StageBadge(stage: ConversationStage) {
    val (label, tone) = stageLabel(stage)
    val color = toneColor(tone)
    Row(
        Modifier.background(color.copy(alpha = 0.12f), MaterialTheme.shapes.small).padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).background(color, CircleShape))
        Spacer(Modifier.width(5.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = color, fontWeight = FontWeight.Medium)
    }
}

@Composable
internal fun InfoCard(
    @DrawableRes icon: Int,
    title: String,
    body: String,
    tone: Tone = Tone.Neutral,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (tone == Tone.Warning) StatusColors.warning.copy(alpha = 0.10f)
            else MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
        ),
    ) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(painterResource(icon), contentDescription = null, tint = toneColor(if (tone == Tone.Neutral) Tone.Busy else tone))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(2.dp))
                Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (action != null) {
                    Spacer(Modifier.height(8.dp))
                    action()
                }
            }
        }
    }
}

internal fun formatDuration(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return if (total >= 3600) String.format(Locale.US, "%d:%02d:%02d", total / 3600, total / 60 % 60, total % 60)
    else String.format(Locale.US, "%d:%02d", total / 60, total % 60)
}

internal fun formatTime(context: Context, timestamp: Long): String =
    DateUtils.formatDateTime(context, timestamp, DateUtils.FORMAT_SHOW_TIME)

@Composable
internal fun formatDay(timestamp: Long): String {
    val context = LocalContext.current
    return when {
        DateUtils.isToday(timestamp) -> stringResource(R.string.today)
        DateUtils.isToday(timestamp + DateUtils.DAY_IN_MILLIS) -> stringResource(R.string.yesterday)
        else -> DateUtils.formatDateTime(
            context, timestamp, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_ABBREV_ALL,
        )
    }
}

@Composable
internal fun languageLabel(code: String?): String {
    val labels = LocalContext.current.resources.getStringArray(R.array.speech_languages)
    return labels[SpeechLanguageStore.CODES.indexOf(code) + 1]
}

/** Transcript text without the server's gap markers, for previews and search; null when no speech was found. */
internal fun plainText(transcript: String): String? = transcript.takeUnless { it == BackendSync.NO_SPEECH }
    ?.replace(GAP_MARKER, "…")?.replace(Regex("\\s+"), " ")?.trim()

internal const val GAP_MARKER = "[gap]"
