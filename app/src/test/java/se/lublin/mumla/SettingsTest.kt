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
import androidx.datastore.preferences.core.longPreferencesKey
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

    @Test fun everyLegacyKeyReadsAndWritesItsLiteralName() {
        val expected = PrefSnapshot(
            audioInputMethod = Settings.ARRAY_INPUT_METHOD_CONTINUOUS,
            vadThreshold = 50,
            talkKey = KeyEvent.KEYCODE_VOLUME_UP,
            hotCorner = Settings.ARRAY_HOT_CORNER_BOTTOM_RIGHT,
            hidePtt = true,
            togglePtt = true,
            inputQuality = "16000",
            inputBitrate = 32000,
            inputVolume = 80,
            chatNotify = false,
            allowTalkBroadcast = false,
            notificationStyle = Settings.NOTIFICATION_STYLE_MEDIA,
            mediaKeyMute = false,
            mediaKeyMuteTts = false,
            useTts = false,
            ttsEngine = "com.example.tts",
            shortTtsMessages = false,
            ttsJoinLeave = true,
            theme = Settings.DEFAULT_THEME_SYSTEM,
            language = "de",
            pttButtonHeight = 72,
            certificateId = 1234L,
            defaultUsername = "alice",
            forceTcp = true,
            muted = true,
            deafened = true,
            firstRun = false,
            audioPerPacket = "4",
            halfDuplex = true,
            handsetMode = true,
            bluetoothHeadset = true,
            speakerCallMode = false,
            pttSound = true,
            adaptiveLeveler = false,
            stayAwake = false,
            showUserCount = true,
            startUpInPinnedMode = true,
            overlayShown = true,
            overlayHiddenInChannels = true,
            overlayPlacement = Settings.OVERLAY_PLACEMENT_TOP_LEFT,
            overlayPosX = 11,
            overlayPosY = 22,
        )
        val seeded = repository(
            stringPreferencesKey("audioInputMethod") to expected.audioInputMethod,
            intPreferencesKey("vadThreshold") to expected.vadThreshold,
            intPreferencesKey("talkKey") to expected.talkKey,
            stringPreferencesKey("hotCorner") to expected.hotCorner,
            booleanPreferencesKey("hidePtt") to expected.hidePtt,
            booleanPreferencesKey("togglePtt") to expected.togglePtt,
            stringPreferencesKey("input_quality") to expected.inputQuality,
            intPreferencesKey("input_bitrate") to expected.inputBitrate,
            intPreferencesKey("inputVolume") to expected.inputVolume,
            booleanPreferencesKey("chatNotify") to expected.chatNotify,
            booleanPreferencesKey("allowTalkBroadcast") to expected.allowTalkBroadcast,
            stringPreferencesKey("notification_style") to expected.notificationStyle,
            booleanPreferencesKey("mediaKeyMute") to expected.mediaKeyMute,
            booleanPreferencesKey("mediaKeyMuteTts") to expected.mediaKeyMuteTts,
            booleanPreferencesKey("useTts") to expected.useTts,
            stringPreferencesKey("ttsEngine") to "com.example.tts",
            booleanPreferencesKey("shortTtsMessages") to expected.shortTtsMessages,
            booleanPreferencesKey("ttsJoinLeave") to expected.ttsJoinLeave,
            stringPreferencesKey("theme") to expected.theme,
            stringPreferencesKey("language") to expected.language,
            intPreferencesKey("pttButtonHeight") to expected.pttButtonHeight,
            longPreferencesKey("certificateId") to expected.certificateId,
            stringPreferencesKey("defaultUsername") to expected.defaultUsername,
            booleanPreferencesKey("forceTcp") to expected.forceTcp,
            booleanPreferencesKey("muted") to expected.muted,
            booleanPreferencesKey("deafened") to expected.deafened,
            booleanPreferencesKey("firstRun") to expected.firstRun,
            stringPreferencesKey("audio_per_packet") to expected.audioPerPacket,
            booleanPreferencesKey("half_duplex") to expected.halfDuplex,
            booleanPreferencesKey("handset_mode") to expected.handsetMode,
            booleanPreferencesKey("bluetooth_headset") to expected.bluetoothHeadset,
            booleanPreferencesKey("speaker_call_mode") to expected.speakerCallMode,
            booleanPreferencesKey("ptt_sound") to expected.pttSound,
            booleanPreferencesKey("adaptive_leveler") to expected.adaptiveLeveler,
            booleanPreferencesKey("stay_awake") to expected.stayAwake,
            booleanPreferencesKey("show_user_count") to expected.showUserCount,
            booleanPreferencesKey("startUpInPinnedMode") to expected.startUpInPinnedMode,
            booleanPreferencesKey("overlay_shown") to expected.overlayShown,
            booleanPreferencesKey("overlay_hidden_in_channels") to expected.overlayHiddenInChannels,
            stringPreferencesKey("overlay_placement") to expected.overlayPlacement,
            intPreferencesKey("overlay_hud_pos_x") to 11,
            intPreferencesKey("overlay_hud_pos_y") to 22,
        )
        assertEquals(expected, seeded.current)

        val legacyKeys = setOf(
            "audioInputMethod", "vadThreshold", "talkKey", "hotCorner", "hidePtt",
            "togglePtt", "input_quality", "input_bitrate", "inputVolume", "chatNotify",
            "allowTalkBroadcast", "notification_style", "mediaKeyMute", "mediaKeyMuteTts",
            "useTts", "ttsEngine", "shortTtsMessages", "ttsJoinLeave", "theme", "language", "pttButtonHeight",
            "certificateId", "defaultUsername", "forceTcp", "muted", "deafened", "firstRun",
            "audio_per_packet", "half_duplex", "handset_mode", "bluetooth_headset", "speaker_call_mode",
            "ptt_sound", "adaptive_leveler", "stay_awake", "show_user_count",
            "startUpInPinnedMode", "overlay_shown", "overlay_hidden_in_channels", "overlay_placement",
            "overlay_hud_pos_x", "overlay_hud_pos_y",
        )
        val written = repository()
        written.edit { expected }
        assertEquals(legacyKeys, stored(written).asMap().keys.map { it.name }.toSet())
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
