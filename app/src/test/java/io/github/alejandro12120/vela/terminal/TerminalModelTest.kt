package io.github.alejandro12120.vela.terminal

import android.view.KeyEvent
import io.github.alejandro12120.vela.core.TerminalKey
import io.github.alejandro12120.vela.core.TerminalRow
import io.github.alejandro12120.vela.core.TerminalRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalModelTest {
    @Test
    fun extraKeysMapToNativeKeysAndModifiersReleaseOnceWithoutLeavingFunctionMode() {
        val expected = mapOf(ExtraKey.ESC to TerminalKey.Escape, ExtraKey.TAB to TerminalKey.Tab,
            ExtraKey.HOME to TerminalKey.Home, ExtraKey.END to TerminalKey.End,
            ExtraKey.UP to TerminalKey.Up, ExtraKey.DOWN to TerminalKey.Down,
            ExtraKey.LEFT to TerminalKey.Left, ExtraKey.RIGHT to TerminalKey.Right,
            ExtraKey.PGUP to TerminalKey.PageUp, ExtraKey.PGDN to TerminalKey.PageDown,
            ExtraKey.SLASH to TerminalKey.Text("/"), ExtraKey.PIPE to TerminalKey.Text("|"), ExtraKey.MINUS to TerminalKey.Text("-"))
        expected.forEach { (key, native) -> assertEquals(native, key.terminalKey()) }
        for (number in 1..12) assertEquals(TerminalKey.Function(number.toUByte()), ExtraKey.entries[ExtraKey.F1.ordinal + number - 1].terminalKey())
        val both = StickyModifiers().toggle(ExtraKey.CTRL).toggle(ExtraKey.ALT).toggle(ExtraKey.FN)
        assertTrue(both.native().control)
        assertTrue(both.native().alt)
        assertTrue(both.native(shift = true).shift)
        val consumed = both.consumed()
        assertFalse(consumed.control)
        assertFalse(consumed.alt)
        assertTrue(consumed.functions)
        assertTrue(consumed.native(hardwareControl = true, hardwareAlt = true).control)
        assertEquals(StickyModifiers(functions = true), both.toggle(ExtraKey.CTRL).toggle(ExtraKey.ALT))
    }

    @Test
    fun functionRowsRetainNineColumnsAndKeyboardPositionAndAllTwelveFunctions() {
        val normal = extraRows(false)
        val function = extraRows(true)
        for (rows in listOf(normal, function)) {
            assertEquals(listOf(9, 9), rows.map { it.size })
            assertEquals(ExtraKey.KEYBOARD, rows[1][8])
            assertEquals(ExtraKey.FN, rows[0][8])
        }
        assertEquals((1..12).map { "F$it" }, function.flatten().filter { it in ExtraKey.F1..ExtraKey.F12 }.map { it.label })
        assertEquals(normal, extraRows(StickyModifiers(functions = true).toggle(ExtraKey.FN).functions))
    }

    @Test
    fun metricsSubtractInsetsFloorCountsAndRespectNativePixelBounds() {
        assertEquals(TerminalSize(88, 30, 5, 10), terminalSize(451, 340, 11, 40, 5f, 10f))
        assertEquals(TerminalSize(2, 1, 1, 1), terminalSize(0, 0, 30, 20, 0f, 0f))
        val bounded = terminalSize(1_000_000, 1_000_000, 0, 0, 100f, 200f)
        assertTrue(bounded.columns * bounded.cellWidth <= 65535)
        assertTrue(bounded.rows * bounded.cellHeight <= 65535)
        assertEquals(82, terminalSize(411, 100, 0, 0, 5f, 10f).columns)
        assertEquals(8, terminalSize(100, 100, 0, 0, 12.5f, 10f).columns)
    }

    @Test
    fun zoomClampsFiniteValuesAndRecoversCorruptPreferences() {
        assertEquals(6f, clampZoom(1f), 0f)
        assertEquals(32f, clampZoom(100f), 0f)
        assertEquals(12.5f, clampZoom(12.5f), 0f)
        assertEquals(8f, clampZoom(Float.NaN), 0f)
        assertEquals(8f, clampZoom(Float.POSITIVE_INFINITY), 0f)
    }

    @Test
    fun sparseMergeKeepsUnchangedRowsDecodesUtf8ByteRangesAndResetsDimensions() {
        val cache = TerminalRows()
        val first = TerminalRow(0u, "ñ界", listOf(
            TerminalRun(0u, 1u, 0u, 2u, 1u, 2u, 3u, 0u, false),
            TerminalRun(1u, 2u, 2u, 5u, 1u, 2u, 3u, 0x20u, false),
        ))
        cache.merge(true, 3, 2, listOf(first, TerminalRow(1u, "old", emptyList())))
        assertEquals(listOf("ñ", "界"), cache.rows[0]?.texts)
        val retained = cache.rows[0]
        val replaced = cache.rows[1]
        cache.merge(false, 3, 2, listOf(TerminalRow(1u, "new", emptyList())))
        assertSame(retained, cache.rows[0])
        assertNotSame(replaced, cache.rows[1])
        cache.merge(false, 3, 2, emptyList())
        assertSame(retained, cache.rows[0])
        cache.merge(true, 4, 1, emptyList())
        assertEquals(1, cache.rows.size)
        assertNull(cache.rows[0])
        cache.merge(false, 5, 3, emptyList())
        assertEquals(3, cache.rows.size)
        assertTrue(cache.rows.all { it == null })
    }

    @Test
    fun touchesMapToTheNearestVisibleCell() {
        fun cell(x: Float, y: Float) = terminalCell(x, y, 10, 20, 5f, 10f, 80, 24)
        assertEquals(TerminalCell(0, 0), cell(10f, 20f))
        assertEquals(TerminalCell(1, 0), cell(15f, 29.9f))
        assertEquals(TerminalCell(3, 2), cell(29.9f, 40f))
        assertEquals(TerminalCell(0, 0), cell(-50f, 0f))
        assertEquals(TerminalCell(79, 23), cell(9_999f, 9_999f))
        assertEquals(TerminalCell(0, 0), terminalCell(50f, 50f, 0, 0, 0f, 0f, 0, 0))
    }

    @Test
    fun clipboardShortcutsNeedControlAndShiftSoControlCStillInterrupts() {
        val c = KeyEvent.KEYCODE_C
        val v = KeyEvent.KEYCODE_V
        assertEquals(ClipboardShortcut.COPY, clipboardShortcut(c, control = true, shift = true, alt = false))
        assertEquals(ClipboardShortcut.PASTE, clipboardShortcut(v, control = true, shift = true, alt = false))
        assertNull(clipboardShortcut(c, control = true, shift = false, alt = false))
        assertNull(clipboardShortcut(v, control = false, shift = true, alt = false))
        assertNull(clipboardShortcut(c, control = true, shift = true, alt = true))
        assertNull(clipboardShortcut(KeyEvent.KEYCODE_X, control = true, shift = true, alt = false))
    }

    @Test
    fun cacheReportsVisibleSelection() {
        val cache = TerminalRows()
        fun row(selected: Boolean) = TerminalRow(0u, "a", listOf(TerminalRun(0u, 1u, 0u, 1u, 1u, 2u, 3u, 0u, selected)))
        assertFalse(cache.hasSelection())
        cache.merge(true, 1, 2, listOf(row(true)))
        assertTrue(cache.hasSelection())
        cache.merge(false, 1, 2, listOf(row(false)))
        assertFalse(cache.hasSelection())
    }
}
