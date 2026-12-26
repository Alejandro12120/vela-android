package io.github.alejandro12120.vela.terminal

import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.TextAttribute
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.PlatformTextInputModifierNode
import androidx.compose.ui.platform.establishTextInputSession
import io.github.alejandro12120.vela.core.TerminalKey
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Stable Compose text-input session; Android's connection buffers uncommitted Latin composition. */
internal fun Modifier.terminalInput(holder: TerminalHolder, view: View): Modifier =
    then(InputElement(holder, view, holder.activeTabId))

private data class InputElement(val holder: TerminalHolder, val view: View, val tabId: String?) : ModifierNodeElement<InputNode>() {
    override fun create() = InputNode(holder, view, tabId)
    override fun update(node: InputNode) {
        node.holder = holder
        node.view = view
        node.showTab(tabId)
    }
    override fun InspectorInfo.inspectableProperties() { name = "terminalInput" }
}

private class InputNode(var holder: TerminalHolder, var view: View, private var tabId: String?) : Modifier.Node(),
    PlatformTextInputModifierNode, FocusEventModifierNode {
    private var session: Job? = null
    override fun onFocusEvent(focusState: FocusState) {
        if (focusState.isFocused && session?.isActive != true) startSession()
        else if (!focusState.isFocused) { session?.cancel(); session = null }
    }
    /** A new session drops text composed for the previous tab instead of sending it to this one. */
    fun showTab(id: String?) {
        if (tabId == id) return
        tabId = id
        if (session?.isActive == true) { session?.cancel(); startSession() }
    }
    private fun startSession() {
        session = coroutineScope.launch {
            establishTextInputSession {
                startInputMethod(PlatformTextInputMethodRequest { info -> terminalInputConnection(view, holder, info) })
            }
        }
    }
}

internal fun terminalInputConnection(view: View, holder: TerminalHolder, info: EditorInfo): InputConnection {
    info.inputType = InputType.TYPE_CLASS_TEXT or
        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
        InputType.TYPE_TEXT_FLAG_MULTI_LINE
    info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
    info.initialSelStart = 0
    info.initialSelEnd = 0
    return object : BaseInputConnection(view, true) {
        private val buffer = Editable.Factory.getInstance().newEditable("").also { Selection.setSelection(it, 0) }
        private val hardware = TerminalHardwareInput(holder)
        private var valid = true
        override fun getEditable(): Editable = buffer
        private fun commitInput(text: CharSequence?) {
            val committed = text?.toString().orEmpty()
            if (committed.isNotEmpty()) {
                val multilinePaste = ('\n' in committed || '\r' in committed) &&
                    committed != "\n" && committed != "\r" && committed != "\r\n"
                if (multilinePaste) holder.pasteText(committed) else holder.text(committed)
            }
            buffer.clear()
            Selection.setSelection(buffer, 0)
        }
        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (!valid) return false
            commitInput(text)
            return true
        }
        override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
            commitText(text, newCursorPosition)
        override fun replaceText(
            start: Int,
            end: Int,
            text: CharSequence,
            newCursorPosition: Int,
            textAttribute: TextAttribute?,
        ): Boolean {
            if (!valid) return false
            commitInput(text)
            return true
        }
        override fun performContextMenuAction(id: Int): Boolean {
            if (!valid) return false
            return when (id) {
                android.R.id.paste, android.R.id.pasteAsPlainText -> {
                    finishComposingText()
                    holder.paste()
                    true
                }
                android.R.id.copy -> {
                    holder.copySelection()
                    true
                }
                else -> false
            }
        }
        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean =
            valid && super.setComposingText(text, newCursorPosition)
        override fun finishComposingText(): Boolean {
            if (!valid) return false
            commitInput(buffer.toString())
            return super.finishComposingText()
        }
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean = delete(beforeLength, afterLength, false)
        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean = delete(beforeLength, afterLength, true)
        private fun delete(before: Int, after: Int, codePoints: Boolean): Boolean {
            if (!valid || before < 0 || after < 0 || before > 2048 || after > 2048) return false
            var remaining = before
            if (buffer.isNotEmpty()) {
                val available = if (codePoints) Character.codePointCount(buffer, 0, buffer.length) else buffer.length
                val count = minOf(before, available)
                val start = if (codePoints) Character.offsetByCodePoints(buffer, buffer.length, -count) else buffer.length - count
                val text = buffer.substring(0, start)
                super.setComposingText(text, 1)
                remaining -= count
            }
            repeat(remaining) { holder.key(TerminalKey.Backspace) }
            repeat(after) { holder.key(TerminalKey.Delete) }
            return true
        }
        override fun sendKeyEvent(event: KeyEvent): Boolean = valid && hardware.event(event)
        override fun performEditorAction(actionCode: Int): Boolean {
            if (!valid) return false
            finishComposingText()
            holder.key(TerminalKey.Enter)
            return true
        }
        override fun closeConnection() {
            // Invalidation must not send half-composed input during focus loss/recreation.
            valid = false
            buffer.clear()
            super.closeConnection()
        }
    }
}

