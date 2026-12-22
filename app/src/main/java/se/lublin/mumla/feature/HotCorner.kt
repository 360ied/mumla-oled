/*
 * Copyright (C) 2014 Andrew Comminos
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

package se.lublin.mumla.feature

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.Toast
import androidx.appcompat.view.ContextThemeWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import se.lublin.humla.client.ClientState
import se.lublin.humla.voice.TalkActivity
import se.lublin.mumla.PrefSnapshot
import se.lublin.mumla.app.MumlaApplication
import se.lublin.mumla.isPushToTalk
import se.lublin.mumla.hotCornerGravity
import se.lublin.mumla.R
import se.lublin.mumla.TalkKeyEvent

/**
 * A push-to-talk hot corner window, shown while connected in push-to-talk
 * mode with a corner picked. Touches go to [onTalkKey].
 */
class HotCorner(
    private val context: Context,
    private val clientState: StateFlow<ClientState>,
    private val talkActivity: StateFlow<TalkActivity>,
    private val configuration: StateFlow<Configuration>,
    private val settings: StateFlow<PrefSnapshot>,
    private val onTalkKey: (TalkKeyEvent) -> Unit,
) {
    private val windowManager by lazy { context.getSystemService(WindowManager::class.java) }
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT,
    )
    private val view: View by lazy { createView() }
    private val icon: ImageView? by lazy { view.findViewById(R.id.hot_corner_icon) }

    var isShown = false
        private set

    fun start(scope: CoroutineScope) {
        scope.launch {
            combine(clientState, settings, talkActivity) { state, snap, activity ->
                Triple(state, snap, activity.selfTalking)
            }.collect { (state, snap, talking) -> update(state, snap, talking) }
        }
        // Rotation invalidates the exclusion rects while the size stays.
        scope.launch { configuration.collect { refreshGestureExclusionDeferred() } }
    }

    private fun update(state: ClientState, snap: PrefSnapshot, talking: Boolean) {
        val gravity = snap.hotCornerGravity()
        if (state !is ClientState.Connected || gravity == 0 || !snap.isPushToTalk()) {
            setShown(false)
            return
        }
        if (params.gravity != gravity) {
            params.gravity = gravity
            if (isShown) {
                try {
                    windowManager.updateViewLayout(view, params)
                } catch (e: RuntimeException) {
                    Log.d(TAG, "exception updating hot corner layout", e)
                }
            }
        }
        setShown(true)
        view.isActivated = talking
        icon?.alpha = if (talking || view.isPressed) 1.0f else IDLE_ALPHA
    }

    private fun createView(): View {
        val created = LayoutInflater.from(overlayContext(context)).inflate(R.layout.ptt_corner, null, false)
        created.setOnTouchListener { _, event -> onTouch(event) }
        created.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                refreshGestureExclusion()
            }
        }
        return created
    }

    private fun onTouch(event: MotionEvent): Boolean {
        val key = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> TalkKeyEvent.Down
            MotionEvent.ACTION_UP -> TalkKeyEvent.Up
            MotionEvent.ACTION_CANCEL -> TalkKeyEvent.Cancel
            else -> return false
        }
        view.isPressed = key == TalkKeyEvent.Down
        icon?.alpha = if (view.isPressed || view.isActivated) 1.0f else IDLE_ALPHA
        onTalkKey(key)
        return true
    }

    private fun setShown(shown: Boolean) {
        if (shown == isShown) return
        if (!shown) {
            try {
                windowManager.removeView(view)
            } catch (e: RuntimeException) {
                Log.d(TAG, "exception removing hot corner view", e)
            }
            isShown = false
            return
        }
        if (!android.provider.Settings.canDrawOverlays(context)) {
            requestOverlayPermission(context)
            return
        }
        try {
            windowManager.addView(view, params)
            isShown = true
            // A re-shown view lands on a fresh ViewRoot with empty exclusion rects.
            refreshGestureExclusionDeferred()
        } catch (e: Exception) {
            Log.e(TAG, "exception adding hot corner view", e)
        }
    }

    private fun refreshGestureExclusion() {
        if (isShown && view.width > 0 && view.height > 0) {
            view.systemGestureExclusionRects = listOf(Rect(0, 0, view.width, view.height))
        }
    }

    /** Reapplies the exclusion rects after the in-flight layout pass. */
    private fun refreshGestureExclusionDeferred() {
        // A detached view never runs the posted runnable: apply now instead.
        if (isShown && !view.post { refreshGestureExclusion() }) refreshGestureExclusion()
    }

    companion object {
        private const val TAG = "HotCorner"
        private const val IDLE_ALPHA = 0.85f
    }
}

/** Opens the draw-over-apps settings page with a hint toast. */
fun requestOverlayPermission(context: Context) {
    try {
        val intent = Intent(
            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:" + context.packageName),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        Toast.makeText(context, R.string.grant_perm_draw_over_apps, Toast.LENGTH_LONG).show()
    } catch (e: Exception) {
        // OEM builds without the overlay-permission activity.
        Log.e("HotCorner", "Failed to open overlay permission settings", e)
    }
}

/** The window inflates from the app theme over the application context. */
private fun overlayContext(context: Context): Context =
    ContextThemeWrapper(context, R.style.Theme_Mumla_Oled).also { MumlaApplication.applyTheme(it) }
