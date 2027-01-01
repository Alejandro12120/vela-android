package io.github.alejandro12120.vela.terminal

import android.view.KeyEvent
import io.github.alejandro12120.vela.core.TerminalKey
import io.github.alejandro12120.vela.core.TerminalModifiers
import io.github.alejandro12120.vela.core.TerminalRow
import kotlin.math.ceil
import kotlin.math.floor

internal enum class ExtraKey(val label: String, val spoken: String) {
    ESC("ESC", "Escape"), SLASH("/", "Slash"), PIPE("|", "Vertical bar"), MINUS("-", "Minus"),
    HOME("HOME", "Home"), UP("↑", "Up"), END("END", "End"), PGUP("PGUP", "Page up"), FN("FN", "Function keys"),
    TAB("TAB", "Tab"), CTRL("CTRL", "Control"), ALT("ALT", "Alt"), LEFT("←", "Left"),
    DOWN("↓", "Down"), RIGHT("→", "Right"), PGDN("PGDN", "Page down"), BLANK("", ""),
    KEYBOARD("", "Keyboard"), F1("F1", "F1"), F2("F2", "F2"), F3("F3", "F3"),
    F4("F4", "F4"), F5("F5", "F5"), F6("F6", "F6"), F7("F7", "F7"), F8("F8", "F8"),
    F9("F9", "F9"), F10("F10", "F10"), F11("F11", "F11"), F12("F12", "F12");

    val repeats get() = this == UP || this == DOWN || this == LEFT || this == RIGHT
    fun terminalKey(): TerminalKey? = when (this) {
        ESC -> TerminalKey.Escape
        SLASH -> TerminalKey.Text("/")
        PIPE -> TerminalKey.Text("|")
        MINUS -> TerminalKey.Text("-")
        HOME -> TerminalKey.Home
        UP -> TerminalKey.Up
        END -> TerminalKey.End
        PGUP -> TerminalKey.PageUp
        TAB -> TerminalKey.Tab
        LEFT -> TerminalKey.Left
        DOWN -> TerminalKey.Down
        RIGHT -> TerminalKey.Right
        PGDN -> TerminalKey.PageDown
        F1, F2, F3, F4, F5, F6, F7, F8, F9, F10, F11, F12 ->
            TerminalKey.Function((ordinal - F1.ordinal + 1).toUByte())
        else -> null
    }
}

internal fun extraRows(functions: Boolean): List<List<ExtraKey>> = if (functions) listOf(
    listOf(ExtraKey.F1, ExtraKey.F2, ExtraKey.F3, ExtraKey.F4, ExtraKey.F5, ExtraKey.F6, ExtraKey.F7, ExtraKey.F8, ExtraKey.FN),
    listOf(ExtraKey.F9, ExtraKey.F10, ExtraKey.F11, ExtraKey.F12, ExtraKey.CTRL, ExtraKey.ALT, ExtraKey.BLANK, ExtraKey.BLANK, ExtraKey.KEYBOARD),
) else listOf(
    listOf(ExtraKey.ESC, ExtraKey.SLASH, ExtraKey.PIPE, ExtraKey.MINUS, ExtraKey.HOME, ExtraKey.UP, ExtraKey.END, ExtraKey.PGUP, ExtraKey.FN),
    listOf(ExtraKey.TAB, ExtraKey.CTRL, ExtraKey.ALT, ExtraKey.BLANK, ExtraKey.LEFT, ExtraKey.DOWN, ExtraKey.RIGHT, ExtraKey.PGDN, ExtraKey.KEYBOARD),
)

internal data class StickyModifiers(val control: Boolean = false, val alt: Boolean = false, val functions: Boolean = false) {
    fun toggle(key: ExtraKey): StickyModifiers = when (key) {
        ExtraKey.CTRL -> copy(control = !control)
        ExtraKey.ALT -> copy(alt = !alt)
        ExtraKey.FN -> copy(functions = !functions)
        else -> this
    }
    fun consumed() = copy(control = false, alt = false)
    fun native(shift: Boolean = false, hardwareAlt: Boolean = false, hardwareControl: Boolean = false) =
        TerminalModifiers(shift, alt || hardwareAlt, control || hardwareControl)
}

internal data class TerminalSize(val columns: Int, val rows: Int, val cellWidth: Int, val cellHeight: Int)

internal fun terminalSize(width: Int, height: Int, horizontalInsets: Int, verticalInsets: Int,
    cellWidth: Float, cellHeight: Float): TerminalSize {
    val cw = ceil(cellWidth.coerceAtLeast(1f)).toInt().coerceIn(1, 32767)
    val ch = ceil(cellHeight.coerceAtLeast(1f)).toInt().coerceIn(1, 65535)
    return TerminalSize(
        floor((width - horizontalInsets).coerceAtLeast(0) / cellWidth.coerceAtLeast(1f)).toInt().coerceIn(2, minOf(1000, 65535 / cw)),
        floor((height - verticalInsets).coerceAtLeast(0) / cellHeight.coerceAtLeast(1f)).toInt().coerceIn(1, minOf(1000, 65535 / ch)), cw, ch,
    )
}

internal data class TerminalCell(val column: Int, val row: Int)

/** The cell under a touch; touches in the insets or past the last cell use the nearest one. */
internal fun terminalCell(x: Float, y: Float, left: Int, top: Int, cellWidth: Float, cellHeight: Float,
    columns: Int, rows: Int) = TerminalCell(
    floor((x - left) / cellWidth.coerceAtLeast(1f)).toInt().coerceIn(0, (columns - 1).coerceAtLeast(0)),
    floor((y - top) / cellHeight.coerceAtLeast(1f)).toInt().coerceIn(0, (rows - 1).coerceAtLeast(0)),
)

internal enum class ClipboardShortcut { COPY, PASTE }

/** Plain Ctrl+C and Ctrl+V belong to the remote program. */
internal fun clipboardShortcut(keyCode: Int, control: Boolean, shift: Boolean, alt: Boolean): ClipboardShortcut? = when {
    !control || !shift || alt -> null
    keyCode == KeyEvent.KEYCODE_C -> ClipboardShortcut.COPY
    keyCode == KeyEvent.KEYCODE_V -> ClipboardShortcut.PASTE
    else -> null
}

internal fun clampZoom(size: Float): Float = if (size.isFinite()) size.coerceIn(6f, 32f) else 8f

/** Sparse frame merges retain the exact unchanged row object and decoded UTF-8 runs. */
internal class TerminalRows {
    var rows: Array<CachedRow?> = emptyArray()
        private set
    var columns = 0
        private set
    fun merge(full: Boolean, columns: Int, count: Int, changed: List<TerminalRow>) {
        if (full || this.columns != columns || rows.size != count) rows = arrayOfNulls(count)
        this.columns = columns
        for (row in changed) if (row.row.toInt() in rows.indices) {
            val bytes = row.text.toByteArray(Charsets.UTF_8)
            rows[row.row.toInt()] = CachedRow(row, row.runs.map { run ->
                bytes.copyOfRange(run.textStart.toInt(), run.textEnd.toInt()).toString(Charsets.UTF_8)
            })
        }
    }
    fun hasSelection() = rows.any { row -> row?.source?.runs?.any { it.selected } == true }
}

internal data class CachedRow(val source: TerminalRow, val texts: List<String>)
