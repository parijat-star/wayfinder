// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlin.concurrent.thread
import kotlin.random.Random

class RootFileSystemTest {
    @get:Rule val tmp = TemporaryFolder()

    private var connects = 0

    /** Runs [RootHelper.serve] on a thread, talking over pipes the way the real helper talks over `su`. */
    private fun helper(fs: FileSystem = LocalFileSystem()): RootConnection {
        connects++
        val requests = PipedInputStream(1 shl 20)
        val clientOut = PipedOutputStream(requests)
        val replies = PipedInputStream(1 shl 20)
        val helperOut = PipedOutputStream(replies)
        thread(isDaemon = true) {
            try {
                RootHelper.serve(DataInputStream(requests), DataOutputStream(helperOut), fs)
            } catch (_: Throwable) {
            } finally {
                helperOut.close()
            }
        }
        return RootConnection(DataInputStream(replies), DataOutputStream(clientOut))
    }

    @Test fun everyOperationRoundTrips() {
        val root = RootFileSystem { helper() }
        val dir = tmp.root.path
        root.mkdir("$dir/a/b")
        assertTrue(File(dir, "a/b").isDirectory)
        root.createFile("$dir/a/empty.txt")

        // Bigger than one chunk, so reads and writes take several round trips.
        val data = Random(7).nextBytes(ROOT_CHUNK * 2 + 123)
        root.openOutput("$dir/a/big.bin").use { it.write(data) }
        assertArrayEquals(data, File(dir, "a/big.bin").readBytes())
        assertArrayEquals(data, root.openInput("$dir/a/big.bin").use { it.readBytes() })

        val listed = root.list("$dir/a").associateBy { it.name }
        assertEquals(setOf("b", "empty.txt", "big.bin"), listed.keys)
        assertTrue(listed.getValue("b").isDir)
        assertEquals(data.size.toLong(), listed.getValue("big.bin").size)

        assertEquals("big.bin", root.stat("$dir/a/big.bin")?.name)
        assertNull(root.stat("$dir/a/missing"))
        assertFalse(root.exists("$dir/a/missing"))

        assertEquals("$dir/a/renamed.bin", root.rename("$dir/a/big.bin", "renamed.bin"))
        assertTrue(root.move("$dir/a/renamed.bin", "$dir/a/b/moved.bin"))
        assertArrayEquals(data, File(dir, "a/b/moved.bin").readBytes())

        root.delete("$dir/a")
        assertFalse(File(dir, "a").exists())
        assertEquals(1, connects)
    }

    @Test fun failuresComeBackAsIOExceptionsAndTheHelperKeepsServing() {
        val root = RootFileSystem { helper() }
        val e = runCatching { root.list("${tmp.root}/missing") }.exceptionOrNull()
        assertTrue(e is IOException)
        assertEquals("This folder no longer exists", e?.message)
        root.openOutput("${tmp.root}/after.txt").use { it.write("ok".toByteArray()) }
        assertEquals("ok", File(tmp.root, "after.txt").readText())
        assertEquals(1, connects)
    }

    @Test fun aHelperThatDiesIsRestartedOnTheNextCall() {
        var crash = true
        val crashing = object : FileSystem by LocalFileSystem() {
            override fun list(path: String): List<FileEntry> = if (crash) throw OutOfMemoryError("boom") else emptyList()
        }
        val root = RootFileSystem { helper(crashing) }
        val e = runCatching { root.list(tmp.root.path) }.exceptionOrNull()
        assertTrue("$e", e is IOException && e.message == "Root access was lost")
        crash = false
        assertEquals(emptyList<FileEntry>(), root.list(tmp.root.path))
        assertEquals(2, connects)
    }

    @Test fun aRefusedSuIsNotAskedAgainUntilStart() {
        val root = RootFileSystem { connects++; throw IOException("Root access was denied or isn't available") }
        repeat(3) { runCatching { root.stat("/data/x") } }
        assertEquals(1, connects)
        runCatching { root.start() }
        assertEquals(2, connects)
    }

    @Test fun rootRoutes() {
        mapOf(
            "/storage/emulated/0" to RootRoute.Local,
            "/storage/emulated/0/DCIM/a.jpg" to RootRoute.Local,
            "/storage/emulated/10/Download" to RootRoute.Local,
            "/storage/self/primary/Music" to RootRoute.Local,
            "/storage/1A2B-3C4D/Movies" to RootRoute.Local,
            "/storage/emulated/0/Android" to RootRoute.Local,
            "/storage/emulated/0/Android/data" to RootRoute.Root,
            "/storage/emulated/0/android/OBB/com.game/main.obb" to RootRoute.Root,
            "/storage/1A2B-3C4D/Android/data/com.app" to RootRoute.Root,
            "/storage/emulated/0/DCIM/../Android/data" to RootRoute.Root,
            "/storage/emulated/0/../../../data/local/tmp" to RootRoute.LocalThenRoot,
            "/storage/emulated" to RootRoute.LocalThenRoot,
            "/storage/emulated/obb" to RootRoute.LocalThenRoot,
            "/storage" to RootRoute.LocalThenRoot,
            "/" to RootRoute.LocalThenRoot,
            "/data/data/com.app/shared_prefs" to RootRoute.LocalThenRoot,
            "/system/etc/hosts" to RootRoute.LocalThenRoot,
        ).forEach { (path, route) -> assertEquals(path, route, rootRoute(path)) }
    }

    /** Records which backend served each call; [denied] backends fail like a folder Android blocks. */
    private class Backend(val name: String, val log: MutableList<String>, val denied: Boolean = false) : FileSystem by LocalFileSystem() {
        override fun list(path: String): List<FileEntry> {
            log += "$name list $path"
            if (denied) throw IOException("Can't read this folder (permission denied)")
            return emptyList()
        }

        override fun stat(path: String): FileEntry? {
            log += "$name stat $path"
            return if (denied) null else FileEntry(path, FsPath.name(path), true)
        }
    }

    @Test fun rootIsOnlyUsedWhileOnAndOnlyWhereLocalAccessFails() {
        val log = mutableListOf<String>()
        var on = false
        val fs = RootAwareFileSystem(
            local = Backend("local", log, denied = true),
            root = { Backend("root", log) },
            enabled = { on },
        )
        assertNull(fs.stat("/data/data/com.app"))
        assertTrue(runCatching { fs.list("/storage/emulated/0/Android/data") }.isFailure)
        assertEquals(listOf("local stat /data/data/com.app", "local list /storage/emulated/0/Android/data"), log)

        on = true
        log.clear()
        fs.list("/storage/emulated/0/Android/data")
        fs.list("/data/data/com.app")
        assertTrue(runCatching { fs.list("/storage/emulated/0/DCIM") }.isFailure)
        assertEquals(
            listOf(
                "root list /storage/emulated/0/Android/data",
                "local list /data/data/com.app", "root list /data/data/com.app",
                "local list /storage/emulated/0/DCIM",
            ),
            log,
        )
    }

    @Test fun withoutRootStatSaysMissingAndListSaysWhy() {
        val fs = RootAwareFileSystem(
            local = Backend("local", mutableListOf(), denied = true),
            root = { throw IOException("Root access isn't available on this device") },
            enabled = { true },
        )
        assertNull(fs.stat("/data/x"))
        try {
            fs.list("/data/x")
            fail("expected the root failure")
        } catch (e: IOException) {
            assertEquals("Root access isn't available on this device", e.message)
        }
    }
}
