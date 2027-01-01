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
    val id2 =
      BooklightAppSearch.documentId(
        "/storage/emulated/0/Documents//Quarterly-Report.pdf",
        secretKey,
      )
    assertEquals(id1, id2)
    assertTrue(id1.startsWith("wf_"))

    val token = BooklightAppSearch.computeLaunchToken(secretKey, id1, path)
    assertEquals(64, token.length)
    assertTrue(BooklightAppSearch.verifyLaunchToken(secretKey, id1, path, token))
    assertFalse(
      BooklightAppSearch.verifyLaunchToken(
        secretKey,
        id1,
        "/storage/emulated/0/Documents/Other.pdf",
        token,
      ),
    )
    assertFalse(BooklightAppSearch.verifyLaunchToken("wrong-secret", id1, path, token))
    assertFalse(
      BooklightAppSearch.verifyLaunchToken(
        secretKey,
        id1,
        path,
        token.dropLast(1) + "0".takeIf { token.last() != '0' }.orEmpty().ifEmpty { "1" },
      ),
    )
  }

  @Test
  fun planDocumentsPrioritizesStarredPinnedRecentsAndScrubsRemoteIdentifiers() {
    val marks =
      Marks(
        starred =
          setOf(
            "/storage/emulated/0/Documents/Passport.pdf",
            "/storage/emulated/0/.ssh/id_rsa.txt",
          ),
        tags =
          mapOf(
            "/storage/emulated/0/Notes/todo.md" to setOf(ColorTag.Urgent, ColorTag.Spec),
            "/storage/emulated/0/.config/tokens.json" to setOf(ColorTag.Urgent),
          ),
      )
    val dirIndex =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(
            "/storage/emulated/0/Download",
            "Download",
            depth = 1,
            source = DirectorySource.STANDARD,
          ),
          IndexedDirectory(
            "/storage/emulated/0/Projects/wayfinder",
            "wayfinder",
            depth = 2,
            source = DirectorySource.VISITED,
          ),
          IndexedDirectory(
            "/storage/emulated/0/.secret_dir",
            ".secret_dir",
            isHidden = true,
            depth = 1,
            source = DirectorySource.INDEXED,
          ),
        ),
      )
    val recentAndKnownFiles =
      listOf(
        FileEntry(
          "/storage/emulated/0/Documents/Passport.pdf",
          "Passport.pdf",
          isDir = false,
          size = 120_000L,
          modified = 1_700_000_500_000L,
        ),
        FileEntry(
          "/storage/emulated/0/Notes/todo.md",
          "todo.md",
          isDir = false,
          size = 48L,
          modified = 1_700_000_400_000L,
        ),
        FileEntry(
          "/storage/emulated/0/.ssh/id_rsa.txt",
          "id_rsa.txt",
          isDir = false,
          size = 64L,
          modified = 1_700_000_450_000L,
        ),
        FileEntry(
          "/storage/emulated/0/.config/tokens.json",
          "tokens.json",
          isDir = false,
          size = 64L,
          modified = 1_700_000_450_000L,
        ),
        FileEntry(
          "gdrive://alex@example.com/1AbC999",
          "Q4 Roadmap.xlsx",
          isDir = false,
          size = 42_000L,
          modified = 1_700_000_300_000L,
        ),
        FileEntry(
          "smb://192.168.1.50/media/DesignSpec.png",
          "DesignSpec.png",
          isDir = false,
          size = 88_000L,
          modified = 1_700_000_200_000L,
        ),
        FileEntry(
          "/storage/emulated/0/.Wayfinder-Trash/deleted.txt",
          "deleted.txt",
          isDir = false,
          size = 10L,
          modified = 1_700_000_600_000L,
        ),
        FileEntry(
          "/storage/emulated/0/Android/data/com.other/secret.db",
          "secret.db",
          isDir = false,
          size = 10L,
          modified = 1_700_000_600_000L,
        ),
      )

    val docs =
      BooklightAppSearch.planDocuments(
        primaryStorageRoot = primaryRoot,
        rootLabels =
          mapOf(
            primaryRoot to "Internal storage",
            "gdrive://alex@example.com/root" to "Drive (alex@example.com)",
            "smb://192.168.1.50/media" to "media on 192.168.1.50",
          ),
        pins = listOf("/storage/emulated/0/Download", "/storage/emulated/0/.ssh"),
        marks = marks,
        directoryIndex = dirIndex,
        knownFiles = recentAndKnownFiles,
        includeHidden = false,
        trashRoot = trashRoot,
        secretKey = secretKey,
      )

    val byName = docs.associateBy { it.name }
    assertTrue("Passport.pdf" in byName)
    assertTrue("todo.md" in byName)
    assertTrue("Downloads" in byName)
    assertTrue("wayfinder" in byName)
    assertTrue("Q4 Roadmap.xlsx" in byName)
    assertTrue("DesignSpec.png" in byName)

    // Hidden (even if starred/tagged/pinned), trash, and Android/data items are excluded
    assertFalse(".secret_dir" in byName)
    assertFalse(".ssh" in byName)
    assertFalse("id_rsa.txt" in byName)
    assertFalse("tokens.json" in byName)
    assertFalse("deleted.txt" in byName)
    assertFalse("secret.db" in byName)

    // Starred & tagged items get boosted score and tag keywords, while staying strictly
    // metadata-only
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
    assertNull(
      "AppSearch indexing must be strictly metadata-only (no file content snippets)",
      todo.snippet,
    )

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

    val ledger =
      mapOf(
        localId to localFile,
        remoteId to remoteFile,
      )

    // 1. Remote target resolves via private ledger + valid HMAC token
    val resolvedRemote =
      BooklightAppSearch.resolveTargetPath(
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

    // 2. Local target resolves when present in the active ledger and HMAC matches
    val resolvedLocal =
      BooklightAppSearch.resolveTargetPath(
        secretKey = secretKey,
        documentId = localId,
        presentedToken = localToken,
        localFallbackPath = localFile,
        ledger = ledger,
        trashRoot = trashRoot,
        isSafeLocalTarget = { it == localFile },
        isValidRemoteTarget = { false },
      )
    assertEquals(localFile, resolvedLocal)

    // 3. Local target MUST NOT resolve via localFallbackPath once removed from ledger (revokes
    // replay after disable)
    assertNull(
      "Local targets absent from ledger must be rejected even if localFallbackPath & HMAC match",
      BooklightAppSearch.resolveTargetPath(
        secretKey = secretKey,
        documentId = localId,
        presentedToken = localToken,
        localFallbackPath = localFile,
        ledger = emptyMap(),
        trashRoot = trashRoot,
        isSafeLocalTarget = { it == localFile },
        isValidRemoteTarget = { false },
      ),
    )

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

  @Test
  fun allowedBooklightCertHexesEnforcesStrictReleaseAllowlistAndDebugDevKeys() {
    val selfDevCert = "aa".repeat(32)
    val releaseAllowed =
      BooklightAppSearch.allowedBooklightCertHexes(
        isDebugBuild = false,
        selfDebugCertHexes = listOf(selfDevCert),
      )
    assertEquals(setOf(BooklightAppSearch.BOOKLIGHT_PLAY_RELEASE_CERT_SHA256), releaseAllowed)

    val debugAllowed =
      BooklightAppSearch.allowedBooklightCertHexes(
        isDebugBuild = true,
        selfDebugCertHexes = listOf(selfDevCert.uppercase(), "not-valid-hex", "1234"),
      )
    assertEquals(
      setOf(BooklightAppSearch.BOOKLIGHT_PLAY_RELEASE_CERT_SHA256, selfDevCert),
      debugAllowed,
    )
    assertFalse("not-valid-hex" in debugAllowed)

    for (hex in debugAllowed) {
      val bytes = BooklightAppSearch.hexToSha256Bytes(hex)
      assertNotNull("Expected valid 32-byte digest for $hex", bytes)
      assertEquals(32, bytes!!.size)
    }
    assertNull(BooklightAppSearch.hexToSha256Bytes("zz".repeat(32)))
    assertNull(BooklightAppSearch.hexToSha256Bytes("ab"))
  }

  @Test
  fun planDocumentsExcludesRootAndroidBuildDirsDeepAutoIndexedDirsJunkFilesAndExcludedSubtrees() {
    val dirIndex =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(
            "$primaryRoot/Documents",
            "Documents",
            depth = 1,
            source = DirectorySource.STANDARD,
          ),
          IndexedDirectory(
            "$primaryRoot/Android",
            "Android",
            depth = 1,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "$primaryRoot/Android/media/com.whatsapp",
            "com.whatsapp",
            depth = 3,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "$primaryRoot/Projects/app/build/intermediates",
            "intermediates",
            depth = 4,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "$primaryRoot/Projects/web/node_modules/react",
            "react",
            depth = 4,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "$primaryRoot/Unpacked/a/b/c/deep_noise",
            "deep_noise",
            depth = 5,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "$primaryRoot/Unpacked/a/b/c/visited_deep",
            "visited_deep",
            depth = 5,
            source = DirectorySource.VISITED,
          ),
          IndexedDirectory(
            "$primaryRoot/Pictures/NoMediaPack",
            "NoMediaPack",
            depth = 2,
            source = DirectorySource.INDEXED,
          ),
        ),
      )
    val candidateFiles =
      listOf(
        FileEntry(
          "$primaryRoot/Documents/CleanReport.pdf",
          "CleanReport.pdf",
          isDir = false,
          size = 10_000L,
          modified = 1_700_000_500_000L,
        ),
        FileEntry(
          "$primaryRoot/Android/media/com.whatsapp/sticker.webp",
          "sticker.webp",
          isDir = false,
          size = 1_000L,
          modified = 1_700_000_500_000L,
        ),
        FileEntry(
          "$primaryRoot/Projects/app/build/outputs/classes.dex",
          "classes.dex",
          isDir = false,
          size = 1_000L,
          modified = 1_700_000_500_000L,
        ),
        FileEntry(
          "$primaryRoot/Projects/web/node_modules/pkg/index.js",
          "index.js",
          isDir = false,
          size = 500L,
          modified = 1_700_000_500_000L,
        ),
        FileEntry(
          "$primaryRoot/Documents/Foo.class",
          "Foo.class",
          isDir = false,
          size = 500L,
          modified = 1_700_000_500_000L,
        ),
        FileEntry(
          "$primaryRoot/Documents/partial.crdownload",
          "partial.crdownload",
          isDir = false,
          size = 500L,
          modified = 1_700_000_500_000L,
        ),
        FileEntry(
          "$primaryRoot/Documents/scratch.tmp",
          "scratch.tmp",
          isDir = false,
          size = 500L,
          modified = 1_700_000_500_000L,
        ),
        FileEntry(
          "$primaryRoot/Documents/notes.txt~",
          "notes.txt~",
          isDir = false,
          size = 500L,
          modified = 1_700_000_500_000L,
        ),
        FileEntry(
          "$primaryRoot/Documents/Thumbs.db",
          "Thumbs.db",
          isDir = false,
          size = 500L,
          modified = 1_700_000_500_000L,
        ),
        FileEntry(
          "$primaryRoot/Documents/.DS_Store",
          ".DS_Store",
          isDir = false,
          size = 500L,
          modified = 1_700_000_500_000L,
        ),
        FileEntry(
          "$primaryRoot/Documents/.nomedia",
          ".nomedia",
          isDir = false,
          size = 0L,
          modified = 1_700_000_500_000L,
        ),
        FileEntry(
          "$primaryRoot/Documents/.trashed-1700000-old.pdf",
          ".trashed-1700000-old.pdf",
          isDir = false,
          size = 500L,
          modified = 1_700_000_500_000L,
        ),
        FileEntry(
          "$primaryRoot/Pictures/NoMediaPack/hidden_asset.png",
          "hidden_asset.png",
          isDir = false,
          size = 500L,
          modified = 1_700_000_500_000L,
        ),
      )

    val docs =
      BooklightAppSearch.planDocuments(
        primaryStorageRoot = primaryRoot,
        rootLabels = mapOf(primaryRoot to "Internal storage"),
        directoryIndex = dirIndex,
        knownFiles = candidateFiles,
        includeHidden = true,
        trashRoot = trashRoot,
        secretKey = secretKey,
        isPathExcluded = { path -> FsPath.isWithin("$primaryRoot/Pictures/NoMediaPack", path) },
      )

    val names = docs.map { it.name }.toSet()
    assertTrue("CleanReport.pdf" in names)
    assertTrue("Documents" in names)
    assertTrue("visited_deep" in names)

    for (clutter in
      listOf(
        "Android",
        "com.whatsapp",
        "sticker.webp",
        "intermediates",
        "classes.dex",
        "react",
        "index.js",
        "deep_noise",
        "Foo.class",
        "partial.crdownload",
        "scratch.tmp",
        "notes.txt~",
        "Thumbs.db",
        ".DS_Store",
        ".nomedia",
        ".trashed-1700000-old.pdf",
        "NoMediaPack",
        "hidden_asset.png",
      )) {
      assertFalse("Expected clutter item '$clutter' to be excluded, got $names", clutter in names)
    }
  }

  @Test
  fun trashStorageAndVolumeTrashFoldersAreUnconditionallyExcludedFromIndexingAndLaunchResolution() {
    val trashPaths =
      listOf(
        "$primaryRoot/.Wayfinder-Trash/deleted-wayfinder.pdf",
        "$primaryRoot/.trash-storage/deleted-android.pdf",
        "$primaryRoot/.trash-storage/sub/nested.txt",
        "/storage/USB-1/.Trash/usb-deleted.docx",
        "/storage/USB-1/.Trashes/501/mac-deleted.jpg",
        "/storage/USB-1/.Trash-1000/files/linux-deleted.md",
        "$primaryRoot/Download/.trashed-1700000000-photo.jpg",
      )
    val trashEntries = trashPaths.map { p ->
      FileEntry(p, FsPath.name(p), isDir = false, size = 128L, modified = 1_700_000_500_000L)
    }
    val trashDirs =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(
            "$primaryRoot/.trash-storage",
            ".trash-storage",
            isHidden = true,
            depth = 1,
            source = DirectorySource.VISITED,
          ),
          IndexedDirectory(
            "/storage/USB-1/.Trash",
            ".Trash",
            isHidden = true,
            depth = 1,
            source = DirectorySource.VISITED,
          ),
          IndexedDirectory(
            "/storage/USB-1/.Trashes",
            ".Trashes",
            isHidden = true,
            depth = 1,
            source = DirectorySource.VISITED,
          ),
          IndexedDirectory(
            "/storage/USB-1/.Trash-1000",
            ".Trash-1000",
            isHidden = true,
            depth = 1,
            source = DirectorySource.VISITED,
          ),
        ),
      )
    // Even if starred, pinned, AND includeHidden = true, no trash folder or file may be indexed.
    val docs =
      BooklightAppSearch.planDocuments(
        primaryStorageRoot = primaryRoot,
        rootLabels = mapOf(primaryRoot to "Internal storage", "/storage/USB-1" to "USB"),
        pins = listOf("$primaryRoot/.trash-storage", "/storage/USB-1/.Trash"),
        marks = Marks(starred = trashPaths.toSet()),
        directoryIndex = trashDirs,
        knownFiles =
          trashEntries +
            FileEntry(
              "$primaryRoot/Documents/Keep.pdf",
              "Keep.pdf",
              isDir = false,
              size = 64L,
              modified = 1_700_000_500_000L,
            ),
        includeHidden = true,
        trashRoot = trashRoot,
        secretKey = secretKey,
      )
    assertEquals(listOf("Keep.pdf"), docs.map { it.name })

    // Launch resolution must also unconditionally reject every trash path even with a valid HMAC
    // token and ledger entry.
    for (p in trashPaths) {
      val id = BooklightAppSearch.documentId(p, secretKey)
      val tok = BooklightAppSearch.computeLaunchToken(secretKey, id, p)
      assertNull(
        "resolveTargetPath must reject trash path $p",
        BooklightAppSearch.resolveTargetPath(
          secretKey = secretKey,
          documentId = id,
          presentedToken = tok,
          localFallbackPath = p,
          ledger = mapOf(id to p),
          trashRoot = trashRoot,
          isSafeLocalTarget = { true },
          isValidRemoteTarget = { true },
        ),
      )
    }
  }

  @Test
  fun localizedStandardFolderLabelsDriveSubtitlesWithoutHardcodedEnglish() {
    val localizedLabels =
      StandardFolderLabels(
        documents = "Dokumente",
        internalStorage = "Interner Speicher",
        linuxFiles = "Linux-Dateien",
        storage = "Speicher",
      )
    val docs =
      BooklightAppSearch.planDocuments(
        primaryStorageRoot = primaryRoot,
        standardLabels = localizedLabels,
        knownFiles =
          listOf(
            FileEntry(
              "$primaryRoot/readme.pdf",
              "readme.pdf",
              isDir = false,
              size = 100L,
              modified = 1_000L,
            ),
            FileEntry(
              "doc://com.android.virtualization.terminal.documents/home/main.py",
              "main.py",
              isDir = false,
              size = 50L,
              modified = 1_000L,
            ),
            FileEntry(
              "doc://com.example.provider/doc1",
              "guide.pdf",
              isDir = false,
              size = 50L,
              modified = 1_000L,
            ),
          ),
        includeHidden = false,
        trashRoot = trashRoot,
        secretKey = secretKey,
      )
    val byName = docs.associateBy { it.name }
    assertEquals("Interner Speicher", byName.getValue("readme.pdf").subtitle)
    assertEquals("Linux-Dateien", byName.getValue("main.py").subtitle)
    assertEquals("Dokumente", byName.getValue("guide.pdf").subtitle)
  }
}
