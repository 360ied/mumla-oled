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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import se.lublin.humla.audio.BluetoothScoManager
import se.lublin.humla.client.ClientState
import se.lublin.humla.route.RouteEvent
import se.lublin.mumla.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NoticesTest {

    private val app = RuntimeEnvironment.getApplication()

    private class Fixture(certificateId: Long = 1L) {
        val state = MutableStateFlow<ClientState>(ClientState.Idle)
        val routeEvents = MutableSharedFlow<RouteEvent>(extraBufferCapacity = 8)
        val settings = MutableStateFlow(testSnapshot(certificateId = certificateId))
        var bluetoothTurnedOff = 0
        val notices = Notices(RuntimeEnvironment.getApplication(), state, routeEvents, settings) {
            bluetoothTurnedOff++
        }
    }

    private fun lastToast(): String? = ShadowToast.getTextOfLatestToast()

    @Test fun bluetoothGuardRevertsWithoutTheGrant() = runFeature { scope ->
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val f = Fixture()
        f.notices.start(scope)
        f.settings.value = testSnapshot(certificateId = 1L, bluetoothHeadset = true)
        assertEquals(1, f.bluetoothTurnedOff)
        assertEquals(app.getString(R.string.grant_perm_bluetooth), lastToast())
    }

    @Test fun bluetoothGuardKeepsTheSettingWithTheGrant() = runFeature { scope ->
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val f = Fixture()
        f.notices.start(scope)
        f.settings.value = testSnapshot(certificateId = 1L, bluetoothHeadset = true)
        assertEquals(0, f.bluetoothTurnedOff)
    }

    @Test fun scoFailureToastsTheBucketedMessage() = runFeature { scope ->
        val f = Fixture()
        f.notices.start(scope)
        f.routeEvents.emit(RouteEvent.ScoFailed(BluetoothScoManager.REASON_PERMISSION))
        assertEquals(app.getString(R.string.bluetooth_sco_permission), lastToast())
        for (reason in listOf(
            null, BluetoothScoManager.REASON_NO_DEVICE, BluetoothScoManager.REASON_TIMEOUT,
            BluetoothScoManager.REASON_REFUSED, BluetoothScoManager.REASON_ERROR, "some-future-reason",
        )) {
            f.routeEvents.emit(RouteEvent.ScoFailed(BluetoothScoManager.REASON_PERMISSION))
            f.routeEvents.emit(RouteEvent.ScoFailed(reason))
            assertEquals(app.getString(R.string.bluetooth_sco_failed), lastToast())
        }
    }

    @Test fun reconnectNoticeOnlyWarnsWhileConnected() = runFeature { scope ->
        val f = Fixture()
        f.notices.start(scope)
        f.settings.value = testSnapshot(certificateId = 2L)
        assertEquals(0, ShadowToast.shownToastCount())
        f.state.value = connectedState()
        f.settings.value = testSnapshot(certificateId = 3L)
        assertEquals(app.getString(R.string.change_requires_reconnect), lastToast())
        f.settings.value = testSnapshot(certificateId = 3L, forceTcp = true)
        assertEquals(2, ShadowToast.shownToastCount())
    }
}
