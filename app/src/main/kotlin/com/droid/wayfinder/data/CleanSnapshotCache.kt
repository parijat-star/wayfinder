// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Persisted disk-cache entry holding a previously completed [StorageSnapshot] and its verified
 * [DuplicateGroup] clusters so reopening the **Clean** section restores the storage treemap and
 * recommendations instantaneously without rescanning 250K+ files.
 */
data class CachedCleanScan(
  val snapshot: StorageSnapshot,
  val duplicateGroups: List<DuplicateGroup>,
) {
  /**
   * Elapsed milliseconds between when this scan completed and [nowMs] (fails closed on clock skew /
   * invalid timestamp).
   */
  fun ageMs(nowMs: Long = System.currentTimeMillis()): Long =
    CleanSnapshotCache.safeAgeMs(snapshot.scannedAtMs, nowMs)

  /**
   * True when the scan is too old to safely display or act on file cleanup recommendations (older
   * than [CleanSnapshotCache.RECOMMENDATIONS_STALE_AFTER_MS]), while still young enough (<
   * [CleanSnapshotCache.CACHE_EXPIRY_MS]) to render the visual storage treemap.
   */
  fun areRecommendationsStale(nowMs: Long = System.currentTimeMillis()): Boolean =
    ageMs(nowMs) >= CleanSnapshotCache.RECOMMENDATIONS_STALE_AFTER_MS

  /** True when the cached scan has completely expired (>= [CleanSnapshotCache.CACHE_EXPIRY_MS]). */
  fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean =
    ageMs(nowMs) >= CleanSnapshotCache.CACHE_EXPIRY_MS
}

/**
 * Compact, OOM-proof, symlink-hardened v2 binary disk cache for [CachedCleanScan] stored under
 * `cacheDir/clean-cache/`.
 *
 * Format v2 (`scan_v2_<hash>.bin`) serializes:
 * 1. The pre-compacted [DiskNode] directory hierarchy (where directories with >128 files already
 *    coalesce trailing files per [FileKind]) directly without storing redundant per-file path
 *    strings.
 * 2. Only retained cleanup-candidate [ScannedFile] records (capped at [MAX_CACHED_FILES], with zero
 *    stored `fullPath` strings — reconstructed lazily on demand from pooled `parentPath` + `name`).
 * 3. Pre-verified SHA-256 [DuplicateGroup] clusters.
 *
 * Any legacy `scan_v1_*.bin` files (which stored all raw files and could exceed Android's 256 MB
 * heap on 250K+ file devices) are automatically unlinked during [load] and [save].
 */
object CleanSnapshotCache {
  private const val CACHE_SUBDIR = "clean-cache"
  private const val MAGIC = 0x5746434C // "WFCL"
  private const val VERSION = 3
  private const val MAX_TREE_NODES = 300_000
  private const val MAX_CACHED_FILES = 40_000
  // Must accommodate every node dir path plus distinct parentPath/topGroupDir strings from retained
  // candidate files.
  private const val MAX_POOLED_DIRS = MAX_TREE_NODES + MAX_CACHED_FILES * 2 + 16
  private const val MAX_DUP_GROUPS = 10_000
  private const val MAX_PATH_CHARS = 4096
  private const val SHA256_FOOTER_BYTES = 32
  private const val TMP_STALE_MS = 3600_000L
  private const val MAX_CLOCK_SKEW_MS = 60_000L

  private const val NODE_FLAG_DIR = 1
  private const val NODE_FLAG_HIDDEN = 2
  private const val NODE_FLAG_COALESCED = 4

  /**
   * Process-wide lock preventing concurrent windows from colliding on `clean-cache/` writes or
   * sweeps.
   */
  private val cacheIoLock = Any()

  /**
   * Cleanup recommendations are hidden once a scan is >= 30 minutes old to prevent stale file
   * deletions.
   */
  const val RECOMMENDATIONS_STALE_AFTER_MS: Long = 30L * 60_000L

  /** The entire cached storage map automatically expires after 24 hours. */
  const val CACHE_EXPIRY_MS: Long = 24L * 3600_000L

