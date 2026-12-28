// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import android.os.SystemClock
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/**
 * Thrown when any caller attempts to list, stat, read, or mutate `safe://` while Safe Folder is
 * locked.
 */
class SafeFolderLockedException : IOException("Safe Folder is locked")

/**
 * Thrown when internal or destination storage lacks free space to complete a Safe Folder transfer
 * safely.
 */
class SafeFolderInsufficientSpaceException(
  val requiredBytes: Long,
  val availableBytes: Long,
) : IOException("Not enough storage space to move items safely")

/** Outcome of moving one item into Safe Folder. */
data class SafeFolderMovedIn(
  val originalPath: String,
  val safePath: String,
  val name: String,
  val isDir: Boolean,
)

/** Outcome of moving one item out of Safe Folder back to shared storage. */
data class SafeFolderMovedOut(
  val safePath: String,
  val restoredPath: String,
  val name: String,
  val isDir: Boolean,
  val usedFallbackDir: Boolean,
)

/**
 * In-memory allowlist gating cross-app read access to `safe_drag` URIs served by
 * [com.droid.wayfinder.WayfinderFileProvider].
 *
 * External callers (`Binder.getCallingUid() != Process.myUid()`) can query or open a `safe_drag`
 * URI ONLY when the exact canonical file was registered during an active user-initiated outbound
 * drag from an unlocked Safe Folder view, and never in write mode.
 */
object SafeFolderDragGrantRegistry {
  const val SAFE_DRAG_PATH_SEGMENT = "safe_drag"
  const val DEFAULT_GRANT_TTL_MS = 2 * 60_000L

  private data class ActiveGrant(
    val uri: Uri,
    val expiresAtElapsedMs: Long,
  )

  private val grants = ConcurrentHashMap<String, ActiveGrant>()

  fun registerUnlockedDragFile(
    context: Context,
    safeVaultRoot: File,
    file: File,
    ttlMs: Long = DEFAULT_GRANT_TTL_MS,
    nowElapsedMs: Long = SystemClock.elapsedRealtime(),
  ): Uri? {
    if (FileInfo.isSymlink(file.path)) return null
    val canonicalVault =
      runCatching { File(safeVaultRoot, "items").canonicalFile }.getOrNull() ?: return null
    val canonicalFile = runCatching { file.canonicalFile }.getOrNull() ?: return null
    if (!isCanonicalStrictlyInside(canonicalVault, canonicalFile)) return null
    if (!FileInfo.isRegularFileNoFollow(canonicalFile.path)) return null

    pruneExpired(nowElapsedMs)
    val uri =
      runCatching {
        FileProvider.getUriForFile(
          context,
          "${context.packageName}.fileprovider",
          canonicalFile,
        )
      }
        .getOrNull() ?: return null

    grants[canonicalFile.path] =
      ActiveGrant(
        uri = uri,
        expiresAtElapsedMs = nowElapsedMs + ttlMs.coerceAtLeast(1_000L),
      )
    return uri
  }

  fun isExternalReadAllowed(
    canonicalFile: File?,
    nowElapsedMs: Long = SystemClock.elapsedRealtime(),
  ): Boolean {
    val target = canonicalFile ?: return false
    pruneExpired(nowElapsedMs)
    val grant = grants[target.path] ?: return false
    if (nowElapsedMs > grant.expiresAtElapsedMs) {
      grants.remove(target.path, grant)
      return false
    }
    return FileInfo.isRegularFileNoFollow(target.path) && !FileInfo.isSymlink(target.path)
  }

  fun revokeUnder(context: Context?, directoryOrFile: File) {
    val prefix = runCatching { directoryOrFile.canonicalPath }.getOrDefault(directoryOrFile.path)
    val prefixSlash = prefix.trimEnd('/') + "/"
    val iterator = grants.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next()
      if (entry.key == prefix || entry.key.startsWith(prefixSlash)) {
        iterator.remove()
        revokeUri(context, entry.value.uri)
      }
    }
  }

  fun revokeAll(context: Context?) {
    val snapshot = ArrayList<Uri>(grants.size)
    val iterator = grants.entries.iterator()
    while (iterator.hasNext()) {
      snapshot += iterator.next().value.uri
      iterator.remove()
    }
    for (uri in snapshot) {
      revokeUri(context, uri)
    }
  }

  internal fun clearForTesting() {
    grants.clear()
  }

  private fun pruneExpired(nowElapsedMs: Long) {
    val iterator = grants.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next()
      if (nowElapsedMs > entry.value.expiresAtElapsedMs) {
        iterator.remove()
      }
    }
  }

  private fun revokeUri(context: Context?, uri: Uri) {
    val ctx = context ?: return
    runCatching {
      ctx.revokeUriPermission(
        uri,
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
      )
    }
  }
}

internal fun isCanonicalStrictlyInside(canonicalRoot: File, canonicalCandidate: File): Boolean {
  val rootPrefix = canonicalRoot.path.trimEnd('/') + "/"
  return canonicalCandidate.path.startsWith(rootPrefix)
}

/**
 * Crash-safe app-private vault storing Safe Folder files and folder trees under
 * `<context.filesDir>/safe_folder/items/<slotId>/payload/<rootName>`.
 *
 * All transfers use a two-phase Copy -> `FileDescriptor.sync()` + recursive byte/file-count
 * verification -> Commit -> Delete-source protocol so interrupted transfers or disk-full errors
 * never cause user data loss and never leave silent public copies behind when moving in.
 */
