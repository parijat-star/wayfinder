// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.produceState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.flow.first
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.res.stringResource
import com.droid.wayfinder.R
import com.droid.wayfinder.data.sortEntries
import android.app.Activity
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.mimeTypes
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.text.font.FontFamily
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.RecentsFilter
import com.droid.wayfinder.data.SearchScope
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.ViewColumn
import androidx.compose.material.icons.outlined.ViewHeadline
import androidx.compose.material.icons.outlined.WifiFind
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.MAX_COLUMN_WIDTH_DP
import com.droid.wayfinder.data.MIN_COLUMN_WIDTH_DP
import com.droid.wayfinder.data.MIN_NAME_COLUMN_WIDTH_DP
import com.droid.wayfinder.data.SortKey
import com.droid.wayfinder.data.ViewMode
import com.droid.wayfinder.data.headerLabel
import com.droid.wayfinder.data.saturatingTotalBytes
import android.view.PointerIcon as AndroidPointerIcon
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/** Holds per-tab scroll state so switching tabs keeps your place. */
class ScrollStates {
    val lists = HashMap<Long, LazyListState>()
    val grids = HashMap<Long, LazyGridState>()
    val lastPath = HashMap<Long, String>()
}

@Composable
fun ContentCard(vm: BrowserViewModel, s: AppState, modifier: Modifier) {
    Surface(modifier, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLowest) {
        Column(Modifier.fillMaxSize()) {
            val sec = s.secondary
            if (s.dualPane && sec != null) {
                Row(Modifier.weight(1f).fillMaxWidth().padding(6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pane(vm, s, s.mainTab, right = false, Modifier.weight(1f).fillMaxSize())
                    Pane(vm, s, sec, right = true, Modifier.weight(1f).fillMaxSize())
                }
            } else {
                Box(Modifier.weight(1f).fillMaxWidth()) { FolderView(vm, s, s.active, active = true) }
            }
            if (s.statusBarVisible || s.ops.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Box(Modifier.trackContentAuxFocus("status_bar")) {
                    StatusBar(vm, s)
                }
            }
        }
    }
}

/** One side of the dual-pane commander: a path header plus an independent folder view. */
@Composable
private fun Pane(vm: BrowserViewModel, s: AppState, tab: TabState, right: Boolean, modifier: Modifier) {
    val cs = MaterialTheme.colorScheme
    val active = s.rightActive == right
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier.clip(shape)
            .border(if (active) 2.dp else 1.dp, if (active) cs.primary else cs.outlineVariant, shape)
            // Any press inside a pane focuses it first, so the click acts on that pane.
            .pointerInput(right) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    vm.activatePane(right)
                }
            },
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 32.dp).background(if (active) cs.secondaryContainer else cs.surfaceContainerLow)
                .dropTarget(tab.path.takeIf { !FsPath.isVirtual(it) }).padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val paneIcon = if (com.droid.wayfinder.data.SystemDocumentsBridge.isPhonePath(tab.path)) {
                Icons.Outlined.Smartphone
            } else {
                Icons.Outlined.FolderOpen
            }
            Icon(paneIcon, null, Modifier.size(16.dp), tint = if (active) cs.onSecondaryContainer else cs.onSurfaceVariant)
            Text(
                s.displayPath(tab.path, " / "), Modifier.weight(1f).padding(start = 8.dp),
                style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.StartEllipsis,
                color = if (active) cs.onSecondaryContainer else cs.onSurfaceVariant,
            )
            if (tab.loading) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { FolderView(vm, s, tab, active) }
    }
}

@Composable
private fun FolderView(vm: BrowserViewModel, s: AppState, tab: TabState, active: Boolean) {
    val locale = activeLocale()
    val res = LocalResources.current
    val visible = remember(tab.entries, tab.searchResults, tab.recentsFilter, tab.recentsNowMs, tab.sortKey, tab.sortAsc, s.showHidden, s.marks, locale, res) {
        tab.visible(s.showHidden, locale = locale, typeLabelProvider = { it.localizedTypeLabel(res) })
    }
    val fontScale = LocalDensity.current.fontScale.coerceIn(1f, 1.35f)
    val focusCoord = LocalFocusCoordinator.current
    val emptyPaneFocusable = active && visible.isEmpty()
    val emptyPaneRequester = remember { FocusRequester() }

    DisposableEffect(emptyPaneFocusable, emptyPaneRequester) {
        if (emptyPaneFocusable) focusCoord.activeFileListRequester = emptyPaneRequester
        onDispose {
            if (focusCoord.activeFileListRequester === emptyPaneRequester) {
                focusCoord.activeFileListRequester = null
            }
        }
    }
    LaunchedEffect(active, tab.id, tab.path, emptyPaneFocusable) {
        if (emptyPaneFocusable && !focusCoord.nonListZoneFocused && s.dialog == null && !s.addressEditing && !s.paletteOpen && !s.textFocus) {
            withFrameNanos { }
            runCatching { emptyPaneRequester.requestFocus() }
        }
    }

    Column(Modifier.fillMaxSize().externalDrop(vm, tab.path)) {
        if (tab.path == FsPath.PHONE_ROOT && (s.phoneConnected || s.quickAccessAvailable)) {
            Box(Modifier.trackContentAuxFocus("phone_banner")) {
                PhoneQuickAccessBanner(vm, s.pairedPhone, s.quickAccessAvailable)
            }
        }
        if (tab.path == FsPath.SMB_ROOT && !s.localNetworkPermissionGranted && visible.isNotEmpty()) {
            Box(Modifier.trackContentAuxFocus("local_net_banner")) {
                LocalNetworkDiscoveryBanner(vm, s, tab.id)
            }
        }
        if (tab.path == FsPath.TRASH_ROOT && tab.searchResults == null) {
            Box(Modifier.trackContentAuxFocus("trash_banner")) {
                TrashNoticeBanner(vm, hasItems = visible.isNotEmpty())
            }
        }
        BoxWithConstraints(
            Modifier.weight(1f).fillMaxWidth().then(
                if (emptyPaneFocusable) {
                    Modifier.focusRequester(emptyPaneRequester).focusProperties { canFocus = true }.focusRing(RoundedCornerShape(12.dp)).focusable()
                } else {
                    Modifier
                },
            ),
        ) {
            val paneWidthDp = maxWidth.value
            LaunchedEffect(active, tab.viewMode, paneWidthDp, fontScale) {
                if (active) {
                    vm.setActiveDetailsViewport(if (tab.viewMode == ViewMode.Details) paneWidthDp else null, fontScale)
                }
            }
            when {
                tab.viewMode == ViewMode.Columns && tab.searchResults == null && tab.error == null -> MillerColumns(vm, s, tab, visible, active)
                tab.error != null && visible.isEmpty() -> ErrorView(vm, s, tab)
                tab.loading && (tab.entries.isEmpty() || (tab.path == FsPath.RECENTS_ROOT && visible.isEmpty())) && tab.searchResults == null ->
                    Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                visible.isEmpty() -> EmptyView(vm, s, tab)
                else -> EntryList(vm, s, tab, visible, active)
            }
        }
    }
}

