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

package se.lublin.mumla

import android.view.Gravity
import android.view.KeyEvent
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTest {

    private fun repository(vararg seed: Preferences.Pair<*>): SettingsRepository {
        val store = TestDataStores.create()
        runBlocking { store.updateData { it.toMutablePreferences().apply { putAll(*seed) } } }
        return TestSettings.repository(store)
    }

    private fun stored(repository: SettingsRepository) = repository.state.value.preferences

    @Test fun absentKeysReadAsTheDefaults() {
        assertEquals(PrefSnapshot(), repository().current)
        assertEquals(Settings.NOTIFICATION_STYLE_BIGTEXT, PrefSnapshot().notificationStyle)
        assertTrue(PrefSnapshot().mediaKeyMute)
        assertEquals(Settings.NO_CERTIFICATE, PrefSnapshot().certificateId)
    }

    @Test fun startupReadLoadsStoredValues() {
        val repository = repository(
            booleanPreferencesKey("overlay_shown") to true,
            intPreferencesKey("talkKey") to KeyEvent.KEYCODE_VOLUME_UP,
        )
        assertTrue(repository.current.overlayShown)
        assertEquals(KeyEvent.KEYCODE_VOLUME_UP, repository.current.talkKey)
    }

    @Test fun anEmptyTtsEngineReadsAsTheSystemDefault() {
        val repository = repository(stringPreferencesKey("ttsEngine") to "")
        assertNull(repository.current.ttsEngine)
        repository.edit { it.copy(ttsEngine = "com.example.tts") }
        assertEquals("com.example.tts", repository.current.ttsEngine)
        repository.edit { it.copy(ttsEngine = Settings.TTS_ENGINE_SYSTEM_DEFAULT) }
        assertNull(repository.current.ttsEngine)
        assertNull(stored(repository)[stringPreferencesKey("ttsEngine")])
    }

    @Test fun editIsReadYourWritesAndWritesOnlyChangedKeys() {
        val repository = repository()
        repository.edit { it.copy(overlayShown = true, overlayPosX = 7, overlayPosY = 9) }
        assertTrue(repository.current.overlayShown)
        assertEquals(7, repository.current.overlayPosX)
        assertEquals(
            setOf("overlay_shown", "overlay_hud_pos_x", "overlay_hud_pos_y"),
            stored(repository).asMap().keys.map { it.name }.toSet(),
        )
        repository.edit { it.copy(overlayPosX = null) }
        assertNull(stored(repository)[intPreferencesKey("overlay_hud_pos_x")])
    }

    @Test fun pttKeyBindingIgnoresUnboundAndUnknownKeys() {
        assertTrue(Settings.isPttKeyBound(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_UP))
        assertFalse(Settings.isPttKeyBound(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN))
        assertFalse(Settings.isPttKeyBound(Settings.DEFAULT_PUSH_KEY, Settings.DEFAULT_PUSH_KEY))
        assertFalse(Settings.isPttKeyBound(KeyEvent.KEYCODE_UNKNOWN, KeyEvent.KEYCODE_UNKNOWN))
    }

    @Test fun overlayPlacementsPinToTheirCorner() {
        val corners = mapOf(
            Settings.OVERLAY_PLACEMENT_TOP_LEFT to (Gravity.TOP or Gravity.LEFT),
            Settings.OVERLAY_PLACEMENT_TOP_RIGHT to (Gravity.TOP or Gravity.RIGHT),
            Settings.OVERLAY_PLACEMENT_BOTTOM_LEFT to (Gravity.BOTTOM or Gravity.LEFT),
            Settings.OVERLAY_PLACEMENT_BOTTOM_RIGHT to (Gravity.BOTTOM or Gravity.RIGHT),
        )
        for ((placement, gravity) in corners) {
            assertTrue(Settings.isPinnedPlacement(placement))
            assertEquals(gravity, Settings.gravityForPlacement(placement))
        }
        for (floating in listOf(Settings.OVERLAY_PLACEMENT_FLOATING, "corrupted", "")) {
            assertFalse(Settings.isPinnedPlacement(floating))
            assertEquals(Gravity.TOP or Gravity.LEFT, Settings.gravityForPlacement(floating))
        }
    }

    @Test fun hotCornerGravityIsZeroWhenOffOrUnknown() {
        assertEquals(0, PrefSnapshot().hotCornerGravity())
        assertEquals(0, PrefSnapshot(hotCorner = "corrupted").hotCornerGravity())
        assertEquals(
            Gravity.RIGHT or Gravity.BOTTOM,
            PrefSnapshot(hotCorner = Settings.ARRAY_HOT_CORNER_BOTTOM_RIGHT).hotCornerGravity(),
        )
    }

    @Test fun onlyTheMediaStyleTurnsOffBigText() {
        assertTrue(PrefSnapshot().bigTextNotifications())
        assertTrue(PrefSnapshot(notificationStyle = "").bigTextNotifications())
        assertFalse(PrefSnapshot(notificationStyle = Settings.NOTIFICATION_STYLE_MEDIA).bigTextNotifications())
    }

    @Test
    fun writerConvergesStoreToLatestInMemoryValue() = runBlocking(Dispatchers.IO) {
        val store = TestDataStores.create()
        val repository = TestSettings.repository(store)
        repeat(20) { index -> repository.edit { it.copy(chatNotify = index % 2 == 0) } }
        awaitStored(store, stored(repository))
    }

    /** Fails exactly one write, then delegates; pins the bounded retry. */
    private class FailOnceStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> {
        var failures = 0
        override val data: Flow<Preferences> get() = delegate.data

        override suspend fun updateData(
            transform: suspend (Preferences) -> Preferences,
        ): Preferences {
            if (failures == 0) {
                failures++
                throw IOException("transient disk failure")
            }
            return delegate.updateData(transform)
        }
    }

    @Test
    fun writerRetriesAFailedWriteWithoutANewSettingChange() = runBlocking(Dispatchers.IO) {
        val store = FailOnceStore(TestDataStores.create())
        val repository = TestSettings.repository(store)
        repository.edit { it.copy(chatNotify = false) }
        awaitStored(store, stored(repository))
        assertEquals(1, store.failures)
    }

    private suspend fun awaitStored(store: DataStore<Preferences>, expected: Preferences) {
        val deadline = System.currentTimeMillis() + 5_000
        var stored = store.data.first()
        while (stored != expected && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
            stored = store.data.first()
        }
        assertEquals(expected, stored)
    }
}
