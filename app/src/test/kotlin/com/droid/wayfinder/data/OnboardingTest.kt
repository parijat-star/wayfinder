// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingTest {

    @Test
    fun freshInstallWithoutFileAccessWalksFullOnboardingFlow() {
        var state = OnboardingState.startInitial(hasFileAccess = false)
        assertEquals(OnboardingPhase.Welcome, state.phase)
        assertTrue(state.isActive)
        assertFalse(state.isReplay)

        // Welcome -> FileAccess when storage permission is not yet granted.
        state = state.advanceFromWelcome(hasFileAccess = false)
        assertEquals(OnboardingPhase.FileAccess, state.phase)
        assertFalse(state.fileAccessDeniedAfterAttempt)

        // Going back from FileAccess returns to Welcome.
        assertEquals(OnboardingPhase.Welcome, state.backFromFileAccess().phase)

        // Returning from Settings without toggling permission stays on FileAccess with hint flag.
        state = state.onFileAccessReturnedWithoutGrant()
        assertEquals(OnboardingPhase.FileAccess, state.phase)
        assertTrue(state.fileAccessDeniedAfterAttempt)

        // Returning after granting All Files Access automatically advances to OpenWith.
        state = state.onFileAccessGranted()
        assertEquals(OnboardingPhase.OpenWith, state.phase)
        assertFalse(state.openWithPromptLaunched)

        // Tapping the Open-with button records attempt without abandoning onboarding.
        state = state.onOpenWithPromptLaunched()
        assertEquals(OnboardingPhase.OpenWith, state.phase)
        assertTrue(state.openWithPromptLaunched)

        // Advancing from OpenWith begins the 5-step spotlight tour in exact order.
        state = state.advanceToSpotlight()
        assertEquals(OnboardingPhase.Spotlight, state.phase)
        assertTrue(state.isSpotlight)
        assertEquals(5, state.totalSpotlightSteps)

        val expectedOrder = listOf(
            SpotlightTarget.Tabs,
            SpotlightTarget.ViewModes,
            SpotlightTarget.PinnedFolders,
            SpotlightTarget.Locations,
            SpotlightTarget.NetworkStorage,
        )
        expectedOrder.forEachIndexed { idx, target ->
            assertEquals(idx, state.spotlightIndex)
            assertEquals(target, state.currentTarget)
            if (idx < expectedOrder.lastIndex) {
                state = state.nextSpotlightStep()
            }
        }

        // Stepping back from the last spotlight step moves cleanly to Locations.
        state = state.previousSpotlightStep()
        assertEquals(SpotlightTarget.Locations, state.currentTarget)

        // Stepping forward to the end and pressing Done completes onboarding.
        state = state.nextSpotlightStep()
        assertEquals(SpotlightTarget.NetworkStorage, state.currentTarget)
        state = state.nextSpotlightStep()
        assertEquals(OnboardingPhase.None, state.phase)
        assertFalse(state.isActive)
        assertNull(state.currentTarget)
    }

    @Test
    fun freshInstallWithExistingFileAccessSkipsPermissionStep() {
        var state = OnboardingState.startInitial(hasFileAccess = true)
        assertEquals(OnboardingPhase.Welcome, state.phase)

        state = state.advanceFromWelcome(hasFileAccess = true)
        assertEquals(OnboardingPhase.OpenWith, state.phase)

        // Skipping OpenWith goes straight to Spotlight tour.
        state = state.advanceToSpotlight()
        assertEquals(OnboardingPhase.Spotlight, state.phase)
        assertEquals(SpotlightTarget.Tabs, state.currentTarget)

        // Skipping Spotlight finishes onboarding immediately.
        state = state.complete()
        assertEquals(OnboardingPhase.None, state.phase)
    }

    @Test
    fun replayFlowMarksReplayAndStartsAtWelcome() {
        val state = OnboardingState.startReplay()
        assertEquals(OnboardingPhase.Welcome, state.phase)
        assertTrue(state.isReplay)

        val openWith = state.advanceFromWelcome(hasFileAccess = true)
        assertEquals(OnboardingPhase.OpenWith, openWith.phase)
        assertTrue(openWith.isReplay)

        val spotlight = openWith.advanceToSpotlight()
        assertEquals(OnboardingPhase.Spotlight, spotlight.phase)
        assertEquals(SpotlightTarget.Tabs, spotlight.currentTarget)

        // Previous on first spotlight step stays at index 0.
        assertEquals(0, spotlight.previousSpotlightStep().spotlightIndex)
    }

    @Test
    fun sidebarTargetsAreClassifiedAccurately() {
        assertFalse(SpotlightTarget.Tabs.requiresSidebar)
        assertFalse(SpotlightTarget.ViewModes.requiresSidebar)
        assertTrue(SpotlightTarget.PinnedFolders.requiresSidebar)
        assertTrue(SpotlightTarget.Locations.requiresSidebar)
        assertTrue(SpotlightTarget.NetworkStorage.requiresSidebar)
    }

    @Test
    fun computeSpotlightFrameFramesToolbarAndTallNetworkSidebarCleanly() {
        // 1. Toolbar view mode switcher -> snug rounded rectangle around the pill.
        val viewFrame = computeSpotlightFrame(
            target = SpotlightRect(left = 980f, top = 52f, right = 1224f, bottom = 100f),
            viewportWidth = 1360f,
            viewportHeight = 1000f,
            paddingPx = 8f,
            minSizePx = 48f,
            cornerRadiusPx = 24f,
            edgeInsetPx = 4f,
        )
        assertNotNull(viewFrame)
        viewFrame!!
        assertEquals(972f, viewFrame.left, 0.5f)
        assertEquals(44f, viewFrame.top, 0.5f)
        assertEquals(1232f, viewFrame.right, 0.5f)
        assertEquals(108f, viewFrame.bottom, 0.5f)
        assertEquals(24f, viewFrame.cornerRadiusPx, 0.5f)

        // 2. Full cloud & network sidebar block (Google Drive + OneDrive + Dropbox + NAS = 480px tall).
        val networkFrame = computeSpotlightFrame(
            target = SpotlightRect(left = 8f, top = 120f, right = 240f, bottom = 600f),
            viewportWidth = 1360f,
            viewportHeight = 860f,
            paddingPx = 8f,
            minSizePx = 48f,
            cornerRadiusPx = 16f,
            edgeInsetPx = 4f,
        )
        assertNotNull(networkFrame)
        networkFrame!!
        assertEquals(4f, networkFrame.left, 0.5f) // clamped cleanly inside edgeInsetPx
        assertEquals(112f, networkFrame.top, 0.5f)
        assertEquals(248f, networkFrame.right, 0.5f)
        assertEquals(608f, networkFrame.bottom, 0.5f)
        assertTrue("Tall network storage frame must preserve full height", networkFrame.height >= 495f)

        // 3. Invalid or off-screen targets return null safely without NaN.
        assertNull(computeSpotlightFrame(SpotlightRect(0f, 0f, 0f, 0f), 1360f, 1000f, 8f, 48f, 16f))
        assertNull(computeSpotlightFrame(SpotlightRect(10f, 10f, 50f, 50f), 0f, 1000f, 8f, 48f, 16f))
        assertNull(computeSpotlightFrame(SpotlightRect(2000f, 2000f, 2100f, 2100f), 1360f, 1000f, 8f, 48f, 16f))
    }

    @Test
    fun mergeSpotlightBoundsUnionsAllCloudAndNetworkSectionsWithoutTruncation() {
        val unbounded = mergeSpotlightBounds(
            rects = listOf(
                SpotlightRect(8f, 120f, 240f, 220f), // Google Drive
                SpotlightRect(8f, 232f, 240f, 336f), // OneDrive
                SpotlightRect(8f, 348f, 240f, 452f), // Dropbox
                SpotlightRect(8f, 464f, 240f, 610f), // Network & cloud (NAS)
            ),
            maxWidthPx = 0f,
            maxHeightPx = 0f,
        )
        assertNotNull(unbounded)
        unbounded!!
        assertEquals(8f, unbounded.left, 0.1f)
        assertEquals(120f, unbounded.top, 0.1f)
        assertEquals(240f, unbounded.right, 0.1f)
        assertEquals(610f, unbounded.bottom, 0.1f)

        // Optional positive cap still clamps when requested.
        val capped = mergeSpotlightBounds(
            rects = listOf(
                SpotlightRect(8f, 120f, 240f, 610f),
            ),
            maxWidthPx = 300f,
            maxHeightPx = 240f,
        )
        assertEquals(360f, capped!!.bottom, 0.1f)
        assertNull(mergeSpotlightBounds(emptyList(), 0f, 0f))
    }

    @Test
    fun cardPlacementAvoidsSpotlightFrameAcrossDesktopPhonePortraitAndLandscape() {
        // 1. Desktop tall NetworkStorage sidebar rect -> card sits cleanly to the right of the sidebar.
        val networkSpot = SpotlightFrame(left = 4f, top = 120f, right = 252f, bottom = 610f, cornerRadiusPx = 16f)
        val desktopPlace = computeSpotlightCardPlacement(
            spotlight = networkSpot,
            viewportWidth = 1360f,
            viewportHeight = 860f,
            cardWidthPx = 368f,
            cardHeightPx = 260f,
            marginPx = 24f,
            gapPx = 20f,
            topInsetPx = 0f,
            bottomInsetPx = 0f,
        )
        assertTrue("Desktop sidebar card should sit cleanly right of highlighted rect", desktopPlace.left >= networkSpot.right + 19f)
        assertTrue(desktopPlace.left + desktopPlace.width <= 1360f - 23f)
        assertTrue(desktopPlace.top >= 24f)
        assertTrue(desktopPlace.top + 260f <= 860f - 23f)

        // 2. Top tab bar rect on phone portrait (360x800) -> card sits cleanly below the tab bar.
        val phoneTopSpot = SpotlightFrame(left = 4f, top = 24f, right = 240f, bottom = 78f, cornerRadiusPx = 14f)
        val phonePortraitPlace = computeSpotlightCardPlacement(
            spotlight = phoneTopSpot,
            viewportWidth = 360f,
            viewportHeight = 800f,
            cardWidthPx = 368f,
            cardHeightPx = 240f,
            marginPx = 16f,
            gapPx = 16f,
            topInsetPx = 24f,
            bottomInsetPx = 24f,
        )
        assertTrue("Phone card width must clamp inside viewport margins", phonePortraitPlace.width <= 328.5f)
        assertTrue("Phone card must sit below top spotlight rect", phonePortraitPlace.top >= phoneTopSpot.bottom + 15f)
        assertTrue(phonePortraitPlace.left >= 15.5f)
        assertTrue(phonePortraitPlace.left + phonePortraitPlace.width <= 360f - 15.5f)

        // 3. Top-right target on phone landscape (890x412) -> card sits to the left without overlapping.
        val landSpot = SpotlightFrame(left = 760f, top = 48f, right = 882f, bottom = 104f, cornerRadiusPx = 24f)
        val phoneLandPlace = computeSpotlightCardPlacement(
            spotlight = landSpot,
            viewportWidth = 890f,
            viewportHeight = 412f,
            cardWidthPx = 340f,
            cardHeightPx = 220f,
            marginPx = 16f,
            gapPx = 16f,
            topInsetPx = 0f,
            bottomInsetPx = 16f,
        )
        assertTrue(phoneLandPlace.left >= 15.5f)
        assertTrue(phoneLandPlace.left + phoneLandPlace.width <= 890f - 15.5f)
        assertTrue(phoneLandPlace.top >= 15.5f)
        assertTrue(phoneLandPlace.top + phoneLandPlace.maxHeight <= 412f - 15.5f)
        val overlapsHorizontally = phoneLandPlace.left < landSpot.right &&
            phoneLandPlace.left + phoneLandPlace.width > landSpot.left
        val overlapsVertically = phoneLandPlace.top < landSpot.bottom &&
            phoneLandPlace.top + 220f > landSpot.top
        assertFalse("Card should not overlap spotlight on landscape phone", overlapsHorizontally && overlapsVertically)

        // 4. Null spotlight falls back to centered placement inside bounds.
        val centered = computeSpotlightCardPlacement(
            spotlight = null,
            viewportWidth = 1000f,
            viewportHeight = 700f,
            cardWidthPx = 360f,
            cardHeightPx = 220f,
            marginPx = 20f,
            gapPx = 20f,
            topInsetPx = 0f,
            bottomInsetPx = 0f,
        )
        assertEquals(320f, centered.left, 0.5f)
        assertEquals(240f, centered.top, 0.5f)
    }

    @Test
    fun firstRunMaximizeReturnsStableBoundsOnDesktopAndEmptyRectOnChromeOs() {
        val stable = WindowPixelBounds(left = 0, top = 48, right = 2560, bottom = 1504)
        val unmaximized = WindowPixelBounds(left = 320, top = 184, right = 2240, bottom = 1276)

        // Googlebook / Android Desktop Windowing: returns exact stable maximized bounds.
        val desktopTarget = computeFirstRunMaximizeLaunchBounds(
            onboardingCompleted = false,
            isPickerIntent = false,
            isSecondaryOrExternalLaunch = false,
            alreadyAttemptedMaximizedLaunch = false,
            isInMultiWindowMode = true,
            supportsDesktopFreeform = true,
            smallestDisplayWidthDp = 800f,
            currentBounds = unmaximized,
            stableMaxBounds = stable,
            isChromeOsArc = false,
        )
        assertEquals(stable, desktopTarget)

        // ChromeOS ARC++: returns empty Rect (0, 0, 0, 0) per ARC++ maximize contract.
        val arcTarget = computeFirstRunMaximizeLaunchBounds(
            onboardingCompleted = false,
            isPickerIntent = false,
            isSecondaryOrExternalLaunch = false,
            alreadyAttemptedMaximizedLaunch = false,
            isInMultiWindowMode = true,
            supportsDesktopFreeform = true,
            smallestDisplayWidthDp = 800f,
            currentBounds = unmaximized,
            stableMaxBounds = stable,
            isChromeOsArc = true,
        )
        assertEquals(WindowPixelBounds.EMPTY, arcTarget)
    }

    @Test
    fun firstRunMaximizeSkipsRegularLaunchesPhonesPickersAndAlreadyMaximizedWindows() {
        val stable = WindowPixelBounds(left = 0, top = 48, right = 2560, bottom = 1504)
        val unmaximized = WindowPixelBounds(left = 320, top = 184, right = 2240, bottom = 1276)

        // Subsequent launches after onboarding finishes must stay unmaximized.
        assertNull(
            computeFirstRunMaximizeLaunchBounds(
                onboardingCompleted = true,
                isPickerIntent = false,
                isSecondaryOrExternalLaunch = false,
                alreadyAttemptedMaximizedLaunch = false,
                isInMultiWindowMode = true,
                supportsDesktopFreeform = true,
                smallestDisplayWidthDp = 800f,
                currentBounds = unmaximized,
                stableMaxBounds = stable,
                isChromeOsArc = false,
            ),
        )

        // Already maximized (within tolerance) -> no relaunch.
        assertNull(
            computeFirstRunMaximizeLaunchBounds(
                onboardingCompleted = false,
                isPickerIntent = false,
                isSecondaryOrExternalLaunch = false,
                alreadyAttemptedMaximizedLaunch = false,
                isInMultiWindowMode = true,
                supportsDesktopFreeform = true,
                smallestDisplayWidthDp = 800f,
                currentBounds = WindowPixelBounds(left = 4, top = 50, right = 2556, bottom = 1500),
                stableMaxBounds = stable,
                isChromeOsArc = false,
            ),
        )

        // Already attempted once -> never loop.
        assertNull(
            computeFirstRunMaximizeLaunchBounds(
                onboardingCompleted = false,
                isPickerIntent = false,
                isSecondaryOrExternalLaunch = false,
                alreadyAttemptedMaximizedLaunch = true,
                isInMultiWindowMode = true,
                supportsDesktopFreeform = true,
                smallestDisplayWidthDp = 800f,
                currentBounds = unmaximized,
                stableMaxBounds = stable,
                isChromeOsArc = false,
            ),
        )

        // Picker, secondary/external launch, phone screen, or non-desktop mode -> no relaunch.
        assertNull(
            computeFirstRunMaximizeLaunchBounds(
                onboardingCompleted = false,
                isPickerIntent = true,
                isSecondaryOrExternalLaunch = false,
                alreadyAttemptedMaximizedLaunch = false,
                isInMultiWindowMode = true,
                supportsDesktopFreeform = true,
                smallestDisplayWidthDp = 800f,
                currentBounds = unmaximized,
                stableMaxBounds = stable,
                isChromeOsArc = false,
            ),
        )
        assertNull(
            computeFirstRunMaximizeLaunchBounds(
                onboardingCompleted = false,
                isPickerIntent = false,
                isSecondaryOrExternalLaunch = true,
                alreadyAttemptedMaximizedLaunch = false,
                isInMultiWindowMode = true,
                supportsDesktopFreeform = true,
                smallestDisplayWidthDp = 800f,
                currentBounds = unmaximized,
                stableMaxBounds = stable,
                isChromeOsArc = false,
            ),
        )
        assertNull(
            computeFirstRunMaximizeLaunchBounds(
                onboardingCompleted = false,
                isPickerIntent = false,
                isSecondaryOrExternalLaunch = false,
                alreadyAttemptedMaximizedLaunch = false,
                isInMultiWindowMode = true,
                supportsDesktopFreeform = true,
                smallestDisplayWidthDp = 412f,
                currentBounds = WindowPixelBounds(0, 0, 824, 1600),
                stableMaxBounds = WindowPixelBounds(0, 0, 1080, 2400),
                isChromeOsArc = false,
            ),
        )
        assertNull(
            computeFirstRunMaximizeLaunchBounds(
                onboardingCompleted = false,
                isPickerIntent = false,
                isSecondaryOrExternalLaunch = false,
                alreadyAttemptedMaximizedLaunch = false,
                isInMultiWindowMode = false,
                supportsDesktopFreeform = true,
                smallestDisplayWidthDp = 800f,
                currentBounds = unmaximized,
                stableMaxBounds = stable,
                isChromeOsArc = false,
            ),
        )

        // Upgrading legacy user who already dismissed DefaultHandlerPrompt -> no forced maximize relaunch.
        assertNull(
            computeFirstRunMaximizeLaunchBounds(
                onboardingCompleted = false,
                isPickerIntent = false,
                isSecondaryOrExternalLaunch = false,
                alreadyAttemptedMaximizedLaunch = false,
                isInMultiWindowMode = true,
                supportsDesktopFreeform = true,
                smallestDisplayWidthDp = 800f,
                currentBounds = unmaximized,
                stableMaxBounds = stable,
                isChromeOsArc = false,
                alreadyPromptedLegacyDefaultHandler = true,
            ),
        )

        // Docked side-by-side or top/bottom split-screen -> preserved without breaking split-screen.
        assertNull(
            computeFirstRunMaximizeLaunchBounds(
                onboardingCompleted = false,
                isPickerIntent = false,
                isSecondaryOrExternalLaunch = false,
                alreadyAttemptedMaximizedLaunch = false,
                isInMultiWindowMode = true,
                supportsDesktopFreeform = true,
                smallestDisplayWidthDp = 800f,
                currentBounds = WindowPixelBounds(0, 48, 1280, 1504),
                stableMaxBounds = stable,
                isChromeOsArc = false,
            ),
        )
        assertNull(
            computeFirstRunMaximizeLaunchBounds(
                onboardingCompleted = false,
                isPickerIntent = false,
                isSecondaryOrExternalLaunch = false,
                alreadyAttemptedMaximizedLaunch = false,
                isInMultiWindowMode = true,
                supportsDesktopFreeform = true,
                smallestDisplayWidthDp = 800f,
                currentBounds = WindowPixelBounds(0, 48, 2560, 776),
                stableMaxBounds = stable,
                isChromeOsArc = false,
            ),
        )
    }
}
