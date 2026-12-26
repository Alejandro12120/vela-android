package io.github.alejandro12120.vela.terminal

import io.github.alejandro12120.vela.core.Connection
import io.github.alejandro12120.vela.core.NoHandle
import io.github.alejandro12120.vela.core.Terminal
import io.github.alejandro12120.vela.core.TerminalColors
import io.github.alejandro12120.vela.core.TerminalCursor
import io.github.alejandro12120.vela.core.TerminalCursorShape
import io.github.alejandro12120.vela.core.TerminalFrame
import io.github.alejandro12120.vela.core.TerminalKey
import io.github.alejandro12120.vela.core.TerminalModifiers
import io.github.alejandro12120.vela.core.TerminalRow
import io.github.alejandro12120.vela.core.TerminalSelectionKind
import io.github.alejandro12120.vela.core.TerminalUpdate
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.CopyOnWriteArrayList

/** Records calls in place of Rust. Subclassing the generated classes needs no native library. */
internal class FakeTerminal : Terminal(NoHandle) {
    val calls = CopyOnWriteArrayList<String>()
    private val updates = Channel<Unit>(Channel.CONFLATED)
    @Volatile var selection: String? = null
    @Volatile private var title = ""
    @Volatile private var ended = false
    @Volatile private var status: UInt? = null

    fun showTitle(value: String) { title = value; updates.trySend(Unit) }
    fun output() { updates.trySend(Unit) }
    fun exit(value: UInt?) { status = value; ended = true; updates.trySend(Unit) }

    override suspend fun nextUpdate(): TerminalUpdate {
        updates.receive()
        return TerminalUpdate(true, false, false, ended, status)
    }
    override fun takeFrame(forceFull: Boolean) = TerminalFrame(forceFull, 80u, 24u, emptyList<TerminalRow>(),
        TerminalCursor(0u, 0, TerminalCursorShape.BLOCK, true, false, 0u), 0u, 0u, title, false, false, false, false, ended, status)
    override fun setColors(colors: TerminalColors) { calls.add("colors") }
    override suspend fun resize(cols: UShort, rows: UShort, cellWidthPx: UShort, cellHeightPx: UShort) { calls.add("resize $cols $rows") }
    override suspend fun write(bytes: ByteArray) { calls.add("write ${bytes.toString(Charsets.UTF_8)}") }
    override suspend fun key(key: TerminalKey, modifiers: TerminalModifiers) { calls.add("key") }
    override suspend fun paste(text: String) { calls.add("paste $text") }
    override fun selectStart(col: UInt, row: UInt, kind: TerminalSelectionKind) { selection = "word"; calls.add("start $col $row $kind") }
    override fun selectUpdate(col: UInt, row: UInt) { calls.add("update $col $row") }
    override fun selectKind(kind: TerminalSelectionKind) { calls.add("kind $kind") }
    override fun selectionText(): String? = selection
    override fun clearSelection() { selection = null; calls.add("clear") }
    override suspend fun closeChannel() { calls.add("close") }
}

internal class FakeConnection : Connection(NoHandle) {
    val terminals = CopyOnWriteArrayList<FakeTerminal>()
    val openedDirs = CopyOnWriteArrayList<String?>()
    @Volatile var connected = true
    @Volatile var refuse = false
    override suspend fun openTerminal(
        cols: UShort,
        rows: UShort,
        cellWidthPx: UShort,
        cellHeightPx: UShort,
        term: String?,
        initialDir: String?,
    ): Terminal {
        check(!refuse)
        openedDirs.add(initialDir)
        return FakeTerminal().also { it.calls.add("open $cols $rows"); terminals.add(it) }
    }
    override suspend fun isConnected(): Boolean = connected
}

internal class FakePlatform : TerminalPlatform {
    /** Terminals in the notification; 0 when the service is stopped. */
    var notified = 0
    var allowService = true
    var clipboard: String? = null
    override var fontSp = 0f
    override fun startService(server: String): Boolean {
        if (allowService) notified++
        return allowService
    }
    override fun updateService(server: String, terminals: Int) { notified = terminals }
    override fun stopService() { notified = 0 }
    override fun readClipboard(): String? = clipboard
    override fun writeClipboard(text: String) { clipboard = text }
    override fun displayText(text: String): String = text.replace("\u001b", "")
    override suspend fun awaitFrame() = Unit
}