@Composable
internal fun TrashNoticeBanner(
    vm: BrowserViewModel,
    hasItems: Boolean,
) {
    val cs = MaterialTheme.colorScheme
    val btnMod = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(RoundedCornerShape(20.dp))
    val noticeText = stringResource(R.string.trash_banner_notice)
    val actionLabel = stringResource(R.string.trash_banner_empty_action)
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(12.dp),
        color = cs.surfaceContainerHigh,
        tonalElevation = 1.dp,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val fontScale = LocalDensity.current.fontScale
            val compact = maxWidth < 520.dp || (maxWidth < 760.dp && fontScale >= 1.35f)
            val emptyButton: @Composable (Modifier) -> Unit = { extraMod ->
                OutlinedButton(
                    onClick = { vm.requestEmptyTrash() },
                    enabled = hasItems,
                    modifier = extraMod.then(btnMod),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Outlined.DeleteForever, null, Modifier.size(16.dp))
                    Text(
                        text = actionLabel,
                        modifier = Modifier.padding(start = 6.dp),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (compact) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Info, null, Modifier.size(20.dp), tint = cs.onSurfaceVariant)
                        Text(
                            text = noticeText,
                            modifier = Modifier.padding(start = 10.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant,
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        emptyButton(Modifier)
                    }
                }
            } else {
                val maxButtonWidth = maxWidth * 0.45f
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Outlined.Info, null, Modifier.size(20.dp), tint = cs.onSurfaceVariant)
                        Text(
                            text = noticeText,
                            modifier = Modifier.padding(start = 10.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant,
                        )
                    }
                    emptyButton(Modifier.widthIn(max = maxButtonWidth))
                }
            }
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun PhoneQuickAccessBanner(
    vm: BrowserViewModel,
    phone: com.droid.wayfinder.data.PairedPhone?,
    quickAccessAvailable: Boolean,
) {
    val cs = MaterialTheme.colorScheme
    val phoneName = phone?.name ?: stringResource(R.string.settings_phone_title)
    val subtitle = phone?.subtitle ?: stringResource(if (quickAccessAvailable) R.string.phone_cross_device_services else R.string.phone_internal_storage)
    val btnMod = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(RoundedCornerShape(20.dp))
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(12.dp),
        color = cs.surfaceContainerHigh,
        tonalElevation = 1.dp,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val fontScale = LocalDensity.current.fontScale
            val compact = maxWidth < (660f * fontScale).dp
            val actions: @Composable () -> Unit = {
                if (quickAccessAvailable) {
                    Button(onClick = { vm.openCrossDevicePhoneInSystemFiles() }, modifier = btnMod, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                        Icon(Icons.Outlined.Smartphone, null, Modifier.size(16.dp))
                        Text(
                            stringResource(R.string.phone_action_browse_files),
                            Modifier.padding(start = 6.dp),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    OutlinedButton(onClick = { vm.openQuickShareFolder() }, modifier = btnMod, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                        Icon(Icons.Outlined.Folder, null, Modifier.size(16.dp))
                        Text(
                            stringResource(R.string.phone_action_quick_share),
                            Modifier.padding(start = 6.dp),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Button(onClick = { vm.openQuickShareFolder() }, modifier = btnMod, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                        Icon(Icons.Outlined.Folder, null, Modifier.size(16.dp))
                        Text(
                            stringResource(R.string.phone_action_quick_share),
                            Modifier.padding(start = 6.dp),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                OutlinedButton(onClick = { vm.openPhoneHubSettings() }, modifier = btnMod, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                    Icon(Icons.Outlined.Settings, null, Modifier.size(16.dp))
                    Text(
                        stringResource(R.string.phone_action_phone_hub),
                        Modifier.padding(start = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (compact) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Smartphone, null, Modifier.size(24.dp), tint = cs.primary)
                        Column(Modifier.padding(start = 12.dp)) {
                            Text("$phoneName · $subtitle", style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                            Text(stringResource(R.string.phone_paired_subtitle), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            Text(stringResource(R.string.phone_privilege_note), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                    }
                    androidx.compose.foundation.layout.FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) { actions() }
                }
            } else {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Outlined.Smartphone, null, Modifier.size(24.dp), tint = cs.primary)
                        Column(Modifier.padding(start = 12.dp, end = 12.dp)) {
                            Text("$phoneName · $subtitle", style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                            Text(stringResource(R.string.phone_paired_subtitle), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            Text(stringResource(R.string.phone_privilege_note), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                    }
                    androidx.compose.foundation.layout.FlowRow(
                        Modifier.widthIn(max = 360.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) { actions() }
                }
            }
        }
    }
}

/**
 * Accepts files and folders dragged in from other apps (desktop Home Screen, system Files, browsers,
 * or another Wayfinder window) onto either [dest] or a specific subfolder row/tile inside this pane.
 * Same-window drags use [DragController] instead, so they never reach this target.
 */
@Composable
private fun Modifier.externalDrop(vm: BrowserViewModel, dest: String): Modifier {
    val activity = LocalContext.current.findActivity()
    val windowDragId = LocalWindowDragId.current
    val drag = LocalDrag.current
    val cs = MaterialTheme.colorScheme
    val hovering = remember(dest) { mutableStateOf(false) }
    val target = remember(dest, activity, windowDragId, drag) {
        object : DragAndDropTarget {
            private fun isAcceptableTarget(de: android.view.DragEvent, path: String): Boolean {
                val crossWindowWayfinder = (de.localState as? WayfinderDragLocalState)?.let {
                    it.windowId != windowDragId
                } == true || de.localState is List<*>
                return if (crossWindowWayfinder) {
                    com.droid.wayfinder.data.InboundDropResolver.isAcceptableCrossWindowDropTarget(path)
                } else {
                    com.droid.wayfinder.data.InboundDropResolver.isAcceptableExternalDropTarget(path)
                }
            }

            private fun updateHover(event: DragAndDropEvent) {
                val de = event.toAndroidDragEvent()
                drag.startExternal()
                val hit = drag.hitExternal(Offset(de.x, de.y))
                    ?.takeIf {
                        it != dest && isAcceptableTarget(de, it)
                    }
                drag.updateExternalHover(hit)
                hovering.value = hit == null && isAcceptableTarget(de, dest)
            }

            override fun onDrop(event: DragAndDropEvent): Boolean {
                hovering.value = false
                val de = event.toAndroidDragEvent()
                val copyHeld = drag.externalCopyMode
                val hitTarget = drag.hitExternal(Offset(de.x, de.y))
                    ?.takeIf { isAcceptableTarget(de, it) }
                drag.endExternal()
                val targetDest = hitTarget ?: dest.takeIf { isAcceptableTarget(de, it) } ?: return false

                val sameWinState = de.localState as? WayfinderDragLocalState
                if (sameWinState != null && sameWinState.windowId == windowDragId) {
                    return false
                }
                @Suppress("UNCHECKED_CAST")
                val localPaths = sameWinState?.paths ?: (de.localState as? List<String>)
                if (!localPaths.isNullOrEmpty()) {
                    val copy = copyHeld || (sameWinState?.initialCopyMode ?: false)
                    if (targetDest !in localPaths && (copy || localPaths.any { FsPath.parent(it) != targetDest })) {
                        vm.dropOn(targetDest, localPaths, copy = copy)
                    }
                    return true
                }
                val clip = de.clipData ?: return false
                val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
                if (uris.isEmpty()) return false
                val perms = activity?.requestDragAndDropPermissions(de)
                vm.handleExternalDrop(
                    uris = uris,
                    dest = targetDest,
                    clipDescription = clip.description,
                    copy = copyHeld,
                ) { perms?.release() }
                return true
            }
            override fun onEntered(event: DragAndDropEvent) = updateHover(event)
            override fun onMoved(event: DragAndDropEvent) = updateHover(event)
            override fun onExited(event: DragAndDropEvent) {
                hovering.value = false
                drag.updateExternalHover(null)
            }
            override fun onEnded(event: DragAndDropEvent) {
                hovering.value = false
                drag.endExternal()
            }
        }
    }
    return this
        .dragAndDropTarget(
            shouldStartDragAndDrop = { e ->
                val mimes = e.mimeTypes()
                if (com.droid.wayfinder.data.MIME_WAYFINDER_TAB in mimes) {
                    false
                } else {
                    val de = runCatching { e.toAndroidDragEvent() }.getOrNull()
                    val local = de?.localState as? WayfinderDragLocalState
                    if (local != null && local.windowId == windowDragId) {
                        false
                    } else {
                        val crossWindowWayfinder = (local != null && local.windowId != windowDragId) ||
                            de?.localState is List<*>
                        val destOk = if (crossWindowWayfinder) {
                            com.droid.wayfinder.data.InboundDropResolver.isAcceptableCrossWindowDropTarget(dest)
                        } else {
                            com.droid.wayfinder.data.InboundDropResolver.isAcceptableExternalDropTarget(dest)
                        }
                        val desc = de?.clipDescription
                        val hasPayload = mimes.isNotEmpty() || (desc != null && desc.mimeTypeCount > 0)
                        destOk && hasPayload
                    }
                }
            },
            target = target,
        )
        .then(if (hovering.value) Modifier.border(2.dp, cs.primary, RoundedCornerShape(12.dp)).background(cs.primary.copy(alpha = 0.06f)) else Modifier)
}

/** Pin, star, and color-tag badges shown next to an item's name. */
@Composable
fun MarkBadges(s: AppState, path: String, modifier: Modifier = Modifier, dot: Dp = 8.dp, showStar: Boolean = true, showTags: Boolean = true) {
    val starred = showStar && s.marks.isStarred(path)
    val pinned = showStar && path in s.pins
    val tags = if (showTags) s.marks.tagsOf(path).sortedBy { it.ordinal } else emptyList()
    if (!starred && !pinned && tags.isEmpty()) return
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        if (pinned) Icon(androidx.compose.material.icons.Icons.Filled.PushPin, stringResource(R.string.a11y_pinned), Modifier.size(dot + 6.dp), tint = MaterialTheme.colorScheme.primary)
        if (starred) Icon(Icons.Filled.Star, stringResource(R.string.a11y_starred), Modifier.size(dot + 6.dp), tint = StarColor)
        tags.forEach { t ->
            val tagA11y = stringResource(R.string.a11y_tagged_color, t.localizedLabel())
            Box(
                Modifier.size(dot)
                    .semantics { contentDescription = tagA11y }
                    .clip(CircleShape)
                    .background(Color(t.argb)),
            )
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun CenterMessage(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, body: String?, actions: @Composable () -> Unit = {}) {
    val cs = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp),
        Arrangement.Center,
        Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(56.dp), tint = cs.onSurfaceVariant.copy(alpha = 0.6f))
        Text(title, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        if (body != null) Text(body, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, textAlign = TextAlign.Center)
        androidx.compose.foundation.layout.FlowRow(
            Modifier.padding(top = 16.dp).trackContentAuxFocus("center_msg_actions"),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) { actions() }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun LocalNetworkDiscoveryBanner(vm: BrowserViewModel, s: AppState, tabId: Long) {
    val cs = MaterialTheme.colorScheme
    val btnMod = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(RoundedCornerShape(20.dp))
    val body = stringResource(
        if (s.localNetworkPermissionPermanentlyDenied) {
            R.string.local_network_settings_hint
        } else {
            R.string.local_network_discovery_body
        },
    )
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(12.dp),
        color = cs.surfaceContainerHigh,
        tonalElevation = 1.dp,
    ) {
        androidx.compose.foundation.layout.FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f, fill = false)) {
                Icon(Icons.Outlined.WifiFind, null, Modifier.size(22.dp), tint = cs.primary)
                Column(Modifier.padding(start = 12.dp, end = 12.dp)) {
                    Text(stringResource(R.string.local_network_needed_title), style = MaterialTheme.typography.titleSmall, color = cs.onSurface)
                    Text(body, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
            }
            if (s.localNetworkPermissionPermanentlyDenied) {
                Button(onClick = { vm.openAppDetailsSettings() }, modifier = btnMod) {
                    Text(stringResource(R.string.action_open_app_settings))
                }
            } else {
                Button(
                    onClick = { vm.requestLocalNetworkPermission(directPrompt = true, rescanOnGrant = true, reloadTabId = tabId) },
                    modifier = btnMod,
                ) {
                    Text(stringResource(R.string.action_allow_local_network))
                }
            }
        }
    }
}

private fun emptyBtnMod(): Modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(RoundedCornerShape(20.dp))

@Composable
private fun ErrorView(vm: BrowserViewModel, s: AppState, tab: TabState) {
    val e = tab.error!!
    val btnMod = emptyBtnMod()
    if (e.requiresLocalNetwork) {
        val body = if (s.localNetworkPermissionPermanentlyDenied) {
            stringResource(R.string.local_network_settings_hint)
        } else {
            e.message
        }
        CenterMessage(Icons.Outlined.WifiFind, stringResource(R.string.local_network_needed_title), body) {
            if (s.localNetworkPermissionPermanentlyDenied) {
                Button({ vm.openAppDetailsSettings() }, modifier = btnMod) {
                    Text(stringResource(R.string.action_open_app_settings))
                }
            } else {
                Button({ vm.requestLocalNetworkPermission(directPrompt = true, reloadTabId = tab.id) }, modifier = btnMod) {
                    Text(stringResource(R.string.action_allow_local_network))
                }
            }
            if (tab.canGoBack) {
                OutlinedButton({ vm.back() }, modifier = btnMod) {
                    Text(stringResource(R.string.action_go_back))
                }
            }
        }
        return
    }
    CenterMessage(Icons.Outlined.ErrorOutline, stringResource(R.string.error_cannot_open_location), e.message) {
        if (FsPath.isGdrive(tab.path)) {
            val email = tab.path.removePrefix("gdrive://").substringBefore('/')
            Button({ vm.requestMountSaf(email) }, modifier = btnMod) { Text(stringResource(R.string.action_mount_saf_picker)) }
        }
        if (e.authHost != null) {
            if (FsPath.isOneDrive(e.authHost)) {
                val accId = e.authHost.removePrefix("onedrive://").substringBefore('/').takeIf { it.isNotBlank() }
                Button({ vm.showConnectOneDriveDialog(accId) }, modifier = btnMod) { Text(stringResource(R.string.action_sign_in)) }
            } else if (FsPath.isDropbox(e.authHost)) {
                val accId = e.authHost.removePrefix("dropbox://").substringBefore('/').takeIf { it.isNotBlank() }
                Button({ vm.showConnectDropboxDialog(accId) }, modifier = btnMod) { Text(stringResource(R.string.action_sign_in)) }
            } else {
                Button({ vm.showDialog(Dialog.SmbAuth(e.authHost)) }, modifier = btnMod) { Text(stringResource(R.string.action_sign_in)) }
            }
        }
        OutlinedButton({ vm.refresh() }, modifier = btnMod) { Text(stringResource(R.string.action_retry)) }
        if (tab.canGoBack) OutlinedButton({ vm.back() }, modifier = btnMod) { Text(stringResource(R.string.action_go_back)) }
    }
}

@Composable
private fun EmptyView(vm: BrowserViewModel, s: AppState, tab: TabState) {
    val menu = LocalMenu.current
    val vc = LocalViewConfiguration.current
    var origin by remember { androidx.compose.runtime.mutableStateOf(Offset.Zero) }
    Box(
        Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = true)
                if (currentEvent.buttons.isSecondaryPressed) {
                    down.consume()
                    menu.show(origin + down.position, backgroundMenu(vm, vm.state.value))
                    waitForUpOrCancellation()?.consume()
                    return@awaitEachGesture
                }
                if (!down.isPrecise()) {
                    val deadline = down.uptimeMillis + vc.longPressTimeoutMillis
                    while (true) {
                        val now = currentEvent.changes.firstOrNull { it.id == down.id }?.uptimeMillis ?: down.uptimeMillis
                        val rem = deadline - now
                        if (rem <= 0L) {
                            try {
                                menu.openingGestureActive = true
                                menu.show(origin + down.position, backgroundMenu(vm, vm.state.value))
                                waitForUpOrCancellation()?.consume()
                            } finally {
                                menu.openingGestureActive = false
                            }
                            break
                        }
                        val ev = withTimeoutOrNull(rem) { awaitPointerEvent(PointerEventPass.Main) }
                        if (ev == null) {
                            try {
                                menu.openingGestureActive = true
                                menu.show(origin + down.position, backgroundMenu(vm, vm.state.value))
                                waitForUpOrCancellation()?.consume()
                            } finally {
                                menu.openingGestureActive = false
                            }
                            break
                        }
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (ch.isConsumed || (ch.position - down.position).getDistance() > vc.touchSlop) break
                        if (ch.uptimeMillis >= deadline) {
                            val stillDown = ch.pressed
                            if (!stillDown) {
                                ch.consume()
                                menu.show(origin + ch.position, backgroundMenu(vm, vm.state.value))
                            } else {
                                try {
                                    menu.openingGestureActive = true
                                    menu.show(origin + ch.position, backgroundMenu(vm, vm.state.value))
                                    waitForUpOrCancellation()?.consume()
                                } finally {
                                    menu.openingGestureActive = false
                                }
                            }
                            break
                        }
                        if (!ch.pressed) break
                    }
                }
            }
        },
    ) {
        when {
            tab.query.isNotBlank() -> if (tab.searching) Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
            else {
                val filtered = tab.searchFilter.category.ordinal != 0 || tab.searchFilter.modified.ordinal != 0
                val msgRes = when {
                    tab.searchFilter.scope == SearchScope.Everywhere && filtered -> R.string.empty_search_everywhere_filtered
                    tab.searchFilter.scope == SearchScope.Everywhere -> R.string.empty_search_everywhere
                    filtered -> R.string.empty_search_in_folder_filtered
                    else -> R.string.empty_search_in_folder
                }
                CenterMessage(Icons.Outlined.SearchOff, stringResource(R.string.empty_search_title), stringResource(msgRes, tab.query))
            }
            tab.path == FsPath.RECENTS_ROOT && !tab.recentsFilter.isDefault -> CenterMessage(
                Icons.Outlined.SearchOff,
                stringResource(R.string.empty_recents_filtered_title),
                stringResource(R.string.empty_recents_filtered_body),
            ) {
                OutlinedButton({ vm.setRecentsFilter(RecentsFilter(), tab.id) }, modifier = emptyBtnMod()) {
                    Text(stringResource(R.string.action_clear_filters))
                }
            }
            tab.path == FsPath.RECENTS_ROOT -> CenterMessage(Icons.Outlined.History, stringResource(R.string.empty_recents_title), stringResource(R.string.empty_recents_body))
            tab.path == FsPath.STARRED_ROOT -> CenterMessage(Icons.Outlined.StarOutline, stringResource(R.string.empty_starred_title), stringResource(R.string.empty_starred_body))
            tab.path == FsPath.PHONE_ROOT -> {
                val isUsbMtp = s.pairedPhone?.transport == com.droid.wayfinder.data.PhoneTransport.USB_MTP
                val note = stringResource(R.string.phone_privilege_note)
                val btnMod = emptyBtnMod()
                CenterMessage(
                    Icons.Outlined.Smartphone,
                    s.pairedPhone?.name ?: stringResource(if (s.quickAccessAvailable) R.string.empty_phone_cross_device_title else R.string.empty_phone_connect_title),
                    when {
                        s.pairedPhone != null && !s.pairedPhone.isMounted && isUsbMtp ->
                            stringResource(R.string.empty_phone_usb_body, s.pairedPhone.name)
                        s.quickAccessAvailable ->
                            stringResource(R.string.empty_phone_quick_access_body)
                        s.pairedPhone != null && !s.pairedPhone.isMounted ->
                            stringResource(R.string.empty_phone_paired_body, s.pairedPhone.name)
                        else ->
                            stringResource(R.string.empty_phone_generic_body)
                    } + "\n\n$note",
                ) {
                    if (isUsbMtp) {
                        Button({ vm.requestMountPhoneStorage(s.pairedPhone) }, modifier = btnMod) {
                            Icon(Icons.Outlined.Smartphone, null, Modifier.size(18.dp))
                            Text(stringResource(R.string.action_mount_usb_phone_folders), Modifier.padding(start = 6.dp))
                        }
                        if (s.quickAccessAvailable) {
                            OutlinedButton({ vm.openCrossDevicePhoneInSystemFiles() }, modifier = btnMod) { Text(stringResource(R.string.action_browse_phone_files_window)) }
                        }
                        OutlinedButton({ vm.requestImportFromPhone() }, modifier = btnMod) { Text(stringResource(R.string.action_import_files_ellipsis)) }
                    } else if (s.quickAccessAvailable) {
                        Button({ vm.openCrossDevicePhoneInSystemFiles() }, modifier = btnMod) {
                            Icon(Icons.Outlined.Smartphone, null, Modifier.size(18.dp))
                            Text(stringResource(R.string.action_browse_phone_files_window), Modifier.padding(start = 6.dp))
                        }
                        OutlinedButton({ vm.requestImportFromPhone() }, modifier = btnMod) { Text(stringResource(R.string.action_import_files_from_phone_ellipsis)) }
                        OutlinedButton({ vm.requestMountPhoneStorage(s.pairedPhone) }, modifier = btnMod) { Text(stringResource(R.string.action_mount_usb_phone_mtp)) }
                    } else {
                        Button({ vm.requestImportFromPhone() }, modifier = btnMod) {
                            Icon(Icons.Outlined.Smartphone, null, Modifier.size(18.dp))
                            Text(stringResource(R.string.action_import_files_from_phone_ellipsis), Modifier.padding(start = 6.dp))
                        }
                        OutlinedButton({ vm.requestMountPhoneStorage(s.pairedPhone) }, modifier = btnMod) { Text(stringResource(R.string.action_mount_usb_phone_mtp)) }
                    }
                    if (!s.bluetoothPermissionGranted) {
                        OutlinedButton({ vm.requestBluetoothPermission() }, modifier = btnMod) { Text(stringResource(R.string.action_allow_bluetooth_detection)) }
                    }
                    OutlinedButton({ vm.openPhoneHubSettings() }, modifier = btnMod) { Text(stringResource(R.string.action_phone_hub_settings)) }
                    OutlinedButton({ vm.openQuickShareFolder() }, modifier = btnMod) { Text(stringResource(R.string.action_quick_share_folder)) }
                }
            }
            FsPath.tagOf(tab.path) != null -> {
                val tagName = FsPath.tagOf(tab.path)?.localizedLabel() ?: FsPath.name(tab.path)
                CenterMessage(Icons.AutoMirrored.Outlined.Label, stringResource(R.string.empty_tag_title, tagName), stringResource(R.string.empty_tag_body))
            }
            FsPath.isZip(tab.path) -> CenterMessage(Icons.Outlined.FolderOpen, stringResource(R.string.empty_archive_folder_title), null)
            tab.path == FsPath.SMB_ROOT && !s.localNetworkPermissionGranted -> CenterMessage(
                Icons.Outlined.WifiFind,
                stringResource(R.string.local_network_needed_title),
                stringResource(
                    if (s.localNetworkPermissionPermanentlyDenied) {
                        R.string.local_network_settings_hint
                    } else {
                        R.string.local_network_discovery_body
                    },
                ),
            ) {
                if (s.localNetworkPermissionPermanentlyDenied) {
                    Button({ vm.openAppDetailsSettings() }, modifier = emptyBtnMod()) {
                        Text(stringResource(R.string.action_open_app_settings))
                    }
                } else {
                    Button(
                        { vm.requestLocalNetworkPermission(directPrompt = true, rescanOnGrant = true, reloadTabId = tab.id) },
                        modifier = emptyBtnMod(),
                    ) {
                        Text(stringResource(R.string.action_allow_local_network))
                    }
                }
                OutlinedButton({ vm.showConnectDialog() }, modifier = emptyBtnMod()) {
                    Text(stringResource(R.string.palette_connect_server))
                }
            }
            tab.path == FsPath.SMB_ROOT -> CenterMessage(
                Icons.Outlined.WifiFind, stringResource(if (s.scanning) R.string.empty_network_scanning_title else R.string.empty_network_none_title),
                stringResource(R.string.empty_network_body),
            ) {
                Button({ vm.showConnectDialog() }, modifier = emptyBtnMod()) { Text(stringResource(R.string.palette_connect_server)) }
                OutlinedButton({ vm.refresh() }, modifier = emptyBtnMod()) { Text(stringResource(R.string.action_rescan_network)) }
            }
            tab.path == FsPath.TRASH_ROOT -> CenterMessage(Icons.Outlined.FolderOpen, stringResource(R.string.empty_trash_title), stringResource(R.string.empty_trash_body))
            !s.showHidden && tab.entries.any { it.isHidden } -> CenterMessage(
                Icons.Outlined.FolderOpen,
                stringResource(R.string.empty_only_hidden_title),
                icuStringResource(R.string.empty_only_hidden_body_plural, tab.entries.count { it.isHidden }),
            ) { Button({ vm.toggleHidden() }, modifier = emptyBtnMod()) { Text(stringResource(R.string.action_show_hidden_files)) } }
            else -> CenterMessage(Icons.Outlined.FolderOpen, stringResource(R.string.empty_folder_title), stringResource(R.string.empty_folder_body))
        }
    }
}

@Composable
private fun EntryList(vm: BrowserViewModel, s: AppState, tab: TabState, entries: List<FileEntry>, active: Boolean) {
    val menu = LocalMenu.current
    val density = LocalDensity.current
    val focusCoord = LocalFocusCoordinator.current
    val rb = remember(tab.id, tab.viewMode) { RubberBandState() }
    val scrolls = remember { ScrollStates() }
    val listState = scrolls.lists.getOrPut(tab.id) { LazyListState() }
    val gridState = scrolls.grids.getOrPut(tab.id) { LazyGridState() }
    val visiblePaths = remember(entries) { entries.mapTo(HashSet(entries.size)) { it.path } }
    val ctx = LocalContext.current
    val firstVisibleBucket = if (tab.viewMode == com.droid.wayfinder.data.ViewMode.Grid) {
        gridState.firstVisibleItemIndex / 64
    } else {
        listState.firstVisibleItemIndex / 64
    }
    LaunchedEffect(tab.id, tab.path, tab.selection, tab.focused, entries, s.mounts, firstVisibleBucket) {
        if (android.os.Build.FINGERPRINT == "robolectric") return@LaunchedEffect
        val startIdx = ((firstVisibleBucket * 64) - 16).coerceAtLeast(0)
        val prewarmPaths = buildList {
            val seen = HashSet<String>(256)
            tab.focused?.let { f -> if (seen.add(f)) add(f) }
            for (sel in tab.selection) {
                if (size >= 256) break
                if (seen.add(sel)) add(sel)
            }
            for (idx in startIdx until entries.size) {
                if (size >= 256) break
                val p = entries[idx].path
                if (seen.add(p)) add(p)
            }
            for (idx in 0 until minOf(startIdx, entries.size)) {
                if (size >= 256) break
                val p = entries[idx].path
                if (seen.add(p)) add(p)
            }
        }
        if (prewarmPaths.isEmpty()) return@LaunchedEffect
        val knownDirs = entries.mapNotNullTo(HashSet()) { if (it.isDir) it.path else null }
        val mounts = vm.currentSafMounts()
        val primaryRoot = s.primaryRootPath ?: com.droid.wayfinder.data.LocalUriResolver.defaultPrimaryRoot()
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.droid.wayfinder.data.OutboundDragResolver.prewarm(
                ctx = ctx,
                paths = prewarmPaths,
                safMounts = mounts,
                knownDirPaths = knownDirs,
                primaryStorageRoot = primaryRoot,
            )
        }
    }

    val rovingPath = remember(entries, tab.focused) {
        tab.focused?.takeIf { f -> entries.any { it.path == f } } ?: entries.firstOrNull()?.path
    }
    LaunchedEffect(active, tab.id, tab.path, rovingPath) {
        if (active && rovingPath != null && !focusCoord.nonListZoneFocused && s.dialog == null && !s.addressEditing && !s.paletteOpen && !s.textFocus) {
            withFrameNanos { }
            focusCoord.focusFileList()
        }
    }

    // Reset scroll when navigating within a tab (but not when switching tabs).
    LaunchedEffect(tab.id, tab.path) {
        rb.clear()
        if (scrolls.lastPath[tab.id] != tab.path) {
            scrolls.lastPath[tab.id] = tab.path
            listState.scrollToItem(0); gridState.scrollToItem(0)
        }
    }
    // Keep the keyboard-focused item visible.
    LaunchedEffect(tab.focused, tab.viewMode) {
        val idx = entries.indexOfFirst { it.path == tab.focused }
        if (idx < 0) return@LaunchedEffect
        if (tab.viewMode == ViewMode.Grid) {
            val info = gridState.layoutInfo.visibleItemsInfo
            val first = info.firstOrNull()?.index ?: 0
            val last = info.lastOrNull()?.index ?: 0
            if (idx < first) gridState.animateScrollToItem(idx)
            else if (idx > last - 1) gridState.animateScrollToItem((idx - (last - first) + s.gridColumns).coerceAtLeast(0))
        } else {
            val info = listState.layoutInfo.visibleItemsInfo
            val first = info.firstOrNull()?.index ?: 0
            val last = info.lastOrNull()?.index ?: 0
            if (idx <= first) listState.animateScrollToItem(idx)
            else if (idx >= last) listState.animateScrollToItem((idx - (last - first) + 2).coerceAtLeast(0))
        }
    }

    BoxWithConstraints(
        Modifier.fillMaxSize()
            .pointerInput(Unit) {
                // Ctrl + scroll zooms the grid.
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent(PointerEventPass.Initial)
                        if (e.type == PointerEventType.Scroll && e.keyboardModifiers.isCtrlPressed && vm.state.value.active.viewMode == ViewMode.Grid) {
                            val dy = e.changes.first().scrollDelta.y
                            vm.setGridSize(vm.state.value.gridSize - dy * 12f)
                            e.changes.forEach { it.consume() }
                        }
                    }
                }
            },
    ) {
        val width = maxWidth
        when (tab.viewMode) {
            ViewMode.Grid -> {
                val cell = s.gridSize.dp + 12.dp
                val cols = (with(density) { constraints.maxWidth.toDp() } / cell).toInt().coerceAtLeast(1)
                LaunchedEffect(cols, constraints.maxHeight, active) { if (active) vm.setGridColumns(cols, (constraints.maxHeight / density.density / 120f).toInt().coerceAtLeast(3)) }
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.fillMaxSize().rubberBand(
                            state = rb,
                            currentSelection = { vm.state.value.tabById(tab.id)?.selection.orEmpty() },
                            validPaths = { visiblePaths },
                            canDragPath = { p -> canDragEntry(vm.state.value.tabById(tab.id) ?: tab, p) },
                            scrollBy = { delta -> gridState.scrollBy(delta) },
                            canScrollUp = { gridState.canScrollBackward },
                            canScrollDown = { gridState.canScrollForward },
                            onSelect = { set -> vm.setSelection(set, tab.id) },
                            onEmptyClick = { vm.clearSelection(tab.id) },
                            onSecondary = { vm.clearSelection(tab.id); menu.show(it, backgroundMenu(vm, vm.state.value)) },
                            onDragEnd = { vm.syncFocusToSelection(tab.id, interiorVisibleGridPaths(gridState)) },
                        ),
                    ) {
                        LazyVerticalGrid(
                            GridCells.Adaptive(cell), Modifier.fillMaxSize(), gridState,
                            contentPadding = PaddingValues(start = 12.dp, top = 12.dp, end = 16.dp, bottom = 96.dp),
                        ) {
                            items(entries, key = { it.path }) { e -> GridCell(vm, s, tab, e, rb, isRovingTarget = active && e.path == rovingPath) }
                        }
                        MarqueeOverlay(rb)
                    }
                    LazyGridScrollbar(gridState, Modifier.align(Alignment.CenterEnd))
                }
            }
            else -> {
                val details = tab.viewMode == ViewMode.Details
                LaunchedEffect(active, details) { if (active) vm.setGridColumns(1, (constraints.maxHeight / density.density / (if (details) 48f else 44f)).toInt().coerceAtLeast(3)) }
                Column(Modifier.fillMaxSize()) {
                    if (details) DetailsHeader(vm, s, tab, width)
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        Box(
                            Modifier.fillMaxSize().rubberBand(
                                state = rb,
                                currentSelection = { vm.state.value.tabById(tab.id)?.selection.orEmpty() },
                                validPaths = { visiblePaths },
                                canDragPath = { p -> canDragEntry(vm.state.value.tabById(tab.id) ?: tab, p) },
                                scrollBy = { delta -> listState.scrollBy(delta) },
                                canScrollUp = { listState.canScrollBackward },
                                canScrollDown = { listState.canScrollForward },
                                onSelect = { set -> vm.setSelection(set, tab.id) },
                                onEmptyClick = { vm.clearSelection(tab.id) },
                                onSecondary = { vm.clearSelection(tab.id); menu.show(it, backgroundMenu(vm, vm.state.value)) },
                                onDragEnd = { vm.syncFocusToSelection(tab.id, interiorVisibleListPaths(listState)) },
                            ),
                        ) {
                            LazyColumn(Modifier.fillMaxSize(), listState, contentPadding = PaddingValues(vertical = 4.dp)) {
                                items(entries, key = { it.path }) { e -> EntryRow(vm, s, tab, e, rb, details, width, isRovingTarget = active && e.path == rovingPath) }
                                item("filler") { Box(Modifier.fillParentMaxHeightCompat().fillMaxWidth()) }
                            }
                            MarqueeOverlay(rb)
                        }
                        LazyListScrollbar(listState, Modifier.align(Alignment.CenterEnd))
                    }
                }
            }
        }
    }
}

// Spacer item that gives rubber-band/context-click room below the last row.
private fun Modifier.fillParentMaxHeightCompat(): Modifier = this.height(160.dp)

private fun interiorVisibleListPaths(state: LazyListState): List<String> {
    val info = state.layoutInfo.visibleItemsInfo
    val interior = if (info.size >= 3) info.subList(1, info.size - 1) else info
    val mapped = interior.mapNotNull { (it.key as? String)?.takeIf { k -> k != "filler" } }
    return mapped.ifEmpty { info.mapNotNull { (it.key as? String)?.takeIf { k -> k != "filler" } } }
}

private fun interiorVisibleGridPaths(state: LazyGridState): List<String> {
    val info = state.layoutInfo.visibleItemsInfo
    val interior = if (info.size >= 2) info.subList(0, info.size - 1) else info
    val mapped = interior.mapNotNull { it.key as? String }
    return mapped.ifEmpty { info.mapNotNull { it.key as? String } }
}

private const val ROW_FIXED_OVERHEAD_DP = 82f // 48dp row horizontal padding + 34dp leading icon/gap

/** Returns the visible metadata columns in order that fit within [widthDp] while keeping `Name >= 140.dp`. */
internal fun visibleColumnsForWidthDp(s: AppState, widthDp: Float, fontScale: Float = 1f): List<SortKey> {
    val scale = fontScale.coerceIn(1f, 1.35f)
    val availableForMetadataDp = (widthDp - ROW_FIXED_OVERHEAD_DP - MIN_NAME_COLUMN_WIDTH_DP).coerceAtLeast(0f)
    val out = ArrayList<SortKey>(s.columnOrder.size)
    var usedDp = 0f
    for (col in s.columnOrder) {
        if (col == SortKey.Name || !s.isColumnVisible(col)) continue
        val colWidthDp = s.columnWidth(col) * scale
        if (usedDp + colWidthDp <= availableForMetadataDp + 0.5f) {
            out += col
            usedDp += colWidthDp
        } else {
            break
        }
    }
    return out
}

/** Returns the visible metadata columns in order that fit within [width] while keeping `Name >= 140.dp`. */
internal fun visibleColumnsForWidth(s: AppState, width: Dp, fontScale: Float = 1f): List<SortKey> =
    visibleColumnsForWidthDp(s, width.value, fontScale)

/** Right-click menu of the Details header: toggles all metadata columns and offers Reset columns. */
fun columnsMenu(vm: BrowserViewModel, s: AppState): List<MenuEntry> = listOf(
    MenuEntry.Item(vm.str(R.string.menu_modified_column), Icons.Outlined.History, checked = s.modifiedColumn) { vm.toggleModifiedColumn() },
    MenuEntry.Item(vm.str(R.string.menu_type_column), Icons.Outlined.ViewColumn, checked = s.typeColumn) { vm.toggleTypeColumn() },
    MenuEntry.Item(vm.str(R.string.menu_size_column), Icons.Outlined.ViewHeadline, checked = s.sizeColumn) { vm.toggleSizeColumn() },
    MenuEntry.Item(vm.str(R.string.menu_tags_column), Icons.AutoMirrored.Outlined.Label, checked = s.tagsColumn) { vm.toggleTagsColumn() },
    MenuEntry.Item(vm.str(R.string.menu_perms_column), Icons.Outlined.Lock, checked = s.permsColumn) { vm.togglePermsColumn() },
    MenuEntry.Divider,
    MenuEntry.Item(vm.str(R.string.action_reset_columns), Icons.Outlined.Refresh) { vm.resetColumns() },
)

private val COLUMN_DIVIDER_GUTTER = 10.dp
private val COLUMN_END_PAD = 4.dp

/** Builds a crisp column-resize pointer icon (`←|→`: vertical line with left/right arrows). */
private fun createColumnResizePointerIcon(ctx: android.content.Context): PointerIcon {
    return try {
        val d = ctx.resources.displayMetrics.density.coerceIn(1f, 4f)
        val sizePx = (24f * d).roundToInt().coerceIn(24, 96)
        val bmp = android.graphics.Bitmap.createBitmap(sizePx, sizePx, android.graphics.Bitmap.Config.ARGB_8888)
        bmp.density = ctx.resources.displayMetrics.densityDpi
        val canvas = android.graphics.Canvas(bmp)
        fun u(dp: Float): Float = dp * (sizePx / 24f)
        val path = android.graphics.Path().apply {
            // Center vertical divider bar
            moveTo(u(12f), u(4.5f))
            lineTo(u(12f), u(19.5f))
            // Left arrow (shaft + chevron)
            moveTo(u(9.5f), u(12f))
            lineTo(u(3.8f), u(12f))
            moveTo(u(6.8f), u(8.8f))
            lineTo(u(3.5f), u(12f))
            lineTo(u(6.8f), u(15.2f))
            // Right arrow (shaft + chevron)
            moveTo(u(14.5f), u(12f))
            lineTo(u(20.2f), u(12f))
            moveTo(u(17.2f), u(8.8f))
            lineTo(u(20.5f), u(12f))
            lineTo(u(17.2f), u(15.2f))
        }
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }
        paint.color = android.graphics.Color.WHITE
        paint.strokeWidth = u(3.4f)
        canvas.drawPath(path, paint)
        paint.color = android.graphics.Color.BLACK
        paint.strokeWidth = u(1.6f)
        canvas.drawPath(path, paint)
        val center = sizePx / 2f
        PointerIcon(AndroidPointerIcon.create(bmp, center, center))
    } catch (_: Throwable) {
        PointerIcon(AndroidPointerIcon.getSystemIcon(ctx, AndroidPointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW))
    }
}

