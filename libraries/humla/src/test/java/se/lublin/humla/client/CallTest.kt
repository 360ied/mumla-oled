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
package se.lublin.humla.client

import com.google.protobuf.ByteString
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.lublin.humla.net.ConnectException
import se.lublin.humla.net.HandshakeFailure
import se.lublin.humla.net.HumlaTCPMessageType
import se.lublin.humla.net.UdpFormat
import se.lublin.humla.protobuf.Mumble
import se.lublin.humla.state.SessionEvent
import se.lublin.humla.state.SessionEventRecord
import se.lublin.humla.state.SyncPhase
import se.lublin.humla.state.VoiceTargetMode
import se.lublin.humla.state.WhisperTarget
import se.lublin.humla.state.voiceTargetMode
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** Feeds server messages, intents, and timers into the call; checks what comes out. */
@OptIn(ExperimentalCoroutinesApi::class)
class CallTest {
    private class Rig(
        val test: TestScope,
        facts: LocalFacts = LocalFacts.empty(),
        val store: LocalFactsStore = InMemoryLocalFactsStore(facts),
    ) {
        val order = ArrayList<String>()
        val voice = FakeVoice(order)
        val route = FakeRoute(order)
        val connector = FakeConnector()
        val network = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val events = ArrayList<SessionEventRecord>()
        private val dispatcher = StandardTestDispatcher(test.testScheduler)
        val call = Call(
            parentScope = test.backgroundScope,
            dispatcher = dispatcher,
            connector = connector,
            voice = voice,
            route = route,
            networkAvailable = network,
            localFactsStore = store,
            clock = Clock.fixed(Instant.ofEpochMilli(1_000), ZoneOffset.UTC),
            nanoTime = { test.testScheduler.currentTime * 1_000_000 },
            io = dispatcher,
        )

        init {
            test.backgroundScope.launch(dispatcher) { call.events.collect { events.add(it) } }
        }

        val wire: FakeWire get() = connector.last

        fun connect(target: ConnectTarget = testTarget(forceTcp = false)) {
            call.connect(target)
            test.runCurrent()
        }

        fun sync() {
            for (message in syncSequence()) wire.deliver(message)
            test.runCurrent()
        }

        fun deliver(type: HumlaTCPMessageType, message: com.google.protobuf.MessageLite) {
            wire.deliver(type, message)
            test.runCurrent()
        }
    }

    @Test fun connectSendsHandshakeAndPublishesOnlyAtSync() = runTest {
        val rig = Rig(this)
        rig.connect()
        assertTrue(rig.call.state.value is ClientState.Connecting)
        assertEquals(1, rig.wire.sentOf<Mumble.Version>(HumlaTCPMessageType.Version).size)
        assertEquals("alice", rig.wire.sentOf<Mumble.Authenticate>(HumlaTCPMessageType.Authenticate).single().username)

        // The pre-sync dump stays private.
        for (message in syncSequence().takeWhile { it.first != HumlaTCPMessageType.ServerSync }) rig.wire.deliver(message)
        runCurrent()
        assertTrue(rig.call.sessionState.value.server.users.isEmpty())
        assertNull(rig.call.stats.value)

        rig.deliver(HumlaTCPMessageType.ServerSync, serverSync(1))
        assertTrue(rig.call.state.value is ClientState.Connected)
        val s = rig.call.sessionState.value
        assertEquals(SyncPhase.SYNCED, s.server.phase)
        assertEquals(1, s.server.selfSession)
        assertEquals(setOf(1, 2), s.server.users.keys)
        assertEquals(listOf("route-start", "voice-start"), rig.order)
        // Version 1.5 fixes the protobuf UDP format.
        assertEquals(listOf(UdpFormat.PROTOBUF), rig.voice.startFormats)
        assertEquals(listOf(true), rig.voice.udp)
        assertEquals(1, rig.wire.sentOf<Mumble.Ping>(HumlaTCPMessageType.Ping).size)
        assertEquals("127.0.0.1", rig.call.stats.value?.host)
    }

    @Test fun voiceGoesToTheConnectedAddressNotTheName() = runTest {
        val rig = Rig(this)
        rig.connector.wires.add(FakeWire(host = "voice.example.org", address = "192.0.2.7"))
        rig.connect()
        rig.sync()
        assertEquals(listOf("192.0.2.7"), rig.voice.startHosts)
        assertEquals("voice.example.org", rig.call.stats.value?.host)
    }

