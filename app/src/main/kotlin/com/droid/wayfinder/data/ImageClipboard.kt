// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.ClipData
import android.content.ClipDescription
import android.net.Uri
import android.os.PersistableBundle
import java.util.Locale

/** Resolved `content://` URI and concrete `image/` MIME type ready for Android's [android.content.ClipboardManager]. */
data class ResolvedClipboardImage(
    val uri: Uri,
    val mimeType: String,
    val fallbackFileProviderUri: Uri? = null,
)

/**
 * Pure classification, MIME resolution, and [ClipData] construction for syncing copied images in
 * Wayfinder to the Android / Googlebook system clipboard.
 */
object ImageClipboard {
    const val MAX_CLIPBOARD_IMAGES = 32
    private const val MAX_STAGING_NAME_BYTES = 160

    private val CONCRETE_IMAGE_MIME_REGEX = Regex("^image/[a-z0-9.+_-]+$")

    private val IMAGE_EXTENSION_MIMES: Map<String, String> = mapOf(
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "jfif" to "image/jpeg",
        "pjpeg" to "image/jpeg",
        "pjp" to "image/jpeg",
        "png" to "image/png",
        "apng" to "image/apng",
        "gif" to "image/gif",
        "webp" to "image/webp",
        "bmp" to "image/bmp",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "avif" to "image/avif",
        "svg" to "image/svg+xml",
        "ico" to "image/x-icon",
        "cur" to "image/x-icon",
        "wbmp" to "image/vnd.wap.wbmp",
        "tif" to "image/tiff",
        "tiff" to "image/tiff",
        "dng" to "image/x-adobe-dng",
        "cr2" to "image/x-canon-cr2",
        "nef" to "image/x-nikon-nef",
        "nrw" to "image/x-nikon-nef",
        "arw" to "image/x-sony-arw",
        "orf" to "image/x-olympus-orf",
        "rw2" to "image/x-panasonic-rw2",
        "pef" to "image/x-pentax-pef",
        "srw" to "image/x-samsung-srw",
        "raf" to "image/x-fuji-raf",
    )

    /** True when [entry] is a non-directory, non-symlink, unencrypted image file eligible for system clipboard copy. */
    fun isClipboardImage(entry: FileEntry): Boolean {
        if (entry.isDir || entry.isServer || entry.isShare || entry.isLink || entry.isEncrypted) return false
        if (entry.path.isBlank() || entry.path.contains('\u0000') || FsPath.isVirtual(entry.path)) return false
        if (entry.mode != 0 && FileInfo.typeChar(entry.mode) != '-') return false
        return imageMimeTypeForName(entry.name) != null
    }

    /** True when [entries] is non-empty and every item satisfies [isClipboardImage]. */
    fun areAllClipboardImages(entries: List<FileEntry>): Boolean =
        entries.isNotEmpty() && entries.all(::isClipboardImage)

    /** Returns a concrete `image/<subtype>` MIME type for [name] (or [queriedMime] when already a concrete image type). */
    fun imageMimeTypeForName(name: String, queriedMime: String? = null): String? {
        sanitizeConcreteImageMime(queriedMime)?.let { return it }
        val leaf = name.replace('\\', '/').trim().substringAfterLast('/')
        val dot = leaf.lastIndexOf('.')
        if (dot <= 0 || dot >= leaf.lastIndex) return null
        val ext = leaf.substring(dot + 1).lowercase(Locale.US)
        if (ext == "svgz") return null
        IMAGE_EXTENSION_MIMES[ext]?.let { return it }
        return sanitizeConcreteImageMime(LocalUriResolver.mimeTypeForPath(leaf))
    }

    internal fun sanitizeConcreteImageMime(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val base = raw.substringBefore(';').trim().lowercase(Locale.US)
        return base.takeIf { CONCRETE_IMAGE_MIME_REGEX.matches(it) }
    }

