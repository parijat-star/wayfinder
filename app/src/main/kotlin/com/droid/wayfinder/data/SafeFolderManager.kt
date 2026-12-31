// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import android.os.storage.StorageManager
import android.system.Os
import android.system.OsConstants
import androidx.annotation.VisibleForTesting
import androidx.core.content.FileProvider
import com.droid.wayfinder.R
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Thrown when any caller attempts to list, stat, read, or mutate `safe://` while Safe Folder is
 * locked.
 */
class SafeFolderLockedException : IOException("Safe Folder is locked")

/** Thrown when a short `safe://<name>` path matches more than one top-level Safe Folder item. */
class SafeFolderAmbiguousPathException(val itemName: String) :
  IOException("Multiple Safe Folder items are named \"$itemName\"; select a specific item")

/**
 * Thrown when internal or destination storage lacks free space to complete a Safe Folder transfer
 * safely.
 */
class SafeFolderInsufficientSpaceException(
  val requiredBytes: Long,
  val availableBytes: Long,
) : IOException("Not enough storage space to move items safely")

/**
 * Per-item failure detail carried by partial batch exceptions so successful items are never
 * discarded.
 */
data class SafeFolderTransferFailure(
  val sourcePath: String,
  val name: String,
  val reason: String,
)

/**
 * Thrown when a multi-item move/copy into Safe Folder encounters per-item errors or cannot delete
 * one or more original source files after the vault copies were durably committed.
 *
 * Committed vault copies are NEVER rolled back on source-deletion failure; callers MUST still run
 * index cleanup for every entry in [moved] whose original was deleted (or outside
 * [leftoverOriginals]).
 */
class SafeFolderPartialMoveException(
  message: String,
  val moved: List<SafeFolderMovedIn>,
  val leftoverOriginals: List<String>,
  val failures: List<SafeFolderTransferFailure>,
) : IOException(message)

/**
 * Thrown when moving items out of Safe Folder partially succeeds and one or more items fail or
 * cancellation interrupts remaining items.
 */
class SafeFolderPartialMoveOutException(
  message: String,
  val restored: List<SafeFolderMovedOut>,
  val failures: List<SafeFolderTransferFailure>,
  val wasCancelled: Boolean = false,
) : IOException(message)

