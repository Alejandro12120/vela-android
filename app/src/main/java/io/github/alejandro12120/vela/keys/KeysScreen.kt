package io.github.alejandro12120.vela.keys

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import io.github.alejandro12120.vela.R
import java.text.DateFormat
import java.util.Date

@Composable
fun KeysScreen(model: KeysViewModel, onBack: () -> Unit) {
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var showNewKey by rememberSaveable { mutableStateOf(false) }
    var showImportKey by remember { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val selected = model.keys.find { it.id == selectedId }
    val snackbar = remember { SnackbarHostState() }
    val resources = LocalResources.current

    BackHandler(enabled = !showNewKey && !showImportKey && !confirmDelete) {
        if (selectedId != null) selectedId = null else onBack()
    }
    LaunchedEffect(selectedId, model.loading, model.keys) {
        if (!model.loading && selectedId != null) {
            if (selected == null) {
                selectedId = null
                confirmDelete = false
            } else {
                model.loadPublicKey(selected.id)
            }
        }
    }
    LaunchedEffect(model.createdKeyId) {
        model.createdKeyId?.let {
            showNewKey = false
            showImportKey = false
            selectedId = it
            model.acknowledgeCreation()
        }
    }
    LaunchedEffect(model.error) {
        model.error?.let {
            if (it == R.string.key_delete_failed) confirmDelete = false
            snackbar.showSnackbar(resources.getString(it))
            model.dismissError()
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(if (selectedId == null) R.string.keys_title else R.string.key_details)) },
                navigationIcon = {
                    IconButton(onClick = { if (selectedId != null) selectedId = null else onBack() }) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back))
                    }
                },
                actions = {
                    if (selectedId == null && KeystoreKeys.canImportEd25519) {
                        IconButton(
                            enabled = !model.working,
                            onClick = {
                                model.dismissImportError()
                                showImportKey = true
                            },
                        ) {
                            Icon(painterResource(R.drawable.ic_key), stringResource(R.string.import_key))
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            if (selectedId == null) {
                ExtendedFloatingActionButton(onClick = { showNewKey = true }) {
                    Icon(painterResource(R.drawable.ic_add), contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.new_key))
                }
            }
        },
    ) { contentPadding ->
        when {
            model.loading -> Column(Modifier.padding(contentPadding).padding(16.dp)) {
                Loading(R.string.keys_loading)
            }
            selected != null -> KeyDetail(
                key = selected,
                publicKey = model.publicKeys[selected.id],
                exportFailed = selected.id in model.failedExports,
                working = model.working,
                modifier = Modifier.padding(contentPadding),
                onRetry = { model.loadPublicKey(selected.id) },
                onDelete = { confirmDelete = true },
            )
            else -> LazyColumn(
                modifier = Modifier.padding(contentPadding).fillMaxSize(),
                contentPadding = PaddingValues(bottom = 104.dp),
            ) {
                if (model.loadFailed) {
                    item {
                        Column(Modifier.padding(24.dp)) {
                            Text(stringResource(R.string.keys_load_failed), color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = model::refresh) { Text(stringResource(R.string.try_again)) }
                        }
                    }
                } else if (model.keys.isEmpty()) {
                    item {
                        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(stringResource(R.string.keys_empty_title), style = MaterialTheme.typography.titleLarge)
                            Text(stringResource(R.string.keys_empty_body), style = MaterialTheme.typography.bodyLarge)
                            Button(onClick = { showNewKey = true }) { Text(stringResource(R.string.create_key)) }
                            if (KeystoreKeys.canImportEd25519) {
                                OutlinedButton(onClick = {
                                    model.dismissImportError()
                                    showImportKey = true
                                }) { Text(stringResource(R.string.import_key)) }
                            }
                        }
                    }
                }
                items(model.keys, key = { it.id }) { key ->
                    ListItem(
                        onClick = { selectedId = key.id },
                        supportingContent = {
                            Column {
                                Text(createdDate(key))
                                if (key.requiresBiometric) Text(stringResource(R.string.requires_biometrics))
                            }
                        },
                    ) { Text(key.name) }
                }
            }
        }
    }

    if (showNewKey) {
        NewKeyDialog(model, onDismiss = {
            showNewKey = false
            model.dismissCreationError()
        })
    }
    if (showImportKey && KeystoreKeys.canImportEd25519) {
        ImportKeyDialog(model, onDismiss = {
            showImportKey = false
            model.dismissImportError()
        })
    }
    if (confirmDelete && selected != null) {
        AlertDialog(
            onDismissRequest = { if (!model.working) confirmDelete = false },
            title = { Text(stringResource(R.string.delete_key_title, selected.name)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(stringResource(R.string.delete_key_warning, selected.name))
                    if (model.working) Loading(R.string.key_deleting)
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !model.working,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = { model.delete(selected.id) },
                ) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(enabled = !model.working, onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            properties = DialogProperties(dismissOnBackPress = !model.working, dismissOnClickOutside = !model.working),
        )
    }
}

@Composable
private fun KeyDetail(
    key: SshKey,
    publicKey: String?,
    exportFailed: Boolean,
    working: Boolean,
    modifier: Modifier,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val publicKeyLabel = stringResource(R.string.public_key)
    val shareTitle = stringResource(R.string.share_public_key)
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(key.name, style = MaterialTheme.typography.headlineSmall)
        Text(createdDate(key), style = MaterialTheme.typography.bodyMedium)
        if (key.requiresBiometric) Text(stringResource(R.string.requires_biometrics))
        Text(publicKeyLabel, style = MaterialTheme.typography.titleMedium)
        if (publicKey == null) {
            if (exportFailed) {
                Text(stringResource(R.string.key_export_failed), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
            } else {
                Loading(R.string.key_loading)
            }
        } else {
            SelectionContainer {
                Text(publicKey, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
            }
        }
        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = publicKey != null && !working,
            onClick = {
                checkNotNull(context.getSystemService(ClipboardManager::class.java))
                    .setPrimaryClip(ClipData.newPlainText(publicKeyLabel, publicKey))
                // minSdk 33: Android already shows clipboard confirmation; do not duplicate it.
            },
        ) { Text(stringResource(R.string.copy_public_key)) }
        OutlinedButton(
            modifier = Modifier.fillMaxWidth(),
            enabled = publicKey != null && !working,
            onClick = {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, publicKey)
                }
                context.startActivity(Intent.createChooser(send, shareTitle))
            },
        ) { Text(stringResource(R.string.share_public_key)) }
        TextButton(
            modifier = Modifier.fillMaxWidth(),
            enabled = !working,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            onClick = onDelete,
        ) { Text(stringResource(R.string.delete_key)) }
    }
}

