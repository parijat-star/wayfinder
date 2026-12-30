// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.Context
import android.os.Process as AndroidProcess
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.droid.wayfinder.R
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
import kotlin.concurrent.thread
import kotlin.concurrent.timer
import kotlin.concurrent.timerTask
import kotlin.system.exitProcess

/*
 * Root mode. [RootHelper] runs [RootFiles] as root in an `app_process` started through `su`;
 * [RootFileSystem] talks to it over that process's stdin/stdout, one request at a time.
 * Request: op byte + arguments. Reply: status byte (0 ok, 1 [RootError] + detail) + result.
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
    private const val POLLRDHUP: Short = 0x2000 // Not in OsConstants; the same on every architecture Android runs on.

    /** [args]: the Android user, then Wayfinder's private folders. */
    @JvmStatic
    fun main(args: Array<String>) {
        val out = DataOutputStream(FileOutputStream(FileDescriptor.out).buffered(ROOT_CHUNK + 64))
        System.setOut(System.err) // Nothing else may write to the protocol pipe.
        thread(isDaemon = true) { exitWhenAbandoned() }
        runCatching {
            val files = RootFiles(AndroidRootSys, own = args.drop(1), user = args.first().toInt())
            serve(DataInputStream(FileInputStream(FileDescriptor.`in`).buffered(ROOT_CHUNK + 64)), out, files)
        }
        exitProcess(0)
    }

    /** Ends this process when the app closes the pipe, even in the middle of a request: the app may not signal a root process. */
    private fun exitWhenAbandoned() {
        // A pipe reports a hang-up without being asked; a socket, which some `su` put in between, only as POLLRDHUP.
        val stdin = arrayOf(StructPollfd().apply { fd = FileDescriptor.`in`; events = POLLRDHUP })
        while (true) {
            try {
                if (Os.poll(stdin, -1) > 0) exitProcess(0)
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EINTR) return
            }
        }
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
            out.writeByte(((e as? RootException)?.error ?: RootError.Other).ordinal)
            out.writeUTF(((e as? RootException)?.detail ?: e.message ?: e.javaClass.simpleName).take(1000))
            out.flush()
            return
        }
        out.writeByte(OK)
        buf.writeTo(out)
        out.flush()
    }
}

/** The pipes to a running [RootHelper]. Requests hold this object's monitor; [close] doesn't, so it also ends a stuck one. */
internal class RootConnection(private val rawIn: InputStream, private val rawOut: OutputStream, private val process: Process? = null) : Closeable {
    val input = DataInputStream(rawIn.buffered(ROOT_CHUNK + 64))
    val out = DataOutputStream(rawOut.buffered(ROOT_CHUNK + 64))
    var openStreams = 0
    var lastUse = System.nanoTime()
    @Volatile var closed = false
        private set

    /** Waits for the helper. The root manager may ask the user first, so this gives it a minute. */
    fun handshake() {
        val watchdog = Timer(true).apply { schedule(timerTask { close() }, 60_000) }
        try {
            if (input.readInt() != RootHelper.MAGIC) throw IOException("Root helper didn't start")
        } finally {
            watchdog.cancel()
        }
    }

    override fun close() {
        closed = true
        process?.destroy()
        runCatching { rawOut.close() }
        runCatching { rawIn.close() }
    }

    companion object {
        /** Starts [RootHelper] through `su`. */
        fun su(apk: String, args: List<String>): RootConnection {
            val p = try {
                ProcessBuilder("su").redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).start()
            } catch (e: IOException) {
                throw RootException(RootError.Unavailable, cause = e)
            }
            return RootConnection(p.inputStream, p.outputStream, p).also {
                // A su that refuses at once breaks the pipe here; the handshake reports that.
                runCatching {
                    it.out.write(startScript(apk, args).toByteArray())
                    it.out.flush()
                }
            }
        }

        /**
         * What `su`'s shell runs. Android hides the other apps' folders in /data/data from each app, and a root manager may
         * start `su` in that same view, so the helper moves to the system's own if it may.
         */
        internal fun startScript(apk: String, args: List<String>): String {
            fun quoted(s: String) = "'" + s.replace("'", "'\\''") + "'"
            return "export CLASSPATH=${quoted(apk)}\n" +
                "enter='nsenter -t 1 -m --'; \$enter true 2>/dev/null || enter=\n" +
                "exec \$enter /system/bin/app_process /system/bin --nice-name=wayfinder_root ${RootHelper::class.java.name} " +
                "${args.joinToString(" ", transform = ::quoted)}\n"
        }
    }
}

/** [FileSystem] served by [RootHelper] running as root. Starts the helper on first use and ends it after [idleMs] without any. */
class RootFileSystem internal constructor(private val idleMs: Long = 10 * 60_000L, private val connect: () -> RootConnection) : FileSystem {
    @Volatile private var conn: RootConnection? = null
    @Volatile private var starting: RootConnection? = null
    @Volatile private var stopped = false

    // A refused `su` is remembered until [start], so browsing doesn't ask the root manager again on every call.
    private var refused: RootException? = null

