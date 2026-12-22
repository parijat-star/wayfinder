// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import androidx.annotation.RequiresApi
import com.droid.wayfinder.IntentGuard
import com.droid.wayfinder.R
import com.droid.wayfinder.data.CollectionWidgets
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.WidgetCollection
import com.droid.wayfinder.data.WidgetFileItem
import com.droid.wayfinder.data.WidgetViewMode

/**
 * Shared item-row [RemoteViews] builder used both by inline [RemoteViews.RemoteCollectionItems] on
 * Android 12+ (API 31+) and by [CollectionWidgetService] on Android 11 (API 30).
 */
internal object CollectionWidgetItemViews {

    fun buildItemRemoteView(
        context: Context,
        collection: WidgetCollection,
        item: WidgetFileItem,
        viewMode: WidgetViewMode,
        remainingBitmapBudgetBytes: IntArray? = null,
        allowBitmaps: Boolean = true,
    ): RemoteViews {
        val layoutRes = when (viewMode) {
            WidgetViewMode.Grid -> R.layout.widget_item_grid
            WidgetViewMode.List -> R.layout.widget_item_list
        }
        val rv = RemoteViews(context.packageName, layoutRes)
        rv.setTextViewText(R.id.widget_item_name, item.name)
        if (viewMode == WidgetViewMode.List) {
            rv.setTextViewText(R.id.widget_item_subtitle, item.subtitle)
        }

        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val thumbW = if (viewMode == WidgetViewMode.Grid) {
            (104f * density).toInt().coerceIn(96, 168)
        } else {
            (40f * density).toInt().coerceIn(48, 84)
        }
        val thumbH = if (viewMode == WidgetViewMode.Grid) {
            (68f * density).toInt().coerceIn(64, 112)
        } else {
            (40f * density).toInt().coerceIn(48, 84)
        }
        val cornerPx = 10f * density
        val estimatedBytes = thumbW * thumbH * 4
        val withinBudget = allowBitmaps && (remainingBitmapBudgetBytes == null || remainingBitmapBudgetBytes[0] >= estimatedBytes)

        val bitmap = if (item.canThumbnail && withinBudget) {
            CollectionWidgetItemsLoader.decodeThumbnail(context, item, thumbW, thumbH, cornerPx)?.also { bmp ->
                if (remainingBitmapBudgetBytes != null) {
                    remainingBitmapBudgetBytes[0] = (remainingBitmapBudgetBytes[0] - bmp.allocationByteCount).coerceAtLeast(0)
                }
            }
        } else {
            null
        }

        if (bitmap != null) {
            rv.setImageViewBitmap(R.id.widget_item_thumb, bitmap)
            rv.setViewVisibility(R.id.widget_item_thumb, View.VISIBLE)
            rv.setViewVisibility(R.id.widget_item_icon, View.GONE)
            rv.setViewVisibility(
                R.id.widget_item_video_badge,
                if (item.kind == FileKind.Video) View.VISIBLE else View.GONE,
            )
        } else {
            rv.setViewVisibility(R.id.widget_item_thumb, View.GONE)
            rv.setViewVisibility(R.id.widget_item_icon, View.VISIBLE)
            rv.setViewVisibility(R.id.widget_item_video_badge, View.GONE)
            rv.setImageViewResource(R.id.widget_item_icon, CollectionWidgetItemsLoader.iconResFor(item.kind))
            rv.setInt(
                R.id.widget_item_icon,
                "setColorFilter",
                CollectionWidgetItemsLoader.tintColorFor(context, item.kind),
            )
        }

        val fillIn = buildItemFillInIntent(context, collection, item)
        rv.setOnClickFillInIntent(R.id.widget_item_root, fillIn)
        val detail = item.subtitle.takeIf { it.isNotBlank() }
            ?: CollectionWidgetItemsLoader.localizedLabel(context, item.kind)
        val a11yDescription = if (detail.isNotBlank() && !detail.equals(item.name, ignoreCase = true)) {
            "${item.name}, $detail"
        } else {
            item.name
        }
        rv.setContentDescription(R.id.widget_item_root, a11yDescription)
        return rv
    }

