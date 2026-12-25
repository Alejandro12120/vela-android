package io.github.alejandro12120.vela

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.alejandro12120.vela.core.RemoteEntry
import io.github.alejandro12120.vela.servers.MoveBanner
import io.github.alejandro12120.vela.servers.PendingMove
import io.github.alejandro12120.vela.servers.RemoteEntryRow
import io.github.alejandro12120.vela.ui.theme.VelaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionMoveAndTerminalUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun moveBannerEnablesAndDisablesMoveHereAndHandlesCancelAndErrors() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val move = PendingMove(
            sourcePath = "/a/foo",
            sourceParent = "/a",
            name = "foo",
            displayName = "foo",
            isDirectory = true,
        )
        var currentPath by mutableStateOf("/a")
        var working by mutableStateOf(false)
        var error by mutableStateOf<Int?>(null)
        val calls = mutableListOf<String>()
        compose.setContent {
            VelaTheme {
                MoveBanner(
                    move = move,
                    currentPath = currentPath,
                    actionsEnabled = !working,
                    working = working,
                    error = error,
                    errorDetail = null,
                    onMoveHere = { calls.add("move") },
                    onCancel = { calls.add("cancel") },
                )
            }
        }
        val moveHere = compose.onNodeWithText(context.getString(R.string.move_here))
        val cancel = compose.onNodeWithText(context.getString(R.string.cancel))
        compose.onNodeWithText(context.getString(R.string.moving_item, "foo")).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.move_hint_same_folder)).assertIsDisplayed()
        moveHere.assertIsNotEnabled()
        cancel.assertIsEnabled()

        compose.runOnIdle { currentPath = "/a/foo/child" }
        compose.onNodeWithText(context.getString(R.string.move_hint_inside_source)).assertIsDisplayed()
        moveHere.assertIsNotEnabled()

        compose.runOnIdle { currentPath = "/a/foobar" }
        moveHere.assertIsEnabled().performClick()
        cancel.assertIsEnabled().performClick()

        compose.runOnIdle {
            error = R.string.remote_name_exists
            working = true
        }
        compose.onNodeWithText(context.getString(R.string.remote_name_exists)).assertIsDisplayed()
        moveHere.assertIsNotEnabled()
        cancel.assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf("move", "cancel"), calls) }
    }

    @Test
    fun remoteEntryMenuOffersOpenTerminalHereOnlyForFoldersAndMoveForAllItems() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = RemoteEntry(
            name = "logs",
            displayName = "logs",
            isDir = true,
            isSymlink = false,
            size = null,
            modifiedEpochSecs = null,
            mode = null,
            owner = null,
            group = null,
        )
        val file = RemoteEntry(
            name = "notes.txt",
            displayName = "notes.txt",
            isDir = false,
            isSymlink = false,
            size = 42uL,
            modifiedEpochSecs = null,
            mode = null,
            owner = null,
            group = null,
        )
        val calls = mutableListOf<String>()
        compose.setContent {
            VelaTheme {
                Column {
                    RemoteEntryRow(
                        entry = folder,
                        enabled = true,
                        onOpenFolder = {},
                        onOpenTerminalHere = { calls.add("terminal:logs") },
                        onDownload = {},
                        onMove = { calls.add("move:logs") },
                        onRename = {},
                        onPermissions = {},
                        onDelete = {},
                    )
                    RemoteEntryRow(
                        entry = file,
                        enabled = true,
                        onOpenFolder = {},
                        onOpenTerminalHere = { calls.add("terminal:notes.txt") },
                        onDownload = {},
                        onMove = { calls.add("move:notes.txt") },
                        onRename = {},
                        onPermissions = {},
                        onDelete = {},
                    )
                }
            }
        }
        val folderMenu = compose.onNodeWithContentDescription(context.getString(R.string.remote_options, "logs"))
        val fileMenu = compose.onNodeWithContentDescription(context.getString(R.string.remote_options, "notes.txt"))
        val openTerminalHere = context.getString(R.string.open_terminal_here)
        val moveItem = context.getString(R.string.move_item)

        folderMenu.performClick()
        compose.onNodeWithText(openTerminalHere).assertIsDisplayed().performClick()
        folderMenu.performClick()
        compose.onNodeWithText(moveItem).assertIsDisplayed().performClick()

        fileMenu.performClick()
        compose.onNodeWithText(openTerminalHere).assertDoesNotExist()
        compose.onNodeWithText(moveItem).assertIsDisplayed().performClick()

        compose.runOnIdle { assertEquals(listOf("terminal:logs", "move:logs", "move:notes.txt"), calls) }
    }
}
