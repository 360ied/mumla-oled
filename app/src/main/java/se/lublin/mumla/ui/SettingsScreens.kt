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

package se.lublin.mumla.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import se.lublin.humla.audio.NativeCrashTest
import se.lublin.mumla.AppContainer
import se.lublin.mumla.BuildConfig
import se.lublin.mumla.PrefSnapshot
import se.lublin.mumla.R
import se.lublin.mumla.Settings
import se.lublin.mumla.db.DatabaseCertificate
import se.lublin.mumla.preference.generateClientCertificate
import se.lublin.mumla.preference.isPasswordFailure
import se.lublin.mumla.preference.openKeystore
import se.lublin.mumla.preference.readCertificate
import se.lublin.mumla.preference.sanitizeExportFilename
import se.lublin.mumla.util.CrashLog
import se.lublin.mumla.util.MumlaTrustStore

private const val TAG = "SettingsScreens"

/** The settings pages, each a screen of its own under the root list. */
enum class SettingsPage(val title: Int) {
    GENERAL(R.string.general),
    AUTHENTICATION(R.string.authentication),
    AUDIO(R.string.audio),
    APPEARANCE(R.string.appearance),
    ABOUT(R.string.about),
}

@Composable
fun SettingsRoot(onOpen: (SettingsPage) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        for (page in SettingsPage.entries) {
            Pref(stringResource(page.title)) { onOpen(page) }
        }
    }
}

@Composable
fun SettingsPageScreen(container: AppContainer, page: SettingsPage, onCrashReports: () -> Unit) {
    val prefs by container.settingsRepository.state.collectAsStateWithLifecycle()
    val s = prefs.snapshot
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        when (page) {
            SettingsPage.GENERAL -> GeneralPage(container, s)
            SettingsPage.AUTHENTICATION -> AuthenticationPage(container, s)
            SettingsPage.AUDIO -> AudioPage(container, s)
            SettingsPage.APPEARANCE -> AppearancePage(container, s)
            SettingsPage.ABOUT -> AboutPage(onCrashReports)
        }
    }
}

// Building blocks.

@Composable
private fun Pref(title: String, summary: String? = null, enabled: Boolean = true, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        val alpha = if (enabled) 1f else 0.38f
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface.copy(alpha))
        if (summary != null) {
            Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha))
        }
    }
}

@Composable
private fun Category(title: String) {
    HorizontalDivider()
    Text(
        title,
        Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun SwitchPref(title: Int, summary: Int?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onChange(!checked) }
            .padding(end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Pref(stringResource(title), summary?.let { stringResource(it) }, enabled) { onChange(!checked) }
        }
        Switch(checked, onChange, enabled = enabled)
    }
}

/** A single choice in a dialog; the summary shows the chosen entry. */
@Composable
private fun ListPref(
    title: String,
    entries: List<String>,
    values: List<String>,
    value: String?,
    summary: String? = null,
    enabled: Boolean = true,
    onChange: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val index = values.indexOf(value)
    Pref(title, summary ?: entries.getOrNull(index), enabled) { open = true }
    if (open) {
        ChoiceDialog(title, entries, index, onDismiss = { open = false }) { onChange(values[it]) }
    }
}

@Composable
private fun ListPref(title: Int, entries: Int, values: Int, value: String, summary: Int? = null, enabled: Boolean = true, onChange: (String) -> Unit) {
    ListPref(
        stringResource(title),
        stringArrayResource(entries).toList(),
        stringArrayResource(values).toList(),
        value,
        summary?.let { stringResource(it) },
        enabled,
        onChange,
    )
}

@Composable
private fun ChoiceDialog(title: String, entries: List<String>, selected: Int, onDismiss: () -> Unit, onChoose: (Int) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn {
                itemsIndexed(entries) { i, entry ->
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            onChoose(i)
                            onDismiss()
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(i == selected, null, Modifier.padding(12.dp))
                        Text(entry)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { CancelButton(onDismiss) },
    )
}

/** A number picked on a slider in a dialog. */
@Composable
private fun SliderPref(title: Int, summary: Int, value: Int, range: IntRange, unit: String, onChange: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Pref(stringResource(title), stringResource(summary)) { open = true }
    if (!open) return
    var current by remember { mutableIntStateOf(value.coerceIn(range)) }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(title)) },
        text = {
            Column {
                Text("$current $unit")
                Slider(
                    value = current.toFloat(),
                    onValueChange = { current = it.toInt() },
                    valueRange = range.first.toFloat()..range.last.toFloat(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onChange(current)
                open = false
            }) { Text(stringResource(android.R.string.ok)) }
        },
        dismissButton = { CancelButton { open = false } },
    )
}

