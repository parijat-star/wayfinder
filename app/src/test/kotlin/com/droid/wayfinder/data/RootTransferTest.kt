// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Copies and moves between plain folders and one that root serves ([private]). */
class RootTransferTest {
    @get:Rule val tmp = TemporaryFolder()
    private val private by lazy { tmp.newFolder("private") }
    private val storage by lazy { tmp.newFolder("storage") }

    private val ops by lazy {
        val root = object : FileSystem by LocalFileSystem() {}
        val local = RootAwareFileSystem(LocalFileSystem(), { root }) { if (FsPath.isWithin(private.path, it)) RootRoute.Root else RootRoute.Local }
        FileOperations(FileRepository(local, local, null))
    }

    private fun transfer(src: File, dest: File, move: Boolean = false, conflict: Conflict = Conflict.KeepBoth) =
        runBlocking { ops.transfer(listOf(src.path), dest.path, move, conflict) {} }

    private fun game() = File(private, "game").apply { mkdirs(); File(this, "save").writeText("save") }

    private fun File.linkTo(target: File) { Files.createSymbolicLink(toPath(), target.toPath()) }

    @Test fun linksAreNotCopiedOutOfARootFolder() {
        val secret = tmp.newFile("secret").apply { writeText("another app's data") }
        val planted = File(game(), "planted").apply { linkTo(secret) }
        transfer(File(private, "game"), storage)
        assertEquals(listOf("save"), File(storage, "game").list()!!.toList())

        val e = runCatching { transfer(planted, storage) }.exceptionOrNull()
        assertEquals(RootError.Link, (e as? RootException)?.error)
        assertFalse(File(storage, "planted").exists())
        assertTrue(runCatching { runBlocking { ops.duplicate(listOf(planted.path)) {} } }.isFailure)
        assertEquals(setOf("save", "planted"), File(private, "game").list()!!.toSet())
    }

    @Test fun aMoveThatCouldNotCopyEverythingKeepsTheOriginal() {
        File(game(), "planted").linkTo(tmp.newFile("target"))
        val e = runCatching { transfer(File(private, "game"), storage, move = true) }.exceptionOrNull()
        assertEquals(RootError.Incomplete, (e as? RootException)?.error)
        assertEquals("save", File(private, "game/save").readText())
    }

    @Test fun aMoveOutOfARootFolderIsCheckedAndFinished() {
        game()
        transfer(File(private, "game"), storage, move = true)
        assertEquals("save", File(storage, "game/save").readText())
        assertFalse(File(private, "game").exists())
    }

    @Test fun replacingWorksInARootFolder() {
        game()
        val newer = File(storage, "save").apply { writeText("newer") }
        transfer(newer, File(private, "game"), conflict = Conflict.Replace)
        assertEquals("newer", File(private, "game/save").readText())
        assertEquals("nothing staged is left behind", listOf("save"), File(private, "game").list()!!.toList())
        assertTrue(newer.exists())
    }
}
