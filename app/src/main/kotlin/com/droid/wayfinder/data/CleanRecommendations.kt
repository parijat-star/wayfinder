// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Locale

/** Recommendation categories modeled after Files by Google's Clean tab. */
enum class CleanCategoryId {
  Trash,
  JunkFiles,
  DuplicateFiles,
  OldScreenshots,
  LargeFiles,
  OldDownloads,
  DownloadedApks,
  UnusedApps,
}

/** User-adjustable filter configuration for recommendation categories. */
data class CleanFilterOptions(
  /** Minimum age in days for [CleanCategoryId.OldScreenshots] (`0` = all screenshots). */
  val screenshotMinAgeDays: Int = 30,
  /** Minimum byte size for [CleanCategoryId.LargeFiles] (default `50 MB` SI). */
  val largeFileMinBytes: Long = 50_000_000L,
  /** Minimum age in days for [CleanCategoryId.OldDownloads]. */
  val downloadMinAgeDays: Int = 30,
  /** Minimum byte size for [CleanCategoryId.DuplicateFiles] candidates (skips tiny/empty files). */
  val duplicateMinBytes: Long = 4_096L,
  /**
   * Minimum Trash byte total (strictly `>`) to surface a dedicated [CleanCategoryId.Trash] card
   * (default `500 MB` SI).
   */
  val trashRecommendationMinBytes: Long =
    CleanRecommendations.DEFAULT_TRASH_RECOMMENDATION_MIN_BYTES,
)

/**
 * One exact-content duplicate cluster verified by full SHA-256 digest.
 *
 * [original] is the canonical file kept unchecked by default; [copies] are the redundant copies
 * whose deletion reclaims [reclaimableBytes] while preserving [original].
 */
data class DuplicateGroup(
  val sha256: String,
  val unitBytes: Long,
  val original: ScannedFile,
  val copies: List<ScannedFile>,
) {
  val allFiles: List<ScannedFile>
    get() = listOf(original) + copies

  val reclaimableBytes: Long
    get() = StorageAnalyzer.saturatingMultiply(unitBytes, copies.size.toLong())
}

/** Summary model for a single cleanup recommendation card. */
data class CleanRecommendationCardModel(
  val id: CleanCategoryId,
  val reclaimableBytes: Long,
  val itemCount: Int,
  val files: List<ScannedFile> = emptyList(),
  val duplicateGroups: List<DuplicateGroup> = emptyList(),
  val includesTrashBytes: Long = 0L,
  val includesTrashCount: Int = 0,
  val includesAppCacheBytes: Long = 0L,
  val isSystemActionOnly: Boolean = false,
)

/**
 * Pre-filtered, size-sorted candidate supersets computed once per [StorageSnapshot] so switching
 * threshold filter chips (`50 MB+` / `100 MB+` / `500 MB+` or `30+ days` / `90+ days` / `All`)
 * evaluates in sub-millisecond time without re-walking 250K+ files.
 */
data class CleanCandidateIndex(
  val junkFiles: List<ScannedFile>,
  val apkFiles: List<ScannedFile>,
  val allLargeCandidates: List<ScannedFile>,
  val largeCandidateFloorBytes: Long,
  val allScreenshotCandidates: List<ScannedFile>,
  val allDownloadCandidates: List<ScannedFile>,
  val duplicateGroups: List<DuplicateGroup>,
  val duplicateMinBytes: Long,
)

/** Complete set of cleanup recommendations derived from a [StorageSnapshot]. */
data class CleanRecommendationsReport(
  val cards: List<CleanRecommendationCardModel>,
  val duplicateGroups: List<DuplicateGroup>,
  val totalUniqueReclaimableBytes: Long,
  val filterOptions: CleanFilterOptions,
  val filterableCategoriesWithCandidates: Set<CleanCategoryId> = emptySet(),
) {
  fun cardById(id: CleanCategoryId): CleanRecommendationCardModel? = cards.firstOrNull {
    it.id == id
  }

  /**
   * Returns the review card for [id]. When a threshold-filtered category
   * ([CleanCategoryId.LargeFiles], [CleanCategoryId.OldScreenshots], or
   * [CleanCategoryId.OldDownloads]) has base candidates on disk (`id in
   * filterableCategoriesWithCandidates`) even though the currently selected chip (e.g. `500 MB+` or
   * `90+ days`) matches 0 files, returns an empty [CleanRecommendationCardModel] rather than `null`
   * so the review screen stays open and the user can freely switch threshold chips.
   */
  fun cardForReview(id: CleanCategoryId): CleanRecommendationCardModel? =
    cardById(id)
      ?: if (id in filterableCategoriesWithCandidates) {
        CleanRecommendationCardModel(
          id = id,
          reclaimableBytes = 0L,
          itemCount = 0,
          files = emptyList(),
        )
      } else {
        null
      }
}

/**
 * Pure engine computing Files by Google-inspired storage cleanup recommendations from a
 * [StorageSnapshot].
 */
object CleanRecommendations {
  /** Minimum threshold of the smallest UI chip (`50 MB` SI) in [CleanCategoryId.LargeFiles]. */
  const val BASE_MIN_LARGE_FILE_BYTES: Long = 50_000_000L

  /**
   * Default Trash byte threshold (`500 MB` SI) above which a dedicated [CleanCategoryId.Trash] card
   * is surfaced.
   */
  const val DEFAULT_TRASH_RECOMMENDATION_MIN_BYTES: Long = 500_000_000L

