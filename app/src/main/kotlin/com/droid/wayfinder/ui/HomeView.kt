// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.view.PointerIcon as AndroidPointerIcon
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FolderShared
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.outlined.Tab
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material.icons.outlined.Web
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.droid.wayfinder.R
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.GooglebookEcosystem
import com.droid.wayfinder.data.HomeCollectionSpec
import com.droid.wayfinder.data.HomeDashboard
import com.droid.wayfinder.data.HomeFolderKind
import com.droid.wayfinder.data.HomeFolderShortcut
import com.droid.wayfinder.data.HomeFolderSummary
import com.droid.wayfinder.data.HomeRecentsCategory
import com.droid.wayfinder.data.HomeStorageQuota
import com.droid.wayfinder.data.PairedPhone
import com.droid.wayfinder.data.PhoneDetector
import com.droid.wayfinder.data.SettingsSection
import com.droid.wayfinder.data.SidebarModule
import com.droid.wayfinder.data.formatSize
import com.droid.wayfinder.data.sanitizeAddressDisplay
import com.droid.wayfinder.ui.theme.LocalIsDarkTheme
import kotlin.math.abs
import kotlinx.coroutines.launch

const val HOME_VIEW_TAG = "home_view"
const val HOME_LIST_TAG = "home_list"
const val HOME_CAROUSEL_TAG = "home_recents_carousel"
const val HOME_SEE_ALL_TAG = "home_see_all"
const val HOME_SCROLL_PREV_TAG = "home_scroll_prev"
const val HOME_SCROLL_NEXT_TAG = "home_scroll_next"
const val HOME_FILES_SECTION_TAG = "home_section_files"

fun homeCategoryChipTag(cat: HomeRecentsCategory): String = "home_cat_${cat.name}"

fun homeCarouselCardTag(path: String): String = "home_recent_card_$path"

fun homeCarouselMoreTag(path: String): String = "home_recent_more_$path"

fun homeFolderCardTag(kind: HomeFolderKind): String = "home_folder_${kind.name}"

fun homePinnedFolderCardTag(path: String): String = "home_pinned_folder_$path"

fun homePinnedFileCardTag(path: String): String = "home_pinned_file_$path"

fun homeCollectionCardTag(id: String): String = "home_collection_$id"

fun homeStorageCardTag(id: String): String = "home_storage_$id"

private sealed interface HomeFolderTile {
  data class Quick(val shortcut: HomeFolderShortcut) : HomeFolderTile

  data class Pinned(val path: String) : HomeFolderTile
}

private data class HomeStorageCardModel(
  val id: String,
  val title: String,
  val subtitle: String?,
  val icon: ImageVector,
  val tint: Color? = null,
  val dropPath: String? = null,
  val quota: HomeStorageQuota? = null,
  val onActivate: (newTab: Boolean) -> Unit,
  val onSecondary: (Offset) -> Unit,
)

/**
 * Desktop-optimized Home overview page (`home://`) inspired by Files by Google:
 * - Reverse-chronological Recents carousel of images, videos, audio, and documents with filter
 *   chips
 * - Folders grid (standard quick folders + sidebar-pinned folders) with live drag-and-drop targets
 * - Conditional Files grid (sidebar-pinned files, shown only when one or more files are pinned)
 * - Collections grid (Starred, Trash, and active color tags)
 * - All storage grid (Internal storage with capacity meter, removable media, Linux, Phone, Work
 *   profiles, Cloud/NAS, Other storage)
 */
