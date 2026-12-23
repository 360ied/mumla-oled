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

package se.lublin.humla.voice

import se.lublin.humla.HumlaNative

/**
 * The native voice engine: mixer, UDP socket and receive thread, capture,
 * and the AAudio streams. Calls come from the call thread; the native side
 * calls [NativeVoiceEngine.Listener] from wherever the event happens (the
 * receive thread, the audio callbacks, or the call thread itself).
 */
interface EngineNative {
    fun setFormat(udpFormat: Int)
    fun setPolicy(muted: IntArray?, known: IntArray?, gains: FloatArray?, transmitAllowed: Boolean, pttPressed: Boolean, voiceTarget: Int, bitrate: Int, framesPerPacket: Int)
    fun setSettings(inputMode: Int, vadMax: Float, vadMin: Float, amplitudeBoost: Float, adaptiveLeveler: Boolean, halfDuplex: Boolean)
    fun setVoiceRoute(udp: Boolean)
    fun setRnnoiseModel(model: ByteArray?): Boolean
    fun setKeys(key: ByteArray?, eiv: ByteArray?, div: ByteArray?): Boolean
    fun setDecryptIv(div: ByteArray?): Boolean
    fun getEncryptIv(): ByteArray?
    fun start(host: String, port: Int): Boolean
    fun stop()
    fun reset()
    fun sendPing(timestampMicros: Long): Boolean
    fun captureFrame(pcm: ShortArray?, offset: Int, length: Int)
    fun queueTunnelled(packet: ByteArray?): Boolean
    fun removeUser(session: Int)
    fun render(out: ShortArray?, offset: Int, length: Int): Int
    // Open returns the input session ID and the new stream generation, or
    // null when either stream fails to open.
    fun openStreams(inputPreset: Int, usage: Int): LongArray?
    fun startStreams(): Boolean
    fun stopStreams()
    fun closeStreams()
    fun getStats(): IntArray?
    fun destroy()
}

class NativeVoiceEngine(listener: Listener) : EngineNative {
    companion object {
        @JvmStatic private external fun nativeCreate(listener: Any): Long
        @JvmStatic private external fun nativeDestroy(handle: Long)
        @JvmStatic private external fun nativeSetFormat(handle: Long, udpFormat: Int)
        @JvmStatic private external fun nativeSetPolicy(handle: Long, muted: IntArray?, known: IntArray?, gains: FloatArray?, transmitAllowed: Boolean, pttPressed: Boolean, voiceTarget: Int, bitrate: Int, framesPerPacket: Int)
        @JvmStatic private external fun nativeSetSettings(handle: Long, inputMode: Int, vadMax: Float, vadMin: Float, amplitudeBoost: Float, adaptiveLeveler: Boolean, halfDuplex: Boolean)
        @JvmStatic private external fun nativeSetVoiceRoute(handle: Long, udp: Boolean)
        @JvmStatic private external fun nativeSetRnnoiseModel(handle: Long, model: ByteArray?): Boolean
        @JvmStatic private external fun nativeSendPing(handle: Long, timestampMicros: Long): Boolean
        @JvmStatic private external fun nativeCaptureFrame(handle: Long, pcm: ShortArray?, offset: Int, length: Int)
        @JvmStatic private external fun nativeSetKeys(handle: Long, key: ByteArray?, eiv: ByteArray?, div: ByteArray?): Boolean
        @JvmStatic private external fun nativeSetDecryptIv(handle: Long, div: ByteArray?): Boolean
        @JvmStatic private external fun nativeGetEncryptIv(handle: Long): ByteArray?
        @JvmStatic private external fun nativeStart(handle: Long, host: String, port: Int): Boolean
        @JvmStatic private external fun nativeStop(handle: Long)
        @JvmStatic private external fun nativeReset(handle: Long)
        @JvmStatic private external fun nativeQueueTunnelled(handle: Long, packet: ByteArray?): Boolean
        @JvmStatic private external fun nativeRemoveUser(handle: Long, session: Int)
        @JvmStatic private external fun nativeRender(handle: Long, out: ShortArray?, offset: Int, length: Int): Int
        @JvmStatic private external fun nativeOpenStreams(handle: Long, inputPreset: Int, usage: Int): LongArray?
        @JvmStatic private external fun nativeStartStreams(handle: Long): Boolean
        @JvmStatic private external fun nativeStopStreams(handle: Long)
        @JvmStatic private external fun nativeCloseStreams(handle: Long)
        @JvmStatic private external fun nativeGetStats(handle: Long): IntArray?
    }

