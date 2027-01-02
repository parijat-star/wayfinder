// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.app.Application
import android.content.Context
import com.droid.wayfinder.R
import com.droid.wayfinder.data.CleanCandidateIndex
import com.droid.wayfinder.data.CleanCategoryId
import com.droid.wayfinder.data.CleanFilterOptions
import com.droid.wayfinder.data.CleanRecommendationCardModel
import com.droid.wayfinder.data.CleanRecommendations
import com.droid.wayfinder.data.CleanRecommendationsReport
import com.droid.wayfinder.data.CleanScanProgress
import com.droid.wayfinder.data.CleanSnapshotCache
import com.droid.wayfinder.data.DiskNode
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.FsSpace
import com.droid.wayfinder.data.StorageAnalyzer
import com.droid.wayfinder.data.StorageSnapshot
import com.droid.wayfinder.data.TreemapColorMode
import com.droid.wayfinder.data.TreemapTile
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Active sub-tab on compact/medium single-column viewports (`< 840.dp` content pane width). */
enum class CleanCompactSection {
  Recommendations,
  StorageMap,
}

/**
 * Unique key for treemap tile selection so multiple coalesced type tiles in one folder never
 * collide.
 */
data class TreemapSelectionKey(
  val path: String,
  val isCoalescedGroup: Boolean,
  val kind: FileKind,
)

/**
 * Isolated UI state for the `clean://` Storage Analyzer & Smart Cleanup section.
 *
 * Kept separate from [AppState] so rapid scan progress updates, treemap hover inspection, and merge
 * paths across sibling branches remain decoupled from global window state.
 */
data class CleanUiState(
  val scanning: Boolean = false,
  val checkingCache: Boolean = false,
  val progress: CleanScanProgress? = null,
  val snapshot: StorageSnapshot? = null,
  val report: CleanRecommendationsReport? = null,
  val uninitializedVolumeSpace: FsSpace? = null,
  val rootVolumePath: String = "",
  val zoomPath: String = "",
  val colorMode: TreemapColorMode = TreemapColorMode.ByFileType,
  val includeHidden: Boolean = true,
  val mapExpanded: Boolean = false,
  val compactSection: CleanCompactSection = CleanCompactSection.Recommendations,
  val filterOptions: CleanFilterOptions = CleanFilterOptions(),
  val activeReviewCategory: CleanCategoryId? = null,
  val reviewSelectedPaths: Set<String> = emptySet(),
  val reviewIncludeAppCache: Boolean = true,
  val reviewIncludeTrash: Boolean = false,
  val selectedTreemapPath: String? = null,
  val selectedTreemapKey: TreemapSelectionKey? = null,
  val forceRecommendationsStale: Boolean = false,
  val snapshotGeneration: Long = 0L,
  val nowMs: Long = System.currentTimeMillis(),
) {
  /** Directory node currently displayed as the root of the WinDirStat treemap. */
  val currentZoomNode: DiskNode?
    get() {
      val root = snapshot?.rootNode ?: return null
      if (zoomPath.isBlank() || FsPath.normalize(zoomPath) == FsPath.normalize(root.path))
        return root
      return root.findDirNode(zoomPath) ?: root
    }

  /** True when the treemap is zoomed into a subdirectory beneath [rootVolumePath]. */
  val canZoomOut: Boolean
    get() {
      val snap = snapshot ?: return false
      val cur = currentZoomNode ?: return false
      return FsPath.normalize(cur.path) != FsPath.normalize(snap.rootPath)
    }

  /** Breadcrumb `(label, dirPath)` chain from [rootVolumePath] down to [currentZoomNode]. */
  fun zoomBreadcrumbs(rootLabel: String): List<Pair<String, String>> {
    val snap = snapshot ?: return emptyList()
    val cur = currentZoomNode ?: return listOf(rootLabel to snap.rootPath)
    val normRoot = FsPath.normalize(snap.rootPath)
    val normCur = FsPath.normalize(cur.path)
    val out = ArrayList<Pair<String, String>>()
    out += rootLabel to normRoot
    if (normCur != normRoot && FsPath.isWithin(normRoot, normCur)) {
      val rel = normCur.removePrefix(normRoot).trim('/')
      if (rel.isNotEmpty()) {
        var acc = normRoot
        for (seg in rel.split('/').filter { it.isNotEmpty() }) {
          acc = FsPath.child(acc, seg)
          out += seg to acc
        }
      }
    }
    return out
  }

  /**
   * Milliseconds elapsed since [snapshot] finished scanning (`0` when no snapshot is loaded; fails
   * closed on clock skew).
   */
  val scanAgeMs: Long
    get() = snapshot?.let { CleanSnapshotCache.safeAgeMs(it.scannedAtMs, nowMs) } ?: 0L

  /**
   * True when the loaded [snapshot] is at least [CleanSnapshotCache.RECOMMENDATIONS_STALE_AFTER_MS]
   * old (or invalidated after an untracked Undo/Restore mutation): the visual storage treemap
   * remains browsable, while file cleanup recommendations are hidden until the user rescans so they
   * never view or delete stale files.
   */
  val recommendationsStale: Boolean
    get() =
      snapshot != null &&
        (forceRecommendationsStale ||
          scanAgeMs >= CleanSnapshotCache.RECOMMENDATIONS_STALE_AFTER_MS)

  val activeReviewCard: CleanRecommendationCardModel?
    get() =
      if (recommendationsStale) null
      else activeReviewCategory?.let { cat -> report?.cardForReview(cat) }

  /** Total bytes currently selected in the active category review sub-view. */
  val activeReviewSelectedBytes: Long
    get() {
      val card = activeReviewCard ?: return 0L
      val allCandidateFiles =
        if (card.id == CleanCategoryId.DuplicateFiles) {
          card.duplicateGroups.flatMap { it.allFiles }
        } else {
          card.files
        }
      var sum = 0L
      for (f in allCandidateFiles) {
        if (f.path in reviewSelectedPaths) {
          sum = StorageAnalyzer.saturatingAdd(sum, f.size)
        }
      }
      if (card.id == CleanCategoryId.JunkFiles) {
        if (reviewIncludeAppCache) {
          sum = StorageAnalyzer.saturatingAdd(sum, card.includesAppCacheBytes)
        }
        if (reviewIncludeTrash) {
          sum = StorageAnalyzer.saturatingAdd(sum, card.includesTrashBytes)
        }
      }
      return sum
    }
}

