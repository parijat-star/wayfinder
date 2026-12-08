// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.system.Os
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Timer
import kotlin.concurrent.timerTask
import kotlin.system.exitProcess

/*
 * Root mode. [RootHelper] runs [LocalFileSystem] as root in an `app_process` started through `su`;
 * [RootFileSystem] talks to it over that process's stdin/stdout, one request at a time.
 * Request: op byte + arguments. Reply: status byte (0 ok, 1 error + message) + result.
 */
private const val LIST = 1
private const val STAT = 2
private const val MKDIR = 3
private const val CREATE = 4
private const val DELETE = 5
private const val RENAME = 6
private const val MOVE = 7
private const val OPEN_READ = 8
private const val READ = 9
private const val OPEN_WRITE = 10
private const val WRITE = 11
private const val CLOSE = 12
private const val OK = 0
private const val ERROR = 1
internal const val ROOT_CHUNK = 256 * 1024

private fun DataOutputStream.writeEntry(e: FileEntry) {
    writeUTF(e.path); writeUTF(e.name); writeBoolean(e.isDir); writeLong(e.size); writeLong(e.modified)
    writeBoolean(e.isHidden); writeInt(e.mode); writeBoolean(e.isLink)
}

private fun DataInputStream.readEntry() = FileEntry(
    path = readUTF(), name = readUTF(), isDir = readBoolean(), size = readLong(), modified = readLong(),
    isHidden = readBoolean(), mode = readInt(), isLink = readBoolean(),
)

/** Entry point of the root process: `app_process` runs [main] from Wayfinder's own APK. */
object RootHelper {
    internal const val MAGIC = 0x57465254

    @JvmStatic
    fun main(args: Array<String>) {
        val out = DataOutputStream(FileOutputStream(FileDescriptor.out).buffered(ROOT_CHUNK + 64))
        System.setOut(System.err) // Nothing else may write to the protocol pipe.
        runCatching { serve(DataInputStream(FileInputStream(FileDescriptor.`in`).buffered(ROOT_CHUNK + 64)), out, InheritingFileSystem(LocalFileSystem())) }
        exitProcess(0)
    }

    /** Answers requests until [input] ends, which happens when the app process exits. */
    internal fun serve(input: DataInputStream, out: DataOutputStream, fs: FileSystem) {
        out.writeInt(MAGIC)
        out.flush()
        val streams = HashMap<Int, Closeable>()
        var next = 0
        try {
            while (true) {
                // Each branch reads all its arguments before acting, so a failure never leaves unread bytes behind.
                when (val op = input.read()) {
                    -1 -> return
                    LIST -> input.readUTF().let { p -> reply(out) { fs.list(p).let { l -> writeInt(l.size); l.forEach { writeEntry(it) } } } }
                    STAT -> input.readUTF().let { p -> reply(out) { val e = fs.stat(p); writeBoolean(e != null); e?.let { writeEntry(it) } } }
                    MKDIR -> input.readUTF().let { p -> reply(out) { fs.mkdir(p) } }
                    CREATE -> input.readUTF().let { p -> reply(out) { fs.createFile(p) } }
                    DELETE -> input.readUTF().let { p -> reply(out) { fs.delete(p) } }
                    RENAME -> { val p = input.readUTF(); val n = input.readUTF(); reply(out) { writeUTF(fs.rename(p, n)) } }
                    MOVE -> { val s = input.readUTF(); val d = input.readUTF(); reply(out) { writeBoolean(fs.move(s, d)) } }
                    OPEN_READ -> input.readUTF().let { p -> reply(out) { streams[++next] = fs.openInput(p); writeInt(next) } }
                    OPEN_WRITE -> input.readUTF().let { p -> reply(out) { streams[++next] = fs.openOutput(p); writeInt(next) } }
                    READ -> {
                        val h = input.readInt()
                        val max = input.readInt().coerceIn(1, ROOT_CHUNK)
                        reply(out) {
                            val buf = ByteArray(max)
                            val n = (streams[h] as? InputStream ?: throw IOException("Stream closed")).read(buf)
                            writeInt(n)
                            if (n > 0) write(buf, 0, n)
                        }
                    }
                    WRITE -> {
                        val h = input.readInt()
                        val n = input.readInt()
                        if (n !in 0..ROOT_CHUNK) throw IOException("Bad write size $n")
                        val buf = ByteArray(n).also { input.readFully(it) }
                        reply(out) { (streams[h] as? OutputStream ?: throw IOException("Stream closed")).write(buf) }
                    }
                    CLOSE -> input.readInt().let { h -> reply(out) { streams.remove(h)?.close() } }
                    else -> throw IOException("Unknown request $op")
                }
            }
        } finally {
            streams.values.forEach { runCatching { it.close() } }
        }
    }