  /**
   * AOSP `SettingsActivity` extras highlighting the `Unused apps` (`hibernated_apps`) row on
   * `Settings -> Apps`.
   */
  const val EXTRA_SETTINGS_FRAGMENT_ARG_KEY: String = ":settings:fragment_args_key"
  const val EXTRA_SETTINGS_SHOW_FRAGMENT_ARGS: String = ":settings:show_fragment_args"
  const val HIBERNATED_APPS_PREF_KEY: String = "hibernated_apps"
  private const val AOSP_SETTINGS_PACKAGE: String = "com.android.settings"
  private const val AOSP_APP_DASHBOARD_ACTIVITY: String =
    "com.android.settings.Settings\$AppDashboardActivity"

  private const val DAY_MS = 24L * 3600_000L
  private const val STALE_INCOMPLETE_DOWNLOAD_AGE_MS = 24L * 3600_000L
  private const val PARTIAL_HASH_EDGE_BYTES = 4096
  private const val FULL_HASH_BUFFER_BYTES = 128 * 1024
  private const val MAX_CANDIDATES_PER_CATEGORY = 10_000

  private const val DIR_FLAG_THUMBNAILS = 1
  private const val DIR_FLAG_TEMP_CACHE = 2
  private const val DIR_FLAG_LOGS = 4
  private const val DIR_FLAG_SCREENSHOTS = 8
  private const val DIR_FLAG_DOWNLOADS = 16

  private val AGED_TEMP_JUNK_EXTENSIONS =
    setOf(
      "tmp",
      "temp",
      "dmp",
    )

  private val IMMEDIATE_JUNK_EXTENSIONS =
    setOf(
      "thumbdata3",
      "thumbdata4",
    )

  private val INCOMPLETE_DOWNLOAD_EXTENSIONS =
    setOf(
      "crdownload",
      "part",
      "partial",
      "download",
    )

  private val JUNK_EXACT_NAMES =
    setOf(
      "thumbs.db",
      ".ds_store",
      "desktop.ini",
    )

  // Matches common duplicate/copy suffixes such as "photo (1).jpg", "doc copy.pdf",
  // "video_copy.mp4", "report - Copy.docx".
  private val COPY_SUFFIX_REGEX =
    Regex(
      """(?i)(?:\s*\(\d+\)|\s+-\s*copy(?:\s*\(\d+\))?|\s+copy(?:\s+\d+)?|[_-]copy(?:\d+)?)$""",
    )

  /**
   * Builds the reusable [CleanCandidateIndex] once for [snapshot] so subsequent filter-chip changes
   * (`50 MB+` / `100 MB+` / `500 MB+`, `30+ days` / `90+ days` / `All`) run instantaneously via
   * [evaluateFromIndex].
   */
  fun buildCandidateIndex(
    snapshot: StorageSnapshot,
    initialLargeMinBytes: Long = BASE_MIN_LARGE_FILE_BYTES,
    duplicateMinBytes: Long = 4_096L,
    nowMs: Long = snapshot.scannedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
    precomputedDuplicates: List<DuplicateGroup>? = null,
    maxDuplicateCandidates: Int = 5_000,
    isActive: () -> Boolean = { true },
  ): CleanCandidateIndex {
    val normRoot = FsPath.normalize(snapshot.rootPath)
    val largeFloor = minOf(BASE_MIN_LARGE_FILE_BYTES, initialLargeMinBytes.coerceAtLeast(1L))
    val stalePartCutoffMs = nowMs - STALE_INCOMPLETE_DOWNLOAD_AGE_MS

    val junkFiles = ArrayList<ScannedFile>()
    val allScreenshotCandidates = ArrayList<ScannedFile>()
    val allLargeCandidates = ArrayList<ScannedFile>()
    val allDownloadCandidates = ArrayList<ScannedFile>()
    val apkFiles = ArrayList<ScannedFile>()
    val dirFlagsCache = HashMap<String, Int>(256)

    for (file in snapshot.files) {
      if (!isActive()) break
      val dirFlags =
        dirFlagsCache.getOrPut(file.parentPath) {
          computeParentDirFlags(file.parentPath, normRoot)
        }
      if (isJunkFileWithDirFlags(file, dirFlags, stalePartCutoffMs)) {
        junkFiles += file
      }
      if (isScreenshotFileWithDirFlags(file, dirFlags)) {
        allScreenshotCandidates += file
      }
      if (file.size >= largeFloor) {
        allLargeCandidates += file
      }
      if ((dirFlags and DIR_FLAG_DOWNLOADS) != 0) {
        allDownloadCandidates += file
      }
      if (isApkInstaller(file)) {
        apkFiles += file
      }
    }

    junkFiles.sortWith(FILE_SIZE_DESC_COMPARATOR)
    allScreenshotCandidates.sortWith(FILE_SIZE_DESC_COMPARATOR)
    allLargeCandidates.sortWith(FILE_SIZE_DESC_COMPARATOR)
    allDownloadCandidates.sortWith(FILE_SIZE_DESC_COMPARATOR)
    apkFiles.sortWith(FILE_SIZE_DESC_COMPARATOR)

    fun capList(list: ArrayList<ScannedFile>): List<ScannedFile> =
      if (list.size <= MAX_CANDIDATES_PER_CATEGORY) list
      else ArrayList(list.subList(0, MAX_CANDIDATES_PER_CATEGORY))

    val duplicateGroups =
      precomputedDuplicates
        ?: findDuplicateGroups(
          files = snapshot.files,
          minBytes = duplicateMinBytes,
          maxCandidates = maxDuplicateCandidates,
          rootPath = normRoot,
          isActive = isActive,
        )

    return CleanCandidateIndex(
      junkFiles = capList(junkFiles),
      apkFiles = capList(apkFiles),
      allLargeCandidates = capList(allLargeCandidates),
      largeCandidateFloorBytes = largeFloor,
      allScreenshotCandidates = capList(allScreenshotCandidates),
      allDownloadCandidates = capList(allDownloadCandidates),
      duplicateGroups = duplicateGroups,
      duplicateMinBytes = duplicateMinBytes,
    )
  }