@Composable
internal fun HomeView(
  vm: BrowserViewModel,
  s: AppState,
  tab: TabState,
  active: Boolean,
) {
  val snapshot by vm.homeController.snapshot.collectAsStateWithLifecycle()
  val menu = LocalMenu.current
  val focusCoord = LocalFocusCoordinator.current
  val focusManager = LocalFocusManager.current
  val ctx = LocalContext.current
  val locale = activeLocale()
  val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
  val scrollState = rememberScrollState()
  val carouselState = rememberLazyListState()
  val paneFocusRequester = remember { FocusRequester() }
  val scope = rememberCoroutineScope()
  val density = LocalDensity.current
  val keyScrollStepPx = with(density) { 120.dp.toPx() }
  val pageScrollStepPx = with(density) { 420.dp.toPx() }

  val carouselEntries =
    remember(tab.entries, tab.homeCategory, s.showHidden) {
      HomeDashboard.selectCarouselEntries(
        entries = tab.entries,
        category = tab.homeCategory,
        showHidden = s.showHidden,
      )
    }

  LaunchedEffect(tab.homeCategory) {
    if (carouselState.firstVisibleItemIndex > 0 || carouselState.firstVisibleItemScrollOffset > 0) {
      carouselState.scrollToItem(0)
    }
  }

  DisposableEffect(active, paneFocusRequester) {
    if (active) {
      focusCoord.activeFileListRequester = paneFocusRequester
    }
    onDispose {
      if (focusCoord.activeFileListRequester === paneFocusRequester) {
        focusCoord.activeFileListRequester = null
      }
    }
  }

  LaunchedEffect(active, tab.id, tab.path) {
    if (
      active &&
        !focusCoord.nonListZoneFocused &&
        s.dialog == null &&
        !s.addressEditing &&
        !s.paletteOpen &&
        !s.textFocus &&
        !s.onboarding.isActive
    ) {
      withFrameNanos {}
      runCatching { paneFocusRequester.requestFocus() }
    }
  }

  var touchSelectionActive by remember(tab.id, tab.path) { mutableStateOf(false) }
  LaunchedEffect(tab.selection.isEmpty()) {
    if (tab.selection.isEmpty()) touchSelectionActive = false
  }

  val folderTiles =
    remember(snapshot.quickFolders, snapshot.pinnedFolders) {
      buildList(snapshot.quickFolders.size + snapshot.pinnedFolders.size) {
        snapshot.quickFolders.forEach { add(HomeFolderTile.Quick(it)) }
        snapshot.pinnedFolders.forEach { add(HomeFolderTile.Pinned(it)) }
      }
    }
  val safeFolderLabel =
    if (s.picker == null && s.showSafeFolderInSidebar) {
      s.localizedVirtualLabels[HomeDashboard.SAFE_FOLDER_ROOT]?.takeIf { it.isNotBlank() }
    } else {
      null
    }
  val collections =
    remember(s.marks, snapshot.trashItemCount, s.sidebarVisibility.colorTags, safeFolderLabel) {
      HomeDashboard.buildCollections(
        marks = s.marks,
        trashCount = snapshot.trashItemCount,
        showColorTags = s.sidebarVisibility.colorTags,
        safeFolderLabel = safeFolderLabel,
      )
    }
  val storageCards =
    rememberHomeStorageCards(vm = vm, s = s, tabId = tab.id, snapshot = snapshot, menu = menu)

  var rootOrigin by remember { mutableStateOf(Offset.Zero) }

  BoxWithConstraints(
    modifier =
      Modifier.fillMaxSize()
        .testTag(HOME_VIEW_TAG)
        .focusRequester(paneFocusRequester)
        .focusProperties { canFocus = true }
        .onKeyEvent { ev ->
          if (
            ev.type != KeyEventType.KeyDown ||
              ev.isCtrlPressed ||
              ev.isMetaPressed ||
              ev.isAltPressed
          ) {
            return@onKeyEvent false
          }
          when (ev.key) {
            Key.DirectionDown -> {
              if (focusManager.moveFocus(FocusDirection.Down)) {
                true
              } else if (scrollState.value < scrollState.maxValue) {
                scope.launch { scrollState.animateScrollBy(keyScrollStepPx) }
                true
              } else {
                false
              }
            }
            Key.DirectionUp -> {
              if (focusManager.moveFocus(FocusDirection.Up)) {
                true
              } else if (scrollState.value > 0) {
                scope.launch { scrollState.animateScrollBy(-keyScrollStepPx) }
                true
              } else {
                false
              }
            }
            Key.PageDown -> {
              scope.launch { scrollState.animateScrollBy(pageScrollStepPx) }
              true
            }
            Key.PageUp -> {
              scope.launch { scrollState.animateScrollBy(-pageScrollStepPx) }
              true
            }
            Key.MoveHome -> {
              scope.launch { scrollState.animateScrollTo(0) }
              true
            }
            Key.MoveEnd -> {
              scope.launch { scrollState.animateScrollTo(scrollState.maxValue) }
              true
            }
            Key.Escape -> {
              if (vm.state.value.tabById(tab.id)?.selection?.isNotEmpty() == true) {
                vm.clearSelection()
                true
              } else {
                false
              }
            }
            Key.Delete -> {
              if (vm.state.value.tabById(tab.id)?.selection?.isNotEmpty() == true) {
                vm.requestDelete(permanent = ev.isShiftPressed)
                true
              } else {
                false
              }
            }
            Key.Spacebar -> {
              if (vm.state.value.tabById(tab.id)?.selection?.isNotEmpty() == true) {
                vm.toggleQuickLook()
                true
              } else {
                false
              }
            }
            Key.Menu -> {
              val st = vm.state.value
              val t = st.tabById(tab.id) ?: st.active
              val selEntry = t.selectedEntries(st.showHidden).firstOrNull()
              menu.show(
                rootOrigin + with(density) { Offset(24.dp.toPx(), 24.dp.toPx()) },
                selEntry?.let { fileMenu(vm, st, it) } ?: backgroundMenu(vm, st),
              )
              true
            }
            else -> false
          }
        }
        .focusable()
        .onGloballyPositionedSafe { rootOrigin = it }
        .pointerInput(tab.id) {
          awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = true)
            val ev = currentEvent
            if (ev.buttons.isSecondaryPressed) {
              down.consume()
              menu.show(rootOrigin + down.position, backgroundMenu(vm, vm.state.value))
              waitForUpOrCancellation()?.consume()
              return@awaitEachGesture
            }
            val up = waitForUpOrCancellation()
            if (up != null && (vm.state.value.tabById(tab.id)?.selection?.isNotEmpty() == true)) {
              vm.clearSelection()
              runCatching { paneFocusRequester.requestFocus() }
            }
          }
        },
  ) {
    val availWidth = maxWidth
    val horizontalPad =
      when {
        availWidth >= 960.dp -> 28.dp
        availWidth >= 600.dp -> 20.dp
        else -> 14.dp
      }
    val contentWidth = (availWidth - horizontalPad * 2).coerceAtMost(1140.dp)
    val tileColumns =
      when {
        contentWidth >= 960.dp -> 3
        contentWidth >= 320.dp -> 2
        else -> 1
      }
    val storageColumns =
      when {
        contentWidth >= 920.dp -> 3
        contentWidth >= 520.dp -> 2
        else -> 1
      }

    Column(
      modifier =
        Modifier.fillMaxSize()
          .verticalScroll(scrollState)
          .testTag(HOME_LIST_TAG)
          .padding(
            start = horizontalPad,
            end = horizontalPad + 10.dp,
            top = 18.dp,
            bottom = 28.dp,
          ),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
      // 1. Recents section (header + filter chips + horizontal preview carousel)
      Column(
        modifier = Modifier.widthIn(max = 1140.dp).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        HomeRecentsHeader(
          vm = vm,
          tab = tab,
          hasItems = carouselEntries.isNotEmpty(),
          carouselState = carouselState,
        )
        HomeRecentsCategoryChips(
          selectedCategory = tab.homeCategory,
          onSelectCategory = { cat -> vm.setHomeRecentsCategory(cat, tab.id) },
        )
        if (carouselEntries.isEmpty()) {
          if (!tab.loading) {
            HomeRecentsEmptyCard()
          } else {
            Box(
              modifier = Modifier.fillMaxWidth().height(148.dp),
              contentAlignment = Alignment.Center,
            ) {
              CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.5.dp)
            }
          }
        } else {
          val wheelStepPx = with(density) { 84.dp.toPx() }
          LazyRow(
            state = carouselState,
            modifier =
              Modifier.fillMaxWidth().testTag(HOME_CAROUSEL_TAG).pointerInput(
                carouselState,
                wheelStepPx,
                isRtl,
              ) {
                awaitPointerEventScope {
                  while (true) {
                    val ev = awaitPointerEvent(PointerEventPass.Main)
                    if (ev.type == PointerEventType.Scroll && ev.changes.none { it.isConsumed }) {
                      val delta = ev.changes.firstOrNull()?.scrollDelta ?: Offset.Zero
                      val horizontalDelta =
                        when {
                          ev.keyboardModifiers.isShiftPressed && delta.y != 0f ->
                            delta.y * wheelStepPx
                          abs(delta.x) > abs(delta.y) && delta.x != 0f ->
                            (if (isRtl) -delta.x else delta.x) * wheelStepPx
                          else -> 0f
                        }
                      if (horizontalDelta != 0f) {
                        val consumed = carouselState.dispatchRawDelta(horizontalDelta)
                        if (consumed != 0f) {
                          ev.changes.forEach { it.consume() }
                        }
                      }
                    }
                  }
                }
              },
            horizontalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            items(carouselEntries, key = { it.path }) { entry ->
              RecentCarouselCard(
                vm = vm,
                s = s,
                tab = tab,
                entry = entry,
                locale = locale,
                touchSelectionActive = touchSelectionActive,
                onTouchSelectionChange = { touchSelectionActive = it },
              )
            }
          }
        }
      }

      // 2. Folders section (standard Quick Folders + sidebar-pinned folders)
      if (folderTiles.isNotEmpty()) {
        Column(
          modifier = Modifier.widthIn(max = 1140.dp).fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          HomeSectionHeading(stringResource(R.string.home_section_folders))
          ResponsiveCardGrid(
            items = folderTiles,
            columns = tileColumns,
          ) { tile ->
            when (tile) {
              is HomeFolderTile.Quick -> {
                val shortcut = tile.shortcut
                val norm = FsPath.normalize(shortcut.path)
                val summary = snapshot.folderSummaries[norm]
                val subtitle =
                  folderSummarySubtitle(
                    summary = summary,
                    exists = shortcut.exists,
                    snapshotLoaded = snapshot.loaded,
                  )
                HomeShortcutCard(
                  title = shortcut.kind.localizedLabel(),
                  subtitle = subtitle,
                  icon = shortcut.kind.icon(),
                  iconTint = shortcut.kind.iconTint(LocalIsDarkTheme.current),
                  dropPath = shortcut.path.takeIf { shortcut.exists },
                  tag = homeFolderCardTag(shortcut.kind),
                  onActivate = { newTab ->
                    vm.openHomeFolderShortcut(
                      shortcut = shortcut,
                      newTab = newTab,
                      activateNewTab = false,
                      tabId = tab.id,
                    )
                  },
                  onSecondary = { pos ->
                    val st = vm.state.value
                    val entries =
                      if (shortcut.exists) {
                        homeSidebarMenu(
                          vm = vm,
                          s = st,
                          path = shortcut.path,
                          pinned = shortcut.path in st.pins,
                          showPinnedSidebarActions = false,
                        )
                      } else {
                        listOf(
                          MenuEntry.Item(vm.str(R.string.action_open), Icons.Outlined.FolderOpen) {
                            vm.openHomeFolderShortcut(shortcut, newTab = false, tabId = tab.id)
                          },
                          MenuEntry.Item(
                            vm.str(R.string.action_open_in_new_tab),
                            Icons.Outlined.Tab,
                          ) {
                            vm.openHomeFolderShortcut(
                              shortcut,
                              newTab = true,
                              activateNewTab = true,
                              tabId = tab.id,
                            )
                          },
                        )
                      }
                    menu.show(pos, entries)
                  },
                )
              }
              is HomeFolderTile.Pinned -> {
                val path = tile.path
                val norm = FsPath.normalize(path)
                val summary = snapshot.folderSummaries[norm]
                val subtitle =
                  when {
                    summary != null -> formatSummary(summary)
                    else -> FsPath.parent(path)?.let { s.displayPath(it, " / ") }
                  }
                HomeShortcutCard(
                  title = s.titleOf(path),
                  subtitle = subtitle,
                  icon = pinIcon(path, isKnownFile = false),
                  iconTint = FileKind.Folder.tint(),
                  dropPath = path,
                  tag = homePinnedFolderCardTag(norm),
                  onActivate = { newTab -> vm.openPinned(path, newTab = newTab, tabId = tab.id) },
                  onSecondary = { pos ->
                    menu.show(
                      pos,
                      homeSidebarMenu(
                        vm = vm,
                        s = vm.state.value,
                        path = path,
                        pinned = true,
                        showPinnedSidebarActions = false,
                        isKnownFile = false,
                      ),
                    )
                  },
                )
              }
            }
          }
        }
      }

      // 3. Files section (sidebar-pinned files; hidden when no files are pinned)
      if (snapshot.pinnedFiles.isNotEmpty()) {
        Column(
          modifier = Modifier.widthIn(max = 1140.dp).fillMaxWidth().testTag(HOME_FILES_SECTION_TAG),
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          HomeSectionHeading(stringResource(R.string.home_section_files))
          ResponsiveCardGrid(
            items = snapshot.pinnedFiles,
            columns = tileColumns,
          ) { path ->
            val norm = FsPath.normalize(path)
            val parentText = FsPath.parent(path)?.let { s.displayPath(it, " / ") }
            val sizeBytes = snapshot.pinnedFileSizes[norm]
            val subtitle =
              when {
                !parentText.isNullOrBlank() && sizeBytes != null && sizeBytes > 0L ->
                  "$parentText · ${formatSize(sizeBytes)}"
                !parentText.isNullOrBlank() -> parentText
                sizeBytes != null && sizeBytes > 0L -> formatSize(sizeBytes)
                else -> null
              }
            HomeShortcutCard(
              title = s.titleOf(path),
              subtitle = subtitle,
              icon = pinIcon(path, isKnownFile = true),
              iconTint = FileKind.fromName(FsPath.name(path)).tint(),
              dropPath = null,
              tag = homePinnedFileCardTag(norm),
              onActivate = { newTab -> vm.openPinned(path, newTab = newTab, tabId = tab.id) },
              onSecondary = { pos ->
                menu.show(
                  pos,
                  homeSidebarMenu(
                    vm = vm,
                    s = vm.state.value,
                    path = path,
                    pinned = true,
                    showPinnedSidebarActions = false,
                    isKnownFile = true,
                  ),
                )
              },
            )
          }
        }
      }

      // 4. Collections section (Starred, Trash, and active color tags)
      if (collections.isNotEmpty()) {
        Column(
          modifier = Modifier.widthIn(max = 1140.dp).fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          HomeSectionHeading(stringResource(R.string.home_section_collections))
          ResponsiveCardGrid(
            items = collections,
            columns = tileColumns,
          ) { spec ->
            HomeCollectionCard(
              vm = vm,
              tabId = tab.id,
              spec = spec,
              menu = menu,
            )
          }
        }
      }

      // 5. All storage section
      if (storageCards.isNotEmpty()) {
        Column(
          modifier = Modifier.widthIn(max = 1140.dp).fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          HomeSectionHeading(stringResource(R.string.home_section_storage))
          ResponsiveCardGrid(
            items = storageCards,
            columns = storageColumns,
          ) { card ->
            HomeStorageCard(card = card, ctx = ctx)
          }
        }
      }
    }

    VerticalScrollbar(
      state = scrollState,
      modifier =
        Modifier.align(Alignment.CenterEnd)
          .fillMaxHeight()
          .padding(vertical = 6.dp, horizontal = 2.dp),
      tag = "home",
    )
  }
}

