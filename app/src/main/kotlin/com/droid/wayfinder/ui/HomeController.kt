// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.os.StatFs
import com.droid.wayfinder.data.DirectoryIndex
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.GooglebookEcosystem
import com.droid.wayfinder.data.HomeDashboard
import com.droid.wayfinder.data.HomeFolderShortcut
import com.droid.wayfinder.data.HomeFolderSummary
import com.droid.wayfinder.data.HomeStorageQuota
import com.droid.wayfinder.data.TrashManager
import com.droid.wayfinder.data.saturatingAddBytes
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Immutable background-computed metadata snapshot for [HomeView] folder, file, collection, and
 * storage cards.
 */
data class HomeSnapshot(
  val quickFolders: List<HomeFolderShortcut> = emptyList(),
  val pinnedFolders: List<String> = emptyList(),
  val pinnedFiles: List<String> = emptyList(),
  val pinnedFileSizes: Map<String, Long> = emptyMap(),
  val folderSummaries: Map<String, HomeFolderSummary> = emptyMap(),
  val storageQuotas: Map<String, HomeStorageQuota> = emptyMap(),
  val trashItemCount: Int = 0,
  val loaded: Boolean = false,
)

/**
 * Off-main-thread metadata loader for Wayfinder's Home page (`home://`).
 *
 * Seeds canonical quick-folder paths lexically on construction (zero main-thread disk I/O) and
 * resolves directory existence, bounded item/size summaries, and [StatFs] volume capacities on
 * [ioDispatcher] with `NOFOLLOW_LINKS` symlink and private-directory confinement checks.
 */
