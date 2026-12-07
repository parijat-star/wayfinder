// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.net.toUri
import com.droid.wayfinder.IntentGuard
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.R
import com.droid.wayfinder.data.CollectionWidgets
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.ShortcutWidgetAction
import com.droid.wayfinder.data.ShortcutWidgets
import com.droid.wayfinder.ui.buildOpenWithSystemIntent
import java.io.File

/**
 * Non-exported trampoline activity invoked by PendingIntent taps on a 1×1 file/folder shortcut widget.
 *
 * - Authenticates the domain-separated HMAC and verifies the path matches the widget's stored config.
 * - Dispatches `startActivity` synchronously on this [Activity] instance inside [onCreate] and calls
 *   [finish] synchronously before `onResume()` completes (required by `Theme.NoDisplay` and required
 *   to preserve Android 14+ foreground/BAL launch tokens when Wayfinder is closed).
 * - Opens regular local files directly via Android's system viewer (`ACTION_VIEW`) without blocking
 *   `MediaStore` queries on the UI thread, falling back to Wayfinder if no viewer handles the MIME type.
 * - Routes folders, browsable archives, APKs, and remote items into [MainActivity] cleanly.
 */
class ShortcutWidgetOpenActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dispatchAndFinish(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dispatchAndFinish(intent)
    }

    private fun dispatchAndFinish(incoming: Intent?) {
        try {
            handleIncomingIntent(this, incoming)
        } finally {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        private fun runOnMain(block: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                block()
            } else {
                Handler(Looper.getMainLooper()).post(block)
            }
        }

        internal fun handleIncomingIntent(context: Context, intent: Intent?): Boolean {
            if (intent == null || intent.action != ShortcutWidgets.ACTION_OPEN_SHORTCUT_WIDGET) return false
            val appWidgetId = runCatching {
                intent.getIntExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            }.getOrDefault(AppWidgetManager.INVALID_APPWIDGET_ID)
            val targetPath = runCatching {
                intent.getStringExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_PATH)
            }.getOrNull()
            val presentedMac = runCatching {
                intent.getStringExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_MAC)
            }.getOrNull()

            val secret = IntentGuard.token(context)
            val storedConfig = ShortcutWidgetStore(context).load(appWidgetId)
            val trash = CollectionWidgetItemsLoader.trashRoot()
            val macValid = ShortcutWidgets.verifyWidgetMac(secret, appWidgetId, targetPath, presentedMac)

            // When storage permission was revoked, route authenticated local shortcut taps to Wayfinder's
            // storage permission grant screen instead of showing "item is no longer available".
            if (macValid && storedConfig != null && !targetPath.isNullOrBlank() &&
                FsPath.normalize(storedConfig.path) == FsPath.normalize(targetPath) &&
                FsPath.isLocal(targetPath) &&
                !CollectionWidgetItemsLoader.hasStorageAccess()
            ) {
                return launchPermissionFlowInWayfinder(context)
            }

            val action = ShortcutWidgets.resolveTarget(
                secretKey = secret,
                appWidgetId = appWidgetId,
                targetPath = targetPath,
                presentedMac = presentedMac,
                storedConfig = storedConfig,
                trashRoot = trash,
                isSafeLocalPath = { path -> CollectionWidgetItemsLoader.isSafeLocalPath(context, path) },
                isLocalDirectory = { path -> runCatching { File(path).isDirectory }.getOrDefault(false) },
            )
            if (action == null) {
                if (macValid && storedConfig != null && !targetPath.isNullOrBlank() &&
                    FsPath.normalize(storedConfig.path) == FsPath.normalize(targetPath) &&
                    FsPath.isLocalFile(targetPath) &&
                    CollectionWidgets.isEligibleWidgetPath(targetPath, trash) &&
                    !MainActivity.isPrivateAppPath(context, targetPath) &&
                    !File(targetPath).exists()
                ) {
                    val appCtx = context.applicationContext ?: context
                    runOnMain {
                        Toast.makeText(appCtx, appCtx.getString(R.string.widget_item_missing_toast), Toast.LENGTH_SHORT).show()
                    }
                    ShortcutWidgetProvider.refreshAll(appCtx)
                }
                return false
            }

            return when (action) {
                is ShortcutWidgetAction.OpenLocalFile -> openLocalFileOrFallback(context, appWidgetId, action.path)
                is ShortcutWidgetAction.OpenInWayfinder -> launchInWayfinder(
                    context = context,
                    appWidgetId = appWidgetId,
                    targetPath = action.path,
                    openFile = action.openFile,
                )
            }
        }

        private fun launchPermissionFlowInWayfinder(context: Context): Boolean {
            val out = Intent(context, MainActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
            }
            return runCatching {
                context.startActivity(out)
                true
            }.getOrDefault(false)
        }

        private fun openLocalFileOrFallback(context: Context, appWidgetId: Int, path: String): Boolean {
            val viewIntent = runCatching {
                buildOpenWithSystemIntent(
                    ctx = context,
                    path = path,
                    allowSyncLookup = false,
                )?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }.getOrNull()
            if (viewIntent != null) {
                val opened = runCatching {
                    context.startActivity(viewIntent)
                    true
                }.getOrDefault(false)
                if (opened) return true
            }
            return launchInWayfinder(context, appWidgetId, path, openFile = false)
        }

        private fun launchInWayfinder(
            context: Context,
            appWidgetId: Int,
            targetPath: String,
            openFile: Boolean,
        ): Boolean {
            val normPath = FsPath.normalize(targetPath)
            val mac = ShortcutWidgets.computeWidgetMac(IntentGuard.token(context), appWidgetId, normPath)
            val out = Intent(context, MainActivity::class.java).apply {
                action = ShortcutWidgets.ACTION_OPEN_SHORTCUT_WIDGET
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
                putExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_ID, appWidgetId)
                putExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_PATH, normPath)
                putExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_OPEN_FILE, openFile)
                putExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_MAC, mac)
                data = "wayfinder-shortcut-widget://open-target/$appWidgetId".toUri()
            }
            return runCatching {
                context.startActivity(out)
                true
            }.getOrDefault(false)
        }
    }
}