    private inline fun reply(out: DataOutputStream, body: DataOutputStream.() -> Unit) {
        val buf = ByteArrayOutputStream()
        try {
            DataOutputStream(buf).body()
        } catch (e: Exception) {
            out.writeByte(ERROR)
            out.writeUTF((e.message ?: e.javaClass.simpleName).take(1000))
            out.flush()
            return
        }
        out.writeByte(OK)
        buf.writeTo(out)
        out.flush()
    }
}

/**
 * Files root creates would belong to root, so the app owning the folder (Android/data/<app>, /data/data/<app>) could
 * no longer use them. New files and folders take their folder's owner, group, mode and SELinux label instead.
 */
private class InheritingFileSystem(private val fs: FileSystem) : FileSystem by fs {
    override fun mkdir(path: String) {
        val created = generateSequence(File(path)) { it.parentFile }.takeWhile { !it.exists() }.toList().asReversed()
        fs.mkdir(path)
        created.forEach(::inherit)
    }

    override fun createFile(path: String) {
        fs.createFile(path)
        inherit(File(path))
    }

    override fun openOutput(path: String): OutputStream {
        val existed = File(path).exists()
        return fs.openOutput(path).also { if (!existed) inherit(File(path)) }
    }

    // A rename keeps the old owner: across owners, return false so the caller copies and the copies inherit.
    override fun move(src: String, dstPath: String): Boolean {
        val sameOwner = runCatching { Os.lstat(src).st_uid == Os.stat(File(dstPath).parent ?: "/").st_uid }.getOrDefault(true)
        return sameOwner && fs.move(src, dstPath)
    }

    private fun inherit(f: File) {
        val parent = f.parent ?: return
        runCatching {
            val st = Os.stat(parent)
            Os.chown(f.path, st.st_uid, st.st_gid)
            Os.chmod(f.path, st.st_mode and if (f.isDirectory) MODE_BITS else RW_BITS)
            Os.setxattr(f.path, "security.selinux", Os.getxattr(parent, "security.selinux"), 0)
        }
    }

    private companion object {
        val MODE_BITS = "7777".toInt(8)
        val RW_BITS = "666".toInt(8)
    }
}

/** The pipes to a running [RootHelper]. */
internal class RootConnection(val input: DataInputStream, val out: DataOutputStream, private val process: Process? = null) : Closeable {
    init {
        if (input.readInt() != RootHelper.MAGIC) throw IOException("Root helper didn't start")
    }

    override fun close() {
        runCatching { out.close() }
        runCatching { input.close() }
        process?.destroy()
    }

