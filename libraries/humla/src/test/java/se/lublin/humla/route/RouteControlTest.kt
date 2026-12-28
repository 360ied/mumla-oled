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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import se.lublin.humla.audio.AudioPlatform
import se.lublin.humla.audio.ScoLink

@OptIn(ExperimentalCoroutinesApi::class)
class RouteControlTest {
    private class FakePlatform : AudioPlatform {
        var hasManagerValue = true
        var modeValue: Int = AudioManager.MODE_NORMAL
        /** The mode of a phone call or ring, which wins over ours. */
        var otherMode: Int? = null
        val modesSet = mutableListOf<Int>()
        var devices: Array<AudioDeviceInfo>? = emptyArray()
        var capturedCallback: AudioDeviceCallback? = null

        override val hasManager: Boolean get() = hasManagerValue
        override var mode: Int
            get() = otherMode ?: modeValue
            set(value) {
                modesSet += value
                modeValue = value
            }
        override fun getOutputDevices(): Array<AudioDeviceInfo>? = devices
        override fun registerDeviceCallback(callback: AudioDeviceCallback, handler: Handler) {
            capturedCallback = callback
        }
        override fun unregisterDeviceCallback(callback: AudioDeviceCallback) {
            if (capturedCallback === callback) capturedCallback = null
        }
        var modeListener: ((Int) -> Unit)? = null
        override fun registerModeListener(handler: Handler, listener: (Int) -> Unit) {
            modeListener = listener
        }
        override fun isSystemScoOn(): Boolean = false
        override fun clearSystemSco() {}
    }

    private class FakeSco : ScoLink {
        override var listener: ScoLink.Listener? = null
        var idleValue = true
        var activeValue = false
        var startCount = 0
        var stopCount = 0

        override fun start() {
            if (!idleValue || activeValue) return
            startCount++
            idleValue = false
        }

        override fun stop() {
            stopCount++
            idleValue = true
            activeValue = false
        }

        override fun isIdle(): Boolean = idleValue
        override fun isActive(): Boolean = activeValue
        override fun isScoDeviceAvailable(): Boolean = true
    }

    private fun newControl(
        platform: FakePlatform = FakePlatform(),
        sco: FakeSco = FakeSco(),
        prefs: MutableStateFlow<RoutePreferences> = MutableStateFlow(
            RoutePreferences(bluetoothSco = false, earpiece = false),
        ),
        scope: kotlinx.coroutines.CoroutineScope,
    ): RouteControl {
        val handler = mock(Handler::class.java)
        // Child scope: close() cancels only this child, never the TestScope.
        val child = kotlinx.coroutines.CoroutineScope(
            scope.coroutineContext + kotlinx.coroutines.SupervisorJob(),
        )
        return RouteControl(platform, sco, prefs, child, handler)
    }

    @Test
    fun sessionStartedPublishesReadyVoice() = runTest {
        val control = newControl(scope = this)
        control.sessionStarted()
        runCurrent()
        val state = control.state.value
        assertTrue(state is RouteState.Ready)
        val ready = state as RouteState.Ready
        assertEquals(AppliedRoute.VOICE_HANDSET, ready.route)
        assertEquals(StreamProfile.VOICE, ready.profile)
        runCurrent()
    }

    @Test
    fun backToBackStartThenEndSettlesIdle() = runTest {
        val control = newControl(scope = this)
        // No runCurrent between submits: Ended must not be epoch-dropped.
        control.sessionStarted()
        control.sessionEnded()
        runCurrent()
        assertTrue(control.state.value is RouteState.Idle)
        runCurrent()
    }

    @Test
    fun sessionEndedReturnsToIdle() = runTest {
        val control = newControl(scope = this)
        control.sessionStarted()
        runCurrent()
        control.sessionEnded()
        runCurrent()
        assertTrue(control.state.value is RouteState.Idle)
        runCurrent()
    }

