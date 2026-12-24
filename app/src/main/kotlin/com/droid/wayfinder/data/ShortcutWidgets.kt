// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.security.MessageDigest

/**
 * Persistent per-widget-instance configuration for Wayfinder's 1×1 File or Folder Shortcut widget.
 */
data class ShortcutWidgetConfig(
    val path: String,
    val label: String,
    val isDir: Boolean,
) {
    /** Display label falling back to a neutral provider or sanitized file/folder basename if blank. */
    fun resolvedLabel(): String {
        val clean = CollectionWidgets.sanitizeDisplayName(label).trim()
        if (clean.isNotEmpty()) return clean
        return ShortcutWidgets.defaultLabelForPath(FsPath.normalize(path))
    }

    /** Escaped pipe-delimited serialization preserving arbitrary filenames (including `|`, `\`, and newlines). */
    fun serialize(): String {
        val kindFlag = if (isDir) "D" else "F"
        return "$kindFlag|${escapeField(FsPath.normalize(path))}|${escapeField(label)}"
    }

    companion object {
        private const val MAX_LABEL_LEN = 64

        fun sanitizeLabel(raw: String?): String =
            CollectionWidgets.sanitizeDisplayName(raw.orEmpty()).trim().take(MAX_LABEL_LEN)

        private fun escapeField(raw: String): String = buildString(raw.length) {
            for (ch in raw) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '|' -> append("\\p")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    else -> append(ch)
                }
            }
        }

        private fun unescapeField(raw: String): String = buildString(raw.length) {
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (ch == '\\' && i + 1 < raw.length) {
                    when (raw[i + 1]) {
                        '\\' -> append('\\')
                        'p' -> append('|')
                        'n' -> append('\n')
                        'r' -> append('\r')
                        else -> append(raw[i + 1])
                    }
                    i += 2
                } else {
                    append(ch)
                    i++
                }
            }
        }

        fun parse(raw: String?): ShortcutWidgetConfig? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split('|', limit = 3)
            if (parts.size < 3) return null
            val isDir = when (parts[0]) {
                "D" -> true
                "F" -> false
                else -> return null
            }
            val path = unescapeField(parts[1]).trim()
            if (!CollectionWidgets.isEligibleWidgetPath(path)) return null
            val normPath = FsPath.normalize(path)
            val label = sanitizeLabel(unescapeField(parts[2])).ifEmpty {
                sanitizeLabel(ShortcutWidgets.defaultLabelForPath(normPath))
            }
            return ShortcutWidgetConfig(path = normPath, label = label, isDir = isDir)
        }
    }
}

/** Authenticated action resolved when a user taps a 1×1 file or folder shortcut widget. */
sealed class ShortcutWidgetAction {
    /** Regular local non-archive, non-APK file opened directly via an external viewer. */
    data class OpenLocalFile(val path: String) : ShortcutWidgetAction()

    /** Folder, browsable archive, APK, or remote item opened in Wayfinder. */
    data class OpenInWayfinder(val path: String, val openFile: Boolean) : ShortcutWidgetAction()
}

/**
 * Pure planning, path validation, and domain-separated HMAC authentication for Wayfinder's
 * 1×1 File or Folder home-screen shortcut widget.
 */
object ShortcutWidgets {
    const val ACTION_OPEN_SHORTCUT_WIDGET = "com.droid.wayfinder.action.OPEN_SHORTCUT_WIDGET"

    const val EXTRA_SHORTCUT_WIDGET_ID = "com.droid.wayfinder.extra.SHORTCUT_WIDGET_ID"
    const val EXTRA_SHORTCUT_WIDGET_PATH = "com.droid.wayfinder.extra.SHORTCUT_WIDGET_PATH"
    const val EXTRA_SHORTCUT_WIDGET_OPEN_FILE = "com.droid.wayfinder.extra.SHORTCUT_WIDGET_OPEN_FILE"
    const val EXTRA_SHORTCUT_WIDGET_MAC = "com.droid.wayfinder.extra.SHORTCUT_WIDGET_MAC"

    private const val MAC_HEX_LEN = 64
    private const val MAX_PATH_LEN = 4096

    /** True when [normPath] names a cloud storage account root or network server root whose authority may carry PII/hostnames. */
    internal fun isScrubbedRemoteRoot(normPath: String): Boolean {
        val rel = RemoteUri.relOf(normPath)
        return (FsPath.isGdrive(normPath) && (rel.isEmpty() || rel.equals("root", ignoreCase = true))) ||
            (FsPath.isOneDrive(normPath) && rel.isEmpty()) ||
            (FsPath.isDropbox(normPath) && rel.isEmpty()) ||
            (RemoteUri.protocolOf(normPath) != null && rel.isEmpty())
    }

