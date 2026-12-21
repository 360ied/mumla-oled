/*
 * Copyright (C) 2015 Andrew Comminos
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

package se.lublin.mumla.feature

/** One chat-log entry: a text message from a user, or an info line. */
sealed interface ChatMessage {
    val body: String
    val receivedTime: Long

    /**
     * A text message from a user, as values: the sender's and targets' names
     * are resolved when the record is logged, so no live handle or model
     * object outlives the event.
     */
    data class Text(
        val actorName: String?,
        /** Names of the targeted channels or users, in today's display order. */
        val targetNames: List<String>,
        override val body: String,
        override val receivedTime: Long,
        val isSelfAuthored: Boolean = false,
    ) : ChatMessage

    /** An informational line about the server or client state. */
    data class Info(
        override val body: String,
        override val receivedTime: Long = System.currentTimeMillis(),
    ) : ChatMessage
}
