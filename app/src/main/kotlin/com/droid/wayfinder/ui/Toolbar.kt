// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.automirrored.outlined.Redo
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.outlined.VerticalSplit
import androidx.compose.material.icons.outlined.ViewColumn
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.outlined.AppRegistration
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.CopyAll
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.ViewHeadline
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.automirrored.outlined.KeyboardReturn
import androidx.compose.material.icons.automirrored.outlined.KeyboardTab
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.droid.wayfinder.R
import com.droid.wayfinder.data.AddressSuggestion
import com.droid.wayfinder.data.DirectoryIndex
import com.droid.wayfinder.data.DirectorySource
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.ModifiedRange
import com.droid.wayfinder.data.RecentsFilter
import com.droid.wayfinder.data.SearchCategory
import com.droid.wayfinder.data.SearchScope
import com.droid.wayfinder.data.SelectionToolbarState
import com.droid.wayfinder.data.SortKey
import com.droid.wayfinder.data.ViewMode
import com.droid.wayfinder.data.computeAddressInlineHint
import com.droid.wayfinder.data.sanitizeAddressDisplay
import com.droid.wayfinder.data.selectionToolbarState

@Composable
fun Toolbar(
    vm: BrowserViewModel,
    s: AppState,
    hasDesktopCaption: Boolean = WindowInsets.captionBar.getTop(LocalDensity.current) > 0,
) {
    val cs = MaterialTheme.colorScheme
    val tab = s.active
    val focusManager = LocalFocusManager.current
    var compactSearchOpen by remember { mutableStateOf(false) }
    var searchFocusPending by remember { mutableStateOf(false) }
    var searchFieldFocused by remember { mutableStateOf(false) }
    var lastHandledFocusSearch by remember { mutableStateOf(s.focusSearch) }
    BoxWithConstraints(Modifier.fillMaxWidth().background(cs.surfaceContainerLow)) {
        val wide = maxWidth
        val isCompact = wide < 600.dp
        val isNarrowCompact = wide < 480.dp
        LaunchedEffect(s.focusSearch) {
            if (s.focusSearch > lastHandledFocusSearch) {
                lastHandledFocusSearch = s.focusSearch
                if (s.addressEditing) vm.setAddressEditing(false)
                searchFocusPending = true
                if (isCompact) compactSearchOpen = true
            }
        }
        LaunchedEffect(s.addressEditing) {
            if (s.addressEditing) {
                searchFocusPending = false
                compactSearchOpen = false
            }
        }
        LaunchedEffect(isCompact) {
            if (!isCompact && compactSearchOpen) compactSearchOpen = false
        }
        val showExpandedCompactAddress = isCompact && s.addressEditing
        val showExpandedCompactSearch = isCompact && !s.addressEditing && (compactSearchOpen || tab.query.isNotEmpty())
        val iconBtnColors = IconButtonDefaults.iconButtonColors(
            contentColor = cs.onSurfaceVariant,
            disabledContentColor = cs.onSurface.copy(alpha = 0.38f),
        )
        val selectedEntries = remember(tab.entries, tab.searchResults, tab.recentsFilter, tab.recentsNowMs, tab.selection, s.showHidden) {
            if (tab.selection.isEmpty()) emptyList()
            else tab.visible(s.showHidden).filter { it.path in tab.selection }
        }
        val showRecentsFilterRow = tab.query.isBlank() && tab.path == FsPath.RECENTS_ROOT && !showExpandedCompactAddress
        val hasSubFilterRow = tab.query.isNotBlank() || showRecentsFilterRow
        val tabInTrash = remember(tab.path) { vm.isInTrash(tab.path) }
        val selectionActions = remember(tab.path, selectedEntries, tabInTrash) {
            selectionToolbarState(tab.path, selectedEntries, inTrash = tabInTrash)
        }
        val inputTakesPrecedence = s.addressEditing || searchFocusPending || searchFieldFocused || tab.query.isNotEmpty() || showExpandedCompactSearch
        val compactSelection = wide <= 960.dp && selectionActions.showToolbarActions && !inputTakesPrecedence
        // The file operations row replaces the contextual selection bar/actions while it shows.
        val fileOpsRow = s.showsFileOpsBar(isCompact, hasDesktopCaption)
        val showCompactSelectionMode = compactSelection && !fileOpsRow
        BackHandler(enabled = s.addressEditing) {
            vm.setAddressEditing(false)
            vm.setTextFocus(false)
            focusManager.clearFocus()
        }
        BackHandler(enabled = showExpandedCompactSearch && !showCompactSelectionMode) {
            vm.setQuery("")
            focusManager.clearFocus()
            compactSearchOpen = false
            searchFocusPending = false
        }
        BackHandler(enabled = compactSelection) {
            vm.clearSelection()
        }
        Column(Modifier.fillMaxWidth()) {
        if (showCompactSelectionMode) {
            CompactSelectionBar(vm, s, selectedEntries, selectionActions, wide, hasSubFilterRow)
        } else {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showExpandedCompactAddress) {
                ActionTooltip(stringResource(R.string.action_close_address)) {
                    IconButton(
                        {
                            vm.setAddressEditing(false)
                            vm.setTextFocus(false)
                            focusManager.clearFocus()
                        },
                        Modifier.size(48.dp).focusRing(CircleShape),
                        colors = iconBtnColors,
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.action_close_address))
                    }
                }
                PathBar(vm, s, Modifier.weight(1f))
                OverflowMenu(
                    vm = vm,
                    s = s,
                    showViewItems = true,
                    showSortItems = true,
                    hasDesktopCaption = hasDesktopCaption,
                    isCompactViewport = true,
                    showCompactNavItems = isNarrowCompact,
                    hasSubFilterRow = hasSubFilterRow,
                )
            } else if (showExpandedCompactSearch) {
                ActionTooltip(stringResource(R.string.action_close_search)) {
                    IconButton(
                        {
                            vm.setQuery("")
                            focusManager.clearFocus()
                            compactSearchOpen = false
                            searchFocusPending = false
                        },
                        Modifier.size(48.dp).focusRing(CircleShape),
                        colors = iconBtnColors,
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.action_close_search))
                    }
                }
                SearchField(
                    vm = vm,
                    s = s,
                    modifier = Modifier.weight(1f),
                    autoFocusOnMount = compactSearchOpen,
                    focusRequested = searchFocusPending,
                    onFocusChange = { searchFieldFocused = it },
                    onFocusRequestConsumed = { searchFocusPending = false },
                    onEscapeCollapse = {
                        compactSearchOpen = false
                        searchFocusPending = false
                    },
                )
                OverflowMenu(
                    vm = vm,
                    s = s,
                    showViewItems = true,
                    showSortItems = true,
                    hasDesktopCaption = hasDesktopCaption,
                    isCompactViewport = true,
                    showCompactNavItems = isNarrowCompact,
                    hasSubFilterRow = hasSubFilterRow,
                )
            } else {
                if (isCompact) {
                    ActionTooltip(stringResource(R.string.nav_open_sidebar)) {
                        IconButton(
                            { vm.toggleCompactSidebar() },
                            Modifier.size(48.dp).focusRing(CircleShape),
                            colors = iconBtnColors,
                        ) {
                            Icon(Icons.Outlined.Menu, stringResource(R.string.nav_open_sidebar))
                        }
                    }
                }
                NavButton(
                    icon = Icons.AutoMirrored.Outlined.ArrowBack,
                    tooltip = stringResource(R.string.tooltip_back),
                    contentDesc = stringResource(R.string.action_back),
                    enabled = tab.canGoBack,
                ) { vm.back() }
                if (!isNarrowCompact) {
                    NavButton(
                        icon = Icons.AutoMirrored.Outlined.ArrowForward,
                        tooltip = stringResource(R.string.tooltip_forward),
                        contentDesc = stringResource(R.string.palette_forward),
                        enabled = tab.canGoForward,
                    ) { vm.forward() }
                }
                NavButton(
                    icon = Icons.Outlined.ArrowUpward,
                    tooltip = stringResource(R.string.tooltip_up),
                    contentDesc = stringResource(R.string.action_up),
                    enabled = FsPath.parent(tab.path) != null,
                ) { vm.up() }
                PathBar(vm, s, Modifier.weight(1f))
                if (!isNarrowCompact) {
                    val refreshTooltip = stringResource(if (s.dualPane) R.string.tooltip_refresh_ctrl_r else R.string.tooltip_refresh_f5)
                    val refreshDesc = stringResource(R.string.action_refresh)
                    ActionTooltip(refreshTooltip) {
                        IconButton({ vm.refresh() }, Modifier.size(48.dp).focusRing(CircleShape), colors = iconBtnColors) {
                            Icon(Icons.Outlined.Refresh, refreshDesc)
                        }
                    }
                }
                if (wide > 1120.dp) {
                    ActionTooltip(stringResource(R.string.tooltip_undo)) {
                        IconButton({ vm.undo() }, Modifier.size(48.dp).focusRing(CircleShape), enabled = s.canUndo, colors = iconBtnColors) {
                            Icon(Icons.AutoMirrored.Outlined.Undo, stringResource(R.string.action_undo))
                        }
                    }
                    ActionTooltip(stringResource(R.string.tooltip_redo)) {
                        IconButton({ vm.redo() }, Modifier.size(48.dp).focusRing(CircleShape), enabled = s.canRedo, colors = iconBtnColors) {
                            Icon(Icons.AutoMirrored.Outlined.Redo, stringResource(R.string.action_redo))
                        }
                    }
                }
                if (isCompact) {
                    ActionTooltip(stringResource(R.string.search_placeholder)) {
                        IconButton(
                            {
                                compactSearchOpen = true
                                vm.requestSearchFocus()
                            },
                            Modifier.size(48.dp).focusRing(CircleShape),
                            colors = iconBtnColors,
                        ) {
                            Icon(Icons.Outlined.Search, stringResource(R.string.search_placeholder))
                        }
                    }
                } else {
                    SearchField(
                        vm = vm,
                        s = s,
                        modifier = Modifier.width(if (wide > 1160.dp) 260.dp else if (wide > 1000.dp) 200.dp else 176.dp),
                        focusRequested = searchFocusPending,
                        onFocusChange = { searchFieldFocused = it },
                        onFocusRequestConsumed = { searchFocusPending = false },
                        onEscapeCollapse = { searchFocusPending = false },
                    )
                }
                if (wide > 960.dp) {
                    if (selectionActions.showToolbarActions && !fileOpsRow) SelectionActions(vm, selectionActions)
                    else ViewToggle(vm, tab.viewMode, s.dualPane, spotlightActive = s.onboarding.isSpotlight)
                }
                if (wide > 760.dp) SortButton(vm, s)
                OverflowMenu(
                    vm = vm,
                    s = s,
                    showViewItems = wide <= 960.dp || (selectionActions.showToolbarActions && !fileOpsRow),
                    showSortItems = wide <= 760.dp,
                    hasDesktopCaption = hasDesktopCaption,
                    isCompactViewport = isCompact,
                    showCompactNavItems = isNarrowCompact,
                    hasSubFilterRow = hasSubFilterRow,
                )
            }
        }
        }
        if (tab.query.isNotBlank()) SearchFilterRow(vm, tab)
        else if (showRecentsFilterRow) RecentsFilterRow(vm, tab, wide)
        }
        if (tab.loading || tab.searching) {
            LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp).align(Alignment.BottomStart))
        }
    }
}

