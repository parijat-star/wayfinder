// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.data.ColorTag
import com.droid.wayfinder.data.FileOpsBarMode
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.GooglebookEcosystem
import com.droid.wayfinder.data.HomeDashboard
import com.droid.wayfinder.data.HomeFolderKind
import com.droid.wayfinder.data.HomeRecentsCategory
import com.droid.wayfinder.data.Marks
import com.droid.wayfinder.data.PickerMode
import com.droid.wayfinder.data.PickerRequest
import com.droid.wayfinder.data.SearchCategory
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.SettingsSection
import com.droid.wayfinder.data.StartupLocation
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.Dialog
import com.droid.wayfinder.ui.HOME_CAROUSEL_TAG
import com.droid.wayfinder.ui.HOME_FILES_SECTION_TAG
import com.droid.wayfinder.ui.HOME_LIST_TAG
import com.droid.wayfinder.ui.HOME_SEE_ALL_TAG
import com.droid.wayfinder.ui.HOME_VIEW_TAG
import com.droid.wayfinder.ui.HomeView
import com.droid.wayfinder.ui.ONBOARDING_WELCOME_TAG
import com.droid.wayfinder.ui.PointerSource
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.UiEvent
import com.droid.wayfinder.ui.homeCarouselCardTag
import com.droid.wayfinder.ui.homeCategoryChipTag
import com.droid.wayfinder.ui.homeCollectionCardTag
import com.droid.wayfinder.ui.homeFolderCardTag
import com.droid.wayfinder.ui.homePinnedFileCardTag
import com.droid.wayfinder.ui.homePinnedFolderCardTag
import com.droid.wayfinder.ui.homeStorageCardTag
import com.droid.wayfinder.ui.theme.WayfinderTheme
import java.io.File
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
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class HomePageUiTest {

  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  private val harnesses = mutableListOf<VmHarness>()

  @Before
  fun setUp() {
    PointerSource.resetForTest()
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    SharedUi.init(ctx)
    SharedUi.updateMarks { Marks() }
    SharedUi.setStartupLocation(StartupLocation.RecentFolders)
    SharedUi.setShowSafeFolderInSidebar(true)
    Settings(ctx).apply {
      startupLocation = StartupLocation.RecentFolders
      tabs = emptyList()
      activeTab = 0
      pins = null
    }
  }

  @After
  fun tearDown() {
    PointerSource.resetForTest()
    harnesses.forEach { it.close() }
    harnesses.clear()
  }

  private fun newHarness(extras: Map<String, Any?> = emptyMap()): VmHarness =
    VmHarness(extras).also { harnesses += it }

  private fun idle(h: VmHarness) {
    rule.waitForIdle()
    h.settle()
    rule.waitForIdle()
  }

  @Test
  fun sidebarPlacesHomeAtTopOfQuickAccessAndAltHomeNavigatesToHome() {
    val h = newHarness()
    val workDir = h.dir("Workspace")
    h.navigate(workDir.path)

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(h.vm)
      }
    }
    idle(h)

    // Away from Home, "Home", "Recents", and "Starred" appear strictly in top-to-bottom order in
    // Quick access.
    val homeBounds =
      rule.onNodeWithText("Home").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
    val recentsBounds =
      rule.onNodeWithText("Recents").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
    val starredBounds =
      rule.onNodeWithText("Starred").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

    assertTrue(
      "Expected Home ($homeBounds) strictly above Recents ($recentsBounds)",
      homeBounds.top < recentsBounds.top,
    )
    assertTrue(
      "Expected Recents ($recentsBounds) strictly above Starred ($starredBounds)",
      recentsBounds.top < starredBounds.top,
    )

    // Clicking Home in the sidebar opens the Home dashboard.
    rule.onNodeWithText("Home").performClick()
    idle(h)
    assertEquals(FsPath.HOME_ROOT, h.s.active.path)
    rule.onNodeWithTag(HOME_VIEW_TAG).assertIsDisplayed()

    // Navigate back to Workspace, then verify Alt+Home jumps directly to Home.
    h.navigate(workDir.path)
    idle(h)
    assertEquals(workDir.path, h.s.active.path)

    val keyTarget =
      rule.onAllNodes(isFocused()).fetchSemanticsNodes().let {
        if (it.isNotEmpty()) rule.onNode(isFocused()) else rule.onAllNodes(isRoot())[0]
      }
    keyTarget.performKeyInput {
      withKeyDown(Key.AltLeft) {
        pressKey(Key.MoveHome)
      }
    }
    idle(h)
    assertEquals(FsPath.HOME_ROOT, h.s.active.path)
    rule.onNodeWithTag(HOME_VIEW_TAG).assertIsDisplayed()
  }

  @Test
  fun completingInitialOnboardingShowsHomeFirstWhileReplayPreservesCurrentFolder() {
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    Settings(ctx).apply {
      onboardingCompleted = false
      onboardingAwaitingFileAccess = false
      onboardingAtOpenWith = false
      shownDefaultHandlerPrompt = false
      tabs = emptyList()
    }

    val h = newHarness()
    val downloads = h.dir("Download")
    // Even if an Open-with intent during onboarding navigated the tab to Download, finishing
    // initial onboarding lands on Home.
    h.navigate(downloads.path)
    h.vm.maybeStartOnboarding()

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(h.vm)
      }
    }
    idle(h)

    rule.onNodeWithTag(ONBOARDING_WELCOME_TAG).assertIsDisplayed()
    rule.onNodeWithText("Get started").performClick()
    idle(h)
    rule.onNodeWithText("Skip for now").performClick()
    idle(h)
    rule.onNodeWithText("Skip tour").performClick()
    idle(h)

    assertTrue(Settings(ctx).onboardingCompleted)
    assertEquals(
      "Initial onboarding completion must land on Home",
      FsPath.HOME_ROOT,
      h.s.active.path,
    )
    rule.onNodeWithTag(HOME_VIEW_TAG).assertIsDisplayed()

    // Replaying onboarding later while browsing Downloads must NOT clobber the user's open folder.
    h.navigate(downloads.path)
    idle(h)
    h.vm.startOnboardingReplay()
    idle(h)
    rule.onNodeWithText("Skip tour").performClick()
    idle(h)
    assertEquals(
      "Replay onboarding must preserve the active folder",
      downloads.path,
      h.s.active.path,
    )
  }

  @Test
  fun startupLocationSettingControlsFreshSessionRestoreVsHomeAndCtrlTOrCtrlNOpensHome() {
    val app = ApplicationProvider.getApplicationContext<Application>()
    val seed = newHarness()
    val dirA = seed.dir("ProjectsA").path
    val dirB = seed.dir("ProjectsB").path
    seed.navigate(dirA)
    seed.vm.newTab(dirB, activate = true)
    seed.settle()
    assertEquals(listOf(dirA, dirB), Settings(app).tabs)
    assertEquals(1, Settings(app).activeTab)

    // 1. Default On startup = RecentFolders restores saved multi-tab session and active tab index.
    val restored = newHarness()
    assertEquals(StartupLocation.RecentFolders, restored.s.startupLocation)
    assertEquals(listOf(dirA, dirB), restored.s.tabs.map { it.path })
    assertEquals(dirB, restored.s.active.path)

    // Ctrl+T opens a new tab at Home, and Ctrl+N emits NewWindow(Home).
    restored.vm.newTab()
    restored.settle()
    assertEquals(FsPath.HOME_ROOT, restored.s.active.path)

    restored.vm.newWindow()
    assertEquals(
      FsPath.HOME_ROOT,
      restored.events.filterIsInstance<UiEvent.NewWindow>().last().path,
    )

    // 2. Toggle On startup to Home inside SettingsDialog -> Files & view.
    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(restored.vm)
      }
    }
    idle(restored)

    restored.navigate(dirA)
    idle(restored)
    restored.vm.showSettings(SettingsSection.FilesAndView)
    idle(restored)

    rule.onNodeWithText("On startup").performScrollTo().assertIsDisplayed()
    rule.onNodeWithText("Most recently opened folders").performScrollTo().assertIsDisplayed()
    // Click the "Home" chip inside the On startup setting card.
    val homeNodes = rule.onAllNodesWithText("Home")
    homeNodes[homeNodes.fetchSemanticsNodes().lastIndex].performScrollTo().performClick()
    idle(restored)

    assertEquals(StartupLocation.Home, restored.s.startupLocation)
    assertEquals(StartupLocation.Home, Settings(app).startupLocation)
    restored.vm.dismissDialog()
    idle(restored)

    // Re-persist [dirA, dirB] so saved tabs exist on disk before simulating a fresh app launch.
    Settings(app).apply {
      tabs = listOf(dirA, dirB)
      activeTab = 1
    }

    // 3. Fresh session launch with StartupLocation.Home opens Home and persists [home://] so
    // immediate
    //    process death does NOT revert to stale previous-session tabs [dirA, dirB].
    val homeLaunch = newHarness()
    assertEquals(listOf(FsPath.HOME_ROOT), homeLaunch.s.tabs.map { it.path })
    assertEquals(FsPath.HOME_ROOT, homeLaunch.s.active.path)
    assertEquals(listOf(FsPath.HOME_ROOT), Settings(app).tabs)
    val immediateRecreate =
      BrowserViewModel(
        app,
        SavedStateHandle(mapOf("com.droid.wayfinder.state.SESSION_INITIALIZED" to true)),
      )
    assertEquals(listOf(FsPath.HOME_ROOT), immediateRecreate.state.value.tabs.map { it.path })

    // 4. Process-death recreation after navigating during an active session restores those session
    // tabs.
    Settings(app).apply {
      tabs = listOf(dirA, dirB)
      activeTab = 1
    }
    val recreatedVm =
      BrowserViewModel(
        app,
        SavedStateHandle(mapOf("com.droid.wayfinder.state.SESSION_INITIALIZED" to true)),
      )
    assertEquals(listOf(dirA, dirB), recreatedVm.state.value.tabs.map { it.path })
    assertEquals(dirB, recreatedVm.state.value.active.path)
  }

  @Test
  fun recentsCarouselOrdersMediaAndDocsFiltersCategoriesSupportsMouseVsTouchAndSeeAll() {
    val h = newHarness()
    val now = System.currentTimeMillis()
    val img = h.file("Pictures/sunset.jpg", "jpeg-bytes").apply { setLastModified(now - 40_000L) }
    val aud = h.file("Music/theme.mp3", "mp3-bytes").apply { setLastModified(now - 30_000L) }
    val vid = h.file("Movies/trailer.mp4", "mp4-bytes").apply { setLastModified(now - 20_000L) }
    val doc = h.file("Documents/spec.pdf", "%PDF-1.4").apply { setLastModified(now - 10_000L) }
    val zip = h.file("Download/archive.zip", "PK").apply { setLastModified(now - 5_000L) }
    val apk = h.file("Download/tool.apk", "APK").apply { setLastModified(now - 2_000L) }

    h.vm.refresh()
    h.settle()

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(h.vm)
      }
    }
    idle(h)

    assertEquals(FsPath.HOME_ROOT, h.s.active.path)

    // Non-media/non-doc files (ZIP, APK) must be excluded from the Home Recents carousel.
    rule.onNodeWithTag(homeCarouselCardTag(zip.path)).assertDoesNotExist()
    rule.onNodeWithTag(homeCarouselCardTag(apk.path)).assertDoesNotExist()

    // Carousel orders newest -> oldest left-to-right: spec.pdf, trailer.mp4, theme.mp3, sunset.jpg.
    val docBounds =
      rule
        .onNodeWithTag(homeCarouselCardTag(doc.path))
        .assertIsDisplayed()
        .fetchSemanticsNode()
        .boundsInRoot
    val vidBounds =
      rule
        .onNodeWithTag(homeCarouselCardTag(vid.path))
        .assertIsDisplayed()
        .fetchSemanticsNode()
        .boundsInRoot
    val audBounds =
      rule
        .onNodeWithTag(homeCarouselCardTag(aud.path))
        .assertIsDisplayed()
        .fetchSemanticsNode()
        .boundsInRoot
    val imgBounds =
      rule
        .onNodeWithTag(homeCarouselCardTag(img.path))
        .assertIsDisplayed()
        .fetchSemanticsNode()
        .boundsInRoot

    assertTrue(
      "Newest doc ($docBounds) sits left of video ($vidBounds)",
      docBounds.left < vidBounds.left,
    )
    assertTrue(
      "Video ($vidBounds) sits left of audio ($audBounds)",
      vidBounds.left < audBounds.left,
    )
    assertTrue(
      "Audio ($audBounds) sits left of oldest image ($imgBounds)",
      audBounds.left < imgBounds.left,
    )

    // Recents header action says "See more" (not "See all").
    rule.onNodeWithText("See more").assertIsDisplayed()
    rule.onNodeWithText("See all").assertDoesNotExist()

    // Selecting a Recents item must NOT shift the Home page vertically or shift the Search files
    // field horizontally.
    val homeTopBefore = rule.onNodeWithTag(HOME_VIEW_TAG).fetchSemanticsNode().boundsInRoot.top
    val searchBoundsBefore =
      rule.onNodeWithContentDescription("Search files").fetchSemanticsNode().boundsInRoot

    // Mouse single-click selects and focuses the card without opening it; Spacebar opens Quick
    // Look; double-click opens it.
    h.events.clear()
    rule.onNodeWithTag(homeCarouselCardTag(doc.path)).performMouseInput { click() }
    idle(h)
    assertEquals(setOf(doc.path), h.s.active.selection)
    assertTrue(
      "Mouse single-click must not open the file immediately",
      h.events.filterIsInstance<UiEvent.OpenFile>().isEmpty(),
    )

    val homeTopAfter = rule.onNodeWithTag(HOME_VIEW_TAG).fetchSemanticsNode().boundsInRoot.top
    val searchBoundsAfter =
      rule.onNodeWithContentDescription("Search files").fetchSemanticsNode().boundsInRoot
    assertEquals(
      "HomeView top must not shift vertically when selecting a carousel item",
      homeTopBefore,
      homeTopAfter,
      0.5f,
    )
    assertEquals(
      "Search files left bound must not shift when selecting a carousel item",
      searchBoundsBefore.left,
      searchBoundsAfter.left,
      0.5f,
    )
    assertEquals(
      "Search files right bound must not shift when selecting a carousel item",
      searchBoundsBefore.right,
      searchBoundsAfter.right,
      0.5f,
    )

    rule.onNode(isFocused()).performKeyInput { pressKey(Key.Spacebar) }
    idle(h)
    assertEquals(
      "Spacebar on selected Home carousel card must open Quick Look",
      doc.path,
      h.s.quickLook,
    )
    h.vm.closeQuickLook()
    idle(h)

    // Escape must clear the carousel selection instead of being swallowed by nonListZoneFocused.
    assertEquals(setOf(doc.path), h.s.active.selection)
    rule.onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
    idle(h)
    assertTrue("Escape on Home must clear selection", h.s.active.selection.isEmpty())

    // Re-select and verify double-click opens the file.
    rule.onNodeWithTag(homeCarouselCardTag(doc.path)).performMouseInput { doubleClick() }
    idle(h)
    assertEquals(doc.path, h.events.filterIsInstance<UiEvent.OpenFile>().single().path)

    // Touch tap opens the file immediately on a single tap.
    PointerSource.resetForTest()
    h.events.clear()
    rule.onNodeWithTag(homeCarouselCardTag(img.path)).performTouchInput { click() }
    idle(h)
    assertEquals(img.path, h.events.filterIsInstance<UiEvent.OpenFile>().single().path)

    // Category filter chip narrows carousel to Videos, and "See more" carries that category into
    // Recents.
    rule
      .onNodeWithTag(homeCategoryChipTag(HomeRecentsCategory.Videos))
      .assertHeightIsAtLeast(48.dp)
      .performClick()
    idle(h)
    rule.onNodeWithTag(homeCategoryChipTag(HomeRecentsCategory.Videos)).assertIsSelected()
    rule.onNodeWithTag(homeCarouselCardTag(vid.path)).assertIsDisplayed()
    rule.onNodeWithTag(homeCarouselCardTag(doc.path)).assertDoesNotExist()
    rule.onNodeWithTag(homeCarouselCardTag(img.path)).assertDoesNotExist()

    rule
      .onNodeWithTag(HOME_SEE_ALL_TAG)
      .assertHeightIsAtLeast(48.dp)
      .assertWidthIsAtLeast(48.dp)
      .performClick()
    idle(h)
    assertEquals(FsPath.RECENTS_ROOT, h.s.active.path)
    assertEquals(SearchCategory.Videos, h.s.active.recentsFilter.category)
  }

  @Test
  fun folderCollectionAndStorageShortcutsNavigateOnSingleClickAndMeetTouchTargetMinimums() {
    val h = newHarness()
    val screenshotsDir = h.dir("Pictures/Screenshots")
    h.file("Pictures/Screenshots/shot1.png", "png")
    val customPinDir = h.dir("WorkProjects")
    val starredFile = h.file("Documents/roadmap.md", "# Roadmap")
    val trashedCandidate = h.file("Documents/old_draft.txt", "discard")

    // Move one file into Trash so Trash under Collections reports 1 item.
    h.navigate(File(h.root, "Documents").path)
    h.vm.click(trashedCandidate.path, ctrl = false, shift = false)
    h.vm.requestDelete(permanent = false)
    h.settle()
    h.navigate(FsPath.HOME_ROOT)

    h.vm.pin(customPinDir.path)
    SharedUi.updateMarks {
      Marks(
        starred = setOf(starredFile.path),
        tags = mapOf(starredFile.path to setOf(ColorTag.entries.first())),
      )
    }
    h.vm.refresh()
    h.settle()

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(h.vm)
      }
    }
    idle(h)

    // 0. Files section is hidden when no files are pinned.
    rule.onNodeWithTag(HOME_FILES_SECTION_TAG).assertDoesNotExist()

    // 1. Folder tiles meet >= 48dp touch targets; Downloads auto-creates canonical directory if
    // absent on single click.
    val downloadsExpected = File(h.root, "Download")
    assertFalse(downloadsExpected.exists())
    rule
      .onNodeWithTag(homeFolderCardTag(HomeFolderKind.Downloads))
      .assertIsDisplayed()
      .assertHeightIsAtLeast(48.dp)
      .assertWidthIsAtLeast(48.dp)
      .performMouseInput { click() }
    idle(h)
    assertTrue(
      "Clicking missing canonical Downloads tile should create it off main thread",
      downloadsExpected.isDirectory,
    )
    assertEquals(downloadsExpected.path, h.s.active.path)

    // Return to Home and verify Screenshots shortcut appears when present and navigates on single
    // click.
    h.vm.back()
    idle(h)
    assertEquals(FsPath.HOME_ROOT, h.s.active.path)
    rule
      .onNodeWithTag(homeFolderCardTag(HomeFolderKind.Screenshots))
      .performScrollTo()
      .assertIsDisplayed()
      .assertHeightIsAtLeast(48.dp)
      .performClick()
    idle(h)
    assertEquals(screenshotsDir.path, h.s.active.path)

    // Pinned folder appears under Folders (NOT Collections) and navigates on single click.
    h.navigate(FsPath.HOME_ROOT)
    idle(h)
    val pinnedFolderTag = homePinnedFolderCardTag(FsPath.normalize(customPinDir.path))
    rule
      .onNodeWithTag(homeCollectionCardTag("pin_${FsPath.normalize(customPinDir.path)}"))
      .assertDoesNotExist()
    rule
      .onNodeWithTag(pinnedFolderTag)
      .performScrollTo()
      .assertHeightIsAtLeast(48.dp)
      .performClick()
    idle(h)
    assertEquals(customPinDir.path, h.s.active.path)

    // Pin a regular file -> Files section appears and opens the file, then hides again when
    // unpinned.
    h.navigate(FsPath.HOME_ROOT)
    idle(h)
    h.vm.pin(starredFile.path)
    idle(h)
    rule.onNodeWithTag(HOME_FILES_SECTION_TAG).performScrollTo().assertIsDisplayed()
    val pinnedFileTag = homePinnedFileCardTag(FsPath.normalize(starredFile.path))
    rule
      .onNodeWithTag(homePinnedFolderCardTag(FsPath.normalize(starredFile.path)))
      .assertDoesNotExist()
    h.events.clear()
    rule.onNodeWithTag(pinnedFileTag).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
    idle(h)
    assertEquals(starredFile.path, h.events.filterIsInstance<UiEvent.OpenFile>().lastOrNull()?.path)

    h.navigate(FsPath.HOME_ROOT)
    h.vm.unpin(starredFile.path)
    idle(h)
    rule.onNodeWithTag(HOME_FILES_SECTION_TAG).assertDoesNotExist()

    // 2. Collections section: Starred, Trash, and active ColorTag navigate on single click (Safe
    // Folder stays hidden unless registered).
    if (HomeDashboard.SAFE_FOLDER_ROOT in h.s.localizedVirtualLabels) {
      rule.onNodeWithTag(homeCollectionCardTag("safe_folder")).performScrollTo().assertIsDisplayed()
    } else {
      rule.onNodeWithTag(homeCollectionCardTag("safe_folder")).assertDoesNotExist()
    }
    rule
      .onNodeWithTag(homeCollectionCardTag("starred"))
      .performScrollTo()
      .assertHeightIsAtLeast(48.dp)
      .performClick()
    idle(h)
    assertEquals(FsPath.STARRED_ROOT, h.s.active.path)

    h.navigate(FsPath.HOME_ROOT)
    idle(h)
    rule
      .onNodeWithTag(homeCollectionCardTag("trash"))
      .performScrollTo()
      .assertHeightIsAtLeast(48.dp)
      .performClick()
    idle(h)
    assertEquals(FsPath.TRASH_ROOT, h.s.active.path)

    h.navigate(FsPath.HOME_ROOT)
    idle(h)
    val colorTagId = homeCollectionCardTag("tag_${ColorTag.entries.first().name}")
    rule.onNodeWithTag(colorTagId).performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
    idle(h)
    assertEquals(FsPath.tagPath(ColorTag.entries.first()), h.s.active.path)

    // 3. All storage section: Internal storage navigates to primary root, and Other storage opens
    // Integrations settings.
    h.navigate(FsPath.HOME_ROOT)
    idle(h)
    val internalTag = homeStorageCardTag("vol_${FsPath.normalize(h.root.path)}")
    rule
      .onNodeWithTag(internalTag)
      .performScrollTo()
      .assertHeightIsAtLeast(48.dp)
      .assertWidthIsAtLeast(48.dp)
      .performClick()
    idle(h)
    assertEquals(h.root.path, h.s.active.path)

    h.navigate(FsPath.HOME_ROOT)
    idle(h)
    val otherStorageTag = homeStorageCardTag("other_storage")
    rule
      .onNodeWithTag(otherStorageTag)
      .performScrollTo()
      .assertHeightIsAtLeast(48.dp)
      .performClick()
    idle(h)
    val settingsDialog = h.s.dialog as? Dialog.Settings
    assertNotNull("Other storage card should open Settings", settingsDialog)
    assertEquals(SettingsSection.Integrations, settingsDialog?.initialSection)
  }

  @Test
  @Config(sdk = [35], qualifiers = "w1280dp-h600dp-land-xhdpi")
  fun scrollingHomeDownToBottomStaysAtBottomWithoutSnappingBack() {
    val h = newHarness()
    val now = System.currentTimeMillis()
    h.file("Pictures/photo.jpg", "jpg").apply { setLastModified(now - 5_000L) }
    val customPinDir = h.dir("WorkProjects")
    val pinnedDoc = h.file("Documents/brief.pdf", "%PDF-1.4")
    h.vm.pin(customPinDir.path)
    h.vm.pin(pinnedDoc.path)
    h.vm.refresh()
    h.settle()

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(h.vm)
      }
    }
    idle(h)

    val otherStorageTag = homeStorageCardTag("other_storage")
    // Swipe up repeatedly to scroll to the bottom of the Home dashboard.
    repeat(4) {
      rule.onNodeWithTag(HOME_LIST_TAG).performTouchInput { swipeUp() }
      rule.waitForIdle()
    }
    val boundsAfterScroll =
      rule.onNodeWithTag(otherStorageTag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot

    // Advance time and let frames settle to verify scrolling does NOT elastically snap back to the
    // top.
    rule.mainClock.advanceTimeBy(1_000L)
    idle(h)
    val boundsAfterSettle =
      rule.onNodeWithTag(otherStorageTag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
    assertEquals(
      "Home scroll position must remain stable at bottom instead of snapping back to top",
      boundsAfterScroll.top,
      boundsAfterSettle.top,
      2.0f,
    )
  }

  @Test
  fun homeContextMenusHideSidebarReorderAndUnpinWhileSidebarRetainsThem() {
    val h = newHarness()
    val downloadsDir = h.dir("Download")
    val customPinDir = h.dir("WorkProjects")
    val pinnedFile = h.file("Documents/notes.txt", "hello")
    h.vm.pin(downloadsDir.path)
    h.vm.pin(customPinDir.path)
    h.vm.pin(pinnedFile.path)
    h.vm.refresh()
    h.settle()

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(h.vm)
      }
    }
    idle(h)

    // 1. Right-clicking preset Downloads folder on Home omits Move up / Move down / Unpin from
    // sidebar.
    rule.onNodeWithTag(homeFolderCardTag(HomeFolderKind.Downloads)).performMouseInput {
      rightClick()
    }
    idle(h)
    rule.onNodeWithText("Open").assertIsDisplayed()
    rule.onNodeWithText("Move up").assertDoesNotExist()
    rule.onNodeWithText("Move down").assertDoesNotExist()
    rule.onNodeWithText("Unpin from sidebar").assertDoesNotExist()
    rule.onNodeWithTag(HOME_VIEW_TAG).performMouseInput { click() }
    idle(h)

    // 2. Right-clicking custom pinned folder on Home omits Move up / Move down / Unpin from
    // sidebar.
    rule
      .onNodeWithTag(homePinnedFolderCardTag(FsPath.normalize(customPinDir.path)))
      .performScrollTo()
      .performMouseInput { rightClick() }
    idle(h)
    rule.onNodeWithText("Open").assertIsDisplayed()
    rule.onNodeWithText("Move up").assertDoesNotExist()
    rule.onNodeWithText("Move down").assertDoesNotExist()
    rule.onNodeWithText("Unpin from sidebar").assertDoesNotExist()
    rule.onNodeWithTag(HOME_VIEW_TAG).performMouseInput { click() }
    idle(h)

    // 3. Right-clicking pinned file on Home shows Show in enclosing folder and omits Move up / Move
    // down / Unpin.
    rule
      .onNodeWithTag(homePinnedFileCardTag(FsPath.normalize(pinnedFile.path)))
      .performScrollTo()
      .performMouseInput { rightClick() }
    idle(h)
    rule.onNodeWithText("Show in enclosing folder").assertIsDisplayed()
    rule.onNodeWithText("Move up").assertDoesNotExist()
    rule.onNodeWithText("Move down").assertDoesNotExist()
    rule.onNodeWithText("Unpin from sidebar").assertDoesNotExist()
    rule.onNodeWithTag(HOME_VIEW_TAG).performMouseInput { click() }
    idle(h)

    // 4. Right-clicking the same pinned folder in the Sidebar STILL shows Move up, Move down, and
    // Unpin from sidebar.
    val sidebarPinNodes = rule.onAllNodesWithText("WorkProjects")
    sidebarPinNodes[0].performMouseInput { rightClick() }
    idle(h)
    rule.onNodeWithText("Move up").assertIsDisplayed()
    rule.onNodeWithText("Move down").assertIsDisplayed()
    rule.onNodeWithText("Unpin from sidebar").assertIsDisplayed()
  }

  @Test
  fun allStorageShowsLinuxFilesMountPromptAndTriggersMountRequest() {
    val app = ApplicationProvider.getApplicationContext<Application>()
    val guestAuth = "com.android.virtualization.terminal.guestdocuments"
    val shadowPm = shadowOf(app.packageManager)
    val guestComp =
      ComponentName(
        "com.android.virtualization.terminal",
        "com.android.virtualization.terminal.GuestDocumentsProvider",
      )
    shadowPm.addOrUpdateProvider(
      ProviderInfo().apply {
        packageName = guestComp.packageName
        name = guestComp.className
        authority = guestAuth
        exported = true
        grantUriPermissions = true
        applicationInfo =
          ApplicationInfo().apply {
            packageName = guestComp.packageName
            flags = ApplicationInfo.FLAG_SYSTEM
          }
      },
    )
    shadowPm.addIntentFilterForProvider(
      guestComp,
      IntentFilter(DocumentsContract.PROVIDER_INTERFACE),
    )

    val h = newHarness()
    assertEquals(guestAuth, h.s.linuxProviderAuthority)

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(h.vm)
      }
    }
    idle(h)

    h.events.clear()
    val linuxPromptTag = homeStorageCardTag("linux_mount_prompt")
    rule
      .onNodeWithTag(linuxPromptTag)
      .performScrollTo()
      .assertIsDisplayed()
      .assertHeightIsAtLeast(48.dp)
      .performClick()
    idle(h)

    val pickEvent = h.events.filterIsInstance<UiEvent.PickDocumentTree>().lastOrNull()
    assertNotNull(
      "Clicking Linux files under All storage must request mounting Linux files",
      pickEvent,
    )
    assertEquals(
      DocumentsContract.buildRootUri(guestAuth, GooglebookEcosystem.AVF_GUEST_ROOT_ID),
      pickEvent?.initialUri,
    )
  }

  @Test
  fun safeFolderCardAppearsUnderCollectionsWhenRegisteredAndRespectsVisibilityAndPicker() {
    val h = newHarness()
    SharedUi.setShowSafeFolderInSidebar(true)
    var showSafe by mutableStateOf(true)
    var pickerActive by mutableStateOf(false)

    rule.setContent {
      WayfinderTheme(false) {
        val base =
          h.s.copy(
            localizedVirtualLabels =
              h.s.localizedVirtualLabels + (HomeDashboard.SAFE_FOLDER_ROOT to "Safe Folder"),
            showSafeFolderInSidebar = showSafe,
          )
        val state =
          if (pickerActive) {
            base.copy(picker = PickerRequest(mode = PickerMode.OpenFile))
          } else {
            base
          }
        HomeView(vm = h.vm, s = state, tab = state.active, active = true)
      }
    }
    idle(h)

    val safeTag = homeCollectionCardTag("safe_folder")
    rule
      .onNodeWithTag(safeTag)
      .performScrollTo()
      .assertIsDisplayed()
      .assertHeightIsAtLeast(48.dp)
      .assertWidthIsAtLeast(48.dp)
    rule.onNodeWithText("Safe Folder").assertIsDisplayed()

    // Toggling "Hide Safe Folder" (showSafeFolderInSidebar = false) hides it on Home immediately.
    showSafe = false
    rule.waitForIdle()
    rule.onNodeWithTag(safeTag).assertDoesNotExist()

    // Re-enabling "Show Safe Folder in sidebar" restores the card on Home immediately.
    showSafe = true
    rule.waitForIdle()
    rule.onNodeWithTag(safeTag).performScrollTo().assertIsDisplayed()

    // Safe Folder must stay hidden on Home in document picker mode even when enabled.
    pickerActive = true
    rule.waitForIdle()
    rule.onNodeWithTag(safeTag).assertDoesNotExist()
  }

  @Test
  fun homeDoesNotDuplicateSelectionActionsWhenFileOpsBarIsVisibleAndSupportsKeyboardNavigation() {
    val h = newHarness()
    val now = System.currentTimeMillis()
    val doc = h.file("Documents/plan.pdf", "%PDF-1.4").apply { setLastModified(now - 5_000L) }
    val workDir = h.dir("WorkDir")
    h.vm.setFileOpsBar(FileOpsBarMode.On)
    h.navigate(workDir.path)
    h.navigate(FsPath.HOME_ROOT)
    h.vm.refresh()
    h.settle()

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(h.vm)
      }
    }
    idle(h)

    // Selecting a Home carousel item with FileOpsBarMode.On on a > 960dp window must NOT render
    // duplicate SelectionActions.
    rule.onNodeWithTag(homeCarouselCardTag(doc.path)).performMouseInput { click() }
    idle(h)
    assertEquals(setOf(doc.path), h.s.active.selection)
    val copyButtons = rule.onAllNodesWithContentDescription("Copy").fetchSemanticsNodes()
    assertEquals(
      "Expected single Copy action from FileOpsBar without duplicate Toolbar SelectionActions",
      1,
      copyButtons.size,
    )

    // Escape clears selection, then Backspace navigates back to WorkDir.
    rule.onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
    idle(h)
    assertTrue(h.s.active.selection.isEmpty())

    rule.onNode(isFocused()).performKeyInput { pressKey(Key.Backspace) }
    idle(h)
    assertEquals("Backspace from Home must navigate back", workDir.path, h.s.active.path)

    // Return to Home, enable dual-pane, and verify F6 switches active pane instead of collapsing to
    // focusFileList.
    h.navigate(FsPath.HOME_ROOT)
    h.vm.toggleDualPane()
    idle(h)
    assertFalse(h.s.rightActive)
    rule.onNode(isFocused()).performKeyInput { pressKey(Key.F6) }
    idle(h)
    assertTrue("F6 in dual-pane on Home must switch to the opposite pane", h.s.rightActive)
  }

  @Test
  @Config(sdk = [35], qualifiers = "w360dp-h800dp-port-xhdpi")
  fun compactPhoneViewportRendersHomeCardsWithoutClippingAndMaintains48dpTargets() {
    val h = newHarness()
    val recent =
      h.file("Pictures/mobile.jpg", "jpg").apply {
        setLastModified(System.currentTimeMillis() - 3_000L)
      }
    h.vm.refresh()
    h.settle()

    rule.setContent {
      WayfinderTheme(true) {
        AppRoot(h.vm)
      }
    }
    idle(h)

    rule.onNodeWithTag(HOME_VIEW_TAG).assertIsDisplayed()
    rule.onNodeWithTag(HOME_CAROUSEL_TAG).assertIsDisplayed()
    rule.onNodeWithTag(homeCarouselCardTag(recent.path)).assertIsDisplayed()
    rule.onNodeWithTag(HOME_SEE_ALL_TAG).assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
    rule
      .onNodeWithTag(homeFolderCardTag(HomeFolderKind.Downloads))
      .assertHeightIsAtLeast(48.dp)
      .assertWidthIsAtLeast(48.dp)

    val otherStorageTag = homeStorageCardTag("other_storage")
    rule
      .onNodeWithTag(otherStorageTag)
      .performScrollTo()
      .assertIsDisplayed()
      .assertHeightIsAtLeast(48.dp)
      .assertWidthIsAtLeast(48.dp)
  }
}
