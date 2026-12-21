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
import android.app.NotificationManager
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.lublin.humla.client.ClientError
import se.lublin.humla.client.ClientState
import se.lublin.humla.client.emptyConnectTarget
import se.lublin.humla.state.SessionEvent
import se.lublin.humla.state.SessionEventRecord

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MessageNotificationsFeatureTest {

    private val app = RuntimeEnvironment.getApplication()

    private class Fixture {
        val events = MutableSharedFlow<SessionEventRecord>(extraBufferCapacity = 256)
        val state = MutableStateFlow<ClientState>(ClientState.Idle)
        val settings = MutableStateFlow(testSnapshot(chatNotify = true))
        val feature = MessageNotifications(RuntimeEnvironment.getApplication(), events, state, settings)
    }

    @Before fun grant() = shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

    private fun posted() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications

    private fun textRecord() = SessionEventRecord(
        SessionEvent.TextMessageReceived(
            2, "Alice", listOf(0), emptyList(), emptyList(), "hello", 1234L,
        ),
        goldenState(),
    )

    @Test fun postsTextMessagesAndClearsOnConnectionEnd() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.state.value = connectedState()
        f.events.emit(textRecord())
        val shown = posted().single()
        assertEquals("Alice", shown.extras.getString("android.title"))
        assertEquals("hello", shown.extras.getCharSequence("android.text").toString())
        f.state.value = ClientState.Idle
        assertEquals(0, posted().size)
        f.events.emit(textRecord())
        f.feature.clear()
        assertEquals(0, posted().size)
    }

    @Test fun unreadMessagesStackUp() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.state.value = connectedState()
        f.events.emit(textRecord())
        f.events.emit(textRecord())
        assertEquals(2, posted().single().number)
    }

    @Test fun failedStateDismissesTheMessageNotification() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.state.value = connectedState()
        f.events.emit(textRecord())
        f.state.value = ClientState.Failed(
            emptyConnectTarget(), ClientError.Connection("boom", null),
        )
        assertEquals(0, posted().size)
    }

    @Test fun masterSwitchSuppressesPosts() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.settings.value = testSnapshot(chatNotify = false)
        f.events.emit(textRecord())
        assertEquals(0, posted().size)
    }

    @Test fun deniedPermissionPostsNothing() = runFeature { scope ->
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val f = Fixture()
        f.feature.start(scope)
        f.events.emit(textRecord())
        assertEquals(0, posted().size)
    }

    @Test fun reconnectingClearsTheNotification() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.state.value = connectedState()
        f.events.emit(textRecord())
        f.state.value = ClientState.Reconnecting(
            emptyConnectTarget(), 1, 0L,
            ClientError.Connection("gone", null), null,
        )
        assertEquals(0, posted().size)
    }
}
