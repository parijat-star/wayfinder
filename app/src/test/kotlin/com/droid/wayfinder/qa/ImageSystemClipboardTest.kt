// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ProviderInfo
import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.WayfinderFileProvider
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.InboundDropResolver
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.theme.WayfinderTheme
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageSystemClipboardTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val harnesses = mutableListOf<VmHarness>()
    private lateinit var app: Context
    private lateinit var clipboard: ClipboardManager

    private fun harness() = VmHarness().also { harnesses += it }

    @Before
    fun setUp() {
        // Clear AndroidX FileProvider's static PathStrategy cache so each Robolectric test uses its fresh storage roots.
        runCatching {
            val field = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
            (field.get(null) as? MutableMap<*, *>)?.clear()
        }
        MainActivity.hasAccessOverride = { true }
        app = ApplicationProvider.getApplicationContext()
        clipboard = app.getSystemService(ClipboardManager::class.java)
        clipboard.clearPrimaryClip()
        // Ensure WayfinderFileProvider is mounted with its res/xml/file_paths.xml metadata in Robolectric.
        val existing = app.packageManager.resolveContentProvider("${app.packageName}.fileprovider", 0)
        if (existing == null) {
            val info = ProviderInfo().apply {
                authority = "${app.packageName}.fileprovider"
                packageName = app.packageName
                name = WayfinderFileProvider::class.java.name
                exported = false
                grantUriPermissions = true
                metaData = android.os.Bundle().apply {
                    putInt("android.support.FILE_PROVIDER_PATHS", com.droid.wayfinder.R.xml.file_paths)
                }
            }
            Robolectric.buildContentProvider(WayfinderFileProvider::class.java).create(info)
        }
    }

    @After
    fun tearDown() {
        harnesses.forEach { it.close() }
        clipboard.clearPrimaryClip()
        MainActivity.hasAccessOverride = null
    }

    private fun createPngBytes(color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    @Test
    fun copyingSingleOrMultipleImagesPopulatesSystemClipboardWhilePreservingWayfinderPaste() {
        val h = harness()
        val pngBytes = createPngBytes(Color.rgb(20, 140, 230))
        val webpBytes = createPngBytes(Color.rgb(240, 100, 30))
        val imgFile = File(h.root, "Pictures/sunset.png").apply {
            parentFile?.mkdirs()
            writeBytes(pngBytes)
        }
        val imgFile2 = File(h.root, "Pictures/diagram.webp").apply {
            writeBytes(webpBytes)
        }
        h.dir("Album")

        h.navigate(imgFile.parent!!)
        h.select("Pictures/sunset.png")
        h.vm.copy()
        h.settle()

        // 1. Internal Wayfinder clipboard still holds the file for in-app paste
        assertNotNull(h.s.clipboard)
        assertFalse(h.s.clipboard!!.cut)
        assertEquals(listOf(imgFile.path), h.s.clipboard!!.paths)

        // 2. System ClipboardManager holds a concrete image/png content:// URI whose stream matches sunset.png
        val clip = clipboard.primaryClip
        assertNotNull("Expected primaryClip to be populated when copying an image", clip)
        assertEquals(1, clip!!.itemCount)
        assertTrue(clip.description.hasMimeType("image/*"))
        assertTrue(clip.description.hasMimeType("image/png"))
        assertEquals(
            InboundDropResolver.DOCS_UI_OP_COPY,
            clip.description.extras?.getInt(InboundDropResolver.CLIPPER_OP_TYPE_EXTRA, -1),
        )
        val clipUri = clip.getItemAt(0).uri
        assertNotNull(clipUri)
        assertEquals("content", clipUri.scheme)
        assertEquals("image/png", app.contentResolver.getType(clipUri))
        assertTrue(app.contentResolver.getStreamTypes(clipUri, "image/*").orEmpty().contains("image/png"))
        val readBack = app.contentResolver.openInputStream(clipUri)?.use { it.readBytes() }
        assertArrayEquals(pngBytes, readBack)

        // 3. In-app paste inside Wayfinder continues to copy the image file to the destination folder
        h.navigate(h.pathOf("Album"))
        h.vm.paste()
        h.until(what = "paste sunset.png") { File(h.root, "Album/sunset.png").isFile }
        h.settle()
        assertArrayEquals(pngBytes, File(h.root, "Album/sunset.png").readBytes())

        // 4. Multi-image copy populates system clipboard with all selected images
        h.navigate(imgFile.parent!!)
        h.select("Pictures/sunset.png", "Pictures/diagram.webp")
        h.vm.copy()
        h.settle()
        val multiClip = clipboard.primaryClip
        assertNotNull(multiClip)
        assertEquals(2, multiClip!!.itemCount)
        assertTrue(multiClip.description.hasMimeType("image/*"))
        assertTrue(multiClip.description.hasMimeType("image/png"))
        assertTrue(multiClip.description.hasMimeType("image/webp"))
    }

    @Test
    fun cutNonImageCopyAndSymlinksDoNotOverwriteOrLeakToSystemClipboard() {
        val h = harness()
        val sentinel = ClipData.newPlainText("notes", "keep-my-copied-text")
        clipboard.setPrimaryClip(sentinel)

        val img = File(h.root, "work/chart.png").apply {
            parentFile?.mkdirs()
            writeBytes(createPngBytes(Color.GREEN))
        }
        val doc = h.file("work/readme.txt", "hello")

        // 1. Cut (Ctrl+X) on an image must NOT place it on the system clipboard
        h.navigate(img.parent!!)
        h.select("work/chart.png")
        h.vm.cut()
        h.settle()
        assertEquals("keep-my-copied-text", clipboard.primaryClip?.getItemAt(0)?.text?.toString())

        // 2. Copying a non-image file or mixed selection must leave existing text clipboard intact
        h.select("work/readme.txt")
        h.vm.copy()
        h.settle()
        assertEquals("keep-my-copied-text", clipboard.primaryClip?.getItemAt(0)?.text?.toString())

        h.select("work/chart.png", "work/readme.txt")
        h.vm.copy()
        h.settle()
        assertEquals("keep-my-copied-text", clipboard.primaryClip?.getItemAt(0)?.text?.toString())

        // 3. Symlinked image pointing to app-private data must NEVER be exposed to the system clipboard
        val privateSecret = File(app.filesDir, "private.png").apply {
            parentFile?.mkdirs()
            writeBytes(createPngBytes(Color.RED))
        }
        val symPath = File(img.parentFile, "evil.png").toPath()
        val linked = runCatching { Files.createSymbolicLink(symPath, privateSecret.toPath()) }.isSuccess
        if (linked) {
            h.vm.refresh()
            h.settle()
            h.select("work/evil.png")
            h.vm.copy()
            h.settle()
            assertEquals("keep-my-copied-text", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }

        // 4. Zero-byte empty image placeholder must NOT overwrite system clipboard
        File(h.root, "work/empty.png").apply { writeBytes(ByteArray(0)) }
        h.vm.refresh()
        h.settle()
        h.select("work/empty.png")
        h.vm.copy()
        h.settle()
        assertEquals("keep-my-copied-text", clipboard.primaryClip?.getItemAt(0)?.text?.toString())

        // 5. WayfinderFileProvider.getType and getStreamTypes must fail closed on unconfigured/traversal URIs
        val badUri = android.net.Uri.parse("content://${app.packageName}.fileprovider/bogus/secret.png")
        assertThrows(IllegalArgumentException::class.java) {
            app.contentResolver.getType(badUri)
        }
        assertThrows(IllegalArgumentException::class.java) {
            app.contentResolver.getStreamTypes(badUri, "image/*")
        }

        // 6. CacheJanitor must evict stale staged clipboard files individually even while a fresh one exists
        val clipDir = File(app.cacheDir, "remote-open/clipboard").apply { mkdirs() }
        val nowMs = System.currentTimeMillis()
        val staleFile = File(clipDir, "old-staged.png").apply {
            writeBytes(createPngBytes(Color.GRAY))
            setLastModified(nowMs - com.droid.wayfinder.data.CacheJanitor.DEFAULT_TTL_MS - 60_000L)
        }
        val freshFile = File(clipDir, "new-staged.png").apply {
            writeBytes(createPngBytes(Color.WHITE))
            setLastModified(nowMs)
        }
        com.droid.wayfinder.data.CacheJanitor.pruneStaleCaches(app.cacheDir, nowMillis = nowMs)
        assertFalse("Stale staged clipboard image must be pruned individually", staleFile.exists())
        assertTrue("Fresh staged clipboard image must be retained for clipboard history", freshFile.exists())
        freshFile.delete()
    }

    @Test
    fun copyingArchiveImageAndCtrlCInsideQuickLookSyncToSystemClipboardReadOnly() {
        val h = harness()
        val zipImgBytes = createPngBytes(Color.rgb(150, 40, 200))
        val archive = File(h.root, "packs/assets.zip").apply { parentFile?.mkdirs() }
        ZipOutputStream(archive.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("logo.png"))
            zos.write(zipImgBytes)
            zos.closeEntry()
        }

        // 1. Copying an image inside an unencrypted ZIP stages a read-only FileProvider URI on ClipboardManager
        h.navigate(FsPath.zipRoot(archive.path))
        h.vm.setSelection(setOf(FsPath.child(FsPath.zipRoot(archive.path), "logo.png")))
        h.vm.copy()
        h.settle()

        val zipClip = clipboard.primaryClip
        assertNotNull("Expected archive image copy to populate system clipboard", zipClip)
        val stagedUri = zipClip!!.getItemAt(0).uri
        assertNotNull(stagedUri)
        assertArrayEquals(zipImgBytes, app.contentResolver.openInputStream(stagedUri)?.use { it.readBytes() })
        assertThrows(SecurityException::class.java) {
            app.contentResolver.openOutputStream(stagedUri, "w")?.close()
        }

        // 2. Pressing Ctrl+C while previewing an image in Quick Look also copies it to the system clipboard
        val qlImgBytes = createPngBytes(Color.rgb(10, 210, 120))
        val qlImg = File(h.root, "ql-pics/frame.png").apply {
            parentFile?.mkdirs()
            writeBytes(qlImgBytes)
        }
        h.navigate(qlImg.parent!!)
        h.select("ql-pics/frame.png")

        composeRule.setContent {
            WayfinderTheme(false) {
                AppRoot(h.vm)
            }
        }
        composeRule.waitForIdle()
        h.settle()

        // Open Quick Look with Space, then press Ctrl+C inside Quick Look
        h.vm.toggleQuickLook()
        composeRule.waitForIdle()
        assertEquals(qlImg.path, h.s.quickLook)

        composeRule.onRoot().performKeyInput {
            withKeyDown(Key.CtrlLeft) {
                pressKey(Key.C)
            }
        }
        composeRule.waitForIdle()
        h.settle()

        val qlClip = clipboard.primaryClip
        assertNotNull(qlClip)
        val qlUri = qlClip!!.getItemAt(0).uri
        assertArrayEquals(qlImgBytes, app.contentResolver.openInputStream(qlUri)?.use { it.readBytes() })
    }
}
