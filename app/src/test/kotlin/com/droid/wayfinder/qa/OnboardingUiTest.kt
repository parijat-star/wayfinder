// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.app.DownloadManager
import android.content.Context
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.Marks
import com.droid.wayfinder.data.OnboardingPhase
import com.droid.wayfinder.data.SettingsSection
import com.droid.wayfinder.data.SpotlightTarget
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.ONBOARDING_BACKDROP_TAG
import com.droid.wayfinder.ui.ONBOARDING_FILES_TAG
import com.droid.wayfinder.ui.ONBOARDING_OPEN_WITH_TAG
import com.droid.wayfinder.ui.ONBOARDING_SPOTLIGHT_CARD_TAG
import com.droid.wayfinder.ui.ONBOARDING_SPOTLIGHT_TAG
import com.droid.wayfinder.ui.ONBOARDING_WELCOME_TAG
import com.droid.wayfinder.ui.OnboardingOpenWithBridge
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.paletteCommands
import com.droid.wayfinder.ui.theme.WayfinderTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * End-to-end UI tests for Wayfinder's onboarding flow:
 * Welcome (intro + Antigravity/Gemini 4 credit + copyright) -> All Files Access -> Open-With ->
 * 5-step circular Spotlight tour across Googlebook desktop and compact phone viewports.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class OnboardingUiTest {

    @get:Rule
    val rule = createEmptyComposeRule()

    private var h: VmHarness? = null

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        SharedUi.init(ctx)
        SharedUi.updateMarks { Marks() }
        val settings = com.droid.wayfinder.data.Settings(ctx)
        settings.onboardingCompleted = false
        settings.onboardingAwaitingFileAccess = false
        settings.onboardingAtOpenWith = false
        settings.shownDefaultHandlerPrompt = false
        OnboardingOpenWithBridge.clear(ctx)
        MainActivity.hasAccessOverride = null
        MainActivity.onboardingAutoStartOverride = null
        MainActivity.firstRunDesktopSnapshotOverride = null
    }

    @After
    fun tearDown() {
        h?.close()
        h = null
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        OnboardingOpenWithBridge.clear(ctx)
        MainActivity.hasAccessOverride = null
        MainActivity.onboardingAutoStartOverride = null
        MainActivity.firstRunDesktopSnapshotOverride = null
    }

    @Test
    fun fullFirstLaunchOnboardingFlowFromWelcomeThroughFiveSpotlightSteps() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        MainActivity.hasAccessOverride = { false }

        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            // 1. Welcome intro card floats over dimmed decorative Wayfinder backdrop (no empty void).
            rule.onNodeWithTag(ONBOARDING_BACKDROP_TAG).assertIsDisplayed()
            rule.onNodeWithTag(ONBOARDING_WELCOME_TAG).assertIsDisplayed()
            rule.onNodeWithText("Welcome to Wayfinder").assertIsDisplayed()
            rule.onNodeWithText("A fast, desktop-grade tabbed file manager built for Googlebooks and large-screen Android devices.").assertIsDisplayed()
            rule.onNodeWithText("Browser-style tabs & views").assertExists()
            rule.onNodeWithText("Antigravity and Gemini 4", substring = true).assertExists()
            rule.onNodeWithText("Copyright © 2026 The Wayfinder Authors", substring = true).assertExists()
            rule.onNodeWithText("Get started").assertHeightIsAtLeast(48.dp).performClick()
            rule.waitForIdle()

            // 2. All Files Access screen stays over the dimmed preview backdrop with big grant button.
            rule.onNodeWithTag(ONBOARDING_BACKDROP_TAG).assertIsDisplayed()
            rule.onNodeWithTag(ONBOARDING_FILES_TAG).assertIsDisplayed()
            rule.onNodeWithText("Allow access to your files").assertIsDisplayed()
            rule.onNodeWithText("Grant All Files Access").assertHeightIsAtLeast(52.dp).performClick()
            sc.onActivity { activity ->
                val started = shadowOf(activity).nextStartedActivity
                assertNotNull("Expected All files access settings intent", started)
                assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, started.action)
            }
            assertTrue(com.droid.wayfinder.data.Settings(ctx).onboardingAwaitingFileAccess)

            // Returning without granting stays on File Access and shows a helpful retry hint.
            sc.moveToState(Lifecycle.State.STARTED)
            sc.moveToState(Lifecycle.State.RESUMED)
            rule.waitForIdle()
            rule.onNodeWithText("All files access is still turned off", substring = true).assertExists()

            // Returning WITH access granted swaps out the dummy backdrop for the live browser + Open-with card.
            MainActivity.hasAccessOverride = { true }
            sc.moveToState(Lifecycle.State.STARTED)
            sc.moveToState(Lifecycle.State.RESUMED)
            rule.waitForIdle()
            rule.onNodeWithTag(ONBOARDING_BACKDROP_TAG).assertDoesNotExist()

            // 3. Redesigned Open-with setup step (no confusing "Test Open-With Prompt").
            rule.onNodeWithTag(ONBOARDING_OPEN_WITH_TAG).assertIsDisplayed()
            rule.onNodeWithText("Handle “Open with” prompts").assertIsDisplayed()
            rule.onNodeWithText("Test Open-With Prompt", substring = true).assertDoesNotExist()
            rule.onNodeWithText("Set up “Open with”").assertHeightIsAtLeast(48.dp).performClick()
            rule.waitForIdle()
            sc.onActivity { activity ->
                val started = shadowOf(activity).nextStartedActivity
                assertNotNull("Expected ACTION_VIEW_DOWNLOADS chooser intent", started)
                assertEquals(DownloadManager.ACTION_VIEW_DOWNLOADS, started.action)
            }
            // After launching the prompt once, CTA switches from "Skip for now" to "Continue to tour".
            rule.onNodeWithText("Continue to tour").assertIsDisplayed().performClick()
            rule.waitForIdle()

            // 4. Spotlight tour highlighting all 5 main UI regions in order.
            rule.onNodeWithTag(ONBOARDING_SPOTLIGHT_TAG).assertIsDisplayed()
            rule.onNodeWithTag(ONBOARDING_SPOTLIGHT_CARD_TAG).assertIsDisplayed()

            // Step 1/5: Tabbed interface
            rule.onNodeWithText("1 of 5").assertIsDisplayed()
            rule.onNodeWithText("Tabbed interface").assertIsDisplayed()
            rule.onNodeWithText("Next").assertHeightIsAtLeast(48.dp).performClick()
            rule.waitForIdle()

            // Step 2/5: View mode switcher
            rule.onNodeWithText("2 of 5").assertIsDisplayed()
            rule.onNodeWithText("View mode switcher").assertIsDisplayed()
            rule.onNodeWithText("Next").performClick()
            rule.waitForIdle()

            // Step 3/5: Pinned folders + dynamic app shortcuts explanation
            rule.onNodeWithText("3 of 5").assertIsDisplayed()
            rule.onNodeWithText("Pinned folders & app shortcuts").assertIsDisplayed()
            rule.onNodeWithText("first 4 pinned folders are dynamically registered as app shortcuts", substring = true).assertIsDisplayed()
            rule.onNodeWithText("Next").performClick()
            rule.waitForIdle()

            // Step 4/5: Locations (Internal Storage / Phone / Linux files)
            rule.onNodeWithText("4 of 5").assertIsDisplayed()
            rule.onNodeWithText("Browse Internal Storage, removable USB drives, your paired Android Phone, and Linux files", substring = true).assertIsDisplayed()

            // Verify Back button returns to step 3 and Next advances again.
            rule.onNodeWithText("Back").assertHeightIsAtLeast(48.dp).performClick()
            rule.waitForIdle()
            rule.onNodeWithText("3 of 5").assertIsDisplayed()
            rule.onNodeWithText("Next").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("Next").performClick()
            rule.waitForIdle()

            // Step 5/5: Network & cloud storage frames Google Drive, OneDrive, Dropbox, AND Network & cloud (NAS) together.
            rule.onNodeWithText("5 of 5").assertIsDisplayed()
            rule.onNodeWithText("Cloud & network storage").assertIsDisplayed()
            rule.onNodeWithText("Google Drive, Microsoft OneDrive, Dropbox, or local NAS servers", substring = true).assertIsDisplayed()
            val gdriveBounds = rule.onNodeWithText("Google Drive").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val onedriveBounds = rule.onNodeWithText("OneDrive").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val dropboxBounds = rule.onNodeWithText("Dropbox").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val connectServerBounds = rule.onNodeWithText("Connect to Server…").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val cardBounds = rule.onNodeWithTag(ONBOARDING_SPOTLIGHT_CARD_TAG).fetchSemanticsNode().boundsInRoot
            assertTrue("Google Drive sits above OneDrive", gdriveBounds.top < onedriveBounds.top)
            assertTrue("OneDrive sits above Dropbox", onedriveBounds.top < dropboxBounds.top)
            assertTrue("Dropbox sits above Connect to Server", dropboxBounds.top < connectServerBounds.top)
            assertTrue(
                "Spotlight card ($cardBounds) should sit cleanly to the right of sidebar network block (gdrive=$gdriveBounds, connect=$connectServerBounds)",
                cardBounds.left >= connectServerBounds.right,
            )

            // Finishing on Done dismisses spotlight and persists onboarding completion.
            rule.onNodeWithText("Done").assertHeightIsAtLeast(48.dp).performClick()
            rule.waitForIdle()
            rule.onNodeWithTag(ONBOARDING_SPOTLIGHT_TAG).assertDoesNotExist()
            assertTrue(com.droid.wayfinder.data.Settings(ctx).onboardingCompleted)
        }
    }

    @Test
    fun choosingWayfinderInOpenWithAdvancesDirectlyToSpotlightTour() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val settings = com.droid.wayfinder.data.Settings(ctx)
        settings.onboardingCompleted = false
        settings.onboardingAwaitingFileAccess = true
        MainActivity.hasAccessOverride = { true }

        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            rule.waitForIdle()
            rule.onNodeWithTag(ONBOARDING_OPEN_WITH_TAG).assertIsDisplayed()
            rule.onNodeWithText("Set up “Open with”").performClick()
            rule.waitForIdle()

            // Simulate Android routing ACTION_VIEW_DOWNLOADS back to Wayfinder after user selects Wayfinder.
            sc.onActivity { activity ->
                val method = MainActivity::class.java.getDeclaredMethod("onNewIntent", android.content.Intent::class.java)
                method.isAccessible = true
                method.invoke(activity, android.content.Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
            }
            rule.waitForIdle()

            rule.onNodeWithTag(ONBOARDING_SPOTLIGHT_TAG).assertIsDisplayed()
            rule.onNodeWithText("1 of 5").assertIsDisplayed()
            rule.onNodeWithText("Tabbed interface").assertIsDisplayed()

            rule.onNodeWithText("Skip tour").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag(ONBOARDING_SPOTLIGHT_TAG).assertDoesNotExist()
        }
    }

    @Test
    fun processRestartAfterGrantingAllFilesAccessResumesDirectlyAtOpenWithStep() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val settings = com.droid.wayfinder.data.Settings(ctx)
        settings.onboardingCompleted = false
        settings.onboardingAwaitingFileAccess = true
        MainActivity.hasAccessOverride = { true }

        ActivityScenario.launch(MainActivity::class.java).use {
            rule.waitForIdle()
            rule.onNodeWithTag(ONBOARDING_OPEN_WITH_TAG).assertIsDisplayed()
            rule.onNodeWithTag(ONBOARDING_WELCOME_TAG).assertDoesNotExist()
            assertFalse(settings.onboardingAwaitingFileAccess)
        }
    }

    @Test
    fun firstRunInUnmaximizedDesktopWindowRelaunchesMaximizedOnceThenLeavesRegularLaunchesUnmaximized() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val settings = com.droid.wayfinder.data.Settings(ctx)
        settings.onboardingCompleted = false
        settings.onboardingAwaitingFileAccess = false
        MainActivity.hasAccessOverride = { false }

        val unmaximizedSnapshot = MainActivity.DesktopWindowSnapshot(
            isInMultiWindowMode = true,
            supportsDesktopFreeform = true,
            smallestDisplayWidthDp = 800f,
            currentBounds = com.droid.wayfinder.data.WindowPixelBounds(320, 184, 2240, 1276),
            stableMaxBounds = com.droid.wayfinder.data.WindowPixelBounds(0, 48, 2560, 1504),
            isChromeOsArc = false,
            displayId = 2,
        )
        MainActivity.firstRunDesktopSnapshotOverride = { unmaximizedSnapshot }

        // 1. Initial unmaximized desktop launch -> relaunches into a new maximized task and finishes springboard.
        var launchedForResult: org.robolectric.shadows.ShadowActivity.IntentForResult? = null
        org.robolectric.Robolectric.buildActivity(
            MainActivity::class.java,
            android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER),
        ).create().use { controller ->
            val activity = controller.get()
            assertTrue("Unmaximized first-run springboard should finish cleanly", activity.isFinishing)
            launchedForResult = shadowOf(activity).nextStartedActivityForResult
        }

        val relaunch = launchedForResult
        assertNotNull("Expected maximized relaunch intent on first run", relaunch)
        val relaunchIntent = relaunch!!.intent
        assertEquals(android.content.Intent.ACTION_MAIN, relaunchIntent.action)
        assertTrue(
            "Relaunch must create a fresh root task so launch bounds apply",
            (relaunchIntent.flags and android.content.Intent.FLAG_ACTIVITY_NEW_TASK) != 0 &&
                (relaunchIntent.flags and android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK) != 0,
        )
        assertTrue(relaunchIntent.getBooleanExtra(MainActivity.EXTRA_ONBOARDING_MAXIMIZED, false))
        assertTrue(
            com.droid.wayfinder.IntentGuard.isTrusted(
                relaunchIntent.getStringExtra(com.droid.wayfinder.IntentGuard.EXTRA_TOKEN),
                com.droid.wayfinder.IntentGuard.token(ctx),
            ),
        )
        val options = relaunch.options
        assertNotNull("Expected ActivityOptions bundle with launch bounds", options)
        @Suppress("DEPRECATION")
        val bounds = options!!.getParcelable<android.graphics.Rect>("android:activity.launchBounds")
        assertEquals(android.graphics.Rect(0, 48, 2560, 1504), bounds)
        assertEquals(2, options.getInt("android.activity.launchDisplayId", -1))

        // 2. Launching the signed relaunch intent does NOT loop, stays a primary window, and shows Welcome.
        ActivityScenario.launch<MainActivity>(relaunchIntent).use { sc ->
            rule.waitForIdle()
            sc.onActivity { activity ->
                assertFalse("Maximized onboarding activity must not relaunch again", activity.isFinishing)
                assertFalse(
                    "Maximized onboarding launch must remain a primary window (not secondary)",
                    activity.intent.getBooleanExtra(com.droid.wayfinder.ui.BrowserViewModel.EXTRA_NEW_WINDOW, false),
                )
            }
            rule.onNodeWithTag(ONBOARDING_WELCOME_TAG).assertIsDisplayed()
        }

        // 3. After onboarding completes, regular unmaximized launches stay unmaximized (no forced maximize).
        settings.onboardingCompleted = true
        MainActivity.hasAccessOverride = { true }
        ActivityScenario.launch<MainActivity>(
            android.content.Intent(ctx, MainActivity::class.java).setAction(android.content.Intent.ACTION_MAIN),
        ).use { sc ->
            rule.waitForIdle()
            sc.onActivity { activity ->
                assertFalse("Post-onboarding regular launch must stay unmaximized", activity.isFinishing)
                assertEquals(null, shadowOf(activity).nextStartedActivityForResult)
            }
        }

        // 4. Security check: untrusted external intents cannot spoof EXTRA_ONBOARDING_MAXIMIZED.
        val forged = android.content.Intent(android.content.Intent.ACTION_MAIN)
            .putExtra(MainActivity.EXTRA_ONBOARDING_MAXIMIZED, true)
        val sanitized = com.droid.wayfinder.IntentGuard.sanitize(ctx, forged)
        assertFalse(sanitized.getBooleanExtra(MainActivity.EXTRA_ONBOARDING_MAXIMIZED, false))
    }

    @Test
    fun firstRunOnChromeOsArcUsesEmptyRectAndSkipsPickerIntents() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val settings = com.droid.wayfinder.data.Settings(ctx)
        settings.onboardingCompleted = false
        MainActivity.hasAccessOverride = { false }
        MainActivity.firstRunDesktopSnapshotOverride = {
            MainActivity.DesktopWindowSnapshot(
                isInMultiWindowMode = true,
                supportsDesktopFreeform = true,
                smallestDisplayWidthDp = 800f,
                currentBounds = com.droid.wayfinder.data.WindowPixelBounds(200, 100, 1400, 900),
                stableMaxBounds = com.droid.wayfinder.data.WindowPixelBounds(0, 0, 1920, 1080),
                isChromeOsArc = true,
            )
        }

        // ChromeOS ARC++ uses empty Rect() per Android's large-screen resizability guidance.
        org.robolectric.Robolectric.buildActivity(
            MainActivity::class.java,
            android.content.Intent(android.content.Intent.ACTION_MAIN),
        ).create().use { controller ->
            val activity = controller.get()
            assertTrue(activity.isFinishing)
            val relaunch = shadowOf(activity).nextStartedActivityForResult
            assertNotNull(relaunch)
            @Suppress("DEPRECATION")
            val bounds = relaunch!!.options!!.getParcelable<android.graphics.Rect>("android:activity.launchBounds")
            assertEquals(android.graphics.Rect(), bounds)
        }

        // File picker intents must never be relaunched maximized even on first run.
        val pickerIntent = android.content.Intent(ctx, MainActivity::class.java)
            .setAction(android.content.Intent.ACTION_OPEN_DOCUMENT)
            .setType("*/*")
        ActivityScenario.launch<MainActivity>(pickerIntent).use { sc ->
            rule.waitForIdle()
            sc.onActivity { activity ->
                assertFalse("Picker launch must stay in place without maximized relaunch", activity.isFinishing)
                assertEquals(null, shadowOf(activity).nextStartedActivityForResult)
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun bridgeDisarmsOnCancelRecreationSavesStepExternalGrantSkipsDuplicateWelcomeAndCustomizeFallbackScrolls() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val settings = com.droid.wayfinder.data.Settings(ctx)

        // 1. Persisted bridge state survives in-memory reset, and resuming without selection disarms awaiting window.
        OnboardingOpenWithBridge.markAwaiting(ctx, nowMs = 10_000L)
        assertTrue(OnboardingOpenWithBridge.isAwaiting(ctx, nowMs = 11_000L))
        assertTrue(OnboardingOpenWithBridge.consumeIfAwaiting(ctx, nowMs = 12_000L))
        assertTrue(OnboardingOpenWithBridge.consumeHandledSignal(ctx))
        assertFalse(OnboardingOpenWithBridge.isAwaiting(ctx, nowMs = 12_500L))

        OnboardingOpenWithBridge.markAwaiting(ctx)
        assertTrue(OnboardingOpenWithBridge.isAwaiting(ctx))
        OnboardingOpenWithBridge.disarmAwaiting(ctx)
        assertFalse("Returning from cancelled chooser must disarm awaiting window", OnboardingOpenWithBridge.isAwaiting(ctx))

        // 2. Activity recreation while on FileAccess Step 2 preserves Step 2 via rememberSaveable,
        // and external storage grant advances directly to OpenWith without repeating Welcome.
        settings.onboardingCompleted = false
        settings.onboardingAwaitingFileAccess = false
        settings.onboardingAtOpenWith = false
        settings.shownDefaultHandlerPrompt = false
        MainActivity.hasAccessOverride = { false }

        ActivityScenario.launch(MainActivity::class.java).use { sc ->
            rule.onNodeWithTag(ONBOARDING_WELCOME_TAG).assertIsDisplayed()
            rule.onNodeWithText("Get started").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag(ONBOARDING_FILES_TAG).assertIsDisplayed()

            sc.recreate()
            rule.waitForIdle()
            rule.onNodeWithTag(ONBOARDING_FILES_TAG).assertIsDisplayed()

            // Grant permission externally without tapping "Grant All Files Access" -> advances straight to OpenWith.
            MainActivity.hasAccessOverride = { true }
            sc.moveToState(Lifecycle.State.STARTED)
            sc.moveToState(Lifecycle.State.RESUMED)
            rule.waitForIdle()
            rule.onNodeWithTag(ONBOARDING_OPEN_WITH_TAG).assertIsDisplayed()
            rule.onNodeWithTag(ONBOARDING_WELCOME_TAG).assertDoesNotExist()
        }

        // 3. Upgrading legacy user (shownDefaultHandlerPrompt = true, onboardingCompleted = false) skips re-prompting.
        settings.onboardingCompleted = false
        settings.onboardingAwaitingFileAccess = false
        settings.onboardingAtOpenWith = false
        settings.shownDefaultHandlerPrompt = true
        MainActivity.hasAccessOverride = { true }
        MainActivity.onboardingAutoStartOverride = true
        ActivityScenario.launch(MainActivity::class.java).use {
            rule.waitForIdle()
            rule.onNodeWithTag(ONBOARDING_WELCOME_TAG).assertDoesNotExist()
            rule.onNodeWithTag(ONBOARDING_OPEN_WITH_TAG).assertDoesNotExist()
            assertTrue("Legacy upgrading user should be migrated to onboardingCompleted", settings.onboardingCompleted)
        }
        MainActivity.onboardingAutoStartOverride = null

        // 4. When all cloud/network modules are hidden and colorTags is enabled, Step 5/5 scrolls Customize sidebar into view
        // and focuses the Next/Done button inside the coachmark card while blocking Tab escape into the workspace.
        SharedUi.setSidebarVisibility(
            com.droid.wayfinder.data.SidebarVisibility(
                hidden = setOf(
                    com.droid.wayfinder.data.SidebarModule.GoogleDrive,
                    com.droid.wayfinder.data.SidebarModule.OneDrive,
                    com.droid.wayfinder.data.SidebarModule.Dropbox,
                    com.droid.wayfinder.data.SidebarModule.NetworkAndCloud,
                ),
            ),
        )
        try {
            ActivityScenario.launch(MainActivity::class.java).use { sc ->
                rule.waitForIdle()
                sc.onActivity { activity ->
                    val vmField = MainActivity::class.java.getDeclaredField("vmOrNull").apply { isAccessible = true }
                    val vm = vmField.get(activity) as com.droid.wayfinder.ui.BrowserViewModel
                    vm.startOnboardingReplay()
                }
                rule.waitForIdle()
                // Modal Welcome phase traps Tab focus strictly between Get started and Skip tour (never escaping to workspace).
                rule.onNodeWithText("Get started").assertIsFocused()
                rule.onNodeWithTag(ONBOARDING_WELCOME_TAG).performKeyInput { pressKey(Key.Tab) }
                rule.waitForIdle()
                rule.onNodeWithText("Skip tour").assertIsFocused()
                rule.onNodeWithTag(ONBOARDING_WELCOME_TAG).performKeyInput { pressKey(Key.Tab) }
                rule.waitForIdle()
                rule.onNodeWithText("Get started").assertIsFocused().performClick()
                rule.waitForIdle()
                rule.onNodeWithText("Skip for now").performClick()
                rule.waitForIdle()

                // Spotlight Step 1 focuses Next inside the coachmark card; Tab cycles strictly between Skip tour and Next.
                rule.onNodeWithText("Next").assertIsFocused()
                rule.onNodeWithTag(ONBOARDING_SPOTLIGHT_TAG).performKeyInput { pressKey(Key.Tab) }
                rule.waitForIdle()
                rule.onNodeWithText("Skip tour").assertIsFocused()
                rule.onNodeWithTag(ONBOARDING_SPOTLIGHT_TAG).performKeyInput { pressKey(Key.Tab) }
                rule.waitForIdle()
                rule.onNodeWithText("Next").assertIsFocused()

                // Advance to Step 5/5 (NetworkStorage -> customize_fallback below 7 Color Tags).
                repeat(4) {
                    rule.onNodeWithText("Next").performClick()
                    rule.waitForIdle()
                }
                rule.onNodeWithText("5 of 5").assertIsDisplayed()
                rule.onNodeWithText("Customize sidebar…").assertIsDisplayed()
            }
        } finally {
            SharedUi.setSidebarVisibility(com.droid.wayfinder.data.SidebarVisibility())
        }
    }
}

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-port-xhdpi")
class OnboardingCompactAndReplayUiTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var h: VmHarness

    @Before
    fun setUp() {
        MainActivity.hasAccessOverride = { true }
        OnboardingOpenWithBridge.clear()
    }

    @After
    fun tearDown() {
        if (::h.isInitialized) h.close()
        OnboardingOpenWithBridge.clear()
        MainActivity.hasAccessOverride = null
    }

    private fun idle() {
        rule.waitForIdle()
        h.settle()
        rule.waitForIdle()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun compactPhoneSpotlightOpensSidebarDrawerAndSettingsReplayWorks() {
        h = VmHarness()
        rule.setContent { WayfinderTheme(false) { AppRoot(h.vm) } }
        idle()

        // Verify Command Palette includes Replay onboarding tour.
        val replayCmd = paletteCommands(h.vm, h.s).singleOrNull { it.name == "Replay onboarding tour" }
        assertNotNull("Command palette should include Replay onboarding tour", replayCmd)

        // Launch replay from Settings -> System & About -> Replay onboarding tour.
        h.vm.showSettings(SettingsSection.SystemAndAbout)
        idle()
        rule.onNodeWithText("Replay onboarding tour").assertIsDisplayed().performClick()
        idle()

        // Replay starts at Welcome card.
        assertEquals(OnboardingPhase.Welcome, h.s.onboarding.phase)
        rule.onNodeWithTag(ONBOARDING_WELCOME_TAG).assertIsDisplayed()
        rule.onNodeWithText("Get started").performClick()
        idle()

        // Advances to Open-with step -> Skip for now enters Spotlight tour.
        assertEquals(OnboardingPhase.OpenWith, h.s.onboarding.phase)
        rule.onNodeWithText("Skip for now").performClick()
        idle()

        assertEquals(OnboardingPhase.Spotlight, h.s.onboarding.phase)
        assertEquals(SpotlightTarget.Tabs, h.s.onboarding.currentTarget)
        assertFalse("Tabs step should keep compact sidebar closed", h.s.compactSidebarOpen)

        // Step 2 (ViewModes) -> compact drawer stays closed.
        rule.onNodeWithText("Next").performClick()
        idle()
        assertEquals(SpotlightTarget.ViewModes, h.s.onboarding.currentTarget)
        assertFalse(h.s.compactSidebarOpen)

        // Step 3 (PinnedFolders) -> automatically opens compact sidebar drawer on phone.
        rule.onNodeWithText("Next").performClick()
        idle()
        assertEquals(SpotlightTarget.PinnedFolders, h.s.onboarding.currentTarget)
        assertTrue("Sidebar spotlight step should auto-open compact drawer", h.s.compactSidebarOpen)

        // Keyboard Right Arrow moves to Locations, Escape skips and closes compact drawer.
        rule.onNodeWithTag(ONBOARDING_SPOTLIGHT_TAG).performKeyInput { pressKey(Key.DirectionRight) }
        idle()
        assertEquals(SpotlightTarget.Locations, h.s.onboarding.currentTarget)
        assertTrue(h.s.compactSidebarOpen)

        rule.onNodeWithTag(ONBOARDING_SPOTLIGHT_TAG).performKeyInput { pressKey(Key.Escape) }
        idle()
        assertEquals(OnboardingPhase.None, h.s.onboarding.phase)
        assertFalse("Finishing/skipping spotlight should close compact drawer", h.s.compactSidebarOpen)
    }
}
