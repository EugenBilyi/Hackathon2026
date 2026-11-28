package dev.wearable.phone.ui

import android.net.Uri
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.wearable.phone.R
import dev.wearable.phone.ServerConfigStore
import dev.wearable.phone.ServerHealth
import dev.wearable.phone.SpeechLanguageStore
import dev.wearable.phone.WatchLinkState
import dev.wearable.phone.WatchPhase
import kotlinx.coroutines.delay

private enum class Step { Welcome, Watch, Server, Done }

@Composable
internal fun OnboardingScreen(
    link: WatchLinkState,
    server: ServerHealth,
    permissionsGranted: Boolean,
    actions: PhoneActions,
    snackbar: SnackbarHostState,
    onFinish: () -> Unit,
) {
    var step by rememberSaveable { mutableStateOf(Step.Welcome) }
    var serverDialog by remember { mutableStateOf(false) }
    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp)) {
            Text(
                stringResource(R.string.step_of, step.ordinal + 1, Step.entries.size),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { (step.ordinal + 1f) / Step.entries.size },
                modifier = Modifier.fillMaxWidth(),
            )
            AnimatedContent(targetState = step, label = "onboarding", modifier = Modifier.weight(1f)) { current ->
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 40.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    when (current) {
                        Step.Welcome -> WelcomeStep()
                        Step.Watch -> WatchStep(link)
                        Step.Server -> ServerStep(server)
                        Step.Done -> DoneStep(actions)
                    }
                }
            }
            // Primary action at the bottom where the thumb is; secondary below it.
            when (step) {
                Step.Welcome -> PrimaryButton(
                    if (permissionsGranted) R.string.get_started else R.string.allow_bluetooth,
                ) { if (permissionsGranted) step = Step.Watch else actions.requestPermissions() }
                Step.Watch -> {
                    WatchPrimary(link, permissionsGranted, actions) { step = Step.Server }
                    SecondaryButton(R.string.back) { step = Step.Welcome }
                }
                Step.Server -> {
                    if (server == ServerHealth.NotConfigured) {
                        PrimaryButton(R.string.scan_setup_qr, onClick = actions::scanServerQr)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = { serverDialog = true }) { Text(stringResource(R.string.enter_manually)) }
                            TextButton(onClick = { step = Step.Done }) { Text(stringResource(R.string.skip_for_now)) }
                        }
                    } else {
                        PrimaryButton(R.string.continue_label) { step = Step.Done }
                        SecondaryButton(R.string.scan_another_qr, onClick = actions::scanServerQr)
                    }
                }
                Step.Done -> PrimaryButton(R.string.start_using, onClick = onFinish)
            }
        }
    }
    if (serverDialog) ServerEntryDialog(onDismiss = { serverDialog = false }, onSave = actions::enterServer)
}

