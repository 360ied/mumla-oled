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

package se.lublin.humla.phone

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import org.robolectric.shadows.AudioDeviceInfoBuilder
import java.util.PriorityQueue
import java.util.concurrent.Executor

/**
 * One simulated phone behind AudioManager and the voice streams: audio
 * mode, the communication-device request, the Bluetooth stack, the SCO
 * link, and the physical output all read and change the same state.
 *
 * Each rule names the AOSP 14 code it copies, or says it was observed on a
 * device. Change a rule only against one of those, never to make a test
 * pass: a wrong rule here pins a bug.
 *
 * The test thread and the call thread take turns (see [PhoneRig]); the lock
 * only publishes state between them.
 */
class SimPhone {
    enum class Output { NONE, SPEAKER, EARPIECE, WIRED, A2DP, SCO }

    private enum class Sco { OFF, CONNECTING, ON }
    private class Event(val at: Long, val order: Int, val run: () -> Unit)

    private val lock = Any()
    private val events = PriorityQueue<Event>(compareBy<Event> { it.at }.thenBy { it.order })
    private var eventOrder = 0
    var now = 0L
        private set

    /** What happened, for failure messages. */
    val trace = mutableListOf<String>()

    private fun log(what: String) {
        trace += "%7.1fs  %s".format(now / 1000.0, what)
    }

    fun note(what: String) = synchronized(lock) { log("---- $what") }

    // --- time -------------------------------------------------------------

    private fun after(ms: Long, run: () -> Unit) {
        events += Event(now + ms, eventOrder++, run)
    }

    /**
     * Runs phone and app up to [ms] from now, in steps short enough that an
     * app timer and the phone events it causes keep their order. [idle] runs
     * the app for that long.
     */
    fun advance(ms: Long, idle: (Long) -> Unit) {
        val end = now + ms
        idle(0)
        while (now < end) {
            val next = synchronized(lock) {
                minOf(end, now + STEP_MS, maxOf(now, events.peek()?.at ?: end))
            }
            idle(next - now)
            synchronized(lock) {
                now = next
                while (events.isNotEmpty() && events.peek()!!.at <= now) events.poll()!!.run()
                changed()
            }
            idle(0)
        }
    }

    // --- audio mode (AudioService.setMode, getAudioModeOwnerHandler) --------

    /** This app's entry in the mode stack; NORMAL means no entry. */
    var appMode = AudioManager.MODE_NORMAL
        private set
    private var appModeSetAt = 0L
    private var cellCall = false
    private var ringing = false
    private var otherAppCall = false
    private var otherAppModeSetAt = 0L

    // Of two unprivileged owners the one that set its mode last wins.
    private fun otherAppFirst() = otherAppCall && otherAppModeSetAt >= appModeSetAt

    // An unprivileged IN_COMMUNICATION owner counts only while it plays or
    // records voice communication, after a 6 s grace period
    // (SetModeDeathHandler.isActive, CHECK_MODE_FOR_UID_PERIOD_MS).
    private fun appOwnsMode(): Boolean = !cellCall && !otherAppFirst() && when (appMode) {
        AudioManager.MODE_NORMAL -> false
        AudioManager.MODE_IN_COMMUNICATION ->
            usage == USAGE_VOICE || preset == PRESET_VOICE || now - appModeSetAt < 6_000
        else -> true
    }

    // getMode reads the owner at once, but routing follows the applied mode:
    // an owner that went inactive keeps it for 6 more seconds
    // (dispatchPlaybackConfigChange's delayed MSG_UPDATE_AUDIO_MODE).
    private var voiceClosedAt = Long.MIN_VALUE / 2
    private fun appDrivesRouting(): Boolean = appOwnsMode() ||
        (!cellCall && !otherAppFirst() && appMode != AudioManager.MODE_NORMAL && now - voiceClosedAt < 6_000)

    private fun someoneDrivesRouting() = cellCall || otherAppCall || appDrivesRouting()

    private fun modeInForce(appOwns: Boolean): Int = when {
        cellCall -> AudioManager.MODE_IN_CALL
        ringing -> AudioManager.MODE_RINGTONE
        appOwns -> appMode
        otherAppCall -> AudioManager.MODE_IN_COMMUNICATION
        else -> AudioManager.MODE_NORMAL
    }

    /** What getMode returns. */
    val mode: Int get() = synchronized(lock) { modeInForce(appOwnsMode()) }

