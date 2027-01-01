// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Visual category for a dynamic launcher / taskbar app shortcut icon. */
enum class ShortcutIconKind {
    Downloads,
    Documents,
    Pictures,
    Music,
    Movies,
    Cloud,
    Network,
    Folder,
}

/** Localized display labels for standard shared-storage folders and privacy-safe remote provider fallbacks. */
data class StandardFolderLabels(
    val downloads: String = "Downloads",
    val documents: String = "Documents",
    val pictures: String = "Pictures",
    val music: String = "Music",
    val movies: String = "Movies",
    val googleDrive: String = "Google Drive",
    val oneDrive: String = "OneDrive",
    val dropbox: String = "Dropbox",
    val cloudStorage: String = "Cloud storage",
    val networkShare: String = "Network share",
    val internalStorage: String = "Internal storage",
    val linuxFiles: String = "Linux files",
    val storage: String = "Storage",
)

/**
 * Pure description of one dynamic app shortcut to publish to Android's launcher / taskbar.
 *
 * [exposePathExtra] is true only for local filesystem directories so remote URIs (which may embed
 * account emails or server hostnames) are never leaked into launcher-readable shortcut metadata.
 */
data class AppShortcutSpec(
    val id: String,
    val path: String,
    val shortLabel: String,
    val longLabel: String,
    val icon: ShortcutIconKind,
    val rank: Int,
    val exposePathExtra: Boolean,
)

/**
 * Pure planning, HMAC-salted ID generation, icon classification, privacy-safe label scrubbing,
 * and authenticated incoming-intent resolution for Wayfinder's dynamic app shortcuts.
 */
object AppShortcuts {
    const val ACTION_OPEN_SHORTCUT = "com.droid.wayfinder.action.OPEN_SHORTCUT"
    const val EXTRA_SHORTCUT_ID = "com.droid.wayfinder.extra.SHORTCUT_ID"
    const val EXTRA_SHORTCUT_PATH = "com.droid.wayfinder.extra.SHORTCUT_PATH"
    const val EXTRA_SHORTCUT_MAC = "com.droid.wayfinder.extra.SHORTCUT_MAC"

    /**
     * Upper bound on dynamic shortcuts Wayfinder publishes. Stock Android / Launcher3 taskbars display
     * up to 4 shortcuts (ranks 0..3), while launchers supporting 5 will show all 5 (e.g. Downloads,
     * Documents, Pictures, Music, Movies by default). Always clamped to the device's
     * `getMaxShortcutCountPerActivity()`.
     */
    const val MAX_SHORTCUTS = 5

    internal const val DEFAULT_TEST_KEY = "wayfinder-shortcut-test-key"
    private const val MAX_SHORT_LABEL_LEN = 25
    private const val MAX_LONG_LABEL_LEN = 40
    private const val MAX_SHORTCUT_ID_LEN = 64
    private const val MAC_HEX_LEN = 64

