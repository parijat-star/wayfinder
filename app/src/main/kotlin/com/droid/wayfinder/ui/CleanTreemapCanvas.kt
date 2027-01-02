// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.CloseFullscreen
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.FindInPage
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Preview
import androidx.compose.material.icons.outlined.ZoomIn
import androidx.compose.material.icons.outlined.ZoomOut
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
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
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.withClip
import com.droid.wayfinder.R
import com.droid.wayfinder.data.DiskNode
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.TreemapColorMode
import com.droid.wayfinder.data.TreemapLayout
import com.droid.wayfinder.data.TreemapTile
import com.droid.wayfinder.ui.theme.LocalIsDarkTheme
import java.text.NumberFormat
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val TREEMAP_CANVAS_TAG = "wayfinder_clean_treemap_canvas"
internal const val TREEMAP_COLOR_TOGGLE_TAG = "wayfinder_clean_color_toggle"

@Composable
internal fun CleanTreemapCard(
  vm: BrowserViewModel,
  s: AppState,
  cleanState: CleanUiState,
  controller: CleanController,
  showExpandButton: Boolean,
  treemapFocusRequester: FocusRequester,
  modifier: Modifier = Modifier,
) {
  val cs = MaterialTheme.colorScheme
  val isDark = LocalIsDarkTheme.current
  val locale = activeLocale()
  val menu = LocalMenu.current
  val zoomNode = cleanState.currentZoomNode
  val rootLabel =
    s.titleOf(cleanState.rootVolumePath.ifBlank { s.primaryRootPath.orEmpty() }).ifBlank {
      stringResource(R.string.nav_internal_storage)
    }
  val breadcrumbs =
    remember(cleanState.snapshot, cleanState.zoomPath, rootLabel) {
      cleanState.zoomBreadcrumbs(rootLabel)
    }

  Surface(
    modifier = modifier,
    shape = RoundedCornerShape(16.dp),
    color = cs.surfaceContainerLow,
  ) {
    Column(
      Modifier.fillMaxSize().padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      // Card header: title + 1-click color filter toggle + optional expand/split button
      Row(
        Modifier.fillMaxWidth().trackContentAuxFocus("clean_treemap_header"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Column(Modifier.weight(1f)) {
          Text(
            text = stringResource(R.string.clean_tab_storage_map),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = cs.onSurface,
          )
          if (zoomNode != null) {
            Text(
              text =
                "${formatLocalizedSize(zoomNode.size)} · ${icuStringResource(R.string.file_count_plural, zoomNode.fileCount)}",
              style =
                MaterialTheme.typography.bodySmall.merge(TextStyle(fontFeatureSettings = "tnum")),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              color = cs.onSurfaceVariant,
            )
          }
        }

        val colorLabel =
          stringResource(
            if (cleanState.colorMode == TreemapColorMode.ByDirectory) {
              R.string.clean_color_by_folder
            } else {
              R.string.clean_color_by_type
            },
          )
        FilterChip(
          selected = cleanState.colorMode == TreemapColorMode.ByFileType,
          onClick = { controller.toggleColorMode() },
          // Material 3's default FilterChip elevation applies 1.dp shadowElevation on hover
          // even for transparent unselected chips, causing HWUI's opaque-occluder shadow
          // cutout to draw a light inner rectangle surrounded by gray edges.
          elevation = null,
          modifier =
            Modifier.heightIn(min = 48.dp)
              .testTag(TREEMAP_COLOR_TOGGLE_TAG)
              .focusRing(RoundedCornerShape(12.dp)),
          leadingIcon = {
            Icon(
              if (cleanState.colorMode == TreemapColorMode.ByDirectory) Icons.Outlined.Folder
              else Icons.Outlined.Palette,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
          },
          label = {
            Text(
              colorLabel,
              maxLines = 1,
              softWrap = false,
              overflow = TextOverflow.Ellipsis,
            )
          },
        )

        if (showExpandButton) {
          val expandTip =
            stringResource(
              if (cleanState.mapExpanded) R.string.clean_show_split_view
              else R.string.clean_expand_map,
            )
          ActionTooltip(expandTip) {
            IconButton(
              onClick = { controller.toggleMapExpanded() },
              modifier = Modifier.size(48.dp).focusRing(CircleShape),
            ) {
              Icon(
                if (cleanState.mapExpanded) Icons.Outlined.CloseFullscreen
                else Icons.Outlined.OpenInFull,
                contentDescription = expandTip,
                modifier = Modifier.size(20.dp),
              )
            }
          }
        }
      }

      // Drill-down breadcrumb bar when zoomed into a directory
      if (breadcrumbs.size > 1 || cleanState.canZoomOut) {
        Row(
          Modifier.fillMaxWidth()
            .trackContentAuxFocus("clean_treemap_crumbs")
            .horizontalScroll(rememberScrollState()),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          val zoomOutLabel = stringResource(R.string.clean_zoom_out)
          ActionTooltip(zoomOutLabel) {
            IconButton(
              onClick = { controller.zoomOut() },
              modifier = Modifier.size(48.dp).focusRing(CircleShape),
            ) {
              Icon(
                Icons.Outlined.ArrowUpward,
                contentDescription = zoomOutLabel,
                modifier = Modifier.size(18.dp),
              )
            }
          }
          breadcrumbs.forEachIndexed { idx, (label, path) ->
            val isLast = idx == breadcrumbs.lastIndex
            Box(
              Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (isLast) cs.secondaryContainer else Color.Transparent)
                .clickable(enabled = !isLast, role = Role.Button, onClickLabel = label) {
                  controller.zoomInto(path)
                }
                .focusRing(RoundedCornerShape(12.dp))
                .padding(horizontal = 10.dp),
              contentAlignment = Alignment.Center,
            ) {
              Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                color = if (isLast) cs.onSecondaryContainer else cs.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
              )
            }
            if (!isLast) {
              Icon(
                Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                null,
                Modifier.size(16.dp),
                tint = cs.onSurfaceVariant,
              )
            }
          }
        }
      }

      if (zoomNode == null || zoomNode.size <= 0L || zoomNode.children.isEmpty()) {
        Box(
          Modifier.weight(1f)
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(cs.surfaceContainerLowest),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text =
              if (cleanState.scanning) {
                stringResource(R.string.clean_scanning_title)
              } else {
                stringResource(R.string.clean_empty_storage_map)
              },
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
          )
        }
      } else {
        var hoveredTile by
          remember(zoomNode.path, cleanState.snapshotGeneration) {
            mutableStateOf<TreemapTile?>(null)
          }
        var selectedSceneTile by
          remember(
            zoomNode.path,
            cleanState.selectedTreemapPath,
            cleanState.selectedTreemapKey,
            cleanState.snapshotGeneration,
          ) {
            mutableStateOf<TreemapTile?>(null)
          }
        val rootFilesLabel = stringResource(R.string.clean_root_files_label)
        val kindLabels = remember(locale) { FileKind.entries.associateWith { it } }
        val legend =
          remember(
            zoomNode,
            cleanState.colorMode,
            isDark,
            rootFilesLabel,
            cleanState.snapshotGeneration,
          ) {
            TreemapLayout.computeLegend(
              rootNode = zoomNode,
              colorMode = cleanState.colorMode,
              darkTheme = isDark,
              rootFilesLegendLabel = rootFilesLabel,
            )
          }

        Column(
          Modifier.weight(1f)
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clipToBounds()
            .background(cs.surfaceContainerLowest),
        ) {
          // Color legend chips row
          if (legend.isNotEmpty()) {
            LazyRow(
              modifier =
                Modifier.fillMaxWidth()
                  .background(cs.surfaceContainerLow)
                  .padding(bottom = 6.dp)
                  .trackContentAuxFocus("clean_treemap_legend"),
              contentPadding = PaddingValues(horizontal = 2.dp),
              horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              items(legend.take(12), key = { it.key }) { item ->
                val displayLabel =
                  if (item.kind != null && cleanState.colorMode == TreemapColorMode.ByFileType) {
                    kindLabels[item.kind]?.localizedLabel() ?: item.label
                  } else {
                    item.label
                  }
                val clickableDir =
                  item.path?.takeIf { cleanState.colorMode == TreemapColorMode.ByDirectory }
                Row(
                  modifier =
                    Modifier.heightIn(min = 48.dp)
                      .clip(RoundedCornerShape(24.dp))
                      .background(cs.surfaceContainerHighest.copy(alpha = 0.65f))
                      .then(
                        if (clickableDir != null) {
                          Modifier.clickable(role = Role.Button, onClickLabel = displayLabel) {
                              controller.zoomInto(clickableDir)
                            }
                            .focusRing(RoundedCornerShape(24.dp))
                        } else {
                          Modifier
                        },
                      )
                      .padding(horizontal = 12.dp, vertical = 6.dp),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                  Box(
                    Modifier.size(10.dp).clip(CircleShape).background(Color(item.argb)),
                  )
                  Text(
                    text = "$displayLabel · ${formatLocalizedSize(item.bytes)}",
                    style =
                      MaterialTheme.typography.labelMedium.merge(
                        TextStyle(fontFeatureSettings = "tnum"),
                      ),
                    color = cs.onSurface,
                    maxLines = 1,
                    softWrap = false,
                  )
                }
              }
            }
          }

          // Main interactive treemap surface (single layout + 1:1 aligned cushion bitmap)
          Box(
            Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(10.dp)).clipToBounds(),
          ) {
            TreemapInteractiveSurface(
              vm = vm,
              s = s,
              zoomNode = zoomNode,
              cleanState = cleanState,
              controller = controller,
              hoveredTile = hoveredTile,
              onHoverTile = { hoveredTile = it },
              onSelectedTileResolved = { selectedSceneTile = it },
              onOpenContextMenu = { rootOffset, tile ->
                menu.show(rootOffset, buildTreemapTileMenu(vm, cleanState, controller, tile))
              },
              focusRequester = treemapFocusRequester,
            )
          }

          // Hover / Selection Inspector bar beneath canvas
          val inspected = hoveredTile ?: selectedSceneTile
          TreemapInspectorFooter(
            vm = vm,
            s = s,
            cleanState = cleanState,
            controller = controller,
            zoomBytes = zoomNode.size,
            tile = inspected,
          )
        }
      }
    }
  }
}