    // Listeners hear each change of the applied mode (onUpdateAudioMode).
    private val modeListeners = mutableMapOf<AudioManager.OnModeChangedListener, Executor>()
    private var lastAppliedMode = AudioManager.MODE_NORMAL

    fun addModeListener(e: Executor, l: AudioManager.OnModeChangedListener) =
        synchronized(lock) { modeListeners[l] = e }

    /** The app claimed call mode during another app's call, which moves that call to our output. */
    var tookOverOtherCall = false
        private set

    fun setMode(mode: Int) = synchronized(lock) {
        if (mode == AudioManager.MODE_IN_COMMUNICATION && otherAppCall) tookOverOtherCall = true
        log("app: setMode(${if (mode == 3) "IN_COMMUNICATION" else mode})")
        appMode = mode
        appModeSetAt = now
        if (mode != AudioManager.MODE_NORMAL) after(6_000) {}
        changed()
    }

    // --- communication device (AudioDeviceBroker) ----------------------------

    /**
     * This app's one communication-route request. setSpeakerphoneOn and
     * setCommunicationDevice write the same entry
     * (onSetCommunicationDeviceForClient), so either replaces the other, and
     * it outlives the call until cleared or the process dies.
     */
    var appRequest: Int? = null
        private set
    val requestName get() = appRequest?.let(::name)

    // topCommunicationRouteClient: the mode owner's request, or ours when
    // nobody owns the mode.
    private fun topRequest(): Int? = if (appDrivesRouting() || !someoneDrivesRouting()) appRequest else null

    fun setSpeakerphone(on: Boolean) = synchronized(lock) {
        if (on && appRequest != SPEAKER) {
            log("app: speakerphone on" + if (appRequest == null) "" else " (replaces ${name(appRequest!!)})")
            appRequest = SPEAKER
        } else if (!on && appRequest == SPEAKER) {
            // Off for a device that is not the current request is a no-op.
            log("app: speakerphone off")
            appRequest = null
        }
        changed()
    }

    fun requestDevice(type: Int): Boolean = synchronized(lock) {
        log("app: setCommunicationDevice(${name(type)})")
        // startBluetoothSco with no active HFP device fails, and the previous
        // request comes back, but the call still returns true.
        if (type != SCO || hfpActive) appRequest = type
        if (type == SCO) scoRefused = false
        changed()
        true
    }

    fun clearRequest() = synchronized(lock) {
        if (appRequest != null) log("app: clearCommunicationDevice (was ${name(appRequest!!)})")
        appRequest = null
        changed()
    }

    // preferredCommunicationDevice, then the platform default.
    private fun communicationType(): Int = when {
        sco == Sco.ON -> SCO
        topRequest() != null && topRequest() != SCO -> topRequest()!!
        wired -> WIRED
        else -> EARPIECE
    }

    fun communicationDevice(): AudioDeviceInfo = synchronized(lock) { device(communicationType()) }

    private val deviceListeners = mutableMapOf<AudioManager.OnCommunicationDeviceChangedListener, Executor>()
    val deviceListenerCount get() = synchronized(lock) { deviceListeners.size }
    private var lastCommunicationType = EARPIECE

    fun addDeviceListener(e: Executor, l: AudioManager.OnCommunicationDeviceChangedListener) =
        synchronized(lock) { deviceListeners[l] = e }

    fun removeDeviceListener(l: AudioManager.OnCommunicationDeviceChangedListener) =
        synchronized<Unit>(lock) { deviceListeners.remove(l) }

    // --- outputs --------------------------------------------------------------

    private var wired = false
    private var a2dpIsNewest = false

    // Media plays on the last connected of wired and A2DP (STRATEGY_MEDIA in
    // audiopolicy Engine.cpp, LastRemovableMediaDevices).
    val mediaOutput: Output
        get() = when {
            a2dpActive && (a2dpIsNewest || !wired) -> Output.A2DP
            wired -> Output.WIRED
            else -> Output.SPEAKER
        }

    private val outputCallbacks = mutableMapOf<AudioDeviceCallback, Handler>()
    private var lastOutputs = listOf(EARPIECE, SPEAKER)

    /** Where the app asked for its device callbacks. */
    val callbackLooper: Looper? get() = synchronized(lock) { outputCallbacks.values.firstOrNull()?.looper }

