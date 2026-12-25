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
import com.google.protobuf.MessageLite
import java.util.Collections
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import se.lublin.humla.net.ConnectParams
import se.lublin.humla.net.Connector
import se.lublin.humla.net.CryptKeys
import se.lublin.humla.net.HandshakeFailure
import se.lublin.humla.net.HumlaTCPMessageType
import se.lublin.humla.net.UdpFormat
import se.lublin.humla.net.VoiceLink
import se.lublin.humla.net.Wire
import se.lublin.humla.protobuf.Mumble

/**
 * Fakes shared by the call's virtual-time tests and the app's container tests.
 */

/** Voice whose start and stop go to the shared [order] log. */
class FakeVoice(
    val order: MutableList<String> = Collections.synchronizedList(ArrayList()),
) : VoiceLink {
    override var listener: VoiceLink.Listener? = null
    private val startsCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val stopsCount = java.util.concurrent.atomic.AtomicInteger(0)
    val starts: Int get() = startsCount.get()
    val stops: Int get() = stopsCount.get()
    val tunnelled: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())
    /** Every [setUdp] in order. */
    val udp: MutableList<Boolean> = Collections.synchronizedList(ArrayList())
    val pings: MutableList<Long> = Collections.synchronizedList(ArrayList())
    val removedUsers: MutableList<Int> = Collections.synchronizedList(ArrayList())
    var lastKeys: CryptKeys? = null
    @Volatile var crypt: CryptCounts = CryptCounts.zero()
    val startFormats: MutableList<UdpFormat> = Collections.synchronizedList(ArrayList())
    val startHosts: MutableList<String> = Collections.synchronizedList(ArrayList())

    override fun start(host: String, port: Int, format: UdpFormat, keys: CryptKeys?) {
        startsCount.incrementAndGet()
        startFormats.add(format)
        startHosts.add(host)
        order.add("voice-start")
    }

    override fun stop() {
        stopsCount.incrementAndGet()
        order.add("voice-stop")
    }

    override fun setUdp(udp: Boolean) {
        this.udp.add(udp)
    }

    override fun sendPing(timestampMicros: Long) {
        pings.add(timestampMicros)
    }

    override fun setKeys(keys: CryptKeys) {
        lastKeys = keys
    }
    override fun setDecryptIv(iv: ByteString) = Unit
    override fun encryptIv(): ByteString = ByteString.copyFrom(ByteArray(16) { 7 })
    override fun queueTunnelled(packet: ByteArray) {
        tunnelled.add(packet)
    }

    override fun removeUser(session: Int) {
        removedUsers.add(session)
    }

    override fun localCrypt(): CryptCounts = crypt
    override fun bandwidth(): Int = 0
}

class FakeRoute(val order: MutableList<String>) : RouteLifecycle {
    var starts = 0
    var ends = 0

    override fun sessionStarted() {
        starts += 1
        order.add("route-start")
    }

    override fun sessionEnded() {
        ends += 1
        order.add("route-end")
    }
}

/**
 * A control channel the test drives: [deliver] plays a server message to
 * the call, [fail] drops the connection, [sent] records what the call wrote.
 * Deliveries before the call starts reading are held, like socket buffers.
 */
class FakeWire(
    override val host: String = "127.0.0.1",
    override val port: Int = 64738,
    override val address: String = "127.0.0.1",
) : Wire {
    private var sink: Wire.Sink? = null
    private val held = ArrayList<(Wire.Sink) -> Unit>()
    val sent = Collections.synchronizedList(ArrayList<Pair<HumlaTCPMessageType, MessageLite>>())
    val tunnelled = Collections.synchronizedList(ArrayList<ByteArray>())
    @Volatile var closed = false
    /** When set, send and sendTunnel throw like a full outbound queue. */
    @Volatile var failSends = false
    override fun start(sink: Wire.Sink) {
        val pending = synchronized(held) {
            this.sink = sink
            held.toList().also { held.clear() }
        }
        pending.forEach { it(sink) }
    }

    private fun play(action: (Wire.Sink) -> Unit) {
        val current = synchronized(held) { sink ?: null.also { held.add(action) } }
        if (current != null) action(current)
    }

    override fun send(type: HumlaTCPMessageType, message: MessageLite) {
        if (failSends) throw java.io.IOException("Outbound queue full")
        sent.add(type to message)
    }

    override fun sendTunnel(packet: ByteArray) {
        if (failSends) throw java.io.IOException("Outbound queue full")
        tunnelled.add(packet)
    }

    override fun close() {
        closed = true
    }

    fun deliver(type: HumlaTCPMessageType, message: MessageLite) = play { it.onMessage(type, message) }

    fun deliver(message: Pair<HumlaTCPMessageType, MessageLite>) = deliver(message.first, message.second)

    fun deliverTunnel(packet: ByteArray) = play { it.onTunnel(packet) }

    fun fail(error: ClientError) = play { it.onFailed(error) }

    /** Messages of [type] sent so far, in order. */
    @Suppress("UNCHECKED_CAST")
    fun <T : MessageLite> sentOf(type: HumlaTCPMessageType): List<T> =
        synchronized(sent) { sent.filter { it.first == type }.map { it.second as T } }
}

/** Hands out queued [FakeWire]s (fresh ones when empty), or throws [throwOnConnect]. */
class FakeConnector(
    val wires: ArrayDeque<FakeWire> = ArrayDeque(),
    var throwOnConnect: Throwable? = null,
    var gate: CompletableDeferred<Unit>? = null,
) : Connector {
    val connects: MutableList<ConnectParams> = Collections.synchronizedList(ArrayList())
    val opened: MutableList<FakeWire> = Collections.synchronizedList(ArrayList())

    override suspend fun connect(params: ConnectParams): Wire {
        connects.add(params)
        gate?.await()
        throwOnConnect?.let { throw it }
        val wire = synchronized(wires) { wires.removeFirstOrNull() } ?: FakeWire()
        opened.add(wire)
        return wire
    }

    /** The most recently opened wire. */
    val last: FakeWire get() = opened.last()
}

