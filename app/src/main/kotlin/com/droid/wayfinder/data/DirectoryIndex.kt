// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.text.Normalizer
import java.util.Locale

/** Origin of an [IndexedDirectory], ordered with higher [rankBoost] for higher-signal user locations. */
enum class DirectorySource(val rankBoost: Int) {
    PINNED(250),
    RECENT(200),
    ROOT(180),
    VIRTUAL(180),
    STANDARD(160),
    VISITED(100),
    INDEXED(0),
}

/** Lightweight record for one known directory in [DirectoryIndex]. */
data class IndexedDirectory(
    val path: String,
    val name: String,
    val isHidden: Boolean = false,
    val depth: Int = 0,
    val source: DirectorySource = DirectorySource.INDEXED,
) {
    internal val foldedName: String = foldDirectorySearch(name)
}

/** Ranked autocomplete candidate for the toolbar address bar. */
data class AddressSuggestion(
    val path: String,
    val name: String,
    val displayPath: String,
    val completionText: String,
    val source: DirectorySource,
)

/**
 * Strips Unicode BiDi override/embedding/isolate/mark characters and C0/C1/line-separator control
 * characters from untrusted folder names or paths before rendering or inline-completing them.
 */
internal fun sanitizeAddressDisplay(raw: String): String {
    if (raw.none(::isUnsafeDisplayChar)) return raw
    return buildString(raw.length) {
        for (c in raw) {
            if (!isUnsafeDisplayChar(c)) append(c)
        }
    }
}

private fun isBidiControlChar(c: Char): Boolean =
    c == '\u061c' ||
        c == '\u200e' ||
        c == '\u200f' ||
        c in '\u202a'..'\u202e' ||
        c in '\u2066'..'\u2069'

private fun isUnsafeDisplayChar(c: Char): Boolean =
    c < ' ' ||
        c in '\u007f'..'\u009f' ||
        c == '\u2028' ||
        c == '\u2029' ||
        isBidiControlChar(c)

private val COMBINING_MARKS_REGEX = Regex("\\p{M}+")

/**
 * Locale-invariant (`Locale.ROOT`) accent- and case-folding for directory search.
 * Uses a zero-regex ASCII fast path and folds Turkish `İ`/`ı` consistently to `i`.
 */
internal fun foldDirectorySearch(s: String): String {
    var allAscii = true
    var hasUpperAscii = false
    for (i in 0 until s.length) {
        val c = s[i]
        if (c >= '\u0080') {
            allAscii = false
            break
        }
        if (c in 'A'..'Z') hasUpperAscii = true
    }
    if (allAscii) {
        if (!hasUpperAscii) return s
        val chars = CharArray(s.length) { idx ->
            val c = s[idx]
            if (c in 'A'..'Z') (c.code + 32).toChar() else c
        }
        return String(chars)
    }
    val decomposed = Normalizer.normalize(s, Normalizer.Form.NFD)
    val stripped = COMBINING_MARKS_REGEX.replace(decomposed, "")
    val lowered = stripped.lowercase(Locale.ROOT)
    return if (lowered.indexOf('\u0131') >= 0) lowered.replace('\u0131', 'i') else lowered
}

/**
 * Computes the Chrome-omnibox-style inline completion suffix to render after [typedInput] in the address bar,
 * or null when [typedInput] is empty, misaligned by whitespace/control chars, or already matches [suggestion].
 */
fun computeAddressInlineHint(typedInput: String, suggestion: AddressSuggestion): String? {
    if (typedInput.isEmpty() || typedInput.first().isWhitespace()) return null
    if (typedInput.any(::isUnsafeDisplayChar)) return null

    val normalizedTyped = typedInput.replace('\\', '/')
    if (normalizedTyped.equals(suggestion.completionText, ignoreCase = true) ||
        normalizedTyped.equals(suggestion.displayPath, ignoreCase = true)
    ) {
        return null
    }
    if (suggestion.completionText.startsWith(normalizedTyped, ignoreCase = true)) {
        val suffix = sanitizeAddressDisplay(suggestion.completionText.substring(normalizedTyped.length))
        return suffix.ifEmpty { null }
    }
    if (!normalizedTyped.contains('/') && suggestion.name.startsWith(normalizedTyped, ignoreCase = true)) {
        val nameRemainder = sanitizeAddressDisplay(suggestion.name.substring(normalizedTyped.length))
        return if (suggestion.displayPath.equals(suggestion.name, ignoreCase = true)) {
            nameRemainder.ifEmpty { null }
        } else {
            "$nameRemainder  —  ${suggestion.displayPath}"
        }
    }
    // Trailing whitespace that isn't part of a matched folder name should not display a detached suffix.
    if (typedInput.last().isWhitespace()) return null
    return "  —  ${suggestion.displayPath}"
}

