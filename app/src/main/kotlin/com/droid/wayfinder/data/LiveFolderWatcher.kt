// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.util.EnumSet
import java.util.Locale

/** MediaStore collection bucket inferred from a `content://media/...` notification URI. */
enum class MediaWatchCollection {
    Images,
    Downloads,
    Video,
    Audio,
    Files,
}

/** Pure classification of a `MediaStore` URI without depending on [android.net.Uri]. */
sealed interface ClassifiedMediaUriParts {
    data object Ignore : ClassifiedMediaUriParts
    data class Item(
        val collection: MediaWatchCollection,
        val volumeName: String = MediaStore.VOLUME_EXTERNAL,
    ) : ClassifiedMediaUriParts
    data class Collection(val collection: MediaWatchCollection) : ClassifiedMediaUriParts
}

/** Outcome of resolving a single `MediaStore` item URI to a validated local parent folder. */
sealed interface MediaRowResolution {
    /** Row is still being written (`IS_PENDING = 1`); callers hide reloads until commit when `!showHidden`. */
    data class Pending(val parentDir: String?) : MediaRowResolution

    /** Row is committed (`IS_PENDING = 0`) and maps safely to [parentDir] within a known storage root. */
    data class Resolved(val parentDir: String) : MediaRowResolution

    /** Row no longer exists (e.g. deleted) or lacks path columns; fall back to [collection]. */
    data class Fallback(val collection: MediaWatchCollection) : MediaRowResolution

    /** Row points to a forbidden system/private/traversal/out-of-roots path and must be ignored. */
    data object Ignored : MediaRowResolution
}

/** Normalized change signal delivered to [LiveFolderWatchPlanner.plan]. */
sealed interface WatchSignal {
    data class DirectoryChanged(
        val dirPath: String,
        val fileName: String? = null,
        val isSelfChange: Boolean = false,
    ) : WatchSignal

    data class MediaCollectionChanged(
        val collection: MediaWatchCollection,
    ) : WatchSignal
}

/** Lightweight snapshot of an open tab for pure refresh planning. */
data class WatchedTabSnapshot(
    val id: Long,
    val path: String,
    val isVisible: Boolean,
    val existingChildPaths: Set<String> = emptySet(),
)

/** Targeted, minimal refresh plan computed from one debounced batch of filesystem / MediaStore signals. */
data class LiveRefreshPlan(
    val reloadVisibleLocalTabIds: Set<Long> = emptySet(),
    val reloadVisibleRecentsTabIds: Set<Long> = emptySet(),
    val reloadVisibleMarkedTabIds: Set<Long> = emptySet(),
    val staleBackgroundTabIds: Set<Long> = emptySet(),
    val invalidateRecentsCache: Boolean = false,
    val changedLocalDirs: Set<String> = emptySet(),
) {
    val isEmpty: Boolean
        get() = reloadVisibleLocalTabIds.isEmpty() &&
            reloadVisibleRecentsTabIds.isEmpty() &&
            reloadVisibleMarkedTabIds.isEmpty() &&
            staleBackgroundTabIds.isEmpty() &&
            !invalidateRecentsCache
}

/** Snapshot of current browser state read on the main thread when planning a debounced auto-refresh. */
data class LiveWatchContext(
    val tabs: List<WatchedTabSnapshot>,
    val localRoots: List<String>,
    val primaryRoot: String,
    val trashDir: String,
    val markedPaths: Set<String>,
    val privateDirs: List<String>,
    val showHidden: Boolean,
)

private inline fun <T> tryOrNullNonFatal(block: () -> T): T? =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

private inline fun tryIgnoreNonFatal(block: () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
    }
}

/**
 * Pure classification, path-validation, and targeted refresh planning for live folder auto-refresh.
 *
 * Kept free of Android framework state so every URI parser, traversal guard, and refresh-scoping rule
 * can be verified directly with JVM unit and fuzz tests.
 */
object LiveFolderWatchPlanner {
    private const val MAX_PATH_CHARS = 4096
    private const val MAX_USER_ID_DIGITS = 9
    @android.annotation.SuppressLint("SdCardPath")
    private val PRIMARY_STORAGE_ALIASES = listOf("/sdcard", "/storage/self/primary")

    private val DOWNLOAD_ROOT_SEGMENTS = setOf("download", "downloads")
    private val IMAGE_ROOT_SEGMENTS = setOf("pictures", "dcim", "download", "downloads")
    private val VIDEO_ROOT_SEGMENTS = setOf("movies", "dcim", "pictures", "download", "downloads")
    private val AUDIO_ROOT_SEGMENTS = setOf(
        "music",
        "recordings",
        "audiobooks",
        "podcasts",
        "download",
        "downloads",
        "ringtones",
        "notifications",
        "alarms",
    )

    fun classifyMediaUri(uri: Uri?): ClassifiedMediaUriParts {
        if (uri == null) return ClassifiedMediaUriParts.Collection(MediaWatchCollection.Files)
        return classifyMediaUriParts(
            scheme = uri.scheme,
            authority = uri.authority,
            pathSegments = uri.pathSegments.orEmpty(),
        )
    }

    /**
     * Classifies a `content://media/...` URI into an [ClassifiedMediaUriParts.Item] (specific row ID),
     * a broad [ClassifiedMediaUriParts.Collection], or [ClassifiedMediaUriParts.Ignore] (non-MediaStore,
     * malformed volume/authority, or `internal` system media).
     */
    fun classifyMediaUriParts(
        scheme: String?,
        authority: String?,
        pathSegments: List<String>,
    ): ClassifiedMediaUriParts {
        if (!scheme.equals("content", ignoreCase = true)) return ClassifiedMediaUriParts.Ignore
        val rawAuth = authority ?: return ClassifiedMediaUriParts.Ignore
        val cleanAuth = if ('@' in rawAuth) {
            val userPart = rawAuth.substringBefore('@')
            if (userPart.isEmpty() ||
                userPart.length > MAX_USER_ID_DIGITS ||
                !userPart.all { it in '0'..'9' } ||
                userPart.toIntOrNull() == null
            ) {
                return ClassifiedMediaUriParts.Ignore
            }
            rawAuth.substringAfter('@')
        } else {
            rawAuth
        }
        if (!cleanAuth.equals(MediaStore.AUTHORITY, ignoreCase = true)) return ClassifiedMediaUriParts.Ignore
        if (pathSegments.isEmpty()) return ClassifiedMediaUriParts.Collection(MediaWatchCollection.Files)

        val rawVolume = pathSegments[0]
        if (rawVolume.isEmpty() ||
            rawVolume == "." ||
            rawVolume == ".." ||
            rawVolume.any { it < ' ' || it == '\u007f' || it == '/' || it == '\\' }
        ) {
            return ClassifiedMediaUriParts.Ignore
        }
        val volume = rawVolume.lowercase(Locale.ROOT)
        if (volume == "internal") return ClassifiedMediaUriParts.Ignore

        if (pathSegments.any { seg -> seg.any { it < ' ' || it == '\u007f' } }) {
            return ClassifiedMediaUriParts.Ignore
        }

        val tail = pathSegments.drop(1).map { it.lowercase(Locale.ROOT) }
        val collection = when {
            "images" in tail -> MediaWatchCollection.Images
            "downloads" in tail -> MediaWatchCollection.Downloads
            "video" in tail -> MediaWatchCollection.Video
            "audio" in tail -> MediaWatchCollection.Audio
            else -> MediaWatchCollection.Files
        }

        val last = pathSegments.last()
        val hasNumericId = pathSegments.size >= 3 &&
            last.isNotEmpty() &&
            last.all { it in '0'..'9' } &&
            last.toLongOrNull()?.let { it >= 0L } == true

        return if (hasNumericId) {
            ClassifiedMediaUriParts.Item(collection = collection, volumeName = volume)
        } else {
            ClassifiedMediaUriParts.Collection(collection)
        }
    }

