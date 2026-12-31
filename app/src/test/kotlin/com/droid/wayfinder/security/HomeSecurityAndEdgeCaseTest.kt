// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.HomeDashboard
import com.droid.wayfinder.data.HomeFolderKind
import com.droid.wayfinder.data.HomeFolderShortcut
import com.droid.wayfinder.data.HomeRecentsCategory
import com.droid.wayfinder.data.HomeStorageQuota
import com.droid.wayfinder.data.Marks
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.StartupLocation
import com.droid.wayfinder.data.TouchHold
import com.droid.wayfinder.qa.VmHarness
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.HomeController
import com.droid.wayfinder.ui.PointerSource
import com.droid.wayfinder.ui.RootVolume
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.UiEvent
import com.droid.wayfinder.ui.homeCarouselCardTag
import com.droid.wayfinder.ui.homeCarouselMoreTag
import com.droid.wayfinder.ui.homeCategoryChipTag
import com.droid.wayfinder.ui.homeFolderCardTag
import com.droid.wayfinder.ui.resolveAddress
import com.droid.wayfinder.ui.theme.WayfinderTheme
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Adversarial security and edge-case regression suite for the Home dashboard (`home://`):
 * - Symlink (`NOFOLLOW_LINKS`) and private-directory confinement in [HomeController] and
 *   quick-folder creation
 * - Virtual-root subpath smuggling defenses in [resolveAddress] and
 *   [com.droid.wayfinder.ui.BrowserViewModel.navigate]
 * - Carousel defense-in-depth against symlinks, private/system/trash paths, extreme numeric bounds,
 *   and BiDi RLO spoofing
 * - Out-of-order concurrent snapshot generation guards, rapid double-click idempotency, fresh
 *   context-menu selection, touch multi-select, [com.droid.wayfinder.ui.PreviewPane] 0-selection
 *   parity, and Dual-Pane isolation
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class HomeSecurityAndEdgeCaseTest {

  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

  private val harnesses = mutableListOf<VmHarness>()
  private val tempDirs = mutableListOf<File>()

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
    tempDirs.forEach { it.deleteRecursively() }
    tempDirs.clear()
  }

  private fun newHarness(extras: Map<String, Any?> = emptyMap()): VmHarness =
    VmHarness(extras).also { harnesses += it }

  private fun idle(h: VmHarness) {
    rule.waitForIdle()
    h.settle()
    rule.waitForIdle()
  }

  @Test
  fun homeControllerRefusesToFollowSymlinkedQuickFoldersOrPinnedPrivateDirectories() = runBlocking {
    val sandbox = Files.createTempDirectory("wf-home-sec-").toFile().also { tempDirs += it }
    val primaryRoot = File(sandbox, "primary").apply { mkdirs() }
    val privateDir =
      File(sandbox, "private_app_data").apply {
        mkdirs()
        File(this, "secret_token.xml").writeText("super_secret_oauth_token_12345")
      }
    val trashStorageDir =
      File(primaryRoot, ".trash-storage").apply {
        mkdirs()
        val sub = File(this, "Documents").apply { mkdirs() }
        File(sub, ".trashed-1900000000-secret.pdf").writeText("trashed-in-system-bin")
      }
    val trashDir =
      File(primaryRoot, ".Wayfinder-Trash").apply {
        mkdirs()
        val realSlot = File(this, "1000_0").apply { mkdirs() }
        File(realSlot, ".origin").writeText("${primaryRoot.path}/Documents/trashed.pdf")
        File(realSlot, "trashed.pdf").writeText("trashed")
        // Symlinked trash slot pointing outside Trash must NOT be counted!
        Files.createSymbolicLink(File(this, "1001_0").toPath(), privateDir.toPath())
      }
    val legitDocs =
      File(primaryRoot, "Documents").apply {
        mkdirs()
        File(this, "notes.txt").writeText("hello")
        // Symlinked file inside a real folder must ALSO be excluded from summary counts/bytes.
        Files.createSymbolicLink(
          File(this, "leaked_link.xml").toPath(),
          File(privateDir, "secret_token.xml").toPath(),
        )
      }
    val legitWorkDir = File(primaryRoot, "Work").apply { mkdirs() }
    val legitPinnedFile = File(legitDocs, "notes.txt")
    // Symlinked Download directory pointing straight to private_app_data!
    Files.createSymbolicLink(File(primaryRoot, "Download").toPath(), privateDir.toPath())
    // Symlinked Pictures/Screenshots via symlinked Pictures parent!
    val outsideScreenshots =
      File(sandbox, "outside_shots").apply {
        mkdirs()
        File(this, "spy.png").writeText("png")
      }
    Files.createSymbolicLink(File(primaryRoot, "Pictures").toPath(), outsideScreenshots.toPath())
    // Pinned symlink directory and symlink file
    val pinnedSymlink = File(primaryRoot, "PinnedEscape")
    Files.createSymbolicLink(pinnedSymlink.toPath(), privateDir.toPath())
    val pinnedSymlinkFile = File(primaryRoot, "PinnedSecret.xml")
    Files.createSymbolicLink(
      pinnedSymlinkFile.toPath(),
      File(privateDir, "secret_token.xml").toPath(),
    )

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    try {
      val controller = HomeController(primaryRoot.path, scope, Dispatchers.IO)
      controller.refreshNow(
        primaryRoot = primaryRoot.path,
        roots =
          listOf(
            RootVolume(primaryRoot.path, "Internal storage", removable = false, isPrimary = true),
          ),
        pins =
          listOf(
            pinnedSymlink.path,
            pinnedSymlinkFile.path,
            privateDir.path,
            trashDir.path,
            trashStorageDir.path,
            "${primaryRoot.path}/.TRASH-STORAGE/Documents/.trashed-1900000000-secret.pdf",
            "${primaryRoot.path}/Android/data/com.victim/files",
            "safe://",
            "safe://slot_0123456789abcdef0123456789abcdef/secret.pdf",
            "bogus://unknown-scheme/path",
            legitWorkDir.path,
            legitPinnedFile.path,
          ),
        showHidden = true,
        privateDirs = listOf(privateDir.path),
        trashDir = trashDir.path,
      )

      val snap = controller.snapshot.value
      assertTrue(snap.loaded)
      val downloadTile = snap.quickFolders.single { it.kind == HomeFolderKind.Downloads }
      assertFalse(
        "Symlinked Download directory must NOT be treated as existing",
        downloadTile.exists,
      )
      assertNull(
        "Symlinked Download must never have its target directory summarized",
        snap.folderSummaries[downloadTile.path],
      )

      val picturesTile = snap.quickFolders.single { it.kind == HomeFolderKind.Pictures }
      assertFalse(
        "Symlinked Pictures directory must NOT be treated as existing",
        picturesTile.exists,
      )
      assertTrue(
        "Screenshots under symlinked Pictures must not appear",
        snap.quickFolders.none { it.kind == HomeFolderKind.Screenshots },
      )

      assertNull(
        "Pinned symlink must never be summarized",
        snap.folderSummaries[pinnedSymlink.path],
      )
      assertNull("Private app dir must never be summarized", snap.folderSummaries[privateDir.path])
      assertNull("Trash dir must never be summarized", snap.folderSummaries[trashDir.path])
      assertNull(
        "System .trash-storage dir must never be summarized",
        snap.folderSummaries[trashStorageDir.path],
      )

      // Custom trashItemCountProvider (used by BrowserViewModel -> TrashManager.list().size) is
      // respected on IO.
      val unifiedController =
        HomeController(
          primaryRoot = primaryRoot.path,
          scope = scope,
          ioDispatcher = Dispatchers.IO,
          isTrashPath = { it.contains("custom-trash-volume", ignoreCase = true) },
          trashItemCountProvider = { 7 },
        )
      val customTrashDir = File(primaryRoot, "custom-trash-volume").apply { mkdirs() }
      unifiedController.refreshNow(
        primaryRoot = primaryRoot.path,
        roots =
          listOf(
            RootVolume(primaryRoot.path, "Internal storage", removable = false, isPrimary = true),
          ),
        pins = listOf(customTrashDir.path, legitWorkDir.path),
        showHidden = true,
        privateDirs = listOf(privateDir.path),
      )
      assertEquals(7, unifiedController.snapshot.value.trashItemCount)
      assertEquals(listOf(legitWorkDir.path), unifiedController.snapshot.value.pinnedFolders)

      // Pinned classification strictly separates legit folder vs legit file and excludes all
      // symlinks/private/trash paths!
      assertEquals(listOf(legitWorkDir.path), snap.pinnedFolders)
      assertEquals(listOf(legitPinnedFile.path), snap.pinnedFiles)
      assertEquals(5L, snap.pinnedFileSizes[legitPinnedFile.path])
      // Trash count includes only the 1 real non-symlink slot, ignoring the symlinked slot!
      assertEquals(1, snap.trashItemCount)

      // Legitimate Documents folder summarizes ONLY the 1 real regular file (5 bytes), ignoring the
      // inner symlink!
      val docsSummary = snap.folderSummaries[legitDocs.path]
      assertEquals(1, docsSummary?.itemCount)
      assertEquals(5L, docsSummary?.totalBytes)
    } finally {
      scope.cancel()
    }
  }

  @Test
  fun openHomeFolderShortcutBlocksDanglingSymlinkAndRegularFileCollisionAndDeduplicatesRapidClicks() {
    val h = newHarness()
    val victimDir = Files.createTempDirectory("wf-home-victim-").toFile().also { tempDirs += it }

    // 1. Dangling symlink at Download -> must NOT traverse, create target, or navigate into
    // symlink.
    val downloadPath = File(h.root, "Download")
    val danglingTarget = File(victimDir, "uncreated_target")
    Files.createSymbolicLink(downloadPath.toPath(), danglingTarget.toPath())

    val downloadShortcut =
      HomeFolderShortcut(HomeFolderKind.Downloads, downloadPath.path, exists = false)
    h.vm.openHomeFolderShortcut(downloadShortcut)
    h.settle()

    assertFalse("Dangling symlink target must never be created", danglingTarget.exists())
    assertEquals(
      "Must remain on Home when Download is a symlink",
      FsPath.HOME_ROOT,
      h.s.active.path,
    )
    assertTrue("Expected error toast when blocked", h.toasts().isNotEmpty())
    Files.deleteIfExists(downloadPath.toPath())

    // 2. Regular file collision at Documents -> must NOT overwrite file or navigate into it as
    // folder.
    val docsFile = h.file("Documents", "not a folder")
    val docsShortcut = HomeFolderShortcut(HomeFolderKind.Documents, docsFile.path, exists = false)
    h.events.clear()
    h.vm.openHomeFolderShortcut(docsShortcut)
    h.settle()

    assertTrue(docsFile.isFile)
    assertEquals("not a folder", docsFile.readText())
    assertEquals(FsPath.HOME_ROOT, h.s.active.path)
    docsFile.delete()

    // 3. Rapid double-click on a genuinely missing canonical Music folder creates it once without
    // spawning duplicate tabs.
    val musicDir = File(h.root, "Music")
    assertFalse(musicDir.exists())
    val musicShortcut = HomeFolderShortcut(HomeFolderKind.Audio, musicDir.path, exists = false)
    h.vm.openHomeFolderShortcut(musicShortcut, newTab = true, activateNewTab = true)
    h.vm.openHomeFolderShortcut(musicShortcut, newTab = true, activateNewTab = true)
    h.settle()

    assertTrue(musicDir.isDirectory)
    assertFalse(Files.isSymbolicLink(musicDir.toPath()))
    assertEquals(
      "Rapid duplicate clicks while creation is in flight must open only 1 new tab",
      2,
      h.s.tabs.size,
    )
    assertEquals(musicDir.path, h.s.active.path)
  }

  @Test
  fun addressBarAndNavigateRejectVirtualSubpathSmugglingAndFuzzedHomeInputs() {
    val h = newHarness()
    val safeStart = h.dir("SafeFolder")
    h.navigate(safeStart.path)

    // Exact virtual names (including localized labels) resolve cleanly to FsPath.HOME_ROOT.
    assertEquals(FsPath.HOME_ROOT, resolveAddress("home", h.s))
    assertEquals(FsPath.HOME_ROOT, resolveAddress("HOME://", h.s))
    assertEquals(FsPath.HOME_ROOT, resolveAddress("home:", h.s))
    val frenchState =
      h.s.copy(
        localizedVirtualLabels = h.s.localizedVirtualLabels + (FsPath.HOME_ROOT to "Accueil"),
      )
    assertEquals(FsPath.HOME_ROOT, resolveAddress("Accueil", frenchState))

    // Virtual subpaths ("Home/Download", "Accueil/secret", "__linux__") must NEVER produce
    // "home:///..." or "__linux__"!
    val forbiddenVirtualSubpaths =
      listOf(
        "Home/Download",
        "Home/../data",
        "Accueil/Download",
        "Recents/sub",
        "Starred/sub",
        "Trash/sub",
        "__linux__",
        "__linux__/sub",
        "home://evil",
        "home:///Download",
        "home://../data/data/com.droid.wayfinder",
        "home://\u0000",
      )
    for (input in forbiddenVirtualSubpaths) {
      val resolved = resolveAddress(input, frenchState, allowPrimaryRelativeFallback = false)
      assertFalse(
        "Input '$input' must never resolve to malformed virtual subpath: got '$resolved'",
        resolved != null &&
          (resolved.startsWith("home://") && resolved != FsPath.HOME_ROOT ||
            resolved.startsWith("__linux__")),
      )
      h.vm.setAddressEditing(true)
      h.vm.submitAddressInput(input, suggestionPath = null, userPickedSuggestion = false)
      h.settle()
      assertEquals(
        "submitAddressInput('$input') must stay at safeStart",
        safeStart.path,
        h.s.active.path,
      )
    }

    // Direct vm.navigate(...) calls with malformed schemes, control chars, or relative paths must
    // fail closed.
    for (badNav in
      listOf(
        "home://evil",
        "home:///etc/passwd",
        "bogus://host/path",
        "relative/no/leading/slash",
        "__linux__",
        "home://\n",
        "",
      )) {
      h.vm.navigate(badNav)
      h.settle()
      assertEquals("vm.navigate('$badNav') must fail closed", safeStart.path, h.s.active.path)
    }

    // Fuzz resolveAddress around "home" / "Home/" / FuzzKit corpus: never throws, never produces
    // "home://<non-empty>".
    val seeds = listOf("home", "home://", "Home/", "home:///", "Accueil/")
    FuzzKit.run(
      "HomeResolveAddressFuzz",
      2_500,
      { r ->
        val prefix = seeds[r.nextInt(seeds.size)]
        if (r.nextBoolean()) FuzzKit.mutate(r, prefix + FuzzKit.input(r, 24))
        else prefix + FuzzKit.input(r, 32)
      },
      FuzzKit.corpus,
    ) { candidate ->
      val out = resolveAddress(candidate, frenchState)
      if (out != null) {
        assertFalse(out.contains('\u0000'))
        if (out.startsWith("home:")) {
          assertEquals(FsPath.HOME_ROOT, out)
        }
        assertFalse(out.startsWith("__linux__"))
      }
    }
  }

  @Test
  fun carouselSelectorFuzzRejectsSymlinksPrivatePathsTrashAndHandlesExtremeTimestampsAndQuotas() {
    val hostileEntries =
      listOf(
        FileEntry(
          "/storage/emulated/0/Pictures/symlink.jpg",
          "symlink.jpg",
          isDir = false,
          isLink = true,
          modified = 9_000L,
        ),
        FileEntry(
          "/data/user/0/com.droid.wayfinder/shared_prefs/settings.xml",
          "settings.xml",
          isDir = false,
          modified = 9_000L,
        ),
        FileEntry("/proc/self/cmdline.txt", "cmdline.txt", isDir = false, modified = 9_000L),
        FileEntry(
          "/storage/emulated/0/Android/data/com.victim/files/doc.pdf",
          "doc.pdf",
          isDir = false,
          modified = 9_000L,
        ),
        FileEntry(
          "/storage/emulated/0/Android/obb/com.victim/clip.mp4",
          "clip.mp4",
          isDir = false,
          modified = 9_000L,
        ),
        FileEntry(
          "/storage/emulated/0/.Wayfinder-Trash/slot_1/photo.jpg",
          "photo.jpg",
          isDir = false,
          modified = 9_000L,
        ),
        FileEntry(
          "/storage/emulated/0/.wayfinder-trash/slot_2/photo.jpg",
          "photo.jpg",
          isDir = false,
          modified = 9_000L,
        ),
        FileEntry(
          "/storage/emulated/0/.trash-storage/Pictures/.trashed-1900000000-photo.jpg",
          ".trashed-1900000000-photo.jpg",
          isDir = false,
          modified = 9_000L,
        ),
        FileEntry(
          "/storage/emulated/0/.TRASH-STORAGE/Documents/report.pdf",
          "report.pdf",
          isDir = false,
          modified = 9_000L,
        ),
        FileEntry(
          "safe://slot_0123456789abcdef0123456789abcdef/private.pdf",
          "private.pdf",
          isDir = false,
          modified = 9_000L,
        ),
        FileEntry("SAFE://private.jpg", "private.jpg", isDir = false, modified = 9_000L),
        FileEntry(
          "/storage/emulated/0/Download/../etc/passwd.txt",
          "passwd.txt",
          isDir = false,
          modified = 9_000L,
        ),
        FileEntry(
          "/storage/emulated/0/Download/nul\u0000.pdf",
          "nul.pdf",
          isDir = false,
          modified = 9_000L,
        ),
        FileEntry(
          "/storage/emulated/0/Download/slash.pdf",
          "bad/name.pdf",
          isDir = false,
          modified = 9_000L,
        ),
      )
    assertTrue(
      "Every hostile/symlink/private/trash entry must be rejected by selectCarouselEntries",
      HomeDashboard.selectCarouselEntries(hostileEntries, showHidden = true).isEmpty(),
    )

    // Extreme timestamp & quota fuzzing (Long.MIN_VALUE, Long.MAX_VALUE, negative bytes) never
    // overflows or yields NaN.
    val extremeValid =
      listOf(
        FileEntry(
          "/storage/emulated/0/Documents/max.pdf",
          "max.pdf",
          isDir = false,
          size = Long.MAX_VALUE,
          modified = Long.MAX_VALUE,
        ),
        FileEntry(
          "/storage/emulated/0/Documents/zero.pdf",
          "zero.pdf",
          isDir = false,
          size = 0L,
          modified = 0L,
        ),
        FileEntry(
          "/storage/emulated/0/Documents/min.pdf",
          "min.pdf",
          isDir = false,
          size = -500L,
          modified = Long.MIN_VALUE,
        ),
      )
    val ordered = HomeDashboard.selectCarouselEntries(extremeValid)
    assertEquals(listOf("max.pdf", "zero.pdf", "min.pdf"), ordered.map { it.name })

    val rng = Random(0x484F_4D45_5155L)
    val edgeLongs =
      longArrayOf(
        Long.MIN_VALUE,
        -1_000_000L,
        -1L,
        0L,
        1L,
        4096L,
        Int.MAX_VALUE.toLong(),
        Long.MAX_VALUE,
      )
    repeat(1_000) { i ->
      val total = if (i < edgeLongs.size) edgeLongs[i] else rng.nextLong()
      val avail = if (i < edgeLongs.size) edgeLongs[(i + 3) % edgeLongs.size] else rng.nextLong()
      val q = HomeStorageQuota(totalBytes = total, availableBytes = avail)
      assertTrue(q.safeTotalBytes >= 0L)
      assertTrue(q.safeAvailableBytes in 0L..q.safeTotalBytes)
      assertTrue(q.usedBytes in 0L..q.safeTotalBytes)
      assertTrue(
        "usedFraction must be finite in [0, 1], got ${q.usedFraction}",
        q.usedFraction.isFinite() && q.usedFraction in 0f..1f,
      )
    }
  }

  @Test
  fun homeControllerGenerationGuardPreventsStaleRefreshFromOverwritingNewerHiddenSetting() =
    runBlocking {
      val dir = Files.createTempDirectory("wf-home-race-").toFile().also { tempDirs += it }
      val docs =
        File(dir, "Documents").apply {
          mkdirs()
          File(this, "public.txt").writeText("pub")
          File(this, ".secret.txt").writeText("sec")
        }

      val enteredSlowIo = CompletableDeferred<Unit>()
      val releaseSlowIo = CompletableDeferred<Unit>()
      var interceptFirst = true
      val gatedDispatcher =
        object : CoroutineDispatcher() {
          override fun dispatch(context: CoroutineContext, block: Runnable) {
            val shouldGate =
              synchronized(this) {
                if (interceptFirst) {
                  interceptFirst = false
                  true
                } else {
                  false
                }
              }
            Dispatchers.IO.dispatch(context) {
              if (shouldGate) {
                enteredSlowIo.complete(Unit)
                runBlocking { releaseSlowIo.await() }
              }
              block.run()
            }
          }
        }

      val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
      try {
        val controller = HomeController(dir.path, scope, gatedDispatcher)
        val vols =
          listOf(RootVolume(dir.path, "Internal storage", removable = false, isPrimary = true))

        // Start slow refresh #1 with showHidden = false (gated in IO).
        val slowJob = scope.launch {
          controller.refreshNow(dir.path, vols, emptyList(), showHidden = false)
        }
        enteredSlowIo.await()

        // Complete newer refresh #2 with showHidden = true while #1 is still in flight.
        controller.refreshNow(dir.path, vols, emptyList(), showHidden = true)
        assertEquals(2, controller.snapshot.value.folderSummaries[docs.path]?.itemCount)

        // Release stale refresh #1 — it MUST NOT overwrite snapshot back to 1 item!
        releaseSlowIo.complete(Unit)
        slowJob.join()
        assertEquals(
          "Stale in-flight refreshNow must not clobber newer snapshot",
          2,
          controller.snapshot.value.folderSummaries[docs.path]?.itemCount,
        )

        // Cancelled newer refresh must NOT strand an older in-flight refresh when nothing newer
        // committed.
        val enteredOld = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val enteredCancelled = CompletableDeferred<Unit>()
        var callCount = 0
        val cancelTestDispatcher =
          object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
              val idx = synchronized(this) { ++callCount }
              Dispatchers.IO.dispatch(context) {
                if (idx == 1) {
                  enteredOld.complete(Unit)
                  runBlocking { releaseOld.await() }
                } else if (idx == 2) {
                  enteredCancelled.complete(Unit)
                  Thread.sleep(200)
                }
                block.run()
              }
            }
          }
        val controller2 = HomeController(dir.path, scope, cancelTestDispatcher)
        val olderJob = scope.launch {
          controller2.refreshNow(dir.path, vols, emptyList(), showHidden = false)
        }
        enteredOld.await()
        val newerCancelledJob = scope.launch {
          controller2.refreshNow(dir.path, vols, emptyList(), showHidden = true)
        }
        enteredCancelled.await()
        newerCancelledJob.cancel()
        newerCancelledJob.join()
        releaseOld.complete(Unit)
        olderJob.join()
        assertTrue(
          "Older refresh must commit when newer refresh was cancelled before committing",
          controller2.snapshot.value.loaded,
        )
        assertEquals(1, controller2.snapshot.value.folderSummaries[docs.path]?.itemCount)
      } finally {
        releaseSlowIo.complete(Unit)
        scope.cancel()
      }
    }

  @Test
  fun openFilePickerModeReturnsPinnedFileAndRefusesAutoCreatingMissingQuickFolder() {
    val h =
      newHarness(
        mapOf(
          com.droid.wayfinder.ui.BrowserViewModel.EXTRA_PICKER to true,
          com.droid.wayfinder.ui.BrowserViewModel.EXTRA_PICKER_MODE to
            com.droid.wayfinder.data.PickerMode.OpenFile.name,
        ),
      )
    val pinnedDoc = h.file("Documents/contract.pdf", "%PDF-1.4")
    h.vm.pin(pinnedDoc.path)
    h.navigate(FsPath.HOME_ROOT)
    h.events.clear()

    // Clicking a missing canonical Music folder in OpenFile picker mode must NOT create it on disk.
    val missingMusic = File(h.root, "Music")
    assertFalse(missingMusic.exists())
    h.vm.openHomeFolderShortcut(
      HomeFolderShortcut(HomeFolderKind.Audio, missingMusic.path, exists = false),
    )
    h.settle()
    assertFalse(
      "OpenFile picker must not auto-create missing canonical folders",
      missingMusic.exists(),
    )

    // Opening a pinned file in OpenFile picker mode must emit PickResult instead of launching an
    // external viewer.
    h.vm.openPinned(pinnedDoc.path)
    h.settle()
    assertTrue(
      "OpenFile picker must not emit OpenFile viewer event",
      h.events.filterIsInstance<UiEvent.OpenFile>().isEmpty(),
    )
    assertTrue(
      "OpenFile picker must emit PickResult",
      h.events.filterIsInstance<UiEvent.PickResult>().isNotEmpty(),
    )
  }

  @Test
  fun homeViewSanitizesBidiFilenamesUsesFreshMenuSelectionSupportsTouchMultiSelectPreviewParityAndDualPane() {
    val h = newHarness()
    val now = System.currentTimeMillis()
    // Filename containing Unicode RLO (\u202E) spoofing sequence
    val spoofFile =
      h.file("Documents/invoice_\u202Efdp.txt", "safe text").apply { setLastModified(now - 5_000L) }
    val secondFile =
      h.file("Pictures/diagram.png", "png-data").apply { setLastModified(now - 10_000L) }
    // Non-carousel archive in Download so raw tab.entries.size (3) != tab.visible.size (2)
    h.file("Download/ignored_bundle.zip", "PK").apply { setLastModified(now - 2_000L) }

    h.vm.togglePreview() // Open right-side PreviewPane to verify 0-selection item count parity
    h.vm.refresh()
    h.settle()

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(h.vm)
      }
    }
    idle(h)

    // 1. BiDi RLO (\u202E) character is stripped from rendered card text and accessibility click
    // label.
    rule.onNodeWithText("invoice_fdp.txt").assertIsDisplayed()
    val spoofNode = rule.onNodeWithTag(homeCarouselCardTag(spoofFile.path)).fetchSemanticsNode()
    val renderedTexts =
      spoofNode.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    val clickLabel = spoofNode.config.getOrNull(SemanticsActions.OnClick)?.label.orEmpty()
    assertFalse(
      "Rendered text must strip BiDi RLO: $renderedTexts",
      renderedTexts.any { it.contains('\u202e') },
    )
    assertFalse(
      "Accessibility click label must strip BiDi RLO: $clickLabel",
      clickLabel.contains('\u202e'),
    )

    // 2. PreviewPane 0-selection item count matches visible carousel items (2), NOT raw tab.entries
    // (3).
    rule.onNodeWithText("2 items").assertIsDisplayed()
    rule.onNodeWithTag(homeCategoryChipTag(HomeRecentsCategory.Images)).performClick()
    idle(h)
    rule.onNodeWithText("1 item").assertIsDisplayed()
    rule.onNodeWithTag(homeCategoryChipTag(HomeRecentsCategory.All)).performClick()
    idle(h)

    // 3. Mouse-select Card A (spoofFile), then click More (⋮) on unselected Card B (secondFile) ->
    //    Card B becomes selected BEFORE fileMenu builds, so clicking "Add to Starred" stars Card B
    // (not Card A!).
    rule.onNodeWithTag(homeCarouselCardTag(spoofFile.path)).performMouseInput { click() }
    idle(h)
    assertEquals(setOf(spoofFile.path), h.s.active.selection)

    rule.onNodeWithTag(homeCarouselMoreTag(secondFile.path)).performMouseInput { click() }
    idle(h)
    assertEquals(setOf(secondFile.path), h.s.active.selection)
    rule.onNodeWithText("Add to Starred").performClick()
    idle(h)
    assertEquals(
      "Context menu must act on newly clicked Card B, not stale Card A",
      setOf(secondFile.path),
      h.s.marks.starred,
    )

    // 4. Touch multi-selection vs hybrid Googlebook mouse-then-touch:
    //    a) After a mouse selection, a touch tap STILL opens immediately on hybrid devices.
    PointerSource.resetForTest()
    h.events.clear()
    rule.onNodeWithTag(homeCarouselCardTag(spoofFile.path)).performTouchInput { click() }
    idle(h)
    assertEquals(spoofFile.path, h.events.filterIsInstance<UiEvent.OpenFile>().single().path)

    //    b) When TouchHold.Select is active and user touch-long-presses Card B, tapping Card A
    // extends multi-selection!
    h.vm.clearSelection()
    h.vm.setTouchHold(TouchHold.Select)
    idle(h)
    h.events.clear()
    rule.onNodeWithTag(homeCarouselCardTag(secondFile.path)).performTouchInput { longClick() }
    idle(h)
    assertEquals(setOf(secondFile.path), h.s.active.selection)
    rule.onNodeWithTag(homeCarouselCardTag(spoofFile.path)).performTouchInput { click() }
    idle(h)
    assertTrue(
      "Touch tap during touch multi-select must extend selection, not open file",
      h.events.filterIsInstance<UiEvent.OpenFile>().isEmpty(),
    )
    assertEquals(setOf(secondFile.path, spoofFile.path), h.s.active.selection)

    // 5. Dual-pane isolation: enable Dual Pane (both panes start at Home), click Downloads in left
    // pane while right pane is active ->
    //    left pane navigates to Download while right pane stays at Home!
    h.vm.clearSelection()
    h.vm.togglePreview()
    h.vm.toggleDualPane()
    h.vm.activatePane(right = true)
    idle(h)
    assertTrue(h.s.dualPane && h.s.rightActive)
    assertEquals(FsPath.HOME_ROOT, h.s.mainTab.path)
    assertEquals(FsPath.HOME_ROOT, h.s.secondary?.path)

    // Invoke left pane's Downloads card (index 0 among the two mounted panes).
    rule.onAllNodesWithTag(homeFolderCardTag(HomeFolderKind.Downloads))[0].performClick()
    idle(h)
    assertEquals(File(h.root, "Download").path, h.s.mainTab.path)
    assertEquals("Right pane must remain on Home", FsPath.HOME_ROOT, h.s.secondary?.path)
  }
}