/**
 * Immutable, memory-bounded directory index backing address bar autocomplete.
 *
 * Combines instant known roots/pins/recents with a bounded breadth-first walk of local storage
 * and opportunistic updates as folders are browsed or modified.
 */
class DirectoryIndex(val entriesByPath: Map<String, IndexedDirectory> = emptyMap()) {

    fun withEntries(
        entries: Iterable<IndexedDirectory>,
        maxEntries: Int = DEFAULT_MAX_INDEXED_DIRS,
    ): DirectoryIndex {
        val next = LinkedHashMap(entriesByPath)
        for (raw in entries) {
            val normPath = FsPath.normalize(raw.path)
            if (!isIndexablePath(normPath)) continue
            val entry = if (normPath == raw.path) raw else raw.copy(path = normPath)
            val prev = next[normPath]
            next[normPath] = if (prev == null) {
                entry
            } else {
                IndexedDirectory(
                    path = normPath,
                    name = entry.name.ifEmpty { prev.name },
                    isHidden = entry.isHidden && prev.isHidden,
                    depth = minOf(prev.depth, entry.depth),
                    source = if (entry.source.rankBoost >= prev.source.rankBoost) entry.source else prev.source,
                )
            }
        }
        if (next.size > maxEntries && maxEntries > 0) {
            trimToMaxEntries(next, maxEntries)
        }
        return DirectoryIndex(next)
    }

    /** Records child folders discovered while browsing or expanding [parentPath]. */
    fun withChildDirectories(
        parentPath: String,
        entries: Iterable<FileEntry>,
        rootPaths: Collection<String>,
    ): DirectoryIndex {
        val normParent = FsPath.normalize(parentPath)
        if (!isIndexablePath(normParent) || FsPath.isVirtual(normParent) || FsPath.isZip(normParent)) return this
        val parentHidden = hasHiddenSegment(normParent, rootPaths)
        val baseDepth = depthRelativeToRoots(normParent, rootPaths)
        val additions = ArrayList<IndexedDirectory>()
        for (e in entries) {
            if (!e.isDir || e.isLink || e.isServer) continue
            if (!FsPath.isSafeName(e.name) || isSkippedDirName(e.name)) continue
            if (e.name.any { it < ' ' || it == '\u007f' }) continue
            val normChild = FsPath.normalize(e.path)
            if (!isIndexablePath(normChild)) continue
            val isStandard = baseDepth == 0 && FsPath.isLocalFile(normChild) &&
                e.name.lowercase(Locale.ROOT) in STANDARD_FOLDER_NAMES_LOWER
            additions += IndexedDirectory(
                path = normChild,
                name = e.name,
                isHidden = parentHidden || e.isHidden || e.name.startsWith("."),
                depth = baseDepth + 1,
                source = if (isStandard) DirectorySource.STANDARD else DirectorySource.VISITED,
            )
            if (additions.size >= MAX_CHILDREN_PER_DIR) break
        }
        return if (additions.isEmpty()) this else withEntries(additions)
    }

