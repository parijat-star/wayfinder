// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * Single regular file discovered during a [StorageAnalyzer.scan] pass over local storage.
 *
 * [topGroupDir] holds the path of the top-level directory directly beneath the scanned root (for
 * example `/storage/emulated/0/DCIM`), or `""` when the file lives directly in the root.
 * [hasHiddenAncestor] is true when the file itself or any ancestor beneath the scanned root starts
 * with `.`.
 */
data class ScannedFile(
  val name: String,
  val parentPath: String,
  val topGroupDir: String,
  val size: Long,
  val modified: Long,
  val isHidden: Boolean,
  val hasHiddenAncestor: Boolean,
  val kind: FileKind,
  private val customPath: String? = null,
) {
  constructor(
    path: String,
    name: String,
    parentPath: String,
    topGroupDir: String,
    size: Long,
    modified: Long,
    isHidden: Boolean,
    hasHiddenAncestor: Boolean,
    kind: FileKind,
  ) : this(
    name = name,
    parentPath = parentPath,
    topGroupDir = topGroupDir,
    size = size,
    modified = modified,
    isHidden = isHidden,
    hasHiddenAncestor = hasHiddenAncestor,
    kind = kind,
    customPath =
      path.takeIf {
        val expected =
          if (parentPath == "/" || parentPath.isEmpty()) "/$name" else "$parentPath/$name"
        it.isNotEmpty() && it != expected
      },
  )

  /**
   * Reconstructed on demand from pooled [parentPath] + [name] so 250K+ files do not retain
   * duplicate path strings.
   */
  val path: String
    get() =
      customPath ?: if (parentPath == "/" || parentPath.isEmpty()) "/$name" else "$parentPath/$name"

  /**
   * Zero-allocation prefix match checking whether this file is equal to or nested inside
   * [normalizedPrefix].
   */
  fun matchesWithin(normalizedPrefix: String): Boolean {
    val custom = customPath
    if (custom != null) return FsPath.isWithin(normalizedPrefix, custom)
    if (normalizedPrefix == "/") return true
    if (parentPath == normalizedPrefix || parentPath.startsWith("$normalizedPrefix/")) return true
    val slash = normalizedPrefix.lastIndexOf('/')
    if (slash < 0) return false
    val targetParent = if (slash == 0) "/" else normalizedPrefix.substring(0, slash)
    return parentPath == targetParent &&
      normalizedPrefix.length == slash + 1 + name.length &&
      normalizedPrefix.regionMatches(slash + 1, name, 0, name.length)
  }

  fun toFileEntry(subtitle: String? = parentPath): FileEntry =
    FileEntry(
      path = path,
      name = name,
      isDir = false,
      size = size,
      modified = modified,
      isHidden = isHidden,
      subtitle = subtitle,
    )
}

/**
 * Immutable hierarchical node representing a folder or regular file in the analyzed storage tree.
 * Directory [size] and [fileCount] aggregate all regular files recursively beneath the directory,
 * and [children] are sorted descending by [size] (then naturally by [name]).
 */
data class DiskNode(
  val path: String,
  val name: String,
  val isDir: Boolean,
  val size: Long,
  val modified: Long,
  val isHidden: Boolean,
  val kind: FileKind,
  val fileCount: Int,
  val children: List<DiskNode> = emptyList(),
  val isCoalescedFiles: Boolean = false,
) {
  fun toFileEntry(): FileEntry =
    FileEntry(
      path = path,
      name = name,
      isDir = isDir,
      size = if (isDir) 0L else size,
      modified = modified,
      isHidden = isHidden,
      subtitle = if (isDir) null else FsPath.parent(path),
    )

  /**
   * Finds the directory node at [targetPath] within this tree iteratively, or `null` if absent or a
   * regular file.
   */
  fun findDirNode(targetPath: String): DiskNode? = findNode(targetPath)?.takeIf { it.isDir }

  /**
   * Finds any directory or non-coalesced regular file node at [targetPath] iteratively within this
   * tree, so Quick Look and Clean TOCTOU checks can resolve nested non-candidate files even after
   * snapshot compaction.
   */
  fun findNode(targetPath: String): DiskNode? {
    val normTarget = FsPath.normalize(targetPath)
    var cur: DiskNode? = this
    var depth = 0
    while (cur != null && depth <= FsPath.MAX_DEPTH + 4) {
      val normSelf = FsPath.normalize(cur.path)
      if (!cur.isCoalescedFiles && normSelf == normTarget) return cur
      if (!cur.isDir || !FsPath.isWithin(normSelf, normTarget)) return null
      var next: DiskNode? = null
      for (child in cur.children) {
        if (child.isCoalescedFiles) continue
        val normChild = FsPath.normalize(child.path)
        if (normChild == normTarget) return child
        if (child.isDir && FsPath.isWithin(normChild, normTarget)) {
          next = child
          break
        }
      }
      cur = next
      depth++
    }
    return null
  }
}

/**
 * Live progress snapshot emitted periodically on a background thread during [StorageAnalyzer.scan].
 */
data class CleanScanProgress(
  val filesScanned: Int,
  val dirsScanned: Int,
  val bytesScanned: Long,
  val currentFolder: String = "",
)