    /** Runs one request. A stream passes the connection it was opened on: its handle means nothing to another helper. */
    private fun <T> call(op: Int, args: DataOutputStream.() -> Unit, stream: RootConnection? = null, result: RootConnection.() -> T): T {
        while (true) {
            val c = stream ?: connection()
            synchronized(c) { if (!c.closed) return exchange(c, op, args, result) }
            if (stream != null) throw gone()
        }
    }

    private fun <T> exchange(c: RootConnection, op: Int, args: DataOutputStream.() -> Unit, result: RootConnection.() -> T): T {
        val failure = try {
            c.lastUse = System.nanoTime()
            c.out.writeByte(op)
            c.out.args()
            c.out.flush()
            if (c.input.readByte().toInt() == OK) return c.result()
            RootException(RootError.entries[c.input.readUnsignedByte()], c.input.readUTF())
        } catch (e: IOException) {
            // The helper died or the pipe broke: the next call starts a fresh one.
            c.close()
            throw gone(e)
        }
        throw failure
    }

    private fun gone(cause: IOException? = null) = RootException(if (stopped) RootError.Off else RootError.Lost, cause = cause)

    private fun connection(): RootConnection {
        conn?.takeIf { !it.closed }?.let { return it }
        synchronized(this) {
            conn?.takeIf { !it.closed }?.let { return it }
            if (stopped) throw RootException(RootError.Off)
            refused?.let { throw RootException(it.error, cause = it) }
            try {
                val c = connect()
                starting = c
                // [disconnect] either sees this connection or is seen here.
                if (!stopped) c.handshake()
                conn = c
                if (stopped) c.close() else closeWhenIdle(c)
            } catch (e: IOException) {
                starting?.close()
                if (!stopped) throw RootException((e as? RootException)?.error ?: RootError.Refused, cause = e).also { refused = it }
            } finally {
                starting = null
            }
            return conn?.takeIf { !stopped } ?: throw RootException(RootError.Off)
        }
    }

    private fun closeWhenIdle(c: RootConnection) {
        val t = java.util.Timer("wayfinder-root-idle", true)
        t.scheduleAtFixedRate(
            object : java.util.TimerTask() {
                override fun run() {
                    synchronized(c) {
                        if (c.openStreams == 0 && System.nanoTime() - c.lastUse >= idleMs * 1_000_000) c.close()
                    }
                    if (c.closed) t.cancel()
                }
            },
            idleMs,
            idleMs,
        )
    }

    /** Lets calls start the helper again after [disconnect]. */
    fun allow() { stopped = false }

    /** Starts the helper now, asking the root manager again even if it refused before. */
    fun start() {
        synchronized(this) { refused = null }
        connection()
    }

    /** Ends the helper and whatever it is doing or waiting for, without waiting itself; nothing starts it again until [allow]. */
    fun disconnect() {
        stopped = true
        val ending = listOfNotNull(starting, conn)
        thread { ending.forEach(RootConnection::close) }
    }

    override fun isPrivileged(path: String) = true
    override fun list(path: String): List<FileEntry> = call(LIST, { writeUTF(path) }) { List(input.readInt()) { input.readEntry() } }
    override fun stat(path: String): FileEntry? = call(STAT, { writeUTF(path) }) { if (input.readBoolean()) input.readEntry() else null }
    override fun exists(path: String) = stat(path) != null
    override fun mkdir(path: String) = call(MKDIR, { writeUTF(path) }) {}
    override fun createFile(path: String) = call(CREATE, { writeUTF(path) }) {}
    override fun delete(path: String) = call(DELETE, { writeUTF(path) }) {}
    override fun rename(path: String, newName: String): String = call(RENAME, { writeUTF(path); writeUTF(newName) }) { input.readUTF() }
    override fun move(src: String, dstPath: String): Boolean = call(MOVE, { writeUTF(src); writeUTF(dstPath) }) { input.readBoolean() }

    /** Opens a stream in the helper: its connection and its number there. */
    private fun open(op: Int, path: String): Pair<RootConnection, Int> =
        call(op, { writeUTF(path) }) { val h = input.readInt(); openStreams++; this to h }

    private fun close(c: RootConnection, h: Int) {
        synchronized(c) { c.openStreams-- }
        call(CLOSE, { writeInt(h) }, c) {}
    }

    override fun openInput(path: String): InputStream {
        val (c, h) = open(OPEN_READ, path)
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
                return call(READ, { writeInt(h); writeInt(minOf(len, ROOT_CHUNK)) }, c) {
                    val n = input.readInt()
                    if (n < 0) eof = true else input.readFully(b, off, n)
                    n
                }
            }

