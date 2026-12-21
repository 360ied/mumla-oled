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
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import se.lublin.humla.client.ClientState
import se.lublin.humla.route.AppliedRoute
import se.lublin.humla.route.RouteState
import se.lublin.humla.voice.TalkActivity
import se.lublin.mumla.PrefSnapshot
import se.lublin.mumla.isPushToTalk
import se.lublin.mumla.R

/**
 * PTT beeps in push-to-talk mode, on the voice-call stream or, when audio is
 * routed as media, the music stream. Reloaded on route changes.
 */
class PttSoundsFeature(
    private val context: Context,
    private val clientState: StateFlow<ClientState>,
    private val talkActivity: StateFlow<TalkActivity>,
    private val routeState: StateFlow<RouteState>,
    private val settings: StateFlow<PrefSnapshot>,
) {
    private var pool: SoundPool? = null
    private var onId = 0
    private var offId = 0
    private val loaded = HashSet<Int>()
    private var activeStream = 0
    private var lastTalking = false

    fun start(scope: CoroutineScope) {
        scope.launch {
            clientState.collect { state ->
                if (state is ClientState.Idle) lastTalking = false else if (pool == null) reload()
            }
        }
        scope.launch {
            routeState.collect { route ->
                if (route !is RouteState.Settling && pool != null) reload()
            }
        }
        scope.launch {
            talkActivity.map { it.selfTalking }.distinctUntilChanged().collect { talking ->
                val snap = settings.value
                if (clientState.value is ClientState.Connected && snap.isPushToTalk() && snap.pttSound &&
                    talking != lastTalking
                ) {
                    play(talking)
                }
                lastTalking = talking
            }
        }
    }

    private fun play(on: Boolean) {
        val soundPool = pool ?: return
        val id = if (on) onId else offId
        if (id !in loaded) return
        try {
            if (activeStream != 0) soundPool.stop(activeStream)
            activeStream = soundPool.play(id, 1.0f, 1.0f, 1, 0, 1.0f)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to play PTT cue", e)
        }
    }

    private fun reload() {
        val route = routeState.value
        val media = (route as? RouteState.Ready)?.route == AppliedRoute.MEDIA ||
            (route as? RouteState.Fallback)?.route == AppliedRoute.MEDIA
        try {
            pool?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to release SoundPool", e)
        }
        loaded.clear()
        activeStream = 0
        val attributes = AudioAttributes.Builder()
            .setLegacyStreamType(if (media) AudioManager.STREAM_MUSIC else AudioManager.STREAM_VOICE_CALL)
            .setUsage(if (media) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val built = SoundPool.Builder().setMaxStreams(2).setAudioAttributes(attributes).build()
        pool = built
        built.setOnLoadCompleteListener { soundPool, sampleId, status ->
            if (soundPool === pool && status == 0) loaded.add(sampleId)
        }
        onId = built.load(context, R.raw.ptt_on, 1)
        offId = built.load(context, R.raw.ptt_off, 1)
    }

    companion object {
        private const val TAG = "PttSounds"
    }
}
