// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

/** Controls which location Wayfinder opens on a fresh main-window startup. */
enum class StartupLocation {
  RecentFolders,
  Home;

  fun serialize(): String = name

  companion object {
    fun parse(raw: String?): StartupLocation {
      if (raw.isNullOrBlank()) return RecentFolders
      val cleaned = raw.trim()
      return entries.firstOrNull { it.name.equals(cleaned, ignoreCase = true) } ?: RecentFolders
    }
  }
}

/** Category filter chips displayed above the Home page's Recents carousel. */
enum class HomeRecentsCategory {
  All,
  Images,
  Videos,
  Audio,
  Documents;

  fun matches(entry: FileEntry): Boolean {
    if (entry.isDir || entry.isLink || entry.isServer || entry.isShare) return false
    return when (this) {
      All -> isHomeCarouselKind(entry.kind)
      Images -> entry.kind == FileKind.Image
      Videos -> entry.kind == FileKind.Video
      Audio -> entry.kind == FileKind.Audio
      Documents -> isDocumentKind(entry.kind)
    }
  }

  fun toSearchCategory(): SearchCategory =
    when (this) {
      All -> SearchCategory.All
      Images -> SearchCategory.Images
      Videos -> SearchCategory.Videos
      Audio -> SearchCategory.Audio
      Documents -> SearchCategory.Docs
    }

  companion object {
    fun isDocumentKind(kind: FileKind): Boolean =
      when (kind) {
        FileKind.Pdf,
        FileKind.Document,
        FileKind.Sheet,
        FileKind.Slides,
        FileKind.Text -> true
        else -> false
      }

    fun isHomeCarouselKind(kind: FileKind): Boolean =
      when (kind) {
        FileKind.Image,
        FileKind.Video,
        FileKind.Audio -> true
        else -> isDocumentKind(kind)
      }
  }
}

/** Standard user folders surfaced as shortcut tiles on the Home page. */
enum class HomeFolderKind(
  val canonicalRelativePath: String,
  val candidateRelativePaths: List<String>,
  val alwaysShow: Boolean,
) {
  Downloads("Download", listOf("Download", "Downloads"), alwaysShow = true),
  Documents("Documents", listOf("Documents"), alwaysShow = true),
  Pictures("Pictures", listOf("Pictures", "DCIM"), alwaysShow = true),
  Videos("Movies", listOf("Movies", "Videos"), alwaysShow = true),
  Audio("Music", listOf("Music", "Audio", "Podcasts"), alwaysShow = true),
  Screenshots(
    "Pictures/Screenshots",
    listOf("Pictures/Screenshots", "DCIM/Screenshots", "Screenshots"),
    alwaysShow = false,
  ),
}

/** Resolved folder shortcut tile on the Home page. */
data class HomeFolderShortcut(
  val kind: HomeFolderKind,
  val path: String,
  val exists: Boolean,
)

/** Lightweight non-recursive folder summary computed off the main thread for Home folder cards. */
data class HomeFolderSummary(
  val itemCount: Int,
  val totalBytes: Long,
  val truncated: Boolean = false,
)

