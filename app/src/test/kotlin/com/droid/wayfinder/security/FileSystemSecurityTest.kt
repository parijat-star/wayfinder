// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FileOperations
import com.droid.wayfinder.data.FileRepository
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.LocalFileSystem
import com.droid.wayfinder.data.TrashManager
import com.droid.wayfinder.data.WebDavXml
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.kxml2.io.KXmlParser

/**
 * Regression tests for the local file-system findings of the security review: symbolic links are
 * never followed by delete / copy / measure / compress / trash, the Trash only ever deletes inside
 * itself and distrusts its `.origin` records, and WebDAV responses can't smuggle DTDs or traversal
 * names.
 */
class FileSystemSecurityTest {
  private lateinit var sandbox: File
  private lateinit var victim: File
  private lateinit var work: File
  private val local = LocalFileSystem()
  private val ops = FileOperations(FileRepository(local, local, null))

  @Before
  fun setUp() {
    sandbox = Files.createTempDirectory("wf-sec").toFile().canonicalFile
    victim =
      File(sandbox, "victim").apply {
        mkdirs()
        File(this, "precious.txt").writeText("do not delete")
      }
    work = File(sandbox, "work").apply { mkdirs() }
  }

  @After
  fun tearDown() {
    FileInfo.deleteTree(sandbox)
  }

  private fun link(at: File, to: File) = Files.createSymbolicLink(at.toPath(), to.toPath()).toFile()

  private fun assertVictimIntact() {
    assertEquals("do not delete", File(victim, "precious.txt").readText())
  }

  // ------------------------------------------------------------------ delete

  @Test
  fun deleteDoesNotFollowLinkedFolders() {
    val dir =
      File(work, "dir").apply {
        mkdirs()
        File(this, "own.txt").writeText("x")
      }
    link(File(dir, "link"), victim)
    local.delete(dir.path)
    assertFalse(dir.exists())
    assertVictimIntact()
  }

  @Test
  fun deletingALinkRemovesOnlyTheLink() {
    val l = link(File(work, "l"), victim)
    local.delete(l.path)
    assertFalse(FileInfo.isSymlink(l.path))
    assertVictimIntact()
    // Dangling links are visible and deletable.
    val dangling = link(File(work, "dangling"), File(sandbox, "missing"))
    assertTrue(local.exists(dangling.path))
    assertTrue(local.stat(dangling.path)!!.isLink)
    local.delete(dangling.path)
    assertFalse(local.exists(dangling.path))
  }

  @Test
  fun deleteTreeHandlesLinkLoops() {
    val a = File(work, "a").apply { mkdirs() }
    link(File(a, "loop"), a)
    link(File(a, "up"), work)
    assertTrue(FileInfo.deleteTree(a))
    assertTrue(work.isDirectory)
    assertVictimIntact()
  }

  // ------------------------------------------------------------------ copy / measure / compress

  @Test
  fun copyAndMeasureTerminateOnLinkLoops() = runBlocking {
    val src =
      File(work, "src").apply {
        mkdirs()
        File(this, "f.txt").writeText("data")
      }
    link(File(src, "self"), src)
    link(File(src, "victim"), victim)
    val (bytes, _) = ops.measure(listOf(src.path))
    assertEquals("linked folders are not measured", 4L, bytes)
    val out = File(sandbox, "out").apply { mkdirs() }
    ops.transfer(
      listOf(src.path),
      out.path,
      move = false,
      conflict = com.droid.wayfinder.data.Conflict.KeepBoth,
    ) {}
    assertEquals("data", File(out, "src/f.txt").readText())
    assertFalse("nested linked folder not copied", File(out, "src/victim/precious.txt").exists())
    // Moving (= copy + delete across file systems here is a rename, so force the copy path via
    // duplicate).
    ops.duplicate(listOf(src.path)) {}
    assertVictimIntact()
  }