@Composable
private fun HomeSectionHeading(title: String) {
  Text(
    text = title,
    modifier = Modifier.semantics { heading() },
    style = MaterialTheme.typography.titleMedium,
    fontWeight = FontWeight.SemiBold,
    color = MaterialTheme.colorScheme.onSurface,
    maxLines = 1,
    overflow = TextOverflow.Ellipsis,
  )
}

@Composable
private fun HomeRecentsHeader(
  vm: BrowserViewModel,
  tab: TabState,
  hasItems: Boolean,
  carouselState: androidx.compose.foundation.lazy.LazyListState,
) {
  val cs = MaterialTheme.colorScheme
  val ctx = LocalContext.current
  val scope = rememberCoroutineScope()
  val density = LocalDensity.current
  val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
  val scrollJumpPx = with(density) { (196.dp * 3 + 36.dp).toPx() }
  val showArrows = hasItems && (carouselState.canScrollBackward || carouselState.canScrollForward)
  val handIcon =
    remember(ctx) {
      PointerIcon(AndroidPointerIcon.getSystemIcon(ctx, AndroidPointerIcon.TYPE_HAND))
    }

  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Text(
      text = stringResource(R.string.nav_recents),
      modifier = Modifier.semantics { heading() },
      style = MaterialTheme.typography.titleMedium,
      fontWeight = FontWeight.SemiBold,
      color = cs.onSurface,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
    if (tab.loading && hasItems) {
      CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
    }
    Spacer(Modifier.weight(1f))
    if (showArrows) {
      CarouselScrollButton(
        icon = Icons.AutoMirrored.Outlined.KeyboardArrowLeft,
        tooltip =
          stringResource(if (isRtl) R.string.home_scroll_next else R.string.home_scroll_previous),
        enabled = carouselState.canScrollBackward,
        tag = HOME_SCROLL_PREV_TAG,
        handIcon = handIcon,
        onClick = { scope.launch { carouselState.animateScrollBy(-scrollJumpPx) } },
      )
      CarouselScrollButton(
        icon = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
        tooltip =
          stringResource(if (isRtl) R.string.home_scroll_previous else R.string.home_scroll_next),
        enabled = carouselState.canScrollForward,
        tag = HOME_SCROLL_NEXT_TAG,
        handIcon = handIcon,
        onClick = { scope.launch { carouselState.animateScrollBy(scrollJumpPx) } },
      )
    }

    val seeAllLabel = stringResource(R.string.home_see_all)
    val seeAllInteraction = remember { MutableInteractionSource() }
    val seeAllHovered by seeAllInteraction.collectIsHoveredAsState()
    val seeAllShape = RoundedCornerShape(12.dp)
    Box(
      modifier =
        Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
          .clip(seeAllShape)
          .background(
            if (seeAllHovered) cs.secondaryContainer.copy(alpha = 0.55f) else Color.Transparent,
          )
          .hoverable(seeAllInteraction)
          .pointerHoverIcon(handIcon)
          .testTag(HOME_SEE_ALL_TAG)
          .mouseGestures(
            key = tab.id,
            role = Role.Button,
            onClickLabel = seeAllLabel,
            onClick = { ctrl, _, _ -> vm.openHomeSeeAll(tab.id, newTab = ctrl) },
            onMiddle = { vm.openHomeSeeAll(tab.id, newTab = true) },
          )
          .keyboardFocusableItem(
            shape = seeAllShape,
            onActivate = { ctrl, _ -> vm.openHomeSeeAll(tab.id, newTab = ctrl) },
          )
          .padding(horizontal = 14.dp),
      contentAlignment = Alignment.Center,
    ) {
      Text(
        text = seeAllLabel,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = cs.primary,
        maxLines = 1,
      )
    }
  }
}

