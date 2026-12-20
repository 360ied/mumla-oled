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

package se.lublin.humla.voice

import android.util.Log
import com.google.protobuf.ByteString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import android.content.Context
import android.media.AudioManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.os.SystemClock
import se.lublin.humla.BuildConfig
import se.lublin.humla.HumlaNative
import se.lublin.humla.client.CryptCounts
import se.lublin.humla.client.VoiceLifecycle
import se.lublin.humla.route.AppliedRoute
import se.lublin.humla.route.RoutePreferences
import se.lublin.humla.route.RouteState
import se.lublin.humla.route.StreamProfile
import se.lublin.humla.model.TalkState
import se.lublin.humla.net.CryptKeys
import se.lublin.humla.net.UdpFormat
import se.lublin.humla.net.VoiceCommand
import se.lublin.humla.net.VoiceEvent
import se.lublin.humla.net.VoiceLink
import se.lublin.humla.net.VoiceStatus
import kotlin.math.min

/**
 * Kotlin VoiceEngine facade (step 5a.4; step 5b AAudio streams).
 *
 * Implements the call's [VoiceLifecycle] and [VoiceLink].
 * Owns the application-scoped native voice engine (output engine, rings,
 * policy cell, UDP socket and receive thread, notifier) across sessions.
 * Takes over the service-lifetime [TalkActivity] publisher from 5a.3a.
 *
 * Voice stays native-direct throughout: the receive thread and the tunnel
 * caller push straight into the owned rings; removals arrive as control
 * items on the tunnel ring from the session message coroutine. AAudio
 * callbacks drive render and capture natively; the JNI render and capture
 * entries exist only so host and interop tests exercise the same bodies.
 *
 * `Start` carries the session's UDP address plus the call's
 * per-session decisions, fixed once: keys (when CryptSetup arrived) and
 * the UDP format fixed by the first `Version`. Voice follows the call's
 * `SetVoiceRoute`; `Stop` stops and closes the AAudio streams first, then
 * stops native, clears both engines/rings and delivers the final empty
 * talk snapshot via the notifier (the only `talkActivity` writer), and
 * resets the route to tunnel with the socket closed. Engines keep their
 * state across route changes (no clear on pipeline rebuild).
 *
 * Android-touching by design: stream routing, capture effects, and the
 * drop log all use platform APIs.
 */
