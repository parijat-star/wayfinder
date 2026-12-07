// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.CaptionMetrics
import com.droid.wayfinder.ui.DESKTOP_CAPTION_DRAG_RESERVE
import com.droid.wayfinder.ui.TitleBar
import com.droid.wayfinder.ui.theme.WayfinderTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class TitleBarTabInteractionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var h: VmHarness? = null

    @After
    fun tearDown() {
        h?.close()
    }

    @Test
    fun titleBarRegistersCaptionExclusionRectAndHandlesMouseAndTouchTabActions() {
        val harness = VmHarness().also { h = it }
        val folderA = harness.dir("AlphaTab")
        val folderB = harness.dir("BetaTab")
        harness.navigate(folderA.path)

        var composeView: View? = null
        rule.setContent {
            composeView = LocalView.current
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        rule.waitForIdle()

        val view = composeView!!
        val rectsSingle = view.systemGestureExclusionRects
        assertTrue(
            "Expected non-empty systemGestureExclusionRects for transparent desktop caption bar",
            rectsSingle.isNotEmpty(),
        )
        val tabRect = rectsSingle.first()
        assertTrue("Exclusion rect should have positive width and height, got $tabRect", tabRect.width() > 0 && tabRect.height() > 0)
        assertTrue(
            "Exclusion rect (${tabRect.right}) must leave empty caption space draggable across window width (${view.width})",
            tabRect.right < view.width / 2,
        )

        // Mouse left-click on '+' creates and activates a second tab.
        val firstTabId = harness.s.activeId
        rule.onNodeWithContentDescription("New tab").performMouseInput { click() }
        harness.settle()
        rule.waitForIdle()
        assertEquals(2, harness.s.tabs.size)
        val secondTabId = harness.s.activeId
        assertTrue(secondTabId != firstTabId)

        harness.navigate(folderB.path)
        rule.waitForIdle()

        // Mouse left-click on inactive first tab ("AlphaTab") switches activeId back to firstTabId.
        rule.onAllNodes(hasText("AlphaTab"))[0].performMouseInput { click() }
        harness.settle()
        rule.waitForIdle()
        assertEquals(firstTabId, harness.s.activeId)

        // Mouse right-click on second tab ("BetaTab") opens the tab context menu.
        rule.onAllNodes(hasText("BetaTab"))[0].performMouseInput { rightClick() }
        rule.waitForIdle()
        rule.onNodeWithText("Duplicate tab").performTouchInput { click() }
        harness.settle()
        rule.waitForIdle()
        assertEquals(3, harness.s.tabs.size)

        // Mouse left-click on 'Close tab' ('x') closes one tab cleanly.
        rule.onAllNodesWithContentDescription("Close tab")[2].performMouseInput { click() }
        harness.settle()
        rule.waitForIdle()
        assertEquals(2, harness.s.tabs.size)

        // Even with many tabs open, horizontalScroll keeps the exclusion rect bounded inside the tab strip viewport.
        repeat(12) { harness.vm.newTab(folderA.path) }
        harness.settle()
        rule.waitForIdle()
        val rectsMany = view.systemGestureExclusionRects
        assertTrue(rectsMany.isNotEmpty())
        assertTrue(
            "Scrollable tab strip exclusion rect (${rectsMany.first().right}) must not exceed window width (${view.width})",
            rectsMany.first().right <= view.width,
        )
    }

    @Test
    fun desktopCaptionReservesUnexcludedWindowDragHandleEvenWithManyTabs() {
        val harness = VmHarness().also { h = it }
        val folder = harness.dir("DragReserveTab")
        harness.navigate(folder.path)
        repeat(14) { harness.vm.newTab(folder.path) }
        harness.settle()

        var composeView: View? = null
        var density: Density? = null
        val desktopCaption = CaptionMetrics(
            height = 48.dp,
            start = 0.dp,
            end = 140.dp,
            hasDesktopCaption = true,
        )

        rule.setContent {
            composeView = LocalView.current
            density = LocalDensity.current
            val s by harness.vm.state.collectAsState()
            WayfinderTheme(false) {
                TitleBar(
                    vm = harness.vm,
                    s = s,
                    captionMetricsOverride = desktopCaption,
                    onShowMenu = { _, _ -> },
                )
            }
        }
        rule.waitForIdle()

        val view = composeView!!
        val d = density!!
        val rects = view.systemGestureExclusionRects
        assertTrue("Expected non-empty exclusion rects", rects.isNotEmpty())
        val maxAllowedRight = view.width - with(d) { (desktopCaption.end + DESKTOP_CAPTION_DRAG_RESERVE).roundToPx() }
        assertTrue(
            "With 15 tabs open, exclusion rect right (${rects.first().right}) must leave >= 48dp un-excluded drag zone before caption controls (maxAllowedRight=$maxAllowedRight, viewWidth=${view.width})",
            rects.first().right <= maxAllowedRight + 2,
        )
    }

    @Test
    fun fullscreenDesktopTabsStayBelowStatusBarAndAlignedWithNewTabButton() {
        val harness = VmHarness().also { h = it }
        val folder = harness.dir("HomeFolder")
        harness.navigate(folder.path)
        harness.settle()

        var composeView: View? = null
        var density: Density? = null
        val captionState = androidx.compose.runtime.mutableStateOf(
            // Case 1: Maximized desktop window with explicit 36.dp status bar topInset above 48.dp strip.
            CaptionMetrics(
                height = 84.dp,
                start = 140.dp,
                end = 144.dp,
                topInset = 36.dp,
                hasDesktopCaption = true,
            ),
        )

        rule.setContent {
            composeView = LocalView.current
            density = LocalDensity.current
            val s by harness.vm.state.collectAsState()
            WayfinderTheme(false) {
                TitleBar(
                    vm = harness.vm,
                    s = s,
                    captionMetricsOverride = captionState.value,
                    onShowMenu = { _, _ -> },
                )
            }
        }
        rule.waitForIdle()

        val view = composeView!!
        val d = density!!
        val tabMatcher = SemanticsMatcher("selectHomeFolderTab") { node ->
            node.config.getOrNull(SemanticsActions.OnClick)?.label == "Select tab HomeFolder"
        }

        // Case 1 verification: tab and gesture-exclusion rect start at >= 36.dp, leave >= 8.dp
        // horizontal breathing room after cap.start (app header dropdown), and align with '+' button.
        val tabBoundsExplicit = rule.onAllNodes(tabMatcher, useUnmergedTree = true)[0].fetchSemanticsNode().boundsInRoot
        val addBoundsExplicit = rule.onNodeWithContentDescription("New tab").fetchSemanticsNode().boundsInRoot
        val statusBarPx = with(d) { 36.dp.toPx() }
        val expectedTabHeightPx = with(d) { 48.dp.toPx() }
        val expectedMinStartPx = with(d) { (140.dp + 8.dp).toPx() }
        assertTrue(
            "Tab start (${tabBoundsExplicit.left}) must leave 8dp padding after app header dropdown ($expectedMinStartPx)",
            tabBoundsExplicit.left >= expectedMinStartPx - 1f,
        )
        assertTrue(
            "Tab top (${tabBoundsExplicit.top}) must sit at or below 36dp status bar ($statusBarPx)",
            tabBoundsExplicit.top >= statusBarPx - 1f,
        )
        assertEquals("Tab height must stay 48dp", expectedTabHeightPx, tabBoundsExplicit.height, 1f)
        assertTrue(
            "Tab vertical center (${tabBoundsExplicit.center.y}) must match '+' button (${addBoundsExplicit.center.y})",
            abs(tabBoundsExplicit.center.y - addBoundsExplicit.center.y) <= 1f,
        )
        val rectsExplicit = view.systemGestureExclusionRects
        assertTrue("Expected non-empty exclusion rects", rectsExplicit.isNotEmpty())
        assertTrue(
            "Gesture exclusion rect top (${rectsExplicit.first().top}) must not overlap status bar ($statusBarPx)",
            rectsExplicit.first().top >= statusBarPx - 1f,
        )

        // Case 2: Even if a desktop shell merges statusBar + captionBar into capTop (76.dp) with topInset == 0.dp,
        // tabs must stay anchored to the bottom 48.dp strip (never stretching up to y = 0 inside the status bar).
        captionState.value = CaptionMetrics(
            height = 76.dp,
            start = 140.dp,
            end = 144.dp,
            topInset = 0.dp,
            hasDesktopCaption = true,
        )
        rule.waitForIdle()

        val tabBoundsMerged = rule.onAllNodes(tabMatcher, useUnmergedTree = true)[0].fetchSemanticsNode().boundsInRoot
        val addBoundsMerged = rule.onNodeWithContentDescription("New tab").fetchSemanticsNode().boundsInRoot
        val expectedMergedTopPx = with(d) { (76.dp - 48.dp).toPx() }
        assertTrue(
            "Merged-caption tab top (${tabBoundsMerged.top}) must stay anchored to bottom 48dp strip ($expectedMergedTopPx), not extend to y = 0",
            tabBoundsMerged.top >= expectedMergedTopPx - 1f,
        )
        assertEquals("Merged-caption tab height must stay 48dp", expectedTabHeightPx, tabBoundsMerged.height, 1f)
        assertTrue(
            "Merged-caption tab center (${tabBoundsMerged.center.y}) must match '+' button (${addBoundsMerged.center.y})",
            abs(tabBoundsMerged.center.y - addBoundsMerged.center.y) <= 1f,
        )
        val rectsMerged = view.systemGestureExclusionRects
        assertTrue("Expected non-empty exclusion rects", rectsMerged.isNotEmpty())
        assertTrue(
            "Merged-caption exclusion rect top (${rectsMerged.first().top}) must stay below top status band ($expectedMergedTopPx)",
            rectsMerged.first().top >= expectedMergedTopPx - 1f,
        )
    }

    @Test
    fun rememberCaptionMetricsUnderZoomedAppRootKeepsTabsBelowPhysicalStatusBar() {
        val harness = VmHarness().also { h = it }
        val folder = harness.dir("ZoomFolder")
        harness.navigate(folder.path)
        harness.settle()

        var rootView: View? = null
        val zoomFactor = androidx.compose.runtime.mutableFloatStateOf(1.6f)
        rule.setContent {
            rootView = LocalView.current
            val base = LocalDensity.current
            val z = zoomFactor.floatValue
            val zoomed = Density(base.density * z, base.fontScale)
            val s by harness.vm.state.collectAsState()
            androidx.compose.runtime.CompositionLocalProvider(
                com.droid.wayfinder.ui.LocalPhysicalDensity provides base,
                LocalDensity provides zoomed,
            ) {
                WayfinderTheme(false) {
                    TitleBar(
                        vm = harness.vm,
                        s = s,
                        onShowMenu = { _, _ -> },
                    )
                }
            }
        }
        rule.waitForIdle()

        val view = rootView!!
        val physDensity = view.resources.displayMetrics.density
        val statusPx = (36 * physDensity).toInt()
        val capPx = (72 * physDensity).toInt() // 36dp status + 36dp caption (exact case that failed at 1.6x zoom)
        rule.runOnIdle {
            val sysInsets = android.view.WindowInsets.Builder()
                .setInsets(android.view.WindowInsets.Type.statusBars(), android.graphics.Insets.of(0, statusPx, 0, 0))
                .setInsets(android.view.WindowInsets.Type.captionBar(), android.graphics.Insets.of(0, capPx, 0, 0))
                .build()
            var cur: View? = view
            while (cur != null) {
                cur.dispatchApplyWindowInsets(sysInsets)
                cur = cur.parent as? View
            }
        }
        rule.waitForIdle()

        val tabMatcher = SemanticsMatcher("selectZoomFolderTab") { node ->
            node.config.getOrNull(SemanticsActions.OnClick)?.label == "Select tab ZoomFolder"
        }
        val tabAt16x = rule.onAllNodes(tabMatcher, useUnmergedTree = true)[0].fetchSemanticsNode().boundsInRoot
        assertTrue(
            "At 1.6x zoom, tab top (${tabAt16x.top}) must remain at or below physical 36dp status bar ($statusPx)",
            tabAt16x.top >= statusPx - 1f,
        )

        // Verify zooming in from 1.0x -> 1.25x -> 1.6x on a merged fullscreen caption bar (statusTop = 0, capTop = 76dp)
        // keeps tab top anchored below the 28dp top status band and expands tab bottom strictly downward.
        val mergedCapPx = (76 * physDensity).toInt()
        val expectedMergedStatusPx = mergedCapPx - (48 * physDensity).toInt()
        zoomFactor.floatValue = 1.0f
        rule.runOnIdle {
            val mergedInsets = android.view.WindowInsets.Builder()
                .setInsets(android.view.WindowInsets.Type.statusBars(), android.graphics.Insets.NONE)
                .setInsets(android.view.WindowInsets.Type.captionBar(), android.graphics.Insets.of(0, mergedCapPx, 0, 0))
                .build()
            var cur: View? = view
            while (cur != null) {
                cur.dispatchApplyWindowInsets(mergedInsets)
                cur = cur.parent as? View
            }
        }
        rule.waitForIdle()
        val mergedAt10x = rule.onAllNodes(tabMatcher, useUnmergedTree = true)[0].fetchSemanticsNode().boundsInRoot

        zoomFactor.floatValue = 1.25f
        rule.waitForIdle()
        val mergedAt125x = rule.onAllNodes(tabMatcher, useUnmergedTree = true)[0].fetchSemanticsNode().boundsInRoot

        zoomFactor.floatValue = 1.6f
        rule.waitForIdle()
        val mergedAt16x = rule.onAllNodes(tabMatcher, useUnmergedTree = true)[0].fetchSemanticsNode().boundsInRoot

        assertTrue(
            "Merged fullscreen tab top at 1.25x (${mergedAt125x.top}) and 1.6x (${mergedAt16x.top}) must never encroach onto status bar ($expectedMergedStatusPx)",
            mergedAt10x.top >= expectedMergedStatusPx - 1f &&
                mergedAt125x.top >= expectedMergedStatusPx - 1f &&
                mergedAt16x.top >= expectedMergedStatusPx - 1f,
        )
        assertTrue(
            "Zooming in while fullscreen must expand tab strip strictly downward (${mergedAt10x.bottom} -> ${mergedAt125x.bottom} -> ${mergedAt16x.bottom})",
            mergedAt125x.bottom > mergedAt10x.bottom + 4f && mergedAt16x.bottom > mergedAt125x.bottom + 4f,
        )

        zoomFactor.floatValue = 0.7f
        rule.waitForIdle()
        val addAt07x = rule.onNodeWithContentDescription("New tab").fetchSemanticsNode().boundsInRoot
        val minControlsPx = (144 * physDensity).toInt()
        assertTrue(
            "At 0.7x zoom, '+' button right (${addAt07x.right}) must still clear physical 144dp right controls (${view.width - minControlsPx})",
            addAt07x.right <= view.width - minControlsPx + 2f,
        )
    }
}
