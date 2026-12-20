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

package se.lublin.humla.client

import se.lublin.humla.net.CryptKeys
import se.lublin.humla.net.UdpFormat

/**
 * Platform lifecycle boundaries the client sequences but never implements.
 * See docs/target-architecture/client.md#humlaclient.
 *
 * Android-free: small interfaces so the client runs in plain JVM tests
 * with fakes. The app wires the real VoiceEngine/RouteControl in step 4+.
 */
interface VoiceLifecycle {
    /**
     * Start network voice with the session's UDP address, the UDP format,
     * and the latest keys (null when CryptSetup has not arrived yet; the
     * CryptSetup path installs them then). The route is not an argument:
     * voice follows the call's `SetVoiceRoute`.
     */
    fun startVoice(host: String, port: Int, format: UdpFormat, keys: CryptKeys?)
    fun stopVoice()
}

interface RouteLifecycle {
    fun sessionStarted()
    fun sessionEnded()
}
