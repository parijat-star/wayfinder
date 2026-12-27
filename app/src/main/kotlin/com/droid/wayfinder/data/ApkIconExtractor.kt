// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.content.res.loader.ResourcesLoader
import android.content.res.loader.ResourcesProvider
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.util.DisplayMetrics
import android.util.TypedValue
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Extracts and renders the embedded application icon (when present) from an Android `.apk` archive
 * without calling `ApplicationInfo.loadIcon(PackageManager)` (which permanently populates
 * `ResourcesManager`'s strong cache with open `ApkAssets` FDs).
 *
 * Uses a two-tier strategy:
 * 1. Platform [PackageManager.getPackageArchiveInfo] + detached [ResourcesProvider.loadFromApk]
 *    and `createConfigurationContext` for XML drawables (adaptive icons, vector drawables,
 *    layer lists, nine-patches) on non-removable storage. Because Android's native `ApkAssets`
 *    finalizer can still retain the dup'd FD/`mmap` until GC, removable-storage APKs bypass
 *    [ResourcesProvider] completely (preventing `vold` `SIGKILL` on USB/SD unmount), and
 *    pure-raster icons without XML drawables also decode directly via Tier 2 with zero `ApkAssets`
 *    FDs. Nested XML resource references are validated fail-closed via pure-Kotlin `resources.arsc`
 *    parsing up to 16 MiB, and via bounded `isolatedRes` package/value lookups (without copying
 *    `resources.arsc` into Java heap) for larger non-host APKs.
 * 2. Pure-Kotlin bounded binary `AndroidManifest.xml` + `resources.arsc` (capped at 16 MiB for
 *    memory safety) + [ZipFile] raster/adaptive decoder used deterministically for removable
 *    volumes, pure-raster APKs, legacy unaligned APKs, and headless JVM/Robolectric sandboxes.
 *
 * Returns `null` when the APK does not embed an application icon so callers fall back to Wayfinder's
 * standard APK file-type icon rather than showing a generic system placeholder.
 */
object ApkIconExtractor {
    const val DEFAULT_ICON_SIZE_PX = 256
    internal const val GRID_STAGE_MAX_BYTES = 32L * 1024L * 1024L
    private const val INSPECT_TIMEOUT_MS = 10_000L

    private const val MAX_AXML_BYTES = 2 * 1024 * 1024
    private const val MAX_ARSC_BYTES = 16 * 1024 * 1024
    private const val MAX_ICON_ENTRY_BYTES = 8 * 1024 * 1024
    private const val MAX_ICON_DECODE_DIM = 4096
    private const val MAX_ARSC_ALIAS_LOOKUPS = 16
    private const val MAX_ARSC_CHUNKS = 65_536
    private const val MAX_XML_CHUNKS = 32_768
    private const val MAX_ADAPTIVE_XML_CANDIDATES = 8
    private const val MAX_SPARSE_TYPE_ENTRIES = 65_536L
    private const val MAX_TIER1_XML_FILES = 64
    private const val MAX_TIER1_XML_REFS = 64
    private const val MAX_TIER1_RASTER_CHECKS = 16

    /** Test hook overriding removable-volume detection. */
    @Volatile
    internal var isRemovableVolumeOverride: ((File) -> Boolean)? = null

    // Little-endian Android resource chunk types
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_TABLE_TYPE = 0x0002
    private const val RES_XML_TYPE = 0x0003
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
    private const val RES_TABLE_PACKAGE_TYPE = 0x0200
    private const val RES_TABLE_TYPE_TYPE = 0x0201

    private const val UTF8_FLAG = 0x0100
    private const val TYPE_FLAG_SPARSE = 0x01
    private const val TYPE_FLAG_OFFSET16 = 0x02
    private const val ENTRY_FLAG_COMPLEX = 0x0001
    private const val ENTRY_FLAG_COMPACT = 0x0008

    // Res_value dataType constants
    private const val DATA_TYPE_NULL = 0x00
    private const val DATA_TYPE_REFERENCE = 0x01
    private const val DATA_TYPE_ATTRIBUTE = 0x02
    private const val DATA_TYPE_STRING = 0x03
    private const val DATA_TYPE_DYNAMIC_REFERENCE = 0x07
    private const val DATA_TYPE_FIRST_COLOR_INT = 0x1c
    private const val DATA_TYPE_LAST_COLOR_INT = 0x1f
    private const val DATA_TYPE_COMPLEX_MARKER = -1

    // Framework attribute resource IDs
    private const val ATTR_ANDROID_ICON = 0x01010002
    private const val ATTR_ANDROID_NAME = 0x01010003
    private const val ATTR_ANDROID_ROUND_ICON = 0x0101052c
    private const val ATTR_ANDROID_DRAWABLE = 0x01010199
    private const val ATTR_ANDROID_PATH_DATA = 0x01010405

    private val RASTER_ICON_EXTENSIONS = setOf("png", "webp", "jpg", "jpeg", "gif", "bmp")

    private val ALLOWED_DRAWABLE_ROOT_TAGS = setOf(
        "vector",
        "gradient",
        "adaptive-icon",
        "bitmap",
        "layer-list",
        "inset",
        "scale",
        "clip",
        "rotate",
        "selector",
        "level-list",
        "shape",
        "nine-patch",
        "ripple",
        "transition",
        "animated-vector",
        "animated-selector",
        "color",
        "animation-list",
        "animated-rotate",
    )

    /** Extracts the embedded app icon from a local `.apk` [file] as a square [Bitmap], or `null` if none is embedded. */
    suspend fun extractIconBitmap(
        context: Context,
        file: File,
        targetSizePx: Int = DEFAULT_ICON_SIZE_PX,
    ): Bitmap? = withTimeoutOrNull(INSPECT_TIMEOUT_MS) {
        val appCtx = context.applicationContext ?: context
        if (!ApkInspector.isRegularFileNoFollow(file) || !file.canRead()) return@withTimeoutOrNull null
        if (ApkInspector.isAppPrivateFile(appCtx, file) || isRestrictedAndroidAppPath(file)) return@withTimeoutOrNull null
        extractValidatedFileIconBitmap(appCtx, file, targetSizePx.coerceIn(32, 1024))
    }

    internal fun isRemovableVolume(context: Context, file: File): Boolean {
        isRemovableVolumeOverride?.let { return it(file) }
        if (Build.FINGERPRINT == "robolectric") return false
        val vol = runCatching {
            context.getSystemService(StorageManager::class.java)?.getStorageVolume(file)
        }.getOrNull()
        if (vol != null) return vol.isRemovable
        val norm = FsPath.normalize(runCatching { file.canonicalPath }.getOrDefault(file.absolutePath))
        val primary = FsPath.normalize(
            runCatching { Environment.getExternalStorageDirectory().canonicalPath }.getOrDefault("/storage/emulated/0"),
        )
        val cache = FsPath.normalize(
            runCatching { context.cacheDir.canonicalPath }.getOrDefault(context.cacheDir.absolutePath),
        )
        if (FsPath.isWithin(primary, norm) || FsPath.isWithin(cache, norm)) return false
        return norm.startsWith("/storage/") && !norm.startsWith("/storage/emulated/")
    }

    private fun isRestrictedAndroidAppPath(file: File): Boolean {
        if (DirectoryIndex.hasRestrictedAndroidAppSegment(file.absolutePath)) return true
        val canonical = runCatching { file.canonicalPath }.getOrNull()
        return canonical != null && DirectoryIndex.hasRestrictedAndroidAppSegment(canonical)
    }

    /** Stages a bounded local-document `.apk` stream, extracts its embedded icon [Bitmap], and deletes the temp file. */
    suspend fun extractStagedStreamIconBitmap(
        context: Context,
        openInput: () -> InputStream,
        targetSizePx: Int = DEFAULT_ICON_SIZE_PX,
        maxBytes: Long = ApkInspector.LOCAL_DOC_STAGE_MAX_BYTES,
    ): Bitmap? = withTimeoutOrNull(INSPECT_TIMEOUT_MS) {
        val appCtx = context.applicationContext ?: context
        val dir = File(appCtx.cacheDir, "apk-inspect").apply { mkdirs() }
        val tmp = File.createTempFile("icon-", ".apk", dir)
        try {
            if (!ApkInspector.isRegularFileNoFollow(tmp)) return@withTimeoutOrNull null
            val copied = openInput().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) return@use false
                        out.write(buf, 0, n)
                    }
                    total > 0L
                }
            }
            if (!copied || !ApkInspector.isRegularFileNoFollow(tmp)) return@withTimeoutOrNull null
            extractValidatedFileIconBitmap(appCtx, tmp, targetSizePx.coerceIn(32, 1024))
        } finally {
            tmp.delete()
        }
    }

    private suspend fun extractValidatedFileIconBitmap(
        appCtx: Context,
        file: File,
        targetSizePx: Int,
    ): Bitmap? {
        val zipCheck = ApkInspector.inspectZipStructure(file)
        if (!zipCheck.zipValid || zipCheck.truncated) return null
        coroutineContext.ensureActive()

        val removable = isRemovableVolume(appCtx, file)
        val pkgInfo = if (removable) null else queryPackageArchiveInfo(appCtx.packageManager, file.path)
        val pmIconRes = pkgInfo?.applicationInfo?.icon ?: 0
        if (pkgInfo != null && (pmIconRes ushr 24) == 0x01) {
            return null
        }

        val tier1IconRes = if (pmIconRes != 0 && (pmIconRes ushr 24) != 0x01) {
            pmIconRes
        } else {
            (peekManifestIconRef(file) as? ManifestIconRef.ResourceId)?.resId ?: 0
        }

        // Skip platform ResourcesProvider/ApkAssets completely on removable storage (deterministic
        // ZipFile close avoids vold SIGKILL on USB unmount) and for pure-raster icons without XML
        // drawables (avoiding GC-retained ApkAssets FDs/mmaps on primary storage too).
        if (!removable &&
            tier1IconRes != 0 &&
            (tier1IconRes ushr 24) != 0x01 &&
            !isPureRasterIconResource(file, tier1IconRes)
        ) {
            loadIconViaResourcesProvider(appCtx, file, pkgInfo?.packageName, tier1IconRes, targetSizePx)?.let {
                return it
            }
        }
        coroutineContext.ensureActive()

        val resolved = resolveEmbeddedIconEntryBytes(
            file = file,
            knownIconResId = if ((tier1IconRes ushr 24) != 0x01) tier1IconRes else 0,
            skipZipCheck = true,
        ) ?: return null
        return decodeResolvedZipIcon(resolved, targetSizePx)
    }

    /** True when [resId] resolves in `resources.arsc` exclusively to raster icon paths (no XML drawables). */
    private fun isPureRasterIconResource(file: File, resId: Int): Boolean = runCatching {
        ZipFile(file, StandardCharsets.ISO_8859_1).use { zip ->
            val arscBytes = readBoundedZipEntry(zip, "resources.arsc", MAX_ARSC_BYTES) ?: return@use false
            val candidates = resolveResourceTableIconCandidates(arscBytes, resId)
            candidates.isNotEmpty() && candidates.all { isSafeRasterEntryPath(it.path) }
        }
    }.getOrDefault(false)

    private fun peekManifestIconRef(file: File): ManifestIconRef? = runCatching {
        ZipFile(file, StandardCharsets.ISO_8859_1).use { zip ->
            val manifestBytes = readBoundedZipEntry(zip, "AndroidManifest.xml", MAX_AXML_BYTES) ?: return@use null
            parseManifestIconRef(manifestBytes)
        }
    }.getOrNull()

    private fun loadIconViaResourcesProvider(
        context: Context,
        file: File,
        expectedPkg: String?,
        iconRes: Int,
        targetSizePx: Int,
    ): Bitmap? = runCatching {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)?.use { pfd ->
            ResourcesProvider.loadFromApk(pfd).use { provider ->
                val loader = ResourcesLoader().apply { addProvider(provider) }
                val isolatedRes = context.createConfigurationContext(
                    Configuration(context.resources.configuration),
                ).resources
                isolatedRes.addLoaders(loader)
                try {
                    val resPkg = runCatching { isolatedRes.getResourcePackageName(iconRes) }.getOrNull()
                    if (resPkg == null || resPkg == "android") return@use null
                    if (resPkg == context.packageName &&
                        (expectedPkg != context.packageName || !arscDefinesResourceId(file, iconRes))
                    ) {
                        return@use null
                    }
                    val fallbackResolver = if (expectedPkg != null && expectedPkg != context.packageName) {
                        buildIsolatedResourcesRefResolver(isolatedRes, expectedPkg, context.packageName)
                    } else {
                        null
                    }
                    loadValidatedTier1Bitmap(
                        file = file,
                        isolatedRes = isolatedRes,
                        expectedPkg = expectedPkg,
                        hostPackageName = context.packageName,
                        iconRes = iconRes,
                        density = DisplayMetrics.DENSITY_XXXHIGH,
                        targetSizePx = targetSizePx,
                        fallbackResolver = fallbackResolver,
                    ) ?: loadValidatedTier1Bitmap(
                        file = file,
                        isolatedRes = isolatedRes,
                        expectedPkg = expectedPkg,
                        hostPackageName = context.packageName,
                        iconRes = iconRes,
                        density = 0,
                        targetSizePx = targetSizePx,
                        fallbackResolver = fallbackResolver,
                    )
                } finally {
                    runCatching { isolatedRes.removeLoaders(loader) }
                    loader.clearProviders()
                }
            }
        }
    }.getOrNull()

    private fun loadValidatedTier1Bitmap(
        file: File,
        isolatedRes: Resources,
        expectedPkg: String?,
        hostPackageName: String,
        iconRes: Int,
        density: Int,
        targetSizePx: Int,
        fallbackResolver: Tier1RefResolver?,
    ): Bitmap? {
        val tv = TypedValue()
        val resolvedVal = runCatching {
            if (density != 0) {
                isolatedRes.getValueForDensity(iconRes, density, tv, true)
            } else {
                isolatedRes.getValue(iconRes, tv, true)
            }
            true
        }.getOrDefault(false)
        if (!resolvedVal || tv.type == TypedValue.TYPE_NULL) return null
        if (tv.resourceId != 0 && tv.resourceId != iconRes) {
            val resolvedPkg = runCatching { isolatedRes.getResourcePackageName(tv.resourceId) }.getOrNull()
            if (resolvedPkg == null || (resolvedPkg == hostPackageName && expectedPkg != hostPackageName)) {
                return null
            }
        }
        if (tv.type == TypedValue.TYPE_STRING) {
            val assetPath = tv.string?.toString().orEmpty()
            if (isSafeRasterEntryPath(assetPath)) {
                val bytes = readBoundedZipEntryFromFile(file, assetPath, MAX_ICON_ENTRY_BYTES)
                    ?: return null
                return decodeResolvedZipIcon(
                    ResolvedZipIcon.RasterBytes(assetPath, bytes),
                    targetSizePx,
                )
            }
            if (!isSafeTier1XmlAsset(file, assetPath, fallbackResolver = fallbackResolver)) {
                return null
            }
        }
        val drawable = runCatching {
            if (density != 0) {
                isolatedRes.getDrawableForDensity(iconRes, density, null)
            } else {
                isolatedRes.getDrawable(iconRes, null)
            }
        }.getOrNull() ?: return null
        return renderDrawableToBitmap(drawable, targetSizePx)?.takeIf(::hasVisiblePixels)
    }

    internal sealed interface Tier1RefLookupResult {
        data class Valid(val assetPaths: List<String>) : Tier1RefLookupResult
        data object Invalid : Tier1RefLookupResult
    }

    internal fun interface Tier1RefResolver {
        fun resolve(resId: Int, isAttributeRef: Boolean): Tier1RefLookupResult
    }

    private fun buildArscBytesRefResolver(
        arscBytes: ByteArray,
        chunkBudget: IntArray,
    ): Tier1RefResolver = Tier1RefResolver { resId, _ ->
        val truncated = BooleanArray(1)
        val matches = resolveArscValues(
            arsc = arscBytes,
            resId = resId,
            remainingDepth = 4,
            visited = HashSet(),
            chunkBudget = chunkBudget,
            truncated = truncated,
        )
        // Fail closed if traversal hit any depth/visited/chunk cap or the APK does not define the ID.
        if (truncated[0] || matches.isEmpty()) {
            return@Tier1RefResolver Tier1RefLookupResult.Invalid
        }
        val paths = LinkedHashSet<String>()
        for (match in matches) {
            if (match.dataType != DATA_TYPE_STRING) continue
            match.globalPool.get(match.second)?.takeIf { it.isNotBlank() }?.let { paths += it }
        }
        Tier1RefLookupResult.Valid(paths.toList())
    }

    internal fun buildIsolatedResourcesRefResolver(
        isolatedRes: Resources,
        expectedPkg: String,
        hostPackageName: String,
    ): Tier1RefResolver = Tier1RefResolver { rootId, isAttributeRef ->
        val visited = HashSet<Int>()
        val assetPaths = LinkedHashSet<String>()

        fun walk(curId: Int, remainingDepth: Int, attrRef: Boolean): Boolean {
            if (curId == 0) return false
            if ((curId ushr 24) == 0x01) return true // Android framework resource
            if (curId in visited) return true
            if (remainingDepth < 0 || visited.size >= MAX_ARSC_ALIAS_LOOKUPS) return false
            visited += curId

            val refPkg = runCatching { isolatedRes.getResourcePackageName(curId) }.getOrNull()
                ?: return false
            if (refPkg == "android") return true
            if (refPkg == hostPackageName || refPkg != expectedPkg) return false

            if (attrRef) {
                val typeName = runCatching { isolatedRes.getResourceTypeName(curId) }.getOrNull()
                return typeName == "attr"
            }

            val candidates = ArrayList<TypedValue>(2)
            val tvHi = TypedValue()
            if (runCatching {
                    isolatedRes.getValueForDensity(curId, DisplayMetrics.DENSITY_XXXHIGH, tvHi, false)
                    true
                }.getOrDefault(false)
            ) {
                candidates += tvHi
            }
            val tvDefault = TypedValue()
            if (runCatching {
                    isolatedRes.getValue(curId, tvDefault, false)
                    true
                }.getOrDefault(false)
            ) {
                candidates += tvDefault
            }

            if (candidates.isEmpty()) {
                val typeName = runCatching { isolatedRes.getResourceTypeName(curId) }.getOrNull()
                return typeName == "attr" || typeName == "style" || typeName == "array" || typeName == "plurals"
            }

            for (tv in candidates) {
                when (tv.type) {
                    TypedValue.TYPE_NULL -> Unit
                    TypedValue.TYPE_REFERENCE, DATA_TYPE_DYNAMIC_REFERENCE -> {
                        if (tv.data == 0 || !walk(tv.data, remainingDepth - 1, attrRef = false)) return false
                    }
                    TypedValue.TYPE_ATTRIBUTE -> {
                        if (tv.data != 0 && (tv.data ushr 24) != 0x01) {
                            if (!walk(tv.data, remainingDepth - 1, attrRef = true)) return false
                        }
                    }
                    TypedValue.TYPE_STRING -> {
                        val str = tv.string?.toString().orEmpty()
                        if (str.isNotBlank()) assetPaths += str
                    }
                    else -> Unit // colors, dimens, ints, floats, fractions
                }
            }
            return true
        }

        if (walk(rootId, remainingDepth = 4, attrRef = isAttributeRef)) {
            Tier1RefLookupResult.Valid(assetPaths.toList())
        } else {
            Tier1RefLookupResult.Invalid
        }
    }

    private fun readBoundedZipEntryFromFile(file: File, entryName: String, maxBytes: Int): ByteArray? = runCatching {
        ZipFile(file, StandardCharsets.ISO_8859_1).use { zip ->
            readBoundedZipEntry(zip, entryName, maxBytes)
        }
    }.getOrNull()

    internal fun arscDefinesResourceId(file: File, resId: Int): Boolean = runCatching {
        ZipFile(file, StandardCharsets.ISO_8859_1).use { zip ->
            val arscBytes = readBoundedZipEntry(zip, "resources.arsc", MAX_ARSC_BYTES) ?: return@use false
            val truncated = BooleanArray(1)
            val matches = resolveArscValues(
                arsc = arscBytes,
                resId = resId,
                remainingDepth = 4,
                visited = HashSet(),
                chunkBudget = IntArray(1) { MAX_ARSC_CHUNKS },
                truncated = truncated,
            )
            !truncated[0] && matches.isNotEmpty()
        }
    }.getOrDefault(false)

    /**
     * Fail-closed validator for any binary XML drawable passed to Tier-1 [ResourcesProvider]:
     * verifies the XML root tag is a recognized drawable type, recursively walks nested XML
     * drawables and referenced app resource IDs with depth/cycle caps, ensures every referenced
     * app ID belongs to the target APK (preventing nested host-package resource bleed-through),
     * and checks every reachable raster asset against [MAX_ICON_ENTRY_BYTES] and [MAX_ICON_DECODE_DIM].
     *
     * Uses pure-Kotlin `resources.arsc` parsing up to [maxArscBytes] (16 MiB), and falls back to
     * [fallbackResolver] (backed by the already-loaded `isolatedRes` for non-host packages) when
     * `resources.arsc` exceeds [maxArscBytes] so large APKs do not copy `resources.arsc` into heap.
     */
    internal fun isSafeTier1XmlAsset(
        file: File,
        xmlPath: String,
        fallbackResolver: Tier1RefResolver? = null,
        maxArscBytes: Int = MAX_ARSC_BYTES,
    ): Boolean = runCatching {
        if (!isSafeXmlEntryPath(xmlPath)) return@runCatching false
        ZipFile(file, StandardCharsets.ISO_8859_1).use { zip ->
            val arscEntry = zip.getEntry("resources.arsc")
            val arscBytes = if (arscEntry != null && !arscEntry.isDirectory) {
                readBoundedZipEntry(zip, "resources.arsc", maxArscBytes)
            } else {
                null
            }
            val chunkBudget = IntArray(1) { MAX_ARSC_CHUNKS }
            val refResolver: Tier1RefResolver? = when {
                arscBytes != null -> buildArscBytesRefResolver(arscBytes, chunkBudget)
                arscEntry != null && !arscEntry.isDirectory &&
                    (arscEntry.size < 0L || arscEntry.size > maxArscBytes.toLong()) &&
                    fallbackResolver != null -> fallbackResolver
                else -> null
            }
            val visitedXml = HashSet<String>()
            val visitedRes = HashSet<Int>()
            val validatedRaster = HashSet<String>()
            validateTier1DrawableXml(
                zip = zip,
                refResolver = refResolver,
                xmlPath = xmlPath,
                remainingDepth = 4,
                visitedXml = visitedXml,
                visitedRes = visitedRes,
                validatedRaster = validatedRaster,
            )
        }
    }.getOrDefault(false)

    private fun validateTier1DrawableXml(
        zip: ZipFile,
        refResolver: Tier1RefResolver?,
        xmlPath: String,
        remainingDepth: Int,
        visitedXml: MutableSet<String>,
        visitedRes: MutableSet<Int>,
        validatedRaster: MutableSet<String>,
    ): Boolean {
        if (remainingDepth < 0 || !isSafeXmlEntryPath(xmlPath)) return false
        if (!visitedXml.add(xmlPath)) return true
        if (visitedXml.size > MAX_TIER1_XML_FILES) return false
        val xmlBytes = readBoundedZipEntry(zip, xmlPath, MAX_AXML_BYTES) ?: return false
        val inspection = parseDrawableAxmlInspection(xmlBytes) ?: return false
        if (inspection.rootTag !in ALLOWED_DRAWABLE_ROOT_TAGS) return false

        for (rawStr in inspection.stringValues) {
            if (looksLikeAssetPath(rawStr) &&
                !validateTier1AssetPath(
                    zip = zip,
                    refResolver = refResolver,
                    path = rawStr,
                    remainingDepth = remainingDepth - 1,
                    visitedXml = visitedXml,
                    visitedRes = visitedRes,
                    validatedRaster = validatedRaster,
                )
            ) {
                return false
            }
        }

        val allRefs = ArrayList<Pair<Int, Boolean>>(inspection.referenceIds.size + inspection.attributeIds.size)
        for (id in inspection.referenceIds) allRefs += id to false
        for (id in inspection.attributeIds) allRefs += id to true

        for ((refId, isAttr) in allRefs) {
            if (refId == 0) return false
            if ((refId ushr 24) == 0x01) continue // Android framework resource
            if (refId in visitedRes) continue
            if (visitedRes.size >= MAX_TIER1_XML_REFS) return false
            visitedRes += refId
            val resolver = refResolver ?: return false
            val lookup = resolver.resolve(refId, isAttr)
            if (lookup !is Tier1RefLookupResult.Valid) return false
            for (targetPath in lookup.assetPaths) {
                if (looksLikeAssetPath(targetPath) &&
                    !validateTier1AssetPath(
                        zip = zip,
                        refResolver = refResolver,
                        path = targetPath,
                        remainingDepth = remainingDepth - 1,
                        visitedXml = visitedXml,
                        visitedRes = visitedRes,
                        validatedRaster = validatedRaster,
                    )
                ) {
                    return false
                }
            }
        }
        return true
    }

    private fun validateTier1AssetPath(
        zip: ZipFile,
        refResolver: Tier1RefResolver?,
        path: String,
        remainingDepth: Int,
        visitedXml: MutableSet<String>,
        visitedRes: MutableSet<Int>,
        validatedRaster: MutableSet<String>,
    ): Boolean {
        if (isSafeRasterEntryPath(path)) {
            if (!validatedRaster.add(path)) return true
            if (validatedRaster.size > MAX_TIER1_RASTER_CHECKS) return false
            val bytes = readBoundedZipEntry(zip, path, MAX_ICON_ENTRY_BYTES) ?: return false
            return hasSafeImageDimensions(bytes)
        }
        if (isSafeXmlEntryPath(path)) {
            return validateTier1DrawableXml(
                zip = zip,
                refResolver = refResolver,
                xmlPath = path,
                remainingDepth = remainingDepth,
                visitedXml = visitedXml,
                visitedRes = visitedRes,
                validatedRaster = validatedRaster,
            )
        }
        return false
    }

    private fun looksLikeAssetPath(value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("res/") ||
            trimmed.startsWith("r/") ||
            trimmed.startsWith("assets/") ||
            trimmed.startsWith("/") ||
            trimmed.contains("../") ||
            trimmed.contains('\\')
        ) {
            return true
        }
        val ext = trimmed.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in RASTER_ICON_EXTENSIONS || ext == "xml"
    }

    private data class DrawableAxmlInspection(
        val rootTag: String,
        val referenceIds: List<Int>,
        val attributeIds: List<Int>,
        val stringValues: List<String>,
    )

    private fun parseDrawableAxmlInspection(axml: ByteArray): DrawableAxmlInspection? = runCatching {
        if (axml.size < 8 || u16(axml, 0) != RES_XML_TYPE) return null
        val fileHeaderSize = u16(axml, 2)
        val totalSize = u32(axml, 4).toLong() and 0xFFFFFFFFL
        if (fileHeaderSize < 8 || totalSize < fileHeaderSize || totalSize > axml.size) return null
        val limit = totalSize.toInt()

        var pool: BinaryStringPool? = null
        var resIds = IntArray(0)
        var rootTag: String? = null
        val refs = LinkedHashSet<Int>()
        val attrRefs = LinkedHashSet<Int>()
        val strings = LinkedHashSet<String>()

        var pos = fileHeaderSize
        var chunks = 0
        while (limit - pos >= 8 && chunks++ < MAX_XML_CHUNKS) {
            val type = u16(axml, pos)
            val headerSize = u16(axml, pos + 2)
            val chunkSize = u32(axml, pos + 4).toLong() and 0xFFFFFFFFL
            if (headerSize < 8 || chunkSize < headerSize || chunkSize > (limit - pos).toLong()) return null
            val chunkEnd = pos + chunkSize.toInt()

            when (type) {
                RES_STRING_POOL_TYPE -> if (pool == null) pool = BinaryStringPool.parse(axml, pos, chunkEnd)
                RES_XML_RESOURCE_MAP_TYPE -> {
                    val count = ((chunkEnd - (pos + headerSize)) / 4).coerceIn(0, 4096)
                    resIds = IntArray(count) { idx -> u32(axml, pos + headerSize + idx * 4) }
                }
                RES_XML_START_ELEMENT_TYPE -> {
                    val sp = pool ?: return null
                    if (chunkEnd - (pos + headerSize) < 20) return null
                    val extBase = pos + headerSize
                    val tag = sp.get(u32(axml, extBase + 4)) ?: return null
                    if (rootTag == null) rootTag = tag
                    val attrStart = u16(axml, extBase + 8)
                    val attrSize = u16(axml, extBase + 10)
                    val attrCount = u16(axml, extBase + 12)
                    if (attrCount > 256 || (attrCount > 0 && (attrSize < 20 || extBase + attrStart > chunkEnd))) {
                        return null
                    }
                    for (i in 0 until attrCount) {
                        val aPos = extBase + attrStart + i * attrSize
                        if (aPos + 20 > chunkEnd) return null
                        val attrNameIdx = u32(axml, aPos + 4)
                        val attrResId = if (attrNameIdx in resIds.indices) resIds[attrNameIdx] else 0
                        val dt = u8(axml, aPos + 15)
                        val data = u32(axml, aPos + 16)
                        when (dt) {
                            DATA_TYPE_REFERENCE, DATA_TYPE_DYNAMIC_REFERENCE -> {
                                if (data != 0) {
                                    refs += data
                                    if (refs.size + attrRefs.size > MAX_TIER1_XML_REFS) return null
                                }
                            }
                            DATA_TYPE_ATTRIBUTE -> {
                                if (data != 0 && (data ushr 24) != 0x01) {
                                    attrRefs += data
                                    if (refs.size + attrRefs.size > MAX_TIER1_XML_REFS) return null
                                }
                            }
                            DATA_TYPE_STRING -> {
                                if (attrResId != ATTR_ANDROID_NAME && attrResId != ATTR_ANDROID_PATH_DATA) {
                                    sp.get(data)?.takeIf { it.isNotBlank() }?.let { s ->
                                        if (looksLikeAssetPath(s)) {
                                            strings += s
                                            if (strings.size > MAX_TIER1_XML_REFS) return null
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            pos = chunkEnd
        }
        // Fail closed if the loop exited early due to MAX_XML_CHUNKS or trailing unparsed bytes.
        if (pos != limit) return null
        val tag = rootTag ?: return null
        DrawableAxmlInspection(tag, refs.toList(), attrRefs.toList(), strings.toList())
    }.getOrNull()

    private fun hasSafeImageDimensions(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        return w in 1..MAX_ICON_DECODE_DIM && h in 1..MAX_ICON_DECODE_DIM
    }

    private fun renderDrawableToBitmap(drawable: Drawable, targetSizePx: Int): Bitmap? = runCatching {
        val out = createBitmap(targetSizePx, targetSizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        if (drawable is AdaptiveIconDrawable || drawable.intrinsicWidth <= 0 || drawable.intrinsicHeight <= 0) {
            drawable.setBounds(0, 0, targetSizePx, targetSizePx)
        } else {
            val iw = drawable.intrinsicWidth.toFloat()
            val ih = drawable.intrinsicHeight.toFloat()
            val scale = min(targetSizePx / iw, targetSizePx / ih)
            val dw = (iw * scale).roundToInt().coerceIn(1, targetSizePx)
            val dh = (ih * scale).roundToInt().coerceIn(1, targetSizePx)
            val left = (targetSizePx - dw) / 2
            val top = (targetSizePx - dh) / 2
            drawable.setBounds(left, top, left + dw, top + dh)
        }
        drawable.draw(canvas)
        out
    }.getOrNull()

    private fun hasVisiblePixels(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        val row = IntArray(w)
        for (y in 0 until h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            for (px in row) {
                if ((px ushr 24) != 0) return true
            }
        }
        return false
    }

    private fun queryPackageArchiveInfo(pm: PackageManager, archivePath: String): PackageInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(archivePath, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(archivePath, 0)
        }
    }.getOrNull()

    /** Pure binary manifest + `resources.arsc` + ZIP icon resolver (used as fallback and in JVM/fuzz tests). */
    internal fun resolveEmbeddedIconEntryBytes(
        file: File,
        knownIconResId: Int = 0,
        skipZipCheck: Boolean = false,
    ): ResolvedZipIcon? {
        if (!skipZipCheck) {
            if (!ApkInspector.isRegularFileNoFollow(file)) return null
            val zipCheck = ApkInspector.inspectZipStructure(file)
            if (!zipCheck.zipValid || zipCheck.truncated) return null
        }
        return runCatching {
            ZipFile(file, StandardCharsets.ISO_8859_1).use { zip ->
                val iconRef: ManifestIconRef = if (knownIconResId != 0 && (knownIconResId ushr 24) != 0x01) {
                    ManifestIconRef.ResourceId(knownIconResId)
                } else {
                    val manifestBytes = readBoundedZipEntry(zip, "AndroidManifest.xml", MAX_AXML_BYTES)
                        ?: return@use null
                    parseManifestIconRef(manifestBytes) ?: return@use null
                }

                when (iconRef) {
                    is ManifestIconRef.DirectPath -> {
                        if (!isSafeRasterEntryPath(iconRef.path)) return@use null
                        val bytes = readBoundedZipEntry(zip, iconRef.path, MAX_ICON_ENTRY_BYTES) ?: return@use null
                        ResolvedZipIcon.RasterBytes(iconRef.path, bytes)
                    }
                    is ManifestIconRef.ResourceId -> {
                        if (iconRef.resId == 0 || (iconRef.resId ushr 24) == 0x01) return@use null
                        val arscBytes = readBoundedZipEntry(zip, "resources.arsc", MAX_ARSC_BYTES)
                            ?: return@use null
                        val candidates = resolveResourceTableIconCandidates(arscBytes, iconRef.resId)
                        if (candidates.isEmpty()) return@use null

                        resolveBestRasterFromCandidates(zip, candidates)?.let { return@use it }

                        // Adaptive icon XML fallback (e.g. res/mipmap-anydpi-v26/ic_launcher.xml)
                        val seenXml = HashSet<String>()
                        for (cand in candidates) {
                            if (!isSafeXmlEntryPath(cand.path) || !seenXml.add(cand.path)) continue
                            if (seenXml.size > MAX_ADAPTIVE_XML_CANDIDATES) break
                            val xmlBytes = readBoundedZipEntry(zip, cand.path, MAX_AXML_BYTES) ?: continue
                            val parsedAdaptive = parseAdaptiveIconAxml(xmlBytes) ?: continue
                            val fgBytes = resolveLayerRasterBytes(zip, arscBytes, parsedAdaptive.foreground) ?: continue
                            val bgColor = resolveLayerColorArgb(arscBytes, parsedAdaptive.background)
                            val bgBytes = if (bgColor == null) {
                                resolveLayerRasterBytes(zip, arscBytes, parsedAdaptive.background)
                            } else {
                                null
                            }
                            return@use ResolvedZipIcon.AdaptiveLayers(
                                backgroundColorArgb = bgColor,
                                backgroundBytes = bgBytes,
                                foregroundBytes = fgBytes,
                            )
                        }
                        null
                    }
                }
            }
        }.getOrNull()
    }

    private fun resolveBestRasterFromCandidates(
        zip: ZipFile,
        candidates: List<ArscIconCandidate>,
    ): ResolvedZipIcon.RasterBytes? {
        val rasterCandidates = candidates.filter { isSafeRasterEntryPath(it.path) }
        if (rasterCandidates.isEmpty()) return null
        val ordered = rasterCandidates.sortedWith(
            compareByDescending<ArscIconCandidate> { !it.path.endsWith(".9.png", ignoreCase = true) }
                .thenByDescending { densityRank(it.density) },
        )
        for (cand in ordered) {
            val bytes = readBoundedZipEntry(zip, cand.path, MAX_ICON_ENTRY_BYTES)
            if (bytes != null && bytes.isNotEmpty()) {
                return ResolvedZipIcon.RasterBytes(cand.path, bytes)
            }
        }
        return null
    }

    private fun resolveLayerRasterBytes(
        zip: ZipFile,
        arscBytes: ByteArray,
        layer: AdaptiveLayerValue?,
    ): ByteArray? {
        return when (layer) {
            is AdaptiveLayerValue.DirectPath -> {
                if (!isSafeRasterEntryPath(layer.path)) null
                else readBoundedZipEntry(zip, layer.path, MAX_ICON_ENTRY_BYTES)
            }
            is AdaptiveLayerValue.Reference -> {
                if (layer.resId == 0 || (layer.resId ushr 24) == 0x01) return null
                val cands = resolveResourceTableIconCandidates(arscBytes, layer.resId)
                resolveBestRasterFromCandidates(zip, cands)?.bytes
            }
            else -> null
        }
    }

    private fun resolveLayerColorArgb(
        arscBytes: ByteArray,
        layer: AdaptiveLayerValue?,
    ): Int? = when (layer) {
        is AdaptiveLayerValue.ColorInt -> layer.argb
        is AdaptiveLayerValue.Reference -> resolveResourceTableColor(arscBytes, layer.resId)
        else -> null
    }

    private fun decodeResolvedZipIcon(resolved: ResolvedZipIcon, targetSizePx: Int): Bitmap? {
        return when (resolved) {
            is ResolvedZipIcon.RasterBytes -> {
                val decoded = decodeSafeBitmap(resolved.bytes, targetSizePx) ?: return null
                fitBitmapIntoSquare(decoded, targetSizePx).also { fitted ->
                    if (fitted !== decoded && !decoded.isRecycled) decoded.recycle()
                }.takeIf(::hasVisiblePixels)
            }
            is ResolvedZipIcon.AdaptiveLayers -> {
                val fg = decodeSafeBitmap(resolved.foregroundBytes, targetSizePx) ?: return null
                val bg = resolved.backgroundBytes?.let { decodeSafeBitmap(it, targetSizePx) }
                try {
                    compositeAdaptiveLayers(resolved.backgroundColorArgb, bg, fg, targetSizePx)
                        ?.takeIf(::hasVisiblePixels)
                } finally {
                    if (!fg.isRecycled) fg.recycle()
                    if (bg != null && !bg.isRecycled) bg.recycle()
                }
            }
        }
    }

    private fun decodeSafeBitmap(bytes: ByteArray, targetSizePx: Int): Bitmap? = runCatching {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0 || w > MAX_ICON_DECODE_DIM || h > MAX_ICON_DECODE_DIM) return null

        var sample = 1
        while (w / (sample * 2) >= targetSizePx && h / (sample * 2) >= targetSizePx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }.getOrNull()

    private fun fitBitmapIntoSquare(src: Bitmap, targetSizePx: Int): Bitmap {
        if (src.width == targetSizePx && src.height == targetSizePx) return src
        val out = createBitmap(targetSizePx, targetSizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val scale = min(targetSizePx.toFloat() / src.width.toFloat(), targetSizePx.toFloat() / src.height.toFloat())
        val dw = (src.width * scale).coerceAtLeast(1f)
        val dh = (src.height * scale).coerceAtLeast(1f)
        val left = (targetSizePx - dw) / 2f
        val top = (targetSizePx - dh) / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(src, null, RectF(left, top, left + dw, top + dh), paint)
        return out
    }

    private fun compositeAdaptiveLayers(
        bgColorArgb: Int?,
        bgBitmap: Bitmap?,
        fgBitmap: Bitmap,
        targetSizePx: Int,
    ): Bitmap? = runCatching {
        val out = createBitmap(targetSizePx, targetSizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val radius = targetSizePx * 0.22f
        val clipPath = Path().apply {
            addRoundRect(RectF(0f, 0f, targetSizePx.toFloat(), targetSizePx.toFloat()), radius, radius, Path.Direction.CW)
        }
        canvas.save()
        canvas.clipPath(clipPath)

        // Adaptive icon layers span 108dp while the visible safe mask spans the inner 72dp (1.5x full bleed).
        val layerSpan = targetSizePx * 1.5f
        val inset = (targetSizePx - layerSpan) / 2f
        val layerRect = RectF(inset, inset, inset + layerSpan, inset + layerSpan)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        if (bgColorArgb != null) {
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColorArgb }
            canvas.drawRect(0f, 0f, targetSizePx.toFloat(), targetSizePx.toFloat(), bgPaint)
        } else if (bgBitmap != null) {
            canvas.drawBitmap(bgBitmap, null, layerRect, paint)
        }
        canvas.drawBitmap(fgBitmap, null, layerRect, paint)
        canvas.restore()
        out
    }.getOrNull()

    private fun readBoundedZipEntry(zip: ZipFile, entryName: String, maxBytes: Int): ByteArray? {
        val entry = zip.getEntry(entryName) ?: return null
        if (entry.isDirectory) return null
        val declared = entry.size
        if (declared == 0L || declared > maxBytes.toLong()) return null
        val effectiveLimit = if (declared > 0L) min(maxBytes.toLong(), declared).toInt() else maxBytes
        return zip.getInputStream(entry).use { inp ->
            val chunks = ArrayList<ByteArray>()
            val scratch = ByteArray(min(64 * 1024, maxBytes).coerceAtLeast(1024))
            var total = 0
            while (true) {
                val n = inp.read(scratch)
                if (n < 0) break
                if (n == 0) continue
                if (total + n > effectiveLimit) return@use null
                chunks += scratch.copyOf(n)
                total += n
            }
            if (total == 0) return@use null
            if (chunks.size == 1) return@use chunks[0]
            val result = ByteArray(total)
            var offset = 0
            for (chunk in chunks) {
                System.arraycopy(chunk, 0, result, offset, chunk.size)
                offset += chunk.size
            }
            result
        }
    }

    private fun isSafeApkAssetPath(path: String): Boolean {
        if (path.isBlank() || path.length > 512) return false
        if (path.contains('\u0000') || path.contains('\\') || path.startsWith('/')) return false
        if (!path.startsWith("res/") && !path.startsWith("r/") && !path.startsWith("assets/")) return false
        return path.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }

    private fun isSafeRasterEntryPath(path: String): Boolean {
        if (!isSafeApkAssetPath(path)) return false
        val ext = path.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in RASTER_ICON_EXTENSIONS
    }

    private fun isSafeXmlEntryPath(path: String): Boolean =
        isSafeApkAssetPath(path) && path.endsWith(".xml", ignoreCase = true)

    private fun densityRank(density: Int): Int = when (density) {
        640 -> 700 // xxxhdpi
        480 -> 650 // xxhdpi
        320 -> 600 // xhdpi
        0xFFFF -> 550 // nodpi
        240 -> 500 // hdpi
        160 -> 400 // mdpi
        0 -> 350 // default
        120 -> 300 // ldpi
        0xFFFE -> 100 // anydpi (typically XML)
        else -> density.coerceIn(1, 699)
    }

    internal sealed interface ResolvedZipIcon {
        data class RasterBytes(val entryPath: String, val bytes: ByteArray) : ResolvedZipIcon
        data class AdaptiveLayers(
            val backgroundColorArgb: Int?,
            val backgroundBytes: ByteArray?,
            val foregroundBytes: ByteArray,
        ) : ResolvedZipIcon
    }

    internal sealed interface ManifestIconRef {
        data class ResourceId(val resId: Int) : ManifestIconRef
        data class DirectPath(val path: String) : ManifestIconRef
    }

    internal data class ArscIconCandidate(
        val path: String,
        val density: Int,
    )

    private sealed interface AdaptiveLayerValue {
        data class Reference(val resId: Int) : AdaptiveLayerValue
        data class ColorInt(val argb: Int) : AdaptiveLayerValue
        data class DirectPath(val path: String) : AdaptiveLayerValue
    }

    private data class ParsedAdaptiveIcon(
        val background: AdaptiveLayerValue?,
        val foreground: AdaptiveLayerValue?,
    )

    /**
     * Parses a binary `AndroidManifest.xml` (`RES_XML_TYPE = 0x0003`) to extract `<application android:icon>`
     * (or `<application android:roundIcon>` when `android:icon` is omitted).
     */
    internal fun parseManifestIconRef(axml: ByteArray): ManifestIconRef? = runCatching {
        if (axml.size < 8 || u16(axml, 0) != RES_XML_TYPE) return null
        val fileHeaderSize = u16(axml, 2)
        val totalSize = u32(axml, 4).toLong() and 0xFFFFFFFFL
        if (fileHeaderSize < 8 || totalSize < fileHeaderSize || totalSize > axml.size) return null
        val limit = totalSize.toInt()

        var pool: BinaryStringPool? = null
        var resIds = IntArray(0)
        var pos = fileHeaderSize
        var chunks = 0
        while (limit - pos >= 8 && chunks++ < MAX_XML_CHUNKS) {
            val type = u16(axml, pos)
            val headerSize = u16(axml, pos + 2)
            val chunkSize = u32(axml, pos + 4).toLong() and 0xFFFFFFFFL
            if (headerSize < 8 || chunkSize < headerSize || chunkSize > (limit - pos).toLong()) break
            val chunkEnd = pos + chunkSize.toInt()

            when (type) {
                RES_STRING_POOL_TYPE -> {
                    if (pool == null) pool = BinaryStringPool.parse(axml, pos, chunkEnd)
                }
                RES_XML_RESOURCE_MAP_TYPE -> {
                    val count = ((chunkEnd - (pos + headerSize)) / 4).coerceIn(0, 4096)
                    resIds = IntArray(count) { idx -> u32(axml, pos + headerSize + idx * 4) }
                }
                RES_XML_START_ELEMENT_TYPE -> {
                    val sp = pool
                    if (sp != null && chunkEnd - (pos + headerSize) >= 20) {
                        val extBase = pos + headerSize
                        val elemNameIdx = u32(axml, extBase + 4)
                        if (sp.get(elemNameIdx) == "application") {
                            val attrStart = u16(axml, extBase + 8)
                            val attrSize = u16(axml, extBase + 10)
                            val attrCount = u16(axml, extBase + 12).coerceAtMost(512)
                            if (attrSize >= 20 && extBase + attrStart <= chunkEnd) {
                                var primaryIcon: ManifestIconRef? = null
                                var roundIcon: ManifestIconRef? = null
                                for (i in 0 until attrCount) {
                                    val aPos = extBase + attrStart + i * attrSize
                                    if (aPos + 20 > chunkEnd) break
                                    val attrNameIdx = u32(axml, aPos + 4)
                                    val attrResId = if (attrNameIdx in resIds.indices) resIds[attrNameIdx] else 0
                                    val attrName = sp.get(attrNameIdx)
                                    val isIcon = attrResId == ATTR_ANDROID_ICON || (attrResId == 0 && attrName == "icon")
                                    val isRound = attrResId == ATTR_ANDROID_ROUND_ICON || (attrResId == 0 && attrName == "roundIcon")
                                    if (!isIcon && !isRound) continue

                                    val dataType = u8(axml, aPos + 15)
                                    val data = u32(axml, aPos + 16)
                                    val parsed = when (dataType) {
                                        DATA_TYPE_REFERENCE -> if (data != 0 && (data ushr 24) != 0x01) {
                                            ManifestIconRef.ResourceId(data)
                                        } else {
                                            null
                                        }
                                        DATA_TYPE_STRING -> sp.get(data)?.takeIf { it.isNotBlank() }?.let {
                                            ManifestIconRef.DirectPath(it)
                                        }
                                        else -> null
                                    }
                                    if (isIcon && parsed != null) primaryIcon = parsed
                                    if (isRound && parsed != null && roundIcon == null) roundIcon = parsed
                                }
                                return primaryIcon ?: roundIcon
                            }
                        }
                    }
                }
            }
            pos = chunkEnd
        }
        null
    }.getOrNull()

    private fun parseAdaptiveIconAxml(axml: ByteArray): ParsedAdaptiveIcon? = runCatching {
        if (axml.size < 8 || u16(axml, 0) != RES_XML_TYPE) return null
        val fileHeaderSize = u16(axml, 2)
        val totalSize = u32(axml, 4).toLong() and 0xFFFFFFFFL
        if (fileHeaderSize < 8 || totalSize < fileHeaderSize || totalSize > axml.size) return null
        val limit = totalSize.toInt()

        var pool: BinaryStringPool? = null
        var resIds = IntArray(0)
        var sawAdaptiveRoot = false
        var bg: AdaptiveLayerValue? = null
        var fg: AdaptiveLayerValue? = null

        var pos = fileHeaderSize
        var chunks = 0
        while (limit - pos >= 8 && chunks++ < MAX_XML_CHUNKS) {
            val type = u16(axml, pos)
            val headerSize = u16(axml, pos + 2)
            val chunkSize = u32(axml, pos + 4).toLong() and 0xFFFFFFFFL
            if (headerSize < 8 || chunkSize < headerSize || chunkSize > (limit - pos).toLong()) break
            val chunkEnd = pos + chunkSize.toInt()

            when (type) {
                RES_STRING_POOL_TYPE -> if (pool == null) pool = BinaryStringPool.parse(axml, pos, chunkEnd)
                RES_XML_RESOURCE_MAP_TYPE -> {
                    val count = ((chunkEnd - (pos + headerSize)) / 4).coerceIn(0, 4096)
                    resIds = IntArray(count) { idx -> u32(axml, pos + headerSize + idx * 4) }
                }
                RES_XML_START_ELEMENT_TYPE -> {
                    val sp = pool
                    if (sp != null && chunkEnd - (pos + headerSize) >= 20) {
                        val extBase = pos + headerSize
                        val tag = sp.get(u32(axml, extBase + 4))
                        if (tag == "adaptive-icon") {
                            sawAdaptiveRoot = true
                        } else if (sawAdaptiveRoot && (tag == "background" || tag == "foreground")) {
                            val attrStart = u16(axml, extBase + 8)
                            val attrSize = u16(axml, extBase + 10)
                            val attrCount = u16(axml, extBase + 12).coerceAtMost(64)
                            if (attrSize >= 20 && extBase + attrStart <= chunkEnd) {
                                for (i in 0 until attrCount) {
                                    val aPos = extBase + attrStart + i * attrSize
                                    if (aPos + 20 > chunkEnd) break
                                    val attrNameIdx = u32(axml, aPos + 4)
                                    val attrResId = if (attrNameIdx in resIds.indices) resIds[attrNameIdx] else 0
                                    val attrName = sp.get(attrNameIdx)
                                    if (attrResId != ATTR_ANDROID_DRAWABLE && (attrResId != 0 || attrName != "drawable")) continue
                                    val dt = u8(axml, aPos + 15)
                                    val data = u32(axml, aPos + 16)
                                    val layerVal = when {
                                        dt == DATA_TYPE_REFERENCE && data != 0 -> AdaptiveLayerValue.Reference(data)
                                        dt in DATA_TYPE_FIRST_COLOR_INT..DATA_TYPE_LAST_COLOR_INT -> AdaptiveLayerValue.ColorInt(data)
                                        dt == DATA_TYPE_STRING -> sp.get(data)?.let { AdaptiveLayerValue.DirectPath(it) }
                                        else -> null
                                    }
                                    if (tag == "background" && bg == null) bg = layerVal
                                    if (tag == "foreground" && fg == null) fg = layerVal
                                }
                            }
                        }
                    }
                }
            }
            pos = chunkEnd
        }
        if (sawAdaptiveRoot && fg != null) ParsedAdaptiveIcon(bg, fg) else null
    }.getOrNull()

    /**
     * Resolves file-path string entries for [resId] (`0xPPTTTEEE`) from a binary `resources.arsc`
     * table, following up to [maxDepth] `TYPE_REFERENCE` aliases with cycle detection.
     */
    internal fun resolveResourceTableIconCandidates(
        arsc: ByteArray,
        resId: Int,
        maxDepth: Int = 4,
    ): List<ArscIconCandidate> = runCatching {
        resolveArscValues(arsc, resId, maxDepth, visited = HashSet(), chunkBudget = IntArray(1) { MAX_ARSC_CHUNKS })
            .mapNotNull { (dt, data, density, globalPool) ->
                if (dt == DATA_TYPE_STRING) {
                    globalPool.get(data)?.takeIf { it.isNotBlank() }?.let { ArscIconCandidate(it, density) }
                } else {
                    null
                }
            }
            .sortedByDescending { densityRank(it.density) }
    }.getOrDefault(emptyList())

    private fun resolveResourceTableColor(
        arsc: ByteArray,
        resId: Int,
        maxDepth: Int = 4,
    ): Int? = runCatching {
        resolveArscValues(arsc, resId, maxDepth, visited = HashSet(), chunkBudget = IntArray(1) { MAX_ARSC_CHUNKS })
            .firstOrNull { (dt, _, _, _) -> dt in DATA_TYPE_FIRST_COLOR_INT..DATA_TYPE_LAST_COLOR_INT }
            ?.second
    }.getOrNull()

    private data class RawArscMatch(
        val dataType: Int,
        val second: Int,
        val density: Int,
        val globalPool: BinaryStringPool,
    )

    private fun resolveArscValues(
        arsc: ByteArray,
        resId: Int,
        remainingDepth: Int,
        visited: MutableSet<Int>,
        chunkBudget: IntArray,
        truncated: BooleanArray = BooleanArray(1),
    ): List<RawArscMatch> {
        if (resId == 0) return emptyList()
        if (resId in visited) return emptyList()
        if (remainingDepth < 0 || visited.size >= MAX_ARSC_ALIAS_LOOKUPS || chunkBudget[0] <= 0) {
            truncated[0] = true
            return emptyList()
        }
        visited.add(resId)
        if (arsc.size < 12 || u16(arsc, 0) != RES_TABLE_TYPE) return emptyList()
        val tableHeaderSize = u16(arsc, 2)
        val tableTotalSize = u32(arsc, 4).toLong() and 0xFFFFFFFFL
        if (tableHeaderSize < 12 || tableTotalSize < tableHeaderSize || tableTotalSize > arsc.size) return emptyList()
        val limit = tableTotalSize.toInt()

        val targetPkgId = (resId ushr 24) and 0xFF
        val targetTypeId = (resId ushr 16) and 0xFF
        val targetEntryIdx = resId and 0xFFFF
        if (targetPkgId == 0 || targetPkgId == 0x01 || targetTypeId == 0) return emptyList()

        var globalPool: BinaryStringPool? = null
        val directMatches = ArrayList<RawArscMatch>()
        val aliasIds = LinkedHashSet<Int>()

        var pos = tableHeaderSize
        while (limit - pos >= 8) {
            if (chunkBudget[0]-- <= 0) {
                truncated[0] = true
                break
            }
            val chunkType = u16(arsc, pos)
            val headerSize = u16(arsc, pos + 2)
            val chunkSize = u32(arsc, pos + 4).toLong() and 0xFFFFFFFFL
            if (headerSize < 8 || chunkSize < headerSize || chunkSize > (limit - pos).toLong()) {
                truncated[0] = true
                break
            }
            val chunkEnd = pos + chunkSize.toInt()

            when (chunkType) {
                RES_STRING_POOL_TYPE -> if (globalPool == null) {
                    globalPool = BinaryStringPool.parse(arsc, pos, chunkEnd)
                }
                RES_TABLE_PACKAGE_TYPE -> {
                    val gp = globalPool
                    if (gp != null && chunkEnd - pos >= 284) {
                        val pkgId = u32(arsc, pos + 8) and 0xFF
                        if (pkgId == targetPkgId) {
                            val typeStringsOff = u32(arsc, pos + 268)
                            val subStart = if (typeStringsOff in 284 until (chunkEnd - pos)) {
                                pos + typeStringsOff
                            } else {
                                pos + headerSize
                            }
                            scanPackageTypeChunks(
                                arsc = arsc,
                                subStart = subStart,
                                pkgEnd = chunkEnd,
                                targetTypeId = targetTypeId,
                                targetEntryIdx = targetEntryIdx,
                                globalPool = gp,
                                directOut = directMatches,
                                aliasOut = aliasIds,
                                chunkBudget = chunkBudget,
                                truncated = truncated,
                            )
                        }
                    }
                }
            }
            pos = chunkEnd
        }
        if (pos != limit) truncated[0] = true

        if (aliasIds.isEmpty()) return directMatches
        val combined = ArrayList<RawArscMatch>(directMatches.size + aliasIds.size)
        combined += directMatches
        val gp = globalPool
        for (alias in aliasIds) {
            if ((alias ushr 24) == 0x01) {
                if (gp != null) combined += RawArscMatch(DATA_TYPE_COMPLEX_MARKER, alias, 0, gp)
                continue
            }
            if (alias in visited) continue
            if (remainingDepth == 0 || visited.size >= MAX_ARSC_ALIAS_LOOKUPS || chunkBudget[0] <= 0) {
                truncated[0] = true
                break
            }
            combined += resolveArscValues(arsc, alias, remainingDepth - 1, visited, chunkBudget, truncated)
        }
        return combined
    }

    private fun scanPackageTypeChunks(
        arsc: ByteArray,
        subStart: Int,
        pkgEnd: Int,
        targetTypeId: Int,
        targetEntryIdx: Int,
        globalPool: BinaryStringPool,
        directOut: MutableList<RawArscMatch>,
        aliasOut: MutableSet<Int>,
        chunkBudget: IntArray,
        truncated: BooleanArray,
    ) {
        var pos = subStart
        while (pkgEnd - pos >= 8) {
            if (chunkBudget[0]-- <= 0) {
                truncated[0] = true
                break
            }
            val type = u16(arsc, pos)
            val headerSize = u16(arsc, pos + 2)
            val chunkSize = u32(arsc, pos + 4).toLong() and 0xFFFFFFFFL
            if (headerSize < 8 || chunkSize < headerSize || chunkSize > (pkgEnd - pos).toLong()) {
                truncated[0] = true
                break
            }
            val chunkEnd = pos + chunkSize.toInt()

            if (type == RES_TABLE_TYPE_TYPE && headerSize >= 24 && chunkEnd - pos >= headerSize) {
                val typeId = u8(arsc, pos + 8)
                if (typeId == targetTypeId) {
                    val flags = u8(arsc, pos + 9)
                    val entryCount = u32(arsc, pos + 12).toLong() and 0xFFFFFFFFL
                    val entriesStart = u32(arsc, pos + 16).toLong() and 0xFFFFFFFFL
                    val configSize = u32(arsc, pos + 20).toLong() and 0xFFFFFFFFL
                    val density = if (configSize >= 16L && pos + 20 + 16 <= chunkEnd) {
                        u16(arsc, pos + 20 + 14)
                    } else {
                        0
                    }

                    val entryPos = lookupTypeEntryOffset(
                        arsc = arsc,
                        chunkStart = pos,
                        headerSize = headerSize,
                        chunkEnd = chunkEnd,
                        flags = flags,
                        entryCount = entryCount,
                        entriesStart = entriesStart,
                        targetEntryIdx = targetEntryIdx,
                        chunkBudget = chunkBudget,
                        truncated = truncated,
                    )
                    if (entryPos >= 0 && chunkEnd - entryPos >= 8) {
                        val entryFlags = u16(arsc, entryPos + 2)
                        if ((entryFlags and ENTRY_FLAG_COMPACT) != 0) {
                            val dt = (entryFlags ushr 8) and 0xFF
                            val data = u32(arsc, entryPos + 4)
                            if ((dt == DATA_TYPE_REFERENCE || dt == DATA_TYPE_DYNAMIC_REFERENCE) && data != 0) {
                                aliasOut += data
                            } else if (dt == DATA_TYPE_ATTRIBUTE && data != 0 && (data ushr 24) != 0x01) {
                                aliasOut += data
                            } else if (dt != DATA_TYPE_NULL) {
                                directOut += RawArscMatch(dt, data, density, globalPool)
                            }
                        } else if ((entryFlags and ENTRY_FLAG_COMPLEX) != 0) {
                            directOut += RawArscMatch(DATA_TYPE_COMPLEX_MARKER, 0, density, globalPool)
                        } else {
                            val entryHeaderSize = u16(arsc, entryPos)
                            val valPos = entryPos + entryHeaderSize
                            if (entryHeaderSize >= 8 && valPos >= entryPos && chunkEnd - valPos >= 8) {
                                val dt = u8(arsc, valPos + 3)
                                val data = u32(arsc, valPos + 4)
                                if ((dt == DATA_TYPE_REFERENCE || dt == DATA_TYPE_DYNAMIC_REFERENCE) && data != 0) {
                                    aliasOut += data
                                } else if (dt == DATA_TYPE_ATTRIBUTE && data != 0 && (data ushr 24) != 0x01) {
                                    aliasOut += data
                                } else if (dt != DATA_TYPE_NULL) {
                                    directOut += RawArscMatch(dt, data, density, globalPool)
                                }
                            }
                        }
                    }
                }
            }
            pos = chunkEnd
        }
        if (pos != pkgEnd) truncated[0] = true
    }

    private fun lookupTypeEntryOffset(
        arsc: ByteArray,
        chunkStart: Int,
        headerSize: Int,
        chunkEnd: Int,
        flags: Int,
        entryCount: Long,
        entriesStart: Long,
        targetEntryIdx: Int,
        chunkBudget: IntArray,
        truncated: BooleanArray,
    ): Int {
        if (entryCount <= 0L || entriesStart < headerSize.toLong() || entriesStart >= (chunkEnd - chunkStart).toLong()) {
            return -1
        }
        val offsetsBase = chunkStart + headerSize
        val entriesBase = chunkStart + entriesStart.toInt()
        val isSparse = (flags and TYPE_FLAG_SPARSE) != 0
        val isOffset16 = (flags and TYPE_FLAG_OFFSET16) != 0

        val relOffsetBytes: Long = when {
            !isSparse && !isOffset16 -> {
                if (targetEntryIdx.toLong() >= entryCount) return -1
                val slot = offsetsBase.toLong() + targetEntryIdx.toLong() * 4L
                if (slot + 4L > entriesBase.toLong()) return -1
                val raw = u32(arsc, slot.toInt())
                if (raw == -1) return -1
                raw.toLong() and 0xFFFFFFFFL
            }
            !isSparse && isOffset16 -> {
                if (targetEntryIdx.toLong() >= entryCount) return -1
                val slot = offsetsBase.toLong() + targetEntryIdx.toLong() * 2L
                if (slot + 2L > entriesBase.toLong()) return -1
                val raw16 = u16(arsc, slot.toInt())
                if (raw16 == 0xFFFF) return -1
                raw16.toLong() * 4L
            }
            else -> {
                // isSparse: per AOSP ResourceTypes.h, ResTable_sparseTypeEntry is always 4 bytes
                // (uint16 idx, uint16 offset/4), sorted ascending by idx (at most 65,536 entries).
                if (entryCount > MAX_SPARSE_TYPE_ENTRIES) truncated[0] = true
                val maxPairs = minOf(
                    entryCount,
                    ((entriesBase - offsetsBase) / 4).toLong().coerceAtLeast(0L),
                    MAX_SPARSE_TYPE_ENTRIES,
                ).toInt()
                var lo = 0
                var hi = maxPairs - 1
                var found = -1L
                while (lo <= hi) {
                    if (chunkBudget[0]-- <= 0) {
                        truncated[0] = true
                        break
                    }
                    val mid = (lo + hi) ushr 1
                    val slot = offsetsBase + mid * 4
                    val idx = u16(arsc, slot)
                    when {
                        idx == targetEntryIdx -> {
                            val off16 = u16(arsc, slot + 2)
                            if (off16 != 0xFFFF) found = off16.toLong() * 4L
                            break
                        }
                        idx < targetEntryIdx -> lo = mid + 1
                        else -> hi = mid - 1
                    }
                }
                if (found < 0L) return -1 else found
            }
        }

        val absPos = entriesBase.toLong() + relOffsetBytes
        return if (absPos in entriesBase.toLong()..(chunkEnd - 8).toLong()) absPos.toInt() else -1
    }

    private class BinaryStringPool private constructor(
        private val buf: ByteArray,
        private val chunkStart: Int,
        private val chunkEnd: Int,
        private val offsetsBase: Int,
        private val stringCount: Int,
        private val stringsBase: Int,
        private val isUtf8: Boolean,
    ) {
        fun get(index: Int): String? {
            if (index < 0 || index >= stringCount) return null
            val offPos = offsetsBase + index * 4
            if (offPos + 4 > chunkEnd) return null
            val rel = u32(buf, offPos).toLong() and 0xFFFFFFFFL
            val strPosLong = stringsBase.toLong() + rel
            if (strPosLong < stringsBase.toLong() || strPosLong >= chunkEnd.toLong()) return null
            var pos = strPosLong.toInt()

            return if (isUtf8) {
                if (pos >= chunkEnd) return null
                val b0 = u8(buf, pos)
                pos += if ((b0 and 0x80) != 0) 2 else 1
                if (pos >= chunkEnd) return null
                val l0 = u8(buf, pos)
                val byteLen: Int
                if ((l0 and 0x80) != 0) {
                    if (pos + 1 >= chunkEnd) return null
                    byteLen = ((l0 and 0x7F) shl 8) or u8(buf, pos + 1)
                    pos += 2
                } else {
                    byteLen = l0
                    pos += 1
                }
                if (byteLen < 0 || byteLen > MAX_STRING_LEN || pos + byteLen > chunkEnd) return null
                String(buf, pos, byteLen, StandardCharsets.UTF_8)
            } else {
                if (pos + 2 > chunkEnd) return null
                val c0 = u16(buf, pos)
                val charLen: Int
                if ((c0 and 0x8000) != 0) {
                    if (pos + 4 > chunkEnd) return null
                    charLen = ((c0 and 0x7FFF) shl 16) or u16(buf, pos + 2)
                    pos += 4
                } else {
                    charLen = c0
                    pos += 2
                }
                val byteLen = charLen.toLong() * 2L
                if (charLen < 0 || charLen > MAX_STRING_LEN || pos.toLong() + byteLen > chunkEnd.toLong()) return null
                String(buf, pos, byteLen.toInt(), StandardCharsets.UTF_16LE)
            }
        }

        companion object {
            private const val MAX_STRING_LEN = 4096

            fun parse(buf: ByteArray, chunkStart: Int, chunkEnd: Int): BinaryStringPool? {
                if (chunkEnd - chunkStart < 28) return null
                val headerSize = u16(buf, chunkStart + 2)
                if (headerSize < 28 || chunkStart + headerSize > chunkEnd) return null
                val stringCountLong = u32(buf, chunkStart + 8).toLong() and 0xFFFFFFFFL
                val flags = u32(buf, chunkStart + 16)
                val stringsStartLong = u32(buf, chunkStart + 20).toLong() and 0xFFFFFFFFL
                val offsetsBase = chunkStart + headerSize
                val maxPossibleStrings = ((chunkEnd - offsetsBase) / 4).coerceAtLeast(0)
                if (stringCountLong > maxPossibleStrings.toLong()) return null
                val stringsBaseLong = chunkStart.toLong() + stringsStartLong
                if (stringsBaseLong < offsetsBase.toLong() + stringCountLong * 4L || stringsBaseLong > chunkEnd.toLong()) {
                    return null
                }
                return BinaryStringPool(
                    buf = buf,
                    chunkStart = chunkStart,
                    chunkEnd = chunkEnd,
                    offsetsBase = offsetsBase,
                    stringCount = stringCountLong.toInt(),
                    stringsBase = stringsBaseLong.toInt(),
                    isUtf8 = (flags and UTF8_FLAG) != 0,
                )
            }
        }
    }

    private fun u8(b: ByteArray, off: Int): Int = b[off].toInt() and 0xFF

    private fun u16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)
}
