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

package se.lublin.humla.audio

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler

/**
 * Platform port behind the route policy.
 *
 * Wraps the AudioManager surface the route code touches so the controller
 * is testable on the plain JVM with fakes (plus TestScope for timers — no
 * Robolectric, no shadows).
 *
 */
internal interface AudioPlatform {
    /** False before onCreate wires the real manager, or when lookup failed. */
    val hasManager: Boolean

    /** AudioManager mode get/set; no-op set and MODE_NORMAL get when absent. */
    var mode: Int

    /** GET_DEVICES_OUTPUTS snapshot; null when absent (mirrors the query). */
    fun getOutputDevices(): Array<AudioDeviceInfo>?

    /** No-op when absent (mirrors the former safe-call). */
    fun registerDeviceCallback(callback: AudioDeviceCallback, handler: Handler)

    /** No-op when absent (mirrors the former safe-call). */
    fun unregisterDeviceCallback(callback: AudioDeviceCallback)

    /** Reports each change of the mode in force; no-op when absent. */
    fun registerModeListener(handler: Handler, listener: (Int) -> Unit)

    /**
     * Whether the communication device is SCO. False when the manager is
     * absent; HAL throws propagate to the caller, which treats them as
     * absent too.
     */
    fun isSystemScoOn(): Boolean

    /** Clears a system-raised SCO link before a media pipeline starts. */
    fun clearSystemSco()
}

/**
 * Production [AudioPlatform] over a nullable AudioManager.
 *
 * Null manager mirrors the old safe-calls: queries return absent values,
 * mutations are no-ops, and mode reads fall back to MODE_NORMAL (callers
 * check [hasManager] before touching mode, so the fallback never fires).
 */
internal class AndroidAudioPlatform(private val manager: AudioManager?) : AudioPlatform {
    companion object {
        private const val TAG = "AudioPlatform"
    }
    override val hasManager: Boolean
        get() = manager != null

    override var mode: Int
        get() = manager?.mode ?: AudioManager.MODE_NORMAL
        set(value) {
            manager?.mode = value
        }

    override fun getOutputDevices(): Array<AudioDeviceInfo>? {
        return manager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
    }

    override fun registerDeviceCallback(callback: AudioDeviceCallback, handler: Handler) {
        manager?.registerAudioDeviceCallback(callback, handler)
    }

    override fun unregisterDeviceCallback(callback: AudioDeviceCallback) {
        manager?.unregisterAudioDeviceCallback(callback)
    }

    override fun registerModeListener(handler: Handler, listener: (Int) -> Unit) {
        manager?.addOnModeChangedListener({ handler.post(it) }, listener)
    }

    override fun isSystemScoOn(): Boolean =
        manager?.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO

    override fun clearSystemSco() {
        manager?.clearCommunicationDevice()
    }
}
