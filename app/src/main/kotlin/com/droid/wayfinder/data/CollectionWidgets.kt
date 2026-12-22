// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.security.MessageDigest
import java.util.Locale

/**
 * The 8 user-configurable Wayfinder home-screen widget collections:
 * Starred plus all 7 Finder-style [ColorTag] collections.
 */
enum class WidgetCollection(
    val id: String,
    val path: String,
    val colorTag: ColorTag?,
    val defaultLabel: String,
) {
    Starred("starred", FsPath.STARRED_ROOT, null, "Starred"),
    Urgent("urgent", FsPath.tagPath(ColorTag.Urgent), ColorTag.Urgent, ColorTag.Urgent.label),
    Review("review", FsPath.tagPath(ColorTag.Review), ColorTag.Review, ColorTag.Review.label),
    WIP("wip", FsPath.tagPath(ColorTag.WIP), ColorTag.WIP, ColorTag.WIP.label),
    Approved("approved", FsPath.tagPath(ColorTag.Approved), ColorTag.Approved, ColorTag.Approved.label),
    Spec("spec", FsPath.tagPath(ColorTag.Spec), ColorTag.Spec, ColorTag.Spec.label),
    Build("build", FsPath.tagPath(ColorTag.Build), ColorTag.Build, ColorTag.Build.label),
    Archive("archive", FsPath.tagPath(ColorTag.Archive), ColorTag.Archive, ColorTag.Archive.label);

    companion object {
        fun fromId(raw: String?): WidgetCollection? {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.id.equals(clean, ignoreCase = true) || it.name.equals(clean, ignoreCase = true) }
        }

        fun fromPath(path: String?): WidgetCollection? {
            val clean = path?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (clean == FsPath.STARRED_ROOT) return Starred
            val tag = FsPath.tagOf(clean) ?: return null
            return fromColorTag(tag)
        }

        fun fromColorTag(tag: ColorTag): WidgetCollection = when (tag) {
            ColorTag.Urgent -> Urgent
            ColorTag.Review -> Review
            ColorTag.WIP -> WIP
            ColorTag.Approved -> Approved
            ColorTag.Spec -> Spec
            ColorTag.Build -> Build
            ColorTag.Archive -> Archive
        }
    }
}

/** Display layout inside a home-screen collection widget. */
enum class WidgetViewMode {
    Grid,
    List;

    fun toggled(): WidgetViewMode = when (this) {
        Grid -> List
        List -> Grid
    }

    companion object {
        fun fromNameOrNull(raw: String?): WidgetViewMode? {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.name.equals(clean, ignoreCase = true) }
        }

        fun fromName(raw: String?): WidgetViewMode = fromNameOrNull(raw) ?: Grid
    }
}

/** Persistent per-widget-instance configuration. */
data class WidgetConfig(
    val collection: WidgetCollection = WidgetCollection.Starred,
    val viewMode: WidgetViewMode = WidgetViewMode.Grid,
) {
    fun withToggledViewMode(): WidgetConfig = copy(viewMode = viewMode.toggled())

    fun serialize(): String = "${collection.id}|${viewMode.name}"

    companion object {
        fun parse(raw: String?): WidgetConfig? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.trim().split('|', limit = 2)
            val collection = WidgetCollection.fromId(parts.getOrNull(0)) ?: return null
            val viewMode = WidgetViewMode.fromName(parts.getOrNull(1))
            return WidgetConfig(collection = collection, viewMode = viewMode)
        }
    }
}

/** Pure view-model snapshot of a single file or folder displayed inside a collection widget. */
data class WidgetFileItem(
    val path: String,
    val name: String,
    val isDir: Boolean,
    val kind: FileKind,
    val size: Long,
    val modified: Long,
    val subtitle: String,
    val isRemote: Boolean,
    val isArchive: Boolean,
    val isApk: Boolean,
    val canThumbnail: Boolean,
)

/** Authenticated action resolved when a user taps an item inside a collection widget. */
sealed class WidgetItemAction {
    /** Regular local non-archive, non-APK file opened directly with an external viewer. */
    data class OpenLocalFile(val path: String) : WidgetItemAction()

    /** Folder, browsable archive, APK, or remote/archive-inner item routed into Wayfinder. */
    data class OpenInWayfinder(val path: String, val openFile: Boolean) : WidgetItemAction()
}

/**
 * Pure planning, sorting, layout sizing, sanitization, and HMAC-authenticated intent resolution
 * for Wayfinder's configurable Starred & Color-Tag home-screen widgets.
 */
