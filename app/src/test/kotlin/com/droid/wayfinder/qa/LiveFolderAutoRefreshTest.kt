// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.provider.MediaStore
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.AndroidFileObserverFactory
import com.droid.wayfinder.data.DirWatchHandle
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileRepository
import com.droid.wayfinder.data.FileSystem
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.LocalDirObserverFactory
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class LiveFolderAutoRefreshTest {

    private var harness: VmHarness? = null

    @Before
    fun setUp() {
        MainActivity.hasAccessOverride = { true }
        FileRepository.localTestOverride = null
        FileRepository.schemeTestOverrides.clear()
        FakeMediaStoreProvider.reset()
        Robolectric.setupContentProvider(FakeMediaStoreProvider::class.java, MediaStore.AUTHORITY)
    }

    @After
    fun tearDown() {
        harness?.close()
        harness = null
        FileRepository.localTestOverride = null
        FileRepository.schemeTestOverrides.clear()
        MainActivity.hasAccessOverride = null
        FakeMediaStoreProvider.reset()
    }

    /** Fake `MediaStore` provider that enforces off-main-thread queries and serves both item & collection URIs. */
    class FakeMediaStoreProvider : ContentProvider() {
        data class Row(
            val uri: Uri,
            val dataPath: String?,
            val relativePath: String?,
            val displayName: String,
            val size: Long,
            val dateModifiedSec: Long,
            val mimeType: String?,
            val isPending: Int = 0,
        )

        companion object {
            private val rowsByUri = ConcurrentHashMap<String, Row>()
            val queryCount = AtomicInteger(0)
            val mainThreadViolations: MutableList<String> = Collections.synchronizedList(mutableListOf())

            fun reset() {
                rowsByUri.clear()
                queryCount.set(0)
                mainThreadViolations.clear()
            }

            fun put(row: Row) {
                rowsByUri[row.uri.toString()] = row
            }

            fun remove(uri: Uri) {
                rowsByUri.remove(uri.toString())
            }
        }

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                mainThreadViolations += "MediaStore.query($uri) executed on main thread"
            }
            queryCount.incrementAndGet()
            val cols = arrayOf(
                MediaStore.Files.FileColumns.DATA,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.DATE_MODIFIED,
                MediaStore.Files.FileColumns.MIME_TYPE,
                MediaStore.MediaColumns.IS_PENDING,
            )
            val cursor = MatrixCursor(cols)
            val exact = rowsByUri[uri.toString()]
            val matching = if (exact != null) {
                listOf(exact)
            } else if (uri.pathSegments.lastOrNull()?.all { it.isDigit() } == true) {
                emptyList()
            } else {
                rowsByUri.values.filter { it.isPending == 0 }
            }
            for (r in matching) {
                cursor.addRow(arrayOf<Any?>(r.dataPath, r.relativePath, r.displayName, r.size, r.dateModifiedSec, r.mimeType, r.isPending))
            }
            return cursor
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    /** Deterministic in-memory [LocalDirObserverFactory] for testing FileObserver lifecycle and event delivery. */
    private class FakeDirObserverFactory : LocalDirObserverFactory {
        private val callbacks = ConcurrentHashMap<String, (String?, Boolean) -> Unit>()
        val startedPaths: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val stoppedPaths: MutableList<String> = Collections.synchronizedList(mutableListOf())

        override fun watch(dir: File, onEvent: (fileName: String?, isSelfChange: Boolean) -> Unit): DirWatchHandle? {
            if (!dir.isDirectory) return null
            val path = dir.path
            callbacks[path] = onEvent
            startedPaths += path
            val stopped = AtomicBoolean(false)
            return object : DirWatchHandle {
                override fun stop() {
                    if (stopped.compareAndSet(false, true)) {
                        callbacks.remove(path, onEvent)
                        stoppedPaths += path
                    }
                }
            }
        }

        fun emit(dirPath: String, fileName: String? = null, isSelfChange: Boolean = false) {
            callbacks[dirPath]?.invoke(fileName, isSelfChange)
        }

        fun activePaths(): Set<String> = callbacks.keys.toSet()
    }

    private fun newHarness(): Pair<VmHarness, FakeDirObserverFactory> {
        val h = VmHarness().also { harness = it }
        val fakeFactory = FakeDirObserverFactory()
        h.vm.liveWatchDebounceMs = 20L
        h.vm.liveWatchDirObserverFactory = fakeFactory
        return h to fakeFactory
    }

    @Test
    fun screenshotViaMediaStore_skipsPendingThenAutoRefreshesOpenScreenshotsPreservingSelection() {
        val (h, fakeFactory) = newHarness()
        val screenshotsDir = h.dir("Pictures/Screenshots")
        val existingShot = h.file("Pictures/Screenshots/Screenshot_old.png", "old")
        val docsDir = h.dir("Documents")
        h.file("Documents/spec.txt", "spec")

        h.navigate(screenshotsDir.path)
        h.vm.setSelection(setOf(existingShot.path))
        // Open Documents in dual-pane right pane so we verify unrelated visible folders are NOT touched.
        h.vm.toggleDualPane()
        h.settle()
        h.vm.activatePane(right = true)
        h.navigate(docsDir.path)
        h.vm.activatePane(right = false)
        h.settle()

        h.vm.setLiveWatchActive(true)
        h.until(what = "both visible local dirs watched") {
            fakeFactory.activePaths() == setOf(screenshotsDir.path, docsDir.path)
        }
        assertTrue(h.vm.isLiveMediaObserverRegistered)

        val shotUri = Uri.parse("content://media/external_primary/images/media/42")
        // 1. SystemUI starts writing screenshot with IS_PENDING = 1 -> must NOT reload or show pending file.
        val pendingFile = h.file("Pictures/Screenshots/.pending-1700000-Screenshot_new.png", "partial")
        FakeMediaStoreProvider.put(
            FakeMediaStoreProvider.Row(
                uri = shotUri,
                dataPath = pendingFile.path,
                relativePath = "Pictures/Screenshots/",
                displayName = pendingFile.name,
                size = pendingFile.length(),
                dateModifiedSec = System.currentTimeMillis() / 1000L,
                mimeType = "image/png",
                isPending = 1,
            ),
        )
        FakeMediaStoreProvider.queryCount.set(0)
        h.app.contentResolver.notifyChange(shotUri, null)
        h.until(what = "pending query completed") { FakeMediaStoreProvider.queryCount.get() >= 1 }
        Thread.sleep(60L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("Screenshot_old.png"), h.names())
        assertEquals(setOf(existingShot.path), h.s.mainTab.selection)

        // 2. SystemUI commits screenshot (IS_PENDING = 0) -> open Screenshots pane auto-refreshes seamlessly!
        pendingFile.delete()
        val finalShot = h.file("Pictures/Screenshots/Screenshot_new.png", "final-png-bytes")
        FakeMediaStoreProvider.put(
            FakeMediaStoreProvider.Row(
                uri = shotUri,
                dataPath = finalShot.path,
                relativePath = "Pictures/Screenshots/",
                displayName = finalShot.name,
                size = finalShot.length(),
                dateModifiedSec = System.currentTimeMillis() / 1000L,
                mimeType = "image/png",
                isPending = 0,
            ),
        )
        h.app.contentResolver.notifyChange(shotUri, null)
        h.until(what = "new screenshot auto-appeared") {
            "Screenshot_new.png" in h.s.mainTab.visible(h.s.showHidden).map { it.name }
        }

        // Selection on existing screenshot must be preserved across silent auto-refresh.
        assertEquals(setOf(existingShot.path), h.s.mainTab.selection)
        assertFalse("Silent auto-refresh must not leave loading stuck", h.s.mainTab.loading)
        assertTrue(
            "MediaStore queries must never execute on main thread: ${FakeMediaStoreProvider.mainThreadViolations}",
            FakeMediaStoreProvider.mainThreadViolations.isEmpty(),
        )
    }

    @Test
    fun downloadsAutoRefresh_handlesMediaStoreItemBroadCollectionDeleteAndDirectFileObserver() {
        val (h, fakeFactory) = newHarness()
        val downloadDir = h.dir("Download")
        h.file("Download/existing.txt", "hi")
        h.navigate(downloadDir.path)

        h.vm.setLiveWatchActive(true)
        h.until(what = "Download dir watched") { downloadDir.path in fakeFactory.activePaths() }

        // 1. Download via MediaStore item URI (Chrome / DownloadManager)
        val pdf = h.file("Download/report.pdf", "pdf-bytes")
        val dlUri = Uri.parse("content://media/external_primary/downloads/101")
        FakeMediaStoreProvider.put(
            FakeMediaStoreProvider.Row(
                uri = dlUri,
                dataPath = pdf.path,
                relativePath = "Download/",
                displayName = pdf.name,
                size = pdf.length(),
                dateModifiedSec = System.currentTimeMillis() / 1000L,
                mimeType = "application/pdf",
                isPending = 0,
            ),
        )
        h.app.contentResolver.notifyChange(dlUri, null)
        h.until(what = "report.pdf auto-appeared") { "report.pdf" in h.names() }

        // 2. Download via broad collection URI (no item ID)
        h.file("Download/installer.apk", "apk-bytes")
        h.app.contentResolver.notifyChange(MediaStore.Downloads.EXTERNAL_CONTENT_URI, null)
        h.until(what = "installer.apk auto-appeared from broad Downloads URI") { "installer.apk" in h.names() }

        // 3. Direct POSIX/FUSE write detected by FileObserver (e.g. Linux VM or third-party app)
        h.file("Download/from_vm.tar.gz", "tar-bytes")
        fakeFactory.emit(downloadDir.path, fileName = "from_vm.tar.gz", isSelfChange = false)
        h.until(what = "from_vm.tar.gz auto-appeared via FileObserver") { "from_vm.tar.gz" in h.names() }

        // 4. External deletion: empty-cursor fallback removes deleted file when flags=0,
        //    and API 30+ NOTIFY_DELETE fast-path skips querying the deleted item URI completely.
        pdf.delete()
        FakeMediaStoreProvider.remove(dlUri)
        h.app.contentResolver.notifyChange(dlUri, null)
        h.until(what = "deleted report.pdf removed via empty-cursor fallback") { "report.pdf" !in h.names() }

        val tempDl = h.file("Download/temp_deleted.zip", "zip")
        val tempUri = Uri.parse("content://media/external_primary/downloads/102")
        FakeMediaStoreProvider.put(
            FakeMediaStoreProvider.Row(
                uri = tempUri,
                dataPath = tempDl.path,
                relativePath = "Download/",
                displayName = tempDl.name,
                size = tempDl.length(),
                dateModifiedSec = System.currentTimeMillis() / 1000L,
                mimeType = "application/zip",
                isPending = 0,
            ),
        )
        h.app.contentResolver.notifyChange(tempUri, null)
        h.until(what = "temp_deleted.zip auto-appeared") { "temp_deleted.zip" in h.names() }

        tempDl.delete()
        FakeMediaStoreProvider.remove(tempUri)
        FakeMediaStoreProvider.queryCount.set(0)
        val registeredObservers = shadowOf(h.app.contentResolver).getContentObservers(MediaStore.AUTHORITY_URI)
        assertTrue(registeredObservers.isNotEmpty())
        registeredObservers.forEach { it.dispatchChange(false, listOf(tempUri), ContentResolver.NOTIFY_DELETE) }
        h.until(what = "deleted temp_deleted.zip removed via NOTIFY_DELETE") { "temp_deleted.zip" !in h.names() }
        assertEquals("API 30+ NOTIFY_DELETE must skip doomed item SQLite query", 0, FakeMediaStoreProvider.queryCount.get())
    }

    @Test
    fun rapidBurstOfMediaNotificationsCollapsesWithoutQueryStorm() {
        val (h, fakeFactory) = newHarness()
        val downloadDir = h.dir("Download")
        h.navigate(downloadDir.path)
        h.vm.liveWatchDebounceMs = 40L
        h.vm.setLiveWatchActive(true)
        h.until(what = "Download watched") { downloadDir.path in fakeFactory.activePaths() }

        FakeMediaStoreProvider.queryCount.set(0)
        h.file("Download/batch_final.zip", "zip")
        // Send 20 individual item URIs in a tight burst (> MAX_INDIVIDUAL_URI_RESOLVES = 8).
        for (i in 1..20) {
            h.app.contentResolver.notifyChange(Uri.parse("content://media/external_primary/downloads/$i"), null)
        }
        h.until(what = "batch_final.zip appeared after coalesced burst") { "batch_final.zip" in h.names() }
        assertEquals(
            "Burst exceeding cap must collapse to collection-level refresh with 0 SQLite queries",
            0,
            FakeMediaStoreProvider.queryCount.get(),
        )
    }

    @Test
    fun remoteVisibleTabSkipsMediaQueriesAndMarksBackgroundDownloadTabStale() {
        val (h, fakeFactory) = newHarness()
        val downloadDir = h.dir("Download")
        h.file("Download/initial.txt", "1")

        val remoteDir = "smb://nas.test/media"
        val remoteListCalls = AtomicInteger(0)
        FileRepository.schemeTestOverrides["smb"] = object : FileSystem {
            override fun list(path: String): List<FileEntry> {
                remoteListCalls.incrementAndGet()
                return listOf(FileEntry("$remoteDir/movie.mp4", "movie.mp4", isDir = false, size = 100L))
            }
            override fun stat(path: String): FileEntry? = null
            override fun mkdir(path: String) = throw IOException("ro")
            override fun createFile(path: String) = throw IOException("ro")
            override fun delete(path: String) = throw IOException("ro")
            override fun rename(path: String, newName: String): String = throw IOException("ro")
            override fun openInput(path: String): InputStream = throw IOException("ro")
            override fun openOutput(path: String): OutputStream = throw IOException("ro")
        }

        h.navigate(downloadDir.path)
        val downloadTabId = h.s.active.id
        h.vm.newTab(remoteDir, activate = true)
        h.settle()

        h.vm.setLiveWatchActive(true)
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(40L)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Remote visible tab must not attach local FileObservers", fakeFactory.activePaths().isEmpty())
        remoteListCalls.set(0)
        FakeMediaStoreProvider.queryCount.set(0)

        // Download lands while user is browsing SMB
        h.file("Download/arrived_in_background.pdf", "pdf")
        h.app.contentResolver.notifyChange(Uri.parse("content://media/external_primary/downloads/555"), null)
        Thread.sleep(80L)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("Remote visible tab must execute 0 MediaStore SQLite queries", 0, FakeMediaStoreProvider.queryCount.get())
        assertEquals("Remote visible tab must never reload on local MediaStore events", 0, remoteListCalls.get())

        // Switching back to the background Download tab refreshes it automatically via stale tracking.
        h.vm.selectTab(downloadTabId)
        h.settle()
        assertTrue("arrived_in_background.pdf" in h.names())
    }

    @Test
    fun recentsTabAutoRefreshesSilentlyWhenNewScreenshotArrivesInMediaStore() {
        val (h, _) = newHarness()
        val shotDir = h.dir("Pictures/Screenshots")
        h.file("Pictures/Screenshots/old_shot.png", "old")
        h.navigate(FsPath.RECENTS_ROOT)
        assertTrue("old_shot.png" in h.names())

        h.vm.setLiveWatchActive(true)
        val newShot = h.file("Pictures/Screenshots/fresh_shot.png", "fresh-png")
        val uri = Uri.parse("content://media/external_primary/images/media/777")
        FakeMediaStoreProvider.put(
            FakeMediaStoreProvider.Row(
                uri = uri,
                dataPath = newShot.path,
                relativePath = "Pictures/Screenshots/",
                displayName = newShot.name,
                size = newShot.length(),
                dateModifiedSec = System.currentTimeMillis() / 1000L,
                mimeType = "image/png",
                isPending = 0,
            ),
        )
        h.app.contentResolver.notifyChange(uri, null)
        h.until(what = "Recents auto-updated with fresh_shot.png") { "fresh_shot.png" in h.names() }
        assertTrue("Recents cache stays warm after silent auto-refresh", h.vm.hasCachedRecents())
        assertTrue(FakeMediaStoreProvider.mainThreadViolations.isEmpty())
    }

    @Test
    fun navigationAndBackgroundStopCleanlyTearDownObservers() {
        val (h, fakeFactory) = newHarness()
        val downloadDir = h.dir("Download")
        val picsDir = h.dir("Pictures")
        h.navigate(downloadDir.path)

        h.vm.setLiveWatchActive(true)
        h.until(what = "Download watched") { fakeFactory.activePaths() == setOf(downloadDir.path) }
        assertTrue(h.vm.isLiveMediaObserverRegistered)

        // Navigating to Pictures stops Download's FileObserver and watches only Pictures.
        h.navigate(picsDir.path)
        h.until(what = "Only Pictures watched") { fakeFactory.activePaths() == setOf(picsDir.path) }
        assertTrue(downloadDir.path in fakeFactory.stoppedPaths)

        // Moving to background (ON_STOP -> setLiveWatchActive(false)) unregisters everything.
        h.vm.setLiveWatchActive(false)
        assertFalse(h.vm.isLiveMediaObserverRegistered)
        assertTrue(fakeFactory.activePaths().isEmpty())
        assertTrue(h.vm.activeLiveWatchedDirs().isEmpty())
        assertTrue(picsDir.path in fakeFactory.stoppedPaths)
    }

    @Test
    fun mainActivityLifecycleTogglesLiveWatchOnStartAndStop() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.moveToState(Lifecycle.State.RESUMED)
            shadowOf(Looper.getMainLooper()).idle()
            val observersWhileStarted = shadowOf(
                androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>().contentResolver,
            ).getContentObservers(MediaStore.AUTHORITY_URI)
            assertTrue("Expected MediaStore ContentObserver registered while MainActivity is STARTED/RESUMED", observersWhileStarted.isNotEmpty())

            // Stopping the window (minimized / backgrounded) must unregister the MediaStore observer.
            scenario.moveToState(Lifecycle.State.CREATED)
            shadowOf(Looper.getMainLooper()).idle()
            val observersWhileStopped = shadowOf(
                androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>().contentResolver,
            ).getContentObservers(MediaStore.AUTHORITY_URI)
            assertTrue("Expected MediaStore ContentObserver unregistered on ON_STOP", observersWhileStopped.isEmpty())
        }
    }

    @Test
    fun realAndroidFileObserverFactory_observesCreationAndStopsCleanly() {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "wf-live-watch-${System.nanoTime()}").apply { mkdirs() }
        try {
            val fired = CountDownLatch(1)
            val seenNames = Collections.synchronizedList(mutableListOf<String?>())
            val handle = AndroidFileObserverFactory.watch(tmpDir) { name, _ ->
                seenNames += name
                if (name == "hello.txt") fired.countDown()
            }
            if (handle != null) {
                try {
                    File(tmpDir, "hello.txt").writeText("world")
                    assertTrue("Expected FileObserver callback for created file", fired.await(2, TimeUnit.SECONDS))
                } finally {
                    handle.stop()
                }
                val countAfterStop = seenNames.size
                File(tmpDir, "after_stop.txt").writeText("ignored")
                Thread.sleep(100L)
                assertEquals("Stopped FileObserver must not deliver further events", countAfterStop, seenNames.size)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun silentAutoRefresh_closesQuickLookOnExternalDeleteReconcilesInFolderSearchAndRebindsRecreatedDir() {
        val (h, fakeFactory) = newHarness()
        val downloadDir = h.dir("Download")
        val previewTarget = h.file("Download/report_alpha.txt", "alpha")
        h.file("Download/notes.txt", "notes")
        h.navigate(downloadDir.path)

        // 1. Open QuickLook on report_alpha.txt, then delete it externally -> QuickLook closes automatically!
        h.vm.setSelection(setOf(previewTarget.path))
        h.vm.toggleQuickLook()
        assertEquals(previewTarget.path, h.s.quickLook)

        h.vm.setLiveWatchActive(true)
        h.until(what = "Download dir watched") { downloadDir.path in fakeFactory.activePaths() }

        previewTarget.delete()
        fakeFactory.emit(downloadDir.path, fileName = "report_alpha.txt", isSelfChange = false)
        h.until(what = "deleted file removed and QuickLook closed") {
            "report_alpha.txt" !in h.names() && h.s.quickLook == null
        }

        // 2. While filtering current folder by query "report", a newly downloaded matching file appears live!
        h.vm.setQuery("report")
        h.settle()
        assertTrue(h.names().isEmpty())

        h.file("Download/report_final.pdf", "pdf")
        fakeFactory.emit(downloadDir.path, fileName = "report_final.pdf", isSelfChange = false)
        h.until(what = "matching download reconciled into active ThisFolder search") {
            h.names() == listOf("report_final.pdf")
        }
        h.vm.setQuery("")
        h.settle()

        // 3. If the watched directory inode is deleted and recreated at the same path, ensureWatchingIfDesired rebinds!
        fakeFactory.emit(downloadDir.path, fileName = null, isSelfChange = true)
        assertFalse("Self-delete should drop dead inode handle immediately", downloadDir.path in fakeFactory.activePaths())
        // Directory still exists on disk (simulating atomic delete + recreate before flush completes) -> re-binds cleanly!
        h.file("Download/after_recreate.txt", "fresh")
        h.app.contentResolver.notifyChange(MediaStore.Downloads.EXTERNAL_CONTENT_URI, null)
        h.until(what = "recreated dir re-watched and refreshed") {
            "after_recreate.txt" in h.names() && downloadDir.path in fakeFactory.activePaths()
        }
    }

    @Test
    fun inFlightFlushIsNeverLostWhenSecondEventArrivesMidQuery() {
        val (h, fakeFactory) = newHarness()
        val screenshotsDir = h.dir("Pictures/Screenshots")
        val downloadDir = h.dir("Download")
        h.navigate(screenshotsDir.path)
        h.vm.toggleDualPane()
        h.settle()
        h.vm.activatePane(right = true)
        h.navigate(downloadDir.path)
        h.vm.activatePane(right = false)
        h.settle()

        h.vm.setLiveWatchActive(true)
        h.until(what = "both panes watched") {
            fakeFactory.activePaths() == setOf(screenshotsDir.path, downloadDir.path)
        }

        val shot = h.file("Pictures/Screenshots/shot_1.png", "png")
        val dl = h.file("Download/second_arrival.pdf", "pdf")
        val shotUri = Uri.parse("content://media/external_primary/images/media/901")
        val dlUri = Uri.parse("content://media/external_primary/downloads/902")
        FakeMediaStoreProvider.put(
            FakeMediaStoreProvider.Row(shotUri, shot.path, "Pictures/Screenshots/", shot.name, 3L, 1_700_000_000L, "image/png", 0),
        )
        FakeMediaStoreProvider.put(
            FakeMediaStoreProvider.Row(dlUri, dl.path, "Download/", dl.name, 3L, 1_700_000_001L, "application/pdf", 0),
        )

        // Fire first notification, wait for debounce to start flushing, then fire second notification immediately.
        h.app.contentResolver.notifyChange(shotUri, null)
        Thread.sleep(25L)
        h.app.contentResolver.notifyChange(dlUri, null)

        h.until(what = "both sequential events delivered without losing first batch") {
            val leftNames = h.s.mainTab.visible(h.s.showHidden).map { it.name }
            val rightNames = h.s.secondary?.visible(h.s.showHidden)?.map { it.name }.orEmpty()
            "shot_1.png" in leftNames && "second_arrival.pdf" in rightNames
        }
    }

    @Test
    fun continuousEventStreamFlushesAtMaxCoalesceCeilingEvenWithNegativeMonotonicClock() {
        val (h, _) = newHarness()
        val plans = Collections.synchronizedList(mutableListOf<com.droid.wayfinder.data.LiveRefreshPlan>())
        val fakeClock = java.util.concurrent.atomic.AtomicLong(-5_000_000_000L)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
        val watcher = com.droid.wayfinder.data.LiveFolderWatcher(
            context = h.app,
            scope = scope,
            dirObserverFactory = { _, _ -> null },
            debounceMsProvider = { 60L },
            maxCoalesceMsProvider = { 100L },
            clockMs = { fakeClock.get() },
            snapshotProvider = {
                com.droid.wayfinder.data.LiveWatchContext(
                    tabs = listOf(com.droid.wayfinder.data.WatchedTabSnapshot(1L, "${h.root.path}/Download", isVisible = true)),
                    localRoots = listOf(h.root.path),
                    primaryRoot = h.root.path,
                    trashDir = "${h.root.path}/.Wayfinder-Trash",
                    markedPaths = emptySet(),
                    privateDirs = emptyList(),
                    showHidden = false,
                    hasWarmRecentsCache = false,
                )
            },
            onRefreshPlan = { plans += it },
        )
        try {
            watcher.setActive(true, emptySet())
            watcher.onLocalDirectoryEvent("${h.root.path}/Download", "part1.bin", false)
            fakeClock.addAndGet(40L)
            watcher.onLocalDirectoryEvent("${h.root.path}/Download", "part2.bin", false)
            fakeClock.addAndGet(40L)
            watcher.onLocalDirectoryEvent("${h.root.path}/Download", "part3.bin", false)
            // Total elapsed = 110ms (>= maxCoalesceMs 100ms), even though only 30ms elapsed since part3 (< debounceMs 60ms)
            fakeClock.addAndGet(30L)
            h.until(timeoutMs = 2_000L, what = "maxCoalesce ceiling flushed despite negative nanoTime origin") {
                plans.isNotEmpty()
            }
            assertEquals(setOf(1L), plans.first().reloadVisibleLocalTabIds)
        } finally {
            watcher.close()
            scope.cancel()
        }
    }
}
