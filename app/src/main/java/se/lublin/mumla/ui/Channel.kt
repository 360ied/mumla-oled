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

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.text.SpannableString
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.URLSpan
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.text.HtmlCompat
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import se.lublin.humla.model.TalkState
import se.lublin.humla.net.Permissions
import se.lublin.humla.state.ChannelInfo
import se.lublin.humla.state.UserInfo
import se.lublin.humla.state.WhisperTarget
import se.lublin.humla.state.isListening
import se.lublin.humla.state.textureCacheKey
import se.lublin.mumla.AppContainer
import se.lublin.mumla.R
import se.lublin.mumla.channel.AvatarCache
import se.lublin.mumla.channel.ChannelListUiState
import se.lublin.mumla.channel.ChannelListViewModel
import se.lublin.mumla.channel.ChannelViewModel
import se.lublin.mumla.channel.ChatSendResult
import se.lublin.mumla.channel.ChatTarget
import se.lublin.mumla.channel.ChatViewModel
import se.lublin.mumla.channel.comment.CommentViewModel
import se.lublin.mumla.feature.ChatMessage
import se.lublin.mumla.util.BitmapUtils
import se.lublin.mumla.util.ChatLinkPolicy
import se.lublin.mumla.util.MumbleImageGetter

private const val TAG = "ChannelScreen"

/** The connected server: the channel tree and chat in two tabs, PTT below. */
@Composable
fun ChannelScreen(
    container: AppContainer,
    channelVm: ChannelViewModel,
    listVm: ChannelListViewModel,
    chatVm: ChatViewModel,
    pinned: Boolean,
    onChatPage: (Boolean) -> Unit,
) {
    val state by channelVm.state.collectAsStateWithLifecycle()
    val pager = rememberPagerState { 2 }
    val scope = rememberCoroutineScope()
    LaunchedEffect(pager.currentPage) { onChatPage(pager.currentPage == 1) }

    Column(Modifier.fillMaxSize()) {
        PagerStrip(
            pager,
            listOf(stringResource(R.string.channel), stringResource(R.string.chat)),
        ) { scope.launch { pager.animateScrollToPage(it) } }
        HorizontalPager(pager, Modifier.weight(1f), beyondViewportPageCount = 1) { page ->
            if (page == 0) {
                ChannelList(container, listVm, channelVm, pinned)
            } else {
                ChatPane(chatVm)
            }
        }
        val whisper = state.whisperTargetName
        if (whisper != null) {
            val chrome = LocalMumlaChrome.current
            Box(Modifier.fillMaxWidth().background(chrome.drawer).height(IntrinsicSize.Min)) {
                Text(
                    stringResource(R.string.shout_target, whisper),
                    Modifier.fillMaxWidth().padding(8.dp),
                    color = chrome.drawerContent,
                    // The old panel was 6pt: physical points, not scaled sp.
                    fontSize = with(LocalDensity.current) { (6f * 160f / 72f).dp.toSp() },
                    fontStyle = FontStyle.Italic,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    drawablePainter(R.drawable.ic_action_delete_dark),
                    stringResource(android.R.string.cancel),
                    Modifier
                        .align(Alignment.CenterEnd)
                        .width(24.dp)
                        .fillMaxHeight()
                        .clickable(
                            interactionSource = null,
                            indication = ripple(bounded = false),
                        ) { channelVm.clearVoiceTarget() },
                    tint = chrome.drawerContent,
                )
            }
        }
        if (state.showPttButton) {
            PttButton(state.connected && state.selfTalking, state.pttButtonHeight, channelVm)
        }
    }
}

/**
 * The old `PagerTabStrip`: the current title centred and underlined, the
 * neighbours at the edges at 60% alpha, sliding with the pager. Tapping a
 * side title pages towards it.
 */