    /** Re-keys [fromPath] and any indexed descendants beneath it to [toPath]. */
    fun renamed(
        fromPath: String,
        toPath: String,
        rootPaths: Collection<String> = emptyList(),
    ): DirectoryIndex {
        val from = FsPath.normalize(fromPath)
        val to = FsPath.normalize(toPath)
        if (from == to || entriesByPath.isEmpty()) return this
        if (!isIndexablePath(to)) return removedWithin(from)
        val prefix = "$from/"
        var changed = false
        val next = LinkedHashMap<String, IndexedDirectory>(entriesByPath.size)
        for ((k, v) in entriesByPath) {
            when {
                k == from -> {
                    changed = true
                    val newName = FsPath.name(to)
                    next[to] = v.copy(
                        path = to,
                        name = newName,
                        isHidden = hasHiddenSegment(to, rootPaths),
                        depth = if (rootPaths.isNotEmpty()) depthRelativeToRoots(to, rootPaths) else v.depth,
                    )
                }
                k.startsWith(prefix) -> {
                    val mapped = FsPath.normalize(to + k.substring(from.length))
                    changed = true
                    if (isIndexablePath(mapped)) {
                        next[mapped] = v.copy(
                            path = mapped,
                            isHidden = hasHiddenSegment(mapped, rootPaths),
                            depth = if (rootPaths.isNotEmpty()) depthRelativeToRoots(mapped, rootPaths) else v.depth,
                        )
                    }
                }
                else -> next[k] = v
            }
        }
        return if (changed) DirectoryIndex(next) else this
    }

    /** Removes [targetPath] and every indexed descendant beneath it (e.g. on delete, trash, or unmount). */
    fun removedWithin(targetPath: String): DirectoryIndex {
        val norm = FsPath.normalize(targetPath)
        if (entriesByPath.isEmpty()) return this
        val filtered = entriesByPath.filterKeys { !FsPath.isWithin(norm, it) }
        return if (filtered.size == entriesByPath.size) this else DirectoryIndex(filtered)
    }