@Composable
private fun NewKeyDialog(model: KeysViewModel, onDismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var nameEdited by rememberSaveable { mutableStateOf(false) }
    var requireBiometric by rememberSaveable { mutableStateOf(false) }
    val nameError = when {
        nameEdited && name.isBlank() -> R.string.key_name_required
        model.keys.any { it.name.equals(name.trim(), ignoreCase = true) } -> R.string.key_name_duplicate
        else -> null
    }
    val biometricLabel = stringResource(R.string.require_biometrics)
    AlertDialog(
        onDismissRequest = { if (!model.working) onDismiss() },
        title = { Text(stringResource(R.string.new_key)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        nameEdited = true
                        model.dismissCreationError()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !model.working,
                    label = { Text(stringResource(R.string.key_name)) },
                    singleLine = true,
                    isError = nameError != null,
                    supportingText = {
                        Text(stringResource(nameError ?: R.string.key_name_hint))
                    },
                )
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                        value = requireBiometric,
                        enabled = !model.working,
                        role = Role.Switch,
                        onValueChange = {
                            requireBiometric = it
                            model.dismissCreationError()
                        },
                    ),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(biometricLabel, style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(R.string.biometrics_explanation), style = MaterialTheme.typography.bodyMedium)
                    }
                    Switch(
                        checked = requireBiometric,
                        enabled = !model.working,
                        onCheckedChange = null,
                    )
                }
                model.creationError?.let {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error)
                }
                if (model.working) Loading(R.string.key_generating)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !model.working && !model.loading && name.isNotBlank() && nameError == null,
                onClick = { model.generate(name, requireBiometric) },
            ) { Text(stringResource(R.string.create)) }
        },
        dismissButton = {
            TextButton(enabled = !model.working, onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
        properties = DialogProperties(dismissOnBackPress = !model.working, dismissOnClickOutside = !model.working),
    )
}

@Composable
private fun ImportKeyDialog(model: KeysViewModel, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var nameEdited by remember { mutableStateOf(false) }
    // Private text must never be written to the saved-state Bundle.
    var text by remember { mutableStateOf("") }
    var requireBiometric by remember { mutableStateOf(false) }
    val nameError = when {
        nameEdited && name.isBlank() -> R.string.key_name_required
        model.keys.any { it.name.equals(name.trim(), ignoreCase = true) } -> R.string.key_name_duplicate
        else -> null
    }
    val dismiss = {
        text = ""
        onDismiss()
    }
    DisposableEffect(Unit) {
        // Includes success, navigation and Activity recreation; text is intentionally not restored.
        onDispose { text = "" }
    }
    AlertDialog(
        onDismissRequest = { if (!model.working) dismiss() },
        title = { Text(stringResource(R.string.import_key)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        nameEdited = true
                        model.dismissImportError()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !model.working,
                    label = { Text(stringResource(R.string.key_name)) },
                    singleLine = true,
                    isError = nameError != null,
                    supportingText = { Text(stringResource(nameError ?: R.string.key_import_name_hint)) },
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        model.dismissImportError()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !model.working,
                    label = { Text(stringResource(R.string.private_key_text)) },
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
                    minLines = 4,
                    maxLines = 8,
                    isError = model.importError != null,
                    supportingText = {
                        Text(stringResource(model.importError ?: R.string.key_import_text_hint))
                    },
                )
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                        value = requireBiometric,
                        enabled = !model.working,
                        role = Role.Switch,
                        onValueChange = {
                            requireBiometric = it
                            model.dismissImportError()
                        },
                    ),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.require_biometrics), style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(R.string.biometrics_explanation), style = MaterialTheme.typography.bodyMedium)
                    }
                    Switch(checked = requireBiometric, enabled = !model.working, onCheckedChange = null)
                }
                Text(stringResource(R.string.key_import_storage), style = MaterialTheme.typography.bodyMedium)
                if (model.working) Loading(R.string.key_importing)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !model.working && !model.loading && name.isNotBlank() && nameError == null && text.isNotBlank(),
                onClick = { model.`import`(name, text, requireBiometric) },
            ) { Text(stringResource(R.string.import_action)) }
        },
        dismissButton = {
            TextButton(enabled = !model.working, onClick = dismiss) { Text(stringResource(R.string.cancel)) }
        },
        properties = DialogProperties(dismissOnBackPress = !model.working, dismissOnClickOutside = !model.working),
    )
}

@Composable
private fun Loading(label: Int) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CircularProgressIndicator()
        Text(stringResource(label), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun createdDate(key: SshKey): String = stringResource(
    R.string.key_created,
    DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(key.createdAtMillis)),
)
