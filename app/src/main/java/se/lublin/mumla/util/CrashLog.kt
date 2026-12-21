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

package se.lublin.mumla.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import se.lublin.mumla.BuildConfig

/**
 * Local crash reports as plain-text files the user can read and share.
 * Java crashes are written by the uncaught-exception handler; native crashes
 * and ANRs come from the system's exit history when the UI next checks.
 */
object CrashLog {
    private const val TAG = "CrashLog"
    private const val DIR = "crashes"
    private const val PREFS = "crash_log"
    private const val KEY_EXIT_WATERMARK = "exit_watermark"
    private const val KEY_LAST_SEEN = "last_seen"
    private const val MAX_REPORTS = 8
    private const val MAX_TRACE_BYTES = 256 * 1024

    enum class Kind { JAVA, NATIVE, ANR }

    class Report(val file: File) {
        val id: String get() = file.nameWithoutExtension
        val time: Long get() = id.substringBefore('-').toLongOrNull() ?: file.lastModified()
        val kind: Kind get() = Kind.entries.firstOrNull { id.endsWith("-" + it.name.lowercase()) } ?: Kind.JAVA
    }

    fun dir(context: Context): File = File(context.filesDir, DIR)

    /** Call first in `Application.onCreate`. */
    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val trace = StringWriter().also { throwable.printStackTrace(PrintWriter(it)) }
                write(app, System.currentTimeMillis(), Kind.JAVA, "Thread: ${thread.name}\n\n$trace")
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /**
     * Records native crashes and ANRs the system saw since the last call.
     * Idempotent: a report's file name is its exit timestamp and kind.
     */
    fun recordExits(context: Context) {
        try {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val since = prefs.getLong(KEY_EXIT_WATERMARK, 0L)
            val exits = context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(context.packageName, 0, 0)
                .filter { it.timestamp > since }
            for (info in exits) {
                val kind = when (info.reason) {
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> Kind.NATIVE
                    ApplicationExitInfo.REASON_ANR -> Kind.ANR
                    else -> continue
                }
                // Bounded read by hand: InputStream.readNBytes is API 33.
                val trace = info.traceInputStream?.use { stream ->
                    val buf = ByteArray(MAX_TRACE_BYTES)
                    var n = 0
                    while (n < buf.size) {
                        val r = stream.read(buf, n, buf.size - n)
                        if (r < 0) break
                        n += r
                    }
                    String(buf, 0, n)
                }.orEmpty()
                write(context, info.timestamp, kind, "${info.description.orEmpty()}\n\n$trace")
            }
            exits.maxOfOrNull { it.timestamp }?.let { prefs.edit().putLong(KEY_EXIT_WATERMARK, it).apply() }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read exit history", e)
        }
    }

    /** Newest first. */
    fun list(context: Context): List<Report> =
        dir(context).listFiles { f -> f.name.endsWith(".txt") }.orEmpty()
            .map(::Report).sortedByDescending { it.time }

    fun deleteAll(context: Context) {
        dir(context).listFiles()?.forEach { it.delete() }
    }

    /** The newest report the user has not been prompted about, if any. */
    fun newestUnseen(context: Context): Report? {
        val newest = list(context).firstOrNull() ?: return null
        val seen = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST_SEEN, null)
        return newest.takeIf { it.id != seen }
    }

    fun markSeen(context: Context, id: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_LAST_SEEN, id).apply()
    }

    internal fun write(context: Context, time: Long, kind: Kind, body: String) {
        val dir = dir(context).apply { mkdirs() }
        val header = "Mumla OLED ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), " +
            "Android ${Build.VERSION.RELEASE}, ${Build.MODEL}, ${Build.SUPPORTED_ABIS.firstOrNull()}\n" +
            "${kind.name} crash at ${java.time.Instant.ofEpochMilli(time)}\n\n"
        File(dir, "$time-${kind.name.lowercase()}.txt").writeText(header + CrashReportScrubber.scrub(body))
        list(context).drop(MAX_REPORTS).forEach { it.file.delete() }
    }
}
