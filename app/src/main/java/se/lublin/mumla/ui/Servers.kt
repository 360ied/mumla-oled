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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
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
        Icon(Icons.Default.Add, stringResource(R.string.add))
    }
    IconButton(onClick = { onEdit(EditRequest(null, EditAction.CONNECT, true)) }) {
        Icon(Icons.Default.FlashOn, stringResource(R.string.quickConnect))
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
    LaunchedEffect(version) {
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
            Text(stringResource(R.string.no_servers), Modifier.padding(32.dp))
        }
        return
    }
    LazyVerticalGrid(GridCells.Adaptive(300.dp), Modifier.fillMaxSize().padding(4.dp)) {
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
    Card(
        Modifier.fillMaxWidth().padding(4.dp).clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = LocalMumlaChrome.current.card),
    ) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(server.getName() ?: "", style = MaterialTheme.typography.titleLarge)
                Text(server.username ?: "")
                Text(server.host + (if (server.port == 0) "" else ":" + server.port))
                when {
                    ping == null -> CircularProgressIndicator(Modifier.padding(top = 4.dp).size(20.dp), strokeWidth = 2.dp)
                    ping.isDummy -> Text(stringResource(R.string.offline), color = MaterialTheme.colorScheme.error)
                    else -> Text(
                        stringResource(R.string.online) + " (" + ping.getVersionString() + ")  " +
                            ping.currentUsers + "/" + ping.maximumUsers + "  " + ping.latency + "ms",
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, null) }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem({ Text(stringResource(R.string.edit)) }, { menu = false; onEdit() })
                    DropdownMenuItem({ Text(stringResource(R.string.share)) }, { menu = false; onShare() })
                    DropdownMenuItem({ Text(stringResource(R.string.delete)) }, { menu = false; onDelete() })
                }
            }
        }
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
            Column {
                if (!request.ignoreTitle) {
                    OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.server_label)) }, singleLine = true)
                }
                OutlinedTextField(
                    host, { host = it; hostError = false },
                    label = { Text(stringResource(R.string.server_host)) },
                    isError = hostError,
                    supportingText = if (hostError) ({ Text(stringResource(R.string.invalid_host)) }) else null,
                    singleLine = true,
                )
                OutlinedTextField(
                    port, { port = it; portError = false },
                    label = { Text(stringResource(R.string.server_port)) },
                    placeholder = { Text("64738") },
                    isError = portError,
                    supportingText = if (portError) ({ Text(stringResource(R.string.invalid_port_range)) }) else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
                OutlinedTextField(
                    username, { username = it },
                    label = { Text(stringResource(R.string.server_username)) },
                    placeholder = { Text(defaultUsername) },
                    singleLine = true,
                )
                OutlinedTextField(
                    password, { password = it },
                    label = { Text(stringResource(R.string.server_password)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                )
                if (request.urlPassword && old != null && password == old.password) {
                    Text(
                        stringResource(R.string.server_edit_url_password_warning),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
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
