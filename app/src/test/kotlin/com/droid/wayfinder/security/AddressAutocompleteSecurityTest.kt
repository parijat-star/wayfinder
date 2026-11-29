// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.AddressSuggestion
import com.droid.wayfinder.data.DirectoryIndex
import com.droid.wayfinder.data.DirectorySource
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FileRepository
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.IndexedDirectory
import com.droid.wayfinder.data.computeAddressInlineHint
import com.droid.wayfinder.qa.VmHarness
import com.droid.wayfinder.ui.AppState
import com.droid.wayfinder.ui.RootVolume
import com.droid.wayfinder.ui.resolveAddress
import java.io.File
import java.nio.file.Files
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class AddressAutocompleteSecurityTest {
    private lateinit var sandbox: File
    private var h: VmHarness? = null

    @Before
    fun setUp() {
        MainActivity.hasAccessOverride = { true }
        FileRepository.localTestOverride = null
        sandbox = Files.createTempDirectory("wf-addr-sec").toFile().canonicalFile
    }

    @After
    fun tearDown() {
        h?.close()
        h = null
        FileRepository.localTestOverride = null
        MainActivity.hasAccessOverride = null
        FileInfo.deleteTree(sandbox)
    }

    @Test
    fun symlinksAndPrivateAppStorageAreNeverIndexedListedOrOpenedViaAddressBar() {
        val harness = VmHarness().also { h = it }
        val safeDir = harness.dir("Ringtones")
        val outsideVictim = File(sandbox, "outside_victim").apply {
            mkdirs()
            File(this, "HiddenVault").mkdirs()
        }
        val privatePrefsDir = File(harness.app.applicationInfo.dataDir, "shared_prefs").apply {
            mkdirs()
            File(this, "SecretTokenDir").mkdirs()
        }
        val deviceProtectedDir = File(
            harness.app.createDeviceProtectedStorageContext().dataDir,
            "de_secrets",
        ).apply { mkdirs() }

        // Create symlinked folders and a symlink loop inside user storage
        val symOutside = File(harness.root, "LinkToOutside")
        Files.createSymbolicLink(symOutside.toPath(), outsideVictim.toPath())
        val symPrivate = File(harness.root, "LinkToPrivate")
        Files.createSymbolicLink(symPrivate.toPath(), privatePrefsDir.toPath())
        val loopDir = harness.dir("LoopHolder")
        Files.createSymbolicLink(File(loopDir, "SelfLoop").toPath(), loopDir.toPath())

        // 1. Direct scanLocalRoots skips symlinked folders, symlink loops, and symlink roots
        val scanned = DirectoryIndex.scanLocalRoots(
            roots = listOf(harness.root.path, symOutside.path),
            includeHidden = true,
        )
        val scannedPaths = scanned.map { it.path }.toSet()
        assertTrue(safeDir.path in scannedPaths)
        assertFalse("Symlink folder must not be indexed", symOutside.path in scannedPaths)
        assertFalse("Symlink target contents must not be indexed", File(symOutside, "HiddenVault").path in scannedPaths)
        assertFalse("Symlink to private dataDir must not be indexed", symPrivate.path in scannedPaths)
        assertFalse("Symlink loop must not be indexed", File(loopDir, "SelfLoop").path in scannedPaths)

        // 2. withChildDirectories rejects symlink entries, unsafe segment names, and .Wayfinder-Trash
        val rootPaths = listOf(harness.root.path)
        val afterChildren = DirectoryIndex.EMPTY.withChildDirectories(
            parentPath = harness.root.path,
            entries = listOf(
                FileEntry("${harness.root.path}/SafeChild", "SafeChild", isDir = true, isLink = false),
                FileEntry(symOutside.path, "LinkToOutside", isDir = true, isLink = true),
                FileEntry("${harness.root.path}/../escape", "../escape", isDir = true),
                FileEntry("${harness.root.path}/bad\u0000dir", "bad\u0000dir", isDir = true),
                FileEntry("${harness.root.path}/.Wayfinder-Trash", ".Wayfinder-Trash", isDir = true),
            ),
            rootPaths = rootPaths,
        )
        assertEquals(setOf("${harness.root.path}/SafeChild"), afterChildren.entriesByPath.keys)

        // 3. Pinning a symlink or private path never indexes it during refreshDirectoryIndex
        harness.vm.pin(symOutside.path)
        harness.vm.pin(privatePrefsDir.path)
        harness.vm.refreshDirectoryIndex()
        harness.settle()
        harness.until(what = "indexing idle") { !harness.s.directoryIndexing }
        assertFalse(symOutside.path in harness.s.directoryIndex.entriesByPath)
        assertFalse(privatePrefsDir.path in harness.s.directoryIndex.entriesByPath)

        // 4. Typing through a symlink or private path in onAddressInputChanged never lists its children
        harness.vm.setAddressEditing(true)
        harness.vm.onAddressInputChanged("LinkToOutside/Hid")
        harness.vm.onAddressInputChanged("LinkToPrivate/Sec")
        harness.vm.onAddressInputChanged("${privatePrefsDir.path}/Sec")
        harness.vm.onAddressInputChanged("${deviceProtectedDir.path}/Sec")
        harness.settle()
        assertTrue(
            harness.s.directoryIndex.entriesByPath.keys.none {
                it.contains("LinkToOutside") || it.contains("LinkToPrivate") ||
                    it.contains("HiddenVault") || it.contains("SecretTokenDir") ||
                    FsPath.isWithin(harness.app.applicationInfo.dataDir, it) ||
                    FsPath.isWithin(deviceProtectedDir.parentFile!!.path, it)
            },
        )

        // 5. Submitting private paths or symlinks via submitAddressInput refuses navigation
        harness.navigate(safeDir.path)
        for (blocked in listOf(
            privatePrefsDir.path,
            deviceProtectedDir.path,
            symPrivate.path,
            "${symOutside.path}/HiddenVault",
            "/data/data/com.droid.wayfinder/shared_prefs",
        )) {
            harness.vm.setAddressEditing(true)
            harness.vm.submitAddressInput(blocked, suggestionPath = null, userPickedSuggestion = false)
            harness.settle()
            assertEquals("Must remain on safeDir when blocked='$blocked'", safeDir.path, harness.s.active.path)
        }
    }

    @Test
    fun resolveAddressRejectsDotDotTraversalBackslashTraversalControlCharsAndTrash() {
        val primary = "/storage/emulated/0"
        val phoneRoot = "doc://com.google.ambient.streaming.multidevicesync.quickaccess/dev1"
        val state = AppState(
            roots = listOf(RootVolume(primary, "Internal storage", removable = false)),
            pairedPhone = com.droid.wayfinder.data.PairedPhone(
                name = "Pixel 9",
                subtitle = "Phone",
                path = phoneRoot,
                isConnected = true,
                authority = com.droid.wayfinder.data.PhoneDetector.QUICK_ACCESS_AUTHORITY,
                isMounted = true,
            ),
        )

        val maliciousInputs = listOf(
            "/storage/emulated/0/../../data/data/com.droid.wayfinder",
            "/storage/emulated/0\\..\\..\\data\\data\\com.droid.wayfinder",
            "/storage/emulated/0/./Ringtones",
            "/data/data/com.droid.wayfinder/shared_prefs",
            "/data/user/0/com.droid.wayfinder/files",
            "/data/user_de/0/com.droid.wayfinder/shared_prefs",
            "/proc/self/maps",
            "/",
            "///",
            "Internal storage/../../data/data/com.droid.wayfinder",
            "Internal storage\\..\\..\\etc\\passwd",
            "Internal storage/./Download",
            "Internal storage/.Wayfinder-Trash/slot1",
            ".Wayfinder-Trash",
            ".Wayfinder-Trash/slot1/secret",
            "/storage/emulated/0/.Wayfinder-Trash/slot1",
            "../secret",
            "Ringtones/../../secret",
            "Pixel 9/../../secret",
            "Phone/../../secret",
            "phone://../secret",
            "onedrive://acc/../../secret",
            "doc://auth/../../secret",
            "Ringtones\u0000Evil",
            "Ringtones\nEvil",
            "Ringtones\rEvil",
            "a".repeat(DirectoryIndex.MAX_PATH_CHARS + 10),
        )

        for (bad in maliciousInputs) {
            assertNull("Expected null for malicious input: '$bad'", resolveAddress(bad, state))
        }

        // Valid inputs continue to resolve cleanly
        assertEquals("$primary/Ringtones", resolveAddress("Ringtones", state))
        assertEquals("$primary/Projects/Wayfinder", resolveAddress("Projects\\Wayfinder", state))
        assertEquals("$primary/Download", resolveAddress("Internal storage/Download", state))
        assertEquals("$phoneRoot//DCIM", resolveAddress("Pixel 9/DCIM", state))
    }

    @Test
    fun embeddedRemoteCredentialsNeverLeakIntoDirectoryIndex() {
        val index = DirectoryIndex.EMPTY.withEntries(
            listOf(
                IndexedDirectory("ftp://admin:hunter2@nas.local/pub", "pub", source = DirectorySource.RECENT),
                IndexedDirectory("smb://corp:s3cr3tPass@10.0.0.5/finance", "finance", source = DirectorySource.VISITED),
                IndexedDirectory("davs://alice:tok_999@cloud.example.com/dav", "dav", source = DirectorySource.PINNED),
                IndexedDirectory("smb://10.0.0.5/public", "public", source = DirectorySource.VISITED),
                IndexedDirectory("onedrive://alice@outlook.com/Documents", "Documents", source = DirectorySource.VISITED),
                IndexedDirectory("gdrive://alice@gmail.com/Projects", "Projects", source = DirectorySource.VISITED),
            ),
        )

        val serializedPaths = index.entriesByPath.keys.joinToString("\n")
        assertFalse("FTP password leaked into index", serializedPaths.contains("hunter2"))
        assertFalse("SMB password leaked into index", serializedPaths.contains("s3cr3tPass"))
        assertFalse("WebDAV token leaked into index", serializedPaths.contains("tok_999"))
        assertTrue("Clean SMB path preserved", "smb://10.0.0.5/public" in index.entriesByPath)
        assertTrue("OneDrive account root preserved", "onedrive://alice@outlook.com/Documents" in index.entriesByPath)
        assertTrue("Google Drive account root preserved", "gdrive://alice@gmail.com/Projects" in index.entriesByPath)
    }

    @Test
    fun directoryFloodEnforcesHardBoundsWhilePreservingHighPriorityEntries() {
        val root = "/storage/emulated/0"
        val highPriority = listOf(
            IndexedDirectory(root, "0", depth = 0, source = DirectorySource.ROOT),
            IndexedDirectory(FsPath.RECENTS_ROOT, "Recents", depth = 0, source = DirectorySource.VIRTUAL),
            IndexedDirectory("$root/PinnedWork", "PinnedWork", depth = 1, source = DirectorySource.PINNED),
            IndexedDirectory("$root/RecentTrip", "RecentTrip", depth = 1, source = DirectorySource.RECENT),
            IndexedDirectory("$root/Ringtones", "Ringtones", depth = 1, source = DirectorySource.STANDARD),
        )
        val flood = (1..10_000).map { i ->
            IndexedDirectory("$root/Flood/Dir_$i", "Dir_$i", depth = 2, source = DirectorySource.INDEXED)
        }

        val index = DirectoryIndex.EMPTY.withEntries(highPriority + flood)
        assertEquals(DirectoryIndex.DEFAULT_MAX_INDEXED_DIRS, index.entriesByPath.size)
        for (hp in highPriority) {
            assertTrue("High-priority entry ${hp.path} must survive eviction", hp.path in index.entriesByPath)
        }

        // Per-directory child listing is also capped at MAX_CHILDREN_PER_DIR
        val massiveChildren = (1..1_500).map { i ->
            FileEntry("$root/HugeParent/Sub_$i", "Sub_$i", isDir = true)
        }
        val childBounded = DirectoryIndex.EMPTY.withChildDirectories(
            parentPath = "$root/HugeParent",
            entries = massiveChildren,
            rootPaths = listOf(root),
        )
        assertEquals(DirectoryIndex.MAX_CHILDREN_PER_DIR, childBounded.entriesByPath.size)
    }

    @Test
    fun turkishLocaleCaseFoldingMatchesUpperAndLowercaseIWithoutCorruption() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try {
            val root = "/storage/emulated/0"
            val rootLabels = mapOf(root to "Internal storage")
            val index = DirectoryIndex.EMPTY.withChildDirectories(
                parentPath = root,
                entries = listOf(
                    FileEntry("$root/RINGTONES", "RINGTONES", isDir = true),
                    FileEntry("$root/Pictures", "Pictures", isDir = true),
                    FileEntry("$root/Müzik_Işık", "Müzik_Işık", isDir = true),
                ),
                rootPaths = listOf(root),
            )

            assertEquals(DirectorySource.STANDARD, index.entriesByPath["$root/RINGTONES"]?.source)
            assertEquals(DirectorySource.STANDARD, index.entriesByPath["$root/Pictures"]?.source)

            assertEquals(
                "$root/RINGTONES",
                index.suggest("ring", rootLabels, root, showHidden = false, compactRootPath = root).firstOrNull()?.path,
            )
            assertEquals(
                "$root/RINGTONES",
                index.suggest("RİNG", rootLabels, root, showHidden = false, compactRootPath = root).firstOrNull()?.path,
            )
            assertEquals(
                "$root/Pictures",
                index.suggest("PIC", rootLabels, root, showHidden = false, compactRootPath = root).firstOrNull()?.path,
            )
            assertEquals(
                "$root/Müzik_Işık",
                index.suggest("muzik_isik", rootLabels, root, showHidden = false, compactRootPath = root).firstOrNull()?.path,
            )
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun unicodeBidiSpoofingAndWhitespaceEdgeCasesAreNeutralized() {
        val root = "/storage/emulated/0"
        val rootLabels = mapOf(root to "Internal storage")
        val spoofedPath = "$root/Invoices\u202Egpj.exe"
        val index = DirectoryIndex.EMPTY.withEntries(
            listOf(
                IndexedDirectory(spoofedPath, "Invoices\u202Egpj.exe", depth = 1, source = DirectorySource.INDEXED),
                IndexedDirectory("$root/My Documents", "My Documents", depth = 1, source = DirectorySource.STANDARD),
                IndexedDirectory("$root/Ringtones", "Ringtones", depth = 1, source = DirectorySource.STANDARD),
            ),
        )

        val spoofMatches = index.suggest("Invoices", rootLabels, root, showHidden = false, compactRootPath = root)
        assertEquals(1, spoofMatches.size)
        val spoof = spoofMatches.single()
        assertEquals("Exact navigation path preserved", spoofedPath, spoof.path)
        assertFalse("RLO stripped from displayPath", spoof.displayPath.contains('\u202e'))
        assertFalse("RLO stripped from completionText", spoof.completionText.contains('\u202e'))
        assertEquals("Invoicesgpj.exe", spoof.displayPath)
        val hint = computeAddressInlineHint("Invoices", spoof)
        assertNotNull(hint)
        assertFalse(hint!!.contains('\u202e'))

        // Whitespace alignment guards
        val ringSug = AddressSuggestion("$root/Ringtones", "Ringtones", "Ringtones", "Ringtones", DirectorySource.STANDARD)
        assertNull("Leading space would misalign ghost prefix", computeAddressInlineHint("  Ring", ringSug))
        assertNull("Tab char would misalign ghost prefix", computeAddressInlineHint("Ring\t", ringSug))
        assertNull("Unmatched trailing space should return null", computeAddressInlineHint("Ring  ", ringSug))
        assertNull("Bidi char in typed input returns null", computeAddressInlineHint("Ring\u202e", ringSug))

        val myDocsSug = AddressSuggestion("$root/My Documents", "My Documents", "My Documents", "My Documents", DirectorySource.STANDARD)
        assertEquals("Matched space inside folder name aligns cleanly", "Documents", computeAddressInlineHint("My ", myDocsSug))
    }

    @Test
    fun renamedUpdatesHiddenFlagInBothDirectionsAndEvictsTrashDestinations() {
        val root = "/storage/emulated/0"
        val roots = listOf(root)
        val initial = DirectoryIndex.EMPTY.withEntries(
            listOf(
                IndexedDirectory("$root/.secret", ".secret", isHidden = true, depth = 1, source = DirectorySource.VISITED),
                IndexedDirectory("$root/.secret/sub", "sub", isHidden = true, depth = 2, source = DirectorySource.VISITED),
                IndexedDirectory("$root/.keepHidden/child", "child", isHidden = true, depth = 2, source = DirectorySource.VISITED),
            ),
        )

        // 1. Renaming hidden parent to visible clears isHidden on both parent and descendants
        val unhidden = initial.renamed("$root/.secret", "$root/PublicDocs", roots)
        assertEquals(false, unhidden.entriesByPath["$root/PublicDocs"]?.isHidden)
        assertEquals(false, unhidden.entriesByPath["$root/PublicDocs/sub"]?.isHidden)

        // 2. Renaming a child inside a still-hidden parent keeps isHidden = true
        val stillHidden = unhidden.renamed("$root/.keepHidden/child", "$root/.keepHidden/renamedChild", roots)
        assertEquals(true, stillHidden.entriesByPath["$root/.keepHidden/renamedChild"]?.isHidden)

        // 3. Moving/renaming into .Wayfinder-Trash evicts the subtree
        val trashed = stillHidden.renamed("$root/PublicDocs", "$root/.Wayfinder-Trash/slot1/PublicDocs", roots)
        assertFalse("$root/PublicDocs" in trashed.entriesByPath)
        assertFalse("$root/PublicDocs/sub" in trashed.entriesByPath)
    }

    @Test
    fun rapidConcurrentRefreshDirectoryIndexAlwaysSettlesCleanly() {
        val harness = VmHarness().also { h = it }
        val ringtones = harness.dir("Ringtones")
        val workers = (1..4).map {
            Thread {
                repeat(15) {
                    harness.vm.refreshDirectoryIndex()
                }
            }.apply { start() }
        }
        workers.forEach { it.join() }
        harness.until(what = "directoryIndexing settles to false after concurrent refreshes") {
            !harness.s.directoryIndexing
        }
        assertFalse(harness.s.directoryIndexing)
        assertTrue(ringtones.path in harness.s.directoryIndex.entriesByPath)
    }
}