@Composable
private fun DetailsHeader(vm: BrowserViewModel, s: AppState, tab: TabState, width: Dp) {
    val cs = MaterialTheme.colorScheme
    val ctx = LocalContext.current
    val menu = LocalMenu.current
    val density = LocalDensity.current
    val fontScale = density.fontScale.coerceIn(1f, 1.35f)
    val resizeCursor = remember(ctx, density.density) { createColumnResizePointerIcon(ctx) }
    val visibleCols = visibleColumnsForWidth(s, width, fontScale)
    var origin by remember { androidx.compose.runtime.mutableStateOf(Offset.Zero) }
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 36.dp)
                .onGloballyPositioned { origin = it.positionInRoot() }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        if (currentEvent.buttons.isSecondaryPressed) {
                            down.consume(); menu.show(origin + down.position, columnsMenu(vm, vm.state.value))
                        }
                    }
                }
                .padding(horizontal = 24.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            @Composable
            fun headerLabel(label: String, key: SortKey, mod: Modifier, reorderable: Boolean = false) {
                val coordsHolder = remember { arrayOfNulls<LayoutCoordinates>(1) }
                val dragMod = if (!reorderable) {
                    Modifier
                } else {
                    Modifier
                        .onGloballyPositioned { coordsHolder[0] = it }
                        .pointerInput(key, fontScale, width) {
                            val minTriggerPx = 40.dp.toPx()
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                if (currentEvent.buttons.isSecondaryPressed) return@awaitEachGesture
                                val touchSlopPx = viewConfiguration.touchSlop
                                val startRootX = (coordsHolder[0]?.positionInRoot()?.x ?: 0f) + down.position.x
                                var anchorRootX = startRootX
                                var dragged = false
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) {
                                        if (dragged) change.consume()
                                        break
                                    }
                                    val curRootX = (coordsHolder[0]?.positionInRoot()?.x ?: 0f) + change.position.x
                                    if (!dragged && abs(curRootX - startRootX) > touchSlopPx) {
                                        dragged = true
                                    }
                                    if (dragged) {
                                        // Consume once horizontal movement passes touchSlop so aborted (< 40.dp)
                                        // or edge-bound drags cancel .clickable instead of triggering sort on release.
                                        change.consume()
                                        val dxPx = curRootX - anchorRootX
                                        val curState = vm.state.value
                                        val curVisible = visibleColumnsForWidth(curState, width, fontScale)
                                        val idx = curVisible.indexOf(key)
                                        if (idx >= 0) {
                                            if (dxPx >= minTriggerPx && idx < curVisible.lastIndex) {
                                                val neighbor = curVisible[idx + 1]
                                                val neighborWidthPx = (curState.columnWidth(neighbor) * fontScale).dp.toPx()
                                                vm.moveColumn(key, 1, scope = curVisible)
                                                anchorRootX += neighborWidthPx.coerceAtLeast(minTriggerPx)
                                            } else if (dxPx <= -minTriggerPx && idx > 0) {
                                                val neighbor = curVisible[idx - 1]
                                                val neighborWidthPx = (curState.columnWidth(neighbor) * fontScale).dp.toPx()
                                                vm.moveColumn(key, -1, scope = curVisible)
                                                anchorRootX -= neighborWidthPx.coerceAtLeast(minTriggerPx)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                }
                Row(
                    mod.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .trackContentAuxFocus("details_header_${key.name}")
                        .focusRing(RoundedCornerShape(10.dp))
                        .then(dragMod)
                        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.sort_by_format, label)) { vm.setSort(key) },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Start,
                ) {
                    Text(label, style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (tab.sortKey == key) Icon(
                        if (tab.sortAsc) Icons.Outlined.ArrowUpward else Icons.Outlined.ArrowDownward,
                        stringResource(if (tab.sortAsc) R.string.a11y_sorted_ascending else R.string.a11y_sorted_descending), Modifier.padding(start = 4.dp).size(14.dp), tint = cs.onSurfaceVariant,
                    )
                }
            }
            Box(Modifier.width(34.dp))
            headerLabel(SortKey.Name.localizedLabel(), SortKey.Name, Modifier.weight(1f).widthIn(min = MIN_NAME_COLUMN_WIDTH_DP.dp).padding(end = COLUMN_END_PAD))
            for (col in visibleCols) {
                key(col) {
                    val colW = (s.columnWidth(col) * fontScale).dp
                    val label = col.localizedLabel()
                    Row(
                        Modifier.width(colW).fillMaxHeightCompat(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ColumnDividerHandle(
                            vm = vm,
                            col = col,
                            label = label,
                            fontScale = fontScale,
                            containerWidth = width,
                            resizeCursor = resizeCursor,
                        )
                        headerLabel(label, col, Modifier.weight(1f).padding(end = COLUMN_END_PAD), reorderable = true)
                    }
                }
            }
        }
        HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.6f))
    }
}