@Composable
private fun NavButton(icon: ImageVector, tooltip: String, contentDesc: String, enabled: Boolean, onClick: () -> Unit) {
    ActionTooltip(tooltip) {
        FilledTonalIconButton(onClick, Modifier.size(48.dp).focusRing(CircleShape), enabled = enabled) { Icon(icon, contentDesc, Modifier.size(20.dp)) }
    }
}

private fun sanitizeLocalResolvedAddress(raw: String): String? {
    val slashNormalized = raw.replace('\\', '/')
    val zipParts = FsPath.zipSplit(slashNormalized)
    if (zipParts != null) {
        val (archive, inner) = zipParts
        val archSegs = archive.split('/').filter { it.isNotEmpty() }
        if (archSegs.isEmpty() || archSegs.size > FsPath.MAX_DEPTH ||
            archSegs.any { !FsPath.isSafeName(it) || it == ".Wayfinder-Trash" }
        ) {
            return null
        }
        val cleanArchive = "/" + archSegs.joinToString("/")
        if (DirectoryIndex.FORBIDDEN_LOCAL_PREFIXES.any { FsPath.isWithin(it, cleanArchive) }) return null
        if (DirectoryIndex.hasRestrictedAndroidAppSegment(cleanArchive)) return null
        if (inner.isEmpty()) return "$cleanArchive!"
        val innerSegs = inner.split('/').filter { it.isNotEmpty() }
        if (innerSegs.size > FsPath.MAX_DEPTH ||
            innerSegs.any { !FsPath.isSafeName(it) || it == ".Wayfinder-Trash" }
        ) {
            return null
        }
        return "$cleanArchive!/${innerSegs.joinToString("/")}"
    }
    val segs = slashNormalized.split('/').filter { it.isNotEmpty() }
    if (segs.isEmpty() || segs.size > FsPath.MAX_DEPTH ||
        segs.any { !FsPath.isSafeName(it) || it == ".Wayfinder-Trash" }
    ) {
        return null
    }
    val clean = "/" + segs.joinToString("/")
    if (DirectoryIndex.FORBIDDEN_LOCAL_PREFIXES.any { FsPath.isWithin(it, clean) }) return null
    if (DirectoryIndex.hasRestrictedAndroidAppSegment(clean)) return null
    return clean
}

internal fun resolveAddress(
    input: String,
    s: AppState? = null,
    allowPrimaryRelativeFallback: Boolean = true,
): String? {
    val t = input.trim()
    if (t.isEmpty() || t.length > DirectoryIndex.MAX_PATH_CHARS) return null
    if (t.any { it == '\u0000' || it < ' ' || it == '\u007f' }) return null
    when {
        t.startsWith("//") && t.substring(2).substringBefore('/').substringBefore('\\').let {
            it.isNotEmpty() && it != "." && it != ".."
        } -> return null
        t.startsWith("/") -> return sanitizeLocalResolvedAddress(t)
        t == "~" || t.startsWith("~/") || t.startsWith("~\\") -> {
            val primaryRoot = s?.primaryRootPath ?: return null
            val rawSub = if (t.length > 1) t.substring(2).replace('\\', '/').trim('/') else ""
            if (rawSub.isEmpty()) return sanitizeLocalResolvedAddress(primaryRoot)
            val subSegs = rawSub.split('/').filter { it.isNotEmpty() }
            return if (subSegs.isNotEmpty() && subSegs.size <= FsPath.MAX_DEPTH &&
                subSegs.all { FsPath.isSafeName(it) && !it.contains('\\') && it != ".Wayfinder-Trash" }
            ) {
                sanitizeLocalResolvedAddress("$primaryRoot/${subSegs.joinToString("/")}")
            } else null
        }
        t.equals("trash", true) -> return FsPath.TRASH_ROOT
        t.equals("network", true) -> return FsPath.SMB_ROOT
        t.equals("recents", true) || t == FsPath.RECENTS_ROOT -> return FsPath.RECENTS_ROOT
        t.equals("starred", true) || t == FsPath.STARRED_ROOT -> return FsPath.STARRED_ROOT
        t.startsWith(FsPath.TAG_PREFIX) && FsPath.tagOf(t) != null -> return t
        FsPath.isPhone(t) -> {
            val sub = t.removePrefix(FsPath.PHONE_ROOT).trim('/')
            if (sub.isEmpty()) return FsPath.PHONE_ROOT
            val segs = sub.split('/').filter { it.isNotEmpty() }
            return if (segs.isNotEmpty() && segs.size <= FsPath.MAX_DEPTH &&
                segs.all { FsPath.isSafeName(it) && !it.contains('\\') && it != ".Wayfinder-Trash" }
            ) {
                "${FsPath.PHONE_ROOT}${segs.joinToString("/")}"
            } else null
        }
        FsPath.isOneDrive(t) -> {
            val rest = t.removePrefix("onedrive://").trim('/')
            val segs = rest.split('/').filter { it.isNotEmpty() }
            return if (segs.isNotEmpty() && segs.size <= FsPath.MAX_DEPTH &&
                segs.all { FsPath.isSafeName(it) && !it.contains('\\') && it != ".Wayfinder-Trash" }
            ) {
                "onedrive://${segs.joinToString("/")}"
            } else null
        }
        FsPath.isDropbox(t) -> {
            val rest = t.removePrefix("dropbox://").trim('/')
            val segs = rest.split('/').filter { it.isNotEmpty() }
            return if (segs.isNotEmpty() && segs.size <= FsPath.MAX_DEPTH &&
                segs.all { FsPath.isSafeName(it) && !it.contains('\\') && it != ".Wayfinder-Trash" }
            ) {
                "dropbox://${segs.joinToString("/")}"
            } else null
        }
        FsPath.isDoc(t) -> {
            val rest = t.removePrefix("doc://").trimEnd('/')
            if (rest.isEmpty() || rest.contains('\\')) return null
            val rawSegs = rest.split('/')
            return if (rawSegs.size <= FsPath.MAX_DEPTH && rawSegs.none { it == "." || it == ".." || it == ".Wayfinder-Trash" }) {
                "doc://$rest"
            } else null
        }
    }
    if (t.equals("phone", ignoreCase = true) || t.startsWith("phone/", ignoreCase = true) || t.startsWith("phone\\", ignoreCase = true)) {
        val rawSub = if (t.length > 5) t.substring(6).replace('\\', '/').trim('/') else ""
        val subSegs = if (rawSub.isEmpty()) emptyList() else rawSub.split('/').filter { it.isNotEmpty() }
        if (rawSub.isNotEmpty() && (
                subSegs.isEmpty() || subSegs.size > FsPath.MAX_DEPTH ||
                    subSegs.any { !FsPath.isSafeName(it) || it.contains('\\') || it == ".Wayfinder-Trash" }
                )
        ) {
            return null
        }
        val cleanSub = subSegs.joinToString("/")
        val phoneRoot = s?.pairedPhone?.takeIf { it.isMounted && it.path != FsPath.PHONE_ROOT }?.path
        return when {
            phoneRoot != null && FsPath.isDoc(phoneRoot) -> com.droid.wayfinder.data.SystemDocumentsBridge.childPath(phoneRoot, cleanSub)
            phoneRoot != null -> {
                val cand = if (cleanSub.isEmpty()) FsPath.normalize(phoneRoot) else FsPath.normalize("$phoneRoot/$cleanSub")
                if (FsPath.isLocal(cand)) sanitizeLocalResolvedAddress(cand) else cand
            }
            cleanSub.isEmpty() -> FsPath.PHONE_ROOT
            else -> FsPath.normalize("${FsPath.PHONE_ROOT}$cleanSub")
        }
    }
    if (s != null) {
        val normalizedSlashes = t.replace('\\', '/')
        val match = s.rootLabels.entries
            .sortedByDescending { it.value.length }
            .firstOrNull { (_, label) ->
                label.isNotBlank() && (
                    normalizedSlashes.equals(label, ignoreCase = true) ||
                        normalizedSlashes.startsWith("$label/", ignoreCase = true)
                    )
            }
        if (match != null) {
            val (rootPath, label) = match
            val rawSub = if (normalizedSlashes.length > label.length) normalizedSlashes.substring(label.length + 1).trim('/') else ""
            val subSegs = if (rawSub.isEmpty()) emptyList() else rawSub.split('/').filter { it.isNotEmpty() }
            if (rawSub.isNotEmpty() && (
                    subSegs.isEmpty() || subSegs.size > FsPath.MAX_DEPTH ||
                        subSegs.any { !FsPath.isSafeName(it) || it.contains('\\') || it == ".Wayfinder-Trash" }
                    )
            ) {
                return null
            }
            val cleanSub = subSegs.joinToString("/")
            return when {
                cleanSub.isEmpty() -> if (FsPath.isLocal(rootPath)) sanitizeLocalResolvedAddress(rootPath) else FsPath.normalize(rootPath)
                FsPath.isDoc(rootPath) -> com.droid.wayfinder.data.SystemDocumentsBridge.childPath(rootPath, cleanSub)
                FsPath.isLocal(rootPath) -> sanitizeLocalResolvedAddress("$rootPath/$cleanSub")
                else -> FsPath.normalize("$rootPath/$cleanSub")
            }
        }
        val primaryRoot = s.primaryRootPath
        if (allowPrimaryRelativeFallback && primaryRoot != null &&
            !t.contains("://") && !t.startsWith("\\\\") && !t.startsWith("~")
        ) {
            val segs = normalizedSlashes.split('/').filter { it.isNotEmpty() }
            val firstSeg = segs.firstOrNull().orEmpty()
            val looksLikeAuthority = firstSeg.any { it == '@' || it == ':' || it == '[' || it == ']' }
            if (!looksLikeAuthority && segs.isNotEmpty() && segs.size <= FsPath.MAX_DEPTH &&
                segs.all { FsPath.isSafeName(it) && !it.contains('\\') && it != ".Wayfinder-Trash" }
            ) {
                return sanitizeLocalResolvedAddress("$primaryRoot/${segs.joinToString("/")}")
            }
        }
    }
    // Network addresses (smb://, \\server\share, dav(s)://, ftp(s)://, saf://, bare host/share) go through BrowserViewModel.openAddress.
    return null
}

