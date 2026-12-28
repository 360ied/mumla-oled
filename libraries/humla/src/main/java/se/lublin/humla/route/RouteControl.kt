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

package se.lublin.humla.route

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.util.Log
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import se.lublin.humla.audio.AudioPlatform
import se.lublin.humla.audio.ScoLink
import se.lublin.humla.client.RouteLifecycle

/**
 * Audio route for the call: voice mode, the SCO link, and which stream
 * profile voice opens. Confined to the call thread: the call invokes the
 * session hooks directly, and device, SCO, preference, and timer events all
 * arrive on the same thread. Publishes [state], [events], and whether the
 * media route is active for the UI.
 */
internal class RouteControl(
    private val platform: AudioPlatform,
    private val sco: ScoLink?,
    private val prefs: Flow<RoutePreferences>,
    private val scope: CoroutineScope,
    private val deviceHandler: Handler,
) : RouteLifecycle {
    companion object {
        internal const val TAG = "RouteControl"

        @VisibleForTesting
        internal const val ROUTE_SETTLE_RECHECK_MS = 3000L

        @VisibleForTesting
        internal const val ROUTE_SETTLE_MAX_RECHECKS = 2

        @VisibleForTesting
        internal const val ROUTE_RECOMPUTE_DEBOUNCE_MS = 300L

        /** How long after another call a lost SCO link is still that call's doing. */
        @VisibleForTesting
        internal const val SCO_INTERRUPTION_TAIL_MS = 5000L

        /** Bluetooth media profiles whose arrival may precede an SCO-capable device. */
        private val BLUETOOTH_MEDIA = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
        )

        // HFP counts as a media sink: Bluetooth activates HFP without waiting
        // for A2DP while the mode is not NORMAL, so holding IN_COMM until
        // A2DP appears lets the system raise SCO first, and the headset may
        // then hold A2DP off.
        private val MEDIA_SINKS = BLUETOOTH_MEDIA + setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
        )
    }

    private val _state: MutableStateFlow<RouteState> = MutableStateFlow(RouteState.Idle)
    val state: StateFlow<RouteState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<RouteEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<RouteEvent> = _events.asSharedFlow()

    private var hasSession = false
    private var scoRequested = false
    private var speakerMedia = false
    // No cached "SCO route active" flag: the decision samples the link (see
    // updateRoute), because a callback-fed copy goes stale on every stop this
    // controller performs itself (ScoLink.stop() reports nothing back).
    private var appliedRoute = AppliedRoute.VOICE_HANDSET
    private val _mediaRouteActive = MutableStateFlow(false)
    /** Also follows preferences and devices without a session, while [state] stays Idle. */
    val mediaRouteActive: StateFlow<Boolean> = _mediaRouteActive.asStateFlow()
    private var modeHeld = false
    // Another call or a ring has the headset, or had it until just now. SCO
    // is asked for again after it, and again if that call's own link closes
    // late and takes ours down.
    private var scoInterrupted = false
    private var scoRestoring = false
    private var interruptionEnd: Job? = null

    private var settleAttempts: Int = 0
    private var debounceJob: Job? = null
    private var settleJob: Job? = null

    private var deviceCallback: AudioDeviceCallback? = null

    /** The SCO link reports here, on the call thread. */
    val scoListener = object : ScoLink.Listener {
        override fun onScoConnected() = post { if (hasSession) onScoLinkChanged(true) }
        override fun onScoDisconnected() = post { if (hasSession) onScoLost(failed = false) { onScoLinkChanged(false) } }
        override fun onScoFailed(reason: String?) = post { if (hasSession) onScoLost(failed = true) { handleScoFailed(reason) } }
    }

    init {
        sco?.listener = scoListener
    }

    // Posted, never inline: a link callback can fire inside our own start().
    private fun post(block: () -> Unit) {
        scope.launch { block() }
    }

    fun retrySco() = post {
        if (scoRequested && hasSession && sco?.isIdle() == true) sco.start()
    }

    private fun setApplied(route: AppliedRoute) {
        appliedRoute = route
        _mediaRouteActive.value = route == AppliedRoute.MEDIA
    }

    /** Without a call, the volume keys follow the route the next one will use. */
    private fun followNextCall() {
        val nextUsesSco = scoRequested && sco?.isScoDeviceAvailable() == true
        setApplied(if (useMediaRoute() && !nextUsesSco) AppliedRoute.MEDIA else AppliedRoute.VOICE_HANDSET)
    }

    /** Starts listening for devices and preferences; called once. */
    fun start() {
        scope.launch {
            registerDeviceListener()
            registerModeListener()
            try {
                prefs.collect { p ->
                    onPrefsChanged(p.bluetoothSco, p.speakerMedia)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Route prefs collection ended", e)
            }
        }
    }

    private fun registerDeviceListener() {
        if (deviceCallback != null) return
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>?) {
                onDevicesChanged(added, forRemoval = false)
            }

            override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>?) {
                onDevicesChanged(removed, forRemoval = true)
            }
        }
        deviceCallback = callback
        try {
            platform.registerDeviceCallback(callback, deviceHandler)
        } catch (e: Exception) {
            Log.w(TAG, "Route device listener registration failed", e)
        }
    }

    private fun registerModeListener() {
        try {
            platform.registerModeListener(deviceHandler) { mode ->
                if (!hasSession) return@registerModeListener
                if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) interruptSco()
                setVoiceMode(appliedRoute != AppliedRoute.MEDIA)
                restoreSco()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Mode listener registration failed", e)
        }
    }

    private fun unregisterDeviceListener() {
        val callback = deviceCallback
        deviceCallback = null
        if (callback != null) {
            try {
                platform.unregisterDeviceCallback(callback)
            } catch (e: Exception) {
                Log.w(TAG, "Route device listener removal failed", e)
            }
        }
    }

    override fun sessionStarted() {
        hasSession = false
        settleAttempts = 0
        // Spec Idle->Settling: publish the pending target first so observers
        // see the settle; recompute below resolves to Ready/Fallback.
        val target = when {
            scoRequested -> AppliedRoute.VOICE_SCO
            !useMediaRoute() -> AppliedRoute.VOICE_HANDSET
            else -> AppliedRoute.MEDIA
        }
        _state.value = RouteState.Settling(target)
        hasSession = true
        // Apply the request to the link, then decide — the same rule as
        // onPrefsChanged. A link still up while SCO is no longer requested is
        // released first, so the first decision cannot publish a route that
        // nothing revisits (a silent self-stop fires no callback).
        updateScoRoute()
        recompute("sync", forceReload = false, isRecheck = false, firstCreate = true)
    }

    override fun sessionEnded() {
        hasSession = false
        cancelRouteDebounce()
        cancelRouteSettle()
        settleAttempts = 0
        interruptionEnd?.cancel()
        scoInterrupted = false
        sco?.let { stopScoLink(it) }
        followNextCall()
        setVoiceMode(false)
        _state.value = RouteState.Idle
    }

    // SCO and speaker-as-media decide the route; the earpiece preference is
    // VoiceEngine's (speakerphone), so an earpiece-only change is a no-op.
    private fun onPrefsChanged(requested: Boolean, media: Boolean) {
        val changed = requested != scoRequested
        val mediaChanged = media != speakerMedia
        scoRequested = requested
        speakerMedia = media
        if (!hasSession) {
            followNextCall()
            return
        }
        if (changed) {
            // Apply the request to the link first, then decide from what it
            // now reports. Deciding first publishes the route being left:
            // the link is still up when a stop turns SCO off, so the gate
            // below would report VOICE_SCO for a route already released.
            updateScoRoute()
            recompute("settings changed", forceReload = true, isRecheck = false, firstCreate = false)
        } else if (mediaChanged) {
            recompute("settings changed", forceReload = false, isRecheck = false, firstCreate = false)
        }
    }

    // Delivered on the call thread (the device handler is its handler).
    private fun onDevicesChanged(added: Array<AudioDeviceInfo>?, forRemoval: Boolean = false) {
        if (!hasSession) {
            followNextCall()
            return
        }
        // Only arrivals may trigger SCO bring-up; removals just re-decide.
        if (!forRemoval) maybeStartRequestedSco(added)
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(ROUTE_RECOMPUTE_DEBOUNCE_MS)
            if (hasSession) {
                val before = _state.value
                recompute("devices changed", forceReload = false, isRecheck = false, firstCreate = false)
                if (_state.value == before && !_events.tryEmit(RouteEvent.DevicesChanged)) {
                    Log.w(TAG, "Route event buffer full; dropped DevicesChanged")
                }
            }
        }
    }

    private fun updateScoRoute() {
        val link = sco ?: return
        if (scoRequested && hasSession) {
            if (otherCallRuns()) interruptSco()
            link.start()
        } else {
            stopScoLink(link)
        }
    }

    // A phone call, a ring (which some headsets play over SCO), or call mode
    // that is not ours. Another app's call beside our own mode shows only
    // once SCO is lost and our mode is released.
    private fun otherCallRuns(): Boolean = try {
        when (platform.mode) {
            AudioManager.MODE_IN_CALL, AudioManager.MODE_RINGTONE -> true
            AudioManager.MODE_IN_COMMUNICATION -> !modeHeld
            else -> false
        }
    } catch (e: Exception) {
        Log.w(TAG, "Mode query failed", e)
        false
    }

    // A headset may also close SCO itself, which must not be fought: only a
    // link that another call took is asked for again, and not after that
    // request failed.
    private inline fun onScoLost(failed: Boolean, decide: () -> Unit) {
        decide()
        if (failed && scoRestoring) scoInterrupted = false
        if (otherCallRuns()) interruptSco()
        restoreSco()
    }

    private fun interruptSco() {
        interruptionEnd?.cancel()
        scoInterrupted = true
        scoRestoring = false
    }

    private fun restoreSco() {
        val link = sco ?: return
        if (!scoInterrupted || !hasSession || otherCallRuns()) return
        if (interruptionEnd?.isActive != true) {
            interruptionEnd = scope.launch {
                delay(SCO_INTERRUPTION_TAIL_MS)
                scoInterrupted = false
            }
        }
        if (!scoRequested || !link.isIdle() || !link.isScoDeviceAvailable()) return
        Log.i(TAG, "The other call is over; asking for SCO again")
        scoRestoring = true
        updateScoRoute()
    }

    // Skips the platform round-trip when already idle: stop() is safe but
    // needlessly releases and bumps the callback generation.
    private fun stopScoLink(link: ScoLink) {
        if (!link.isIdle()) link.stop()
    }

    private fun onScoLinkChanged(active: Boolean) {
        // Trigger only: the decision below re-reads the link, so this event
        // carries no route of its own. A duplicate (or one that raced a stop
        // we performed) therefore cannot publish a stale route, and
        // recompute's change gates keep the no-op case silent.
        //
        // `active` names the event, not the decision: if the two disagree,
        // the log is reporting a stale or duplicated event, which is the
        // useful reading. Deriving the reason from a second sample would
        // instead hide it behind a skewed read.
        val reason = if (active) "Bluetooth SCO connected"
        else "Bluetooth SCO disconnected, falling back to phone audio"
        recompute(reason, forceReload = false, isRecheck = false, firstCreate = false)
    }

    private fun handleScoFailed(reason: String?) {
        if (!hasSession) return
        if (!_events.tryEmit(RouteEvent.ScoFailed(reason))) {
            Log.w(TAG, "Route event buffer full; dropped ScoFailed")
        }
        // Force publish: the route may be unchanged (voice handset before
        // and after), but the status must flip Ready->Fallback per spec.
        recompute("SCO failed", forceReload = true, isRecheck = false, firstCreate = false)
    }

    private fun recompute(reason: String, forceReload: Boolean, isRecheck: Boolean, firstCreate: Boolean) {
        val update = updateRoute()
        val voice = update.voice
        val wasHeld = modeHeld
        setVoiceMode(hasSession && voice)
        if (hasSession && !voice) counterUnrequestedSystemSco(wasHeld, update.scoActive)
        val shouldPublish = hasSession && (firstCreate || forceReload || update.changed)
        if (shouldPublish) {
            val profile = if (voice) StreamProfile.VOICE else StreamProfile.MEDIA
            val next: RouteState = if (!update.scoActive) {
                val isFallback = scoRequested && voice &&
                    update.route == AppliedRoute.VOICE_HANDSET
                if (isFallback && !firstCreate) {
                    RouteState.Fallback(update.route, profile, "SCO unavailable")
                } else {
                    RouteState.Ready(update.route, profile)
                }
            } else {
                RouteState.Ready(update.route, profile)
            }
            val changedState = next != _state.value
            if (changedState || update.changed) {
                _state.value = next
                if (!isRecheck) {
                    if (!_events.tryEmit(RouteEvent.RouteChanged)) {
                        Log.w(TAG, "Route event buffer full; dropped RouteChanged")
                    }
                }
            }
            Log.i(TAG, "$reason; route now $next.")
        } else if (hasSession && _state.value is RouteState.Idle) {
            _state.value = RouteState.Settling(update.route)
            Log.i(TAG, "$reason; route settling $update.")
        }
        // At most ROUTE_SETTLE_MAX_RECHECKS settle rechecks: the initial pass
        // opens the budget, each recheck consumes one; exhaustion cancels
        // and resets (the final recheck already published Ready/Fallback, so
        // SCO-pending sessions land in Fallback per the emit gate above).
        settleAttempts = if (isRecheck) settleAttempts + 1 else 0
        if (hasSession && update.route == AppliedRoute.VOICE_HANDSET && settleAttempts < ROUTE_SETTLE_MAX_RECHECKS) {
            armRouteSettle()
        } else {
            cancelRouteSettle()
            settleAttempts = 0
        }
    }

    private class RouteUpdate(
        val scoActive: Boolean,
        val voice: Boolean,
        val route: AppliedRoute,
        val changed: Boolean,
    )

    /**
     * Decides from the link and the outputs, both sampled live. Neither may
     * be cached across calls: this controller stops the SCO link itself
     * (preference off, session end) and [ScoLink.stop] reports nothing back
     * by contract, so a copy fed by connect/drop callbacks goes stale on
     * exactly the paths that leave SCO. [ScoLink.isActive] is the link state
     * machine's own read, and its callbacks fire after the state flip, so
     * event-driven and live reads agree wherever both exist.
     */
    private fun updateRoute(): RouteUpdate {
        val media = useMediaRoute()
        val scoActive = sco?.isActive() == true
        val voice = scoActive || !media
        val next = when {
            scoActive -> AppliedRoute.VOICE_SCO
            voice -> AppliedRoute.VOICE_HANDSET
            else -> AppliedRoute.MEDIA
        }
        val changed = next != appliedRoute
        setApplied(next)
        return RouteUpdate(scoActive, voice, next, changed)
    }

    /**
     * Claims or gives back call mode. The last app to claim it decides the
     * output for every call, so a call already running elsewhere keeps it,
     * and the mode listener claims it afterwards. Giving it back needs no
     * such care: NORMAL removes only our own entry (AudioService.setMode).
     */
    private fun setVoiceMode(held: Boolean) {
        if (held == modeHeld || !platform.hasManager) return
        if (held && otherCallRuns()) return
        try {
            platform.mode = if (held) AudioManager.MODE_IN_COMMUNICATION else AudioManager.MODE_NORMAL
            modeHeld = held
            Log.i(TAG, if (held) "Call mode claimed" else "Call mode released")
        } catch (e: Exception) {
            Log.w(TAG, "Call mode change failed", e)
        }
    }

    private fun counterUnrequestedSystemSco(wasHeld: Boolean, scoActive: Boolean) {
        val requested = scoRequested
        if (!wasHeld || requested || scoActive) return
        if (!hasSession) return
        try {
            if (platform.mode == AudioManager.MODE_IN_CALL) return
        } catch (_: Exception) {
            return
        }
        if (!isSystemScoOn()) return
        try {
            platform.clearSystemSco()
            Log.i(TAG, "Cleared unrequested system SCO after media flip")
        } catch (e: Exception) {
            Log.w(TAG, "Unrequested SCO clear failed", e)
        }
    }

    private fun isSystemScoOn(): Boolean {
        if (!platform.hasManager) return false
        return try {
            platform.isSystemScoOn()
        } catch (_: Exception) {
            false
        }
    }

    // Arrivals only (the caller skips removals): re-decide never starts.
    // An SCO device in the batch starts bring-up; a Bluetooth media device
    // alone asks the link, since SCO may surface a moment later or only in
    // the availability query.
    private fun maybeStartRequestedSco(added: Array<AudioDeviceInfo>?) {
        val link = sco ?: return
        if (!scoRequested || !hasSession || !link.isIdle() || added == null) return
        val types = added.filterNotNull().map { it.type }
        val scoInAdded = AudioDeviceInfo.TYPE_BLUETOOTH_SCO in types
        if (!scoInAdded && !(types.any { it in BLUETOOTH_MEDIA } && link.isScoDeviceAvailable())) return
        Log.i(TAG, "Bluetooth headset attached with SCO requested; starting bring-up")
        updateScoRoute()
    }

    private fun armRouteSettle() {
        settleJob?.cancel()
        settleJob = scope.launch {
            delay(ROUTE_SETTLE_RECHECK_MS)
            if (!hasSession) return@launch
            recompute("media settle recheck", forceReload = false, isRecheck = true, firstCreate = false)
        }
    }

    private fun cancelRouteSettle() {
        settleJob?.cancel()
        settleJob = null
    }

    private fun cancelRouteDebounce() {
        debounceJob?.cancel()
        debounceJob = null
    }

    /** Without SCO: a media sink is attached, or the speaker plays as media. */
    private fun useMediaRoute(): Boolean {
        if (speakerMedia) return true
        if (!platform.hasManager) return false
        return try {
            platform.getOutputDevices()?.any { it.type in MEDIA_SINKS } == true
        } catch (e: Exception) {
            Log.w(TAG, "Media-sink query failed", e)
            false
        }
    }
}