@Composable
private fun ColumnDividerHandle(
    vm: BrowserViewModel,
    col: SortKey,
    label: String,
    fontScale: Float,
    containerWidth: Dp,
    resizeCursor: PointerIcon,
) {
    val cs = MaterialTheme.colorScheme
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val handleDesc = stringResource(R.string.column_resize_handle_desc, label)
    val coordsHolder = remember { arrayOfNulls<LayoutCoordinates>(1) }
    Box(
        Modifier.width(COLUMN_DIVIDER_GUTTER).fillMaxHeightCompat()
            .hoverable(hover)
            .pointerHoverIcon(resizeCursor)
            .onGloballyPositioned { coordsHolder[0] = it }
            .semantics { contentDescription = handleDesc }
            .pointerInput(col, fontScale, containerWidth) {
                var lastTapUpUptimeMs = -10_000L
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (currentEvent.buttons.isSecondaryPressed) return@awaitEachGesture
                    val downTime = down.uptimeMillis
                    val startRootX = (coordsHolder[0]?.positionInRoot()?.x ?: 0f) + down.position.x
                    val initState = vm.state.value
                    val curVisible = visibleColumnsForWidth(initState, containerWidth, fontScale)
                    val colIdx = curVisible.indexOf(col)
                    val leftCol = if (colIdx > 0) curVisible[colIdx - 1] else SortKey.Name
                    val startRightW = initState.columnWidth(col)
                    val startLeftW = if (leftCol != SortKey.Name) initState.columnWidth(leftCol) else 0f
                    val maxFirstColW = if (leftCol == SortKey.Name) {
                        val otherColsLogicalDp = curVisible.filter { it != col }
                            .sumOf { initState.columnWidth(it).toDouble() }.toFloat()
                        val availableLogicalDp = ((containerWidth.value - ROW_FIXED_OVERHEAD_DP - MIN_NAME_COLUMN_WIDTH_DP)
                            .coerceAtLeast(0f)) / fontScale
                        val maxFromAvailable = (availableLogicalDp - otherColsLogicalDp)
                            .coerceIn(MIN_COLUMN_WIDTH_DP, MAX_COLUMN_WIDTH_DP)
                        maxOf(startRightW, maxFromAvailable).coerceAtMost(MAX_COLUMN_WIDTH_DP)
                    } else {
                        MAX_COLUMN_WIDTH_DP
                    }
                    var dragged = false
                    var upTime = downTime
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        upTime = change.uptimeMillis
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        val curRootX = (coordsHolder[0]?.positionInRoot()?.x ?: 0f) + change.position.x
                        val dxPx = curRootX - startRootX
                        if (!dragged && abs(dxPx) > 2f) {
                            dragged = true
                        }
                        if (dragged) {
                            change.consume()
                            val deltaDp = (dxPx / density) / fontScale
                            if (leftCol == SortKey.Name) {
                                // Divider between Name (flex) and first metadata column: trades width with Name.
                                val nextRightW = (startRightW - deltaDp).coerceIn(MIN_COLUMN_WIDTH_DP, maxFirstColW)
                                vm.setColumnWidth(col, nextRightW)
                            } else {
                                // Interior divider between leftCol and col: trades width 1-for-1 between the two columns.
                                val minDelta = maxOf(MIN_COLUMN_WIDTH_DP - startLeftW, startRightW - MAX_COLUMN_WIDTH_DP)
                                val maxDelta = minOf(MAX_COLUMN_WIDTH_DP - startLeftW, startRightW - MIN_COLUMN_WIDTH_DP)
                                val effectiveDelta = if (minDelta <= maxDelta) deltaDp.coerceIn(minDelta, maxDelta) else 0f
                                vm.setColumnWidths(
                                    mapOf(
                                        leftCol to (startLeftW + effectiveDelta),
                                        col to (startRightW - effectiveDelta),
                                    ),
                                )
                            }
                        }
                    }
                    if (!dragged) {
                        if (downTime - lastTapUpUptimeMs <= viewConfiguration.doubleTapTimeoutMillis) {
                            if (leftCol == SortKey.Name) {
                                vm.resetColumnWidth(col)
                            } else {
                                vm.resetColumnWidths(leftCol, col)
                            }
                            lastTapUpUptimeMs = -10_000L
                        } else {
                            lastTapUpUptimeMs = upTime
                        }
                    } else {
                        lastTapUpUptimeMs = -10_000L
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.width(if (hovered) 2.dp else 1.dp).height(16.dp)
                .background(if (hovered) cs.primary else cs.outlineVariant.copy(alpha = 0.6f)),
        )
    }
}

