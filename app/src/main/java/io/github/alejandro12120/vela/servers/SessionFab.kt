package io.github.alejandro12120.vela.servers

import androidx.compose.foundation.layout.offset
import androidx.compose.material3.FloatingActionButtonMenu
import androidx.compose.material3.FloatingActionButtonMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleFloatingActionButton
import androidx.compose.material3.ToggleFloatingActionButtonDefaults.animateIcon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.unit.dp
import io.github.alejandro12120.vela.R

@Composable
internal fun SessionFab(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onUploadFiles: () -> Unit,
    onUploadFolder: () -> Unit,
    onNewFolder: () -> Unit,
) {
    val menuLabel = stringResource(R.string.session_actions)
    val menuState = stringResource(if (expanded) R.string.session_menu_expanded else R.string.session_menu_collapsed)
    FloatingActionButtonMenu(
        expanded = expanded,
        // The menu already has a 16dp margin, and Scaffold adds its own.
        modifier = Modifier.offset(x = 16.dp, y = 16.dp),
        button = {
            ToggleFloatingActionButton(
                checked = expanded,
                onCheckedChange = onExpandedChange,
                modifier = Modifier.semantics {
                    contentDescription = menuLabel
                    stateDescription = menuState
                    role = Role.Button
                    traversalIndex = -1f
                },
            ) {
                Icon(
                    painterResource(if (checkedProgress > 0.5f) R.drawable.ic_close else R.drawable.ic_add),
                    contentDescription = null,
                    modifier = Modifier.animateIcon({ checkedProgress }),
                )
            }
        },
    ) {
        FloatingActionButtonMenuItem(
            onClick = {
                onExpandedChange(false)
                onUploadFiles()
            },
            text = { Text(stringResource(R.string.upload_files)) },
            icon = { Icon(painterResource(R.drawable.ic_upload), contentDescription = null) },
        )
        FloatingActionButtonMenuItem(
            onClick = {
                onExpandedChange(false)
                onUploadFolder()
            },
            text = { Text(stringResource(R.string.upload_folder)) },
            icon = { Icon(painterResource(R.drawable.ic_drive_folder_upload), contentDescription = null) },
        )
        FloatingActionButtonMenuItem(
            onClick = {
                onExpandedChange(false)
                onNewFolder()
            },
            text = { Text(stringResource(R.string.new_folder)) },
            icon = { Icon(painterResource(R.drawable.ic_create_new_folder), contentDescription = null) },
        )
    }
}
