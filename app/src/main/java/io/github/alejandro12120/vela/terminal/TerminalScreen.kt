package io.github.alejandro12120.vela.terminal

import android.Manifest
import android.content.ClipboardManager
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.alejandro12120.vela.R
import io.github.alejandro12120.vela.core.TerminalColors
import io.github.alejandro12120.vela.servers.SessionHolder
import kotlin.math.pow

@Composable
internal fun TerminalScreen(session: SessionHolder, keyboardVisible: Boolean, snackbarHost: @Composable () -> Unit) {
    val holder = session.terminal
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Notification visibility never gates the terminal after the permission answer.
        if (holder.selected) session.openTerminal()
    }
    val scheme = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val insets = WindowInsets.safeDrawing
    val left = insets.getLeft(density, direction)
    val right = insets.getRight(density, direction)
    val view = LocalView.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    val hardware = remember(holder, holder.activeTabId) { TerminalHardwareInput(holder) }
    val canPaste = clipboardHasText() && holder.ready
    val foreground = scheme.onSurface.toArgb()
    val background = scheme.surface.toArgb()
    val cursor = scheme.primary.toArgb()
    val selectionForeground = scheme.onPrimaryContainer.toArgb()
    val selectionBackground = scheme.primaryContainer.toArgb()
    val defaultFont = remember(density) {
        val paint = Paint().apply { typeface = Typeface.MONOSPACE; textSize = with(density) { 1.sp.toPx() } }
        // Physical 411dp reference width / 88 columns, resolved through real monospace metrics.
        with(density) { 411.dp.toPx() } / (88f * paint.measureText("M"))
    }
    LaunchedEffect(defaultFont) { holder.initializeFont(defaultFont) }
    LaunchedEffect(foreground, background, cursor) {
        holder.configure(TerminalColors(rgb(foreground), rgb(background), rgb(cursor), terminalPalette(foreground, background)))
    }
    LaunchedEffect(session.connecting, session.disconnected) {
        if (!session.connecting && !session.disconnected && !holder.closed && !holder.failed) {
            if (!holder.notificationRequested && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                holder.notificationRequested = true
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else session.openTerminal()
        }
    }
    BackHandler(enabled = holder.selecting) { holder.clearSelection() }
    Column(Modifier.fillMaxSize().background(scheme.surface)) {
        Surface(color = scheme.surfaceContainer) {
            // Both bars have the same height: resizing the terminal would drop the selection.
            Box(Modifier.windowInsetsPadding(insets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
                if (holder.selecting) {
                    TerminalSelectionBar(holder.selectingLines, canPaste, holder::selectLines, holder::copySelection,
                        holder::paste, holder::clearSelection)
                } else {
                    TerminalTabStrip(holder.tabs, holder.activeTabId,
                        canAdd = holder.canAddTab && !session.connecting && !session.disconnected, canPaste = canPaste,
                        onSelect = holder::selectTab, onClose = holder::closeTab, onAdd = session::newTerminalTab,
                        onPaste = holder::paste)
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                factory = { context -> TerminalSurface(context, holder) },
                modifier = Modifier.fillMaxSize().terminalInput(holder, view).focusRequester(focus)
                    .onKeyEvent { hardware.event(it.nativeKeyEvent) }
                    // Keep the keyboard open while another tab is opening.
                    .focusable(enabled = holder.ready || holder.busy),
                update = { surface ->
                    surface.onTap = { if (holder.ready) { focus.requestFocus(); keyboard?.show() } }
                    surface.configure(holder.fontSp.takeIf { it > 0f } ?: defaultFont, foreground, background,
                        selectionForeground, selectionBackground, left, 0, right)
                },
            )
            if (holder.busy || session.connecting) {
                Column(Modifier.align(Alignment.Center).background(scheme.surfaceContainer).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator()
                    Text(stringResource(if (session.reconnecting) R.string.reconnecting else R.string.terminal_opening))
                }
            } else if (session.disconnected || holder.closed || holder.failed) {
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(scheme.surfaceContainer).windowInsetsPadding(insets.only(WindowInsetsSides.Horizontal)).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(when {
                        session.disconnected -> stringResource(session.sessionError ?: R.string.session_disconnected)
                        holder.failed -> stringResource(R.string.terminal_failed)
                        holder.exitStatus != null -> stringResource(R.string.terminal_exit_status, holder.exitStatus.toString())
                        else -> stringResource(R.string.terminal_closed)
                    })
                    Button(onClick = { if (session.disconnected) session.reconnect() else session.restartTerminal() }, enabled = !session.transfers.active || !session.disconnected) {
                        Text(stringResource(if (session.disconnected) R.string.reconnect else R.string.new_terminal))
                    }
                }
            }
            Box(Modifier.align(Alignment.BottomCenter)) { snackbarHost() }
        }
        ExtraKeysBar(holder.modifiers, keyboardVisible, holder::extra) {
            if (keyboardVisible) keyboard?.hide() else { focus.requestFocus(); keyboard?.show() }
        }
    }
}

/** Android hides the clipboard from unfocused windows, so check again whenever focus returns. */
@Composable
private fun clipboardHasText(): Boolean {
    val context = LocalContext.current
    val focused = LocalWindowInfo.current.isWindowFocused
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    var hasText by remember { mutableStateOf(false) }
    DisposableEffect(clipboard, focused) {
        val listener = ClipboardManager.OnPrimaryClipChangedListener { hasText = clipboard.hasTextClip() }
        if (focused) hasText = clipboard.hasTextClip()
        clipboard.addPrimaryClipChangedListener(listener)
        onDispose { clipboard.removePrimaryClipChangedListener(listener) }
    }
    return hasText
}

private fun rgb(color: Int) = (color and 0xffffff).toUInt()

/** Retain VGA colors that meet 4.5:1; mix only low-contrast entries toward dynamic onSurface. */
internal fun terminalPalette(foreground: Int, background: Int): List<UInt> = listOf(
    0x000000, 0x800000, 0x008000, 0x808000, 0x000080, 0x800080, 0x008080, 0xc0c0c0,
    0x808080, 0xff0000, 0x00ff00, 0xffff00, 0x0000ff, 0xff00ff, 0x00ffff, 0xffffff,
).map { original ->
    var result = original
    for (step in 0..20) {
        if (contrast(result, background) >= 4.5) break
        val amount = (step + 1).coerceAtMost(20) / 20f
        result = 0
        for (shift in listOf(16, 8, 0)) {
            val channel = (((original shr shift) and 255) * (1 - amount) + ((foreground shr shift) and 255) * amount).toInt()
            result = result or (channel shl shift)
        }
    }
    rgb(result)
}

private fun contrast(first: Int, second: Int): Double {
    fun luminance(value: Int): Double {
        fun channel(shift: Int): Double {
            val c = ((value shr shift) and 255) / 255.0
            return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return channel(16) * 0.2126 + channel(8) * 0.7152 + channel(0) * 0.0722
    }
    val a = luminance(first)
    val b = luminance(second)
    return (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
}
