package io.github.alejandro12120.vela.servers

import io.github.alejandro12120.vela.core.RemoteEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Expected values mirror the tests of `vela_core::permissions`. */
class PermissionsDraftTest {
    private fun o(octal: String) = octal.toInt(8)

    @Test
    fun rendersSymbolicModesWithSpecialBits() {
        mapOf(
            "755" to "rwxr-xr-x",
            "640" to "rw-r-----",
            "000" to "---------",
            "4755" to "rwsr-xr-x",
            "4644" to "rwSr--r--",
            "2775" to "rwxrwsr-x",
            "2764" to "rwxrwSr--",
            "1777" to "rwxrwxrwt",
            "1776" to "rwxrwxrwT",
            "7000" to "--S--S--T",
            "100644" to "rw-r--r--",
        ).forEach { (mode, symbolic) -> assertEquals(mode, symbolic, symbolicMode(o(mode))) }
    }

    @Test
    fun parsesOnlyThreeOrFourOctalDigits() {
        mapOf("755" to "755", " 644 " to "644", "0755" to "755", "2775" to "2775", "7777" to "7777")
            .forEach { (text, mode) -> assertEquals(text, o(mode), parseOctal(text)) }
        listOf("", "7", "75", "75a", "758", "12345", "-755", "+755", "0o755", "٧٥٥")
            .forEach { assertNull(it, parseOctal(it)) }
    }

    @Test
    fun formatsAFourthDigitOnlyForSpecialBits() {
        mapOf("100644" to "644", "7" to "007", "41777" to "1777", "4755" to "4755")
            .forEach { (mode, text) -> assertEquals(text, octalMode(o(mode))) }
    }

    @Test
    fun togglesChangeOnlyTheBitsTheUserTouched() {
        var draft = PermissionsDraft(o("644"))
        assertFalse(draft.canApply)
        assertEquals("644", draft.octal)
        draft = draft.toggle(o("020"))
        assertEquals(ModeChange(o("020"), o("020")), draft.change)
        assertEquals("664", draft.octal)
        assertEquals("rw-rw-r--", draft.symbolic)
        assertTrue(draft.canApply)
        draft = draft.toggle(o("400"))
        assertEquals(ModeChange(o("420"), o("020")), draft.change)
        assertEquals(o("264"), draft.mode)
        // Back at the initial value, a bit is no longer part of the change.
        draft = draft.toggle(o("400")).toggle(o("020"))
        assertEquals(ModeChange(), draft.change)
        assertFalse(draft.canApply)
        draft = draft.toggle(SETGID)
        assertEquals("2644", draft.octal)
        assertEquals("rw-r-Sr--", draft.symbolic)
        assertEquals(ModeChange(SETGID, SETGID), draft.change)
    }

    @Test
    fun aTypedModeMakesEveryBitExplicit() {
        var draft = PermissionsDraft(o("2755")).editOctal("755")
        assertEquals(ModeChange(ALL_MODE_BITS, o("755")), draft.change)
        assertEquals(false, draft.state(SETGID))
        // Even one equal to the starting mode, which matters inside folders.
        draft = PermissionsDraft(o("755")).editOctal("75").editOctal("755")
        assertEquals(ModeChange(ALL_MODE_BITS, o("755")), draft.change)
        assertTrue(draft.canApply)
        draft = draft.toggle(o("400")).toggle(o("400"))
        assertEquals(ModeChange(ALL_MODE_BITS, o("755")), draft.change)
    }

    @Test
    fun anInvalidOctalBlocksApplyUntilItIsFixedOrABitIsToggled() {
        val changed = PermissionsDraft(o("644")).toggle(o("100"))
        val invalid = changed.editOctal("78")
        assertTrue(invalid.octalInvalid)
        assertFalse(invalid.canApply)
        assertEquals("78", invalid.octal)
        assertEquals(changed.change, invalid.change)
        assertTrue(changed.editOctal("").octalInvalid)
        assertFalse(invalid.editOctal("600").octalInvalid)
        val toggled = invalid.toggle(o("010"))
        assertFalse(toggled.octalInvalid)
        assertEquals("754", toggled.octal)
    }

    @Test
    fun anUnreportedModeStaysUnknownExceptForTouchedBits() {
        var draft = PermissionsDraft(null)
        assertEquals("", draft.octal)
        assertEquals("?????????", draft.symbolic)
        assertNull(draft.mode)
        assertFalse(draft.canApply)
        draft = draft.toggle(o("100"))
        assertEquals(ModeChange(o("100"), o("100")), draft.change)
        assertEquals("", draft.octal)
        assertTrue(draft.canApply)
        draft = draft.toggle(o("100"))
        assertEquals(ModeChange(o("100"), 0), draft.change)
        draft = draft.toggle(o("100"))
        assertNull(draft.state(o("100")))
        assertEquals(ModeChange(), draft.change)
        assertFalse(draft.editOctal("7").editOctal("").octalInvalid)
        draft = draft.editOctal("640")
        assertEquals(o("640"), draft.mode)
        assertEquals(true, draft.toggle(o("100")).toggle(o("100")).toggle(o("100")).state(o("100")))
    }

    @Test
    fun rowsShowPermissionsAndWhicheverOwnersAreKnown() {
        fun entry(mode: String?, owner: String?, group: String?, isSymlink: Boolean = false) = RemoteEntry(
            name = "a", displayName = "a", isDir = false, isSymlink = isSymlink, size = 1uL,
            modifiedEpochSecs = null, mode = mode?.toUInt(8), owner = owner, group = group,
        )
        assertEquals("rwxr-xr-x · alice:staff", entryMetadata(entry("100755", "alice", "staff")))
        assertEquals("rwxrwxrwt · root", entryMetadata(entry("41777", "root", null)))
        assertEquals(":staff", entryMetadata(entry(null, null, "staff")))
        assertEquals("rw-------", entryMetadata(entry("600", null, null)))
        assertNull(entryMetadata(entry(null, null, null)))
        // A link's own mode is always 777 and means nothing.
        assertEquals("alice:staff", entryMetadata(entry("120777", "alice", "staff", isSymlink = true)))
    }
}
