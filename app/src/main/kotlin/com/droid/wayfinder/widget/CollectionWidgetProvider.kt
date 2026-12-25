// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.TransactionTooLargeException
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.droid.wayfinder.IntentGuard
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.R
import com.droid.wayfinder.data.CollectionWidgets
import com.droid.wayfinder.data.WidgetCollection
import com.droid.wayfinder.data.WidgetConfig
import com.droid.wayfinder.data.WidgetFileItem
import com.droid.wayfinder.data.WidgetViewMode
import com.droid.wayfinder.ui.formatLocalizedNumber
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Home-screen AppWidgetProvider for Wayfinder's configurable Starred & Color-Tag collections.
 *
 * Uses a single unified layout (`widget_collection.xml`) with distinct GridView and ListView IDs,
 * explicit idempotent Grid/List header buttons, serialized off-main-thread updates, and atomic
 * inline [RemoteViews.RemoteCollectionItems] on Android 12+ (API 31+) so switching Grid ↔ List
 * updates in-place with zero root re-inflation races, flashes, or reverts.
 */
class CollectionWidgetProvider : AppWidgetProvider() {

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
        CollectionWidgetStore(context).delete(appWidgetIds)
    }

    override fun onRestored(context: Context, oldWidgetIds: IntArray, newWidgetIds: IntArray) {
        super.onRestored(context, oldWidgetIds, newWidgetIds)
        val appCtx = context.applicationContext ?: context
        CollectionWidgetStore(appCtx).migrate(oldWidgetIds, newWidgetIds)
        val idsCopy = newWidgetIds.copyOf()
        runAsyncBroadcast {
            val mgr = AppWidgetManager.getInstance(appCtx) ?: return@runAsyncBroadcast
            for (newId in idsCopy) {
                updateWidget(appCtx, mgr, newId)
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action == CollectionWidgets.ACTION_SET_VIEW_MODE || action == CollectionWidgets.ACTION_TOGGLE_VIEW_MODE) {
            val appCtx = context.applicationContext ?: context
            val appWidgetId = runCatching {
                intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            }.getOrDefault(AppWidgetManager.INVALID_APPWIDGET_ID)
            val presentedMac = runCatching {
                intent.getStringExtra(CollectionWidgets.EXTRA_WIDGET_MAC)
            }.getOrNull()
            if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return

            val mgr = runCatching { AppWidgetManager.getInstance(appCtx) }.getOrNull() ?: return
            val knownIds = runCatching {
                mgr.getAppWidgetIds(ComponentName(appCtx, CollectionWidgetProvider::class.java))
            }.getOrDefault(IntArray(0))
            if (knownIds.isNotEmpty() && appWidgetId !in knownIds) return

            val store = CollectionWidgetStore(appCtx)
            if (action == CollectionWidgets.ACTION_SET_VIEW_MODE) {
                val rawMode = runCatching {
                    intent.getStringExtra(CollectionWidgets.EXTRA_TARGET_VIEW_MODE)
                }.getOrNull()
                val targetMode = CollectionWidgets.resolveSetViewModeTarget(
                    secretKey = IntentGuard.token(appCtx),
                    appWidgetId = appWidgetId,
                    rawTargetMode = rawMode,
                    presentedMac = presentedMac,
                ) ?: return
                store.setViewMode(appWidgetId, targetMode)
            } else {
                if (!CollectionWidgets.verifyToggleMac(IntentGuard.token(appCtx), appWidgetId, presentedMac)) return
                store.toggleViewMode(appWidgetId)
            }

            runAsyncBroadcast {
                updateWidget(appCtx, mgr, appWidgetId)
            }
            return
        }
        super.onReceive(context, intent)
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
            Thread(runnable, "wayfinder-widget-updater").apply { isDaemon = true }
        }

        private val defaultRefreshExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "wayfinder-widget-refresher").apply { isDaemon = true }
        }

        private val refreshPending = AtomicBoolean(false)

        @Volatile
        internal var updateExecutorOverride: Executor? = null

        private fun activeExecutor(): Executor = updateExecutorOverride ?: defaultBroadcastExecutor

        private fun activeRefreshExecutor(): Executor = updateExecutorOverride ?: defaultRefreshExecutor

        internal fun isTransactionTooLarge(t: Throwable): Boolean =
            generateSequence(t) { it.cause }.any { it is TransactionTooLargeException }

        /**
         * Matches Binder parcel overflow ([TransactionTooLargeException]) and Android 17+'s
         * strict widget bitmap memory cap ([IllegalArgumentException] from `AppWidgetServiceImpl.checkBitmapMemory`,
         * whose message reports `"RemoteViews for widget update exceeds maximum bitmap memory usage"`),
         * while avoiding masking unrelated [IllegalArgumentException] bugs during widget updates.
         */
        internal fun isRemoteViewsPayloadOrMemoryExceeded(t: Throwable): Boolean =
            generateSequence(t) { it.cause }.any { cause ->
                cause is TransactionTooLargeException ||
                    (cause is IllegalArgumentException && isRemoteViewsBitmapMemoryMessage(cause.message))
            }

        private fun isRemoteViewsBitmapMemoryMessage(message: String?): Boolean {
            if (message.isNullOrBlank()) return false
            return message.contains("bitmap", ignoreCase = true) ||
                message.contains("memory", ignoreCase = true) ||
                (message.contains("RemoteViews", ignoreCase = true) && message.contains("exceed", ignoreCase = true))
        }

        fun collectionDisplayName(context: Context, collection: WidgetCollection): String {
            val tag = collection.colorTag
            return if (tag == null) {
                context.getString(R.string.nav_starred)
            } else {
                CollectionWidgetItemsLoader.localizedLabel(context, tag)
            }
        }

        /** Enqueues a single widget update onto the serialized off-main-thread widget updater. */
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

        /** Updates a single placed widget instance synchronously (intended for background worker threads). */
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
            val config = CollectionWidgetStore(appCtx).loadOrDefault(appWidgetId)
            val hasAccess = CollectionWidgetItemsLoader.hasStorageAccess()
            val items = if (hasAccess) {
                CollectionWidgetItemsLoader.loadItems(appCtx, config.collection)
            } else {
                emptyList()
            }
            val opts = options ?: runCatching { appWidgetManager.getAppWidgetOptions(appWidgetId) }.getOrNull()
            val widthDp = opts?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 320)?.takeIf { it > 0 } ?: 320

            val views = buildRemoteViews(
                context = appCtx,
                appWidgetId = appWidgetId,
                config = config,
                items = items,
                itemCount = items.size,
                widthDp = widthDp,
                hasStorageAccess = hasAccess,
                allowBitmaps = true,
            )
            val updated = try {
                updater(appWidgetManager, appWidgetId, views)
                true
            } catch (t: Throwable) {
                if (isRemoteViewsPayloadOrMemoryExceeded(t)) {
                    val fallbackViews = buildRemoteViews(
                        context = appCtx,
                        appWidgetId = appWidgetId,
                        config = config,
                        items = items,
                        itemCount = items.size,
                        widthDp = widthDp,
                        hasStorageAccess = hasAccess,
                        allowBitmaps = false,
                    )
                    runCatching {
                        updater(appWidgetManager, appWidgetId, fallbackViews)
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }
            }
            if (updated && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                val activeCollectionViewId = when (config.viewMode) {
                    WidgetViewMode.Grid -> R.id.widget_grid_view
                    WidgetViewMode.List -> R.id.widget_list_view
                }
                runCatching {
                    @Suppress("DEPRECATION")
                    appWidgetManager.notifyAppWidgetViewDataChanged(appWidgetId, activeCollectionViewId)
                }
            }
        }

        /**
         * Refreshes all placed Wayfinder collection widgets on a dedicated background worker,
         * coalescing back-to-back refresh bursts so app mutations never queue behind or starve
         * `BroadcastReceiver.goAsync()` callbacks.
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
                            val ids = mgr.getAppWidgetIds(ComponentName(appCtx, CollectionWidgetProvider::class.java))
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

        /** Builds the complete unified [RemoteViews] hierarchy for [appWidgetId] in Grid or List mode. */
        fun buildRemoteViews(
            context: Context,
            appWidgetId: Int,
            config: WidgetConfig,
            items: List<WidgetFileItem> = emptyList(),
            itemCount: Int = items.size,
            widthDp: Int = 320,
            hasStorageAccess: Boolean = true,
            allowBitmaps: Boolean = true,
        ): RemoteViews {
            val rv = RemoteViews(context.packageName, R.layout.widget_collection)
            val title = collectionDisplayName(context, config.collection)
            rv.setTextViewText(R.id.widget_collection_title, title)
            rv.setContentDescription(
                R.id.widget_header_collection,
                context.getString(R.string.widget_open_collection_desc, title),
            )

            // Header badge: golden star for Starred, tinted color dot for ColorTag collections.
            val tag = config.collection.colorTag
            if (tag == null) {
                val starColor = ContextCompat.getColor(context, R.color.widget_star_accent)
                rv.setImageViewResource(R.id.widget_collection_badge, R.drawable.ic_widget_star)
                rv.setInt(R.id.widget_collection_badge, "setColorFilter", starColor)
                rv.setImageViewResource(R.id.widget_empty_icon, R.drawable.ic_widget_star)
                rv.setInt(R.id.widget_empty_icon, "setColorFilter", starColor)
            } else {
                val dotColor = tag.argb.toInt()
                rv.setImageViewResource(R.id.widget_collection_badge, R.drawable.ic_widget_tag_dot)
                rv.setInt(R.id.widget_collection_badge, "setColorFilter", dotColor)
                rv.setImageViewResource(R.id.widget_empty_icon, R.drawable.ic_widget_tag_dot)
                rv.setInt(R.id.widget_empty_icon, "setColorFilter", dotColor)
            }

            val effectiveCount = maxOf(itemCount, items.size)
            if (effectiveCount > 0 && widthDp >= 200) {
                rv.setTextViewText(R.id.widget_collection_count, formatLocalizedNumber(effectiveCount.toLong()))
                rv.setViewVisibility(R.id.widget_collection_count, View.VISIBLE)
            } else {
                rv.setViewVisibility(R.id.widget_collection_count, View.GONE)
            }

            // Explicit, idempotent view-mode buttons: each button has a fixed icon and fixed target mode.
            val isGrid = config.viewMode == WidgetViewMode.Grid
            rv.setViewVisibility(R.id.widget_switch_to_list_button, if (isGrid) View.VISIBLE else View.GONE)
            rv.setViewVisibility(R.id.widget_switch_to_grid_button, if (isGrid) View.GONE else View.VISIBLE)
            rv.setOnClickPendingIntent(
                R.id.widget_switch_to_list_button,
                buildSetViewModePendingIntent(context, appWidgetId, WidgetViewMode.List),
            )
            rv.setOnClickPendingIntent(
                R.id.widget_switch_to_grid_button,
                buildSetViewModePendingIntent(context, appWidgetId, WidgetViewMode.Grid),
            )

            // Header click opens the collection in Wayfinder.
            val openCollectionPending = buildOpenCollectionPendingIntent(context, appWidgetId, config.collection)
            rv.setOnClickPendingIntent(R.id.widget_header_collection, openCollectionPending)

            // Empty / permission-needed view (also opens Wayfinder on tap).
            if (!hasStorageAccess) {
                rv.setTextViewText(R.id.widget_empty_title, context.getString(R.string.widget_permission_needed_title))
                rv.setTextViewText(R.id.widget_empty_subtitle, context.getString(R.string.widget_permission_needed_hint))
            } else {
                val emptyTitle = if (tag == null) {
                    context.getString(R.string.widget_empty_starred_title)
                } else {
                    context.getString(R.string.widget_empty_tag_title, title)
                }
                rv.setTextViewText(R.id.widget_empty_title, emptyTitle)
                rv.setTextViewText(R.id.widget_empty_subtitle, context.getString(R.string.widget_empty_hint))
            }
            rv.setOnClickPendingIntent(R.id.widget_empty_view, openCollectionPending)

            val showEmpty = !hasStorageAccess || effectiveCount == 0
            rv.setViewVisibility(R.id.widget_empty_view, if (showEmpty) View.VISIBLE else View.GONE)
            rv.setViewVisibility(R.id.widget_grid_container, if (!showEmpty && isGrid) View.VISIBLE else View.GONE)
            rv.setViewVisibility(R.id.widget_list_container, if (!showEmpty && !isGrid) View.VISIBLE else View.GONE)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val emptyItems = CollectionWidgetItemViews.emptyRemoteCollectionItems()
                if (showEmpty) {
                    rv.setRemoteAdapter(R.id.widget_grid_view, emptyItems)
                    rv.setRemoteAdapter(R.id.widget_list_view, emptyItems)
                } else if (isGrid) {
                    val gridItems = CollectionWidgetItemViews.buildRemoteCollectionItems(
                        context = context,
                        collection = config.collection,
                        items = items,
                        viewMode = WidgetViewMode.Grid,
                        allowBitmaps = allowBitmaps,
                    )
                    rv.setRemoteAdapter(R.id.widget_grid_view, gridItems)
                    rv.setRemoteAdapter(R.id.widget_list_view, emptyItems)
                } else {
                    val listItems = CollectionWidgetItemViews.buildRemoteCollectionItems(
                        context = context,
                        collection = config.collection,
                        items = items,
                        viewMode = WidgetViewMode.List,
                        allowBitmaps = allowBitmaps,
                    )
                    rv.setRemoteAdapter(R.id.widget_list_view, listItems)
                    rv.setRemoteAdapter(R.id.widget_grid_view, emptyItems)
                }
                rv.setPendingIntentTemplate(
                    R.id.widget_grid_view,
                    buildItemClickTemplatePendingIntent(context, appWidgetId, WidgetViewMode.Grid),
                )
                rv.setPendingIntentTemplate(
                    R.id.widget_list_view,
                    buildItemClickTemplatePendingIntent(context, appWidgetId, WidgetViewMode.List),
                )
            } else {
                val activeViewId = if (isGrid) R.id.widget_grid_view else R.id.widget_list_view
                val serviceIntent = Intent(context, CollectionWidgetService::class.java).apply {
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                    putExtra(CollectionWidgets.EXTRA_WIDGET_COLLECTION, config.collection.id)
                    putExtra(EXTRA_VIEW_MODE, config.viewMode.name)
                    data = "wayfinder-widget://collection/$appWidgetId/${config.collection.id}/${config.viewMode.name}".toUri()
                }
                @Suppress("DEPRECATION")
                rv.setRemoteAdapter(activeViewId, serviceIntent)
                rv.setPendingIntentTemplate(
                    activeViewId,
                    buildItemClickTemplatePendingIntent(context, appWidgetId, config.viewMode),
                )
            }

            return rv
        }

        /** Authenticated explicit launch intent opening [collection] inside Wayfinder. */
        fun buildOpenCollectionIntent(context: Context, collection: WidgetCollection): Intent {
            val mac = CollectionWidgets.computeCollectionMac(IntentGuard.token(context), collection.id)
            return Intent(context, MainActivity::class.java).apply {
                action = CollectionWidgets.ACTION_OPEN_WIDGET_COLLECTION
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
                putExtra(CollectionWidgets.EXTRA_WIDGET_COLLECTION, collection.id)
                putExtra(CollectionWidgets.EXTRA_WIDGET_MAC, mac)
                data = "wayfinder-widget://open-collection/${collection.id}".toUri()
            }
        }

        private fun buildOpenCollectionPendingIntent(
            context: Context,
            appWidgetId: Int,
            collection: WidgetCollection,
        ): PendingIntent = PendingIntent.getActivity(
            context,
            appWidgetId * 8 + 1,
            buildOpenCollectionIntent(context, collection),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        /** Authenticated explicit, idempotent broadcast intent switching [appWidgetId] to [targetMode]. */
        fun buildSetViewModeIntent(context: Context, appWidgetId: Int, targetMode: WidgetViewMode): Intent {
            val mac = CollectionWidgets.computeSetViewModeMac(IntentGuard.token(context), appWidgetId, targetMode)
            return Intent(context, CollectionWidgetProvider::class.java).apply {
                action = CollectionWidgets.ACTION_SET_VIEW_MODE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                putExtra(CollectionWidgets.EXTRA_TARGET_VIEW_MODE, targetMode.name)
                putExtra(CollectionWidgets.EXTRA_WIDGET_MAC, mac)
                data = "wayfinder-widget://set-view-mode/$appWidgetId/${targetMode.name}".toUri()
            }
        }

        private fun buildSetViewModePendingIntent(
            context: Context,
            appWidgetId: Int,
            targetMode: WidgetViewMode,
        ): PendingIntent {
            val slotOffset = if (targetMode == WidgetViewMode.List) 2 else 3
            return PendingIntent.getBroadcast(
                context,
                appWidgetId * 8 + slotOffset,
                buildSetViewModeIntent(context, appWidgetId, targetMode),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /** Legacy authenticated toggle broadcast intent retained for backward-compatibility tests. */
        fun buildToggleViewIntent(context: Context, appWidgetId: Int): Intent {
            val mac = CollectionWidgets.computeToggleMac(IntentGuard.token(context), appWidgetId)
            return Intent(context, CollectionWidgetProvider::class.java).apply {
                action = CollectionWidgets.ACTION_TOGGLE_VIEW_MODE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                putExtra(CollectionWidgets.EXTRA_WIDGET_MAC, mac)
                data = "wayfinder-widget://toggle/$appWidgetId".toUri()
            }
        }

        private fun buildItemClickTemplatePendingIntent(
            context: Context,
            appWidgetId: Int,
            viewMode: WidgetViewMode,
        ): PendingIntent {
            val slotOffset = if (viewMode == WidgetViewMode.Grid) 4 else 5
            val intent = Intent(context, CollectionWidgetOpenActivity::class.java).apply {
                action = CollectionWidgets.ACTION_OPEN_WIDGET_ITEM
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                data = "wayfinder-widget://item-template/$appWidgetId/${viewMode.name}".toUri()
            }
            // Explicit component + FLAG_MUTABLE is required on Android 14+ so RemoteViews can merge fill-in extras safely.
            return PendingIntent.getActivity(
                context,
                appWidgetId * 8 + slotOffset,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
        }

        internal const val EXTRA_VIEW_MODE = "com.droid.wayfinder.extra.WIDGET_VIEW_MODE"
    }
}
