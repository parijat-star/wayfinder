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
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.Pipe
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

class RootFileSystemTest {
    @get:Rule val tmp = TemporaryFolder()

    private var connects = 0

    private fun helper(fs: FileSystem = LocalFileSystem()): RootConnection { connects++; return pipedRootHelper(fs) }

    private fun errorOf(block: () -> Unit) = (runCatching(block).exceptionOrNull() as? RootException)?.error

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
        assertEquals(RootError.Lost, (e as? RootException)?.error)
        crash = false
        assertEquals(emptyList<FileEntry>(), root.list(tmp.root.path))
        assertEquals(2, connects)
    }

    /** What `su`'s shell would start, and with which CLASSPATH, if trying out `nsenter` ends with [status]. */
    private fun started(status: Int): String {
        val bin = tmp.newFolder()
        File(bin, "nsenter").apply { writeText("#!/bin/sh\nexit $status\n"); setExecutable(true) }
        val script = RootConnection.startScript("/data/app/it's/base.apk", listOf("0", "/data/user/0/a b"))
        val sh = ProcessBuilder("sh").redirectErrorStream(true).apply { environment()["PATH"] = "$bin:${System.getenv("PATH")}" }.start()
        sh.outputStream.use { it.write((script.replace("exec ", "printf '<%s>' ") + "printf '<%s>' \"\$CLASSPATH\"\n").toByteArray()) }
        return sh.inputStream.readBytes().decodeToString()
    }

    @Test fun theHelperStartsWhereAndroidHidesNoAppsFolders() {
        val helper = "</system/bin/app_process></system/bin><--nice-name=wayfinder_root><com.droid.wayfinder.data.RootHelper>" +
            "<0></data/user/0/a b></data/app/it's/base.apk>"
        assertEquals("<nsenter><-t><1><-m><-->$helper", started(status = 0))
        assertEquals("a root manager that forbids it still gets a helper", helper, started(status = 1))
    }

    @Test fun aRefusedSuIsNotAskedAgainUntilStart() {
        val root = RootFileSystem { connects++; throw IOException("Root access was denied or isn't available") }
        repeat(3) { runCatching { root.stat("/data/x") } }
        assertEquals(1, connects)
        runCatching { root.start() }
        assertEquals(2, connects)
    }

    @Test fun theReasonOfAFailureReachesTheApp() {
        val refusing = object : FileSystem by LocalFileSystem() {
            override fun list(path: String): List<FileEntry> = throw RootException(RootError.Link, "save.dat")
        }
        val e = runCatching { RootFileSystem { helper(refusing) }.list("/x") }.exceptionOrNull() as RootException
        assertEquals(RootError.Link to "save.dat", e.error to e.detail)
    }

    @Test fun aStreamNeverTouchesAnotherHelpersFiles() {
        val connections = mutableListOf<RootConnection>()
        val root = RootFileSystem { helper().also { connections += it } }
        val first = File(tmp.root, "first").apply { writeText("first") }
        val second = File(tmp.root, "second").apply { writeText("second") }
        val stale = root.openInput(first.path)
        connections.single().close()
        // The new helper gives its first stream the same number the old helper gave [stale].
        val fresh = root.openInput(second.path)
        assertEquals(RootError.Lost, errorOf { stale.read() })
        stale.close()
        assertEquals("second", fresh.use { it.readBytes() }.decodeToString())
        assertEquals(2, connects)
    }

    @Test(timeout = 20_000) fun disconnectEndsACallThatHangsAndNothingReconnectsWhileOff() {
        val listing = CountDownLatch(1)
        val hanging = object : FileSystem by LocalFileSystem() {
            override fun list(path: String): List<FileEntry> { listing.countDown(); Thread.sleep(60_000); return emptyList() }
        }
        val root = RootFileSystem { helper(hanging) }
        val stream = root.openInput(File(tmp.root, "f").apply { writeText("f") }.path)
        val blocked = CompletableFuture.supplyAsync { errorOf { root.list("/x") } }
        listing.await()
        val asked = System.nanoTime()
        root.disconnect()
        assertTrue("disconnect doesn't wait for the call", System.nanoTime() - asked < 2_000_000_000)
        assertEquals(RootError.Off, blocked.get(10, TimeUnit.SECONDS))
        assertEquals(RootError.Off, errorOf { stream.read() })
        assertEquals(RootError.Off, errorOf { root.stat("/x") })
        assertEquals(1, connects)
        root.allow()
        root.start()
        assertEquals(2, connects)
    }

    @Test(timeout = 20_000) fun disconnectGivesUpOnAnUnansweredSuPrompt() {
        val asking = CountDownLatch(1)
        val root = RootFileSystem {
            // A `su` that never answers: nothing is ever written to the pipe the app reads.
            RootConnection(Channels.newInputStream(Pipe.open().source()), ByteArrayOutputStream()).also { asking.countDown() }
        }
        val start = CompletableFuture.supplyAsync { errorOf { root.start() } }
        asking.await()
        Thread.sleep(100)
        root.disconnect()
        assertEquals(RootError.Off, start.get(10, TimeUnit.SECONDS))
    }

    @Test(timeout = 20_000) fun anIdleHelperEndsUnlessAStreamIsOpen() {
        val connections = mutableListOf<RootConnection>()
        val root = RootFileSystem(idleMs = 50) { helper().also { connections += it } }
        val stream = root.openInput(File(tmp.root, "f").apply { writeText("f") }.path)
        Thread.sleep(300)
        assertFalse(connections.single().closed)
        assertEquals("f", stream.use { it.readBytes() }.decodeToString())
        while (!connections.single().closed) Thread.sleep(10)
        root.stat("/")
        assertEquals("the next call starts another", 2, connects)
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
            "/sdcard/Download" to RootRoute.Local,
            "/sdcard/Android/data" to RootRoute.Root,
        ).forEach { (path, route) -> assertEquals(path, route, rootRoute(path)) }
        val own = listOf("/data/user/0/wf", "/storage/emulated/0/Android/data/wf")
        assertEquals(RootRoute.Local, rootRoute("/data/user/0/wf/cache/x", own))
        assertEquals(RootRoute.Local, rootRoute("/storage/emulated/0/Android/data/wf/files", own))
        assertEquals(RootRoute.Root, rootRoute("/storage/emulated/0/Android/data/other", own))
        assertEquals(RootRoute.Local, rootRoute("/mnt/linux/home", own, storage = listOf("/mnt/linux")))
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
            route = { if (on) rootRoute(it) else RootRoute.Local },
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
            route = { rootRoute(it) },
        )
        assertNull(fs.stat("/data/x"))
        try {
            fs.list("/data/x")
            fail("expected the root failure")
        } catch (e: IOException) {
            assertEquals("Root access isn't available on this device", e.message)
        }
    }

    @Test fun rootChangesItsFoldersEvenWhereTheAppCould() {
        val log = mutableListOf<String>()
        fun backend(name: String) = object : FileSystem by LocalFileSystem() {
            override fun createFile(path: String) { log += "$name create" }
            override fun move(src: String, dstPath: String): Boolean { log += "$name move"; return true }
        }
        val fs = RootAwareFileSystem(backend("local"), { backend("root") }) { rootRoute(it) }
        // Plain file calls follow links that other apps may have put there.
        fs.createFile("/data/local/tmp/x")
        assertTrue(fs.move("/data/a/x", "/data/b/x"))
        fs.createFile("/storage/emulated/0/x")
        assertFalse("copied instead", fs.move("/storage/emulated/0/x", "/data/b/x"))
        assertEquals(listOf("root create", "root move", "local create"), log)
        assertTrue(fs.isPrivileged("/data/b/x"))
        assertFalse(fs.isPrivileged("/storage/emulated/0/x"))
    }
}

/** Runs [RootHelper.serve] on a thread, talking over pipes the way the real helper talks over `su`. */
internal fun pipedRootHelper(fs: FileSystem): RootConnection {
    // Real pipes: like the ones to a process, they wake a blocked reader when they are closed.
    val requests = Pipe.open()
    val replies = Pipe.open()
    val helperOut = Channels.newOutputStream(replies.sink())
    thread(isDaemon = true) {
        try {
            RootHelper.serve(DataInputStream(Channels.newInputStream(requests.source())), DataOutputStream(helperOut), fs)
        } catch (_: Throwable) {
        } finally {
            helperOut.close()
        }
    }
    return RootConnection(Channels.newInputStream(replies.source()), Channels.newOutputStream(requests.sink()))
}
