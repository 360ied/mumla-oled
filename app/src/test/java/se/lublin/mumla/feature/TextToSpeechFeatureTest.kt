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

import android.speech.tts.TextToSpeech
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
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
        ) { warnings.add(it) }

        fun engine(): TextToSpeech = ShadowTextToSpeech.getLastTextToSpeechInstance()

        fun spoken(): List<String> = shadowOf(engine()).spokenTextList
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
        f.feature.speak("Muted")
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
