// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ApkIconExtractorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun extractsHighestDensityEmbeddedRasterIconFromCompiledApk() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val mdpiPng = createSolidPngBytes(16, 16, Color.rgb(200, 30, 30))
        val xxhdpiPng = createSolidPngBytes(64, 64, Color.rgb(20, 180, 90))
        val iconResId = 0x7f020000

        val apk = tmp.newFile("app-with-icon.apk")
        writeTestApk(
            target = apk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml(
                packageName = "com.example.demo",
                iconResId = iconResId,
            ),
            arscBytes = ApkBinaryFixtures.buildResourcesArsc(
                packageId = 0x7f,
                typeId = 0x02,
                configs = listOf(
                    160 to listOf(0 to (0x03 to "res/mipmap-mdpi-v4/ic_launcher.png")),
                    480 to listOf(0 to (0x03 to "res/mipmap-xxhdpi-v4/ic_launcher.png")),
                ),
            ),
            extraEntries = mapOf(
                "res/mipmap-mdpi-v4/ic_launcher.png" to mdpiPng,
                "res/mipmap-xxhdpi-v4/ic_launcher.png" to xxhdpiPng,
            ),
        )

        val resolved = ApkIconExtractor.resolveEmbeddedIconEntryBytes(apk)
        assertTrue("Expected RasterBytes resolution", resolved is ApkIconExtractor.ResolvedZipIcon.RasterBytes)
        assertEquals(
            "res/mipmap-xxhdpi-v4/ic_launcher.png",
            (resolved as ApkIconExtractor.ResolvedZipIcon.RasterBytes).entryPath,
        )

        val bmp = ApkIconExtractor.extractIconBitmap(ctx, apk, targetSizePx = 128)
        assertNotNull("Expected embedded icon bitmap to be decoded", bmp)
        assertEquals(128, bmp!!.width)
        assertEquals(128, bmp.height)
        val center = bmp.getPixel(64, 64)
        assertTrue("Expected high-density green icon pixel, got ${Integer.toHexString(center)}", Color.green(center) > 140 && Color.red(center) < 60)

        // Modern aapt2 UTF-8 global string pool + FLAG_OFFSET16 + ENTRY_FLAG_COMPACT resource table
        val compactApk = tmp.newFile("aapt2-compact.apk")
        writeTestApk(
            target = compactApk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml("com.example.compact", iconResId),
            arscBytes = ApkBinaryFixtures.buildCompactUtf8ResourcesArsc(
                packageId = 0x7f,
                typeId = 0x02,
                density = 640,
                entryPath = "res/mipmap-xxxhdpi-v4/ic_launcher.png",
            ),
            extraEntries = mapOf(
                "res/mipmap-xxxhdpi-v4/ic_launcher.png" to createSolidPngBytes(64, 64, Color.rgb(220, 90, 20)),
            ),
        )
        val compactBmp = ApkIconExtractor.extractIconBitmap(ctx, compactApk, targetSizePx = 96)
        assertNotNull("Expected compact UTF-8 aapt2 resource table icon to decode", compactBmp)
        val compactCenter = compactBmp!!.getPixel(48, 48)
        assertTrue(Color.red(compactCenter) > 180 && Color.blue(compactCenter) < 60)
    }

    @Test
    fun extractsAdaptiveIconXmlWithColorBackgroundAndRasterForeground() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val iconResId = 0x7f020000
        val fgResId = 0x7f010000
        val fgPng = createSolidPngBytes(48, 48, Color.rgb(250, 220, 40))
        val adaptiveXml = ApkBinaryFixtures.buildAdaptiveIconAxml(
            bgDataType = 0x1c, // TYPE_INT_COLOR_ARGB8
            bgData = 0xFF1A73E8.toInt(),
            fgDataType = 0x01, // TYPE_REFERENCE
            fgData = fgResId,
        )

        val apk = tmp.newFile("adaptive.apk")
        writeTestApk(
            target = apk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml(
                packageName = "com.example.adaptive",
                iconResId = iconResId,
            ),
            arscBytes = ApkBinaryFixtures.buildMultiTypeResourcesArsc(
                packageId = 0x7f,
                types = listOf(
                    0x01 to listOf(480 to listOf(0 to (0x03 to "res/drawable-xxhdpi-v4/ic_fg.png"))),
                    0x02 to listOf(0xFFFE to listOf(0 to (0x03 to "res/mipmap-anydpi-v26/ic_launcher.xml"))),
                ),
            ),
            extraEntries = mapOf(
                "res/mipmap-anydpi-v26/ic_launcher.xml" to adaptiveXml,
                "res/drawable-xxhdpi-v4/ic_fg.png" to fgPng,
            ),
        )

        val bmp = ApkIconExtractor.extractIconBitmap(ctx, apk, targetSizePx = 128)
        assertNotNull("Expected adaptive icon bitmap to be composited", bmp)
        assertTrue(Color.alpha(bmp!!.getPixel(64, 64)) > 200)
    }

    @Test
    fun returnsNullWhenApkHasNoEmbeddedAppIconOrUsesFrameworkIconOrIsSymlink() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()

        // 1. APK with no android:icon attribute on <application>
        val iconlessApk = tmp.newFile("no-icon.apk")
        writeTestApk(
            target = iconlessApk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml(
                packageName = "com.example.headless",
                iconResId = null,
            ),
            arscBytes = null,
            extraEntries = mapOf(
                // Even if unrelated images exist inside assets/ or res/, they must NOT be used when <application> has no icon.
                "assets/banner.png" to createSolidPngBytes(32, 32, Color.BLUE),
            ),
        )
        assertNull(ApkIconExtractor.extractIconBitmap(ctx, iconlessApk))

        // 2. APK referencing framework @android:drawable/sym_def_app_icon (0x01080093) rather than an embedded icon
        val frameworkIconApk = tmp.newFile("framework-icon.apk")
        writeTestApk(
            target = frameworkIconApk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml(
                packageName = "com.example.fwicon",
                iconResId = 0x01080093,
            ),
            arscBytes = null,
        )
        assertNull(ApkIconExtractor.extractIconBitmap(ctx, frameworkIconApk))

        // 3. Corrupt / non-APK file
        val corruptApk = tmp.newFile("corrupt.apk").apply { writeBytes("not-a-zip".toByteArray()) }
        assertNull(ApkIconExtractor.extractIconBitmap(ctx, corruptApk))

        // 4. Staged stream helper cleans up temp files and respects maxBytes cap
        val validApk = tmp.newFile("staged-src.apk")
        writeTestApk(
            target = validApk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml("com.example.staged", 0x7f020000),
            arscBytes = ApkBinaryFixtures.buildResourcesArsc(
                packageId = 0x7f,
                typeId = 0x02,
                configs = listOf(320 to listOf(0 to (0x03 to "res/mipmap-xhdpi/ic.png"))),
            ),
            extraEntries = mapOf("res/mipmap-xhdpi/ic.png" to createSolidPngBytes(32, 32, Color.MAGENTA)),
        )
        val validBytes = validApk.readBytes()
        val stagedBmp = ApkIconExtractor.extractStagedStreamIconBitmap(
            context = ctx,
            openInput = { ByteArrayInputStream(validBytes) },
            targetSizePx = 96,
        )
        assertNotNull(stagedBmp)
        assertNull(
            "Stream exceeding maxBytes must return null",
            ApkIconExtractor.extractStagedStreamIconBitmap(
                context = ctx,
                openInput = { ByteArrayInputStream(validBytes) },
                maxBytes = 16L,
            ),
        )

        // 5. Symbolic links must be rejected without following
        val symPath = tmp.root.toPath().resolve("sym.apk")
        val linked = runCatching { Files.createSymbolicLink(symPath, validApk.toPath()) }.isSuccess
        if (linked) {
            assertNull(ApkIconExtractor.extractIconBitmap(ctx, symPath.toFile()))
        }

        // 6. Restricted /Android/data/<pkg>/... path must be rejected directly by ApkIconExtractor
        val restrictedDir = File(tmp.root, "Android/data/com.other.app/files").apply { mkdirs() }
        val restrictedApk = File(restrictedDir, "leak.apk").apply { writeBytes(validBytes) }
        assertNull(
            "APK under /Android/data/ must be rejected",
            ApkIconExtractor.extractIconBitmap(ctx, restrictedApk),
        )

        // 7. Spoofed host package name with dummy resources.arsc lacking iconRes must NOT bleed Wayfinder's icon
        val spoofedApk = tmp.newFile("spoof-wayfinder.apk")
        val dummyArsc = ApkBinaryFixtures.buildResourcesArsc(
            packageId = 0x7f,
            typeId = 0x02,
            configs = listOf(320 to listOf(0 to (0x03 to "res/mipmap/other.png"))),
        )
        writeTestApk(
            target = spoofedApk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml(ctx.packageName, com.droid.wayfinder.R.mipmap.ic_launcher),
            arscBytes = dummyArsc,
        )
        assertNull(
            "Spoofed package APK lacking iconRes in its own resources.arsc must not bleed host icon",
            ApkIconExtractor.extractIconBitmap(ctx, spoofedApk),
        )

        // 8. Crafted oversized PNG header (16384x16384 with valid IHDR CRC32) must be rejected before full decode (no OOM)
        val bombPng = createSolidPngBytes(16, 16, Color.BLUE).copyOf().also { bytes ->
            // Patch IHDR width (bytes 16..19) and height (bytes 20..23) big-endian to 16384x16384 and recompute CRC32
            val dim = 16384
            bytes[16] = (dim ushr 24).toByte(); bytes[17] = (dim ushr 16).toByte()
            bytes[18] = (dim ushr 8).toByte(); bytes[19] = dim.toByte()
            bytes[20] = (dim ushr 24).toByte(); bytes[21] = (dim ushr 16).toByte()
            bytes[22] = (dim ushr 8).toByte(); bytes[23] = dim.toByte()
            val crc = java.util.zip.CRC32().apply { update(bytes, 12, 17) }.value.toInt()
            bytes[29] = (crc ushr 24).toByte(); bytes[30] = (crc ushr 16).toByte()
            bytes[31] = (crc ushr 8).toByte(); bytes[32] = crc.toByte()
        }
        val bombApk = tmp.newFile("bomb.apk")
        writeTestApk(
            target = bombApk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml("com.example.bomb", 0x7f020000),
            arscBytes = ApkBinaryFixtures.buildResourcesArsc(
                packageId = 0x7f,
                typeId = 0x02,
                configs = listOf(640 to listOf(0 to (0x03 to "res/mipmap-xxxhdpi/bomb.png"))),
            ),
            extraEntries = mapOf("res/mipmap-xxxhdpi/bomb.png" to bombPng),
        )
        assertNull(
            "Oversized 16384x16384 PNG icon must be rejected without OOM",
            ApkIconExtractor.extractIconBitmap(ctx, bombApk),
        )
    }

    @Test
    fun resolvesAapt2SparseTableAndShortenedResourcePaths() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        // AAPT2 --enable-sparse-encoding sets FLAG_SPARSE (0x01) with 4-byte ResTable_sparseTypeEntry pairs
        // and --shorten-resource-paths stores drawables under r/...
        val sparseArsc = ApkBinaryFixtures.buildSparseResourcesArsc(
            packageId = 0x7f,
            typeId = 0x02,
            entryIdx = 7,
            density = 480,
            entryPath = "r/a.png",
        )
        val cands = ApkIconExtractor.resolveResourceTableIconCandidates(sparseArsc, 0x7f020007)
        assertEquals(listOf("r/a.png"), cands.map { it.path })

        // Verify binary search over multi-entry sorted sparse ResTable_type hits first, middle, last, and misses.
        val multiSparseArsc = ApkBinaryFixtures.buildMultiEntrySparseResourcesArsc(
            packageId = 0x7f,
            typeId = 0x02,
            density = 480,
            entries = listOf(
                2 to "r/first.png",
                19 to "r/mid.png",
                512 to "r/last.png",
            ),
        )
        assertEquals(listOf("r/first.png"), ApkIconExtractor.resolveResourceTableIconCandidates(multiSparseArsc, 0x7f020002).map { it.path })
        assertEquals(listOf("r/mid.png"), ApkIconExtractor.resolveResourceTableIconCandidates(multiSparseArsc, 0x7f020013).map { it.path })
        assertEquals(listOf("r/last.png"), ApkIconExtractor.resolveResourceTableIconCandidates(multiSparseArsc, 0x7f020200).map { it.path })
        assertTrue(ApkIconExtractor.resolveResourceTableIconCandidates(multiSparseArsc, 0x7f020000).isEmpty())
        assertTrue(ApkIconExtractor.resolveResourceTableIconCandidates(multiSparseArsc, 0x7f020010).isEmpty())
        assertTrue(ApkIconExtractor.resolveResourceTableIconCandidates(multiSparseArsc, 0x7f020201).isEmpty())

        val apk = tmp.newFile("sparse-shortened.apk")
        writeTestApk(
            target = apk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml("com.example.sparse", 0x7f020007),
            arscBytes = sparseArsc,
            extraEntries = mapOf("r/a.png" to createSolidPngBytes(48, 48, Color.rgb(10, 220, 90))),
        )
        val bmp = ApkIconExtractor.extractIconBitmap(ctx, apk, targetSizePx = 96)
        assertNotNull("Expected sparse + shortened-path APK icon to extract", bmp)
        val center = bmp!!.getPixel(48, 48)
        assertTrue(Color.green(center) > 180)
        bmp.recycle()
    }

    @Test
    fun tier1XmlGuardFailsClosedOnWrapperBombsNestedUndefinedHostIdsAndTypeNullAliases() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()

        // 1. TYPE_NULL (0x00) and TYPE_ATTRIBUTE (0x02) config overrides must NOT short-circuit TYPE_REFERENCE aliases
        val aliasWithNullArsc = ApkBinaryFixtures.buildResourcesArsc(
            packageId = 0x7f,
            typeId = 0x02,
            configs = listOf(
                160 to listOf(0 to (0x00 toRef 0)), // @null override in mdpi
                240 to listOf(0 to (0x02 toRef 0x01010002)), // ?attr override in hdpi
                480 to listOf(
                    0 to (0x01 toRef 0x7f020001), // alias to entry 1
                    1 to (0x03 to "res/mipmap-xxhdpi/real_icon.png"),
                ),
            ),
        )
        val resolved = ApkIconExtractor.resolveResourceTableIconCandidates(aliasWithNullArsc, 0x7f020000)
        assertEquals(listOf("res/mipmap-xxhdpi/real_icon.png"), resolved.map { it.path })

        // 2. Removable-volume APKs bypass ResourcesProvider and still extract deterministically via Tier 2 ZipFile
        val removableApk = tmp.newFile("removable-usb.apk")
        writeTestApk(
            target = removableApk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml("com.example.usb", 0x7f020000),
            arscBytes = aliasWithNullArsc,
            extraEntries = mapOf("res/mipmap-xxhdpi/real_icon.png" to createSolidPngBytes(48, 48, Color.rgb(220, 40, 160))),
        )
        ApkIconExtractor.isRemovableVolumeOverride = { true }
        try {
            val usbBmp = ApkIconExtractor.extractIconBitmap(ctx, removableApk, targetSizePx = 96)
            assertNotNull("Removable-volume APK should extract via Tier 2 without platform ApkAssets", usbBmp)
            assertTrue(Color.red(usbBmp!!.getPixel(48, 48)) > 180)
            usbBmp.recycle()
        } finally {
            ApkIconExtractor.isRemovableVolumeOverride = null
        }

        // 3. Tier-1 XML validator fails closed on <bitmap> / <layer-list> / nested XML pointing to a 16384x16384 bomb
        val bombPng = createSolidPngBytes(16, 16, Color.RED).copyOf().also { bytes ->
            val dim = 16384
            bytes[16] = (dim ushr 24).toByte(); bytes[17] = (dim ushr 16).toByte()
            bytes[18] = (dim ushr 8).toByte(); bytes[19] = dim.toByte()
            bytes[20] = (dim ushr 24).toByte(); bytes[21] = (dim ushr 16).toByte()
            bytes[22] = (dim ushr 8).toByte(); bytes[23] = dim.toByte()
            val crc = java.util.zip.CRC32().apply { update(bytes, 12, 17) }.value.toInt()
            bytes[29] = (crc ushr 24).toByte(); bytes[30] = (crc ushr 16).toByte()
            bytes[31] = (crc ushr 8).toByte(); bytes[32] = crc.toByte()
        }
        val bitmapWrapperAxml = ApkBinaryFixtures.buildSingleTagRefAxml("bitmap", 0x01010119, "src", 0x7f020001)
        val insetToBitmapAxml = ApkBinaryFixtures.buildSingleTagRefAxml("inset", 0x01010199, "drawable", 0x7f020002)
        val nestedBombArsc = ApkBinaryFixtures.buildResourcesArsc(
            packageId = 0x7f,
            typeId = 0x02,
            configs = listOf(
                0xFFFE to listOf(
                    0 to (0x03 to "res/drawable/outer_inset.xml"),
                    1 to (0x03 to "res/drawable/bomb.png"),
                    2 to (0x03 to "res/drawable/inner_bitmap.xml"),
                ),
            ),
        )
        val nestedBombApk = tmp.newFile("nested-wrapper-bomb.apk")
        writeTestApk(
            target = nestedBombApk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml("com.example.wrapperbomb", 0x7f020000),
            arscBytes = nestedBombArsc,
            extraEntries = mapOf(
                "res/drawable/outer_inset.xml" to insetToBitmapAxml,
                "res/drawable/inner_bitmap.xml" to bitmapWrapperAxml,
                "res/drawable/bomb.png" to bombPng,
            ),
        )
        assertFalse(
            "Nested <inset> -> <bitmap> pointing to oversized 16384x16384 PNG must fail closed",
            ApkIconExtractor.isSafeTier1XmlAsset(nestedBombApk, "res/drawable/outer_inset.xml"),
        )
        assertFalse(
            "Direct <bitmap> pointing to oversized 16384x16384 PNG must fail closed",
            ApkIconExtractor.isSafeTier1XmlAsset(nestedBombApk, "res/drawable/inner_bitmap.xml"),
        )

        // 4. Undefined nested 0x7f... resource ID inside XML fails closed (prevents host resource bleed-through)
        val danglingHostRefAxml = ApkBinaryFixtures.buildSingleTagRefAxml("inset", 0x01010199, "drawable", 0x7f020099)
        val danglingApk = tmp.newFile("dangling-host-ref.apk")
        writeTestApk(
            target = danglingApk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml("com.example.dangling", 0x7f020000),
            arscBytes = ApkBinaryFixtures.buildResourcesArsc(
                packageId = 0x7f,
                typeId = 0x02,
                configs = listOf(0xFFFE to listOf(0 to (0x03 to "res/drawable/dangling.xml"))),
            ),
            extraEntries = mapOf("res/drawable/dangling.xml" to danglingHostRefAxml),
        )
        assertFalse(
            "XML referencing undefined 0x7f... resource ID must fail closed",
            ApkIconExtractor.isSafeTier1XmlAsset(danglingApk, "res/drawable/dangling.xml"),
        )

        // 5. Unknown root tag or malformed XML fails closed; valid <vector> referencing defined <gradient> passes
        val unknownTagAxml = ApkBinaryFixtures.buildSingleTagRefAxml("custom-evil-tag", 0x01010199, "drawable", 0x0106000b)
        val validGradientAxml = ApkBinaryFixtures.buildSingleTagRefAxml("gradient", 0x0101019d, "startColor", 0x0106000b)
        val validVectorAxml = ApkBinaryFixtures.buildSingleTagRefAxml("vector", 0x01010404, "fillColor", 0x7f020001)
        val mixedXmlApk = tmp.newFile("mixed-xml.apk")
        writeTestApk(
            target = mixedXmlApk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml("com.example.vec", 0x7f020000),
            arscBytes = ApkBinaryFixtures.buildResourcesArsc(
                packageId = 0x7f,
                typeId = 0x02,
                configs = listOf(
                    0xFFFE to listOf(
                        0 to (0x03 to "res/drawable/ic_vec.xml"),
                        1 to (0x03 to "res/color/ic_grad.xml"),
                    ),
                ),
            ),
            extraEntries = mapOf(
                "res/drawable/ic_vec.xml" to validVectorAxml,
                "res/color/ic_grad.xml" to validGradientAxml,
                "res/drawable/unknown.xml" to unknownTagAxml,
                "res/drawable/malformed.xml" to byteArrayOf(1, 2, 3, 4),
            ),
        )
        assertTrue(
            "Valid <vector> referencing defined <gradient> XML must pass Tier-1 validation",
            ApkIconExtractor.isSafeTier1XmlAsset(mixedXmlApk, "res/drawable/ic_vec.xml"),
        )
        assertFalse(
            "Unrecognized drawable root tag must fail closed",
            ApkIconExtractor.isSafeTier1XmlAsset(mixedXmlApk, "res/drawable/unknown.xml"),
        )
        assertFalse(
            "Malformed non-AXML entry must fail closed",
            ApkIconExtractor.isSafeTier1XmlAsset(mixedXmlApk, "res/drawable/malformed.xml"),
        )
    }

    @Test
    fun largeArscFallbackAndStrictFailClosedEdgeCases() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val okPng = createSolidPngBytes(32, 32, Color.rgb(40, 160, 220))
        val bombPng = createSolidPngBytes(16, 16, Color.RED).copyOf().also { bytes ->
            val dim = 16384
            bytes[16] = (dim ushr 24).toByte(); bytes[17] = (dim ushr 16).toByte()
            bytes[18] = (dim ushr 8).toByte(); bytes[19] = dim.toByte()
            bytes[20] = (dim ushr 24).toByte(); bytes[21] = (dim ushr 16).toByte()
            bytes[22] = (dim ushr 8).toByte(); bytes[23] = dim.toByte()
            val crc = java.util.zip.CRC32().apply { update(bytes, 12, 17) }.value.toInt()
            bytes[29] = (crc ushr 24).toByte(); bytes[30] = (crc ushr 16).toByte()
            bytes[31] = (crc ushr 8).toByte(); bytes[32] = crc.toByte()
        }

        // 1. Large resources.arsc (> maxArscBytes) uses isolatedRes fallbackResolver for non-host APKs,
        //    still failing closed when fallbackResolver is null, rejects host bleed-through, or hits a bomb.
        val outerAdaptive = ApkBinaryFixtures.buildSingleTagRefAxml("adaptive-icon", 0x01010199, "drawable", 0x7f020001)
        val innerVector = ApkBinaryFixtures.buildSingleTagRefAxml("vector", 0x01010404, "fillColor", 0x0106000b)
        val largeArscApk = tmp.newFile("large-arsc.apk")
        writeTestApk(
            target = largeArscApk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml("com.android.settings", 0x7f020000),
            arscBytes = ApkBinaryFixtures.buildResourcesArsc(
                packageId = 0x7f,
                typeId = 0x02,
                configs = listOf(0xFFFE to listOf(0 to (0x03 to "res/mipmap/ic.xml"))),
            ),
            extraEntries = mapOf(
                "res/mipmap/ic.xml" to outerAdaptive,
                "res/drawable/fg_vec.xml" to innerVector,
                "res/drawable/bomb.png" to bombPng,
                "res/drawable/empty.xml" to ByteArray(0),
            ),
        )
        // Force resources.arsc (> 64 bytes) to exceed maxArscBytes = 64
        assertFalse(
            "Without fallbackResolver, oversized resources.arsc must fail closed",
            ApkIconExtractor.isSafeTier1XmlAsset(largeArscApk, "res/mipmap/ic.xml", fallbackResolver = null, maxArscBytes = 64),
        )
        assertTrue(
            "With fallbackResolver mapping ref to safe <vector>, oversized resources.arsc should validate",
            ApkIconExtractor.isSafeTier1XmlAsset(
                file = largeArscApk,
                xmlPath = "res/mipmap/ic.xml",
                fallbackResolver = ApkIconExtractor.Tier1RefResolver { resId, _ ->
                    if (resId == 0x7f020001) ApkIconExtractor.Tier1RefLookupResult.Valid(listOf("res/drawable/fg_vec.xml"))
                    else ApkIconExtractor.Tier1RefLookupResult.Invalid
                },
                maxArscBytes = 64,
            ),
        )
        assertFalse(
            "With fallbackResolver mapping ref to 16384x16384 bomb PNG, oversized resources.arsc must fail closed",
            ApkIconExtractor.isSafeTier1XmlAsset(
                file = largeArscApk,
                xmlPath = "res/mipmap/ic.xml",
                fallbackResolver = ApkIconExtractor.Tier1RefResolver { resId, _ ->
                    if (resId == 0x7f020001) ApkIconExtractor.Tier1RefLookupResult.Valid(listOf("res/drawable/bomb.png"))
                    else ApkIconExtractor.Tier1RefLookupResult.Invalid
                },
                maxArscBytes = 64,
            ),
        )
        assertFalse(
            "Explicit 0-byte XML entry must fail closed cleanly",
            ApkIconExtractor.isSafeTier1XmlAsset(largeArscApk, "res/drawable/empty.xml"),
        )

        // Direct isolatedRes resolver check: host package IDs must be rejected while framework IDs pass
        val hostGuardResolver = ApkIconExtractor.buildIsolatedResourcesRefResolver(
            isolatedRes = ctx.resources,
            expectedPkg = "com.android.settings",
            hostPackageName = ctx.packageName,
        )
        assertEquals(
            "Host-package resource ID must fail closed in isolatedRes resolver",
            ApkIconExtractor.Tier1RefLookupResult.Invalid,
            hostGuardResolver.resolve(com.droid.wayfinder.R.mipmap.ic_launcher, false),
        )
        assertTrue(
            "Android framework resource ID should be accepted by isolatedRes resolver",
            hostGuardResolver.resolve(android.R.color.white, false) is ApkIconExtractor.Tier1RefLookupResult.Valid,
        )

        // 2a. Trailing unparsed bytes inside AXML totalSize must fail closed (not return partial inspection)
        val truncatedVector = innerVector.copyOf(innerVector.size + 4).also { buf ->
            val newSize = buf.size
            buf[4] = (newSize and 0xFF).toByte()
            buf[5] = ((newSize ushr 8) and 0xFF).toByte()
            buf[6] = ((newSize ushr 16) and 0xFF).toByte()
            buf[7] = ((newSize ushr 24) and 0xFF).toByte()
        }
        val trailingApk = tmp.newFile("trailing-axml.apk")
        writeTestApk(
            target = trailingApk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml("com.example.trailing", 0x7f020000),
            arscBytes = ApkBinaryFixtures.buildResourcesArsc(
                packageId = 0x7f,
                typeId = 0x02,
                configs = listOf(0xFFFE to listOf(0 to (0x03 to "res/drawable/trailing.xml"))),
            ),
            extraEntries = mapOf("res/drawable/trailing.xml" to truncatedVector),
        )
        assertFalse(
            "AXML with trailing unparsed bytes inside totalSize must fail closed",
            ApkIconExtractor.isSafeTier1XmlAsset(trailingApk, "res/drawable/trailing.xml"),
        )

        // 2b. ARSC alias chain exceeding remainingDepth alongside a valid directMatch must fail closed
        val deepAliasWithDirectArsc = ApkBinaryFixtures.buildResourcesArsc(
            packageId = 0x7f,
            typeId = 0x02,
            configs = listOf(
                160 to listOf(1 to (0x03 to "res/drawable/ok.png")), // valid directMatch in mdpi
                480 to listOf(
                    0 to (0x03 to "res/drawable/wrapper.xml"),
                    1 to (0x01 toRef 0x7f020002),
                    2 to (0x01 toRef 0x7f020003),
                    3 to (0x01 toRef 0x7f020004),
                    4 to (0x01 toRef 0x7f020005),
                    5 to (0x01 toRef 0x7f020006), // exceeds remainingDepth = 4
                    6 to (0x03 to "res/drawable/bomb.png"),
                ),
            ),
        )
        val deepAliasApk = tmp.newFile("deep-alias-with-direct.apk")
        writeTestApk(
            target = deepAliasApk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml("com.example.deepalias", 0x7f020000),
            arscBytes = deepAliasWithDirectArsc,
            extraEntries = mapOf(
                "res/drawable/wrapper.xml" to ApkBinaryFixtures.buildSingleTagRefAxml("inset", 0x01010199, "drawable", 0x7f020001),
                "res/drawable/ok.png" to okPng,
                "res/drawable/bomb.png" to bombPng,
            ),
        )
        assertFalse(
            "Truncated ARSC alias traversal must fail closed even when a directMatch was already collected",
            ApkIconExtractor.isSafeTier1XmlAsset(deepAliasApk, "res/drawable/wrapper.xml"),
        )

        // 2c. DATA_TYPE_DYNAMIC_REFERENCE (0x07) in resources.arsc must be followed as an alias consistently
        val dynRefArsc = ApkBinaryFixtures.buildResourcesArsc(
            packageId = 0x7f,
            typeId = 0x02,
            configs = listOf(
                480 to listOf(
                    0 to (0x03 to "res/drawable/wrapper.xml"),
                    1 to (0x07 toRef 0x7f020002), // DATA_TYPE_DYNAMIC_REFERENCE -> bomb
                    2 to (0x03 to "res/drawable/bomb.png"),
                ),
            ),
        )
        assertEquals(
            listOf("res/drawable/bomb.png"),
            ApkIconExtractor.resolveResourceTableIconCandidates(dynRefArsc, 0x7f020001).map { it.path },
        )
        val dynRefApk = tmp.newFile("dyn-ref-bomb.apk")
        writeTestApk(
            target = dynRefApk,
            manifestAxml = ApkBinaryFixtures.buildManifestAxml("com.example.dynref", 0x7f020000),
            arscBytes = dynRefArsc,
            extraEntries = mapOf(
                "res/drawable/wrapper.xml" to ApkBinaryFixtures.buildSingleTagRefAxml("inset", 0x01010199, "drawable", 0x7f020001),
                "res/drawable/bomb.png" to bombPng,
            ),
        )
        assertFalse(
            "DATA_TYPE_DYNAMIC_REFERENCE (0x07) alias to oversized PNG must be followed and rejected",
            ApkIconExtractor.isSafeTier1XmlAsset(dynRefApk, "res/drawable/wrapper.xml"),
        )
    }

    @Test
    fun fuzzBinaryAxmlAndArscIconParsersAgainstMalformedAndCyclicInputs() {
        val rng = Random(20261222L)

        // Cyclic TYPE_REFERENCE alias loop (0x7f020000 -> 0x7f020001 -> 0x7f020000) must terminate safely.
        val cyclicArsc = ApkBinaryFixtures.buildResourcesArsc(
            packageId = 0x7f,
            typeId = 0x02,
            configs = listOf(
                320 to listOf(
                    0 to (0x01 toRef 0x7f020001),
                    1 to (0x01 toRef 0x7f020000),
                ),
            ),
        )
        assertTrue(ApkIconExtractor.resolveResourceTableIconCandidates(cyclicArsc, 0x7f020000).isEmpty())

        // Random & mutated AXML / ARSC / ZIP inputs must never throw uncaught exceptions or hang.
        val seedAxml = ApkBinaryFixtures.buildManifestAxml("com.example.fuzz", 0x7f020000)
        val seedArsc = ApkBinaryFixtures.buildResourcesArsc(
            packageId = 0x7f,
            typeId = 0x02,
            configs = listOf(480 to listOf(0 to (0x03 to "res/mipmap/ic.png"))),
        )

        repeat(400) { iter ->
            val mutatedAxml = if (iter % 2 == 0) {
                seedAxml.copyOf().also { buf ->
                    repeat(rng.nextInt(1, 8)) {
                        buf[rng.nextInt(buf.size)] = rng.nextInt(256).toByte()
                    }
                }
            } else {
                ByteArray(rng.nextInt(0, 512)).also { rng.nextBytes(it) }
            }
            ApkIconExtractor.parseManifestIconRef(mutatedAxml)

            val mutatedArsc = if (iter % 2 == 0) {
                seedArsc.copyOf().also { buf ->
                    repeat(rng.nextInt(1, 10)) {
                        buf[rng.nextInt(buf.size)] = rng.nextInt(256).toByte()
                    }
                }
            } else {
                ByteArray(rng.nextInt(0, 512)).also { rng.nextBytes(it) }
            }
            ApkIconExtractor.resolveResourceTableIconCandidates(mutatedArsc, 0x7f020000)
        }
    }

    companion object {
        fun createSolidPngBytes(width: Int, height: Int, color: Int): ByteArray {
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(color)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            return out.toByteArray()
        }

        fun writeTestApk(
            target: File,
            manifestAxml: ByteArray,
            arscBytes: ByteArray?,
            extraEntries: Map<String, ByteArray> = emptyMap(),
        ) {
            ZipOutputStream(target.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(manifestAxml)
                zos.closeEntry()
                if (arscBytes != null) {
                    zos.putNextEntry(ZipEntry("resources.arsc"))
                    zos.write(arscBytes)
                    zos.closeEntry()
                }
                for ((name, data) in extraEntries) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(data)
                    zos.closeEntry()
                }
            }
        }

        private infix fun Int.toRef(refId: Int): Pair<Int, Any> = this to refId
    }
}

