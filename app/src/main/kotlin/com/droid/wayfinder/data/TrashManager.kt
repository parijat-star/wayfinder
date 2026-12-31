// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.os.Build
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
 * Persisted monotonic/wall-clock anchor used on Android 11–16 to detect forward clock jumps that
 * happen while Wayfinder is closed or across device reboots before destructively auto-pruning
 * `.trash-storage`.
 */
data class TrashClockAnchor(
  val bootToken: String?,
  val minBootWallMs: Long,
  val verifiedWallMs: Long,
  val lastElapsedMs: Long,
  val suspectBoot: Boolean = false,
) {
  fun serialize(): String = buildString {
    append(bootToken?.replace("|", "_")?.replace("\n", "")?.replace("\r", "").orEmpty())
    append('|').append(minBootWallMs)
    append('|').append(verifiedWallMs)
    append('|').append(lastElapsedMs)
    append('|').append(if (suspectBoot) '1' else '0')
  }

  companion object {
    fun parse(raw: String?): TrashClockAnchor? {
      val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
      val parts = clean.split('|')
      if (parts.size != 5) return null
      val bootToken = parts[0].takeIf { it.isNotEmpty() }
      val minBootWall = parts[1].toLongOrNull() ?: return null
      val verifiedWall = parts[2].toLongOrNull() ?: return null
      val lastElapsed = parts[3].toLongOrNull() ?: return null
      val suspect =
        when (parts[4]) {
          "1" -> true
          "0" -> false
          else -> return null
        }
      return TrashClockAnchor(
        bootToken = bootToken,
        minBootWallMs = minBootWall,
        verifiedWallMs = verifiedWall,
        lastElapsedMs = lastElapsed,
        suspectBoot = suspect,
      )
    }
  }
}

interface TrashClockAnchorStore {
  fun read(): TrashClockAnchor?

  fun write(anchor: TrashClockAnchor)
}

/**
 * Recycle bin unified with Android's `.trash-storage` directory layout
 * (`<volumeRoot>/.trash-storage/<relParent>/.trashed-<expiresSec>-<name>`), supporting per-volume
 * `.trash-storage` across all mounted local storage volumes as well as read/restore/delete/prune
 * migration support for legacy `<volumeRoot>/.Wayfinder-Trash/<slot>/<name>` entries.
 *
 * The bin lives on case-insensitive Android shared storage, so its contents and path checks are
 * treated as untrusted and matched case-insensitively: restored origins must resolve to a safe
 * absolute local path outside every Trash bin and inside the allowed volume roots, permanent
 * deletion is strictly confined to the bins, symbolic links are never followed, and automatic
 * 30-day pruning defers `.trash-storage` expiry to `MediaProvider` on Android 17+ while guarding
 * against forward clock skew on Android 11–16.
 */
