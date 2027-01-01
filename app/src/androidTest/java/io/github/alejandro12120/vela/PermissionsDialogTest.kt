package io.github.alejandro12120.vela

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.core.ChmodScope
import io.github.alejandro12120.vela.core.RemoteEntry
import io.github.alejandro12120.vela.servers.ModeChange
import io.github.alejandro12120.vela.servers.PermissionsDraft
import io.github.alejandro12120.vela.servers.PermissionsFields
import io.github.alejandro12120.vela.servers.RemoteAction
import io.github.alejandro12120.vela.servers.RemoteEntryRow
import io.github.alejandro12120.vela.servers.RemotePermissionsDialog
import io.github.alejandro12120.vela.ui.theme.VelaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PermissionsDialogTest {
    @get:Rule
    val compose = createComposeRule()

    private val applied = mutableListOf<Pair<ModeChange, ChmodScope>>()
    private var stops = 0
    private var dismissals = 0
    private var working by mutableStateOf(false)
    private var stopping by mutableStateOf(false)
    private var processed by mutableStateOf(0uL)
    private var error by mutableStateOf<Int?>(null)

    private fun string(id: Int, vararg args: Any) =
        InstrumentationRegistry.getInstrumentation().targetContext.getString(id, *args)

    private fun bit(role: Int, access: Int) =
        compose.onNodeWithContentDescription(string(R.string.permission_description, string(role), string(access)))

    // By label: a disabled text field has no SetText action to match.
    private fun octal() = compose.onNodeWithText(string(R.string.permissions_octal))
    private fun apply() = compose.onNodeWithText(string(R.string.apply))
    private fun cancel() = compose.onNodeWithText(string(R.string.cancel))
    private fun o(octal: String) = octal.toInt(8)

    private fun action(mode: String?, isDirectory: Boolean) =
        RemoteAction.Permissions("/", "item", "item", isDirectory, mode?.toInt(8), "alice", "staff")

    private fun show(mode: String?, isDirectory: Boolean = false) {
        val action = action(mode, isDirectory)
        compose.setContent {
            VelaTheme {
                RemotePermissionsDialog(
                    action = action,
                    working = working,
                    stopping = stopping,
                    processed = processed,
                    error = error,
                    onApply = { change, scope -> applied.add(change to scope) },
                    onStop = { stops++ },
                    onDismiss = { dismissals++ },
                )
            }
        }
    }

    @Test
    fun togglesAndOctalStayInSyncAndApplyOnlyTheIntendedBits() {
        show("100644")
        compose.onNodeWithText("Owner: alice · Group: staff").assertIsDisplayed()
        apply().assertIsNotEnabled()
        bit(R.string.permission_owner, R.string.permission_read).assertIsOn()
        bit(R.string.permission_group, R.string.permission_write).assertIsOff().performScrollTo().performClick()
        bit(R.string.permission_group, R.string.permission_write).assertIsOn()
        octal().assertTextContains("664")
        compose.onNodeWithText("rw-rw-r--").assertExists()
        apply().assertIsEnabled().performClick()

        octal().performScrollTo().performTextReplacement("75")
        compose.onNodeWithText(string(R.string.permissions_octal_invalid)).assertExists()
        apply().assertIsNotEnabled()
        octal().performTextReplacement("755")
        bit(R.string.permission_others, R.string.permission_execute).assertIsOn()
        compose.onNodeWithText("rwxr-xr-x").assertExists()
        apply().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(
                listOf(
                    ModeChange(o("020"), o("020")) to ChmodScope.SELECTED,
                    ModeChange(o("7777"), o("755")) to ChmodScope.SELECTED,
                ),
                applied,
            )
        }
    }

    @Test
    fun filesHideTheScopeAndSpecialPermissionsUntilAsked() {
        show("644")
        compose.onNodeWithText(string(R.string.permissions_scope)).assertDoesNotExist()
        compose.onNodeWithText(string(R.string.permissions_scope_selected)).assertDoesNotExist()
        val setuid = string(R.string.permission_setuid)
        compose.onNodeWithContentDescription(setuid).assertDoesNotExist()
        compose.onNodeWithText(string(R.string.show_special_permissions)).performScrollTo().performClick()
        compose.onNodeWithContentDescription(setuid).performScrollTo().assertIsOff().performClick()
        compose.onNodeWithContentDescription(setuid).assertIsOn()
        octal().assertTextContains("4644")
        compose.onNodeWithText("rwSr--r--").assertExists()
    }

    @Test
    fun foldersOfferEveryScopeAndShowSpecialPermissionsAlreadySet() {
        show("41777", isDirectory = true)
        compose.onNodeWithContentDescription(string(R.string.permission_sticky)).performScrollTo().assertIsOn()
        compose.onNodeWithText(string(R.string.permissions_scope_selected)).performScrollTo().assertIsSelected()
        listOf(R.string.permissions_scope_files, R.string.permissions_scope_folders, R.string.permissions_scope_everything)
            .forEach { compose.onNodeWithText(string(it)).performScrollTo().assertIsNotSelected().performClick() }
        compose.onNodeWithText(string(R.string.permissions_scope_everything)).assertIsSelected()
        compose.onNodeWithText(string(R.string.permissions_scope_selected)).assertIsNotSelected()
        bit(R.string.permission_others, R.string.permission_write).performScrollTo().performClick()
        apply().performClick()
        compose.runOnIdle {
            assertEquals(listOf(ModeChange(o("002"), 0) to ChmodScope.EVERYTHING), applied)
        }
    }

    @Test
    fun aRunningChangeLocksEditsShowsProgressAndCancelStopsIt() {
        show("755", isDirectory = true)
        bit(R.string.permission_group, R.string.permission_write).performScrollTo().performClick()
        compose.runOnIdle { working = true; processed = 12uL }
        compose.onNodeWithText("12 items processed").assertIsDisplayed()
        apply().assertIsNotEnabled()
        octal().assertIsNotEnabled()
        bit(R.string.permission_group, R.string.permission_write).assertIsNotEnabled()
        compose.onNodeWithText(string(R.string.permissions_scope_everything)).assertIsNotEnabled()
        cancel().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(1, stops)
            assertEquals(0, dismissals)
            stopping = true
        }
        compose.onNodeWithText(string(R.string.permissions_stopping)).assertIsDisplayed()
        cancel().assertIsNotEnabled()

        // A failure returns to the same edits, and Cancel closes the dialog again.
        compose.runOnIdle { working = false; error = R.string.remote_operation_failed }
        compose.onNodeWithText(string(R.string.remote_operation_failed)).assertIsDisplayed()
        octal().assertTextContains("775")
        apply().assertIsEnabled()
        cancel().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, dismissals) }
    }

    /** A dialog window ignores the test's density, so this uses its fields at the width a 360dp screen leaves. */
    @Test
    fun fieldsFitANarrowDialogAtDoubleFontSize() {
        val width = 264.dp
        val action = action("4755", isDirectory = true)
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                VelaTheme {
                    Column(Modifier.width(width).verticalScroll(rememberScrollState())) {
                        PermissionsFields(
                            action = action,
                            draft = PermissionsDraft(action.mode),
                            onDraft = {},
                            scope = ChmodScope.SELECTED,
                            onScope = {},
                            enabled = true,
                        )
                    }
                }
            }
        }
        val controls = listOf(R.string.permission_owner, R.string.permission_group, R.string.permission_others)
            .flatMap { role ->
                listOf(R.string.permission_read, R.string.permission_write, R.string.permission_execute).map { bit(role, it) }
            } + listOf(R.string.permission_setuid, R.string.permission_setgid, R.string.permission_sticky)
            .map { compose.onNodeWithContentDescription(string(it)) } +
            listOf(R.string.permissions_scope_selected, R.string.permissions_scope_everything,
                R.string.permissions_scope_files, R.string.permissions_scope_folders)
                .map { compose.onNodeWithText(string(it)) }
        controls.forEach { control ->
            control.performScrollTo().assertIsDisplayed()
            val bounds = control.getUnclippedBoundsInRoot()
            assertTrue("Wider than the dialog: $bounds", bounds.right <= width + 1.dp)
            assertTrue("Touch target too short: $bounds", bounds.bottom - bounds.top >= 47.dp)
        }
    }

    @Test
    fun rowsShowOwnershipAndOfferPermissionsExceptForLinks() {
        fun entry(name: String, isSymlink: Boolean) = RemoteEntry(
            name = name, displayName = name, isDir = true, isSymlink = isSymlink, size = null,
            modifiedEpochSecs = null, mode = "2775".toUInt(8), owner = "alice", group = "staff",
        )
        var opened = false
        compose.setContent {
            VelaTheme {
                Column {
                    listOf(entry("logs", false), entry("link", true)).forEach { entry ->
                        RemoteEntryRow(
                            entry = entry, enabled = true, onOpenFolder = {}, onOpenTerminalHere = {}, onDownload = {},
                            onMove = {}, onRename = {}, onPermissions = { opened = true }, onDelete = {},
                        )
                    }
                }
            }
        }
        compose.onNodeWithText("rwxrwsr-x · alice:staff", substring = true).assertIsDisplayed()
        val permissions = string(R.string.permissions)
        compose.onNodeWithContentDescription(string(R.string.remote_options, "logs")).performClick()
        compose.onNodeWithText(permissions).performClick()
        compose.runOnIdle { assertTrue(opened) }
        compose.onNodeWithContentDescription(string(R.string.remote_options, "link")).performClick()
        compose.onNodeWithText(string(R.string.rename_item)).assertIsDisplayed()
        compose.onNodeWithText(permissions).assertDoesNotExist()
    }
}
