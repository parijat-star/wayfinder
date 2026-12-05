// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.widget

import android.content.Context
import androidx.core.content.edit
import com.droid.wayfinder.data.ShortcutWidgetConfig

/**
 * Private SharedPreferences persistence for placed 1×1 file/folder shortcut widgets
 * (`appWidgetId -> ShortcutWidgetConfig`). Excluded from cloud backup and device-to-device
 * transfer via `backup_rules.xml` and `data_extraction_rules.xml`.
 */
class ShortcutWidgetStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(appWidgetId: Int): ShortcutWidgetConfig? {
        if (appWidgetId <= 0) return null
        return ShortcutWidgetConfig.parse(prefs.getString(keyFor(appWidgetId), null))
    }

    fun save(appWidgetId: Int, config: ShortcutWidgetConfig) {
        if (appWidgetId <= 0) return
        prefs.edit(commit = true) { putString(keyFor(appWidgetId), config.serialize()) }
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
        const val PREFS_NAME = "shortcut_widgets"
        private fun keyFor(appWidgetId: Int) = "shortcut_widget_$appWidgetId"
    }
}
