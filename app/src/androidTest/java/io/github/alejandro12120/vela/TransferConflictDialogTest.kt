package io.github.alejandro12120.vela

import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.core.ConflictChoice
import io.github.alejandro12120.vela.core.ConflictItemKind
import io.github.alejandro12120.vela.core.TransferEvent
import io.github.alejandro12120.vela.transfers.TransferConflictDialog
import io.github.alejandro12120.vela.ui.theme.VelaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TransferConflictDialogTest {
    @get:Rule
    val compose = createComposeRule()

    private fun event(canOverwrite: Boolean, incomplete: Boolean = false) = TransferEvent.Conflict(
        name = "report.txt",
        existingKind = if (canOverwrite) ConflictItemKind.FILE else ConflictItemKind.DIRECTORY,
        existingSize = 1024uL,
        existingMtime = 1_700_000_000L,
        sourceKind = ConflictItemKind.FILE,
        sourceSize = 2048uL,
        sourceMtime = 1_700_000_100L,
        canOverwrite = canOverwrite,
        incomplete = incomplete,
    )

    @Test
    fun showsIncompleteNoteOnlyWhenExistingFileWasLeftIncomplete() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            VelaTheme {
                TransferConflictDialog(event(canOverwrite = true, incomplete = true), false, {}) { _, _ -> }
            }
        }
        compose.onNodeWithText(context.getString(R.string.upload_conflict_incomplete))
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun replaceIsHiddenForIncompatibleItemsAndBackDoesNotAnswer() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val answers = mutableListOf<Pair<ConflictChoice, Boolean>>()
        compose.setContent {
            VelaTheme {
                TransferConflictDialog(event(false), false, {}) { choice, all -> answers.add(choice to all) }
            }
        }
        compose.onNodeWithText(context.getString(R.string.upload_replace)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.upload_conflict_incomplete)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.upload_conflict_title, "report.txt")).assertIsDisplayed()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.onNodeWithText(context.getString(R.string.upload_conflict_title, "report.txt")).assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<Pair<ConflictChoice, Boolean>>(), answers) }
    }

    @Test
    fun everyActionPassesTheCheckboxValueAndTheWholeRowToggles() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var all by mutableStateOf(false)
        val answers = mutableListOf<Pair<ConflictChoice, Boolean>>()
        compose.setContent {
            VelaTheme {
                TransferConflictDialog(event(true), all, { all = it }) { choice, apply -> answers.add(choice to apply) }
            }
        }
        compose.onNodeWithText(context.getString(R.string.upload_existing)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.upload_size, "1.0 KiB")).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.upload_source)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.upload_size, "2.0 KiB")).performScrollTo().assertIsDisplayed()
        val checkbox = compose.onNodeWithText(context.getString(R.string.upload_apply_all))
        val actions = listOf(
            R.string.upload_keep_both to ConflictChoice.RENAME,
            R.string.upload_skip to ConflictChoice.SKIP,
            R.string.upload_replace to ConflictChoice.OVERWRITE,
            R.string.upload_cancel to ConflictChoice.CANCEL,
        )
        fun answer(label: Int) {
            val button = compose.onNodeWithText(context.getString(label))
            if (label == R.string.upload_skip || label == R.string.upload_replace) button.performScrollTo()
            button.assertIsDisplayed().performClick()
        }
        for ((label, choice) in actions) {
            checkbox.performScrollTo().assertIsOff()
            // Tap the far end of the row, outside the checkbox itself.
            checkbox.performTouchInput { click(Offset(width - 2f, height / 2f)) }
            checkbox.assertIsOn()
            answer(label)
            compose.runOnIdle { assertEquals(choice to true, answers.last()) }
            checkbox.performScrollTo().performClick().assertIsOff()
            answer(label)
            compose.runOnIdle { assertEquals(choice to false, answers.last()) }
        }
        compose.runOnIdle { assertEquals(8, answers.size) }
    }
}
