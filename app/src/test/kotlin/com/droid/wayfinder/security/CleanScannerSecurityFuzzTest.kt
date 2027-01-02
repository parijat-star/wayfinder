// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import com.droid.wayfinder.data.CleanFilterOptions
import com.droid.wayfinder.data.CleanRecommendations
import com.droid.wayfinder.data.DiskNode
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.FsSpace
import com.droid.wayfinder.data.ScannedFile
import com.droid.wayfinder.data.StorageAnalyzer
import com.droid.wayfinder.data.StorageSnapshot
import com.droid.wayfinder.data.TreemapColorMode
import com.droid.wayfinder.data.TreemapLayout
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CleanScannerSecurityFuzzTest {
  @get:Rule val tmp = TemporaryFolder()

  @Test
  fun fuzzHostileRootPathsAndSymlinkEscapesNeverEscapeOrCrash() {
    val safeRoot = tmp.newFolder("safe")
    val forbiddenOutside =
      tmp.newFolder("outside_secret").apply {
        File(this, "private_key.pem").writeText("PRIVATE")
      }
    val rootLink = File(tmp.root, "symlink_root")
    runCatching {
      Files.createSymbolicLink(rootLink.toPath(), forbiddenOutside.toPath())
      Files.createSymbolicLink(File(safeRoot, "escape_dir").toPath(), forbiddenOutside.toPath())
      Files.createSymbolicLink(
        File(safeRoot, "escape_file").toPath(),
        File(forbiddenOutside, "private_key.pem").toPath(),
      )
    }

    // Symlink as scan root itself must be rejected
    val symSnap = StorageAnalyzer.scan(rootPath = rootLink.path)
    assertTrue(symSnap.files.isEmpty())

    // Symlinks inside scan root must never be traversed
    val safeSnap = StorageAnalyzer.scan(rootPath = safeRoot.path)
    assertTrue(safeSnap.files.isEmpty())

    FuzzKit.run(
      name = "StorageAnalyzer.hostileRootPaths",
      n = 500,
      gen = { r -> FuzzKit.input(r, maxLen = 64) },
      corpusInputs = FuzzKit.corpus,
    ) { rawRoot ->
      val snap =
        StorageAnalyzer.scan(
          rootPath = rawRoot,
          privateDirs = listOf("/data/data/com.droid.wayfinder", forbiddenOutside.path),
        )
      assertTrue(snap.scannedBytes >= 0L)
      assertFalse(
        snap.files.any {
          it.path.startsWith("/data/") ||
            it.path.startsWith("/proc") ||
            it.path.startsWith(forbiddenOutside.path)
        },
      )
    }
  }

  @Test
  fun fuzzRecommendationsSaturatingMathAndDuplicateOriginalInvariant() {
    FuzzKit.run(
      name = "CleanRecommendations.fuzzSnapshot",
      n = 1_500,
      gen = { r ->
        val count = r.nextInt(12)
        List(count) { idx ->
          val name = FuzzKit.input(r, maxLen = 28).ifEmpty { "f$idx" }
          val size =
            when (r.nextInt(6)) {
              0 -> 0L
              1 -> Long.MAX_VALUE / 2
              2 -> Long.MAX_VALUE
              else -> r.nextLong(0L, 500_000_000L)
            }
          val mod =
            when (r.nextInt(5)) {
              0 -> 0L
              1 -> -1000L
              2 -> Long.MAX_VALUE
              else -> r.nextLong(1L, 2_000_000_000_000L)
            }
          val dir = if (r.nextBoolean()) "/storage/Download" else "/storage/Pictures/Screenshots"
          ScannedFile(
            path = "$dir/$idx-${name.replace('/', '_')}",
            name = name,
            parentPath = dir,
            topGroupDir = dir.substringBeforeLast('/').takeIf { it != "/storage" } ?: dir,
            size = size,
            modified = mod,
            isHidden = name.startsWith('.'),
            hasHiddenAncestor = name.startsWith('.'),
            kind = FileKind.fromName(name),
          )
        }
      },
    ) { files ->
      val rootNode =
        DiskNode(
          path = "/storage",
          name = "storage",
          isDir = true,
          size = files.fold(0L) { acc, f -> StorageAnalyzer.saturatingAdd(acc, f.size) },
          modified = 1_750_000_000_000L,
          isHidden = false,
          kind = FileKind.Folder,
          fileCount = files.size,
        )
      val snapshot =
        StorageSnapshot(
          rootPath = "/storage",
          rootNode = rootNode,
          files = files,
          volumeSpace = FsSpace(free = 10_000L, total = Long.MAX_VALUE),
          trashBytes = Long.MAX_VALUE / 4,
          trashItemCount = 2,
          appCacheBytes = 1024L,
          includeHidden = true,
          scannedAtMs = 1_750_000_000_000L,
        )
      val report =
        CleanRecommendations.analyze(
          snapshot = snapshot,
          options =
            CleanFilterOptions(
              screenshotMinAgeDays = if (files.size % 3 == 0) Int.MAX_VALUE else 30,
              downloadMinAgeDays = if (files.size % 4 == 0) Int.MAX_VALUE else 30,
            ),
          precomputedDuplicates =
            if (files.size >= 2) {
              val ordered =
                CleanRecommendations.orderOriginalFirst(files.distinctBy { it.path }).takeIf {
                  it.size >= 2
                }
              if (ordered != null) {
                listOf(
                  com.droid.wayfinder.data.DuplicateGroup(
                    sha256 = "deadbeef",
                    unitBytes = ordered.first().size,
                    original = ordered.first(),
                    copies = ordered.drop(1),
                  ),
                )
              } else {
                emptyList()
              }
            } else {
              emptyList()
            },
        )
      assertTrue(report.totalUniqueReclaimableBytes >= 0L)
      val defaultSel = CleanRecommendations.defaultDuplicateCopySelection(report.duplicateGroups)
      for (g in report.duplicateGroups) {
        assertTrue(
          "Saturating duplicate reclaimable math must never wrap below unitBytes",
          g.reclaimableBytes >= g.unitBytes,
        )
        assertFalse(
          "Default duplicate selection must never include kept original",
          g.original.path in defaultSel,
        )
      }
    }
  }

  @Test
  fun fuzzTreemapLayoutAndCushionRendererBounds() {
    val dimensions =
      listOf(
        Float.NaN,
        Float.POSITIVE_INFINITY,
        Float.NEGATIVE_INFINITY,
        -50f,
        0f,
        0.25f,
        1f,
        320f,
        1360f,
      )
    FuzzKit.run(
      name = "TreemapLayout.fuzzGeometry",
      n = 800,
      gen = { r ->
        val w =
          if (r.nextInt(4) == 0) dimensions[r.nextInt(dimensions.size)] else r.nextFloat() * 1200f
        val h =
          if (r.nextInt(4) == 0) dimensions[r.nextInt(dimensions.size)] else r.nextFloat() * 800f
        val childCount = r.nextInt(0, 25)
        val children =
          List(childCount) { i ->
              val sz =
                when (r.nextInt(6)) {
                  0 -> 0L
                  1 -> 1L
                  2 -> Long.MAX_VALUE / 8
                  else -> r.nextLong(1L, 10_000_000L)
                }
              DiskNode(
                path = "/storage/item_$i.mp4",
                name = "item_$i.mp4",
                isDir = false,
                size = sz,
                modified = 0L,
                isHidden = false,
                kind = FileKind.entries[r.nextInt(FileKind.entries.size)],
                fileCount = 1,
              )
            }
            .sortedByDescending { it.size }
        val root =
          DiskNode(
            path = "/storage",
            name = "storage",
            isDir = true,
            size = children.fold(0L) { acc, c -> StorageAnalyzer.saturatingAdd(acc, c.size) },
            modified = 0L,
            isHidden = false,
            kind = FileKind.Folder,
            fileCount = children.size,
            children = children,
          )
        Triple(root, w, h)
      },
    ) { (root, w, h) ->
      val mode =
        if (root.fileCount % 2 == 0) TreemapColorMode.ByDirectory else TreemapColorMode.ByFileType
      val scene = TreemapLayout.layout(root, w, h, colorMode = mode)
      for (tile in scene.leafTiles) {
        assertTrue(tile.rect.left >= -0.01f && tile.rect.top >= -0.01f)
        assertTrue(
          tile.rect.right <= scene.width + 0.05f && tile.rect.bottom <= scene.height + 0.05f,
        )
      }
      if (w.isFinite() && h.isFinite() && w in 1f..160f && h in 1f..120f) {
        val px =
          TreemapLayout.renderCushionPixels(
            scene,
            w.toInt().coerceAtLeast(1),
            h.toInt().coerceAtLeast(1),
          )
        assertTrue(px.isNotEmpty())
      }
      // Oversized dimensions above 4096x4096 ceiling must return empty array safely without Int
      // overflow
      assertTrue(TreemapLayout.renderCushionPixels(scene, 50_000, 50_000).isEmpty())
    }
  }

  @Test
  fun duplicateHashingRejectsSymlinkSwapsViaNoFollowAtOpenTime() {
    val shared = tmp.newFolder("shared")
    val privateSandbox = tmp.newFolder("private_app_data")
    val secretPayload = ByteArray(16 * 1024) { i -> (i * 17 + 3).toByte() }

    val privateSecret = File(privateSandbox, "oauth_tokens.bin").apply { writeBytes(secretPayload) }
    val attackerProbe = File(shared, "probe.bin").apply { writeBytes(secretPayload) }
    val swappedSymlink = File(shared, "swapped_after_scan.bin")
    val symlinkCreated = runCatching {
      Files.createSymbolicLink(swappedSymlink.toPath(), privateSecret.toPath())
      true
    }
      .getOrDefault(false)
    if (!symlinkCreated) return

    // Simulate a TOCTOU race where `swapped_after_scan.bin` was a regular file during initial scan
    // and was atomically replaced with a symlink to `privateSecret` right before SHA-256 hashing!
    val candidates =
      listOf(
        ScannedFile(
          path = attackerProbe.path,
          name = attackerProbe.name,
          parentPath = shared.path,
          topGroupDir = shared.path,
          size = secretPayload.size.toLong(),
          modified = 1_750_000_000_000L,
          isHidden = false,
          hasHiddenAncestor = false,
          kind = FileKind.Other,
        ),
        ScannedFile(
          path = swappedSymlink.path,
          name = swappedSymlink.name,
          parentPath = shared.path,
          topGroupDir = shared.path,
          size = secretPayload.size.toLong(),
          modified = 1_750_000_000_000L,
          isHidden = false,
          hasHiddenAncestor = false,
          kind = FileKind.Other,
        ),
      )

    val groups = CleanRecommendations.findDuplicateGroups(candidates, minBytes = 4_096L)
    assertTrue(
      "Symlink target must NEVER be opened or matched as a duplicate oracle",
      groups.isEmpty(),
    )
  }

  @Test
  fun clearSafeAppCachePreservesActivePickerHandoffsInFlightCloudUploadsAndRejectsSymlinks() {
    val nowMs = 1_750_000_000_000L
    val cacheDir = tmp.newFolder("cache_audit")
    val outside =
      tmp.newFolder("outside_keep").apply {
        File(this, "important.dat").writeBytes(ByteArray(2_048))
      }

    // 1. Clearable thumbs + stale picker (>15m) + stale cloud upload (>60s)
    File(cacheDir, "thumbs").apply {
      mkdirs()
      File(this, "thumb.jpg").apply {
        writeBytes(ByteArray(1_000))
        setLastModified(nowMs - 5_000L)
      }
    }
    val stalePicker =
      File(cacheDir, "picker/old_handoff").apply {
        mkdirs()
        File(this, "old.pdf").apply {
          writeBytes(ByteArray(2_000))
          setLastModified(nowMs - 30 * 60_000L)
        }
        setLastModified(nowMs - 30 * 60_000L)
      }
    val staleCloudPart =
      File(cacheDir, "wf-gdrive-aborted.part").apply {
        writeBytes(ByteArray(3_000))
        setLastModified(nowMs - 10 * 60_000L)
      }

    // 2. Protected: fresh picker (<15m), in-flight cloud upload (<60s), encrypted session dir, and
    // symlink
    val freshPickerFile =
      File(cacheDir, "picker/live_handoff/shared.pdf").apply {
        parentFile?.mkdirs()
        writeBytes(ByteArray(4_000))
        setLastModified(nowMs - 10_000L)
      }
    val activeCloudPart =
      File(cacheDir, "wf-onedrive-inflight.part").apply {
        writeBytes(ByteArray(5_000))
        setLastModified(nowMs - 5_000L)
      }
    val encSecret =
      File(cacheDir, "picker/enc/decrypted.pdf").apply {
        parentFile?.mkdirs()
        writeBytes(ByteArray(6_000))
      }
    runCatching {
      Files.createSymbolicLink(File(cacheDir, "zip-open/symlink_escape").toPath(), outside.toPath())
    }

    val measured = StorageAnalyzer.measureClearableAppCache(cacheDir, nowMs = nowMs)
    // Only thumb (1000) + stalePicker (2000) + staleCloudPart (3000) = 6000
    org.junit.Assert.assertEquals(6_000L, measured)

    val freed = StorageAnalyzer.clearSafeAppCache(cacheDir, nowMs = nowMs)
    org.junit.Assert.assertEquals(6_000L, freed)
    assertFalse(stalePicker.exists())
    assertFalse(staleCloudPart.exists())
    assertTrue("Fresh GET_CONTENT picker handoff must survive cache clear", freshPickerFile.isFile)
    assertTrue("In-flight cloud upload buffer must survive cache clear", activeCloudPart.isFile)
    assertTrue("Encrypted picker staging must survive cache clear", encSecret.isFile)
    assertTrue(
      "Outside directory targeted by symlink must remain intact",
      File(outside, "important.dat").isFile,
    )
  }
}
