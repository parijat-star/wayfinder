// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.automirrored.outlined.ViewSidebar
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material.icons.outlined.AppRegistration
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Contrast
import androidx.compose.material.icons.outlined.CopyAll
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FindInPage
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.outlined.Preview
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.SortByAlpha
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Tab
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material.icons.outlined.UnfoldLess
import androidx.compose.material.icons.outlined.VerticalSplit
import androidx.compose.material.icons.outlined.ViewColumn
import androidx.compose.material.icons.outlined.ViewHeadline
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.Web
import androidx.compose.material.icons.outlined.ZoomIn
import androidx.compose.material.icons.outlined.ZoomOut
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.droid.wayfinder.R
import com.droid.wayfinder.data.ColorTag
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.RecentsFilter
import com.droid.wayfinder.data.SortKey
import com.droid.wayfinder.data.ViewMode
import com.droid.wayfinder.data.fuzzyScore

/** One entry in the command palette: a command or a "jump to folder" target. */
data class PaletteItem(
  val name: String,
  val description: String,
  val shortcut: String? = null,
  val icon: ImageVector,
  val action: () -> Unit,
)

/** Every command the palette offers (labels mirror the menus and the F1 list). */
fun paletteCommands(
  vm: BrowserViewModel,
  s: AppState,
  hasDesktopCaption: Boolean = false,
  windowId: Int = 0,
  currentDisplayId: Int = android.view.Display.DEFAULT_DISPLAY,
  connectedDisplays: List<com.droid.wayfinder.data.DisplayTarget> = emptyList(),
  isRtl: Boolean = false,
): List<PaletteItem> {
  val tab = s.active
  val activeTabIdx = s.tabs.indexOfFirst { it.id == s.activeId }
  val leftDelta = if (isRtl) 1 else -1
  val rightDelta = if (isRtl) -1 else 1
  val canMoveVisuallyLeft = activeTabIdx >= 0 && (activeTabIdx + leftDelta) in s.tabs.indices
  val canMoveVisuallyRight = activeTabIdx >= 0 && (activeTabIdx + rightDelta) in s.tabs.indices
  val otherWindows =
    if (s.picker == null)
      com.droid.wayfinder.data.TabTransferRegistry.otherMergeableWindows(windowId)
    else emptyList()
  val otherDisplays =
    if (s.picker == null) connectedDisplays.filter { it.displayId != currentDisplayId }
    else emptyList()
  fun c(name: String, desc: String, shortcut: String?, icon: ImageVector, action: () -> Unit) =
    PaletteItem(name, desc, shortcut, icon, action)
  return buildList {
    add(
      c(
        vm.str(R.string.palette_new_tab),
        vm.str(R.string.palette_new_tab_desc),
        "Ctrl+T",
        Icons.Outlined.Tab,
      ) {
        vm.newTab()
      },
    )
    add(
      c(
        vm.str(R.string.action_duplicate_tab),
        vm.str(R.string.palette_duplicate_tab_desc),
        null,
        Icons.Outlined.CopyAll,
      ) {
        vm.duplicateTab(s.activeId)
      },
    )
    add(
      c(
        vm.str(R.string.action_close_tab),
        vm.str(R.string.palette_close_tab_desc),
        "Ctrl+W",
        Icons.Outlined.Tab,
      ) {
        vm.closeTab(tab.id)
      },
    )
    if (s.tabs.size > 1) {
      add(
        c(
          vm.str(R.string.action_close_other_tabs),
          vm.str(R.string.palette_close_other_tabs_desc),
          null,
          Icons.Outlined.Close,
        ) {
          vm.closeOtherTabs(s.activeId)
        },
      )
    }
    if (activeTabIdx in 0 until s.tabs.lastIndex) {
      add(
        c(
          vm.str(R.string.action_close_tabs_right),
          vm.str(R.string.palette_close_tabs_right_desc),
          null,
          Icons.Outlined.Close,
        ) {
          vm.closeTabsToRight(s.activeId)
        },
      )
    }
    add(
      c(
        vm.str(R.string.palette_reopen_closed_tab),
        vm.str(R.string.palette_reopen_closed_tab_desc),
        "Ctrl+Shift+T",
        Icons.Outlined.History,
      ) {
        vm.reopenClosedTab()
      },
    )
    if (canMoveVisuallyLeft) {
      add(
        c(
          vm.str(R.string.action_move_tab_left),
          vm.str(R.string.palette_move_tab_left_desc),
          "Ctrl+Shift+PgUp",
          Icons.AutoMirrored.Outlined.ArrowBack,
        ) {
          vm.moveTabBy(s.activeId, leftDelta)
        },
      )
    }
    if (activeTabIdx > 0 && s.tabs.size > 2) {
      add(
        c(
          vm.str(R.string.action_move_tab_start),
          vm.str(R.string.palette_move_tab_start_desc),
          null,
          Icons.AutoMirrored.Outlined.ArrowBack,
        ) {
          vm.moveTabToEdge(s.activeId, toEnd = false)
        },
      )
    }
    if (canMoveVisuallyRight) {
      add(
        c(
          vm.str(R.string.action_move_tab_right),
          vm.str(R.string.palette_move_tab_right_desc),
          "Ctrl+Shift+PgDn",
          Icons.AutoMirrored.Outlined.ArrowForward,
        ) {
          vm.moveTabBy(s.activeId, rightDelta)
        },
      )
    }
    if (activeTabIdx in 0 until s.tabs.lastIndex && s.tabs.size > 2) {
      add(
        c(
          vm.str(R.string.action_move_tab_end),
          vm.str(R.string.palette_move_tab_end_desc),
          null,
          Icons.AutoMirrored.Outlined.ArrowForward,
        ) {
          vm.moveTabToEdge(s.activeId, toEnd = true)
        },
      )
    }
    if (s.picker == null) {
      if (s.tabs.size > 1 || (s.dualPane && s.secondary != null)) {
        add(
          c(
            vm.str(R.string.action_move_tab_new_window),
            vm.str(R.string.palette_move_tab_new_window_desc),
            "Alt+Shift+N",
            Icons.AutoMirrored.Outlined.OpenInNew,
          ) {
            vm.moveTabToNewWindow(tab.id)
          },
        )
      }
      val displayNames = connectedDisplays.associate { it.displayId to it.name }
      otherWindows.forEach { win ->
        val winTitle =
          if (win.displayId != currentDisplayId) {
            val dispName =
              displayNames[win.displayId]
                ?: vm.str(R.string.display_numbered_fallback, win.displayId)
            vm.str(R.string.menu_window_target_on_display, win.title, dispName)
          } else {
            win.title
          }
        add(
          c(
            vm.str(R.string.palette_move_tab_to_window, winTitle),
            vm.str(R.string.palette_move_tab_to_window_desc),
            null,
            Icons.Outlined.Tab,
          ) {
            vm.moveTabToWindow(tab.id, win.windowId)
          },
        )
      }
      otherDisplays.forEach { disp ->
        add(
          c(
            vm.str(R.string.palette_move_tab_to_display, disp.name),
            vm.str(R.string.palette_move_tab_to_display_desc, disp.name),
            null,
            Icons.Outlined.DesktopWindows,
          ) {
            vm.moveTabToDisplay(tab.id, disp.displayId)
          },
        )
      }
    }
    add(
      c(
        vm.str(R.string.action_new_folder),
        vm.str(R.string.palette_new_folder_desc),
        "Ctrl+Shift+N",
        Icons.Outlined.CreateNewFolder,
      ) {
        vm.requestNewItem(true)
      },
    )
    add(
      c(
        vm.str(R.string.action_new_text_file),
        vm.str(R.string.palette_new_text_file_desc),
        "Ctrl+Shift+M",
        Icons.AutoMirrored.Outlined.NoteAdd,
      ) {
        vm.requestNewItem(false)
      },
    )
    add(
      c(
        vm.str(R.string.action_copy),
        vm.str(R.string.palette_copy_desc),
        "Ctrl+C",
        Icons.Outlined.ContentCopy,
      ) {
        vm.copy()
      },
    )
    add(
      c(
        vm.str(R.string.action_cut),
        vm.str(R.string.palette_cut_desc),
        "Ctrl+X",
        Icons.Outlined.ContentCut,
      ) {
        vm.cut()
      },
    )
    add(
      c(
        vm.str(R.string.action_paste),
        vm.str(R.string.palette_paste_desc),
        "Ctrl+V",
        Icons.Outlined.ContentPaste,
      ) {
        vm.paste()
      },
    )
    add(
      c(
        vm.str(R.string.action_duplicate),
        vm.str(R.string.palette_duplicate_desc),
        "Ctrl+D",
        Icons.Outlined.CopyAll,
      ) {
        vm.duplicate()
      },
    )
    add(
      c(
        vm.str(R.string.action_rename),
        vm.str(R.string.palette_rename_desc),
        "F2",
        Icons.Outlined.Edit,
      ) {
        vm.requestRename()
      },
    )
    add(
      c(
        vm.str(R.string.palette_batch_rename),
        vm.str(R.string.palette_batch_rename_desc),
        "Ctrl+Shift+R",
        Icons.Outlined.DriveFileRenameOutline,
      ) {
        vm.requestBatchRename()
      },
    )
    add(
      c(
        vm.str(R.string.palette_move_to_trash),
        vm.str(R.string.palette_move_to_trash_desc),
        "Del",
        Icons.Outlined.Delete,
      ) {
        vm.requestDelete()
      },
    )
    add(
      c(
        vm.str(R.string.action_delete_permanently),
        vm.str(R.string.palette_delete_permanently_desc),
        "Shift+Del",
        Icons.Outlined.DeleteForever,
      ) {
        vm.requestDelete(true)
      },
    )
    add(
      c(
        vm.str(R.string.action_compress_to_zip),
        vm.str(R.string.palette_compress_desc),
        null,
        Icons.Outlined.Archive,
      ) {
        vm.requestCompress()
      },
    )
    add(
      c(
        vm.str(R.string.action_copy_path),
        vm.str(R.string.palette_copy_path_desc),
        "Ctrl+Shift+C",
        Icons.Outlined.Link,
      ) {
        vm.copyPathToClipboard()
      },
    )
    add(
      c(
        vm.str(R.string.action_quick_look),
        vm.str(R.string.palette_quick_look_desc),
        "Space",
        Icons.Outlined.Preview,
      ) {
        vm.toggleQuickLook()
      },
    )
    add(
      c(
        vm.str(R.string.action_properties),
        vm.str(R.string.palette_properties_desc),
        "Ctrl+I",
        Icons.Outlined.Info,
      ) {
        vm.showProperties()
      },
    )
    add(
      c(
        vm.str(R.string.action_undo),
        vm.str(R.string.palette_undo_desc),
        "Ctrl+Z",
        Icons.AutoMirrored.Outlined.Undo,
      ) {
        vm.undo()
      },
    )
    add(
      c(
        vm.str(R.string.action_redo),
        vm.str(R.string.palette_redo_desc),
        "Ctrl+Y",
        Icons.AutoMirrored.Outlined.Redo,
      ) {
        vm.redo()
      },
    )
    add(
      c(
        vm.str(R.string.action_select_all),
        vm.str(R.string.palette_select_all_desc),
        "Ctrl+A",
        Icons.Outlined.SelectAll,
      ) {
        vm.selectAll()
      },
    )
    add(
      c(
        vm.str(R.string.palette_invert_selection),
        vm.str(R.string.palette_invert_selection_desc),
        "Ctrl+Shift+I",
        Icons.Outlined.SelectAll,
      ) {
        vm.invertSelection()
      },
    )
    add(
      c(
        vm.str(R.string.palette_clear_selection),
        vm.str(R.string.palette_clear_selection_desc),
        "Ctrl+Shift+A",
        Icons.Outlined.SelectAll,
      ) {
        vm.clearSelection()
      },
    )
    add(
      c(
        vm.str(R.string.action_details_view),
        vm.str(R.string.palette_details_view_desc),
        "Ctrl+1",
        Icons.AutoMirrored.Outlined.ViewList,
      ) {
        vm.setViewMode(ViewMode.Details)
      },
    )
    add(
      c(
        vm.str(R.string.action_grid_view),
        vm.str(R.string.palette_grid_view_desc),
        "Ctrl+2",
        Icons.Outlined.GridView,
      ) {
        vm.setViewMode(ViewMode.Grid)
      },
    )
    add(
      c(
        vm.str(R.string.action_columns_view),
        vm.str(R.string.palette_columns_view_desc),
        "Ctrl+3",
        Icons.Outlined.ViewColumn,
      ) {
        vm.setViewMode(ViewMode.Columns)
      },
    )
    add(
      c(
        vm.str(R.string.action_list_view),
        vm.str(R.string.palette_list_view_desc),
        null,
        Icons.Outlined.ViewHeadline,
      ) {
        vm.setViewMode(ViewMode.List)
      },
    )
    add(
      c(
        if (s.dualPane) vm.str(R.string.action_close_dual_pane)
        else vm.str(R.string.action_dual_pane),
        vm.str(R.string.palette_dual_pane_desc),
        "Ctrl+4 / F3",
        Icons.Outlined.VerticalSplit,
      ) {
        vm.toggleDualPane()
      },
    )
    if (s.dualPane) {
      add(
        c(
          vm.str(R.string.palette_switch_pane),
          vm.str(R.string.palette_switch_pane_desc),
          "Tab",
          Icons.Outlined.SwapHoriz,
        ) {
          vm.switchPane()
        },
      )
      add(
        c(
          vm.str(R.string.action_copy_to_other_pane),
          vm.str(R.string.palette_copy_other_pane_desc),
          "F5",
          Icons.Outlined.ContentCopy,
        ) {
          vm.transferToOtherPane(false)
        },
      )
      add(
        c(
          vm.str(R.string.action_move_to_other_pane),
          vm.str(R.string.palette_move_other_pane_desc),
          "F6",
          Icons.AutoMirrored.Outlined.DriveFileMove,
        ) {
          vm.transferToOtherPane(true)
        },
      )
    }
    add(
      c(
        vm.str(R.string.palette_show_hidden_files),
        if (s.showHidden) vm.str(R.string.palette_currently_shown)
        else vm.str(R.string.palette_currently_hidden),
        "Ctrl+H",
        Icons.Outlined.Visibility,
      ) {
        vm.toggleHidden()
      },
    )
    add(
      c(
        vm.str(R.string.palette_toggle_sidebar),
        vm.str(R.string.palette_toggle_sidebar_desc),
        "Ctrl+\\",
        Icons.AutoMirrored.Outlined.ViewSidebar,
      ) {
        vm.toggleSidebar()
      },
    )
    add(
      c(
        vm.str(R.string.palette_toggle_details_pane),
        vm.str(R.string.palette_toggle_details_pane_desc),
        "Alt+P",
        Icons.AutoMirrored.Outlined.ViewSidebar,
      ) {
        vm.togglePreview()
      },
    )
    add(
      c(
        vm.str(R.string.palette_toggle_app_status_bar),
        vm.str(R.string.palette_app_status_bar_desc),
        null,
        Icons.AutoMirrored.Outlined.ViewSidebar,
      ) {
        vm.toggleStatusBar()
      },
    )
    add(
      c(
        vm.str(R.string.action_back),
        vm.str(R.string.palette_back_desc),
        "Alt+←",
        Icons.AutoMirrored.Outlined.ArrowBack,
      ) {
        vm.back()
      },
    )
    add(
      c(
        vm.str(R.string.palette_forward),
        vm.str(R.string.palette_forward_desc),
        "Alt+→",
        Icons.AutoMirrored.Outlined.ArrowForward,
      ) {
        vm.forward()
      },
    )
    add(
      c(
        vm.str(R.string.palette_up_one_level),
        vm.str(R.string.palette_up_one_level_desc),
        "Alt+↑",
        Icons.Outlined.ArrowUpward,
      ) {
        vm.up()
      },
    )
    add(
      c(
        vm.str(R.string.action_refresh),
        vm.str(R.string.palette_refresh_desc),
        if (s.dualPane) "Ctrl+R" else "F5 / Ctrl+R",
        Icons.Outlined.Refresh,
      ) {
        vm.refresh()
      },
    )
    add(
      c(
        vm.str(R.string.palette_edit_address),
        vm.str(R.string.palette_edit_address_desc),
        "Ctrl+L",
        Icons.Outlined.Edit,
      ) {
        vm.setAddressEditing(true)
      },
    )
    add(
      c(
        vm.str(R.string.palette_search),
        vm.str(R.string.palette_search_desc),
        "Ctrl+F",
        Icons.Outlined.Search,
      ) {
        vm.requestSearchFocus()
      },
    )
    val pinTargets =
      tab
        .selectedEntries(s.showHidden)
        .filter {
          !it.isServer &&
            !it.isShare &&
            !FsPath.isZip(it.path) &&
            !FsPath.isVirtual(it.path) &&
            !FsPath.isSafe(it.path) &&
            !vm.isInTrash(it.path)
        }
        .map { it.path }
    val effectivePinTargets = pinTargets.ifEmpty {
      listOf(tab.path).filter {
        !FsPath.isVirtual(it) && !FsPath.isSafe(it) && !FsPath.isZip(it) && !vm.isInTrash(it)
      }
    }
    val pinned = effectivePinTargets.isNotEmpty() && effectivePinTargets.all { it in s.pins }
    val pinLabel =
      when {
        pinTargets.size > 1 ->
          if (pinned) vm.str(R.string.palette_unpin_selection)
          else vm.str(R.string.palette_pin_selection)
        pinTargets.size == 1 && !tab.selectedEntries(s.showHidden).first().isDir ->
          if (pinned) vm.str(R.string.palette_unpin_file) else vm.str(R.string.palette_pin_file)
        else ->
          if (pinned) vm.str(R.string.palette_unpin_folder) else vm.str(R.string.palette_pin_folder)
      }
    add(
      c(pinLabel, vm.str(R.string.palette_pin_desc), "Ctrl+B", Icons.Outlined.PushPin) {
        vm.togglePins(effectivePinTargets)
      },
    )
    val vis = s.sidebarVisibility
    if (vis.networkAndCloud) {
      add(
        c(
          vm.str(R.string.palette_connect_server),
          vm.str(R.string.palette_connect_server_desc),
          "Ctrl+Shift+K",
          Icons.Outlined.Dns,
        ) {
          vm.showConnectDialog()
        },
      )
    }
    if (vis.googleDrive) {
      add(
        c(
          vm.str(R.string.google_drive_add_account),
          vm.str(R.string.palette_add_google_account_desc),
          null,
          Icons.Outlined.Cloud,
        ) {
          vm.requestAddGoogleAccount()
        },
      )
    }
    if (vis.oneDrive) {
      add(
        c(
          vm.str(R.string.palette_connect_onedrive),
          vm.str(R.string.palette_connect_onedrive_desc),
          null,
          Icons.Outlined.Cloud,
        ) {
          vm.showConnectOneDriveDialog()
        },
      )
    }
    if (vis.dropbox) {
      add(
        c(
          vm.str(R.string.palette_connect_dropbox),
          vm.str(R.string.palette_connect_dropbox_desc),
          null,
          Icons.Outlined.Cloud,
        ) {
          vm.showConnectDropboxDialog()
        },
      )
    }
    if (vis.networkAndCloud) {
      add(
        c(
          vm.str(R.string.palette_mount_provider),
          vm.str(R.string.palette_mount_provider_desc),
          null,
          Icons.Outlined.Dns,
        ) {
          vm.requestMountSaf()
        },
      )
      add(
        c(
          vm.str(R.string.palette_network),
          vm.str(R.string.palette_network_desc),
          null,
          Icons.Outlined.Dns,
        ) {
          vm.navigate(FsPath.SMB_ROOT)
        },
      )
    }
    if (s.picker == null) {
      add(
        c(
          vm.str(R.string.palette_open_safe_folder),
          vm.str(R.string.palette_open_safe_folder_desc),
          "Ctrl+Shift+L",
          Icons.Outlined.Lock,
        ) {
          vm.openSafeFolder()
        },
      )
      if (s.safeFolderUnlockedTabIds.isNotEmpty()) {
        add(
          c(
            vm.str(R.string.action_lock_safe_folder),
            vm.str(R.string.palette_lock_safe_folder_desc),
            "Ctrl+Shift+L",
            Icons.Outlined.Lock,
          ) {
            vm.lockSafeFolder(showToast = true)
          },
        )
      }
      val selectedItems = tab.selectedEntries(s.showHidden)
      if (FsPath.isSafe(tab.path) && selectedItems.isNotEmpty()) {
        add(
          c(
            vm.str(R.string.action_move_out_of_safe_folder),
            vm.str(R.string.palette_move_out_of_safe_folder_desc),
            null,
            Icons.AutoMirrored.Outlined.DriveFileMove,
          ) {
            vm.requestMoveOutOfSafeFolder()
          },
        )
      } else if (
        !FsPath.isSafe(tab.path) &&
          selectedItems.isNotEmpty() &&
          selectedItems.all {
            !it.isServer && !it.isShare && FsPath.isLocalFile(it.path) && !vm.isInTrash(it.path)
          }
      ) {
        add(
          c(
            vm.str(R.string.action_move_to_safe_folder),
            vm.str(R.string.palette_move_to_safe_folder_desc),
            null,
            Icons.Outlined.Lock,
          ) {
            vm.requestMoveSelectionToSafeFolder()
          },
        )
      }
      add(
        c(
          vm.str(
            if (s.showSafeFolderInSidebar) R.string.action_hide_safe_folder
            else R.string.action_show_safe_folder,
          ),
          vm.str(R.string.palette_toggle_safe_folder_sidebar_desc),
          null,
          if (s.showSafeFolderInSidebar) Icons.Outlined.VisibilityOff
          else Icons.Outlined.Visibility,
        ) {
          vm.setShowSafeFolderInSidebar(!s.showSafeFolderInSidebar)
        },
      )
    }
    add(
      c(
        vm.str(R.string.nav_trash),
        vm.str(R.string.palette_trash_desc),
        null,
        Icons.Outlined.Delete,
      ) {
        vm.navigate(FsPath.TRASH_ROOT)
      },
    )
    add(
      c(
        vm.str(R.string.action_empty_trash),
        vm.str(R.string.palette_empty_trash_desc),
        null,
        Icons.Outlined.DeleteForever,
      ) {
        vm.emptyTrash()
      },
    )
    SortKey.entries
      .filter { s.isSortKeyAvailable(it, tab.viewMode) }
      .forEach { k ->
        val l = vm.str(k.labelRes())
        add(
          c(
            vm.str(R.string.sort_by_format, l),
            vm.str(R.string.palette_sort_by_desc, l),
            null,
            Icons.Outlined.SortByAlpha,
          ) {
            vm.setSort(k, if (tab.sortKey == k) tab.sortAsc else true)
          },
        )
      }
    add(
      c(
        vm.str(R.string.action_open_in_new_window),
        vm.str(R.string.palette_new_window_desc),
        "Ctrl+N",
        Icons.Outlined.Web,
      ) {
        vm.newWindow()
      },
    )
    add(
      c(
        vm.str(R.string.palette_zoom_in),
        vm.str(R.string.palette_zoom_in_desc),
        "Ctrl+=",
        Icons.Outlined.ZoomIn,
      ) {
        vm.zoomBy(1)
      },
    )
    add(
      c(
        vm.str(R.string.palette_zoom_out),
        vm.str(R.string.palette_zoom_out_desc),
        "Ctrl+-",
        Icons.Outlined.ZoomOut,
      ) {
        vm.zoomBy(-1)
      },
    )
    add(
      c(
        vm.str(R.string.palette_reset_zoom),
        vm.str(R.string.palette_reset_zoom_desc, (s.zoom * 100).toInt()),
        "Ctrl+0",
        Icons.Outlined.ZoomIn,
      ) {
        vm.zoomBy(0)
      },
    )
    add(
      c(
        vm.str(R.string.palette_cycle_theme),
        vm.str(R.string.palette_cycle_theme_desc, vm.str(s.theme.labelRes())),
        null,
        Icons.Outlined.Contrast,
      ) {
        vm.cycleTheme()
      },
    )
    add(
      c(
        vm.str(R.string.palette_locate_folder),
        vm.str(R.string.palette_locate_folder_desc),
        "Alt+Shift+L",
        Icons.Outlined.MyLocation,
      ) {
        vm.locateInTree()
      },
    )
    add(
      c(
        vm.str(R.string.palette_collapse_tree),
        vm.str(R.string.palette_collapse_tree_desc),
        null,
        Icons.Outlined.UnfoldLess,
      ) {
        vm.collapseTree()
      },
    )
    add(
      c(
        vm.str(R.string.nav_recents),
        vm.str(R.string.palette_recents_desc),
        null,
        Icons.Outlined.History,
      ) {
        vm.navigate(FsPath.RECENTS_ROOT)
      },
    )
    if (tab.path == FsPath.RECENTS_ROOT) {
      RecentsFilter.CATEGORIES.forEach { cat ->
        val catLabel = vm.str(cat.labelRes())
        add(
          c(
            vm.str(R.string.palette_filter_recents, catLabel),
            vm.str(R.string.palette_filter_recents_desc, catLabel),
            null,
            Icons.Outlined.History,
          ) {
            vm.setRecentsFilter(tab.recentsFilter.copy(category = cat), tab.id)
          },
        )
      }
      if (!tab.recentsFilter.isDefault) {
        add(
          c(
            vm.str(R.string.palette_clear_recents_filters),
            vm.str(R.string.palette_clear_recents_filters_desc),
            null,
            Icons.Outlined.Refresh,
          ) {
            vm.setRecentsFilter(RecentsFilter(), tab.id)
          },
        )
      }
    }
    add(
      c(
        vm.str(R.string.nav_starred),
        vm.str(R.string.palette_starred_desc),
        null,
        Icons.Outlined.StarOutline,
      ) {
        vm.navigate(FsPath.STARRED_ROOT)
      },
    )
    if (vis.phone && s.phoneConnected) {
      add(
        c(
          vm.str(R.string.palette_phone_quick_access),
          vm.str(R.string.palette_phone_quick_access_desc),
          null,
          Icons.Outlined.Smartphone,
        ) {
          vm.navigate(FsPath.PHONE_ROOT)
        },
      )
    }
    if (vis.linuxFiles) {
      s.linuxRootPath?.let { linuxPath ->
        add(
          c(
            vm.str(R.string.palette_linux_files),
            vm.str(R.string.palette_linux_files_desc),
            null,
            Icons.Outlined.Dns,
          ) {
            vm.navigate(linuxPath)
          },
        )
        if (tab.selectedEntries(s.showHidden).isNotEmpty() && tab.path != linuxPath) {
          add(
            c(
              vm.str(R.string.action_copy_to_linux_files),
              vm.str(R.string.palette_copy_linux_desc),
              null,
              Icons.AutoMirrored.Outlined.DriveFileMove,
            ) {
              vm.shareWithLinux()
            },
          )
        }
      }
    }
    s.workProfiles.forEach { wp ->
      add(
        c(
          wp.label,
          vm.str(R.string.palette_work_profile_desc, wp.label),
          null,
          Icons.Outlined.Folder,
        ) {
          vm.openWorkProfile(wp)
        },
      )
    }
    add(
      c(
        vm.str(R.string.palette_toggle_star),
        vm.str(R.string.palette_toggle_star_desc),
        "Ctrl+S",
        Icons.Outlined.StarOutline,
      ) {
        vm.toggleStar()
      },
    )
    if (vis.colorTags) {
      ColorTag.entries.forEach { t ->
        val tl = vm.str(t.labelRes())
        add(
          c(
            vm.str(R.string.tooltip_color_tag, tl),
            vm.str(R.string.palette_tag_desc, tl),
            null,
            Icons.AutoMirrored.Outlined.Label,
          ) {
            vm.toggleTag(t)
          },
        )
        add(
          c(
            vm.str(R.string.palette_show_tag_items, tl),
            vm.str(R.string.palette_show_tag_items_desc, tl),
            null,
            Icons.Filled.Circle,
          ) {
            vm.navigate(FsPath.tagPath(t))
          },
        )
      }
    }
    add(
      c(
        if (s.modifiedColumn) vm.str(R.string.palette_hide_modified_column)
        else vm.str(R.string.palette_show_modified_column),
        vm.str(R.string.palette_details_column_desc),
        null,
        Icons.Outlined.History,
      ) {
        vm.toggleModifiedColumn()
      },
    )
    add(
      c(
        if (s.typeColumn) vm.str(R.string.palette_hide_type_column)
        else vm.str(R.string.palette_show_type_column),
        vm.str(R.string.palette_details_column_desc),
        null,
        Icons.Outlined.ViewColumn,
      ) {
        vm.toggleTypeColumn()
      },
    )
    add(
      c(
        if (s.sizeColumn) vm.str(R.string.palette_hide_size_column)
        else vm.str(R.string.palette_show_size_column),
        vm.str(R.string.palette_details_column_desc),
        null,
        Icons.Outlined.ViewHeadline,
      ) {
        vm.toggleSizeColumn()
      },
    )
    add(
      c(
        if (s.tagsColumn) vm.str(R.string.palette_hide_tags_column)
        else vm.str(R.string.palette_show_tags_column),
        vm.str(R.string.palette_details_column_desc),
        null,
        Icons.AutoMirrored.Outlined.Label,
      ) {
        vm.toggleTagsColumn()
      },
    )
    add(
      c(
        if (s.permsColumn) vm.str(R.string.palette_hide_perms_column)
        else vm.str(R.string.palette_show_perms_column),
        vm.str(R.string.palette_details_column_desc),
        null,
        Icons.Outlined.Lock,
      ) {
        vm.togglePermsColumn()
      },
    )
    if (tab.viewMode == ViewMode.Details) {
      val visibleCols = s.displayedMetadataColumns
      visibleCols.forEachIndexed { idx, col ->
        val label = vm.str(col.labelRes())
        if (idx > 0) {
          add(
            c(
              vm.str(R.string.palette_move_column_left, label),
              vm.str(R.string.palette_move_column_desc, label),
              null,
              Icons.AutoMirrored.Outlined.ArrowBack,
            ) {
              vm.moveColumn(col, -1)
            },
          )
        }
        if (idx < visibleCols.lastIndex) {
          add(
            c(
              vm.str(R.string.palette_move_column_right, label),
              vm.str(R.string.palette_move_column_desc, label),
              null,
              Icons.AutoMirrored.Outlined.ArrowForward,
            ) {
              vm.moveColumn(col, 1)
            },
          )
        }
      }
    }
    add(
      c(
        vm.str(R.string.action_reset_columns),
        vm.str(R.string.palette_reset_columns_desc),
        null,
        Icons.Outlined.Refresh,
      ) {
        vm.resetColumns()
      },
    )
    if (!hasDesktopCaption) {
      add(
        c(
          if (s.hideStatusBar) vm.str(R.string.palette_show_status_bar)
          else vm.str(R.string.palette_hide_status_bar),
          vm.str(R.string.palette_status_bar_desc),
          null,
          Icons.Outlined.Visibility,
        ) {
          vm.toggleHideStatusBar()
        },
      )
    }
    val one = tab.selectedEntries(s.showHidden).singleOrNull()
    if (one != null && !one.isDir && !FsPath.isSafe(one.path))
      add(
        c(
          vm.str(R.string.action_open_with),
          vm.str(R.string.palette_open_with_desc, one.name),
          null,
          Icons.Outlined.AppRegistration,
        ) {
          vm.openWith()
        },
      )
    if (one != null && vm.isBrowsableArchive(one)) {
      add(
        c(
          vm.str(R.string.action_browse_archive),
          vm.str(R.string.palette_browse_archive_desc, one.name),
          null,
          Icons.Outlined.FolderZip,
        ) {
          vm.browseArchive(one.path)
        },
      )
      add(
        c(
          vm.str(R.string.action_extract_archive_here),
          vm.str(R.string.palette_extract_one_desc, one.name),
          null,
          Icons.Outlined.Unarchive,
        ) {
          vm.extractSelection()
        },
      )
    } else if (tab.selectedEntries(s.showHidden).any { vm.isBrowsableArchive(it) }) {
      add(
        c(
          vm.str(R.string.action_extract_archive_here),
          vm.str(R.string.palette_extract_many_desc),
          null,
          Icons.Outlined.Unarchive,
        ) {
          vm.extractSelection()
        },
      )
    }
    if (one != null && (tab.searchResults != null || FsPath.isCollection(tab.path))) {
      add(
        c(
          vm.str(R.string.action_show_in_enclosing_folder),
          vm.str(R.string.palette_show_in_enclosing_desc, one.name),
          null,
          Icons.Outlined.FindInPage,
        ) {
          vm.showInEnclosingFolder(one.path)
        },
      )
    }
    add(
      c(
        vm.str(R.string.action_settings),
        vm.str(R.string.palette_settings_desc),
        "Ctrl+,",
        Icons.Outlined.Settings,
      ) {
        vm.showSettings()
      },
    )
    add(
      c(
        vm.str(R.string.action_customize_sidebar),
        vm.str(R.string.palette_customize_sidebar_desc),
        null,
        Icons.Outlined.Settings,
      ) {
        vm.showSettings(com.droid.wayfinder.data.SettingsSection.Integrations)
      },
    )
    if (s.picker == null && com.droid.wayfinder.BooklightAppSearchSync.isSupported()) {
      add(
        c(
          if (s.booklightSearchEnabled) vm.str(R.string.palette_disable_booklight)
          else vm.str(R.string.palette_enable_booklight),
          vm.str(R.string.palette_booklight_desc),
          null,
          Icons.Outlined.Search,
        ) {
          vm.setBooklightSearchEnabled(!s.booklightSearchEnabled)
        },
      )
      if (s.booklightSearchEnabled) {
        add(
          c(
            vm.str(R.string.palette_rebuild_booklight),
            vm.str(R.string.palette_rebuild_booklight_desc),
            null,
            Icons.Outlined.Refresh,
          ) {
            vm.rebuildBooklightIndex()
          },
        )
      }
    }
    add(
      c(
        vm.str(R.string.action_default_file_handler),
        vm.str(R.string.palette_default_file_handler_desc),
        null,
        Icons.Outlined.AppRegistration,
      ) {
        vm.showDefaultHandlerDialog()
      },
    )
    add(
      c(
        vm.str(R.string.action_replay_onboarding),
        vm.str(R.string.palette_replay_onboarding_desc),
        null,
        Icons.Outlined.Info,
      ) {
        vm.startOnboardingReplay()
      },
    )
    add(
      c(
        vm.str(R.string.shortcut_help),
        vm.str(R.string.palette_shortcuts_desc),
        "F1",
        Icons.Outlined.Keyboard,
      ) {
        vm.showDialog(Dialog.Shortcuts)
      },
    )
    add(
      c(
        vm.str(R.string.settings_about_title),
        vm.str(R.string.palette_about_desc),
        null,
        Icons.Outlined.Info,
      ) {
        vm.showDialog(Dialog.About)
      },
    )
  }
}

