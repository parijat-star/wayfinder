// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.TransactionTooLargeException
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.droid.wayfinder.IntentGuard
import com.droid.wayfinder.R
import com.droid.wayfinder.data.CollectionWidgets
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.ShortcutWidgetConfig
import com.droid.wayfinder.data.ShortcutWidgets
import com.droid.wayfinder.data.WidgetFileItem
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Home-screen 1×1 AppWidgetProvider that pins a direct shortcut to any user-chosen file or folder.
 *
 * Clicking a pinned file opens it directly with Android's system viewer (or Wayfinder for archives,
 * APKs, and remote files); clicking a pinned folder opens that folder inside Wayfinder.
 */
class ShortcutWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val appCtx = context.applicationContext ?: context
        val idsCopy = appWidgetIds.copyOf()
        runAsyncBroadcast {
            val mgr = AppWidgetManager.getInstance(appCtx) ?: appWidgetManager
            for (appWidgetId in idsCopy) {
                updateWidget(appCtx, mgr, appWidgetId)
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        val appCtx = context.applicationContext ?: context
        val optsCopy = Bundle(newOptions)
        runAsyncBroadcast {
            val mgr = AppWidgetManager.getInstance(appCtx) ?: appWidgetManager
            updateWidget(appCtx, mgr, appWidgetId, optsCopy)
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        ShortcutWidgetStore(context).delete(appWidgetIds)
    }

    override fun onRestored(context: Context, oldWidgetIds: IntArray, newWidgetIds: IntArray) {
        super.onRestored(context, oldWidgetIds, newWidgetIds)
        val appCtx = context.applicationContext ?: context
        ShortcutWidgetStore(appCtx).migrate(oldWidgetIds, newWidgetIds)
        val idsCopy = newWidgetIds.copyOf()
        runAsyncBroadcast {
            val mgr = AppWidgetManager.getInstance(appCtx) ?: return@runAsyncBroadcast
            for (newId in idsCopy) {
                updateWidget(appCtx, mgr, newId)
            }
        }
    }

    private fun runAsyncBroadcast(work: () -> Unit) {
        val pendingResult = runCatching { goAsync() }.getOrNull()
        activeExecutor().execute {
            try {
                work()
            } finally {
                runCatching { pendingResult?.finish() }
            }
        }
    }

    companion object {
        private val defaultBroadcastExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "wayfinder-shortcut-widget-updater").apply { isDaemon = true }
        }

        private val defaultRefreshExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "wayfinder-shortcut-widget-refresher").apply { isDaemon = true }
        }

        private val refreshPending = AtomicBoolean(false)

        @Volatile
        internal var updateExecutorOverride: Executor? = null

        private fun activeExecutor(): Executor = updateExecutorOverride ?: defaultBroadcastExecutor

        private fun activeRefreshExecutor(): Executor = updateExecutorOverride ?: defaultRefreshExecutor

        /** Enqueues a single 1×1 shortcut widget update on the serialized off-main-thread updater. */
        fun enqueueUpdate(context: Context, appWidgetId: Int, options: Bundle? = null) {
            if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
            val appCtx = context.applicationContext ?: context
            val optsCopy = options?.let { Bundle(it) }
            activeExecutor().execute {
                runCatching {
                    val mgr = AppWidgetManager.getInstance(appCtx) ?: return@runCatching
                    updateWidget(appCtx, mgr, appWidgetId, optsCopy)
                }
            }
        }

        /** Updates a single placed 1×1 shortcut widget synchronously (intended for background threads). */
        @JvmOverloads
        fun updateWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            options: Bundle? = null,
            updater: (AppWidgetManager, Int, RemoteViews) -> Unit = { mgr, id, rv -> mgr.updateAppWidget(id, rv) },
        ) {
            if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
            val appCtx = context.applicationContext ?: context
            val config = ShortcutWidgetStore(appCtx).load(appWidgetId)
            val opts = options ?: runCatching { appWidgetManager.getAppWidgetOptions(appWidgetId) }.getOrNull()
            val heightDp = opts?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 64)?.takeIf { it > 0 } ?: 64

            if (config == null) {
                runCatching {
                    updater(appWidgetManager, appWidgetId, buildUnconfiguredRemoteViews(appCtx, appWidgetId))
                }
                return
            }

            val hasAccess = CollectionWidgetItemsLoader.hasStorageAccess()
            val normPath = FsPath.normalize(config.path)
            val isLocal = FsPath.isLocalFile(normPath)
            val archiveOuter = FsPath.zipSplit(normPath)?.first
            val safeExists = when {
                isLocal -> hasAccess && CollectionWidgetItemsLoader.isSafeLocalPath(appCtx, normPath)
                archiveOuter != null -> hasAccess && CollectionWidgetItemsLoader.isSafeLocalPath(appCtx, archiveOuter)
                else -> true
            }
            val isAvailable = when {
                !hasAccess && (isLocal || archiveOuter != null) -> true
                else -> safeExists
            }
            val actualIsDir = if (isLocal && safeExists) {
                runCatching { File(normPath).isDirectory }.getOrDefault(config.isDir)
            } else {
                config.isDir
            }
            val fileName = FsPath.name(normPath)
            val fileKind = if (actualIsDir) FileKind.Folder else FileKind.fromName(fileName)
            val thumbnail = if (isLocal && safeExists && !actualIsDir && CollectionWidgets.isDecodableThumbnailName(fileName, isDir = false)) {
                val density = appCtx.resources.displayMetrics.density.coerceAtLeast(1f)
                val thumbPx = (48f * density).toInt().coerceIn(64, 128)
                val cornerPx = 8f * density
                val item = WidgetFileItem(
                    path = normPath,
                    name = fileName,
                    isDir = false,
                    kind = fileKind,
                    size = 0L,
                    modified = 0L,
                    subtitle = "",
                    isRemote = false,
                    isArchive = false,
                    isApk = false,
                    canThumbnail = true,
                )
                CollectionWidgetItemsLoader.decodeThumbnail(appCtx, item, thumbPx, thumbPx, cornerPx)
            } else {
                null
            }
            val resolvedConfig = config.copy(isDir = actualIsDir)
            val views = buildRemoteViews(
                context = appCtx,
                appWidgetId = appWidgetId,
                config = resolvedConfig,
                thumbnail = thumbnail,
                fileKind = fileKind,
                heightDp = heightDp,
                isAvailable = isAvailable,
            )

            try {
                updater(appWidgetManager, appWidgetId, views)
            } catch (t: Throwable) {
                if (CollectionWidgetProvider.isRemoteViewsPayloadOrMemoryExceeded(t) && thumbnail != null) {
                    val fallbackViews = buildRemoteViews(
                        context = appCtx,
                        appWidgetId = appWidgetId,
                        config = resolvedConfig,
                        thumbnail = null,
                        fileKind = fileKind,
                        heightDp = heightDp,
                        isAvailable = isAvailable,
                    )
                    runCatching { updater(appWidgetManager, appWidgetId, fallbackViews) }
                }
            }
        }

        /**
         * Refreshes all placed Wayfinder 1×1 file/folder shortcut widgets off the main thread,
         * coalescing duplicate refresh bursts onto a dedicated worker.
         */
        fun refreshAll(context: Context) {
            val appCtx = context.applicationContext ?: context
            if (!refreshPending.compareAndSet(false, true)) return
            activeRefreshExecutor().execute {
                try {
                    do {
                        refreshPending.set(false)
                        runCatching {
                            val mgr = AppWidgetManager.getInstance(appCtx) ?: return@runCatching
                            val ids = mgr.getAppWidgetIds(ComponentName(appCtx, ShortcutWidgetProvider::class.java))
                            for (id in ids) {
                                updateWidget(appCtx, mgr, id)
                            }
                        }
                    } while (refreshPending.compareAndSet(true, false))
                } finally {
                    refreshPending.set(false)
                }
            }
        }

        /** Builds the 1×1 [RemoteViews] tile for a configured file or folder shortcut. */
        fun buildRemoteViews(
            context: Context,
            appWidgetId: Int,
            config: ShortcutWidgetConfig,
            thumbnail: Bitmap? = null,
            fileKind: FileKind = if (config.isDir) FileKind.Folder else FileKind.fromName(FsPath.name(config.path)),
            heightDp: Int = 64,
            isAvailable: Boolean = true,
        ): RemoteViews {
            val rv = RemoteViews(context.packageName, R.layout.widget_shortcut)
            val displayLabel = config.resolvedLabel()
            rv.setTextViewText(R.id.widget_shortcut_label, displayLabel)
            rv.setInt(R.id.widget_shortcut_label, "setMaxLines", if (heightDp >= 96) 2 else 1)
            rv.setTextColor(
                R.id.widget_shortcut_label,
                ContextCompat.getColor(
                    context,
                    if (isAvailable) R.color.widget_on_surface else R.color.widget_on_surface_variant,
                ),
            )

            if (thumbnail != null && isAvailable) {
                rv.setImageViewBitmap(R.id.widget_shortcut_thumb, thumbnail)
                rv.setViewVisibility(R.id.widget_shortcut_thumb, View.VISIBLE)
                rv.setViewVisibility(R.id.widget_shortcut_icon, View.GONE)
                rv.setViewVisibility(
                    R.id.widget_shortcut_video_badge,
                    if (fileKind == FileKind.Video) View.VISIBLE else View.GONE,
                )
            } else {
                rv.setViewVisibility(R.id.widget_shortcut_thumb, View.GONE)
                rv.setViewVisibility(R.id.widget_shortcut_icon, View.VISIBLE)
                rv.setViewVisibility(R.id.widget_shortcut_video_badge, View.GONE)
                rv.setImageViewResource(R.id.widget_shortcut_icon, CollectionWidgetItemsLoader.iconResFor(fileKind))
                rv.setInt(
                    R.id.widget_shortcut_icon,
                    "setColorFilter",
                    CollectionWidgetItemsLoader.tintColorFor(context, fileKind),
                )
                rv.setInt(R.id.widget_shortcut_icon, "setImageAlpha", if (isAvailable) 255 else 110)
            }

            val contentDesc = when {
                !isAvailable -> context.getString(R.string.widget_shortcut_unavailable_desc, displayLabel)
                config.isDir -> context.getString(R.string.widget_shortcut_open_folder_desc, displayLabel)
                else -> context.getString(R.string.widget_shortcut_open_file_desc, displayLabel)
            }
            rv.setContentDescription(R.id.widget_shortcut_root, contentDesc)
            rv.setOnClickPendingIntent(
                R.id.widget_shortcut_root,
                buildOpenShortcutPendingIntent(context, appWidgetId, config.path),
            )
            return rv
        }

        private fun buildUnconfiguredRemoteViews(context: Context, appWidgetId: Int): RemoteViews {
            val rv = RemoteViews(context.packageName, R.layout.widget_shortcut)
            val label = context.getString(R.string.widget_shortcut_label)
            rv.setTextViewText(R.id.widget_shortcut_label, label)
            rv.setViewVisibility(R.id.widget_shortcut_thumb, View.GONE)
            rv.setViewVisibility(R.id.widget_shortcut_icon, View.VISIBLE)
            rv.setViewVisibility(R.id.widget_shortcut_video_badge, View.GONE)
            rv.setImageViewResource(R.id.widget_shortcut_icon, R.drawable.ic_widget_file_folder)
            rv.setInt(
                R.id.widget_shortcut_icon,
                "setColorFilter",
                CollectionWidgetItemsLoader.tintColorFor(context, FileKind.Folder),
            )
            rv.setContentDescription(R.id.widget_shortcut_root, label)
            val configIntent = Intent(context, ShortcutWidgetConfigureActivity::class.java).apply {
                action = AppWidgetManager.ACTION_APPWIDGET_CONFIGURE
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                data = "wayfinder-shortcut-widget://configure/$appWidgetId".toUri()
            }
            val pi = PendingIntent.getActivity(
                context,
                appWidgetId * 8 + 7,
                configIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            rv.setOnClickPendingIntent(R.id.widget_shortcut_root, pi)
            return rv
        }

        /** Authenticated explicit launch intent targeting [ShortcutWidgetOpenActivity] for [appWidgetId]. */
        fun buildOpenShortcutIntent(context: Context, appWidgetId: Int, targetPath: String): Intent {
            val normPath = FsPath.normalize(targetPath)
            val mac = ShortcutWidgets.computeWidgetMac(IntentGuard.token(context), appWidgetId, normPath)
            return Intent(context, ShortcutWidgetOpenActivity::class.java).apply {
                action = ShortcutWidgets.ACTION_OPEN_SHORTCUT_WIDGET
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_ID, appWidgetId)
                putExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_PATH, normPath)
                putExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_MAC, mac)
                data = "wayfinder-shortcut-widget://open/$appWidgetId".toUri()
            }
        }

        private fun buildOpenShortcutPendingIntent(
            context: Context,
            appWidgetId: Int,
            targetPath: String,
        ): PendingIntent = PendingIntent.getActivity(
            context,
            appWidgetId * 8 + 6,
            buildOpenShortcutIntent(context, appWidgetId, targetPath),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