  @Test
  fun fileOperationsNeverDereferencesSymlinksAtAnyDepth() = runBlocking {
    val symFile = link(File(work, "top_sym_file.txt"), File(victim, "precious.txt"))
    val symDir = link(File(work, "top_sym_dir"), victim)
    val out = File(sandbox, "symlink_out").apply { mkdirs() }
    val existing = File(out, "top_sym_file.txt").apply { writeText("keep-existing") }

    // Top-level symlink files and directories are rejected by transfer (copy, move, replace) and
    // duplicate.
    for (srcPath in listOf(symFile.path, symDir.path)) {
      for (move in listOf(false, true)) {
        for (conflict in
          listOf(
            com.droid.wayfinder.data.Conflict.KeepBoth,
            com.droid.wayfinder.data.Conflict.Replace,
          )) {
          try {
            ops.transfer(listOf(srcPath), out.path, move = move, conflict = conflict) {}
            fail(
              "transfer(move=$move, conflict=$conflict) should have rejected top-level symlink $srcPath",
            )
          } catch (_: IOException) {}
        }
      }
      try {
        ops.duplicate(listOf(srcPath)) {}
        fail("duplicate() should have rejected top-level symlink $srcPath")
      } catch (_: IOException) {}
    }
    assertEquals("keep-existing", existing.readText())
    assertTrue(FileInfo.isSymlink(symFile.path))
    assertTrue(FileInfo.isSymlink(symDir.path))
    assertVictimIntact()

    // Nested symlink files and directories are skipped during copyTree, duplicate, and skipAllLinks
    // measure.
    val nestedSrc =
      File(work, "nested_src").apply {
        mkdirs()
        File(this, "regular.txt").writeText("ok")
      }
    link(File(nestedSrc, "nested_sym_file.txt"), File(victim, "precious.txt"))
    link(File(nestedSrc, "nested_sym_dir"), victim)

    val (measuredBytes, measuredItems) = ops.measure(listOf(nestedSrc.path), skipAllLinks = true)
    assertEquals(2L, measuredBytes)
    assertEquals(1, measuredItems)

    ops.transfer(
      listOf(nestedSrc.path),
      out.path,
      move = false,
      conflict = com.droid.wayfinder.data.Conflict.KeepBoth,
    ) {}
    assertEquals("ok", File(out, "nested_src/regular.txt").readText())
    assertFalse(
      "Nested symlink file must not be dereferenced/copied",
      File(out, "nested_src/nested_sym_file.txt").exists(),
    )
    assertFalse(
      "Nested symlink dir must not be dereferenced/copied",
      File(out, "nested_src/nested_sym_dir").exists(),
    )

    val dupPath = ops.duplicate(listOf(nestedSrc.path)) {}.single()
    assertEquals("ok", File(dupPath, "regular.txt").readText())
    assertFalse(
      "duplicate must skip nested symlink file",
      File(dupPath, "nested_sym_file.txt").exists(),
    )
    assertFalse("duplicate must skip nested symlink dir", File(dupPath, "nested_sym_dir").exists())
    assertVictimIntact()
  }

  @Test
  fun compressSkipsItsOwnOutputAndNestedLinks() = runBlocking {
    val dir =
      File(work, "dir").apply {
        mkdirs()
        File(this, "a.txt").writeText("a")
      }
    link(File(dir, "victim"), victim)
    val zip = File(dir, "dir.zip")
    ops.compress(listOf(dir.path), zip.path) {}
    val names = java.util.zip.ZipFile(zip).use { z -> z.entries().toList().map { it.name } }
    assertTrue(names.contains("dir/a.txt"))
    assertFalse("archive must not contain itself: $names", names.any { it.endsWith("dir.zip") })
    assertFalse("linked folder followed: $names", names.any { it.contains("precious") })
  }

