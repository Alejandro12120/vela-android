package io.github.alejandro12120.vela

import android.app.Application
import android.graphics.Paint
import android.graphics.Typeface
import android.util.TypedValue
import androidx.compose.foundation.layout.size
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.core.TerminalRow
import io.github.alejandro12120.vela.core.TerminalRun
import io.github.alejandro12120.vela.terminal.TerminalHolder
import io.github.alejandro12120.vela.terminal.TerminalSurface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.ceil

@RunWith(AndroidJUnit4::class)
class TerminalRenderingTest {
    @get:Rule val compose = createComposeRule()

    @Test fun glyphsSurviveLaterBlankRowsInDynamicDarkScheme() = checkRendering(true)
    @Test fun glyphsSurviveLaterBlankRowsInDynamicLightScheme() = checkRendering(false)

    private fun checkRendering(dark: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val holder = TerminalHolder(context.applicationContext as Application, scope, {})
        lateinit var surface: TerminalSurface
        var foreground = 0
        var background = 0
        compose.setContent {
            val scheme = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            foreground = scheme.onSurface.toArgb()
            background = scheme.surface.toArgb()
            AndroidView(
                factory = { TerminalSurface(it, holder).also { view -> surface = view } },
                modifier = Modifier.size(280.dp, 200.dp).testTag("terminal-pixels"),
                update = { it.configure(18f, foreground, background, 9, 11, 7) },
            )
        }
        try {
            compose.runOnIdle {
                assertTrue("Exercise the device's hardware display-list path", surface.isHardwareAccelerated)
                val fg = (foreground and 0xffffff).toUInt()
                val bg = (background and 0xffffff).toUInt()
                fun row(index: UInt, flags: UInt, text: String = "Prompt ñ"): TerminalRow {
                    val padded = text.padEnd(12)
                    return TerminalRow(index, padded, listOf(TerminalRun(
                        0u, 12u, 0u, padded.toByteArray(Charsets.UTF_8).size.toUInt(), fg, bg, fg, flags, false,
                    )))
                }
                holder.cache.merge(true, 12, 5, listOf(
                    row(0u, 0u), row(1u, 0x86u), row(2u, 1u), row(3u, 0x100u), row(4u, 0u, ""),
                ))
                // Use the same main-thread listener path as native output, with no SSH dependency.
                holder.listeners.toList().forEach { it() }
            }
            assertPixels(foreground, background, 18f)
            // Rebuild display lists after zoom/theme configuration, without any further shell output.
            compose.runOnIdle { surface.configure(20f, foreground, background, 9, 11, 7) }
            assertPixels(foreground, background, 20f)
        } finally {
            scope.cancel()
        }
    }

    private fun assertPixels(foreground: Int, background: Int, fontSp: Float) {
        // Compose 1.13.1 captures the real Window via PixelCopy, rather than software View.draw().
        val bitmap = compose.onNodeWithTag("terminal-pixels").captureToImage().asAndroidBitmap()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val paint = Paint().apply {
            typeface = Typeface.MONOSPACE
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSp, context.resources.displayMetrics)
        }
        val cellHeight = ceil(paint.fontMetrics.descent - paint.fontMetrics.ascent + paint.fontMetrics.leading).toInt()
        val right = 9 + (paint.measureText("M") * 10).toInt()
        for (row in 0..4) {
            val rowBackground = if (row == 2) foreground else background
            var glyphPixels = 0
            for (y in 11 + row * cellHeight until 11 + (row + 1) * cellHeight) {
                for (x in 9 until right) if (bitmap.getPixel(x, y) != rowBackground) glyphPixels++
            }
            if (row < 3) assertTrue("Row $row must retain visible glyphs after later blank rows", glyphPixels > 10)
            else assertEquals("Hidden and blank rows must contain only background pixels", 0, glyphPixels)
        }
    }
}
