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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import se.lublin.humla.client.ClientState
import se.lublin.mumla.PrefSnapshot
import se.lublin.mumla.isPushToTalk

/**
 * Lets other apps drive push-to-talk with a [BROADCAST_TALK] broadcast,
 * while connected in push-to-talk mode and allowed in settings.
 */
class TalkBroadcastFeature(
    private val context: Context,
    private val clientState: StateFlow<ClientState>,
    private val settings: StateFlow<PrefSnapshot>,
    private val setPtt: (Boolean) -> Unit,
    private val togglePtt: () -> Unit,
) {
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BROADCAST_TALK) {
                Log.w(TAG, "Ignoring unexpected broadcast: ${intent?.action}")
                return
            }
            val snap = settings.value
            if (clientState.value !is ClientState.Connected || !snap.isPushToTalk()) return
            when (val status = intent.getStringExtra(EXTRA_TALK_STATUS) ?: TALK_STATUS_TOGGLE) {
                TALK_STATUS_ON -> setPtt(true)
                TALK_STATUS_OFF -> setPtt(false)
                TALK_STATUS_TOGGLE -> togglePtt()
                else -> Log.w(TAG, "Ignoring unknown TALK status: $status")
            }
        }
    }

    fun start(scope: CoroutineScope) {
        scope.launch {
            combine(clientState, settings) { state, snap ->
                state is ClientState.Connected && snap.allowTalkBroadcast && snap.isPushToTalk()
            }.collect { wanted ->
                if (wanted && !registered) {
                    ContextCompat.registerReceiver(
                        context, receiver, IntentFilter(BROADCAST_TALK), ContextCompat.RECEIVER_EXPORTED,
                    )
                    registered = true
                } else if (!wanted && registered) {
                    context.unregisterReceiver(receiver)
                    registered = false
                }
            }
        }
    }

    companion object {
        private const val TAG = "TalkBroadcast"
        const val BROADCAST_TALK = "se.lublin.mumla.action.TALK"
        const val EXTRA_TALK_STATUS = "status"
        const val TALK_STATUS_ON = "on"
        const val TALK_STATUS_OFF = "off"
        const val TALK_STATUS_TOGGLE = "toggle"
    }
}