/**
 * Coordinates background storage scanning, duplicate SHA-256 detection, treemap drill-down, and
 * selection synchronization for [CleanView].
 */
internal class CleanController(
  private val app: Application,
  private val scope: CoroutineScope,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val privateDirsProvider: () -> List<String>,
  private val isTrashPath: (String) -> Boolean,
  private val trashSummaryProvider: () -> Pair<Long, Int>,
  private val spaceProvider: (String) -> FsSpace? = { com.droid.wayfinder.data.FileInfo.space(it) },
  private val activeViewArchiveDirsProvider: () -> Set<String> = { emptySet() },
  private val onSyncCleanTabState:
    (
      loading: Boolean,
      entries: List<FileEntry>,
      selectedPaths: Set<String>,
      focusedPath: String?,
    ) -> Unit,
  private val onToast: (String) -> Unit,
) {
  private val _state = MutableStateFlow(CleanUiState())
  val state: StateFlow<CleanUiState> = _state.asStateFlow()

  private var scanJob: Job? = null
  private var cacheLoadJob: Job? = null
  private var filterJob: Job? = null
  private val pruneMutex = Mutex()
  private val cacheIoMutex = Mutex()
  private var activeScanEpoch: Long = 0L
  @Volatile private var candidateIndex: CleanCandidateIndex? = null

  internal var clockMs: () -> Long = { System.currentTimeMillis() }
  internal var cacheExpiryMs: Long = CleanSnapshotCache.CACHE_EXPIRY_MS
  internal var cacheBaseDirProvider: () -> File = { app.cacheDir }

  /**
   * Prepares the Clean section when navigated to without ever auto-starting a full disk scan:
   * - Reuses the in-memory [StorageSnapshot] if still within [cacheExpiryMs].
   * - Otherwise attempts to restore a valid persisted [CleanSnapshotCache] snapshot from disk.
   * - If no fresh cache exists, leaves [CleanUiState.snapshot] `null` so the UI prompts the user to
   *   scan.
   */
  fun ensureLoaded(
    defaultRootPath: String,
    availableRoots: Set<String> = emptySet(),
  ) {
    val normDefault = if (defaultRootPath.isNotBlank()) FsPath.normalize(defaultRootPath) else ""
    val cur = _state.value
    val curRoot = if (cur.rootVolumePath.isNotBlank()) FsPath.normalize(cur.rootVolumePath) else ""
    val keepCurrentVolume =
      curRoot.isNotBlank() && (availableRoots.isEmpty() || curRoot in availableRoots)
    val targetRoot = if (keepCurrentVolume) curRoot else normDefault
    if (targetRoot.isBlank()) return
    if (cur.scanning && curRoot == targetRoot && scanJob?.isActive == true) {
      onSyncCleanTabState(true, emptyList(), emptySet(), null)
      return
    }
    if (cur.checkingCache && curRoot == targetRoot && cacheLoadJob?.isActive == true) {
      return
    }
    val now = clockMs()
    val snap = cur.snapshot
    if (!cur.scanning && snap != null && curRoot == targetRoot) {
      val age = CleanSnapshotCache.safeAgeMs(snap.scannedAtMs, now)
      if (cacheExpiryMs > 0L && age < cacheExpiryMs) {
        refreshClock()
        syncCurrentEntriesToTab(loading = false)
        refreshLiveTrashAndAppCacheIfChanged(snap)
        return
      }
    }
    restoreFromCacheOrPrompt(targetRoot, includeHidden = cur.includeHidden)
  }

  private fun refreshLiveTrashAndAppCacheIfChanged(snap: StorageSnapshot) {
    scope.launch(ioDispatcher) {
      val (tb, tc) =
        runCatching { trashSummaryProvider() }.getOrDefault(snap.trashBytes to snap.trashItemCount)
      val cb = runCatching {
        StorageAnalyzer.measureClearableAppCache(
          cacheDir = app.cacheDir,
          activeViewArchiveDirs = activeViewArchiveDirsProvider(),
        )
      }
        .getOrDefault(snap.appCacheBytes)
      if (
        tb.coerceAtLeast(0L) != snap.trashBytes ||
          tc.coerceAtLeast(0) != snap.trashItemCount ||
          cb.coerceAtLeast(0L) != snap.appCacheBytes
      ) {
        onTrashMetadataChanged()
      }
    }
  }

  /**
   * Updates [CleanUiState.nowMs], pausing recommendations past 30m and evicting expired (>= 24h)
   * snapshots.
   */
  fun refreshClock() {
    val now = clockMs()
    val cur = _state.value
    val snap = cur.snapshot
    if (cur.scanning || snap == null) {
      if (cur.nowMs != now) {
        _state.update { it.copy(nowMs = now) }
      }
      return
    }
    val age = CleanSnapshotCache.safeAgeMs(snap.scannedAtMs, now)
    if (cacheExpiryMs <= 0L || age >= cacheExpiryMs) {
      val root = snap.rootPath
      val hidden = cur.includeHidden
      scope.launch(ioDispatcher) {
        CleanSnapshotCache.invalidate(cacheBaseDirProvider(), root)
      }
      restoreFromCacheOrPrompt(root, includeHidden = hidden)
      return
    }
    val becameStale =
      cur.forceRecommendationsStale || age >= CleanSnapshotCache.RECOMMENDATIONS_STALE_AFTER_MS
    val closedReview = becameStale && cur.activeReviewCategory != null
    _state.update { s ->
      s.copy(
        nowMs = now,
        activeReviewCategory = if (becameStale) null else s.activeReviewCategory,
        reviewSelectedPaths = if (becameStale) emptySet() else s.reviewSelectedPaths,
      )
    }
    if (closedReview) {
      syncCurrentEntriesToTab(loading = false)
    }
  }

  fun rescan(defaultRootPath: String) {
    val root = _state.value.rootVolumePath.ifBlank { defaultRootPath }
    if (root.isNotBlank()) {
      startScan(FsPath.normalize(root), includeHidden = _state.value.includeHidden)
    }
  }

  fun cancelScan() {
    if (!_state.value.scanning && scanJob?.isActive != true) return
    activeScanEpoch++
    scanJob?.cancel()
    scanJob = null
    _state.update { s ->
      s.copy(
        scanning = false,
        checkingCache = false,
        progress = null,
        nowMs = clockMs(),
      )
    }
    syncCurrentEntriesToTab(loading = false)
  }

  fun selectVolume(volumePath: String) {
    if (volumePath.isBlank()) return
    val norm = FsPath.normalize(volumePath)
    val curRoot =
      if (_state.value.rootVolumePath.isNotBlank()) FsPath.normalize(_state.value.rootVolumePath)
      else ""
    if (norm.isBlank() || norm == curRoot) return
    restoreFromCacheOrPrompt(norm, includeHidden = _state.value.includeHidden)
  }

  fun setIncludeHidden(include: Boolean, fallbackRootPath: String) {
    val cur = _state.value
    if (include == cur.includeHidden) return
    val root = cur.rootVolumePath.ifBlank { FsPath.normalize(fallbackRootPath) }
    if (root.isBlank()) {
      _state.update { it.copy(includeHidden = include) }
      return
    }
    if (cur.scanning) {
      startScan(root, includeHidden = include)
    } else if (cur.snapshot != null) {
      // Try cached scan for the toggled hidden-files mode first; if uncached, rescan since user was
      // already viewing a scan.
      restoreFromCacheOrPrompt(root, includeHidden = include, scanOnCacheMiss = true)
    } else {
      // Still on the pre-scan prompt: update chip & load any cached scan for that setting without
      // auto-scanning.
      restoreFromCacheOrPrompt(root, includeHidden = include, scanOnCacheMiss = false)
    }
  }

  fun toggleColorMode() {
    val next =
      when (_state.value.colorMode) {
        TreemapColorMode.ByDirectory -> TreemapColorMode.ByFileType
        TreemapColorMode.ByFileType -> TreemapColorMode.ByDirectory
      }
    setColorMode(next)
  }

  fun setColorMode(mode: TreemapColorMode) {
    if (_state.value.colorMode != mode) {
      _state.update { it.copy(colorMode = mode) }
    }
  }

  fun toggleMapExpanded() {
    _state.update { it.copy(mapExpanded = !it.mapExpanded) }
  }

  fun setCompactSection(section: CleanCompactSection) {
    if (_state.value.compactSection != section) {
      _state.update { it.copy(compactSection = section) }
    }
  }

  fun zoomInto(dirPath: String) {
    val snap = _state.value.snapshot ?: return
    val norm = FsPath.normalize(dirPath)
    val node = snap.rootNode.findDirNode(norm) ?: return
    _state.update {
      it.copy(
        zoomPath = node.path,
        selectedTreemapPath = null,
        selectedTreemapKey = null,
      )
    }
    syncCurrentEntriesToTab(loading = false)
  }

  fun zoomOut(): Boolean {
    val cur = _state.value
    val snap = cur.snapshot ?: return false
    val zoomNode = cur.currentZoomNode ?: return false
    val normRoot = FsPath.normalize(snap.rootPath)
    val normZoom = FsPath.normalize(zoomNode.path)
    if (normZoom == normRoot) return false
    val parent = FsPath.parent(normZoom)
    val nextZoom = if (parent != null && FsPath.isWithin(normRoot, parent)) parent else normRoot
    _state.update {
      it.copy(
        zoomPath = nextZoom,
        selectedTreemapPath = null,
        selectedTreemapKey = null,
      )
    }
    syncCurrentEntriesToTab(loading = false)
    return true
  }

  fun selectTreemapTile(tile: TreemapTile?) {
    val path = tile?.path
    val key = tile?.let { TreemapSelectionKey(it.path, it.isCoalescedGroup, it.kind) }
    _state.update { it.copy(selectedTreemapPath = path, selectedTreemapKey = key) }
    syncCurrentEntriesToTab(loading = false)
  }

  /**
   * Resolves snapshot metadata for [path] so Clean Trash/Delete can perform TOCTOU re-verification
   * on disk.
   */
  fun expectedTargetFor(path: String): CleanExpectedTarget? {
    val norm = FsPath.normalize(path)
    val snap = _state.value.snapshot ?: return null
    snap.files
      .firstOrNull { FsPath.normalize(it.path) == norm }
      ?.let { f ->
        return CleanExpectedTarget(path = norm, isDir = false, size = f.size, modified = f.modified)
      }
    snap.rootNode
      .findNode(norm)
      ?.takeUnless { it.isCoalescedFiles }
      ?.let { node ->
        return CleanExpectedTarget(
          path = norm,
          isDir = node.isDir,
          size = node.size,
          modified = node.modified,
        )
      }
    return null
  }

  fun updateFilterOptions(transform: (CleanFilterOptions) -> CleanFilterOptions) {
    val cur = _state.value
    val prev = cur.filterOptions
    val next = transform(prev)
    if (next == prev) return
    val snap = cur.snapshot
    if (snap == null) {
      _state.update { it.copy(filterOptions = next) }
      return
    }

    val idx = candidateIndex
    if (
      idx != null &&
        next.duplicateMinBytes == idx.duplicateMinBytes &&
        next.largeFileMinBytes >= idx.largeCandidateFloorBytes
    ) {
      // Sub-millisecond synchronous filter over pre-sorted candidate supersets (no 250K-file
      // rebuild!)
      filterJob?.cancel()
      val newReport =
        CleanRecommendations.evaluateFromIndex(
          snapshot = snap,
          index = idx,
          options = next,
          nowMs = snap.scannedAtMs,
        )
      applyUpdatedFilterReport(next, newReport)
      syncCurrentEntriesToTab(loading = false)
      return
    }

    _state.update { it.copy(filterOptions = next) }
    val cachedDuplicates =
      if (next.duplicateMinBytes == prev.duplicateMinBytes) {
        cur.report?.duplicateGroups
      } else {
        null
      }
    filterJob?.cancel()
    filterJob = scope.launch {
      val (builtIdx, newReport) =
        withContext(ioDispatcher) {
          val ctx = coroutineContext
          val nextIdx =
            CleanRecommendations.buildCandidateIndex(
              snapshot = snap,
              initialLargeMinBytes = next.largeFileMinBytes,
              duplicateMinBytes = next.duplicateMinBytes,
              nowMs = snap.scannedAtMs,
              precomputedDuplicates = cachedDuplicates,
              isActive = { ctx.isActive },
            )
          val rep =
            CleanRecommendations.evaluateFromIndex(
              snapshot = snap,
              index = nextIdx,
              options = next,
              nowMs = snap.scannedAtMs,
            )
          nextIdx to rep
        }
      candidateIndex = builtIdx
      applyUpdatedFilterReport(next, newReport)
      syncCurrentEntriesToTab(loading = false)
    }
  }

  private fun applyUpdatedFilterReport(
    next: CleanFilterOptions,
    newReport: CleanRecommendationsReport,
  ) {
    _state.update { s ->
      val validReview =
        s.activeReviewCategory?.takeIf { cat ->
          !s.recommendationsStale && newReport.cardForReview(cat) != null
        }
      val allowedPaths =
        validReview
          ?.let { cat ->
            val card = newReport.cardForReview(cat)
            if (cat == CleanCategoryId.DuplicateFiles) {
              card?.duplicateGroups?.flatMap { it.allFiles }?.mapTo(HashSet()) { it.path }.orEmpty()
            } else {
              card?.files?.mapTo(HashSet()) { it.path }.orEmpty()
            }
          }
          .orEmpty()
      s.copy(
        filterOptions = next,
        report = newReport,
        activeReviewCategory = validReview,
        reviewSelectedPaths =
          if (validReview != null) s.reviewSelectedPaths.intersect(allowedPaths) else emptySet(),
      )
    }
  }

  fun openCategoryReview(category: CleanCategoryId, launchContext: Context = app) {
    if (category == CleanCategoryId.UnusedApps) {
      if (!CleanRecommendations.launchManageUnusedApps(launchContext)) {
        onToast(app.getString(R.string.clean_toast_unused_apps_unavailable))
      }
      return
    }
    if (category == CleanCategoryId.Trash) {
      return
    }
    refreshClock()
    if (_state.value.recommendationsStale) return
    val card = _state.value.report?.cardById(category) ?: return
    val defaultSelection: Set<String> =
      when (category) {
        CleanCategoryId.DuplicateFiles ->
          CleanRecommendations.defaultDuplicateCopySelection(card.duplicateGroups)
        CleanCategoryId.JunkFiles -> card.files.mapTo(LinkedHashSet()) { it.path }
        else -> emptySet()
      }
    _state.update {
      it.copy(
        activeReviewCategory = category,
        reviewSelectedPaths = defaultSelection,
        reviewIncludeAppCache =
          category == CleanCategoryId.JunkFiles && card.includesAppCacheBytes > 0L,
        reviewIncludeTrash = false,
      )
    }
    syncCurrentEntriesToTab(loading = false)
  }

  fun closeCategoryReview(): Boolean {
    if (_state.value.activeReviewCategory == null) return false
    _state.update {
      it.copy(
        activeReviewCategory = null,
        reviewSelectedPaths = emptySet(),
      )
    }
    syncCurrentEntriesToTab(loading = false)
    return true
  }

  fun toggleReviewPath(path: String) {
    _state.update { s ->
      val next =
        if (path in s.reviewSelectedPaths) s.reviewSelectedPaths - path
        else s.reviewSelectedPaths + path
      s.copy(reviewSelectedPaths = next)
    }
    syncCurrentEntriesToTab(loading = false, preferFocused = path)
  }

  fun setReviewIncludeAppCache(include: Boolean) {
    _state.update { it.copy(reviewIncludeAppCache = include) }
  }

  fun setReviewIncludeTrash(include: Boolean) {
    _state.update { it.copy(reviewIncludeTrash = include) }
  }

  fun selectAllReviewPaths() {
    val card = _state.value.activeReviewCard ?: return
    val allPaths =
      if (card.id == CleanCategoryId.DuplicateFiles) {
        // In Duplicate Files, "Select duplicates" keeps originals unchecked!
        CleanRecommendations.defaultDuplicateCopySelection(card.duplicateGroups)
      } else {
        card.files.mapTo(LinkedHashSet()) { it.path }
      }
    _state.update { it.copy(reviewSelectedPaths = allPaths) }
    syncCurrentEntriesToTab(loading = false)
  }

  fun clearReviewSelection() {
    _state.update {
      it.copy(
        reviewSelectedPaths = emptySet(),
        reviewIncludeAppCache = false,
        reviewIncludeTrash = false,
      )
    }
    syncCurrentEntriesToTab(loading = false)
  }

  /** Clears Wayfinder's non-sensitive staged/thumbnail caches and updates the snapshot in place. */
  fun clearAppStagedCacheNow(onFinished: (reclaimedBytes: Long) -> Unit = {}) {
    scope.launch {
      val activeViewDirs = activeViewArchiveDirsProvider()
      val (reclaimed, remaining) =
        withContext(ioDispatcher) {
          val freed =
            StorageAnalyzer.clearSafeAppCache(
              cacheDir = app.cacheDir,
              activeViewArchiveDirs = activeViewDirs,
            )
          val rem =
            StorageAnalyzer.measureClearableAppCache(
              cacheDir = app.cacheDir,
              activeViewArchiveDirs = activeViewDirs,
            )
          freed to rem
        }
      applyInMemoryPruning(removedPaths = emptySet(), updatedAppCacheBytes = remaining)
      onFinished(reclaimed)
    }
  }

  /**
   * Updates Trash byte/item metadata in place (e.g. after Empty Trash) without rescanning storage.
   */
  fun onTrashMetadataChanged() {
    if (_state.value.snapshot == null) return
    applyInMemoryPruning(removedPaths = emptySet())
  }

  /**
   * Called when files are moved to Trash, permanently deleted, or restored.
   *
   * When [removedPaths] is non-empty, updates the snapshot, candidate index, recommendations, and
   * persisted disk cache immediately in memory; when [removedPaths] is empty (for example after
   * Undo restores items from Trash), marks recommendations stale and invalidates the disk cache
   * instead of auto-scanning disk, preserving the strict manual-scan contract even away from Clean.
   */
  fun onFilesystemMutated(removedPaths: Set<String> = emptySet()) {
    val cur = _state.value
    val snap = cur.snapshot ?: return
    if (removedPaths.isNotEmpty()) {
      applyInMemoryPruning(removedPaths = removedPaths)
    } else {
      val rootToInvalidate = snap.rootPath
      _state.update { s ->
        s.copy(
          forceRecommendationsStale = true,
          activeReviewCategory = null,
          reviewSelectedPaths = emptySet(),
          nowMs = clockMs(),
        )
      }
      syncCurrentEntriesToTab(loading = false)
      scope.launch(ioDispatcher) {
        runCatching { CleanSnapshotCache.invalidate(cacheBaseDirProvider(), rootToInvalidate) }
      }
      applyInMemoryPruning(removedPaths = emptySet(), persistCache = false)
    }
  }

  private fun applyInMemoryPruning(
    removedPaths: Set<String>,
    updatedAppCacheBytes: Long? = null,
    persistCache: Boolean = true,
  ) {
    val normRemoved = removedPaths.map { FsPath.normalize(it) }.filter { it.isNotBlank() }
    fun isRemoved(p: String): Boolean = normRemoved.any { rem -> FsPath.isWithin(rem, p) }

    scope.launch {
      pruneMutex.withLock {
        val epochAtStart = activeScanEpoch
        val cur = _state.value
        val prevSnap = cur.snapshot ?: return@withLock
        val prevIdx = candidateIndex
        val prevGroups = cur.report?.duplicateGroups.orEmpty()
        val activeViewDirs = activeViewArchiveDirsProvider()
        val (nextSnap, nextIdx, nextReport) =
          withContext(ioDispatcher) {
            val ctx = coroutineContext
            val (trashBytes, trashCount) = trashSummaryProvider()
            val cacheBytes =
              updatedAppCacheBytes
                ?: StorageAnalyzer.measureClearableAppCache(
                  cacheDir = app.cacheDir,
                  activeViewArchiveDirs = activeViewDirs,
                )
            val freshSpace =
              runCatching { spaceProvider(prevSnap.rootPath) }.getOrNull() ?: prevSnap.volumeSpace
            val prunedSnap =
              prevSnap
                .withoutPaths(
                  removedPaths = removedPaths,
                  newTrashBytes = trashBytes,
                  newTrashItemCount = trashCount,
                  newAppCacheBytes = cacheBytes,
                )
                .copy(volumeSpace = freshSpace)

            val prunedIdx =
              if (prevIdx != null) {
                if (normRemoved.isEmpty()) prevIdx
                else CleanRecommendations.pruneCandidateIndex(prevIdx, ::isRemoved)
              } else {
                val survivingGroups = prevGroups.mapNotNull { g ->
                  val keptFiles = g.allFiles.filterNot { isRemoved(it.path) }
                  if (keptFiles.size < 2) {
                    null
                  } else {
                    val ordered = CleanRecommendations.orderOriginalFirst(keptFiles)
                    g.copy(original = ordered.first(), copies = ordered.drop(1))
                  }
                }
                CleanRecommendations.buildCandidateIndex(
                  snapshot = prunedSnap,
                  initialLargeMinBytes = cur.filterOptions.largeFileMinBytes,
                  duplicateMinBytes = cur.filterOptions.duplicateMinBytes,
                  nowMs = prunedSnap.scannedAtMs,
                  precomputedDuplicates = survivingGroups,
                  isActive = { ctx.isActive },
                )
              }
            val report =
              CleanRecommendations.evaluateFromIndex(
                snapshot = prunedSnap,
                index = prunedIdx,
                options = cur.filterOptions,
                nowMs = prunedSnap.scannedAtMs,
              )
            val compactedPruned = CleanRecommendations.compactSnapshot(prunedSnap, prunedIdx)
            if (persistCache && !cur.forceRecommendationsStale) {
              cacheIoMutex.withLock {
                CleanSnapshotCache.save(
                  cacheBaseDirProvider(),
                  compactedPruned,
                  prunedIdx.duplicateGroups,
                )
              }
            }
            Triple(compactedPruned, prunedIdx, report)
          }

        if (activeScanEpoch != epochAtStart) return@withLock
        candidateIndex = nextIdx
        val now = clockMs()
        _state.update { s ->
          val nextZoom =
            if (nextSnap.rootNode.findDirNode(s.zoomPath) != null) s.zoomPath else nextSnap.rootPath
          val stale =
            s.forceRecommendationsStale ||
              CleanSnapshotCache.safeAgeMs(nextSnap.scannedAtMs, now) >=
                CleanSnapshotCache.RECOMMENDATIONS_STALE_AFTER_MS
          val activeCat =
            s.activeReviewCategory?.takeIf { cat ->
              !stale && nextReport.cardForReview(cat) != null
            }
          val nextSelectedPath = s.selectedTreemapPath?.takeUnless { isRemoved(it) }
          s.copy(
            snapshot = nextSnap,
            report = nextReport,
            uninitializedVolumeSpace = nextSnap.volumeSpace,
            zoomPath = nextZoom,
            activeReviewCategory = activeCat,
            reviewSelectedPaths =
              if (activeCat != null) {
                s.reviewSelectedPaths.filterNotTo(LinkedHashSet()) { isRemoved(it) }
              } else {
                emptySet()
              },
            reviewIncludeAppCache = s.reviewIncludeAppCache && nextSnap.appCacheBytes > 0L,
            reviewIncludeTrash = s.reviewIncludeTrash && nextSnap.trashItemCount > 0,
            selectedTreemapPath = nextSelectedPath,
            selectedTreemapKey = if (nextSelectedPath != null) s.selectedTreemapKey else null,
            snapshotGeneration = s.snapshotGeneration + 1L,
            nowMs = now,
          )
        }
        syncCurrentEntriesToTab(loading = false)
      }
    }
  }

  private fun restoreFromCacheOrPrompt(
    targetRoot: String,
    includeHidden: Boolean,
    scanOnCacheMiss: Boolean = false,
  ) {
    activeScanEpoch++
    val epochAtStart = activeScanEpoch
    scanJob?.cancel()
    cacheLoadJob?.cancel()
    filterJob?.cancel()
    candidateIndex = null

    _state.update { s ->
      s.copy(
        scanning = false,
        checkingCache = true,
        progress = null,
        snapshot = null,
        report = null,
        rootVolumePath = targetRoot,
        zoomPath = targetRoot,
        includeHidden = includeHidden,
        activeReviewCategory = null,
        reviewSelectedPaths = emptySet(),
        selectedTreemapPath = null,
        selectedTreemapKey = null,
        forceRecommendationsStale = false,
        nowMs = clockMs(),
      )
    }
    onSyncCleanTabState(false, emptyList(), emptySet(), null)

    val activeViewDirs = activeViewArchiveDirsProvider()
    cacheLoadJob = scope.launch {
      val loadedPair =
        try {
          withContext(ioDispatcher) {
            val ctx = coroutineContext
            val now = clockMs()
            val cached = cacheIoMutex.withLock {
              CleanSnapshotCache.load(
                baseCacheDir = cacheBaseDirProvider(),
                rootPath = targetRoot,
                includeHidden = includeHidden,
                nowMs = now,
                expiryMs = cacheExpiryMs,
                isActive = { ctx.isActive },
              )
            }
            if (cached != null && ctx.isActive) {
              val freshSpace =
                runCatching { spaceProvider(targetRoot) }.getOrNull() ?: cached.snapshot.volumeSpace
              val (freshTrashBytes, freshTrashCount) =
                runCatching { trashSummaryProvider() }
                  .getOrDefault(cached.snapshot.trashBytes to cached.snapshot.trashItemCount)
              val freshAppCacheBytes = runCatching {
                StorageAnalyzer.measureClearableAppCache(
                  cacheDir = app.cacheDir,
                  activeViewArchiveDirs = activeViewDirs,
                )
              }
                .getOrDefault(cached.snapshot.appCacheBytes)
              val snap =
                cached.snapshot.copy(
                  volumeSpace = freshSpace,
                  trashBytes = freshTrashBytes.coerceAtLeast(0L),
                  trashItemCount = freshTrashCount.coerceAtLeast(0),
                  appCacheBytes = freshAppCacheBytes.coerceAtLeast(0L),
                )
              val opts = _state.value.filterOptions
              val idx =
                CleanRecommendations.buildCandidateIndex(
                  snapshot = snap,
                  initialLargeMinBytes = opts.largeFileMinBytes,
                  duplicateMinBytes = opts.duplicateMinBytes,
                  nowMs = snap.scannedAtMs,
                  precomputedDuplicates = cached.duplicateGroups,
                  isActive = { ctx.isActive },
                )
              val compacted = CleanRecommendations.compactSnapshot(snap, idx)
              val rep =
                CleanRecommendations.evaluateFromIndex(
                  snapshot = compacted,
                  index = idx,
                  options = opts,
                  nowMs = compacted.scannedAtMs,
                )
              Triple(compacted, idx, rep) to freshSpace
            } else {
              val space = runCatching { spaceProvider(targetRoot) }.getOrNull()
              null to space
            }
          }
        } catch (e: CancellationException) {
          throw e
        } catch (_: OutOfMemoryError) {
          withContext(ioDispatcher) {
            runCatching { CleanSnapshotCache.invalidate(cacheBaseDirProvider(), targetRoot) }
          }
          null to null
        } catch (_: Exception) {
          null to null
        }

      if (activeScanEpoch != epochAtStart) return@launch
      val (restored, space) = loadedPair
      val nowAfter = clockMs()
      if (restored != null) {
        val (snap, idx, rep) = restored
        candidateIndex = idx
        _state.update { s ->
          s.copy(
            checkingCache = false,
            snapshot = snap,
            report = rep,
            uninitializedVolumeSpace = space,
            zoomPath = snap.rootPath,
            snapshotGeneration = s.snapshotGeneration + 1L,
            nowMs = nowAfter,
          )
        }
        syncCurrentEntriesToTab(loading = false)
      } else if (scanOnCacheMiss) {
        startScan(targetRoot, includeHidden = includeHidden)
      } else {
        candidateIndex = null
        _state.update { s ->
          s.copy(
            checkingCache = false,
            snapshot = null,
            report = null,
            uninitializedVolumeSpace = space,
            nowMs = nowAfter,
          )
        }
        onSyncCleanTabState(false, emptyList(), emptySet(), null)
      }
    }
  }

  private fun startScan(rootPath: String, includeHidden: Boolean, silent: Boolean = false) {
    activeScanEpoch++
    val epochAtStart = activeScanEpoch
    scanJob?.cancel()
    cacheLoadJob?.cancel()
    filterJob?.cancel()
    _state.update { s ->
      val keepZoom =
        if (s.rootVolumePath == rootPath && s.zoomPath.isNotBlank()) s.zoomPath else rootPath
      s.copy(
        scanning = true,
        checkingCache = false,
        progress = if (silent) s.progress else CleanScanProgress(0, 0, 0L),
        rootVolumePath = rootPath,
        zoomPath = keepZoom,
        includeHidden = includeHidden,
        nowMs = clockMs(),
      )
    }
    if (!silent) {
      onSyncCleanTabState(true, emptyList(), emptySet(), null)
    }

    scanJob = scope.launch {
      try {
        val options = _state.value.filterOptions
        val scanTimestampMs = clockMs()
        val activeViewDirs = activeViewArchiveDirsProvider()
        val (snapshot, idx, report) =
          withContext(ioDispatcher) {
            val ctx = coroutineContext
            val snap =
              StorageAnalyzer.scan(
                rootPath = rootPath,
                includeHidden = includeHidden,
                privateDirs = privateDirsProvider(),
                skipPath = isTrashPath,
                spaceProvider = spaceProvider,
                trashSummaryProvider = trashSummaryProvider,
                appCacheBytesProvider = {
                  StorageAnalyzer.measureClearableAppCache(
                    cacheDir = app.cacheDir,
                    activeViewArchiveDirs = activeViewDirs,
                  )
                },
                nowMs = scanTimestampMs,
                onProgress = { prog ->
                  _state.update { it.copy(progress = prog) }
                },
                isActive = { ctx.isActive },
              )
            val builtIdx =
              CleanRecommendations.buildCandidateIndex(
                snapshot = snap,
                initialLargeMinBytes = options.largeFileMinBytes,
                duplicateMinBytes = options.duplicateMinBytes,
                nowMs = snap.scannedAtMs,
                isActive = { ctx.isActive },
              )
            val compactedSnap = CleanRecommendations.compactSnapshot(snap, builtIdx)
            val rep =
              CleanRecommendations.evaluateFromIndex(
                snapshot = compactedSnap,
                index = builtIdx,
                options = options,
                nowMs = compactedSnap.scannedAtMs,
              )
            if (ctx.isActive) {
              cacheIoMutex.withLock {
                CleanSnapshotCache.save(
                  cacheBaseDirProvider(),
                  compactedSnap,
                  builtIdx.duplicateGroups,
                )
              }
            }
            Triple(compactedSnap, builtIdx, rep)
          }

        if (activeScanEpoch != epochAtStart) return@launch
        candidateIndex = idx
        val doneNowMs = clockMs()
        _state.update { s ->
          val validZoom =
            if (snapshot.rootNode.findDirNode(s.zoomPath) != null) s.zoomPath else snapshot.rootPath
          val stale =
            CleanSnapshotCache.safeAgeMs(snapshot.scannedAtMs, doneNowMs) >=
              CleanSnapshotCache.RECOMMENDATIONS_STALE_AFTER_MS
          val validCat =
            s.activeReviewCategory?.takeIf { cat -> !stale && report.cardForReview(cat) != null }
          s.copy(
            scanning = false,
            checkingCache = false,
            progress = null,
            snapshot = snapshot,
            report = report,
            uninitializedVolumeSpace = snapshot.volumeSpace,
            zoomPath = validZoom,
            activeReviewCategory = validCat,
            forceRecommendationsStale = false,
            snapshotGeneration = s.snapshotGeneration + 1L,
            nowMs = doneNowMs,
          )
        }
        syncCurrentEntriesToTab(loading = false)
      } catch (e: CancellationException) {
        throw e
      } catch (_: OutOfMemoryError) {
        candidateIndex = null
        _state.update {
          it.copy(scanning = false, checkingCache = false, progress = null, nowMs = clockMs())
        }
        onSyncCleanTabState(false, emptyList(), emptySet(), null)
      } catch (_: Exception) {
        _state.update {
          it.copy(scanning = false, checkingCache = false, progress = null, nowMs = clockMs())
        }
        onSyncCleanTabState(false, emptyList(), emptySet(), null)
      }
    }
  }

  private fun syncCurrentEntriesToTab(loading: Boolean, preferFocused: String? = null) {
    val s = _state.value
    val snap = s.snapshot
    if (snap == null) {
      onSyncCleanTabState(loading, emptyList(), emptySet(), null)
      return
    }

    val reviewCard = s.activeReviewCard
    if (reviewCard != null) {
      val files =
        if (reviewCard.id == CleanCategoryId.DuplicateFiles) {
          reviewCard.duplicateGroups.flatMap { it.allFiles }
        } else {
          reviewCard.files
        }
      // Cap synced TabState entries so main-thread TabState sorting/allocation remains O(1) even on
      // 100K+ files.
      val cappedFiles =
        if (files.size <= MAX_TAB_SYNC_ENTRIES) {
          files
        } else {
          val out = ArrayList<com.droid.wayfinder.data.ScannedFile>(MAX_TAB_SYNC_ENTRIES)
          val addedPaths = HashSet<String>(MAX_TAB_SYNC_ENTRIES * 2)
          if (preferFocused != null) {
            files
              .firstOrNull { it.path == preferFocused }
              ?.let {
                out += it
                addedPaths += it.path
              }
          }
          for (f in files) {
            if (out.size >= MAX_TAB_SYNC_ENTRIES) break
            if (f.path in s.reviewSelectedPaths && addedPaths.add(f.path)) {
              out += f
            }
          }
          for (f in files) {
            if (out.size >= MAX_TAB_SYNC_ENTRIES) break
            if (addedPaths.add(f.path)) {
              out += f
            }
          }
          out
        }
      val entries = cappedFiles.map { it.toFileEntry() }
      val allPathSet =
        if (files.size <= MAX_TAB_SYNC_ENTRIES) {
          entries.mapTo(HashSet()) { it.path }
        } else {
          files.mapTo(HashSet(files.size * 2)) { it.path }
        }
      val validSelection = s.reviewSelectedPaths.intersect(allPathSet)
      val focused =
        preferFocused?.takeIf { it in allPathSet }
          ?: validSelection.firstOrNull()
          ?: entries.firstOrNull()?.path
      onSyncCleanTabState(loading, entries, validSelection, focused)
      return
    }

    // On main dashboard, populate tab entries with the zoomed node's direct children + selected
    // treemap file
    // so Quick Look (Space), PreviewPane (Alt+P), Properties (Ctrl+I), and Del work seamlessly.
    val zoomNode = s.currentZoomNode ?: snap.rootNode
    val baseEntries =
      zoomNode.children
        .asSequence()
        .filterNot { it.isCoalescedFiles }
        .take(MAX_TAB_SYNC_ENTRIES)
        .map { it.toFileEntry() }
        .toMutableList()
    val selectedPath = s.selectedTreemapPath
    if (selectedPath != null && baseEntries.none { it.path == selectedPath }) {
      val matchedFile =
        snap.files.firstOrNull { it.path == selectedPath }?.toFileEntry()
          ?: snap.rootNode.findNode(selectedPath)?.toFileEntry()
      if (matchedFile != null) {
        baseEntries.add(0, matchedFile)
      }
    }
    val selection =
      if (selectedPath != null && baseEntries.any { it.path == selectedPath }) {
        setOf(selectedPath)
      } else {
        emptySet()
      }
    onSyncCleanTabState(loading, baseEntries, selection, selection.firstOrNull())
  }

  companion object {
    private const val MAX_TAB_SYNC_ENTRIES = 256
  }
}
