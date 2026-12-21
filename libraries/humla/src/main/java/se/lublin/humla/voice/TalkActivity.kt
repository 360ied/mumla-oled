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

import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import se.lublin.humla.model.TalkState

/**
 * Remote and self talk levels for the service lifetime. [users] holds
 * every remote session currently talking; absence means passive.
 *
 * Android-free, so the mapping runs in plain JVM tests.
 */
data class TalkActivity(
    val selfTalking: Boolean,
    val users: PersistentMap<Int, TalkState>,
) {
    /**
     * The talk state a row renders for [session]: the local session's level
     * is [selfTalking], every other session's is in [users] (absent means
     * passive).
     */
    fun stateOf(session: Int, selfSession: Int?): TalkState =
        if (selfTalking && session == selfSession) TalkState.TALKING else users[session] ?: TalkState.PASSIVE

    companion object {
        fun initial(): TalkActivity = TalkActivity(
            selfTalking = false,
            users = persistentMapOf(),
        )
    }
}

/**
 * Owns [TalkActivity]. The native engine reports the remote table from the
 * render callback and self talk from the capture callback; session stop
 * reports an empty table and self false through the same calls.
 */
class TalkActivityPublisher {
    private val _talkActivity = MutableStateFlow(TalkActivity.initial())
    val talkActivity: StateFlow<TalkActivity> = _talkActivity.asStateFlow()

    fun setUsers(users: Map<Int, TalkState>) {
        val persistent = users.toPersistentMap()
        _talkActivity.update { if (it.users == persistent) it else it.copy(users = persistent) }
    }

    fun setSelfTalking(talking: Boolean) {
        _talkActivity.update { if (it.selfTalking == talking) it else it.copy(selfTalking = talking) }
    }
}
