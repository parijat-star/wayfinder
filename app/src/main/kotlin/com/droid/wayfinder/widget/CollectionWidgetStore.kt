// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.widget

import android.content.Context
import androidx.core.content.edit
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.WidgetConfig
import com.droid.wayfinder.data.WidgetViewMode

/**
 * Private SharedPreferences persistence for placed collection widget instances (`appWidgetId ->
 * WidgetConfig`). Excluded from cloud backup and device-to-device transfer via `backup_rules.xml`
 * and `data_extraction_rules.xml`.
 */
class CollectionWidgetStore(context: Context) {
  private val prefs =
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  fun load(appWidgetId: Int): WidgetConfig? {
    if (appWidgetId <= 0) return null
    return WidgetConfig.parse(prefs.getString(keyFor(appWidgetId), null))
  }

  fun loadOrDefault(appWidgetId: Int): WidgetConfig = load(appWidgetId) ?: WidgetConfig()

  fun save(appWidgetId: Int, config: WidgetConfig) {
    if (appWidgetId <= 0) return
    prefs.edit { putString(keyFor(appWidgetId), config.serialize()) }
  }

  /** Explicitly sets [mode] for [appWidgetId] (idempotent). */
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
   * Persists known directory/file flags (`path -> isDir`) for remote/archive items starred or
   * tagged in Wayfinder.
   */
  fun loadEntryIsDirHints(): Map<String, Boolean> {
    val raw = prefs.getString(KEY_DIR_HINTS, null) ?: return emptyMap()
    if (raw.isBlank()) return emptyMap()
    val out = LinkedHashMap<String, Boolean>()
    for (line in raw.split('\n')) {
      if (line.length < 3 || line[1] != '\t') continue
      val isDir =
        when (line[0]) {
          'D' -> true
          'F' -> false
          else -> continue
        }
      val p = line.substring(2).trim()
      if (p.isNotEmpty()) out[FsPath.normalize(p)] = isDir
    }
    return out
  }

  fun recordEntryIsDirHints(entries: Map<String, Boolean>) {
    if (entries.isEmpty()) return
    val merged = LinkedHashMap(loadEntryIsDirHints())
    for ((p, isDir) in entries) {
      val clean = p.replace('\n', ' ').replace('\r', ' ').trim()
      if (clean.isNotEmpty()) {
        merged[FsPath.normalize(clean)] = isDir
      }
    }
    while (merged.size > MAX_DIR_HINTS) {
      val eldest = merged.keys.iterator().next()
      merged.remove(eldest)
    }
    saveDirHintsMap(merged)
  }

  fun remapEntryIsDirHints(pairs: List<Pair<String, String>>) {
    if (pairs.isEmpty()) return
    val current = loadEntryIsDirHints()
    if (current.isEmpty()) return
    val remapped =
      pairs.fold(current) { acc, (rawFrom, rawTo) ->
        val from = FsPath.normalize(rawFrom)
        val to = FsPath.normalize(rawTo)
        if (from == to) acc
        else {
          val next = LinkedHashMap<String, Boolean>(acc.size)
          for ((k, v) in acc) {
            val newKey =
              when {
                k == from -> to
                FsPath.isWithin(from, k) -> to + k.substring(from.length)
                else -> k
              }
            next[newKey] = v
          }
          next
        }
      }
    if (remapped != current) saveDirHintsMap(remapped)
  }

  /** Removes cached directory/file hints whose path matches or sits beneath any root in [roots]. */
  fun removePathsWithin(roots: Collection<String>): Boolean {
    val normRoots = roots.map { FsPath.normalize(it) }.filter { it.isNotBlank() }
    if (normRoots.isEmpty()) return false
    val current = loadEntryIsDirHints()
    if (current.isEmpty()) return false
    val kept = current.filterKeys { k -> normRoots.none { root -> FsPath.isWithin(root, k) } }
    if (kept.size == current.size) return false
    saveDirHintsMap(kept)
    return true
  }

  private fun saveDirHintsMap(map: Map<String, Boolean>) {
    val serialized =
      map.entries.joinToString("\n") { (p, isDir) ->
        "${if (isDir) 'D' else 'F'}\t$p"
      }
    prefs.edit { putString(KEY_DIR_HINTS, serialized) }
  }

  fun clearAllForTests() {
    prefs.edit(commit = true) { clear() }
  }

  companion object {
    const val PREFS_NAME = "collection_widgets"
    private const val KEY_DIR_HINTS = "entry_dir_hints"
    private const val MAX_DIR_HINTS = 512

    private fun keyFor(appWidgetId: Int) = "widget_$appWidgetId"
  }
}
