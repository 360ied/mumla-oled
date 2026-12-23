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

package se.lublin.humla.interop

import java.time.Clock
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.emptyFlow
import se.lublin.humla.client.Call
import se.lublin.humla.client.ClientState
import se.lublin.humla.client.ConnectTarget
import se.lublin.humla.client.InMemoryLocalFactsStore
import se.lublin.humla.client.RouteLifecycle
import se.lublin.humla.client.ServerEndpoint
import se.lublin.humla.client.TrustStoreRef
import se.lublin.humla.net.Connection
import se.lublin.humla.net.CryptKeys
import se.lublin.humla.net.UdpFormat
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toPersistentSet
import se.lublin.humla.voice.InputMode
import se.lublin.humla.voice.VoiceEngine
import se.lublin.humla.voice.VoicePolicy
import se.lublin.humla.voice.VoiceSettings
import se.lublin.humla.net.VoiceLink

private const val AWAIT_TIMEOUT_NANOS = 30_000_000_000L
private const val POLL_MILLIS = 100L

/**
 * Java-friendly factory for murmur interop clients driving [Call].
 * Hides PersistentList, Function1, CoroutineScope, and Flow construction from Java.
 */
object InteropClient {
    const val TRUST_PASSWORD = "interop"
    const val TRUST_FORMAT = "JKS"
    const val CLIENT_NAME = "MumlaOLED-interop"
    @JvmStatic
    fun target(
        host: String,
        port: Int,
        username: String?,
        password: String?,
        trustStorePath: String?,
    ): ConnectTarget = target(host, port, username, password, trustStorePath, forceTcp = true)

    @JvmStatic
    fun target(
        host: String,
        port: Int,
        username: String?,
        password: String?,
        trustStorePath: String?,
        forceTcp: Boolean,
    ): ConnectTarget = ConnectTarget(
        server = ServerEndpoint(
            serverId = -1L,
            name = null,
            host = host,
            port = port,
            username = username,
            password = password,
        ),
        certificate = null,
        trustStore = if (trustStorePath != null) {
            TrustStoreRef(path = trustStorePath, password = TRUST_PASSWORD, format = TRUST_FORMAT)
        } else {
            null
        },
        forceTcp = forceTcp,
        clientName = CLIENT_NAME,
        accessTokens = persistentListOf(),
    )

    /**
     * Voice setups the interop harness can hand to a client. One explicit
     * mode instead of stacked booleans: the three UDP shapes are mutually
     * exclusive and each maps to a distinct transport behaviour.
     */
    enum class Voice {
        /** UDP allowed: the transport starts on UDP and may tunnel on its own. */
        UDP,

        /** Forced TCP: tunnelled from ServerSync on, no UDP socket at all. */
        FORCED_TCP,

        /**
         * UDP presumed but never opened, so both cumulative good counters stay
         * zero: only the transport's 20 s zero-counter giveup can react.
         */
        UDP_SILENTLY_BLOCKED,

        /**
         * UDP cannot be opened at all: voice reports `UdpUnavailable` and the
         * transport tunnels at once, as it would after its 20 s rule
         * (voice.md, failure handling).
         */
        UDP_SOCKET_FAILS,
    }

    @JvmStatic
    fun create(): CallHandle = create(Voice.FORCED_TCP)

    @JvmStatic
    fun create(voice: Voice): CallHandle {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // One call thread for the call and voice control, as in production.
        val dispatcher = Dispatchers.IO.limitedParallelism(1)
        lateinit var call: Call
        // Tunnelled voice goes through the call, like production.
        val link = VoiceEngine(
            tunnelSink = { packet -> call.sendTunnelled(packet) },
            scope = CoroutineScope(SupervisorJob() + dispatcher),
        )
        val blocked = when (voice) {
            Voice.UDP_SILENTLY_BLOCKED -> NoUdpVoice(link, reportSocketFailure = false)
            Voice.UDP_SOCKET_FAILS -> NoUdpVoice(link, reportSocketFailure = true)
            Voice.UDP, Voice.FORCED_TCP -> null
        }
        val voiceLink: VoiceLink = blocked ?: link
        val route = object : RouteLifecycle {
            override fun sessionStarted() = Unit
            override fun sessionEnded() = Unit
        }
        call = Call(
            parentScope = scope,
            dispatcher = dispatcher,
            connector = Connection.connector,
            voice = voiceLink,
            route = route,
            // The network-available path is pinned by the virtual-time tests.
            networkAvailable = emptyFlow(),
            localFactsStore = InMemoryLocalFactsStore(),
            clock = Clock.systemUTC(),
        )
        return CallHandle(call, link, scope, dispatcher)
    }

    private fun remainingNanos(startNanos: Long): Long =
        (AWAIT_TIMEOUT_NANOS - (System.nanoTime() - startNanos)).coerceAtLeast(0L)

