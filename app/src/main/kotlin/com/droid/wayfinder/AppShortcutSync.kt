// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder

import android.content.Context
import android.content.Intent
import android.os.Environment
import android.os.storage.StorageManager
import androidx.annotation.DrawableRes
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.droid.wayfinder.data.AppShortcutSpec
import com.droid.wayfinder.data.AppShortcuts
import com.droid.wayfinder.data.DirectoryIndex
import com.droid.wayfinder.data.DropboxAccountStore
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.GooglebookEcosystem
import com.droid.wayfinder.data.OneDriveAccountStore
import com.droid.wayfinder.data.RemoteUri
import com.droid.wayfinder.data.ServerStore
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.ShortcutIconKind
import com.droid.wayfinder.data.StandardFolderLabels
import com.droid.wayfinder.data.TrashManager
import java.io.File
import java.util.Collections

/**
 * Android framework bridge for Wayfinder's dynamic app shortcuts (`ShortcutManagerCompat`).
 * Mirrors the top sidebar folder pins into the launcher / taskbar right-click menu, synchronizes
 * home-screen pinned shortcuts, and authenticates/validates incoming [AppShortcuts.ACTION_OPEN_SHORTCUT] intents.
 */
object AppShortcutSync {
    /**
     * Tracks pinned shortcut IDs disabled in this process so re-enabling works reliably even on
     * test shadows (`ShadowShortcutManager`) that do not flip `ShortcutInfo.isEnabled` on `disableShortcuts`.
     */
    private val disabledShortcutIds: MutableSet<String> = Collections.synchronizedSet(HashSet())

    internal fun clearCachedStateForTests() {
        disabledShortcutIds.clear()
    }

    fun maxShortcutCount(context: Context): Int = runCatching {
        ShortcutManagerCompat.getMaxShortcutCountPerActivity(context)
    }.getOrDefault(AppShortcuts.MAX_SHORTCUTS).coerceIn(0, AppShortcuts.MAX_SHORTCUTS)

    fun standardLabels(context: Context): StandardFolderLabels = StandardFolderLabels(
        downloads = context.getString(R.string.shortcut_downloads),
        documents = context.getString(R.string.shortcut_documents),
        pictures = context.getString(R.string.shortcut_pictures),
        music = context.getString(R.string.shortcut_music),
        movies = context.getString(R.string.shortcut_movies),
        googleDrive = context.getString(R.string.shortcut_google_drive),
        oneDrive = context.getString(R.string.shortcut_onedrive),
        dropbox = context.getString(R.string.dropbox_section),
        cloudStorage = context.getString(R.string.shortcut_cloud_storage),
        networkShare = context.getString(R.string.shortcut_network_share),
        internalStorage = context.getString(R.string.nav_internal_storage),
        linuxFiles = context.getString(R.string.palette_linux_files),
        storage = context.getString(R.string.palette_kind_storage),
    )

    @DrawableRes
    fun iconResFor(kind: ShortcutIconKind): Int = when (kind) {
        ShortcutIconKind.Downloads -> R.drawable.ic_shortcut_downloads
        ShortcutIconKind.Documents -> R.drawable.ic_shortcut_documents
        ShortcutIconKind.Pictures -> R.drawable.ic_shortcut_pictures
        ShortcutIconKind.Music -> R.drawable.ic_shortcut_music
        ShortcutIconKind.Movies -> R.drawable.ic_shortcut_movies
        ShortcutIconKind.Cloud -> R.drawable.ic_shortcut_cloud
        ShortcutIconKind.Network -> R.drawable.ic_shortcut_network
        ShortcutIconKind.Folder -> R.drawable.ic_shortcut_folder
    }

    /**
     * Builds the explicit launch intent stored inside a dynamic shortcut.
     *
     * Signs `(shortcutId, pathExtra)` with a domain-separated `HMAC-SHA256` derived from
     * [IntentGuard.token] (`EXTRA_SHORTCUT_MAC`) rather than embedding raw `IntentGuard.EXTRA_TOKEN`
     * in launcher-readable shortcut metadata.
     */
    fun buildShortcutIntent(context: Context, spec: AppShortcutSpec): Intent {
        val secretKey = IntentGuard.token(context)
        val pathExtra = spec.path.takeIf { spec.exposePathExtra }
        val mac = AppShortcuts.computeShortcutMac(secretKey, spec.id, pathExtra)
        return Intent(context, MainActivity::class.java).apply {
            action = AppShortcuts.ACTION_OPEN_SHORTCUT
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(AppShortcuts.EXTRA_SHORTCUT_ID, spec.id)
            if (pathExtra != null) {
                putExtra(AppShortcuts.EXTRA_SHORTCUT_PATH, pathExtra)
            }
            putExtra(AppShortcuts.EXTRA_SHORTCUT_MAC, mac)
        }
    }

