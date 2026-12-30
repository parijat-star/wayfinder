// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Why root mode couldn't do something. The names travel from the root process to the app, which words them. */
enum class RootError {
    Other, Missing, Denied, ReadOnly, Exists, Protected, Link, Special, OwnFiles, Off, Unavailable, Refused, Lost, Incomplete;

    companion object {
        /** Words an error for the user; [RootFileSystem.shared] sets the localized version. */
        @Volatile internal var describe: (RootError, String) -> String = { e, detail -> if (e == Other) detail else "$e $detail".trim() }
    }
}

/** [detail] is the file's name or, for [RootError.Other], the whole message. */
class RootException(val error: RootError, val detail: String = "", cause: Throwable? = null) :
    IOException(RootError.describe(error, detail), cause)

/**
 * A file, folder or link held open by an `O_PATH` descriptor. [path] keeps meaning this very item, whatever another
 * app renames or swaps in the meantime, and opening it runs nothing (no FIFO blocks, no device reacts).
 */
internal class Pin(
    val path: String,
    val mode: Int,
    val uid: Int,
    val gid: Int,
    val dev: Long,
    val ino: Long,
    val size: Long = 0,
    val modified: Long = 0,
    private val handle: Closeable? = null,
) : Closeable {
    val isDir get() = mode and TYPE == DIR
    val isLink get() = mode and TYPE == LINK
    val isFile get() = mode and TYPE == FILE

    /** Only the system can put entries in this folder, so its links are the system's own (/sdcard, /data/user/0). */
    val isSystemOnly get() = isSystem(uid) && mode and "002".toInt(8) == 0 && (mode and "020".toInt(8) == 0 || isSystem(gid))

    fun child(name: String) = "$path/$name"
    override fun close() { handle?.close() }

    companion object {
        val TYPE = "170000".toInt(8)
        val DIR = "040000".toInt(8)
        val FILE = "100000".toInt(8)
        val LINK = "120000".toInt(8)
        private const val AID_SYSTEM = 1000
        private fun isSystem(id: Int) = id == 0 || id == AID_SYSTEM
    }
}

/** The system calls [RootFiles] makes. Paths are "/", or a [Pin.path] followed by at most one name, so no call can cross a link. */
internal interface RootSys {
    /** Pins [path] itself, never the target of a link; null if there is nothing. */
    fun pin(path: String): Pin?
    fun names(dir: Pin): List<String>
    fun readLink(path: String): String
    /** The absolute path the kernel knows [pin] by. */
    fun realPath(pin: Pin): String
    fun mountPoints(): List<String>
    fun mkdir(path: String)
    /** Creates a new, empty file; fails if the name is taken, even by a link. */
    fun create(path: String): Pin
    /** Removes a file, a link itself, or an empty folder. */
    fun remove(path: String)
    /** False across file systems. */
    fun rename(from: String, to: String): Boolean
    fun setOwner(pin: Pin, uid: Int, gid: Int, mode: Int, labelFrom: Pin)
    fun read(file: Pin): InputStream
    /** Overwrites [file] from the start. */
    fun write(file: Pin): OutputStream
}

/**
 * The file system of the root process. Other apps control many of the folders it works in and may swap entries at any
 * moment, so every path is walked from / one name at a time with each step pinned: a link is only followed where the
 * system alone can create one, and owner, mode and label are set on the item itself.
 *
 * [own] is Wayfinder's private storage, which root must not reach however it is addressed. [user] is the Android user.
 */
internal class RootFiles(private val sys: RootSys, own: List<String> = emptyList(), private val user: Int = 0) : FileSystem {
    private var ownFolders = emptySet<Pair<Long, Long>>()

    init {
        ownFolders = own.mapNotNull { dir -> runCatching { at(dir, follow = true) { it.node?.id } }.getOrNull() }.toSet()
    }

    private val Pin.id get() = dev to ino

    /** Where a path ended: its folder [dir] (null for /), its [name], and the item, or null if there is none. */
    private class Spot(val dir: Pin?, val name: String, val node: Pin?) {
        fun found() = node ?: throw RootException(RootError.Missing, name)
    }

