package io.github.alejandro12120.vela

import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.servers.SessionNavigation
import io.github.alejandro12120.vela.servers.terminalExitNotice
import io.github.alejandro12120.vela.terminal.ExtraKey
import io.github.alejandro12120.vela.terminal.ExtraKeysBar
import io.github.alejandro12120.vela.terminal.FakeConnection
import io.github.alejandro12120.vela.terminal.FakePlatform
import io.github.alejandro12120.vela.terminal.MAX_TERMINAL_TABS
import io.github.alejandro12120.vela.terminal.StickyModifiers
import io.github.alejandro12120.vela.terminal.TerminalCell
import io.github.alejandro12120.vela.terminal.TerminalHardwareInput
import io.github.alejandro12120.vela.terminal.TerminalHolder
import io.github.alejandro12120.vela.terminal.TerminalSelectionBar
import io.github.alejandro12120.vela.terminal.terminalInputConnection
import io.github.alejandro12120.vela.terminal.TerminalSurface
import io.github.alejandro12120.vela.terminal.TerminalTabStrip
import io.github.alejandro12120.vela.ui.theme.VelaTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TerminalUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun extraKeysExposeLabelsCheckedStateFunctionSwapAndCallbacks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var modifiers by mutableStateOf(StickyModifiers())
        var keyboardVisible by mutableStateOf(true)
        val keys = mutableListOf<ExtraKey>()
        var keyboardCalls = 0
        compose.setContent {
            VelaTheme {
                ExtraKeysBar(modifiers, keyboardVisible, { key ->
                    if (key == ExtraKey.CTRL || key == ExtraKey.ALT || key == ExtraKey.FN) modifiers = modifiers.toggle(key)
                    else { keys.add(key); modifiers = modifiers.consumed() }
                }) { keyboardCalls++; keyboardVisible = !keyboardVisible }
            }
        }
        for (label in listOf("Escape", "Slash", "Vertical bar", "Minus", "Home", "Up", "End", "Page up", "Tab", "Left", "Down", "Right", "Page down")) {
            compose.onNodeWithContentDescription(label).assertIsDisplayed()
        }
        val control = compose.onNodeWithContentDescription("Control")
        val alt = compose.onNodeWithContentDescription("Alt")
        val on = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.terminal_key_on))
        val off = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.terminal_key_off))
        control.assertIsOff().assert(off).performClick()
        control.assertIsOn().assert(on)
        alt.performClick().assertIsOn().assert(on)
        compose.onNodeWithContentDescription("Escape").performClick()
        control.assertIsOff().assert(off)
        alt.assertIsOff().assert(off)
        compose.onNodeWithContentDescription("Function keys").performClick().assertIsOn().assert(on)
        for (number in 1..12) compose.onNodeWithContentDescription("F$number").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Escape").assertIsNotDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.hide_keyboard)).performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.show_keyboard)).assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Function keys").performClick().assertIsOff()
        compose.onNodeWithContentDescription("Escape").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(ExtraKey.ESC) + ExtraKey.entries.filter { it in ExtraKey.F1..ExtraKey.F12 }, keys)
            assertEquals(2, keyboardCalls)
        }
    }

    @Test
    fun arrowSymbolsKeepFixedTerminalDirectionsInRtl() {
        val keys = mutableListOf<ExtraKey>()
        compose.setContent {
            VelaTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    ExtraKeysBar(StickyModifiers(), false, keys::add) {}
                }
            }
        }
        for (label in listOf("Up", "Down", "Left", "Right")) {
            compose.onNodeWithContentDescription(label).assertIsDisplayed().performClick()
        }
        compose.runOnIdle { assertEquals(listOf(ExtraKey.UP, ExtraKey.DOWN, ExtraKey.LEFT, ExtraKey.RIGHT), keys) }
    }

    @Test
    fun shellClosureReturnsToFilesAndAllowsAnotherTerminalVisitButFailuresStaySelected() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val connection = FakeConnection()
        var notice: UInt? = null
        val holder = TerminalHolder(FakePlatform(), scope, {}) { notice = terminalExitNotice(it) }
        compose.setContent {
            VelaTheme { SessionNavigation(holder.selected) { holder.selected = it } }
        }
        val files = compose.onNodeWithText(context.getString(R.string.files_title))
        val shell = compose.onNodeWithText(context.getString(R.string.terminal_title))
        fun visit() {
            shell.performClick().assertIsSelected()
            compose.runOnIdle { holder.open(connection, "server") }
            compose.waitUntil(5_000) { holder.ready }
        }
        for (status in listOf(null, 0u, 7u)) {
            visit()
            compose.runOnIdle { connection.terminals.last().exit(status) }
            compose.waitUntil(5_000) { !holder.selected }
            files.assertIsSelected()
            compose.runOnIdle {
                assertFalse(holder.closed) // A subsequent TerminalScreen can open a fresh shell.
                assertEquals(status?.takeIf { it != 0u }, notice)
                notice = null
            }
        }
        visit()
        compose.runOnIdle { connection.connected = false; connection.terminals.last().exit(7u) }
        compose.waitUntil(5_000) { holder.closed }
        shell.assertIsSelected()
        compose.runOnIdle { assertNull(notice) } // Transport loss is never reported as a shell exit.
        compose.runOnIdle { connection.connected = true; holder.restartTab(connection, "server") }
        compose.waitUntil(5_000) { holder.ready }
        compose.runOnIdle {
            holder.serviceStartFailed()
            assertTrue(holder.failed)
        }
        shell.assertIsSelected()
        scope.cancel()
    }

    @Test
    fun tabStripSwitchesAddsClosesAndPastes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val connection = FakeConnection()
        val platform = FakePlatform().apply { clipboard = "text" }
        val holder = TerminalHolder(platform, scope, {})
        var canPaste by mutableStateOf(false)
        compose.setContent {
            VelaTheme {
                TerminalTabStrip(holder.tabs, holder.activeTabId, holder.canAddTab, canPaste, holder::selectTab, holder::closeTab,
                    { holder.openNewTab(connection, "server") }, holder::paste)
            }
        }
        fun tab(number: Int) = context.getString(R.string.terminal_tab_title, number)
        val add = compose.onNodeWithContentDescription(context.getString(R.string.new_terminal))
        val paste = compose.onNodeWithContentDescription(context.getString(R.string.paste))
        for (number in 1..2) {
            add.performClick()
            compose.waitUntil(5_000) { holder.ready && holder.tabs.size == number }
        }
        val isTab = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
        // Scroll back into view on narrow screens and tap the label side so the click misses the trailing 48dp Close button.
        compose.onNodeWithText(tab(1)).assert(isTab).assertIsNotSelected()
            .performScrollTo().performTouchInput { click(Offset(width / 4f, center.y)) }.assertIsSelected()
        compose.onNodeWithText(tab(2)).assertIsNotSelected()
        paste.assertIsNotEnabled()
        compose.runOnIdle { canPaste = true }
        paste.assertIsEnabled().performClick()
        compose.waitUntil(5_000) { connection.terminals[0].calls.contains("paste text") }
        compose.onNodeWithContentDescription(context.getString(R.string.close_terminal, tab(1)))
            .assertTouchHeightIsEqualTo(48.dp).assertTouchWidthIsEqualTo(48.dp).performClick()
        compose.onNodeWithText(tab(1)).assertDoesNotExist()
        compose.onNodeWithText(tab(2)).assertIsSelected()
        compose.runOnIdle { connection.terminals[1].showTitle("me@host") }
        compose.waitUntil(5_000) { holder.tabs.single().title == "me@host" }
        compose.onNodeWithText("me@host").assertIsSelected()
        repeat(MAX_TERMINAL_TABS - 1) { compose.runOnIdle { holder.openNewTab(connection, "server") } }
        add.assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText(tab(MAX_TERMINAL_TABS + 1)).assertIsDisplayed() // The new tab scrolls into view.
        compose.runOnIdle { holder.reset() }
        scope.cancel()
    }

    @Test
    fun selectionBarTogglesLinesCopiesPastesAndClears() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var lines by mutableStateOf(false)
        var canPaste by mutableStateOf(true)
        val calls = mutableListOf<String>()
        compose.setContent {
            VelaTheme {
                TerminalSelectionBar(lines, canPaste, { lines = it }, { calls.add("copy") }, { calls.add("paste") }, { calls.add("clear") })
            }
        }
        val paste = compose.onNodeWithContentDescription(context.getString(R.string.paste))
        compose.onNodeWithText(context.getString(R.string.select_lines)).assertIsNotSelected().performClick().assertIsSelected()
        compose.onNodeWithContentDescription(context.getString(R.string.copy)).performClick()
        paste.performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.clear_selection)).performClick()
        compose.runOnIdle { assertEquals(listOf("copy", "paste", "clear"), calls); canPaste = false }
        paste.assertDoesNotExist()
    }

    @Test
    fun longPressAndDragSelectThenTapClearsAndHardwareShortcutsUseTheClipboard() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val connection = FakeConnection()
        val platform = FakePlatform()
        val holder = TerminalHolder(platform, scope, {})
        compose.setContent {
            AndroidView(factory = { TerminalSurface(it, holder) }, modifier = Modifier.size(240.dp).testTag("surface"),
                update = { it.configure(16f, 0, 0, 0, 0, 0, 0, 0) })
        }
        compose.runOnIdle { holder.open(connection, "server") }
        compose.waitUntil(5_000) { holder.ready }
        val shell = connection.terminals.single()
        val surface = compose.onNodeWithTag("surface")
        surface.performTouchInput { down(Offset(1f, 1f)); advanceEventTime(1_000) }
        compose.waitUntil(5_000) { holder.selecting }
        surface.performTouchInput { moveTo(center); up() }
        compose.runOnIdle {
            assertEquals("start 0 0 WORD", shell.calls.first { it.startsWith("start") })
            assertTrue(shell.calls.any { it.startsWith("update") })
            assertTrue(holder.selecting)
        }
        surface.performTouchInput { click() }
        compose.waitUntil(5_000) { !holder.selecting }

        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON
        val hardware = TerminalHardwareInput(holder)
        fun press(code: Int) = hardware.event(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta))
        compose.runOnIdle {
            holder.startSelection(TerminalCell(0, 0))
            assertTrue(press(KeyEvent.KEYCODE_C))
            assertEquals("word", platform.clipboard)
            assertFalse(holder.selecting)
            assertTrue(press(KeyEvent.KEYCODE_V))
        }
        compose.waitUntil(5_000) { shell.calls.contains("paste word") }
        assertFalse("Shortcuts never reach the shell as keys", shell.calls.contains("key"))
        compose.runOnIdle { holder.reset() }
        scope.cancel()
    }

    @Test
    fun inputConnectionHandlesImeClipboardPasteCopyAndMultilineCommit() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val connection = FakeConnection()
        val platform = FakePlatform().apply { clipboard = "from-ime" }
        val holder = TerminalHolder(platform, scope, {})
        compose.runOnIdle { holder.open(connection, "server", "/srv/app") }
        compose.waitUntil(5_000) { holder.ready }
        val shell = connection.terminals.single()
        assertEquals("/srv/app", connection.openedDirs.single())
        val input = terminalInputConnection(View(context), holder, EditorInfo())
        compose.runOnIdle {
            assertTrue(input.performContextMenuAction(android.R.id.paste))
            assertTrue(input.performContextMenuAction(android.R.id.pasteAsPlainText))
            assertTrue(input.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PASTE)))
            assertTrue(input.commitText("first\nsecond", 1))
            assertTrue(input.commitText("echo ok", 1))
            holder.startSelection(TerminalCell(0, 0))
            assertTrue(input.performContextMenuAction(android.R.id.copy))
        }
        compose.waitUntil(5_000) {
            shell.calls.count { it == "paste from-ime" } == 3 &&
                shell.calls.contains("paste first\nsecond") &&
                shell.calls.contains("write echo ok")
        }
        compose.runOnIdle {
            assertEquals("word", platform.clipboard)
            holder.reset()
        }
        scope.cancel()
    }

    @Test
    fun navigationSelectsFilesAndTerminal() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var terminal by mutableStateOf(false)
        val selections = mutableListOf<Boolean>()
        compose.setContent {
            VelaTheme { SessionNavigation(terminal) { terminal = it; selections.add(it) } }
        }
        val files = compose.onNodeWithText(context.getString(R.string.files_title))
        val shell = compose.onNodeWithText(context.getString(R.string.terminal_title))
        files.assertIsSelected()
        shell.assertIsNotSelected().performClick().assertIsSelected()
        files.assertIsNotSelected().performClick().assertIsSelected()
        compose.runOnIdle { assertEquals(listOf(true, false), selections) }
    }
}
