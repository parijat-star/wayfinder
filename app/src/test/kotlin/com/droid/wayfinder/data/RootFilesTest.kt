// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/** [RootFiles] against files in memory, with an "attacker" that swaps entries between two system calls. */
class RootFilesTest {
    private val sys = FakeRootSys()
    private val files = RootFiles(sys)

    @After fun everyDescriptorIsClosed() = assertEquals(0, sys.open)

    private fun errorOf(block: () -> Unit) = (runCatching(block).exceptionOrNull() as? RootException)?.error

    /** An Android-like tree: the apps "evil" (uid 10001) and "bank" (uid 10002), and system folders. */
    init {
        sys.dir("/data", uid = 1000, mode = "771")
        sys.dir("/data/data", uid = 1000, mode = "771")
        sys.dir("/data/data/evil", uid = EVIL, mode = "700")
        sys.dir("/data/data/bank", uid = BANK, mode = "700")
        sys.file("/data/data/bank/db", "balance", uid = BANK)
        sys.dir("/data/system", uid = 1000, mode = "775")
        sys.file("/data/system/packages.xml", "packages", uid = 1000)
        sys.dir("/data/user", uid = 1000, mode = "711")
        sys.link("/data/user/0", "/data/data", uid = 0)
        sys.dir("/data/media", uid = 1023, mode = "770")
    }

    @Test fun aLinkPlantedByAnAppIsNeverFollowed() {
        sys.link("/data/data/evil/save.dat", "/data/data/bank/db", uid = EVIL)
        sys.link("/data/data/evil/folder", "/data/data/bank", uid = EVIL)
        assertEquals(RootError.Link, errorOf { files.openInput("/data/data/evil/save.dat") })
        assertEquals(RootError.Link, errorOf { files.openOutput("/data/data/evil/save.dat") })
        assertEquals(RootError.Link, errorOf { files.list("/data/data/evil/folder") })
        assertEquals(RootError.Link, errorOf { files.openInput("/data/data/evil/folder/db") })
        assertEquals(RootError.Link, errorOf { files.delete("/data/data/evil/folder/db") })
        assertEquals(RootError.Link, errorOf { files.mkdir("/data/data/evil/folder/new") })
        assertTrue(files.stat("/data/data/evil/save.dat")!!.isLink)
        assertFalse(files.list("/data/data/evil").single { it.name == "folder" }.isDir)
        assertEquals("balance", sys.text("/data/data/bank/db"))
    }

    @Test fun linksOnlyTheSystemCanCreateAreFollowed() {
        assertEquals(listOf("db"), files.list("/data/user/0/bank").map { it.name })
        assertEquals("balance", files.openInput("/data/user/0/bank/db").use { it.readBytes() }.decodeToString())
        assertTrue(files.list("/data/user").single().run { isLink && isDir })
    }

    @Test fun newItemsBelongToTheAppTheirFolderBelongsTo() {
        files.mkdir("/data/data/evil/a/b")
        files.createFile("/data/data/evil/a/empty")
        files.openOutput("/data/data/evil/a/full").use { it.write("x".toByteArray()) }
        for (p in listOf("a", "a/b", "a/empty", "a/full")) assertEquals(p, EVIL, sys.at("/data/data/evil/$p")!!.uid)
        assertEquals("700", sys.at("/data/data/evil/a/b")!!.permissions)
        assertEquals("600", sys.at("/data/data/evil/a/full")!!.permissions)
        assertEquals("x", sys.text("/data/data/evil/a/full"))
        assertEquals(RootError.Exists, errorOf { files.createFile("/data/data/evil/a/full") })
    }

    @Test fun swappingANewItemForALinkChangesNothingElsewhere() {
        for (op in listOf("mkdir", "create")) {
            sys.after = { call, path ->
                if (call == op) {
                    sys.after = null
                    sys.detach(path)
                    sys.link("/data/data/evil/new", "/data/system", uid = EVIL)
                }
            }
            runCatching { if (op == "mkdir") files.mkdir("/data/data/evil/new") else files.createFile("/data/data/evil/new") }
            assertNull("$op: the swap ran", sys.after)
            assertEquals(op, 1000, sys.at("/data/system")!!.uid)
            assertEquals(op, "775", sys.at("/data/system")!!.permissions)
            sys.detach("/data/data/evil/new")
        }
    }

