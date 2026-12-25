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

import com.google.protobuf.MessageLite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import se.lublin.humla.Constants
import se.lublin.humla.state.WhisperTarget
import se.lublin.humla.net.ConnectException
import se.lublin.humla.net.ConnectParams
import se.lublin.humla.net.Connection
import se.lublin.humla.net.Connector
import se.lublin.humla.net.CryptKeys
import se.lublin.humla.net.HumlaTCPMessageType
import se.lublin.humla.net.UdpFormat
import se.lublin.humla.net.VoiceLink
import se.lublin.humla.net.Wire
import se.lublin.humla.protobuf.Mumble
import se.lublin.humla.state.SessionEvent
import se.lublin.humla.state.SessionEventRecord
import se.lublin.humla.state.SessionState
import se.lublin.humla.state.SyncPhase
import se.lublin.humla.state.TransitionResult
import se.lublin.humla.state.applyChannelRemove
import se.lublin.humla.state.applyChannelState
import se.lublin.humla.state.applyCodecVersion
import se.lublin.humla.state.applyLocalIgnoreIntent
import se.lublin.humla.state.applyLocalMuteIntent
import se.lublin.humla.state.applyLocalVolumeIntent
import se.lublin.humla.state.applyPermissionDenied
import se.lublin.humla.state.applyPermissionQuery
import se.lublin.humla.state.applyPttIntent
import se.lublin.humla.state.applyRegisterWhisperIntent
import se.lublin.humla.state.applySelfMuteDeafIntent
import se.lublin.humla.state.applyServerConfig
import se.lublin.humla.state.applyServerSync
import se.lublin.humla.state.applyTextMessage
import se.lublin.humla.state.applyTogglePttIntent
import se.lublin.humla.state.applyUnregisterWhisperIntent
import se.lublin.humla.state.applyUserRemove
import se.lublin.humla.state.applyUserState
import se.lublin.humla.state.applyVersion
import se.lublin.humla.state.applyVoiceTargetIntent
import se.lublin.humla.state.emptySessionState
import se.lublin.humla.state.VoiceTargetMode
import se.lublin.humla.state.voiceTargetMode
import java.io.IOException
import java.time.Clock

/**
 * The call: connection, session state, keepalive, UDP health, and
 * reconnect, owned by one serial dispatcher. Server messages, intents,
 * voice callbacks, and timers all run on it, so every rule below is plain
 * sequential code over plain fields. The UI reads the published flows.
 */
