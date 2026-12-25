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
import android.graphics.PixelFormat
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import se.lublin.humla.client.ClientState
import se.lublin.humla.model.TalkState
import se.lublin.humla.state.SessionState
import se.lublin.humla.state.UserInfo
import se.lublin.humla.voice.TalkActivity
import se.lublin.mumla.PrefSnapshot
import se.lublin.mumla.Settings
import se.lublin.mumla.SettingsRepository
import se.lublin.mumla.channel.AvatarCache
import se.lublin.mumla.ui.TalkStateIcon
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
    /** The window while shown; each show composes afresh, so hiding frees everything. */
    private var view: View? = null
    private var owner: OverlayOwner? = null

    val isShown: Boolean get() = view != null

    /** Turned on and able to show, even while hidden over the channel list. */
    val isOn: Boolean
        get() = clientState.value is ClientState.Connected && settings.value.overlayShown &&
            android.provider.Settings.canDrawOverlays(context)

    /** Set by the UI while the channel list is on screen. */
    val channelListVisible = MutableStateFlow(false)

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
            // Granting the overlay permission emits nothing, so session and talk
            // updates recheck it.
            combine(clientState, settings, sessionState, talkActivity, channelListVisible) { _, _, _, _, _ -> }
                .collect { refresh() }
        }
        scope.launch { configuration.collect { updatePosition() } }
        scope.launch {
            settings.map { it.overlayPlacement }.distinctUntilChanged().collect { updatePosition() }
        }
    }

    private fun refresh() {
        val wanted = isOn && !(settings.value.overlayHiddenInChannels && channelListVisible.value)
        if (!wanted) hide() else if (!isShown) show()
    }

    private fun show() {
        applyLayoutParameters()
        val newOwner = OverlayOwner()
        val created = createView(newOwner)
        try {
            windowManager.addView(created, params)
            view = created
            owner = newOwner
        } catch (e: Exception) {
            Log.e(TAG, "exception showing overlay", e)
            newOwner.destroy()
        }
    }

    private fun hide() {
        val shown = view ?: return
        view = null
        try {
            windowManager.removeView(shown)
        } catch (e: Exception) {
            Log.d(TAG, "exception removing overlay view", e)
        }
        owner?.destroy()
        owner = null
    }

    private fun updatePosition() {
        if (!isShown) return
        applyLayoutParameters()
        updateLayout()
    }

    // Token loss or a detached view (disconnect mid-drag) must not crash.
    private fun updateLayout() {
        val view = view ?: return
        try {
            windowManager.updateViewLayout(view, params)
        } catch (e: RuntimeException) {
            Log.d(TAG, "exception updating overlay layout", e)
        }
    }

    @Composable
    private fun Members() {
        val server = sessionState.collectAsState().value.server
        val activity by talkActivity.collectAsState()
        val users = server.self?.channelId?.let { server.tree.users(it) } ?: emptyList()
        val avatars = remember { AvatarCache() }
        val sessions = users.mapTo(HashSet()) { it.session }
        LaunchedEffect(sessions) { avatars.retainOnly(sessions) }
        Column {
            for (user in users) {
                key(user.session) {
                    MemberRow(
                        user,
                        user.session == server.selfSession,
                        activity.stateOf(user.session, server.selfSession),
                        avatars,
                    )
                }
            }
        }
    }

    private fun createView(owner: OverlayOwner): View {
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
                        view?.width?.takeIf { it > 0 } ?: (ESTIMATED_WIDTH_DP * density).toInt(),
                        view?.height?.takeIf { it > 0 } ?: (ESTIMATED_HEIGHT_DP * density).toInt(),
                    )
                    updateLayout()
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
        val created = object : FrameLayout(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (drag(event)) return true
                return super.dispatchTouchEvent(event) || event.actionMasked == MotionEvent.ACTION_DOWN
            }
        }
        created.setViewTreeLifecycleOwner(owner)
        created.setViewTreeSavedStateRegistryOwner(owner)
        created.addView(
            ComposeView(context).apply { setContent { Members() } },
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        )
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

private val Pill = Color(0xD9000000)

@Composable
private fun MemberRow(user: UserInfo, isSelf: Boolean, talkState: TalkState, avatars: AvatarCache) {
    Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        TalkStateIcon(user, isSelf, talkState, avatars, Modifier.size(22.dp).background(Pill, CircleShape))
        BasicText(
            user.name ?: "",
            Modifier
                .padding(start = 6.dp)
                .widthIn(max = 180.dp)
                .background(Pill, CircleShape)
                .padding(horizontal = 8.dp, vertical = 3.dp),
            // Font padding as in a TextView, which sets the pill's height.
            style = TextStyle(
                color = Color.White,
                fontSize = 13.sp,
                platformStyle = PlatformTextStyle(includeFontPadding = true),
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** What Compose needs from an activity, for a window that has none: resumed until hidden. */
private class OverlayOwner : SavedStateRegistryOwner {
    private val controller = SavedStateRegistryController.create(this)
    override val lifecycle = LifecycleRegistry(this)
    override val savedStateRegistry get() = controller.savedStateRegistry

    init {
        controller.performRestore(null)
        lifecycle.currentState = Lifecycle.State.RESUMED
    }

    fun destroy() {
        lifecycle.currentState = Lifecycle.State.DESTROYED
    }
}
