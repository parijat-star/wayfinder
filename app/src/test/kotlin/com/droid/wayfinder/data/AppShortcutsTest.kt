// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppShortcutsTest {
    private val primary = "/storage/emulated/0"
    private val trashRoot = "/storage/emulated/0/.Wayfinder-Trash"
    private val keyA = "install-secret-key-alpha-0123456789abcdef"
    private val keyB = "install-secret-key-bravo-fedcba9876543210"

    @Test
    fun defaultFiveFoldersMapLabelsIconsRanksAndExposeLocalPath() {
        val pins = listOf(
            "$primary/Download",
            "$primary/Documents",
            "$primary/Pictures",
            "$primary/Music",
            "$primary/Movies",
        )
        val specs = AppShortcuts.planShortcuts(
            pins = pins,
            maxCount = 5,
            primaryStorageRoot = primary,
            trashRoot = trashRoot,
            secretKey = keyA,
        )

        assertEquals(5, specs.size)
        assertEquals(listOf("Downloads", "Documents", "Pictures", "Music", "Movies"), specs.map { it.shortLabel })
        assertEquals(listOf("Downloads", "Documents", "Pictures", "Music", "Movies"), specs.map { it.longLabel })
        assertEquals(
            listOf(
                ShortcutIconKind.Downloads,
                ShortcutIconKind.Documents,
                ShortcutIconKind.Pictures,
                ShortcutIconKind.Music,
                ShortcutIconKind.Movies,
            ),
            specs.map { it.icon },
        )
        assertEquals(listOf(0, 1, 2, 3, 4), specs.map { it.rank })
        assertTrue(specs.all { it.exposePathExtra })
    }

    @Test
    fun shortcutIdsAreHmacSaltedPerInstallationKeyAndMacVerifiesStrictly() {
        val remotePath = "onedrive://alex@example.com/Specs"
        val idA = AppShortcuts.shortcutId(remotePath, keyA)
        val idB = AppShortcuts.shortcutId(remotePath, keyB)
        assertNotEquals("Different installation keys must yield distinct shortcut IDs", idA, idB)

        val localPath = "$primary/Download"
        val localId = AppShortcuts.shortcutId(localPath, keyA)
        val validMac = AppShortcuts.computeShortcutMac(keyA, localId, localPath)

        assertTrue(AppShortcuts.verifyShortcutMac(keyA, localId, localPath, validMac))
        assertFalse("Wrong secret key must fail MAC verification", AppShortcuts.verifyShortcutMac(keyB, localId, localPath, validMac))
        assertFalse("Tampered path must fail MAC verification", AppShortcuts.verifyShortcutMac(keyA, localId, "$primary/Documents", validMac))
        assertFalse("Tampered shortcutId must fail MAC verification", AppShortcuts.verifyShortcutMac(keyA, idB, localPath, validMac))
        assertFalse("Missing MAC must fail verification", AppShortcuts.verifyShortcutMac(keyA, localId, localPath, null))
        assertFalse("Truncated MAC must fail verification", AppShortcuts.verifyShortcutMac(keyA, localId, localPath, validMac.take(32)))
    }

    @Test
    fun mirrorsCustomSidebarPinsInOrderAndClampsToDeviceLimit() {
        val pins = listOf(
            "$primary/Projects",
            "$primary/Work/Invoices",
            "$primary/Download",
            "$primary/Documents",
            "$primary/Pictures",
            "$primary/Music",
        )

        val top4 = AppShortcuts.planShortcuts(pins = pins, maxCount = 4, primaryStorageRoot = primary, secretKey = keyA)
        assertEquals(listOf("Projects", "Invoices", "Downloads", "Documents"), top4.map { it.shortLabel })
        assertEquals(listOf(0, 1, 2, 3), top4.map { it.rank })
        assertEquals(ShortcutIconKind.Folder, top4[0].icon)
        assertEquals(ShortcutIconKind.Folder, top4[1].icon)
        assertEquals(ShortcutIconKind.Downloads, top4[2].icon)

        val cappedAtMax = AppShortcuts.planShortcuts(pins = pins, maxCount = 15, primaryStorageRoot = primary, secretKey = keyA)
        assertEquals(AppShortcuts.MAX_SHORTCUTS, cappedAtMax.size)

        val zero = AppShortcuts.planShortcuts(pins = pins, maxCount = 0, primaryStorageRoot = primary, secretKey = keyA)
        assertTrue(zero.isEmpty())
    }

    @Test
    fun skipsIneligibleVirtualArchiveTrashDuplicateAndUnsafePins() {
        val pins = listOf(
            FsPath.RECENTS_ROOT,
            "$primary/archive.zip!/inner",
            "$trashRoot/deleted",
            "$primary/Documents/notes.txt",
            "$primary/Projects",
            "$primary/Projects/",
            "$primary/../etc",
            "$primary/bad\u0000dir",
            "$primary/Download",
        )
        val dirs = setOf("$primary/Projects", "$primary/Download")
        val specs = AppShortcuts.planShortcuts(
            pins = pins,
            maxCount = 5,
            primaryStorageRoot = primary,
            trashRoot = trashRoot,
            secretKey = keyA,
            isPinEligible = { it in dirs },
        )

        assertEquals(listOf("$primary/Projects", "$primary/Download"), specs.map { it.path })
        assertEquals(listOf(0, 1), specs.map { it.rank })
    }

    @Test
    fun scrubsEmailsHostnamesIpsAndOpaqueDriveIdsFromRemoteLabelsAndDisambiguation() {
        val pins = listOf(
            "saf://drive_mount_1",
            "smb://10.20.30.40/finance",
            "gdrive://alex@example.com/1BxiMVs0XRA5nFMdKvBdBZjgmUUqptlbs74OgvE2upms",
            "onedrive://alex@example.com/Reports",
            "smb://10.20.30.40/Reports",
        )
        val rootLabels = mapOf(
            "saf://drive_mount_1" to "Drive (alex@example.com)",
            "smb://10.20.30.40/finance" to "finance on 10.20.30.40",
        )
        val specs = AppShortcuts.planShortcuts(
            pins = pins,
            maxCount = 5,
            primaryStorageRoot = primary,
            rootLabels = rootLabels,
            secretKey = keyA,
        )

        assertEquals(5, specs.size)
        assertEquals("Google Drive", specs[0].shortLabel)
        assertEquals("finance", specs[1].shortLabel)
        assertEquals("Google Drive", specs[2].shortLabel)
        assertEquals("Reports", specs[3].shortLabel)
        assertEquals("Reports (OneDrive)", specs[3].longLabel)
        assertEquals("Reports", specs[4].shortLabel)
        assertEquals("Reports (Network share)", specs[4].longLabel)

        for (spec in specs) {
            assertFalse("Remote shortcut must not expose path extra", spec.exposePathExtra)
            assertFalse("Label leaked email: ${spec.longLabel}", spec.longLabel.contains("@"))
            assertFalse("Label leaked IP: ${spec.longLabel}", spec.longLabel.contains("10.20.30.40"))
            assertFalse("Label leaked opaque ID: ${spec.longLabel}", spec.longLabel.contains("1BxiMVs"))
            assertFalse("ID leaked email: ${spec.id}", spec.id.contains("example.com"))
        }
    }

    @Test
    fun disambiguatesDuplicateLocalFolderNamesInLongLabelAndProducesDistinctIds() {
        val pins = listOf(
            "$primary/Work/Reports",
            "$primary/Personal/Reports",
            "$primary/Download",
        )
        val specs = AppShortcuts.planShortcuts(
            pins = pins,
            maxCount = 5,
            primaryStorageRoot = primary,
            secretKey = keyA,
        )

        assertEquals(3, specs.size)
        assertNotEquals(specs[0].id, specs[1].id)
        assertEquals("Reports", specs[0].shortLabel)
        assertEquals("Reports (Work)", specs[0].longLabel)
        assertEquals("Reports", specs[1].shortLabel)
        assertEquals("Reports (Personal)", specs[1].longLabel)
        assertEquals("Downloads", specs[2].longLabel)
    }

    @Test
    fun resolveTargetPathRequiresValidMacAndBlocksSpoofedPaths() {
        val pinned = listOf("onedrive://acct123/Work", "$primary/Download")
        val remoteId = AppShortcuts.shortcutId("onedrive://acct123/Work", keyA)
        val remoteMac = AppShortcuts.computeShortcutMac(keyA, remoteId, null)

        val resolvedRemote = AppShortcuts.resolveTargetPath(
            secretKey = keyA,
            shortcutId = remoteId,
            pathExtra = null,
            presentedMac = remoteMac,
            pinnedPaths = pinned,
            trashRoot = trashRoot,
            isSafeLocalDirectory = { true },
            isValidRemotePath = { true },
        )
        assertEquals("onedrive://acct123/Work", resolvedRemote)

        // Unsigned intent (null MAC) is rejected even for a pinned folder.
        assertNull(
            AppShortcuts.resolveTargetPath(
                secretKey = keyA,
                shortcutId = remoteId,
                pathExtra = null,
                presentedMac = null,
                pinnedPaths = pinned,
                trashRoot = trashRoot,
                isSafeLocalDirectory = { true },
                isValidRemotePath = { true },
            ),
        )

        // Signed unpinned local desktop shortcut continues to resolve when safe.
        val unpinnedLocal = "$primary/CustomFolder"
        val localId = AppShortcuts.shortcutId(unpinnedLocal, keyA)
        val localMac = AppShortcuts.computeShortcutMac(keyA, localId, unpinnedLocal)
        assertEquals(
            unpinnedLocal,
            AppShortcuts.resolveTargetPath(
                secretKey = keyA,
                shortcutId = localId,
                pathExtra = unpinnedLocal,
                presentedMac = localMac,
                pinnedPaths = listOf("$primary/Download"),
                trashRoot = trashRoot,
                isSafeLocalDirectory = { it == unpinnedLocal },
            ),
        )

        //Traversal and trash paths are rejected even if signed.
        val traversal = "$primary/Download/../../etc"
        val travId = AppShortcuts.shortcutId(traversal, keyA)
        val travMac = AppShortcuts.computeShortcutMac(keyA, travId, traversal)
        assertNull(
            AppShortcuts.resolveTargetPath(
                secretKey = keyA,
                shortcutId = travId,
                pathExtra = traversal,
                presentedMac = travMac,
                pinnedPaths = emptyList(),
                trashRoot = trashRoot,
                isSafeLocalDirectory = { true },
            ),
        )
    }

    @Test
    fun stripsUnicodeBidiOverridesAndNeverSplitsSurrogatePairs() {
        val bidiName = "Docs\u202Egpj.exe\u202C\u2066test\u2069"
        val cleaned = AppShortcuts.sanitizeLabel(bidiName)
        assertEquals("Docsgpj.exetest", cleaned)
        assertTrue(cleaned.none { it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' })

        // Place a 2-char emoji surrogate pair (\uD83D\uDCC1) right across the cut boundary (index 23..24 for maxLen=25).
        val prefix23 = "A".repeat(23)
        val withEmoji = prefix23 + "\uD83D\uDCC1Z"
        val truncated = AppShortcuts.truncateLabel(withEmoji, 25)
        assertTrue(truncated.length <= 25)
        assertFalse("Truncated label must not end with dangling high surrogate", truncated.any { it.isHighSurrogate() && !truncated.contains("\uD83D\uDCC1") })
        assertEquals(prefix23 + "…", truncated)
    }

    @Test
    fun looksLikeRegularFileNameDistinguishesFilesFromFolders() {
        assertTrue(AppShortcuts.looksLikeRegularFileName("budget.pdf"))
        assertTrue(AppShortcuts.looksLikeRegularFileName("movie.mp4"))
        assertTrue(AppShortcuts.looksLikeRegularFileName("release.apk"))
        assertFalse(AppShortcuts.looksLikeRegularFileName("Specs"))
        assertFalse(AppShortcuts.looksLikeRegularFileName("v2.0"))
        assertFalse(AppShortcuts.looksLikeRegularFileName(".config"))
    }

    @Test
    fun standardDisplayLabelUsesLocalizedStringsOnlyForPrimaryRootChildren() {
        val fr = StandardFolderLabels(
            downloads = "Téléchargements",
            documents = "Documents",
            pictures = "Images",
            music = "Musique",
            movies = "Films",
        )
        assertEquals("Téléchargements", AppShortcuts.standardDisplayLabel("$primary/Download", primary, fr))
        assertEquals("Images", AppShortcuts.standardDisplayLabel("$primary/Pictures", primary, fr))
        assertNull(AppShortcuts.standardDisplayLabel("$primary/Work/Download", primary, fr))
        assertFalse(AppShortcuts.isSafeLocalPathSyntax("relative/Download"))
    }
}
