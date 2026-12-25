package io.github.alejandro12120.vela.terminal

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.alejandro12120.vela.R

private val BarHeight = 48.dp

/** Tabs scroll; New terminal and Paste stay reachable at the end. */
@Composable
internal fun TerminalTabStrip(
    tabs: List<TerminalTab>,
    activeTabId: String?,
    canAdd: Boolean,
    canPaste: Boolean,
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit,
    onAdd: () -> Unit,
    onPaste: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().height(BarHeight), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()).selectableGroup().padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            tabs.forEach { tab ->
                key(tab.id) { TabChip(tab, tab.id == activeTabId, { onSelect(tab.id) }, { onClose(tab.id) }) }
            }
        }
        IconButton(onClick = onAdd, enabled = canAdd) {
            Icon(painterResource(R.drawable.ic_add), stringResource(R.string.new_terminal))
        }
        PasteButton(canPaste, onPaste)
    }
}

@Composable
private fun TabChip(tab: TerminalTab, selected: Boolean, onSelect: () -> Unit, onClose: () -> Unit) {
    val title = tab.title.ifEmpty { stringResource(R.string.terminal_tab_title, tab.number) }
    val visibility = remember { BringIntoViewRequester() }
    LaunchedEffect(selected) { if (selected) visibility.bringIntoView() }
    InputChip(
        selected = selected,
        onClick = onSelect,
        label = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        modifier = Modifier.widthIn(max = 200.dp).bringIntoViewRequester(visibility).semantics { role = Role.Tab },
        trailingIcon = {
            IconButton(onClick = onClose) {
                Icon(painterResource(R.drawable.ic_close), stringResource(R.string.close_terminal, title), Modifier.size(18.dp))
            }
        },
    )
}

/** Replaces the tab strip while text is selected, so it never covers the text. */
@Composable
internal fun TerminalSelectionBar(
    lines: Boolean,
    canPaste: Boolean,
    onLines: (Boolean) -> Unit,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
    onClear: () -> Unit,
) {
    val pane = stringResource(R.string.text_selection)
    Row(Modifier.fillMaxWidth().height(BarHeight).semantics { paneTitle = pane }, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClear) {
            Icon(painterResource(R.drawable.ic_close), stringResource(R.string.clear_selection))
        }
        Row(Modifier.weight(1f).padding(horizontal = 4.dp)) {
            FilterChip(selected = lines, onClick = { onLines(!lines) },
                label = { Text(stringResource(R.string.select_lines), maxLines = 1, overflow = TextOverflow.Ellipsis) })
        }
        IconButton(onClick = onCopy) {
            Icon(painterResource(R.drawable.ic_content_copy), stringResource(R.string.copy))
        }
        if (canPaste) PasteButton(true, onPaste)
    }
}

@Composable
private fun PasteButton(enabled: Boolean, onPaste: () -> Unit) {
    IconButton(onClick = onPaste, enabled = enabled) {
        Icon(painterResource(R.drawable.ic_content_paste), stringResource(R.string.paste))
    }
}