    private fun toShortcutInfo(context: Context, spec: AppShortcutSpec): ShortcutInfoCompat =
        ShortcutInfoCompat.Builder(context, spec.id)
            .setShortLabel(spec.shortLabel)
            .setLongLabel(spec.longLabel)
            .setIcon(IconCompat.createWithResource(context, iconResFor(spec.icon)))
            .setRank(spec.rank)
            .setIntent(buildShortcutIntent(context, spec))
            .build()

    /**
     * Publishes [specs] as the app's current dynamic shortcuts, updates matching home-screen pinned
     * shortcuts (`FLAG_MATCH_PINNED`), and disables stale pinned shortcuts whose targets were deleted,
     * unmounted, or unpinned (for remote paths).
     */
    fun publish(context: Context, specs: List<AppShortcutSpec>, updateDynamic: Boolean = true): Boolean {
        val cap = maxShortcutCount(context)
        val allInfos = specs.associate { it.id to toShortcutInfo(context, it) }
        val published = if (updateDynamic) {
            val dynamicShortcuts = specs.take(cap).mapNotNull { allInfos[it.id] }
            runCatching {
                ShortcutManagerCompat.setDynamicShortcuts(context, dynamicShortcuts)
            }.getOrDefault(false)
        } else {
            true
        }
        syncPinnedHomeScreenShortcuts(context, allInfos)
        return published
    }

    internal data class PinnedShortcutEntry(
        val id: String,
        val intent: Intent?,
        val isEnabled: Boolean,
    )