    @Test fun forcedTcpAsksTheServerToTunnel() = runTest {
        val rig = Rig(this)
        rig.connect(testTarget(forceTcp = true))
        rig.sync()
        assertEquals(listOf(false), rig.voice.udp)
        assertEquals(1, rig.wire.sentOf<Mumble.UDPTunnel>(HumlaTCPMessageType.UDPTunnel).size)
        assertTrue(rig.voice.pings.isEmpty())
    }

    @Test fun keepalivePingsFastThenSlow() = runTest {
        val rig = Rig(this)
        rig.connect(testTarget(forceTcp = true))
        rig.sync()
        advanceTimeBy(30_001)
        assertEquals(7, rig.wire.sentOf<Mumble.Ping>(HumlaTCPMessageType.Ping).size)
        advanceTimeBy(20_000)
        assertEquals(9, rig.wire.sentOf<Mumble.Ping>(HumlaTCPMessageType.Ping).size)
    }

    @Test fun pingIntervalPolicy() {
        assertEquals(5, Call.nextPingDelaySeconds(10_000_000L, 10, 10, true, false))
        assertEquals(10, Call.nextPingDelaySeconds(35_000_000L, 4, 4, true, false))
        assertEquals(5, Call.nextPingDelaySeconds(35_000_000L, 3, 10, true, false))
        assertEquals(5, Call.nextPingDelaySeconds(35_000_000L, 10, 3, true, false))
        assertEquals(10, Call.nextPingDelaySeconds(35_000_000L, 0, 0, true, true))
    }

    @Test fun udpWithoutGoodPacketsFallsBackToTunnelAndRecovers() = runTest {
        val rig = Rig(this)
        rig.connect()
        rig.sync()
        val ping = Mumble.Ping.newBuilder().setTimestamp(0).setGood(0).build()
        rig.deliver(HumlaTCPMessageType.Ping, ping)
        assertEquals(true, rig.call.stats.value?.usingUdp)

        advanceTimeBy(20_001)
        rig.deliver(HumlaTCPMessageType.Ping, ping)
        assertEquals(false, rig.call.stats.value?.usingUdp)
        assertEquals(false, rig.voice.udp.last())
        assertEquals(1, rig.wire.sentOf<Mumble.UDPTunnel>(HumlaTCPMessageType.UDPTunnel).size)

        rig.voice.crypt = CryptCounts(4, 0, 0, 0)
        rig.deliver(HumlaTCPMessageType.Ping, ping.toBuilder().setGood(4).build())
        assertEquals(true, rig.call.stats.value?.usingUdp)
        assertEquals(true, rig.voice.udp.last())
    }

    @Test fun udpUnavailableTunnelsAndWarns() = runTest {
        val rig = Rig(this)
        rig.connect()
        rig.sync()
        rig.voice.listener!!.onUdpUnavailable()
        runCurrent()
        assertEquals(false, rig.call.stats.value?.usingUdp)
        assertTrue(rig.events.any { it.event is SessionEvent.ConnectionWarning })
    }

    @Test fun cryptSetupInstallsKeysOrRepliesWithTheClientNonce() = runTest {
        val rig = Rig(this)
        rig.connect()
        val block = ByteString.copyFrom(ByteArray(16) { 1 })
        rig.deliver(
            HumlaTCPMessageType.CryptSetup,
            Mumble.CryptSetup.newBuilder().setKey(block).setClientNonce(block).setServerNonce(block).build(),
        )
        assertEquals(block, rig.voice.lastKeys?.key)

        rig.deliver(HumlaTCPMessageType.CryptSetup, Mumble.CryptSetup.getDefaultInstance())
        val reply = rig.wire.sentOf<Mumble.CryptSetup>(HumlaTCPMessageType.CryptSetup).single()
        assertEquals(rig.voice.encryptIv(), reply.clientNonce)
    }

