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

import android.content.Intent
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.lublin.humla.client.ClientState
import se.lublin.mumla.Settings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TalkBroadcastFeatureTest {

    private val app = RuntimeEnvironment.getApplication()

    private class Fixture(
        allowed: Boolean = true,
        mode: String = Settings.ARRAY_INPUT_METHOD_PTT,
    ) {
        val state = MutableStateFlow<ClientState>(ClientState.Idle)
        val settings = MutableStateFlow(testSnapshot(allowTalkBroadcast = allowed, audioInputMethod = mode))
        val setPtt = ArrayList<Boolean>()
        var toggles = 0
        val feature = TalkBroadcastFeature(
            RuntimeEnvironment.getApplication(), state, settings,
            { setPtt.add(it) },
            { toggles++ },
        )

        fun start(scope: kotlinx.coroutines.CoroutineScope) {
            feature.start(scope)
            state.value = connectedState()
        }
    }

    private fun send(intent: Intent) {
        app.sendBroadcast(intent)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun send(status: String?) {
        val intent = Intent(TalkBroadcastFeature.BROADCAST_TALK)
        if (status != null) intent.putExtra(TalkBroadcastFeature.EXTRA_TALK_STATUS, status)
        send(intent)
    }

    private fun registered() = shadowOf(app).registeredReceivers
        .count { it.intentFilter.hasAction(TalkBroadcastFeature.BROADCAST_TALK) }

    @Test fun unknownStatusIsIgnored() = runFeature { scope ->
        val f = Fixture()
        f.start(scope)
        send("bogus")
        assertTrue(f.setPtt.isEmpty())
        assertEquals(0, f.toggles)
    }

    @Test fun onOffAndMissingStatusToggle() = runFeature { scope ->
        val f = Fixture()
        f.start(scope)
        send(TalkBroadcastFeature.TALK_STATUS_ON)
        send(TalkBroadcastFeature.TALK_STATUS_OFF)
        send(null as String?)
        assertEquals(listOf(true, false), f.setPtt)
        assertEquals(1, f.toggles)
    }

    @Test fun toggleInvertsCurrentState() = runFeature { scope ->
        val f = Fixture()
        f.start(scope)
        send(TalkBroadcastFeature.TALK_STATUS_TOGGLE)
        assertEquals(1, f.toggles)
    }

    @Test fun voiceActivityAndOptOutNeverRegister() = runFeature { scope ->
        val voice = Fixture(mode = Settings.ARRAY_INPUT_METHOD_VOICE)
        voice.start(scope)
        assertEquals(0, registered())
        send(TalkBroadcastFeature.TALK_STATUS_ON)
        assertTrue(voice.setPtt.isEmpty())

        val optOut = Fixture(allowed = false)
        optOut.start(scope)
        assertEquals(0, registered())
    }

    @Test fun disconnectUnregistersTheReceiver() = runFeature { scope ->
        val f = Fixture()
        f.start(scope)
        assertEquals(1, registered())
        f.state.value = ClientState.Idle
        assertEquals(0, registered())
    }
}