    private fun <T> at(path: String, follow: Boolean = false, block: (Spot) -> T): T {
        val opened = ArrayList<Pin>()
        try {
            fun hold(pin: Pin) = pin.also { opened += it; refuseOwn(it) }
            val dirs = ArrayDeque(listOf(hold(sys.pin("/")!!)))
            val rest = ArrayDeque(names(lowerPath(path)))
            var links = 0
            while (rest.isNotEmpty()) {
                val name = rest.removeFirst()
                if (name == "..") { if (dirs.size > 1) dirs.removeLast(); continue }
                val dir = dirs.last()
                val node = sys.pin(dir.child(name))?.let(::hold)
                when {
                    node == null -> if (rest.isEmpty()) return block(Spot(dir, name, null)) else throw RootException(RootError.Missing, name)
                    node.isLink && (follow || rest.isNotEmpty()) -> {
                        if (!dir.isSystemOnly || ++links > MAX_LINKS) throw RootException(RootError.Link, name)
                        val target = sys.readLink(dir.child(name))
                        if (target.startsWith("/")) while (dirs.size > 1) dirs.removeLast()
                        rest.addAll(0, names(target))
                    }
                    rest.isEmpty() -> return block(Spot(dir, name, node))
                    else -> dirs.addLast(node)
                }
            }
            return block(Spot(null, "/", dirs.last()))
        } finally {
            opened.forEach(Pin::close)
        }
    }

    private fun names(path: String) = path.split('/').filter { it.isNotEmpty() && it != "." }

    /**
     * Android shows Android/data and Android/obb to root under /storage only in some mount namespaces, and changing
     * owners there does nothing; the storage underneath always works. Unlike /storage, it tells Android from android.
     * shortcut: not when the primary storage was moved to an adopted SD card, map /mnt/expand when that is needed.
     */
    private fun lowerPath(path: String): String = APP_FOLDERS.matchEntire(path)?.let { m ->
        "/data/media/${m.groupValues[1].substringAfter("emulated/", "$user")}/Android/${m.groupValues[2].lowercase()}${m.groupValues[3]}"
    } ?: path

    private fun refuseOwn(pin: Pin) {
        if (pin.id in ownFolders) throw RootException(RootError.OwnFiles)
    }

    private fun entry(path: String, name: String, dir: Pin?, node: Pin): FileEntry {
        val target = if (node.isLink && dir?.isSystemOnly == true) runCatching { at(path, follow = true) { it.node?.isDir } }.getOrNull() else null
        val isDir = node.isDir || target == true
        return FileEntry(
            path = path, name = name, isDir = isDir, size = if (isDir) 0 else node.size, modified = node.modified,
            isHidden = name.startsWith("."), mode = node.mode, isLink = node.isLink,
        )
    }

    override fun list(path: String): List<FileEntry> = at(path, follow = true) { spot ->
        val dir = spot.found()
        if (!dir.isDir) throw RootException(RootError.Special, spot.name)
        sys.names(dir).mapNotNull { name ->
            val child = FsPath.child(path, name)
            try {
                sys.pin(dir.child(name))?.use { entry(child, name, dir, it) }
            } catch (_: RootException) {
                FileEntry(child, name, isDir = false) // One unreadable item doesn't hide the others.
            }
        }
    }

    override fun stat(path: String): FileEntry? = try {
        at(path) { spot -> spot.node?.let { entry(path, FsPath.name(path), spot.dir, it) } }
    } catch (e: RootException) {
        if (e.error == RootError.Missing) null else throw e
    }

    override fun mkdir(path: String) {
        val missing = generateSequence(path) { FsPath.parent(it) }.takeWhile { stat(it) == null }.toList().asReversed()
        for (p in missing) at(p) { spot ->
            val dir = spot.dir ?: throw RootException(RootError.Exists, spot.name)
            sys.mkdir(dir.child(spot.name))
            sys.pin(dir.child(spot.name))?.use { made ->
                // Still the folder just made, and not something its owner put there instead.
                if (!made.isDir || made.uid !in setOf(ROOT, dir.uid) || made.dev != dir.dev) throw RootException(RootError.Link, spot.name)
                sys.setOwner(made, dir.uid, dir.gid, dir.mode and DIR_PERMISSIONS, labelFrom = dir)
            }
        }
        if (stat(path)?.isDir != true) throw RootException(RootError.Exists, FsPath.name(path))
    }

    override fun createFile(path: String) = at(path) { spot ->
        if (spot.node != null) throw RootException(RootError.Exists, spot.name)
        create(spot).close()
    }

