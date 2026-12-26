package io.github.alejandro12120.vela.servers

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.keys.KeysViewModel

@Composable
fun ServerForm(
    id: String,
    initial: Server?,
    model: ServersViewModel,
    keys: KeysViewModel,
    onCancel: () -> Unit,
    onKeys: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(initial?.name.orEmpty()) }
    var host by rememberSaveable { mutableStateOf(initial?.host.orEmpty()) }
    var port by rememberSaveable { mutableStateOf(initial?.port?.toString() ?: "22") }
    var user by rememberSaveable { mutableStateOf(initial?.user.orEmpty()) }
    var auth by rememberSaveable { mutableStateOf(initial?.auth ?: ServerAuth.KEY) }
    var keyId by rememberSaveable { mutableStateOf(initial?.keyId?.ifBlank { null }) }
    var initialRemotePath by rememberSaveable { mutableStateOf(initial?.initialRemotePath.orEmpty()) }
    var submitted by rememberSaveable { mutableStateOf(false) }
    var hostEdited by rememberSaveable { mutableStateOf(false) }
    var portEdited by rememberSaveable { mutableStateOf(false) }
    var userEdited by rememberSaveable { mutableStateOf(false) }
    var startingFolderEdited by rememberSaveable { mutableStateOf(false) }
    var chooseKey by rememberSaveable { mutableStateOf(false) }
    val selectedKey = keys.keys.find { it.id == keyId }
    val hostError = (submitted || hostEdited) && !validHost(host.trim())
    val portError = (submitted || portEdited) && parsePort(port) == null
    val userError = (submitted || userEdited) && user.isBlank()
    val startingFolderError = (submitted || startingFolderEdited) && !validInitialRemotePath(initialRemotePath)
    val usesPassword = auth == ServerAuth.PASSWORD
    val keyError = !usesPassword && !keys.loading && !keys.loadFailed && selectedKey == null && (submitted || keyId != null)
    BackHandler(enabled = !chooseKey) { if (!model.working) onCancel() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(if (initial == null) R.string.add_server else R.string.edit_server)) },
                navigationIcon = {
                    IconButton(onClick = onCancel, enabled = !model.working) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().imePadding()
                .verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.server_name)) },
                supportingText = { Text(stringResource(R.string.server_name_hint)) },
                singleLine = true,
                enabled = !model.working,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = host,
                onValueChange = { host = it; hostEdited = true },
                label = { Text(stringResource(R.string.server_host)) },
                supportingText = { Text(stringResource(if (hostError) R.string.host_help else R.string.host_hint)) },
                isError = hostError,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                enabled = !model.working,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = port,
                onValueChange = { port = it; portEdited = true },
                label = { Text(stringResource(R.string.server_port)) },
                supportingText = { if (portError) Text(stringResource(R.string.port_help)) },
                isError = portError,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                enabled = !model.working,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = user,
                onValueChange = { user = it; userEdited = true },
                label = { Text(stringResource(R.string.server_user)) },
                supportingText = { if (userError) Text(stringResource(R.string.user_help)) },
                isError = userError,
                singleLine = true,
                enabled = !model.working,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(stringResource(R.string.server_auth), style = MaterialTheme.typography.titleSmall)
            Column(Modifier.fillMaxWidth().selectableGroup()) {
                ListItem(
                    selected = !usesPassword,
                    onClick = { auth = ServerAuth.KEY },
                    enabled = !model.working,
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    leadingContent = { RadioButton(selected = !usesPassword, onClick = null, enabled = !model.working) },
                ) { Text(stringResource(R.string.auth_key)) }
                ListItem(
                    selected = usesPassword,
                    onClick = { auth = ServerAuth.PASSWORD },
                    enabled = !model.working,
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    leadingContent = { RadioButton(selected = usesPassword, onClick = null, enabled = !model.working) },
                    supportingContent = { Text(stringResource(R.string.auth_password_note)) },
                ) { Text(stringResource(R.string.auth_password)) }
            }
            if (!usesPassword) {
                Text(stringResource(R.string.server_key), style = MaterialTheme.typography.titleSmall)
                OutlinedButton(
                    onClick = { chooseKey = true },
                    enabled = !model.working && !keys.loading && !keys.loadFailed && keys.keys.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(selectedKey?.name ?: stringResource(R.string.choose_key)) }
                if (keyError) Text(stringResource(R.string.key_help), color = MaterialTheme.colorScheme.error)
                if (keys.loading) CircularProgressIndicator()
                if (!keys.loading && !keys.loadFailed && keys.keys.isEmpty()) {
                    Text(stringResource(R.string.server_needs_key))
                    TextButton(onClick = onKeys) { Text(stringResource(R.string.create_key)) }
                }
                if (keys.loadFailed) {
                    Text(stringResource(R.string.keys_load_failed), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = keys::refresh) { Text(stringResource(R.string.try_again)) }
                }
            }
            OutlinedTextField(
                value = initialRemotePath,
                onValueChange = { initialRemotePath = it; startingFolderEdited = true },
                label = { Text(stringResource(R.string.server_starting_folder)) },
                supportingText = {
                    Text(stringResource(if (startingFolderError) R.string.starting_folder_help else R.string.starting_folder_hint))
                },
                isError = startingFolderError,
                singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                enabled = !model.working,
                modifier = Modifier.fillMaxWidth(),
            )
            model.storageError?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            if (model.working) CircularProgressIndicator()
            Button(
                enabled = !model.working && !model.loading && (usesPassword || (!keys.loading && !keys.loadFailed)),
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    submitted = true
                    val parsedPort = parsePort(port)
                    val validAuth = usesPassword || selectedKey != null
                    if (validHost(host.trim()) && parsedPort != null && user.isNotBlank() && validAuth &&
                        validInitialRemotePath(initialRemotePath)
                    ) {
                        model.save(
                            Server(
                                id,
                                name.trim(),
                                host.trim(),
                                parsedPort,
                                user.trim(),
                                if (usesPassword) "" else selectedKey!!.id,
                                auth,
                                initialRemotePath.trim(),
                            ),
                        )
                    }
                },
            ) { Text(stringResource(R.string.save)) }
            TextButton(onClick = onCancel, enabled = !model.working, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.cancel))
            }
        }
    }
    if (chooseKey) {
        AlertDialog(
            onDismissRequest = { chooseKey = false },
            title = { Text(stringResource(R.string.choose_key)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                    keys.keys.forEach { key ->
                        ListItem(
                            selected = key.id == keyId,
                            onClick = { keyId = key.id; chooseKey = false },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            leadingContent = { RadioButton(selected = key.id == keyId, onClick = null) },
                            supportingContent = {
                                if (key.requiresBiometric) Text(stringResource(R.string.requires_biometrics))
                            },
                        ) { Text(key.name) }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { chooseKey = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
