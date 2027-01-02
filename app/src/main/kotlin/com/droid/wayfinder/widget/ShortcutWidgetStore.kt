// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.widget

import android.content.Context
import androidx.core.content.edit
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.ShortcutWidgetConfig

/**
 * Private SharedPreferences persistence for placed 1×1 file/folder shortcut widgets (`appWidgetId
 * -> ShortcutWidgetConfig`). Excluded from cloud backup and device-to-device transfer via
 * `backup_rules.xml` and `data_extraction_rules.xml`.
 */
class ShortcutWidgetStore(context: Context) {
  private val prefs =
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  fun load(appWidgetId: Int): ShortcutWidgetConfig? {
    if (appWidgetId <= 0) return null
    return ShortcutWidgetConfig.parse(prefs.getString(keyFor(appWidgetId), null))
  }

  fun save(appWidgetId: Int, config: ShortcutWidgetConfig) {
    if (appWidgetId <= 0) return
    prefs.edit { putString(keyFor(appWidgetId), config.serialize()) }
  }

  fun delete(appWidgetIds: IntArray) {
    if (appWidgetIds.isEmpty()) return
    prefs.edit {
      for (id in appWidgetIds) {
        remove(keyFor(id))
      }
    }
  }

  fun migrate(oldWidgetIds: IntArray, newWidgetIds: IntArray) {
    val count = minOf(oldWidgetIds.size, newWidgetIds.size)
    if (count <= 0) return
    prefs.edit {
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

  /**
   * Remaps stored shortcut widget paths when files or folders are renamed or moved inside
   * Wayfinder. Preserves custom labels, while automatically updating labels that matched the
   * previous filename.
   */
  fun remapPaths(pairs: List<Pair<String, String>>, preserveLabels: Boolean = false): Boolean {
    if (pairs.isEmpty()) return false
    val allEntries = prefs.all
    if (allEntries.isEmpty()) return false
    var changed = false
    prefs.edit {
      for ((key, rawVal) in allEntries) {
        if (!key.startsWith(KEY_PREFIX)) continue
        val parsed = ShortcutWidgetConfig.parse(rawVal as? String) ?: continue
        val updated =
          pairs.fold(parsed) { cfg, (rawFrom, rawTo) ->
            val from = FsPath.normalize(rawFrom)
            val to = FsPath.normalize(rawTo)
            val curPath = FsPath.normalize(cfg.path)
            when {
              from == to -> cfg
              curPath == from -> {
                val newLabel =
                  if (preserveLabels) {
                    cfg.label
                  } else {
                    val defaultOldName = ShortcutWidgetConfig.sanitizeLabel(FsPath.name(from))
                    if (cfg.label == defaultOldName) {
                      ShortcutWidgetConfig.sanitizeLabel(FsPath.name(to)).ifEmpty { cfg.label }
                    } else {
                      cfg.label
                    }
                  }
                cfg.copy(path = to, label = newLabel)
              }
              FsPath.isWithin(from, curPath) -> {
                cfg.copy(path = to + curPath.substring(from.length))
              }
              else -> cfg
            }
          }
        if (updated != parsed) {
          putString(key, updated.serialize())
          changed = true
        }
      }
    }
    return changed
  }

  /** Removes any shortcut widget whose target path matches or sits beneath any root in [roots]. */
  fun removePathsWithin(roots: Collection<String>): Boolean {
    val normRoots = roots.map { FsPath.normalize(it) }.filter { it.isNotBlank() }
    if (normRoots.isEmpty()) return false
    val allEntries = prefs.all
    if (allEntries.isEmpty()) return false
    var changed = false
    prefs.edit {
      for ((key, rawVal) in allEntries) {
        if (!key.startsWith(KEY_PREFIX)) continue
        val parsed = ShortcutWidgetConfig.parse(rawVal as? String) ?: continue
        val curPath = FsPath.normalize(parsed.path)
        if (normRoots.any { root -> FsPath.isWithin(root, curPath) }) {
          remove(key)
          changed = true
        }
      }
    }
    return changed
  }

  fun clearAllForTests() {
    prefs.edit(commit = true) { clear() }
  }

  companion object {
    const val PREFS_NAME = "shortcut_widgets"
    private const val KEY_PREFIX = "shortcut_widget_"

    private fun keyFor(appWidgetId: Int) = "$KEY_PREFIX$appWidgetId"
  }
}