    /** New files get their folder's owner, group, mode and label, or the app owning the folder couldn't use them. */
    private fun create(spot: Spot): Pin {
        val dir = spot.dir ?: throw RootException(RootError.Exists, spot.name)
        val file = sys.create(dir.child(spot.name))
        try {
            sys.setOwner(file, dir.uid, dir.gid, dir.mode and READ_WRITE, labelFrom = dir)
        } catch (e: IOException) {
            file.close()
            runCatching { sys.remove(dir.child(spot.name)) }
            throw e
        }
        return file
    }

    override fun openInput(path: String): InputStream = at(path, follow = true) { sys.read(regular(it)) }

    override fun openOutput(path: String): OutputStream = at(path, follow = true) { spot ->
        if (spot.node == null) create(spot).use(sys::write) else sys.write(regular(spot))
    }

    private fun regular(spot: Spot): Pin = spot.found().also {
        if (!it.isFile) throw RootException(if (it.isLink) RootError.Link else RootError.Special, spot.name)
    }

    override fun delete(path: String) = at(path) { spot ->
        val node = spot.node ?: return@at
        refuseProtected(spot)
        deleteTree(spot.dir!!, spot.name, node)
    }

    private fun deleteTree(dir: Pin, name: String, node: Pin) {
        refuseOwn(node)
        if (node.dev != dir.dev) throw RootException(RootError.Protected, name)
        if (node.isDir) {
            for (child in sys.names(node)) sys.pin(node.child(child))?.use { deleteTree(node, child, it) }
        }
        sys.remove(dir.child(name))
    }

    /** Folders the system can't do without, and anything another file system is mounted on or in, stay where they are. */
    private fun refuseProtected(spot: Spot) {
        val node = spot.found()
        val real = sys.realPath(node)
        val mounted = node.isDir && sys.mountPoints().any { FsPath.isWithin(real, it) }
        if (spot.dir == null || TOP_LEVEL.matches(real) || (!node.isFile && SYSTEM_DATA.matches(real)) || mounted) {
            throw RootException(RootError.Protected, spot.name)
        }
    }

    override fun rename(path: String, newName: String): String {
        if (!FsPath.isSafeName(newName)) throw RootException(RootError.Other, "Invalid name")
        val target = FsPath.child(FsPath.parent(path) ?: "/", newName)
        at(path) { spot ->
            refuseProtected(spot)
            val dir = spot.dir!!
            if (sys.pin(dir.child(newName))?.use { true } == true) throw RootException(RootError.Exists, newName)
            sys.rename(dir.child(spot.name), dir.child(newName))
        }
        return target
    }

    override fun move(src: String, dstPath: String): Boolean = at(src) { from ->
        refuseProtected(from)
        at(dstPath) { to ->
            val dir = to.dir
            if (dir == null || to.node != null || !sys.rename(from.dir!!.child(from.name), dir.child(to.name))) return@at false
            val node = from.found()
            // Moved between apps: the files change hands with their folder. Links keep theirs, which nothing checks.
            // On sdcardfs, apps' folders in Android/data share one owner and pass on (set-group-id) the app's group.
            if (node.uid != dir.uid || (dir.mode and SET_GROUP != 0 && node.gid != dir.gid)) handOver(node, node.uid, dir)
            true
        }
    }

    private fun handOver(node: Pin, oldOwner: Int, to: Pin, depth: Int = 0) {
        if (node.isLink || node.uid != oldOwner || depth >= FsPath.MAX_DEPTH) return
        refuseOwn(node)
        val mask = if (node.isDir) DIR_PERMISSIONS else FILE_PERMISSIONS
        sys.setOwner(node, to.uid, to.gid, node.mode and mask, labelFrom = to)
        if (node.isDir) {
            for (child in sys.names(node)) {
                sys.pin(node.child(child))?.use {
                    if (it.dev == node.dev) handOver(it, oldOwner, to, depth + 1)
                }
            }
        }
    }

    private companion object {
        const val ROOT = 0
        const val MAX_LINKS = 40
        val FILE_PERMISSIONS = "0777".toInt(8)
        val DIR_PERMISSIONS = "3777".toInt(8)
        val READ_WRITE = "666".toInt(8)
        val SET_GROUP = "2000".toInt(8)
        val APP_FOLDERS = Regex("(/sdcard|/storage/self/primary|/storage/emulated/\\d+)/Android/(data|obb)(/.*)?", RegexOption.IGNORE_CASE)
        val TOP_LEVEL = Regex("/[^/]*")
        // /data/app, /data/user/0, /data/media/0, and the folders that hold every app's shared files.
        val SYSTEM_DATA = Regex("/data/[^/]+(/\\d+)?|(/data/media/\\d+|/storage/emulated/\\d+)(/Android(/(data|obb))?)?", RegexOption.IGNORE_CASE)
    }
}

