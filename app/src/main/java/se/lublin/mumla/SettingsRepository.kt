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

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import se.lublin.humla.Constants

/**
 * Every app setting, with its default. Absent keys read as the default, so
 * changing a default here changes it for everyone who never set the value.
 */
data class PrefSnapshot(
    val audioInputMethod: String = Settings.ARRAY_INPUT_METHOD_VOICE,
    val vadThreshold: Int = 35,
    val talkKey: Int = Settings.DEFAULT_PUSH_KEY,
    val hotCorner: String = Settings.ARRAY_HOT_CORNER_NONE,
    val hidePtt: Boolean = false,
    val togglePtt: Boolean = false,
    val inputQuality: String = "48000",
    val inputBitrate: Int = 40000,
    val inputVolume: Int = 100,
    val chatNotify: Boolean = true,
    val allowTalkBroadcast: Boolean = true,
    val notificationStyle: String = Settings.NOTIFICATION_STYLE_BIGTEXT,
    val mediaKeyMute: Boolean = true,
    val mediaKeyMuteTts: Boolean = true,
    val useTts: Boolean = true,
    /** Engine package, or null for the system default. */
    val ttsEngine: String? = null,
    val shortTtsMessages: Boolean = true,
    val ttsJoinLeave: Boolean = false,
    val theme: String = Settings.DEFAULT_THEME,
    val language: String = Settings.DEFAULT_LANGUAGE,
    val pttButtonHeight: Int = Settings.DEFAULT_PTT_BUTTON_HEIGHT,
    /** Database id of the client certificate, or -1 for none. */
    val certificateId: Long = Settings.NO_CERTIFICATE,
    // The old XML default was locale-dependent; this fallback is not.
    val defaultUsername: String = "Mumla_User",
    val forceTcp: Boolean = false,
    val muted: Boolean = false,
    val deafened: Boolean = false,
    val firstRun: Boolean = true,
    val audioPerPacket: String = Constants.DEFAULT_FRAMES_PER_PACKET.toString(),
    val halfDuplex: Boolean = false,
    val handsetMode: Boolean = false,
    val bluetoothHeadset: Boolean = false,
    /** Off plays the phone speaker as media, without echo cancellation. */
    val speakerCallMode: Boolean = true,
    val pttSound: Boolean = false,
    val adaptiveLeveler: Boolean = true,
    val stayAwake: Boolean = true,
    val showUserCount: Boolean = false,
    val startUpInPinnedMode: Boolean = false,
    val overlayShown: Boolean = false,
    val overlayHiddenInChannels: Boolean = false,
    val overlayPlacement: String = Settings.OVERLAY_PLACEMENT_FLOATING,
    /** The floating overlay's saved position; null until first dragged. */
    val overlayPosX: Int? = null,
    val overlayPosY: Int? = null,
)

/** The raw value and its typed view are always published together. */
data class SettingsState(
    val preferences: Preferences,
    val snapshot: PrefSnapshot,
)

/**
 * The app's settings over a Preferences DataStore. The key names match the
 * legacy SharedPreferences, which the container migrates at first start.
 *
 * The in-memory [state] is seeded by the container's startup read; reads
 * never block. [edit] changes it at once and one writer persists the latest
 * whole value.
 */
