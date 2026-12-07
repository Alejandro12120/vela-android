package io.github.alejandro12120.vela

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.servers.RemoteDeleteDialog
import io.github.alejandro12120.vela.ui.theme.VelaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteDeleteDialogTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun folderConfirmationNamesTheFolderAndConfirms() = answerDialog(true)

    @Test
    fun cancelIsInitiallyFocusedAndDoesNotConfirm() = answerDialog(false)

    private fun answerDialog(confirm: Boolean) {
        var confirmed = 0
        var cancelled = 0
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "Holiday photos"
        compose.setContent {
            VelaTheme {
                RemoteDeleteDialog(
                    name = name,
                    isDirectory = true,
                    working = false,
                    error = null,
                    onConfirm = { confirmed++ },
                    onDismiss = { cancelled++ },
                )
            }
        }
        compose.onNodeWithText(context.getString(R.string.delete_folder_title, name)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.delete_folder_body, name)).assertIsDisplayed()
        val deleteLabel = context.getString(R.string.delete_folder)
        val cancelLabel = context.getString(R.string.cancel)
        compose.onNodeWithText(deleteLabel).assertIsDisplayed()
        compose.onNodeWithText(cancelLabel).assertIsFocused()
        compose.onNodeWithText(if (confirm) deleteLabel else cancelLabel).performClick()
        compose.runOnIdle {
            assertEquals(if (confirm) 1 else 0, confirmed)
            assertEquals(if (confirm) 0 else 1, cancelled)
        }
    }
}
