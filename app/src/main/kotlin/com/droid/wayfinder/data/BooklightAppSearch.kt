// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.File
import java.net.URLConnection
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure description of one Wayfinder file or folder indexed into Android's system-wide AppSearch
 * (`PlatformStorage`) for on-device discovery in Booklight (`com.meridian11.books.booklight`).
 *
 * [targetPath] is kept in Wayfinder's private ledger only; [localFallbackPath] is populated strictly
 * for safe local shared-storage paths so remote URIs (which can contain emails or server hosts) are
 * never written to `PlatformStorage`.
 */
data class BooklightIndexedDocument(
    val id: String,
    val targetPath: String,
    val name: String,
    val subtitle: String,
    val keywords: String,
    val snippet: String?,
    val kind: String,
    val mimeType: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMillis: Long,
    val score: Int,
    val launchToken: String,
    val localFallbackPath: String?,
)

/**
 * Pure schema contract, document planning, privacy-safe metadata scrubbing, and HMAC-authenticated
 * launch-intent resolution for Wayfinder's Booklight AppSearch & XML command integration.
 */
object BooklightAppSearch {
    const val BOOKLIGHT_PACKAGE = "com.meridian11.books.booklight"
    const val BOOKLIGHT_COMMANDS_META_DATA = "com.meridian11.books.booklight.commands"

    /**
     * Official Google Play / Meridian11 LLC release signing certificate SHA-256 for
     * `com.meridian11.books.booklight` (Google Play app signing and upload key since Booklight 3.4).
     */
    const val BOOKLIGHT_PLAY_RELEASE_CERT_SHA256 =
        "b76796ae0ed07f552abb7a1979f904fe398557d8234abf67d871bf3df303cf77"

    /**
     * Personal developer debug signing certificate SHA-256 digests honored ONLY in debuggable
     * (`FLAG_DEBUGGABLE`) Wayfinder builds for local Booklight testing.
     */
    val BOOKLIGHT_DEBUG_CERT_SHA256S: Set<String> = linkedSetOf(
        "bb9307ceec4cb2175bbfd4727efde6d6dbedb96d8b83388d53472f881421168f",
        "eb1e55690359201e6c840fec696f227cfeabd0bcdf1b67ceb62d9fec3a65ea35",
        "4e2883fafbbd2e01e6103d4613a5471a38c626ab87e467b76fb0cb2f41be15b6",
    )

    const val DATABASE_NAME = "wayfinder-booklight"
    const val NAMESPACE = "files"
    const val SCHEMA_TYPE = "WayfinderItem"
    const val SCHEMA_VERSION = 1

    const val PROP_NAME = "name"
    const val PROP_SUBTITLE = "subtitle"
    const val PROP_KEYWORDS = "keywords"
    const val PROP_SNIPPET = "snippet"
    const val PROP_KIND = "kind"
    const val PROP_MIME_TYPE = "mimeType"
    const val PROP_IS_DIRECTORY = "isDirectory"
    const val PROP_SIZE_BYTES = "sizeBytes"
    const val PROP_LAST_MODIFIED_MILLIS = "lastModifiedMillis"
    const val PROP_LAUNCH_TOKEN = "launchToken"
    const val PROP_LOCAL_FALLBACK_PATH = "localFallbackPath"

    const val ACTION_OPEN_APPSEARCH_ITEM = "com.droid.wayfinder.action.OPEN_APPSEARCH_ITEM"
    const val TRAMPOLINE_ACTIVITY_CLASS = "com.droid.wayfinder.BooklightOpenActivity"
    const val EXTRA_APPSEARCH_ID = "com.droid.wayfinder.extra.APPSEARCH_ID"
    const val EXTRA_APPSEARCH_TOKEN = "com.droid.wayfinder.extra.APPSEARCH_TOKEN"
    const val EXTRA_APPSEARCH_LOCAL_PATH = "com.droid.wayfinder.extra.APPSEARCH_LOCAL_PATH"
    const val EXTRA_APPSEARCH_REVEAL = "com.droid.wayfinder.extra.APPSEARCH_REVEAL"

    const val ACTION_BOOKLIGHT_SEARCH = "com.droid.wayfinder.action.BOOKLIGHT_SEARCH"
    const val EXTRA_BOOKLIGHT_QUERY = "query"

