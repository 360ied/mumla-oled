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
class HumlaRuntime private constructor(
    val call: Call,
    val routeState: StateFlow<RouteState>,
    val routeEvents: SharedFlow<RouteEvent>,
    val voiceEvents: SharedFlow<VoiceEvent>,
    val talkActivity: StateFlow<TalkActivity>,
    private val routeControl: RouteControl,
    private val callThread: HandlerThread,
    private val connectivityManager: ConnectivityManager?,
    private val networkCallback: ConnectivityManager.NetworkCallback?,
) {
    data class Inputs(
        val voiceSettings: StateFlow<VoiceSettings>,
        val routePreferences: StateFlow<RoutePreferences>,
        val localFacts: LocalFactsStore,
        val clock: Clock = Clock.systemUTC(),
    )

    data class Edges(
        val engineFactory: (NativeVoiceEngine.Listener) -> EngineNative = { NativeVoiceEngine(it) },
        val connector: Connector = Connection.connector,
    ) {
        companion object {
            fun production(): Edges = Edges()
        }
    }

    val sessionState get() = call.sessionState
    val events: SharedFlow<SessionEventRecord> get() = call.events

    fun retrySco() = routeControl.retrySco()

    val isMediaRouteActive: Boolean get() = routeControl.isMediaRouteActive

    /** True until close() unregisters the process network callback. */
    var networkCallbackRegistered: Boolean = networkCallback != null
        private set

    /**
     * Releases the network callback and the call thread. Production never
     * closes the runtime; Robolectric tests do, so containers do not pile
     * up. Idempotent.
     */
    fun close() {
        if (!networkCallbackRegistered) return
        networkCallbackRegistered = false
        callThread.quitSafely()
        val cm = connectivityManager ?: return
        val callback = networkCallback ?: return
        try {
            cm.unregisterNetworkCallback(callback)
        } catch (e: Exception) {
            Log.w(TAG, "Error unregistering network callback: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "HumlaRuntime"

        /** MiniDNS link properties and the 800 ms resolver timeout, before any lookup. */
        private fun initMiniDns(appContext: Context) {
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

        fun create(
            context: Context,
            scope: CoroutineScope,
            inputs: Inputs,
            edges: Edges = Edges.production(),
        ): HumlaRuntime {
            val appContext = context.applicationContext
            initMiniDns(appContext)

            val callThread = HandlerThread("call").apply { start() }
            val handler = Handler(callThread.looper)
            val callDispatcher = handler.asCoroutineDispatcher("call")
            val callScope = CoroutineScope(
                scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]) + callDispatcher,
            )

            val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager?
            lateinit var route: RouteControl
            val sco = try {
                BluetoothScoManager(
                    appContext,
                    object : se.lublin.humla.audio.ScoLink.Listener {
                        override fun onScoConnected() = route.scoListener.onScoConnected()
                        override fun onScoDisconnected() = route.scoListener.onScoDisconnected()
                        override fun onScoFailed(reason: String?) = route.scoListener.onScoFailed(reason)
                    },
                    callScope,
                    { r -> handler.post(r) },
                )
            } catch (e: Exception) {
                Log.w(TAG, "SCO: no AudioManager", e)
                null
            }
            route = RouteControl(
                AndroidAudioPlatform(audioManager), sco, inputs.routePreferences, callScope, handler,
            )
            route.start()

            val talkPublisher = TalkActivityPublisher()
            lateinit var call: Call
            val voice = VoiceEngine(
                tunnelSink = { packet -> call.sendTunnelled(packet) },
                talkPublisher = talkPublisher,
                scope = callScope,
                engineFactory = edges.engineFactory,
                context = appContext,
                routeStates = route.state,
                prefs = inputs.routePreferences,
            )

            val networkAvailable = MutableSharedFlow<Unit>(extraBufferCapacity = 16)
            var networkCallback: ConnectivityManager.NetworkCallback? = null
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager?
            try {
                if (cm != null) {
                    val callback = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            networkAvailable.tryEmit(Unit)
                        }
                    }
                    cm.registerDefaultNetworkCallback(callback)
                    networkCallback = callback
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error registering network callback: ${e.message}")
            }

            call = Call(
                parentScope = scope,
                dispatcher = callDispatcher,
                connector = edges.connector,
                voice = voice,
                voiceLifecycle = voice,
                route = route,
                networkAvailable = networkAvailable,
                localFactsStore = inputs.localFacts,
                clock = inputs.clock,
            )

            // Voice follows the session and the settings, on the call thread.
            callScope.launch {
                combine(call.sessionState, inputs.voiceSettings, ::voicePolicy)
                    .distinctUntilChanged()
                    .collect { voice.setPolicy(it) }
            }
            callScope.launch { inputs.voiceSettings.collect { voice.setSettings(it) } }

            return HumlaRuntime(
                call = call,
                routeState = route.state,
                routeEvents = route.events,
                voiceEvents = voice.events,
                talkActivity = talkPublisher.talkActivity,
                routeControl = route,
                callThread = callThread,
                connectivityManager = cm.takeIf { networkCallback != null },
                networkCallback = networkCallback,
            )
        }
    }
}
