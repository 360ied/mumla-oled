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

package se.lublin.mumla

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import se.lublin.humla.Constants
import se.lublin.humla.HumlaRuntime
import se.lublin.humla.client.ClientState
import se.lublin.humla.client.ConnectTarget
import se.lublin.humla.client.LocalFactsStore
import se.lublin.humla.model.Server
import se.lublin.humla.net.Connection
import se.lublin.humla.net.Connector
import se.lublin.humla.route.RoutePreferences
import se.lublin.humla.state.SessionEvent
import se.lublin.humla.voice.EngineNative
import se.lublin.humla.voice.NativeVoiceEngine
import se.lublin.humla.voice.VoiceSettings
import se.lublin.humla.voice.VoiceSettingsMapper
import se.lublin.mumla.app.ConnectTargets
import se.lublin.mumla.app.MumlaApplication
import se.lublin.mumla.db.MumlaRoomDatabase
import se.lublin.mumla.feature.AvatarRequestsFeature
import se.lublin.mumla.feature.ChatEventFormatter
import se.lublin.mumla.feature.ChatLogFeature
import se.lublin.mumla.feature.ConnectionNotification
import se.lublin.mumla.feature.HotCorner
import se.lublin.mumla.feature.MessageNotifications
import se.lublin.mumla.feature.Notices
import se.lublin.mumla.feature.Overlay
import se.lublin.mumla.feature.ProximityFeature
import se.lublin.mumla.feature.PttSoundsFeature
import se.lublin.mumla.feature.TalkBroadcastFeature
import se.lublin.mumla.feature.TextToSpeechFeature
import se.lublin.mumla.feature.handleTalkKey
import se.lublin.mumla.service.ConnectionService
import se.lublin.mumla.service.NotificationActionReceiver

/**
 * Composition root: one instance of every application-scoped object, built
 * by hand in [MumlaApplication.onCreate] and never closed. Services, screens,
 * and features borrow these objects; a second service instance in the same
 * process gets the same ones.
 *
 * The single blocking settings read at process start also runs the legacy
 * SharedPreferences migration, so theme and locale are final before the
 * first activity draws. After that, no settings read or write blocks.
 */
