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

package se.lublin.mumla.ui

import android.content.Context
import android.util.Log
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.cert.X509Certificate
import se.lublin.humla.model.Server
import se.lublin.humla.state.WhisperTarget
import se.lublin.mumla.AppContainer
import se.lublin.mumla.TalkKeyEvent
import se.lublin.mumla.app.MainViewModel
import se.lublin.mumla.channel.AccessTokenViewModel
import se.lublin.mumla.channel.ChannelListActions
import se.lublin.mumla.channel.ChannelListViewModel
import se.lublin.mumla.channel.ChannelViewModel
import se.lublin.mumla.channel.ChatTargetDisplay
import se.lublin.mumla.channel.ChatViewModel
import se.lublin.mumla.channel.ServerInfoViewModel
import se.lublin.mumla.channel.comment.CommentViewModel
import se.lublin.mumla.util.CrashLog
import se.lublin.mumla.util.MumlaTrustStore
import kotlinx.coroutines.flow.StateFlow

// Each screen's ViewModel, built from the container. Tests build them
// directly with plain flows.

private const val TAG = "ViewModels"

fun AppContainer.mainViewModel(appContext: Context) = MainViewModel(
    clientState = runtime.call.state,
    events = runtime.events,
    denyFormatter = denyFormatter,
    actions = mainActions(appContext),
)

fun AppContainer.serverInfoViewModel() = ServerInfoViewModel(
    stats = runtime.call.stats,
    sessionState = runtime.sessionState,
)

fun AppContainer.channelViewModel() = ChannelViewModel(
    clientState = runtime.call.state,
    sessionState = runtime.sessionState,
    talkActivity = runtime.talkActivity,
    settings = settingsRepository.snapshot,
    emitTalkKey = ::emitTalkKey,
    setVoiceTargetId = { id -> runtime.call.setVoiceTarget(id) },
    unregisterVoiceTarget = { id -> runtime.call.unregisterWhisperTarget(id) },
)

fun AppContainer.chatViewModel(target: StateFlow<ChatTargetDisplay>) = ChatViewModel(
    messages = chatLog.messages,
    target = target,
    clientState = runtime.call.state,
    sessionState = runtime.sessionState,
    sendText = { channels, trees, users, message ->
        runtime.call.sendText(channels, trees, users, message)
    },
    clearLog = { chatLog.clear() },
)

fun AppContainer.channelListViewModel() = ChannelListViewModel(
    clientState = runtime.call.state,
    sessionState = runtime.sessionState,
    talkActivity = runtime.talkActivity,
    settings = settingsRepository.snapshot,
    loadPinnedChannels = { serverId -> database.getPinnedChannels(serverId) },
    savePinnedChannel = { serverId, channelId, pinned ->
        if (pinned) {
            database.addPinnedChannel(serverId, channelId)
        } else {
            database.removePinnedChannel(serverId, channelId)
        }
    },
    actions = sessionActions(),
)

fun AppContainer.accessTokenViewModel(serverId: Long) = AccessTokenViewModel(
    serverId = serverId,
    loadTokens = { id -> database.getAccessTokens(id) },
    addToken = { id, token -> database.addAccessToken(id, token) },
    removeToken = { id, token -> database.removeAccessToken(id, token) },
    sendTokens = { tokens -> runtime.call.sendAccessTokens(tokens) },
)

fun AppContainer.commentViewModel(target: CommentViewModel.Target): CommentViewModel {
    val call = runtime.call
    return CommentViewModel(
        target = target,
        sessionState = runtime.sessionState,
        requestBlob = {
            when (target) {
                is CommentViewModel.Target.User -> call.requestComment(target.session)
                is CommentViewModel.Target.Channel -> call.requestDescription(target.channelId)
            }
        },
        setComment = { comment ->
            when (target) {
                is CommentViewModel.Target.User -> call.setComment(target.session, comment)
                is CommentViewModel.Target.Channel -> throw UnsupportedOperationException(
                    "Channel description editing is not supported",
                )
            }
        },
    )
}