    /**
     * Validates untrusted `_data` and `relative_path` columns returned by [MediaStore] and resolves them
     * to a safe local parent directory inside [knownRoots], rejecting control characters, traversal,
     * `Android/data` & `Android/obb`, private app directories, and system prefixes.
     */
    fun resolveMediaRowParentDir(
        dataPath: String?,
        relativePath: String?,
        isPending: Boolean,
        collection: MediaWatchCollection,
        primaryRoot: String,
        knownRoots: List<String>,
        privateDirs: List<String> = emptyList(),
        volumeName: String = MediaStore.VOLUME_EXTERNAL,
    ): MediaRowResolution {
        val normRoots = sanitizeLocalRoots(knownRoots)
        val normPrimary = normalizeLocalSlashes(primaryRoot)
        val normPrivate = privateDirs.filter { !hasControlChars(it) }.map { normalizeLocalSlashes(it) }

        val hasData = !dataPath.isNullOrBlank()
        val hasRelative = !relativePath.isNullOrBlank()
        if (!hasData && !hasRelative) {
            return if (isPending) MediaRowResolution.Pending(null) else MediaRowResolution.Fallback(collection)
        }

        val fromData = if (!dataPath.isNullOrBlank()) {
            validateDataParentDir(dataPath, normPrimary, normRoots, normPrivate)
        } else {
            null
        }
        if (fromData != null) {
            return if (isPending) MediaRowResolution.Pending(fromData) else MediaRowResolution.Resolved(fromData)
        }

        val targetRootForRel = resolveRootForVolume(volumeName, normPrimary, normRoots)
        val fromRel = if (!relativePath.isNullOrBlank() && targetRootForRel != null) {
            validateRelativeParentDir(relativePath, targetRootForRel, normRoots, normPrivate)
        } else {
            null
        }
        if (fromRel != null) {
            return if (isPending) MediaRowResolution.Pending(fromRel) else MediaRowResolution.Resolved(fromRel)
        }

        return MediaRowResolution.Ignored
    }

    private fun resolveRootForVolume(
        volumeName: String,
        normPrimary: String,
        normRoots: List<String>,
    ): String? {
        val vol = volumeName.lowercase(Locale.ROOT)
        if (vol.isEmpty() || vol == MediaStore.VOLUME_EXTERNAL || vol == MediaStore.VOLUME_EXTERNAL_PRIMARY) {
            return normPrimary.takeIf { it != "/" && FsPath.isLocalFile(it) }
        }
        return normRoots.firstOrNull { root ->
            root.substringAfterLast('/').equals(vol, ignoreCase = true)
        }
    }

    private fun hasControlChars(s: String): Boolean =
        s.any { it < ' ' || it == '\u007f' }

    /** Normalizes a local path while collapsing consecutive internal `/` characters (unlike [FsPath.normalize]). */
    internal fun normalizeLocalSlashes(path: String): String {
        if (!FsPath.isLocal(path)) return FsPath.normalize(path)
        val segs = path.split('/').filter { it.isNotEmpty() }
        return if (segs.isEmpty()) "/" else "/" + segs.joinToString("/")
    }

    private fun sanitizeLocalRoots(roots: List<String>): List<String> =
        roots
            .filter { FsPath.isLocalFile(it) && !hasControlChars(it) }
            .map { normalizeLocalSlashes(it) }
            .filter { it != "/" && FsPath.isLocalFile(it) }
            .distinct()

    private fun rewritePrimaryStorageAlias(rawData: String, normPrimary: String): String {
        if (normPrimary == "/" || !FsPath.isLocalFile(normPrimary)) return rawData
        for (alias in PRIMARY_STORAGE_ALIASES) {
            if (rawData == alias) return normPrimary
            if (rawData.startsWith("$alias/")) {
                return normPrimary + rawData.removePrefix(alias)
            }
        }
        return rawData
    }

    private fun validateDataParentDir(
        rawData: String,
        normPrimary: String,
        normRoots: List<String>,
        normPrivate: List<String>,
    ): String? {
        if (rawData.length > MAX_PATH_CHARS || hasControlChars(rawData) || !rawData.startsWith('/')) return null
        val rawSegments = rawData.split('/').filter { it.isNotEmpty() }
        if (rawSegments.isEmpty() || rawSegments.size > FsPath.MAX_DEPTH) return null
        if (rawSegments.any { it == "." || it == ".." || it.contains('\\') }) return null

        val rawCollapsed = "/" + rawSegments.joinToString("/")
        val candidateData = if (normRoots.any { FsPath.isWithin(it, rawCollapsed) }) {
            rawCollapsed
        } else {
            rewritePrimaryStorageAlias(rawCollapsed, normPrimary)
        }
        val segments = candidateData.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.size > FsPath.MAX_DEPTH) return null
        if (segments.any { it == "." || it == ".." || it.contains('\\') }) return null