@Composable
private fun TreemapInteractiveSurface(
  vm: BrowserViewModel,
  s: AppState,
  zoomNode: DiskNode,
  cleanState: CleanUiState,
  controller: CleanController,
  hoveredTile: TreemapTile?,
  onHoverTile: (TreemapTile?) -> Unit,
  onSelectedTileResolved: (TreemapTile?) -> Unit,
  onOpenContextMenu: (Offset, TreemapTile) -> Unit,
  focusRequester: FocusRequester,
) {
  val cs = MaterialTheme.colorScheme
  val isDark = LocalIsDarkTheme.current
  val density = LocalDensity.current
  val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
  val vc = LocalViewConfiguration.current
  val rootFilesLabel = stringResource(R.string.clean_root_files_label)
  val smallerFilesLabelProvider =
    @Composable { count: Int ->
      icuStringResource(R.string.clean_smaller_files_plural, count)
    }
  val mapA11yDesc = stringResource(R.string.clean_tab_storage_map)

  fun matchesSelectedTile(
    tile: TreemapTile,
    selPath: String?,
    selKey: TreemapSelectionKey?,
  ): Boolean =
    when {
      selKey != null ->
        tile.path == selKey.path &&
          tile.isCoalescedGroup == selKey.isCoalescedGroup &&
          tile.kind == selKey.kind
      selPath != null -> tile.path == selPath
      else -> false
    }

  BoxWithConstraints(Modifier.fillMaxSize().trackContentAuxFocus("clean_treemap_surface")) {
    val wPx = with(density) { maxWidth.toPx() }
    val hPx = with(density) { maxHeight.toPx() }
    val surfaceScene =
      remember(
        zoomNode,
        wPx.roundToInt(),
        hPx.roundToInt(),
        cleanState.colorMode,
        isDark,
        rootFilesLabel,
        cleanState.snapshotGeneration,
      ) {
        TreemapLayout.layout(
          rootNode = zoomNode,
          width = wPx,
          height = hPx,
          colorMode = cleanState.colorMode,
          darkTheme = isDark,
          minTilePx = with(density) { 5.dp.toPx() },
          rootFilesLegendLabel = rootFilesLabel,
          includeLegend = false,
        )
      }

    LaunchedEffect(surfaceScene, cleanState.selectedTreemapPath, cleanState.selectedTreemapKey) {
      if (
        hoveredTile != null &&
          surfaceScene.leafTiles.none {
            it.path == hoveredTile.path &&
              it.isCoalescedGroup == hoveredTile.isCoalescedGroup &&
              it.kind == hoveredTile.kind
          }
      ) {
        onHoverTile(null)
      }
      val sel =
        surfaceScene.leafTiles.firstOrNull {
          matchesSelectedTile(it, cleanState.selectedTreemapPath, cleanState.selectedTreemapKey)
        }
      onSelectedTileResolved(sel)
    }

    // Off-main-thread WinDirStat 3D cushion pixel shading aligned 1:1 with surfaceScene
    val bgArgb = if (isDark) 0xFF171A1F.toInt() else 0xFFE8ECF2.toInt()
    val bitmapW = min(wPx.roundToInt(), 960).coerceAtLeast(0)
    val bitmapH = min(hPx.roundToInt(), 640).coerceAtLeast(0)
    val cushionBitmap by
      produceState<ImageBitmap?>(
        initialValue = null,
        surfaceScene,
        bitmapW,
        bitmapH,
        bgArgb,
      ) {
        if (bitmapW <= 0 || bitmapH <= 0 || surfaceScene.leafTiles.isEmpty()) {
          value = null
          return@produceState
        }
        value =
          withContext(Dispatchers.Default) {
            val pixels =
              TreemapLayout.renderCushionPixels(
                scene = surfaceScene,
                pixelWidth = bitmapW,
                pixelHeight = bitmapH,
                backgroundArgb = bgArgb,
              )
            if (pixels.isEmpty()) {
              null
            } else {
              runCatching {
                Bitmap.createBitmap(pixels, bitmapW, bitmapH, Bitmap.Config.ARGB_8888)
                  .asImageBitmap()
              }
                .getOrNull()
            }
          }
      }

    // Pre-format coalesced labels safely in Compose scope
    val coalescedLabels = HashMap<Int, String>()
    for (tile in surfaceScene.leafTiles) {
      if (tile.isCoalescedGroup && tile.coalescedCount !in coalescedLabels) {
        coalescedLabels[tile.coalescedCount] = smallerFilesLabelProvider(tile.coalescedCount)
      }
    }

    val currentScene by rememberUpdatedState(surfaceScene)
    val currentSelectedPath by rememberUpdatedState(cleanState.selectedTreemapPath)
    val currentSelectedKey by rememberUpdatedState(cleanState.selectedTreemapKey)
    val coordsHolder = remember { arrayOfNulls<LayoutCoordinates>(1) }

    val labelPaint =
      remember(density, isRtl) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
          color = android.graphics.Color.WHITE
          textSize = with(density) { 11.sp.toPx() }
          textAlign = if (isRtl) Paint.Align.RIGHT else Paint.Align.LEFT
          typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
          setShadowLayer(3f, 0f, 1f, 0xCC000000.toInt())
        }
      }
    val subPaint =
      remember(density, isRtl) {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
          color = 0xE6FFFFFF.toInt()
          textSize = with(density) { 10.sp.toPx() }
          textAlign = if (isRtl) Paint.Align.RIGHT else Paint.Align.LEFT
          setShadowLayer(3f, 0f, 1f, 0xCC000000.toInt())
        }
      }

    val locale = activeLocale()

    val minLabelW = with(density) { 60.dp.toPx() }
    val minLabelH = with(density) { 24.dp.toPx() }
    val minTwoLineH = with(density) { 40.dp.toPx() }
    val padPx = with(density) { 6.dp.toPx() }

    class CachedTileLabel(val tile: TreemapTile, val title: String, val sizeLabel: String?)
    val cachedTileLabels =
      remember(
        surfaceScene,
        locale,
        labelPaint,
        subPaint,
        coalescedLabels.size,
        minLabelW,
        minLabelH,
        minTwoLineH,
        padPx,
      ) {
        val out = ArrayList<CachedTileLabel>()
        for (tile in surfaceScene.leafTiles) {
          if (tile.rect.width >= minLabelW && tile.rect.height >= minLabelH) {
            val rawTitle =
              if (tile.isCoalescedGroup) {
                coalescedLabels[tile.coalescedCount] ?: tile.name
              } else {
                tile.name
              }
            val availW = (tile.rect.width - padPx * 2f).coerceAtLeast(8f)
            val clippedTitle = ellipsizeForPaint(rawTitle, labelPaint, availW)
            if (clippedTitle.isNotEmpty()) {
              val sizeStr =
                if (tile.rect.height >= minTwoLineH) {
                  ellipsizeForPaint(
                      com.droid.wayfinder.data.formatSize(tile.bytes, locale),
                      subPaint,
                      availW,
                    )
                    .takeIf { it.isNotEmpty() }
                } else {
                  null
                }
              out += CachedTileLabel(tile, clippedTitle, sizeStr)
            }
          }
        }
        out
      }

    val selectedForA11y =
      surfaceScene.leafTiles.firstOrNull {
        matchesSelectedTile(it, cleanState.selectedTreemapPath, cleanState.selectedTreemapKey)
      }
    val selectedA11yState =
      remember(selectedForA11y, zoomNode.size, locale, coalescedLabels.size) {
        selectedForA11y?.let { t ->
          val title =
            if (t.isCoalescedGroup) coalescedLabels[t.coalescedCount] ?: t.name else t.name
          val sizeStr = com.droid.wayfinder.data.formatSize(t.bytes, locale)
          val pct =
            if (zoomNode.size > 0L) {
              NumberFormat.getPercentInstance(locale)
                .apply { maximumFractionDigits = 1 }
                .format(t.bytes.toDouble() / zoomNode.size.toDouble())
            } else {
              ""
            }
          if (pct.isNotEmpty()) "$title, $sizeStr ($pct)" else "$title, $sizeStr"
        } ?: ""
      }

    fun tileFileEntry(tile: TreemapTile): com.droid.wayfinder.data.FileEntry =
      com.droid.wayfinder.data.FileEntry(
        path = tile.path,
        name = tile.name,
        isDir = tile.isDir,
        size = tile.bytes,
        modified = tile.modified,
      )

    fun drillOrOpen(tile: TreemapTile) {
      val targetDir =
        when {
          tile.isDir && FsPath.normalize(tile.path) != FsPath.normalize(zoomNode.path) -> tile.path
          tile.groupPath != null &&
            FsPath.normalize(tile.groupPath) != FsPath.normalize(zoomNode.path) -> tile.groupPath
          else -> null
        }
      if (targetDir != null) {
        controller.zoomInto(targetDir)
      } else if (!tile.isDir && !tile.isCoalescedGroup) {
        controller.selectTreemapTile(tile)
        vm.openCleanItem(tileFileEntry(tile))
      }
    }

    Canvas(
      modifier =
        Modifier.fillMaxSize()
          .testTag(TREEMAP_CANVAS_TAG)
          .onGloballyPositioned { coordsHolder[0] = it }
          .focusRequester(focusRequester)
          .focusRing(RoundedCornerShape(10.dp))
          .onKeyEvent { e ->
            if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
            val tiles = currentScene.leafTiles
            if (tiles.isEmpty()) return@onKeyEvent false
            val curIdx = tiles.indexOfFirst {
              matchesSelectedTile(it, currentSelectedPath, currentSelectedKey)
            }
            when {
              !e.isCtrlPressed &&
                !e.isAltPressed &&
                !e.isMetaPressed &&
                (e.key == Key.DirectionRight || e.key == Key.DirectionDown) -> {
                val nextIdx = if (curIdx < 0) 0 else (curIdx + 1).coerceAtMost(tiles.lastIndex)
                controller.selectTreemapTile(tiles[nextIdx])
                true
              }
              !e.isCtrlPressed &&
                !e.isAltPressed &&
                !e.isMetaPressed &&
                (e.key == Key.DirectionLeft || e.key == Key.DirectionUp) -> {
                val prevIdx = if (curIdx <= 0) 0 else curIdx - 1
                controller.selectTreemapTile(tiles[prevIdx])
                true
              }
              !e.isCtrlPressed &&
                !e.isAltPressed &&
                (e.key == Key.Enter || e.key == Key.NumPadEnter) -> {
                val activeTile = tiles.getOrNull(curIdx) ?: return@onKeyEvent false
                drillOrOpen(activeTile)
                true
              }
              !e.isCtrlPressed && !e.isAltPressed && e.key == Key.Spacebar -> {
                val activeTile = tiles.getOrNull(curIdx) ?: return@onKeyEvent false
                if (!activeTile.isDir && !activeTile.isCoalescedGroup) {
                  controller.selectTreemapTile(activeTile)
                  vm.previewPathInQuickLook(activeTile.path)
                  true
                } else {
                  false
                }
              }
              !e.isCtrlPressed && !e.isAltPressed && e.key == Key.Delete -> {
                val activeTile = tiles.getOrNull(curIdx) ?: return@onKeyEvent false
                if (!activeTile.isCoalescedGroup) {
                  if (e.isShiftPressed) {
                    vm.cleanRequestPermanentDelete(listOf(activeTile.path))
                  } else {
                    vm.cleanMovePathsToTrash(listOf(activeTile.path))
                  }
                  true
                } else {
                  false
                }
              }
              !e.isCtrlPressed &&
                (e.key == Key.Backspace || (e.isAltPressed && e.key == Key.DirectionUp)) -> {
                controller.zoomOut()
              }
              e.key == Key.Menu || (e.isShiftPressed && e.key == Key.F10) -> {
                val activeTile = tiles.getOrNull(curIdx) ?: return@onKeyEvent false
                val coords = coordsHolder[0]
                val localCenter =
                  Offset(
                    (activeTile.rect.left + activeTile.rect.right) * 0.5f,
                    (activeTile.rect.top + activeTile.rect.bottom) * 0.5f,
                  )
                onOpenContextMenu(coords?.localToRoot(localCenter) ?: localCenter, activeTile)
                true
              }
              else -> false
            }
          }
          .focusable()
          .semantics {
            role = Role.Button
            contentDescription = mapA11yDesc
            if (selectedA11yState.isNotEmpty()) {
              stateDescription = selectedA11yState
            }
            onClick(label = mapA11yDesc) {
              currentScene.leafTiles.firstOrNull()?.let { controller.selectTreemapTile(it) }
              true
            }
          }
          .pointerInput(zoomNode.path, cleanState.snapshotGeneration) {
            awaitPointerEventScope {
              while (true) {
                val ev = awaitPointerEvent(PointerEventPass.Initial)
                when (ev.type) {
                  PointerEventType.Move -> {
                    val pos = ev.changes.firstOrNull()?.position ?: continue
                    onHoverTile(currentScene.hitTest(pos.x, pos.y))
                  }
                  PointerEventType.Exit -> onHoverTile(null)
                }
              }
            }
          }
          .pointerInput(zoomNode.path, cleanState.snapshotGeneration, "clicks") {
            var lastTapTime = 0L
            var lastTapPath: String? = null
            awaitEachGesture {
              val down = awaitFirstDown(requireUnconsumed = false)
              val ev = currentEvent
              val hit =
                currentScene.hitTest(down.position.x, down.position.y) ?: return@awaitEachGesture
              val rootPos = coordsHolder[0]?.localToRoot(down.position) ?: down.position

              if (ev.buttons.isSecondaryPressed) {
                down.consume()
                controller.selectTreemapTile(hit)
                onOpenContextMenu(rootPos, hit)
                waitForUpOrCancellation()?.consume()
                return@awaitEachGesture
              }

              val up =
                withTimeoutOrNull(vc.longPressTimeoutMillis) {
                  waitForUpOrCancellation()
                }
              if (up == null && !down.isPrecise()) {
                // Touch long-press opens context menu
                controller.selectTreemapTile(hit)
                onOpenContextMenu(rootPos, hit)
                waitForUpOrCancellation()?.consume()
                return@awaitEachGesture
              }
              val released = up ?: waitForUpOrCancellation() ?: return@awaitEachGesture
              released.consume()

              val now = System.currentTimeMillis()
              if (hit.path == lastTapPath && now - lastTapTime <= vc.doubleTapTimeoutMillis) {
                lastTapTime = 0L
                lastTapPath = null
                drillOrOpen(hit)
              } else {
                lastTapTime = now
                lastTapPath = hit.path
                controller.selectTreemapTile(hit)
                runCatching { focusRequester.requestFocus() }
              }
            }
          },
    ) {
      if (size.minDimension <= 0f) return@Canvas

      val bmp = cushionBitmap
      if (bmp != null) {
        drawImage(
          image = bmp,
          dstOffset = IntOffset.Zero,
          dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()),
          filterQuality = FilterQuality.Low,
        )
      } else {
        // Immediate first-frame vector fallback before background cushion bitmap completes
        for (tile in surfaceScene.leafTiles) {
          drawRect(
            color = Color(tile.baseArgb),
            topLeft = Offset(tile.rect.left, tile.rect.top),
            size = Size(tile.rect.width, tile.rect.height),
          )
          drawRect(
            color = Color.Black.copy(alpha = 0.22f),
            topLeft = Offset(tile.rect.left, tile.rect.top),
            size = Size(tile.rect.width, tile.rect.height),
            style = Stroke(width = 1f),
          )
        }
      }

      // Directory group boundaries (WinDirStat directory grouping outlines)
      val groupBorderColor =
        if (isDark) Color.White.copy(alpha = 0.28f) else Color.Black.copy(alpha = 0.30f)
      val groupStrokePx = 1.25.dp.toPx()
      for (frame in surfaceScene.directoryFrames) {
        if (frame.depth == 1) {
          drawRect(
            color = groupBorderColor,
            topLeft = Offset(frame.rect.left, frame.rect.top),
            size = Size(frame.rect.width, frame.rect.height),
            style = Stroke(width = groupStrokePx),
          )
        }
      }

      // Crisp inline file/folder callouts pre-ellipsized per surfaceScene (RTL-aware)
      val native = drawContext.canvas.nativeCanvas
      val lineGapPx = 2.dp.toPx()

      for (item in cachedTileLabels) {
        val tile = item.tile
        native.withClip(
          tile.rect.left + 2f,
          tile.rect.top + 2f,
          tile.rect.right - 2f,
          tile.rect.bottom - 2f,
        ) {
          val textX = if (isRtl) tile.rect.right - padPx else tile.rect.left + padPx
          val titleY = tile.rect.top + padPx - labelPaint.ascent()
          drawText(item.title, textX, titleY, labelPaint)
          val sizeStr = item.sizeLabel
          if (sizeStr != null) {
            val subY = titleY + lineGapPx - subPaint.ascent()
            drawText(sizeStr, textX, subY, subPaint)
          }
        }
      }

      // Hover & active selection borders
      hoveredTile?.let { hov ->
        val matched =
          surfaceScene.leafTiles.firstOrNull {
            it.path == hov.path &&
              it.isCoalescedGroup == hov.isCoalescedGroup &&
              it.kind == hov.kind &&
              it.rect == hov.rect
          }
            ?: surfaceScene.leafTiles.firstOrNull {
              it.path == hov.path &&
                it.isCoalescedGroup == hov.isCoalescedGroup &&
                it.kind == hov.kind
            }
        if (matched != null) {
          drawRect(
            color = Color.White.copy(alpha = 0.85f),
            topLeft = Offset(matched.rect.left + 1f, matched.rect.top + 1f),
            size =
              Size(
                (matched.rect.width - 2f).coerceAtLeast(1f),
                (matched.rect.height - 2f).coerceAtLeast(1f),
              ),
            style = Stroke(width = 2.dp.toPx()),
          )
        }
      }

      val sel =
        surfaceScene.leafTiles.firstOrNull {
          matchesSelectedTile(it, cleanState.selectedTreemapPath, cleanState.selectedTreemapKey)
        }
      if (sel != null) {
        val outerStroke = 2.5.dp.toPx()
        drawRect(
          color = cs.primary,
          topLeft = Offset(sel.rect.left + outerStroke * 0.5f, sel.rect.top + outerStroke * 0.5f),
          size =
            Size(
              (sel.rect.width - outerStroke).coerceAtLeast(1f),
              (sel.rect.height - outerStroke).coerceAtLeast(1f),
            ),
          style = Stroke(width = outerStroke),
        )
        drawRect(
          color = Color.White,
          topLeft = Offset(sel.rect.left + outerStroke + 1f, sel.rect.top + outerStroke + 1f),
          size =
            Size(
              (sel.rect.width - (outerStroke + 1f) * 2f).coerceAtLeast(1f),
              (sel.rect.height - (outerStroke + 1f) * 2f).coerceAtLeast(1f),
            ),
          style = Stroke(width = 1.dp.toPx()),
        )
      }
    }
  }
}

