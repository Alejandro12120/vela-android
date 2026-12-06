package io.github.alejandro12120.vela.servers

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.KexSecurity
import io.github.alejandro12120.vela.core.RemoteEntry
import io.github.alejandro12120.vela.core.SecurityLevel
import java.text.DateFormat
import java.util.Date

@Composable
fun SessionScreen(model: ServersViewModel, server: Server) {
    BackHandler(onBack = model::leaveSession)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(server.displayName) },
                navigationIcon = {
                    IconButton(onClick = model::leaveSession) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back_to_servers))
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (model.security != null && !model.disconnected) {
                item { SecurityIndicator(model.security) }
            }
            when {
                model.connecting -> item {
                    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator()
                        Text(stringResource(R.string.connecting_to, server.displayName))
                        TextButton(onClick = model::leaveSession) { Text(stringResource(R.string.cancel)) }
                    }
                }
                model.disconnected -> item {
                    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(model.sessionError ?: R.string.session_disconnected), color = MaterialTheme.colorScheme.error)
                        Button(onClick = model::reconnect) { Text(stringResource(R.string.reconnect)) }
                        TextButton(onClick = model::leaveSession) { Text(stringResource(R.string.back_to_servers)) }
                    }
                }
                else -> {
                    item {
                        PathBreadcrumbs(model.path, enabled = !model.listing, onNavigate = model::loadDirectory)
                    }
                    when {
                        model.listing -> item {
                            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                CircularProgressIndicator()
                                Text(stringResource(R.string.folder_loading))
                            }
                        }
                        model.sessionError != null -> item {
                            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(stringResource(model.sessionError ?: R.string.folder_load_failed), color = MaterialTheme.colorScheme.error)
                                Button(onClick = { model.loadDirectory(model.path) }) { Text(stringResource(R.string.try_again)) }
                            }
                        }
                        model.entries.isEmpty() -> item {
                            Text(stringResource(R.string.folder_empty), Modifier.padding(24.dp))
                        }
                        else -> itemsIndexed(model.entries) { _, entry ->
                            RemoteEntryRow(entry, onOpenFolder = { model.loadDirectory(childPath(model.path, entry.name)) })
                        }
                    }
                }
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
private fun RemoteEntryRow(entry: RemoteEntry, onOpenFolder: () -> Unit) {
    val context = LocalContext.current
    val leading: @Composable () -> Unit = {
        Icon(painterResource(if (entry.isDir) R.drawable.ic_folder else R.drawable.ic_draft), null)
    }
    val supporting: @Composable () -> Unit = {
        Column {
            if (!entry.isDir) {
                Text(entry.size?.let {
                    Formatter.formatShortFileSize(context, it.coerceAtMost(Long.MAX_VALUE.toULong()).toLong())
                } ?: stringResource(R.string.size_not_reported))
            }
            val modified = entry.modifiedEpochSecs?.takeIf { it in 0..Long.MAX_VALUE / 1_000 }?.let {
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it * 1_000))
            }
            Text(if (modified == null) stringResource(R.string.date_not_reported) else stringResource(R.string.modified_date, modified))
        }
    }
    if (entry.isDir) {
        ListItem(onClick = onOpenFolder, leadingContent = leading, supportingContent = supporting) { Text(entry.name) }
    } else {
        ListItem(leadingContent = leading, supportingContent = supporting) { Text(entry.name) }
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