    /** Sanitizes a filename leaf for temporary read-only clipboard staging while preserving its image extension. */
    fun sanitizeStagingName(rawName: String, fallbackExt: String = "png"): String {
        val cleanFallbackExt = fallbackExt.lowercase(Locale.US)
            .filter { it.isLetterOrDigit() }
            .take(8)
            .ifEmpty { "png" }

        val leaf = rawName.replace('\\', '/').trim().trimEnd('/').substringAfterLast('/')
        val cleaned = buildString(leaf.length) {
            var i = 0
            while (i < leaf.length) {
                val cp = leaf.codePointAt(i)
                i += Character.charCount(cp)
                val type = Character.getType(cp).toByte()
                if (type == Character.FORMAT) continue
                val ch = if (cp < 0x10000) cp.toChar() else '\u0000'
                val unsafe = type == Character.CONTROL ||
                    cp < 0x20 ||
                    cp == 0x7f ||
                    ch == '/' ||
                    ch == '\\' ||
                    ch == ':' ||
                    ch == '*' ||
                    ch == '?' ||
                    ch == '"' ||
                    ch == '<' ||
                    ch == '>' ||
                    ch == '|'
                if (unsafe) append('_') else appendCodePoint(cp)
            }
        }.trim().trim('.')

        val dot = cleaned.lastIndexOf('.')
        val rawExt = if (dot > 0 && dot < cleaned.lastIndex) {
            cleaned.substring(dot + 1).lowercase(Locale.US)
        } else {
            ""
        }
        val validExt = rawExt.takeIf {
            it != "svgz" && (it in IMAGE_EXTENSION_MIMES || sanitizeConcreteImageMime(LocalUriResolver.mimeTypeForPath("a.$it")) != null)
        } ?: cleanFallbackExt
        val rawStem = (if (dot > 0) cleaned.substring(0, dot) else cleaned)
            .trim()
            .trim('.')
            .ifEmpty { "image" }

        val extSuffix = ".$validExt"
        val maxStemBytes = (MAX_STAGING_NAME_BYTES - extSuffix.toByteArray(Charsets.UTF_8).size).coerceAtLeast(16)
        val stem = buildString {
            var usedBytes = 0
            var idx = 0
            while (idx < rawStem.length) {
                val cp = rawStem.codePointAt(idx)
                val count = Character.charCount(cp)
                val piece = rawStem.substring(idx, idx + count)
                val pieceBytes = piece.toByteArray(Charsets.UTF_8).size
                if (usedBytes + pieceBytes > maxStemBytes) break
                append(piece)
                usedBytes += pieceBytes
                idx += count
            }
        }.trim().trim('.').ifEmpty { "image" }

        return "$stem$extSuffix"
    }

    /** Builds a system-clipboard [ClipData] carrying concrete image MIME types and `DocumentsUI` copy metadata. */
    fun buildImageClipData(
        label: String,
        items: List<ResolvedClipboardImage>,
        useFallbackUris: Boolean = false,
    ): ClipData? {
        if (items.isEmpty()) return null
        val capped = if (items.size > MAX_CLIPBOARD_IMAGES) items.subList(0, MAX_CLIPBOARD_IMAGES) else items
        val resolvedPairs = ArrayList<Pair<Uri, String>>(capped.size)
        for (item in capped) {
            val mime = sanitizeConcreteImageMime(item.mimeType) ?: continue
            val uri = if (useFallbackUris) (item.fallbackFileProviderUri ?: continue) else item.uri
            resolvedPairs += uri to mime
        }
        if (resolvedPairs.isEmpty()) return null

        val safeLabel = label.trim().ifEmpty { "Image" }
        val mimeTypes = resolvedPairs.map { it.second }.distinct().toTypedArray()
        val description = ClipDescription(safeLabel, mimeTypes)
        runCatching {
            description.extras = PersistableBundle().apply {
                putInt(InboundDropResolver.CLIPPER_OP_TYPE_EXTRA, InboundDropResolver.DOCS_UI_OP_COPY)
            }
        }
        val clip = ClipData(description, ClipData.Item(resolvedPairs[0].first))
        for (i in 1 until resolvedPairs.size) {
            clip.addItem(ClipData.Item(resolvedPairs[i].first))
        }
        return clip
    }
}