@Composable
private fun CarouselScrollButton(
  icon: ImageVector,
  tooltip: String,
  enabled: Boolean,
  tag: String,
  handIcon: PointerIcon,
  onClick: () -> Unit,
) {
  val cs = MaterialTheme.colorScheme
  val interaction = remember { MutableInteractionSource() }
  val hovered by interaction.collectIsHoveredAsState()
  ActionTooltip(text = tooltip, enabled = enabled) {
    Box(
      modifier =
        Modifier.size(48.dp)
          .clip(CircleShape)
          .hoverable(interaction)
          .then(if (enabled) Modifier.pointerHoverIcon(handIcon) else Modifier)
          .testTag(tag)
          .semantics { if (!enabled) disabled() }
          .mouseGestures(
            key = tag to enabled,
            role = Role.Button,
            contentDescription = tooltip,
            onClick = { _, _, _ -> if (enabled) onClick() },
          )
          .keyboardFocusableItem(
            shape = CircleShape,
            canFocus = enabled,
            onActivate = { _, _ -> if (enabled) onClick() },
          ),
      contentAlignment = Alignment.Center,
    ) {
      Surface(
        modifier = Modifier.size(34.dp),
        shape = CircleShape,
        color =
          when {
            !enabled -> cs.surfaceContainerLow.copy(alpha = 0.5f)
            hovered -> cs.secondaryContainer
            else -> cs.surfaceContainerHigh
          },
      ) {
        Box(contentAlignment = Alignment.Center) {
          Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = if (enabled) cs.onSurface else cs.onSurfaceVariant.copy(alpha = 0.38f),
          )
        }
      }
    }
  }
}

@Composable
private fun HomeRecentsCategoryChips(
  selectedCategory: HomeRecentsCategory,
  onSelectCategory: (HomeRecentsCategory) -> Unit,
) {
  val ctx = LocalContext.current
  val handIcon =
    remember(ctx) {
      PointerIcon(AndroidPointerIcon.getSystemIcon(ctx, AndroidPointerIcon.TYPE_HAND))
    }
  Row(
    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    HomeRecentsCategory.entries.forEach { cat ->
      val selected = cat == selectedCategory
      val chipShape = RoundedCornerShape(10.dp)
      FilterChip(
        selected = selected,
        onClick = { onSelectCategory(cat) },
        elevation = null,
        shape = chipShape,
        modifier =
          Modifier.heightIn(min = 48.dp)
            .testTag(homeCategoryChipTag(cat))
            .focusRing(chipShape)
            .pointerHoverIcon(handIcon),
        leadingIcon = {
          val chipIcon = if (selected) Icons.Filled.Check else cat.chipIcon()
          if (chipIcon != null) {
            Icon(chipIcon, contentDescription = null, modifier = Modifier.size(16.dp))
          }
        },
        label = {
          Text(
            text = cat.localizedLabel(),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
          )
        },
      )
    }
  }
}

private fun HomeRecentsCategory.chipIcon(): ImageVector? =
  when (this) {
    HomeRecentsCategory.All -> null
    HomeRecentsCategory.Images -> Icons.Outlined.Image
    HomeRecentsCategory.Videos -> Icons.Outlined.VideoFile
    HomeRecentsCategory.Audio -> Icons.Outlined.AudioFile
    HomeRecentsCategory.Documents -> Icons.Outlined.Description
  }

@Composable
private fun HomeRecentsEmptyCard() {
  val cs = MaterialTheme.colorScheme
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(16.dp),
    color = cs.surfaceContainerLow,
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 22.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      Surface(
        modifier = Modifier.size(44.dp),
        shape = RoundedCornerShape(12.dp),
        color = cs.secondaryContainer.copy(alpha = 0.65f),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Icon(
            imageVector = Icons.Outlined.History,
            contentDescription = null,
            modifier = Modifier.size(22.dp),
            tint = cs.onSecondaryContainer,
          )
        }
      }
      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = stringResource(R.string.empty_recents_title),
          style = MaterialTheme.typography.titleSmall,
          fontWeight = FontWeight.SemiBold,
          color = cs.onSurface,
        )
        Text(
          text = stringResource(R.string.home_recents_empty_body),
          style = MaterialTheme.typography.bodySmall,
          color = cs.onSurfaceVariant,
        )
      }
    }
  }
}