object CollectionWidgets {
    const val ACTION_OPEN_WIDGET_COLLECTION = "com.droid.wayfinder.action.OPEN_WIDGET_COLLECTION"
    const val ACTION_OPEN_WIDGET_ITEM = "com.droid.wayfinder.action.OPEN_WIDGET_ITEM"
    const val ACTION_SET_VIEW_MODE = "com.droid.wayfinder.action.WIDGET_SET_VIEW_MODE"
    const val ACTION_TOGGLE_VIEW_MODE = "com.droid.wayfinder.action.WIDGET_TOGGLE_VIEW_MODE"

    const val EXTRA_WIDGET_COLLECTION = "com.droid.wayfinder.extra.WIDGET_COLLECTION"
    const val EXTRA_WIDGET_ITEM_PATH = "com.droid.wayfinder.extra.WIDGET_ITEM_PATH"
    const val EXTRA_WIDGET_ITEM_IS_DIR = "com.droid.wayfinder.extra.WIDGET_ITEM_IS_DIR"
    const val EXTRA_WIDGET_OPEN_FILE = "com.droid.wayfinder.extra.WIDGET_OPEN_FILE"
    const val EXTRA_TARGET_VIEW_MODE = "com.droid.wayfinder.extra.WIDGET_TARGET_VIEW_MODE"
    const val EXTRA_WIDGET_MAC = "com.droid.wayfinder.extra.WIDGET_MAC"

    /** Maximum number of items rendered per scrollable widget to keep RemoteViews snappy and bounded. */
    const val MAX_WIDGET_ITEMS = 100

    /**
     * Total thumbnail bitmap memory cap per widget update (~512 KB, well below Android's 1 MB
     * one-way Binder Parcel limit even after RemoteViews metadata overhead).
     */
    const val MAX_COLLECTION_BITMAP_BYTES = 512 * 1024

    private val EXTENSIONLESS_FILE_NAMES = setOf(
        "readme", "license", "licence", "copying", "notice", "authors", "contributors",
        "contributing", "changelog", "changes", "history", "news", "todo", "install",
        "thanks", "patents", "version", "codeowners", "maintainers", "makefile", "gnumakefile",
        "dockerfile", "containerfile", "procfile", "gemfile", "rakefile", "vagrantfile",
        "jenkinsfile", "brewfile", "podfile", "fastfile", "cartfile", "justfile", "caddyfile",
        "doxyfile", "sconstruct", "kbuild", "kconfig", "build", "workspace", "cmakelists",
    )

    private const val MAC_HEX_LEN = 64
    private const val MAX_PATH_LEN = 4096

    /** Domain-separated HMAC-SHA256 authenticating a widget header collection-open intent. */
    fun computeCollectionMac(secretKey: String, collectionId: String): String =
        AppShortcuts.hmacSha256Hex(secretKey, "widget-collection-v1|${collectionId.lowercase(Locale.ROOT)}")

    /** Domain-separated HMAC-SHA256 authenticating a widget item click intent. */
    fun computeItemMac(secretKey: String, collectionId: String, itemPath: String): String =
        AppShortcuts.hmacSha256Hex(secretKey, "widget-item-v1|${collectionId.lowercase(Locale.ROOT)}|$itemPath")

    /** Domain-separated HMAC-SHA256 authenticating an explicit, idempotent Grid/List view-mode broadcast. */
    fun computeSetViewModeMac(secretKey: String, appWidgetId: Int, targetMode: WidgetViewMode): String =
        AppShortcuts.hmacSha256Hex(secretKey, "widget-view-mode-v1|$appWidgetId|${targetMode.name}")

    /** Domain-separated HMAC-SHA256 authenticating a legacy widget Grid/List toggle broadcast. */
    fun computeToggleMac(secretKey: String, appWidgetId: Int): String =
        AppShortcuts.hmacSha256Hex(secretKey, "widget-toggle-v1|$appWidgetId")

