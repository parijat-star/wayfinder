// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.SearchCategory
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.paletteCommands
import com.droid.wayfinder.ui.theme.WayfinderTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class RecentsFilterUiTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private var h: VmHarness? = null

    @After
    fun tearDown() {
        h?.close()
    }

    private fun idle(harness: VmHarness) {
        rule.waitForIdle()
        harness.settle()
        rule.waitForIdle()
    }

    @Test
    fun recentsShowsFilterChipsExcludesNoMediaAndBuildHidesCodeByDefaultAndKeepsWarmCache() {
        val harness = VmHarness().also { h = it }
        harness.file("Antigravity/.nomedia", "")
        harness.file("Antigravity/wayfinder/Main.kt", "fun main() {}")
        harness.file("Antigravity/wayfinder/design.png", "png")
        harness.file("OtherApp/build/generated.apk", "apk")
        harness.file("Scripts/deploy.kt", "println(1)")
        harness.file("Scripts/gradlew", "#!/bin/sh")
        harness.file("Scripts/LICENSE", "Apache-2.0")
        harness.file("Pictures/sunset.jpg", "jpg")
        harness.file("Movies/demo.mp4", "mp4")
        harness.file("Download/guide.pdf", "pdf")
        harness.file("Download/wayfinder.apk", "apk")

        harness.navigate(FsPath.RECENTS_ROOT)

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        idle(harness)

        // Default Recents ("All") excludes .nomedia, build/, and hides source code files by default.
        assertEquals(
            setOf("sunset.jpg", "demo.mp4", "guide.pdf", "wayfinder.apk"),
            harness.names().toSet(),
        )
        assertTrue("recentsCache should be warm after loading Recents", harness.vm.hasCachedRecents())

        // Always-visible category filter chips + date-range dropdown chip meet >= 48dp touch targets.
        for (chipLabel in listOf("All", "Images", "Videos", "Audio", "Docs", "Archives", "APKs", "Code", "Other", "Last 30 days")) {
            rule.onNodeWithText(chipLabel)
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
        }

        // One-tap filter for Images, and tapping Images again toggles back to All:
        rule.onNodeWithText("Images").performClick()
        idle(harness)
        assertEquals(SearchCategory.Images, harness.s.active.recentsFilter.category)
        assertEquals(listOf("sunset.jpg"), harness.names())

        rule.onNodeWithText("Images").performClick()
        idle(harness)
        assertEquals(SearchCategory.All, harness.s.active.recentsFilter.category)
        assertEquals(4, harness.names().size)

        // Empty filtered state (e.g. Audio has 0 matches) shows "No matching recent files":
        rule.onNodeWithText("Audio").performClick()
        idle(harness)
        rule.onNodeWithText("No matching recent files").assertIsDisplayed()

        // One-tap filter for Code reveals standalone code files (while still excluding .nomedia & build/):
        rule.onNodeWithText("Code").performClick()
        idle(harness)
        assertEquals(SearchCategory.Code, harness.s.active.recentsFilter.category)
        assertEquals(listOf("deploy.kt"), harness.names())
        assertFalse(harness.names().contains("Main.kt"))

        // One-tap filter for Other reveals extensionless files (gradlew, LICENSE) hidden from All:
        rule.onNodeWithText("Other").performClick()
        idle(harness)
        assertEquals(SearchCategory.Other, harness.s.active.recentsFilter.category)
        assertEquals(setOf("gradlew", "LICENSE"), harness.names().toSet())

        // Date-range dropdown chip narrows results by modification window:
        harness.file("Download/ten_days_ago.pdf", "old pdf").setLastModified(System.currentTimeMillis() - 10L * 86_400_000L)
        harness.vm.refresh()
        idle(harness)
        rule.onNodeWithText("Docs").performClick()
        idle(harness)
        assertEquals(setOf("guide.pdf", "ten_days_ago.pdf"), harness.names().toSet())

        rule.onNodeWithText("Last 30 days").performClick()
        idle(harness)
        rule.onNodeWithText("Last 7 days").performClick()
        idle(harness)
        assertEquals(listOf("guide.pdf"), harness.names())

        // Clear filters resets both category and date back to default All + Last 30 days:
        rule.onNodeWithText("Clear filters").performClick()
        idle(harness)
        assertTrue(harness.s.active.recentsFilter.isDefault)
        assertFalse(harness.names().contains("deploy.kt"))
        assertFalse(harness.names().contains("gradlew"))
        assertFalse(harness.names().contains("LICENSE"))
        assertEquals(5, harness.names().size)

        // Command palette exposes Recents category filter commands while in Recents:
        val videoCmd = paletteCommands(harness.vm, harness.s).firstOrNull { it.name == "Filter Recents: Videos" }
        assertTrue("Expected 'Filter Recents: Videos' in command palette", videoCmd != null)
        videoCmd!!.action()
        idle(harness)
        assertEquals(listOf("demo.mp4"), harness.names())

        // Navigating away and back to Recents keeps recentsCache warm instead of wiping it:
        harness.navigate(harness.pathOf("Pictures"))
        assertTrue("Navigating away must not wipe recentsCache", harness.vm.hasCachedRecents())
        harness.vm.navigate(FsPath.RECENTS_ROOT)
        assertTrue("Navigating to Recents must keep recentsCache warm", harness.vm.hasCachedRecents())
        idle(harness)

        // Keyboard path: in Grid view, Shift+Tab from Recents file list reaches the active 'Clear filters' button, and Enter clears it:
        harness.vm.setViewMode(com.droid.wayfinder.data.ViewMode.Grid)
        idle(harness)
        rule.onNode(isFocused()).performKeyInput {
            withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) }
        }
        idle(harness)
        rule.onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        idle(harness)
        assertTrue("Keyboard Enter on 'Clear filters' resets RecentsFilter", harness.s.active.recentsFilter.isDefault)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w412dp-h915dp-port-xhdpi")
    fun narrowDisplayCollapsesRecentsCategoriesIntoSingleDropdownChipMenu() {
        val harness = VmHarness().also { h = it }
        harness.file("Pictures/photo.jpg", "jpg")
        harness.file("Scripts/gradlew", "#!/bin/sh")
        harness.navigate(FsPath.RECENTS_ROOT)

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        idle(harness)

        // On narrow displays, only the collapsed 'All' dropdown chip + 'Last 30 days' chip are shown inline:
        rule.onNodeWithText("All").assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("Last 30 days").assertIsDisplayed().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasText("Images")).fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodes(androidx.compose.ui.test.hasText("Other")).fetchSemanticsNodes().size)

        // Tapping 'All' opens the category dropdown menu and lets the user pick 'Other':
        rule.onNodeWithText("All").performClick()
        idle(harness)
        rule.onNodeWithText("Other").assertIsDisplayed().performClick()
        idle(harness)

        assertEquals(SearchCategory.Other, harness.s.active.recentsFilter.category)
        assertEquals(listOf("gradlew"), harness.names())
        rule.onNodeWithText("Other").assertIsDisplayed()
        rule.onNodeWithText("Clear filters").assertIsDisplayed().performClick()
        idle(harness)
        assertEquals(listOf("photo.jpg"), harness.names())
    }

    @Test
    fun filteringRecentsPrunesInvisibleSelectionClosesQuickLookAndIsolatesDualPanes() {
        val harness = VmHarness().also { h = it }
        val sunset = harness.file("Pictures/sunset.jpg", "jpg")
        harness.file("Movies/demo.mp4", "mp4")
        harness.file("Download/guide.pdf", "pdf")
        harness.navigate(FsPath.RECENTS_ROOT)

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        idle(harness)

        // Select sunset.jpg and open Quick Look on it:
        harness.vm.click(sunset.path, ctrl = false, shift = false)
        harness.vm.toggleQuickLook()
        idle(harness)
        assertEquals(setOf(sunset.path), harness.s.active.selection)
        assertEquals(sunset.path, harness.s.quickLook)

        // Filtering to Videos hides sunset.jpg -> must prune invisible selection AND close Quick Look:
        harness.vm.setRecentsFilter(com.droid.wayfinder.data.RecentsFilter(category = SearchCategory.Videos))
        idle(harness)
        assertTrue("Filtered-out file must never remain invisibly selected", harness.s.active.selection.isEmpty())
        assertEquals(null, harness.s.active.focused)
        assertEquals(null, harness.s.active.anchor)
        assertEquals("Quick Look must close when previewed item is filtered out", null, harness.s.quickLook)

        // Dual-pane isolation: secondary pane filter must not mutate primary pane filter:
        harness.vm.toggleDualPane()
        idle(harness)
        val secId = harness.s.secondary!!.id
        harness.vm.navigate(FsPath.RECENTS_ROOT, id = secId)
        idle(harness)
        harness.vm.setRecentsFilter(com.droid.wayfinder.data.RecentsFilter(category = SearchCategory.Docs), tabId = secId)
        idle(harness)

        assertEquals(SearchCategory.Videos, harness.s.mainTab.recentsFilter.category)
        assertEquals(SearchCategory.Docs, harness.s.secondary!!.recentsFilter.category)
    }
}
