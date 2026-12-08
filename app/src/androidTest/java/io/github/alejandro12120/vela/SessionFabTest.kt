package io.github.alejandro12120.vela

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.servers.SessionFab
import io.github.alejandro12120.vela.ui.theme.VelaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionFabTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun menuLabelsStateCallbacksClosingAndBackWorkOnBothApis() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val labels = listOf(R.string.upload_files, R.string.upload_folder, R.string.new_folder).map { context.getString(it) }
        val collapsed = SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, context.getString(R.string.session_menu_collapsed),
        )
        val expandedState = SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, context.getString(R.string.session_menu_expanded),
        )
        var expanded by mutableStateOf(false)
        val calls = mutableListOf<Int>()
        compose.setContent {
            VelaTheme {
                BackHandler(enabled = expanded) { expanded = false }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomEnd) {
                    SessionFab(
                        expanded, { expanded = it },
                        { calls.add(0) }, { calls.add(1) }, { calls.add(2) },
                    )
                }
            }
        }
        val menu = compose.onNodeWithContentDescription(context.getString(R.string.session_actions))
        for ((index, label) in labels.withIndex()) {
            menu.assertIsDisplayed().assert(collapsed).performClick()
            menu.assert(expandedState)
            labels.forEach { compose.onNodeWithText(it).assertIsDisplayed() }
            compose.onNodeWithText(label).performClick()
            menu.assert(collapsed)
            labels.forEach { compose.onNodeWithText(it).assertIsNotDisplayed() }
            compose.runOnIdle { assertEquals((0..index).toList(), calls) }
        }
        menu.performClick()
        menu.assert(expandedState)
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        menu.assert(collapsed)
        compose.runOnIdle { assertEquals(listOf(0, 1, 2), calls) }
    }
}
