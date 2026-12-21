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
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package se.lublin.humla

import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.minidns.dnsserverlookup.android21.AndroidUsingLinkProperties
import org.minidns.hla.ResolverApi
import se.lublin.humla.audio.AndroidAudioPlatform
import se.lublin.humla.audio.BluetoothScoManager
import se.lublin.humla.audio.ScoLink
import se.lublin.humla.client.Call
import se.lublin.humla.client.LocalFactsStore
import se.lublin.humla.net.Connection
import se.lublin.humla.net.Connector
import se.lublin.humla.net.VoiceEvent
import se.lublin.humla.route.RouteControl
import se.lublin.humla.route.RouteEvent
import se.lublin.humla.route.RoutePreferences
import se.lublin.humla.route.RouteState
import se.lublin.humla.state.SessionEventRecord
import se.lublin.humla.voice.EngineNative
import se.lublin.humla.voice.NativeVoiceEngine
import se.lublin.humla.voice.TalkActivity
import se.lublin.humla.voice.TalkActivityPublisher
import se.lublin.humla.voice.VoiceEngine
import se.lublin.humla.voice.VoiceSettings
import se.lublin.humla.voice.voicePolicy
import java.time.Clock

/**
 * The library's assembly point, built once per process. It owns the call
 * thread: the call, the audio route, and voice control all run on it, and
 * platform callbacks (audio devices, SCO) are delivered there too. Only
 * the native audio path and the socket reader run elsewhere.
 */
class HumlaRuntime(
    context: Context,
    scope: CoroutineScope,
    voiceSettings: StateFlow<VoiceSettings>,
    routePreferences: StateFlow<RoutePreferences>,
    localFacts: LocalFactsStore,
    clock: Clock = Clock.systemUTC(),
    engineFactory: (NativeVoiceEngine.Listener) -> EngineNative = { NativeVoiceEngine(it) },
    connector: Connector = Connection.connector,
) {
    private val appContext = context.applicationContext.also { initMiniDns(it) }

    private val callThread = HandlerThread("call").apply { start() }
    private val handler = Handler(callThread.looper)
    private val callDispatcher = handler.asCoroutineDispatcher("call")
    private val callScope = CoroutineScope(
        scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]) + callDispatcher,
    )

    private val routeControl: RouteControl = RouteControl(
        AndroidAudioPlatform(appContext.getSystemService(AudioManager::class.java)),
        createSco(),
        routePreferences,
        callScope,
        handler,
    ).also { it.start() }

    private val talkPublisher = TalkActivityPublisher()

    private val voice: VoiceEngine = VoiceEngine(
        tunnelSink = { packet -> call.sendTunnelled(packet) },
        talkPublisher = talkPublisher,
        scope = callScope,
        engineFactory = engineFactory,
        context = appContext,
        routeStates = routeControl.state,
        prefs = routePreferences,
    )

    private val networkAvailable = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
    private val connectivityManager = appContext.getSystemService(ConnectivityManager::class.java)
    private val networkCallback: ConnectivityManager.NetworkCallback? = registerNetworkCallback()

    val call: Call = Call(
        parentScope = scope,
        dispatcher = callDispatcher,
        connector = connector,
        voice = voice,
        route = routeControl,
        networkAvailable = networkAvailable,
        localFactsStore = localFacts,
        clock = clock,
    )

    val sessionState get() = call.sessionState
    val events: SharedFlow<SessionEventRecord> get() = call.events
    val routeState: StateFlow<RouteState> get() = routeControl.state
    val routeEvents: SharedFlow<RouteEvent> get() = routeControl.events
    val voiceEvents: SharedFlow<VoiceEvent> get() = voice.events
    val talkActivity: StateFlow<TalkActivity> get() = talkPublisher.talkActivity
    val isMediaRouteActive: Boolean get() = routeControl.isMediaRouteActive

    fun retrySco() = routeControl.retrySco()

    /** True until close() unregisters the process network callback. */
    var networkCallbackRegistered: Boolean = networkCallback != null
        private set

    init {
        // Voice follows the session and the settings, on the call thread.
        callScope.launch {
            combine(call.sessionState, voiceSettings, ::voicePolicy)
                .distinctUntilChanged()
                .collect { voice.setPolicy(it) }
        }
        callScope.launch { voiceSettings.collect { voice.setSettings(it) } }
    }

    /**
     * Releases the network callback and the call thread. Production never
     * closes the runtime; Robolectric tests do, so containers do not pile
     * up. Idempotent.
     */
    fun close() {
        if (!networkCallbackRegistered) return
        networkCallbackRegistered = false
        callThread.quitSafely()
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback ?: return)
        } catch (e: Exception) {
            Log.w(TAG, "Error unregistering network callback: ${e.message}")
        }
    }

    // SCO callbacks arrive on the call thread after construction, so the
    // listener can reach routeControl.
    private fun createSco(): BluetoothScoManager? = try {
        BluetoothScoManager(
            appContext,
            object : ScoLink.Listener {
                override fun onScoConnected() = routeControl.scoListener.onScoConnected()
                override fun onScoDisconnected() = routeControl.scoListener.onScoDisconnected()
                override fun onScoFailed(reason: String?) = routeControl.scoListener.onScoFailed(reason)
            },
            callScope,
            { r -> handler.post(r) },
        )
    } catch (e: Exception) {
        Log.w(TAG, "SCO: no AudioManager", e)
        null
    }

    private fun registerNetworkCallback(): ConnectivityManager.NetworkCallback? {
        val cm = connectivityManager ?: return null
        return try {
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    networkAvailable.tryEmit(Unit)
                }
            }.also { cm.registerDefaultNetworkCallback(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Error registering network callback: ${e.message}")
            null
        }
    }

    private companion object {
        const val TAG = "HumlaRuntime"

        /** MiniDNS link properties and the 800 ms resolver timeout, before any lookup. */
        fun initMiniDns(appContext: Context) {
            try {
                AndroidUsingLinkProperties.setup(appContext)
            } catch (e: Exception) {
                Log.w(TAG, "Could not configure MiniDNS link properties: $e")
            }
            try {
                ResolverApi.INSTANCE.client.dataSource.setTimeout(800)
            } catch (e: Exception) {
                Log.w(TAG, "Could not configure MiniDNS resolver timeout: $e")
            }
        }
    }
}
