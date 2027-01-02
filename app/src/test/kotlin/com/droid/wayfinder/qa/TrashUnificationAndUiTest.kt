// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings as AndroidSettings
import android.telephony.TelephonyManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.R
import com.droid.wayfinder.data.AndroidSystemTrashBridge
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.SettingsSection
import com.droid.wayfinder.data.SystemTrashBridge
import com.droid.wayfinder.data.TrashManager
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.Dialog
import com.droid.wayfinder.ui.MenuEntry
import com.droid.wayfinder.ui.TrashSoundEffects
import com.droid.wayfinder.ui.backgroundMenu
import com.droid.wayfinder.ui.paletteCommands
import com.droid.wayfinder.ui.resolveAddress
import com.droid.wayfinder.ui.sidebarMenu
import com.droid.wayfinder.ui.theme.WayfinderTheme
import java.io.File
import java.nio.file.Files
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
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi")
class TrashUnificationAndUiTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
  private val harnesses = mutableListOf<VmHarness>()

  private fun harness() = VmHarness().also { harnesses += it }

  @Before
  fun setUp() {
    MainActivity.hasAccessOverride = { true }
    BrowserViewModel.extraTrashVolumeRootsForTest = emptyList()
  }

  @After
  fun tearDown() {
    BrowserViewModel.extraTrashVolumeRootsForTest = emptyList()
    MainActivity.hasAccessOverride = null
    harnesses.forEach { it.close() }
    harnesses.clear()
  }

  private fun idle(h: VmHarness) {
    rule.waitForIdle()
    h.settle()
    rule.waitForIdle()
  }

  @Test
  fun trashStorageLayoutUnifiesPreAndroid17AndAndroid17SystemBridgeWithLegacyMigration() {
    val sandbox = Files.createTempDirectory("wf-trash-unify-").toFile()
    try {
      val trashRoot = File(sandbox, TrashManager.TRASH_DIR_NAME)
      val legacyRoot = File(sandbox, TrashManager.LEGACY_TRASH_DIR_NAME)
      var nowMs = 1_750_000_000_000L
      val directSyncCalls = mutableListOf<Pair<String, String>>()

      // 1. Pre-Android 17 mode: SystemTrashBridge returns null -> direct .trash-storage layout
      val pre17Bridge =
        object : SystemTrashBridge {
          override fun trashFile(path: String): String? = null

          override fun restoreFile(trashedPath: String, targetParentPath: String?): String? = null

          override fun onDirectFileTransfer(fromPath: String, toPath: String) {
            directSyncCalls += fromPath to toPath
          }
        }
      val trash =
        TrashManager(
          root = trashRoot,
          legacyRoot = legacyRoot,
          systemBridge = pre17Bridge,
          clockMillis = { nowMs },
        )

      val doc =
        File(sandbox, "Documents/Project/report.pdf").apply {
          parentFile!!.mkdirs()
          writeText("pdf-data")
        }
      val folder =
        File(sandbox, "Work/FolderA").apply {
          File(this, "sub").mkdirs()
          File(this, "sub/note.txt").writeText("nested-note")
        }

      val moved = trash.moveToTrash(listOf(doc.path, folder.path))
      assertEquals(2, moved.size)
      assertEquals(2, directSyncCalls.size)

      // Verify exact Android .trash-storage/<relParent>/.trashed-<expiresSec>-<name> structure
      val expectedExpiresSec = (nowMs + TrashManager.DEFAULT_RETENTION_MS) / 1000L
      val trashedDoc = File(moved[0].trashed)
      assertEquals(File(trashRoot, "Documents/Project"), trashedDoc.parentFile)
      val parsedDoc = TrashManager.parseTrashedName(trashedDoc.name)
      assertNotNull(parsedDoc)
      assertEquals(expectedExpiresSec, parsedDoc!!.expiresEpochSec)
      assertEquals("report.pdf", parsedDoc.originalName)

      val trashedFolder = File(moved[1].trashed)
      assertEquals(File(trashRoot, "Work"), trashedFolder.parentFile)
      val nestedSub = trashedFolder.listFiles()!!.single()
      assertEquals("sub", TrashManager.parseTrashedName(nestedSub.name)?.originalName)
      val nestedNote = nestedSub.listFiles()!!.single()
      assertEquals("note.txt", TrashManager.parseTrashedName(nestedNote.name)?.originalName)

      // Legacy .Wayfinder-Trash slot coexists and remains restorable
      val legacySlot = File(legacyRoot, "${nowMs}_0").apply { mkdirs() }
      val legacyOriginal = File(sandbox, "Downloads/old_backup.txt")
      File(legacySlot, ".origin").writeText(legacyOriginal.path)
      val legacyTrashedFile = File(legacySlot, "old_backup.txt").apply { writeText("legacy-bytes") }

      val listed = trash.list()
      assertEquals(setOf("report.pdf", "FolderA", "old_backup.txt"), listed.map { it.name }.toSet())

      // Restoring FolderA strips .trashed-<sec>- from nested children and cleans empty Work/ dir in
      // .trash-storage
      val restoredFolder = trash.restore(trashedFolder.path)
      assertEquals(folder.path, restoredFolder)
      assertEquals("nested-note", File(folder, "sub/note.txt").readText())
      assertFalse(
        "Empty non-trashed parent dir inside .trash-storage must be pruned",
        File(trashRoot, "Work").exists(),
      )

      // Restoring legacy item recreates parent and removes legacy slot
      val restoredLegacy = trash.restore(legacyTrashedFile.path)
      assertEquals(legacyOriginal.path, restoredLegacy)
      assertEquals("legacy-bytes", legacyOriginal.readText())
      assertFalse(legacySlot.exists())

      // 2. Android 17+ mode: SystemTrashBridge handles mark_file_as_trashed & mark_file_as_restored
      val bridgeCalls = mutableListOf<String>()
      val api37Bridge =
        object : SystemTrashBridge {
          override fun trashFile(path: String): String {
            bridgeCalls += "trash:$path"
            val src = File(path)
            val rel = src.parentFile!!.path.removePrefix(sandbox.path).trim('/')
            val dstDir = if (rel.isEmpty()) trashRoot else File(trashRoot, rel)
            dstDir.mkdirs()
            val dst = File(dstDir, ".trashed-1900000000-${src.name}")
            assertTrue(src.renameTo(dst))
            return dst.path
          }

          override fun restoreFile(trashedPath: String, targetParentPath: String?): String {
            bridgeCalls += "restore:$trashedPath->$targetParentPath"
            val src = File(trashedPath)
            val clean = TrashManager.cleanTrashPrefix(src.name)
            val dst = File(targetParentPath!!, clean)
            dst.parentFile!!.mkdirs()
            assertTrue(src.renameTo(dst))
            return dst.path
          }
        }
      val api37Trash =
        TrashManager(root = trashRoot, systemBridge = api37Bridge, clockMillis = { nowMs })
      val api37Source =
        File(sandbox, "Pictures/photo.jpg").apply {
          parentFile!!.mkdirs()
          writeText("jpeg")
        }
      val api37Moved = api37Trash.moveToTrash(listOf(api37Source.path)).single()
      assertTrue(bridgeCalls.contains("trash:${api37Source.path}"))
      assertFalse(api37Source.exists())

      val api37Restored = api37Trash.restore(api37Moved.trashed)
      assertEquals(api37Source.path, api37Restored)
      assertTrue(api37Source.exists())
      assertTrue(bridgeCalls.any { it.startsWith("restore:") })
      assertFalse(File(trashRoot, "Pictures").exists())
    } finally {
      sandbox.deleteRecursively()
    }
  }

  class FakeMediaProvider : ContentProvider() {
    companion object {
      var mode: String = "unsupported"
      var callCount: Int = 0
      var lastMethod: String? = null
      var lastExtras: Bundle? = null
    }

    override fun onCreate(): Boolean = true

    override fun query(
      uri: Uri,
      p: Array<out String>?,
      s: String?,
      a: Array<out String>?,
      o: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
      uri: Uri,
      values: ContentValues?,
      selection: String?,
      selectionArgs: Array<out String>?,
    ): Int = 0

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
      callCount++
      lastMethod = method
      lastExtras = extras
      return when (mode) {
        "unsupported" -> throw UnsupportedOperationException("Pre-Android 17 MediaProvider")
        "supported" ->
          Bundle().apply {
            val inPath = extras?.getString(AndroidSystemTrashBridge.EXTRA_FILE_PATH).orEmpty()
            if (method == AndroidSystemTrashBridge.CALL_TRASH_FILE) {
              putString(
                AndroidSystemTrashBridge.EXTRA_FILE_PATH,
                "/storage/emulated/0/.trash-storage/.trashed-1900000000-${File(inPath).name}",
              )
            } else if (method == AndroidSystemTrashBridge.CALL_RESTORE_FILE_FROM_TRASH) {
              val parent =
                extras?.getString(AndroidSystemTrashBridge.EXTRA_TARGET_PARENT_PATH)
                  ?: "/storage/emulated/0"
              putString(
                AndroidSystemTrashBridge.EXTRA_FILE_PATH,
                "$parent/${TrashManager.cleanTrashPrefix(File(inPath).name)}",
              )
            }
          }
        "protected_error" ->
          throw RuntimeException(
            IllegalArgumentException(
              "This path is not allowed to trash: /storage/emulated/0/Download",
            ),
          )
        else -> null
      }
    }
  }

  @Test
  fun androidSystemTrashBridgeTargetsSdk37AndHandlesMediaProviderCallsAndErrors() {
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    assertTrue(
      "targetSdkVersion must be >= 37 so Android 17 enables MediaProvider TRASH_BEHAVIOR_CHANGE (461429441L)",
      ctx.applicationInfo.targetSdkVersion >= 37,
    )
    FakeMediaProvider.mode = "unsupported"
    FakeMediaProvider.callCount = 0
    FakeMediaProvider.lastMethod = null
    FakeMediaProvider.lastExtras = null

    Robolectric.buildContentProvider(FakeMediaProvider::class.java).create(MediaStore.AUTHORITY)
    val unsupportedBridge = AndroidSystemTrashBridge(ctx)

    // Pre-Android 17: returns null and caches unsupported status so bulk operations perform only 1
    // IPC call
    assertNull(unsupportedBridge.trashFile("/storage/emulated/0/Download/a.txt"))
    assertNull(unsupportedBridge.trashFile("/storage/emulated/0/Download/b.txt"))
    assertNull(
      unsupportedBridge.restoreFile(
        "/storage/emulated/0/.trash-storage/.trashed-1-a.txt",
        "/storage/emulated/0/Download",
      ),
    )
    assertEquals(AndroidSystemTrashBridge.CALL_TRASH_FILE, FakeMediaProvider.lastMethod)
    assertEquals(
      "Unsupported MediaProvider status must be cached after first IPC",
      1,
      FakeMediaProvider.callCount,
    )

    // Android 17+: returns MediaProvider's trashed / restored file paths
    FakeMediaProvider.mode = "supported"
    val bridge = AndroidSystemTrashBridge(ctx)
    val trashed = bridge.trashFile("/storage/emulated/0/Download/a.txt")
    assertEquals("/storage/emulated/0/.trash-storage/.trashed-1900000000-a.txt", trashed)
    assertEquals(
      "/storage/emulated/0/Download/a.txt",
      FakeMediaProvider.lastExtras?.getString(AndroidSystemTrashBridge.EXTRA_FILE_PATH),
    )

    val restored = bridge.restoreFile(trashed!!, "/storage/emulated/0/Download")
    assertEquals("/storage/emulated/0/Download/a.txt", restored)
    assertEquals(
      AndroidSystemTrashBridge.CALL_RESTORE_FILE_FROM_TRASH,
      FakeMediaProvider.lastMethod,
    )
    assertEquals(
      "/storage/emulated/0/Download",
      FakeMediaProvider.lastExtras?.getString(AndroidSystemTrashBridge.EXTRA_TARGET_PARENT_PATH),
    )

    // Android 17+ protected folder rejection surfaces IOException rather than falling through to
    // blocked FUSE mkdir
    FakeMediaProvider.mode = "protected_error"
    val err = runCatching { bridge.trashFile("/storage/emulated/0/Download") }.exceptionOrNull()
    assertTrue("Expected IOException for protected path, got $err", err is java.io.IOException)
    assertTrue(err!!.message.orEmpty().contains("protected system folder"))
  }

  @Test
  fun itemsOlderThan30DaysAreAutomaticallyPrunedWhileNewerItemsRemain() {
    val sandbox = Files.createTempDirectory("wf-trash-retention-").toFile()
    try {
      var nowMs = 1_750_000_000_000L
      val trashRoot = File(sandbox, TrashManager.TRASH_DIR_NAME)
      val legacyRoot = File(sandbox, TrashManager.LEGACY_TRASH_DIR_NAME)
      val trash =
        TrashManager(
          root = trashRoot,
          legacyRoot = legacyRoot,
          clockMillis = { nowMs },
          sdkIntProvider = { 35 },
        )

      val oldFile =
        File(sandbox, "Docs/expired.txt").apply {
          parentFile!!.mkdirs()
          writeText("old")
        }
      trash.moveToTrash(listOf(oldFile.path))

      val oldLegacySlot = File(legacyRoot, "${nowMs}_0").apply { mkdirs() }
      File(oldLegacySlot, ".origin").writeText(File(sandbox, "Docs/legacy_expired.txt").path)
      File(oldLegacySlot, "legacy_expired.txt").writeText("old-legacy")

      // Advance 15 days and trash a fresh file
      nowMs += 15L * 24L * 3600_000L
      val recentFile = File(sandbox, "Docs/keep.txt").apply { writeText("fresh") }
      trash.moveToTrash(listOf(recentFile.path))

      assertEquals(
        setOf("expired.txt", "legacy_expired.txt", "keep.txt"),
        trash.list().map { it.name }.toSet(),
      )

      // Advance another 16 days (total 31 days for old items, 16 days for keep.txt)
      nowMs += 16L * 24L * 3600_000L
      // Read-only list() must NOT destructively prune expired files as a side effect
      assertEquals(3, trash.list().size)

      // Explicit pruneExpired() removes expired items on Android 11–16
      assertEquals(2, trash.pruneExpired(nowMs))
      val remaining = trash.list()
      assertEquals(listOf("keep.txt"), remaining.map { it.name })
      assertFalse("Expired legacy slot must be pruned", oldLegacySlot.exists())
    } finally {
      sandbox.deleteRecursively()
    }
  }

  @Test
  fun trashedItemsAreExcludedFromRecentsAndTrashSoundPlaysOnlyOnMoveToTrash() {
    val h = harness()
    var soundPlayCount = 0
    h.vm.trashSoundPlayer = { soundPlayCount++ }

    // Bundled raw sound asset exists and is non-empty
    val rawBytes = h.app.resources.openRawResource(R.raw.trash).use { it.readBytes() }
    assertTrue("Expected bundled R.raw.trash Ogg asset", rawBytes.size > 1000)

    val f1 = h.file("Docs/alpha.txt", "alpha")
    val f2 = h.file("Docs/beta.txt", "beta")
    val f3 = h.file("Docs/gamma.txt", "gamma")
    val f4 = h.file("Docs/delta.txt", "delta")

    assertTrue("Trash sound should default to enabled", h.s.trashSound)

    // 1. Moving to Trash plays sound once and stores in .trash-storage
    h.navigate(h.pathOf("Docs"))
    h.select("Docs/alpha.txt")
    h.vm.requestDelete(permanent = false)
    h.until(what = "alpha trashed") { !f1.exists() }
    h.settle()
    assertEquals(1, soundPlayCount)
    assertTrue(File(h.root, TrashManager.TRASH_DIR_NAME).isDirectory)

    // 2. Drag-and-drop onto Trash also plays sound
    h.vm.dropOn(FsPath.TRASH_ROOT, listOf(f2.path), copy = false)
    h.until(what = "beta trashed") { !f2.exists() }
    h.settle()
    assertEquals(2, soundPlayCount)

    // Trashed files must NOT appear in Recents
    h.navigate(FsPath.RECENTS_ROOT)
    h.settle()
    assertFalse(
      "Trashed alpha.txt must not appear in Recents",
      h.s.active.entries.any { it.name.contains("alpha.txt") },
    )
    assertFalse(
      "Trashed beta.txt must not appear in Recents",
      h.s.active.entries.any { it.name.contains("beta.txt") },
    )

    // 3. Permanent delete (Shift+Del) does NOT play trash sound
    h.navigate(h.pathOf("Docs"))
    h.select("Docs/gamma.txt")
    h.vm.requestDelete(permanent = true)
    assertTrue(h.s.dialog is Dialog.Delete)
    h.vm.confirmDelete((h.s.dialog as Dialog.Delete).paths)
    h.until(what = "gamma deleted") { !f3.exists() }
    h.settle()
    assertEquals("Permanent delete must not play trash sound", 2, soundPlayCount)

    // 4. Permanent delete inside Trash does NOT play trash sound
    h.navigate(FsPath.TRASH_ROOT)
    val alphaInTrash = h.s.active.entries.single { it.name == "alpha.txt" }
    h.vm.setSelection(setOf(alphaInTrash.path))
    h.vm.requestDelete(permanent = false)
    assertTrue(h.s.dialog is Dialog.Delete)
    h.vm.confirmDelete((h.s.dialog as Dialog.Delete).paths)
    h.settle()
    assertEquals("Deleting permanently from Trash must not play trash sound", 2, soundPlayCount)

    // 5. Emptying Trash does NOT play trash sound
    h.vm.requestEmptyTrash()
    assertEquals(Dialog.EmptyTrash, h.s.dialog)
    h.vm.confirmEmptyTrash()
    h.settle()
    assertTrue(h.s.active.entries.isEmpty())
    assertEquals("Emptying Trash must not play trash sound", 2, soundPlayCount)

    // 6. Disabling trashSound in Settings persists and silences subsequent moveToTrash
    h.vm.setTrashSound(false)
    assertFalse(h.s.trashSound)
    assertFalse(Settings(h.app).trashSound)
    h.navigate(h.pathOf("Docs"))
    h.select("Docs/delta.txt")
    h.vm.requestDelete(permanent = false)
    h.until(what = "delta trashed") { !f4.exists() }
    h.settle()
    assertEquals("Disabled trashSound setting must silence moveToTrash", 2, soundPlayCount)
  }

  @Test
  fun trashBannerSidebarMenuBackgroundMenuPaletteAndSettingsToggleWorkWithConfirmationDialog() {
    val h = harness()
    val sample = h.file("Notes/todo.txt", "remember milk")

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(h.vm)
      }
    }
    idle(h)

    val bannerText = h.app.getString(R.string.trash_banner_notice)
    val bannerBtnLabel = h.app.getString(R.string.trash_banner_empty_action)
    val emptyDialogTitle = h.app.getString(R.string.dialog_empty_trash_title)
    val emptyMenuLabel = h.app.getString(R.string.action_empty_trash)

    // 1. Empty Trash folder shows 30-day banner with disabled "Empty trash" button
    h.navigate(FsPath.TRASH_ROOT)
    idle(h)
    rule.onNodeWithText(bannerText).assertIsDisplayed()
    rule.onNodeWithText(bannerBtnLabel).assertIsDisplayed().assertIsNotEnabled()

    // Move a file to Trash -> "Empty trash" button becomes enabled
    h.navigate(h.pathOf("Notes"))
    h.select("Notes/todo.txt")
    h.vm.requestDelete(permanent = false)
    idle(h)
    assertFalse(sample.exists())

    h.navigate(FsPath.TRASH_ROOT)
    idle(h)
    assertEquals(listOf("todo.txt"), h.s.active.entries.map { it.name })
    rule.onNodeWithText(bannerText).assertIsDisplayed()
    rule.onNodeWithText(bannerBtnLabel).assertIsDisplayed().assertIsEnabled()

    // 2. Entry point A: Clicking "Empty trash" in the Trash banner opens confirmation dialog;
    // Cancel is focused by default and keeps items
    rule.onNodeWithText(bannerBtnLabel).performClick()
    idle(h)
    assertEquals(Dialog.EmptyTrash, h.s.dialog)
    rule.onNodeWithText(emptyDialogTitle).assertIsDisplayed()
    rule.onNodeWithText(h.app.getString(R.string.action_cancel)).assertIsFocused().performClick()
    idle(h)
    assertNull(h.s.dialog)
    assertEquals("Cancelling Empty Trash dialog must keep items intact", 1, h.s.active.entries.size)

    // 3. Entry point B: Sidebar Trash context menu offers "Empty Trash" and opens confirmation
    // dialog
    val sidebarTrashItems =
      sidebarMenu(h.vm, h.s, FsPath.TRASH_ROOT, pinned = false).filterIsInstance<MenuEntry.Item>()
    val sidebarEmpty = sidebarTrashItems.singleOrNull { it.label == emptyMenuLabel }
    assertNotNull("Sidebar right-click menu on Trash must include 'Empty Trash'", sidebarEmpty)
    sidebarEmpty!!.action()
    idle(h)
    assertEquals(Dialog.EmptyTrash, h.s.dialog)
    h.vm.dismissDialog()
    idle(h)
    assertEquals(1, h.s.active.entries.size)

    // 4. Entry point C: Trash background context menu opens confirmation dialog
    val bgEmpty =
      backgroundMenu(h.vm, h.s).filterIsInstance<MenuEntry.Item>().single {
        it.label == emptyMenuLabel
      }
    bgEmpty.action()
    idle(h)
    assertEquals(Dialog.EmptyTrash, h.s.dialog)
    h.vm.dismissDialog()
    idle(h)
    assertEquals(1, h.s.active.entries.size)

    // 5. Entry point D: Command Palette "Empty Trash" opens confirmation dialog; confirming empties
    // Trash
    val paletteEmpty = paletteCommands(h.vm, h.s).single { it.name == emptyMenuLabel }
    paletteEmpty.action()
    idle(h)
    assertEquals(Dialog.EmptyTrash, h.s.dialog)
    rule.onAllNodesWithText(emptyMenuLabel).onLast().performClick()
    idle(h)
    assertNull(h.s.dialog)
    assertTrue("Confirming Empty Trash must delete all trashed items", h.s.active.entries.isEmpty())
    rule.onNodeWithText(bannerBtnLabel).assertIsNotEnabled()

    // 6. Settings -> Files & view exposes "Play sound when moving to Trash" toggle
    h.vm.showSettings(SettingsSection.FilesAndView)
    idle(h)
    val soundSettingTitle = h.app.getString(R.string.settings_trash_sound_title)
    rule.onNodeWithText(soundSettingTitle).assertIsDisplayed().performClick()
    idle(h)
    assertFalse(h.s.trashSound)
    rule.onNodeWithText(soundSettingTitle).performClick()
    idle(h)
    assertTrue(h.s.trashSound)
  }

  @Test
  @Config(qualifiers = "w360dp-h640dp-port-xhdpi")
  fun trashNoticeBannerRendersCleanlyOnCompactPhoneViewport() {
    val h = harness()
    h.file("a.txt", "1")
    h.navigate(h.root.path)
    h.select("a.txt")
    h.vm.requestDelete(permanent = false)
    h.settle()
    h.navigate(FsPath.TRASH_ROOT)

    rule.setContent {
      androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.ui.platform.LocalDensity provides
          androidx.compose.ui.unit.Density(
            density = 2f,
            fontScale = 2f,
          ),
      ) {
        WayfinderTheme(false) {
          AppRoot(h.vm)
        }
      }
    }
    idle(h)

    rule.onNodeWithText(h.app.getString(R.string.trash_banner_notice)).assertIsDisplayed()
    rule
      .onNodeWithText(h.app.getString(R.string.trash_banner_empty_action))
      .assertIsDisplayed()
      .assertIsEnabled()
  }

  @Test
  fun trashStorageAndLegacyTrashAreGuardedAcrossUriResolverDropWatcherAndWidgets() {
    val root = "/storage/emulated/0"
    val unifiedTrashed = "$root/.trash-storage/Documents/.trashed-1800000000-secret.pdf"
    val legacyTrashed = "$root/.Wayfinder-Trash/1700000_0/secret.pdf"

    // 1. LocalUriResolver & InboundDropResolver guard both .trash-storage and .Wayfinder-Trash
    assertTrue(com.droid.wayfinder.data.LocalUriResolver.isTrashPath(unifiedTrashed))
    assertTrue(com.droid.wayfinder.data.LocalUriResolver.isTrashPath(legacyTrashed))
    assertFalse(
      com.droid.wayfinder.data.InboundDropResolver.isAcceptableExternalDropTarget(
        "$root/.trash-storage",
      ),
    )
    assertFalse(
      com.droid.wayfinder.data.InboundDropResolver.isAcceptableExternalDropTarget(
        "$root/.trash-storage/Documents",
      ),
    )
    assertFalse(
      com.droid.wayfinder.data.InboundDropResolver.isAcceptableCrossWindowDropTarget(
        "$root/.trash-storage/Documents",
      ),
    )

    // 2. CollectionWidgets & ShortcutWidgets reject both .trash-storage and .Wayfinder-Trash even
    // on secondary volumes
    assertFalse(com.droid.wayfinder.data.CollectionWidgets.isEligibleWidgetPath(unifiedTrashed))
    assertFalse(com.droid.wayfinder.data.CollectionWidgets.isEligibleWidgetPath(legacyTrashed))
    assertFalse(
      com.droid.wayfinder.data.CollectionWidgets.isEligibleWidgetPath(
        "/storage/1234-5678/.trash-storage/photo.jpg",
      ),
    )
    assertNull(com.droid.wayfinder.data.ShortcutWidgetConfig.parse("F|$unifiedTrashed|Secret"))
    assertEquals(
      "$root/.trash-storage",
      com.droid.wayfinder.widget.CollectionWidgetItemsLoader.trashRoot(root),
    )

    // 3. LiveFolderWatchPlanner refreshes Trash tabs and never invalidates Recents for either trash
    // directory
    val tabs =
      listOf(
        com.droid.wayfinder.data.WatchedTabSnapshot(1L, FsPath.TRASH_ROOT, isVisible = true),
        com.droid.wayfinder.data.WatchedTabSnapshot(2L, FsPath.RECENTS_ROOT, isVisible = true),
      )
    for (trashEventDir in
      listOf("$root/.trash-storage/Documents", "$root/.Wayfinder-Trash/slot1")) {
      val plan =
        com.droid.wayfinder.data.LiveFolderWatchPlanner.plan(
          signals =
            listOf(com.droid.wayfinder.data.WatchSignal.DirectoryChanged(trashEventDir, "doc.pdf")),
          tabs = tabs,
          localRoots = listOf(root),
          trashDir = "$root/.trash-storage",
          markedPaths = emptySet(),
          showHidden = true,
        )
      assertEquals(setOf(1L), plan.reloadVisibleLocalTabIds)
      assertTrue(plan.reloadVisibleRecentsTabIds.isEmpty())
      assertFalse(plan.invalidateRecentsCache)
    }
  }

  @Test
  fun crossVolumeTrashPreservesRemovableVolumeOnAndroid17AndPre17AndSupportsUndo() {
    val sdCardRoot = Files.createTempDirectory("wf-sdcard-vol-").toFile()
    try {
      BrowserViewModel.extraTrashVolumeRootsForTest = listOf(sdCardRoot.path)
      val h = harness()
      val sdPhoto =
        File(sdCardRoot, "Photos/Vacation/beach.jpg").apply {
          parentFile!!.mkdirs()
          writeText("sd-photo-bytes")
        }
      val internalDoc = h.file("Documents/local.txt", "internal-bytes")

      // 1. Pre-Android 17 direct fallback moves SD-card file into SD card's own .trash-storage, NOT
      // primary
      h.vm.dropOn(FsPath.TRASH_ROOT, listOf(sdPhoto.path, internalDoc.path), copy = false)
      h.until(what = "sdPhoto trashed") { !sdPhoto.exists() && !internalDoc.exists() }
      h.settle()

      val sdTrashDir = File(sdCardRoot, TrashManager.TRASH_DIR_NAME)
      assertTrue(
        "SD card must receive its own .trash-storage directory",
        File(sdTrashDir, "Photos/Vacation").isDirectory,
      )
      h.navigate(FsPath.TRASH_ROOT)
      h.settle()
      assertEquals(setOf("beach.jpg", "local.txt"), h.s.active.entries.map { it.name }.toSet())
      val trashedSdEntry = h.s.active.entries.single { it.name == "beach.jpg" }
      assertTrue(h.vm.isInTrash(trashedSdEntry.path))
      assertEquals(File(sdCardRoot, "Photos/Vacation").path, trashedSdEntry.subtitle)

      // Undo (Ctrl+Z) restores each item back to its original storage volume
      h.vm.undo()
      h.until(what = "cross-volume undo") { sdPhoto.isFile && internalDoc.isFile }
      h.settle()
      assertEquals("sd-photo-bytes", sdPhoto.readText())
      assertEquals("internal-bytes", internalDoc.readText())

      // 2. Android 17+ SystemTrashBridge returning a secondary-volume .trash-storage path lists &
      // restores cleanly
      val primarySandbox = Files.createTempDirectory("wf-primary-vol-").toFile()
      try {
        val api37SdPhoto =
          File(sdCardRoot, "DCIM/Camera/clip.mp4").apply {
            parentFile!!.mkdirs()
            writeText("video-data")
          }
        val api37Bridge =
          object : SystemTrashBridge {
            override fun trashFile(path: String): String {
              val src = File(path)
              val dstDir =
                File(sdCardRoot, "${TrashManager.TRASH_DIR_NAME}/DCIM/Camera").apply { mkdirs() }
              val dst = File(dstDir, ".trashed-1900000000-${src.name}")
              assertTrue(src.renameTo(dst))
              return dst.path
            }

            override fun restoreFile(trashedPath: String, targetParentPath: String?): String {
              val src = File(trashedPath)
              val dst = File(targetParentPath!!, TrashManager.cleanTrashPrefix(src.name))
              dst.parentFile!!.mkdirs()
              assertTrue(src.renameTo(dst))
              return dst.path
            }
          }
        val multiVolTrash =
          TrashManager(
            root = File(primarySandbox, TrashManager.TRASH_DIR_NAME),
            systemBridge = api37Bridge,
            volumeRootsProvider = { listOf(primarySandbox.path, sdCardRoot.path) },
            sdkIntProvider = { 37 },
          )
        val moved = multiVolTrash.moveToTrash(listOf(api37SdPhoto.path)).single()
        assertTrue(multiVolTrash.isInTrash(moved.trashed))
        assertEquals(listOf("clip.mp4"), multiVolTrash.list().map { it.name })
        assertEquals(api37SdPhoto.path, multiVolTrash.restore(moved.trashed))
        assertTrue(api37SdPhoto.isFile)

        // Unconfigured external volume must be refused rather than copied into primary internal
        // storage
        val unmountedDir = Files.createTempDirectory("wf-unmounted-vol-").toFile()
        try {
          val alienFile = File(unmountedDir, "secret.txt").apply { writeText("do-not-cross-copy") }
          val alienErr = runCatching {
            multiVolTrash.moveToTrash(listOf(alienFile.path))
          }
            .exceptionOrNull()
          assertTrue(
            "Expected IOException for unconfigured volume, got $alienErr",
            alienErr is java.io.IOException,
          )
          assertTrue("Original file on unconfigured volume must remain untouched", alienFile.isFile)
        } finally {
          unmountedDir.deleteRecursively()
        }
      } finally {
        primarySandbox.deleteRecursively()
      }
    } finally {
      sdCardRoot.deleteRecursively()
    }
  }

  @Test
  fun caseInsensitiveTrashPathsAreBlockedAndRecognizedAcrossAllGuards() {
    val sandbox = Files.createTempDirectory("wf-case-trash-").toFile()
    try {
      val trashRoot = File(sandbox, TrashManager.TRASH_DIR_NAME)
      val trash = TrashManager(root = trashRoot)
      val doc =
        File(sandbox, "Docs/note.txt").apply {
          parentFile!!.mkdirs()
          writeText("hello")
        }
      val moved = trash.moveToTrash(listOf(doc.path)).single()
      val upperCaseVariant = moved.trashed.replace(".trash-storage", ".TRASH-STORAGE")

      assertTrue(TrashManager.isTrashDirName(".TRASH-STORAGE"))
      assertTrue(TrashManager.isTrashDirName(".Wayfinder-trash"))
      assertTrue(trash.isInTrash(upperCaseVariant))
      assertEquals(doc.path, trash.originalOf(upperCaseVariant))
      assertNull(
        TrashManager.validOrigin(
          "${sandbox.path}/.TRASH-STORAGE/evil.txt",
          trashRoot.path,
          listOf(sandbox.path),
        ),
      )
      assertNull(
        TrashManager.validOrigin(
          "${sandbox.path}/.Wayfinder-trash/evil.txt",
          trashRoot.path,
          listOf(sandbox.path),
        ),
      )

      assertTrue(
        com.droid.wayfinder.data.LocalUriResolver.isTrashPath(
          "/storage/emulated/0/.TRASH-STORAGE/a.txt",
        ),
      )
      assertTrue(
        com.droid.wayfinder.data.LocalUriResolver.isTrashPath(
          "/storage/emulated/0/.Wayfinder-trash/slot/a.txt",
        ),
      )
      assertFalse(
        com.droid.wayfinder.data.AppShortcuts.isSafeLocalPathSyntax(
          "/storage/emulated/0/.TRASH-STORAGE/Docs",
        ),
      )
      assertFalse(
        com.droid.wayfinder.data.CollectionWidgets.isEligibleWidgetPath(
          "/storage/emulated/0/.TRASH-STORAGE/a.jpg",
        ),
      )
      assertFalse(
        com.droid.wayfinder.data.DirectoryIndex.isIndexablePath(
          "/storage/emulated/0/.TRASH-STORAGE/Docs",
        ),
      )

      val h = harness()
      assertNull(resolveAddress("${h.root.path}/.TRASH-STORAGE", h.s))
      assertNull(resolveAddress("${h.root.path}/.Wayfinder-trash", h.s))
    } finally {
      sandbox.deleteRecursively()
    }
  }

  @Test
  fun emptyTrashPropagatesDeletionFailureWithoutWipingSurvivingMediaStoreRows() {
    val sandbox = Files.createTempDirectory("wf-empty-fail-").toFile()
    try {
      val trashRoot = File(sandbox, TrashManager.TRASH_DIR_NAME)
      val deletedRows = mutableListOf<String>()
      var emptyAllCalled = false
      val bridge =
        object : SystemTrashBridge {
          override fun onPermanentDelete(trashedPath: String) {
            deletedRows += trashedPath
          }

          override fun onEmptyTrash(trashRootPath: String) {
            emptyAllCalled = true
          }
        }
      val trash = TrashManager(root = trashRoot, systemBridge = bridge)
      val f1 =
        File(sandbox, "A/ok.txt").apply {
          parentFile!!.mkdirs()
          writeText("ok")
        }
      val f2 =
        File(sandbox, "B/locked_dir/inner.txt").apply {
          parentFile!!.mkdirs()
          writeText("locked")
        }
      val moved = trash.moveToTrash(listOf(f1.path, f2.parentFile!!.path))
      val lockedTrashedDir = File(moved[1].trashed)

      // Make lockedTrashedDir non-writable so deleting inner.txt fails on POSIX
      assertTrue(lockedTrashedDir.setWritable(false))
      try {
        if (File(lockedTrashedDir, lockedTrashedDir.list()!!.first()).delete()) {
          // Running as root inside container where POSIX chmod doesn't block unlink; skip POSIX
          // failure assertion
          return
        }
        val err = runCatching { trash.empty() }.exceptionOrNull()
        assertTrue(
          "empty() must throw IOException when an entry cannot be deleted, got $err",
          err is java.io.IOException,
        )
        assertFalse(
          "onEmptyTrash must NOT wipe all MediaStore rows when items remain on disk",
          emptyAllCalled,
        )
        assertEquals(
          "onPermanentDelete must be called only for the item that actually deleted",
          listOf(moved[0].trashed),
          deletedRows,
        )
        assertTrue("Surviving locked item must still exist in Trash", lockedTrashedDir.exists())
      } finally {
        lockedTrashedDir.setWritable(true)
      }
    } finally {
      sandbox.deleteRecursively()
    }
  }

  @Test
  fun clockSkewApi37RetentionDotfileCollisionsSymlinkGuardAndSoundSettingsAreEnforced() {
    val sandbox = Files.createTempDirectory("wf-edge-guards-").toFile()
    try {
      var wallMs = 1_750_000_000_000L
      var elapsedMs = 10_000L
      val trashRoot = File(sandbox, TrashManager.TRASH_DIR_NAME)
      val legacyRoot = File(sandbox, TrashManager.LEGACY_TRASH_DIR_NAME)

      // 1. Forward clock jump (wall clock jumps +45 days while monotonic elapsedRealtime advances
      // 5s) must NOT wipe .trash-storage
      val pre17Trash =
        TrashManager(
          root = trashRoot,
          legacyRoot = legacyRoot,
          clockMillis = { wallMs },
          elapsedRealtimeMillis = { elapsedMs },
          sdkIntProvider = { 35 },
        )
      val precious =
        File(sandbox, "Photos/family.jpg").apply {
          parentFile!!.mkdirs()
          writeText("memories")
        }
      pre17Trash.moveToTrash(listOf(precious.path))
      wallMs += 45L * 24L * 3600_000L
      elapsedMs += 5_000L
      assertEquals(
        "Forward clock skew must suppress destructive auto-pruning",
        0,
        pre17Trash.pruneExpired(wallMs),
      )
      assertEquals(listOf("family.jpg"), pre17Trash.list().map { it.name })

      // 2. On Android 17+ (SDK 37), MediaProvider owns .trash-storage expiry; Wayfinder only prunes
      // legacy .Wayfinder-Trash
      val oldLegacySlot = File(legacyRoot, "${1_750_000_000_000L}_0").apply { mkdirs() }
      File(oldLegacySlot, ".origin").writeText(File(sandbox, "Photos/old_legacy.jpg").path)
      File(oldLegacySlot, "old_legacy.jpg").writeText("legacy")
      val api37Trash =
        TrashManager(
          root = trashRoot,
          legacyRoot = legacyRoot,
          clockMillis = { wallMs },
          sdkIntProvider = { 37 },
        )
      assertEquals(
        "API 37 pruneExpired must prune expired legacy slot while leaving .trash-storage to MediaProvider",
        1,
        api37Trash.pruneExpired(wallMs),
      )
      assertFalse(oldLegacySlot.exists())
      assertEquals(listOf("family.jpg"), api37Trash.list().map { it.name })

      // 3. Android 17+ symlink moveToTrash refuses cleanly instead of hitting FUSE .trash-storage
      // EPERM
      val linkTarget = File(sandbox, "Photos/real.txt").apply { writeText("real") }
      val symlinkPath =
        Files.createSymbolicLink(
            File(sandbox, "Photos/shortcut_link").toPath(),
            linkTarget.toPath(),
          )
          .toFile()
      val symlinkErr = runCatching {
        api37Trash.moveToTrash(listOf(symlinkPath.path))
      }
        .exceptionOrNull()
      assertTrue(
        "API 37 symlink moveToTrash must throw clear IOException, got $symlinkErr",
        symlinkErr is java.io.IOException,
      )
      assertTrue("Symlink target must never be trashed or modified", linkTarget.isFile)

      // 4. Dotfile restore collision & 255-byte UTF-8 collision truncation
      val dotfile =
        File(sandbox, "Home/.bashrc").apply {
          parentFile!!.mkdirs()
          writeText("v1")
        }
      val trashedDot = pre17Trash.moveToTrash(listOf(dotfile.path)).single()
      dotfile.writeText("v2")
      val restoredDot = File(pre17Trash.restore(trashedDot.trashed))
      assertEquals(".bashrc (restored 1)", restoredDot.name)
      assertEquals("v1", restoredDot.readText())
      assertEquals("v2", dotfile.readText())

      val longEmojiStem = "🔥".repeat(62) + ".txt" // 248 + 4 = 252 UTF-8 bytes
      val collisionLong = TrashManager.buildRestoredCollisionName(longEmojiStem, 12)
      assertTrue(collisionLong.toByteArray(Charsets.UTF_8).size <= FsPath.MAX_NAME_BYTES)
      assertTrue(collisionLong.endsWith(" (restored 12).txt"))
      assertFalse(collisionLong.last().isHighSurrogate())

      // 5. TrashSoundEffects plays on STREAM_MUSIC (USAGE_MEDIA, matching AOSP DocumentsUI
      // TrashJob),
      // respects phone silent/vibrate ringerMode while remaining audible on
      // Googlebooks/Desktop/tablets
      // where Android 17 sets RINGER_MODE_SILENT when notification chimes are off, respects
      // muted/zero
      // media volume, ignores OS screen-tap SOUND_EFFECTS_ENABLED, and bounds concurrent
      // MediaPlayers to 1.
      val ctx = ApplicationProvider.getApplicationContext<Context>()
      val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
      val telephonyManager = ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
      val prevRinger = audioManager.ringerMode
      val prevMusicVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
      try {
        audioManager.ringerMode = AudioManager.RINGER_MODE_NORMAL
        Shadows.shadowOf(audioManager).setIsStreamMute(AudioManager.STREAM_MUSIC, false)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        AndroidSettings.System.putInt(
          ctx.contentResolver,
          AndroidSettings.System.SOUND_EFFECTS_ENABLED,
          0,
        )
        assertTrue(
          "Trash sound must still play when OS Touch sounds (SOUND_EFFECTS_ENABLED) is 0 and Wayfinder's own setting is enabled",
          TrashSoundEffects.shouldPlay(ctx),
        )

        val createdPlayers = mutableListOf<MediaPlayer>()
        val releasedPlayers = mutableListOf<MediaPlayer>()
        val observedAttrs = mutableListOf<AudioAttributes>()
        val factory: (Context, AudioAttributes) -> MediaPlayer = { _, attrs ->
          observedAttrs += attrs
          object : MediaPlayer() {
              override fun start() {}

              override fun stop() {}

              override fun release() {
                releasedPlayers += this
                super.release()
              }
            }
            .also { createdPlayers += it }
        }

        assertTrue(TrashSoundEffects.playNow(ctx, factory))
        assertEquals(1, createdPlayers.size)
        assertEquals(AudioAttributes.USAGE_MEDIA, observedAttrs.single().usage)
        assertEquals(AudioAttributes.CONTENT_TYPE_MUSIC, observedAttrs.single().contentType)
        assertEquals(0, releasedPlayers.size)
        assertTrue(TrashSoundEffects.hasActivePlayerForTest())

        // Rapid second trash sound stops and releases the first player before starting the second
        assertTrue(TrashSoundEffects.playNow(ctx, factory))
        assertEquals(2, createdPlayers.size)
        assertEquals(
          "Previous in-flight MediaPlayer must be released on rapid consecutive playback",
          listOf(createdPlayers[0]),
          releasedPlayers,
        )

        // Voice-capable phone suppresses playback in vibrate and silent ringer modes
        audioManager.ringerMode = AudioManager.RINGER_MODE_VIBRATE
        assertFalse(
          "Trash sound must be suppressed on voice-capable phones in vibrate mode",
          TrashSoundEffects.shouldPlay(ctx),
        )
        assertFalse(TrashSoundEffects.playNow(ctx, factory))

        audioManager.ringerMode = AudioManager.RINGER_MODE_SILENT
        assertFalse(
          "Trash sound must be suppressed on voice-capable phones in silent mode",
          TrashSoundEffects.shouldPlay(ctx),
        )
        assertFalse(TrashSoundEffects.playNow(ctx, factory))

        // Android 17 Googlebook / single-volume Desktop sets RINGER_MODE_SILENT when
        // NOTIFICATION_SOUND_ENABLED=0
        // while excluding STREAM_SYSTEM from mode_ringer_streams_affected: trash sound must still
        // play!
        AndroidSettings.System.putInt(
          ctx.contentResolver,
          TrashSoundEffects.SETTING_MODE_RINGER_STREAMS_AFFECTED,
          1 shl AudioManager.STREAM_NOTIFICATION,
        )
        assertTrue(
          "Single-volume Googlebook/Desktop with RINGER_MODE_SILENT (notification sounds off) must still play when speaker is unmuted",
          TrashSoundEffects.shouldPlay(ctx),
        )
        assertTrue(TrashSoundEffects.playNow(ctx, factory))

        // Restore default ringer-affected streams and verify FEATURE_PC and non-voice tablet/laptop
        // paths as well
        AndroidSettings.System.putInt(
          ctx.contentResolver,
          TrashSoundEffects.SETTING_MODE_RINGER_STREAMS_AFFECTED,
          (1 shl AudioManager.STREAM_RING) or
            (1 shl AudioManager.STREAM_NOTIFICATION) or
            (1 shl AudioManager.STREAM_SYSTEM),
        )
        Shadows.shadowOf(ctx.packageManager).setSystemFeature(PackageManager.FEATURE_PC, true)
        assertTrue(
          "FEATURE_PC Googlebook/Desktop must play when speaker is unmuted despite RINGER_MODE_SILENT",
          TrashSoundEffects.shouldPlay(ctx),
        )
        Shadows.shadowOf(ctx.packageManager).setSystemFeature(PackageManager.FEATURE_PC, false)

        Shadows.shadowOf(telephonyManager).setVoiceCapable(false)
        assertTrue(
          "Non-voice laptop/tablet must play when speaker is unmuted despite RINGER_MODE_SILENT",
          TrashSoundEffects.shouldPlay(ctx),
        )

        // Muting STREAM_MUSIC or setting STREAM_MUSIC volume to 0 suppresses playback even on
        // Googlebook/Desktop
        Shadows.shadowOf(audioManager).setIsStreamMute(AudioManager.STREAM_MUSIC, true)
        assertFalse(
          "Muted speaker/media stream must suppress trash sound",
          TrashSoundEffects.shouldPlay(ctx),
        )
        assertFalse(TrashSoundEffects.playNow(ctx, factory))
        Shadows.shadowOf(audioManager).setIsStreamMute(AudioManager.STREAM_MUSIC, false)

        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        assertFalse(
          "Zero STREAM_MUSIC volume must suppress trash sound",
          TrashSoundEffects.shouldPlay(ctx),
        )
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        assertTrue(
          "Restored STREAM_MUSIC volume must allow trash sound again",
          TrashSoundEffects.shouldPlay(ctx),
        )

        // Clean up test player
        Shadows.shadowOf(telephonyManager).setVoiceCapable(true)
        audioManager.ringerMode = AudioManager.RINGER_MODE_NORMAL
        TrashSoundEffects.playNow(ctx) { _, _ -> null }
        assertFalse(TrashSoundEffects.hasActivePlayerForTest())
      } finally {
        Shadows.shadowOf(ctx.packageManager).setSystemFeature(PackageManager.FEATURE_PC, false)
        Shadows.shadowOf(telephonyManager).setVoiceCapable(true)
        AndroidSettings.System.putString(
          ctx.contentResolver,
          TrashSoundEffects.SETTING_MODE_RINGER_STREAMS_AFFECTED,
          null,
        )
        Shadows.shadowOf(audioManager).setIsStreamMute(AudioManager.STREAM_MUSIC, false)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, prevMusicVol, 0)
        audioManager.ringerMode = prevRinger
        AndroidSettings.System.putInt(
          ctx.contentResolver,
          AndroidSettings.System.SOUND_EFFECTS_ENABLED,
          1,
        )
      }
    } finally {
      sandbox.deleteRecursively()
    }
  }

  @Test
  fun persistedClockSkewAnchorProtectsAcrossProcessRestartsAndRebootsAndSettingsRoundTrips() {
    val sandbox = Files.createTempDirectory("wf-persisted-skew-").toFile()
    try {
      val ctx = ApplicationProvider.getApplicationContext<Context>()
      val settings = Settings(ctx)
      settings.trashClockAnchor = null

      var wallMs = 1_750_000_000_000L
      var elapsedMs = 20_000L
      var bootToken = "10"
      val trashRoot = File(sandbox, TrashManager.TRASH_DIR_NAME)

      val store =
        object : com.droid.wayfinder.data.TrashClockAnchorStore {
          override fun read() = settings.trashClockAnchor

          override fun write(anchor: com.droid.wayfinder.data.TrashClockAnchor) {
            settings.trashClockAnchor = anchor
          }
        }

      fun newProcessTrashManager() =
        TrashManager(
          root = trashRoot,
          clockMillis = { wallMs },
          elapsedRealtimeMillis = { elapsedMs },
          sdkIntProvider = { 35 },
          bootTokenProvider = { bootToken },
          clockAnchorStore = store,
        )

      // 1. Cold start with NO prior persisted anchor skips .trash-storage pruning even if an
      // externally trashed item looks expired
      val externalPreExisting =
        File(trashRoot, "Documents/.trashed-${(wallMs / 1000L) - 60}-external.txt").apply {
          parentFile!!.mkdirs()
          writeText("other-app-trashed")
        }
      val coldProcess = newProcessTrashManager()
      assertEquals(
        "First unanchored startup must skip .trash-storage pruning and seed anchor",
        0,
        coldProcess.pruneExpired(wallMs),
      )
      assertTrue(externalPreExisting.isFile)
      assertNotNull(settings.trashClockAnchor)
      externalPreExisting.delete()

      // Trash a Wayfinder item at t0 (expires at t0 + 30d)
      val doc =
        File(sandbox, "Documents/keep_safe.txt").apply {
          parentFile!!.mkdirs()
          writeText("important")
        }
      coldProcess.moveToTrash(listOf(doc.path))
      assertEquals(listOf("keep_safe.txt"), coldProcess.list().map { it.name })

      // 2. App process closes; clock jumps forward +45 days on the SAME boot; new process starts up
      wallMs += 45L * 24L * 3600_000L
      elapsedMs += 15_000L
      val restartedSameBoot = newProcessTrashManager()
      assertEquals(
        "Persisted boot-wall anchor must block pruning after closed-app clock jump",
        0,
        restartedSameBoot.pruneExpired(wallMs),
      )
      // Even a second restart on the same skewed boot must stay suppressed
      elapsedMs += 10_000L
      wallMs += 10_000L
      assertEquals(0, newProcessTrashManager().pruneExpired(wallMs))
      assertEquals(listOf("keep_safe.txt"), restartedSameBoot.list().map { it.name })

      // User fixes system clock back to normal on the same boot
      wallMs = 1_750_000_000_000L + 30_000L
      elapsedMs = 50_000L
      assertEquals(0, newProcessTrashManager().pruneExpired(wallMs))

      // 3. Device REBOOTS (bootToken increments, elapsedRealtime resets) after a >6h gap (e.g.
      // overnight power-off
      //    or forward clock jump across reboot): first launch skips .trash-storage pruning
      // (UnanchoredStartup) and
      //    re-anchors cleanly without permanently latching suspectBoot = true.
      bootToken = "11"
      elapsedMs = 12_000L
      wallMs = 1_750_000_000_000L + 45L * 24L * 3600_000L
      val afterLongGapReboot = newProcessTrashManager()
      assertEquals(
        "First launch after >6h reboot gap must skip .trash-storage pruning",
        0,
        afterLongGapReboot.pruneExpired(wallMs),
      )
      assertFalse(
        "Cross-reboot gap must NOT permanently latch suspectBoot",
        settings.trashClockAnchor!!.suspectBoot,
      )
      assertEquals(listOf("keep_safe.txt"), afterLongGapReboot.list().map { it.name })

      // On API 37+, a >6h reboot gap still allows legacy .Wayfinder-Trash slot pruning
      // (UnanchoredStartup != ForwardSkew).
      val legacyBin = File(sandbox, TrashManager.LEGACY_TRASH_DIR_NAME)
      val staleLegacySlot =
        File(legacyBin, "${wallMs - 35L * 24L * 3600_000L}_legacy").apply {
          mkdirs()
          File(this, ".origin").writeText(File(sandbox, "Documents/old.txt").path)
          File(this, "old.txt").writeText("old")
        }
      bootToken = "11b"
      elapsedMs = 5_000L
      wallMs += 8L * 3600_000L
      val api37AfterOvernightReboot =
        TrashManager(
          root = trashRoot,
          legacyRoot = legacyBin,
          clockMillis = { wallMs },
          elapsedRealtimeMillis = { elapsedMs },
          sdkIntProvider = { 37 },
          bootTokenProvider = { bootToken },
          clockAnchorStore = store,
        )
      assertEquals(
        "API 37+ must still prune 35-day-old legacy slot after >6h reboot gap",
        1,
        api37AfterOvernightReboot.pruneExpired(wallMs),
      )
      assertFalse(staleLegacySlot.exists())

      // 4. Subsequent launch on the same boot after re-anchoring resumes normal 30-day
      // .trash-storage expiry pruning
      //    (while any further >6h forward jump on the SAME boot is still blocked).
      elapsedMs += 60_000L
      wallMs += 60_000L
      val afterResumedBoot = newProcessTrashManager()
      assertEquals(
        "Resumed same-boot launch must prune legitimately expired item",
        1,
        afterResumedBoot.pruneExpired(wallMs),
      )
      assertTrue(afterResumedBoot.list().isEmpty())

      // 5. Verify depth > MAX_DEPTH fails closed in deletePermanently / originalOf (never silently
      // skips symlink walk).
      val deepRel = (1..(FsPath.MAX_DEPTH + 2)).joinToString("/") { "d$it" }
      val deepPath = "${trashRoot.path}/$deepRel/.trashed-${(wallMs / 1000L) + 3600}-deep.txt"
      assertNull(
        "Paths deeper than MAX_DEPTH must be rejected by originalOf",
        afterResumedBoot.originalOf(deepPath),
      )
      val deepErr = runCatching { afterResumedBoot.deletePermanently(deepPath) }.exceptionOrNull()
      assertTrue(
        "deletePermanently must reject paths deeper than MAX_DEPTH",
        deepErr is java.io.IOException,
      )
    } finally {
      Settings(ApplicationProvider.getApplicationContext()).trashClockAnchor = null
      sandbox.deleteRecursively()
    }
  }

  @Test
  fun soundReleaseConcurrencyNestedLinuxFilesRootDotSegmentsAndUnreadableEmptyAreHandledSafely() {
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val prevRinger = audioManager.ringerMode
    val prevMusicVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
    val prevExec = TrashSoundEffects.executorOverride
    val sandbox = Files.createTempDirectory("wf-round2-fixes-").toFile()
    try {
      audioManager.ringerMode = AudioManager.RINGER_MODE_NORMAL
      audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)

      // 1. TrashSoundEffects: OnCompletionListener/OnErrorListener run release() strictly on the
      // background
      // executor (never on the listener caller thread) and at most once even if playNow() already
      // replaced activePlayer.
      val queuedTasks = ArrayDeque<Runnable>()
      TrashSoundEffects.executorOverride =
        java.util.concurrent.Executor { r -> queuedTasks.addLast(r) }

      val releaseCounts = java.util.IdentityHashMap<MediaPlayer, Int>()
      val completionListeners =
        java.util.IdentityHashMap<MediaPlayer, MediaPlayer.OnCompletionListener>()
      val created = mutableListOf<MediaPlayer>()
      var failOnStart = false

      val factory: (Context, android.media.AudioAttributes) -> MediaPlayer = { _, _ ->
        object : MediaPlayer() {
            override fun setOnCompletionListener(listener: OnCompletionListener?) {
              if (listener != null) completionListeners[this] = listener
            }

            override fun setOnErrorListener(listener: OnErrorListener?) {}

            override fun start() {
              if (failOnStart) throw IllegalStateException("AudioTrack init failed")
            }

            override fun stop() {}

            override fun release() {
              releaseCounts[this] = (releaseCounts[this] ?: 0) + 1
              super.release()
            }
          }
          .also { created += it }
      }

      assertTrue(TrashSoundEffects.playNow(ctx, factory))
      val p1 = created[0]
      assertEquals(0, releaseCounts[p1] ?: 0)

      // Replace p1 via rapid second playNow(), THEN fire p1's late main-Looper OnCompletionListener
      assertTrue(TrashSoundEffects.playNow(ctx, factory))
      val p2 = created[1]
      assertEquals("playNow replacement must release p1 once", 1, releaseCounts[p1])
      completionListeners[p1]!!.onCompletion(p1)
      while (queuedTasks.isNotEmpty()) queuedTasks.removeFirst().run()
      assertEquals(
        "Late OnCompletionListener for replaced player must NOT double-release p1",
        1,
        releaseCounts[p1],
      )

      // Firing OnCompletionListener for current player p2 clears activePlayer immediately and
      // defers mp.release() to executor
      completionListeners[p2]!!.onCompletion(p2)
      assertFalse(TrashSoundEffects.hasActivePlayerForTest())
      assertEquals(
        "mp.release() must not run synchronously on the main-Looper listener callback",
        0,
        releaseCounts[p2] ?: 0,
      )
      assertEquals(1, queuedTasks.size)
      queuedTasks.removeFirst().run()
      assertEquals("mp.release() must run once on background executor", 1, releaseCounts[p2])

      // start() throwing must immediately clear activePlayer and release the failed MediaPlayer
      failOnStart = true
      assertFalse(TrashSoundEffects.playNow(ctx, factory))
      val p3 = created[2]
      assertFalse(
        "Failed start() must not leave activePlayer retained",
        TrashSoundEffects.hasActivePlayerForTest(),
      )
      assertEquals("Failed start() must immediately release player once", 1, releaseCounts[p3])

      // 2. Nested `<primary>/LinuxFiles` root must use `<primary>/.trash-storage/LinuxFiles/...`
      // rather than a split nested bin
      val primaryDir = File(sandbox, "primary").apply { mkdirs() }
      val nestedLinuxFiles = File(primaryDir, "LinuxFiles").apply { mkdirs() }
      val linuxScript =
        File(nestedLinuxFiles, "project/build.sh").apply {
          parentFile!!.mkdirs()
          writeText("#!/bin/sh")
        }
      val sdDir = File(sandbox, "sdcard").apply { mkdirs() }
      val sdFile =
        File(sdDir, "Music/song.ogg").apply {
          parentFile!!.mkdirs()
          writeText("ogg")
        }
      val nestedTrash =
        TrashManager(
          root = File(primaryDir, TrashManager.TRASH_DIR_NAME),
          volumeRootsProvider = { listOf(nestedLinuxFiles.path, primaryDir.path, sdDir.path) },
        )
      val trashedLinux = nestedTrash.moveToTrash(listOf(linuxScript.path)).single()
      assertTrue(
        "File under <primary>/LinuxFiles must go to <primary>/.trash-storage/LinuxFiles, got ${trashedLinux.trashed}",
        trashedLinux.trashed.startsWith(
          File(primaryDir, "${TrashManager.TRASH_DIR_NAME}/LinuxFiles/project/").path,
        ),
      )
      assertFalse(
        "Must never create split <primary>/LinuxFiles/.trash-storage bin",
        File(nestedLinuxFiles, TrashManager.TRASH_DIR_NAME).exists(),
      )

      // Even if primary root is a symlink, trashing strictly on a secondary volume checks targetBin
      // rather than failing unconditionally on primary root
      File(primaryDir, TrashManager.TRASH_DIR_NAME).deleteRecursively()
      val dummyTarget = File(sandbox, "dummy_link_target").apply { mkdirs() }
      Files.createSymbolicLink(
        File(primaryDir, TrashManager.TRASH_DIR_NAME).toPath(),
        dummyTarget.toPath(),
      )
      val movedSd = nestedTrash.moveToTrash(listOf(sdFile.path)).single()
      assertTrue(movedSd.trashed.startsWith(File(sdDir, TrashManager.TRASH_DIR_NAME).path))
      File(primaryDir, TrashManager.TRASH_DIR_NAME).delete()

      // 3. Android 17+ moveToTrash rejects `.` and `..` path segments before invoking
      // systemBridge.trashFile
      var bridgeCalled = false
      val strictBridge =
        object : SystemTrashBridge {
          override fun trashFile(path: String): String {
            bridgeCalled = true
            return path
          }
        }
      val api37Trash =
        TrashManager(
          root = File(primaryDir, TrashManager.TRASH_DIR_NAME),
          systemBridge = strictBridge,
          sdkIntProvider = { 37 },
        )
      val realDoc =
        File(primaryDir, "Docs/a.txt").apply {
          parentFile!!.mkdirs()
          writeText("a")
        }
      assertTrue(
        runCatching { api37Trash.moveToTrash(listOf("${primaryDir.path}/Docs/../Docs/a.txt")) }
          .isFailure,
      )
      assertTrue(
        runCatching { api37Trash.moveToTrash(listOf("${primaryDir.path}/Docs/./a.txt")) }.isFailure,
      )
      assertFalse(
        "systemBridge.trashFile must never be called with uncollapsed '.' or '..' segments",
        bridgeCalled,
      )
      assertTrue(realDoc.isFile)

      // 4. empty() treats a null post-delete bin.list() (transient I/O or unmount error) as an
      // unverified failure and skips onEmptyTrash
      var onEmptyCalled = false
      val emptyBridge =
        object : SystemTrashBridge {
          override fun onEmptyTrash(trashRootPath: String) {
            onEmptyCalled = true
          }
        }
      val flakyDir = File(sandbox, "flaky_bin").apply { mkdirs() }
      val flakyItem = File(flakyDir, ".trashed-1900000000-temp.txt").apply { writeText("x") }
      assertTrue(flakyItem.isFile)
      val flakyBinFile =
        object : File(flakyDir.path) {
          override fun list(): Array<String>? = null
        }
      val flakyTrash = TrashManager(root = flakyBinFile, systemBridge = emptyBridge)
      val emptyErr = runCatching { flakyTrash.empty() }.exceptionOrNull()
      assertFalse(
        "First listFiles() pass should have deleted flakyItem before post-check failed",
        flakyItem.exists(),
      )
      assertTrue(
        "empty() must throw IOException when post-delete bin.list() returns null, got $emptyErr",
        emptyErr is java.io.IOException,
      )
      assertFalse(
        "onEmptyTrash must not wipe MediaStore rows when post-delete bin.list() returns null",
        onEmptyCalled,
      )
    } finally {
      TrashSoundEffects.executorOverride = prevExec
      audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, prevMusicVol, 0)
      audioManager.ringerMode = prevRinger
      sandbox.deleteRecursively()
    }
  }
}
