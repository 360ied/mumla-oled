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
import se.lublin.humla.Constants
import se.lublin.humla.net.VoiceEvent
import se.lublin.humla.protobuf.Mumble
import se.lublin.humla.state.SessionEvent
import se.lublin.humla.state.SessionEventRecord
import se.lublin.humla.state.SessionState
import se.lublin.humla.util.MessageFormatter
import se.lublin.mumla.R

/**
 * Turns semantic events into the text the old ModelHandler produced. This is
 * a pure port of the step-2 adapter: the recorded goldens in :app pin every
 * string and both sides of the move and recording filters.
 */
class ChatEventFormatter(private val context: Context) {

    /** The info line an event logs, or null when it logs none. */
    fun line(record: SessionEventRecord): String? {
        val event = record.event
        val state = record.state
        return when (event) {
            is SessionEvent.UserJoinedServer -> context.getString(
                R.string.chat_notify_connected,
                MessageFormatter.highlightString(event.name),
            )
            is SessionEvent.UserLeft -> userLeft(event)
            is SessionEvent.UserMoved -> userMoved(event, state)
            is SessionEvent.RecordingChanged -> recording(event, state)
            is SessionEvent.SelfMuteStateChanged -> when {
                event.muted && event.deafened -> context.getString(R.string.chat_notify_muted_deafened)
                event.muted -> context.getString(R.string.chat_notify_muted)
                else -> context.getString(R.string.chat_notify_unmuted)
            }
            is SessionEvent.UserSelfMuteChanged -> context.getString(
                when {
                    event.muted && event.deafened -> R.string.chat_notify_now_muted_deafened
                    event.muted -> R.string.chat_notify_now_muted
                    else -> R.string.chat_notify_now_unmuted
                },
                MessageFormatter.highlightString(event.name),
            )
            is SessionEvent.WelcomeText -> event.text
            is SessionEvent.ConnectionWarning -> event.message
            is SessionEvent.TextMessageReceived -> null
            is SessionEvent.TextMessageSent -> null
            is SessionEvent.PermissionDenied -> null
        }
    }

    private fun userLeft(event: SessionEvent.UserLeft): String {
        val userName = MessageFormatter.highlightString(event.name ?: "unknown")
        if (event.actor == null) return context.getString(R.string.chat_notify_disconnected, userName)
        return context.getString(
            if (event.ban) R.string.chat_notify_kick_ban else R.string.chat_notify_kick,
            MessageFormatter.highlightString(event.actorName ?: "unknown"),
            event.reason,
            userName,
        )
    }

    private fun userMoved(event: SessionEvent.UserMoved, state: SessionState): String? {
        val selfSession = state.server.selfSession ?: return null
        if (event.session == selfSession) return null
        val from = event.from ?: return null
        val selfChannel = state.server.self?.channelId ?: return null
        val mover = MessageFormatter.highlightString(state.server.users[event.session]?.name)
        val byThemselves = event.actor != null && event.actor == event.session
        if (selfChannel != event.to && selfChannel == from) {
            val channel = MessageFormatter.highlightString(state.server.channels[event.to]?.name)
            return if (byThemselves) {
                context.getString(R.string.chat_notify_user_left_channel, mover, channel)
            } else {
                context.getString(
                    R.string.chat_notify_user_left_channel_by, mover, channel,
                    actorString(event.actor, state),
                )
            }
        }
        if (selfChannel == event.to) {
            return if (byThemselves) {
                context.getString(R.string.chat_notify_user_joined_channel, mover)
            } else {
                context.getString(
                    R.string.chat_notify_user_joined_channel_by,
                    mover,
                    MessageFormatter.highlightString(state.server.channels[from]?.name),
                    actorString(event.actor, state),
                )
            }
        }
        return null
    }

    private fun actorString(actor: Int?, state: SessionState): String {
        if (actor == null) return context.getString(R.string.the_server)
        val name = state.server.users[actor]?.name ?: return context.getString(R.string.the_server)
        return MessageFormatter.highlightString(name)
    }

    private fun recording(event: SessionEvent.RecordingChanged, state: SessionState): String? {
        if (event.session == state.server.selfSession) {
            return context.getString(
                if (event.recording) R.string.chat_notify_self_recording_started
                else R.string.chat_notify_self_recording_stopped,
            )
        }
        val selfChannel = state.server.self?.channelId ?: return null
        val userChannel = state.server.users[event.session]?.channelId ?: return null
        if (!state.server.tree.allLinks(selfChannel).contains(userChannel)) return null
        return context.getString(
            if (event.recording) R.string.chat_notify_user_recording_started
            else R.string.chat_notify_user_recording_stopped,
            MessageFormatter.highlightString(state.server.users[event.session]?.name),
        )
    }


    /** Formats the permission-denied dialog that MainViewModel shows. */
    fun denyReason(event: SessionEvent.PermissionDenied): String {
        return when (event.type) {
            Mumble.PermissionDenied.DenyType.ChannelName.number ->
                context.getString(R.string.deny_reason_channel_name)
            Mumble.PermissionDenied.DenyType.TextTooLong.number ->
                context.getString(R.string.deny_reason_text_too_long)
            Mumble.PermissionDenied.DenyType.TemporaryChannel.number ->
                context.getString(R.string.deny_reason_no_operation_temp)
            Mumble.PermissionDenied.DenyType.MissingCertificate.number ->
                context.getString(R.string.deny_reason_no_certificate)
            Mumble.PermissionDenied.DenyType.UserName.number ->
                context.getString(R.string.deny_reason_invalid_username)
            Mumble.PermissionDenied.DenyType.ChannelFull.number ->
                context.getString(R.string.deny_reason_channel_full)
            Mumble.PermissionDenied.DenyType.NestingLimit.number ->
                context.getString(R.string.deny_reason_channel_nesting)
            else -> if (event.reason != null) {
                context.getString(R.string.deny_reason_other, event.reason)
            } else {
                context.getString(R.string.perm_denied)
            }
        }
    }

    /** EncoderLimited and PipelineError have no StateEventLogger counterpart. */
    fun voiceLine(event: VoiceEvent): String? = when (event) {
        is VoiceEvent.EncoderLimited -> context.getString(
            R.string.audio_max_bandwidth,
            event.maxBandwidth / 1000,
            event.bitrate / 1000,
            event.framesPerPacket * Constants.FRAME_DURATION_MS,
        )
        is VoiceEvent.PipelineError -> context.getString(R.string.voice_pipeline_error, event.message)
        else -> null
    }
}
