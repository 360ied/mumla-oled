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

package se.lublin.mumla.preference

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.NoSuchAlgorithmException
import java.security.UnrecoverableKeyException
import java.security.cert.CertificateException
import java.util.Locale
import java.util.UUID
import java.util.regex.Pattern
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException

// Importing and exporting PKCS#12 client certificates.

private const val MAX_CERT_SIZE = 5 * 1024 * 1024 // 5 MB
private const val P12_SUFFIX = ".p12"
private const val MAX_EXPORT_BASENAME = 64
private val MAC_PATTERN: Pattern = Pattern.compile("\\bmac\\b", Pattern.CASE_INSENSITIVE)
private val INVALID_FILENAME_CHARS: Pattern = Pattern.compile("[\\x00-\\x1f\\x7f:*?\"<>|]")
private val WINDOWS_RESERVED_NAME: Pattern =
    Pattern.compile("^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$", Pattern.CASE_INSENSITIVE)

/** A picked file's display name (or a random `.p12` name) and its bytes, at most 5 MB. */
@Throws(IOException::class)
fun readCertificate(context: Context, uri: Uri): Pair<String, ByteArray> {
    val bytes = try {
        context.contentResolver.openInputStream(uri)
    } catch (e: SecurityException) {
        throw IOException("Could not open certificate", e)
    } catch (e: IllegalArgumentException) {
        throw IOException("Could not open certificate", e)
    }?.use { input ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            if (out.size() + read > MAX_CERT_SIZE) throw IOException("Certificate file exceeds maximum allowed size")
            out.write(buffer, 0, read)
        }
        out.toByteArray()
    } ?: throw IOException("Could not open certificate")
    val name = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (e: SecurityException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }
    return (name?.takeIf { it.isNotEmpty() } ?: (UUID.randomUUID().toString() + P12_SUFFIX)) to bytes
}

/** Opens the keystore and every key in it; throws if [password] is wrong. */
@Throws(GeneralSecurityException::class, IOException::class)
fun openKeystore(certBytes: ByteArray, password: CharArray) {
    ByteArrayInputStream(certBytes).use { input ->
        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(input, password)
        for (alias in keyStore.aliases()) {
            if (keyStore.isKeyEntry(alias) && keyStore.getKey(alias, password) == null) {
                throw UnrecoverableKeyException("Key could not be recovered for alias $alias")
            }
        }
    }
}

fun isPasswordFailure(t: Throwable?): Boolean {
    var cur = t
    while (cur != null) {
        if (cur is CertificateException ||
            cur is NoSuchAlgorithmException
        ) {
            return false
        }
        if (cur is UnrecoverableKeyException ||
            cur is BadPaddingException ||
            cur is AEADBadTagException
        ) {
            return true
        }
        val msg = cur.message
        if (msg != null) {
            val lower = msg.lowercase(Locale.ROOT)
            if (lower.contains("password") ||
                MAC_PATTERN.matcher(msg).find() ||
                lower.contains("decrypt") ||
                lower.contains("padding") ||
                lower.contains("bad key") ||
                lower.contains("key failed")
            ) {
                return true
            }
        }
        cur = cur.cause
    }
    return false
}

fun sanitizeExportFilename(name: String?): String {
    val trimmed = name?.trim() ?: ""
    // Take the trailing segment so "../../x" suggests "x", not a mangled prefix.
    val segments = trimmed.split(Regex("[\\\\/]+"))
    var basename = ""
    for (i in segments.size - 1 downTo 0) {
        val seg = segments[i].trim()
        if (seg.isNotEmpty() && seg != "." && seg != "..") {
            basename = seg
            break
        }
    }
    basename = INVALID_FILENAME_CHARS.matcher(basename).replaceAll("_")
    var start = 0
    while (start < basename.length && basename[start] == '.') {
        start++
    }
    var stem = basename.substring(start)

    if (stem.lowercase(Locale.ROOT).endsWith(P12_SUFFIX)) {
        stem = stem.substring(0, stem.length - P12_SUFFIX.length)
    } else {
        val extDot = stem.lastIndexOf('.')
        if (extDot > 0) {
            stem = stem.substring(0, extDot)
        }
    }
    stem = stripTrailingDotsAndSpaces(stem)
    if (stem.length > MAX_EXPORT_BASENAME) {
        var cut = MAX_EXPORT_BASENAME
        if (Character.isHighSurrogate(stem[cut - 1])) {
            cut--
        }
        stem = stripTrailingDotsAndSpaces(stem.substring(0, cut))
    }
    if (stem.isEmpty()) {
        return randomExportName()
    }

    val firstDot = stem.indexOf('.')
    val deviceName = stripTrailingDotsAndSpaces(if (firstDot < 0) stem else stem.substring(0, firstDot))
    if (WINDOWS_RESERVED_NAME.matcher(deviceName).matches()) {
        stem = "_$stem"
    }
    return stem + P12_SUFFIX
}

private fun stripTrailingDotsAndSpaces(value: String): String {
    var end = value.length
    while (end > 0 && (value[end - 1] == '.' || value[end - 1] == ' ')) {
        end--
    }
    return value.substring(0, end)
}

private fun randomExportName(): String = UUID.randomUUID().toString() + P12_SUFFIX