class VoiceEngine @JvmOverloads constructor(
    private val tunnelSink: (ByteArray) -> Unit = {},
    private val talkPublisher: TalkActivityPublisher = TalkActivityPublisher(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)),
    private val engineFactory: (NativeVoiceEngine.Listener) -> EngineNative = { NativeVoiceEngine(it) },
    private val context: Context? = null,
    private val routeStates: StateFlow<RouteState>? = null,
    private val prefs: StateFlow<RoutePreferences>? = null,
    // Reopen clock, injectable for tests: production reads the monotonic
    // elapsed clock; unit tests run with returnDefaultValues (frozen 0),
    // so they set this to advance past the failure window deterministically.
    // Control-thread only, like lastReopenAt.
    internal var clock: () -> Long = { SystemClock.elapsedRealtime() },
) : VoiceLink, VoiceLifecycle, NativeVoiceEngine.Listener {
    companion object {
        private val TAG: String = VoiceEngine::class.java.name

        // AAudio enum values from the NDK's aaudio/AAudio.h (API 30+): the
        // native open call maps them straight onto the stream builder.
        private const val INPUT_PRESET_GENERIC = 1
        private const val INPUT_PRESET_VOICE_COMMUNICATION = 7
        private const val USAGE_MEDIA = 1
        private const val USAGE_VOICE_COMMUNICATION = 2
        private const val AAUDIO_SESSION_ID_NONE = -1L
        private const val REOPEN_FAILURE_WINDOW_MS = 5_000L
    }

    /** Service-lifetime talk levels; the native notifier is the only writer from 5a.4. */
    val talkActivity: StateFlow<TalkActivity> = talkPublisher.talkActivity

    internal data class BuiltPipeline(
        val route: AppliedRoute,
        val profile: StreamProfile,
        val inputPreset: Int,
        val usage: Int,
        val speakerphone: Boolean,
        val attachedEffects: List<String>,
        val generation: Long,
    )
    private var pipeline: BuiltPipeline? = null
    // Control-thread-only capture effects, released after the streams stop
    // and before they close.
    private val attachedEffects = mutableListOf<AudioEffect>()
    // When the last successful disconnect reopen happened and which pair it
    // built; only a disconnect of that exact generation counts as a failed
    // reopen. Route/preference rebuilds and failures clear both.
    private var lastReopenAt: Long? = null
    private var lastReopenGeneration: Long? = null

    /** Test-only: current pipeline for route-following assertions (issue 03). */
    internal fun pipelineForTests(): BuiltPipeline? = pipeline

    private val _events = MutableSharedFlow<VoiceEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<VoiceEvent> = _events.asSharedFlow()

    private val _status = MutableStateFlow(VoiceStatus.initial())
    override val status: StateFlow<VoiceStatus> = _status.asStateFlow()

    // Call-thread state. Native threads never read these: their callbacks
    // post back to the call thread.
    private var usingUdp = false
    private data class Endpoint(val host: String, val port: Int)
    private var remote: Endpoint? = null
    private var running = false
    private var engineNative: EngineNative? = null
    // Last Start decision plus whether its socket open succeeded: an
    // identical healthy Start is a no-op, anything else tears the live
    // pipeline down first so reset() never races in-flight capture.
    private var lastStart: VoiceCommand.Start? = null
    private var startHealthy = false
    // Keys that arrived before the engine existed (CryptSetup can beat the
    // SYNCED Start), applied with the Start decision.
    private var pendingKeys: Triple<ByteArray, ByteArray, ByteArray>? = null

    private val _latestPolicy = MutableStateFlow<VoicePolicy?>(null)
    val latestPolicy: StateFlow<VoicePolicy?> = _latestPolicy.asStateFlow()

    private var latestSettings: VoiceSettings? = null

    // Last filter for test-only gate pushes (single native publish needs
    // both filter and gate; harness has no collector to provide the pair).
    private var lastTestMuted: IntArray = intArrayOf()
    private var lastTestKnown: IntArray = intArrayOf()

    private var lastLoggedDroppedInbound = 0L
    private var lastLoggedDroppedTunnel = 0L
    private var lastLoggedDroppedJitter = 0L
    private var lastLoggedDroppedOutbound = 0L

    init {
        // Voice follows route state (route.md): open capture and render in
        // Ready/Fallback, restart on route/profile change, stop on Idle.
        // Runs on the shared voice control thread, in command order with
        // Start/Stop, so teardown and destroy serialize without a second
        // thread. Null in unit tests and the interop harness, which drive
        // native render/capture directly without AAudio streams.
        val routes = routeStates
        if (routes != null) {
            scope.launch {
                try {
                    routes.collect {
                        tryEnsurePipeline()
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.w(TAG, "Voice route collection ended: $e")
                }
            }
            val prefsFlow = prefs
            if (prefsFlow != null) {
                scope.launch {
                    try {
                        prefsFlow.collect {
                            tryEnsurePipeline()
                        }
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Log.w(TAG, "Voice prefs collection ended: $e")
                    }
                }
            }
        }
    }

    /** The mapped session policy for the native filter and gate. Call thread. */
    fun setPolicy(policy: VoicePolicy) {
        _latestPolicy.value = policy
        pushPolicy()
        refreshStatus()
    }

    /** Voice settings for native capture and render. Call thread. */
    fun setSettings(settings: VoiceSettings) {
        latestSettings = settings
        pushSettings()
        refreshStatus()
    }

    private fun effectiveHalfDuplex(halfDuplex: Boolean, inputMode: InputMode): Boolean =
        halfDuplex && inputMode == InputMode.PUSH_TO_TALK

    /**
     * Test-only filter push (the interop harness has no PolicyCollector):
     * publishes the muted/known lists straight to the native cell, plus an
     * open gate so a test sender transmits without a collector. Production
     * always goes through [setPolicy] and [setSettings].
     */
    fun setFilterForTests(muted: IntArray, known: IntArray) {
        lastTestMuted = muted.copyOf()
        lastTestKnown = known.copyOf()
        // Applied at once on the caller's thread: the harness has no policy
        // collector, so nothing else writes the native cells meanwhile.
        try {
            ensureNative()
            engineNative?.setPolicy(muted, known, true, false, 0, 40000, 2)
            engineNative?.setSettings(2, 1.0f, 0.7f, 1.0f, true, false)
        } catch (e: Exception) {
            loggerFine("Dropping test filter push: $e")
        }
    }

    /** Java-friendly gate push for interop gating tests (no PersistentSet). */
    fun setGateForTests(transmitAllowed: Boolean, pttPressed: Boolean) {
        try {
            ensureNative()
            engineNative?.setPolicy(lastTestMuted, lastTestKnown, transmitAllowed, pttPressed, 0, 40000, 2)
        } catch (e: Exception) {
            loggerFine("Dropping test gate push: $e")
        }
    }

    /** Java-friendly settings push for interop PTT tests. */
    fun setSettingsForTests(inputMode: InputMode, halfDuplex: Boolean) {
        try {
            ensureNative()
            engineNative?.setSettings(
                when (inputMode) {
                    InputMode.VOICE_ACTIVITY -> 0
                    InputMode.PUSH_TO_TALK -> 1
                    InputMode.CONTINUOUS -> 2
                },
                1.0f, 0.7f, 1.0f, true, effectiveHalfDuplex(halfDuplex, inputMode),
            )
        } catch (e: Exception) {
            loggerFine("Dropping test settings push: $e")
        }
        latestSettings = VoiceSettings(
            inputMode = inputMode,
            vadMax = 1.0f,
            vadMin = 0.7f,
            amplitudeBoost = 1.0f,
            targetBitrate = 40000,
            targetFramesPerPacket = 2,
            halfDuplex = halfDuplex,
            adaptiveLeveler = true,
        )
    }

    override fun startVoice(host: String, port: Int, format: UdpFormat, keys: CryptKeys?) {
        submit(VoiceCommand.Start(host, port, keys, format))
    }

    override fun stopVoice() {
        submit(VoiceCommand.Stop)
    }

    /** Applies one command on the call thread, in order with everything else. */
    override fun submit(command: VoiceCommand) {
        when (command) {
            is VoiceCommand.Start -> {
                // A debug library-load failure stays loud to the caller.
                HumlaNative.ensureLoaded()
                if (!createNativeOnControl()) {
                    refreshStatus()
                    return
                }
                val engine = engineNative ?: run {
                    refreshStatus()
                    return
                }
                // A healthy session starting twice with identical decisions
                // is a no-op; anything else tears the live pipeline down
                // first, so reset() never races in-flight capture (Stop
                // always separates production sessions; this covers retries
                // and harness paths).
                if (running && lastStart == command && startHealthy) {
                    refreshStatus()
                    return
                }
                if (running) {
                    try {
                        tearDownPipeline()
                    } catch (e: Exception) {
                        loggerFine("Dropping pipeline teardown on re-start: $e")
                    }
                }
                lastStart = command
                startHealthy = false
                remote = Endpoint(command.host, command.port)
                running = true
                try {
                    engine.setFormat(if (command.format == UdpFormat.PROTOBUF) 1 else 0)
                } catch (e: Exception) {
                    loggerFine("Dropping format push: $e")
                }
                command.keys?.let {
                    pendingKeys = Triple(it.key.toByteArray(), it.clientNonce.toByteArray(), it.serverNonce.toByteArray())
                }
                val startKeys = pendingKeys
                if (startKeys != null) {
                    try {
                        engine.setKeys(startKeys.first, startKeys.second, startKeys.third)
                    } catch (e: Exception) {
                        loggerFine("Dropping Start keys: $e")
                    }
                }
                // RNNoise model (control thread, while capture is stopped):
                // load once from assets and push to the native input engine.
                // Missing model leaves the denoiser bypassing (process copies
                // input, returns -1), which the continuous-mode tests pin.
                try {
                    val ctx = context
                    if (ctx != null) {
                        RnnoiseModel.load(ctx)
                        val model = RnnoiseModel.cached()
                        if (model != null) {
                            engine.setRnnoiseModel(model)
                        }
                    }
                } catch (e: Exception) {
                    loggerFine("Dropping RNNoise model push: $e")
                }
                // Reset while no render or capture is live (pipelines build
                // after Start; the previous one joined in its teardown).
                try {
                    engine.reset()
                } catch (e: Exception) {
                    loggerFine("Dropping engine reset: $e")
                }
                pushPolicy()
                pushSettings()
                try {
                    engine.setVoiceRoute(usingUdp)
                } catch (e: Exception) {
                    loggerFine("Dropping route push: $e")
                }
                try {
                    tryEnsurePipeline()
                } catch (e: Exception) {
                    loggerFine("Dropping pipeline ensure: $e")
                }
                if (usingUdp) {
                    val endpoint = remote
                    if (endpoint != null) {
                        try {
                            if (engine.start(endpoint.host, endpoint.port)) {
                                startHealthy = true
                            } else {
                                if (!_events.tryEmit(VoiceEvent.UdpUnavailable)) {
                                    loggerFine("Dropping UdpUnavailable (event buffer full)")
                                }
                            }
                        } catch (e: Exception) {
                            loggerFine("Dropping native start: $e")
                        }
                    }
                } else {
                    // Tunnelled session: no socket to fail, Start is done.
                    startHealthy = true
                }
            }
            is VoiceCommand.Stop -> {
                remote = null
                usingUdp = false
                running = false
                startHealthy = false
                lastStart = null
                lastReopenAt = null
                lastReopenGeneration = null
                // Streams first (stop, release effects, close), then native
                // stop (joins send/receive/notifier, clears both engines/rings,
                // delivers the final empty snapshot via the notifier and
                // resets the route to tunnel): the talk clear is the
                // notifier's own delivery after the last render, so no
                // Kotlin writer can resurrect or duplicate it (voice.md).
                // Closing the streams guarantees no callback is live when
                // native destroy runs.
                try {
                    tearDownPipeline()
                } catch (e: Exception) {
                    loggerFine("Dropping pipeline teardown: $e")
                }
                try {
                    engineNative?.stop()
                } catch (e: Exception) {
                    loggerFine("Dropping native stop: $e")
                }
            }
            is VoiceCommand.SetVoiceRoute -> {
                usingUdp = command.udp
                try {
                    engineNative?.setVoiceRoute(command.udp)
                } catch (e: Exception) {
                    loggerFine("Dropping route push: $e")
                }
                if (command.udp) {
                    val endpoint = remote
                    if (running && endpoint != null) {
                        try {
                            if (engineNative?.start(endpoint.host, endpoint.port) == false) {
                                if (!_events.tryEmit(VoiceEvent.UdpUnavailable)) {
                                    loggerFine("Dropping UdpUnavailable (event buffer full)")
                                }
                            }
                        } catch (e: Exception) {
                            loggerFine("Dropping native start: $e")
                        }
                    }
                }
                // The socket stays open across tunnel switches until Stop.
            }
            is VoiceCommand.SendPing -> sendUdpPing(command.timestampMicros)
        }
        refreshStatus()
    }

    override fun setKeys(keys: CryptKeys) {
        if (!keys.isWellFormed()) return
        // Stash first: CryptSetup can beat the SYNCED Start, and the stash
        // is what apply(Start) falls back to. The live push is best-effort
        // (no engine yet before the first Start); Start carries the session
        // keys, so nothing is lost.
        pendingKeys = Triple(keys.key.toByteArray(), keys.clientNonce.toByteArray(), keys.serverNonce.toByteArray())
        try {
            engineNative?.setKeys(
                keys.key.toByteArray(),
                keys.clientNonce.toByteArray(),
                keys.serverNonce.toByteArray(),
            )
        } catch (e: Exception) {
            loggerFine("Dropping native setKeys: $e")
        }
        refreshStatus()
    }

    override fun setDecryptIv(iv: ByteString) {
        if (iv.size() != 16) return
        try {
            engineNative?.setDecryptIv(iv.toByteArray())
        } catch (e: Exception) {
            loggerFine("Dropping native setDecryptIv: $e")
        }
    }

    override fun encryptIv(): ByteString {
        return try {
            val raw = engineNative?.getEncryptIv()
            if (raw != null && raw.size == 16) ByteString.copyFrom(raw)
            else ByteString.EMPTY
        } catch (e: Exception) {
            ByteString.EMPTY
        }
    }

    override fun queueTunnelled(packet: ByteArray) {
        if (packet.isEmpty()) {
            loggerFine("Dropping empty tunnelled packet")
            return
        }
        try {
            engineNative?.queueTunnelled(packet)
        } catch (e: Exception) {
            loggerFine("Dropping tunnelled packet: $e")
        }
        refreshStatus()
    }

    override fun removeUser(session: Int) {
        try {
            engineNative?.pushRemoveUser(session)
        } catch (e: Exception) {
            loggerFine("Dropping removeUser: $e")
        }
    }

    /** Test-only render entry: drives the AAudio callback body through JNI. */
    fun render(out: ShortArray?, offset: Int, length: Int): Int {
        return try {
            engineNative?.render(out, offset, length) ?: 0
        } catch (e: Exception) {
            0
        }
    }

    /** Test-only capture entry: drives the AAudio callback body through JNI. */
    fun captureFrame(pcm: ShortArray, offset: Int, length: Int) {
        try {
            engineNative?.captureFrame(pcm, offset, length)
        } catch (e: Exception) {
            loggerFine("Dropping capture frame: $e")
        }
        // Drop counts ride the render path (nativeRender refreshes them);
        // no status refresh here to keep the realtime thread allocation-free.
    }

    private fun sendUdpPing(timestampMicros: Long) {
        if (!usingUdp || !running) return
        val engine = engineNative ?: return
        // The control thread only enqueues; the send thread frames and
        // sends the ping, so nothing here blocks or allocates a datagram.
        try {
            engine.enqueuePing(timestampMicros)
        } catch (e: Exception) {
            loggerFine("Dropping ping enqueue: $e")
        }
    }

    override fun onUdpPing(timestampMicros: Long, serverVersionV2: Long, maxBandwidth: Int) {
        val v2 = if (serverVersionV2 != 0L) serverVersionV2 else null
        val bw = if (maxBandwidth != 0) maxBandwidth else null
        if (!_events.tryEmit(VoiceEvent.UdpPing(timestampMicros, v2, bw))) {
            loggerFine("Dropping UdpPing (event buffer full)")
        }
    }

    override fun onCryptResync() {
        if (!_events.tryEmit(VoiceEvent.CryptResyncRequested)) {
            loggerFine("Dropping CryptResyncRequested (event buffer full)")
        }
    }

    override fun onUdpUnavailable() {
        if (!_events.tryEmit(VoiceEvent.UdpUnavailable)) {
            loggerFine("Dropping UdpUnavailable (event buffer full)")
        }
    }

    // Native callbacks run on native threads; everything that touches state
    // posts to the call thread. Native delivers each disconnect generation
    // once, even during silence.
    override fun onStreamDisconnect(generation: Long) {
        scope.launch { handleDisconnect(generation) }
    }

    override fun onTunnelPacket(packet: ByteArray) {
        if (packet.isEmpty()) {
            loggerFine("Dropping empty tunnel packet from send thread")
            return
        }
        try {
            tunnelSink(packet)
        } catch (e: Exception) {
            loggerFine("Dropping tunnel sink: $e")
        }
    }

    override fun onTalkSnapshot(
        sessions: IntArray,
        states: IntArray,
        droppedInbound: Long,
        droppedTunnel: Long,
        droppedJitter: Long,
        selfTalking: Boolean
    ) {
        val levels = HashMap<Int, TalkState>(sessions.size)
        val count = min(sessions.size, states.size)
        var index = 0
        while (index < count) {
            // TALK_PASSIVE (2) never arrives: the engine strips passive
            // before publish, so absence is the only passive. Unknown
            // ordinals must not insert an entry either.
            val state = when (states[index]) {
                0 -> TalkState.TALKING
                1 -> TalkState.SHOUTING
                3 -> TalkState.WHISPERING
                else -> {
                    Log.w(TAG, "Unknown talk state ordinal: " + states[index])
                    null
                }
            }
            if (state != null) {
                levels[sessions[index]] = state
            }
            index++
        }
        // Step 5a.4: the notifier is the only writer, publishing remote and
        // self atomically so collectors never see a half-applied snapshot.
        talkPublisher.updateAll(levels, selfTalking)
        scope.launch { onDrops(droppedInbound, droppedTunnel, droppedJitter) }
    }

    private fun onDrops(droppedInbound: Long, droppedTunnel: Long, droppedJitter: Long) {
        val droppedOutbound = try {
            engineNative?.lastDroppedOutbound() ?: lastLoggedDroppedOutbound
        } catch (e: Exception) {
            lastLoggedDroppedOutbound
        }
        if (droppedInbound != lastLoggedDroppedInbound ||
            droppedTunnel != lastLoggedDroppedTunnel ||
            droppedJitter != lastLoggedDroppedJitter ||
            droppedOutbound != lastLoggedDroppedOutbound
        ) {
            lastLoggedDroppedInbound = droppedInbound
            lastLoggedDroppedTunnel = droppedTunnel
            lastLoggedDroppedJitter = droppedJitter
            lastLoggedDroppedOutbound = droppedOutbound
            Log.w(
                TAG, "Voice I/O drops: inbound=" + droppedInbound +
                    " tunnel=" + droppedTunnel + " jitter=" + droppedJitter +
                    " outbound=" + droppedOutbound
            )
        }
        refreshStatus()
    }

    /**
     * Opens both AAudio streams for the current route. Runs on the voice
     * control thread only (route collects, Start, disconnect reopens); the
     * blocking stream calls never run on main. Returns false when the open
     * or start failed, so a disconnect reopen can follow the failure table.
     */
    private fun tryEnsurePipeline(force: Boolean = false): Boolean {
        if (!force) {
            lastReopenAt = null
            lastReopenGeneration = null
        }
        if (!running) {
            tearDownPipeline()
            return true
        }
        val routes = routeStates ?: return true
        val state = try {
            routes.value
        } catch (e: Exception) {
            loggerFine("Dropping route read: $e")
            return true
        }
        // Settling keeps current streams (spec route.md: never observed in
        // practice, never tears down); Idle (and null) stops them.
        if (state is RouteState.Settling) {
            return true
        }
        val (route, profile) = when (state) {
            is RouteState.Ready -> state.route to state.profile
            is RouteState.Fallback -> state.route to state.profile
            else -> {
                tearDownPipeline()
                return true
            }
        }
        val earpiece = try {
            prefs?.value?.earpiece ?: false
        } catch (e: Exception) {
            loggerFine("Dropping prefs read: $e")
            false
        }
        val inputPreset = when (route) {
            AppliedRoute.MEDIA -> INPUT_PRESET_GENERIC
            else -> INPUT_PRESET_VOICE_COMMUNICATION
        }
        // Voice routes hold MODE_IN_COMMUNICATION, and the volume keys and
        // cues use the call stream there, so playback uses the voice usage
        // too: a media usage would follow the media volume instead.
        val usage = when (route) {
            AppliedRoute.MEDIA -> USAGE_MEDIA
            else -> USAGE_VOICE_COMMUNICATION
        }
        // The earpiece preference only picks the built-in output: speaker
        // unless the user chose the earpiece. SCO and media sinks clear it.
        val speakerphone = route == AppliedRoute.VOICE_HANDSET && !earpiece
        val existing = pipeline
        if (!force && existing != null && existing.route == route &&
            existing.profile == profile && existing.inputPreset == inputPreset &&
            existing.usage == usage && existing.speakerphone == speakerphone
        ) {
            // Re-assert: a failed SCO bring-up clears the call device and
            // republishes the same route as Fallback. A no-op when it held;
            // if it was lost, the resulting disconnect reopens the streams.
            setSpeakerphone(speakerphone)
            return true
        }
        tearDownPipeline()
        // The route must be final before open: changing speakerphone after
        // the streams exist can disconnect them, so a speakerphone change
        // rebuilds the streams.
        setSpeakerphone(speakerphone)
        val engine = engineNative
        if (engine == null) {
            failPipeline("voice engine unavailable")
            return false
        }
        val opened = try {
            engine.openStreams(inputPreset, usage)
        } catch (e: Exception) {
            loggerFine("Dropping stream open: $e")
            null
        }
        if (opened == null || opened.size < 2) {
            failPipeline("capture open failed")
            return false
        }
        // Effects are attached on every route before the streams start and
        // released after they stop, before they close.
        val effects = attachCaptureEffects(opened[0])
        val started = try {
            engine.startStreams()
        } catch (e: Exception) {
            loggerFine("Dropping stream start: $e")
            false
        }
        if (!started) {
            failPipeline("playback open failed")
            return false
        }
        pipeline = BuiltPipeline(route, profile, inputPreset, usage, speakerphone, effects, opened[1])
        return true
    }

    /** Stops and closes the live streams, releasing effects between them. */
    private fun tearDownPipeline() {
        if (pipeline == null) return
        pipeline = null
        val engine = engineNative
        try {
            engine?.stopStreams()
        } catch (e: Exception) {
            Log.w(TAG, "Voice stream stop failed: $e")
        }
        releaseCaptureEffects()
        try {
            engine?.closeStreams()
        } catch (e: Exception) {
            Log.w(TAG, "Voice stream close failed: $e")
        }
    }

    /**
     * Failure table: leave voice without streams, report PipelineError, and
     * clear the stored record so the next route or preference change rebuilds
     * instead of returning early on unchanged parameters.
     */
    private fun failPipeline(message: String) {
        pipeline = null
        lastReopenAt = null
        lastReopenGeneration = null
        val engine = engineNative
        try {
            engine?.stopStreams()
        } catch (ignored: Exception) {
        }
        releaseCaptureEffects()
        try {
            engine?.closeStreams()
        } catch (ignored: Exception) {
        }
        Log.w(TAG, "Voice stream failure; retry on next route event: $message")
        if (!_events.tryEmit(VoiceEvent.PipelineError(message))) {
            loggerFine("Dropping PipelineError (event buffer full)")
        }
    }

    private fun attachCaptureEffects(sessionId: Long): List<String> {
        releaseCaptureEffects()
        // AAUDIO_SESSION_ID_NONE (and never-allocated IDs) have no session to
        // attach to. AAudio allocates the ID either way, so production takes
        // the other path on every route.
        if (sessionId <= AAUDIO_SESSION_ID_NONE) return emptyList()
        val id = sessionId.toInt()
        val names = mutableListOf<String>()
        // Echo cancellation only. Native capture already runs RNNoise and the
        // adaptive leveler; stacking the platform noise suppressor and gain
        // control under them degrades speech (double suppression, competing
        // gain loops) and raises the noise floor the VAD thresholds expect.
        // With the leveler off the user has chosen manual gain (amplitude
        // boost), so platform AGC is not substituted either.
        tryEffect(
            "AEC", names,
            { AcousticEchoCanceler.isAvailable() },
        ) { AcousticEchoCanceler.create(id) }
        return names
    }

    private fun tryEffect(
        name: String,
        names: MutableList<String>,
        available: () -> Boolean,
        create: () -> AudioEffect?,
    ) {
        try {
            if (!available()) return
            val effect = create() ?: return
            if (effect.setEnabled(true) == AudioEffect.SUCCESS) {
                attachedEffects.add(effect)
                names.add(name)
            } else {
                effect.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Capture effect $name unavailable: $e")
        }
    }

    private fun releaseCaptureEffects() {
        for (effect in attachedEffects) {
            try {
                effect.release()
            } catch (ignored: Exception) {
            }
        }
        attachedEffects.clear()
    }

    /** One reopen per disconnect, serialized with Start/Stop and route work. */
    private fun handleDisconnect(generation: Long) {
        val current = pipeline ?: return
        if (!running) return
        if (generation != current.generation) return
        val now = clock()
        val reopenedAt = lastReopenAt
        if (reopenedAt != null && lastReopenGeneration == current.generation &&
            now - reopenedAt < REOPEN_FAILURE_WINDOW_MS
        ) {
            failPipeline("stream reopen failed")
            return
        }
        if (!tryEnsurePipeline(force = true)) return
        lastReopenAt = now
        lastReopenGeneration = pipeline?.generation
    }

    private fun setSpeakerphone(on: Boolean) {
        val ctx = context ?: return
        try {
            val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager?
            if (audioManager == null) return
            try {
                audioManager.isSpeakerphoneOn = on
            } catch (e: Exception) {
                Log.w(TAG, "VoIP route: setSpeakerphoneOn threw (" + e.message + ")")
            }
        } catch (e: Exception) {
            Log.w(TAG, "VoIP route: no AudioManager (" + e.message + ")")
        }
    }

    /**
     * Native creation on the call thread.
     * Failure maps to PipelineError plus status, exactly like ensureNative's
     * release path, since a scope-thread throw could never reach the
     * submitter (see submit).
     */
    private fun createNativeOnControl(): Boolean {
        if (engineNative != null) return true
        return try {
            engineNative = engineFactory(this)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Native voice engine creation failed", t)
            if (!_events.tryEmit(VoiceEvent.PipelineError("voice engine unavailable"))) {
                loggerFine("Dropping PipelineError (event buffer full)")
            }
            _status.value = _status.value.copy(lastError = "voice engine unavailable")
            false
        }
    }

    private fun ensureNative() {
        if (engineNative != null) return
        try {
            engineNative = engineFactory(this)
        } catch (t: Throwable) {
            if (BuildConfig.DEBUG) {
                throw IllegalStateException("Native voice engine failed to load", t)
            }
            if (!_events.tryEmit(VoiceEvent.PipelineError("voice engine unavailable"))) {
                loggerFine("Dropping PipelineError (event buffer full)")
            }
            _status.value = _status.value.copy(lastError = "voice engine unavailable")
        }
    }

    private fun pushPolicy() {
        val policy = _latestPolicy.value ?: return
        try {
            engineNative?.setPolicy(
                policy.locallyMuted.toIntArray(),
                policy.knownSessions.toIntArray(),
                policy.transmitAllowed,
                policy.pttPressed,
                policy.voiceTarget,
                policy.bitrate,
                policy.framesPerPacket,
            )
        } catch (e: Exception) {
            loggerFine("Dropping policy push: $e")
        }
    }

    private fun pushSettings() {
        val settings = latestSettings ?: return
        try {
            engineNative?.setSettings(
                when (settings.inputMode) {
                    InputMode.VOICE_ACTIVITY -> 0
                    InputMode.PUSH_TO_TALK -> 1
                    InputMode.CONTINUOUS -> 2
                },
                settings.vadMax,
                settings.vadMin,
                settings.amplitudeBoost,
                settings.adaptiveLeveler,
                effectiveHalfDuplex(settings.halfDuplex, settings.inputMode),
            )
        } catch (e: Exception) {
            loggerFine("Dropping settings push: $e")
        }
    }

    private fun refreshStatus() {
        val stats = try {
            engineNative?.getStats()
        } catch (e: Exception) {
            null
        }
        val crypt = if (stats != null && stats.size >= 4) {
            CryptCounts(good = stats[0], late = stats[1], lost = stats[2], resync = stats[3])
        } else {
            _status.value.localCrypt
        }
        // Effective encoder values (server cap applied) when a policy is
        // published; fall back to the raw targets before the first policy.
        // Fixes 5a.4 regression where `getCurrentBandwidth` read targets and
        // over-reported under a cap (issue 15: VoiceStatus replaces handler).
        val effective = _latestPolicy.value
        val prev = _status.value
        _status.value = VoiceStatus(
            localCrypt = crypt,
            bitrate = effective?.bitrate ?: prev.bitrate,
            framesPerPacket = effective?.framesPerPacket ?: prev.framesPerPacket,
            running = running,
            droppedOutbound = try {
                engineNative?.lastDroppedOutbound() ?: prev.droppedOutbound
            } catch (e: Exception) {
                prev.droppedOutbound
            },
            droppedInbound = try {
                engineNative?.lastDroppedInbound() ?: prev.droppedInbound
            } catch (e: Exception) {
                prev.droppedInbound
            },
            droppedJitter = try {
                engineNative?.lastDroppedJitter() ?: prev.droppedJitter
            } catch (e: Exception) {
                prev.droppedJitter
            },
            lastError = prev.lastError,
        )
    }

    private fun loggerFine(message: String) {
        java.util.logging.Logger.getLogger(TAG).fine(message)
    }

    /** Tears voice down for good (tests and the interop harness). */
    fun close() {
        running = false
        tearDownPipeline()
        try {
            engineNative?.stop()
            engineNative?.destroy()
        } catch (ignored: Exception) {
        }
        engineNative = null
    }
}
