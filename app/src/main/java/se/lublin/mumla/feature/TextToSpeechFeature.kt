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

import android.content.Context
import java.net.URI
import android.speech.tts.TextToSpeech
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.jsoup.Jsoup
import se.lublin.humla.client.ClientState
import se.lublin.humla.state.SessionEvent
import se.lublin.humla.state.SessionEventRecord
import se.lublin.humla.state.SessionState
import se.lublin.mumla.PrefSnapshot
import se.lublin.mumla.R
import se.lublin.mumla.util.NotificationSanitizer

/**
 * Speaks received messages, connection announcements, optionally other users'
 * joins and leaves, and whatever else calls [speak]. The engine starts at the first connection attempt.
 */
class TextToSpeechFeature(
    private val context: Context,
    private val events: SharedFlow<SessionEventRecord>,
    private val clientState: StateFlow<ClientState>,
    private val sessionState: StateFlow<SessionState>,
    private val settings: StateFlow<PrefSnapshot>,
    private val formatter: ChatEventFormatter,
    /** Puts an engine failure in the chat log. */
    private val log: (String) -> Unit,
) {
    private var tts: TextToSpeech? = null
    /** The (enabled, engine) pair the engine was built for; null before the first attempt. */
    private var built: Pair<Boolean, String?>? = null
    private var wasReconnecting = false

    fun start(scope: CoroutineScope) {
        scope.launch {
            events.collect { record ->
                when (val event = record.event) {
                    is SessionEvent.TextMessageReceived -> format(event)?.let { speak(it) }
                    is SessionEvent.UserJoinedServer,
                    is SessionEvent.UserLeft,
                    is SessionEvent.UserMoved,
                    -> joinLeaveLine(record)?.let { speak(it) }
                    else -> Unit
                }
            }
        }
        scope.launch { settings.collect { if (built != null) buildEngine() } }
        scope.launch { clientState.collect { onClientState(it) } }
    }

    fun speak(text: String) {
        if (!settings.value.useTts || text.isEmpty()) return
        try {
            tts?.speak(text, TextToSpeech.QUEUE_ADD, null, null as String?)
        } catch (e: Exception) {
            Log.w(TAG, "TTS speak failed", e)
        }
    }

    private fun onClientState(state: ClientState) {
        if (state !is ClientState.Idle && state !is ClientState.Failed && built == null) buildEngine()
        when (state) {
            is ClientState.Idle -> wasReconnecting = false
            is ClientState.Connecting -> Unit
            is ClientState.Connected -> {
                if (wasReconnecting) speak(ConnectionLines.reconnected(context))
                wasReconnecting = false
            }
            is ClientState.Reconnecting -> {
                if (!wasReconnecting) {
                    speak(ConnectionLines.disconnected(context, state.lastError.displayMessage()))
                }
                wasReconnecting = true
            }
            is ClientState.Failed -> {
                state.error.displayMessage()?.let { speak(ConnectionLines.disconnected(context, it)) }
                wasReconnecting = false
            }
        }
    }

    /** (Re)builds the engine when the enabled flag or the engine changed. */
    private fun buildEngine() {
        val snap = settings.value
        val wanted = snap.useTts to snap.ttsEngine
        if (wanted == built) return
        built = wanted
        try {
            tts?.shutdown()
        } catch (e: Exception) {
            Log.w(TAG, "TTS shutdown failed", e)
        }
        tts = null
        if (!snap.useTts) return
        val engine = snap.ttsEngine
        val onInit = TextToSpeech.OnInitListener { status ->
            if (status == TextToSpeech.ERROR) {
                log(
                    if (engine != null) context.getString(R.string.tts_failed_engine, engine)
                    else context.getString(R.string.tts_failed),
                )
            }
        }
        tts = try {
            if (engine != null) TextToSpeech(context, onInit, engine) else TextToSpeech(context, onInit)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create TTS engine", e)
            onInit.onInit(TextToSpeech.ERROR)
            null
        }
    }

    /** The chat log's line for a join, leave or move, as plain text. */
    private fun joinLeaveLine(record: SessionEventRecord): String? {
        if (!settings.value.ttsJoinLeave || !canHear()) return null
        val line = formatter.line(record) ?: return null
        return NotificationSanitizer.sanitizeBody(line).takeIf { it.length <= TTS_THRESHOLD }
    }

    private fun canHear(): Boolean = sessionState.value.server.self?.selfDeafened == false

    /** HTML stripped, bare links shortened, sanitized, capped at 250 characters. */
    private fun format(event: SessionEvent.TextMessageReceived): String? {
        if (!canHear()) return null
        val parsed = Jsoup.parseBodyFragment(event.message)
        if (settings.value.shortTtsMessages) {
            for (anchor in parsed.getElementsByTag("A")) {
                val href = anchor.attr("href")
                if (href.contains("://") && href == anchor.text()) {
                    hostOf(href)?.let { host ->
                        anchor.text(context.getString(R.string.chat_message_tts_short_link, host))
                    }
                }
            }
        }
        val formatted = context.getString(
            R.string.notification_message,
            NotificationSanitizer.sanitizeActor(event.actorName),
            NotificationSanitizer.sanitizeBody(parsed.text()),
        )
        return formatted.takeIf { it.length <= TTS_THRESHOLD }
    }

    companion object {
        private const val TAG = "TextToSpeech"
        const val TTS_THRESHOLD = 250
    }

    private fun hostOf(link: String): String? =
        try {
            URI.create(link).host?.takeIf { it.isNotEmpty() }
        } catch (e: IllegalArgumentException) {
            null
        }
}
