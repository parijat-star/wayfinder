// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import com.droid.wayfinder.data.AppShortcuts
import com.droid.wayfinder.data.BooklightAppSearch
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.LocalUriResolver
import com.droid.wayfinder.data.SafFileSystem
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.SystemDocumentsBridge
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.hasSelfReadUriGrant
import com.droid.wayfinder.ui.openWithSystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * Zero-chrome, invisible trampoline activity (`Theme.Wayfinder.Trampoline`, `taskAffinity=""`,
 * `excludeFromRecents="true"`, `noHistory="true"`) that opens authenticated Booklight file results
 * directly in their viewer app without spawning or focusing a Wayfinder browser window.
 *
 * Folders, browsable local archives (`.zip`, `.tar.gz`, `.tgz`, `.tar`), APKs, "Show in folder"
 * (`reveal = true`), and remote downloads requiring progress UI are forwarded seamlessly to [MainActivity].
 */
class BooklightOpenActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BooklightDirectOpener.suppressWindowTransitions(this)
        if (savedInstanceState != null) {
            BooklightDirectOpener.finishTrampoline(this)
            return
        }
        BooklightDirectOpener.handleFromTrampolineActivity(this, intent, scope)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

internal object BooklightDirectOpener {

    /**
     * Early `MainActivity.onCreate()` fast path so Booklight builds targeting `MainActivity` with
     * `reveal = false` launch regular files directly and finish before Compose or [BrowserViewModel]
     * ever mounts a desktop Wayfinder window.
     */
    fun tryHandleFromMainActivity(activity: MainActivity, rawIntent: Intent?): Boolean {
        if (rawIntent == null || rawIntent.action != BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM) {
            return false
        }
        if (MainActivity.isPickerActivityIntent(rawIntent) || !MainActivity.hasAccessNow(activity)) {
            return false
        }
        val clean = runCatching { IntentGuard.sanitize(activity, Intent(rawIntent)) }.getOrNull() ?: return false
        val resolved = runCatching { BooklightAppSearchSync.resolveIncomingLaunch(activity, clean) }.getOrNull()
            ?: return false
        if (resolved.revealInFolder) return false

        val primaryRoot = primaryStorageRoot()
        val norm = localizeTargetPath(resolved.path, primaryRoot)
        val leaf = FsPath.name(norm)
        if (MainActivity.isApkName(leaf)) return false

        if (FsPath.isLocalFile(norm)) {
            if (MainActivity.isSupportedArchiveName(leaf)) return false
            if (FileInfo.isSymlink(norm) ||
                MainActivity.isPrivateAppPath(activity, norm) ||
                !FileInfo.isRegularFileNoFollow(norm)
            ) {
                return false
            }
            suppressWindowTransitions(activity)
            runCatching { activity.window?.setBackgroundDrawableResource(android.R.color.transparent) }
            if (!LocalUriResolver.anyMayResolveExternalLocalUri(activity, listOf(norm)) &&
                isDirectlyServableByFileProvider(activity, norm)
            ) {
                openWithSystem(activity, norm, chooser = false, preferredUri = null, addNewTaskFlag = true)
                finishTrampoline(activity)
                return true
            }
            handoffToInvisibleTrampoline(activity, rawIntent)
            return true
        }

        if ((FsPath.isSaf(norm) || FsPath.isDoc(norm)) && AppShortcuts.looksLikeRegularFileName(leaf)) {
            suppressWindowTransitions(activity)
            runCatching { activity.window?.setBackgroundDrawableResource(android.R.color.transparent) }
            handoffToInvisibleTrampoline(activity, rawIntent)
            return true
        }
        return false
    }

    fun handleFromTrampolineActivity(activity: Activity, rawIntent: Intent?, scope: CoroutineScope) {
        if (rawIntent == null || rawIntent.action != BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM) {
            finishTrampoline(activity)
            return
        }
        val clean = runCatching { IntentGuard.sanitize(activity, Intent(rawIntent)) }.getOrNull()
        val resolved = clean?.let { runCatching { BooklightAppSearchSync.resolveIncomingLaunch(activity, it) }.getOrNull() }
        if (resolved == null) {
            finishTrampoline(activity)
            return
        }
        if (!MainActivity.hasAccessNow(activity) || resolved.revealInFolder) {
            forwardToMainActivity(activity, resolved.path, revealInFolder = resolved.revealInFolder)
            return
        }

        val primaryRoot = primaryStorageRoot()
        val norm = localizeTargetPath(resolved.path, primaryRoot)
        val leaf = FsPath.name(norm)
        if (MainActivity.isApkName(leaf)) {
            forwardToMainActivity(activity, resolved.path, revealInFolder = false)
            return
        }

        if (FsPath.isLocalFile(norm)) {
            if (MainActivity.isSupportedArchiveName(leaf) ||
                FileInfo.isSymlink(norm) ||
                MainActivity.isPrivateAppPath(activity, norm) ||
                !FileInfo.isRegularFileNoFollow(norm)
            ) {
                forwardToMainActivity(activity, resolved.path, revealInFolder = false)
                return
            }
            if (!LocalUriResolver.anyMayResolveExternalLocalUri(activity, listOf(norm)) &&
                isDirectlyServableByFileProvider(activity, norm)
            ) {
                openWithSystem(activity, norm, chooser = false, preferredUri = null, addNewTaskFlag = true)
                finishTrampoline(activity)
                return
            }
            val appCtx = activity.applicationContext ?: activity
            scope.launch {
                try {
                    val resolvedTarget = withContext(Dispatchers.IO) {
                        val preferred = LocalUriResolver.resolvePreferredLocalUri(
                            ctx = appCtx,
                            path = norm,
                            primaryStorageRoot = primaryRoot,
                            allowScan = true,
                        )
                        when {
                            preferred != null -> norm to preferred
                            isDirectlyServableByFileProvider(appCtx, norm) -> norm to null
                            else -> stageLocalExternalFile(appCtx, norm, leaf)?.let { it to null }
                        }
                    }
                    if (resolvedTarget != null) {
                        openWithSystem(
                            ctx = activity,
                            path = resolvedTarget.first,
                            chooser = false,
                            preferredUri = resolvedTarget.second,
                            addNewTaskFlag = true,
                        )
                    } else {
                        forwardToMainActivity(activity, resolved.path, revealInFolder = false)
                        return@launch
                    }
                } finally {
                    if (!activity.isFinishing) {
                        finishTrampoline(activity)
                    }
                }
            }
            return
        }

        if ((FsPath.isSaf(norm) || FsPath.isDoc(norm)) && AppShortcuts.looksLikeRegularFileName(leaf)) {
            val appCtx = activity.applicationContext ?: activity
            scope.launch {
                val directUri = withContext(Dispatchers.IO) {
                    resolveDirectSafOrDocFileUri(appCtx, norm)
                }
                if (directUri != null) {
                    openWithSystem(
                        ctx = activity,
                        path = norm,
                        chooser = false,
                        preferredUri = directUri,
                        addNewTaskFlag = true,
                    )
                    finishTrampoline(activity)
                } else {
                    forwardToMainActivity(activity, resolved.path, revealInFolder = false)
                }
            }
            return
        }

        forwardToMainActivity(activity, resolved.path, revealInFolder = false)
    }

