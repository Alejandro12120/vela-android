package io.github.alejandro12120.vela.terminal

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.alejandro12120.vela.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect

@Composable
internal fun ExtraKeysBar(modifiers: StickyModifiers, keyboardVisible: Boolean, onKey: (ExtraKey) -> Unit, onKeyboard: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        BoxWithConstraints(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
            // Preserve all labels at large accessibility font sizes; both rows scroll together.
            val scale = LocalDensity.current.fontScale
            val rowWidth = if (scale > 1.3f) maxWidth.coerceAtLeast((9 * 40 * scale).dp) else maxWidth
            val scroll = rememberScrollState()
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                Column(Modifier.horizontalScroll(scroll)) {
                    extraRows(modifiers.functions).forEach { row ->
                        Row(Modifier.width(rowWidth)) {
                            row.forEach { key ->
                                val modifier = Modifier.weight(1f).height(48.dp)
                                when (key) {
                                    ExtraKey.BLANK -> Spacer(modifier)
                                    ExtraKey.CTRL, ExtraKey.ALT, ExtraKey.FN -> {
                                        val checked = when (key) {
                                            ExtraKey.CTRL -> modifiers.control
                                            ExtraKey.ALT -> modifiers.alt
                                            else -> modifiers.functions
                                        }
                                        val state = stringResource(if (checked) R.string.terminal_key_on else R.string.terminal_key_off)
                                        FilledTonalIconToggleButton(
                                            checked, { onKey(key) },
                                            modifier.semantics { contentDescription = key.spoken; stateDescription = state },
                                            // A transparent container has no matching content color, so name every pair.
                                            colors = IconButtonDefaults.filledTonalIconToggleButtonColors(
                                                containerColor = Color.Transparent,
                                                contentColor = MaterialTheme.colorScheme.onSurface,
                                                checkedContainerColor = MaterialTheme.colorScheme.secondary,
                                                checkedContentColor = MaterialTheme.colorScheme.onSecondary,
                                            ),
                                        ) { Text(key.label, fontSize = 11.sp, maxLines = 1, style = MaterialTheme.typography.labelLarge) }
                                    }
                                    ExtraKey.KEYBOARD -> {
                                        TextButton(onClick = onKeyboard, modifier = modifier, contentPadding = PaddingValues(0.dp)) {
                                            Icon(painterResource(if (keyboardVisible) R.drawable.ic_keyboard_hide else R.drawable.ic_keyboard),
                                                stringResource(if (keyboardVisible) R.string.hide_keyboard else R.string.show_keyboard))
                                        }
                                    }
                                    else -> RepeatKey(key, modifier) { onKey(key) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RepeatKey(key: ExtraKey, modifier: Modifier, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val callback by rememberUpdatedState(onClick)
    var repeated by remember { mutableStateOf(false) }
    LaunchedEffect(key, source) {
        var repeatJob: Job? = null
        try {
            source.interactions.collect { interaction ->
                when (interaction) {
                    // A tap sends once from onClick; Press may be collected before or after it.
                    // Holding starts repeating after 400 ms, and that press's onClick is skipped.
                    is PressInteraction.Press -> if (key.repeats) {
                        repeatJob?.cancel()
                        repeatJob = launch {
                            delay(400)
                            repeated = true
                            while (true) { callback(); delay(65) }
                        }
                    }
                    is PressInteraction.Release -> { repeatJob?.cancel(); repeatJob = null }
                    is PressInteraction.Cancel -> { repeatJob?.cancel(); repeatJob = null; repeated = false }
                }
            }
        } finally { repeatJob?.cancel() }
    }
    TextButton(onClick = { val send = !repeated; repeated = false; if (send) callback() }, modifier = modifier.semantics { contentDescription = key.spoken },
        contentPadding = PaddingValues(0.dp), interactionSource = source) {
        val icon = when (key) {
            ExtraKey.UP -> R.drawable.ic_arrow_upward
            ExtraKey.DOWN -> R.drawable.ic_terminal_arrow_downward
            ExtraKey.LEFT -> R.drawable.ic_terminal_arrow_back
            ExtraKey.RIGHT -> R.drawable.ic_terminal_arrow_forward
            else -> null
        }
        if (icon != null) Icon(painterResource(icon), null, Modifier.size(24.dp))
        else Text(key.label, fontSize = 11.sp, maxLines = 1)
    }
}
