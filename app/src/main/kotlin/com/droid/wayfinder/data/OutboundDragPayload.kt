// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.os.Process
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.LruCache
import android.view.View
import androidx.annotation.VisibleForTesting
import androidx.core.content.FileProvider
import com.droid.wayfinder.PrivilegedDocumentsAlias
import com.droid.wayfinder.R
import com.droid.wayfinder.ui.icuString
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Resolved cross-app drag-and-drop payload ready for [View.startDragAndDrop].
 *
 * @property clipData System [ClipData] carrying grantable `content://` URIs, or a plain-text label
 *   for same-window-only drags when no item can be represented externally.
 * @property hasContentUris True when [clipData] contains at least one grantable `content://` URI.
 * @property allWritable True when every URI in [clipData] is verified write-grantable by this
 *   process (enabling [View.DRAG_FLAG_GLOBAL_URI_WRITE]).
 * @property desktopHomeScreenCompatible True when every dragged item resolved to a canonical
 *   [MediaStore] or [DocumentsContract] URI accepted by Android desktop Launcher's
 *   `HomeScreenFilesProvider` (never true when falling back to `WayfinderFileProvider`).
 */
data class OutboundDragPayload(
    val clipData: ClipData,
    val hasContentUris: Boolean,
    val allWritable: Boolean,
    val desktopHomeScreenCompatible: Boolean,
) {
    /** Returns the [View.startDragAndDrop] flags matching this payload's grantable permissions. */
    fun dragFlags(): Int {
        if (!hasContentUris) return 0
        var flags = View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_OPAQUE or View.DRAG_FLAG_GLOBAL_URI_READ
        if (allWritable) {
            flags = flags or View.DRAG_FLAG_GLOBAL_URI_WRITE
        }
        return flags
    }
}

/**
 * Resolves single or multi-item selections (files and folders) into cross-app drag-and-drop
 * [OutboundDragPayload]s compatible with Android desktop Home Screen (`Launcher3`
 * `HomeScreenFilesProvider`), the system Files app (`DocumentsUI`), and general Android drop
 * targets.
 *
 * Resolution strategy for local shared-storage files and directories:
 * 1. Canonical [MediaStore.Files] URIs (`content://media/external_primary/file/<id>` on primary
 *    storage, or `content://media/<volume>/file/<id>` on removable volumes), resolved in a single
 *    batched SQLite query and verified grantable via [LocalUriResolver.checkMediaReadWriteGrant].
 *    Works for both files and directories on Android 17 (`HomeScreenFilesMediaStoreProvider`) and
 *    Android 17 QPR2+ (`FileOperationServiceProxy` -> `MediaStore.getDocumentUri`).
 * 2. Persisted SAF tree-backed [DocumentsContract] URIs (`buildDocumentUriUsingTree`) when
 *    Wayfinder holds a covering tree grant, or direct `DocumentsContract` URIs when Wayfinder
 *    holds `MANAGE_DOCUMENTS`.
 * 3. `WayfinderFileProvider` fallback for regular local files (including staged cache copies and
 *    hidden dotfiles), which never sets [OutboundDragPayload.desktopHomeScreenCompatible].
 */
object OutboundDragResolver {

    const val MAX_OUTBOUND_DRAG_URIS = 128
    private const val MAX_PREWARM_URIS = 256
    private const val MEDIA_BATCH_QUERY_CHUNK_SIZE = 64
    private const val CACHE_MAX_ENTRIES = 1024
    private const val CACHE_TTL_MS = 10 * 60_000L
    private const val MAIN_THREAD_FALLBACK_MAX_CANDIDATES = 16
    private const val PREWARM_MEDIA_SCAN_TIMEOUT_MS = 850L

    /** Optional test hook overriding [PrivilegedDocumentsAlias.hasManageDocuments] in unit tests. */
    @VisibleForTesting
    internal var manageDocumentsOverride: Boolean? = null

    /**
     * Bare extra key prefix inspected by Android 17+ `Launcher3` `SystemDragControllerImpl` /
     * `FileOperationServiceProxy.isSupportedUntrusted` during `ACTION_DRAG_STARTED` (when Android
     * hides `ClipData` URIs from other windows). Mirrors Launcher3's own `markSupportedUntrusted`
     * convention alongside `DocumentsUI`'s `clipper:opType` and `clipper:srcParent`.
     */
    internal const val LAUNCHER_HOME_SCREEN_DRAG_EXTRA_KEY = "clipper:"

    /**
     * `DocumentsUI` `DocumentClipper.SRC_PARENT_KEY` carrying the `DocumentsContract` parent
     * directory URI of the dragged items so `MoveJob` can execute an atomic `<1ms`
     * [DocumentsContract.moveDocument] rename instead of falling back to slow recursive byte-copy
     * + delete (and progress notifications) on folders.
     */
    internal const val CLIPPER_SRC_PARENT_EXTRA = "clipper:srcParent"

