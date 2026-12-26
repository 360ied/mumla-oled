/*
 * Copyright (C) 2026 Brian Zhu
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package se.lublin.mumla.ui

import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.cert.X509Certificate
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import se.lublin.humla.client.ClientError
import se.lublin.humla.model.Server
import se.lublin.humla.net.HostNames
import se.lublin.humla.protobuf.Mumble
import se.lublin.mumla.AppContainer
import se.lublin.mumla.R
import se.lublin.mumla.Settings
import se.lublin.mumla.app.ConnectionScreenTransition
import se.lublin.mumla.app.ConnectionUi
import se.lublin.mumla.app.MainViewModel
import se.lublin.mumla.app.TrustPrompt
import se.lublin.mumla.app.connectionScreenTransition
import se.lublin.mumla.feature.displayMessage

/** Every screen of the app; the settings pages sit under [SETTINGS]. */
enum class Screen(val title: Int, val connectedOnly: Boolean = false, val page: SettingsPage? = null) {
    SERVERS(R.string.drawer_favorites),
    CHANNELS(R.string.drawer_server, connectedOnly = true),
    PINNED(R.string.drawer_pinned, connectedOnly = true),
    INFO(R.string.information, connectedOnly = true),
    TOKENS(R.string.drawer_tokens, connectedOnly = true),
    SETTINGS(R.string.action_settings),
    SETTINGS_GENERAL(R.string.general, page = SettingsPage.GENERAL),
    SETTINGS_AUTHENTICATION(R.string.authentication, page = SettingsPage.AUTHENTICATION),
    SETTINGS_AUDIO(R.string.audio, page = SettingsPage.AUDIO),
    SETTINGS_APPEARANCE(R.string.appearance, page = SettingsPage.APPEARANCE),
    SETTINGS_ABOUT(R.string.about, page = SettingsPage.ABOUT),
    CRASH_REPORTS(R.string.crash_reports),
}

/** The back stack: a drawer screen at the bottom, pages pushed above it. */
class Nav(initial: List<Screen>) {
    val stack = mutableStateListOf<Screen>().apply { addAll(initial.ifEmpty { listOf(Screen.SERVERS) }) }
    val top: Screen get() = stack.last()

    fun reset(screen: Screen) {
        stack.clear()
        stack.add(screen)
    }

    fun push(screen: Screen) {
        stack.add(screen)
    }

    fun pop() {
        if (stack.size > 1) stack.removeAt(stack.size - 1)
    }
}

