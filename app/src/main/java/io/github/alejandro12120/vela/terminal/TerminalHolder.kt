package io.github.alejandro12120.vela.terminal

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.alejandro12120.vela.core.Connection
import io.github.alejandro12120.vela.core.Terminal
import io.github.alejandro12120.vela.core.TerminalColors
import io.github.alejandro12120.vela.core.TerminalFrame
import io.github.alejandro12120.vela.core.TerminalKey
import io.github.alejandro12120.vela.core.TerminalSelectionKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Main-thread process state for every terminal tab of the session. Views borrow the active tab's
 * cache; only this owner consumes native frames. [onExit] runs after each remote shell exit.
 */
class TerminalHolder internal constructor(
    private val platform: TerminalPlatform,
    private val scope: CoroutineScope,
    private val onIdle: () -> Unit,
    private val onExit: (UInt?) -> Unit = {},
) {
    constructor(application: Application, scope: CoroutineScope, onIdle: () -> Unit, onExit: (UInt?) -> Unit = {}) :
        this(AndroidTerminalPlatform(application), scope, onIdle, onExit)

    internal var tabs by mutableStateOf<List<TerminalTab>>(emptyList())
        private set
    internal var activeTabId by mutableStateOf<String?>(null)
        private set
    internal val activeTab: TerminalTab? get() = tabs.find { it.id == activeTabId }
    private val noRows = TerminalRows()
    internal val cache: TerminalRows get() = activeTab?.cache ?: noRows
    internal val frame: TerminalFrame? get() = activeTab?.frame
    internal val listeners = mutableSetOf<() -> Unit>()
    private var lastNumber = 0
    private var serverName = ""
    private var resizeJob: Job? = null
    private var colors: TerminalColors? = null
    private var size = TerminalSize(88, 24, 8, 16)
    internal var notificationRequested = false
    var selected by mutableStateOf(false)

    /** Terminals opening or open, whichever tab is shown. */
    internal val openCount: Int get() = tabs.count { it.live }
    val active: Boolean get() = openCount > 0
    internal val canAddTab: Boolean get() = tabs.size < MAX_TERMINAL_TABS

    // State of the tab on screen.
    internal val ready: Boolean get() = activeTab?.let { it.live && !it.busy } == true
    val busy: Boolean get() = activeTab?.busy == true
    val closed: Boolean get() = activeTab?.closed == true
    val failed: Boolean get() = activeTab?.failed == true
    val exitStatus: UInt? get() = activeTab?.exitStatus
    internal val selecting: Boolean get() = activeTab?.selecting == true
    internal val selectingLines: Boolean get() = activeTab?.selectingLines == true

    internal var modifiers by mutableStateOf(StickyModifiers())
        private set
    internal var fontSp by mutableStateOf(platform.fontSp)
        private set

    internal fun initializeFont(defaultSp: Float) {
        fontSp = clampZoom(if (fontSp <= 0f || !fontSp.isFinite()) defaultSp else fontSp)
    }

    internal fun zoom(value: Float) {
        fontSp = clampZoom(value)
        platform.fontSp = fontSp
    }

    internal fun configure(value: TerminalColors) {
        if (colors == value) return
        colors = value
        // Hidden tabs repaint their caches through their own damage updates.
        tabs.forEach { it.terminal?.setColors(value) }
        activeTab?.let(::publish)
    }

    internal fun attach(listener: () -> Unit) {
        listeners.add(listener)
        activeTab?.takeIf { it.terminal != null }?.let(::publish) ?: listener()
    }

    private fun notifyViews() = listeners.toList().forEach { it() }

    private fun publish(tab: TerminalTab) {
        tab.terminal?.let { publish(tab, it, true) }
    }

    private fun publish(tab: TerminalTab, current: Terminal, forceFull: Boolean): TerminalFrame {
        val next = current.takeFrame(forceFull)
        tab.cache.merge(next.full, next.columns.toInt(), next.screenRows.toInt(), next.rows)
        if (next.title != tab.frame?.title.orEmpty()) {
            tab.title = if (next.title.isBlank()) "" else tabTitle(platform.displayText(next.title))
        }
        tab.frame = next
        // Remote output can erase the selected cells; scrolled-out selections still have text.
        if (tab.selecting && !tab.cache.hasSelection() && current.selectionText() == null) tab.selecting = false
        if (tab === activeTab) notifyViews()
        return next
    }

    internal fun resize(value: TerminalSize) {
        if (size == value) return
        size = value
        activeTab?.let { syncSize(it, 100) }
    }

    /** Only the visible tab follows the view; others catch up when they are shown. */
    private fun syncSize(tab: TerminalTab, debounceMillis: Long) {
        resizeJob?.cancel()
        val current = tab.terminal ?: return
        if (tab.size == size) return
        resizeJob = scope.launch {
            delay(debounceMillis)
            val value = size
            try {
                tab.size = null
                current.resize(value.columns.toUShort(), value.rows.toUShort(), value.cellWidth.toUShort(), value.cellHeight.toUShort())
                tab.size = value
                if (tab.terminal === current) publish(tab)
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { if (tab.terminal === current) tab.failed = true }
        }
    }

    /** Opens the first shell; later visits return to the tabs that already exist. */
    fun open(connection: Connection, server: String, initialDir: String? = null) {
        if (tabs.isEmpty()) openNewTab(connection, server, initialDir)
    }

    /**
     * Adds a shell and shows it, optionally starting in [initialDir]. Returns false when no more
     * tabs fit.
     */
    fun openNewTab(connection: Connection, server: String, initialDir: String? = null): Boolean {
        if (!canAddTab) return false
        start(connection, server, null, initialDir)
        return true
    }

    /** Replaces the closed or failed tab on screen with a fresh shell. */
    internal fun restartTab(connection: Connection, server: String) =
        start(connection, server, activeTab, activeTab?.initialDir)

    private fun start(connection: Connection, server: String, replaced: TerminalTab?, initialDir: String?) {
        val tab = TerminalTab(++lastNumber, initialDir)
        serverName = server
        if (replaced == null) tabs = tabs + tab
        else {
            shutdown(replaced)
            tabs = tabs.map { if (it === replaced) tab else it }
        }
        activate(tab)
        if (!platform.startService(server)) {
            fail(tab)
            return
        }
        tab.opening = scope.launch {
            var opened: Terminal? = null
            try {
                // Assign in the IO block so cancellation cannot lose an opened foreign handle.
                val initialSize = size
                withContext(Dispatchers.IO) {
                    opened = connection.openTerminal(
                        initialSize.columns.toUShort(),
                        initialSize.rows.toUShort(),
                        initialSize.cellWidth.toUShort(),
                        initialSize.cellHeight.toUShort(),
                        null,
                        initialDir,
                    )
                }
                val current = checkNotNull(opened)
                colors?.let(current::setColors)
                val queue = Channel<suspend (Terminal) -> Unit>(128)
                tab.terminal = current
                tab.size = initialSize
                tab.inputs = queue
                tab.busy = false
                publish(tab)
                if (tab === activeTab) syncSize(tab, 0)
                tab.inputWorker = scope.launch {
                    for (input in queue) {
                        try { input(current)
                        } catch (cancelled: CancellationException) { throw cancelled
                        } catch (_: Exception) { if (tab.terminal === current) tab.failed = true }
                    }
                }
                tab.consumer = scope.launch { consume(connection, tab, current) }
            } catch (cancelled: CancellationException) {
                if (tab.terminal !== opened) opened?.let { release(it) }
                throw cancelled
            } catch (_: Exception) {
                val owned = tab.terminal === opened
                fail(tab)
                if (!owned) opened?.let { release(it) }
            }
        }
    }

    private suspend fun consume(connection: Connection, tab: TerminalTab, current: Terminal) {
        try {
            while (true) {
                current.nextUpdate()
                if (listeners.isNotEmpty()) platform.awaitFrame()
                val next = publish(tab, current, false)
                if (!next.closed) continue
                endChannel(tab)
                tab.terminal = null
                release(current)
                // Channel close without a status is still a shell exit if SSH lives.
                val connected = try {
                    withContext(Dispatchers.IO) { connection.isConnected() }
                } catch (cancelled: CancellationException) { throw cancelled
                } catch (_: Exception) { false }
                if (tab !in tabs) return
                syncService()
                if (connected) {
                    remove(tab)
                    onExit(next.exitStatus)
                } else {
                    tab.closed = true
                    tab.exitStatus = next.exitStatus
                }
                onIdle()
                return
            }
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { fail(tab) }
    }

    fun selectTab(id: String) {
        if (id != activeTabId) tabs.find { it.id == id }?.let(::activate)
    }

    /** Closes only this tab's channel. Closing the last tab returns to Files. */
    fun closeTab(id: String) {
        val tab = tabs.find { it.id == id } ?: return
        shutdown(tab)
        remove(tab)
        syncService()
    }

    private fun activate(tab: TerminalTab?) {
        activeTabId = tab?.id
        modifiers = StickyModifiers()
        resizeJob?.cancel()
        if (tab?.terminal != null) {
            publish(tab)
            syncSize(tab, 0)
        } else notifyViews()
    }

    private fun remove(tab: TerminalTab) {
        val index = tabs.indexOf(tab)
        tabs = tabs - tab
        if (activeTabId == tab.id) activate(tabs.getOrNull(index) ?: tabs.lastOrNull())
        if (tabs.isEmpty()) selected = false
    }

    internal fun extra(key: ExtraKey) {
        if (key == ExtraKey.CTRL || key == ExtraKey.ALT || key == ExtraKey.FN) {
            modifiers = modifiers.toggle(key)
        } else key.terminalKey()?.let { this.key(it) }
    }

    internal fun key(value: TerminalKey, shift: Boolean = false, alt: Boolean = false, control: Boolean = false) {
        val mods = modifiers.native(shift, alt, control)
        modifiers = modifiers.consumed()
        enqueue { it.key(value, mods) }
    }

    internal fun text(value: String) {
        if (value.isEmpty()) return
        val mods = modifiers.native()
        modifiers = modifiers.consumed()
        // A modifier applies to the next scalar, including a committed ñ, then releases.
        val firstEnd = value.offsetByCodePoints(0, 1)
        enqueue { current ->
            if (mods.control || mods.alt) {
                current.key(TerminalKey.Text(value.substring(0, firstEnd)), mods)
                if (firstEnd < value.length) current.write(value.substring(firstEnd).replace("\r\n", "\r").replace("\n", "\r").toByteArray(Charsets.UTF_8))
            } else current.write(value.replace("\r\n", "\r").replace("\n", "\r").toByteArray(Charsets.UTF_8))
        }
    }

    private fun enqueue(input: suspend (Terminal) -> Unit) {
        val tab = activeTab ?: return
        if (!tab.live || tab.busy) return
        clearSelection()
        if (tab.inputs?.trySend(input)?.isSuccess != true) tab.failed = true
    }

    /** Rust adds the bracketed-paste markers when the remote program asked for them. */
    internal fun paste() {
        val text = platform.readClipboard()
        if (!text.isNullOrEmpty()) pasteText(text)
    }

    internal fun pasteText(text: String) {
        if (text.isNotEmpty()) enqueue { it.paste(text) }
    }

    internal fun startSelection(cell: TerminalCell): Boolean {
        val tab = activeTab ?: return false
        val current = tab.terminal ?: return false
        current.selectStart(cell.column.toUInt(), cell.row.toUInt(), TerminalSelectionKind.WORD)
        tab.selectingLines = false
        tab.selecting = true
        return true
    }

    internal fun extendSelection(cell: TerminalCell) {
        if (selecting) activeTab?.terminal?.selectUpdate(cell.column.toUInt(), cell.row.toUInt())
    }

    internal fun selectLines(lines: Boolean) {
        val tab = activeTab ?: return
        if (!tab.selecting) return
        tab.terminal?.selectKind(if (lines) TerminalSelectionKind.LINE else TerminalSelectionKind.WORD)
        tab.selectingLines = lines
    }

    internal fun copySelection() {
        if (!selecting) return
        activeTab?.terminal?.selectionText()?.takeIf { it.isNotEmpty() }?.let(platform::writeClipboard)
        clearSelection()
    }

    internal fun clearSelection() {
        val tab = activeTab ?: return
        if (!tab.selecting) return
        tab.selecting = false
        tab.terminal?.clearSelection()
    }

    internal fun scroll(lines: Int) {
        if (frame?.alternateScreen == true) {
            repeat(kotlin.math.abs(lines).coerceAtMost(100)) { key(if (lines > 0) TerminalKey.Up else TerminalKey.Down) }
        } else activeTab?.terminal?.scroll(lines)
    }

    internal fun reset() {
        tabs.forEach(::shutdown)
        tabs = emptyList()
        lastNumber = 0
        selected = false
        activate(null)
        platform.stopService()
    }

    /** Closes every channel but keeps the last output on screen while the session is disconnected. */
    fun close() {
        tabs.forEach { tab ->
            if (!tab.failed) tab.closed = true
            shutdown(tab)
        }
        modifiers = StickyModifiers()
        platform.stopService()
    }

    /** Without the keep-alive service no shell can be kept. */
    internal fun serviceStartFailed() {
        tabs.filter { it.live }.forEach { tab ->
            shutdown(tab)
            tab.failed = true
        }
        platform.stopService()
        onIdle()
    }

    private fun fail(tab: TerminalTab) {
        shutdown(tab)
        tab.failed = true
        syncService()
        onIdle()
    }

    private fun shutdown(tab: TerminalTab) {
        tab.opening?.cancel()
        tab.consumer?.cancel()
        endChannel(tab)
        tab.terminal?.let { current -> scope.launch { release(current) } }
        tab.terminal = null
    }

    private fun endChannel(tab: TerminalTab) {
        tab.live = false
        tab.busy = false
        tab.selecting = false
        tab.inputs?.close()
        tab.inputs = null
        tab.inputWorker?.cancel()
        if (tab === activeTab) resizeJob?.cancel()
    }

    private fun syncService() {
        if (active) platform.updateService(serverName, openCount) else platform.stopService()
    }

    private suspend fun release(current: Terminal) {
        withContext(NonCancellable + Dispatchers.IO) {
            try { withTimeoutOrNull(6_000) { current.closeChannel() }
            } catch (_: Exception) {
                // The handle still has to be released if transport cleanup fails.
            } finally { current.close() }
        }
    }
}