        val clean = "/" + segments.joinToString("/")
        if (!FsPath.isLocalFile(clean) || isForbiddenPath(clean, normPrivate)) return null
        val parent = FsPath.parent(clean) ?: return null
        if (!FsPath.isLocalFile(parent) || isForbiddenPath(parent, normPrivate)) return null
        if (normRoots.none { FsPath.isWithin(it, parent) }) return null
        return parent
    }

    private fun validateRelativeParentDir(
        rawRel: String,
        targetRoot: String,
        normRoots: List<String>,
        normPrivate: List<String>,
    ): String? {
        if (rawRel.length > MAX_PATH_CHARS || hasControlChars(rawRel) || rawRel.contains('\\')) return null
        if (targetRoot == "/" || !FsPath.isLocalFile(targetRoot)) return null
        val trimmed = rawRel.trim('/')
        val candidate = if (trimmed.isEmpty()) {
            targetRoot
        } else {
            val segments = trimmed.split('/')
            if (segments.size > FsPath.MAX_DEPTH) return null
            if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
            FsPath.normalize("$targetRoot/${segments.joinToString("/")}")
        }
        if (!FsPath.isLocalFile(candidate) || isForbiddenPath(candidate, normPrivate)) return null
        if (normRoots.none { FsPath.isWithin(it, candidate) }) return null
        return candidate
    }

    internal fun isForbiddenPath(path: String, privateDirs: List<String>): Boolean {
        if (path == "/") return true
        if (RecentFiles.FORBIDDEN_SYSTEM_PREFIXES.any { FsPath.isWithin(it, path) }) return true
        if (DirectoryIndex.hasRestrictedAndroidAppSegment(path)) return true
        if (privateDirs.any { FsPath.isWithin(it, path) }) return true
        return false
    }

    /**
     * Off-main-thread filesystem confinement verification for [dirPath]:
     *  - Must be an existing real directory (not a symlink) via `NOFOLLOW_LINKS`.
     *  - No intermediate segment between the containing root in [knownRoots] and [dirPath] may be a symlink.
     *  - Canonical target must not resolve into system, `Android/data`, `Android/obb`, or [privateDirs],
     *    and must remain inside a canonicalized root from [knownRoots] (when [knownRoots] is non-empty).
     */
    fun isSafeExistingWatchDir(
        dirPath: String,
        knownRoots: List<String> = emptyList(),
        privateDirs: List<String> = emptyList(),
    ): Boolean {
        if (!FsPath.isLocalFile(dirPath) || dirPath.length > MAX_PATH_CHARS || hasControlChars(dirPath)) return false
        val normDir = normalizeLocalSlashes(dirPath)
        if (!FsPath.isLocalFile(normDir)) return false
        val normPrivate = buildList {
            for (p in privateDirs) {
                if (!hasControlChars(p)) {
                    val np = normalizeLocalSlashes(p)
                    add(np)
                    tryOrNullNonFatal { File(np).canonicalPath }?.let { add(normalizeLocalSlashes(it)) }
                }
            }
        }.distinct()
        if (isForbiddenPath(normDir, normPrivate)) return false

        val nioPath = tryOrNullNonFatal { Paths.get(normDir) } ?: return false
        val isRealDir = tryOrNullNonFatal {
            Files.isDirectory(nioPath, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(nioPath)
        } ?: false
        if (!isRealDir || FileInfo.isSymlink(normDir)) return false

        val normRoots = sanitizeLocalRoots(knownRoots)
        val matchedRoot = normRoots
            .filter { FsPath.isWithin(it, normDir) }
            .maxByOrNull { it.length }
        if (normRoots.isNotEmpty() && matchedRoot == null) return false

        // When knownRoots are supplied, walk every intermediate segment between normDir and matchedRoot
        // (stopping at matchedRoot so host/OEM mount symlinks above the storage root do not reject valid roots)
        // and fail closed if depth exceeds FsPath.MAX_DEPTH or matchedRoot is not reached.
        if (matchedRoot != null) {
            var cur: File? = File(normDir)
            var steps = 0
            var reachedRoot = false
            while (cur != null) {
                if (++steps > FsPath.MAX_DEPTH) return false
                val curNorm = normalizeLocalSlashes(cur.path)
                if (curNorm == matchedRoot) {
                    reachedRoot = true
                    break
                }
                if (FileInfo.isSymlink(curNorm)) return false
                cur = cur.parentFile
            }
            if (!reachedRoot) return false
        }

        val canonicalDir = tryOrNullNonFatal { normalizeLocalSlashes(File(normDir).canonicalPath) } ?: return false
        if (isForbiddenPath(canonicalDir, normPrivate)) return false
        if (normRoots.isNotEmpty()) {
            val canonicalRoots = normRoots.mapNotNull { r ->
                tryOrNullNonFatal { normalizeLocalSlashes(File(r).canonicalPath) }
            }
            if (canonicalRoots.none { FsPath.isWithin(it, canonicalDir) }) return false
        }
        return true
    }

    /**
     * Queries a single `MediaStore` item URI for `_data`, `relative_path`, and `is_pending`
     * with [MediaStore.QUERY_ARG_MATCH_PENDING] = [MediaStore.MATCH_INCLUDE] so pending rows
     * owned by other apps (SystemUI screenshots, browser downloads) are observed instead of
     * returning an empty cursor under Android 11+'s default `MATCH_EXCLUDE` filter.
     * Must only be called on a background I/O thread.
     */
    fun queryMediaStoreRow(
        context: Context,
        uri: Uri,
        collection: MediaWatchCollection,
        volumeName: String,
        primaryRoot: String,
        knownRoots: List<String>,
        privateDirs: List<String>,
        cancellationSignal: CancellationSignal? = null,
    ): MediaRowResolution {
        if (cancellationSignal?.isCanceled == true) return MediaRowResolution.Ignored
        val projection = arrayOf(
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.IS_PENDING,
        )
        val queryArgs = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        val lexical = try {
            context.contentResolver.query(uri, projection, queryArgs, cancellationSignal)?.use { c ->
                if (!c.moveToFirst()) return@use MediaRowResolution.Fallback(collection)
                val dataIdx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                val relIdx = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                val pendingIdx = c.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                val dataPath = if (dataIdx >= 0 && !c.isNull(dataIdx)) c.getString(dataIdx) else null
                val relPath = if (relIdx >= 0 && !c.isNull(relIdx)) c.getString(relIdx) else null
                val isPending = pendingIdx >= 0 && !c.isNull(pendingIdx) && c.getInt(pendingIdx) != 0
                resolveMediaRowParentDir(
                    dataPath = dataPath,
                    relativePath = relPath,
                    isPending = isPending,
                    collection = collection,
                    primaryRoot = primaryRoot,
                    knownRoots = knownRoots,
                    privateDirs = privateDirs,
                    volumeName = volumeName,
                )
            } ?: MediaRowResolution.Fallback(collection)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (cancellationSignal?.isCanceled == true) return MediaRowResolution.Ignored
            MediaRowResolution.Fallback(collection)
        }

        // Verify existing resolved directories do not traverse intermediate symlinks on disk.
        val resolvedDir = when (lexical) {
            is MediaRowResolution.Resolved -> lexical.parentDir
            is MediaRowResolution.Pending -> lexical.parentDir
            else -> null
        }
        if (resolvedDir != null && File(resolvedDir).exists()) {
            if (!isSafeExistingWatchDir(resolvedDir, knownRoots, privateDirs)) {
                return MediaRowResolution.Ignored
            }
        }
        return lexical
    }

    /** True when at least one visible tab displays a local folder or a local-backed virtual collection. */
    fun hasVisibleLocalOrCollectionInterest(tabs: List<WatchedTabSnapshot>): Boolean =
        tabs.any { it.isVisible && isLocalOrCollectionPath(it.path) }

    /** True when any open tab (visible or background) could be affected by local filesystem changes. */
    fun hasAnyLocalOrCollectionInterest(tabs: List<WatchedTabSnapshot>): Boolean =
        tabs.any { isLocalOrCollectionPath(it.path) }

    fun isLocalOrCollectionPath(path: String): Boolean {
        val norm = normalizeLocalSlashes(path)
        return FsPath.isLocalFile(norm) ||
            norm == FsPath.RECENTS_ROOT ||
            norm == FsPath.STARRED_ROOT ||
            norm == FsPath.TRASH_ROOT ||
            FsPath.tagOf(norm) != null
    }

    /**
     * Returns the small set (at most 1–2) of currently visible local non-archive directories safe to watch
     * with [FileObserver].
     */
    fun visibleWatchableLocalDirs(
        tabs: List<WatchedTabSnapshot>,
        localRoots: List<String>,
        privateDirs: List<String>,
    ): Set<String> {
        val normRoots = sanitizeLocalRoots(localRoots)
        val normPrivate = privateDirs.filter { !hasControlChars(it) }.map { normalizeLocalSlashes(it) }
        val out = LinkedHashSet<String>(2)
        for (t in tabs) {
            if (!t.isVisible) continue
            if (hasControlChars(t.path)) continue
            val norm = normalizeLocalSlashes(t.path)
            if (!FsPath.isLocalFile(norm)) continue
            if (isForbiddenPath(norm, normPrivate)) continue
            if (normRoots.isNotEmpty() && normRoots.none { FsPath.isWithin(it, norm) }) continue
            out += norm
        }
        return out
    }

    /**
     * True when [dirPath] is a local folder that can contain items from [collection] (used when a
     * `MediaStore` notification carries only a collection-level URI or refers to a deleted row).
     */
    fun matchesMediaCollection(
        dirPath: String,
        collection: MediaWatchCollection,
        localRoots: List<String>,
        trashDir: String = "",
    ): Boolean {
        if (hasControlChars(dirPath)) return false
        val norm = FsPath.normalize(dirPath)
        if (!FsPath.isLocalFile(norm)) return false
        if ((trashDir.isNotEmpty() && TrashManager.isWithinIgnoreCase(trashDir, norm)) ||
            TrashManager.isTrashSegmentPath(norm)
        ) {
            return false
        }
        if (DirectoryIndex.hasRestrictedAndroidAppSegment(norm)) return false

        val matchedRoot = sanitizeLocalRoots(localRoots)
            .filter { FsPath.isWithin(it, norm) }
            .maxByOrNull { it.length }
            ?: return false

        if (collection == MediaWatchCollection.Files) return true

        val rel = norm.removePrefix(matchedRoot).trimStart('/')
        if (rel.isEmpty()) return false
        val segments = rel.split('/').filter { it.isNotEmpty() }.map { it.lowercase(Locale.ROOT) }
        if (segments.isEmpty()) return false
        val top = segments.first()

        return when (collection) {
            MediaWatchCollection.Downloads -> top in DOWNLOAD_ROOT_SEGMENTS
            MediaWatchCollection.Images ->
                top in IMAGE_ROOT_SEGMENTS ||
                    segments.any { "screenshot" in it || "screencap" in it }
            MediaWatchCollection.Video ->
                top in VIDEO_ROOT_SEGMENTS ||
                    segments.any { "screenshot" in it || "screen" in it || "recording" in it }
            MediaWatchCollection.Audio -> top in AUDIO_ROOT_SEGMENTS
            MediaWatchCollection.Files -> true
        }
    }

    private fun hasHiddenSegmentRelativeToRoots(path: String, localRoots: List<String>): Boolean {
        val norm = FsPath.normalize(path)
        val root = localRoots
            .map { FsPath.normalize(it) }
            .filter { it != "/" && FsPath.isWithin(it, norm) }
            .maxByOrNull { it.length }
        val rel = if (root != null) norm.removePrefix(root).trimStart('/') else norm.trimStart('/')
        if (rel.isEmpty()) return false
        return rel.split('/').any { it.startsWith('.') }
    }

    /**
     * Computes which visible tabs should silently reload, which background tabs should be marked stale,
     * and whether `recentsCache` should be invalidated for a coalesced batch of [signals].
     */
    fun plan(
        signals: Collection<WatchSignal>,
        tabs: List<WatchedTabSnapshot>,
        localRoots: List<String>,
        trashDir: String,
        markedPaths: Set<String>,
        showHidden: Boolean,
        privateDirs: List<String> = emptyList(),
    ): LiveRefreshPlan {
        if (signals.isEmpty()) return LiveRefreshPlan()

        val normRoots = sanitizeLocalRoots(localRoots)
        val normTrash = normalizeLocalSlashes(trashDir)
        val normPrivate = privateDirs.filter { !hasControlChars(it) }.map { normalizeLocalSlashes(it) }
        val normMarked = markedPaths.filter { !hasControlChars(it) }.map { normalizeLocalSlashes(it) }
        val reloadLocal = LinkedHashSet<Long>()
        val reloadRecents = LinkedHashSet<Long>()
        val reloadMarked = LinkedHashSet<Long>()
        val staleBg = LinkedHashSet<Long>()
        val changedDirs = LinkedHashSet<String>()
        var invalidateRecents = false

        for (signal in signals) {
            when (signal) {
                is WatchSignal.DirectoryChanged -> {
                    if (hasControlChars(signal.dirPath) || signal.dirPath.contains('\\')) continue
                    if (!FsPath.isLocalFile(signal.dirPath)) continue
                    val dirSegs = signal.dirPath.split('/').filter { it.isNotEmpty() }
                    if (dirSegs.isEmpty() || dirSegs.size > FsPath.MAX_DEPTH) continue
                    if (dirSegs.any { it == "." || it == ".." }) continue
                    val fileName = signal.fileName
                    if (fileName != null && hasControlChars(fileName)) continue
                    if (!signal.isSelfChange && !showHidden && fileName != null && fileName.startsWith(".")) {
                        continue
                    }
                    val dir = "/" + dirSegs.joinToString("/")
                    if (!FsPath.isLocalFile(dir)) continue
                    if (isForbiddenPath(dir, normPrivate)) continue
                    if (normRoots.isEmpty() || normRoots.none { FsPath.isWithin(it, dir) }) continue
                    val inTrash = (normTrash.isNotEmpty() && normTrash != "/" &&
                        TrashManager.isWithinIgnoreCase(normTrash, dir)) ||
                        TrashManager.isTrashSegmentPath(dir)
                    val hiddenDir = hasHiddenSegmentRelativeToRoots(dir, normRoots)
                    val affectsRecents = !inTrash && !hiddenDir && (fileName == null || !fileName.startsWith("."))
                    if (affectsRecents) {
                        invalidateRecents = true
                        changedDirs += dir
                    }

                    val parentOfDir = FsPath.parent(dir)
                    val affectsMarked = normMarked.any { mp ->
                        mp == dir || FsPath.parent(mp) == dir
                    }

                    for (tab in tabs) {
                        val tabPath = normalizeLocalSlashes(tab.path)
                        when {
                            FsPath.isLocalFile(tabPath) -> {
                                val directMatch = tabPath == dir
                                val parentMatch = parentOfDir != null &&
                                    tabPath == parentOfDir &&
                                    (signal.isSelfChange || dir !in tab.existingChildPaths)
                                if (directMatch || parentMatch) {
                                    if (tab.isVisible) reloadLocal += tab.id else staleBg += tab.id
                                }
                            }
                            tabPath == FsPath.TRASH_ROOT -> {
                                if (inTrash) {
                                    if (tab.isVisible) reloadLocal += tab.id else staleBg += tab.id
                                }
                            }
                            tabPath == FsPath.RECENTS_ROOT -> {
                                if (affectsRecents) {
                                    if (tab.isVisible) reloadRecents += tab.id else staleBg += tab.id
                                }
                            }
                            tabPath == FsPath.STARRED_ROOT || FsPath.tagOf(tabPath) != null -> {
                                if (affectsMarked) {
                                    if (tab.isVisible) reloadMarked += tab.id else staleBg += tab.id
                                }
                            }
                        }
                    }
                }

                is WatchSignal.MediaCollectionChanged -> {
                    invalidateRecents = true
                    val col = signal.collection
                    val affectsMarked = normMarked.any { mp ->
                        val parent = FsPath.parent(mp) ?: mp
                        matchesMediaCollection(parent, col, normRoots, normTrash)
                    }
                    for (tab in tabs) {
                        val tabPath = normalizeLocalSlashes(tab.path)
                        when {
                            FsPath.isLocalFile(tabPath) -> {
                                if (matchesMediaCollection(tabPath, col, normRoots, normTrash)) {
                                    if (tab.isVisible) reloadLocal += tab.id else staleBg += tab.id
                                }
                            }
                            tabPath == FsPath.RECENTS_ROOT -> {
                                if (tab.isVisible) reloadRecents += tab.id else staleBg += tab.id
                            }
                            tabPath == FsPath.STARRED_ROOT || FsPath.tagOf(tabPath) != null -> {
                                if (affectsMarked) {
                                    if (tab.isVisible) reloadMarked += tab.id else staleBg += tab.id
                                }
                            }
                        }
                    }
                }
            }
        }

        // A tab scheduled for immediate visible reload does not also need to be marked stale.
        staleBg.removeAll(reloadLocal)
        staleBg.removeAll(reloadRecents)
        staleBg.removeAll(reloadMarked)

        return LiveRefreshPlan(
            reloadVisibleLocalTabIds = reloadLocal,
            reloadVisibleRecentsTabIds = reloadRecents,
            reloadVisibleMarkedTabIds = reloadMarked,
            staleBackgroundTabIds = staleBg,
            invalidateRecentsCache = invalidateRecents,
            changedLocalDirs = changedDirs,
        )
    }

    /**
     * Low-allocation, order-insensitive structural equality check for folder listings to suppress
     * no-op UI updates even when ext4/f2fs directory entry order differs across `readdir` calls.
     */
    fun entriesEquivalent(current: List<FileEntry>, updated: List<FileEntry>): Boolean {
        val n = current.size
        if (n != updated.size) return false
        var firstDiff = -1
        for (i in 0 until n) {
            if (current[i] != updated[i]) {
                firstDiff = i
                break
            }
        }
        if (firstDiff < 0) return true

        val remaining = n - firstDiff
        val byPath = HashMap<String, FileEntry>(remaining * 2)
        for (i in firstDiff until n) {
            val e = updated[i]
            byPath[e.path] = e
        }
        if (byPath.size != remaining) {
            return current.toSet() == updated.toSet()
        }
        for (i in firstDiff until n) {
            val e = current[i]
            val match = byPath.remove(e.path) ?: return false
            if (match != e) return false
        }
        return byPath.isEmpty()
    }
}