    private val LAUNCHER_REJECTED_MIMES = setOf(
        ClipDescription.MIMETYPE_TEXT_INTENT,
        "application/vnd.android.activity",
        "application/vnd.android.shortcut",
        "application/vnd.android.task",
    )

    private val STAGED_CACHE_SUBDIRS = listOf("remote-open", "root-open", "zip-open", "picker")

    private data class ResolvedDragItem(
        val uri: Uri,
        val mimeType: String,
        val writable: Boolean,
        val desktopHomeScreenCompatible: Boolean,
        val srcParentUri: Uri? = null,
    )

    private data class CachedDragEntry(
        val resolved: ResolvedDragItem?,
        val createdAtElapsedMs: Long,
    )

    private val resolvedCache = LruCache<String, CachedDragEntry>(CACHE_MAX_ENTRIES)

    /** Clears all pre-warmed drag resolution entries after file mutations or in tests. */
    fun invalidateCache() {
        synchronized(resolvedCache) {
            resolvedCache.evictAll()
        }
    }

    /**
     * Pre-resolves and caches outbound drag URI metadata off the main thread for selected and
     * visible items so starting a drag on the UI thread requires zero blocking disk or Binder IPC.
     */
    fun prewarm(
        ctx: Context,
        paths: List<String>,
        safMounts: List<SafMount> = emptyList(),
        knownDirPaths: Set<String> = emptySet(),
        primaryStorageRoot: String = LocalUriResolver.defaultPrimaryRoot(),
    ) {
        if (paths.isEmpty()) return
        val capped = if (paths.size > MAX_PREWARM_URIS) paths.subList(0, MAX_PREWARM_URIS) else paths
        resolveItems(
            ctx = ctx,
            cappedPaths = capped,
            safMounts = safMounts,
            knownDirPaths = knownDirPaths,
            primaryStorageRoot = primaryStorageRoot,
            preferCache = true,
            populateCache = true,
            allowBlockingIpc = true,
        )
    }

    private fun cacheKey(path: String, safMountsSig: Int): String =
        "$safMountsSig|${FsPath.normalize(path)}"

    private data class LocalCandidate(
        val index: Int,
        val rawPath: String,
        val canonical: File,
        val isDir: Boolean,
        val volumeName: String?,
        val eligibleForHomeScreen: Boolean,
    )

    private data class MediaRowMatch(
        val uri: Uri,
        val mimeType: String?,
    )

    /**
     * Builds an [OutboundDragPayload] for [paths], or returns `null` when [paths] is empty.
     *
     * When [preferCache] is true (used on the UI thread at drag start), items pre-resolved on
     * `Dispatchers.IO` via [prewarm] are served directly from memory without disk stats or Binder
     * IPC, and any uncached items run with [allowBlockingIpc] = `false` to avoid UI stalls.
     */
    fun buildPayload(
        ctx: Context,
        paths: List<String>,
        safMounts: List<SafMount> = emptyList(),
        knownDirPaths: Set<String> = emptySet(),
        primaryStorageRoot: String = LocalUriResolver.defaultPrimaryRoot(),
        preferCache: Boolean = false,
        allowBlockingIpc: Boolean = true,
        initialCopyMode: Boolean = false,
    ): OutboundDragPayload? {
        if (paths.isEmpty()) return null
        val cappedPaths = if (paths.size > MAX_OUTBOUND_DRAG_URIS) {
            paths.subList(0, MAX_OUTBOUND_DRAG_URIS)
        } else {
            paths
        }

        val resolvedByIndex = resolveItems(
            ctx = ctx,
            cappedPaths = cappedPaths,
            safMounts = safMounts,
            knownDirPaths = knownDirPaths,
            primaryStorageRoot = primaryStorageRoot,
            preferCache = preferCache,
            populateCache = true,
            allowBlockingIpc = allowBlockingIpc,
        )

        val resolvedItems = resolvedByIndex.filterNotNull()
        val label = if (paths.size == 1) {
            FsPath.name(paths[0]).ifEmpty { ctx.getString(R.string.drag_single_file_fallback) }
        } else {
            ctx.icuString(R.string.drag_items_count_plural, paths.size)
        }
        if (resolvedItems.isEmpty()) {
            return OutboundDragPayload(
                clipData = ClipData.newPlainText(label, label),
                hasContentUris = false,
                allWritable = false,
                desktopHomeScreenCompatible = false,
            )
        }

        val allWritable = resolvedItems.all { it.writable }
        val mimeTypes = resolvedItems.map { it.mimeType }.distinct().toTypedArray()
        val description = ClipDescription(label, mimeTypes)
        val homeScreenCompatible = resolvedItems.size == cappedPaths.size &&
            resolvedItems.all { it.desktopHomeScreenCompatible }
        if (homeScreenCompatible) {
            val distinctParents = resolvedItems.map { it.srcParentUri }.distinct()
            val commonParentUri = distinctParents.singleOrNull()
            val opType = if (initialCopyMode || !allWritable) {
                InboundDropResolver.DOCS_UI_OP_COPY
            } else {
                InboundDropResolver.DOCS_UI_OP_MOVE
            }
            description.extras = PersistableBundle().apply {
                putString(LAUNCHER_HOME_SCREEN_DRAG_EXTRA_KEY, "")
                putInt(InboundDropResolver.CLIPPER_OP_TYPE_EXTRA, opType)
                if (commonParentUri != null) {
                    putString(CLIPPER_SRC_PARENT_EXTRA, commonParentUri.toString())
                }
            }
        }

        val clip = ClipData(description, ClipData.Item(resolvedItems[0].uri))
        for (i in 1 until resolvedItems.size) {
            clip.addItem(ClipData.Item(resolvedItems[i].uri))
        }
        return OutboundDragPayload(
            clipData = clip,
            hasContentUris = true,
            allWritable = allWritable,
            desktopHomeScreenCompatible = homeScreenCompatible,
        )
    }