    /**
     * Default display label for [path], returning a neutral provider name for cloud account roots
     * (`gdrive://<email>[/root]`, `onedrive://<email>`, `dropbox://<id>`) and network server roots
     * (`smb://`, `dav://`, `davs://`, `ftp://`, `ftps://`) so raw account identifiers or internal
     * server hostnames/IPs never leak into home-screen widget labels or `contentDescription`.
     */
    fun defaultLabelForPath(path: String): String {
        val norm = FsPath.normalize(path)
        val rel = RemoteUri.relOf(norm)
        when {
            FsPath.isGdrive(norm) && (rel.isEmpty() || rel.equals("root", ignoreCase = true)) -> return "Google Drive"
            FsPath.isOneDrive(norm) && rel.isEmpty() -> return "OneDrive"
            FsPath.isDropbox(norm) && rel.isEmpty() -> return "Dropbox"
            RemoteUri.protocolOf(norm) != null && rel.isEmpty() -> return "Network share"
        }
        val base = CollectionWidgets.sanitizeDisplayName(FsPath.name(norm)).trim()
        return base.ifEmpty { norm }
    }

    /** Domain-separated HMAC-SHA256 authenticating a 1×1 file/folder shortcut widget launch intent. */
    fun computeWidgetMac(secretKey: String, appWidgetId: Int, targetPath: String): String =
        AppShortcuts.hmacSha256Hex(secretKey, "shortcut-widget-v1|$appWidgetId|$targetPath")

    private fun constantTimeEquals(presented: String?, expected: String): Boolean {
        val clean = presented?.takeIf { it.length == MAC_HEX_LEN } ?: return false
        return MessageDigest.isEqual(clean.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
    }

    /** True when [presentedMac] matches the expected domain-separated HMAC for `(appWidgetId, targetPath)`. */
    fun verifyWidgetMac(
        secretKey: String,
        appWidgetId: Int,
        targetPath: String?,
        presentedMac: String?,
    ): Boolean {
        if (secretKey.isEmpty() || appWidgetId <= 0 || targetPath.isNullOrBlank() || targetPath.length > MAX_PATH_LEN) {
            return false
        }
        val expected = computeWidgetMac(secretKey, appWidgetId, targetPath)
        return constantTimeEquals(presentedMac, expected)
    }

    /**
     * Authenticates and validates an incoming 1×1 shortcut widget tap against the stored widget config,
     * path confinement, and target type, returning the safe [ShortcutWidgetAction] or null if rejected.
     */
    fun resolveTarget(
        secretKey: String,
        appWidgetId: Int,
        targetPath: String?,
        presentedMac: String?,
        storedConfig: ShortcutWidgetConfig?,
        trashRoot: String? = null,
        isSafeLocalPath: (String) -> Boolean,
        isLocalDirectory: (String) -> Boolean,
    ): ShortcutWidgetAction? {
        if (secretKey.isEmpty() || appWidgetId <= 0 || storedConfig == null) return null
        val rawPath = targetPath?.takeIf { it.isNotBlank() && it.length <= MAX_PATH_LEN } ?: return null
        if (!verifyWidgetMac(secretKey, appWidgetId, rawPath, presentedMac)) return null
        if (!CollectionWidgets.isEligibleWidgetPath(rawPath, trashRoot)) return null

        val norm = FsPath.normalize(rawPath)
        if (FsPath.normalize(storedConfig.path) != norm) return null

        val name = FsPath.name(norm)
        if (FsPath.isLocalFile(norm)) {
            if (!isSafeLocalPath(norm)) return null
            if (isLocalDirectory(norm)) {
                return ShortcutWidgetAction.OpenInWayfinder(norm, openFile = false)
            }
            if (CollectionWidgets.isBrowsableArchiveName(name) || CollectionWidgets.isApkFileName(name)) {
                return ShortcutWidgetAction.OpenInWayfinder(norm, openFile = false)
            }
            return ShortcutWidgetAction.OpenLocalFile(norm)
        }
        if (FsPath.isZip(norm)) {
            val archiveOuter = FsPath.zipSplit(norm)?.first ?: return null
            if (!isSafeLocalPath(archiveOuter)) return null
        }

        val treatAsDir = storedConfig.isDir ||
            (FsPath.isRemote(norm) && RemoteUri.relOf(norm).isEmpty()) ||
            (FsPath.isZip(norm) && FsPath.zipSplit(norm)?.second.isNullOrEmpty())
        return ShortcutWidgetAction.OpenInWayfinder(norm, openFile = !treatAsDir)
    }
}
