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

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import se.lublin.humla.model.Server
import se.lublin.humla.net.SrvResolver
import se.lublin.mumla.AppContainer
import se.lublin.mumla.R
import se.lublin.mumla.servers.ServerInfoResponse
import se.lublin.mumla.servers.pingServer

/** What the server edit dialog does with its result. */
enum class EditAction { ADD, EDIT, CONNECT }

/** An open server edit dialog. A link's server hides the name field. */
data class EditRequest(
    val server: Server?,
    val action: EditAction,
    val ignoreTitle: Boolean,
    val urlPassword: Boolean = false,
)

private val pingDispatcher = Dispatchers.IO.limitedParallelism(50)

@Composable
fun ServersActions(onEdit: (EditRequest) -> Unit) {
    IconButton(onClick = { onEdit(EditRequest(null, EditAction.ADD, false)) }) {
        Icon(drawablePainter(R.drawable.ic_action_add_dark), stringResource(R.string.add), Modifier.requiredSize(32.dp), tint = Color.Unspecified)
    }
    IconButton(onClick = { onEdit(EditRequest(null, EditAction.CONNECT, true)) }) {
        Icon(drawablePainter(R.drawable.ic_action_quick_connect), stringResource(R.string.quickConnect), Modifier.requiredSize(32.dp), tint = Color.Unspecified)
    }
}

/** The saved servers, pinged, with connect on tap. [version] reloads them. */
@Composable
fun ServersScreen(
    container: AppContainer,
    version: Int,
    onConnect: (Server) -> Unit,
    onEdit: (EditRequest) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var servers by remember { mutableStateOf<List<Server>?>(null) }
    val pings = remember { mutableStateMapOf<Long, ServerInfoResponse>() }
    var deleting by remember { mutableStateOf<Server?>(null) }
    // Reload and re-ping on every resume, as the old fragment did.
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumes++
        onPauseOrDispose {}
    }
    LaunchedEffect(version, resumes) {
        if (resumes == 0) return@LaunchedEffect
        val loaded = container.database.getServers()
        servers = loaded
        pings.clear()
        val resolver = SrvResolver()
        for (server in loaded) {
            launch {
                pings[server.id] = withContext(pingDispatcher) { pingServer(server, resolver) }
            }
        }
    }
    val list = servers ?: return
    if (list.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.no_servers), fontWeight = FontWeight.Light, textAlign = TextAlign.Center)
        }
        return
    }
    LazyVerticalGrid(
        GridCells.Adaptive(320.dp),
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(list, key = { it.id }) { server ->
            ServerCard(
                server = server,
                ping = pings[server.id],
                onClick = { onConnect(server) },
                onEdit = { onEdit(EditRequest(server, EditAction.EDIT, false)) },
                onShare = {
                    val intent = Intent(Intent.ACTION_SEND)
                        .putExtra(Intent.EXTRA_TEXT, context.getString(R.string.shareMessage, shareUrl(server)))
                        .setType("text/plain")
                    context.startActivity(intent)
                },
                onDelete = { deleting = server },
            )
        }
    }
    val doomed = deleting
    if (doomed != null) {
        ConfirmDialog(
            message = stringResource(R.string.confirm_delete_server),
            confirmText = stringResource(R.string.delete),
            onConfirm = {
                scope.launch {
                    container.database.removeServer(doomed)
                    servers = servers?.filter { it.id != doomed.id }
                }
            },
            onDismiss = { deleting = null },
        )
    }
}

/** A `mumble://` link without the password; IPv6 hosts are bracketed. */
private fun shareUrl(server: Server): String {
    val raw = server.host ?: ""
    val bare = if (raw.startsWith("[") && raw.endsWith("]") && raw.length > 2) raw.substring(1, raw.length - 1) else raw
    val host = if (bare.contains(':')) "[$bare]" else bare
    return "mumble://" + host + (if (server.port == 0) "" else ":" + server.port) + "/"
}

