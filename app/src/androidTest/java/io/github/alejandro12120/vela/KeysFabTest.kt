package io.github.alejandro12120.vela

import android.os.Build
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
import io.github.alejandro12120.vela.keys.KeysFab
import io.github.alejandro12120.vela.ui.theme.VelaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeysFabTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun fabOffersSupportedKeyActions() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val canImport = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val generateLabel = context.getString(R.string.generate_key)
        val importLabel = context.getString(R.string.import_key)
        val menuLabel = context.getString(R.string.add_key)
        val collapsed = SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription,
            context.getString(R.string.key_menu_collapsed),
        )
        var expanded by mutableStateOf(false)
        var generateCalls = 0
        var importCalls = 0
        compose.setContent {
            VelaTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomEnd) {
                    KeysFab(
                        canImport = canImport,
                        expanded = expanded,
                        onExpandedChange = { expanded = it },
                        onGenerate = { generateCalls++ },
                        onImport = { importCalls++ },
                    )
                }
            }
        }

        if (canImport) {
            val menu = compose.onNodeWithContentDescription(menuLabel)
            menu.assertIsDisplayed().assert(collapsed).performClick()
            menu.assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    context.getString(R.string.key_menu_expanded),
                ),
            )
            compose.onNodeWithText(generateLabel).assertIsDisplayed()
            compose.onNodeWithText(importLabel).assertIsDisplayed()
            compose.onNodeWithText(generateLabel).performClick()
            menu.assert(collapsed)
            compose.onNodeWithText(generateLabel).assertIsNotDisplayed()
            compose.onNodeWithText(importLabel).assertIsNotDisplayed()
            compose.runOnIdle {
                assertEquals(1, generateCalls)
                assertEquals(0, importCalls)
            }
            menu.performClick()
            compose.onNodeWithText(importLabel).assertIsDisplayed().performClick()
            menu.assert(collapsed)
            compose.onNodeWithText(generateLabel).assertIsNotDisplayed()
            compose.onNodeWithText(importLabel).assertIsNotDisplayed()
        } else {
            compose.onNodeWithContentDescription(menuLabel).assertDoesNotExist()
            compose.onNodeWithText(importLabel).assertDoesNotExist()
            compose.onNodeWithContentDescription(generateLabel).assertIsDisplayed().performClick()
        }
        compose.runOnIdle {
            assertEquals(1, generateCalls)
            assertEquals(if (canImport) 1 else 0, importCalls)
            assertEquals(false, expanded)
        }
    }
}
