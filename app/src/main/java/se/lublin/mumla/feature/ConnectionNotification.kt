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

package se.lublin.mumla.feature

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import androidx.media.app.NotificationCompat.MediaStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import se.lublin.humla.Constants
import se.lublin.humla.client.ClientState
import se.lublin.humla.client.ReconnectPolicy
import se.lublin.humla.state.SessionEvent
import se.lublin.humla.state.SessionEventRecord
import se.lublin.humla.state.SessionState
import se.lublin.mumla.PrefSnapshot
import se.lublin.mumla.bigTextNotifications
import se.lublin.mumla.R
import se.lublin.mumla.Settings
import se.lublin.mumla.app.MumlaActivity
import se.lublin.mumla.service.NotificationActionReceiver

/**
 * The foreground connection notification and, in the media style, its media
 * session. [ConnectionService][se.lublin.mumla.service.ConnectionService]
 * posts every new [notification]; buttons and media keys go to [onAction].
 */
class ConnectionNotification(
    private val context: Context,
    private val clientState: StateFlow<ClientState>,
    private val sessionState: StateFlow<SessionState>,
    private val events: SharedFlow<SessionEventRecord>,
    private val settings: StateFlow<PrefSnapshot>,
    private val overlayShown: () -> Boolean,
    private val onAction: (String) -> Unit,
) {
    private var mediaSession: MediaSessionCompat? = null
    private var channelCreated = false

    private val _notification = MutableStateFlow(connecting(context.getString(R.string.app_name), "", 0))
    val notification: StateFlow<Notification> = _notification.asStateFlow()

    /** Set while the main screen shows: a permission denial then does not re-post. */
    var suppressNotifications = false

    fun start(scope: CoroutineScope) {
        scope.launch {
            combine(clientState, sessionState, settings) { state, _, _ -> state }
                .collect { refresh(it) }
        }
        scope.launch {
            events.collect { record ->
                if (record.event is SessionEvent.PermissionDenied && !suppressNotifications) {
                    refresh(clientState.value)
                }
            }
        }
    }

    private fun refresh(state: ClientState) {
        when (state) {
            is ClientState.Idle, is ClientState.Failed -> hide()
            is ClientState.Connecting -> {
                val endpoint = state.target.server
                _notification.value = connecting(
                    serverName(endpoint.name, endpoint.host), endpoint.host, port(endpoint.port),
                )
            }
            is ClientState.Connected -> {
                val endpoint = state.target.server
                _notification.value = connected(
                    serverName(endpoint.name, endpoint.host), "${endpoint.host}:${port(endpoint.port)}",
                )
            }
            is ClientState.Reconnecting -> {
                val endpoint = state.target.server
                _notification.value = reconnecting(
                    serverName(endpoint.name, endpoint.host),
                    state.lastError.displayMessage(),
                    state.attempt,
                    ReconnectPolicy.delayForAttempts(state.attempt) / 1000,
                    "${endpoint.host}:${port(endpoint.port)}",
                )
            }
        }
    }

    private fun connecting(serverName: String, host: String, port: Int): Notification {
        mediaSession?.isActive = false
        val text = context.getString(R.string.connecting_to_server, host)
        return build(
            title = serverName,
            text = text,
            subText = context.getString(R.string.mumlaConnecting),
            bigText = text + if (port > 0) ":$port" else "",
        )
    }

    private fun connected(serverName: String, hostInfo: String): Notification {
        val server = sessionState.value.server
        val self = server.self
        val channelName = self?.channelId?.let { server.channels[it]?.name }
        val muted = self?.selfMuted ?: false
        val deafened = self?.selfDeafened ?: false
        val overlay = overlayShown()
        val status = context.getString(
            when {
                muted && deafened -> R.string.status_notify_muted_and_deafened
                muted -> R.string.status_notify_muted
                deafened -> R.string.status_notify_deafened
                else -> R.string.connected
            },
        ).removeSuffix(".").removeSuffix("。")
        val text = if (channelName.isNullOrEmpty()) status else "$status • $channelName"
        val channel = if (channelName.isNullOrEmpty()) context.getString(R.string.channel) else channelName
        if (!settings.value.bigTextNotifications()) {
            updateMediaSession(serverName, text, channel, muted, deafened, overlay)
        }
        return build(
            title = serverName,
            text = text,
            subText = context.getString(R.string.connected),
            bigText = context.getString(R.string.notification_connected_expanded, channel, status, hostInfo),
            session = mediaSession,
        ) {
            addAction(muteIcon(muted), R.string.mute, NotificationActionReceiver.ACTION_MUTE, 1)
            addAction(deafenIcon(deafened), R.string.deafen, NotificationActionReceiver.ACTION_DEAFEN, 2)
            addAction(overlayIcon(overlay), R.string.overlay, NotificationActionReceiver.ACTION_TOGGLE_OVERLAY, 3)
            addAction(R.drawable.ic_action_delete_dark, R.string.disconnect, NotificationActionReceiver.ACTION_DISCONNECT, 5)
        }
    }

    private fun reconnecting(
        serverName: String,
        error: String?,
        attempt: Int,
        delaySec: Int,
        hostInfo: String,
    ): Notification {
        mediaSession?.isActive = false
        val cause = error ?: context.getString(R.string.mumlaDisconnected)
        return build(
            title = context.getString(R.string.notification_reconnecting_title, serverName),
            text = cause,
            subText = when {
                attempt > 0 && delaySec > 0 ->
                    context.getString(R.string.notification_reconnect_attempt_delay, attempt, delaySec)
                attempt > 0 -> context.getString(R.string.notification_reconnect_attempt, attempt)
                else -> context.getString(R.string.reconnect)
            },
            bigText = context.getString(
                R.string.notification_reconnect_expanded, cause,
                maxOf(attempt, 1), maxOf(delaySec, 1), hostInfo,
            ),
        ) {
            addAction(
                R.drawable.ic_action_delete_dark, R.string.cancel_reconnect,
                NotificationActionReceiver.ACTION_CANCEL_RECONNECT, 4,
            )
        }
    }

    private fun hide() {
        releaseMediaSession()
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    private fun build(
        title: String,
        text: String,
        subText: String,
        bigText: String,
        session: MediaSessionCompat? = null,
        actions: NotificationCompat.Builder.() -> Unit = {},
    ): Notification {
        val media = !settings.value.bigTextNotifications()
        if (!media) releaseMediaSession()
        if (!channelCreated) {
            context.getSystemService(NotificationManager::class.java)?.let { manager ->
                manager.deleteNotificationChannel(LEGACY_CHANNEL_ID)
                val channel = NotificationChannel(
                    CHANNEL_ID, context.getString(R.string.connected),
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
                channel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                manager.createNotificationChannel(channel)
                channelCreated = true
            }
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(title.ifEmpty { context.getString(R.string.app_name) })
            .setContentText(if (media) bigText else text)
            .setSubText(subText)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(
                if (media) NotificationCompat.CATEGORY_TRANSPORT else NotificationCompat.CATEGORY_SERVICE,
            )
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(
                PendingIntent.getActivity(
                    context, 0,
                    Intent(context, MumlaActivity::class.java)
                        .putExtra(MumlaActivity.EXTRA_SHOW_CHANNELS, true),
                    // FLAG_CANCEL_CURRENT ensures that the extra always gets sent.
                    PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        if (media && session != null) {
            builder.setStyle(
                MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2),
            )
        } else {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
        }
        builder.actions()
        return builder.build()
    }

    private fun NotificationCompat.Builder.addAction(icon: Int, label: Int, action: String, requestCode: Int) {
        // Explicit broadcast: the actions work with or without a service.
        val intent = Intent(context, NotificationActionReceiver::class.java).setAction(action)
        addAction(
            icon, context.getString(label),
            PendingIntent.getBroadcast(
                context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
    }

    private fun updateMediaSession(
        serverName: String,
        text: String,
        channel: String,
        muted: Boolean,
        deafened: Boolean,
        overlay: Boolean,
    ) {
        val session = mediaSession ?: MediaSessionCompat(context, "MumlaMediaSession").also {
            it.setFlags(
                MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS,
            )
            it.setCallback(MediaSessionCallback({ settings.value }, onAction))
            mediaSession = it
        }
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, serverName)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, text)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, channel)
                .build(),
        )
        fun custom(action: String, label: Int, icon: Int) =
            PlaybackStateCompat.CustomAction.Builder(action, context.getString(label), icon).build()
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or
                        PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE,
                )
                .addCustomAction(custom(NotificationActionReceiver.ACTION_MUTE, R.string.mute, muteIcon(muted)))
                .addCustomAction(custom(NotificationActionReceiver.ACTION_DEAFEN, R.string.deafen, deafenIcon(deafened)))
                .addCustomAction(
                    custom(NotificationActionReceiver.ACTION_TOGGLE_OVERLAY, R.string.overlay, overlayIcon(overlay)),
                )
                .addCustomAction(
                    custom(NotificationActionReceiver.ACTION_DISCONNECT, R.string.disconnect, R.drawable.ic_action_delete_dark),
                )
                .setState(
                    if (muted) PlaybackStateCompat.STATE_PAUSED else PlaybackStateCompat.STATE_PLAYING,
                    PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1.0f,
                )
                .build(),
        )
        session.isActive = true
    }

    private fun releaseMediaSession() {
        val session = mediaSession ?: return
        mediaSession = null
        session.isActive = false
        session.release()
    }

    /**
     * Media-session callback for the media notification style. Play, pause,
     * play/pause, and headset-hook all toggle self-mute; a key bound as the
     * push-to-talk key is consumed silently so the activity's PTT path keeps
     * precedence.
     *
     * Note: with two-way Bluetooth (SCO) headsets, hook/pause presses made
     * while the SCO link is still coming up after joining are consumed by the
     * telephony stack and never arrive here as media keys.
     */
    class MediaSessionCallback(
        private val settings: () -> PrefSnapshot,
        private val onAction: (String) -> Unit,
    ) : MediaSessionCompat.Callback() {
        override fun onCustomAction(action: String?, extras: Bundle?) {
            when (action) {
                NotificationActionReceiver.ACTION_DISCONNECT,
                NotificationActionReceiver.ACTION_MUTE,
                NotificationActionReceiver.ACTION_DEAFEN,
                NotificationActionReceiver.ACTION_TOGGLE_OVERLAY,
                -> onAction(action)
            }
        }

        override fun onPlay() {
            if (settings().mediaKeyMute) onAction(ACTION_MEDIA_KEY_MUTE)
        }

        override fun onPause() {
            if (settings().mediaKeyMute) onAction(ACTION_MEDIA_KEY_MUTE)
        }

        override fun onMediaButtonEvent(mediaButtonEvent: Intent?): Boolean {
            // Off means fully inert: fall through to the default dispatch.
            val snapshot = settings()
            if (!snapshot.mediaKeyMute) return false
            // Hardware keys are handled here without delegating to super
            // (which would re-enter onPlay()/onPause()); returning true
            // consumes them.
            val event = mediaButtonEvent?.let {
                IntentCompat.getParcelableExtra(it, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            }
            if (event == null || !isMuteToggleKeyCode(event.keyCode)) return false
            if (Settings.isPttKeyBound(snapshot.talkKey, event.keyCode)) return true
            // Ignore auto-repeat: a held key would flap mute/unmute.
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                onAction(ACTION_MEDIA_KEY_MUTE)
            }
            return true
        }
    }

    companion object {
        const val NOTIFICATION_ID = 1

        /** A media-key mute toggle; never sent as a broadcast. */
        const val ACTION_MEDIA_KEY_MUTE = "se.lublin.mumla.action.MEDIA_KEY_MUTE"

        private const val CHANNEL_ID = "connected_channel_v9"
        private const val LEGACY_CHANNEL_ID = "connected_channel"

        private fun serverName(name: String?, host: String): String =
            if (!name.isNullOrEmpty()) name else host

        private fun port(value: Int): Int = if (value > 0) value else Constants.DEFAULT_PORT

        fun muteIcon(muted: Boolean): Int =
            if (muted) R.drawable.ic_action_microphone_muted else R.drawable.ic_action_microphone

        fun deafenIcon(deafened: Boolean): Int =
            if (deafened) R.drawable.ic_action_audio_muted else R.drawable.ic_action_audio

        fun overlayIcon(shown: Boolean): Int =
            if (shown) R.drawable.ic_action_overlay_on else R.drawable.ic_action_overlay_off

        /** Play, pause, play/pause and the headset hook; not stop or skip. */
        fun isMuteToggleKeyCode(keyCode: Int): Boolean =
            keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
                keyCode == KeyEvent.KEYCODE_HEADSETHOOK
    }
}