/** "Jump to" targets: pinned, recent and storage roots, plus sub-folders of the current folder. */
fun paletteFolders(vm: BrowserViewModel, s: AppState): List<PaletteItem> {
  val seen = HashSet<String>()
  val out = ArrayList<PaletteItem>()
  fun add(path: String, kind: String) {
    if (!seen.add(path)) return
    val subtitle = if (FsPath.isDropbox(path)) s.displayPath(path) else path
    out +=
      PaletteItem(s.titleOf(path), "$kind • $subtitle", null, Icons.Outlined.Folder) {
        vm.navigate(path)
      }
  }
  val vis = s.sidebarVisibility
  s.pins.forEach { add(it, vm.str(R.string.pinned_section)) }
  s.roots
    .filter {
      vis.linuxFiles ||
        !com.droid.wayfinder.data.GooglebookEcosystem.isLinuxLocation(
          it.path,
          it.label,
          s.linuxRootPath,
        )
    }
    .forEach { add(it.path, vm.str(R.string.palette_kind_storage)) }
  if (vis.oneDrive)
    s.oneDriveAccounts.forEach { add(it.rootPath, vm.str(R.string.palette_kind_onedrive)) }
  if (vis.dropbox) {
    val kind = vm.str(R.string.palette_kind_dropbox)
    s.dropboxAccounts.forEach { acc ->
      if (seen.add(acc.rootPath)) {
        val detail = acc.email.ifBlank { acc.displayName.ifBlank { acc.sidebarTitle } }
        out +=
          PaletteItem(acc.sidebarTitle, "$kind • $detail", null, Icons.Outlined.Folder) {
            vm.navigate(acc.rootPath)
          }
      }
    }
  }
  if (vis.phone && s.phoneConnected) add(FsPath.PHONE_ROOT, vm.str(R.string.quick_access_section))
  s.recentFolders.forEach { add(it, vm.str(R.string.nav_recents)) }
  s.active
    .visible(s.showHidden)
    .filter { it.isDir && !it.isServer }
    .forEach { add(it.path, vm.str(R.string.palette_kind_current_folder)) }
  return out
}

