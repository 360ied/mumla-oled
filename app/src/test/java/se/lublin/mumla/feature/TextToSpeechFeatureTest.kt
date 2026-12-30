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

import android.os.Looper
import android.speech.tts.TextToSpeech
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTextToSpeech
import se.lublin.humla.client.ClientError
import se.lublin.humla.client.ClientState
import se.lublin.humla.client.emptyConnectTarget
import se.lublin.humla.state.SessionEvent
import se.lublin.humla.state.SessionEventRecord
import se.lublin.humla.state.emptySessionState

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TextToSpeechFeatureTest {

    private class Fixture {
        val events = MutableSharedFlow<SessionEventRecord>(extraBufferCapacity = 256)
        val state = MutableStateFlow<ClientState>(ClientState.Idle)
        val session = MutableStateFlow(emptySessionState())
        val settings = MutableStateFlow(testSnapshot(useTts = true))
        val warnings = ArrayList<String>()
        val feature = TextToSpeechFeature(
            RuntimeEnvironment.getApplication(), events, state, session, settings,
            ChatEventFormatter(RuntimeEnvironment.getApplication()),
        ) { warnings.add(it) }

        fun engine(): TextToSpeech = ShadowTextToSpeech.getLastTextToSpeechInstance()

        /** Lines handed to the engine so far; the shadow finishes a line when the looper runs. */
        fun handed(): List<String> = shadowOf(engine()).spokenTextList.toList()

        fun spoken(): List<String> {
            shadowOf(Looper.getMainLooper()).idle()
            return handed()
        }
    }

    @After fun resetEngines() = ShadowTextToSpeech.reset()

    private fun textRecord(message: String) = SessionEventRecord(
        SessionEvent.TextMessageReceived(
            2, "Alice", emptyList(), emptyList(), emptyList(), message, 0L,
        ),
        goldenState(),
    )

    @Test fun speaksReceivedTextAndDirectLines() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.session.value = goldenState()
        f.state.value = ClientState.Connecting(emptyConnectTarget(), 0)
        f.events.emit(textRecord("hello"))
        f.feature.speakMute("Muted")
        assertEquals(2, f.spoken().size)
        assertTrue(f.spoken()[0].contains("hello"))
    }

    @Test fun bareLinksAreSpokenAsTheirHost() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.session.value = goldenState()
        f.state.value = ClientState.Connecting(emptyConnectTarget(), 0)
        f.events.emit(textRecord("<a href=\"https://example.com/x\">https://example.com/x</a>"))
        assertTrue(f.spoken().single().contains("(Link to example.com)"))
    }

    @Test fun deafenedSelfIsSilent() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.state.value = ClientState.Connecting(emptyConnectTarget(), 0)
        f.events.emit(textRecord("hello"))
        // sessionState is still empty: no self user, so speech is skipped.
        assertTrue(f.spoken().isEmpty())
    }

    @Test fun longMessagesAreNotSpoken() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.session.value = goldenState()
        f.state.value = ClientState.Connecting(emptyConnectTarget(), 0)
        f.events.emit(textRecord("x".repeat(300)))
        assertTrue(f.spoken().isEmpty())
    }

    private suspend fun Fixture.emitJoinsAndLeaves() {
        state.value = ClientState.Connecting(emptyConnectTarget(), 0)
        for (event in listOf(
            SessionEvent.UserJoinedServer(2, "Alice"),
            SessionEvent.UserLeft(2, "Alice", null, null, null, false),
            SessionEvent.UserMoved(2, 1, 0, 2),
            SessionEvent.UserMoved(2, 0, 1, 2),
            // Not spoken: a move between other channels, and a mute.
            SessionEvent.UserMoved(4, 1, 2, 4),
            SessionEvent.UserSelfMuteChanged(2, "Alice", true, false),
        )) {
            events.emit(SessionEventRecord(event, goldenState()))
        }
    }

    @Test fun joinsAndLeavesAreSpokenAsPlainText() = runFeature { scope ->
        val f = Fixture()
        f.settings.value = testSnapshot(ttsJoinLeave = true)
        f.feature.start(scope)
        f.session.value = goldenState()
        f.emitJoinsAndLeaves()
        assertEquals(
            listOf("Alice connected.", "Alice disconnected.", "Alice entered channel.", "Alice moved to Away."),
            f.spoken(),
        )
    }

    @Test fun joinsAndLeavesAreSilentByDefault() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.session.value = goldenState()
        f.emitJoinsAndLeaves()
        assertTrue(f.spoken().isEmpty())
    }

    @Test fun joinsAndLeavesAreSilentWhileDeafened() = runFeature { scope ->
        val f = Fixture()
        f.settings.value = testSnapshot(ttsJoinLeave = true)
        f.feature.start(scope)
        val server = goldenState().server
        val self = server.users.getValue(1).copy(selfDeafened = true)
        f.session.value = goldenState().copy(server = server.copy(users = server.users.putting(1, self)))
        f.emitJoinsAndLeaves()
        assertTrue(f.spoken().isEmpty())
    }

    private suspend fun connectedWithBacklog(scope: CoroutineScope) = Fixture().also { f ->
        f.settings.value = testSnapshot(ttsJoinLeave = true)
        f.feature.start(scope)
        f.session.value = goldenState()
        f.state.value = ClientState.Connecting(emptyConnectTarget(), 0)
        for (name in listOf("Bob", "Carol", "Dave")) {
            f.events.emit(SessionEventRecord(SessionEvent.UserJoinedServer(9, name), goldenState()))
        }
        assertEquals(listOf("Bob connected."), f.handed())
    }

    @Test fun theLatestMuteSkipsTheLine() = runFeature { scope ->
        val f = connectedWithBacklog(scope)
        f.feature.speakMute("Muted")
        f.feature.speakMute("Unmuted")
        assertEquals(
            listOf("Bob connected.", "Unmuted", "Carol connected.", "Dave connected."),
            f.spoken(),
        )
    }

    @Test fun muteDoesNotReplaceAWaitingConnectionLine() = runFeature { scope ->
        val f = connectedWithBacklog(scope)
        val target = emptyConnectTarget()
        f.state.value = ClientState.Reconnecting(target, 0, 0L, ClientError.Connection("lost", null), null)
        f.feature.speakMute("Muted")
        assertEquals(
            listOf("Bob connected.", "Disconnected: lost", "Muted"),
            f.spoken(),
        )
    }

    @Test fun disconnectingDropsTheBacklog() = runFeature { scope ->
        val f = connectedWithBacklog(scope)
        f.session.value = emptySessionState()
        assertEquals(listOf("Bob connected."), f.spoken())
    }

    @Test fun turningAnnouncementsOffDropsWaitingJoins() = runFeature { scope ->
        val f = connectedWithBacklog(scope)
        f.events.emit(textRecord("hello"))
        f.settings.value = testSnapshot(ttsJoinLeave = false)
        assertEquals(2, f.spoken().size)
        assertTrue(f.spoken()[1].contains("hello"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aLostCallbackDoesNotSilenceLaterLines() = runFeature { scope ->
        val f = connectedWithBacklog(scope)
        // The looper never runs, so the engine never reports Bob's line done;
        // the unbound test engine says it is not speaking.
        TestScope().testScheduler.advanceTimeBy(TextToSpeechFeature.ENGINE_CHECK_MS + 1)
        assertEquals(listOf("Bob connected.", "Carol connected."), f.handed())
    }

    @Test fun aQuickReconnectDoesNotReviveTheBacklog() = runFeature { scope ->
        val f = connectedWithBacklog(scope)
        f.session.value = emptySessionState()
        f.state.value = ClientState.Reconnecting(
            emptyConnectTarget(), 0, 0L, ClientError.Connection("lost", null), null,
        )
        f.session.value = goldenState()
        assertEquals(listOf("Bob connected.", "Disconnected: lost"), f.spoken())
    }

    @Test fun messagesMissedWhileDeafenedStayUnspoken() = runFeature { scope ->
        val f = connectedWithBacklog(scope)
        val server = goldenState().server
        val self = server.users.getValue(1).copy(selfDeafened = true)
        f.session.value = goldenState().copy(server = server.copy(users = server.users.putting(1, self)))
        f.events.emit(textRecord("hello"))
        f.session.value = goldenState()
        assertEquals(listOf("Bob connected.", "Carol connected.", "Dave connected."), f.spoken())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun anEngineChangeMovesOnToTheNextLine() = runFeature { scope ->
        val f = connectedWithBacklog(scope)
        f.settings.value = testSnapshot(ttsJoinLeave = true, ttsEngine = "other")
        TestScope().testScheduler.advanceTimeBy(TextToSpeechFeature.ENGINE_CHECK_MS + 1)
        assertEquals(listOf("Carol connected."), f.handed())
        assertEquals(listOf("Carol connected.", "Dave connected."), f.spoken())
    }

    @Test fun engineFailureReachesTheChatLog() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.state.value = ClientState.Connecting(emptyConnectTarget(), 0)
        shadowOf(f.engine()).onInitListener.onInit(TextToSpeech.ERROR)
        assertEquals(1, f.warnings.size)
    }

    @Test fun masterSwitchShutsTheEngineDown() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.state.value = ClientState.Connecting(emptyConnectTarget(), 0)
        val engine = f.engine()
        f.settings.value = testSnapshot(useTts = false)
        assertTrue(shadowOf(engine).isShutdown)
    }

    @Test fun engineChangeRebuildsTheEngine() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.state.value = ClientState.Connecting(emptyConnectTarget(), 0)
        val engine = f.engine()
        f.settings.value = testSnapshot(useTts = true, ttsEngine = "other")
        assertTrue(shadowOf(engine).isShutdown)
        assertNotSame(engine, f.engine())
    }
}
