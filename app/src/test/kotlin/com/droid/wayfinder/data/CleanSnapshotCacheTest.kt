// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.File
import java.nio.file.Files
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CleanSnapshotCacheTest {
  @get:Rule val tmp = TemporaryFolder()

  private val baseTimeMs = 1_760_000_000_000L

  @Test
  fun roundTripsSnapshotTreeAndDuplicateGroupsAndEnforcesStalenessAndExpiry() {
    val storageRoot = tmp.newFolder("storage")
    val cacheDir = tmp.newFolder("cache")
    val moviesDir = File(storageRoot, "Movies").apply { mkdirs() }
    val docsDir = File(storageRoot, "Documents").apply { mkdirs() }
    val hiddenDir = File(storageRoot, ".secret").apply { mkdirs() }

    val mkvFile =
      File(moviesDir, "feature_film.mkv").apply {
        writeBytes(ByteArray(32_000) { (it and 0xFF).toByte() })
        setLastModified(baseTimeMs - 3_600_000L)
      }
    val dupPayload = ByteArray(12_000).also { Random(99L).nextBytes(it) }
    val origDoc =
      File(docsDir, "report.pdf").apply {
        writeBytes(dupPayload)
        setLastModified(baseTimeMs - 86_400_000L)
      }
    val copyDoc =
      File(docsDir, "report (1).pdf").apply {
        writeBytes(dupPayload)
        setLastModified(baseTimeMs - 1_800_000L)
      }
    File(hiddenDir, ".note.txt").apply {
      writeBytes(ByteArray(512))
      setLastModified(baseTimeMs - 600_000L)
    }

    val snapshot =
      StorageAnalyzer.scan(
        rootPath = storageRoot.path,
        includeHidden = true,
        spaceProvider = { FsSpace(free = 40_000_000_000L, total = 128_000_000_000L) },
        trashSummaryProvider = { 4_096L to 2 },
        appCacheBytesProvider = { 8_192L },
        nowMs = baseTimeMs,
      )
    val index = CleanRecommendations.buildCandidateIndex(snapshot = snapshot, nowMs = baseTimeMs)
    assertEquals(1, index.duplicateGroups.size)

    assertTrue(CleanSnapshotCache.save(cacheDir, snapshot, index.duplicateGroups))

    // 1. Fresh load (5 minutes later): valid cache, recommendations are NOT stale
    val loadedFresh =
      CleanSnapshotCache.load(
        baseCacheDir = cacheDir,
        rootPath = storageRoot.path,
        includeHidden = true,
        nowMs = baseTimeMs + 5 * 60_000L,
      )
    assertNotNull(loadedFresh)
    assertFalse(loadedFresh!!.areRecommendationsStale(baseTimeMs + 5 * 60_000L))
    assertFalse(loadedFresh.isExpired(baseTimeMs + 5 * 60_000L))

    val restoredSnap = loadedFresh.snapshot
    assertEquals(snapshot.scannedBytes, restoredSnap.scannedBytes)
    assertEquals(snapshot.rootNode.fileCount, restoredSnap.rootNode.fileCount)
    assertEquals(snapshot.files.map { it.path }.toSet(), restoredSnap.files.map { it.path }.toSet())
    assertEquals(FileKind.Video, restoredSnap.files.single { it.path == mkvFile.path }.kind)
    assertEquals(4_096L, restoredSnap.trashBytes)
    assertEquals(2, restoredSnap.trashItemCount)
    assertEquals(8_192L, restoredSnap.appCacheBytes)
    assertEquals(128_000_000_000L, restoredSnap.volumeSpace?.total)
    assertNotNull(restoredSnap.rootNode.findDirNode(moviesDir.path))
    assertEquals(1, loadedFresh.duplicateGroups.size)
    assertEquals(origDoc.path, loadedFresh.duplicateGroups.single().original.path)
    assertEquals(listOf(copyDoc.path), loadedFresh.duplicateGroups.single().copies.map { it.path })

    // 2. Stale-recommendations window (45 minutes later): treemap cache still loads,
    // recommendations marked stale
    val at45Min = baseTimeMs + 45 * 60_000L
    val loadedStale =
      CleanSnapshotCache.load(
        baseCacheDir = cacheDir,
        rootPath = storageRoot.path,
        includeHidden = true,
        nowMs = at45Min,
      )
    assertNotNull(loadedStale)
    assertTrue(loadedStale!!.areRecommendationsStale(at45Min))
    assertFalse(loadedStale.isExpired(at45Min))

    // 3. Different includeHidden key is isolated
    assertNull(
      CleanSnapshotCache.load(
        baseCacheDir = cacheDir,
        rootPath = storageRoot.path,
        includeHidden = false,
        nowMs = baseTimeMs + 60_000L,
      ),
    )

    // 4. Expired window (25 hours later): returns null and evicts the cache file from disk
    val at25Hours = baseTimeMs + 25 * 3_600_000L
    assertNull(
      CleanSnapshotCache.load(
        baseCacheDir = cacheDir,
        rootPath = storageRoot.path,
        includeHidden = true,
        nowMs = at25Hours,
      ),
    )
    val cleanCacheFiles = File(cacheDir, "clean-cache").listFiles().orEmpty()
    assertTrue("Expired cache file should be deleted on eviction", cleanCacheFiles.isEmpty())
  }

  @Test
  fun rejectsCorruptPayloadsAndSymlinkedCacheDirectories() {
    val storageRoot = tmp.newFolder("storage_sec")
    File(storageRoot, "a.mkv").writeBytes(ByteArray(1024))
    val snapshot = StorageAnalyzer.scan(rootPath = storageRoot.path, nowMs = baseTimeMs)

    val cacheDir = tmp.newFolder("cache_sec")
    assertTrue(CleanSnapshotCache.save(cacheDir, snapshot, emptyList()))

    // Corrupt the binary payload -> load must return null and delete the corrupt file without
    // throwing
    val binFile = File(cacheDir, "clean-cache").listFiles()!!.single()
    binFile.writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04))
    assertNull(
      CleanSnapshotCache.load(cacheDir, storageRoot.path, includeHidden = true, nowMs = baseTimeMs),
    )
    assertFalse("Corrupt cache file must be unlinked", binFile.exists())

    // Symlinked clean-cache directory must be rejected
    val outsideDir = tmp.newFolder("outside_target")
    val cacheDirWithSymlink = tmp.newFolder("cache_with_link")
    val linkSubdir = File(cacheDirWithSymlink, "clean-cache")
    val symlinkCreated = runCatching {
      Files.createSymbolicLink(linkSubdir.toPath(), outsideDir.toPath())
      true
    }
      .getOrDefault(false)
    if (symlinkCreated) {
      assertFalse(CleanSnapshotCache.save(cacheDirWithSymlink, snapshot, emptyList()))
      assertNull(
        CleanSnapshotCache.load(
          cacheDirWithSymlink,
          storageRoot.path,
          includeHidden = true,
          nowMs = baseTimeMs,
        ),
      )
    }
  }

  @Test
  fun compactsDirectoriesWithHundredsOfTinyFilesSweepsLegacyV1CachesAndPreservesExactByteTotals() {
    val storageRoot = tmp.newFolder("storage_massive_dir")
    val cacheDir = tmp.newFolder("cache_v2_migration")
    val cleanCacheSubdir = File(cacheDir, "clean-cache").apply { mkdirs() }
    val legacyV1 =
      File(cleanCacheSubdir, "scan_v1_deadbeef1234.bin").apply {
        writeBytes(ByteArray(4096) { 0x7F })
      }

    val noisyDir = File(storageRoot, "Projects/node_modules").apply { mkdirs() }
    val moviesDir = File(storageRoot, "Movies").apply { mkdirs() }
    File(moviesDir, "big_clip.mkv").writeBytes(ByteArray(20_000))
    for (i in 1..600) {
      val ext = if (i % 2 == 0) "js" else "json"
      File(noisyDir, "tiny_${i}.$ext").writeBytes(ByteArray(100))
    }

    val scanned = StorageAnalyzer.scan(rootPath = storageRoot.path, nowMs = baseTimeMs)
    assertEquals(20_000L + 600L * 100L, scanned.scannedBytes)
    assertEquals(601, scanned.rootNode.fileCount)

    val noisyNode = scanned.rootNode.findDirNode(noisyDir.path)!!
    assertTrue(
      "Directory with 600 files should compact leaf DiskNodes to <= ${StorageAnalyzer.MAX_INDIVIDUAL_FILES_PER_DIR + FileKind.entries.size}, got ${noisyNode.children.size}",
      noisyNode.children.size <=
        StorageAnalyzer.MAX_INDIVIDUAL_FILES_PER_DIR + FileKind.entries.size,
    )
    assertEquals(60_000L, noisyNode.size)
    assertEquals(600, noisyNode.fileCount)

    val idx = CleanRecommendations.buildCandidateIndex(scanned, nowMs = baseTimeMs)
    val compacted = CleanRecommendations.compactSnapshot(scanned, idx)
    assertTrue(
      "Compacted snapshot should drop non-candidate node_modules files",
      compacted.files.size < 20,
    )

    assertTrue(CleanSnapshotCache.save(cacheDir, compacted, idx.duplicateGroups))
    assertFalse("Legacy scan_v1_* file must be swept automatically", legacyV1.exists())

    val reloaded =
      CleanSnapshotCache.load(
        cacheDir,
        storageRoot.path,
        includeHidden = true,
        nowMs = baseTimeMs + 10_000L,
      )
    assertNotNull(reloaded)
    assertEquals(scanned.scannedBytes, reloaded!!.snapshot.scannedBytes)
    assertEquals(601, reloaded.snapshot.rootNode.fileCount)
    assertEquals(60_000L, reloaded.snapshot.rootNode.findDirNode(noisyDir.path)?.size)

    // Treemap ByFileType legend must still reflect exact 20,000 Video bytes + 60,000 Code bytes!
    val legend =
      TreemapLayout.computeLegend(
        reloaded.snapshot.rootNode,
        colorMode = TreemapColorMode.ByFileType,
      )
    assertEquals(60_000L, legend.single { it.kind == FileKind.Code }.bytes)
    assertEquals(20_000L, legend.single { it.kind == FileKind.Video }.bytes)
  }

  @Test
  fun enforcesChecksumIntegrityClockSkewFailClosedTrailingBytesFreshTmpAndCoalescedWithoutPaths() {
    val storageRoot = tmp.newFolder("storage_hardening")
    val cacheDir = tmp.newFolder("cache_hardening")
    val noisyDir = File(storageRoot, "Logs").apply { mkdirs() }
    // Create 140 files so some land in coalesced tail (> 128 individual files per dir)
    val created = ArrayList<File>()
    for (i in 1..140) {
      val f =
        File(noisyDir, "f_%03d.txt".format(i)).apply {
          writeBytes(ByteArray(100 + i))
          setLastModified(baseTimeMs - 5 * 86_400_000L)
        }
      created += f
    }

    val snap = StorageAnalyzer.scan(rootPath = storageRoot.path, nowMs = baseTimeMs)
    assertTrue(CleanSnapshotCache.save(cacheDir, snap, emptyList()))

    // 1. Fresh sibling .tmp file must NOT be swept while saving/loading
    val cleanCacheDir = File(cacheDir, "clean-cache")
    val activeTmp =
      File(cleanCacheDir, "scan_v3_sibling.bin.active-uuid.tmp").apply {
        writeBytes(byteArrayOf(1, 2, 3))
        setLastModified(baseTimeMs)
      }
    assertNotNull(
      CleanSnapshotCache.load(
        cacheDir,
        storageRoot.path,
        includeHidden = true,
        nowMs = baseTimeMs + 5_000L,
      ),
    )
    assertTrue("Active sibling .tmp file must not be swept", activeTmp.exists())

    // 2. Wall-clock backward skew (> 60s) fails closed (treats scan as expired/stale)
    assertEquals(Long.MAX_VALUE, CleanSnapshotCache.safeAgeMs(baseTimeMs, baseTimeMs - 120_000L))
    assertEquals(Long.MAX_VALUE, CleanSnapshotCache.safeAgeMs(0L, baseTimeMs))
    assertEquals(Long.MAX_VALUE, CleanSnapshotCache.safeAgeMs(Long.MIN_VALUE, baseTimeMs))

    // 3. Trailing byte appended after valid SHA-256 footer must be rejected & deleted
    val binFile = cleanCacheDir.listFiles()!!.single { it.name.endsWith(".bin") }
    binFile.appendBytes(byteArrayOf(0x42))
    assertNull(
      "Cache with trailing bytes must be rejected",
      CleanSnapshotCache.load(cacheDir, storageRoot.path, includeHidden = true, nowMs = baseTimeMs),
    )
    assertFalse("Tampered cache file must be unlinked", binFile.exists())

    // 4. StorageSnapshot.withoutPaths adjusts coalesced tail size & count accurately
    val smallest = created.first() // 101 bytes -> guaranteed to be in coalesced tail of 140 files
    val pruned = snap.withoutPaths(setOf(smallest.path))
    assertEquals(snap.scannedBytes - smallest.length(), pruned.scannedBytes)
    assertEquals(snap.rootNode.fileCount - 1, pruned.rootNode.fileCount)
  }
}
