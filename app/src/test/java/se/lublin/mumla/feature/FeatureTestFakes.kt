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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import se.lublin.humla.client.ClientState
import se.lublin.humla.client.emptyConnectTarget
import se.lublin.mumla.PrefSnapshot
import se.lublin.mumla.Settings

/** A PrefSnapshot with today's defaults; tests override only what they drive. */
fun testSnapshot(
    audioInputMethod: String = Settings.ARRAY_INPUT_METHOD_PTT,
    hotCorner: String = Settings.ARRAY_HOT_CORNER_NONE,
    togglePtt: Boolean = false,
    chatNotify: Boolean = true,
    allowTalkBroadcast: Boolean = true,
    notificationStyle: String = Settings.NOTIFICATION_STYLE_BIGTEXT,
    mediaKeyMute: Boolean = true,
    mediaKeyMuteTts: Boolean = true,
    useTts: Boolean = true,
    ttsEngine: String? = null,
    shortTtsMessages: Boolean = true,
    certificateId: Long = -1L,
    forceTcp: Boolean = false,
    handsetMode: Boolean = false,
    bluetoothHeadset: Boolean = false,
    pttSound: Boolean = true,
    overlayShown: Boolean = false,
    overlayPlacement: String = Settings.OVERLAY_PLACEMENT_TOP_LEFT,
): PrefSnapshot = PrefSnapshot(
    audioInputMethod = audioInputMethod,
    vadThreshold = 35,
    talkKey = -1,
    hotCorner = hotCorner,
    hidePtt = false,
    togglePtt = togglePtt,
    inputQuality = Settings.DEFAULT_RATE,
    inputBitrate = Settings.DEFAULT_INPUT_QUALITY,
    inputVolume = Settings.DEFAULT_AMPLITUDE_BOOST,
    chatNotify = chatNotify,
    allowTalkBroadcast = allowTalkBroadcast,
    notificationStyle = notificationStyle,
    mediaKeyMute = mediaKeyMute,
    mediaKeyMuteTts = mediaKeyMuteTts,
    useTts = useTts,
    ttsEngine = ttsEngine,
    shortTtsMessages = shortTtsMessages,
    theme = Settings.DEFAULT_THEME,
    language = Settings.DEFAULT_LANGUAGE,
    pttButtonHeight = 60,
    certificateId = certificateId,
    defaultUsername = "",
    forceTcp = forceTcp,
    muted = false,
    deafened = false,
    firstRun = false,
    audioPerPacket = "2",
    halfDuplex = false,
    handsetMode = handsetMode,
    bluetoothHeadset = bluetoothHeadset,
    pttSound = pttSound,
    adaptiveLeveler = true,
    stayAwake = false,
    showUserCount = false,
    startUpInPinnedMode = false,
    overlayShown = overlayShown,
    overlayPlacement = overlayPlacement,
    overlayPosX = null,
    overlayPosY = null,
)

/** A Connected client state whose Session is never dereferenced by features. */
fun connectedState(): ClientState.Connected =
    ClientState.Connected(emptyConnectTarget())

/** Runs a feature on a test main dispatcher and cancels its child scope. */
@OptIn(ExperimentalCoroutinesApi::class)
fun runFeature(block: suspend (CoroutineScope) -> Unit) {
    Dispatchers.setMain(UnconfinedTestDispatcher())
    try {
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                block(scope)
            } finally {
                scope.cancel()
            }
        }
    } finally {
        Dispatchers.resetMain()
    }
}
