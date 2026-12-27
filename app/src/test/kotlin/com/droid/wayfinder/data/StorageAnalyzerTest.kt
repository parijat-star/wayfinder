// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StorageAnalyzerTest {
  @get:Rule val tmp = TemporaryFolder()

  @Test
  fun aggregatesHierarchySizesAndSortsChildrenDescending() {
    val root = tmp.newFolder("storage")
    val dcim = File(root, "DCIM/Camera").apply { mkdirs() }
    val downloads = File(root, "Download").apply { mkdirs() }
    val docs = File(root, "Documents").apply { mkdirs() }

    File(dcim, "video_4k.mp4").writeBytes(ByteArray(5_000))
    File(dcim, "photo.jpg").writeBytes(ByteArray(1_500))
    File(downloads, "archive.zip").writeBytes(ByteArray(3_000))
    File(docs, "notes.txt").writeBytes(ByteArray(400))
    File(root, "readme.md").writeBytes(ByteArray(100))

    val progressEvents = mutableListOf<CleanScanProgress>()
    val snapshot =
      StorageAnalyzer.scan(
        rootPath = root.path,
        includeHidden = true,
        spaceProvider = { FsSpace(free = 20_000L, total = 50_000L) },
        trashSummaryProvider = { 800L to 2 },
        appCacheBytesProvider = { 250L },
        onProgress = { progressEvents += it },
      )

    assertEquals(10_000L, snapshot.scannedBytes)
    assertEquals(5, snapshot.rootNode.fileCount)
    assertEquals(5, snapshot.files.size)
    assertEquals(50_000L, snapshot.totalVolumeBytes)
    assertEquals(20_000L, snapshot.freeVolumeBytes)
    assertEquals(30_000L, snapshot.usedVolumeBytes)
    assertEquals(20_000L, snapshot.systemAndOtherBytes)
    assertEquals(800L, snapshot.trashBytes)
    assertEquals(2, snapshot.trashItemCount)
    assertEquals(250L, snapshot.appCacheBytes)
    assertTrue("Expected at least one progress callback", progressEvents.isNotEmpty())

    // Top-level children must be sorted descending by recursive byte total:
    // DCIM (6,500) -> Download (3,000) -> Documents (400) -> readme.md (100)
    val childNames = snapshot.rootNode.children.map { it.name }
    assertEquals(listOf("DCIM", "Download", "Documents", "readme.md"), childNames)
    assertEquals(6_500L, snapshot.rootNode.children[0].size)
    assertEquals(3_000L, snapshot.rootNode.children[1].size)

    // Top-group directory attribution for nested files
    val videoScanned = snapshot.files.single { it.name == "video_4k.mp4" }
    assertEquals(File(root, "DCIM").path, videoScanned.topGroupDir)
    val rootScanned = snapshot.files.single { it.name == "readme.md" }
    assertEquals("", rootScanned.topGroupDir)

    // Drill-down directory lookup
    val cameraNode = snapshot.rootNode.findDirNode(dcim.path)
    assertNotNull(cameraNode)
    assertEquals(6_500L, cameraNode!!.size)
    assertEquals(listOf("video_4k.mp4", "photo.jpg"), cameraNode.children.map { it.name })
  }

  @Test
  fun skipsSymlinksTrashPrivateDirsRestrictedAndroidSubdirsAndRespectsHiddenFlag() {
    val root = tmp.newFolder("storage")
    val outside =
      tmp.newFolder("outside").apply {
        File(this, "secret.bin").writeBytes(ByteArray(9_999))
      }
    val trashDir = File(root, ".Wayfinder-Trash/slot1").apply { mkdirs() }
    File(trashDir, "trashed.mp4").writeBytes(ByteArray(4_000))

    val hiddenCache = File(root, ".thumbnails").apply { mkdirs() }
    File(hiddenCache, "thumb1.jpg").writeBytes(ByteArray(2_000))
    File(root, ".hidden_root_file").writeBytes(ByteArray(500))

    val androidData = File(root, "Android/data/com.example.app").apply { mkdirs() }
    File(androidData, "sandbox.dat").writeBytes(ByteArray(7_000))
    val androidMedia = File(root, "Android/media/com.whatsapp").apply { mkdirs() }
    File(androidMedia, "shared_clip.mp4").writeBytes(ByteArray(1_200))

    val privateDir = File(root, "PrivateSandbox").apply { mkdirs() }
    File(privateDir, "token.json").writeBytes(ByteArray(600))

    val visibleDir = File(root, "Pictures").apply { mkdirs() }
    File(visibleDir, "pic.png").writeBytes(ByteArray(1_000))

    // Create symlinks to outside file and cyclic directory
    runCatching {
      Files.createSymbolicLink(
        File(visibleDir, "link_to_secret.bin").toPath(),
        File(outside, "secret.bin").toPath(),
      )
      Files.createSymbolicLink(
        File(visibleDir, "cycle_loop").toPath(),
        root.toPath(),
      )
    }

    val withHidden =
      StorageAnalyzer.scan(
        rootPath = root.path,
        includeHidden = true,
        privateDirs = listOf(privateDir.path),
        skipPath = { p -> FsPath.isWithin(File(root, ".Wayfinder-Trash").path, p) },
      )
    // Expected: Pictures/pic.png (1000) + Android/media/.../shared_clip.mp4 (1200) +
    // .thumbnails/thumb1.jpg (2000) + .hidden_root_file (500) = 4700
    assertEquals(4_700L, withHidden.scannedBytes)
    assertFalse(withHidden.files.any { it.name == "secret.bin" || it.name == "link_to_secret.bin" })
    assertFalse(withHidden.files.any { it.name == "trashed.mp4" })
    assertFalse(withHidden.files.any { it.name == "sandbox.dat" })
    assertFalse(withHidden.files.any { it.name == "token.json" })
    assertTrue(withHidden.files.any { it.name == "thumb1.jpg" })
    assertTrue(withHidden.files.any { it.name == "shared_clip.mp4" })

    val withoutHidden =
      StorageAnalyzer.scan(
        rootPath = root.path,
        includeHidden = false,
        privateDirs = listOf(privateDir.path),
        skipPath = { p -> FsPath.isWithin(File(root, ".Wayfinder-Trash").path, p) },
      )
    // Expected without hidden: Pictures/pic.png (1000) + Android/media/.../shared_clip.mp4 (1200) =
    // 2200
    assertEquals(2_200L, withoutHidden.scannedBytes)
    assertFalse(
      withoutHidden.files.any { it.name == "thumb1.jpg" || it.name == ".hidden_root_file" },
    )
  }

  @Test
  fun withoutPathsPrunesFilesAndSubtreesAndRecomputesSizesImmutable() {
    val root = tmp.newFolder("storage")
    val movies = File(root, "Movies").apply { mkdirs() }
    val clipA = File(movies, "a.mp4").apply { writeBytes(ByteArray(4_000)) }
    val clipB = File(movies, "b.mp4").apply { writeBytes(ByteArray(1_000)) }
    val downloads = File(root, "Download").apply { mkdirs() }
    File(downloads, "old.apk").apply { writeBytes(ByteArray(2_500)) }

    val initial = StorageAnalyzer.scan(rootPath = root.path)
    assertEquals(7_500L, initial.scannedBytes)

    val afterPruning =
      initial.withoutPaths(
        removedPaths = setOf(clipA.path, downloads.path),
        newTrashBytes = 6_500L,
        newTrashItemCount = 2,
      )

    assertEquals(1_000L, afterPruning.scannedBytes)
    assertEquals(1, afterPruning.files.size)
    assertEquals(clipB.path, afterPruning.files.single().path)
    assertNull(afterPruning.rootNode.findDirNode(downloads.path))
    assertEquals(1_000L, afterPruning.rootNode.findDirNode(movies.path)?.size)
    assertEquals(6_500L, afterPruning.trashBytes)
    assertEquals(2, afterPruning.trashItemCount)
  }

  @Test
  fun measureAndClearSafeAppCachePreservesEncryptedSessionSubdirs() {
    val cacheDir = tmp.newFolder("cache")
    val thumbs = File(cacheDir, "thumbs").apply { mkdirs() }
    File(thumbs, "t1.jpg").writeBytes(ByteArray(1_200))
    val remoteOpen = File(cacheDir, "remote-open/abc").apply { mkdirs() }
    File(remoteOpen, "doc.pdf").writeBytes(ByteArray(2_800))

    val encSession = File(cacheDir, "zip-open/enc/active-session").apply { mkdirs() }
    val secretFile = File(encSession, "secret.txt").apply { writeBytes(ByteArray(900)) }

    val measured = StorageAnalyzer.measureClearableAppCache(cacheDir)
    assertEquals(4_000L, measured)

    val cleared = StorageAnalyzer.clearSafeAppCache(cacheDir)
    assertEquals(4_000L, cleared)
    assertEquals(0L, StorageAnalyzer.measureClearableAppCache(cacheDir))
    assertTrue("Active encrypted session staging must remain untouched", secretFile.isFile)
  }
}