    @Test
    fun mediaSinkSelectsMediaRoute() = runTest {
        val platform = FakePlatform()
        platform.devices = arrayOf(mock(AudioDeviceInfo::class.java).apply {
            org.mockito.Mockito.`when`(type).thenReturn(AudioDeviceInfo.TYPE_WIRED_HEADSET)
        })
        val control = newControl(platform = platform, scope = this)
        control.sessionStarted()
        runCurrent()
        val state = control.state.value
        assertTrue(state is RouteState.Ready)
        assertEquals(AppliedRoute.MEDIA, (state as RouteState.Ready).route)
        assertEquals(StreamProfile.MEDIA, state.profile)
        runCurrent()
    }

    @Test
    fun scoActiveSelectsScoRoute() = runTest {
        val sco = FakeSco()
        sco.activeValue = false
        sco.idleValue = false
        val control = newControl(sco = sco, scope = this)
        control.sessionStarted()
        runCurrent()
        // Simulate SCO link coming up.
        sco.activeValue = true
        control.scoListener.onScoConnected()
        runCurrent()
        val state = control.state.value
        assertTrue(state is RouteState.Ready)
        assertEquals(AppliedRoute.VOICE_SCO, (state as RouteState.Ready).route)
        runCurrent()
    }

    @Test
    fun scoFailedPublishesFallback() = runTest {
        val sco = FakeSco()
        val prefs = MutableStateFlow(
            RoutePreferences(bluetoothSco = true, earpiece = false),
        )
        val control = newControl(sco = sco, prefs = prefs, scope = this)
        control.start()
        runCurrent()
        control.sessionStarted()
        runCurrent()
        control.scoListener.onScoFailed("timeout")
        runCurrent()
        val state = control.state.value
        assertTrue(state is RouteState.Fallback)
        assertEquals(AppliedRoute.VOICE_HANDSET, (state as RouteState.Fallback).route)
        runCurrent()
    }

