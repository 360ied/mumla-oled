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

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import se.lublin.humla.audio.BluetoothScoManager
import se.lublin.humla.client.ClientState
import se.lublin.humla.route.RouteEvent
import se.lublin.mumla.PrefSnapshot
import se.lublin.mumla.R

/**
 * Toasts for settings and route problems: a Bluetooth headset turned on
 * without the grant (also turned back off), a failed SCO link, and a
 * reconnect-only setting changed mid-call.
 */
class Notices(
    private val context: Context,
    private val clientState: StateFlow<ClientState>,
    private val routeEvents: SharedFlow<RouteEvent>,
    private val settings: StateFlow<PrefSnapshot>,
    private val turnOffBluetoothHeadset: () -> Unit,
) {
    fun start(scope: CoroutineScope) {
        scope.launch {
            settings.map { it.bluetoothHeadset }.distinctUntilChanged().drop(1).collect { enabled ->
                if (enabled && ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    // The write-back re-enters once with false and stops.
                    turnOffBluetoothHeadset()
                    toast(R.string.grant_perm_bluetooth)
                }
            }
        }
        scope.launch {
            routeEvents.collect { event ->
                if (event is RouteEvent.ScoFailed) {
                    toast(
                        if (event.reason == BluetoothScoManager.REASON_PERMISSION) R.string.bluetooth_sco_permission
                        else R.string.bluetooth_sco_failed,
                    )
                }
            }
        }
        scope.launch {
            settings.map { it.certificateId to it.forceTcp }.distinctUntilChanged().drop(1).collect {
                if (clientState.value is ClientState.Connected) toast(R.string.change_requires_reconnect)
            }
        }
    }

    private fun toast(resId: Int) = Toast.makeText(context, resId, Toast.LENGTH_LONG).show()
}