    @Test fun swappingAFolderForALinkDuringDeleteDeletesNothingElsewhere() {
        for (moment in listOf("names", "pin", "remove")) {
            sys.dir("/data/data/evil/tree", uid = EVIL)
            sys.dir("/data/data/evil/tree/sub", uid = EVIL)
            sys.file("/data/data/evil/tree/sub/packages.xml", "bait", uid = EVIL)
            sys.after = { call, path ->
                if (call == moment && (moment == "names" || path.endsWith("/sub") || path.endsWith("/packages.xml"))) {
                    sys.after = null
                    sys.detach("/data/data/evil/tree/sub")
                    sys.link("/data/data/evil/tree/sub", "/data/system", uid = EVIL)
                }
            }
            runCatching { files.delete("/data/data/evil/tree") }
            assertNull("$moment: the swap ran", sys.after)
            assertEquals(moment, "packages", sys.text("/data/system/packages.xml"))
            sys.detach("/data/data/evil/tree")
        }
    }

    @Test fun onlyRegularFilesAreRead() {
        sys.add("/data/data/evil/pipe", FakeRootSys.Node("010600", EVIL))
        assertEquals(RootError.Special, errorOf { files.openInput("/data/data/evil/pipe") })
        assertEquals(RootError.Special, errorOf { files.openOutput("/data/data/evil/pipe") })
        assertEquals(RootError.Special, errorOf { files.openInput("/data/data/evil") })
        files.delete("/data/data/evil/pipe")
        assertNull(sys.at("/data/data/evil/pipe"))
    }

    @Test fun androidDataIsReadFromTheStorageUnderneath() {
        for (p in listOf("/data/media/10", "/data/media/10/Android", "/data/media/10/Android/data")) sys.dir(p, uid = 1023, mode = "770")
        sys.dir("/data/media/10/Android/data/com.game", uid = EVIL)
        val user10 = RootFiles(sys, user = 10)
        for (path in listOf("/storage/emulated/10/Android/data", "/sdcard/Android/data", "/storage/self/primary/Android/data")) {
            val game = user10.list(path).single()
            assertEquals("$path/com.game", game.path)
        }
        user10.createFile("/sdcard/Android/data/com.game/save")
        assertEquals(EVIL, sys.at("/data/media/10/Android/data/com.game/save")!!.uid)
        assertEquals(RootError.Protected, errorOf { user10.delete("/sdcard/Android/data") })
        // Shared storage ignores case, the storage underneath doesn't.
        assertEquals(listOf("save"), user10.list("/sdcard/android/DATA/com.game").map { it.name })
    }

    @Test fun systemFoldersAndMountPointsStay() {
        sys.dir("/data/media/0", uid = 1023)
        sys.dir("/data/data/evil/box", uid = EVIL)
        sys.dir("/data/data/evil/box/mnt", dev = 2)
        sys.file("/data/data/evil/box/mnt/photo", "photo", dev = 2)
        sys.mounts += "/data/data/evil/box/mnt"
        for (p in listOf("/", "/data", "/data/data", "/data/user", "/data/user/0/", "/data/media/0", "/data/data/evil/box", "/data/data/evil/box/mnt")) {
            assertEquals(p, RootError.Protected, errorOf { files.delete(p) })
            assertEquals(p, RootError.Protected, errorOf { files.move(p, "/data/data/evil/moved") })
            assertEquals(p, RootError.Protected, errorOf { files.rename(p, "renamed") })
        }
        // Even when the mount isn't listed, a delete never crosses into another file system.
        sys.mounts.clear()
        assertEquals(RootError.Protected, errorOf { files.delete("/data/data/evil/box") })
        assertEquals("photo", sys.text("/data/data/evil/box/mnt/photo"))
    }

    @Test fun wayfindersOwnFilesAreOutOfReachByAnyName() {
        sys.dir("/data/data/wf", uid = 10003)
        sys.file("/data/data/wf/servers", "passwords", uid = 10003)
        sys.dir("/proc", mode = "555")
        sys.dir("/proc/1", mode = "555")
        sys.link("/proc/1/root", "/")
        val guarded = RootFiles(sys, own = listOf("/data/user/0/wf"))
        for (p in listOf("/data/data/wf", "/data/user/0/wf", "/proc/1/root/data/data/wf", "/data/data/evil/../wf")) {
            assertEquals(p, RootError.OwnFiles, errorOf { guarded.list(p) })
            assertEquals(p, RootError.OwnFiles, errorOf { guarded.openInput("$p/servers") })
            assertEquals(p, RootError.OwnFiles, errorOf { guarded.delete(p) })
        }
        assertEquals("the other apps are still listed", listOf("evil", "bank", "wf"), guarded.list("/data/data").map { it.name })
        assertEquals("passwords", sys.text("/data/data/wf/servers"))
    }

