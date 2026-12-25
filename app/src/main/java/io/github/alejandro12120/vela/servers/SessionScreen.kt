package io.github.alejandro12120.vela.servers

import android.Manifest
import android.content.pm.PackageManager
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.KexSecurity
import io.github.alejandro12120.vela.core.RemoteEntry
import io.github.alejandro12120.vela.core.SecurityLevel
import io.github.alejandro12120.vela.terminal.TerminalScreen
import io.github.alejandro12120.vela.transfers.DownloadRequest
import io.github.alejandro12120.vela.transfers.FailedTransferRow
import io.github.alejandro12120.vela.transfers.LeaveTransfersDialog
import io.github.alejandro12120.vela.transfers.TransferRow
import java.text.DateFormat
import java.util.Date

@Composable
fun SessionScreen(
    model: ServersViewModel,
    server: Server,
    onDownload: (RemoteEntry) -> Unit,
    onRetryDownload: (String, DownloadRequest) -> Unit,
    onUpload: (Boolean) -> Unit,
    snackbarHost: @Composable () -> Unit,
) {
    val terminal = model.session.terminal
    val context = LocalContext.current
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    var confirmLeave by rememberSaveable { mutableStateOf(false) }
    var pendingTerminalDir by rememberSaveable { mutableStateOf<String?>(null) }
    val terminalPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Notification visibility never gates the terminal after the permission answer.
        val directory = pendingTerminalDir
        pendingTerminalDir = null
        if (directory != null) model.openTerminalIn(directory)
    }
    val openTerminalHere: (String) -> Unit = { directory ->
        if (!terminal.canAddTab) {
            model.openTerminalIn(directory)
        } else if (!terminal.notificationRequested &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            terminal.notificationRequested = true
            pendingTerminalDir = directory
            terminalPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            model.openTerminalIn(directory)
        }
    }
    val leave: () -> Unit = {
        if (model.transfers.active || terminal.active) confirmLeave = true else model.leaveSession()
    }
    val retryTransfer: (String) -> Unit = { id ->
        if (!model.connecting && !model.disconnected) {
            model.transfers.retry(id)?.let { request ->
                onRetryDownload(id, request)
            }
        }
    }
    BackHandler(enabled = terminal.selected && !keyboardVisible) { terminal.selected = false }
    Column(Modifier.fillMaxSize().imePadding()) {
        Box(Modifier.weight(1f).consumeWindowInsets(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))) {
            if (terminal.selected) TerminalScreen(model.session, keyboardVisible, snackbarHost)
            else FilesScreen(model, server, onDownload, onUpload, retryTransfer, openTerminalHere, snackbarHost, leave)
        }
        if (!terminal.selected || !keyboardVisible) {
            SessionNavigation(terminal.selected) { terminal.selected = it }
        }
    }
    if (confirmLeave) {
        if (model.transfers.active) {
            LeaveTransfersDialog(
                onCancelTransfers = { confirmLeave = false; model.leaveSession() },
                onKeepTransferring = { confirmLeave = false; model.keepTransferring() },
                onDismiss = { confirmLeave = false },
                terminalOpen = terminal.active,
            )
        } else {
            AlertDialog(
                onDismissRequest = { confirmLeave = false },
                title = { Text(stringResource(R.string.leave_terminal_title)) },
                text = { Text(stringResource(R.string.leave_terminal_body)) },
                confirmButton = { TextButton(onClick = { confirmLeave = false; model.leaveSession() }) { Text(stringResource(R.string.disconnect)) } },
                dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text(stringResource(R.string.cancel)) } },
            )
        }
    }
}

@Composable
internal fun SessionNavigation(terminalSelected: Boolean, onSelect: (Boolean) -> Unit) {
    NavigationBar {
        NavigationBarItem(selected = !terminalSelected, onClick = { onSelect(false) },
            icon = { Icon(painterResource(R.drawable.ic_folder), null) }, label = { Text(stringResource(R.string.files_title)) })
        NavigationBarItem(selected = terminalSelected, onClick = { onSelect(true) },
            icon = { Icon(painterResource(R.drawable.ic_terminal), null) }, label = { Text(stringResource(R.string.terminal_title)) })
    }
}