  @Test
  fun uniqueNameIsBounded() {
    // A file system claiming every name exists (hostile server) must not hang the app.
    val always =
      object : com.droid.wayfinder.data.FileSystem by local {
        override fun exists(path: String) = true
      }
    val o = FileOperations(FileRepository(always, always, null))
    try {
      o.uniqueName("/x", "a.txt")
      fail("must give up")
    } catch (_: IOException) {}
  }

  // ------------------------------------------------------------------ trash

  private fun trash() = TrashManager(File(sandbox, ".Trash"))

  @Test
  fun trashRoundTripDoesNotFollowLinks() {
    val dir =
      File(work, "dir").apply {
        mkdirs()
        File(this, "a.txt").writeText("a")
      }
    link(File(dir, "victim"), victim)
    val t = trash()
    val trashed = t.moveToTrash(listOf(dir.path)).single()
    assertFalse(dir.exists())
    assertVictimIntact()
    assertEquals(dir.path, t.originalOf(trashed.trashed))
    val restored = t.restore(trashed.trashed)
    assertEquals("a", File(restored, "a.txt").readText())
    t.moveToTrash(listOf(restored))
    t.empty()
    assertVictimIntact()
  }

  @Test
  fun trashSlotsAreUnique() {
    val t = trash()
    val files =
      (1..20).map {
        File(work, "same.txt").let { _ ->
          File(work, "d$it")
            .apply { mkdirs() }
            .let { d -> File(d, "same.txt").apply { writeText("$it") } }
        }
      }
    val out = t.moveToTrash(files.map { it.path })
    assertEquals(20, out.map { it.trashed }.distinct().size)
    assertEquals(20, t.list().size)
  }

  @Test
  fun deletePermanentlyIsConfinedToTheBin() {
    val t = trash()
    val f = File(work, "f.txt").apply { writeText("x") }
    val trashed = t.moveToTrash(listOf(f.path)).single()
    for (p in
      listOf(
        victim.path,
        File(victim, "precious.txt").path,
        "${trashed.trashed}/../../../victim",
        File(sandbox, ".Trash").path,
        sandbox.path,
        "/",
      )) {
      try {
        t.deletePermanently(p)
        fail("deleted $p")
      } catch (_: IOException) {}
    }
    assertVictimIntact()
    t.deletePermanently(trashed.trashed)
    assertEquals(0, t.list().size)
  }

  @Test
  fun tamperedOriginIsIgnored() {
    val t = trash()
    val f = File(work, "f.txt").apply { writeText("x") }
    val trashed = t.moveToTrash(listOf(f.path)).single()
    assertEquals(f.path, t.originalOf(trashed.trashed))

    // Legacy `<slot>/.origin` tampering is strictly rejected.
    val legacySlot = File(File(sandbox, ".Trash"), "1700000000_0").apply { mkdirs() }
    val legacyItem = File(legacySlot, "legacy.txt").apply { writeText("x") }
    val origin = File(legacySlot, ".origin")
    for (bad in
      listOf(
        "relative/path",
        "/a/../../etc/x",
        "/x\u0000y",
        "/a\n/b",
        "${File(sandbox, ".Trash").path}/x",
        "${sandbox.path}/.trash-storage/x",
        "${sandbox.path}/.Wayfinder-Trash/x",
        "/a.zip!/x",
        "",
        "/data/data/com.droid.wayfinder/shared_prefs/settings.xml",
        "/data/user/0/com.droid.wayfinder/files/secret",
        "/etc/passwd",
        "/outside/sandbox/file.txt",
      )) {
      origin.writeText(bad)
      assertNull("accepted '$bad'", t.originalOf(legacyItem.path))
      try {
        t.restore(legacyItem.path)
        fail("restored to '$bad'")
      } catch (_: IOException) {}
    }

    // Symlink intermediate folder inside `.Trash` is never traversed for origin/restore/delete.
    val symInTrash = File(File(sandbox, ".Trash"), "sym_escape")
    link(symInTrash, victim)
    val spoofedPath = File(symInTrash, ".trashed-1900000000-precious.txt").path
    assertNull(t.originalOf(spoofedPath))
    try {
      t.restore(spoofedPath)
      fail("restored through symlink in Trash")
    } catch (_: IOException) {}
    try {
      t.deletePermanently(spoofedPath)
      fail("deleted through symlink in Trash")
    } catch (_: IOException) {}
    assertVictimIntact()

    assertEquals(null, TrashManager.validOrigin("/storage/../data/data/x", "/t"))
    assertEquals(
      null,
      TrashManager.validOrigin(
        "/data/data/com.droid.wayfinder/shared_prefs/smb.xml",
        "/storage/emulated/0/.trash-storage",
      ),
    )
    assertEquals(
      null,
      TrashManager.validOrigin(
        "/data/user/0/com.droid.wayfinder/cache/x",
        "/storage/emulated/0/.trash-storage",
      ),
    )
    assertEquals(
      null,
      TrashManager.validOrigin(
        "/storage/emulated/0/.trash-storage/x",
        "/storage/emulated/0/.trash-storage",
      ),
    )
    assertEquals(
      null,
      TrashManager.validOrigin(
        "/storage/emulated/0/.Wayfinder-Trash/x",
        "/storage/emulated/0/.trash-storage",
      ),
    )
    assertEquals(
      null,
      TrashManager.validOrigin(
        "/storage/emulated/10/other.txt",
        "/storage/emulated/0/.trash-storage",
        allowedRoots = listOf("/storage/emulated/0"),
      ),
    )
    assertEquals(
      "/storage/emulated/0/a",
      TrashManager.validOrigin("//storage//emulated/0/a/", "/t"),
    )
  }

