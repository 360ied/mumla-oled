/*
 * Copyright (C) 2014 Andrew Comminos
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

package se.lublin.mumla

import android.view.Gravity
import android.view.KeyEvent

/** Stored setting values and the rules over them; the settings live in [PrefSnapshot]. */
object Settings {
    /** Voice activity transmits depending on the amplitude of user input. */
    const val ARRAY_INPUT_METHOD_VOICE = "voiceActivity"
    /** Push to talk transmits on command. */
    const val ARRAY_INPUT_METHOD_PTT = "ptt"
    /** Continuous transmits always. */
    const val ARRAY_INPUT_METHOD_CONTINUOUS = "continuous"

    const val DEFAULT_PUSH_KEY = -1

    const val ARRAY_HOT_CORNER_NONE = "none"
    const val ARRAY_HOT_CORNER_TOP_LEFT = "topLeft"
    const val ARRAY_HOT_CORNER_BOTTOM_LEFT = "bottomLeft"
    const val ARRAY_HOT_CORNER_TOP_RIGHT = "topRight"
    const val ARRAY_HOT_CORNER_BOTTOM_RIGHT = "bottomRight"

    const val NOTIFICATION_STYLE_BIGTEXT = "bigtext"
    const val NOTIFICATION_STYLE_MEDIA = "media"

    /** The "System default" entry of the TTS engine list. */
    const val TTS_ENGINE_SYSTEM_DEFAULT = ""

    const val DEFAULT_THEME = "forceBlack"
    /** Theme value selecting follow-system night mode. */
    const val DEFAULT_THEME_SYSTEM = "system"
    const val DEFAULT_LANGUAGE = "system"

    const val DEFAULT_PTT_BUTTON_HEIGHT = 50
    const val MIN_PTT_BUTTON_HEIGHT = 40
    const val MAX_PTT_BUTTON_HEIGHT = 400

    /** No client certificate selected. */
    const val NO_CERTIFICATE = -1L

    const val OVERLAY_PLACEMENT_FLOATING = "floating"
    const val OVERLAY_PLACEMENT_TOP_LEFT = "topLeft"
    const val OVERLAY_PLACEMENT_TOP_RIGHT = "topRight"
    const val OVERLAY_PLACEMENT_BOTTOM_LEFT = "bottomLeft"
    const val OVERLAY_PLACEMENT_BOTTOM_RIGHT = "bottomRight"

    /**
     * Whether a key event matches the push-to-talk key. An unbound key (-1)
     * and KEYCODE_UNKNOWN (0, the legacy reset value) never match.
     */
    @JvmStatic
    fun isPttKeyBound(pttKey: Int, keyCode: Int): Boolean =
        pttKey > KeyEvent.KEYCODE_UNKNOWN && keyCode == pttKey

    /** Every placement but floating pins the overlay to a corner. */
    @JvmStatic
    fun isPinnedPlacement(placement: String): Boolean = placementGravity(placement) != null

    /** The pinned corner's gravity; floating (and unknown) sits top-left. */
    @JvmStatic
    fun gravityForPlacement(placement: String): Int = placementGravity(placement) ?: (Gravity.TOP or Gravity.LEFT)

    private fun placementGravity(placement: String): Int? = when (placement) {
        OVERLAY_PLACEMENT_TOP_LEFT -> Gravity.TOP or Gravity.LEFT
        OVERLAY_PLACEMENT_TOP_RIGHT -> Gravity.TOP or Gravity.RIGHT
        OVERLAY_PLACEMENT_BOTTOM_LEFT -> Gravity.BOTTOM or Gravity.LEFT
        OVERLAY_PLACEMENT_BOTTOM_RIGHT -> Gravity.BOTTOM or Gravity.RIGHT
        else -> null
    }
}

fun PrefSnapshot.isPushToTalk(): Boolean = audioInputMethod == Settings.ARRAY_INPUT_METHOD_PTT

/** The hot corner's gravity, or 0 when it is off (or the value is unknown). */
fun PrefSnapshot.hotCornerGravity(): Int = when (hotCorner) {
    Settings.ARRAY_HOT_CORNER_BOTTOM_LEFT -> Gravity.LEFT or Gravity.BOTTOM
    Settings.ARRAY_HOT_CORNER_BOTTOM_RIGHT -> Gravity.RIGHT or Gravity.BOTTOM
    Settings.ARRAY_HOT_CORNER_TOP_LEFT -> Gravity.LEFT or Gravity.TOP
    Settings.ARRAY_HOT_CORNER_TOP_RIGHT -> Gravity.RIGHT or Gravity.TOP
    else -> 0
}

/** Big-text unless the media style is picked; unknown values get the default. */
fun PrefSnapshot.bigTextNotifications(): Boolean = notificationStyle != Settings.NOTIFICATION_STYLE_MEDIA