/** State the activity drives from intents, permissions, and startup. */
class AppState(nav: Nav) {
    val nav = nav
    var edit by mutableStateOf<EditRequest?>(null)
    var switchTo by mutableStateOf<Server?>(null)
    var firstRun by mutableStateOf(false)
    var generating by mutableStateOf(false)
    var serversVersion by mutableStateOf(0)
    /** Whether the connected screen is showing its chat page. */
    var chatTab by mutableStateOf(false)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(
    container: AppContainer,
    app: AppState,
    main: MainViewModel,
    onConnect: (Server) -> Unit,
    onServerEdited: (EditAction, Server) -> Unit,
    onGenerateFirstCertificate: () -> Unit,
    onFirstRunDismissed: () -> Unit,
) {
    val nav = app.nav
    val context = LocalContext.current
    val connection by main.connection.collectAsStateWithLifecycle()
    val connected = connection is ConnectionUi.Connected
    val prefs by container.settingsRepository.state.collectAsStateWithLifecycle()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var confirmDisconnect by remember { mutableStateOf(false) }

    val channelVm = viewModel { container.channelViewModel() }
    val listVm = viewModel { container.channelListViewModel() }
    val chatVm = viewModel { container.chatViewModel(channelVm.chatTargetDisplay) }
    val infoVm = viewModel { container.serverInfoViewModel() }

    // Opening the drawer must not leave push-to-talk held.
    LaunchedEffect(drawer.targetValue) { if (drawer.targetValue == DrawerValue.Open) main.talkKeyCancel() }

    val sessionScreen = if (prefs.snapshot.startUpInPinnedMode) Screen.PINNED else Screen.CHANNELS

    // Open the session on connect; leave session screens when it ends.
    var lastConnection by remember { mutableStateOf(connection) }
    LaunchedEffect(connection) {
        when (connectionScreenTransition(lastConnection, connection)) {
            ConnectionScreenTransition.OPEN_SESSION ->
                if (nav.stack.all { it == Screen.SERVERS || it.connectedOnly }) nav.reset(sessionScreen)
            ConnectionScreenTransition.SHOW_FAVOURITES ->
                if (nav.stack.any { it.connectedOnly }) nav.reset(Screen.SERVERS)
            ConnectionScreenTransition.NONE -> Unit
        }
        lastConnection = connection
    }

    val crashId by main.crashReportId.collectAsStateWithLifecycle()
    val crashPrompt = stringResource(R.string.crash_prompt)
    val crashView = stringResource(R.string.crash_view)
    LaunchedEffect(crashId) {
        val id = crashId ?: return@LaunchedEffect
        main.markCrashReportSeen(id)
        val result = snackbar.showSnackbar(crashPrompt, crashView, duration = SnackbarDuration.Indefinite)
        if (result == SnackbarResult.ActionPerformed) nav.push(Screen.CRASH_REPORTS)
    }

    // Settings opened from the drawer return home, as the old activity did.
    val atSettingsRoot = nav.stack.size == 1 && nav.top != Screen.SERVERS && !nav.top.connectedOnly
    val chatTarget by channelVm.chatTargetDisplay.collectAsStateWithLifecycle()
    val onSession = connected && (nav.top == Screen.CHANNELS || nav.top == Screen.PINNED)
    BackHandler(enabled = nav.stack.size > 1) { nav.pop() }
    BackHandler(enabled = nav.stack.size == 1 && connected && !atSettingsRoot) { confirmDisconnect = true }
    BackHandler(enabled = atSettingsRoot) { nav.reset(if (connected) sessionScreen else Screen.SERVERS) }
    BackHandler(enabled = onSession && chatTarget.target != null) { channelVm.setChatTarget(null) }

    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            Drawer(connection) { screen ->
                scope.launch { drawer.close() }
                nav.reset(screen)
            }
        },
    ) {
        Scaffold(
            topBar = {
                if (onSession && chatTarget.target != null) {
                    ChatTargetBar(chatTarget.name) { channelVm.setChatTarget(null) }
                } else {
                    TopAppBar(
                        title = {
                            Text(
                                stringResource(nav.top.title),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        navigationIcon = {
                            if (nav.stack.size > 1) {
                                IconButton(onClick = { nav.pop() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) }
                            } else {
                                IconButton(onClick = { scope.launch { drawer.open() } }) { Icon(Icons.Default.Menu, null) }
                            }
                        },
                        actions = {
                            when (nav.top) {
                                Screen.SERVERS -> ServersActions { app.edit = it }
                                Screen.CHANNELS, Screen.PINNED ->
                                    if (app.chatTab) ChatActions(chatVm) else ChannelActions(listVm)
                                else -> Unit
                            }
                            Overflow(container, nav.top, connected, channelVm, main)
                        },
                        expandedHeight = 56.dp,
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            navigationIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            actionIconContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                    )
                }
            },
            snackbarHost = { SnackbarHost(snackbar) },
        ) { padding ->
            Column(Modifier.padding(padding).consumeWindowInsets(padding).imePadding().fillMaxSize()) {
                val screen = nav.top
                when (screen) {
                    Screen.SERVERS -> ServersScreen(container, app.serversVersion, onConnect) { app.edit = it }
                    Screen.CHANNELS, Screen.PINNED ->
                        if (connected) {
                            ChannelScreen(container, channelVm, listVm, chatVm, screen == Screen.PINNED) {
                                app.chatTab = it
                            }
                        }
                    Screen.INFO -> ServerInfoScreen(infoVm)
                    Screen.TOKENS -> (connection as? ConnectionUi.Connected)?.let {
                        TokensScreen(container, it.target.server.serverId)
                    }
                    Screen.SETTINGS -> SettingsRoot { page -> nav.push(Screen.entries.first { it.page == page }) }
                    Screen.CRASH_REPORTS -> CrashReportsScreen()
                    else -> SettingsPageScreen(container, screen.page!!) { nav.push(Screen.CRASH_REPORTS) }
                }
            }
        }
    }

    // Dialogs.
    app.edit?.let { request ->
        key(request) {
            ServerEditDialog(request, prefs.snapshot.defaultUsername, onServerEdited) { app.edit = null }
        }
    }
    app.switchTo?.let { server ->
        ConfirmDialog(
            message = stringResource(R.string.reconnect_dialog_message),
            confirmText = stringResource(R.string.connect),
            onConfirm = { main.confirmSwitch(server) },
            onDismiss = { app.switchTo = null },
        )
    }
    if (confirmDisconnect) {
        ConfirmDialog(
            message = stringResource(R.string.disconnectSure, connection.serverName ?: ""),
            onConfirm = {
                main.disconnect()
                nav.reset(Screen.SERVERS)
            },
            onDismiss = { confirmDisconnect = false },
        )
    }
    if (app.firstRun) {
        AlertDialog(
            onDismissRequest = onFirstRunDismissed,
            title = { Text(stringResource(R.string.first_run_generate_certificate_title)) },
            text = { Text(stringResource(R.string.first_run_generate_certificate)) },
            confirmButton = { TextButton(onClick = onGenerateFirstCertificate) { Text(stringResource(R.string.generate)) } },
            dismissButton = { CancelButton(onFirstRunDismissed) },
        )
    }
    if (app.generating) {
        ProgressDialog(stringResource(R.string.generateCertProgress))
    }
    ConnectionDialogs(main, connection)
    TrustDialog(main)
    val denied by main.permissionDenied.collectAsStateWithLifecycle()
    denied?.let { reason ->
        AlertDialog(
            onDismissRequest = { main.dismissPermissionDenied() },
            title = { Text(stringResource(R.string.perm_denied)) },
            text = { Text(reason) },
            confirmButton = {
                TextButton(onClick = { main.dismissPermissionDenied() }) { Text(stringResource(android.R.string.ok)) }
            },
        )
    }
}

/** The old 240dp list drawer: a logo strip, flat rows, session rows greyed out while disconnected. */
@Composable
private fun Drawer(connection: ConnectionUi, onSelect: (Screen) -> Unit) {
    val connected = connection is ConnectionUi.Connected
    val chrome = LocalMumlaChrome.current
    Column(
        Modifier
            .width(240.dp)
            .fillMaxHeight()
            .background(chrome.drawer)
            .windowInsetsPadding(WindowInsets.systemBars)
            .verticalScroll(rememberScrollState()),
    ) {
        Row(Modifier.fillMaxWidth().padding(2.dp), verticalAlignment = Alignment.CenterVertically) {
            Image(
                drawablePainter(R.drawable.ic_launcher_foreground),
                stringResource(R.string.app_name),
                Modifier.size(64.dp),
            )
            Text(
                stringResource(R.string.app_name),
                Modifier.padding(start = 8.dp),
                color = chrome.drawerContent,
                fontSize = 20.sp,
                fontWeight = FontWeight.Medium,
            )
        }
        DrawerHeader(
            if (connected) {
                val server = (connection as ConnectionUi.Connected).target.server
                server.name?.takeIf { it.isNotEmpty() } ?: server.host ?: ""
            } else {
                stringResource(R.string.drawer_not_connected)
            },
        )
        @Composable
        fun item(screen: Screen, label: Int, icon: Int, enabled: Boolean = true) {
            val color = chrome.drawerContent.copy(alpha = if (enabled) 1f else 0x55 / 255f)
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(enabled = enabled) { onSelect(screen) }
                    .padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(drawablePainter(icon), null, Modifier.size(32.dp).padding(4.dp), tint = color)
                Text(
                    stringResource(label),
                    Modifier.padding(start = 8.dp),
                    color = color,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Light,
                )
            }
        }
        item(Screen.CHANNELS, R.string.drawer_server, R.drawable.ic_action_channels, connected)
        item(Screen.PINNED, R.string.drawer_pinned, R.drawable.ic_action_comment, connected)
        item(Screen.INFO, R.string.information, R.drawable.ic_action_info_dark, connected)
        item(Screen.TOKENS, R.string.drawer_tokens, R.drawable.ic_action_save, connected)
        DrawerHeader(stringResource(R.string.drawer_header_servers))
        item(Screen.SERVERS, R.string.drawer_favorites, R.drawable.ic_action_favourite_on)
        DrawerHeader(stringResource(R.string.general))
        item(Screen.SETTINGS, R.string.action_settings, R.drawable.ic_action_settings)
    }
}