    companion object {
        /** Starts [RootHelper] through `su`. The root manager may ask the user first, so this waits up to a minute. */
        fun su(apk: String): RootConnection {
            val p = try {
                ProcessBuilder("su").redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).start()
            } catch (e: IOException) {
                throw IOException("Root access isn't available on this device", e)
            }
            val watchdog = Timer(true).apply { schedule(timerTask { p.destroy() }, 60_000) }
            try {
                val out = DataOutputStream(p.outputStream.buffered(ROOT_CHUNK + 64))
                val quotedApk = "'" + apk.replace("'", "'\\''") + "'"
                out.write(
                    ("export CLASSPATH=$quotedApk\n" +
                        "exec /system/bin/app_process /system/bin --nice-name=wayfinder_root ${RootHelper::class.java.name}\n").toByteArray(),
                )
                out.flush()
                return RootConnection(DataInputStream(p.inputStream.buffered(ROOT_CHUNK + 64)), out, p)
            } catch (e: IOException) {
                p.destroy()
                throw IOException("Root access was denied or isn't available", e)
            } finally {
                watchdog.cancel()
            }
        }
    }
}

/** [FileSystem] served by [RootHelper] running as root. Starts the helper on first use. */
class RootFileSystem internal constructor(private val connect: () -> RootConnection) : FileSystem {
    private var conn: RootConnection? = null

    // A refused `su` is remembered until [start], so browsing doesn't ask the root manager again on every call.
    private var refused: IOException? = null

    private class RemoteError(message: String) : Exception(message)

    @Synchronized
    private fun <T> call(op: Int, args: DataOutputStream.() -> Unit, result: DataInputStream.() -> T): T {
        val c = conn ?: open()
        try {
            c.out.writeByte(op)
            c.out.args()
            c.out.flush()
            if (c.input.readByte().toInt() != OK) throw RemoteError(c.input.readUTF())
            return c.input.result()
        } catch (e: RemoteError) {
            throw IOException(e.message)
        } catch (e: IOException) {
            // The helper died or the pipe broke: start a fresh one next time.
            conn = null
            c.close()
            throw IOException("Root access was lost", e)
        }
    }

    private fun open(): RootConnection {
        refused?.let { throw IOException(it.message, it) }
        return try {
            connect().also { conn = it }
        } catch (e: IOException) {
            refused = e
            throw e
        }
    }

    /** Starts the helper now, asking the root manager again even if it refused before. */
    @Synchronized
    fun start() {
        refused = null
        if (conn == null) open()
    }

    /** Stops the helper process; the next call starts a new one. */
    @Synchronized
    fun disconnect() {
        conn?.close()
        conn = null
    }

    override fun list(path: String): List<FileEntry> = call(LIST, { writeUTF(path) }) { List(readInt()) { readEntry() } }
    override fun stat(path: String): FileEntry? = call(STAT, { writeUTF(path) }) { if (readBoolean()) readEntry() else null }
    override fun exists(path: String) = stat(path) != null
    override fun mkdir(path: String) = call(MKDIR, { writeUTF(path) }) {}
    override fun createFile(path: String) = call(CREATE, { writeUTF(path) }) {}
    override fun delete(path: String) = call(DELETE, { writeUTF(path) }) {}
    override fun rename(path: String, newName: String): String = call(RENAME, { writeUTF(path); writeUTF(newName) }) { readUTF() }
    override fun move(src: String, dstPath: String): Boolean = call(MOVE, { writeUTF(src); writeUTF(dstPath) }) { readBoolean() }

    override fun openInput(path: String): InputStream {
        val h = call(OPEN_READ, { writeUTF(path) }) { readInt() }
        return object : InputStream() {
            private var eof = false
            private var closed = false

            override fun read(): Int {
                val b = ByteArray(1)
                return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (eof || closed) return -1
                return call(READ, { writeInt(h); writeInt(minOf(len, ROOT_CHUNK)) }) {
                    val n = readInt()
                    if (n < 0) eof = true else readFully(b, off, n)
                    n
                }
            }

            override fun close() {
                if (closed) return
                closed = true
                runCatching { call(CLOSE, { writeInt(h) }) {} }
            }
        }.buffered(ROOT_CHUNK)
    }