class TrashManager
@JvmOverloads
constructor(
  private val root: File,
  private val allowedRoots: List<String> = listOfNotNull(root.parentFile?.path),
  private val forbiddenRoots: List<String> = emptyList(),
  private val legacyRoot: File? = null,
  private val systemBridge: SystemTrashBridge? = null,
  private val clockMillis: () -> Long = System::currentTimeMillis,
  private val elapsedRealtimeMillis: (() -> Long)? = null,
  private val volumeRootsProvider: (() -> List<String>)? = null,
  private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
  private val bootTokenProvider: (() -> String?)? = null,
  private val clockAnchorStore: TrashClockAnchorStore? = null,
) {

  data class ParsedTrashName(val expiresEpochSec: Long, val originalName: String)

  private data class VolumeTrashBins(
    val volumeRoot: String,
    val storageBin: File,
    val legacyBin: File?,
  )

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

  private enum class ClockPruneCheck {
    Allow,
    UnanchoredStartup,
    ForwardSkew,
  }

  private val primaryVolumeRoot: String = FsPath.normalize(root.parentFile?.path ?: "/")

  @Volatile private var minObservedBootWallMs: Long = Long.MIN_VALUE

  private fun observeInMemoryForwardClockSkew(nowMillis: Long): Boolean {
    val elapsed = elapsedRealtimeMillis?.invoke() ?: return false
    if (elapsed < 0L) return false
    val currentBootWallEstimate = nowMillis - elapsed
    synchronized(this) {
      val prev = minObservedBootWallMs
      if (prev == Long.MIN_VALUE) {
        minObservedBootWallMs = currentBootWallEstimate
        return false
      }
      if (currentBootWallEstimate < prev) {
        minObservedBootWallMs = currentBootWallEstimate
        return false
      }
      return currentBootWallEstimate - prev > MAX_ALLOWED_FORWARD_CLOCK_SKEW_MS
    }
  }

  private fun observeClock(nowMillis: Long): ClockPruneCheck {
    val store =
      clockAnchorStore
        ?: return if (observeInMemoryForwardClockSkew(nowMillis)) ClockPruneCheck.ForwardSkew
        else ClockPruneCheck.Allow
    if (nowMillis < MIN_PLAUSIBLE_WALL_CLOCK_MS) return ClockPruneCheck.ForwardSkew
    val rawElapsed = elapsedRealtimeMillis?.invoke()
    val hasElapsed = rawElapsed != null && rawElapsed >= 0L
    val elapsed = rawElapsed?.coerceAtLeast(0L) ?: 0L
    val bootToken = bootTokenProvider?.invoke()?.trim()?.takeIf { it.isNotEmpty() }
    val bootWall = if (hasElapsed) nowMillis - elapsed else nowMillis

    synchronized(this) {
      val persisted = store.read()
      if (persisted == null) {
        store.write(
          TrashClockAnchor(
            bootToken = bootToken,
            minBootWallMs = bootWall,
            verifiedWallMs = nowMillis,
            lastElapsedMs = if (hasElapsed) elapsed else -1L,
            suspectBoot = false,
          ),
        )
        return ClockPruneCheck.UnanchoredStartup
      }

      val sameBoot =
        when {
          bootToken != null && persisted.bootToken != null -> bootToken == persisted.bootToken
          hasElapsed && persisted.lastElapsedMs >= 0L -> elapsed >= persisted.lastElapsedMs
          else -> false
        }

      if (sameBoot) {
        val deltaElapsed =
          if (hasElapsed && persisted.lastElapsedMs >= 0L) {
            (elapsed - persisted.lastElapsedMs).coerceAtLeast(0L)
          } else {
            0L
          }
        if (persisted.suspectBoot) {
          val nextVerified = persisted.verifiedWallMs + deltaElapsed
          return if (nowMillis <= nextVerified + MAX_ALLOWED_FORWARD_CLOCK_SKEW_MS) {
            store.write(
              TrashClockAnchor(
                bootToken = bootToken ?: persisted.bootToken,
                minBootWallMs = bootWall,
                verifiedWallMs = nowMillis,
                lastElapsedMs = if (hasElapsed) elapsed else -1L,
                suspectBoot = false,
              ),
            )
            ClockPruneCheck.Allow
          } else {
            store.write(
              persisted.copy(
                bootToken = bootToken ?: persisted.bootToken,
                verifiedWallMs = nextVerified,
                lastElapsedMs = if (hasElapsed) elapsed else persisted.lastElapsedMs,
                suspectBoot = true,
              ),
            )
            ClockPruneCheck.ForwardSkew
          }
        }

        if (hasElapsed) {
          if (bootWall < persisted.minBootWallMs) {
            store.write(
              TrashClockAnchor(
                bootToken = bootToken ?: persisted.bootToken,
                minBootWallMs = bootWall,
                verifiedWallMs = nowMillis,
                lastElapsedMs = elapsed,
                suspectBoot = false,
              ),
            )
            return ClockPruneCheck.Allow
          }
          if (bootWall - persisted.minBootWallMs > MAX_ALLOWED_FORWARD_CLOCK_SKEW_MS) {
            store.write(
              persisted.copy(
                bootToken = bootToken ?: persisted.bootToken,
                lastElapsedMs = maxOf(persisted.lastElapsedMs, elapsed),
              ),
            )
            return ClockPruneCheck.ForwardSkew
          }
          store.write(
            persisted.copy(
              bootToken = bootToken ?: persisted.bootToken,
              verifiedWallMs = maxOf(persisted.verifiedWallMs, nowMillis),
              lastElapsedMs = elapsed,
            ),
          )
          return ClockPruneCheck.Allow
        }

        if (nowMillis - persisted.verifiedWallMs > MAX_ALLOWED_FORWARD_CLOCK_SKEW_MS) {
          return ClockPruneCheck.ForwardSkew
        }
        store.write(
          persisted.copy(
            bootToken = bootToken ?: persisted.bootToken,
            minBootWallMs = nowMillis,
            verifiedWallMs = maxOf(persisted.verifiedWallMs, nowMillis),
          ),
        )
        return ClockPruneCheck.Allow
      }

      // Device rebooted since last persisted anchor: check boot wall-clock timestamp against last
      // verified wall clock.
      val rebootGapMs = bootWall - persisted.verifiedWallMs
      if (rebootGapMs <= MAX_ALLOWED_FORWARD_CLOCK_SKEW_MS) {
        store.write(
          TrashClockAnchor(
            bootToken = bootToken,
            minBootWallMs = bootWall,
            verifiedWallMs = nowMillis,
            lastElapsedMs = if (hasElapsed) elapsed else -1L,
            suspectBoot = false,
          ),
        )
        return ClockPruneCheck.Allow
      }

      val nextVerified = persisted.verifiedWallMs + (if (hasElapsed) elapsed else 0L)
      return if (nowMillis <= nextVerified + MAX_ALLOWED_FORWARD_CLOCK_SKEW_MS) {
        store.write(
          TrashClockAnchor(
            bootToken = bootToken,
            minBootWallMs = bootWall,
            verifiedWallMs = nowMillis,
            lastElapsedMs = if (hasElapsed) elapsed else -1L,
            suspectBoot = false,
          ),
        )
        ClockPruneCheck.Allow
      } else {
        store.write(
          TrashClockAnchor(
            bootToken = bootToken,
            minBootWallMs = bootWall,
            verifiedWallMs = nextVerified,
            lastElapsedMs = if (hasElapsed) elapsed else -1L,
            suspectBoot = true,
          ),
        )
        ClockPruneCheck.ForwardSkew
      }
    }
  }

  private fun activeVolumes(): List<VolumeTrashBins> {
    val primaryLegacy = legacyRoot?.takeIf {
      !FsPath.normalize(it.path).equals(FsPath.normalize(root.path), ignoreCase = true)
    }
    val out = ArrayList<VolumeTrashBins>(4)
    val seenLower = HashSet<String>(4)
    seenLower += primaryVolumeRoot.lowercase(Locale.ROOT)
    out +=
      VolumeTrashBins(
        volumeRoot = primaryVolumeRoot,
        storageBin = root,
        legacyBin = primaryLegacy,
      )
    val candidateExtras =
      volumeRootsProvider?.invoke().orEmpty().map { FsPath.normalize(it) }.sortedBy { it.length }
    for (normVol in candidateExtras) {
      if (!normVol.startsWith("/") || normVol == "/") continue
      if (normVol.split('/').any { it == "." || it == ".." || isTrashDirName(it) }) continue
      if (
        FORBIDDEN_SYSTEM_ROOTS.any {
          isWithinIgnoreCase(it, normVol) && !isWithinIgnoreCase(it, primaryVolumeRoot)
        }
      ) {
        continue
      }
      if (forbiddenRoots.any { isWithinIgnoreCase(it, normVol) }) continue
      if (!seenLower.add(normVol.lowercase(Locale.ROOT))) continue
      // Ignore subdirectories strictly nested inside primary storage or an already-registered outer
      // volume root
      // (e.g. `<primary>/LinuxFiles` fallback), preventing split `.trash-storage` bins inside the
      // same volume.
      if (out.any { existing -> isWithinIgnoreCase(existing.volumeRoot, normVol) }) continue
      out +=
        VolumeTrashBins(
          volumeRoot = normVol,
          storageBin = File(normVol, TRASH_DIR_NAME),
          legacyBin = File(normVol, LEGACY_TRASH_DIR_NAME),
        )
    }
    return out
  }

  private fun storageTrashRoots(): List<File> = activeVolumes().map { it.storageBin }

  private fun allTrashRoots(): List<File> {
    val out = ArrayList<File>(6)
    val seenLower = HashSet<String>(6)
    for (v in activeVolumes()) {
      val storageNorm = FsPath.normalize(v.storageBin.path).lowercase(Locale.ROOT)
      if (seenLower.add(storageNorm)) out += v.storageBin
      v.legacyBin?.let { leg ->
        val legNorm = FsPath.normalize(leg.path).lowercase(Locale.ROOT)
        if (seenLower.add(legNorm)) out += leg
      }
    }
    return out
  }

  private fun effectiveAllowedRoots(): List<String> {
    if (volumeRootsProvider == null) return allowedRoots
    val out = ArrayList<String>(allowedRoots.size + 4)
    val seenLower = HashSet<String>(allowedRoots.size + 4)
    for (r in allowedRoots) {
      val n = FsPath.normalize(r)
      if (seenLower.add(n.lowercase(Locale.ROOT))) out += n
    }
    for (v in activeVolumes()) {
      if (seenLower.add(v.volumeRoot.lowercase(Locale.ROOT))) out += v.volumeRoot
    }
    return out
  }

  private fun matchedTrashRoot(path: String): File? {
    val outer = FsPath.zipSplit(path)?.first ?: path
    if (outer.split('/').any { it == "." || it == ".." }) return null
    return allTrashRoots().firstOrNull { isWithinIgnoreCase(it.path, outer) }
  }

  fun isInTrash(path: String): Boolean {
    if (path == FsPath.TRASH_ROOT) return true
    val outer = FsPath.zipSplit(path)?.first ?: path
    val resolved = resolveLexicalDotSegments(outer)
    return allTrashRoots().any { isWithinIgnoreCase(it.path, resolved) } ||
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
    val rel = relativeSegmentsIgnoreCase(binRoot.path, path) ?: return false
    if (rel.isEmpty() || !rel.all { FsPath.isSafeName(it) }) return false
    val firstTrashedIdx = rel.indexOfFirst { parseTrashedName(it) != null }
    if (firstTrashedIdx >= 0) {
      return firstTrashedIdx < rel.lastIndex
    }
    // Legacy `<binRoot>/<slot>/<dir>/<child>` layout (requires `.origin` marker in `<slot>`).
    val slotOrigin = File(resolveActualSubpath(binRoot, listOf(rel[0])), ".origin")
    return rel.size >= 3 && slotOrigin.isFile && !FileInfo.isSymlink(slotOrigin.path)
  }

  /**
   * Resolves [relSegments] underneath [binRoot] using the canonical binRoot directory on disk so
   * case-variant caller paths (`/storage/emulated/0/.TRASH-STORAGE/...`) normalize back to
   * [binRoot].
   */
  private fun resolveActualSubpath(binRoot: File, relSegments: List<String>): File {
    var cur = binRoot
    for (seg in relSegments) {
      cur = File(cur, seg)
    }
    return cur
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
    val rel = relativeSegmentsIgnoreCase(normRoot, path) ?: return null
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
    val rel = relativeSegmentsIgnoreCase(binRoot.path, trashedPath) ?: return null
    if (rel.isEmpty() || !rel.all { FsPath.isSafeName(it) }) return null
    val firstTrashedIdx = rel.indexOfFirst { parseTrashedName(it) != null }
    if (firstTrashedIdx >= 0) {
      if (firstTrashedIdx != rel.lastIndex) return null
      val parsed = parseTrashedName(rel.last()) ?: return null
      return TrashItemLocation.StorageTopLevel(
        binRoot = binRoot,
        relParentSegments = rel.dropLast(1),
        parsed = parsed,
        file = resolveActualSubpath(binRoot, rel),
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
      if (curNorm.equals(normRoot, ignoreCase = true)) break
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

  private fun resolveRestoredDestination(
    parentDir: File,
    originalName: String,
    skipIfSamePath: String? = null,
  ): File {
    var dst = File(parentDir, originalName)
    if (dst.path == skipIfSamePath || (!dst.exists() && !FileInfo.isSymlink(dst.path))) {
      return dst
    }
    var n = 1
    while (n <= 10_000) {
      val candidate = File(parentDir, buildRestoredCollisionName(originalName, n))
      if (
        candidate.path == skipIfSamePath ||
          (!candidate.exists() && !FileInfo.isSymlink(candidate.path))
      ) {
        return candidate
      }
      n++
    }
    throw IOException("Couldn't find a free restore name for $originalName")
  }

  private fun restoreChildrenOnDisk(dir: File, depth: Int = 0) {
    if (depth >= FsPath.MAX_DEPTH || FileInfo.isSymlink(dir.path)) return
    val children = dir.listFiles() ?: return
    for (child in children) {
      val childIsLink = FileInfo.isSymlink(child.path)
      val parsed = parseTrashedName(child.name)
      val actual =
        if (parsed != null) {
          val dst =
            resolveRestoredDestination(dir, parsed.originalName, skipIfSamePath = child.path)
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
      if (curNorm.equals(normRoot, ignoreCase = true) || !isWithinIgnoreCase(normRoot, curNorm))
        break
      if (FileInfo.isSymlink(curNorm) || parseTrashedName(cur.name) != null) break
      val remaining = cur.list()
      if (remaining == null || remaining.isNotEmpty()) break
      if (!cur.delete()) break
      cur = cur.parentFile
    }
  }

  fun moveToTrash(paths: List<String>): List<Trashed> {
    val nowMs = clockMillis()
    observeClock(nowMs)
    val volumes = activeVolumes()
    val bins = allTrashRoots()
    val out = mutableListOf<Trashed>()
    for (p in paths) {
      if (p.contains('\u0000') || p.split('/').any { it == "." || it == ".." }) {
        throw IOException("Invalid path for Trash")
      }
      val src = File(FsPath.normalize(p))
      if (src.path.split('/').any { it == "." || it == ".." }) {
        throw IOException("Invalid path for Trash")
      }
      if (!FsPath.isSafeName(src.name)) throw IOException("Invalid name for Trash")
      val resolvedSrc = resolveLexicalDotSegments(src.path)
      if (isInTrash(resolvedSrc) || bins.any { isWithinIgnoreCase(resolvedSrc, it.path) }) {
        throw IOException("Can't move the Trash into itself")
      }
      val srcIsLink = FileInfo.isSymlink(src.path)
      if (!src.exists() && !srcIsLink) {
        throw IOException("${src.name} no longer exists")
      }
      if (src.name.equals(".origin", ignoreCase = true)) {
        throw IOException("Can't move .origin to Trash; delete permanently instead")
      }
      val matchedVolume =
        volumes
          .filter {
            isWithinIgnoreCase(it.volumeRoot, src.path) &&
              !src.path.equals(it.volumeRoot, ignoreCase = true)
          }
          .maxByOrNull { it.volumeRoot.length }
          ?: throw IOException("Can't move ${src.name} to Trash: unsupported storage volume")
      val targetBin = matchedVolume.storageBin
      if (FileInfo.isSymlink(targetBin.path)) {
        throw IOException("Refusing to use symbolic link Trash folder")
      }
      if (srcIsLink) {
        if (sdkIntProvider() >= 37) {
          throw IOException(
            "Symbolic links can't be moved to Trash on Android 17+; delete permanently instead",
          )
        }
      } else {
        val bridgeTrashed = systemBridge?.trashFile(src.path)
        if (bridgeTrashed != null) {
          out += Trashed(src.path, bridgeTrashed)
          continue
        }
      }
      val relSegs =
        relativeSegmentsIgnoreCase(matchedVolume.volumeRoot, src.path)?.dropLast(1).orEmpty()
      val dstParent = ensureSafeSubdir(targetBin, relSegs)
      var expSec = ((nowMs + DEFAULT_RETENTION_MS) / 1000L).coerceAtLeast(1L)
      var attempts = 0
      var dst = File(dstParent, buildTrashedName(expSec, src.name))
      while (dst.exists() || FileInfo.isSymlink(dst.path)) {
        if (++attempts > 10_000) throw IOException("Couldn't create a Trash slot")
        expSec++
        dst = File(dstParent, buildTrashedName(expSec, src.name))
      }
      if (!src.renameTo(dst)) {
        if (srcIsLink) {
          pruneEmptyParents(dstParent, targetBin)
          throw IOException("Symbolic links can't be moved to Trash; delete permanently instead")
        }
        try {
          FileInfo.copyTree(src, dst)
        } catch (e: Exception) {
          FileInfo.deleteTree(dst)
          pruneEmptyParents(dstParent, targetBin)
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

  /**
   * Lists all top-level items across every mounted volume's `.trash-storage` and legacy
   * `.Wayfinder-Trash` without mutating disk state.
   */
  fun list(): List<FileEntry> {
    val entries = ArrayList<FileEntry>()
    for (storageBin in storageTrashRoots()) {
      collectStorageEntries(storageBin, storageBin, 0, entries)
    }
    for (bin in allTrashRoots()) {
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
   *
   * On Android 17+ (`SDK_INT >= 37`), `MediaProvider` owns `.trash-storage` retention, so Wayfinder
   * only prunes legacy `.Wayfinder-Trash` slots. On Android 11–16, forward clock-skew and
   * uninitialized-RTC guards prevent accidental bulk deletion of `.trash-storage` on date jumps.
   */
  fun pruneExpired(nowMillis: Long = clockMillis()): Int {
    if (nowMillis < MIN_PLAUSIBLE_WALL_CLOCK_MS) return 0
    val clockCheck = observeClock(nowMillis)
    if (clockCheck == ClockPruneCheck.ForwardSkew) return 0
    val sdkInt = sdkIntProvider()
    if (sdkInt < 37 && clockCheck != ClockPruneCheck.Allow) return 0

    val nowSec = nowMillis / 1000L
    val minPlausibleExpiresSec = MIN_PLAUSIBLE_WALL_CLOCK_MS / 1000L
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
          val plausibleExpiry = parsed.expiresEpochSec >= minPlausibleExpiresSec
          if (plausibleExpiry && parsed.expiresEpochSec <= nowSec) {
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

    if (sdkInt < 37) {
      for (storageBin in storageTrashRoots()) {
        walkAndPrune(storageBin, storageBin, 0)
      }
    }

    for (bin in allTrashRoots()) {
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
        if (
          stampMs >= MIN_PLAUSIBLE_WALL_CLOCK_MS &&
            stampMs <= nowMillis &&
            nowMillis - stampMs >= DEFAULT_RETENTION_MS
        ) {
          if (FileInfo.deleteTree(slot)) removed++
        }
      }
      if (
        bin.name.equals(LEGACY_TRASH_DIR_NAME, ignoreCase = true) &&
          !bin.path.equals(root.path, ignoreCase = true)
      ) {
        val rem = bin.list()
        if (rem != null && rem.isEmpty()) bin.delete()
      }
    }
    return removed
  }

  private fun validOriginForAllBins(raw: String): String? {
    val bins = allTrashRoots().map { it.path }
    val extraForbidden = bins + forbiddenRoots
    return validOrigin(raw, root.path, effectiveAllowedRoots(), extraForbidden)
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
    val stopPathsLower =
      effectiveAllowedRoots().map { FsPath.normalize(it).lowercase(Locale.ROOT) }.toSet()
    var steps = 0
    while (cur != null) {
      if (++steps > FsPath.MAX_DEPTH) return true
      if (FileInfo.isSymlink(cur.path)) return true
      if (FsPath.normalize(cur.path).lowercase(Locale.ROOT) in stopPathsLower) break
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
      allTrashRoots().map { runCatching { it.canonicalPath }.getOrDefault(it.path) }
    val canonicalAllowed =
      effectiveAllowedRoots().map { runCatching { File(it).canonicalPath }.getOrDefault(it) }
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
    dst = resolveRestoredDestination(dst.parentFile ?: parent, dst.name)
    if (!src.renameTo(dst)) {
      try {
        FileInfo.copyTree(src, dst)
      } catch (e: Exception) {
        FileInfo.deleteTree(dst)
        throw IOException("Couldn't restore ${FsPath.name(src.path)}: ${e.message}", e)
      }
      if (!FileInfo.deleteTree(src)) {
        throw IOException("Couldn't remove ${FsPath.name(src.path)} from Trash after restore")
      }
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
    val relSegs =
      relativeSegmentsIgnoreCase(binRoot.path, trashedPath)
        ?: throw IOException("Not an item in the Trash")
    val normalizedFile = resolveActualSubpath(binRoot, relSegs)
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

  /**
   * Empties every volume's `.trash-storage` and legacy `.Wayfinder-Trash` bin.
   *
   * Tracks deletion outcomes per entry so `MediaStore` rows are only cleared for items actually
   * deleted from disk, and throws an [IOException] if any item could not be removed.
   */
  fun empty() {
    val failedItems = mutableListOf<String>()

    fun emptyDirectoryNode(node: File, depth: Int): Boolean {
      if (depth > FsPath.MAX_DEPTH) {
        failedItems += cleanTrashPrefix(node.name)
        return false
      }
      val isLink = FileInfo.isSymlink(node.path)
      val isTrashedEntry = parseTrashedName(node.name) != null
      val isLegacySlot =
        !isLink && node.isDirectory && !isTrashedEntry && File(node, ".origin").exists()
      if (isLink || !node.isDirectory || isTrashedEntry || isLegacySlot) {
        val deleted = FileInfo.deleteTree(node)
        if (deleted) {
          if (!isLink) {
            systemBridge?.onPermanentDelete(node.path)
          }
        } else {
          failedItems += cleanTrashPrefix(node.name)
        }
        return deleted
      }
      val children = node.listFiles()
      if (children == null) {
        failedItems += node.name
        return false
      }
      var allChildrenDeleted = true
      for (child in children) {
        if (!emptyDirectoryNode(child, depth + 1)) {
          allChildrenDeleted = false
        }
      }
      if (allChildrenDeleted) {
        if (!node.delete() && node.exists()) {
          allChildrenDeleted = false
          failedItems += node.name
        }
      }
      return allChildrenDeleted
    }

    for (bin in allTrashRoots()) {
      if (FileInfo.isSymlink(bin.path)) {
        throw IOException("Refusing to empty symbolic link Trash")
      }
      if (!bin.exists()) continue
      if (bin.isDirectory) {
        val children = bin.listFiles()
        if (children == null) {
          failedItems += bin.name
          continue
        }
        var binAllDeleted = true
        for (child in children) {
          if (!emptyDirectoryNode(child, 0)) {
            binAllDeleted = false
          }
        }
        if (binAllDeleted) {
          val remaining = bin.list()
          if (remaining == null) {
            binAllDeleted = false
            failedItems += bin.name
          } else if (remaining.isNotEmpty()) {
            binAllDeleted = false
            remaining.forEach { failedItems += cleanTrashPrefix(it) }
          } else {
            // Top-level `.trash-storage` itself may be retained by Android 17 FUSE; ignore rmdir
            // failure on empty root.
            runCatching { bin.delete() }
            systemBridge?.onEmptyTrash(bin.path)
          }
        }
      } else if (bin.exists()) {
        if (!FileInfo.deleteTree(bin)) {
          failedItems += bin.name
        } else {
          systemBridge?.onEmptyTrash(bin.path)
        }
      }
    }
    if (failedItems.isNotEmpty()) {
      val first = failedItems.first()
      val message =
        if (failedItems.size == 1) {
          "Couldn't delete $first from Trash"
        } else {
          "Couldn't delete ${failedItems.size} items from Trash (including $first)"
        }
      throw IOException(message)
    }
  }

  companion object {
    const val TRASH_DIR_NAME = ".trash-storage"
    const val LEGACY_TRASH_DIR_NAME = ".Wayfinder-Trash"
    const val RETENTION_DAYS = 30
    const val DEFAULT_RETENTION_MS = RETENTION_DAYS * 24L * 3600_000L
    /** Floor (`2024-01-01T00:00:00Z`) below which the device RTC is treated as uninitialized. */
    internal const val MIN_PLAUSIBLE_WALL_CLOCK_MS = 1_704_067_200_000L
    /**
     * Maximum forward wall-clock jump relative to monotonic `elapsedRealtime` before auto-pruning
     * is suppressed.
     */
    internal const val MAX_ALLOWED_FORWARD_CLOCK_SKEW_MS = 6L * 3600_000L

    private val TRASHED_NAME_REGEX =
      Regex(
        """\A\.trashed-(\d+)-(?!\.\z|\.\.\z)([^\u0000/]+)\z""",
        setOf(RegexOption.IGNORE_CASE),
      )

    fun isTrashDirName(name: String): Boolean =
      name.equals(TRASH_DIR_NAME, ignoreCase = true) ||
        name.equals(LEGACY_TRASH_DIR_NAME, ignoreCase = true)

    /**
     * Case-insensitive path containment check matching Android's case-insensitive FUSE / FAT /
     * exFAT shared storage.
     */
    fun isWithinIgnoreCase(root: String, candidate: String): Boolean {
      if (root.isBlank() || candidate.isBlank()) return false
      if (root.equals(candidate, ignoreCase = true)) return true
      val normRoot = FsPath.normalize(root)
      val normCand = FsPath.normalize(candidate)
      if (normRoot.equals(normCand, ignoreCase = true)) return true
      if (normRoot.endsWith("://")) return normCand.startsWith(normRoot, ignoreCase = true)
      if (!normRoot.startsWith("/") || !normCand.startsWith("/")) return false
      if (normRoot == "/") return true
      return normCand.length > normRoot.length &&
        normCand[normRoot.length] == '/' &&
        normCand.regionMatches(0, normRoot, 0, normRoot.length, ignoreCase = true)
    }

    internal fun relativeSegmentsIgnoreCase(root: String, candidate: String): List<String>? {
      val normRoot = FsPath.normalize(root)
      val normCand = FsPath.normalize(candidate)
      if (!isWithinIgnoreCase(normRoot, normCand)) return null
      if (normCand.equals(normRoot, ignoreCase = true)) return emptyList()
      val sub =
        if (normRoot == "/") normCand.substring(1) else normCand.substring(normRoot.length + 1)
      return sub.split('/').filter { it.isNotEmpty() }
    }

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

    private fun splitNameAndExtension(safeName: String): Pair<String, String> {
      if (safeName.endsWith(".tar.gz", ignoreCase = true) && safeName.length > 7) {
        val stemCandidate = safeName.substring(0, safeName.length - 7)
        if (stemCandidate != ".") {
          return stemCandidate to safeName.substring(safeName.length - 7)
        }
      }
      val dot = safeName.lastIndexOf('.')
      return if (dot > 0 && safeName.length - dot <= 32) {
        safeName.substring(0, dot) to safeName.substring(dot)
      } else {
        safeName to ""
      }
    }

    private fun truncateUtf8CodePoints(s: String, maxBytes: Int): String {
      if (maxBytes <= 0 || s.isEmpty()) return ""
      if (s.toByteArray(Charsets.UTF_8).size <= maxBytes) return s
      val sb = StringBuilder()
      var used = 0
      var i = 0
      while (i < s.length) {
        val cp = s.codePointAt(i)
        val cpBytes =
          when {
            cp <= 0x7F -> 1
            cp <= 0x7FF -> 2
            cp <= 0xFFFF -> 3
            else -> 4
          }
        if (used + cpBytes > maxBytes) break
        sb.appendCodePoint(cp)
        used += cpBytes
        i += Character.charCount(cp)
      }
      return sb.toString()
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
      val (stem, ext) = splitNameAndExtension(safeOrig)
      val budget =
        (FsPath.MAX_NAME_BYTES -
            prefix.toByteArray(Charsets.UTF_8).size -
            ext.toByteArray(Charsets.UTF_8).size)
          .coerceAtLeast(0)
      val truncated =
        (truncateUtf8CodePoints(stem, budget) + ext).let {
          if (it.isEmpty() || it == "." || it == "..") "_" else it
        }
      return prefix + truncated
    }

    /**
     * Formats `<stem> (restored <attempt>)<ext>` safely for dotfiles (e.g. `.bashrc` -> `.bashrc
     * (restored 1)`) and caps the UTF-8 byte length to [FsPath.MAX_NAME_BYTES] without splitting
     * surrogate pairs.
     */
    fun buildRestoredCollisionName(originalName: String, attempt: Int): String {
      val safeOrig =
        scrubUnpairedSurrogates(originalName).replace('/', '_').replace('\u0000', '_').let {
          if (it.isEmpty() || it == "." || it == "..") "_" else it
        }
      val suffix = " (restored ${attempt.coerceAtLeast(1)})"
      val (stem, ext) = splitNameAndExtension(safeOrig)
      val candidate = stem + suffix + ext
      if (candidate.toByteArray(Charsets.UTF_8).size <= FsPath.MAX_NAME_BYTES) return candidate
      val budget =
        (FsPath.MAX_NAME_BYTES -
            suffix.toByteArray(Charsets.UTF_8).size -
            ext.toByteArray(Charsets.UTF_8).size)
          .coerceAtLeast(0)
      val truncatedStem = truncateUtf8CodePoints(stem, budget)
      val result = (truncatedStem + suffix).trimStart() + ext
      return if (result.isEmpty() || result == "." || result == "..") "_$suffix" else result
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
