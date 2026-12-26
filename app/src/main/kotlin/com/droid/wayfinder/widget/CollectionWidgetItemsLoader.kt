// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.media.MediaMetadataRetriever
import android.os.Environment
import android.text.format.Formatter
import android.util.LruCache
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.exifinterface.media.ExifInterface
import com.droid.wayfinder.AppShortcutSync
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.R
import com.droid.wayfinder.data.ColorTag
import com.droid.wayfinder.data.CollectionWidgets
import com.droid.wayfinder.data.DirectoryIndex
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.Marks
import com.droid.wayfinder.data.RemoteUri
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.TrashManager
import com.droid.wayfinder.data.WidgetCollection
import com.droid.wayfinder.data.WidgetFileItem
import com.droid.wayfinder.data.ZipCrypto
import com.droid.wayfinder.data.ZipFileSystem
import com.droid.wayfinder.ui.BrowserViewModel
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Loads collection items from Wayfinder's persisted [Marks] and decodes memory-bounded,
 * rounded-corner image/video thumbnails off the main thread for home-screen collection widgets.
 */
object CollectionWidgetItemsLoader {
    internal var hasStorageAccessOverride: (() -> Boolean)? = null
    internal var primaryStorageRootOverride: String? = null

    private const val MAX_IMAGE_DECODE_DIM = 16_384
    private const val MAX_THUMB_CACHE_BYTES = 2 * 1024 * 1024 // 2 MB bounded in-memory thumbnail cache

    private val thumbCache = object : LruCache<String, Bitmap>(MAX_THUMB_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    internal fun clearThumbnailCacheForTests() {
        thumbCache.evictAll()
    }

    fun hasStorageAccess(): Boolean =
        hasStorageAccessOverride?.invoke()
            ?: MainActivity.hasAccessOverride?.invoke()
            ?: runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)

    fun primaryStorageRoot(): String =
        primaryStorageRootOverride
            ?: runCatching { Environment.getExternalStorageDirectory().path }.getOrDefault("/storage/emulated/0")

    fun trashRoot(primaryRoot: String = primaryStorageRoot()): String =
        File(primaryRoot, ".Wayfinder-Trash").path

    @Volatile
    private var cachedMarksSnapshot: Pair<String?, Marks>? = null

    /** Loads persisted [Marks] from shared settings, serving an in-memory parsed cache when unchanged. */
    fun loadMarks(context: Context): Marks {
        val raw = Settings(context).marks
        val cached = cachedMarksSnapshot
        if (cached != null && cached.first == raw) {
            return cached.second
        }
        return Marks.parse(raw).also { parsed ->
            cachedMarksSnapshot = raw to parsed
        }
    }

    /** True when [rawPath] is a safe local path inside mounted shared storage without symlink traversal or private app dirs. */
    fun isSafeLocalPath(
        context: Context,
        rawPath: String,
        primaryRoot: String = primaryStorageRoot(),
        allowedRoots: List<String> = AppShortcutSync.allowedLocalStorageRoots(context, primaryRoot),
    ): Boolean {
        val trash = trashRoot(primaryRoot)
        if (!CollectionWidgets.isEligibleWidgetPath(rawPath, trash)) return false
        val norm = FsPath.normalize(rawPath)
        if (!FsPath.isLocalFile(norm)) return false
        if (DirectoryIndex.hasRestrictedAndroidAppSegment(norm)) return false
        if (MainActivity.isPrivateAppPath(context, norm)) return false
        val matchedRoot = allowedRoots.firstOrNull { FsPath.isWithin(it, norm) } ?: return false
        if (AppShortcutSync.hasSymlinkSegment(matchedRoot, norm)) return false
        val file = File(norm)
        if (!runCatching { file.exists() }.getOrDefault(false)) return false
        if (!FileInfo.isRegularFileNoFollow(norm) && !FileInfo.isDirectoryNoFollow(norm)) return false
        val canonicalTarget = runCatching { file.canonicalPath }.getOrNull() ?: return false
        val canonicalRoot = runCatching { File(matchedRoot).canonicalPath }.getOrNull() ?: return false
        if (!FsPath.isWithin(canonicalRoot, canonicalTarget)) return false
        if (DirectoryIndex.hasRestrictedAndroidAppSegment(canonicalTarget)) return false
        if (MainActivity.isPrivateAppPath(context, canonicalTarget)) return false
        if (TrashManager.isTrashSegmentPath(canonicalTarget) || TrashManager.isTrashSegmentPath(norm)) return false
        val canonicalTrash = runCatching { File(trash).canonicalPath }.getOrDefault(trash)
        if (TrashManager.isWithinIgnoreCase(canonicalTrash, canonicalTarget) ||
            TrashManager.isWithinIgnoreCase(trash, canonicalTarget)
        ) {
            return false
        }
        return true
    }

