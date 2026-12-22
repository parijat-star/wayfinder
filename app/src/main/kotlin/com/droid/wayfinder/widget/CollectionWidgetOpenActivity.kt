// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.widget

import android.app.Activity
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
import com.droid.wayfinder.data.WidgetCollection
import com.droid.wayfinder.data.WidgetItemAction
import com.droid.wayfinder.ui.buildOpenWithSystemIntent
import java.io.File
import java.security.MessageDigest

/**
 * Non-exported trampoline activity invoked by PendingIntent taps on files/folders inside
 * a collection widget.
 *
 * - Authenticates the HMAC and verifies the item belongs to the widget's collection.
 * - Dispatches `startActivity` synchronously on this [Activity] instance inside [onCreate] and calls
 *   [finish] synchronously before `onResume()` completes (required by `Theme.NoDisplay` and required
 *   to preserve Android 14+ foreground/BAL launch tokens when Wayfinder is closed).
 * - Opens regular local files directly via Android's system viewer (`ACTION_VIEW`) without blocking
 *   `MediaStore` queries on the UI thread, falling back to Wayfinder if no viewer handles the MIME type.
 * - Routes folders, browsable archives, APKs, and remote/cloud/archive-inner files into
 *   [MainActivity] cleanly.
 */
class CollectionWidgetOpenActivity : Activity() {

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
            if (intent == null || intent.action != CollectionWidgets.ACTION_OPEN_WIDGET_ITEM) return false
            val collectionId = runCatching { intent.getStringExtra(CollectionWidgets.EXTRA_WIDGET_COLLECTION) }.getOrNull()
            val itemPath = runCatching { intent.getStringExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_PATH) }.getOrNull()
            val isDirHint = runCatching { intent.getBooleanExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_IS_DIR, false) }.getOrDefault(false)
            val mac = runCatching { intent.getStringExtra(CollectionWidgets.EXTRA_WIDGET_MAC) }.getOrNull()

            val secret = IntentGuard.token(context)
            val col = WidgetCollection.fromId(collectionId)
            val macValid = col != null && !itemPath.isNullOrBlank() && mac != null && mac.length == 64 &&
                MessageDigest.isEqual(
                    mac.toByteArray(Charsets.UTF_8),
                    CollectionWidgets.computeItemMac(secret, col.id, itemPath).toByteArray(Charsets.UTF_8),
                )

            // When storage permission was revoked, route authenticated local item taps to MainActivity's
            // storage permission grant flow instead of showing "item is no longer available".
            if (macValid && !itemPath.isNullOrEmpty() && FsPath.isLocal(itemPath) && !CollectionWidgetItemsLoader.hasStorageAccess()) {
                return launchPermissionFlowInWayfinder(context)
            }

            val marks = CollectionWidgetItemsLoader.loadMarks(context)
            val trash = CollectionWidgetItemsLoader.trashRoot()
            val action = CollectionWidgets.resolveItemTarget(
                secretKey = secret,
                collectionId = collectionId,
                itemPath = itemPath,
                presentedMac = mac,
                marks = marks,
                trashRoot = trash,
                isDirHint = isDirHint,
                isSafeLocalPath = { path -> CollectionWidgetItemsLoader.isSafeLocalPath(context, path) },
                isLocalDirectory = { path -> runCatching { File(path).isDirectory }.getOrDefault(false) },
            )
            if (action == null) {
                if (macValid && !itemPath.isNullOrEmpty() && FsPath.isLocalFile(itemPath) &&
                    CollectionWidgets.isEligibleWidgetPath(itemPath, trash) &&
                    !MainActivity.isPrivateAppPath(context, itemPath) &&
                    !File(itemPath).exists()
                ) {
                    val appCtx = context.applicationContext ?: context
                    runOnMain {
                        Toast.makeText(appCtx, appCtx.getString(R.string.widget_item_missing_toast), Toast.LENGTH_SHORT).show()
                    }
                    CollectionWidgetProvider.refreshAll(appCtx)
                }
                return false
            }

            return when (action) {
                is WidgetItemAction.OpenLocalFile -> openLocalFileOrFallback(context, collectionId.orEmpty(), action.path)
                is WidgetItemAction.OpenInWayfinder -> launchInWayfinder(
                    context = context,
                    collectionId = collectionId.orEmpty(),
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

        private fun openLocalFileOrFallback(context: Context, collectionId: String, path: String): Boolean {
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
            // Fallback: open the enclosing folder (with the file selected) in Wayfinder.
            return launchInWayfinder(context, collectionId, path, openFile = false)
        }

        private fun launchInWayfinder(
            context: Context,
            collectionId: String,
            targetPath: String,
            openFile: Boolean,
        ): Boolean {
            val mac = CollectionWidgets.computeItemMac(IntentGuard.token(context), collectionId, targetPath)
            val out = Intent(context, MainActivity::class.java).apply {
                action = CollectionWidgets.ACTION_OPEN_WIDGET_ITEM
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
                putExtra(CollectionWidgets.EXTRA_WIDGET_COLLECTION, collectionId)
                putExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_PATH, targetPath)
                putExtra(CollectionWidgets.EXTRA_WIDGET_OPEN_FILE, openFile)
                putExtra(CollectionWidgets.EXTRA_WIDGET_MAC, mac)
                data = "wayfinder-widget://open-item/${targetPath.hashCode()}".toUri()
            }
            return runCatching {
                context.startActivity(out)
                true
            }.getOrDefault(false)
        }
    }
}
