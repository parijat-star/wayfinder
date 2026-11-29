// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.ContentResolver
import android.content.Context
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.util.EnumMap
import java.util.Locale
import java.util.PriorityQueue
import kotlinx.coroutines.CancellationException

/**
 * Discovers recently modified local files via a hybrid strategy:
 *  1. [queryMediaStore] performs a fast indexed SQLite lookup against [MediaStore.Files] for instant cold-start results.
 *  2. [scan] performs a pruned single-syscall NIO breadth-first walk so files created via POSIX / Linux VM
 *     (before Android's MediaScanner indexes them) still appear.
 *
 * Both paths exclude `.nomedia` folder trees, hidden paths, root `Android/`, symbolic links, non-regular
 * special files (FIFOs/sockets/devices), private app storage, generated build/dependency directories
 * (`build/`, `node_modules/`, `__pycache__/`, virtualenvs, etc.), and compiler intermediate files.
 */
object RecentFiles {
    private const val MAX_PATH_CHARS = 4096

    internal val EXCLUDED_BUILD_DIRS: Set<String> = setOf(
        "build",
        "node_modules",
        "__pycache__",
        "CMakeFiles",
        "DerivedData",
        "Pods",
    )

    internal val EXCLUDED_ARTIFACT_EXTENSIONS: Set<String> = setOf(
        "class",
        "dex",
        "pyc",
        "pyo",
        "o",
        "obj",
        "d",
        "flat",
        "ap_",
        "idsig",
    )

    internal fun isExcludedBuildDir(name: String, parentDir: File?): Boolean {
        if (name in EXCLUDED_BUILD_DIRS) return true
        if (name == "target" && parentDir != null) {
            val p = parentDir.toPath()
            if (lstatExists(p.resolve("Cargo.toml")) || lstatExists(p.resolve("pom.xml"))) return true
        }
        return false
    }

