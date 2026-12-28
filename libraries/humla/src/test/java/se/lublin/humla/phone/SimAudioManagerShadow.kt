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

package se.lublin.humla.phone

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioManager
import se.lublin.humla.HumlaNative
import java.util.concurrent.Executor

/** Every AudioManager call the call audio makes, answered by one [SimPhone]. */
@Implements(AudioManager::class)
class SimAudioManagerShadow : ShadowAudioManager() {
    @Implementation override fun getMode(): Int = phone.mode
    @Implementation override fun setMode(mode: Int) { phone.setMode(mode) }
    @Implementation fun addOnModeChangedListener(
        executor: Executor,
        listener: AudioManager.OnModeChangedListener,
    ) { phone.addModeListener(executor, listener) }

    @Implementation override fun setSpeakerphoneOn(on: Boolean) { phone.setSpeakerphone(on) }
    @Implementation override fun isSpeakerphoneOn(): Boolean =
        phone.communicationDevice().type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER

    @Implementation override fun setCommunicationDevice(device: AudioDeviceInfo): Boolean =
        phone.requestDevice(device.type)
    @Implementation override fun clearCommunicationDevice() { phone.clearRequest() }
    @Implementation override fun getCommunicationDevice(): AudioDeviceInfo = phone.communicationDevice()
    @Implementation override fun getAvailableCommunicationDevices(): List<AudioDeviceInfo> =
        phone.communicationDevices()

    @Implementation override fun addOnCommunicationDeviceChangedListener(
        executor: Executor,
        listener: AudioManager.OnCommunicationDeviceChangedListener,
    ) { phone.addDeviceListener(executor, listener) }

    @Implementation override fun removeOnCommunicationDeviceChangedListener(
        listener: AudioManager.OnCommunicationDeviceChangedListener,
    ) { phone.removeDeviceListener(listener) }

    @Implementation override fun getDevices(flags: Int): Array<AudioDeviceInfo> = phone.outputs()
    @Implementation override fun registerAudioDeviceCallback(callback: AudioDeviceCallback, handler: Handler) {
        phone.addOutputCallback(callback, handler)
    }
    @Implementation override fun unregisterAudioDeviceCallback(callback: AudioDeviceCallback) {
        phone.removeOutputCallback(callback)
    }

    companion object {
        lateinit var phone: SimPhone
    }
}

/**
 * The voice engine is fake here, and a JVM cannot load one native library in
 * both the plain and the Robolectric class loader, so loading does nothing.
 */
@Implements(HumlaNative::class)
class NoNativeShadow {
    companion object {
        @Implementation @JvmStatic fun ensureLoaded() = Unit
    }
}
