// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.widget

import android.content.Context
import androidx.core.content.edit
import com.droid.wayfinder.data.WidgetConfig
import com.droid.wayfinder.data.WidgetViewMode

/**
 * Private SharedPreferences persistence for placed collection widget instances (`appWidgetId -> WidgetConfig`).
 * Excluded from cloud backup and device-to-device transfer via `backup_rules.xml` and `data_extraction_rules.xml`.
 */
class CollectionWidgetStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(appWidgetId: Int): WidgetConfig? {
        if (appWidgetId <= 0) return null
        return WidgetConfig.parse(prefs.getString(keyFor(appWidgetId), null))
    }

    fun loadOrDefault(appWidgetId: Int): WidgetConfig = load(appWidgetId) ?: WidgetConfig()

    fun save(appWidgetId: Int, config: WidgetConfig) {
        if (appWidgetId <= 0) return
        prefs.edit(commit = true) { putString(keyFor(appWidgetId), config.serialize()) }
    }

    /** Explicitly sets [mode] for [appWidgetId] (idempotent) and commits synchronously. */
    fun setViewMode(appWidgetId: Int, mode: WidgetViewMode): WidgetConfig {
        val next = loadOrDefault(appWidgetId).copy(viewMode = mode)
        save(appWidgetId, next)
        return next
    }

    /** Legacy toggle helper retained for widgets pinned prior to explicit mode actions. */
    fun toggleViewMode(appWidgetId: Int): WidgetConfig {
        val next = loadOrDefault(appWidgetId).withToggledViewMode()
        save(appWidgetId, next)
        return next
    }

    fun delete(appWidgetIds: IntArray) {
        if (appWidgetIds.isEmpty()) return
        prefs.edit(commit = true) {
            for (id in appWidgetIds) {
                remove(keyFor(id))
            }
        }
    }

    fun migrate(oldWidgetIds: IntArray, newWidgetIds: IntArray) {
        val count = minOf(oldWidgetIds.size, newWidgetIds.size)
        if (count <= 0) return
        prefs.edit(commit = true) {
            for (i in 0 until count) {
                val oldId = oldWidgetIds[i]
                val newId = newWidgetIds[i]
                if (oldId == newId || newId <= 0) continue
                val existing = load(oldId)
                if (existing != null) {
                    putString(keyFor(newId), existing.serialize())
                    remove(keyFor(oldId))
                }
            }
        }
    }

    fun clearAllForTests() {
        prefs.edit(commit = true) { clear() }
    }

    companion object {
        const val PREFS_NAME = "collection_widgets"
        private fun keyFor(appWidgetId: Int) = "widget_$appWidgetId"
    }
}
