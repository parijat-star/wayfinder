// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class HomeDashboardTest {

  @Test
  fun homeRootVirtualPathInvariants() {
    assertEquals("home://", FsPath.HOME_ROOT)
    assertTrue(FsPath.isVirtual(FsPath.HOME_ROOT))
    assertFalse(FsPath.isCollection(FsPath.HOME_ROOT))
    assertTrue(FsPath.isReadOnly(FsPath.HOME_ROOT))
    assertFalse(FsPath.isLocal(FsPath.HOME_ROOT))
    assertFalse(FsPath.isLocalFile(FsPath.HOME_ROOT))
    assertFalse(FsPath.isRemote(FsPath.HOME_ROOT))
    assertNull(FsPath.parent(FsPath.HOME_ROOT))
    assertEquals(FsPath.HOME_ROOT, FsPath.normalize(FsPath.HOME_ROOT))
    assertEquals("Home", FsPath.name(FsPath.HOME_ROOT))
    assertEquals(
      listOf("Accueil" to FsPath.HOME_ROOT),
      FsPath.breadcrumbs(FsPath.HOME_ROOT, mapOf(FsPath.HOME_ROOT to "Accueil")),
    )
    assertEquals(
      "Accueil",
      FsPath.friendlyPath(FsPath.HOME_ROOT, mapOf(FsPath.HOME_ROOT to "Accueil")),
    )
  }

  @Test
  fun startupLocationParsingAndSettingsPersistence() {
    assertEquals(StartupLocation.RecentFolders, StartupLocation.parse(null))
    assertEquals(StartupLocation.RecentFolders, StartupLocation.parse(""))
    assertEquals(StartupLocation.RecentFolders, StartupLocation.parse("   "))
    assertEquals(StartupLocation.RecentFolders, StartupLocation.parse("corrupt_value\u0000"))
    assertEquals(StartupLocation.Home, StartupLocation.parse("Home"))
    assertEquals(StartupLocation.Home, StartupLocation.parse("  home "))
    assertEquals(StartupLocation.RecentFolders, StartupLocation.parse("recentfolders"))

    val ctx = ApplicationProvider.getApplicationContext<Context>()
    ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()

    val s1 = Settings(ctx)
    assertEquals(StartupLocation.RecentFolders, s1.startupLocation)
    s1.startupLocation = StartupLocation.Home
    assertEquals(StartupLocation.Home, Settings(ctx).startupLocation)
    s1.startupLocation = StartupLocation.RecentFolders
    assertEquals(StartupLocation.RecentFolders, Settings(ctx).startupLocation)
  }

  @Test
  fun resolveInitialTabPathsCoversOnboardingStartupSettingAndProcessRestore() {
    val saved = listOf("/storage/emulated/0/Download", "/storage/emulated/0/Documents")

    // 1. Brand-new install before onboarding completes -> starts at Home.
    assertEquals(
      listOf(FsPath.HOME_ROOT),
      HomeDashboard.resolveInitialTabPaths(
        claimedTransferPath = null,
        isPicker = false,
        pickerFallbackPath = "/storage/emulated/0/Download",
        isSecondaryWindow = false,
        startPath = null,
        openStartInNewTab = false,
        savedTabs = emptyList(),
        savedSecondaryTabs = emptyList(),
        onboardingCompleted = false,
        isRestoringActiveSession = false,
        startupLocation = StartupLocation.RecentFolders,
      ),
    )

    // 2. RecentFolders setting restores saved multi-tab session, falling back to Home when empty.
    assertEquals(
      saved,
      HomeDashboard.resolveInitialTabPaths(
        claimedTransferPath = null,
        isPicker = false,
        pickerFallbackPath = "/storage/emulated/0/Download",
        isSecondaryWindow = false,
        startPath = null,
        openStartInNewTab = false,
        savedTabs = saved,
        savedSecondaryTabs = emptyList(),
        onboardingCompleted = true,
        isRestoringActiveSession = false,
        startupLocation = StartupLocation.RecentFolders,
      ),
    )
    assertEquals(
      listOf(FsPath.HOME_ROOT),
      HomeDashboard.resolveInitialTabPaths(
        claimedTransferPath = null,
        isPicker = false,
        pickerFallbackPath = "/storage/emulated/0/Download",
        isSecondaryWindow = false,
        startPath = null,
        openStartInNewTab = false,
        savedTabs = emptyList(),
        savedSecondaryTabs = emptyList(),
        onboardingCompleted = true,
        isRestoringActiveSession = false,
        startupLocation = StartupLocation.RecentFolders,
      ),
    )

    // 3. StartupLocation.Home opens Home on fresh launch, but restores saved tabs on active-session
    // process death.
    assertEquals(
      listOf(FsPath.HOME_ROOT),
      HomeDashboard.resolveInitialTabPaths(
        claimedTransferPath = null,
        isPicker = false,
        pickerFallbackPath = "/storage/emulated/0/Download",
        isSecondaryWindow = false,
        startPath = null,
        openStartInNewTab = false,
        savedTabs = saved,
        savedSecondaryTabs = emptyList(),
        onboardingCompleted = true,
        isRestoringActiveSession = false,
        startupLocation = StartupLocation.Home,
      ),
    )
    assertEquals(
      saved,
      HomeDashboard.resolveInitialTabPaths(
        claimedTransferPath = null,
        isPicker = false,
        pickerFallbackPath = "/storage/emulated/0/Download",
        isSecondaryWindow = false,
        startPath = null,
        openStartInNewTab = false,
        savedTabs = saved,
        savedSecondaryTabs = emptyList(),
        onboardingCompleted = true,
        isRestoringActiveSession = true,
        startupLocation = StartupLocation.Home,
      ),
    )

    // 4. Secondary window (Ctrl+N) without explicit path opens Home.
    assertEquals(
      listOf(FsPath.HOME_ROOT),
      HomeDashboard.resolveInitialTabPaths(
        claimedTransferPath = null,
        isPicker = false,
        pickerFallbackPath = "/storage/emulated/0/Download",
        isSecondaryWindow = true,
        startPath = null,
        openStartInNewTab = false,
        savedTabs = saved,
        savedSecondaryTabs = emptyList(),
        onboardingCompleted = true,
        isRestoringActiveSession = false,
        startupLocation = StartupLocation.RecentFolders,
      ),
    )
  }

  @Test
  fun selectCarouselEntriesFiltersToMediaAndDocumentsInReverseChronologicalOrder() {
    val entries =
      listOf(
        FileEntry("/s/Pictures/old.png", "old.png", isDir = false, size = 100, modified = 1_000L),
        FileEntry("/s/Music/song.flac", "song.flac", isDir = false, size = 200, modified = 4_000L),
        FileEntry("/s/Movies/clip.mp4", "clip.mp4", isDir = false, size = 300, modified = 3_000L),
        FileEntry(
          "/s/Documents/report.pdf",
          "report.pdf",
          isDir = false,
          size = 400,
          modified = 5_000L,
        ),
        FileEntry(
          "/s/Documents/budget.xlsx",
          "budget.xlsx",
          isDir = false,
          size = 450,
          modified = 2_500L,
        ),
        FileEntry(
          "/s/Documents/notes.txt",
          "notes.txt",
          isDir = false,
          size = 80,
          modified = 2_000L,
        ),
        // Excluded file kinds & directories:
        FileEntry("/s/Code/Main.kt", "Main.kt", isDir = false, size = 500, modified = 9_000L),
        FileEntry("/s/Code/README.md", "README.md", isDir = false, size = 500, modified = 8_500L),
        FileEntry("/s/Download/app.apk", "app.apk", isDir = false, size = 600, modified = 8_000L),
        FileEntry(
          "/s/Download/bundle.zip",
          "bundle.zip",
          isDir = false,
          size = 700,
          modified = 7_500L,
        ),
        FileEntry("/s/Download/Makefile", "Makefile", isDir = false, size = 50, modified = 7_000L),
        FileEntry("/s/Pictures/Subfolder", "Subfolder", isDir = true, size = 0, modified = 9_500L),
        FileEntry(
          "/s/Pictures/.secret.jpg",
          ".secret.jpg",
          isDir = false,
          size = 120,
          modified = 9_900L,
          isHidden = true,
        ),
      )

    val allVisible =
      HomeDashboard.selectCarouselEntries(
        entries = entries,
        category = HomeRecentsCategory.All,
        showHidden = false,
      )
    assertEquals(
      listOf("report.pdf", "song.flac", "clip.mp4", "budget.xlsx", "notes.txt", "old.png"),
      allVisible.map { it.name },
    )

    // Hidden toggle reveals hidden media in reverse-chronological position.
    val withHidden =
      HomeDashboard.selectCarouselEntries(
        entries = entries,
        category = HomeRecentsCategory.All,
        showHidden = true,
      )
    assertEquals(".secret.jpg", withHidden.first().name)

    // Per-category filter chips:
    assertEquals(
      listOf("old.png"),
      HomeDashboard.selectCarouselEntries(entries, HomeRecentsCategory.Images, showHidden = false)
        .map { it.name },
    )
    assertEquals(
      listOf("clip.mp4"),
      HomeDashboard.selectCarouselEntries(entries, HomeRecentsCategory.Videos, showHidden = false)
        .map { it.name },
    )
    assertEquals(
      listOf("song.flac"),
      HomeDashboard.selectCarouselEntries(entries, HomeRecentsCategory.Audio, showHidden = false)
        .map { it.name },
    )
    assertEquals(
      listOf("report.pdf", "budget.xlsx", "notes.txt"),
      HomeDashboard.selectCarouselEntries(
          entries,
          HomeRecentsCategory.Documents,
          showHidden = false,
        )
        .map { it.name },
    )

    // Max items cap:
    assertEquals(
      listOf("report.pdf", "song.flac"),
      HomeDashboard.selectCarouselEntries(
          entries,
          HomeRecentsCategory.All,
          showHidden = false,
          maxItems = 2,
        )
        .map { it.name },
    )
  }

  @Test
  fun quickFoldersCollectionsAndQuotaMathHandleFreshAndPopulatedStorage() {
    val root = "/storage/emulated/0"
    val existingOnFresh = emptySet<String>()
    val freshFolders = HomeDashboard.buildQuickFolders(root) { it in existingOnFresh }
    assertEquals(
      listOf(
        HomeFolderKind.Downloads,
        HomeFolderKind.Documents,
        HomeFolderKind.Pictures,
        HomeFolderKind.Videos,
        HomeFolderKind.Audio,
      ),
      freshFolders.map { it.kind },
    )
    assertTrue(freshFolders.none { it.exists })

    val existingWithScreenshots =
      setOf(
        "$root/Download",
        "$root/Documents",
        "$root/Pictures",
        "$root/Pictures/Screenshots",
      )
    val populatedFolders = HomeDashboard.buildQuickFolders(root) { it in existingWithScreenshots }
    assertEquals(6, populatedFolders.size)
    assertEquals("$root/Pictures/Screenshots", populatedFolders.last().path)
    assertTrue(populatedFolders.first { it.kind == HomeFolderKind.Downloads }.exists)

    // Collections include Starred, Trash, and active ColorTags (no pinned items — those live under
    // Folders/Files).
    val marks =
      Marks(
        starred = setOf("$root/Documents/spec.pdf", "$root/Pictures/hero.png"),
        tags = mapOf("$root/Documents/spec.pdf" to setOf(ColorTag.Urgent)),
      )
    val collections =
      HomeDashboard.buildCollections(
        marks = marks,
        trashCount = 3,
        showColorTags = true,
      )
    assertEquals(3, collections.size)
    assertEquals(HomeCollectionSpec.Starred(count = 2), collections[0])
    assertEquals(HomeCollectionSpec.Trash(count = 3), collections[1])
    assertEquals(HomeCollectionSpec.Tagged(tag = ColorTag.Urgent, count = 1), collections[2])

    // When Safe Folder is registered as a virtual root, it appears right after Starred and before
    // Trash.
    val collectionsWithSafe =
      HomeDashboard.buildCollections(
        marks = marks,
        trashCount = 3,
        showColorTags = true,
        safeFolderLabel = "Safe Folder",
      )
    assertEquals(4, collectionsWithSafe.size)
    assertEquals(HomeCollectionSpec.Starred(count = 2), collectionsWithSafe[0])
    assertEquals(
      HomeCollectionSpec.SafeFolder(label = "Safe Folder", path = HomeDashboard.SAFE_FOLDER_ROOT),
      collectionsWithSafe[1],
    )
    assertEquals(HomeCollectionSpec.Trash(count = 3), collectionsWithSafe[2])
    assertEquals(
      HomeCollectionSpec.Tagged(tag = ColorTag.Urgent, count = 1),
      collectionsWithSafe[3],
    )

    // Remote pin file-vs-folder classification:
    assertTrue(HomeDashboard.isRemoteRegularFilePin("onedrive://acc1/Documents/report.pdf"))
    assertFalse(HomeDashboard.isRemoteRegularFilePin("onedrive://acc1/Documents"))
    assertFalse(HomeDashboard.isRemoteRegularFilePin("onedrive://acc1"))
    assertTrue(HomeDashboard.isRemoteRegularFilePin("smb://nas.local/share/photo.jpg"))
    assertFalse(HomeDashboard.isRemoteRegularFilePin("smb://nas.local/share"))
    assertFalse(HomeDashboard.isRemoteRegularFilePin("/storage/emulated/0/Documents/spec.pdf"))

    // Quota math clamps safely:
    val quota = HomeStorageQuota(totalBytes = 100_000_000_000L, availableBytes = 40_000_000_000L)
    assertEquals(60_000_000_000L, quota.usedBytes)
    assertEquals(0.6f, quota.usedFraction, 0.0001f)
    val zeroQuota = HomeStorageQuota(totalBytes = 0L, availableBytes = 0L)
    assertEquals(0f, zeroQuota.usedFraction, 0.0001f)
  }

  @Test
  fun liveWatcherAndDirectoryIndexRecognizeHomeRoot() {
    assertTrue(LiveFolderWatchPlanner.isLocalOrCollectionPath(FsPath.HOME_ROOT))
    val plan =
      LiveFolderWatchPlanner.plan(
        signals =
          listOf(
            WatchSignal.DirectoryChanged(
              "/storage/emulated/0/Download",
              "invoice.pdf",
              isSelfChange = false,
            ),
          ),
        tabs =
          listOf(
            WatchedTabSnapshot(id = 1L, path = FsPath.HOME_ROOT, isVisible = true),
            WatchedTabSnapshot(id = 2L, path = FsPath.HOME_ROOT, isVisible = false),
          ),
        localRoots = listOf("/storage/emulated/0"),
        trashDir = "/storage/emulated/0/.Wayfinder-Trash",
        markedPaths = emptySet(),
        showHidden = false,
      )
    assertTrue(1L in plan.reloadVisibleRecentsTabIds)
    assertTrue(2L in plan.staleBackgroundTabIds)

    assertTrue(DirectoryIndex.isAllowedForPicker(FsPath.HOME_ROOT, PickerMode.OpenFile))
    assertFalse(DirectoryIndex.isAllowedForPicker(FsPath.HOME_ROOT, PickerMode.OpenTree))
    assertFalse(DirectoryIndex.isAllowedForPicker(FsPath.HOME_ROOT, PickerMode.CreateDocument))
  }
}