internal class TerminalHardwareInput(private val holder: TerminalHolder) {
    private var deadAccent = 0
    @Suppress("DEPRECATION") // ACTION_MULTIPLE remains a platform fallback for some hardware IMEs.
    fun event(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return false
        if (KeyEvent.isModifierKey(event.keyCode)) return false
        if (event.keyCode == KeyEvent.KEYCODE_PASTE) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) holder.paste()
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_COPY) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) holder.copySelection()
            return true
        }
        clipboardShortcut(event.keyCode, event.isCtrlPressed, event.isShiftPressed, event.isAltPressed)?.let { shortcut ->
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) when (shortcut) {
                ClipboardShortcut.COPY -> holder.copySelection()
                ClipboardShortcut.PASTE -> holder.paste()
            }
            return true
        }
        val key = when (event.keyCode) {
            KeyEvent.KEYCODE_ESCAPE -> TerminalKey.Escape
            KeyEvent.KEYCODE_TAB -> TerminalKey.Tab
            KeyEvent.KEYCODE_DEL -> TerminalKey.Backspace
            KeyEvent.KEYCODE_FORWARD_DEL -> TerminalKey.Delete
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> TerminalKey.Enter
            KeyEvent.KEYCODE_DPAD_UP -> TerminalKey.Up
            KeyEvent.KEYCODE_DPAD_DOWN -> TerminalKey.Down
            KeyEvent.KEYCODE_DPAD_LEFT -> TerminalKey.Left
            KeyEvent.KEYCODE_DPAD_RIGHT -> TerminalKey.Right
            KeyEvent.KEYCODE_MOVE_HOME -> TerminalKey.Home
            KeyEvent.KEYCODE_MOVE_END -> TerminalKey.End
            KeyEvent.KEYCODE_PAGE_UP -> TerminalKey.PageUp
            KeyEvent.KEYCODE_PAGE_DOWN -> TerminalKey.PageDown
            KeyEvent.KEYCODE_INSERT -> TerminalKey.Insert
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> TerminalKey.Function((event.keyCode - KeyEvent.KEYCODE_F1 + 1).toUByte())
            else -> null
        }
        if (event.action == KeyEvent.ACTION_UP) return key != null || event.unicodeChar != 0
        val characters = event.characters
        if (event.action == KeyEvent.ACTION_MULTIPLE && characters != null) {
            holder.text(characters)
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (key != null) {
            holder.key(key, event.isShiftPressed, event.isAltPressed, event.isCtrlPressed)
            return true
        }
        var scalar = event.getUnicodeChar(event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv())
        if (scalar == 0) return false
        if (scalar and KeyCharacterMap.COMBINING_ACCENT != 0) {
            deadAccent = scalar and KeyCharacterMap.COMBINING_ACCENT_MASK
            return true
        }
        if (deadAccent != 0) {
            val combined = KeyCharacterMap.getDeadChar(deadAccent, scalar)
            if (combined != 0) scalar = combined else holder.text(String(Character.toChars(deadAccent)))
            deadAccent = 0
        }
        holder.key(TerminalKey.Text(String(Character.toChars(scalar))), event.isShiftPressed, event.isAltPressed, event.isCtrlPressed)
        return true
    }
}