  /**
   * Computes scan age safely without `Long` underflow or silent backward wall-clock skew bypass:
   * invalid timestamps (`<= 0`) or backward jumps exceeding [MAX_CLOCK_SKEW_MS] fail closed to
   * [Long.MAX_VALUE].
   */
  fun safeAgeMs(scannedAtMs: Long, nowMs: Long): Long {
    if (scannedAtMs <= 0L || nowMs <= 0L) return Long.MAX_VALUE
    if (nowMs < scannedAtMs) {
      return if (scannedAtMs - nowMs > MAX_CLOCK_SKEW_MS) Long.MAX_VALUE else 0L
    }
    return nowMs - scannedAtMs
  }

  private fun cacheDirOf(baseCacheDir: File): File = File(baseCacheDir, CACHE_SUBDIR)

  private fun cacheFileFor(baseCacheDir: File, rootPath: String, includeHidden: Boolean): File {
    val norm = FsPath.normalize(rootPath)
    val keyBytes = "$norm|hidden=$includeHidden".toByteArray(Charsets.UTF_8)
    val hex =
      MessageDigest.getInstance("SHA-256").digest(keyBytes).take(12).joinToString("") {
        "%02x".format(it)
      }
    return File(cacheDirOf(baseCacheDir), "scan_v${VERSION}_$hex.bin")
  }

  /**
   * Unlinks legacy v1/v2 cache payloads and stale (> 1h) leftover `.tmp` files without disturbing
   * active sibling writes.
   */
  private fun sweepLegacyOrTempFiles(dir: File, nowMs: Long = System.currentTimeMillis()) {
    if (!dir.isDirectory || FileInfo.isSymlink(dir.path)) return
    dir.listFiles()?.forEach { f ->
      val n = f.name
      val isLegacy = n.startsWith("scan_v1_") || n.startsWith("scan_v2_")
      val isStaleTmp = n.endsWith(".tmp") && (nowMs - f.lastModified() > TMP_STALE_MS)
      if ((isLegacy || isStaleTmp) && !FileInfo.isSymlink(f.path)) {
        runCatching { f.delete() }
      }
    }
  }

  private fun isValidPooledPath(raw: String, expectedRoot: String): Boolean {
    if (raw.isEmpty()) return true
    if (raw.length > MAX_PATH_CHARS || raw.contains('\u0000')) return false
    val segs = raw.split('/')
    if (segs.any { it == ".." || it == "." }) return false
    val norm = FsPath.normalize(raw)
    if (norm != raw) return false
    if (!FsPath.isWithin(expectedRoot, norm)) return false
    if (DirectoryIndex.hasRestrictedAndroidAppSegment(norm)) return false
    if (segs.any { it.equals(".Wayfinder-Trash", ignoreCase = true) }) return false
    return true
  }

  /**
   * Loads a cached scan for `(rootPath, includeHidden)` if present, valid, integrity-verified, and
   * younger than [expiryMs]. Expired, corrupt, or oversized cache files are automatically deleted
   * and `null` is returned.
   */
  fun load(
    baseCacheDir: File,
    rootPath: String,
    includeHidden: Boolean,
    nowMs: Long = System.currentTimeMillis(),
    expiryMs: Long = CACHE_EXPIRY_MS,
    isActive: () -> Boolean = { true },
  ): CachedCleanScan? =
    synchronized(cacheIoLock) {
      val dir = cacheDirOf(baseCacheDir)
      if (!dir.isDirectory || FileInfo.isSymlink(dir.path)) return null
      sweepLegacyOrTempFiles(dir, nowMs)

      val file = cacheFileFor(baseCacheDir, rootPath, includeHidden)
      if (!file.isFile || FileInfo.isSymlink(file.path)) return null
      if (!isActive()) return null

      var cancelled = false
      val loaded: CachedCleanScan? =
        try {
          Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { rawIn ->
            val buffered = BufferedInputStream(rawIn, 64 * 1024)
            val digest = MessageDigest.getInstance("SHA-256")
            val digIn = DigestInputStream(buffered, digest)
            val dataIn = DataInputStream(digIn)
            val parsed =
              readPayload(
                inp = dataIn,
                expectedRoot = FsPath.normalize(rootPath),
                expectedIncludeHidden = includeHidden,
                isActive = {
                  val active = isActive()
                  if (!active) cancelled = true
                  active
                },
              )
            if (parsed == null) {
              null
            } else {
              // Verify trailing SHA-256 integrity footer directly from buffered stream (not
              // digested) and reject trailing bytes.
              digIn.on(false)
              val computedHash = digest.digest()
              val footer = ByteArray(SHA256_FOOTER_BYTES)
              var readFooter = 0
              while (readFooter < footer.size) {
                val n = buffered.read(footer, readFooter, footer.size - readFooter)
                if (n < 0) return@use null
                readFooter += n
              }
              if (!MessageDigest.isEqual(computedHash, footer)) return@use null
              if (buffered.read() != -1) return@use null
              parsed
            }
          }
        } catch (_: OutOfMemoryError) {
          runCatching { file.delete() }
          return null
        } catch (_: Exception) {
          if (!cancelled) runCatching { file.delete() }
          return null
        }

      if (cancelled) return null
      if (loaded == null) {
        runCatching { file.delete() }
        return null
      }

      val age = safeAgeMs(loaded.snapshot.scannedAtMs, nowMs)
      if (expiryMs <= 0L || age >= expiryMs) {
        runCatching { file.delete() }
        return null
      }
      loaded
    }