@Composable
fun CommandPalette(
  vm: BrowserViewModel,
  s: AppState,
  windowId: Int = 0,
  currentDisplayId: Int = android.view.Display.DEFAULT_DISPLAY,
  connectedDisplays: List<com.droid.wayfinder.data.DisplayTarget> = emptyList(),
) {
  val cs = MaterialTheme.colorScheme
  val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
  val hasDesktopCaption = WindowInsets.captionBar.getTop(LocalDensity.current) > 0
  val registryRev by com.droid.wayfinder.data.TabTransferRegistry.revision.collectAsState()
  var query by remember { mutableStateOf("") }
  var index by remember { mutableIntStateOf(0) }
  val fr = remember { FocusRequester() }
  val listState = rememberLazyListState()
  val commands =
    remember(
      s.tabs,
      s.activeId,
      s.active.path,
      s.active.entries,
      s.active.recentsFilter,
      s.active.selection,
      s.active.viewMode,
      s.active.sortKey,
      s.active.sortAsc,
      s.dualPane,
      s.pins,
      s.oneDriveAccounts,
      s.dropboxAccounts,
      s.recentFolders,
      s.showHidden,
      s.theme,
      s.zoom,
      s.modifiedColumn,
      s.typeColumn,
      s.sizeColumn,
      s.tagsColumn,
      s.permsColumn,
      s.columnOrder,
      s.columnWidths,
      s.sidebarVisibility,
      s.activeDetailsWidthDp,
      s.activeFontScale,
      s.statusBarVisible,
      s.hideStatusBar,
      s.showSafeFolderInSidebar,
      s.safeFolderConfigured,
      s.safeFolderUnlockedTabIds,
      hasDesktopCaption,
      windowId,
      currentDisplayId,
      connectedDisplays,
      registryRev,
      isRtl,
    ) {
      paletteCommands(
        vm,
        s,
        hasDesktopCaption,
        windowId,
        currentDisplayId,
        connectedDisplays,
        isRtl,
      ) to paletteFolders(vm, s)
    }
  val results =
    remember(query, commands) {
      val (cmds, folders) = commands
      if (query.isBlank()) cmds + folders.take(12)
      else
        (cmds + folders)
          .mapNotNull { item ->
            val score =
              fuzzyScore(query, item.name)?.plus(100)
                ?: fuzzyScore(query, item.description)?.minus(200)
            score?.let { item to it }
          }
          .sortedByDescending { it.second }
          .map { it.first }
          .take(60)
    }
  LaunchedEffect(Unit) { fr.requestFocus() }
  LaunchedEffect(results) {
    index = 0
    if (results.isNotEmpty()) listState.scrollToItem(0)
  }
  LaunchedEffect(index) {
    val info = listState.layoutInfo.visibleItemsInfo
    if (info.isNotEmpty() && (index <= info.first().index || index >= info.last().index))
      listState.animateScrollToItem((index - 3).coerceAtLeast(0))
  }
  fun run(item: PaletteItem) {
    vm.closePalette()
    item.action()
  }

  Box(
    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.32f)).clickable(
      remember { MutableInteractionSource() },
      indication = null,
    ) {
      vm.closePalette()
    },
    contentAlignment = Alignment.TopCenter,
  ) {
    Surface(
      Modifier.padding(top = 72.dp, start = 24.dp, end = 24.dp)
        .widthIn(max = 640.dp)
        .fillMaxWidth(),
      shape = RoundedCornerShape(20.dp),
      color = cs.surfaceContainerHigh,
      shadowElevation = 12.dp,
    ) {
      Column {
        Row(
          Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Icon(Icons.Outlined.Search, null, Modifier.size(20.dp), tint = cs.onSurfaceVariant)
          Box(
            Modifier.weight(1f).padding(start = 12.dp),
            contentAlignment = Alignment.CenterStart,
          ) {
            if (query.isEmpty())
              Text(
                stringResource(R.string.palette_placeholder),
                style = MaterialTheme.typography.bodyLarge,
                color = cs.onSurfaceVariant,
              )
            BasicTextField(
              query,
              { query = it },
              Modifier.fillMaxWidth()
                .focusRequester(fr)
                .onFocusChanged { vm.setTextFocus(it.isFocused) }
                .onPreviewKeyEvent { e ->
                  if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                  when (e.key) {
                    Key.DirectionDown -> {
                      if (results.isNotEmpty()) index = (index + 1) % results.size
                      true
                    }
                    Key.DirectionUp -> {
                      if (results.isNotEmpty()) index = (index - 1).mod(results.size)
                      true
                    }
                    Key.PageDown -> {
                      index = (index + 8).coerceAtMost((results.size - 1).coerceAtLeast(0))
                      true
                    }
                    Key.PageUp -> {
                      index = (index - 8).coerceAtLeast(0)
                      true
                    }
                    Key.Enter,
                    Key.NumPadEnter -> {
                      results.getOrNull(index)?.let { run(it) }
                      true
                    }
                    Key.Escape -> {
                      vm.closePalette()
                      true
                    }
                    Key.Tab -> true
                    else -> false
                  }
                },
              singleLine = true,
              textStyle = MaterialTheme.typography.bodyLarge.copy(color = cs.onSurface),
              cursorBrush = SolidColor(cs.primary),
            )
          }
        }
        HorizontalDivider(color = cs.outlineVariant)
        if (results.isEmpty()) {
          Text(
            stringResource(R.string.palette_empty),
            Modifier.padding(20.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
          )
        } else
          LazyColumn(Modifier.heightIn(max = 420.dp).fillMaxWidth(), listState) {
            itemsIndexed(results) { i, item ->
              val sel = i == index
              Row(
                Modifier.fillMaxWidth()
                  .padding(horizontal = 6.dp, vertical = 1.dp)
                  .clip(RoundedCornerShape(12.dp))
                  .background(if (sel) cs.secondaryContainer else Color.Transparent)
                  .clickable { run(item) }
                  .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
              ) {
                Icon(
                  item.icon,
                  null,
                  Modifier.size(20.dp),
                  tint = if (sel) cs.onSecondaryContainer else cs.onSurfaceVariant,
                )
                Column(Modifier.weight(1f)) {
                  Text(
                    item.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (sel) cs.onSecondaryContainer else cs.onSurface,
                  )
                  Text(
                    item.description,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = cs.onSurfaceVariant,
                  )
                }
                if (item.shortcut != null)
                  Text(
                    item.shortcut,
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurfaceVariant,
                  )
              }
            }
          }
      }
    }
  }
}