    fun localizedLabel(context: Context, kind: FileKind): String = when (kind) {
        FileKind.Folder -> context.getString(R.string.kind_folder)
        FileKind.Image -> context.getString(R.string.kind_image)
        FileKind.Video -> context.getString(R.string.kind_video)
        FileKind.Audio -> context.getString(R.string.kind_audio)
        FileKind.Pdf -> context.getString(R.string.kind_pdf)
        FileKind.Document -> context.getString(R.string.kind_document)
        FileKind.Sheet -> context.getString(R.string.kind_sheet)
        FileKind.Slides -> context.getString(R.string.kind_slides)
        FileKind.Archive -> context.getString(R.string.kind_archive)
        FileKind.Code -> context.getString(R.string.kind_code)
        FileKind.Apk -> context.getString(R.string.kind_apk)
        FileKind.Text -> context.getString(R.string.kind_text)
        FileKind.Other -> context.getString(R.string.kind_other)
    }

    fun localizedLabel(context: Context, tag: ColorTag): String = when (tag) {
        ColorTag.Urgent -> context.getString(R.string.color_tag_urgent)
        ColorTag.Review -> context.getString(R.string.color_tag_review)
        ColorTag.WIP -> context.getString(R.string.color_tag_wip)
        ColorTag.Approved -> context.getString(R.string.color_tag_approved)
        ColorTag.Spec -> context.getString(R.string.color_tag_spec)
        ColorTag.Build -> context.getString(R.string.color_tag_build)
        ColorTag.Archive -> context.getString(R.string.color_tag_archive)
    }

