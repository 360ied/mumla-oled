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

import android.Manifest
import android.media.AudioManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper
import se.lublin.humla.HumlaRuntime
import se.lublin.humla.client.ClientError
import se.lublin.humla.client.ClientState
import se.lublin.humla.client.FakeConnector
import se.lublin.humla.client.InMemoryLocalFactsStore
import se.lublin.humla.client.LocalFacts
import se.lublin.humla.client.syncSequence
import se.lublin.humla.client.testTarget
import se.lublin.humla.phone.SimPhone.Output
import se.lublin.humla.route.RoutePreferences
import se.lublin.humla.voice.EngineNative
import se.lublin.humla.voice.NativeVoiceEngine
import se.lublin.humla.voice.VoiceEngineTest
import se.lublin.humla.voice.VoiceSettings
import java.util.concurrent.TimeUnit

/**
 * The production [HumlaRuntime] (call, route, SCO manager, voice engine) on
 * a [SimPhone]. Only the server socket and the native engine are fake.
 *
 * Tests use this class's user actions and [problems], never route or voice
 * internals, so the scenarios survive a rewrite of either.
 */
class PhoneRig(prefs: RoutePreferences = RoutePreferences(bluetoothSco = false, earpiece = false)) {
    val phone = SimPhone().also { SimAudioManagerShadow.phone = it }
    val prefs = MutableStateFlow(prefs)
    private val connector = FakeConnector()
    private val scope = CoroutineScope(SupervisorJob())
    private val runtime: HumlaRuntime
    private val callLooper: ShadowLooper
    var inCall = false
        private set

    private class Streams(
        private val phone: SimPhone,
        listener: NativeVoiceEngine.Listener,
    ) : EngineNative by VoiceEngineTest.FakeEngineNative() {
        init {
            phone.onStreamDisconnect = { listener.onStreamDisconnect(it, -899) }
        }

        override fun openStreams(inputPreset: Int, usage: Int) =
            phone.openStreams(inputPreset, usage)?.let { longArrayOf(-1L, it) }
        override fun startStreams() = true
        override fun stopStreams() = Unit
        override fun closeStreams() = phone.closeStreams()
    }

    init {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        runtime = HumlaRuntime(
            context = app,
            scope = scope,
            voiceSettings = MutableStateFlow(VoiceSettings.initial()),
            routePreferences = this.prefs,
            localFacts = InMemoryLocalFactsStore(LocalFacts.empty()),
            engineFactory = { Streams(phone, it) },
            connector = connector,
        )
        // The runtime registers its device callback on the call thread, which
        // is the one way to reach that thread without private access.
        repeat(5_000) { if (phone.callbackLooper == null) Thread.sleep(1) }
        callLooper = shadowOf(checkNotNull(phone.callbackLooper) { "no device callback registered" })
        callLooper.pause()
        advance(10)
        noteKeys()
    }

    /** Lets time pass for the phone and the app together. */
    fun advance(ms: Long) = phone.advance(ms) { callLooper.idleFor(it, TimeUnit.MILLISECONDS) }

    /** Long enough for SCO retries, settle rechecks, and Bluetooth profile timeouts. */
    fun settle() = advance(30_000)

    fun startCall() {
        if (inCall) return
        phone.note("start call")
        refusalsForgiven = phone.scoRefusals
        val opened = connector.opened.size
        runtime.call.connect(testTarget())
        // The connector runs on real IO threads; only this part waits in real time.
        await("socket") { connector.opened.size > opened }
        sync()
        inCall = true
    }

    private fun sync() {
        for (message in syncSequence()) connector.last.deliver(message)
        await("sync") { runtime.call.state.value is ClientState.Connected }
    }

    /** The server connection breaks and the client reconnects by itself. */
    fun loseConnection() {
        if (!inCall) return
        phone.note("connection lost")
        val opened = connector.opened.size
        connector.last.fail(ClientError.Connection("reset", null))
        await("connection loss") { runtime.call.state.value is ClientState.Reconnecting }
        // Time passes only for the retry timer. The connector then runs on
        // real threads, so waiting for it must not cost simulated time.
        await("retry", stepMs = 100) { runtime.call.state.value !is ClientState.Reconnecting }
        await("reconnect") { connector.opened.size > opened }
        phone.note("reconnected")
        sync()
    }

    /**
     * True: a voice call's speakerphone request goes away with the call. The
     * app does not do this; it hides the known request leak, so that a
     * request left behind by a media call can be seen.
     */
    var speakerEndsWithVoiceCall = false

    fun endCall() {
        if (!inCall) return
        phone.note("end call")
        val mediaCall = phone.usage == SimPhone.USAGE_MEDIA
        runtime.call.disconnect()
        await("disconnect") { runtime.call.state.value is ClientState.Idle }
        if (speakerEndsWithVoiceCall && !mediaCall) phone.setSpeakerphone(false)
        inCall = false
        noteKeys()
    }