/** Handle representing an active local directory watch (typically backed by [FileObserver]). */
interface DirWatchHandle {
    fun stop()
}

/** Factory wrapping [FileObserver] creation so unit/integration tests can inject deterministic fakes. */
fun interface LocalDirObserverFactory {
    fun watch(
        dir: File,
        knownRoots: List<String>,
        privateDirs: List<String>,
        onEvent: (fileName: String?, isSelfChange: Boolean) -> Unit,
    ): DirWatchHandle?

    fun watch(dir: File, onEvent: (fileName: String?, isSelfChange: Boolean) -> Unit): DirWatchHandle? =
        watch(dir, emptyList(), emptyList(), onEvent)
}

/**
 * Default [LocalDirObserverFactory] backed by Android's kernel `inotify` [FileObserver].
 *
 * Watches strictly mutation events (never `MODIFY`, `ACCESS`, `OPEN`, or `ATTRIB`) so streaming
 * multi-gigabyte downloads and folder reads never flood callbacks.
 */
object AndroidFileObserverFactory : LocalDirObserverFactory {
    const val WATCH_MASK: Int =
        FileObserver.CREATE or
            FileObserver.DELETE or
            FileObserver.MOVED_FROM or
            FileObserver.MOVED_TO or
            FileObserver.CLOSE_WRITE or
            FileObserver.DELETE_SELF or
            FileObserver.MOVE_SELF

