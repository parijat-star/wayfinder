// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.data.FileOpsBarMode
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.Dialog
import com.droid.wayfinder.data.PickerRequest
import com.droid.wayfinder.ui.showsFileOpsBar
import com.droid.wayfinder.ui.theme.WayfinderTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The file operations row above the file list (for touch screens without right-click).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class FileOpsBarUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private lateinit var h: VmHarness

    @After fun tearDown() { if (::h.isInitialized) h.close() }

    /** [phone] renders AppRoot in a 360dp-wide box, which the app treats as a compact screen. */
    private fun launch(phone: Boolean = false, setup: VmHarness.() -> Unit = {}) {
        h = VmHarness()
        h.setup()
        h.settle()
        rule.setContent {
            WayfinderTheme(false) {
                if (phone) Box(Modifier.size(width = 360.dp, height = 640.dp)) { AppRoot(h.vm) } else AppRoot(h.vm)
            }
        }
        idle()
    }

    private fun idle() {
        rule.waitForIdle()
        h.settle()
        rule.waitForIdle()
    }

    private fun button(desc: String) = rule.onNodeWithContentDescription(desc)

    @Test
    fun rowGreysOutUntilSelectionAndPastesAfterCopy() {
        launch {
            vm.setFileOpsBar(FileOpsBarMode.On)
            file("a.txt", "a")
            dir("sub")
            navigate(root.path)
        }
        val always = listOf("New folder", "New text file", "Copy path", "Properties", "Select all")
        val needSelection = listOf("Cut", "Copy", "Duplicate", "Rename", "Delete", "Open with…", "Share", "Compress to ZIP")
        always.forEach { button(it).assertIsEnabled() }
        (needSelection + listOf("Paste", "Extract archive here")).forEach { button(it).assertIsNotEnabled() }
        // Without a selection only the toolbar has a More button.
        rule.onAllNodesWithContentDescription("More").assertCountEquals(1)

        h.select("a.txt")
        idle()
        // The row replaces the inline selection actions (one Compress button only), so the view buttons stay put.
        button("Details view").assertIsDisplayed()
        (always + needSelection).forEach { button(it).assertIsEnabled() }
        listOf("Paste", "Extract archive here").forEach { button(it).assertIsNotEnabled() }

        button("Copy").performClick()
        idle()
        assertNotNull(h.s.clipboard)
        button("Clear selection").performClick()
        idle()
        assertTrue(h.s.active.selection.isEmpty())

        h.navigate(h.pathOf("sub"))
        idle()
        button("Paste").assertIsEnabled().performClick()
        idle()
        assertTrue(File(h.root, "sub/a.txt").exists())
    }

    @Test
    fun rowSitsBesideTheSidebarAndPropertiesDescribesTheFolder() {
        launch {
            vm.setFileOpsBar(FileOpsBarMode.On)
            file("a.txt", "a")
            navigate(root.path)
        }
        assertTrue(h.s.sidebarVisible)
        val sidebarRight = with(rule.density) { h.s.sidebarWidth.dp.toPx() }
        val rowLeft = button("New folder").fetchSemanticsNode().boundsInRoot.left
        assertTrue("row starts at $rowLeft, sidebar ends at $sidebarRight", rowLeft >= sidebarRight)

        button("Properties").performClick()
        idle()
        assertTrue(h.s.dialog is Dialog.Properties)
    }

    @Test
    fun wideWindowsKeepInlineSelectionActionsByDefault() {
        launch {
            file("a.txt", "a")
            navigate(root.path)
        }
        assertEquals(FileOpsBarMode.Auto, Settings(h.app).fileOpsBar)
        rule.onAllNodesWithContentDescription("Paste").assertCountEquals(0)

        h.select("a.txt")
        idle()
        button("Compress to ZIP").assertIsDisplayed()
        rule.onAllNodesWithContentDescription("Details view").assertCountEquals(0)
    }

    @Test
    fun holdOnPhoneSelectsAndShowsCountInRow() {
        launch(phone = true) {
            file("a.txt", "a")
            navigate(root.path)
        }
        rule.onNodeWithText("a.txt").performTouchInput { longClick() }
        idle()
        assertEquals(setOf(h.pathOf("a.txt")), h.s.active.selection)
        rule.onAllNodesWithText("Properties").assertCountEquals(0)
        button("1 selected").assertIsDisplayed()
        // The key actions fit whole at 360dp: none is cut off by the count, Clear and More at the end of the row.
        val scrollEnd = button("1 selected").fetchSemanticsNode().boundsInRoot.left
        listOf("Cut", "Copy", "Delete", "Rename").forEach {
            val b = button(it).assertIsDisplayed().fetchSemanticsNode()
            assertTrue("$it ends at ${b.positionInRoot.x + b.size.width}, count starts at $scrollEnd", b.positionInRoot.x + b.size.width <= scrollEnd)
        }
        // More has the full per-file menu, including actions the row has no button for.
        rule.onAllNodesWithContentDescription("More").assertCountEquals(2)
        rule.onAllNodesWithContentDescription("More")[1].performClick()
        idle()
        rule.onNodeWithText("Quick look", ignoreCase = true).assertExists()
    }

    @Test
    fun autoShowsTheRowOnlyOnCompactWindowsWithoutACaptionAndNeverInPickers() {
        launch()
        val auto = h.s
        assertTrue(auto.showsFileOpsBar(compact = true, hasDesktopCaption = false))
        assertFalse(auto.showsFileOpsBar(compact = true, hasDesktopCaption = true))
        assertFalse(auto.showsFileOpsBar(compact = false, hasDesktopCaption = false))
        val on = auto.copy(fileOpsBar = FileOpsBarMode.On)
        assertTrue(on.showsFileOpsBar(compact = false, hasDesktopCaption = true))
        assertFalse(on.copy(picker = PickerRequest()).showsFileOpsBar(compact = true, hasDesktopCaption = false))
        assertFalse(auto.copy(fileOpsBar = FileOpsBarMode.Off).showsFileOpsBar(compact = true, hasDesktopCaption = false))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun forwardTabGoesFromTheToolbarThroughTheRowToTheListAndOnToTheTitleBar() {
        launch {
            vm.setFileOpsBar(FileOpsBarMode.On)
            file("a.txt", "a")
            navigate(root.path)
        }
        fun focusedLabel() = rule.onNode(isFocused()).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString().orEmpty()
        fun tab() { rule.onNode(isFocused()).performKeyInput { pressKey(Key.Tab) }; idle() }
        button("More").requestFocus()
        idle()
        val stops = generateSequence { tab(); focusedLabel() }.take(80).takeWhile { it != "More" }.toList()
        assertEquals("Paste and the selection actions are greyed out, so New folder is first", "New folder", stops.first())
        assertEquals(listOf("New folder", "New text file", "Copy path", "Properties", "Select all"), stops.take(5))
        assertEquals("the row is visited once per lap", 1, stops.count { it == "New folder" })
        assertTrue("Tab gets back to the toolbar: $stops", stops.size < 80)
    }

    @Test
    fun rowFollowsTheLocation() {
        launch {
            vm.setFileOpsBar(FileOpsBarMode.On)
            dir("empty")
            file("a.txt", "a")
            ZipOutputStream(File(root, "pack.zip").outputStream()).use {
                it.putNextEntry(ZipEntry("in.txt"))
                it.write("x".toByteArray())
                it.closeEntry()
            }
            navigate(pathOf("empty"))
        }
        fun check(on: List<String>, off: List<String>) {
            idle()
            on.forEach { button(it).assertIsEnabled() }
            off.forEach { button(it).assertIsNotEnabled() }
        }
        check(on = listOf("New folder"), off = listOf("Select all"))

        // Inside an archive: copy out, but change nothing.
        h.navigate(FsPath.zipRoot(h.pathOf("pack.zip")))
        h.vm.selectAll()
        check(on = listOf("Copy", "Select all"), off = listOf("Cut", "Delete", "Rename", "Paste", "New folder", "Compress to ZIP"))

        h.navigate(FsPath.RECENTS_ROOT)
        check(on = emptyList(), off = listOf("New folder", "New text file", "Paste", "Properties"))
        h.navigate(FsPath.SMB_ROOT)
        check(on = emptyList(), off = listOf("New folder", "Paste", "Properties", "Select all"))

        h.navigate(h.root.path)
        h.select("a.txt")
        h.vm.requestDelete(permanent = false)
        idle()
        h.navigate(FsPath.TRASH_ROOT)
        h.vm.selectAll()
        check(on = listOf("Restore", "Delete permanently"), off = listOf("Cut", "Copy", "Rename", "New folder", "Share"))
        rule.onAllNodesWithContentDescription("Delete").assertCountEquals(0)
    }
}
