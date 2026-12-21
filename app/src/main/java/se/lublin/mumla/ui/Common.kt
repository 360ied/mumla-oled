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

import android.graphics.drawable.Drawable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlin.math.roundToInt
import se.lublin.mumla.R

/** A ViewModel that lives exactly as long as the calling composable. */
@Composable
inline fun <reified T : ViewModel> scopedViewModel(noinline create: () -> T): T {
    val owner = remember {
        object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
    }
    DisposableEffect(owner) { onDispose { owner.viewModelStore.clear() } }
    return viewModel(owner) { create() }
}

@Composable
fun CancelButton(onClick: () -> Unit) {
    TextButton(onClick = onClick) { Text(stringResource(android.R.string.cancel)) }
}

/** A yes/no question; [onConfirm] runs before the dialog closes. */
@Composable
fun ConfirmDialog(
    message: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmText: String = stringResource(R.string.confirm),
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = {
                onConfirm()
                onDismiss()
            }) { Text(confirmText) }
        },
        dismissButton = { CancelButton(onDismiss) },
    )
}

@Composable
fun CheckRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, onChange)
        Text(text)
    }
}

/**
 * A painter for any resource drawable, at the drawable's density-scaled
 * size. [androidx.compose.ui.res.painterResource] cannot load layer-lists
 * (the talk-state rings) and draws the old PNG icons at their raw bucket
 * pixel size, which on a ~3.75x screen is about half their dp size.
 */
@Composable
fun drawablePainter(id: Int): Painter {
    val context = LocalContext.current
    return remember(context, id) { DrawablePainter(checkNotNull(context.getDrawable(id)) { "drawable $id" }) }
}

private class DrawablePainter(private val drawable: Drawable) : Painter() {
    override val intrinsicSize: Size
        get() = if (drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0) {
            Size(drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat())
        } else {
            Size.Unspecified
        }

    override fun DrawScope.onDraw() {
        drawable.setBounds(0, 0, size.width.roundToInt(), size.height.roundToInt())
        drawIntoCanvas { drawable.draw(it.nativeCanvas) }
    }
}

/**
 * An `EditText`-style field: bare 18sp text over a single underline, which
 * thickens in the primary color on focus. [error] shows under the line.
 */
@Composable
fun UnderlinedField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    error: String? = null,
    maxLines: Int = 1,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val colors = MaterialTheme.colorScheme
    val textStyle = LocalTextStyle.current.copy(fontSize = 18.sp, color = colors.onSurface)
    val line = when {
        error != null -> colors.error
        focused -> colors.primary
        else -> colors.onSurfaceVariant
    }
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.heightIn(min = 48.dp),
        textStyle = textStyle,
        singleLine = maxLines == 1,
        maxLines = maxLines,
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        visualTransformation = visualTransformation,
        interactionSource = interaction,
        decorationBox = { inner ->
            Column(Modifier.heightIn(min = 48.dp), verticalArrangement = Arrangement.Center) {
                Box(Modifier.padding(horizontal = 4.dp, vertical = 10.dp)) {
                    if (value.isEmpty() && hint != null) {
                        Text(hint, style = textStyle, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    inner()
                }
                HorizontalDivider(
                    Modifier.padding(horizontal = 4.dp),
                    thickness = if (focused || error != null) 2.dp else 1.dp,
                    color = line,
                )
                if (error != null) {
                    Text(error, Modifier.padding(horizontal = 4.dp, vertical = 2.dp), color = colors.error, fontSize = 12.sp)
                }
            }
        },
    )
}

/** A popup menu: 2dp corners like the cards, on the chrome menu surface and edge. */
@Composable
fun MumlaMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    offset: DpOffset = DpOffset.Zero,
    content: @Composable ColumnScope.() -> Unit,
) {
    val chrome = LocalMumlaChrome.current
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        offset = offset,
        shape = RoundedCornerShape(2.dp),
        containerColor = chrome.menu,
        border = chrome.menuBorder?.let { BorderStroke(1.dp, it) },
        content = content,
    )
}

/** How a [MumlaMenuItem] shows its state, always at the trailing edge. */
enum class MenuMark { NONE, CHECK, RADIO, SUBMENU }

/** The app's own base text at 16sp: regular, no letter spacing, natural line height. */
private val MenuText = TextStyle(fontSize = 16.sp)

/** A popup menu row: [MenuText], its checkbox, radio, or submenu arrow at the end. */
@Composable
fun MumlaMenuItem(text: String, mark: MenuMark = MenuMark.NONE, checked: Boolean = false, onClick: () -> Unit) {
    DropdownMenuItem(
        // An explicit style, not a size override: the menu item would otherwise
        // inherit labelLarge's medium weight, letter spacing, and fixed line height.
        text = { Text(text, style = MenuText) },
        onClick = onClick,
        trailingIcon = when (mark) {
            MenuMark.NONE -> null
            MenuMark.CHECK -> ({ Checkbox(checked, null) })
            MenuMark.RADIO -> ({ RadioButton(checked, null) })
            MenuMark.SUBMENU -> ({ Icon(Icons.AutoMirrored.Filled.ArrowRight, null) })
        },
    )
}

/**
 * A busy dialog: [message] as ordinary dialog body text over a thin
 * indeterminate bar, like the old dialog_progress. A headline-sized title
 * for a one-line status dwarfed the toolbar and wrapped.
 */
@Composable
fun ProgressDialog(message: String, onDismissRequest: () -> Unit = {}) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        text = {
            Column {
                Text(message)
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 16.dp))
            }
        },
        confirmButton = {},
    )
}
