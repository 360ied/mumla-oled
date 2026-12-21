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

package se.lublin.mumla.feature

import android.content.Context
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import se.lublin.humla.Constants
import se.lublin.humla.client.ClientState
import se.lublin.humla.client.ConnectTarget
import se.lublin.humla.model.Server
import se.lublin.humla.net.HostNames
import se.lublin.humla.net.VoiceEvent
import se.lublin.humla.state.SessionEvent
import se.lublin.humla.state.SessionEventRecord
import se.lublin.humla.state.SessionState
import se.lublin.mumla.service.IChatMessage

/**
 * Process-lifetime chat history. Today's limits and LRU policy move here
 * unchanged. Text entries come from the [SessionEvent.TextMessageReceived]
 * and [SessionEvent.TextMessageSent] records; the open chat screen collects
 * [messages], so nothing is forwarded to it through callbacks.
 */
class ChatLogFeature(
    context: Context,
    private val clientState: StateFlow<ClientState>,
    private val events: SharedFlow<SessionEventRecord>,
    private val voiceEvents: SharedFlow<VoiceEvent>,
    private val formatter: ChatEventFormatter = ChatEventFormatter(context),
) {
    private val appContext = context.applicationContext

    /** LRU over server keys, in least-recently-used order. */
    private val serverLogs = object : LinkedHashMap<String, MutableList<IChatMessage>>(
        MAX_CACHED_SERVERS + 1, 0.75f, true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, MutableList<IChatMessage>>,
        ): Boolean = size > MAX_CACHED_SERVERS
    }

    private val _messages = MutableStateFlow<List<IChatMessage>>(emptyList())
    val messages: StateFlow<List<IChatMessage>> = _messages.asStateFlow()

    private var activeKey = ""
    private var currentTarget: ConnectTarget? = null
    private var wasReconnecting = false

    /**
     * The main-thread scope. Every mutation of serverLogs, activeKey and
     * _messages runs here: the collectors already do, and [clear] and [log]
     * post through [onMain].
     */
    private var mainScope: CoroutineScope? = null

    private fun onMain(block: () -> Unit) {
        val child = checkNotNull(mainScope) {
            "ChatLogFeature.start() must run before any log entry point"
        }
        child.launch { block() }
    }

    fun start(scope: CoroutineScope) {
        mainScope = scope
        scope.launch {
            events.collect { record ->
                textEntry(record)?.let { appendMessage(it) }
                for (line in formatter.lines(record)) append(line)
            }
        }
        scope.launch { clientState.collect { onClientState(it) } }
        scope.launch { voiceEvents.collect { event -> formatter.voiceLine(event)?.let { append(it) } } }
    }

    /** Adds an app line, not one from the server, to the current log. */
    fun log(text: String, warning: Boolean = false) = onMain { append(ChatLine(text, warning)) }

    private fun onClientState(state: ClientState) {
        when (state) {
            is ClientState.Idle -> wasReconnecting = false
            is ClientState.Connecting -> {
                wasReconnecting = false
                switchServer(state.target)
            }
            is ClientState.Connected -> {
                switchServer(state.target)
                if (wasReconnecting) {
                    append(ChatLine(ConnectionLines.reconnected(appContext)))
                }
                wasReconnecting = false
            }
            is ClientState.Reconnecting -> {
                if (!wasReconnecting) {
                    append(
                        ChatLine(
                            ConnectionLines.disconnected(appContext, state.lastError.displayMessage()),
                            warning = true,
                        ),
                    )
                }
                wasReconnecting = true
            }
            is ClientState.Failed -> {
                val cause = state.error.displayMessage()
                if (cause != null) {
                    append(ChatLine(ConnectionLines.disconnected(appContext, cause), warning = true))
                }
                wasReconnecting = false
            }
        }
    }

    private fun switchServer(target: ConnectTarget) {
        currentTarget = target
        val key = serverKey(target)
        if (key.isNotEmpty() && key != activeKey) {
            activeKey = key
            _messages.value = snapshot(serverLogs[key])
        }
    }

    private fun ensureActiveServer() {
        if (activeKey.isEmpty()) {
            val key = currentTarget?.let { serverKey(it) } ?: ""
            if (key.isNotEmpty()) {
                activeKey = key
                _messages.value = snapshot(serverLogs[key])
            }
        }
    }

    /** Defensive, unmodifiable copy of the current value. */
    fun currentMessages(): List<IChatMessage> = _messages.value

    fun clear() {
        onMain {
            if (activeKey.isNotEmpty()) serverLogs.remove(activeKey)
            activeKey = ""
            _messages.value = emptyList()
        }
    }

    /**
     * The text entry a record produces, with sender and target names resolved
     * from the record's own state snapshot.
     */
    private fun textEntry(record: SessionEventRecord): IChatMessage.TextMessage? {
        val event = record.event
        return when (event) {
            is SessionEvent.TextMessageReceived -> IChatMessage.TextMessage(
                actorName = event.actorName,
                targetNames = targetNames(event.channels, event.trees, event.users, record.state),
                body = event.message,
                receivedTime = event.receivedAtMillis,
                // Today's renderer right-aligned a received line when the
                // sender was the self user (another client on the same
                // account): the actor session is authoritative, with the
                // name check kept for parity when the session is absent.
                isSelfAuthored = isSelfAuthored(event, record.state),
            )
            is SessionEvent.TextMessageSent -> IChatMessage.TextMessage(
                actorName = record.state.server.self?.name,
                targetNames = targetNames(event.channels, event.trees, event.users, record.state),
                body = event.message,
                receivedTime = event.sentAtMillis,
                isSelfAuthored = true,
            )
            else -> null
        }
    }

    private fun isSelfAuthored(
        event: SessionEvent.TextMessageReceived,
        state: SessionState,
    ): Boolean {
        val selfSession = state.server.selfSession
        if (event.actor != null && selfSession != null) {
            return event.actor == selfSession
        }
        val selfName = state.server.self?.name
        return selfName != null && event.actorName == selfName
    }

    private fun targetNames(
        channels: List<Int>,
        trees: List<Int>,
        users: List<Int>,
        state: SessionState,
    ): List<String> {
        val names = ArrayList<String>(channels.size + trees.size + users.size)
        for (id in channels) state.server.channels[id]?.name?.let { names.add(it) }
        for (id in trees) state.server.channels[id]?.name?.let { names.add(it) }
        for (session in users) state.server.users[session]?.name?.let { names.add(it) }
        return names
    }

    private fun append(line: ChatLine) {
        appendMessage(
            IChatMessage.InfoMessage(
                if (line.warning) IChatMessage.InfoMessage.Type.WARNING else IChatMessage.InfoMessage.Type.INFO,
                line.text,
            ),
        )
    }

    private fun appendMessage(message: IChatMessage) {
        ensureActiveServer()
        val log = serverLogs.getOrPut(activeKey) { ArrayList() }
        if (log.size >= MAX_CHAT_LOG_SIZE) log.removeAt(0)
        log.add(message)
        if (activeKey.isNotEmpty()) serverLogs[activeKey] = log
        _messages.value = snapshot(log)
    }

    private fun snapshot(log: List<IChatMessage>?): List<IChatMessage> =
        Collections.unmodifiableList(ArrayList(log ?: emptyList()))

    companion object {
        const val MAX_CHAT_LOG_SIZE = 500
        const val MAX_CACHED_SERVERS = 10

        fun serverKey(target: ConnectTarget): String {
            val endpoint = target.server
            if (endpoint.serverId != -1L) return "id:${endpoint.serverId}"
            return serverKey(
                Server(
                    -1, null, endpoint.host, endpoint.port,
                    endpoint.username, endpoint.password,
                ),
            )
        }

        /** Shared canonicalization with TLS pinning; password is excluded. */
        @JvmStatic
        fun serverKey(server: Server?): String {
            if (server == null) return ""
            if (server.isSaved()) return "id:" + server.id
            val host = HostNames.canonicalizeHost(server.host?.trim()) ?: ""
            val port = if (server.port > 0) server.port else Constants.DEFAULT_PORT
            return "endpoint:$host:$port:${server.username ?: ""}"
        }
    }
}