private fun Modifier.fillMaxHeightCompat(): Modifier = this.heightIn(min = 48.dp)

private fun canDragEntry(tab: TabState, path: String): Boolean =
    !FsPath.isVirtual(path) && tab.path != FsPath.SMB_ROOT

/** Tracks icon + name (+ optional subtitle) bounds in root coordinates so row whitespace can start marquee selection. */
private class RowHandleTracker(private val rb: RubberBandState, private val path: String) {
    private var row: androidx.compose.ui.geometry.Rect? = null
    private var icon: androidx.compose.ui.geometry.Rect? = null
    private var name: androidx.compose.ui.geometry.Rect? = null
    private var sub: androidx.compose.ui.geometry.Rect? = null

    fun onRow(r: androidx.compose.ui.geometry.Rect?) {
        row = r
        if (r == null) rb.dragHandleBounds.remove(path) else sync()
    }
    fun onIcon(r: androidx.compose.ui.geometry.Rect) { icon = r; sync() }
    fun onName(r: androidx.compose.ui.geometry.Rect) { name = r; sync() }
    fun onSub(r: androidx.compose.ui.geometry.Rect?) { sub = r; sync() }

    private fun sync() {
        val r = row ?: return
        val parts = listOfNotNull(icon, name, sub)
        if (parts.isEmpty()) {
            rb.dragHandleBounds.remove(path)
            return
        }
        val left = parts.minOf { it.left }.coerceAtLeast(r.left)
        val right = parts.maxOf { it.right }.coerceAtMost(r.right)
        rb.dragHandleBounds[path] = androidx.compose.ui.geometry.Rect(left, r.top, right, r.bottom)
    }
}