    /**
     * Loads and stats items for [collection] on a background thread (called from `RemoteViewsFactory.onDataSetChanged`
     * or background coroutines). Missing/deleted local files are pruned from the rendered list automatically.
     */
    fun loadItems(
        context: Context,
        collection: WidgetCollection,
        marks: Marks = loadMarks(context),
        primaryRoot: String = primaryStorageRoot(),
        allowedRoots: List<String> = AppShortcutSync.allowedLocalStorageRoots(context, primaryRoot),
    ): List<WidgetFileItem> {
        val trash = trashRoot(primaryRoot)
        val rawPaths = CollectionWidgets.pathsForCollection(marks, collection, trashRoot = trash)
        if (rawPaths.isEmpty()) return emptyList()
        val hasAccess = hasStorageAccess()
        val internalStorageLabel = context.getString(R.string.nav_internal_storage)
        val folderLabel = localizedLabel(context, FileKind.Folder)
        val rootLabels = mapOf(FsPath.normalize(primaryRoot) to internalStorageLabel)
        val dirHints = CollectionWidgetStore(context).loadEntryIsDirHints()

        val items = ArrayList<WidgetFileItem>(rawPaths.size.coerceAtMost(CollectionWidgets.MAX_WIDGET_ITEMS))
        for (rawPath in rawPaths) {
            val norm = FsPath.normalize(rawPath)
            if (FsPath.isLocalFile(norm)) {
                if (!hasAccess) continue
                if (!isSafeLocalPath(context, norm, primaryRoot, allowedRoots)) continue
                val file = File(norm)
                val isDir = runCatching { file.isDirectory }.getOrDefault(false)
                val isFile = runCatching { file.isFile }.getOrDefault(false)
                if (!isDir && !isFile) continue
                val size = if (isDir) 0L else runCatching { file.length() }.getOrDefault(0L)
                val modified = runCatching { file.lastModified() }.getOrDefault(0L)
                val cleanName = CollectionWidgets.sanitizeDisplayName(file.name).ifEmpty { file.name }
                val kind = if (isDir) FileKind.Folder else FileKind.fromName(cleanName)
                val parentPath = FsPath.parent(norm)
                val parentLabel = if (parentPath != null) {
                    if (FsPath.normalize(parentPath) == FsPath.normalize(primaryRoot)) {
                        internalStorageLabel
                    } else {
                        FsPath.name(parentPath)
                    }
                } else {
                    ""
                }
                val sizeLabel = if (isDir || size <= 0L) "" else Formatter.formatShortFileSize(context, size)
                val item = WidgetFileItem(
                    path = norm,
                    name = cleanName,
                    isDir = isDir,
                    kind = kind,
                    size = size,
                    modified = modified,
                    subtitle = "",
                    isRemote = false,
                    isArchive = !isDir && CollectionWidgets.isBrowsableArchiveName(cleanName),
                    isApk = !isDir && CollectionWidgets.isApkFileName(cleanName),
                    canThumbnail = !isDir && CollectionWidgets.isDecodableThumbnailName(cleanName, isDir = false),
                )
                items += item.copy(
                    subtitle = CollectionWidgets.formatSubtitle(
                        item = item,
                        parentLabel = parentLabel,
                        sizeLabel = sizeLabel,
                        folderLabel = folderLabel,
                        kindLabel = localizedLabel(context, kind),
                    ),
                )
            } else if (FsPath.isZip(norm)) {
                val archiveOuter = FsPath.zipSplit(norm)?.first ?: continue
                if (!hasAccess || !isSafeLocalPath(context, archiveOuter, primaryRoot, allowedRoots)) continue
                val cleanName = CollectionWidgets.sanitizeDisplayName(FsPath.name(norm)).ifEmpty { FsPath.name(norm) }
                val inner = FsPath.zipSplit(norm)?.second.orEmpty()
                val zipStat = if (inner.isNotEmpty() && archiveOuter.lowercase(Locale.ROOT).endsWith(".zip")) {
                    inspectZipInnerEntry(archiveOuter, inner)
                } else {
                    null
                }
                val isDir = when {
                    inner.isEmpty() -> true
                    zipStat != null -> zipStat.first
                    norm in dirHints -> dirHints.getValue(norm)
                    else -> CollectionWidgets.inferNonLocalIsDir(cleanName)
                }
                val size = if (isDir) 0L else (zipStat?.second ?: 0L).coerceAtLeast(0L)
                val modified = (zipStat?.third ?: 0L).coerceAtLeast(0L)
                val kind = if (isDir) FileKind.Folder else FileKind.fromName(cleanName)
                val parentLabel = FsPath.name(archiveOuter)
                val sizeLabel = if (isDir || size <= 0L) "" else Formatter.formatShortFileSize(context, size)
                val item = WidgetFileItem(
                    path = norm,
                    name = cleanName,
                    isDir = isDir,
                    kind = kind,
                    size = size,
                    modified = modified,
                    subtitle = "",
                    isRemote = false,
                    isArchive = false,
                    isApk = false,
                    canThumbnail = false,
                )
                items += item.copy(
                    subtitle = CollectionWidgets.formatSubtitle(
                        item = item,
                        parentLabel = parentLabel,
                        sizeLabel = sizeLabel,
                        folderLabel = folderLabel,
                        kindLabel = localizedLabel(context, kind),
                    ),
                )
            } else if (FsPath.isRemote(norm)) {
                val rel = RemoteUri.relOf(norm)
                val providerLabel = remoteProviderLabel(context, norm, rootLabels)
                val rawName = FsPath.name(norm)
                val sanitizedName = CollectionWidgets.sanitizeDisplayName(rawName).ifEmpty { rawName }
                val isScrubbedRemoteRoot = (rel.isEmpty() && (
                    FsPath.isGdrive(norm) ||
                        FsPath.isOneDrive(norm) ||
                        FsPath.isDropbox(norm) ||
                        RemoteUri.protocolOf(norm) != null
                    )) || (FsPath.isGdrive(norm) && rel.equals("root", ignoreCase = true))
                val cleanName = if (isScrubbedRemoteRoot) providerLabel else sanitizedName
                val isDir = when {
                    rel.isEmpty() -> true
                    norm in dirHints -> dirHints.getValue(norm)
                    else -> CollectionWidgets.inferNonLocalIsDir(cleanName)
                }
                val kind = if (isDir) FileKind.Folder else FileKind.fromName(cleanName)
                val cachedThumb = if (!isDir && CollectionWidgets.isDecodableThumbnailName(cleanName, isDir = false)) {
                    findCachedRemoteThumbFile(context, norm)
                } else {
                    null
                }
                val item = WidgetFileItem(
                    path = norm,
                    name = cleanName,
                    isDir = isDir,
                    kind = kind,
                    size = 0L,
                    modified = cachedThumb?.lastModified() ?: 0L,
                    subtitle = "",
                    isRemote = true,
                    isArchive = false,
                    isApk = !isDir && CollectionWidgets.isApkFileName(cleanName),
                    canThumbnail = cachedThumb != null,
                )
                items += item.copy(
                    subtitle = CollectionWidgets.formatSubtitle(
                        item = item,
                        parentLabel = providerLabel,
                        sizeLabel = "",
                        folderLabel = folderLabel,
                        kindLabel = localizedLabel(context, kind),
                    ),
                )
            }
        }
        return CollectionWidgets.sortItems(items).take(CollectionWidgets.MAX_WIDGET_ITEMS)
    }