    override fun watch(
        dir: File,
        knownRoots: List<String>,
        privateDirs: List<String>,
        onEvent: (fileName: String?, isSelfChange: Boolean) -> Unit,
    ): DirWatchHandle? {
        if (!LiveFolderWatchPlanner.isSafeExistingWatchDir(dir.path, knownRoots, privateDirs)) return null
        return tryOrNullNonFatal {
            val observer = object : FileObserver(dir, WATCH_MASK) {
                override fun onEvent(event: Int, path: String?) {
                    val masked = event and ALL_EVENTS
                    // Ignore kernel IN_IGNORED (0x8000) emitted when stopWatching() tears down a watch.
                    if (masked == 0) return
                    val isSelf = (masked and (DELETE_SELF or MOVE_SELF)) != 0
                    onEvent(path, isSelf)
                }
            }
            observer.startWatching()
            object : DirWatchHandle {
                // Strong reference kept on the handle so the FileObserver is never GC'd while active.
                private var activeObserver: FileObserver? = observer
                override fun stop() {
                    val obs = activeObserver ?: return
                    activeObserver = null
                    tryIgnoreNonFatal { obs.stopWatching() }
                }
            }
        }
    }
}

/**
 * Coordinates lightweight, event-driven live folder auto-refresh while a Wayfinder window is visible:
 *  1. A single [ContentObserver] on [MediaStore.AUTHORITY_URI] catches screenshots, browser/DownloadManager
 *     downloads, and MediaProvider lower-FS writes (which bypass FUSE `inotify`).
 *  2. Targeted [FileObserver] handles on at most the 1–2 currently visible local directories catch direct
 *     POSIX/FUSE writes, `.nomedia` folders, and Linux VM writes instantaneously.
 *
 * Both layers coalesce bursts via a bounded single-worker flush loop (with trailing debounce plus a maximum
 * coalesce ceiling so steady event streams never starve updates and in-flight flushes are never cancelled by
 * trailing events), never perform I/O on the main thread, and tear down completely on `ON_STOP` / `onCleared`.
 */