    internal fun buildItemFillInIntent(
        context: Context,
        collection: WidgetCollection,
        item: WidgetFileItem,
    ): Intent {
        val mac = CollectionWidgets.computeItemMac(IntentGuard.token(context), collection.id, item.path)
        return Intent().apply {
            putExtra(CollectionWidgets.EXTRA_WIDGET_COLLECTION, collection.id)
            if (!FsPath.isRemote(item.path)) {
                putExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_PATH, item.path)
            }
            putExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_IS_DIR, item.isDir)
            putExtra(CollectionWidgets.EXTRA_WIDGET_MAC, mac)
        }
    }

    internal fun effectiveCollectionBitmapBudgetBytes(context: Context): Int {
        val dm = context.resources.displayMetrics
        val screenPixels = dm.widthPixels.toLong().coerceAtLeast(320L) * dm.heightPixels.toLong().coerceAtLeast(320L)
        // Android 17 enforces a strict 6 * screenW * screenH byte limit across RemoteViews bitmaps;
        // cap inline thumbnails at half that display budget (and MAX_COLLECTION_BITMAP_BYTES).
        val dynamicCap = (screenPixels * 3L)
            .coerceIn(128L * 1024L, CollectionWidgets.MAX_COLLECTION_BITMAP_BYTES.toLong())
            .toInt()
        return minOf(CollectionWidgets.MAX_COLLECTION_BITMAP_BYTES, dynamicCap)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    fun buildRemoteCollectionItems(
        context: Context,
        collection: WidgetCollection,
        items: List<WidgetFileItem>,
        viewMode: WidgetViewMode,
        allowBitmaps: Boolean = true,
    ): RemoteViews.RemoteCollectionItems {
        val builder = RemoteViews.RemoteCollectionItems.Builder()
            .setHasStableIds(true)
            .setViewTypeCount(1)
        val remainingBitmapBudget = intArrayOf(if (allowBitmaps) effectiveCollectionBitmapBudgetBytes(context) else 0)
        for (item in items) {
            val itemRv = buildItemRemoteView(
                context = context,
                collection = collection,
                item = item,
                viewMode = viewMode,
                remainingBitmapBudgetBytes = remainingBitmapBudget,
                allowBitmaps = allowBitmaps,
            )
            builder.addItem(CollectionWidgets.stableItemId(item.path), itemRv)
        }
        return builder.build()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    fun emptyRemoteCollectionItems(): RemoteViews.RemoteCollectionItems =
        RemoteViews.RemoteCollectionItems.Builder()
            .setHasStableIds(true)
            .setViewTypeCount(1)
            .build()
}

/**
 * [RemoteViewsService] supplying vertically scrollable Grid cards and List rows on API 30
 * (Android 12+ uses inline [RemoteViews.RemoteCollectionItems] directly for atomic, race-free updates).
 */
class CollectionWidgetService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory =
        CollectionWidgetFactory(applicationContext, intent)
}

internal class CollectionWidgetFactory(
    private val context: Context,
    intent: Intent,
) : RemoteViewsService.RemoteViewsFactory {

    private val appWidgetId: Int = runCatching {
        intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
    }.getOrDefault(AppWidgetManager.INVALID_APPWIDGET_ID)

    private val initialCollection: WidgetCollection =
        WidgetCollection.fromId(runCatching { intent.getStringExtra(CollectionWidgets.EXTRA_WIDGET_COLLECTION) }.getOrNull())
            ?: WidgetCollection.Starred

    private val viewMode: WidgetViewMode =
        WidgetViewMode.fromName(runCatching { intent.getStringExtra(CollectionWidgetProvider.EXTRA_VIEW_MODE) }.getOrNull())

    @Volatile
    private var activeCollection: WidgetCollection = initialCollection

    @Volatile
    private var items: List<WidgetFileItem> = emptyList()

    override fun onCreate() = Unit

    override fun onDataSetChanged() {
        val identity = Binder.clearCallingIdentity()
        try {
            val savedConfig = CollectionWidgetStore(context).load(appWidgetId)
            val col = savedConfig?.collection ?: initialCollection
            activeCollection = col
            items = CollectionWidgetItemsLoader.loadItems(context, col)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun onDestroy() {
        items = emptyList()
    }

    override fun getCount(): Int = items.size

    override fun getViewAt(position: Int): RemoteViews {
        val snapshot = items
        if (position < 0 || position >= snapshot.size) {
            return loadingView
        }
        return CollectionWidgetItemViews.buildItemRemoteView(
            context = context,
            collection = activeCollection,
            item = snapshot[position],
            viewMode = viewMode,
        )
    }

    override fun getLoadingView(): RemoteViews =
        RemoteViews(context.packageName, R.layout.widget_item_loading)

    override fun getViewTypeCount(): Int = 1

    override fun getItemId(position: Int): Long {
        val snapshot = items
        if (position < 0 || position >= snapshot.size) return position.toLong()
        return CollectionWidgets.stableItemId(snapshot[position].path)
    }

    override fun hasStableIds(): Boolean = true
}
