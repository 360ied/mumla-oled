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
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import se.lublin.mumla.Settings

private val Indigo = Color(0xFF3949AB)
private val Navy = Color(0xFF001B2B)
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
    surfaceContainerHigh = Color(0xFF121212),
    surfaceContainerHighest = Color(0xFF1A1A1A),
)

/** The app's colors: light, dark, or black (the default) from the theme setting. */
@Composable
fun MumlaTheme(theme: String, content: @Composable () -> Unit) {
    val scheme = when (theme) {
        "forceLight" -> Light
        "forceDark" -> Dark
        Settings.DEFAULT_THEME_SYSTEM -> if (isSystemInDarkTheme()) Dark else Light
        else -> Oled
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