@Composable
private fun FilesScreen(
    model: ServersViewModel,
    server: Server,
    onDownload: (RemoteEntry) -> Unit,
    onUpload: (Boolean) -> Unit,
    onRetryTransfer: (String) -> Unit,
    onOpenTerminalHere: (String) -> Unit,
    snackbarHost: @Composable () -> Unit,
    leave: () -> Unit,
) {
    var menuExpanded by rememberSaveable { mutableStateOf(false) }
    BackHandler { if (menuExpanded) menuExpanded = false else leave() }
    val listState = rememberLazyListState()
    // The banner is at the top, which is out of view when Move is chosen further down.
    LaunchedEffect(model.pendingMove) { if (model.pendingMove != null) listState.animateScrollToItem(0) }
    val actionsEnabled = !model.connecting && !model.disconnected && !model.listing && !model.remoteWorking
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(server.displayName) },
                navigationIcon = {
                    IconButton(onClick = { menuExpanded = false; leave() }, enabled = !model.remoteWorking) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back_to_servers))
                    }
                },
                actions = {
                    IconButton(
                        onClick = { menuExpanded = false; onOpenTerminalHere(model.path) },
                        enabled = actionsEnabled,
                    ) {
                        Icon(painterResource(R.drawable.ic_terminal), stringResource(R.string.open_terminal_here))
                    }
                },
            )
        },
        snackbarHost = snackbarHost,
        floatingActionButton = {
            if (actionsEnabled && model.remoteAction == null && model.sessionError == null) {
                SessionFab(
                    expanded = menuExpanded,
                    onExpandedChange = { menuExpanded = it },
                    onUploadFiles = { onUpload(false) },
                    onUploadFolder = { onUpload(true) },
                    onNewFolder = model::newFolder,
                )
            }
        },
    ) { padding ->
        LazyColumn(Modifier.padding(padding), listState, contentPadding = PaddingValues(bottom = 104.dp)) {
            if (model.security != null && !model.disconnected) {
                item { SecurityIndicator(model.security) }
            }
            itemsIndexed(model.transfers.items, key = { _, state -> state.id }) { _, state ->
                TransferRow(state) { model.transfers.cancel(state.id) }
            }
            items(model.transfers.retryableFor(server.id), key = { "retry:${it.id}" }) { state ->
                FailedTransferRow(
                    state = state,
                    retryEnabled = !model.connecting && !model.disconnected,
                    onRetry = { onRetryTransfer(state.id) },
                    onDismiss = { model.transfers.dismissRetry(state.id) },
                )
            }
            when {
                model.connecting -> item {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator()
                        Text(if (model.reconnecting) stringResource(R.string.reconnecting)
                            else stringResource(R.string.connecting_to, server.displayName))
                        TextButton(onClick = leave) { Text(stringResource(R.string.cancel)) }
                    }
                }
                model.disconnected -> item {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(model.sessionError ?: R.string.session_disconnected), color = MaterialTheme.colorScheme.error)
                        Button(onClick = model::reconnect, enabled = !model.transfers.active) { Text(stringResource(R.string.reconnect)) }
                        TextButton(onClick = leave) { Text(stringResource(R.string.back_to_servers)) }
                    }
                }
                else -> {
                    item {
                        PathBreadcrumbs(model.path, enabled = actionsEnabled, onNavigate = model::loadDirectory)
                    }
                    model.pendingMove?.let { move ->
                        item {
                            MoveBanner(
                                move = move,
                                currentPath = model.path,
                                actionsEnabled = actionsEnabled,
                                working = model.remoteWorking,
                                error = model.moveError,
                                errorDetail = model.moveErrorDetail,
                                onMoveHere = model::commitMoveHere,
                                onCancel = model::cancelMove,
                            )
                        }
                    }
                    when {
                        model.listing -> item {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                CircularProgressIndicator()
                                Text(stringResource(R.string.folder_loading))
                            }
                        }
                        model.sessionError != null -> item {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                val base = stringResource(model.sessionError ?: R.string.folder_load_failed)
                                val message = model.sessionErrorDetail?.let { detail ->
                                    stringResource(R.string.error_with_detail, base, detail)
                                } ?: base
                                Text(message, color = MaterialTheme.colorScheme.error)
                                Button(onClick = { model.loadDirectory(model.path) }) { Text(stringResource(R.string.try_again)) }
                            }
                        }
                        model.entries.isEmpty() -> item {
                            Text(stringResource(R.string.folder_empty), Modifier.padding(16.dp))
                        }
                        else -> itemsIndexed(model.entries) { _, entry ->
                            key(model.path, entry.name) {
                                RemoteEntryRow(
                                    entry,
                                    enabled = actionsEnabled,
                                    onOpenFolder = { model.loadDirectory(childPath(model.path, entry.name)) },
                                    onOpenTerminalHere = { onOpenTerminalHere(childPath(model.path, entry.name)) },
                                    onDownload = { onDownload(entry) },
                                    onMove = { model.startMove(entry) },
                                    onRename = { model.renameEntry(entry) },
                                    onPermissions = { model.editPermissions(entry) },
                                    onDelete = { model.deleteEntry(entry) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    model.remoteAction?.let { action ->
        key(action) {
            when (action) {
                is RemoteAction.NewFolder, is RemoteAction.Rename -> RemoteNameDialog(
                    initialName = (action as? RemoteAction.Rename)?.name,
                    working = model.remoteWorking,
                    error = model.remoteError,
                    onSubmit = model::submitRemoteAction,
                    onDismiss = model::dismissRemoteAction,
                    errorDetail = model.remoteErrorDetail,
                )
                is RemoteAction.Delete -> RemoteDeleteDialog(
                    name = action.displayName,
                    isDirectory = action.isDirectory,
                    working = model.remoteWorking,
                    error = model.remoteError,
                    onConfirm = { model.submitRemoteAction() },
                    onDismiss = model::dismissRemoteAction,
                    errorDetail = model.remoteErrorDetail,
                )
                is RemoteAction.Permissions -> RemotePermissionsDialog(
                    action = action,
                    working = model.remoteWorking,
                    stopping = model.permissionsStopping,
                    processed = model.permissionsProcessed,
                    error = model.remoteError,
                    onApply = model::submitPermissions,
                    onStop = model::stopPermissions,
                    onDismiss = model::dismissRemoteAction,
                    errorDetail = model.remoteErrorDetail,
                )
            }
        }
    }
}

@Composable
private fun PathBreadcrumbs(path: String, enabled: Boolean, onNavigate: (String) -> Unit) {
    val segments = breadcrumbs(path)
    val currentLabel = stringResource(R.string.current_folder)
    val rootLabel = stringResource(R.string.root_folder)
    val scroll = rememberScrollState()
    // Keep the current folder, the last segment, in view on deep paths.
    LaunchedEffect(path, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(Modifier.horizontalScroll(scroll).padding(horizontal = 8.dp)) {
        IconButton(onClick = { onNavigate(parentPath(path)) }, enabled = enabled && path != "/") {
            Icon(painterResource(R.drawable.ic_arrow_upward), stringResource(R.string.up_folder))
        }
        segments.forEachIndexed { index, segment ->
            val current = index == segments.lastIndex
            TextButton(
                enabled = enabled && !current,
                // The current folder is not a link, but it must stay readable.
                colors = if (current) {
                    ButtonDefaults.textButtonColors(disabledContentColor = MaterialTheme.colorScheme.onSurface)
                } else ButtonDefaults.textButtonColors(),
                onClick = { onNavigate(segment.path) },
                modifier = Modifier.semantics {
                    if (index == 0) contentDescription = rootLabel
                    if (current) stateDescription = currentLabel
                },
            ) { Text(segment.label) }
        }
    }
}

@Composable
internal fun MoveBanner(
    move: PendingMove,
    currentPath: String,
    actionsEnabled: Boolean,
    working: Boolean,
    error: Int?,
    errorDetail: String?,
    onMoveHere: () -> Unit,
    onCancel: () -> Unit,
) {
    val targetState = moveTargetState(move, currentPath)
    val canMove = actionsEnabled && targetState == MoveTargetState.READY
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.moving_item, move.displayName),
                style = MaterialTheme.typography.titleSmall,
            )
            val hint = when (targetState) {
                MoveTargetState.SAME_FOLDER -> R.string.move_hint_same_folder
                MoveTargetState.INSIDE_SOURCE -> R.string.move_hint_inside_source
                MoveTargetState.READY -> null
            }
            if (hint != null) {
                Text(stringResource(hint), style = MaterialTheme.typography.bodyMedium)
            }
            if (working) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            error?.let {
                val base = stringResource(it)
                val message = errorDetail?.let { detail ->
                    stringResource(R.string.error_with_detail, base, detail)
                } ?: base
                Text(
                    message,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = onMoveHere, enabled = canMove) {
                    Text(stringResource(R.string.move_here))
                }
                TextButton(
                    onClick = onCancel,
                    enabled = !working,
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                ) {
                    Text(stringResource(R.string.cancel))
                }
            }
        }
    }
}

