package io.github.alejandro12120.vela.keys

import androidx.compose.foundation.layout.offset
import androidx.compose.material3.ExtendedFloatingActionButton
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
internal fun KeysFab(
    canImport: Boolean,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onGenerate: () -> Unit,
    onImport: () -> Unit,
) {
    if (!canImport) {
        ExtendedFloatingActionButton(
            onClick = onGenerate,
            // This overload clears the text's semantics; the icon carries the accessible label.
            icon = { Icon(painterResource(R.drawable.ic_add), stringResource(R.string.generate_key)) },
            text = { Text(stringResource(R.string.generate_key)) },
        )
        return
    }

    val menuLabel = stringResource(R.string.add_key)
    val menuState = stringResource(if (expanded) R.string.key_menu_expanded else R.string.key_menu_collapsed)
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
                onGenerate()
            },
            text = { Text(stringResource(R.string.generate_key)) },
            icon = { Icon(painterResource(R.drawable.ic_add), contentDescription = null) },
        )
        FloatingActionButtonMenuItem(
            onClick = {
                onExpandedChange(false)
                onImport()
            },
            text = { Text(stringResource(R.string.import_key)) },
            icon = { Icon(painterResource(R.drawable.ic_key), contentDescription = null) },
        )
    }
}
