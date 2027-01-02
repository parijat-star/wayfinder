// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Intent
import android.provider.Settings
import java.io.File
import java.io.RandomAccessFile
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CleanRecommendationsTest {
  @get:Rule val tmp = TemporaryFolder()

  private val nowMs = 1_750_000_000_000L
  private val dayMs = 24L * 3600_000L

  @Test
  fun detectsDuplicatesViaThreeStageSha256AndPreservesCanonicalOriginals() {
    val root = tmp.newFolder("storage")
    val pictures = File(root, "Pictures").apply { mkdirs() }
    val downloads = File(root, "Download").apply { mkdirs() }

    val payloadA = ByteArray(24 * 1024).also { Random(42L).nextBytes(it) }
    // Same size and identical first+last 4 KB as payloadA, but different middle bytes!
    val payloadSameEdgesDifferentMiddle =
      payloadA.copyOf().also {
        it[12 * 1024] = (it[12 * 1024].toInt() xor 0x55).toByte()
      }

    val origPhoto =
      File(pictures, "vacation.jpg").apply {
        writeBytes(payloadA)
        setLastModified(nowMs - 10 * dayMs)
      }
    val copyPhoto1 =
      File(downloads, "vacation (1).jpg").apply {
        writeBytes(payloadA)
        setLastModified(nowMs - 2 * dayMs)
      }
    val copyPhoto2 =
      File(downloads, "vacation copy.jpg").apply {
        writeBytes(payloadA)
        setLastModified(nowMs - 1 * dayMs)
      }
    val nearCollision =
      File(pictures, "almost_same.jpg").apply {
        writeBytes(payloadSameEdgesDifferentMiddle)
        setLastModified(nowMs - 5 * dayMs)
      }

    val snapshot = StorageAnalyzer.scan(rootPath = root.path, nowMs = nowMs)
    val report = CleanRecommendations.analyze(snapshot = snapshot, nowMs = nowMs)

    val dupCard = report.cardById(CleanCategoryId.DuplicateFiles)
    assertNotNull("Expected DuplicateFiles recommendation card", dupCard)
    assertEquals(1, dupCard!!.duplicateGroups.size)

    val group = dupCard.duplicateGroups.single()
    assertEquals(
      "Canonical unsuffixed file must be preserved as original",
      origPhoto.path,
      group.original.path,
    )
    assertEquals(setOf(copyPhoto1.path, copyPhoto2.path), group.copies.map { it.path }.toSet())
    assertEquals(payloadA.size.toLong() * 2L, group.reclaimableBytes)
    assertFalse(
      "Edge-only collision with different middle bytes must not be grouped",
      group.allFiles.any { it.path == nearCollision.path },
    )

    val defaultSelection =
      CleanRecommendations.defaultDuplicateCopySelection(dupCard.duplicateGroups)
    assertFalse(
      "Default selection must NEVER select the kept original",
      origPhoto.path in defaultSelection,
    )
    assertTrue(copyPhoto1.path in defaultSelection && copyPhoto2.path in defaultSelection)
    assertEquals(
      0,
      CleanRecommendations.countGroupsWithAllCopiesSelected(
        dupCard.duplicateGroups,
        defaultSelection,
      ),
    )
    assertEquals(
      1,
      CleanRecommendations.countGroupsWithAllCopiesSelected(
        dupCard.duplicateGroups,
        defaultSelection + origPhoto.path,
      ),
    )
  }

  @Test
  fun classifiesJunkOldScreenshotsOldDownloadsLargeFilesApksAndDeduplicatesHeadlineTotal() {
    val root = tmp.newFolder("storage")
    val screenshotsDir = File(root, "Pictures/Screenshots").apply { mkdirs() }
    val downloadsDir = File(root, "Download").apply { mkdirs() }
    val moviesDir = File(root, "Movies").apply { mkdirs() }
    val thumbsDir = File(root, "DCIM/.thumbnails").apply { mkdirs() }

    // 1. Old screenshot (45 days old) vs Recent screenshot (3 days old)
    val oldShot =
      File(screenshotsDir, "Screenshot_20260101-120000.png").apply {
        writeBytes(ByteArray(2_000))
        setLastModified(nowMs - 45 * dayMs)
      }
    val freshShot =
      File(screenshotsDir, "Screenshot_20261220-120000.png").apply {
        writeBytes(ByteArray(2_000))
        setLastModified(nowMs - 3 * dayMs)
      }

    // 2. Old downloaded APK (60 days old) -> qualifies for BOTH OldDownloads and DownloadedApks!
    val oldApk =
      File(downloadsDir, "wayfinder-old.apk").apply {
        writeBytes(ByteArray(8_000))
        setLastModified(nowMs - 60 * dayMs)
      }
    val freshDownload =
      File(downloadsDir, "recent_invoice.pdf").apply {
        writeBytes(ByteArray(3_000))
        setLastModified(nowMs - 2 * dayMs)
      }

    // 3. Large file (with custom 50 KB threshold in options for fast unit test)
    val hugeVideo =
      File(moviesDir, "4k_capture.mp4").apply {
        writeBytes(ByteArray(60_000))
        setLastModified(nowMs - 5 * dayMs)
      }

    // 4. Junk files: .tmp, stale .crdownload (>24h), .thumbnails cache; NOT a fresh .crdownload
    // (<1h)
    val tmpJunk =
      File(downloadsDir, "export.tmp").apply {
        writeBytes(ByteArray(1_500))
        setLastModified(nowMs - 2 * dayMs)
      }
    val staleCrDownload =
      File(downloadsDir, "aborted.zip.crdownload").apply {
        writeBytes(ByteArray(4_500))
        setLastModified(nowMs - 3 * dayMs)
      }
    val activeCrDownload =
      File(downloadsDir, "in_progress.zip.crdownload").apply {
        writeBytes(ByteArray(5_000))
        setLastModified(
          nowMs - 10 * 60_000L,
        ) // 10 minutes ago -> active download, must NOT flag as junk!
      }
    val thumbCache =
      File(thumbsDir, "12345.jpg").apply {
        writeBytes(ByteArray(1_000))
        setLastModified(nowMs - 10 * dayMs)
      }

    val snapshot =
      StorageAnalyzer.scan(
        rootPath = root.path,
        includeHidden = true,
        trashSummaryProvider = { 5_000L to 1 },
        appCacheBytesProvider = { 2_500L },
        nowMs = nowMs,
      )

    val options =
      CleanFilterOptions(
        screenshotMinAgeDays = 30,
        largeFileMinBytes = 50_000L,
        downloadMinAgeDays = 30,
      )
    val report = CleanRecommendations.analyze(snapshot = snapshot, options = options, nowMs = nowMs)

    // Old Screenshots
    val shotCard = report.cardById(CleanCategoryId.OldScreenshots)!!
    assertEquals(listOf(oldShot.path), shotCard.files.map { it.path })
    assertFalse(shotCard.files.any { it.path == freshShot.path })

    // Old Downloads (oldApk + staleCrDownload + tmpJunk are in Download/ and >2d/60d? Only oldApk
    // is >30d!)
    val dlCard = report.cardById(CleanCategoryId.OldDownloads)!!
    assertEquals(listOf(oldApk.path), dlCard.files.map { it.path })
    assertFalse(dlCard.files.any { it.path == freshDownload.path })

    // Downloaded APKs
    val apkCard = report.cardById(CleanCategoryId.DownloadedApks)!!
    assertEquals(listOf(oldApk.path), apkCard.files.map { it.path })

    // Large Files
    val largeCard = report.cardById(CleanCategoryId.LargeFiles)!!
    assertEquals(listOf(hugeVideo.path), largeCard.files.map { it.path })

    // Junk Files (tmpJunk 1500 + staleCrDownload 4500 + thumbCache 1000 = 7000, plus appCache 2500
    // = 9500;
    // Trash is completely separated from JunkFiles so sub-500MB Trash is never bundled into
    // JunkFiles)
    val junkCard = report.cardById(CleanCategoryId.JunkFiles)!!
    assertEquals(
      setOf(tmpJunk.path, staleCrDownload.path, thumbCache.path),
      junkCard.files.map { it.path }.toSet(),
    )
    assertFalse(
      "Fresh active .crdownload must not be flagged as junk",
      junkCard.files.any { it.path == activeCrDownload.path },
    )
    assertEquals(0L, junkCard.includesTrashBytes)
    assertEquals(9_500L, junkCard.reclaimableBytes)

    // Unused Apps card is always present as a zero-permission system action card
    val unusedAppsCard = report.cardById(CleanCategoryId.UnusedApps)!!
    assertTrue(unusedAppsCard.isSystemActionOnly)
    assertEquals(
      Intent.ACTION_MANAGE_UNUSED_APPS,
      CleanRecommendations.UNUSED_APPS_INTENT_ACTIONS.first(),
    )
    assertTrue(CleanRecommendations.unusedAppsCandidateIntents().isNotEmpty())

    // Total unique reclaimable bytes must NOT double-count oldApk (8,000), even though it's in both
    // OldDownloads and DownloadedApks,
    // and must NOT include unrecommended (<500 MB) Trash bytes:
    // oldShot (2,000) + oldApk (8,000) + hugeVideo (60,000) + junkFiles (7,000) + appCache (2,500)
    // = 79,500
    assertEquals(79_500L, report.totalUniqueReclaimableBytes)
  }

  @Test
  fun junkClassifierProtectsUserBackupExtensionsAndStandaloneLogsWhileCatchingThumbdata() {
    val root = tmp.newFolder("storage_junk_guard")
    val docsDir = File(root, "Documents").apply { mkdirs() }
    val dcimThumbDir = File(root, "DCIM").apply { mkdirs() }
    val logsDir = File(root, "Logs").apply { mkdirs() }

    // Must NOT be pre-checked as Junk: user .bak, .orig, .old backups and standalone large .log in
    // Documents/
    val userBak = File(docsDir, "tax_return_2025.pdf.bak").apply { writeBytes(ByteArray(4_000)) }
    val userOrig = File(docsDir, "config.json.orig").apply { writeBytes(ByteArray(2_000)) }
    val userOld = File(docsDir, "resume.docx.old").apply { writeBytes(ByteArray(2_000)) }
    val userDocLog =
      File(docsDir, "flight_telemetry.log").apply { writeBytes(ByteArray(1_500_000)) }

    // MUST be flagged as Junk: Android MediaProvider .thumbdata4--* and .log inside Logs/
    val thumbdata =
      File(dcimThumbDir, ".thumbdata4--1967290299").apply { writeBytes(ByteArray(8_000)) }
    val crashLog = File(logsDir, "app_crash.log").apply { writeBytes(ByteArray(3_000)) }

    val snap = StorageAnalyzer.scan(rootPath = root.path, includeHidden = true, nowMs = nowMs)
    val report = CleanRecommendations.analyze(snapshot = snap, nowMs = nowMs)
    val junkPaths = report.cardById(CleanCategoryId.JunkFiles)!!.files.map { it.path }.toSet()

    assertFalse("User .bak backup must never be pre-selected as junk", userBak.path in junkPaths)
    assertFalse("User .orig file must never be pre-selected as junk", userOrig.path in junkPaths)
    assertFalse("User .old file must never be pre-selected as junk", userOld.path in junkPaths)
    assertFalse(
      "Standalone .log in Documents must not be flagged as junk",
      userDocLog.path in junkPaths,
    )
    assertTrue(
      "Android .thumbdata4--* cache file should be flagged as junk",
      thumbdata.path in junkPaths,
    )
    assertTrue(
      "Log file inside Logs/ directory should be flagged as junk",
      crashLog.path in junkPaths,
    )
  }

  @Test
  fun preIndexedLargeFilesFilterHandlesEmpty500MbThresholdWithoutDroppingReviewCard() {
    val root = tmp.newFolder("storage_large_index")
    val moviesDir = File(root, "Movies").apply { mkdirs() }

    // Largest file is 327 MB (.mkv), second is 75 MB (.mp4) — zero files >= 500 MB!
    val mkv327Mb =
      File(moviesDir, "concert_remux.mkv").apply {
        RandomAccessFile(this, "rw").use { it.setLength(327_000_000L) }
        setLastModified(nowMs - dayMs)
      }
    val mp475Mb =
      File(moviesDir, "highlight_clip.mp4").apply {
        RandomAccessFile(this, "rw").use { it.setLength(75_000_000L) }
        setLastModified(nowMs - 2 * dayMs)
      }
    File(moviesDir, "small_note.txt").apply {
      writeBytes(ByteArray(1_024))
      setLastModified(nowMs - dayMs)
    }

    assertTrue(
      "Default scan file cap must accommodate >250K-file devices",
      StorageAnalyzer.DEFAULT_MAX_FILES >= 2_500_000,
    )
    val snap = StorageAnalyzer.scan(rootPath = root.path, nowMs = nowMs)
    val index = CleanRecommendations.buildCandidateIndex(snapshot = snap, nowMs = nowMs)

    assertEquals(listOf(mkv327Mb.path, mp475Mb.path), index.allLargeCandidates.map { it.path })
    assertEquals(FileKind.Video, index.allLargeCandidates.first().kind)

    // 1. Default 50 MB+ includes both 327 MB and 75 MB
    val rep50 =
      CleanRecommendations.evaluateFromIndex(
        snap,
        index,
        CleanFilterOptions(largeFileMinBytes = 50_000_000L),
        nowMs,
      )
    assertEquals(
      listOf(mkv327Mb.path, mp475Mb.path),
      rep50.cardForReview(CleanCategoryId.LargeFiles)!!.files.map { it.path },
    )

    // 2. 100 MB+ filters pre-indexed candidates down to the 327 MB .mkv
    val rep100 =
      CleanRecommendations.evaluateFromIndex(
        snap,
        index,
        CleanFilterOptions(largeFileMinBytes = 100_000_000L),
        nowMs,
      )
    assertEquals(
      listOf(mkv327Mb.path),
      rep100.cardForReview(CleanCategoryId.LargeFiles)!!.files.map { it.path },
    )

    // 3. 500 MB+ matches 0 files: omitted from main dashboard cards, but cardForReview stays
    // non-null for active review UI!
    val rep500 =
      CleanRecommendations.evaluateFromIndex(
        snap,
        index,
        CleanFilterOptions(largeFileMinBytes = 500_000_000L),
        nowMs,
      )
    assertNull(
      "Dashboard overview should omit 0-item LargeFiles card",
      rep500.cardById(CleanCategoryId.LargeFiles),
    )
    val review500 = rep500.cardForReview(CleanCategoryId.LargeFiles)
    assertNotNull(
      "Active LargeFiles review card must stay mounted when 500 MB+ matches 0 files",
      review500,
    )
    assertEquals(0, review500!!.itemCount)
    assertEquals(0L, review500.reclaimableBytes)
    assertTrue(review500.files.isEmpty())

    // 4. Pruning both large files removes LargeFiles from filterableCategoriesWithCandidates so
    // review closes after cleanup
    val prunedIdx =
      CleanRecommendations.pruneCandidateIndex(index) { p ->
        p == mkv327Mb.path || p == mp475Mb.path
      }
    val prunedSnap = snap.withoutPaths(setOf(mkv327Mb.path, mp475Mb.path))
    val repAfterDelete =
      CleanRecommendations.evaluateFromIndex(
        prunedSnap,
        prunedIdx,
        CleanFilterOptions(largeFileMinBytes = 500_000_000L),
        nowMs,
      )
    assertNull(repAfterDelete.cardForReview(CleanCategoryId.LargeFiles))

    // 5. Verify AOSP unused-apps intent action chain places ACTION_APPLICATION_SETTINGS directly
    // after ACTION_MANAGE_UNUSED_APPS
    assertEquals(
      listOf(
        Intent.ACTION_MANAGE_UNUSED_APPS,
        Settings.ACTION_APPLICATION_SETTINGS,
        Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS,
        Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS,
        Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
      ),
      CleanRecommendations.UNUSED_APPS_INTENT_ACTIONS,
    )
  }

  @Test
  fun dedicatedTrashRecommendationAppearsAbove500MbAndAvoidsDoubleCountingInJunkOrHeadlineTotal() {
    val root = tmp.newFolder("storage_trash_threshold")
    val logsDir = File(root, "Logs").apply { mkdirs() }

    // 1. At exactly 500 MB (not strictly > 500 MB), neither dedicated Trash card nor JunkFiles
    // includes Trash
    val snapAt500Mb =
      StorageAnalyzer.scan(
        rootPath = root.path,
        trashSummaryProvider = { 500_000_000L to 2 },
        appCacheBytesProvider = { 0L },
        nowMs = nowMs,
      )
    val repAt500Mb = CleanRecommendations.analyze(snapshot = snapAt500Mb, nowMs = nowMs)
    assertNull(
      "Trash at exactly 500 MB should not trigger >500 MB card",
      repAt500Mb.cardById(CleanCategoryId.Trash),
    )
    assertNull(
      "JunkFiles must never bundle Trash items when 0 junk/cache files exist",
      repAt500Mb.cardById(CleanCategoryId.JunkFiles),
    )
    assertEquals(0L, repAt500Mb.totalUniqueReclaimableBytes)

    // 2. Above 500 MB (e.g. 540 MB) with 0 temp/junk files -> dedicated Trash card appears, no
    // duplicate phantom Junk card
    val snapOver500MbOnlyTrash =
      StorageAnalyzer.scan(
        rootPath = root.path,
        trashSummaryProvider = { 540_000_000L to 3 },
        appCacheBytesProvider = { 0L },
        nowMs = nowMs,
      )
    val repOver500MbOnlyTrash =
      CleanRecommendations.analyze(snapshot = snapOver500MbOnlyTrash, nowMs = nowMs)
    val trashCard = repOver500MbOnlyTrash.cardById(CleanCategoryId.Trash)
    assertNotNull("Trash >500 MB must surface dedicated Trash recommendation card", trashCard)
    assertEquals(540_000_000L, trashCard!!.reclaimableBytes)
    assertEquals(3, trashCard.itemCount)
    assertNull(
      "No phantom JunkFiles card when only >500 MB Trash exists",
      repOver500MbOnlyTrash.cardById(CleanCategoryId.JunkFiles),
    )
    assertEquals(540_000_000L, repOver500MbOnlyTrash.totalUniqueReclaimableBytes)

    // 3. Above 500 MB Trash + separate .tmp junk file -> both cards appear without double-counting
    // Trash bytes
    File(logsDir, "trace.tmp").apply {
      writeBytes(ByteArray(10_000))
      setLastModified(nowMs - dayMs)
    }
    val snapWithBoth =
      StorageAnalyzer.scan(
        rootPath = root.path,
        trashSummaryProvider = { 540_000_000L to 3 },
        appCacheBytesProvider = { 0L },
        nowMs = nowMs,
      )
    val repWithBoth = CleanRecommendations.analyze(snapshot = snapWithBoth, nowMs = nowMs)
    assertEquals(540_000_000L, repWithBoth.cardById(CleanCategoryId.Trash)!!.reclaimableBytes)
    assertEquals(10_000L, repWithBoth.cardById(CleanCategoryId.JunkFiles)!!.reclaimableBytes)
    assertEquals(0L, repWithBoth.cardById(CleanCategoryId.JunkFiles)!!.includesTrashBytes)
    assertEquals(540_010_000L, repWithBoth.totalUniqueReclaimableBytes)
  }

  @Test
  fun junkRulesExcludeMediaStoreTrashNomediaUserTempFoldersFreshTmpAndHardlinks() {
    val root = tmp.newFolder("storage_junk_safety")
    val dcimDir = File(root, "DCIM").apply { mkdirs() }
    val thumbsDir = File(root, "DCIM/.thumbnails").apply { mkdirs() }
    val userTempDir = File(root, "Documents/Temp").apply { mkdirs() }
    val dotCacheDir = File(root, "App/.cache").apply { mkdirs() }

    val mediaStoreTrashed =
      File(dcimDir, ".trashed-1790000000-IMG_001.jpg").apply {
        writeBytes(ByteArray(8_192))
        setLastModified(nowMs - 5 * dayMs)
      }
    val nomedia =
      File(thumbsDir, ".nomedia").apply {
        writeBytes(ByteArray(16))
        setLastModified(nowMs - 5 * dayMs)
      }
    val taxesInTemp =
      File(userTempDir, "taxes.pdf").apply {
        writeBytes(ByteArray(4_096) { (it + 1).toByte() })
        setLastModified(nowMs - 10 * dayMs)
      }
    val freshTmp =
      File(root, "Documents/save.tmp").apply {
        writeBytes(ByteArray(4_096) { (it + 2).toByte() })
        setLastModified(nowMs - 60_000L) // 1 minute old -> active atomic save!
      }
    val freshDotCache =
      File(dotCacheDir, "live.dat").apply {
        writeBytes(ByteArray(4_096) { (it + 3).toByte() })
        setLastModified(nowMs - 60_000L)
      }
    val staleDotCache =
      File(dotCacheDir, "old.dat").apply {
        writeBytes(ByteArray(4_096) { (it + 4).toByte() })
        setLastModified(nowMs - 3 * dayMs)
      }

    // Also test hardlink deduplication (when supported by filesystem)
    val picturesDir = File(root, "Pictures").apply { mkdirs() }
    val hardA =
      File(picturesDir, "hard_a.bin").apply {
        writeBytes(ByteArray(16_384) { (it * 7).toByte() })
        setLastModified(nowMs - 2 * dayMs)
      }
    val hardB = File(picturesDir, "hard_b.bin")
    val hardLinked = runCatching {
      java.nio.file.Files.createLink(hardB.toPath(), hardA.toPath())
      true
    }
      .getOrDefault(false)

    val snap = StorageAnalyzer.scan(rootPath = root.path, nowMs = nowMs)
    val rep = CleanRecommendations.analyze(snapshot = snap, nowMs = nowMs)
    val junkPaths =
      rep.cardById(CleanCategoryId.JunkFiles)?.files?.map { it.path }?.toSet().orEmpty()

    assertFalse(
      ".trashed-* MediaStore Trash must NEVER be flagged as junk",
      mediaStoreTrashed.path in junkPaths,
    )
    assertFalse(".nomedia in .thumbnails must NEVER be flagged as junk", nomedia.path in junkPaths)
    assertFalse(
      "User Documents/Temp/taxes.pdf must NEVER be flagged as junk",
      taxesInTemp.path in junkPaths,
    )
    assertFalse("Fresh (<24h) .tmp file must NOT be flagged as junk", freshTmp.path in junkPaths)
    assertFalse(
      "Fresh (<24h) .cache file must NOT be flagged as junk",
      freshDotCache.path in junkPaths,
    )
    assertTrue(
      "Stale (>24h) .cache file should be flagged as junk",
      staleDotCache.path in junkPaths,
    )

    if (hardLinked) {
      val dupCard = rep.cardById(CleanCategoryId.DuplicateFiles)
      assertNull("Hardlinks to the same inode must NOT be reported as duplicates", dupCard)
    }
  }
}
