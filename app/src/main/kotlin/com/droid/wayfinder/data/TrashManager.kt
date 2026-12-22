// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.File
import java.io.IOException
import java.util.Locale

data class Trashed(val original: String, val trashed: String)

/**
 * Platform bridge for Android 17+ `MediaStore` Trash operations (`mark_file_as_trashed` /
 * `mark_file_as_restored`) and `MediaStore` index cleanup. Returning `null` from [trashFile] or
 * [restoreFile] instructs [TrashManager] to execute the compatible `.trash-storage` filesystem
 * layout directly (Android 11–16 and unit tests).
 */
interface SystemTrashBridge {
  fun trashFile(path: String): String? = null

  fun restoreFile(trashedPath: String, targetParentPath: String? = null): String? = null

  fun onDirectFileTransfer(fromPath: String, toPath: String) {}

  fun onPermanentDelete(trashedPath: String) {}

  fun onEmptyTrash(trashRootPath: String) {}
}

/**
 * Recycle bin unified with Android's `.trash-storage` directory layout
 * (`<root>/<relParent>/.trashed-<expiresSec>-<name>`), with optional read/restore/delete/prune
 * migration support for legacy `<legacyRoot>/<slot>/<name>` entries.
 *
 * The bin lives on shared storage, so its contents are treated as untrusted: restored origins must
 * resolve to a safe absolute local path outside the bin and inside [allowedRoots], permanent
 * deletion is strictly confined to the bin, items older than [RETENTION_DAYS] days are pruned
 * automatically, and symbolic links are never followed.
 */
