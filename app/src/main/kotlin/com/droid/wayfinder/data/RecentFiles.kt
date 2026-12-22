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
import java.nio.file.attribute.PosixFilePermission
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

    internal val FORBIDDEN_SYSTEM_PREFIXES: List<String> = listOf(
        "/data/data",
        "/data/user",
        "/data/user_de",
        "/data/system",
        "/data/misc",
        "/proc",
        "/sys",
        "/dev",
        "/system",
        "/vendor",
        "/apex",
        "/etc",
    )

    private inline fun <T> tryOrNull(block: () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    internal fun isExcludedBuildDir(name: String, parentDir: File?): Boolean {
        if (name in EXCLUDED_BUILD_DIRS) return true
        if (name == "target" && parentDir != null) {
            val p = tryOrNull { parentDir.toPath() } ?: return false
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
        tryOrNull { Files.exists(path, LinkOption.NOFOLLOW_LINKS) } ?: false

    /** True when [path] is an existing regular file and NOT a symbolic link, directory, FIFO, socket, or device node. */
    fun isValidRegularFileNoFollow(path: String): Boolean =
        readRegularFileAttrsNoFollow(path) != null

    private fun readRegularFileAttrsNoFollow(path: String): BasicFileAttributes? =
        tryOrNull {
            val attrs = Files.readAttributes(Paths.get(path), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (attrs.isRegularFile && !attrs.isSymbolicLink) attrs else null
        }

    private fun posixModeNoFollow(path: String, nioPath: Path): Int {
        val osMode = FileInfo.mode(path)
        if (osMode != 0) return osMode
        val perms = tryOrNull { Files.getPosixFilePermissions(nioPath, LinkOption.NOFOLLOW_LINKS) } ?: return 0
        var bits = 0x8000 // S_IFREG
        if (PosixFilePermission.OWNER_READ in perms) bits = bits or 0x100
        if (PosixFilePermission.OWNER_WRITE in perms) bits = bits or 0x080
        if (PosixFilePermission.OWNER_EXECUTE in perms) bits = bits or 0x040
        if (PosixFilePermission.GROUP_READ in perms) bits = bits or 0x020
        if (PosixFilePermission.GROUP_WRITE in perms) bits = bits or 0x010
        if (PosixFilePermission.GROUP_EXECUTE in perms) bits = bits or 0x008
        if (PosixFilePermission.OTHERS_READ in perms) bits = bits or 0x004
        if (PosixFilePermission.OTHERS_WRITE in perms) bits = bits or 0x002
        if (PosixFilePermission.OTHERS_EXECUTE in perms) bits = bits or 0x001
        return bits
    }

    /** O(1) `NOFOLLOW_LINKS` dentry check for `.nomedia` or Python `pyvenv.cfg` markers inside [dir]. */
    private fun hasDirExclusionMarkerFast(dir: File): Boolean {
        val p = tryOrNull { dir.toPath() } ?: return false
        return lstatExists(p.resolve(".nomedia")) ||
            lstatExists(p.resolve(".NOMEDIA")) ||
            lstatExists(p.resolve(".NoMedia")) ||
            lstatExists(p.resolve("pyvenv.cfg"))
    }

    private fun isForbiddenOrPrivate(path: String, privateDirs: List<String>): Boolean {
        if (path == "/") return true
        if (FORBIDDEN_SYSTEM_PREFIXES.any { FsPath.isWithin(it, path) }) return true
        if (privateDirs.any { FsPath.isWithin(it, path) }) return true
        return false
    }

    /** Checks only the root directory itself (never parent OS/temp directories above the mounted root). */
    private fun isRootExcluded(root: File, skip: (File) -> Boolean, privateDirs: List<String> = emptyList()): Boolean {
        val path = root.path
        if (isForbiddenOrPrivate(path, privateDirs)) return true
        val canonical = tryOrNull { root.canonicalPath }
        if (canonical != null && isForbiddenOrPrivate(canonical, privateDirs)) return true
        return skip(root) || hasDirExclusionMarkerFast(root)
    }

    private fun validateLocalRootDir(rawRoot: String, skip: (File) -> Boolean, privateDirs: List<String>): File? {
        if (!FsPath.isLocalFile(rawRoot) || rawRoot.contains('\u0000')) return null
        val norm = File(rawRoot).path.trimEnd('/').ifEmpty { "/" }
        if (norm == "/") return null
        val rf = File(norm)
        val nioPath = tryOrNull { rf.toPath() } ?: return null
        val isRealDir = tryOrNull {
            Files.isDirectory(nioPath, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(nioPath)
        } ?: false
        if (!isRealDir) return null
        if (isRootExcluded(rf, skip, privateDirs)) return null
        return rf
    }

    internal fun privateAppDirs(context: Context): List<String> = buildList {
        context.applicationInfo?.dataDir?.takeIf { it.isNotBlank() }?.let { d ->
            add(d)
            tryOrNull { File(d).canonicalPath }?.let { add(it) }
        }
        tryOrNull { context.createDeviceProtectedStorageContext().dataDir }
            ?.path
            ?.takeIf { it.isNotBlank() }
            ?.let { d ->
                add(d)
                tryOrNull { File(d).canonicalPath }?.let { add(it) }
            }
    }.distinct()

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
     * relative paths, traversal segments (`.` / `..`), hidden dot segments, system prefixes, case-insensitive
     * root `Android/`, build folders, and compiler intermediate files. Returns `(cleanPath, matchedRoot)` or `null`.
     */
    fun isSafeMediaStorePath(rawPath: String?, normalizedRoots: List<String>): Pair<String, String>? {
        if (rawPath.isNullOrBlank() || !rawPath.startsWith('/') || rawPath.length > MAX_PATH_CHARS || rawPath.contains('\u0000')) {
            return null
        }
        val clean = rawPath.trimEnd('/').ifEmpty { "/" }
        if (FORBIDDEN_SYSTEM_PREFIXES.any { FsPath.isWithin(it, clean) }) return null
        val matchedRoot = normalizedRoots
            .sortedByDescending { it.length }
            .firstOrNull { root ->
                if (root == "/") false else clean.startsWith("$root/")
            } ?: return null
        val rel = clean.removePrefix("$matchedRoot/")
        if (rel.isEmpty()) return null
        val segs = rel.split('/')
        if (segs.size > FsPath.MAX_DEPTH) return null
        if (segs.any { !FsPath.isSafeName(it) || it.startsWith('.') }) return null
        if (segs.first().equals("Android", ignoreCase = true)) return null
        for (i in 0 until segs.lastIndex) {
            if (segs[i] in EXCLUDED_BUILD_DIRS) return null
        }
        if (isExcludedArtifactFile(segs.last())) return null
        return clean to matchedRoot
    }

    internal fun buildMediaStoreSelection(sinceSec: String, normalizedRoots: List<String>): Pair<String, Array<String>> {
        val clauses = ArrayList<String>(8)
        val args = ArrayList<String>(9)
        clauses += "${MediaStore.Files.FileColumns.DATE_MODIFIED} >= ?"
        args += sinceSec
        clauses += "(${MediaStore.Files.FileColumns.MIME_TYPE} IS NULL OR " +
            "(${MediaStore.Files.FileColumns.MIME_TYPE} != ? AND ${MediaStore.Files.FileColumns.MIME_TYPE} != ?))"
        args += DocumentsContract.Document.MIME_TYPE_DIR
        args += "resource/folder"
        val subtreePatterns = listOf(
            "/Android/" to "%/Android/%",
            "/node_modules/" to "%/node_modules/%",
            "/build/" to "%/build/%",
            "/CMakeFiles/" to "%/CMakeFiles/%",
            "/DerivedData/" to "%/DerivedData/%",
            "/." to "%/.%",
        )
        for ((core, likePattern) in subtreePatterns) {
            if (normalizedRoots.none { it.contains(core, ignoreCase = true) }) {
                clauses += "${MediaStore.Files.FileColumns.DATA} NOT LIKE ?"
                args += likePattern
            }
        }
        return clauses.joinToString(" AND ") to args.toTypedArray()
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
        fun keepGoing(): Boolean = isActive() && cancellationSignal?.isCanceled != true
        if (limit <= 0 || maxRows <= 0 || roots.isEmpty() || !keepGoing()) return emptyList()
        val privateDirs = privateAppDirs(context)
        val normalizedRoots = roots.mapNotNull { r ->
            validateLocalRootDir(r, skip, privateDirs)?.path
        }.distinct()
        if (normalizedRoots.isEmpty()) return emptyList()

        val uri = tryOrNull { MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL) } ?: return emptyList()
        val projection = arrayOf(
            MediaStore.Files.FileColumns.DATA,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.MIME_TYPE,
        )
        val sinceSec = (since.coerceAtLeast(0L) / 1000L).toString()
        val (sqlSelection, sqlArgs) = buildMediaStoreSelection(sinceSec, normalizedRoots)
        val queryArgs = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, sqlSelection)
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, sqlArgs)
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
                while (rows < maxRows && keepGoing() && c.moveToNext()) {
                    rows++
                    val mime = if (mimeIdx >= 0 && !c.isNull(mimeIdx)) c.getString(mimeIdx) else null
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR || mime == "resource/folder") continue
                    val rawPath = if (!c.isNull(dataIdx)) c.getString(dataIdx) else null
                    val (cleanPath, matchedRoot) = isSafeMediaStorePath(rawPath, normalizedRoots) ?: continue
                    if (isForbiddenOrPrivate(cleanPath, privateDirs) || !seenPaths.add(cleanPath)) continue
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
        } catch (_: Exception) {
            // Provider unavailable or OperationCanceledException on cancellationSignal.cancel().
            if (!keepGoing()) return emptyList()
        }

        val verified = ArrayList<FileEntry>()
        for (q in buckets.values) {
            for (candidate in q) {
                if (!keepGoing()) return emptyList()
                val nioPath = tryOrNull { Paths.get(candidate.path) } ?: continue
                val attrs = tryOrNull {
                    val a = Files.readAttributes(nioPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    if (a.isRegularFile && !a.isSymbolicLink) a else null
                } ?: continue
                val f = File(candidate.path)
                if (skip(f)) continue
                val canonical = tryOrNull { f.canonicalPath }
                if (canonical != null && isForbiddenOrPrivate(canonical, privateDirs)) continue
                val actualMod = attrs.lastModifiedTime().toMillis().takeIf { it > 0L } ?: candidate.modified
                if (actualMod < since) continue
                verified.add(
                    candidate.copy(
                        size = attrs.size().coerceAtLeast(0L),
                        modified = actualMod,
                        mode = posixModeNoFollow(candidate.path, nioPath),
                    ),
                )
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
        privateDirs: List<String> = emptyList(),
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
            val rf = validateLocalRootDir(r, skip, privateDirs) ?: continue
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
                if (fullPath.length > MAX_PATH_CHARS || isForbiddenOrPrivate(fullPath, privateDirs)) continue
                val attrs = try {
                    Files.readAttributes(childPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: Exception) {
                    continue
                }
                if (attrs.isSymbolicLink) continue
                if (attrs.isDirectory) {
                    if (depth + 1 >= FsPath.MAX_DEPTH) continue
                    if (isRootDir && name.equals("Android", ignoreCase = true)) continue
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
                val canonical = tryOrNull { childFile.canonicalPath }
                if (canonical != null && isForbiddenOrPrivate(canonical, privateDirs)) continue
                targetQueue.add(
                    FileEntry(
                        path = fullPath,
                        name = name,
                        isDir = false,
                        size = attrs.size().coerceAtLeast(0L),
                        modified = m,
                        mode = posixModeNoFollow(fullPath, childPath),
                    ),
                )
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

    private data class SingleDirCandidate(
        val cleanPath: String,
        val name: String,
        val nioPath: Path,
        val size: Long,
        val modified: Long,
    )

    /**
     * Non-recursive, single-directory fast scan used by live folder auto-refresh to pick up newly written
     * local files (e.g. screenshots or downloads in a specific changed folder) without walking the entire
     * storage tree. Streams directory entries into per-directory, per-category bounded top-K priority queues
     * so `canonicalPath` (with canonical root confinement) and `posixModeNoFollow` only run on surviving
     * top-K entries, while enforcing the same `.nomedia`, hidden, symlink, build-dir, and private-path
     * exclusions as [scan] and [queryMediaStore].
     */
    fun scanSingleDirectories(
        dirs: Collection<String>,
        roots: List<String>,
        since: Long,
        limit: Int = 200,
        maxEntriesPerDir: Int = 10_000,
        privateDirs: List<String> = emptyList(),
        skip: (File) -> Boolean = { false },
        isActive: () -> Boolean = { true },
    ): List<FileEntry> {
        if (limit <= 0 || maxEntriesPerDir <= 0 || dirs.isEmpty() || roots.isEmpty() || !isActive()) return emptyList()
        val normalizedRoots = roots.mapNotNull { r ->
            validateLocalRootDir(r, skip, privateDirs)?.path
        }.distinct()
        if (normalizedRoots.isEmpty()) return emptyList()

        val canonicalPrivateDirs = buildList {
            for (p in privateDirs) {
                if (p.none { it < ' ' || it == '\u007f' }) {
                    val np = LiveFolderWatchPlanner.normalizeLocalSlashes(p)
                    add(np)
                    tryOrNull { File(np).canonicalPath }?.let { add(LiveFolderWatchPlanner.normalizeLocalSlashes(it)) }
                }
            }
        }.distinct()
        val canonicalRoots = normalizedRoots.mapNotNull { r ->
            tryOrNull { LiveFolderWatchPlanner.normalizeLocalSlashes(File(r).canonicalPath) }?.takeIf { it != "/" }
        }.distinct()
        if (canonicalRoots.isEmpty()) return emptyList()

        val buckets = newCategoryBuckets()
        val dirExcludedMemo = HashMap<String, Boolean>()
        val seen = HashSet<String>()
        val candidateOrder = compareBy<SingleDirCandidate> { it.modified }

        for (rawDir in dirs) {
            if (!isActive()) break
            if (!FsPath.isLocalFile(rawDir) || rawDir.any { it < ' ' || it == '\u007f' }) continue
            val cleanDir = LiveFolderWatchPlanner.normalizeLocalSlashes(rawDir)
            if (isForbiddenOrPrivate(cleanDir, canonicalPrivateDirs) || FileInfo.isSymlink(cleanDir)) continue
            val matchedRoot = normalizedRoots
                .sortedByDescending { it.length }
                .firstOrNull { root -> root != "/" && FsPath.isWithin(root, cleanDir) }
                ?: continue
            if (isAncestorExcluded(cleanDir, matchedRoot, skip, dirExcludedMemo)) continue
            val dirFile = File(cleanDir)
            val canonicalDir = tryOrNull { LiveFolderWatchPlanner.normalizeLocalSlashes(dirFile.canonicalPath) } ?: continue
            if (isForbiddenOrPrivate(canonicalDir, canonicalPrivateDirs)) continue
            if (canonicalRoots.none { FsPath.isWithin(it, canonicalDir) }) continue
            if (hasDirExclusionMarkerFast(dirFile)) continue

            val dirBuckets = EnumMap<SearchCategory, PriorityQueue<SingleDirCandidate>>(SearchCategory::class.java)
            val dirSeen = HashSet<String>()
            var excludedMidStream = false
            try {
                Files.newDirectoryStream(dirFile.toPath()).use { stream ->
                    var inspected = 0
                    for (childPath in stream) {
                        if (!isActive() || inspected >= maxEntriesPerDir) break
                        inspected++
                        val childName = childPath.fileName?.toString() ?: continue
                        if (childName.equals(".nomedia", ignoreCase = true) || childName == "pyvenv.cfg") {
                            excludedMidStream = true
                            break
                        }
                        val fullPath = childPath.toString()
                        val (cleanPath, _) = isSafeMediaStorePath(fullPath, normalizedRoots) ?: continue
                        if (cleanPath in seen || isForbiddenOrPrivate(cleanPath, canonicalPrivateDirs)) continue
                        val attrs = try {
                            Files.readAttributes(childPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                        } catch (_: Exception) {
                            continue
                        }
                        if (!attrs.isRegularFile || attrs.isSymbolicLink) continue
                        val m = attrs.lastModifiedTime().toMillis()
                        if (m <= 0L || m < since) continue
                        val name = cleanPath.substringAfterLast('/')
                        val cat = SearchCategory.bucketOf(name)
                        val globalBucket = buckets[cat]!!
                        if (globalBucket.size >= limit && m <= globalBucket.peek()!!.modified) continue
                        val dirBucket = dirBuckets.getOrPut(cat) { PriorityQueue(minOf(limit, 32) + 1, candidateOrder) }
                        if (dirBucket.size >= limit && m <= dirBucket.peek()!!.modified) continue
                        val f = File(cleanPath)
                        if (skip(f) || !dirSeen.add(cleanPath)) continue
                        dirBucket.add(
                            SingleDirCandidate(
                                cleanPath = cleanPath,
                                name = name,
                                nioPath = childPath,
                                size = attrs.size().coerceAtLeast(0L),
                                modified = m,
                            ),
                        )
                        if (dirBucket.size > limit) dirBucket.poll()
                    }
                }
            } catch (_: Exception) {
                continue
            }

            if (!excludedMidStream) {
                for ((cat, dirBucket) in dirBuckets) {
                    val globalBucket = buckets[cat]!!
                    for (cand in dirBucket) {
                        if (!isActive()) break
                        if (globalBucket.size >= limit && cand.modified <= globalBucket.peek()!!.modified) continue
                        val canonical = tryOrNull {
                            LiveFolderWatchPlanner.normalizeLocalSlashes(File(cand.cleanPath).canonicalPath)
                        } ?: continue
                        if (isForbiddenOrPrivate(canonical, canonicalPrivateDirs)) continue
                        if (canonicalRoots.none { FsPath.isWithin(it, canonical) }) continue
                        if (seen.add(cand.cleanPath)) {
                            pushBounded(
                                globalBucket,
                                FileEntry(
                                    path = cand.cleanPath,
                                    name = cand.name,
                                    isDir = false,
                                    size = cand.size,
                                    modified = cand.modified,
                                    mode = posixModeNoFollow(cand.cleanPath, cand.nioPath),
                                ),
                                limit,
                            )
                        }
                    }
                }
            }
        }
        return buckets.values.asSequence().flatten().sortedByDescending { it.modified }.toList()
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
        } catch (_: Exception) {
            val kids = dir.listFiles() ?: return null
            if (kids.any { it.name.equals(".nomedia", ignoreCase = true) || it.name == "pyvenv.cfg" }) null
            else kids.map { it.toPath() }
        }
    }
}
