// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.ClipDescription
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.droid.wayfinder.R
import java.io.File

/**
 * Resolution plan for an inbound cross-app drag-and-drop payload delivered into Wayfinder.
 */
sealed class InboundDropPlan {
    /**
     * All dropped URIs resolved to verified local shared-storage files and/or directories that
     * Wayfinder can transfer directly (fast same-volume atomic move, recursive folder transfer,
     * conflict prompt, and Undo).
     */
    data class LocalTransfer(
        val paths: List<String>,
        val move: Boolean,
    ) : InboundDropPlan()

    /**
     * One or more dropped URIs come from a non-local provider (e.g. browser, email, cloud SAF
     * provider) and must be imported/copied into the destination folder.
     */
    data class ContentImport(
        val items: List<InboundContentItem>,
    ) : InboundDropPlan()
}

/** Single item to import in an [InboundDropPlan.ContentImport] batch. */
data class InboundContentItem(
    val uri: Uri,
    val displayName: String,
    val isDirectory: Boolean,
    val localPath: String? = null,
)

/**
 * Pure resolution logic for inbound system drag-and-drop URIs (desktop Home Screen via `Launcher3`,
 * system Files app via `DocumentsUI`, other file managers, browsers, and content providers).
 *
 * All [Context.getContentResolver] and [File] calls in [resolve] perform I/O and MUST be invoked
 * off the main thread.
 */
object InboundDropResolver {

    /** DocumentsUI `FileOperationService` operation type constants carried in `clipper:opType`. */
    internal const val CLIPPER_OP_TYPE_EXTRA = "clipper:opType"
    internal const val DOCS_UI_OP_COPY = 1
    internal const val DOCS_UI_OP_MOVE = 4

    internal var uriGrantCheckOverride: ((Context, Uri, Int) -> Boolean)? = null

    /** True when [uri] points at Wayfinder's own FileProvider (stripping any multi-user `<userId>@` prefix). */
    internal fun isOwnFileProvider(ctx: Context, uri: Uri): Boolean {
        val rawAuth = uri.authority?.takeIf { it.isNotBlank() } ?: return false
        return rawAuth.substringAfterLast('@').equals("${ctx.packageName}.fileprovider", ignoreCase = true)
    }