private fun Context.toast(res: Int, vararg args: Any) =
    Toast.makeText(this, getString(res, *args), Toast.LENGTH_LONG).show()

// Pages.

@Composable
private fun GeneralPage(container: AppContainer, s: PrefSnapshot) {
    val repo = container.settingsRepository
    val context = LocalContext.current
    SwitchPref(R.string.chatNotifications, R.string.chatNotificationsSum, s.chatNotify) { v -> repo.edit { it.copy(chatNotify = v) } }
    SwitchPref(R.string.pref_talk_broadcast_title, R.string.pref_talk_broadcast_summary, s.allowTalkBroadcast) { v ->
        repo.edit { it.copy(allowTalkBroadcast = v) }
    }
    ListPref(R.string.pref_notification_style, R.array.notificationStyleNames, R.array.notificationStyleValues, s.notificationStyle) { v ->
        repo.edit { it.copy(notificationStyle = v) }
    }
    val media = s.notificationStyle == Settings.NOTIFICATION_STYLE_MEDIA
    SwitchPref(R.string.pref_media_key_mute, R.string.pref_media_key_mute_sum, s.mediaKeyMute, media) { v ->
        repo.edit { it.copy(mediaKeyMute = v) }
    }
    SwitchPref(R.string.pref_media_key_mute_tts, R.string.pref_media_key_mute_tts_sum, s.mediaKeyMuteTts, media && s.mediaKeyMute) { v ->
        repo.edit { it.copy(mediaKeyMuteTts = v) }
    }
    SwitchPref(R.string.stay_awake, R.string.stay_awake_sum, s.stayAwake) { v -> repo.edit { it.copy(stayAwake = v) } }
    SwitchPref(R.string.useTts, R.string.useTtsSum, s.useTts) { v -> repo.edit { it.copy(useTts = v) } }
    val engines = remember { ttsEngines(context) }
    if (engines.size <= 1) {
        Pref(stringResource(R.string.ttsEngine), stringResource(R.string.ttsEngineNoneAvailable), enabled = false) {}
    } else {
        val systemDefault = remember {
            android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.TTS_DEFAULT_SYNTH)
        }
        val suffix = stringResource(R.string.ttsEngineDefaultSuffix)
        val labels = listOf(stringResource(R.string.ttsEngineSystemDefault)) +
            engines.map { (name, label) -> if (name == systemDefault) "$label $suffix" else label }
        val values = listOf(Settings.TTS_ENGINE_SYSTEM_DEFAULT) + engines.map { it.first }
        val current = s.ttsEngine?.takeIf { it in values } ?: Settings.TTS_ENGINE_SYSTEM_DEFAULT
        val label = labels[values.indexOf(current)]
        ListPref(stringResource(R.string.ttsEngine), labels, values, current, stringResource(R.string.ttsEngineSum, label)) {
            container.settingsRepository.edit { prefs -> prefs.copy(ttsEngine = it) }
        }
    }
    SwitchPref(R.string.shortTtsMessages, R.string.shortTtsMessagesSum, s.shortTtsMessages) { v -> repo.edit { it.copy(shortTtsMessages = v) } }
    SwitchPref(R.string.ttsJoinLeave, R.string.ttsJoinLeaveSum, s.ttsJoinLeave, s.useTts) { v -> repo.edit { it.copy(ttsJoinLeave = v) } }
    SwitchPref(R.string.forceTcp, R.string.forceTcpSum, s.forceTcp) { v -> repo.edit { it.copy(forceTcp = v) } }
    SwitchPref(R.string.pref_start_up_in_pinned_mode, R.string.pref_start_upIn_pinned_mode_sum, s.startUpInPinnedMode) { v ->
        repo.edit { it.copy(startUpInPinnedMode = v) }
    }
}

/** Installed TTS engines as (package, label), sorted by label. */
private fun ttsEngines(context: Context): List<Pair<String, String>> {
    val pm = context.packageManager
    return pm.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
        .mapNotNull { it.serviceInfo }
        .distinctBy { it.packageName }
        .map { it.packageName to (it.loadLabel(pm)?.toString() ?: it.packageName) }
        .sortedWith { a, b -> a.second.compareTo(b.second, ignoreCase = true) }
}