class SafeFolderManager(
  val rootDir: File,
  private val usableSpaceProvider: (File) -> Long = ::defaultUsableSpace,
  private val freeSpaceHeadroomBytes: Long = DEFAULT_FREE_HEADROOM_BYTES,
) {
  val itemsDir: File = File(rootDir, "items")
  private val random = SecureRandom()

  companion object {
    const val VAULT_DIR_NAME = "safe_folder"
    const val DEFAULT_FREE_HEADROOM_BYTES = 8L * 1024 * 1024 // 8 MiB safety reserve on /data
    private const val META_FILE = ".meta"
    private const val STAGING_FILE = ".staging"
    private const val PAYLOAD_DIR = "payload"
    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val MAX_RESTORE_DISAMBIGUATIONS = 10_000

    private val FORBIDDEN_SYSTEM_PREFIXES =
      listOf(
        "/data",
        "/proc",
        "/sys",
        "/dev",
        "/acct",
        "/apex",
        "/system",
        "/vendor",
        "/odm",
        "/oem",
        "/product",
      )

    fun forContext(context: Context): SafeFolderManager =
      SafeFolderManager(File(context.filesDir, VAULT_DIR_NAME))

    /**
     * Returns true if [path] is inside Safe Folder (`safe://...` or physical `.../safe_folder/...`)
     * and MUST NEVER be indexed in `DirectoryIndex`, `RecentFiles`, `Marks`, `Pins`, widgets,
     * shortcuts, or `BooklightAppSearch`.
     */
    fun isExcludedFromIndexes(path: String, appFilesDir: File? = null): Boolean {
      if (path.isBlank() || path.contains('\u0000')) return true
      if (FsPath.isSafe(path)) return true
      val norm = FsPath.normalize(path)
      if (norm.contains("/$VAULT_DIR_NAME/") || norm.endsWith("/$VAULT_DIR_NAME")) return true
      if (appFilesDir != null) {
        val safePhys = File(appFilesDir, VAULT_DIR_NAME).path
        if (FsPath.isWithin(safePhys, norm)) return true
      }
      return false
    }

    private fun defaultUsableSpace(dir: File): Long {
      var probe: File? = dir
      while (probe != null && !probe.exists()) {
        probe = probe.parentFile
      }
      val existing = probe ?: return Long.MAX_VALUE
      val statAvailable = runCatching {
        val stat = StatFs(existing.path)
        if (stat.totalBytes > 0L) stat.availableBytes else null
      }
        .getOrNull()
      return statAvailable ?: existing.usableSpace.takeIf { it > 0L } ?: Long.MAX_VALUE
    }
  }

  internal data class SlotMeta(
    val slotId: String,
    val rootName: String,
    val origPath: String,
    val addedAtMs: Long,
    val origModifiedMs: Long,
    val isDir: Boolean,
  )

  internal sealed interface ResolvedTarget {
    data object VaultRoot : ResolvedTarget

    data class ExistingItem(
      val slotId: String,
      val slotDir: File,
      val meta: SlotMeta,
      val physicalFile: File,
      val safePath: String,
      val isSlotTopLevel: Boolean,
    ) : ResolvedTarget

    /**
     * Direct child path under an existing folder inside a slot, or a new top-level name under
     * `safe://`.
     */
    data class CreatableTarget(
      val existingSlot: ExistingItem?,
      val childName: String,
    ) : ResolvedTarget
  }

  init {
    ensureVaultDirs()
  }

  private fun ensureVaultDirs() {
    if (!rootDir.exists()) rootDir.mkdirs()
    rootDir.setReadable(false, false)
    rootDir.setWritable(false, false)
    rootDir.setExecutable(false, false)
    rootDir.setReadable(true, true)
    rootDir.setWritable(true, true)
    rootDir.setExecutable(true, true)
    if (!itemsDir.exists()) itemsDir.mkdirs()
  }

  /** Sweeps incomplete `.staging` slots left behind by a prior crash or force-stop. */
  @Synchronized
  fun recoverIncompleteTransfers() {
    val children = itemsDir.listFiles() ?: return
    for (slotDir in children) {
      val name = slotDir.name
      if (FileInfo.isSymlink(slotDir.path)) {
        runCatching { slotDir.delete() }
        continue
      }
      if (!FsPath.SAFE_SLOT_REGEX.matches(name)) continue
      val staging = File(slotDir, STAGING_FILE)
      val meta = File(slotDir, META_FILE)
      val payload = File(slotDir, PAYLOAD_DIR)
      val hasPayloadItem = payload.isDirectory && !payload.list().isNullOrEmpty()
      if (staging.exists() || !meta.isFile || !hasPayloadItem) {
        FileInfo.deleteTree(slotDir)
      }
    }
  }

  /** Returns true if [physicalPath] resolves inside this vault's `safe_folder` directory. */
  fun isPhysicalSafePath(physicalPath: String): Boolean {
    if (physicalPath.isBlank() || physicalPath.contains('\u0000')) return false
    val rootNorm = FsPath.normalize(rootDir.path)
    if (FsPath.isWithin(rootNorm, physicalPath)) return true
    val rootCanon = runCatching { rootDir.canonicalFile }.getOrNull() ?: return false
    val candCanon = runCatching { File(physicalPath).canonicalFile }.getOrNull() ?: return false
    return candCanon == rootCanon || isCanonicalStrictlyInside(rootCanon, candCanon)
  }

  /**
   * Resolves a verified regular file inside Safe Folder for in-process Quick Look, Properties,
   * thumbnails, or outbound drag registration. Returns null for folders, symlinks, missing items,
   * or invalid `safe://` paths.
   */
  fun resolveRegularFile(safePath: String): File? {
    val target = resolveTarget(safePath) as? ResolvedTarget.ExistingItem ?: return null
    val file = target.physicalFile
    if (FileInfo.isSymlink(file.path) || !FileInfo.isRegularFileNoFollow(file.path)) return null
    return file
  }

  /** Resolves an existing file or folder inside Safe Folder (never following symlinks). */
  fun resolvePhysicalEntry(safePath: String): File? {
    val target = resolveTarget(safePath) as? ResolvedTarget.ExistingItem ?: return null
    val file = target.physicalFile
    if (FileInfo.isSymlink(file.path)) return null
    if (!FileInfo.isRegularFileNoFollow(file.path) && !FileInfo.isDirectoryNoFollow(file.path))
      return null
    return file
  }

  /**
   * Returns the recorded original shared-storage path for a top-level or nested `safe://` item, if
   * known.
   */
  fun originalPathOf(safePath: String): String? {
    val target = resolveTarget(safePath) as? ResolvedTarget.ExistingItem ?: return null
    val baseOrig = target.meta.origPath.takeIf { it.isNotBlank() } ?: return null
    if (target.isSlotTopLevel) return baseOrig
    val prefix = "${FsPath.SAFE_ROOT}${target.slotId}/${target.meta.rootName}"
    val rel = FsPath.normalize(safePath).removePrefix(prefix).trim('/')
    return if (rel.isEmpty()) baseOrig else "${baseOrig.trimEnd('/')}/$rel"
  }

  fun list(safePath: String): List<FileEntry> {
    return when (val target = resolveTarget(safePath)) {
      null,
      is ResolvedTarget.CreatableTarget -> throw IOException("This folder no longer exists")
      ResolvedTarget.VaultRoot -> listRootSlots()
      is ResolvedTarget.ExistingItem -> {
        if (!FileInfo.isDirectoryNoFollow(target.physicalFile.path)) {
          throw IOException("Not a folder")
        }
        val children =
          target.physicalFile.listFiles() ?: throw IOException("Can't read Safe Folder contents")
        val out = ArrayList<FileEntry>(children.size)
        for (child in children) {
          if (!FsPath.isSafeName(child.name)) continue
          if (FileInfo.isSymlink(child.path)) continue
          val childSafePath = "${target.safePath.trimEnd('/')}/${child.name}"
          toSafeEntry(child, childSafePath, subtitle = null)?.let { out += it }
        }
        out
      }
    }
  }

  fun stat(safePath: String): FileEntry? {
    return when (val target = resolveTarget(safePath)) {
      null,
      is ResolvedTarget.CreatableTarget -> null
      ResolvedTarget.VaultRoot ->
        FileEntry(
          path = FsPath.SAFE_ROOT,
          name = "Safe Folder",
          isDir = true,
          modified = itemsDir.lastModified(),
        )
      is ResolvedTarget.ExistingItem -> {
        val subtitle =
          if (target.isSlotTopLevel) {
            target.meta.origPath.takeIf { it.isNotBlank() }?.let { FsPath.parent(it) }
          } else null
        toSafeEntry(target.physicalFile, target.safePath, subtitle)
      }
    }
  }

  /**
   * Atomically moves local or repository-backed files and folder trees into Safe Folder using
   * two-phase staging, `FileDescriptor.sync()`, byte/count verification, and fail-closed rollback
   * if deleting the original source fails.
   */
  suspend fun moveIntoSafeFolder(
    sources: List<String>,
    validLocalOriginRoots: Collection<String>,
    repo: FileRepository? = null,
    onProgress: (doneItems: Int, totalItems: Int, currentName: String) -> Unit = { _, _, _ -> },
  ): List<SafeFolderMovedIn> {
    if (sources.isEmpty()) return emptyList()
    ensureVaultDirs()
    val distinctSources = deduplicateNestedSources(sources)

    data class PreparedSource(
      val rawPath: String,
      val name: String,
      val isLocal: Boolean,
      val localFile: File?,
      val isDir: Boolean,
      val metrics: TreeMetrics,
      val origModifiedMs: Long,
    )

    val prepared = ArrayList<PreparedSource>(distinctSources.size)
    var totalRequiredBytes = 0L

    for (src in distinctSources) {
      currentCoroutineContext().ensureActive()
      validateMoveInSourcePath(src, validLocalOriginRoots)
      if (FsPath.isLocalFile(src)) {
        val f = File(src)
        if (FileInfo.isSymlink(f.path)) {
          throw IOException("Symbolic links cannot be moved into Safe Folder")
        }
        val isDir = FileInfo.isDirectoryNoFollow(f.path)
        val isReg = !isDir && FileInfo.isRegularFileNoFollow(f.path)
        if (!isDir && !isReg) {
          throw IOException("Item no longer exists or is not a regular file/folder: ${f.name}")
        }
        val name = f.name
        FsPath.nameError(name)?.let { err -> throw IOException(err) }
        val metrics = measureLocalTreeNoFollow(f, depth = 0)
        totalRequiredBytes = saturatingAdd(totalRequiredBytes, metrics.totalBytes)
        prepared +=
          PreparedSource(
            rawPath = FsPath.normalize(src),
            name = name,
            isLocal = true,
            localFile = f,
            isDir = isDir,
            metrics = metrics,
            origModifiedMs = f.lastModified(),
          )
      } else {
        val r = repo ?: throw IOException("Unsupported source location")
        if (FsPath.isVirtual(src) || FsPath.isZip(src) || FsPath.isReadOnly(src)) {
          throw IOException(
            "Items from read-only or virtual locations cannot be moved into Safe Folder",
          )
        }
        val entry = r.fs(src).stat(src) ?: throw IOException("Item no longer exists")
        if (entry.isLink || entry.isServer || entry.isShare) {
          throw IOException("Item cannot be moved into Safe Folder")
        }
        FsPath.nameError(entry.name)?.let { err -> throw IOException(err) }
        val metrics = measureRepoTree(r, src, entry, depth = 0)
        totalRequiredBytes = saturatingAdd(totalRequiredBytes, metrics.totalBytes)
        prepared +=
          PreparedSource(
            rawPath = FsPath.normalize(src),
            name = entry.name,
            isLocal = false,
            localFile = null,
            isDir = entry.isDir,
            metrics = metrics,
            origModifiedMs = entry.modified,
          )
      }
    }

    checkFreeSpace(itemsDir, totalRequiredBytes, includeVaultHeadroom = true)

    val moved = ArrayList<SafeFolderMovedIn>(prepared.size)
    for ((index, item) in prepared.withIndex()) {
      currentCoroutineContext().ensureActive()
      onProgress(index, prepared.size, item.name)
      val slotId = newSlotId()
      val slotDir = File(itemsDir, slotId)
      val stagingFile = File(slotDir, STAGING_FILE)
      val payloadDir = File(slotDir, PAYLOAD_DIR)
      val dstRoot = File(payloadDir, item.name)
      var committed = false

      try {
        if (!slotDir.mkdirs() || !payloadDir.mkdirs()) {
          throw IOException("Couldn't allocate Safe Folder storage slot")
        }
        FileOutputStream(stagingFile).use { out ->
          out.write("staging".toByteArray(Charsets.UTF_8))
          out.flush()
          runCatching { out.fd.sync() }
        }

        if (item.isLocal) {
          copyLocalTreeWithSync(item.localFile!!, dstRoot, depth = 0)
        } else {
          copyRepoTreeWithSync(
            repo!!,
            item.rawPath,
            item.isDir,
            item.origModifiedMs,
            dstRoot,
            depth = 0,
          )
        }

        val dstMetrics = measureLocalTreeNoFollow(dstRoot, depth = 0)
        if (
          dstMetrics.fileCount != item.metrics.fileCount ||
            dstMetrics.dirCount != item.metrics.dirCount ||
            dstMetrics.totalBytes != item.metrics.totalBytes
        ) {
          throw IOException("Integrity verification failed while copying ${item.name}")
        }

        val meta =
          SlotMeta(
            slotId = slotId,
            rootName = item.name,
            origPath = item.rawPath,
            addedAtMs = System.currentTimeMillis(),
            origModifiedMs = item.origModifiedMs,
            isDir = item.isDir,
          )
        writeMetaAtomically(slotDir, meta)

        if (stagingFile.exists() && !stagingFile.delete()) {
          throw IOException("Couldn't finalize Safe Folder staging marker")
        }
        committed = true

        // Delete original source ONLY after the vault copy is durable and verified.
        // If deleting the source fails, roll back the vault slot so we never leave a silent public
        // copy.
        val sourceRemoved =
          if (item.isLocal) {
            val srcFile = item.localFile!!
            FileInfo.deleteTree(srcFile) && !srcFile.exists() && !FileInfo.isSymlink(srcFile.path)
          } else {
            val fs = repo!!.fs(item.rawPath)
            runCatching { fs.delete(item.rawPath) }.isSuccess &&
              !runCatching { fs.exists(item.rawPath) }.getOrDefault(true)
          }
        if (!sourceRemoved) {
          committed = false
          FileInfo.deleteTree(slotDir)
          throw IOException(
            "Couldn't remove original item ${item.name}; move to Safe Folder was cancelled",
          )
        }

        moved +=
          SafeFolderMovedIn(
            originalPath = item.rawPath,
            safePath = "${FsPath.SAFE_ROOT}$slotId/${item.name}",
            name = item.name,
            isDir = item.isDir,
          )
      } catch (t: Throwable) {
        if (!committed) {
          runCatching { FileInfo.deleteTree(slotDir) }
        }
        throw t
      }
    }
    onProgress(prepared.size, prepared.size, "")
    return moved
  }

  /**
   * Atomically moves items out of Safe Folder back to their recorded original folder (or
   * [explicitDestDir] when provided, falling back to [fallbackDir] if the original volume is
   * unmounted or invalid), auto-disambiguating filename collisions so existing files are never
   * overwritten.
   */
  suspend fun moveOutOfSafeFolder(
    safePaths: List<String>,
    fallbackDir: File,
    validRestoreRoots: Collection<String>,
    explicitDestDir: File? = null,
    onProgress: (doneItems: Int, totalItems: Int, currentName: String) -> Unit = { _, _, _ -> },
  ): List<SafeFolderMovedOut> {
    if (safePaths.isEmpty()) return emptyList()
    val distinct = deduplicateNestedSafePaths(safePaths)
    val targets = distinct.map { path ->
      (resolveTarget(path) as? ResolvedTarget.ExistingItem)
        ?: throw IOException("Safe Folder item no longer exists")
    }

    val results = ArrayList<SafeFolderMovedOut>(targets.size)
    for ((index, target) in targets.withIndex()) {
      currentCoroutineContext().ensureActive()
      val itemName = target.physicalFile.name
      onProgress(index, targets.size, itemName)

      val srcMetrics = measureLocalTreeNoFollow(target.physicalFile, depth = 0)
      val (destParent, usedFallback) =
        resolveRestoreParentDir(
          target = target,
          explicitDestDir = explicitDestDir,
          fallbackDir = fallbackDir,
          validRestoreRoots = validRestoreRoots,
        )
      if (!destParent.exists() && !destParent.mkdirs()) {
        throw IOException("Couldn't create destination folder ${destParent.name}")
      }
      if (!FileInfo.isDirectoryNoFollow(destParent.path) || FileInfo.isSymlink(destParent.path)) {
        throw IOException("Unsafe destination folder")
      }

      checkFreeSpace(destParent, srcMetrics.totalBytes, includeVaultHeadroom = false)

      val finalTarget = allocateCollisionFreeDestination(destParent, itemName)
      val tempStageName = FileOperations.buildTempSiblingName("wf-safe-out", finalTarget.name)
      val tempStage = File(destParent, tempStageName)

      var restoredSuccess = false
      try {
        copyLocalTreeWithSync(target.physicalFile, tempStage, depth = 0)
        val stagedMetrics = measureLocalTreeNoFollow(tempStage, depth = 0)
        if (
          stagedMetrics.fileCount != srcMetrics.fileCount ||
            stagedMetrics.dirCount != srcMetrics.dirCount ||
            stagedMetrics.totalBytes != srcMetrics.totalBytes
        ) {
          throw IOException("Integrity verification failed while restoring $itemName")
        }

        // Re-allocate collision-free target right before atomic rename in case another file
        // appeared concurrently.
        val commitTarget =
          if (finalTarget.exists() || FileInfo.isSymlink(finalTarget.path)) {
            allocateCollisionFreeDestination(destParent, itemName)
          } else {
            finalTarget
          }
        if (!tempStage.renameTo(commitTarget)) {
          throw IOException("Couldn't finalize restored item ${commitTarget.name}")
        }
        val committedMetrics = measureLocalTreeNoFollow(commitTarget, depth = 0)
        if (committedMetrics != srcMetrics) {
          throw IOException("Post-commit verification failed for ${commitTarget.name}")
        }
        restoredSuccess = true

        // Delete Safe Folder copy ONLY after destination is durably committed and verified.
        SafeFolderDragGrantRegistry.revokeUnder(null, target.physicalFile)
        deleteExistingItem(target)

        results +=
          SafeFolderMovedOut(
            safePath = target.safePath,
            restoredPath = commitTarget.path,
            name = commitTarget.name,
            isDir = target.physicalFile.isDirectory,
            usedFallbackDir = usedFallback,
          )
      } finally {
        if (!restoredSuccess && (tempStage.exists() || FileInfo.isSymlink(tempStage.path))) {
          runCatching { FileInfo.deleteTree(tempStage) }
        }
      }
    }
    onProgress(targets.size, targets.size, "")
    return results
  }

  /**
   * Creates a folder at `safe://<newFolderName>` or inside
   * `safe://slot_<id>/<dir>/<newFolderName>`.
   */
  @Synchronized
  fun mkdir(safePath: String): String {
    val norm = FsPath.normalize(safePath)
    if (norm == FsPath.SAFE_ROOT) return FsPath.SAFE_ROOT
    return when (val target = resolveTarget(norm)) {
      null -> throw IOException("Invalid Safe Folder path")
      ResolvedTarget.VaultRoot -> FsPath.SAFE_ROOT
      is ResolvedTarget.ExistingItem -> {
        if (!FileInfo.isDirectoryNoFollow(target.physicalFile.path)) {
          throw IOException("${target.physicalFile.name} already exists")
        }
        target.safePath
      }
      is ResolvedTarget.CreatableTarget -> {
        FsPath.nameError(target.childName)?.let { throw IOException(it) }
        val parentSlot = target.existingSlot
        if (parentSlot != null) {
          if (!FileInfo.isDirectoryNoFollow(parentSlot.physicalFile.path)) {
            throw IOException("Parent is not a folder")
          }
          val dir = File(parentSlot.physicalFile, target.childName)
          if (!dir.mkdir()) throw IOException("Couldn't create folder ${target.childName}")
          "${parentSlot.safePath.trimEnd('/')}/${target.childName}"
        } else {
          allocateEmptyTopLevelSlot(target.childName, isDir = true).second
        }
      }
    }
  }

  /** Creates an empty regular file at `safe://<name>` or inside an existing folder slot. */
  @Synchronized
  fun createFile(safePath: String): String {
    val norm = FsPath.normalize(safePath)
    return when (val target = resolveTarget(norm)) {
      null,
      ResolvedTarget.VaultRoot -> throw IOException("Invalid Safe Folder file path")
      is ResolvedTarget.ExistingItem ->
        throw IOException("${target.physicalFile.name} already exists")
      is ResolvedTarget.CreatableTarget -> {
        FsPath.nameError(target.childName)?.let { throw IOException(it) }
        checkFreeSpace(itemsDir, 0L, includeVaultHeadroom = true)
        val parentSlot = target.existingSlot
        if (parentSlot != null) {
          if (!FileInfo.isDirectoryNoFollow(parentSlot.physicalFile.path)) {
            throw IOException("Parent is not a folder")
          }
          val f = File(parentSlot.physicalFile, target.childName)
          if (!f.createNewFile()) throw IOException("Couldn't create ${target.childName}")
          "${parentSlot.safePath.trimEnd('/')}/${target.childName}"
        } else {
          allocateEmptyTopLevelSlot(target.childName, isDir = false).second
        }
      }
    }
  }

  /** Permanently deletes an item inside Safe Folder (never routing to public Trash). */
  @Synchronized
  fun deletePermanently(safePath: String, context: Context? = null) {
    val target =
      resolveTarget(safePath) as? ResolvedTarget.ExistingItem
        ?: throw IOException("Safe Folder item no longer exists")
    SafeFolderDragGrantRegistry.revokeUnder(context, target.physicalFile)
    deleteExistingItem(target)
  }

  /**
   * Renames a file or folder inside Safe Folder, updating slot `.meta` when renaming a top-level
   * item.
   */
  @Synchronized
  fun rename(safePath: String, newName: String, context: Context? = null): String {
    FsPath.nameError(newName)?.let { throw IOException(it) }
    val target =
      resolveTarget(safePath) as? ResolvedTarget.ExistingItem
        ?: throw IOException("Safe Folder item no longer exists")
    val src = target.physicalFile
    if (src.name == newName) return target.safePath
    val dst = File(src.parentFile, newName)
    if (dst.exists() || FileInfo.isSymlink(dst.path)) {
      throw IOException("\"$newName\" already exists")
    }
    SafeFolderDragGrantRegistry.revokeUnder(context, src)
    if (!src.renameTo(dst)) {
      throw IOException("Couldn't rename ${src.name}")
    }
    return if (target.isSlotTopLevel) {
      val origParent = FsPath.parent(target.meta.origPath)
      val updatedOrig =
        if (origParent != null && origParent != "/") {
          "${origParent.trimEnd('/')}/$newName"
        } else {
          target.meta.origPath
        }
      val updatedMeta = target.meta.copy(rootName = newName, origPath = updatedOrig)
      writeMetaAtomically(target.slotDir, updatedMeta)
      "${FsPath.SAFE_ROOT}${target.slotId}/$newName"
    } else {
      val parentSafe = FsPath.parent(target.safePath) ?: FsPath.SAFE_ROOT
      "${parentSafe.trimEnd('/')}/$newName"
    }
  }

  /** Opens a read stream for an existing regular file inside Safe Folder. */
  fun openInput(safePath: String): InputStream {
    val file = resolveRegularFile(safePath) ?: throw IOException("Safe Folder file not found")
    return FileInputStream(file).buffered(COPY_BUFFER_BYTES)
  }

  /**
   * Opens an atomic staged [OutputStream] for writing to `safe://...` (used by `FileOperations` for
   * copy/move/extract/compress inside Safe Folder). Discards staged bytes on
   * [AbortableOutputStream.abort].
   */
  fun openOutput(safePath: String): OutputStream {
    val norm = FsPath.normalize(safePath)
    checkFreeSpace(itemsDir, 0L, includeVaultHeadroom = true)
    return when (val target = resolveTarget(norm)) {
      null,
      ResolvedTarget.VaultRoot -> throw IOException("Invalid Safe Folder output path")
      is ResolvedTarget.ExistingItem -> {
        if (FileInfo.isDirectoryNoFollow(target.physicalFile.path)) {
          throw IOException("Cannot overwrite a folder with a file")
        }
        StagedOverwriteStream(target.physicalFile)
      }
      is ResolvedTarget.CreatableTarget -> {
        FsPath.nameError(target.childName)?.let { throw IOException(it) }
        val parentSlot = target.existingSlot
        if (parentSlot != null) {
          if (!FileInfo.isDirectoryNoFollow(parentSlot.physicalFile.path)) {
            throw IOException("Parent is not a folder")
          }
          StagedOverwriteStream(File(parentSlot.physicalFile, target.childName))
        } else {
          StagedNewSlotOutputStream(target.childName)
        }
      }
    }
  }

  /** Permanently wipes all files and metadata inside Safe Folder (used by Reset Safe Folder). */
  @Synchronized
  fun resetAll(context: Context? = null) {
    SafeFolderDragGrantRegistry.revokeAll(context)
    if (rootDir.exists() || FileInfo.isSymlink(rootDir.path)) {
      FileInfo.deleteTree(rootDir)
    }
    ensureVaultDirs()
  }

  // ---------------------------------------------------------------- Internal helpers

  private data class TreeMetrics(
    val fileCount: Int,
    val dirCount: Int,
    val totalBytes: Long,
  )

  private fun saturatingAdd(a: Long, b: Long): Long {
    val sum = a + b
    return if (((a xor sum) and (b xor sum)) < 0L) Long.MAX_VALUE else sum
  }

  private fun checkFreeSpace(targetDir: File, requiredBytes: Long, includeVaultHeadroom: Boolean) {
    val headroom = if (includeVaultHeadroom) freeSpaceHeadroomBytes.coerceAtLeast(0L) else 0L
    val neededWithReserve = saturatingAdd(requiredBytes.coerceAtLeast(0L), headroom)
    val available = usableSpaceProvider(targetDir)
    if (available < neededWithReserve) {
      throw SafeFolderInsufficientSpaceException(
        requiredBytes = neededWithReserve,
        availableBytes = available.coerceAtLeast(0L),
      )
    }
  }

  private fun validateMoveInSourcePath(src: String, validLocalOriginRoots: Collection<String>) {
    if (src.isBlank() || src.contains('\u0000')) {
      throw IOException("Invalid source path")
    }
    if (FsPath.isSafe(src) || isPhysicalSafePath(src)) {
      throw IOException("Item is already in Safe Folder")
    }
    if (LocalUriResolver.isTrashPath(src) || src == FsPath.TRASH_ROOT) {
      throw IOException("Restore item from Trash before moving it to Safe Folder")
    }
    if (FsPath.isLocalFile(src)) {
      val norm = FsPath.normalize(src)
      if (FORBIDDEN_SYSTEM_PREFIXES.any { norm == it || norm.startsWith("$it/") }) {
        throw IOException("System and app-private files cannot be moved to Safe Folder")
      }
      if (validLocalOriginRoots.isNotEmpty()) {
        val canonSrc =
          runCatching { File(norm).canonicalFile }.getOrNull()
            ?: throw IOException("Invalid source path")
        val underAllowedRoot = validLocalOriginRoots.any { root ->
          val normRoot = FsPath.normalize(root)
          val canonRoot =
            runCatching { File(normRoot).canonicalFile }.getOrNull() ?: return@any false
          // Allow items strictly inside a storage volume root, never the volume root itself.
          isCanonicalStrictlyInside(canonRoot, canonSrc) && norm != normRoot
        }
        if (!underAllowedRoot) {
          throw IOException("Location cannot be moved to Safe Folder")
        }
      }
    }
  }

  private suspend fun measureLocalTreeNoFollow(file: File, depth: Int): TreeMetrics {
    currentCoroutineContext().ensureActive()
    if (depth > FsPath.MAX_DEPTH) throw IOException("Folder nesting is too deep")
    if (FileInfo.isSymlink(file.path)) {
      throw IOException("Symbolic links cannot be moved into Safe Folder")
    }
    return when {
      FileInfo.isRegularFileNoFollow(file.path) ->
        TreeMetrics(fileCount = 1, dirCount = 0, totalBytes = file.length().coerceAtLeast(0L))
      FileInfo.isDirectoryNoFollow(file.path) -> {
        val kids = file.listFiles() ?: throw IOException("Can't read folder ${file.name}")
        var files = 0
        var dirs = 1
        var bytes = 0L
        for (kid in kids) {
          val sub = measureLocalTreeNoFollow(kid, depth + 1)
          files += sub.fileCount
          dirs += sub.dirCount
          bytes = saturatingAdd(bytes, sub.totalBytes)
        }
        TreeMetrics(fileCount = files, dirCount = dirs, totalBytes = bytes)
      }
      else -> throw IOException("Unsupported special file: ${file.name}")
    }
  }

  private suspend fun measureRepoTree(
    repo: FileRepository,
    path: String,
    entry: FileEntry,
    depth: Int,
  ): TreeMetrics {
    currentCoroutineContext().ensureActive()
    if (depth > FsPath.MAX_DEPTH) throw IOException("Folder nesting is too deep")
    if (entry.isLink) throw IOException("Symbolic links cannot be moved into Safe Folder")
    if (!entry.isDir) {
      return TreeMetrics(fileCount = 1, dirCount = 0, totalBytes = entry.size.coerceAtLeast(0L))
    }
    val kids = repo.list(path)
    var files = 0
    var dirs = 1
    var bytes = 0L
    for (kid in kids) {
      val sub = measureRepoTree(repo, kid.path, kid, depth + 1)
      files += sub.fileCount
      dirs += sub.dirCount
      bytes = saturatingAdd(bytes, sub.totalBytes)
    }
    return TreeMetrics(fileCount = files, dirCount = dirs, totalBytes = bytes)
  }

  private suspend fun copyLocalTreeWithSync(src: File, dst: File, depth: Int) {
    currentCoroutineContext().ensureActive()
    if (depth > FsPath.MAX_DEPTH) throw IOException("Folder nesting is too deep")
    if (FileInfo.isSymlink(src.path)) {
      throw IOException("Symbolic links cannot be copied")
    }
    if (FileInfo.isDirectoryNoFollow(src.path)) {
      if (!dst.mkdirs() && !FileInfo.isDirectoryNoFollow(dst.path)) {
        throw IOException("Couldn't create folder ${dst.name}")
      }
      val kids = src.listFiles() ?: throw IOException("Can't read folder ${src.name}")
      for (kid in kids) {
        FsPath.nameError(kid.name)?.let { throw IOException(it) }
        copyLocalTreeWithSync(kid, File(dst, kid.name), depth + 1)
      }
      val mtime = src.lastModified()
      if (mtime > 0L) runCatching { dst.setLastModified(mtime) }
      return
    }
    if (!FileInfo.isRegularFileNoFollow(src.path)) {
      throw IOException("Unsupported special file ${src.name}")
    }
    val expectedBytes = src.length().coerceAtLeast(0L)
    var copiedBytes = 0L
    FileInputStream(src).use { input ->
      FileOutputStream(dst).use { output ->
        val buf = ByteArray(COPY_BUFFER_BYTES)
        while (true) {
          currentCoroutineContext().ensureActive()
          val read = input.read(buf)
          if (read < 0) break
          if (read > 0) {
            output.write(buf, 0, read)
            copiedBytes += read
          }
        }
        output.flush()
        runCatching { output.fd.sync() }
      }
    }
    if (copiedBytes != expectedBytes || dst.length() != expectedBytes) {
      throw IOException("Size mismatch while copying ${src.name}")
    }
    val mtime = src.lastModified()
    if (mtime > 0L) runCatching { dst.setLastModified(mtime) }
  }

  private suspend fun copyRepoTreeWithSync(
    repo: FileRepository,
    srcPath: String,
    isDir: Boolean,
    modifiedMs: Long,
    dst: File,
    depth: Int,
  ) {
    currentCoroutineContext().ensureActive()
    if (depth > FsPath.MAX_DEPTH) throw IOException("Folder nesting is too deep")
    if (isDir) {
      if (!dst.mkdirs() && !FileInfo.isDirectoryNoFollow(dst.path)) {
        throw IOException("Couldn't create folder ${dst.name}")
      }
      val kids = repo.list(srcPath)
      for (kid in kids) {
        if (kid.isLink) throw IOException("Symbolic links cannot be moved into Safe Folder")
        FsPath.nameError(kid.name)?.let { throw IOException(it) }
        copyRepoTreeWithSync(
          repo,
          kid.path,
          kid.isDir,
          kid.modified,
          File(dst, kid.name),
          depth + 1,
        )
      }
      if (modifiedMs > 0L) runCatching { dst.setLastModified(modifiedMs) }
      return
    }
    repo.fs(srcPath).openInput(srcPath).use { input ->
      FileOutputStream(dst).use { output ->
        val buf = ByteArray(COPY_BUFFER_BYTES)
        while (true) {
          currentCoroutineContext().ensureActive()
          val read = input.read(buf)
          if (read < 0) break
          if (read > 0) output.write(buf, 0, read)
        }
        output.flush()
        runCatching { output.fd.sync() }
      }
    }
    if (modifiedMs > 0L) runCatching { dst.setLastModified(modifiedMs) }
  }

  private fun resolveRestoreParentDir(
    target: ResolvedTarget.ExistingItem,
    explicitDestDir: File?,
    fallbackDir: File,
    validRestoreRoots: Collection<String>,
  ): Pair<File, Boolean> {
    if (explicitDestDir != null) {
      return explicitDestDir to false
    }
    val origFull = originalPathOf(target.safePath)
    val origParentPath = origFull?.let { FsPath.parent(it) }
    if (
      origParentPath != null &&
        FsPath.isLocalFile(origParentPath) &&
        isAllowedRestoreParent(origParentPath, validRestoreRoots)
    ) {
      return File(origParentPath) to false
    }
    return fallbackDir to true
  }

  private fun isAllowedRestoreParent(
    parentPath: String,
    validRestoreRoots: Collection<String>,
  ): Boolean {
    if (parentPath.isBlank() || parentPath.contains('\u0000')) return false
    val norm = FsPath.normalize(parentPath)
    if (norm.split('/').any { it == ".." }) return false
    if (LocalUriResolver.isTrashPath(norm) || isPhysicalSafePath(norm)) return false
    if (FORBIDDEN_SYSTEM_PREFIXES.any { norm == it || norm.startsWith("$it/") }) return false

    for (root in validRestoreRoots) {
      val normRoot = FsPath.normalize(root)
      val rootFile = File(normRoot)
      if (!rootFile.isDirectory || FileInfo.isSymlink(rootFile.path)) continue
      if (!FsPath.isWithin(normRoot, norm)) continue
      // Reject any existing symlink along the ancestor chain beneath normRoot.
      val relSegments = norm.removePrefix(normRoot).trim('/').split('/').filter { it.isNotEmpty() }
      var cur = rootFile
      for (seg in relSegments) {
        if (!FsPath.isSafeName(seg)) return false
        cur = File(cur, seg)
        if (FileInfo.isSymlink(cur.path)) return false
        if (cur.exists() && !FileInfo.isDirectoryNoFollow(cur.path)) return false
      }
      val canonRoot = runCatching { rootFile.canonicalFile }.getOrNull() ?: return false
      val canonParent = runCatching { cur.canonicalFile }.getOrNull() ?: return false
      return canonParent == canonRoot || isCanonicalStrictlyInside(canonRoot, canonParent)
    }
    return false
  }

  private fun allocateCollisionFreeDestination(parent: File, desiredName: String): File {
    val cleanName = desiredName.takeIf { FsPath.nameError(it) == null } ?: "restored_item"
    val first = File(parent, cleanName)
    if (!first.exists() && !FileInfo.isSymlink(first.path)) return first

    val (stem, ext) = splitNameAndExt(cleanName)
    for (n in 1..MAX_RESTORE_DISAMBIGUATIONS) {
      val candidateName = buildBoundedDisambiguatedName(stem, ext, n)
      val candidate = File(parent, candidateName)
      if (!candidate.exists() && !FileInfo.isSymlink(candidate.path)) return candidate
    }
    throw IOException("Couldn't find an available filename to restore $cleanName")
  }

  private fun splitNameAndExt(name: String): Pair<String, String> {
    if (name.endsWith(".tar.gz", ignoreCase = true) && name.length > 7) {
      return name.substring(0, name.length - 7) to name.substring(name.length - 7)
    }
    val dot = name.lastIndexOf('.')
    return if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
  }

  private fun buildBoundedDisambiguatedName(stem: String, ext: String, n: Int): String {
    val suffix = " ($n)$ext"
    val full = stem + suffix
    if (full.toByteArray(Charsets.UTF_8).size <= FsPath.MAX_NAME_BYTES) return full
    val budget = (FsPath.MAX_NAME_BYTES - suffix.toByteArray(Charsets.UTF_8).size).coerceAtLeast(1)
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
    return sb.toString() + suffix
  }

  private fun deleteExistingItem(target: ResolvedTarget.ExistingItem) {
    if (target.isSlotTopLevel) {
      if (!FileInfo.deleteTree(target.slotDir)) {
        throw IOException("Couldn't remove item from Safe Folder")
      }
    } else {
      if (!FileInfo.deleteTree(target.physicalFile)) {
        throw IOException("Couldn't remove item from Safe Folder")
      }
    }
  }

  private fun allocateEmptyTopLevelSlot(name: String, isDir: Boolean): Pair<File, String> {
    ensureVaultDirs()
    val slotId = newSlotId()
    val slotDir = File(itemsDir, slotId)
    val staging = File(slotDir, STAGING_FILE)
    val payloadDir = File(slotDir, PAYLOAD_DIR)
    val itemFile = File(payloadDir, name)
    var committed = false
    try {
      if (!slotDir.mkdirs() || !payloadDir.mkdirs()) {
        throw IOException("Couldn't allocate Safe Folder slot")
      }
      staging.writeText("staging")
      val created = if (isDir) itemFile.mkdir() else itemFile.createNewFile()
      if (!created) throw IOException("Couldn't create $name")
      val now = System.currentTimeMillis()
      writeMetaAtomically(
        slotDir,
        SlotMeta(
          slotId = slotId,
          rootName = name,
          origPath = "",
          addedAtMs = now,
          origModifiedMs = now,
          isDir = isDir,
        ),
      )
      if (staging.exists() && !staging.delete()) {
        throw IOException("Couldn't commit Safe Folder slot")
      }
      committed = true
      return itemFile to "${FsPath.SAFE_ROOT}$slotId/$name"
    } finally {
      if (!committed) runCatching { FileInfo.deleteTree(slotDir) }
    }
  }

  private fun listRootSlots(): List<FileEntry> {
    val slots = itemsDir.listFiles() ?: return emptyList()
    val out = ArrayList<FileEntry>(slots.size)
    for (slotDir in slots) {
      if (!FsPath.SAFE_SLOT_REGEX.matches(slotDir.name)) continue
      if (FileInfo.isSymlink(slotDir.path) || !FileInfo.isDirectoryNoFollow(slotDir.path)) continue
      if (File(slotDir, STAGING_FILE).exists()) continue
      val meta = readSlotMeta(slotDir) ?: continue
      val payloadItem = resolvePayloadRoot(slotDir, meta) ?: continue
      val safePath = "${FsPath.SAFE_ROOT}${slotDir.name}/${payloadItem.name}"
      val subtitle = meta.origPath.takeIf { it.isNotBlank() }?.let { FsPath.parent(it) }
      toSafeEntry(payloadItem, safePath, subtitle)?.let { out += it }
    }
    return out
  }

  internal fun resolveTarget(safePath: String): ResolvedTarget? {
    if (safePath.isBlank() || safePath.contains('\u0000') || safePath.contains('\\')) return null
    if (!FsPath.isSafe(safePath)) return null
    val norm = FsPath.normalize(safePath)
    if (norm == FsPath.SAFE_ROOT) return ResolvedTarget.VaultRoot

    val rawSub = norm.removePrefix(FsPath.SAFE_ROOT).trim('/')
    if (rawSub.isEmpty()) return ResolvedTarget.VaultRoot
    val segs = rawSub.split('/')
    if (segs.any { !FsPath.isSafeName(it) }) return null

    val canonicalItems = runCatching { itemsDir.canonicalFile }.getOrNull() ?: return null

    if (FsPath.SAFE_SLOT_REGEX.matches(segs[0])) {
      val slotId = segs[0]
      if (segs.size < 2) return null
      val slotDir = File(itemsDir, slotId)
      if (FileInfo.isSymlink(slotDir.path) || !FileInfo.isDirectoryNoFollow(slotDir.path))
        return null
      if (File(slotDir, STAGING_FILE).exists()) return null
      val meta = readSlotMeta(slotDir) ?: return null
      val payloadRoot = resolvePayloadRoot(slotDir, meta) ?: return null
      if (payloadRoot.name != segs[1]) return null

      var cur = payloadRoot
      var curSafe = "${FsPath.SAFE_ROOT}$slotId/${payloadRoot.name}"
      for (idx in 2 until segs.size) {
        val seg = segs[idx]
        val next = File(cur, seg)
        if (FileInfo.isSymlink(next.path)) return null
        if (!next.exists()) {
          return if (idx == segs.lastIndex && FileInfo.isDirectoryNoFollow(cur.path)) {
            val parentCanonical = runCatching { cur.canonicalFile }.getOrNull() ?: return null
            if (!isCanonicalStrictlyInside(canonicalItems, parentCanonical)) return null
            ResolvedTarget.CreatableTarget(
              existingSlot =
                ResolvedTarget.ExistingItem(
                  slotId = slotId,
                  slotDir = slotDir,
                  meta = meta.copy(rootName = payloadRoot.name),
                  physicalFile = cur,
                  safePath = curSafe,
                  isSlotTopLevel = (cur == payloadRoot),
                ),
              childName = seg,
            )
          } else {
            null
          }
        }
        cur = next
        curSafe = "$curSafe/$seg"
      }

      val canonicalCur = runCatching { cur.canonicalFile }.getOrNull() ?: return null
      if (!isCanonicalStrictlyInside(canonicalItems, canonicalCur)) return null
      return ResolvedTarget.ExistingItem(
        slotId = slotId,
        slotDir = slotDir,
        meta = meta.copy(rootName = payloadRoot.name),
        physicalFile = cur,
        safePath = curSafe,
        isSlotTopLevel = (segs.size == 2),
      )
    }

    // Direct path under `safe://<name>` (e.g. from `FsPath.child(FsPath.SAFE_ROOT, name)` in
    // FileOperations).
    if (segs.size == 1) {
      val directName = segs[0]
      findTopLevelSlotByName(directName, canonicalItems)?.let {
        return it
      }
      return ResolvedTarget.CreatableTarget(existingSlot = null, childName = directName)
    }
    val topSlot = findTopLevelSlotByName(segs[0], canonicalItems) ?: return null
    val rewritten = "${topSlot.safePath}/${segs.drop(1).joinToString("/")}"
    return resolveTarget(rewritten)
  }

  private fun findTopLevelSlotByName(
    name: String,
    canonicalItems: File,
  ): ResolvedTarget.ExistingItem? {
    val slots = itemsDir.listFiles() ?: return null
    for (slotDir in slots.sortedBy { it.name }) {
      if (!FsPath.SAFE_SLOT_REGEX.matches(slotDir.name)) continue
      if (FileInfo.isSymlink(slotDir.path) || !FileInfo.isDirectoryNoFollow(slotDir.path)) continue
      if (File(slotDir, STAGING_FILE).exists()) continue
      val meta = readSlotMeta(slotDir) ?: continue
      val payloadRoot = resolvePayloadRoot(slotDir, meta) ?: continue
      if (payloadRoot.name == name) {
        val canonicalCur = runCatching { payloadRoot.canonicalFile }.getOrNull() ?: continue
        if (!isCanonicalStrictlyInside(canonicalItems, canonicalCur)) continue
        return ResolvedTarget.ExistingItem(
          slotId = slotDir.name,
          slotDir = slotDir,
          meta = meta.copy(rootName = payloadRoot.name),
          physicalFile = payloadRoot,
          safePath = "${FsPath.SAFE_ROOT}${slotDir.name}/${payloadRoot.name}",
          isSlotTopLevel = true,
        )
      }
    }
    return null
  }

  private fun resolvePayloadRoot(slotDir: File, meta: SlotMeta): File? {
    val payloadDir = File(slotDir, PAYLOAD_DIR)
    if (FileInfo.isSymlink(payloadDir.path) || !FileInfo.isDirectoryNoFollow(payloadDir.path))
      return null
    if (FsPath.isSafeName(meta.rootName)) {
      val expected = File(payloadDir, meta.rootName)
      if (
        !FileInfo.isSymlink(expected.path) &&
          (FileInfo.isRegularFileNoFollow(expected.path) ||
            FileInfo.isDirectoryNoFollow(expected.path))
      ) {
        return expected
      }
    }
    val single = payloadDir.listFiles()?.singleOrNull() ?: return null
    if (!FsPath.isSafeName(single.name) || FileInfo.isSymlink(single.path)) return null
    if (!FileInfo.isRegularFileNoFollow(single.path) && !FileInfo.isDirectoryNoFollow(single.path))
      return null
    return single
  }

  private fun toSafeEntry(file: File, safePath: String, subtitle: String?): FileEntry? {
    if (FileInfo.isSymlink(file.path)) return null
    val isDir = FileInfo.isDirectoryNoFollow(file.path)
    val isReg = !isDir && FileInfo.isRegularFileNoFollow(file.path)
    if (!isDir && !isReg) return null
    val mode = FileInfo.mode(file.path)
    return FileEntry(
      path = safePath,
      name = file.name,
      isDir = isDir,
      size = if (isDir) 0L else file.length().coerceAtLeast(0L),
      modified = file.lastModified(),
      isHidden = file.name.startsWith("."),
      mode = mode,
      isLink = false,
      subtitle = subtitle,
    )
  }

  private fun writeMetaAtomically(slotDir: File, meta: SlotMeta) {
    val json =
      JSONObject()
        .apply {
          put("v", 1)
          put("rootName", meta.rootName)
          put("origPath", meta.origPath)
          put("addedAtMs", meta.addedAtMs)
          put("origModifiedMs", meta.origModifiedMs)
          put("isDir", meta.isDir)
        }
        .toString()
    val tmp = File(slotDir, "$META_FILE.tmp")
    val dst = File(slotDir, META_FILE)
    FileOutputStream(tmp).use { out ->
      out.write(json.toByteArray(Charsets.UTF_8))
      out.flush()
      runCatching { out.fd.sync() }
    }
    if (!tmp.renameTo(dst)) {
      runCatching { tmp.delete() }
      throw IOException("Couldn't persist Safe Folder metadata")
    }
  }

  private fun readSlotMeta(slotDir: File): SlotMeta? {
    val metaFile = File(slotDir, META_FILE)
    if (FileInfo.isSymlink(metaFile.path) || !FileInfo.isRegularFileNoFollow(metaFile.path))
      return null
    return runCatching {
      val obj = JSONObject(metaFile.readText(Charsets.UTF_8))
      if (obj.optInt("v", 0) != 1) return null
      val rootName = obj.optString("rootName", "")
      if (!FsPath.isSafeName(rootName)) return null
      SlotMeta(
        slotId = slotDir.name,
        rootName = rootName,
        origPath = obj.optString("origPath", ""),
        addedAtMs = obj.optLong("addedAtMs", 0L),
        origModifiedMs = obj.optLong("origModifiedMs", 0L),
        isDir = obj.optBoolean("isDir", false),
      )
    }
      .getOrNull()
  }

  private fun newSlotId(): String {
    val bytes = ByteArray(16)
    for (attempt in 0 until 16) {
      random.nextBytes(bytes)
      val hex =
        buildString(37) {
          append("slot_")
          for (b in bytes) append("%02x".format(b))
        }
      if (!File(itemsDir, hex).exists()) return hex
    }
    throw IOException("Couldn't generate unique Safe Folder slot ID")
  }

  private fun deduplicateNestedSources(paths: List<String>): List<String> {
    val normalized = paths.map { FsPath.normalize(it) }.distinct()
    return normalized.filter { candidate ->
      normalized.none { other -> other != candidate && FsPath.isWithin(other, candidate) }
    }
  }

  private fun deduplicateNestedSafePaths(paths: List<String>): List<String> {
    val normalized = paths.map { FsPath.normalize(it) }.filter { it != FsPath.SAFE_ROOT }.distinct()
    return normalized.filter { candidate ->
      normalized.none { other -> other != candidate && FsPath.isWithin(other, candidate) }
    }
  }

  private inner class StagedOverwriteStream(private val targetFile: File) :
    OutputStream(), AbortableOutputStream {
    private val tempFile =
      File(
        targetFile.parentFile,
        FileOperations.buildTempSiblingName("wf-safe-write", targetFile.name),
      )
    private val raw = FileOutputStream(tempFile)
    private val buffered = raw.buffered(COPY_BUFFER_BYTES)
    private var aborted = false
    private var closed = false

    override fun write(b: Int) {
      if (aborted) throw IOException("Stream aborted")
      buffered.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
      if (aborted) throw IOException("Stream aborted")
      buffered.write(b, off, len)
    }

    override fun flush() {
      if (!aborted && !closed) buffered.flush()
    }

    override fun abort() {
      if (aborted) return
      aborted = true
      closed = true
      runCatching { raw.close() }
      runCatching { tempFile.delete() }
    }

    override fun close() {
      if (closed) {
        if (aborted) runCatching { tempFile.delete() }
        return
      }
      closed = true
      try {
        buffered.flush()
        runCatching { raw.fd.sync() }
        buffered.close()
        if (!aborted) {
          if (!tempFile.renameTo(targetFile)) {
            throw IOException("Couldn't commit ${targetFile.name}")
          }
        }
      } finally {
        if (aborted || tempFile.exists()) {
          runCatching { tempFile.delete() }
        }
      }
    }
  }

  private inner class StagedNewSlotOutputStream(private val rootName: String) :
    OutputStream(), AbortableOutputStream {
    private val slotId = newSlotId()
    private val slotDir = File(itemsDir, slotId)
    private val stagingFile = File(slotDir, STAGING_FILE)
    private val payloadDir = File(slotDir, PAYLOAD_DIR)
    private val targetFile = File(payloadDir, rootName)
    private val raw: FileOutputStream
    private val buffered: OutputStream
    private var aborted = false
    private var closed = false

    init {
      ensureVaultDirs()
      if (!slotDir.mkdirs() || !payloadDir.mkdirs()) {
        throw IOException("Couldn't allocate Safe Folder slot")
      }
      stagingFile.writeText("staging")
      raw = FileOutputStream(targetFile)
      buffered = raw.buffered(COPY_BUFFER_BYTES)
    }

    override fun write(b: Int) {
      if (aborted) throw IOException("Stream aborted")
      buffered.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
      if (aborted) throw IOException("Stream aborted")
      buffered.write(b, off, len)
    }

    override fun flush() {
      if (!aborted && !closed) buffered.flush()
    }

    override fun abort() {
      if (aborted) return
      aborted = true
      closed = true
      runCatching { raw.close() }
      runCatching { FileInfo.deleteTree(slotDir) }
    }

    override fun close() {
      if (closed) {
        if (aborted) runCatching { FileInfo.deleteTree(slotDir) }
        return
      }
      closed = true
      var committed = false
      try {
        buffered.flush()
        runCatching { raw.fd.sync() }
        buffered.close()
        if (!aborted) {
          val now = System.currentTimeMillis()
          writeMetaAtomically(
            slotDir,
            SlotMeta(
              slotId = slotId,
              rootName = rootName,
              origPath = "",
              addedAtMs = now,
              origModifiedMs = now,
              isDir = false,
            ),
          )
          if (stagingFile.exists() && !stagingFile.delete()) {
            throw IOException("Couldn't commit Safe Folder slot")
          }
          committed = true
        }
      } finally {
        if (aborted || !committed) {
          runCatching { FileInfo.deleteTree(slotDir) }
        }
      }
    }
  }
}