/** Local volume capacity snapshot (`StatFs`) for Home storage cards. */
data class HomeStorageQuota(
  val totalBytes: Long,
  val availableBytes: Long,
) {
  val safeTotalBytes: Long
    get() = totalBytes.coerceAtLeast(0L)

  val safeAvailableBytes: Long
    get() = availableBytes.coerceIn(0L, safeTotalBytes)

  val usedBytes: Long
    get() = (safeTotalBytes - safeAvailableBytes).coerceAtLeast(0L)

  val usedFraction: Float
    get() =
      if (safeTotalBytes <= 0L) {
        0f
      } else {
        (usedBytes.toDouble() / safeTotalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
      }
}

/** Items rendered in the Home page's Collections section. */
sealed interface HomeCollectionSpec {
  data class Starred(val count: Int) : HomeCollectionSpec

  data class SafeFolder(val label: String, val path: String = HomeDashboard.SAFE_FOLDER_ROOT) :
    HomeCollectionSpec

  data class Trash(val count: Int) : HomeCollectionSpec

  data class Tagged(val tag: ColorTag, val count: Int) : HomeCollectionSpec
}

/** Pure data selectors and builders for Wayfinder's desktop-optimized Home page (`home://`). */
object HomeDashboard {
  const val DEFAULT_CAROUSEL_LIMIT = 24
  const val SAFE_FOLDER_ROOT = "safe://"
  const val SETTINGS_PREFS_NAME = "settings"
  const val PREF_SHOW_SAFE_FOLDER_IN_SIDEBAR = "showSafeFolderInSidebar"

  internal fun isSafeFolderPath(path: String): Boolean =
    path.startsWith(SAFE_FOLDER_ROOT, ignoreCase = true)

  /**
   * Resolves the initial tab path list for a window launch, honoring transferred tabs, picker mode,
   * secondary windows (`Ctrl+N`), initial onboarding, process-death session restoration, and
   * [StartupLocation].
   */
  fun resolveInitialTabPaths(
    claimedTransferPath: String?,
    isPicker: Boolean,
    pickerFallbackPath: String,
    isSecondaryWindow: Boolean,
    startPath: String?,
    openStartInNewTab: Boolean,
    savedTabs: List<String>,
    savedSecondaryTabs: List<String>,
    onboardingCompleted: Boolean,
    isRestoringActiveSession: Boolean,
    startupLocation: StartupLocation,
  ): List<String> =
    when {
      claimedTransferPath != null -> listOf(claimedTransferPath)
      isPicker -> listOf(startPath ?: pickerFallbackPath)
      isSecondaryWindow ->
        if (startPath != null) listOf(startPath)
        else savedSecondaryTabs.ifEmpty { listOf(FsPath.HOME_ROOT) }
      startPath != null && openStartInNewTab -> savedTabs + startPath
      startPath != null -> listOf(startPath)
      isRestoringActiveSession -> savedTabs.ifEmpty { listOf(FsPath.HOME_ROOT) }
      startupLocation == StartupLocation.Home -> listOf(FsPath.HOME_ROOT)
      else -> savedTabs.ifEmpty { listOf(FsPath.HOME_ROOT) }
    }

  internal fun isTrashDirSegment(segment: String): Boolean =
    segment.equals(".Wayfinder-Trash", ignoreCase = true) ||
      segment.equals(".trash-storage", ignoreCase = true)

  internal fun isSafeCarouselEntry(entry: FileEntry): Boolean {
    val p = entry.path
    if (p.isBlank() || entry.name.isBlank()) return false
    if (p.any { it == '\u0000' || it < ' ' || it == '\u007f' }) return false
    if (entry.name.any { it == '\u0000' || it == '/' }) return false
    if (isSafeFolderPath(p)) return false
    if (FsPath.isLocal(p)) {
      val segs = p.split('/')
      if (segs.any { it == "." || it == ".." || isTrashDirSegment(it) }) return false
      if (DirectoryIndex.FORBIDDEN_LOCAL_PREFIXES.any { TrashManager.isWithinIgnoreCase(it, p) })
        return false
      if (DirectoryIndex.hasRestrictedAndroidAppSegment(p)) return false
    }
    return true
  }

  /**
   * Selects up to [maxItems] recent media and document files matching [category], sorted strictly
   * in reverse chronological order (`modified DESC`, deterministic `path ASC` tie-breaker).
   */
  fun selectCarouselEntries(
    entries: List<FileEntry>,
    category: HomeRecentsCategory = HomeRecentsCategory.All,
    showHidden: Boolean = false,
    maxItems: Int = DEFAULT_CAROUSEL_LIMIT,
  ): List<FileEntry> {
    if (maxItems <= 0 || entries.isEmpty()) return emptyList()
    return entries
      .asSequence()
      .filter { e ->
        isSafeCarouselEntry(e) &&
          (showHidden || (!e.isHidden && !e.name.startsWith("."))) &&
          category.matches(e)
      }
      .sortedWith(compareByDescending<FileEntry> { it.modified }.thenBy { it.path })
      .take(maxItems)
      .toList()
  }

  /**
   * Resolves standard Quick Folder shortcuts under [primaryRoot]. Core public directories
   * (`Downloads`, `Documents`, `Pictures`, `Movies`, `Music`) are always included so fresh
   * devices/sandboxes never show an empty section, while `Screenshots` appears automatically when
   * present on disk.
   */
  fun buildQuickFolders(
    primaryRoot: String,
    directoryExists: (String) -> Boolean,
  ): List<HomeFolderShortcut> {
    val normRoot = FsPath.normalize(primaryRoot)
    if (!FsPath.isLocalFile(normRoot) || normRoot == "/") return emptyList()
    val seenPaths = HashSet<String>()
    val out = ArrayList<HomeFolderShortcut>(HomeFolderKind.entries.size)
    for (kind in HomeFolderKind.entries) {
      var matchedExisting: String? = null
      for (rel in kind.candidateRelativePaths) {
        val candidate = FsPath.normalize(FsPath.child(normRoot, rel))
        if (directoryExists(candidate)) {
          matchedExisting = candidate
          break
        }
      }
      if (matchedExisting != null) {
        if (seenPaths.add(matchedExisting)) {
          out += HomeFolderShortcut(kind = kind, path = matchedExisting, exists = true)
        }
      } else if (kind.alwaysShow) {
        val fallback = FsPath.normalize(FsPath.child(normRoot, kind.canonicalRelativePath))
        if (seenPaths.add(fallback)) {
          out += HomeFolderShortcut(kind = kind, path = fallback, exists = false)
        }
      }
    }
    return out
  }

  /**
   * True only when [targetPath] is one of the canonical standard Android public folders directly
   * inside [primaryRoot], used as a strict confinement guard before auto-creating a missing default
   * folder.
   */
  fun isCanonicalQuickFolder(primaryRoot: String, targetPath: String): Boolean {
    val normRoot = FsPath.normalize(primaryRoot)
    val normTarget = FsPath.normalize(targetPath)
    if (!FsPath.isLocalFile(normRoot) || normRoot == "/" || !FsPath.isLocalFile(normTarget))
      return false
    return HomeFolderKind.entries.any { kind ->
      kind.alwaysShow &&
        FsPath.normalize(FsPath.child(normRoot, kind.canonicalRelativePath)) == normTarget
    }
  }

  /**
   * Classifies whether a non-local (remote / cloud / SAF) pinned path refers to a regular file
   * rather than a folder.
   */
  fun isRemoteRegularFilePin(path: String): Boolean {
    val norm = FsPath.normalize(path)
    if (norm.isBlank() || FsPath.isLocalFile(norm) || FsPath.isVirtual(norm) || FsPath.isZip(norm))
      return false
    if (!FsPath.isRemote(norm) && !FsPath.isPhone(norm)) return false
    return RemoteUri.relOf(norm).isNotEmpty() &&
      AppShortcuts.looksLikeRegularFileName(FsPath.name(norm))
  }

  /**
   * Builds the Home page's Collections list:
   * 1. `Starred` (always present).
   * 2. `Safe Folder` (when registered as a virtual root in Wayfinder's localized virtual labels).
   * 3. `Trash` (always present, showing current trashed item count).
   * 4. Non-empty color tag collections when [showColorTags] is enabled.
   */
  fun buildCollections(
    marks: Marks,
    trashCount: Int = 0,
    showColorTags: Boolean = true,
    safeFolderLabel: String? = null,
  ): List<HomeCollectionSpec> = buildList {
    add(HomeCollectionSpec.Starred(count = marks.starred.size))
    val safeLabel = safeFolderLabel?.trim()?.takeIf { it.isNotEmpty() }
    if (safeLabel != null) {
      add(HomeCollectionSpec.SafeFolder(label = safeLabel, path = SAFE_FOLDER_ROOT))
    }
    add(HomeCollectionSpec.Trash(count = trashCount.coerceAtLeast(0)))
    if (showColorTags) {
      for (tag in ColorTag.entries) {
        val c = marks.tags.count { tag in it.value }
        if (c > 0) {
          add(HomeCollectionSpec.Tagged(tag = tag, count = c))
        }
      }
    }
  }
}
