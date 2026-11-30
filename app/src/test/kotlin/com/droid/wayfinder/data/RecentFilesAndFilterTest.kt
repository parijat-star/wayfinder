// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import java.io.File
import java.util.TimeZone

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class RecentFilesAndFilterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val utc = TimeZone.getTimeZone("UTC")
    private val fixedNow = 1_700_000_000_000L // 2023-11-14T22:13:20Z

    @Test
    fun scanSkipsNoMediaFoldersAndSubtreesCaseInsensitively() {
        val now = System.currentTimeMillis()
        val root = tmp.newFolder("storage")
        fun touch(rel: String, ageMs: Long = 1_000L): File =
            File(root, rel).apply {
                parentFile?.mkdirs()
                writeText(rel)
                setLastModified(now - ageMs)
            }

        touch("Antigravity/.nomedia")
        touch("Antigravity/wayfinder/app/src/Main.kt", 100L)
        touch("Antigravity/wayfinder/docs/spec.pdf", 200L)
        touch("PrivateAlbum/.NOMEDIA")
        touch("PrivateAlbum/vacation.jpg", 300L)
        touch("Pictures/visible_photo.jpg", 500L)
        touch("Download/report.pdf", 800L)

        val scanned = RecentFiles.scan(
            roots = listOf(root.path),
            since = now - 30L * 86_400_000L,
            perCategory = true,
        )
        assertEquals(listOf("visible_photo.jpg", "report.pdf"), scanned.map { it.name })
    }

    @Test
    fun scanSkipsBuildAndDependencyFoldersAndCompilerArtifacts() {
        val now = System.currentTimeMillis()
        val root = tmp.newFolder("storage_build")
        fun touch(rel: String, ageMs: Long = 1_000L): File =
            File(root, rel).apply {
                parentFile?.mkdirs()
                writeText(rel)
                setLastModified(now - ageMs)
            }

        touch("MyApp/build/outputs/apk/debug/app-debug.apk", 100L)
        touch("WebApp/node_modules/pkg/index.js", 100L)
        touch("PyProj/__pycache__/mod.cpython-312.pyc", 100L)
        touch("PyVenv/pyvenv.cfg", 100L)
        touch("PyVenv/lib/site.py", 100L)
        touch("RustCrate/Cargo.toml", 400L)
        touch("RustCrate/target/debug/deps/libfoo.rlib", 100L)
        // A regular user folder named "target" without Cargo.toml / pom.xml is NOT a build dir.
        touch("Documents/target/quarterly_goals.pdf", 200L)
        // Standalone intermediate artifacts (.class, .dex, .o) are skipped even outside build/.
        touch("Download/ stray.class".replace(" ", ""), 100L)
        touch("Download/classes.dex", 100L)
        touch("Download/release.apk", 300L)

        val scanned = RecentFiles.scan(
            roots = listOf(root.path),
            since = now - 30L * 86_400_000L,
            perCategory = true,
        )
        assertEquals(
            listOf("quarterly_goals.pdf", "release.apk", "Cargo.toml"),
            scanned.map { it.name },
        )
    }

    @Test
    fun perCategoryScanPreventsCodeOrPhotoFloodFromEvictingOtherCategories() {
        val now = System.currentTimeMillis()
        val root = tmp.newFolder("storage_flood")
        fun touch(rel: String, ageMs: Long): File =
            File(root, rel).apply {
                parentFile?.mkdirs()
                writeText(rel)
                setLastModified(now - ageMs)
            }

        // Older non-code files across several categories:
        touch("Download/important.pdf", 50_000L)
        touch("Movies/clip.mp4", 60_000L)
        touch("Download/app.apk", 70_000L)
        touch("Books/novel.epub", 80_000L)
        // Flood of newer code files, burst photos, and extensionless binaries:
        for (i in 1..15) {
            touch("Scripts/script_$i.kt", i * 100L)
            touch("Camera/burst_$i.jpg", i * 150L)
            touch("Bin/tool_$i", i * 120L)
        }

        val scanned = RecentFiles.scan(
            roots = listOf(root.path),
            since = now - 30L * 86_400_000L,
            limit = 5,
            perCategory = true,
        )
        val names = scanned.map { it.name }.toSet()
        assertTrue("PDF must survive code/photo/extensionless flood", "important.pdf" in names)
        assertTrue("Video must survive code/photo/extensionless flood", "clip.mp4" in names)
        assertTrue("APK must survive code/photo/extensionless flood", "app.apk" in names)
        assertTrue("Extension-bearing Other (.epub) must survive extensionless flood", "novel.epub" in names)
        assertEquals(5, scanned.count { it.kind == FileKind.Code })
        assertEquals(5, scanned.count { it.kind == FileKind.Image })
        assertEquals(5, scanned.count { !hasFileExtension(it.name) })
    }

    @Test
    fun recentsFilterHidesCodeAndExtensionlessFromAllByDefaultAndRevealsViaChips() {
        val ktFile = FileEntry("/s/Main.kt", "Main.kt", false, modified = fixedNow)
        val tsxFile = FileEntry("/s/App.tsx", "App.tsx", false, modified = fixedNow)
        val tomlFile = FileEntry("/s/Cargo.toml", "Cargo.toml", false, modified = fixedNow)
        val extensionlessBin = FileEntry("/s/gradlew", "gradlew", false, modified = fixedNow)
        val licenseFile = FileEntry("/s/LICENSE", "LICENSE", false, modified = fixedNow)
        val imgFile = FileEntry("/s/photo.jpg", "photo.jpg", false, modified = fixedNow)
        val pdfFile = FileEntry("/s/doc.pdf", "doc.pdf", false, modified = fixedNow)
        val apkFile = FileEntry("/s/app.apk", "app.apk", false, modified = fixedNow)
        val otherWithExt = FileEntry("/s/archive.custom", "archive.custom", false, modified = fixedNow)
        val folder = FileEntry("/s/Folder", "Folder", true, modified = fixedNow)

        val defaultFilter = RecentsFilter()
        assertTrue(defaultFilter.isDefault)
        assertFalse("Code (.kt) hidden from All by default", defaultFilter.matches(ktFile, fixedNow, utc))
        assertFalse("Code (.tsx) hidden from All by default", defaultFilter.matches(tsxFile, fixedNow, utc))
        assertFalse("Code (.toml) hidden from All by default", defaultFilter.matches(tomlFile, fixedNow, utc))
        assertFalse("Extensionless file (gradlew) hidden from All by default", defaultFilter.matches(extensionlessBin, fixedNow, utc))
        assertFalse("Extensionless file (LICENSE) hidden from All by default", defaultFilter.matches(licenseFile, fixedNow, utc))
        assertFalse("Folders never appear in Recents", defaultFilter.matches(folder, fixedNow, utc))
        assertTrue(defaultFilter.matches(imgFile, fixedNow, utc))
        assertTrue(defaultFilter.matches(pdfFile, fixedNow, utc))
        assertTrue(defaultFilter.matches(apkFile, fixedNow, utc))
        assertTrue("Unclassified regular files with extensions still appear in All", defaultFilter.matches(otherWithExt, fixedNow, utc))

        val codeFilter = RecentsFilter(category = SearchCategory.Code)
        assertFalse(codeFilter.isDefault)
        assertTrue(codeFilter.matches(ktFile, fixedNow, utc))
        assertTrue(codeFilter.matches(tsxFile, fixedNow, utc))
        assertTrue(codeFilter.matches(tomlFile, fixedNow, utc))
        assertFalse(codeFilter.matches(imgFile, fixedNow, utc))
        assertFalse(codeFilter.matches(extensionlessBin, fixedNow, utc))

        val otherFilter = RecentsFilter(category = SearchCategory.Other)
        assertFalse(otherFilter.isDefault)
        assertTrue("Extensionless gradlew appears in Other", otherFilter.matches(extensionlessBin, fixedNow, utc))
        assertTrue("Extensionless LICENSE appears in Other", otherFilter.matches(licenseFile, fixedNow, utc))
        assertTrue("Unclassified extension file appears in Other", otherFilter.matches(otherWithExt, fixedNow, utc))
        assertFalse("Folders never appear in Other", otherFilter.matches(folder, fixedNow, utc))
        assertFalse(otherFilter.matches(ktFile, fixedNow, utc))
        assertFalse(otherFilter.matches(imgFile, fixedNow, utc))

        val dayMs = 86_400_000L
        val eightDaysOldImg = imgFile.copy(modified = fixedNow - 8 * dayMs)
        assertTrue(RecentsFilter(category = SearchCategory.Images, modified = ModifiedRange.Month).matches(eightDaysOldImg, fixedNow, utc))
        assertFalse(RecentsFilter(category = SearchCategory.Images, modified = ModifiedRange.Week).matches(eightDaysOldImg, fixedNow, utc))
    }

    @Test
    fun queryMediaStoreFiltersNoMediaBuildGhostAndMaliciousPathsAndMergesWithScan() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val nowSec = System.currentTimeMillis() / 1000L
        val nowMs = nowSec * 1000L
        val root = tmp.newFolder("external_primary")

        fun realFile(rel: String, modSec: Long): File =
            File(root, rel).apply {
                parentFile?.mkdirs()
                writeText(rel)
                setLastModified(modSec * 1000L)
            }

        realFile("Antigravity/.nomedia", nowSec)
        val noMediaImg = realFile("Antigravity/proj/screen.png", nowSec - 10)
        val buildApk = realFile("Proj/build/out.apk", nowSec - 10)
        val hiddenDoc = realFile(".secret/plan.pdf", nowSec - 10)
        val androidData = realFile("Android/data/com.x/cache.jpg", nowSec - 10)
        val indexedPhoto = realFile("DCIM/indexed_photo.jpg", nowSec - 30)
        val unindexedVmDoc = realFile("Download/from_linux_vm.pdf", nowSec - 5)
        val ghostPath = File(root, "Download/deleted_ghost.jpg").path

        FakeMediaStoreProvider.rows = listOf(
            arrayOf(noMediaImg.path, "screen.png", 100L, nowSec - 10, "image/png"),
            arrayOf(buildApk.path, "out.apk", 200L, nowSec - 10, "application/vnd.android.package-archive"),
            arrayOf(hiddenDoc.path, "plan.pdf", 100L, nowSec - 10, "application/pdf"),
            arrayOf(androidData.path, "cache.jpg", 100L, nowSec - 10, "image/jpeg"),
            arrayOf(ghostPath, "deleted_ghost.jpg", 100L, nowSec - 10, "image/jpeg"),
            arrayOf("${root.path}/../escape.jpg", "escape.jpg", 100L, nowSec - 10, "image/jpeg"),
            arrayOf("${root.path}/bad\u0000name.jpg", "bad.jpg", 100L, nowSec - 10, "image/jpeg"),
            arrayOf(root.path + "/Pictures", "Pictures", 0L, nowSec - 5, DocumentsContract.Document.MIME_TYPE_DIR),
            arrayOf(indexedPhoto.path, "indexed_photo.jpg", indexedPhoto.length(), nowSec - 30, "image/jpeg"),
        )
        Robolectric.setupContentProvider(FakeMediaStoreProvider::class.java, MediaStore.AUTHORITY)

        assertNull(RecentFiles.isSafeMediaStorePath("${root.path}/../escape.jpg", listOf(root.path)))
        assertNull(RecentFiles.isSafeMediaStorePath("${root.path}/bad\u0000name.jpg", listOf(root.path)))
        assertNull(RecentFiles.isSafeMediaStorePath("relative/path.jpg", listOf(root.path)))

        val mediaResults = RecentFiles.queryMediaStore(
            context = ctx,
            roots = listOf(root.path),
            since = nowMs - 30L * 86_400_000L,
        )
        assertEquals(listOf("indexed_photo.jpg"), mediaResults.map { it.name })

        val scanResults = RecentFiles.scan(
            roots = listOf(root.path),
            since = nowMs - 30L * 86_400_000L,
            perCategory = true,
        )
        val merged = RecentFiles.merge(mediaResults, scanResults)
        assertEquals(listOf("from_linux_vm.pdf", "indexed_photo.jpg"), merged.map { it.name })
    }

    @Test
    fun securityBlocksLeafAndIntermediateSymlinksPrivateAppDataAndDirectoriesMasqueradingAsFiles() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val nowSec = System.currentTimeMillis() / 1000L
        val nowMs = nowSec * 1000L
        val root = tmp.newFolder("sec_root")
        val outside = tmp.newFolder("outside_vault")

        val secretFile = File(outside, "secret_token.pdf").apply {
            writeText("top-secret")
            setLastModified(nowMs)
        }
        val safeFile = File(root, "Download/legit.pdf").apply {
            parentFile?.mkdirs()
            writeText("safe")
            setLastModified(nowMs)
        }
        // Directory whose name looks like a PDF file (TOCTOU swap / spoofing):
        val dirMasqueradingAsPdf = File(root, "Download/spoofed.pdf").apply {
            mkdirs()
            setLastModified(nowMs)
        }
        // Leaf symlink inside root pointing outside root:
        val leafSymlink = File(root, "Download/leaf_link.pdf")
        java.nio.file.Files.createSymbolicLink(leafSymlink.toPath(), secretFile.toPath())
        // Intermediate symlinked directory inside root pointing to outside_vault:
        val dirSymlink = File(root, "Download/linked_vault")
        java.nio.file.Files.createSymbolicLink(dirSymlink.toPath(), outside.toPath())
        val viaDirSymlinkPath = "${dirSymlink.path}/secret_token.pdf"

        // Private app internal storage file:
        val privateDir = File(ctx.applicationInfo.dataDir)
        val privatePref = File(privateDir, "shared_prefs/creds.pdf").apply {
            parentFile?.mkdirs()
            writeText("cred")
            setLastModified(nowMs)
        }

        assertTrue(RecentFiles.isValidRegularFileNoFollow(safeFile.path))
        assertFalse("Leaf symlink must be rejected by NOFOLLOW_LINKS", RecentFiles.isValidRegularFileNoFollow(leafSymlink.path))
        assertFalse("Directory must be rejected by isRegularFile", RecentFiles.isValidRegularFileNoFollow(dirMasqueradingAsPdf.path))
        assertFalse("Missing file must be rejected", RecentFiles.isValidRegularFileNoFollow("${root.path}/Download/missing.pdf"))

        FakeMediaStoreProvider.rows = listOf(
            arrayOf(leafSymlink.path, "leaf_link.pdf", 100L, nowSec, "application/pdf"),
            arrayOf(viaDirSymlinkPath, "secret_token.pdf", 100L, nowSec, "application/pdf"),
            arrayOf(dirMasqueradingAsPdf.path, "spoofed.pdf", 100L, nowSec, "application/pdf"),
            arrayOf(privatePref.path, "creds.pdf", 100L, nowSec, "application/pdf"),
            arrayOf(safeFile.path, "legit.pdf", safeFile.length(), nowSec, "application/pdf"),
        )
        Robolectric.setupContentProvider(FakeMediaStoreProvider::class.java, MediaStore.AUTHORITY)

        val mediaResults = RecentFiles.queryMediaStore(
            context = ctx,
            roots = listOf(root.path, privateDir.path),
            since = nowMs - 86_400_000L,
        )
        assertEquals(listOf("legit.pdf"), mediaResults.map { it.name })
        assertTrue("queryMediaStore must populate POSIX mode bits", mediaResults.single().mode != 0)
        assertTrue(FileInfo.posixString(mediaResults.single().mode).startsWith("-"))

        // Symlinked root itself must be rejected via NOFOLLOW_LINKS in both queryMediaStore and scan:
        val rootSymlink = File(tmp.root, "symlink_root_mount")
        java.nio.file.Files.createSymbolicLink(rootSymlink.toPath(), outside.toPath())
        assertTrue(
            "Symlinked root must be rejected in queryMediaStore",
            RecentFiles.queryMediaStore(ctx, listOf(rootSymlink.path), since = 0L).isEmpty(),
        )
        assertTrue(
            "Symlinked root must be rejected in scan",
            RecentFiles.scan(listOf(rootSymlink.path), since = 0L, perCategory = true).isEmpty(),
        )
        assertTrue(
            "Private app dirs must be rejected in scan too",
            RecentFiles.scan(listOf(privateDir.path), since = 0L, perCategory = true, privateDirs = listOf(privateDir.path)).isEmpty(),
        )

        // Case-insensitive Android/ directory at root (android/, ANDROID/) must be blocked on FUSE/FAT/exFAT:
        File(root, "android/data/com.example/leak.pdf").apply { parentFile?.mkdirs(); writeText("x"); setLastModified(nowMs) }
        File(root, "ANDROID/obb/com.example/blob.pdf").apply { parentFile?.mkdirs(); writeText("x"); setLastModified(nowMs) }
        assertNull(RecentFiles.isSafeMediaStorePath("${root.path}/android/data/com.example/leak.pdf", listOf(root.path)))
        assertNull(RecentFiles.isSafeMediaStorePath("${root.path}/ANDROID/obb/com.example/blob.pdf", listOf(root.path)))
        assertNull(RecentFiles.isSafeMediaStorePath("/data/data/com.droid.wayfinder/shared_prefs/x.pdf", listOf("/data/data")))

        val scanResults = RecentFiles.scan(
            roots = listOf(root.path, "/proc", "/sys", "/dev"),
            since = nowMs - 86_400_000L,
            perCategory = true,
            privateDirs = listOf(privateDir.path),
        )
        assertEquals(listOf("legit.pdf"), scanResults.map { it.name })
        assertTrue("scan must populate POSIX mode bits", scanResults.single().mode != 0)
        assertTrue(FileInfo.posixString(scanResults.single().mode).startsWith("-"))

        // Pre-cancelled CancellationSignal must abort queryMediaStore immediately:
        val canceled = android.os.CancellationSignal().apply { cancel() }
        assertTrue(RecentFiles.queryMediaStore(ctx, listOf(root.path), since = 0L, cancellationSignal = canceled).isEmpty())

        // SQL selection pushes directory & build/hidden subtree exclusions into SQLite:
        val (sql, sqlArgs) = RecentFiles.buildMediaStoreSelection("1000", listOf("/storage/emulated/0"))
        assertTrue(sql.contains(MediaStore.Files.FileColumns.MIME_TYPE))
        assertTrue(sqlArgs.contains(DocumentsContract.Document.MIME_TYPE_DIR))
        assertTrue(sqlArgs.contains("%/Android/%"))
        assertTrue(sqlArgs.contains("%/node_modules/%"))
        assertTrue(sqlArgs.contains("%/build/%"))
        assertTrue(sqlArgs.contains("%/.%"))

        // TabState.visible() is pure using TabState.recentsNowMs without System.currentTimeMillis():
        val tenDaysMs = 10L * 86_400_000L
        val tabSnap = com.droid.wayfinder.ui.TabState(
            id = 1L,
            path = FsPath.RECENTS_ROOT,
            entries = listOf(FileEntry("/s/old.pdf", "old.pdf", false, modified = fixedNow - tenDaysMs)),
            recentsFilter = RecentsFilter(category = SearchCategory.Docs, modified = ModifiedRange.Week),
            recentsNowMs = fixedNow,
        )
        assertTrue("10-day-old file is hidden under Week relative to pure recentsNowMs", tabSnap.visible(showHidden = false).isEmpty())
    }

    @Test
    fun edgeCasesHandleNonLocalRootsDotAncestorsOverlappingRootsTurkishLocaleAndSignedOverflow() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val nowSec = System.currentTimeMillis() / 1000L
        val nowMs = nowSec * 1000L

        // Root mounted beneath a dot-prefixed OS/temp parent (e.g. ~/.cache/...):
        val dotAncestor = File(tmp.root, ".os_cache_mount/volume").apply { mkdirs() }
        val inDotMount = File(dotAncestor, "Sub/notes.INI").apply {
            parentFile?.mkdirs()
            writeText("[section]")
            setLastModified(nowMs)
        }
        val artifactUpper = File(dotAncestor, "Sub/APP.IDSIG").apply {
            writeText("sig")
            setLastModified(nowMs)
        }

        val savedLocale = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
            assertEquals("Turkish locale must still classify .INI as Text", FileKind.Text, FileKind.fromName("notes.INI"))
            assertTrue("Turkish locale must still exclude .IDSIG artifact", RecentFiles.isExcludedArtifactFile(artifactUpper.name))

            // Overlapping roots + non-local roots (doc://, saf://, relative, NUL):
            val roots = listOf(
                dotAncestor.path,
                File(dotAncestor, "Sub").path,
                "doc://com.android.externalstorage.documents/root/linux",
                "saf://12345678",
                "relative/folder",
                "/bad\u0000root",
            )
            val scanned = RecentFiles.scan(
                roots = roots,
                since = nowMs - 86_400_000L,
                perCategory = true,
            )
            assertEquals("Overlapping roots must deduplicate and dot-ancestor mount must work", listOf("notes.INI"), scanned.map { it.name })

            // Signed overflow timestamps in MediaStore (Long.MIN_VALUE, large negative * 1000 overflow, 0L) + negative size:
            FakeMediaStoreProvider.rows = listOf(
                arrayOf(inDotMount.path, "notes.INI", -500L, Long.MIN_VALUE, "text/plain"),
                arrayOf(inDotMount.path, "notes.INI", -500L, -9_000_000_000_000_000L, "text/plain"),
                arrayOf(inDotMount.path, "notes.INI", -500L, 0L, "text/plain"),
            )
            Robolectric.setupContentProvider(FakeMediaStoreProvider::class.java, MediaStore.AUTHORITY)
            val negativeMedia = RecentFiles.queryMediaStore(ctx, roots, since = nowMs - 86_400_000L)
            assertTrue("Negative/zero MediaStore timestamps must never wrap around via signed overflow", negativeMedia.isEmpty())
            assertTrue(RecentFiles.queryMediaStore(ctx, roots, since = 0L, maxRows = 0).isEmpty())
            assertTrue(RecentFiles.queryMediaStore(ctx, roots, since = 0L, limit = 0).isEmpty())
        } finally {
            java.util.Locale.setDefault(savedLocale)
        }
    }

    class FakeMediaStoreProvider : ContentProvider() {
        companion object {
            var rows: List<Array<Any?>> = emptyList()
        }

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val cols = arrayOf(
                MediaStore.Files.FileColumns.DATA,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.DATE_MODIFIED,
                MediaStore.Files.FileColumns.MIME_TYPE,
            )
            return MatrixCursor(cols).apply {
                rows.forEach { addRow(it) }
            }
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }
}
