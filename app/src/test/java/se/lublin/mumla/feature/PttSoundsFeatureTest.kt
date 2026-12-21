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

import android.media.SoundPool
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.lublin.humla.client.ClientState
import se.lublin.humla.route.AppliedRoute
import se.lublin.humla.route.RouteState
import se.lublin.humla.route.StreamProfile
import se.lublin.humla.voice.TalkActivity
import se.lublin.mumla.R
import se.lublin.mumla.Settings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PttSoundsFeatureTest {

    private class Fixture(pttSound: Boolean = true, mode: String = Settings.ARRAY_INPUT_METHOD_PTT) {
        val state = MutableStateFlow<ClientState>(ClientState.Idle)
        val talk = MutableStateFlow(TalkActivity.initial())
        val route = MutableStateFlow<RouteState>(RouteState.Idle)
        val settings = MutableStateFlow(testSnapshot(pttSound = pttSound, audioInputMethod = mode))
        val feature = PttSoundsFeature(RuntimeEnvironment.getApplication(), state, talk, route, settings)

        /** Connects and marks both cues loaded. */
        fun connect() {
            state.value = connectedState()
            val shadow = shadowOf(pool())
            shadow.notifyResourceLoaded(R.raw.ptt_on, true)
            shadow.notifyResourceLoaded(R.raw.ptt_off, true)
        }

        fun pool(): SoundPool {
            val field = PttSoundsFeature::class.java.getDeclaredField("pool")
            field.isAccessible = true
            return field.get(feature) as SoundPool
        }

        fun played(resId: Int) = shadowOf(pool()).getResourcePlaybacks(resId).size

        fun setTalking(value: Boolean) {
            talk.value = TalkActivity(value, persistentMapOf())
        }
    }

    @Test fun activationAndDeactivationCues() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.connect()
        f.setTalking(true)
        f.setTalking(false)
        assertEquals(1, f.played(R.raw.ptt_on))
        assertEquals(1, f.played(R.raw.ptt_off))
    }

    @Test fun duplicatesAndDisabledSettingPlayNothing() = runFeature { scope ->
        val f = Fixture(pttSound = false)
        f.feature.start(scope)
        f.connect()
        f.setTalking(true)
        f.setTalking(true)
        assertEquals(0, f.played(R.raw.ptt_on))
    }

    @Test fun voiceActivityModePlaysNothing() = runFeature { scope ->
        val f = Fixture(mode = Settings.ARRAY_INPUT_METHOD_VOICE)
        f.feature.start(scope)
        f.connect()
        f.setTalking(true)
        assertEquals(0, f.played(R.raw.ptt_on))
    }

    @Test fun idleResetsTheLastTalkingLatch() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        val latch = PttSoundsFeature::class.java.getDeclaredField("lastTalking")
        latch.isAccessible = true
        f.connect()
        f.setTalking(true)
        assertTrue(latch.getBoolean(f.feature))
        f.state.value = ClientState.Idle
        assertFalse(latch.getBoolean(f.feature))
    }

    @Test fun routeChangeReloadsTheSoundPool() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.connect()
        val before = f.pool()
        f.route.value = RouteState.Ready(AppliedRoute.MEDIA, StreamProfile.MEDIA)
        assertNotSame(before, f.pool())
    }
}
