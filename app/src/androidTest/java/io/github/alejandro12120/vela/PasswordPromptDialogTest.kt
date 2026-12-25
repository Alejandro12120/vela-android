package io.github.alejandro12120.vela

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.servers.PasswordPromptDialog
import io.github.alejandro12120.vela.servers.SessionPasswordPrompt
import io.github.alejandro12120.vela.ui.theme.VelaTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PasswordPromptDialogTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun submitCompletesPromptWithEnteredPasswordAndClearsPending() {
        val prompt = SessionPasswordPrompt()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val result = CompletableDeferred<String?>()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            compose.setContent {
                VelaTheme { prompt.pending?.let { PasswordPromptDialog(it) } }
            }
            compose.runOnIdle {
                scope.launch {
                    result.complete(prompt.requestPassword("example.com", 2222u, "alice", retry = false))
                }
            }
            compose.waitUntil(timeoutMillis = 5_000) { prompt.pending != null }
            compose.onNodeWithText("alice@example.com:2222").assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.auth_password_note)).assertIsDisplayed()
            val connect = compose.onNodeWithText(context.getString(R.string.connect))
            connect.assertIsNotEnabled()
            compose.onNodeWithText(context.getString(R.string.server_password)).performTextInput("hunter2")
            connect.assertIsEnabled().performClick()
            compose.waitUntil(timeoutMillis = 5_000) { result.isCompleted }
            assertEquals("hunter2", runBlocking { result.await() })
            compose.runOnIdle { assertNull(prompt.pending) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun retryShowsErrorAndCancelCompletesWithNull() {
        val prompt = SessionPasswordPrompt()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val result = CompletableDeferred<String?>()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            compose.setContent {
                VelaTheme { prompt.pending?.let { PasswordPromptDialog(it) } }
            }
            compose.runOnIdle {
                scope.launch {
                    result.complete(prompt.requestPassword("::1", 22u, "bob", retry = true))
                }
            }
            compose.waitUntil(timeoutMillis = 5_000) { prompt.pending != null }
            compose.onNodeWithText("bob@[::1]:22").assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.password_prompt_retry)).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
            compose.waitUntil(timeoutMillis = 5_000) { result.isCompleted }
            assertNull(runBlocking { result.await() })
            compose.runOnIdle { assertNull(prompt.pending) }
        } finally {
            scope.cancel()
        }
    }
}
