package io.github.alejandro12120.vela

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.transfers.FailedTransferRow
import io.github.alejandro12120.vela.transfers.LeaveTransfersDialog
import io.github.alejandro12120.vela.transfers.RetryableTransfer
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

    @Test
    fun failedUploadRowEnablesRetryWhenConnectedAndInvokesCallbacks() {
        var retried = 0
        var dismissed = 0
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val failed = RetryableTransfer(
            id = "u1",
            name = "archive.tar",
            upload = true,
            message = "Could not upload “archive.tar”. Disconnected from the server.",
            serverId = "srv-1",
            requiresPicker = false,
        )
        compose.setContent {
            VelaTheme {
                FailedTransferRow(
                    state = failed,
                    retryEnabled = true,
                    onRetry = { retried++ },
                    onDismiss = { dismissed++ },
                )
            }
        }
        compose.onNodeWithText("archive.tar").assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.transfer_direction_upload)).assertIsDisplayed()
        compose.onNodeWithText(failed.message).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.retry)).assertIsEnabled().performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.upload_dismiss_name, "archive.tar"))
            .assertIsEnabled()
            .performClick()
        compose.runOnIdle {
            assertEquals(1, retried)
            assertEquals(1, dismissed)
        }
    }

    @Test
    fun failedDownloadRowDisablesRetryWhenDisconnectedButAllowsDismiss() {
        var retried = 0
        var dismissed = 0
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val failed = RetryableTransfer(
            id = "d1",
            name = "report.pdf",
            upload = false,
            message = "Download of “report.pdf” cancelled.",
            serverId = "srv-1",
            requiresPicker = true,
        )
        compose.setContent {
            VelaTheme {
                FailedTransferRow(
                    state = failed,
                    retryEnabled = false,
                    onRetry = { retried++ },
                    onDismiss = { dismissed++ },
                )
            }
        }
        compose.onNodeWithText("report.pdf").assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.transfer_direction_download)).assertIsDisplayed()
        compose.onNodeWithText(failed.message).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.retry)).assertIsNotEnabled()
        compose.onNodeWithContentDescription(context.getString(R.string.transfer_dismiss_name, "report.pdf"))
            .assertIsEnabled()
            .performClick()
        compose.runOnIdle {
            assertEquals(0, retried)
            assertEquals(1, dismissed)
        }
    }
}