  @Test
  fun trashRefusesToRestoreSymlinkItemOrThroughSymlinkParent() {
    val t = trash()
    val f = File(work, "f.txt").apply { writeText("x") }
    val trashed = t.moveToTrash(listOf(f.path)).single()

    // Replace trashed file with a symlink pointing to victim/precious.txt.
    File(trashed.trashed).delete()
    link(File(trashed.trashed), File(victim, "precious.txt"))
    try {
      t.restore(trashed.trashed)
      fail("restored a symlink item from Trash")
    } catch (_: IOException) {}
    assertVictimIntact()

    // Replace destination parent with a symlink pointing outside work.
    val realSubParent = File(work, "symlink_parent").apply { mkdirs() }
    val f2 = File(realSubParent, "precious.txt").apply { writeText("payload") }
    val trashed2 = t.moveToTrash(listOf(f2.path)).single()
    realSubParent.deleteRecursively()
    link(realSubParent, victim)
    try {
      t.restore(trashed2.trashed)
      fail("restored through a symlink parent")
    } catch (_: IOException) {}
    assertVictimIntact()
  }

  @Test
  fun trashRefusesOriginNameCollisionAndCapsAncestorDepth() {
    val t = trash()
    for (name in listOf(".origin", ".ORIGIN")) {
      val f = File(work, name).apply { writeText("metadata") }
      try {
        t.moveToTrash(listOf(f.path))
        fail("Expected .origin collision to throw IOException for $name")
      } catch (e: IOException) {
        assertTrue(e.message!!.contains(".origin"))
      }
      assertTrue("$name must remain untouched when moveToTrash refuses", f.exists())
      f.delete()
    }
    assertTrue("No trash slot should be created on rejected .origin", t.list().isEmpty())

    val hasSym =
      TrashManager::class.java.getDeclaredMethod("hasSymlinkAncestor", File::class.java).apply {
        isAccessible = true
      }
    val deepTail = (1..(FsPath.MAX_DEPTH + 10)).joinToString("/") { "d$it" }
    assertTrue(
      "TrashManager.hasSymlinkAncestor must fail closed above FsPath.MAX_DEPTH",
      hasSym.invoke(t, File(work, deepTail)) as Boolean,
    )
  }

