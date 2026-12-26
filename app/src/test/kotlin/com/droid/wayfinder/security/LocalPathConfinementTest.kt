// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import android.app.Application
import android.net.Uri
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import com.droid.wayfinder.AppShortcutSync
import com.droid.wayfinder.WayfinderFileProvider
import com.droid.wayfinder.data.DirectoryIndex
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.GooglebookEcosystem
import com.droid.wayfinder.data.InboundDropResolver
import com.droid.wayfinder.data.LiveFolderWatchPlanner
import com.droid.wayfinder.data.MediaWatchCollection
import com.droid.wayfinder.data.PickerMode
import com.droid.wayfinder.data.PickerRequest
import com.droid.wayfinder.data.RenamePlan
import com.droid.wayfinder.data.TrashManager
import com.droid.wayfinder.data.ZipFileSystem
import com.droid.wayfinder.qa.VmHarness
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.TabState
import com.droid.wayfinder.ui.UiEvent
import com.droid.wayfinder.widget.CollectionWidgetItemsLoader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Regression tests for local path, Trash, archive, widget, and transfer confinement. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalPathConfinementTest {

    private val harnesses = mutableListOf<VmHarness>()

    private fun harness() = VmHarness().also { harnesses += it }

    @After
    fun tearDown() {
        harnesses.forEach { it.close() }
        harnesses.clear()
    }

    @Test
    fun isOwnFileProviderHandlesUserIdPrefixAndCase() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pkg = app.packageName
        assertTrue(InboundDropResolver.isOwnFileProvider(app, Uri.parse("content://$pkg.fileprovider/remote/a.txt")))
        assertTrue(InboundDropResolver.isOwnFileProvider(app, Uri.parse("content://0@$pkg.fileprovider/remote/a.txt")))
        assertTrue(InboundDropResolver.isOwnFileProvider(app, Uri.parse("content://10@${pkg.uppercase()}.FILEPROVIDER/zip/a.txt")))
        assertFalse(InboundDropResolver.isOwnFileProvider(app, Uri.parse("content://com.other.app.fileprovider/doc/1")))
        assertFalse(InboundDropResolver.isOwnFileProvider(app, Uri.parse("file:///data/user/0/$pkg/files/secret")))
    }

    @Test
    fun trashAndRestrictedAndroidPathsMatchCaseInsensitively() {
        assertTrue(DirectoryIndex.hasRestrictedAndroidAppSegment("/storage/emulated/0/android/data/com.foo/a.txt"))
        assertTrue(DirectoryIndex.hasRestrictedAndroidAppSegment("/storage/emulated/0/ANDROID/OBB/com.foo/main.obb"))
        assertTrue(TrashManager.isTrashSegmentPath("/storage/emulated/0/.wayfinder-trash/123/a.txt"))
        assertTrue(TrashManager.isTrashSegmentPath("/storage/emulated/0/.WAYFINDER-TRASH/123/a.txt"))
        assertFalse(DirectoryIndex.isIndexablePath("/storage/emulated/0/.wayfinder-trash/123"))
        assertFalse(DirectoryIndex.isIndexablePath("/storage/emulated/0/android/data/com.foo"))
        assertFalse(
            LiveFolderWatchPlanner.matchesMediaCollection(
                dirPath = "/storage/emulated/0/.wayfinder-trash/123",
                collection = MediaWatchCollection.Downloads,
                localRoots = listOf("/storage/emulated/0"),
                trashDir = "/storage/emulated/0/.Wayfinder-Trash",
            ),
        )
        assertFalse(InboundDropResolver.isAcceptableExternalDropTarget("/storage/emulated/0/.wayfinder-trash"))
        assertFalse(InboundDropResolver.isAcceptableExternalDropTarget("/storage/emulated/0/android/data/com.foo"))
        assertFalse(InboundDropResolver.isAcceptableExternalDropTarget("/data/user/0/com.droid.wayfinder/files"))
        assertFalse(InboundDropResolver.isAcceptableExternalDropTarget("/storage/emulated/0/cache/view-archive/x"))
    }

    @Test
    fun stagedViewArchiveRejectsTraversalAndSymlinks() {
        val h = harness()
        val stagedDir = File(h.app.cacheDir, "view-archive").apply { mkdirs() }
        val legitZip = File(stagedDir, "ok.zip").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x05, 0x06)) }
        val outsideDir = File(h.app.cacheDir, "remote-open").apply { mkdirs() }
        val outsideZip = File(outsideDir, "secret.zip").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x05, 0x06)) }
        val symZip = File(stagedDir, "link.zip")
        Files.createSymbolicLink(symZip.toPath(), outsideZip.toPath())

        assertTrue(h.vm.isStagedViewArchiveZip("${legitZip.path}!"))
        assertFalse(
            "Traversal via .. out of view-archive must be rejected",
            h.vm.isStagedViewArchiveZip("${stagedDir.path}/../remote-open/secret.zip!"),
        )
        assertFalse(
            "Symlinked zip inside view-archive must be rejected",
            h.vm.isStagedViewArchiveZip("${symZip.path}!"),
        )
    }

    @Test
    fun tarOpenInputSkipsSymlinkEntriesWithMatchingName() {
        val dir = Files.createTempDirectory("wf-tar-sec").toFile()
        try {
            // Valid .tar.gz with a symlink entry sharing the name of a regular file.
            val tarGz = File(dir, "mixed.tar.gz")
            FileOutputStream(tarGz).use { fos ->
                GzipCompressorOutputStream(fos).use { gzos ->
                    TarArchiveOutputStream(gzos).use { tos ->
                        val sym = TarArchiveEntry("note.txt", org.apache.commons.compress.archivers.tar.TarConstants.LF_SYMLINK)
                        sym.linkName = "/etc/passwd"
                        tos.putArchiveEntry(sym)
                        tos.closeArchiveEntry()

                        val payload = "regular-body".toByteArray()
                        val reg = TarArchiveEntry("note.txt")
                        reg.size = payload.size.toLong()
                        tos.putArchiveEntry(reg)
                        tos.write(payload)
                        tos.closeArchiveEntry()
                    }
                }
            }
            val zfs = ZipFileSystem()
            val body = zfs.openInput("${tarGz.path}!/note.txt").bufferedReader().use { it.readText() }
            assertEquals("regular-body", body)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun importExternalUrisIgnoresFileAndOwnFileProviderUris() {
        val h = harness()
        val dest = h.dir("ImportTarget")
        h.vm.navigate(dest.path)
        h.until(what = "navigate to ImportTarget") { h.vm.state.value.active.path == dest.path }

        val privateSecret = File(h.app.filesDir, "secret.txt").apply { writeText("top-secret") }
        val pkg = h.app.packageName
        h.vm.importExternalUrisToDownloads(
            listOf(
                Uri.fromFile(privateSecret),
                Uri.parse("content://$pkg.fileprovider/remote/secret.txt"),
                Uri.parse("content://10@$pkg.fileprovider/zip/secret.txt"),
            ),
        )
        assertTrue("No files should be imported from rejected URIs", dest.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun trashManagerDotDotCollapseRootSymlinkAndEmptyFailureToast() {
        val h = harness()
        val trashDir = File(h.root, ".Wayfinder-Trash")
        val tm = TrashManager(trashDir, allowedRoots = listOf(h.root.path))

        assertTrue(tm.isInTrash("${h.root.path}/sub/../.Wayfinder-Trash/slot/a.txt"))
        assertTrue(tm.isInTrash("${h.root.path}/sub/../.wayfinder-trash/slot/a.txt"))

        val victimDir = h.dir("VictimOutsideTrash")
        val victimFile = File(victimDir, "keep.txt").apply { writeText("intact") }
        trashDir.deleteRecursively()
        Files.createSymbolicLink(trashDir.toPath(), victimDir.toPath())

        // TrashManager.empty() refuses symlinked Trash root and throws IOException.
        try {
            tm.empty()
            fail("empty() must throw on symlinked Trash root")
        } catch (_: IOException) {}
        assertTrue("Victim file must remain intact", victimFile.exists())

        // BrowserViewModel.emptyTrash() surfaces the error toast instead of "Trash emptied".
        val toasts = mutableListOf<String>()
        val collectJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            h.vm.events.collect { ev ->
                if (ev is UiEvent.Toast) toasts += ev.message
            }
        }
        try {
            h.vm.emptyTrash()
            h.until(what = "emptyTrash error toast") { toasts.isNotEmpty() }
            assertFalse(
                "Error path must not display Trash emptied toast",
                toasts.any { it.contains("Trash emptied", ignoreCase = true) },
            )
            assertTrue("Victim file must remain intact after emptyTrash()", victimFile.exists())
        } finally {
            collectJob.cancel()
        }
    }

    @Test
    fun stagedArchiveBreadcrumbsHidePrivateAncestorsAndListForColumnBlocksPrivatePaths() = runBlocking {
        val h = harness()
        val stagedDir = File(h.app.cacheDir, "view-archive/req-1").apply { mkdirs() }
        val zipFile = File(stagedDir, "report.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("docs/readme.txt"))
            zos.write("hello".toByteArray())
            zos.closeEntry()
        }
        val crumbs = FsPath.breadcrumbs("${zipFile.path}!/docs", mapOf(h.root.path to "Internal storage"))
        assertEquals(listOf("report.zip", "docs"), crumbs.map { it.first })
        assertTrue("Breadcrumbs must not expose cacheDir ancestor", crumbs.none { it.second == stagedDir.path })

        val privateSub = File(h.app.filesDir, "private_col").apply {
            mkdirs()
            File(this, "secret.txt").writeText("hidden")
        }
        assertTrue(
            "listForColumn must return empty for private app directory",
            h.vm.listForColumn(privateSub.path).isEmpty(),
        )
    }

    @Test
    fun symlinkDepthCapFailsClosedInBrowserViewModel() {
        val h = harness()
        val deepPath = h.root.path + "/" + (1..(FsPath.MAX_DEPTH + 10)).joinToString("/") { "d$it" }
        assertTrue(
            "Paths deeper than FsPath.MAX_DEPTH must be treated as unsafe to expose",
            h.vm.isUnsafeToExpose(deepPath),
        )
    }

    @Test
    fun mutatorsPickerAndSearchRejectPrivateSymlinkAndTrashPaths() = runBlocking {
        val h = harness()
        val privateDir = File(h.app.filesDir, "priv_target").apply { mkdirs() }
        val privateFile = File(privateDir, "secret.txt").apply { writeText("secret") }
        val symToPrivate = File(h.root, "sym_priv")
        Files.createSymbolicLink(symToPrivate.toPath(), privateDir.toPath())
        val symFileToPrivate = File(h.root, "sym_secret.txt")
        Files.createSymbolicLink(symFileToPrivate.toPath(), privateFile.toPath())

        // canPickFolder rejects private, symlinked, and trashed folders.
        assertFalse(h.vm.canPickFolder(privateDir.path))
        assertFalse(h.vm.canPickFolder(symToPrivate.path))
        assertFalse(h.vm.canPickFolder(File(h.root, ".wayfinder-trash/1/dir").path))

        // isDirectlyServableByFileProvider rejects trashed and symlinked files.
        val trashFile = File(h.root, ".wayfinder-trash/1/deleted.txt").apply {
            parentFile?.mkdirs()
            writeText("trashed")
        }
        assertFalse(h.vm.isDirectlyServableByFileProvider(trashFile.path))
        assertFalse(h.vm.isDirectlyServableByFileProvider(symFileToPrivate.path))
        assertFalse(h.vm.isDirectlyServableByFileProvider(privateFile.path))

        // Force tab to symlinked directory and verify createItem, rename, batchRename, duplicate, compress refuse.
        val stateField = BrowserViewModel::class.java.getDeclaredField("_state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val stateFlow = stateField.get(h.vm) as MutableStateFlow<com.droid.wayfinder.ui.AppState>
        val cur = stateFlow.value
        val activeId = cur.activeId
        val forcedEntry = FileEntry(path = File(symToPrivate, "secret.txt").path, name = "secret.txt", isDir = false, size = 6L, modified = 1L)
        stateFlow.value = cur.copy(
            tabs = cur.tabs.map { t: TabState ->
                if (t.id == activeId) {
                    t.copy(path = symToPrivate.path, entries = listOf(forcedEntry), selection = setOf(forcedEntry.path))
                } else t
            },
            picker = PickerRequest(mode = PickerMode.CreateDocument, mimeTypes = listOf("text/plain"), suggestedName = "created.txt"),
            createFileName = "created.txt",
        )

        h.vm.createItem("injected.txt", folder = false)
        h.vm.rename(forcedEntry.path, "renamed.txt")
        h.vm.batchRename(symToPrivate.path, listOf(RenamePlan("secret.txt", "batch.txt", conflict = null)))
        h.vm.duplicate()
        h.vm.compress(listOf(forcedEntry.path), "dump.zip")
        h.vm.confirmCreateDocument()

        h.until(what = "ops settled") { h.vm.state.value.ops.isEmpty() }
        assertFalse(File(privateDir, "injected.txt").exists())
        assertFalse(File(privateDir, "renamed.txt").exists())
        assertFalse(File(privateDir, "batch.txt").exists())
        assertFalse(File(privateDir, "secret copy.txt").exists())
        assertFalse(File(privateDir, "dump.zip").exists())
        assertFalse(File(privateDir, "created.txt").exists())
        assertTrue(privateFile.exists())
    }

    @Test
    fun googlebookSnippetGuardRejectsSymlinksTrashAndRestrictedAndroidDirs() {
        val dir = Files.createTempDirectory("wf-snippet-sec").toFile()
        try {
            val realFile = File(dir, "normal.txt").apply { writeText("hello world snippet") }
            val symFile = File(dir, "sym.txt")
            Files.createSymbolicLink(symFile.toPath(), realFile.toPath())

            val trashFile = File(dir, ".wayfinder-trash/1/deleted.txt").apply {
                parentFile?.mkdirs()
                writeText("trashed secret")
            }
            val androidDataFile = File(dir, "Android/data/com.foo/secret.txt").apply {
                parentFile?.mkdirs()
                writeText("app private")
            }

            assertTrue(
                GooglebookEcosystem.matchesSearchQuery(
                    FileEntry(path = realFile.path, name = realFile.name, isDir = false, size = realFile.length(), modified = 1L),
                    "snippet",
                ),
            )
            assertFalse(
                "Symlink file must not be read for search snippet",
                GooglebookEcosystem.matchesSearchQuery(
                    FileEntry(path = symFile.path, name = symFile.name, isDir = false, size = realFile.length(), modified = 1L),
                    "snippet",
                ),
            )
            assertFalse(
                "Trashed file must not be read for search snippet",
                GooglebookEcosystem.matchesSearchQuery(
                    FileEntry(path = trashFile.path, name = trashFile.name, isDir = false, size = trashFile.length(), modified = 1L),
                    "trashed",
                ),
            )
            assertFalse(
                "/Android/data file must not be read for search snippet",
                GooglebookEcosystem.matchesSearchQuery(
                    FileEntry(path = androidDataFile.path, name = androidDataFile.name, isDir = false, size = androidDataFile.length(), modified = 1L),
                    "private",
                ),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun wayfinderFileProviderDeleteRejectsReadOnlyStagedSegments() {
        val provider = WayfinderFileProvider()
        for (segment in listOf("remote", "zip", "picker")) {
            val uri = Uri.parse("content://com.droid.wayfinder.fileprovider/$segment/sub/file.txt")
            try {
                provider.delete(uri, null, null)
                fail("delete() should reject staged cache segment '$segment'")
            } catch (_: SecurityException) {}
        }
    }

    @Test
    fun appShortcutSyncDocPinValidationRejectsMalformedAndTraversalPaths() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertTrue(AppShortcutSync.isValidRemotePin(app, "doc://com.android.externalstorage.documents/primary:Documents"))
        assertFalse(AppShortcutSync.isValidRemotePin(app, "doc:///primary:Documents"))
        assertFalse(AppShortcutSync.isValidRemotePin(app, "doc://com.android.externalstorage.documents/"))
        assertFalse(AppShortcutSync.isValidRemotePin(app, "doc://com.android.externalstorage.documents/a/../b"))
        assertFalse(AppShortcutSync.isValidRemotePin(app, "doc://com.android.externalstorage.documents/./a"))
    }

    @Test
    fun collectionWidgetItemsLoaderRejectsRestrictedAndroidAndCaseInsensitiveTrash() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory()
        assertFalse(
            CollectionWidgetItemsLoader.isSafeLocalPath(
                app,
                File(root, "Android/data/com.foo/a.txt").path,
                root.path,
                listOf(root.path),
            ),
        )
        assertFalse(
            CollectionWidgetItemsLoader.isSafeLocalPath(
                app,
                File(root, ".wayfinder-trash/1/a.txt").path,
                root.path,
                listOf(root.path),
            ),
        )
    }
}