            override fun close() {
                if (closed) return
                closed = true
                runCatching { close(c, h) }
            }
        }.buffered(ROOT_CHUNK)
    }

    override fun openOutput(path: String): OutputStream {
        val (c, h) = open(OPEN_WRITE, path)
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
                    call(WRITE, { writeInt(h); writeInt(n); write(b, start, n) }, c) {}
                    o += n
                    left -= n
                }
            }

            override fun close() {
                if (closed) return
                closed = true
                close(c, h)
            }
        }.buffered(ROOT_CHUNK)
    }

    companion object {
        /** The process-wide helper, shared by all windows so `su` is asked once. Tests put a fake here. */
        @Volatile internal var instance: RootFileSystem? = null

        fun shared(context: Context): RootFileSystem = instance ?: synchronized(this) {
            instance ?: run {
                val app = context.applicationContext
                RootError.describe = { e, detail -> describe(app, e, detail) }
                val user = AndroidProcess.myUid() / 100_000
                RootFileSystem { RootConnection.su(app.applicationInfo.sourceDir, listOf("$user") + privateStorage(app)) }.also { instance = it }
            }
        }

        /** Wayfinder's own internal and device-protected storage (saved servers, settings). */
        fun privateStorage(context: Context): List<String> =
            listOfNotNull(context.applicationInfo.dataDir, context.applicationInfo.deviceProtectedDataDir)
                .filter { it.isNotBlank() }.map(FsPath::normalize).distinct()

        private fun describe(context: Context, error: RootError, detail: String): String = when (error) {
            RootError.Other -> detail
            RootError.Missing -> context.getString(R.string.root_error_missing, detail)
            RootError.Denied -> context.getString(R.string.root_error_denied, detail)
            RootError.ReadOnly -> context.getString(R.string.root_error_read_only, detail)
            RootError.Exists -> context.getString(R.string.root_error_exists, detail)
            RootError.Protected -> context.getString(R.string.root_error_protected, detail)
            RootError.Link -> context.getString(R.string.root_error_link, detail)
            RootError.Special -> context.getString(R.string.root_error_special, detail)
            RootError.OwnFiles -> context.getString(R.string.root_error_own_files)
            RootError.Off -> context.getString(R.string.root_error_off)
            RootError.Unavailable -> context.getString(R.string.root_error_unavailable)
            RootError.Refused -> context.getString(R.string.root_error_refused)
            RootError.Lost -> context.getString(R.string.root_error_lost)
            RootError.Incomplete -> context.getString(R.string.root_error_incomplete, detail)
        }
    }
}

/** Where root mode serves a local path from. */
enum class RootRoute { Local, Root, LocalThenRoot }

// /storage/emulated/<user>, /storage/self/primary and removable volumes such as /storage/1A2B-3C4D.
private val SHARED_STORAGE = Regex("/sdcard(/.*)?|/storage/(emulated/\\d+|self/primary|(?!(emulated|self)(/|$))[^/]+)(/.*)?")

/**
 * Shared storage (and any other [storage] the app already shows) stays with the app's own All files access, except
 * Android/data and Android/obb, which Android hides from it. Wayfinder's [own] folders never need root. Everything
 * else (/, /data, /system, ...) is listed without root where that works.
 */
fun rootRoute(path: String, own: List<String> = emptyList(), storage: List<String> = emptyList()): RootRoute {
    val p = File(FsPath.normalize(path)).normalize().path
    return when {
        own.any { FsPath.isWithin(it, p) } -> RootRoute.Local
        DirectoryIndex.hasRestrictedAndroidAppSegment(p) -> RootRoute.Root
        SHARED_STORAGE.matches(p) || storage.any { FsPath.isWithin(it, p) } -> RootRoute.Local
        else -> RootRoute.LocalThenRoot
    }
}

/** The local backend: plain [local] access, plus [root] where [route] says so (see [rootRoute]). */
class RootAwareFileSystem(
    private val local: FileSystem,
    private val root: () -> FileSystem,
    private val route: (String) -> RootRoute,
) : FileSystem {
    override fun isPrivileged(path: String) = route(path) != RootRoute.Local

    // Only looking is tried locally first. The app's own file calls follow links, and other apps may have planted some here.
    private fun fs(path: String) = if (isPrivileged(path)) root() else local

    override fun list(path: String): List<FileEntry> = when (route(path)) {
        RootRoute.Local -> local.list(path)
        RootRoute.Root -> root().list(path)
        RootRoute.LocalThenRoot -> try { local.list(path) } catch (_: IOException) { root().list(path) }
    }

    override fun stat(path: String): FileEntry? {
        val route = route(path)
        return (if (route == RootRoute.Root) null else local.stat(path))
            ?: if (route == RootRoute.Local) null else try { root().stat(path) } catch (_: IOException) { null }
    }

    override fun exists(path: String) = if (isPrivileged(path)) stat(path) != null else local.exists(path)
    override fun mkdir(path: String) = fs(path).mkdir(path)
    override fun createFile(path: String) = fs(path).createFile(path)
    override fun delete(path: String) = fs(path).delete(path)
    override fun rename(path: String, newName: String) = fs(path).rename(path, newName)
    // Between root's folders and the app's, the caller copies: they are different file systems anyway.
    override fun move(src: String, dstPath: String) = isPrivileged(src) == isPrivileged(dstPath) && fs(src).move(src, dstPath)
    override fun openInput(path: String) = fs(path).openInput(path)
    override fun openOutput(path: String) = fs(path).openOutput(path)
}