  @Test
  fun trashRejectsCaseAliasSymlinkRootAndInvalidMoveToTrashPaths() {
    val trashDir = File(sandbox, ".Wayfinder-Trash").apply { mkdirs() }
    val t = TrashManager(trashDir, allowedRoots = listOf(sandbox.path))

    // Case-alias symlink pointing to outside victim directory: `.wayfinder-trash -> victim`.
    val victimSlot = File(victim, "100_0").apply { mkdirs() }
    File(victimSlot, ".origin").writeText(File(work, "hijacked.txt").path)
    val victimTop = File(victimSlot, "top.txt").apply { writeText("do not touch top") }
    val victimNestedDir = File(victimSlot, "nested").apply { mkdirs() }
    val victimNested = File(victimNestedDir, "deep.txt").apply { writeText("do not touch deep") }
    val caseAliasTrash = link(File(sandbox, ".wayfinder-trash"), victim)

    val aliasTopPath = File(File(caseAliasTrash, "100_0"), "top.txt").path
    val aliasNestedPath = File(File(File(caseAliasTrash, "100_0"), "nested"), "deep.txt").path

    assertNull("originalOf must reject case-alias symlink Trash root", t.originalOf(aliasTopPath))
    try {
      t.restore(aliasTopPath)
      fail("restore must reject case-alias symlink Trash root")
    } catch (_: IOException) {}
    try {
      t.deletePermanently(aliasTopPath)
      fail("deletePermanently must reject top-level item via case-alias symlink Trash root")
    } catch (_: IOException) {}
    try {
      t.deletePermanently(aliasNestedPath)
      fail("deletePermanently must reject nested item via case-alias symlink Trash root")
    } catch (_: IOException) {}
    assertTrue("Victim top file must stay intact", victimTop.exists())
    assertTrue("Victim nested file must stay intact", victimNested.exists())
    assertFalse(
      "Hijacked restore destination must not be created",
      File(work, "hijacked.txt").exists(),
    )

    // Legitimate nested deletion inside the real Trash root still works.
    val realFolder =
      File(work, "folder_to_trash").apply {
        mkdirs()
        File(this, "keep.txt").writeText("keep")
        File(this, "drop.txt").writeText("drop")
      }
    val trashedFolder = t.moveToTrash(listOf(realFolder.path)).single()
    val trashedChildren = File(trashedFolder.trashed).listFiles().orEmpty()
    val trashedDrop = trashedChildren.single {
      TrashManager.cleanTrashPrefix(it.name) == "drop.txt"
    }
    val trashedKeep = trashedChildren.single {
      TrashManager.cleanTrashPrefix(it.name) == "keep.txt"
    }
    t.deletePermanently(trashedDrop.path)
    assertFalse(trashedDrop.exists())
    assertTrue(trashedKeep.exists())

    // moveToTrash rejects NUL, dot/dot-dot segments, root path, and ancestors of Trash.
    val okFile = File(work, "ok.txt").apply { writeText("ok") }
    for (bad in
      listOf(
        "${work.path}/ok\u0000.txt",
        "${work.path}/sub/../ok.txt",
        "${work.path}/./ok.txt",
        "/",
        sandbox.path,
        trashDir.path,
      )) {
      try {
        t.moveToTrash(listOf(bad))
        fail("moveToTrash should have rejected '$bad'")
      } catch (_: IOException) {}
    }
    assertTrue(okFile.exists())
  }

  @Test
  fun copyTreeSkipsNestedSymlinks() {
    val src =
      File(work, "tree").apply {
        mkdirs()
        File(this, "ok.txt").writeText("ok")
      }
    link(File(src, "sym_file"), File(victim, "precious.txt"))
    link(File(src, "sym_dir"), victim)
    val dst = File(work, "tree_copy")
    FileInfo.copyTree(src, dst)
    assertEquals("ok", File(dst, "ok.txt").readText())
    assertFalse(FileInfo.isSymlink(File(dst, "sym_file").path))
    assertFalse(File(dst, "sym_file").exists())
    assertFalse(FileInfo.isSymlink(File(dst, "sym_dir").path))
    assertFalse(File(dst, "sym_dir").exists())
  }