@Composable
private fun AudioPage(container: AppContainer, s: PrefSnapshot) {
    val repo = container.settingsRepository
    ListPref(R.string.audioInputMethod, R.array.audioInputNames, R.array.audioInputValues, s.audioInputMethod, R.string.audioInputMethodSum) { v ->
        repo.edit { it.copy(audioInputMethod = v) }
    }
    SwitchPref(R.string.handsetMode, R.string.handsetModeSum, s.handsetMode) { v -> repo.edit { it.copy(handsetMode = v) } }
    // Handset mode plays on the earpiece, which needs call mode.
    SwitchPref(R.string.speakerCallMode, R.string.speakerCallModeSum, s.speakerCallMode, !s.handsetMode) { v ->
        repo.edit { it.copy(speakerCallMode = v) }
    }
    SwitchPref(R.string.bluetoothHeadset, R.string.bluetoothHeadsetSum, s.bluetoothHeadset) { v -> repo.edit { it.copy(bluetoothHeadset = v) } }
    SliderPref(R.string.audioInputVolume, R.string.audioInputVolumeSum, s.inputVolume, 0..200, "%") { v -> repo.edit { it.copy(inputVolume = v) } }
    Category(stringResource(R.string.voiceActivitySettings))
    SliderPref(R.string.detectionThreshold, R.string.detectionThresholdSum, s.vadThreshold, 0..100, "%") { v -> repo.edit { it.copy(vadThreshold = v) } }
    Category(stringResource(R.string.pttSettings))
    TalkKeyPref(s.talkKey) { v -> repo.edit { it.copy(talkKey = v) } }
    ListPref(R.string.hotCorner, R.array.hotCornerNames, R.array.hotCornerValues, s.hotCorner, R.string.hotCornerSum) { v ->
        repo.edit { it.copy(hotCorner = v) }
    }
    SwitchPref(R.string.pttSound, R.string.pttSoundSum, s.pttSound) { v -> repo.edit { it.copy(pttSound = v) } }
    SwitchPref(R.string.hidePtt, R.string.hidePttSum, s.hidePtt) { v -> repo.edit { it.copy(hidePtt = v) } }
    SwitchPref(R.string.togglePtt, R.string.togglePttSum, s.togglePtt) { v -> repo.edit { it.copy(togglePtt = v) } }
    SwitchPref(R.string.halfDuplex, R.string.halfDuplexSum, s.halfDuplex) { v -> repo.edit { it.copy(halfDuplex = v) } }
    Category(stringResource(R.string.advancedAudio))
    SliderPref(R.string.inputQuality, R.string.inputQualitySum, s.inputBitrate / 1000, 8..192, "kbps") { v ->
        repo.edit { it.copy(inputBitrate = v * 1000) }
    }
    ListPref(R.string.audio_per_packet, R.array.audio_per_packet_names, R.array.audio_per_packet_values, s.audioPerPacket, R.string.audio_per_packet_sum) { v ->
        repo.edit { it.copy(audioPerPacket = v) }
    }
    SwitchPref(R.string.adaptive_leveler, R.string.adaptive_leveler_sum, s.adaptiveLeveler) { v -> repo.edit { it.copy(adaptiveLeveler = v) } }
}

private fun keyName(code: Int): String? {
    if (code <= KeyEvent.KEYCODE_UNKNOWN) return null
    return KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
}

/** Press any key to bind it as push-to-talk. */
@Composable
private fun TalkKeyPref(value: Int, onChange: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Pref(stringResource(R.string.pttKey), stringResource(R.string.pttKeySum)) { open = true }
    if (!open) return
    var current by remember { mutableIntStateOf(value) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.pttKey)) },
        text = {
            Text(
                keyName(current) ?: stringResource(R.string.no_ptt_key),
                Modifier
                    .fillMaxWidth()
                    .focusRequester(focus)
                    .focusable()
                    .onKeyEvent { event ->
                        val code = event.key.nativeKeyCode
                        if (event.type != KeyEventType.KeyDown || code == KeyEvent.KEYCODE_BACK) return@onKeyEvent false
                        if (code > KeyEvent.KEYCODE_UNKNOWN) current = code
                        true
                    }
                    .padding(16.dp),
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        confirmButton = {
            TextButton(onClick = {
                onChange(current)
                open = false
            }) { Text(stringResource(android.R.string.ok)) }
        },
        dismissButton = {
            TextButton(onClick = {
                onChange(Settings.DEFAULT_PUSH_KEY)
                open = false
            }) { Text(stringResource(R.string.reset_key)) }
        },
    )
}