/** Selection, drag-and-drop, click, keyboard focus, and context-menu behaviour shared by rows and grid cells. */
@Composable
private fun Modifier.entryInteractions(
    vm: BrowserViewModel,
    tab: TabState,
    e: FileEntry,
    rb: RubberBandState,
    focusShape: Shape,
    isRovingTarget: Boolean,
    handleTracker: RowHandleTracker? = null,
): Modifier {
    val menu = LocalMenu.current
    val focusCoord = LocalFocusCoordinator.current
    val touchLongPressSelectsOnly = LocalTouchLongPressSelectsOnly.current
    val haptics = LocalHapticFeedback.current
    val itemFocusRequester = remember { FocusRequester() }
    val selected = e.path in tab.selection
    DisposableEffect(rb, e.path) {
        onDispose {
            rb.itemBounds.remove(e.path)
            rb.dragHandleBounds.remove(e.path)
        }
    }
    DisposableEffect(isRovingTarget, itemFocusRequester) {
        if (isRovingTarget) focusCoord.activeFileListRequester = itemFocusRequester
        onDispose {
            if (focusCoord.activeFileListRequester === itemFocusRequester) {
                focusCoord.activeFileListRequester = null
            }
        }
    }
    LaunchedEffect(isRovingTarget) {
        val st = vm.state.value
        if (isRovingTarget && !focusCoord.nonListZoneFocused && st.dialog == null && !st.addressEditing && !st.paletteOpen && !st.textFocus) {
            runCatching { itemFocusRequester.requestFocus() }
        }
    }
    val dropPath = if (e.isDir && !selected && !e.isServer) e.path else null
    return this
        .onGloballyPositioned {
            val bounds = rb.recordItemCoordinates(e.path, it)
            handleTracker?.onRow(bounds)
        }
        .keyboardFocusableItem(
            shape = focusShape,
            canFocus = isRovingTarget,
            allowSpacebar = false,
            focusRequester = if (isRovingTarget) itemFocusRequester else null,
            onActivate = { _, _ -> vm.open(e) },
            onContextMenu = { off ->
                vm.setSelectionIfNotSelected(e.path)
                menu.show(off, fileMenu(vm, vm.state.value, e))
            },
        )
        .dropTarget(dropPath)
        .dragSource(
            e.path,
            paths = {
                val st = vm.state.value
                val t = st.tabById(tab.id) ?: st.active
                val visibleSel = t.selectedEntries(st.showHidden).map { it.path }
                (if (e.path in visibleSel) visibleSel else listOf(e.path)).filter { canDragEntry(t, it) }
            },
            onStart = { vm.setSelectionIfNotSelected(e.path) },
            canDrag = { rootPos ->
                val st = vm.state.value
                val t = st.tabById(tab.id) ?: st.active
                val visibleSel = t.selectedEntries(st.showHidden).mapTo(HashSet()) { it.path }
                canDragEntry(t, e.path) && (e.path in visibleSel || rb.isOnDragHandle(e.path, rootPos))
            },
            safMounts = { vm.currentSafMounts() },
            knownDirPaths = {
                val st = vm.state.value
                val t = st.tabById(tab.id) ?: st.active
                buildSet {
                    for (entry in t.entries) {
                        if (entry.isDir) add(entry.path)
                    }
                    if (e.isDir) add(e.path)
                }
            },
        )
        .mouseGestures(
            e.path,
            role = Role.Button,
            selected = selected,
            onClickLabel = stringResource(R.string.a11y_open_item, e.name),
            onClick = { ctrl, shift, touch ->
                if (touch) {
                    val st = vm.state.value
                    val t = st.tabById(tab.id) ?: st.active
                    if (t.selectedEntries(st.showHidden).isNotEmpty()) vm.click(e.path, ctrl = true, shift = false) else vm.open(e)
                } else vm.click(e.path, ctrl, shift)
            },
            onDoubleClick = { vm.open(e) },
            onSecondary = { off ->
                vm.setSelectionIfNotSelected(e.path)
                menu.show(off, fileMenu(vm, vm.state.value, e))
            },
            onMiddle = { if (e.isDir) vm.open(e, newTab = true) },
            onLongPress = { off ->
                handleFileLongPress(vm, tab.id, e, off, menu, touchLongPressSelectsOnly, haptics)
            },
        )
}

private fun handleFileLongPress(
    vm: BrowserViewModel,
    tabId: Long,
    entry: FileEntry,
    offset: Offset,
    menu: MenuController,
    selectOnly: Boolean,
    haptics: HapticFeedback,
) {
    val st = vm.state.value
    val tab = st.tabById(tabId) ?: st.active
    val actionable = !entry.isServer && !entry.isShare && !FsPath.isVirtual(entry.path)
    val toolbarInInputMode = st.addressEditing || tab.query.isNotEmpty()
    if (selectOnly && actionable && !toolbarInInputMode && entry.path !in tab.selection) {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        vm.click(entry.path, ctrl = true, shift = false)
    } else {
        vm.setSelectionIfNotSelected(entry.path)
        menu.show(offset, fileMenu(vm, st, entry))
    }
}

