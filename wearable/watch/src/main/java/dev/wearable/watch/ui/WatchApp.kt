package dev.wearable.watch.ui

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.CircularProgressIndicator
import androidx.wear.compose.material.CompactButton
import androidx.wear.compose.material.CompactChip
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.ListHeader
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Switch
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import androidx.wear.compose.material.ToggleChip
import androidx.wear.compose.material.Vignette
import androidx.wear.compose.material.VignettePosition
import androidx.wear.compose.material.dialog.Alert
import androidx.wear.compose.material.dialog.Dialog
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import dev.wearable.watch.AudioCaptureService
import dev.wearable.watch.BuildConfig
import dev.wearable.watch.PhoneLink
import dev.wearable.watch.R
import dev.wearable.watch.Recording
import dev.wearable.watch.Recordings
import dev.wearable.watch.TransferProgress
import dev.wearable.watch.WatchSettings
import dev.wearable.watch.WatchState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID

interface WatchActions {
    fun toggleRecording()
    fun send(id: UUID)
    fun delete(id: UUID, done: () -> Unit)
    fun setAutoSend(enabled: Boolean)
    fun dismissMessage()
}

private const val MAX_RECORDING_MS = 30 * 60 * 1000L

@Composable
fun WatchApp(ready: StateFlow<Boolean>, message: StateFlow<String?>, actions: WatchActions) {
    WearableWatchTheme {
        val navController = rememberSwipeDismissableNavController()
        val isReady by ready.collectAsState()
        val messageText by message.collectAsState()
        val recording by recordingState()
        val link by WatchState.link.collectAsState()
        val transfer by WatchState.transfer.collectAsState()
        val recordings by recordingsState()

        SwipeDismissableNavHost(navController = navController, startDestination = "home") {
            composable("home") {
                HomeScreen(
                    ready = isReady,
                    recording = recording,
                    link = link,
                    transfer = transfer,
                    waiting = recordings.size,
                    onToggle = actions::toggleRecording,
                    onRecordings = { navController.navigate("recordings") },
                    onSettings = { navController.navigate("settings") },
                )
            }
            composable("recordings") {
                RecordingsScreen(recordings, transfer, link, recording.active) { id -> navController.navigate("recording/$id") }
            }
            composable("recording/{id}") { entry ->
                val id = entry.arguments?.getString("id")?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                val item = recordings.firstOrNull { it.id == id }
                if (item == null) {
                    LaunchedEffect(Unit) { navController.popBackStack() }
                } else {
                    RecordingScreen(
                        item = item,
                        transfer = transfer,
                        canSend = link == PhoneLink.Ready && !recording.active && isReady,
                        canDelete = !recording.active && isReady && transfer?.sessionId != item.id,
                        onSend = { actions.send(item.id) },
                        onDelete = { actions.delete(item.id) { navController.popBackStack() } },
                    )
                }
            }
            composable("settings") { SettingsScreen(link, actions::setAutoSend) }
        }

        Dialog(showDialog = messageText != null, onDismissRequest = actions::dismissMessage) {
            Alert(
                title = { Text(messageText.orEmpty(), textAlign = TextAlign.Center) },
                negativeButton = {},
                positiveButton = {
                    Button(onClick = actions::dismissMessage) { Text(stringResource(R.string.ok)) }
                },
            )
        }
    }
}

data class RecordingUi(val active: Boolean, val elapsedMs: Long)

/** Capture state lives in a service without a flow; poll it cheaply while the UI is visible. */
@Composable
private fun recordingState() = produceState(RecordingUi(AudioCaptureService.isRunning, 0L)) {
    while (true) {
        val started = AudioCaptureService.startedAt
        val active = AudioCaptureService.isRunning
        value = RecordingUi(active, if (active && started > 0) android.os.SystemClock.elapsedRealtime() - started else 0L)
        delay(if (active) 250 else 500)
    }
}

@Composable
private fun recordingsState(): androidx.compose.runtime.State<List<Recording>> {
    val context = LocalContext.current
    val version by WatchState.recordingsVersion.collectAsState()
    return produceState(emptyList(), version) {
        value = withContext(Dispatchers.IO) { Recordings.list(context) }
    }
}