class TrashManager(
  private val root: File,
  private val allowedRoots: List<String> = listOfNotNull(root.parentFile?.path),
  private val forbiddenRoots: List<String> = emptyList(),
  private val legacyRoot: File? = null,
  private val systemBridge: SystemTrashBridge? = null,
  private val clockMillis: () -> Long = System::currentTimeMillis,
) {

  data class ParsedTrashName(val expiresEpochSec: Long, val originalName: String)

  private sealed interface TrashItemLocation {
    val binRoot: File
    val file: File

    data class StorageTopLevel(
      override val binRoot: File,
      val relParentSegments: List<String>,
      val parsed: ParsedTrashName,
      override val file: File,
    ) : TrashItemLocation

    data class LegacySlotTopLevel(
      override val binRoot: File,
      val slotDir: File,
      override val file: File,
    ) : TrashItemLocation
  }

  private fun trashRoots(): List<File> =
    if (legacyRoot != null && FsPath.normalize(legacyRoot.path) != FsPath.normalize(root.path)) {
      listOf(root, legacyRoot)
    } else {
      listOf(root)
    }

  private fun matchedTrashRoot(path: String): File? {
    val outer = FsPath.zipSplit(path)?.first ?: path
    if (outer.split('/').any { it == "." || it == ".." }) return null
    return trashRoots().firstOrNull { isWithinIgnoreCase(it.path, outer) }
  }

  fun isInTrash(path: String): Boolean {
    if (path == FsPath.TRASH_ROOT) return true
    val outer = FsPath.zipSplit(path)?.first ?: path
    val resolved = resolveLexicalDotSegments(outer)
    return trashRoots().any { isWithinIgnoreCase(it.path, resolved) } ||
      isTrashSegmentPath(resolved)
  }

  /**
   * Strips `.trashed-<expiresSec>-` from a nested [FileEntry] inside a trashed folder for clean
   * display.
   */
  fun presentNestedEntry(entry: FileEntry): FileEntry {
    val clean = cleanTrashPrefix(entry.name)
    if (clean == entry.name) return entry
    return entry.copy(name = clean, isHidden = clean.startsWith("."))
  }

  /** True when [trashedPath] is a top-level item directly listed in Trash. */
  fun isTopLevelItem(trashedPath: String): Boolean =
    !FsPath.isZip(trashedPath) && locateTopLevel(trashedPath) != null

  /**
   * True when [trashedPath] lies strictly beneath a top-level trashed folder or inside a trashed
   * archive.
   */
  fun isNestedItem(trashedPath: String): Boolean {
    val zipSplit = FsPath.zipSplit(trashedPath)
    if (zipSplit != null) {
      val archivePath = zipSplit.first
      return locateTopLevel(archivePath) != null || isNestedDirectoryChild(archivePath)
    }
    return isNestedDirectoryChild(trashedPath)
  }

  private fun isNestedDirectoryChild(path: String): Boolean {
    if (path.split('/').any { it == "." || it == ".." }) return false
    val binRoot = matchedTrashRoot(path) ?: return false
    val normRoot = FsPath.normalize(binRoot.path)
    val normPath = FsPath.normalize(path)
    if (!isWithinIgnoreCase(normRoot, normPath) || normPath.equals(normRoot, ignoreCase = true))
      return false
    val prefixLen = if (normRoot == "/") 1 else normRoot.length
    val rel = normPath.substring(prefixLen).trim('/').split('/').filter { it.isNotEmpty() }
    if (rel.isEmpty() || !rel.all { FsPath.isSafeName(it) }) return false
    val firstTrashedIdx = rel.indexOfFirst { parseTrashedName(it) != null }
    if (firstTrashedIdx >= 0) {
      return firstTrashedIdx < rel.lastIndex
    }
    // Legacy `<binRoot>/<slot>/<dir>/<child>` layout (requires `.origin` marker in `<slot>`).
    val slotOrigin = File(File(binRoot, rel[0]), ".origin")
    return rel.size >= 3 && slotOrigin.isFile && !FileInfo.isSymlink(slotOrigin.path)
  }

  /**
   * Human-friendly `(label, targetPath)` breadcrumbs rooted at [FsPath.TRASH_ROOT] (hiding internal
   * `.trash-storage/<relParent>` and legacy `.Wayfinder-Trash/<slot>` segments and stripping
   * `.trashed-<sec>-`), or null when [path] is outside the Trash.
   */
  fun breadcrumbsOf(path: String, trashLabel: String = "Trash"): List<Pair<String, String>>? {
    if (path == FsPath.TRASH_ROOT) return listOf(trashLabel to FsPath.TRASH_ROOT)
    val binRoot = matchedTrashRoot(path) ?: return null
    val normRoot = FsPath.normalize(binRoot.path)
    val normPath = FsPath.normalize(path)
    if (normPath.equals(normRoot, ignoreCase = true)) return listOf(trashLabel to FsPath.TRASH_ROOT)
    val prefixLen = if (normRoot == "/") 1 else normRoot.length
    val rel = normPath.substring(prefixLen).trim('/').split('/').filter { it.isNotEmpty() }
    if (rel.isEmpty()) return listOf(trashLabel to FsPath.TRASH_ROOT)
    val out = mutableListOf(trashLabel to FsPath.TRASH_ROOT)
    val firstTrashedIdx = rel.indexOfFirst { parseTrashedName(it.removeSuffix("!")) != null }
    if (firstTrashedIdx >= 0) {
      var cur = normRoot + "/" + rel.take(firstTrashedIdx + 1).joinToString("/")
      out += cleanTrashPrefix(rel[firstTrashedIdx].removeSuffix("!")) to cur
      for (seg in rel.drop(firstTrashedIdx + 1)) {
        cur = "$cur/$seg"
        out += cleanTrashPrefix(seg.removeSuffix("!")) to cur
      }
      return out
    }
    if (rel.size < 2) return out
    var cur = "$normRoot/${rel[0]}/${rel[1]}"
    out += cleanTrashPrefix(rel[1].removeSuffix("!")) to cur
    for (seg in rel.drop(2)) {
      cur = "$cur/$seg"
      out += cleanTrashPrefix(seg.removeSuffix("!")) to cur
    }
    return out
  }

  private fun locateTopLevel(trashedPath: String): TrashItemLocation? {
    if (FsPath.isZip(trashedPath) || trashedPath.contains('\u0000')) return null
    if (trashedPath.split('/').any { it == "." || it == ".." }) return null
    val binRoot = matchedTrashRoot(trashedPath) ?: return null
    val normRoot = FsPath.normalize(binRoot.path)
    val normPath = FsPath.normalize(trashedPath)
    if (normPath.equals(normRoot, ignoreCase = true)) return null
    val prefixLen = if (normRoot == "/") 1 else normRoot.length
    val rel = normPath.substring(prefixLen).trim('/').split('/').filter { it.isNotEmpty() }
    if (rel.isEmpty() || !rel.all { FsPath.isSafeName(it) }) return null
    val firstTrashedIdx = rel.indexOfFirst { parseTrashedName(it) != null }
    if (firstTrashedIdx >= 0) {
      if (firstTrashedIdx != rel.lastIndex) return null
      val parsed = parseTrashedName(rel.last()) ?: return null
      return TrashItemLocation.StorageTopLevel(
        binRoot = binRoot,
        relParentSegments = rel.dropLast(1),
        parsed = parsed,
        file = File(normPath),
      )
    }
    if (rel.size == 2 && !rel[1].equals(".origin", ignoreCase = true)) {
      val slotDir = File(binRoot, rel[0])
      val originMarker = File(slotDir, ".origin")
      if (originMarker.exists() || FileInfo.isSymlink(originMarker.path)) {
        return TrashItemLocation.LegacySlotTopLevel(
          binRoot = binRoot,
          slotDir = slotDir,
          file = File(slotDir, rel[1]),
        )
      }
    }
    return null
  }

  private fun hasTrashInternalSymlink(binRoot: File, target: File): Boolean {
    if (FileInfo.isSymlink(binRoot.path)) return true
    val normRoot = FsPath.normalize(binRoot.path)
    var cur: File? = target.parentFile
    var steps = 0
    while (cur != null && steps++ <= FsPath.MAX_DEPTH) {
      val curNorm = FsPath.normalize(cur.path)
      if (FileInfo.isSymlink(curNorm)) return true
      if (curNorm == normRoot) break
      cur = cur.parentFile
    }
    return false
  }

  private fun ensureSafeSubdir(base: File, relSegments: List<String>): File {
    if (FileInfo.isSymlink(base.path)) {
      throw IOException("Refusing to use symbolic link Trash folder")
    }
    if (!base.exists() && !base.mkdirs() && !base.isDirectory) {
      throw IOException("Couldn't create the Trash folder")
    }
    var cur = base
    for (seg in relSegments) {
      if (!FsPath.isSafeName(seg)) throw IOException("Invalid path segment: $seg")
      val next = File(cur, seg)
      if (FileInfo.isSymlink(next.path)) {
        throw IOException("Refusing to traverse symbolic link in Trash")
      }
      if (next.exists() && !next.isDirectory) {
        throw IOException("Conflicting entry in Trash path")
      }
      if (!next.exists() && !next.mkdir() && !next.isDirectory) {
        throw IOException("Couldn't create Trash subfolder")
      }
      cur = next
    }
    return cur
  }

  private fun trashChildrenOnDisk(dir: File, expiresEpochSec: Long, depth: Int = 0) {
    if (depth >= FsPath.MAX_DEPTH || FileInfo.isSymlink(dir.path)) return
    val children = dir.listFiles() ?: return
    for (child in children) {
      if (parseTrashedName(child.name) != null) continue
      val childIsLink = FileInfo.isSymlink(child.path)
      var candidateSec = expiresEpochSec
      var target = File(dir, buildTrashedName(candidateSec, child.name))
      var attempts = 0
      while ((target.exists() || FileInfo.isSymlink(target.path)) && attempts++ < 1_000) {
        candidateSec++
        target = File(dir, buildTrashedName(candidateSec, child.name))
      }
      val actual =
        if (!target.exists() && !FileInfo.isSymlink(target.path) && child.renameTo(target)) {
          target
        } else {
          child
        }
      if (!childIsLink && actual.isDirectory && !FileInfo.isSymlink(actual.path)) {
        trashChildrenOnDisk(actual, expiresEpochSec, depth + 1)
      }
    }
  }

  private fun restoreChildrenOnDisk(dir: File, depth: Int = 0) {
    if (depth >= FsPath.MAX_DEPTH || FileInfo.isSymlink(dir.path)) return
    val children = dir.listFiles() ?: return
    for (child in children) {
      val childIsLink = FileInfo.isSymlink(child.path)
      val parsed = parseTrashedName(child.name)
      val actual =
        if (parsed != null) {
          var dst = File(dir, parsed.originalName)
          if (dst.path != child.path && (dst.exists() || FileInfo.isSymlink(dst.path))) {
            val base = dst.nameWithoutExtension
            val ext = dst.extension.let { if (it.isEmpty()) "" else ".$it" }
            var n = 1
            while (
              File(dir, "$base (restored $n)$ext").let {
                it.exists() || FileInfo.isSymlink(it.path)
              }
            ) n++
            dst = File(dir, "$base (restored $n)$ext")
          }
          if (dst.path != child.path && child.renameTo(dst)) dst else child
        } else {
          child
        }
      if (!childIsLink && actual.isDirectory && !FileInfo.isSymlink(actual.path)) {
        restoreChildrenOnDisk(actual, depth + 1)
      }
    }
  }

  /**
   * Deletes empty intermediate path-preservation directories up to [binRoot], stopping at
   * [binRoot], any symbolic link, or any directory whose own name is a `.trashed-*` folder.
   */
  private fun pruneEmptyParents(startParent: File?, binRoot: File) {
    val normRoot = FsPath.normalize(binRoot.path)
    var cur = startParent
    var steps = 0
    while (cur != null && steps++ <= FsPath.MAX_DEPTH) {
      val curNorm = FsPath.normalize(cur.path)
      if (curNorm == normRoot || !FsPath.isWithin(normRoot, curNorm)) break
      if (FileInfo.isSymlink(curNorm) || parseTrashedName(cur.name) != null) break
      val remaining = cur.list()
      if (remaining == null || remaining.isNotEmpty()) break
      if (!cur.delete()) break
      cur = cur.parentFile
    }
  }

  fun moveToTrash(paths: List<String>): List<Trashed> {
    if (FileInfo.isSymlink(root.path)) {
      throw IOException("Refusing to use symbolic link Trash folder")
    }
    val volumeRoot = FsPath.normalize(root.parentFile?.path ?: "/")
    val out = mutableListOf<Trashed>()
    for (p in paths) {
      if (p.contains('\u0000') || p.split('/').any { it == "." || it == ".." }) {
        throw IOException("Invalid path for Trash")
      }
      val src = File(FsPath.normalize(p))
      if (!FsPath.isSafeName(src.name)) throw IOException("Invalid name for Trash")
      val resolvedSrc = resolveLexicalDotSegments(src.path)
      if (isInTrash(resolvedSrc) || trashRoots().any { isWithinIgnoreCase(resolvedSrc, it.path) }) {
        throw IOException("Can't move the Trash into itself")
      }
      val srcIsLink = FileInfo.isSymlink(src.path)
      if (!src.exists() && !srcIsLink) {
        throw IOException("${src.name} no longer exists")
      }
      if (src.name.equals(".origin", ignoreCase = true)) {
        throw IOException("Can't move .origin to Trash; delete permanently instead")
      }
      if (!srcIsLink) {
        val bridgeTrashed = systemBridge?.trashFile(src.path)
        if (bridgeTrashed != null) {
          out += Trashed(src.path, bridgeTrashed)
          continue
        }
      }
      val relParentSegs =
        if (FsPath.isWithin(volumeRoot, src.path) && src.path != volumeRoot) {
          val rel = src.path.removePrefix(if (volumeRoot == "/") "" else volumeRoot).trim('/')
          rel.split('/').dropLast(1).filter { it.isNotEmpty() }
        } else {
          emptyList()
        }
      val dstParent = ensureSafeSubdir(root, relParentSegs)
      var expSec = ((clockMillis() + DEFAULT_RETENTION_MS) / 1000L).coerceAtLeast(1L)
      var attempts = 0
      var dst = File(dstParent, buildTrashedName(expSec, src.name))
      while (dst.exists() || FileInfo.isSymlink(dst.path)) {
        if (++attempts > 10_000) throw IOException("Couldn't create a Trash slot")
        expSec++
        dst = File(dstParent, buildTrashedName(expSec, src.name))
      }
      if (!src.renameTo(dst)) {
        if (FileInfo.isSymlink(src.path)) {
          pruneEmptyParents(dstParent, root)
          throw IOException("Can't copy symbolic link ${src.name} across volumes to Trash")
        }
        try {
          FileInfo.copyTree(src, dst)
        } catch (e: Exception) {
          FileInfo.deleteTree(dst)
          pruneEmptyParents(dstParent, root)
          throw IOException("Couldn't move ${src.name} to Trash: ${e.message}", e)
        }
        if (!FileInfo.deleteTree(src)) throw IOException("Couldn't delete ${src.name}")
      }
      if (!srcIsLink && dst.isDirectory && !FileInfo.isSymlink(dst.path)) {
        trashChildrenOnDisk(dst, expSec)
      }
      systemBridge?.onDirectFileTransfer(src.path, dst.path)
      out += Trashed(src.path, dst.path)
    }
    return out
  }

  fun list(): List<FileEntry> {
    runCatching { pruneExpired() }
    val entries = ArrayList<FileEntry>()
    collectStorageEntries(root, root, 0, entries)
    for (bin in trashRoots()) {
      collectLegacySlotEntries(bin, entries)
    }
    return entries
  }

  private fun collectStorageEntries(
    binRoot: File,
    dir: File,
    depth: Int,
    out: MutableList<FileEntry>,
  ) {
    if (
      depth > FsPath.MAX_DEPTH || !dir.exists() || FileInfo.isSymlink(dir.path) || !dir.isDirectory
    )
      return
    val children = dir.listFiles() ?: return
    for (child in children) {
      val parsed = parseTrashedName(child.name)
      if (parsed != null) {
        val isLink = FileInfo.isSymlink(child.path)
        val isDir = !isLink && child.isDirectory
        val origin = originalOf(child.path)
        out +=
          FileEntry(
            path = child.path,
            name = parsed.originalName,
            isDir = isDir,
            size = if (isDir || isLink) 0L else child.length(),
            modified = child.lastModified().takeIf { it > 0L } ?: dir.lastModified(),
            isHidden = false,
            subtitle = origin?.let { File(it).parent },
            isLink = isLink,
          )
      } else if (
        depth < FsPath.MAX_DEPTH &&
          FsPath.isSafeName(child.name) &&
          !FileInfo.isSymlink(child.path) &&
          child.isDirectory &&
          !File(child, ".origin").exists()
      ) {
        collectStorageEntries(binRoot, child, depth + 1, out)
      }
    }
  }

  private fun collectLegacySlotEntries(binRoot: File, out: MutableList<FileEntry>) {
    if (!binRoot.exists() || FileInfo.isSymlink(binRoot.path) || !binRoot.isDirectory) return
    val dirs =
      binRoot.listFiles { f ->
        f.isDirectory &&
          !FileInfo.isSymlink(f.path) &&
          parseTrashedName(f.name) == null &&
          File(f, ".origin").isFile
      } ?: return
    for (d in dirs) {
      val item =
        d.listFiles { f -> !f.name.equals(".origin", ignoreCase = true) }?.firstOrNull() ?: continue
      val isLink = FileInfo.isSymlink(item.path)
      val isDir = !isLink && item.isDirectory
      val origin = readLegacyOrigin(d)
      out +=
        FileEntry(
          path = item.path,
          name = item.name,
          isDir = isDir,
          size = if (isDir || isLink) 0L else item.length(),
          modified = d.lastModified(),
          isHidden = false,
          subtitle = origin?.let { File(it).parent },
          isLink = isLink,
        )
    }
  }

  /**
   * Deletes top-level trashed items whose 30-day retention window has elapsed; returns the count
   * removed.
   */
  fun pruneExpired(nowMillis: Long = clockMillis()): Int {
    val nowSec = nowMillis / 1000L
    var removed = 0

    fun walkAndPrune(binRoot: File, dir: File, depth: Int) {
      if (
        depth > FsPath.MAX_DEPTH ||
          !dir.exists() ||
          FileInfo.isSymlink(dir.path) ||
          !dir.isDirectory
      )
        return
      val children = dir.listFiles() ?: return
      for (child in children) {
        val parsed = parseTrashedName(child.name)
        if (parsed != null) {
          if (parsed.expiresEpochSec <= nowSec) {
            if (FileInfo.deleteTree(child)) {
              removed++
              systemBridge?.onPermanentDelete(child.path)
            }
          }
        } else if (
          depth < FsPath.MAX_DEPTH &&
            FsPath.isSafeName(child.name) &&
            !FileInfo.isSymlink(child.path) &&
            child.isDirectory &&
            !File(child, ".origin").exists()
        ) {
          walkAndPrune(binRoot, child, depth + 1)
          val rem = child.list()
          if (rem != null && rem.isEmpty()) {
            child.delete()
          }
        }
      }
    }

    walkAndPrune(root, root, 0)

    for (bin in trashRoots()) {
      if (!bin.exists() || FileInfo.isSymlink(bin.path) || !bin.isDirectory) continue
      val slotDirs =
        bin
          .listFiles { f ->
            f.isDirectory &&
              !FileInfo.isSymlink(f.path) &&
              parseTrashedName(f.name) == null &&
              File(f, ".origin").exists()
          }
          .orEmpty()
      for (slot in slotDirs) {
        val stampMs = slot.name.substringBefore('_').toLongOrNull() ?: slot.lastModified()
        if (stampMs > 0L && nowMillis - stampMs >= DEFAULT_RETENTION_MS) {
          if (FileInfo.deleteTree(slot)) removed++
        }
      }
      if (legacyRoot != null && bin.path == legacyRoot.path) {
        val rem = bin.list()
        if (rem != null && rem.isEmpty()) bin.delete()
      }
    }
    return removed
  }

  private fun validOriginForAllBins(raw: String): String? {
    val extraForbidden = trashRoots().map { it.path } + forbiddenRoots
    return validOrigin(raw, root.path, allowedRoots, extraForbidden)
  }

  /**
   * The recorded original location for a legacy `<slot>/.origin` entry, or null when missing or
   * invalid.
   */
  private fun readLegacyOrigin(slot: File): String? {
    val f = File(slot, ".origin")
    if (!f.isFile || FileInfo.isSymlink(f.path) || f.length() > 64 * 1024) return null
    val raw = runCatching { f.readText() }.getOrNull()?.trim() ?: return null
    return validOriginForAllBins(raw)
  }

  fun originalOf(trashedPath: String): String? {
    val loc = locateTopLevel(trashedPath) ?: return null
    if (!loc.file.exists() && !FileInfo.isSymlink(loc.file.path)) return null
    if (hasTrashInternalSymlink(loc.binRoot, loc.file)) return null
    return when (loc) {
      is TrashItemLocation.StorageTopLevel -> {
        val volumeRoot = loc.binRoot.parentFile?.path?.let(FsPath::normalize) ?: return null
        val relPath = (loc.relParentSegments + loc.parsed.originalName).joinToString("/")
        val rawOrigin = if (volumeRoot == "/") "/$relPath" else "$volumeRoot/$relPath"
        validOriginForAllBins(rawOrigin)
      }
      is TrashItemLocation.LegacySlotTopLevel -> readLegacyOrigin(loc.slotDir)
    }
  }

  private fun hasSymlinkAncestor(file: File): Boolean {
    var cur: File? = file
    val stopPaths = allowedRoots.map { FsPath.normalize(it).lowercase(Locale.ROOT) }.toSet()
    var steps = 0
    while (cur != null) {
      if (++steps > FsPath.MAX_DEPTH) return true
      if (FileInfo.isSymlink(cur.path)) return true
      if (FsPath.normalize(cur.path).lowercase(Locale.ROOT) in stopPaths) break
      cur = cur.parentFile
    }
    return false
  }

  /** Returns the restored path. */
  fun restore(trashedPath: String): String {
    val loc = locateTopLevel(trashedPath) ?: throw IOException("Not an item in the Trash")
    val src = loc.file
    if (hasTrashInternalSymlink(loc.binRoot, src)) {
      throw IOException("Refusing to restore through symbolic link in Trash")
    }
    if (FileInfo.isSymlink(src.path)) {
      throw IOException("Refusing to restore symbolic link from Trash")
    }
    if (!src.exists()) {
      throw IOException("Item no longer exists in the Trash")
    }
    val origin = originalOf(trashedPath) ?: throw IOException("Unknown original location")
    var dst = File(origin)
    val parent = dst.parentFile ?: throw IOException("Invalid original location")
    if (hasSymlinkAncestor(parent))
      throw IOException("Refusing to restore through symbolic link ancestor")
    parent.mkdirs()
    if (hasSymlinkAncestor(parent))
      throw IOException("Refusing to restore through symbolic link ancestor")
    val canonicalParent = runCatching {
      parent.canonicalPath
    }
      .getOrElse { throw IOException("Invalid destination folder", it) }
    val canonicalTrashRoots =
      trashRoots().map { runCatching { it.canonicalPath }.getOrDefault(it.path) }
    val canonicalAllowed = allowedRoots.map {
      runCatching { File(it).canonicalPath }.getOrDefault(it)
    }
    val canonicalForbidden =
      forbiddenRoots.map { runCatching { File(it).canonicalPath }.getOrDefault(it) } +
        canonicalTrashRoots
    if (
      validOrigin(
        "$canonicalParent/${dst.name}",
        canonicalTrashRoots.first(),
        canonicalAllowed,
        canonicalForbidden,
      ) == null
    ) {
      throw IOException("Destination outside allowed storage roots")
    }
    if (loc is TrashItemLocation.StorageTopLevel) {
      val bridgeRestored = systemBridge?.restoreFile(src.path, parent.path)
      if (bridgeRestored != null) {
        runCatching { pruneEmptyParents(src.parentFile, loc.binRoot) }
        return bridgeRestored
      }
    }
    if (dst.exists() || FileInfo.isSymlink(dst.path)) {
      val base = dst.nameWithoutExtension
      val ext = dst.extension.let { if (it.isEmpty()) "" else ".$it" }
      var n = 1
      while (
        File(dst.parentFile, "$base (restored $n)$ext").let {
          it.exists() || FileInfo.isSymlink(it.path)
        }
      ) n++
      dst = File(dst.parentFile, "$base (restored $n)$ext")
    }
    if (!src.renameTo(dst)) {
      try {
        FileInfo.copyTree(src, dst)
      } catch (e: Exception) {
        FileInfo.deleteTree(dst)
        throw IOException("Couldn't restore ${FsPath.name(src.path)}: ${e.message}", e)
      }
      FileInfo.deleteTree(src)
    }
    when (loc) {
      is TrashItemLocation.StorageTopLevel -> {
        if (dst.isDirectory && !FileInfo.isSymlink(dst.path)) {
          restoreChildrenOnDisk(dst)
        }
        pruneEmptyParents(src.parentFile, loc.binRoot)
        systemBridge?.onDirectFileTransfer(src.path, dst.path)
      }
      is TrashItemLocation.LegacySlotTopLevel -> {
        FileInfo.deleteTree(loc.slotDir)
      }
    }
    return dst.path
  }

  /** Deletes an item of the bin for good; paths outside the bin or through symlinks are refused. */
  fun deletePermanently(trashedPath: String) {
    if (
      FsPath.isZip(trashedPath) ||
        trashedPath.contains('\u0000') ||
        trashedPath.split('/').any { it == "." || it == ".." }
    ) {
      throw IOException("Not an item in the Trash")
    }
    val binRoot = matchedTrashRoot(trashedPath) ?: throw IOException("Not an item in the Trash")
    val normalizedFile = File(FsPath.normalize(trashedPath))
    if (hasTrashInternalSymlink(binRoot, normalizedFile)) {
      throw IOException("Refusing to delete through symbolic link in Trash")
    }
    val loc = locateTopLevel(trashedPath)
    when {
      loc is TrashItemLocation.StorageTopLevel -> {
        if (!FileInfo.deleteTree(loc.file))
          throw IOException("Couldn't delete ${loc.parsed.originalName}")
        pruneEmptyParents(loc.file.parentFile, loc.binRoot)
        systemBridge?.onPermanentDelete(loc.file.path)
      }
      loc is TrashItemLocation.LegacySlotTopLevel -> {
        if (!FileInfo.deleteTree(loc.slotDir)) throw IOException("Couldn't delete ${loc.file.name}")
        systemBridge?.onPermanentDelete(loc.file.path)
      }
      isNestedDirectoryChild(trashedPath) -> {
        if (!FileInfo.deleteTree(normalizedFile)) {
          throw IOException("Couldn't delete ${cleanTrashPrefix(normalizedFile.name)}")
        }
        systemBridge?.onPermanentDelete(normalizedFile.path)
      }
      else -> throw IOException("Not an item in the Trash")
    }
  }

  fun empty() {
    if (FileInfo.isSymlink(root.path)) throw IOException("Refusing to empty symbolic link Trash")
    // Removes links found in the bin, never what they point to.
    // Delete children inside `.trash-storage` individually first so emptying succeeds even when
    // Android 17's FUSE retains the top-level `.trash-storage` directory itself.
    for (bin in trashRoots()) {
      val wasSymlink = FileInfo.isSymlink(bin.path)
      if (!wasSymlink && bin.isDirectory) {
        bin.listFiles()?.forEach { child -> FileInfo.deleteTree(child) }
        runCatching { bin.delete() }
      } else if (bin.exists() || wasSymlink) {
        FileInfo.deleteTree(bin)
      }
      if (!wasSymlink) {
        systemBridge?.onEmptyTrash(bin.path)
      }
    }
  }

  companion object {
    const val TRASH_DIR_NAME = ".trash-storage"
    const val LEGACY_TRASH_DIR_NAME = ".Wayfinder-Trash"
    const val RETENTION_DAYS = 30
    const val DEFAULT_RETENTION_MS = RETENTION_DAYS * 24L * 3600_000L

    private val TRASHED_NAME_REGEX =
      Regex(
        """\A\.trashed-(\d+)-(?!\.\z|\.\.\z)([^\u0000/]+)\z""",
        setOf(RegexOption.IGNORE_CASE),
      )

    fun isTrashDirName(name: String): Boolean =
      name.equals(TRASH_DIR_NAME, ignoreCase = true) ||
        name.equals(LEGACY_TRASH_DIR_NAME, ignoreCase = true)

    fun parseTrashedName(name: String): ParsedTrashName? {
      val m = TRASHED_NAME_REGEX.matchEntire(name) ?: return null
      val sec = m.groupValues[1].toLongOrNull() ?: return null
      val orig = m.groupValues[2]
      if (!FsPath.isSafeName(orig)) return null
      return ParsedTrashName(sec, orig)
    }

    fun cleanTrashPrefix(name: String): String = parseTrashedName(name)?.originalName ?: name

    private fun scrubUnpairedSurrogates(s: String): String {
      if (s.none { it.isSurrogate() }) return s
      return buildString(s.length) {
        var i = 0
        while (i < s.length) {
          val ch = s[i]
          if (ch.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) {
            append(ch)
            append(s[i + 1])
            i += 2
          } else if (ch.isSurrogate()) {
            append('_')
            i++
          } else {
            append(ch)
            i++
          }
        }
      }
    }

    /**
     * Formats `.trashed-<expiresEpochSec>-<originalName>` within [FsPath.MAX_NAME_BYTES] UTF-8
     * bytes without splitting surrogate pairs while preserving any file extension.
     */
    fun buildTrashedName(expiresEpochSec: Long, originalName: String): String {
      val safeOrig =
        scrubUnpairedSurrogates(originalName).replace('/', '_').replace('\u0000', '_').let {
          if (it.isEmpty() || it == "." || it == "..") "_" else it
        }
      val prefix = ".trashed-${expiresEpochSec.coerceAtLeast(0L)}-"
      val full = prefix + safeOrig
      if (full.toByteArray(Charsets.UTF_8).size <= FsPath.MAX_NAME_BYTES) return full
      val ext =
        when {
          safeOrig.endsWith(".tar.gz", ignoreCase = true) && safeOrig.length > 7 ->
            safeOrig.substring(safeOrig.length - 7)
          else -> {
            val dot = safeOrig.lastIndexOf('.')
            if (dot > 0 && safeOrig.length - dot <= 32) safeOrig.substring(dot) else ""
          }
        }
      val stem =
        if (ext.isNotEmpty()) safeOrig.substring(0, safeOrig.length - ext.length) else safeOrig
      val budget =
        (FsPath.MAX_NAME_BYTES -
            prefix.toByteArray(Charsets.UTF_8).size -
            ext.toByteArray(Charsets.UTF_8).size)
          .coerceAtLeast(0)
      val sb = StringBuilder()
      var used = 0
      var i = 0
      while (i < stem.length) {
        val cp = stem.codePointAt(i)
        val cpBytes =
          when {
            cp <= 0x7F -> 1
            cp <= 0x7FF -> 2
            cp <= 0xFFFF -> 3
            else -> 4
          }
        if (used + cpBytes > budget) break
        sb.appendCodePoint(cp)
        used += cpBytes
        i += Character.charCount(cp)
      }
      val truncated =
        (sb.toString() + ext).let {
          if (it.isEmpty() || it == "." || it == "..") "_" else it
        }
      return prefix + truncated
    }

    private val FORBIDDEN_SYSTEM_ROOTS =
      listOf(
        "/data/data",
        "/data/user",
        "/data/user_de",
        "/data/system",
        "/data/misc",
        "/proc",
        "/sys",
        "/dev",
        "/system",
        "/vendor",
        "/apex",
        "/etc",
      )

    /**
     * Collapses `.` and `..` segments lexically on `/`-separated paths without following symlinks.
     */
    internal fun resolveLexicalDotSegments(path: String): String {
      if (path.isEmpty()) return ""
      val isAbsolute = path.startsWith("/")
      val stack = ArrayDeque<String>()
      for (seg in path.split('/')) {
        when {
          seg.isEmpty() || seg == "." -> Unit
          seg == ".." -> {
            if (stack.isNotEmpty() && stack.last() != "..") {
              stack.removeLast()
            } else if (!isAbsolute) {
              stack.addLast("..")
            }
          }
          else -> stack.addLast(seg)
        }
      }
      return if (isAbsolute) "/" + stack.joinToString("/") else stack.joinToString("/")
    }

    internal fun isWithinIgnoreCase(root: String, path: String): Boolean {
      if (root.isBlank() || path.isBlank()) return false
      if (root.equals(path, ignoreCase = true)) return true
      val a = FsPath.normalize(root)
      val n = FsPath.normalize(path)
      if (a.equals(n, ignoreCase = true)) return true
      if (a.endsWith("://")) return n.startsWith(a, ignoreCase = true)
      val aTrim = a.trimEnd('/')
      return aTrim.isEmpty() || n.startsWith("$aTrim/", ignoreCase = true)
    }

    internal fun isTrashSegmentPath(path: String): Boolean {
      if (path == FsPath.TRASH_ROOT) return true
      val outer = FsPath.zipSplit(path)?.first ?: path
      val resolved = resolveLexicalDotSegments(outer)
      return outer.split('/').any { isTrashDirName(it) } ||
        resolved.split('/').any { isTrashDirName(it) }
    }

    /**
     * Validates a restore destination path: a single-line absolute, normalised local path (no
     * `.`/`..` segments, no NUL) that is not inside [trashRoot], not inside app-private or system
     * directories, and (when [allowedRoots] is non-empty) strictly within one of [allowedRoots].
     * Returns null when it doesn't qualify.
     */
    fun validOrigin(
      raw: String,
      trashRoot: String,
      allowedRoots: List<String> = emptyList(),
      forbiddenRoots: List<String> = emptyList(),
    ): String? {
      if (raw.isEmpty() || raw.length > 4096 || !raw.startsWith("/")) return null
      if (raw.any { it == '\u0000' || it == '\n' || it == '\r' }) return null
      val segs = raw.split('/').filter { it.isNotEmpty() }
      if (segs.isEmpty() || segs.any { it == "." || it == ".." || isTrashDirName(it) }) return null
      val p = "/" + segs.joinToString("/")
      if (FsPath.isZip(p) || isWithinIgnoreCase(trashRoot, p) || isTrashSegmentPath(p)) return null
      if (DirectoryIndex.hasRestrictedAndroidAppSegment(p)) return null
      if (
        FORBIDDEN_SYSTEM_ROOTS.any {
          isWithinIgnoreCase(it, p) && !isWithinIgnoreCase(it, trashRoot)
        }
      )
        return null
      if (forbiddenRoots.any { isWithinIgnoreCase(it, p) }) return null
      if (
        allowedRoots.isNotEmpty() &&
          allowedRoots.none {
            isWithinIgnoreCase(it, p) && !FsPath.normalize(it).equals(p, ignoreCase = true)
          }
      )
        return null
      return p
    }
  }
}
