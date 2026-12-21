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

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class CrashLogTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    @Test
    fun reportsListNewestFirstWithKind() {
        CrashLog.write(context, 1_000, CrashLog.Kind.JAVA, "first")
        CrashLog.write(context, 2_000, CrashLog.Kind.NATIVE, "second")
        val reports = CrashLog.list(context)
        assertEquals(listOf(2_000L, 1_000L), reports.map { it.time })
        assertEquals(CrashLog.Kind.NATIVE, reports[0].kind)
        assertTrue(reports[0].file.readText().contains("second"))
    }

    @Test
    fun onlyTheNewestReportsAreKept() {
        for (t in 1L..12L) CrashLog.write(context, t, CrashLog.Kind.ANR, "r$t")
        assertEquals((12L downTo 5L).toList(), CrashLog.list(context).map { it.time })
    }

    @Test
    fun promptsOnceForTheNewestReport() {
        CrashLog.write(context, 5_000, CrashLog.Kind.JAVA, "x")
        val newest = CrashLog.newestUnseen(context)!!
        CrashLog.markSeen(context, newest.id)
        assertNull(CrashLog.newestUnseen(context))
        CrashLog.write(context, 6_000, CrashLog.Kind.JAVA, "y")
        assertEquals(6_000L, CrashLog.newestUnseen(context)!!.time)
    }

    @Test
    fun credentialsAreScrubbed() {
        CrashLog.write(context, 7_000, CrashLog.Kind.JAVA, "mumble://u:pw@host password=hunter2")
        val text = CrashLog.list(context).first().file.readText()
        assertTrue(!text.contains("hunter2") && !text.contains("u:pw"))
    }
}