@Composable
private fun HomeScreen(
    ready: Boolean,
    recording: RecordingUi,
    link: PhoneLink,
    transfer: TransferProgress?,
    waiting: Int,
    onToggle: () -> Unit,
    onRecordings: () -> Unit,
    onSettings: () -> Unit,
) {
    Scaffold(timeText = { TimeText() }) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            when {
                recording.active -> CircularProgressIndicator(
                    progress = (recording.elapsedMs.toFloat() / MAX_RECORDING_MS).coerceIn(0f, 1f),
                    modifier = Modifier.fillMaxSize().padding(2.dp),
                    startAngle = 300f, endAngle = 240f,
                    indicatorColor = RecordRed,
                    trackColor = RecordRed.copy(alpha = 0.15f),
                    strokeWidth = 5.dp,
                )
                transfer != null -> CircularProgressIndicator(
                    progress = transfer.fraction,
                    modifier = Modifier.fillMaxSize().padding(2.dp),
                    startAngle = 300f, endAngle = 240f,
                    indicatorColor = MaterialTheme.colors.primary,
                    trackColor = MaterialTheme.colors.primary.copy(alpha = 0.15f),
                    strokeWidth = 5.dp,
                )
            }
            Column(Modifier.padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                StatusLine(recording, link, transfer, waiting)
                Spacer(Modifier.height(8.dp))
                val description = stringResource(if (recording.active) R.string.stop else R.string.record)
                Button(
                    onClick = onToggle,
                    enabled = ready,
                    modifier = Modifier.size(78.dp).semantics { contentDescription = description },
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = if (recording.active) RecordRed else MaterialTheme.colors.primary,
                    ),
                ) {
                    Icon(
                        painter = painterResource(if (recording.active) R.drawable.ic_stop else R.drawable.ic_mic),
                        contentDescription = null,
                        modifier = Modifier.size(if (recording.active) 30.dp else 38.dp),
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (recording.active) formatClock(recording.elapsedMs) else stringResource(R.string.tap_to_record),
                    style = if (recording.active) MaterialTheme.typography.title2 else MaterialTheme.typography.caption2,
                    color = if (recording.active) Color.White else MaterialTheme.colors.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CompactChip(
                        onClick = onRecordings,
                        enabled = !recording.active,
                        label = { Text(waiting.toString()) },
                        icon = { Icon(painterResource(R.drawable.ic_list), stringResource(R.string.recordings), Modifier.size(16.dp)) },
                        colors = ChipDefaults.secondaryChipColors(),
                    )
                    CompactButton(onClick = onSettings, colors = ButtonDefaults.secondaryButtonColors()) {
                        Icon(painterResource(R.drawable.ic_settings), stringResource(R.string.settings), Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusLine(recording: RecordingUi, link: PhoneLink, transfer: TransferProgress?, waiting: Int) {
    val (text, color) = when {
        recording.active -> stringResource(R.string.status_recording) to RecordRed
        transfer != null -> stringResource(R.string.status_sending, transfer.sent, transfer.total) to MaterialTheme.colors.primary
        link == PhoneLink.Ready -> stringResource(R.string.status_phone_connected) to ConnectedGreen
        link == PhoneLink.Connected -> stringResource(R.string.status_phone_connecting) to MaterialTheme.colors.onSurfaceVariant
        link == PhoneLink.Unavailable -> stringResource(R.string.status_bluetooth_unavailable) to WarningAmber
        waiting > 0 -> pluralStringResource(R.plurals.status_waiting_for_phone, waiting, waiting) to WarningAmber
        else -> stringResource(R.string.status_phone_away) to MaterialTheme.colors.onSurfaceVariant
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).background(color, CircleShape))
        Spacer(Modifier.width(5.dp))
        Text(text, style = MaterialTheme.typography.caption2, color = color, maxLines = 1)
    }
}

@Composable
private fun RecordingsScreen(
    recordings: List<Recording>,
    transfer: TransferProgress?,
    link: PhoneLink,
    recordingActive: Boolean,
    onOpen: (UUID) -> Unit,
) {
    val listState = rememberScalingLazyListState()
    Scaffold(
        timeText = { TimeText() },
        vignette = { Vignette(vignettePosition = VignettePosition.TopAndBottom) },
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) },
    ) {
        ScalingLazyColumn(Modifier.fillMaxSize(), state = listState) {
            item { ListHeader { Text(stringResource(R.string.recordings)) } }
            if (recordings.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.no_recordings_detail),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.caption1,
                        color = MaterialTheme.colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                }
            }
            items(recordings, key = { it.id }) { item ->
                Chip(
                    onClick = { onOpen(item.id) },
                    enabled = !recordingActive,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(formatWhen(item.createdAt), maxLines = 1) },
                    secondaryLabel = { Text(recordingState(item, transfer, link), maxLines = 1) },
                    icon = {
                        Icon(
                            painterResource(if (transfer?.sessionId == item.id) R.drawable.ic_send else R.drawable.ic_mic),
                            contentDescription = null, modifier = Modifier.size(ChipDefaults.SmallIconSize),
                        )
                    },
                    colors = ChipDefaults.secondaryChipColors(),
                )
            }
        }
    }
}

@Composable
private fun recordingState(item: Recording, transfer: TransferProgress?, link: PhoneLink): String {
    val duration = formatClock(item.durationMs)
    return when {
        transfer?.sessionId == item.id -> stringResource(R.string.recording_sending, duration, (transfer.fraction * 100).toInt())
        !item.sendable -> stringResource(R.string.recording_damaged, duration)
        item.incomplete -> stringResource(R.string.recording_incomplete, duration)
        link == PhoneLink.Ready -> stringResource(R.string.recording_queued, duration)
        else -> stringResource(R.string.recording_waiting, duration)
    }
}