/** The old server card: light type, status line over user and host rows, overflow in the corner. */
@Composable
private fun ServerCard(
    server: Server,
    ping: ServerInfoResponse?,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(2.dp),
        colors = CardDefaults.cardColors(containerColor = LocalMumlaChrome.current.card),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Box(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
            Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 10.dp, bottom = 18.dp)) {
                Text(
                    server.getName() ?: "",
                    Modifier.fillMaxWidth(),
                    color = secondary,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Light,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(Modifier.fillMaxWidth().height(30.dp).padding(bottom = 2.dp), contentAlignment = Alignment.CenterStart) {
                    when {
                        ping == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        ping.isDummy -> Text(stringResource(R.string.offline), color = secondary, fontWeight = FontWeight.Light)
                        else -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    stringResource(R.string.online) + " (" + ping.getVersionString() + ")",
                                    color = secondary,
                                    fontWeight = FontWeight.Light,
                                )
                                Text(
                                    "${ping.currentUsers}/${ping.maximumUsers}",
                                    Modifier.padding(start = 8.dp),
                                    color = secondary,
                                    fontWeight = FontWeight.Light,
                                    maxLines = 1,
                                )
                            }
                            Text(
                                "${ping.latency}ms",
                                Modifier.align(Alignment.CenterEnd),
                                color = secondary,
                                fontWeight = FontWeight.Light,
                            )
                        }
                    }
                }
                ServerCardLine(R.drawable.ic_user_light, server.username ?: "", Modifier.padding(bottom = 4.dp))
                ServerCardLine(R.drawable.ic_server_light, server.host + (if (server.port == 0) "" else ":" + server.port))
            }
            Box(Modifier.align(Alignment.TopEnd)) {
                Image(
                    drawablePainter(R.drawable.ic_menu_moreoverflow_card_dark_normal),
                    null,
                    Modifier
                        .clickable { menu = true }
                        .padding(top = 4.dp, end = 8.dp),
                )
                MumlaMenu(menu, onDismissRequest = { menu = false }) {
                    MumlaMenuItem(stringResource(R.string.edit)) { menu = false; onEdit() }
                    MumlaMenuItem(stringResource(R.string.share)) { menu = false; onShare() }
                    MumlaMenuItem(stringResource(R.string.delete)) { menu = false; onDelete() }
                }
            }
        }
    }
}

@Composable
private fun ServerCardLine(icon: Int, text: String, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(drawablePainter(icon), null, Modifier.padding(end = 5.dp), tint = MaterialTheme.colorScheme.onSurface)
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Add, edit, or connect to a server. Blank username means the default. */
@Composable
fun ServerEditDialog(
    request: EditRequest,
    defaultUsername: String,
    onDone: (EditAction, Server) -> Unit,
    onDismiss: () -> Unit,
) {
    val old = request.server
    var name by rememberSaveable { mutableStateOf(old?.getName() ?: "") }
    var host by rememberSaveable { mutableStateOf(old?.host ?: "") }
    var port by rememberSaveable { mutableStateOf(if (old == null || old.port == 0) "" else old.port.toString()) }
    var username by rememberSaveable { mutableStateOf(old?.username ?: "") }
    var password by rememberSaveable { mutableStateOf(old?.password ?: "") }
    var hostError by remember { mutableStateOf(false) }
    var portError by remember { mutableStateOf(false) }
    val actionText = stringResource(
        when (request.action) {
            EditAction.ADD -> R.string.add
            EditAction.EDIT -> android.R.string.ok
            EditAction.CONNECT -> R.string.connect
        },
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            // The old dialog_server_edit: small labels over plain underlined fields,
            // host and a narrow port on one row.
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (request.urlPassword && old != null && password == old.password) {
                    Text(
                        stringResource(R.string.server_edit_url_password_warning),
                        Modifier.padding(bottom = 8.dp),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (!request.ignoreTitle) {
                    FieldLabel(stringResource(R.string.server_label))
                    UnderlinedField(name, { name = it }, Modifier.fillMaxWidth())
                }
                Row(Modifier.fillMaxWidth()) {
                    FieldLabel(stringResource(R.string.server_host), Modifier.weight(1f))
                    FieldLabel(stringResource(R.string.server_port))
                }
                Row(Modifier.fillMaxWidth()) {
                    UnderlinedField(
                        host,
                        { host = it; hostError = false },
                        Modifier.weight(1f),
                        error = if (hostError) stringResource(R.string.invalid_host) else null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                    UnderlinedField(
                        port,
                        { if (it.length <= 5) { port = it; portError = false } },
                        // maxEms="5" at the field's 18sp.
                        Modifier.widthIn(max = with(LocalDensity.current) { (5 * 18).sp.toDp() } + 8.dp),
                        hint = stringResource(R.string.default_),
                        error = if (portError) stringResource(R.string.invalid_port_range) else null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                }
                FieldLabel(stringResource(R.string.server_username))
                UnderlinedField(username, { username = it }, Modifier.fillMaxWidth(), hint = defaultUsername)
                FieldLabel(stringResource(R.string.server_password))
                UnderlinedField(
                    password,
                    { password = it },
                    Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val portValue = port.trim().toIntOrNull()
                hostError = host.isBlank()
                portError = port.isNotBlank() && (portValue == null || portValue !in 1..65535)
                if (hostError || portError) return@TextButton
                val server = Server(
                    old?.id ?: -1,
                    name.trim(),
                    host.trim(),
                    portValue ?: 0,
                    username.trim().ifEmpty { defaultUsername },
                    password,
                )
                onDismiss()
                onDone(request.action, server)
            }) { Text(actionText) }
        },
        dismissButton = { CancelButton(onDismiss) },
    )
}

@Composable
private fun FieldLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
}