    private fun handoffToInvisibleTrampoline(activity: Activity, rawIntent: Intent) {
        val handoff = Intent(rawIntent)
            .setClass(activity, BooklightOpenActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        activity.startActivity(handoff)
        finishTrampoline(activity)
    }

    private fun forwardToMainActivity(activity: Activity, targetPath: String, revealInFolder: Boolean) {
        val out = Intent(activity, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(BrowserViewModel.EXTRA_PATH, targetPath)
            .putExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, true)
            .apply {
                if (revealInFolder) {
                    putExtra(BrowserViewModel.EXTRA_BOOKLIGHT_REVEAL, true)
                } else {
                    putExtra(BrowserViewModel.EXTRA_OPEN_DIRECT_TARGET, targetPath)
                }
            }
        IntentGuard.sign(activity, out)
        activity.startActivity(out)
        finishTrampoline(activity)
    }

    fun suppressWindowTransitions(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, 0, 0)
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            activity.overridePendingTransition(0, 0)
        }
    }

    fun finishTrampoline(activity: Activity) {
        if (activity.isTaskRoot) {
            runCatching { activity.finishAndRemoveTask() }.onFailure { activity.finish() }
        } else {
            activity.finish()
        }
        suppressWindowTransitions(activity)
    }

    private fun primaryStorageRoot(): String =
        runCatching { Environment.getExternalStorageDirectory().path }.getOrDefault("/storage/emulated/0")

    private fun localizeTargetPath(rawPath: String, primaryRoot: String): String {
        val norm = FsPath.normalize(rawPath)
        if (!FsPath.isDoc(norm)) return norm
        val docId = norm.removePrefix("doc://").substringAfter('/', "")
        return SystemDocumentsBridge.localPathForRelativeDocId(docId, primaryRoot) ?: norm
    }

    internal fun isDirectlyServableByFileProvider(ctx: Context, path: String): Boolean {
        if (!FsPath.isLocalFile(path) || FileInfo.isSymlink(path) || MainActivity.isPrivateAppPath(ctx, path)) {
            return false
        }
        val target = runCatching { File(path).canonicalPath }.getOrDefault(FsPath.normalize(path))
        val configuredRoots = listOfNotNull(
            runCatching { Environment.getExternalStorageDirectory().canonicalPath }.getOrNull() ?: primaryStorageRoot(),
            runCatching { ctx.getExternalFilesDir(null)?.canonicalPath }.getOrNull(),
        )
        return configuredRoots.any { root -> FsPath.isWithin(root, target) }
    }

    private fun stageLocalExternalFile(ctx: Context, srcPath: String, leaf: String): String? = runCatching {
        if (FileInfo.isSymlink(srcPath) || !FileInfo.isRegularFileNoFollow(srcPath)) return null
        val key = MessageDigest.getInstance("SHA-256")
            .digest(srcPath.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
        val safeName = FileInfo.sanitizeFileName(leaf.ifBlank { "file" }, "file")
        val dstDir = File(ctx.cacheDir, "remote-open/$key").apply { mkdirs() }
        val dstFile = File(dstDir, safeName)
        File(srcPath).inputStream().use { inp ->
            dstFile.outputStream().use { out -> inp.copyTo(out) }
        }
        dstFile.setWritable(false, false)
        dstFile.path
    }.getOrNull()

    private fun resolveDirectSafOrDocFileUri(ctx: Context, path: String): Uri? {
        val docUri = when {
            FsPath.isSaf(path) -> SafFileSystem(ctx) { Settings(ctx).safMounts }.documentUriOf(path)
            FsPath.isDoc(path) -> SystemDocumentsBridge.toDocumentsContractUri(path, tree = false)
            else -> null
        } ?: return null
        if (!hasSelfReadUriGrant(ctx, docUri)) return null
        val mime = runCatching {
            ctx.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
            }
        }.getOrNull()
        if (mime == DocumentsContract.Document.MIME_TYPE_DIR || mime == "resource/folder") return null
        return docUri
    }
}