fun testTarget(forceTcp: Boolean = true, username: String = "alice"): ConnectTarget = ConnectTarget(
    server = ServerEndpoint(
        serverId = 1L,
        name = "test",
        host = "127.0.0.1",
        port = 64738,
        username = username,
        password = null,
    ),
    certificate = null,
    trustStore = null,
    forceTcp = forceTcp,
    clientName = "test",
    accessTokens = persistentListOf(),
)

fun serverSync(session: Int = 1): Mumble.ServerSync = Mumble.ServerSync.newBuilder()
    .setSession(session)
    .setMaxBandwidth(72000)
    .build()

fun channelState(id: Int, name: String, parent: Int? = null): Mumble.ChannelState {
    val b = Mumble.ChannelState.newBuilder().setChannelId(id).setName(name)
    if (parent != null) b.parent = parent
    return b.build()
}

fun userState(session: Int, name: String, channel: Int): Mumble.UserState =
    Mumble.UserState.newBuilder().setSession(session).setName(name).setChannelId(channel).build()

fun userRemove(session: Int, actor: Int? = null, reason: String? = null, ban: Boolean = false): Mumble.UserRemove {
    val b = Mumble.UserRemove.newBuilder().setSession(session).setBan(ban)
    if (actor != null) b.actor = actor
    if (reason != null) b.reason = reason
    return b.build()
}

fun reject(reason: String = "bad pw"): Mumble.Reject = Mumble.Reject.newBuilder()
    .setType(Mumble.Reject.RejectType.WrongServerPW)
    .setReason(reason)
    .build()

/**
 * The sync sequence a Murmur server sends after Authenticate (without
 * CryptSetup). Self is session 1 in channel 0.
 */
fun syncSequence(selfName: String = "alice"): List<Pair<HumlaTCPMessageType, MessageLite>> = listOf(
    HumlaTCPMessageType.Version to
        Mumble.Version.newBuilder().setVersionV2(0x0001000500000000L).setRelease("1.5").build(),
    HumlaTCPMessageType.CodecVersion to
        Mumble.CodecVersion.newBuilder().setAlpha(0).setBeta(0).setPreferAlpha(true).setOpus(true).build(),
    HumlaTCPMessageType.ChannelState to channelState(0, "Root"),
    HumlaTCPMessageType.ChannelState to channelState(1, "Lobby", parent = 0),
    HumlaTCPMessageType.PermissionQuery to
        Mumble.PermissionQuery.newBuilder().setChannelId(0).setPermissions(0x1).build(),
    HumlaTCPMessageType.UserState to userState(2, "bob", 1),
    HumlaTCPMessageType.UserState to userState(1, selfName, 0),
    HumlaTCPMessageType.ServerSync to serverSync(1),
    HumlaTCPMessageType.ServerConfig to
        Mumble.ServerConfig.newBuilder().setAllowHtml(true).setMessageLength(5000).build(),
)


/** Test-only single-server store. serverId is intentionally ignored: one
 * instance holds one server's facts. */
class InMemoryLocalFactsStore(
    initial: LocalFacts = LocalFacts.empty(),
) : LocalFactsStore {
    private val mutex = Mutex()
    private var current: LocalFacts = initial

    override suspend fun load(serverId: Long): LocalFacts = mutex.withLock { current }

    override suspend fun setLocalMute(serverId: Long, userId: Int, muted: Boolean) {
        mutex.withLock {
            current = if (muted) {
                current.copy(mutedUserIds = current.mutedUserIds.add(userId))
            } else {
                current.copy(mutedUserIds = current.mutedUserIds.remove(userId))
            }
        }
    }

    override suspend fun setLocalIgnore(serverId: Long, userId: Int, ignored: Boolean) {
        mutex.withLock {
            current = if (ignored) {
                current.copy(ignoredUserIds = current.ignoredUserIds.add(userId))
            } else {
                current.copy(ignoredUserIds = current.ignoredUserIds.remove(userId))
            }
        }
    }

    override suspend fun setLocalVolume(serverId: Long, userId: Int, db: Int) {
        mutex.withLock { current = current.copy(volumesDb = current.volumesDb.put(userId, db)) }
    }

    override suspend fun setSelfMuteDeaf(muted: Boolean, deafened: Boolean) {
        mutex.withLock {
            current = current.copy(selfMuted = muted, selfDeafened = deafened)
        }
    }
}

/** Empty chain trust error (host defaults to null). */
fun trustError(
    failure: HandshakeFailure = HandshakeFailure.UNTRUSTED_ISSUER,
    verifiedHost: String? = null,
): ClientError.Trust = ClientError.Trust(
    chain = persistentListOf(),
    failure = failure,
    verifiedHost = verifiedHost,
)

/** An ad-hoc target with no tokens, certificate or trust store. */
fun emptyConnectTarget(
    host: String = "127.0.0.1",
    port: Int = 64738,
    username: String? = "test",
): ConnectTarget = ConnectTarget(
    server = ServerEndpoint(
        serverId = -1L,
        name = null,
        host = host,
        port = port,
        username = username,
        password = null,
    ),
    certificate = null,
    trustStore = null,
    forceTcp = false,
    clientName = "MumlaOLED-test",
    accessTokens = persistentListOf(),
)