@Composable
internal fun RemoteEntryRow(
    entry: RemoteEntry,
    enabled: Boolean,
    onOpenFolder: () -> Unit,
    onOpenTerminalHere: () -> Unit,
    onDownload: () -> Unit,
    onMove: () -> Unit,
    onRename: () -> Unit,
    onPermissions: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val leading: @Composable () -> Unit = {
        Icon(painterResource(if (entry.isDir) R.drawable.ic_folder else R.drawable.ic_draft), null)
    }
    val supporting: @Composable () -> Unit = {
        Column {
            val size = if (entry.isDir) null else entry.size?.let {
                Formatter.formatShortFileSize(context, it.coerceAtMost(Long.MAX_VALUE.toULong()).toLong())
            } ?: stringResource(R.string.size_not_reported)
            val details = listOfNotNull(size, entryMetadata(entry))
            if (details.isNotEmpty()) Text(details.joinToString(" · "))
            val modified = entry.modifiedEpochSecs?.takeIf { it in 0..Long.MAX_VALUE / 1_000 }?.let {
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it * 1_000))
            }
            Text(if (modified == null) stringResource(R.string.date_not_reported) else stringResource(R.string.modified_date, modified))
        }
    }
    val trailing: @Composable () -> Unit = {
        var expanded by remember { mutableStateOf(false) }
        Box {
            IconButton(onClick = { expanded = true }, enabled = enabled) {
                Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.remote_options, entry.displayName))
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                if (entry.isDir) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.open_terminal_here)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_terminal), null) },
                        enabled = enabled,
                        onClick = { expanded = false; onOpenTerminalHere() },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.download)) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_download), null) },
                    enabled = enabled,
                    onClick = { expanded = false; onDownload() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.move_item)) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_drive_file_move), null) },
                    enabled = enabled,
                    onClick = { expanded = false; onMove() },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.rename_item)) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_edit), null) },
                    enabled = enabled,
                    onClick = { expanded = false; onRename() },
                )
                // Changing a link would change its target instead.
                if (!entry.isSymlink) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.permissions)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_shield), null) },
                        enabled = enabled,
                        onClick = { expanded = false; onPermissions() },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.delete)) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_delete), null) },
                    enabled = enabled,
                    onClick = { expanded = false; onDelete() },
                )
            }
        }
    }
    if (entry.isDir) {
        ListItem(
            onClick = onOpenFolder,
            enabled = enabled,
            leadingContent = leading,
            supportingContent = supporting,
            trailingContent = trailing,
        ) { Text(entry.displayName) }
    } else {
        ListItem(
            enabled = enabled,
            leadingContent = leading,
            supportingContent = supporting,
            trailingContent = trailing,
        ) { Text(entry.displayName) }
    }
}