@Composable
private fun AppearancePage(container: AppContainer, s: PrefSnapshot) {
    val repo = container.settingsRepository
    ListPref(R.string.theme, R.array.themeNames, R.array.themeValues, s.theme) { v -> repo.edit { it.copy(theme = v) } }
    val codes = stringArrayResource(R.array.languageValues).toList()
    val names = listOf(stringResource(R.string.language_system)) +
        codes.map { Locale.forLanguageTag(it).let { locale -> locale.getDisplayName(locale) } }
    ListPref(stringResource(R.string.language), names, listOf(Settings.DEFAULT_LANGUAGE) + codes, s.language) { v ->
        repo.edit { it.copy(language = v) }
    }
    SwitchPref(R.string.pref_show_user_count, R.string.pref_show_user_count_summary, s.showUserCount) { v ->
        repo.edit { it.copy(showUserCount = v) }
    }
    SwitchPref(R.string.pref_overlay, R.string.pref_overlay_summary, s.overlayShown) { v -> container.overlay.setShown(v) }
    SwitchPref(
        R.string.pref_overlay_hide_in_channels,
        R.string.pref_overlay_hide_in_channels_summary,
        s.overlayHiddenInChannels,
        enabled = s.overlayShown,
    ) { v -> repo.edit { it.copy(overlayHiddenInChannels = v) } }
    ListPref(
        R.string.pref_overlay_placement,
        R.array.overlayPlacementNames,
        R.array.overlayPlacementValues,
        s.overlayPlacement,
        enabled = s.overlayShown,
    ) { v -> repo.edit { it.copy(overlayPlacement = v) } }
    SliderPref(
        R.string.pttButtonHeight,
        R.string.pttButtonHeightSum,
        s.pttButtonHeight,
        Settings.MIN_PTT_BUTTON_HEIGHT..Settings.MAX_PTT_BUTTON_HEIGHT,
        "dp",
    ) { v -> repo.edit { it.copy(pttButtonHeight = v) } }
}

@Composable
private fun AboutPage(onCrashReports: () -> Unit) {
    val context = LocalContext.current
    fun open(link: Int) = {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(context.getString(link))))
    }
    Pref(stringResource(R.string.app_name), stringResource(R.string.copyright), onClick = open(R.string.project_link))
    Pref(
        stringResource(R.string.version),
        String.format("%s (code %s)\nFOSS flavor", BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
    ) {}
    Pref(stringResource(R.string.app_news), stringResource(R.string.app_news_summary), onClick = open(R.string.releases_link))
    Pref(stringResource(R.string.crash_reports), stringResource(R.string.crash_reports_summary), onClick = onCrashReports)
    Pref(stringResource(R.string.acknowledgements), stringResource(R.string.acknowledgementsSum), onClick = open(R.string.acknowledgements_link))
    Category(stringResource(R.string.licenses))
    Pref(stringResource(R.string.license_gplv3), onClick = open(R.string.license_gplv3_link))
    Pref(stringResource(R.string.license_apache2), onClick = open(R.string.license_apache2_link))
}

// Authentication and certificates.

private sealed interface AuthDialog {
    data object Generating : AuthDialog
    data class Generated(val name: String) : AuthDialog
    data class Select(val certificates: List<DatabaseCertificate>) : AuthDialog
    data class Export(val certificates: List<DatabaseCertificate>) : AuthDialog
    data class Password(val name: String, val bytes: ByteArray, val retry: Boolean) : AuthDialog
    data object Username : AuthDialog
}