class LiveFolderWatcher(
    private val context: Context,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val dirObserverFactory: LocalDirObserverFactory = AndroidFileObserverFactory,
    private val mediaRowResolver: (Uri, MediaWatchCollection, String, String, List<String>, List<String>, CancellationSignal?) -> MediaRowResolution = { uri, col, vol, primary, roots, priv, sig ->
        LiveFolderWatchPlanner.queryMediaStoreRow(context, uri, col, vol, primary, roots, priv, sig)
    },
    private val debounceMsProvider: () -> Long = { DEFAULT_DEBOUNCE_MS },
    private val maxCoalesceMsProvider: () -> Long = { DEFAULT_MAX_COALESCE_MS },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val snapshotProvider: () -> LiveWatchContext,
    private val rootsAndPrivateDirsProvider: () -> Pair<List<String>, List<String>> = {
        val snap = snapshotProvider()
        snap.localRoots to snap.privateDirs
    },
    private val onRefreshPlan: (LiveRefreshPlan) -> Unit,
) {
    companion object {
        const val DEFAULT_DEBOUNCE_MS = 250L
        const val DEFAULT_MAX_COALESCE_MS = 1_000L
        const val MAX_INDIVIDUAL_URI_RESOLVES = 8
        private const val MAX_PENDING_DIR_SIGNALS = 16
    }

    private data class PendingMediaItem(
        val collection: MediaWatchCollection,
        val volumeName: String,
    )

    private data class DirSyncTransition(
        val handlesToStop: List<DirWatchHandle> = emptyList(),
        val jobToCancel: Job? = null,
        val jobToStart: Job? = null,
    ) {
        fun applyOutsideLock() {
            jobToCancel?.cancel()
            handlesToStop.forEach { it.stop() }
            jobToStart?.start()
        }
    }

    private val lock = Any()
    private var active = false
    private var closed = false
    private var sessionGeneration = 0L
    private var dirSyncGeneration = 0L
    private var desiredDirs: Set<String> = emptySet()
    private val activeHandles = LinkedHashMap<String, DirWatchHandle>()
    private var mediaObserver: ContentObserver? = null

    private val pendingDirSignals = LinkedHashMap<String, WatchSignal.DirectoryChanged>()
    private val pendingItemUris = LinkedHashMap<Uri, PendingMediaItem>()
    private val pendingBroadCollections: EnumSet<MediaWatchCollection> = EnumSet.noneOf(MediaWatchCollection::class.java)
    private var hasPendingTimestamp = false
    private var firstPendingAtMs: Long = 0L
    private var lastEventAtMs: Long = 0L
    private var workerJob: Job? = null
    private var dirSyncJob: Job? = null

    internal val isMediaObserverRegistered: Boolean
        get() = synchronized(lock) { mediaObserver != null }

    internal fun activeWatchedDirs(): Set<String> =
        synchronized(lock) { activeHandles.keys.toSet() }

    /** Enables or disables all observers (driven by Activity `ON_START` / `ON_STOP`). */
    fun setActive(enabled: Boolean, visibleLocalDirs: Set<String>) {
        val normalizedVisible = visibleLocalDirs.mapTo(LinkedHashSet(visibleLocalDirs.size)) {
            LiveFolderWatchPlanner.normalizeLocalSlashes(it)
        }
        val (localRoots, privateDirs) = if (enabled && normalizedVisible.isNotEmpty()) {
            rootsAndPrivateDirsProvider()
        } else {
            emptyList<String>() to emptyList()
        }
        var shouldStart = false
        var syncTransition = DirSyncTransition()
        var workerToCancel: Job? = null
        var dirJobToCancel: Job? = null
        var toStop: List<DirWatchHandle> = emptyList()
        var obsToUnregister: ContentObserver? = null
        var gen = 0L
        synchronized(lock) {
            if (closed) return
            desiredDirs = normalizedVisible
            if (active == enabled) {
                if (enabled) {
                    syncTransition = syncDirHandlesLocked(normalizedVisible, localRoots, privateDirs)
                }
            } else {
                active = enabled
                sessionGeneration++
                dirSyncGeneration++
                gen = sessionGeneration
                if (enabled) {
                    shouldStart = true
                } else {
                    workerToCancel = workerJob
                    workerJob = null
                    dirJobToCancel = dirSyncJob
                    dirSyncJob = null
                    clearPendingLocked()
                    toStop = activeHandles.values.toList()
                    activeHandles.clear()
                    obsToUnregister = mediaObserver
                    mediaObserver = null
                }
            }
        }

        syncTransition.applyOutsideLock()
        if (shouldStart) {
            registerMediaObserver(gen)
            val (latestRoots, latestPrivate) = rootsAndPrivateDirsProvider()
            val startTransition = synchronized(lock) {
                if (active && !closed && sessionGeneration == gen) {
                    syncDirHandlesLocked(desiredDirs, latestRoots, latestPrivate)
                } else {
                    DirSyncTransition()
                }
            }
            startTransition.applyOutsideLock()
        } else {
            workerToCancel?.cancel()
            dirJobToCancel?.cancel()
            obsToUnregister?.let { obs -> tryIgnoreNonFatal { context.contentResolver.unregisterContentObserver(obs) } }
            toStop.forEach { it.stop() }
        }
    }

    /** Updates the set of currently visible local directories (at most 1–2) while active. */
    fun updateVisibleLocalDirs(visibleLocalDirs: Set<String>) {
        val normalizedVisible = visibleLocalDirs.mapTo(LinkedHashSet(visibleLocalDirs.size)) {
            LiveFolderWatchPlanner.normalizeLocalSlashes(it)
        }
        val fastSkip = synchronized(lock) {
            if (closed) true
            else if (desiredDirs == normalizedVisible && activeHandles.keys == normalizedVisible) true
            else if (!active) {
                desiredDirs = normalizedVisible
                true
            } else {
                false
            }
        }
        if (fastSkip) return

        val (localRoots, privateDirs) = rootsAndPrivateDirsProvider()
        val transition = synchronized(lock) {
            if (closed) return
            desiredDirs = normalizedVisible
            if (!active) return
            syncDirHandlesLocked(normalizedVisible, localRoots, privateDirs)
        }
        transition.applyOutsideLock()
    }

    /**
     * Re-verifies that [dirPath] has a live [DirWatchHandle] if it is still one of [desiredDirs]
     * (e.g. after a watched directory was deleted and recreated at the same path with a new inode).
     */
    fun ensureWatchingIfDesired(dirPath: String) {
        val norm = LiveFolderWatchPlanner.normalizeLocalSlashes(dirPath)
        val needsRebind = synchronized(lock) {
            !closed && active && norm in desiredDirs && norm !in activeHandles
        }
        if (!needsRebind) return

        val (localRoots, privateDirs) = rootsAndPrivateDirsProvider()
        val transition = synchronized(lock) {
            if (closed || !active || norm !in desiredDirs || norm in activeHandles) return
            syncDirHandlesLocked(desiredDirs, localRoots, privateDirs)
        }
        transition.applyOutsideLock()
    }

    /** Permanently shuts down all observers and cancels pending coroutines. */
    fun close() {
        val workerToCancel: Job?
        val dirJobToCancel: Job?
        val toStop: List<DirWatchHandle>
        val obsToUnregister: ContentObserver?
        synchronized(lock) {
            if (closed) return
            closed = true
            active = false
            sessionGeneration++
            dirSyncGeneration++
            workerToCancel = workerJob
            workerJob = null
            dirJobToCancel = dirSyncJob
            dirSyncJob = null
            clearPendingLocked()
            toStop = activeHandles.values.toList()
            activeHandles.clear()
            obsToUnregister = mediaObserver
            mediaObserver = null
        }
        workerToCancel?.cancel()
        dirJobToCancel?.cancel()
        obsToUnregister?.let { obs -> tryIgnoreNonFatal { context.contentResolver.unregisterContentObserver(obs) } }
        toStop.forEach { it.stop() }
    }

    private fun clearPendingLocked() {
        pendingDirSignals.clear()
        pendingItemUris.clear()
        pendingBroadCollections.clear()
        hasPendingTimestamp = false
        firstPendingAtMs = 0L
        lastEventAtMs = 0L
    }

    private fun hasPendingLocked(): Boolean =
        pendingDirSignals.isNotEmpty() || pendingItemUris.isNotEmpty() || pendingBroadCollections.isNotEmpty()

    private fun registerMediaObserver(expectedGen: Long) {
        val handler = Handler(Looper.getMainLooper())
        val obs = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uris: Collection<Uri?>, flags: Int) {
                onMediaStoreNotification(uris, flags)
            }

            override fun onChange(selfChange: Boolean, uri: Uri?, flags: Int) {
                onMediaStoreNotification(if (uri != null) listOf(uri) else emptyList(), flags)
            }

            override fun onChange(selfChange: Boolean, uri: Uri?) {
                onMediaStoreNotification(if (uri != null) listOf(uri) else emptyList(), 0)
            }
        }
        val registered = tryOrNullNonFatal {
            context.contentResolver.registerContentObserver(MediaStore.AUTHORITY_URI, true, obs)
            true
        } ?: false
        if (!registered) return

        val keep = synchronized(lock) {
            if (active && !closed && sessionGeneration == expectedGen && mediaObserver == null) {
                mediaObserver = obs
                true
            } else {
                false
            }
        }
        if (!keep) {
            tryIgnoreNonFatal { context.contentResolver.unregisterContentObserver(obs) }
        }
    }

    /**
     * Prepares directory handle removals and a lazy background sync job without allocating snapshots
     * or starting coroutines inside [lock].
     */
    private fun syncDirHandlesLocked(
        targetDirs: Set<String>,
        localRoots: List<String>,
        privateDirs: List<String>,
    ): DirSyncTransition {
        val removedKeys = activeHandles.keys.filter { it !in targetDirs }
        val removedHandles = removedKeys.mapNotNull { activeHandles.remove(it) }
        val toAdd = targetDirs.filter { it !in activeHandles }
        val gen = ++dirSyncGeneration
        val prevJob = dirSyncJob
        if (toAdd.isEmpty()) {
            dirSyncJob = null
            return DirSyncTransition(handlesToStop = removedHandles, jobToCancel = prevJob)
        }
        val lazyJob = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            for (dirPath in toAdd) {
                val stillWanted = synchronized(lock) { active && !closed && dirSyncGeneration == gen && dirPath in desiredDirs }
                if (!stillWanted) return@launch
                if (!LiveFolderWatchPlanner.isSafeExistingWatchDir(dirPath, localRoots, privateDirs)) {
                    continue
                }
                val handle = dirObserverFactory.watch(File(dirPath), localRoots, privateDirs) { fileName, isSelfChange ->
                    onLocalDirectoryEvent(dirPath, fileName, isSelfChange)
                } ?: continue
                val accepted = synchronized(lock) {
                    if (active && !closed && dirSyncGeneration == gen && dirPath in desiredDirs && dirPath !in activeHandles) {
                        activeHandles[dirPath] = handle
                        true
                    } else {
                        false
                    }
                }
                if (!accepted) handle.stop()
            }
        }
        dirSyncJob = lazyJob
        return DirSyncTransition(handlesToStop = removedHandles, jobToCancel = prevJob, jobToStart = lazyJob)
    }

    internal fun onLocalDirectoryEvent(dirPath: String, fileName: String?, isSelfChange: Boolean) {
        val normDir = LiveFolderWatchPlanner.normalizeLocalSlashes(dirPath)
        var deadHandleToStop: DirWatchHandle? = null
        var workerToStart: Job? = null
        synchronized(lock) {
            if (!active || closed) return
            if (isSelfChange) {
                // Watched inode was deleted or moved; drop the dead handle so a recreated directory can re-bind.
                deadHandleToStop = activeHandles.remove(normDir)
            }
            if (normDir !in pendingDirSignals && pendingDirSignals.size >= MAX_PENDING_DIR_SIGNALS) {
                pendingBroadCollections.add(MediaWatchCollection.Files)
            } else {
                val existing = pendingDirSignals[normDir]
                // Preserve non-hidden / self-change signals when coalescing multiple events on the same directory.
                val merged = when {
                    existing == null -> WatchSignal.DirectoryChanged(normDir, fileName, isSelfChange)
                    isSelfChange || existing.isSelfChange -> WatchSignal.DirectoryChanged(normDir, null, isSelfChange = true)
                    existing.fileName == null -> existing
                    fileName == null -> WatchSignal.DirectoryChanged(normDir, null, isSelfChange = false)
                    existing.fileName.startsWith(".") && !fileName.startsWith(".") ->
                        WatchSignal.DirectoryChanged(normDir, fileName, isSelfChange = false)
                    else -> existing
                }
                pendingDirSignals[normDir] = merged
            }
            workerToStart = noteEventAndEnsureWorkerLocked()
        }
        deadHandleToStop?.stop()
        workerToStart?.start()
    }

    internal fun onMediaStoreNotification(uris: Collection<Uri?>, flags: Int) {
        var workerToStart: Job? = null
        synchronized(lock) {
            if (!active || closed) return
            val isDelete = (flags and ContentResolver.NOTIFY_DELETE) != 0
            if (uris.isEmpty()) {
                pendingBroadCollections.add(MediaWatchCollection.Files)
                workerToStart = noteEventAndEnsureWorkerLocked()
            } else {
                var acceptedAny = false
                for (uri in uris) {
                    when (val classified = LiveFolderWatchPlanner.classifyMediaUri(uri)) {
                        ClassifiedMediaUriParts.Ignore -> continue
                        is ClassifiedMediaUriParts.Collection -> {
                            pendingBroadCollections.add(classified.collection)
                            acceptedAny = true
                        }
                        is ClassifiedMediaUriParts.Item -> {
                            if (uri == null) {
                                pendingBroadCollections.add(classified.collection)
                                acceptedAny = true
                            } else {
                                acceptedAny = true
                                if (isDelete || classified.collection in pendingBroadCollections) {
                                    pendingBroadCollections.add(classified.collection)
                                } else if (uri in pendingItemUris || pendingItemUris.size < MAX_INDIVIDUAL_URI_RESOLVES) {
                                    pendingItemUris[uri] = PendingMediaItem(classified.collection, classified.volumeName)
                                } else {
                                    // Burst exceeded cap: collapse into collection-level notifications to avoid query storms.
                                    pendingItemUris.values.forEach { pendingBroadCollections.add(it.collection) }
                                    pendingBroadCollections.add(classified.collection)
                                    pendingItemUris.clear()
                                }
                            }
                        }
                    }
                }
                if (acceptedAny) {
                    workerToStart = noteEventAndEnsureWorkerLocked()
                }
            }
        }
        workerToStart?.start()
    }

    private fun noteEventAndEnsureWorkerLocked(): Job? {
        val now = clockMs()
        if (!hasPendingTimestamp) {
            hasPendingTimestamp = true
            firstPendingAtMs = now
        }
        lastEventAtMs = now
        val current = workerJob
        if (current != null && !current.isCompleted && !current.isCancelled) return null
        val expectedGen = sessionGeneration
        val lazyWorker = scope.launch(start = CoroutineStart.LAZY) {
            runFlushLoop(expectedGen)
        }
        workerJob = lazyWorker
        return lazyWorker
    }

    private suspend fun runFlushLoop(expectedGen: Long) {
        val currentJob = currentCoroutineContext()[Job]
        try {
            while (currentCoroutineContext().isActive) {
                var waitMs = 0L
                var dirSignals: List<WatchSignal.DirectoryChanged> = emptyList()
                var itemUris: List<Pair<Uri, PendingMediaItem>> = emptyList()
                var broadCollections: Set<MediaWatchCollection> = emptySet()

                synchronized(lock) {
                    if (!active || closed || sessionGeneration != expectedGen || !hasPendingLocked()) {
                        if (workerJob === currentJob) workerJob = null
                        return
                    }
                    val now = clockMs()
                    val debounceMs = debounceMsProvider().coerceAtLeast(0L)
                    val maxCoalesceMs = maxOf(debounceMs, maxCoalesceMsProvider().coerceAtLeast(0L))
                    val waitByDebounce = (debounceMs - (now - lastEventAtMs).coerceAtLeast(0L)).coerceAtLeast(0L)
                    val waitByMaxCoalesce = (maxCoalesceMs - (now - firstPendingAtMs).coerceAtLeast(0L)).coerceAtLeast(0L)
                    val remainingWait = minOf(waitByDebounce, waitByMaxCoalesce)
                    if (remainingWait > 0L) {
                        waitMs = remainingWait
                    } else {
                        dirSignals = pendingDirSignals.values.toList()
                        itemUris = pendingItemUris.entries.map { it.key to it.value }
                        broadCollections = if (pendingBroadCollections.isEmpty()) {
                            emptySet()
                        } else {
                            EnumSet.copyOf(pendingBroadCollections)
                        }
                        clearPendingLocked()
                    }
                }

                if (waitMs > 0L) {
                    withContext(Dispatchers.Default) { delay(waitMs) }
                    continue
                }

                processDrainedBatch(expectedGen, dirSignals, itemUris, broadCollections)
            }
        } finally {
            synchronized(lock) {
                if (workerJob === currentJob) workerJob = null
            }
        }
    }

    private suspend fun processDrainedBatch(
        expectedGen: Long,
        dirSignals: List<WatchSignal.DirectoryChanged>,
        itemUris: List<Pair<Uri, PendingMediaItem>>,
        broadCollections: Set<MediaWatchCollection>,
    ) {
        if (dirSignals.isEmpty() && itemUris.isEmpty() && broadCollections.isEmpty()) return

        val initialCtx = snapshotProvider()
        val signals = ArrayList<WatchSignal>(dirSignals.size + itemUris.size + broadCollections.size)
        signals.addAll(dirSignals)
        for (col in broadCollections) {
            signals.add(WatchSignal.MediaCollectionChanged(col))
        }

        if (itemUris.isNotEmpty()) {
            val hasVisibleInterest = LiveFolderWatchPlanner.hasVisibleLocalOrCollectionInterest(initialCtx.tabs)
            if (!hasVisibleInterest) {
                // No visible local/collection tab: skip SQLite queries and mark background tabs / recents cache stale.
                val cols = EnumSet.noneOf(MediaWatchCollection::class.java)
                for ((_, item) in itemUris) cols.add(item.collection)
                for (col in cols) {
                    if (col !in broadCollections) signals.add(WatchSignal.MediaCollectionChanged(col))
                }
            } else {
                val resolved = resolveItemUrisCancellable(itemUris, initialCtx)
                for (res in resolved) {
                    when (res) {
                        is MediaRowResolution.Resolved -> signals.add(WatchSignal.DirectoryChanged(res.parentDir))
                        is MediaRowResolution.Pending -> {
                            if (initialCtx.showHidden && res.parentDir != null) {
                                signals.add(WatchSignal.DirectoryChanged(res.parentDir))
                            }
                        }
                        is MediaRowResolution.Fallback -> signals.add(WatchSignal.MediaCollectionChanged(res.collection))
                        MediaRowResolution.Ignored -> Unit
                    }
                }
            }
        }

        val stillActive = synchronized(lock) { active && !closed && sessionGeneration == expectedGen }
        if (!stillActive || signals.isEmpty()) return

        val latestCtx = snapshotProvider()
        val plan = LiveFolderWatchPlanner.plan(
            signals = signals,
            tabs = latestCtx.tabs,
            localRoots = latestCtx.localRoots,
            trashDir = latestCtx.trashDir,
            markedPaths = latestCtx.markedPaths,
            showHidden = latestCtx.showHidden,
            privateDirs = latestCtx.privateDirs,
        )
        if (!plan.isEmpty) {
            onRefreshPlan(plan)
        }
    }

    private suspend fun resolveItemUrisCancellable(
        itemUris: List<Pair<Uri, PendingMediaItem>>,
        ctxSnapshot: LiveWatchContext,
    ): List<MediaRowResolution> = coroutineScope {
        val outerScope = this
        val signal = CancellationSignal()
        // Job.invokeOnCompletion only runs after children finish (Completed), whereas awaitCancellation on
        // Dispatchers.Unconfined fires synchronously on Entering Cancelling so in-flight Binder/SQLite queries abort immediately.
        val cancelRelay = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!outerScope.isActive) {
                    signal.cancel()
                }
            }
        }
        if (!outerScope.isActive) signal.cancel()
        try {
            withContext(ioDispatcher) {
                itemUris.map { (uri, item) ->
                    if (!outerScope.isActive || signal.isCanceled) {
                        MediaRowResolution.Ignored
                    } else {
                        mediaRowResolver(
                            uri,
                            item.collection,
                            item.volumeName,
                            ctxSnapshot.primaryRoot,
                            ctxSnapshot.localRoots,
                            ctxSnapshot.privateDirs,
                            signal,
                        )
                    }
                }
            }
        } finally {
            cancelRelay.cancel()
        }
    }
}