@Composable
private fun PagerStrip(pager: PagerState, titles: List<String>, onSelect: (Int) -> Unit) {
    val background = MaterialTheme.colorScheme.primaryContainer
    val color = MaterialTheme.colorScheme.onPrimaryContainer
    val position = pager.currentPage + pager.currentPageOffsetFraction
    val density = LocalDensity.current
    val tabPadding = with(density) { 16.dp.toPx() }
    val indicator = with(density) { 3.dp.toPx() }
    // Left and right edges of each placed title, for the indicator and taps.
    val titleBounds = remember(titles.size) { arrayOfNulls<Pair<Float, Float>>(titles.size) }
    Layout(
        content = {
            titles.forEachIndexed { index, title ->
                val distance = abs(index - position).coerceAtMost(1f)
                Text(
                    title.uppercase(),
                    Modifier.alpha(1f - 0.4f * distance),
                    color = color,
                    fontSize = 12.sp,
                    maxLines = 1,
                )
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .background(background)
            .drawBehind {
                val current = position.roundToInt().coerceIn(0, titles.size - 1)
                val bounds = titleBounds[current] ?: return@drawBehind
                drawRect(
                    color,
                    topLeft = Offset(bounds.first - tabPadding, size.height - indicator),
                    size = Size(bounds.second - bounds.first + 2 * tabPadding, indicator),
                )
            }
            .pointerInput(titles.size) {
                detectTapGestures { tap ->
                    val current = pager.currentPage
                    val bounds = titleBounds[current] ?: return@detectTapGestures
                    when {
                        tap.x < bounds.first - tabPadding && current > 0 -> onSelect(current - 1)
                        tap.x > bounds.second + tabPadding && current < titles.size - 1 -> onSelect(current + 1)
                    }
                }
            },
    ) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val textHeight = placeables.maxOf { it.height }
        val top = 6.dp.roundToPx()
        val bottom = 9.dp.roundToPx()
        val height = maxOf(32.dp.roundToPx(), top + textHeight + bottom)
        val width = constraints.maxWidth
        layout(width, height) {
            placeables.forEachIndexed { index, placeable ->
                val d = (index - position).coerceIn(-1f, 1f)
                val centred = (width - placeable.width) / 2f
                val edge = if (d < 0) tabPadding else width - tabPadding - placeable.width
                val x = centred + (edge - centred) * abs(d)
                titleBounds[index] = x to x + placeable.width
                if (abs(index - position) < 2f) placeable.place(x.roundToInt(), top)
            }
        }
    }
}

@Composable
private fun PttButton(talking: Boolean, heightDp: Int, vm: ChannelViewModel) {
    DisposableEffect(Unit) { onDispose { vm.talkCancel() } }
    val chrome = LocalMumlaChrome.current
    val color = if (talking) chrome.pttPressed else chrome.ptt
    Box(
        Modifier
            .fillMaxWidth()
            .height(heightDp.dp)
            .background(color)
            .pointerInput(vm) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    vm.talkDown()
                    var released = false
                    try {
                        do {
                            val event = awaitPointerEvent()
                        } while (event.changes.any { it.pressed })
                        released = true
                    } finally {
                        if (released) vm.talkUp() else vm.talkCancel()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            stringResource(R.string.ptt).uppercase(),
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            color = chrome.pttContent,
        )
    }
}

/** Top-bar actions while connected: self mute and deafen. */
@Composable
fun ChannelActions(listVm: ChannelListViewModel) {
    val state by listVm.state.collectAsStateWithLifecycle()
    val self = state.server.self
    if (!state.connected || self == null) return
    IconButton(onClick = { listVm.toggleSelfMute() }) {
        Icon(
            drawablePainter(if (self.selfMuted) R.drawable.ic_action_microphone_muted else R.drawable.ic_action_microphone),
            stringResource(R.string.mute),
            Modifier.requiredSize(32.dp),
        )
    }
    IconButton(onClick = { listVm.toggleSelfDeafen() }) {
        Icon(
            drawablePainter(if (self.selfDeafened) R.drawable.ic_action_audio_muted else R.drawable.ic_action_audio),
            stringResource(R.string.deafen),
            Modifier.requiredSize(32.dp),
        )
    }
}

private sealed interface Row {
    val key: String

    data class ChannelRow(
        val channel: ChannelInfo,
        val depth: Int,
        val hasChildren: Boolean,
        val userCount: Int,
        val isSelfChannel: Boolean,
        val linkedToSelf: Boolean,
        val listening: Boolean,
        val expanded: Boolean,
    ) : Row {
        override val key get() = "c${channel.id}"
    }

    data class UserRow(
        val user: UserInfo,
        val depth: Int,
        val isSelf: Boolean,
        val talkState: TalkState,
    ) : Row {
        override val key get() = "u${user.session}"
    }
}

/**
 * The flat row list. An unset expansion hides a channel with no users in
 * its subtree; an explicit false always hides children.
 */
private fun buildRows(state: ChannelListUiState, pinned: Boolean, expansions: Map<Int, Boolean>): List<Row> {
    val server = state.server
    val selfChannelId = server.self?.channelId
    val out = ArrayList<Row>()
    fun append(channelId: Int, depth: Int) {
        val channel = server.channels[channelId] ?: return
        val children = server.tree.children(channelId)
        val userCount = server.tree.userCountInSubtree(channelId)
        val setting = expansions[channelId]
        val expanded = setting ?: (userCount > 0)
        out.add(
            Row.ChannelRow(
                channel = channel,
                depth = depth,
                hasChildren = children.isNotEmpty() || userCount > 0,
                userCount = userCount,
                isSelfChannel = channelId == selfChannelId,
                linkedToSelf = selfChannelId != null && channel.links.contains(selfChannelId),
                listening = channel.isListening(state.session),
                expanded = expanded,
            ),
        )
        if (!expanded) return
        for (user in server.tree.users(channelId)) {
            val self = user.session == server.selfSession
            out.add(
                Row.UserRow(
                    user = user,
                    depth = depth,
                    isSelf = self,
                    talkState = state.talkActivity.stateOf(user.session, server.selfSession),
                ),
            )
        }
        for (child in children) append(child.id, depth + 1)
    }
    val roots = if (pinned) state.pinnedChannelIds else listOf(0)
    for (root in roots) append(root, 0)
    return out
}

private sealed interface ListDialog {
    data class KickBan(val session: Int, val ban: Boolean) : ListDialog
    data class ResetComment(val user: UserInfo) : ListDialog
    data class Move(val session: Int) : ListDialog
    data class Volume(val session: Int) : ListDialog
    data class Comment(val target: CommentViewModel.Target, val editing: Boolean) : ListDialog
    data class Shout(val channelId: Int) : ListDialog
}

@Composable
private fun ChannelList(
    container: AppContainer,
    vm: ChannelListViewModel,
    channelVm: ChannelViewModel,
    pinned: Boolean,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val chatTarget by channelVm.chatTarget.collectAsStateWithLifecycle()
    val expansions = remember { mutableStateMapOf<Int, Boolean>() }
    val rows = buildRows(state, pinned, expansions)
    val listState = rememberLazyListState()
    val avatars = remember { AvatarCache() }
    var dialog by remember { mutableStateOf<ListDialog?>(null) }

    // Follow the self channel when it moves, not on first show.
    val selfChannel = state.server.self?.channelId
    var lastSelfChannel by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(selfChannel) {
        if (lastSelfChannel != null && selfChannel != null && selfChannel != lastSelfChannel) {
            val index = rows.indexOfFirst { it is Row.ChannelRow && it.channel.id == selfChannel }
            if (index >= 0) listState.scrollToItem(index)
        }
        lastSelfChannel = selfChannel
    }
    LaunchedEffect(state.server.users.keys) { avatars.retainOnly(state.server.users.keys) }

    fun toggleTarget(target: ChatTarget) {
        channelVm.setChatTarget(if (chatTarget == target) null else target)
    }

    LazyColumn(Modifier.fillMaxSize(), state = listState) {
        items(rows, key = { it.key }) { row ->
            when (row) {
                is Row.ChannelRow -> ChannelRowView(
                    row = row,
                    showUserCount = state.showUserCount,
                    vm = vm,
                    onClick = { toggleTarget(ChatTarget.channel(row.channel.id)) },
                    onToggle = { expansions[row.channel.id] = !row.expanded },
                    onDialog = { dialog = it },
                )
                is Row.UserRow -> UserRowView(
                    row = row,
                    avatars = avatars,
                    vm = vm,
                    onClick = { toggleTarget(ChatTarget.user(row.user.session)) },
                    onDialog = { dialog = it },
                )
            }
        }
    }

    when (val d = dialog) {
        null -> Unit
        is ListDialog.KickBan -> {
            var reason by remember { mutableStateOf("") }
            val title = stringResource(if (d.ban) R.string.user_menu_ban else R.string.user_menu_kick)
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(title) },
                text = {
                    OutlinedTextField(
                        reason,
                        { reason = it },
                        placeholder = { Text(stringResource(R.string.hint_reason)) },
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        vm.intents.kickBanUser(d.session, reason, d.ban)
                        dialog = null
                    }) { Text(title) }
                },
                dismissButton = { CancelButton { dialog = null } },
            )
        }
        is ListDialog.ResetComment -> ConfirmDialog(
            message = stringResource(R.string.confirm_reset_comment, d.user.name ?: ""),
            onConfirm = { vm.intents.setComment(d.user.session, "") },
            onDismiss = { dialog = null },
        )
        is ListDialog.Move -> {
            val channels = remember { vm.channelsInTreeOrder() }
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.user_menu_move)) },
                text = {
                    LazyColumn {
                        items(channels) { channel ->
                            Text(
                                channel.name ?: "",
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        vm.intents.moveUserToChannel(d.session, channel.id)
                                        dialog = null
                                    }
                                    .padding(vertical = 12.dp),
                            )
                        }
                    }
                },
                confirmButton = {},
            )
        }
        is ListDialog.Volume -> VolumeDialog(d.session, vm) { dialog = null }
        is ListDialog.Shout -> {
            val context = LocalContext.current
            var subchannels by remember { mutableStateOf(false) }
            var linked by remember { mutableStateOf(false) }
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(stringResource(R.string.shout_configure)) },
                text = {
                    Column {
                        CheckRow(stringResource(R.string.shout_include_subchannels), subchannels) { subchannels = it }
                        CheckRow(stringResource(R.string.shout_include_linked), linked) { linked = it }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val target = WhisperTarget(
                            channelId = d.channelId,
                            includeLinked = linked,
                            includeSubchannels = subchannels,
                            group = null,
                        )
                        if (!vm.shout(target)) {
                            Toast.makeText(context, R.string.shout_failed, Toast.LENGTH_LONG).show()
                        }
                        dialog = null
                    }) { Text(stringResource(R.string.confirm)) }
                },
                dismissButton = { CancelButton { dialog = null } },
            )
        }
        is ListDialog.Comment -> CommentDialog(container, d.target, d.editing) { dialog = null }
    }
}