    const val ACTION_BOOKLIGHT_COMMAND = "com.droid.wayfinder.action.BOOKLIGHT_COMMAND"
    const val EXTRA_BOOKLIGHT_TARGET = "target"

    const val CMD_NEW_WINDOW = "new_window"
    const val CMD_RECENTS = "recents"
    const val CMD_DOWNLOADS = "downloads"
    const val CMD_DOCUMENTS = "documents"
    const val CMD_STARRED = "starred"

    const val DEFAULT_MAX_DOCUMENTS = 3_000
    internal const val MAX_AUTO_INDEXED_DIR_DEPTH = 3
    private const val MAX_NAME_CHARS = 160
    private const val MAX_SUBTITLE_CHARS = 180
    private const val MAX_KEYWORDS_CHARS = 320
    private const val MAX_SNIPPET_CHARS = 512
    private const val MAX_QUERY_CHARS = 256
    private const val MAX_ID_LEN = 64
    private const val TOKEN_HEX_LEN = 64

    internal val TRASH_DIR_NAMES_LOWER: Set<String> = setOf(
        ".wayfinder-trash",
        ".trash-storage",
        ".trash",
        ".trashes",
        "\$recycle.bin",
    )

    internal val EXCLUDED_CLUTTER_DIR_NAMES_LOWER: Set<String> = TRASH_DIR_NAMES_LOWER + setOf(
        "build",
        "node_modules",
        "__pycache__",
        "cmakefiles",
        "deriveddata",
        "pods",
        ".nomedia",
        "pyvenv.cfg",
        ".thumbnails",
        ".git",
        ".gradle",
        ".idea",
        ".cache",
        ".tox",
        ".venv",
        "lost.dir",
        "lost+found",
        "system volume information",
    )

    internal val EXCLUDED_TEMP_EXTENSIONS: Set<String> = setOf(
        "tmp",
        "temp",
        "part",
        "crdownload",
        "download",
        "bak",
        "swp",
        "swo",
        "lock",
        "lck",
        "aria2",
    )

    internal val EXCLUDED_JUNK_FILE_NAMES_LOWER: Set<String> = setOf(
        ".nomedia",
        ".ds_store",
        "thumbs.db",
        "desktop.ini",
        "pyvenv.cfg",
    )

