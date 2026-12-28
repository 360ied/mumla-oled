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

import android.content.Context
import android.media.AudioManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.os.SystemClock
import android.util.Log
import com.google.protobuf.ByteString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import se.lublin.humla.HumlaNative
import se.lublin.humla.client.CryptCounts
import se.lublin.humla.model.TalkState
import se.lublin.humla.net.CryptKeys
import se.lublin.humla.net.UdpFormat
import se.lublin.humla.net.VoiceEvent
import se.lublin.humla.net.VoiceLink
import se.lublin.humla.net.ProtobufMessages
import se.lublin.humla.route.AppliedRoute
import se.lublin.humla.route.RouteEvent
import se.lublin.humla.route.RoutePreferences
import se.lublin.humla.route.RouteState
import se.lublin.humla.route.StreamProfile

/**
 * The call's voice over the native engine: it starts and stops network
 * voice for the call and opens the AAudio streams for the current route.
 *
 * Everything here runs on the call thread ([scope]). The native engine
 * calls the [NativeVoiceEngine.Listener] methods from the thread where
 * each event happens; the ones the call handles are posted to [scope].
 */
class VoiceEngine @JvmOverloads constructor(
    private val tunnelSink: (ByteArray) -> Unit = {},
    private val talkPublisher: TalkActivityPublisher = TalkActivityPublisher(),
    private val scope: CoroutineScope,
    private val engineFactory: (NativeVoiceEngine.Listener) -> EngineNative = { NativeVoiceEngine(it) },
    private val context: Context? = null,
    private val routeStates: StateFlow<RouteState>? = null,
    private val prefs: StateFlow<RoutePreferences>? = null,
    private val routeEvents: SharedFlow<RouteEvent>? = null,
    // Unit tests run with a frozen SystemClock, so they inject their own.
    internal var clock: () -> Long = { SystemClock.elapsedRealtime() },
) : VoiceLink, NativeVoiceEngine.Listener {
    companion object {
        private val TAG: String = VoiceEngine::class.java.name

        // AAudio enum values from the NDK's aaudio/AAudio.h.
        private const val INPUT_PRESET_GENERIC = 1
        private const val INPUT_PRESET_VOICE_COMMUNICATION = 7
        private const val USAGE_MEDIA = 1
        private const val USAGE_VOICE_COMMUNICATION = 2
        private const val AAUDIO_SESSION_ID_NONE = -1L
        private const val REOPEN_FAILURE_WINDOW_MS = 5_000L
        internal const val RETRY_MS = 3_000L
    }

    override var listener: VoiceLink.Listener? = null

    /** Talk levels, reported by native render and capture. */
    val talkActivity: StateFlow<TalkActivity> = talkPublisher.talkActivity

    private val _events = MutableSharedFlow<VoiceEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<VoiceEvent> = _events.asSharedFlow()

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
    // Released after the streams stop and before they close.
    private val attachedEffects = mutableListOf<AudioEffect>()
    // The last disconnect reopen: a second disconnect of the pair it built
    // within the window means reopening does not help.
    private var lastReopenAt: Long? = null
    private var lastReopenGeneration: Long? = null
    private var retryJob: Job? = null
    // One report per failure, however often the retry fails.
    private var failureReported = false

    internal fun pipelineForTests(): BuiltPipeline? = pipeline

    private var native: EngineNative? = null
    private var nativeFailed = false
    private var host: String? = null
    private var port = 0
    private var running = false
    private var usingUdp = false
    private var policy: VoicePolicy? = null
    private var settings: VoiceSettings? = null

    init {
        // Voice follows the route (route.md): open the streams in Ready or
        // Fallback, rebuild them when the route or the earpiece preference
        // changes, stop them on Idle. Null in tests without AAudio.
        if (routeStates != null) {
            scope.launch { listOfNotNull(routeStates, prefs).merge().collect { ensurePipeline() } }
        }
        // A headset swap can break the streams without changing the route.
        // As a route change does, this reopens failed streams at once
        // and lets live ones reopen again.
        if (routeEvents != null) {
            scope.launch {
                routeEvents.collect { if (it is RouteEvent.DevicesChanged) ensurePipeline() }
            }
        }
    }

    /** The native engine, created on first use; null if it cannot load. */
    private fun engine(): EngineNative? {
        native?.let { return it }
        if (nativeFailed) return null
        HumlaNative.ensureLoaded()
        return try {
            engineFactory(this).also { native = it }
        } catch (t: Throwable) {
            Log.w(TAG, "Native voice engine creation failed", t)
            nativeFailed = true
            _events.tryEmit(VoiceEvent.PipelineError("voice engine unavailable"))
            null
        }
    }

    /** The session's filter, gate, and encoder settings. */
    fun setPolicy(policy: VoicePolicy) {
        this.policy = policy
        pushPolicy()
    }

    /** The user's capture and playback settings. */
    fun setSettings(settings: VoiceSettings) {
        this.settings = settings
        pushSettings()
    }

    override fun start(host: String, port: Int, format: UdpFormat, keys: CryptKeys?) {
        if (running) stop()
        val engine = engine() ?: return
        this.host = host
        this.port = port
        running = true
        usingUdp = false
        engine.setFormat(if (format == UdpFormat.PROTOBUF) 1 else 0)
        if (keys != null && keys.isWellFormed()) {
            engine.setKeys(keys.key.toByteArray(), keys.clientNonce.toByteArray(), keys.serverNonce.toByteArray())
        }
        // Without the model the denoiser passes input through.
        context?.let { ctx ->
            RnnoiseModel.load(ctx)
            RnnoiseModel.cached()?.let { engine.setRnnoiseModel(it) }
        }
        // No stream is live here, so nothing races the reset.
        engine.reset()
        pushPolicy()
        pushSettings()
        engine.setVoiceRoute(false)
        ensurePipeline()
    }

    override fun stop() {
        running = false
        retryJob?.cancel()
        usingUdp = false
        host = null
        // Streams first, so no callback runs; then native stop closes the
        // socket and reports nobody talking.
        tearDownPipeline()
        // The platform keeps the request until it is taken back.
        setSpeakerphone(false)
        native?.stop()
    }

    override fun setUdp(udp: Boolean) {
        usingUdp = udp
        val engine = native ?: return
        engine.setVoiceRoute(udp)
        // The socket stays open across tunnel switches until stop.
        val h = host
        if (udp && running && h != null && !engine.start(h, port)) {
            scope.launch { listener?.onUdpUnavailable() }
        }
    }

    override fun sendPing(timestampMicros: Long) {
        if (usingUdp && running) native?.sendPing(timestampMicros)
    }

    override fun setKeys(keys: CryptKeys) {
        if (!keys.isWellFormed()) return
        native?.setKeys(keys.key.toByteArray(), keys.clientNonce.toByteArray(), keys.serverNonce.toByteArray())
    }

    override fun setDecryptIv(iv: ByteString) {
        if (iv.size() == 16) native?.setDecryptIv(iv.toByteArray())
    }

    override fun encryptIv(): ByteString {
        val raw = native?.getEncryptIv()
        return if (raw != null && raw.size == 16) ByteString.copyFrom(raw) else ByteString.EMPTY
    }

    override fun queueTunnelled(packet: ByteArray) {
        if (packet.isNotEmpty()) native?.queueTunnelled(packet)
    }

    override fun removeUser(session: Int) {
        native?.removeUser(session)
    }

    override fun localCrypt(): CryptCounts {
        val s = native?.getStats()
        return if (s != null && s.size >= 4) CryptCounts(good = s[0], late = s[1], lost = s[2], resync = s[3])
        else CryptCounts.zero()
    }

    // The effective encoder values (server cap applied) once a policy exists.
    override fun bandwidth(): Int =
        ProtobufMessages.calculateAudioBandwidth(policy?.bitrate ?: 40000, policy?.framesPerPacket ?: 2)

    /** Drives the render callback body directly (tests). */
    fun render(out: ShortArray?, offset: Int, length: Int): Int = native?.render(out, offset, length) ?: 0

    /** Drives the capture callback body directly (tests). */
    fun captureFrame(pcm: ShortArray, offset: Int, length: Int) {
        native?.captureFrame(pcm, offset, length)
    }

    // Native receive thread.
    override fun onUdpPing(timestampMicros: Long, serverVersionV2: Long, maxBandwidth: Int) {
        val v2 = serverVersionV2.takeIf { it != 0L }
        val bw = maxBandwidth.takeIf { it != 0 }
        scope.launch { listener?.onUdpPing(timestampMicros, v2, bw) }
    }

    // Native receive thread.
    override fun onCryptResync() {
        scope.launch { listener?.onCryptResyncNeeded() }
    }

    // Native receive thread.
    override fun onUdpUnavailable() {
        scope.launch { listener?.onUdpUnavailable() }
    }

    // AAudio's error thread: the reopen runs on the call thread.
    override fun onStreamDisconnect(generation: Long, error: Int) {
        Log.w(TAG, "Voice stream error $error (generation $generation)")
        scope.launch { handleDisconnect(generation) }
    }

    // Capture callback: hand the packet to the TCP connection. A full
    // outbound queue drops the frame rather than throwing into native.
    override fun onTunnelPacket(packet: ByteArray) {
        try {
            tunnelSink(packet)
        } catch (e: Exception) {
            Log.w(TAG, "Dropping tunnelled voice: $e")
        }
    }

    // Render callback, or the call thread when native clears.
    override fun onTalk(sessions: IntArray, states: IntArray) {
        val levels = HashMap<Int, TalkState>(sessions.size)
        for (index in 0 until minOf(sessions.size, states.size)) {
            // Passive never arrives: absence is passive.
            val state = when (states[index]) {
                0 -> TalkState.TALKING
                1 -> TalkState.SHOUTING
                3 -> TalkState.WHISPERING
                else -> null
            }
            if (state != null) levels[sessions[index]] = state
        }
        talkPublisher.setUsers(levels)
    }

    // Capture callback, or the call thread when native clears.
    override fun onSelfTalking(talking: Boolean) {
        talkPublisher.setSelfTalking(talking)
    }

    /**
     * Opens both AAudio streams for the current route, or keeps the ones
     * already open for it. Returns false when the open failed.
     */
    private fun ensurePipeline(force: Boolean = false): Boolean {
        retryJob?.cancel()
        if (!force) {
            lastReopenAt = null
            lastReopenGeneration = null
            failureReported = false
        }
        if (!running) {
            tearDownPipeline()
            return true
        }
        val state = routeStates?.value ?: return true
        // Settling keeps the current streams; Idle stops them.
        if (state is RouteState.Settling) return true
        val (route, profile) = when (state) {
            is RouteState.Ready -> state.route to state.profile
            is RouteState.Fallback -> state.route to state.profile
            else -> {
                tearDownPipeline()
                return true
            }
        }
        val inputPreset = if (route == AppliedRoute.MEDIA) INPUT_PRESET_GENERIC else INPUT_PRESET_VOICE_COMMUNICATION
        // Voice routes hold MODE_IN_COMMUNICATION, where the volume keys
        // follow the call stream, so playback uses the voice usage too.
        val usage = if (route == AppliedRoute.MEDIA) USAGE_MEDIA else USAGE_VOICE_COMMUNICATION
        // The built-in output is the speaker unless the user chose the
        // earpiece. SCO and media sinks clear it.
        val speakerphone = route == AppliedRoute.VOICE_HANDSET && prefs?.value?.earpiece != true
        val existing = pipeline
        if (!force && existing != null && existing.route == route &&
            existing.profile == profile && existing.inputPreset == inputPreset &&
            existing.usage == usage && existing.speakerphone == speakerphone
        ) {
            // A failed SCO bring-up republishes the same route as Fallback;
            // re-assert the output in case the platform dropped it.
            setSpeakerphone(speakerphone)
            return true
        }
        tearDownPipeline()
        // Changing speakerphone under open streams can disconnect them, so
        // it is set before they open.
        setSpeakerphone(speakerphone)
        val engine = native
        if (engine == null) {
            failPipeline("voice engine unavailable")
            return false
        }
        val opened = engine.openStreams(inputPreset, usage)
        if (opened == null || opened.size < 2) {
            failPipeline("capture open failed")
            return false
        }
        val effects = attachCaptureEffects(opened[0], echoCancel = route != AppliedRoute.MEDIA)
        if (!engine.startStreams()) {
            failPipeline("playback open failed")
            return false
        }
        pipeline = BuiltPipeline(route, profile, inputPreset, usage, speakerphone, effects, opened[1])
        return true
    }

    private fun closeStreams() {
        native?.stopStreams()
        for (effect in attachedEffects) effect.release()
        attachedEffects.clear()
        native?.closeStreams()
    }

    private fun tearDownPipeline() {
        if (pipeline == null) return
        pipeline = null
        closeStreams()
    }

    /**
     * Closes the streams, tells the chat log, and tries again shortly: what
     * broke them, often another call, may be over by then.
     */
    private fun failPipeline(message: String) {
        pipeline = null
        lastReopenAt = null
        lastReopenGeneration = null
        closeStreams()
        Log.w(TAG, "Voice streams failed; retrying in $RETRY_MS ms: $message")
        if (!failureReported) _events.tryEmit(VoiceEvent.PipelineError(message))
        failureReported = true
        retryJob = scope.launch {
            delay(RETRY_MS)
            retryJob = null
            reopen()
        }
    }

    // Echo cancellation only: native capture already runs RNNoise and the
    // leveler, and the platform suppressor and AGC fight them. Outside call
    // mode it is held off, since a device may insert one by default.
    private fun attachCaptureEffects(sessionId: Long, echoCancel: Boolean): List<String> {
        if (sessionId <= AAUDIO_SESSION_ID_NONE || !AcousticEchoCanceler.isAvailable()) return emptyList()
        val aec = try {
            AcousticEchoCanceler.create(sessionId.toInt())
        } catch (e: RuntimeException) {
            Log.w(TAG, "Echo canceler unavailable: $e")
            null
        } ?: return emptyList()
        if (aec.setEnabled(echoCancel) != AudioEffect.SUCCESS) {
            aec.release()
            return emptyList()
        }
        attachedEffects.add(aec)
        return if (echoCancel) listOf("AEC") else emptyList()
    }

    /** Reopens at once; after a quick second disconnect, only later. */
    private fun handleDisconnect(generation: Long) {
        val current = pipeline ?: return
        if (!running || generation != current.generation) return
        val now = clock()
        val reopenedAt = lastReopenAt
        if (reopenedAt != null && lastReopenGeneration == current.generation &&
            now - reopenedAt < REOPEN_FAILURE_WINDOW_MS
        ) {
            failPipeline("stream reopen failed")
            return
        }
        failureReported = false
        reopen()
    }

    private fun reopen() {
        if (!ensurePipeline(force = true)) return
        lastReopenAt = clock()
        lastReopenGeneration = pipeline?.generation
    }

    private fun setSpeakerphone(on: Boolean) {
        val audioManager = context?.getSystemService(Context.AUDIO_SERVICE) as AudioManager? ?: return
        audioManager.isSpeakerphoneOn = on
    }

    private fun pushPolicy() {
        val p = policy ?: return
        val known = p.knownSessions.toIntArray()
        native?.setPolicy(
            p.locallyMuted.toIntArray(),
            known,
            FloatArray(known.size) { p.userGains[known[it]] ?: 1f },
            p.transmitAllowed,
            p.pttPressed,
            p.voiceTarget,
            p.bitrate,
            p.framesPerPacket,
        )
    }

    private fun pushSettings() {
        val s = settings ?: return
        native?.setSettings(
            when (s.inputMode) {
                InputMode.VOICE_ACTIVITY -> 0
                InputMode.PUSH_TO_TALK -> 1
                InputMode.CONTINUOUS -> 2
            },
            s.vadMax,
            s.vadMin,
            s.amplitudeBoost,
            s.adaptiveLeveler,
            s.halfDuplex && s.inputMode == InputMode.PUSH_TO_TALK,
        )
    }

    /** Tears voice down for good (tests and the interop harness). */
    fun close() {
        stop()
        native?.destroy()
        native = null
    }
}
