package io.github.alejandro12120.vela.terminal

import android.app.Application
import android.content.Intent
import android.view.Choreographer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.alejandro12120.vela.core.Connection
import io.github.alejandro12120.vela.core.Terminal
import io.github.alejandro12120.vela.core.TerminalColors
import io.github.alejandro12120.vela.core.TerminalFrame
import io.github.alejandro12120.vela.core.TerminalKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Main-thread process state. Views borrow the cache; only this owner consumes native frames. */
class TerminalHolder(
    private val application: Application,
    private val scope: CoroutineScope,
    private val onIdle: () -> Unit,
    private val onExit: (UInt?) -> Unit = {},
) {
    private val preferences = application.getSharedPreferences("terminal", 0)
    internal val cache = TerminalRows()
    internal var frame: TerminalFrame? = null
        private set
    internal val listeners = mutableSetOf<() -> Unit>()
    private var terminal: Terminal? = null
    private var opening: Job? = null
    private var consumer: Job? = null
    private var inputWorker: Job? = null
    private var resizeJob: Job? = null
    private var inputs: Channel<suspend (Terminal) -> Unit>? = null
    private var colors: TerminalColors? = null
    private var size = TerminalSize(88, 24, 8, 16)
    private var generation = 0
    internal var notificationRequested = false
    var selected by mutableStateOf(false)
    var active by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var closed by mutableStateOf(false)
        private set
    var exitStatus by mutableStateOf<UInt?>(null)
        private set
    var failed by mutableStateOf(false)
        private set
    internal var modifiers by mutableStateOf(StickyModifiers())
        private set
    internal var fontSp by mutableStateOf(preferences.getFloat("font-sp", 0f))
        private set

    internal fun initializeFont(defaultSp: Float) {
        fontSp = clampZoom(if (fontSp <= 0f || !fontSp.isFinite()) defaultSp else fontSp)
    }

    internal fun zoom(value: Float) {
        fontSp = clampZoom(value)
        preferences.edit().putFloat("font-sp", fontSp).apply()
    }

    internal fun configure(value: TerminalColors) {
        if (colors == value) return
        colors = value
        terminal?.let { current ->
            current.setColors(value)
            publish(current, true)
        }
    }

    internal fun attach(listener: () -> Unit) {
        listeners.add(listener)
        terminal?.let { publish(it, true) } ?: listener()
    }

    private fun publish(current: Terminal, forceFull: Boolean): TerminalFrame {
        val next = current.takeFrame(forceFull)
        cache.merge(next.full, next.columns.toInt(), next.screenRows.toInt(), next.rows)
        frame = next
        listeners.toList().forEach { it() }
        return next
    }

    internal fun resize(value: TerminalSize) {
        if (size == value) return
        size = value
        resizeJob?.cancel()
        val current = terminal ?: return
        resizeJob = scope.launch {
            delay(100)
            try {
                current.resize(value.columns.toUShort(), value.rows.toUShort(), value.cellWidth.toUShort(), value.cellHeight.toUShort())
                if (terminal === current) publish(current, true)
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (_: Exception) { failed = true }
        }
    }

    fun open(connection: Connection, server: String) {
        if (active) return
        close()
        cache.merge(true, 0, 0, emptyList())
        frame = null
        listeners.toList().forEach { it() }
        active = true
        busy = true
        closed = false
        failed = false
        exitStatus = null
        val token = generation
        try {
            application.startForegroundService(Intent(application, TerminalService::class.java).putExtra(TerminalService.SERVER, server))
        } catch (_: RuntimeException) {
            serviceStartFailed()
            return
        }
        opening = scope.launch {
            var opened: Terminal? = null
            try {
                // Assign in the IO block so cancellation cannot lose an opened foreign handle.
                val initialSize = size
                withContext(Dispatchers.IO) {
                    opened = connection.openTerminal(initialSize.columns.toUShort(), initialSize.rows.toUShort(),
                        initialSize.cellWidth.toUShort(), initialSize.cellHeight.toUShort(), null)
                }
                val current = checkNotNull(opened)
                colors?.let(current::setColors)
                terminal = current
                val latestSize = size
                if (latestSize != initialSize) {
                    current.resize(latestSize.columns.toUShort(), latestSize.rows.toUShort(),
                        latestSize.cellWidth.toUShort(), latestSize.cellHeight.toUShort())
                }
                publish(current, true)
                busy = false
                val queue = Channel<suspend (Terminal) -> Unit>(128)
                inputs = queue
                inputWorker = scope.launch {
                    for (input in queue) {
                        try { input(current)
                        } catch (cancelled: CancellationException) { throw cancelled
                        } catch (_: Exception) { failed = true }
                    }
                }
                consumer = scope.launch {
                    try {
                        while (true) {
                            current.nextUpdate()
                            if (listeners.isNotEmpty()) nextDisplayFrame()
                            val next = publish(current, false)
                            if (next.closed) {
                                closed = true
                                exitStatus = next.exitStatus
                                active = false
                                stopService()
                                inputs?.close()
                                inputs = null
                                inputWorker?.cancel()
                                resizeJob?.cancel()
                                terminal = null
                                release(current)
                                // Channel close without a status is still a shell exit if SSH lives.
                                val connected = try {
                                    withContext(Dispatchers.IO) { connection.isConnected() }
                                } catch (cancelled: CancellationException) { throw cancelled
                                } catch (_: Exception) { false }
                                if (token != generation) break
                                channelClosed(connected, next.exitStatus)
                                onIdle()
                                break
                            }
                        }
                    } catch (cancelled: CancellationException) { throw cancelled
                    } catch (_: Exception) { serviceStartFailed() }
                }
            } catch (cancelled: CancellationException) {
                if (terminal !== opened) opened?.let { release(it) }
                throw cancelled
            } catch (_: Exception) {
                val owned = terminal === opened
                if (token == generation) serviceStartFailed()
                if (!owned) opened?.let { release(it) }
            }
        }
    }

    internal fun channelClosed(transportConnected: Boolean, status: UInt?) {
        closed = !transportConnected
        exitStatus = status
        if (transportConnected) {
            failed = false
            modifiers = StickyModifiers()
            selected = false
            onExit(status)
        }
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
        if (!active || busy) return
        if (inputs?.trySend(input)?.isSuccess != true && active && !busy) failed = true
    }

    internal fun scroll(lines: Int) {
        if (frame?.alternateScreen == true) {
            repeat(kotlin.math.abs(lines).coerceAtMost(100)) { key(if (lines > 0) TerminalKey.Up else TerminalKey.Down) }
        } else terminal?.scroll(lines)
    }

    internal fun reset() {
        close()
        selected = false
        closed = false
        failed = false
        exitStatus = null
        frame = null
        cache.merge(true, 0, 0, emptyList())
        listeners.toList().forEach { it() }
    }

    fun close() {
        generation++
        opening?.cancel()
        consumer?.cancel()
        inputWorker?.cancel()
        resizeJob?.cancel()
        inputs?.close()
        inputs = null
        terminal?.let { current -> scope.launch { release(current) } }
        terminal = null
        active = false
        busy = false
        modifiers = StickyModifiers()
        stopService()
    }

    internal fun serviceStartFailed() {
        close()
        failed = true
        onIdle()
    }

    private fun stopService() { application.stopService(Intent(application, TerminalService::class.java)) }

    private suspend fun release(current: Terminal) {
        withContext(NonCancellable + Dispatchers.IO) {
            try { withTimeoutOrNull(6_000) { current.closeChannel() }
            } catch (_: Exception) {
                // The handle still has to be released if transport cleanup fails.
            } finally { current.close() }
        }
    }
}

private suspend fun nextDisplayFrame(): Unit = suspendCancellableCoroutine { continuation ->
    val choreographer = Choreographer.getInstance()
    val callback = Choreographer.FrameCallback { if (continuation.isActive) continuation.resume(Unit) }
    choreographer.postFrameCallback(callback)
    continuation.invokeOnCancellation { choreographer.removeFrameCallback(callback) }
}