    private val parenthesizedEmailRegex = Regex("""\s*\([^()]*@[^()]*\)""")
    private val bareEmailRegex = Regex("""\S+@\S+""")
    private val onHostSuffixRegex = Regex("""\s+on\s+(?:\[[^\]]+\](?::\d+)?|[A-Za-z0-9._-]+(?::\d+)?)$""", RegexOption.IGNORE_CASE)
    private val ipv4Regex = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}(?::\d+)?\b""")
    private val bracketedIpv6Regex = Regex("""\[[0-9a-fA-F:.]+\](?::\d+)?""")

    /**
     * Returns the immutable set of allowed lowercase 64-char SHA-256 certificate digests for
     * Booklight (`com.meridian11.books.booklight`).
     *
     * - Release builds (`isDebugBuild = false`) strictly trust ONLY [BOOKLIGHT_PLAY_RELEASE_CERT_SHA256].
     * - Debug builds (`isDebugBuild = true`) additionally trust [BOOKLIGHT_DEBUG_CERT_SHA256S] and
     *   [selfDebugCertHexes] (Wayfinder's own local debug signing key).
     */
    fun allowedBooklightCertHexes(
        isDebugBuild: Boolean,
        selfDebugCertHexes: Collection<String> = emptyList(),
    ): Set<String> = buildSet {
        add(BOOKLIGHT_PLAY_RELEASE_CERT_SHA256)
        if (isDebugBuild) {
            addAll(BOOKLIGHT_DEBUG_CERT_SHA256S)
            for (raw in selfDebugCertHexes) {
                val clean = raw.trim().lowercase(Locale.ROOT)
                if (clean.length == 64 && clean.all { it in '0'..'9' || it in 'a'..'f' }) {
                    add(clean)
                }
            }
        }
    }

    /** Decodes a 64-character hex SHA-256 digest into 32 raw bytes, or returns `null` if invalid. */
    fun hexToSha256Bytes(hex: String): ByteArray? {
        val clean = hex.trim().lowercase(Locale.ROOT)
        if (clean.length != 64) return null
        val out = ByteArray(32)
        for (i in 0 until 32) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** True when [name] is a Wayfinder, Android (`.trash-storage`), Linux/FreeDesktop (`.Trash`, `.Trash-<uid>`), macOS (`.Trashes`), or Windows (`$RECYCLE.BIN`) trash folder. */
    fun isTrashDirName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        if (lower in TRASH_DIR_NAMES_LOWER) return true
        if (lower.startsWith(".trash-") && lower.length > ".trash-".length &&
            lower.substring(".trash-".length).all { it in '0'..'9' }
        ) {
            return true
        }
        return false
    }

    /** True when [normPath] is or lies inside any known trash directory or names an Android `.trashed-*` file. */
    fun isTrashPath(normPath: String): Boolean {
        val rawRel = when {
            FsPath.isLocalFile(normPath) -> normPath
            FsPath.isRemote(normPath) -> RemoteUri.relOf(normPath)
            else -> return false
        }
        val segs = rawRel.split('/').filter { it.isNotEmpty() }
        if (segs.isEmpty()) return false
        if (segs.any(::isTrashDirName)) return true
        return segs.last().lowercase(Locale.ROOT).startsWith(".trashed-")
    }

    /** True when [name] is a compiler intermediate, partial download, backup/swap file, or OS/Android junk marker. */
    fun isClutterFileName(name: String): Boolean {
        if (name.isBlank()) return true
        val lower = name.lowercase(Locale.ROOT)
        if (lower in EXCLUDED_JUNK_FILE_NAMES_LOWER) return true
        if (lower.startsWith(".trashed-")) return true
        if (name.endsWith("~")) return true
        if (RecentFiles.isExcludedArtifactFile(name)) return true
        val dot = lower.lastIndexOf('.')
        if (dot in 1 until lower.lastIndex) {
            val ext = lower.substring(dot + 1)
            if (ext in EXCLUDED_TEMP_EXTENSIONS) return true
        }
        return false
    }

    /**
     * Pure lexical clutter filter rejecting root `Android/` subtrees, build/dependency/VCS/cache
     * directories, and compiler/temp/OS junk files across both local and remote paths.
     */
    fun isClutterPath(
        normPath: String,
        rootPaths: Collection<String>,
        isDir: Boolean,
    ): Boolean {
        if (isTrashPath(normPath)) return true
        val relSegs = when {
            FsPath.isLocalFile(normPath) -> {
                val matchingRoot = rootPaths
                    .asSequence()
                    .map(FsPath::normalize)
                    .filter { it != "/" && FsPath.isWithin(it, normPath) }
                    .maxByOrNull { it.length }
                val rel = if (matchingRoot != null) normPath.removePrefix(matchingRoot).trim('/') else normPath.trim('/')
                if (rel.isEmpty()) emptyList() else rel.split('/').filter { it.isNotEmpty() }
            }
            FsPath.isRemote(normPath) -> {
                val rel = RemoteUri.relOf(normPath).trim('/')
                if (rel.isEmpty()) emptyList() else rel.split('/').filter { it.isNotEmpty() }
            }
            else -> return true
        }
        if (relSegs.isEmpty()) return false
        if (FsPath.isLocalFile(normPath) && relSegs.first().equals("Android", ignoreCase = true)) {
            return true
        }
        val dirLimit = if (isDir) relSegs.size else relSegs.lastIndex
        for (i in 0 until dirLimit) {
            if (relSegs[i].lowercase(Locale.ROOT) in EXCLUDED_CLUTTER_DIR_NAMES_LOWER) {
                return true
            }
        }
        val leaf = relSegs.last()
        if (leaf.lowercase(Locale.ROOT) in EXCLUDED_JUNK_FILE_NAMES_LOWER) {
            return true
        }
        if (!isDir && isClutterFileName(leaf)) {
            return true
        }
        return false
    }

    private fun canonicalizeKeyPath(path: String): String =
        if (FsPath.isLocalFile(path)) FsPath.normalize(File(path).path) else FsPath.normalize(path)

    /** Deterministic, installation-salted AppSearch document ID for [path]. */
    fun documentId(path: String, secretKey: String = AppShortcuts.DEFAULT_TEST_KEY): String {
        val norm = canonicalizeKeyPath(path)
        val hex = AppShortcuts.hmacSha256Hex(secretKey, "booklight-id-v1|$norm").take(20)
        return "wf_$hex"
    }

    /** Domain-separated HMAC-SHA256 tag authenticating an AppSearch item's `(documentId, normalizedPath)`. */
    fun computeLaunchToken(
        secretKey: String,
        documentId: String,
        path: String,
    ): String {
        val norm = canonicalizeKeyPath(path)
        return AppShortcuts.hmacSha256Hex(secretKey, "booklight-launch-v1|$documentId|$norm")
    }

    /** Constant-time verification of [presentedToken] for `(documentId, path)`. */
    fun verifyLaunchToken(
        secretKey: String,
        documentId: String?,
        path: String?,
        presentedToken: String?,
    ): Boolean {
        if (secretKey.isEmpty() || path.isNullOrBlank()) return false
        val cleanId = documentId?.takeIf {
            it.isNotBlank() && it.length <= MAX_ID_LEN && it.none { c -> c.isWhitespace() || c < ' ' }
        } ?: return false
        val cleanToken = presentedToken?.takeIf { it.length == TOKEN_HEX_LEN } ?: return false
        val expected = computeLaunchToken(secretKey, cleanId, path)
        return MessageDigest.isEqual(cleanToken.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
    }

    /** Sanitizes an incoming free-text search query from Booklight (`ACTION_BOOKLIGHT_SEARCH` / `ACTION_SEARCH`). */
    fun sanitizeQuery(raw: String?): String? {
        if (raw == null) return null
        val cleaned = AppShortcuts.sanitizeLabel(raw).take(MAX_QUERY_CHARS).trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    /**
     * Plans up to [maxDocuments] privacy-scrubbed, ranked [BooklightIndexedDocument]s from Wayfinder's
     * live marks, sidebar pins, [directoryIndex], and [knownFiles] (recent + visited files).
     */
    fun planDocuments(
        primaryStorageRoot: String,
        rootLabels: Map<String, String> = emptyMap(),
        standardLabels: StandardFolderLabels = StandardFolderLabels(),
        pins: List<String> = emptyList(),
        marks: Marks = Marks(),
        directoryIndex: DirectoryIndex = DirectoryIndex.EMPTY,
        knownFiles: Iterable<FileEntry> = emptyList(),
        includeHidden: Boolean = false,
        trashRoot: String? = null,
        secretKey: String = AppShortcuts.DEFAULT_TEST_KEY,
        maxDocuments: Int = DEFAULT_MAX_DOCUMENTS,
        nowMillis: Long = System.currentTimeMillis(),
        readTextSnippet: ((FileEntry) -> String?)? = ::defaultReadTextSnippet,
        isPathExcluded: ((String) -> Boolean)? = null,
    ): List<BooklightIndexedDocument> {
        if (maxDocuments <= 0) return emptyList()
        val normPrimary = primaryStorageRoot.takeIf { it.isNotBlank() }?.let(FsPath::normalize)
        val normTrash = trashRoot?.takeIf { it.isNotBlank() }?.let(FsPath::normalize)
        val pinSet = pins.asSequence()
            .filter { it.isNotBlank() && !it.contains('\u0000') }
            .map(FsPath::normalize)
            .toSet()
        val rootPathSet = buildSet {
            if (normPrimary != null) add(normPrimary)
            rootLabels.keys.forEach { if (it.isNotBlank()) add(FsPath.normalize(it)) }
        }

        data class Candidate(
            val path: String,
            val rawName: String,
            val isDir: Boolean,
            val size: Long,
            val modified: Long,
            val isHidden: Boolean,
            val dirSource: DirectorySource?,
            val fileEntry: FileEntry?,
        )

        val byPath = LinkedHashMap<String, Candidate>()

        fun acceptPath(rawPath: String, isDir: Boolean, explicitUserKeep: Boolean): String? {
            if (rawPath.isBlank() || rawPath.length > DirectoryIndex.MAX_PATH_CHARS || rawPath.contains('\u0000')) {
                return null
            }
            if (rawPath.any { it < ' ' || it == '\u007f' }) return null
            if (FsPath.isLocal(rawPath) && rawPath.split('/').any { it == "." || it == ".." }) return null
            val norm = FsPath.normalize(rawPath)
            if (FsPath.isVirtual(norm) || FsPath.isZip(norm)) return null
            if (normTrash != null && FsPath.isWithin(normTrash, norm)) return null
            if (isTrashPath(norm)) return null
            if (!isIndexableItemPath(norm)) return null
            if (isClutterPath(norm, rootPathSet, isDir)) return null
            if (!includeHidden && !explicitUserKeep && DirectoryIndex.hasHiddenSegment(norm, rootPathSet)) {
                return null
            }
            if (isPathExcluded?.invoke(norm) == true) return null
            return norm
        }

        // 1. Known regular files and directories from recents / open tabs / directory listings
        for (entry in knownFiles) {
            if (entry.isLink || entry.isServer || entry.isShare) continue
            val explicit = marks.isStarred(entry.path) || marks.tagsOf(entry.path).isNotEmpty() ||
                FsPath.normalize(entry.path) in pinSet
            val norm = acceptPath(entry.path, isDir = entry.isDir, explicitUserKeep = explicit) ?: continue
            if (!includeHidden && !explicit && (entry.isHidden || entry.name.startsWith("."))) continue
            byPath[norm] = Candidate(
                path = norm,
                rawName = entry.name.ifBlank { FsPath.name(norm) },
                isDir = entry.isDir,
                size = if (entry.isDir) 0L else entry.size.coerceAtLeast(0L),
                modified = entry.modified.coerceAtLeast(0L),
                isHidden = entry.isHidden || entry.name.startsWith("."),
                dirSource = if (norm in pinSet) DirectorySource.PINNED else null,
                fileEntry = if (!entry.isDir) entry else null,
            )
        }

        // 2. Known directories from DirectoryIndex
        for (dir in directoryIndex.entriesByPath.values) {
            val explicit = marks.isStarred(dir.path) || marks.tagsOf(dir.path).isNotEmpty() || dir.path in pinSet
            if (!explicit && dir.source == DirectorySource.INDEXED && dir.depth > MAX_AUTO_INDEXED_DIR_DEPTH) {
                continue
            }
            val norm = acceptPath(dir.path, isDir = true, explicitUserKeep = explicit) ?: continue
            if (normPrimary != null && norm == normPrimary) continue
            if (!includeHidden && !explicit && dir.isHidden) continue
            val existing = byPath[norm]
            if (existing == null) {
                byPath[norm] = Candidate(
                    path = norm,
                    rawName = dir.name.ifBlank { FsPath.name(norm) },
                    isDir = true,
                    size = 0L,
                    modified = 0L,
                    isHidden = dir.isHidden,
                    dirSource = if (norm in pinSet) DirectorySource.PINNED else dir.source,
                    fileEntry = null,
                )
            } else if (existing.isDir && existing.dirSource == null) {
                byPath[norm] = existing.copy(dirSource = dir.source)
            }
        }

        // 3. Ensure pinned folders & starred/tagged local paths are represented even before a full scan completes
        val extraExplicitPaths = LinkedHashSet<String>().apply {
            addAll(pinSet)
            marks.starred.forEach { add(it) }
            marks.tags.keys.forEach { add(it) }
        }
        for (rawExplicit in extraExplicitPaths) {
            if (rawExplicit.isBlank() || rawExplicit.contains('\u0000')) continue
            val prelimNorm = FsPath.normalize(rawExplicit)
            val leaf = FsPath.name(prelimNorm)
            val isDirGuess = if (FsPath.isLocalFile(prelimNorm)) {
                val f = File(prelimNorm)
                when {
                    runCatching { f.isDirectory }.getOrDefault(false) -> true
                    runCatching { f.isFile }.getOrDefault(false) -> false
                    else -> !AppShortcuts.looksLikeRegularFileName(leaf)
                }
            } else {
                prelimNorm in pinSet || !AppShortcuts.looksLikeRegularFileName(leaf)
            }
            val norm = acceptPath(rawExplicit, isDir = isDirGuess, explicitUserKeep = true) ?: continue
            if (norm in byPath || (normPrimary != null && norm == normPrimary)) continue
            val size = if (!isDirGuess && FsPath.isLocalFile(norm)) {
                runCatching { File(norm).length().coerceAtLeast(0L) }.getOrDefault(0L)
            } else {
                0L
            }
            val mod = if (FsPath.isLocalFile(norm)) {
                runCatching { File(norm).lastModified().coerceAtLeast(0L) }.getOrDefault(0L)
            } else {
                0L
            }
            byPath[norm] = Candidate(
                path = norm,
                rawName = rootLabels[norm] ?: leaf,
                isDir = isDirGuess,
                size = size,
                modified = mod,
                isHidden = leaf.startsWith("."),
                dirSource = if (norm in pinSet) DirectorySource.PINNED else null,
                fileEntry = if (!isDirGuess && FsPath.isLocalFile(norm)) FileEntry(norm, leaf, false, size = size, modified = mod) else null,
            )
        }

        if (byPath.isEmpty()) return emptyList()

        val built = ArrayList<BooklightIndexedDocument>(byPath.size)
        for (cand in byPath.values) {
            val starred = marks.isStarred(cand.path)
            val tags = marks.tagsOf(cand.path)
            val pinned = cand.path in pinSet
            val cleanName = cleanItemName(cand.path, cand.rawName, normPrimary.orEmpty(), rootLabels, standardLabels)
            if (cleanName.isEmpty()) continue

            val subtitle = buildSafeSubtitle(
                path = cand.path,
                normPrimary = normPrimary,
                rootLabels = rootLabels,
                labels = standardLabels,
            )
            val kind = if (cand.isDir) FileKind.Folder else FileKind.fromName(cleanName)
            val mime = mimeTypeFor(cleanName, cand.isDir, kind)
            val depth = DirectoryIndex.depthRelativeToRoots(cand.path, rootPathSet)

            val keywords = buildKeywords(
                cleanName = cleanName,
                subtitle = subtitle,
                kind = kind,
                isDir = cand.isDir,
                starred = starred,
                tags = tags,
                pinned = pinned,
            )

            val snippet = if (!cand.isDir && cand.fileEntry != null && readTextSnippet != null &&
                FsPath.isLocalFile(cand.path) &&
                cand.size in 1..GooglebookEcosystem.MAX_SEARCHABLE_TEXT_BYTES &&
                (kind == FileKind.Text || kind == FileKind.Code)
            ) {
                readTextSnippet(cand.fileEntry)
                    ?.let { scrubFreeText(it) }
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { AppShortcuts.truncateLabel(it, MAX_SNIPPET_CHARS) }
            } else {
                null
            }

            val recencyBoost = when {
                cand.modified <= 0L -> 0
                nowMillis - cand.modified <= 24L * 3_600_000L -> 160
                nowMillis - cand.modified <= 7L * 24L * 3_600_000L -> 110
                nowMillis - cand.modified <= 30L * 24L * 3_600_000L -> 60
                else -> 20
            }
            val score = (
                200 +
                    (if (starred) 320 else 0) +
                    (if (tags.isNotEmpty()) 220 else 0) +
                    (if (pinned) 240 else 0) +
                    (cand.dirSource?.rankBoost ?: if (!cand.isDir) 120 else 40) +
                    recencyBoost -
                    (depth.coerceAtMost(10) * 18)
                ).coerceIn(1, 1_000)

            val docId = documentId(cand.path, secretKey)
            val token = computeLaunchToken(secretKey, docId, cand.path)
            built += BooklightIndexedDocument(
                id = docId,
                targetPath = cand.path,
                name = AppShortcuts.truncateLabel(cleanName, MAX_NAME_CHARS),
                subtitle = AppShortcuts.truncateLabel(subtitle, MAX_SUBTITLE_CHARS),
                keywords = AppShortcuts.truncateLabel(keywords, MAX_KEYWORDS_CHARS),
                snippet = snippet,
                kind = kind.name,
                mimeType = mime,
                isDirectory = cand.isDir,
                sizeBytes = cand.size,
                lastModifiedMillis = cand.modified,
                score = score,
                launchToken = token,
                localFallbackPath = cand.path.takeIf { FsPath.isLocalFile(it) },
            )
        }

        built.sortWith(
            compareByDescending<BooklightIndexedDocument> { it.score }
                .thenByDescending { it.lastModifiedMillis }
                .thenBy { it.name.lowercase(Locale.ROOT) },
        )
        return if (built.size <= maxDocuments) built else built.subList(0, maxDocuments).toList()
    }

    /**
     * Authenticates and validates an incoming [ACTION_OPEN_APPSEARCH_ITEM] request into a navigable
     * Wayfinder file or folder path, or returns `null` if forged, stale, or unsafe.
     */
    fun resolveTargetPath(
        secretKey: String,
        documentId: String?,
        presentedToken: String?,
        localFallbackPath: String?,
        ledger: Map<String, String>,
        trashRoot: String? = null,
        isSafeLocalTarget: (String) -> Boolean,
        isValidRemoteTarget: (String) -> Boolean,
    ): String? {
        if (secretKey.isEmpty()) return null
        val cleanId = documentId?.takeIf {
            it.isNotBlank() && it.length <= MAX_ID_LEN && it.none { c -> c.isWhitespace() || c < ' ' }
        } ?: return null

        val candidateRaw = ledger[cleanId] ?: localFallbackPath ?: return null
        if (candidateRaw.isBlank() || candidateRaw.contains('\u0000')) return null
        val norm = FsPath.normalize(candidateRaw)
        if (documentId(norm, secretKey) != cleanId) return null
        if (!verifyLaunchToken(secretKey, cleanId, norm, presentedToken)) return null
        if (FsPath.isVirtual(norm) || FsPath.isZip(norm)) return null
        if (trashRoot != null && FsPath.isWithin(FsPath.normalize(trashRoot), norm)) return null
        if (isTrashPath(norm)) return null

        return when {
            FsPath.isLocalFile(norm) ->
                norm.takeIf { AppShortcuts.isSafeLocalPathSyntax(candidateRaw, trashRoot) && isSafeLocalTarget(norm) }
            FsPath.isRemote(norm) ->
                norm.takeIf { ledger[cleanId] != null && isValidRemoteTarget(norm) }
            else -> null
        }
    }

    private fun isIndexableItemPath(normPath: String): Boolean {
        if (FsPath.isLocalFile(normPath)) {
            return DirectoryIndex.isIndexablePath(normPath)
        }
        if (FsPath.isRemote(normPath)) {
            return DirectoryIndex.isIndexablePath(normPath)
        }
        return false
    }

    private fun cleanItemName(
        path: String,
        rawName: String,
        primaryRoot: String,
        rootLabels: Map<String, String>,
        labels: StandardFolderLabels,
    ): String {
        if (FsPath.isLocalFile(path)) {
            val std = AppShortcuts.standardDisplayLabel(path, primaryRoot, labels)
            return scrubFreeText(std ?: rawName.ifBlank { FsPath.name(path) })
        }
        val rel = RemoteUri.relOf(path)
        val isNetworkProto = RemoteUri.protocolOf(path) != null
        if (rel.isEmpty()) {
            val mapped = rootLabels[path]?.let { scrubLabel(it, stripOnHost = isNetworkProto) }.orEmpty()
            return mapped.ifEmpty { providerFallbackLabel(path, labels) }
        }
        return scrubLabel(rawName.ifBlank { FsPath.name(path) }, stripOnHost = isNetworkProto)
    }

    private fun buildSafeSubtitle(
        path: String,
        normPrimary: String?,
        rootLabels: Map<String, String>,
        labels: StandardFolderLabels,
    ): String {
        if (FsPath.isLocalFile(path)) {
            if (normPrimary != null && FsPath.isWithin(normPrimary, path) && path != normPrimary) {
                val relParent = FsPath.parent(path)?.let { parent ->
                    if (parent == normPrimary) {
                        rootLabels[normPrimary] ?: "Internal storage"
                    } else {
                        parent.removePrefix(normPrimary).trimStart('/')
                    }
                }.orEmpty()
                return scrubFreeText(relParent).ifEmpty { "Internal storage" }
            }
            if (GooglebookEcosystem.isLinuxLocation(path)) {
                val rel = path.substringAfter("/LinuxFiles", "").trim('/')
                val parentRel = rel.substringBeforeLast('/', "")
                return if (parentRel.isEmpty()) "Linux files" else scrubFreeText("Linux files/$parentRel")
            }
            val parent = FsPath.parent(path) ?: return "Storage"
            return scrubFreeText(FsPath.friendlyPath(parent, rootLabels, "/")).ifEmpty { "Storage" }
        }

        val providerName = providerFallbackLabel(path, labels)
        if (FsPath.isGdrive(path)) {
            // Drive REST item paths use opaque file IDs rather than human hierarchical paths.
            return providerName
        }
        if (FsPath.isDoc(path)) {
            val auth = path.removePrefix("doc://").substringBefore('/')
            return if (GooglebookEcosystem.isLinuxAuthority(auth)) "Linux files" else providerName
        }
        val rel = RemoteUri.relOf(path).trim('/')
        val parentRel = if (rel.contains('/')) rel.substringBeforeLast('/') else ""
        val cleanParent = scrubLabel(parentRel, stripOnHost = RemoteUri.protocolOf(path) != null)
        return if (cleanParent.isEmpty()) providerName else "$providerName/$cleanParent"
    }

    private fun providerFallbackLabel(path: String, labels: StandardFolderLabels): String = when {
        FsPath.isGdrive(path) -> labels.googleDrive
        FsPath.isOneDrive(path) -> labels.oneDrive
        FsPath.isDropbox(path) -> labels.dropbox
        FsPath.isSaf(path) -> labels.cloudStorage
        FsPath.isDoc(path) -> {
            val auth = path.removePrefix("doc://").substringBefore('/')
            if (GooglebookEcosystem.isLinuxAuthority(auth)) "Linux files" else labels.documents
        }
        else -> labels.networkShare
    }

    private fun buildKeywords(
        cleanName: String,
        subtitle: String,
        kind: FileKind,
        isDir: Boolean,
        starred: Boolean,
        tags: Set<ColorTag>,
        pinned: Boolean,
    ): String {
        val tokens = LinkedHashSet<String>()
        val foldedName = foldDirectorySearch(cleanName)
        if (!foldedName.equals(cleanName, ignoreCase = true)) {
            tokens += foldedName
        }
        if (!isDir) {
            val dot = cleanName.lastIndexOf('.')
            if (dot in 1 until cleanName.lastIndex) {
                tokens += cleanName.substring(dot + 1).lowercase(Locale.ROOT)
                tokens += cleanName.substring(0, dot).replace('_', ' ').replace('-', ' ')
            }
        }
        tokens += kind.label.lowercase(Locale.ROOT)
        tokens += kind.name.lowercase(Locale.ROOT)
        if (starred) tokens += "starred"
        if (pinned) tokens += "pinned"
        tags.sortedBy { it.ordinal }.forEach { tag ->
            tokens += tag.name.lowercase(Locale.ROOT)
            tokens += tag.label.lowercase(Locale.ROOT)
        }
        if (subtitle.isNotBlank()) {
            tokens += subtitle.replace('/', ' ')
        }
        return scrubFreeText(tokens.joinToString(" "))
    }

    private fun mimeTypeFor(name: String, isDir: Boolean, kind: FileKind): String {
        if (isDir) return "inode/directory"
        if (kind == FileKind.Apk && name.endsWith(".apk", ignoreCase = true)) {
            return "application/vnd.android.package-archive"
        }
        val guessed = runCatching { URLConnection.guessContentTypeFromName(name) }.getOrNull()
        if (!guessed.isNullOrBlank()) return guessed
        return when (kind) {
            FileKind.Pdf -> "application/pdf"
            FileKind.Text, FileKind.Code -> "text/plain"
            FileKind.Image -> "image/*"
            FileKind.Video -> "video/*"
            FileKind.Audio -> "audio/*"
            FileKind.Archive -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    internal fun scrubFreeText(raw: String): String = scrubLabel(raw, stripOnHost = false)

    private fun scrubLabel(raw: String, stripOnHost: Boolean): String {
        val clean = AppShortcuts.sanitizeLabel(raw)
        if (clean.isEmpty()) return ""
        val withoutHost = if (stripOnHost) clean.replace(onHostSuffixRegex, "") else clean
        return AppShortcuts.sanitizeLabel(
            withoutHost
                .replace(parenthesizedEmailRegex, "")
                .replace(bareEmailRegex, "")
                .replace(ipv4Regex, "")
                .replace(bracketedIpv6Regex, "")
                .replace(Regex("""[a-zA-Z][a-zA-Z0-9+.-]*://\S+"""), ""),
        )
    }

    private fun defaultReadTextSnippet(entry: FileEntry): String? = runCatching {
        File(entry.path).inputStream().use { inp ->
            val buf = ByteArray(1024)
            val n = inp.read(buf).coerceAtLeast(0)
            if (n <= 0) null else String(buf, 0, n, Charsets.UTF_8)
        }
    }.getOrNull()
}
