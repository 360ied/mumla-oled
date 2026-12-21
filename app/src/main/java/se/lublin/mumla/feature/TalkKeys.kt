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

import se.lublin.mumla.PrefSnapshot
import se.lublin.mumla.isPushToTalk
import se.lublin.mumla.TalkKeyEvent

/**
 * One talk-key gesture from a screen, the on-screen PTT button, or the hot
 * corner. Keys act only while connected in push-to-talk mode.
 */
fun handleTalkKey(
    event: TalkKeyEvent,
    snap: PrefSnapshot,
    connected: Boolean,
    talking: Boolean,
    setPtt: (Boolean) -> Unit,
    togglePtt: () -> Unit,
) {
    if (!connected || !snap.isPushToTalk()) return
    val toggleMode = snap.togglePtt
    when (event) {
        TalkKeyEvent.Down -> if (!toggleMode && !talking) setPtt(true)
        TalkKeyEvent.Up -> if (toggleMode) togglePtt() else if (talking) setPtt(false)
        // A cancel always ends a held press (leaving or rotating the screen
        // mid-press), but changes nothing in toggle mode.
        TalkKeyEvent.Cancel -> if (!toggleMode && talking) setPtt(false)
    }
}