@Composable
private fun ChannelRowView(
    row: Row.ChannelRow,
    showUserCount: Boolean,
    vm: ChannelListViewModel,
    onClick: () -> Unit,
    onToggle: () -> Unit,
    onDialog: (ListDialog) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val channel = row.channel
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .combinedClickable(onClick = onClick, onLongClick = { menu = true })
            .padding(start = (row.depth * 25).dp),
    ) {
        Box(
            Modifier
                .width(48.dp)
                .fillMaxHeight()
                .then(if (row.hasChildren) Modifier.borderlessClick(onToggle) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            if (row.hasChildren) {
                Icon(
                    drawablePainter(if (row.expanded) R.drawable.ic_action_expanded else R.drawable.ic_action_collapsed),
                    null,
                    // The old 48dp cell with 12dp padding fitted it to 24dp.
                    Modifier.padding(12.dp).size(24.dp),
                    tint = secondary,
                )
            }
        }
        val italic = row.linkedToSelf || (row.isSelfChannel && channel.links.isNotEmpty())
        Text(
            channel.name ?: "",
            Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .wrapContentHeight(Alignment.CenterVertically)
                .padding(4.dp),
            fontSize = 14.sp,
            fontWeight = if (row.isSelfChannel) FontWeight.Bold else FontWeight.Normal,
            fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
        )
        if (row.listening) {
            Icon(
                drawablePainter(R.drawable.ic_action_headphones),
                null,
                Modifier.width(24.dp).fillMaxHeight().padding(2.dp),
                tint = secondary,
            )
        }
        if (showUserCount) {
            Text(
                row.userCount.toString(),
                Modifier.fillMaxHeight().wrapContentHeight(Alignment.CenterVertically).padding(10.dp),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Icon(
            drawablePainter(R.drawable.ic_action_move),
            stringResource(R.string.channel_join),
            Modifier.width(32.dp).fillMaxHeight().borderlessClick { vm.intents.joinChannel(channel.id) },
            tint = secondary,
        )
        MoreButton(menu, { menu = true }) { ChannelMenu(channel.id, vm, onDialog) { menu = false } }
    }
}

/** The old 32dp-wide overflow icon of channel and user rows. */
@Composable
private fun MoreButton(open: Boolean, onOpen: () -> Unit, menu: @Composable () -> Unit) {
    Box(Modifier.width(32.dp).fillMaxHeight().borderlessClick(onOpen), contentAlignment = Alignment.Center) {
        Icon(
            drawablePainter(R.drawable.ic_more_vert_black_24dp),
            null,
            Modifier.padding(start = 8.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (open) menu()
    }
}

private fun Modifier.borderlessClick(onClick: () -> Unit): Modifier =
    clickable(interactionSource = null, indication = ripple(bounded = false), onClick = onClick)

@Composable
private fun UserRowView(
    row: Row.UserRow,
    avatars: AvatarCache,
    vm: ChannelListViewModel,
    onClick: () -> Unit,
    onDialog: (ListDialog) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val user = row.user
    Row(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .combinedClickable(onClick = onClick, onLongClick = { menu = true })
            .padding(start = ((row.depth + 1) * 25).dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.padding(8.dp)) { TalkStateIcon(user, row.isSelf, row.talkState, avatars, Modifier.size(32.dp)) }
        Text(
            user.name ?: "",
            Modifier.weight(1f).padding(start = 10.dp),
            fontSize = 14.sp,
            fontWeight = if (row.isSelf) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        MoreButton(menu, { menu = true }) { UserMenu(user.session, vm, onDialog) { menu = false } }
    }
}

private val ChatMeta = Color(0xFF999999)

/** A user's mute/talk state, or their avatar while idle; shared with the overlay. */
@Composable
fun TalkStateIcon(
    user: UserInfo,
    isSelf: Boolean,
    talkState: TalkState,
    avatars: AvatarCache,
    modifier: Modifier = Modifier,
) {
    val talking = talkState == TalkState.TALKING ||
        talkState == TalkState.SHOUTING ||
        talkState == TalkState.WHISPERING
    val res = when {
        user.selfDeafened -> R.drawable.outline_circle_deafened
        user.deafened -> R.drawable.outline_circle_server_deafened
        // A mute stored from another account of ours can name us.
        user.localMuted && !isSelf -> R.drawable.outline_circle_local_muted
        user.selfMuted -> R.drawable.outline_circle_muted
        user.muted -> R.drawable.outline_circle_server_muted
        user.suppressed -> R.drawable.outline_circle_suppressed
        talking -> R.drawable.outline_circle_talking_on
        else -> null
    }
    if (res != null) {
        Image(drawablePainter(res), null, modifier)
        return
    }
    val avatar = avatars.get(user.session, user.textureCacheKey(), user.texture?.toByteArray())
    if (avatar != null) {
        val ring = colorResource(R.color.ripple_talk_state_disabled)
        Image(avatar.asImageBitmap(), null, modifier.clip(CircleShape).border(1.dp, ring, CircleShape))
    } else {
        Image(drawablePainter(R.drawable.outline_circle_talking_off), null, modifier)
    }
}

/** Asks for the channel's permissions while a menu is open and none are known. */
@Composable
private fun rememberPermissions(vm: ChannelListViewModel, channelId: Int): Int {
    val flow = remember(channelId) { vm.permissionsFor(channelId) }
    val permissions by flow.collectAsStateWithLifecycle()
    LaunchedEffect(channelId) { if (flow.value == 0) vm.intents.requestPermissions(channelId) }
    return permissions
}

@Composable
private fun MenuItem(text: String, checked: Boolean? = null, onClick: () -> Unit) {
    MumlaMenuItem(text, if (checked == null) MenuMark.NONE else MenuMark.CHECK, checked == true, onClick)
}

@Composable
private fun ChannelMenu(channelId: Int, vm: ChannelListViewModel, onDialog: (ListDialog) -> Unit, close: () -> Unit) {
    rememberPermissions(vm, channelId)
    val state by vm.state.collectAsStateWithLifecycle()
    val channel = state.server.channels[channelId]
    MumlaMenu(expanded = true, onDismissRequest = close) {
        if (channel == null) return@MumlaMenu
        fun act(block: () -> Unit) = { block(); close() }
        MenuItem(stringResource(R.string.channel_join), onClick = act { vm.intents.joinChannel(channelId) })
        val selfChannel = state.server.self?.channelId
        if (selfChannel != null) {
            val linked = channel.links.contains(selfChannel)
            MenuItem(stringResource(R.string.context_channel_link), linked, act {
                if (linked) vm.intents.unlinkChannels(selfChannel, channelId) else vm.intents.linkChannels(selfChannel, channelId)
            })
            val listening = vm.isListening(channelId)
            MenuItem(
                stringResource(if (listening) R.string.context_channel_stop_listen else R.string.context_channel_listen),
                listening,
                act { vm.intents.setListening(channelId, !listening) },
            )
        }
        MenuItem(stringResource(R.string.context_channel_unlink_all), onClick = act { vm.intents.unlinkAllChannels(channelId) })
        MenuItem(stringResource(R.string.context_channel_shout), onClick = act { onDialog(ListDialog.Shout(channelId)) })
        if (channel.description != null || channel.descriptionHash != null) {
            MenuItem(stringResource(R.string.channel_menu_view_description), onClick = act {
                onDialog(ListDialog.Comment(CommentViewModel.Target.Channel(channelId), false))
            })
        }
        val pinned = channelId in state.pinnedChannelIds
        MenuItem(stringResource(R.string.channel_menu_pin), pinned, act { vm.setChannelPinned(channelId, !pinned) })
    }
}

@Composable
private fun UserMenu(session: Int, vm: ChannelListViewModel, onDialog: (ListDialog) -> Unit, close: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val user = state.server.users[session]
    val channelId = user?.channelId
    if (user == null || channelId == null) {
        LaunchedEffect(Unit) { close() }
        return
    }
    rememberPermissions(vm, channelId)
    val channel = state.server.channels[channelId]
    MumlaMenu(expanded = true, onDismissRequest = close) {
        if (channel == null) return@MumlaMenu
        fun act(block: () -> Unit) = { block(); close() }
        val self = session == state.server.selfSession
        val perms = state.server.rootPermissions
        val channelPerms = if (channel.id != 0) channel.permissions else perms
        val canMuteDeafen = channelPerms and (Permissions.Write or Permissions.MuteDeafen) != 0
        val hasComment = !user.comment.isNullOrEmpty() || user.commentHash != null
        if (!self && perms and (Permissions.Kick or Permissions.Ban or Permissions.Write) != 0) {
            MenuItem(stringResource(R.string.user_menu_kick), onClick = act { onDialog(ListDialog.KickBan(session, false)) })
        }
        if (!self && perms and (Permissions.Ban or Permissions.Write) != 0) {
            MenuItem(stringResource(R.string.user_menu_ban), onClick = act { onDialog(ListDialog.KickBan(session, true)) })
        }
        if (canMuteDeafen && (!self || user.muted || user.suppressed)) {
            val muted = user.muted || user.suppressed
            MenuItem(stringResource(R.string.user_menu_mute), muted, act {
                vm.intents.setMuteDeafState(session, !muted, user.deafened)
            })
        }
        if (canMuteDeafen && (!self || user.deafened)) {
            MenuItem(stringResource(R.string.user_menu_deafen), user.deafened, act {
                vm.intents.setMuteDeafState(session, user.muted, !user.deafened)
            })
        }
        if (!self && perms and Permissions.Move != 0) {
            MenuItem(stringResource(R.string.user_menu_move), onClick = act { onDialog(ListDialog.Move(session)) })
        }
        if (canMuteDeafen) {
            MenuItem(stringResource(R.string.user_menu_priority_speaker), user.prioritySpeaker, act {
                vm.intents.setPrioritySpeaker(session, !user.prioritySpeaker)
            })
        }
        if (!self) {
            MenuItem(stringResource(R.string.user_menu_local_mute), user.localMuted, act {
                vm.intents.setLocalMute(session, !user.localMuted)
            })
            MenuItem(stringResource(R.string.user_menu_local_volume), onClick = act { onDialog(ListDialog.Volume(session)) })
            MenuItem(stringResource(R.string.user_menu_ignore_messages), user.localIgnored, act {
                vm.intents.setLocalIgnore(session, !user.localIgnored)
            })
        }
        if (hasComment) {
            MenuItem(stringResource(R.string.user_menu_view_comment), onClick = act {
                onDialog(ListDialog.Comment(CommentViewModel.Target.User(session), false))
            })
        }
        if (self) {
            MenuItem(stringResource(R.string.user_menu_change_comment), onClick = act {
                onDialog(ListDialog.Comment(CommentViewModel.Target.User(session), true))
            })
        }
        if (!self && hasComment &&
            perms and (Permissions.ResetUserContent or Permissions.Move or Permissions.Write) != 0
        ) {
            MenuItem(stringResource(R.string.user_menu_reset_comment), onClick = act { onDialog(ListDialog.ResetComment(user)) })
        }
        val registerPerm = if (self) Permissions.SelfRegister else Permissions.Register
        if ((user.userId ?: -1) < 0 && !user.certHash.isNullOrEmpty() &&
            perms and (registerPerm or Permissions.Write) != 0
        ) {
            MenuItem(stringResource(R.string.user_menu_register), onClick = act { vm.intents.registerUser(session) })
        }
    }
}

/** Turns one user up or down for us alone, heard while the slider moves. */
@Composable
private fun VolumeDialog(session: Int, vm: ChannelListViewModel, onDismiss: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val user = state.server.users[session]
    if (user == null) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    var db by remember { mutableIntStateOf(user.localVolumeDb) }
    var unsaved by remember { mutableStateOf(false) }
    fun set(value: Int, save: Boolean) {
        db = value
        unsaved = !save
        vm.intents.setLocalVolume(session, value, save)
    }
    // Closed mid-drag, the slider never reports that it finished.
    DisposableEffect(Unit) { onDispose { if (unsaved) set(db, save = true) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(user.name ?: "") },
        text = {
            Column {
                Text(stringResource(R.string.local_volume_db, db))
                Slider(
                    value = db.toFloat(),
                    onValueChange = { if (it.roundToInt() != db) set(it.roundToInt(), save = false) },
                    onValueChangeFinished = { set(db, save = true) },
                    // Upstream's slider range.
                    valueRange = -30f..30f,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
        dismissButton = {
            TextButton(onClick = { set(0, save = true) }) { Text(stringResource(R.string.local_volume_reset)) }
        },
    )
}

/** A user comment or channel description: rendered HTML, and its source. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun CommentDialog(
    container: AppContainer,
    target: CommentViewModel.Target,
    editing: Boolean,
    onDismiss: () -> Unit,
) {
    val vm = scopedViewModel { container.commentViewModel(target) }
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var tab by rememberSaveable { mutableStateOf(if (editing) 1 else 0) }
    var source by rememberSaveable { mutableStateOf<String?>(null) }
    val comment = state.comment
    LaunchedEffect(comment) { if (comment != null && source == null) source = comment }
    val shown = source ?: comment
    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            Column {
                PrimaryTabRow(selectedTabIndex = tab) {
                    Tab(tab == 0, { tab = 0 }, text = { Text(stringResource(R.string.comment_view)) })
                    Tab(tab == 1, { tab = 1 }, text = {
                        Text(stringResource(if (editing) R.string.comment_edit_source else R.string.comment_view_source))
                    })
                }
                if (tab == 0) {
                    AndroidView(
                        factory = { ctx -> commentWebView(ctx) },
                        update = { it.loadData(shown ?: "Loading...", "text/html", "UTF-8") },
                        onRelease = { it.destroy() },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 400.dp),
                    )
                } else {
                    OutlinedTextField(
                        value = shown ?: "",
                        onValueChange = { source = it },
                        readOnly = !editing,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 400.dp),
                    )
                }
            }
        },
        confirmButton = {
            if (editing) {
                TextButton(onClick = {
                    vm.save(source ?: "")
                    onDismiss()
                }) { Text(stringResource(R.string.save)) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}

/**
 * A WebView locked down against hostile server HTML: no scripts, files or
 * network, and links open outside through the chooser.
 */
private fun commentWebView(context: Context): WebView {
    val view = WebView(context)
    fun open(url: String?): Boolean {
        if (url != null && (url.startsWith("http://", true) || url.startsWith("https://", true))) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
            try {
                context.startActivity(Intent.createChooser(intent, context.getString(R.string.comment_open_link)))
            } catch (e: ActivityNotFoundException) {
                Log.d(TAG, "No activity found to open comment link", e)
            }
        }
        return true
    }
    view.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            if (request == null || !request.isForMainFrame) return true
            return open(request.url?.toString())
        }
    }
    view.setBackgroundColor(android.graphics.Color.TRANSPARENT)
    view.settings.apply {
        javaScriptEnabled = false
        allowFileAccess = false
        allowContentAccess = false
        blockNetworkImage = true
        blockNetworkLoads = true
    }
    return view
}

private val LINK_PATTERN = Regex("(https?://\\S+)")

@Composable
private fun ChatPane(vm: ChatViewModel) {
    val messages by vm.messages.collectAsStateWithLifecycle()
    val target by vm.target.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var text by rememberSaveable { mutableStateOf("") }
    var pendingImage by remember { mutableStateOf<Bitmap?>(null) }
    val imageGetter = remember { MumbleImageGetter(context) }
    val timeFormat = remember { SimpleDateFormat.getTimeInstance() }

    val newest = messages.lastOrNull()
    LaunchedEffect(newest) { if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1) }

    fun report(result: ChatSendResult, image: Boolean) {
        val res = when (result) {
            ChatSendResult.SENT -> return
            ChatSendResult.LIMITS_UNKNOWN -> {
                Log.w(TAG, "image send before the server's message limits are known")
                return
            }
            ChatSendResult.TOO_LARGE -> if (image) R.string.image_too_large else R.string.chat_send_too_long
            ChatSendResult.NOT_CONNECTED -> R.string.chat_send_not_connected
            ChatSendResult.NO_TARGET -> R.string.chat_send_no_target
        }
        Toast.makeText(context, res, Toast.LENGTH_SHORT).show()
    }

    fun send() {
        if (text.isEmpty()) return
        val markup = LINK_PATTERN.replace(text, "<a href=\"$1\">$1</a>").replace("\n", "<br>")
        val result = vm.send(markup)
        if (result == ChatSendResult.SENT) text = ""
        report(result, image = false)
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null || !vm.isConnected()) return@rememberLauncherForActivityResult
        scope.launch {
            pendingImage = withContext(Dispatchers.Default) { loadImage(context, uri) }
        }
    }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            state = listState,
            contentPadding = PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(messages) { message ->
                ChatMessageRow(message, imageGetter, timeFormat.format(Date(message.receivedTime)))
            }
        }
        val divider = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
        HorizontalDivider(color = divider)
        Row(Modifier.height(IntrinsicSize.Min)) {
            val iconTint = MaterialTheme.colorScheme.onSurface
            Icon(
                drawablePainter(android.R.drawable.ic_menu_upload),
                null,
                Modifier
                    .width(48.dp)
                    .fillMaxHeight()
                    .clickable { picker.launch("image/*") }
                    .wrapContentHeight(Alignment.Bottom)
                    .padding(vertical = 12.dp),
                tint = iconTint,
            )
            VerticalDivider(color = divider)
            val hint = target.name?.let { name ->
                stringResource(
                    if (target.target?.session != null) R.string.messageToUser else R.string.messageToChannel,
                    name,
                )
            } ?: stringResource(R.string.send_message)
            UnderlinedField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                hint = hint,
                maxLines = 4,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    autoCorrectEnabled = true,
                    imeAction = ImeAction.Send,
                ),
                keyboardActions = KeyboardActions(onSend = { send() }),
            )
            VerticalDivider(color = divider)
            val canSend = text.isNotEmpty()
            Icon(
                drawablePainter(R.drawable.ic_action_send),
                null,
                Modifier
                    .width(48.dp)
                    .fillMaxHeight()
                    .clickable(enabled = canSend) { send() }
                    .wrapContentHeight(Alignment.Bottom)
                    .padding(vertical = 12.dp),
                tint = if (canSend) iconTint else iconTint.copy(alpha = 0.38f),
            )
        }
    }

    val image = pendingImage
    if (image != null) {
        AlertDialog(
            onDismissRequest = { pendingImage = null },
            text = {
                Column {
                    Text(stringResource(R.string.image_confirm_send))
                    Image(image.asImageBitmap(), null, Modifier.fillMaxWidth().heightIn(max = 300.dp))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingImage = null
                    val maxSize = vm.limits().imageMessageLength
                    scope.launch {
                        val message = withContext(Dispatchers.Default) { encodeImage(image, maxSize) }
                        if (message == null) {
                            Toast.makeText(context, R.string.image_too_large, Toast.LENGTH_SHORT).show()
                        } else {
                            report(vm.send(message, image = true), image = true)
                        }
                    }
                }) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = { CancelButton { pendingImage = null } },
        )
    }
}