  /**
   * Retains only cleanup-candidate [ScannedFile]s referenced by [index] inside
   * [StorageSnapshot.files], releasing hundreds of thousands of non-candidate file records after
   * scanning while keeping the full [StorageSnapshot.rootNode] treemap hierarchy intact.
   */
  fun compactSnapshot(snapshot: StorageSnapshot, index: CleanCandidateIndex): StorageSnapshot {
    val seen =
      java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ScannedFile, Boolean>())
    val retained = ArrayList<ScannedFile>()
    fun keepAll(list: List<ScannedFile>) {
      for (f in list) {
        if (seen.add(f)) retained += f
      }
    }
    keepAll(index.allLargeCandidates)
    keepAll(index.junkFiles)
    keepAll(index.apkFiles)
    keepAll(index.allScreenshotCandidates)
    keepAll(index.allDownloadCandidates)
    for (g in index.duplicateGroups) {
      if (seen.add(g.original)) retained += g.original
      keepAll(g.copies)
    }
    return if (retained.size == snapshot.files.size) snapshot else snapshot.copy(files = retained)
  }

  /**
   * Prunes deleted/trashed files from an existing [CleanCandidateIndex] in `O(candidates)` without
   * re-walking all files.
   */
  fun pruneCandidateIndex(
    index: CleanCandidateIndex,
    isRemoved: (String) -> Boolean,
  ): CleanCandidateIndex {
    val survivingGroups =
      index.duplicateGroups.mapNotNull { g ->
        val keptFiles = g.allFiles.filterNot { isRemoved(it.path) }
        if (keptFiles.size < 2) {
          null
        } else {
          val ordered = orderOriginalFirst(keptFiles)
          g.copy(original = ordered.first(), copies = ordered.drop(1))
        }
      }
    return index.copy(
      junkFiles = index.junkFiles.filterNot { isRemoved(it.path) },
      apkFiles = index.apkFiles.filterNot { isRemoved(it.path) },
      allLargeCandidates = index.allLargeCandidates.filterNot { isRemoved(it.path) },
      allScreenshotCandidates = index.allScreenshotCandidates.filterNot { isRemoved(it.path) },
      allDownloadCandidates = index.allDownloadCandidates.filterNot { isRemoved(it.path) },
      duplicateGroups = survivingGroups,
    )
  }

  /**
   * Evaluates all recommendation cards in `O(candidates)` from a pre-built [CleanCandidateIndex].
   */
  fun evaluateFromIndex(
    snapshot: StorageSnapshot,
    index: CleanCandidateIndex,
    options: CleanFilterOptions = CleanFilterOptions(),
    nowMs: Long = snapshot.scannedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
  ): CleanRecommendationsReport {
    val screenshotCutoffMs =
      if (options.screenshotMinAgeDays <= 0) {
        Long.MAX_VALUE
      } else {
        nowMs - options.screenshotMinAgeDays.toLong().coerceAtMost(36_500L) * DAY_MS
      }
    val downloadCutoffMs =
      if (options.downloadMinAgeDays <= 0) {
        Long.MAX_VALUE
      } else {
        nowMs - options.downloadMinAgeDays.toLong().coerceAtMost(36_500L) * DAY_MS
      }

    val junkFiles = index.junkFiles
    val apkFiles = index.apkFiles
    val duplicateGroups = index.duplicateGroups

    val screenshotFiles =
      if (screenshotCutoffMs == Long.MAX_VALUE) {
        index.allScreenshotCandidates
      } else {
        index.allScreenshotCandidates.filter { isOlderThanCutoff(it.modified, screenshotCutoffMs) }
      }
    val oldDownloadFiles =
      if (downloadCutoffMs == Long.MAX_VALUE) {
        index.allDownloadCandidates
      } else {
        index.allDownloadCandidates.filter { isOlderThanCutoff(it.modified, downloadCutoffMs) }
      }
    val largeFiles =
      if (options.largeFileMinBytes >= index.largeCandidateFloorBytes) {
        if (options.largeFileMinBytes == index.largeCandidateFloorBytes) {
          index.allLargeCandidates
        } else {
          index.allLargeCandidates.filter { it.size >= options.largeFileMinBytes }
        }
      } else {
        snapshot.files
          .filter { it.size >= options.largeFileMinBytes }
          .sortedWith(FILE_SIZE_DESC_COMPARATOR)
      }

    val filterableWithCandidates = LinkedHashSet<CleanCategoryId>(3)
    if (index.allLargeCandidates.isNotEmpty() || largeFiles.isNotEmpty()) {
      filterableWithCandidates += CleanCategoryId.LargeFiles
    }
    if (index.allScreenshotCandidates.isNotEmpty()) {
      filterableWithCandidates += CleanCategoryId.OldScreenshots
    }
    if (index.allDownloadCandidates.isNotEmpty()) {
      filterableWithCandidates += CleanCategoryId.OldDownloads
    }

    val cards = ArrayList<CleanRecommendationCardModel>(8)

    // 0. Dedicated Trash recommendation when Trash exceeds threshold (> 500 MB by default)
    val effectiveTrashMin = options.trashRecommendationMinBytes.coerceAtLeast(0L)
    val showDedicatedTrashCard = snapshot.trashBytes > effectiveTrashMin
    if (showDedicatedTrashCard) {
      val trashItems = snapshot.trashItemCount.coerceAtLeast(1)
      cards +=
        CleanRecommendationCardModel(
          id = CleanCategoryId.Trash,
          reclaimableBytes = snapshot.trashBytes,
          itemCount = trashItems,
          includesTrashBytes = snapshot.trashBytes,
          includesTrashCount = trashItems,
        )
    }

    // 1. Temporary & Junk Files (shared-storage temp/junk files + clearable app cache; Trash is
    // completely
    //    separated into CleanCategoryId.Trash rather than bundled into Temporary & junk files)
    val junkFileBytes = junkFiles.fold(0L) { acc, f -> StorageAnalyzer.saturatingAdd(acc, f.size) }
    val totalJunkBytes = StorageAnalyzer.saturatingAdd(junkFileBytes, snapshot.appCacheBytes)
    val totalJunkItems =
      (junkFiles.size.toLong() + (if (snapshot.appCacheBytes > 0L) 1L else 0L))
        .coerceAtMost(Int.MAX_VALUE.toLong())
        .toInt()
    if (totalJunkBytes > 0L || totalJunkItems > 0) {
      cards +=
        CleanRecommendationCardModel(
          id = CleanCategoryId.JunkFiles,
          reclaimableBytes = totalJunkBytes,
          itemCount = totalJunkItems,
          files = junkFiles,
          includesTrashBytes = 0L,
          includesTrashCount = 0,
          includesAppCacheBytes = snapshot.appCacheBytes,
        )
    }

    // 2. Duplicate Files
    if (duplicateGroups.isNotEmpty()) {
      val dupBytes =
        duplicateGroups.fold(0L) { acc, g ->
          StorageAnalyzer.saturatingAdd(acc, g.reclaimableBytes)
        }
      val dupCopies = duplicateGroups.flatMap { it.copies }
      cards +=
        CleanRecommendationCardModel(
          id = CleanCategoryId.DuplicateFiles,
          reclaimableBytes = dupBytes,
          itemCount = dupCopies.size,
          files = dupCopies,
          duplicateGroups = duplicateGroups,
        )
    }

    // 3. Large Files
    if (largeFiles.isNotEmpty()) {
      val bytes = largeFiles.fold(0L) { acc, f -> StorageAnalyzer.saturatingAdd(acc, f.size) }
      cards +=
        CleanRecommendationCardModel(
          id = CleanCategoryId.LargeFiles,
          reclaimableBytes = bytes,
          itemCount = largeFiles.size,
          files = largeFiles,
        )
    }

    // 4. Old Downloaded Files
    if (oldDownloadFiles.isNotEmpty()) {
      val bytes = oldDownloadFiles.fold(0L) { acc, f -> StorageAnalyzer.saturatingAdd(acc, f.size) }
      cards +=
        CleanRecommendationCardModel(
          id = CleanCategoryId.OldDownloads,
          reclaimableBytes = bytes,
          itemCount = oldDownloadFiles.size,
          files = oldDownloadFiles,
        )
    }

    // 5. Old Screenshots
    if (screenshotFiles.isNotEmpty()) {
      val bytes = screenshotFiles.fold(0L) { acc, f -> StorageAnalyzer.saturatingAdd(acc, f.size) }
      cards +=
        CleanRecommendationCardModel(
          id = CleanCategoryId.OldScreenshots,
          reclaimableBytes = bytes,
          itemCount = screenshotFiles.size,
          files = screenshotFiles,
        )
    }

    // 6. Downloaded APK Installers
    if (apkFiles.isNotEmpty()) {
      val bytes = apkFiles.fold(0L) { acc, f -> StorageAnalyzer.saturatingAdd(acc, f.size) }
      cards +=
        CleanRecommendationCardModel(
          id = CleanCategoryId.DownloadedApks,
          reclaimableBytes = bytes,
          itemCount = apkFiles.size,
          files = apkFiles,
        )
    }

    // Sort data-backed cards so the largest storage wins appear first,
    // then append the zero-permission Unused Apps system handoff card.
    cards.sortWith { a, b ->
      val byBytes = b.reclaimableBytes.compareTo(a.reclaimableBytes)
      if (byBytes != 0) byBytes else a.id.ordinal.compareTo(b.id.ordinal)
    }

    cards +=
      CleanRecommendationCardModel(
        id = CleanCategoryId.UnusedApps,
        reclaimableBytes = 0L,
        itemCount = 0,
        isSystemActionOnly = true,
      )

    // Compute honest deduplicated reclaimable total across all suggested files + Trash + staged
    // cache.
    val uniqueReclaimableByPath = HashMap<String, Long>()
    for (card in cards) {
      if (card.isSystemActionOnly) continue
      val eligibleFiles =
        if (card.id == CleanCategoryId.DuplicateFiles) {
          card.duplicateGroups.flatMap { it.copies }
        } else {
          card.files
        }
      for (f in eligibleFiles) {
        uniqueReclaimableByPath[f.path] = f.size
      }
    }
    var uniqueTotal =
      uniqueReclaimableByPath.values.fold(0L) { acc, sz -> StorageAnalyzer.saturatingAdd(acc, sz) }
    if (showDedicatedTrashCard) {
      uniqueTotal = StorageAnalyzer.saturatingAdd(uniqueTotal, snapshot.trashBytes)
    }
    uniqueTotal = StorageAnalyzer.saturatingAdd(uniqueTotal, snapshot.appCacheBytes)

    return CleanRecommendationsReport(
      cards = cards,
      duplicateGroups = duplicateGroups,
      totalUniqueReclaimableBytes = uniqueTotal,
      filterOptions = options,
      filterableCategoriesWithCandidates = filterableWithCandidates,
    )
  }

  /**
   * Evaluates all recommendation categories from [snapshot].
   *
   * Pass [precomputedDuplicates] when re-filtering without a pre-built [CleanCandidateIndex] so
   * duplicate SHA-256 hashes do not need to be recomputed from disk.
   */
  fun analyze(
    snapshot: StorageSnapshot,
    options: CleanFilterOptions = CleanFilterOptions(),
    nowMs: Long = snapshot.scannedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
    precomputedDuplicates: List<DuplicateGroup>? = null,
    maxDuplicateCandidates: Int = 5_000,
    isActive: () -> Boolean = { true },
  ): CleanRecommendationsReport {
    val index =
      buildCandidateIndex(
        snapshot = snapshot,
        initialLargeMinBytes = options.largeFileMinBytes,
        duplicateMinBytes = options.duplicateMinBytes,
        nowMs = nowMs,
        precomputedDuplicates = precomputedDuplicates,
        maxDuplicateCandidates = maxDuplicateCandidates,
        isActive = isActive,
      )
    return evaluateFromIndex(
      snapshot = snapshot,
      index = index,
      options = options,
      nowMs = nowMs,
    )
  }

  /**
   * Returns the default safe selection for duplicate groups: all redundant copies, never any
   * [DuplicateGroup.original].
   */
  fun defaultDuplicateCopySelection(groups: List<DuplicateGroup>): Set<String> =
    groups.flatMapTo(LinkedHashSet()) { g -> g.copies.map { it.path } }

  /**
   * Counts how many duplicate groups have ALL copies (including [DuplicateGroup.original]) selected
   * in [selection].
   */
  fun countGroupsWithAllCopiesSelected(groups: List<DuplicateGroup>, selection: Set<String>): Int =
    groups.count { g ->
      g.original.path in selection && g.copies.all { it.path in selection }
    }

  private val FILE_SIZE_DESC_COMPARATOR =
    Comparator<ScannedFile> { a, b ->
      val bySize = b.size.compareTo(a.size)
      if (bySize != 0) bySize else naturalCompare(a.name, b.name)
    }

  private fun isOlderThanCutoff(modifiedMs: Long, cutoffMs: Long): Boolean {
    if (cutoffMs == Long.MAX_VALUE) return true
    // Treat unknown/0 timestamps conservatively (do not flag as "old" unless cutoff includes all).
    return modifiedMs in 1L..cutoffMs
  }

  private fun extensionLower(name: String): String {
    val dot = name.lastIndexOf('.')
    return if (dot > 0 && dot < name.lastIndex) name.substring(dot + 1).lowercase(Locale.ROOT)
    else ""
  }

  private fun relativeSegments(path: String, normRoot: String): List<String> {
    val rel =
      if (normRoot != "/" && path.startsWith("$normRoot/")) {
        path.removePrefix("$normRoot/")
      } else {
        path.trimStart('/')
      }
    return if (rel.isEmpty()) emptyList() else rel.split('/').filter { it.isNotEmpty() }
  }

  private fun computeParentDirFlags(parentPath: String, normRoot: String): Int {
    val dirSegs = relativeSegments(parentPath, normRoot)
    if (dirSegs.isEmpty()) return 0
    var flags = 0
    val top = dirSegs[0]
    if (top.equals("Download", ignoreCase = true) || top.equals("Downloads", ignoreCase = true)) {
      flags = flags or DIR_FLAG_DOWNLOADS
    }
    for (i in dirSegs.indices) {
      val seg = dirSegs[i]
      val lower = seg.lowercase(Locale.ROOT)
      val prev = dirSegs.getOrNull(i - 1)
      if (
        lower == ".thumbnails" ||
          (lower == "thumbnails" &&
            (prev?.equals("DCIM", ignoreCase = true) == true ||
              prev?.equals("Pictures", ignoreCase = true) == true))
      ) {
        flags = flags or DIR_FLAG_THUMBNAILS
      }
      // Only flag hidden dot-cache folders (never arbitrary user-named "temp" / "tmp" folders like
      // Documents/Temp/).
      if (lower == ".cache") {
        flags = flags or DIR_FLAG_TEMP_CACHE
      }
      if (lower == "logs" || lower == "log") {
        flags = flags or DIR_FLAG_LOGS
      }
      if (lower == "screenshots") {
        flags = flags or DIR_FLAG_SCREENSHOTS
      }
    }
    return flags
  }

  private fun isJunkFileWithDirFlags(
    file: ScannedFile,
    dirFlags: Int,
    staleIncompleteCutoffMs: Long,
  ): Boolean {
    val lowerName = file.name.lowercase(Locale.ROOT)
    // Never flag MediaStore Trash files (.trashed-*) or .nomedia markers (e.g.
    // DCIM/.thumbnails/.nomedia).
    if (lowerName == ".nomedia" || lowerName.startsWith(".trashed-")) return false
    if (lowerName in JUNK_EXACT_NAMES) return true
    if (lowerName.startsWith(".thumbdata")) return true

    val ext = extensionLower(file.name)
    if (ext in IMMEDIATE_JUNK_EXTENSIONS) return true
    if (
      ext in AGED_TEMP_JUNK_EXTENSIONS && isOlderThanCutoff(file.modified, staleIncompleteCutoffMs)
    ) {
      return true
    }
    if (
      ext in INCOMPLETE_DOWNLOAD_EXTENSIONS &&
        isOlderThanCutoff(file.modified, staleIncompleteCutoffMs)
    ) {
      return true
    }
    if ((dirFlags and DIR_FLAG_THUMBNAILS) != 0) return true
    if (
      (dirFlags and DIR_FLAG_TEMP_CACHE) != 0 &&
        file.size > 0L &&
        isOlderThanCutoff(file.modified, staleIncompleteCutoffMs)
    ) {
      return true
    }
    if (ext == "log" && (dirFlags and DIR_FLAG_LOGS) != 0) return true
    return false
  }

  private fun isScreenshotFileWithDirFlags(file: ScannedFile, dirFlags: Int): Boolean {
    if (file.kind != FileKind.Image) return false
    if ((dirFlags and DIR_FLAG_SCREENSHOTS) != 0) return true
    val lower = file.name.lowercase(Locale.ROOT)
    return lower.startsWith("screenshot_") ||
      lower.startsWith("screenshot-") ||
      lower.startsWith("screen_shot_") ||
      lower.startsWith("screencap_")
  }

  internal fun isJunkFile(
    file: ScannedFile,
    normRoot: String,
    staleIncompleteCutoffMs: Long,
  ): Boolean =
    isJunkFileWithDirFlags(
      file,
      computeParentDirFlags(file.parentPath, normRoot),
      staleIncompleteCutoffMs,
    )

  internal fun isScreenshotFile(file: ScannedFile, normRoot: String): Boolean =
    isScreenshotFileWithDirFlags(file, computeParentDirFlags(file.parentPath, normRoot))

  internal fun isInDownloadsTree(file: ScannedFile, normRoot: String): Boolean =
    (computeParentDirFlags(file.parentPath, normRoot) and DIR_FLAG_DOWNLOADS) != 0

  internal fun isApkInstaller(file: ScannedFile): Boolean {
    if (file.kind == FileKind.Apk) return true
    val ext = extensionLower(file.name)
    return ext == "apks"
  }

  /**
   * 3-stage exact content duplicate finder:
   * 1. Group regular files (`size >= minBytes`) by exact byte length (`count >= 2`).
   * 2. Compute fast 8 KB edge digest (first 4 KB + last 4 KB + size) to prune non-matching files.
   * 3. Compute full streaming SHA-256 (`NOFOLLOW_LINKS`, regular file verified) on surviving
   *    candidates.
   */
  fun findDuplicateGroups(
    files: List<ScannedFile>,
    minBytes: Long = 4_096L,
    maxCandidates: Int = 5_000,
    rootPath: String = "",
    isActive: () -> Boolean = { true },
  ): List<DuplicateGroup> {
    if (files.size < 2 || maxCandidates <= 0 || !isActive()) return emptyList()
    val effectiveMin = minBytes.coerceAtLeast(1L)
    val normRoot = rootPath.takeIf { it.isNotBlank() }?.let { FsPath.normalize(it) } ?: ""
    val canonicalRoot =
      normRoot
        .takeIf { it.isNotBlank() }
        ?.let {
          runCatching { FsPath.normalize(java.io.File(it).canonicalPath) }.getOrNull()
        }

    // Stage 1: Exact byte size bucketing
    val bySize = HashMap<Long, MutableList<ScannedFile>>()
    for (f in files) {
      if (f.size >= effectiveMin) {
        bySize.getOrPut(f.size) { ArrayList(2) }.add(f)
      }
    }

    val sizeMatched = bySize.entries.filter { it.value.size >= 2 }.sortedByDescending { it.key }

    if (sizeMatched.isEmpty()) return emptyList()

    val groups = ArrayList<DuplicateGroup>()
    var inspectedCandidates = 0

    for ((unitSize, sameSizeFiles) in sizeMatched) {
      if (!isActive() || inspectedCandidates >= maxCandidates) break

      // Stage 2: Fast 8 KB head+tail partial fingerprint (deduplicating hardlinks by inode/fileKey)
      val seenFileKeysInBucket = HashSet<Any>()
      val byEdgeHash = HashMap<String, MutableList<ScannedFile>>()
      for (candidate in sameSizeFiles) {
        if (!isActive() || inspectedCandidates >= maxCandidates) break
        inspectedCandidates++
        val fileKey = readRegularFileKeyNoFollow(candidate.path, unitSize, normRoot, canonicalRoot)
        if (fileKey == INVALID_FILE_KEY) continue
        if (fileKey != null && !seenFileKeysInBucket.add(fileKey)) continue
        val edgeHash =
          computeEdgeDigestNoFollow(candidate.path, unitSize, normRoot, canonicalRoot) ?: continue
        byEdgeHash.getOrPut(edgeHash) { ArrayList(2) }.add(candidate)
      }

      // Stage 3: Full streaming SHA-256 verification on edge-matched collisions
      for ((edgeKey, edgeBucket) in byEdgeHash) {
        if (edgeBucket.size < 2 || !isActive()) continue
        val preverifiedFullSha =
          if (edgeKey.startsWith("full:")) edgeKey.removePrefix("full:") else null
        val byFullSha = LinkedHashMap<String, MutableList<ScannedFile>>()
        for (candidate in edgeBucket) {
          if (!isActive()) break
          val sha =
            preverifiedFullSha
              ?: computeFullSha256NoFollow(
                candidate.path,
                unitSize,
                normRoot,
                canonicalRoot,
                isActive,
              )
              ?: continue
          byFullSha.getOrPut(sha) { ArrayList(2) }.add(candidate)
        }
        for ((sha, verified) in byFullSha) {
          if (verified.size >= 2) {
            val ordered = orderOriginalFirst(verified)
            groups +=
              DuplicateGroup(
                sha256 = sha,
                unitBytes = unitSize,
                original = ordered.first(),
                copies = ordered.drop(1),
              )
          }
        }
      }
    }

    groups.sortWith { a, b ->
      val byBytes = b.reclaimableBytes.compareTo(a.reclaimableBytes)
      if (byBytes != 0) byBytes else naturalCompare(a.original.name, b.original.name)
    }
    return groups
  }

  /**
   * Orders an exact-duplicate cluster so index `0` is the canonical **Original** to keep:
   * 1. Prefers filenames WITHOUT copy suffixes (`" (1)"`, `" copy"`, `"-copy"`, etc.).
   * 2. Prefers files outside hidden/trash/temp folders.
   * 3. Prefers the earliest valid `modified > 0` timestamp.
   * 4. Tie-breaks by shortest path, then lexicographical path for determinism.
   */
  internal fun orderOriginalFirst(cluster: List<ScannedFile>): List<ScannedFile> =
    cluster.sortedWith(
      Comparator { a, b ->
        val aSuffixed = hasCopySuffix(a.name)
        val bSuffixed = hasCopySuffix(b.name)
        if (aSuffixed != bSuffixed) return@Comparator if (aSuffixed) 1 else -1

        if (a.hasHiddenAncestor != b.hasHiddenAncestor) {
          return@Comparator if (a.hasHiddenAncestor) 1 else -1
        }

        val aMod = if (a.modified > 0L) a.modified else Long.MAX_VALUE
        val bMod = if (b.modified > 0L) b.modified else Long.MAX_VALUE
        val byMod = aMod.compareTo(bMod)
        if (byMod != 0) return@Comparator byMod

        val byLen = a.path.length.compareTo(b.path.length)
        if (byLen != 0) byLen else a.path.compareTo(b.path)
      },
    )

  internal fun hasCopySuffix(fileName: String): Boolean {
    val stem = fileName.substringBeforeLast('.', fileName)
    return COPY_SUFFIX_REGEX.containsMatchIn(stem)
  }

  private val INVALID_FILE_KEY = Any()

  private fun readRegularFileKeyNoFollow(
    path: String,
    expectedSize: Long,
    normRoot: String,
    canonicalRoot: String?,
  ): Any? {
    if (path.isEmpty() || path.contains('\u0000')) return INVALID_FILE_KEY
    if (
      normRoot.isNotBlank() &&
        StorageAnalyzer.hasSymlinkAncestorWithin(path, normRoot, canonicalRoot)
    ) {
      return INVALID_FILE_KEY
    }
    return try {
      val attrs =
        Files.readAttributes(
          Paths.get(path),
          BasicFileAttributes::class.java,
          LinkOption.NOFOLLOW_LINKS,
        )
      if (
        attrs.isRegularFile &&
          !attrs.isSymbolicLink &&
          !attrs.isDirectory &&
          !attrs.isOther &&
          attrs.size() == expectedSize
      ) {
        attrs.fileKey()
      } else {
        INVALID_FILE_KEY
      }
    } catch (_: Exception) {
      INVALID_FILE_KEY
    }
  }

  private fun verifyRegularFileSizeNoFollow(
    path: String,
    expectedSize: Long,
    normRoot: String,
    canonicalRoot: String?,
  ): Boolean =
    readRegularFileKeyNoFollow(path, expectedSize, normRoot, canonicalRoot) !== INVALID_FILE_KEY

  private fun computeEdgeDigestNoFollow(
    path: String,
    expectedSize: Long,
    normRoot: String,
    canonicalRoot: String?,
  ): String? {
    if (!verifyRegularFileSizeNoFollow(path, expectedSize, normRoot, canonicalRoot)) return null
    return try {
      val nioPath = Paths.get(path)
      val md = MessageDigest.getInstance("SHA-256")
      // Open with LinkOption.NOFOLLOW_LINKS (O_NOFOLLOW) so a TOCTOU symlink swap fails atomically
      // at open().
      Files.newByteChannel(nioPath, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { ch ->
        if (ch.size() != expectedSize) return null
        if (expectedSize <= PARTIAL_HASH_EDGE_BYTES * 2L) {
          val buf = ByteBuffer.allocate(expectedSize.toInt())
          while (buf.hasRemaining()) {
            val n = ch.read(buf)
            if (n <= 0) break
          }
          if (buf.hasRemaining()) return null
          buf.flip()
          md.update(buf)
        } else {
          val head = ByteBuffer.allocate(PARTIAL_HASH_EDGE_BYTES)
          while (head.hasRemaining()) {
            val n = ch.read(head)
            if (n <= 0) return null
          }
          head.flip()
          md.update(head)

          ch.position(expectedSize - PARTIAL_HASH_EDGE_BYTES)
          val tail = ByteBuffer.allocate(PARTIAL_HASH_EDGE_BYTES)
          while (tail.hasRemaining()) {
            val n = ch.read(tail)
            if (n <= 0) return null
          }
          tail.flip()
          md.update(tail)
        }
      }
      if (!verifyRegularFileSizeNoFollow(path, expectedSize, normRoot, canonicalRoot)) return null
      val hex = md.digest().joinToString("") { "%02x".format(it) }
      if (expectedSize <= PARTIAL_HASH_EDGE_BYTES * 2L) "full:$hex" else "edge:$hex"
    } catch (_: Exception) {
      null
    }
  }

  private fun computeFullSha256NoFollow(
    path: String,
    expectedSize: Long,
    normRoot: String,
    canonicalRoot: String?,
    isActive: () -> Boolean,
  ): String? {
    if (!verifyRegularFileSizeNoFollow(path, expectedSize, normRoot, canonicalRoot)) return null
    return try {
      val nioPath = Paths.get(path)
      val md = MessageDigest.getInstance("SHA-256")
      var totalRead = 0L
      Files.newByteChannel(nioPath, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { ch ->
        if (ch.size() != expectedSize) return null
        val buf = ByteBuffer.allocate(FULL_HASH_BUFFER_BYTES)
        while (true) {
          if (!isActive()) return null
          buf.clear()
          val n = ch.read(buf)
          if (n < 0) break
          if (n == 0) continue
          buf.flip()
          md.update(buf)
          totalRead += n
          if (totalRead > expectedSize) return null
        }
      }
      if (
        totalRead != expectedSize ||
          !verifyRegularFileSizeNoFollow(path, expectedSize, normRoot, canonicalRoot)
      )
        return null
      md.digest().joinToString("") { "%02x".format(it) }
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Ordered candidate system intent action strings to open Android's built-in Unused Apps / App
   * Storage screen without requesting `QUERY_ALL_PACKAGES` or `PACKAGE_USAGE_STATS`.
   *
   * In AOSP (`PermissionController/AndroidManifest.xml`), `ManagePermissionsActivity` guards
   * [Intent.ACTION_MANAGE_UNUSED_APPS] with the signature/privileged `GRANT_RUNTIME_PERMISSIONS`
   * permission, causing direct unprivileged launches to throw `SecurityException`. When that
   * occurs, we fall back immediately to AOSP's exported `Settings$AppDashboardActivity`
   * ([android.provider.Settings.ACTION_APPLICATION_SETTINGS]) with `:settings:fragment_args_key =
   * "hibernated_apps"` so `Settings -> Apps` scrolls straight to and highlights the **Unused apps**
   * row.
   */
  @SuppressLint("InlinedApi")
  val UNUSED_APPS_INTENT_ACTIONS: List<String> =
    listOf(
      Intent.ACTION_MANAGE_UNUSED_APPS,
      android.provider.Settings.ACTION_APPLICATION_SETTINGS,
      android.provider.Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS,
      android.provider.Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS,
      android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
    )

  private fun Intent.withUnusedAppsHighlightExtras(): Intent = apply {
    putExtra(EXTRA_SETTINGS_FRAGMENT_ARG_KEY, HIBERNATED_APPS_PREF_KEY)
    putExtra(
      EXTRA_SETTINGS_SHOW_FRAGMENT_ARGS,
      Bundle().apply { putString(EXTRA_SETTINGS_FRAGMENT_ARG_KEY, HIBERNATED_APPS_PREF_KEY) },
    )
  }

  /**
   * Builds `FLAG_ACTIVITY_NEW_TASK` candidate intents ordered from most-specific Unused Apps UI
   * down to universal App / Storage Settings fallbacks.
   */
  @SuppressLint("InlinedApi")
  fun unusedAppsCandidateIntents(addNewTaskFlag: Boolean = true): List<Intent> =
    listOf(
        // 1. Direct Unused Apps action (succeeds if OS/OEM exposes an unprivileged trampoline).
        Intent(Intent.ACTION_MANAGE_UNUSED_APPS),
        // 2. Explicit AOSP Settings -> Apps dashboard (`AppDashboardFragment` / `res/xml/apps.xml`)
        //    scrolled to & pulsing/highlighting the `hibernated_apps` ("Unused apps") preference
        // row.
        Intent(android.provider.Settings.ACTION_APPLICATION_SETTINGS).apply {
          component = ComponentName(AOSP_SETTINGS_PACKAGE, AOSP_APP_DASHBOARD_ACTIVITY)
          withUnusedAppsHighlightExtras()
        },
        // 3. Package-agnostic Settings -> Apps dashboard with the same `hibernated_apps` highlight
        // extras (OEM ROMs).
        Intent(android.provider.Settings.ACTION_APPLICATION_SETTINGS).apply {
          withUnusedAppsHighlightExtras()
        },
        // 4. Legacy / fallback application & storage screens.
        Intent(android.provider.Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS),
        Intent(android.provider.Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS),
        Intent(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
      )
      .onEach { intent ->
        if (addNewTaskFlag) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }

  /**
   * Opens the best available system Unused Apps / Applications Settings page, returning `true` on
   * launch.
   */
  fun launchManageUnusedApps(context: Context): Boolean {
    val needsNewTask = context !is android.app.Activity
    for (intent in unusedAppsCandidateIntents(addNewTaskFlag = needsNewTask)) {
      val started = runCatching {
        context.startActivity(intent)
        true
      }
        .getOrDefault(false)
      if (started) return true
    }
    return false
  }
}