class SettingsRepository(
    private val store: DataStore<Preferences>,
    scope: CoroutineScope,
    initial: Preferences,
) {
    private val _state = MutableStateFlow(SettingsState(initial, initial.toSnapshot()))
    val state: StateFlow<SettingsState> = _state.asStateFlow()

    /** The current settings; the caller's next line sees its own edit. */
    val current: PrefSnapshot get() = _state.value.snapshot

    // Conflated signal: racing edits coalesce, and the writer always persists
    // the latest whole raw value, so store and memory converge.
    private val writes = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            var retries = 0
            for (signal in writes) {
                try {
                    store.updateData { _state.value.preferences }
                    retries = 0
                } catch (e: Exception) {
                    // Retry a few times so a transient disk failure does not
                    // leave memory and disk apart until the next edit.
                    if (retries < MAX_WRITE_RETRIES) {
                        retries++
                        Log.w(TAG, "Settings write failed; retry $retries", e)
                        writes.trySend(Unit)
                    } else {
                        retries = 0
                        Log.w(TAG, "Settings write failed; waiting for the next update", e)
                    }
                }
            }
        }
    }

    /** Applies `block` to the current settings; only changed keys are written. */
    fun edit(block: (PrefSnapshot) -> PrefSnapshot) {
        _state.update { current ->
            val next = current.preferences.toMutablePreferences()
            next.writeChanges(current.snapshot, block(current.snapshot))
            val preferences: Preferences = next.toPreferences()
            SettingsState(preferences, preferences.toSnapshot())
        }
        writes.trySend(Unit)
    }

    private object Keys {
        val AUDIO_INPUT_METHOD = stringPreferencesKey("audioInputMethod")
        val VAD_THRESHOLD = intPreferencesKey("vadThreshold")
        val TALK_KEY = intPreferencesKey("talkKey")
        val HOT_CORNER = stringPreferencesKey("hotCorner")
        val HIDE_PTT = booleanPreferencesKey("hidePtt")
        val TOGGLE_PTT = booleanPreferencesKey("togglePtt")
        val INPUT_QUALITY = stringPreferencesKey("input_quality")
        val INPUT_BITRATE = intPreferencesKey("input_bitrate")
        val INPUT_VOLUME = intPreferencesKey("inputVolume")
        val CHAT_NOTIFY = booleanPreferencesKey("chatNotify")
        val ALLOW_TALK_BROADCAST = booleanPreferencesKey("allowTalkBroadcast")
        val NOTIFICATION_STYLE = stringPreferencesKey("notification_style")
        val MEDIA_KEY_MUTE = booleanPreferencesKey("mediaKeyMute")
        val MEDIA_KEY_MUTE_TTS = booleanPreferencesKey("mediaKeyMuteTts")
        val USE_TTS = booleanPreferencesKey("useTts")
        val TTS_ENGINE = stringPreferencesKey("ttsEngine")
        val SHORT_TTS_MESSAGES = booleanPreferencesKey("shortTtsMessages")
        val TTS_JOIN_LEAVE = booleanPreferencesKey("ttsJoinLeave")
        val THEME = stringPreferencesKey("theme")
        val LANGUAGE = stringPreferencesKey("language")
        val PTT_BUTTON_HEIGHT = intPreferencesKey("pttButtonHeight")
        val CERTIFICATE_ID = longPreferencesKey("certificateId")
        val DEFAULT_USERNAME = stringPreferencesKey("defaultUsername")
        val FORCE_TCP = booleanPreferencesKey("forceTcp")
        val MUTED = booleanPreferencesKey("muted")
        val DEAFENED = booleanPreferencesKey("deafened")
        val FIRST_RUN = booleanPreferencesKey("firstRun")
        val AUDIO_PER_PACKET = stringPreferencesKey("audio_per_packet")
        val HALF_DUPLEX = booleanPreferencesKey("half_duplex")
        val HANDSET_MODE = booleanPreferencesKey("handset_mode")
        val BLUETOOTH_HEADSET = booleanPreferencesKey("bluetooth_headset")
        val SPEAKER_CALL_MODE = booleanPreferencesKey("speaker_call_mode")
        val PTT_SOUND = booleanPreferencesKey("ptt_sound")
        val ADAPTIVE_LEVELER = booleanPreferencesKey("adaptive_leveler")
        val STAY_AWAKE = booleanPreferencesKey("stay_awake")
        val SHOW_USER_COUNT = booleanPreferencesKey("show_user_count")
        val START_UP_IN_PINNED_MODE = booleanPreferencesKey("startUpInPinnedMode")
        val OVERLAY_SHOWN = booleanPreferencesKey("overlay_shown")
        val OVERLAY_HIDDEN_IN_CHANNELS = booleanPreferencesKey("overlay_hidden_in_channels")
        val OVERLAY_PLACEMENT = stringPreferencesKey("overlay_placement")
        val OVERLAY_POS_X = intPreferencesKey("overlay_hud_pos_x")
        val OVERLAY_POS_Y = intPreferencesKey("overlay_hud_pos_y")
    }

    companion object {
        private const val TAG = "SettingsRepository"
        private const val MAX_WRITE_RETRIES = 3
        private val DEFAULTS = PrefSnapshot()

        internal fun Preferences.toSnapshot(): PrefSnapshot = PrefSnapshot(
            audioInputMethod = this[Keys.AUDIO_INPUT_METHOD] ?: DEFAULTS.audioInputMethod,
            vadThreshold = this[Keys.VAD_THRESHOLD] ?: DEFAULTS.vadThreshold,
            talkKey = this[Keys.TALK_KEY] ?: DEFAULTS.talkKey,
            hotCorner = this[Keys.HOT_CORNER] ?: DEFAULTS.hotCorner,
            hidePtt = this[Keys.HIDE_PTT] ?: DEFAULTS.hidePtt,
            togglePtt = this[Keys.TOGGLE_PTT] ?: DEFAULTS.togglePtt,
            inputQuality = this[Keys.INPUT_QUALITY] ?: DEFAULTS.inputQuality,
            inputBitrate = this[Keys.INPUT_BITRATE] ?: DEFAULTS.inputBitrate,
            inputVolume = this[Keys.INPUT_VOLUME] ?: DEFAULTS.inputVolume,
            chatNotify = this[Keys.CHAT_NOTIFY] ?: DEFAULTS.chatNotify,
            allowTalkBroadcast = this[Keys.ALLOW_TALK_BROADCAST] ?: DEFAULTS.allowTalkBroadcast,
            notificationStyle = this[Keys.NOTIFICATION_STYLE] ?: DEFAULTS.notificationStyle,
            mediaKeyMute = this[Keys.MEDIA_KEY_MUTE] ?: DEFAULTS.mediaKeyMute,
            mediaKeyMuteTts = this[Keys.MEDIA_KEY_MUTE_TTS] ?: DEFAULTS.mediaKeyMuteTts,
            useTts = this[Keys.USE_TTS] ?: DEFAULTS.useTts,
            // "" (the old system-default entry) reads as null too.
            ttsEngine = this[Keys.TTS_ENGINE]?.ifEmpty { null },
            shortTtsMessages = this[Keys.SHORT_TTS_MESSAGES] ?: DEFAULTS.shortTtsMessages,
            ttsJoinLeave = this[Keys.TTS_JOIN_LEAVE] ?: DEFAULTS.ttsJoinLeave,
            theme = this[Keys.THEME] ?: DEFAULTS.theme,
            language = this[Keys.LANGUAGE] ?: DEFAULTS.language,
            pttButtonHeight = this[Keys.PTT_BUTTON_HEIGHT] ?: DEFAULTS.pttButtonHeight,
            certificateId = this[Keys.CERTIFICATE_ID] ?: DEFAULTS.certificateId,
            defaultUsername = this[Keys.DEFAULT_USERNAME] ?: DEFAULTS.defaultUsername,
            forceTcp = this[Keys.FORCE_TCP] ?: DEFAULTS.forceTcp,
            muted = this[Keys.MUTED] ?: DEFAULTS.muted,
            deafened = this[Keys.DEAFENED] ?: DEFAULTS.deafened,
            firstRun = this[Keys.FIRST_RUN] ?: DEFAULTS.firstRun,
            audioPerPacket = this[Keys.AUDIO_PER_PACKET] ?: DEFAULTS.audioPerPacket,
            halfDuplex = this[Keys.HALF_DUPLEX] ?: DEFAULTS.halfDuplex,
            handsetMode = this[Keys.HANDSET_MODE] ?: DEFAULTS.handsetMode,
            bluetoothHeadset = this[Keys.BLUETOOTH_HEADSET] ?: DEFAULTS.bluetoothHeadset,
            speakerCallMode = this[Keys.SPEAKER_CALL_MODE] ?: DEFAULTS.speakerCallMode,
            pttSound = this[Keys.PTT_SOUND] ?: DEFAULTS.pttSound,
            adaptiveLeveler = this[Keys.ADAPTIVE_LEVELER] ?: DEFAULTS.adaptiveLeveler,
            stayAwake = this[Keys.STAY_AWAKE] ?: DEFAULTS.stayAwake,
            showUserCount = this[Keys.SHOW_USER_COUNT] ?: DEFAULTS.showUserCount,
            startUpInPinnedMode = this[Keys.START_UP_IN_PINNED_MODE] ?: DEFAULTS.startUpInPinnedMode,
            overlayShown = this[Keys.OVERLAY_SHOWN] ?: DEFAULTS.overlayShown,
            overlayHiddenInChannels = this[Keys.OVERLAY_HIDDEN_IN_CHANNELS] ?: DEFAULTS.overlayHiddenInChannels,
            overlayPlacement = this[Keys.OVERLAY_PLACEMENT] ?: DEFAULTS.overlayPlacement,
            overlayPosX = this[Keys.OVERLAY_POS_X],
            overlayPosY = this[Keys.OVERLAY_POS_Y],
        )

        private fun MutablePreferences.writeChanges(old: PrefSnapshot, new: PrefSnapshot) {
            fun <T : Any> put(key: Preferences.Key<T>, from: T?, to: T?) {
                if (from == to) return
                if (to == null) remove(key) else this[key] = to
            }
            put(Keys.AUDIO_INPUT_METHOD, old.audioInputMethod, new.audioInputMethod)
            put(Keys.VAD_THRESHOLD, old.vadThreshold, new.vadThreshold)
            put(Keys.TALK_KEY, old.talkKey, new.talkKey)
            put(Keys.HOT_CORNER, old.hotCorner, new.hotCorner)
            put(Keys.HIDE_PTT, old.hidePtt, new.hidePtt)
            put(Keys.TOGGLE_PTT, old.togglePtt, new.togglePtt)
            put(Keys.INPUT_QUALITY, old.inputQuality, new.inputQuality)
            put(Keys.INPUT_BITRATE, old.inputBitrate, new.inputBitrate)
            put(Keys.INPUT_VOLUME, old.inputVolume, new.inputVolume)
            put(Keys.CHAT_NOTIFY, old.chatNotify, new.chatNotify)
            put(Keys.ALLOW_TALK_BROADCAST, old.allowTalkBroadcast, new.allowTalkBroadcast)
            put(Keys.NOTIFICATION_STYLE, old.notificationStyle, new.notificationStyle)
            put(Keys.MEDIA_KEY_MUTE, old.mediaKeyMute, new.mediaKeyMute)
            put(Keys.MEDIA_KEY_MUTE_TTS, old.mediaKeyMuteTts, new.mediaKeyMuteTts)
            put(Keys.USE_TTS, old.useTts, new.useTts)
            put(Keys.TTS_ENGINE, old.ttsEngine, new.ttsEngine?.ifEmpty { null })
            put(Keys.SHORT_TTS_MESSAGES, old.shortTtsMessages, new.shortTtsMessages)
            put(Keys.TTS_JOIN_LEAVE, old.ttsJoinLeave, new.ttsJoinLeave)
            put(Keys.THEME, old.theme, new.theme)
            put(Keys.LANGUAGE, old.language, new.language)
            put(Keys.PTT_BUTTON_HEIGHT, old.pttButtonHeight, new.pttButtonHeight)
            put(Keys.CERTIFICATE_ID, old.certificateId, new.certificateId)
            put(Keys.DEFAULT_USERNAME, old.defaultUsername, new.defaultUsername)
            put(Keys.FORCE_TCP, old.forceTcp, new.forceTcp)
            put(Keys.MUTED, old.muted, new.muted)
            put(Keys.DEAFENED, old.deafened, new.deafened)
            put(Keys.FIRST_RUN, old.firstRun, new.firstRun)
            put(Keys.AUDIO_PER_PACKET, old.audioPerPacket, new.audioPerPacket)
            put(Keys.HALF_DUPLEX, old.halfDuplex, new.halfDuplex)
            put(Keys.HANDSET_MODE, old.handsetMode, new.handsetMode)
            put(Keys.BLUETOOTH_HEADSET, old.bluetoothHeadset, new.bluetoothHeadset)
            put(Keys.SPEAKER_CALL_MODE, old.speakerCallMode, new.speakerCallMode)
            put(Keys.PTT_SOUND, old.pttSound, new.pttSound)
            put(Keys.ADAPTIVE_LEVELER, old.adaptiveLeveler, new.adaptiveLeveler)
            put(Keys.STAY_AWAKE, old.stayAwake, new.stayAwake)
            put(Keys.SHOW_USER_COUNT, old.showUserCount, new.showUserCount)
            put(Keys.START_UP_IN_PINNED_MODE, old.startUpInPinnedMode, new.startUpInPinnedMode)
            put(Keys.OVERLAY_SHOWN, old.overlayShown, new.overlayShown)
            put(Keys.OVERLAY_HIDDEN_IN_CHANNELS, old.overlayHiddenInChannels, new.overlayHiddenInChannels)
            put(Keys.OVERLAY_PLACEMENT, old.overlayPlacement, new.overlayPlacement)
            put(Keys.OVERLAY_POS_X, old.overlayPosX, new.overlayPosX)
            put(Keys.OVERLAY_POS_Y, old.overlayPosY, new.overlayPosY)
        }
    }
}