    @Test fun lostConnectionReconnectsWithBackoff() = runTest {
        val rig = Rig(this)
        rig.connect()
        rig.sync()
        val first = rig.wire
        first.fail(ClientError.Connection("gone", null))
        runCurrent()
        val reconnecting = rig.call.state.value as ClientState.Reconnecting
        assertEquals(0, reconnecting.attempt)
        assertEquals(2_000, reconnecting.retryAtMillis)
        assertEquals(setOf(1, 2), reconnecting.lastState?.users?.keys)
        assertTrue(first.closed)
        assertEquals(listOf("route-start", "voice-start", "voice-stop", "route-end"), rig.order)
        assertTrue(rig.call.sessionState.value.server.users.isEmpty())

        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(ClientState.Connecting(testTarget(forceTcp = false), 1), rig.call.state.value)
        assertEquals(2, rig.connector.connects.size)

        // Late messages from the dead wire change nothing.
        first.deliver(HumlaTCPMessageType.ServerSync, serverSync(1))
        runCurrent()
        assertTrue(rig.call.state.value is ClientState.Connecting)

        rig.sync()
        assertTrue(rig.call.state.value is ClientState.Connected)
    }

    @Test fun networkAvailableRetriesAtOnce() = runTest {
        val rig = Rig(this)
        rig.connector.throwOnConnect = IOException("no route")
        rig.connect()
        assertTrue(rig.call.state.value is ClientState.Reconnecting)
        rig.connector.throwOnConnect = null
        rig.network.tryEmit(Unit)
        runCurrent()
        assertEquals(1, (rig.call.state.value as ClientState.Connecting).attempt)
    }

    @Test fun rejectAndTrustFailuresDoNotRetry() = runTest {
        val rig = Rig(this)
        rig.connect()
        rig.deliver(HumlaTCPMessageType.Reject, reject())
        assertTrue((rig.call.state.value as ClientState.Failed).error is ClientError.Rejected)
        advanceTimeBy(60_000)
        assertEquals(1, rig.connector.connects.size)

        rig.connector.throwOnConnect = ConnectException(trustError(HandshakeFailure.PIN_CHANGED))
        rig.connect()
        val error = (rig.call.state.value as ClientState.Failed).error as ClientError.Trust
        assertEquals(HandshakeFailure.PIN_CHANGED, error.failure)
    }

    @Test fun beingKickedFails() = runTest {
        val rig = Rig(this)
        rig.connect()
        rig.sync()
        rig.deliver(HumlaTCPMessageType.UserRemove, userRemove(1, actor = 2, reason = "bye"))
        assertEquals(ClientError.Removed(2, "bye", false), (rig.call.state.value as ClientState.Failed).error)
    }

    @Test fun disconnectTearsDownAndCancelsTheRetry() = runTest {
        val rig = Rig(this)
        rig.connect()
        rig.sync()
        rig.call.disconnect()
        runCurrent()
        assertEquals(ClientState.Idle, rig.call.state.value)
        assertTrue(rig.wire.closed)
        assertNull(rig.call.stats.value)

        rig.connector.throwOnConnect = IOException("down")
        rig.connect()
        rig.call.cancelReconnect()
        runCurrent()
        advanceTimeBy(60_000)
        assertEquals(ClientState.Idle, rig.call.state.value)
        assertEquals(2, rig.connector.connects.size)
    }

    @Test fun persistedSelfMuteIsRestoredAtSync() = runTest {
        val rig = Rig(this, LocalFacts.empty().copy(selfMuted = true))
        rig.connect()
        rig.sync()
        val sent = rig.wire.sentOf<Mumble.UserState>(HumlaTCPMessageType.UserState).single()
        assertTrue(sent.selfMute)
        assertTrue(rig.events.any { it.event is SessionEvent.SelfMuteStateChanged })
    }

    @Test fun localMuteFollowsTheRegisteredUserAcrossRejoin() = runTest {
        val rig = Rig(this)
        rig.connect()
        rig.sync()
        rig.deliver(HumlaTCPMessageType.UserState, userState(3, "carol", 0).toBuilder().setUserId(42).build())
        rig.call.setLocalMute(3, true)
        runCurrent()
        assertEquals(persistentSetOf(42), rig.store.load(1).mutedUserIds)

        rig.deliver(HumlaTCPMessageType.UserRemove, userRemove(3))
        assertEquals(listOf(3), rig.voice.removedUsers)
        rig.deliver(HumlaTCPMessageType.UserState, userState(4, "carol", 0).toBuilder().setUserId(42).build())
        assertTrue(rig.call.sessionState.value.server.users.getValue(4).localMuted)
    }

