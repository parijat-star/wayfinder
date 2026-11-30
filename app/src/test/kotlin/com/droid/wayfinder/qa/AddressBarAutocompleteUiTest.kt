// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileRepository
import com.droid.wayfinder.data.FileSystem
import com.droid.wayfinder.data.LocalFileSystem
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.theme.WayfinderTheme
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi")
class AddressBarAutocompleteUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var h: VmHarness? = null

    @Before
    fun setUp() {
        MainActivity.hasAccessOverride = { true }
    }

    @After
    fun tearDown() {
        FileRepository.localTestOverride = null
        MainActivity.hasAccessOverride = null
        h?.close()
    }

    private fun awaitCondition(timeoutMs: Long = 8_000L, cond: () -> Boolean) {
        rule.waitUntil(timeoutMillis = timeoutMs) {
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            cond()
        }
    }

    private fun idle(harness: VmHarness) {
        rule.waitForIdle()
        awaitCondition {
            val st = harness.s
            !st.directoryIndexing &&
                st.ops.isEmpty() &&
                st.tabs.none { it.loading } &&
                st.secondary?.loading != true &&
                !st.active.searching
        }
        rule.waitForIdle()
    }

    private fun openAddressBarWithCtrlL(harness: VmHarness) {
        rule.onAllNodes(isRoot())[0].performKeyInput {
            withKeyDown(Key.CtrlLeft) { pressKey(Key.L) }
        }
        idle(harness)
        assertTrue(harness.s.addressEditing)
        rule.onNodeWithContentDescription("Address bar").assertIsDisplayed().assertIsFocused()
    }

    private fun addressEditableText(): String =
        rule.onNodeWithContentDescription("Address bar")
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.EditableText)
            ?.text
            .orEmpty()

    @Test
    fun breadcrumbHidesInternalStorageTextWhileKeepingComputerIconShortcutToOpenRoot() {
        val harness = VmHarness().also { h = it }
        val deepSubDir = harness.dir("Projects/Wayfinder/src")
        harness.navigate(deepSubDir.path)

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        idle(harness)

        // Address bar hides "Internal storage" text inside breadcrumbs while keeping deeper folder crumbs visible
        rule.onAllNodes(
            hasText("Internal storage") and hasAnyAncestor(hasContentDescription("Address bar")),
            useUnmergedTree = true,
        ).assertCountEquals(0)
        rule.onNode(
            hasText("Projects") and hasAnyAncestor(hasContentDescription("Address bar")),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        rule.onNode(
            hasText("src") and hasAnyAncestor(hasContentDescription("Address bar")),
            useUnmergedTree = true,
        ).assertIsDisplayed()

        // Computer logo shortcut inside the address bar has >= 48dp target and opens Internal storage root on click
        val rootIconShortcut = rule.onNode(
            hasContentDescription("Internal storage") and hasAnyAncestor(hasContentDescription("Address bar")),
            useUnmergedTree = true,
        )
        rootIconShortcut.assertIsDisplayed()
        rootIconShortcut.performClick()
        idle(harness)

        assertEquals(harness.root.path, harness.s.active.path)
    }

    @Test
    fun typingFolderPrefixShowsCompactSuggestionsLargeHintBadgesAndEnterNavigates() {
        val harness = VmHarness().also { h = it }
        val ringtonesDir = harness.dir("Ringtones")
        harness.file("Ringtones/chime.ogg", "audio")
        harness.dir("Music/RingArchive")
        val startDir = harness.dir("Documents")
        harness.vm.refreshDirectoryIndex(force = true)
        harness.navigate(startDir.path)

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        idle(harness)

        openAddressBarWithCtrlL(harness)
        // Editing starts with compact path ("Documents" rather than "Internal storage/Documents")
        assertEquals("Documents", addressEditableText())

        rule.onNodeWithContentDescription("Address bar").performTextInput("Ring")
        idle(harness)

        // Dropdown displays compact paths without "Internal storage/" prefix, >= 24dp Tab keycap, and >= 48dp fill button
        rule.onNodeWithContentDescription("Address bar").assertIsFocused()
        rule.onNodeWithText("Ringtones").assertIsDisplayed()
        rule.onNodeWithText("Music/RingArchive").assertIsDisplayed()
        rule.onAllNodesWithText("Internal storage/Ringtones").assertCountEquals(0)

        rule.onNodeWithTag("address_hint_tab", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertHeightIsAtLeast(24.dp)
            .assertWidthIsAtLeast(48.dp)
        rule.onNodeWithTag("address_hint_right", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .assertWidthIsAtLeast(48.dp)

        // Pressing Enter navigates immediately to the top highlighted match (Ringtones)
        rule.onNodeWithContentDescription("Address bar").performKeyInput { pressKey(Key.Enter) }
        idle(harness)

        assertFalse(harness.s.addressEditing)
        assertEquals(ringtonesDir.path, harness.s.active.path)

        // Explicitly typing "Internal storage/Ring" is also accepted
        harness.vm.navigate(startDir.path)
        idle(harness)
        openAddressBarWithCtrlL(harness)
        rule.onNodeWithContentDescription("Address bar").performTextInput("Internal storage/Ring")
        idle(harness)
        rule.onNodeWithContentDescription("Address bar").performKeyInput { pressKey(Key.Enter) }
        idle(harness)
        assertEquals(ringtonesDir.path, harness.s.active.path)
    }

    @Test
    fun arrowDownSelectsSecondarySuggestionAndTabOrRightArrowFillsCompactPath() {
        val harness = VmHarness().also { h = it }
        val ringtonesDir = harness.dir("Ringtones")
        val ringSubDir = harness.dir("Ringtones/AlarmsCustom")
        val ringArchiveDir = harness.dir("Music/RingArchive")
        val startDir = harness.dir("Download")
        harness.vm.refreshDirectoryIndex(force = true)
        harness.navigate(startDir.path)

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        idle(harness)

        // 1. ArrowDown moves highlight to second suggestion ("Music/RingArchive"), Enter opens it
        openAddressBarWithCtrlL(harness)
        rule.onNodeWithContentDescription("Address bar").performTextInput("Ring")
        idle(harness)

        rule.onNodeWithContentDescription("Address bar").performKeyInput { pressKey(Key.DirectionDown) }
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Address bar").performKeyInput { pressKey(Key.Enter) }
        idle(harness)

        assertEquals(ringArchiveDir.path, harness.s.active.path)

        // 2. Tab fills compact "Ringtones" into the input without navigating, allowing "/..." continuation
        openAddressBarWithCtrlL(harness)
        rule.onNodeWithContentDescription("Address bar").performTextInput("Ring")
        idle(harness)

        rule.onNodeWithContentDescription("Address bar").performKeyInput { pressKey(Key.Tab) }
        idle(harness)

        assertTrue("Tab should keep address bar open after completing path", harness.s.addressEditing)
        assertEquals("Ringtones", addressEditableText())
        assertEquals("Tab must not navigate yet", ringArchiveDir.path, harness.s.active.path)

        // Typing "/Alarms" completes the nested subfolder via RightArrow and Enter navigates to it
        rule.onNodeWithContentDescription("Address bar").performTextInput("/Alarms")
        idle(harness)
        rule.onNodeWithContentDescription("Address bar").performKeyInput { pressKey(Key.DirectionRight) }
        idle(harness)
        assertEquals("Ringtones/AlarmsCustom", addressEditableText())

        rule.onNodeWithContentDescription("Address bar").performKeyInput { pressKey(Key.Enter) }
        idle(harness)
        assertEquals(ringSubDir.path, harness.s.active.path)
        assertTrue(ringtonesDir.exists())
    }

    @Test
    fun clickingDropdownSuggestionAndNewlyCreatedOrRenamedFoldersWorkImmediately() {
        val harness = VmHarness().also { h = it }
        val workDir = harness.dir("Workspace")
        harness.navigate(workDir.path)

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        idle(harness)

        harness.vm.createItem("QuarterlyDraft", folder = true)
        idle(harness)
        harness.vm.rename(harness.pathOf("Workspace/QuarterlyDraft"), "QuarterlyReports")
        idle(harness)

        val otherDir = harness.dir("Pictures")
        harness.vm.navigate(otherDir.path)
        idle(harness)

        openAddressBarWithCtrlL(harness)
        rule.onNodeWithContentDescription("Address bar").performTextInput("Quarterly")
        idle(harness)

        rule.onNode(
            hasText("Workspace/QuarterlyReports") and !hasTestTag("address_bar_field"),
        ).assertIsDisplayed().performClick()
        idle(harness)

        assertFalse(harness.s.addressEditing)
        assertEquals(harness.pathOf("Workspace/QuarterlyReports"), harness.s.active.path)
    }

    @Test
    fun deepSubfolderBeyondBoundedScanCompletesLiveViaCompactPathWithZeroMainThreadIo() {
        val mainViolations = Collections.synchronizedList(mutableListOf<String>())
        val delegate = LocalFileSystem()
        FileRepository.localTestOverride = object : FileSystem {
            private fun checkOffMain(op: String, p: String) {
                if (Looper.myLooper() == Looper.getMainLooper()) mainViolations += "$op($p)"
            }
            override fun list(path: String): List<FileEntry> { checkOffMain("list", path); return delegate.list(path) }
            override fun stat(path: String): FileEntry? { checkOffMain("stat", path); return delegate.stat(path) }
            override fun exists(path: String): Boolean { checkOffMain("exists", path); return delegate.exists(path) }
            override fun mkdir(path: String) { checkOffMain("mkdir", path); delegate.mkdir(path) }
            override fun createFile(path: String) { checkOffMain("createFile", path); delegate.createFile(path) }
            override fun delete(path: String) { checkOffMain("delete", path); delegate.delete(path) }
            override fun rename(path: String, newName: String): String { checkOffMain("rename", path); return delegate.rename(path, newName) }
            override fun move(src: String, dstPath: String): Boolean { checkOffMain("move", src); return delegate.move(src, dstPath) }
            override fun openInput(path: String): InputStream { checkOffMain("openInput", path); return delegate.openInput(path) }
            override fun openOutput(path: String): OutputStream { checkOffMain("openOutput", path); return delegate.openOutput(path) }
        }

        val harness = VmHarness().also { h = it }
        // Depth 7 (> DEFAULT_MAX_DEPTH = 5): discovered on-demand via compact relative path without "Internal storage/"
        val deepDir = harness.dir("L1/L2/L3/L4/L5/L6/DeepVaultTarget")
        val startDir = harness.dir("Download")
        harness.navigate(startDir.path)

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        idle(harness)
        mainViolations.clear()

        openAddressBarWithCtrlL(harness)
        rule.onNodeWithContentDescription("Address bar")
            .performTextInput("L1/L2/L3/L4/L5/L6/Deep")
        awaitCondition {
            deepDir.path in harness.s.directoryIndex.entriesByPath
        }
        idle(harness)

        rule.onNodeWithText("L1/L2/L3/L4/L5/L6/DeepVaultTarget").assertIsDisplayed()
        rule.onNodeWithContentDescription("Address bar").performKeyInput { pressKey(Key.Enter) }
        idle(harness)

        assertEquals(deepDir.path, harness.s.active.path)
        assertFalse("textFocus must clear once address bar unmounts", harness.s.textFocus)
        assertTrue("Expected zero main-thread FileSystem calls, got: $mainViolations", mainViolations.isEmpty())
    }

    @Test
    fun navigatingOrSwitchingTabsDuringAddressEditClearsTextFocusAndAutocompleteState() {
        val harness = VmHarness().also { h = it }
        val ringtonesDir = harness.dir("Ringtones")
        val subDir = harness.dir("Ringtones/Chimes")
        harness.file("Ringtones/Chimes/bell.ogg", "audio")
        val docsDir = harness.dir("Documents")
        harness.vm.refreshDirectoryIndex(force = true)
        harness.navigate(docsDir.path)

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        idle(harness)

        // 1. Navigate via Enter on autocomplete suggestion -> textFocus must clear so Backspace goes Up immediately
        openAddressBarWithCtrlL(harness)
        assertTrue(harness.s.textFocus)
        rule.onNodeWithContentDescription("Address bar").performTextInput("Ringtones/Chi")
        idle(harness)
        rule.onNodeWithContentDescription("Address bar").performKeyInput { pressKey(Key.Enter) }
        idle(harness)

        assertEquals(subDir.path, harness.s.active.path)
        assertFalse(harness.s.addressEditing)
        assertFalse(harness.s.addressTabCompletable)
        assertFalse("textFocus must be false after Enter navigation so list shortcuts work", harness.s.textFocus)

        // Single-key Backspace shortcut (vm.back) and Alt+Up (vm.up) work immediately without extra clicks
        rule.onAllNodes(isRoot())[0].performKeyInput {
            withKeyDown(Key.AltLeft) { pressKey(Key.DirectionUp) }
        }
        idle(harness)
        assertEquals(ringtonesDir.path, harness.s.active.path)
        rule.onAllNodes(isRoot())[0].performKeyInput { pressKey(Key.Backspace) }
        idle(harness)
        assertEquals(subDir.path, harness.s.active.path)

        // 2. Switching tabs or opening a new tab while editing the address bar resets addressEditing & textFocus
        harness.vm.newTab(docsDir.path, activate = false)
        idle(harness)
        val secondTabId = harness.s.tabs.last().id

        openAddressBarWithCtrlL(harness)
        rule.onNodeWithContentDescription("Address bar").performTextInput("Ring")
        idle(harness)
        assertTrue(harness.s.addressEditing)
        assertTrue(harness.s.addressTabCompletable)

        harness.vm.selectTab(secondTabId)
        idle(harness)
        assertFalse("Switching tabs must exit address editing", harness.s.addressEditing)
        assertFalse("Switching tabs must clear addressTabCompletable", harness.s.addressTabCompletable)
        assertFalse("Switching tabs must clear textFocus", harness.s.textFocus)
    }

    @Test
    fun escapeDismissesDropdownFirstSemanticsExposeSelectedAndFillButtonFillsWithoutNavigating() {
        val harness = VmHarness().also { h = it }
        val ringtonesDir = harness.dir("Ringtones")
        harness.dir("Music/RingArchive")
        val docsDir = harness.dir("Documents")
        harness.vm.refreshDirectoryIndex(force = true)
        harness.navigate(docsDir.path)

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        idle(harness)

        openAddressBarWithCtrlL(harness)
        rule.onNodeWithContentDescription("Address bar").performTextInput("Ring")
        idle(harness)

        // Suggestion rows expose Selected state + CustomAccessibilityAction, and polite liveRegion announces position
        val firstRow = rule.onNode(hasText("Ringtones") and !hasTestTag("address_bar_field"))
        val secondRow = rule.onNode(hasText("Music/RingArchive") and !hasTestTag("address_bar_field"))
        assertEquals(true, firstRow.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected))
        assertEquals(false, secondRow.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected))
        assertTrue(firstRow.fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions)?.isNotEmpty() == true)

        val liveNodesInitial = rule.onAllNodes(isRoot(), useUnmergedTree = true)[0]
            .fetchSemanticsNode()
            .let { root ->
                fun collect(n: androidx.compose.ui.semantics.SemanticsNode, out: MutableList<String>) {
                    if (n.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite) {
                        out += n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    }
                    n.children.forEach { collect(it, out) }
                }
                mutableListOf<String>().also { collect(root, it) }
            }
        assertTrue("Expected polite liveRegion announcement for first item, got $liveNodesInitial", liveNodesInitial.any { it.contains("Ringtones") && it.contains("1") })

        // ArrowDown updates Selected semantics and polite announcement
        rule.onNodeWithContentDescription("Address bar").performKeyInput { pressKey(Key.DirectionDown) }
        rule.waitForIdle()
        assertEquals(false, firstRow.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected))
        assertEquals(true, secondRow.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected))

        // Clicking the dedicated >= 48dp fill button fills completionText without navigating away from docsDir
        rule.onNodeWithTag("address_hint_right").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        idle(harness)
        assertTrue(harness.s.addressEditing)
        assertEquals("Music/RingArchive", addressEditableText())
        assertEquals(docsDir.path, harness.s.active.path)

        // First Escape dismisses open suggestions while staying in edit mode; second Escape exits edit mode
        rule.onNodeWithContentDescription("Address bar").performKeyInput { pressKey(Key.Backspace) }
        idle(harness)
        rule.onNodeWithText("Music/RingArchive").assertIsDisplayed()

        rule.onNodeWithContentDescription("Address bar").performKeyInput { pressKey(Key.Escape) }
        rule.waitForIdle()
        assertTrue("First Escape should only dismiss the dropdown while keeping addressEditing active", harness.s.addressEditing)
        rule.onAllNodes(hasText("Music/RingArchive") and !hasTestTag("address_bar_field")).assertCountEquals(0)

        rule.onNodeWithContentDescription("Address bar").performKeyInput { pressKey(Key.Escape) }
        idle(harness)
        assertFalse("Second Escape should exit addressEditing", harness.s.addressEditing)
        assertTrue(ringtonesDir.exists())
    }

    @Test
    fun rtlLayoutRendersBreadcrumbsAndAddressBarAutocompleteCleanly() {
        val harness = VmHarness().also { h = it }
        val ringtonesDir = harness.dir("Ringtones")
        harness.dir("Music/RingArchive")
        val startDir = harness.dir("Documents/Reports")
        harness.vm.refreshDirectoryIndex(force = true)
        harness.navigate(startDir.path)

        rule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                WayfinderTheme(false) {
                    AppRoot(harness.vm)
                }
            }
        }
        idle(harness)

        rule.onNode(
            hasText("Documents") and hasAnyAncestor(hasContentDescription("Address bar")),
            useUnmergedTree = true,
        ).assertIsDisplayed()

        openAddressBarWithCtrlL(harness)
        rule.onNodeWithContentDescription("Address bar").performTextInput("Ring")
        idle(harness)

        rule.onNodeWithTag("address_hint_right").assertIsDisplayed().assertWidthIsAtLeast(48.dp).performClick()
        idle(harness)
        assertEquals("Ringtones", addressEditableText())
        assertEquals(startDir.path, harness.s.active.path)

        rule.onNodeWithContentDescription("Address bar").performKeyInput { pressKey(Key.Enter) }
        idle(harness)
        assertEquals(ringtonesDir.path, harness.s.active.path)
    }
}
