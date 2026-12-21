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

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import se.lublin.mumla.AppContainer
import se.lublin.mumla.R
import se.lublin.mumla.channel.ServerInfoViewModel

/** The connected server's version, latency, bandwidth, and codec. */
@Composable
fun ServerInfoScreen(vm: ServerInfoViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    if (!state.connected) return
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
    ) {
        val lines = listOfNotNull(
            state.release?.let { stringResource(R.string.server_info_protocol, it) },
            stringResource(R.string.server_info_version, state.osName ?: "", state.osVersion ?: ""),
            latencyText(state.tcpLatencyMicros),
            latencyText(state.udpLatencyMicros),
            if (state.host != null && state.port != null) {
                stringResource(R.string.server_info_host, state.host!!, state.port!!)
            } else {
                null
            },
            stringResource(R.string.server_info_max_bandwidth, (state.maxBandwidth ?: -1) / 1000f),
            state.currentBandwidth?.let { stringResource(R.string.server_info_current_bandwidth, it / 1000f) },
            stringResource(R.string.server_info_codec, state.codecName ?: "<null>"),
        )
        for (line in lines) {
            Text(line, Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
private fun latencyText(micros: Long?): String =
    if (micros == null) {
        stringResource(R.string.server_info_latency_unknown)
    } else {
        stringResource(R.string.server_info_latency, micros * 1e-3f)
    }

/** The connected server's access tokens: add and remove. */
@Composable
fun TokensScreen(container: AppContainer, serverId: Long) {
    val vm = scopedViewModel { container.accessTokenViewModel(serverId) }
    val tokens by vm.tokens.collectAsStateWithLifecycle()
    var text by rememberSaveable { mutableStateOf("") }
    fun add() {
        vm.add(text)
        text = ""
    }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f)) {
            items(tokens) { token ->
                Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(token, Modifier.weight(1f))
                    IconButton(onClick = { vm.remove(token) }) {
                        Icon(Icons.Default.Delete, stringResource(R.string.delete))
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text(stringResource(R.string.accessAdd)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { add() }),
            )
            IconButton(onClick = { add() }) { Icon(Icons.Default.Add, stringResource(R.string.add)) }
        }
    }
}
