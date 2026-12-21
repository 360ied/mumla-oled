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

package se.lublin.mumla.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import se.lublin.mumla.Settings

private val Indigo = Color(0xFF3949AB)
private val IndigoPressed = Color(0xFF212B64)
private val Navy = Color(0xFF001B2B)
private val NavyPressed = Color(0xFF002B45)
private val Link = Color(0xFF0093EB)

private val Light = lightColorScheme(
    primary = Indigo,
    onPrimary = Color.White,
    primaryContainer = Indigo,
    onPrimaryContainer = Color.White,
)

private val Dark = darkColorScheme(
    primary = Link,
    onPrimary = Color.White,
    primaryContainer = Navy,
    onPrimaryContainer = Color(0xFFDDDDDD),
)

private val Oled = Dark.copy(
    primaryContainer = Color.Black,
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceBright = Color(0xFF161616),
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color.Black,
    surfaceContainer = Color.Black,
    surfaceContainerHigh = Color.Black,
    surfaceContainerHighest = Color.Black,
)

/**
 * The old XML theme's hand-picked chrome: the card background, the colored
 * drawer, and the PTT button's idle and held colors. Material 3 has no slot
 * for these, and its `primary` is the link accent, not the old primary.
 */
class MumlaChrome(
    val card: Color,
    val drawer: Color,
    val drawerContent: Color,
    val ptt: Color,
    val pttPressed: Color,
    val pttContent: Color,
    val actionMode: Color,
    val menu: Color,
    val menuBorder: Color?,
)

private val LightChrome = MumlaChrome(
    card = Color.White,
    drawer = Indigo,
    drawerContent = Color.White,
    ptt = Indigo,
    pttPressed = IndigoPressed,
    pttContent = Color.White,
    actionMode = Color(0xFF212121),
    menu = Light.surfaceContainer,
    menuBorder = null,
)

private val DarkChrome = MumlaChrome(
    card = Color(0xFF202020),
    drawer = Navy,
    drawerContent = Color(0xFFDDDDDD),
    ptt = Navy,
    pttPressed = NavyPressed,
    pttContent = Color(0xFFDDDDDD),
    actionMode = Color(0xFF212121),
    menu = Dark.surfaceContainer,
    menuBorder = null,
)

private val OledChrome = MumlaChrome(
    card = Color.Black,
    drawer = Color.Black,
    drawerContent = Color(0xFFDDDDDD),
    ptt = Color.Black,
    pttPressed = Color(0xFF222222),
    pttContent = Color(0xFFDDDDDD),
    actionMode = Color.Black,
    // Black like every other OLED surface; a shadow cannot show on black,
    // so the thin edge separates the menu instead.
    menu = Color.Black,
    menuBorder = Color(0xFF333333),
)

val LocalMumlaChrome = staticCompositionLocalOf { LightChrome }

/** The app's colors: light, dark, or black (the default) from the theme setting. */
@Composable
fun MumlaTheme(theme: String, content: @Composable () -> Unit) {
    val (scheme, chrome) = when (theme) {
        "forceLight" -> Light to LightChrome
        "forceDark" -> Dark to DarkChrome
        Settings.DEFAULT_THEME_SYSTEM ->
            if (isSystemInDarkTheme()) Dark to DarkChrome else Light to LightChrome
        else -> Oled to OledChrome
    }
    CompositionLocalProvider(LocalMumlaChrome provides chrome) {
        MaterialTheme(colorScheme = scheme) {
            // Plain text defaults to a TextView's 14sp with no letter spacing,
            // not Material's 16sp bodyLarge; components still set their own.
            ProvideTextStyle(TextStyle(fontSize = 14.sp), content)
        }
    }
}