    private fun constantTimeEquals(presented: String?, expected: String): Boolean {
        val clean = presented?.takeIf { it.length == MAC_HEX_LEN } ?: return false
        return MessageDigest.isEqual(clean.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
    }

    /** Verifies [presentedMac] and resolves [collectionId] to a [WidgetCollection], or null if invalid. */
    fun resolveCollectionTarget(
        secretKey: String,
        collectionId: String?,
        presentedMac: String?,
    ): WidgetCollection? {
        if (secretKey.isEmpty()) return null
        val col = WidgetCollection.fromId(collectionId) ?: return null
        val expected = computeCollectionMac(secretKey, col.id)
        return col.takeIf { constantTimeEquals(presentedMac, expected) }
    }

    /** Verifies [presentedMac] and resolves [rawTargetMode] for an explicit Grid/List view-mode broadcast. */
    fun resolveSetViewModeTarget(
        secretKey: String,
        appWidgetId: Int,
        rawTargetMode: String?,
        presentedMac: String?,
    ): WidgetViewMode? {
        if (secretKey.isEmpty() || appWidgetId <= 0) return null
        val mode = WidgetViewMode.fromNameOrNull(rawTargetMode) ?: return null
        val expected = computeSetViewModeMac(secretKey, appWidgetId, mode)
        return mode.takeIf { constantTimeEquals(presentedMac, expected) }
    }

    /** Verifies [presentedMac] for a legacy widget Grid/List toggle broadcast targeting [appWidgetId]. */
    fun verifyToggleMac(
        secretKey: String,
        appWidgetId: Int,
        presentedMac: String?,
    ): Boolean {
        if (secretKey.isEmpty() || appWidgetId <= 0) return false
        val expected = computeToggleMac(secretKey, appWidgetId)
        return constantTimeEquals(presentedMac, expected)
    }

    /** Deterministic 64-bit FNV-1a item ID for stable collection widget adapters (`hasStableIds = true`). */
    fun stableItemId(path: String): Long {
        val norm = FsPath.normalize(path)
        var hash = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
        for (b in norm.toByteArray(Charsets.UTF_8)) {
            hash = hash xor (b.toLong() and 0xFFL)
            hash *= 0x100000001b3L
        }
        return hash
    }

    /**
     * Authenticates and validates an incoming widget item tap against [marks], path confinement,
     * and item kind, returning the safe [WidgetItemAction] to execute or null if rejected.
     */
    fun resolveItemTarget(
        secretKey: String,
        collectionId: String?,
        itemPath: String?,
        presentedMac: String?,
        marks: Marks,
        trashRoot: String? = null,
        isDirHint: Boolean = false,
        isSafeLocalPath: (String) -> Boolean,
        isLocalDirectory: (String) -> Boolean,
    ): WidgetItemAction? {
        if (secretKey.isEmpty()) return null
        val col = WidgetCollection.fromId(collectionId) ?: return null
        val collectionPaths = pathsForCollection(marks, col, trashRoot)
        val rawPath = if (!itemPath.isNullOrBlank()) {
            if (itemPath.length > MAX_PATH_LEN) return null
            val expected = computeItemMac(secretKey, col.id, itemPath)
            if (!constantTimeEquals(presentedMac, expected)) return null
            itemPath
        } else {
            val cleanMac = presentedMac?.takeIf { it.length == MAC_HEX_LEN } ?: return null
            collectionPaths.firstOrNull { candidate ->
                val normCandidate = FsPath.normalize(candidate)
                constantTimeEquals(cleanMac, computeItemMac(secretKey, col.id, candidate)) ||
                    (normCandidate != candidate && constantTimeEquals(cleanMac, computeItemMac(secretKey, col.id, normCandidate)))
            } ?: return null
        }
        if (!isEligibleWidgetPath(rawPath, trashRoot)) return null

        val norm = FsPath.normalize(rawPath)
        if (collectionPaths.none { FsPath.normalize(it) == norm }) return null

        val name = FsPath.name(norm)
        if (FsPath.isLocalFile(norm)) {
            if (!isSafeLocalPath(norm)) return null
            if (isLocalDirectory(norm)) {
                return WidgetItemAction.OpenInWayfinder(norm, openFile = false)
            }
            if (isBrowsableArchiveName(name) || isApkFileName(name)) {
                return WidgetItemAction.OpenInWayfinder(norm, openFile = false)
            }
            return WidgetItemAction.OpenLocalFile(norm)
        }
        if (FsPath.isZip(norm)) {
            val archiveOuter = FsPath.zipSplit(norm)?.first ?: return null
            if (!isSafeLocalPath(archiveOuter)) return null
        }

        // Archive-inner or remote/SAF/cloud item: folders navigate directly, files open through Wayfinder's staging pipeline.
        val treatAsDir = isDirHint ||
            (FsPath.isRemote(norm) && RemoteUri.relOf(norm).isEmpty()) ||
            (FsPath.isZip(norm) && FsPath.zipSplit(norm)?.second.isNullOrEmpty())
        return WidgetItemAction.OpenInWayfinder(norm, openFile = !treatAsDir)
    }

    /** True when [path] is syntactically valid to display or open from a widget (non-virtual, no NUL/dot-dot, outside trash). */
    fun isEligibleWidgetPath(path: String, trashRoot: String? = null): Boolean {
        if (path.isBlank() || path.length > MAX_PATH_LEN || path.contains('\u0000')) return false
        if (path.split('/').any { it == "." || it == ".." }) return false
        val norm = FsPath.normalize(path)
        if (FsPath.isVirtual(norm)) return false
        if ((trashRoot != null && TrashManager.isWithinIgnoreCase(trashRoot, norm)) ||
            TrashManager.isTrashSegmentPath(norm)
        ) {
            return false
        }
        if (FsPath.isLocal(norm) && (!norm.startsWith("/") || DirectoryIndex.hasRestrictedAndroidAppSegment(norm))) return false
        return FsPath.isLocal(norm) || FsPath.isRemote(norm)
    }

    /** Returns eligible persisted paths belonging to [collection] in deterministic sorted order. */
    fun pathsForCollection(
        marks: Marks,
        collection: WidgetCollection,
        trashRoot: String? = null,
    ): List<String> {
        val raw = when (val tag = collection.colorTag) {
            null -> marks.starred.sorted()
            else -> marks.pathsWith(tag)
        }
        return raw
            .filter { isEligibleWidgetPath(it, trashRoot) }
            .distinctBy { FsPath.normalize(it) }
    }

    /** Returns eligible item counts for all 8 [WidgetCollection] entries. */
    fun itemCountsByCollection(
        marks: Marks,
        trashRoot: String? = null,
    ): Map<WidgetCollection, Int> = WidgetCollection.entries.associateWith { col ->
        pathsForCollection(marks, col, trashRoot).size
    }

    /** Sorts widget items with folders first, then case-insensitive file name (matching Wayfinder's default sort). */
    fun sortItems(items: List<WidgetFileItem>): List<WidgetFileItem> =
        items.sortedWith(
            compareByDescending<WidgetFileItem> { it.isDir }
                .thenBy { it.name.lowercase(Locale.ROOT) }
                .thenBy { it.path },
        )

    /** Formats a concise single-line metadata subtitle for list-view widget rows. */
    fun formatSubtitle(
        item: WidgetFileItem,
        parentLabel: String,
        sizeLabel: String,
        folderLabel: String = FileKind.Folder.label,
        kindLabel: String = item.kind.label,
    ): String {
        val cleanParent = sanitizeDisplayName(parentLabel)
        val primary = when {
            item.isDir -> folderLabel
            sizeLabel.isNotBlank() -> sizeLabel
            else -> kindLabel
        }
        return if (cleanParent.isNotEmpty() && !cleanParent.equals(item.name, ignoreCase = true)) {
            "$primary · $cleanParent"
        } else {
            primary
        }
    }

    /**
     * Heuristic fallback for archive/remote entries when no explicit `isDir` metadata is cached:
     * treats well-known extensionless files (`README`, `Makefile`, `Dockerfile`, `LICENSE`, etc.)
     * and standard dotted filenames as files rather than folders.
     */
    fun inferNonLocalIsDir(name: String): Boolean {
        val clean = name.trim()
        if (clean.isEmpty()) return true
        if (clean.lowercase(Locale.ROOT) in EXTENSIONLESS_FILE_NAMES) return false
        return !AppShortcuts.looksLikeRegularFileName(clean)
    }

    /** Strips control characters, BiDi overrides, and dangling surrogates from widget text labels. */
    fun sanitizeDisplayName(raw: String): String = AppShortcuts.sanitizeLabel(raw)

    /** True for local archives Wayfinder can browse inline as virtual folders. */
    fun isBrowsableArchiveName(name: String): Boolean {
        val lower = name.trim().lowercase(Locale.ROOT)
        return lower.endsWith(".zip") || lower.endsWith(".tar.gz") || lower.endsWith(".tgz") || lower.endsWith(".tar")
    }

    /** True for Android package archive extensions handled by Wayfinder's reveal/installer flow. */
    fun isApkFileName(name: String): Boolean {
        val lower = name.trim().lowercase(Locale.ROOT)
        return lower.endsWith(".apk") || lower.endsWith(".apks") || lower.endsWith(".xapk") || lower.endsWith(".apkm")
    }

    /** True when [name] has a raster image or video extension decodable by Android's bitmap/frame decoders. */
    fun isDecodableThumbnailName(name: String, isDir: Boolean): Boolean {
        if (isDir) return false
        val kind = FileKind.fromName(name)
        if (kind != FileKind.Image && kind != FileKind.Video) return false
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        // BitmapFactory cannot decode vector SVG directly.
        return ext != "svg"
    }

    /** Computes a responsive grid column count for large-screen / tablet / Googlebook widget widths. */
    fun gridColumnCountForWidthDp(widthDp: Int): Int = when {
        widthDp < 260 -> 2
        widthDp < 400 -> 3
        widthDp < 560 -> 4
        widthDp < 720 -> 5
        else -> 6
    }

    /** Computes power-of-two BitmapFactory `inSampleSize` so decoded bitmaps stay small and memory-safe. */
    fun computeInSampleSize(srcWidth: Int, srcHeight: Int, reqWidth: Int, reqHeight: Int): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) return 1
        var sample = 1
        val halfH = srcHeight / 2
        val halfW = srcWidth / 2
        while (halfH / sample >= reqHeight && halfW / sample >= reqWidth) {
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }
}