@Composable
private fun PathBar(vm: BrowserViewModel, s: AppState, modifier: Modifier) {
    val cs = MaterialTheme.colorScheme
    val tab = s.active
    val shape = RoundedCornerShape(24.dp)
    val addressBarA11yLabel = stringResource(R.string.a11y_address_bar)
    if (s.addressEditing) {
        val fr = remember { FocusRequester() }
        val focusManager = LocalFocusManager.current
        val density = LocalDensity.current
        val initialAddress = remember(tab.id, tab.path, s.rootLabels, s.roots) {
            if (vm.isInTrash(tab.path)) "" else sanitizeAddressDisplay(s.addressBarPath(tab.path))
        }
        var tf by remember(tab.id, tab.path) { mutableStateOf(TextFieldValue(initialAddress, TextRange(0, initialAddress.length))) }
        var userEdited by remember(tab.id, tab.path) { mutableStateOf(false) }
        var dropdownDismissed by remember(tab.id, tab.path) { mutableStateOf(false) }
        var selectedIndex by remember(tab.id, tab.path) { mutableIntStateOf(0) }
        var userMovedSelection by remember(tab.id, tab.path) { mutableStateOf(false) }
        var textOverflowing by remember { mutableStateOf(false) }
        var barSize by remember { mutableStateOf(IntSize.Zero) }
        var hadFocus by remember(tab.id) { mutableStateOf(false) }

        val suggestions = remember(tf.text, userEdited, s.directoryIndex, s.rootLabels, s.primaryRootPath, tab.path, s.showHidden, s.picker?.mode) {
            if (!userEdited) emptyList()
            else s.directoryIndex.suggest(
                query = tf.text,
                rootLabels = s.rootLabels,
                currentPath = tab.path,
                showHidden = s.showHidden,
                compactRootPath = s.primaryRootPath,
                pickerMode = s.picker?.mode,
            )
        }
        val clampedIndex = if (suggestions.isEmpty()) 0 else selectedIndex.coerceIn(0, suggestions.lastIndex)
        val dropdownOpen = !dropdownDismissed && suggestions.isNotEmpty()
        val activeSuggestion = if (dropdownOpen) suggestions.getOrNull(clampedIndex) else null
        val canFillSuggestion = activeSuggestion != null &&
            !tf.text.trim().replace('\\', '/').trimEnd('/').equals(activeSuggestion.completionText.trimEnd('/'), ignoreCase = true)
        val inlineHint = remember(tf.text, tf.selection, activeSuggestion, textOverflowing) {
            if (activeSuggestion == null || textOverflowing || !tf.selection.collapsed || tf.selection.end != tf.text.length) {
                null
            } else {
                computeAddressInlineHint(tf.text, activeSuggestion)
            }
        }

        BackHandler(enabled = dropdownOpen) {
            dropdownDismissed = true
        }

        fun fillSuggestion(suggestion: AddressSuggestion) {
            val completed = suggestion.completionText
            tf = TextFieldValue(completed, TextRange(completed.length))
            userEdited = true
            dropdownDismissed = false
            selectedIndex = 0
            userMovedSelection = false
            vm.onAddressInputChanged(completed)
        }

        fun submitAddress() {
            if (!userEdited && tf.text == initialAddress) {
                hadFocus = false
                vm.setAddressEditing(false)
                vm.setTextFocus(false)
                focusManager.clearFocus()
                return
            }
            hadFocus = false
            vm.setTextFocus(false)
            focusManager.clearFocus()
            vm.submitAddressInput(
                rawInput = tf.text,
                suggestionPath = activeSuggestion?.path,
                userPickedSuggestion = userMovedSelection,
            )
        }

        LaunchedEffect(canFillSuggestion) { vm.setAddressTabCompletable(canFillSuggestion) }
        DisposableEffect(tab.id) {
            onDispose {
                vm.setAddressTabCompletable(false)
                if (hadFocus) {
                    hadFocus = false
                    vm.setTextFocus(false)
                }
            }
        }
        LaunchedEffect(tab.id) { fr.requestFocus() }

        val ltrBodyStyle = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr)
        val liveAnnouncement = if (activeSuggestion != null) {
            stringResource(
                R.string.a11y_address_suggestion_selected,
                activeSuggestion.displayPath,
                clampedIndex + 1,
                suggestions.size,
            )
        } else {
            ""
        }

        Box(modifier.onSizeChanged { barSize = it }) {
            if (liveAnnouncement.isNotEmpty()) {
                Box(
                    Modifier
                        .size(0.dp)
                        .semantics {
                            liveRegion = LiveRegionMode.Polite
                            contentDescription = liveAnnouncement
                        },
                )
            }
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(shape)
                        .background(cs.surfaceContainerLowest)
                        .border(2.dp, cs.primary, shape),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicTextField(
                        value = tf,
                        onValueChange = { next ->
                            val textChanged = next.text != tf.text
                            tf = next
                            if (textChanged) {
                                userEdited = true
                                dropdownDismissed = false
                                selectedIndex = 0
                                userMovedSelection = false
                                vm.onAddressInputChanged(next.text)
                            }
                        },
                        modifier = Modifier.weight(1f).sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRequester(fr)
                            .testTag("address_bar_field")
                            .semantics { contentDescription = addressBarA11yLabel }
                            .onFocusChanged {
                                // The initial (unfocused) event arrives before requestFocus(); only a real blur ends editing.
                                if (it.isFocused) {
                                    hadFocus = true
                                    vm.setTextFocus(true)
                                } else if (hadFocus) {
                                    hadFocus = false
                                    vm.setTextFocus(false)
                                    if (s.addressEditing) vm.setAddressEditing(false)
                                }
                            }
                            .onPreviewKeyEvent { e ->
                                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                val hasCtrlOrMeta = e.isCtrlPressed || e.isMetaPressed
                                when (e.key) {
                                    Key.Escape -> {
                                        if (!dropdownDismissed && suggestions.isNotEmpty()) {
                                            dropdownDismissed = true
                                        } else {
                                            hadFocus = false
                                            vm.setAddressEditing(false)
                                            vm.setTextFocus(false)
                                            focusManager.clearFocus()
                                        }
                                        true
                                    }
                                    Key.DirectionDown -> {
                                        if (!userEdited) {
                                            userEdited = true
                                            dropdownDismissed = false
                                            selectedIndex = 0
                                            userMovedSelection = false
                                            true
                                        } else if (dropdownDismissed && suggestions.isNotEmpty()) {
                                            dropdownDismissed = false
                                            selectedIndex = 0
                                            userMovedSelection = false
                                            true
                                        } else if (suggestions.isNotEmpty()) {
                                            selectedIndex = (clampedIndex + 1) % suggestions.size
                                            userMovedSelection = true
                                            true
                                        } else false
                                    }
                                    Key.DirectionUp -> {
                                        if (!dropdownDismissed && suggestions.isNotEmpty()) {
                                            selectedIndex = (clampedIndex - 1).mod(suggestions.size)
                                            userMovedSelection = true
                                            true
                                        } else false
                                    }
                                    Key.Tab -> {
                                        if (!e.isShiftPressed && !hasCtrlOrMeta && !e.isAltPressed && canFillSuggestion) {
                                            fillSuggestion(activeSuggestion)
                                            true
                                        } else false
                                    }
                                    Key.DirectionRight -> {
                                        if (!e.isShiftPressed && !hasCtrlOrMeta && !e.isAltPressed &&
                                            tf.selection.collapsed && tf.selection.end == tf.text.length &&
                                            canFillSuggestion
                                        ) {
                                            fillSuggestion(activeSuggestion)
                                            true
                                        } else false
                                    }
                                    Key.Enter, Key.NumPadEnter -> {
                                        if (!hasCtrlOrMeta && !e.isAltPressed) {
                                            submitAddress()
                                            true
                                        } else false
                                    }
                                    else -> false
                                }
                            },
                        singleLine = true,
                        textStyle = ltrBodyStyle.copy(color = cs.onSurface),
                        cursorBrush = SolidColor(cs.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { submitAddress() }),
                        onTextLayout = { res -> textOverflowing = res.hasVisualOverflow },
                        decorationBox = { innerTextField ->
                            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 14.dp), contentAlignment = Alignment.CenterStart) {
                                if (tf.text.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.address_bar_placeholder),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.clearAndSetSemantics {},
                                    )
                                } else if (inlineHint != null) {
                                    val ghost = remember(tf.text, inlineHint, cs.onSurfaceVariant) {
                                        buildAnnotatedString {
                                            withStyle(SpanStyle(color = androidx.compose.ui.graphics.Color.Transparent)) {
                                                append(tf.text)
                                            }
                                            withStyle(SpanStyle(color = cs.onSurfaceVariant.copy(alpha = 0.62f))) {
                                                append(inlineHint)
                                            }
                                        }
                                    }
                                    Text(
                                        text = ghost,
                                        style = ltrBodyStyle,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Clip,
                                        modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
                                    )
                                }
                                innerTextField()
                            }
                        },
                    )
                }
            }
            if (dropdownOpen && barSize.height > 0) {
                val gapPx = with(density) { 4.dp.roundToPx() }
                val barWidthDp = with(density) { barSize.width.toDp() }
                Popup(
                    alignment = Alignment.TopStart,
                    offset = IntOffset(0, barSize.height + gapPx),
                    properties = PopupProperties(focusable = false),
                ) {
                    AddressSuggestionsDropdown(
                        suggestions = suggestions,
                        selectedIndex = clampedIndex,
                        typedText = tf.text,
                        s = s,
                        widthDp = barWidthDp,
                        onFill = ::fillSuggestion,
                        onSelect = { item ->
                            hadFocus = false
                            vm.setTextFocus(false)
                            focusManager.clearFocus()
                            vm.submitAddressInput(
                                rawInput = item.completionText,
                                suggestionPath = item.path,
                                userPickedSuggestion = true,
                            )
                        },
                    )
                }
            }
        }
    } else {
        val crumbs = vm.trashBreadcrumbs(tab.path) ?: FsPath.breadcrumbs(tab.path, s.rootLabels)
        val scroll = rememberScrollState()
        val internalStorageLabel = stringResource(R.string.nav_internal_storage)
        LaunchedEffect(tab.path, crumbs.size) { scroll.scrollTo(scroll.maxValue) }
        val crumbChevron = if (LocalLayoutDirection.current == LayoutDirection.Rtl) Icons.Outlined.ChevronLeft else Icons.Outlined.ChevronRight
        Row(
            modifier.heightIn(min = 48.dp).focusRing(shape).clip(shape).background(cs.surfaceContainerHigh)
                .semantics { contentDescription = addressBarA11yLabel }
                .clickable { vm.setAddressEditing(true) }.padding(horizontal = 4.dp).horizontalScroll(scroll),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            crumbs.forEachIndexed { i, (label, path) ->
                if (i > 0) Icon(crumbChevron, null, Modifier.size(18.dp), tint = cs.onSurfaceVariant)
                val last = i == crumbs.lastIndex
                val hideInternalStorageText = i == 0 && s.primaryRootPath != null && FsPath.normalize(path) == s.primaryRootPath
                if (hideInternalStorageText) {
                    ActionTooltip(stringResource(R.string.nav_internal_storage)) {
                        Box(
                            Modifier.size(48.dp).focusRing(RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).dropTarget(path)
                                .clickable(onClickLabel = internalStorageLabel) {
                                    if (!last) vm.navigate(path) else vm.setAddressEditing(true)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = rootIcon(false),
                                contentDescription = internalStorageLabel,
                                modifier = Modifier.size(20.dp),
                                tint = if (last) cs.onSurface else cs.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    Box(
                        Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).dropTarget(path)
                            .clickable { if (!last) vm.navigate(path) else vm.setAddressEditing(true) }.padding(horizontal = 10.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (i == 0) {
                                if (FsPath.isOneDrive(path)) {
                                    OneDriveIcon(Modifier.size(18.dp))
                                } else if (FsPath.isDropbox(path)) {
                                    DropboxIcon(Modifier.size(18.dp))
                                } else {
                                    val ic = when {
                                        path == FsPath.SMB_ROOT -> Icons.Outlined.Dns
                                        path == FsPath.TRASH_ROOT -> Icons.Outlined.Delete
                                        path == FsPath.RECENTS_ROOT -> Icons.Outlined.History
                                        path == FsPath.STARRED_ROOT -> Icons.Outlined.StarOutline
                                        com.droid.wayfinder.data.SystemDocumentsBridge.isPhonePath(path) -> Icons.Outlined.Smartphone
                                        FsPath.tagOf(path) != null -> Icons.Filled.Circle
                                        else -> rootIcon(s.roots.firstOrNull { it.path == path }?.removable == true)
                                    }
                                    Icon(ic, null, Modifier.size(18.dp).padding(end = 0.dp), tint = FsPath.tagOf(path)?.let { androidx.compose.ui.graphics.Color(it.argb) } ?: cs.onSurfaceVariant)
                                }
                                Box(Modifier.width(6.dp))
                            }
                            Text(
                                sanitizeAddressDisplay(label), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Clip,
                                color = if (last) cs.onSurface else cs.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AddressSuggestionsDropdown(
    suggestions: List<AddressSuggestion>,
    selectedIndex: Int,
    typedText: String,
    s: AppState,
    widthDp: Dp,
    onFill: (AddressSuggestion) -> Unit,
    onSelect: (AddressSuggestion) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val config = LocalConfiguration.current
    val density = LocalDensity.current
    val screenMaxWidthDp = (config.screenWidthDp.dp - 32.dp).coerceAtLeast(220.dp)
    val popupWidthDp = maxOf(widthDp, 440.dp).coerceAtMost(screenMaxWidthDp)
    val imeBottomDp = with(density) { WindowInsets.ime.getBottom(this).toDp() }
    val maxPopupHeightDp = (config.screenHeightDp.dp - imeBottomDp - 96.dp).coerceIn(112.dp, 340.dp)
    val scrollState = rememberScrollState()
    val approxRowPx = with(density) { 50.dp.roundToPx() }
    val normalizedTyped = remember(typedText) { typedText.trim().replace('\\', '/').trimEnd('/') }
    LaunchedEffect(selectedIndex, suggestions.size) {
        if (suggestions.isNotEmpty() && approxRowPx > 0) {
            val targetTop = selectedIndex * approxRowPx
            val targetBottom = targetTop + approxRowPx
            val viewport = scrollState.viewportSize
            if (viewport > 0) {
                if (targetTop < scrollState.value) {
                    scrollState.animateScrollTo(targetTop)
                } else if (targetBottom > scrollState.value + viewport) {
                    scrollState.animateScrollTo((targetBottom - viewport).coerceAtLeast(0))
                }
            }
        }
    }
    Surface(
        modifier = Modifier.width(popupWidthDp),
        shape = RoundedCornerShape(16.dp),
        color = cs.surfaceContainerHigh,
        shadowElevation = 8.dp,
        border = BorderStroke(1.dp, cs.outlineVariant),
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = maxPopupHeightDp).verticalScroll(scrollState).padding(vertical = 4.dp)) {
            suggestions.forEachIndexed { i, item ->
                val sel = i == selectedIndex
                val canFillItem = !normalizedTyped.equals(item.completionText.trimEnd('/'), ignoreCase = true)
                val showFillButton = canFillItem && popupWidthDp >= 240.dp
                val fillLabel = stringResource(R.string.action_fill_address_suggestion, item.displayPath)
                val hover = remember { MutableInteractionSource() }
                val hovered by hover.collectIsHoveredAsState()
                val bg = when {
                    sel -> cs.secondaryContainer
                    hovered -> cs.onSurface.copy(alpha = 0.08f)
                    else -> androidx.compose.ui.graphics.Color.Transparent
                }
                val tag = FsPath.tagOf(item.path)
                val primaryTextColor = if (sel) cs.onSecondaryContainer else cs.onSurface
                val secondaryTextColor = if (sel) cs.onSecondaryContainer.copy(alpha = 0.80f) else cs.onSurfaceVariant
                val styledPath = remember(item.displayPath, primaryTextColor, secondaryTextColor) {
                    val lastSlash = item.displayPath.lastIndexOf('/')
                    buildAnnotatedString {
                        if (lastSlash in 0 until item.displayPath.lastIndex) {
                            withStyle(SpanStyle(color = secondaryTextColor)) {
                                append(item.displayPath.substring(0, lastSlash + 1))
                            }
                            withStyle(SpanStyle(color = primaryTextColor, fontWeight = FontWeight.Medium)) {
                                append(item.displayPath.substring(lastSlash + 1))
                            }
                        } else {
                            withStyle(SpanStyle(color = primaryTextColor, fontWeight = FontWeight.Medium)) {
                                append(item.displayPath)
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 1.dp)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(bg)
                        .hoverable(hover),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(role = Role.Button, onClickLabel = item.displayPath) { onSelect(item) }
                            .semantics {
                                selected = sel
                                if (canFillItem) {
                                    customActions = listOf(
                                        CustomAccessibilityAction(fillLabel) {
                                            onFill(item)
                                            true
                                        },
                                    )
                                }
                            }
                            .padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = if (showFillButton) 4.dp else 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (FsPath.isOneDrive(item.path)) {
                            OneDriveIcon(Modifier.size(20.dp))
                        } else {
                            val icon = when {
                                item.path == FsPath.RECENTS_ROOT -> Icons.Outlined.History
                                item.path == FsPath.STARRED_ROOT -> Icons.Outlined.StarOutline
                                item.path == FsPath.TRASH_ROOT -> Icons.Outlined.Delete
                                item.path == FsPath.SMB_ROOT -> Icons.Outlined.Dns
                                com.droid.wayfinder.data.SystemDocumentsBridge.isPhonePath(item.path) -> Icons.Outlined.Smartphone
                                tag != null -> Icons.Filled.Circle
                                item.source == DirectorySource.PINNED -> Icons.Outlined.PushPin
                                item.source == DirectorySource.ROOT ->
                                    if (FsPath.isRemote(item.path)) Icons.Outlined.Cloud
                                    else rootIcon(s.roots.firstOrNull { FsPath.normalize(it.path) == item.path }?.removable == true)
                                else -> Icons.Outlined.Folder
                            }
                            val tint = tag?.let { androidx.compose.ui.graphics.Color(it.argb) }
                                ?: if (sel) cs.onSecondaryContainer else cs.onSurfaceVariant
                            Icon(icon, null, Modifier.size(20.dp), tint = tint)
                        }
                        Text(
                            text = styledPath,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (sel && popupWidthDp >= 340.dp) {
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (canFillItem) {
                                        SuggestionKeycap(
                                            modifier = Modifier
                                                .sizeIn(minWidth = 60.dp, minHeight = 30.dp)
                                                .clearAndSetSemantics { testTag = "address_hint_tab" },
                                        ) {
                                            Text(
                                                text = "Tab",
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.SemiBold,
                                                color = cs.onSecondaryContainer,
                                                maxLines = 1,
                                            )
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Outlined.KeyboardTab,
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp),
                                                tint = cs.onSecondaryContainer,
                                            )
                                        }
                                    }
                                    if (!canFillItem || popupWidthDp >= 400.dp) {
                                        SuggestionKeycap(
                                            modifier = Modifier
                                                .sizeIn(minWidth = 34.dp, minHeight = 30.dp)
                                                .clearAndSetSemantics { testTag = "address_hint_enter" },
                                        ) {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Outlined.KeyboardReturn,
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp),
                                                tint = cs.onSecondaryContainer,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (showFillButton) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            ActionTooltip(fillLabel) {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .focusRing(RoundedCornerShape(12.dp))
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable(role = Role.Button, onClickLabel = fillLabel) { onFill(item) }
                                        .let { m -> if (sel) m.testTag("address_hint_right") else m }
                                        .semantics { contentDescription = fillLabel },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    SuggestionKeycap(
                                        modifier = Modifier.sizeIn(minWidth = 34.dp, minHeight = 30.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Outlined.ArrowForward,
                                            contentDescription = null,
                                            modifier = Modifier.size(20.dp),
                                            tint = if (sel) cs.onSecondaryContainer else cs.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SuggestionKeycap(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(8.dp),
        color = cs.surface.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, cs.onSecondaryContainer.copy(alpha = 0.28f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        ) {
            content()
        }
    }
}

@Composable
private fun SearchField(
    vm: BrowserViewModel,
    s: AppState,
    modifier: Modifier,
    autoFocusOnMount: Boolean = false,
    focusRequested: Boolean = false,
    onFocusChange: (Boolean) -> Unit = {},
    onFocusRequestConsumed: () -> Unit = {},
    onEscapeCollapse: (() -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    val tab = s.active
    val fr = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    val focusCoord = LocalFocusCoordinator.current
    val searchA11yLabel = stringResource(R.string.search_placeholder)
    val clearSearchLabel = stringResource(R.string.tooltip_clear_search)
    var fieldFocused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(24.dp)
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { onFocusChange(false) }
    }
    LaunchedEffect(focusRequested, autoFocusOnMount) {
        if (focusRequested || autoFocusOnMount) {
            if (fieldFocused) onFocusRequestConsumed()
            else fr.requestFocus()
        }
    }
    Row(
        modifier.heightIn(min = 48.dp).clip(shape).background(cs.surfaceContainerLowest)
            .then(if (fieldFocused) Modifier.border(2.dp, cs.primary, shape) else Modifier)
            .padding(start = 12.dp, end = if (tab.query.isNotEmpty()) 0.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Search, null, Modifier.size(20.dp), tint = cs.onSurfaceVariant)
        Box(
            Modifier.weight(1f).heightIn(min = 48.dp).padding(start = 8.dp, end = if (tab.query.isNotEmpty()) 0.dp else 4.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicTextField(
                tab.query, { vm.setQuery(it) },
                Modifier.fillMaxWidth().sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRequester(fr)
                    .semantics { contentDescription = searchA11yLabel }
                    .onFocusChanged {
                        fieldFocused = it.isFocused
                        vm.setTextFocus(it.isFocused)
                        onFocusChange(it.isFocused)
                        if (it.isFocused) onFocusRequestConsumed()
                    }
                    .onPreviewKeyEvent { e ->
                        if (e.type == KeyEventType.KeyDown && e.key == Key.Escape) {
                            vm.setQuery("")
                            focus.clearFocus()
                            onFocusRequestConsumed()
                            onEscapeCollapse?.invoke()
                            focusCoord.focusFileList()
                            true
                        }
                        else if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionDown) {
                            focus.clearFocus()
                            onFocusRequestConsumed()
                            vm.moveFocus(1)
                            focusCoord.focusFileList()
                            true
                        }
                        else false
                    },
                singleLine = true, textStyle = MaterialTheme.typography.bodyLarge.copy(color = cs.onSurface),
                cursorBrush = SolidColor(cs.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus(); focusCoord.focusFileList() }),
                decorationBox = { innerTextField ->
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                        if (tab.query.isEmpty()) {
                            Text(
                                stringResource(R.string.search_files_placeholder),
                                style = MaterialTheme.typography.bodyLarge,
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        innerTextField()
                    }
                },
            )
        }
        if (tab.query.isNotEmpty()) {
            ActionTooltip(clearSearchLabel) {
                Box(
                    Modifier.size(48.dp).focusRing(CircleShape).clip(CircleShape).clickable(role = Role.Button, onClickLabel = clearSearchLabel) { vm.setQuery("") },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Outlined.Clear, clearSearchLabel, Modifier.size(18.dp), tint = cs.onSurfaceVariant)
                }
            }
        }
    }
}

/** Chip row under the toolbar while searching: scope, category and modified-date filters. */
@Composable
private fun SearchFilterRow(vm: BrowserViewModel, tab: TabState) {
    val cs = MaterialTheme.colorScheme
    val f = tab.searchFilter
    val focusCoord = LocalFocusCoordinator.current
    val modifiedRequester = remember { FocusRequester() }
    val clearRequester = remember { FocusRequester() }
    var clearFocused by remember { mutableStateOf(false) }
    val showClear = f.category != SearchCategory.All || f.modified != ModifiedRange.Any
    val effectiveLastRequester = if (showClear) clearRequester else modifiedRequester
    androidx.compose.runtime.SideEffect {
        focusCoord.activeToolbarLastRequester = effectiveLastRequester
    }
    androidx.compose.runtime.DisposableEffect(modifiedRequester, clearRequester) {
        onDispose {
            if (
                focusCoord.activeToolbarLastRequester === modifiedRequester ||
                focusCoord.activeToolbarLastRequester === clearRequester
            ) {
                focusCoord.activeToolbarLastRequester = null
            }
        }
    }
    val hScroll = rememberScrollState()
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 6.dp).horizontalScroll(hScroll),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SearchScope.entries.forEach { sc ->
            FilterChip(
                selected = f.scope == sc,
                onClick = { vm.setSearchFilter(f.copy(scope = sc)) },
                // Material 3's default FilterChip elevation applies 1.dp shadowElevation on hover
                // even for transparent unselected chips, causing HWUI's opaque-occluder shadow
                // cutout to draw a white inner rectangle surrounded by gray edges.
                elevation = null,
                label = { Text(stringResource(sc.labelRes()), maxLines = 1, softWrap = false) },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(RoundedCornerShape(8.dp)),
            )
        }
        VerticalDivider(Modifier.height(20.dp), color = cs.outlineVariant)
        ChipMenu(SearchCategory.entries, f.category, { stringResource(it.labelRes()) }, active = f.category != SearchCategory.All) { vm.setSearchFilter(f.copy(category = it)) }
        ChipMenu(
            options = ModifiedRange.entries,
            selected = f.modified,
            label = { stringResource(it.labelRes()) },
            active = f.modified != ModifiedRange.Any,
            focusRequester = modifiedRequester,
        ) { vm.setSearchFilter(f.copy(modified = it)) }
        if (showClear) {
            TextButton(
                onClick = {
                    val restoreFocus = clearFocused
                    if (restoreFocus) runCatching { modifiedRequester.requestFocus() }
                    vm.setSearchFilter(f.copy(category = SearchCategory.All, modified = ModifiedRange.Any))
                },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .focusRequester(clearRequester)
                    .onFocusChanged { clearFocused = it.isFocused }
                    .focusRing(RoundedCornerShape(20.dp)),
            ) { Text(stringResource(R.string.action_clear_filters), maxLines = 1, softWrap = false) }
        }
        val n = tab.searchResults?.size
        if (n != null) Text(
            if (tab.searching) stringResource(R.string.search_found_so_far, formatLocalizedNumber(n.toLong(), activeLocale())) else icuStringResource(R.string.search_result_count_plural, n),
            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
        )
    }
    HorizontalScrollbar(hScroll, tag = "searchFilterRow")
}

internal const val RECENTS_INLINE_CATEGORY_MIN_WIDTH_DP = 1020f

/**
 * Always-visible filter bar in the Recents view: shows inline one-tap category chips when [wide]
 * fits the full row, and collapses categories into a single dropdown [ChipMenu] (matching
 * [SearchFilterRow]) on narrow viewports or enlarged font scales.
 */
@Composable
private fun RecentsFilterRow(vm: BrowserViewModel, tab: TabState, wide: Dp) {
    val cs = MaterialTheme.colorScheme
    val rf = tab.recentsFilter
    val fontScale = LocalDensity.current.fontScale.coerceIn(1f, 2.0f)
    val collapseCategories = wide < (RECENTS_INLINE_CATEGORY_MIN_WIDTH_DP * fontScale).dp
    val focusCoord = LocalFocusCoordinator.current
    val modifiedRequester = remember { FocusRequester() }
    val clearRequester = remember { FocusRequester() }
    var clearFocused by remember { mutableStateOf(false) }
    val showClear = !rf.isDefault
    val effectiveLastRequester = if (showClear) clearRequester else modifiedRequester
    androidx.compose.runtime.SideEffect {
        focusCoord.activeToolbarLastRequester = effectiveLastRequester
    }
    androidx.compose.runtime.DisposableEffect(modifiedRequester, clearRequester) {
        onDispose {
            if (
                focusCoord.activeToolbarLastRequester === modifiedRequester ||
                focusCoord.activeToolbarLastRequester === clearRequester
            ) {
                focusCoord.activeToolbarLastRequester = null
            }
        }
    }
    val hScroll = rememberScrollState()
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 6.dp).horizontalScroll(hScroll),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (collapseCategories) {
            ChipMenu(
                options = RecentsFilter.CATEGORIES,
                selected = rf.category,
                label = { stringResource(it.labelRes()) },
                active = rf.category != SearchCategory.All,
            ) { vm.setRecentsFilter(rf.copy(category = it), tab.id) }
        } else {
            RecentsFilter.CATEGORIES.forEach { cat ->
                val selected = rf.category == cat
                FilterChip(
                    selected = selected,
                    onClick = {
                        val nextCat = if (selected && cat != SearchCategory.All) SearchCategory.All else cat
                        vm.setRecentsFilter(rf.copy(category = nextCat), tab.id)
                    },
                    elevation = null,
                    label = { Text(stringResource(cat.labelRes()), maxLines = 1, softWrap = false) },
                    leadingIcon = if (selected && cat != SearchCategory.All) {
                        { Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) }
                    } else null,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(RoundedCornerShape(8.dp)),
                )
            }
            VerticalDivider(Modifier.height(20.dp), color = cs.outlineVariant)
        }
        ChipMenu(
            options = RecentsFilter.MODIFIED_RANGES,
            selected = rf.modified,
            label = { stringResource(it.labelRes()) },
            active = rf.modified != ModifiedRange.Month,
            focusRequester = modifiedRequester,
        ) { vm.setRecentsFilter(rf.copy(modified = it), tab.id) }
        if (showClear) {
            TextButton(
                onClick = {
                    val restoreFocus = clearFocused
                    if (restoreFocus) runCatching { modifiedRequester.requestFocus() }
                    vm.setRecentsFilter(RecentsFilter(), tab.id)
                },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .focusRequester(clearRequester)
                    .onFocusChanged { clearFocused = it.isFocused }
                    .focusRing(RoundedCornerShape(20.dp)),
            ) { Text(stringResource(R.string.action_clear_filters), maxLines = 1, softWrap = false) }
        }
    }
    HorizontalScrollbar(hScroll, tag = "recentsFilterRow")
}

@Composable
private fun <T> ChipMenu(
    options: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    active: Boolean,
    focusRequester: FocusRequester? = null,
    onPick: (T) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val chipShape = RoundedCornerShape(8.dp)
    val baseBg = if (active) cs.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent
    val labelColor = if (active) cs.onSecondaryContainer else cs.onSurfaceVariant
    Box {
        Box(
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                .focusRing(chipShape)
                .semantics { role = Role.DropdownList }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.DropdownList,
                ) { open = true },
            contentAlignment = Alignment.Center,
        ) {
            Row(
                Modifier.heightIn(min = 32.dp)
                    .clip(chipShape)
                    .background(baseBg)
                    .then(
                        if (hovered) Modifier.background(labelColor.copy(alpha = 0.08f))
                        else Modifier,
                    )
                    .then(
                        if (!active) Modifier.border(1.dp, cs.outlineVariant, chipShape)
                        else Modifier,
                    )
                    .padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label(selected), style = MaterialTheme.typography.labelLarge, color = labelColor, maxLines = 1, softWrap = false)
                Icon(Icons.Outlined.ArrowDropDown, null, Modifier.padding(start = 8.dp).size(18.dp), tint = labelColor)
            }
        }
        DropdownMenu(open, { open = false }) {
            options.forEach { o ->
                val isSelected = o == selected
                DropdownMenuItem(
                    text = { Text(label(o)) },
                    onClick = { open = false; onPick(o) },
                    modifier = Modifier.semantics { this.selected = isSelected },
                    leadingIcon = { if (isSelected) Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) else Box(Modifier.size(18.dp)) },
                )
            }
        }
    }
}

private data class ViewToggleOption(
    val mode: ViewMode,
    val icon: ImageVector,
    val tooltip: String,
    val contentDesc: String,
)

@Composable
private fun ViewToggle(vm: BrowserViewModel, mode: ViewMode, dual: Boolean, spotlightActive: Boolean = false) {
    val cs = MaterialTheme.colorScheme
    val dualTooltip = stringResource(R.string.tooltip_dual_pane)
    val dualDesc = stringResource(R.string.action_dual_pane)
    val toggleDualDesc = stringResource(R.string.action_toggle_dual_pane)
    Row(
        Modifier
            .spotlightAnchor(com.droid.wayfinder.data.SpotlightTarget.ViewModes, enabled = spotlightActive)
            .clip(RoundedCornerShape(20.dp))
            .background(cs.surfaceContainerHigh)
            .padding(2.dp),
    ) {
        listOf(
            ViewToggleOption(ViewMode.Details, Icons.AutoMirrored.Outlined.ViewList, stringResource(R.string.tooltip_details_view), stringResource(R.string.action_details_view)),
            ViewToggleOption(ViewMode.List, Icons.Outlined.ViewHeadline, stringResource(R.string.action_list_view), stringResource(R.string.action_list_view)),
            ViewToggleOption(ViewMode.Grid, Icons.Outlined.GridView, stringResource(R.string.tooltip_grid_view), stringResource(R.string.action_grid_view)),
            ViewToggleOption(ViewMode.Columns, Icons.Outlined.ViewColumn, stringResource(R.string.tooltip_columns_view), stringResource(R.string.action_columns_view)),
        ).forEach { opt ->
            val sel = opt.mode == mode
            ActionTooltip(opt.tooltip) {
                Box(
                    Modifier.size(width = 48.dp, height = 48.dp)
                        .focusRing(RoundedCornerShape(24.dp))
                        .semantics {
                            role = Role.Tab
                            this.selected = sel
                        }
                        .clip(RoundedCornerShape(24.dp))
                        .background(if (sel) cs.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                        .clickable(role = Role.Tab, onClickLabel = opt.contentDesc) { vm.setViewMode(opt.mode) },
                    contentAlignment = Alignment.Center,
                ) { Icon(opt.icon, opt.contentDesc, Modifier.size(20.dp), tint = if (sel) cs.onSecondaryContainer else cs.onSurfaceVariant) }
            }
        }
        ActionTooltip(dualTooltip) {
            Box(
                Modifier.size(width = 48.dp, height = 48.dp)
                    .focusRing(RoundedCornerShape(24.dp))
                    .semantics {
                        role = Role.Checkbox
                        this.selected = dual
                    }
                    .clip(RoundedCornerShape(24.dp))
                    .background(if (dual) cs.tertiaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                    .clickable(role = Role.Checkbox, onClickLabel = toggleDualDesc) { vm.toggleDualPane() },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Outlined.VerticalSplit, dualDesc, Modifier.size(20.dp), tint = if (dual) cs.onTertiaryContainer else cs.onSurfaceVariant) }
        }
    }
}

private val VIEW_TOGGLE_SLOT_WIDTH = 244.dp

@Composable
private fun SelectionActions(vm: BrowserViewModel, actions: SelectionToolbarState) {
    val cs = MaterialTheme.colorScheme
    val colors = IconButtonDefaults.iconButtonColors(
        contentColor = cs.onSecondaryContainer,
        disabledContentColor = cs.onSecondaryContainer.copy(alpha = 0.38f),
    )
    Box(Modifier.width(VIEW_TOGGLE_SLOT_WIDTH), contentAlignment = Alignment.CenterEnd) {
        Row(
            Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(cs.secondaryContainer)
                .padding(2.dp),
        ) {
            SelectionActionButtons(vm, actions, colors)
        }
    }
}

@Composable
private fun CompactSelectionBar(
    vm: BrowserViewModel,
    s: AppState,
    selectedEntries: List<FileEntry>,
    actions: SelectionToolbarState,
    wide: Dp,
    hasSubFilterRow: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    val colors = IconButtonDefaults.iconButtonColors(
        contentColor = cs.onSecondaryContainer,
        disabledContentColor = cs.onSecondaryContainer.copy(alpha = 0.38f),
    )
    val selectedLabel = icuStringResource(R.string.selected_count_plural, actions.selectedCount)
    val showCutInline = wide >= 360.dp
    val showCompressInline = wide >= 480.dp
    val showCompactNumber = wide < 440.dp && !actions.inTrash
    val displayedCount = if (showCompactNumber) {
        formatLocalizedNumber(actions.selectedCount.toLong())
    } else {
        selectedLabel
    }
    Row(
        Modifier
            .fillMaxWidth()
            .background(cs.secondaryContainer)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SelectionActionButton(
            icon = Icons.Outlined.Close,
            tooltip = stringResource(R.string.tooltip_clear_selection),
            contentDesc = stringResource(R.string.palette_clear_selection),
            enabled = true,
            colors = colors,
        ) { vm.clearSelection() }
        Text(
            text = displayedCount,
            style = MaterialTheme.typography.titleMedium,
            color = cs.onSecondaryContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 4.dp)
                .then(
                    if (showCompactNumber) Modifier.semantics { contentDescription = selectedLabel }
                    else Modifier,
                ),
        )
        SelectionActionButtons(
            vm = vm,
            actions = actions,
            colors = colors,
            showCut = showCutInline,
            showCompress = showCompressInline,
        )
        SelectionMoreButton(vm = vm, s = s, selectedEntries = selectedEntries, colors = colors, hasSubFilterRow = hasSubFilterRow)
    }
}

/**
 * File operations row above the file list (see [showsFileOpsBar]), so touch users without right-click can
 * reach the common file actions. Buttons grey out when they don't apply, and never move: the ones used most
 * on a selection come first so they fit on a 360.dp phone, and More has the full per-file menu.
 */
@Composable
fun FileOpsBar(vm: BrowserViewModel, s: AppState, compact: Boolean) {
    val tab = s.active
    val visibleEntries = remember(tab.entries, tab.searchResults, tab.recentsFilter, tab.recentsNowMs, s.showHidden) { tab.visible(s.showHidden) }
    val selectedEntries = remember(visibleEntries, tab.selection) { visibleEntries.filter { it.path in tab.selection } }
    val tabInTrash = remember(tab.path) { vm.isInTrash(tab.path) }
    val actions = remember(tab.path, selectedEntries, tabInTrash) { selectionToolbarState(tab.path, selectedEntries, inTrash = tabInTrash) }
    val cs = MaterialTheme.colorScheme
    val colors = IconButtonDefaults.iconButtonColors(
        contentColor = cs.onSurfaceVariant,
        disabledContentColor = cs.onSurface.copy(alpha = 0.38f),
    )
    // Same rules as the right-click and empty-space menus.
    val canCreate = !FsPath.isReadOnly(tab.path) && !tabInTrash
    val single = selectedEntries.singleOrNull()
    val canOpenWith = !tabInTrash && single != null && !single.isDir && !single.isServer && !single.isShare
    val canExtract = canCreate && selectedEntries.any { vm.isBrowsableArchive(it) }
    val canDescribe = selectedEntries.isNotEmpty() || !FsPath.isVirtual(tab.path)
    val canSelectAll = tab.path != FsPath.SMB_ROOT && visibleEntries.isNotEmpty()
    val focusCoord = LocalFocusCoordinator.current
    val rowFocus = remember { FocusRequester() }
    androidx.compose.runtime.DisposableEffect(rowFocus) {
        focusCoord.activeFileOpsRequester = rowFocus
        onDispose { if (focusCoord.activeFileOpsRequester === rowFocus) focusCoord.activeFileOpsRequester = null }
    }

    @Composable
    fun Op(icon: ImageVector, label: Int, tooltip: Int = label, enabled: Boolean, onClick: () -> Unit) =
        SelectionActionButton(
            icon, stringResource(tooltip), stringResource(label), enabled, colors,
            // Greyed-out buttons would add a dozen dead stops to every TalkBack swipe through the window.
            if (enabled) Modifier else Modifier.semantics { hideFromAccessibility() },
            onClick,
        )

    Row(
        Modifier.fillMaxWidth().padding(bottom = 4.dp).trackContentAuxFocus("file_ops_bar").focusRequester(rowFocus).focusGroup(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            Op(Icons.Outlined.ContentCut, R.string.action_cut, R.string.tooltip_cut, actions.canCut) { vm.cut() }
            Op(Icons.Outlined.ContentCopy, R.string.action_copy, R.string.tooltip_copy, actions.canCopy) { vm.copy() }
            if (tabInTrash) {
                Op(Icons.Outlined.Restore, R.string.action_restore, enabled = actions.canRestore) { vm.restoreFromTrash() }
                Op(Icons.Outlined.DeleteForever, R.string.action_delete_permanently, R.string.tooltip_delete_permanently, actions.canDelete) {
                    vm.requestDelete(permanent = true)
                }
            } else {
                Op(Icons.Outlined.Delete, R.string.action_delete, R.string.tooltip_delete, actions.canDelete) { vm.requestDelete(permanent = false) }
            }
            Op(Icons.Outlined.Edit, R.string.action_rename, R.string.tooltip_rename, actions.canRename) { vm.requestRename() }
            Op(Icons.Outlined.ContentPaste, R.string.action_paste, R.string.tooltip_paste, canCreate && s.clipboard != null) { vm.paste() }
            Op(Icons.Outlined.CreateNewFolder, R.string.action_new_folder, R.string.tooltip_new_folder, canCreate) { vm.requestNewItem(true) }
            Op(Icons.AutoMirrored.Outlined.NoteAdd, R.string.action_new_text_file, R.string.tooltip_new_text_file, canCreate) { vm.requestNewItem(false) }
            Op(Icons.Outlined.Share, R.string.action_share, enabled = actions.canShare) { vm.share() }
            // Duplicate takes what Cut takes and writes into this folder.
            Op(Icons.Outlined.CopyAll, R.string.action_duplicate, R.string.tooltip_duplicate, canCreate && actions.canCut) { vm.duplicate() }
            Op(Icons.Outlined.AppRegistration, R.string.action_open_with, enabled = canOpenWith) { vm.openWith() }
            Op(Icons.Outlined.Archive, R.string.action_compress_to_zip, enabled = actions.canCompress) { vm.requestCompress() }
            Op(Icons.Outlined.Unarchive, R.string.action_extract_archive_here, enabled = canExtract) { vm.extractSelection() }
            Op(Icons.Outlined.Link, R.string.action_copy_path, R.string.tooltip_copy_path, canDescribe) { vm.copyPathToClipboard() }
            Op(Icons.Outlined.Info, R.string.action_properties, R.string.tooltip_properties, canDescribe) { vm.showProperties() }
            Op(Icons.Outlined.SelectAll, R.string.action_select_all, R.string.tooltip_select_all, canSelectAll) { vm.selectAll() }
        }
        // Count, clear and More sit at the end so the buttons above never shift when a selection appears.
        if (selectedEntries.isNotEmpty()) {
            if (actions.selectedCount > 0) {
                val label = icuStringResource(R.string.selected_count_plural, actions.selectedCount)
                Text(
                    if (compact) formatLocalizedNumber(actions.selectedCount.toLong()) else label,
                    Modifier.padding(start = 8.dp).semantics { contentDescription = label; liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.labelLarge,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Op(Icons.Outlined.Close, R.string.palette_clear_selection, R.string.tooltip_clear_selection, true) { vm.clearSelection() }
            // hasSubFilterRow = true keeps the toolbar's own last button as the Shift+Tab target.
            SelectionMoreButton(vm, s, selectedEntries, colors, hasSubFilterRow = true)
        }
    }
}

@Composable
private fun SelectionMoreButton(
    vm: BrowserViewModel,
    s: AppState,
    selectedEntries: List<FileEntry>,
    colors: IconButtonColors,
    hasSubFilterRow: Boolean = false,
) {
    var open by remember { mutableStateOf(false) }
    var activeItems by remember { mutableStateOf<List<MenuEntry>>(emptyList()) }
    val moreTooltip = stringResource(R.string.tooltip_more_options)
    val moreDesc = stringResource(R.string.action_more_options)
    val focusCoord = LocalFocusCoordinator.current
    val moreRequester = remember { FocusRequester() }
    androidx.compose.runtime.SideEffect {
        if (!hasSubFilterRow) focusCoord.activeToolbarLastRequester = moreRequester
    }
    androidx.compose.runtime.DisposableEffect(moreRequester) {
        onDispose {
            if (focusCoord.activeToolbarLastRequester === moreRequester) {
                focusCoord.activeToolbarLastRequester = null
            }
        }
    }
    Box {
        ActionTooltip(moreTooltip) {
            IconButton(
                onClick = {
                    val tab = s.active
                    val anchor = selectedEntries.firstOrNull { it.path == tab.focused } ?: selectedEntries.firstOrNull()
                    if (anchor != null) {
                        val visibleCount = tab.visible(s.showHidden).size
                        activeItems = buildList {
                            addAll(fileMenu(vm, s, anchor))
                            if (visibleCount > selectedEntries.size) {
                                add(MenuEntry.Divider)
                                add(
                                    MenuEntry.Item(
                                        label = vm.str(R.string.action_select_all),
                                        icon = Icons.Outlined.SelectAll,
                                        shortcut = "Ctrl+A",
                                    ) { vm.selectAll() },
                                )
                            }
                        }.trimDividersPublic()
                        open = true
                    }
                },
                modifier = Modifier.size(48.dp).focusRequester(moreRequester).focusRing(CircleShape),
                colors = colors,
            ) {
                Icon(Icons.Outlined.MoreVert, moreDesc, Modifier.size(20.dp))
            }
        }
        ToolbarMenuPopup(
            expanded = open,
            onDismissRequest = { open = false },
        ) {
            activeItems.forEach { entry ->
                when (entry) {
                    MenuEntry.Divider -> HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    is MenuEntry.Item -> ToolbarMenuItem(
                        label = entry.label,
                        leadingIcon = entry.icon?.let {
                            { Icon(it, null, Modifier.size(20.dp), tint = entry.tint ?: LocalContentColor.current) }
                        },
                        trailingIcon = when {
                            entry.checked -> ({ Icon(Icons.Filled.Check, stringResource(R.string.a11y_checked_on), Modifier.size(18.dp)) })
                            entry.submenu != null -> ({ Text("›", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) })
                            entry.shortcut != null -> ({ Hint(entry.shortcut) })
                            else -> null
                        },
                        enabled = entry.enabled,
                        onClick = {
                            val sub = entry.submenu
                            if (sub != null) activeItems = sub() else { open = false; entry.action() }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectionActionButtons(
    vm: BrowserViewModel,
    actions: SelectionToolbarState,
    colors: IconButtonColors,
    showCut: Boolean = true,
    showCompress: Boolean = true,
) {
    if (actions.inTrash) {
        if (actions.canRestore) {
            val restoreLabel = stringResource(R.string.action_restore)
            SelectionActionButton(
                icon = Icons.Outlined.Restore,
                tooltip = restoreLabel,
                contentDesc = restoreLabel,
                enabled = true,
                colors = colors,
            ) { vm.restoreFromTrash() }
        }
        SelectionActionButton(
            icon = Icons.Outlined.DeleteForever,
            tooltip = stringResource(R.string.tooltip_delete_permanently),
            contentDesc = stringResource(R.string.action_delete_permanently),
            enabled = actions.canDelete,
            colors = colors,
        ) { vm.requestDelete(permanent = true) }
    } else {
        if (showCut) {
            SelectionActionButton(
                icon = Icons.Outlined.ContentCut,
                tooltip = stringResource(R.string.tooltip_cut),
                contentDesc = stringResource(R.string.action_cut),
                enabled = actions.canCut,
                colors = colors,
            ) { vm.cut() }
        }
        SelectionActionButton(
            icon = Icons.Outlined.ContentCopy,
            tooltip = stringResource(R.string.tooltip_copy),
            contentDesc = stringResource(R.string.action_copy),
            enabled = actions.canCopy,
            colors = colors,
        ) { vm.copy() }
        if (showCompress) {
            val compressLabel = stringResource(R.string.action_compress_to_zip)
            SelectionActionButton(
                icon = Icons.Outlined.Archive,
                tooltip = compressLabel,
                contentDesc = compressLabel,
                enabled = actions.canCompress,
                colors = colors,
            ) { vm.requestCompress() }
        }
        val shareLabel = stringResource(R.string.action_share)
        SelectionActionButton(
            icon = Icons.Outlined.Share,
            tooltip = shareLabel,
            contentDesc = shareLabel,
            enabled = actions.canShare,
            colors = colors,
        ) { vm.share() }
        SelectionActionButton(
            icon = Icons.Outlined.Delete,
            tooltip = stringResource(R.string.tooltip_delete),
            contentDesc = stringResource(R.string.action_delete),
            enabled = actions.canDelete,
            colors = colors,
        ) { vm.requestDelete(permanent = false) }
    }
}

@Composable
private fun SelectionActionButton(
    icon: ImageVector,
    tooltip: String,
    contentDesc: String,
    enabled: Boolean,
    colors: IconButtonColors,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    ActionTooltip(tooltip) {
        IconButton(
            onClick = onClick,
            modifier = modifier.size(48.dp).focusRing(CircleShape),
            enabled = enabled,
            colors = colors,
        ) {
            Icon(icon, contentDesc, Modifier.size(20.dp))
        }
    }
}

@Composable
private fun SortButton(vm: BrowserViewModel, s: AppState) {
    val cs = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val tab = s.active
    Box {
        ActionTooltip(stringResource(R.string.sort_button_label)) {
            Row(
                Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).background(cs.surfaceContainerHigh)
                    .clickable { open = true }.padding(horizontal = 14.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.SwapVert, null, Modifier.size(18.dp), tint = cs.onSurfaceVariant)
                Text(stringResource(R.string.sort_button_label), Modifier.padding(start = 6.dp), style = MaterialTheme.typography.labelLarge, color = cs.onSurface)
            }
        }
        ToolbarMenuPopup(
            expanded = open,
            onDismissRequest = { open = false },
            minWidth = 200.dp,
            maxWidth = 360.dp,
        ) {
            SortKey.entries.filter { s.isSortKeyAvailable(it, tab.viewMode) }.forEach { k ->
                ToolbarMenuItem(
                    label = k.localizedLabel(),
                    leadingIcon = { if (tab.sortKey == k) Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) else Box(Modifier.size(18.dp)) },
                    onClick = { vm.setSort(k, if (tab.sortKey == k) tab.sortAsc else true); open = false },
                )
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            ToolbarMenuItem(
                label = stringResource(R.string.sort_ascending),
                leadingIcon = { if (tab.sortAsc) Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) else Box(Modifier.size(18.dp)) },
                onClick = { vm.setSort(tab.sortKey, true); open = false },
            )
            ToolbarMenuItem(
                label = stringResource(R.string.sort_descending),
                leadingIcon = { if (!tab.sortAsc) Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) else Box(Modifier.size(18.dp)) },
                onClick = { vm.setSort(tab.sortKey, false); open = false },
            )
        }
    }
}

@Composable
private fun OverflowMenu(
    vm: BrowserViewModel,
    s: AppState,
    showViewItems: Boolean = false,
    showSortItems: Boolean = false,
    hasDesktopCaption: Boolean = false,
    isCompactViewport: Boolean = false,
    showCompactNavItems: Boolean = false,
    hasSubFilterRow: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val virtual = FsPath.isReadOnly(s.active.path) || vm.isInTrash(s.active.path)
    val moreTooltip = stringResource(R.string.tooltip_more_options)
    val moreDesc = stringResource(R.string.action_more_options)
    val focusCoord = LocalFocusCoordinator.current
    val moreRequester = remember { FocusRequester() }
    androidx.compose.runtime.SideEffect {
        if (!hasSubFilterRow) focusCoord.activeToolbarLastRequester = moreRequester
    }
    androidx.compose.runtime.DisposableEffect(moreRequester) {
        onDispose {
            if (focusCoord.activeToolbarLastRequester === moreRequester) {
                focusCoord.activeToolbarLastRequester = null
            }
        }
    }
    fun check(on: Boolean): @Composable () -> Unit = { if (on) Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) else Box(Modifier.size(18.dp)) }
    Box {
        ActionTooltip(moreTooltip) {
            IconButton(
                { open = true },
                Modifier.size(48.dp)
                    .focusRequester(moreRequester)
                    .focusRing(CircleShape)
                    .spotlightAnchor(com.droid.wayfinder.data.SpotlightTarget.ViewModes, enabled = s.onboarding.isSpotlight && showViewItems),
                colors = IconButtonDefaults.iconButtonColors(contentColor = cs.onSurfaceVariant),
            ) { Icon(Icons.Outlined.MoreVert, moreDesc) }
        }
        ToolbarMenuPopup(
            expanded = open,
            onDismissRequest = { open = false },
        ) {
            if (showCompactNavItems) {
                ToolbarMenuItem(
                    label = stringResource(R.string.palette_forward),
                    enabled = s.active.canGoForward,
                    trailingIcon = { Hint("Alt+→") },
                    onClick = { open = false; vm.forward() },
                )
                ToolbarMenuItem(
                    label = stringResource(R.string.action_refresh),
                    trailingIcon = { Hint(if (s.dualPane) "Ctrl+R" else "F5") },
                    onClick = { open = false; vm.refresh() },
                )
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
            }
            ToolbarMenuItem(stringResource(R.string.action_new_folder), enabled = !virtual, trailingIcon = { Hint("Ctrl+Shift+N") }) { open = false; vm.requestNewItem(true) }
            ToolbarMenuItem(stringResource(R.string.action_new_text_file), enabled = !virtual, trailingIcon = { Hint("Ctrl+Shift+M") }) { open = false; vm.requestNewItem(false) }
            ToolbarMenuItem(stringResource(R.string.action_select_all), trailingIcon = { Hint("Ctrl+A") }) { open = false; vm.selectAll() }
            val pinTargets = s.active.selectedEntries(s.showHidden).filter { !it.isServer && !it.isShare && !FsPath.isZip(it.path) && !FsPath.isVirtual(it.path) && !vm.isInTrash(it.path) }.map { it.path }
                .ifEmpty { listOf(s.active.path).filter { !FsPath.isVirtual(it) && !FsPath.isZip(it) && !vm.isInTrash(it) } }
            if (pinTargets.isNotEmpty()) {
                val pinned = pinTargets.all { it in s.pins }
                ToolbarMenuItem(
                    label = stringResource(if (pinned) R.string.action_unpin_from_sidebar else R.string.action_pin_to_sidebar),
                    trailingIcon = { Hint("Ctrl+B") },
                    onClick = { open = false; vm.togglePins(pinTargets) },
                )
            }
            ToolbarMenuItem(stringResource(R.string.menu_batch_rename_ellipsis), enabled = !virtual, trailingIcon = { Hint("Ctrl+Shift+R") }) { open = false; vm.requestBatchRename() }
            ToolbarMenuItem(stringResource(R.string.action_undo), enabled = s.canUndo, trailingIcon = { Hint("Ctrl+Z") }) { open = false; vm.undo() }
            ToolbarMenuItem(stringResource(R.string.action_redo), enabled = s.canRedo, trailingIcon = { Hint("Ctrl+Y") }) { open = false; vm.redo() }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            ToolbarMenuItem(stringResource(R.string.action_show_hidden_files), leadingIcon = check(s.showHidden), trailingIcon = { Hint("Ctrl+H") }) { open = false; vm.toggleHidden() }
            ToolbarMenuItem(stringResource(R.string.details_pane_title), leadingIcon = check(s.previewVisible), trailingIcon = { Hint("Alt+P") }) { open = false; vm.togglePreview() }
            ToolbarMenuItem(
                label = stringResource(R.string.menu_sidebar),
                leadingIcon = check(if (isCompactViewport) s.compactSidebarOpen else s.sidebarVisible),
                trailingIcon = { Hint("Ctrl+\\") },
                onClick = { open = false; if (isCompactViewport) vm.toggleCompactSidebar() else vm.toggleSidebar() },
            )
            ToolbarMenuItem(stringResource(R.string.action_dual_pane), leadingIcon = check(s.dualPane), trailingIcon = { Hint("Ctrl+4") }) { open = false; vm.toggleDualPane() }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            ToolbarMenuItem(stringResource(R.string.menu_new_window), trailingIcon = { Hint("Ctrl+N") }) { open = false; vm.newWindow() }
            ToolbarMenuItem(stringResource(R.string.menu_command_palette_ellipsis), trailingIcon = { Hint("Ctrl+K") }) { open = false; vm.openPalette() }
            ToolbarMenuItem(stringResource(R.string.action_settings), trailingIcon = { Hint("Ctrl+,") }) { open = false; vm.showSettings() }
            ToolbarMenuItem(stringResource(R.string.shortcut_help), trailingIcon = { Hint("F1") }) { open = false; vm.showDialog(Dialog.Shortcuts) }
            if (showViewItems) {
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                listOf(
                    ViewMode.Details to stringResource(R.string.action_details_view),
                    ViewMode.List to stringResource(R.string.action_list_view),
                    ViewMode.Grid to stringResource(R.string.action_grid_view),
                    ViewMode.Columns to stringResource(R.string.action_columns_view),
                ).forEach { (m, label) ->
                    ToolbarMenuItem(
                        label = label,
                        leadingIcon = check(s.active.viewMode == m),
                        onClick = { open = false; vm.setViewMode(m) },
                    )
                }
            }
            if (showSortItems) {
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                SortKey.entries.filter { s.isSortKeyAvailable(it, s.active.viewMode) }.forEach { k ->
                    ToolbarMenuItem(
                        label = stringResource(R.string.sort_by_format, k.localizedLabel()),
                        leadingIcon = check(s.active.sortKey == k),
                        onClick = { open = false; vm.setSort(k, if (s.active.sortKey == k) s.active.sortAsc else true) },
                    )
                }
                ToolbarMenuItem(
                    label = stringResource(if (s.active.sortAsc) R.string.sort_descending_action else R.string.sort_ascending_action),
                    leadingIcon = { Box(Modifier.size(18.dp)) },
                    onClick = { open = false; vm.setSort(s.active.sortKey, !s.active.sortAsc) },
                )
            }
        }
    }
}

@Composable
private fun ToolbarMenuPopup(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    minWidth: Dp = 220.dp,
    maxWidth: Dp = 380.dp,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    if (!expanded) return
    val density = LocalDensity.current
    val cs = MaterialTheme.colorScheme
    val yOffsetPx = with(density) { 48.dp.roundToPx() }
    Popup(
        alignment = Alignment.TopEnd,
        offset = IntOffset(0, yOffsetPx),
        onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = true),
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = cs.surfaceContainer,
            tonalElevation = 3.dp,
            shadowElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .width(IntrinsicSize.Max)
                    .widthIn(min = minWidth, max = maxWidth)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 8.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun ToolbarMenuItem(
    label: String,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (leadingIcon != null) leadingIcon()
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) cs.onSurface else cs.onSurface.copy(alpha = 0.38f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (trailingIcon != null) trailingIcon()
    }
}

@Composable
fun Hint(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