    private fun resolveItems(
        ctx: Context,
        cappedPaths: List<String>,
        safMounts: List<SafMount>,
        knownDirPaths: Set<String>,
        primaryStorageRoot: String,
        preferCache: Boolean,
        populateCache: Boolean,
        allowBlockingIpc: Boolean,
    ): Array<ResolvedDragItem?> {
        val primaryNorm = FsPath.normalize(primaryStorageRoot)
        val mountsSig = safMounts.hashCode()
        val nowElapsed = SystemClock.elapsedRealtime()
        val resolvedByIndex = arrayOfNulls<ResolvedDragItem>(cappedPaths.size)
        val uncachedIndices = ArrayList<Int>(cappedPaths.size)

        if (preferCache) {
            synchronized(resolvedCache) {
                for (i in cappedPaths.indices) {
                    val p = cappedPaths[i]
                    if (p.contains('\u0000')) continue
                    val cached = resolvedCache.get(cacheKey(p, mountsSig))
                    if (cached != null && nowElapsed - cached.createdAtElapsedMs <= CACHE_TTL_MS) {
                        resolvedByIndex[i] = cached.resolved
                    } else {
                        uncachedIndices += i
                    }
                }
            }
            if (uncachedIndices.isEmpty()) return resolvedByIndex
        } else {
            for (i in cappedPaths.indices) uncachedIndices += i
        }

        val persistedPerms = runCatching { ctx.contentResolver.persistedUriPermissions }.getOrDefault(emptyList())
        val persistedReadPrefixes = persistedPerms
            .filter { it.isReadPermission }
            .map { perm -> perm.uri to (perm.uri.toString().trimEnd('/') + "/") }
        val persistedWritePrefixes = persistedPerms
            .filter { it.isWritePermission }
            .map { perm -> perm.uri to (perm.uri.toString().trimEnd('/') + "/") }
        val hasManageDocuments = manageDocumentsOverride ?: PrivilegedDocumentsAlias.hasManageDocuments(ctx)
        val canonicalPrimary = runCatching { File(primaryStorageRoot).canonicalPath }.getOrDefault(primaryNorm)
        val cacheRoot = ctx.cacheDir.path
        val canonicalCacheRoot = runCatching { ctx.cacheDir.canonicalPath }.getOrDefault(cacheRoot)
        val symlinkStopRoots = setOf(primaryNorm, canonicalPrimary, "/storage", cacheRoot, canonicalCacheRoot)
        val normalizedKnownDirs = if (knownDirPaths.isEmpty()) {
            emptySet()
        } else {
            knownDirPaths.mapTo(HashSet(knownDirPaths.size)) { FsPath.normalize(it) }
        }

        val localCandidates = ArrayList<LocalCandidate>(uncachedIndices.size)

        for (i in uncachedIndices) {
            val path = cappedPaths[i]
            if (path.contains('\u0000')) continue
            if (FsPath.isSaf(path) || FsPath.isDoc(path)) {
                resolvedByIndex[i] = resolveDocOrSafItem(
                    ctx = ctx,
                    path = path,
                    safMounts = safMounts,
                    knownDirPaths = knownDirPaths,
                    normalizedKnownDirs = normalizedKnownDirs,
                    primaryStorageRoot = primaryStorageRoot,
                    persistedReadPrefixes = persistedReadPrefixes,
                    persistedWritePrefixes = persistedWritePrefixes,
                    hasManageDocuments = hasManageDocuments,
                    allowBlockingIpc = allowBlockingIpc,
                )
                continue
            }
            if (!FsPath.isLocalFile(path)) continue
            if (LocalUriResolver.isTrashPath(path)) continue
            if (LocalUriResolver.hasSymlinkAncestor(path, symlinkStopRoots)) continue
            val canonical = runCatching { File(path).canonicalFile }.getOrNull() ?: continue
            if (!canonical.exists()) continue
            if (LocalUriResolver.isTrashPath(canonical.path)) continue
            val isDir = FileInfo.isDirectoryNoFollow(canonical.path)
            val isRegularFile = !isDir && FileInfo.isRegularFileNoFollow(canonical.path)
            if (!isDir && !isRegularFile) continue
            if (isStorageRoot(canonical.path, canonicalPrimary) || isStorageRoot(path, primaryNorm)) continue

            val stagedCache = isAllowedStagedCachePath(ctx, canonical)
            val excluded = LocalUriResolver.isExcludedFromExternalResolution(ctx, canonical.path, path)
            // Never expose app-private dirs, /Android/data, /Android/obb, external_files, or hidden ancestor trees.
            if (excluded && !stagedCache) continue
            if (!stagedCache && LocalUriResolver.hasHiddenAncestorDirectory(canonical, primaryStorageRoot)) continue

            val hasHiddenOrNoMedia = LocalUriResolver.hasNoMediaOrHiddenSegment(canonical, primaryStorageRoot)
            val eligibleForHomeScreen = !excluded && !hasHiddenOrNoMedia
            val volumeName = if (eligibleForHomeScreen) {
                detectMediaVolumeName(ctx, canonical, path, primaryNorm, canonicalPrimary)
            } else {
                null
            }
            localCandidates += LocalCandidate(
                index = i,
                rawPath = path,
                canonical = canonical,
                isDir = isDir,
                volumeName = volumeName,
                eligibleForHomeScreen = eligibleForHomeScreen,
            )
        }

        // Batched MediaStore.Files lookup across eligible local files and directories.
        // On a cold UI-thread cache miss (allowBlockingIpc == false), bound candidate count while
        // still allowing primary-storage RELATIVE_PATH fallback for typical selections (<= 16 items).
        val allEligibleMediaCandidates = localCandidates
            .filter { it.eligibleForHomeScreen && it.volumeName != null }
        val eligibleMediaCandidates = if (!allowBlockingIpc && allEligibleMediaCandidates.size > MAIN_THREAD_FALLBACK_MAX_CANDIDATES) {
            emptyList()
        } else {
            allEligibleMediaCandidates
        }
        val allowRelFallback = allowBlockingIpc || eligibleMediaCandidates.size <= MAIN_THREAD_FALLBACK_MAX_CANDIDATES
        val mediaMatchesByIndex = HashMap(
            resolveMediaStoreFilesBatch(
                ctx = ctx,
                candidates = eligibleMediaCandidates,
                primaryStorageRoot = primaryStorageRoot,
                canonicalPrimary = canonicalPrimary,
                allowRelativeFallback = allowRelFallback,
            ),
        )
        // Scan eligible local items (e.g. newly created folders) not yet indexed in MediaStore.
        // When running off the UI thread (allowBlockingIpc == true, such as prewarm on Dispatchers.IO),
        // await the scan briefly and re-query so newly created folders resolve immediately on first drag.
        if (Build.FINGERPRINT != "robolectric" && LocalUriResolver.isMediaStoreAvailable(ctx)) {
            val missingCandidates = eligibleMediaCandidates.filter { it.index !in mediaMatchesByIndex }
            val missingPaths = missingCandidates.map { it.canonical.path }.distinct()
            if (missingPaths.isNotEmpty()) {
                if (allowBlockingIpc && missingPaths.size <= 32) {
                    val latch = CountDownLatch(missingPaths.size)
                    val started = runCatching {
                        MediaScannerConnection.scanFile(
                            ctx.applicationContext,
                            missingPaths.toTypedArray(),
                            null,
                        ) { _, _ -> latch.countDown() }
                        true
                    }.getOrDefault(false)
                    if (started) {
                        runCatching { latch.await(PREWARM_MEDIA_SCAN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                        mediaMatchesByIndex.putAll(
                            resolveMediaStoreFilesBatch(
                                ctx = ctx,
                                candidates = missingCandidates,
                                primaryStorageRoot = primaryStorageRoot,
                                canonicalPrimary = canonicalPrimary,
                                allowRelativeFallback = true,
                            ),
                        )
                    }
                } else {
                    runCatching {
                        MediaScannerConnection.scanFile(ctx.applicationContext, missingPaths.toTypedArray(), null, null)
                    }
                }
            }
        }
        val unindexedEligibleIndices = allEligibleMediaCandidates
            .filter { it.index !in mediaMatchesByIndex }
            .mapTo(HashSet()) { it.index }

        for (candidate in localCandidates) {
            val localSrcParentUri = if (candidate.eligibleForHomeScreen) {
                resolveLocalSrcParentUri(
                    ctx = ctx,
                    candidate = candidate,
                    primaryStorageRoot = primaryStorageRoot,
                    canonicalPrimary = canonicalPrimary,
                    persistedPerms = persistedPerms,
                )
            } else {
                null
            }
            val mediaMatch = mediaMatchesByIndex[candidate.index]
            if (mediaMatch != null) {
                val (canRead, canWrite) = LocalUriResolver.checkMediaReadWriteGrant(ctx, mediaMatch.uri)
                if (canRead) {
                    resolvedByIndex[candidate.index] = ResolvedDragItem(
                        uri = mediaMatch.uri,
                        mimeType = sanitizeDragMimeType(mediaMatch.mimeType, candidate.canonical.name, candidate.isDir),
                        writable = canWrite,
                        desktopHomeScreenCompatible = true,
                        srcParentUri = localSrcParentUri,
                    )
                    continue
                }
            }

            if (candidate.eligibleForHomeScreen) {
                val treeDocUri = LocalUriResolver.findPersistedTreeDocumentUri(
                    ctx = ctx,
                    path = candidate.rawPath,
                    primaryStorageRoot = primaryStorageRoot,
                    requireWrite = false,
                    cachedPerms = persistedPerms,
                )
                if (treeDocUri != null &&
                    hasReadUriGrant(ctx, treeDocUri, persistedReadPrefixes, hasManageDocuments)
                ) {
                    unindexedEligibleIndices.remove(candidate.index)
                    resolvedByIndex[candidate.index] = ResolvedDragItem(
                        uri = treeDocUri,
                        mimeType = sanitizeDragMimeType(null, candidate.canonical.name, candidate.isDir),
                        writable = hasWriteUriGrant(
                            ctx = ctx,
                            uri = treeDocUri,
                            persistedWritePrefixes = persistedWritePrefixes,
                            hasManageDocuments = hasManageDocuments,
                            allowBlockingIpc = allowBlockingIpc,
                        ),
                        desktopHomeScreenCompatible = true,
                        srcParentUri = localSrcParentUri,
                    )
                    continue
                }

                if (hasManageDocuments) {
                    val directDocUri = SystemDocumentsBridge.toDocumentsContractUri(
                        path = candidate.canonical.path,
                        tree = false,
                        primaryStorageRoot = canonicalPrimary,
                    ) ?: SystemDocumentsBridge.toDocumentsContractUri(
                        path = candidate.rawPath,
                        tree = false,
                        primaryStorageRoot = primaryStorageRoot,
                    )
                    if (directDocUri != null) {
                        unindexedEligibleIndices.remove(candidate.index)
                        resolvedByIndex[candidate.index] = ResolvedDragItem(
                            uri = directDocUri,
                            mimeType = sanitizeDragMimeType(null, candidate.canonical.name, candidate.isDir),
                            writable = candidate.canonical.canWrite(),
                            desktopHomeScreenCompatible = true,
                            srcParentUri = localSrcParentUri,
                        )
                        continue
                    }
                }
            }

            // Non-excluded regular local files (including top-level dotfiles) and explicitly staged cache files
            // fall back to WayfinderFileProvider without setting desktopHomeScreenCompatible.
            if (!candidate.isDir) {
                val fpUri = runCatching {
                    FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", candidate.canonical)
                }.getOrNull()
                if (fpUri != null) {
                    val writable = !isAllowedStagedCachePath(ctx, candidate.canonical) && candidate.canonical.canWrite()
                    resolvedByIndex[candidate.index] = ResolvedDragItem(
                        uri = fpUri,
                        mimeType = sanitizeDragMimeType(null, candidate.canonical.name, isDir = false),
                        writable = writable,
                        desktopHomeScreenCompatible = false,
                    )
                }
            }
        }

        if (populateCache) {
            val stamp = SystemClock.elapsedRealtime()
            synchronized(resolvedCache) {
                for (i in uncachedIndices) {
                    if (i in unindexedEligibleIndices) continue
                    if (!allowBlockingIpc && resolvedByIndex[i] == null) continue
                    val p = cappedPaths[i]
                    if (p.contains('\u0000')) continue
                    resolvedCache.put(
                        cacheKey(p, mountsSig),
                        CachedDragEntry(resolved = resolvedByIndex[i], createdAtElapsedMs = stamp),
                    )
                }
            }
        }
        return resolvedByIndex
    }

    private fun resolveLocalSrcParentUri(
        ctx: Context,
        candidate: LocalCandidate,
        primaryStorageRoot: String,
        canonicalPrimary: String,
        persistedPerms: List<android.content.UriPermission>,
    ): Uri? {
        val rawParent = FsPath.parent(candidate.rawPath)
        if (!rawParent.isNullOrBlank()) {
            LocalUriResolver.findPersistedTreeDocumentUri(
                ctx = ctx,
                path = rawParent,
                primaryStorageRoot = primaryStorageRoot,
                requireWrite = false,
                cachedPerms = persistedPerms,
            )?.let { return it }
        }
        val canonicalParent = candidate.canonical.parent
        if (!canonicalParent.isNullOrBlank()) {
            SystemDocumentsBridge.toDocumentsContractUri(
                path = canonicalParent,
                tree = false,
                primaryStorageRoot = canonicalPrimary,
            )?.let { return it }
        }
        return rawParent?.takeIf { it.isNotBlank() }?.let {
            SystemDocumentsBridge.toDocumentsContractUri(
                path = it,
                tree = false,
                primaryStorageRoot = primaryStorageRoot,
            )
        }
    }

    /**
     * Returns true when [path] is a storage volume root (`/`, `/storage`, `/storage/emulated/0`,
     * `/storage/emulated/10`, `/storage/<vol>`, or [primaryStorageRoot]) that must never be dragged
     * externally onto the desktop home screen.
     */
    internal fun isStorageRoot(path: String, primaryStorageRoot: String): Boolean {
        val norm = FsPath.normalize(path)
        val primaryNorm = FsPath.normalize(primaryStorageRoot)
        if (norm.isEmpty() || norm == "/" || norm == "/storage" ||
            norm == "/storage/emulated" || norm == "/storage/self" || norm == primaryNorm
        ) {
            return true
        }
        if (norm.startsWith("/storage/emulated/")) {
            val rest = norm.removePrefix("/storage/emulated/")
            return rest.isNotEmpty() && !rest.contains('/')
        }
        if (norm.startsWith("/storage/")) {
            val rest = norm.removePrefix("/storage/")
            return rest.isNotEmpty() && !rest.contains('/')
        }
        return false
    }

    /**
     * Sanitizes a drag item MIME type so concrete types are always emitted and wildcard
     * (all-types or type-wildcard) or Launcher-reserved intent/activity MIME types never cause
     * Android Launcher3 to reject a file or folder drag during `ACTION_DRAG_STARTED`.
     */
    internal fun sanitizeDragMimeType(rawMime: String?, fallbackName: String, isDir: Boolean): String {
        if (isDir) return DocumentsContract.Document.MIME_TYPE_DIR
        val candidates = listOf(rawMime, LocalUriResolver.mimeTypeForPath(fallbackName))
        for (candidate in candidates) {
            val clean = candidate?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: continue
            if (!clean.contains('/') || clean.endsWith("/*") || clean == "*/*") continue
            if (clean in LAUNCHER_REJECTED_MIMES) continue
            return clean
        }
        return "application/octet-stream"
    }

    private fun resolveDocOrSafItem(
        ctx: Context,
        path: String,
        safMounts: List<SafMount>,
        knownDirPaths: Set<String>,
        normalizedKnownDirs: Set<String>,
        primaryStorageRoot: String,
        persistedReadPrefixes: List<Pair<Uri, String>>,
        persistedWritePrefixes: List<Pair<Uri, String>>,
        hasManageDocuments: Boolean,
        allowBlockingIpc: Boolean,
    ): ResolvedDragItem? {
        val docUri = SystemDocumentsBridge.toDocumentsContractUri(
            path = path,
            tree = false,
            safMounts = safMounts,
            primaryStorageRoot = primaryStorageRoot,
        ) ?: return null
        if (!hasReadUriGrant(ctx, docUri, persistedReadPrefixes, hasManageDocuments)) return null

        val normPath = FsPath.normalize(path)
        val isDir = path in knownDirPaths ||
            normPath in normalizedKnownDirs ||
            (allowBlockingIpc &&
                runCatching { ctx.contentResolver.getType(docUri) == DocumentsContract.Document.MIME_TYPE_DIR }
                    .getOrDefault(false))
        val leafName = SystemDocumentsBridge.displayNameOf(path) ?: FsPath.name(path)
        val mime = sanitizeDragMimeType(null, leafName, isDir)
        val writable = hasWriteUriGrant(
            ctx = ctx,
            uri = docUri,
            persistedWritePrefixes = persistedWritePrefixes,
            hasManageDocuments = hasManageDocuments,
            allowBlockingIpc = allowBlockingIpc,
        )
        val homeScreenCompatible = !leafName.startsWith(".")
        val parentPath = when {
            FsPath.isDoc(normPath) -> SystemDocumentsBridge.parentOf(normPath)
            FsPath.isSaf(normPath) -> FsPath.parent(normPath)?.takeIf { it != normPath && FsPath.isSaf(it) }
            else -> null
        }
        val parentDocUri = parentPath?.let {
            SystemDocumentsBridge.toDocumentsContractUri(
                path = it,
                tree = false,
                safMounts = safMounts,
                primaryStorageRoot = primaryStorageRoot,
            )
        }
        return ResolvedDragItem(
            uri = docUri,
            mimeType = mime,
            writable = writable,
            desktopHomeScreenCompatible = homeScreenCompatible,
            srcParentUri = parentDocUri,
        )
    }

    private fun detectMediaVolumeName(
        ctx: Context,
        canonical: File,
        rawPath: String,
        primaryNorm: String,
        canonicalPrimary: String,
    ): String? {
        if (FsPath.isWithin(canonicalPrimary, canonical.path) || FsPath.isWithin(primaryNorm, rawPath)) {
            return MediaStore.VOLUME_EXTERNAL_PRIMARY
        }
        val detected = runCatching {
            ctx.getSystemService(StorageManager::class.java)
                ?.getStorageVolume(canonical)
                ?.mediaStoreVolumeName
        }.getOrNull()?.takeIf { it.isNotBlank() }
        if (detected != null) return detected

        val norm = FsPath.normalize(canonical.path)
        if (norm.startsWith("/storage/")) {
            val vol = norm.removePrefix("/storage/").substringBefore('/')
            if (vol.isNotBlank() && vol != "emulated" && vol != "self") {
                return vol.lowercase()
            }
        }
        return null
    }

    private fun resolveMediaStoreFilesBatch(
        ctx: Context,
        candidates: List<LocalCandidate>,
        primaryStorageRoot: String,
        canonicalPrimary: String,
        allowRelativeFallback: Boolean = true,
    ): Map<Int, MediaRowMatch> {
        if (candidates.isEmpty() || !LocalUriResolver.isMediaStoreAvailable(ctx)) return emptyMap()
        val result = HashMap<Int, MediaRowMatch>(candidates.size)
        val byVolume = candidates.groupBy { it.volumeName!! }
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DATA,
            MediaStore.Files.FileColumns.MIME_TYPE,
        )

        for ((volumeName, group) in byVolume) {
            val collectionUri = MediaStore.Files.getContentUri(volumeName)
            val pathToCandidates = HashMap<String, MutableList<LocalCandidate>>(group.size * 2)
            for (cand in group) {
                val absPath = File(cand.rawPath).absolutePath
                pathToCandidates.getOrPut(cand.canonical.path) { mutableListOf() }.add(cand)
                if (absPath != cand.canonical.path) {
                    pathToCandidates.getOrPut(absPath) { mutableListOf() }.add(cand)
                }
            }

            val uniquePaths = pathToCandidates.keys.toList()
            for (chunk in uniquePaths.chunked(MEDIA_BATCH_QUERY_CHUNK_SIZE)) {
                val placeholders = chunk.joinToString(",") { "?" }
                val selection = "${MediaStore.Files.FileColumns.DATA} IN ($placeholders)"
                runCatching {
                    ctx.contentResolver.query(
                        collectionUri,
                        projection,
                        selection,
                        chunk.toTypedArray(),
                        null,
                    )?.use { c ->
                        val idIdx = c.getColumnIndex(MediaStore.Files.FileColumns._ID)
                        val dataIdx = c.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                        val mimeIdx = c.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
                        if (idIdx < 0 || dataIdx < 0) return@use
                        while (c.moveToNext()) {
                            if (c.isNull(idIdx) || c.isNull(dataIdx)) continue
                            val id = c.getLong(idIdx)
                            if (id < 0L) continue
                            val dataPath = c.getString(dataIdx) ?: continue
                            val mime = if (mimeIdx >= 0 && !c.isNull(mimeIdx)) c.getString(mimeIdx) else null
                            val matched = pathToCandidates[dataPath] ?: continue
                            val itemUri = MediaStore.Files.getContentUri(volumeName, id)
                            val rowMatch = MediaRowMatch(uri = itemUri, mimeType = mime)
                            for (cand in matched) {
                                result.putIfAbsent(cand.index, rowMatch)
                            }
                        }
                    }
                }
            }

            // Fallback for primary storage mount-prefix aliases (e.g. /sdcard vs /storage/emulated/N).
            if (allowRelativeFallback && volumeName == MediaStore.VOLUME_EXTERNAL_PRIMARY) {
                val rootPaths = LocalMediaStoreUri.buildDataCandidates(primaryStorageRoot, canonicalPrimary)
                var fallbackQueries = 0
                for (cand in group) {
                    if (cand.index in result) continue
                    if (fallbackQueries++ >= 16) break
                    val candPaths = LocalMediaStoreUri.buildDataCandidates(cand.rawPath, cand.canonical.path)
                    val rel = candPaths.firstNotNullOfOrNull { p ->
                        rootPaths.firstNotNullOfOrNull { root ->
                            LocalMediaStoreUri.relativeLocationInPrimaryStorage(p, root)
                        }
                    } ?: continue
                    queryPrimaryRelativeMediaFile(ctx, collectionUri, rel)?.let { result[cand.index] = it }
                }
            }
        }
        return result
    }

    private fun queryPrimaryRelativeMediaFile(
        ctx: Context,
        collectionUri: Uri,
        rel: LocalMediaStoreUri.RelativeMediaLocation,
    ): MediaRowMatch? {
        val (selection, args) = if (rel.relativePath == "/") {
            "${MediaStore.Files.FileColumns.VOLUME_NAME} = ? AND " +
                "(${MediaStore.Files.FileColumns.RELATIVE_PATH} = ? OR ${MediaStore.Files.FileColumns.RELATIVE_PATH} = ?) AND " +
                "${MediaStore.Files.FileColumns.DISPLAY_NAME} = ?" to
                arrayOf(MediaStore.VOLUME_EXTERNAL_PRIMARY, "/", "", rel.displayName)
        } else {
            "${MediaStore.Files.FileColumns.VOLUME_NAME} = ? AND " +
                "${MediaStore.Files.FileColumns.RELATIVE_PATH} = ? AND " +
                "${MediaStore.Files.FileColumns.DISPLAY_NAME} = ?" to
                arrayOf(MediaStore.VOLUME_EXTERNAL_PRIMARY, rel.relativePath, rel.displayName)
        }
        return runCatching {
            ctx.contentResolver.query(
                collectionUri,
                arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.MIME_TYPE),
                selection,
                args,
                null,
            )?.use { c ->
                if (!c.moveToFirst()) return@use null
                val idIdx = c.getColumnIndex(MediaStore.Files.FileColumns._ID)
                if (idIdx < 0 || c.isNull(idIdx)) return@use null
                val id = c.getLong(idIdx)
                if (id < 0L) return@use null
                val mimeIdx = c.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
                val mime = if (mimeIdx >= 0 && !c.isNull(mimeIdx)) c.getString(mimeIdx) else null
                MediaRowMatch(
                    uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, id),
                    mimeType = mime,
                )
            }
        }.getOrNull()
    }

    private fun hasReadUriGrant(
        ctx: Context,
        uri: Uri,
        persistedReadPrefixes: List<Pair<Uri, String>>,
        hasManageDocuments: Boolean,
    ): Boolean {
        val uriStr = uri.toString()
        if (persistedReadPrefixes.any { (permUri, prefix) -> uri == permUri || uriStr.startsWith(prefix) }) {
            return true
        }
        if (hasManageDocuments) return true
        if (uri.authority == SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY &&
            !DocumentsContract.isTreeUri(uri)
        ) {
            return false
        }
        return ctx.checkUriPermission(
            uri,
            Process.myPid(),
            Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasWriteUriGrant(
        ctx: Context,
        uri: Uri,
        persistedWritePrefixes: List<Pair<Uri, String>>,
        hasManageDocuments: Boolean,
        allowBlockingIpc: Boolean,
    ): Boolean {
        val uriStr = uri.toString()
        if (persistedWritePrefixes.any { (permUri, prefix) -> uri == permUri || uriStr.startsWith(prefix) }) {
            return true
        }
        if (hasManageDocuments) {
            // Do not assume MANAGE_DOCUMENTS implies write support: read-only DocumentsProviders or
            // read-only SAF trees expose documents without write/create/move/delete flags.
            return allowBlockingIpc && queryDocumentWritable(ctx, uri)
        }
        if (uri.authority == SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY &&
            !DocumentsContract.isTreeUri(uri)
        ) {
            return false
        }
        return ctx.checkUriPermission(
            uri,
            Process.myPid(),
            Process.myUid(),
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun queryDocumentWritable(ctx: Context, uri: Uri): Boolean = runCatching {
        ctx.contentResolver.query(
            uri,
            arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
            null,
            null,
            null,
        )?.use { c ->
            if (!c.moveToFirst()) return@use false
            val idx = c.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
            if (idx < 0 || c.isNull(idx)) return@use false
            val flags = c.getInt(idx)
            val writeMask = DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE or
                DocumentsContract.Document.FLAG_SUPPORTS_MOVE or
                DocumentsContract.Document.FLAG_SUPPORTS_DELETE
            (flags and writeMask) != 0
        } ?: false
    }.getOrDefault(false)

    private fun isAllowedStagedCachePath(ctx: Context, canonicalFile: File): Boolean {
        val cacheRoot = runCatching { ctx.cacheDir.canonicalFile }.getOrDefault(ctx.cacheDir)
        return STAGED_CACHE_SUBDIRS.any { sub ->
            val subDir = File(cacheRoot, sub)
            val rawSubDir = File(ctx.cacheDir, sub)
            FsPath.isWithin(subDir.path, canonicalFile.path) ||
                FsPath.isWithin(rawSubDir.path, canonicalFile.path)
        }
    }
}
