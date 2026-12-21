/*
 * Copyright (C) 2016 Andrew Comminos <andrew@comminos.com>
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

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import se.lublin.humla.client.ClientState
import se.lublin.humla.state.SessionEvent
import se.lublin.humla.state.SessionEventRecord
import se.lublin.mumla.PrefSnapshot
import se.lublin.mumla.R
import se.lublin.mumla.app.MumlaActivity
import se.lublin.mumla.util.NotificationSanitizer

/**
 * A heads-up notification listing unread messages, never suppressed by chat
 * visibility. It clears when the connection drops or the user reads chat.
 */
class MessageNotifications(
    private val context: Context,
    private val events: SharedFlow<SessionEventRecord>,
    private val clientState: StateFlow<ClientState>,
    private val settings: StateFlow<PrefSnapshot>,
) {
    private val unread = ArrayList<SessionEvent.TextMessageReceived>()
    private var channelCreated = false

    fun start(scope: CoroutineScope) {
        scope.launch {
            events.collect { record ->
                val event = record.event
                if (event is SessionEvent.TextMessageReceived && settings.value.chatNotify) show(event)
            }
        }
        scope.launch {
            clientState.collect { state ->
                if (state !is ClientState.Connecting && state !is ClientState.Connected) clear()
            }
        }
    }

    fun clear() {
        unread.clear()
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    private fun show(message: SessionEvent.TextMessageReceived) {
        // Inline grant checks (not a helper) so lint sees them. No backlog
        // while denied: it would flood once granted.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        unread.add(message)
        val style = NotificationCompat.InboxStyle().setBigContentTitle(
            context.resources.getQuantityString(R.plurals.notification_unread_many, unread.size, unread.size),
        )
        for (m in unread) {
            style.addLine(
                context.getString(
                    R.string.notification_message,
                    NotificationSanitizer.sanitizeActor(m.actorName),
                    NotificationSanitizer.sanitizeBody(m.message),
                ),
            )
        }
        if (!channelCreated) {
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, context.getString(R.string.messageReceived),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
            channelCreated = true
        }
        val intent = Intent(context, MumlaActivity::class.java)
            .putExtra(MumlaActivity.EXTRA_SHOW_CHANNELS, true)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setSmallIcon(R.drawable.ic_stat_notify)
            // FLAG_CANCEL_CURRENT ensures that the extra always gets sent.
            .setContentIntent(
                PendingIntent.getActivity(
                    context, 0, intent,
                    PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .setAutoCancel(true)
            .setContentTitle(NotificationSanitizer.sanitizeActor(message.actorName))
            .setContentText(NotificationSanitizer.sanitizeBody(message.message))
            .setVibrate(longArrayOf(0, 100))
            .setStyle(style)
            .setNumber(unread.size)
            .build()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val NOTIFICATION_ID = 2
        private const val CHANNEL_ID = "message_channel"
    }
}