class Call(
    parentScope: CoroutineScope,
    dispatcher: CoroutineDispatcher,
    private val connector: Connector,
    private val voice: VoiceLink,
    private val route: RouteLifecycle,
    networkAvailable: Flow<Unit>,
    private val localFactsStore: LocalFactsStore,
    private val clock: Clock = Clock.systemUTC(),
    private val nanoTime: () -> Long = System::nanoTime,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : SessionIntents {
    private val scope = CoroutineScope(
        parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]) + dispatcher,
    )

    private val _state = MutableStateFlow<ClientState>(ClientState.Idle)
    val state: StateFlow<ClientState> = _state.asStateFlow()

    private val _sessionState = MutableStateFlow(emptySessionState())
    val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

    /** Live connection statistics; null unless connected. */
    private val _stats = MutableStateFlow<SessionStats?>(null)
    val stats: StateFlow<SessionStats?> = _stats.asStateFlow()

    // A burst drops the oldest record rather than stall the call thread.
    private val _events = MutableSharedFlow<SessionEventRecord>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<SessionEventRecord> = _events.asSharedFlow()

    private var link: Link? = null
    private var attempt = 0
    private var retryJob: Job? = null
    private var lastWrite: Job? = null

    init {
        scope.launch {
            networkAvailable.collect { if (_state.value is ClientState.Reconnecting) retry() }
        }
        voice.listener = object : VoiceLink.Listener {
            override fun onUdpPing(timestampMicros: Long, serverVersionV2: Long?, maxBandwidth: Int?) {
                link?.onUdpPing(timestampMicros, serverVersionV2, maxBandwidth)
            }

            override fun onCryptResyncNeeded() {
                link?.send(HumlaTCPMessageType.CryptSetup, Mumble.CryptSetup.getDefaultInstance())
            }

            override fun onUdpUnavailable() {
                val l = link ?: return
                l.switchToTunnel("voice reported UDP unavailable")
                l.emit(listOf(SessionEvent.ConnectionWarning("UDP unavailable, switched to TCP")))
            }
        }
    }

    fun connect(target: ConnectTarget) {
        scope.launch { start(target) }
    }

    fun disconnect() {
        scope.launch {
            stop()
            attempt = 0
            _state.value = ClientState.Idle
        }
    }

    /** Disarms a pending retry; a live attempt runs on. */
    fun cancelReconnect() {
        scope.launch {
            if (_state.value is ClientState.Reconnecting) {
                stop()
                attempt = 0
                _state.value = ClientState.Idle
            }
        }
    }

    /** Voice packets that must travel over TCP. Any thread. */
    fun sendTunnelled(packet: ByteArray) {
        val copy = packet.copyOf()
        scope.launch { link?.sendTunnel(copy) }
    }

    private fun start(target: ConnectTarget) {
        // The attempt counter survives a manual retry: backoff keeps growing.
        stop()
        val next = Link(target)
        link = next
        _state.value = ClientState.Connecting(target, attempt)
        scope.launch { open(next) }
    }

    private suspend fun open(l: Link) {
        val target = l.target
        val facts = try {
            lastWrite?.join()
            withContext(io) { localFactsStore.load(target.server.serverId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warning("LocalFacts load failed for ${target.server.serverId}: $e")
            LocalFacts.empty()
        }
        val wire = try {
            withContext(io) {
                connector.connect(
                    ConnectParams(
                        host = target.server.host,
                        port = target.server.port,
                        certificate = target.certificate?.pkcs12?.toByteArray(),
                        certificatePassword = target.certificate?.password,
                        trustStorePath = target.trustStore?.path,
                        trustStorePassword = target.trustStore?.password,
                        trustStoreFormat = target.trustStore?.format,
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ConnectException) {
            fail(l, e.error)
            return
        } catch (e: IOException) {
            fail(l, ClientError.Connection("Connect failed: ${e.message}", e))
            return
        } catch (e: Exception) {
            // A bug, not a network problem: fail without retrying forever.
            if (link === l) {
                stop()
                _state.value = ClientState.Failed(target, ClientError.Connection("Connect failed: ${e.message}", e))
            }
            return
        }
        if (link !== l) {
            wire.close()
            return
        }
        l.begin(wire, facts)
    }

    private fun fail(l: Link, error: ClientError) {
        if (link !== l) return
        val lastState = if (l.wire != null) l.s.server else null
        stop()
        when (error) {
            is ClientError.Connection -> {
                val delayMs = ReconnectPolicy.delayForAttempts(attempt)
                _state.value = ClientState.Reconnecting(
                    l.target, attempt, clock.millis() + delayMs, error, lastState,
                )
                retryJob = scope.launch {
                    delay(delayMs.toLong())
                    retry()
                }
            }
            is ClientError.Rejected,
            is ClientError.Removed,
            is ClientError.Trust,
            -> _state.value = ClientState.Failed(l.target, error)
        }
    }

    private fun retry() {
        val reconnecting = _state.value as? ClientState.Reconnecting ?: return
        attempt += 1
        start(reconnecting.target)
    }

    private fun stop() {
        retryJob?.cancel()
        retryJob = null
        val l = link ?: return
        link = null
        l.pingJob?.cancel()
        // Also wakes a reader parked on a full inbox.
        l.inbox.cancel()
        val wire = l.wire ?: return
        runCatching { voice.stop() }
        runCatching { route.sessionEnded() }
        wire.close()
        _sessionState.value = emptySessionState()
        _stats.value = null
    }

    // Intents. Each runs on the call thread against the live session and is
    // a no-op without one.

    private fun withLink(block: Link.() -> Unit) {
        scope.launch { link?.takeIf { it.wire != null }?.block() }
    }

    /** Sends one message built from the synced state; no-op before sync. */
    private fun request(type: HumlaTCPMessageType, build: (SessionState) -> MessageLite?) = withLink {
        if (s.server.phase == SyncPhase.SYNCED) build(s)?.let { send(type, it) }
    }

    override fun setSelfMuteDeaf(mute: Boolean, deaf: Boolean) = withLink { selfMuteDeaf(mute, deaf) }

    fun setPtt(pressed: Boolean) = withLink { update(applyPttIntent(s, pressed).state) }

    fun togglePtt() = withLink { update(applyTogglePttIntent(s).state) }

    override fun setLocalMute(session: Int, muted: Boolean) = withLink {
        val userId = s.server.users[session]?.userId
        update(applyLocalMuteIntent(s, session, muted).state)
        storeMute(userId, muted)
    }

    override fun setLocalIgnore(session: Int, ignored: Boolean) = withLink {
        val userId = s.server.users[session]?.userId
        update(applyLocalIgnoreIntent(s, session, ignored).state)
        storeIgnore(userId, ignored)
    }

    override fun setLocalVolume(session: Int, db: Int) = withLink {
        val userId = s.server.users[session]?.userId
        update(applyLocalVolumeIntent(s, session, db).state)
        storeVolume(userId, db)
    }

    fun setVoiceTarget(id: Int) = withLink { update(applyVoiceTargetIntent(s, id).state) }

    fun unregisterWhisperTarget(id: Int) = withLink { update(applyUnregisterWhisperIntent(s, id).state) }

    override fun shout(target: WhisperTarget) = withLink {
        if (s.local.voiceTargetMode() == VoiceTargetMode.WHISPER) {
            update(applyUnregisterWhisperIntent(s, s.local.voiceTargetId).state)
        }
        val result = applyRegisterWhisperIntent(s, target)
        val outbound = result.voiceTargetOutbound ?: return@withLink
        update(result.state)
        send(HumlaTCPMessageType.VoiceTarget, outbound)
        update(applyVoiceTargetIntent(s, result.whisperId).state)
    }

    override fun setListening(channel: Int, on: Boolean) = request(HumlaTCPMessageType.UserState) { s ->
        val self = s.server.selfSession ?: return@request null
        val b = Mumble.UserState.newBuilder().setSession(self)
        if (on) b.addListeningChannelAdd(channel) else b.addListeningChannelRemove(channel)
        b.build()
    }

    override fun joinChannel(channel: Int) = request(HumlaTCPMessageType.UserState) { s ->
        val self = s.server.selfSession ?: return@request null
        Mumble.UserState.newBuilder().setSession(self).setChannelId(channel).build()
    }

    override fun moveUserToChannel(session: Int, channel: Int) = request(HumlaTCPMessageType.UserState) {
        Mumble.UserState.newBuilder().setSession(session).setChannelId(channel).build()
    }

    fun sendAccessTokens(tokens: List<String>) = withLink {
        send(HumlaTCPMessageType.Authenticate, Mumble.Authenticate.newBuilder().addAllTokens(tokens).build())
    }

    override fun requestPermissions(channel: Int) = request(HumlaTCPMessageType.PermissionQuery) {
        Mumble.PermissionQuery.newBuilder().setChannelId(channel).build()
    }

    fun requestComment(session: Int) = request(HumlaTCPMessageType.RequestBlob) {
        Mumble.RequestBlob.newBuilder().addSessionComment(session).build()
    }

    fun requestTexture(session: Int) = request(HumlaTCPMessageType.RequestBlob) {
        Mumble.RequestBlob.newBuilder().addSessionTexture(session).build()
    }

    fun requestDescription(channel: Int) = request(HumlaTCPMessageType.RequestBlob) {
        Mumble.RequestBlob.newBuilder().addChannelDescription(channel).build()
    }

    override fun registerUser(session: Int) = request(HumlaTCPMessageType.UserState) {
        Mumble.UserState.newBuilder().setSession(session).setUserId(0).build()
    }

    override fun kickBanUser(session: Int, reason: String?, ban: Boolean) = request(HumlaTCPMessageType.UserRemove) {
        val b = Mumble.UserRemove.newBuilder().setSession(session).setBan(ban)
        if (reason != null) b.reason = reason
        b.build()
    }

    override fun setComment(session: Int, comment: String?) = request(HumlaTCPMessageType.UserState) {
        val b = Mumble.UserState.newBuilder().setSession(session)
        if (comment != null) b.comment = comment
        b.build()
    }

    override fun setPrioritySpeaker(session: Int, priority: Boolean) = request(HumlaTCPMessageType.UserState) {
        Mumble.UserState.newBuilder().setSession(session).setPrioritySpeaker(priority).build()
    }

    /** Server mute/deafen of another user: deafen implies mute. */
    override fun setMuteDeafState(session: Int, mute: Boolean, deaf: Boolean) = request(HumlaTCPMessageType.UserState) {
        val m = mute || deaf
        val b = Mumble.UserState.newBuilder().setSession(session).setMute(m).setDeaf(deaf)
        if (!m) b.suppress = false
        b.build()
    }

    override fun linkChannels(a: Int, b: Int) = request(HumlaTCPMessageType.ChannelState) {
        Mumble.ChannelState.newBuilder().setChannelId(a).addLinksAdd(b).build()
    }

    override fun unlinkChannels(a: Int, b: Int) = request(HumlaTCPMessageType.ChannelState) {
        Mumble.ChannelState.newBuilder().setChannelId(a).addLinksRemove(b).build()
    }

    override fun unlinkAllChannels(channel: Int) = request(HumlaTCPMessageType.ChannelState) { s ->
        val info = s.server.channels[channel] ?: return@request null
        Mumble.ChannelState.newBuilder().setChannelId(channel).addAllLinksRemove(info.links).build()
    }

    /** A raw protocol message (the interop suite builds channels with it). */
    fun sendMessage(type: HumlaTCPMessageType, message: MessageLite) = withLink { send(type, message) }

    fun sendText(channels: List<Int>, trees: List<Int>, users: List<Int>, message: String) = withLink {
        if (s.server.phase != SyncPhase.SYNCED) return@withLink
        send(
            HumlaTCPMessageType.TextMessage,
            Mumble.TextMessage.newBuilder().setMessage(message)
                .addAllChannelId(channels).addAllTreeId(trees).addAllSession(users).build(),
        )
        emit(listOf(SessionEvent.TextMessageSent(channels, trees, users, message, clock.millis())))
    }

    /** One connection attempt and, once the wire is up, its session. */
    private inner class Link(val target: ConnectTarget) {
        var wire: Wire? = null
        var s: SessionState = emptySessionState()
        var synced = false
        var facts = LocalFacts.empty()
        val mutedIds = HashSet<Int>()
        val ignoredIds = HashSet<Int>()
        val volumesDb = HashMap<Int, Int>()
        var stats = SessionStats.initial(target.server.host, target.server.port, !target.forceTcp)
        var usingUdp = !target.forceTcp
        var udpFormat: UdpFormat? = null
        var cryptKeys: CryptKeys? = null
        var startNanos = 0L
        var pingJob: Job? = null

        // Server input in arrival order; when full, the reader thread waits.
        val inbox = Channel<() -> Unit>(INBOUND_CAPACITY)

        fun begin(w: Wire, loaded: LocalFacts) {
            wire = w
            facts = loaded
            mutedIds.addAll(loaded.mutedUserIds)
            ignoredIds.addAll(loaded.ignoredUserIds)
            volumesDb.putAll(loaded.volumesDb)
            s = s.copy(local = s.local.copy(selfMuteDesired = loaded.selfMuted, selfDeafDesired = loaded.selfDeafened))
            stats = stats.copy(host = w.host, port = w.port)
            startNanos = nanoTime()
            _sessionState.value = s
            val l = this
            scope.launch {
                for (task in inbox) {
                    if (link !== l) continue
                    // One bad message must not end the drain loop.
                    try {
                        task()
                    } catch (e: Exception) {
                        logger.warning("Dropping server input that failed: $e")
                    }
                }
            }
            w.start(object : Wire.Sink {
                override fun onMessage(type: HumlaTCPMessageType, message: MessageLite) {
                    inbox.trySendBlocking { handle(type, message) }
                }

                override fun onTunnel(packet: ByteArray) {
                    inbox.trySendBlocking { voice.queueTunnelled(packet) }
                }

                override fun onFailed(error: ClientError) {
                    scope.launch { fail(l, error) }
                }
            })
            send(HumlaTCPMessageType.Version, Constants.createVersionMessage(target.clientName).build())
            val auth = Mumble.Authenticate.newBuilder()
                .setUsername(target.server.username ?: "")
                .setOpus(true)
                .addAllTokens(target.accessTokens)
            target.server.password?.let { auth.password = it }
            send(HumlaTCPMessageType.Authenticate, auth.build())
        }

        fun send(type: HumlaTCPMessageType, message: MessageLite) {
            val w = wire ?: return
            if (link !== this) return
            try {
                w.send(type, message)
            } catch (e: Exception) {
                fail(this, ClientError.Connection("TCP write failed: ${e.message}", e))
            }
        }

        fun sendTunnel(packet: ByteArray) {
            val w = wire ?: return
            try {
                w.sendTunnel(packet)
            } catch (e: Exception) {
                fail(this, ClientError.Connection("TCP write failed: ${e.message}", e))
            }
        }

        fun elapsedMicros(): Long = (nanoTime() - startNanos) / 1000

        /**
         * New state; published once synced (the pre-sync dump stays private).
         * A torn-down link (a send failed mid-intent) publishes nothing.
         */
        fun update(next: SessionState) {
            if (link !== this) return
            s = next
            if (synced) _sessionState.value = next
        }

        fun emit(events: List<SessionEvent>) {
            if (link !== this) return
            for (event in events) _events.tryEmit(SessionEventRecord(event, s))
        }

        fun apply(result: TransitionResult, events: List<SessionEvent> = result.events) {
            update(result.state)
            emit(events)
        }

        fun updateStats(next: SessionStats) {
            if (link !== this) return
            stats = next
            if (synced) _stats.value = next
        }

        /** Writes land in call order, so the newest value is the one that stays. */
        fun persist(write: suspend () -> Unit) {
            val previous = lastWrite
            lastWrite = scope.launch(io) {
                previous?.join()
                runCatching { write() }
            }
        }

        // An unregistered user has no ID, or -1, which names nobody.
        fun storeMute(userId: Int?, muted: Boolean) {
            if (userId == null || userId < 0) return
            if (muted) mutedIds.add(userId) else mutedIds.remove(userId)
            persist { localFactsStore.setLocalMute(target.server.serverId, userId, muted) }
        }

        fun storeIgnore(userId: Int?, ignored: Boolean) {
            if (userId == null || userId < 0) return
            if (ignored) ignoredIds.add(userId) else ignoredIds.remove(userId)
            persist { localFactsStore.setLocalIgnore(target.server.serverId, userId, ignored) }
        }

        fun storeVolume(userId: Int?, db: Int) {
            if (userId == null || userId < 0) return
            volumesDb[userId] = db
            persist { localFactsStore.setLocalVolume(target.server.serverId, userId, db) }
        }

        /** A user who registers mid-call keeps the settings already in effect, over any stored ones. */
        fun storeSettingsOnRegistration(msg: Mumble.UserState) {
            val user = s.server.users[msg.session] ?: return
            if ((user.userId ?: -1) >= 0 || !msg.hasUserId()) return
            if (user.localMuted) storeMute(msg.userId, true)
            if (user.localIgnored) storeIgnore(msg.userId, true)
            if (user.localVolumeDb != 0) storeVolume(msg.userId, user.localVolumeDb)
        }

        fun handle(type: HumlaTCPMessageType, message: MessageLite) {
            when (type) {
                HumlaTCPMessageType.Version -> {
                    val msg = message as Mumble.Version
                    // The first Version fixes the UDP format for the session.
                    if (udpFormat == null) {
                        if (msg.hasVersionV2()) {
                            udpFormat = UdpFormat.fromServerVersion(msg.versionV2, Constants.toLegacyVersion(msg.versionV2))
                        } else if (msg.hasVersionV1()) {
                            udpFormat = UdpFormat.fromServerVersion(Constants.toVersionV2FromLegacy(msg.versionV1), msg.versionV1)
                        }
                    }
                    update(applyVersion(s, msg).state)
                }
                HumlaTCPMessageType.CodecVersion -> update(applyCodecVersion(s, message as Mumble.CodecVersion).state)
                HumlaTCPMessageType.ChannelState -> {
                    val msg = message as Mumble.ChannelState
                    if (msg.hasChannelId()) update(applyChannelState(s, msg).state)
                }
                HumlaTCPMessageType.ChannelRemove -> {
                    val msg = message as Mumble.ChannelRemove
                    if (msg.channelId != 0 && s.server.channels.containsKey(msg.channelId)) {
                        update(applyChannelRemove(s, msg).state)
                    }
                }
                HumlaTCPMessageType.UserState -> {
                    val msg = message as Mumble.UserState
                    if (msg.hasSession()) {
                        storeSettingsOnRegistration(msg)
                        apply(applyUserState(s, msg, mutedIds, ignoredIds, volumesDb))
                    }
                }
                HumlaTCPMessageType.UserRemove -> {
                    val msg = message as Mumble.UserRemove
                    if (msg.session == s.server.selfSession) {
                        fail(
                            this,
                            ClientError.Removed(
                                if (msg.hasActor()) msg.actor else null,
                                if (msg.hasReason()) msg.reason else null,
                                msg.ban,
                            ),
                        )
                        return
                    }
                    // After this user's queued tunnelled voice, on the same thread.
                    voice.removeUser(msg.session)
                    val users = s.server.users
                    val actor = if (msg.hasActor()) users[msg.actor]?.name else null
                    apply(applyUserRemove(s, msg, users[msg.session]?.name, actor))
                }
                HumlaTCPMessageType.ServerSync -> {
                    val result = applyServerSync(s, message as Mumble.ServerSync)
                    if (synced) {
                        apply(result)
                    } else {
                        synced = true
                        apply(result)
                        onSynced()
                    }
                }
                HumlaTCPMessageType.ServerConfig -> update(applyServerConfig(s, message as Mumble.ServerConfig).state)
                HumlaTCPMessageType.PermissionQuery -> update(applyPermissionQuery(s, message as Mumble.PermissionQuery).state)
                HumlaTCPMessageType.PermissionDenied -> {
                    val result = applyPermissionDenied(s, message as Mumble.PermissionDenied)
                    apply(result, result.events.filterIsInstance<SessionEvent.PermissionDenied>().take(1))
                }
                HumlaTCPMessageType.TextMessage -> {
                    // No informational events before sync.
                    val result = applyTextMessage(s, message as Mumble.TextMessage, clock.millis())
                    apply(
                        result,
                        if (synced) result.events.filterIsInstance<SessionEvent.TextMessageReceived>().take(1) else emptyList(),
                    )
                }
                HumlaTCPMessageType.Reject -> {
                    val msg = message as Mumble.Reject
                    fail(this, ClientError.Rejected(msg.type.number, if (msg.hasReason()) msg.reason else null))
                }
                HumlaTCPMessageType.Ping -> onPing(message as Mumble.Ping)
                HumlaTCPMessageType.CryptSetup -> onCryptSetup(message as Mumble.CryptSetup)
                else -> Unit
            }
        }

        fun onSynced() {
            val w = wire ?: return
            attempt = 0
            _stats.value = stats
            _state.value = ClientState.Connected(target)
            // A server that sent no Version gets the default for the session.
            val format = udpFormat ?: UdpFormat.DEFAULT
            udpFormat = format
            runCatching { route.sessionStarted() }
            runCatching { voice.start(w.address, w.port, format, cryptKeys) }
            voice.setUdp(usingUdp)
            if (target.forceTcp) send(HumlaTCPMessageType.UDPTunnel, Connection.tunnelRequest())
            if (link !== this) return
            pingJob = scope.launch {
                while (true) {
                    ping()
                    delay(nextPingDelaySeconds(elapsedMicros(), stats.remoteCrypt.good, stats.localCrypt.good, usingUdp, target.forceTcp) * 1000L)
                }
            }
            if (facts.selfMuted || facts.selfDeafened) selfMuteDeaf(facts.selfMuted, facts.selfDeafened)
        }

        fun ping() {
            if (link !== this) return
            val t = elapsedMicros()
            if (!target.forceTcp) voice.sendPing(t)
            val local = voice.localCrypt()
            updateStats(stats.copy(localCrypt = local, currentBandwidth = voice.bandwidth()))
            send(
                HumlaTCPMessageType.Ping,
                Mumble.Ping.newBuilder().setTimestamp(t).setGood(local.good).setLate(local.late)
                    .setLost(local.lost).setResync(local.resync).build(),
            )
        }

        fun onPing(msg: Mumble.Ping) {
            val elapsed = elapsedMicros()
            val remote = CryptCounts(msg.good, msg.late, msg.lost, msg.resync)
            updateStats(stats.copy(tcpLatencyMicros = elapsed - msg.timestamp, remoteCrypt = remote))
            val local = voice.localCrypt().good
            if ((remote.good == 0 || local == 0) && usingUdp && elapsed > UDP_GIVEUP_MICROS) {
                switchToTunnel("no good packets (remote=${remote.good} local=$local)")
            } else if (!target.forceTcp && !usingUdp && remote.good > 3 && local > 3) {
                usingUdp = true
                updateStats(stats.copy(usingUdp = true))
                voice.setUdp(true)
                logger.fine("Switching back to UDP mode")
            }
        }

        fun switchToTunnel(reason: String) {
            if (!usingUdp) return
            usingUdp = false
            updateStats(stats.copy(usingUdp = false))
            voice.setUdp(false)
            logger.info("Switching to TCP mode ($reason)")
            send(HumlaTCPMessageType.UDPTunnel, Connection.tunnelRequest())
        }

        fun onCryptSetup(msg: Mumble.CryptSetup) {
            if (msg.hasKey() && msg.hasClientNonce() && msg.hasServerNonce()) {
                val keys = CryptKeys(msg.key, msg.clientNonce, msg.serverNonce)
                if (!keys.isWellFormed()) {
                    fail(this, ClientError.Connection("Invalid key or nonce size in CryptSetup", null))
                    return
                }
                cryptKeys = keys
                voice.setKeys(keys)
            } else if (msg.hasServerNonce()) {
                if (msg.serverNonce.size() != 16) {
                    fail(this, ClientError.Connection("Invalid server nonce in CryptSetup", null))
                    return
                }
                voice.setDecryptIv(msg.serverNonce)
            } else {
                send(HumlaTCPMessageType.CryptSetup, Mumble.CryptSetup.newBuilder().setClientNonce(voice.encryptIv()).build())
            }
        }

        fun onUdpPing(timestampMicros: Long, serverVersionV2: Long?, maxBandwidth: Int?) {
            if (wire == null) return
            updateStats(stats.copy(udpLatencyMicros = elapsedMicros() - timestampMicros))
            // Protobuf pings may carry the server version and bandwidth cap.
            var info = s.server.info
            serverVersionV2?.let { info = info.copy(versionV2 = it) }
            maxBandwidth?.let { info = info.copy(maxBandwidth = it) }
            if (info != s.server.info) update(s.copy(server = s.server.copy(info = info)))
        }

        fun selfMuteDeaf(mute: Boolean, deaf: Boolean) {
            val result = applySelfMuteDeafIntent(s, mute, deaf)
            update(result.state)
            val out = result.userStateOutbound ?: return
            persist { localFactsStore.setSelfMuteDeaf(out.selfMute, out.selfDeaf) }
            send(HumlaTCPMessageType.UserState, out)
            emit(result.events)
        }
    }

    companion object {
        const val BOOTSTRAP_PING_SECONDS = 5
        const val STEADY_PING_SECONDS = 10
        const val BOOTSTRAP_DURATION_MICROS = 30_000_000L
        const val UDP_GIVEUP_MICROS = 20_000_000L
        const val INBOUND_CAPACITY = 1024

        private val logger = java.util.logging.Logger.getLogger("Call")

        /**
         * Ping every 5 s for the first 30 s and while UDP is unproven, then
         * every 10 s.
         */
        @JvmStatic
        fun nextPingDelaySeconds(
            elapsedMicros: Long,
            remoteGood: Int,
            localGood: Int,
            usingUdp: Boolean,
            forceTcp: Boolean,
        ): Int {
            if (elapsedMicros < BOOTSTRAP_DURATION_MICROS) return BOOTSTRAP_PING_SECONDS
            if (!forceTcp && usingUdp && (remoteGood <= 3 || localGood <= 3)) return BOOTSTRAP_PING_SECONDS
            return STEADY_PING_SECONDS
        }
    }
}
