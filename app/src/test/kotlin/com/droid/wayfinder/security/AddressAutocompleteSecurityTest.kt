// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.AddressSuggestion
import com.droid.wayfinder.data.ConnectConfig
import com.droid.wayfinder.data.DirectoryIndex
import com.droid.wayfinder.data.DirectorySource
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FileRepository
import com.droid.wayfinder.data.FileSystem
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.IndexedDirectory
import com.droid.wayfinder.data.PickerMode
import com.droid.wayfinder.data.Protocol
import com.droid.wayfinder.data.computeAddressInlineHint
import com.droid.wayfinder.qa.VmHarness
import com.droid.wayfinder.ui.AppState
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.RootVolume
import com.droid.wayfinder.ui.resolveAddress
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
    FileRepository.schemeTestOverrides.clear()
    MainActivity.hasAccessOverride = null
    FileInfo.deleteTree(sandbox)
  }

  @Test
  fun symlinksAndPrivateAppStorageAreNeverIndexedListedOrOpenedViaAddressBar() {
    val harness = VmHarness().also { h = it }
    val safeDir = harness.dir("Ringtones")
    val outsideVictim =
      File(sandbox, "outside_victim").apply {
        mkdirs()
        File(this, "HiddenVault").mkdirs()
      }
    val privatePrefsDir =
      File(harness.app.applicationInfo.dataDir, "shared_prefs").apply {
        mkdirs()
        File(this, "SecretTokenDir").mkdirs()
      }
    val deviceProtectedDir =
      File(
          harness.app.createDeviceProtectedStorageContext().dataDir,
          "de_secrets",
        )
        .apply { mkdirs() }

    // Create symlinked folders and a symlink loop inside user storage
    val symOutside = File(harness.root, "LinkToOutside")
    Files.createSymbolicLink(symOutside.toPath(), outsideVictim.toPath())
    val symPrivate = File(harness.root, "LinkToPrivate")
    Files.createSymbolicLink(symPrivate.toPath(), privatePrefsDir.toPath())
    val loopDir = harness.dir("LoopHolder")
    Files.createSymbolicLink(File(loopDir, "SelfLoop").toPath(), loopDir.toPath())

    // 1. Direct scanLocalRoots skips symlinked folders, symlink loops, and symlink roots
    val scanned =
      DirectoryIndex.scanLocalRoots(
        roots = listOf(harness.root.path, symOutside.path),
        includeHidden = true,
      )
    val scannedPaths = scanned.map { it.path }.toSet()
    assertTrue(safeDir.path in scannedPaths)
    assertFalse("Symlink folder must not be indexed", symOutside.path in scannedPaths)
    assertFalse(
      "Symlink target contents must not be indexed",
      File(symOutside, "HiddenVault").path in scannedPaths,
    )
    assertFalse("Symlink to private dataDir must not be indexed", symPrivate.path in scannedPaths)
    assertFalse("Symlink loop must not be indexed", File(loopDir, "SelfLoop").path in scannedPaths)

    // 2. withChildDirectories rejects symlink entries, unsafe segment names, and .Wayfinder-Trash
    val rootPaths = listOf(harness.root.path)
    val afterChildren =
      DirectoryIndex.EMPTY.withChildDirectories(
        parentPath = harness.root.path,
        entries =
          listOf(
            FileEntry("${harness.root.path}/SafeChild", "SafeChild", isDir = true, isLink = false),
            FileEntry(symOutside.path, "LinkToOutside", isDir = true, isLink = true),
            FileEntry("${harness.root.path}/../escape", "../escape", isDir = true),
            FileEntry("${harness.root.path}/bad\u0000dir", "bad\u0000dir", isDir = true),
            FileEntry("${harness.root.path}/.trash-storage", ".trash-storage", isDir = true),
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
        it.contains("LinkToOutside") ||
          it.contains("LinkToPrivate") ||
          it.contains("HiddenVault") ||
          it.contains("SecretTokenDir") ||
          FsPath.isWithin(harness.app.applicationInfo.dataDir, it) ||
          FsPath.isWithin(deviceProtectedDir.parentFile!!.path, it)
      },
    )

    // 5. Submitting private paths or symlinks via submitAddressInput refuses navigation
    harness.navigate(safeDir.path)
    for (blocked in
      listOf(
        privatePrefsDir.path,
        deviceProtectedDir.path,
        symPrivate.path,
        "${symOutside.path}/HiddenVault",
        "/data/data/com.droid.wayfinder/shared_prefs",
      )) {
      harness.vm.setAddressEditing(true)
      harness.vm.submitAddressInput(blocked, suggestionPath = null, userPickedSuggestion = false)
      harness.settle()
      assertEquals(
        "Must remain on safeDir when blocked='$blocked'",
        safeDir.path,
        harness.s.active.path,
      )
    }
  }

  @Test
  fun resolveAddressRejectsDotDotTraversalBackslashTraversalControlCharsAndTrash() {
    val primary = "/storage/emulated/0"
    val phoneRoot = "doc://com.google.ambient.streaming.multidevicesync.quickaccess/dev1"
    val state =
      AppState(
        roots = listOf(RootVolume(primary, "Internal storage", removable = false)),
        pairedPhone =
          com.droid.wayfinder.data.PairedPhone(
            name = "Pixel 9",
            subtitle = "Phone",
            path = phoneRoot,
            isConnected = true,
            authority = com.droid.wayfinder.data.PhoneDetector.QUICK_ACCESS_AUTHORITY,
            isMounted = true,
          ),
      )

    val maliciousInputs =
      listOf(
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
        "Internal storage/.trash-storage/Docs",
        ".trash-storage",
        ".trash-storage/Docs/.trashed-1800000000-secret",
        "/storage/emulated/0/.trash-storage/Docs",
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
    val index =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(
            "ftp://admin:hunter2@nas.local/pub",
            "pub",
            source = DirectorySource.RECENT,
          ),
          IndexedDirectory(
            "smb://corp:s3cr3tPass@10.0.0.5/finance",
            "finance",
            source = DirectorySource.VISITED,
          ),
          IndexedDirectory(
            "davs://alice:tok_999@cloud.example.com/dav",
            "dav",
            source = DirectorySource.PINNED,
          ),
          IndexedDirectory("smb://10.0.0.5/public", "public", source = DirectorySource.VISITED),
          IndexedDirectory(
            "onedrive://alice@outlook.com/Documents",
            "Documents",
            source = DirectorySource.VISITED,
          ),
          IndexedDirectory(
            "gdrive://alice@gmail.com/Projects",
            "Projects",
            source = DirectorySource.VISITED,
          ),
        ),
      )

    val serializedPaths = index.entriesByPath.keys.joinToString("\n")
    assertFalse("FTP password leaked into index", serializedPaths.contains("hunter2"))
    assertFalse("SMB password leaked into index", serializedPaths.contains("s3cr3tPass"))
    assertFalse("WebDAV token leaked into index", serializedPaths.contains("tok_999"))
    assertTrue("Clean SMB path preserved", "smb://10.0.0.5/public" in index.entriesByPath)
    assertTrue(
      "OneDrive account root preserved",
      "onedrive://alice@outlook.com/Documents" in index.entriesByPath,
    )
    assertTrue(
      "Google Drive account root preserved",
      "gdrive://alice@gmail.com/Projects" in index.entriesByPath,
    )
  }

  @Test
  fun directoryFloodEnforcesHardBoundsWhilePreservingHighPriorityEntries() {
    val root = "/storage/emulated/0"
    val highPriority =
      listOf(
        IndexedDirectory(root, "0", depth = 0, source = DirectorySource.ROOT),
        IndexedDirectory(
          FsPath.RECENTS_ROOT,
          "Recents",
          depth = 0,
          source = DirectorySource.VIRTUAL,
        ),
        IndexedDirectory(
          "$root/PinnedWork",
          "PinnedWork",
          depth = 1,
          source = DirectorySource.PINNED,
        ),
        IndexedDirectory(
          "$root/RecentTrip",
          "RecentTrip",
          depth = 1,
          source = DirectorySource.RECENT,
        ),
        IndexedDirectory(
          "$root/Ringtones",
          "Ringtones",
          depth = 1,
          source = DirectorySource.STANDARD,
        ),
      )
    val flood =
      (1..10_000).map { i ->
        IndexedDirectory(
          "$root/Flood/Dir_$i",
          "Dir_$i",
          depth = 2,
          source = DirectorySource.INDEXED,
        )
      }

    val index = DirectoryIndex.EMPTY.withEntries(highPriority + flood)
    assertEquals(DirectoryIndex.DEFAULT_MAX_INDEXED_DIRS, index.entriesByPath.size)
    for (hp in highPriority) {
      assertTrue(
        "High-priority entry ${hp.path} must survive eviction",
        hp.path in index.entriesByPath,
      )
    }

    // Per-directory child listing is also capped at MAX_CHILDREN_PER_DIR
    val massiveChildren =
      (1..1_500).map { i ->
        FileEntry("$root/HugeParent/Sub_$i", "Sub_$i", isDir = true)
      }
    val childBounded =
      DirectoryIndex.EMPTY.withChildDirectories(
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
      val index =
        DirectoryIndex.EMPTY.withChildDirectories(
          parentPath = root,
          entries =
            listOf(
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
        index
          .suggest("ring", rootLabels, root, showHidden = false, compactRootPath = root)
          .firstOrNull()
          ?.path,
      )
      assertEquals(
        "$root/RINGTONES",
        index
          .suggest("RİNG", rootLabels, root, showHidden = false, compactRootPath = root)
          .firstOrNull()
          ?.path,
      )
      assertEquals(
        "$root/Pictures",
        index
          .suggest("PIC", rootLabels, root, showHidden = false, compactRootPath = root)
          .firstOrNull()
          ?.path,
      )
      assertEquals(
        "$root/Müzik_Işık",
        index
          .suggest("muzik_isik", rootLabels, root, showHidden = false, compactRootPath = root)
          .firstOrNull()
          ?.path,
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
    val index =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(
            spoofedPath,
            "Invoices\u202Egpj.exe",
            depth = 1,
            source = DirectorySource.INDEXED,
          ),
          IndexedDirectory(
            "$root/My Documents",
            "My Documents",
            depth = 1,
            source = DirectorySource.STANDARD,
          ),
          IndexedDirectory(
            "$root/Ringtones",
            "Ringtones",
            depth = 1,
            source = DirectorySource.STANDARD,
          ),
        ),
      )

    val spoofMatches =
      index.suggest("Invoices", rootLabels, root, showHidden = false, compactRootPath = root)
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
    val ringSug =
      AddressSuggestion(
        "$root/Ringtones",
        "Ringtones",
        "Ringtones",
        "Ringtones",
        DirectorySource.STANDARD,
      )
    assertNull(
      "Leading space would misalign ghost prefix",
      computeAddressInlineHint("  Ring", ringSug),
    )
    assertNull("Tab char would misalign ghost prefix", computeAddressInlineHint("Ring\t", ringSug))
    assertNull(
      "Unmatched trailing space should return null",
      computeAddressInlineHint("Ring  ", ringSug),
    )
    assertNull(
      "Bidi char in typed input returns null",
      computeAddressInlineHint("Ring\u202e", ringSug),
    )

    val myDocsSug =
      AddressSuggestion(
        "$root/My Documents",
        "My Documents",
        "My Documents",
        "My Documents",
        DirectorySource.STANDARD,
      )
    assertEquals(
      "Matched space inside folder name aligns cleanly",
      "Documents",
      computeAddressInlineHint("My ", myDocsSug),
    )
  }

  @Test
  fun renamedUpdatesHiddenFlagInBothDirectionsAndEvictsTrashDestinations() {
    val root = "/storage/emulated/0"
    val roots = listOf(root)
    val initial =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(
            "$root/.secret",
            ".secret",
            isHidden = true,
            depth = 1,
            source = DirectorySource.VISITED,
          ),
          IndexedDirectory(
            "$root/.secret/sub",
            "sub",
            isHidden = true,
            depth = 2,
            source = DirectorySource.VISITED,
          ),
          IndexedDirectory(
            "$root/.keepHidden/child",
            "child",
            isHidden = true,
            depth = 2,
            source = DirectorySource.VISITED,
          ),
        ),
      )

    // 1. Renaming hidden parent to visible clears isHidden on both parent and descendants
    val unhidden = initial.renamed("$root/.secret", "$root/PublicDocs", roots)
    assertEquals(false, unhidden.entriesByPath["$root/PublicDocs"]?.isHidden)
    assertEquals(false, unhidden.entriesByPath["$root/PublicDocs/sub"]?.isHidden)

    // 2. Renaming a child inside a still-hidden parent keeps isHidden = true
    val stillHidden =
      unhidden.renamed("$root/.keepHidden/child", "$root/.keepHidden/renamedChild", roots)
    assertEquals(true, stillHidden.entriesByPath["$root/.keepHidden/renamedChild"]?.isHidden)

    // 3. Moving/renaming into .Wayfinder-Trash evicts the subtree
    val trashed =
      stillHidden.renamed("$root/PublicDocs", "$root/.Wayfinder-Trash/slot1/PublicDocs", roots)
    assertFalse("$root/PublicDocs" in trashed.entriesByPath)
    assertFalse("$root/PublicDocs/sub" in trashed.entriesByPath)
  }

  @Test
  fun rapidConcurrentRefreshDirectoryIndexAlwaysSettlesCleanly() {
    val harness = VmHarness().also { h = it }
    val ringtones = harness.dir("Ringtones")
    val workers =
      (1..4).map {
        Thread {
          repeat(15) {
            harness.vm.refreshDirectoryIndex()
          }
        }
          .apply { start() }
      }
    workers.forEach { it.join() }
    harness.until(what = "directoryIndexing settles to false after concurrent refreshes") {
      !harness.s.directoryIndexing
    }
    assertFalse(harness.s.directoryIndexing)
    assertTrue(ringtones.path in harness.s.directoryIndex.entriesByPath)
  }

  @Test
  fun docUriSymlinkBypassAndroidDataObbAndSystemRootsAreBlockedAtLoadAndSuggestionSubmit() {
    val harness = VmHarness().also { h = it }
    val safeDir = harness.dir("Ringtones")
    val privatePrefsDir =
      File(harness.app.applicationInfo.dataDir, "shared_prefs").apply {
        mkdirs()
        File(this, "SecretToken.xml").writeText("<secret/>")
        File(this, "SecretSubDir").mkdirs()
      }
    val symRoot = File(harness.root, "MirrorBridge")
    Files.createSymbolicLink(
      symRoot.toPath(),
      harness.app.applicationInfo.dataDir.let(::File).toPath(),
    )

    // 1. doc:// relative mirror URI through a symlink into private dataDir is blocked at load()
    // before listing
    harness.navigate("doc://com.example.mirror/MirrorBridge/shared_prefs")
    assertTrue(
      "Private entries must never be listed via doc:// symlink",
      harness.s.active.entries.isEmpty(),
    )
    assertNotNull("load() must report error on symlink escape", harness.s.active.error)
    assertTrue(
      "Private subfolders must never enter directoryIndex or recentFolders",
      harness.s.directoryIndex.entriesByPath.keys.none {
        it.contains("MirrorBridge") || it.contains("SecretSubDir")
      } &&
        harness.s.recentFolders.none { it.contains("MirrorBridge") || it.contains("shared_prefs") },
    )

    // 2. Android/data, Android/obb (case-insensitive), /system, /vendor, /apex, /etc are rejected
    // everywhere
    val restrictedPaths =
      listOf(
        "${harness.root.path}/Android/data/com.example.app",
        "${harness.root.path}/android/data/com.example.app",
        "${harness.root.path}/ANDROID/OBB/com.example.game",
        "/system/bin",
        "/vendor/etc",
        "/apex/com.android.art",
        "/etc/hosts",
      )
    for (p in restrictedPaths) {
      assertFalse("isIndexablePath must reject $p", DirectoryIndex.isIndexablePath(p))
      assertNull("resolveAddress must reject $p", resolveAddress(p, harness.s))
    }
    assertNull(resolveAddress("Android/data/com.example.app", harness.s))
    assertNull(resolveAddress("android/obb/com.example.game", harness.s))

    // 3. Submitting an out-of-root or symlink suggestionPath with userPickedSuggestion=true is also
    // blocked
    val outsideDir = File(sandbox, "outside_unmounted").apply { mkdirs() }
    harness.navigate(safeDir.path)
    for (badSuggestion in
      listOf(outsideDir.path, "${symRoot.path}/shared_prefs", privatePrefsDir.path)) {
      harness.vm.setAddressEditing(true)
      harness.vm.submitAddressInput(
        "spoof",
        suggestionPath = badSuggestion,
        userPickedSuggestion = true,
      )
      harness.settle()
      assertEquals("Must block suggestionPath=$badSuggestion", safeDir.path, harness.s.active.path)
    }
  }

  @Test
  fun disconnectForgetSignOutPruneRecentFoldersAndPickerModesFilterSuggestions() {
    val fakeRemote =
      object : FileSystem {
        override fun list(path: String): List<FileEntry> =
          listOf(
            FileEntry("$path/SubFolder", "SubFolder", isDir = true),
          )

        override fun stat(path: String): FileEntry =
          FileEntry(path, FsPath.name(path), isDir = true)

        override fun exists(path: String): Boolean = true

        override fun mkdir(path: String) = Unit

        override fun createFile(path: String) = Unit

        override fun delete(path: String) = Unit

        override fun rename(path: String, newName: String): String = path

        override fun move(src: String, dstPath: String): Boolean = false

        override fun openInput(path: String): InputStream = ByteArray(0).inputStream()

        override fun openOutput(path: String): OutputStream = java.io.ByteArrayOutputStream()
      }
    FileRepository.schemeTestOverrides["smb"] = fakeRemote
    FileRepository.schemeTestOverrides["onedrive"] = fakeRemote

    val harness = VmHarness().also { h = it }
    harness.dir("Ringtones")

    // 1. Mount an SMB share, navigate into it, pin it, then forgetMount / forgetServer -> pruned
    // from recentFolders & index
    harness.vm.connectMount(
      ConnectConfig(
        protocol = Protocol.SMB,
        host = "10.0.0.42",
        path = "corp_vault",
        guest = true,
        alias = "CorpVault",
      ),
    )
    harness.settle()
    harness.navigate("smb://10.0.0.42/corp_vault/SubFolder")
    harness.vm.pin("smb://10.0.0.42/corp_vault/SubFolder")
    assertTrue(harness.s.recentFolders.any { it.startsWith("smb://10.0.0.42") })
    assertTrue(harness.s.directoryIndex.entriesByPath.keys.any { it.startsWith("smb://10.0.0.42") })

    val mount = harness.s.mounts.first { it.path.startsWith("smb://10.0.0.42") }
    harness.vm.forgetMount(mount)
    harness.settle()
    harness.vm.refreshDirectoryIndex(force = true)
    harness.settle()
    harness.until(what = "indexing idle after forgetMount") { !harness.s.directoryIndexing }

    assertTrue(
      "forgetMount must prune recentFolders",
      harness.s.recentFolders.none { it.startsWith("smb://10.0.0.42") },
    )
    assertTrue(
      "Unmounted pin must not re-enter directoryIndex after refresh",
      harness.s.directoryIndex.entriesByPath.keys.none { it.startsWith("smb://10.0.0.42") },
    )

    // Ad-hoc server session forgotten via forgetServer also prunes recentFolders & index
    harness.navigate("smb://10.0.0.99/adhoc_secret")
    assertTrue(harness.s.recentFolders.any { it.startsWith("smb://10.0.0.99") })
    harness.vm.forgetServer("10.0.0.99")
    harness.settle()
    assertTrue(
      "forgetServer must prune recentFolders",
      harness.s.recentFolders.none { it.startsWith("smb://10.0.0.99") },
    )
    assertTrue(
      "forgetServer must prune directoryIndex",
      harness.s.directoryIndex.entriesByPath.keys.none { it.startsWith("smb://10.0.0.99") },
    )

    // OneDrive sign-out prunes recentFolders & index
    harness.navigate("onedrive://alice@outlook.com/SubFolder")
    assertTrue(harness.s.recentFolders.any { it.startsWith("onedrive://alice@outlook.com") })
    harness.vm.signOutOneDrive("alice@outlook.com")
    harness.settle()
    assertTrue(
      "signOutOneDrive must prune recentFolders",
      harness.s.recentFolders.none { it.startsWith("onedrive://alice@outlook.com") },
    )
    assertTrue(
      "signOutOneDrive must prune directoryIndex",
      harness.s.directoryIndex.entriesByPath.keys.none {
        it.startsWith("onedrive://alice@outlook.com")
      },
    )

    // 2. PickerMode scoping filters DirectoryIndex.suggest
    val root = "/storage/emulated/0"
    val labels = mapOf(root to "Internal storage")
    val mixedIndex =
      DirectoryIndex.EMPTY.withEntries(
        listOf(
          IndexedDirectory(FsPath.RECENTS_ROOT, "Recents", source = DirectorySource.VIRTUAL),
          IndexedDirectory(FsPath.TRASH_ROOT, "Trash", source = DirectorySource.VIRTUAL),
          IndexedDirectory(FsPath.SMB_ROOT, "Network", source = DirectorySource.VIRTUAL),
          IndexedDirectory("tag://Red", "Red", source = DirectorySource.VIRTUAL),
          IndexedDirectory("smb://nas/share", "share", source = DirectorySource.ROOT),
          IndexedDirectory("onedrive://acc/Docs", "Docs", source = DirectorySource.ROOT),
          IndexedDirectory("saf://mount1/TreeDocs", "TreeDocs", source = DirectorySource.ROOT),
          IndexedDirectory(
            "doc://com.example.docs/TreeRoot",
            "TreeRoot",
            source = DirectorySource.ROOT,
          ),
          IndexedDirectory(
            "$root/TreeLocal",
            "TreeLocal",
            depth = 1,
            source = DirectorySource.STANDARD,
          ),
        ),
      )
    for (treeOrCreate in listOf(PickerMode.OpenTree, PickerMode.CreateDocument)) {
      assertTrue(
        mixedIndex.suggest("Recents", labels, pickerMode = treeOrCreate).none {
          it.path == FsPath.RECENTS_ROOT
        },
      )
      assertTrue(
        mixedIndex.suggest("Trash", labels, pickerMode = treeOrCreate).none {
          it.path == FsPath.TRASH_ROOT
        },
      )
      assertTrue(
        mixedIndex.suggest("Network", labels, pickerMode = treeOrCreate).none {
          it.path == FsPath.SMB_ROOT
        },
      )
      assertTrue(
        mixedIndex.suggest("Red", labels, pickerMode = treeOrCreate).none {
          it.path == "tag://Red"
        },
      )
      assertTrue(
        mixedIndex.suggest("share", labels, pickerMode = treeOrCreate).none {
          it.path == "smb://nas/share"
        },
      )
      assertTrue(
        mixedIndex.suggest("Docs", labels, pickerMode = treeOrCreate).none {
          it.path == "onedrive://acc/Docs"
        },
      )
      assertEquals(
        setOf("saf://mount1/TreeDocs", "doc://com.example.docs/TreeRoot", "$root/TreeLocal"),
        mixedIndex
          .suggest("Tree", labels, compactRootPath = root, pickerMode = treeOrCreate)
          .map { it.path }
          .toSet(),
      )
    }
    assertTrue(
      mixedIndex.suggest("Trash", labels, pickerMode = PickerMode.OpenFile).none {
        it.path == FsPath.TRASH_ROOT
      },
    )
    assertTrue(
      mixedIndex.suggest("Network", labels, pickerMode = PickerMode.OpenFile).none {
        it.path == FsPath.SMB_ROOT
      },
    )
    assertEquals(
      FsPath.RECENTS_ROOT,
      mixedIndex.suggest("Recents", labels, pickerMode = PickerMode.OpenFile).firstOrNull()?.path,
    )
    assertEquals(
      "smb://nas/share",
      mixedIndex.suggest("share", labels, pickerMode = PickerMode.OpenFile).firstOrNull()?.path,
    )
  }

  @Test
  fun tildeResolvesToPrimaryRootBareHostShareReachesOpenAddressAndMissingFolderDoesNotPoisonIndex() {
    val smbVisited = mutableListOf<String>()
    FileRepository.schemeTestOverrides["smb"] =
      object : FileSystem {
        override fun list(path: String): List<FileEntry> {
          if (path == "smb://192.168.1.50/share") {
            smbVisited += path
            return emptyList()
          }
          throw java.io.IOException("Unreachable host: $path")
        }

        override fun stat(path: String): FileEntry? = null

        override fun exists(path: String): Boolean = path == "smb://192.168.1.50/share"

        override fun mkdir(path: String) = Unit

        override fun createFile(path: String) = Unit

        override fun delete(path: String) = Unit

        override fun rename(path: String, newName: String): String = path

        override fun move(src: String, dstPath: String): Boolean = false

        override fun openInput(path: String): InputStream = ByteArray(0).inputStream()

        override fun openOutput(path: String): OutputStream = java.io.ByteArrayOutputStream()
      }

    val harness = VmHarness().also { h = it }
    val dl = harness.dir("Download/Invoices")
    val ringtones = harness.dir("Ringtones")
    harness.vm.refreshDirectoryIndex(force = true)
    harness.settle()
    harness.until(what = "initial index ready") { !harness.s.directoryIndexing }

    // 1. "~" and "~/Download/Invoices" resolve to primary storage root
    assertEquals(harness.root.path, resolveAddress("~", harness.s))
    assertEquals(dl.path, resolveAddress("~/Download/Invoices", harness.s))
    assertNull(
      "Tilde username ~other must not map to primary/~other",
      resolveAddress("~other", harness.s),
    )

    // 2. Bare "192.168.1.50/share" (when absent locally) falls through to
    // openAddress("smb://192.168.1.50/share")
    harness.vm.submitAddressInput(
      "192.168.1.50/share",
      suggestionPath = null,
      userPickedSuggestion = false,
    )
    harness.settle()
    assertEquals("smb://192.168.1.50/share", harness.s.active.path)
    assertTrue(smbVisited.contains("smb://192.168.1.50/share"))

    // Existing relative folder "Download/Invoices" still resolves locally
    harness.vm.submitAddressInput(
      "Download/Invoices",
      suggestionPath = null,
      userPickedSuggestion = false,
    )
    harness.settle()
    assertEquals(dl.path, harness.s.active.path)

    // 3. Navigating to a non-existent folder must NOT record it in recentFolders or poison
    // directoryIndex
    harness.navigate(harness.pathOf("RingtonessTypo"))
    assertNotNull(harness.s.active.error)
    assertFalse(
      "Missing folder must not enter recentFolders",
      harness.s.recentFolders.any { it.contains("RingtonessTypo") },
    )
    assertFalse(
      "Missing folder must not poison directoryIndex",
      harness.s.directoryIndex.entriesByPath.keys.any { it.contains("RingtonessTypo") },
    )
    assertEquals(
      ringtones.path,
      harness.s.directoryIndex
        .suggest("Ring", harness.s.rootLabels, compactRootPath = harness.s.primaryRootPath)
        .firstOrNull()
        ?.path,
    )
  }

  @Test
  fun directoryScanCooldownThrottlesNonForcedRefreshesAndRemoteParentListingSupportsSmbWithDebounce() {
    val remoteListCalls = AtomicInteger(0)
    FileRepository.schemeTestOverrides["smb"] =
      object : FileSystem {
        override fun list(path: String): List<FileEntry> {
          remoteListCalls.incrementAndGet()
          return when (path) {
            "smb://10.0.0.77/projects" ->
              listOf(
                FileEntry("smb://10.0.0.77/projects/Alpha", "Alpha", isDir = true),
              )
            "smb://10.0.0.77/projects/Alpha" ->
              listOf(
                FileEntry("smb://10.0.0.77/projects/Alpha/Specs", "Specs", isDir = true),
              )
            else -> emptyList()
          }
        }

        override fun stat(path: String): FileEntry =
          FileEntry(path, FsPath.name(path), isDir = true)

        override fun exists(path: String): Boolean = true

        override fun mkdir(path: String) = Unit

        override fun createFile(path: String) = Unit

        override fun delete(path: String) = Unit

        override fun rename(path: String, newName: String): String = path

        override fun move(src: String, dstPath: String): Boolean = false

        override fun openInput(path: String): InputStream = ByteArray(0).inputStream()

        override fun openOutput(path: String): OutputStream = java.io.ByteArrayOutputStream()
      }

    val harness = VmHarness().also { h = it }
    val fakeNowMs = AtomicLong(100_000L)
    harness.vm.directoryScanClockMs = { fakeNowMs.get() }
    harness.vm.directoryScanMinIntervalMs = 60_000L
    harness.vm.remoteAddressDebounceMs = 40L

    // Run one forced scan at t = 100_000ms
    harness.vm.refreshDirectoryIndex(force = true)
    harness.settle()
    harness.until(what = "forced scan done") { !harness.s.directoryIndexing }

    // Create a brand new folder on disk; non-forced refresh within 60s skips re-walking local
    // storage
    val lateFolder = harness.dir("CreatedDuringCooldown")
    fakeNowMs.set(110_000L)
    harness.vm.refreshDirectoryIndex(force = false)
    harness.settle()
    assertFalse(
      "Throttled refresh must skip full local walk",
      lateFolder.path in harness.s.directoryIndex.entriesByPath,
    )

    // Advancing past 60s allows non-forced refresh to scan and discover the folder
    fakeNowMs.set(165_000L)
    harness.vm.refreshDirectoryIndex(force = false)
    harness.settle()
    harness.until(what = "post-cooldown scan done") { !harness.s.directoryIndexing }
    assertTrue(
      "Refresh after cooldown must discover new folder",
      lateFolder.path in harness.s.directoryIndex.entriesByPath,
    )

    // Mount SMB share and verify remote onAddressInputChanged supports smb:// with debounce
    harness.vm.connectMount(
      ConnectConfig(
        protocol = Protocol.SMB,
        host = "10.0.0.77",
        path = "projects",
        guest = true,
        alias = "Projects",
      ),
    )
    harness.settle()
    remoteListCalls.set(0)

    harness.vm.setAddressEditing(true)
    // Rapidly superseded parent before debounce elapses is cancelled
    harness.vm.onAddressInputChanged("smb://10.0.0.77/projects/Al")
    harness.vm.onAddressInputChanged("smb://10.0.0.77/projects/Alpha/Sp")
    harness.until(what = "debounced SMB child indexed") {
      "smb://10.0.0.77/projects/Alpha/Specs" in harness.s.directoryIndex.entriesByPath
    }
    assertEquals(
      "Rapidly superseded remote parent listing should be debounced to 1 call",
      1,
      remoteListCalls.get(),
    )
  }

  @Test
  fun restrictedAndMistypedLocalPathsNeverDialSmbOrPolluteRecentHostsWhileNetworkAuthoritiesStillOpen() {
    val smbDialedPaths = Collections.synchronizedList(mutableListOf<String>())
    FileRepository.schemeTestOverrides["smb"] =
      object : FileSystem {
        override fun list(path: String): List<FileEntry> {
          smbDialedPaths += path
          return emptyList()
        }

        override fun stat(path: String): FileEntry =
          FileEntry(path, FsPath.name(path), isDir = true)

        override fun exists(path: String): Boolean {
          smbDialedPaths += path
          return true
        }

        override fun mkdir(path: String) = Unit

        override fun createFile(path: String) = Unit

        override fun delete(path: String) = Unit

        override fun rename(path: String, newName: String): String = path

        override fun move(src: String, dstPath: String): Boolean = false

        override fun openInput(path: String): InputStream = ByteArray(0).inputStream()

        override fun openOutput(path: String): OutputStream = java.io.ByteArrayOutputStream()
      }

    val harness = VmHarness().also { h = it }
    val safeDir = harness.dir("Ringtones")
    harness.dir("Download/Invoices")
    harness.navigate(safeDir.path)
    smbDialedPaths.clear()

    // 1. Restricted local inputs and mistyped local relative paths must fail locally with zero SMB
    // calls or recentHosts pollution
    val localOrTypoInputs =
      listOf(
        "Android/data",
        "ANDROID/OBB",
        "~/Android/data",
        "/system/bin",
        "Internal storage/Android/data",
        "../secret",
        ".Wayfinder-Trash/slot1",
        "Download/Invoicess",
        "RingtonessTypo",
        ".config/missing",
      )
    for (input in localOrTypoInputs) {
      harness.vm.setAddressEditing(true)
      harness.vm.submitAddressInput(input, suggestionPath = null, userPickedSuggestion = false)
      harness.settle()
      assertFalse("addressEditing must close for '$input'", harness.s.addressEditing)
      assertEquals(
        "Active tab must remain on safeDir for '$input'",
        safeDir.path,
        harness.s.active.path,
      )
    }
    assertTrue(
      "Expected zero outbound SMB calls for local/typo inputs, got: $smbDialedPaths",
      smbDialedPaths.isEmpty(),
    )
    assertTrue(
      "recentHosts / network entries must not be polluted by restricted or mistyped local inputs: ${harness.s.network.map { it.path }}",
      harness.s.network.none { e ->
        val p = e.path.lowercase(Locale.ROOT)
        p.contains("android") ||
          p.contains("~") ||
          p.contains("download") ||
          p.contains("ringtoness") ||
          p.contains(".config")
      },
    )

    // 2. Genuine network authorities (IP, FQDN/.local, user@host, //host/share, and mounted/saved
    // single-label hosts) still open
    for ((netInput, expectedPath) in
      listOf(
        "192.168.1.50/share" to "smb://192.168.1.50/share",
        "nas.local/pub" to "smb://nas.local/pub",
        "alice@10.0.0.8/team" to "smb://10.0.0.8/team",
        "//10.0.0.9/media" to "smb://10.0.0.9/media",
      )) {
      harness.vm.setAddressEditing(true)
      harness.vm.submitAddressInput(netInput, suggestionPath = null, userPickedSuggestion = false)
      harness.settle()
      assertEquals(
        "Expected '$netInput' to open '$expectedPath'",
        expectedPath,
        harness.s.active.path,
      )
    }

    harness.vm.connectMount(
      ConnectConfig(
        protocol = Protocol.SMB,
        host = "corpnas",
        path = "public",
        guest = true,
        alias = "Shared Drive",
      ),
    )
    harness.settle()
    harness.vm.setAddressEditing(true)
    harness.vm.submitAddressInput(
      "corpnas/finance",
      suggestionPath = null,
      userPickedSuggestion = false,
    )
    harness.settle()
    assertEquals(
      "Known single-label host corpnas should still resolve as SMB",
      "smb://corpnas/finance",
      harness.s.active.path,
    )
  }

  @Test
  fun pickerModesBlockManualEnterSubmissionAndOpenAddressOnDisallowedLocations() {
    val fakeRemote =
      object : FileSystem {
        override fun list(path: String): List<FileEntry> = emptyList()

        override fun stat(path: String): FileEntry =
          FileEntry(path, FsPath.name(path), isDir = true)

        override fun exists(path: String): Boolean = true

        override fun mkdir(path: String) = Unit

        override fun createFile(path: String) = Unit

        override fun delete(path: String) = Unit

        override fun rename(path: String, newName: String): String = path

        override fun move(src: String, dstPath: String): Boolean = false

        override fun openInput(path: String): InputStream = ByteArray(0).inputStream()

        override fun openOutput(path: String): OutputStream = java.io.ByteArrayOutputStream()
      }
    FileRepository.schemeTestOverrides["smb"] = fakeRemote
    FileRepository.schemeTestOverrides["onedrive"] = fakeRemote
    FileRepository.schemeTestOverrides["saf"] = fakeRemote

    // 1. OpenTree & CreateDocument reject virtual roots, SMB, OneDrive, and archives on manual
    // Enter & openAddress
    for (mode in listOf(PickerMode.OpenTree, PickerMode.CreateDocument)) {
      val treeHarness =
        VmHarness(
            mapOf(
              BrowserViewModel.EXTRA_PICKER to true,
              BrowserViewModel.EXTRA_PICKER_MODE to mode.name,
            ),
          )
          .also { h = it }
      val startDir = treeHarness.dir("Workspace")
      val dlDir = treeHarness.dir("Download")
      val archiveFile = treeHarness.file("Download/bundle.zip", "PK\u0003\u0004")
      treeHarness.navigate(startDir.path)

      for (disallowed in
        listOf(
          "trash",
          "network",
          "recents",
          "starred",
          "tag://Red",
          "smb://10.0.0.5/share",
          "192.168.1.50/share",
          "onedrive://acc/Docs",
          archiveFile.path,
        )) {
        treeHarness.vm.setAddressEditing(true)
        treeHarness.vm.submitAddressInput(
          disallowed,
          suggestionPath = null,
          userPickedSuggestion = false,
        )
        treeHarness.settle()
        assertFalse(
          "addressEditing must close on disallowed '$disallowed' in $mode",
          treeHarness.s.addressEditing,
        )
        assertEquals("Must block '$disallowed' in $mode", startDir.path, treeHarness.s.active.path)
      }
      assertFalse(treeHarness.vm.openAddress("smb://10.0.0.5/share"))
      assertFalse(treeHarness.vm.openAddress("onedrive://acc/Docs"))
      assertTrue(
        "Blocked SMB openAddress must not pollute network hosts",
        treeHarness.s.network.none { it.path.contains("10.0.0.5") },
      )

      // Allowed local & SAF destinations succeed in OpenTree / CreateDocument
      treeHarness.vm.setAddressEditing(true)
      treeHarness.vm.submitAddressInput(
        "~/Download",
        suggestionPath = null,
        userPickedSuggestion = false,
      )
      treeHarness.settle()
      assertEquals(dlDir.path, treeHarness.s.active.path)

      treeHarness.vm.setAddressEditing(true)
      treeHarness.vm.submitAddressInput(
        "saf://mount1/TreeDocs",
        suggestionPath = null,
        userPickedSuggestion = false,
      )
      treeHarness.settle()
      assertEquals("saf://mount1/TreeDocs", treeHarness.s.active.path)

      treeHarness.close()
      h = null
    }

    // 2. OpenFile blocks Trash and Network root while still allowing Recents and SMB shares
    val openFileHarness =
      VmHarness(
          mapOf(
            BrowserViewModel.EXTRA_PICKER to true,
            BrowserViewModel.EXTRA_PICKER_MODE to PickerMode.OpenFile.name,
          ),
        )
        .also { h = it }
    val startDir = openFileHarness.dir("Documents")
    openFileHarness.navigate(startDir.path)

    for (disallowed in listOf("trash", "network", "smb://")) {
      openFileHarness.vm.setAddressEditing(true)
      openFileHarness.vm.submitAddressInput(
        disallowed,
        suggestionPath = null,
        userPickedSuggestion = false,
      )
      openFileHarness.settle()
      assertEquals(
        "OpenFile must block '$disallowed'",
        startDir.path,
        openFileHarness.s.active.path,
      )
    }

    openFileHarness.vm.setAddressEditing(true)
    openFileHarness.vm.submitAddressInput(
      "recents",
      suggestionPath = null,
      userPickedSuggestion = false,
    )
    openFileHarness.settle()
    assertEquals(FsPath.RECENTS_ROOT, openFileHarness.s.active.path)

    openFileHarness.vm.setAddressEditing(true)
    openFileHarness.vm.submitAddressInput(
      "smb://10.0.0.5/share",
      suggestionPath = null,
      userPickedSuggestion = false,
    )
    openFileHarness.settle()
    assertEquals("smb://10.0.0.5/share", openFileHarness.s.active.path)
  }
}