/** Minimal little-endian AXML & `resources.arsc` builders for deterministic APK icon tests. */
internal object ApkBinaryFixtures {
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_TABLE_TYPE = 0x0002
    private const val RES_XML_TYPE = 0x0003
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val RES_XML_RESOURCE_MAP_TYPE = 0x0180
    private const val RES_TABLE_PACKAGE_TYPE = 0x0200
    private const val RES_TABLE_TYPE_TYPE = 0x0201
    private const val RES_TABLE_TYPE_SPEC_TYPE = 0x0202
    private const val UTF8_FLAG = 0x0100

    private const val ATTR_ANDROID_ICON = 0x01010002
    private const val ATTR_ANDROID_DRAWABLE = 0x01010199

    fun buildManifestAxml(packageName: String, iconResId: Int?): ByteArray {
        // String pool indices:
        // 0: "icon" (mapped to 0x01010002 in resource map!)
        // 1: "android"
        // 2: "http://schemas.android.com/apk/res/android"
        // 3: "manifest"
        // 4: "package"
        // 5: packageName
        // 6: "application"
        val strings = listOf(
            "icon",
            "android",
            "http://schemas.android.com/apk/res/android",
            "manifest",
            "package",
            packageName,
            "application",
        )
        val poolChunk = buildUtf16StringPool(strings)
        val resMapChunk = buildResourceMapChunk(intArrayOf(ATTR_ANDROID_ICON))
        val manifestElem = buildStartElementChunk(
            nameIdx = 3,
            attrs = listOf(
                XmlAttr(ns = -1, name = 4, rawValue = 5, dataType = 0x03, data = 5),
            ),
        )
        val appAttrs = if (iconResId != null) {
            listOf(XmlAttr(ns = 2, name = 0, rawValue = -1, dataType = 0x01, data = iconResId))
        } else {
            emptyList()
        }
        val appElem = buildStartElementChunk(nameIdx = 6, attrs = appAttrs)

        val totalSize = 8 + poolChunk.size + resMapChunk.size + manifestElem.size + appElem.size
        return ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_XML_TYPE.toShort())
            putShort(8)
            putInt(totalSize)
            put(poolChunk)
            put(resMapChunk)
            put(manifestElem)
            put(appElem)
        }.array()
    }

    fun buildSingleTagRefAxml(
        rootTag: String,
        attrResId: Int,
        attrName: String,
        refResId: Int,
    ): ByteArray {
        val strings = listOf(
            attrName,
            "http://schemas.android.com/apk/res/android",
            rootTag,
        )
        val poolChunk = buildUtf16StringPool(strings)
        val resMapChunk = buildResourceMapChunk(intArrayOf(attrResId))
        val rootElem = buildStartElementChunk(
            nameIdx = 2,
            attrs = listOf(XmlAttr(ns = 1, name = 0, rawValue = -1, dataType = 0x01, data = refResId)),
        )
        val totalSize = 8 + poolChunk.size + resMapChunk.size + rootElem.size
        return ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_XML_TYPE.toShort())
            putShort(8)
            putInt(totalSize)
            put(poolChunk)
            put(resMapChunk)
            put(rootElem)
        }.array()
    }

    fun buildAdaptiveIconAxml(
        bgDataType: Int,
        bgData: Int,
        fgDataType: Int,
        fgData: Int,
    ): ByteArray {
        val strings = listOf(
            "drawable",
            "http://schemas.android.com/apk/res/android",
            "adaptive-icon",
            "background",
            "foreground",
        )
        val poolChunk = buildUtf16StringPool(strings)
        val resMapChunk = buildResourceMapChunk(intArrayOf(ATTR_ANDROID_DRAWABLE))
        val rootElem = buildStartElementChunk(nameIdx = 2, attrs = emptyList())
        val bgElem = buildStartElementChunk(
            nameIdx = 3,
            attrs = listOf(XmlAttr(ns = 1, name = 0, rawValue = -1, dataType = bgDataType, data = bgData)),
        )
        val fgElem = buildStartElementChunk(
            nameIdx = 4,
            attrs = listOf(XmlAttr(ns = 1, name = 0, rawValue = -1, dataType = fgDataType, data = fgData)),
        )
        val totalSize = 8 + poolChunk.size + resMapChunk.size + rootElem.size + bgElem.size + fgElem.size
        return ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_XML_TYPE.toShort())
            putShort(8)
            putInt(totalSize)
            put(poolChunk)
            put(resMapChunk)
            put(rootElem)
            put(bgElem)
            put(fgElem)
        }.array()
    }

    /**
     * Builds a valid `resources.arsc` with one package and one or more `(typeId, configs)` entries.
     * Each entry value is `(entryIndex to (dataType to StringOrIntValue))`.
     */
    fun buildResourcesArsc(
        packageId: Int,
        typeId: Int,
        configs: List<Pair<Int, List<Pair<Int, Pair<Int, Any>>>>>,
    ): ByteArray = buildMultiTypeResourcesArsc(packageId, listOf(typeId to configs))

    fun buildMultiTypeResourcesArsc(
        packageId: Int,
        types: List<Pair<Int, List<Pair<Int, List<Pair<Int, Pair<Int, Any>>>>>>>,
    ): ByteArray {
        val globalStrings = ArrayList<String>()
        for ((_, configs) in types) {
            for ((_, entries) in configs) {
                for ((_, typed) in entries) {
                    val v = typed.second
                    if (v is String && v !in globalStrings) globalStrings += v
                }
            }
        }
        val globalPool = buildUtf16StringPool(globalStrings.ifEmpty { listOf("") })
        val typePool = buildUtf16StringPool(listOf("drawable", "mipmap"))
        val keyPool = buildUtf16StringPool(listOf("ic_launcher"))

        val typeChunks = ArrayList<ByteArray>()
        for ((typeId, configs) in types) {
            val maxEntryIdx = configs.flatMap { it.second }.maxOfOrNull { it.first } ?: -1
            typeChunks += buildTypeSpecChunk(typeId, maxEntryIdx + 1)
            for ((density, entries) in configs) {
                typeChunks += buildTypeChunk(typeId, density, entries, globalStrings)
            }
        }

        val pkgHeaderSize = 288
        val typeStringsOffset = pkgHeaderSize
        val keyStringsOffset = typeStringsOffset + typePool.size
        val pkgSize = pkgHeaderSize + typePool.size + keyPool.size + typeChunks.sumOf { it.size }
        val pkgChunk = ByteBuffer.allocate(pkgSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_TABLE_PACKAGE_TYPE.toShort())
            putShort(pkgHeaderSize.toShort())
            putInt(pkgSize)
            putInt(packageId)
            // 128 UTF-16 chars (256 bytes) package name
            val nameBytes = ByteArray(256)
            put(nameBytes)
            putInt(typeStringsOffset)
            putInt(0) // lastPublicType
            putInt(keyStringsOffset)
            putInt(0) // lastPublicKey
            putInt(0) // typeIdOffset
            put(typePool)
            put(keyPool)
            typeChunks.forEach { put(it) }
        }.array()

        val totalSize = 12 + globalPool.size + pkgChunk.size
        return ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_TABLE_TYPE.toShort())
            putShort(12)
            putInt(totalSize)
            putInt(1) // packageCount
            put(globalPool)
            put(pkgChunk)
        }.array()
    }

    private fun buildTypeSpecChunk(typeId: Int, entryCount: Int): ByteArray {
        val safeCount = entryCount.coerceAtLeast(0)
        val size = 16 + safeCount * 4
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_TABLE_TYPE_SPEC_TYPE.toShort())
            putShort(16)
            putInt(size)
            put(typeId.toByte())
            put(0)
            putShort(0)
            putInt(safeCount)
            repeat(safeCount) { putInt(0) }
        }.array()
    }

    private fun buildTypeChunk(
        typeId: Int,
        density: Int,
        entries: List<Pair<Int, Pair<Int, Any>>>,
        globalStrings: List<String>,
    ): ByteArray {
        val maxIdx = entries.maxOfOrNull { it.first } ?: -1
        val entryCount = maxIdx + 1
        val configSize = 36
        val headerSize = 20 + configSize // 56
        val offsetsTableSize = entryCount * 4
        val entriesStart = headerSize + offsetsTableSize

        val byIdx = entries.toMap()
        val offsets = IntArray(entryCount) { -1 }
        val entriesOut = ByteArrayOutputStream()
        for (i in 0 until entryCount) {
            val spec = byIdx[i] ?: continue
            offsets[i] = entriesOut.size()
            val (dataType, rawVal) = spec
            val dataInt = when (rawVal) {
                is String -> globalStrings.indexOf(rawVal)
                is Int -> rawVal
                else -> 0
            }
            val eb = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
                // ResTable_entry (8 bytes)
                putShort(8)
                putShort(0) // flags
                putInt(0) // key index
                // Res_value (8 bytes)
                putShort(8)
                put(0)
                put(dataType.toByte())
                putInt(dataInt)
            }.array()
            entriesOut.write(eb)
        }
        val entryBytes = entriesOut.toByteArray()
        val chunkSize = entriesStart + entryBytes.size
        return ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_TABLE_TYPE_TYPE.toShort())
            putShort(headerSize.toShort())
            putInt(chunkSize)
            put(typeId.toByte())
            put(0) // flags
            putShort(0) // reserved
            putInt(entryCount)
            putInt(entriesStart)
            // ResTable_config (36 bytes): size at +0, density at +14
            val cfgStart = position()
            putInt(configSize)
            position(cfgStart + 14)
            putShort(density.toShort())
            position(cfgStart + configSize)
            offsets.forEach { putInt(it) }
            put(entryBytes)
        }.array()
    }

    private data class XmlAttr(
        val ns: Int,
        val name: Int,
        val rawValue: Int,
        val dataType: Int,
        val data: Int,
    )

    private fun buildResourceMapChunk(ids: IntArray): ByteArray {
        val size = 8 + ids.size * 4
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_XML_RESOURCE_MAP_TYPE.toShort())
            putShort(8)
            putInt(size)
            ids.forEach { putInt(it) }
        }.array()
    }

    private fun buildStartElementChunk(nameIdx: Int, attrs: List<XmlAttr>): ByteArray {
        val headerSize = 16
        val extSize = 20 + attrs.size * 20
        val totalSize = headerSize + extSize
        return ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_XML_START_ELEMENT_TYPE.toShort())
            putShort(headerSize.toShort())
            putInt(totalSize)
            putInt(1) // lineNumber
            putInt(-1) // comment
            putInt(-1) // ns
            putInt(nameIdx) // name
            putShort(20) // attributeStart
            putShort(20) // attributeSize
            putShort(attrs.size.toShort()) // attributeCount
            putShort(0) // idIndex
            putShort(0) // classIndex
            putShort(0) // styleIndex
            for (a in attrs) {
                putInt(a.ns)
                putInt(a.name)
                putInt(a.rawValue)
                putShort(8) // typedValue.size
                put(0) // res0
                put(a.dataType.toByte())
                putInt(a.data)
            }
        }.array()
    }

    fun buildSparseResourcesArsc(
        packageId: Int,
        typeId: Int,
        entryIdx: Int,
        density: Int,
        entryPath: String,
    ): ByteArray = buildMultiEntrySparseResourcesArsc(
        packageId = packageId,
        typeId = typeId,
        density = density,
        entries = listOf(entryIdx to entryPath),
    )

    fun buildMultiEntrySparseResourcesArsc(
        packageId: Int,
        typeId: Int,
        density: Int,
        entries: List<Pair<Int, String>>,
    ): ByteArray {
        val sorted = entries.sortedBy { it.first }
        val globalPool = buildUtf8StringPool(sorted.map { it.second })
        val typePool = buildUtf8StringPool(listOf("drawable", "mipmap"))
        val keyPool = buildUtf8StringPool(listOf("ic_launcher"))
        val maxIdx = sorted.maxOfOrNull { it.first } ?: 0
        val typeSpec = buildTypeSpecChunk(typeId, entryCount = maxIdx + 1)

        val configSize = 36
        val headerSize = 20 + configSize
        // FLAG_SPARSE (0x01): N ResTable_sparseTypeEntry pairs (uint16 idx, uint16 offset/4) = N * 4 bytes
        val entriesStart = headerSize + sorted.size * 4
        val entriesBuf = ByteArrayOutputStream()
        val offsetsDiv4 = IntArray(sorted.size)
        for (i in sorted.indices) {
            offsetsDiv4[i] = entriesBuf.size() / 4
            val entryBytes = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(8) // ResTable_entry.size
                putShort(0) // flags
                putInt(0) // key
                putShort(8) // Res_value.size
                put(0) // res0
                put(0x03) // DATA_TYPE_STRING
                putInt(i) // globalPool[i]
            }.array()
            entriesBuf.write(entryBytes)
        }
        val allEntryBytes = entriesBuf.toByteArray()
        val typeChunkSize = entriesStart + allEntryBytes.size
        val typeChunk = ByteBuffer.allocate(typeChunkSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_TABLE_TYPE_TYPE.toShort())
            putShort(headerSize.toShort())
            putInt(typeChunkSize)
            put(typeId.toByte())
            put(0x01) // TYPE_FLAG_SPARSE only (no FLAG_OFFSET16), matching AAPT2 --enable-sparse-encoding
            putShort(0)
            putInt(sorted.size) // sparse entry count
            putInt(entriesStart)
            val cfgStart = position()
            putInt(configSize)
            position(cfgStart + 14)
            putShort(density.toShort())
            position(cfgStart + configSize)
            for (i in sorted.indices) {
                putShort(sorted[i].first.toShort()) // sparse idx
                putShort(offsetsDiv4[i].toShort()) // offset / 4
            }
            put(allEntryBytes)
        }.array()

        val pkgHeaderSize = 288
        val pkgSize = pkgHeaderSize + typePool.size + keyPool.size + typeSpec.size + typeChunk.size
        val pkgChunk = ByteBuffer.allocate(pkgSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_TABLE_PACKAGE_TYPE.toShort())
            putShort(pkgHeaderSize.toShort())
            putInt(pkgSize)
            putInt(packageId)
            put(ByteArray(256))
            putInt(pkgHeaderSize)
            putInt(0)
            putInt(pkgHeaderSize + typePool.size)
            putInt(0)
            putInt(0)
            put(typePool)
            put(keyPool)
            put(typeSpec)
            put(typeChunk)
        }.array()

        val totalSize = 12 + globalPool.size + pkgChunk.size
        return ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_TABLE_TYPE.toShort())
            putShort(12)
            putInt(totalSize)
            putInt(1)
            put(globalPool)
            put(pkgChunk)
        }.array()
    }

    fun buildCompactUtf8ResourcesArsc(
        packageId: Int,
        typeId: Int,
        density: Int,
        entryPath: String,
    ): ByteArray {
        val globalPool = buildUtf8StringPool(listOf(entryPath))
        val typePool = buildUtf8StringPool(listOf("drawable", "mipmap"))
        val keyPool = buildUtf8StringPool(listOf("ic_launcher"))
        val typeSpec = buildTypeSpecChunk(typeId, entryCount = 1)

        val configSize = 36
        val headerSize = 20 + configSize
        // FLAG_OFFSET16 (0x02): 1 uint16 offset (2 bytes) padded to 4-byte boundary -> entriesStart = headerSize + 4
        val entriesStart = headerSize + 4
        // ENTRY_FLAG_COMPACT (0x0008) | (DATA_TYPE_STRING (0x03) << 8) = 0x0308
        val compactEntry = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(0) // key index
            putShort(0x0308.toShort())
            putInt(0) // string index 0 in globalPool
        }.array()
        val typeChunkSize = entriesStart + compactEntry.size
        val typeChunk = ByteBuffer.allocate(typeChunkSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_TABLE_TYPE_TYPE.toShort())
            putShort(headerSize.toShort())
            putInt(typeChunkSize)
            put(typeId.toByte())
            put(0x02) // TYPE_FLAG_OFFSET16
            putShort(0)
            putInt(1) // entryCount
            putInt(entriesStart)
            val cfgStart = position()
            putInt(configSize)
            position(cfgStart + 14)
            putShort(density.toShort())
            position(cfgStart + configSize)
            putShort(0) // uint16 offset (0 * 4 = 0)
            putShort(0) // alignment padding
            put(compactEntry)
        }.array()

        val pkgHeaderSize = 288
        val pkgSize = pkgHeaderSize + typePool.size + keyPool.size + typeSpec.size + typeChunk.size
        val pkgChunk = ByteBuffer.allocate(pkgSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_TABLE_PACKAGE_TYPE.toShort())
            putShort(pkgHeaderSize.toShort())
            putInt(pkgSize)
            putInt(packageId)
            put(ByteArray(256))
            putInt(pkgHeaderSize)
            putInt(0)
            putInt(pkgHeaderSize + typePool.size)
            putInt(0)
            putInt(0)
            put(typePool)
            put(keyPool)
            put(typeSpec)
            put(typeChunk)
        }.array()

        val totalSize = 12 + globalPool.size + pkgChunk.size
        return ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_TABLE_TYPE.toShort())
            putShort(12)
            putInt(totalSize)
            putInt(1)
            put(globalPool)
            put(pkgChunk)
        }.array()
    }

    private fun buildUtf8StringPool(strings: List<String>): ByteArray {
        val headerSize = 28
        val offsetsSize = strings.size * 4
        val stringsStart = headerSize + offsetsSize
        val dataOut = ByteArrayOutputStream()
        val offsets = IntArray(strings.size)
        for (i in strings.indices) {
            offsets[i] = dataOut.size()
            val s = strings[i]
            val u8 = s.toByteArray(StandardCharsets.UTF_8)
            dataOut.write(s.length and 0x7F)
            dataOut.write(u8.size and 0x7F)
            dataOut.write(u8)
            dataOut.write(0)
        }
        while (dataOut.size() % 4 != 0) dataOut.write(0)
        val stringBytes = dataOut.toByteArray()
        val totalSize = stringsStart + stringBytes.size
        return ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_STRING_POOL_TYPE.toShort())
            putShort(headerSize.toShort())
            putInt(totalSize)
            putInt(strings.size)
            putInt(0)
            putInt(UTF8_FLAG)
            putInt(stringsStart)
            putInt(0)
            offsets.forEach { putInt(it) }
            put(stringBytes)
        }.array()
    }

    private fun buildUtf16StringPool(strings: List<String>): ByteArray {
        val headerSize = 28
        val offsetsSize = strings.size * 4
        val stringsStart = headerSize + offsetsSize
        val dataOut = ByteArrayOutputStream()
        val offsets = IntArray(strings.size)
        for (i in strings.indices) {
            offsets[i] = dataOut.size()
            val s = strings[i]
            val u16 = s.toByteArray(StandardCharsets.UTF_16LE)
            val lenBuf = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(s.length.toShort()).array()
            dataOut.write(lenBuf)
            dataOut.write(u16)
            dataOut.write(byteArrayOf(0, 0)) // null terminator
        }
        while (dataOut.size() % 4 != 0) dataOut.write(0)
        val stringBytes = dataOut.toByteArray()
        val totalSize = stringsStart + stringBytes.size
        return ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(RES_STRING_POOL_TYPE.toShort())
            putShort(headerSize.toShort())
            putInt(totalSize)
            putInt(strings.size) // stringCount
            putInt(0) // styleCount
            putInt(0) // flags (UTF-16)
            putInt(stringsStart)
            putInt(0) // stylesStart
            offsets.forEach { putInt(it) }
            put(stringBytes)
        }.array()
    }
}