    override fun openOutput(path: String): OutputStream {
        val h = call(OPEN_WRITE, { writeUTF(path) }) { readInt() }
        return object : OutputStream() {
            private var closed = false

            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (closed) throw IOException("Stream closed")
                var o = off
                var left = len
                while (left > 0) {
                    val n = minOf(left, ROOT_CHUNK)
                    val start = o
                    call(WRITE, { writeInt(h); writeInt(n); write(b, start, n) }) {}
                    o += n
                    left -= n
                }
            }

            override fun close() {
                if (closed) return
                closed = true
                call(CLOSE, { writeInt(h) }) {}
            }
        }.buffered(ROOT_CHUNK)
    }

    companion object {
        @Volatile private var shared: RootFileSystem? = null

        /** The process-wide helper, shared by all windows so `su` is asked once. */
        fun shared(context: Context): RootFileSystem = shared ?: synchronized(this) {
            shared ?: RootFileSystem { RootConnection.su(context.applicationInfo.sourceDir) }.also { shared = it }
        }

        /** Stops the shared helper if one is running. */
        fun stopShared() = shared?.disconnect()
    }
}

/** Where root mode serves a local path from. */
enum class RootRoute { Local, Root, LocalThenRoot }

// /storage/emulated/<user>, /storage/self/primary and removable volumes such as /storage/1A2B-3C4D.
private val SHARED_STORAGE = Regex("/storage/(emulated/\\d+|self/primary|(?!(emulated|self)(/|$))[^/]+)(/.*)?")

/**
 * Shared storage stays with the app's own All files access, except Android/data and Android/obb, which Android
 * hides from it. Everything else (/, /data, /system, ...) is tried without root first.
 */
fun rootRoute(path: String): RootRoute {
    val p = File(FsPath.normalize(path)).normalize().path
    return when {
        DirectoryIndex.hasRestrictedAndroidAppSegment(p) -> RootRoute.Root
        SHARED_STORAGE.matches(p) -> RootRoute.Local
        else -> RootRoute.LocalThenRoot
    }
}

/** The local backend: plain [local] access, plus [root] for blocked paths while [enabled] (see [rootRoute]). */
class RootAwareFileSystem(
    private val local: FileSystem,
    private val root: () -> FileSystem,
    private val enabled: () -> Boolean,
) : FileSystem {
    private fun route(path: String) = if (enabled()) rootRoute(path) else RootRoute.Local

    private inline fun <T> pick(path: String, op: FileSystem.() -> T): T = when (route(path)) {
        RootRoute.Local -> local.op()
        RootRoute.Root -> root().op()
        RootRoute.LocalThenRoot -> try {
            local.op()
        } catch (_: IOException) {
            root().op()
        }
    }

    private inline fun <T> rootOrNull(op: FileSystem.() -> T): T? = try {
        root().op()
    } catch (_: IOException) {
        null
    }

    override fun list(path: String) = pick(path) { list(path) }
    override fun stat(path: String): FileEntry? = when (route(path)) {
        RootRoute.Local -> local.stat(path)
        RootRoute.Root -> rootOrNull { stat(path) }
        RootRoute.LocalThenRoot -> local.stat(path) ?: rootOrNull { stat(path) }
    }
    override fun exists(path: String) = if (route(path) == RootRoute.Local) local.exists(path) else stat(path) != null
    override fun mkdir(path: String) = pick(path) { mkdir(path) }
    override fun createFile(path: String) = pick(path) { createFile(path) }
    override fun delete(path: String) = pick(path) { delete(path) }
    override fun rename(path: String, newName: String) = pick(path) { rename(path, newName) }
    override fun move(src: String, dstPath: String): Boolean {
        val routes = setOf(route(src), route(dstPath))
        return when {
            RootRoute.Root in routes -> rootOrNull { move(src, dstPath) } ?: false
            RootRoute.LocalThenRoot in routes -> local.move(src, dstPath) || rootOrNull { move(src, dstPath) } == true
            else -> local.move(src, dstPath)
        }
    }
    override fun openInput(path: String) = pick(path) { openInput(path) }
    override fun openOutput(path: String) = pick(path) { openOutput(path) }
}
