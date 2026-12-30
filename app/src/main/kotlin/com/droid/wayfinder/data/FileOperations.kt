// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipInputStream

/**
 * Routes paths to the right [FileSystem] (local, SMB, read-only zip, and by URI scheme the WebDAV / FTP / SAF
 * systems in [byScheme]) and resolves virtual roots (Network, Trash).
 */
class FileRepository(
    private val local: FileSystem,
    private val smb: FileSystem,
    private val trash: TrashManager?,
    private val networkRoot: () -> List<FileEntry> = { emptyList() },
    /** Extra file systems keyed by path scheme: `dav`, `davs`, `ftp`, `ftps`, `saf`. */
    private val byScheme: Map<String, FileSystem> = emptyMap(),
) {
    companion object {
        @Volatile internal var localTestOverride: FileSystem? = null
        internal val schemeTestOverrides = java.util.concurrent.ConcurrentHashMap<String, FileSystem>()
    }

    val zip = ZipFileSystem()

    fun fs(path: String): FileSystem = when {
        FsPath.isSmb(path) -> schemeTestOverrides["smb"] ?: smb
        FsPath.isZip(path) -> zip
        FsPath.isRemote(path) -> RemoteUri.schemeOf(path)?.let { schemeTestOverrides[it] ?: byScheme[it] }
            ?: throw java.io.IOException("Unsupported location: ${path.substringBefore("://")}://")
        else -> localTestOverride ?: local
    }

    fun list(path: String): List<FileEntry> = when (path) {
        FsPath.SMB_ROOT -> networkRoot()
        FsPath.TRASH_ROOT -> trash?.list() ?: emptyList()
        else -> fs(path).list(path)
    }
}

enum class Conflict { Replace, KeepBoth, Skip }

data class Progress(
    val title: String,
    val doneBytes: Long = 0,
    val totalBytes: Long = 0,
    val doneItems: Int = 0,
    val totalItems: Int = 0,
    val current: String = "",
) {
    val fraction: Float? get() = if (totalBytes > 0) (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
    else if (totalItems > 0) doneItems.toFloat() / totalItems else null
}

/** Result of a copy/move: the destination path created for each source. */
data class Transfer(val source: String, val target: String)

class FileOperations(
    private val repo: FileRepository,
    private val stagingRoot: File? = null,
) {

    companion object {
        /** Upper bound on remote/SAF encrypted archive size staged to local cache for decryption. */
        const val MAX_REMOTE_ARCHIVE_BYTES: Long = 512L shl 20

        /**
         * Builds a hidden sibling staging/backup filename that preserves [targetName]'s file extension
         * (so MIME-inferring providers never stamp `application/octet-stream`) while keeping total
         * UTF-8 length within [FsPath.MAX_NAME_BYTES] without splitting surrogate pairs.
         */
        internal fun buildTempSiblingName(prefixTag: String, targetName: String): String {
            val prefix = ".$prefixTag-${System.nanoTime()}-"
            val full = prefix + targetName
            if (full.toByteArray(Charsets.UTF_8).size <= FsPath.MAX_NAME_BYTES) return full
            val ext = when {
                targetName.endsWith(".tar.gz", ignoreCase = true) && targetName.length > 7 ->
                    targetName.substring(targetName.length - 7)
                else -> {
                    val dot = targetName.lastIndexOf('.')
                    if (dot > 0 && targetName.length - dot <= 32) targetName.substring(dot) else ""
                }
            }
            val stem = if (ext.isNotEmpty()) targetName.substring(0, targetName.length - ext.length) else targetName
            val budget = (
                FsPath.MAX_NAME_BYTES -
                    prefix.toByteArray(Charsets.UTF_8).size -
                    ext.toByteArray(Charsets.UTF_8).size
                ).coerceAtLeast(0)
            val sb = StringBuilder()
            var used = 0
            var i = 0
            while (i < stem.length) {
                val cp = stem.codePointAt(i)
                val cpBytes = when {
                    cp <= 0x7F -> 1
                    cp <= 0x7FF -> 2
                    cp <= 0xFFFF -> 3
                    else -> 4
                }
                if (used + cpBytes > budget) break
                sb.appendCodePoint(cp)
                used += cpBytes
                i += Character.charCount(cp)
            }
            return prefix + sb.toString() + ext
        }
    }

    private suspend fun check() = currentCoroutineContext().ensureActive()

    private fun stagingDir(): File =
        (stagingRoot ?: File(System.getProperty("java.io.tmpdir"), "wf-zip-stage")).apply { mkdirs() }

    fun uniqueName(dir: String, name: String): String {
        val fs = repo.fs(dir)
        if (!fs.exists(FsPath.child(dir, name))) return name
        val dot = name.lastIndexOf('.')
        val (base, ext) = if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
        var n = 1
        while (fs.exists(FsPath.child(dir, "$base ($n)$ext"))) {
            if (++n > MAX_NAME_ATTEMPTS) throw IOException("Couldn't find a free name for $name")
        }
        return "$base ($n)$ext"
    }

    /** Names in [sources] that already exist in [destDir]. */
    fun conflicts(sources: List<String>, destDir: String): List<String> {
        val fs = repo.fs(destDir)
        return sources.map { FsPath.name(it) }.filter { fs.exists(FsPath.child(destDir, it)) }
    }

    private fun isHiddenEntry(path: String, st: FileEntry): Boolean =
        st.isHidden || FsPath.name(path).startsWith(".")

    private fun sizeOf(
        path: String,
        depth: Int = 0,
        excludeHidden: Boolean = false,
        skipAllLinks: Boolean = false,
    ): Pair<Long, Int> {
        val fs = repo.fs(path)
        val st = fs.stat(path) ?: return 0L to 0
        if (skipAllLinks && isSymlinkSource(path, st)) return 0L to 0
        if (excludeHidden && isHiddenEntry(path, st)) return 0L to 0
        if (!st.isDir) return st.size.coerceAtLeast(0L) to 1
        if (st.isLink && (depth > 0 || fs.isPrivileged(path))) return 0L to 1 // linked folders are not followed below the top level
        if (depth >= FsPath.MAX_DEPTH) throw IOException("Folders are nested too deeply")
        var bytes = 0L
        var items = 0
        for (c in fs.list(path)) {
            if (skipAllLinks && isSymlinkSource(c.path, c)) continue
            if (excludeHidden && (c.isHidden || c.name.startsWith("."))) continue
            val isChildLink = isSymlinkSource(c.path, c)
            val (b, i) = if (c.isDir && !isChildLink) sizeOf(c.path, depth + 1, excludeHidden, skipAllLinks) else (if (c.isDir) 0L else c.size.coerceAtLeast(0L)) to 1
            bytes = saturatingAddBytes(bytes, b)
            items = (items.toLong() + i).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        return bytes to items
    }

    suspend fun measure(
        paths: List<String>,
        excludeHidden: Boolean = false,
        skipAllLinks: Boolean = false,
    ): Pair<Long, Int> {
        var bytes = 0L
        var items = 0
        for (p in paths) {
            check()
            val (b, i) = sizeOf(p, excludeHidden = excludeHidden, skipAllLinks = skipAllLinks)
            bytes = saturatingAddBytes(bytes, b)
            items = (items.toLong() + i).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        return bytes to items
    }

    private fun isSymlinkSource(src: String, st: FileEntry?): Boolean {
        if (st?.isLink == true) return true
        if (FsPath.isLocalFile(src) && FileRepository.localTestOverride == null && FileInfo.isSymlink(src)) return true
        val archiveOuter = FsPath.zipSplit(src)?.first
        if (archiveOuter != null && FileRepository.localTestOverride == null && FileInfo.isSymlink(archiveOuter)) return true
        return false
    }

    suspend fun transfer(
        sources: List<String>,
        destDir: String,
        move: Boolean,
        conflict: Conflict,
        onProgress: (Progress) -> Unit,
    ): List<Transfer> {
        val title = if (move) "Moving" else "Copying"
        val results = mutableListOf<Transfer>()
        val (totalBytes, totalItems) = if (move && sources.all { repo.fs(it) === repo.fs(destDir) }) 0L to sources.size
        else measure(sources, skipAllLinks = true)
        var state = Progress(title, 0, totalBytes, 0, totalItems)
        onProgress(state)

        for (src in sources) {
            check()
            val srcFs = repo.fs(src)
            val initialSrcStat = srcFs.stat(src)
            if (initialSrcStat != null) skipsLink(srcFs, initialSrcStat, 0)
            if (isSymlinkSource(src, initialSrcStat)) {
                throw IOException("Symbolic links cannot be copied")
            }
            val name = FsPath.name(src)
            var target = FsPath.child(destDir, name)
            val destFs = repo.fs(destDir)
            val samePlace = FsPath.normalize(src) == FsPath.normalize(target)
            if (FsPath.isWithin(src, destDir) && srcFs === destFs && initialSrcStat?.isDir == true) {
                throw IOException("Can't ${if (move) "move" else "copy"} \"$name\" into itself")
            }
            var replaceExisting = false
            if (destFs.exists(target)) {
                when {
                    samePlace && move -> continue
                    samePlace || conflict == Conflict.KeepBoth -> target = FsPath.child(destDir, uniqueName(destDir, name))
                    conflict == Conflict.Skip -> continue
                    conflict == Conflict.Replace -> replaceExisting = true
                }
            }
            state = state.copy(current = name)
            onProgress(state)
            var done = false
            if (move && repo.fs(src) === destFs) {
                if (replaceExisting) {
                    if (isPlainLocal(target) && isPlainLocal(src) && File(src).isFile && File(target).isFile && !FileInfo.isSymlink(target)) {
                        Files.move(File(src).toPath(), File(target).toPath(), StandardCopyOption.REPLACE_EXISTING)
                        done = true
                    } else if (!usesInPlaceFileReplace(target)) {
                        val backupName = uniqueName(destDir, buildTempSiblingName("wf-old", name))
                        val backupPath = runCatching { destFs.rename(target, backupName) }.getOrNull()
                        if (backupPath != null) {
                            val moved = try {
                                destFs.move(src, target)
                            } catch (t: Throwable) {
                                runCatching { destFs.rename(backupPath, name) }
                                throw t
                            }
                            if (moved) {
                                runCatching { destFs.delete(backupPath) }
                                done = true
                            } else {
                                runCatching { destFs.rename(backupPath, name) }
                            }
                        }
                    }
                } else {
                    done = destFs.move(src, target)
                }
            }
            if (!done) {
                if (replaceExisting) {
                    val srcStat = initialSrcStat ?: srcFs.stat(src) ?: throw IOException("${FsPath.name(src)} no longer exists")
                    if (isSymlinkSource(src, srcStat)) {
                        throw IOException("Symbolic links cannot be copied")
                    }
                    val dstStat = destFs.stat(target)
                    if (usesInPlaceFileReplace(target) && !srcStat.isDir && dstStat?.isDir != true) {
                        state = replaceFileViaLocalStage(src, target, destFs, state, onProgress)
                    } else if (usesInPlaceFileReplace(target)) {
                        // Directory-involved replacement on document-ID backed providers where sibling rename is
                        // unsupported: stage the source file or tree into local cache first so encrypted ZIP / remote
                        // reads complete and verify before touching the destination item.
                        val localTree = File(stagingDir(), "wf-replace-tree-${System.nanoTime()}")
                        try {
                            state = copyTreeToLocalStage(src, localTree, state, onProgress)
                            destFs.delete(target)
                            copyLocalStageTreeToDest(localTree, target, destFs)
                        } finally {
                            FileInfo.deleteTree(localTree)
                        }
                    } else {
                        // Stage into a sibling path preserving extension first so a failed read (wrong ZIP password,
                        // tampered HMAC, I/O error, or cancellation) leaves the existing destination intact.
                        val stagedName = uniqueName(destDir, buildTempSiblingName("wf-stage", name))
                        val stagedTarget = FsPath.child(destDir, stagedName)
                        try {
                            state = copyTree(src, stagedTarget, state, onProgress)
                            commitStagedReplacement(
                                destFs = destFs,
                                destDir = destDir,
                                stagedTarget = stagedTarget,
                                target = target,
                                targetName = name,
                                srcIsDir = srcStat.isDir,
                                targetIsDir = dstStat?.isDir == true,
                            )
                        } catch (t: Throwable) {
                            runCatching { destFs.delete(stagedTarget) }
                            throw t
                        }
                    }
                } else {
                    state = copyTree(src, target, state, onProgress)
                }
                if (move) {
                    if (repo.fs(src).isPrivileged(src) || destFs.isPrivileged(target)) checkCopied(src, target)
                    repo.fs(src).delete(src)
                }
            }
            state = state.copy(doneItems = state.doneItems + if (done) 1 else 0)
            results += Transfer(src, target)
            onProgress(state)
        }
        return results
    }

    /** A local path the app handles itself with `java.io.File`, not through root. */
    private fun isPlainLocal(path: String): Boolean =
        FsPath.isLocal(path) && FileRepository.localTestOverride == null && !repo.fs(path).isPrivileged(path)

    /** Before a root move deletes its source: every item must have arrived whole. Links never do, since they aren't copied. */
    private suspend fun checkCopied(src: String, dst: String) {
        check()
        val from = repo.fs(src).stat(src)
        val to = repo.fs(dst).stat(dst)
        if (from == null || to == null || from.isLink || from.isDir != to.isDir || (!from.isDir && from.size != to.size)) {
            throw RootException(RootError.Incomplete, FsPath.name(src))
        }
        if (from.isDir) for (c in repo.fs(src).list(src)) checkCopied(c.path, FsPath.child(dst, c.name))
    }

    /**
     * True for document-ID / provider-backed destinations (`saf://`, `doc://`, `phone://`, `gdrive://`)
     * where `DocumentsContract.renameDocument` is optional (MTP, Cross-Device, cloud providers) and
     * MIME types are stamped permanently at document-creation time.
     */
    private fun usesInPlaceFileReplace(target: String): Boolean =
        FsPath.isSaf(target) || FsPath.isDoc(target) || FsPath.isPhone(target) || FsPath.isGdrive(target)

    private suspend fun replaceFileViaLocalStage(
        src: String,
        target: String,
        destFs: FileSystem,
        start: Progress,
        onProgress: (Progress) -> Unit,
    ): Progress {
        val srcFs = repo.fs(src)
        val st = srcFs.stat(src)
        if (isSymlinkSource(src, st)) {
            throw IOException("Symbolic links cannot be copied")
        }
        var state = start
        val localTemp = File.createTempFile("wf-replace-", ".tmp", stagingDir())
        try {
            srcFs.openInput(src).use { input ->
                localTemp.outputStream().buffered(256 * 1024).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var lastReport = 0L
                    while (true) {
                        check()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        state = state.copy(doneBytes = state.doneBytes + n)
                        val now = System.nanoTime()
                        if (now - lastReport > 80_000_000L) {
                            onProgress(state)
                            lastReport = now
                        }
                    }
                }
            }
            localTemp.inputStream().buffered(256 * 1024).use { verifiedIn ->
                destFs.openOutput(target).useCommit { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        check()
                        val n = verifiedIn.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            state = state.copy(doneItems = state.doneItems + 1, current = FsPath.name(src))
            onProgress(state)
            return state
        } finally {
            runCatching { localTemp.delete() }
        }
    }

    private suspend fun copyTreeToLocalStage(
        src: String,
        dstFile: File,
        start: Progress,
        onProgress: (Progress) -> Unit,
        depth: Int = 0,
    ): Progress {
        check()
        var state = start
        val sfs = repo.fs(src)
        val st = sfs.stat(src) ?: throw IOException("${FsPath.name(src)} no longer exists")
        if (skipsLink(sfs, st, depth)) return state
        if (isSymlinkSource(src, st)) return state
        if (st.isDir) {
            if (depth >= FsPath.MAX_DEPTH) throw IOException("Folders are nested too deeply")
            dstFile.mkdirs()
            for (c in sfs.list(src)) {
                if (!FsPath.isSafeName(c.name) || c.isLink) continue
                state = copyTreeToLocalStage(c.path, File(dstFile, c.name), state, onProgress, depth + 1)
            }
            return state
        }
        dstFile.parentFile?.mkdirs()
        sfs.openInput(src).use { input ->
            dstFile.outputStream().buffered(256 * 1024).use { output ->
                val buf = ByteArray(256 * 1024)
                var lastReport = 0L
                while (true) {
                    check()
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                    state = state.copy(doneBytes = state.doneBytes + n)
                    val now = System.nanoTime()
                    if (now - lastReport > 80_000_000L) {
                        onProgress(state)
                        lastReport = now
                    }
                }
            }
        }
        state = state.copy(doneItems = state.doneItems + 1, current = st.name)
        onProgress(state)
        return state
    }

    private suspend fun copyLocalStageTreeToDest(localNode: File, dst: String, dfs: FileSystem) {
        check()
        if (localNode.isDirectory) {
            dfs.mkdir(dst)
            for (kid in localNode.listFiles().orEmpty()) {
                copyLocalStageTreeToDest(kid, FsPath.child(dst, kid.name), dfs)
            }
            return
        }
        localNode.inputStream().buffered(256 * 1024).use { inp ->
            dfs.openOutput(dst).useCommit { out ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    check()
                    val n = inp.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
        }
    }

    private fun commitStagedReplacement(
        destFs: FileSystem,
        destDir: String,
        stagedTarget: String,
        target: String,
        targetName: String,
        srcIsDir: Boolean,
        targetIsDir: Boolean,
    ) {
        if (isPlainLocal(target)) {
            val stagedFile = File(stagedTarget)
            val targetFile = File(target)
            if (stagedFile.isFile && targetFile.isFile && !FileInfo.isSymlink(targetFile.path)) {
                Files.move(stagedFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                return
            }
            val backupFile = File(destDir, uniqueName(destDir, buildTempSiblingName("wf-old", targetName)))
            val backedUp = targetFile.renameTo(backupFile)
            if (!backedUp) {
                FileInfo.deleteTree(targetFile)
            }
            if (!stagedFile.renameTo(targetFile)) {
                if (backedUp) backupFile.renameTo(targetFile)
                throw IOException("Couldn't replace $targetName")
            }
            if (backedUp) FileInfo.deleteTree(backupFile)
            return
        }
        // Non-local path-addressed filesystems (SMB, WebDAV, FTP, OneDrive, custom test FileSystems):
        // Never delete `target` before confirming `rename` is supported; swap via a backup name first,
        // or overwrite regular files in place if `rename` is unsupported by the provider.
        val backupName = uniqueName(destDir, buildTempSiblingName("wf-old", targetName))
        val backupPath = try {
            destFs.rename(target, backupName)
        } catch (renameErr: Exception) {
            if (!srcIsDir && !targetIsDir) {
                destFs.openInput(stagedTarget).use { inp ->
                    destFs.openOutput(target).useCommit { out ->
                        inp.copyTo(out, 128 * 1024)
                    }
                }
                runCatching { destFs.delete(stagedTarget) }
                return
            }
            throw IOException("Couldn't replace $targetName: ${renameErr.message}", renameErr)
        }
        try {
            destFs.rename(stagedTarget, targetName)
        } catch (t: Throwable) {
            runCatching { destFs.rename(backupPath, targetName) }
            throw t
        }
        runCatching { destFs.delete(backupPath) }
    }

    /** Copies each source next to itself as "name copy.ext" ("name copy 2.ext", …); returns the created paths. */
    suspend fun duplicate(sources: List<String>, onProgress: (Progress) -> Unit): List<String> {
        val (totalBytes, totalItems) = measure(sources, skipAllLinks = true)
        var state = Progress("Duplicating", 0, totalBytes, 0, totalItems)
        onProgress(state)
        return sources.map { src ->
            val dir = FsPath.parent(src) ?: throw IOException("Can't duplicate ${FsPath.name(src)}")
            val fs = repo.fs(dir)
            val srcFs = repo.fs(src)
            val srcStat = srcFs.stat(src) ?: throw IOException("${FsPath.name(src)} no longer exists")
            skipsLink(srcFs, srcStat, 0)
            if (isSymlinkSource(src, srcStat)) {
                throw IOException("Symbolic links cannot be copied")
            }
            val isDir = srcStat.isDir
            val target = FsPath.child(dir, duplicateName(FsPath.name(src), isDir) { fs.exists(FsPath.child(dir, it)) })
            state = copyTree(src, target, state.copy(current = FsPath.name(src)), onProgress)
            target
        }
    }

    /**
     * Root could read whatever another app points a link at, and the copy may land where that app can read it. So a link
     * inside a copied folder is left out, and one the user picked is an error.
     */
    private fun skipsLink(fs: FileSystem, entry: FileEntry, depth: Int): Boolean {
        if (!entry.isLink || !fs.isPrivileged(entry.path)) return false
        if (depth == 0) throw RootException(RootError.Link, entry.name)
        return true
    }

    private suspend fun copyTree(src: String, dst: String, start: Progress, onProgress: (Progress) -> Unit, depth: Int = 0): Progress {
        check()
        var state = start
        val sfs = repo.fs(src)
        val dfs = repo.fs(dst)
        val st = sfs.stat(src) ?: throw IOException("${FsPath.name(src)} no longer exists")
        if (skipsLink(sfs, st, depth)) return state
        if (isSymlinkSource(src, st)) return state
        if (st.isDir) {
            if (depth >= FsPath.MAX_DEPTH) throw IOException("Folders are nested too deeply")
            dfs.mkdir(dst)
            for (c in sfs.list(src)) {
                // Names come from (possibly hostile) servers: never let them climb out of the destination.
                if (!FsPath.isSafeName(c.name) || c.isLink) continue
                state = copyTree(c.path, FsPath.child(dst, c.name), state, onProgress, depth + 1)
            }
            return state
        }
        sfs.openInput(src).use { input ->
            try {
                dfs.openOutput(dst).useCommit { output ->
                    val buf = ByteArray(256 * 1024)
                    var lastReport = 0L
                    while (true) {
                        check()
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        state = state.copy(doneBytes = state.doneBytes + n)
                        val now = System.nanoTime()
                        if (now - lastReport > 80_000_000L) { onProgress(state); lastReport = now }
                    }
                }
            } catch (t: Throwable) {
                runCatching { dfs.delete(dst) }
                throw t
            }
        }
        state = state.copy(doneItems = state.doneItems + 1, current = st.name)
        onProgress(state)
        return state
    }

    suspend fun deletePermanently(paths: List<String>, onProgress: (Progress) -> Unit) {
        var state = Progress("Deleting", totalItems = paths.size)
        for (p in paths) {
            check()
            state = state.copy(current = FsPath.name(p))
            onProgress(state)
            repo.fs(p).delete(p)
            state = state.copy(doneItems = state.doneItems + 1)
        }
        onProgress(state)
    }

    private fun ensureDir(path: String) {
        val fs = repo.fs(path)
        if (fs.exists(path)) return
        FsPath.parent(path)?.let { if (!FsPath.isVirtual(it) && it != path) ensureDir(it) }
        fs.mkdir(path)
    }

    suspend fun compress(
        sources: List<String>,
        zipPath: String,
        options: ZipCompressOptions = ZipCompressOptions(),
        onProgress: (Progress) -> Unit,
    ): String {
        val (total, items) = measure(sources, excludeHidden = options.excludeHidden, skipAllLinks = true)
        var state = Progress("Compressing", 0, total, 0, items)
        onProgress(state)
        val self = FsPath.normalize(zipPath)
        var lastReport = 0L
        try {
            repo.fs(zipPath).openOutput(zipPath).useCommit { rawZip ->
                ZipWriter(
                    rawOut = rawZip,
                    level = options.level,
                    password = options.effectivePassword,
                ).use { zip ->
                    try {
                        suspend fun add(path: String, entryName: String, depth: Int) {
                            check()
                            // The archive may be created inside a folder being compressed: never read it back into itself.
                            if (FsPath.normalize(path) == self) return
                            val fs = repo.fs(path)
                            val st = fs.stat(path) ?: return
                            // Never follow symbolic links (files or directories, at any depth) when archiving.
                            if (isSymlinkSource(path, st)) return
                            if (options.excludeHidden && isHiddenEntry(path, st)) return
                            if (st.isDir) {
                                if (depth >= FsPath.MAX_DEPTH) throw IOException("Folders are nested too deeply")
                                zip.addDirectory(entryName, st.modified)
                                for (c in fs.list(path)) {
                                    if (!FsPath.isSafeName(c.name)) continue
                                    if (isSymlinkSource(c.path, c)) continue
                                    if (options.excludeHidden && (c.isHidden || c.name.startsWith("."))) continue
                                    add(c.path, "$entryName/${c.name}", depth + 1)
                                }
                            } else {
                                zip.addFile(
                                    name = entryName,
                                    modifiedMs = st.modified,
                                    expectedSize = st.size,
                                    openInput = { fs.openInput(path) },
                                    checkCancel = { check() },
                                    onBytesRead = { n ->
                                        state = state.copy(doneBytes = state.doneBytes + n, current = st.name)
                                        val now = System.nanoTime()
                                        if (now - lastReport > 60_000_000L) {
                                            onProgress(state)
                                            lastReport = now
                                        }
                                    },
                                )
                                state = state.copy(doneItems = state.doneItems + 1, current = st.name)
                                onProgress(state)
                            }
                        }
                        for (s in sources) add(s, FsPath.name(s), 0)
                        zip.finish()
                    } catch (t: Throwable) {
                        (rawZip as? AbortableOutputStream)?.abort()
                        throw t
                    }
                }
            }
        } catch (e: Throwable) {
            runCatching { repo.fs(zipPath).delete(zipPath) }
            throw e
        }
        return zipPath
    }

    /**
     * Stages a remote/SAF archive into [stagingRoot] (under `CacheJanitor`) with a hard cap of
     * [maxBytes] so random-access decryption and password verification can run locally without
     * re-downloading on password retries.
     */
    suspend fun stageRemoteArchive(
        archivePath: String,
        onProgress: (Progress) -> Unit = {},
        maxBytes: Long = MAX_REMOTE_ARCHIVE_BYTES,
    ): File {
        val declared = repo.fs(archivePath).stat(archivePath)?.size ?: 0L
        if (declared > maxBytes) {
            throw IOException("Remote archive exceeds the ${maxBytes shr 20} MB limit for encrypted extraction")
        }
        val destFile = File.createTempFile("wf-extract-", ".zip", stagingDir())
        try {
            var state = Progress("Extracting", 0, declared, current = FsPath.name(archivePath))
            var lastReport = 0L
            repo.fs(archivePath).openInput(archivePath).use { inp ->
                destFile.outputStream().buffered(64 * 1024).use { out ->
                    val buf = ByteArray(128 * 1024)
                    var copied = 0L
                    while (true) {
                        check()
                        val n = inp.read(buf)
                        if (n < 0) break
                        if (n.toLong() > maxBytes - copied) {
                            throw IOException("Remote archive exceeds the ${maxBytes shr 20} MB limit for encrypted extraction")
                        }
                        out.write(buf, 0, n)
                        copied += n
                        val now = System.nanoTime()
                        if (now - lastReport > 80_000_000L) {
                            state = state.copy(doneBytes = if (declared > 0) (copied / 2).coerceAtMost(declared) else copied)
                            onProgress(state)
                            lastReport = now
                        }
                    }
                }
            }
            return destFile
        } catch (t: Throwable) {
            runCatching { destFile.delete() }
            throw t
        }
    }

    /**
     * Extracts [zipPath] into a new folder inside [destDir]; returns that folder. Entries that would escape the
     * folder (zip-slip) or collide on normalized paths abort the extraction, and [limits] stop zip bombs
     * (too many entries / too much output). Password-protected ZIPs use [password] or the in-memory session
     * password cached on [FileRepository.zip], throwing [ZipPasswordRequiredException] if a password is required
     * or incorrect.
     */
    suspend fun extract(
        zipPath: String,
        destDir: String,
        onProgress: (Progress) -> Unit,
        limits: ExtractLimits = ExtractLimits(),
        password: String? = null,
        stagedLocalArchive: File? = null,
        remoteStamp: Long? = null,
        maxRemoteArchiveBytes: Long = MAX_REMOTE_ARCHIVE_BYTES,
    ): String {
        val archiveName = FsPath.name(zipPath)
        val base = when {
            archiveName.endsWith(".tar.gz", ignoreCase = true) -> archiveName.dropLast(7)
            archiveName.endsWith(".tgz", ignoreCase = true) -> archiveName.dropLast(4)
            archiveName.endsWith(".tar", ignoreCase = true) -> archiveName.dropLast(4)
            archiveName.endsWith(".zip", ignoreCase = true) -> archiveName.dropLast(4)
            else -> archiveName.substringBeforeLast('.', archiveName)
        }
        val useLocalStage = FsPath.isLocal(destDir) && FileRepository.localTestOverride == null
        val workDir = if (useLocalStage) {
            FsPath.child(destDir, uniqueName(destDir, ".wf-extract-${System.nanoTime()}"))
        } else {
            FsPath.child(destDir, uniqueName(destDir, base))
        }
        val fs = repo.fs(workDir)
        val archiveStat = if (stagedLocalArchive == null) repo.fs(zipPath).stat(zipPath) else null
        val total = stagedLocalArchive?.length() ?: archiveStat?.size ?: 0L
        val effectiveRemoteStamp = remoteStamp ?: archiveStat?.let { it.modified * 31 + it.size }
        ensureDir(workDir)
        val workCanonical = if (FsPath.isLocal(workDir)) File(workDir).canonicalPath + "/" else null

        fun commitWorkDir(): String {
            if (!useLocalStage) return workDir
            val finalDir = FsPath.child(destDir, uniqueName(destDir, base))
            if (!File(workDir).renameTo(File(finalDir))) {
                throw IOException("Couldn't finalize extracted folder")
            }
            return finalDir
        }

        val isTar = archiveName.endsWith(".tar.gz", ignoreCase = true) ||
            archiveName.endsWith(".tgz", ignoreCase = true) ||
            archiveName.endsWith(".tar", ignoreCase = true)

        if (isTar) {
            try {
                extractTar(zipPath, workDir, workCanonical, total, limits, onProgress)
                return commitWorkDir()
            } catch (t: Throwable) {
                runCatching { fs.delete(workDir) }
                throw t
            }
        }

        // Pre-staged remote archive (reused from ViewModel password verification).
        if (stagedLocalArchive != null && stagedLocalArchive.isFile) {
            try {
                extractZipFile(
                    file = stagedLocalArchive,
                    archivePath = zipPath,
                    outDir = workDir,
                    outCanonical = workCanonical,
                    total = stagedLocalArchive.length(),
                    limits = limits,
                    password = password,
                    remoteStamp = effectiveRemoteStamp,
                    onProgress = onProgress,
                )
                return commitWorkDir()
            } catch (t: Throwable) {
                runCatching { fs.delete(workDir) }
                if (t is ZipPasswordRequiredException && t.wrongPassword) repo.zip.clearPassword(zipPath, t.targetInnerPath)
                throw t
            }
        }

        // Local ZIPs use random-access commons-compress ZipFile so encrypted entries (WinZip AES & ZipCrypto),
        // data descriptors, ZIP64, and mixed UTF-8/CP437 names all work directly without temp copies.
        if (FsPath.isLocal(zipPath) && FileRepository.localTestOverride == null && File(zipPath).isFile) {
            try {
                extractZipFile(
                    file = File(zipPath),
                    archivePath = zipPath,
                    outDir = workDir,
                    outCanonical = workCanonical,
                    total = total,
                    limits = limits,
                    password = password,
                    remoteStamp = null,
                    onProgress = onProgress,
                )
                return commitWorkDir()
            } catch (t: Throwable) {
                runCatching { fs.delete(workDir) }
                if (t is ZipPasswordRequiredException && t.wrongPassword) repo.zip.clearPassword(zipPath, t.targetInnerPath)
                throw t
            }
        }

        val effectivePassword = password ?: repo.zip.passwordFor(zipPath, remoteStamp = effectiveRemoteStamp)

        // Remote/SAF ZIPs with a password stage to a bounded local file under CacheJanitor for random-access decryption.
        if (effectivePassword != null) {
            var tmp: File? = null
            try {
                tmp = stageRemoteArchive(zipPath, onProgress, maxBytes = maxRemoteArchiveBytes)
                extractZipFile(
                    file = tmp,
                    archivePath = zipPath,
                    outDir = workDir,
                    outCanonical = workCanonical,
                    total = tmp.length(),
                    limits = limits,
                    password = password,
                    remoteStamp = effectiveRemoteStamp,
                    onProgress = onProgress,
                )
                return commitWorkDir()
            } catch (t: Throwable) {
                runCatching { fs.delete(workDir) }
                if (t is ZipPasswordRequiredException && t.wrongPassword) repo.zip.clearPassword(zipPath, t.targetInnerPath)
                throw t
            } finally {
                tmp?.let { runCatching { it.delete() } }
            }
        }

        // Unencrypted remote/SAF ZIPs stream directly; if an encrypted entry is encountered, abort cleanly and prompt.
        // Entry names are UTF-8 in modern archives; old ones use CP437, which the UTF-8 decoder rejects with an
        // IllegalArgumentException (or a ZipException wrapping IllegalArgumentException on JDK 24+): start over with
        // CP437 in that case.
        val charsets = listOf(Charsets.UTF_8, java.nio.charset.Charset.forName("IBM437"))
        for ((attempt, cs) in charsets.withIndex()) {
            try {
                extractOnce(zipPath, workDir, workCanonical, cs, total, limits, onProgress)
                return commitWorkDir()
            } catch (t: Throwable) {
                runCatching { fs.delete(workDir) }
                if (t is java.util.zip.ZipException && t.message?.contains("encrypted", ignoreCase = true) == true) {
                    throw ZipPasswordRequiredException(zipPath, wrongPassword = false)
                }
                val isCharsetError = t is IllegalArgumentException ||
                    (t is java.util.zip.ZipException && t.cause is IllegalArgumentException)
                if (isCharsetError) {
                    if (attempt == charsets.lastIndex) throw IOException("Can't read this archive: ${t.message}", t)
                    ensureDir(workDir)
                } else {
                    throw t
                }
            }
        }
        return workDir
    }

    private fun recordNormalizedEntryPath(
        rel: String,
        isDir: Boolean,
        seenFiles: MutableSet<String>,
        seenDirs: MutableSet<String>,
        caseInsensitive: Boolean,
    ) {
        val key = if (caseInsensitive) rel.lowercase(java.util.Locale.ROOT) else rel
        var prefix = key.substringBeforeLast('/', "")
        while (prefix.isNotEmpty()) {
            if (prefix in seenFiles) {
                throw IOException("Duplicate or conflicting entry path in archive: $rel")
            }
            seenDirs += prefix
            prefix = prefix.substringBeforeLast('/', "")
        }
        if (isDir) {
            if (key in seenFiles) {
                throw IOException("Duplicate or conflicting entry path in archive: $rel")
            }
            seenDirs += key
        } else {
            if (key in seenDirs || !seenFiles.add(key)) {
                throw IOException("Duplicate or conflicting entry path in archive: $rel")
            }
        }
    }

    /**
     * Ensures [dirPath] and its ancestors beneath [outDir] exist on a local extraction directory,
     * rejecting case-colliding regular files or symlinks on case-insensitive mounts (FUSE/exFAT/VFAT).
     */
    private fun ensureExtractDir(outDir: String, dirPath: String, relForError: String, localKernelCheck: Boolean) {
        if (localKernelCheck) {
            var cur = dirPath
            while (cur.length > outDir.length && cur.startsWith(outDir)) {
                val f = File(cur)
                if (FileInfo.isSymlink(f.path) || (f.exists() && !f.isDirectory)) {
                    throw IOException("Duplicate or conflicting entry path in archive: $relForError")
                }
                cur = FsPath.parent(cur) ?: break
            }
        }
        ensureDir(dirPath)
    }

    private fun checkLocalExtractFileTarget(target: String, relForError: String, localKernelCheck: Boolean) {
        if (!localKernelCheck) return
        val tf = File(target)
        if (tf.exists() || FileInfo.isSymlink(tf.path)) {
            throw IOException("Duplicate or conflicting entry path in archive: $relForError")
        }
    }

    private suspend fun extractZipFile(
        file: File,
        archivePath: String,
        outDir: String,
        outCanonical: String?,
        total: Long,
        limits: ExtractLimits,
        password: String?,
        remoteStamp: Long?,
        onProgress: (Progress) -> Unit,
    ) {
        val fs = repo.fs(outDir)
        val localKernelCheck = FsPath.isLocal(outDir) && FileRepository.localTestOverride == null
        val foldCase = !localKernelCheck
        var state = Progress("Extracting", 0, total)
        var entries = 0
        var written = 0L
        var lastReport = 0L
        val seenFiles = HashSet<String>()
        val seenDirs = HashSet<String>()
        ZipCrypto.wrapZipIo {
            ZipCrypto.openZipFile(file).use { z ->
                val en = z.entriesInPhysicalOrder
                while (en.hasMoreElements()) {
                    check()
                    val e = en.nextElement()
                    if (++entries > limits.maxEntries) throw IOException("This archive has too many entries (over ${limits.maxEntries})")
                    if (!ZipCrypto.isSafeZipEntry(e)) continue
                    val decoded = ZipCrypto.decodeEntryName(e)
                    // Zip-slip protection: reject entries that would land outside outDir.
                    val rel = FileInfo.safeZipEntryPath(decoded)
                    if (rel == null && decoded.replace('\\', '/').split('/').any { it == ".." }) {
                        throw IOException("Unsafe path in archive: $decoded")
                    }
                    if (rel == null) continue
                    val segs = rel.split('/')
                    val target = FsPath.child(outDir, rel)
                    if (outCanonical != null && !File(target).canonicalPath.startsWith(outCanonical)) {
                        throw IOException("Unsafe path in archive: $decoded")
                    }
                    recordNormalizedEntryPath(rel, e.isDirectory, seenFiles, seenDirs, caseInsensitive = foldCase)
                    if (e.isDirectory) {
                        ensureExtractDir(outDir, target, rel, localKernelCheck)
                    } else {
                        FsPath.parent(target)?.let { ensureExtractDir(outDir, it, rel, localKernelCheck) }
                        checkLocalExtractFileTarget(target, rel, localKernelCheck)
                        val pwLookup = if (password == null) {
                            repo.zip.lookupPassword(archivePath, innerPath = rel, remoteStamp = remoteStamp)
                        } else null
                        val entryPassword = password ?: pwLookup?.password
                        val isFallbackPw = pwLookup?.isArchiveFallback == true
                        try {
                            ZipCrypto.openEntryInputStream(
                                zipFile = z,
                                file = file,
                                entry = e,
                                archivePath = archivePath,
                                password = entryPassword,
                                verifyCrc = true,
                                targetInnerPath = rel,
                            ).use { zin ->
                                fs.openOutput(target).useCommit { out ->
                                    val buf = ByteArray(128 * 1024)
                                    while (true) {
                                        check()
                                        val n = zin.read(buf)
                                        if (n < 0) break
                                        written += n
                                        limits.check(written, total)
                                        out.write(buf, 0, n)
                                        state = state.copy(doneBytes = (state.doneBytes + n / 2).coerceAtMost(total), current = segs.last())
                                        val now = System.nanoTime()
                                        if (now - lastReport > 60_000_000L) {
                                            onProgress(state)
                                            lastReport = now
                                        }
                                    }
                                }
                            }
                        } catch (pwErr: ZipPasswordRequiredException) {
                            throw pwErr.withArchiveFallback(isFallbackPw)
                        }
                        onProgress(state)
                    }
                }
            }
        }
    }

    private suspend fun extractTar(
        archivePath: String, outDir: String, outCanonical: String?, total: Long,
        limits: ExtractLimits, onProgress: (Progress) -> Unit,
    ) {
        val fs = repo.fs(outDir)
        val localKernelCheck = FsPath.isLocal(outDir) && FileRepository.localTestOverride == null
        val foldCase = !localKernelCheck
        var state = Progress("Extracting", 0, total)
        var entries = 0
        var written = 0L
        val seenFiles = HashSet<String>()
        val seenDirs = HashSet<String>()
        val isGz = archivePath.endsWith(".tar.gz", ignoreCase = true) || archivePath.endsWith(".tgz", ignoreCase = true)
        try {
            repo.fs(archivePath).openInput(archivePath).buffered(64 * 1024).use { raw ->
                val inStream: java.io.InputStream = if (isGz) {
                    BoundedInputStream(
                        input = org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream(raw, true),
                        limit = limits.maxTotalBytes,
                        what = FsPath.name(archivePath),
                        archiveSize = total,
                        limits = limits,
                    )
                } else {
                    raw
                }
                org.apache.commons.compress.archivers.tar.TarArchiveInputStream(inStream, "UTF-8").use { tin ->
                    var e = tin.nextEntry
                    while (e != null) {
                        check()
                        if (++entries > limits.maxEntries) throw IOException("This archive has too many entries (over ${limits.maxEntries})")
                        val rel = FileInfo.safeZipEntryPath(e.name)
                        if (rel == null && e.name.replace('\\', '/').split('/').any { it == ".." }) throw IOException("Unsafe path in archive: ${e.name}")
                        if (ZipFileSystem.isSafeTarEntry(e) && rel != null) {
                            val segs = rel.split('/')
                            val target = FsPath.child(outDir, rel)
                            if (outCanonical != null &&
                                !java.io.File(target).canonicalPath.startsWith(outCanonical)
                            ) throw IOException("Unsafe path in archive: ${e.name}")
                            recordNormalizedEntryPath(rel, e.isDirectory, seenFiles, seenDirs, caseInsensitive = foldCase)
                            if (e.isDirectory) ensureExtractDir(outDir, target, rel, localKernelCheck) else {
                                FsPath.parent(target)?.let { ensureExtractDir(outDir, it, rel, localKernelCheck) }
                                checkLocalExtractFileTarget(target, rel, localKernelCheck)
                                fs.openOutput(target).useCommit { out ->
                                    val buf = ByteArray(128 * 1024)
                                    while (true) {
                                        check()
                                        val n = tin.read(buf)
                                        if (n < 0) break
                                        written += n
                                        limits.check(written, total)
                                        out.write(buf, 0, n)
                                        state = state.copy(doneBytes = (state.doneBytes + n / 2).coerceAtMost(total), current = segs.last())
                                        onProgress(state)
                                    }
                                }
                            }
                        }
                        e = tin.nextEntry
                    }
                }
            }
        } catch (e: IOException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Can't read this archive: ${e.message}", e)
        }
    }

    private suspend fun extractOnce(
        zipPath: String, outDir: String, outCanonical: String?, cs: java.nio.charset.Charset, total: Long,
        limits: ExtractLimits, onProgress: (Progress) -> Unit,
    ) {
        val fs = repo.fs(outDir)
        val localKernelCheck = FsPath.isLocal(outDir) && FileRepository.localTestOverride == null
        val foldCase = !localKernelCheck
        var state = Progress("Extracting", 0, total)
        var entries = 0
        var written = 0L
        val seenFiles = HashSet<String>()
        val seenDirs = HashSet<String>()
        run {
            ZipInputStream(repo.fs(zipPath).openInput(zipPath), cs).use { zin ->
                var e = zin.nextEntry
                while (e != null) {
                    check()
                    if (++entries > limits.maxEntries) throw IOException("This archive has too many entries (over ${limits.maxEntries})")
                    // Zip-slip protection: reject entries that would land outside outDir.
                    val rel = FileInfo.safeZipEntryPath(e.name)
                    if (rel == null && e.name.replace('\\', '/').split('/').any { it == ".." }) throw IOException("Unsafe path in archive: ${e.name}")
                    if (rel != null) {
                        val segs = rel.split('/')
                        val target = FsPath.child(outDir, rel)
                        if (outCanonical != null &&
                            !java.io.File(target).canonicalPath.startsWith(outCanonical)
                        ) throw IOException("Unsafe path in archive: ${e.name}")
                        recordNormalizedEntryPath(rel, e.isDirectory, seenFiles, seenDirs, caseInsensitive = foldCase)
                        if (e.isDirectory) ensureExtractDir(outDir, target, rel, localKernelCheck) else {
                            FsPath.parent(target)?.let { ensureExtractDir(outDir, it, rel, localKernelCheck) }
                            checkLocalExtractFileTarget(target, rel, localKernelCheck)
                            fs.openOutput(target).useCommit { out ->
                                val buf = ByteArray(128 * 1024)
                                while (true) {
                                    check()
                                    val n = zin.read(buf)
                                    if (n < 0) break
                                    written += n
                                    limits.check(written, total)
                                    out.write(buf, 0, n)
                                    state = state.copy(doneBytes = (state.doneBytes + n / 2).coerceAtMost(total), current = segs.last())
                                    onProgress(state)
                                }
                            }
                        }
                    }
                    zin.closeEntry()
                    e = zin.nextEntry
                }
            }
        }
    }
}

/**
 * Zip-bomb guards for extraction: at most [maxEntries] entries and [maxTotalBytes] of output, and once more than
 * [ratioFloorBytes] have been written the output may not exceed [maxRatio] × the archive size.
 */
data class ExtractLimits(
    val maxEntries: Int = 100_000,
    val maxTotalBytes: Long = 64L shl 30,
    val maxRatio: Long = 200,
    val ratioFloorBytes: Long = 1L shl 30,
) {
    fun check(written: Long, archiveSize: Long) {
        if (written > maxTotalBytes) throw IOException("This archive expands to more than ${maxTotalBytes shr 20} MB")
        if (written > ratioFloorBytes && archiveSize > 0 && written / archiveSize > maxRatio) {
            throw IOException("This archive looks like a zip bomb (compression ratio over $maxRatio:1)")
        }
    }
}