    internal fun isExcludedArtifactFile(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot >= name.lastIndex) return false
        val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
        return ext in EXCLUDED_ARTIFACT_EXTENSIONS
    }

    private fun lstatExists(path: Path): Boolean =
        runCatching { Files.exists(path, LinkOption.NOFOLLOW_LINKS) }.getOrDefault(false)

    /** True when [path] is an existing regular file and NOT a symbolic link, directory, FIFO, socket, or device node. */
    fun isValidRegularFileNoFollow(path: String): Boolean =
        readRegularFileAttrsNoFollow(path) != null

    private fun readRegularFileAttrsNoFollow(path: String): BasicFileAttributes? =
        runCatching {
            val attrs = Files.readAttributes(Paths.get(path), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (attrs.isRegularFile && !attrs.isSymbolicLink) attrs else null
        }.getOrNull()

    /** O(1) `NOFOLLOW_LINKS` dentry check for `.nomedia` or Python `pyvenv.cfg` markers inside [dir]. */
    private fun hasDirExclusionMarkerFast(dir: File): Boolean {
        val p = runCatching { dir.toPath() }.getOrNull() ?: return false
        return lstatExists(p.resolve(".nomedia")) ||
            lstatExists(p.resolve(".NOMEDIA")) ||
            lstatExists(p.resolve(".NoMedia")) ||
            lstatExists(p.resolve("pyvenv.cfg"))
    }

    /** Checks only the root directory itself (never parent OS/temp directories above the mounted root). */
    private fun isRootExcluded(root: File, skip: (File) -> Boolean, privateDirs: List<String> = emptyList()): Boolean {
        val path = root.path
        if (privateDirs.any { priv -> FsPath.isWithin(priv, path) }) return true
        val canonical = runCatching { root.canonicalPath }.getOrNull()
        if (canonical != null && privateDirs.any { priv -> FsPath.isWithin(priv, canonical) }) return true
        return skip(root) || hasDirExclusionMarkerFast(root)
    }

    private fun privateAppDirs(context: Context): List<String> = buildList {
        context.applicationInfo?.dataDir?.takeIf { it.isNotBlank() }?.let { d ->
            add(d)
            runCatching { File(d).canonicalPath }.getOrNull()?.let { add(it) }
        }
        runCatching { context.createDeviceProtectedStorageContext().dataDir }
            .getOrNull()
            ?.path
            ?.takeIf { it.isNotBlank() }
            ?.let { d ->
                add(d)
                runCatching { File(d).canonicalPath }.getOrNull()?.let { add(it) }
            }
    }.distinct()

    private fun isWithinAny(roots: List<String>, path: String): Boolean =
        roots.any { root -> FsPath.isWithin(root, path) }

    private fun isAncestorExcluded(
        dirPath: String,
        rootPath: String,
        skip: (File) -> Boolean,
        memo: MutableMap<String, Boolean>,
    ): Boolean {
        memo[dirPath]?.let { return it }
        if (dirPath != rootPath && dirPath.contains('/')) {
            val parent = dirPath.substringBeforeLast('/').ifEmpty { "/" }
            if (parent.length >= rootPath.length && isAncestorExcluded(parent, rootPath, skip, memo)) {
                memo[dirPath] = true
                return true
            }
        }
        val dir = File(dirPath)
        val excluded = (dirPath != rootPath && FileInfo.isSymlink(dirPath)) ||
            skip(dir) ||
            hasDirExclusionMarkerFast(dir) ||
            isExcludedBuildDir(dir.name, if (dirPath == rootPath) null else dir.parentFile)
        memo[dirPath] = excluded
        return excluded
    }

    /**
     * Validates an untrusted `_data` path from [MediaStore] against [normalizedRoots], rejecting NUL bytes,
     * relative paths, traversal segments (`.` / `..`), hidden dot segments, root `Android/`, build folders,
     * and compiler intermediate files. Returns `(cleanPath, matchedRoot)` or `null`.
     */
    fun isSafeMediaStorePath(rawPath: String?, normalizedRoots: List<String>): Pair<String, String>? {
        if (rawPath.isNullOrBlank() || !rawPath.startsWith('/') || rawPath.length > MAX_PATH_CHARS || rawPath.contains('\u0000')) {
            return null
        }
        val clean = rawPath.trimEnd('/').ifEmpty { "/" }
        val matchedRoot = normalizedRoots
            .sortedByDescending { it.length }
            .firstOrNull { root ->
                if (root == "/") clean.length > 1 else clean.startsWith("$root/")
            } ?: return null
        val rel = if (matchedRoot == "/") clean.removePrefix("/") else clean.removePrefix("$matchedRoot/")
        if (rel.isEmpty()) return null
        val segs = rel.split('/')
        if (segs.size > FsPath.MAX_DEPTH) return null
        if (segs.any { !FsPath.isSafeName(it) || it.startsWith('.') }) return null
        if (segs.first() == "Android") return null
        for (i in 0 until segs.lastIndex) {
            if (segs[i] in EXCLUDED_BUILD_DIRS) return null
        }
        if (isExcludedArtifactFile(segs.last())) return null
        return clean to matchedRoot
    }

    private fun pushBounded(queue: PriorityQueue<FileEntry>, entry: FileEntry, limit: Int) {
        if (limit <= 0) return
        if (queue.size >= limit && entry.modified <= queue.peek()!!.modified) return
        queue.add(entry)
        if (queue.size > limit) queue.poll()
    }

    private fun newCategoryBuckets(): EnumMap<SearchCategory, PriorityQueue<FileEntry>> =
        EnumMap<SearchCategory, PriorityQueue<FileEntry>>(SearchCategory::class.java).apply {
            for (cat in SearchCategory.entries) {
                put(cat, PriorityQueue(compareBy { it.modified }))
            }
        }

    /**
     * Queries [MediaStore.Files] for files modified at or after [since] under [roots], keeping up to [limit]
     * newest items per [SearchCategory] bucket while enforcing `.nomedia`, hidden, symlink, private-data,
     * and build-folder exclusions.
     */
    fun queryMediaStore(
        context: Context,
        roots: List<String>,
        since: Long,
        limit: Int = 200,
        maxRows: Int = 2_500,
        skip: (File) -> Boolean = { false },
        isActive: () -> Boolean = { true },
        cancellationSignal: CancellationSignal? = null,
    ): List<FileEntry> {
        if (limit <= 0 || maxRows <= 0 || roots.isEmpty() || !isActive()) return emptyList()
        val privateDirs = privateAppDirs(context)
        val normalizedRoots = roots.mapNotNull { r ->
            if (!FsPath.isLocalFile(r) || r.contains('\u0000')) return@mapNotNull null
            val f = File(r)
            if (!f.isDirectory) return@mapNotNull null
            val norm = f.path.trimEnd('/').ifEmpty { "/" }
            if (isRootExcluded(f, skip, privateDirs)) null else norm
        }.distinct()
        if (normalizedRoots.isEmpty()) return emptyList()

        val uri = runCatching { MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL) }.getOrNull() ?: return emptyList()
        val projection = arrayOf(
            MediaStore.Files.FileColumns.DATA,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.MIME_TYPE,
        )
        val sinceSec = (since.coerceAtLeast(0L) / 1000L).toString()
        val queryArgs = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.Files.FileColumns.DATE_MODIFIED} >= ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(sinceSec))
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.Files.FileColumns.DATE_MODIFIED))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            putInt(ContentResolver.QUERY_ARG_LIMIT, maxRows)
        }

        val buckets = newCategoryBuckets()
        val dirExcludedMemo = HashMap<String, Boolean>()
        val seenPaths = HashSet<String>()
        try {
            context.contentResolver.query(uri, projection, queryArgs, cancellationSignal)?.use { c ->
                val dataIdx = c.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                if (dataIdx < 0) return@use
                val sizeIdx = c.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
                val modIdx = c.getColumnIndex(MediaStore.Files.FileColumns.DATE_MODIFIED)
                val mimeIdx = c.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
                var rows = 0
                while (rows < maxRows && isActive() && c.moveToNext()) {
                    rows++
                    val mime = if (mimeIdx >= 0 && !c.isNull(mimeIdx)) c.getString(mimeIdx) else null
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR || mime == "resource/folder") continue
                    val rawPath = if (!c.isNull(dataIdx)) c.getString(dataIdx) else null
                    val (cleanPath, matchedRoot) = isSafeMediaStorePath(rawPath, normalizedRoots) ?: continue
                    if (isWithinAny(privateDirs, cleanPath) || !seenPaths.add(cleanPath)) continue
                    val rawMod = if (modIdx >= 0 && !c.isNull(modIdx)) c.getLong(modIdx) else 0L
                    if (rawMod <= 0L) continue
                    val modMs = if (rawMod > 100_000_000_000L) rawMod else rawMod * 1000L
                    if (modMs < since) continue
                    val parentPath = cleanPath.substringBeforeLast('/').ifEmpty { "/" }
                    if (isAncestorExcluded(parentPath, matchedRoot, skip, dirExcludedMemo)) continue
                    val name = cleanPath.substringAfterLast('/')
                    val size = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx).coerceAtLeast(0L) else 0L
                    val bucket = buckets[SearchCategory.bucketOf(name)]!!
                    pushBounded(bucket, FileEntry(cleanPath, name, false, size = size, modified = modMs), limit)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Provider unavailable or OperationCanceledException on cancellationSignal.cancel().
            if (!isActive()) return emptyList()
        }

        val verified = ArrayList<FileEntry>()
        for (q in buckets.values) {
            for (candidate in q) {
                if (!isActive()) return emptyList()
                val attrs = readRegularFileAttrsNoFollow(candidate.path) ?: continue
                val f = File(candidate.path)
                if (skip(f)) continue
                val canonical = runCatching { f.canonicalPath }.getOrNull()
                if (canonical != null && isWithinAny(privateDirs, canonical)) continue
                val actualMod = attrs.lastModifiedTime().toMillis().takeIf { it > 0L } ?: candidate.modified
                if (actualMod < since) continue
                verified.add(candidate.copy(size = attrs.size().coerceAtLeast(0L), modified = actualMod))
            }
        }
        return verified.sortedByDescending { it.modified }
    }

    /**
     * Merges [primary] (e.g. [MediaStore] results) with [secondary] (filesystem [scan] results), deduplicating
     * by path, preferring [secondary] metadata, and keeping up to [limitPerCategory] items per category bucket.
     */
    fun merge(
        primary: List<FileEntry>,
        secondary: List<FileEntry>,
        limitPerCategory: Int = 200,
    ): List<FileEntry> {
        if (limitPerCategory <= 0 || (primary.isEmpty() && secondary.isEmpty())) return emptyList()
        val byPath = LinkedHashMap<String, FileEntry>(primary.size + secondary.size)
        for (e in primary) byPath[e.path] = e
        for (e in secondary) byPath[e.path] = e
        val buckets = newCategoryBuckets()
        for (e in byPath.values) {
            pushBounded(buckets[SearchCategory.bucketOf(e.name)]!!, e, limitPerCategory)
        }
        return buckets.values.asSequence().flatten().sortedByDescending { it.modified }.toList()
    }

    private data class QueuedDir(val dir: File, val depth: Int)

    /**
     * Returns recently modified regular files at or after [since], newest first.
     *
     * Hidden folders, `.nomedia` folders, `Android/` at a root, build/dependency folders (`build/`,
     * `node_modules/`, `__pycache__/`, virtualenvs, etc.), symbolic links, non-regular files, folders
     * nested deeper than [FsPath.MAX_DEPTH], and anything [skip] rejects are not entered; the walk stops
     * after [maxDirs] folders or when [isActive] turns false.
     *
     * When [perCategory] is `false` (default), returns up to [limit] overall files; when `true`, keeps up to
     * [limit] files per [SearchCategory] bucket so high-volume code, photos, or extensionless files never
     * evict other types.
     */
    fun scan(
        roots: List<String>,
        since: Long,
        limit: Int = 200,
        maxDirs: Int = 20_000,
        perCategory: Boolean = false,
        skip: (File) -> Boolean = { false },
        isActive: () -> Boolean = { true },
    ): List<FileEntry> {
        if (limit <= 0 || maxDirs <= 0 || roots.isEmpty() || !isActive()) return emptyList()
        val globalBest = PriorityQueue<FileEntry>(compareBy { it.modified })
        val categoryBuckets = if (perCategory) newCategoryBuckets() else null
        val queue = ArrayDeque<QueuedDir>()
        val rootSet = HashSet<String>()
        val visitedDirs = HashSet<String>()
        val seenFiles = HashSet<String>()
        for (r in roots) {
            if (!FsPath.isLocalFile(r) || r.contains('\u0000')) continue
            val rf = File(r)
            if (!rf.isDirectory) continue
            if (isRootExcluded(rf, skip)) continue
            if (visitedDirs.add(rf.path)) {
                rootSet.add(rf.path)
                queue.add(QueuedDir(rf, depth = 0))
            }
        }
        var dirs = 0
        while (queue.isNotEmpty() && dirs < maxDirs && isActive()) {
            val (dir, depth) = queue.removeFirst()
            dirs++
            val children = listNonExcludedDirectoryChildren(dir) ?: continue
            val isRootDir = dir.path in rootSet
            for (childPath in children) {
                if (!isActive()) break
                val name = childPath.fileName?.toString() ?: continue
                if (!FsPath.isSafeName(name) || name.startsWith(".")) continue
                val fullPath = childPath.toString()
                if (fullPath.length > MAX_PATH_CHARS) continue
                val attrs = try {
                    Files.readAttributes(childPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: Throwable) {
                    continue
                }
                if (attrs.isSymbolicLink) continue
                if (attrs.isDirectory) {
                    if (depth + 1 >= FsPath.MAX_DEPTH) continue
                    if (isRootDir && name == "Android") continue
                    if (isExcludedBuildDir(name, dir)) continue
                    val childFile = childPath.toFile()
                    if (!skip(childFile) && visitedDirs.add(childFile.path)) {
                        queue.add(QueuedDir(childFile, depth + 1))
                    }
                    continue
                }
                if (!attrs.isRegularFile) continue
                if (isExcludedArtifactFile(name)) continue
                val m = attrs.lastModifiedTime().toMillis()
                if (m <= 0L || m < since) continue
                val targetQueue = if (categoryBuckets != null) {
                    categoryBuckets[SearchCategory.bucketOf(name)]!!
                } else {
                    globalBest
                }
                if (targetQueue.size >= limit && m <= targetQueue.peek()!!.modified) continue
                val childFile = File(fullPath)
                if (skip(childFile) || !seenFiles.add(fullPath)) continue
                targetQueue.add(FileEntry(fullPath, name, false, size = attrs.size().coerceAtLeast(0L), modified = m))
                if (targetQueue.size > limit) targetQueue.poll()
            }
        }
        val collected = if (categoryBuckets != null) {
            categoryBuckets.values.asSequence().flatten().toList()
        } else {
            globalBest.toList()
        }
        return collected.sortedByDescending { it.modified }
    }

    /**
     * Reads all child [Path]s of [dir] in a single directory stream pass, returning `null` immediately
     * if [dir] cannot be read or contains a `.nomedia` or `pyvenv.cfg` marker.
     */
    private fun listNonExcludedDirectoryChildren(dir: File): List<Path>? {
        return try {
            Files.newDirectoryStream(dir.toPath()).use { stream ->
                val out = ArrayList<Path>()
                for (p in stream) {
                    val n = p.fileName?.toString() ?: continue
                    if (n.equals(".nomedia", ignoreCase = true) || n == "pyvenv.cfg") {
                        return null
                    }
                    out.add(p)
                }
                out
            }
        } catch (_: Throwable) {
            val kids = dir.listFiles() ?: return null
            if (kids.any { it.name.equals(".nomedia", ignoreCase = true) || it.name == "pyvenv.cfg" }) null
            else kids.map { it.toPath() }
        }
    }
}