class HomeController(
  primaryRoot: String,
  private val scope: CoroutineScope,
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  private val isTrashPath: (String) -> Boolean = { false },
  private val trashItemCountProvider: (suspend () -> Int)? = null,
) {
  companion object {
    internal const val MAX_SUMMARY_ENTRIES = 2_000
    internal const val MAX_SUMMARY_INSPECTED = 4_000
    private const val MAX_TRASH_SLOT_CHILDREN = 32

    internal enum class LocalPathKind {
      Directory,
      RegularFile,
      Invalid,
    }

    internal data class LocalPathInspection(
      val kind: LocalPathKind,
      val sizeBytes: Long = 0L,
    )

    /**
     * Verifies that [candidatePath] is a real, non-symlink local directory or regular file confined
     * within [allowedRoots] (with every ancestor from the matching root also verified
     * `NOFOLLOW_LINKS`), and strictly outside [privateDirs], [trashDir], system prefixes, and
     * `Android/data` / `Android/obb`.
     */
    internal fun inspectSafeLocalPathNoFollow(
      candidatePath: String,
      allowedRoots: Collection<String>,
      privateDirs: Collection<String> = emptyList(),
      trashDir: String? = null,
      isTrashPath: (String) -> Boolean = { false },
    ): LocalPathInspection {
      if (candidatePath.isBlank()) return LocalPathInspection(LocalPathKind.Invalid)
      if (candidatePath.any { it == '\u0000' || it < ' ' || it == '\u007f' })
        return LocalPathInspection(LocalPathKind.Invalid)
      if (!FsPath.isLocalFile(candidatePath)) return LocalPathInspection(LocalPathKind.Invalid)
      val rawSegs = candidatePath.split('/')
      if (rawSegs.any { it == "." || it == ".." || HomeDashboard.isTrashDirSegment(it) })
        return LocalPathInspection(LocalPathKind.Invalid)

      val norm = FsPath.normalize(candidatePath)
      if (!FsPath.isLocalFile(norm) || norm == "/")
        return LocalPathInspection(LocalPathKind.Invalid)
      if (DirectoryIndex.FORBIDDEN_LOCAL_PREFIXES.any { TrashManager.isWithinIgnoreCase(it, norm) })
        return LocalPathInspection(LocalPathKind.Invalid)
      if (DirectoryIndex.hasRestrictedAndroidAppSegment(norm))
        return LocalPathInspection(LocalPathKind.Invalid)
      if (trashDir != null && TrashManager.isWithinIgnoreCase(trashDir, norm))
        return LocalPathInspection(LocalPathKind.Invalid)
      if (runCatching { isTrashPath(norm) }.getOrDefault(false))
        return LocalPathInspection(LocalPathKind.Invalid)
      if (privateDirs.any { it.isNotBlank() && TrashManager.isWithinIgnoreCase(it, norm) })
        return LocalPathInspection(LocalPathKind.Invalid)

      val matchingRoot =
        allowedRoots
          .asSequence()
          .map { FsPath.normalize(it) }
          .filter { FsPath.isLocalFile(it) && it != "/" && FsPath.isWithin(it, norm) }
          .maxByOrNull { it.length } ?: return LocalPathInspection(LocalPathKind.Invalid)

      return runCatching {
          val rootNio = Paths.get(matchingRoot)
          if (
            Files.isSymbolicLink(rootNio) || !Files.isDirectory(rootNio, LinkOption.NOFOLLOW_LINKS)
          ) {
            return@runCatching LocalPathInspection(LocalPathKind.Invalid)
          }
          if (norm == matchingRoot) return@runCatching LocalPathInspection(LocalPathKind.Directory)
          val rel = norm.removePrefix(matchingRoot).trim('/').split('/').filter { it.isNotEmpty() }
          if (rel.isEmpty() || rel.size > FsPath.MAX_DEPTH)
            return@runCatching LocalPathInspection(LocalPathKind.Invalid)
          var cur = rootNio
          for (i in rel.indices) {
            val seg = rel[i]
            if (!FsPath.isSafeName(seg))
              return@runCatching LocalPathInspection(LocalPathKind.Invalid)
            cur = cur.resolve(seg)
            if (Files.isSymbolicLink(cur))
              return@runCatching LocalPathInspection(LocalPathKind.Invalid)
            val isLeaf = i == rel.lastIndex
            if (!isLeaf) {
              if (!Files.isDirectory(cur, LinkOption.NOFOLLOW_LINKS)) {
                return@runCatching LocalPathInspection(LocalPathKind.Invalid)
              }
            } else {
              val attrs =
                Files.readAttributes(
                  cur,
                  BasicFileAttributes::class.java,
                  LinkOption.NOFOLLOW_LINKS,
                )
              return@runCatching when {
                attrs.isSymbolicLink -> LocalPathInspection(LocalPathKind.Invalid)
                attrs.isDirectory -> LocalPathInspection(LocalPathKind.Directory)
                attrs.isRegularFile ->
                  LocalPathInspection(LocalPathKind.RegularFile, attrs.size().coerceAtLeast(0L))
                else -> LocalPathInspection(LocalPathKind.Invalid)
              }
            }
          }
          LocalPathInspection(LocalPathKind.Invalid)
        }
        .getOrDefault(LocalPathInspection(LocalPathKind.Invalid))
    }

    /**
     * Verifies that [candidatePath] is a real, non-symlink directory confined within [allowedRoots]
     * (with every intermediate ancestor from the matching root also verified `NOFOLLOW_LINKS`), and
     * strictly outside [privateDirs], [trashDir], system prefixes, and `Android/data` /
     * `Android/obb`.
     */
    internal fun isSafeRealDirectoryNoFollow(
      candidatePath: String,
      allowedRoots: Collection<String>,
      privateDirs: Collection<String> = emptyList(),
      trashDir: String? = null,
      isTrashPath: (String) -> Boolean = { false },
    ): Boolean =
      inspectSafeLocalPathNoFollow(
          candidatePath = candidatePath,
          allowedRoots = allowedRoots,
          privateDirs = privateDirs,
          trashDir = trashDir,
          isTrashPath = isTrashPath,
        )
        .kind == LocalPathKind.Directory
  }

  private val _snapshot =
    MutableStateFlow(
      HomeSnapshot(
        quickFolders = HomeDashboard.buildQuickFolders(primaryRoot) { false },
      ),
    )
  val snapshot: StateFlow<HomeSnapshot> = _snapshot.asStateFlow()

  private var refreshJob: Job? = null
  private val refreshGeneration = AtomicLong(0L)
  private val committedGeneration = AtomicLong(0L)
  private val commitLock = Any()
  private val activeRefreshes = AtomicInteger(0)
  internal val isRefreshing: Boolean
    get() = activeRefreshes.get() > 0

  fun refreshAsync(
    primaryRoot: String,
    roots: List<RootVolume>,
    pins: List<String>,
    showHidden: Boolean,
    privateDirs: Collection<String> = emptyList(),
    trashDir: String? = null,
    linuxRootPath: String? = null,
  ) {
    refreshJob?.cancel()
    refreshJob = scope.launch {
      refreshNow(primaryRoot, roots, pins, showHidden, privateDirs, trashDir, linuxRootPath)
    }
  }

  suspend fun refreshNow(
    primaryRoot: String,
    roots: List<RootVolume>,
    pins: List<String>,
    showHidden: Boolean,
    privateDirs: Collection<String> = emptyList(),
    trashDir: String? = null,
    linuxRootPath: String? = null,
  ) {
    val gen = refreshGeneration.incrementAndGet()
    activeRefreshes.incrementAndGet()
    try {
      val allowedLocalRoots = buildSet {
        val normPrimary = FsPath.normalize(primaryRoot)
        if (FsPath.isLocalFile(normPrimary) && normPrimary != "/") add(normPrimary)
        for (vol in roots) {
          val norm = FsPath.normalize(vol.path)
          if (FsPath.isLocalFile(norm) && norm != "/") add(norm)
        }
      }
      val next =
        withContext(ioDispatcher) {
          if (committedGeneration.get() > gen) return@withContext null
          val quick =
            HomeDashboard.buildQuickFolders(primaryRoot) { candidate ->
              isSafeRealDirectoryNoFollow(
                candidatePath = candidate,
                allowedRoots = listOf(primaryRoot),
                privateDirs = privateDirs,
                trashDir = trashDir,
                isTrashPath = isTrashPath,
              )
            }
          coroutineContext.ensureActive()
          if (committedGeneration.get() > gen) return@withContext null

          val quickFolderPaths = quick.mapTo(HashSet(quick.size)) { FsPath.normalize(it.path) }
          val summaryTargets = LinkedHashSet<String>()
          for (shortcut in quick) {
            if (shortcut.exists) summaryTargets += FsPath.normalize(shortcut.path)
          }
          val pinnedFolders = ArrayList<String>()
          val pinnedFiles = ArrayList<String>()
          val pinnedFileSizes = LinkedHashMap<String, Long>()
          val seenPins = HashSet<String>()
          for (pin in pins) {
            coroutineContext.ensureActive()
            if (committedGeneration.get() > gen) return@withContext null
            if (HomeDashboard.isSafeFolderPath(pin)) continue
            val norm = FsPath.normalize(pin)
            if (norm.isBlank() || norm.any { it == '\u0000' || it < ' ' || it == '\u007f' })
              continue
            if (
              norm == FsPath.HOME_ROOT ||
                HomeDashboard.isSafeFolderPath(norm) ||
                FsPath.isVirtual(norm) ||
                FsPath.isZip(norm)
            )
              continue
            if (norm in quickFolderPaths || !seenPins.add(norm)) continue
            if (FsPath.isLocalFile(norm)) {
              val inspection =
                inspectSafeLocalPathNoFollow(
                  norm,
                  allowedLocalRoots,
                  privateDirs,
                  trashDir,
                  isTrashPath,
                )
              when (inspection.kind) {
                LocalPathKind.Directory -> {
                  pinnedFolders += norm
                  summaryTargets += norm
                }
                LocalPathKind.RegularFile -> {
                  pinnedFiles += norm
                  pinnedFileSizes[norm] = inspection.sizeBytes
                }
                LocalPathKind.Invalid -> Unit
              }
            } else if (FsPath.isRemote(norm) || FsPath.isPhone(norm)) {
              if (HomeDashboard.isRemoteRegularFilePin(norm)) {
                pinnedFiles += norm
              } else {
                pinnedFolders += norm
              }
            }
          }

          val summaries = LinkedHashMap<String, HomeFolderSummary>(summaryTargets.size)
          for (dirPath in summaryTargets) {
            coroutineContext.ensureActive()
            if (committedGeneration.get() > gen) return@withContext null
            summaries[dirPath] = computeDirectorySummary(dirPath, showHidden)
          }

          val quotas = LinkedHashMap<String, HomeStorageQuota>(roots.size)
          for (vol in roots) {
            coroutineContext.ensureActive()
            if (committedGeneration.get() > gen) return@withContext null
            if (GooglebookEcosystem.isLinuxLocation(vol.path, vol.label, linuxRootPath)) continue
            val norm = FsPath.normalize(vol.path)
            if (
              !isSafeRealDirectoryNoFollow(
                norm,
                allowedLocalRoots,
                privateDirs,
                trashDir,
                isTrashPath,
              )
            )
              continue
            val quota =
              try {
                val stat = StatFs(norm)
                val total = stat.totalBytes.coerceAtLeast(0L)
                val avail = stat.availableBytes.coerceAtLeast(0L)
                if (total > 0L) HomeStorageQuota(totalBytes = total, availableBytes = avail)
                else null
              } catch (e: CancellationException) {
                throw e
              } catch (_: Exception) {
                null
              }
            if (quota != null) {
              quotas[norm] = quota
            }
          }

          coroutineContext.ensureActive()
          if (committedGeneration.get() > gen) return@withContext null
          val trashCount =
            trashItemCountProvider?.let { provider ->
              try {
                provider().coerceAtLeast(0)
              } catch (e: CancellationException) {
                throw e
              } catch (_: Exception) {
                0
              }
            } ?: computeTrashItemCount(trashDir)

          HomeSnapshot(
            quickFolders = quick,
            pinnedFolders = pinnedFolders,
            pinnedFiles = pinnedFiles,
            pinnedFileSizes = pinnedFileSizes,
            folderSummaries = summaries,
            storageQuotas = quotas,
            trashItemCount = trashCount,
            loaded = true,
          )
        }
      if (next != null) {
        synchronized(commitLock) {
          if (gen > committedGeneration.get()) {
            committedGeneration.set(gen)
            _snapshot.value = next
          }
        }
      }
    } finally {
      activeRefreshes.decrementAndGet()
    }
  }

  private suspend fun computeDirectorySummary(
    dirPath: String,
    showHidden: Boolean,
  ): HomeFolderSummary {
    var count = 0
    var bytes = 0L
    var inspected = 0
    var truncated = false
    try {
      val dirNio = Paths.get(dirPath)
      if (Files.isSymbolicLink(dirNio) || !Files.isDirectory(dirNio, LinkOption.NOFOLLOW_LINKS)) {
        return HomeFolderSummary(itemCount = 0, totalBytes = 0L)
      }
      Files.newDirectoryStream(dirNio).use { stream ->
        for (child in stream) {
          if (++inspected > MAX_SUMMARY_INSPECTED) {
            if (count > 0) truncated = true
            break
          }
          if (inspected % 64 == 0) coroutineContext.ensureActive()
          val name = child.fileName?.toString() ?: continue
          if (!FsPath.isSafeName(name)) continue
          if (!showHidden && name.startsWith(".")) continue
          val attrs =
            try {
              Files.readAttributes(
                child,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
              )
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              null
            } ?: continue
          if (attrs.isSymbolicLink) continue
          if (count >= MAX_SUMMARY_ENTRIES) {
            truncated = true
            break
          }
          count++
          if (attrs.isRegularFile) {
            bytes = saturatingAddBytes(bytes, attrs.size().coerceAtLeast(0L))
          }
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      // Fail closed on inaccessible directories.
    }
    return HomeFolderSummary(itemCount = count, totalBytes = bytes, truncated = truncated)
  }

  private suspend fun computeTrashItemCount(trashDir: String?): Int {
    if (trashDir.isNullOrBlank() || !FsPath.isLocalFile(trashDir)) return 0
    var count = 0
    var inspected = 0
    try {
      val rootNio = Paths.get(trashDir)
      if (Files.isSymbolicLink(rootNio) || !Files.isDirectory(rootNio, LinkOption.NOFOLLOW_LINKS)) {
        return 0
      }
      Files.newDirectoryStream(rootNio).use { slots ->
        for (slot in slots) {
          if (++inspected > MAX_SUMMARY_INSPECTED) break
          if (inspected % 64 == 0) coroutineContext.ensureActive()
          val slotName = slot.fileName?.toString() ?: continue
          if (!FsPath.isSafeName(slotName)) continue
          if (Files.isSymbolicLink(slot) || !Files.isDirectory(slot, LinkOption.NOFOLLOW_LINKS))
            continue
          val hasItem =
            try {
              Files.newDirectoryStream(slot).use { items ->
                var slotInspected = 0
                var found = false
                for (child in items) {
                  if (++slotInspected > MAX_TRASH_SLOT_CHILDREN) break
                  val n = child.fileName?.toString()
                  if (
                    n != null && !n.equals(".origin", ignoreCase = true) && FsPath.isSafeName(n)
                  ) {
                    found = true
                    break
                  }
                }
                found
              }
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              false
            }
          if (hasItem) {
            count++
            if (count >= MAX_SUMMARY_ENTRIES) break
          }
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      // Fail closed on inaccessible Trash directory.
    }
    return count
  }
}