/** Top-bar action of the chat: clear the log. */
@Composable
fun ChatActions(vm: ChatViewModel) {
    IconButton(onClick = { vm.clear() }) {
        Icon(drawablePainter(R.drawable.ic_action_trash), stringResource(R.string.clearChat))
    }
}

/** The old chat item: a card per message, sender and time in small grey, own messages on the right. */
@Composable
private fun ChatMessageRow(message: ChatMessage, imageGetter: MumbleImageGetter, time: String) {
    val text = message as? ChatMessage.Text
    val end = text?.isSelfAuthored == true
    val textColor = MaterialTheme.colorScheme.onSurface.toArgb()
    val linkColor = MaterialTheme.colorScheme.primary.toArgb()
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(2.dp),
        colors = CardDefaults.cardColors(containerColor = LocalMumlaChrome.current.card),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(8.dp),
            horizontalAlignment = if (end) Alignment.End else Alignment.Start,
        ) {
            if (text != null) {
                val header = if (text.targetNames.isNotEmpty()) {
                    stringResource(R.string.chat_message_to, text.actorName ?: "", text.targetNames[0])
                } else {
                    text.actorName ?: stringResource(R.string.unknown)
                }
                Text(header, Modifier.padding(bottom = 4.dp), fontSize = 11.sp, color = ChatMeta)
            }
                        AndroidView(
                factory = { ctx ->
                    TextView(ctx).apply {
                        setTextIsSelectable(true)
                        movementMethod = LinkMovementMethod.getInstance()
                    }
                },
                modifier = Modifier.padding(bottom = 4.dp),
                update = { view ->
                    view.setTextColor(textColor)
                    view.setLinkTextColor(linkColor)
                    view.gravity = if (end) Gravity.RIGHT else Gravity.LEFT
                    view.text = renderChatHtml(message.body, imageGetter)
                },
            )
            Text(time, fontSize = 11.sp, color = ChatMeta)
        }
    }
}