@Composable
private fun RecentCarouselCard(
  vm: BrowserViewModel,
  s: AppState,
  tab: TabState,
  entry: FileEntry,
  locale: java.util.Locale,
  touchSelectionActive: Boolean,
  onTouchSelectionChange: (Boolean) -> Unit,
) {
  val cs = MaterialTheme.colorScheme
  val ctx = LocalContext.current
  val fm = LocalFocusManager.current
  val menu = LocalMenu.current
  val touchLongPressSelectsOnly = LocalTouchLongPressSelectsOnly.current
  val selected = entry.path in tab.selection
  val interaction = remember { MutableInteractionSource() }
  val hovered by interaction.collectIsHoveredAsState()
  val cardRequester = remember { FocusRequester() }
  val shape = RoundedCornerShape(18.dp)
  val handIcon =
    remember(ctx) {
      PointerIcon(AndroidPointerIcon.getSystemIcon(ctx, AndroidPointerIcon.TYPE_HAND))
    }

  val thumbPx = with(LocalDensity.current) { 216.dp.roundToPx() }
  val thumbFile = if (vm.canThumbnail(entry)) rememberThumbnailFile(vm, entry) else null
  var bitmapLoaded by remember(entry.path, entry.modified, thumbFile) { mutableStateOf(false) }

  val safeEntryName =
    remember(entry.name) {
      sanitizeAddressDisplay(entry.name).ifEmpty { "?" }
    }
  val parentName =
    remember(entry.path, s.roots, s.mounts, s.localizedVirtualLabels) {
      FsPath.parent(entry.path)?.let { sanitizeAddressDisplay(s.titleOf(it)) }.orEmpty()
    }
  val formattedDate =
    remember(entry.modified, locale) {
      formatDate(entry.modified, locale)
    }
  val subtitle =
    remember(parentName, formattedDate) {
      when {
        parentName.isNotBlank() && formattedDate.isNotBlank() -> "$parentName · $formattedDate"
        parentName.isNotBlank() -> parentName
        else -> formattedDate
      }
    }
  val extBadge =
    remember(safeEntryName, entry.kind) {
      safeEntryName.substringAfterLast('.', "").uppercase(java.util.Locale.ROOT).takeIf {
        it.length in 2..5 && entry.kind != FileKind.Image
      }
    }

  val bgColor =
    when {
      selected -> cs.secondaryContainer
      hovered -> cs.surfaceContainerHighest
      else -> cs.surfaceContainerHigh
    }
  val borderColor =
    when {
      selected -> cs.primary
      hovered -> cs.outline.copy(alpha = 0.7f)
      else -> cs.outlineVariant.copy(alpha = 0.55f)
    }

  Box(
    modifier =
      Modifier.size(width = 196.dp, height = 168.dp)
        .clip(shape)
        .background(bgColor)
        .border(if (selected) 2.dp else 1.dp, borderColor, shape)
        .hoverable(interaction)
        .pointerHoverIcon(handIcon)
        .testTag(homeCarouselCardTag(entry.path))
        .dragSource(
          key = entry.path,
          paths = {
            val st = vm.state.value
            val t = st.tabById(tab.id) ?: st.active
            val visibleSel = t.selectedEntries(st.showHidden).map { it.path }
            if (entry.path in visibleSel) visibleSel else listOf(entry.path)
          },
          onStart = { vm.setSelectionIfNotSelected(entry.path) },
          safMounts = { vm.currentSafMounts() },
        )
        .mouseGestures(
          key = entry.path to touchLongPressSelectsOnly,
          role = Role.Button,
          selected = selected,
          onClickLabel = safeEntryName,
          onClick = { ctrl, shift, touch ->
            if (touch) {
              val st = vm.state.value
              val t = st.tabById(tab.id) ?: st.active
              if (touchSelectionActive && t.selectedEntries(st.showHidden).isNotEmpty()) {
                vm.click(entry.path, ctrl = true, shift = false)
              } else {
                onTouchSelectionChange(false)
                vm.open(entry)
              }
            } else {
              onTouchSelectionChange(false)
              vm.click(entry.path, ctrl, shift)
              runCatching { cardRequester.requestFocus() }
            }
          },
          onDoubleClick = {
            onTouchSelectionChange(false)
            vm.open(entry)
          },
          onMiddle = { vm.open(entry, newTab = true) },
          onSecondary = { pos ->
            onTouchSelectionChange(false)
            vm.setSelectionIfNotSelected(entry.path)
            menu.show(pos, fileMenu(vm, vm.state.value, entry))
          },
          onLongPress =
            if (touchLongPressSelectsOnly) {
              { _ ->
                onTouchSelectionChange(true)
                vm.click(entry.path, ctrl = true, shift = false)
              }
            } else {
              { pos ->
                vm.setSelectionIfNotSelected(entry.path)
                menu.show(pos, fileMenu(vm, vm.state.value, entry))
              }
            },
        )
        .keyboardFocusableItem(
          shape = shape,
          allowSpacebar = false,
          focusRequester = cardRequester,
          onKeyDown = { ev ->
            val ctrl = ev.isCtrlPressed || ev.isMetaPressed
            when {
              ev.key == Key.Spacebar && !ctrl && !ev.isAltPressed -> {
                vm.setSelectionIfNotSelected(entry.path)
                vm.toggleQuickLook()
                true
              }
              ev.key == Key.Delete && !ctrl && !ev.isAltPressed -> {
                vm.setSelectionIfNotSelected(entry.path)
                vm.requestDelete(permanent = ev.isShiftPressed)
                true
              }
              ev.key == Key.DirectionLeft && !ctrl && !ev.isAltPressed -> {
                fm.moveFocus(FocusDirection.Left)
              }
              ev.key == Key.DirectionRight && !ctrl && !ev.isAltPressed -> {
                fm.moveFocus(FocusDirection.Right)
              }
              else -> false
            }
          },
          onActivate = { ctrl, _ -> vm.open(entry, newTab = ctrl) },
          onContextMenu = { pos ->
            vm.setSelectionIfNotSelected(entry.path)
            menu.show(pos, fileMenu(vm, vm.state.value, entry))
          },
        ),
  ) {
    if (!bitmapLoaded) {
      Box(
        modifier = Modifier.fillMaxWidth().height(112.dp),
        contentAlignment = Alignment.Center,
      ) {
        Icon(
          imageVector = entry.icon(),
          contentDescription = null,
          modifier = Modifier.size(44.dp),
          tint = entry.tint(),
        )
      }
    }
    if (thumbFile != null) {
      AsyncImage(
        model =
          remember(thumbFile, entry.modified, thumbPx) {
            ImageRequest.Builder(ctx).data(thumbFile).size(thumbPx).build()
          },
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
        onSuccess = { bitmapLoaded = true },
        onError = { bitmapLoaded = false },
      )
    }

    if (bitmapLoaded) {
      Box(
        modifier =
          Modifier.fillMaxSize()
            .background(
              Brush.verticalGradient(
                0.0f to Color(0x33000000),
                0.35f to Color.Transparent,
                0.62f to Color(0x660B0E14),
                1.0f to Color(0xDD0B0E14),
              ),
            ),
      )
    }

    // Top-left badges (Video indicator / extension pill / star & color tags)
    Row(
      modifier =
        Modifier.align(Alignment.TopStart).padding(start = 10.dp, top = 10.dp, end = 52.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      if (entry.kind == FileKind.Video) {
        Surface(
          shape = RoundedCornerShape(8.dp),
          color = Color(0xAA10131A),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Icon(
              imageVector = Icons.Filled.PlayArrow,
              contentDescription = null,
              modifier = Modifier.size(14.dp),
              tint = Color.White,
            )
          }
        }
      } else if (!bitmapLoaded && extBadge != null) {
        Surface(
          shape = RoundedCornerShape(6.dp),
          color = cs.surfaceContainerLowest.copy(alpha = 0.85f),
        ) {
          Text(
            text = extBadge,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = cs.onSurfaceVariant,
          )
        }
      }
      MarkBadges(s = s, path = entry.path)
    }

    // Top-right 48dp More options button (matches Files by Google's circular kebab trigger)
    val moreLabel = stringResource(R.string.tooltip_more_options)
    val moreDensity = LocalDensity.current
    val moreMenuOffset = with(moreDensity) { Offset(24.dp.toPx(), 40.dp.toPx()) }
    var moreCoordsOrigin by remember { mutableStateOf(Offset.Zero) }
    ActionTooltip(
      text = moreLabel,
      modifier = Modifier.align(Alignment.TopEnd),
    ) {
      Box(
        modifier =
          Modifier.size(48.dp)
            .testTag(homeCarouselMoreTag(entry.path))
            .mouseGestures(
              key = "more_${entry.path}",
              role = Role.Button,
              contentDescription = moreLabel,
              onClick = { _, _, _ ->
                vm.setSelectionIfNotSelected(entry.path)
                menu.show(moreCoordsOrigin + moreMenuOffset, fileMenu(vm, vm.state.value, entry))
              },
            )
            .onGloballyPositionedSafe { pos -> moreCoordsOrigin = pos },
        contentAlignment = Alignment.Center,
      ) {
        Surface(
          modifier = Modifier.size(30.dp),
          shape = CircleShape,
          color =
            if (bitmapLoaded) Color(0x991A1D24) else cs.surfaceContainerLowest.copy(alpha = 0.88f),
        ) {
          Box(contentAlignment = Alignment.Center) {
            Icon(
              imageVector = Icons.Outlined.MoreVert,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
              tint = if (bitmapLoaded) Color.White else cs.onSurfaceVariant,
            )
          }
        }
      }
    }

    // Bottom caption (filename + parent folder · date)
    Column(
      modifier =
        Modifier.align(Alignment.BottomStart)
          .fillMaxWidth()
          .padding(horizontal = 12.dp, vertical = 10.dp),
      verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
      Text(
        text = safeEntryName,
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.SemiBold,
        color =
          when {
            bitmapLoaded -> Color.White
            selected -> cs.onSecondaryContainer
            else -> cs.onSurface
          },
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      if (subtitle.isNotBlank()) {
        Text(
          text = subtitle,
          style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
          color =
            when {
              bitmapLoaded -> Color.White.copy(alpha = 0.82f)
              selected -> cs.onSecondaryContainer.copy(alpha = 0.8f)
              else -> cs.onSurfaceVariant
            },
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

private fun Modifier.onGloballyPositionedSafe(onOrigin: (Offset) -> Unit): Modifier =
  this.onGloballyPositioned { coords ->
    if (coords.isAttached) {
      onOrigin(coords.positionInRoot())
    }
  }

@Composable
private fun <T> ResponsiveCardGrid(
  items: List<T>,
  columns: Int,
  itemContent: @Composable (T) -> Unit,
) {
  val safeCols = columns.coerceAtLeast(1)
  Column(
    modifier = Modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    items.chunked(safeCols).forEach { rowItems ->
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        rowItems.forEach { item ->
          Box(Modifier.weight(1f)) {
            itemContent(item)
          }
        }
        val emptySlots = safeCols - rowItems.size
        repeat(emptySlots) {
          Spacer(Modifier.weight(1f))
        }
      }
    }
  }
}

@Composable
private fun HomeShortcutCard(
  title: String,
  subtitle: String?,
  icon: ImageVector,
  iconTint: Color?,
  dropPath: String?,
  tag: String,
  leadingDotColor: Color? = null,
  onActivate: (newTab: Boolean) -> Unit,
  onSecondary: (Offset) -> Unit,
) {
  val cs = MaterialTheme.colorScheme
  val ctx = LocalContext.current
  val drag = LocalDrag.current
  val isDropHovered = drag.isDropHover(dropPath)
  val interaction = remember { MutableInteractionSource() }
  val hovered by interaction.collectIsHoveredAsState()
  val shape = RoundedCornerShape(16.dp)
  val handIcon =
    remember(ctx) {
      PointerIcon(AndroidPointerIcon.getSystemIcon(ctx, AndroidPointerIcon.TYPE_HAND))
    }

  val safeTitle = remember(title) { sanitizeAddressDisplay(title).ifEmpty { "?" } }
  val safeSubtitle = remember(subtitle) { subtitle?.let(::sanitizeAddressDisplay) }
  val cardColor =
    when {
      isDropHovered -> cs.secondaryContainer
      hovered -> cs.surfaceContainerHigh
      else -> cs.surfaceContainerLow
    }
  val borderColor =
    when {
      isDropHovered -> cs.primary
      hovered -> cs.outlineVariant
      else -> cs.outlineVariant.copy(alpha = 0.45f)
    }

  Row(
    modifier =
      Modifier.fillMaxWidth()
        .heightIn(min = 66.dp)
        .clip(shape)
        .background(cardColor)
        .border(if (isDropHovered) 2.dp else 1.dp, borderColor, shape)
        .dropTarget(dropPath)
        .hoverable(interaction)
        .pointerHoverIcon(handIcon)
        .testTag(tag)
        .semantics(mergeDescendants = true) {}
        .mouseGestures(
          key = tag to dropPath,
          role = Role.Button,
          onClickLabel = safeTitle,
          onClick = { ctrl, _, _ -> onActivate(ctrl) },
          onMiddle = { onActivate(true) },
          onSecondary = onSecondary,
          onLongPress = onSecondary,
        )
        .keyboardFocusableItem(
          shape = shape,
          onActivate = { ctrl, _ -> onActivate(ctrl) },
          onContextMenu = onSecondary,
        )
        .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    Surface(
      modifier = Modifier.size(40.dp),
      shape = RoundedCornerShape(12.dp),
      color = (leadingDotColor ?: iconTint ?: cs.primary).copy(alpha = 0.14f),
    ) {
      Box(contentAlignment = Alignment.Center) {
        if (leadingDotColor != null) {
          Icon(
            imageVector = Icons.Filled.Circle,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = leadingDotColor,
          )
        } else {
          Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(22.dp),
            tint = iconTint ?: cs.primary,
          )
        }
      }
    }
    Column(
      modifier = Modifier.weight(1f),
      verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
      Text(
        text = safeTitle,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Medium,
        color = cs.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      if (!safeSubtitle.isNullOrBlank()) {
        Text(
          text = safeSubtitle,
          style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
          color = cs.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

@Composable
private fun HomeCollectionCard(
  vm: BrowserViewModel,
  tabId: Long,
  spec: HomeCollectionSpec,
  menu: MenuController,
) {
  when (spec) {
    is HomeCollectionSpec.Starred -> {
      HomeShortcutCard(
        title = stringResource(R.string.nav_starred),
        subtitle = icuStringResource(R.string.item_count_plural, spec.count),
        icon = if (spec.count > 0) Icons.Filled.Star else Icons.Outlined.StarOutline,
        iconTint = if (spec.count > 0) StarColor else MaterialTheme.colorScheme.primary,
        dropPath = FsPath.STARRED_ROOT,
        tag = homeCollectionCardTag("starred"),
        onActivate = { newTab ->
          if (newTab) {
            vm.newTab(FsPath.STARRED_ROOT, activate = false)
          } else {
            vm.navigate(FsPath.STARRED_ROOT, id = tabId)
          }
        },
        onSecondary = { pos ->
          menu.show(
            pos,
            homeSidebarMenu(
              vm,
              vm.state.value,
              FsPath.STARRED_ROOT,
              pinned = false,
              showPinnedSidebarActions = false,
            ),
          )
        },
      )
    }
    is HomeCollectionSpec.SafeFolder -> {
      HomeShortcutCard(
        title = spec.label,
        subtitle = null,
        icon = Icons.Outlined.Lock,
        iconTint = MaterialTheme.colorScheme.primary,
        dropPath = spec.path.takeIf { FsPath.isVirtual(it) },
        tag = homeCollectionCardTag("safe_folder"),
        onActivate = { newTab ->
          if (newTab) {
            vm.newTab(spec.path, activate = false)
          } else {
            vm.navigate(spec.path, id = tabId)
          }
        },
        onSecondary = { pos ->
          menu.show(
            pos,
            listOf(
              MenuEntry.Item(vm.str(R.string.action_open), Icons.Outlined.Lock) {
                vm.navigate(spec.path, id = tabId)
              },
              MenuEntry.Item(vm.str(R.string.action_open_in_new_tab), Icons.Outlined.Tab) {
                vm.newTab(spec.path, activate = true)
              },
              MenuEntry.Item(vm.str(R.string.action_open_in_new_window), Icons.Outlined.Web) {
                vm.newWindow(spec.path)
              },
            ),
          )
        },
      )
    }
    is HomeCollectionSpec.Trash -> {
      HomeShortcutCard(
        title = stringResource(R.string.nav_trash),
        subtitle = icuStringResource(R.string.item_count_plural, spec.count),
        icon = Icons.Outlined.Delete,
        iconTint =
          if (spec.count > 0) MaterialTheme.colorScheme.error
          else MaterialTheme.colorScheme.onSurfaceVariant,
        dropPath = FsPath.TRASH_ROOT,
        tag = homeCollectionCardTag("trash"),
        onActivate = { newTab ->
          if (newTab) {
            vm.newTab(FsPath.TRASH_ROOT, activate = false)
          } else {
            vm.navigate(FsPath.TRASH_ROOT, id = tabId)
          }
        },
        onSecondary = { pos ->
          menu.show(
            pos,
            homeSidebarMenu(
              vm,
              vm.state.value,
              FsPath.TRASH_ROOT,
              pinned = false,
              showPinnedSidebarActions = false,
            ),
          )
        },
      )
    }
    is HomeCollectionSpec.Tagged -> {
      val tagPath = FsPath.tagPath(spec.tag)
      val tagColor = Color(spec.tag.argb)
      HomeShortcutCard(
        title = stringResource(spec.tag.labelRes()),
        subtitle = icuStringResource(R.string.item_count_plural, spec.count),
        icon = Icons.Filled.Circle,
        iconTint = tagColor,
        leadingDotColor = tagColor,
        dropPath = tagPath,
        tag = homeCollectionCardTag("tag_${spec.tag.name}"),
        onActivate = { newTab ->
          if (newTab) {
            vm.newTab(tagPath, activate = false)
          } else {
            vm.navigate(tagPath, id = tabId)
          }
        },
        onSecondary = { pos ->
          menu.show(
            pos,
            homeSidebarMenu(
              vm,
              vm.state.value,
              tagPath,
              pinned = false,
              showPinnedSidebarActions = false,
            ),
          )
        },
      )
    }
  }
}

@Composable
private fun HomeStorageCard(
  card: HomeStorageCardModel,
  ctx: android.content.Context,
) {
  val cs = MaterialTheme.colorScheme
  val drag = LocalDrag.current
  val isDropHovered = drag.isDropHover(card.dropPath)
  val interaction = remember { MutableInteractionSource() }
  val hovered by interaction.collectIsHoveredAsState()
  val shape = RoundedCornerShape(16.dp)
  val handIcon =
    remember(ctx) {
      PointerIcon(AndroidPointerIcon.getSystemIcon(ctx, AndroidPointerIcon.TYPE_HAND))
    }
  val tag = homeStorageCardTag(card.id)

  val safeTitle = remember(card.title) { sanitizeAddressDisplay(card.title).ifEmpty { "?" } }
  val safeSubtitle = remember(card.subtitle) { card.subtitle?.let(::sanitizeAddressDisplay) }
  val cardColor =
    when {
      isDropHovered -> cs.secondaryContainer
      hovered -> cs.surfaceContainerHigh
      else -> cs.surfaceContainerLow
    }
  val borderColor =
    when {
      isDropHovered -> cs.primary
      hovered -> cs.outlineVariant
      else -> cs.outlineVariant.copy(alpha = 0.45f)
    }

  Row(
    modifier =
      Modifier.fillMaxWidth()
        .heightIn(min = 74.dp)
        .clip(shape)
        .background(cardColor)
        .border(if (isDropHovered) 2.dp else 1.dp, borderColor, shape)
        .dropTarget(card.dropPath)
        .hoverable(interaction)
        .pointerHoverIcon(handIcon)
        .testTag(tag)
        .semantics(mergeDescendants = true) {}
        .mouseGestures(
          key = card.id to card.dropPath,
          role = Role.Button,
          onClickLabel = safeTitle,
          onClick = { ctrl, _, _ -> card.onActivate(ctrl) },
          onMiddle = { card.onActivate(true) },
          onSecondary = card.onSecondary,
          onLongPress = card.onSecondary,
        )
        .keyboardFocusableItem(
          shape = shape,
          onActivate = { ctrl, _ -> card.onActivate(ctrl) },
          onContextMenu = card.onSecondary,
        )
        .padding(horizontal = 16.dp, vertical = 14.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    val accent = card.tint ?: cs.primary
    Surface(
      modifier = Modifier.size(42.dp),
      shape = RoundedCornerShape(12.dp),
      color = accent.copy(alpha = 0.14f),
    ) {
      Box(contentAlignment = Alignment.Center) {
        Icon(
          imageVector = card.icon,
          contentDescription = null,
          modifier = Modifier.size(22.dp),
          tint = accent,
        )
      }
    }
    Column(
      modifier = Modifier.weight(1f),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Text(
        text = safeTitle,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Medium,
        color = cs.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      if (!safeSubtitle.isNullOrBlank()) {
        Text(
          text = safeSubtitle,
          style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
          color = cs.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      val quota = card.quota
      if (quota != null && quota.safeTotalBytes > 0L) {
        val barColor =
          when {
            quota.usedFraction >= 0.90f -> cs.error
            quota.usedFraction >= 0.75f -> cs.tertiary
            else -> cs.primary
          }
        LinearProgressIndicator(
          progress = { quota.usedFraction },
          modifier =
            Modifier.padding(top = 2.dp).fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
          color = barColor,
          trackColor = cs.surfaceContainerHighest,
          strokeCap = StrokeCap.Round,
        )
      }
    }
  }
}

@Composable
private fun rememberHomeStorageCards(
  vm: BrowserViewModel,
  s: AppState,
  tabId: Long,
  snapshot: HomeSnapshot,
  menu: MenuController,
): List<HomeStorageCardModel> {
  val res = LocalResources.current
  val locale = activeLocale()
  val vis = s.sidebarVisibility
  val linuxLabel = stringResource(R.string.palette_linux_files)
  val linuxMountSubtitle = stringResource(R.string.sidebar_linux_click_mount)
  val defaultPhoneName = stringResource(R.string.settings_phone_title)
  val defaultPhoneSub = stringResource(R.string.sidebar_phone_subtitle)
  val workProfileSub = stringResource(R.string.sidebar_managed_profile)
  val otherTitle = stringResource(R.string.home_other_storage_title)
  val otherSubtitle = stringResource(R.string.home_other_storage_subtitle)

  return remember(
    vm,
    menu,
    tabId,
    res,
    locale,
    vis,
    s.roots,
    snapshot.storageQuotas,
    s.linuxRootPath,
    s.linuxProviderAuthority,
    s.pairedPhone,
    s.quickAccessAvailable,
    s.workProfiles,
    s.driveAccounts,
    s.oneDriveAccounts,
    s.dropboxAccounts,
    s.mounts,
    s.network,
    s.localizedVirtualLabels,
    linuxLabel,
    linuxMountSubtitle,
    defaultPhoneName,
    defaultPhoneSub,
    workProfileSub,
    otherTitle,
    otherSubtitle,
  ) {
    val cards = ArrayList<HomeStorageCardModel>()
    val seenPaths = HashSet<String>()
    var addedLinuxCard = false

    for (vol in s.roots) {
      val norm = FsPath.normalize(vol.path)
      val isLinux = GooglebookEcosystem.isLinuxLocation(vol.path, vol.label, s.linuxRootPath)
      if (isLinux && !vis.linuxFiles) continue
      if (!seenPaths.add(norm)) continue
      if (isLinux) addedLinuxCard = true
      val quota = snapshot.storageQuotas[norm]?.takeIf { !isLinux && it.safeTotalBytes > 0L }
      val subtitle =
        when {
          quota != null ->
            res.getString(
              R.string.home_storage_free_of_total,
              formatSize(quota.safeAvailableBytes),
              formatSize(quota.safeTotalBytes),
            )
          !vol.subtitle.isNullOrBlank() -> vol.subtitle
          else -> null
        }
      cards +=
        HomeStorageCardModel(
          id = "vol_$norm",
          title = vol.label,
          subtitle = subtitle,
          icon = if (isLinux) Icons.Outlined.Dns else rootIcon(vol.removable),
          dropPath = vol.path,
          quota = quota,
          onActivate = { newTab ->
            if (newTab) vm.newTab(vol.path, activate = false) else vm.navigate(vol.path, id = tabId)
          },
          onSecondary = { pos ->
            val st = vm.state.value
            val base =
              homeSidebarMenu(
                vm,
                st,
                vol.path,
                vol.path in st.pins,
                showPinnedSidebarActions = false,
              )
            menu.show(
              pos,
              if (isLinux) base + sidebarSectionMenu(vm, SidebarModule.LinuxFiles) else base,
            )
          },
        )
    }

    val linuxPath = s.linuxRootPath
    if (vis.linuxFiles && linuxPath != null) {
      val normLinux = FsPath.normalize(linuxPath)
      if (seenPaths.add(normLinux)) {
        addedLinuxCard = true
        val linuxMount = s.mounts.firstOrNull { FsPath.normalize(it.path) == normLinux }
        cards +=
          HomeStorageCardModel(
            id = "linux_$normLinux",
            title = linuxLabel,
            subtitle = s.displayPath(linuxPath, " / "),
            icon = Icons.Outlined.Dns,
            dropPath = linuxPath,
            onActivate = { newTab ->
              if (newTab) vm.newTab(linuxPath, activate = false)
              else vm.navigate(linuxPath, id = tabId)
            },
            onSecondary = { pos ->
              val st = vm.state.value
              val base =
                homeSidebarMenu(
                  vm,
                  st,
                  linuxPath,
                  linuxPath in st.pins,
                  showPinnedSidebarActions = false,
                )
              val withMount = if (linuxMount == null) base else base + mountMenu(vm, linuxMount)
              menu.show(pos, withMount + sidebarSectionMenu(vm, SidebarModule.LinuxFiles))
            },
          )
      }
    } else if (vis.linuxFiles && s.linuxProviderAuthority != null && !addedLinuxCard) {
      cards +=
        HomeStorageCardModel(
          id = "linux_mount_prompt",
          title = linuxLabel,
          subtitle = linuxMountSubtitle,
          icon = Icons.Outlined.Dns,
          dropPath = null,
          onActivate = { _ -> vm.requestMountLinuxFiles() },
          onSecondary = { pos -> menu.show(pos, sidebarSectionMenu(vm, SidebarModule.LinuxFiles)) },
        )
    }

    if (vis.phone) {
      val phone =
        s.pairedPhone
          ?: if (s.quickAccessAvailable) {
            PairedPhone(
              name = defaultPhoneName,
              subtitle = defaultPhoneSub,
              path = FsPath.PHONE_ROOT,
              isConnected = true,
              authority = PhoneDetector.QUICK_ACCESS_AUTHORITY,
            )
          } else {
            null
          }
      if (phone != null) {
        val normPhone = FsPath.normalize(phone.path)
        if (seenPaths.add(normPhone)) {
          val mount = s.mounts.firstOrNull { it.path == phone.path }
          cards +=
            HomeStorageCardModel(
              id = "phone_$normPhone",
              title = phone.name,
              subtitle = phone.subtitle,
              icon = Icons.Outlined.Smartphone,
              dropPath = phone.path.takeIf { it != FsPath.PHONE_ROOT },
              onActivate = { newTab ->
                if (newTab) {
                  vm.newTab(phone.path, activate = false)
                } else if (phone.isMounted && phone.path != FsPath.PHONE_ROOT) {
                  vm.navigate(phone.path, id = tabId)
                } else {
                  vm.openPairedPhone(phone)
                }
              },
              onSecondary = { pos -> menu.show(pos, phoneMenu(vm, phone, mount)) },
            )
        }
      }
    }

    for (wp in s.workProfiles) {
      cards +=
        HomeStorageCardModel(
          id = "work_${wp.id}",
          title = wp.label,
          subtitle = workProfileSub,
          icon = Icons.Outlined.FolderShared,
          dropPath = null,
          onActivate = { _ -> vm.openWorkProfile(wp) },
          onSecondary = {},
        )
    }

    if (vis.googleDrive) {
      for (acc in s.driveAccounts) {
        val mp = acc.mountPath
        val dedupKey = mp?.let(FsPath::normalize) ?: "gdrive://${acc.email}/root"
        if (seenPaths.add(dedupKey)) {
          val mount = mp?.let { path -> s.mounts.firstOrNull { it.path == path } }
          cards +=
            HomeStorageCardModel(
              id = "gdrive_${acc.email}",
              title = acc.title,
              subtitle = acc.email,
              icon = Icons.Outlined.Cloud,
              dropPath = mp.takeIf { acc.isMounted },
              onActivate = { newTab ->
                if (newTab && acc.isMounted && mp != null) {
                  vm.newTab(mp, activate = false)
                } else if (!newTab && acc.isMounted && mp != null) {
                  vm.navigate(mp, id = tabId)
                } else {
                  vm.openDriveAccount(acc)
                }
              },
              onSecondary = { pos -> menu.show(pos, driveAccountMenu(vm, acc, mount)) },
            )
        }
      }
    }

    if (vis.oneDrive) {
      for (acc in s.oneDriveAccounts) {
        val norm = FsPath.normalize(acc.rootPath)
        if (seenPaths.add(norm)) {
          cards +=
            HomeStorageCardModel(
              id = "onedrive_${acc.accountId}",
              title = acc.sidebarTitle,
              subtitle = acc.sidebarSubtitle,
              icon = Icons.Outlined.Cloud,
              dropPath = acc.rootPath,
              onActivate = { newTab ->
                if (newTab) vm.newTab(acc.rootPath, activate = false)
                else vm.navigate(acc.rootPath, id = tabId)
              },
              onSecondary = { pos -> menu.show(pos, oneDriveAccountMenu(vm, acc)) },
            )
        }
      }
    }

    if (vis.dropbox) {
      for (acc in s.dropboxAccounts) {
        val norm = FsPath.normalize(acc.rootPath)
        if (seenPaths.add(norm)) {
          cards +=
            HomeStorageCardModel(
              id = "dropbox_${acc.accountId}",
              title = acc.sidebarTitle,
              subtitle = acc.sidebarSubtitle,
              icon = Icons.Outlined.Cloud,
              dropPath = acc.rootPath,
              onActivate = { newTab ->
                if (newTab) vm.newTab(acc.rootPath, activate = false)
                else vm.navigate(acc.rootPath, id = tabId)
              },
              onSecondary = { pos -> menu.show(pos, dropboxAccountMenu(vm, acc)) },
            )
        }
      }
    }

    if (vis.networkAndCloud) {
      for (m in s.mounts) {
        val isLinuxMount = GooglebookEcosystem.isLinuxLocation(m.path, m.label, s.linuxRootPath)
        if (isLinuxMount && !vis.linuxFiles) continue
        val norm = FsPath.normalize(m.path)
        if (seenPaths.add(norm)) {
          cards +=
            HomeStorageCardModel(
              id = "mount_${m.key}",
              title = m.label,
              subtitle = m.subtitle,
              icon = if (m.saf && !isLinuxMount) Icons.Outlined.Cloud else Icons.Outlined.Dns,
              dropPath = m.path,
              onActivate = { newTab ->
                if (newTab) vm.newTab(m.path, activate = false) else vm.navigate(m.path, id = tabId)
              },
              onSecondary = { pos ->
                val st = vm.state.value
                val base =
                  homeSidebarMenu(
                    vm,
                    st,
                    m.path,
                    m.path in st.pins,
                    showPinnedSidebarActions = false,
                  ) + mountMenu(vm, m)
                menu.show(
                  pos,
                  if (isLinuxMount) base + sidebarSectionMenu(vm, SidebarModule.LinuxFiles)
                  else base,
                )
              },
            )
        }
      }
      for (net in s.network) {
        val norm = FsPath.normalize(net.path)
        if (seenPaths.add(norm)) {
          cards +=
            HomeStorageCardModel(
              id = "net_$norm",
              title = net.name,
              subtitle = net.subtitle,
              icon = net.icon(),
              dropPath = null,
              onActivate = { newTab ->
                if (newTab) vm.newTab(net.path, activate = false)
                else vm.navigate(net.path, id = tabId)
              },
              onSecondary = { pos ->
                val st = vm.state.value
                menu.show(
                  pos,
                  homeSidebarMenu(
                    vm,
                    st,
                    net.path,
                    net.path in st.pins,
                    showPinnedSidebarActions = false,
                  ),
                )
              },
            )
        }
      }
    }

    cards +=
      HomeStorageCardModel(
        id = "other_storage",
        title = otherTitle,
        subtitle = otherSubtitle,
        icon = Icons.Outlined.Cloud,
        dropPath = null,
        onActivate = { _ -> vm.showSettings(SettingsSection.Integrations) },
        onSecondary = { pos ->
          menu.show(
            pos,
            listOf(
              MenuEntry.Item(vm.str(R.string.action_open), Icons.Outlined.Cloud) {
                vm.showSettings(SettingsSection.Integrations)
              },
              MenuEntry.Item(
                vm.str(R.string.action_connect_to_server_ellipsis),
                Icons.Outlined.Dns,
              ) {
                vm.showConnectDialog()
              },
            ),
          )
        },
      )

    cards
  }
}

@Composable
private fun folderSummarySubtitle(
  summary: HomeFolderSummary?,
  exists: Boolean,
  snapshotLoaded: Boolean,
): String? =
  when {
    summary != null -> formatSummary(summary)
    !exists && snapshotLoaded -> icuStringResource(R.string.item_count_plural, 0)
    else -> null
  }

@Composable
private fun formatSummary(summary: HomeFolderSummary): String {
  val baseCountText = icuStringResource(R.string.item_count_plural, summary.itemCount)
  val countText =
    if (summary.truncated) {
      val formattedNum =
        java.text.NumberFormat.getIntegerInstance(activeLocale()).format(summary.itemCount)
      if (baseCountText.contains(formattedNum)) {
        baseCountText.replaceFirst(formattedNum, "$formattedNum+")
      } else {
        "$baseCountText+"
      }
    } else {
      baseCountText
    }
  return if (summary.totalBytes > 0L) {
    "$countText · ${formatSize(summary.totalBytes)}"
  } else {
    countText
  }
}

private fun HomeFolderKind.icon(): ImageVector =
  when (this) {
    HomeFolderKind.Downloads -> Icons.Outlined.Download
    HomeFolderKind.Documents -> Icons.Outlined.Description
    HomeFolderKind.Pictures -> Icons.Outlined.Image
    HomeFolderKind.Videos -> Icons.Outlined.Movie
    HomeFolderKind.Audio -> Icons.Outlined.MusicNote
    HomeFolderKind.Screenshots -> Icons.Outlined.PhotoCamera
  }

private fun HomeFolderKind.iconTint(dark: Boolean): Color =
  when (this) {
    HomeFolderKind.Downloads -> FileKind.Folder.tintForTheme(dark)
    HomeFolderKind.Documents -> FileKind.Document.tintForTheme(dark)
    HomeFolderKind.Pictures -> FileKind.Image.tintForTheme(dark)
    HomeFolderKind.Videos -> FileKind.Video.tintForTheme(dark)
    HomeFolderKind.Audio -> FileKind.Audio.tintForTheme(dark)
    HomeFolderKind.Screenshots -> FileKind.Image.tintForTheme(dark)
  }
