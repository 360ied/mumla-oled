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
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import se.lublin.humla.client.ClientState
import se.lublin.humla.route.AppliedRoute
import se.lublin.humla.route.RouteState
import se.lublin.mumla.PrefSnapshot

/** Handset-mode proximity blanking; a live SCO link wins over handset mode. */
class ProximityFeature(
    private val context: Context,
    private val clientState: StateFlow<ClientState>,
    private val routeState: StateFlow<RouteState>,
    private val settings: StateFlow<PrefSnapshot>,
) {
    private var lock: PowerManager.WakeLock? = null

    fun start(scope: CoroutineScope) {
        scope.launch {
            combine(clientState, routeState, settings) { state, route, snap ->
                val sco = route is RouteState.Ready && route.route == AppliedRoute.VOICE_SCO
                state is ClientState.Connected && snap.handsetMode && !sco
            }.collect { wanted -> if (wanted) acquire() else release() }
        }
    }

    // Sensor-less devices and OEM restrictions can throw on create or acquire.
    private fun acquire() {
        if (lock != null) return
        try {
            val next = context.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "Mumla:Proximity") ?: return
            next.acquire()
            lock = next
        } catch (e: RuntimeException) {
            Log.w(TAG, "proximity sensor unavailable", e)
        }
    }

    // A failed release must never escape into a disconnect path.
    private fun release() {
        val current = lock ?: return
        lock = null
        try {
            if (current.isHeld) current.release()
        } catch (e: RuntimeException) {
            Log.w(TAG, "proximity lock release failed", e)
        }
    }

    companion object {
        private const val TAG = "Proximity"
    }
}
