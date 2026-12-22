// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.data.ColorTag
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.ImageInspector
import com.droid.wayfinder.ui.Dialog
import com.droid.wayfinder.ui.PreviewPane
import com.droid.wayfinder.ui.TOOLTIP_TEST_TAG
import com.droid.wayfinder.ui.theme.WayfinderTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class PreviewPaneUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var h: VmHarness? = null

    @After
    fun tearDown() {
        h?.close()
    }

    private fun idle(harness: VmHarness) {
        rule.waitForIdle()
        harness.settle()
        rule.waitForIdle()
    }

    @Test
    fun removesModeUpdatesColorTagsLayoutAndMovesBottomActionIconButtons() {
        val harness = VmHarness().also { h = it }
        val file = harness.file("preview_clean/doc.txt", "hello preview")
        harness.navigate(file.parentFile!!.path)
        harness.select("preview_clean/doc.txt")

        rule.setContent {
            val s by harness.vm.state.collectAsState()
            WayfinderTheme(false) {
                PreviewPane(harness.vm, s, Modifier.size(width = 300.dp, height = 760.dp))
            }
        }
        idle(harness)

        // 1. POSIX "Mode" row is removed from PreviewPane.
        assertEquals(0, rule.onAllNodesWithText("Mode").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithText("uid ", substring = true).fetchSemanticsNodes().size)

        // 2. "Color tags" heading replaces "Tags" and splits 4 colors on row 1 + 3 colors on row 2.
        rule.onNodeWithText("Color tags").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithText("Tags").fetchSemanticsNodes().size)

        val row1 = listOf(ColorTag.Urgent, ColorTag.Review, ColorTag.WIP, ColorTag.Approved)
        val row2 = listOf(ColorTag.Spec, ColorTag.Build, ColorTag.Archive)
        val row1Bounds = row1.map { rule.onNodeWithContentDescription("Tag ${it.label}").fetchSemanticsNode().boundsInRoot }
        val row2Bounds = row2.map { rule.onNodeWithContentDescription("Tag ${it.label}").fetchSemanticsNode().boundsInRoot }

        for (i in 1 until row1Bounds.size) {
            assertEquals("Row 1 tag ${row1[i].label} should align vertically with row 1", row1Bounds[0].top, row1Bounds[i].top, 1f)
            assertTrue("Row 1 tags should progress left-to-right", row1Bounds[i].left > row1Bounds[i - 1].left)
        }
        assertTrue("Row 2 must sit below Row 1", row2Bounds[0].top > row1Bounds[0].bottom - 1f)
        for (i in 1 until row2Bounds.size) {
            assertEquals("Row 2 tag ${row2[i].label} should align vertically with row 2", row2Bounds[0].top, row2Bounds[i].top, 1f)
            assertTrue("Row 2 tags should progress left-to-right", row2Bounds[i].left > row2Bounds[i - 1].left)
        }
        for (i in row2Bounds.indices) {
            assertEquals("Row 2 column $i should align under Row 1 column $i", row1Bounds[i].left, row2Bounds[i].left, 1f)
        }

        // Every unselected color swatch renders at full tag intensity (matching ColorTag.argb, not 25% alpha).
        val contentView = rule.activity.findViewById<android.view.View>(android.R.id.content)
        val rendered = Bitmap.createBitmap(
            contentView.width.coerceAtLeast(1),
            contentView.height.coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        contentView.draw(Canvas(rendered))
        try {
            val allTagBounds = (row1.zip(row1Bounds)) + (row2.zip(row2Bounds))
            for ((tag, bounds) in allTagBounds) {
                val centerPixel = rendered.getPixel(
                    bounds.center.x.roundToInt().coerceIn(0, rendered.width - 1),
                    bounds.center.y.roundToInt().coerceIn(0, rendered.height - 1),
                )
                val centerColor = Color(centerPixel)
                val expected = Color(tag.argb)
                assertTrue(
                    "Expected unselected ${tag.label} dot center ($centerColor) to match full tag color ($expected)",
                    abs(centerColor.red - expected.red) < 0.04f &&
                        abs(centerColor.green - expected.green) < 0.04f &&
                        abs(centerColor.blue - expected.blue) < 0.04f,
                )
            }
        } finally {
            rendered.recycle()
        }

        // Clicking a color tag toggles selection and displays the tag name below.
        rule.onNodeWithContentDescription("Tag Urgent").assertIsNotSelected().performClick()
        idle(harness)
        rule.onNodeWithContentDescription("Tag Urgent").assertIsSelected()
        assertEquals(setOf(ColorTag.Urgent), harness.s.marks.tagsOf(file.path))
        rule.onNodeWithText("Urgent").assertIsDisplayed()

        // 3. Bottom action row has Open, Pin, Star, Rename, Properties icon buttons; no Open/Share/Pin/Rename text buttons.
        assertEquals(0, rule.onAllNodesWithText("Open").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithText("Share").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithText("Pin").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithText("Unpin").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithText("Rename").fetchSemanticsNodes().size)

        val openNode = rule.onNodeWithContentDescription("Open")
        val pinNode = rule.onNodeWithContentDescription("Pin to sidebar")
        val starNode = rule.onNodeWithContentDescription("Add to Starred")
        val renameNode = rule.onNodeWithContentDescription("Rename")
        val propsNode = rule.onNodeWithContentDescription("Properties")

        for (node in listOf(openNode, pinNode, starNode, renameNode, propsNode)) {
            node.assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        }
        val openBounds = openNode.fetchSemanticsNode().boundsInRoot
        val pinBounds = pinNode.fetchSemanticsNode().boundsInRoot
        val starBounds = starNode.fetchSemanticsNode().boundsInRoot
        val renameBounds = renameNode.fetchSemanticsNode().boundsInRoot
        val propsBounds = propsNode.fetchSemanticsNode().boundsInRoot

        // All five icon buttons sit on one aligned row below the Color tags rows.
        assertTrue("Open button must be below Color tags row 2", openBounds.top >= row2Bounds[0].bottom)
        assertTrue("Pin button must be below Color tags row 2", pinBounds.top >= row2Bounds[0].bottom)
        assertTrue("Star button must be below Color tags row 2", starBounds.top >= row2Bounds[0].bottom)
        assertEquals(openBounds.center.y, pinBounds.center.y, 2f)
        assertEquals(openBounds.center.y, starBounds.center.y, 2f)
        assertEquals(openBounds.center.y, renameBounds.center.y, 2f)
        assertEquals(openBounds.center.y, propsBounds.center.y, 2f)

        // Hover tooltips appear on Open and Properties icon buttons with shortcut hints.
        openNode.performMouseInput {
            enter(center)
            moveTo(center)
        }
        rule.mainClock.advanceTimeBy(250L)
        rule.waitForIdle()
        rule.onNode(hasText("Open (Enter)") and hasAnyAncestor(hasTestTag(TOOLTIP_TEST_TAG)), useUnmergedTree = true)
            .assertIsDisplayed()
        openNode.performMouseInput { exit() }
        rule.mainClock.advanceTimeBy(100L)
        rule.waitForIdle()

        propsNode.performMouseInput {
            enter(center)
            moveTo(center)
        }
        rule.mainClock.advanceTimeBy(250L)
        rule.waitForIdle()
        rule.onNode(hasText("Properties (Ctrl+I)") and hasAnyAncestor(hasTestTag(TOOLTIP_TEST_TAG)), useUnmergedTree = true)
            .assertIsDisplayed()
        propsNode.performMouseInput { exit() }
        rule.mainClock.advanceTimeBy(100L)
        rule.waitForIdle()

        starNode.performMouseInput {
            enter(center)
            moveTo(center)
        }
        rule.mainClock.advanceTimeBy(250L)
        rule.waitForIdle()
        rule.onNode(hasText("Add to Starred (Ctrl+S)") and hasAnyAncestor(hasTestTag(TOOLTIP_TEST_TAG)), useUnmergedTree = true)
            .assertIsDisplayed()
        starNode.performMouseInput { exit() }
        rule.mainClock.advanceTimeBy(100L)
        rule.waitForIdle()

        // Interactive clicks on Open, Pin, Star, Rename, and Properties icon buttons work end-to-end.
        openNode.performClick(); idle(harness)
        assertTrue(
            "Open icon button should emit OpenFile for the selected file",
            harness.events.any { it is com.droid.wayfinder.ui.UiEvent.OpenFile && it.path == file.path },
        )
        pinNode.performClick(); idle(harness)
        assertTrue(file.path in harness.s.pins)
        rule.onNodeWithContentDescription("Unpin from sidebar").assertIsSelected()

        starNode.performClick(); idle(harness)
        assertTrue(harness.s.marks.isStarred(file.path))
        rule.onNodeWithContentDescription("Remove from Starred").assertIsSelected()

        renameNode.performClick(); idle(harness)
        assertTrue("Rename icon button should open Rename dialog", harness.s.dialog is Dialog.Rename)
        harness.vm.dismissDialog(); idle(harness)

        propsNode.performClick(); idle(harness)
        assertTrue("Properties icon button should open Properties dialog", harness.s.dialog is Dialog.Properties)
        harness.until(what = "posix loaded in properties dialog") { (harness.s.dialog as? Dialog.Properties)?.posix != null }
        harness.vm.dismissDialog(); idle(harness)
    }

    @Test
    fun displaysImageDimensionsAndOptionalExifLocationInPreviewPane() {
        val harness = VmHarness().also { h = it }
        val dir = File(harness.root, "exif_preview").apply { mkdirs() }

        val withGps = File(dir, "with_gps.jpg")
        writeJpeg(withGps, width = 640, height = 480)
        ExifInterface(withGps).apply {
            setAttribute(ExifInterface.TAG_MAKE, "Google")
            setAttribute(ExifInterface.TAG_MODEL, "Pixel 9")
            setAttribute(ExifInterface.TAG_F_NUMBER, "1.8")
            setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, "100")
            setLatLong(37.422, -122.084)
            saveAttributes()
        }

        val withoutGps = File(dir, "no_gps.jpg")
        writeJpeg(withoutGps, width = 320, height = 240)

        harness.navigate(dir.path)
        harness.select("exif_preview/with_gps.jpg")

        rule.setContent {
            val s by harness.vm.state.collectAsState()
            WayfinderTheme(false) {
                PreviewPane(harness.vm, s, Modifier.width(300.dp))
            }
        }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("640 × 480 (4:3 · 0.3 MP)").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Dimensions").assertIsDisplayed()
        rule.onNodeWithText("640 × 480 (4:3 · 0.3 MP)").assertIsDisplayed()
        rule.onNodeWithText("GPS").assertIsDisplayed()
        rule.onNodeWithText("37.42200° N, 122.08400° W").assertIsDisplayed()
        // Detailed EXIF fields belong in Properties dialog, not PreviewPane.
        assertEquals(0, rule.onAllNodesWithText("Google Pixel 9").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithText("ISO 100").fetchSemanticsNodes().size)

        // Switching to a non-media file immediately clears Dimensions and GPS without flashing stale rows.
        val plainTxt = harness.file("exif_preview/readme.txt", "plain notes")
        harness.vm.refresh()
        idle(harness)
        assertTrue(plainTxt.exists())

        harness.select("exif_preview/with_gps.jpg")
        idle(harness)
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("37.42200° N, 122.08400° W").fetchSemanticsNodes().isNotEmpty()
        }
        rule.mainClock.autoAdvance = false
        try {
            harness.select("exif_preview/readme.txt")
            rule.mainClock.advanceTimeByFrame()
            rule.mainClock.advanceTimeByFrame()
            assertEquals(0, rule.onAllNodesWithText("Dimensions").fetchSemanticsNodes().size)
            assertEquals(0, rule.onAllNodesWithText("GPS").fetchSemanticsNodes().size)
        } finally {
            rule.mainClock.autoAdvance = true
        }

        // Switching to an image without EXIF GPS shows Dimensions only (no GPS row).
        harness.select("exif_preview/no_gps.jpg")
        idle(harness)
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("320 × 240 (4:3)").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Dimensions").assertIsDisplayed()
        rule.onNodeWithText("320 × 240 (4:3)").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithText("GPS").fetchSemanticsNodes().size)
    }

    @Test
    fun displaysVideoDurationAndResolutionAndAudioDurationInPreviewPane() {
        val harness = VmHarness().also { h = it }
        val dir = File(harness.root, "media_preview").apply { mkdirs() }

        val audioFile = File(dir, "tone.wav")
        writeWav(audioFile, durationSeconds = 2)

        val videoFile = File(dir, "clip.mp4")
        videoFile.writeBytes(buildMinimalMp4(width = 1920, height = 1080, durationSeconds = 90))

        harness.navigate(dir.path)
        harness.select("media_preview/clip.mp4")

        rule.setContent {
            val s by harness.vm.state.collectAsState()
            WayfinderTheme(false) {
                PreviewPane(harness.vm, s, Modifier.width(300.dp))
            }
        }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("1920 × 1080 (16:9)").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Duration").assertIsDisplayed()
        rule.onNodeWithText("1:30").assertIsDisplayed()
        rule.onNodeWithText("Resolution").assertIsDisplayed()
        rule.onNodeWithText("1920 × 1080 (16:9)").assertIsDisplayed()

        // Switch to audio file: shows Duration only, never Resolution.
        harness.select("media_preview/tone.wav")
        idle(harness)
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("0:02").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Duration").assertIsDisplayed()
        rule.onNodeWithText("0:02").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithText("Resolution").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithText("Dimensions").fetchSemanticsNodes().size)
    }

    @Test
    fun blocksPreviewMetadataInspectionForSymlinksToPrivateFiles() {
        val harness = VmHarness().also { h = it }
        val privateImg = File(harness.app.applicationInfo.dataDir, "private_photo.jpg").apply {
            parentFile?.mkdirs()
        }
        writeJpeg(privateImg, width = 800, height = 600)
        ExifInterface(privateImg).apply {
            setLatLong(48.8566, 2.3522)
            saveAttributes()
        }

        val dir = harness.dir("sym_exif")
        val linkImg = File(dir, "secret_link.jpg")
        val linked = runCatching {
            Files.createSymbolicLink(linkImg.toPath(), privateImg.toPath())
            true
        }.getOrDefault(false)
        if (!linked) return

        harness.navigate(dir.path)
        harness.select("sym_exif/secret_link.jpg")

        rule.setContent {
            val s by harness.vm.state.collectAsState()
            WayfinderTheme(false) {
                PreviewPane(harness.vm, s, Modifier.width(300.dp))
            }
        }
        idle(harness)
        assertFalse(harness.vm.isSafeLocalRegularFile(harness.s.active.entries.single { it.name == "secret_link.jpg" }))
        assertEquals(0, rule.onAllNodesWithText("Dimensions").fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithText("GPS").fetchSemanticsNodes().size)
    }

    @Test
    fun blocksSymlinkedAndPrivateOuterArchivesAndSkipsAutomaticRemotePreviewReads() = runBlocking {
        val harness = VmHarness().also { h = it }
        val privateDir = File(harness.app.applicationInfo.dataDir, "secret_archives").apply { mkdirs() }
        val privateImg = File(privateDir, "secret.jpg")
        writeJpeg(privateImg, width = 800, height = 600)
        ExifInterface(privateImg).apply {
            setLatLong(35.6762, 139.6503)
            saveAttributes()
        }
        val privateZip = File(privateDir, "private.zip")
        ZipOutputStream(privateZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("secret.jpg"))
            privateImg.inputStream().use { it.copyTo(zos) }
            zos.closeEntry()
        }

        val publicDir = harness.dir("archive_security")
        val safeZip = File(publicDir, "safe.zip")
        ZipOutputStream(safeZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("photo.jpg"))
            privateImg.inputStream().use { it.copyTo(zos) }
            zos.closeEntry()
        }

        // 1. Safe local archive entry succeeds after debounce.
        val safeArchiveEntry = FileEntry(
            path = "${safeZip.path}!/photo.jpg",
            name = "photo.jpg",
            isDir = false,
            size = privateImg.length(),
            modified = safeZip.lastModified(),
        )
        assertTrue(harness.vm.isSafeLocalArchiveEntry(safeArchiveEntry))
        val safeMeta = harness.vm.inspectPreviewMetadata(safeArchiveEntry)
        assertEquals("800 × 600 (4:3 · 0.5 MP)", safeMeta?.dimensions)

        // 2. App-private outer archive is blocked.
        val privateArchiveEntry = FileEntry(
            path = "${privateZip.path}!/secret.jpg",
            name = "secret.jpg",
            isDir = false,
            size = privateImg.length(),
            modified = privateZip.lastModified(),
        )
        assertFalse(harness.vm.isSafeLocalArchiveEntry(privateArchiveEntry))
        assertNull(harness.vm.inspectPreviewMetadata(privateArchiveEntry))

        // 3. Symlinked outer archive and symlinked ancestor directory are both blocked.
        val linkZip = File(publicDir, "link.zip")
        val linkedArchive = runCatching {
            Files.createSymbolicLink(linkZip.toPath(), privateZip.toPath())
            true
        }.getOrDefault(false)
        if (linkedArchive) {
            val symlinkArchiveEntry = FileEntry(
                path = "${linkZip.path}!/secret.jpg",
                name = "secret.jpg",
                isDir = false,
                size = privateImg.length(),
                modified = privateZip.lastModified(),
            )
            assertFalse(harness.vm.isSafeLocalArchiveEntry(symlinkArchiveEntry))
            assertNull(harness.vm.inspectPreviewMetadata(symlinkArchiveEntry))
        }

        val outsideSubdir = harness.dir("real_archive_holder")
        safeZip.copyTo(File(outsideSubdir, "nested.zip"), overwrite = true)
        val symParent = File(publicDir, "sym_holder")
        val linkedDir = runCatching {
            Files.createSymbolicLink(symParent.toPath(), outsideSubdir.toPath())
            true
        }.getOrDefault(false)
        if (linkedDir) {
            val symDirArchiveEntry = FileEntry(
                path = "${symParent.path}/nested.zip!/photo.jpg",
                name = "photo.jpg",
                isDir = false,
                size = privateImg.length(),
                modified = safeZip.lastModified(),
            )
            assertFalse(harness.vm.isSafeLocalArchiveEntry(symDirArchiveEntry))
            assertNull(harness.vm.inspectPreviewMetadata(symDirArchiveEntry))
        }

        // 4. Remote/cloud entries skip passive preview metadata stream downloads completely.
        val remoteEntries = listOf(
            FileEntry(path = "smb://nas.local/media/movie.mp4", name = "movie.mp4", isDir = false, size = 50_000_000L, modified = 1L),
            FileEntry(path = "davs://cloud.example.com/photos/img.jpg", name = "img.jpg", isDir = false, size = 4_000_000L, modified = 1L),
            FileEntry(path = "onedrive://me/Camera/clip.mp4", name = "clip.mp4", isDir = false, size = 20_000_000L, modified = 1L),
            FileEntry(path = "dropbox://me/Photos/raw.dng", name = "raw.dng", isDir = false, size = 25_000_000L, modified = 1L),
            FileEntry(path = "phone://DCIM/IMG_0001.JPG", name = "IMG_0001.JPG", isDir = false, size = 3_000_000L, modified = 1L),
        )
        for (remote in remoteEntries) {
            assertNull("Expected passive preview metadata skip for ${remote.path}", harness.vm.inspectPreviewMetadata(remote))
        }
    }

    @Test
    fun imageInspectorReadPrefixStopsPromptlyWhenCoroutineCancelled() = runBlocking {
        val chunksRead = AtomicInteger(0)
        var cancelledExceptionSeen = false
        val job = launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                ImageInspector.inspectStream(
                    openInput = {
                        object : InputStream() {
                            override fun read(): Int = 0
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                val count = chunksRead.incrementAndGet()
                                if (count >= 2) {
                                    Thread.sleep(50L)
                                }
                                return len.coerceAtMost(32 * 1024)
                            }
                        }
                    },
                    maxBytes = 2L * 1024L * 1024L,
                )
            } catch (e: CancellationException) {
                cancelledExceptionSeen = true
                throw e
            }
        }
        while (chunksRead.get() < 2) {
            kotlinx.coroutines.delay(5L)
        }
        job.cancelAndJoin()
        assertTrue("Expected CancellationException when cancelling inspectStream", cancelledExceptionSeen || job.isCancelled)
        assertTrue("Expected readPrefix to abort well before 2 MB (chunks=${chunksRead.get()})", chunksRead.get() < 16)
    }

    private fun writeJpeg(target: File, width: Int, height: Int) {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        target.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        bmp.recycle()
    }

    private fun writeWav(target: File, durationSeconds: Int) {
        val sampleRate = 48_000
        val channels = 2
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val dataSize = byteRate * durationSeconds
        val buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + dataSize)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(byteRate)
        buf.putShort((channels * (bitsPerSample / 8)).toShort())
        buf.putShort(bitsPerSample.toShort())
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(dataSize)
        target.writeBytes(buf.array())
    }

    /** Synthesizes a minimal valid ISO BMFF / MP4 file with one H.264 video track so Media3 parses duration and resolution. */
    private fun buildMinimalMp4(width: Int, height: Int, durationSeconds: Int): ByteArray {
        fun box(type: String, payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(8 + payload.size)
            DataOutputStream(out).apply {
                writeInt(8 + payload.size)
                writeBytes(type)
                write(payload)
            }
            return out.toByteArray()
        }

        fun concat(vararg arrays: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            arrays.forEach { out.write(it) }
            return out.toByteArray()
        }

        val timescale = 1_000
        val duration = durationSeconds * timescale

        val ftyp = box("ftyp", ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeBytes("isom")
                writeInt(0x200)
                writeBytes("isomiso2avc1mp41")
            }
        }.toByteArray())

        val mvhd = box("mvhd", ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(0) // version 0 + flags
                writeInt(0); writeInt(0) // creation / modification time
                writeInt(timescale)
                writeInt(duration)
                writeInt(0x00010000) // rate 1.0
                writeShort(0x0100) // volume 1.0
                write(ByteArray(10)) // reserved
                // Unity matrix (9 ints)
                intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000).forEach { writeInt(it) }
                write(ByteArray(24)) // pre_defined
                writeInt(2) // next_track_ID
            }
        }.toByteArray())

        val tkhd = box("tkhd", ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(0x00000003) // version 0, flags = enabled + in_movie
                writeInt(0); writeInt(0)
                writeInt(1) // track_ID
                writeInt(0) // reserved
                writeInt(duration)
                write(ByteArray(8)) // reserved
                writeShort(0); writeShort(0) // layer, alternate_group
                writeShort(0); writeShort(0) // volume, reserved
                intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000).forEach { writeInt(it) }
                writeInt(width shl 16)
                writeInt(height shl 16)
            }
        }.toByteArray())

        val mdhd = box("mdhd", ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(0)
                writeInt(0); writeInt(0)
                writeInt(timescale)
                writeInt(duration)
                writeShort(0x55c4) // language 'und'
                writeShort(0)
            }
        }.toByteArray())

        val hdlr = box("hdlr", ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(0)
                writeInt(0)
                writeBytes("vide")
                write(ByteArray(12))
                writeBytes("VideoHandler\u0000")
            }
        }.toByteArray())

        val vmhd = box("vmhd", ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(1) // flags = 1
                writeShort(0); writeShort(0); writeShort(0); writeShort(0)
            }
        }.toByteArray())

        val urlBox = box("url ", ByteArrayOutputStream().apply {
            DataOutputStream(this).writeInt(1)
        }.toByteArray())
        val dref = box("dref", ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(0)
                writeInt(1)
                write(urlBox)
            }
        }.toByteArray())
        val dinf = box("dinf", dref)

        // Minimal avcC (High profile, level 4.0) with tiny SPS & PPS
        val sps = byteArrayOf(0x67, 0x64, 0x00, 0x28, 0xAC.toByte(), 0xD9.toByte(), 0x40, 0x78, 0x02, 0x27, 0xE5.toByte(), 0xC0.toByte(), 0x44, 0x00, 0x00, 0x03, 0x00, 0x04, 0x00, 0x00, 0x03, 0x00, 0xF0.toByte(), 0x3C, 0x60, 0xC6.toByte(), 0x58)
        val pps = byteArrayOf(0x68, 0xEE.toByte(), 0x3C, 0x80.toByte())
        val avcC = box("avcC", ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeByte(1) // configurationVersion
                writeByte(sps[1].toInt())
                writeByte(sps[2].toInt())
                writeByte(sps[3].toInt())
                writeByte(0xFF) // lengthSizeMinusOne = 3
                writeByte(0xE1) // 1 SPS
                writeShort(sps.size)
                write(sps)
                writeByte(1) // 1 PPS
                writeShort(pps.size)
                write(pps)
            }
        }.toByteArray())

        val avc1 = box("avc1", ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                write(ByteArray(6)) // reserved
                writeShort(1) // data_reference_index
                write(ByteArray(16)) // pre_defined + reserved
                writeShort(width)
                writeShort(height)
                writeInt(0x00480000) // horizresolution 72 dpi
                writeInt(0x00480000) // vertresolution 72 dpi
                writeInt(0) // reserved
                writeShort(1) // frame_count
                write(ByteArray(32)) // compressorname
                writeShort(0x0018) // depth
                writeShort(-1) // pre_defined
                write(avcC)
            }
        }.toByteArray())

        val stsd = box("stsd", ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(0)
                writeInt(1)
                write(avc1)
            }
        }.toByteArray())

        val stts = box("stts", ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(0)
                writeInt(1) // 1 entry
                writeInt(1) // sample_count
                writeInt(duration) // sample_delta
            }
        }.toByteArray())

        val stsc = box("stsc", ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(0)
                writeInt(1)
                writeInt(1); writeInt(1); writeInt(1)
            }
        }.toByteArray())

        val stsz = box("stsz", ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(0)
                writeInt(0) // variable sample size
                writeInt(1) // sample_count
                writeInt(4) // 4-byte sample
            }
        }.toByteArray())

        fun buildMoov(mdatOffset: Int): ByteArray {
            val stco = box("stco", ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    writeInt(0)
                    writeInt(1)
                    writeInt(mdatOffset)
                }
            }.toByteArray())
            val stbl = box("stbl", concat(stsd, stts, stsc, stsz, stco))
            val minf = box("minf", concat(vmhd, dinf, stbl))
            val mdia = box("mdia", concat(mdhd, hdlr, minf))
            val trak = box("trak", concat(tkhd, mdia))
            return box("moov", concat(mvhd, trak))
        }

        val moovPlaceholder = buildMoov(0)
        val mdatDataOffset = ftyp.size + moovPlaceholder.size + 8
        val moov = buildMoov(mdatDataOffset)
        val mdat = box("mdat", byteArrayOf(0, 0, 0, 0))
        return concat(ftyp, moov, mdat)
    }
}
