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

import java.security.cert.CertificateParsingException
import java.security.cert.X509Certificate
import java.util.Locale

/** Host-name helpers for pin aliases, SRV short-circuits, and certificate dialogs. */
object HostNames {
    private val IPV4 = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")
    private val CN = Regex("""(?:^|,)\s*CN=("(?:[^"\\]|\\.)*"|(?:[^,\\]|\\.)*)""", RegexOption.IGNORE_CASE)

    /** Pin alias form: lowercase, no brackets, no trailing dot. */
    @JvmStatic
    fun canonicalizeHost(host: String?): String? =
        host?.removeSurrounding("[", "]")?.let(::stripTrailingDot)?.lowercase(Locale.US)

    /** Whether the host is a Tor onion address (pin-or-nothing identity). */
    @JvmStatic
    fun isOnionHost(host: String?): Boolean =
        host != null && stripTrailingDot(host).lowercase(Locale.US).endsWith(".onion")

    /** Whether the bare host is an IP literal; anything with a colon counts as IPv6. */
    @JvmStatic
    fun isIpLiteral(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        if (host.contains(':')) return true
        val match = IPV4.matchEntire(host.removeSuffix(".")) ?: return false
        return match.groupValues.drop(1).all { it.toInt() <= 255 }
    }

    /** Names the leaf claims (dNSName and iPAddress SANs, else CN), for the mismatch dialog. */
    @JvmStatic
    fun claimedNames(leaf: X509Certificate?): List<String> {
        if (leaf == null) return emptyList()
        val sans = try {
            leaf.subjectAlternativeNames
        } catch (e: CertificateParsingException) {
            null
        }
        val names = sans.orEmpty()
            .filter { it.size >= 2 && (it[0] == 2 || it[0] == 7) }
            .mapNotNull { it[1] as? String }
        if (names.isNotEmpty()) return names
        return CN.findAll(leaf.subjectX500Principal.name).map {
            it.groupValues[1].trim().removeSurrounding("\"").replace(Regex("""\\(.)"""), "$1")
        }.toList()
    }

    private fun stripTrailingDot(host: String): String =
        if (host.length > 1) host.removeSuffix(".") else host
}
