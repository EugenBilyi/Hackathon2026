package dev.wearable.phone.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import dev.wearable.phone.Conversation
import dev.wearable.phone.Conversations
import dev.wearable.phone.PhoneEvents
import dev.wearable.phone.R
import dev.wearable.phone.ServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.util.UUID

/** Everything the screens can ask the activity to do; keeps BLE, storage and HTTP out of composables. */
interface PhoneActions {
    fun requestPermissions()
    fun findWatch()
    fun pairWatch()
    fun authorizeWatch()
    fun scanServerQr()
    fun enterServer(address: String, token: String): Boolean
    fun confirmServer(accept: Boolean)
    fun syncNow(sessionId: UUID?)
    fun delete(sessionId: UUID)
    fun deleteAll()
    fun setSpeechLanguage(code: String?)
    fun copy(text: String)
    fun share(text: String)
    fun finishOnboarding()
    fun restartOnboarding()
    fun dismissMessage()
}

enum class Tab(@StringRes val label: Int, @DrawableRes val icon: Int) {
    Conversations(R.string.tab_conversations, R.drawable.ic_forum),
    Ask(R.string.tab_ask, R.drawable.ic_ask),
    Settings(R.string.tab_settings, R.drawable.ic_settings),
}

@Composable
internal fun PhoneApp(
    onboarded: Boolean,
    pendingServer: StateFlow<ServerConfig?>,
    message: StateFlow<String?>,
    permissionsGranted: StateFlow<Boolean>,
    syncing: StateFlow<Boolean>,
    actions: PhoneActions,
) {
    WearableTheme {
        var showOnboarding by rememberSaveable { mutableStateOf(!onboarded) }
        var tab by rememberSaveable { mutableStateOf(Tab.Conversations) }
        var openConversation by rememberSaveable { mutableStateOf<String?>(null) }
        // A recording that exists only in server memory (demo data), opened from recap or automations.
        var openMemorySession by rememberSaveable { mutableStateOf<String?>(null) }
        val conversations by conversationsState()
        val link by PhoneEvents.link.collectAsState()
        val server by PhoneEvents.server.collectAsState()
        val granted by permissionsGranted.collectAsState()
        val isSyncing by syncing.collectAsState()
        val snackbar = remember { SnackbarHostState() }
        val messageText by message.collectAsState()
        val serverToConfirm by pendingServer.collectAsState()

        LaunchedEffect(messageText) {
            messageText?.let {
                snackbar.showSnackbar(it)
                actions.dismissMessage()
            }
        }

        if (showOnboarding) {
            OnboardingScreen(
                link = link,
                server = server,
                permissionsGranted = granted,
                actions = actions,
                snackbar = snackbar,
                onFinish = {
                    actions.finishOnboarding()
                    showOnboarding = false
                },
            )
        } else {
            val selected = openConversation?.let { id -> conversations.firstOrNull { it.id.toString() == id } }
            // Recap cites recordings by id: open the phone's copy when there is one, else the server's.
            val openSession: (UUID) -> Unit = { id ->
                if (conversations.any { it.id == id }) openConversation = id.toString() else openMemorySession = id.toString()
            }
            openMemorySession?.let { id ->
                MemorySessionScreen(UUID.fromString(id), onBack = { openMemorySession = null })
                return@WearableTheme
            }
            if (openConversation != null) BackHandler { openConversation = null }
            Scaffold(
                snackbarHost = { SnackbarHost(snackbar) },
                bottomBar = {
                    if (selected == null) {
                        NavigationBar {
                            Tab.entries.forEach { item ->
                                NavigationBarItem(
                                    selected = tab == item,
                                    onClick = { tab = item },
                                    icon = { Icon(painterResource(item.icon), contentDescription = null) },
                                    label = { Text(stringResource(item.label)) },
                                )
                            }
                        }
                    }
                },
            ) { padding ->
                val modifier = Modifier.padding(bottom = padding.calculateBottomPadding())
                when {
                    selected != null -> ConversationScreen(
                        conversation = selected,
                        link = link,
                        server = server,
                        syncing = isSyncing,
                        actions = actions,
                        onBack = { openConversation = null },
                    )
                    tab == Tab.Conversations -> ConversationsScreen(
                        conversations = conversations,
                        link = link,
                        server = server,
                        syncing = isSyncing,
                        actions = actions,
                        onOpen = { openConversation = it.toString() },
                        onFixWatch = { tab = Tab.Settings },
                        onOpenRecap = { tab = Tab.Ask },
                        modifier = modifier,
                    )
                    tab == Tab.Ask -> AskScreen(
                        conversations = conversations,
                        onOpen = { openConversation = it.toString() },
                        onOpenSession = openSession,
                        modifier = modifier,
                    )
                    else -> SettingsScreen(
                        link = link,
                        server = server,
                        permissionsGranted = granted,
                        hasConversations = conversations.isNotEmpty(),
                        actions = actions,
                        onSetUpWatch = {
                            actions.restartOnboarding()
                            showOnboarding = true
                        },
                        modifier = modifier,
                    )
                }
            }
            // The opened conversation was deleted.
            if (openConversation != null && selected == null && conversations.isNotEmpty()) {
                LaunchedEffect(conversations) { openConversation = null }
            }
        }

        serverToConfirm?.let { config ->
            AlertDialog(
                onDismissRequest = { actions.confirmServer(false) },
                icon = { Icon(painterResource(R.drawable.ic_cloud), contentDescription = null) },
                title = { Text(stringResource(R.string.confirm_server_title)) },
                text = { Text(stringResource(R.string.confirm_server, Uri.parse(config.server).host.orEmpty())) },
                confirmButton = { TextButton(onClick = { actions.confirmServer(true) }) { Text(stringResource(R.string.use_server)) } },
                dismissButton = { TextButton(onClick = { actions.confirmServer(false) }) { Text(stringResource(R.string.cancel)) } },
            )
        }
    }
}

/** Reloads conversations when storage changes, and every few seconds while transcripts are pending. */
@Composable
private fun conversationsState() = run {
    val context = LocalContext.current
    val version by PhoneEvents.sessions.collectAsState()
    produceState(emptyList<Conversation>(), version) {
        while (true) {
            value = withContext(Dispatchers.IO) { Conversations.load(context) }
            delay(if (value.any { it.transcript == null }) 3_000 else 15_000)
        }
    }
}