    @Test fun aMovedFolderChangesHands() {
        sys.dir("/data/data/evil/pics", uid = EVIL)
        sys.file("/data/data/evil/pics/1.jpg", "1", uid = EVIL)
        sys.file("/data/data/evil/pics/system", "s", uid = 1000)
        assertTrue(files.move("/data/data/evil/pics", "/data/data/bank/pics"))
        assertEquals(BANK, sys.at("/data/data/bank/pics")!!.uid)
        assertEquals(BANK, sys.at("/data/data/bank/pics/1.jpg")!!.uid)
        assertEquals("others' files keep their owner", 1000, sys.at("/data/data/bank/pics/system")!!.uid)

        sys.dir("/mnt", dev = 2)
        assertFalse("left to the caller to copy", files.move("/data/data/bank/pics", "/mnt/pics"))
        assertFalse("never overwrites", files.move("/data/data/bank/pics", "/data/data/bank/db"))
        assertNotNull(sys.at("/data/data/bank/pics/1.jpg"))
    }

    /** With sdcardfs, Android/data/<app> folders all belong to media_rw, and only their (set-group-id) group is the app's. */
    @Test fun aMovedFolderJoinsTheGroupOfAFolderThatPassesItOn() {
        for (app in listOf("evil" to 30001, "bank" to 30002)) sys.add("/data/media/${app.first}", FakeRootSys.Node("042770", MEDIA, app.second))
        sys.add("/data/media/evil/save", FakeRootSys.Node("042770", MEDIA, 30001))
        sys.add("/data/media/evil/save/slot1", FakeRootSys.Node("100660", MEDIA, 30001))
        assertTrue(files.move("/data/media/evil/save", "/data/media/bank/save"))
        for (p in listOf("save", "save/slot1")) assertEquals(p, MEDIA to 30002, sys.at("/data/media/bank/$p")!!.run { uid to gid })

        // Elsewhere a move within one owner's folders keeps the group, as mv does.
        sys.add("/data/system/log", FakeRootSys.Node("100640", 1000, 1007))
        sys.dir("/data/system/old", uid = 1000)
        assertTrue(files.move("/data/system/log", "/data/system/old/log"))
        assertEquals(1007, sys.at("/data/system/old/log")!!.gid)
    }

    @Test fun movingSetuidFileIntoRootFolderStripsSpecialBits() {
        sys.dir("/data/local", uid = 0, mode = "755")
        sys.add("/data/data/evil/suid-bin", FakeRootSys.Node("104755", uid = EVIL, gid = EVIL, data = "bin".toByteArray()))
        assertTrue(files.move("/data/data/evil/suid-bin", "/data/local/suid-bin"))
        val moved = sys.at("/data/local/suid-bin")!!
        assertEquals(0, moved.uid)
        assertEquals("755", moved.permissions)
    }

    @Test fun listOnNonDirectoryThrowsSpecialWithoutOpeningNames() {
        assertEquals(RootError.Special, errorOf { files.list("/data/data/bank/db") })
    }

    private companion object {
        const val EVIL = 10001
        const val BANK = 10002
        const val MEDIA = 1023
    }
}

/** Files in memory. Paths are the ones [RootSys] promises: "/", or a pinned item's path followed by at most one name. */
internal class FakeRootSys : RootSys {
    class Node(mode: String, var uid: Int = 0, var gid: Int = uid, val dev: Long = 1, val target: String = "", var data: ByteArray = ByteArray(0)) {
        var mode = mode.toInt(8)
        val ino = ++inodes
        val children = LinkedHashMap<String, Node>()
        val isDir get() = mode and Pin.TYPE == Pin.DIR
        val permissions get() = (mode and "7777".toInt(8)).toString(8)
    }

    private val root = Node("040755")
    private val pinned = HashMap<String, Node>()
    private var next = 0
    var open = 0
    val mounts = mutableListOf<String>()
    /** Runs after each system call: what another app does at that moment. */
    var after: ((call: String, path: String) -> Unit)? = null

