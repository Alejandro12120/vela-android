package io.github.alejandro12120.vela.terminal

import io.github.alejandro12120.vela.core.TerminalKey
import io.github.alejandro12120.vela.core.TerminalColors
import io.github.alejandro12120.vela.servers.openTerminalTabIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Runs the real holder with fake native objects on one thread, as on Android's main thread. */
class TerminalTabsTest {
    private class Fixture(val scope: CoroutineScope) {
        val platform = FakePlatform()
        val connection = FakeConnection()
        val exits = mutableListOf<UInt?>()
        val holder = TerminalHolder(platform, scope, {}) { exits.add(it) }
        val numbers get() = holder.tabs.map { it.number }

        suspend fun until(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(2) }
        suspend fun openTab(): FakeTerminal {
            assertTrue(holder.openNewTab(connection, "server"))
            until { holder.ready }
            return connection.terminals.last()
        }
    }

    private fun terminals(block: suspend Fixture.() -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        try { Fixture(scope).block() } finally { scope.cancel() }
    }

    @Test
    fun tabsAddSwitchAndCloseIndependently() = terminals {
        holder.selected = true
        holder.open(connection, "server")
        until { holder.ready }
        holder.open(connection, "server") // Another visit keeps the existing shell.
        assertEquals(1, connection.terminals.size)
        openTab(); openTab(); openTab()
        assertEquals(listOf(1, 2, 3, 4), numbers)
        assertEquals("4", holder.activeTabId)
        assertEquals(4, platform.notified)

        holder.extra(ExtraKey.CTRL)
        holder.selectTab("2")
        assertEquals(StickyModifiers(), holder.modifiers)
        holder.text("ls")
        until { connection.terminals[1].calls.contains("write ls") }
        assertFalse(connection.terminals.any { it !== connection.terminals[1] && it.calls.contains("write ls") })

        holder.closeTab("2") // Active, in the middle: the next tab takes its place.
        assertEquals("3", holder.activeTabId)
        holder.closeTab("1") // Inactive: the visible tab stays.
        assertEquals("3", holder.activeTabId)
        holder.selectTab("4")
        holder.closeTab("4") // Active, at the end: the previous tab is shown.
        assertEquals("3", holder.activeTabId)
        until { listOf(0, 1, 3).all { connection.terminals[it].calls.contains("close") } }
        assertFalse(connection.terminals[2].calls.contains("close"))
        assertEquals(1, platform.notified)
        assertTrue(holder.selected)

        openTab()
        assertEquals("Numbers are never reused in a session", listOf(3, 5), numbers)
        holder.closeTab("5")
        holder.closeTab("3")
        assertFalse(holder.selected)
        assertFalse(holder.active)
        assertNull(holder.activeTabId)
        assertEquals(0, platform.notified)
        assertTrue("Closing a tab is not a remote exit", exits.isEmpty())
    }

    @Test
    fun remoteExitRemovesOnlyItsTabAndTheLastOneReturnsToFiles() = terminals {
        holder.selected = true
        val first = openTab()
        val second = openTab()
        val third = openTab()
        second.exit(7u)
        until { exits.size == 1 }
        assertEquals(listOf(1, 3), numbers)
        assertEquals("3", holder.activeTabId)
        third.exit(null)
        until { exits.size == 2 }
        assertEquals("1", holder.activeTabId)
        assertTrue(holder.selected)
        assertEquals(1, platform.notified)
        first.exit(3u)
        until { exits.size == 3 }
        assertEquals(listOf(7u, null, 3u), exits)
        assertTrue(holder.tabs.isEmpty())
        assertFalse(holder.selected)
        assertEquals(0, platform.notified)
        assertTrue(connection.terminals.all { it.calls.contains("close") })
    }

    @Test
    fun transportLossAndOpenFailuresStayOnTerminalWithoutAnExitNotice() = terminals {
        holder.selected = true
        val first = openTab()
        connection.refuse = true
        assertTrue(holder.openNewTab(connection, "server"))
        until { holder.failed }
        assertEquals("The healthy tab keeps its service", 1, platform.notified)
        connection.refuse = false
        holder.restartTab(connection, "server")
        until { holder.ready }
        assertEquals(listOf(1, 3), numbers)
        assertFalse(holder.failed)

        connection.connected = false
        first.exit(9u)
        connection.terminals.last().exit(null)
        until { holder.tabs.all { it.closed } }
        assertTrue(holder.selected)
        assertFalse(holder.active)
        assertEquals(0, platform.notified)
        assertTrue(exits.isEmpty())

        holder.reset()
        assertTrue(holder.tabs.isEmpty())
        platform.allowService = false
        holder.open(connection, "server")
        assertTrue(holder.failed)
        assertEquals("Numbering restarts with the session", listOf(1), numbers)
    }