    /** Reads `(isDir, size, modifiedMs)` from a local `.zip` central directory without extracting entries. */
    private fun inspectZipInnerEntry(archivePath: String, innerPath: String): Triple<Boolean, Long, Long>? =
        runCatching {
            val file = File(archivePath)
            if (!FileInfo.isRegularFileNoFollow(archivePath)) return@runCatching null
            ZipCrypto.openZipFile(file).use { zf ->
                val clean = innerPath.trim('/')
                val direct = zf.getEntry(clean)
                if (direct != null && ZipCrypto.isSafeZipEntry(direct)) {
                    return@use Triple(direct.isDirectory, direct.size.coerceAtLeast(0L), direct.time.coerceAtLeast(0L))
                }
                val slashEntry = zf.getEntry("$clean/")
                if (slashEntry != null && ZipCrypto.isSafeZipEntry(slashEntry)) {
                    return@use Triple(true, 0L, slashEntry.time.coerceAtLeast(0L))
                }
                val prefix = "$clean/"
                val entries = zf.entries
                var scanned = 0
                while (entries.hasMoreElements()) {
                    if (++scanned > ZipFileSystem.MAX_ENTRIES) return@use null
                    val ze = entries.nextElement()
                    if (!ZipCrypto.isSafeZipEntry(ze)) continue
                    val decoded = ZipCrypto.decodeEntryName(ze)
                    if (decoded == clean) {
                        return@use Triple(ze.isDirectory, ze.size.coerceAtLeast(0L), ze.time.coerceAtLeast(0L))
                    }
                    if (decoded == prefix || decoded.startsWith(prefix)) {
                        return@use Triple(true, 0L, ze.time.coerceAtLeast(0L))
                    }
                }
                null
            }
        }.getOrNull()

    /** Counts verified items for every collection off the main thread (used by widget config UI). */
    fun loadVerifiedCounts(
        context: Context,
        marks: Marks = loadMarks(context),
        primaryRoot: String = primaryStorageRoot(),
    ): Map<WidgetCollection, Int> {
        val allowedRoots = AppShortcutSync.allowedLocalStorageRoots(context, primaryRoot)
        return WidgetCollection.entries.associateWith { col ->
            loadItems(context, col, marks, primaryRoot, allowedRoots).size
        }
    }