/**
 * Server HTML with its links replaced: http(s) links open through a
 * chooser, every other scheme becomes plain text.
 */
private fun renderChatHtml(body: String, imageGetter: MumbleImageGetter): CharSequence {
    val rendered = HtmlCompat.fromHtml(body, HtmlCompat.FROM_HTML_MODE_LEGACY, imageGetter, null)
    val spannable = SpannableString(rendered)
    for (span in spannable.getSpans(0, spannable.length, URLSpan::class.java)) {
        val start = spannable.getSpanStart(span)
        val end = spannable.getSpanEnd(span)
        val flags = spannable.getSpanFlags(span)
        spannable.removeSpan(span)
        val target = ChatLinkPolicy.handleClick(span.url) ?: continue
        spannable.setSpan(object : ClickableSpan() {
            override fun onClick(widget: View) {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(target))
                widget.context.startActivity(Intent.createChooser(intent, null))
            }
        }, start, end, flags)
    }
    return spannable
}

/** The picked image, upright and at most 1600 px a side. */
private fun loadImage(context: Context, uri: Uri): Bitmap? {
    var flipped = false
    var rotation = 0
    try {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val exif = ExifInterface(stream)
            flipped = exif.isFlipped
            rotation = exif.rotationDegrees
        }
    } catch (e: IOException) {
        Log.w(TAG, "exception when getting orientation: $e")
    }
    val decoded = try {
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
    } catch (e: IOException) {
        Log.w(TAG, "exception when opening stream: $e")
        null
    } ?: return null
    var bitmap: Bitmap = decoded
    if (flipped || rotation > 0) {
        val matrix = Matrix()
        if (flipped) matrix.postScale(-1f, 1f, bitmap.width / 2f, bitmap.height / 2f)
        if (rotation > 0) matrix.postRotate(rotation.toFloat())
        bitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false)
    }
    return BitmapUtils.resizeKeepingAspect(bitmap, 1600, 1600)
}

/**
 * An `<img>` message within [maxSize] characters (0 = no limit): JPEG
 * quality steps down, then the image shrinks to no less than 320 px.
 */
private fun encodeImage(initial: Bitmap, maxSize: Int): String? {
    var bitmap = initial
    while (true) {
        var quality = 97
        do {
            val stream = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)) {
                val base64 = Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
                val message = "<img src=\"data:image/jpeg;base64," +
                    URLEncoder.encode(base64, Charsets.UTF_8.name()) + "\"/>"
                if (maxSize == 0 || message.length <= maxSize) return message
            }
            quality -= 15
        } while (quality > 10)
        if (maxSize <= 0 || bitmap.width <= 320 || bitmap.height <= 320) return null
        bitmap = BitmapUtils.resizeKeepingAspect(
            bitmap,
            maxOf(320, bitmap.width * 2 / 3),
            maxOf(320, bitmap.height * 2 / 3),
        )
    }
}
