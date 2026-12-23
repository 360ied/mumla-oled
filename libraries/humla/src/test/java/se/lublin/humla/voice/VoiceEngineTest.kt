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

import com.google.protobuf.ByteString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentSet
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import se.lublin.humla.client.CryptCounts
import se.lublin.humla.interop.NoUdpVoice
import se.lublin.humla.model.TalkState
import se.lublin.humla.net.CryptKeys
import se.lublin.humla.net.UdpFormat
import se.lublin.humla.net.ProtobufMessages
import se.lublin.humla.net.VoiceEvent
import se.lublin.humla.net.VoiceLink

/**
 * VoiceEngine with a fake native engine: start and stop, the UDP switch,
 * policy and settings pushes, the talk table, and native failure.
 */
class VoiceEngineTest {
    internal class FakeEngineNative : EngineNative {
        var formatUdp = -1
        var muted: IntArray? = null
        var known: IntArray? = null
        var gains: FloatArray? = null
        var gateTransmit = false
        var gatePtt = false
        var gateTarget = -1
        var gateBitrate = -1
        var gateFpp = -1
        var settingsMode = -1
        var settingsHalfDuplex = false
        var voiceRouteUdp = false
        var rnnoiseModel: ByteArray? = null
        val sentPings = mutableListOf<Long>()
        var capturedFrames = 0
        var keys: Triple<ByteArray, ByteArray, ByteArray>? = null
        var decryptIv: ByteArray? = null
        var encryptIvOut: ByteArray? = ByteArray(16) { it.toByte() }
        val started = mutableListOf<Pair<String, Int>>()
        var startOk = true
        var stopCalls = 0
        var resetCalls = 0
        val tunnelled = mutableListOf<ByteArray>()
        val removed = mutableListOf<Int>()
        var cryptStats = intArrayOf(1, 2, 3, 4)
        var destroyed = false
        // Step 5b stream calls, shared with the route-following tests.
        val streamOpens = mutableListOf<Pair<Int, Int>>()
        var openStreamsOk = true
        var startStreamsOk = true
        var sessionId = -1L
        var nextGeneration = 1L
        var streamStarts = 0
        var streamStops = 0
        var streamCloses = 0

        override fun setFormat(udpFormat: Int) {
            formatUdp = udpFormat
        }

        override fun setPolicy(muted: IntArray?, known: IntArray?, gains: FloatArray?, transmitAllowed: Boolean, pttPressed: Boolean, voiceTarget: Int, bitrate: Int, framesPerPacket: Int) {
            this.muted = muted
            this.known = known
            this.gains = gains
            gateTransmit = transmitAllowed
            gatePtt = pttPressed
            gateTarget = voiceTarget
            gateBitrate = bitrate
            gateFpp = framesPerPacket
        }

        override fun setSettings(inputMode: Int, vadMax: Float, vadMin: Float, amplitudeBoost: Float, adaptiveLeveler: Boolean, halfDuplex: Boolean) {
            settingsMode = inputMode
            settingsHalfDuplex = halfDuplex
        }

        override fun setVoiceRoute(udp: Boolean) {
            voiceRouteUdp = udp
        }

        override fun setRnnoiseModel(model: ByteArray?): Boolean {
            rnnoiseModel = model
            return true
        }

        override fun sendPing(timestampMicros: Long): Boolean {
            sentPings.add(timestampMicros)
            return true
        }

        override fun captureFrame(pcm: ShortArray?, offset: Int, length: Int) {
            capturedFrames++
        }

        override fun setKeys(key: ByteArray?, eiv: ByteArray?, div: ByteArray?): Boolean {
            keys = Triple(key!!, eiv!!, div!!)
            return true
        }

        override fun setDecryptIv(div: ByteArray?): Boolean {
            decryptIv = div
            return true
        }

        override fun getEncryptIv(): ByteArray? = encryptIvOut

        override fun start(host: String, port: Int): Boolean {
            started.add(host to port)
            return startOk
        }

        override fun stop() {
            stopCalls++
        }

        override fun reset() {
            resetCalls++
        }

        override fun queueTunnelled(packet: ByteArray?): Boolean {
            tunnelled.add(packet!!.copyOf())
            return true
        }

        override fun removeUser(session: Int) {
            removed.add(session)
        }

        override fun render(out: ShortArray?, offset: Int, length: Int): Int = 0
        override fun openStreams(inputPreset: Int, usage: Int): LongArray? {
            streamOpens.add(inputPreset to usage)
            // Native consumes a generation on every attempt, including a
            // failed open, so a dead pair's generation is never reused.
            val generation = nextGeneration++
            return if (openStreamsOk) longArrayOf(sessionId, generation) else null
        }