@Composable
private fun RecordingScreen(
    item: Recording,
    transfer: TransferProgress?,
    canSend: Boolean,
    canDelete: Boolean,
    onSend: () -> Unit,
    onDelete: () -> Unit,
) {
    var confirmDelete by remember { mutableStateOf(false) }
    val listState = rememberScalingLazyListState()
    val sending = transfer?.sessionId == item.id
    Scaffold(timeText = { TimeText() }, positionIndicator = { PositionIndicator(scalingLazyListState = listState) }) {
        ScalingLazyColumn(Modifier.fillMaxSize(), state = listState) {
            item { ListHeader { Text(formatWhen(item.createdAt)) } }
            item {
                Text(
                    buildString {
                        append(formatClock(item.durationMs))
                        if (item.incomplete) append(" · ").append(stringResource(R.string.incomplete))
                    },
                    style = MaterialTheme.typography.title3,
                    textAlign = TextAlign.Center,
                )
            }
            if (sending) {
                item {
                    Text(
                        stringResource(R.string.status_sending, transfer!!.sent, transfer.total),
                        color = MaterialTheme.colors.primary,
                        style = MaterialTheme.typography.caption1,
                    )
                }
            }
            item {
                Chip(
                    onClick = onSend,
                    enabled = canSend && !sending && item.sendable,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.send_to_phone)) },
                    secondaryLabel = if (!canSend) {
                        { Text(stringResource(R.string.phone_not_connected)) }
                    } else null,
                    icon = { Icon(painterResource(R.drawable.ic_send), null, Modifier.size(ChipDefaults.IconSize)) },
                    colors = ChipDefaults.primaryChipColors(),
                )
            }
            item {
                Chip(
                    onClick = { confirmDelete = true },
                    enabled = canDelete,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.delete)) },
                    icon = { Icon(painterResource(R.drawable.ic_delete), null, Modifier.size(ChipDefaults.IconSize)) },
                    colors = ChipDefaults.chipColors(backgroundColor = RecordRed.copy(alpha = 0.25f)),
                )
            }
        }
    }
    Dialog(showDialog = confirmDelete, onDismissRequest = { confirmDelete = false }) {
        Alert(
            title = { Text(stringResource(R.string.delete_recording), textAlign = TextAlign.Center) },
            negativeButton = {
                Button(onClick = { confirmDelete = false }, colors = ButtonDefaults.secondaryButtonColors()) {
                    Text(stringResource(R.string.cancel))
                }
            },
            positiveButton = {
                Button(onClick = { confirmDelete = false; onDelete() }, colors = ButtonDefaults.buttonColors(backgroundColor = RecordRed)) {
                    Icon(painterResource(R.drawable.ic_delete), stringResource(R.string.delete))
                }
            },
        ) {
            Text(stringResource(R.string.delete_warning), textAlign = TextAlign.Center, style = MaterialTheme.typography.body2)
        }
    }
}

@Composable
private fun SettingsScreen(link: PhoneLink, onAutoSend: (Boolean) -> Unit) {
    val context = LocalContext.current
    val settings = remember { WatchSettings(context) }
    var autoSend by remember { mutableStateOf(settings.autoSend) }
    val listState = rememberScalingLazyListState()
    Scaffold(timeText = { TimeText() }, positionIndicator = { PositionIndicator(scalingLazyListState = listState) }) {
        ScalingLazyColumn(Modifier.fillMaxSize(), state = listState) {
            item { ListHeader { Text(stringResource(R.string.settings)) } }
            item {
                ToggleChip(
                    checked = autoSend,
                    onCheckedChange = { autoSend = it; onAutoSend(it) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.auto_send)) },
                    secondaryLabel = { Text(stringResource(R.string.auto_send_detail), maxLines = 2) },
                    toggleControl = { Switch(checked = autoSend) },
                )
            }
            item {
                Chip(
                    onClick = {},
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.phone)) },
                    secondaryLabel = {
                        Text(
                            stringResource(
                                when (link) {
                                    PhoneLink.Ready -> R.string.status_phone_connected
                                    PhoneLink.Connected -> R.string.status_phone_connecting
                                    PhoneLink.Unavailable -> R.string.status_bluetooth_unavailable
                                    PhoneLink.Waiting -> R.string.status_phone_away
                                },
                            ),
                        )
                    },
                    icon = { Icon(painterResource(R.drawable.ic_phone), null, Modifier.size(ChipDefaults.IconSize)) },
                    colors = ChipDefaults.secondaryChipColors(),
                )
            }
            item {
                Text(
                    stringResource(R.string.version, BuildConfig.VERSION_NAME),
                    style = MaterialTheme.typography.caption3,
                    color = MaterialTheme.colors.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
}

private fun formatClock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return String.format(Locale.US, "%d:%02d", total / 60, total % 60)
}

@Composable
private fun formatWhen(timestamp: Long): String {
    val context = LocalContext.current
    val time = DateUtils.formatDateTime(context, timestamp, DateUtils.FORMAT_SHOW_TIME)
    return when {
        DateUtils.isToday(timestamp) -> stringResource(R.string.today_at, time)
        DateUtils.isToday(timestamp + DateUtils.DAY_IN_MILLIS) -> stringResource(R.string.yesterday_at, time)
        else -> DateUtils.formatDateTime(context, timestamp, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH) + " " + time
    }
}
