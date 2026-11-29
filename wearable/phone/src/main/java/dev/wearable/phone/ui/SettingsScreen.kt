package dev.wearable.phone.ui

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.wearable.phone.BuildConfig
import dev.wearable.phone.R
import dev.wearable.phone.ServerConfigStore
import dev.wearable.phone.ServerHealth
import dev.wearable.phone.SpeechLanguageStore
import dev.wearable.phone.WatchLinkState
import dev.wearable.phone.WatchPhase
import dev.wearable.protocol.BleProtocol

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScreen(
    link: WatchLinkState,
    server: ServerHealth,
    permissionsGranted: Boolean,
    hasConversations: Boolean,
    actions: PhoneActions,
    onSetUpWatch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var language by remember { mutableStateOf(SpeechLanguageStore(context).get()) }
    var languageDialog by remember { mutableStateOf(false) }
    var serverDialog by remember { mutableStateOf(false) }
    var deleteAllDialog by remember { mutableStateOf(false) }
    val host = remember(server) { ServerConfigStore(context).get()?.server?.let { Uri.parse(it).host } }
    val (watchLabel, watchTone) = watchStatus(link)
    val (serverLabel, serverTone) = serverStatus(server)

    Scaffold(
        modifier = modifier,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = { TopAppBar(title = { Text(stringResource(R.string.tab_settings)) }) },
    ) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            item { SectionHeader(R.string.section_watch) }
            item {
                ListItem(
                    leadingContent = { Icon(painterResource(R.drawable.ic_watch), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.watch)) },
                    supportingContent = { Text(watchLabel, color = toneColor(watchTone)) },
                    trailingContent = {
                        when {
                            !permissionsGranted -> FilledTonalButton(onClick = actions::requestPermissions) {
                                Text(stringResource(R.string.allow))
                            }
                            link.phase == WatchPhase.Offline -> FilledTonalButton(onClick = actions::findWatch) {
                                Text(stringResource(R.string.reconnect))
                            }
                            link.phase == WatchPhase.NeedsAuthorization || link.phase == WatchPhase.Authorizing ->
                                FilledTonalButton(onClick = actions::authorizeWatch) { Text(stringResource(R.string.connect)) }
                        }
                    },
                )
            }
            item {
                ListItem(
                    modifier = Modifier.clickable(onClick = onSetUpWatch),
                    headlineContent = { Text(stringResource(R.string.set_up_watch)) },
                    supportingContent = { Text(stringResource(R.string.set_up_watch_detail)) },
                )
            }

            item { SectionHeader(R.string.section_transcription) }
            item {
                ListItem(
                    modifier = Modifier.clickable { languageDialog = true },
                    leadingContent = { Icon(painterResource(R.drawable.ic_mic), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.speech_language)) },
                    supportingContent = {
                        Column {
                            Text(languageLabel(language), color = MaterialTheme.colorScheme.primary)
                            Text(stringResource(R.string.speech_language_hint))
                        }
                    },
                )
            }

            item { SectionHeader(R.string.section_server) }
            item {
                ListItem(
                    leadingContent = { Icon(painterResource(R.drawable.ic_cloud), contentDescription = null) },
                    headlineContent = { Text(host ?: stringResource(R.string.server_not_set_up)) },
                    supportingContent = { Text(serverLabel, color = toneColor(serverTone)) },
                )
            }
            item {
                ListItem(
                    modifier = Modifier.clickable(onClick = actions::scanServerQr),
                    leadingContent = { Icon(painterResource(R.drawable.ic_qr), contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.scan_setup_qr)) },
                    supportingContent = { Text(stringResource(R.string.scan_setup_qr_detail)) },
                )
            }
            item {
                ListItem(
                    modifier = Modifier.clickable { serverDialog = true },
                    headlineContent = { Text(stringResource(R.string.enter_server_manually)) },
                )
            }

            item { SectionHeader(R.string.section_data) }
            item {
                ListItem(
                    modifier = Modifier.clickable(enabled = hasConversations) { deleteAllDialog = true },
                    leadingContent = { Icon(painterResource(R.drawable.ic_delete), contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                    headlineContent = { Text(stringResource(R.string.delete_all), color = MaterialTheme.colorScheme.error) },
                    supportingContent = { Text(stringResource(R.string.delete_all_detail)) },
                )
            }
            item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
            item {
                Text(
                    stringResource(R.string.about_line, BuildConfig.VERSION_NAME, BleProtocol.VERSION),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            if (link.detail.isNotBlank()) {
                item {
                    Text(
                        stringResource(R.string.link_detail, link.detail),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }

    if (languageDialog) {
        LanguageDialog(language, onDismiss = { languageDialog = false }) {
            language = it
            actions.setSpeechLanguage(it)
            languageDialog = false
        }
    }
    if (serverDialog) ServerEntryDialog(onDismiss = { serverDialog = false }, onSave = actions::enterServer)
    if (deleteAllDialog) {
        AlertDialog(
            onDismissRequest = { deleteAllDialog = false },
            icon = { Icon(painterResource(R.drawable.ic_delete), contentDescription = null) },
            title = { Text(stringResource(R.string.delete_all_title)) },
            text = { Text(stringResource(R.string.delete_all_body)) },
            confirmButton = {
                TextButton(onClick = { deleteAllDialog = false; actions.deleteAll() }) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleteAllDialog = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun SectionHeader(title: Int) {
    Text(
        stringResource(title),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
    )
}

@Composable
internal fun LanguageDialog(current: String?, onDismiss: () -> Unit, onSelect: (String?) -> Unit) {
    val codes = listOf<String?>(null) + SpeechLanguageStore.CODES
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.speech_language)) },
        text = {
            Column {
                Text(
                    stringResource(R.string.speech_language_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                codes.forEach { code ->
                    Row(
                        Modifier.fillMaxWidth()
                            .selectable(selected = code == current, role = Role.RadioButton) { onSelect(code) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RadioButton(selected = code == current, onClick = null)
                        Text(languageLabel(code))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}

@Composable
internal fun ServerEntryDialog(onDismiss: () -> Unit, onSave: (String, String) -> Boolean) {
    var address by remember { mutableStateOf("https://") }
    var token by remember { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(painterResource(R.drawable.ic_cloud), contentDescription = null) },
        title = { Text(stringResource(R.string.enter_server_manually)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it; error = false },
                    label = { Text(stringResource(R.string.server_address)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it; error = false },
                    label = { Text(stringResource(R.string.server_token)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    isError = error,
                    supportingText = if (error) {
                        { Text(stringResource(R.string.invalid_server)) }
                    } else null,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (onSave(address, token)) { token = ""; onDismiss() } else error = true
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
