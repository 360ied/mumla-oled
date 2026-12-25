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

import android.content.res.Configuration
import android.os.Looper
import android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl
import se.lublin.humla.client.ClientState
import se.lublin.humla.state.emptySessionState
import se.lublin.humla.voice.TalkActivity
import se.lublin.mumla.Settings
import se.lublin.mumla.TestDataStores
import se.lublin.mumla.TestSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OverlayTest {

    private val app = RuntimeEnvironment.getApplication()

    private class Fixture(scope: CoroutineScope) {
        val prefs = TestSettings.repository(TestDataStores.create())
        val state = MutableStateFlow<ClientState>(ClientState.Idle)
        val configuration = MutableStateFlow(Configuration())
        val session = MutableStateFlow(emptySessionState())
        val overlay = Overlay(
            RuntimeEnvironment.getApplication(), state, session,
            MutableStateFlow(TalkActivity.initial()), configuration,
            prefs.state.map { it.snapshot }.stateIn(scope, SharingStarted.Eagerly, prefs.current),
            prefs,
        )
    }

    private fun windowView() =
        Shadow.extract<ShadowWindowManagerImpl>(app.getSystemService(WindowManager::class.java)).views.single()

    private fun windowParams(): WindowManager.LayoutParams = windowView().layoutParams as WindowManager.LayoutParams

    @Test fun edgeMarginsPreferLiveInsetsThenResourcesThenDefaults() {
        assertEquals(116, Overlay.resolveEdgeMarginPx(100, 60, 40, 2.0f))
        assertEquals(76, Overlay.resolveEdgeMarginPx(0, 60, 40, 2.0f))
        assertEquals(80, Overlay.resolveEdgeMarginPx(-10, -5, 40, 2.0f))
        assertEquals(72, Overlay.resolveEdgeMarginPx(48, 100, 56, 3.0f))
        assertEquals(124, Overlay.resolveEdgeMarginPx(0, 100, 56, 3.0f))
        assertEquals(168, Overlay.resolveEdgeMarginPx(0, 0, 56, 3.0f))
        assertEquals(46, Overlay.resolveSideMarginPx(30, 2.0f))
        assertEquals(32, Overlay.resolveSideMarginPx(0, 2.0f))
    }

    @Test fun showsOnlyWhileConnectedWithTheSetting() = runFeature { scope ->
        ShadowSettings.setCanDrawOverlays(true)
        val f = Fixture(scope)
        f.overlay.start(scope)
        f.state.value = connectedState()
        assertFalse(f.overlay.isShown)
        f.prefs.edit { it.copy(overlayShown = true) }
        assertTrue(f.overlay.isShown)
        f.state.value = ClientState.Idle
        assertFalse(f.overlay.isShown)
    }

    @Test fun hidesOverTheChannelListOnlyWithTheSetting() = runFeature { scope ->
        ShadowSettings.setCanDrawOverlays(true)
        val f = Fixture(scope)
        f.overlay.start(scope)
        f.state.value = connectedState()
        f.prefs.edit { it.copy(overlayShown = true) }
        f.overlay.channelListVisible.value = true
        assertTrue(f.overlay.isShown)
        f.prefs.edit { it.copy(overlayHiddenInChannels = true) }
        assertFalse(f.overlay.isShown)
        f.overlay.channelListVisible.value = false
        assertTrue(f.overlay.isShown)
        // Turned off while hidden, it stays away on leaving the list.
        f.overlay.channelListVisible.value = true
        f.overlay.setShown(false)
        f.overlay.channelListVisible.value = false
        assertFalse(f.overlay.isShown)
    }

    @Test fun theWindowFitsTheMembersAndComposesAgainAfterHiding() = runFeature { scope ->
        ShadowSettings.setCanDrawOverlays(true)
        val f = Fixture(scope)
        f.overlay.start(scope)
        f.prefs.edit { it.copy(overlayShown = true) }
        repeat(2) {
            f.session.value = emptySessionState()
            f.state.value = connectedState()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, windowView().height)
            f.session.value = goldenState()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(windowView().height > 0)
            f.state.value = ClientState.Idle
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(f.overlay.isShown)
        }
    }

    @Test fun missingPermissionAsksAndLeavesTheSettingOff() = runFeature { scope ->
        ShadowSettings.setCanDrawOverlays(false)
        val f = Fixture(scope)
        f.overlay.setShown(true)
        assertFalse(f.prefs.current.overlayShown)
        assertEquals(ACTION_MANAGE_OVERLAY_PERMISSION, shadowOf(app).nextStartedActivity.action)
        ShadowSettings.setCanDrawOverlays(true)
        f.overlay.setShown(true)
        assertTrue(f.prefs.current.overlayShown)
    }

    @Test fun appearsOnTheNextUpdateAfterThePermissionIsGranted() = runFeature { scope ->
        ShadowSettings.setCanDrawOverlays(false)
        val f = Fixture(scope)
        f.overlay.start(scope)
        f.state.value = connectedState()
        f.prefs.edit { it.copy(overlayShown = true) }
        assertFalse(f.overlay.isShown)
        ShadowSettings.setCanDrawOverlays(true)
        f.session.value = goldenState()
        assertTrue(f.overlay.isShown)
    }

    @Test fun placementChangeMovesTheWindow() = runFeature { scope ->
        ShadowSettings.setCanDrawOverlays(true)
        val f = Fixture(scope)
        f.overlay.start(scope)
        f.prefs.edit { it.copy(overlayShown = true) }
        f.state.value = connectedState()
        f.prefs.edit { it.copy(overlayPlacement = Settings.OVERLAY_PLACEMENT_BOTTOM_RIGHT) }
        assertEquals(Gravity.BOTTOM or Gravity.RIGHT, windowParams().gravity)
        f.prefs.edit { it.copy(overlayPlacement = Settings.OVERLAY_PLACEMENT_FLOATING) }
        f.configuration.value = Configuration()
        assertEquals(Gravity.TOP or Gravity.LEFT, windowParams().gravity)
    }

    @Test fun aFloatingOverlayDragsAndSavesItsPosition() = runFeature { scope ->
        ShadowSettings.setCanDrawOverlays(true)
        val f = Fixture(scope)
        f.overlay.start(scope)
        f.prefs.edit { it.copy(overlayShown = true) }
        f.state.value = connectedState()
        val view = windowView()
        val start = windowParams().x to windowParams().y
        fun touch(action: Int, x: Float, y: Float) =
            view.dispatchTouchEvent(MotionEvent.obtain(0L, 0L, action, x, y, 0))
        assertTrue(touch(MotionEvent.ACTION_DOWN, 0f, 0f))
        assertTrue(touch(MotionEvent.ACTION_MOVE, 60f, 80f))
        assertTrue(touch(MotionEvent.ACTION_UP, 60f, 80f))
        val moved = windowParams().x to windowParams().y
        assertTrue(moved != start)
        assertEquals(moved, f.prefs.current.overlayPosX to f.prefs.current.overlayPosY)
    }
}
