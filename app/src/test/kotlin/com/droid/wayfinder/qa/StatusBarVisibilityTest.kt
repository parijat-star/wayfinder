// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.graphics.Rect as AndroidRect
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.Toolbar
import com.droid.wayfinder.ui.computeCaptionMetrics
import com.droid.wayfinder.ui.hasTopFlushDesktopCaptionRects
import com.droid.wayfinder.ui.paletteCommands
import com.droid.wayfinder.ui.resolveCaptionHorizontalInsets
import com.droid.wayfinder.ui.resolveDesktopCaptionHorizontalInsets
import com.droid.wayfinder.ui.resolveDesktopCaptionTopInsetPx
import com.droid.wayfinder.ui.theme.WayfinderTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class StatusBarVisibilityTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var h: VmHarness? = null

    @Before
    fun setUp() {
        MainActivity.hasAccessOverride = { true }
    }

    @After
    fun tearDown() {
        MainActivity.hasAccessOverride = null
        SharedUi.setHideStatusBar(false)
        Settings(ApplicationProvider.getApplicationContext()).statusBarVisible = true
        h?.close()
    }

    @Test
    fun computeCaptionMetricsHandlesStatusBarCutoutAndDesktopCaption() {
        val density = Density(density = 2f, fontScale = 1f)

        // Non-DeX fullscreen mode (capTop == 0, statusTop == 56px = 28.dp):
        // reserves 28.dp topInset above the 48.dp tab strip (total height = 76.dp).
        val fullscreen = computeCaptionMetrics(capTopPx = 0, statusTopPx = 56, cutoutTopPx = 0, startPx = 0, endPx = 0, density = density)
        assertEquals(28.dp, fullscreen.topInset)
        assertEquals(76.dp, fullscreen.height)

        // Portrait punch-hole taller than status bar (statusTop == 56px, cutoutTop == 113px = 56.5.dp):
        // reserves max(statusTopPx, cutoutTopPx) so camera cutout never overlaps tabs.
        val cutout = computeCaptionMetrics(capTopPx = 0, statusTopPx = 56, cutoutTopPx = 113, startPx = 0, endPx = 0, density = density)
        assertEquals(56.5.dp, cutout.topInset)
        assertEquals(104.5.dp, cutout.height)

        // Hidden system status bar in fullscreen mode (capTop == 0, statusTop == 0, cutoutTop == 113px):
        // collapses topInset to 0.dp so the tab strip reclaims the top edge.
        val hiddenStatus = computeCaptionMetrics(capTopPx = 0, statusTopPx = 0, cutoutTopPx = 113, startPx = 0, endPx = 0, density = density)
        assertEquals(0.dp, hiddenStatus.topInset)
        assertEquals(48.dp, hiddenStatus.height)

        // Desktop / DeX caption bar mode (capTop == 96px = 48.dp, statusTop == 56px):
        // tabs live inside the caption bar with topInset = 0.dp and end inset for window controls.
        val desktop = computeCaptionMetrics(capTopPx = 96, statusTopPx = 56, cutoutTopPx = 0, startPx = 0, endPx = 280, density = density)
        assertEquals(0.dp, desktop.topInset)
        assertEquals(48.dp, desktop.height)
        assertEquals(140.dp, desktop.end)
    }

    @Test
    fun computeCaptionMetricsReservesStatusBarInMaximizedDesktopMode() {
        val density = Density(density = 2f, fontScale = 1f)

        // Maximized desktop mode where the desktop caption bar (40.dp) sits below a visible
        // system status bar (36.dp), so WindowInsets.captionBar.top == 76.dp (152px) and
        // WindowInsets.statusBars.top == 36.dp (72px): reserve the 36.dp status bar above
        // the 48.dp tab strip (total height = 84.dp).
        val maximized40dpCaption = computeCaptionMetrics(
            capTopPx = 152,
            statusTopPx = 72,
            cutoutTopPx = 0,
            startPx = 280,
            endPx = 288,
            density = density,
        )
        assertEquals(36.dp, maximized40dpCaption.topInset)
        assertEquals(84.dp, maximized40dpCaption.height)
        assertEquals(140.dp, maximized40dpCaption.start)
        assertEquals(144.dp, maximized40dpCaption.end)
        assertTrue(maximized40dpCaption.hasDesktopCaption)

        // Maximized desktop mode with 28.dp status bar + 48.dp caption bar (capTop == 76.dp = 152px):
        // total height matches capTop (76.dp) with 28.dp topInset.
        val maximized48dpCaption = computeCaptionMetrics(
            capTopPx = 152,
            statusTopPx = 56,
            cutoutTopPx = 0,
            startPx = 280,
            endPx = 288,
            density = density,
        )
        assertEquals(28.dp, maximized48dpCaption.topInset)
        assertEquals(76.dp, maximized48dpCaption.height)
        assertTrue(maximized48dpCaption.hasDesktopCaption)

        // Maximized desktop mode with tall 56.dp caption bar below 36.dp status bar (capTop == 92.dp = 184px):
        val maximizedTallCaption = computeCaptionMetrics(
            capTopPx = 184,
            statusTopPx = 72,
            cutoutTopPx = 0,
            startPx = 280,
            endPx = 288,
            density = density,
        )
        assertEquals(36.dp, maximizedTallCaption.topInset)
        assertEquals(92.dp, maximizedTallCaption.height)

        // Large font scale (1.35x -> minCaptionH = 64.8.dp) still guarantees full tab height below status bar.
        val largeFont = computeCaptionMetrics(
            capTopPx = 152,
            statusTopPx = 72,
            cutoutTopPx = 0,
            startPx = 280,
            endPx = 288,
            density = Density(density = 2f, fontScale = 1.35f),
        )
        assertEquals(36.dp, largeFont.topInset)
        assertEquals(36.dp + (48f * 1.35f).dp, largeFont.height)

        // Top display cutout taller than status bar while leaving room for caption bar clears the cutout too.
        val maximizedWithCutout = computeCaptionMetrics(
            capTopPx = 152,
            statusTopPx = 56,
            cutoutTopPx = 72,
            startPx = 280,
            endPx = 288,
            density = density,
        )
        assertEquals(36.dp, maximizedWithCutout.topInset)
        assertEquals(84.dp, maximizedWithCutout.height)

        // When a desktop shell suppresses statusBars (statusTopPx == 0) but caption bar bounding rects
        // start below the status bar (r.top = 72px = 36.dp), captionRectTopPx still reserves 36.dp.
        val maximizedFromRects = computeCaptionMetrics(
            capTopPx = 152,
            statusTopPx = 0,
            cutoutTopPx = 0,
            startPx = 280,
            endPx = 288,
            density = density,
            captionRectTopPx = 72,
        )
        assertEquals(36.dp, maximizedFromRects.topInset)
        assertEquals(84.dp, maximizedFromRects.height)
        assertTrue(maximizedFromRects.hasDesktopCaption)

        // Floating desktop window below status bar (statusTopPx == 0, capTopPx == 80px = 40.dp) keeps topInset = 0.dp.
        val floating = computeCaptionMetrics(
            capTopPx = 80,
            statusTopPx = 0,
            cutoutTopPx = 0,
            startPx = 280,
            endPx = 288,
            density = density,
            captionRectTopPx = 0,
        )
        assertEquals(0.dp, floating.topInset)
        assertEquals(48.dp, floating.height)
        assertTrue(floating.hasDesktopCaption)
    }

    @Test
    fun resolveDesktopCaptionTopInsetPxDistinguishesStackedStatusBarFromFloatingPadding() {
        val density = Density(density = 2f, fontScale = 1f)

        // Floating window: controls start at y = 0 -> 0px top inset.
        assertEquals(
            0,
            resolveDesktopCaptionTopInsetPx(
                rects = listOf(AndroidRect(0, 0, 280, 80), AndroidRect(2560, 0, 2880, 80)),
                capTopPx = 80,
                widthPx = 2880,
                density = density,
            ),
        )

        // Floating window with vertically centered buttons ([8dp..40dp] inside [0..48dp]):
        // symmetric 8dp top & bottom margins cancel out -> 0px top inset.
        assertEquals(
            0,
            resolveDesktopCaptionTopInsetPx(
                rects = listOf(AndroidRect(0, 16, 280, 80), AndroidRect(2560, 16, 2880, 80)),
                capTopPx = 96,
                widthPx = 2880,
                density = density,
            ),
        )

        // Maximized desktop window: 36dp status bar (0..72px) + 40dp caption bar (72..152px).
        assertEquals(
            72,
            resolveDesktopCaptionTopInsetPx(
                rects = listOf(AndroidRect(0, 72, 280, 152), AndroidRect(2560, 72, 2880, 152)),
                capTopPx = 152,
                widthPx = 2880,
                density = density,
            ),
        )

        // Maximized desktop window with 4dp symmetric vertical padding on buttons ([40dp..72dp] inside [36dp..76dp]).
        assertEquals(
            72,
            resolveDesktopCaptionTopInsetPx(
                rects = listOf(AndroidRect(0, 80, 280, 144), AndroidRect(2560, 80, 2880, 144)),
                capTopPx = 152,
                widthPx = 2880,
                density = density,
            ),
        )

        // Full-width top status-bar rect (> 45% width) is ignored so it doesn't drag minTop back to 0.
        assertEquals(
            72,
            resolveDesktopCaptionTopInsetPx(
                rects = listOf(
                    AndroidRect(0, 0, 2880, 72),
                    AndroidRect(0, 72, 280, 152),
                    AndroidRect(2560, 72, 2880, 152),
                ),
                capTopPx = 152,
                widthPx = 2880,
                density = density,
            ),
        )

        // Stale maximized rect during un-maximize transition (bottom = 152 > capTopPx = 96) is ignored -> 0.
        assertEquals(
            0,
            resolveDesktopCaptionTopInsetPx(
                rects = listOf(AndroidRect(0, 72, 280, 152), AndroidRect(2560, 72, 2880, 152)),
                capTopPx = 96,
                widthPx = 2880,
                density = density,
            ),
        )
    }

    @Test
    fun resolveCaptionHorizontalInsetsPreservesFullscreenAppHeaderDropdownWidth() {
        val density = Density(density = 2f, fontScale = 1f)

        // Fullscreen desktop header displays "[icon] Wayfinder v" (~156dp = 312px at 2x) on the start side.
        // It must not be truncated down to 140dp (280px).
        val (ltrStart, ltrEnd) = resolveCaptionHorizontalInsets(
            rects = listOf(AndroidRect(0, 72, 312, 152), AndroidRect(2592, 72, 2880, 152)),
            widthPx = 2880,
            isRtl = false,
            density = density,
        )
        assertEquals(312, ltrStart)
        assertEquals(288, ltrEnd)

        // Larger font scales (1.35x) widen the app title dropdown further (~200dp = 400px at 2x).
        val (largeFontStart, _) = resolveCaptionHorizontalInsets(
            rects = listOf(AndroidRect(0, 72, 400, 152), AndroidRect(2592, 72, 2880, 152)),
            widthPx = 2880,
            isRtl = false,
            density = Density(density = 2f, fontScale = 1.35f),
        )
        assertEquals(400, largeFontStart)

        // RTL mirrors the full-width app header dropdown onto the right edge (logical start).
        val (rtlStart, rtlEnd) = resolveCaptionHorizontalInsets(
            rects = listOf(AndroidRect(0, 72, 288, 152), AndroidRect(2568, 72, 2880, 152)),
            widthPx = 2880,
            isRtl = true,
            density = density,
        )
        assertEquals(312, rtlStart)
        assertEquals(288, rtlEnd)
    }

    @Test
    fun systemStatusBarAndBottomStatusBarTogglesWorkIndependently() {
        val harness = VmHarness().also { h = it }
        harness.dir("sb_test")
        harness.file("sb_test/alpha.txt", "hello")
        harness.navigate(harness.pathOf("sb_test"))
        assertFalse(harness.s.hideStatusBar)
        assertTrue(harness.s.statusBarVisible)

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        rule.waitForIdle()

        // Bottom status bar starts visible ("1 item")
        rule.onNodeWithText("1 item").assertIsDisplayed()

        // Toggle bottom "Status bar" OFF via Overflow menu ("More" -> "Settings…" -> "Appearance" -> "Status bar")
        rule.onNodeWithContentDescription("More").performClick()
        rule.onNodeWithText("Settings…").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Appearance").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Status bar").performScrollTo().performClick()
        harness.settle()
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Close").performClick()
        rule.waitForIdle()

        assertFalse(harness.s.statusBarVisible)
        assertFalse(Settings(ApplicationProvider.getApplicationContext()).statusBarVisible)
        rule.onAllNodesWithText("1 item").assertCountEquals(0)

        // Restore bottom "Status bar" via Command Palette ("Toggle status bar")
        val toggleBottomBar = paletteCommands(harness.vm, harness.s).firstOrNull { it.name == "Toggle status bar" }
        assertNotNull("Expected 'Toggle status bar' in Command Palette", toggleBottomBar)
        toggleBottomBar!!.action()
        harness.settle()
        rule.waitForIdle()

        assertTrue(harness.s.statusBarVisible)
        assertTrue(Settings(ApplicationProvider.getApplicationContext()).statusBarVisible)
        rule.onNodeWithText("1 item").assertIsDisplayed()

        // Fullscreen mode offers "Hide system status bar" in Settings -> Appearance and Command Palette
        val hideCmd = paletteCommands(harness.vm, harness.s, hasDesktopCaption = false).firstOrNull { it.name == "Hide system status bar" }
        assertNotNull("Expected 'Hide system status bar' in Command Palette when no desktop caption", hideCmd)
        assertNull(
            "Desktop caption windows must omit 'Hide system status bar'",
            paletteCommands(harness.vm, harness.s, hasDesktopCaption = true).firstOrNull { it.name == "Hide system status bar" },
        )

        // Toggle ON via Settings -> Appearance ("Hide system status bar")
        rule.onNodeWithContentDescription("More").performClick()
        rule.onNodeWithText("Settings…").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Appearance").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Hide system status bar").performScrollTo().performClick()
        harness.settle()
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Close").performClick()
        rule.waitForIdle()

        assertTrue(harness.s.hideStatusBar)
        assertTrue(Settings(ApplicationProvider.getApplicationContext()).hideStatusBar)
        assertTrue(harness.toasts().contains("System status bar hidden"))

        // Command palette now offers "Show system status bar"; invoking it restores visibility
        val showCmd = paletteCommands(harness.vm, harness.s, hasDesktopCaption = false).firstOrNull { it.name == "Show system status bar" }
        assertNotNull("Expected 'Show system status bar' in Command Palette when hidden", showCmd)
        showCmd!!.action()
        harness.settle()
        rule.waitForIdle()

        assertFalse(harness.s.hideStatusBar)
        assertFalse(Settings(ApplicationProvider.getApplicationContext()).hideStatusBar)
        assertTrue(harness.toasts().contains("System status bar shown"))

        // Real MainActivity applies both hidden and visible status bar states cleanly
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.applyStatusBarVisibility(true)
                activity.applyStatusBarVisibility(false)
            }
        }
    }

    @Test
    fun desktopCaptionToolbarOmitsHideSystemStatusBarOption() {
        val harness = VmHarness().also { h = it }
        harness.vm.showSettings(com.droid.wayfinder.data.SettingsSection.Appearance)
        rule.setContent {
            WayfinderTheme(false) {
                com.droid.wayfinder.ui.SettingsDialog(
                    vm = harness.vm,
                    s = harness.s,
                    initialSection = com.droid.wayfinder.data.SettingsSection.Appearance,
                    hasDesktopCaption = true,
                )
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Status bar").performScrollTo().assertIsDisplayed()
        rule.onAllNodesWithText("Hide system status bar").assertCountEquals(0)
    }

    @Test
    fun zoomedDensityCenterHandlesOverlappingCaptionNarrowWindowAndDeepCutoutsResolveCleanly() {
        val physicalDensity = Density(density = 2f, fontScale = 1f)

        // 1. At 1.6x UI zoom (layoutDensity = 3.2f) on a 2x display, 36dp status bar (72px) + 36dp caption bar (72px)
        // must still recognize stacked caption controls and reserve exact 72 physical pixels above the tab strip.
        val zoom16 = Density(density = 3.2f, fontScale = 1f)
        val mZoom16 = computeCaptionMetrics(
            capTopPx = 144,
            statusTopPx = 72,
            cutoutTopPx = 0,
            startPx = 312,
            endPx = 288,
            density = zoom16,
            physicalDensity = physicalDensity,
        )
        assertEquals(72f, with(zoom16) { mZoom16.topInset.toPx() }, 0.5f)
        assertEquals(312f, with(zoom16) { mZoom16.start.toPx() }, 0.5f)
        assertEquals(288f, with(zoom16) { mZoom16.end.toPx() }, 0.5f)

        // At 0.7x UI zoom (layoutDensity = 1.4f), physical 144dp right-hand window controls (288px) stay 288 physical px.
        val zoom07 = Density(density = 1.4f, fontScale = 1f)
        val (_, endPxPhysical) = resolveCaptionHorizontalInsets(
            rects = emptyList(),
            widthPx = 2880,
            isRtl = false,
            density = physicalDensity,
        )
        assertEquals(288, endPxPhysical)
        val mZoom07 = computeCaptionMetrics(
            capTopPx = 96,
            statusTopPx = 0,
            startPx = 0,
            endPx = endPxPhysical,
            density = zoom07,
            physicalDensity = physicalDensity,
        )
        assertEquals(288f, with(zoom07) { mZoom07.end.toPx() }, 0.5f)

        // 2. Center-top windowing pill/handle or centered camera cutout never inflates right-edge clearance.
        val tol = 48
        assertEquals(
            0 to 0,
            resolveDesktopCaptionHorizontalInsets(
                rects = listOf(AndroidRect(1200, 72, 1680, 148)),
                widthPx = 2880,
                edgeTolerancePx = tol,
            ),
        )
        assertEquals(
            0 to 320,
            resolveDesktopCaptionHorizontalInsets(
                rects = listOf(AndroidRect(1200, 72, 1680, 148), AndroidRect(2560, 72, 2880, 152)),
                widthPx = 2880,
                edgeTolerancePx = tol,
            ),
        )
        assertEquals(
            0 to 0,
            resolveDesktopCaptionHorizontalInsets(
                rects = listOf(AndroidRect(640, 0, 720, 60)),
                widthPx = 1360,
                edgeTolerancePx = tol,
                requireEdgeAnchored = true,
            ),
        )
        assertEquals(
            96 to 0,
            resolveDesktopCaptionHorizontalInsets(
                rects = listOf(AndroidRect(0, 0, 96, 60)),
                widthPx = 1360,
                edgeTolerancePx = tol,
                requireEdgeAnchored = true,
            ),
        )

        // 3. Overlapping (non-stacked) status bar + caption bar starting at y = 0 keeps topInset = 0.dp.
        val topFlushRects = listOf(AndroidRect(0, 0, 280, 96), AndroidRect(2592, 0, 2880, 96))
        assertTrue(hasTopFlushDesktopCaptionRects(topFlushRects, capTopPx = 96, widthPx = 2880, density = physicalDensity))
        val overlapping = computeCaptionMetrics(
            capTopPx = 96,
            statusTopPx = 48,
            startPx = 280,
            endPx = 288,
            density = physicalDensity,
            captionRectTopPx = 0,
            physicalDensity = physicalDensity,
            hasAuthoritativeTopZeroCaptionRect = true,
        )
        assertEquals(0.dp, overlapping.topInset)

        // 4. Narrow 400dp (800px at 2x) split-screen window with ~190dp (380px = 47.5%) app header clamps start to 35% (280px) instead of dropping to 0.
        val (narrowStart, narrowEnd) = resolveCaptionHorizontalInsets(
            rects = listOf(AndroidRect(0, 0, 380, 80), AndroidRect(512, 0, 800, 80)),
            widthPx = 800,
            isRtl = false,
            density = physicalDensity,
        )
        assertEquals(280, narrowStart)
        assertEquals(288, narrowEnd)

        // 5. Deep cutout (112px = 56.dp inside 152px capTop) and top-aligned buttons in a tall caption band ([72..120] in 184px) reserve full clearance.
        val deepCutout = computeCaptionMetrics(
            capTopPx = 152,
            statusTopPx = 72,
            cutoutTopPx = 112,
            startPx = 280,
            endPx = 288,
            density = physicalDensity,
        )
        assertEquals(56.dp, deepCutout.topInset)
        assertEquals(104.dp, deepCutout.height)

        assertEquals(
            72,
            resolveDesktopCaptionTopInsetPx(
                rects = listOf(AndroidRect(0, 72, 280, 120), AndroidRect(2560, 72, 2880, 120)),
                capTopPx = 184,
                widthPx = 2880,
                density = physicalDensity,
            ),
        )

        // 6. Fullscreen stacked statusBar + captionBar (76dp = 152px) with WM Shell full-height [0..152]
        // exclusion columns, merged statusTopPx == 0, or fullscreen AppHandle inside status bar must
        // lock topInset in physical status-bar pixels and expand strictly downward under zoom.
        val fullHeightStackedRects = listOf(AndroidRect(0, 0, 320, 152), AndroidRect(2560, 0, 2880, 152))
        assertFalse(hasTopFlushDesktopCaptionRects(fullHeightStackedRects, capTopPx = 152, widthPx = 2880, density = physicalDensity))

        val zoom125 = Density(density = 2.5f, fontScale = 1f)
        val stacked10 = computeCaptionMetrics(152, 56, 0, 320, 288, physicalDensity, physicalDensity = physicalDensity)
        val stacked125 = computeCaptionMetrics(152, 56, 0, 320, 288, zoom125, physicalDensity = physicalDensity)
        val stacked16 = computeCaptionMetrics(152, 56, 0, 320, 288, zoom16, physicalDensity = physicalDensity)
        assertEquals(56f, with(physicalDensity) { stacked10.topInset.toPx() }, 0.5f)
        assertEquals(56f, with(zoom125) { stacked125.topInset.toPx() }, 0.5f)
        assertEquals(56f, with(zoom16) { stacked16.topInset.toPx() }, 0.5f)
        assertTrue(with(zoom125) { stacked125.height.toPx() } > with(physicalDensity) { stacked10.height.toPx() })
        assertTrue(with(zoom16) { stacked16.height.toPx() } > with(zoom125) { stacked125.height.toPx() })

        val merged10 = computeCaptionMetrics(152, 0, 0, 320, 288, physicalDensity, physicalDensity = physicalDensity)
        val merged16 = computeCaptionMetrics(152, 0, 0, 320, 288, zoom16, physicalDensity = physicalDensity)
        assertEquals(56f, with(physicalDensity) { merged10.topInset.toPx() }, 0.5f)
        assertEquals(56f, with(zoom16) { merged16.topInset.toPx() }, 0.5f)
        assertTrue(with(zoom16) { merged16.height.toPx() } > with(physicalDensity) { merged10.height.toPx() })

        val appHandleRects = listOf(AndroidRect(1240, 0, 1640, 56))
        assertFalse(hasTopFlushDesktopCaptionRects(appHandleRects, capTopPx = 56, widthPx = 2880, density = physicalDensity))
        val appHandleZoomed = computeCaptionMetrics(56, 56, 0, 0, 288, zoom16, physicalDensity = physicalDensity)
        assertEquals(56f, with(zoom16) { appHandleZoomed.topInset.toPx() }, 0.5f)
    }
}