/**
 * Complete result of a single-pass local storage analysis, shared by the WinDirStat treemap
 * visualizer and the Files by Google-style cleanup recommendation engine.
 */
data class StorageSnapshot(
  val rootPath: String,
  val rootNode: DiskNode,
  val files: List<ScannedFile>,
  val volumeSpace: FsSpace?,
  val trashBytes: Long,
  val trashItemCount: Int,
  val appCacheBytes: Long,
  val includeHidden: Boolean,
  val scannedAtMs: Long,
) {
  val scannedBytes: Long
    get() = rootNode.size

  val totalVolumeBytes: Long
    get() = (volumeSpace?.total ?: 0L).coerceAtLeast(scannedBytes)

  val freeVolumeBytes: Long
    get() = (volumeSpace?.free ?: 0L).coerceIn(0L, totalVolumeBytes)

  val usedVolumeBytes: Long
    get() = (totalVolumeBytes - freeVolumeBytes).coerceAtLeast(scannedBytes)

  val systemAndOtherBytes: Long
    get() = (usedVolumeBytes - scannedBytes).coerceAtLeast(0L)

  /**
   * Returns an updated [StorageSnapshot] with every file or directory matching or inside
   * [removedPaths] pruned and all ancestor directory sizes/counts recomputed bottom-up without
   * re-walking disk.
   */
  fun withoutPaths(
    removedPaths: Set<String>,
    newTrashBytes: Long = trashBytes,
    newTrashItemCount: Int = trashItemCount,
    newAppCacheBytes: Long = appCacheBytes,
  ): StorageSnapshot {
    if (removedPaths.isEmpty()) {
      return copy(
        trashBytes = newTrashBytes,
        trashItemCount = newTrashItemCount,
        appCacheBytes = newAppCacheBytes,
      )
    }
    val normalizedRemoved = removedPaths.map { FsPath.normalize(it) }.filter { it.isNotBlank() }
    val normRoot = FsPath.normalize(rootPath)
    fun isRemovedPath(p: String): Boolean = normalizedRemoved.any { rem -> FsPath.isWithin(rem, p) }
    fun isRemovedFile(f: ScannedFile): Boolean = normalizedRemoved.any { rem ->
      f.matchesWithin(rem)
    }

    val removedIndividualPaths = HashSet<String>()
    val removedFiles = files.filter { isRemovedFile(it) }

    fun pruneNode(node: DiskNode, depth: Int): DiskNode? {
      if (depth > FsPath.MAX_DEPTH + 4) return node
      val normNode = FsPath.normalize(node.path)
      if (!node.isCoalescedFiles && isRemovedPath(normNode) && normNode != normRoot) {
        if (!node.isDir) removedIndividualPaths += normNode
        return null
      }
      if (!node.isDir) return node
      var changed = false
      val keptChildren = ArrayList<DiskNode>(node.children.size)
      for (child in node.children) {
        val pruned = pruneNode(child, depth + 1)
        if (pruned !== child) changed = true
        if (pruned != null && (!pruned.isDir || pruned.children.isNotEmpty() || pruned.size > 0L)) {
          keptChildren += pruned
        } else if (pruned != null) {
          changed = true
        }
      }
      if (!changed && keptChildren.size == node.children.size) return node
      keptChildren.sortWith(StorageAnalyzer.NODE_SIZE_COMPARATOR)
      var totalBytes = 0L
      var totalFiles = 0
      for (c in keptChildren) {
        totalBytes = StorageAnalyzer.saturatingAdd(totalBytes, c.size)
        totalFiles =
          (totalFiles.toLong() + c.fileCount.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
      }
      return node.copy(
        size = totalBytes,
        fileCount = totalFiles,
        children = keptChildren,
      )
    }

    var updatedRoot =
      pruneNode(rootNode, 0) ?: rootNode.copy(size = 0L, fileCount = 0, children = emptyList())

    // Also subtract removed files that had been compacted into a directory's coalesced tail bucket.
    data class CoalescedDelta(var bytes: Long = 0L, var count: Int = 0)
    val coalescedAdjustments = HashMap<Pair<String, FileKind>, CoalescedDelta>()
    for (f in removedFiles) {
      val fPath = FsPath.normalize(f.path)
      if (fPath in removedIndividualPaths) continue
      val pDir = FsPath.normalize(f.parentPath)
      if (isRemovedPath(pDir) && pDir != normRoot) continue
      val d = coalescedAdjustments.getOrPut(pDir to f.kind) { CoalescedDelta() }
      d.bytes = StorageAnalyzer.saturatingAdd(d.bytes, f.size)
      d.count = (d.count.toLong() + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    if (coalescedAdjustments.isNotEmpty()) {
      val targetDirs = coalescedAdjustments.keys.mapTo(HashSet()) { it.first }
      fun adjustCoalesced(node: DiskNode, depth: Int): DiskNode {
        if (!node.isDir || depth > FsPath.MAX_DEPTH + 4) return node
        val normNode = FsPath.normalize(node.path)
        val relevantSubtree = targetDirs.any { d -> FsPath.isWithin(normNode, d) }
        if (!relevantSubtree) return node
        var changed = false
        val nextChildren = ArrayList<DiskNode>(node.children.size)
        for (child in node.children) {
          if (child.isCoalescedFiles && normNode in targetDirs) {
            val delta = coalescedAdjustments[normNode to child.kind]
            if (delta != null && (delta.bytes > 0L || delta.count > 0)) {
              changed = true
              val remBytes = (child.size - delta.bytes).coerceAtLeast(0L)
              val remCount = (child.fileCount - delta.count).coerceAtLeast(0)
              if (remCount > 0 && remBytes > 0L) {
                nextChildren += child.copy(size = remBytes, fileCount = remCount)
              }
              continue
            }
          }
          val adj = if (child.isDir) adjustCoalesced(child, depth + 1) else child
          if (adj !== child) changed = true
          if (!adj.isDir || adj.children.isNotEmpty() || adj.size > 0L) {
            nextChildren += adj
          } else {
            changed = true
          }
        }
        if (!changed) return node
        nextChildren.sortWith(StorageAnalyzer.NODE_SIZE_COMPARATOR)
        var totalBytes = 0L
        var totalFiles = 0
        for (c in nextChildren) {
          totalBytes = StorageAnalyzer.saturatingAdd(totalBytes, c.size)
          totalFiles =
            (totalFiles.toLong() + c.fileCount.toLong())
              .coerceAtMost(Int.MAX_VALUE.toLong())
              .toInt()
        }
        return node.copy(size = totalBytes, fileCount = totalFiles, children = nextChildren)
      }
      updatedRoot = adjustCoalesced(updatedRoot, 0)
    }

    val updatedFiles = files.filterNot { isRemovedFile(it) }
    return copy(
      rootNode = updatedRoot,
      files = updatedFiles,
      trashBytes = newTrashBytes,
      trashItemCount = newTrashItemCount,
      appCacheBytes = newAppCacheBytes,
    )
  }
}

/**
 * Single-pass, non-recursive NIO disk usage scanner over a local storage root.
 *
 * Security invariants:
 * - Never follows symbolic links ([LinkOption.NOFOLLOW_LINKS]).
 * - Skips special non-regular files (FIFOs, sockets, device nodes).
 * - Enforces [FsPath.MAX_DEPTH], `4096`-character path limits, [FsPath.isSafeName],
 *   [RecentFiles.FORBIDDEN_SYSTEM_PREFIXES], `Android/data` & `Android/obb` sandboxes,
 *   caller-supplied [privateDirs], and [skipPath] (such as Wayfinder's Trash).
 */
object StorageAnalyzer {
  private const val MAX_PATH_CHARS = 4096
  private const val PROGRESS_INTERVAL_NS = 60_000_000L

  private val SAFE_IMMEDIATE_CACHE_SUBDIRS = listOf("thumbs", "apk-inspect")
  private val SAFE_STAGED_OPEN_SUBDIRS = listOf("remote-open", "view-archive")
  private val SAFE_PARTIAL_CACHE_SUBDIRS = listOf("zip-open", "picker")
  private val CLOUD_TEMP_PREFIXES = listOf("wf-gdrive", "wf-onedrive", "wf-dropbox", "wf-dav")
  private const val CLOUD_TEMP_SUFFIX = ".part"
  private const val ACTIVE_CLOUD_TEMP_GRACE_MS = 60_000L

  internal val NODE_SIZE_COMPARATOR: Comparator<DiskNode> = Comparator { a, b ->
    val bySize = b.size.compareTo(a.size)
    if (bySize != 0) bySize else naturalCompare(a.name, b.name)
  }

  internal fun saturatingAdd(a: Long, b: Long): Long {
    val safeA = a.coerceAtLeast(0L)
    val safeB = b.coerceAtLeast(0L)
    return if (Long.MAX_VALUE - safeA < safeB) Long.MAX_VALUE else safeA + safeB
  }

  internal fun saturatingMultiply(a: Long, b: Long): Long {
    val safeA = a.coerceAtLeast(0L)
    val safeB = b.coerceAtLeast(0L)
    if (safeA == 0L || safeB == 0L) return 0L
    return if (safeA > Long.MAX_VALUE / safeB) Long.MAX_VALUE else safeA * safeB
  }

  private fun isForbiddenOrPrivate(path: String, privateDirs: List<String>): Boolean {
    if (path == "/" || path.isEmpty()) return true
    if (RecentFiles.FORBIDDEN_SYSTEM_PREFIXES.any { FsPath.isWithin(it, path) }) return true
    if (DirectoryIndex.hasRestrictedAndroidAppSegment(path)) return true
    if (privateDirs.any { FsPath.isWithin(it, path) }) return true
    return false
  }

  /**
   * Returns `true` if [path] or any ancestor component strictly beneath [rootPath] is a symbolic
   * link, or if [path]'s canonical target escapes [canonicalRoot] (defense-in-depth against
   * ancestor-swap TOCTOU).
   */
  internal fun hasSymlinkAncestorWithin(
    path: String,
    rootPath: String,
    canonicalRoot: String? = null,
  ): Boolean {
    if (path.isEmpty() || path.contains('\u0000')) return true
    val normPath = FsPath.normalize(path)
    val normRoot = FsPath.normalize(rootPath)
    if (normRoot.isNotBlank() && !FsPath.isWithin(normRoot, normPath)) return true
    var cur: String? = normPath
    var steps = 0
    while (cur != null && steps++ <= FsPath.MAX_DEPTH + 4) {
      if (FileInfo.isSymlink(cur)) return true
      if (normRoot.isNotBlank() && cur == normRoot) break
      val next = FsPath.parent(cur)
      if (next == null || next == cur) break
      cur = next
    }
    val expectedCanonRoot =
      canonicalRoot
        ?: normRoot
          .takeIf { it.isNotBlank() }
          ?.let { runCatching { FsPath.normalize(File(it).canonicalPath) }.getOrNull() }
    if (expectedCanonRoot != null) {
      val canonPath =
        runCatching { FsPath.normalize(File(normPath).canonicalPath) }.getOrNull() ?: return true
      if (!FsPath.isWithin(expectedCanonRoot, canonPath)) return true
    }
    return false
  }

  private data class PendingSubdir(
    val dirFile: File,
    val path: String,
    val name: String,
    val modified: Long,
    val isHidden: Boolean,
    val hasHiddenAncestor: Boolean,
    val depth: Int,
    val topGroupDir: String,
  )

  private class DirBuildFrame(
    val path: String,
    val name: String,
    val modified: Long,
    val isHidden: Boolean,
    val hasHiddenAncestor: Boolean,
    val depth: Int,
    val topGroupDir: String,
    val childFiles: ArrayList<DiskNode> = ArrayList(),
    val pendingSubdirs: ArrayDeque<PendingSubdir> = ArrayDeque(),
    val completedSubdirs: ArrayList<DiskNode> = ArrayList(),
  )

  const val DEFAULT_MAX_DIRS: Int = 500_000
  const val DEFAULT_MAX_FILES: Int = 2_500_000
  /**
   * Maximum individual regular-file [DiskNode]s retained per single directory; smaller tail files
   * coalesce per [FileKind].
   */
  const val MAX_INDIVIDUAL_FILES_PER_DIR: Int = 128
  private const val INCREMENTAL_COMPACT_TRIGGER: Int = 384
  private const val LOW_MEMORY_HEADROOM_BYTES: Long = 36L * 1024L * 1024L

  /**
   * Bounds [fileNodes] in place so a single directory with tens of thousands of tiny files retains
   * at most [maxIndividual] largest individual regular-file [DiskNode]s plus up to one coalesced
   * [DiskNode] per [FileKind], preserving exact byte totals, file counts, and file-type colors
   * without exhausting Android's heap.
   */
  internal fun compactDirectoryFileNodes(
    dirPath: String,
    dirName: String,
    dirModified: Long,
    dirHidden: Boolean,
    fileNodes: MutableList<DiskNode>,
    maxIndividual: Int = MAX_INDIVIDUAL_FILES_PER_DIR,
  ) {
    if (fileNodes.size <= maxIndividual) return
    class KindAcc(var bytes: Long = 0L, var count: Int = 0, var single: DiskNode? = null)
    val tailByKind = java.util.EnumMap<FileKind, KindAcc>(FileKind::class.java)
    val individuals = ArrayList<DiskNode>(fileNodes.size)
    for (n in fileNodes) {
      if (n.isCoalescedFiles) {
        val acc = tailByKind.getOrPut(n.kind) { KindAcc() }
        acc.bytes = saturatingAdd(acc.bytes, n.size)
        acc.count =
          (acc.count.toLong() + n.fileCount.coerceAtLeast(1).toLong())
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
      } else {
        individuals += n
      }
    }
    individuals.sortWith(NODE_SIZE_COMPARATOR)
    val keepCount = maxIndividual.coerceAtLeast(0).coerceAtMost(individuals.size)
    for (i in keepCount until individuals.size) {
      val overflow = individuals[i]
      val acc = tailByKind.getOrPut(overflow.kind) { KindAcc() }
      if (acc.count == 0) acc.single = overflow
      acc.bytes = saturatingAdd(acc.bytes, overflow.size)
      acc.count = (acc.count.toLong() + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    fileNodes.clear()
    for (i in 0 until keepCount) {
      fileNodes += individuals[i]
    }
    for ((kind, acc) in tailByKind) {
      if (acc.count <= 0) continue
      val single = acc.single
      if (acc.count == 1 && single != null) {
        fileNodes += single
      } else {
        fileNodes +=
          DiskNode(
            path = dirPath,
            name = dirName,
            isDir = false,
            size = acc.bytes,
            modified = dirModified,
            isHidden = dirHidden,
            kind = kind,
            fileCount = acc.count,
            isCoalescedFiles = true,
          )
      }
    }
  }

  fun scan(
    rootPath: String,
    includeHidden: Boolean = true,
    privateDirs: List<String> = emptyList(),
    skipPath: (String) -> Boolean = { false },
    spaceProvider: (String) -> FsSpace? = FileInfo::space,
    trashSummaryProvider: () -> Pair<Long, Int> = { 0L to 0 },
    appCacheBytesProvider: () -> Long = { 0L },
    maxDirs: Int = DEFAULT_MAX_DIRS,
    maxFiles: Int = DEFAULT_MAX_FILES,
    nowMs: Long = System.currentTimeMillis(),
    onProgress: (CleanScanProgress) -> Unit = {},
    isActive: () -> Boolean = { true },
  ): StorageSnapshot {
    val normRoot = FsPath.normalize(rootPath)
    val normPrivate = buildList {
      for (d in privateDirs) {
        if (d.isNotBlank() && !d.contains('\u0000')) {
          add(FsPath.normalize(d))
          runCatching { FsPath.normalize(File(d).canonicalPath) }.getOrNull()?.let { add(it) }
        }
      }
    }
      .distinct()

    val emptyRootNode =
      DiskNode(
        path = normRoot,
        name = FsPath.name(normRoot),
        isDir = true,
        size = 0L,
        modified = 0L,
        isHidden = false,
        kind = FileKind.Folder,
        fileCount = 0,
      )

    if (
      !FsPath.isLocalFile(normRoot) ||
        normRoot.contains('\u0000') ||
        normRoot.length > MAX_PATH_CHARS ||
        isForbiddenOrPrivate(normRoot, normPrivate) ||
        skipPath(normRoot) ||
        maxDirs <= 0 ||
        maxFiles <= 0 ||
        !isActive()
    ) {
      val (tBytes, tCount) = runCatching { trashSummaryProvider() }.getOrDefault(0L to 0)
      return StorageSnapshot(
        rootPath = normRoot,
        rootNode = emptyRootNode,
        files = emptyList(),
        volumeSpace = runCatching { spaceProvider(normRoot) }.getOrNull(),
        trashBytes = tBytes.coerceAtLeast(0L),
        trashItemCount = tCount.coerceAtLeast(0),
        appCacheBytes = runCatching { appCacheBytesProvider() }.getOrDefault(0L).coerceAtLeast(0L),
        includeHidden = includeHidden,
        scannedAtMs = nowMs,
      )
    }

    val rootFile = File(normRoot)
    val rootAttrs = runCatching {
      val a =
        Files.readAttributes(
          rootFile.toPath(),
          BasicFileAttributes::class.java,
          LinkOption.NOFOLLOW_LINKS,
        )
      if (a.isDirectory && !a.isSymbolicLink) a else null
    }
      .getOrNull()
    val canonicalRoot = runCatching { FsPath.normalize(rootFile.canonicalPath) }.getOrNull()

    if (
      rootAttrs == null || canonicalRoot == null || isForbiddenOrPrivate(canonicalRoot, normPrivate)
    ) {
      val (tBytes, tCount) = runCatching { trashSummaryProvider() }.getOrDefault(0L to 0)
      return StorageSnapshot(
        rootPath = normRoot,
        rootNode = emptyRootNode,
        files = emptyList(),
        volumeSpace = runCatching { spaceProvider(normRoot) }.getOrNull(),
        trashBytes = tBytes.coerceAtLeast(0L),
        trashItemCount = tCount.coerceAtLeast(0),
        appCacheBytes = runCatching { appCacheBytesProvider() }.getOrDefault(0L).coerceAtLeast(0L),
        includeHidden = includeHidden,
        scannedAtMs = nowMs,
      )
    }

    val visitedCanonicalDirs = HashSet<String>().apply { add(canonicalRoot) }
    val visitedDirFileKeys = HashSet<Any>().apply { rootAttrs.fileKey()?.let { add(it) } }
    val visitedFileKeys = HashSet<Any>()
    val allFiles = ArrayList<ScannedFile>(1024)
    var dirsScanned = 0
    var filesScanned = 0
    var runningBytes = 0L
    var lastProgressNs = 0L
    var lowHeapCandidateOnlyMode = false
    val runtime = Runtime.getRuntime()

    fun isLikelyCandidateUnderLowHeap(
      name: String,
      topGroupDir: String,
      size: Long,
      kind: FileKind,
    ): Boolean {
      if (size >= 1_000_000L || kind == FileKind.Apk) return true
      if (
        topGroupDir.endsWith("/Download", ignoreCase = true) ||
          topGroupDir.endsWith("/Downloads", ignoreCase = true)
      ) {
        return true
      }
      if (kind == FileKind.Image && name.contains("screen", ignoreCase = true)) return true
      val lower = name.lowercase(java.util.Locale.ROOT)
      return lower.endsWith(".tmp") ||
        lower.endsWith(".temp") ||
        lower.endsWith(".dmp") ||
        lower.endsWith(".crdownload") ||
        lower.endsWith(".part") ||
        lower.endsWith(".log") ||
        lower.startsWith(".thumbdata") ||
        lower == "thumbs.db" ||
        lower == ".ds_store"
    }

    fun maybeEmitProgress(folderName: String, force: Boolean = false) {
      val nowNs = System.nanoTime()
      if (force || nowNs - lastProgressNs >= PROGRESS_INTERVAL_NS) {
        lastProgressNs = nowNs
        onProgress(CleanScanProgress(filesScanned, dirsScanned, runningBytes, folderName))
      }
    }

    fun populateFrameFromDisk(dirFile: File, frame: DirBuildFrame) {
      if (!isActive() || dirsScanned >= maxDirs) return
      // Re-verify directory is still a non-symlink confined inside canonicalRoot before opening its
      // stream (TOCTOU).
      if (frame.depth > 0) {
        val curDirAttrs =
          runCatching {
            Files.readAttributes(
              dirFile.toPath(),
              BasicFileAttributes::class.java,
              LinkOption.NOFOLLOW_LINKS,
            )
          }
            .getOrNull() ?: return
        if (!curDirAttrs.isDirectory || curDirAttrs.isSymbolicLink) return
        val curCanon = runCatching { FsPath.normalize(dirFile.canonicalPath) }.getOrNull() ?: return
        if (
          !FsPath.isWithin(canonicalRoot, curCanon) || isForbiddenOrPrivate(curCanon, normPrivate)
        )
          return
      }
      dirsScanned++

      val isAndroidDirAtRoot = frame.depth == 1 && frame.name.equals("Android", ignoreCase = true)
      val framePathPrefix = if (frame.path == "/") "/" else "${frame.path}/"

      fun processChildPath(childPath: Path) {
        val childName = childPath.fileName?.toString() ?: return
        if (!FsPath.isSafeName(childName)) return
        val childHidden = childName.startsWith('.')
        if (!includeHidden && childHidden) return
        if (
          isAndroidDirAtRoot &&
            (childName.equals("data", ignoreCase = true) ||
              childName.equals("obb", ignoreCase = true))
        ) {
          return
        }

        if (framePathPrefix.length + childName.length > MAX_PATH_CHARS) return

        val attrs =
          try {
            Files.readAttributes(
              childPath,
              BasicFileAttributes::class.java,
              LinkOption.NOFOLLOW_LINKS,
            )
          } catch (_: Exception) {
            return
          }
        if (attrs.isSymbolicLink) return

        val modMs = attrs.lastModifiedTime().toMillis().coerceAtLeast(0L)
        val childHasHiddenAncestor = frame.hasHiddenAncestor || childHidden

        if (attrs.isDirectory) {
          if (frame.depth + 1 > FsPath.MAX_DEPTH || dirsScanned >= maxDirs) return
          val fullPath = framePathPrefix + childName
          if (isForbiddenOrPrivate(fullPath, normPrivate) || skipPath(fullPath)) return
          if (DirectoryIndex.hasRestrictedAndroidAppSegment(fullPath)) return
          val childFile = childPath.toFile()
          val canonDir =
            runCatching { FsPath.normalize(childFile.canonicalPath) }.getOrNull() ?: return
          if (isForbiddenOrPrivate(canonDir, normPrivate)) return
          if (!FsPath.isWithin(canonicalRoot, canonDir)) return
          val dirKey = attrs.fileKey()
          if (dirKey != null && !visitedDirFileKeys.add(dirKey)) return
          if (!visitedCanonicalDirs.add(canonDir)) return
          val subGroup = if (frame.depth == 0) fullPath else frame.topGroupDir
          frame.pendingSubdirs.addLast(
            PendingSubdir(
              dirFile = childFile,
              path = fullPath,
              name = childName,
              modified = modMs,
              isHidden = childHidden,
              hasHiddenAncestor = childHasHiddenAncestor,
              depth = frame.depth + 1,
              topGroupDir = subGroup,
            ),
          )
        } else if (attrs.isRegularFile) {
          if (filesScanned >= maxFiles) return
          // Deduplicate hardlinks by (st_dev, st_ino) so linked files are neither double-counted
          // nor flagged as duplicates.
          val fileKey = attrs.fileKey()
          if (fileKey != null && !visitedFileKeys.add(fileKey)) return
          val size = attrs.size().coerceAtLeast(0L)
          val kind = FileKind.fromName(childName)
          filesScanned++
          runningBytes = saturatingAdd(runningBytes, size)
          if (!lowHeapCandidateOnlyMode && filesScanned > 50_000 && (filesScanned and 0xFFF) == 0) {
            val used = runtime.totalMemory() - runtime.freeMemory()
            val remaining = runtime.maxMemory() - used
            if (remaining < LOW_MEMORY_HEADROOM_BYTES) {
              lowHeapCandidateOnlyMode = true
            }
          }
          if (
            !lowHeapCandidateOnlyMode ||
              isLikelyCandidateUnderLowHeap(childName, frame.topGroupDir, size, kind)
          ) {
            allFiles +=
              ScannedFile(
                name = childName,
                parentPath = frame.path,
                topGroupDir = frame.topGroupDir,
                size = size,
                modified = modMs,
                isHidden = childHidden,
                hasHiddenAncestor = childHasHiddenAncestor,
                kind = kind,
              )
          }
          frame.childFiles +=
            DiskNode(
              path = framePathPrefix + childName,
              name = childName,
              isDir = false,
              size = size,
              modified = modMs,
              isHidden = childHidden,
              kind = kind,
              fileCount = 1,
            )
          if (frame.childFiles.size >= INCREMENTAL_COMPACT_TRIGGER) {
            compactDirectoryFileNodes(
              frame.path,
              frame.name,
              frame.modified,
              frame.isHidden,
              frame.childFiles,
            )
          }
          if ((filesScanned and 0x7F) == 0) {
            maybeEmitProgress(frame.name)
          }
        }
      }

      try {
        Files.newDirectoryStream(dirFile.toPath()).use { stream ->
          for (childPath in stream) {
            if (!isActive()) break
            processChildPath(childPath)
          }
        }
      } catch (_: Exception) {
        dirFile.listFiles()?.forEach { child ->
          if (!isActive()) return@forEach
          processChildPath(child.toPath())
        }
      }
    }

    val stack = ArrayDeque<DirBuildFrame>()
    val rootFrame =
      DirBuildFrame(
        path = normRoot,
        name = FsPath.name(normRoot),
        modified = rootAttrs.lastModifiedTime().toMillis().coerceAtLeast(0L),
        isHidden = false,
        hasHiddenAncestor = false,
        depth = 0,
        topGroupDir = "",
      )
    populateFrameFromDisk(rootFile, rootFrame)
    stack.addLast(rootFrame)

    var builtRoot: DiskNode = emptyRootNode
    while (stack.isNotEmpty() && isActive()) {
      val top = stack.last()
      if (top.pendingSubdirs.isNotEmpty()) {
        val next = top.pendingSubdirs.removeFirst()
        val subFrame =
          DirBuildFrame(
            path = next.path,
            name = next.name,
            modified = next.modified,
            isHidden = next.isHidden,
            hasHiddenAncestor = next.hasHiddenAncestor,
            depth = next.depth,
            topGroupDir = next.topGroupDir,
          )
        populateFrameFromDisk(next.dirFile, subFrame)
        stack.addLast(subFrame)
      } else {
        stack.removeLast()
        compactDirectoryFileNodes(top.path, top.name, top.modified, top.isHidden, top.childFiles)
        val nonEmptySubdirs = top.completedSubdirs.filter { it.size > 0L || it.fileCount > 0 }
        val combined = ArrayList<DiskNode>(nonEmptySubdirs.size + top.childFiles.size)
        combined.addAll(nonEmptySubdirs)
        combined.addAll(top.childFiles)
        combined.sortWith(NODE_SIZE_COMPARATOR)
        var totalBytes = 0L
        var totalCount = 0
        for (c in combined) {
          totalBytes = saturatingAdd(totalBytes, c.size)
          totalCount =
            (totalCount.toLong() + c.fileCount.toLong())
              .coerceAtMost(Int.MAX_VALUE.toLong())
              .toInt()
        }
        val finalized =
          DiskNode(
            path = top.path,
            name = top.name,
            isDir = true,
            size = totalBytes,
            modified = top.modified,
            isHidden = top.isHidden,
            kind = FileKind.Folder,
            fileCount = totalCount,
            children = combined,
          )
        if (stack.isEmpty()) {
          builtRoot = finalized
        } else {
          stack.last().completedSubdirs += finalized
        }
      }
    }

    maybeEmitProgress(builtRoot.name, force = true)
    val space = runCatching { spaceProvider(normRoot) }.getOrNull()
    val (trashBytes, trashCount) = runCatching { trashSummaryProvider() }.getOrDefault(0L to 0)
    val appCacheBytes = runCatching { appCacheBytesProvider() }.getOrDefault(0L).coerceAtLeast(0L)

    return StorageSnapshot(
      rootPath = normRoot,
      rootNode = builtRoot,
      files = allFiles,
      volumeSpace = space,
      trashBytes = trashBytes.coerceAtLeast(0L),
      trashItemCount = trashCount.coerceAtLeast(0),
      appCacheBytes = appCacheBytes,
      includeHidden = includeHidden,
      scannedAtMs = nowMs,
    )
  }

  /**
   * Measures non-sensitive, safely clearable cache bytes inside Wayfinder's [cacheDir] (thumbnails,
   * staged remote previews, non-encrypted archive previews, and interrupted upload `.part` files),
   * excluding `zip-open/enc`, `picker/enc`, and `zip-stage` active encrypted session directories.
   */
  fun measureClearableAppCache(
    cacheDir: File,
    nowMs: Long = System.currentTimeMillis(),
    preserveRecentPickerAndCloudPart: Boolean = true,
    activeViewArchiveDirs: Set<String> = emptySet(),
  ): Long {
    if (!cacheDir.isDirectory || FileInfo.isSymlink(cacheDir.path)) return 0L
    var total = 0L
    for (sub in SAFE_IMMEDIATE_CACHE_SUBDIRS) {
      val dir = File(cacheDir, sub)
      if (!FileInfo.isSymlink(dir.path)) {
        total = saturatingAdd(total, measureTreeNoFollow(dir))
      }
    }
    for (sub in SAFE_STAGED_OPEN_SUBDIRS) {
      val base = File(cacheDir, sub)
      if (!base.isDirectory || FileInfo.isSymlink(base.path)) continue
      base.listFiles()?.forEach { child ->
        if (FileInfo.isSymlink(child.path)) return@forEach
        if (sub == "remote-open" && child.name == "clipboard") return@forEach
        if (sub == "view-archive" && child.name in activeViewArchiveDirs) return@forEach
        total = saturatingAdd(total, measureTreeNoFollow(child))
      }
    }
    for (sub in SAFE_PARTIAL_CACHE_SUBDIRS) {
      val base = File(cacheDir, sub)
      if (!base.isDirectory || FileInfo.isSymlink(base.path)) continue
      base.listFiles()?.forEach { child ->
        if (child.name != "enc" && !FileInfo.isSymlink(child.path)) {
          val freshPicker =
            preserveRecentPickerAndCloudPart &&
              sub == "picker" &&
              nowMs - CacheJanitor.freshestModifiedMillis(child) <= CacheJanitor.PICKER_ENC_TTL_MS
          if (!freshPicker) {
            total = saturatingAdd(total, measureTreeNoFollow(child))
          }
        }
      }
    }
    cacheDir.listFiles()?.forEach { entry ->
      if (
        entry.isFile &&
          !FileInfo.isSymlink(entry.path) &&
          CLOUD_TEMP_PREFIXES.any { entry.name.startsWith(it) } &&
          entry.name.endsWith(CLOUD_TEMP_SUFFIX)
      ) {
        val freshUpload =
          preserveRecentPickerAndCloudPart &&
            nowMs - entry.lastModified() <= ACTIVE_CLOUD_TEMP_GRACE_MS
        if (!freshUpload) {
          total = saturatingAdd(total, entry.length().coerceAtLeast(0L))
        }
      }
    }
    return total
  }

  /**
   * Deletes safely clearable staged cache files from [cacheDir] while preserving active encrypted
   * session subtrees (`zip-open/enc`, `picker/enc`, `zip-stage`), staged clipboard payloads
   * (`remote-open/clipboard`), currently open `view-archive` dirs, recent file-picker handoffs, and
   * in-flight cloud upload `.part` buffers, returning the bytes reclaimed.
   */
  fun clearSafeAppCache(
    cacheDir: File,
    nowMs: Long = System.currentTimeMillis(),
    preserveRecentPickerAndCloudPart: Boolean = true,
    activeViewArchiveDirs: Set<String> = emptySet(),
  ): Long {
    if (!cacheDir.isDirectory || FileInfo.isSymlink(cacheDir.path)) return 0L
    var reclaimed = 0L
    for (sub in SAFE_IMMEDIATE_CACHE_SUBDIRS) {
      val dir = File(cacheDir, sub)
      if (FileInfo.isSymlink(dir.path)) continue
      val bytes = measureTreeNoFollow(dir)
      if (bytes > 0L && FileInfo.deleteTree(dir)) {
        reclaimed = saturatingAdd(reclaimed, bytes)
      }
    }
    for (sub in SAFE_STAGED_OPEN_SUBDIRS) {
      val base = File(cacheDir, sub)
      if (!base.isDirectory || FileInfo.isSymlink(base.path)) continue
      base.listFiles()?.forEach { child ->
        if (FileInfo.isSymlink(child.path)) return@forEach
        if (sub == "remote-open" && child.name == "clipboard") return@forEach
        if (sub == "view-archive" && child.name in activeViewArchiveDirs) return@forEach
        val bytes = measureTreeNoFollow(child)
        if (bytes > 0L && FileInfo.deleteTree(child)) {
          reclaimed = saturatingAdd(reclaimed, bytes)
        }
      }
    }
    for (sub in SAFE_PARTIAL_CACHE_SUBDIRS) {
      val base = File(cacheDir, sub)
      if (!base.isDirectory || FileInfo.isSymlink(base.path)) continue
      base.listFiles()?.forEach { child ->
        if (child.name != "enc" && !FileInfo.isSymlink(child.path)) {
          val freshPicker =
            preserveRecentPickerAndCloudPart &&
              sub == "picker" &&
              nowMs - CacheJanitor.freshestModifiedMillis(child) <= CacheJanitor.PICKER_ENC_TTL_MS
          if (!freshPicker) {
            val bytes = measureTreeNoFollow(child)
            if (bytes > 0L && FileInfo.deleteTree(child)) {
              reclaimed = saturatingAdd(reclaimed, bytes)
            }
          }
        }
      }
    }
    cacheDir.listFiles()?.forEach { entry ->
      if (
        entry.isFile &&
          !FileInfo.isSymlink(entry.path) &&
          CLOUD_TEMP_PREFIXES.any { entry.name.startsWith(it) } &&
          entry.name.endsWith(CLOUD_TEMP_SUFFIX)
      ) {
        val freshUpload =
          preserveRecentPickerAndCloudPart &&
            nowMs - entry.lastModified() <= ACTIVE_CLOUD_TEMP_GRACE_MS
        if (!freshUpload) {
          val len = entry.length().coerceAtLeast(0L)
          if (entry.delete()) {
            reclaimed = saturatingAdd(reclaimed, len)
          }
        }
      }
    }
    return reclaimed
  }

  /** Measures total regular-file bytes beneath [root] without following symlinks. */
  fun measureTreeNoFollow(root: File): Long {
    if (!root.exists() || FileInfo.isSymlink(root.path)) return 0L
    var sum = 0L
    val stack = ArrayDeque<File>()
    stack.addLast(root)
    var visited = 0
    while (stack.isNotEmpty() && visited < 50_000) {
      val cur = stack.removeLast()
      visited++
      if (FileInfo.isSymlink(cur.path)) continue
      if (cur.isDirectory) {
        cur.listFiles()?.forEach { stack.addLast(it) }
      } else if (cur.isFile) {
        sum = saturatingAdd(sum, cur.length().coerceAtLeast(0L))
      }
    }
    return sum
  }
}
