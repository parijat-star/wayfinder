// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveFolderWatcherTest {

    private val primary = "/storage/emulated/0"
    private val sdCard = "/storage/1234-5678"
    private val roots = listOf(primary, sdCard)
    private val trashDir = "$primary/.Wayfinder-Trash"

    @Test
    fun classifyMediaUriParts_recognizesImagesDownloadsVideoAudioFilesAndIgnoresInternal() {
        assertEquals(
            ClassifiedMediaUriParts.Item(MediaWatchCollection.Images, "external_primary"),
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "media", listOf("external_primary", "images", "media", "42")),
        )
        assertEquals(
            ClassifiedMediaUriParts.Item(MediaWatchCollection.Downloads, "external_primary"),
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "media", listOf("external_primary", "downloads", "108")),
        )
        assertEquals(
            ClassifiedMediaUriParts.Item(MediaWatchCollection.Downloads, "external"),
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "media", listOf("external", "downloads", "7")),
        )
        assertEquals(
            ClassifiedMediaUriParts.Item(MediaWatchCollection.Downloads, "1234-5678"),
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "media", listOf("1234-5678", "downloads", "55")),
        )
        assertEquals(
            ClassifiedMediaUriParts.Item(MediaWatchCollection.Video, "external"),
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "media", listOf("external", "video", "media", "15")),
        )
        assertEquals(
            ClassifiedMediaUriParts.Item(MediaWatchCollection.Audio, "external"),
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "media", listOf("external", "audio", "media", "9")),
        )
        assertEquals(
            ClassifiedMediaUriParts.Item(MediaWatchCollection.Files, "external"),
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "media", listOf("external", "file", "999")),
        )

        // Collection-level URIs (no numeric item id)
        assertEquals(
            ClassifiedMediaUriParts.Collection(MediaWatchCollection.Images),
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "media", listOf("external", "images", "media")),
        )
        assertEquals(
            ClassifiedMediaUriParts.Collection(MediaWatchCollection.Downloads),
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "media", listOf("external_primary", "downloads")),
        )
        assertEquals(
            ClassifiedMediaUriParts.Collection(MediaWatchCollection.Files),
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "media", listOf("external_primary")),
        )
        assertEquals(
            ClassifiedMediaUriParts.Collection(MediaWatchCollection.Files),
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "media", emptyList()),
        )
        assertEquals(
            ClassifiedMediaUriParts.Collection(MediaWatchCollection.Files),
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "media", listOf("1234-5678")),
        )

        // Internal volume & non-MediaStore URIs must be ignored
        assertEquals(
            ClassifiedMediaUriParts.Ignore,
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "media", listOf("internal", "audio", "media", "5")),
        )
        assertEquals(
            ClassifiedMediaUriParts.Ignore,
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "com.example.other", listOf("external", "downloads", "1")),
        )
        assertEquals(
            ClassifiedMediaUriParts.Ignore,
            LiveFolderWatchPlanner.classifyMediaUriParts("file", "media", listOf("external", "downloads", "1")),
        )
    }

    @Test
    fun resolveMediaRowParentDir_handlesDataRelativePathPendingAndTraversalAttacks() {
        // Committed screenshot via _data
        assertEquals(
            MediaRowResolution.Resolved("$primary/Pictures/Screenshots"),
            LiveFolderWatchPlanner.resolveMediaRowParentDir(
                dataPath = "$primary/Pictures/Screenshots/Screenshot_20261207.png",
                relativePath = "Pictures/Screenshots/",
                isPending = false,
                collection = MediaWatchCollection.Images,
                primaryRoot = primary,
                knownRoots = roots,
            ),
        )

        // Pending download (IS_PENDING = 1)
        assertEquals(
            MediaRowResolution.Pending("$primary/Download"),
            LiveFolderWatchPlanner.resolveMediaRowParentDir(
                dataPath = "$primary/Download/.pending-1700000-report.pdf",
                relativePath = "Download/",
                isPending = true,
                collection = MediaWatchCollection.Downloads,
                primaryRoot = primary,
                knownRoots = roots,
            ),
        )

        // Fallback to RELATIVE_PATH when _data is null
        assertEquals(
            MediaRowResolution.Resolved("$primary/Download/Quick Share"),
            LiveFolderWatchPlanner.resolveMediaRowParentDir(
                dataPath = null,
                relativePath = "Download/Quick Share/",
                isPending = false,
                collection = MediaWatchCollection.Downloads,
                primaryRoot = primary,
                knownRoots = roots,
            ),
        )

        // Root-level RELATIVE_PATH ("/" or "")
        assertEquals(
            MediaRowResolution.Resolved(primary),
            LiveFolderWatchPlanner.resolveMediaRowParentDir(
                dataPath = null,
                relativePath = "/",
                isPending = false,
                collection = MediaWatchCollection.Files,
                primaryRoot = primary,
                knownRoots = roots,
            ),
        )

        // Blank _data and blank RELATIVE_PATH fall back to collection
        assertEquals(
            MediaRowResolution.Fallback(MediaWatchCollection.Images),
            LiveFolderWatchPlanner.resolveMediaRowParentDir(
                dataPath = null,
                relativePath = null,
                isPending = false,
                collection = MediaWatchCollection.Images,
                primaryRoot = primary,
                knownRoots = roots,
            ),
        )

        // Security: reject traversal, NUL bytes, private app dirs, and system prefixes
        val hostileInputs = listOf(
            "$primary/Download/../../etc/passwd" to null,
            "$primary/Download/foo\u0000.png" to null,
            "/data/data/com.droid.wayfinder/files/secret.txt" to null,
            "/proc/self/environ" to null,
            null to "../Android/data/",
            null to "Download/\u0000evil/",
            "/unknown/volume/file.png" to null,
        )
        for ((dataPath, relPath) in hostileInputs) {
            assertEquals(
                "Hostile path ($dataPath, $relPath) must be ignored",
                MediaRowResolution.Ignored,
                LiveFolderWatchPlanner.resolveMediaRowParentDir(
                    dataPath = dataPath,
                    relativePath = relPath,
                    isPending = false,
                    collection = MediaWatchCollection.Files,
                    primaryRoot = primary,
                    knownRoots = roots,
                    privateDirs = listOf("/data/user/0/com.droid.wayfinder"),
                ),
            )
        }
    }

    @Test
    fun plan_directoryChangedRefreshesOnlyMatchingVisibleTabMarksBackgroundStaleAndSkipsUnrelated() {
        val tabs = listOf(
            WatchedTabSnapshot(id = 1L, path = "$primary/Pictures/Screenshots", isVisible = true),
            WatchedTabSnapshot(id = 2L, path = "$primary/Documents", isVisible = true),
            WatchedTabSnapshot(id = 3L, path = "$primary/Pictures/Screenshots", isVisible = false),
            WatchedTabSnapshot(id = 4L, path = FsPath.RECENTS_ROOT, isVisible = false),
            WatchedTabSnapshot(id = 5L, path = "smb://nas.local/photos", isVisible = true),
        )

        val plan = LiveFolderWatchPlanner.plan(
            signals = listOf(WatchSignal.DirectoryChanged("$primary/Pictures/Screenshots", fileName = "Screenshot_1.png")),
            tabs = tabs,
            localRoots = roots,
            trashDir = trashDir,
            markedPaths = emptySet(),
            showHidden = false,
        )

        assertEquals(setOf(1L), plan.reloadVisibleLocalTabIds)
        assertTrue(plan.reloadVisibleRecentsTabIds.isEmpty())
        assertEquals(setOf(3L, 4L), plan.staleBackgroundTabIds)
        assertTrue(plan.invalidateRecentsCache)
    }

    @Test
    fun plan_hiddenDotFileIgnoredWhenShowHiddenIsFalseButRefreshedWhenTrue() {
        val tabs = listOf(
            WatchedTabSnapshot(id = 1L, path = "$primary/Download", isVisible = true),
        )

        val hiddenIgnored = LiveFolderWatchPlanner.plan(
            signals = listOf(WatchSignal.DirectoryChanged("$primary/Download", fileName = ".pending-123-file.pdf")),
            tabs = tabs,
            localRoots = roots,
            trashDir = trashDir,
            markedPaths = emptySet(),
            showHidden = false,
        )
        assertTrue("Dot-prefixed pending file should not reload when showHidden=false", hiddenIgnored.isEmpty)

        val hiddenShown = LiveFolderWatchPlanner.plan(
            signals = listOf(WatchSignal.DirectoryChanged("$primary/Download", fileName = ".pending-123-file.pdf")),
            tabs = tabs,
            localRoots = roots,
            trashDir = trashDir,
            markedPaths = emptySet(),
            showHidden = true,
        )
        assertEquals(setOf(1L), hiddenShown.reloadVisibleLocalTabIds)
    }

    @Test
    fun plan_mediaCollectionFallbackScopesDownloadsAndImagesWithoutReloadingUnrelatedFolders() {
        val tabs = listOf(
            WatchedTabSnapshot(id = 1L, path = "$primary/Download", isVisible = true),
            WatchedTabSnapshot(id = 2L, path = "$primary/Download/Quick Share", isVisible = true),
            WatchedTabSnapshot(id = 3L, path = "$primary/Pictures/Screenshots", isVisible = true),
            WatchedTabSnapshot(id = 4L, path = "$primary/DCIM/Screenshots", isVisible = true),
            WatchedTabSnapshot(id = 5L, path = "$primary/Documents/Work", isVisible = true),
            WatchedTabSnapshot(id = 6L, path = FsPath.RECENTS_ROOT, isVisible = true),
            WatchedTabSnapshot(id = 7L, path = "gdrive://acct/Download", isVisible = true),
        )

        val downloadPlan = LiveFolderWatchPlanner.plan(
            signals = listOf(WatchSignal.MediaCollectionChanged(MediaWatchCollection.Downloads)),
            tabs = tabs,
            localRoots = roots,
            trashDir = trashDir,
            markedPaths = emptySet(),
            showHidden = false,
        )
        assertEquals(setOf(1L, 2L), downloadPlan.reloadVisibleLocalTabIds)
        assertEquals(setOf(6L), downloadPlan.reloadVisibleRecentsTabIds)
        assertTrue(downloadPlan.invalidateRecentsCache)

        val imagePlan = LiveFolderWatchPlanner.plan(
            signals = listOf(WatchSignal.MediaCollectionChanged(MediaWatchCollection.Images)),
            tabs = tabs,
            localRoots = roots,
            trashDir = trashDir,
            markedPaths = emptySet(),
            showHidden = false,
        )
        assertEquals(setOf(1L, 2L, 3L, 4L), imagePlan.reloadVisibleLocalTabIds)
        assertFalse("Unrelated Documents/Work must not reload on Images collection signal", 5L in imagePlan.reloadVisibleLocalTabIds)
        assertFalse("Remote cloud tab must never reload on local MediaStore signal", 7L in imagePlan.reloadVisibleLocalTabIds)
        assertEquals(setOf(6L), imagePlan.reloadVisibleRecentsTabIds)
    }

    @Test
    fun plan_newSubfolderCreationRefreshesParentOnlyWhenMissingFromParentEntries() {
        val picturesWithoutScreenshots = listOf(
            WatchedTabSnapshot(
                id = 1L,
                path = "$primary/Pictures",
                isVisible = true,
                existingChildPaths = setOf("$primary/Pictures/Wallpapers"),
            ),
        )
        val firstScreenshotPlan = LiveFolderWatchPlanner.plan(
            signals = listOf(WatchSignal.DirectoryChanged("$primary/Pictures/Screenshots")),
            tabs = picturesWithoutScreenshots,
            localRoots = roots,
            trashDir = trashDir,
            markedPaths = emptySet(),
            showHidden = false,
        )
        assertEquals(setOf(1L), firstScreenshotPlan.reloadVisibleLocalTabIds)

        val picturesWithScreenshots = listOf(
            WatchedTabSnapshot(
                id = 1L,
                path = "$primary/Pictures",
                isVisible = true,
                existingChildPaths = setOf("$primary/Pictures/Screenshots", "$primary/Pictures/Wallpapers"),
            ),
        )
        val laterScreenshotPlan = LiveFolderWatchPlanner.plan(
            signals = listOf(WatchSignal.DirectoryChanged("$primary/Pictures/Screenshots")),
            tabs = picturesWithScreenshots,
            localRoots = roots,
            trashDir = trashDir,
            markedPaths = emptySet(),
            showHidden = false,
        )
        assertTrue("Parent Pictures should not reload once Screenshots already exists", laterScreenshotPlan.reloadVisibleLocalTabIds.isEmpty())
    }

    @Test
    fun plan_starredTabRefreshesOnlyWhenMarkedItemDirectoryChanges() {
        val tabs = listOf(
            WatchedTabSnapshot(id = 10L, path = FsPath.STARRED_ROOT, isVisible = true),
            WatchedTabSnapshot(id = 11L, path = FsPath.tagPath(ColorTag.Urgent), isVisible = true),
        )
        val marked = setOf("$primary/Download/contract.pdf")

        val unrelated = LiveFolderWatchPlanner.plan(
            signals = listOf(WatchSignal.DirectoryChanged("$primary/Pictures/Screenshots")),
            tabs = tabs,
            localRoots = roots,
            trashDir = trashDir,
            markedPaths = marked,
            showHidden = false,
        )
        assertTrue(unrelated.reloadVisibleMarkedTabIds.isEmpty())

        val matching = LiveFolderWatchPlanner.plan(
            signals = listOf(WatchSignal.DirectoryChanged("$primary/Download")),
            tabs = tabs,
            localRoots = roots,
            trashDir = trashDir,
            markedPaths = marked,
            showHidden = false,
        )
        assertEquals(setOf(10L, 11L), matching.reloadVisibleMarkedTabIds)
    }

    @Test
    fun entriesEquivalent_ignoresDirectoryListingOrderButDetectsMetadataChanges() {
        val a = FileEntry("$primary/Download/a.png", "a.png", isDir = false, size = 100L, modified = 1000L)
        val b = FileEntry("$primary/Download/b.pdf", "b.pdf", isDir = false, size = 200L, modified = 2000L)
        val bUpdated = b.copy(size = 250L)

        assertTrue(LiveFolderWatchPlanner.entriesEquivalent(listOf(a, b), listOf(b, a)))
        assertFalse(LiveFolderWatchPlanner.entriesEquivalent(listOf(a, b), listOf(a, bUpdated)))
        assertFalse(LiveFolderWatchPlanner.entriesEquivalent(listOf(a), listOf(a, b)))
    }

    @Test
    fun resolveMediaRowParentDir_supportsSdCardVolumeAliasesAndBlocksAndroidDataObbAndControlChars() {
        // Legacy /sdcard and /storage/self/primary aliases map safely to primaryRoot
        assertEquals(
            MediaRowResolution.Resolved("$primary/Pictures/Screenshots"),
            LiveFolderWatchPlanner.resolveMediaRowParentDir(
                dataPath = "/sdcard/Pictures/Screenshots/shot.png",
                relativePath = null,
                isPending = false,
                collection = MediaWatchCollection.Images,
                primaryRoot = primary,
                knownRoots = roots,
            ),
        )
        assertEquals(
            MediaRowResolution.Resolved("$primary/Download"),
            LiveFolderWatchPlanner.resolveMediaRowParentDir(
                dataPath = "/storage/self/primary/Download/doc.pdf",
                relativePath = null,
                isPending = false,
                collection = MediaWatchCollection.Downloads,
                primaryRoot = primary,
                knownRoots = roots,
            ),
        )

        // Secondary SD card volume RELATIVE_PATH resolves against /storage/1234-5678, NOT primary storage
        assertEquals(
            MediaRowResolution.Resolved("$sdCard/Download"),
            LiveFolderWatchPlanner.resolveMediaRowParentDir(
                dataPath = null,
                relativePath = "Download/",
                isPending = false,
                collection = MediaWatchCollection.Downloads,
                primaryRoot = primary,
                knownRoots = roots,
                volumeName = "1234-5678",
            ),
        )

        // Unmounted volume UUID with null _data must NOT mis-attribute to primary storage
        assertEquals(
            MediaRowResolution.Ignored,
            LiveFolderWatchPlanner.resolveMediaRowParentDir(
                dataPath = null,
                relativePath = "Download/",
                isPending = false,
                collection = MediaWatchCollection.Downloads,
                primaryRoot = primary,
                knownRoots = roots,
                volumeName = "9999-aaaa",
            ),
        )

        // Android/data, Android/obb (case-insensitive), and control characters (\n, \r, DEL) are rejected
        for ((badData, badRel) in listOf(
            "$primary/Android/data/com.example/files/a.png" to null,
            "$primary/aNdRoId/ObB/com.example/main.obb" to null,
            null to "Android/data/com.example/",
            "$primary/Download/line\nbreak.png" to null,
            null to "Download/carriage\rreturn/",
            "$primary/Download/del\u007fchar/a.png" to null,
        )) {
            assertEquals(
                "Restricted or control-char path ($badData, $badRel) must be ignored",
                MediaRowResolution.Ignored,
                LiveFolderWatchPlanner.resolveMediaRowParentDir(
                    dataPath = badData,
                    relativePath = badRel,
                    isPending = false,
                    collection = MediaWatchCollection.Files,
                    primaryRoot = primary,
                    knownRoots = roots,
                ),
            )
        }
    }

    @Test
    fun isSafeExistingWatchDir_rejectsLeafAndIntermediateSymlinksAndOutsideTargets() {
        val sandbox = java.nio.file.Files.createTempDirectory("wf-watch-sec").toFile().canonicalFile
        try {
            val mountedRoot = java.io.File(sandbox, "storage").apply { mkdirs() }
            val outsideDir = java.io.File(sandbox, "outside").apply {
                mkdirs()
                java.io.File(this, "nested").mkdirs()
            }
            val privateDir = java.io.File(sandbox, "private_app").apply { mkdirs() }
            val realDownload = java.io.File(mountedRoot, "Download").apply { mkdirs() }
            val androidData = java.io.File(mountedRoot, "Android/data/com.other").apply { mkdirs() }
            val symToOutside = java.io.File(mountedRoot, "SymOutside")
            java.nio.file.Files.createSymbolicLink(symToOutside.toPath(), outsideDir.toPath())
            val symToPrivate = java.io.File(mountedRoot, "SymPrivate")
            java.nio.file.Files.createSymbolicLink(symToPrivate.toPath(), privateDir.toPath())

            assertTrue(
                LiveFolderWatchPlanner.isSafeExistingWatchDir(
                    dirPath = realDownload.path,
                    knownRoots = listOf(mountedRoot.path),
                    privateDirs = listOf(privateDir.path),
                ),
            )
            // Leaf symlink
            assertFalse(
                LiveFolderWatchPlanner.isSafeExistingWatchDir(
                    dirPath = symToOutside.path,
                    knownRoots = listOf(mountedRoot.path),
                    privateDirs = listOf(privateDir.path),
                ),
            )
            // Real subdirectory reached THROUGH an intermediate symlink segment!
            assertFalse(
                LiveFolderWatchPlanner.isSafeExistingWatchDir(
                    dirPath = java.io.File(symToOutside, "nested").path,
                    knownRoots = listOf(mountedRoot.path),
                    privateDirs = listOf(privateDir.path),
                ),
            )
            // Symlink pointing into private app storage
            assertFalse(
                LiveFolderWatchPlanner.isSafeExistingWatchDir(
                    dirPath = symToPrivate.path,
                    knownRoots = listOf(mountedRoot.path),
                    privateDirs = listOf(privateDir.path),
                ),
            )
            // Android/data directory on shared storage
            assertFalse(
                LiveFolderWatchPlanner.isSafeExistingWatchDir(
                    dirPath = androidData.path,
                    knownRoots = listOf(mountedRoot.path),
                    privateDirs = listOf(privateDir.path),
                ),
            )
            // AndroidFileObserverFactory also refuses to watch symlink directories
            assertEquals(null, AndroidFileObserverFactory.watch(symToOutside) { _, _ -> })
        } finally {
            FileInfo.deleteTree(sandbox)
        }
    }
}
