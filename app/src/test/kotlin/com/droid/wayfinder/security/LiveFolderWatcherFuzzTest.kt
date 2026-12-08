// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import com.droid.wayfinder.data.ClassifiedMediaUriParts
import com.droid.wayfinder.data.LiveFolderWatchPlanner
import com.droid.wayfinder.data.MediaRowResolution
import com.droid.wayfinder.data.MediaWatchCollection
import com.droid.wayfinder.data.WatchSignal
import com.droid.wayfinder.data.WatchedTabSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Fuzz and security regression tests for untrusted MediaStore URIs, `_data` / `RELATIVE_PATH`
 * metadata columns, and directory watch signals processed by [LiveFolderWatchPlanner].
 */
class LiveFolderWatcherFuzzTest {

    private val primary = "/storage/emulated/0"
    private val roots = listOf(primary)
    private val privateDirs = listOf("/data/user/0/com.droid.wayfinder", "/data/user_de/0/com.droid.wayfinder")
    private val trashDir = "$primary/.Wayfinder-Trash"

    @Test
    fun classifyMediaUriParts_rejectsSpoofedAuthoritiesAndNonNumericUserPrefixes() {
        assertEquals(
            ClassifiedMediaUriParts.Item(MediaWatchCollection.Images, "external_primary"),
            LiveFolderWatchPlanner.classifyMediaUriParts("content", "10@media", listOf("external_primary", "images", "media", "12")),
        )
        val hostileAuthorities = listOf(
            "evil@media",
            "@media",
            "10@evil@media",
            "99999999999999@media",
            "-1@media",
            "media.evil.com",
            "com.evil.media",
            "media\u0000",
            "",
            null,
        )
        for (auth in hostileAuthorities) {
            assertEquals(
                "Authority '$auth' must be ignored",
                ClassifiedMediaUriParts.Ignore,
                LiveFolderWatchPlanner.classifyMediaUriParts("content", auth, listOf("external", "downloads", "1")),
            )
        }
        // Hostile volume segments (traversal, slashes, control chars) must also be ignored
        for (badVol in listOf("..", ".", "ext\nvol", "ext\u0000vol", "a/b", "a\\b", "")) {
            assertEquals(
                "Volume '$badVol' must be ignored",
                ClassifiedMediaUriParts.Ignore,
                LiveFolderWatchPlanner.classifyMediaUriParts("content", "media", listOf(badVol, "downloads", "1")),
            )
        }
    }

    @Test
    fun resolveMediaRowParentDir_fuzzNeverEscapesKnownRootsOrThrows() {
        val rng = Random(0x5741_5946_494E_4445L)
        val alphabet = listOf(
            "/", "\\", "..", ".", "\u0000", "Download", "Pictures", "Screenshots",
            "Android", "data", "proc", "etc", "passwd", "a", "%2e%2e", " ", "\n", "file.png",
        )
        val collections = MediaWatchCollection.entries

        repeat(600) { i ->
            val len = rng.nextInt(0, 12)
            val dataPath = when (i % 5) {
                0 -> null
                1 -> "$primary/" + List(len) { alphabet[rng.nextInt(alphabet.size)] }.joinToString("/")
                2 -> "/" + List(len) { alphabet[rng.nextInt(alphabet.size)] }.joinToString("/")
                3 -> "a".repeat(5_000)
                else -> List(len) { alphabet[rng.nextInt(alphabet.size)] }.joinToString("")
            }
            val relPath = when (i % 4) {
                0 -> null
                1 -> List(len) { alphabet[rng.nextInt(alphabet.size)] }.joinToString("/")
                2 -> "a/".repeat(300)
                else -> "Download/" + List(len) { alphabet[rng.nextInt(alphabet.size)] }.joinToString("")
            }
            val isPending = rng.nextBoolean()
            val col = collections[rng.nextInt(collections.size)]

            val res = LiveFolderWatchPlanner.resolveMediaRowParentDir(
                dataPath = dataPath,
                relativePath = relPath,
                isPending = isPending,
                collection = col,
                primaryRoot = primary,
                knownRoots = roots,
                privateDirs = privateDirs,
            )

            val resolvedDir = when (res) {
                is MediaRowResolution.Resolved -> res.parentDir
                is MediaRowResolution.Pending -> res.parentDir
                else -> null
            }
            if (resolvedDir != null) {
                assertTrue("Resolved dir '$resolvedDir' must stay under primary root", resolvedDir == primary || resolvedDir.startsWith("$primary/"))
                assertFalse("Resolved dir must never contain control chars", resolvedDir.any { it < ' ' || it == '\u007f' })
                assertFalse("Resolved dir must never contain '..' segment", resolvedDir.split('/').any { it == ".." || it == "." })
                assertFalse("Resolved dir must never point into private app dirs", privateDirs.any { resolvedDir.startsWith(it) })
                assertFalse(
                    "Resolved dir must never point into Android/data or Android/obb",
                    resolvedDir.lowercase().contains("/android/data") || resolvedDir.lowercase().contains("/android/obb"),
                )
            }
        }
    }

