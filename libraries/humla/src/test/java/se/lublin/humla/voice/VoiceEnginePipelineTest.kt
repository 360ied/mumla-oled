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

import android.media.audiofx.AcousticEchoCanceler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import se.lublin.humla.net.UdpFormat
import se.lublin.humla.route.AppliedRoute
import se.lublin.humla.route.RouteEvent
import se.lublin.humla.route.RoutePreferences
import se.lublin.humla.route.RouteState
import se.lublin.humla.route.StreamProfile

private fun protobufFormat() = UdpFormat.PROTOBUF

/**
 * Route-following tests (issue 03 lesson): `VoiceEngine` starts a session
 * and drives `RouteState` through every transition with a fake native layer
 * that records AAudio opens, starts, stops, and closes. Fast JVM tests, no
 * hardware. Stream parameters follow route.md#stream-parameters.
 */
class VoiceEnginePipelineTest {
    private class Harness(
        val fake: VoiceEngineTest.FakeEngineNative = VoiceEngineTest.FakeEngineNative(),
    ) {
        val routeStates: MutableStateFlow<RouteState> = MutableStateFlow(RouteState.Idle)
        val prefs: MutableStateFlow<RoutePreferences> = MutableStateFlow(
            RoutePreferences(bluetoothSco = false, earpiece = false),
        )
        val routeEvents = MutableSharedFlow<RouteEvent>(extraBufferCapacity = 8)
        val engine = VoiceEngine(
            talkPublisher = TalkActivityPublisher(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            engineFactory = { fake },
            context = null,
            routeStates = routeStates,
            prefs = prefs,
            routeEvents = routeEvents,
        )

        fun start() {
            engine.start("example.org", 64738, protobufFormat(), null)
        }

        fun stop() {
            engine.stop()
        }

        fun ready(
            route: AppliedRoute = AppliedRoute.VOICE_HANDSET,
            profile: StreamProfile = StreamProfile.VOICE,
        ) {
            routeStates.value = RouteState.Ready(route, profile)
        }
    }

    @Test
    fun `no pipeline while idle even when started`() {
        val h = Harness()
        h.start()
        assertNull(h.engine.pipelineForTests())
        assertTrue(h.fake.streamOpens.isEmpty())
        assertEquals(0, h.fake.streamStarts)
    }

    @Test
    fun `builds once on Ready and tears down on Idle`() {
        val h = Harness()
        h.start()
        h.ready()
        val built = h.engine.pipelineForTests()
        assertNotNull(built)
        assertEquals(1, h.fake.streamOpens.size)
        // AAUDIO_INPUT_PRESET_VOICE_COMMUNICATION, AAUDIO_USAGE_VOICE_COMMUNICATION.
        assertEquals(7 to 2, h.fake.streamOpens[0])
        assertTrue(built!!.speakerphone)
        assertEquals(1, h.fake.streamStarts)
        assertEquals(1L, built.generation)
        assertTrue(built.attachedEffects.isEmpty())
        // Settling keeps streams (spec): no teardown.
        h.routeStates.value = RouteState.Settling(AppliedRoute.MEDIA)
        assertEquals(built, h.engine.pipelineForTests())
        // Idle stops, then closes the streams.
        h.routeStates.value = RouteState.Idle
        assertNull(h.engine.pipelineForTests())
        assertEquals(1, h.fake.streamStops)
        assertEquals(1, h.fake.streamCloses)
    }

    @Test
    fun `rebuilds on route change but not on same route`() {
        val h = Harness()
        h.start()
        h.ready()
        val first = h.engine.pipelineForTests()
        assertNotNull(first)
        // Same route/profile: no rebuild.
        h.engine.setSettings(
            VoiceSettings(
                inputMode = InputMode.VOICE_ACTIVITY,
                vadMax = 0.5f, vadMin = 0.35f, amplitudeBoost = 2.0f,
                targetBitrate = 32000, targetFramesPerPacket = 4,
                halfDuplex = false, adaptiveLeveler = false,
            )
        )
        assertEquals(first, h.engine.pipelineForTests())
        assertEquals(1, h.fake.streamOpens.size)
        // Different route: stop/close the old pair, then open/start a new one.
        h.ready(AppliedRoute.MEDIA, StreamProfile.MEDIA)
        val second = h.engine.pipelineForTests()
        assertNotNull(second)
        assertTrue(first !== second)
        assertEquals(1, second!!.inputPreset) // AAUDIO_INPUT_PRESET_GENERIC
        assertEquals(1, second.usage) // AAUDIO_USAGE_MEDIA
        assertFalse(second.speakerphone)
        assertEquals(2L, second.generation)
        assertEquals(2, h.fake.streamOpens.size)
        assertEquals(2, h.fake.streamStarts)
        assertEquals(1, h.fake.streamStops)
        assertEquals(1, h.fake.streamCloses)
    }

    @Test
    fun `earpiece preference moves the output but keeps the voice usage`() {
        val h = Harness()
        h.start()
        h.ready(AppliedRoute.VOICE_HANDSET)
        val speaker = h.engine.pipelineForTests()!!
        assertEquals(2, speaker.usage) // AAUDIO_USAGE_VOICE_COMMUNICATION
        assertTrue(speaker.speakerphone)
        // Speakerphone cannot change under open streams, so the pair rebuilds.
        h.prefs.value = RoutePreferences(bluetoothSco = false, earpiece = true)
        val earpiece = h.engine.pipelineForTests()!!
        assertEquals(2, earpiece.usage)
        assertFalse(earpiece.speakerphone)
        assertEquals(2, h.fake.streamOpens.size)
        assertEquals(7 to 2, h.fake.streamOpens[1])
        assertEquals(1, h.fake.streamCloses)
    }

    @Test
    fun `earpiece preference leaves SCO playback alone`() {
        val h = Harness()
        h.start()
        h.ready(AppliedRoute.VOICE_SCO)
        val sco = h.engine.pipelineForTests()!!
        assertEquals(2, sco.usage)
        assertFalse(sco.speakerphone)
        h.prefs.value = RoutePreferences(bluetoothSco = false, earpiece = true)
        assertEquals(sco, h.engine.pipelineForTests())
        assertEquals(1, h.fake.streamOpens.size)
    }

    @Test
    fun `second start tears down live pipeline before reset`() {
        val h = Harness()
        h.start()
        h.ready()
        val first = h.engine.pipelineForTests()
        assertNotNull(first)
        // Same session, new endpoint: the live streams are stopped and closed
        // first, then a full Start rebuilds them.
        h.engine.start("other.example", 64739, protobufFormat(), null)
        val second = h.engine.pipelineForTests()
        assertNotNull(second)
        assertTrue(first !== second)
        assertEquals(2, h.fake.streamOpens.size)
        assertEquals(1, h.fake.streamStops)
        assertEquals(1, h.fake.streamCloses)
    }

    @Test
    fun `stop tears down even with Ready route`() {
        val h = Harness()
        h.start()
        h.ready(AppliedRoute.MEDIA, StreamProfile.MEDIA)
        assertNotNull(h.engine.pipelineForTests())
        h.stop()
        assertNull(h.engine.pipelineForTests())
        assertEquals(1, h.fake.streamStops)
        assertEquals(1, h.fake.streamCloses)
    }

    @Test
    fun `device change lets live streams reopen again`() {
        val h = Harness()
        h.start()
        h.ready(AppliedRoute.MEDIA, StreamProfile.MEDIA)
        h.engine.onStreamDisconnect(1L, -899)
        h.routeEvents.tryEmit(RouteEvent.DevicesChanged)
        assertEquals(2, h.fake.streamOpens.size)
        // Within the failure window, but the outputs changed in between.
        h.engine.onStreamDisconnect(2L, -899)
        assertNotNull(h.engine.pipelineForTests())
        assertEquals(3, h.fake.streamOpens.size)
    }

    @Test
    fun `echo canceler is on in call mode and held off on media`() {
        mockStatic(AcousticEchoCanceler::class.java).use { statics ->
            val aec = mock(AcousticEchoCanceler::class.java)
            statics.`when`<Boolean> { AcousticEchoCanceler.isAvailable() }.thenReturn(true)
            statics.`when`<AcousticEchoCanceler> { AcousticEchoCanceler.create(anyInt()) }.thenReturn(aec)
            val h = Harness()
            h.fake.sessionId = 5L
            h.start()
            h.ready()
            verify(aec).setEnabled(true)
            assertEquals(listOf("AEC"), h.engine.pipelineForTests()!!.attachedEffects)
            h.ready(AppliedRoute.MEDIA, StreamProfile.MEDIA)
            verify(aec).setEnabled(false)
            assertTrue(h.engine.pipelineForTests()!!.attachedEffects.isEmpty())
            // Released with the call pair only: the media one is still held.
            verify(aec, times(1)).release()
        }
    }

    @Test
    fun `device change on the same route reopens given-up streams`() {
        val h = Harness()
        h.start()
        h.ready(AppliedRoute.MEDIA, StreamProfile.MEDIA)
        // Live streams are left alone.
        h.routeEvents.tryEmit(RouteEvent.DevicesChanged)
        assertEquals(1, h.fake.streamOpens.size)
        // Two quick disconnects give up on the pair.
        h.engine.onStreamDisconnect(1L, -899)
        h.engine.onStreamDisconnect(2L, -899)
        assertNull(h.engine.pipelineForTests())
        h.routeEvents.tryEmit(RouteEvent.DevicesChanged)
        assertNotNull(h.engine.pipelineForTests())
        assertEquals(3, h.fake.streamOpens.size)
    }

    @Test
    fun `failed open retries on next route event`() {
        val h = Harness()
        h.start()
        h.fake.openStreamsOk = false
        h.ready()
        assertNull(h.engine.pipelineForTests())
        assertEquals(0, h.fake.streamStarts)
        h.fake.openStreamsOk = true
        h.ready(AppliedRoute.MEDIA, StreamProfile.MEDIA)
        assertNotNull(h.engine.pipelineForTests())
        assertEquals(1, h.fake.streamStarts)
    }
}
