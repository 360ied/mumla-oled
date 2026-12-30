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
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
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
 * joins and leaves, and mute changes. The engine starts at the first connection
 * attempt.
 *
 * Messages, joins and leaves are a log: spoken in order. Connection and mute
 * lines say what is true now: the latest of each is spoken next, ahead of the log.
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
    private val connection = Channel<String>(Channel.CONFLATED)
    private val mute = Channel<String>(Channel.CONFLATED)
    private val pending = Channel<SessionEventRecord>(Channel.UNLIMITED)
    /** Completes when the engine finishes the current line. */
    private var spoken = CompletableDeferred<Unit>()

    fun start(scope: CoroutineScope) {
        scope.launch {
            events.collect { record ->
                when (record.event) {
                    is SessionEvent.TextMessageReceived,
                    is SessionEvent.UserJoinedServer,
                    is SessionEvent.UserLeft,
                    is SessionEvent.UserMoved,
                    -> pending.trySend(record)
                    else -> Unit
                }
            }
        }
        scope.launch { settings.collect { if (built != null) buildEngine() } }
        scope.launch { clientState.collect { onClientState(it) } }
        scope.launch {
            while (true) {
                // select prefers earlier clauses, so connection and mute skip the line.
                val line = select<String?> {
                    connection.onReceive { it }
                    mute.onReceive { it }
                    pending.onReceive { logLine(it) }
                }
                if (line != null) say(line)
            }
        }
    }

    /** Speaks a mute change after the current line, replacing any still waiting. */
    fun speakMute(text: String) {
        mute.trySend(text)
    }

    /** Speaks one line and waits for the engine to finish it. */
    private suspend fun say(text: String) {
        val engine = tts ?: return
        val id = UUID.randomUUID().toString()
        val done = CompletableDeferred<Unit>()
        spoken = done
        val result = try {
            // Called on a binder thread. A late callback for an older line is ignored.
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                private fun finish(utteranceId: String?) {
                    if (utteranceId == id) done.complete(Unit)
                }
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) = finish(utteranceId)
                override fun onStop(utteranceId: String?, interrupted: Boolean) = finish(utteranceId)
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = finish(utteranceId)
            })
            engine.speak(text, TextToSpeech.QUEUE_ADD, null, id)
        } catch (e: Exception) {
            Log.w(TAG, "TTS speak failed", e)
            return
        }
        // An engine that dies mid-line never calls back.
        if (result == TextToSpeech.SUCCESS) withTimeoutOrNull(lineTimeoutMs(text)) { done.await() }
    }

    private fun onClientState(state: ClientState) {
        if (state !is ClientState.Idle && state !is ClientState.Failed && built == null) buildEngine()
        when (state) {
            is ClientState.Idle -> wasReconnecting = false
            is ClientState.Connecting -> Unit
            is ClientState.Connected -> {
                if (wasReconnecting) connection.trySend(ConnectionLines.reconnected(context))
                wasReconnecting = false
            }
            is ClientState.Reconnecting -> {
                if (!wasReconnecting) {
                    connection.trySend(ConnectionLines.disconnected(context, state.lastError.displayMessage()))
                }
                wasReconnecting = true
            }
            is ClientState.Failed -> {
                state.error.displayMessage()?.let { connection.trySend(ConnectionLines.disconnected(context, it)) }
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
        spoken.complete(Unit) // A shut-down engine does not call back.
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

    /** The line to speak for a logged event, or null when it should not be heard now. */
    private fun logLine(record: SessionEventRecord): String? {
        if (!canHear()) return null
        val event = record.event
        return if (event is SessionEvent.TextMessageReceived) format(event) else joinLeaveLine(record)
    }

    /** The chat log's line for a join, leave or move, as plain text. */
    private fun joinLeaveLine(record: SessionEventRecord): String? {
        if (!settings.value.ttsJoinLeave) return null
        val line = formatter.line(record) ?: return null
        return NotificationSanitizer.sanitizeBody(line).takeIf { it.length <= TTS_THRESHOLD }
    }

    private fun canHear(): Boolean = sessionState.value.server.self?.selfDeafened == false

    /** HTML stripped, bare links shortened, sanitized, capped at 250 characters. */
    private fun format(event: SessionEvent.TextMessageReceived): String? {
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

        /** Longer than a line normally takes; if it is too short, the next line just queues in the engine. */
        fun lineTimeoutMs(text: String): Long = 5_000L + 200L * text.length
    }

    private fun hostOf(link: String): String? =
        try {
            URI.create(link).host?.takeIf { it.isNotEmpty() }
        } catch (e: IllegalArgumentException) {
            null
        }
}