@Composable
private fun DrawerHeader(text: String) {
    Text(
        text.uppercase(),
        Modifier.fillMaxWidth().padding(8.dp),
        color = LocalMumlaChrome.current.drawerContent.copy(alpha = 0.7f),
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
    )
}

/** The old chat-target action mode: it covers the toolbar until dismissed. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatTargetBar(name: String?, onClose: () -> Unit) {
    val chrome = LocalMumlaChrome.current
    TopAppBar(
        title = {
            Column {
                Text(name ?: "Unknown", fontSize = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    stringResource(R.string.current_chat_target),
                    fontSize = 16.sp,
                    maxLines = 1,
                    color = Color.White.copy(alpha = 0.7f),
                )
            }
        },
        navigationIcon = {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) }
        },
        expandedHeight = 56.dp,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = chrome.actionMode,
            titleContentColor = Color.White,
            navigationIconContentColor = Color.White,
        ),
    )
}

@Composable
private fun Overflow(
    container: AppContainer,
    screen: Screen,
    connected: Boolean,
    channelVm: se.lublin.mumla.channel.ChannelViewModel,
    main: MainViewModel,
) {
    val onChannel = screen == Screen.CHANNELS || screen == Screen.PINNED
    if (!connected) return
    var open by remember { mutableStateOf(false) }
    // The old channel_menu: the input method is a submenu, shown in place.
    var inputMethods by remember { mutableStateOf(false) }
    val channel by channelVm.state.collectAsStateWithLifecycle()
    val prefs by container.settingsRepository.state.collectAsStateWithLifecycle()
    fun close() {
        open = false
        inputMethods = false
    }
    IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, null) }
    // Like the old toolbar popup, open over the toolbar instead of below it,
    // which would cut through the pager strip. Compose keeps it 48dp from the top.
    MumlaMenu(open, onDismissRequest = { close() }, offset = DpOffset(0.dp, (-48).dp)) {
        if (inputMethods) {
            for ((value, label) in listOf(
                Settings.ARRAY_INPUT_METHOD_VOICE to R.string.inputMethodVoice,
                Settings.ARRAY_INPUT_METHOD_PTT to R.string.inputMethodPtt,
                Settings.ARRAY_INPUT_METHOD_CONTINUOUS to R.string.inputMethodContinuous,
            )) {
                MumlaMenuItem(stringResource(label), MenuMark.RADIO, prefs.snapshot.audioInputMethod == value) {
                    container.settingsRepository.edit { it.copy(audioInputMethod = value) }
                    close()
                }
            }
            return@MumlaMenu
        }
        if (onChannel) {
            MumlaMenuItem(stringResource(R.string.audioInputMethod), MenuMark.SUBMENU) { inputMethods = true }
            if (channel.bluetoothMenuVisible) {
                MumlaMenuItem(stringResource(R.string.bluetoothHeadset), MenuMark.CHECK, channel.bluetoothHeadset) {
                    container.settingsRepository.edit { it.copy(bluetoothHeadset = !channel.bluetoothHeadset) }
                    close()
                }
            }
            // Handset mode plays on the earpiece, which needs call mode.
            if (!prefs.snapshot.handsetMode) {
                MumlaMenuItem(stringResource(R.string.speakerCallMode), MenuMark.CHECK, prefs.snapshot.speakerCallMode) {
                    container.settingsRepository.edit { it.copy(speakerCallMode = !it.speakerCallMode) }
                    close()
                }
            }
        }
        MumlaMenuItem(stringResource(R.string.disconnect)) {
            main.disconnect()
            close()
        }
    }
}

/** Connecting progress, the reconnect countdown, and refusals. */
@Composable
private fun ConnectionDialogs(main: MainViewModel, connection: ConnectionUi) {
    val context = LocalContext.current
    val error by main.connectionError.collectAsStateWithLifecycle()
    when {
        connection is ConnectionUi.Connecting -> ProgressDialog(
            stringResource(R.string.connecting_to_server, connection.host ?: ""),
        ) {
            main.disconnect()
            Toast.makeText(context, R.string.cancelled, Toast.LENGTH_SHORT).show()
        }
        connection is ConnectionUi.Reconnecting && error != null -> {
            var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
            LaunchedEffect(connection.retryAtMillis) {
                while (true) {
                    now = System.currentTimeMillis()
                    if (connection.retryAtMillis <= now) break
                    delay(1000)
                }
            }
            val countdown = DateUtils.getRelativeTimeSpanString(connection.retryAtMillis, now, DateUtils.SECOND_IN_MILLIS)
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.connectionRefused)) },
                text = { Text(stringResource(R.string.attempting_reconnect, error?.displayMessage() ?: "unknown") + "\n" + countdown) },
                confirmButton = {
                    TextButton(onClick = {
                        main.cancelReconnect()
                        main.dismissError()
                    }) { Text(stringResource(R.string.cancel_reconnect)) }
                },
            )
        }
        connection is ConnectionUi.Failed && error != null -> FailedDialog(main, connection, error!!)
    }
}