/** [RootSys] on Android. */
internal object AndroidRootSys : RootSys {
    private const val O_PATH = 0x200000 // Not in OsConstants; the same on every architecture Android runs on.

    override fun pin(path: String): Pin? = try {
        pinned(open(path, O_PATH or OsConstants.O_NOFOLLOW))
    } catch (e: RootException) {
        if (e.error == RootError.Missing) null else throw e
    }

    private fun open(path: String, flags: Int): ParcelFileDescriptor = attempt(path) {
        val fd = Os.open(path, flags, "600".toInt(8))
        // The descriptor's number, which its /proc path needs, is only public on ParcelFileDescriptor.
        try { ParcelFileDescriptor.dup(fd) } finally { Os.close(fd) }
    }

    private fun pinned(fd: ParcelFileDescriptor): Pin = try {
        attempt("") {
            val st = Os.fstat(fd.fileDescriptor)
            Pin("/proc/self/fd/${fd.fd}", st.st_mode, st.st_uid, st.st_gid, st.st_dev, st.st_ino, st.st_size, st.st_mtime * 1000, fd)
        }
    } catch (t: Throwable) {
        runCatching { fd.close() }
        throw t
    }

    override fun names(dir: Pin): List<String> =
        File(dir.path).list()?.toList() ?: open(dir.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK).close().let { throw RootException(RootError.Special, realPath(dir)) }

    override fun readLink(path: String): String = attempt(path) { Os.readlink(path) }
    override fun realPath(pin: Pin): String = readLink(pin.path)

    override fun mountPoints(): List<String> = File("/proc/self/mountinfo").readLines().mapNotNull { line ->
        line.split(' ').getOrNull(4)?.replace(Regex("\\\\(\\d{3})")) { it.groupValues[1].toInt(8).toChar().toString() }
    }

    override fun mkdir(path: String) = attempt(path) { Os.mkdir(path, "700".toInt(8)) }

    override fun create(path: String): Pin =
        pinned(open(path, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or OsConstants.O_NOFOLLOW))

    override fun remove(path: String) = attempt(path) { Os.remove(path) }

    override fun rename(from: String, to: String): Boolean = try {
        Os.rename(from, to)
        true
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.EXDEV) false else throw e.asRoot(from)
    }

    override fun setOwner(pin: Pin, uid: Int, gid: Int, mode: Int, labelFrom: Pin) {
        whereSupported { Os.chown(pin.path, uid, gid) }
        whereSupported { Os.chmod(pin.path, mode) } // After chown, which clears the set-id bits.
        whereSupported { Os.setxattr(pin.path, LABEL, Os.getxattr(labelFrom.path, LABEL), 0) }
    }

    /** SD cards and Android's own storage layer give every file the same owner and refuse to change it, even for root. */
    private inline fun whereSupported(call: () -> Unit) {
        try {
            call()
        } catch (e: ErrnoException) {
            if (e.errno !in listOf(OsConstants.EPERM, OsConstants.EOPNOTSUPP, OsConstants.ENOSYS, OsConstants.ENODATA)) throw e.asRoot("")
        }
    }

    override fun read(file: Pin): InputStream =
        ParcelFileDescriptor.AutoCloseInputStream(open(file.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK))

    override fun write(file: Pin): OutputStream =
        ParcelFileDescriptor.AutoCloseOutputStream(open(file.path, OsConstants.O_WRONLY or OsConstants.O_TRUNC or OsConstants.O_NONBLOCK))

    private const val LABEL = "security.selinux"

    private inline fun <T> attempt(path: String, call: () -> T): T = try {
        call()
    } catch (e: ErrnoException) {
        throw e.asRoot(path)
    }

    private fun ErrnoException.asRoot(path: String): RootException {
        // The /proc prefix means nothing to the user.
        val name = path.substringAfterLast('/')
        val error = when (errno) {
            OsConstants.ENOENT, OsConstants.ENOTDIR -> RootError.Missing
            OsConstants.EACCES, OsConstants.EPERM -> RootError.Denied
            OsConstants.EROFS -> RootError.ReadOnly
            OsConstants.EEXIST -> RootError.Exists
            OsConstants.ELOOP -> RootError.Link
            else -> RootError.Other
        }
        return RootException(error, if (error == RootError.Other) "$name: ${Os.strerror(errno)}" else name, this)
    }
}