    /**
     * Returns up to [limit] ranked directory suggestions matching [query].
     *
     * When [compactRootPath] is provided (the primary internal storage root), paths inside it omit the
     * redundant `Internal storage/` prefix in [AddressSuggestion.displayPath] and [AddressSuggestion.completionText]
     * so deeper folder segments fit in narrow address bars, while still matching `Internal storage/...` if typed.
     */
    fun suggest(
        query: String,
        rootLabels: Map<String, String>,
        currentPath: String? = null,
        showHidden: Boolean = false,
        compactRootPath: String? = null,
        pickerMode: PickerMode? = null,
        limit: Int = DEFAULT_SUGGESTION_LIMIT,
    ): List<AddressSuggestion> {
        if (limit <= 0 || entriesByPath.isEmpty() || query.length > MAX_PATH_CHARS) return emptyList()
        if (query.any { it == '\u0000' || (it < ' ' && it != '\t') || it == '\u007f' }) return emptyList()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val normalizedInput = trimmed.replace('\\', '/')
        val isSchemeOrUnc = trimmed.startsWith("\\\\") || SCHEME_PREFIX_REGEX.containsMatchIn(normalizedInput)
        val isRawPosix = !isSchemeOrUnc && normalizedInput.startsWith("/")
        val trailingSlash = normalizedInput.length > 1 && normalizedInput.endsWith("/")
        val explicitDot = normalizedInput.startsWith(".") || normalizedInput.contains("/.")

        val foldedQuery = foldDirectorySearch(normalizedInput)
        val foldedNoTrailing = foldedQuery.trimEnd('/')
        if (foldedNoTrailing.isEmpty() && !normalizedInput.equals("/", ignoreCase = false)) return emptyList()

        val normCompactRoot = compactRootPath?.takeIf { it.isNotBlank() }?.let(FsPath::normalize)
        val compactRootLabel = normCompactRoot?.let { rootLabels[it] }
        val typedExplicitCompactRoot = !compactRootLabel.isNullOrBlank() && (
            normalizedInput.equals(compactRootLabel, ignoreCase = true) ||
                normalizedInput.startsWith("$compactRootLabel/", ignoreCase = true)
            )
        val compactRootLabelFolded = if (normCompactRoot != null) {
            foldDirectorySearch(compactRootLabel ?: "Internal storage")
        } else {
            ""
        }

        val normCurrent = currentPath?.let(FsPath::normalize)
        val querySegments = if (foldedNoTrailing.contains('/')) {
            foldedNoTrailing.split('/').filter { it.isNotEmpty() }
        } else {
            emptyList()
        }

        data class Scored(val suggestion: AddressSuggestion, val score: Int, val depth: Int)
        val matches = ArrayList<Scored>()

        for (entry in entriesByPath.values) {
            if (!isAllowedForPicker(entry.path, pickerMode)) continue
            if (entry.isHidden && !showHidden && !explicitDot) continue
            if (isRawPosix && !FsPath.isLocalFile(entry.path)) continue
            if (normCompactRoot != null && entry.path == normCompactRoot && !isRawPosix && !typedExplicitCompactRoot) {
                if (foldedQuery.contains('/') || !compactRootLabelFolded.startsWith(foldedQuery)) continue
            }

            val inCompactRoot = normCompactRoot != null &&
                entry.path != normCompactRoot &&
                FsPath.isWithin(normCompactRoot, entry.path)

            val fullFriendly: String? = if (!inCompactRoot || typedExplicitCompactRoot || isSchemeOrUnc) {
                FsPath.friendlyPath(entry.path, rootLabels, "/")
            } else {
                null
            }
            val compactFriendly = if (inCompactRoot) {
                entry.path.removePrefix(normCompactRoot).trimStart('/')
            } else {
                fullFriendly!!
            }
            val rawDisplay = if (isRawPosix) entry.path else compactFriendly
            val rawCompletion = when {
                isRawPosix -> entry.path
                isSchemeOrUnc -> entry.path
                typedExplicitCompactRoot -> fullFriendly!!
                else -> compactFriendly
            }

            if (isSchemeOrUnc) {
                val ff = fullFriendly!!
                if (!entry.path.startsWith(normalizedInput, ignoreCase = true) &&
                    !ff.startsWith(normalizedInput, ignoreCase = true)
                ) {
                    continue
                }
            }

            val completion = sanitizeAddressDisplay(rawCompletion)
            if (completion.isEmpty()) continue
            val completionFolded = foldDirectorySearch(completion)
            val rootLabelOverride = rootLabels[entry.path]
            val rawLeafName = rootLabelOverride ?: entry.name.ifEmpty { FsPath.name(entry.path) }
            val safeLeafName = sanitizeAddressDisplay(rawLeafName).ifEmpty { FsPath.name(entry.path) }
            val nameFolded = if (rootLabelOverride == null && entry.name.isNotEmpty() && rawLeafName === entry.name && safeLeafName === rawLeafName) {
                entry.foldedName
            } else {
                foldDirectorySearch(safeLeafName)
            }

            val baseScore: Int = when {
                trailingSlash -> {
                    if (completionFolded == foldedNoTrailing) continue
                    val prefixWithSlash = "$foldedNoTrailing/"
                    if (!completionFolded.startsWith(prefixWithSlash)) continue
                    val remainder = completionFolded.substring(prefixWithSlash.length)
                    val extraSlashes = remainder.count { it == '/' }
                    if (extraSlashes == 0) 9_500 - remainder.length.coerceAtMost(80)
                    else 8_200 - extraSlashes * 120 - remainder.length.coerceAtMost(80)
                }
                isSchemeOrUnc -> {
                    val ff = fullFriendly!!
                    val target = if (entry.path.startsWith(normalizedInput, ignoreCase = true)) entry.path else ff
                    if (target.equals(normalizedInput, ignoreCase = true)) 10_500
                    else 8_500 - (target.length - normalizedInput.length).coerceIn(0, 200) * 2
                }
                completionFolded == foldedQuery -> 10_500
                !foldedQuery.contains('/') && nameFolded == foldedQuery -> 10_000
                !foldedQuery.contains('/') && nameFolded.startsWith(foldedQuery) ->
                    8_600 - (nameFolded.length - foldedQuery.length).coerceIn(0, 120) * 4
                foldedQuery.contains('/') && completionFolded.startsWith(foldedQuery) ->
                    8_600 - (completionFolded.length - foldedQuery.length).coerceIn(0, 200) * 2
                !foldedQuery.contains('/') && completionFolded.startsWith(foldedQuery) ->
                    7_200 - (completionFolded.length - foldedQuery.length).coerceIn(0, 200) * 2
                querySegments.size >= 2 ->
                    scoreSegmentSubpath(completionFolded, querySegments) ?: continue
                else -> {
                    val wordIdx = indexOfWordPrefix(nameFolded, foldedQuery)
                    if (wordIdx >= 0) {
                        6_400 - wordIdx * 4 - (nameFolded.length - foldedQuery.length).coerceIn(0, 100) * 2
                    } else {
                        val subName = nameFolded.indexOf(foldedQuery)
                        if (subName >= 0) {
                            4_800 - subName * 6 - (nameFolded.length - foldedQuery.length).coerceIn(0, 100) * 2
                        } else {
                            val subPath = completionFolded.indexOf(foldedQuery)
                            if (subPath >= 0) {
                                3_600 - subPath * 3
                            } else if (foldedQuery.length >= 2) {
                                val fz = fuzzyScore(foldedQuery, nameFolded) ?: continue
                                1_200 + fz
                            } else {
                                continue
                            }
                        }
                    }
                }
            }

            val inCurrentBoost = if (normCurrent != null && FsPath.parent(entry.path) == normCurrent) 140 else 0
            val totalScore = baseScore + entry.source.rankBoost + inCurrentBoost - (entry.depth.coerceAtMost(12) * 40)
            val safeDisplay = sanitizeAddressDisplay(rawDisplay).ifEmpty { safeLeafName }

            matches += Scored(
                suggestion = AddressSuggestion(
                    path = entry.path,
                    name = safeLeafName,
                    displayPath = safeDisplay,
                    completionText = completion,
                    source = entry.source,
                ),
                score = totalScore,
                depth = entry.depth,
            )
        }

        matches.sortWith { a, b ->
            val byScore = b.score.compareTo(a.score)
            if (byScore != 0) byScore
            else {
                val byDepth = a.depth.compareTo(b.depth)
                if (byDepth != 0) byDepth
                else naturalCompare(a.suggestion.displayPath, b.suggestion.displayPath)
            }
        }
        return matches.take(limit).map { it.suggestion }
    }

