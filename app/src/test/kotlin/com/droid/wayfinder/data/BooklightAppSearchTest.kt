// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BooklightAppSearchTest {

    private val primaryRoot = "/storage/emulated/0"
    private val trashRoot = "/storage/emulated/0/.Wayfinder-Trash"
    private val secretKey = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    @Test
    fun documentIdAndLaunchTokenAreDeterministicAndConstantTimeVerified() {
        val path = "/storage/emulated/0/Documents/Quarterly-Report.pdf"
        val id1 = BooklightAppSearch.documentId(path, secretKey)
        val id2 = BooklightAppSearch.documentId("/storage/emulated/0/Documents//Quarterly-Report.pdf", secretKey)
        assertEquals(id1, id2)
        assertTrue(id1.startsWith("wf_"))

        val token = BooklightAppSearch.computeLaunchToken(secretKey, id1, path)
        assertEquals(64, token.length)
        assertTrue(BooklightAppSearch.verifyLaunchToken(secretKey, id1, path, token))
        assertFalse(BooklightAppSearch.verifyLaunchToken(secretKey, id1, "/storage/emulated/0/Documents/Other.pdf", token))
        assertFalse(BooklightAppSearch.verifyLaunchToken("wrong-secret", id1, path, token))
        assertFalse(BooklightAppSearch.verifyLaunchToken(secretKey, id1, path, token.dropLast(1) + "0".takeIf { token.last() != '0' }.orEmpty().ifEmpty { "1" }))
    }

    @Test
    fun planDocumentsPrioritizesStarredPinnedRecentsAndScrubsRemoteIdentifiers() {
        val marks = Marks(
            starred = setOf("/storage/emulated/0/Documents/Passport.pdf"),
            tags = mapOf("/storage/emulated/0/Notes/todo.md" to setOf(ColorTag.Urgent, ColorTag.Spec)),
        )
        val dirIndex = DirectoryIndex.EMPTY.withEntries(
            listOf(
                IndexedDirectory("/storage/emulated/0/Download", "Download", depth = 1, source = DirectorySource.STANDARD),
                IndexedDirectory("/storage/emulated/0/Projects/wayfinder", "wayfinder", depth = 2, source = DirectorySource.VISITED),
                IndexedDirectory("/storage/emulated/0/.secret_dir", ".secret_dir", isHidden = true, depth = 1, source = DirectorySource.INDEXED),
            ),
        )
        val recentAndKnownFiles = listOf(
            FileEntry("/storage/emulated/0/Documents/Passport.pdf", "Passport.pdf", isDir = false, size = 120_000L, modified = 1_700_000_500_000L),
            FileEntry("/storage/emulated/0/Notes/todo.md", "todo.md", isDir = false, size = 48L, modified = 1_700_000_400_000L),
            FileEntry("gdrive://alex@example.com/1AbC999", "Q4 Roadmap.xlsx", isDir = false, size = 42_000L, modified = 1_700_000_300_000L),
            FileEntry("smb://192.168.1.50/media/DesignSpec.png", "DesignSpec.png", isDir = false, size = 88_000L, modified = 1_700_000_200_000L),
            FileEntry("/storage/emulated/0/.Wayfinder-Trash/deleted.txt", "deleted.txt", isDir = false, size = 10L, modified = 1_700_000_600_000L),
            FileEntry("/storage/emulated/0/Android/data/com.other/secret.db", "secret.db", isDir = false, size = 10L, modified = 1_700_000_600_000L),
        )

        val docs = BooklightAppSearch.planDocuments(
            primaryStorageRoot = primaryRoot,
            rootLabels = mapOf(
                primaryRoot to "Internal storage",
                "gdrive://alex@example.com/root" to "Drive (alex@example.com)",
                "smb://192.168.1.50/media" to "media on 192.168.1.50",
            ),
            pins = listOf("/storage/emulated/0/Download"),
            marks = marks,
            directoryIndex = dirIndex,
            knownFiles = recentAndKnownFiles,
            includeHidden = false,
            trashRoot = trashRoot,
            secretKey = secretKey,
            readTextSnippet = { entry ->
                if (entry.name == "todo.md") "Ship Booklight AppSearch prototype on Friday" else null
            },
        )

        val byName = docs.associateBy { it.name }
        assertTrue("Passport.pdf" in byName)
        assertTrue("todo.md" in byName)
        assertTrue("Downloads" in byName)
        assertTrue("wayfinder" in byName)
        assertTrue("Q4 Roadmap.xlsx" in byName)
        assertTrue("DesignSpec.png" in byName)

        // Hidden, trash, and Android/data items are excluded
        assertFalse(".secret_dir" in byName)
        assertFalse("deleted.txt" in byName)
        assertFalse("secret.db" in byName)

        // Starred & tagged items get boosted score, tag keywords, and text snippet
        val passport = byName.getValue("Passport.pdf")
        val download = byName.getValue("Downloads")
        val wayfinderDir = byName.getValue("wayfinder")
        assertTrue(passport.score > wayfinderDir.score)
        assertTrue(download.score > wayfinderDir.score)
        assertTrue(passport.keywords.contains("starred"))
        assertTrue(passport.keywords.contains("pdf"))
        assertEquals("Documents", passport.subtitle)
        assertEquals("/storage/emulated/0/Documents/Passport.pdf", passport.localFallbackPath)

        val todo = byName.getValue("todo.md")
        assertTrue(todo.keywords.contains("urgent"))
        assertTrue(todo.keywords.contains("spec"))
        assertEquals("Ship Booklight AppSearch prototype on Friday", todo.snippet)

        // Remote cloud and SMB documents never expose email addresses, IPs, or remote URIs
        val gdriveDoc = byName.getValue("Q4 Roadmap.xlsx")
        assertNull("Remote items must omit localFallbackPath", gdriveDoc.localFallbackPath)
        assertFalse(gdriveDoc.subtitle.contains("alex@example.com"))
        assertFalse(gdriveDoc.keywords.contains("alex@example.com"))
        assertEquals("Google Drive", gdriveDoc.subtitle)

        val smbDoc = byName.getValue("DesignSpec.png")
        assertNull(smbDoc.localFallbackPath)
        assertFalse(smbDoc.subtitle.contains("192.168.1.50"))
        assertFalse(smbDoc.keywords.contains("192.168.1.50"))
    }

    @Test
    fun resolveIncomingAppSearchTargetValidatesTokenLedgerAndFallback() {
        val localFile = "/storage/emulated/0/Documents/Notes.txt"
        val remoteFile = "onedrive://acc-123/Specs/Architecture.md"
        val localId = BooklightAppSearch.documentId(localFile, secretKey)
        val remoteId = BooklightAppSearch.documentId(remoteFile, secretKey)
        val localToken = BooklightAppSearch.computeLaunchToken(secretKey, localId, localFile)
        val remoteToken = BooklightAppSearch.computeLaunchToken(secretKey, remoteId, remoteFile)

        val ledger = mapOf(remoteId to remoteFile)

        // 1. Remote target resolves via private ledger + valid HMAC token
        val resolvedRemote = BooklightAppSearch.resolveTargetPath(
            secretKey = secretKey,
            documentId = remoteId,
            presentedToken = remoteToken,
            localFallbackPath = null,
            ledger = ledger,
            trashRoot = trashRoot,
            isSafeLocalTarget = { true },
            isValidRemoteTarget = { it == remoteFile },
        )
        assertEquals(remoteFile, resolvedRemote)

        // 2. Local target resolves via localFallbackPath even if ledger is empty, provided HMAC matches
        val resolvedLocal = BooklightAppSearch.resolveTargetPath(
            secretKey = secretKey,
            documentId = localId,
            presentedToken = localToken,
            localFallbackPath = localFile,
            ledger = emptyMap(),
            trashRoot = trashRoot,
            isSafeLocalTarget = { it == localFile },
            isValidRemoteTarget = { false },
        )
        assertEquals(localFile, resolvedLocal)

        // 3. Forged token or signed-out remote account is rejected
        assertNull(
            BooklightAppSearch.resolveTargetPath(
                secretKey = secretKey,
                documentId = remoteId,
                presentedToken = localToken,
                localFallbackPath = null,
                ledger = ledger,
                trashRoot = trashRoot,
                isSafeLocalTarget = { true },
                isValidRemoteTarget = { true },
            ),
        )
        assertNull(
            BooklightAppSearch.resolveTargetPath(
                secretKey = secretKey,
                documentId = remoteId,
                presentedToken = remoteToken,
                localFallbackPath = null,
                ledger = ledger,
                trashRoot = trashRoot,
                isSafeLocalTarget = { true },
                isValidRemoteTarget = { false },
            ),
        )
    }

    @Test
    fun sanitizeBooklightQueryStripsControlsAndCapsLength() {
        val clean = BooklightAppSearch.sanitizeQuery("  \u202Einvoice\u0000 2026\n\tpdf  ")
        assertEquals("invoice 2026 pdf", clean)
        assertNull(BooklightAppSearch.sanitizeQuery("   \u0000\u202E  "))
    }
}