  // ------------------------------------------------------------------ WebDAV XML

  @Test
  fun webDavRejectsDtdsAndBombs() {
    val xxe =
      """<?xml version="1.0"?><!DOCTYPE d [<!ENTITY x SYSTEM "file:///data/data/com.droid.wayfinder/shared_prefs/smb_servers.xml">]><d:multistatus xmlns:d="DAV:"><d:response><d:href>&x;</d:href></d:response></d:multistatus>"""
    val laughs =
      "<?xml version=\"1.0\"?><!DOCTYPE l [<!ENTITY a \"aaaaaaaaaa\">" +
        (1..9).joinToString("") {
          "<!ENTITY ${'a' + it} \"" + "&${'a' + it - 1};".repeat(10) + "\">"
        } +
        "]><d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>&j;</d:href></d:response></d:multistatus>"
    for (doc in listOf(xxe, laughs, xxe.replace("DOCTYPE", "doctype"))) {
      try {
        WebDavXml.parseMultistatus(doc, KXmlParser())
        fail("DTD accepted")
      } catch (_: IOException) {}
    }
    try {
      WebDavXml.parseMultistatus(
        "<a>" + " ".repeat((WebDavXml.MAX_RESPONSE_BYTES + 1).toInt()),
        KXmlParser(),
      )
      fail("size")
    } catch (_: IOException) {}
    try {
      WebDavXml.parseMultistatus("<d:multistatus xmlns:d=\"DAV:\"><d:response>", KXmlParser())
    } catch (_: IOException) {}
  }

  @Test
  fun webDavTraversalHrefsYieldUnsafeNames() {
    val doc =
      """<d:multistatus xmlns:d="DAV:">""" +
        listOf(
            "/dav/a/..",
            "/dav/a/%2e%2e",
            "/dav/a/%2E%2E/",
            "/dav/..%2F..%2Fetc",
            "/dav/x%00y",
            "/dav/ok.txt",
            "/dav/%2F",
          )
          .joinToString("") {
            "<d:response><d:href>$it</d:href><d:propstat><d:prop><d:getcontentlength>-5</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
          } +
        "</d:multistatus>"
    val res = WebDavXml.parseMultistatus(doc, KXmlParser())
    val safe = res.filter { FsPath.isSafeName(it.name) && !it.name.contains('\\') }.map { it.name }
    assertTrue(
      "only harmless names survive: $safe",
      safe.all { it == "ok.txt" || it == "a" || it == "etc" || it == "dav" },
    )
    assertTrue(res.all { it.size >= 0 })
  }

  @Test
  fun mutatedWebDavDocumentsOnlyFailWithIOException() {
    val base =
      """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response><d:response><d:href>/dav/a%20b.txt</d:href><d:propstat><d:prop><d:getcontentlength>12</d:getcontentlength><d:getlastmodified>Mon, 12 Jan 2026 10:00:00 GMT</d:getlastmodified><d:displayname>a b</d:displayname></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat><d:propstat><d:prop><d:quota/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response></d:multistatus>"""
    FuzzKit.run(
      "WebDavXml.parseMultistatus",
      20_000,
      { r ->
        if (r.nextInt(4) == 0) FuzzKit.mutate(r, FuzzKit.mutate(r, base))
        else FuzzKit.mutate(r, base)
      },
      listOf(base) + FuzzKit.corpus,
      allowed = { it is IOException },
    ) { doc ->
      val res = WebDavXml.parseMultistatus(doc, KXmlParser())
      assertTrue(res.size <= WebDavXml.MAX_RESOURCES)
      res.forEach {
        assertTrue(it.size >= 0)
        assertTrue(it.path.startsWith("/"))
        WebDavXml.hrefToPath(it.path)
      }
    }
  }
}
