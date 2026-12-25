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
 * The call's voice. Every method runs on the call thread, and [listener]
 * is called back on it.
 */
interface VoiceLink {
    /** Set by the call before the first session. */
    var listener: Listener?

    /**
     * Start network voice with the server's numeric IP (a name would block
     * the call thread on DNS) and port, the UDP format
     * fixed by the server's Version, and the keys if CryptSetup already
     * arrived. Voice starts on the TCP tunnel; [setUdp] moves it.
     */
    fun start(host: String, port: Int, format: UdpFormat, keys: CryptKeys?)
    fun stop()
    /** Send voice over UDP (opening the socket) or through the TCP tunnel. */
    fun setUdp(udp: Boolean)
    fun sendPing(timestampMicros: Long)
    fun setKeys(keys: CryptKeys)
    fun setDecryptIv(iv: ByteString)
    fun encryptIv(): ByteString
    fun queueTunnelled(packet: ByteArray)
    /** Another user left: drop their voice from the mixer. */
    fun removeUser(session: Int)
    /** Our UDP decrypt counts, reported to the server in TCP pings. */
    fun localCrypt(): CryptCounts
    /** Bits per second the encoder sends at its current settings. */
    fun bandwidth(): Int

    interface Listener {
        fun onUdpPing(timestampMicros: Long, serverVersionV2: Long?, maxBandwidth: Int?)
        fun onCryptResyncNeeded()
        fun onUdpUnavailable()
    }
}

/** Voice problems the chat log shows. */
sealed interface VoiceEvent {
    /** Capture or playback stream cannot open; the session stays connected. */
    data class PipelineError(val message: String) : VoiceEvent

    /** The server bandwidth cap lowered the effective encoder settings. */
    data class EncoderLimited(
        val maxBandwidth: Int,
        val bitrate: Int,
        val framesPerPacket: Int,
    ) : VoiceEvent
}
