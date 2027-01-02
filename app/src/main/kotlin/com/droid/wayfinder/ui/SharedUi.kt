// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.content.Context
import com.droid.wayfinder.BooklightCertStatus
import com.droid.wayfinder.data.Marks
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.SidebarModule
import com.droid.wayfinder.data.SidebarVisibility
import com.droid.wayfinder.data.TagIndex
import com.droid.wayfinder.data.ThemeMode
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet

/** Process-wide Booklight AppSearch status snapshot shared across all open Wayfinder windows. */
data class BooklightStatusSnapshot(
  val indexedCount: Int = 0,
  val certStatus: BooklightCertStatus = BooklightCertStatus.NotInstalled,
  val syncing: Boolean = false,
)

/**
 * Process-wide preferences shared by every window: stars/color tags, theme, and sidebar module
 * visibility. Keeping a single source avoids two windows overwriting each other's saved state.
 */
object SharedUi {
  private var appContext: Context? = null
  private var settings: Settings? = null
  private val _marks = MutableStateFlow(Marks())
  private val _prunedRecentFolderRoots = MutableSharedFlow<List<String>>(extraBufferCapacity = 8)
  private val _theme = MutableStateFlow(ThemeMode.System)
  private val _hideStatusBar = MutableStateFlow(false)
  private val _sidebarVisibility = MutableStateFlow(SidebarVisibility())
  private val _showSafeFolderInSidebar = MutableStateFlow(true)
  private val _rootAccess = MutableStateFlow(false)
  private val _booklightSearchEnabled = MutableStateFlow(false)
  private val _booklightStatus = MutableStateFlow(BooklightStatusSnapshot())
  private val booklightSyncOwners = LinkedHashSet<String>()
  val marks: StateFlow<Marks> = _marks.asStateFlow()
  val prunedRecentFolderRoots: SharedFlow<List<String>> = _prunedRecentFolderRoots.asSharedFlow()
  val theme: StateFlow<ThemeMode> = _theme.asStateFlow()
  val hideStatusBar: StateFlow<Boolean> = _hideStatusBar.asStateFlow()
  val sidebarVisibility: StateFlow<SidebarVisibility> = _sidebarVisibility.asStateFlow()
  val showSafeFolderInSidebar: StateFlow<Boolean> = _showSafeFolderInSidebar.asStateFlow()
  val rootAccess: StateFlow<Boolean> = _rootAccess.asStateFlow()
  val booklightSearchEnabled: StateFlow<Boolean> = _booklightSearchEnabled.asStateFlow()
  val booklightStatus: StateFlow<BooklightStatusSnapshot> = _booklightStatus.asStateFlow()

  @Synchronized
  fun init(context: Context) {
    val ctx = context.applicationContext ?: context
    if (settings != null && appContext === ctx) {
      val s = settings!!
      _sidebarVisibility.value = s.sidebarVisibility
      _showSafeFolderInSidebar.value = s.showSafeFolderInSidebar
      _showSafeFolderInSidebar.value = s.showSafeFolderInSidebar
      _rootAccess.value = s.rootAccess
      _booklightSearchEnabled.value = s.booklightSearchEnabled
      return
    }
    appContext = ctx
    val s = Settings(ctx)
    settings = s
    _marks.value = Marks.parse(s.marks)
    TagIndex.marks = _marks.value
    _theme.value = s.themeMode
    _hideStatusBar.value = s.hideStatusBar
    _sidebarVisibility.value = s.sidebarVisibility
    _rootAccess.value = s.rootAccess
    _booklightSearchEnabled.value = s.booklightSearchEnabled
    booklightSyncOwners.clear()
    _booklightStatus.value = BooklightStatusSnapshot()
  }

  fun updateMarks(f: (Marks) -> Marks) {
    val m = _marks.updateAndGet(f)
    TagIndex.marks = m
    settings?.marks = m.serialize()
    appContext?.let { ctx ->
      com.droid.wayfinder.widget.CollectionWidgetProvider.refreshAll(ctx)
    }
  }

  fun notifyRecentFolderRootsPruned(roots: List<String>) {
    if (roots.isNotEmpty()) _prunedRecentFolderRoots.tryEmit(roots)
  }

  fun setTheme(t: ThemeMode) {
    _theme.value = t
    settings?.themeMode = t
  }

  fun setHideStatusBar(hide: Boolean) {
    _hideStatusBar.value = hide
    settings?.hideStatusBar = hide
  }

  /** Saved first: a window that hears of the change reads the setting for every file it opens. */
  fun setRootAccess(on: Boolean) {
    settings?.rootAccess = on
    _rootAccess.value = on
  }

  fun setSidebarVisibility(visibility: SidebarVisibility) {
    _sidebarVisibility.value = visibility
    settings?.sidebarVisibility = visibility
  }

  fun setSidebarModuleVisible(module: SidebarModule, visible: Boolean): SidebarVisibility {
    val next = _sidebarVisibility.updateAndGet { it.withVisible(module, visible) }
    settings?.sidebarVisibility = next
    return next
  }

  @Synchronized
  fun setShowSafeFolderInSidebar(visible: Boolean) {
    _showSafeFolderInSidebar.value = visible
    settings?.showSafeFolderInSidebar = visible
  }

  @Synchronized
  fun setBooklightSearchEnabled(enabled: Boolean) {
    settings?.booklightSearchEnabled = enabled
    if (!enabled) {
      _booklightStatus.value = BooklightStatusSnapshot(syncing = booklightSyncOwners.isNotEmpty())
    }
    _booklightSearchEnabled.value = enabled
  }

  @Synchronized
  fun setBooklightSyncActive(ownerKey: String, active: Boolean): Boolean {
    val changed =
      if (active) {
        booklightSyncOwners.add(ownerKey)
      } else {
        booklightSyncOwners.remove(ownerKey)
      }
    val syncing = booklightSyncOwners.isNotEmpty()
    if (changed || _booklightStatus.value.syncing != syncing) {
      _booklightStatus.value = _booklightStatus.value.copy(syncing = syncing)
    }
    return syncing
  }

  @Synchronized
  fun updateBooklightStatus(f: (BooklightStatusSnapshot) -> BooklightStatusSnapshot) {
    val next = f(_booklightStatus.value)
    _booklightStatus.value = next.copy(syncing = booklightSyncOwners.isNotEmpty())
  }

  @Synchronized
  internal fun isCurrentApp(context: Context): Boolean {
    val current = appContext ?: return true
    val candidate = context.applicationContext ?: context
    return current === candidate
  }
}