  /** Atomically persists [snapshot] and [duplicateGroups] into `cacheDir/clean-cache/`. */
  fun save(
    baseCacheDir: File,
    snapshot: StorageSnapshot,
    duplicateGroups: List<DuplicateGroup>,
  ): Boolean =
    synchronized(cacheIoLock) {
      if (FileInfo.isSymlink(baseCacheDir.path)) return false
      val dir = cacheDirOf(baseCacheDir)
      if (FileInfo.isSymlink(dir.path)) return false
      if (!dir.exists() && !dir.mkdirs()) return false
      sweepLegacyOrTempFiles(dir)

      val target = cacheFileFor(baseCacheDir, snapshot.rootPath, snapshot.includeHidden)
      val tmp = File(dir, "${target.name}.${UUID.randomUUID()}.tmp")
      try {
        Files.newOutputStream(
            tmp.toPath(),
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
          )
          .use { rawOut ->
            val buffered = BufferedOutputStream(rawOut, 64 * 1024)
            val digest = MessageDigest.getInstance("SHA-256")
            val digOut = DigestOutputStream(buffered, digest)
            val dataOut = DataOutputStream(digOut)
            val ok = writePayload(dataOut, snapshot, duplicateGroups)
            if (!ok) {
              runCatching { tmp.delete() }
              return false
            }
            dataOut.flush()
            digOut.on(false)
            buffered.write(digest.digest())
            buffered.flush()
          }
        if (FileInfo.isSymlink(target.path)) target.delete()
        try {
          Files.move(
            tmp.toPath(),
            target.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
          )
        } catch (_: AtomicMoveNotSupportedException) {
          Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        true
      } catch (_: OutOfMemoryError) {
        runCatching { tmp.delete() }
        false
      } catch (_: Exception) {
        runCatching { tmp.delete() }
        false
      }
    }

  /**
   * Deletes any cached snapshot files for [rootPath] (or all cached snapshots when [rootPath] is
   * null).
   */
  fun invalidate(baseCacheDir: File, rootPath: String? = null) {
    synchronized(cacheIoLock) {
      val dir = cacheDirOf(baseCacheDir)
      if (!dir.isDirectory || FileInfo.isSymlink(dir.path)) return
      sweepLegacyOrTempFiles(dir)
      if (rootPath == null) {
        dir.listFiles()?.forEach { f ->
          if (!FileInfo.isSymlink(f.path)) runCatching { f.delete() }
        }
      } else {
        for (hidden in listOf(true, false)) {
          val f = cacheFileFor(baseCacheDir, rootPath, hidden)
          if (!FileInfo.isSymlink(f.path)) runCatching { f.delete() }
        }
      }
    }
  }

  private fun selectFilesForSerialization(
    allFiles: List<ScannedFile>,
    duplicateGroups: List<DuplicateGroup>,
  ): List<ScannedFile> {
    if (allFiles.size <= MAX_CACHED_FILES) return allFiles
    val out = ArrayList<ScannedFile>(MAX_CACHED_FILES)
    val seen = HashSet<String>(MAX_CACHED_FILES * 2)
    for (g in duplicateGroups.take(MAX_DUP_GROUPS)) {
      for (f in g.allFiles) {
        if (out.size >= MAX_CACHED_FILES) break
        if (seen.add(f.path)) out += f
      }
    }
    val sortedBySize = allFiles.sortedByDescending { it.size }
    for (f in sortedBySize) {
      if (out.size >= MAX_CACHED_FILES) break
      if (seen.add(f.path)) out += f
    }
    return out
  }

  private fun compactNodeForSerialization(root: DiskNode): DiskNode {
    if (!root.isDir) return root
    class Frame(
      val node: DiskNode,
      var nextIdx: Int = 0,
      val dirs: ArrayList<DiskNode> = ArrayList(),
      val files: ArrayList<DiskNode> = ArrayList(),
    )
    val stack = ArrayDeque<Frame>()
    stack.addLast(Frame(root))
    var lastBuilt: DiskNode = root
    while (stack.isNotEmpty()) {
      val top = stack.last()
      if (top.nextIdx < top.node.children.size) {
        val c = top.node.children[top.nextIdx++]
        if (c.isDir) {
          if (stack.size <= FsPath.MAX_DEPTH + 1) {
            stack.addLast(Frame(c))
          }
        } else {
          top.files += c
        }
      } else {
        stack.removeLast()
        val rawFileCount = top.files.size
        val needsFileCompact = rawFileCount > StorageAnalyzer.MAX_INDIVIDUAL_FILES_PER_DIR
        if (needsFileCompact) {
          StorageAnalyzer.compactDirectoryFileNodes(
            top.node.path,
            top.node.name,
            top.node.modified,
            top.node.isHidden,
            top.files,
          )
        }
        val rebuilt =
          if (
            !needsFileCompact &&
              top.dirs.size + top.files.size == top.node.children.size &&
              top.dirs.indices.all { i -> top.dirs[i] === top.node.children.filter { it.isDir }[i] }
          ) {
            top.node
          } else {
            val combined = ArrayList<DiskNode>(top.dirs.size + top.files.size)
            combined.addAll(top.dirs)
            combined.addAll(top.files)
            combined.sortWith(StorageAnalyzer.NODE_SIZE_COMPARATOR)
            top.node.copy(children = combined)
          }
        if (stack.isEmpty()) {
          lastBuilt = rebuilt
        } else {
          stack.last().dirs += rebuilt
        }
      }
    }
    return lastBuilt
  }

  private fun writePayload(
    out: DataOutputStream,
    snapshot: StorageSnapshot,
    duplicateGroups: List<DuplicateGroup>,
  ): Boolean {
    out.writeInt(MAGIC)
    out.writeInt(VERSION)
    val normRoot = FsPath.normalize(snapshot.rootPath)
    out.writeUTF(normRoot)
    out.writeBoolean(snapshot.includeHidden)
    out.writeLong(snapshot.scannedAtMs)
    out.writeBoolean(snapshot.volumeSpace != null)
    if (snapshot.volumeSpace != null) {
      out.writeLong(snapshot.volumeSpace.free)
      out.writeLong(snapshot.volumeSpace.total)
    }
    out.writeLong(snapshot.trashBytes)
    out.writeInt(snapshot.trashItemCount)
    out.writeLong(snapshot.appCacheBytes)

    val compactedRoot = compactNodeForSerialization(snapshot.rootNode)
    val filesToWrite = selectFilesForSerialization(snapshot.files, duplicateGroups)

    // Pool directory paths & topGroupDir strings across both the tree and retained candidate files.
    val stringPool = ArrayList<String>(1024)
    val poolIndex = HashMap<String, Int>(1024)
    fun intern(s: String): Int =
      poolIndex.getOrPut(s) {
        val idx = stringPool.size
        stringPool += s
        idx
      }
    intern("")
    intern(normRoot)

    // Iterative pre-order walk of compactedRoot (respecting MAX_DEPTH) to count nodes and intern
    // directory paths.
    val orderedNodes = ArrayList<Pair<DiskNode, String>>(1024) // (node, parentDirPath)
    val walkStack = ArrayDeque<Triple<DiskNode, String, Int>>()
    walkStack.addLast(Triple(compactedRoot, "", 0))
    while (walkStack.isNotEmpty() && orderedNodes.size < MAX_TREE_NODES) {
      val (cur, parentDirPath, depth) = walkStack.removeLast()
      orderedNodes += cur to parentDirPath
      if (cur.isDir) {
        intern(cur.path)
        if (depth < FsPath.MAX_DEPTH) {
          val children = cur.children
          for (i in children.lastIndex downTo 0) {
            walkStack.addLast(Triple(children[i], cur.path, depth + 1))
          }
        }
      } else {
        intern(parentDirPath)
      }
    }

    for (f in filesToWrite) {
      intern(f.parentPath)
      intern(f.topGroupDir)
    }

    if (stringPool.size > MAX_POOLED_DIRS) return false

    out.writeInt(stringPool.size)
    for (s in stringPool) {
      out.writeUTF(s)
    }

    // Write compacted DiskNode hierarchy iteratively (pre-order: each node records child count
    // present in stream).
    val includedSet =
      java.util.Collections.newSetFromMap(
        java.util.IdentityHashMap<DiskNode, Boolean>(orderedNodes.size),
      )
    for ((n, _) in orderedNodes) includedSet.add(n)

    out.writeInt(orderedNodes.size)
    for ((n, parentDirPath) in orderedNodes) {
      val flags =
        (if (n.isDir) NODE_FLAG_DIR else 0) or
          (if (n.isHidden) NODE_FLAG_HIDDEN else 0) or
          (if (n.isCoalescedFiles) NODE_FLAG_COALESCED else 0)
      out.writeByte(flags)
      if (n.isDir) {
        out.writeInt(intern(n.path))
      } else {
        out.writeInt(intern(parentDirPath))
      }
      out.writeUTF(n.name)
      out.writeLong(n.size)
      out.writeLong(n.modified)
      out.writeByte(n.kind.ordinal)
      out.writeInt(n.fileCount)
      val serializedChildCount = if (n.isDir) n.children.count { it in includedSet } else 0
      out.writeInt(serializedChildCount)
    }

    val fileIndexByPath = HashMap<String, Int>(filesToWrite.size * 2)
    out.writeInt(filesToWrite.size)
    filesToWrite.forEachIndexed { idx, f ->
      fileIndexByPath[f.path] = idx
      out.writeInt(intern(f.parentPath))
      out.writeInt(intern(f.topGroupDir))
      out.writeUTF(f.name)
      out.writeLong(f.size)
      out.writeLong(f.modified)
      val flags = (if (f.isHidden) 1 else 0) or (if (f.hasHiddenAncestor) 2 else 0)
      out.writeByte(flags)
      out.writeByte(f.kind.ordinal)
    }

    val serializableGroups =
      duplicateGroups.take(MAX_DUP_GROUPS).mapNotNull { g ->
        val origIdx = fileIndexByPath[g.original.path] ?: return@mapNotNull null
        val seen = HashSet<Int>().apply { add(origIdx) }
        val copyIndices =
          g.copies.mapNotNull { c ->
            val idx = fileIndexByPath[c.path] ?: return@mapNotNull null
            if (seen.add(idx)) idx else null
          }
        if (copyIndices.isEmpty()) null else Triple(g, origIdx, copyIndices)
      }
    out.writeInt(serializableGroups.size)
    for ((g, origIdx, copyIndices) in serializableGroups) {
      out.writeUTF(g.sha256)
      out.writeLong(g.unitBytes)
      out.writeInt(origIdx)
      out.writeInt(copyIndices.size)
      for (cIdx in copyIndices) out.writeInt(cIdx)
    }
    return true
  }

  private fun readPayload(
    inp: DataInputStream,
    expectedRoot: String,
    expectedIncludeHidden: Boolean,
    isActive: () -> Boolean,
  ): CachedCleanScan? {
    if (inp.readInt() != MAGIC) return null
    if (inp.readInt() != VERSION) return null
    val rootPath = FsPath.normalize(inp.readUTF())
    val includeHidden = inp.readBoolean()
    if (rootPath != expectedRoot || includeHidden != expectedIncludeHidden) return null

    val scannedAtMs = inp.readLong()
    val hasSpace = inp.readBoolean()
    val space =
      if (hasSpace) {
        FsSpace(free = inp.readLong().coerceAtLeast(0L), total = inp.readLong().coerceAtLeast(0L))
      } else {
        null
      }
    val trashBytes = inp.readLong().coerceAtLeast(0L)
    val trashCount = inp.readInt().coerceAtLeast(0)
    val appCacheBytes = inp.readLong().coerceAtLeast(0L)

    val poolCount = inp.readInt()
    if (poolCount !in 1..MAX_POOLED_DIRS) return null
    val pool =
      Array(poolCount) { idx ->
        if ((idx and 0x3FF) == 0 && !isActive()) return null
        val s = inp.readUTF()
        if (!isValidPooledPath(s, expectedRoot)) return null
        s
      }

    val nodeCount = inp.readInt()
    if (nodeCount !in 1..MAX_TREE_NODES) return null
    val kindValues = FileKind.entries

    class RawTreeRecord(
      val flags: Int,
      val pathOrParent: String,
      val name: String,
      val size: Long,
      val modified: Long,
      val kind: FileKind,
      val fileCount: Int,
      val childCount: Int,
    )

    val rawNodes = ArrayList<RawTreeRecord>(nodeCount)
    var totalDeclaredChildren = 0L
    for (i in 0 until nodeCount) {
      if ((i and 0x1FF) == 0 && !isActive()) return null
      val flags = inp.readUnsignedByte()
      val poolIdx = inp.readInt()
      if (poolIdx !in 0 until poolCount) return null
      val pathOrParent = pool[poolIdx]
      val name = inp.readUTF()
      if (i > 0 && (flags and NODE_FLAG_COALESCED) == 0 && !FsPath.isSafeName(name)) return null
      val size = inp.readLong().coerceAtLeast(0L)
      val modified = inp.readLong().coerceAtLeast(0L)
      val kindOrd = inp.readUnsignedByte()
      val isDir = (flags and NODE_FLAG_DIR) != 0
      val kind =
        kindValues.getOrNull(kindOrd) ?: if (isDir) FileKind.Folder else FileKind.fromName(name)
      val fCount = inp.readInt().coerceAtLeast(0)
      val cCount = inp.readInt()
      if (cCount !in 0 until nodeCount) return null
      if (!isDir && cCount != 0) return null
      totalDeclaredChildren += cCount.toLong()
      if (totalDeclaredChildren > (nodeCount - 1).toLong()) return null
      rawNodes += RawTreeRecord(flags, pathOrParent, name, size, modified, kind, fCount, cCount)
    }
    if (totalDeclaredChildren != (nodeCount - 1).toLong()) return null

    // Reconstruct immutable DiskNode tree iteratively in reverse post-order using explicit bounded
    // frame stack.
    class BuildSlot(val rec: RawTreeRecord, val children: ArrayList<DiskNode>)
    val buildStack = ArrayDeque<BuildSlot>()
    var rootNode: DiskNode? = null

    for (i in 0 until nodeCount) {
      if ((i and 0x1FF) == 0 && !isActive()) return null
      if (rootNode != null) return null // reject duplicate trailing root records
      val rec = rawNodes[i]
      val isDir = (rec.flags and NODE_FLAG_DIR) != 0
      val isHidden = (rec.flags and NODE_FLAG_HIDDEN) != 0
      val isCoalesced = (rec.flags and NODE_FLAG_COALESCED) != 0
      if (!isDir || rec.childCount == 0) {
        val leafPath =
          when {
            isDir -> rec.pathOrParent
            isCoalesced -> rec.pathOrParent
            rec.pathOrParent == "/" || rec.pathOrParent.isEmpty() -> "/${rec.name}"
            else -> "${rec.pathOrParent}/${rec.name}"
          }
        if (leafPath.length > MAX_PATH_CHARS || !FsPath.isWithin(expectedRoot, leafPath))
          return null
        var completed =
          DiskNode(
            path = leafPath,
            name = rec.name,
            isDir = isDir,
            size = rec.size,
            modified = rec.modified,
            isHidden = isHidden,
            kind = rec.kind,
            fileCount = rec.fileCount,
            isCoalescedFiles = isCoalesced,
          )
        while (buildStack.isNotEmpty()) {
          val parentSlot = buildStack.last()
          parentSlot.children += completed
          if (parentSlot.children.size == parentSlot.rec.childCount) {
            buildStack.removeLast()
            val pr = parentSlot.rec
            completed =
              DiskNode(
                path = pr.pathOrParent,
                name = pr.name,
                isDir = true,
                size = pr.size,
                modified = pr.modified,
                isHidden = (pr.flags and NODE_FLAG_HIDDEN) != 0,
                kind = FileKind.Folder,
                fileCount = pr.fileCount,
                children = parentSlot.children,
              )
          } else {
            break
          }
        }
        if (buildStack.isEmpty()) {
          rootNode = completed
          if (i != nodeCount - 1) return null
        }
      } else {
        if (buildStack.size >= FsPath.MAX_DEPTH + 1) return null
        buildStack.addLast(BuildSlot(rec, ArrayList(rec.childCount)))
      }
    }
    val validRootNode = rootNode ?: return null
    if (buildStack.isNotEmpty()) return null
    if (FsPath.normalize(validRootNode.path) != expectedRoot) return null

    val fileCount = inp.readInt()
    if (fileCount !in 0..MAX_CACHED_FILES) return null
    val files = ArrayList<ScannedFile>(fileCount)
    for (i in 0 until fileCount) {
      if ((i and 0x1FF) == 0 && !isActive()) return null
      val parentIdx = inp.readInt()
      val groupIdx = inp.readInt()
      if (parentIdx !in 0 until poolCount || groupIdx !in 0 until poolCount) return null
      val parentPath = pool[parentIdx]
      val topGroupDir = pool[groupIdx]
      if (parentPath.isEmpty()) return null
      val name = inp.readUTF()
      if (!FsPath.isSafeName(name)) return null
      val size = inp.readLong().coerceAtLeast(0L)
      val modified = inp.readLong().coerceAtLeast(0L)
      val flags = inp.readUnsignedByte()
      val kindOrd = inp.readUnsignedByte()
      val kind = kindValues.getOrNull(kindOrd) ?: FileKind.fromName(name)
      // Zero fullPath String allocation! ScannedFile computes path on demand from pooled parentPath
      // + name.
      files +=
        ScannedFile(
          name = name,
          parentPath = parentPath,
          topGroupDir = topGroupDir,
          size = size,
          modified = modified,
          isHidden = (flags and 1) != 0,
          hasHiddenAncestor = (flags and 2) != 0,
          kind = kind,
        )
    }

    val groupCount = inp.readInt()
    if (groupCount !in 0..MAX_DUP_GROUPS) return null
    val dupGroups = ArrayList<DuplicateGroup>(groupCount)
    var totalCopyIndices = 0L
    for (gIdx in 0 until groupCount) {
      val sha = inp.readUTF()
      if (sha.length > 128) return null
      val unitBytes = inp.readLong().coerceAtLeast(0L)
      val origIdx = inp.readInt()
      val copyCount = inp.readInt()
      if (origIdx !in 0 until files.size || copyCount !in 1..files.size) return null
      totalCopyIndices += copyCount.toLong()
      if (totalCopyIndices > MAX_CACHED_FILES.toLong()) return null
      val seenIndices = HashSet<Int>(copyCount * 2).apply { add(origIdx) }
      val copies = ArrayList<ScannedFile>(copyCount)
      for (c in 0 until copyCount) {
        val cIdx = inp.readInt()
        if (cIdx !in 0 until files.size || !seenIndices.add(cIdx)) return null
        copies += files[cIdx]
      }
      dupGroups +=
        DuplicateGroup(
          sha256 = sha,
          unitBytes = unitBytes,
          original = files[origIdx],
          copies = copies,
        )
    }

    val snapshot =
      StorageSnapshot(
        rootPath = rootPath,
        rootNode = validRootNode,
        files = files,
        volumeSpace = space,
        trashBytes = trashBytes,
        trashItemCount = trashCount,
        appCacheBytes = appCacheBytes,
        includeHidden = includeHidden,
        scannedAtMs = scannedAtMs,
      )
    return CachedCleanScan(snapshot = snapshot, duplicateGroups = dupGroups)
  }
}
