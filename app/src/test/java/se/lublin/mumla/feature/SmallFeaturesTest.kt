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
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import com.google.protobuf.ByteString
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl
import se.lublin.humla.client.ClientState
import se.lublin.humla.route.AppliedRoute
import se.lublin.humla.route.RouteState
import se.lublin.humla.route.StreamProfile
import se.lublin.humla.state.UserInfo
import se.lublin.humla.state.emptySessionState
import se.lublin.humla.voice.TalkActivity
import se.lublin.mumla.Settings
import se.lublin.mumla.TalkKeyEvent

/** Hot corner, proximity, permission guard, SCO toast, avatars, reconnect. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmallFeaturesTest {

    private val app = RuntimeEnvironment.getApplication()

    private fun windowViews() =
        Shadow.extract<ShadowWindowManagerImpl>(app.getSystemService(WindowManager::class.java)).views

    @Test fun hotCornerShowsWhileConnectedAndSendsTalkKeys() = runFeature { scope ->
        ShadowSettings.setCanDrawOverlays(true)
        val state = MutableStateFlow<ClientState>(ClientState.Idle)
        val talk = MutableStateFlow(TalkActivity.initial())
        val configuration = MutableStateFlow(Configuration())
        val settings = MutableStateFlow(testSnapshot(hotCorner = Settings.ARRAY_HOT_CORNER_TOP_LEFT))
        val emitted = ArrayList<TalkKeyEvent>()
        val corner = HotCorner(app, state, talk, configuration, settings) { emitted.add(it) }
        corner.start(scope)
        state.value = connectedState()
        assertTrue(corner.isShown)
        val view = windowViews().single()
        assertEquals(Gravity.LEFT or Gravity.TOP, (view.layoutParams as WindowManager.LayoutParams).gravity)
        talk.value = TalkActivity(true, persistentMapOf())
        assertTrue(view.isActivated)
        view.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 0f, 0f, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_UP, 0f, 0f, 0))
        assertEquals(listOf(TalkKeyEvent.Down, TalkKeyEvent.Up), emitted)
        state.value = ClientState.Idle
        assertFalse(corner.isShown)
        assertTrue(windowViews().isEmpty())
    }

    @Test fun proximityLockFollowsHandsetModeAndSco() = runFeature { scope ->
        val state = MutableStateFlow<ClientState>(ClientState.Idle)
        val route = MutableStateFlow<RouteState>(RouteState.Idle)
        val settings = MutableStateFlow(testSnapshot(handsetMode = true))
        ProximityFeature(app, state, route, settings).start(scope)
        state.value = connectedState()
        val lock = ShadowPowerManager.getLatestWakeLock()
        assertTrue(lock.isHeld)
        route.value = RouteState.Ready(AppliedRoute.VOICE_SCO, StreamProfile.VOICE)
        assertFalse(lock.isHeld)
    }

    @Test fun avatarRequestHappensOncePerHashAndForgetsOnSessionEnd() = runFeature { scope ->
        val requested = ArrayList<Int>()
        val session = MutableStateFlow(emptySessionState())
        AvatarRequestsFeature(session) { requested.add(it) }.start(scope)
        val base = goldenState()
        val user = base.server.users.getValue(2)
        val withHash = base.copy(
            server = base.server.copy(
                users = base.server.users.put(2, user.copy(textureHash = ByteString.copyFromUtf8("h1"))),
            ),
        )
        session.value = withHash
        session.value = withHash
        assertEquals(listOf(2), requested)
        session.value = emptySessionState()
        session.value = withHash
        assertEquals(listOf(2, 2), requested)
    }

    @Test fun avatarRequestsForgetUsersWhoLeaveTheLiveSession() = runFeature { scope ->
        val requested = ArrayList<Int>()
        val session = MutableStateFlow(emptySessionState())
        AvatarRequestsFeature(session) { requested.add(it) }.start(scope)
        val base = goldenState()
        val withHash = base.copy(
            server = base.server.copy(
                users = base.server.users.put(
                    2,
                    base.server.users.getValue(2).copy(
                        textureHash = ByteString.copyFromUtf8("h1"),
                    ),
                ),
            ),
        )
        session.value = withHash
        assertEquals(listOf(2), requested)
        // User 2 leaves while the session is still live (selfSession stays 1):
        // retainAll must evict it, not the session-ended clear() path.
        session.value = withHash.copy(
            server = withHash.server.copy(users = withHash.server.users.remove(2)),
        )
        session.value = withHash
        assertEquals(listOf(2, 2), requested)
    }

    @Test fun avatarRequestsSkipHashlessAndTexturedUsers() = runFeature { scope ->
        val requested = ArrayList<Int>()
        val session = MutableStateFlow(emptySessionState())
        AvatarRequestsFeature(session) { requested.add(it) }.start(scope)
        val base = goldenState()
        val user = base.server.users.getValue(2)
        fun stateFor(u: UserInfo) = base.copy(
            server = base.server.copy(users = base.server.users.put(2, u)),
        )

        session.value = stateFor(user.copy(textureHash = ByteString.copyFromUtf8("h1")))
        assertEquals(listOf(2), requested)
        // A user with no hash, or with the texture already downloaded, must
        // be skipped and evicted so a later hash still re-requests.
        session.value = stateFor(user.copy(textureHash = null))
        session.value = stateFor(
            user.copy(
                texture = ByteString.copyFromUtf8("tex"),
                textureHash = ByteString.copyFromUtf8("h1"),
            ),
        )
        session.value = stateFor(user.copy(textureHash = ByteString.copyFromUtf8("h2")))
        assertEquals(listOf(2, 2), requested)
    }
}