/** The main screen's connection, notification, trust and crash actions. */
fun AppContainer.mainActions(appContext: Context): MainViewModel.MainActions {
    val container = this
    val client = container.runtime.call
    return object : MainViewModel.MainActions {
        override fun connect(server: Server) {
            container.connect(server)
        }

        override fun disconnect() {
            client.disconnect()
        }

        override fun cancelReconnect() {
            client.cancelReconnect()
        }

        override fun setSuppressNotifications(suppress: Boolean) {
            container.connectionNotification.setSuppressNotifications(suppress)
        }

        override fun emitTalkKey(event: TalkKeyEvent) {
            container.emitTalkKey(event)
        }

        override suspend fun saveServerPassword(server: Server) {
            if (server.isSaved()) {
                container.database.updateServer(server)
            }
        }

        override fun pinnedCertificate(host: String): X509Certificate? {
            return try {
                val trustStore = MumlaTrustStore.getTrustStore(appContext)
                if (!trustStore.containsAlias(host)) return null
                val pinned = trustStore.getCertificate(host)
                pinned as? X509Certificate
            } catch (e: GeneralSecurityException) {
                Log.e(TAG, "Could not read trust store", e)
                null
            } catch (e: IOException) {
                Log.e(TAG, "Could not read trust store", e)
                null
            }
        }

        override fun pinCertificate(host: String, certificate: X509Certificate): Boolean {
            return try {
                val trustStore = MumlaTrustStore.getTrustStore(appContext)
                trustStore.setCertificateEntry(host, certificate)
                MumlaTrustStore.saveTrustStore(appContext, trustStore)
                true
            } catch (e: GeneralSecurityException) {
                Log.e(TAG, "Could not write trust store", e)
                false
            } catch (e: IOException) {
                Log.e(TAG, "Could not write trust store", e)
                false
            }
        }

        override suspend fun newestUnseenCrashReport(drain: Boolean): String? {
            if (drain) CrashLog.recordExits(appContext)
            return CrashLog.newestUnseen(appContext)?.id
        }

        override suspend fun markCrashReportSeen(id: String) = CrashLog.markSeen(appContext, id)

        override fun clearChatNotifications() {
            container.messageNotifications.clear()
        }
    }
}

/** Session intents for the channel list's rows and menus. */
fun AppContainer.sessionActions(): ChannelListActions {
    val call = runtime.call
    return object : ChannelListActions {
        override fun joinChannel(channelId: Int) {
            call.joinChannel(channelId)
        }

        override fun moveUserToChannel(session: Int, channelId: Int) {
            call.moveUserToChannel(session, channelId)
        }

        override fun kickBanUser(session: Int, reason: String?, ban: Boolean) {
            call.kickBanUser(session, reason, ban)
        }

        override fun setMuteDeafState(session: Int, mute: Boolean, deaf: Boolean) {
            call.setMuteDeafState(session, mute, deaf)
        }

        override fun setPrioritySpeaker(session: Int, priority: Boolean) {
            call.setPrioritySpeaker(session, priority)
        }

        override fun setSelfMuteDeaf(mute: Boolean, deaf: Boolean) {
            call.setSelfMuteDeaf(mute, deaf)
        }

        override fun setLocalMute(session: Int, muted: Boolean) {
            call.setLocalMute(session, muted)
        }

        override fun setLocalIgnore(session: Int, ignored: Boolean) {
            call.setLocalIgnore(session, ignored)
        }

        override fun setUserComment(session: Int, comment: String) {
            call.setComment(session, comment)
        }

        override fun registerUser(session: Int) {
            call.registerUser(session)
        }

        override fun linkChannels(channelId: Int, otherChannelId: Int) {
            call.linkChannels(channelId, otherChannelId)
        }

        override fun unlinkChannels(channelId: Int, otherChannelId: Int) {
            call.unlinkChannels(channelId, otherChannelId)
        }

        override fun unlinkAllChannels(channelId: Int) {
            call.unlinkAllChannels(channelId)
        }

        override fun setListening(channelId: Int, listening: Boolean) {
            call.setListening(channelId, listening)
        }

        override fun requestPermissions(channelId: Int) {
            call.requestPermissions(channelId)
        }

        override fun shout(target: WhisperTarget) {
            call.shout(target)
        }
    }
}