    /** Awaits a Connected session, failing with detail on Failed/timeout. */
    /**
     * Collects the client's semantic events for a text message with [body].
     * Call before sending, then await; cancel in a finally.
     */
    @JvmStatic
    fun watchText(client: Call, body: String): TextWaiter {
        val latch = java.util.concurrent.CountDownLatch(1)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                client.events.collect { record ->
                    val event = record.event
                    if (event is se.lublin.humla.state.SessionEvent.TextMessageReceived &&
                        event.message == body
                    ) {
                        latch.countDown()
                    }
                }
            } catch (ignored: kotlinx.coroutines.CancellationException) {
            }
        }
        return TextWaiter(scope, latch)
    }

    class TextWaiter internal constructor(
        private val scope: CoroutineScope,
        private val latch: java.util.concurrent.CountDownLatch,
    ) {
        fun await(seconds: Long): Boolean = latch.await(seconds, java.util.concurrent.TimeUnit.SECONDS)

        fun cancel() = scope.cancel()
    }

    @JvmStatic
    fun awaitConnected(client: Call, what: String): Call {
        val start = System.nanoTime()
        while (remainingNanos(start) > 0) {
            when (val s = client.state.value) {
                is ClientState.Connected -> return client
                is ClientState.Failed -> throw AssertionError(
                    "Failed while waiting for $what: ${s.error}",
                )
                else -> Thread.sleep(POLL_MILLIS)
            }
        }
        throw AssertionError("Timed out waiting for $what; state=${client.state.value}")
    }

    @JvmStatic
    fun awaitIdle(client: Call, what: String) {
        val start = System.nanoTime()
        while (remainingNanos(start) > 0) {
            if (client.state.value is ClientState.Idle) return
            Thread.sleep(POLL_MILLIS)
        }
        throw AssertionError("Timed out waiting for $what; state=${client.state.value}")
    }

    @JvmStatic
    fun awaitFailed(client: Call, what: String): ClientState.Failed {
        val start = System.nanoTime()
        while (remainingNanos(start) > 0) {
            when (val s = client.state.value) {
                is ClientState.Failed -> return s
                else -> Thread.sleep(POLL_MILLIS)
            }
        }
        throw AssertionError("Timed out waiting for $what; state=${client.state.value}")
    }

    @JvmStatic
    fun awaitUser(
        session: Call,
        name: String,
        what: String,
    ) {
        val start = System.nanoTime()
        while (remainingNanos(start) > 0) {
            val users = session.sessionState.value.server.users.values
            for (u in users) {
                if (u.name == name) return
            }
            Thread.sleep(POLL_MILLIS)
        }
        throw AssertionError("Timed out waiting for $what")
    }

    @JvmStatic
    fun awaitReconnecting(client: Call, what: String) {
        val start = System.nanoTime()
        while (remainingNanos(start) > 0) {
            if (client.state.value is ClientState.Reconnecting) return
            Thread.sleep(POLL_MILLIS)
        }
        throw AssertionError("Timed out waiting for $what; state=${client.state.value}")
    }

    @JvmStatic
    fun awaitChannel(
        session: Call,
        channelId: Int,
        what: String,
    ) {
        val start = System.nanoTime()
        while (remainingNanos(start) > 0) {
            if (session.sessionState.value.server.channels.containsKey(channelId)) return
            Thread.sleep(POLL_MILLIS)
        }
        throw AssertionError("Timed out waiting for $what")
    }

    @JvmStatic
    fun awaitUserInChannel(
        session: Call,
        name: String,
        channelId: Int,
        what: String,
    ) {
        val start = System.nanoTime()
        while (remainingNanos(start) > 0) {
            val users = session.sessionState.value.server.users.values
            for (u in users) {
                if (u.name == name && u.channelId == channelId) return
            }
            Thread.sleep(POLL_MILLIS)
        }
        throw AssertionError("Timed out waiting for $what")
    }

    @JvmStatic
    fun awaitSelfMute(
        session: Call,
        name: String,
        mute: Boolean,
        deaf: Boolean,
        what: String,
    ) {
        val start = System.nanoTime()
        while (remainingNanos(start) > 0) {
            val users = session.sessionState.value.server.users.values
            for (u in users) {
                if (u.name == name && u.selfMuted == mute && u.selfDeafened == deaf) return
            }
            Thread.sleep(POLL_MILLIS)
        }
        throw AssertionError("Timed out waiting for $what")
    }

    @JvmStatic
    fun awaitUsingUdp(
        session: Call,
        expected: Boolean,
        what: String,
    ) = awaitUsingUdp(session, expected, what, 30L)

    @JvmStatic
    fun awaitUsingUdp(
        session: Call,
        expected: Boolean,
        what: String,
        timeoutSeconds: Long,
    ) {
        val start = System.nanoTime()
        val budgetNanos = timeoutSeconds * 1_000_000_000L
        while (System.nanoTime() - start < budgetNanos) {
            if (session.stats.value?.usingUdp == expected) return
            Thread.sleep(POLL_MILLIS)
        }
        throw AssertionError(
            "Timed out waiting for $what; usingUdp=${session.stats.value?.usingUdp}",
        )
    }

    @JvmStatic
    fun awaitUdpLatency(
        session: Call,
        what: String,
    ) {
        val start = System.nanoTime()
        while (remainingNanos(start) > 0) {
            if (session.stats.value?.udpLatencyMicros != null) return
            Thread.sleep(POLL_MILLIS)
        }
        throw AssertionError("Timed out waiting for $what")
    }
}