    private fun outputTypes(): List<Int> = buildList {
        add(EARPIECE)
        add(SPEAKER)
        if (wired) add(WIRED)
        if (hfpActive) add(SCO)
        if (a2dpActive) add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
    }

    fun outputs(): Array<AudioDeviceInfo> = synchronized(lock) { outputTypes().map(::device).toTypedArray() }

    fun communicationDevices(): List<AudioDeviceInfo> = synchronized(lock) {
        outputTypes().filter { it != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }.map(::device)
    }

    fun addOutputCallback(callback: AudioDeviceCallback, handler: Handler) = synchronized<Unit>(lock) {
        outputCallbacks[callback] = handler
        // The framework reports the devices already present on registration.
        val present = outputs()
        handler.post { callback.onAudioDevicesAdded(present) }
    }

    fun removeOutputCallback(callback: AudioDeviceCallback) =
        synchronized<Unit>(lock) { outputCallbacks.remove(callback) }

    // --- Bluetooth --------------------------------------------------------------

    /** False: the headset accepts the SCO request but the link never comes up. */
    var scoWorks = true
    private var headsetOn = false
    private var hfpConnected = false
    private var a2dpConnected = false
    private var hfpActive = false
    private var a2dpActive = false
        set(active) {
            if (active && !field) a2dpIsNewest = true
            field = active
        }
    private var sco = Sco.OFF
    private var scoIsSystem = false
    private var scoAttempt = 0

    /** The headset closed the link; it stays down until the app asks again. */
    var scoRefused = false
        private set

    /** How often the headset has closed the link. */
    var scoRefusals = 0
        private set
    private var a2dpHeldOff = false

    // Counts headset connections, so that what one connection still had
    // coming does not happen to the next.
    private var connection = 0
    private fun afterIfStillConnected(ms: Long, run: () -> Unit) {
        val current = connection
        after(ms) { if (current == connection) run() }
    }

    val scoUp get() = synchronized(lock) { sco == Sco.ON }

    // ActiveDeviceManager.handleHfpConnected: outside MODE_NORMAL, HFP goes
    // active at once instead of waiting for A2DP.
    private fun hfpArrives() {
        hfpConnected = true
        log("headset: HFP connected")
        if (a2dpConnected || mode != AudioManager.MODE_NORMAL) activateHfp()
        else afterIfStillConnected(5_000) { activateHfp() }
        if (a2dpConnected) a2dpActive = true
    }

    // ActiveDeviceManager.handleA2dpConnected. A headset holds A2DP off while
    // SCO runs (observed: docs/.../hfp-sco-capture).
    private fun a2dpArrives() {
        if (sco == Sco.ON) {
            a2dpHeldOff = true
            log("headset: holds A2DP off while SCO is up")
            return
        }
        a2dpConnected = true
        log("headset: A2DP connected")
        if (hfpConnected || mode == AudioManager.MODE_NORMAL) a2dpActive = true
        else afterIfStillConnected(5_000) { a2dpActive = true }
        if (hfpConnected) activateHfp()
    }

    private fun activateHfp() {
        if (hfpActive) return
        hfpActive = true
        // Observed: in communication mode the system raises SCO itself for a
        // fresh HFP device when there is no A2DP to play to.
        afterIfStillConnected(400) {
            if (!a2dpActive && sco == Sco.OFF && mode == AudioManager.MODE_IN_COMMUNICATION) {
                scoIsSystem = true
                sco = Sco.ON
                log("system: raised SCO on its own")
            }
        }
    }

    private fun scoFollowsRequest() {
        val requested = topRequest() == SCO && hfpActive
        when {
            telecomHasSco() && hfpActive -> if (sco != Sco.ON || !scoIsSystem) {
                sco = Sco.ON
                scoIsSystem = true
                log("system: SCO carries the phone call or ring")
            }
            requested && sco == Sco.OFF && !scoRefused -> {
                sco = Sco.CONNECTING
                scoIsSystem = false
                val attempt = ++scoAttempt
                log("SCO connecting")
                after(700) {
                    if (attempt == scoAttempt && sco == Sco.CONNECTING && scoWorks) {
                        sco = Sco.ON
                        log("SCO up")
                    }
                }
            }
            requested -> scoIsSystem = false
            scoIsSystem && someoneDrivesRouting() && hfpActive -> Unit
            sco != Sco.OFF -> dropSco()
        }
    }