    @Test
    fun tabCapAndLeavingTheSessionCloseEveryChannel() = terminals {
        repeat(MAX_TERMINAL_TABS) { openTab() }
        assertFalse(holder.canAddTab)
        assertFalse(holder.openNewTab(connection, "server"))
        assertEquals(MAX_TERMINAL_TABS, connection.terminals.size)
        holder.reset()
        until { connection.terminals.all { it.calls.count { call -> call == "close" } == 1 } }
        assertEquals(0, platform.notified)
    }

    @Test
    fun closingATabThatIsStillOpeningReleasesItsChannel() = terminals {
        holder.openNewTab(connection, "server")
        assertTrue(holder.busy)
        holder.closeTab("1")
        until { connection.terminals.all { it.calls.contains("close") } }
        assertTrue(holder.tabs.isEmpty())
    }

    @Test
    fun hiddenTabsResizeWhenShownAndColorsReachEveryTab() = terminals {
        val first = openTab()
        val second = openTab()
        holder.configure(TerminalColors(1u, 2u, 3u, List(16) { 0u }))
        assertTrue(first.calls.contains("colors") && second.calls.contains("colors"))
        holder.resize(TerminalSize(100, 40, 5, 10))
        until { second.calls.contains("resize 100 40") }
        assertFalse(first.calls.any { it.startsWith("resize") })
        holder.selectTab("1")
        until { first.calls.contains("resize 100 40") }
        holder.selectTab("2")
        delay(20)
        assertEquals(1, second.calls.count { it.startsWith("resize") })
    }

    @Test
    fun openTerminalInPassesInitialDirectoryPreservesOnRestartAndReportsTabLimit() = terminals {
        var limitHits = 0
        assertTrue(openTerminalTabIn(holder, connection, "server", "/var/log") { limitHits++ })
        until { holder.ready }
        assertTrue(holder.selected)
        assertEquals(listOf("/var/log"), connection.openedDirs)
        assertEquals(0, limitHits)

        holder.restartTab(connection, "server")
        until { holder.ready && connection.openedDirs.size == 2 }
        assertEquals(listOf("/var/log", "/var/log"), connection.openedDirs)

        repeat(MAX_TERMINAL_TABS - 1) { openTab() }
        holder.selected = false
        assertFalse(openTerminalTabIn(holder, connection, "server", "/etc") { limitHits++ })
        assertEquals(1, limitHits)
        assertFalse(holder.selected)
        assertEquals(MAX_TERMINAL_TABS, holder.tabs.size)
    }

    @Test
    fun titlesAreSanitizedTrimmedAndBounded() = terminals {
        val shell = openTab()
        shell.showTitle(" \u001bme@host: ~ ")
        until { holder.tabs.single().title.isNotEmpty() }
        assertEquals("me@host: ~", holder.tabs.single().title)
        shell.showTitle("  ")
        until { holder.tabs.single().title.isEmpty() }
        assertEquals("a".repeat(40), tabTitle("a".repeat(40)))
        assertEquals("é😀".repeat(19) + "é…", tabTitle("é😀".repeat(30)))
    }

    @Test
    fun selectionCopiesClearsOnInputAndEndsWhenOutputErasesIt() = terminals {
        platform.clipboard = "before"
        val shell = openTab()
        holder.copySelection()
        holder.extendSelection(TerminalCell(1, 1))
        assertEquals("Nothing is selected yet", "before", platform.clipboard)

        assertTrue(holder.startSelection(TerminalCell(3, 2)))
        holder.extendSelection(TerminalCell(9, 4))
        holder.selectLines(true)
        assertTrue(holder.selecting && holder.selectingLines)
        assertEquals(listOf("start 3 2 WORD", "update 9 4", "kind LINE"), shell.calls.filter { !it.startsWith("open") })
        holder.copySelection()
        assertEquals("word", platform.clipboard)
        assertFalse(holder.selecting)

        val inputs = listOf<() -> Unit>({ holder.text("x") }, { holder.key(TerminalKey.Enter) }, holder::paste)
        for (input in inputs) {
            holder.startSelection(TerminalCell(0, 0))
            assertFalse("A new selection starts with words", holder.selectingLines)
            input()
            assertFalse(holder.selecting)
            assertNull(shell.selection)
        }
        until { shell.calls.contains("paste word") }

        holder.startSelection(TerminalCell(0, 0))
        shell.output()
        delay(20)
        assertTrue(holder.selecting)
        shell.selection = null
        shell.output()
        until { !holder.selecting }

        val calls = shell.calls.size
        platform.clipboard = null
        holder.paste()
        delay(20)
        assertEquals("An empty clipboard sends nothing", calls, shell.calls.size)
    }

    @Test
    fun selectionBelongsToItsTab() = terminals {
        openTab()
        holder.startSelection(TerminalCell(0, 0))
        openTab()
        assertFalse(holder.selecting)
        holder.selectTab("1")
        assertTrue(holder.selecting)
    }
}