    @Test fun localVolumeFollowsTheRegisteredUserAcrossRejoin() = runTest {
        val rig = Rig(this)
        rig.connect()
        rig.sync()
        rig.deliver(HumlaTCPMessageType.UserState, userState(3, "carol", 0).toBuilder().setUserId(42).build())
        rig.call.setLocalVolume(3, -6)
        runCurrent()
        assertEquals(mapOf(42 to -6), rig.store.load(1).volumesDb)

        rig.deliver(HumlaTCPMessageType.UserRemove, userRemove(3))
        rig.deliver(HumlaTCPMessageType.UserState, userState(4, "carol", 0).toBuilder().setUserId(42).build())
        assertEquals(-6, rig.call.sessionState.value.server.users.getValue(4).localVolumeDb)
    }

    @Test fun aSlowWriteCannotOverwriteANewerOne() = runTest {
        val memory = InMemoryLocalFactsStore()
        val slowFirst = object : LocalFactsStore by memory {
            override suspend fun setLocalVolume(serverId: Long, userId: Int, db: Int) {
                if (db == 12) delay(100)
                memory.setLocalVolume(serverId, userId, db)
            }
        }
        val rig = Rig(this, store = slowFirst)
        rig.connect()
        rig.sync()
        rig.deliver(HumlaTCPMessageType.UserState, userState(3, "carol", 0).toBuilder().setUserId(42).build())
        rig.call.setLocalVolume(3, 12)
        rig.call.setLocalVolume(3, 3)
        // She leaves before either write is done.
        rig.deliver(HumlaTCPMessageType.UserRemove, userRemove(3))
        advanceTimeBy(200)
        assertEquals(mapOf(42 to 3), memory.load(1).volumesDb)
    }

    @Test fun localVolumeOfAnUnregisteredUserStaysWithThem() = runTest {
        val rig = Rig(this)
        rig.connect()
        rig.sync()
        rig.deliver(HumlaTCPMessageType.UserState, userState(3, "carol", 0).toBuilder().setUserId(-1).build())
        rig.call.setLocalVolume(3, -30)
        runCurrent()
        rig.deliver(HumlaTCPMessageType.UserState, userState(4, "dave", 0).toBuilder().setUserId(-1).build())
        val users = rig.call.sessionState.value.server.users
        assertEquals(-30, users.getValue(3).localVolumeDb)
        assertEquals(0, users.getValue(4).localVolumeDb)
        assertTrue(rig.store.load(1).volumesDb.isEmpty())
    }

    @Test fun settingsAreKeptWhenAUserRegistersMidCall() = runTest {
        for (before in listOf(null, -1)) {
            // The ID already has a stored volume; the one in effect wins.
            val rig = Rig(this, LocalFacts.empty().copy(volumesDb = persistentMapOf(42 to 3)))
            rig.connect()
            rig.sync()
            val joined = userState(3, "carol", 0).toBuilder()
            if (before != null) joined.setUserId(before)
            rig.deliver(HumlaTCPMessageType.UserState, joined.build())
            rig.call.setLocalMute(3, true)
            rig.call.setLocalIgnore(3, true)
            rig.call.setLocalVolume(3, -6)
            runCurrent()

            rig.deliver(
                HumlaTCPMessageType.UserState,
                Mumble.UserState.newBuilder().setSession(3).setUserId(42).build(),
            )
            val stored = rig.store.load(1)
            assertEquals(persistentSetOf(42), stored.mutedUserIds)
            assertEquals(persistentSetOf(42), stored.ignoredUserIds)
            assertEquals(mapOf(42 to -6), stored.volumesDb)

            rig.deliver(HumlaTCPMessageType.UserRemove, userRemove(3))
            rig.deliver(HumlaTCPMessageType.UserState, userState(4, "carol", 0).toBuilder().setUserId(42).build())
            val carol = rig.call.sessionState.value.server.users.getValue(4)
            assertTrue(carol.localMuted)
            assertTrue(carol.localIgnored)
            assertEquals(-6, carol.localVolumeDb)
        }
    }