    companion object {
        const val DEFAULT_SUGGESTION_LIMIT = 6
        const val DEFAULT_MAX_DEPTH = 5
        const val DEFAULT_MAX_DIRS_VISITED = 1_500
        const val DEFAULT_MAX_INDEXED_DIRS = 8_000
        const val MAX_CHILDREN_PER_DIR = 512
        const val MAX_DIR_STREAM_ENTRIES = 8_192
        const val MAX_PATH_CHARS = 4_096

        val EMPTY = DirectoryIndex()

        private val SCHEME_PREFIX_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")

        internal val FORBIDDEN_LOCAL_PREFIXES = listOf(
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

        internal val STANDARD_FOLDER_NAMES = listOf(
            "Ringtones",
            "Download",
            "Downloads",
            "Documents",
            "Pictures",
            "DCIM",
            "Music",
            "Movies",
            "Podcasts",
            "Notifications",
            "Alarms",
            "Audiobooks",
            "Recordings",
        )
        private val STANDARD_FOLDER_NAMES_LOWER = STANDARD_FOLDER_NAMES.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }

        private val SKIPPED_DIR_NAMES_LOWER = setOf(
            ".wayfinder-trash",
            ".thumbnails",
            ".git",
            ".gradle",
            ".idea",
            ".cache",
            "node_modules",
            "__pycache__",
            ".tox",
            ".venv",
        )

        private fun isSkippedDirName(name: String): Boolean =
            name.lowercase(Locale.ROOT) in SKIPPED_DIR_NAMES_LOWER

        /** True when [normPath] lies inside `Android/data` or `Android/obb` (case-insensitive) on shared storage. */
        internal fun hasRestrictedAndroidAppSegment(normPath: String): Boolean {
            if (!normPath.startsWith("/")) return false
            val segs = normPath.split('/').filter { it.isNotEmpty() }
            for (i in 0 until segs.lastIndex) {
                if (segs[i].equals("Android", ignoreCase = true) &&
                    (segs[i + 1].equals("data", ignoreCase = true) || segs[i + 1].equals("obb", ignoreCase = true))
                ) {
                    return true
                }
            }
            return false
        }

        /** True when [path] is valid as a destination/source under the active [pickerMode] (or non-picker browsing). */
        internal fun isAllowedForPicker(path: String, pickerMode: PickerMode?): Boolean {
            if (pickerMode == null) return true
            val norm = FsPath.normalize(path)
            return when (pickerMode) {
                PickerMode.OpenFile -> norm != FsPath.TRASH_ROOT && norm != FsPath.SMB_ROOT
                PickerMode.OpenTree, PickerMode.CreateDocument ->
                    !FsPath.isVirtual(norm) && !FsPath.isZip(norm) &&
                        (FsPath.isLocalFile(norm) || FsPath.isDoc(norm) || FsPath.isSaf(norm))
            }
        }

        /**
         * Validates that [normPath] is safe to store in [DirectoryIndex]: bounded length, free of NUL/control
         * characters, `.` or `..` traversal segments, `.Wayfinder-Trash`, private/system prefixes, `Android/data`
         * or `Android/obb`, and embedded remote URI credentials (`user:pass@host`).
         */
        internal fun isIndexablePath(normPath: String): Boolean {
            if (normPath.isBlank() || normPath.length > MAX_PATH_CHARS) return false
            if (normPath.any { it == '\u0000' || it < ' ' || it == '\u007f' }) return false
            return when {
                FsPath.isVirtual(normPath) -> {
                    if (normPath.startsWith(FsPath.TAG_PREFIX)) FsPath.tagOf(normPath) != null else true
                }
                FsPath.isLocal(normPath) -> {
                    if (FsPath.isZip(normPath) || normPath == "/") return false
                    if (FORBIDDEN_LOCAL_PREFIXES.any { FsPath.isWithin(it, normPath) }) return false
                    if (hasRestrictedAndroidAppSegment(normPath)) return false
                    val segs = normPath.split('/').filter { it.isNotEmpty() }
                    segs.isNotEmpty() && segs.size <= FsPath.MAX_DEPTH &&
                        segs.none { it == "." || it == ".." || it.equals(".Wayfinder-Trash", ignoreCase = true) }
                }
                FsPath.isPhone(normPath) -> {
                    val sub = normPath.removePrefix(FsPath.PHONE_ROOT)
                    if (sub.isEmpty()) true
                    else {
                        val segs = sub.split('/')
                        segs.size <= FsPath.MAX_DEPTH &&
                            segs.all { FsPath.isSafeName(it) && !it.contains('\\') && !it.equals(".Wayfinder-Trash", ignoreCase = true) }
                    }
                }
                FsPath.isRemote(normPath) -> {
                    val afterScheme = normPath.substringAfter("://", "")
                    val authority = afterScheme.substringBefore('/')
                    if (authority.isEmpty()) return false
                    // Reject embedded userinfo credentials (e.g. ftp://user:secret@host/pub).
                    // Note: gdrive:// and onedrive:// use account identifiers as authority without passwords,
                    // whereas SMB/FTP/WebDAV must never carry userinfo in indexed paths.
                    if (RemoteUri.protocolOf(normPath) != null && authority.contains('@')) return false
                    val rel = afterScheme.substringAfter('/', "")
                    if (rel.isEmpty()) true
                    else {
                        val segs = rel.split('/')
                        segs.size <= FsPath.MAX_DEPTH &&
                            segs.none { it == "." || it == ".." || it.equals(".Wayfinder-Trash", ignoreCase = true) }
                    }
                }
                else -> false
            }
        }

        private fun trimToMaxEntries(map: LinkedHashMap<String, IndexedDirectory>, maxEntries: Int) {
            if (map.size <= maxEntries) return
            val orderedByEvictionPriority = map.entries
                .sortedBy { it.value.source.rankBoost }
                .map { it.key }
            val toRemove = map.size - maxEntries
            for (i in 0 until toRemove) {
                map.remove(orderedByEvictionPriority[i])
            }
        }

        /**
         * Bounded breadth-first directory scan across local storage [roots].
         *
         * Skips `Android/data`, `Android/obb`, `.Wayfinder-Trash`, symlinks (via `NOFOLLOW_LINKS`), and heavy
         * package/VCS caches. Invokes [onShallowPass] once all depth-1 folders across [roots] have been
         * discovered so top-level folders (like `Ringtones` or `Download`) become available immediately.
         */
        fun scanLocalRoots(
            roots: List<String>,
            includeHidden: Boolean = false,
            maxDepth: Int = DEFAULT_MAX_DEPTH,
            maxDirsVisited: Int = DEFAULT_MAX_DIRS_VISITED,
            maxIndexedDirs: Int = DEFAULT_MAX_INDEXED_DIRS,
            listSubdirectories: ((String) -> List<FileEntry>?)? = null,
            onShallowPass: ((List<IndexedDirectory>) -> Unit)? = null,
            isActive: () -> Boolean = { true },
        ): List<IndexedDirectory> {
            data class Node(val path: String, val root: String, val depth: Int, val hiddenAncestor: Boolean)

            val out = ArrayList<IndexedDirectory>()
            val queue = ArrayDeque<Node>()
            val seen = HashSet<String>()

            for (rawRoot in roots) {
                val normRoot = FsPath.normalize(rawRoot)
                if (!FsPath.isLocalFile(normRoot) || !isIndexablePath(normRoot) || !seen.add(normRoot)) continue
                if (listSubdirectories == null) {
                    val rootPathObj = runCatching { Paths.get(normRoot) }.getOrNull() ?: continue
                    if (!runCatching { Files.isDirectory(rootPathObj, LinkOption.NOFOLLOW_LINKS) }.getOrDefault(false)) {
                        continue
                    }
                }
                out += IndexedDirectory(
                    path = normRoot,
                    name = FsPath.name(normRoot),
                    isHidden = false,
                    depth = 0,
                    source = DirectorySource.ROOT,
                )
                if (maxDepth >= 1) {
                    queue.addLast(Node(normRoot, normRoot, 0, false))
                }
            }

            var visited = 0
            var shallowEmitted = false

            while (queue.isNotEmpty() && visited < maxDirsVisited && out.size < maxIndexedDirs && isActive()) {
                val node = queue.removeFirst()
                if (!shallowEmitted && node.depth >= 1) {
                    shallowEmitted = true
                    onShallowPass?.invoke(out.toList())
                }
                visited++

                val isAndroidAtRoot = node.depth == 1 && FsPath.parent(node.path) == node.root &&
                    FsPath.name(node.path).equals("Android", ignoreCase = true)

                if (listSubdirectories != null) {
                    val entries = runCatching { listSubdirectories(node.path) }.getOrNull() ?: continue
                    var addedInDir = 0
                    for (e in entries) {
                        if (!isActive()) break
                        if (!e.isDir || e.isLink || e.isServer) continue
                        val name = e.name
                        if (shouldSkipDir(name, isAndroidAtRoot, includeHidden)) continue
                        val childPath = FsPath.normalize(e.path)
                        if (!isIndexablePath(childPath) || !seen.add(childPath)) continue
                        val childDepth = node.depth + 1
                        val childHidden = node.hiddenAncestor || e.isHidden || name.startsWith(".")
                        val source = if (childDepth == 1 && name.lowercase(Locale.ROOT) in STANDARD_FOLDER_NAMES_LOWER) {
                            DirectorySource.STANDARD
                        } else {
                            DirectorySource.INDEXED
                        }
                        out += IndexedDirectory(childPath, name, childHidden, childDepth, source)
                        if (out.size >= maxIndexedDirs) break
                        if (childDepth < maxDepth) {
                            queue.addLast(Node(childPath, node.root, childDepth, childHidden))
                        }
                        if (++addedInDir >= MAX_CHILDREN_PER_DIR) break
                    }
                } else {
                    val parentPathObj = runCatching { Paths.get(node.path) }.getOrNull() ?: continue
                    runCatching {
                        Files.newDirectoryStream(parentPathObj).use { stream ->
                            var scannedInDir = 0
                            var addedInDir = 0
                            for (p in stream) {
                                if (!isActive()) break
                                if (++scannedInDir > MAX_DIR_STREAM_ENTRIES) break
                                val name = p.fileName?.toString().orEmpty()
                                if (shouldSkipDir(name, isAndroidAtRoot, includeHidden)) continue
                                if (!runCatching { Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) }.getOrDefault(false)) {
                                    continue
                                }
                                val childPath = FsPath.normalize(p.toString())
                                if (!isIndexablePath(childPath) || !seen.add(childPath)) continue
                                val childDepth = node.depth + 1
                                val childHidden = node.hiddenAncestor || name.startsWith(".")
                                val source = if (childDepth == 1 && name.lowercase(Locale.ROOT) in STANDARD_FOLDER_NAMES_LOWER) {
                                    DirectorySource.STANDARD
                                } else {
                                    DirectorySource.INDEXED
                                }
                                out += IndexedDirectory(childPath, name, childHidden, childDepth, source)
                                if (out.size >= maxIndexedDirs) break
                                if (childDepth < maxDepth) {
                                    queue.addLast(Node(childPath, node.root, childDepth, childHidden))
                                }
                                if (++addedInDir >= MAX_CHILDREN_PER_DIR) break
                            }
                        }
                    }
                }
            }
            if (!shallowEmitted && isActive()) {
                onShallowPass?.invoke(out.toList())
            }
            return out
        }