    private fun await(what: String, stepMs: Long = 0, done: () -> Boolean) {
        repeat(5_000) {
            advance(stepMs)
            if (done()) return
            Thread.sleep(1)
        }
        error("timed out waiting for $what in state ${runtime.call.state.value}")
    }

    fun setPrefs(change: (RoutePreferences) -> RoutePreferences) {
        val before = prefs.value
        prefs.value = change(before)
        if (!before.bluetoothSco && prefs.value.bluetoothSco) refusalsForgiven = phone.scoRefusals
        phone.note("prefs ${prefs.value}")
        advance(0)
        if (!inCall && prefs.value != before) noteKeys()
    }

    /**
     * True: accepts the known volume-key defects, which are that the app
     * looks at the devices only when a call ends or a preference changes,
     * and ignores that the next call will use SCO. Any other wrong key
     * stream still shows.
     */
    var keysMayBeStale = false
    private var staleKeysOnMedia = false
    private fun noteKeys() {
        staleKeysOnMedia = prefs.value.speakerMedia || phone.hasExternalOutput()
    }

    fun close() {
        runtime.close()
        scope.cancel()
    }

    // A headset that closed SCO excuses the app from it for the rest of the
    // call, until the headset reconnects or the user turns SCO on again.
    private var refusalsForgiven = 0
    private fun scoExcused() = phone.scoRefused && phone.scoRefusals > refusalsForgiven

    /** Where the user expects to hear the call, from settings and devices alone. */
    fun expectedOutput(): Output = if (inCall) outputOfCall(scoExcused()) else Output.NONE

    private fun outputOfCall(scoExcused: Boolean): Output = when {
        prefs.value.bluetoothSco && phone.headsetConnected && phone.scoWorks && !scoExcused -> Output.SCO
        phone.wiredConnected && phone.mediaOutput != Output.A2DP -> Output.WIRED
        phone.headsetConnected -> Output.A2DP
        prefs.value.earpiece -> Output.EARPIECE
        else -> Output.SPEAKER
    }

    /** Whether a call heard on [output] should play as media. */
    private fun playsAsMedia(output: Output) = when (output) {
        Output.WIRED, Output.A2DP -> true
        Output.SPEAKER -> prefs.value.speakerMedia
        else -> false
    }

    /** Every settled-state rule that does not hold now; empty when all do. */
    fun problems(): List<String> = buildList {
        fun check(ok: Boolean, what: () -> String) { if (!ok) add(what()) }
        val heard = phone.heardOn()
        val callMode = phone.mode == AudioManager.MODE_IN_COMMUNICATION
        val voiceUsage = phone.usage == SimPhone.USAGE_VOICE
        if (inCall && phone.usage == null) {
            add("in a call without voice streams")
        } else if (inCall && phone.streamsDead) {
            add("in a call on disconnected voice streams")
        } else if (inCall) {
            // After the headset closed SCO, asking for it again is fine too.
            val scoAgain = heard == Output.SCO && prefs.value.bluetoothSco
            check(heard == expectedOutput() || scoAgain) { "heard on $heard, expected ${expectedOutput()}" }
            if (heard == Output.SPEAKER && expectedOutput() == Output.SPEAKER) {
                check(voiceUsage != prefs.value.speakerMedia) { "speaker call mode setting not followed" }
            }
            check(callMode == voiceUsage) { "call mode held=$callMode but voice usage=$voiceUsage" }
            check((phone.preset == SimPhone.PRESET_VOICE) == voiceUsage) { "capture and playback disagree" }
            check(runtime.mediaRouteActive.value == !voiceUsage) { "volume keys follow the other stream" }
            check(!phone.scoUp || prefs.value.bluetoothSco) { "SCO is up without two-way Bluetooth" }
        } else {
            check(phone.usage == null) { "voice streams open without a call" }
            val next = playsAsMedia(outputOfCall(scoExcused = false))
            val onMedia = runtime.mediaRouteActive.value
            check(onMedia == next || keysMayBeStale && onMedia == staleKeysOnMedia) {
                if (next) "volume keys on call, next call is media" else "volume keys on media, next call is voice"
            }
            check(phone.appMode != AudioManager.MODE_RINGTONE) { "the app keeps the phone in ringtone mode" }
            check(phone.appMode != AudioManager.MODE_IN_COMMUNICATION) { "audio mode still held after the call" }
            check(phone.appRequest == null) { "${phone.requestName} request still held after the call" }
            check(phone.deviceListenerCount == 0) { "SCO listener leaked" }
            check(!phone.scoUp) { "SCO still up after the call" }
        }
    }
}