@Composable
private fun EntryRow(vm: BrowserViewModel, s: AppState, tab: TabState, e: FileEntry, rb: RubberBandState, details: Boolean, width: Dp, isRovingTarget: Boolean) {
    val cs = MaterialTheme.colorScheme
    val selected = e.path in tab.selection
    val focused = e.path == tab.focused
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val drag = LocalDrag.current
    val dropHover = drag.isDropHover(e.path)
    val cut = s.clipboard?.cut == true && e.path in s.clipboard.paths
    val tracker = remember(rb, e.path) { RowHandleTracker(rb, e.path) }
    val sub = e.subtitle ?: if (tab.searchResults != null || (FsPath.isCollection(tab.path) && tab.path != FsPath.RECENTS_ROOT)) FsPath.parent(e.path) else null
    LaunchedEffect(tracker, sub == null) { if (sub == null) tracker.onSub(null) }
    val bg = when {
        dropHover -> cs.primaryContainer
        selected -> cs.secondaryContainer
        hovered -> cs.onSurface.copy(alpha = 0.06f)
        else -> Color.Transparent
    }
    val shape = RoundedCornerShape(if (details) 20.dp else 16.dp)
    val keyboardMode = LocalFocusCoordinator.current.keyboardFocusVisible
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 48.dp)
            .alpha(if (cut) 0.5f else 1f)
            .clip(shape).background(bg)
            .then(if (focused && keyboardMode) Modifier.border(2.dp, cs.primary.copy(alpha = 0.7f), shape) else Modifier)
            .hoverable(hover).entryInteractions(vm, tab, e, rb, focusShape = shape, isRovingTarget = isRovingTarget, handleTracker = tracker)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(e.icon(), null, Modifier.size(22.dp).onGloballyPositioned { tracker.onIcon(it.boundsInRoot()) }, tint = e.tint())
        val fontScale = LocalDensity.current.fontScale.coerceIn(1f, 1.35f)
        val visibleCols = if (details) visibleColumnsForWidth(s, width, fontScale) else emptyList()
        val tagsColVisible = details && SortKey.Tags in visibleCols
        Column(Modifier.weight(1f).widthIn(min = MIN_NAME_COLUMN_WIDTH_DP.dp).padding(start = 12.dp, end = COLUMN_END_PAD)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    e.name,
                    Modifier.weight(1f, fill = false).onGloballyPositioned { tracker.onName(it.boundsInRoot()) },
                    style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (selected) cs.onSecondaryContainer else cs.onSurface,
                )
                if (e.isEncrypted) {
                    Icon(
                        Icons.Outlined.Lock,
                        contentDescription = stringResource(R.string.archive_password_protected),
                        modifier = Modifier.padding(start = 6.dp).size(14.dp),
                        tint = if (selected) cs.onSecondaryContainer else cs.onSurfaceVariant,
                    )
                }
                MarkBadges(s, e.path, Modifier.padding(start = 8.dp), showTags = !tagsColVisible)
            }
            if (sub != null) Text(
                sub,
                Modifier.onGloballyPositioned { tracker.onSub(it.boundsInRoot()) },
                style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (details) {
            val locale = activeLocale()
            for (col in visibleCols) {
                val colW = (s.columnWidth(col) * fontScale).dp
                val cellMod = Modifier.width(colW).padding(start = COLUMN_DIVIDER_GUTTER, end = COLUMN_END_PAD)
                when (col) {
                    SortKey.Modified -> Text(
                        formatDate(e.modified, locale), cellMod,
                        style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    SortKey.Type -> Text(
                        e.localizedTypeLabel(), cellMod,
                        style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    SortKey.Size -> Text(
                        if (e.isDir) "—" else formatLocalizedSize(e.size), cellMod,
                        style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    SortKey.Tags -> Box(cellMod) { MarkBadges(s, e.path, showStar = false) }
                    SortKey.Permissions -> Text(
                        if (e.mode != 0) FileInfo.posixString(e.mode) else "—", cellMod,
                        style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    SortKey.Name -> Unit
                }
            }
        }
    }
}

@Composable
private fun GridCell(vm: BrowserViewModel, s: AppState, tab: TabState, e: FileEntry, rb: RubberBandState, isRovingTarget: Boolean) {
    val cs = MaterialTheme.colorScheme
    val selected = e.path in tab.selection
    val focused = e.path == tab.focused
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val drag = LocalDrag.current
    val dropHover = drag.isDropHover(e.path)
    val cut = s.clipboard?.cut == true && e.path in s.clipboard.paths
    val shape = RoundedCornerShape(16.dp)
    val keyboardMode = LocalFocusCoordinator.current.keyboardFocusVisible
    val bg = when {
        dropHover -> cs.primaryContainer
        selected -> cs.secondaryContainer
        hovered -> cs.onSurface.copy(alpha = 0.06f)
        else -> Color.Transparent
    }
    Column(
        Modifier.padding(3.dp).alpha(if (cut) 0.5f else 1f).clip(shape).background(bg)
            .then(if (focused && keyboardMode) Modifier.border(2.dp, cs.primary.copy(alpha = 0.7f), shape) else Modifier)
            .hoverable(hover).entryInteractions(vm, tab, e, rb, focusShape = shape, isRovingTarget = isRovingTarget).padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1.3f).clip(RoundedCornerShape(12.dp)).background(cs.surfaceContainerLow),
            contentAlignment = Alignment.Center,
        ) {
            // Thumbnails for local and network/cloud (SMB, NAS, WebDAV, FTP, SAF) images and videos.
            EntryThumbnail(vm, e, sizePx = 360, iconSize = 44.dp, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            MarkBadges(s, e.path, Modifier.align(Alignment.TopEnd).padding(6.dp), dot = 10.dp)
        }
        Text(
            e.name, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 2,
            overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, color = if (selected) cs.onSecondaryContainer else cs.onSurface,
        )
    }
}

@Composable
private fun StatusBar(vm: BrowserViewModel, s: AppState) {
    val cs = MaterialTheme.colorScheme
    val tab = s.active
    val locale = activeLocale()
    val res = LocalResources.current
    val visible = remember(tab.entries, tab.searchResults, tab.recentsFilter, tab.recentsNowMs, s.showHidden, locale, res) {
        tab.visible(s.showHidden, locale = locale, typeLabelProvider = { it.localizedTypeLabel(res) })
    }
    val sel = remember(visible, tab.selection) { visible.filter { it.path in tab.selection } }
    val itemCountLabel = icuStringResource(R.string.item_count_plural, visible.size)
    val selectedCountLabel = if (sel.isNotEmpty()) icuStringResource(R.string.selected_count_plural, sel.size) else ""
    val searchingLabel = stringResource(R.string.status_searching)
    val percentFmt = remember(locale) { android.icu.text.NumberFormat.getPercentInstance(locale) }
    val text = buildString {
        append(itemCountLabel)
        if (sel.isNotEmpty()) {
            append("  •  $selectedCountLabel")
            val bytes = sel.saturatingTotalBytes()
            if (sel.any { !it.isDir }) append(" (${formatLocalizedSize(bytes)})")
        }
        if (tab.searching) append("  •  $searchingLabel")
    }
    val cancelDesc = stringResource(R.string.tooltip_cancel_operation)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val roomForHint = maxWidth > 720.dp && LocalDensity.current.fontScale <= 1.3f
        val compactOp = maxWidth < 520.dp
        val op = s.ops.firstOrNull()
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (op == null && sel.isEmpty() && roomForHint) {
                    Text(
                        stringResource(R.string.status_bar_shortcuts_hint),
                        style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant.copy(alpha = 0.75f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                if (op != null && !compactOp) {
                    val f = op.progress.fraction
                    Text(
                        buildString {
                            append(op.progress.title)
                            if (op.progress.current.isNotEmpty()) append(" ${op.progress.current}")
                            if (s.ops.size > 1) append("  (+${s.ops.size - 1})")
                        },
                        Modifier.widthIn(max = 280.dp).padding(end = 10.dp), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (f != null) LinearProgressIndicator({ f }, Modifier.width(120.dp)) else LinearProgressIndicator(Modifier.width(120.dp))
                    Text(if (f != null) "  ${percentFmt.format(f.toDouble())}" else "", style = MaterialTheme.typography.bodySmall, modifier = Modifier.widthIn(min = 44.dp))
                    ActionTooltip(cancelDesc) {
                        IconButton({ vm.cancelOp(op.id) }, Modifier.size(48.dp).focusRing(CircleShape)) { Icon(Icons.Outlined.Close, cancelDesc, Modifier.size(18.dp)) }
                    }
                }
            }
            if (op != null && compactOp) {
                val f = op.progress.fraction
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        buildString {
                            append(op.progress.title)
                            if (op.progress.current.isNotEmpty()) append(" ${op.progress.current}")
                            if (s.ops.size > 1) append("  (+${s.ops.size - 1})")
                        },
                        Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (f != null) LinearProgressIndicator({ f }, Modifier.width(84.dp)) else LinearProgressIndicator(Modifier.width(84.dp))
                    if (f != null) Text(percentFmt.format(f.toDouble()), style = MaterialTheme.typography.bodySmall)
                    ActionTooltip(cancelDesc) {
                        IconButton({ vm.cancelOp(op.id) }, Modifier.size(48.dp).focusRing(CircleShape)) { Icon(Icons.Outlined.Close, cancelDesc, Modifier.size(18.dp)) }
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ Miller columns (Finder-style)

private val MILLER_W = 240.dp

/**
 * Columns view: one list per ancestor folder (from the volume/share root down to the current folder),
 * scrolling horizontally. The last column is the current folder; a selected file gets a preview column.
 */
@Composable
private fun MillerColumns(vm: BrowserViewModel, s: AppState, tab: TabState, entries: List<FileEntry>, active: Boolean) {
    val cs = MaterialTheme.colorScheme
    val chain = remember(tab.path, s.roots) { FsPath.breadcrumbs(tab.path, s.rootLabels).map { it.second }.takeLast(8) }
    val cache = remember(tab.id) { HashMap<String, List<FileEntry>>() }
    val scroll = rememberScrollState()
    val rb = remember(tab.id) { RubberBandState() }
    val candidatePreview = tab.selectedEntries(s.showHidden).singleOrNull()?.takeIf { !it.isDir }
    var stablePreview by remember(tab.id, tab.path) { mutableStateOf(candidatePreview) }
    if (!rb.active) {
        stablePreview = candidatePreview
    }
    val preview = if (rb.active) stablePreview else candidatePreview
    LaunchedEffect(tab.path, preview?.path) {
        if (rb.active) {
            snapshotFlow { rb.active }.first { !it }
        }
        withFrameNanos { }
        scroll.animateScrollTo(scroll.maxValue)
    }
    LaunchedEffect(active) { if (active) vm.setGridColumns(1, 12) }
    Box(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxSize().horizontalScroll(scroll)) {
            chain.dropLast(1).forEachIndexed { i, dir ->
                AncestorColumn(vm, s, tab, dir, chain[i + 1], cache)
                VerticalDivider(color = cs.outlineVariant.copy(alpha = 0.5f))
            }
            CurrentColumn(vm, s, tab, entries, rb)
            if (preview != null) {
                VerticalDivider(color = cs.outlineVariant.copy(alpha = 0.5f))
                MillerPreview(vm, preview)
            }
        }
        HorizontalScrollbar(scroll, Modifier.align(Alignment.BottomCenter), tag = "miller_h")
    }
}

@Composable
private fun AncestorColumn(vm: BrowserViewModel, s: AppState, tab: TabState, dir: String, next: String, cache: HashMap<String, List<FileEntry>>) {
    val menu = LocalMenu.current
    val list by produceState(cache[dir] ?: emptyList(), dir, tab.entries) { value = vm.listForColumn(dir).also { cache[dir] = it } }
    val locale = activeLocale()
    val res = LocalResources.current
    val visible = remember(list, tab.sortKey, tab.sortAsc, s.showHidden, locale, res) {
        sortEntries(list.filter { s.showHidden || !it.isHidden }, tab.sortKey, tab.sortAsc, locale = locale, typeLabelProvider = { it.localizedTypeLabel(res) })
    }
    val state = rememberLazyListState()
    LaunchedEffect(visible.size, next) {
        val i = visible.indexOfFirst { it.path == next }
        val info = state.layoutInfo.visibleItemsInfo
        if (i >= 0 && (info.isEmpty() || i < info.first().index || i > info.last().index)) state.scrollToItem((i - 3).coerceAtLeast(0))
    }
    Box(Modifier.width(MILLER_W).fillMaxHeight()) {
        LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(vertical = 4.dp)) {
            items(visible, key = { it.path }) { e ->
                MillerRow(
                    s, e, highlighted = e.path == next, selected = false, focused = false,
                    Modifier
                        .keyboardFocusableItem(
                            shape = RoundedCornerShape(10.dp),
                            canFocus = e.path == next,
                            allowSpacebar = false,
                            onActivate = { _, _ -> vm.columnClick(e) },
                            onContextMenu = { off -> if (e.isDir) menu.show(off, sidebarMenu(vm, vm.state.value, e.path, e.path in vm.state.value.pins)) },
                        )
                        .dropTarget(if (e.isDir && !e.isServer) e.path else null)
                        .mouseGestures(
                            e.path,
                            role = Role.Button,
                            onClickLabel = stringResource(R.string.a11y_open_item, e.name),
                            onClick = { _, _, _ -> vm.columnClick(e) },
                            onDoubleClick = { if (!e.isDir) vm.open(e) },
                            onSecondary = { off -> if (e.isDir) menu.show(off, sidebarMenu(vm, vm.state.value, e.path, e.path in vm.state.value.pins)) },
                            onLongPress = { off -> if (e.isDir) menu.show(off, sidebarMenu(vm, vm.state.value, e.path, e.path in vm.state.value.pins)) },
                            onMiddle = { if (e.isDir) vm.open(e, newTab = true) },
                        ),
                )
            }
        }
        LazyListScrollbar(state, Modifier.align(Alignment.CenterEnd))
    }
}

@Composable
private fun CurrentColumn(vm: BrowserViewModel, s: AppState, tab: TabState, entries: List<FileEntry>, rb: RubberBandState) {
    val menu = LocalMenu.current
    val focusCoord = LocalFocusCoordinator.current
    val touchLongPressSelectsOnly = LocalTouchLongPressSelectsOnly.current
    val haptics = LocalHapticFeedback.current
    val cs = MaterialTheme.colorScheme
    val active = s.active.id == tab.id
    val state = rememberLazyListState()
    val visiblePaths = remember(entries) { entries.mapTo(HashSet(entries.size)) { it.path } }
    val ctx = LocalContext.current
    val firstVisibleBucket = state.firstVisibleItemIndex / 64
    LaunchedEffect(tab.id, tab.path, tab.selection, tab.focused, entries, s.mounts, firstVisibleBucket) {
        if (android.os.Build.FINGERPRINT == "robolectric") return@LaunchedEffect
        val startIdx = ((firstVisibleBucket * 64) - 16).coerceAtLeast(0)
        val prewarmPaths = buildList {
            val seen = HashSet<String>(256)
            tab.focused?.let { f -> if (seen.add(f)) add(f) }
            for (sel in tab.selection) {
                if (size >= 256) break
                if (seen.add(sel)) add(sel)
            }
            for (idx in startIdx until entries.size) {
                if (size >= 256) break
                val p = entries[idx].path
                if (seen.add(p)) add(p)
            }
            for (idx in 0 until minOf(startIdx, entries.size)) {
                if (size >= 256) break
                val p = entries[idx].path
                if (seen.add(p)) add(p)
            }
        }
        if (prewarmPaths.isEmpty()) return@LaunchedEffect
        val knownDirs = entries.mapNotNullTo(HashSet()) { if (it.isDir) it.path else null }
        val mounts = vm.currentSafMounts()
        val primaryRoot = s.primaryRootPath ?: com.droid.wayfinder.data.LocalUriResolver.defaultPrimaryRoot()
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.droid.wayfinder.data.OutboundDragResolver.prewarm(
                ctx = ctx,
                paths = prewarmPaths,
                safMounts = mounts,
                knownDirPaths = knownDirs,
                primaryStorageRoot = primaryRoot,
            )
        }
    }
    val rovingPath = remember(entries, tab.focused) {
        tab.focused?.takeIf { f -> entries.any { it.path == f } } ?: entries.firstOrNull()?.path
    }
    LaunchedEffect(tab.id, tab.path) {
        rb.clear()
        state.scrollToItem(0)
    }
    LaunchedEffect(active, tab.id, tab.path, rovingPath) {
        if (active && rovingPath != null && !focusCoord.nonListZoneFocused && s.dialog == null && !s.addressEditing && !s.paletteOpen && !s.textFocus) {
            withFrameNanos { }
            focusCoord.focusFileList()
        }
    }
    LaunchedEffect(tab.focused) {
        val idx = entries.indexOfFirst { it.path == tab.focused }
        val info = state.layoutInfo.visibleItemsInfo
        if (idx >= 0 && info.isNotEmpty() && (idx <= info.first().index || idx >= info.last().index)) state.animateScrollToItem((idx - 3).coerceAtLeast(0))
    }
    Box(Modifier.width(MILLER_W + 20.dp).fillMaxHeight()) {
        Box(
            Modifier.fillMaxSize().rubberBand(
                state = rb,
                currentSelection = { vm.state.value.tabById(tab.id)?.selection.orEmpty() },
                validPaths = { visiblePaths },
                canDragPath = { p -> canDragEntry(vm.state.value.tabById(tab.id) ?: tab, p) },
                scrollBy = { delta -> state.scrollBy(delta) },
                canScrollUp = { state.canScrollBackward },
                canScrollDown = { state.canScrollForward },
                onSelect = { set -> vm.setSelection(set, tab.id) },
                onEmptyClick = { vm.clearSelection(tab.id) },
                onSecondary = { vm.clearSelection(tab.id); menu.show(it, backgroundMenu(vm, vm.state.value)) },
                onDragEnd = { vm.syncFocusToSelection(tab.id, interiorVisibleListPaths(state)) },
            ),
        ) {
            when {
                tab.loading && tab.entries.isEmpty() -> CircularProgressIndicator(Modifier.align(Alignment.Center).size(28.dp))
                entries.isEmpty() -> Text(stringResource(R.string.empty_column_folder), Modifier.align(Alignment.Center), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                else -> {
                    LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(vertical = 4.dp)) {
                        items(entries, key = { it.path }) { e ->
                            val selected = e.path in tab.selection
                            val isRoving = active && e.path == rovingPath
                            val millerFocusRequester = remember { FocusRequester() }
                            val tracker = remember(rb, e.path) { RowHandleTracker(rb, e.path) }
                            DisposableEffect(rb, e.path) {
                                onDispose {
                                    rb.itemBounds.remove(e.path)
                                    rb.dragHandleBounds.remove(e.path)
                                }
                            }
                            DisposableEffect(isRoving, millerFocusRequester) {
                                if (isRoving) focusCoord.activeFileListRequester = millerFocusRequester
                                onDispose {
                                    if (focusCoord.activeFileListRequester === millerFocusRequester) {
                                        focusCoord.activeFileListRequester = null
                                    }
                                }
                            }
                            LaunchedEffect(isRoving) {
                                val st = vm.state.value
                                if (isRoving && !focusCoord.nonListZoneFocused && st.dialog == null && !st.addressEditing && !st.paletteOpen && !st.textFocus) {
                                    runCatching { millerFocusRequester.requestFocus() }
                                }
                            }
                            MillerRow(
                                s, e, highlighted = false, selected = selected, focused = e.path == tab.focused,
                                Modifier.onGloballyPositioned {
                                    val bounds = rb.recordItemCoordinates(e.path, it)
                                    tracker.onRow(bounds)
                                }
                                    .keyboardFocusableItem(
                                        shape = RoundedCornerShape(10.dp),
                                        canFocus = isRoving,
                                        allowSpacebar = false,
                                        focusRequester = if (isRoving) millerFocusRequester else null,
                                        onActivate = { _, _ -> vm.open(e) },
                                        onContextMenu = { off -> vm.setSelectionIfNotSelected(e.path); menu.show(off, fileMenu(vm, vm.state.value, e)) },
                                    )
                                    .dropTarget(if (e.isDir && !selected && !e.isServer) e.path else null)
                                    .dragSource(
                                        e.path,
                                        paths = {
                                            val st = vm.state.value
                                            val t = st.tabById(tab.id) ?: st.active
                                            val visibleSel = t.selectedEntries(st.showHidden).map { it.path }
                                            (if (e.path in visibleSel) visibleSel else listOf(e.path)).filter { canDragEntry(t, it) }
                                        },
                                        onStart = { vm.setSelectionIfNotSelected(e.path) },
                                        canDrag = { rootPos ->
                                            val st = vm.state.value
                                            val t = st.tabById(tab.id) ?: st.active
                                            val visibleSel = t.selectedEntries(st.showHidden).mapTo(HashSet()) { it.path }
                                            canDragEntry(t, e.path) && (e.path in visibleSel || rb.isOnDragHandle(e.path, rootPos))
                                        },
                                        safMounts = { vm.currentSafMounts() },
                                        knownDirPaths = {
                                            val st = vm.state.value
                                            val t = st.tabById(tab.id) ?: st.active
                                            buildSet {
                                                for (entry in t.entries) {
                                                    if (entry.isDir) add(entry.path)
                                                }
                                                if (e.isDir) add(e.path)
                                            }
                                        },
                                    )
                                    .mouseGestures(
                                        e.path,
                                        role = Role.Button,
                                        selected = selected,
                                        onClickLabel = stringResource(R.string.a11y_open_item, e.name),
                                        onClick = { ctrl, shift, touch ->
                                            val st = vm.state.value
                                            val t = st.tabById(tab.id) ?: st.active
                                            when {
                                                touch && t.selectedEntries(st.showHidden).isNotEmpty() -> vm.click(e.path, ctrl = true, shift = false)
                                                e.isDir && !ctrl && !shift -> vm.navigate(e.path)
                                                touch -> vm.open(e)
                                                else -> vm.click(e.path, ctrl, shift)
                                            }
                                        },
                                        onDoubleClick = { if (!e.isDir) vm.open(e) },
                                        onSecondary = { off -> vm.setSelectionIfNotSelected(e.path); menu.show(off, fileMenu(vm, vm.state.value, e)) },
                                        onMiddle = { if (e.isDir) vm.open(e, newTab = true) },
                                        onLongPress = { off -> handleFileLongPress(vm, tab.id, e, off, menu, touchLongPressSelectsOnly, haptics) },
                                    ),
                                handleTracker = tracker,
                            )
                        }
                        item("filler") { Box(Modifier.fillParentMaxHeightCompat().fillMaxWidth()) }
                    }
                    MarqueeOverlay(rb)
                }
            }
        }
        if (entries.isNotEmpty()) {
            LazyListScrollbar(state, Modifier.align(Alignment.CenterEnd))
        }
    }
}

@Composable
private fun MillerRow(
    s: AppState,
    e: FileEntry,
    highlighted: Boolean,
    selected: Boolean,
    focused: Boolean,
    modifier: Modifier,
    handleTracker: RowHandleTracker? = null,
) {
    val cs = MaterialTheme.colorScheme
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val drag = LocalDrag.current
    val cut = s.clipboard?.cut == true && e.path in s.clipboard.paths
    val shape = RoundedCornerShape(10.dp)
    val keyboardMode = LocalFocusCoordinator.current.keyboardFocusVisible
    val bg = when {
        drag.isDropHover(e.path) -> cs.primaryContainer
        selected -> cs.secondaryContainer
        highlighted -> cs.surfaceContainerHighest
        hovered -> cs.onSurface.copy(alpha = 0.06f)
        else -> Color.Transparent
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp).heightIn(min = 48.dp).alpha(if (cut) 0.5f else 1f)
            .clip(shape).background(bg)
            .then(if (focused && keyboardMode) Modifier.border(2.dp, cs.primary.copy(alpha = 0.7f), shape) else Modifier)
            .hoverable(hover).then(modifier).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            e.icon(),
            null,
            Modifier.size(18.dp).then(
                if (handleTracker != null) Modifier.onGloballyPositioned { handleTracker.onIcon(it.boundsInRoot()) } else Modifier,
            ),
            tint = e.tint(),
        )
        Box(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(
                e.name,
                if (handleTracker != null) Modifier.onGloballyPositioned { handleTracker.onName(it.boundsInRoot()) } else Modifier,
                style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                overflow = TextOverflow.Ellipsis, color = if (selected) cs.onSecondaryContainer else cs.onSurface,
            )
        }
        MarkBadges(s, e.path, Modifier.padding(horizontal = 4.dp), dot = 7.dp)
        if (e.isDir) Icon(Icons.Outlined.ChevronRight, null, Modifier.size(16.dp), tint = cs.onSurfaceVariant)
    }
}

/** Small preview/details column shown after the current column when a single file is selected. */
@Composable
private fun MillerPreview(vm: BrowserViewModel, e: FileEntry) {
    val cs = MaterialTheme.colorScheme
    val locale = activeLocale()
    Column(Modifier.width(280.dp).fillMaxHeight().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1.2f).clip(RoundedCornerShape(12.dp)).background(cs.surfaceContainerLow),
            contentAlignment = Alignment.Center,
        ) {
            EntryThumbnail(vm, e, sizePx = 560, iconSize = 64.dp, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        }
        Text(e.name, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis)
        Text("${e.localizedTypeLabel()} • ${formatLocalizedSize(e.size)}", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        Text(stringResource(R.string.file_modified_format, formatDate(e.modified, locale)), style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
    }
}