        private fun shouldSkipDir(name: String, parentIsAndroidAtRoot: Boolean, includeHidden: Boolean): Boolean {
            if (!FsPath.isSafeName(name) || name.any { it < ' ' || it == '\u007f' }) return true
            if (isSkippedDirName(name)) return true
            if (parentIsAndroidAtRoot && (name.equals("data", ignoreCase = true) || name.equals("obb", ignoreCase = true))) {
                return true
            }
            if (!includeHidden && name.startsWith(".")) return true
            return false
        }

        internal fun depthRelativeToRoots(path: String, rootPaths: Collection<String>): Int {
            val norm = FsPath.normalize(path)
            if (FsPath.isVirtual(norm)) return 0
            val matchingRoot = rootPaths
                .map(FsPath::normalize)
                .filter { FsPath.isWithin(it, norm) }
                .maxByOrNull { it.length }
            val rel = if (matchingRoot != null) {
                norm.removePrefix(matchingRoot).trim('/')
            } else {
                norm.substringAfter("://", norm).trim('/')
            }
            return if (rel.isEmpty()) 0 else rel.count { it == '/' } + 1
        }

        internal fun hasHiddenSegment(path: String, rootPaths: Collection<String>): Boolean {
            val norm = FsPath.normalize(path)
            if (FsPath.isVirtual(norm) || FsPath.isDoc(norm)) return false
            val matchingRoot = rootPaths
                .map(FsPath::normalize)
                .filter { FsPath.isWithin(it, norm) }
                .maxByOrNull { it.length }
            val rel = when {
                matchingRoot != null -> norm.removePrefix(matchingRoot)
                FsPath.isRemote(norm) -> norm.substringAfter("://").substringAfter('/', "")
                FsPath.isPhone(norm) -> norm.removePrefix(FsPath.PHONE_ROOT)
                else -> norm
            }
            return rel.split('/').any { it.length > 1 && it.startsWith('.') && it != ".." }
        }