    @Test
    fun deviceRemovalDoesNotStartSco() = runTest {
        val platform = FakePlatform()
        val sco = FakeSco()
        val prefs = MutableStateFlow(
            RoutePreferences(bluetoothSco = true, earpiece = false),
        )
        val control = newControl(platform = platform, sco = sco, prefs = prefs, scope = this)
        control.start()
        runCurrent()
        control.sessionStarted()
        runCurrent()
        // Force the link back to idle, then deliver a removal containing an
        // SCO device: removals must re-decide only, never bring-up.
        sco.stop()
        val before = sco.startCount
        val callback = platform.capturedCallback
        assertTrue(callback != null)
        val removed = arrayOf(mock(AudioDeviceInfo::class.java).apply {
            org.mockito.Mockito.`when`(type).thenReturn(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        })
        callback!!.onAudioDevicesRemoved(removed)
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(before, sco.startCount)
        runCurrent()
    }

    @Test
    fun retryScoStartsLinkWhenRequestedAndIdle() = runTest {
        val sco = FakeSco()
        val prefs = MutableStateFlow(
            RoutePreferences(bluetoothSco = true, earpiece = false),
        )
        val control = newControl(sco = sco, prefs = prefs, scope = this)
        // Load prefs (start collects the prefs flow onto the route scope).
        control.start()
        runCurrent()
        control.sessionStarted()
        runCurrent()
        // SessionStarted already brought the link up once; force it back to
        // idle and reset the counter so the retry has observable work.
        sco.stop()
        val before = sco.startCount
        control.retrySco()
        runCurrent()
        assertEquals(before + 1, sco.startCount)
        assertTrue(control.state.value !is RouteState.Idle)
        runCurrent()
    }

    private fun device(deviceType: Int): AudioDeviceInfo = mock(AudioDeviceInfo::class.java).apply {
        org.mockito.Mockito.`when`(type).thenReturn(deviceType)
    }

    /**
     * A headset whose HFP side arrives before A2DP must leave the voice
     * route at once: holding IN_COMM with HFP active lets the system raise
     * SCO, and the headset may then never bring A2DP up.
     */
    @Test
    fun hfpArrivalReleasesVoiceMode() = runTest {
        val platform = FakePlatform()
        val control = newControl(platform = platform, scope = this)
        control.start()
        runCurrent()
        control.sessionStarted()
        runCurrent()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, platform.modeValue)
        platform.devices = arrayOf(device(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        platform.capturedCallback!!.onAudioDevicesAdded(platform.devices)
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()
        val state = control.state.value
        assertTrue(state is RouteState.Ready)
        assertEquals(AppliedRoute.MEDIA, (state as RouteState.Ready).route)
        assertEquals(AudioManager.MODE_NORMAL, platform.modeValue)
        runCurrent()
    }

    /** Another call keeps its mode; ours is claimed after it, and given back even during one. */
    @Test
    fun callModeWaitsForAnotherCall() = runTest {
        for (other in listOf(
            AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_IN_CALL, AudioManager.MODE_RINGTONE,
        )) {
            val platform = FakePlatform()
            val control = newControl(platform = platform, scope = this)
            control.start()
            runCurrent()
            platform.otherMode = other
            control.sessionStarted()
            assertEquals(emptyList<Int>(), platform.modesSet)
            platform.otherMode = null
            platform.modeListener!!(AudioManager.MODE_NORMAL)
            assertEquals(listOf(AudioManager.MODE_IN_COMMUNICATION), platform.modesSet)
            platform.otherMode = other
            control.sessionEnded()
            assertEquals(listOf(AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_NORMAL), platform.modesSet)
        }
    }

    /**
     * The decision must follow the link, not a copy of it: a stop this
     * controller performs itself leaves the link silent by contract, so a
     * cached flag would strand the route on SCO for the rest of the session.
     */
    @Test
    fun routeDecisionFollowsLinkStateNotEvents() = runTest {
        val platform = FakePlatform()
        platform.devices = arrayOf(device(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        val sco = FakeSco()
        val prefs = MutableStateFlow(
            RoutePreferences(bluetoothSco = true, earpiece = false),
        )
        val control = newControl(platform = platform, sco = sco, prefs = prefs, scope = this)
        control.start()
        runCurrent()
        control.sessionStarted()
        runCurrent()
        sco.idleValue = false
        sco.activeValue = true
        control.scoListener.onScoConnected()
        runCurrent()
        assertEquals(AppliedRoute.VOICE_SCO, (control.state.value as RouteState.Ready).route)
        // Drop the link behind the controller's back (no callback), then
        // trigger a re-decision through an unrelated device event.
        sco.stop()
        platform.capturedCallback!!.onAudioDevicesAdded(
            arrayOf(device(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)),
        )
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()
        val state = control.state.value
        assertTrue(state is RouteState.Ready)
        assertEquals(AppliedRoute.MEDIA, (state as RouteState.Ready).route)
        assertEquals(StreamProfile.MEDIA, state.profile)
        runCurrent()
    }

    @Test
    fun scoPreferenceOffWhileActiveFallsBackToMedia() = runTest {
        val platform = FakePlatform()
        platform.devices = arrayOf(device(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        val sco = FakeSco()
        val prefs = MutableStateFlow(
            RoutePreferences(bluetoothSco = true, earpiece = false),
        )
        val control = newControl(platform = platform, sco = sco, prefs = prefs, scope = this)
        control.start()
        runCurrent()
        control.sessionStarted()
        runCurrent()
        sco.idleValue = false
        sco.activeValue = true
        control.scoListener.onScoConnected()
        runCurrent()
        assertEquals(AppliedRoute.VOICE_SCO, (control.state.value as RouteState.Ready).route)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, platform.modeValue)
        val stopsBefore = sco.stopCount
        prefs.value = prefs.value.copy(bluetoothSco = false)
        runCurrent()
        assertEquals(stopsBefore + 1, sco.stopCount)
        val state = control.state.value
        assertTrue(state is RouteState.Ready)
        assertEquals(AppliedRoute.MEDIA, (state as RouteState.Ready).route)
        assertEquals(StreamProfile.MEDIA, state.profile)
        assertEquals(AudioManager.MODE_NORMAL, platform.modeValue)
        runCurrent()
    }

    @Test
    fun scoPreferenceOffWithoutMediaSinkKeepsHandsetVoice() = runTest {
        val platform = FakePlatform()
        val sco = FakeSco()
        val prefs = MutableStateFlow(
            RoutePreferences(bluetoothSco = true, earpiece = false),
        )
        val control = newControl(platform = platform, sco = sco, prefs = prefs, scope = this)
        control.start()
        runCurrent()
        control.sessionStarted()
        runCurrent()
        sco.idleValue = false
        sco.activeValue = true
        control.scoListener.onScoConnected()
        runCurrent()
        assertEquals(AppliedRoute.VOICE_SCO, (control.state.value as RouteState.Ready).route)
        prefs.value = prefs.value.copy(bluetoothSco = false)
        runCurrent()
        // Voice by absence, and not a fallback: SCO is no longer requested.
        val state = control.state.value
        assertTrue(state is RouteState.Ready)
        assertEquals(AppliedRoute.VOICE_HANDSET, (state as RouteState.Ready).route)
        assertEquals(StreamProfile.VOICE, state.profile)
        runCurrent()
    }

    @Test
    fun scoPreferenceOffOnOffRepublishesScoThenMedia() = runTest {
        val platform = FakePlatform()
        platform.devices = arrayOf(device(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        val sco = FakeSco()
        val prefs = MutableStateFlow(
            RoutePreferences(bluetoothSco = false, earpiece = false),
        )
        val control = newControl(platform = platform, sco = sco, prefs = prefs, scope = this)
        control.start()
        runCurrent()
        control.sessionStarted()
        runCurrent()
        assertEquals(AppliedRoute.MEDIA, (control.state.value as RouteState.Ready).route)

        prefs.value = prefs.value.copy(bluetoothSco = true)
        runCurrent()
        sco.activeValue = true
        control.scoListener.onScoConnected()
        runCurrent()
        assertEquals(AppliedRoute.VOICE_SCO, (control.state.value as RouteState.Ready).route)

        // The reported failure: leaving SCO must publish the media route.
        prefs.value = prefs.value.copy(bluetoothSco = false)
        runCurrent()
        assertEquals(AppliedRoute.MEDIA, (control.state.value as RouteState.Ready).route)

        prefs.value = prefs.value.copy(bluetoothSco = true)
        runCurrent()
        sco.activeValue = true
        control.scoListener.onScoConnected()
        runCurrent()
        assertEquals(AppliedRoute.VOICE_SCO, (control.state.value as RouteState.Ready).route)

        prefs.value = prefs.value.copy(bluetoothSco = false)
        runCurrent()
        assertEquals(AppliedRoute.MEDIA, (control.state.value as RouteState.Ready).route)
        assertEquals(2, sco.startCount)
        assertEquals(2, sco.stopCount)
        runCurrent()
    }

    @Test
    fun speakerMediaLeavesAndRestoresCallMode() = runTest {
        val platform = FakePlatform()
        val prefs = MutableStateFlow(RoutePreferences(bluetoothSco = false, earpiece = false))
        val control = newControl(platform = platform, prefs = prefs, scope = this)
        control.start()
        control.sessionStarted()
        runCurrent()
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, platform.mode)

        prefs.value = prefs.value.copy(speakerMedia = true)
        runCurrent()
        assertEquals(RouteState.Ready(AppliedRoute.MEDIA, StreamProfile.MEDIA), control.state.value)
        assertTrue(control.mediaRouteActive.value)
        assertEquals(AudioManager.MODE_NORMAL, platform.mode)

        prefs.value = prefs.value.copy(speakerMedia = false)
        runCurrent()
        assertEquals(RouteState.Ready(AppliedRoute.VOICE_HANDSET, StreamProfile.VOICE), control.state.value)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, platform.mode)
    }

    @Test
    fun deviceChangeOnTheSameRouteIsAnnounced() = runTest {
        val platform = FakePlatform()
        val prefs = MutableStateFlow(
            RoutePreferences(bluetoothSco = false, earpiece = false, speakerMedia = true),
        )
        val control = newControl(platform = platform, prefs = prefs, scope = this)
        val events = mutableListOf<RouteEvent>()
        val collector = launch { control.events.collect { events.add(it) } }
        control.start()
        runCurrent()
        control.sessionStarted()
        runCurrent()
        events.clear()

        platform.capturedCallback!!.onAudioDevicesRemoved(emptyArray())
        advanceTimeBy(RouteControl.ROUTE_RECOMPUTE_DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(listOf<RouteEvent>(RouteEvent.DevicesChanged), events)
        collector.cancel()
    }

    @Test
    fun speakerMediaAppliesBeforeTheFirstSession() = runTest {
        val platform = FakePlatform()
        val prefs = MutableStateFlow(
            RoutePreferences(bluetoothSco = false, earpiece = false, speakerMedia = true),
        )
        val control = newControl(platform = platform, prefs = prefs, scope = this)
        control.start()
        runCurrent()
        assertTrue(control.mediaRouteActive.value)
        assertEquals(RouteState.Idle, control.state.value)
        assertEquals(AudioManager.MODE_NORMAL, platform.mode)

        // Observers see a change while the state stays Idle.
        val seen = mutableListOf<Boolean>()
        val collector = launch { control.mediaRouteActive.collect { seen.add(it) } }
        runCurrent()
        prefs.value = prefs.value.copy(speakerMedia = false)
        runCurrent()
        assertEquals(listOf(true, false), seen)
        assertEquals(RouteState.Idle, control.state.value)
        collector.cancel()
    }

    @Test
    fun volumeKeysFollowTheNextCallBetweenCalls() = runTest {
        val platform = FakePlatform()
        val prefs = MutableStateFlow(RoutePreferences(bluetoothSco = false, earpiece = false))
        val control = newControl(platform = platform, prefs = prefs, scope = this)
        control.start()
        runCurrent()
        platform.devices = arrayOf(device(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        platform.capturedCallback!!.onAudioDevicesAdded(platform.devices)
        assertTrue(control.mediaRouteActive.value)
        prefs.value = prefs.value.copy(bluetoothSco = true)
        runCurrent()
        assertFalse(control.mediaRouteActive.value)
        prefs.value = prefs.value.copy(bluetoothSco = false)
        runCurrent()
        assertTrue(control.mediaRouteActive.value)
        platform.devices = emptyArray()
        platform.capturedCallback!!.onAudioDevicesRemoved(emptyArray())
        assertFalse(control.mediaRouteActive.value)
    }

    @Test
    fun scoWinsOverSpeakerMedia() = runTest {
        val sco = FakeSco()
        val prefs = MutableStateFlow(
            RoutePreferences(bluetoothSco = true, earpiece = false, speakerMedia = true),
        )
        val control = newControl(sco = sco, prefs = prefs, scope = this)
        control.start()
        runCurrent()
        control.sessionStarted()
        runCurrent()
        assertEquals(AppliedRoute.MEDIA, (control.state.value as RouteState.Ready).route)

        sco.activeValue = true
        control.scoListener.onScoConnected()
        runCurrent()
        assertEquals(AppliedRoute.VOICE_SCO, (control.state.value as RouteState.Ready).route)
    }

    /** A session on SCO, and the ways the link can go. */
    private inner class ScoSession(private val test: kotlinx.coroutines.test.TestScope) {
        val platform = FakePlatform().also { it.devices = arrayOf(device(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)) }
        val sco = FakeSco()
        val prefs = MutableStateFlow(RoutePreferences(bluetoothSco = true, earpiece = false))
        val control = newControl(platform = platform, sco = sco, prefs = prefs, scope = test)

        init {
            control.start()
            test.runCurrent()
            control.sessionStarted()
            connect()
        }

        fun connect() {
            sco.idleValue = false
            sco.activeValue = true
            control.scoListener.onScoConnected()
            test.runCurrent()
        }

        fun lose(failed: Boolean = false) {
            sco.idleValue = true
            sco.activeValue = false
            if (failed) control.scoListener.onScoFailed("timeout") else control.scoListener.onScoDisconnected()
            test.runCurrent()
        }

        fun mode(mode: Int) {
            platform.otherMode = mode.takeIf { it != AudioManager.MODE_NORMAL }
            platform.modeListener!!(mode)
        }
    }

    /** SCO comes back after another call or ring took it, not after the headset closed it. */
    @Test
    fun scoReturnsOnlyAfterAnotherCall() = runTest {
        for (other in listOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_RINGTONE, null)) {
            val s = ScoSession(this)
            other?.let { s.mode(it) }
            s.lose()
            assertEquals(1, s.sco.startCount)
            s.mode(AudioManager.MODE_NORMAL)
            assertEquals(if (other != null) 2 else 1, s.sco.startCount)
        }
    }

    /** The other call's own link may close late and take the restored one down. */
    @Test
    fun scoReturnsAgainOnlyRightAfterAnotherCall() = runTest {
        val s = ScoSession(this)
        s.mode(AudioManager.MODE_IN_CALL)
        s.lose()
        s.mode(AudioManager.MODE_NORMAL)
        s.connect()
        s.lose()
        assertEquals(3, s.sco.startCount)
        s.connect()
        advanceTimeBy(RouteControl.SCO_INTERRUPTION_TAIL_MS + 1)
        s.lose()
        assertEquals(3, s.sco.startCount)
    }

    /** A phone call that ended before the session, or while SCO was off, is forgotten. */
    @Test
    fun earlierCallDoesNotBringScoBack() = runTest {
        for (betweenSessions in listOf(true, false)) {
            val s = ScoSession(this)
            if (betweenSessions) s.control.sessionEnded() else s.prefs.value = s.prefs.value.copy(bluetoothSco = false)
            runCurrent()
            s.mode(AudioManager.MODE_IN_CALL)
            s.mode(AudioManager.MODE_NORMAL)
            advanceTimeBy(RouteControl.SCO_INTERRUPTION_TAIL_MS + 1)
            if (betweenSessions) s.control.sessionStarted() else s.prefs.value = s.prefs.value.copy(bluetoothSco = true)
            runCurrent()
            assertEquals(2, s.sco.startCount)
            s.connect()
            s.lose()
            assertEquals(2, s.sco.startCount)
        }
    }

    @Test
    fun failedScoRestoreIsNotRepeated() = runTest {
        val s = ScoSession(this)
        s.mode(AudioManager.MODE_IN_CALL)
        s.lose()
        s.mode(AudioManager.MODE_NORMAL)
        s.lose(failed = true)
        assertEquals(2, s.sco.startCount)
    }

    @Test
    fun duplicateScoConnectedEventPublishesNothing() = runTest {
        val platform = FakePlatform()
        platform.devices = arrayOf(device(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        val sco = FakeSco()
        val prefs = MutableStateFlow(
            RoutePreferences(bluetoothSco = true, earpiece = false),
        )
        val control = newControl(platform = platform, sco = sco, prefs = prefs, scope = this)
        control.start()
        runCurrent()
        val events = mutableListOf<RouteEvent>()
        val collector = launch { control.events.collect { events.add(it) } }
        runCurrent()
        control.sessionStarted()
        runCurrent()
        sco.idleValue = false
        sco.activeValue = true
        control.scoListener.onScoConnected()
        runCurrent()
        val published = control.state.value
        assertEquals(AppliedRoute.VOICE_SCO, (published as RouteState.Ready).route)
        val routeChanged = events.count { it is RouteEvent.RouteChanged }
        assertTrue(routeChanged > 0)
        // A repeated connect event is a trigger, not a transition: the
        // decision re-reads an unchanged link, so nothing is republished.
        control.scoListener.onScoConnected()
        runCurrent()
        assertEquals(published, control.state.value)
        assertEquals(routeChanged, events.count { it is RouteEvent.RouteChanged })
        collector.cancel()
        runCurrent()
    }

    @Test
    fun preferenceChangeWithIdleLinkDoesNotStopAgain() = runTest {
        val sco = FakeSco()
        val prefs = MutableStateFlow(
            RoutePreferences(bluetoothSco = true, earpiece = false),
        )
        val control = newControl(sco = sco, prefs = prefs, scope = this)
        control.start()
        runCurrent()
        control.sessionStarted()
        runCurrent()
        assertEquals(1, sco.startCount)
        // The link stops on its own (a silent self-stop), then the user
        // turns SCO off: the off request reaches an idle link, which must
        // not take a platform round-trip.
        sco.idleValue = true
        val stopsBefore = sco.stopCount
        prefs.value = prefs.value.copy(bluetoothSco = false)
        runCurrent()
        assertEquals(stopsBefore, sco.stopCount)
        runCurrent()
    }
}
