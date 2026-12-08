// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.Dialog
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

/**
 * The always-visible file operations row above the file list (for touch screens without right-click).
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
    fun rowIsOnByDefaultGreysOutUntilSelectionAndPastesAfterCopy() {
        launch {
            file("a.txt", "a")
            dir("sub")
            navigate(root.path)
        }
        val always = listOf("New folder", "New text file", "Copy path", "Properties", "Select all")
        val needSelection = listOf("Cut", "Copy", "Duplicate", "Rename", "Delete", "Open with…", "Share", "Compress to ZIP")
        always.forEach { button(it).assertIsEnabled() }
        (needSelection + listOf("Paste", "Extract archive here")).forEach { button(it).assertIsNotEnabled() }
        // The row has no overflow button of its own; the toolbar's is the only one.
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
    fun settingsSwitchHidesRowAndRestoresInlineSelectionActions() {
        launch {
            file("a.txt", "a")
            navigate(root.path)
            vm.setFileOpsBar(false)
        }
        assertFalse(Settings(h.app).fileOpsBar)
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
        button("Clear selection").assertIsDisplayed()
        button("Cut").assertIsDisplayed()
    }
}
