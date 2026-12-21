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
import android.content.res.Configuration
import android.graphics.Insets
import android.graphics.PixelFormat
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.view.ContextThemeWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import se.lublin.humla.client.ClientState
import se.lublin.humla.state.SessionState
import se.lublin.humla.voice.TalkActivity
import se.lublin.mumla.PrefSnapshot
import se.lublin.mumla.R
import se.lublin.mumla.Settings
import se.lublin.mumla.SettingsRepository
import se.lublin.mumla.app.MumlaApplication
import se.lublin.mumla.channel.ChannelAdapter
import kotlin.math.hypot

/**
 * A floating HUD of the members of the user's channel, shown over other
 * apps while connected with the overlay setting on. Unpinned, it drags and
 * remembers its position; pinned, it sits in a screen corner and ignores
 * touches.
 */
class Overlay(
    private val context: Context,
    private val clientState: StateFlow<ClientState>,
    private val sessionState: StateFlow<SessionState>,
    private val talkActivity: StateFlow<TalkActivity>,
    private val configuration: StateFlow<Configuration>,
    private val settings: StateFlow<PrefSnapshot>,
    private val prefs: SettingsRepository,
) {
    private val windowManager by lazy { context.getSystemService(WindowManager::class.java) }
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        UNPINNED_FLAGS,
        PixelFormat.TRANSLUCENT,
    ).apply { windowAnimations = 0 }
    private val list: LinearLayout by lazy {
        LinearLayout(overlayContext(context)).apply { orientation = LinearLayout.VERTICAL }
    }
    private val view: View by lazy { createView() }
    private var adapter: ChannelAdapter? = null

    var isShown = false
        private set

    /** The notification's toggle: asks for the permission before turning the setting on. */
    fun setShown(show: Boolean) {
        if (show && !android.provider.Settings.canDrawOverlays(context)) {
            requestOverlayPermission(context)
            prefs.edit { it.copy(overlayShown = false) }
        } else if (settings.value.overlayShown != show) {
            prefs.edit { it.copy(overlayShown = show) }
        } else {
            refresh()
        }
    }

    fun start(scope: CoroutineScope) {
        scope.launch {
            combine(clientState, settings, sessionState, talkActivity) { _, _, _, _ -> }
                .collect { refresh() }
        }
        scope.launch { configuration.collect { updatePosition() } }
        scope.launch {
            settings.map { it.overlayPlacement }.distinctUntilChanged().collect { updatePosition() }
        }
    }

    private fun refresh() {
        val wanted = clientState.value is ClientState.Connected && settings.value.overlayShown &&
            android.provider.Settings.canDrawOverlays(context)
        if (!wanted) {
            hide()
            return
        }
        if (!isShown) show()
        val state = sessionState.value
        val users = state.server.self?.channelId?.let { state.server.tree.users(it) } ?: emptyList()
        adapter?.submit(users, talkActivity.value, state.server.selfSession)
    }

    private fun show() {
        applyLayoutParameters()
        adapter = ChannelAdapter(list)
        try {
            windowManager.addView(view, params)
            isShown = true
        } catch (e: Exception) {
            Log.e(TAG, "exception showing overlay", e)
            adapter?.clear()
            adapter = null
        }
    }

    private fun hide() {
        if (!isShown) return
        isShown = false
        adapter?.clear()
        adapter = null
        try {
            windowManager.removeView(view)
        } catch (e: Exception) {
            Log.d(TAG, "exception removing overlay view", e)
        }
    }

    private fun updatePosition() {
        if (!isShown) return
        applyLayoutParameters()
        updateLayout()
    }

    // Token loss or a detached view (disconnect mid-drag) must not crash.
    private fun updateLayout() {
        try {
            windowManager.updateViewLayout(view, params)
        } catch (e: RuntimeException) {
            Log.d(TAG, "exception updating overlay layout", e)
        }
    }

    private fun createView(): View {
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        var startX = 0f
        var startY = 0f
        var startParamX = 0
        var startParamY = 0
        var dragging = false
        fun drag(event: MotionEvent): Boolean {
            if (pinned()) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startParamX = params.x
                    startParamY = params.y
                    startX = event.rawX
                    startY = event.rawY
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    if (!dragging && hypot(dx, dy) > touchSlop) dragging = true
                    if (!dragging) return false
                    params.x = (startParamX + dx).toInt()
                    params.y = (startParamY + dy).toInt()
                    val density = context.resources.displayMetrics.density
                    clamp(
                        view.width.takeIf { it > 0 } ?: (ESTIMATED_WIDTH_DP * density).toInt(),
                        view.height.takeIf { it > 0 } ?: (ESTIMATED_HEIGHT_DP * density).toInt(),
                    )
                    if (isShown) updateLayout()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                    dragging = false
                    val x = params.x
                    val y = params.y
                    prefs.edit { it.copy(overlayPosX = x, overlayPosY = y) }
                    return true
                }
            }
            return false
        }
        // Drags are claimed before the rows see them, and DOWN is always
        // consumed so the overlay sees the whole gesture.
        val created = object : FrameLayout(list.context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (drag(event)) return true
                return super.dispatchTouchEvent(event) || event.actionMasked == MotionEvent.ACTION_DOWN
            }
        }
        created.addView(list, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        created.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (!isShown || pinned()) return@addOnLayoutChangeListener
            if (created.width > 0 && created.height > 0 && clamp(created.width, created.height)) {
                updateLayout()
            }
        }
        return created
    }

    /** Keeps the window on screen; true when the position moved. */
    private fun clamp(width: Int, height: Int): Boolean {
        val dm = context.resources.displayMetrics
        val x = params.x.coerceIn(0, maxOf(0, dm.widthPixels - width))
        val y = params.y.coerceIn(0, maxOf(0, dm.heightPixels - height))
        val moved = x != params.x || y != params.y
        params.x = x
        params.y = y
        return moved
    }

    private fun applyLayoutParameters() {
        val dm = context.resources.displayMetrics
        val placement = prefs.current.overlayPlacement
        if (Settings.isPinnedPlacement(placement)) {
            params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            params.gravity = Settings.gravityForPlacement(placement)
            // Ignoring visibility bakes hidden bars into the margins, so the
            // HUD never slides under a transient system bar.
            val insets = windowManager.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            val left = placement == Settings.OVERLAY_PLACEMENT_TOP_LEFT ||
                placement == Settings.OVERLAY_PLACEMENT_BOTTOM_LEFT
            params.x = resolveSideMarginPx(maxOf(0, if (left) insets.left else insets.right), dm.density)
            val top = placement == Settings.OVERLAY_PLACEMENT_TOP_LEFT ||
                placement == Settings.OVERLAY_PLACEMENT_TOP_RIGHT
            params.y = if (top) {
                resolveEdgeMarginPx(maxOf(0, insets.top), barHeight("status_bar_height"), DEFAULT_TOP_MARGIN_DP, dm.density)
            } else {
                resolveEdgeMarginPx(
                    maxOf(0, insets.bottom), barHeight("navigation_bar_height"), DEFAULT_BOTTOM_MARGIN_DP, dm.density,
                )
            }
        } else {
            params.flags = UNPINNED_FLAGS
            params.gravity = Gravity.TOP or Gravity.LEFT
            params.x = prefs.current.overlayPosX ?: (DEFAULT_POS_X_DP * dm.density).toInt()
            params.y = prefs.current.overlayPosY ?: (DEFAULT_POS_Y_DP * dm.density).toInt()
            clamp((ESTIMATED_WIDTH_DP * dm.density).toInt(), (ESTIMATED_HEIGHT_DP * dm.density).toInt())
        }
    }

    private fun pinned() = Settings.isPinnedPlacement(prefs.current.overlayPlacement)

    private fun barHeight(name: String): Int {
        val id = context.resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) context.resources.getDimensionPixelSize(id) else 0
    }

    companion object {
        private const val TAG = "Overlay"
        private const val UNPINNED_FLAGS = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL

        /** Extra padding between the pinned overlay and the system bars. */
        private const val EDGE_GUTTER_DP = 8
        /** Horizontal offset of the pinned overlay from the screen edge. */
        private const val SIDE_MARGIN_DP = 16
        private const val DEFAULT_TOP_MARGIN_DP = 40
        private const val DEFAULT_BOTTOM_MARGIN_DP = 56
        private const val DEFAULT_POS_X_DP = 24
        private const val DEFAULT_POS_Y_DP = 80
        /** Size estimate used to clamp positions before layout. */
        private const val ESTIMATED_WIDTH_DP = 120
        private const val ESTIMATED_HEIGHT_DP = 60

        /** Live inset first, then the legacy bar height, then a fixed default. */
        fun resolveEdgeMarginPx(insetPx: Int, barHeightPx: Int, defaultDp: Int, density: Float): Int = when {
            insetPx > 0 -> insetPx + (EDGE_GUTTER_DP * density).toInt()
            barHeightPx > 0 -> barHeightPx + (EDGE_GUTTER_DP * density).toInt()
            else -> (defaultDp * density).toInt()
        }

        /** Keeps the pinned overlay clear of side cutouts and gesture bars. */
        fun resolveSideMarginPx(sideInsetPx: Int, density: Float): Int =
            if (sideInsetPx > 0) sideInsetPx + (EDGE_GUTTER_DP * density).toInt()
            else (SIDE_MARGIN_DP * density).toInt()
    }
}

/** Overlay windows inflate from the app theme over the application context. */
fun overlayContext(context: Context): Context =
    ContextThemeWrapper(context, R.style.Theme_Mumla_Oled).also { MumlaApplication.applyTheme(it) }