        override fun startStreams(): Boolean {
            streamStarts++
            return startStreamsOk
        }

        override fun stopStreams() {
            streamStops++
        }

        override fun closeStreams() {
            streamCloses++
        }
        override fun getStats(): IntArray = cryptStats
        override fun destroy() {
            destroyed = true
        }
    }

    private fun newEngine(fake: FakeEngineNative = FakeEngineNative(), sunk: MutableList<ByteArray> = mutableListOf()): VoiceEngine {
        return VoiceEngine(
            tunnelSink = { sunk.add(it) },
            talkPublisher = TalkActivityPublisher(),
            // Unconfined: command launches complete synchronously, so the
            // assertions below observe submission order without waiting.
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            engineFactory = { fake },
        )
    }

    private fun keys(): CryptKeys = CryptKeys(
        ByteString.copyFrom(ByteArray(16) { 1 }),
        ByteString.copyFrom(ByteArray(16) { 2 }),
        ByteString.copyFrom(ByteArray(16) { 3 }),
    )

    private fun protobufFormat() = UdpFormat.PROTOBUF

    private fun policy(bitrate: Int = 40000, fpp: Int = 2, transmit: Boolean = true) = VoicePolicy(
        transmitAllowed = transmit,
        pttPressed = false,
        voiceTarget = 0,
        bitrate = bitrate,
        framesPerPacket = fpp,
        locallyMuted = setOf(7).toPersistentSet(),
        knownSessions = setOf(7, 8).toPersistentSet(),
        userGains = persistentMapOf(8 to 2f),
    )

    @Test
    fun `start resets, installs keys, and stays on the tunnel`() {
        val fake = FakeEngineNative()
        val engine = newEngine(fake)
        engine.start("example.org", 64738, protobufFormat(), keys())
        assertEquals(1, fake.formatUdp)
        assertEquals(1, fake.resetCalls)
        assertArrayEquals(ByteArray(16) { 1 }, fake.keys!!.first)
        assertFalse(fake.voiceRouteUdp)
        assertTrue(fake.started.isEmpty())
        engine.setUdp(true)
        assertTrue(fake.voiceRouteUdp)
        assertEquals(listOf("example.org" to 64738), fake.started)
    }

    @Test
    fun `stop closes the socket and a late switch to UDP opens nothing`() {
        val fake = FakeEngineNative()
        val engine = newEngine(fake)
        engine.start("example.org", 64738, protobufFormat(), keys())
        engine.setUdp(true)
        engine.stop()
        assertEquals(1, fake.stopCalls)
        engine.setUdp(true)
        assertEquals(1, fake.started.size)
    }

    @Test
    fun `a second start stops the first session`() {
        val fake = FakeEngineNative()
        val engine = newEngine(fake)
        engine.start("example.org", 64738, protobufFormat(), keys())
        engine.start("other.example", 64739, protobufFormat(), keys())
        assertEquals(1, fake.stopCalls)
        assertEquals(2, fake.resetCalls)
    }

    @Test
    fun `queueTunnelled and removeUser delegate native`() {
        val fake = FakeEngineNative()
        val engine = newEngine(fake)
        engine.start("example.org", 64738, protobufFormat(), keys())
        engine.queueTunnelled(byteArrayOf(9, 9, 9))
        engine.removeUser(42)
        assertEquals(1, fake.tunnelled.size)
        assertEquals(listOf(42), fake.removed)
    }

    @Test
    fun `pings go out only on UDP`() {
        val fake = FakeEngineNative()
        val engine = newEngine(fake)
        engine.start("example.org", 64738, protobufFormat(), keys())
        engine.sendPing(1L)
        engine.setUdp(true)
        engine.sendPing(12345L)
        assertEquals(listOf(12345L), fake.sentPings)
    }

    @Test
    fun `failed socket open reports UDP unavailable`() {
        val fake = FakeEngineNative().also { it.startOk = false }
        val engine = newEngine(fake)
        var unavailable = 0
        engine.listener = object : VoiceLink.Listener {
            override fun onUdpPing(timestampMicros: Long, serverVersionV2: Long?, maxBandwidth: Int?) = Unit
            override fun onCryptResyncNeeded() = Unit
            override fun onUdpUnavailable() {
                unavailable++
            }
        }
        engine.start("example.org", 64738, protobufFormat(), keys())
        engine.setUdp(true)
        assertEquals(1, unavailable)
    }