    /**
     * Queries pinned home-screen shortcuts via `ShortcutManagerCompat.getShortcuts(FLAG_MATCH_PINNED)`,
     * falling back to `ShortcutManager.pinnedShortcuts` when the platform/test shadow omits `FLAG_PINNED` flags.
     */
    internal fun queryPinnedShortcuts(context: Context): List<PinnedShortcutEntry> {
        val viaCompat = runCatching {
            ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED)
                .map { PinnedShortcutEntry(it.id, it.intent, it.isEnabled) }
        }.getOrDefault(emptyList())
        if (viaCompat.isNotEmpty()) return viaCompat
        val sm = runCatching { context.getSystemService(android.content.pm.ShortcutManager::class.java) }.getOrNull()
            ?: return emptyList()
        return runCatching {
            sm.pinnedShortcuts.map { PinnedShortcutEntry(it.id, it.intent, it.isEnabled) }
        }.getOrDefault(emptyList())
    }

    private fun syncPinnedHomeScreenShortcuts(
        context: Context,
        activeById: Map<String, ShortcutInfoCompat>,
    ) {
        val pinned = queryPinnedShortcuts(context)
        if (pinned.isEmpty()) return

        val reenableIds = ArrayList<String>()
        val updates = ArrayList<ShortcutInfoCompat>()
        val staleIds = ArrayList<String>()
        for (existing in pinned) {
            val wasDisabled = !existing.isEnabled || existing.id in disabledShortcutIds
            val updated = activeById[existing.id]
            if (updated != null) {
                if (wasDisabled) reenableIds += existing.id
                updates += updated
            } else if (existing.intent?.action == AppShortcuts.ACTION_OPEN_SHORTCUT) {
                val resolves = resolveIncomingShortcut(context, existing.intent) != null
                if (resolves) {
                    if (wasDisabled) reenableIds += existing.id
                } else if (existing.isEnabled || existing.id !in disabledShortcutIds) {
                    staleIds += existing.id
                }
            }
        }
        if (reenableIds.isNotEmpty()) {
            runCatching {
                context.getSystemService(android.content.pm.ShortcutManager::class.java)?.enableShortcuts(reenableIds)
            }
            disabledShortcutIds.removeAll(reenableIds.toSet())
        }
        if (updates.isNotEmpty()) {
            runCatching { ShortcutManagerCompat.updateShortcuts(context, updates) }
        }
        if (staleIds.isNotEmpty()) {
            val msg = context.getString(R.string.shortcut_disabled_unavailable)
            runCatching { ShortcutManagerCompat.disableShortcuts(context, staleIds, msg) }
            disabledShortcutIds.addAll(staleIds)
        }
    }

    /** Disables any home-screen pinned shortcuts referencing [paths] or folders beneath them. */
    fun disablePinnedShortcutsForPaths(context: Context, paths: Collection<String>) {
        if (paths.isEmpty()) return
        val pinned = queryPinnedShortcuts(context)
        if (pinned.isEmpty()) return

        val secretKey = IntentGuard.token(context)
        val normalizedTargets = paths.map { FsPath.normalize(it) }
        val directIds = normalizedTargets.mapTo(HashSet()) { AppShortcuts.shortcutId(it, secretKey) }
        val toDisable = pinned.filter { sc ->
            if (!sc.isEnabled && sc.id in disabledShortcutIds) return@filter false
            if (sc.id in directIds) return@filter true
            val scPath = runCatching { sc.intent?.getStringExtra(AppShortcuts.EXTRA_SHORTCUT_PATH) }
                .getOrNull()?.takeIf { it.isNotBlank() }?.let { FsPath.normalize(it) }
            scPath != null && normalizedTargets.any { deleted -> FsPath.isWithin(deleted, scPath) }
        }.map { it.id }

        if (toDisable.isNotEmpty()) {
            val msg = context.getString(R.string.shortcut_disabled_unavailable)
            runCatching { ShortcutManagerCompat.disableShortcuts(context, toDisable, msg) }
            disabledShortcutIds.addAll(toDisable)
        }
    }

    internal fun defaultStandardPinPaths(primaryStorageRoot: String): List<String> =
        listOf("Download", "Documents", "Pictures", "Music", "Movies")
            .map { File(primaryStorageRoot, it) }
            .filter { it.isDirectory }
            .map { it.path }

    /** Mounted shared/removable storage roots allowed for local folder shortcuts. */
    internal fun allowedLocalStorageRoots(
        context: Context,
        primaryStorageRoot: String = runCatching { Environment.getExternalStorageDirectory().path }.getOrDefault("/storage/emulated/0"),
    ): List<String> {
        val roots = LinkedHashSet<String>()
        if (primaryStorageRoot.isNotBlank()) {
            roots += FsPath.normalize(primaryStorageRoot)
        }
        val disallowPhysicalMedia = GooglebookEcosystem.isPhysicalMediaMountDisallowed(context)
        runCatching {
            val sm = context.getSystemService(StorageManager::class.java)
            sm?.storageVolumes?.forEach { vol ->
                if (disallowPhysicalMedia && !vol.isPrimary) return@forEach
                val state = vol.state
                if (state == Environment.MEDIA_MOUNTED || state == Environment.MEDIA_MOUNTED_READ_ONLY) {
                    vol.directory?.path?.takeIf { it.isNotBlank() }?.let { roots += FsPath.normalize(it) }
                }
            }
        }
        val chromeLinux = File("/mnt/chromeos/LinuxFiles")
        if (runCatching { chromeLinux.isDirectory }.getOrDefault(false)) {
            roots += chromeLinux.path
        }
        return roots.filter { !MainActivity.isPrivateAppPath(context, it) }
    }

    /** True when [root] or any path component between [root] and [target] (inclusive) is a symbolic link. */
    internal fun hasSymlinkSegment(root: String, target: String): Boolean {
        val normRoot = FsPath.normalize(root)
        val normTarget = FsPath.normalize(target)
        if (FileInfo.isSymlink(normRoot)) return true
        if (normTarget == normRoot) return false
        val rel = normTarget.removePrefix(if (normRoot == "/") "/" else "$normRoot/")
        var cur = if (normRoot == "/") "" else normRoot
        for (segment in rel.split('/').filter { it.isNotEmpty() }) {
            cur = "$cur/$segment"
            if (FileInfo.isSymlink(cur)) return true
        }
        return false
    }

    internal fun isSafeLocalDirectory(
        context: Context,
        path: String,
        trashRoot: String? = null,
        allowedRoots: List<String> = allowedLocalStorageRoots(context),
    ): Boolean {
        if (!AppShortcuts.isSafeLocalPathSyntax(path, trashRoot)) return false
        val norm = FsPath.normalize(path)
        if (DirectoryIndex.hasRestrictedAndroidAppSegment(norm)) return false
        if (MainActivity.isPrivateAppPath(context, norm)) return false
        val matchedRoot = allowedRoots.firstOrNull { FsPath.isWithin(it, norm) } ?: return false
        if (hasSymlinkSegment(matchedRoot, norm)) return false
        val file = File(norm)
        if (!runCatching { file.isDirectory }.getOrDefault(false)) return false
        val canonicalTarget = runCatching { file.canonicalPath }.getOrNull() ?: return false
        val canonicalRoot = runCatching { File(matchedRoot).canonicalPath }.getOrNull() ?: return false
        if (!FsPath.isWithin(canonicalRoot, canonicalTarget)) return false
        if (DirectoryIndex.hasRestrictedAndroidAppSegment(canonicalTarget)) return false
        if (MainActivity.isPrivateAppPath(context, canonicalTarget)) return false
        if (TrashManager.isTrashSegmentPath(canonicalTarget) || TrashManager.isTrashSegmentPath(norm)) return false
        if (trashRoot != null) {
            val canonicalTrash = runCatching { File(trashRoot).canonicalPath }.getOrDefault(trashRoot)
            if (TrashManager.isWithinIgnoreCase(canonicalTrash, canonicalTarget) ||
                TrashManager.isWithinIgnoreCase(trashRoot, canonicalTarget)
            ) {
                return false
            }
        }
        return true
    }

    internal fun isValidRemotePin(context: Context, path: String): Boolean {
        val norm = FsPath.normalize(path)
        if (!FsPath.isRemote(norm) || norm.contains('\u0000') || FsPath.isVirtual(norm) || FsPath.isZip(norm)) {
            return false
        }
        if (RemoteUri.relOf(norm).isNotEmpty() && AppShortcuts.looksLikeRegularFileName(FsPath.name(norm))) {
            return false
        }
        return when {
            FsPath.isSaf(norm) -> Settings(context).safMounts.any { FsPath.isWithin(it.path, norm) }
            FsPath.isOneDrive(norm) -> {
                val accountId = norm.removePrefix("${RemoteUri.ONEDRIVE_SCHEME}://").substringBefore('/')
                accountId.isNotBlank() && OneDriveAccountStore(context).getAccount(accountId) != null
            }
            FsPath.isDropbox(norm) -> {
                val accountId = norm.removePrefix("${RemoteUri.DROPBOX_SCHEME}://").substringBefore('/')
                accountId.isNotBlank() && DropboxAccountStore(context).getAccount(accountId) != null
            }
            FsPath.isGdrive(norm) -> {
                val email = norm.removePrefix("${RemoteUri.GDRIVE_SCHEME}://").substringBefore('/')
                email.isNotBlank() && email.contains('@')
            }
            FsPath.isDoc(norm) -> {
                val rest = norm.removePrefix("${RemoteUri.DOC_SCHEME}://")
                val slash = rest.indexOf('/')
                if (slash <= 0 || slash >= rest.lastIndex) {
                    false
                } else {
                    val auth = rest.substring(0, slash)
                    val docId = rest.substring(slash + 1)
                    auth.isNotBlank() && docId.isNotBlank() &&
                        docId.split('/').none { it == "." || it == ".." }
                }
            }
            RemoteUri.protocolOf(norm) != null -> {
                val credKey = RemoteUri.credKeyOf(norm)
                credKey != null && ServerStore(context).saved().any { it.key == credKey && it.mounted }
            }
            else -> false
        }
    }

    /**
     * Authenticates and validates an incoming [AppShortcuts.ACTION_OPEN_SHORTCUT] intent and returns
     * its navigable folder path, or null if unauthenticated, malformed, or pointing to an unsafe/missing target.
     */
    fun resolveIncomingShortcut(
        context: Context,
        intent: Intent,
        primaryStorageRoot: String = runCatching { Environment.getExternalStorageDirectory().path }.getOrDefault("/storage/emulated/0"),
        pinnedOverride: List<String>? = null,
        allowedRootsOverride: List<String>? = null,
    ): String? {
        if (intent.action != AppShortcuts.ACTION_OPEN_SHORTCUT) return null
        val shortcutId = runCatching { intent.getStringExtra(AppShortcuts.EXTRA_SHORTCUT_ID) }.getOrNull()
        val pathExtra = runCatching { intent.getStringExtra(AppShortcuts.EXTRA_SHORTCUT_PATH) }.getOrNull()
        val presentedMac = runCatching { intent.getStringExtra(AppShortcuts.EXTRA_SHORTCUT_MAC) }.getOrNull()
        val secretKey = IntentGuard.token(context)
        val pinned = pinnedOverride ?: Settings(context).pins ?: defaultStandardPinPaths(primaryStorageRoot)
        val trashRoot = File(primaryStorageRoot, ".Wayfinder-Trash").path
        val allowedRoots = allowedRootsOverride ?: allowedLocalStorageRoots(context, primaryStorageRoot)
        return AppShortcuts.resolveTargetPath(
            secretKey = secretKey,
            shortcutId = shortcutId,
            pathExtra = pathExtra,
            presentedMac = presentedMac,
            pinnedPaths = pinned,
            trashRoot = trashRoot,
            isSafeLocalDirectory = { path -> isSafeLocalDirectory(context, path, trashRoot, allowedRoots) },
            isValidRemotePath = { path -> isValidRemotePin(context, path) },
        )
    }
}