private fun ellipsizeForPaint(text: String, paint: Paint, maxWidthPx: Float): String {
  if (text.isEmpty() || maxWidthPx <= 0f) return ""
  if (paint.measureText(text) <= maxWidthPx) return text
  val ellipsis = "…"
  val ellW = paint.measureText(ellipsis)
  if (ellW >= maxWidthPx) return ""
  val count = paint.breakText(text, true, maxWidthPx - ellW, null)
  return if (count <= 0) "" else text.substring(0, count).trimEnd() + ellipsis
}

@Composable
private fun TreemapInspectorFooter(
  vm: BrowserViewModel,
  s: AppState,
  cleanState: CleanUiState,
  controller: CleanController,
  zoomBytes: Long,
  tile: TreemapTile?,
) {
  val cs = MaterialTheme.colorScheme
  val locale = activeLocale()

  Row(
    Modifier.fillMaxWidth()
      .padding(top = 6.dp)
      .heightIn(min = 48.dp)
      .trackContentAuxFocus("clean_treemap_inspector"),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    if (tile == null) {
      Text(
        text = stringResource(R.string.clean_inspector_hint),
        style = MaterialTheme.typography.bodySmall,
        color = cs.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
    } else {
      Icon(
        imageVector = tile.kind.icon(),
        contentDescription = null,
        modifier = Modifier.size(20.dp),
        tint = tile.kind.tint(),
      )
      Column(Modifier.weight(1f)) {
        val title =
          if (tile.isCoalescedGroup) {
            "${tile.name} (${icuStringResource(R.string.clean_smaller_files_plural, tile.coalescedCount)})"
          } else {
            tile.name
          }
        Text(
          text = title,
          style = MaterialTheme.typography.labelLarge,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          color = cs.onSurface,
        )
        val pctFormat =
          remember(locale) {
            NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 }
          }
        val share =
          if (zoomBytes > 0L) (tile.bytes.toDouble() / zoomBytes.toDouble()).coerceIn(0.0, 1.0)
          else 0.0
        val shareLine =
          stringResource(
            R.string.clean_inspector_share_format,
            formatLocalizedSize(tile.bytes),
            pctFormat.format(share),
          )
        val parentDisplay = FsPath.parent(tile.path)?.let { s.displayPath(it, " / ") }.orEmpty()
        Text(
          text = if (parentDisplay.isNotBlank()) "$shareLine · $parentDisplay" else shareLine,
          style = MaterialTheme.typography.bodySmall.merge(TextStyle(fontFeatureSettings = "tnum")),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          color = cs.onSurfaceVariant,
        )
      }

      val drillTarget =
        when {
          tile.isDir &&
            FsPath.normalize(tile.path) !=
              FsPath.normalize(cleanState.currentZoomNode?.path.orEmpty()) -> tile.path
          tile.groupPath != null &&
            FsPath.normalize(tile.groupPath) !=
              FsPath.normalize(cleanState.currentZoomNode?.path.orEmpty()) -> tile.groupPath
          else -> null
        }
      if (drillTarget != null) {
        val zoomInTip = stringResource(R.string.clean_zoom_into_folder)
        ActionTooltip(zoomInTip) {
          IconButton(
            onClick = { controller.zoomInto(drillTarget) },
            modifier = Modifier.size(48.dp).focusRing(CircleShape),
          ) {
            Icon(
              Icons.Outlined.ZoomIn,
              contentDescription = zoomInTip,
              modifier = Modifier.size(18.dp),
            )
          }
        }
      }
      val isRootVolumeTile =
        FsPath.normalize(tile.path) == FsPath.normalize(cleanState.rootVolumePath)
      if (!tile.isCoalescedGroup && !isRootVolumeTile) {
        val revealTip = stringResource(R.string.action_show_in_enclosing_folder)
        ActionTooltip(revealTip) {
          IconButton(
            onClick = { vm.showInEnclosingFolder(tile.path) },
            modifier = Modifier.size(48.dp).focusRing(CircleShape),
          ) {
            Icon(
              Icons.Outlined.FindInPage,
              contentDescription = revealTip,
              modifier = Modifier.size(18.dp),
            )
          }
        }
        val trashTip = stringResource(R.string.palette_move_to_trash)
        ActionTooltip(trashTip) {
          IconButton(
            onClick = { vm.cleanMovePathsToTrash(listOf(tile.path)) },
            modifier = Modifier.size(48.dp).focusRing(CircleShape),
          ) {
            Icon(
              Icons.Outlined.Delete,
              contentDescription = trashTip,
              modifier = Modifier.size(18.dp),
            )
          }
        }
      }
    }
  }
}