/**
 * [FileSystem] adapter exposing [SafeFolderManager] to [FileRepository] and [FileOperations]
 * strictly while [isUnlocked] returns `true`. Fails closed with [SafeFolderLockedException] when
 * locked.
 */
class SafeFileSystem(
  private val manager: SafeFolderManager,
  private val context: Context? = null,
  private val isUnlocked: () -> Boolean,
) : FileSystem {
  private fun requireUnlocked() {
    if (!isUnlocked()) throw SafeFolderLockedException()
  }

  override fun list(path: String): List<FileEntry> {
    requireUnlocked()
    return manager.list(path)
  }

  override fun stat(path: String): FileEntry? {
    requireUnlocked()
    return manager.stat(path)
  }

  override fun mkdir(path: String) {
    requireUnlocked()
    manager.mkdir(path)
  }

  override fun createFile(path: String) {
    requireUnlocked()
    manager.createFile(path)
  }

  override fun delete(path: String) {
    requireUnlocked()
    manager.deletePermanently(path, context)
  }

  override fun rename(path: String, newName: String): String {
    requireUnlocked()
    return manager.rename(path, newName, context)
  }

  override fun openInput(path: String): InputStream {
    requireUnlocked()
    return manager.openInput(path)
  }

  override fun openOutput(path: String): OutputStream {
    requireUnlocked()
    return manager.openOutput(path)
  }
}
