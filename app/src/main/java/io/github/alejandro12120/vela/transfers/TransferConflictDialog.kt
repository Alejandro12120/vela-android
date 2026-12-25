package io.github.alejandro12120.vela.transfers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.ConflictChoice
import io.github.alejandro12120.vela.core.ConflictItemKind
import io.github.alejandro12120.vela.core.TransferEvent
import java.text.DateFormat
import java.util.Date

/** State belongs to the process queue; outside/back never invent a conflict answer. */
@Composable
fun TransferConflictDialog(
    event: TransferEvent.Conflict,
    applyToAll: Boolean,
    onApplyToAll: (Boolean) -> Unit,
    onAnswer: (ConflictChoice, Boolean) -> Unit,
) {
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.upload_conflict_title, event.name)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (event.incomplete) {
                    Text(
                        stringResource(R.string.upload_conflict_incomplete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                ConflictMetadata(R.string.upload_existing, event.existingKind, event.existingSize, event.existingMtime)
                ConflictMetadata(R.string.upload_source, event.sourceKind, event.sourceSize, event.sourceMtime)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(value = applyToAll, role = Role.Checkbox, onValueChange = onApplyToAll)
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = applyToAll, onCheckedChange = null)
                    Text(stringResource(R.string.upload_apply_all), Modifier.weight(1f))
                }
                TextButton(
                    onClick = { onAnswer(ConflictChoice.SKIP, applyToAll) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.upload_skip))
                }
                if (event.canOverwrite) {
                    TextButton(
                        onClick = { onAnswer(ConflictChoice.OVERWRITE, applyToAll) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.upload_replace), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onAnswer(ConflictChoice.RENAME, applyToAll) }) {
                Text(stringResource(R.string.upload_keep_both))
            }
        },
        dismissButton = {
            TextButton(onClick = { onAnswer(ConflictChoice.CANCEL, applyToAll) }) {
                Text(stringResource(R.string.upload_cancel))
            }
        },
    )
}

@Composable
private fun ConflictMetadata(label: Int, kind: ConflictItemKind, size: ULong?, modified: Long?) {
    val kindLabel = when (kind) {
        ConflictItemKind.FILE -> R.string.upload_kind_file
        ConflictItemKind.DIRECTORY -> R.string.upload_kind_folder
        ConflictItemKind.SYMLINK -> R.string.upload_kind_link
        ConflictItemKind.OTHER -> R.string.upload_kind_other
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(label), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(kindLabel))
        val bytes = size?.let { formatBytes(it.coerceAtMost(Long.MAX_VALUE.toULong()).toLong()) }
            ?: stringResource(R.string.upload_modified_unknown)
        Text(stringResource(R.string.upload_size, bytes))
        val date = modified?.takeIf { it in 0..Long.MAX_VALUE / 1000 }?.let {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it * 1000))
        } ?: stringResource(R.string.upload_modified_unknown)
        Text(stringResource(R.string.upload_modified, date))
    }
}