    @Test
    fun plan_fuzzNeverTargetsRemoteArchiveOrPrivateTabs() {
        val rng = Random(0x4C49_5645_5741_5443L)
        val tabs = listOf(
            WatchedTabSnapshot(id = 1L, path = "smb://10.0.0.5/share", isVisible = true),
            WatchedTabSnapshot(id = 2L, path = "gdrive://user@example.com/Download", isVisible = true),
            WatchedTabSnapshot(id = 3L, path = "onedrive://acct/Pictures/Screenshots", isVisible = true),
            WatchedTabSnapshot(id = 4L, path = "dropbox://acct/Download", isVisible = true),
            WatchedTabSnapshot(id = 5L, path = "davs://host/Download", isVisible = true),
            WatchedTabSnapshot(id = 6L, path = "ftp://host/Download", isVisible = true),
            WatchedTabSnapshot(id = 7L, path = "saf://mnt1/Download", isVisible = true),
            WatchedTabSnapshot(id = 8L, path = "doc://com.example/Download", isVisible = true),
            WatchedTabSnapshot(id = 9L, path = "$primary/Download/archive.zip!/inner", isVisible = true),
            WatchedTabSnapshot(id = 10L, path = "phone://Pixel/Download", isVisible = true),
            WatchedTabSnapshot(id = 11L, path = "smb://", isVisible = true),
        )
        val sampleDirs = listOf(
            "$primary/Download",
            "$primary/Pictures/Screenshots",
            "$primary/Download/archive.zip!/inner",
            "smb://10.0.0.5/share",
            "/data/user/0/com.droid.wayfinder/files",
            "../../../etc",
            "$primary/Download\u0000evil",
        )

        repeat(200) {
            val signals = buildList {
                add(WatchSignal.DirectoryChanged(sampleDirs[rng.nextInt(sampleDirs.size)], fileName = "f$it.png", isSelfChange = rng.nextBoolean()))
                add(WatchSignal.MediaCollectionChanged(MediaWatchCollection.entries[rng.nextInt(MediaWatchCollection.entries.size)]))
            }
            val plan = LiveFolderWatchPlanner.plan(
                signals = signals,
                tabs = tabs,
                localRoots = roots,
                trashDir = trashDir,
                markedPaths = emptySet(),
                showHidden = rng.nextBoolean(),
                privateDirs = privateDirs,
            )
            assertTrue("Remote/archive/virtual tabs must never be scheduled for local reload", plan.reloadVisibleLocalTabIds.isEmpty())
            assertTrue("Remote/archive/virtual tabs must never be marked stale", plan.staleBackgroundTabIds.isEmpty())
            assertTrue(
                "changedLocalDirs must stay strictly confined within localRoots and outside privateDirs",
                plan.changedLocalDirs.all { d ->
                    (d == primary || d.startsWith("$primary/")) &&
                        privateDirs.none { p -> d == p || d.startsWith("$p/") }
                },
            )
        }
    }
}
