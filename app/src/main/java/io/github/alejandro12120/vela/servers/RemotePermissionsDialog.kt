package io.github.alejandro12120.vela.servers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.ChmodScope

private val ROLES = listOf(R.string.permission_owner, R.string.permission_group, R.string.permission_others)
private val ACCESS = listOf(R.string.permission_read, R.string.permission_write, R.string.permission_execute)
private val SPECIAL_COPY = listOf(
    R.string.permission_setuid to R.string.permission_setuid_help,
    R.string.permission_setgid to R.string.permission_setgid_help,
    R.string.permission_sticky to R.string.permission_sticky_help,
)
private val SCOPES = listOf(
    ChmodScope.SELECTED to R.string.permissions_scope_selected,
    ChmodScope.EVERYTHING to R.string.permissions_scope_everything,
    ChmodScope.FILES_INSIDE to R.string.permissions_scope_files,
    ChmodScope.FOLDERS_INSIDE to R.string.permissions_scope_folders,
)

private val DraftSaver: Saver<PermissionsDraft, Any> = listSaver(
    save = { listOf(it.initialMode, it.change.mask, it.change.bits, it.typed, it.octal, it.octalInvalid) },
    restore = {
        PermissionsDraft(
            initialMode = it[0] as Int?,
            change = ModeChange(it[1] as Int, it[2] as Int),
            typed = it[3] as Boolean,
            octal = it[4] as String,
            octalInvalid = it[5] as Boolean,
        )
    },
)

/** While [working], editing is disabled and Cancel calls [onStop] instead of closing the dialog. */
@Composable
internal fun RemotePermissionsDialog(
    action: RemoteAction.Permissions,
    working: Boolean,
    stopping: Boolean,
    processed: ULong,
    error: Int?,
    onApply: (ModeChange, ChmodScope) -> Unit,
    onStop: () -> Unit,
    onDismiss: () -> Unit,
    errorDetail: String? = null,
) {
    var draft by rememberSaveable(stateSaver = DraftSaver) {
        mutableStateOf(PermissionsDraft(action.mode?.let { it and ALL_MODE_BITS }))
    }
    var scope by rememberSaveable { mutableStateOf(ChmodScope.SELECTED) }
    val scroll = rememberScrollState()
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text(stringResource(R.string.permissions_title, action.displayName)) },
        text = {
            // Progress and errors are at the top, which may be scrolled away when Apply is pressed.
            LaunchedEffect(working, error) { if (working || error != null) scroll.animateScrollTo(0) }
            Column(
                Modifier.fillMaxWidth().verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PermissionsStatus(working, stopping, processed, error, errorDetail)
                PermissionsFields(
                    action = action,
                    draft = draft,
                    onDraft = { draft = it },
                    scope = scope,
                    onScope = { scope = it },
                    enabled = !working,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(draft.change, scope) }, enabled = !working && draft.canApply) {
                Text(stringResource(R.string.apply))
            }
        },
        dismissButton = {
            TextButton(onClick = { if (working) onStop() else onDismiss() }, enabled = !(working && stopping)) {
                Text(stringResource(R.string.cancel))
            }
        },
        properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = !working),
    )
}