internal fun buildTreemapTileMenu(
  vm: BrowserViewModel,
  cleanState: CleanUiState,
  controller: CleanController,
  tile: TreemapTile,
): List<MenuEntry> = buildList {
  val curZoomPath = FsPath.normalize(cleanState.currentZoomNode?.path.orEmpty())
  val drillTarget =
    when {
      tile.isDir && FsPath.normalize(tile.path) != curZoomPath -> tile.path
      tile.groupPath != null && FsPath.normalize(tile.groupPath) != curZoomPath -> tile.groupPath
      else -> null
    }
  if (!tile.isCoalescedGroup) {
    val tileEntry =
      com.droid.wayfinder.data.FileEntry(
        path = tile.path,
        name = tile.name,
        isDir = tile.isDir,
        size = tile.bytes,
        modified = tile.modified,
      )
    add(
      MenuEntry.Item(
        label = vm.str(R.string.action_open),
        icon = tile.kind.icon(),
      ) {
        controller.selectTreemapTile(tile)
        if (tile.isDir) vm.navigate(tile.path) else vm.openCleanItem(tileEntry)
      },
    )
    if (!tile.isDir) {
      add(
        MenuEntry.Item(
          label = vm.str(R.string.action_quick_look),
          icon = Icons.Outlined.Preview,
          shortcut = "Space",
        ) {
          controller.selectTreemapTile(tile)
          vm.previewPathInQuickLook(tile.path)
        },
      )
    }
  }
  if (drillTarget != null) {
    add(
      MenuEntry.Item(
        label = vm.str(R.string.clean_zoom_into_folder),
        icon = Icons.Outlined.ZoomIn,
      ) {
        controller.zoomInto(drillTarget)
      },
    )
  }
  if (cleanState.canZoomOut) {
    add(
      MenuEntry.Item(
        label = vm.str(R.string.clean_zoom_out),
        icon = Icons.Outlined.ZoomOut,
        shortcut = "Alt+↑",
      ) {
        controller.zoomOut()
      },
    )
  }
  val isRootVolumeTile = FsPath.normalize(tile.path) == FsPath.normalize(cleanState.rootVolumePath)
  if (!tile.isCoalescedGroup) {
    if (!isRootVolumeTile) {
      add(
        MenuEntry.Item(
          label = vm.str(R.string.action_show_in_enclosing_folder),
          icon = Icons.Outlined.FindInPage,
        ) {
          vm.showInEnclosingFolder(tile.path)
        },
      )
      add(MenuEntry.Divider)
      add(
        MenuEntry.Item(
          label = vm.str(R.string.palette_move_to_trash),
          icon = Icons.Outlined.Delete,
          shortcut = "Del",
        ) {
          vm.cleanMovePathsToTrash(listOf(tile.path))
        },
      )
      add(
        MenuEntry.Item(
          label = vm.str(R.string.action_delete_permanently),
          icon = Icons.Outlined.DeleteForever,
          shortcut = "Shift+Del",
        ) {
          vm.cleanRequestPermanentDelete(listOf(tile.path))
        },
      )
    }
    add(MenuEntry.Divider)
    add(
      MenuEntry.Item(
        label = vm.str(R.string.action_copy_path),
        icon = Icons.Outlined.Link,
      ) {
        vm.copyValue(tile.path, vm.str(R.string.copy_label_path))
      },
    )
    add(
      MenuEntry.Item(
        label = vm.str(R.string.action_properties),
        icon = Icons.Outlined.Info,
        shortcut = "Ctrl+I",
      ) {
        controller.selectTreemapTile(tile)
        vm.showProperties(
          listOf(
            com.droid.wayfinder.data.FileEntry(
              path = tile.path,
              name = tile.name,
              isDir = tile.isDir,
              size = tile.bytes,
              modified = tile.modified,
            ),
          ),
        )
      },
    )
  }
}