@Composable
private fun SecurityIndicator(security: KexSecurity?) {
    var showInfo by rememberSaveable { mutableStateOf(false) }
    val level = security?.level ?: SecurityLevel.UNKNOWN
    val label = when (level) {
        SecurityLevel.POST_QUANTUM -> R.string.security_post_quantum
        SecurityLevel.CLASSICAL -> R.string.security_classical
        SecurityLevel.UNKNOWN -> R.string.security_unknown
    }
    val explanation = when (level) {
        SecurityLevel.POST_QUANTUM -> R.string.security_post_quantum_body
        SecurityLevel.CLASSICAL -> R.string.security_classical_body
        SecurityLevel.UNKNOWN -> R.string.security_unknown_body
    }
    val spokenLabel = stringResource(R.string.key_exchange_level, stringResource(label))
    AssistChip(
        onClick = { showInfo = true },
        label = { Text(stringResource(label)) },
        leadingIcon = { Icon(painterResource(R.drawable.ic_shield), null) },
        modifier = Modifier.padding(horizontal = 16.dp).semantics { contentDescription = spokenLabel },
    )
    if (showInfo) {
        AlertDialog(
            onDismissRequest = { showInfo = false },
            title = { Text(stringResource(label)) },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(stringResource(R.string.negotiated_algorithm, security?.algorithm ?: stringResource(R.string.not_reported)))
                    Text(stringResource(explanation))
                }
            },
            confirmButton = {
                TextButton(onClick = { showInfo = false }) { Text(stringResource(R.string.close)) }
            },
        )
    }
}
