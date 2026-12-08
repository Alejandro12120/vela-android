package io.github.alejandro12120.vela

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.transfers.LeaveTransfersDialog
import io.github.alejandro12120.vela.transfers.TransferPhase
import io.github.alejandro12120.vela.transfers.TransferRow
import io.github.alejandro12120.vela.transfers.TransferState
import io.github.alejandro12120.vela.ui.theme.VelaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TransferUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun keepTransferringDoesNotCancel() = leave(false)

    @Test
    fun cancellingTransfersConfirmsExplicitly() = leave(true)

    private fun leave(cancel: Boolean) {
        var cancelled = 0
        var kept = 0
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            VelaTheme {
                LeaveTransfersDialog({ cancelled++ }, { kept++ }, {})
            }
        }
        compose.onNodeWithText(context.getString(R.string.transfer_leave_title)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(if (cancel) R.string.transfer_cancel_all else R.string.transfer_keep))
            .performClick()
        compose.runOnIdle {
            assertEquals(if (cancel) 1 else 0, cancelled)
            assertEquals(if (cancel) 0 else 1, kept)
        }
    }

    @Test
    fun savingRowNamesTheItemAndLabelsCancellation() {
        var cancelled = 0
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            VelaTheme {
                TransferRow(TransferState("job", "Photos", TransferPhase.SAVING, 512, 1024)) { cancelled++ }
            }
        }
        compose.onNodeWithText("Photos").assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.transfer_saving)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.transfer_bytes, "512 B", "1.0 KiB")).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.transfer_cancel_name, "Photos")).performClick()
        compose.runOnIdle { assertEquals(1, cancelled) }
    }

    @Test
    fun uploadPlanningRowLabelsCancellationAsUpload() {
        var cancelled = 0
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        compose.setContent {
            VelaTheme {
                TransferRow(TransferState("job", "Photos", TransferPhase.PLANNING, upload = true)) { cancelled++ }
            }
        }
        compose.onNodeWithText(context.getString(R.string.transfer_planning)).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.upload_cancel_name, "Photos")).performClick()
        compose.runOnIdle { assertEquals(1, cancelled) }
    }
}