    /** The headset plays the ringtone itself, over SCO. */
    var inBandRing = false

    /** How long Telecom's SCO link outlives its phone call or ring. */
    var telecomScoCloseMs = 0L
    private var telecomScoClosing = false

    // Telecom runs its own SCO link for a phone call on the headset, and for
    // a ring if the headset rings in-band (HeadsetService.shouldCallAudioBeActive).
    private fun telecomHasSco() = cellCall || (ringing && inBandRing) || telecomScoClosing

    // The mode returns to NORMAL without waiting for the link to close
    // (CallAudioModeStateMachine, UnfocusedState). BtHelper
    // (SCO_STATE_ACTIVE_EXTERNAL) then connects again for a request that is
    // still there, so there is a gap.
    private fun telecomLeavesSco() {
        if (sco != Sco.ON || telecomHasSco()) return
        if (telecomScoCloseMs == 0L) return dropSco()
        telecomScoClosing = true
        afterIfStillConnected(telecomScoCloseMs) {
            telecomScoClosing = false
            if (sco == Sco.ON && !telecomHasSco()) dropSco()
        }
    }

    private fun dropSco() {
        sco = Sco.OFF
        scoIsSystem = false
        log("SCO down")
        if (a2dpHeldOff) {
            a2dpHeldOff = false
            afterIfStillConnected(300) { a2dpArrives() }
        }
    }

    // --- voice streams ------------------------------------------------------------

    /** Open stream pair; null when closed. */
    var usage: Int? = null
        private set
    var preset: Int? = null
        private set
    var streamOpens = 0
        private set
    private var streamGeneration = 0L
    private var streamOutput = Output.NONE

    /** How long after a device change AAudio reports the disconnect. */
    var disconnectDelayMs = 50L

    /** The open pair was disconnected: it stays silent until the app opens another. */
    var streamsDead = false
        private set

    private fun disconnectStreams() {
        streamsDead = true
        log("streams disconnected")
        onStreamDisconnect(streamGeneration)
    }

    /** Set by the fake native engine; reports a disconnect like AAudio does. */
    var onStreamDisconnect: (Long) -> Unit = {}

    private var streamsBusyUntil = 0L

    /** Returns the new generation, or null while the audio HAL refuses streams. */
    fun openStreams(preset: Int, usage: Int): Long? = synchronized(lock) {
        if (now < streamsBusyUntil) {
            log("app: streams refused")
            return null
        }
        this.preset = preset
        this.usage = usage
        streamsDead = false
        streamOpens++
        streamGeneration++
        streamOutput = heardOn()
        log("app: streams open, ${if (usage == USAGE_VOICE) "voice" else "media"} usage, on $streamOutput")
        changed()
        streamGeneration
    }

    fun closeStreams() = synchronized(lock) {
        if (usage != null) log("app: streams closed")
        if (usage == USAGE_VOICE) voiceClosedAt = now
        usage = null
        preset = null
        streamsDead = false
        streamOutput = Output.NONE
        changed()
    }

    /** The physical output the user hears the call on. */
    fun heardOn(): Output = synchronized(lock) {
        if (streamsDead) Output.NONE else when (usage) {
            null -> Output.NONE
            USAGE_VOICE -> when (communicationType()) {
                SCO -> Output.SCO
                SPEAKER -> Output.SPEAKER
                WIRED -> Output.WIRED
                else -> Output.EARPIECE
            }
            else -> mediaOutput
        }
    }

    // --- one place where consequences follow ----------------------------------------

    private var settling = false

    private fun changed() {
        if (settling) return
        settling = true
        scoFollowsRequest()
        val types = outputTypes()
        val added = (types - lastOutputs.toSet()).map(::device).toTypedArray()
        val removed = (lastOutputs - types.toSet()).map(::device).toTypedArray()
        lastOutputs = types
        for ((callback, handler) in outputCallbacks) {
            if (added.isNotEmpty()) handler.post { callback.onAudioDevicesAdded(added) }
            if (removed.isNotEmpty()) handler.post { callback.onAudioDevicesRemoved(removed) }
        }
        val applied = modeInForce(appDrivesRouting())
        if (applied != lastAppliedMode) {
            lastAppliedMode = applied
            for ((listener, executor) in modeListeners) executor.execute { listener.onModeChanged(applied) }
        }
        val type = communicationType()
        if (type != lastCommunicationType) {
            lastCommunicationType = type
            val info = device(type)
            for ((listener, executor) in deviceListeners.toMap()) {
                executor.execute { listener.onCommunicationDeviceChanged(info) }
            }
        }
        // AAudio disconnects a stream whose device changed, from its own thread.
        val output = heardOn()
        if (usage != null && !streamsDead && output != streamOutput) {
            log("voice moved $streamOutput -> $output")
            streamOutput = output
            val generation = streamGeneration
            after(disconnectDelayMs) {
                if (generation == streamGeneration && usage != null && !streamsDead) disconnectStreams()
            }
        }
        settling = false
    }

