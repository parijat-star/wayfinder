// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectoryIndexTest {
  private val primaryRoot = "/storage/emulated/0"
  private val rootLabels =
    mapOf(
      primaryRoot to "Internal storage",
      "onedrive://acc1" to "OneDrive",
    )

  @Test
  fun compactPrimaryRootOmitsInternalStoragePrefixInSuggestionsAndInlineHints() {
    val index =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(primaryRoot, "0", depth = 0, source = DirectorySource.ROOT),
          IndexedDirectory(
            "$primaryRoot/Ringtones",
            "Ringtones",
            depth = 1,
            source = DirectorySource.STANDARD,
          ),
          IndexedDirectory(
            "$primaryRoot/Ringtones/AlarmsCustom",
            "AlarmsCustom",
            depth = 2,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "$primaryRoot/Music/RingArchive",
            "RingArchive",
            depth = 2,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "$primaryRoot/Workspace/QuarterlyReports",
            "QuarterlyReports",
            depth = 2,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "onedrive://acc1/RingCloud",
            "RingCloud",
            depth = 1,
            source = DirectorySource.VISITED,
          ),
        ),
      )

    val ringSuggestions =
      index.suggest(
        query = "Ring",
        rootLabels = rootLabels,
        currentPath = primaryRoot,
        showHidden = false,
        compactRootPath = primaryRoot,
      )

    assertTrue("Expected Ringtones, RingArchive, and OneDrive/RingCloud", ringSuggestions.size >= 3)
    val top = ringSuggestions.first()
    assertEquals("$primaryRoot/Ringtones", top.path)
    assertEquals("Ringtones", top.displayPath)
    assertEquals("Ringtones", top.completionText)
    assertEquals("tones", computeAddressInlineHint("Ring", top))

    val nestedLocal = ringSuggestions.first { it.path == "$primaryRoot/Music/RingArchive" }
    assertEquals("Music/RingArchive", nestedLocal.displayPath)
    assertEquals("Archive  —  Music/RingArchive", computeAddressInlineHint("Ring", nestedLocal))
    assertTrue(
      "Folder whose own name starts with 'Ring' should outrank unrelated child inside Ringtones/",
      ringSuggestions.indexOf(nestedLocal) <
        ringSuggestions.indexOfFirst { it.path == "$primaryRoot/Ringtones/AlarmsCustom" },
    )

    val cloudMatch = ringSuggestions.first { it.path == "onedrive://acc1/RingCloud" }
    assertEquals("OneDrive/RingCloud", cloudMatch.displayPath)

    val nestedQuery =
      index.suggest(
        query = "Quarterly",
        rootLabels = rootLabels,
        currentPath = primaryRoot,
        showHidden = false,
        compactRootPath = primaryRoot,
      )
    assertEquals("Workspace/QuarterlyReports", nestedQuery.first().displayPath)
    assertEquals(
      "Reports  —  Workspace/QuarterlyReports",
      computeAddressInlineHint("Quarterly", nestedQuery.first()),
    )
  }

  @Test
  fun explicitInternalStoragePrefixStillMatchesAndCompletesCleanly() {
    val index =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(primaryRoot, "0", depth = 0, source = DirectorySource.ROOT),
          IndexedDirectory(
            "$primaryRoot/Ringtones",
            "Ringtones",
            depth = 1,
            source = DirectorySource.STANDARD,
          ),
        ),
      )

    val suggestions =
      index.suggest(
        query = "Internal Storage/Ring",
        rootLabels = rootLabels,
        currentPath = primaryRoot,
        showHidden = false,
        compactRootPath = primaryRoot,
      )

    assertEquals(1, suggestions.size)
    val top = suggestions.single()
    assertEquals("$primaryRoot/Ringtones", top.path)
    assertEquals("Ringtones", top.displayPath)
    assertEquals("Internal storage/Ringtones", top.completionText)
    assertEquals("tones", computeAddressInlineHint("Internal Storage/Ring", top))
  }

  @Test
  fun typingRawPosixPathCompletesWithRawPosixPath() {
    val index =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(
            "$primaryRoot/Ringtones",
            "Ringtones",
            depth = 1,
            source = DirectorySource.STANDARD,
          ),
        ),
      )

    val suggestions =
      index.suggest(
        query = "/storage/emulated/0/Ring",
        rootLabels = rootLabels,
        currentPath = primaryRoot,
        showHidden = false,
        compactRootPath = primaryRoot,
      )

    assertEquals(1, suggestions.size)
    val top = suggestions.single()
    assertEquals("$primaryRoot/Ringtones", top.path)
    assertEquals("$primaryRoot/Ringtones", top.completionText)
    assertEquals("tones", computeAddressInlineHint("/storage/emulated/0/Ring", top))
  }

  @Test
  fun trailingSlashDrillsIntoImmediateChildrenWithCompactOrExplicitPath() {
    val index =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(
            "$primaryRoot/Documents",
            "Documents",
            depth = 1,
            source = DirectorySource.STANDARD,
          ),
          IndexedDirectory(
            "$primaryRoot/Documents/Invoices",
            "Invoices",
            depth = 2,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "$primaryRoot/Documents/Invoices/2026",
            "2026",
            depth = 3,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "$primaryRoot/Documents/Work",
            "Work",
            depth = 2,
            source = DirectorySource.INDEXED,
          ),
        ),
      )

    for (q in listOf("Documents/", "Internal storage/Documents/")) {
      val suggestions =
        index.suggest(
          query = q,
          rootLabels = rootLabels,
          currentPath = primaryRoot,
          showHidden = false,
          compactRootPath = primaryRoot,
        )

      assertTrue("Expected children for query '$q'", suggestions.isNotEmpty())
      assertFalse(
        "Parent itself should not outrank children after trailing slash",
        suggestions.first().path == "$primaryRoot/Documents",
      )
      val topTwoPaths = suggestions.take(2).map { it.path }.toSet()
      assertEquals(
        setOf("$primaryRoot/Documents/Invoices", "$primaryRoot/Documents/Work"),
        topTwoPaths,
      )
    }
  }

  @Test
  fun multiSegmentSubpathMatchesNestedFolderWithoutTypingRootLabel() {
    val index =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(
            "$primaryRoot/DCIM",
            "DCIM",
            depth = 1,
            source = DirectorySource.STANDARD,
          ),
          IndexedDirectory(
            "$primaryRoot/DCIM/Camera",
            "Camera",
            depth = 2,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "$primaryRoot/Pictures/CameraTemp",
            "CameraTemp",
            depth = 2,
            source = DirectorySource.INDEXED,
          ),
        ),
      )

    val suggestions =
      index.suggest(
        query = "dcim/cam",
        rootLabels = rootLabels,
        currentPath = primaryRoot,
        showHidden = false,
        compactRootPath = primaryRoot,
      )

    assertTrue(suggestions.isNotEmpty())
    assertEquals("$primaryRoot/DCIM/Camera", suggestions.first().path)
    assertEquals("DCIM/Camera", suggestions.first().displayPath)
  }

  @Test
  fun exactPathMatchOutranksLongerPrefixSibling() {
    val index =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(
            "$primaryRoot/Ring",
            "Ring",
            depth = 1,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "$primaryRoot/Ringtones",
            "Ringtones",
            depth = 1,
            source = DirectorySource.STANDARD,
          ),
        ),
      )

    val suggestions =
      index.suggest(
        query = "Ring",
        rootLabels = rootLabels,
        currentPath = primaryRoot,
        showHidden = false,
        compactRootPath = primaryRoot,
      )

    assertEquals(listOf("$primaryRoot/Ring", "$primaryRoot/Ringtones"), suggestions.map { it.path })
    assertNull(computeAddressInlineHint("Ring", suggestions.first()))
  }

  @Test
  fun hiddenDirectoriesRespectShowHiddenUnlessExplicitDotTyped() {
    val index =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(
            "$primaryRoot/.config",
            ".config",
            isHidden = true,
            depth = 1,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "$primaryRoot/ConfigBackup",
            "ConfigBackup",
            isHidden = false,
            depth = 1,
            source = DirectorySource.INDEXED,
          ),
        ),
      )

    val hiddenOff =
      index.suggest(
        "conf",
        rootLabels,
        primaryRoot,
        showHidden = false,
        compactRootPath = primaryRoot,
      )
    assertEquals(listOf("$primaryRoot/ConfigBackup"), hiddenOff.map { it.path })

    val explicitDot =
      index.suggest(
        ".conf",
        rootLabels,
        primaryRoot,
        showHidden = false,
        compactRootPath = primaryRoot,
      )
    assertEquals(listOf("$primaryRoot/.config"), explicitDot.map { it.path })

    val hiddenOn =
      index.suggest(
        "conf",
        rootLabels,
        primaryRoot,
        showHidden = true,
        compactRootPath = primaryRoot,
      )
    assertEquals(2, hiddenOn.size)
  }

  @Test
  fun unmountedRemoteUrlsDoNotReturnBogusLocalFuzzyMatches() {
    val index =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(
            "$primaryRoot/SmbNotes",
            "SmbNotes",
            depth = 1,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "$primaryRoot/FtpPubShare",
            "FtpPubShare",
            depth = 1,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "onedrive://acc1/Documents",
            "Documents",
            depth = 1,
            source = DirectorySource.VISITED,
          ),
        ),
      )

    assertTrue(
      index
        .suggest(
          "smb://192.168.1.20/share",
          rootLabels,
          primaryRoot,
          showHidden = false,
          compactRootPath = primaryRoot,
        )
        .isEmpty(),
    )
    assertTrue(
      index
        .suggest(
          "ftp://qa:pw@127.0.0.1:2121/pub",
          rootLabels,
          primaryRoot,
          showHidden = false,
          compactRootPath = primaryRoot,
        )
        .isEmpty(),
    )
    assertTrue(
      index
        .suggest(
          "\\\\nas\\media",
          rootLabels,
          primaryRoot,
          showHidden = false,
          compactRootPath = primaryRoot,
        )
        .isEmpty(),
    )

    val mountedCloud =
      index.suggest(
        "onedrive://acc1/Doc",
        rootLabels,
        primaryRoot,
        showHidden = false,
        compactRootPath = primaryRoot,
      )
    assertEquals(listOf("onedrive://acc1/Documents"), mountedCloud.map { it.path })
  }

  @Test
  fun boundedScannerSkipsNoisyTreesRespectsCapsAndMutationsStayConsistent() {
    val tmp = createTempDirectory("wf-dir-index-test").toFile()
    try {
      File(tmp, "Ringtones").mkdirs()
      File(tmp, "Android/data/com.example.app/cache").mkdirs()
      File(tmp, "Android/obb/com.example.game").mkdirs()
      File(tmp, "Android/media/com.whatsapp").mkdirs()
      File(tmp, ".trash-storage/Docs/.trashed-1800000000-OldFolder").mkdirs()
      File(tmp, ".Wayfinder-Trash/slot1/OldFolder").mkdirs()
      File(tmp, "Projects/App/node_modules/lodash").mkdirs()
      File(tmp, "Projects/App/.git/objects/aa").mkdirs()
      File(tmp, "Projects/App/src/main/kotlin/deep/beyond/cap").mkdirs()

      val scanned =
        DirectoryIndex.scanLocalRoots(
          roots = listOf(tmp.path),
          includeHidden = true,
          maxDepth = 4,
          maxDirsVisited = 100,
          maxIndexedDirs = 100,
        )
      val paths = scanned.map { it.path }.toSet()

      assertTrue("Expected Ringtones indexed", "${tmp.path}/Ringtones" in paths)
      assertTrue(
        "Expected Android/media indexed",
        "${tmp.path}/Android/media/com.whatsapp" in paths,
      )
      assertTrue("Expected depth 4 src indexed", "${tmp.path}/Projects/App/src/main" in paths)

      assertFalse("Must skip Android/data", paths.any { it.contains("/Android/data") })
      assertFalse("Must skip Android/obb", paths.any { it.contains("/Android/obb") })
      assertFalse("Must skip .trash-storage", paths.any { it.contains(".trash-storage") })
      assertFalse("Must skip .Wayfinder-Trash", paths.any { it.contains(".Wayfinder-Trash") })
      assertFalse("Must skip node_modules", paths.any { it.contains("node_modules") })
      assertFalse("Must skip .git", paths.any { it.contains("/.git") })
      assertFalse("Must respect maxDepth = 4", "${tmp.path}/Projects/App/src/main/kotlin" in paths)

      var idx = DirectoryIndex.EMPTY.withEntries(scanned)
      idx = idx.renamed("${tmp.path}/Ringtones", "${tmp.path}/CustomRingtones")
      assertNotNull(idx.entriesByPath["${tmp.path}/CustomRingtones"])
      assertNull(idx.entriesByPath["${tmp.path}/Ringtones"])

      idx = idx.removedWithin("${tmp.path}/Projects")
      assertFalse(idx.entriesByPath.keys.any { FsPath.isWithin("${tmp.path}/Projects", it) })
    } finally {
      tmp.deleteRecursively()
    }
  }

  @Test
  fun fuzzSuggestNeverThrowsOnHostileInputs() {
    val index =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(primaryRoot, "0", depth = 0, source = DirectorySource.ROOT),
          IndexedDirectory(
            "$primaryRoot/Ringtones",
            "Ringtones",
            depth = 1,
            source = DirectorySource.STANDARD,
          ),
          IndexedDirectory(
            "$primaryRoot/Documents/Café Notes",
            "Café Notes",
            depth = 2,
            source = DirectorySource.PINNED,
          ),
          IndexedDirectory(
            FsPath.RECENTS_ROOT,
            "Recents",
            depth = 0,
            source = DirectorySource.VIRTUAL,
          ),
        ),
      )
    val rng = Random(42)
    val alphabet = "abcRING/\\:\u0000.\n\t éü🔥*?[]()!-"
    repeat(500) {
      val len = rng.nextInt(0, 160)
      val q = buildString(len) { repeat(len) { append(alphabet[rng.nextInt(alphabet.length)]) } }
      val res =
        index.suggest(
          query = q,
          rootLabels = rootLabels,
          currentPath = primaryRoot,
          showHidden = rng.nextBoolean(),
          compactRootPath = if (rng.nextBoolean()) primaryRoot else null,
        )
      assertTrue(res.size <= DirectoryIndex.DEFAULT_SUGGESTION_LIMIT)
      res.firstOrNull()?.let { computeAddressInlineHint(q, it) }
    }
  }
}
