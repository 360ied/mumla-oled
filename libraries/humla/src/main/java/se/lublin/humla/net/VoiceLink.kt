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
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package se.lublin.humla.net

import com.google.protobuf.ByteString
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import se.lublin.humla.client.CryptCounts

/**
 * Legacy vs protobuf UDP framing (voice.md packet codec). The format is the
 * session's whole voice-format decision: framing and parsing are
 * version-independent, so the server's legacy version is not carried past
 * the choice (issue 35).
 */
enum class UdpFormat {
    LEGACY,
    PROTOBUF,
    ;

    companion object {
        /** No `Version` seen: legacy framing (the pre-`Version` default). */
        @JvmField
        val DEFAULT = LEGACY

        /** The rule (`Constants.isProtobufUdpSupported`): protobuf from 1.5.0. */
        @JvmStatic
        fun fromServerVersion(v2: Long, v1: Int): UdpFormat =
            if (se.lublin.humla.Constants.isProtobufUdpSupported(v2, v1)) PROTOBUF else LEGACY
    }
}

/**
 * Voice side of the call. Implemented by the VoiceEngine
 * (step 5a.3b native receive and transport).
 */
interface VoiceLink {
    fun setKeys(keys: CryptKeys)
    fun setDecryptIv(iv: ByteString)
    fun encryptIv(): ByteString
    fun submit(command: VoiceCommand)
    fun queueTunnelled(packet: ByteArray)
    /**
     * Another user left: reaches the render thread as a control item on
     * the tunnel ring, ordered after that user's queued tunnelled voice.
     * Called on the session message coroutine, the tunnel ring's producer.
     */
    fun removeUser(session: Int)
    val events: SharedFlow<VoiceEvent>
    val status: StateFlow<VoiceStatus>
}

/** Commands the call pushes to voice; voice only follows. */
sealed interface VoiceCommand {
    data class SetVoiceRoute(val udp: Boolean) : VoiceCommand
    data class SendPing(val timestampMicros: Long) : VoiceCommand
    /**
     * Start network voice (5a.3b facade). Carries the session's UDP
     * address plus the call's per-session decisions, fixed once:
     * the keys (when CryptSetup already arrived) and the UDP format fixed
     * by the first Version (issue 17). No route: voice follows the
     * transport's SetVoiceRoute, and Stop resets to tunnel so no route
     * carries over.
     */
    data class Start(
        val host: String,
        val port: Int,
        val keys: CryptKeys?,
        val format: UdpFormat,
    ) : VoiceCommand
    data object Stop : VoiceCommand
}

/** Events voice pushes to the call. */
sealed interface VoiceEvent {
    data class UdpPing(
        val timestampMicros: Long,
        val serverVersionV2: Long?,
        val maxBandwidth: Int?,
    ) : VoiceEvent

    data object CryptResyncRequested : VoiceEvent
    data object UdpUnavailable : VoiceEvent

    /** Capture or playback stream cannot open; the session stays connected. */
    data class PipelineError(val message: String) : VoiceEvent

    /** The server bandwidth cap lowered the effective encoder settings. */
    data class EncoderLimited(
        val maxBandwidth: Int,
        val bitrate: Int,
        val framesPerPacket: Int,
    ) : VoiceEvent
}

/**
 * Voice-side status the call merges into SessionStats.
 * Shape matches voice.md: bitrate and framesPerPacket are the encoder's
 * current settings, and every drop count is cumulative for the session.
 */
data class VoiceStatus(
    val localCrypt: CryptCounts,
    val bitrate: Int = 40000,
    val framesPerPacket: Int = 2,
    val running: Boolean = false,
    val droppedOutbound: Long = 0,
    val droppedInbound: Long = 0,
    val droppedJitter: Long = 0,
    val lastError: String? = null,
) {
    companion object {
        fun initial(): VoiceStatus = VoiceStatus(localCrypt = CryptCounts.zero())
    }
}