    @Test
    fun `policy pushes the filter and gate, and sets the bandwidth`() {
        val fake = FakeEngineNative()
        val engine = newEngine(fake)
        engine.start("example.org", 64738, protobufFormat(), keys())
        engine.setPolicy(policy(bitrate = 16000, fpp = 4, transmit = false))
        assertArrayEquals(intArrayOf(7), fake.muted)
        assertArrayEquals(intArrayOf(7, 8), fake.known!!.sortedArray())
        assertEquals(mapOf(7 to 1f, 8 to 2f), fake.known!!.zip(fake.gains!!.asIterable()).toMap())
        assertFalse(fake.gateTransmit)
        assertEquals(16000, fake.gateBitrate)
        assertEquals(4, fake.gateFpp)
        // The effective (server-capped) values, not the raw targets.
        assertEquals(ProtobufMessages.calculateAudioBandwidth(16000, 4), engine.bandwidth())
    }

    @Test
    fun `policy set before start reaches native on start`() {
        val fake = FakeEngineNative()
        val engine = newEngine(fake)
        engine.setPolicy(policy())
        engine.start("example.org", 64738, protobufFormat(), keys())
        assertTrue(fake.gateTransmit)
    }

    @Test
    fun `setSettings pushes native capture settings`() {
        val fake = FakeEngineNative()
        val engine = newEngine(fake)
        engine.start("example.org", 64738, protobufFormat(), keys())
        engine.setSettings(
            VoiceSettings(
                inputMode = InputMode.PUSH_TO_TALK,
                vadMax = 0.8f,
                vadMin = 0.56f,
                amplitudeBoost = 1.5f,
                targetBitrate = 32000,
                targetFramesPerPacket = 4,
                halfDuplex = true,
                adaptiveLeveler = false,
            )
        )
        assertEquals(1, fake.settingsMode)
        assertTrue(fake.settingsHalfDuplex)
    }

    @Test
    fun `talk table maps ordinals and drops unknown`() {
        val publisher = TalkActivityPublisher()
        val engine = VoiceEngine(
            talkPublisher = publisher,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            engineFactory = { FakeEngineNative() },
        )
        engine.onTalk(intArrayOf(1, 2, 3, 4, 5), intArrayOf(0, 1, 3, 2, 99))
        val users = publisher.talkActivity.value.users
        assertEquals(TalkState.TALKING, users[1])
        assertEquals(TalkState.SHOUTING, users[2])
        assertEquals(TalkState.WHISPERING, users[3])
        // PASSIVE (2) and unknown ordinals never insert: absence is passive.
        assertFalse(users.containsKey(4))
        assertFalse(users.containsKey(5))
        engine.onTalk(intArrayOf(), intArrayOf())
        assertTrue(publisher.talkActivity.value.users.isEmpty())
        engine.onSelfTalking(true)
        assertTrue(publisher.talkActivity.value.selfTalking)
    }

    @Test
    fun `a failing tunnel sink drops the frame`() {
        val engine = VoiceEngine(
            tunnelSink = { throw IllegalStateException("queue full") },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            engineFactory = { FakeEngineNative() },
        )
        engine.onTunnelPacket(byteArrayOf(1, 2, 3))
    }

    @Test
    fun `localCrypt reads the native counts`() {
        val fake = FakeEngineNative()
        fake.cryptStats = intArrayOf(11, 12, 13, 14)
        val engine = newEngine(fake)
        engine.start("example.org", 64738, protobufFormat(), keys())
        assertEquals(CryptCounts(11, 12, 13, 14), engine.localCrypt())
    }

    @Test
    fun `native creation failure reports PipelineError and starts nothing`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val engine = VoiceEngine(scope = scope, engineFactory = { throw RuntimeException("no lib") })
        val events = mutableListOf<VoiceEvent>()
        scope.launch { engine.events.collect { events.add(it) } }
        engine.start("example.org", 64738, protobufFormat(), keys())
        engine.setUdp(true)
        assertEquals(listOf(VoiceEvent.PipelineError("voice engine unavailable")), events)
        assertEquals(CryptCounts.zero(), engine.localCrypt())
        scope.cancel()
    }

    @Test
    fun `blocked voice drops the switch to UDP`() {
        val fake = FakeEngineNative()
        val engine = newEngine(fake)
        val blocked = NoUdpVoice(engine, reportSocketFailure = false)
        blocked.start("example.org", 64738, protobufFormat(), keys())
        blocked.setUdp(true)
        assertTrue(fake.started.isEmpty())
        assertFalse(fake.voiceRouteUdp)
    }
}
