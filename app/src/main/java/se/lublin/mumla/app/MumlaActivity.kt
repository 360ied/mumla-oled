/*
 * Copyright (C) 2014 Andrew Comminos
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

package se.lublin.mumla.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.os.BundleCompat
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.net.MalformedURLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import se.lublin.humla.model.Server
import se.lublin.humla.util.MumbleURLParser
import se.lublin.mumla.R
import se.lublin.mumla.Settings
import se.lublin.mumla.container
import se.lublin.mumla.preference.generateClientCertificate
import se.lublin.mumla.ui.App
import se.lublin.mumla.ui.AppState
import se.lublin.mumla.ui.EditAction
import se.lublin.mumla.ui.EditRequest
import se.lublin.mumla.ui.MumlaTheme
import se.lublin.mumla.ui.Nav
import se.lublin.mumla.ui.Screen
import se.lublin.mumla.ui.mainViewModel

/**
 * The one activity. The UI is Compose; this class keeps what belongs to
 * the window: keys, volume stream, stay-awake, permissions, and intents.
 */
class MumlaActivity : AppCompatActivity() {

    private val viewModel: MainViewModel by viewModels {
        viewModelFactory { initializer { container.mainViewModel(applicationContext) } }
    }

    private lateinit var app: AppState

    private var mServerPendingPerm: Server? = null
    private var mPermPostNotificationsAsked = false
    private var mPermBluetoothAsked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        MumlaApplication.applyTheme(this)
        super.onCreate(savedInstanceState)
        val settings = container.settingsRepository
        val saved = savedInstanceState?.getStringArray(STATE_SCREENS)?.mapNotNull { name ->
            Screen.entries.firstOrNull { it.name == name }
        }
        val start = if (intent?.getBooleanExtra(EXTRA_SHOW_CHANNELS, false) == true) Screen.CHANNELS else Screen.SERVERS
        app = AppState(Nav(saved ?: listOf(start)))
        if (savedInstanceState != null) {
            mPermBluetoothAsked = savedInstanceState.getBoolean(STATE_BT_ASKED, false)
            mPermPostNotificationsAsked = savedInstanceState.getBoolean(STATE_POST_NOTIF_ASKED, false)
            mServerPendingPerm =
                BundleCompat.getParcelable(savedInstanceState, STATE_SERVER_PENDING, Server::class.java)
            savedInstanceState.getString(STATE_EDIT_ACTION)?.let { action ->
                app.edit = EditRequest(
                    BundleCompat.getParcelable(savedInstanceState, STATE_EDIT_SERVER, Server::class.java),
                    EditAction.valueOf(action),
                    ignoreTitle = savedInstanceState.getBoolean(STATE_EDIT_IGNORE_TITLE),
                    urlPassword = savedInstanceState.getBoolean(STATE_EDIT_URL_PASSWORD),
                )
            }
            app.switchTo = BundleCompat.getParcelable(savedInstanceState, STATE_SWITCH_TO, Server::class.java)
            app.firstRun = savedInstanceState.getBoolean(STATE_FIRST_RUN)
        } else {
            handleViewIntent(intent)
            if (settings.current.firstRun) {
                if (settings.current.certificateId >= 0) {
                    settings.edit { it.copy(firstRun = false) }
                } else {
                    app.firstRun = true
                }
            } else {
                viewModel.startCrashChecks()
            }
        }

        setContent {
            val prefs by container.settingsRepository.state.collectAsStateWithLifecycle()
            MumlaTheme(prefs.snapshot.theme) {
                App(
                    container = container,
                    app = app,
                    main = viewModel,
                    onConnect = ::connectToServer,
                    onServerEdited = ::onServerEdited,
                    onGenerateFirstCertificate = ::generateFirstCertificate,
                    onFirstRunDismissed = {
                        app.firstRun = false
                        settings.edit { it.copy(firstRun = false) }
                    },
                )
            }
        }