@Composable
private fun FailedDialog(main: MainViewModel, connection: ConnectionUi.Failed, error: ClientError) {
    val rejected = error as? ClientError.Rejected
    val wrongPassword = rejected != null &&
        (rejected.type == Mumble.Reject.RejectType.WrongUserPW.number ||
            rejected.type == Mumble.Reject.RejectType.WrongServerPW.number)
    if (!wrongPassword) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(stringResource(R.string.connectionRefused)) },
            text = { Text(error.displayMessage() ?: stringResource(R.string.unknown)) },
            confirmButton = { TextButton(onClick = { main.dismissError() }) { Text(stringResource(android.R.string.ok)) } },
        )
        return
    }
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.invalid_password)) },
        text = {
            Column {
                error.displayMessage()?.let { Text(it) }
                OutlinedTextField(
                    password,
                    { password = it },
                    placeholder = { Text(stringResource(R.string.password)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val server = MainViewModel.serverOf(connection.target)
                server.password = password
                main.retryWithPassword(server)
            }) { Text(stringResource(R.string.reconnect)) }
        },
        dismissButton = { CancelButton { main.dismissError() } },
    )
}

/** Certificate prompts: wrong host (no way in), first trust, changed key. */
@Composable
private fun TrustDialog(main: MainViewModel) {
    val context = LocalContext.current
    val prompt by main.trustPrompt.collectAsStateWithLifecycle()
    var dismissed by remember { mutableStateOf<TrustPrompt?>(null) }
    val p = prompt ?: return
    if (p == dismissed) return
    val unknown = stringResource(R.string.unknown)
    val details = remember(p) { certificateDetails(context, p.certificate) }
    fun pin() {
        dismissed = p
        val res = if (main.pinAndConnect(p)) R.string.trust_added else R.string.trust_add_failed
        Toast.makeText(context, res, Toast.LENGTH_LONG).show()
    }
    val (title, body) = when (p.kind) {
        TrustPrompt.Kind.HOSTNAME_MISMATCH -> {
            val claimed = HostNames.claimedNames(p.certificate)
            R.string.certificate_identity_mismatch to stringResource(
                R.string.certificate_identity_mismatch_body,
                p.host,
                if (claimed.isEmpty()) unknown else claimed.joinToString(", "),
            )
        }
        TrustPrompt.Kind.FIRST_TRUST -> R.string.untrusted_certificate to stringResource(R.string.untrusted_certificate_body, p.host)
        TrustPrompt.Kind.CHANGED_PIN -> R.string.certificate_changed_title to stringResource(
            R.string.certificate_changed_body,
            p.host,
            p.pinned?.let { sha256(it) } ?: unknown,
            sha256(p.certificate) ?: unknown,
        )
    }
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) { Text(body + "\n\n" + details) }
        },
        confirmButton = {
            when (p.kind) {
                TrustPrompt.Kind.HOSTNAME_MISMATCH ->
                    TextButton(onClick = { dismissed = p }) { Text(stringResource(android.R.string.ok)) }
                TrustPrompt.Kind.FIRST_TRUST ->
                    TextButton(onClick = { pin() }) { Text(stringResource(R.string.allow)) }
                TrustPrompt.Kind.CHANGED_PIN ->
                    TextButton(onClick = { pin() }) { Text(stringResource(R.string.replace_certificate)) }
            }
        },
        dismissButton = if (p.kind == TrustPrompt.Kind.HOSTNAME_MISMATCH) null else ({ CancelButton { dismissed = p } }),
    )
}

private fun colonHex(bytes: ByteArray): String = bytes.joinToString(":") { "%02x".format(it) }

private fun sha256(x509: X509Certificate): String? = try {
    colonHex(MessageDigest.getInstance("SHA-256").digest(x509.encoded))
} catch (e: GeneralSecurityException) {
    null
}

private fun certificateDetails(context: android.content.Context, x509: X509Certificate): String = try {
    context.getString(
        R.string.certificate_info,
        x509.subjectX500Principal.name,
        x509.notBefore.toString(),
        x509.notAfter.toString(),
        colonHex(MessageDigest.getInstance("SHA-1").digest(x509.encoded)),
        colonHex(MessageDigest.getInstance("SHA-256").digest(x509.encoded)),
    )
} catch (e: GeneralSecurityException) {
    x509.toString()
}
