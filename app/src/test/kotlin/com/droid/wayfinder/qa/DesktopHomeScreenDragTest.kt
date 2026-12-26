// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.content.ClipDescription
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PersistableBundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.View
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.PrivilegedDocumentsAlias
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.InboundDropPlan
import com.droid.wayfinder.data.InboundDropResolver
import com.droid.wayfinder.data.LocalUriResolver
import com.droid.wayfinder.data.OutboundDragPayload
import com.droid.wayfinder.data.OutboundDragResolver
import com.droid.wayfinder.data.SafMount
import com.droid.wayfinder.ui.DragController
import com.droid.wayfinder.ui.DropTarget
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class DesktopHomeScreenDragTest {
    private val harnesses = mutableListOf<VmHarness>()
    private val tempDirs = mutableListOf<File>()

    private fun harness() = VmHarness().also { harnesses += it }

    @Before
    fun setUp() {
        InboundDropResolver.uriGrantCheckOverride = null
        LocalUriResolver.mediaScannerOverride = null
        LocalUriResolver.mediaGrantCheckOverride = null
        OutboundDragResolver.manageDocumentsOverride = null
        OutboundDragResolver.invalidateCache()
        runCatching {
            val field = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
            (field.get(null) as? MutableMap<*, *>)?.clear()
        }
    }

    @After
    fun tearDown() {
        InboundDropResolver.uriGrantCheckOverride = null
        LocalUriResolver.mediaScannerOverride = null
        LocalUriResolver.mediaGrantCheckOverride = null
        OutboundDragResolver.manageDocumentsOverride = null
        OutboundDragResolver.invalidateCache()
        harnesses.forEach { it.close() }
        tempDirs.forEach { FileInfo.deleteTree(it) }
    }

    @Test
    fun primaryStorageFileAndFolderResolveToExternalPrimaryMediaStoreUrisForHomeScreen() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val mediaProvider = Robolectric.setupContentProvider(FakeFilesMediaProvider::class.java, MediaStore.AUTHORITY)

        val workDir = File(Environment.getExternalStorageDirectory(), "Download/HomeDragTest").apply { mkdirs() }
        tempDirs += workDir
        val pdf = File(workDir, "quarterly.pdf").apply { writeText("pdf-bytes") }
        val folder = File(workDir, "DesignAssets").apply { mkdirs() }
        File(folder, "inside.txt").apply { writeText("nested") }

        mediaProvider.seed(pdf.canonicalPath, id = 501L, mimeType = "application/pdf")
        mediaProvider.seed(folder.canonicalPath, id = 502L, mimeType = null)

        // Single local file
        val filePayload: OutboundDragPayload = OutboundDragResolver.buildPayload(ctx, listOf(pdf.path))!!
        assertTrue(filePayload.hasContentUris)
        assertTrue(filePayload.allWritable)
        assertTrue(filePayload.desktopHomeScreenCompatible)
        assertEquals(1, filePayload.clipData.itemCount)
        assertEquals(
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, 501L),
            filePayload.clipData.getItemAt(0).uri,
        )
        assertTrue(filePayload.clipData.description.hasMimeType("application/pdf"))
        assertTrue(
            "ClipDescription extras must carry launcher home-screen compatibility prefix",
            filePayload.clipData.description.extras?.keySet()?.any { it.startsWith("clipper:") } == true,
        )
        val expectedRwFlags = View.DRAG_FLAG_GLOBAL or
            View.DRAG_FLAG_OPAQUE or
            View.DRAG_FLAG_GLOBAL_URI_READ or
            View.DRAG_FLAG_GLOBAL_URI_WRITE
        assertEquals(expectedRwFlags, filePayload.dragFlags())

        // Single local folder
        val folderPayload = OutboundDragResolver.buildPayload(ctx, listOf(folder.path))!!
        assertTrue(folderPayload.hasContentUris)
        assertTrue(folderPayload.allWritable)
        assertTrue(folderPayload.desktopHomeScreenCompatible)
        assertEquals(1, folderPayload.clipData.itemCount)
        assertEquals(
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, 502L),
            folderPayload.clipData.getItemAt(0).uri,
        )
        assertTrue(folderPayload.clipData.description.hasMimeType(DocumentsContract.Document.MIME_TYPE_DIR))
        assertTrue(
            folderPayload.clipData.description.extras?.keySet()?.any { it.startsWith("clipper:") } == true,
        )
        assertEquals(expectedRwFlags, folderPayload.dragFlags())
    }

    @Test
    fun batchDragOfFilesAndFoldersUsesSingleBatchedMediaStoreQuery() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val mediaProvider = Robolectric.setupContentProvider(FakeFilesMediaProvider::class.java, MediaStore.AUTHORITY)

        val workDir = File(Environment.getExternalStorageDirectory(), "Download/HomeBatchDrag").apply { mkdirs() }
        tempDirs += workDir
        val img = File(workDir, "shot.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val doc = File(workDir, "notes.txt").apply { writeText("hello") }
        val dir = File(workDir, "Project").apply { mkdirs() }

        mediaProvider.seed(img.canonicalPath, id = 601L, mimeType = "image/png")
        mediaProvider.seed(doc.canonicalPath, id = 602L, mimeType = "text/plain")
        mediaProvider.seed(dir.canonicalPath, id = 603L, mimeType = DocumentsContract.Document.MIME_TYPE_DIR)

        mediaProvider.queryCount.set(0)
        val payload = OutboundDragResolver.buildPayload(ctx, listOf(img.path, doc.path, dir.path))!!

        assertEquals("Batch local drag should resolve all items in one MediaStore.Files query", 1, mediaProvider.queryCount.get())
        assertTrue(payload.hasContentUris)
        assertTrue(payload.allWritable)
        assertTrue(payload.desktopHomeScreenCompatible)
        assertEquals(3, payload.clipData.itemCount)
        assertEquals(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, 601L), payload.clipData.getItemAt(0).uri)
        assertEquals(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, 602L), payload.clipData.getItemAt(1).uri)
        assertEquals(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, 603L), payload.clipData.getItemAt(2).uri)
        assertTrue(payload.clipData.description.hasMimeType("image/png"))
        assertTrue(payload.clipData.description.hasMimeType("text/plain"))
        assertTrue(payload.clipData.description.hasMimeType(DocumentsContract.Document.MIME_TYPE_DIR))
        assertTrue(payload.clipData.description.extras?.keySet()?.any { it.startsWith("clipper:") } == true)
    }

    @Test
    fun readOnlyAndDeniedMediaGrantsAdjustWriteFlagAndFallBackCleanly() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val mediaProvider = Robolectric.setupContentProvider(FakeFilesMediaProvider::class.java, MediaStore.AUTHORITY)

        val workDir = File(Environment.getExternalStorageDirectory(), "Download/HomeGrantTest").apply { mkdirs() }
        tempDirs += workDir
        val file = File(workDir, "readme.txt").apply { writeText("hi") }
        val dir = File(workDir, "Sub").apply { mkdirs() }
        mediaProvider.seed(file.canonicalPath, id = 701L, mimeType = "text/plain")
        mediaProvider.seed(dir.canonicalPath, id = 702L, mimeType = null)

        // Read allowed, write denied -> MediaStore URI kept, DRAG_FLAG_GLOBAL_URI_WRITE omitted
        LocalUriResolver.mediaGrantCheckOverride = { _, _, write -> !write }
        val roPayload = OutboundDragResolver.buildPayload(ctx, listOf(file.path, dir.path))!!
        assertTrue(roPayload.hasContentUris)
        assertFalse(roPayload.allWritable)
        assertTrue(roPayload.desktopHomeScreenCompatible)
        assertEquals(
            View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_OPAQUE or View.DRAG_FLAG_GLOBAL_URI_READ,
            roPayload.dragFlags(),
        )

        // Read denied -> file falls back to FileProvider without clipper extra; folder not exposed
        LocalUriResolver.mediaGrantCheckOverride = { _, _, _ -> false }
        val fallbackFile = OutboundDragResolver.buildPayload(ctx, listOf(file.path))!!
        assertTrue(fallbackFile.hasContentUris)
        assertFalse(fallbackFile.desktopHomeScreenCompatible)
        assertEquals("${ctx.packageName}.fileprovider", fallbackFile.clipData.getItemAt(0).uri.authority)
        assertNull(fallbackFile.clipData.description.extras)

        val deniedFolder = OutboundDragResolver.buildPayload(ctx, listOf(dir.path))!!
        assertFalse(deniedFolder.hasContentUris)
        assertFalse(deniedFolder.desktopHomeScreenCompatible)
        assertEquals(0, deniedFolder.dragFlags())
    }

    @Test
    fun persistedSafTreeAndSafMountsResolveFilesAndFolders() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val safDir = File(Environment.getExternalStorageDirectory(), "Documents/SafHomeDrag").apply { mkdirs() }
        tempDirs += safDir
        val safFile = File(safDir, "spec.pdf").apply { writeText("pdf") }
        val safSub = File(safDir, "Charts").apply { mkdirs() }

        val treeUri = DocumentsContract.buildTreeDocumentUri(
            "com.android.externalstorage.documents",
            "primary:Documents/SafHomeDrag",
        )
        ctx.contentResolver.takePersistableUriPermission(
            treeUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        try {
            // Local paths covered by persisted SAF tree when MediaStore is absent
            val localPayload = OutboundDragResolver.buildPayload(ctx, listOf(safFile.path, safSub.path))!!
            assertTrue(localPayload.hasContentUris)
            assertTrue(localPayload.allWritable)
            assertTrue(localPayload.desktopHomeScreenCompatible)
            assertEquals(2, localPayload.clipData.itemCount)
            assertEquals(
                DocumentsContract.buildDocumentUriUsingTree(treeUri, "primary:Documents/SafHomeDrag/spec.pdf"),
                localPayload.clipData.getItemAt(0).uri,
            )
            assertEquals(
                DocumentsContract.buildDocumentUriUsingTree(treeUri, "primary:Documents/SafHomeDrag/Charts"),
                localPayload.clipData.getItemAt(1).uri,
            )
            assertTrue(localPayload.clipData.description.hasMimeType("application/pdf"))
            assertTrue(localPayload.clipData.description.hasMimeType(DocumentsContract.Document.MIME_TYPE_DIR))
            assertTrue(localPayload.clipData.description.extras?.keySet()?.any { it.startsWith("clipper:") } == true)

            // Virtual saf:// paths with safMounts + knownDirPaths
            val mount = SafMount(id = "m1", uri = treeUri.toString(), label = "SafHomeDrag")
            val safVirtualFile = "saf://m1/spec.pdf"
            val safVirtualDir = "saf://m1/Charts"
            val safPayload = OutboundDragResolver.buildPayload(
                ctx = ctx,
                paths = listOf(safVirtualFile, safVirtualDir),
                safMounts = listOf(mount),
                knownDirPaths = setOf(safVirtualDir),
            )!!
            assertTrue(safPayload.hasContentUris)
            assertTrue(safPayload.allWritable)
            assertTrue(safPayload.desktopHomeScreenCompatible)
            assertEquals(2, safPayload.clipData.itemCount)
            assertTrue(safPayload.clipData.description.hasMimeType(DocumentsContract.Document.MIME_TYPE_DIR))
        } finally {
            runCatching {
                ctx.contentResolver.releasePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }
    }

    @Test
    fun securityAndSanitizationRejectSymlinksStorageRootsNullBytesWildcardsAndDotfiles() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val mediaProvider = Robolectric.setupContentProvider(FakeFilesMediaProvider::class.java, MediaStore.AUTHORITY)

        val workDir = File(Environment.getExternalStorageDirectory(), "Download/HomeSecurityTest").apply { mkdirs() }
        tempDirs += workDir
        val realFile = File(workDir, "real.bin").apply { writeBytes(byteArrayOf(7, 8)) }
        val hiddenFile = File(workDir, ".env").apply { writeText("SECRET=1") }
        val symlinkFile = File(workDir, "link.bin")
        Files.createSymbolicLink(symlinkFile.toPath(), realFile.toPath())

        // Misbehaving MediaStore returns wildcard or intent MIME -> must be sanitized so Launcher3 won't reject
        mediaProvider.seed(realFile.canonicalPath, id = 801L, mimeType = "*/*")
        mediaProvider.seed(hiddenFile.canonicalPath, id = 802L, mimeType = "text/plain")

        val sanitized = OutboundDragResolver.buildPayload(ctx, listOf(realFile.path))!!
        assertTrue(sanitized.desktopHomeScreenCompatible)
        assertFalse("Must never emit wildcard */* MIME type", sanitized.clipData.description.hasMimeType("text/vnd.android.intent"))
        assertTrue(sanitized.clipData.description.hasMimeType("application/octet-stream"))

        // Symlink rejected completely
        val linkPayload = OutboundDragResolver.buildPayload(ctx, listOf(symlinkFile.path))!!
        assertFalse(linkPayload.hasContentUris)
        assertFalse(linkPayload.desktopHomeScreenCompatible)

        // Null-byte injection rejected
        val nullPayload = OutboundDragResolver.buildPayload(ctx, listOf("${realFile.path}\u0000.jpg"))!!
        assertFalse(nullPayload.hasContentUris)

        // Dotfile excluded from desktop home screen (falls back to FileProvider for editors, no clipper extra)
        val dotPayload = OutboundDragResolver.buildPayload(ctx, listOf(hiddenFile.path))!!
        assertTrue(dotPayload.hasContentUris)
        assertFalse(dotPayload.desktopHomeScreenCompatible)
        assertNull(dotPayload.clipData.description.extras)

        // Mixed indexed + FileProvider fallback -> must NOT set clipper extra
        val unindexed = File(workDir, "unindexed.txt").apply { writeText("u") }
        val mixedFallback = OutboundDragResolver.buildPayload(ctx, listOf(realFile.path, unindexed.path))!!
        assertTrue(mixedFallback.hasContentUris)
        assertEquals(2, mixedFallback.clipData.itemCount)
        assertFalse(mixedFallback.desktopHomeScreenCompatible)
        assertNull(mixedFallback.clipData.description.extras)

        // Storage roots never allowed as external drag items
        assertTrue(OutboundDragResolver.isStorageRoot("/", "/storage/emulated/0"))
        assertTrue(OutboundDragResolver.isStorageRoot("/storage", "/storage/emulated/0"))
        assertTrue(OutboundDragResolver.isStorageRoot("/storage/emulated", "/storage/emulated/0"))
        assertTrue(OutboundDragResolver.isStorageRoot("/storage/emulated/0", "/storage/emulated/0"))
        assertTrue(OutboundDragResolver.isStorageRoot("/storage/emulated/10", "/storage/emulated/10"))
        assertTrue(OutboundDragResolver.isStorageRoot("/storage/ABCD-1234", "/storage/emulated/10"))
        assertFalse(OutboundDragResolver.isStorageRoot("/storage/emulated/10/Download", "/storage/emulated/10"))
        assertFalse(OutboundDragResolver.isStorageRoot("/storage/ABCD-1234/Photos", "/storage/emulated/10"))

        val rootPayload = OutboundDragResolver.buildPayload(
            ctx,
            listOf(Environment.getExternalStorageDirectory().path),
        )!!
        assertFalse(rootPayload.hasContentUris)
        assertFalse(rootPayload.desktopHomeScreenCompatible)

        // Staged cache file stays read-only FileProvider with no clipper extra
        val cacheDir = File(ctx.cacheDir, "remote-open/drag-sec").apply { mkdirs() }
        tempDirs += cacheDir
        val staged = File(cacheDir, "remote.txt").apply { writeText("remote") }
        val stagedPayload = OutboundDragResolver.buildPayload(ctx, listOf(staged.path))!!
        assertTrue(stagedPayload.hasContentUris)
        assertFalse(stagedPayload.allWritable)
        assertFalse(stagedPayload.desktopHomeScreenCompatible)
        assertNull(stagedPayload.clipData.description.extras)
        assertEquals(
            View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_OPAQUE or View.DRAG_FLAG_GLOBAL_URI_READ,
            stagedPayload.dragFlags(),
        )

        // Virtual paths return hasContentUris=false
        val virtualPayload = OutboundDragResolver.buildPayload(ctx, listOf(FsPath.TRASH_ROOT))!!
        assertFalse(virtualPayload.hasContentUris)
    }

    @Test
    fun externalDragAcceptedRefreshesTabWhenMovedFileAndFolderLeaveSourceDirectory() {
        val h = harness()
        val srcDir = h.dir("src")
        val movedFile = h.file("src/dragged.txt", "move-me")
        val movedDir = h.dir("src/DraggedFolder")
        val kept = h.file("src/stays.txt", "keep-me")
        h.navigate(srcDir.path)
        assertTrue(h.s.active.entries.any { it.path == movedFile.path })
        assertTrue(h.s.active.entries.any { it.path == movedDir.path })
        assertTrue(h.s.active.entries.any { it.path == kept.path })

        // Simulate desktop Launcher / DocumentsUI moving the file and folder out to Home screen shortly after drop
        h.vm.onExternalDragAccepted(listOf(movedFile.path, movedDir.path))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(movedFile.delete())
        assertTrue(movedDir.delete())

        h.until(what = "source tab refreshed after external drag move") {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            h.s.active.entries.none { it.path == movedFile.path } &&
                h.s.active.entries.none { it.path == movedDir.path } &&
                h.s.active.entries.any { it.path == kept.path }
        }
    }

    @Test
    fun inboundFileDropFromHomeScreenMovesByDefaultAndSupportsCtrlCopyAndUndo() {
        val h = harness()
        val mediaProvider = Robolectric.setupContentProvider(FakeFilesMediaProvider::class.java, MediaStore.AUTHORITY)
        val homeScreen = h.dir("Home screen")
        val destDir = h.dir("Documents")
        val note = h.file("Home screen/note.txt", "desktop-content")
        val uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, 901L)
        mediaProvider.seed(note.canonicalPath, id = 901L, mimeType = "text/plain")

        // Default drop from Home screen -> MOVES file to destination (same local volume).
        var released = false
        val desc = ClipDescription("", arrayOf("text/plain"))
        h.vm.handleExternalDrop(listOf(uri), destDir.path, clipDescription = desc, copy = false) { released = true }
        val moved = File(destDir, "note.txt")
        h.until(what = "home screen file moved into Wayfinder folder") {
            released && moved.exists() && !note.exists()
        }
        assertEquals("desktop-content", moved.readText())

        // Undo moves the file right back onto Home screen.
        h.vm.undo()
        h.until(what = "undo restored moved file to Home screen") {
            note.exists() && !moved.exists()
        }
        assertEquals("desktop-content", note.readText())

        // Holding Ctrl (copy = true) copies instead of moving.
        var releasedCopy = false
        h.vm.handleExternalDrop(listOf(uri), destDir.path, clipDescription = desc, copy = true) { releasedCopy = true }
        h.until(what = "Ctrl+drop copied file without removing source") {
            releasedCopy && moved.exists() && note.exists()
        }

        // DocumentsUI clipper:opType = OPERATION_COPY forces copy even when Ctrl is not held.
        val copyDesc = ClipDescription("", arrayOf("text/plain")).apply {
            extras = PersistableBundle().apply {
                putInt(InboundDropResolver.CLIPPER_OP_TYPE_EXTRA, InboundDropResolver.DOCS_UI_OP_COPY)
            }
        }
        val copyPlan = InboundDropResolver.resolve(
            ctx = h.app,
            uris = listOf(uri),
            destDir = destDir.path,
            clipDescription = copyDesc,
            ctrlPressed = false,
            primaryStorageRoot = h.root.path,
        )
        assertTrue(copyPlan is InboundDropPlan.LocalTransfer && !copyPlan.move)
        assertTrue(homeScreen.exists())
    }

    @Test
    fun inboundFolderDropFromHomeScreenMovesNestedAndEmptyFoldersWithoutEisdir() {
        val h = harness()
        val mediaProvider = Robolectric.setupContentProvider(FakeFilesMediaProvider::class.java, MediaStore.AUTHORITY)
        val destDir = h.dir("Projects")
        val nestedDir = h.dir("Home screen/DesignPack")
        h.file("Home screen/DesignPack/sub/spec.md", "spec-body")
        h.file("Home screen/DesignPack/logo.txt", "logo-body")
        val emptyDir = h.dir("Home screen/EmptyBox")

        val nestedUri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, 902L)
        val emptyUri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, 903L)
        mediaProvider.seed(nestedDir.canonicalPath, id = 902L, mimeType = DocumentsContract.Document.MIME_TYPE_DIR)
        mediaProvider.seed(emptyDir.canonicalPath, id = 903L, mimeType = DocumentsContract.Document.MIME_TYPE_DIR)

        var released = false
        val desc = ClipDescription("", arrayOf(DocumentsContract.Document.MIME_TYPE_DIR))
        h.vm.handleExternalDrop(listOf(nestedUri, emptyUri), destDir.path, clipDescription = desc) { released = true }
        val movedNested = File(destDir, "DesignPack")
        val movedEmpty = File(destDir, "EmptyBox")
        h.until(what = "nested and empty folders moved from Home screen") {
            released && movedNested.isDirectory && movedEmpty.isDirectory && !nestedDir.exists() && !emptyDir.exists()
        }
        assertEquals("spec-body", File(movedNested, "sub/spec.md").readText())
        assertEquals("logo-body", File(movedNested, "logo.txt").readText())

        // Direct copy via importUris on a MediaStore directory URI also copies cleanly without EISDIR.
        val copyTarget = h.dir("Backup")
        mediaProvider.seed(movedNested.canonicalPath, id = 904L, mimeType = DocumentsContract.Document.MIME_TYPE_DIR)
        val movedNestedUri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, 904L)
        h.vm.importUris(listOf(movedNestedUri), copyTarget.path)
        val copiedNested = File(copyTarget, "DesignPack")
        h.until(what = "importUris copied directory cleanly") {
            copiedNested.isDirectory && File(copiedNested, "sub/spec.md").exists()
        }
        assertTrue(movedNested.exists())
    }

    @Test
    fun inboundDropsFromGalleryCrossVolumeAndSafTreeFoldersCopySafelyWithoutEisdir() {
        val h = harness()
        val mediaProvider = Robolectric.setupContentProvider(FakeFilesMediaProvider::class.java, MediaStore.AUTHORITY)
        val photo = h.file("DCIM/Camera/shot.jpg", "jpg-bytes")
        val destDir = h.dir("Imports")
        mediaProvider.seed(photo.canonicalPath, id = 910L, mimeType = "image/jpeg")

        // Gallery / Photos uses MediaStore.Images (/images/media/<id>) -> must COPY, never move out of DCIM!
        val galleryUri = Uri.parse("content://media/external/images/media/910")
        val galleryPlan = InboundDropResolver.resolve(
            ctx = h.app,
            uris = listOf(galleryUri),
            destDir = destDir.path,
            primaryStorageRoot = h.root.path,
        )
        assertTrue(galleryPlan is InboundDropPlan.LocalTransfer)
        assertFalse("Gallery image drag must copy rather than move", (galleryPlan as InboundDropPlan.LocalTransfer).move)

        // Cross-volume or remote destination must COPY rather than move even for Home Screen MediaStore.Files URIs.
        val homeFile = h.file("Home screen/slides.pdf", "pdf")
        mediaProvider.seed(homeFile.canonicalPath, id = 911L, mimeType = "application/pdf")
        val homeUri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, 911L)
        val usbPlan = InboundDropResolver.resolve(
            ctx = h.app,
            uris = listOf(homeUri),
            destDir = "/storage/ABCD-1234/Backup",
            primaryStorageRoot = h.root.path,
        )
        assertTrue(usbPlan is InboundDropPlan.LocalTransfer && !usbPlan.move)
        val smbPlan = InboundDropResolver.resolve(
            ctx = h.app,
            uris = listOf(homeUri),
            destDir = "smb://nas.local/share",
            primaryStorageRoot = h.root.path,
        )
        assertTrue(smbPlan is InboundDropPlan.LocalTransfer && !smbPlan.move)

        // Non-local SAF tree directory imports recursively without EISDIR.
        val safAuth = "com.example.cloud.saf"
        val safProvider = Robolectric.setupContentProvider(FakeSafTreeProvider::class.java, safAuth)
        val treeUri = DocumentsContract.buildTreeDocumentUri(safAuth, "root-dir")
        val dirDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "root-dir")
        safProvider.addDir("root-dir", "CloudBundle", listOf("child-a", "child-sub"))
        safProvider.addFile("child-a", "alpha.txt", "alpha-data")
        safProvider.addDir("child-sub", "Nested", listOf("child-b"))
        safProvider.addFile("child-b", "beta.txt", "beta-data")

        var importDone = false
        h.vm.handleExternalDrop(listOf(dirDocUri), destDir.path) { importDone = true }
        val importedBundle = File(destDir, "CloudBundle")
        h.until(what = "SAF tree folder imported recursively") {
            importDone && File(importedBundle, "alpha.txt").exists() && File(importedBundle, "Nested/beta.txt").exists()
        }
        assertEquals("alpha-data", File(importedBundle, "alpha.txt").readText())
        assertEquals("beta-data", File(importedBundle, "Nested/beta.txt").readText())

        // Non-tree opaque directory produces a clean error instead of raw EISDIR.
        val opaqueDirUri = Uri.parse("content://$safAuth/opaque-dir")
        h.vm.handleExternalDrop(listOf(opaqueDirUri), destDir.path)
        h.until(what = "clean error toast shown for opaque directory") {
            h.toasts().any { it.contains("Can't import folder") }
        }
        assertFalse(h.toasts().any { it.contains("EISDIR") })
    }

    @Test
    fun inboundDropResolverRejectsUntrustedFileUrisOwnProviderTraversalsSymlinksAndRoots() {
        val h = harness()
        val mediaProvider = Robolectric.setupContentProvider(FakeFilesMediaProvider::class.java, MediaStore.AUTHORITY)
        val destDir = h.dir("Target")
        val targetFile = h.file("Download/real.txt", "ok")
        val link = File(h.dir("Download"), "symlink.txt")
        Files.createSymbolicLink(link.toPath(), targetFile.toPath())

        // Untrusted file:// URI and Wayfinder's own FileProvider must never resolve to LocalTransfer.
        val fileUri = Uri.fromFile(targetFile)
        val ownFpUri = Uri.parse("content://${h.app.packageName}.fileprovider/all/Download/real.txt")
        for (bad in listOf(fileUri, ownFpUri)) {
            val plan = InboundDropResolver.resolve(h.app, listOf(bad), destDir.path, primaryStorageRoot = h.root.path)
            assertTrue("Untrusted URI $bad must not resolve to LocalTransfer", plan is InboundDropPlan.ContentImport)
        }

        // MediaStore pointing to symlink, traversal, null byte, storage root, or private app dir must be rejected.
        val privateFile = File(h.app.filesDir, "secret.db").apply { parentFile?.mkdirs(); writeText("secret") }
        mediaProvider.seed(link.path, id = 950L, mimeType = "text/plain")
        mediaProvider.seed("${h.root.path}/../etc/passwd", id = 951L, mimeType = "text/plain")
        mediaProvider.seed("${targetFile.path}\u0000.txt", id = 952L, mimeType = "text/plain")
        mediaProvider.seed(h.root.path, id = 953L, mimeType = DocumentsContract.Document.MIME_TYPE_DIR)
        mediaProvider.seed(privateFile.canonicalPath, id = 954L, mimeType = "application/octet-stream")

        for (id in 950L..954L) {
            val uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, id)
            assertNull(
                "Unsafe MediaStore row $id must never resolve to a local path",
                InboundDropResolver.resolveMediaStoreLocalPath(h.app, uri, h.root.path),
            )
        }
    }

    @Test
    fun clickingDesktopHomeScreenFolderResolvesToMainActivityWithoutManageDocuments() {
        val h = harness()
        val mediaProvider = Robolectric.setupContentProvider(FakeFilesMediaProvider::class.java, MediaStore.AUTHORITY)
        assertFalse("Standard 3P install does not hold MANAGE_DOCUMENTS", PrivilegedDocumentsAlias.hasManageDocuments(h.app))

        val homeFolder = h.dir("Home screen/Photos2026")
        val mediaUri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, 960L)
        val multiUserMediaUri = Uri.parse("content://10@media/external_primary/file/960")

        // Launcher3 launches ACTION_VIEW with content://media/external_primary/file/<id> + vnd.android.document/directory
        for (u in listOf(mediaUri, multiUserMediaUri)) {
            val viewFolderIntent = Intent(Intent.ACTION_VIEW).setDataAndType(u, DocumentsContract.Document.MIME_TYPE_DIR)
            val resolved = h.app.packageManager.queryIntentActivities(viewFolderIntent, 0)
            assertTrue(
                "MainActivity must handle desktop Home Screen folder intent for $u",
                resolved.any {
                    it.activityInfo?.packageName == h.app.packageName &&
                        it.activityInfo?.name == MainActivity::class.java.name
                },
            )
        }

        // Privileged DocumentsProvider URIs remain strictly excluded on unprivileged installs.
        val docUri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3AHome%20screen%2FPhotos2026")
        val docIntent = Intent(Intent.ACTION_VIEW).setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
        val docResolved = h.app.packageManager.queryIntentActivities(docIntent, 0)
        assertFalse(
            "Unprivileged install must still not intercept DocumentsProvider directory intents",
            docResolved.any { it.activityInfo?.packageName == h.app.packageName },
        )

        // MainActivity.resolveViewTargetPath resolves via _data...
        mediaProvider.seed(homeFolder.canonicalPath, id = 960L, mimeType = DocumentsContract.Document.MIME_TYPE_DIR)
        assertEquals(
            homeFolder.canonicalPath,
            MainActivity.resolveViewTargetPath(h.app, mediaUri, DocumentsContract.Document.MIME_TYPE_DIR, h.root.path),
        )

        // ...and also resolves via RELATIVE_PATH + DISPLAY_NAME when _data is omitted.
        val relOnlyUri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, 961L)
        mediaProvider.seedRelativeOnly(
            id = 961L,
            relativePath = "Home screen/",
            displayName = "Photos2026",
            volumeName = MediaStore.VOLUME_EXTERNAL_PRIMARY,
            mimeType = DocumentsContract.Document.MIME_TYPE_DIR,
        )
        assertEquals(
            homeFolder.canonicalPath,
            MainActivity.resolveViewTargetPath(h.app, relOnlyUri, DocumentsContract.Document.MIME_TYPE_DIR, h.root.path),
        )
    }

    @Test
    fun dragControllerExternalHoverAndHitTargetsSubfoldersAndChrome() {
        val drag = DragController()
        val parentKey = Any()
        val childKey = Any()
        val sidebarKey = Any()
        drag.register(parentKey, DropTarget("/storage/emulated/10", Rect(200f, 0f, 1000f, 800f)))
        drag.register(childKey, DropTarget("/storage/emulated/10/Documents", Rect(220f, 100f, 980f, 160f)))
        drag.register(sidebarKey, DropTarget(FsPath.TRASH_ROOT, Rect(0f, 300f, 180f, 360f)))

        drag.startExternal()
        assertTrue(drag.externalActive)
        // Smallest bounding box wins -> subfolder over enclosing parent pane.
        val hitSub = drag.hitExternal(Offset(400f, 130f))
        assertEquals("/storage/emulated/10/Documents", hitSub)
        drag.updateExternalHover(hitSub)
        assertTrue(drag.isDropHover("/storage/emulated/10/Documents"))
        assertFalse(drag.isDropHover("/storage/emulated/10"))
        assertFalse(drag.active)

        val hitTrash = drag.hitExternal(Offset(80f, 330f))
        assertEquals(FsPath.TRASH_ROOT, hitTrash)
        drag.updateExternalHover(hitTrash)
        assertTrue(drag.isDropHover(FsPath.TRASH_ROOT))

        drag.updateExternalCopyMode(true)
        assertTrue(drag.externalCopyMode)
        drag.endExternal()
        assertFalse(drag.externalActive)
        assertFalse(drag.externalCopyMode)
        assertFalse(drag.isDropHover(FsPath.TRASH_ROOT))
    }

    @Test
    fun ancestorSymlinkConfinementAndDeviceProtectedDataDirRejection() {
        val h = harness()
        val mediaProvider = Robolectric.setupContentProvider(FakeFilesMediaProvider::class.java, MediaStore.AUTHORITY)
        val thirdPartyProvider = Robolectric.setupContentProvider(FakeFilesMediaProvider::class.java, "com.other.fp")

        // Outside directory not under shared storage (/storage/ or primary root)
        val outsideDir = Files.createTempDirectory("outside-shared-").toFile()
        tempDirs += outsideDir
        val outsideSecret = File(outsideDir, "secret.txt").apply { writeText("top-secret") }

        // Symlinked ancestor directory inside shared storage pointing outside shared storage
        val downloadDir = h.dir("Download")
        val symlinkDir = File(downloadDir, "EscapedDir")
        Files.createSymbolicLink(symlinkDir.toPath(), outsideDir.toPath())
        val escapedPath = File(symlinkDir, "secret.txt").path

        assertNull(InboundDropResolver.validateLocalSharedPath(h.app, escapedPath, h.root.path))
        mediaProvider.seed(escapedPath, id = 970L, mimeType = "text/plain")
        val mediaUri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, 970L)
        assertNull(InboundDropResolver.resolveMediaStoreLocalPath(h.app, mediaUri, h.root.path))
        assertNull(
            "MainActivity.localPathForContentUri must not fall through to raw _data when MediaStore path fails confinement",
            MainActivity.localPathForContentUri(h.app, mediaUri, h.root.path),
        )

        thirdPartyProvider.seed(escapedPath, id = 1L, mimeType = "text/plain")
        val thirdPartyUri = Uri.parse("content://com.other.fp/files/1")
        assertNull(MainActivity.localPathForContentUri(h.app, thirdPartyUri, h.root.path))

        val escapedDrag = OutboundDragResolver.buildPayload(h.app, listOf(escapedPath), primaryStorageRoot = h.root.path)!!
        assertFalse(escapedDrag.hasContentUris)

        // Device-protected storage directory must also be excluded
        val prevDpsDir = h.app.applicationInfo.deviceProtectedDataDir
        val dpsDir = prevDpsDir?.let(::File) ?: Files.createTempDirectory("dps-test-").toFile().also {
            tempDirs += it
            h.app.applicationInfo.deviceProtectedDataDir = it.path
        }
        try {
            val dpsFile = File(dpsDir, "dps_secret.xml").apply {
                parentFile?.mkdirs()
                writeText("<secret/>")
            }
            tempDirs += dpsFile
            assertTrue(LocalUriResolver.isExcludedFromExternalResolution(h.app, dpsFile.canonicalPath, dpsFile.path))
            assertNull(InboundDropResolver.validateLocalSharedPath(h.app, dpsFile.path, h.root.path))
            val dpsDrag = OutboundDragResolver.buildPayload(h.app, listOf(dpsFile.path), primaryStorageRoot = h.root.path)!!
            assertFalse(dpsDrag.hasContentUris)
        } finally {
            h.app.applicationInfo.deviceProtectedDataDir = prevDpsDir
        }
    }

    @Test
    fun excludedAndroidDataObbExternalFilesTrashAndHiddenAncestorsNeverExportViaFileProvider() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val extRoot = Environment.getExternalStorageDirectory()
        val androidDataFile = File(extRoot, "Android/data/com.example.app/files/token.json").apply {
            parentFile?.mkdirs()
            writeText("{}")
        }
        val androidObbFile = File(extRoot, "Android/obb/com.example.app/main.obb").apply {
            parentFile?.mkdirs()
            writeText("obb")
        }
        val ownExtFile = File(extRoot, "Android/data/${ctx.packageName}/files/own.txt").apply {
            parentFile?.mkdirs()
            writeText("own")
        }
        val trashFile = File(extRoot, ".Wayfinder-Trash/1700000_doc/report.pdf").apply {
            parentFile?.mkdirs()
            writeText("trashed")
        }
        val hiddenAncestorFile = File(extRoot, "Download/.vault/keys.txt").apply {
            parentFile?.mkdirs()
            writeText("keys")
        }
        tempDirs += listOf(
            File(extRoot, "Android"),
            File(extRoot, ".Wayfinder-Trash"),
            File(extRoot, "Download/.vault"),
        )

        for (blocked in listOf(androidDataFile, androidObbFile, ownExtFile, trashFile, hiddenAncestorFile)) {
            val payload = OutboundDragResolver.buildPayload(ctx, listOf(blocked.path))!!
            assertFalse(
                "Excluded or Trash/hidden-ancestor path ${blocked.path} must never export content:// URIs",
                payload.hasContentUris,
            )
            assertFalse(payload.desktopHomeScreenCompatible)
            assertEquals(0, payload.dragFlags())
        }
    }

    @Test
    fun manageDocumentsChecksDocumentWriteFlagsAndPrewarmServesUiThreadWithZeroQueries() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val safAuth = "com.example.ro.saf"
        val safProvider = Robolectric.setupContentProvider(FakeSafTreeProvider::class.java, safAuth)
        val treeUri = DocumentsContract.buildTreeDocumentUri(safAuth, "mount-root")
        safProvider.addFile("mount-root/ro.pdf", "ro.pdf", "readonly", flags = 0)
        safProvider.addFile(
            "mount-root/rw.pdf",
            "rw.pdf",
            "writable",
            flags = DocumentsContract.Document.FLAG_SUPPORTS_WRITE,
        )
        val mount = SafMount(id = "rom1", uri = treeUri.toString(), label = "Mount")

        OutboundDragResolver.manageDocumentsOverride = true
        val roPayload = OutboundDragResolver.buildPayload(
            ctx = ctx,
            paths = listOf("saf://rom1/ro.pdf"),
            safMounts = listOf(mount),
        )!!
        assertTrue(roPayload.hasContentUris)
        assertFalse("Read-only DocumentsProvider document must not set DRAG_FLAG_GLOBAL_URI_WRITE", roPayload.allWritable)
        assertEquals(
            View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_OPAQUE or View.DRAG_FLAG_GLOBAL_URI_READ,
            roPayload.dragFlags(),
        )

        val rwPayload = OutboundDragResolver.buildPayload(
            ctx = ctx,
            paths = listOf("saf://rom1/rw.pdf"),
            safMounts = listOf(mount),
        )!!
        assertTrue(rwPayload.hasContentUris)
        assertTrue(rwPayload.allWritable)
        assertTrue((rwPayload.dragFlags() and View.DRAG_FLAG_GLOBAL_URI_WRITE) != 0)
        OutboundDragResolver.manageDocumentsOverride = null

        // Prewarm off main thread -> UI-thread buildPayload(preferCache=true, allowBlockingIpc=false) issues 0 MediaStore queries
        val mediaProvider = Robolectric.setupContentProvider(FakeFilesMediaProvider::class.java, MediaStore.AUTHORITY)
        val workDir = File(Environment.getExternalStorageDirectory(), "Download/PrewarmDrag").apply { mkdirs() }
        tempDirs += workDir
        val f1 = File(workDir, "one.txt").apply { writeText("1") }
        val f2 = File(workDir, "two.txt").apply { writeText("2") }
        mediaProvider.seed(f1.canonicalPath, id = 981L, mimeType = "text/plain")
        mediaProvider.seed(f2.canonicalPath, id = 982L, mimeType = "text/plain")

        OutboundDragResolver.prewarm(ctx, listOf(f1.path, f2.path))
        mediaProvider.queryCount.set(0)
        val cachedPayload = OutboundDragResolver.buildPayload(
            ctx = ctx,
            paths = listOf(f1.path, f2.path),
            preferCache = true,
            allowBlockingIpc = false,
        )!!
        assertEquals(0, mediaProvider.queryCount.get())
        assertTrue(cachedPayload.hasContentUris)
        assertTrue(cachedPayload.desktopHomeScreenCompatible)
        assertEquals(2, cachedPayload.clipData.itemCount)
    }

    @Test
    fun failedImportsCleanUpPartialFilesAndFoldersAndDropTargetsRejectInvalidRoots() {
        val h = harness()
        // 1. LocalFileSystem.openOutput implements AbortableOutputStream and deletes partial file on abort()
        val lfs = com.droid.wayfinder.data.LocalFileSystem()
        val partialFile = File(h.dir("PartialTest"), "half.bin")
        val out = lfs.openOutput(partialFile.path)
        assertTrue(out is com.droid.wayfinder.data.AbortableOutputStream)
        out.write(byteArrayOf(1, 2, 3, 4))
        (out as com.droid.wayfinder.data.AbortableOutputStream).abort()
        out.close()
        assertFalse("Aborted local output stream must delete partial file", partialFile.exists())

        // 2. Failing mid-tree SAF folder import deletes partially created destination folder
        val safAuth = "com.example.fail.saf"
        val safProvider = Robolectric.setupContentProvider(FakeSafTreeProvider::class.java, safAuth)
        val treeUri = DocumentsContract.buildTreeDocumentUri(safAuth, "broken-root")
        val dirDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, "broken-root")
        safProvider.addDir("broken-root", "BrokenBundle", listOf("ok-child", "bad-child"))
        safProvider.addFile("ok-child", "good.txt", "good-bytes")
        safProvider.addFile("bad-child", "corrupt.txt", "boom", failOnOpen = true)

        val destDir = h.dir("CleanTarget")
        var done = false
        h.vm.handleExternalDrop(listOf(dirDocUri), destDir.path) { done = true }
        h.until(what = "failing SAF folder import finished and cleaned up partial directory") {
            done
        }
        assertFalse(
            "Partially imported folder must be deleted when a nested read fails",
            File(destDir, "BrokenBundle").exists(),
        )

        // 3. External drop target validation rejects virtual collections, Trash paths, archives, and bare SMB hosts
        assertFalse(InboundDropResolver.isAcceptableExternalDropTarget(FsPath.TRASH_ROOT))
        assertFalse(InboundDropResolver.isAcceptableExternalDropTarget(FsPath.STARRED_ROOT))
        assertFalse(InboundDropResolver.isAcceptableExternalDropTarget(FsPath.RECENTS_ROOT))
        assertFalse(InboundDropResolver.isAcceptableExternalDropTarget(FsPath.SMB_ROOT))
        assertFalse(InboundDropResolver.isAcceptableExternalDropTarget("tag://Urgent"))
        assertFalse(InboundDropResolver.isAcceptableExternalDropTarget("/storage/emulated/0/.Wayfinder-Trash"))
        assertFalse(InboundDropResolver.isAcceptableExternalDropTarget("/storage/emulated/0/.Wayfinder-Trash/slot1"))
        assertFalse(InboundDropResolver.isAcceptableExternalDropTarget("smb://nas.local"))
        assertFalse(InboundDropResolver.isAcceptableExternalDropTarget("smb://nas.local/"))
        assertFalse(InboundDropResolver.isAcceptableExternalDropTarget("/storage/emulated/0/a.zip!/sub"))

        assertTrue(InboundDropResolver.isAcceptableExternalDropTarget(FsPath.PHONE_ROOT))
        assertTrue(InboundDropResolver.isAcceptableExternalDropTarget("/storage/emulated/0/Documents"))
        assertTrue(InboundDropResolver.isAcceptableExternalDropTarget("smb://nas.local/media"))
        assertTrue(InboundDropResolver.isAcceptableCrossWindowDropTarget(FsPath.TRASH_ROOT))
        assertTrue(InboundDropResolver.isAcceptableCrossWindowDropTarget(FsPath.STARRED_ROOT))
        assertTrue(InboundDropResolver.isAcceptableCrossWindowDropTarget("tag://Urgent"))
        assertFalse(InboundDropResolver.isAcceptableCrossWindowDropTarget("/storage/emulated/0/.Wayfinder-Trash/slot1"))
        assertFalse(InboundDropResolver.isAcceptableCrossWindowDropTarget("smb://nas.local"))
    }

    @Test
    fun outboundHomeScreenDragEmitsClipperSrcParentForAtomicFolderMoveAndPreservesCacheAcrossRootAliases() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val mediaProvider = Robolectric.setupContentProvider(FakeFilesMediaProvider::class.java, MediaStore.AUTHORITY)
        val extRoot = Environment.getExternalStorageDirectory()
        val downloadDir = File(extRoot, "Download/AtomicMoveTest").apply { mkdirs() }
        val otherDir = File(extRoot, "Documents/AtomicMoveOther").apply { mkdirs() }
        tempDirs += downloadDir
        tempDirs += otherDir

        val folderA = File(downloadDir, "BigProjectFolder").apply { mkdirs() }
        File(folderA, "nested.txt").apply { writeText("payload") }
        val fileB = File(downloadDir, "readme.md").apply { writeText("notes") }
        val otherFolder = File(otherDir, "SeparateParent").apply { mkdirs() }

        // 1. Prewarm BEFORE folderA is indexed in MediaStore must NOT poison the cache with null.
        OutboundDragResolver.prewarm(
            ctx = ctx,
            paths = listOf(folderA.path, fileB.path),
            primaryStorageRoot = extRoot.path,
        )

        // Now MediaStore indexes folderA (via RELATIVE_PATH only, modeling user-10 mount-prefix alias) and fileB.
        mediaProvider.seedRelativeOnly(
            id = 9101L,
            relativePath = "Download/AtomicMoveTest/",
            displayName = "BigProjectFolder",
            volumeName = MediaStore.VOLUME_EXTERNAL_PRIMARY,
            mimeType = null,
        )
        mediaProvider.seed(fileB.canonicalPath, id = 9102L, mimeType = "text/markdown")
        mediaProvider.seed(otherFolder.canonicalPath, id = 9103L, mimeType = null)

        // UI-thread drag (preferCache = true, allowBlockingIpc = false) resolves folderA via RELATIVE_PATH fallback
        // and populates clipper:srcParent + clipper:opType = MOVE so DocumentsUI MoveJob performs an atomic rename.
        val movePayload = OutboundDragResolver.buildPayload(
            ctx = ctx,
            paths = listOf(folderA.path, fileB.path),
            preferCache = true,
            allowBlockingIpc = false,
            initialCopyMode = false,
        )!!
        assertTrue(movePayload.desktopHomeScreenCompatible)
        assertEquals(2, movePayload.clipData.itemCount)
        val moveExtras = movePayload.clipData.description.extras!!
        assertEquals("", moveExtras.getString(OutboundDragResolver.LAUNCHER_HOME_SCREEN_DRAG_EXTRA_KEY))
        assertEquals(
            InboundDropResolver.DOCS_UI_OP_MOVE,
            moveExtras.getInt(InboundDropResolver.CLIPPER_OP_TYPE_EXTRA),
        )
        val expectedSrcParent = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:Download/AtomicMoveTest",
        ).toString()
        assertEquals(expectedSrcParent, moveExtras.getString(OutboundDragResolver.CLIPPER_SRC_PARENT_EXTRA))

        // 2. Subsequent UI-thread drag with a different primaryStorageRoot alias hits the in-memory cache with 0 queries,
        // and initialCopyMode = true flips clipper:opType to COPY.
        val queriesBefore = mediaProvider.queryCount.get()
        val copyPayload = OutboundDragResolver.buildPayload(
            ctx = ctx,
            paths = listOf(folderA.path),
            primaryStorageRoot = "${extRoot.path}/",
            preferCache = true,
            allowBlockingIpc = false,
            initialCopyMode = true,
        )!!
        assertEquals(queriesBefore, mediaProvider.queryCount.get())
        assertEquals(
            InboundDropResolver.DOCS_UI_OP_COPY,
            copyPayload.clipData.description.extras!!.getInt(InboundDropResolver.CLIPPER_OP_TYPE_EXTRA),
        )

        // 3. Multi-parent selection omits clipper:srcParent while keeping clipper:opType.
        val mixedParentPayload = OutboundDragResolver.buildPayload(
            ctx = ctx,
            paths = listOf(folderA.path, otherFolder.path),
        )!!
        assertTrue(mixedParentPayload.desktopHomeScreenCompatible)
        assertNull(
            mixedParentPayload.clipData.description.extras!!.getString(OutboundDragResolver.CLIPPER_SRC_PARENT_EXTRA),
        )
    }

    @Test
    fun inboundDropSkipsUngrantedUrisAndRefusesMoveWithoutWritePermission() {
        val h = harness()
        val mediaProvider = Robolectric.setupContentProvider(FakeFilesMediaProvider::class.java, MediaStore.AUTHORITY)
        val destDir = h.dir("DropDest")
        val homeFile = h.file("Home screen/protected.txt", "secret")
        val uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY, 951L)
        mediaProvider.seed(homeFile.canonicalPath, id = 951L, mimeType = "text/plain")

        // (a) Ungranted URI (READ denied) is dropped/skipped completely (empty ContentImport).
        InboundDropResolver.uriGrantCheckOverride = { _, _, _ -> false }
        val deniedPlan = InboundDropResolver.resolve(
            ctx = h.app,
            uris = listOf(uri),
            destDir = destDir.path,
            primaryStorageRoot = h.root.path,
        )
        assertTrue(deniedPlan is InboundDropPlan.ContentImport)
        assertTrue(
            "Ungranted URI must not resolve locally or appear in ContentImport",
            (deniedPlan as InboundDropPlan.ContentImport).items.isEmpty(),
        )

        // (b) Read-only URI (READ granted, WRITE denied) must resolve with move = false even if
        // untrusted ClipDescription supplies clipper:opType = DOCS_UI_OP_MOVE.
        InboundDropResolver.uriGrantCheckOverride = { _, _, mode ->
            (mode and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0 &&
                (mode and Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == 0
        }
        val moveClaimDesc = ClipDescription("", arrayOf("text/plain")).apply {
            extras = PersistableBundle().apply {
                putInt(InboundDropResolver.CLIPPER_OP_TYPE_EXTRA, InboundDropResolver.DOCS_UI_OP_MOVE)
            }
        }
        val readOnlyPlan = InboundDropResolver.resolve(
            ctx = h.app,
            uris = listOf(uri),
            destDir = destDir.path,
            clipDescription = moveClaimDesc,
            ctrlPressed = false,
            primaryStorageRoot = h.root.path,
        )
        assertTrue(readOnlyPlan is InboundDropPlan.LocalTransfer)
        assertFalse(
            "Read-only URI must never move even when clipper:opType claims MOVE",
            (readOnlyPlan as InboundDropPlan.LocalTransfer).move,
        )

        // (c) Gallery URI remains copy-only even when READ+WRITE are granted and clipper:opType claims MOVE.
        InboundDropResolver.uriGrantCheckOverride = { _, _, _ -> true }
        val galleryUri = Uri.parse("content://media/external/images/media/951")
        val galleryMoveClaim = InboundDropResolver.resolve(
            ctx = h.app,
            uris = listOf(galleryUri),
            destDir = destDir.path,
            clipDescription = moveClaimDesc,
            ctrlPressed = false,
            primaryStorageRoot = h.root.path,
        )
        assertTrue(galleryMoveClaim is InboundDropPlan.LocalTransfer)
        assertFalse(
            "Gallery URI must not move when clipper:opType claims MOVE",
            (galleryMoveClaim as InboundDropPlan.LocalTransfer).move,
        )
    }

    /** Fake MediaProvider supporting batched `_data IN (...)` and single-item ID queries. */
    class FakeFilesMediaProvider : ContentProvider() {
        data class Row(
            val id: Long,
            val dataPath: String?,
            val mimeType: String?,
            val relativePath: String? = null,
            val displayName: String? = null,
            val volumeName: String? = MediaStore.VOLUME_EXTERNAL_PRIMARY,
        )

        private val rows = mutableListOf<Row>()
        val queryCount = AtomicInteger(0)

        fun seed(dataPath: String, id: Long, mimeType: String?) {
            rows.removeAll { it.id == id }
            rows += Row(id = id, dataPath = dataPath, mimeType = mimeType, displayName = File(dataPath).name)
        }

        fun seedRelativeOnly(
            id: Long,
            relativePath: String,
            displayName: String,
            volumeName: String,
            mimeType: String?,
        ) {
            rows.removeAll { it.id == id }
            rows += Row(
                id = id,
                dataPath = null,
                mimeType = mimeType,
                relativePath = relativePath,
                displayName = displayName,
                volumeName = volumeName,
            )
        }

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            queryCount.incrementAndGet()
            val cols = projection ?: arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DATA,
                MediaStore.Files.FileColumns.MIME_TYPE,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.VOLUME_NAME,
            )
            val idFromUri = uri.lastPathSegment?.toLongOrNull()
            val argSet = selectionArgs?.toSet().orEmpty()
            val matched = when {
                idFromUri != null -> rows.filter { it.id == idFromUri }
                selection?.contains(MediaStore.Files.FileColumns.RELATIVE_PATH) == true -> {
                    rows.filter { r ->
                        r.volumeName in argSet && r.relativePath in argSet && r.displayName in argSet
                    }
                }
                argSet.isEmpty() -> rows
                else -> rows.filter { it.dataPath != null && it.dataPath in argSet }
            }
            return MatrixCursor(cols).apply {
                for (r in matched) {
                    addRow(
                        cols.map<String, Any?> { col ->
                            when (col) {
                                MediaStore.Files.FileColumns._ID -> r.id
                                MediaStore.Files.FileColumns.DATA -> r.dataPath
                                MediaStore.Files.FileColumns.MIME_TYPE -> r.mimeType
                                MediaStore.MediaColumns.RELATIVE_PATH -> r.relativePath
                                MediaStore.MediaColumns.DISPLAY_NAME -> r.displayName
                                MediaStore.MediaColumns.VOLUME_NAME -> r.volumeName
                                else -> null
                            }
                        }.toTypedArray(),
                    )
                }
            }
        }

        override fun getType(uri: Uri): String? {
            val id = uri.lastPathSegment?.toLongOrNull() ?: return null
            return rows.firstOrNull { it.id == id }?.mimeType
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    /** Fake SAF DocumentsProvider supporting nested directory trees and opaque non-tree directories. */
    class FakeSafTreeProvider : ContentProvider() {
        private data class Entry(
            val id: String,
            val name: String,
            val mimeType: String,
            val content: String? = null,
            val children: List<String> = emptyList(),
            val flags: Int = 0,
            val failOnOpen: Boolean = false,
        )

        private val entries = LinkedHashMap<String, Entry>()

        fun addDir(id: String, name: String, childIds: List<String>, flags: Int = 0) {
            entries[id] = Entry(id, name, DocumentsContract.Document.MIME_TYPE_DIR, children = childIds, flags = flags)
        }

        fun addFile(id: String, name: String, content: String, flags: Int = 0, failOnOpen: Boolean = false) {
            entries[id] = Entry(id, name, "text/plain", content = content, flags = flags, failOnOpen = failOnOpen)
        }

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val cols = projection ?: arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_FLAGS,
                OpenableColumns.DISPLAY_NAME,
            )
            if (uri.lastPathSegment == "opaque-dir") {
                return MatrixCursor(cols).apply {
                    addRow(
                        cols.map<String, Any?> { col ->
                            when (col) {
                                DocumentsContract.Document.COLUMN_DISPLAY_NAME, OpenableColumns.DISPLAY_NAME -> "OpaqueFolder"
                                DocumentsContract.Document.COLUMN_MIME_TYPE -> DocumentsContract.Document.MIME_TYPE_DIR
                                else -> null
                            }
                        }.toTypedArray(),
                    )
                }
            }
            val isChildren = uri.pathSegments.lastOrNull() == "children"
            val docId = if (isChildren) {
                uri.pathSegments.getOrNull(uri.pathSegments.size - 2)
            } else {
                runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            }
            val items = if (isChildren) {
                entries[docId]?.children?.mapNotNull { entries[it] }.orEmpty()
            } else {
                listOfNotNull(entries[docId])
            }
            return MatrixCursor(cols).apply {
                for (e in items) {
                    addRow(
                        cols.map<String, Any?> { col ->
                            when (col) {
                                DocumentsContract.Document.COLUMN_DOCUMENT_ID -> e.id
                                DocumentsContract.Document.COLUMN_DISPLAY_NAME, OpenableColumns.DISPLAY_NAME -> e.name
                                DocumentsContract.Document.COLUMN_MIME_TYPE -> e.mimeType
                                DocumentsContract.Document.COLUMN_FLAGS -> e.flags
                                else -> null
                            }
                        }.toTypedArray(),
                    )
                }
            }
        }

        override fun getType(uri: Uri): String? {
            if (uri.lastPathSegment == "opaque-dir") return DocumentsContract.Document.MIME_TYPE_DIR
            val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
            return entries[docId]?.mimeType
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val docId = DocumentsContract.getDocumentId(uri)
            val entry = entries[docId] ?: throw java.io.FileNotFoundException(docId)
            if (entry.failOnOpen) throw java.io.FileNotFoundException("Simulated read failure for $docId")
            val tmp = File.createTempFile("saf-test-", ".tmp")
            tmp.deleteOnExit()
            tmp.writeText(entry.content.orEmpty())
            return ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }
}