/**
 * Test-only voice that never opens a UDP socket, standing in for a network
 * where UDP cannot be used while TCP works. Keys, the ping sink, and teardown
 * delegate to the wrapped link; only socket creation is suppressed.
 *
 * The two production triggers reach the same tunnel switch from different
 * inputs, so both are modelled: with [reportSocketFailure] the wrapped link
 * reports the failure the way `HumlaUDP` does when the socket cannot be opened
 * (voice.md: tunnel at once); without it the session simply never exchanges a
 * good packet, leaving only the transport's 20 s zero-counter giveup. That is
 * equivalent at the decision — the giveup is an OR over the two counters — but
 * not identical to wire-level blocking, where the client still sends.
 */
internal class NoUdpVoice(
    private val delegate: VoiceEngine,
    private val reportSocketFailure: Boolean,
) : VoiceLink by delegate {
    override fun start(host: String, port: Int, format: UdpFormat, keys: CryptKeys?) {
        delegate.start(host, port, format, keys)
        if (reportSocketFailure) delegate.onUdpUnavailable()
    }

    // UDP stays closed for the session: the transport's switch to UDP is
    // dropped, so the socket never opens.
    override fun setUdp(udp: Boolean) {
        if (!udp) delegate.setUdp(false)
    }
}

class CallHandle(
    val client: Call,
    val voice: VoiceEngine,
    private val scope: CoroutineScope,
    /** The call thread: voice control calls from tests go through it. */
    val dispatcher: kotlinx.coroutines.CoroutineDispatcher,
) {
    private var muted = persistentSetOf<Int>()
    private var known = persistentSetOf<Int>()
    private var policy = VoicePolicy(
        transmitAllowed = true,
        pttPressed = false,
        voiceTarget = 0,
        bitrate = 40000,
        framesPerPacket = 2,
        locallyMuted = muted,
        knownSessions = known,
        userGains = persistentMapOf(),
    )

    /**
     * Sets the native sender filter and opens the gate in continuous mode,
     * so captured frames transmit with no session policy behind them.
     */
    fun filter(muted: IntArray, known: IntArray) {
        policy = policy.copy(locallyMuted = muted.toList().toPersistentSet(), knownSessions = known.toList().toPersistentSet())
        apply(InputMode.CONTINUOUS)
    }

    /** Sets the transmit gate, keeping the filter. */
    fun gate(transmitAllowed: Boolean, pttPressed: Boolean) {
        policy = policy.copy(transmitAllowed = transmitAllowed, pttPressed = pttPressed)
        kotlinx.coroutines.runBlocking(dispatcher) { voice.setPolicy(policy) }
    }

    fun pushToTalk() = apply(InputMode.PUSH_TO_TALK)

    private fun apply(mode: InputMode) {
        val settings = VoiceSettings(
            inputMode = mode,
            vadMax = 1.0f,
            vadMin = 0.7f,
            amplitudeBoost = 1.0f,
            targetBitrate = 40000,
            targetFramesPerPacket = 2,
            halfDuplex = false,
            adaptiveLeveler = true,
        )
        kotlinx.coroutines.runBlocking(dispatcher) {
            voice.setPolicy(policy)
            voice.setSettings(settings)
        }
    }

    fun disconnectAndClose() {
        try {
            client.disconnect()
        } catch (e: Exception) {
            java.util.logging.Logger.getLogger("InteropClient")
                .fine("Teardown disconnect dropped: $e")
        }
        // Async disconnect runs on the client dispatcher; poll for Idle
        // instead of a fixed sleep so teardown cannot race server stop.
        try {
            InteropClient.awaitIdle(client, "teardown disconnect")
        } catch (e: AssertionError) {
            // Best effort in teardown; the scope cancel below still reclaims.
            java.util.logging.Logger.getLogger("InteropClient")
                .fine("Teardown idle wait dropped: $e")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            kotlinx.coroutines.runBlocking(dispatcher) { voice.close() }
        } catch (e: Exception) {
            java.util.logging.Logger.getLogger("InteropClient")
                .fine("Teardown voice close dropped: $e")
        }
        scope.cancel()
    }
}