@Composable
private fun WelcomeStep() {
    Hero(R.drawable.ic_mic, R.string.welcome_title, R.string.welcome_body)
    Spacer(Modifier.height(28.dp))
    Feature(R.drawable.ic_watch, R.string.feature_record)
    Feature(R.drawable.ic_send, R.string.feature_transfer)
    Feature(R.drawable.ic_forum, R.string.feature_read)
    Spacer(Modifier.height(12.dp))
    Text(
        stringResource(R.string.welcome_permissions),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun WatchStep(link: WatchLinkState) {
    val (title, body) = when (link.phase) {
        WatchPhase.Searching -> R.string.watch_searching_title to R.string.watch_searching_body
        WatchPhase.Connecting -> R.string.watch_connecting_title to R.string.watch_connecting_body
        WatchPhase.NeedsPairing -> R.string.watch_found_title to R.string.watch_found_body
        WatchPhase.Pairing -> R.string.watch_pairing_title to R.string.watch_pairing_body
        WatchPhase.NeedsAuthorization -> R.string.watch_authorize_title to R.string.watch_authorize_body
        WatchPhase.Authorizing -> R.string.watch_authorizing_title to R.string.watch_authorizing_body
        WatchPhase.Ready -> R.string.watch_ready_title to R.string.watch_ready_body
        WatchPhase.NotSetUp, WatchPhase.Offline -> R.string.watch_start_title to R.string.watch_start_body
    }
    Hero(R.drawable.ic_watch, title, body, done = link.phase == WatchPhase.Ready)
    Spacer(Modifier.height(24.dp))
    if (link.phase in setOf(WatchPhase.Searching, WatchPhase.Connecting, WatchPhase.Pairing, WatchPhase.Authorizing)) {
        CircularProgressIndicator()
    }
    if (link.detail.isNotBlank() && link.phase != WatchPhase.Ready) {
        Spacer(Modifier.height(16.dp))
        Text(link.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun WatchPrimary(link: WatchLinkState, permissionsGranted: Boolean, actions: PhoneActions, onNext: () -> Unit) {
    // A watch that lost its key (reinstalled app) never answers; offer to send the key again after a short wait.
    var stuck by remember { mutableStateOf(false) }
    LaunchedEffect(link.phase) {
        stuck = false
        if (link.phase == WatchPhase.Authorizing) {
            delay(8_000)
            stuck = true
        }
    }
    when {
        stuck && link.phase == WatchPhase.Authorizing -> PrimaryButton(R.string.connect_securely, onClick = actions::authorizeWatch)
        !permissionsGranted -> PrimaryButton(R.string.allow_bluetooth, onClick = actions::requestPermissions)
        link.phase == WatchPhase.Ready -> PrimaryButton(R.string.continue_label, onClick = onNext)
        link.phase == WatchPhase.NeedsPairing -> PrimaryButton(R.string.pair_watch, onClick = actions::pairWatch)
        link.phase == WatchPhase.NeedsAuthorization -> PrimaryButton(R.string.connect_securely, onClick = actions::authorizeWatch)
        link.phase in setOf(WatchPhase.Searching, WatchPhase.Connecting, WatchPhase.Pairing, WatchPhase.Authorizing) ->
            PrimaryButton(R.string.please_wait, enabled = false) {}
        else -> PrimaryButton(R.string.find_watch, onClick = actions::findWatch)
    }
}

@Composable
private fun ServerStep(server: ServerHealth) {
    val context = LocalContext.current
    val host = remember(server) { ServerConfigStore(context).get()?.server?.let { Uri.parse(it).host } }
    if (server == ServerHealth.NotConfigured || host == null) {
        Hero(R.drawable.ic_cloud, R.string.server_step_title, R.string.server_step_body)
    } else {
        Hero(R.drawable.ic_cloud, R.string.server_step_done_title, R.string.server_step_done_body, done = true)
        Spacer(Modifier.height(12.dp))
        Text(host, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun DoneStep(actions: PhoneActions) {
    val context = LocalContext.current
    var language by remember { mutableStateOf(SpeechLanguageStore(context).get()) }
    Hero(R.drawable.ic_forum, R.string.done_title, R.string.done_body, done = true)
    Spacer(Modifier.height(28.dp))
    Text(stringResource(R.string.speech_language), style = MaterialTheme.typography.titleSmall)
    Spacer(Modifier.height(4.dp))
    Text(
        stringResource(R.string.speech_language_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
    Spacer(Modifier.height(8.dp))
    val codes = listOf<String?>(null) + SpeechLanguageStore.CODES
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        codes.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { code ->
                    FilterChip(
                        selected = language == code,
                        onClick = { language = code; actions.setSpeechLanguage(code) },
                        label = { Text(languageLabel(code)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun Hero(@DrawableRes icon: Int, title: Int, body: Int, done: Boolean = false) {
    Box(
        Modifier.size(96.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(icon), contentDescription = null,
            tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(44.dp),
        )
        if (done) {
            Box(
                Modifier.align(Alignment.BottomEnd).size(30.dp).background(StatusColors.ok, CircleShape),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.surface, modifier = Modifier.size(20.dp)) }
        }
    }
    Spacer(Modifier.height(24.dp))
    Text(stringResource(title), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
    Spacer(Modifier.height(10.dp))
    Text(
        stringResource(body),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun Feature(@DrawableRes icon: Int, text: Int) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(icon), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(16.dp))
        Text(stringResource(text), style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun PrimaryButton(label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().height(52.dp)) {
        Text(stringResource(label))
    }
}

@Composable
private fun SecondaryButton(label: Int, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(48.dp)) {
        Text(stringResource(label))
    }
}
