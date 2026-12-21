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

package se.lublin.mumla.preference

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.DateFormat
import java.util.Date
import se.lublin.humla.audio.NativeCrashTest
import se.lublin.mumla.R
import se.lublin.mumla.util.CrashLog

/** Lists local crash reports; each can be read, shared, or deleted. */
class CrashReportsFragment : MumlaPreferenceFragment() {

    override fun onCreateMumlaPreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.settings_crash_reports, rootKey)
        findPreference<Preference>("crash_delete_all")?.setOnPreferenceClickListener {
            CrashLog.deleteAll(requireContext())
            refreshList()
            true
        }
        onClick("crash_test_java") { throw RuntimeException("Crash-test Java throw") }
        onClick("crash_test_native") { NativeCrashTest.nativeCrash() }
        // Posted so the freeze starts after the dialog closes; well past the ANR threshold.
        onClick("crash_test_anr") { requireView().post { Thread.sleep(ANR_FREEZE_MS) } }
    }

    override fun onResume() {
        super.onResume()
        refreshList()
    }

    private fun onClick(key: String, test: () -> Unit) {
        findPreference<Preference>(key)?.setOnPreferenceClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setMessage(R.string.crash_confirm)
                .setPositiveButton(R.string.confirm) { _, _ -> test() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }
    }

    private fun refreshList() {
        val category = findPreference<PreferenceCategory>("crash_list_category") ?: return
        category.removeAll()
        val reports = CrashLog.list(requireContext())
        if (reports.isEmpty()) {
            category.addPreference(Preference(requireContext()).apply {
                title = getString(R.string.crash_reports_empty)
                isSelectable = false
            })
        }
        val format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        for (report in reports) {
            category.addPreference(Preference(requireContext()).apply {
                title = getString(R.string.crash_row, format.format(Date(report.time)), kindName(report.kind))
                setOnPreferenceClickListener {
                    showDetail(report)
                    true
                }
            })
        }
    }

    private fun showDetail(report: CrashLog.Report) {
        val text = report.file.readText()
        val preview = if (text.length > PREVIEW_CHARS) text.take(PREVIEW_CHARS) + "\n…" else text
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(kindName(report.kind))
            .setMessage(getString(R.string.crash_public_warning) + "\n\n" + preview)
            .setPositiveButton(R.string.share) { _, _ -> share(report) }
            .setNegativeButton(R.string.delete) { _, _ ->
                report.file.delete()
                refreshList()
            }
            .setNeutralButton(R.string.close, null)
            .show()
        dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }

    private fun share(report: CrashLog.Report) {
        val context = requireContext()
        val uri = FileProvider.getUriForFile(context, context.packageName + ".crashreports", report.file)
        val intent = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(intent, getString(R.string.share)))
    }

    private fun kindName(kind: CrashLog.Kind): String = getString(
        when (kind) {
            CrashLog.Kind.JAVA -> R.string.crash_reason_crash
            CrashLog.Kind.NATIVE -> R.string.crash_reason_native
            CrashLog.Kind.ANR -> R.string.crash_reason_anr
        }
    )

    private companion object {
        const val ANR_FREEZE_MS = 15_000L
        const val PREVIEW_CHARS = 16_000
    }
}