open class AppContainer(
    private val context: Context,
    private val engineFactory: (NativeVoiceEngine.Listener) -> EngineNative = { NativeVoiceEngine(it) },
    val connector: Connector = Connection.connector,
    /**
     * Test seam for [appScope]: a paused dispatcher makes the connect-path
     * service waiter deterministic. Production uses Dispatchers.Default.
     */
    appScopeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    /** The in-flight connect-path service waiter; a later connect replaces it. */
    private var serviceWaiter: Job? = null

    private val exceptionHandler = CoroutineExceptionHandler { _, error ->
        // Fail loudly in debug; report and keep the process alive in release.
        if (BuildConfig.DEBUG) throw RuntimeException(error)
        Log.e(TAG, "Unhandled app-scope failure", error)
    }

    open val appScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + appScopeDispatcher + exceptionHandler)

    open val settingsStore: DataStore<Preferences> = createSettingsStore(context)

    private val startupPreferences: Preferences = runBlocking { settingsStore.data.first() }

    open val settingsRepository = SettingsRepository(settingsStore, appScope, startupPreferences)

    open val database: MumlaRoomDatabase = MumlaRoomDatabase.create(context)

    open val localFactsStore: LocalFactsStore = AppLocalFactsStore(database, settingsRepository)

    /** Chat-line and deny-reason strings, built over the app's resources. */
    open val chatFormatter = ChatEventFormatter(context)
    open val denyFormatter: (SessionEvent.PermissionDenied) -> String =
        { chatFormatter.denyReason(it) }

    // A snapshot the mapper rejects keeps the previous value and logs, so a
    // corrupt preference cannot strand the running voice configuration.
    open val voiceSettings: StateFlow<VoiceSettings> = settingsRepository.state
        .map { it.snapshot }
        .runningFold(initialVoiceSettings) { previous, snapshot ->
            try {
                snapshot.toVoiceSettings()
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Rejecting invalid voice settings snapshot", e)
                previous
            }
        }
        .stateIn(appScope, SharingStarted.Eagerly, initialVoiceSettings)

    open val routePreferences: StateFlow<RoutePreferences> = settingsRepository.state
        .map { it.snapshot }
        .runningFold(initialRoutePreferences) { _, snapshot -> snapshot.toRoutePreferences() }
        .stateIn(appScope, SharingStarted.Eagerly, initialRoutePreferences)

    open val runtime = HumlaRuntime(
        context = context,
        scope = appScope,
        voiceSettings = voiceSettings,
        routePreferences = routePreferences,
        localFacts = localFactsStore,
        engineFactory = engineFactory,
        connector = connector,
    )

    /** One current-value snapshot flow, shared by every feature. */
    open val settingsSnapshot: StateFlow<PrefSnapshot> = settingsRepository.state
        .map { it.snapshot }
        .stateIn(appScope, SharingStarted.Eagerly, settingsRepository.state.value.snapshot)

    private val _configuration = MutableStateFlow(Configuration(context.resources.configuration))
    open val configuration: StateFlow<Configuration> = _configuration.asStateFlow()

    open fun updateConfiguration(next: Configuration) {
        _configuration.value = Configuration(next)
    }

    private val call get() = runtime.call
    private val connected get() = call.state.value is ClientState.Connected

    /** A talk-key gesture from a screen, the PTT button, or the hot corner. */
    fun onTalkKey(event: TalkKeyEvent) = handleTalkKey(
        event, settingsSnapshot.value, connected, runtime.sessionState.value.local.pttPressed,
        call::setPtt, call::togglePtt,
    )

    /** Returns the new mute state, or null when not connected. */
    private fun toggleSelfMute(): Boolean? {
        if (!connected) return null
        val self = runtime.sessionState.value.server.self ?: return null
        val muted = !self.selfMuted
        call.setSelfMuteDeaf(muted, self.selfDeafened && muted)
        return muted
    }

    private fun toggleDeafen() {
        if (!connected) return
        val self = runtime.sessionState.value.server.self ?: return
        val deafened = !self.selfDeafened
        call.setSelfMuteDeaf(deafened, deafened)
    }

    /** Connection-notification buttons and media keys. */
    open fun onNotificationAction(action: String) {
        when (action) {
            NotificationActionReceiver.ACTION_MUTE -> toggleSelfMute()
            NotificationActionReceiver.ACTION_DEAFEN -> toggleDeafen()
            NotificationActionReceiver.ACTION_TOGGLE_OVERLAY -> overlay.setShown(!overlay.isShown)
            NotificationActionReceiver.ACTION_DISCONNECT -> call.disconnect()
            NotificationActionReceiver.ACTION_CANCEL_RECONNECT -> call.cancelReconnect()
            ConnectionNotification.ACTION_MEDIA_KEY_MUTE -> {
                val muted = toggleSelfMute()
                if (muted != null && settingsRepository.current.mediaKeyMuteTts) {
                    tts.speak(context.getString(if (muted) R.string.tts_muted else R.string.tts_unmuted))
                }
            }
        }
    }

    // Features: built once, started on the main thread, never closed.
    open val chatLog = ChatLogFeature(
        context, runtime.call.state, runtime.events, runtime.voiceEvents, chatFormatter,
    )

    open val overlay = Overlay(
        context, runtime.call.state, runtime.sessionState, runtime.talkActivity, configuration,
        settingsSnapshot, settingsRepository,
    )

    open val connectionNotification = ConnectionNotification(
        context, runtime.call.state, runtime.sessionState, runtime.events, settingsSnapshot,
        overlayShown = { overlay.isShown },
        onAction = ::onNotificationAction,
    )

    open val messageNotifications =
        MessageNotifications(context, runtime.events, runtime.call.state, settingsSnapshot)

    open val tts = TextToSpeechFeature(
        context, runtime.events, runtime.call.state, runtime.sessionState, settingsSnapshot,
        log = chatLog::log,
    )

    init {
        val main = CoroutineScope(appScope.coroutineContext + Dispatchers.Main.immediate)
        chatLog.start(main)
        overlay.start(main)
        connectionNotification.start(main)
        messageNotifications.start(main)
        tts.start(main)
        PttSoundsFeature(
            context, runtime.call.state, runtime.talkActivity, runtime.routeState, settingsSnapshot,
        ).start(main)
        HotCorner(
            context, runtime.call.state, runtime.talkActivity, configuration, settingsSnapshot, ::onTalkKey,
        ).start(main)
        ProximityFeature(context, runtime.call.state, runtime.routeState, settingsSnapshot).start(main)
        TalkBroadcastFeature(
            context, runtime.call.state, settingsSnapshot, call::setPtt, call::togglePtt,
        ).start(main)
        Notices(context, runtime.call.state, runtime.routeEvents, settingsSnapshot) {
            settingsRepository.edit { it.copy(bluetoothHeadset = false) }
        }.start(main)
        AvatarRequestsFeature(runtime.sessionState, call::requestTexture).start(main)
    }

    /**
     * The UI's connect path. It starts the client, then a waiter starts
     * [ConnectionService] at the first non-terminal client state while the
     * app is still in the foreground (Android 14+ generally refuses to start
     * a microphone foreground service from the background). The waiter ends
     * without starting anything at a Failed that is not the instance present
     * before the call, so a stale failure starts nothing, and a later connect
     * cancels an earlier waiter.
     */
    /** Builds the target off the main thread, then runs [connect]. */
    open fun connect(server: Server) {
        appScope.launch {
            val target = ConnectTargets.build(context, database, settingsRepository.current, server)
                ?: return@launch
            connect(target)
        }
    }

    open fun connect(target: ConnectTarget) {
        val client = runtime.call
        serviceWaiter?.cancel()
        val priorFailed = client.state.value as? ClientState.Failed
        serviceWaiter = appScope.launch {
            val next = client.state.first { state ->
                serviceStartDecision(state, priorFailed) != ServiceStart.WAIT
            }
            if (serviceStartDecision(next, priorFailed) == ServiceStart.START) {
                startConnectionService()
            }
        }
        client.connect(target)
    }

    private fun startConnectionService() {
        try {
            context.startForegroundService(Intent(context, ConnectionService::class.java))
        } catch (e: Exception) {
            // Android can refuse once the app is in the background; the
            // connection continues without the service.
            Log.w(TAG, "ConnectionService start refused; continuing without it", e)
        }
    }

    private val initialVoiceSettings: VoiceSettings
        get() = try {
            settingsRepository.state.value.snapshot.toVoiceSettings()
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Rejecting invalid startup voice settings", e)
            VoiceSettingsMapper.initialFromDefaults()
        }

    private val initialRoutePreferences: RoutePreferences
        get() = settingsRepository.state.value.snapshot.toRoutePreferences()

    private fun PrefSnapshot.toVoiceSettings(): VoiceSettings {
        val transmitMode = when (audioInputMethod) {
            Settings.ARRAY_INPUT_METHOD_PTT -> Constants.TRANSMIT_PUSH_TO_TALK
            Settings.ARRAY_INPUT_METHOD_CONTINUOUS -> Constants.TRANSMIT_CONTINUOUS
            else -> Constants.TRANSMIT_VOICE_ACTIVITY
        }
        return VoiceSettingsMapper.initialFromDefaults(
            transmitMode = transmitMode,
            detectionThreshold = vadThreshold / 100f,
            amplitudeBoost = inputVolume / 100f,
            inputQuality = inputBitrate,
            framesPerPacket = audioPerPacket.toIntOrNull()
                ?: Constants.DEFAULT_FRAMES_PER_PACKET,
            halfDuplex = halfDuplex,
            adaptiveLeveler = adaptiveLeveler,
        )
    }

    private fun PrefSnapshot.toRoutePreferences(): RoutePreferences = RoutePreferences(
        bluetoothSco = bluetoothHeadset && hasBluetoothConnectGrant(),
        earpiece = handsetMode,
    )

    private fun hasBluetoothConnectGrant(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "AppContainer"
        private const val SETTINGS_FILE = "settings"

        // Process singleton without concurrency primitives (startup is
        // single-threaded; see MumlaRoomDatabase for the ratchet note).
        private var settingsInstance: DataStore<Preferences>? = null

        // Exactly one DataStore per file per process: Room and DataStore both
        // forbid concurrent instances on one file.
        private fun createSettingsStore(context: Context): DataStore<Preferences> {
            val existing = settingsInstance
            if (existing != null) return existing
            val appContext = context.applicationContext
            val defaultPrefsName = appContext.packageName + "_preferences"
            val created = PreferenceDataStoreFactory.create(
                migrations = listOf(SharedPreferencesMigration(appContext, defaultPrefsName)),
                scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
                produceFile = { appContext.preferencesDataStoreFile(SETTINGS_FILE) },
            )
            settingsInstance = created
            return created
        }
    }
}

/** What the connect-path service waiter should do for one client state. */
internal enum class ServiceStart { START, SKIP, WAIT }

/**
 * The waiter's rule, kept pure and pinned: a visible attempt starts the
 * service; a Failed that predates the call is stale and keeps waiting; any
 * other Failed means the attempt died before Connecting was seen, so nothing
 * starts.
 */
internal fun serviceStartDecision(
    state: ClientState,
    priorFailed: ClientState.Failed?,
): ServiceStart = when (state) {
    is ClientState.Connecting,
    is ClientState.Connected,
    is ClientState.Reconnecting,
    -> ServiceStart.START
    is ClientState.Failed -> if (state === priorFailed) ServiceStart.WAIT else ServiceStart.SKIP
    is ClientState.Idle -> ServiceStart.WAIT
}

/** Gestures from talk keys and the hot corner. */
sealed interface TalkKeyEvent {
    data object Down : TalkKeyEvent
    data object Up : TalkKeyEvent
    data object Cancel : TalkKeyEvent
}

/** Every component reaches the same composition root through its context. */
val Context.container: AppContainer
    get() = (applicationContext as MumlaApplication).container