@Composable
private fun AuthenticationPage(container: AppContainer, s: PrefSnapshot) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = container.settingsRepository
    val database = container.database
    var dialog by remember { mutableStateOf<AuthDialog?>(null) }
    var exporting by remember { mutableStateOf<DatabaseCertificate?>(null) }
    var importing by remember { mutableStateOf(false) }

    /** Stores a PKCS#12 file if [password] opens it, else asks for one. */
    fun import(name: String, bytes: ByteArray, password: String, retry: Boolean) {
        if (importing) return
        importing = true
        scope.launch {
            try {
                val opened = withContext(Dispatchers.IO) {
                    try {
                        openKeystore(bytes, password.toCharArray())
                        null
                    } catch (e: Exception) {
                        e
                    }
                }
                if (opened != null) {
                    if (isPasswordFailure(opened)) {
                        dialog = AuthDialog.Password(name, bytes, retry)
                    } else {
                        Log.w(TAG, "Certificate keystore could not be opened", opened)
                        dialog = null
                        context.toast(R.string.invalid_certificate)
                    }
                    return@launch
                }
                dialog = null
                val certificate = database.addCertificate(name, bytes, password.ifEmpty { null })
                if (certificate != null && certificate.id >= 0) {
                    settings.edit { it.copy(certificateId = certificate.id) }
                    context.toast(R.string.certificate_import_success, name)
                } else {
                    context.toast(R.string.certificate_load_failed)
                }
            } finally {
                importing = false
            }
        }
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                try {
                    readCertificate(context, uri)
                } catch (e: IOException) {
                    Log.w(TAG, "Could not read picked certificate", e)
                    null
                }
            }
            if (picked == null) {
                context.toast(R.string.invalid_certificate)
            } else {
                import(picked.first, picked.second, "", retry = false)
            }
        }
    }

    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-pkcs12")) { uri ->
        val certificate = exporting
        exporting = null
        if (uri == null || certificate == null) return@rememberLauncherForActivityResult
        scope.launch {
            val data = database.getCertificateData(certificate.id)
            val written = data != null && withContext(Dispatchers.IO) {
                try {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(data) } != null
                } catch (e: IOException) {
                    Log.w(TAG, "Failed to write exported certificate", e)
                    false
                }
            }
            if (written) {
                val name = androidx.documentfile.provider.DocumentFile.fromSingleUri(context, uri)?.name ?: "<unknown>"
                context.toast(R.string.export_success, name)
            } else {
                context.toast(R.string.error_writing_to_storage)
            }
        }
    }

    Pref(stringResource(R.string.certificateGenerate), stringResource(R.string.certificateGenerateSum)) {
        dialog = AuthDialog.Generating
        scope.launch {
            val result = generateClientCertificate(context.applicationContext)
            if (result == null) {
                dialog = null
                Toast.makeText(context, R.string.generateCertFailure, Toast.LENGTH_SHORT).show()
            } else {
                settings.edit { it.copy(certificateId = result.id) }
                dialog = AuthDialog.Generated(result.name)
            }
        }
    }
    Pref(stringResource(R.string.pref_certificate_title), stringResource(R.string.pref_certificate_summary)) {
        scope.launch { dialog = AuthDialog.Select(database.getCertificates()) }
    }
    Pref(stringResource(R.string.pref_import_certificate_title), stringResource(R.string.pref_import_certificate_summary)) {
        importer.launch("*/*")
    }
    Pref(stringResource(R.string.pref_export_certificate_title), stringResource(R.string.pref_export_certificate_summary)) {
        scope.launch { dialog = AuthDialog.Export(database.getCertificates()) }
    }
    Pref(stringResource(R.string.clearServerCertificates), stringResource(R.string.clearServerCertificatesSum)) {
        MumlaTrustStore.clearTrustStore(context)
        context.toast(R.string.trust_cleared)
    }
    Pref(stringResource(R.string.defaultUsername), s.defaultUsername) { dialog = AuthDialog.Username }

    when (val d = dialog) {
        null -> Unit
        AuthDialog.Generating -> ProgressDialog(stringResource(R.string.generateCertProgress))
        is AuthDialog.Generated -> AlertDialog(
            onDismissRequest = { dialog = null },
            text = { Text(stringResource(R.string.generateCertSuccess, d.name)) },
            confirmButton = { TextButton(onClick = { dialog = null }) { Text(stringResource(android.R.string.ok)) } },
        )
        is AuthDialog.Select -> {
            val names = listOf(stringResource(R.string.no_certificate)) + d.certificates.map { it.name }
            val selected = if (s.certificateId < 0) {
                0
            } else {
                d.certificates.indexOfFirst { it.id == s.certificateId }.let { if (it < 0) -1 else it + 1 }
            }
            ChoiceDialog(stringResource(R.string.pref_certificate_title), names, selected, { dialog = null }) { i ->
                val id = if (i == 0) Settings.NO_CERTIFICATE else d.certificates[i - 1].id
                settings.edit { it.copy(certificateId = id) }
            }
        }
        is AuthDialog.Export -> ChoiceDialog(
            stringResource(R.string.pref_export_certificate_title),
            d.certificates.map { it.name },
            -1,
            { dialog = null },
        ) { i ->
            val certificate = d.certificates[i]
            exporting = certificate
            exporter.launch(sanitizeExportFilename(certificate.name))
        }
        is AuthDialog.Password -> {
            var password by remember(d) { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.decrypt_certificate)) },
                text = {
                    OutlinedTextField(
                        password,
                        { password = it },
                        label = { Text(stringResource(R.string.password)) },
                        isError = d.retry,
                        supportingText = if (d.retry) ({ Text(stringResource(R.string.invalid_password)) }) else null,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                    )
                },
                confirmButton = {
                    TextButton(onClick = { import(d.name, d.bytes, password, retry = true) }) {
                        Text(stringResource(android.R.string.ok))
                    }
                },
                dismissButton = { CancelButton { dialog = null } },
            )
        }
        AuthDialog.Username -> {
            var name by remember { mutableStateOf(s.defaultUsername) }
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.defaultUsername)) },
                text = { OutlinedTextField(name, { name = it }, singleLine = true) },
                confirmButton = {
                    TextButton(onClick = {
                        container.settingsRepository.edit { it.copy(defaultUsername = name) }
                        dialog = null
                    }) { Text(stringResource(android.R.string.ok)) }
                },
                dismissButton = { CancelButton { dialog = null } },
            )
        }
    }
}