/** Outcome of moving or copying one item into Safe Folder. */
data class SafeFolderMovedIn(
  val originalPath: String,
  val safePath: String,
  val name: String,
  val isDir: Boolean,
  val copyOnly: Boolean = false,
  val hasSkippedNewOrModifiedFiles: Boolean = false,
  val movedLocalDescendantPaths: List<String> = emptyList(),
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
 * Callers can query or open a `safe_drag` URI ONLY when the exact canonical file was registered
 * during an active user-initiated outbound drag from an unlocked Safe Folder view, and never in
 * write mode.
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
 * Crash-safe, process-wide coordinated app-private vault storing Safe Folder files and folder trees
 * under `<context.filesDir>/safe_folder/items/<slotId>/payload/<rootName>`.
 *
 * Data-safety guarantees:
 * - Single process-wide instance per vault root (via [forContext]) serialized by a single [Mutex]
 *   and shared synchronous lock so multi-window operations and startup recovery can never race.
 * - Streaming SHA-256 verification + `FileDescriptor.sync()` + directory `fsync` before commit.
 * - Manifest-driven post-commit source deletion that re-`lstat`s every file against copied size &
 *   mtime, removes directories bottom-up only when empty, and NEVER deletes a committed vault copy
 *   if deleting an original source fails.
 * - Non-destructive startup recovery that promotes committed payloads if power was lost after
 *   source deletion or between `.meta` rename and `.staging` removal, and sweeps orphaned volume
 *   staging temp files (`.wayfinder-staging/`).
 */
class SafeFolderManager(
  val rootDir: File,
  private val usableSpaceProvider: ((File) -> Long)? = null,
  private val freeSpaceHeadroomBytes: Long = DEFAULT_FREE_HEADROOM_BYTES,
  private val appContext: Context? = null,
) {
  val itemsDir: File = File(rootDir, "items")
  private val random = SecureRandom()
  private val vaultMutex = Mutex()
  private val activeSlotIds = ConcurrentHashMap.newKeySet<String>()
  private val activeStagingFileNames = ConcurrentHashMap.newKeySet<String>()
  private val recoveryDone = AtomicBoolean(false)
  private val _vaultChangeSeq = MutableStateFlow(0L)
  /**
   * Monotonic revision counter bumped whenever vault contents change (for cross-window refresh).
   */
  val vaultChangeSeq: StateFlow<Long> = _vaultChangeSeq.asStateFlow()

  private fun notifyVaultChanged() {
    _vaultChangeSeq.value = _vaultChangeSeq.value + 1L
  }

  companion object {
    const val VAULT_DIR_NAME = "safe_folder"
    const val VOLUME_STAGING_DIR_NAME = ".wayfinder-staging"
    /**
     * Single encrypted archive entry name inside exported backup ZIPs so no real filenames leak
     * (N3).
     */
    const val EXPORT_INNER_ARCHIVE_NAME = "vault.zip"
    internal const val RECOVERED_INCOMPLETE_FALLBACK_LABEL = "Recovered — may be incomplete"
    const val DEFAULT_FREE_HEADROOM_BYTES = 256L * 1024L * 1024L // 256 MiB minimum reserve on /data
    private const val PARTITION_RESERVE_PERCENT_DIVISOR = 50L // 2% of partition capacity
    private const val BLOCK_OVERHEAD_PER_ENTRY_BYTES = 4096L
    private const val STREAM_SPACE_CHECK_INTERVAL_BYTES = 1024L * 1024L // 1 MiB
    private const val META_FILE = ".meta"
    private const val STAGING_FILE = ".staging"
    private const val PAYLOAD_DIR = "payload"
    private const val EXPORT_TEMP_PREFIX = ".export_tmp_"
    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val MAX_FILE_COPY_RETRIES = 3
    private const val MAX_RESTORE_DISAMBIGUATIONS = 10_000
    private const val MAX_EXPORT_NAME_DISAMBIGUATIONS = 10_000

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

    private val STANDARD_TOP_LEVEL_FOLDER_NAMES =
      setOf(
        "dcim",
        "download",
        "downloads",
        "documents",
        "pictures",
        "movies",
        "music",
        "podcasts",
        "recordings",
        "alarms",
        "notifications",
        "ringtones",
        "audiobooks",
      )

    private val APP_PRIVATE_SAFE_FOLDER_REGEX =
      Regex(
        "^/data/(?:data|user/\\d+|user_de/\\d+)/[^/]+/files/safe_folder(?:/.*)?$",
      )

    private val instances = ConcurrentHashMap<String, SafeFolderManager>()
    private val registeredVaultRoots = ConcurrentHashMap.newKeySet<String>()

    /** Returns the single process-wide [SafeFolderManager] for [context]'s private vault root. */
    fun forContext(context: Context): SafeFolderManager {
      val appCtx = context.applicationContext ?: context
      val dir = File(appCtx.filesDir, VAULT_DIR_NAME)
      val key = runCatching { dir.canonicalPath }.getOrDefault(FsPath.normalize(dir.path))
      return instances.computeIfAbsent(key) {
        SafeFolderManager(
          rootDir = dir,
          appContext = appCtx,
        )
      }
    }

    @VisibleForTesting
    internal fun clearInstancesForTesting() {
      instances.clear()
      registeredVaultRoots.clear()
    }

    /**
     * Returns true if [path] is inside Safe Folder (`safe://...` or Wayfinder's private
     * `<filesDir>/safe_folder/...`) and MUST NEVER be indexed in `DirectoryIndex`, `RecentFiles`,
     * `Marks`, `Pins`, widgets, shortcuts, or `BooklightAppSearch`.
     *
     * Does NOT falsely exclude ordinary user folders named `safe_folder` in shared storage.
     */
    fun isExcludedFromIndexes(path: String, appFilesDir: File? = null): Boolean {
      if (path.isBlank() || path.contains('\u0000')) return true
      if (FsPath.isSafe(path)) return true
      val norm = FsPath.normalize(path)
      if (APP_PRIVATE_SAFE_FOLDER_REGEX.matches(norm)) return true
      if (appFilesDir != null) {
        val safePhys = FsPath.normalize(File(appFilesDir, VAULT_DIR_NAME).path)
        if (FsPath.isWithin(safePhys, norm)) return true
        val safeCanon = runCatching { File(appFilesDir, VAULT_DIR_NAME).canonicalPath }.getOrNull()
        if (safeCanon != null && FsPath.isWithin(FsPath.normalize(safeCanon), norm)) return true
      }
      for (registered in registeredVaultRoots) {
        if (FsPath.isWithin(registered, norm)) return true
      }
      return false
    }

    /**
     * True when [path] is a direct top-level standard media/user folder directly beneath a storage
     * volume root (e.g. `/storage/emulated/0/DCIM` or `/storage/emulated/0/Download`), warranting
     * an explicit confirmation prompt before moving the entire folder into Safe Folder.
     */
    fun isStandardTopLevelFolder(path: String, validLocalRoots: Collection<String>): Boolean {
      if (!FsPath.isLocalFile(path)) return false
      val norm = FsPath.normalize(path)
      val parent = FsPath.parent(norm) ?: return false
      val nameLower = FsPath.name(norm).lowercase(Locale.ROOT)
      if (nameLower !in STANDARD_TOP_LEVEL_FOLDER_NAMES) return false
      return validLocalRoots.any { root ->
        val normRoot = FsPath.normalize(root)
        parent == normRoot ||
          runCatching {
              File(parent).canonicalPath == File(normRoot).canonicalPath
            }
            .getOrDefault(false)
      }
    }

    /**
     * True when [path] is `<volumeRoot>/Android` or any descendant (`Android/data`, `Android/obb`,
     * `Android/media`), which belongs to other apps and must never be moved into or restored onto.
     */
    internal fun isUnderVolumeAndroidDir(
      path: String,
      validLocalRoots: Collection<String>,
    ): Boolean {
      if (!FsPath.isLocalFile(path)) return false
      val norm = FsPath.normalize(path)
      val canonCandidate = runCatching {
        File(norm).canonicalPath
      }
        .getOrNull()
        ?.let { FsPath.normalize(it) }
      for (root in validLocalRoots) {
        val normRoot = FsPath.normalize(root)
        val androidPrefix = "${normRoot.trimEnd('/')}/Android"
        if (equalsOrWithinIgnoreCaseSegment(androidPrefix, norm)) return true
        val canonRoot = runCatching {
          File(normRoot).canonicalPath
        }
          .getOrNull()
          ?.let { FsPath.normalize(it) }
        if (canonRoot != null && canonCandidate != null) {
          val canonAndroid = "${canonRoot.trimEnd('/')}/Android"
          if (equalsOrWithinIgnoreCaseSegment(canonAndroid, canonCandidate)) return true
        }
      }
      return false
    }

    private fun equalsOrWithinIgnoreCaseSegment(
      androidDirPath: String,
      candidateNorm: String,
    ): Boolean {
      val parent = androidDirPath.substringBeforeLast('/')
      val parentSlash = if (parent.isEmpty()) "/" else "$parent/"
      if (!candidateNorm.startsWith(parentSlash)) return false
      val rest = candidateNorm.removePrefix(parentSlash)
      val firstSeg = rest.substringBefore('/')
      return firstSeg.equals("Android", ignoreCase = true)
    }

    private fun resolveExistingAncestor(dir: File): File? {
      var probe: File? = dir
      while (probe != null && !probe.exists()) {
        probe = probe.parentFile
      }
      return probe
    }

    private fun defaultUsableSpace(dir: File, ctx: Context?): Long {
      val existing = resolveExistingAncestor(dir) ?: return Long.MAX_VALUE
      if (ctx != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val allocatable = runCatching {
          val sm = ctx.getSystemService(StorageManager::class.java)
          if (sm != null) {
            val uuid = sm.getUuidForPath(existing)
            sm.getAllocatableBytes(uuid)
          } else null
        }
          .getOrNull()
        if (allocatable != null && allocatable > 0L) return allocatable
      }
      val statAvailable = runCatching {
        val stat = StatFs(existing.path)
        if (stat.totalBytes > 0L) stat.availableBytes else null
      }
        .getOrNull()
      return statAvailable ?: existing.usableSpace.takeIf { it > 0L } ?: Long.MAX_VALUE
    }

    private fun defaultPartitionTotalBytes(dir: File): Long {
      val existing = resolveExistingAncestor(dir) ?: return 0L
      val statTotal = runCatching {
        val stat = StatFs(existing.path)
        if (stat.totalBytes > 0L) stat.totalBytes else null
      }
        .getOrNull()
      return statTotal ?: existing.totalSpace.coerceAtLeast(0L)
    }

    internal fun fsyncDirectory(dir: File) {
      if (!dir.isDirectory) return
      val syncedOs = runCatching {
        val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
        try {
          Os.fsync(fd)
        } finally {
          runCatching { Os.close(fd) }
        }
      }
        .isSuccess
      if (!syncedOs) {
        runCatching {
          FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { ch ->
            ch.force(true)
          }
        }
      }
    }
  }

  internal data class SlotMeta(
    val slotId: String,
    val rootName: String,
    val origPath: String,
    val addedAtMs: Long,
    val origModifiedMs: Long,
    val isDir: Boolean,
    val itemOrigins: Map<String, String> = emptyMap(),
    val recoveredIncomplete: Boolean = false,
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

    /** Short `safe://<name>` matched more than one top-level slot; operations must fail closed. */
    data class Ambiguous(val name: String) : ResolvedTarget
  }

  init {
    ensureVaultDirs()
    registeredVaultRoots += FsPath.normalize(rootDir.path)
    runCatching { rootDir.canonicalPath }
      .getOrNull()
      ?.let { registeredVaultRoots += FsPath.normalize(it) }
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

  /**
   * Non-destructive startup recovery (runs at most once per process unless [force] is true).
   *
   * - Serialized via [vaultMutex.tryLock] so recovery never races with live transfers or mutators
   *   (N7) and skips cleanly if a transfer already holds the vault lock.
   * - Never touches slots currently owned by active transfers ([activeSlotIds]).
   * - Skips slots whose local origin storage volume is currently unmounted so unmounted SD cards
   *   never cause false promotion or deletion (N4).
   * - Cleanly promotes a `.staging` slot ONLY when `.meta` is present OR `.staging` carries a
   *   verified SHA-256 manifest that re-verifies on disk; otherwise, if the original is gone on a
   *   mounted volume, preserves the payload labeled
   *   [R.string.safe_folder_recovered_incomplete_label] rather than deleting user data or
   *   disguising a potentially truncated copy as normal (N4).
   * - Deletes genuinely incomplete `.staging` slots whose original still exists on a mounted volume
   *   (or empty slots).
   * - Sweeps orphaned vault-internal temp files (`.export_tmp_*`, `.wf-safe-write-*`) and
   *   `<storageRoot>/.wayfinder-staging/` fragments.
   */
  fun recoverIncompleteTransfers(
    knownStorageRoots: Collection<String> = emptyList(),
    force: Boolean = false,
  ) {
    if (!vaultMutex.tryLock()) return
    try {
      if (!force && !recoveryDone.compareAndSet(false, true)) return
      ensureVaultDirs()
      sweepOrphanExportTemps()

      val mountedRoots = buildMountedRootSet(knownStorageRoots)
      val children = itemsDir.listFiles().orEmpty()
      for (slotDir in children) {
        val name = slotDir.name
        if (name in activeSlotIds) continue
        if (FileInfo.isSymlink(slotDir.path)) {
          runCatching { slotDir.delete() }
          continue
        }
        if (!FsPath.SAFE_SLOT_REGEX.matches(name)) {
          // Remove stray temp files directly in itemsDir if any.
          if (name.startsWith(".wf-safe-") || name.endsWith(".tmp")) {
            runCatching { FileInfo.deleteTree(slotDir) }
          }
          continue
        }

        // Sweep orphaned temp files inside the slot (e.g. .meta.tmp, .staging.tmp, .substage_*,
        // .wf-safe-write-*).
        sweepOrphanTempsInSlot(slotDir)

        val staging = File(slotDir, STAGING_FILE)
        val payload = File(slotDir, PAYLOAD_DIR)
        val payloadEntries =
          if (payload.isDirectory && !FileInfo.isSymlink(payload.path)) {
            payload
              .listFiles()
              ?.filter { FsPath.isSafeName(it.name) && !FileInfo.isSymlink(it.path) }
              .orEmpty()
          } else emptyList()
        val hasPayloadItem = payloadEntries.isNotEmpty()
        val validMeta = readSlotMeta(slotDir)

        when {
          !hasPayloadItem -> {
            // Nothing in payload: safe to remove empty/aborted slot directory.
            if (staging.exists() || validMeta == null) {
              FileInfo.deleteTree(slotDir)
              fsyncDirectory(itemsDir)
            }
          }
          staging.exists() && validMeta != null -> {
            // Power loss between .meta commit and .staging unlink: payload + meta are verified &
            // complete -> PROMOTE!
            runCatching { staging.delete() }
            fsyncDirectory(slotDir)
          }
          staging.exists() && validMeta == null -> {
            val stagingInfo = readStagingMarker(staging)
            if (stagingInfo == null) {
              // Legacy/incomplete .staging marker without valid JSON metadata: original was never
              // deleted -> safe to sweep.
              FileInfo.deleteTree(slotDir)
              fsyncDirectory(itemsDir)
              continue
            }

            val isLocalOrig =
              stagingInfo.origPath.isNotBlank() && FsPath.isLocalFile(stagingInfo.origPath)
            if (isLocalOrig) {
              val originMounted =
                isOriginVolumeMountedForRecovery(
                  originVolumeRoot = stagingInfo.originVolumeRoot,
                  origPath = stagingInfo.origPath,
                  knownStorageRoots = knownStorageRoots,
                  mountedRoots = mountedRoots,
                )
              if (!originMounted) {
                // Origin volume (e.g. SD card) is not currently mounted: state is unknown -> skip!
                continue
              }
            }

            val origLocalExists =
              isLocalOrig &&
                (File(stagingInfo.origPath).exists() || FileInfo.isSymlink(stagingInfo.origPath))
            val payloadVerified =
              stagingInfo.verified && verifyPayloadAgainstStagingManifest(payload, stagingInfo)

            when {
              stagingInfo.copyOnly -> {
                if (payloadVerified) {
                  val payloadRoot = payloadEntries.first()
                  val promotedMeta =
                    SlotMeta(
                      slotId = name,
                      rootName = payloadRoot.name,
                      origPath = stagingInfo.origPath,
                      addedAtMs = System.currentTimeMillis(),
                      origModifiedMs =
                        stagingInfo.origModifiedMs.takeIf { it > 0L } ?: payloadRoot.lastModified(),
                      isDir = FileInfo.isDirectoryNoFollow(payloadRoot.path),
                      recoveredIncomplete = false,
                    )
                  runCatching {
                    writeMetaAtomically(slotDir, promotedMeta)
                    staging.delete()
                    fsyncDirectory(slotDir)
                  }
                } else {
                  // Incomplete copyOnly staging: original untouched -> safe to delete.
                  FileInfo.deleteTree(slotDir)
                  fsyncDirectory(itemsDir)
                }
              }
              origLocalExists -> {
                // Incomplete move staging whose original still exists on mounted volume -> safe to
                // delete.
                FileInfo.deleteTree(slotDir)
                fsyncDirectory(itemsDir)
              }
              isLocalOrig && !origLocalExists -> {
                // Original is gone on a mounted volume: promote cleanly ONLY if verified manifest
                // re-verifies;
                // otherwise preserve the payload labeled "Recovered — may be incomplete" (N4).
                val payloadRoot = payloadEntries.first()
                val promotedMeta =
                  SlotMeta(
                    slotId = name,
                    rootName = payloadRoot.name,
                    origPath = stagingInfo.origPath,
                    addedAtMs = System.currentTimeMillis(),
                    origModifiedMs =
                      stagingInfo.origModifiedMs.takeIf { it > 0L } ?: payloadRoot.lastModified(),
                    isDir = FileInfo.isDirectoryNoFollow(payloadRoot.path),
                    recoveredIncomplete = !payloadVerified,
                  )
                runCatching {
                  writeMetaAtomically(slotDir, promotedMeta)
                  staging.delete()
                  fsyncDirectory(slotDir)
                }
              }
              else -> {
                // Remote/non-local origin: promote cleanly if verified, else delete incomplete
                // staging.
                if (payloadVerified) {
                  val payloadRoot = payloadEntries.first()
                  val promotedMeta =
                    SlotMeta(
                      slotId = name,
                      rootName = payloadRoot.name,
                      origPath = stagingInfo.origPath,
                      addedAtMs = System.currentTimeMillis(),
                      origModifiedMs =
                        stagingInfo.origModifiedMs.takeIf { it > 0L } ?: payloadRoot.lastModified(),
                      isDir = FileInfo.isDirectoryNoFollow(payloadRoot.path),
                      recoveredIncomplete = false,
                    )
                  runCatching {
                    writeMetaAtomically(slotDir, promotedMeta)
                    staging.delete()
                    fsyncDirectory(slotDir)
                  }
                } else {
                  FileInfo.deleteTree(slotDir)
                  fsyncDirectory(itemsDir)
                }
              }
            }
          }
          !staging.exists() && validMeta == null && hasPayloadItem -> {
            // Power loss dropped .meta on a slot without a verifiable manifest -> preserve data
            // labeled incomplete!
            val payloadRoot = payloadEntries.first()
            val recoveredMeta =
              SlotMeta(
                slotId = name,
                rootName = payloadRoot.name,
                origPath = "",
                addedAtMs = System.currentTimeMillis(),
                origModifiedMs = payloadRoot.lastModified(),
                isDir = FileInfo.isDirectoryNoFollow(payloadRoot.path),
                recoveredIncomplete = true,
              )
            runCatching {
              writeMetaAtomically(slotDir, recoveredMeta)
              fsyncDirectory(slotDir)
            }
          }
        }
      }
      sweepVolumeStagingDirs(knownStorageRoots)
    } finally {
      vaultMutex.unlock()
    }
  }

  private fun sweepOrphanExportTemps() {
    val kids = rootDir.listFiles() ?: return
    for (kid in kids) {
      if (kid.name.startsWith(EXPORT_TEMP_PREFIX) && kid.name.endsWith(".zip")) {
        if (kid.name !in activeStagingFileNames) {
          runCatching { FileInfo.deleteTree(kid) }
        }
      }
    }
  }

  /**
   * Sweeps orphaned temp restore fragments left in `<volumeRoot>/.wayfinder-staging/` after a
   * crash.
   */
  fun sweepVolumeStagingDirs(knownStorageRoots: Collection<String>) {
    for (root in knownStorageRoots) {
      if (!FsPath.isLocalFile(root)) continue
      val stagingDir = File(FsPath.normalize(root), VOLUME_STAGING_DIR_NAME)
      if (!stagingDir.isDirectory || FileInfo.isSymlink(stagingDir.path)) continue
      val kids = stagingDir.listFiles() ?: continue
      for (kid in kids) {
        if (kid.name == ".nomedia") continue
        if (kid.name in activeStagingFileNames) continue
        if (kid.name.startsWith("stage_") && kid.name.endsWith(".tmp")) {
          runCatching { FileInfo.deleteTree(kid) }
        }
      }
    }
  }

  private fun sweepOrphanTempsInSlot(slotDir: File) {
    val topKids = slotDir.listFiles().orEmpty()
    for (kid in topKids) {
      if (
        kid.name == "$META_FILE.tmp" ||
          kid.name == "$STAGING_FILE.tmp" ||
          kid.name.startsWith(".substage_")
      ) {
        runCatching { FileInfo.deleteTree(kid) }
      }
    }
    val payloadDir = File(slotDir, PAYLOAD_DIR)
    if (!payloadDir.isDirectory || FileInfo.isSymlink(payloadDir.path)) return
    sweepOrphanWriteTempsRecursive(payloadDir, depth = 0)
  }

  private fun sweepOrphanWriteTempsRecursive(dir: File, depth: Int) {
    if (depth > FsPath.MAX_DEPTH) return
    val kids = dir.listFiles() ?: return
    for (kid in kids) {
      if (FileInfo.isSymlink(kid.path)) continue
      if (kid.name.startsWith(".wf-safe-write-") && kid.name.endsWith(".tmp")) {
        if (kid.name !in activeStagingFileNames) {
          runCatching { FileInfo.deleteTree(kid) }
        }
      } else if (FileInfo.isDirectoryNoFollow(kid.path)) {
        sweepOrphanWriteTempsRecursive(kid, depth + 1)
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
   * ambiguous short names, or invalid `safe://` paths.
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
    if (target.isSlotTopLevel) {
      return target.meta.origPath.takeIf { it.isNotBlank() }
    }
    val prefix = "${FsPath.SAFE_ROOT}${target.slotId}/${target.meta.rootName}"
    val rel = FsPath.normalize(safePath).removePrefix(prefix).trim('/')
    // Check explicit per-item origin recorded for single-phase subfolder moves (M6) first.
    if (rel.isNotEmpty()) {
      target.meta.itemOrigins[rel]
        ?.takeIf { it.isNotBlank() }
        ?.let {
          return it
        }
      // Check nearest recorded ancestor origin inside itemOrigins (for children of a folder moved
      // into a subfolder).
      var ancestorRel = rel
      while (ancestorRel.contains('/')) {
        ancestorRel = ancestorRel.substringBeforeLast('/')
        val ancOrig = target.meta.itemOrigins[ancestorRel]?.takeIf { it.isNotBlank() }
        if (ancOrig != null) {
          val tail = rel.removePrefix("$ancestorRel/")
          return "${ancOrig.trimEnd('/')}/$tail"
        }
      }
    }
    val baseOrig = target.meta.origPath.takeIf { it.isNotBlank() } ?: return null
    return if (rel.isEmpty()) baseOrig else "${baseOrig.trimEnd('/')}/$rel"
  }

  fun list(safePath: String): List<FileEntry> {
    return when (val target = resolveTarget(safePath)) {
      null,
      is ResolvedTarget.CreatableTarget -> throw IOException("This folder no longer exists")
      is ResolvedTarget.Ambiguous -> throw SafeFolderAmbiguousPathException(target.name)
      ResolvedTarget.VaultRoot -> listRootSlots()
      is ResolvedTarget.ExistingItem -> {
        if (!FileInfo.isDirectoryNoFollow(target.physicalFile.path)) {
          throw IOException("Not a folder")
        }
        val children =
          target.physicalFile.listFiles() ?: throw IOException("Can't read Safe Folder contents")
        val out = ArrayList<FileEntry>(children.size)
        for (child in children) {
          if (child.name.startsWith(".wf-safe-write-") && child.name.endsWith(".tmp")) continue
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
      is ResolvedTarget.Ambiguous -> throw SafeFolderAmbiguousPathException(target.name)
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
            slotSubtitle(target.meta)
          } else null
        toSafeEntry(target.physicalFile, target.safePath, subtitle)
      }
    }
  }

  /**
   * Moves (or copies when [copyOnly] is true) local or repository-backed files and folder trees
   * into Safe Folder (either at [FsPath.SAFE_ROOT] or directly inside an existing Safe Folder
   * subfolder [targetSafeDir] in a single staged transaction).
   *
   * Safety invariants:
   * - Guarded process-wide by [vaultMutex].
   * - Every copied file is flushed, `fd.sync()`'d, and re-read to verify exact byte count and
   *   SHA-256.
   * - Slot directory entries are `fsync`'d after `.meta` commit and `.staging` removal.
   * - Once committed into the vault, a slot is **NEVER** deleted if original source cleanup fails.
   * - Source deletion iterates ONLY the manifest of copied files (verifying each file's size &
   *   mtime haven't changed since copying) and removes directories bottom-up only when empty.
   * - If any items fail or leave undeleted originals, throws [SafeFolderPartialMoveException]
   *   carrying every succeeded [SafeFolderMovedIn] so callers never discard partial progress.
   */
  suspend fun moveIntoSafeFolder(
    sources: List<String>,
    validLocalOriginRoots: Collection<String>,
    repo: FileRepository? = null,
    targetSafeDir: String = FsPath.SAFE_ROOT,
    copyOnly: Boolean = false,
    onProgress: (doneItems: Int, totalItems: Int, currentName: String) -> Unit = { _, _, _ -> },
  ): List<SafeFolderMovedIn> = vaultMutex.withLock {
    if (sources.isEmpty()) return@withLock emptyList()
    ensureVaultDirs()

    val normTargetDir =
      FsPath.normalize(targetSafeDir).let { if (FsPath.isSafe(it)) it else FsPath.SAFE_ROOT }
    val subfolderTarget: ResolvedTarget.ExistingItem? =
      if (normTargetDir == FsPath.SAFE_ROOT) {
        null
      } else {
        when (val resolved = resolveTarget(normTargetDir)) {
          is ResolvedTarget.ExistingItem -> {
            if (!FileInfo.isDirectoryNoFollow(resolved.physicalFile.path)) {
              throw IOException("Destination inside Safe Folder is not a folder")
            }
            resolved
          }
          is ResolvedTarget.Ambiguous -> throw SafeFolderAmbiguousPathException(resolved.name)
          else -> throw IOException("Destination folder inside Safe Folder no longer exists")
        }
      }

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
    val failures = ArrayList<SafeFolderTransferFailure>()
    var totalRequiredBytes = 0L

    for (src in distinctSources) {
      currentCoroutineContext().ensureActive()
      try {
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
          totalRequiredBytes =
            saturatingAdd(totalRequiredBytes, metrics.requiredBytesWithOverhead())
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
          totalRequiredBytes =
            saturatingAdd(totalRequiredBytes, metrics.requiredBytesWithOverhead())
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
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        if (distinctSources.size == 1) throw e
        failures +=
          SafeFolderTransferFailure(
            sourcePath = src,
            name = FsPath.name(src).ifBlank { src },
            reason = e.message ?: "Failed to prepare item",
          )
      }
    }

    if (prepared.isEmpty()) {
      if (failures.isNotEmpty()) {
        throw SafeFolderPartialMoveException(
          message = failures.first().reason,
          moved = emptyList(),
          leftoverOriginals = emptyList(),
          failures = failures,
        )
      }
      return@withLock emptyList()
    }

    checkFreeSpace(itemsDir, totalRequiredBytes, includeVaultHeadroom = true)

    val moved = ArrayList<SafeFolderMovedIn>(prepared.size)
    val leftoverOriginals = ArrayList<String>()

    for ((index, item) in prepared.withIndex()) {
      currentCoroutineContext().ensureActive()
      onProgress(index, prepared.size, item.name)

      if (subfolderTarget == null) {
        // Top-level slot transfer.
        val slotId = newSlotId()
        val slotDir = File(itemsDir, slotId)
        val stagingFile = File(slotDir, STAGING_FILE)
        val payloadDir = File(slotDir, PAYLOAD_DIR)
        val dstRoot = File(payloadDir, item.name)
        var committed = false

        activeSlotIds += slotId
        try {
          if (!slotDir.mkdirs() || !payloadDir.mkdirs()) {
            throw IOException("Couldn't allocate Safe Folder storage slot")
          }
          val originVolumeRoot =
            if (item.isLocal) {
              findMatchingLocalRoot(item.rawPath, validLocalOriginRoots)
            } else ""
          writeStagingMarkerAtomically(
            slotDir = slotDir,
            info =
              StagingMarkerInfo(
                rootName = item.name,
                origPath = item.rawPath,
                originVolumeRoot = originVolumeRoot,
                origModifiedMs = item.origModifiedMs,
                isDir = item.isDir,
                copyOnly = copyOnly,
                verified = false,
                manifest = emptyList(),
              ),
          )
          fsyncDirectory(itemsDir)

          val manifestFiles = ArrayList<CopiedFileManifestEntry>()
          val manifestDirsBottomUp = ArrayList<File>()
          val repoManifestFiles = ArrayList<CopiedRepoFileManifestEntry>()
          val repoManifestDirsBottomUp = ArrayList<String>()
          if (item.isLocal) {
            copyLocalTreeWithSha256Sync(
              src = item.localFile!!,
              dst = dstRoot,
              depth = 0,
              copiedFiles = manifestFiles,
              copiedDirsBottomUp = manifestDirsBottomUp,
            )
          } else {
            copyRepoTreeWithSha256Sync(
              repo = repo!!,
              srcPath = item.rawPath,
              isDir = item.isDir,
              expectedSize = if (item.isDir) -1L else item.metrics.totalBytes,
              modifiedMs = item.origModifiedMs,
              dst = dstRoot,
              depth = 0,
              copiedFiles = repoManifestFiles,
              copiedDirsBottomUp = repoManifestDirsBottomUp,
            )
          }

          // Verify every written file matches its SHA-256 and byte count after fsync.
          verifyManifestFilesOnDisk(manifestFiles)
          if (!item.isLocal) {
            val dstMetrics = measureLocalTreeNoFollow(dstRoot, depth = 0)
            if (
              dstMetrics.fileCount != item.metrics.fileCount ||
                dstMetrics.dirCount != item.metrics.dirCount
            ) {
              throw IOException("Integrity verification failed while copying ${item.name}")
            }
          }

          // Record the verified SHA-256 manifest in .staging BEFORE committing .meta (N4).
          val verifiedManifest =
            if (item.isLocal) {
              manifestFiles.map { entry ->
                VerifiedFileEntry(
                  relPath = relativePayloadPath(payloadDir, entry.dstFile),
                  size = entry.size,
                  sha256Hex = bytesToHex(entry.sha256),
                )
              }
            } else {
              repoManifestFiles.map { entry ->
                VerifiedFileEntry(
                  relPath = relativePayloadPath(payloadDir, entry.dstFile),
                  size = entry.size,
                  sha256Hex = bytesToHex(entry.sha256),
                )
              }
            }
          writeStagingMarkerAtomically(
            slotDir = slotDir,
            info =
              StagingMarkerInfo(
                rootName = item.name,
                origPath = item.rawPath,
                originVolumeRoot = originVolumeRoot,
                origModifiedMs = item.origModifiedMs,
                isDir = item.isDir,
                copyOnly = copyOnly,
                verified = true,
                manifest = verifiedManifest,
              ),
          )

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
          fsyncDirectory(slotDir)
          committed = true

          // Committed! NEVER roll back slotDir from this point onward (C1).
          var skippedNewOrModified = false
          if (!copyOnly) {
            if (item.isLocal) {
              val cleanup = deleteLocalSourcesFromManifest(manifestFiles, manifestDirsBottomUp)
              skippedNewOrModified = cleanup.skippedNewOrModified
              if (cleanup.failedToDeletePaths.isNotEmpty()) {
                leftoverOriginals += cleanup.failedToDeletePaths
              }
            } else {
              val cleanup =
                deleteRepoSourcesFromManifest(
                  repo = repo!!,
                  manifestFiles = repoManifestFiles,
                  manifestDirsBottomUp = repoManifestDirsBottomUp,
                )
              skippedNewOrModified = cleanup.skippedNewOrModified
              if (cleanup.failedToDeletePaths.isNotEmpty()) {
                leftoverOriginals += cleanup.failedToDeletePaths
              }
            }
          }

          moved +=
            SafeFolderMovedIn(
              originalPath = item.rawPath,
              safePath = "${FsPath.SAFE_ROOT}$slotId/${item.name}",
              name = item.name,
              isDir = item.isDir,
              copyOnly = copyOnly,
              hasSkippedNewOrModifiedFiles = skippedNewOrModified,
              movedLocalDescendantPaths =
                if (item.isLocal && item.isDir && !copyOnly) {
                  manifestFiles.map { it.srcFile.path }
                } else {
                  emptyList()
                },
            )
        } catch (e: CancellationException) {
          if (!committed) runCatching { FileInfo.deleteTree(slotDir) }
          throw e
        } catch (t: Throwable) {
          if (!committed) {
            runCatching { FileInfo.deleteTree(slotDir) }
          }
          failures +=
            SafeFolderTransferFailure(
              sourcePath = item.rawPath,
              name = item.name,
              reason = t.message ?: "Failed to move ${item.name}",
            )
        } finally {
          activeSlotIds -= slotId
        }
      } else {
        // Single-phase direct subfolder transfer into existing slot (M6).
        val parentSlotId = subfolderTarget.slotId
        val substageName = ".substage_${randomHex(12)}"
        val substageDir = File(subfolderTarget.slotDir, substageName)
        val substagePayload = File(substageDir, item.name)
        var committed = false

        activeSlotIds += parentSlotId
        try {
          if (!substageDir.mkdirs()) {
            throw IOException("Couldn't allocate Safe Folder staging folder")
          }
          val manifestFiles = ArrayList<CopiedFileManifestEntry>()
          val manifestDirsBottomUp = ArrayList<File>()
          val repoManifestFiles = ArrayList<CopiedRepoFileManifestEntry>()
          val repoManifestDirsBottomUp = ArrayList<String>()
          if (item.isLocal) {
            copyLocalTreeWithSha256Sync(
              src = item.localFile!!,
              dst = substagePayload,
              depth = 0,
              copiedFiles = manifestFiles,
              copiedDirsBottomUp = manifestDirsBottomUp,
            )
          } else {
            copyRepoTreeWithSha256Sync(
              repo = repo!!,
              srcPath = item.rawPath,
              isDir = item.isDir,
              expectedSize = if (item.isDir) -1L else item.metrics.totalBytes,
              modifiedMs = item.origModifiedMs,
              dst = substagePayload,
              depth = 0,
              copiedFiles = repoManifestFiles,
              copiedDirsBottomUp = repoManifestDirsBottomUp,
            )
          }
          verifyManifestFilesOnDisk(manifestFiles)
          if (!item.isLocal) {
            val dstMetrics = measureLocalTreeNoFollow(substagePayload, depth = 0)
            if (
              dstMetrics.fileCount != item.metrics.fileCount ||
                dstMetrics.dirCount != item.metrics.dirCount
            ) {
              throw IOException("Integrity verification failed while copying ${item.name}")
            }
          }

          val destChild = allocateCollisionFreeDestination(subfolderTarget.physicalFile, item.name)
          if (!substagePayload.renameTo(destChild)) {
            throw IOException("Couldn't commit ${item.name} into Safe Folder subfolder")
          }
          fsyncDirectory(subfolderTarget.physicalFile)
          runCatching { FileInfo.deleteTree(substageDir) }

          val childSafePath = "${subfolderTarget.safePath.trimEnd('/')}/${destChild.name}"
          val slotPrefix = "${FsPath.SAFE_ROOT}$parentSlotId/${subfolderTarget.meta.rootName}"
          val relInSlot = childSafePath.removePrefix(slotPrefix).trim('/')
          if (relInSlot.isNotEmpty()) {
            val latestMeta = readSlotMeta(subfolderTarget.slotDir) ?: subfolderTarget.meta
            val updatedOrigins =
              LinkedHashMap(latestMeta.itemOrigins).apply {
                put(relInSlot, item.rawPath)
              }
            writeMetaAtomically(
              subfolderTarget.slotDir,
              latestMeta.copy(itemOrigins = updatedOrigins),
            )
          }
          committed = true

          var skippedNewOrModified = false
          if (!copyOnly) {
            if (item.isLocal) {
              val cleanup = deleteLocalSourcesFromManifest(manifestFiles, manifestDirsBottomUp)
              skippedNewOrModified = cleanup.skippedNewOrModified
              if (cleanup.failedToDeletePaths.isNotEmpty()) {
                leftoverOriginals += cleanup.failedToDeletePaths
              }
            } else {
              val cleanup =
                deleteRepoSourcesFromManifest(
                  repo = repo!!,
                  manifestFiles = repoManifestFiles,
                  manifestDirsBottomUp = repoManifestDirsBottomUp,
                )
              skippedNewOrModified = cleanup.skippedNewOrModified
              if (cleanup.failedToDeletePaths.isNotEmpty()) {
                leftoverOriginals += cleanup.failedToDeletePaths
              }
            }
          }

          moved +=
            SafeFolderMovedIn(
              originalPath = item.rawPath,
              safePath = childSafePath,
              name = destChild.name,
              isDir = item.isDir,
              copyOnly = copyOnly,
              hasSkippedNewOrModifiedFiles = skippedNewOrModified,
              movedLocalDescendantPaths =
                if (item.isLocal && item.isDir && !copyOnly) {
                  manifestFiles.map { it.srcFile.path }
                } else {
                  emptyList()
                },
            )
        } catch (e: CancellationException) {
          if (!committed) runCatching { FileInfo.deleteTree(substageDir) }
          throw e
        } catch (t: Throwable) {
          if (!committed) runCatching { FileInfo.deleteTree(substageDir) }
          failures +=
            SafeFolderTransferFailure(
              sourcePath = item.rawPath,
              name = item.name,
              reason = t.message ?: "Failed to move ${item.name}",
            )
        } finally {
          activeSlotIds -= parentSlotId
        }
      }
    }

    onProgress(prepared.size, prepared.size, "")
    if (moved.isNotEmpty()) notifyVaultChanged()

    if (failures.isNotEmpty() || leftoverOriginals.isNotEmpty()) {
      val msg =
        when {
          failures.isNotEmpty() && moved.isEmpty() -> failures.first().reason
          leftoverOriginals.isNotEmpty() && failures.isEmpty() -> {
            val unit = if (leftoverOriginals.size == 1) "item" else "items"
            "Saved to Safe Folder, but ${leftoverOriginals.size} original $unit couldn't be removed"
          }
          else -> {
            val unit = if (moved.size == 1) "item" else "items"
            "Moved ${moved.size} $unit; ${failures.size} failed"
          }
        }
      throw SafeFolderPartialMoveException(
        message = msg,
        moved = moved,
        leftoverOriginals = leftoverOriginals,
        failures = failures,
      )
    }
    return@withLock moved
  }

  /**
   * Atomically moves items out of Safe Folder back to their recorded original folder (or validated
   * [explicitDestDir] when provided, falling back to [fallbackDir] if the original volume is
   * unmounted or invalid), staging inside `<volumeRoot>/.wayfinder-staging/` with random temp
   * names, SHA-256 verification, and atomic no-overwrite commit.
   */
  suspend fun moveOutOfSafeFolder(
    safePaths: List<String>,
    fallbackDir: File,
    validRestoreRoots: Collection<String>,
    explicitDestDir: File? = null,
    copyOnly: Boolean = false,
    onProgress: (doneItems: Int, totalItems: Int, currentName: String) -> Unit = { _, _, _ -> },
  ): List<SafeFolderMovedOut> = vaultMutex.withLock {
    if (safePaths.isEmpty()) return@withLock emptyList()
    val distinct = deduplicateNestedSafePaths(safePaths)
    val targets = distinct.map { path ->
      when (val r = resolveTarget(path)) {
        is ResolvedTarget.ExistingItem -> r
        is ResolvedTarget.Ambiguous -> throw SafeFolderAmbiguousPathException(r.name)
        else -> throw IOException("Safe Folder item no longer exists")
      }
    }

    val results = ArrayList<SafeFolderMovedOut>(targets.size)
    val failures = ArrayList<SafeFolderTransferFailure>()

    for ((index, target) in targets.withIndex()) {
      currentCoroutineContext().ensureActive()
      val itemName = target.physicalFile.name
      val itemIsDir = FileInfo.isDirectoryNoFollow(target.physicalFile.path)
      onProgress(index, targets.size, itemName)

      var tempStage: File? = null
      var tempStageName: String? = null
      var restoredSuccess = false
      activeSlotIds += target.slotId
      try {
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

        checkFreeSpace(
          destParent,
          srcMetrics.requiredBytesWithOverhead(),
          includeVaultHeadroom = false,
        )

        val stagingDir = resolveVolumeStagingDir(destParent, validRestoreRoots)
        val randomStageName = "stage_${randomHex(16)}.tmp"
        tempStageName = randomStageName
        activeStagingFileNames += randomStageName
        val stageFile = File(stagingDir, randomStageName)
        tempStage = stageFile

        val manifestFiles = ArrayList<CopiedFileManifestEntry>()
        val manifestDirsBottomUp = ArrayList<File>()
        copyLocalTreeWithSha256Sync(
          src = target.physicalFile,
          dst = stageFile,
          depth = 0,
          copiedFiles = manifestFiles,
          copiedDirsBottomUp = manifestDirsBottomUp,
        )
        verifyManifestFilesOnDisk(manifestFiles)

        val movedOut =
          withContext(NonCancellable) {
            val commitTarget =
              commitStagedRestoreWithoutOverwrite(
                stageFile = stageFile,
                destParent = destParent,
                desiredName = itemName,
                isDir = itemIsDir,
              )
            fsyncDirectory(destParent)

            val committedMetrics = measureLocalTreeNoFollowBlocking(commitTarget, depth = 0)
            if (committedMetrics != srcMetrics) {
              throw IOException("Post-commit verification failed for ${commitTarget.name}")
            }
            restoredSuccess = true

            // Delete Safe Folder copy ONLY after destination is durably committed and verified
            // (unless copyOnly).
            if (!copyOnly) {
              SafeFolderDragGrantRegistry.revokeUnder(appContext, target.physicalFile)
              deleteExistingItem(target)
              fsyncDirectory(itemsDir)
              notifyVaultChanged()
            }

            SafeFolderMovedOut(
              safePath = target.safePath,
              restoredPath = commitTarget.path,
              name = commitTarget.name,
              isDir = itemIsDir,
              usedFallbackDir = usedFallback,
            )
          }
        results += movedOut
        if (!currentCoroutineContext().isActive) {
          throw SafeFolderPartialMoveOutException(
            message = "Cancelled",
            restored = results,
            failures = failures,
            wasCancelled = true,
          )
        }
      } catch (e: SafeFolderPartialMoveOutException) {
        throw e
      } catch (e: CancellationException) {
        if (results.isNotEmpty()) {
          throw SafeFolderPartialMoveOutException(
            message = "Cancelled",
            restored = results,
            failures = failures,
            wasCancelled = true,
          )
        }
        throw e
      } catch (t: Throwable) {
        failures +=
          SafeFolderTransferFailure(
            sourcePath = target.safePath,
            name = itemName,
            reason = t.message ?: "Couldn't restore $itemName",
          )
      } finally {
        if (
          !restoredSuccess &&
            tempStage != null &&
            (tempStage.exists() || FileInfo.isSymlink(tempStage.path))
        ) {
          runCatching { FileInfo.deleteTree(tempStage) }
        }
        if (tempStageName != null) activeStagingFileNames -= tempStageName
        activeSlotIds -= target.slotId
      }
    }
    onProgress(targets.size, targets.size, "")
    if (failures.isNotEmpty()) {
      val msg =
        if (results.isEmpty()) {
          failures.first().reason
        } else {
          val unit = if (results.size == 1) "item" else "items"
          "Restored ${results.size} $unit; ${failures.size} failed"
        }
      throw SafeFolderPartialMoveOutException(msg, results, failures)
    }
    return@withLock results
  }

  /**
   * Exports the entire Safe Folder as a WinZip AES-256 password-protected `.zip` archive in
   * [destDir].
   *
   * Security & durability guarantees (H6, N3):
   * - Enforces offline backup passwords of at least [SafeFolderAuth.MIN_EXPORT_PASSWORD_LENGTH]
   *   characters (8+ minimum; 12+ recommended because WinZip AE-2 uses 1,000 PBKDF2-HMAC-SHA1
   *   iterations).
   * - Packs all vault files into an inner archive (`vault.zip`) inside app-private storage and
   *   stores ONLY that single encrypted `vault.zip` entry in the outer archive so zero protected
   *   filenames or folder hierarchies appear in plaintext in the public `.zip` headers.
   * - Stages the outer archive inside `<volumeRoot>/.wayfinder-staging/` and commits atomically
   *   without modifying items inside Safe Folder.
   */
  suspend fun exportEncryptedBackupZip(
    destDir: File,
    password: String,
    validRestoreRoots: Collection<String>,
    onProgress: (doneItems: Int, totalItems: Int, currentName: String) -> Unit = { _, _, _ -> },
  ): File = vaultMutex.withLock {
    if (SafeFolderAuth.validateExportPassword(password) != SafeCredentialValidation.Valid) {
      throw IOException(
        "Backup password must be at least ${SafeFolderAuth.MIN_EXPORT_PASSWORD_LENGTH} characters",
      )
    }
    if (!isAllowedRestoreParent(destDir.path, validRestoreRoots)) {
      throw IOException("Unsafe backup destination folder")
    }
    if (!destDir.exists() && !destDir.mkdirs()) {
      throw IOException("Couldn't create destination folder ${destDir.name}")
    }
    val rootEntries = listRootSlots()
    if (rootEntries.isEmpty()) {
      throw IOException("Safe Folder is empty")
    }

    // Measure total bytes & items up front.
    var totalBytes = 0L
    var totalFiles = 0
    val slotRoots = ArrayList<Pair<File, String>>(rootEntries.size)
    val usedTopNames = HashSet<String>()
    for (entry in rootEntries) {
      val phys = resolvePhysicalEntry(entry.path) ?: continue
      val m = measureLocalTreeNoFollow(phys, depth = 0)
      totalBytes = saturatingAdd(totalBytes, m.requiredBytesWithOverhead())
      totalFiles += m.fileCount
      val uniqueEntryName = allocateUniqueZipName(entry.name, usedTopNames)
      usedTopNames += uniqueEntryName
      slotRoots += phys to uniqueEntryName
    }
    val sameFilesystem = runCatching {
      android.system.Os.stat(rootDir.path).st_dev == android.system.Os.stat(destDir.path).st_dev
    }
      .getOrDefault(true)
    if (sameFilesystem) {
      checkFreeSpace(rootDir, saturatingAdd(totalBytes, totalBytes), includeVaultHeadroom = true)
    } else {
      checkFreeSpace(rootDir, totalBytes, includeVaultHeadroom = true)
      checkFreeSpace(destDir, totalBytes, includeVaultHeadroom = false)
    }

    val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    val desiredZipName = "SafeFolder-Backup-$timestamp.zip"
    val innerTempName = "$EXPORT_TEMP_PREFIX${randomHex(16)}.zip"
    val innerTempZip = File(rootDir, innerTempName)
    val stagingDir = resolveVolumeStagingDir(destDir, validRestoreRoots)
    val stageName = "stage_${randomHex(16)}.tmp"
    activeStagingFileNames += innerTempName
    activeStagingFileNames += stageName
    val stageZip = File(stagingDir, stageName)
    var committed = false
    try {
      var doneFiles = 0
      // 1. Pack real files/folders into an app-private inner archive (never written unencrypted to
      // public storage).
      FileOutputStream(innerTempZip).use { innerOut ->
        ZipWriter(
            rawOut = innerOut,
            level = ZipCompressionLevel.Normal,
            password = null,
          )
          .use { innerZip ->
            suspend fun addEntry(file: File, zipEntryName: String, depth: Int) {
              currentCoroutineContext().ensureActive()
              if (depth > FsPath.MAX_DEPTH) throw IOException("Folders are nested too deeply")
              if (FileInfo.isSymlink(file.path)) return
              if (FileInfo.isDirectoryNoFollow(file.path)) {
                innerZip.addDirectory(zipEntryName, file.lastModified())
                val kids = file.listFiles().orEmpty()
                for (kid in kids) {
                  if (!FsPath.isSafeName(kid.name) || FileInfo.isSymlink(kid.path)) continue
                  if (kid.name.startsWith(".wf-safe-write-") && kid.name.endsWith(".tmp")) continue
                  addEntry(kid, "$zipEntryName/${kid.name}", depth + 1)
                }
              } else if (FileInfo.isRegularFileNoFollow(file.path)) {
                onProgress(doneFiles, totalFiles.coerceAtLeast(1), file.name)
                innerZip.addFile(
                  name = zipEntryName,
                  modifiedMs = file.lastModified(),
                  expectedSize = file.length().coerceAtLeast(0L),
                  openInput = { FileInputStream(file).buffered(COPY_BUFFER_BYTES) },
                  checkCancel = { currentCoroutineContext().ensureActive() },
                  onBytesRead = {},
                )
                doneFiles++
                onProgress(doneFiles, totalFiles.coerceAtLeast(1), file.name)
              }
            }
            for ((phys, topName) in slotRoots) {
              addEntry(phys, topName, 0)
            }
            innerZip.finish()
          }
        innerOut.flush()
        runCatching { innerOut.fd.sync() }
      }

      // 2. Wrap the inner archive as the sole WinZip AES-256 encrypted entry ("vault.zip") in the
      // outer backup.
      val innerSize = innerTempZip.length().coerceAtLeast(0L)
      checkFreeSpace(
        destDir,
        saturatingAdd(innerSize, BLOCK_OVERHEAD_PER_ENTRY_BYTES * 4L),
        includeVaultHeadroom = sameFilesystem,
      )
      FileOutputStream(stageZip).use { rawOut ->
        ZipWriter(
            rawOut = rawOut,
            level = ZipCompressionLevel.None,
            password = password,
          )
          .use { outerZip ->
            outerZip.addFile(
              name = EXPORT_INNER_ARCHIVE_NAME,
              modifiedMs = System.currentTimeMillis(),
              expectedSize = innerSize,
              openInput = { FileInputStream(innerTempZip).buffered(COPY_BUFFER_BYTES) },
              checkCancel = { currentCoroutineContext().ensureActive() },
              onBytesRead = {},
            )
            outerZip.finish()
          }
        rawOut.flush()
        runCatching { rawOut.fd.sync() }
      }
      val finalZip =
        commitStagedRestoreWithoutOverwrite(
          stageFile = stageZip,
          destParent = destDir,
          desiredName = desiredZipName,
          isDir = false,
        )
      fsyncDirectory(destDir)
      committed = true
      finalZip
    } finally {
      runCatching { innerTempZip.delete() }
      if (!committed) runCatching { stageZip.delete() }
      activeStagingFileNames -= innerTempName
      activeStagingFileNames -= stageName
    }
  }

  /**
   * Creates a folder at `safe://<newFolderName>` or inside
   * `safe://slot_<id>/<dir>/<newFolderName>`.
   */
  fun mkdir(safePath: String): String = withVaultLockBlocking {
    val norm = FsPath.normalize(safePath)
    if (norm == FsPath.SAFE_ROOT) return@withVaultLockBlocking FsPath.SAFE_ROOT
    when (val target = resolveTarget(norm)) {
      null -> throw IOException("Invalid Safe Folder path")
      is ResolvedTarget.Ambiguous -> throw SafeFolderAmbiguousPathException(target.name)
      ResolvedTarget.VaultRoot -> FsPath.SAFE_ROOT
      is ResolvedTarget.ExistingItem -> {
        if (!FileInfo.isDirectoryNoFollow(target.physicalFile.path)) {
          throw IOException("${target.physicalFile.name} already exists")
        }
        target.safePath
      }
      is ResolvedTarget.CreatableTarget -> {
        FsPath.nameError(target.childName)?.let { throw IOException(it) }
        checkFreeSpace(itemsDir, BLOCK_OVERHEAD_PER_ENTRY_BYTES, includeVaultHeadroom = true)
        val parentSlot = target.existingSlot
        if (parentSlot != null) {
          if (!FileInfo.isDirectoryNoFollow(parentSlot.physicalFile.path)) {
            throw IOException("Parent is not a folder")
          }
          val dir = File(parentSlot.physicalFile, target.childName)
          if (!dir.mkdir()) throw IOException("Couldn't create folder ${target.childName}")
          fsyncDirectory(parentSlot.physicalFile)
          notifyVaultChanged()
          "${parentSlot.safePath.trimEnd('/')}/${target.childName}"
        } else {
          allocateEmptyTopLevelSlot(target.childName, isDir = true).second.also {
            notifyVaultChanged()
          }
        }
      }
    }
  }

  /** Creates an empty regular file at `safe://<name>` or inside an existing folder slot. */
  fun createFile(safePath: String): String = withVaultLockBlocking {
    val norm = FsPath.normalize(safePath)
    when (val target = resolveTarget(norm)) {
      null,
      ResolvedTarget.VaultRoot -> throw IOException("Invalid Safe Folder file path")
      is ResolvedTarget.Ambiguous -> throw SafeFolderAmbiguousPathException(target.name)
      is ResolvedTarget.ExistingItem ->
        throw IOException("${target.physicalFile.name} already exists")
      is ResolvedTarget.CreatableTarget -> {
        FsPath.nameError(target.childName)?.let { throw IOException(it) }
        checkFreeSpace(itemsDir, BLOCK_OVERHEAD_PER_ENTRY_BYTES, includeVaultHeadroom = true)
        val parentSlot = target.existingSlot
        if (parentSlot != null) {
          if (!FileInfo.isDirectoryNoFollow(parentSlot.physicalFile.path)) {
            throw IOException("Parent is not a folder")
          }
          val f = File(parentSlot.physicalFile, target.childName)
          if (!f.createNewFile()) throw IOException("Couldn't create ${target.childName}")
          fsyncDirectory(parentSlot.physicalFile)
          notifyVaultChanged()
          "${parentSlot.safePath.trimEnd('/')}/${target.childName}"
        } else {
          allocateEmptyTopLevelSlot(target.childName, isDir = false).second.also {
            notifyVaultChanged()
          }
        }
      }
    }
  }

  /** Permanently deletes an item inside Safe Folder (never routing to public Trash). */
  fun deletePermanently(safePath: String, context: Context? = null) = withVaultLockBlocking {
    val target =
      when (val resolved = resolveTarget(safePath)) {
        is ResolvedTarget.ExistingItem -> resolved
        is ResolvedTarget.Ambiguous -> throw SafeFolderAmbiguousPathException(resolved.name)
        else -> throw IOException("Safe Folder item no longer exists")
      }
    SafeFolderDragGrantRegistry.revokeUnder(context ?: appContext, target.physicalFile)
    deleteExistingItem(target)
    fsyncDirectory(
      if (target.isSlotTopLevel) itemsDir else target.physicalFile.parentFile ?: itemsDir,
    )
    notifyVaultChanged()
  }

  /**
   * Renames a file or folder inside Safe Folder, updating slot `.meta` when renaming a top-level
   * item.
   */
  fun rename(safePath: String, newName: String, context: Context? = null): String =
    withVaultLockBlocking {
      FsPath.nameError(newName)?.let { throw IOException(it) }
      val target =
        when (val resolved = resolveTarget(safePath)) {
          is ResolvedTarget.ExistingItem -> resolved
          is ResolvedTarget.Ambiguous -> throw SafeFolderAmbiguousPathException(resolved.name)
          else -> throw IOException("Safe Folder item no longer exists")
        }
      val src = target.physicalFile
      if (src.name == newName) return@withVaultLockBlocking target.safePath
      val dst = File(src.parentFile, newName)
      if (dst.exists() || FileInfo.isSymlink(dst.path)) {
        throw IOException("\"$newName\" already exists")
      }
      SafeFolderDragGrantRegistry.revokeUnder(context ?: appContext, src)
      if (!src.renameTo(dst)) {
        throw IOException("Couldn't rename ${src.name}")
      }
      src.parentFile?.let(::fsyncDirectory)
      if (target.isSlotTopLevel) {
        val origParent = FsPath.parent(target.meta.origPath)
        val updatedOrig =
          if (origParent != null && origParent != "/") {
            "${origParent.trimEnd('/')}/$newName"
          } else {
            target.meta.origPath
          }
        val updatedMeta = target.meta.copy(rootName = newName, origPath = updatedOrig)
        writeMetaAtomically(target.slotDir, updatedMeta)
        notifyVaultChanged()
        "${FsPath.SAFE_ROOT}${target.slotId}/$newName"
      } else {
        val parentSafe = FsPath.parent(target.safePath) ?: FsPath.SAFE_ROOT
        notifyVaultChanged()
        "${parentSafe.trimEnd('/')}/$newName"
      }
    }

  /** Opens a read stream for an existing regular file inside Safe Folder. */
  fun openInput(safePath: String): InputStream {
    val target =
      when (val resolved = resolveTarget(safePath)) {
        is ResolvedTarget.ExistingItem -> resolved
        is ResolvedTarget.Ambiguous -> throw SafeFolderAmbiguousPathException(resolved.name)
        else -> throw IOException("Safe Folder file not found")
      }
    val file = target.physicalFile
    if (FileInfo.isSymlink(file.path) || !FileInfo.isRegularFileNoFollow(file.path)) {
      throw IOException("Safe Folder file not found")
    }
    return FileInputStream(file).buffered(COPY_BUFFER_BYTES)
  }

  /**
   * Opens an atomic staged [OutputStream] for writing to `safe://...` (used by `FileOperations` for
   * copy/move/extract/compress inside Safe Folder). Discards staged bytes on
   * [AbortableOutputStream.abort], uses randomized temp names (zero filename leak), and re-checks
   * vault headroom periodically.
   */
  fun openOutput(safePath: String): OutputStream = withVaultLockBlocking {
    val norm = FsPath.normalize(safePath)
    checkFreeSpace(itemsDir, BLOCK_OVERHEAD_PER_ENTRY_BYTES, includeVaultHeadroom = true)
    when (val target = resolveTarget(norm)) {
      null,
      ResolvedTarget.VaultRoot -> throw IOException("Invalid Safe Folder output path")
      is ResolvedTarget.Ambiguous -> throw SafeFolderAmbiguousPathException(target.name)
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

  /**
   * Permanently wipes all files and metadata inside Safe Folder (suspending, serialized via
   * [vaultMutex]).
   */
  suspend fun resetAllAsync(context: Context? = null) = vaultMutex.withLock {
    resetAllInternal(context)
  }

  /**
   * Permanently wipes all files and metadata inside Safe Folder (blocking, serialized via
   * [vaultMutex]).
   */
  fun resetAll(context: Context? = null) = withVaultLockBlocking {
    resetAllInternal(context)
  }

  private fun resetAllInternal(context: Context?) {
    SafeFolderDragGrantRegistry.revokeAll(context ?: appContext)
    if (rootDir.exists() || FileInfo.isSymlink(rootDir.path)) {
      FileInfo.deleteTree(rootDir)
    }
    ensureVaultDirs()
    notifyVaultChanged()
  }

  private inline fun <T> withVaultLockBlocking(crossinline block: () -> T): T {
    if (vaultMutex.tryLock()) {
      return try {
        block()
      } finally {
        vaultMutex.unlock()
      }
    }
    return runBlocking {
      vaultMutex.withLock { block() }
    }
  }

  // ---------------------------------------------------------------- Internal helpers

  private data class TreeMetrics(
    val fileCount: Int,
    val dirCount: Int,
    val totalBytes: Long,
  ) {
    fun requiredBytesWithOverhead(): Long {
      val entries = (fileCount.toLong() + dirCount.toLong() + 2L).coerceAtLeast(1L)
      val overhead = entries * BLOCK_OVERHEAD_PER_ENTRY_BYTES
      val sum = totalBytes + overhead
      return if (((totalBytes xor sum) and (overhead xor sum)) < 0L) Long.MAX_VALUE else sum
    }
  }

  private data class CopiedFileManifestEntry(
    val srcFile: File,
    val dstFile: File,
    val size: Long,
    val mtimeMs: Long,
    val sha256: ByteArray,
  )

  private data class CopiedRepoFileManifestEntry(
    val remotePath: String,
    val dstFile: File,
    val size: Long,
    val modifiedMs: Long,
    val sha256: ByteArray,
  )

  private data class SourceCleanupOutcome(
    val failedToDeletePaths: List<String>,
    val skippedNewOrModified: Boolean,
  )

  private data class VerifiedFileEntry(
    val relPath: String,
    val size: Long,
    val sha256Hex: String,
  )

  private data class StagingMarkerInfo(
    val rootName: String,
    val origPath: String,
    val originVolumeRoot: String = "",
    val origModifiedMs: Long,
    val isDir: Boolean,
    val copyOnly: Boolean,
    val verified: Boolean = false,
    val manifest: List<VerifiedFileEntry> = emptyList(),
  )

  private fun saturatingAdd(a: Long, b: Long): Long {
    val sum = a + b
    return if (((a xor sum) and (b xor sum)) < 0L) Long.MAX_VALUE else sum
  }

  private fun effectiveVaultHeadroom(targetDir: File): Long {
    val configured = freeSpaceHeadroomBytes.coerceAtLeast(0L)
    if (configured != DEFAULT_FREE_HEADROOM_BYTES) return configured
    val totalPartition = defaultPartitionTotalBytes(targetDir)
    val pctReserve =
      if (totalPartition > 0L) totalPartition / PARTITION_RESERVE_PERCENT_DIVISOR else 0L
    return maxOf(configured, pctReserve)
  }

  private fun checkFreeSpace(targetDir: File, requiredBytes: Long, includeVaultHeadroom: Boolean) {
    val headroom = if (includeVaultHeadroom) effectiveVaultHeadroom(targetDir) else 0L
    val neededWithReserve = saturatingAdd(requiredBytes.coerceAtLeast(0L), headroom)
    val available =
      usableSpaceProvider?.invoke(targetDir) ?: defaultUsableSpace(targetDir, appContext)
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
      if (
        norm.contains("/$VOLUME_STAGING_DIR_NAME/") || norm.endsWith("/$VOLUME_STAGING_DIR_NAME")
      ) {
        throw IOException("Temporary staging files cannot be moved to Safe Folder")
      }
      if (validLocalOriginRoots.isNotEmpty()) {
        if (isUnderVolumeAndroidDir(norm, validLocalOriginRoots)) {
          throw IOException("App data folders under Android/ cannot be moved to Safe Folder")
        }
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

  /**
   * Non-cancellable tree measurement used inside [NonCancellable] post-commit verification (N8).
   */
  private fun measureLocalTreeNoFollowBlocking(file: File, depth: Int): TreeMetrics {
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
          val sub = measureLocalTreeNoFollowBlocking(kid, depth + 1)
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

  private suspend fun copyLocalTreeWithSha256Sync(
    src: File,
    dst: File,
    depth: Int,
    copiedFiles: MutableList<CopiedFileManifestEntry>,
    copiedDirsBottomUp: MutableList<File>,
  ) {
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
        copyLocalTreeWithSha256Sync(
          src = kid,
          dst = File(dst, kid.name),
          depth = depth + 1,
          copiedFiles = copiedFiles,
          copiedDirsBottomUp = copiedDirsBottomUp,
        )
      }
      val mtime = src.lastModified()
      if (mtime > 0L) runCatching { dst.setLastModified(mtime) }
      fsyncDirectory(dst)
      copiedDirsBottomUp += src
      return
    }
    if (!FileInfo.isRegularFileNoFollow(src.path)) {
      throw IOException("Unsupported special file ${src.name}")
    }
    // Retry up to MAX_FILE_COPY_RETRIES if size OR mtime changes mid-copy so same-size in-place
    // edits never leave a torn snapshot in the vault (N2).
    for (attempt in 1..MAX_FILE_COPY_RETRIES) {
      currentCoroutineContext().ensureActive()
      val preSize = src.length().coerceAtLeast(0L)
      val preMtime = src.lastModified()
      val digest = MessageDigest.getInstance("SHA-256")
      var copiedBytes = 0L
      FileInputStream(src).use { input ->
        FileOutputStream(dst).use { output ->
          val buf = ByteArray(COPY_BUFFER_BYTES)
          while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buf)
            if (read < 0) break
            if (read > 0) {
              digest.update(buf, 0, read)
              output.write(buf, 0, read)
              copiedBytes += read
            }
          }
          output.flush()
          runCatching { output.fd.sync() }
        }
      }
      val postSize = src.length().coerceAtLeast(0L)
      val postMtime = src.lastModified()
      if (
        copiedBytes == preSize &&
          postSize == preSize &&
          postMtime == preMtime &&
          dst.length() == copiedBytes
      ) {
        if (preMtime > 0L) runCatching { dst.setLastModified(preMtime) }
        copiedFiles +=
          CopiedFileManifestEntry(
            srcFile = src,
            dstFile = dst,
            size = preSize,
            mtimeMs = preMtime,
            sha256 = digest.digest(),
          )
        return
      }
      runCatching { dst.delete() }
      if (attempt == MAX_FILE_COPY_RETRIES) {
        throw IOException("File changed while copying ${src.name}")
      }
    }
  }

  private fun computeFileSha256(file: File): ByteArray? = runCatching {
    val digest = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(COPY_BUFFER_BYTES)
    FileInputStream(file).use { input ->
      while (true) {
        val n = input.read(buf)
        if (n < 0) break
        if (n > 0) digest.update(buf, 0, n)
      }
    }
    digest.digest()
  }
    .getOrNull()

  private suspend fun verifyManifestFilesOnDisk(manifestFiles: List<CopiedFileManifestEntry>) {
    val buf = ByteArray(COPY_BUFFER_BYTES)
    for (entry in manifestFiles) {
      currentCoroutineContext().ensureActive()
      if (!FileInfo.isRegularFileNoFollow(entry.dstFile.path)) {
        throw IOException("Verification failed: ${entry.dstFile.name} is missing")
      }
      val digest = MessageDigest.getInstance("SHA-256")
      var readTotal = 0L
      FileInputStream(entry.dstFile).use { input ->
        while (true) {
          currentCoroutineContext().ensureActive()
          val n = input.read(buf)
          if (n < 0) break
          if (n > 0) {
            digest.update(buf, 0, n)
            readTotal += n
          }
        }
      }
      if (readTotal != entry.size || !MessageDigest.isEqual(digest.digest(), entry.sha256)) {
        throw IOException("SHA-256 verification failed for ${entry.dstFile.name}")
      }
    }
  }

  private fun deleteLocalSourcesFromManifest(
    manifestFiles: List<CopiedFileManifestEntry>,
    manifestDirsBottomUp: List<File>,
  ): SourceCleanupOutcome {
    val failedToDelete = ArrayList<String>()
    var skippedNewOrModified = false

    // 1. Delete ONLY regular files recorded in the copy manifest whose exact size AND SHA-256
    // still match the verified vault copy (immune to FAT32 2s mtime granularity and same-size
    // edits, N2).
    for (entry in manifestFiles) {
      val f = entry.srcFile
      if (!f.exists() && !FileInfo.isSymlink(f.path)) continue
      if (FileInfo.isSymlink(f.path) || !FileInfo.isRegularFileNoFollow(f.path)) {
        skippedNewOrModified = true
        continue
      }
      val curSize = f.length().coerceAtLeast(0L)
      if (curSize != entry.size) {
        skippedNewOrModified = true
        continue
      }
      val curSha256 = computeFileSha256(f)
      if (curSha256 == null || !MessageDigest.isEqual(curSha256, entry.sha256)) {
        // File content changed in-place after we copied it (or couldn't be verified): keep original
        // intact!
        skippedNewOrModified = true
        continue
      }
      if (!f.delete() && f.exists()) {
        failedToDelete += f.path
      }
    }

    // 2. Remove directories bottom-up ONLY if completely empty (never recursive).
    for (dir in manifestDirsBottomUp) {
      if (!dir.exists() || FileInfo.isSymlink(dir.path)) continue
      val remaining = dir.list()
      if (remaining == null) {
        failedToDelete += dir.path
      } else if (remaining.isEmpty()) {
        if (!dir.delete() && dir.exists()) {
          failedToDelete += dir.path
        }
      } else {
        // Non-empty directory: either contains a newly created/modified file (safe to keep!)
        // or a file whose deletion already failed and was recorded in failedToDelete.
        val hasFailedChild = failedToDelete.any { FsPath.isWithin(dir.path, it) }
        if (!hasFailedChild) {
          skippedNewOrModified = true
        }
      }
    }

    return SourceCleanupOutcome(
      failedToDeletePaths = failedToDelete,
      skippedNewOrModified = skippedNewOrModified,
    )
  }

  private suspend fun copyRepoTreeWithSha256Sync(
    repo: FileRepository,
    srcPath: String,
    isDir: Boolean,
    expectedSize: Long,
    modifiedMs: Long,
    dst: File,
    depth: Int,
    copiedFiles: MutableList<CopiedRepoFileManifestEntry>,
    copiedDirsBottomUp: MutableList<String>,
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
        copyRepoTreeWithSha256Sync(
          repo = repo,
          srcPath = kid.path,
          isDir = kid.isDir,
          expectedSize = if (kid.isDir) -1L else kid.size,
          modifiedMs = kid.modified,
          dst = File(dst, kid.name),
          depth = depth + 1,
          copiedFiles = copiedFiles,
          copiedDirsBottomUp = copiedDirsBottomUp,
        )
      }
      if (modifiedMs > 0L) runCatching { dst.setLastModified(modifiedMs) }
      fsyncDirectory(dst)
      copiedDirsBottomUp += srcPath
      return
    }
    val digest = MessageDigest.getInstance("SHA-256")
    var copiedBytes = 0L
    repo.fs(srcPath).openInput(srcPath).use { input ->
      FileOutputStream(dst).use { output ->
        val buf = ByteArray(COPY_BUFFER_BYTES)
        while (true) {
          currentCoroutineContext().ensureActive()
          val read = input.read(buf)
          if (read < 0) break
          if (read > 0) {
            digest.update(buf, 0, read)
            output.write(buf, 0, read)
            copiedBytes += read
          }
        }
        output.flush()
        runCatching { output.fd.sync() }
      }
    }
    if (expectedSize >= 0L && copiedBytes != expectedSize) {
      throw IOException("Size mismatch while copying ${dst.name}")
    }
    val expectedHash = digest.digest()
    // Re-read dst to verify written bytes & SHA-256 on disk.
    val verifyDigest = MessageDigest.getInstance("SHA-256")
    var verifyBytes = 0L
    FileInputStream(dst).use { input ->
      val buf = ByteArray(COPY_BUFFER_BYTES)
      while (true) {
        currentCoroutineContext().ensureActive()
        val n = input.read(buf)
        if (n < 0) break
        if (n > 0) {
          verifyDigest.update(buf, 0, n)
          verifyBytes += n
        }
      }
    }
    if (verifyBytes != copiedBytes || !MessageDigest.isEqual(verifyDigest.digest(), expectedHash)) {
      throw IOException("SHA-256 verification failed while copying ${dst.name}")
    }
    if (modifiedMs > 0L) runCatching { dst.setLastModified(modifiedMs) }
    copiedFiles +=
      CopiedRepoFileManifestEntry(
        remotePath = srcPath,
        dstFile = dst,
        size = copiedBytes,
        modifiedMs = modifiedMs,
        sha256 = expectedHash,
      )
  }

  /**
   * Deletes remote source files one by one from the verified copy manifest after re-statting each
   * file's size and modified timestamp, and deletes remote directories bottom-up ONLY when empty so
   * files added concurrently on NAS/cloud shares are never wiped recursively (N6).
   */
  private fun deleteRepoSourcesFromManifest(
    repo: FileRepository,
    manifestFiles: List<CopiedRepoFileManifestEntry>,
    manifestDirsBottomUp: List<String>,
  ): SourceCleanupOutcome {
    val failedToDelete = ArrayList<String>()
    var skippedNewOrModified = false

    for (entry in manifestFiles) {
      val fs = repo.fs(entry.remotePath)
      val current = runCatching { fs.stat(entry.remotePath) }.getOrNull() ?: continue
      if (current.isDir || current.isLink) {
        skippedNewOrModified = true
        continue
      }
      val sizeChanged = current.size != entry.size
      val mtimeChanged =
        entry.modifiedMs > 0L && current.modified > 0L && current.modified != entry.modifiedMs
      if (sizeChanged || mtimeChanged) {
        skippedNewOrModified = true
        continue
      }
      val removed =
        runCatching { fs.delete(entry.remotePath) }.isSuccess &&
          !runCatching { fs.exists(entry.remotePath) }.getOrDefault(true)
      if (!removed) {
        failedToDelete += entry.remotePath
      }
    }

    for (dirPath in manifestDirsBottomUp) {
      val fs = repo.fs(dirPath)
      val remaining = runCatching { fs.list(dirPath) }.getOrNull()
      if (remaining == null) {
        if (runCatching { fs.exists(dirPath) }.getOrDefault(true)) {
          failedToDelete += dirPath
        }
      } else if (remaining.isEmpty()) {
        val removed =
          runCatching { fs.delete(dirPath) }.isSuccess &&
            !runCatching { fs.exists(dirPath) }.getOrDefault(true)
        if (!removed) {
          failedToDelete += dirPath
        }
      } else {
        val hasFailedChild = failedToDelete.any { FsPath.isWithin(dirPath, it) }
        if (!hasFailedChild) {
          skippedNewOrModified = true
        }
      }
    }

    return SourceCleanupOutcome(
      failedToDeletePaths = failedToDelete,
      skippedNewOrModified = skippedNewOrModified,
    )
  }

  private fun resolveVolumeStagingDir(
    destParent: File,
    validRestoreRoots: Collection<String>,
  ): File {
    val normDest = FsPath.normalize(destParent.path)
    val matchingRoot =
      validRestoreRoots
        .map { FsPath.normalize(it) }
        .sortedByDescending { it.length }
        .firstOrNull { root -> FsPath.isWithin(root, normDest) }
    if (matchingRoot != null) {
      val stagingDir = File(matchingRoot, VOLUME_STAGING_DIR_NAME)
      if ((stagingDir.isDirectory || stagingDir.mkdirs()) && !FileInfo.isSymlink(stagingDir.path)) {
        val nomedia = File(stagingDir, ".nomedia")
        if (!nomedia.exists()) runCatching { nomedia.createNewFile() }
        return stagingDir
      }
    }
    return destParent
  }

  /**
   * Commits [stageFile] into [destParent] without ever clobbering an existing file:
   * - For regular files, prefers atomic no-overwrite `Files.createLink` + unlink (retrying on
   *   `FileAlreadyExistsException`), falling back to collision-checked `renameTo` only when hard
   *   links are unsupported on the filesystem (e.g. FAT32/FUSE).
   * - For directories, allocates a collision-free name and renames atomically (POSIX `rename` never
   *   overwrites a non-empty directory).
   */
  private fun commitStagedRestoreWithoutOverwrite(
    stageFile: File,
    destParent: File,
    desiredName: String,
    isDir: Boolean,
  ): File {
    val cleanName = desiredName.takeIf { FsPath.nameError(it) == null } ?: "restored_item"
    val (stem, ext) = splitNameAndExt(cleanName)

    for (attempt in 0..MAX_RESTORE_DISAMBIGUATIONS) {
      val candidateName =
        if (attempt == 0) cleanName else buildBoundedDisambiguatedName(stem, ext, attempt)
      val candidate = File(destParent, candidateName)
      if (candidate.exists() || FileInfo.isSymlink(candidate.path)) continue

      if (!isDir) {
        try {
          Files.createLink(candidate.toPath(), stageFile.toPath())
          runCatching { stageFile.delete() }
          return candidate
        } catch (_: FileAlreadyExistsException) {
          continue
        } catch (_: UnsupportedOperationException) {
          // Filesystem doesn't support hard links -> fall through to atomic renameTo.
        } catch (_: SecurityException) {
          // Fall through to renameTo.
        } catch (_: IOException) {
          // E.g. EPERM/EXDEV on Android FUSE / FAT32 -> fall through to renameTo.
        }
      }

      if (candidate.exists() || FileInfo.isSymlink(candidate.path)) continue
      if (stageFile.renameTo(candidate)) {
        return candidate
      }
      if (candidate.exists()) continue
      throw IOException("Couldn't finalize restored item ${candidate.name}")
    }
    throw IOException("Couldn't find an available filename to restore $cleanName")
  }

  private fun resolveRestoreParentDir(
    target: ResolvedTarget.ExistingItem,
    explicitDestDir: File?,
    fallbackDir: File,
    validRestoreRoots: Collection<String>,
  ): Pair<File, Boolean> {
    if (explicitDestDir != null) {
      if (
        validRestoreRoots.isNotEmpty() &&
          !isAllowedRestoreParent(explicitDestDir.path, validRestoreRoots)
      ) {
        throw IOException("Unsafe destination folder")
      }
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

  internal fun isAllowedRestoreParent(
    parentPath: String,
    validRestoreRoots: Collection<String>,
  ): Boolean {
    if (parentPath.isBlank() || parentPath.contains('\u0000')) return false
    val norm = FsPath.normalize(parentPath)
    if (norm.split('/').any { it == ".." }) return false
    if (LocalUriResolver.isTrashPath(norm) || isPhysicalSafePath(norm)) return false
    if (norm.contains("/$VOLUME_STAGING_DIR_NAME/") || norm.endsWith("/$VOLUME_STAGING_DIR_NAME"))
      return false
    if (FORBIDDEN_SYSTEM_PREFIXES.any { norm == it || norm.startsWith("$it/") }) return false
    if (isUnderVolumeAndroidDir(norm, validRestoreRoots)) return false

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

  private fun allocateUniqueZipName(desiredName: String, used: Set<String>): String {
    val clean = desiredName.takeIf { FsPath.nameError(it) == null } ?: "item"
    if (clean !in used) return clean
    val (stem, ext) = splitNameAndExt(clean)
    for (n in 1..MAX_EXPORT_NAME_DISAMBIGUATIONS) {
      val cand = buildBoundedDisambiguatedName(stem, ext, n)
      if (cand !in used) return cand
    }
    throw IOException("Couldn't allocate unique archive entry name for $clean")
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
    activeSlotIds += slotId
    try {
      if (!slotDir.mkdirs() || !payloadDir.mkdirs()) {
        throw IOException("Couldn't allocate Safe Folder slot")
      }
      writeStagingMarkerAtomically(
        slotDir = slotDir,
        info =
          StagingMarkerInfo(
            rootName = name,
            origPath = "",
            originVolumeRoot = "",
            origModifiedMs = System.currentTimeMillis(),
            isDir = isDir,
            copyOnly = true,
            verified = false,
            manifest = emptyList(),
          ),
      )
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
      fsyncDirectory(slotDir)
      fsyncDirectory(itemsDir)
      committed = true
      return itemFile to "${FsPath.SAFE_ROOT}$slotId/$name"
    } finally {
      if (!committed) runCatching { FileInfo.deleteTree(slotDir) }
      activeSlotIds -= slotId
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
      val subtitle = slotSubtitle(meta)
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
    // Fail closed as ResolvedTarget.Ambiguous whenever >1 top-level slot shares the same display
    // name (H3).
    val matchingSlots = findAllTopLevelSlotsByName(segs[0], canonicalItems)
    if (matchingSlots.size > 1) {
      return ResolvedTarget.Ambiguous(segs[0])
    }
    if (segs.size == 1) {
      return matchingSlots.firstOrNull()
        ?: ResolvedTarget.CreatableTarget(existingSlot = null, childName = segs[0])
    }
    val topSlot = matchingSlots.firstOrNull() ?: return null
    val rewritten = "${topSlot.safePath}/${segs.drop(1).joinToString("/")}"
    return resolveTarget(rewritten)
  }

  private fun findAllTopLevelSlotsByName(
    name: String,
    canonicalItems: File,
  ): List<ResolvedTarget.ExistingItem> {
    val slots = itemsDir.listFiles() ?: return emptyList()
    val matches = ArrayList<ResolvedTarget.ExistingItem>(2)
    for (slotDir in slots.sortedBy { it.name }) {
      if (!FsPath.SAFE_SLOT_REGEX.matches(slotDir.name)) continue
      if (FileInfo.isSymlink(slotDir.path) || !FileInfo.isDirectoryNoFollow(slotDir.path)) continue
      if (File(slotDir, STAGING_FILE).exists()) continue
      val meta = readSlotMeta(slotDir) ?: continue
      val payloadRoot = resolvePayloadRoot(slotDir, meta) ?: continue
      if (payloadRoot.name == name) {
        val canonicalCur = runCatching { payloadRoot.canonicalFile }.getOrNull() ?: continue
        if (!isCanonicalStrictlyInside(canonicalItems, canonicalCur)) continue
        matches +=
          ResolvedTarget.ExistingItem(
            slotId = slotDir.name,
            slotDir = slotDir,
            meta = meta.copy(rootName = payloadRoot.name),
            physicalFile = payloadRoot,
            safePath = "${FsPath.SAFE_ROOT}${slotDir.name}/${payloadRoot.name}",
            isSlotTopLevel = true,
          )
      }
    }
    return matches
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
    val single =
      payloadDir
        .listFiles()
        ?.filter { !(it.name.startsWith(".wf-safe-write-") && it.name.endsWith(".tmp")) }
        ?.singleOrNull() ?: return null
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

  private fun recoveredIncompleteLabel(): String =
    runCatching { appContext?.getString(R.string.safe_folder_recovered_incomplete_label) }
      .getOrNull() ?: RECOVERED_INCOMPLETE_FALLBACK_LABEL

  private fun slotSubtitle(meta: SlotMeta): String? =
    if (meta.recoveredIncomplete) {
      recoveredIncompleteLabel()
    } else {
      meta.origPath.takeIf { it.isNotBlank() }?.let { FsPath.parent(it) }
    }

  private fun buildMountedRootSet(knownStorageRoots: Collection<String>): Set<String> {
    val out = LinkedHashSet<String>()
    for (raw in knownStorageRoots) {
      if (!FsPath.isLocalFile(raw)) continue
      val norm = FsPath.normalize(raw)
      val f = File(norm)
      if (f.isDirectory && !FileInfo.isSymlink(f.path)) {
        out += norm
        runCatching { f.canonicalPath }.getOrNull()?.let { out += FsPath.normalize(it) }
      }
    }
    return out
  }

  private fun isOriginVolumeMountedForRecovery(
    originVolumeRoot: String,
    origPath: String,
    knownStorageRoots: Collection<String>,
    mountedRoots: Set<String>,
  ): Boolean {
    val normOrig = FsPath.normalize(origPath)
    if (originVolumeRoot.isNotBlank()) {
      val normOriginRoot = FsPath.normalize(originVolumeRoot)
      val rootFile = File(normOriginRoot)
      if (!rootFile.isDirectory || FileInfo.isSymlink(rootFile.path)) return false
      if (knownStorageRoots.isNotEmpty()) {
        val canonOriginRoot = runCatching {
          rootFile.canonicalPath
        }
          .getOrNull()
          ?.let { FsPath.normalize(it) }
        if (
          normOriginRoot !in mountedRoots &&
            (canonOriginRoot == null || canonOriginRoot !in mountedRoots)
        ) {
          return false
        }
      }
      return true
    }
    if (knownStorageRoots.isNotEmpty()) {
      return mountedRoots.any { root -> FsPath.isWithin(root, normOrig) }
    }
    return true
  }

  private fun findMatchingLocalRoot(localPath: String, roots: Collection<String>): String {
    if (!FsPath.isLocalFile(localPath)) return ""
    val normPath = FsPath.normalize(localPath)
    val canonPath = runCatching {
      File(normPath).canonicalPath
    }
      .getOrNull()
      ?.let { FsPath.normalize(it) }
    val normalizedRoots =
      roots
        .filter { FsPath.isLocalFile(it) }
        .map { FsPath.normalize(it) }
        .sortedByDescending { it.length }
    for (normRoot in normalizedRoots) {
      if (FsPath.isWithin(normRoot, normPath)) return normRoot
      val canonRoot = runCatching {
        File(normRoot).canonicalPath
      }
        .getOrNull()
        ?.let { FsPath.normalize(it) }
      if (canonRoot != null && canonPath != null && FsPath.isWithin(canonRoot, canonPath)) {
        return normRoot
      }
    }
    return ""
  }

  private fun relativePayloadPath(payloadDir: File, file: File): String {
    val base = FsPath.normalize(payloadDir.path).trimEnd('/') + "/"
    val full = FsPath.normalize(file.path)
    return full.removePrefix(base).trim('/')
  }

  private fun bytesToHex(bytes: ByteArray): String =
    buildString(bytes.size * 2) {
      for (b in bytes) append("%02x".format(b))
    }

  private fun verifyPayloadAgainstStagingManifest(
    payloadDir: File,
    info: StagingMarkerInfo,
  ): Boolean {
    if (!info.verified) return false
    if (!payloadDir.isDirectory || FileInfo.isSymlink(payloadDir.path)) return false
    val canonicalPayload = runCatching { payloadDir.canonicalFile }.getOrNull() ?: return false
    if (info.manifest.isEmpty()) {
      if (!info.isDir) return false
      val rootEntry = File(payloadDir, info.rootName)
      if (!FsPath.isSafeName(info.rootName) || !FileInfo.isDirectoryNoFollow(rootEntry.path))
        return false
      val metrics =
        runCatching { measureLocalTreeNoFollowBlocking(rootEntry, depth = 0) }.getOrNull()
          ?: return false
      return metrics.fileCount == 0
    }
    val expectedPaths = HashSet<String>(info.manifest.size)
    for (entry in info.manifest) {
      val rel = entry.relPath.trim('/')
      if (rel.isEmpty() || rel.contains('\\') || rel.contains('\u0000')) return false
      val segs = rel.split('/')
      if (segs.any { !FsPath.isSafeName(it) }) return false
      val candidate = File(payloadDir, rel)
      if (FileInfo.isSymlink(candidate.path) || !FileInfo.isRegularFileNoFollow(candidate.path))
        return false
      val canonCandidate = runCatching { candidate.canonicalFile }.getOrNull() ?: return false
      if (!isCanonicalStrictlyInside(canonicalPayload, canonCandidate)) return false
      if (candidate.length().coerceAtLeast(0L) != entry.size) return false
      val actualHash = computeFileSha256(candidate) ?: return false
      if (!bytesToHex(actualHash).equals(entry.sha256Hex, ignoreCase = true)) return false
      expectedPaths += canonCandidate.path
    }
    // Confirm there are no extra unverified files inside payloadDir.
    val actualFileCount = countPayloadRegularFilesBlocking(payloadDir, depth = 0) ?: return false
    return actualFileCount == expectedPaths.size
  }

  private fun countPayloadRegularFilesBlocking(dir: File, depth: Int): Int? {
    if (depth > FsPath.MAX_DEPTH) return null
    val kids = dir.listFiles() ?: return null
    var count = 0
    for (kid in kids) {
      if (FileInfo.isSymlink(kid.path)) return null
      if (kid.name.startsWith(".wf-safe-write-") && kid.name.endsWith(".tmp")) continue
      when {
        FileInfo.isRegularFileNoFollow(kid.path) -> count++
        FileInfo.isDirectoryNoFollow(kid.path) -> {
          val sub = countPayloadRegularFilesBlocking(kid, depth + 1) ?: return null
          count += sub
        }
        else -> return null
      }
    }
    return count
  }

  private fun writeStagingMarkerAtomically(
    slotDir: File,
    info: StagingMarkerInfo,
  ) {
    val json =
      JSONObject()
        .apply {
          put("v", 2)
          put("rootName", info.rootName)
          put("origPath", info.origPath)
          put("originVolumeRoot", info.originVolumeRoot)
          put("origModifiedMs", info.origModifiedMs)
          put("isDir", info.isDir)
          put("copyOnly", info.copyOnly)
          put("verified", info.verified)
          if (info.manifest.isNotEmpty()) {
            val arr = JSONArray()
            for (entry in info.manifest) {
              arr.put(
                JSONObject().apply {
                  put("rel", entry.relPath)
                  put("size", entry.size)
                  put("sha256", entry.sha256Hex)
                },
              )
            }
            put("manifest", arr)
          }
        }
        .toString()
    val tmp = File(slotDir, "$STAGING_FILE.tmp")
    val dst = File(slotDir, STAGING_FILE)
    FileOutputStream(tmp).use { out ->
      out.write(json.toByteArray(Charsets.UTF_8))
      out.flush()
      runCatching { out.fd.sync() }
    }
    if (!tmp.renameTo(dst)) {
      runCatching { tmp.delete() }
      throw IOException("Couldn't persist Safe Folder staging marker")
    }
    fsyncDirectory(slotDir)
  }

  private fun readStagingMarker(stagingFile: File): StagingMarkerInfo? {
    if (FileInfo.isSymlink(stagingFile.path) || !FileInfo.isRegularFileNoFollow(stagingFile.path))
      return null
    return runCatching {
      val raw = stagingFile.readText(Charsets.UTF_8).trim()
      if (!raw.startsWith("{")) return null
      val obj = JSONObject(raw)
      val manifest = ArrayList<VerifiedFileEntry>()
      obj.optJSONArray("manifest")?.let { arr ->
        for (i in 0 until arr.length()) {
          val item = arr.optJSONObject(i) ?: continue
          val rel = item.optString("rel", "")
          val size = item.optLong("size", -1L)
          val sha = item.optString("sha256", "")
          if (rel.isNotBlank() && size >= 0L && sha.length == 64) {
            manifest += VerifiedFileEntry(rel, size, sha)
          }
        }
      }
      StagingMarkerInfo(
        rootName = obj.optString("rootName", ""),
        origPath = obj.optString("origPath", ""),
        originVolumeRoot = obj.optString("originVolumeRoot", ""),
        origModifiedMs = obj.optLong("origModifiedMs", 0L),
        isDir = obj.optBoolean("isDir", false),
        copyOnly = obj.optBoolean("copyOnly", false),
        verified = obj.optBoolean("verified", false),
        manifest = manifest,
      )
    }
      .getOrNull()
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
          if (meta.recoveredIncomplete) {
            put("recoveredIncomplete", true)
          }
          if (meta.itemOrigins.isNotEmpty()) {
            val originsObj = JSONObject()
            for ((rel, orig) in meta.itemOrigins) {
              originsObj.put(rel, orig)
            }
            put("itemOrigins", originsObj)
          }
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
    fsyncDirectory(slotDir)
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
      val originsMap = LinkedHashMap<String, String>()
      obj.optJSONObject("itemOrigins")?.let { originsObj ->
        val keys = originsObj.keys()
        while (keys.hasNext()) {
          val k = keys.next()
          val v = originsObj.optString(k, "")
          if (k.isNotBlank() && v.isNotBlank()) originsMap[k] = v
        }
      }
      SlotMeta(
        slotId = slotDir.name,
        rootName = rootName,
        origPath = obj.optString("origPath", ""),
        addedAtMs = obj.optLong("addedAtMs", 0L),
        origModifiedMs = obj.optLong("origModifiedMs", 0L),
        isDir = obj.optBoolean("isDir", false),
        itemOrigins = originsMap,
        recoveredIncomplete = obj.optBoolean("recoveredIncomplete", false),
      )
    }
      .getOrNull()
  }

  private fun randomHex(byteCount: Int): String {
    val bytes = ByteArray(byteCount)
    random.nextBytes(bytes)
    return buildString(byteCount * 2) {
      for (b in bytes) append("%02x".format(b))
    }
  }

  private fun newSlotId(): String {
    for (attempt in 0 until 16) {
      val candidate = "slot_${randomHex(16)}"
      if (!File(itemsDir, candidate).exists() && candidate !in activeSlotIds) return candidate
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
    // Randomized temp name leaks zero original filename metadata (L5).
    private val tempName = ".wf-safe-write-${randomHex(12)}.tmp"
    private val tempFile = File(targetFile.parentFile, tempName)
    private val raw: FileOutputStream
    private val buffered: OutputStream
    private var bytesSinceSpaceCheck = 0L
    private var aborted = false
    private var closed = false

    init {
      activeStagingFileNames += tempName
      try {
        raw = FileOutputStream(tempFile)
        buffered = raw.buffered(COPY_BUFFER_BYTES)
      } catch (t: Throwable) {
        activeStagingFileNames -= tempName
        throw t
      }
    }

    private fun noteWrittenBytes(count: Long) {
      bytesSinceSpaceCheck += count
      if (bytesSinceSpaceCheck >= STREAM_SPACE_CHECK_INTERVAL_BYTES) {
        bytesSinceSpaceCheck = 0L
        checkFreeSpace(itemsDir, STREAM_SPACE_CHECK_INTERVAL_BYTES, includeVaultHeadroom = true)
      }
    }

    override fun write(b: Int) {
      if (aborted) throw IOException("Stream aborted")
      buffered.write(b)
      noteWrittenBytes(1L)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
      if (aborted) throw IOException("Stream aborted")
      if (len > 0) {
        noteWrittenBytes(len.toLong())
      }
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
      activeStagingFileNames -= tempName
    }

    override fun close() {
      if (closed) {
        if (aborted) runCatching { tempFile.delete() }
        activeStagingFileNames -= tempName
        return
      }
      closed = true
      try {
        buffered.flush()
        runCatching { raw.fd.sync() }
        buffered.close()
        if (!aborted) {
          withVaultLockBlocking {
            if (!tempFile.renameTo(targetFile)) {
              throw IOException("Couldn't commit ${targetFile.name}")
            }
            targetFile.parentFile?.let(::fsyncDirectory)
            notifyVaultChanged()
          }
        }
      } finally {
        if (aborted || tempFile.exists()) {
          runCatching { tempFile.delete() }
        }
        activeStagingFileNames -= tempName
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
    private var bytesSinceSpaceCheck = 0L
    private var aborted = false
    private var closed = false

    init {
      ensureVaultDirs()
      activeSlotIds += slotId
      try {
        if (!slotDir.mkdirs() || !payloadDir.mkdirs()) {
          throw IOException("Couldn't allocate Safe Folder slot")
        }
        writeStagingMarkerAtomically(
          slotDir = slotDir,
          info =
            StagingMarkerInfo(
              rootName = rootName,
              origPath = "",
              originVolumeRoot = "",
              origModifiedMs = System.currentTimeMillis(),
              isDir = false,
              copyOnly = true,
              verified = false,
              manifest = emptyList(),
            ),
        )
        raw = FileOutputStream(targetFile)
        buffered = raw.buffered(COPY_BUFFER_BYTES)
      } catch (t: Throwable) {
        runCatching { FileInfo.deleteTree(slotDir) }
        activeSlotIds -= slotId
        throw t
      }
    }

    private fun noteWrittenBytes(count: Long) {
      bytesSinceSpaceCheck += count
      if (bytesSinceSpaceCheck >= STREAM_SPACE_CHECK_INTERVAL_BYTES) {
        bytesSinceSpaceCheck = 0L
        checkFreeSpace(itemsDir, STREAM_SPACE_CHECK_INTERVAL_BYTES, includeVaultHeadroom = true)
      }
    }

    override fun write(b: Int) {
      if (aborted) throw IOException("Stream aborted")
      buffered.write(b)
      noteWrittenBytes(1L)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
      if (aborted) throw IOException("Stream aborted")
      if (len > 0) {
        noteWrittenBytes(len.toLong())
      }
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
      activeSlotIds -= slotId
    }

    override fun close() {
      if (closed) {
        if (aborted) runCatching { FileInfo.deleteTree(slotDir) }
        activeSlotIds -= slotId
        return
      }
      closed = true
      var committed = false
      try {
        buffered.flush()
        runCatching { raw.fd.sync() }
        buffered.close()
        if (!aborted) {
          withVaultLockBlocking {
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
            fsyncDirectory(slotDir)
            fsyncDirectory(itemsDir)
            committed = true
            notifyVaultChanged()
          }
        }
      } finally {
        if (aborted || !committed) {
          runCatching { FileInfo.deleteTree(slotDir) }
        }
        activeSlotIds -= slotId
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
