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

import org.junit.Assert.assertEquals
import org.junit.Test
import se.lublin.mumla.Settings
import se.lublin.mumla.TalkKeyEvent

class TalkKeysTest {

    private class Fixture(
        val toggle: Boolean = false,
        val mode: String = Settings.ARRAY_INPUT_METHOD_PTT,
        val connected: Boolean = true,
    ) {
        val setPtt = ArrayList<Boolean>()
        var toggles = 0
        var talking = false

        fun key(event: TalkKeyEvent) = handleTalkKey(
            event, testSnapshot(togglePtt = toggle, audioInputMethod = mode), connected, talking,
            { pressed -> setPtt.add(pressed); talking = pressed },
            { toggles++; talking = !talking },
        )
    }

    @Test fun holdModeDownAndUp() {
        val f = Fixture()
        f.key(TalkKeyEvent.Down)
        assertEquals(listOf(true), f.setPtt)
        f.key(TalkKeyEvent.Up)
        assertEquals(listOf(true, false), f.setPtt)
    }

    @Test fun toggleModeUpToggles() {
        val f = Fixture(toggle = true)
        f.key(TalkKeyEvent.Down)
        assertEquals(0, f.toggles)
        f.key(TalkKeyEvent.Up)
        assertEquals(1, f.toggles)
        f.key(TalkKeyEvent.Up)
        assertEquals(2, f.toggles)
    }

    @Test fun cancelEndsHeldPressButNotToggle() {
        val hold = Fixture()
        hold.key(TalkKeyEvent.Down)
        hold.key(TalkKeyEvent.Cancel)
        assertEquals(listOf(true, false), hold.setPtt)

        val toggle = Fixture(toggle = true)
        toggle.key(TalkKeyEvent.Cancel)
        assertEquals(0, toggle.toggles)
        assertEquals(0, toggle.setPtt.size)
    }

    @Test fun disconnectedOrVoiceActivityIgnoreKeys() {
        val disconnected = Fixture(connected = false)
        disconnected.key(TalkKeyEvent.Down)
        assertEquals(0, disconnected.setPtt.size)

        val voice = Fixture(mode = Settings.ARRAY_INPUT_METHOD_VOICE)
        voice.key(TalkKeyEvent.Down)
        assertEquals(0, voice.setPtt.size)
    }
}
