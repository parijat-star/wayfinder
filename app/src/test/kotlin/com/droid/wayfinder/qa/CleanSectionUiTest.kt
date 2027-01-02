// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.R
import com.droid.wayfinder.data.CleanCategoryId
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.PickerMode
import com.droid.wayfinder.data.TreemapColorMode
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.CLEAN_REVIEW_PRIMARY_ACTION_TAG
import com.droid.wayfinder.ui.CLEAN_STALE_RESCAN_TAG
import com.droid.wayfinder.ui.CLEAN_START_SCAN_TAG
import com.droid.wayfinder.ui.CLEAN_TRASH_CARD_EMPTY_TAG
import com.droid.wayfinder.ui.CLEAN_TRASH_CARD_OPEN_TAG
import com.droid.wayfinder.ui.CLEAN_TRASH_CONFIRM_BUTTON_TAG
import com.droid.wayfinder.ui.CLEAN_VIEW_ROOT_TAG
import com.droid.wayfinder.ui.CleanCompactSection
import com.droid.wayfinder.ui.FocusCoordinator
import com.droid.wayfinder.ui.LocalFocusCoordinator
import com.droid.wayfinder.ui.TREEMAP_CANVAS_TAG
import com.droid.wayfinder.ui.TREEMAP_COLOR_TOGGLE_TAG
import com.droid.wayfinder.ui.resolveAddress
import com.droid.wayfinder.ui.theme.WayfinderTheme
import java.io.File
import java.io.RandomAccessFile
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
class CleanSectionUiTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
  private var h: VmHarness? = null

  @Before
  fun setUp() {
    MainActivity.hasAccessOverride = { true }
  }

  @After
  fun tearDown() {
    MainActivity.hasAccessOverride = null
    h?.close()
  }

  private fun idle(harness: VmHarness) {
    rule.waitForIdle()
    harness.settle(timeoutMs = 15_000)
    rule.waitForIdle()
  }

  private fun writeSizedFile(
    file: File,
    sizeBytes: Int,
    seedByte: Byte,
    modifiedMs: Long? = null,
  ): File {
    file.parentFile?.mkdirs()
    val buf = ByteArray(sizeBytes) { i -> ((i * 31 + seedByte.toInt()) and 0xFF).toByte() }
    file.writeBytes(buf)
    if (modifiedMs != null) {
      file.setLastModified(modifiedMs)
    }
    return file
  }

  private fun writeSparseLargeFile(file: File, sizeBytes: Long, modifiedMs: Long? = null): File {
    file.parentFile?.mkdirs()
    RandomAccessFile(file, "rw").use { raf ->
      raf.setLength(sizeBytes)
      raf.seek(0L)
      raf.write(byteArrayOf(0x57, 0x46, 0x34, 0x4B))
    }
    if (modifiedMs != null) {
      file.setLastModified(modifiedMs)
    }
    return file
  }

  @Test
  fun sidebarQuickAccessManualScanPromptDefaultFileTypeColorsAndAddressBarDriveCleanView() {
    val harness = VmHarness().also { h = it }
    val now = System.currentTimeMillis()
    val sixtyDaysAgo = now - 60L * 86_400_000L

    writeSparseLargeFile(
      File(harness.root, "Movies/vacation_4k.mkv"),
      55_000_000L,
      now - 86_400_000L,
    )
    writeSizedFile(File(harness.root, "Download/app_release.apk"), 64 * 1024, 7, sixtyDaysAgo)
    writeSizedFile(
      File(harness.root, "Pictures/Screenshots/Screenshot_20250101.png"),
      32 * 1024,
      11,
      sixtyDaysAgo,
    )
    writeSizedFile(File(harness.root, "Documents/spec.pdf"), 24 * 1024, 19, sixtyDaysAgo)
    writeSizedFile(File(harness.root, "Documents/spec (1).pdf"), 24 * 1024, 19, now - 3_600_000L)
    writeSizedFile(File(harness.root, "Logs/session.tmp"), 12 * 1024, 23, sixtyDaysAgo)

    val focusCoord = FocusCoordinator()
    var currentDensity = Density(2f)
    rule.setContent {
      currentDensity = LocalDensity.current
      CompositionLocalProvider(LocalFocusCoordinator provides focusCoord) {
        WayfinderTheme(false) {
          AppRoot(harness.vm)
        }
      }
    }
    idle(harness)

    // 1. Click "Clean" under "Quick access" in the Sidebar -> MUST NOT auto-scan! Shows prompt +
    // scan duration warning.
    rule
      .onNodeWithText(harness.app.getString(R.string.nav_clean))
      .assertIsDisplayed()
      .performClick()
    idle(harness)
    assertEquals(FsPath.CLEAN_ROOT, harness.s.active.path)

    val cleanController = harness.vm.cleanController
    assertFalse(
      "Opening Clean tab must not auto-start a full storage scan",
      cleanController.state.value.scanning,
    )
    assertNull(
      "Snapshot must remain null until user explicitly starts scan",
      cleanController.state.value.snapshot,
    )
    rule.onNodeWithText(harness.app.getString(R.string.clean_prompt_title)).assertIsDisplayed()
    rule.onNodeWithText(harness.app.getString(R.string.clean_prompt_body)).assertIsDisplayed()
    assertCleanSemanticsAndTouchTargets(currentDensity, "CleanPreScanPrompt")

    // Click "Scan storage" to explicitly start the scan
    rule.onNodeWithTag(CLEAN_START_SCAN_TAG).assertIsDisplayed().performClick()
    harness.until(what = "Clean scan finished") {
      !cleanController.state.value.scanning && cleanController.state.value.snapshot != null
    }
    idle(harness)

    // 2. Verify wide Googlebook desktop split renders BOTH WinDirStat treemap and Recommendations,
    // defaulting to Color by file type
    rule.onNodeWithTag(TREEMAP_CANVAS_TAG).assertIsDisplayed()
    rule
      .onNodeWithText(harness.app.getString(R.string.clean_tab_recommendations))
      .assertIsDisplayed()
    rule
      .onNodeWithText(harness.app.getString(R.string.clean_last_scanned_just_now))
      .assertIsDisplayed()
    assertEquals(TreemapColorMode.ByFileType, cleanController.state.value.colorMode)
    rule.onNodeWithText(harness.app.getString(R.string.clean_color_by_type)).assertIsDisplayed()

    // 3. 1-click toggle switches from default Color by file type -> Color by folder -> back to
    // Color by file type
    rule.onNodeWithTag(TREEMAP_COLOR_TOGGLE_TAG).assertIsDisplayed().performClick()
    idle(harness)
    assertEquals(TreemapColorMode.ByDirectory, cleanController.state.value.colorMode)
    rule.onNodeWithText(harness.app.getString(R.string.clean_color_by_folder)).assertIsDisplayed()

    rule.onNodeWithTag(TREEMAP_COLOR_TOGGLE_TAG).performClick()
    idle(harness)
    assertEquals(TreemapColorMode.ByFileType, cleanController.state.value.colorMode)
    rule.onNodeWithText(harness.app.getString(R.string.clean_color_by_type)).assertIsDisplayed()

    // 4. Drill into a directory in the treemap and zoom back out
    val moviesDir = File(harness.root, "Movies").path
    rule.runOnUiThread { cleanController.zoomInto(moviesDir) }
    idle(harness)
    assertTrue(cleanController.state.value.canZoomOut)
    rule
      .onNodeWithContentDescription(harness.app.getString(R.string.clean_zoom_out))
      .assertIsDisplayed()
      .performClick()
    idle(harness)
    assertFalse(cleanController.state.value.canZoomOut)

    // 5. Verify address bar resolution ("clean" and "clean://") and Alt+Shift+C keyboard shortcut
    // restore cached scan without rescanning
    assertEquals(FsPath.CLEAN_ROOT, resolveAddress("clean", harness.s))
    assertEquals(FsPath.CLEAN_ROOT, resolveAddress("clean://", harness.s))

    harness.navigate(File(harness.root, "Documents").path)
    idle(harness)
    assertEquals(File(harness.root, "Documents").path, harness.s.active.path)

    val t0 = SystemClock.uptimeMillis()
    val meta =
      KeyEvent.META_ALT_ON or
        KeyEvent.META_ALT_LEFT_ON or
        KeyEvent.META_SHIFT_ON or
        KeyEvent.META_SHIFT_LEFT_ON
    rule.runOnUiThread {
      val decor = rule.activity.window.decorView
      decor.dispatchKeyEvent(KeyEvent(t0, t0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, 0, meta))
      decor.dispatchKeyEvent(KeyEvent(t0, t0 + 5, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_C, 0, meta))
    }
    idle(harness)
    assertEquals(FsPath.CLEAN_ROOT, harness.s.active.path)
    assertNotNull(
      "Returning to Clean tab must preserve cached snapshot",
      cleanController.state.value.snapshot,
    )

    // 6. Verify Clean desktop semantics and >= 48dp touch targets
    assertCleanSemanticsAndTouchTargets(currentDensity, "CleanDesktopSplit")
  }

  @Test
  fun duplicateFilesReviewKeepsOriginalMovesCopiesToTrashAndRestoresOnUndo() {
    val harness = VmHarness().also { h = it }
    val now = System.currentTimeMillis()
    val original =
      writeSizedFile(
        File(harness.root, "Documents/quarterly_budget.xlsx"),
        20 * 1024,
        42,
        now - 10L * 86_400_000L,
      )
    val copyOne =
      writeSizedFile(
        File(harness.root, "Documents/quarterly_budget (1).xlsx"),
        20 * 1024,
        42,
        now - 5L * 86_400_000L,
      )
    val copyTwo =
      writeSizedFile(
        File(harness.root, "Download/quarterly_budget copy.xlsx"),
        20 * 1024,
        42,
        now - 86_400_000L,
      )

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    harness.navigate(FsPath.CLEAN_ROOT)
    idle(harness)
    val controller = harness.vm.cleanController
    rule.onNodeWithTag(CLEAN_START_SCAN_TAG).assertIsDisplayed().performClick()
    harness.until(what = "Duplicate scan finished") {
      !controller.state.value.scanning && controller.state.value.report != null
    }
    idle(harness)

    val dupCard = controller.state.value.report?.cardById(CleanCategoryId.DuplicateFiles)
    assertNotNull("Expected DuplicateFiles recommendation card", dupCard)
    assertEquals(40L * 1024L, dupCard!!.reclaimableBytes)

    // Open Duplicate files review
    rule.runOnUiThread { controller.openCategoryReview(CleanCategoryId.DuplicateFiles) }
    idle(harness)

    // Canonical original must be badged and UNCHECKED; redundant copies must be pre-selected
    rule
      .onNodeWithText(harness.app.getString(R.string.clean_dup_original_badge))
      .assertIsDisplayed()
    val selectedBefore = controller.state.value.reviewSelectedPaths
    assertFalse("Original file must remain unchecked by default", original.path in selectedBefore)
    assertTrue("Copy 1 must be checked by default", copyOne.path in selectedBefore)
    assertTrue("Copy 2 must be checked by default", copyTwo.path in selectedBefore)

    // Click "Move ... to Trash" button
    rule.onNodeWithTag(CLEAN_REVIEW_PRIMARY_ACTION_TAG).assertIsDisplayed().performClick()
    idle(harness)
    harness.until(what = "Duplicate copies pruned after move to Trash") {
      controller.state.value.report?.cardById(CleanCategoryId.DuplicateFiles) == null
    }
    idle(harness)

    assertTrue("Original file must remain untouched on disk", original.exists())
    assertFalse("Redundant copy 1 should be moved to Trash", copyOne.exists())
    assertFalse("Redundant copy 2 should be moved to Trash", copyTwo.exists())
    assertNull(
      "Review view should close automatically when no duplicates remain",
      controller.state.value.activeReviewCategory,
    )

    // Undo restores both copies from Trash and marks recommendations stale without auto-scanning
    // disk
    harness.vm.undo()
    idle(harness)
    harness.until(what = "Undo restores copies and marks recommendations stale") {
      copyOne.exists() && copyTwo.exists() && controller.state.value.recommendationsStale
    }
    assertFalse(
      "Undo must NOT silently trigger an unrequested full disk scan",
      controller.state.value.scanning,
    )
    assertTrue("Copy 1 restored on Undo", copyOne.exists())
    assertTrue("Copy 2 restored on Undo", copyTwo.exists())

    // Explicit rescan restores the duplicate card
    rule.runOnUiThread { controller.rescan(harness.root.path) }
    harness.until(what = "Explicit rescan restores duplicate card") {
      !controller.state.value.scanning &&
        !controller.state.value.recommendationsStale &&
        controller.state.value.report?.cardById(CleanCategoryId.DuplicateFiles) != null
    }
  }

  @Test
  fun junkReviewCleansTempFilesAndStagedCacheWhilePreservingEncryptedCache() {
    val harness = VmHarness().also { h = it }
    val now = System.currentTimeMillis()
    val tempLog =
      writeSizedFile(File(harness.root, "Logs/old_trace.tmp"), 16 * 1024, 9, now - 5L * 86_400_000L)
    val stalePart =
      writeSizedFile(
        File(harness.root, "Download/video.mp4.crdownload"),
        32 * 1024,
        13,
        now - 3L * 86_400_000L,
      )
    val activePart =
      writeSizedFile(
        File(harness.root, "Download/fresh.zip.crdownload"),
        32 * 1024,
        15,
        now - 60_000L,
      )

    val safeThumbCache =
      writeSizedFile(File(harness.app.cacheDir, "thumbs/preview_1.jpg"), 10 * 1024, 3)
    val protectedEncCache =
      writeSizedFile(File(harness.app.cacheDir, "zip-open/enc/session_secret.bin"), 8 * 1024, 5)

    try {
      rule.setContent {
        WayfinderTheme(false) {
          AppRoot(harness.vm)
        }
      }
      idle(harness)

      harness.navigate(FsPath.CLEAN_ROOT)
      idle(harness)
      val controller = harness.vm.cleanController
      rule.onNodeWithTag(CLEAN_START_SCAN_TAG).assertIsDisplayed().performClick()
      harness.until(what = "Junk scan finished") {
        !controller.state.value.scanning && controller.state.value.report != null
      }
      idle(harness)

      val junkCard = controller.state.value.report?.cardById(CleanCategoryId.JunkFiles)
      assertNotNull("Expected JunkFiles card", junkCard)
      val junkPaths = junkCard!!.files.map { it.path }.toSet()
      assertTrue(tempLog.path in junkPaths)
      assertTrue("Stale (>24h) .crdownload should be flagged", stalePart.path in junkPaths)
      assertFalse("Active (<24h) .crdownload must NOT be flagged", activePart.path in junkPaths)
      assertTrue(
        "Clearable app staged cache bytes should be counted",
        junkCard.includesAppCacheBytes >= 10 * 1024L,
      )

      rule.runOnUiThread { controller.openCategoryReview(CleanCategoryId.JunkFiles) }
      idle(harness)
      rule
        .onNodeWithText(harness.app.getString(R.string.clean_junk_app_cache_row))
        .assertIsDisplayed()

      rule.onNodeWithTag(CLEAN_REVIEW_PRIMARY_ACTION_TAG).assertIsDisplayed().performClick()
      idle(harness)
      harness.until(what = "App cache cleared and junk files trashed") {
        !safeThumbCache.exists() && !tempLog.exists()
      }

      assertFalse("Temp log moved to Trash", tempLog.exists())
      assertFalse("Stale partial download moved to Trash", stalePart.exists())
      assertTrue("Recent in-progress partial download kept safe", activePart.exists())
      assertFalse("Clearable thumbnail cache deleted", safeThumbCache.exists())
      assertTrue(
        "Active encrypted archive session cache MUST remain intact",
        protectedEncCache.exists(),
      )
    } finally {
      safeThumbCache.delete()
      protectedEncCache.delete()
    }
  }

  @Test
  @Config(sdk = [35], qualifiers = "w360dp-h800dp-port-xhdpi")
  fun compactViewportSegmentedTabsAndTouchTargetsWorkWithoutOverflow() {
    val harness = VmHarness().also { h = it }
    val now = System.currentTimeMillis()
    writeSizedFile(File(harness.root, "Download/setup.apk"), 48 * 1024, 31, now - 45L * 86_400_000L)
    writeSizedFile(
      File(harness.root, "Pictures/Screenshots/Screenshot_old.png"),
      24 * 1024,
      37,
      now - 45L * 86_400_000L,
    )

    var currentDensity = Density(2f)
    rule.setContent {
      currentDensity = LocalDensity.current
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    harness.navigate(FsPath.CLEAN_ROOT)
    idle(harness)
    val controller = harness.vm.cleanController
    rule.onNodeWithTag(CLEAN_START_SCAN_TAG).assertIsDisplayed().performClick()
    harness.until(what = "Compact Clean scan finished") {
      !controller.state.value.scanning && controller.state.value.snapshot != null
    }
    idle(harness)

    // Default compact sub-tab is Recommendations
    assertEquals(CleanCompactSection.Recommendations, controller.state.value.compactSection)
    assertCleanSemanticsAndTouchTargets(currentDensity, "CleanCompactRecommendations")

    // Switch to Storage map segmented tab
    rule
      .onNodeWithText(harness.app.getString(R.string.clean_tab_storage_map))
      .assertIsDisplayed()
      .performClick()
    idle(harness)
    assertEquals(CleanCompactSection.StorageMap, controller.state.value.compactSection)
    rule.onNodeWithTag(TREEMAP_CANVAS_TAG).assertIsDisplayed()
    assertCleanSemanticsAndTouchTargets(currentDensity, "CleanCompactStorageMap")
  }

  @Test
  fun pickerModeAndActionPathSanitizerBlockCleanAccessAndOutOfBoundsPaths() {
    // 1. Picker mode must reject starting on clean:// and block navigating or executing Clean
    // deletes
    val pickerHarness =
      VmHarness(
          startExtras =
            mapOf(
              BrowserViewModel.EXTRA_PICKER to true,
              BrowserViewModel.EXTRA_PICKER_MODE to PickerMode.OpenFile.name,
              BrowserViewModel.EXTRA_PATH to FsPath.CLEAN_ROOT,
            ),
        )
        .also { h = it }
    val victimInPicker = pickerHarness.file("Download/keep_safe.txt", "safe")

    assertFalse(
      "Picker mode must never start on clean://",
      pickerHarness.s.active.path == FsPath.CLEAN_ROOT,
    )
    pickerHarness.vm.navigate(FsPath.CLEAN_ROOT)
    pickerHarness.settle()
    assertFalse(
      "Picker mode must block navigating to clean://",
      pickerHarness.s.active.path == FsPath.CLEAN_ROOT,
    )

    pickerHarness.vm.cleanMovePathsToTrash(listOf(victimInPicker.path))
    pickerHarness.vm.cleanRequestPermanentDelete(listOf(victimInPicker.path))
    pickerHarness.settle()
    assertTrue("Picker mode must block cleanMovePathsToTrash", victimInPicker.exists())
    assertNull("Picker mode must block cleanRequestPermanentDelete", pickerHarness.s.dialog)
    pickerHarness.close()

    // 2. Normal mode action sanitizer must reject volume root itself, app-private data, and system
    // paths
    val normalHarness = VmHarness().also { h = it }
    val privateFile =
      File(normalHarness.app.applicationInfo.dataDir, "shared_prefs/secret.xml").apply {
        parentFile?.mkdirs()
        writeText("<map/>")
      }
    try {
      val forbiddenTargets =
        listOf(
          normalHarness.root.path,
          privateFile.path,
          "/data/system/packages.xml",
          "/proc/self/cmdline",
          FsPath.CLEAN_ROOT,
        )
      normalHarness.vm.cleanMovePathsToTrash(forbiddenTargets)
      normalHarness.settle()
      assertTrue(
        "Private app data file must never be trashed by Clean action",
        privateFile.exists(),
      )
      assertTrue("Storage volume root must remain intact", normalHarness.root.isDirectory)

      normalHarness.vm.cleanRequestPermanentDelete(forbiddenTargets)
      normalHarness.settle()
      assertNull(
        "Out-of-bounds paths must never open permanent Delete dialog",
        normalHarness.s.dialog,
      )
    } finally {
      privateFile.delete()
    }
  }

  @Test
  fun largeFiles500MbFilterChipShowsEmptyStateWithoutCrashWhenMaxFileIs327MbAndAospIntentHighlightsUnusedApps() {
    val harness = VmHarness().also { h = it }
    val now = System.currentTimeMillis()
    val mkv327 =
      writeSparseLargeFile(
        File(harness.root, "Movies/remux_327mb.mkv"),
        327_000_000L,
        now - 86_400_000L,
      )
    val mp475 =
      writeSparseLargeFile(
        File(harness.root, "Movies/clip_75mb.mp4"),
        75_000_000L,
        now - 86_400_000L,
      )

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    harness.navigate(FsPath.CLEAN_ROOT)
    idle(harness)
    val controller = harness.vm.cleanController
    rule.onNodeWithTag(CLEAN_START_SCAN_TAG).assertIsDisplayed().performClick()
    harness.until(what = "Large files scan finished") {
      !controller.state.value.scanning && controller.state.value.report != null
    }
    idle(harness)

    rule.runOnUiThread { controller.openCategoryReview(CleanCategoryId.LargeFiles) }
    idle(harness)

    // Default 50 MB+ shows both 327 MB .mkv and 75 MB .mp4
    rule.onNodeWithText(mkv327.name).assertIsDisplayed()
    rule.onNodeWithText(mp475.name).assertIsDisplayed()

    // Switch to 100 MB+ chip -> filters pre-indexed list instantly to 327 MB .mkv
    val chip100Label =
      harness.app.getString(
        R.string.clean_filter_size_min_format,
        com.droid.wayfinder.data.formatSize(100_000_000L, java.util.Locale.US),
      )
    val chip500Label =
      harness.app.getString(
        R.string.clean_filter_size_min_format,
        com.droid.wayfinder.data.formatSize(500_000_000L, java.util.Locale.US),
      )
    rule.onNodeWithText(chip100Label).assertIsDisplayed().performClick()
    idle(harness)
    assertEquals(
      listOf(mkv327.path),
      controller.state.value.activeReviewCard?.files?.map { it.path },
    )
    rule.onNodeWithText(mkv327.name).assertIsDisplayed()

    // Click 500 MB+ chip when max file on disk is 327 MB -> MUST NOT crash or unmount review!
    rule.onNodeWithText(chip500Label).assertIsDisplayed().performClick()
    idle(harness)
    assertEquals(CleanCategoryId.LargeFiles, controller.state.value.activeReviewCategory)
    assertTrue(controller.state.value.activeReviewCard?.files.orEmpty().isEmpty())
    rule
      .onNodeWithText(harness.app.getString(R.string.clean_filter_empty_title))
      .assertIsDisplayed()

    // Click back to 100 MB+ chip -> 327 MB .mkv reappears immediately!
    rule.onNodeWithText(chip100Label).assertIsDisplayed().performClick()
    idle(harness)
    rule.onNodeWithText(mkv327.name).assertIsDisplayed()

    // Verify AOSP Unused Apps candidate intents carry Settings$AppDashboardActivity +
    // hibernated_apps highlight extras
    val candidateIntents =
      com.droid.wayfinder.data.CleanRecommendations.unusedAppsCandidateIntents()
    assertEquals(android.content.Intent.ACTION_MANAGE_UNUSED_APPS, candidateIntents[0].action)
    assertEquals(android.provider.Settings.ACTION_APPLICATION_SETTINGS, candidateIntents[1].action)
    assertEquals(
      "com.android.settings.Settings\$AppDashboardActivity",
      candidateIntents[1].component?.className,
    )
    assertEquals(
      com.droid.wayfinder.data.CleanRecommendations.HIBERNATED_APPS_PREF_KEY,
      candidateIntents[1].getStringExtra(
        com.droid.wayfinder.data.CleanRecommendations.EXTRA_SETTINGS_FRAGMENT_ARG_KEY,
      ),
    )
    val showBundle =
      candidateIntents[1].getBundleExtra(
        com.droid.wayfinder.data.CleanRecommendations.EXTRA_SETTINGS_SHOW_FRAGMENT_ARGS,
      )
    assertNotNull(showBundle)
    assertEquals(
      com.droid.wayfinder.data.CleanRecommendations.HIBERNATED_APPS_PREF_KEY,
      showBundle!!.getString(
        com.droid.wayfinder.data.CleanRecommendations.EXTRA_SETTINGS_FRAGMENT_ARG_KEY,
      ),
    )
  }

  @Test
  fun persistentCacheDisplaysElapsedTimeHidesStaleRecommendationsPast30mAndExpiresPast24h() {
    val harness = VmHarness().also { h = it }
    val isolatedCacheDir =
      File(harness.app.cacheDir, "clean_ui_test_cache_${System.nanoTime()}").apply { mkdirs() }
    var fakeClockMs = 1_765_000_000_000L
    val controller = harness.vm.cleanController
    controller.cacheBaseDirProvider = { isolatedCacheDir }
    controller.clockMs = { fakeClockMs }

    writeSizedFile(
      File(harness.root, "Logs/leftover.tmp"),
      24 * 1024,
      17,
      fakeClockMs - 10L * 86_400_000L,
    )
    writeSparseLargeFile(
      File(harness.root, "Movies/sample.mkv"),
      60_000_000L,
      fakeClockMs - 86_400_000L,
    )

    try {
      var currentDensity = Density(2f)
      rule.setContent {
        currentDensity = LocalDensity.current
        WayfinderTheme(false) {
          AppRoot(harness.vm)
        }
      }
      idle(harness)

      harness.navigate(FsPath.CLEAN_ROOT)
      idle(harness)
      rule.onNodeWithTag(CLEAN_START_SCAN_TAG).assertIsDisplayed().performClick()
      harness.until(what = "Initial cached scan finished") {
        !controller.state.value.scanning && controller.state.value.snapshot != null
      }
      idle(harness)
      rule
        .onNodeWithText(harness.app.getString(R.string.clean_last_scanned_just_now))
        .assertIsDisplayed()

      // Verify cold-restart disk-cache restoration on a brand-new CleanController without
      // rescanning
      val coldController =
        com.droid.wayfinder.ui
          .CleanController(
            app = harness.app,
            scope =
              harness.vm.let {
                kotlinx.coroutines.CoroutineScope(
                  kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main,
                )
              },
            privateDirsProvider = { emptyList() },
            isTrashPath = { false },
            trashSummaryProvider = { 0L to 0 },
            onSyncCleanTabState = { _, _, _, _ -> },
            onToast = {},
          )
          .also {
            it.cacheBaseDirProvider = { isolatedCacheDir }
            it.clockMs = { fakeClockMs + 5L * 60_000L }
          }
      coldController.ensureLoaded(harness.root.path)
      harness.until(what = "Cold CleanController restored snapshot from disk cache") {
        !coldController.state.value.checkingCache && coldController.state.value.snapshot != null
      }
      assertFalse(
        "Cold cache load must not start a storage scan",
        coldController.state.value.scanning,
      )
      assertNotNull(coldController.state.value.report?.cardById(CleanCategoryId.LargeFiles))

      // Advance 12 minutes -> shows "Last scanned 12 minutes ago" and keeps recommendations visible
      fakeClockMs += 12L * 60_000L
      rule.runOnUiThread { controller.refreshClock() }
      idle(harness)
      assertFalse(controller.state.value.recommendationsStale)
      rule.onNodeWithText("Last scanned 12 minutes ago").assertIsDisplayed()
      rule.onNodeWithText(harness.app.getString(R.string.clean_cat_junk_title)).assertIsDisplayed()

      // Advance to 45 minutes (>= 30m staleness cutoff) -> storage treemap stays visible,
      // recommendations pause!
      fakeClockMs += 33L * 60_000L
      rule.runOnUiThread { controller.refreshClock() }
      idle(harness)
      assertTrue(controller.state.value.recommendationsStale)
      rule.onNodeWithText("Last scanned 45 minutes ago").assertIsDisplayed()
      rule.onNodeWithTag(TREEMAP_CANVAS_TAG).assertIsDisplayed()
      rule
        .onNodeWithText(harness.app.getString(R.string.clean_stale_recommendations_title))
        .assertIsDisplayed()
      rule
        .onNodeWithText(harness.app.getString(R.string.clean_stale_recommendations_body))
        .assertIsDisplayed()
      rule.onNodeWithTag(CLEAN_STALE_RESCAN_TAG).assertIsDisplayed()
      assertCleanSemanticsAndTouchTargets(currentDensity, "CleanStaleRecommendationsPaused")

      // Advance past 24h expiry -> cache automatically expires and reverts to the manual Scan
      // storage prompt
      fakeClockMs += 24L * 3_600_000L
      rule.runOnUiThread { controller.refreshClock() }
      harness.until(what = "Expired cache evicted back to pre-scan prompt") {
        !controller.state.value.checkingCache && controller.state.value.snapshot == null
      }
      idle(harness)
      rule.onNodeWithTag(CLEAN_START_SCAN_TAG).assertIsDisplayed()
    } finally {
      isolatedCacheDir.deleteRecursively()
    }
  }

  @Test
  fun trashOver500MbSurfacesDedicatedRecommendationCardOpensTrashAndEmptiesOnConfirmation() {
    val harness = VmHarness().also { h = it }
    val now = System.currentTimeMillis()
    val oldRecordingA =
      writeSparseLargeFile(
        File(harness.root, "Movies/raw_take_1.mkv"),
        310_000_000L,
        now - 86_400_000L,
      )
    val oldRecordingB =
      writeSparseLargeFile(
        File(harness.root, "Movies/raw_take_2.mkv"),
        250_000_000L,
        now - 86_400_000L,
      )
    // Keep one live file so storage map has content too
    writeSizedFile(File(harness.root, "Documents/notes.txt"), 8 * 1024, 5, now)

    // Move 560 MB (> 500 MB) into Trash before scanning
    harness.vm.cleanMovePathsToTrash(listOf(oldRecordingA.path, oldRecordingB.path))
    harness.settle()
    assertFalse(oldRecordingA.exists())
    assertFalse(oldRecordingB.exists())

    var currentDensity = Density(2f)
    rule.setContent {
      currentDensity = LocalDensity.current
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    harness.navigate(FsPath.CLEAN_ROOT)
    idle(harness)
    val controller = harness.vm.cleanController
    rule.onNodeWithTag(CLEAN_START_SCAN_TAG).assertIsDisplayed().performClick()
    harness.until(what = "Scan with >500 MB Trash finished") {
      !controller.state.value.scanning && controller.state.value.report != null
    }
    idle(harness)

    val trashCard = controller.state.value.report?.cardById(CleanCategoryId.Trash)
    assertNotNull("Expected dedicated Trash card when Trash > 500 MB", trashCard)
    assertEquals(560_000_000L, trashCard!!.reclaimableBytes)
    assertEquals(2, trashCard.itemCount)

    rule.onNodeWithText(harness.app.getString(R.string.clean_cat_trash_title)).assertIsDisplayed()
    rule.onNodeWithTag(CLEAN_TRASH_CARD_OPEN_TAG).assertIsDisplayed()
    rule.onNodeWithTag(CLEAN_TRASH_CARD_EMPTY_TAG).assertIsDisplayed()
    assertCleanSemanticsAndTouchTargets(currentDensity, "CleanWithLargeTrashCard")

    // 1. "Open Trash" navigates directly to FsPath.TRASH_ROOT for inspection
    rule.onNodeWithTag(CLEAN_TRASH_CARD_OPEN_TAG).performClick()
    idle(harness)
    assertEquals(FsPath.TRASH_ROOT, harness.s.active.path)

    // Return to Clean (restores immediately from cache without rescanning)
    harness.navigate(FsPath.CLEAN_ROOT)
    idle(harness)
    assertNotNull(controller.state.value.report?.cardById(CleanCategoryId.Trash))

    // 2. "Empty Trash" opens confirmation dialog, and confirming empties Trash & dismisses the card
    rule.onNodeWithTag(CLEAN_TRASH_CARD_EMPTY_TAG).assertIsDisplayed().performClick()
    idle(harness)
    rule.onNodeWithTag(CLEAN_TRASH_CONFIRM_BUTTON_TAG).assertIsDisplayed().performClick()
    idle(harness)
    harness.until(what = "Trash emptied and Trash recommendation card removed") {
      controller.state.value.report?.cardById(CleanCategoryId.Trash) == null &&
        controller.state.value.snapshot?.trashBytes == 0L
    }
    idle(harness)
    assertEquals(0, controller.state.value.snapshot?.trashItemCount)
  }

  @OptIn(ExperimentalTestApi::class)
  @Test
  fun deleteOnAutoFocusedTreemapWithoutSelectionDoesNothingAndToctouSkipsModifiedEntries() {
    val harness = VmHarness().also { h = it }
    val now = System.currentTimeMillis()
    val bigFile =
      writeSizedFile(
        File(harness.root, "Movies/big_12mb.bin"),
        256 * 1024,
        21,
        now - 5L * 86_400_000L,
      )
    val nestedSmall =
      writeSizedFile(
        File(harness.root, "DCIM/Camera/small_photo.jpg"),
        4096,
        22,
        now - 2L * 86_400_000L,
      )
    val oldTmpKeep =
      writeSizedFile(
        File(harness.root, "Logs/changed_to_dir.tmp"),
        8192,
        23,
        now - 4L * 86_400_000L,
      )
    val oldTmpTrash =
      writeSizedFile(File(harness.root, "Logs/valid_old.tmp"), 8192, 24, now - 4L * 86_400_000L)

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    harness.navigate(FsPath.CLEAN_ROOT)
    idle(harness)
    val controller = harness.vm.cleanController
    rule.onNodeWithTag(CLEAN_START_SCAN_TAG).assertIsDisplayed().performClick()
    harness.until(what = "Scan finishes") {
      !controller.state.value.scanning && controller.state.value.snapshot != null
    }
    idle(harness)

    // Blocking #1: Nothing is selected on treemap; pressing Delete must NOT trash tiles[0]
    // (big_12mb.bin)
    assertNull(controller.state.value.selectedTreemapPath)
    rule.onNodeWithTag(TREEMAP_CANVAS_TAG).performKeyInput { pressKey(Key.Delete) }
    idle(harness)
    assertTrue(
      "Pressing Delete with no treemap tile selected must NOT trash tiles[0]",
      bigFile.exists(),
    )
    assertNull("Shift+Delete with no tile selected must not open Delete dialog", harness.s.dialog)

    // Important: Quick Look on a nested non-candidate (< 50 MB) treemap file resolves its FileEntry
    // cleanly
    rule.runOnUiThread { harness.vm.previewPathInQuickLook(nestedSmall.path) }
    idle(harness)
    assertEquals(nestedSmall.path, harness.s.quickLook)
    assertTrue(
      "Nested non-candidate treemap file must be added to tab entries for Quick Look",
      harness.s.mainTab.entries.any { it.path == nestedSmall.path },
    )
    rule.runOnUiThread { harness.vm.closeQuickLook() }
    idle(harness)

    // Blocking #4: Replace oldTmpKeep with a directory containing user data after scan -> TOCTOU
    // guard skips it,
    // while valid_old.tmp in the same batch still moves to Trash and records Undo.
    assertTrue(oldTmpKeep.delete())
    assertTrue(oldTmpKeep.mkdirs())
    val preciousChild = File(oldTmpKeep, "keep_me.txt").apply { writeText("precious") }

    rule.runOnUiThread {
      harness.vm.cleanMovePathsToTrash(listOf(oldTmpKeep.path, oldTmpTrash.path), fromReview = true)
    }
    harness.until(what = "Valid file trashed while type-changed dir skipped") {
      !oldTmpTrash.exists() && harness.s.canUndo
    }
    assertTrue(
      "Type-changed directory must NOT be trashed",
      oldTmpKeep.isDirectory && preciousChild.exists(),
    )
    assertFalse("Unchanged file in same batch should still trash", oldTmpTrash.exists())
    assertTrue("Undo must still be recorded for succeeded items", harness.s.canUndo)

    // Blocking #3: ensureLoaded must preserve an explicitly selected secondary volume when still
    // mounted
    val secondVol =
      File(harness.root.parentFile, "clean_sd_vol_${System.nanoTime()}").apply { mkdirs() }
    try {
      rule.runOnUiThread { controller.selectVolume(secondVol.path) }
      harness.until(what = "Secondary volume selected") {
        FsPath.normalize(controller.state.value.rootVolumePath) ==
          FsPath.normalize(secondVol.path) && !controller.state.value.checkingCache
      }
      val mounted = setOf(FsPath.normalize(harness.root.path), FsPath.normalize(secondVol.path))
      rule.runOnUiThread { controller.ensureLoaded(harness.root.path, mounted) }
      idle(harness)
      assertEquals(
        "ensureLoaded must preserve currently selected removable volume",
        FsPath.normalize(secondVol.path),
        FsPath.normalize(controller.state.value.rootVolumePath),
      )
    } finally {
      secondVol.deleteRecursively()
    }
  }

  private fun assertCleanSemanticsAndTouchTargets(density: Density, surfaceLabel: String) {
    val shortcutClutterRegex =
      Regex(
        """\((?:Ctrl|Alt|Shift|Meta|Del|Esc|Enter|Space|Tab|F(?:[1-9]|1[0-2]))\b[^)]*\)""",
        RegexOption.IGNORE_CASE,
      )
    val allNodes =
      rule
        .onAllNodes(SemanticsMatcher("any") { true }, useUnmergedTree = true)
        .fetchSemanticsNodes()
    val cleanNodes =
      rule
        .onAllNodes(hasAnyAncestor(hasTestTag(CLEAN_VIEW_ROOT_TAG)), useUnmergedTree = true)
        .fetchSemanticsNodes()
        .mapTo(HashSet()) { it.id }
    val minTouchPx = with(density) { 47.5f * this.density }

    val violations = mutableListOf<String>()
    for (node in allNodes) {
      val descriptions = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
      for (desc in descriptions) {
        if (shortcutClutterRegex.containsMatchIn(desc)) {
          violations += "$surfaceLabel: contentDescription '$desc' contains shortcut parenthetical"
        }
      }
      val bounds = node.boundsInRoot
      if (bounds.width <= 0f || bounds.height <= 0f) continue
      val role = node.config.getOrNull(SemanticsProperties.Role)
      val hasClick = SemanticsActions.OnClick in node.config
      if (
        hasClick &&
          role in setOf(Role.Button, Role.Tab, Role.Checkbox, Role.Switch, Role.RadioButton)
      ) {
        val hasLabel = buildList {
          addAll(descriptions)
          node.config.getOrNull(SemanticsProperties.Text)?.forEach { add(it.text) }
          node.config.getOrNull(SemanticsProperties.EditableText)?.let { add(it.text) }
          node.config.getOrNull(SemanticsActions.OnClick)?.label?.let { add(it) }
          for (child in node.children) {
            child.config.getOrNull(SemanticsProperties.ContentDescription)?.let { addAll(it) }
            child.config.getOrNull(SemanticsProperties.Text)?.forEach { add(it.text) }
          }
        }
          .any { it.isNotBlank() }
        if (!hasLabel) {
          violations +=
            "$surfaceLabel: clickable $role node#${node.id} at $bounds lacks accessible label"
        }
        if (node.id in cleanNodes && node.size.height < minTouchPx) {
          violations +=
            "$surfaceLabel: Clean clickable $role node#${node.id} height=${node.size.height / density.density}dp < 48dp at $bounds"
        }
      }
    }
    assertTrue(
      "Semantics/touch-target violations in $surfaceLabel:\n" + violations.joinToString("\n"),
      violations.isEmpty(),
    )
  }
}
