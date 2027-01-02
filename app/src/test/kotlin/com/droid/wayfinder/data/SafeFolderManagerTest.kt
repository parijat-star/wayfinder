// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SafeFolderManagerTest {

  @get:Rule val temp = TemporaryFolder()

  private lateinit var storageRoot: File
  private lateinit var downloadsDir: File
  private lateinit var docsDir: File
  private lateinit var vaultRoot: File
  private var simulatedAvailableBytes: Long = 1024L * 1024L * 1024L

  @Before
  fun setUp() {
    storageRoot = temp.newFolder("shared_storage")
    downloadsDir = File(storageRoot, "Download").apply { mkdirs() }
    docsDir = File(storageRoot, "Documents").apply { mkdirs() }
    vaultRoot = File(temp.newFolder("app_files"), SafeFolderManager.VAULT_DIR_NAME)
    simulatedAvailableBytes = 1024L * 1024L * 1024L
    SafeFolderDragGrantRegistry.clearForTesting()
  }

  private fun newManager(headroomBytes: Long = 1024L): SafeFolderManager =
    SafeFolderManager(
      rootDir = vaultRoot,
      usableSpaceProvider = { simulatedAvailableBytes },
      freeSpaceHeadroomBytes = headroomBytes,
    )

  @Test
  fun moveSingleFilesAndDuplicateNamesInAndOutPreservesContentsAndDisambiguatesCollisions() =
    runBlocking {
      val manager = newManager()
      val fileA = File(docsDir, "passport.pdf").apply { writeText("Passport-From-Docs") }
      val fileB = File(downloadsDir, "passport.pdf").apply { writeText("Passport-From-Downloads") }

      val moved =
        manager.moveIntoSafeFolder(
          sources = listOf(fileA.path, fileB.path),
          validLocalOriginRoots = listOf(storageRoot.path),
        )
      assertEquals(2, moved.size)
      assertFalse("Original Docs file must be removed after commit", fileA.exists())
      assertFalse("Original Downloads file must be removed after commit", fileB.exists())

      val listed = manager.list(FsPath.SAFE_ROOT)
      assertEquals(2, listed.size)
      assertTrue(listed.all { it.name == "passport.pdf" && FsPath.isSafe(it.path) })

      // Create a new colliding passport.pdf in Documents before restoring fileA!
      val existingCollision =
        File(docsDir, "passport.pdf").apply { writeText("New-Unrelated-File") }

      val restored =
        manager.moveOutOfSafeFolder(
          safePaths = moved.map { it.safePath },
          fallbackDir = downloadsDir,
          validRestoreRoots = listOf(storageRoot.path),
        )
      assertEquals(2, restored.size)
      assertTrue(
        "Safe Folder must be empty after moving everything out",
        manager.list(FsPath.SAFE_ROOT).isEmpty(),
      )

      // Existing collision in Docs must remain untouched, and restored fileA must disambiguate to
      // "passport (1).pdf".
      assertEquals("New-Unrelated-File", existingCollision.readText())
      val disambiguated = File(docsDir, "passport (1).pdf")
      assertTrue("Expected collision-free passport (1).pdf in Documents", disambiguated.isFile)
      assertEquals("Passport-From-Docs", disambiguated.readText())

      val restoredB = File(downloadsDir, "passport.pdf")
      assertTrue(restoredB.isFile)
      assertEquals("Passport-From-Downloads", restoredB.readText())
    }

  @Test
  fun moveNestedFolderTreePreservesHierarchyBreadcrumbsAndRestoresMissingParents() = runBlocking {
    val manager = newManager()
    val taxesRoot = File(docsDir, "Taxes 2026").apply { mkdirs() }
    val federalDir = File(taxesRoot, "Federal").apply { mkdirs() }
    File(taxesRoot, "summary.txt").writeText("Total: 100")
    File(federalDir, "w2.pdf").writeText("W2-Payload-Bytes")

    val moved =
      manager.moveIntoSafeFolder(
        sources = listOf(taxesRoot.path),
        validLocalOriginRoots = listOf(storageRoot.path),
      )
    assertEquals(1, moved.size)
    assertFalse(taxesRoot.exists())

    val topSafePath = moved.single().safePath
    assertEquals(FsPath.SAFE_ROOT, FsPath.parent(topSafePath))
    val innerChildren = manager.list(topSafePath)
    assertEquals(setOf("Federal", "summary.txt"), innerChildren.map { it.name }.toSet())

    val federalSafe = innerChildren.first { it.name == "Federal" }.path
    val w2Safe = manager.list(federalSafe).single().path
    val crumbs = FsPath.breadcrumbs(w2Safe, mapOf(FsPath.SAFE_ROOT to "Safe Folder"))
    assertEquals(listOf("Safe Folder", "Taxes 2026", "Federal", "w2.pdf"), crumbs.map { it.first })
    assertEquals(
      "Safe Folder/Taxes 2026/Federal/w2.pdf",
      FsPath.friendlyPath(w2Safe, mapOf(FsPath.SAFE_ROOT to "Safe Folder")),
    )

    // Delete Documents directory completely before restoring — moveOut must recreate missing parent
    // safely.
    assertTrue(FileInfo.deleteTree(docsDir))
    assertFalse(docsDir.exists())

    val restored =
      manager.moveOutOfSafeFolder(
        safePaths = listOf(topSafePath),
        fallbackDir = downloadsDir,
        validRestoreRoots = listOf(storageRoot.path),
      )
    assertEquals(1, restored.size)
    assertFalse(restored.single().usedFallbackDir)
    assertEquals("Total: 100", File(docsDir, "Taxes 2026/summary.txt").readText())
    assertEquals("W2-Payload-Bytes", File(docsDir, "Taxes 2026/Federal/w2.pdf").readText())
  }

  @Test
  fun insufficientSpaceAbortsBeforeTouchingSourceFiles() = runBlocking {
    val manager = newManager(headroomBytes = 4096L)
    val secret = File(docsDir, "large.bin").apply { writeBytes(ByteArray(8192) { 0x5A }) }
    simulatedAvailableBytes = 2048L

    try {
      manager.moveIntoSafeFolder(
        sources = listOf(secret.path),
        validLocalOriginRoots = listOf(storageRoot.path),
      )
      fail("Expected SafeFolderInsufficientSpaceException")
    } catch (_: SafeFolderInsufficientSpaceException) {
      // Expected
    }

    assertTrue("Original file must remain untouched when space is insufficient", secret.isFile)
    assertEquals(8192L, secret.length())
    assertTrue(manager.list(FsPath.SAFE_ROOT).isEmpty())
  }

  @Test
  fun orphanedStagingSlotsAreIgnoredAndCleanedUpOnStartupRecovery() {
    val manager = newManager()
    val orphanSlot = File(manager.itemsDir, "slot_" + "a".repeat(32)).apply { mkdirs() }
    File(orphanSlot, ".staging").writeText("staging")
    val payload = File(orphanSlot, "payload").apply { mkdirs() }
    File(payload, "partial.dat").writeText("incomplete")

    assertTrue(
      "Uncommitted .staging slot must never appear in list()",
      manager.list(FsPath.SAFE_ROOT).isEmpty(),
    )
    manager.recoverIncompleteTransfers()
    assertFalse("Orphaned .staging slot directory must be removed by recovery", orphanSlot.exists())
  }

  @Test
  fun safeFileSystemBlocksEveryOperationWhenLockedAndWorksWithFileOperationsWhenUnlocked() =
    runBlocking {
      val manager = newManager()
      var unlocked = false
      val safeFs = SafeFileSystem(manager, isUnlocked = { unlocked })
      val repo =
        FileRepository(
          local = LocalFileSystem(),
          smb = LocalFileSystem(),
          trash = null,
          byScheme = mapOf("safe" to safeFs),
        )
      val ops = FileOperations(repo)

      // While locked, listing or creating inside safe:// must fail closed with
      // SafeFolderLockedException.
      try {
        repo.list(FsPath.SAFE_ROOT)
        fail("Expected SafeFolderLockedException while locked")
      } catch (_: SafeFolderLockedException) {
        // Expected
      }

      // Unlock, create a folder and file via FileRepository, copy out to shared storage, and lock
      // again.
      unlocked = true
      val folderPath = manager.mkdir("${FsPath.SAFE_ROOT}Receipts")
      val notePath = manager.createFile("$folderPath/april.txt")
      repo.fs(notePath).openOutput(notePath).useCommit { it.write("Receipt #42".toByteArray()) }
      assertEquals("Receipt #42", manager.resolveRegularFile(notePath)?.readText())

      val transfers =
        ops.transfer(
          sources = listOf(folderPath),
          destDir = downloadsDir.path,
          move = false,
          conflict = Conflict.KeepBoth,
          onProgress = {},
        )
      assertEquals(1, transfers.size)
      assertEquals("Receipt #42", File(downloadsDir, "Receipts/april.txt").readText())

      unlocked = false
      try {
        repo.fs(notePath).openInput(notePath)
        fail("Expected SafeFolderLockedException immediately after re-locking")
      } catch (_: SafeFolderLockedException) {
        // Expected
      }
    }
}