    // --- what the user and other apps do ----------------------------------------------

    private fun act(what: String, block: () -> Unit) = synchronized(lock) {
        log("==== $what")
        block()
        changed()
    }

    fun connectHeadset(hfpFirst: Boolean = true, gapMs: Long = 1_500) =
        act("headset on (${if (hfpFirst) "HFP" else "A2DP"} first, ${gapMs}ms apart)") {
            if (headsetOn) return@act
            headsetOn = true
            connection++
            if (hfpFirst) { hfpArrives(); afterIfStillConnected(gapMs) { a2dpArrives() } }
            else { a2dpArrives(); afterIfStillConnected(gapMs) { hfpArrives() } }
        }

    fun disconnectHeadset() = act("headset off") {
        headsetOn = false
        connection++
        scoRefused = false
        hfpConnected = false
        a2dpConnected = false
        hfpActive = false
        a2dpActive = false
        a2dpHeldOff = false
        telecomScoClosing = false
        if (sco != Sco.OFF) log("SCO down")
        sco = Sco.OFF
        scoIsSystem = false
        if (appRequest == SCO) appRequest = null
    }

    fun plugWired() = act("wired headset in") {
        if (!wired) a2dpIsNewest = false
        wired = true
    }
    fun unplugWired() = act("wired headset out") { wired = false }
    fun startCellCall() = act("phone call starts") { cellCall = true }
    fun endCellCall() = act("phone call ends") {
        cellCall = false
        telecomLeavesSco()
    }

    // Telecom's MODE_RINGTONE leaves routing alone (MSG_I_SET_MODE_OWNER).
    fun startRinging() = act("phone rings") { ringing = true }
    fun stopRinging() = act("phone stops ringing") {
        ringing = false
        if (inBandRing) telecomLeavesSco()
    }

    fun startOtherAppCall() = act("another app starts a VoIP call") {
        otherAppCall = true
        otherAppModeSetAt = now
    }
    fun endOtherAppCall() = act("the other VoIP call ends") { otherAppCall = false }

    fun dropScoLink() = act("headset closes the SCO link") {
        if (sco != Sco.ON || telecomHasSco()) return@act
        scoRefused = true
        scoRefusals++
        dropSco()
    }

    fun refuseStreams(ms: Long) = act("streams cannot open for ${ms}ms") {
        streamsBusyUntil = now + ms
        // The HAL restart that causes this also kills what is open.
        if (usage != null && !streamsDead) disconnectStreams()
    }

    val headsetConnected get() = headsetOn
    val wiredConnected get() = wired
    val callElsewhere get() = cellCall || otherAppCall || ringing

    fun describe() = "mode=$mode appMode=$appMode request=$requestName sco=$sco " +
        "outputs=${outputTypes().map(::name)} usage=$usage preset=$preset dead=$streamsDead heardOn=${heardOn()}"

    companion object {
        private const val STEP_MS = 100L
        const val USAGE_MEDIA = 1
        const val USAGE_VOICE = 2
        const val PRESET_VOICE = 7
        private const val SPEAKER = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        private const val EARPIECE = AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        private const val WIRED = AudioDeviceInfo.TYPE_WIRED_HEADSET
        private const val SCO = AudioDeviceInfo.TYPE_BLUETOOTH_SCO

        private val infos = mutableMapOf<Int, AudioDeviceInfo>()
        private fun device(type: Int): AudioDeviceInfo = infos.getOrPut(type) {
            AudioDeviceInfoBuilder.newBuilder().setType(type).build()
        }

        private fun name(type: Int) = when (type) {
            SPEAKER -> "speaker"
            EARPIECE -> "earpiece"
            WIRED -> "wired"
            SCO -> "SCO"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "A2DP"
            else -> "type $type"
        }
    }
}
