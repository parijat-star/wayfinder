// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionWidgetsTest {

    @Test
    fun allEightCollectionsAreDefinedInExpectedOrder() {
        val entries = WidgetCollection.entries
        assertEquals(8, entries.size)
        assertEquals(
            listOf("Starred", "Urgent", "Review", "WIP", "Approved", "Spec", "Build", "Archive"),
            entries.map { it.defaultLabel },
        )
        assertEquals(FsPath.STARRED_ROOT, WidgetCollection.Starred.path)
        assertNull(WidgetCollection.Starred.colorTag)
        for (tag in ColorTag.entries) {
            val col = WidgetCollection.fromColorTag(tag)
            assertEquals(FsPath.tagPath(tag), col.path)
            assertEquals(tag, col.colorTag)
            assertEquals(tag.label, col.defaultLabel)
            assertEquals(col, WidgetCollection.fromPath(FsPath.tagPath(tag)))
            assertEquals(col, WidgetCollection.fromId(col.id))
        }
        assertEquals(WidgetCollection.Starred, WidgetCollection.fromPath(FsPath.STARRED_ROOT))
        assertEquals(WidgetCollection.Starred, WidgetCollection.fromId("STARRED"))
        assertNull(WidgetCollection.fromId("unknown"))
        assertNull(WidgetCollection.fromPath("recents://"))
    }

    @Test
    fun widgetConfigSerializesParsesAndTogglesViewMode() {
        val cfg = WidgetConfig(WidgetCollection.Urgent, WidgetViewMode.List)
        val raw = cfg.serialize()
        assertEquals(cfg, WidgetConfig.parse(raw))

        val toggled = cfg.withToggledViewMode()
        assertEquals(WidgetConfig(WidgetCollection.Urgent, WidgetViewMode.Grid), toggled)
        assertEquals(WidgetViewMode.List, toggled.viewMode.toggled())

        // Malformed or unknown strings fall back safely without throwing.
        assertNull(WidgetConfig.parse(null))
        assertNull(WidgetConfig.parse(""))
        assertNull(WidgetConfig.parse("nonexistent|Grid"))
        assertEquals(
            WidgetConfig(WidgetCollection.Spec, WidgetViewMode.Grid),
            WidgetConfig.parse("spec|BogusMode"),
        )
        assertEquals(WidgetViewMode.Grid, WidgetViewMode.fromNameOrNull(" grid "))
        assertEquals(WidgetViewMode.List, WidgetViewMode.fromNameOrNull("LIST"))
        assertNull(WidgetViewMode.fromNameOrNull(null))
        assertNull(WidgetViewMode.fromNameOrNull(""))
        assertNull(WidgetViewMode.fromNameOrNull("BogusMode"))
    }

    @Test
    fun setViewModeMacVerificationIsDomainSeparatedAndIdempotent() {
        val secret = "test-secret-key-0123456789abcdef"
        val gridMac = CollectionWidgets.computeSetViewModeMac(secret, 42, WidgetViewMode.Grid)
        val listMac = CollectionWidgets.computeSetViewModeMac(secret, 42, WidgetViewMode.List)
        val legacyToggleMac = CollectionWidgets.computeToggleMac(secret, 42)
        val otherWidgetGridMac = CollectionWidgets.computeSetViewModeMac(secret, 43, WidgetViewMode.Grid)

        assertNotEquals(gridMac, listMac)
        assertNotEquals(gridMac, legacyToggleMac)
        assertNotEquals(gridMac, otherWidgetGridMac)

        assertEquals(
            WidgetViewMode.Grid,
            CollectionWidgets.resolveSetViewModeTarget(secret, 42, "Grid", gridMac),
        )
        assertEquals(
            WidgetViewMode.List,
            CollectionWidgets.resolveSetViewModeTarget(secret, 42, "List", listMac),
        )
        // Cross-mode, cross-widget, legacy toggle, invalid mode, and forged MACs are all rejected.
        assertNull(CollectionWidgets.resolveSetViewModeTarget(secret, 42, "List", gridMac))
        assertNull(CollectionWidgets.resolveSetViewModeTarget(secret, 42, "Grid", listMac))
        assertNull(CollectionWidgets.resolveSetViewModeTarget(secret, 43, "Grid", gridMac))
        assertNull(CollectionWidgets.resolveSetViewModeTarget(secret, 42, "Grid", legacyToggleMac))
        assertNull(CollectionWidgets.resolveSetViewModeTarget(secret, 42, "Bogus", gridMac))
        assertNull(CollectionWidgets.resolveSetViewModeTarget(secret, 0, "Grid", gridMac))
        assertNull(CollectionWidgets.resolveSetViewModeTarget("", 42, "Grid", gridMac))

        // Stable 64-bit item IDs are deterministic across normalization and distinct across paths.
        assertEquals(
            CollectionWidgets.stableItemId("/storage/emulated/0/Documents"),
            CollectionWidgets.stableItemId("/storage/emulated/0/Documents/"),
        )
        assertNotEquals(
            CollectionWidgets.stableItemId("/storage/emulated/0/Documents/a.pdf"),
            CollectionWidgets.stableItemId("/storage/emulated/0/Documents/b.pdf"),
        )
    }

    @Test
    fun pathsForCollectionAndCountsMatchMarks() {
        val marks = Marks(
            starred = setOf("/storage/emulated/0/Documents/report.pdf", "/storage/emulated/0/Pictures/photo.jpg"),
            tags = mapOf(
                "/storage/emulated/0/Documents/report.pdf" to setOf(ColorTag.Urgent, ColorTag.Review),
                "/storage/emulated/0/Download/build.zip" to setOf(ColorTag.Build),
                "/storage/emulated/0/.Wayfinder-Trash/1/deleted.txt" to setOf(ColorTag.Urgent),
            ),
        )
        val trash = "/storage/emulated/0/.Wayfinder-Trash"

        assertEquals(
            listOf("/storage/emulated/0/Documents/report.pdf", "/storage/emulated/0/Pictures/photo.jpg"),
            CollectionWidgets.pathsForCollection(marks, WidgetCollection.Starred, trashRoot = trash),
        )
        assertEquals(
            listOf("/storage/emulated/0/Documents/report.pdf"),
            CollectionWidgets.pathsForCollection(marks, WidgetCollection.Urgent, trashRoot = trash),
        )
        assertEquals(
            listOf("/storage/emulated/0/Download/build.zip"),
            CollectionWidgets.pathsForCollection(marks, WidgetCollection.Build, trashRoot = trash),
        )
        assertTrue(CollectionWidgets.pathsForCollection(marks, WidgetCollection.Archive, trashRoot = trash).isEmpty())

        val counts = CollectionWidgets.itemCountsByCollection(marks, trashRoot = trash)
        assertEquals(2, counts[WidgetCollection.Starred])
        assertEquals(1, counts[WidgetCollection.Urgent])
        assertEquals(1, counts[WidgetCollection.Review])
        assertEquals(0, counts[WidgetCollection.WIP])
        assertEquals(0, counts[WidgetCollection.Approved])
        assertEquals(0, counts[WidgetCollection.Spec])
        assertEquals(1, counts[WidgetCollection.Build])
        assertEquals(0, counts[WidgetCollection.Archive])
    }

    @Test
    fun collectionAndItemMacVerificationRejectsTamperingAndCrossDomainReuse() {
        val secret = "test-secret-key-0123456789abcdef"
        val colMac = CollectionWidgets.computeCollectionMac(secret, WidgetCollection.WIP.id)
        assertEquals(
            WidgetCollection.WIP,
            CollectionWidgets.resolveCollectionTarget(secret, WidgetCollection.WIP.id, colMac),
        )
        assertNull(CollectionWidgets.resolveCollectionTarget(secret, WidgetCollection.Spec.id, colMac))
        assertNull(CollectionWidgets.resolveCollectionTarget(secret, WidgetCollection.WIP.id, "bad-mac"))
        assertNull(CollectionWidgets.resolveCollectionTarget("other-secret", WidgetCollection.WIP.id, colMac))

        val docPath = "/storage/emulated/0/Documents/spec.pdf"
        val folderPath = "/storage/emulated/0/Documents/Designs"
        val zipPath = "/storage/emulated/0/Download/release.zip"
        val apkPath = "/storage/emulated/0/Download/app.apk"
        val remoteFilePath = "onedrive://acc1/Specs/design.docx"
        val remoteFolderPath = "onedrive://acc1/Specs"
        val marks = Marks(
            starred = setOf(docPath, folderPath, zipPath, apkPath, remoteFilePath, remoteFolderPath),
        )
        val trash = "/storage/emulated/0/.Wayfinder-Trash"

        fun resolve(path: String, isDir: Boolean = false, macOverride: String? = null): WidgetItemAction? {
            val mac = macOverride ?: CollectionWidgets.computeItemMac(secret, WidgetCollection.Starred.id, path)
            return CollectionWidgets.resolveItemTarget(
                secretKey = secret,
                collectionId = WidgetCollection.Starred.id,
                itemPath = path,
                presentedMac = mac,
                marks = marks,
                trashRoot = trash,
                isDirHint = isDir,
                isSafeLocalPath = { !it.contains("/data/data/") },
                isLocalDirectory = { it == folderPath },
            )
        }

        // Regular local file opens directly as a local file.
        assertEquals(WidgetItemAction.OpenLocalFile(docPath), resolve(docPath))
        // Local folder opens in Wayfinder.
        assertEquals(WidgetItemAction.OpenInWayfinder(folderPath, openFile = false), resolve(folderPath, isDir = true))
        // Local archive opens in Wayfinder as browsable archive.
        assertEquals(WidgetItemAction.OpenInWayfinder(zipPath, openFile = false), resolve(zipPath))
        // APK opens in Wayfinder (enclosing folder with selection).
        assertEquals(WidgetItemAction.OpenInWayfinder(apkPath, openFile = false), resolve(apkPath))
        // Remote file opens via Wayfinder's staging/open pipeline.
        assertEquals(WidgetItemAction.OpenInWayfinder(remoteFilePath, openFile = true), resolve(remoteFilePath, isDir = false))
        // Remote folder opens directly in Wayfinder.
        assertEquals(WidgetItemAction.OpenInWayfinder(remoteFolderPath, openFile = false), resolve(remoteFolderPath, isDir = true))

        // Unmarked path is rejected even with valid MAC.
        assertNull(resolve("/storage/emulated/0/Documents/unmarked.txt"))
        // Collection MAC cannot be reused as an item MAC (domain separation).
        assertNull(resolve(docPath, macOverride = colMac))
        // Item MAC for Starred cannot be reused under Urgent.
        val starredMac = CollectionWidgets.computeItemMac(secret, WidgetCollection.Starred.id, docPath)
        assertNotEquals(
            starredMac,
            CollectionWidgets.computeItemMac(secret, WidgetCollection.Urgent.id, docPath),
        )
        assertNull(
            CollectionWidgets.resolveItemTarget(
                secretKey = secret,
                collectionId = WidgetCollection.Urgent.id,
                itemPath = docPath,
                presentedMac = starredMac,
                marks = marks,
                trashRoot = trash,
                isDirHint = false,
                isSafeLocalPath = { true },
                isLocalDirectory = { false },
            ),
        )
    }

    @Test
    fun gridColumnsAndInSampleSizeScaleResponsivelyForLargeScreens() {
        assertEquals(2, CollectionWidgets.gridColumnCountForWidthDp(180))
        assertEquals(2, CollectionWidgets.gridColumnCountForWidthDp(259))
        assertEquals(3, CollectionWidgets.gridColumnCountForWidthDp(320))
        assertEquals(4, CollectionWidgets.gridColumnCountForWidthDp(460))
        assertEquals(5, CollectionWidgets.gridColumnCountForWidthDp(620))
        assertEquals(6, CollectionWidgets.gridColumnCountForWidthDp(800))

        assertEquals(1, CollectionWidgets.computeInSampleSize(120, 90, 160, 120))
        assertEquals(4, CollectionWidgets.computeInSampleSize(640, 480, 160, 120))
        assertEquals(16, CollectionWidgets.computeInSampleSize(3840, 2160, 160, 120))
        assertEquals(1, CollectionWidgets.computeInSampleSize(0, 0, 160, 120))
    }

    @Test
    fun sortWidgetItemsPlacesFoldersFirstThenCaseInsensitiveName() {
        val items = listOf(
            WidgetFileItem("/a/zebra.txt", "zebra.txt", isDir = false, kind = FileKind.Text, size = 10, modified = 1, subtitle = "Text file", isRemote = false, isArchive = false, isApk = false, canThumbnail = false),
            WidgetFileItem("/a/Alpha", "Alpha", isDir = true, kind = FileKind.Folder, size = 0, modified = 2, subtitle = "Folder", isRemote = false, isArchive = false, isApk = false, canThumbnail = false),
            WidgetFileItem("/a/beta.png", "beta.png", isDir = false, kind = FileKind.Image, size = 500, modified = 3, subtitle = "Image", isRemote = false, isArchive = false, isApk = false, canThumbnail = true),
            WidgetFileItem("/a/docs", "docs", isDir = true, kind = FileKind.Folder, size = 0, modified = 4, subtitle = "Folder", isRemote = false, isArchive = false, isApk = false, canThumbnail = false),
        )
        val sorted = CollectionWidgets.sortItems(items)
        assertEquals(listOf("Alpha", "docs", "beta.png", "zebra.txt"), sorted.map { it.name })
        assertNotNull(CollectionWidgets.formatSubtitle(sorted[0], "Internal storage", ""))
        assertEquals("Folder · Internal storage", CollectionWidgets.formatSubtitle(sorted[0], "Internal storage", ""))
        assertEquals("500 B · a", CollectionWidgets.formatSubtitle(sorted[2], "a", "500 B"))
        assertFalse(CollectionWidgets.isEligibleWidgetPath("/storage/emulated/0/../etc/passwd", null))
        assertFalse(CollectionWidgets.isEligibleWidgetPath("/storage/emulated/0/Android/data/com.foo/a.txt", null))
        assertFalse(CollectionWidgets.isEligibleWidgetPath("/storage/emulated/0/Android/obb/com.foo/main.obb", null))
        assertFalse(CollectionWidgets.isEligibleWidgetPath("/storage/emulated/0/Android/data/com.foo/archive.zip!/x.txt", null))
        assertFalse(AppShortcuts.isSafeLocalPathSyntax("/storage/emulated/0/Android/data/com.foo", null))
        assertFalse(AppShortcuts.isSafeLocalPathSyntax("/storage/emulated/0/Android/obb/com.foo", null))
        assertFalse(CollectionWidgets.isEligibleWidgetPath("starred://", null))
        assertTrue(CollectionWidgets.isEligibleWidgetPath("/storage/emulated/0/Documents/a.pdf", "/storage/emulated/0/.Wayfinder-Trash"))
    }

    @Test
    fun resolveItemTargetChecksOuterZipLocalSafetyAndBitmapBudgetAndExtensionlessNames() {
        assertEquals(512 * 1024, CollectionWidgets.MAX_COLLECTION_BITMAP_BYTES)
        assertFalse(CollectionWidgets.inferNonLocalIsDir("README"))
        assertFalse(CollectionWidgets.inferNonLocalIsDir("Makefile"))
        assertFalse(CollectionWidgets.inferNonLocalIsDir("Dockerfile"))
        assertTrue(CollectionWidgets.inferNonLocalIsDir("Projects"))

        val secret = "test-secret-key-0123456789abcdef"
        val unsafeZipInner = "/data/data/com.droid.wayfinder/files/secret.zip!/notes.txt"
        val safeZipInner = "/storage/emulated/0/Download/bundle.zip!/notes.txt"
        val marks = Marks(starred = setOf(unsafeZipInner, safeZipInner))
        val trash = "/storage/emulated/0/.Wayfinder-Trash"

        assertNull(
            CollectionWidgets.resolveItemTarget(
                secretKey = secret,
                collectionId = WidgetCollection.Starred.id,
                itemPath = unsafeZipInner,
                presentedMac = CollectionWidgets.computeItemMac(secret, WidgetCollection.Starred.id, unsafeZipInner),
                marks = marks,
                trashRoot = trash,
                isDirHint = false,
                isSafeLocalPath = { !it.contains("/data/data/") },
                isLocalDirectory = { false },
            ),
        )
        assertEquals(
            WidgetItemAction.OpenInWayfinder(safeZipInner, openFile = true),
            CollectionWidgets.resolveItemTarget(
                secretKey = secret,
                collectionId = WidgetCollection.Starred.id,
                itemPath = safeZipInner,
                presentedMac = CollectionWidgets.computeItemMac(secret, WidgetCollection.Starred.id, safeZipInner),
                marks = marks,
                trashRoot = trash,
                isDirHint = false,
                isSafeLocalPath = { !it.contains("/data/data/") },
                isLocalDirectory = { false },
            ),
        )
    }
}
