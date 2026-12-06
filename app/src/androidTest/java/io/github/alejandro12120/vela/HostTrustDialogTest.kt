package io.github.alejandro12120.vela

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.servers.HostTrustDialog
import io.github.alejandro12120.vela.servers.HostTrustPrompt
import io.github.alejandro12120.vela.ui.theme.VelaTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HostTrustDialogTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun trustCompletesTheActualPromptWithTrue() = answerPrompt(true)

    @Test
    fun cancelCompletesTheActualPromptWithFalse() = answerPrompt(false)

    private fun answerPrompt(accept: Boolean) {
        val prompt = HostTrustPrompt()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val result = CompletableDeferred<Boolean>()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fingerprint = "SHA256:0123456789abcdefghijklmnopqrstuvwxyzABCDEFG"
        try {
            compose.setContent {
                VelaTheme { prompt.pending?.let { HostTrustDialog(it) } }
            }
            compose.runOnIdle {
                scope.launch {
                    result.complete(prompt.trustNewHost("example.com", 2222u, "ssh-ed25519", fingerprint))
                }
            }
            compose.waitUntil(timeoutMillis = 5_000) { prompt.pending != null }
            compose.onNodeWithText(fingerprint).assertIsDisplayed()
            compose.onNodeWithText("example.com:2222").assertIsDisplayed()
            val action = context.getString(if (accept) R.string.trust_and_connect else R.string.cancel)
            compose.onNodeWithText(action).performClick()
            compose.waitUntil(timeoutMillis = 5_000) { result.isCompleted }
            assertEquals(accept, runBlocking { result.await() })
            compose.runOnIdle { assertEquals(null, prompt.pending) }
        } finally {
            scope.cancel()
        }
    }
}