    private var handle: Long

    init {
        HumlaNative.ensureLoaded()
        handle = nativeCreate(listener)
        check(handle != 0L) { "Native voice engine creation failed" }
    }

    override fun setFormat(udpFormat: Int) {
        if (handle != 0L) nativeSetFormat(handle, udpFormat)
    }

    override fun setPolicy(muted: IntArray?, known: IntArray?, gains: FloatArray?, transmitAllowed: Boolean, pttPressed: Boolean, voiceTarget: Int, bitrate: Int, framesPerPacket: Int) {
        if (handle != 0L) nativeSetPolicy(handle, muted, known, gains, transmitAllowed, pttPressed, voiceTarget, bitrate, framesPerPacket)
    }

    override fun setSettings(inputMode: Int, vadMax: Float, vadMin: Float, amplitudeBoost: Float, adaptiveLeveler: Boolean, halfDuplex: Boolean) {
        if (handle != 0L) nativeSetSettings(handle, inputMode, vadMax, vadMin, amplitudeBoost, adaptiveLeveler, halfDuplex)
    }

    override fun setVoiceRoute(udp: Boolean) {
        if (handle != 0L) nativeSetVoiceRoute(handle, udp)
    }

    override fun setRnnoiseModel(model: ByteArray?): Boolean =
        handle != 0L && nativeSetRnnoiseModel(handle, model)

    override fun setKeys(key: ByteArray?, eiv: ByteArray?, div: ByteArray?): Boolean =
        handle != 0L && nativeSetKeys(handle, key, eiv, div)

    override fun setDecryptIv(div: ByteArray?): Boolean =
        handle != 0L && nativeSetDecryptIv(handle, div)

    override fun getEncryptIv(): ByteArray? =
        if (handle != 0L) nativeGetEncryptIv(handle) else null

    override fun start(host: String, port: Int): Boolean =
        handle != 0L && nativeStart(handle, host, port)

    override fun stop() {
        if (handle != 0L) nativeStop(handle)
    }

    override fun reset() {
        if (handle != 0L) nativeReset(handle)
    }

    override fun sendPing(timestampMicros: Long): Boolean =
        handle != 0L && nativeSendPing(handle, timestampMicros)

    override fun captureFrame(pcm: ShortArray?, offset: Int, length: Int) {
        if (handle != 0L) nativeCaptureFrame(handle, pcm, offset, length)
    }

    override fun queueTunnelled(packet: ByteArray?): Boolean =
        handle != 0L && nativeQueueTunnelled(handle, packet)

    override fun removeUser(session: Int) {
        if (handle != 0L) nativeRemoveUser(handle, session)
    }

    override fun render(out: ShortArray?, offset: Int, length: Int): Int =
        if (handle != 0L) nativeRender(handle, out, offset, length) else 0

    override fun openStreams(inputPreset: Int, usage: Int): LongArray? =
        if (handle != 0L) nativeOpenStreams(handle, inputPreset, usage) else null

    override fun startStreams(): Boolean = handle != 0L && nativeStartStreams(handle)

    override fun stopStreams() {
        if (handle != 0L) nativeStopStreams(handle)
    }

    override fun closeStreams() {
        if (handle != 0L) nativeCloseStreams(handle)
    }

    override fun getStats(): IntArray? = if (handle != 0L) nativeGetStats(handle) else null

    override fun destroy() {
        val h = handle
        handle = 0
        if (h != 0L) nativeDestroy(h)
    }

    /** Called by native code on the thread where each event happens. */
    interface Listener {
        fun onUdpPing(timestampMicros: Long, serverVersionV2: Long, maxBandwidth: Int)
        fun onCryptResync()
        fun onUdpUnavailable()
        /** The whole remote talk table (render callback, or the call thread on clear). */
        fun onTalk(sessions: IntArray, states: IntArray)
        /** The user's own talk state flipped (capture callback, or the call thread on clear). */
        fun onSelfTalking(talking: Boolean)
        /** A framed voice packet for the TCP tunnel (capture callback). */
        fun onTunnelPacket(packet: ByteArray)
        /** A stream of the given pair failed (AAudio's error thread). */
        fun onStreamDisconnect(generation: Long, error: Int)
    }
}