    // For tests: whole paths, links not followed.
    fun at(path: String): Node? = path.split('/').filter { it.isNotEmpty() }.fold(root as Node?) { n, name -> n?.children?.get(name) }
    fun text(path: String) = at(path)!!.data.decodeToString()
    fun add(path: String, node: Node) { at(FsPath.parent(path)!!)!!.children[FsPath.name(path)] = node }
    fun dir(path: String, uid: Int = 0, mode: String = "755", dev: Long = 1) = add(path, Node("040$mode", uid, dev = dev))
    fun file(path: String, text: String, uid: Int = 0, dev: Long = 1) = add(path, Node("100600", uid, dev = dev, data = text.toByteArray()))
    fun link(path: String, target: String, uid: Int = 0) = add(path, Node("120777", uid, target = target))
    fun detach(path: String) { split(whole(path)).let { (dir, name) -> dir.children.remove(name) } }

    private fun whole(path: String) = if (path.startsWith("fd:")) pathOf(pinned.getValue(path.substringBefore('/'))) + "/" + path.substringAfter('/') else path
    private fun split(path: String) = at(path.substringBeforeLast('/'))!! to path.substringAfterLast('/')

    private fun pathOf(node: Node, at: Node = root, path: String = ""): String? =
        if (at === node) path.ifEmpty { "/" } else at.children.firstNotNullOfOrNull { (name, child) -> pathOf(node, child, "$path/$name") }

    /** The folder and name of a call's path. */
    private fun entry(path: String): Pair<Node, String> {
        val name = path.substringAfter('/')
        check('/' !in name && name.isNotEmpty() && name != "..") { "a call may add only one name: $path" }
        val dir = pinned.getValue(path.substringBefore('/'))
        if (!dir.isDir) throw RootException(RootError.Missing, name)
        return dir to name
    }

    private fun <T> call(name: String, path: String, block: () -> T): T = block().also { after?.invoke(name, path) }

    private fun pinNode(node: Node): Pin {
        val fd = "fd:${++next}"
        pinned[fd] = node
        open++
        return Pin(fd, node.mode, node.uid, node.gid, node.dev, node.ino, node.data.size.toLong(), handle = Closeable { open-- })
    }

    override fun pin(path: String) = call("pin", path) {
        if (path == "/") pinNode(root) else entry(path).let { (dir, name) -> dir.children[name]?.let(::pinNode) }
    }

    override fun names(dir: Pin) = call("names", dir.path) { pinned.getValue(dir.path).children.keys.toList() }
    override fun readLink(path: String) = call("readLink", path) { entry(path).let { (dir, name) -> dir.children.getValue(name).target } }
    override fun realPath(pin: Pin) = pathOf(pinned.getValue(pin.path)) ?: "(deleted)"
    override fun mountPoints() = mounts.toList()

    private fun make(path: String, mode: String): Node {
        val (dir, name) = entry(path)
        if (name in dir.children) throw RootException(RootError.Exists, name)
        return Node(mode, dev = dir.dev).also { dir.children[name] = it }
    }

    override fun mkdir(path: String) = call("mkdir", path) { make(path, "040700"); Unit }
    override fun create(path: String) = call("create", path) { pinNode(make(path, "100600")) }

    override fun remove(path: String) = call("remove", path) {
        val (dir, name) = entry(path)
        val node = dir.children[name] ?: throw RootException(RootError.Missing, name)
        if (node.children.isNotEmpty()) throw RootException(RootError.Other, "Directory not empty")
        dir.children.remove(name)
        Unit
    }

    override fun rename(from: String, to: String): Boolean = call("rename", from) {
        val (fromDir, fromName) = entry(from)
        val (toDir, toName) = entry(to)
        if (fromDir.dev != toDir.dev) false else { toDir.children[toName] = fromDir.children.remove(fromName)!!; true }
    }

    override fun setOwner(pin: Pin, uid: Int, gid: Int, mode: Int, labelFrom: Pin) = call("setOwner", pin.path) {
        val node = pinned.getValue(pin.path)
        node.uid = uid
        node.gid = gid
        node.mode = node.mode and Pin.TYPE or mode
    }

    override fun read(file: Pin): InputStream = pinned.getValue(file.path).data.inputStream()
    override fun write(file: Pin): OutputStream = pinned.getValue(file.path).let { node ->
        object : ByteArrayOutputStream() { override fun close() { node.data = toByteArray() } }
    }

    private companion object { var inodes = 0L }
}