    @Test fun registeringKeepsStoredSettingsWhenNoneAreInEffect() = runTest {
        val rig = Rig(this, LocalFacts.empty().copy(volumesDb = persistentMapOf(42 to 3)))
        rig.connect()
        rig.sync()
        rig.deliver(HumlaTCPMessageType.UserState, userState(3, "carol", 0))
        rig.deliver(
            HumlaTCPMessageType.UserState,
            Mumble.UserState.newBuilder().setSession(3).setUserId(42).build(),
        )
        assertEquals(3, rig.call.sessionState.value.server.users.getValue(3).localVolumeDb)
        assertEquals(mapOf(42 to 3), rig.store.load(1).volumesDb)
    }

    @Test fun shoutReplacesTheWhisperTarget() = runTest {
        val rig = Rig(this)
        rig.connect()
        rig.sync()
        rig.call.shout(WhisperTarget(channelId = 1, includeLinked = false, includeSubchannels = false, group = null))
        runCurrent()
        rig.call.shout(WhisperTarget(channelId = 0, includeLinked = false, includeSubchannels = false, group = null))
        runCurrent()
        val local = rig.call.sessionState.value.local
        assertEquals(VoiceTargetMode.WHISPER, local.voiceTargetMode())
        assertEquals(1, local.whisperTargets.size)
        assertEquals(0, local.whisperTargets.getValue(local.voiceTargetId).channelId)
        assertEquals(2, rig.wire.sentOf<Mumble.VoiceTarget>(HumlaTCPMessageType.VoiceTarget).size)
    }

    @Test fun intentsBeforeSyncSendNothing() = runTest {
        val rig = Rig(this)
        rig.connect()
        rig.call.joinChannel(1)
        rig.call.sendText(listOf(0), emptyList(), emptyList(), "hi")
        runCurrent()
        assertTrue(rig.wire.sentOf<Mumble.UserState>(HumlaTCPMessageType.UserState).isEmpty())
        assertTrue(rig.wire.sentOf<Mumble.TextMessage>(HumlaTCPMessageType.TextMessage).isEmpty())

        rig.sync()
        rig.call.sendText(listOf(0), emptyList(), emptyList(), "hi")
        runCurrent()
        assertEquals("hi", rig.wire.sentOf<Mumble.TextMessage>(HumlaTCPMessageType.TextMessage).single().message)
        assertTrue(rig.events.any { it.event is SessionEvent.TextMessageSent })
        assertFalse(rig.events.any { it.event is SessionEvent.TextMessageReceived })
    }

    @Test fun tunnelledVoiceFlowsBothWays() = runTest {
        val rig = Rig(this)
        rig.connect()
        rig.sync()
        rig.wire.deliverTunnel(byteArrayOf(1, 2))
        rig.call.sendTunnelled(byteArrayOf(3))
        runCurrent()
        assertEquals(listOf<Byte>(1, 2), rig.voice.tunnelled.single().toList())
        assertEquals(listOf<Byte>(3), rig.wire.tunnelled.single().toList())
    }

    @Test fun aMessageThatThrowsDoesNotStopTheInbox() = runTest {
        val rig = Rig(this)
        rig.connect()
        // A Version frame carrying a Ping fails its cast inside the handler.
        rig.deliver(HumlaTCPMessageType.Version, Mumble.Ping.newBuilder().build())
        rig.sync()
        assertTrue(rig.call.state.value is ClientState.Connected)
        assertEquals(setOf(1, 2), rig.call.sessionState.value.server.users.keys)
    }

    @Test fun aFailedSendDropsTheLinkAndReconnects() = runTest {
        val rig = Rig(this)
        rig.connect(testTarget(forceTcp = true))
        val first = rig.wire
        for (message in syncSequence().takeWhile { it.first != HumlaTCPMessageType.ServerSync }) first.deliver(message)
        runCurrent()
        // The tunnel request sent at sync finds the queue full.
        first.failSends = true
        rig.deliver(HumlaTCPMessageType.ServerSync, serverSync(1))
        assertTrue(rig.call.state.value is ClientState.Reconnecting)
        assertTrue(first.closed)
        assertTrue(rig.call.sessionState.value.server.users.isEmpty())

        // The dead link publishes nothing more.
        first.deliver(HumlaTCPMessageType.ServerSync, serverSync(1))
        runCurrent()
        assertTrue(rig.call.sessionState.value.server.users.isEmpty())

        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(2, rig.connector.connects.size)
        rig.sync()
        assertTrue(rig.call.state.value is ClientState.Connected)
    }
}
