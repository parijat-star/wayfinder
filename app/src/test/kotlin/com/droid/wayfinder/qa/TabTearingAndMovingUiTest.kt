// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Point
import android.view.Display
import android.view.DragEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.SavedStateHandle
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.withKeyDown
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.IntentGuard
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.ConnectedDisplays
import com.droid.wayfinder.data.DisplayTarget
import com.droid.wayfinder.data.EXTRA_TEAR_LAUNCH_SECRET
import com.droid.wayfinder.data.EXTRA_TEAR_SESSION_ID
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.SortKey
import com.droid.wayfinder.data.TabTransferRegistry
import com.droid.wayfinder.data.ViewMode
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.CONTEXT_SUBMENU_CARD_TAG
import com.droid.wayfinder.ui.DETACHED_TAB_GHOST_TAG
import com.droid.wayfinder.ui.MERGE_PREVIEW_TAB_TAG
import com.droid.wayfinder.ui.MenuEntry
import com.droid.wayfinder.ui.UiEvent
import com.droid.wayfinder.ui.WayfinderTabDragShadowBuilder
import com.droid.wayfinder.ui.buildTabClipDescription
import com.droid.wayfinder.ui.buildTransferredTabWindowIntent
import com.droid.wayfinder.ui.openTransferredTabWindow
import com.droid.wayfinder.ui.paletteCommands
import com.droid.wayfinder.ui.tabMenu
import com.droid.wayfinder.ui.theme.WayfinderTheme
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class TabTearingAndMovingUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val harnesses = mutableListOf<VmHarness>()

    private fun newHarness(extras: Map<String, Any?> = emptyMap()): VmHarness =
        VmHarness(extras).also { harnesses += it }

    @After
    fun tearDown() {
        ConnectedDisplays.overrideForTest = null
        TabTransferRegistry.resetForTest()
        harnesses.forEach { it.close() }
        harnesses.clear()
    }

    private fun idle(vararg hs: VmHarness) {
        rule.waitForIdle()
        hs.forEach { it.settle() }
        rule.waitForIdle()
    }

    @Test
    fun inStripMouseDragSmoothlyMovesTabBeforeThresholdAndSwapsAcrossNeighbors() {
        val h = newHarness()
        val alpha = h.dir("AlphaTab")
        val beta = h.dir("BetaTab")
        val gamma = h.dir("GammaTab")
        h.navigate(alpha.path)
        h.vm.newTab(beta.path, activate = false)
        h.vm.newTab(gamma.path, activate = false)
        idle(h)

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(h.vm)
            }
        }
        idle(h)

        val alphaNode = rule.onAllNodes(hasText("AlphaTab"))[0]
        val initialAlphaBounds = alphaNode.fetchSemanticsNode().boundsInRoot
        val betaBounds = rule.onAllNodes(hasText("BetaTab"))[0].fetchSemanticsNode().boundsInRoot
        val tabW = initialAlphaBounds.width

        // Start dragging AlphaTab rightward by 35% of tab width (below swap threshold) — AlphaTab MUST visibly move!
        alphaNode.performMouseInput {
            moveTo(Offset(width * 0.35f, height * 0.5f))
            press()
            moveBy(Offset(tabW * 0.35f, 0f))
        }
        rule.waitForIdle()

        val midDragBounds = rule.onAllNodes(hasText("AlphaTab"))[0].fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected dragged tab to visibly translate rightward during sub-threshold drag (before=${initialAlphaBounds.left}, mid=${midDragBounds.left})",
            midDragBounds.left > initialAlphaBounds.left + tabW * 0.2f,
        )
        assertEquals(listOf(alpha.path, beta.path, gamma.path), h.s.tabs.map { it.path })

        // Continue dragging past BetaTab's midpoint -> tabs swap live to [BetaTab, AlphaTab, GammaTab]!
        alphaNode.performMouseInput {
            moveBy(Offset(tabW * 0.85f, 0f))
        }
        idle(h)
        assertEquals(listOf(beta.path, alpha.path, gamma.path), h.s.tabs.map { it.path })

        alphaNode.performMouseInput {
            release()
        }
        idle(h)
        assertEquals(listOf(beta.path, alpha.path, gamma.path), h.s.tabs.map { it.path })

        // Clicking Close ('x') on AlphaTab closes it cleanly instead of initiating a drag.
        val closeAlphaMatcher = SemanticsMatcher("Close tab AlphaTab") { node ->
            node.config.getOrNull(SemanticsActions.OnClick)?.label == "Close tab AlphaTab"
        }
        rule.onNode(closeAlphaMatcher, useUnmergedTree = true).performMouseInput { click() }
        idle(h)
        assertEquals(listOf(beta.path, gamma.path), h.s.tabs.map { it.path })
    }

    @Test
    fun tearingTabOutShowsDetachedGhostRestoresOnEscapeAndPreservesFullStateOnSpawn() {
        val h = newHarness()
        val keepDir = h.dir("KeepFolder")
        val rootSub = h.dir("ParentHistory")
        val tearDir = h.dir("ParentHistory/TearFolder")
        val tearFile = h.file("ParentHistory/TearFolder/selected.txt", "important")

        h.navigate(keepDir.path)
        h.vm.newTab(rootSub.path, activate = true)
        h.navigate(tearDir.path)
        h.vm.setViewMode(ViewMode.Grid)
        h.vm.setSort(SortKey.Modified, asc = false)
        h.vm.click(tearFile.path, ctrl = false, shift = false)
        idle(h)

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(h.vm)
            }
        }
        idle(h)

        // 1. Pull TearFolder downward out of the tab strip, then press Escape -> must restore cleanly!
        val tearTabNode = rule.onAllNodes(hasText("TearFolder"))[0]
        tearTabNode.performMouseInput {
            moveTo(center)
            press()
            moveBy(Offset(12f, 0f))
            moveBy(Offset(0f, 160f))
        }
        rule.waitForIdle()

        assertEquals("Detached tab should hide from visibleTabs mid-drag", 1, h.s.visibleTabs.size)
        rule.onNodeWithTag(DETACHED_TAB_GHOST_TAG).assertIsDisplayed()

        rule.onAllNodes(isRoot())[0].performKeyInput { pressKey(Key.Escape) }
        idle(h)
        assertNull("Escape must clear detachedTabId", h.s.detachedTabId)
        assertEquals(2, h.s.visibleTabs.size)
        assertEquals(listOf(keepDir.path, tearDir.path), h.s.tabs.map { it.path })

        rule.onAllNodes(isRoot())[0].performMouseInput { release() }
        idle(h)

        // 2. Pull TearFolder downward out of the strip and release -> commits tear-off and spawns new window!
        h.events.clear()
        val tearTabAgain = rule.onAllNodes(hasText("TearFolder"))[0]
        tearTabAgain.performMouseInput {
            moveTo(center)
            press()
            moveBy(Offset(14f, 0f))
            moveBy(Offset(20f, 180f))
            release()
        }
        idle(h)

        assertEquals("Detached tab remains hidden in visibleTabs while awaiting claim", listOf(keepDir.path), h.s.visibleTabs.map { it.path })
        assertEquals("Source tabs remain backed in memory until claimForNewWindow runs", 2, h.s.tabs.size)
        val launchEv = h.events.filterIsInstance<UiEvent.LaunchTransferredTabWindow>().single()
        assertEquals(32, launchEv.launchSecret.length)

        // Spawned window claims the session via launchSecret and preserves back-history, Grid view, Modified desc sort, and selection!
        val spawned = newHarness(
            mapOf(
                BrowserViewModel.EXTRA_NEW_WINDOW to true,
                EXTRA_TEAR_SESSION_ID to launchEv.sessionId,
                EXTRA_TEAR_LAUNCH_SECRET to launchEv.launchSecret,
            ),
        )
        idle(h, spawned)
        assertEquals("Source window commits tab removal upon claimForNewWindow", listOf(keepDir.path), h.s.tabs.map { it.path })
        assertEquals(tearDir.path, spawned.s.active.path)
        assertTrue("Back history preserved across tear-off", spawned.s.active.canGoBack)
        assertEquals(rootSub.path, spawned.s.active.back.last())
        assertEquals(ViewMode.Grid, spawned.s.active.viewMode)
        assertEquals(SortKey.Modified, spawned.s.active.sortKey)
        assertFalse(spawned.s.active.sortAsc)
        assertEquals(setOf(tearFile.path), spawned.s.active.selection)

        // Replay from Android Recents (session already claimed, no EXTRA_PATH in PendingIntent) falls back safely to Recents!
        val recentsReplay = newHarness(
            mapOf(
                BrowserViewModel.EXTRA_NEW_WINDOW to true,
                EXTRA_TEAR_SESSION_ID to launchEv.sessionId,
                EXTRA_TEAR_LAUNCH_SECRET to launchEv.launchSecret,
            ),
        )
        idle(recentsReplay)
        assertEquals(FsPath.RECENTS_ROOT, recentsReplay.s.active.path)
    }

    @Test
    fun draggingTabsBetweenTwoWindowsShowsMergeSlotPreviewAndPromotesPrimaryOnLastTabMerge() {
        val winA = newHarness() // Primary window (secondaryWindow == false)
        val dirA1 = winA.dir("PrimaryOne")
        val dirA2 = winA.dir("PrimaryTwo")
        winA.navigate(dirA1.path)
        winA.vm.newTab(dirA2.path, activate = true)
        idle(winA)

        val dirB1 = winA.dir("SecondaryOne")
        val winB = newHarness(
            mapOf(
                BrowserViewModel.EXTRA_NEW_WINDOW to true,
                BrowserViewModel.EXTRA_PATH to dirB1.path,
            ),
        )
        assertTrue(winB.s.secondaryWindow)
        idle(winB)

        rule.setContent {
            WayfinderTheme(false) {
                Row(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxHeight()) { AppRoot(winA.vm) }
                    Box(Modifier.weight(1f).fillMaxHeight()) { AppRoot(winB.vm) }
                }
            }
        }
        idle(winA, winB)

        val primaryTwoNode = rule.onAllNodes(hasText("PrimaryTwo"))[0]
        val secondaryOneBounds = rule.onAllNodes(hasText("SecondaryOne"))[0].fetchSemanticsNode().boundsInRoot
        val primaryTwoBounds = primaryTwoNode.fetchSemanticsNode().boundsInRoot

        // Drag PrimaryTwo out of winA downward, then across into winB's tab strip before SecondaryOne!
        val dxToWinBStart = (secondaryOneBounds.left + 12f) - primaryTwoBounds.center.x
        primaryTwoNode.performMouseInput {
            moveTo(center)
            press()
            moveBy(Offset(0f, 120f))
            moveBy(Offset(dxToWinBStart, -120f))
        }
        rule.waitForIdle()
        assertTrue(
            "Expected live merge preview slot inside target window's tab strip",
            rule.onAllNodesWithTag(MERGE_PREVIEW_TAB_TAG).fetchSemanticsNodes().isNotEmpty(),
        )

        rule.onAllNodes(isRoot())[0].performMouseInput { release() }
        idle(winA, winB)

        assertEquals(listOf(dirA1.path), winA.s.tabs.map { it.path })
        assertEquals("PrimaryTwo inserted at slot 0 ahead of SecondaryOne", listOf(dirA2.path, dirB1.path), winB.s.tabs.map { it.path })

        // Edge case: Drag winA's LAST remaining tab (PrimaryOne) into winB -> winA finishes and winB promotes to Primary!
        winA.events.clear()
        val primaryOneNode = rule.onAllNodes(hasText("PrimaryOne"))[0]
        val p1Bounds = primaryOneNode.fetchSemanticsNode().boundsInRoot
        val secBoundsAfter = rule.onAllNodes(hasText("SecondaryOne"))[0].fetchSemanticsNode().boundsInRoot
        val dxLast = (secBoundsAfter.right - 8f) - p1Bounds.center.x
        primaryOneNode.performMouseInput {
            moveTo(center)
            press()
            moveBy(Offset(0f, 120f))
            moveBy(Offset(dxLast, -120f))
            release()
        }
        idle(winA, winB)

        assertTrue("Drained 1-tab source window must emit UiEvent.Finish", winA.events.any { it is UiEvent.Finish })
        assertFalse("Target secondary window must promote to primary session owner", winB.s.secondaryWindow)
        assertEquals(listOf(dirA2.path, dirB1.path, dirA1.path), winB.s.tabs.map { it.path })
        assertEquals(
            "Promoted window must persist all merged tabs into Settings",
            listOf(dirA2.path, dirB1.path, dirA1.path),
            Settings(winB.app).tabs,
        )
    }

    @Test
    fun contextMenuKeyboardShortcutsConnectedDisplaysAndDisconnectedMonitorRollbackWorkCleanly() {
        val displays = mutableListOf(
            DisplayTarget(Display.DEFAULT_DISPLAY, "Built-in display", 2560, 1600, 2.0f, isDefault = true),
            DisplayTarget(2, "DELL U2723QE", 1920, 1080, 1.0f, isDefault = false),
        )
        ConnectedDisplays.overrideForTest = { displays.toList() }

        val h = newHarness()
        val d1 = h.dir("TabOne")
        val d2 = h.dir("TabTwo")
        val d3 = h.dir("TabThree")
        h.navigate(d1.path)
        h.vm.newTab(d2.path, activate = true)
        h.vm.newTab(d3.path, activate = true)
        idle(h)

        // Register a second window residing on External Display 2.
        val mergedFromMenu = mutableListOf<String>()
        TabTransferRegistry.registerWindow(
            windowId = 777,
            displayId = 2,
            title = "Projects",
            tabCount = 2,
            isPicker = false,
            isPrimaryWindow = false,
            onMergeTab = { snap, _ ->
                mergedFromMenu += snap.path
                true
            },
        )

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(h.vm)
            }
        }
        idle(h)

        // Keyboard Ctrl+Shift+PageUp moves active TabThree left (index 2 -> 1); Ctrl+Shift+PageDown moves it back (1 -> 2).
        rule.onAllNodes(isRoot())[0].performKeyInput {
            withKeyDown(Key.CtrlLeft) {
                withKeyDown(Key.ShiftLeft) {
                    pressKey(Key.PageUp)
                }
            }
        }
        idle(h)
        assertEquals(listOf(d1.path, d3.path, d2.path), h.s.tabs.map { it.path })

        rule.onAllNodes(isRoot())[0].performKeyInput {
            withKeyDown(Key.CtrlLeft) {
                withKeyDown(Key.ShiftLeft) {
                    pressKey(Key.PageDown)
                }
            }
        }
        idle(h)
        assertEquals(listOf(d1.path, d2.path, d3.path), h.s.tabs.map { it.path })

        // Verify tabMenu items & submenus across connected displays and other windows.
        val tabThreeId = h.s.tabs[2].id
        val menuItems = tabMenu(h.vm, tabThreeId, windowId = 111, currentDisplayId = Display.DEFAULT_DISPLAY, connectedDisplays = displays)
            .filterIsInstance<MenuEntry.Item>()
        val labels = menuItems.map { it.label }
        assertTrue(labels.containsAll(listOf(
            "New tab to the right",
            "Duplicate tab",
            "Move tab left",
            "Move tab right",
            "Move tab to start",
            "Move tab to end",
            "Move tab to new window",
            "Open in new window",
            "Move tab to another window",
            "Move tab to display",
            "Close tab",
            "Close other tabs",
            "Close tabs to the right",
        )))

        // Move tab to start via menu item.
        menuItems.single { it.label == "Move tab to start" }.action()
        idle(h)
        assertEquals(listOf(d3.path, d1.path, d2.path), h.s.tabs.map { it.path })

        // Verify "Move tab to another window" submenu includes display disambiguation ("Projects (DELL U2723QE)").
        val otherWinSub = menuItems.single { it.label == "Move tab to another window" }.submenu!!.invoke()
            .filterIsInstance<MenuEntry.Item>()
        val targetWinItem = otherWinSub.single { it.label == "Projects (DELL U2723QE)" }
        targetWinItem.action()
        idle(h)
        assertEquals(listOf(d3.path), mergedFromMenu)
        assertEquals(listOf(d1.path, d2.path), h.s.tabs.map { it.path })

        // Verify Command Palette also exposes connected-display & cross-window commands.
        val palCmds = paletteCommands(h.vm, h.s, windowId = 111, currentDisplayId = Display.DEFAULT_DISPLAY, connectedDisplays = displays)
        assertTrue(palCmds.any { it.name == "Move tab to display: DELL U2723QE" })
        assertTrue(palCmds.any { it.name == "Move tab to window: Projects (DELL U2723QE)" })

        // Edge case: Unplugging DELL U2723QE right before openTransferredTabWindow executes rolls back tab with zero loss!
        val hRollback = newHarness(mapOf(BrowserViewModel.EXTRA_NEW_WINDOW to true))
        val rA = hRollback.dir("RollA")
        val rB = hRollback.dir("RollB")
        hRollback.navigate(rA.path)
        hRollback.vm.newTab(rB.path, activate = true)
        idle(hRollback)
        assertEquals(2, hRollback.s.tabs.size)
        hRollback.events.clear()
        val tabBId = hRollback.s.activeId
        assertTrue(hRollback.vm.moveTabToDisplay(tabBId, targetDisplayId = 2))
        val pendingEv = hRollback.events.filterIsInstance<UiEvent.LaunchTransferredTabWindow>().single()
        assertEquals(1, hRollback.s.visibleTabs.size) // Provisionally hidden while awaiting claim
        assertEquals(2, hRollback.s.tabs.size)

        // Yank Display 2 before Activity start!
        displays.removeAll { it.displayId == 2 }
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(openTransferredTabWindow(ctx, pendingEv))
        idle(hRollback)
        assertNull(hRollback.s.detachedTabId)
        assertEquals("Disconnected target display must restore tab to source window", listOf(rA.path, rB.path), hRollback.s.visibleTabs.map { it.path })
        assertEquals(listOf(rA.path, rB.path), hRollback.s.tabs.map { it.path })

        // Security check: Tear intent NEVER embeds IntentGuard.EXTRA_TOKEN or plaintext EXTRA_PATH, and ClipDescription is neutral.
        val tearIntent = buildTransferredTabWindowIntent(
            ctx,
            "0123456789abcdef0123456789abcdef",
            "fedcba9876543210fedcba9876543210",
        )
        assertNull("Tear PendingIntent must never embed IntentGuard.EXTRA_TOKEN", tearIntent.getStringExtra(IntentGuard.EXTRA_TOKEN))
        assertNull("Tear PendingIntent must never embed plaintext EXTRA_PATH", tearIntent.getStringExtra(BrowserViewModel.EXTRA_PATH))
        val neutralDesc = buildTabClipDescription("0123456789abcdef0123456789abcdef")
        assertEquals("Wayfinder Tab", neutralDesc.label.toString())
        assertNull("ClipDescription must not carry extras", neutralDesc.extras)

        // Shadow check: WayfinderTabDragShadowBuilder renders valid mini-window preview pixels.
        val shadow = WayfinderTabDragShadowBuilder(ctx, "Downloads")
        val size = Point()
        val touch = Point()
        shadow.onProvideShadowMetrics(size, touch)
        assertTrue(size.x > 0 && size.y > 0)
        val bmp = Bitmap.createBitmap(size.x, size.y, Bitmap.Config.ARGB_8888)
        shadow.onDrawShadow(Canvas(bmp))
        var drawnPixels = 0
        for (y in 0 until bmp.height step 3) {
            for (x in 0 until bmp.width step 3) {
                if (bmp.getPixel(x, y) != 0) drawnPixels++
            }
        }
        assertTrue("Expected mini-window tab drag shadow pixels, got $drawnPixels", drawnPixels > 50)
    }

    private fun obtainCrossActivityDragEvent(
        action: Int,
        x: Float,
        y: Float,
        description: ClipDescription?,
        clipData: ClipData?,
        result: Boolean = false,
    ): DragEvent {
        // Construct an Android DragEvent with localState = null (exact cross-Activity WindowManager behavior).
        val m = DragEvent::class.java.declaredMethods
            .filter { it.name == "obtain" && it.parameterCount >= 6 }
            .maxBy { it.parameterCount }
        m.isAccessible = true
        val args = arrayOfNulls<Any>(m.parameterCount)
        m.parameterTypes.forEachIndexed { idx, p ->
            args[idx] = when {
                idx == 0 && p == Int::class.javaPrimitiveType -> action
                idx == 1 && p == Float::class.javaPrimitiveType -> x
                idx == 2 && p == Float::class.javaPrimitiveType -> y
                p == Float::class.javaPrimitiveType -> 0f
                p == Int::class.javaPrimitiveType -> 0
                p == ClipDescription::class.java -> description
                p == ClipData::class.java -> clipData
                p == Boolean::class.javaPrimitiveType -> result
                else -> null // localState = null, surface/permissions = null
            }
        }
        return m.invoke(null, *args) as DragEvent
    }

    @Test
    fun touchDragAvoidsMenuFlashCrossActivityDragMergesWithNullLocalStateAndHoverExpandsAlignedSubmenu() {
        val targetWin = newHarness()
        val dTarget1 = targetWin.dir("WinOne")
        val dTarget2 = targetWin.dir("WinTwo")
        targetWin.navigate(dTarget1.path)
        targetWin.vm.newTab(dTarget2.path, activate = true)
        idle(targetWin)

        val sourceWin = newHarness(mapOf(BrowserViewModel.EXTRA_NEW_WINDOW to true))
        val dIncoming = sourceWin.dir("IncomingTab")
        val dRemaining = sourceWin.dir("RemainingTab")
        sourceWin.navigate(dIncoming.path)
        sourceWin.vm.newTab(dRemaining.path, activate = true)
        idle(sourceWin)

        var hostView: View? = null
        rule.setContent {
            hostView = LocalView.current
            WayfinderTheme(false) {
                AppRoot(targetWin.vm)
            }
        }
        idle(targetWin)

        // 1. Touch press-and-drag well below 400ms longPressTimeoutMillis reorders tabs WITHOUT opening the context menu!
        val winOneNode = rule.onAllNodes(hasText("WinOne"))[0]
        val winOneWidth = winOneNode.fetchSemanticsNode().boundsInRoot.width
        winOneNode.performTouchInput {
            down(center)
            advanceEventTime(160L)
            moveBy(Offset(winOneWidth * 1.15f, 0f))
        }
        rule.waitForIdle()
        assertTrue(
            "Touch tab drag must NOT flash the tab context menu before longPressTimeoutMillis",
            rule.onAllNodes(hasText("New tab to the right")).fetchSemanticsNodes().isEmpty(),
        )
        assertEquals(listOf(dTarget2.path, dTarget1.path), targetWin.s.tabs.map { it.path })
        rule.onAllNodes(isRoot())[0].performTouchInput { up() }
        idle(targetWin)

        // 2. Real Android cross-Activity DragEvent stream (with localState == null!) merges into existing window!
        val incomingTabId = sourceWin.s.tabs.first { it.path == dIncoming.path }.id
        val snap = sourceWin.vm.snapshotTabForTransfer(incomingTabId, willDrainWindow = false)!!
        sourceWin.vm.setDetachedTab(incomingTabId)
        val session = TabTransferRegistry.startDragSession(
            sourceWindowId = 999_001,
            sourceTabId = incomingTabId,
            tabTitle = "IncomingTab",
            snapshot = snap,
            canSpawnStandaloneWindow = true,
            sourceDisplayId = Display.DEFAULT_DISPLAY,
            onCommitSource = { sourceWin.vm.commitDetachedTab(incomingTabId) },
            onRestoreSource = { sourceWin.vm.setDetachedTab(null) },
        )
        val desc = buildTabClipDescription(session.sessionId)
        val clip = ClipData(desc, ClipData.Item(null as CharSequence?))
        val view = hostView!!

        rule.runOnUiThread {
            assertTrue(
                "Target window AppRoot must subscribe to cross-Activity tab DragEvent even when localState == null",
                view.dispatchDragEvent(obtainCrossActivityDragEvent(DragEvent.ACTION_DRAG_STARTED, 0f, 0f, desc, null)),
            )
            // Hover at x = 640px, y = 260px (squarely over FolderView's externalDrop modifier!) -> must NOT be stolen by FileList!
            view.dispatchDragEvent(obtainCrossActivityDragEvent(DragEvent.ACTION_DRAG_LOCATION, 640f, 260f, desc, null))
        }
        rule.waitForIdle()
        assertTrue(
            "Hovering cross-Activity tab drag over FolderView must display MergePreviewTab",
            rule.onAllNodesWithTag(MERGE_PREVIEW_TAB_TAG).fetchSemanticsNodes().isNotEmpty(),
        )

        var dropAccepted = false
        rule.runOnUiThread {
            dropAccepted = view.dispatchDragEvent(obtainCrossActivityDragEvent(DragEvent.ACTION_DROP, 640f, 260f, desc, clip))
            view.dispatchDragEvent(obtainCrossActivityDragEvent(DragEvent.ACTION_DRAG_ENDED, 0f, 0f, null, null, result = dropAccepted))
        }
        idle(targetWin, sourceWin)
        assertTrue("Existing window must accept cross-Activity tab ACTION_DROP over FolderView", dropAccepted)
        // At x = 640px (over FolderView, between WinTwo's and WinOne's horizontal midpoints), IncomingTab merges into slot 1.
        assertEquals(listOf(dTarget2.path, dIncoming.path, dTarget1.path), targetWin.s.tabs.map { it.path })
        assertEquals(listOf(dRemaining.path), sourceWin.s.tabs.map { it.path })

        // 3. Hovering over "Move tab to another window" expands the side-by-side submenu aligned with the parent item!
        val mergedIntoOther = mutableListOf<String>()
        TabTransferRegistry.registerWindow(
            windowId = 888_002,
            displayId = Display.DEFAULT_DISPLAY,
            title = "DownloadsWindow",
            tabCount = 2,
            isPicker = false,
            isPrimaryWindow = false,
            onMergeTab = { transferred, _ ->
                mergedIntoOther += transferred.path
                true
            },
        )

        rule.onAllNodes(hasText("IncomingTab"))[0].performMouseInput { rightClick(center) }
        idle(targetWin)

        val moveOtherRow = rule.onNodeWithText("Move tab to another window").assertIsDisplayed()
        val parentRowBounds = moveOtherRow.fetchSemanticsNode().boundsInRoot
        // Hover over "Move tab to another window" WITHOUT clicking!
        moveOtherRow.performMouseInput { moveTo(center) }
        idle(targetWin)

        val subCardBounds = rule.onNodeWithTag(CONTEXT_SUBMENU_CARD_TAG).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val childItemNode = rule.onNodeWithText("DownloadsWindow").assertIsDisplayed()
        val childRowBounds = childItemNode.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Submenu first item top (${childRowBounds.top}) should align vertically with parent row top (${parentRowBounds.top})",
            abs(childRowBounds.top - parentRowBounds.top) <= 24f,
        )
        assertTrue(
            "Submenu (${subCardBounds.left}) should expand horizontally beside parent item (${parentRowBounds.right})",
            subCardBounds.left >= parentRowBounds.right - 16f || subCardBounds.right <= parentRowBounds.left + 16f,
        )

        childItemNode.performClick()
        idle(targetWin)
        assertEquals(listOf(dIncoming.path), mergedIntoOther)
        assertEquals(listOf(dTarget2.path, dTarget1.path), targetWin.s.tabs.map { it.path })
    }

    @Test
    fun reviewBlockersRtlMenuKeyboardDualPaneSearchSelectionOnNewIntentAndProcessDeathWorkCleanly() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()

        // 1. MainActivity.routeNewIntent adopts transferred tab on multi-window cap & rejects forged secrets!
        val hSrc = newHarness()
        val dKeep = hSrc.dir("SrcKeep")
        val dTear = hSrc.dir("SrcTear")
        hSrc.navigate(dKeep.path)
        hSrc.vm.newTab(dTear.path, activate = true)
        idle(hSrc)

        val hCapTarget = newHarness(mapOf(BrowserViewModel.EXTRA_NEW_WINDOW to true))
        val dCapInitial = hSrc.dir("CapInitial")
        hCapTarget.navigate(dCapInitial.path)
        idle(hCapTarget)

        hSrc.events.clear()
        val tearId = hSrc.s.activeId
        assertTrue(hSrc.vm.moveTabToNewWindow(tearId))
        val tearEv = hSrc.events.filterIsInstance<UiEvent.LaunchTransferredTabWindow>().single()
        assertEquals("Deferred commit keeps tab in memory until claimed", 2, hSrc.s.tabs.size)

        // Forged secret must fail and leave both source & target untouched.
        val forgedIntent = buildTransferredTabWindowIntent(ctx, tearEv.sessionId, "00000000000000000000000000000000")
        assertFalse(MainActivity.routeNewIntent(ctx, forgedIntent, hCapTarget.vm))
        assertEquals(listOf(dCapInitial.path), hCapTarget.s.tabs.map { it.path })
        assertEquals(2, hSrc.s.tabs.size)

        // Genuine secret delivered via onNewIntent adopts the tab and commits source removal!
        val genuineIntent = buildTransferredTabWindowIntent(ctx, tearEv.sessionId, tearEv.launchSecret)
        assertTrue(MainActivity.routeNewIntent(ctx, genuineIntent, hCapTarget.vm))
        idle(hSrc, hCapTarget)
        assertEquals(listOf(dKeep.path), hSrc.s.tabs.map { it.path })
        assertEquals(listOf(dCapInitial.path, dTear.path), hCapTarget.s.tabs.map { it.path })

        // 2. Process-death SavedStateHandle restoration after primary promotion & secondary tab persistence!
        val dPromo1 = hSrc.dir("PromoOne")
        val dPromo2 = hSrc.dir("PromoTwo")
        val promoSnap = hSrc.vm.snapshotTabForTransfer(hSrc.s.activeId, willDrainWindow = true)!!.copy(path = dPromo1.path)
        val promoSession = TabTransferRegistry.createDirectNewWindowSession(promoSnap)
        val promoHandle = SavedStateHandle(
            mapOf(
                BrowserViewModel.EXTRA_NEW_WINDOW to true,
                BrowserViewModel.EXTRA_PATH to dKeep.path,
                EXTRA_TEAR_SESSION_ID to promoSession.sessionId,
                EXTRA_TEAR_LAUNCH_SECRET to promoSession.launchSecret,
            ),
        )
        val vmPromoted = BrowserViewModel(hSrc.app, promoHandle)
        hSrc.settle()
        assertFalse("Promoted window must clear secondaryWindow", vmPromoted.state.value.secondaryWindow)
        assertEquals(false, promoHandle.get<Boolean>(BrowserViewModel.EXTRA_NEW_WINDOW))
        assertNull("One-shot EXTRA_PATH must be cleared from SavedStateHandle", promoHandle.get<String>(BrowserViewModel.EXTRA_PATH))
        assertNull("One-shot EXTRA_TEAR_SESSION_ID must be cleared", promoHandle.get<String>(EXTRA_TEAR_SESSION_ID))
        assertNull("One-shot EXTRA_TEAR_LAUNCH_SECRET must be cleared", promoHandle.get<String>(EXTRA_TEAR_LAUNCH_SECRET))

        vmPromoted.newTab(dPromo2.path, activate = true)
        hSrc.settle()
        assertEquals(listOf(dPromo1.path, dPromo2.path), Settings(hSrc.app).tabs)

        // Recreating with the exact same SavedStateHandle after process death must restore BOTH persisted tabs!
        val vmRecreatedAfterDeath = BrowserViewModel(hSrc.app, promoHandle)
        hSrc.settle()
        assertFalse(vmRecreatedAfterDeath.state.value.secondaryWindow)
        assertEquals(listOf(dPromo1.path, dPromo2.path), vmRecreatedAfterDeath.state.value.tabs.map { it.path })

        // Secondary window SavedStateHandle also preserves multi-tab state across process death!
        val secHandle = SavedStateHandle(
            mapOf(
                BrowserViewModel.EXTRA_NEW_WINDOW to true,
                BrowserViewModel.EXTRA_PATH to dKeep.path,
            ),
        )
        val vmSec = BrowserViewModel(hSrc.app, secHandle)
        hSrc.settle()
        vmSec.newTab(dTear.path, activate = true)
        hSrc.settle()
        val vmSecRecreated = BrowserViewModel(hSrc.app, secHandle)
        hSrc.settle()
        assertTrue(vmSecRecreated.state.value.secondaryWindow)
        assertEquals(listOf(dKeep.path, dTear.path), vmSecRecreated.state.value.tabs.map { it.path })

        // 3. Dual-pane 1-tab window preserves right pane on close/tear & snapshots rightActive pane!
        val hDual = newHarness(mapOf(BrowserViewModel.EXTRA_NEW_WINDOW to true))
        val dLeft = hDual.dir("DualLeft")
        val dRight = hDual.dir("DualRight")
        hDual.navigate(dLeft.path)
        hDual.vm.toggleDualPane()
        hDual.vm.activatePane(right = true)
        idle(hDual)
        assertTrue(hDual.s.dualPane)
        assertTrue(hDual.s.rightActive)
        hDual.navigate(dRight.path)
        idle(hDual)
        assertEquals(dLeft.path, hDual.s.tabs.single().path)
        assertEquals(dRight.path, hDual.s.secondary?.path)

        val rightSnap = hDual.vm.snapshotTabForTransfer(hDual.s.active.id, willDrainWindow = false)!!
        assertEquals("snapshotTabForTransfer must support active secondary pane", dRight.path, rightSnap.path)

        hDual.events.clear()
        hDual.vm.closeTab(hDual.s.tabs.single().id)
        idle(hDual)
        assertFalse("Closing sole left tab in dual-pane must NOT finish window", hDual.events.any { it is UiEvent.Finish })
        assertFalse("Right pane promotes to main tab strip", hDual.s.dualPane)
        assertEquals(listOf(dRight.path), hDual.s.tabs.map { it.path })

        // 4. Subdirectory selection inside search results survives tab transfer!
        val hSearch = newHarness(mapOf(BrowserViewModel.EXTRA_NEW_WINDOW to true))
        val searchRoot = hSearch.dir("SearchRoot")
        hSearch.dir("SearchRoot/SubFolder")
        val nestedMatch = hSearch.file("SearchRoot/SubFolder/nested_hit.txt", "needle")
        hSearch.navigate(searchRoot.path)
        hSearch.vm.setQuery("nested_hit")
        hSearch.until(what = "recursive search result") {
            hSearch.s.active.searchResults?.any { it.path == nestedMatch.path } == true
        }
        idle(hSearch)
        hSearch.vm.click(nestedMatch.path, ctrl = false, shift = false)
        assertEquals(setOf(nestedMatch.path), hSearch.s.active.selection)

        val searchSnap = hSearch.vm.snapshotTabForTransfer(hSearch.s.activeId, willDrainWindow = false)!!
        val hSearchTarget = newHarness(mapOf(BrowserViewModel.EXTRA_NEW_WINDOW to true))
        hSearchTarget.vm.adoptTransferredTab(searchSnap)
        idle(hSearchTarget)
        assertEquals(
            "Subdirectory selection in searchResults must survive load(keepSelection = true)",
            setOf(nestedMatch.path),
            hSearchTarget.s.active.selection,
        )

        // 5. RTL tab strip & visual Ctrl+Shift+PageUp / PageDown + MenuHost single-line width & keyboard navigation!
        val hRtl = newHarness(mapOf(BrowserViewModel.EXTRA_NEW_WINDOW to true))
        val rtl0 = hRtl.dir("RtlZero")
        val rtl1 = hRtl.dir("RtlOne")
        val rtl2 = hRtl.dir("RtlTwo")
        hRtl.navigate(rtl0.path)
        hRtl.vm.newTab(rtl1.path, activate = true)
        hRtl.vm.newTab(rtl2.path, activate = false) // Active tab is rtl1 at index 1
        idle(hRtl)

        val mergedViaKeyboardSubmenu = mutableListOf<String>()
        TabTransferRegistry.registerWindow(
            windowId = 555_001,
            displayId = Display.DEFAULT_DISPLAY,
            title = "KeyboardTargetWin",
            tabCount = 1,
            isPicker = false,
            isPrimaryWindow = false,
            onMergeTab = { snap, _ ->
                mergedViaKeyboardSubmenu += snap.path
                true
            },
        )

        rule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                WayfinderTheme(false) {
                    AppRoot(hRtl.vm)
                }
            }
        }
        idle(hRtl)

        // In RTL, index 0 is rightmost and index 2 is leftmost:
        // Ctrl+Shift+PageUp ("visual left") moves active rtl1 from index 1 -> index 2!
        rule.onAllNodes(isRoot())[0].performKeyInput {
            withKeyDown(Key.CtrlLeft) {
                withKeyDown(Key.ShiftLeft) {
                    pressKey(Key.PageUp)
                }
            }
        }
        idle(hRtl)
        assertEquals(listOf(rtl0.path, rtl2.path, rtl1.path), hRtl.s.tabs.map { it.path })

        // Ctrl+Shift+PageDown ("visual right") moves active rtl1 back from index 2 -> index 1!
        rule.onAllNodes(isRoot())[0].performKeyInput {
            withKeyDown(Key.CtrlLeft) {
                withKeyDown(Key.ShiftLeft) {
                    pressKey(Key.PageDown)
                }
            }
        }
        idle(hRtl)
        assertEquals(listOf(rtl0.path, rtl1.path, rtl2.path), hRtl.s.tabs.map { it.path })

        // Open tab context menu via right-click on RtlOne:
        // Verify "Move tab to new window" renders on a single line (48dp = 96px at xhdpi, never > 116px 2-line wrap),
        // and navigate into "Move tab to another window" -> "KeyboardTargetWin" purely via keyboard!
        rule.onAllNodes(hasText("RtlOne"))[0].performMouseInput { rightClick(center) }
        idle(hRtl)

        val moveNewWinRow = rule.onNodeWithText("Move tab to new window").assertIsDisplayed()
        val moveNewWinHeightPx = moveNewWinRow.fetchSemanticsNode().boundsInRoot.height
        assertTrue(
            "Expected single-line menu row height (~96px at xhdpi), got $moveNewWinHeightPx",
            moveNewWinHeightPx <= 112f,
        )

        // Arrow down to "Move tab to another window" (9th enabled item -> 8 Down presses from index 0):
        // Enabled items on index 1 of 3:
        // 0: New tab to the right
        // 1: Duplicate tab
        // 2: Move tab left
        // 3: Move tab right
        // 4: Move tab to start
        // 5: Move tab to end
        // 6: Move tab to new window
        // 7: Open in new window
        // 8: Move tab to another window (has submenu!)
        moveNewWinRow.performKeyInput {
            repeat(8) { pressKey(Key.DirectionDown) }
            // In RTL, submenu expands visually to the LEFT (DirectionLeft opens submenu, DirectionRight closes it)!
            pressKey(Key.DirectionLeft)
        }
        idle(hRtl)
        rule.onNodeWithTag(CONTEXT_SUBMENU_CARD_TAG).assertIsDisplayed()
        rule.onNodeWithText("KeyboardTargetWin").assertIsDisplayed()

        // Press DirectionRight to collapse submenu back to parent, then DirectionLeft + Enter to invoke child!
        moveNewWinRow.performKeyInput {
            pressKey(Key.DirectionRight)
        }
        idle(hRtl)
        assertTrue(rule.onAllNodesWithTag(CONTEXT_SUBMENU_CARD_TAG).fetchSemanticsNodes().isEmpty())

        moveNewWinRow.performKeyInput {
            pressKey(Key.DirectionLeft)
        }
        idle(hRtl)
        moveNewWinRow.performKeyInput {
            pressKey(Key.Enter)
        }
        idle(hRtl)
        assertEquals(listOf(rtl1.path), mergedViaKeyboardSubmenu)
        assertEquals(listOf(rtl0.path, rtl2.path), hRtl.s.tabs.map { it.path })
    }

    @Test
    fun round2PickerSelfDeliveryRecreateRtlMergeSlotAndDualPaneCtrlWWorkCleanly() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ConnectedDisplays.overrideForTest = {
            listOf(
                DisplayTarget(Display.DEFAULT_DISPLAY, "Built-in", 2560, 1600, 2.0f, isDefault = true),
                DisplayTarget(2, "External", 1920, 1080, 1.0f, isDefault = false),
            )
        }

        // 1a. Picker window receiving onNewIntent NEVER drops the source tab!
        val hMulti = newHarness(mapOf(BrowserViewModel.EXTRA_NEW_WINDOW to true))
        val pKeep = hMulti.dir("KeepOnPickerCap")
        val pTear = hMulti.dir("TearOnPickerCap")
        hMulti.navigate(pKeep.path)
        hMulti.vm.newTab(pTear.path, activate = true)
        idle(hMulti)

        val hPicker = newHarness(mapOf(BrowserViewModel.EXTRA_PICKER to true))
        idle(hPicker)

        hMulti.events.clear()
        assertTrue(hMulti.vm.moveTabToNewWindow(hMulti.s.activeId))
        val pickerTearEv = hMulti.events.filterIsInstance<UiEvent.LaunchTransferredTabWindow>().single()
        assertEquals(1, hMulti.s.visibleTabs.size)

        val pickerCapIntent = buildTransferredTabWindowIntent(ctx, pickerTearEv.sessionId, pickerTearEv.launchSecret)
        assertTrue(MainActivity.routeNewIntent(ctx, pickerCapIntent, hPicker.vm))
        idle(hMulti, hPicker)
        assertNull("Source tab must be restored immediately when onNewIntent hits a picker window", hMulti.s.detachedTabId)
        assertEquals(listOf(pKeep.path, pTear.path), hMulti.s.tabs.map { it.path })

        // 1b. 1-tab source window self-delivery on moveTabToDisplay restores tab in-place WITHOUT emitting Finish!
        val hSingle = newHarness(mapOf(BrowserViewModel.EXTRA_NEW_WINDOW to true))
        val dSolo = hSingle.dir("SoloDisplayTab")
        hSingle.navigate(dSolo.path)
        idle(hSingle)

        hSingle.events.clear()
        assertTrue(hSingle.vm.moveTabToDisplay(hSingle.s.activeId, targetDisplayId = 2))
        val selfTearEv = hSingle.events.filterIsInstance<UiEvent.LaunchTransferredTabWindow>().single()
        val selfIntent = buildTransferredTabWindowIntent(ctx, selfTearEv.sessionId, selfTearEv.launchSecret)
        assertTrue(MainActivity.routeNewIntent(ctx, selfIntent, hSingle.vm))
        idle(hSingle)
        assertFalse("Self-delivery on 1-tab window must NEVER finish the window", hSingle.events.any { it is UiEvent.Finish })
        assertNull(hSingle.s.detachedTabId)
        assertEquals(listOf(dSolo.path), hSingle.s.tabs.map { it.path })

        // 2. Dual-pane Ctrl+W closes the active right pane rather than the unfocused left tab, AND
        //    RTL cross-window merge preview + drop stays locked at slot 1 without shifting when MergePreviewTab renders!
        val hRtlHost = newHarness()
        val dRtlA = hRtlHost.dir("RtlAlpha")
        val dRtlB = hRtlHost.dir("RtlBeta")
        val dDualRight = hRtlHost.dir("RtlRightPane")
        hRtlHost.file("RtlRightPane/right_doc.txt", "abc")
        hRtlHost.navigate(dRtlA.path)
        hRtlHost.vm.newTab(dRtlB.path, activate = false)
        hRtlHost.vm.toggleDualPane()
        hRtlHost.vm.activatePane(right = true)
        hRtlHost.navigate(dDualRight.path)
        idle(hRtlHost)
        assertTrue(hRtlHost.s.dualPane && hRtlHost.s.rightActive)

        val hSec = newHarness(
            mapOf(
                BrowserViewModel.EXTRA_NEW_WINDOW to true,
                BrowserViewModel.EXTRA_PATH to dSolo.path,
            ),
        )
        val dRtlIncoming = hSec.dir("RtlIncoming")
        hSec.vm.newTab(dRtlIncoming.path, activate = true)
        idle(hSec)

        var hostView: View? = null
        val mountRtlHost = androidx.compose.runtime.mutableStateOf(true)
        val mountSec = androidx.compose.runtime.mutableStateOf(false)
        rule.setContent {
            hostView = LocalView.current
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                WayfinderTheme(false) {
                    Row(Modifier.fillMaxSize()) {
                        if (mountRtlHost.value) {
                            Box(Modifier.weight(1f).fillMaxHeight()) { AppRoot(hRtlHost.vm) }
                        }
                        if (mountSec.value) {
                            Box(Modifier.weight(1f).fillMaxHeight()) { AppRoot(hSec.vm) }
                        }
                    }
                }
            }
        }
        idle(hRtlHost)

        // Focus the right dual-pane item and press Ctrl+W -> must close right pane and keep both RtlAlpha & RtlBeta!
        rule.onNodeWithText("right_doc.txt").performClick()
        idle(hRtlHost)
        assertTrue(hRtlHost.s.rightActive)
        rule.onNodeWithText("right_doc.txt").performKeyInput {
            withKeyDown(Key.CtrlLeft) {
                pressKey(Key.W)
            }
        }
        idle(hRtlHost)
        assertFalse(
            "Ctrl+W with rightActive must close dual-pane right pane (rightActive=${hRtlHost.s.rightActive}, tabs=${hRtlHost.s.tabs.map { it.path }})",
            hRtlHost.s.dualPane,
        )
        assertEquals(listOf(dRtlA.path, dRtlB.path), hRtlHost.s.tabs.map { it.path })

        mountSec.value = true
        idle(hRtlHost, hSec)

        // Simulate Activity configuration recreation on Primary hRtlHost while Secondary hSec stays mounted:
        rule.activity.let { act ->
            val f = android.app.Activity::class.java.getDeclaredField("mChangingConfigurations")
            f.isAccessible = true
            f.setBoolean(act, true)
            mountRtlHost.value = false
            rule.waitForIdle()
            assertFalse("Secondary window must NOT promote to primary during config change", !hSec.s.secondaryWindow)
            assertEquals(listOf(dRtlA.path, dRtlB.path), Settings(hRtlHost.app).tabs)
            f.setBoolean(act, false)
            mountRtlHost.value = true
            rule.waitForIdle()
        }
        idle(hRtlHost, hSec)
        assertFalse("Recreated primary window must remain primary", hRtlHost.s.secondaryWindow)
        assertTrue("Secondary window must remain secondary", hSec.s.secondaryWindow)
        assertEquals(listOf(dRtlA.path, dRtlB.path), Settings(hRtlHost.app).tabs)

        // Test RTL cross-window merge slot stability across multiple ACTION_DRAG_LOCATION frames + ACTION_DROP:
        // In RTL, RtlAlpha (index 0) is to the RIGHT of RtlBeta (index 1). Boundary between them targets slot 1!
        val alphaBounds = rule.onAllNodes(hasText("RtlAlpha"))[0].fetchSemanticsNode().boundsInRoot
        val betaBounds = rule.onAllNodes(hasText("RtlBeta"))[0].fetchSemanticsNode().boundsInRoot
        assertTrue("In RTL, index 0 (${alphaBounds.left}) must sit right of index 1 (${betaBounds.left})", alphaBounds.left > betaBounds.left)
        val boundaryX = (betaBounds.right + alphaBounds.left) * 0.5f

        val incId = hSec.s.tabs.first { it.path == dRtlIncoming.path }.id
        val incSnap = hSec.vm.snapshotTabForTransfer(incId, willDrainWindow = false)!!
        hSec.vm.setDetachedTab(incId)
        val rtlDragSession = TabTransferRegistry.startDragSession(
            sourceWindowId = 999_777,
            sourceTabId = incId,
            tabTitle = "RtlIncoming",
            snapshot = incSnap,
            canSpawnStandaloneWindow = true,
            sourceDisplayId = Display.DEFAULT_DISPLAY,
            onCommitSource = { hSec.vm.commitDetachedTab(incId) },
            onRestoreSource = { hSec.vm.setDetachedTab(null) },
        )
        val desc = buildTabClipDescription(rtlDragSession.sessionId)
        val clip = ClipData(desc, ClipData.Item(null as CharSequence?))
        val view = hostView!!

        // Frame 1: ACTION_DRAG_STARTED + first ACTION_DRAG_LOCATION spawns MergePreviewTab
        rule.runOnUiThread {
            assertTrue(view.dispatchDragEvent(obtainCrossActivityDragEvent(DragEvent.ACTION_DRAG_STARTED, 0f, 0f, desc, null)))
            view.dispatchDragEvent(obtainCrossActivityDragEvent(DragEvent.ACTION_DRAG_LOCATION, boundaryX, 200f, desc, null))
        }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithTag(MERGE_PREVIEW_TAB_TAG).fetchSemanticsNodes().isNotEmpty())

        // Frame 2: Second ACTION_DRAG_LOCATION at the EXACT SAME boundaryX AFTER MergePreviewTab expanded Row leftward + ACTION_DROP!
        var rtlDropped = false
        rule.runOnUiThread {
            view.dispatchDragEvent(obtainCrossActivityDragEvent(DragEvent.ACTION_DRAG_LOCATION, boundaryX, 200f, desc, null))
        }
        rule.waitForIdle()
        rule.runOnUiThread {
            rtlDropped = view.dispatchDragEvent(obtainCrossActivityDragEvent(DragEvent.ACTION_DROP, boundaryX, 200f, desc, clip))
            view.dispatchDragEvent(obtainCrossActivityDragEvent(DragEvent.ACTION_DRAG_ENDED, 0f, 0f, null, null, result = rtlDropped))
        }
        idle(hRtlHost, hSec)
        assertTrue(rtlDropped)
        assertEquals(
            "RTL cross-window merge at slot 1 boundary must insert between RtlAlpha and RtlBeta without shifting to slot 0",
            listOf(dRtlA.path, dRtlIncoming.path, dRtlB.path),
            hRtlHost.s.tabs.map { it.path },
        )
    }
}
