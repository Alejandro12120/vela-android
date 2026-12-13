package io.github.alejandro12120.vela

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.servers.SessionNavigation
import io.github.alejandro12120.vela.servers.terminalExitNotice
import io.github.alejandro12120.vela.terminal.ExtraKey
import io.github.alejandro12120.vela.terminal.ExtraKeysBar
import io.github.alejandro12120.vela.terminal.StickyModifiers
import io.github.alejandro12120.vela.terminal.TerminalHolder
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
        lateinit var holder: TerminalHolder
        var notice: UInt? = null
        compose.runOnIdle {
            holder = TerminalHolder(context.applicationContext as Application, scope, {}) { notice = terminalExitNotice(it) }
            holder.selected = true
        }
        compose.setContent {
            VelaTheme { SessionNavigation(holder.selected) { holder.selected = it } }
        }
        val files = compose.onNodeWithText(context.getString(R.string.files_title))
        val shell = compose.onNodeWithText(context.getString(R.string.terminal_title))
        for (status in listOf(null, 0u, 7u)) {
            shell.performClick().assertIsSelected()
            compose.runOnIdle { holder.channelClosed(true, status) }
            files.assertIsSelected()
            compose.runOnIdle {
                assertFalse(holder.closed) // A subsequent TerminalScreen can open a fresh shell.
                assertEquals(status?.takeIf { it != 0u }, notice)
                notice = null
            }
        }
        shell.performClick()
        compose.runOnIdle { holder.channelClosed(false, 7u) }
        shell.assertIsSelected()
        compose.runOnIdle {
            assertTrue(holder.closed)
            assertNull(notice) // Transport loss is never reported as a shell exit.
            holder.serviceStartFailed()
            assertTrue(holder.failed)
        }
        shell.assertIsSelected()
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