        val runtime = container.runtime
        val repository = container.settingsRepository
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // A switch confirmed just before leaving connects on return.
                viewModel.onActivityStarted()
                try {
                    launch {
                        repository.state.map { it.snapshot.stayAwake }.distinctUntilChanged().collect { stayAwake ->
                            if (stayAwake) {
                                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            } else {
                                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            }
                        }
                    }
                    // Volume keys follow the live route: the voice-call stream
                    // on voice routes, music on media routes.
                    runtime.routeState.map { runtime.isMediaRouteActive }.distinctUntilChanged().collect { media ->
                        volumeControlStream = if (media) AudioManager.STREAM_MUSIC else AudioManager.STREAM_VOICE_CALL
                    }
                } finally {
                    viewModel.onActivityStopped()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.setSuppressNotifications(true)
        viewModel.clearChatNotifications()
        viewModel.recheckCrashReports()
    }

    override fun onPause() {
        super.onPause()
        viewModel.dismissCrashPrompt()
        viewModel.talkKeyCancel()
        viewModel.dismissPermissionDenied()
        viewModel.setSuppressNotifications(false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArray(STATE_SCREENS, app.nav.stack.map { it.name }.toTypedArray())
        outState.putBoolean(STATE_BT_ASKED, mPermBluetoothAsked)
        outState.putBoolean(STATE_POST_NOTIF_ASKED, mPermPostNotificationsAsked)
        outState.putParcelable(STATE_SERVER_PENDING, mServerPendingPerm)
        app.edit?.let { edit ->
            outState.putString(STATE_EDIT_ACTION, edit.action.name)
            outState.putParcelable(STATE_EDIT_SERVER, edit.server)
            outState.putBoolean(STATE_EDIT_IGNORE_TITLE, edit.ignoreTitle)
            outState.putBoolean(STATE_EDIT_URL_PASSWORD, edit.urlPassword)
        }
        outState.putParcelable(STATE_SWITCH_TO, app.switchTo)
        outState.putBoolean(STATE_FIRST_RUN, app.firstRun)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // singleTop: links opened while the activity is running arrive here.
        setIntent(intent)
        handleViewIntent(intent)
    }

    /** A `mumble://` link opens the connect dialog; an embedded password is flagged. */
    private fun handleViewIntent(intent: Intent?) {
        if (intent == null || Intent.ACTION_VIEW != intent.action) return
        try {
            val server = MumbleURLParser.parseURL(intent.dataString)
            app.edit = EditRequest(server, EditAction.CONNECT, ignoreTitle = true, urlPassword = !server.password.isNullOrEmpty())
        } catch (e: MalformedURLException) {
            Toast.makeText(this, getString(R.string.mumble_url_parse_failed), Toast.LENGTH_LONG).show()
            Log.w(TAG, "Could not parse Mumble URL", e)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (Settings.isPttKeyBound(container.settingsRepository.current.talkKey, keyCode)) {
            viewModel.talkKeyDown()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (Settings.isPttKeyBound(container.settingsRepository.current.talkKey, keyCode)) {
            viewModel.talkKeyUp()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) viewModel.talkKeyCancel()
    }

    private fun generateFirstCertificate() {
        val settings = container.settingsRepository
        app.firstRun = false
        settings.edit { it.copy(firstRun = false) }
        app.generating = true
        val appContext = applicationContext
        container.appScope.launch {
            val result = generateClientCertificate(appContext)
            withContext(Dispatchers.Main.immediate) {
                app.generating = false
                if (result != null) {
                    settings.edit { it.copy(certificateId = result.id) }
                } else if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MumlaActivity, R.string.generateCertFailure, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun onServerEdited(action: EditAction, server: Server) {
        val database = container.database
        when (action) {
            EditAction.ADD -> lifecycleScope.launch {
                database.addServer(server)
                app.serversVersion++
            }
            EditAction.EDIT -> lifecycleScope.launch {
                database.updateServer(server)
                app.serversVersion++
            }
            EditAction.CONNECT -> connectToServer(server)
        }
    }

    private fun connectToServer(server: Server) {
        mServerPendingPerm = server
        connectToServerWithPerm()
    }

    // InlinedApi: POST_NOTIFICATIONS (33) is referenced below behind an SDK_INT guard.
    @SuppressLint("InlinedApi")
    private fun connectToServerWithPerm() {
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), PERMISSIONS_REQUEST_RECORD_AUDIO)
            return
        }
        if (container.settingsRepository.current.bluetoothHeadset && !granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            if (!mPermBluetoothAsked) {
                // The asked-flag, not the rationale, tells first use from
                // permanent denial.
                mPermBluetoothAsked = true
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.BLUETOOTH_CONNECT),
                    PERMISSIONS_REQUEST_BLUETOOTH_CONNECT,
                )
                return
            }
            // Asked before and still denied: continue on phone audio.
            revertBluetooth()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !mPermPostNotificationsAsked) {
            // Mark asked before requesting: a cancelled dialog must not loop.
            mPermPostNotificationsAsked = true
            if (!granted(Manifest.permission.POST_NOTIFICATIONS)) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    PERMISSIONS_REQUEST_POST_NOTIFICATIONS,
                )
                return
            }
        }
        val pending = mServerPendingPerm
        if (pending == null) {
            Log.w(TAG, "No pending server after getting permissions")
            return
        }
        mServerPendingPerm = null
        when (viewModel.connect(pending)) {
            ConnectRequest.STARTED -> Unit
            ConnectRequest.ALREADY_CONNECTED -> toast(R.string.already_connected, Toast.LENGTH_SHORT)
            ConnectRequest.CONNECTING_SAME -> toast(R.string.mumlaConnecting, Toast.LENGTH_SHORT)
            ConnectRequest.CONNECTING_OTHER -> toast(R.string.already_connecting, Toast.LENGTH_LONG)
            ConnectRequest.SWITCH_CONFIRM -> app.switchTo = pending
        }
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun toast(res: Int, length: Int) = Toast.makeText(this, res, length).show()