// Crash reports.

private const val PREVIEW_CHARS = 16_000
private const val ANR_FREEZE_MS = 15_000L

@Composable
fun CrashReportsScreen() {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    val reports = remember(version) { CrashLog.list(context) }
    var shown by remember { mutableStateOf<CrashLog.Report?>(null) }
    var test by remember { mutableStateOf<(() -> Unit)?>(null) }
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Category(stringResource(R.string.crash_reports))
        if (reports.isEmpty()) {
            Pref(stringResource(R.string.crash_reports_empty), enabled = false) {}
        }
        for (report in reports) {
            Pref(stringResource(R.string.crash_row, format.format(Date(report.time)), kindName(report.kind))) { shown = report }
        }
        Pref(stringResource(R.string.crash_delete_all), stringResource(R.string.crash_delete_all_summary)) {
            CrashLog.deleteAll(context)
            version++
        }
        Category(stringResource(R.string.crash_test))
        Pref(stringResource(R.string.crash_test_java)) { test = { throw RuntimeException("Crash-test Java throw") } }
        Pref(stringResource(R.string.crash_test_native)) { test = { NativeCrashTest.nativeCrash() } }
        Pref(stringResource(R.string.crash_test_anr)) { test = { Thread.sleep(ANR_FREEZE_MS) } }
    }

    val report = shown
    if (report != null) {
        val text = remember(report) { report.file.readText() }
        val preview = if (text.length > PREVIEW_CHARS) text.take(PREVIEW_CHARS) + "\n…" else text
        AlertDialog(
            onDismissRequest = { shown = null },
            title = { Text(kindName(report.kind)) },
            text = {
                SelectionContainer(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.crash_public_warning) + "\n\n" + preview)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    shown = null
                    val uri = FileProvider.getUriForFile(context, context.packageName + ".crashreports", report.file)
                    val intent = Intent(Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.startActivity(Intent.createChooser(intent, context.getString(R.string.share)))
                }) { Text(stringResource(R.string.share)) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        report.file.delete()
                        shown = null
                        version++
                    }) { Text(stringResource(R.string.delete)) }
                    TextButton(onClick = { shown = null }) { Text(stringResource(R.string.close)) }
                }
            },
        )
    }
    val crash = test
    if (crash != null) {
        ConfirmDialog(stringResource(R.string.crash_confirm), onConfirm = crash, onDismiss = { test = null })
    }
}

@Composable
private fun kindName(kind: CrashLog.Kind): String = stringResource(
    when (kind) {
        CrashLog.Kind.JAVA -> R.string.crash_reason_crash
        CrashLog.Kind.NATIVE -> R.string.crash_reason_native
        CrashLog.Kind.ANR -> R.string.crash_reason_anr
    },
)
