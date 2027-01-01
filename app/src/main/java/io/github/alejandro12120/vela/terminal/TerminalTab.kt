package io.github.alejandro12120.vela.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.alejandro12120.vela.core.Terminal
import io.github.alejandro12120.vela.core.TerminalFrame
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel

/** Each tab keeps an SSH channel and up to 10,000 history lines in memory. */
internal const val MAX_TERMINAL_TABS = 8

/** One shell and its rendered rows. Main thread only; [TerminalHolder] is the only writer. */
internal class TerminalTab(val number: Int, val initialDir: String? = null) {
    val id = number.toString()
    val cache = TerminalRows()
    var frame: TerminalFrame? = null

    /** Sanitized title from the server, or blank to show the numbered fallback. */
    var title by mutableStateOf("")

    /** Opening or open; false once its channel has ended. */
    var live by mutableStateOf(true)
    var busy by mutableStateOf(true)
    var closed by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var exitStatus by mutableStateOf<UInt?>(null)
    var selecting by mutableStateOf(false)
    var selectingLines by mutableStateOf(false)

    var terminal: Terminal? = null

    /** Size the remote PTY is known to have; null while a resize is in flight. */
    var size: TerminalSize? = null
    var opening: Job? = null
    var consumer: Job? = null
    var inputWorker: Job? = null
    var inputs: Channel<suspend (Terminal) -> Unit>? = null
}

/** Keeps spoken labels short; the tab strip also ellipsizes to the width it has. */
internal fun tabTitle(displayText: String): String {
    val title = displayText.trim()
    if (title.codePointCount(0, title.length) <= 40) return title
    return title.substring(0, title.offsetByCodePoints(0, 39)).trimEnd() + "…"
}