        private fun indexOfWordPrefix(text: String, prefix: String): Int {
            var idx = 0
            while (idx < text.length) {
                val isBoundary = idx == 0 || !text[idx - 1].isLetterOrDigit()
                if (isBoundary && idx > 0 && text.regionMatches(idx, prefix, 0, prefix.length, ignoreCase = false)) {
                    return idx
                }
                idx++
            }
            return -1
        }

        private fun scoreSegmentSubpath(completionFolded: String, querySegments: List<String>): Int? {
            val candSegments = completionFolded.split('/').filter { it.isNotEmpty() }
            if (querySegments.size > candSegments.size) return null
            var best: Int? = null
            val maxStart = candSegments.size - querySegments.size
            for (start in 0..maxStart) {
                var ok = true
                var exactParents = 0
                for (i in 0 until querySegments.lastIndex) {
                    val cSeg = candSegments[start + i]
                    val qSeg = querySegments[i]
                    if (!cSeg.startsWith(qSeg)) {
                        ok = false
                        break
                    }
                    if (cSeg == qSeg) exactParents++
                }
                if (!ok) continue
                val leafCand = candSegments[start + querySegments.lastIndex]
                val leafQuery = querySegments.last()
                if (!leafCand.startsWith(leafQuery)) continue

                val endsAtLeaf = (start + querySegments.size == candSegments.size)
                val score = (if (endsAtLeaf) 7_400 else 6_600) +
                    exactParents * 80 -
                    (leafCand.length - leafQuery.length).coerceIn(0, 80) * 3 -
                    start * 30
                if (best == null || score > best) best = score
            }
            return best
        }
    }
}
