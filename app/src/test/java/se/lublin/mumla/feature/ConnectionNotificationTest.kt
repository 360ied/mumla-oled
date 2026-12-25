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

import android.app.Notification
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.support.v4.media.session.MediaSessionCompat
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaSession
import se.lublin.humla.client.ClientError
import se.lublin.humla.client.ClientState
import se.lublin.humla.client.emptyConnectTarget
import se.lublin.humla.state.SessionEvent
import se.lublin.humla.state.SessionEventRecord
import se.lublin.humla.state.SessionState
import se.lublin.humla.state.emptySessionState
import se.lublin.mumla.PrefSnapshot
import se.lublin.mumla.R
import se.lublin.mumla.Settings
import se.lublin.mumla.service.NotificationActionReceiver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConnectionNotificationTest {

    private class Fixture(snapshot: PrefSnapshot = testSnapshot()) {
        val state = MutableStateFlow<ClientState>(ClientState.Idle)
        val session = MutableStateFlow(emptySessionState())
        val events = MutableSharedFlow<SessionEventRecord>(extraBufferCapacity = 256)
        val settings = MutableStateFlow(snapshot)
        val actions = ArrayList<String>()
        val feature = ConnectionNotification(
            RuntimeEnvironment.getApplication(), state, session, events, settings,
        ) { actions.add(it) }

        fun current(): Notification = feature.notification.value
    }

    private val actions = ArrayList<String>()

    private fun callback(snapshot: PrefSnapshot = testSnapshot()) =
        ConnectionNotification.MediaSessionCallback({ snapshot }) { actions.add(it) }

    private fun mediaButton(action: Int, keyCode: Int, repeatCount: Int = 0) =
        Intent(Intent.ACTION_MEDIA_BUTTON)
            .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(0, 0, action, keyCode, repeatCount))

    private val mediaKeyMute = ConnectionNotification.ACTION_MEDIA_KEY_MUTE

    private fun mutedSelfIn(channelId: Int?): SessionState {
        val base = goldenState()
        val self = base.server.self!!
        return base.copy(
            server = base.server.copy(
                users = base.server.users.putting(
                    self.session, self.copy(channelId = channelId, selfMuted = true),
                ),
            ),
        )
    }

    private fun contentText(notification: Notification): String =
        notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    @Test fun variantsFollowClientState() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.state.value = ClientState.Connecting(emptyConnectTarget(), 0)
        assertEquals(0, f.current().actions?.size ?: 0)
        f.state.value = connectedState()
        assertEquals(4, f.current().actions.size)
        f.state.value = ClientState.Reconnecting(
            emptyConnectTarget(), 2, 0L,
            ClientError.Connection("boom", null), null,
        )
        assertEquals(
            RuntimeEnvironment.getApplication().getString(R.string.cancel_reconnect),
            f.current().actions.single().title,
        )
    }

    @Test fun connectedTextShowsMutedStatusWithChannelOrWithout() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.session.value = mutedSelfIn(0)
        f.state.value = connectedState()
        assertEquals("Muted • Root", contentText(f.current()))

        f.session.value = mutedSelfIn(null)
        assertEquals("Muted", contentText(f.current()))
    }

    @Test fun notificationActionsTargetTheReceiver() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.state.value = connectedState()
        assertEquals(
            listOf(
                NotificationActionReceiver.ACTION_MUTE,
                NotificationActionReceiver.ACTION_DEAFEN,
                NotificationActionReceiver.ACTION_TOGGLE_OVERLAY,
                NotificationActionReceiver.ACTION_DISCONNECT,
            ),
            f.current().actions.map {
                Shadows.shadowOf(it.actionIntent).savedIntent.action
            },
        )

        f.state.value = ClientState.Reconnecting(
            emptyConnectTarget(), 2, 0L,
            ClientError.Connection("boom", null), null,
        )
        assertEquals(
            NotificationActionReceiver.ACTION_CANCEL_RECONNECT,
            Shadows.shadowOf(f.current().actions.single().actionIntent).savedIntent.action,
        )
    }

    @Test fun overlayIconFollowsTheSetting() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.state.value = connectedState()
        assertEquals(R.drawable.ic_action_overlay_off, f.current().actions[2].getIcon().resId)
        f.settings.value = testSnapshot(overlayShown = true)
        assertEquals(R.drawable.ic_action_overlay_on, f.current().actions[2].getIcon().resId)
    }

    @Test fun permissionDeniedRepostsUnlessSuppressed() = runFeature { scope ->
        val f = Fixture()
        f.feature.start(scope)
        f.state.value = connectedState()
        val denied = SessionEventRecord(
            SessionEvent.PermissionDenied(-1, null, null, null, null, null),
            goldenState(),
        )
        val before = f.current()
        f.events.emit(denied)
        assertNotSame(before, f.current())
        f.feature.suppressNotifications = true
        val suppressed = f.current()
        f.events.emit(denied)
        assertSame(suppressed, f.current())
    }

    @Test
    @Config(shadows = [RecordingMediaSessionShadow::class])
    fun mediaStyleSessionFollowsMuteState() = runFeature { scope ->
        RecordingMediaSessionShadow.last = null
        val f = Fixture(testSnapshot(notificationStyle = Settings.NOTIFICATION_STYLE_MEDIA))
        f.feature.start(scope)
        f.session.value = mutedSelfIn(0)
        f.state.value = connectedState()
        val shadow = RecordingMediaSessionShadow.last!!
        assertEquals(NotificationCompat.CATEGORY_TRANSPORT, f.current().category)
        assertEquals(listOf(true), shadow.activeCalls)
        assertTrue(shadow.callbackSet)
        // androidx forces both flags in MediaSessionImplApi21's constructor, so
        // the value documents the contract rather than our own setFlags call.
        assertEquals(
            MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS,
            shadow.flagCalls.last(),
        )
        val metadata = shadow.lastMetadata!!
        assertEquals("127.0.0.1", metadata.getString(MediaMetadata.METADATA_KEY_TITLE))
        assertEquals("Muted • Root", metadata.getString(MediaMetadata.METADATA_KEY_ARTIST))
        assertEquals("Root", metadata.getString(MediaMetadata.METADATA_KEY_ALBUM))
        assertEquals(
            listOf(
                NotificationActionReceiver.ACTION_MUTE,
                NotificationActionReceiver.ACTION_DEAFEN,
                NotificationActionReceiver.ACTION_TOGGLE_OVERLAY,
                NotificationActionReceiver.ACTION_DISCONNECT,
            ),
            shadow.lastPlaybackState!!.customActions.map { it.action },
        )
        assertEquals(PlaybackState.STATE_PAUSED, shadow.lastPlaybackState!!.state)

        f.session.value = mutedSelfIn(0).let { state ->
            val self = state.server.self!!
            state.copy(
                server = state.server.copy(
                    users = state.server.users.putting(self.session, self.copy(selfMuted = false)),
                ),
            )
        }
        assertEquals(PlaybackState.STATE_PLAYING, shadow.lastPlaybackState!!.state)
    }

    @Test
    @Config(shadows = [RecordingMediaSessionShadow::class])
    fun bigTextStyleCreatesNoMediaSession() = runFeature { scope ->
        RecordingMediaSessionShadow.last = null
        val f = Fixture()
        f.feature.start(scope)
        f.state.value = connectedState()
        assertEquals(NotificationCompat.CATEGORY_SERVICE, f.current().category)
        assertNull(RecordingMediaSessionShadow.last)
    }

    @Test
    @Config(shadows = [RecordingMediaSessionShadow::class])
    fun switchingToBigTextReleasesTheMediaSession() = runFeature { scope ->
        RecordingMediaSessionShadow.last = null
        val f = Fixture(testSnapshot(notificationStyle = Settings.NOTIFICATION_STYLE_MEDIA))
        f.feature.start(scope)
        f.state.value = connectedState()
        val shadow = RecordingMediaSessionShadow.last!!
        assertFalse(shadow.released)

        f.settings.value = f.settings.value.copy(
            notificationStyle = Settings.NOTIFICATION_STYLE_BIGTEXT,
        )
        assertTrue(shadow.released)
        assertEquals(listOf(true, false), shadow.activeCalls)
        assertEquals(NotificationCompat.CATEGORY_SERVICE, f.current().category)
    }

    @Test fun actionIconsFollowState() {
        assertEquals(R.drawable.ic_action_microphone, ConnectionNotification.muteIcon(false))
        assertEquals(R.drawable.ic_action_microphone_muted, ConnectionNotification.muteIcon(true))
        assertEquals(R.drawable.ic_action_audio, ConnectionNotification.deafenIcon(false))
        assertEquals(R.drawable.ic_action_audio_muted, ConnectionNotification.deafenIcon(true))
        assertEquals(R.drawable.ic_action_overlay_off, ConnectionNotification.overlayIcon(false))
        assertEquals(R.drawable.ic_action_overlay_on, ConnectionNotification.overlayIcon(true))
    }

    @Test fun muteToggleKeyCodes() {
        for (key in listOf(
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_HEADSETHOOK,
        )) {
            assertTrue(ConnectionNotification.isMuteToggleKeyCode(key))
        }
        for (key in listOf(
            KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_UNKNOWN,
        )) {
            assertFalse(ConnectionNotification.isMuteToggleKeyCode(key))
        }
    }

    @Test fun playAndPauseToggleMute() {
        callback().onPlay()
        callback().onPause()
        assertEquals(listOf(mediaKeyMute, mediaKeyMute), actions)
    }

    @Test fun toggleKeyDownTogglesAndConsumes() {
        val cb = callback()
        for (key in listOf(
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_HEADSETHOOK,
        )) {
            assertTrue(cb.onMediaButtonEvent(mediaButton(KeyEvent.ACTION_DOWN, key)))
        }
        assertEquals(4, actions.size)
    }

    @Test fun keyUpAndAutoRepeatAreConsumedWithoutToggle() {
        val cb = callback()
        assertTrue(cb.onMediaButtonEvent(mediaButton(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertTrue(cb.onMediaButtonEvent(mediaButton(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 1)))
        assertTrue(actions.isEmpty())
    }

    @Test fun pttBoundKeysAreConsumedWithoutToggle() {
        for (key in listOf(
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_HEADSETHOOK,
        )) {
            val snapshot = testSnapshot().copy(talkKey = key)
            assertTrue(callback(snapshot).onMediaButtonEvent(mediaButton(KeyEvent.ACTION_DOWN, key)))
        }
        assertTrue(actions.isEmpty())
    }

    @Test fun pttBoundToAnotherKeyLeavesMediaToggleAlone() {
        val snapshot = testSnapshot().copy(talkKey = KeyEvent.KEYCODE_VOLUME_UP)
        assertTrue(
            callback(snapshot).onMediaButtonEvent(mediaButton(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)),
        )
        assertEquals(listOf(mediaKeyMute), actions)
    }

    @Test fun unrelatedOrMissingKeysFallThrough() {
        val cb = callback()
        assertFalse(cb.onMediaButtonEvent(mediaButton(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)))
        assertFalse(cb.onMediaButtonEvent(null))
        assertFalse(cb.onMediaButtonEvent(Intent(Intent.ACTION_MEDIA_BUTTON)))
        assertTrue(actions.isEmpty())
    }

    @Test fun disabledMediaKeysAreInert() {
        val off = testSnapshot(mediaKeyMute = false)
        callback(off).onPlay()
        callback(off).onPause()
        assertFalse(
            callback(off).onMediaButtonEvent(mediaButton(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)),
        )
        val offPtt = off.copy(talkKey = KeyEvent.KEYCODE_MEDIA_PAUSE)
        assertFalse(
            callback(offPtt).onMediaButtonEvent(mediaButton(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)),
        )
        assertTrue(actions.isEmpty())
    }

    @Test fun customActionsPassThroughAndUnknownOnesAreIgnored() {
        val cb = callback()
        val expected = listOf(
            NotificationActionReceiver.ACTION_MUTE,
            NotificationActionReceiver.ACTION_DEAFEN,
            NotificationActionReceiver.ACTION_TOGGLE_OVERLAY,
            NotificationActionReceiver.ACTION_DISCONNECT,
        )
        for (action in expected) cb.onCustomAction(action, null)
        cb.onCustomAction("se.lublin.mumla.action.BOGUS", null)
        assertEquals(expected, actions)
    }

    @Test fun actionConstantsAreDistinct() {
        val all = listOf(
            NotificationActionReceiver.ACTION_DISCONNECT,
            NotificationActionReceiver.ACTION_MUTE,
            NotificationActionReceiver.ACTION_DEAFEN,
            NotificationActionReceiver.ACTION_TOGGLE_OVERLAY,
            NotificationActionReceiver.ACTION_CANCEL_RECONNECT,
            ConnectionNotification.ACTION_MEDIA_KEY_MUTE,
        )
        assertEquals(all.size, all.toSet().size)
    }
}

/**
 * Records what the feature programs onto the framework media session.
 * Robolectric's built-in [ShadowMediaSession] only stubs the constructor, so
 * this replaces it while keeping that stub inherited.
 */
@Implements(MediaSession::class)
class RecordingMediaSessionShadow : ShadowMediaSession() {
    val flagCalls = ArrayList<Int>()
    val activeCalls = ArrayList<Boolean>()
    var lastMetadata: MediaMetadata? = null
    var lastPlaybackState: PlaybackState? = null
    var callbackSet = false
    var released = false

    private fun record() {
        last = this
    }

    @Implementation
    fun setFlags(flags: Int) {
        record()
        flagCalls.add(flags)
    }

    @Implementation
    fun setCallback(callback: MediaSession.Callback?, handler: android.os.Handler?) {
        record()
        if (callback != null) callbackSet = true
    }

    @Implementation
    fun setMetadata(metadata: MediaMetadata?) {
        record()
        lastMetadata = metadata
    }

    @Implementation
    fun setPlaybackState(state: PlaybackState?) {
        record()
        lastPlaybackState = state
    }

    @Implementation
    fun setActive(active: Boolean) {
        record()
        activeCalls.add(active)
    }

    @Implementation
    fun release() {
        record()
        released = true
    }

    companion object {
        var last: RecordingMediaSessionShadow? = null
    }
}
