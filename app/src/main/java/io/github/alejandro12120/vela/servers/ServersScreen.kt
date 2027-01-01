package io.github.alejandro12120.vela.servers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.keys.KeysViewModel
import io.github.alejandro12120.vela.transfers.TransferRow

@Composable
fun ServersScreen(
    model: ServersViewModel,
    keys: KeysViewModel,
    snackbarHost: @Composable () -> Unit,
    onKeys: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (Server) -> Unit,
) {
    var menuId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteId by rememberSaveable { mutableStateOf<String?>(null) }
    val deleting = model.servers.find { it.id == deleteId }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.servers_title)) },
                actions = {
                    IconButton(onClick = onKeys) {
                        Icon(painterResource(R.drawable.ic_key), stringResource(R.string.keys_title))
                    }
                },
            )
        },
        snackbarHost = snackbarHost,
        floatingActionButton = {
            ExtendedFloatingActionButton(onClick = onAdd) {
                Icon(painterResource(R.drawable.ic_add), null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.add_server))
            }
        },
    ) { padding ->
        LazyColumn(
            Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(bottom = 104.dp),
        ) {
            if (model.transfers.active) {
                item { Text(stringResource(R.string.transfer_session_busy), Modifier.padding(16.dp)) }
                items(model.transfers.items, key = { it.id }) { state ->
                    TransferRow(state) { model.transfers.cancel(state.id) }
                }
            }
            if (model.loading || keys.loading) {
                item { CircularProgressIndicator(Modifier.padding(16.dp)) }
            }
            model.storageError?.let { error ->
                item {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(error), color = MaterialTheme.colorScheme.error)
                        if (error == R.string.servers_load_failed) {
                            TextButton(onClick = model::refresh) { Text(stringResource(R.string.try_again)) }
                        }
                    }
                }
            }
            if (keys.loadFailed) {
                item {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.keys_load_failed), color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = keys::refresh) { Text(stringResource(R.string.try_again)) }
                    }
                }
            }
            if (!model.loading && model.servers.isEmpty() && model.storageError == null) {
                item {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.servers_empty_title), style = MaterialTheme.typography.titleLarge)
                        Text(stringResource(R.string.servers_empty_body))
                        if (!keys.loading && !keys.loadFailed && keys.keys.isEmpty()) {
                            Text(stringResource(R.string.server_needs_key))
                            Button(onClick = onKeys) { Text(stringResource(R.string.create_key)) }
                        }
                    }
                }
            }
            items(model.servers, key = { it.id }) { server ->
                val key = if (server.usesPassword) null else keys.keys.find { it.id == server.keyId }
                ListItem(
                    onClick = {
                        if (server.usesPassword || key != null) model.connectTo(server) else onEdit(server)
                    },
                    enabled = (server.usesPassword || (!keys.loading && !keys.loadFailed)) && !model.transfers.active,
                    supportingContent = {
                        Column {
                            Text(stringResource(R.string.server_destination, server.user, server.address))
                            when {
                                server.usesPassword -> Text(stringResource(R.string.server_auth_password_row))
                                keys.loading -> Text(stringResource(R.string.keys_loading))
                                keys.loadFailed -> Text(stringResource(R.string.keys_load_failed))
                                key != null -> Text(stringResource(R.string.server_key_name, key.name))
                                else -> Text(
                                    stringResource(R.string.server_key_missing),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    },
                    trailingContent = {
                        Box {
                            IconButton(onClick = { menuId = server.id }, enabled = !model.working) {
                                Icon(
                                    painterResource(R.drawable.ic_more_vert),
                                    stringResource(R.string.server_options, server.displayName),
                                )
                            }
                            DropdownMenu(expanded = menuId == server.id, onDismissRequest = { menuId = null }) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.edit)) },
                                    onClick = { menuId = null; onEdit(server) },
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.delete)) },
                                    onClick = { menuId = null; deleteId = server.id },
                                )
                            }
                        }
                    },
                ) { Text(server.displayName) }
            }
        }
    }
    if (deleting != null) {
        AlertDialog(
            onDismissRequest = { if (!model.working) deleteId = null },
            title = { Text(stringResource(R.string.delete_server_title, deleting.displayName)) },
            text = { Text(stringResource(R.string.delete_server_body)) },
            confirmButton = {
                TextButton(
                    enabled = !model.working,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = { model.delete(deleting.id); deleteId = null },
                ) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(enabled = !model.working, onClick = { deleteId = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}