    internal fun hasUriPermission(ctx: Context, uri: Uri, modeFlags: Int): Boolean {
        uriGrantCheckOverride?.let { return it(ctx, uri, modeFlags) }
        if (android.os.Build.FINGERPRINT == "robolectric") return true
        return runCatching {
            ctx.checkUriPermission(uri, android.os.Process.myPid(), android.os.Process.myUid(), modeFlags) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    /**
     * Returns true when [path] can accept an inbound cross-app drop from an external application:
     * writable local/remote/SAF directories and the Phone Quick Share root (`phone://`), while
     * rejecting virtual roots (`trash://`, `starred://`, `recents://`, `smb://`, `tag://`),
     * `.Wayfinder-Trash` storage directories, archives, and bare `smb://host` server roots without a share.
     */
    fun isAcceptableExternalDropTarget(path: String): Boolean {
        if (path.isBlank() || path.contains('\u0000')) return false
        val norm = FsPath.normalize(path)
        if (norm == FsPath.PHONE_ROOT) return true
        if (norm.endsWith("://")) return false
        if (FsPath.isVirtual(norm) || FsPath.isZip(norm) || FsPath.isReadOnly(norm)) return false
        if (TrashManager.isTrashSegmentPath(norm)) return false
        if (FsPath.isLocal(norm)) {
            val segs = norm.split('/').filter { it.isNotEmpty() }
            if (segs.any { it == "." || it == ".." }) return false
            if (DirectoryIndex.FORBIDDEN_LOCAL_PREFIXES.any { TrashManager.isWithinIgnoreCase(it, norm) }) return false
            if (DirectoryIndex.hasRestrictedAndroidAppSegment(norm)) return false
            if (TrashManager.isWithinIgnoreCase("/data", norm)) return false
            for (i in 0 until segs.lastIndex) {
                if (segs[i].equals("cache", ignoreCase = true) && segs[i + 1].equals("view-archive", ignoreCase = true)) {
                    return false
                }
            }
        }
        if (FsPath.isSmb(norm) && FsPath.parseSmb(norm).share.isNullOrBlank()) return false
        return true
    }

    /**
     * Returns true when [path] can accept an in-app cross-window Wayfinder drag (`vm.dropOn`),
     * which additionally supports dropping onto Trash, Starred, and color tag targets.
     */
    internal fun isAcceptableCrossWindowDropTarget(path: String): Boolean {
        if (isAcceptableExternalDropTarget(path)) return true
        if (path.isBlank() || path.contains('\u0000')) return false
        val norm = FsPath.normalize(path)
        return norm == FsPath.TRASH_ROOT || norm == FsPath.STARRED_ROOT || FsPath.tagOf(norm) != null
    }

    /**
     * Resolves a dropped batch of [uris] into either a direct [InboundDropPlan.LocalTransfer]
     * (supporting moves and directories) or an [InboundDropPlan.ContentImport] fallback.
     */
    fun resolve(
        ctx: Context,
        uris: List<Uri>,
        destDir: String,
        clipDescription: ClipDescription? = null,
        ctrlPressed: Boolean = false,
        primaryStorageRoot: String = LocalUriResolver.defaultPrimaryRoot(),
    ): InboundDropPlan {
        if (uris.isEmpty()) return InboundDropPlan.ContentImport(emptyList())

        val items = ArrayList<InboundContentItem>(uris.size)
        var allResolvedLocal = true
        var allMovableSources = true

        for (i in uris.indices) {
            val uri = uris[i]
            val importable = uri.scheme.equals("content", ignoreCase = true) &&
                !uri.authority.isNullOrBlank() &&
                !isOwnFileProvider(ctx, uri)

            if (!importable) {
                allResolvedLocal = false
                allMovableSources = false
                items += InboundContentItem(
                    uri = uri,
                    displayName = FileInfo.sanitizeFileName(
                        uri.lastPathSegment?.substringAfterLast('/'),
                        ctx.getString(R.string.import_fallback_numbered_name, i + 1),
                    ),
                    isDirectory = false,
                    localPath = null,
                )
                continue
            }

            if (!hasUriPermission(ctx, uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)) {
                allResolvedLocal = false
                allMovableSources = false
                continue
            }

            val localMatch = resolveSharedStoragePath(ctx, uri, primaryStorageRoot)
            if (localMatch != null) {
                val file = File(localMatch.path)
                val name = FileInfo.sanitizeFileName(
                    file.name,
                    ctx.getString(R.string.import_fallback_numbered_name, i + 1),
                )
                if (!localMatch.movableSource) allMovableSources = false
                items += InboundContentItem(
                    uri = uri,
                    displayName = name,
                    isDirectory = file.isDirectory,
                    localPath = localMatch.path,
                )
            } else {
                allResolvedLocal = false
                allMovableSources = false
                val meta = queryExternalMeta(ctx, uri, i)
                items += InboundContentItem(
                    uri = uri,
                    displayName = meta.displayName,
                    isDirectory = meta.isDirectory,
                    localPath = null,
                )
            }
        }

        if (allResolvedLocal && items.isNotEmpty()) {
            val localPaths = items.mapNotNull { it.localPath }.distinct()
            if (localPaths.isNotEmpty()) {
                val move = shouldMoveLocalDrop(
                    localPaths = localPaths,
                    destDir = destDir,
                    allMovableSources = allMovableSources,
                    clipDescription = clipDescription,
                    ctrlPressed = ctrlPressed,
                    primaryStorageRoot = primaryStorageRoot,
                )
                return InboundDropPlan.LocalTransfer(paths = localPaths, move = move)
            }
        }

        return InboundDropPlan.ContentImport(items = items)
    }

    /**
     * Resolves a `content://media/...` URI (including multi-user `content://<uid>@media/...`) to an
     * existing local shared-storage file or directory path, checking `_data` first and falling back
     * to `volume_name` + `relative_path` + `_display_name`.
     *
     * Returns null for non-MediaStore URIs, missing paths, symlinks, storage roots, traversals, or
     * app-private/excluded directories.
     */
    fun resolveMediaStoreLocalPath(
        ctx: Context,
        uri: Uri,
        primaryStorageRoot: String = LocalUriResolver.defaultPrimaryRoot(),
    ): String? {
        if (!isMediaAuthority(uri)) return null
        var dataPath: String? = null
        var relativePath: String? = null
        var displayName: String? = null
        var volumeName: String? = null

        val projection = arrayOf(
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.VOLUME_NAME,
        )
        runCatching {
            ctx.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use
                val dataIdx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                if (dataIdx >= 0 && !c.isNull(dataIdx)) dataPath = c.getString(dataIdx)
                val relIdx = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                if (relIdx >= 0 && !c.isNull(relIdx)) relativePath = c.getString(relIdx)
                val nameIdx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                if (nameIdx >= 0 && !c.isNull(nameIdx)) displayName = c.getString(nameIdx)
                val volIdx = c.getColumnIndex(MediaStore.MediaColumns.VOLUME_NAME)
                if (volIdx >= 0 && !c.isNull(volIdx)) volumeName = c.getString(volIdx)
            }
        }

        validateLocalSharedPath(ctx, dataPath, primaryStorageRoot)?.let { return it }

        val cleanName = displayName?.trim()?.takeIf {
            it.isNotEmpty() && !it.contains('/') && !it.contains('\u0000') && it != "." && it != ".."
        } ?: return null
        val vol = volumeName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: uri.pathSegments.firstOrNull()?.lowercase()
            ?: return null
        val volRoot = when (vol) {
            MediaStore.VOLUME_EXTERNAL_PRIMARY, MediaStore.VOLUME_EXTERNAL -> primaryStorageRoot
            else -> if (vol.matches(Regex("[a-z0-9._-]+"))) "/storage/${vol.uppercase()}" else null
        } ?: return null

        val relSegments = relativePath.orEmpty()
            .trim('/')
            .split('/')
            .filter { it.isNotEmpty() }
        if (relSegments.any { it == "." || it == ".." || it.contains('\u0000') }) return null

        val candidate = buildString {
            append(FsPath.normalize(volRoot).trimEnd('/'))
            for (seg in relSegments) {
                append('/').append(seg)
            }
            append('/').append(cleanName)
        }
        validateLocalSharedPath(ctx, candidate, primaryStorageRoot)?.let { return it }

        // Removable volume IDs on Android can be either uppercase or lowercase under /storage/<vol>.
        if (vol != MediaStore.VOLUME_EXTERNAL_PRIMARY && vol != MediaStore.VOLUME_EXTERNAL) {
            val lowerCandidate = buildString {
                append("/storage/").append(vol)
                for (seg in relSegments) {
                    append('/').append(seg)
                }
                append('/').append(cleanName)
            }
            validateLocalSharedPath(ctx, lowerCandidate, primaryStorageRoot)?.let { return it }
        }
        return null
    }

    /**
     * Returns true when [uri] points to the `MediaStore.Files` table (`content://media/<vol>/file/<id>`),
     * used by Android desktop Launcher3 (`HomeScreenFilesMediaStoreProvider`) and file managers
     * (excluding `images/media`, `video/media`, and `audio/media` gallery drags).
     */
    internal fun isMediaStoreFilesUri(uri: Uri): Boolean {
        if (!isMediaAuthority(uri)) return false
        val segs = uri.pathSegments ?: return false
        return segs.size >= 3 && segs[1].equals("file", ignoreCase = true) && segs[2].toLongOrNull() != null
    }

    internal fun isSameLocalVolume(
        srcPath: String,
        destDir: String,
        primaryStorageRoot: String = LocalUriResolver.defaultPrimaryRoot(),
    ): Boolean {
        if (!FsPath.isLocalFile(srcPath) || !FsPath.isLocalFile(destDir)) return false
        val srcVol = localVolumeKey(srcPath, primaryStorageRoot) ?: return false
        val dstVol = localVolumeKey(destDir, primaryStorageRoot) ?: return false
        return srcVol == dstVol
    }

    private data class LocalResolution(
        val path: String,
        val movableSource: Boolean,
    )

    private data class ExternalMeta(
        val displayName: String,
        val isDirectory: Boolean,
    )

    private fun resolveSharedStoragePath(
        ctx: Context,
        uri: Uri,
        primaryStorageRoot: String,
    ): LocalResolution? {
        if (!hasUriPermission(ctx, uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)) return null
        val hasWriteGrant = hasUriPermission(ctx, uri, android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        if (isMediaAuthority(uri)) {
            val path = resolveMediaStoreLocalPath(ctx, uri, primaryStorageRoot) ?: return null
            return LocalResolution(
                path = path,
                movableSource = isMediaStoreFilesUri(uri) && hasWriteGrant,
            )
        }
        if (uri.authority?.substringAfterLast('@') == SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY) {
            val mapped = SystemDocumentsBridge.toWayfinderPath(uri, primaryStorageRoot) ?: return null
            val valid = validateLocalSharedPath(ctx, mapped, primaryStorageRoot) ?: return null
            return LocalResolution(
                path = valid,
                movableSource = hasWriteGrant,
            )
        }
        return null
    }

    private fun shouldMoveLocalDrop(
        localPaths: List<String>,
        destDir: String,
        allMovableSources: Boolean,
        clipDescription: ClipDescription?,
        ctrlPressed: Boolean,
        primaryStorageRoot: String,
    ): Boolean {
        if (ctrlPressed) return false
        val opType = runCatching { clipDescription?.extras?.getInt(CLIPPER_OP_TYPE_EXTRA, -1) ?: -1 }.getOrDefault(-1)
        if (opType == DOCS_UI_OP_COPY) return false
        if (!allMovableSources) return false
        if (localPaths.any { FsPath.isZip(it) }) return false

        if (destDir == FsPath.TRASH_ROOT) return true
        if (!FsPath.isLocalFile(destDir)) return false
        return localPaths.all { isSameLocalVolume(it, destDir, primaryStorageRoot) }
    }

    internal fun validateLocalSharedPath(
        ctx: Context,
        rawPath: String?,
        primaryStorageRoot: String,
    ): String? {
        val candidate = rawPath?.takeIf { it.isNotBlank() && !it.contains('\u0000') } ?: return null
        if (".." in candidate.split('/')) return null
        if (!FsPath.isLocalFile(candidate)) return null

        val primaryNorm = FsPath.normalize(primaryStorageRoot)
        val canonicalPrimary = runCatching { File(primaryStorageRoot).canonicalPath }.getOrDefault(primaryNorm)
        if (LocalUriResolver.hasSymlinkAncestor(candidate, setOf(primaryNorm, canonicalPrimary, "/storage"))) {
            return null
        }
        val canonical = runCatching { File(candidate).canonicalFile }.getOrNull() ?: return null
        if (!canonical.exists()) return null
        val isRegular = FileInfo.isRegularFileNoFollow(canonical.path)
        val isDir = FileInfo.isDirectoryNoFollow(canonical.path)
        if (!isRegular && !isDir) return null

        // Require canonical.path itself (never candidate via OR) to reside inside shared storage.
        val onSharedStorage = canonical.path.startsWith("/storage/") ||
            FsPath.isWithin(canonicalPrimary, canonical.path)
        if (!onSharedStorage) return null

        if (OutboundDragResolver.isStorageRoot(canonical.path, canonicalPrimary) ||
            OutboundDragResolver.isStorageRoot(candidate, primaryNorm)
        ) {
            return null
        }
        if (LocalUriResolver.isTrashPath(canonical.path) || LocalUriResolver.isTrashPath(candidate)) {
            return null
        }
        if (LocalUriResolver.isExcludedFromExternalResolution(ctx, canonical.path, candidate)) {
            return null
        }
        return FsPath.normalize(canonical.path)
    }

    private fun localVolumeKey(path: String, primaryStorageRoot: String): String? {
        val norm = FsPath.normalize(path)
        val primaryNorm = FsPath.normalize(primaryStorageRoot)
        val canonicalPrimary = runCatching { File(primaryStorageRoot).canonicalPath }.getOrDefault(primaryNorm)
        val canonical = runCatching { File(norm).canonicalPath }.getOrDefault(norm)
        if (FsPath.isWithin(primaryNorm, norm) || FsPath.isWithin(canonicalPrimary, canonical)) {
            return "primary"
        }
        for (p in listOf(canonical, norm)) {
            if (p.startsWith("/storage/emulated/")) {
                val userSeg = p.removePrefix("/storage/emulated/").substringBefore('/')
                if (userSeg.isNotBlank()) return "emulated:$userSeg"
            } else if (p.startsWith("/storage/")) {
                val volSeg = p.removePrefix("/storage/").substringBefore('/')
                if (volSeg.isNotBlank() && volSeg != "emulated" && volSeg != "self") {
                    return "vol:${volSeg.lowercase()}"
                }
            }
        }
        return null
    }

    internal fun isMediaAuthority(uri: Uri): Boolean =
        uri.scheme.equals("content", ignoreCase = true) &&
            (uri.authority.equals(MediaStore.AUTHORITY, ignoreCase = true) ||
                uri.host.equals(MediaStore.AUTHORITY, ignoreCase = true) ||
                uri.authority?.substringAfterLast('@')?.equals(MediaStore.AUTHORITY, ignoreCase = true) == true)

    private fun queryExternalMeta(ctx: Context, uri: Uri, index: Int): ExternalMeta {
        var displayName: String? = null
        var mimeType: String? = null
        val cr = ctx.contentResolver
        runCatching {
            cr.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
                null,
                null,
                null,
            )?.use { c ->
                if (!c.moveToFirst()) return@use
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIdx >= 0 && !c.isNull(nameIdx)) displayName = c.getString(nameIdx)
                val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                if (mimeIdx >= 0 && !c.isNull(mimeIdx)) mimeType = c.getString(mimeIdx)
            }
        }
        // Some strict ContentProviders throw if COLUMN_MIME_TYPE is not in their allowed projection;
        // fall back to querying OpenableColumns.DISPLAY_NAME alone.
        if (displayName == null) {
            runCatching {
                cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) displayName = c.getString(0)
                }
            }
        }
        if (mimeType == null) {
            mimeType = runCatching { cr.getType(uri) }.getOrNull()
        }
        val rawName = displayName ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
        val safeName = FileInfo.sanitizeFileName(
            rawName,
            ctx.getString(R.string.import_fallback_numbered_name, index + 1),
        )
        val isDir = mimeType.equals(DocumentsContract.Document.MIME_TYPE_DIR, ignoreCase = true)
        return ExternalMeta(displayName = safeName, isDirectory = isDir)
    }
}
