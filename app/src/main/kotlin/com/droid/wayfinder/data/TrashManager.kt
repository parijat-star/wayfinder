// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.File
import java.io.IOException
import java.util.Locale

data class Trashed(val original: String, val trashed: String)

/**
 * Recycle bin for local files. Each deleted item lives in `<root>/<id>/<name>` with the
 * original location recorded in `<root>/<id>/.origin`.
 *
 * The bin lives on shared storage, so its contents are treated as untrusted: `.origin` must name an absolute
 * local path outside the bin, permanent deletion is confined to the bin, and nothing here follows symbolic links.
 */
class TrashManager(
    private val root: File,
    private val allowedRoots: List<String> = listOfNotNull(root.parentFile?.path),
    private val forbiddenRoots: List<String> = emptyList(),
) {

    fun isInTrash(path: String): Boolean {
        if (path == FsPath.TRASH_ROOT) return true
        val outer = FsPath.zipSplit(path)?.first ?: path
        val resolved = resolveLexicalDotSegments(outer)
        return isWithinIgnoreCase(root.path, resolved) || isTrashSegmentPath(resolved)
    }

    /** True when [trashedPath] is a top-level item `<root>/<slot>/<name>` directly inside a Trash slot. */
    fun isTopLevelItem(trashedPath: String): Boolean = !FsPath.isZip(trashedPath) && slotOf(trashedPath) != null

    /** True when [trashedPath] lies strictly beneath a top-level trashed item (`<root>/<slot>/<dir>/<child>` or inside a trashed archive). */
    fun isNestedItem(trashedPath: String): Boolean {
        if (FsPath.isZip(trashedPath)) return isInTrash(trashedPath)
        if (trashedPath.split('/').any { it == ".." }) return false
        val normRoot = FsPath.normalize(root.path)
        val normPath = FsPath.normalize(trashedPath)
        if (isWithinIgnoreCase(normRoot, normPath)) {
            if (normPath.equals(normRoot, ignoreCase = true)) return false
            val prefixLen = if (normRoot == "/") 1 else normRoot.length
            val relSegments = normPath.substring(prefixLen).trim('/').split('/').filter { it.isNotEmpty() }
            return relSegments.size >= 3 && relSegments.all { FsPath.isSafeName(it) }
        }
        if (isTrashSegmentPath(normPath)) {
            val segs = normPath.split('/').filter { it.isNotEmpty() }
            val trashIdx = segs.indexOfFirst { it.equals(".Wayfinder-Trash", ignoreCase = true) }
            if (trashIdx >= 0) {
                val relSegments = segs.drop(trashIdx + 1)
                return relSegments.size >= 3 && relSegments.all { FsPath.isSafeName(it) }
            }
        }
        return false
    }

    /**
     * Human-friendly `(label, targetPath)` breadcrumbs rooted at [FsPath.TRASH_ROOT] (hiding internal
     * `.Wayfinder-Trash/<slot>` segments), or null when [path] is outside the Trash.
     */
    fun breadcrumbsOf(path: String, trashLabel: String = "Trash"): List<Pair<String, String>>? {
        if (path == FsPath.TRASH_ROOT) return listOf(trashLabel to FsPath.TRASH_ROOT)
        if (path.split('/').any { it == ".." }) return null
        if (!isInTrash(path)) return null
        val normRoot = FsPath.normalize(root.path)
        val normPath = FsPath.normalize(path)
        if (isWithinIgnoreCase(normRoot, normPath)) {
            val prefixLen = if (normRoot == "/") 1 else normRoot.length
            val rel = normPath.substring(prefixLen).trim('/').split('/').filter { it.isNotEmpty() }
            if (rel.size < 2) return listOf(trashLabel to FsPath.TRASH_ROOT)
            val out = mutableListOf(trashLabel to FsPath.TRASH_ROOT)
            var cur = "${normRoot.trimEnd('/')}/${rel[0]}/${rel[1]}"
            out += rel[1].removeSuffix("!") to cur
            for (seg in rel.drop(2)) {
                cur = "$cur/$seg"
                out += seg.removeSuffix("!") to cur
            }
            return out
        }
        val segs = normPath.split('/').filter { it.isNotEmpty() }
        val trashIdx = segs.indexOfFirst { it.equals(".Wayfinder-Trash", ignoreCase = true) }
        if (trashIdx < 0) return null
        val base = "/" + segs.take(trashIdx + 1).joinToString("/")
        val rel = segs.drop(trashIdx + 1)
        if (rel.size < 2) return listOf(trashLabel to FsPath.TRASH_ROOT)
        val out = mutableListOf(trashLabel to FsPath.TRASH_ROOT)
        var cur = "$base/${rel[0]}/${rel[1]}"
        out += rel[1].removeSuffix("!") to cur
        for (seg in rel.drop(2)) {
            cur = "$cur/$seg"
            out += seg.removeSuffix("!") to cur
        }
        return out
    }

    /** The `<root>/<id>` folder holding [trashedPath], or null when it isn't an item directly inside the bin. */
    private fun slotOf(trashedPath: String): File? {
        val f = File(trashedPath)
        val dir = f.parentFile ?: return null
        val parentPath = dir.parentFile?.path ?: return null
        if (!FsPath.normalize(parentPath).equals(FsPath.normalize(root.path), ignoreCase = true)) return null
        val itemName = f.name
        if (itemName.equals(".origin", ignoreCase = true) || !FsPath.isSafeName(dir.name) || !FsPath.isSafeName(itemName)) return null
        return File(root, dir.name)
    }

    /** Creates a fresh, unique slot (two deletions in the same millisecond must not share one). */
    private fun newSlot(i: Int): File {
        val stamp = System.currentTimeMillis()
        var n = 0
        while (true) {
            val d = File(root, if (n == 0) "${stamp}_$i" else "${stamp}_${i}_$n")
            if (d.mkdir()) return d
            if (!root.isDirectory) throw IOException("Couldn't create the Trash folder")
            if (++n > 10_000) throw IOException("Couldn't create a Trash slot")
        }
    }

    fun moveToTrash(paths: List<String>): List<Trashed> {
        if (FileInfo.isSymlink(root.path)) throw IOException("Refusing to move into symbolic link Trash")
        root.mkdirs()
        val out = mutableListOf<Trashed>()
        paths.forEachIndexed { i, p ->
            if (p.contains('\u0000') || p.split('/').any { it == "." || it == ".." }) {
                throw IOException("Invalid path for Trash")
            }
            val src = File(p)
            if (!FsPath.isSafeName(src.name)) throw IOException("Invalid name for Trash")
            val resolvedSrc = resolveLexicalDotSegments(src.path)
            if (isInTrash(resolvedSrc) || isWithinIgnoreCase(resolvedSrc, root.path)) {
                throw IOException("Can't move the Trash into itself")
            }
            if (!src.exists() && !FileInfo.isSymlink(src.path)) throw IOException("${src.name} no longer exists")
            if (src.name.equals(".origin", ignoreCase = true)) {
                throw IOException("Can't move .origin to Trash; delete permanently instead")
            }
            val dir = newSlot(i)
            val dst = File(dir, src.name)
            File(dir, ".origin").writeText(src.path)
            if (!src.renameTo(dst)) {
                if (FileInfo.isSymlink(src.path)) {
                    FileInfo.deleteTree(dir)
                    throw IOException("Can't copy symbolic link ${src.name} across volumes to Trash")
                }
                try {
                    FileInfo.copyTree(src, dst)
                } catch (e: Exception) {
                    FileInfo.deleteTree(dir)
                    throw IOException("Couldn't move ${src.name} to Trash: ${e.message}", e)
                }
                if (!FileInfo.deleteTree(src)) throw IOException("Couldn't delete ${src.name}")
            }
            out += Trashed(src.path, dst.path)
        }
        return out
    }

    fun list(): List<FileEntry> {
        if (FileInfo.isSymlink(root.path)) return emptyList()
        val dirs = root.listFiles { f -> f.isDirectory && !FileInfo.isSymlink(f.path) } ?: return emptyList()
        return dirs.mapNotNull { d ->
            val item = d.listFiles { f -> !f.name.equals(".origin", ignoreCase = true) }?.firstOrNull() ?: return@mapNotNull null
            val origin = readOrigin(d)
            FileEntry(
                path = item.path, name = item.name, isDir = item.isDirectory,
                size = if (item.isDirectory) 0 else item.length(), modified = d.lastModified(),
                isHidden = false, subtitle = origin?.let { File(it).parent }, isLink = FileInfo.isSymlink(item.path),
            )
        }
    }

    /** The recorded original location, or null when missing or not a plausible absolute local path. */
    private fun readOrigin(slot: File): String? {
        val f = File(slot, ".origin")
        if (!f.isFile || FileInfo.isSymlink(f.path) || f.length() > 64 * 1024) return null
        val raw = runCatching { f.readText() }.getOrNull()?.trim() ?: return null
        return validOrigin(raw, root.path, allowedRoots, forbiddenRoots)
    }

    fun originalOf(trashedPath: String): String? {
        if (FileInfo.isSymlink(root.path)) return null
        val inputFile = File(trashedPath)
        val inputRoot = inputFile.parentFile?.parentFile ?: return null
        val canonRoot = runCatching { root.canonicalPath }.getOrNull() ?: return null
        if (FileInfo.isSymlink(inputRoot.path) || runCatching { inputRoot.canonicalPath }.getOrNull() != canonRoot) {
            return null
        }
        val dir = slotOf(trashedPath) ?: return null
        if (FileInfo.isSymlink(dir.path)) return null
        return readOrigin(dir)
    }

    private fun hasSymlinkAncestor(file: File): Boolean {
        var cur: File? = file
        val stopPaths = allowedRoots.map { FsPath.normalize(it).lowercase(Locale.ROOT) }.toSet()
        var steps = 0
        while (cur != null) {
            if (++steps > FsPath.MAX_DEPTH) return true
            if (FileInfo.isSymlink(cur.path)) return true
            if (FsPath.normalize(cur.path).lowercase(Locale.ROOT) in stopPaths) break
            cur = cur.parentFile
        }
        return false
    }

    /** Returns the restored path. */
    fun restore(trashedPath: String): String {
        if (FileInfo.isSymlink(root.path)) throw IOException("Refusing to restore through symbolic link in Trash")
        val inputFile = File(trashedPath)
        val inputRoot = inputFile.parentFile?.parentFile ?: throw IOException("Not an item in the Trash")
        val canonRoot = runCatching { root.canonicalPath }.getOrElse { throw IOException("Trash unavailable", it) }
        if (FileInfo.isSymlink(inputRoot.path) || runCatching { inputRoot.canonicalPath }.getOrNull() != canonRoot) {
            throw IOException("Refusing to restore through symbolic link in Trash")
        }
        val slot = slotOf(trashedPath) ?: throw IOException("Not an item in the Trash")
        if (FileInfo.isSymlink(slot.path)) throw IOException("Refusing to restore through symbolic link in Trash")
        val src = File(slot, inputFile.name)
        if (FileInfo.isSymlink(src.path)) throw IOException("Refusing to restore symbolic link from Trash")
        val origin = originalOf(trashedPath) ?: throw IOException("Unknown original location")
        var dst = File(origin)
        val parent = dst.parentFile ?: throw IOException("Invalid original location")
        if (hasSymlinkAncestor(parent)) throw IOException("Refusing to restore through symbolic link ancestor")
        parent.mkdirs()
        val canonicalParent = runCatching { parent.canonicalPath }.getOrElse { throw IOException("Invalid destination folder", it) }
        val canonicalTrash = runCatching { root.canonicalPath }.getOrDefault(root.path)
        val canonicalAllowed = allowedRoots.map { runCatching { File(it).canonicalPath }.getOrDefault(it) }
        val canonicalForbidden = forbiddenRoots.map { runCatching { File(it).canonicalPath }.getOrDefault(it) }
        if (validOrigin("$canonicalParent/${dst.name}", canonicalTrash, canonicalAllowed, canonicalForbidden) == null) {
            throw IOException("Destination outside allowed storage roots")
        }
        if (dst.exists() || FileInfo.isSymlink(dst.path)) {
            val base = dst.nameWithoutExtension
            val ext = dst.extension.let { if (it.isEmpty()) "" else ".$it" }
            var n = 1
            while (File(dst.parentFile, "$base (restored $n)$ext").let { it.exists() || FileInfo.isSymlink(it.path) }) n++
            dst = File(dst.parentFile, "$base (restored $n)$ext")
        }
        if (!src.renameTo(dst)) {
            try {
                FileInfo.copyTree(src, dst)
            } catch (e: Exception) {
                FileInfo.deleteTree(dst)
                throw IOException("Couldn't restore ${src.name}: ${e.message}", e)
            }
            FileInfo.deleteTree(src)
        }
        FileInfo.deleteTree(slot)
        return dst.path
    }

    /** Deletes an item of the bin for good; paths outside the bin or through symlinks are refused. */
    fun deletePermanently(trashedPath: String) {
        if (FsPath.isZip(trashedPath) || trashedPath.contains('\u0000') ||
            trashedPath.split('/').any { it == "." || it == ".." }
        ) {
            throw IOException("Not an item in the Trash")
        }
        if (FileInfo.isSymlink(root.path)) {
            throw IOException("Refusing to delete through symbolic link in Trash")
        }
        val canonRoot = runCatching { root.canonicalPath }.getOrElse { throw IOException("Trash unavailable", it) }
        val normRoot = FsPath.normalize(root.path)
        val slot = slotOf(trashedPath)
        val target = when {
            slot != null -> {
                val inputRoot = File(trashedPath).parentFile?.parentFile
                    ?: throw IOException("Not an item in the Trash")
                if (FileInfo.isSymlink(inputRoot.path) ||
                    runCatching { inputRoot.canonicalPath }.getOrNull() != canonRoot
                ) {
                    throw IOException("Refusing to delete through symbolic link in Trash")
                }
                if (FileInfo.isSymlink(slot.path)) {
                    throw IOException("Refusing to delete through symbolic link in Trash")
                }
                slot
            }
            // Something inside a trashed folder (browsed into from the Trash view).
            isNestedItem(trashedPath) && isWithinIgnoreCase(normRoot, FsPath.normalize(trashedPath)) -> {
                val f = File(trashedPath)
                var cur: File? = f.parentFile
                var reachedRoot = false
                var steps = 0
                while (cur != null) {
                    if (++steps > FsPath.MAX_DEPTH) {
                        throw IOException("Refusing to delete through symbolic link in Trash")
                    }
                    if (FileInfo.isSymlink(cur.path)) {
                        throw IOException("Refusing to delete through symbolic link in Trash")
                    }
                    if (FsPath.normalize(cur.path).equals(normRoot, ignoreCase = true)) {
                        if (runCatching { cur.canonicalPath }.getOrNull() != canonRoot) {
                            throw IOException("Refusing to delete through symbolic link in Trash")
                        }
                        reachedRoot = true
                        break
                    }
                    cur = cur.parentFile
                }
                if (!reachedRoot) throw IOException("Not an item in the Trash")
                val parentFile = f.parentFile ?: throw IOException("Not an item in the Trash")
                val canonParent = runCatching { parentFile.canonicalPath }
                    .getOrElse { throw IOException("Refusing to delete outside Trash", it) }
                if (!FsPath.isWithin(canonRoot, canonParent) || canonParent == canonRoot) {
                    throw IOException("Refusing to delete outside Trash")
                }
                val prefixLen = if (normRoot == "/") 1 else normRoot.length
                val relSegments = FsPath.normalize(trashedPath).substring(prefixLen).trim('/').split('/').filter { it.isNotEmpty() }
                if (relSegments.size < 3 || !relSegments.all { FsPath.isSafeName(it) }) {
                    throw IOException("Not an item in the Trash")
                }
                var anchored = root
                for (seg in relSegments) {
                    anchored = File(anchored, seg)
                }
                val anchoredParent = anchored.parentFile ?: throw IOException("Not an item in the Trash")
                if (runCatching { anchoredParent.canonicalPath }.getOrNull() != canonParent) {
                    throw IOException("Refusing to delete through symbolic link in Trash")
                }
                anchored
            }
            else -> throw IOException("Not an item in the Trash")
        }
        if (!FileInfo.deleteTree(target)) throw IOException("Couldn't delete ${File(trashedPath).name}")
    }

    fun empty() {
        if (FileInfo.isSymlink(root.path)) throw IOException("Refusing to empty symbolic link Trash")
        // Removes links found in the bin, never what they point to.
        if (!FileInfo.deleteTree(root)) throw IOException("Couldn't empty Trash")
    }

    companion object {
        private val FORBIDDEN_SYSTEM_ROOTS = listOf(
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

        /** Collapses `.` and `..` segments lexically on `/`-separated paths without following symlinks. */
        internal fun resolveLexicalDotSegments(path: String): String {
            if (path.isEmpty()) return ""
            val isAbsolute = path.startsWith("/")
            val stack = ArrayDeque<String>()
            for (seg in path.split('/')) {
                when {
                    seg.isEmpty() || seg == "." -> Unit
                    seg == ".." -> {
                        if (stack.isNotEmpty() && stack.last() != "..") {
                            stack.removeLast()
                        } else if (!isAbsolute) {
                            stack.addLast("..")
                        }
                    }
                    else -> stack.addLast(seg)
                }
            }
            return if (isAbsolute) "/" + stack.joinToString("/") else stack.joinToString("/")
        }

        internal fun isWithinIgnoreCase(root: String, path: String): Boolean {
            if (root.isBlank() || path.isBlank()) return false
            if (root.equals(path, ignoreCase = true)) return true
            val a = FsPath.normalize(root)
            val n = FsPath.normalize(path)
            if (a.equals(n, ignoreCase = true)) return true
            if (a.endsWith("://")) return n.startsWith(a, ignoreCase = true)
            val aTrim = a.trimEnd('/')
            return aTrim.isEmpty() || n.startsWith("$aTrim/", ignoreCase = true)
        }

        internal fun isTrashSegmentPath(path: String): Boolean {
            if (path == FsPath.TRASH_ROOT) return true
            val outer = FsPath.zipSplit(path)?.first ?: path
            val resolved = resolveLexicalDotSegments(outer)
            return outer.split('/').any { it.equals(".Wayfinder-Trash", ignoreCase = true) } ||
                resolved.split('/').any { it.equals(".Wayfinder-Trash", ignoreCase = true) }
        }

        /**
         * Validates a `.origin` record: a single-line absolute, normalised local path (no `.`/`..` segments, no NUL)
         * that is not inside [trashRoot], not inside app-private or system directories, and (when [allowedRoots] is
         * non-empty) strictly within one of [allowedRoots]. Returns null when it doesn't qualify.
         */
        fun validOrigin(
            raw: String,
            trashRoot: String,
            allowedRoots: List<String> = emptyList(),
            forbiddenRoots: List<String> = emptyList(),
        ): String? {
            if (raw.isEmpty() || raw.length > 4096 || !raw.startsWith("/")) return null
            if (raw.any { it == '\u0000' || it == '\n' || it == '\r' }) return null
            val segs = raw.split('/').filter { it.isNotEmpty() }
            if (segs.isEmpty() || segs.any { it == "." || it == ".." }) return null
            val p = "/" + segs.joinToString("/")
            if (FsPath.isZip(p) || isWithinIgnoreCase(trashRoot, p) || isTrashSegmentPath(p)) return null
            if (DirectoryIndex.hasRestrictedAndroidAppSegment(p)) return null
            if (FORBIDDEN_SYSTEM_ROOTS.any { isWithinIgnoreCase(it, p) && !isWithinIgnoreCase(it, trashRoot) }) return null
            if (forbiddenRoots.any { isWithinIgnoreCase(it, p) }) return null
            if (allowedRoots.isNotEmpty() && allowedRoots.none { isWithinIgnoreCase(it, p) && !FsPath.normalize(it).equals(p, ignoreCase = true) }) return null
            return p
        }
    }
}