    private val driveEmailLabelRegex = Regex("""^drive\s*\([^()]*@[^()]*\)$""", RegexOption.IGNORE_CASE)
    private val parenthesizedEmailRegex = Regex("""\s*\([^()]*@[^()]*\)""")
    private val bareEmailRegex = Regex("""\S+@\S+""")
    private val onHostSuffixRegex = Regex("""\s+on\s+(?:\[[^\]]+\](?::\d+)?|[A-Za-z0-9._-]+(?::\d+)?)$""", RegexOption.IGNORE_CASE)
    private val ipv4Regex = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}(?::\d+)?\b""")
    private val bracketedIpv6Regex = Regex("""\[[0-9a-fA-F:.]+\](?::\d+)?""")

    /** Computes lowercase hex HMAC-SHA256 using UTF-8 bytes of [secretKey] and [message]. */
    internal fun hmacSha256Hex(secretKey: String, message: String): String {
        val keyBytes = secretKey.ifEmpty { DEFAULT_TEST_KEY }.toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(keyBytes, "HmacSHA256"))
        }
        val raw = mac.doFinal(message.toByteArray(Charsets.UTF_8))
        return buildString(raw.size * 2) {
            for (b in raw) {
                val v = b.toInt() and 0xFF
                append("0123456789abcdef"[v ushr 4])
                append("0123456789abcdef"[v and 0x0F])
            }
        }
    }

    /**
     * Deterministic, installation-salted shortcut ID derived via domain-separated HMAC-SHA256
     * over the normalized path so launchers cannot confirm emails or IPs offline from `(id, label)`.
     */
    fun shortcutId(path: String, secretKey: String = DEFAULT_TEST_KEY): String {
        val norm = FsPath.normalize(path)
        val hex = hmacSha256Hex(secretKey, "shortcut-id-v1|$norm").take(16)
        return "pin_$hex"
    }

    /** Domain-separated HMAC-SHA256 tag authenticating a shortcut's `(shortcutId, pathExtra)` pair. */
    fun computeShortcutMac(secretKey: String, shortcutId: String, pathExtra: String?): String =
        hmacSha256Hex(secretKey, "shortcut-mac-v1|$shortcutId|${pathExtra.orEmpty()}")

    /** Constant-time verification of [presentedMac] for an incoming [ACTION_OPEN_SHORTCUT] intent. */
    fun verifyShortcutMac(
        secretKey: String,
        shortcutId: String?,
        pathExtra: String?,
        presentedMac: String?,
    ): Boolean {
        if (secretKey.isEmpty()) return false
        val id = shortcutId?.takeIf {
            it.isNotBlank() && it.length <= MAX_SHORTCUT_ID_LEN && it.none { c -> c.isWhitespace() || c < ' ' }
        } ?: return false
        val mac = presentedMac?.takeIf { it.length == MAC_HEX_LEN } ?: return false
        val expected = computeShortcutMac(secretKey, id, pathExtra)
        return MessageDigest.isEqual(mac.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
    }

    /** Returns the localized standard label when [path] is one of the 5 standard folders under [primaryStorageRoot]. */
    fun standardDisplayLabel(
        path: String,
        primaryStorageRoot: String,
        labels: StandardFolderLabels,
    ): String? {
        if (!FsPath.isLocalFile(path) || primaryStorageRoot.isBlank()) return null
        val norm = FsPath.normalize(path)
        val root = FsPath.normalize(primaryStorageRoot)
        if (FsPath.parent(norm) != root) return null
        return when (FsPath.name(norm).lowercase()) {
            "download", "downloads" -> labels.downloads
            "documents" -> labels.documents
            "pictures" -> labels.pictures
            "music" -> labels.music
            "movies" -> labels.movies
            else -> null
        }
    }

    /** Chooses an icon category matching Wayfinder's sidebar pin icons. */
    fun classifyIcon(path: String, primaryStorageRoot: String = ""): ShortcutIconKind {
        val norm = FsPath.normalize(path)
        if (FsPath.isSaf(norm) || FsPath.isGdrive(norm) || FsPath.isOneDrive(norm) || FsPath.isDropbox(norm) || FsPath.isDoc(norm)) {
            return ShortcutIconKind.Cloud
        }
        if (FsPath.isRemote(norm)) {
            return ShortcutIconKind.Network
        }
        if (primaryStorageRoot.isNotBlank()) {
            val root = FsPath.normalize(primaryStorageRoot)
            if (FsPath.parent(norm) == root) {
                when (FsPath.name(norm).lowercase()) {
                    "download", "downloads" -> return ShortcutIconKind.Downloads
                    "documents" -> return ShortcutIconKind.Documents
                    "pictures", "dcim" -> return ShortcutIconKind.Pictures
                    "music" -> return ShortcutIconKind.Music
                    "movies", "videos" -> return ShortcutIconKind.Movies
                }
            }
        }
        return when (FsPath.name(norm).lowercase()) {
            "download", "downloads" -> ShortcutIconKind.Downloads
            "documents" -> ShortcutIconKind.Documents
            "pictures", "dcim" -> ShortcutIconKind.Pictures
            "music" -> ShortcutIconKind.Music
            "movies", "videos" -> ShortcutIconKind.Movies
            else -> ShortcutIconKind.Folder
        }
    }

    /** True when [name] has a known non-folder file extension (e.g. `.pdf`, `.mp4`, `.zip`, `.apk`). */
    fun looksLikeRegularFileName(name: String): Boolean {
        val clean = name.trim()
        if (!clean.contains('.') || clean.startsWith('.')) return false
        val kind = FileKind.fromName(clean)
        return kind != FileKind.Other && kind != FileKind.Folder
    }

    /** True when [rawPath] is syntactically safe as a local directory path (absolute, no NUL / `.` / `..`, outside trash). */
    fun isSafeLocalPathSyntax(rawPath: String, trashRoot: String? = null): Boolean {
        if (rawPath.isBlank() || rawPath.contains('\u0000')) return false
        if (!rawPath.startsWith("/")) return false
        if (rawPath.split('/').any { it == "." || it == ".." }) return false
        val norm = FsPath.normalize(rawPath)
        if (!FsPath.isLocalFile(norm)) return false
        if (DirectoryIndex.hasRestrictedAndroidAppSegment(norm)) return false
        if ((trashRoot != null && TrashManager.isWithinIgnoreCase(trashRoot, norm)) ||
            TrashManager.isTrashSegmentPath(norm)
        ) {
            return false
        }
        return true
    }

    /**
     * Converts ordered sidebar [pins] into up to `min(maxCount, MAX_SHORTCUTS)` dynamic shortcut specs.
     * Non-folder pins, virtual roots, archive paths, trash paths, duplicates, and items failing
     * [isPinEligible] are skipped while preserving the user's sidebar order.
     */
    fun planShortcuts(
        pins: List<String>,
        maxCount: Int,
        primaryStorageRoot: String,
        rootLabels: Map<String, String> = emptyMap(),
        standardLabels: StandardFolderLabels = StandardFolderLabels(),
        trashRoot: String? = null,
        secretKey: String = DEFAULT_TEST_KEY,
        isPinEligible: (String) -> Boolean = { true },
    ): List<AppShortcutSpec> {
        val limit = maxCount.coerceIn(0, MAX_SHORTCUTS)
        if (limit == 0 || pins.isEmpty()) return emptyList()

        val eligible = ArrayList<String>(limit)
        val seen = HashSet<String>()
        for (raw in pins) {
            if (eligible.size >= limit) break
            if (raw.isBlank() || raw.contains('\u0000')) continue
            val norm = FsPath.normalize(raw)
            if (FsPath.isVirtual(norm) || FsPath.isZip(norm)) continue
            if (FsPath.isLocal(norm) && !isSafeLocalPathSyntax(raw, trashRoot)) continue
            if ((trashRoot != null && TrashManager.isWithinIgnoreCase(trashRoot, norm)) ||
                TrashManager.isTrashSegmentPath(norm)
            ) {
                continue
            }
            if (!seen.add(norm)) continue
            if (!isPinEligible(norm)) continue
            eligible += norm
        }
        if (eligible.isEmpty()) return emptyList()

        val baseLabels = eligible.map { path ->
            displayLabelFor(path, primaryStorageRoot, rootLabels, standardLabels)
        }
        val labelCounts = HashMap<String, Int>()
        baseLabels.forEach { label ->
            val key = label.lowercase()
            labelCounts[key] = (labelCounts[key] ?: 0) + 1
        }

        return eligible.mapIndexed { index, path ->
            val base = baseLabels[index]
            val shortLabel = truncateLabel(base, MAX_SHORT_LABEL_LEN)
            val longCandidate = if ((labelCounts[base.lowercase()] ?: 0) > 1) {
                val parentLabel = disambiguationParentLabelFor(path, rootLabels, standardLabels)
                if (parentLabel != null && !parentLabel.equals(base, ignoreCase = true)) {
                    "$base ($parentLabel)"
                } else {
                    base
                }
            } else {
                base
            }
            AppShortcutSpec(
                id = shortcutId(path, secretKey),
                path = path,
                shortLabel = shortLabel,
                longLabel = truncateLabel(longCandidate, MAX_LONG_LABEL_LEN),
                icon = classifyIcon(path, primaryStorageRoot),
                rank = index,
                exposePathExtra = FsPath.isLocalFile(path),
            )
        }
    }

    /**
     * Resolves an authenticated [ACTION_OPEN_SHORTCUT] intent's extras into a validated Wayfinder folder path.
     *
     * 1. Verifies [presentedMac] in constant time using [secretKey].
     * 2. Matches [shortcutId] against the user's persisted [pinnedPaths] (supporting both local and
     *    pinned remote/cloud folders without exposing remote URIs in shortcut extras).
     * 3. Falls back to [pathExtra] ONLY for safe local directories whose HMAC-derived ID matches
     *    [shortcutId] (so local shortcuts pinned to the home screen continue to work after unpinning).
     */
    fun resolveTargetPath(
        secretKey: String = DEFAULT_TEST_KEY,
        shortcutId: String?,
        pathExtra: String?,
        presentedMac: String?,
        pinnedPaths: List<String>,
        trashRoot: String? = null,
        isSafeLocalDirectory: (String) -> Boolean,
        isValidRemotePath: (String) -> Boolean = { true },
    ): String? {
        if (!verifyShortcutMac(secretKey, shortcutId, pathExtra, presentedMac)) return null
        val cleanId = shortcutId ?: return null

        for (rawPin in pinnedPaths) {
            if (rawPin.isBlank() || rawPin.contains('\u0000')) continue
            val norm = FsPath.normalize(rawPin)
            if (shortcutId(norm, secretKey) != cleanId) continue
            return when {
                FsPath.isVirtual(norm) || FsPath.isZip(norm) -> null
                FsPath.isLocalFile(norm) ->
                    norm.takeIf { isSafeLocalPathSyntax(rawPin, trashRoot) && isSafeLocalDirectory(norm) }
                FsPath.isRemote(norm) ->
                    norm.takeIf { isValidRemotePath(norm) }
                else -> null
            }
        }
        if (pathExtra != null && isSafeLocalPathSyntax(pathExtra, trashRoot)) {
            val norm = FsPath.normalize(pathExtra)
            if (shortcutId(norm, secretKey) == cleanId && isSafeLocalDirectory(norm)) {
                return norm
            }
        }
        return null
    }

    private fun displayLabelFor(
        path: String,
        primaryStorageRoot: String,
        rootLabels: Map<String, String>,
        labels: StandardFolderLabels,
    ): String {
        if (!FsPath.isRemote(path)) {
            val raw = standardDisplayLabel(path, primaryStorageRoot, labels)
                ?: rootLabels[path]
                ?: FsPath.name(path)
            return sanitizeLabel(raw).ifEmpty { "Folder" }
        }
        return when {
            FsPath.isGdrive(path) -> {
                // Drive REST paths are `gdrive://<email>/root` or `gdrive://<email>/<opaqueFolderId>`;
                // only use a caller-provided human title (scrubbed), never raw email or opaque Drive IDs.
                val mapped = rootLabels[path]?.let { scrubCloudLabel(it, labels.googleDrive, labels) }.orEmpty()
                mapped.ifEmpty { labels.googleDrive }
            }
            FsPath.isOneDrive(path) -> {
                val rel = RemoteUri.relOf(path)
                if (rel.isEmpty()) {
                    val mapped = rootLabels[path]?.let { scrubCloudLabel(it, labels.oneDrive, labels) }.orEmpty()
                    mapped.ifEmpty { labels.oneDrive }
                } else {
                    val raw = rootLabels[path] ?: FsPath.name(path)
                    scrubCloudLabel(raw, labels.oneDrive, labels).ifEmpty { labels.oneDrive }
                }
            }
            FsPath.isDropbox(path) -> {
                val rel = RemoteUri.relOf(path)
                if (rel.isEmpty()) {
                    val mapped = rootLabels[path]?.let { scrubCloudLabel(it, labels.dropbox, labels) }.orEmpty()
                    mapped.ifEmpty { labels.dropbox }
                } else {
                    val raw = rootLabels[path] ?: FsPath.name(path)
                    scrubCloudLabel(raw, labels.dropbox, labels).ifEmpty { labels.dropbox }
                }
            }
            FsPath.isSaf(path) -> {
                val raw = rootLabels[path] ?: FsPath.name(path).takeIf { RemoteUri.relOf(path).isNotEmpty() }.orEmpty()
                scrubCloudLabel(raw, labels.cloudStorage, labels).ifEmpty { labels.cloudStorage }
            }
            FsPath.isDoc(path) -> {
                val raw = rootLabels[path] ?: FsPath.name(path)
                scrubCloudLabel(raw, labels.documents, labels).ifEmpty { labels.documents }
            }
            else -> {
                val proto = RemoteUri.protocolOf(path)
                val authority = path.substringAfter("://").substringBefore('/')
                val host = if (proto != null) RemoteUri.splitAuthority(authority, proto.defaultPort).first else authority
                val rel = RemoteUri.relOf(path)
                val raw = rootLabels[path] ?: if (rel.isNotEmpty()) FsPath.name(path) else ""
                val cleaned = scrubNetworkLabel(raw, host, authority)
                if (cleaned.isNotEmpty()) {
                    cleaned
                } else if (rel.isNotEmpty()) {
                    scrubNetworkLabel(FsPath.name(path), host, authority).ifEmpty { labels.networkShare }
                } else {
                    labels.networkShare
                }
            }
        }
    }

    private fun disambiguationParentLabelFor(
        path: String,
        rootLabels: Map<String, String>,
        labels: StandardFolderLabels,
    ): String? {
        if (!FsPath.isRemote(path)) {
            val parent = FsPath.parent(path) ?: return null
            return sanitizeLabel(rootLabels[parent] ?: FsPath.name(parent)).takeIf { it.isNotEmpty() && it != "/" }
        }
        return when {
            FsPath.isGdrive(path) -> labels.googleDrive
            FsPath.isOneDrive(path) -> {
                val parent = FsPath.parent(path)
                if (parent == null || RemoteUri.relOf(parent).isEmpty()) {
                    val mapped = parent?.let { rootLabels[it] }?.let { scrubCloudLabel(it, labels.oneDrive, labels) }.orEmpty()
                    mapped.ifEmpty { labels.oneDrive }
                } else {
                    scrubCloudLabel(rootLabels[parent] ?: FsPath.name(parent), labels.oneDrive, labels).ifEmpty { labels.oneDrive }
                }
            }
            FsPath.isDropbox(path) -> {
                val parent = FsPath.parent(path)
                if (parent == null || RemoteUri.relOf(parent).isEmpty()) {
                    val mapped = parent?.let { rootLabels[it] }?.let { scrubCloudLabel(it, labels.dropbox, labels) }.orEmpty()
                    mapped.ifEmpty { labels.dropbox }
                } else {
                    scrubCloudLabel(rootLabels[parent] ?: FsPath.name(parent), labels.dropbox, labels).ifEmpty { labels.dropbox }
                }
            }
            FsPath.isSaf(path) -> {
                val parent = FsPath.parent(path)
                if (parent == null || parent == FsPath.SMB_ROOT) {
                    labels.cloudStorage
                } else if (RemoteUri.relOf(parent).isEmpty()) {
                    val mapped = rootLabels[parent]?.let { scrubCloudLabel(it, labels.cloudStorage, labels) }.orEmpty()
                    mapped.ifEmpty { labels.cloudStorage }
                } else {
                    scrubCloudLabel(rootLabels[parent] ?: FsPath.name(parent), labels.cloudStorage, labels).ifEmpty { labels.cloudStorage }
                }
            }
            FsPath.isDoc(path) -> {
                val parent = FsPath.parent(path)
                if (parent == null) {
                    labels.documents
                } else {
                    scrubCloudLabel(rootLabels[parent] ?: FsPath.name(parent), labels.documents, labels).ifEmpty { labels.documents }
                }
            }
            else -> {
                val proto = RemoteUri.protocolOf(path)
                val authority = path.substringAfter("://").substringBefore('/')
                val host = if (proto != null) RemoteUri.splitAuthority(authority, proto.defaultPort).first else authority
                val parent = FsPath.parent(path)
                if (parent == null || parent == FsPath.SMB_ROOT || RemoteUri.relOf(parent).isEmpty()) {
                    val customRoot = parent?.takeIf { it != FsPath.SMB_ROOT }?.let { rootLabels[it] }
                        ?.let { scrubNetworkLabel(it, host, authority) }.orEmpty()
                    customRoot.ifEmpty { labels.networkShare }
                } else {
                    scrubNetworkLabel(rootLabels[parent] ?: FsPath.name(parent), host, authority)
                        .ifEmpty { labels.networkShare }
                }
            }
        }
    }

    private fun scrubCloudLabel(raw: String, providerFallback: String, labels: StandardFolderLabels): String {
        val sanitized = sanitizeLabel(raw)
        if (sanitized.isEmpty()) return ""
        if (driveEmailLabelRegex.matches(sanitized)) return labels.googleDrive
        val stripped = sanitizeLabel(
            sanitized
                .replace(parenthesizedEmailRegex, "")
                .replace(bareEmailRegex, "")
                .replace(ipv4Regex, "")
                .replace(bracketedIpv6Regex, ""),
        )
        return if (stripped.equals("Drive", ignoreCase = true) && providerFallback == labels.googleDrive) {
            labels.googleDrive
        } else {
            stripped
        }
    }

    private fun scrubNetworkLabel(raw: String, host: String, authority: String): String {
        var s = sanitizeLabel(raw)
        if (s.isEmpty()) return ""
        for (target in listOf(authority, host).filter { it.isNotBlank() }) {
            val suffix = " on $target"
            if (s.endsWith(suffix, ignoreCase = true)) {
                s = s.dropLast(suffix.length).trim()
            }
        }
        s = s.replace(onHostSuffixRegex, "")
            .replace(parenthesizedEmailRegex, "")
            .replace(bareEmailRegex, "")
            .replace(ipv4Regex, "")
            .replace(bracketedIpv6Regex, "")
        s = sanitizeLabel(s)
        if (s.equals(host, ignoreCase = true) || s.equals(authority, ignoreCase = true)) {
            return ""
        }
        return s
    }

    /**
     * Strips ASCII/C1 control characters, unpaired UTF-16 surrogates, and Unicode BiDi format/override
     * characters (`U+061C`, `U+200E..U+200F`, `U+202A..U+202E`, `U+2066..U+2069`, `U+FEFF`), and collapses whitespace.
     */
    internal fun sanitizeLabel(raw: String): String = buildString(raw.length) {
        var prevSpace = false
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            when {
                ch.isHighSurrogate() -> {
                    if (i + 1 < raw.length && raw[i + 1].isLowSurrogate()) {
                        append(ch)
                        append(raw[i + 1])
                        prevSpace = false
                        i += 2
                        continue
                    }
                    // Drop unpaired high surrogate.
                }
                ch.isLowSurrogate() -> {
                    // Drop unpaired low surrogate.
                }
                isBidiOrFormatChar(ch) -> Unit
                ch.isWhitespace() || ch < ' ' || ch in '\u007f'..'\u009f' -> {
                    if (isNotEmpty() && !prevSpace) {
                        append(' ')
                        prevSpace = true
                    }
                }
                else -> {
                    append(ch)
                    prevSpace = false
                }
            }
            i++
        }
    }.trim()

    private fun isBidiOrFormatChar(ch: Char): Boolean =
        ch == '\u061C' ||
            ch in '\u200E'..'\u200F' ||
            ch in '\u202A'..'\u202E' ||
            ch in '\u2066'..'\u2069' ||
            ch == '\uFEFF'

    /** Truncates [label] to at most [maxLen] UTF-16 code units without splitting surrogate pairs. */
    internal fun truncateLabel(label: String, maxLen: Int): String {
        if (label.length <= maxLen) return label
        var cut = (maxLen - 1).coerceAtLeast(0)
        if (cut > 0 && label[cut - 1].isHighSurrogate()) {
            cut--
        }
        var prefix = label.substring(0, cut).trimEnd()
        while (prefix.isNotEmpty() && prefix.last().isHighSurrogate()) {
            prefix = prefix.dropLast(1).trimEnd()
        }
        return if (prefix.isEmpty()) "…" else "$prefix…"
    }
}
