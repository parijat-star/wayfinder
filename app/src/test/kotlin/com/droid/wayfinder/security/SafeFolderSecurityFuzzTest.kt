// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import com.droid.wayfinder.R
import com.droid.wayfinder.WayfinderFileProvider
import com.droid.wayfinder.data.ColorTag
import com.droid.wayfinder.data.DirectoryIndex
import com.droid.wayfinder.data.DirectorySource
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.IndexedDirectory
import com.droid.wayfinder.data.Marks
import com.droid.wayfinder.data.OutboundDragResolver
import com.droid.wayfinder.data.SafeFolderAuth
import com.droid.wayfinder.data.SafeFolderDragGrantRegistry
import com.droid.wayfinder.data.SafeFolderManager
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.selectionToolbarState
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafeFolderSecurityFuzzTest {

  @get:Rule val temp = TemporaryFolder()

  private lateinit var context: Context
  private lateinit var sharedStorage: File
  private lateinit var manager: SafeFolderManager

  @Before
  fun setUp() {
    runCatching {
      val field = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
      (field.get(null) as? MutableMap<*, *>)?.clear()
    }
    context = ApplicationProvider.getApplicationContext()
    sharedStorage = temp.newFolder("shared")
    SafeFolderDragGrantRegistry.clearForTesting()
    SafeFolderManager.clearInstancesForTesting()
    OutboundDragResolver.invalidateCache()
    val vaultDir = File(context.filesDir, SafeFolderManager.VAULT_DIR_NAME)
    vaultDir.deleteRecursively()
    manager = SafeFolderManager(vaultDir, freeSpaceHeadroomBytes = 0L)
  }

  @Test
  fun pathTraversalNulBytesAndForgedSlotIdsNeverEscapeVault() {
    val hostilePaths =
      listOf(
        "safe://../shared_prefs/safe_folder_auth.xml",
        "safe://slot_${"0".repeat(32)}/../../safe_folder_auth.xml",
        "safe://slot_${"0".repeat(32)}/file\u0000.txt",
        "safe://slot_not_hex/secret.txt",
        "safe://slot_${"a".repeat(32)}/..%2f..",
        "safe://\\..\\secret",
        "/data/user/0/com.droid.wayfinder/files/safe_folder/items",
      )
    for (hostile in hostilePaths) {
      assertNull("Hostile path must resolve to null: $hostile", manager.resolveRegularFile(hostile))
      assertNull("Hostile stat must return null: $hostile", manager.stat(hostile))
    }
  }

  @Test
  fun topLevelAndNestedSymlinksAreRejectedBeforeAnySourceDeletion() = runBlocking {
    val outsideTarget = temp.newFile("sensitive_target.txt").apply { writeText("DO-NOT-LEAK") }
    val docs = File(sharedStorage, "Documents").apply { mkdirs() }

    // 1. Direct symlink source
    val directLink = File(docs, "link.txt")
    Files.createSymbolicLink(directLink.toPath(), outsideTarget.toPath())
    try {
      manager.moveIntoSafeFolder(listOf(directLink.path), listOf(sharedStorage.path))
      fail("Expected direct symlink to be rejected")
    } catch (_: IOException) {
      // Expected
    }
    assertTrue("Target of symlink must remain untouched", outsideTarget.exists())
    assertTrue(
      "Symlink itself must not be deleted on rejected move",
      Files.isSymbolicLink(directLink.toPath()),
    )

    // 2. Folder containing a nested symlink alongside a real file
    val folderWithLink = File(docs, "MixedFolder").apply { mkdirs() }
    val realChild = File(folderWithLink, "legit.txt").apply { writeText("KeepMeSafe") }
    Files.createSymbolicLink(
      File(folderWithLink, "nested_link.txt").toPath(),
      outsideTarget.toPath(),
    )

    try {
      manager.moveIntoSafeFolder(listOf(folderWithLink.path), listOf(sharedStorage.path))
      fail("Expected folder containing nested symlink to be rejected")
    } catch (_: IOException) {
      // Expected
    }
    assertTrue("Legitimate sibling file must remain intact when move aborts", realChild.isFile)
    assertEquals("KeepMeSafe", realChild.readText())
    assertTrue(
      "Vault must remain empty after aborted move",
      manager.list(FsPath.SAFE_ROOT).isEmpty(),
    )
  }

  @Test
  fun tamperedMetadataOriginCannotWriteOutsideAllowedRestoreRoots() = runBlocking {
    val docs = File(sharedStorage, "Documents").apply { mkdirs() }
    val fallback = File(sharedStorage, "Download").apply { mkdirs() }
    val src = File(docs, "note.txt").apply { writeText("Confidential") }

    val moved = manager.moveIntoSafeFolder(listOf(src.path), listOf(sharedStorage.path)).single()
    val slotId = moved.safePath.removePrefix(FsPath.SAFE_ROOT).substringBefore('/')
    val metaFile = File(manager.itemsDir, "$slotId/.meta")

    // Tamper .meta origPath to point into /data/data app-private shared_prefs!
    val forgedTarget = File(context.applicationInfo.dataDir, "shared_prefs/forged.txt").path
    metaFile.writeText(
      """{"v":1,"rootName":"note.txt","origPath":"$forgedTarget","addedAtMs":1,"origModifiedMs":1,"isDir":false}""",
    )

    val restored =
      manager
        .moveOutOfSafeFolder(
          safePaths = listOf(moved.safePath),
          fallbackDir = fallback,
          validRestoreRoots = listOf(sharedStorage.path),
        )
        .single()

    assertTrue(
      "Tampered origin outside validRestoreRoots must fall back to Download",
      restored.usedFallbackDir,
    )
    assertEquals(File(fallback, "note.txt").path, restored.restoredPath)
    assertFalse("Forged private target must never be created", File(forgedTarget).exists())
  }

  @Test
  fun indexesMarksSettingsAndSelectionActionsNeverExposeSafeFolderItems() {
    // 1. DirectoryIndex rejects virtual safe:// and app-private safe_folder paths,
    //    while NOT falsely excluding an ordinary public folder named "safe_folder" (L3).
    val publicSafeNamedDir = File(sharedStorage, "safe_folder").path
    val idx =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(FsPath.SAFE_ROOT, "Safe Folder", source = DirectorySource.VIRTUAL),
          IndexedDirectory(
            "safe://slot_${"b".repeat(32)}/Taxes",
            "Taxes",
            source = DirectorySource.VISITED,
          ),
          IndexedDirectory(manager.rootDir.path, "safe_folder", source = DirectorySource.INDEXED),
          IndexedDirectory(
            File(sharedStorage, "Documents").path,
            "Documents",
            source = DirectorySource.STANDARD,
          ),
          IndexedDirectory(publicSafeNamedDir, "safe_folder", source = DirectorySource.INDEXED),
        ),
      )
    assertEquals(2, idx.entriesByPath.size)
    assertTrue(idx.entriesByPath.containsKey(FsPath.normalize(publicSafeNamedDir)))
    assertFalse(idx.entriesByPath.containsKey(FsPath.normalize(manager.rootDir.path)))
    assertTrue(idx.suggest("Taxes", emptyMap()).isEmpty())

    // 2. Marks.removePathsWithin scrubs both direct files and nested folder children.
    val marks =
      Marks()
        .toggleStar(
          listOf("/storage/emulated/0/Docs/secret.pdf", "/storage/emulated/0/Keep/public.pdf"),
        )
        .toggleTag(listOf("/storage/emulated/0/Docs/Sub/deep.txt"), ColorTag.entries.first())
    val scrubbed = marks.removePathsWithin(listOf("/storage/emulated/0/Docs"))
    assertFalse(scrubbed.isStarred("/storage/emulated/0/Docs/secret.pdf"))
    assertTrue(scrubbed.isStarred("/storage/emulated/0/Keep/public.pdf"))
    assertTrue(scrubbed.tagsOf("/storage/emulated/0/Docs/Sub/deep.txt").isEmpty())

    // 3. Settings.tabs never persists safe:// tabs across process restarts.
    val settings = Settings(context)
    settings.tabs =
      listOf(
        "/storage/emulated/0/Download",
        FsPath.SAFE_ROOT,
        "safe://slot_${"c".repeat(32)}/Taxes",
      )
    assertEquals(listOf("/storage/emulated/0/Download"), settings.tabs)

    // 4. SelectionToolbarState blocks Share inside Safe Folder while enabling Move out of Safe
    // Folder.
    val safeEntry =
      FileEntry("safe://slot_${"d".repeat(32)}/photo.jpg", "photo.jpg", isDir = false, size = 100L)
    val toolbar = selectionToolbarState(FsPath.SAFE_ROOT, listOf(safeEntry))
    assertTrue(toolbar.inSafeFolder)
    assertFalse("External Share must never be enabled inside Safe Folder", toolbar.canShare)
    assertTrue(toolbar.canMoveOutOfSafeFolder)
    assertFalse(toolbar.canMoveToSafeFolder)
  }

  @Test
  fun outboundDragAndFileProviderEnforceUnlockedReadOnlyAccessAndBackupExclusion() = runBlocking {
    val docs = File(sharedStorage, "Documents").apply { mkdirs() }
    val secretFile = File(docs, "diagram.png").apply { writeText("PNG-DATA") }
    val moved =
      manager.moveIntoSafeFolder(listOf(secretFile.path), listOf(sharedStorage.path)).single()

    // 1. Locked Safe Folder: OutboundDragResolver must NOT mint any content:// URI or drag grant!
    val lockedPayload =
      OutboundDragResolver.buildPayload(
        ctx = context,
        paths = listOf(moved.safePath),
        safeFolderUnlocked = false,
      )
    assertNotNull(lockedPayload)
    assertFalse(
      "Locked Safe Folder must never mint content:// URIs",
      lockedPayload!!.hasContentUris,
    )

    // 2. Unlocked Safe Folder: OutboundDragResolver mints a read-only safe_drag URI (never
    // writable, never cached).
    val unlockedPayload =
      OutboundDragResolver.buildPayload(
        ctx = context,
        paths = listOf(moved.safePath),
        safeFolderUnlocked = true,
      )
    assertNotNull(unlockedPayload)
    assertTrue(
      "Unlocked user-initiated drag must carry read-only content:// URI",
      unlockedPayload!!.hasContentUris,
    )
    assertFalse(
      "Safe Folder drag URI must never advertise write grant",
      unlockedPayload.allWritable,
    )
    assertFalse(
      "Safe Folder drag URI must not mark desktopHomeScreenCompatible",
      unlockedPayload.desktopHomeScreenCompatible,
    )

    val uri: Uri = unlockedPayload.clipData.getItemAt(0).uri
    assertEquals(SafeFolderDragGrantRegistry.SAFE_DRAG_PATH_SEGMENT, uri.pathSegments.firstOrNull())

    // 3. WayfinderFileProvider enforces COLUMN_FLAGS == 0 (no FLAG_SUPPORTS_WRITE) and rejects
    // write modes.
    val providerInfo =
      context.packageManager.resolveContentProvider("${context.packageName}.fileprovider", 0)!!
    val provider =
      Robolectric.buildContentProvider(WayfinderFileProvider::class.java).create(providerInfo).get()
    provider.query(uri, null, null, null, null).use { cursor ->
      assertTrue(cursor.moveToFirst())
      val flagsIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
      assertEquals("safe_drag must never advertise FLAG_SUPPORTS_WRITE", 0, cursor.getInt(flagsIdx))
    }
    for (writeMode in listOf("w", "rw", "wt", "wa", "rwt")) {
      try {
        provider.openFile(uri, writeMode)?.close()
        fail("Expected SecurityException for mode=$writeMode on safe_drag URI")
      } catch (_: SecurityException) {
        // Expected
      }
    }
    provider.openFile(uri, "r").use { pfd: ParcelFileDescriptor? ->
      assertNotNull(pfd)
    }

    // 4. Revoking grants on re-lock / reset immediately clears the registry.
    val physical = manager.resolveRegularFile(moved.safePath)!!
    assertTrue(SafeFolderDragGrantRegistry.isExternalReadAllowed(physical))
    SafeFolderDragGrantRegistry.revokeAll(context)
    assertFalse(SafeFolderDragGrantRegistry.isExternalReadAllowed(physical))

    // 5. Verify backup_rules.xml and data_extraction_rules.xml exclude safe_folder_auth.xml and
    // filesDir.
    val backupXml = readXmlAttrs(R.xml.backup_rules)
    val extractionXml = readXmlAttrs(R.xml.data_extraction_rules)
    assertTrue(backupXml.contains(SafeFolderAuth.PREFS_NAME + ".xml"))
    assertTrue(extractionXml.contains(SafeFolderAuth.PREFS_NAME + ".xml"))
  }

  private fun readXmlAttrs(resId: Int): String {
    val sb = StringBuilder()
    context.resources.getXml(resId).use { parser ->
      var ev = parser.eventType
      while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
        for (i in 0 until parser.attributeCount) {
          sb.append(parser.getAttributeValue(i)).append(' ')
        }
        ev = parser.next()
      }
    }
    return sb.toString()
  }
}