    private fun revertBluetooth() {
        container.settingsRepository.edit { it.copy(bluetoothHeadset = false) }
        toast(R.string.grant_perm_bluetooth, Toast.LENGTH_LONG)
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val grantedNow = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            PERMISSIONS_REQUEST_RECORD_AUDIO ->
                if (grantedNow) connectToServerWithPerm() else toast(R.string.grant_perm_microphone, Toast.LENGTH_LONG)
            PERMISSIONS_REQUEST_BLUETOOTH_CONNECT -> {
                if (mServerPendingPerm == null) return
                // Denied or dismissed: continue this connect on phone audio.
                if (!grantedNow) revertBluetooth()
                connectToServerWithPerm()
            }
            PERMISSIONS_REQUEST_POST_NOTIFICATIONS -> {
                if (grantResults.isNotEmpty() && !grantedNow &&
                    ActivityCompat.shouldShowRequestPermissionRationale(this, Manifest.permission.POST_NOTIFICATIONS)
                ) {
                    toast(R.string.grant_perm_notifications, Toast.LENGTH_LONG)
                }
                connectToServerWithPerm()
            }
        }
    }

    companion object {
        private val TAG: String = MumlaActivity::class.java.name

        /** Open on the channel list, as notifications do. */
        const val EXTRA_SHOW_CHANNELS = "show_channels"

        private const val PERMISSIONS_REQUEST_RECORD_AUDIO = 1
        private const val PERMISSIONS_REQUEST_POST_NOTIFICATIONS = 2
        private const val PERMISSIONS_REQUEST_BLUETOOTH_CONNECT = 3
        private const val STATE_SCREENS = "screens"
        private const val STATE_SERVER_PENDING = "server_pending"
        private const val STATE_POST_NOTIF_ASKED = "post_notif_asked"
        private const val STATE_BT_ASKED = "bt_asked"
        private const val STATE_EDIT_ACTION = "edit_action"
        private const val STATE_EDIT_SERVER = "edit_server"
        private const val STATE_EDIT_IGNORE_TITLE = "edit_ignore_title"
        private const val STATE_EDIT_URL_PASSWORD = "edit_url_password"
        private const val STATE_SWITCH_TO = "switch_to"
        private const val STATE_FIRST_RUN = "first_run"
    }
}