/** Everything the user edits, in order. The caller scrolls and spaces it. */
@Composable
internal fun PermissionsFields(
    action: RemoteAction.Permissions,
    draft: PermissionsDraft,
    onDraft: (PermissionsDraft) -> Unit,
    scope: ChmodScope,
    onScope: (ChmodScope) -> Unit,
    enabled: Boolean,
) {
    var showSpecial by rememberSaveable {
        mutableStateOf(SPECIAL_BITS.any { draft.state(it) == true })
    }
    Ownership(action.owner, action.group)
    if (action.mode == null) Text(stringResource(R.string.permissions_unknown))
    ROLES.zip(PERMISSION_GRID).forEach { (role, bits) ->
        val roleLabel = stringResource(role)
        Column {
            SectionTitle(roleLabel)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ACCESS.zip(bits).forEach { (access, bit) ->
                    val label = stringResource(access)
                    BitToggle(
                        label = label,
                        description = stringResource(R.string.permission_description, roleLabel, label),
                        state = draft.state(bit),
                        enabled = enabled,
                        onToggle = { onDraft(draft.toggle(bit)) },
                    )
                }
            }
        }
    }
    OutlinedTextField(
        value = draft.octal,
        onValueChange = { onDraft(draft.editOctal(it)) },
        label = { Text(stringResource(R.string.permissions_octal)) },
        supportingText = {
            Text(stringResource(
                if (draft.octalInvalid) R.string.permissions_octal_invalid else R.string.permissions_octal_hint,
            ))
        },
        isError = draft.octalInvalid,
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        modifier = Modifier.fillMaxWidth(),
    )
    Text(
        draft.symbolic,
        style = MaterialTheme.typography.bodyLarge,
        fontFamily = FontFamily.Monospace,
    )
    TextButton(onClick = { showSpecial = !showSpecial }) {
        Text(stringResource(if (showSpecial) R.string.hide_special_permissions else R.string.show_special_permissions))
    }
    if (showSpecial) {
        SPECIAL_COPY.zip(SPECIAL_BITS).forEach { (copy, bit) ->
            val (label, help) = copy
            Column {
                BitToggle(
                    label = stringResource(label),
                    state = draft.state(bit),
                    enabled = enabled,
                    onToggle = { onDraft(draft.toggle(bit)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(stringResource(help), style = MaterialTheme.typography.bodySmall)
            }
        }
        Text(stringResource(R.string.permissions_special_warning), style = MaterialTheme.typography.bodySmall)
    }
    if (action.isDirectory) {
        Column {
            SectionTitle(stringResource(R.string.permissions_scope))
            Text(stringResource(R.string.permissions_scope_links), style = MaterialTheme.typography.bodySmall)
            Column(Modifier.selectableGroup()) {
                SCOPES.forEach { (value, label) ->
                    ListItem(
                        selected = scope == value,
                        onClick = { onScope(value) },
                        enabled = enabled,
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        leadingContent = {
                            RadioButton(selected = scope == value, onClick = null, enabled = enabled)
                        },
                    ) { Text(stringResource(label)) }
                }
            }
        }
    }
}

@Composable
private fun PermissionsStatus(working: Boolean, stopping: Boolean, processed: ULong, error: Int?, errorDetail: String?) {
    if (!working) {
        RemoteOperationStatus(working = false, error, errorDetail)
        return
    }
    CircularProgressIndicator()
    Text(
        stringResource(if (stopping) R.string.permissions_stopping else R.string.remote_working),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    // Not a live region: announcing every count would drown out everything else.
    if (processed > 0uL) {
        val count = processed.toQuantity()
        Text(pluralStringResource(R.plurals.permissions_processed, count, count))
    }
}

@Composable
private fun Ownership(owner: String?, group: String?) {
    val text = listOfNotNull(
        owner?.let { stringResource(R.string.permissions_owner_name, it) },
        group?.let { stringResource(R.string.permissions_group_name, it) },
    )
    if (text.isNotEmpty()) Text(text.joinToString(" · "))
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
}

/** The whole row is the control. A null [state] is a bit the server did not report. */
@Composable
private fun BitToggle(
    label: String,
    state: Boolean?,
    enabled: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    description: String = label,
) {
    val toggleable = when (state) {
        true -> ToggleableState.On
        false -> ToggleableState.Off
        null -> ToggleableState.Indeterminate
    }
    Row(
        modifier.heightIn(min = 48.dp)
            .triStateToggleable(toggleable, enabled = enabled, role = Role.Checkbox, onClick = onToggle)
            .semantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TriStateCheckbox(state = toggleable, onClick = null, enabled = enabled)
        Text(label)
    }
}
