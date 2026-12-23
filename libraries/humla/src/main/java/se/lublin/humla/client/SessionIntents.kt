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

import se.lublin.humla.state.WhisperTarget

/**
 * The session intents a channel-list row or menu invokes. [Call] is the
 * implementation; screen tests record the calls instead.
 */
interface SessionIntents {
    fun joinChannel(channel: Int)
    fun moveUserToChannel(session: Int, channel: Int)
    fun kickBanUser(session: Int, reason: String?, ban: Boolean)
    fun setMuteDeafState(session: Int, mute: Boolean, deaf: Boolean)
    fun setPrioritySpeaker(session: Int, priority: Boolean)
    fun setSelfMuteDeaf(mute: Boolean, deaf: Boolean)
    fun setLocalMute(session: Int, muted: Boolean)
    fun setLocalIgnore(session: Int, ignored: Boolean)

    /** Plays a user [db] louder or quieter; [save] is false while the slider still moves. */
    fun setLocalVolume(session: Int, db: Int, save: Boolean)
    fun setComment(session: Int, comment: String?)
    fun registerUser(session: Int)
    fun linkChannels(a: Int, b: Int)
    fun unlinkChannels(a: Int, b: Int)
    fun unlinkAllChannels(channel: Int)
    fun setListening(channel: Int, on: Boolean)
    fun requestPermissions(channel: Int)

    /** Shout to [target]: replaces a live whisper target and switches to it. */
    fun shout(target: WhisperTarget)
}