    /** Decodes a small, rounded-corner thumbnail [Bitmap] for [item], or null when unavailable. */
    fun decodeThumbnail(
        context: Context,
        item: WidgetFileItem,
        targetWidthPx: Int,
        targetHeightPx: Int,
        cornerRadiusPx: Float,
    ): Bitmap? {
        if (!item.canThumbnail || item.isDir || targetWidthPx <= 0 || targetHeightPx <= 0) return null
        val sourceFile = resolveThumbnailFile(context, item) ?: return null
        val key = "${sourceFile.path}|${sourceFile.lastModified()}|${sourceFile.length()}|${targetWidthPx}x$targetHeightPx"
        thumbCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }

        val rawBitmap = when (item.kind) {
            FileKind.Image -> decodeImageBitmap(sourceFile, targetWidthPx, targetHeightPx)
            FileKind.Video -> decodeVideoFrame(sourceFile, targetWidthPx, targetHeightPx)
            else -> null
        } ?: return null

        val rounded = centerCropRounded(rawBitmap, targetWidthPx, targetHeightPx, cornerRadiusPx)
        if (rounded !== rawBitmap && !rawBitmap.isRecycled) {
            rawBitmap.recycle()
        }
        if (rounded != null) {
            thumbCache.put(key, rounded)
        }
        return rounded
    }

    private fun resolveThumbnailFile(context: Context, item: WidgetFileItem): File? {
        if (FsPath.isLocalFile(item.path)) {
            if (!isSafeLocalPath(context, item.path)) return null
            return File(item.path).takeIf { runCatching { it.isFile && it.length() > 0L }.getOrDefault(false) }
        }
        if (item.isRemote) {
            return findCachedRemoteThumbFile(context, item.path, item.size, item.modified)
        }
        return null
    }

    /**
     * Looks up a thumbnail already cached on disk by Wayfinder's [BrowserViewModel] (never performs network I/O).
     * Uses the shared 32-hex-char SHA-256 key (`BrowserViewModel.thumbCacheKey`), checking both the exact
     * `"$remotePath|$size|$modified"` key and the path-level alias `"$remotePath"`.
     */
    internal fun findCachedRemoteThumbFile(
        context: Context,
        remotePath: String,
        size: Long = 0L,
        modified: Long = 0L,
    ): File? {
        val thumbsDir = File(context.cacheDir, BrowserViewModel.THUMBS_DIR)
        if (!thumbsDir.isDirectory) return null
        val ext = FsPath.name(remotePath).substringAfterLast('.', "").lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() }.take(8).ifEmpty { "bin" }
        val candidates = listOf(
            BrowserViewModel.thumbCacheKey("$remotePath|$size|$modified"),
            BrowserViewModel.thumbCacheKey("$remotePath|0|0"),
            BrowserViewModel.thumbCacheKey(remotePath),
        ).distinct()
        for (key in candidates) {
            val candidate = File(thumbsDir, "$key.$ext")
            if (candidate.isFile && candidate.length() > 0L) return candidate
        }
        return null
    }

    private fun decodeImageBitmap(file: File, reqWidth: Int, reqHeight: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if (bounds.outWidth > MAX_IMAGE_DECODE_DIM || bounds.outHeight > MAX_IMAGE_DECODE_DIM) return null

        val ext = file.extension.lowercase()
        val preferOpaque = ext == "jpg" || ext == "jpeg" || ext == "bmp"
        val opts = BitmapFactory.Options().apply {
            inSampleSize = CollectionWidgets.computeInSampleSize(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
            inPreferredConfig = if (preferOpaque) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.path, opts) ?: return null
        applyExifOrientation(file, decoded)
    }.getOrNull()

    private fun applyExifOrientation(file: File, bitmap: Bitmap): Bitmap {
        val orientation = runCatching {
            ExifInterface(file.path).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        val transformed = runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrNull() ?: return bitmap
        if (transformed !== bitmap && !bitmap.isRecycled) {
            bitmap.recycle()
        }
        return transformed
    }

    private fun decodeVideoFrame(file: File, reqWidth: Int, reqHeight: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            retriever.getScaledFrameAtTime(
                -1L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                reqWidth.coerceAtLeast(64),
                reqHeight.coerceAtLeast(64),
            ) ?: retriever.frameAtTime
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** Center-crops [src] into a crisp [dstW]×[dstH] bitmap with antialiased rounded corners. */
    internal fun centerCropRounded(src: Bitmap, dstW: Int, dstH: Int, radiusPx: Float): Bitmap? {
        if (src.width <= 0 || src.height <= 0 || dstW <= 0 || dstH <= 0) return null
        return runCatching {
            val out = createBitmap(dstW, dstH)
            val canvas = Canvas(out)
            val scale = max(dstW.toFloat() / src.width.toFloat(), dstH.toFloat() / src.height.toFloat())
            val dx = (dstW - src.width * scale) / 2f
            val dy = (dstH - src.height * scale) / 2f
            val shaderMatrix = Matrix().apply {
                setScale(scale, scale)
                postTranslate(dx, dy)
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                    setLocalMatrix(shaderMatrix)
                }
            }
            val r = min(radiusPx.coerceAtLeast(0f), min(dstW, dstH) / 2f)
            canvas.drawRoundRect(RectF(0f, 0f, dstW.toFloat(), dstH.toFloat()), r, r, paint)
            out
        }.getOrNull()
    }

    private fun remoteProviderLabel(context: Context, path: String, rootLabels: Map<String, String>): String = when {
        FsPath.isGdrive(path) -> context.getString(R.string.shortcut_google_drive)
        FsPath.isOneDrive(path) -> context.getString(R.string.shortcut_onedrive)
        FsPath.isDropbox(path) -> context.getString(R.string.dropbox_section)
        FsPath.isSaf(path) -> context.getString(R.string.shortcut_cloud_storage)
        FsPath.isDoc(path) -> context.getString(R.string.shortcut_documents)
        FsPath.isRemote(path) -> context.getString(R.string.shortcut_network_share)
        else -> FsPath.friendlyPath(path, rootLabels)
    }

    @DrawableRes
    fun iconResFor(kind: FileKind): Int = when (kind) {
        FileKind.Folder -> R.drawable.ic_widget_file_folder
        FileKind.Image -> R.drawable.ic_widget_file_image
        FileKind.Video -> R.drawable.ic_widget_file_video
        FileKind.Audio -> R.drawable.ic_widget_file_audio
        FileKind.Pdf -> R.drawable.ic_widget_file_pdf
        FileKind.Document -> R.drawable.ic_widget_file_doc
        FileKind.Sheet -> R.drawable.ic_widget_file_sheet
        FileKind.Slides -> R.drawable.ic_widget_file_slides
        FileKind.Archive -> R.drawable.ic_widget_file_archive
        FileKind.Code -> R.drawable.ic_widget_file_code
        FileKind.Apk -> R.drawable.ic_widget_file_apk
        FileKind.Text, FileKind.Other -> R.drawable.ic_widget_file_generic
    }

    @ColorRes
    fun tintColorResFor(kind: FileKind): Int = when (kind) {
        FileKind.Folder -> R.color.widget_kind_folder
        FileKind.Image -> R.color.widget_kind_image
        FileKind.Video -> R.color.widget_kind_video
        FileKind.Audio -> R.color.widget_kind_audio
        FileKind.Pdf -> R.color.widget_kind_pdf
        FileKind.Document -> R.color.widget_kind_doc
        FileKind.Sheet -> R.color.widget_kind_sheet
        FileKind.Slides -> R.color.widget_kind_slides
        FileKind.Archive -> R.color.widget_kind_archive
        FileKind.Code -> R.color.widget_kind_code
        FileKind.Apk -> R.color.widget_kind_apk
        FileKind.Text, FileKind.Other -> R.color.widget_kind_generic
    }

    fun tintColorFor(context: Context, kind: FileKind): Int =
        ContextCompat.getColor(context, tintColorResFor(kind))
}
