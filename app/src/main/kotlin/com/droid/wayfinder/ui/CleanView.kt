// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CopyAll
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FindInPage
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Preview
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SdStorage
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droid.wayfinder.R
import com.droid.wayfinder.data.CleanCategoryId
import com.droid.wayfinder.data.CleanRecommendationCardModel
import com.droid.wayfinder.data.CleanRecommendations
import com.droid.wayfinder.data.DuplicateGroup
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.GooglebookEcosystem
import com.droid.wayfinder.data.ScannedFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal const val CLEAN_VIEW_ROOT_TAG = "wayfinder_clean_view_root"
internal const val CLEAN_START_SCAN_TAG = "wayfinder_clean_start_scan"
internal const val CLEAN_CANCEL_SCAN_TAG = "wayfinder_clean_cancel_scan"
internal const val CLEAN_STALE_RESCAN_TAG = "wayfinder_clean_stale_rescan"
internal const val CLEAN_REVIEW_PRIMARY_ACTION_TAG = "wayfinder_clean_review_primary_action"
internal const val CLEAN_TRASH_CARD_OPEN_TAG = "wayfinder_clean_trash_card_open"
internal const val CLEAN_TRASH_CARD_EMPTY_TAG = "wayfinder_clean_trash_card_empty"
internal const val CLEAN_TRASH_CONFIRM_BUTTON_TAG = "wayfinder_clean_trash_confirm_btn"

@Composable
internal fun CleanView(
  vm: BrowserViewModel,
  s: AppState,
  active: Boolean,
) {
  val controller = vm.cleanController
  val cleanState by controller.state.collectAsStateWithLifecycle()
  val availableLocalRoots =
    remember(s.roots, s.linuxRootPath) {
      s.roots
        .filter {
          FsPath.isLocalFile(it.path) &&
            !GooglebookEcosystem.isLinuxLocation(it.path, it.label, s.linuxRootPath)
        }
        .mapTo(HashSet()) { FsPath.normalize(it.path) }
    }
  val defaultRoot =
    remember(s.roots, s.linuxRootPath) {
      s.primaryRootPath
        ?: s.roots
          .firstOrNull {
            FsPath.isLocalFile(it.path) &&
              !GooglebookEcosystem.isLinuxLocation(it.path, it.label, s.linuxRootPath)
          }
          ?.path
        ?: s.roots.firstOrNull { FsPath.isLocalFile(it.path) }?.path
        ?: ""
    }

  LaunchedEffect(defaultRoot, availableLocalRoots) {
    if (defaultRoot.isNotBlank()) {
      controller.ensureLoaded(defaultRoot, availableLocalRoots)
    }
  }

  LaunchedEffect(active, cleanState.snapshot?.scannedAtMs, cleanState.scanning) {
    if (active && cleanState.snapshot != null && !cleanState.scanning) {
      controller.refreshClock()
      while (true) {
        withContext(Dispatchers.Default) { delay(30_000L) }
        controller.refreshClock()
      }
    }
  }

  val focusCoord = LocalFocusCoordinator.current
  val promptFocusRequester = remember { FocusRequester() }
  val treemapFocusRequester = remember { FocusRequester() }
  val recommendationsFocusRequester = remember { FocusRequester() }
  val reviewFocusRequester = remember { FocusRequester() }
  var pendingEmptyTrashPrompt by remember { mutableStateOf(false) }

  val liveTrashCard = cleanState.report?.cardById(CleanCategoryId.Trash)
  if (pendingEmptyTrashPrompt && liveTrashCard != null && !cleanState.recommendationsStale) {
    AlertDialog(
      onDismissRequest = { pendingEmptyTrashPrompt = false },
      icon = {
        Icon(
          Icons.Outlined.DeleteForever,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.error,
        )
      },
      title = { Text(stringResource(R.string.action_empty_trash)) },
      text = {
        Text(
          icuStringResource(
            R.string.clean_trash_confirm_body_plural,
            liveTrashCard.itemCount,
            formatLocalizedSize(liveTrashCard.reclaimableBytes),
          ),
        )
      },
      confirmButton = {
        TextButton(
          onClick = {
            pendingEmptyTrashPrompt = false
            vm.emptyTrash()
          },
          modifier =
            Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
              .testTag(CLEAN_TRASH_CONFIRM_BUTTON_TAG),
        ) {
          Text(
            text = stringResource(R.string.action_empty_trash),
            color = MaterialTheme.colorScheme.error,
          )
        }
      },
      dismissButton = {
        TextButton(
          onClick = { pendingEmptyTrashPrompt = false },
          modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
        ) {
          Text(stringResource(R.string.action_cancel))
        }
      },
    )
  }

  BackHandler(enabled = active && (cleanState.activeReviewCard != null || cleanState.canZoomOut)) {
    if (!controller.closeCategoryReview()) {
      controller.zoomOut()
    }
  }

  BoxWithConstraints(Modifier.fillMaxSize().testTag(CLEAN_VIEW_ROOT_TAG)) {
    val wideSplit = maxWidth >= 840.dp
    val compact = maxWidth < 600.dp
    val showPreScanPrompt =
      cleanState.snapshot == null && !cleanState.scanning && !cleanState.checkingCache
    val reviewCard = cleanState.activeReviewCard

    val activePrimaryRequester =
      when {
        showPreScanPrompt -> promptFocusRequester
        reviewCard != null -> reviewFocusRequester
        wideSplit || cleanState.compactSection == CleanCompactSection.StorageMap ->
          treemapFocusRequester
        else -> recommendationsFocusRequester
      }

    DisposableEffect(active, activePrimaryRequester) {
      if (active) {
        focusCoord.activeFileListRequester = activePrimaryRequester
      }
      onDispose {
        if (focusCoord.activeFileListRequester === activePrimaryRequester) {
          focusCoord.activeFileListRequester = null
        }
      }
    }
    LaunchedEffect(active, activePrimaryRequester) {
      if (
        active &&
          !focusCoord.nonListZoneFocused &&
          s.dialog == null &&
          !s.addressEditing &&
          !s.paletteOpen &&
          !s.textFocus
      ) {
        withFrameNanos {}
        runCatching { activePrimaryRequester.requestFocus() }
      }
    }

    Column(
      Modifier.fillMaxSize().padding(horizontal = if (compact) 10.dp else 14.dp, vertical = 10.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      CleanStorageOverviewHeader(
        s = s,
        cleanState = cleanState,
        controller = controller,
        defaultRoot = defaultRoot,
        compact = compact,
      )

      if (showPreScanPrompt) {
        CleanScanPromptCard(
          onStartScan = { controller.rescan(defaultRoot) },
          buttonFocusRequester = promptFocusRequester,
          modifier = Modifier.weight(1f).fillMaxWidth(),
        )
      } else if (reviewCard != null) {
        CleanCategoryReviewView(
          vm = vm,
          s = s,
          card = reviewCard,
          cleanState = cleanState,
          controller = controller,
          firstRowRequester = reviewFocusRequester,
          modifier = Modifier.weight(1f).fillMaxWidth(),
        )
      } else if (wideSplit) {
        if (cleanState.mapExpanded) {
          CleanTreemapCard(
            vm = vm,
            s = s,
            cleanState = cleanState,
            controller = controller,
            showExpandButton = true,
            treemapFocusRequester = treemapFocusRequester,
            modifier = Modifier.weight(1f).fillMaxWidth(),
          )
        } else {
          Row(
            Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            CleanTreemapCard(
              vm = vm,
              s = s,
              cleanState = cleanState,
              controller = controller,
              showExpandButton = true,
              treemapFocusRequester = treemapFocusRequester,
              modifier = Modifier.weight(0.57f).fillMaxHeight(),
            )
            CleanRecommendationsColumn(
              cleanState = cleanState,
              controller = controller,
              defaultRoot = defaultRoot,
              onOpenTrash = { vm.navigate(FsPath.TRASH_ROOT) },
              onRequestEmptyTrash = { pendingEmptyTrashPrompt = true },
              modifier = Modifier.weight(0.43f).fillMaxHeight(),
            )
          }
        }
      } else {
        SingleChoiceSegmentedButtonRow(
          modifier = Modifier.fillMaxWidth().trackContentAuxFocus("clean_compact_tabs"),
        ) {
          val recSelected = cleanState.compactSection == CleanCompactSection.Recommendations
          SegmentedButton(
            selected = recSelected,
            onClick = { controller.setCompactSection(CleanCompactSection.Recommendations) },
            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
            modifier =
              Modifier.heightIn(min = 48.dp)
                .focusRing(RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp)),
            label = {
              Text(
                stringResource(R.string.clean_tab_recommendations),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
              )
            },
          )
          val mapSelected = cleanState.compactSection == CleanCompactSection.StorageMap
          SegmentedButton(
            selected = mapSelected,
            onClick = { controller.setCompactSection(CleanCompactSection.StorageMap) },
            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
            modifier =
              Modifier.heightIn(min = 48.dp)
                .focusRing(RoundedCornerShape(topEnd = 24.dp, bottomEnd = 24.dp)),
            label = {
              Text(
                stringResource(R.string.clean_tab_storage_map),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
              )
            },
          )
        }

        if (cleanState.compactSection == CleanCompactSection.StorageMap) {
          CleanTreemapCard(
            vm = vm,
            s = s,
            cleanState = cleanState,
            controller = controller,
            showExpandButton = false,
            treemapFocusRequester = treemapFocusRequester,
            modifier = Modifier.weight(1f).fillMaxWidth(),
          )
        } else {
          CleanRecommendationsColumn(
            cleanState = cleanState,
            controller = controller,
            defaultRoot = defaultRoot,
            onOpenTrash = { vm.navigate(FsPath.TRASH_ROOT) },
            onRequestEmptyTrash = { pendingEmptyTrashPrompt = true },
            firstCardFocusRequester = recommendationsFocusRequester,
            modifier = Modifier.weight(1f).fillMaxWidth(),
          )
        }
      }
    }
  }
}

@Composable
private fun CleanScanPromptCard(
  onStartScan: () -> Unit,
  buttonFocusRequester: FocusRequester,
  modifier: Modifier = Modifier,
) {
  val cs = MaterialTheme.colorScheme
  Surface(
    modifier = modifier.trackContentAuxFocus("clean_scan_prompt"),
    shape = RoundedCornerShape(16.dp),
    color = cs.surfaceContainerLow,
  ) {
    Box(
      Modifier.fillMaxSize().padding(24.dp),
      contentAlignment = Alignment.Center,
    ) {
      Column(
        modifier = Modifier.widthIn(max = 520.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Surface(
          shape = CircleShape,
          color = cs.primaryContainer,
          modifier = Modifier.size(64.dp),
        ) {
          Box(contentAlignment = Alignment.Center) {
            Icon(
              imageVector = Icons.Outlined.CleaningServices,
              contentDescription = null,
              tint = cs.onPrimaryContainer,
              modifier = Modifier.size(30.dp),
            )
          }
        }
        Text(
          text = stringResource(R.string.clean_prompt_title),
          style = MaterialTheme.typography.headlineSmall,
          color = cs.onSurface,
          textAlign = TextAlign.Center,
        )
        Text(
          text = stringResource(R.string.clean_prompt_body),
          style = MaterialTheme.typography.bodyMedium,
          color = cs.onSurfaceVariant,
          textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(4.dp))
        Button(
          onClick = onStartScan,
          modifier =
            Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
              .testTag(CLEAN_START_SCAN_TAG)
              .focusRequester(buttonFocusRequester)
              .focusRing(RoundedCornerShape(24.dp)),
        ) {
          Icon(Icons.Outlined.SdStorage, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(Modifier.width(8.dp))
          Text(
            text = stringResource(R.string.clean_action_start_scan),
            maxLines = 1,
            softWrap = false,
          )
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CleanStorageOverviewHeader(
  s: AppState,
  cleanState: CleanUiState,
  controller: CleanController,
  defaultRoot: String,
  compact: Boolean,
) {
  val cs = MaterialTheme.colorScheme
  val locale = activeLocale()
  val snap = cleanState.snapshot
  val localVolumes =
    remember(s.roots, s.linuxRootPath) {
      s.roots.filter {
        FsPath.isLocalFile(it.path) &&
          !GooglebookEcosystem.isLinuxLocation(it.path, it.label, s.linuxRootPath)
      }
    }

  Surface(
    shape = RoundedCornerShape(16.dp),
    color = cs.surfaceContainerLow,
    modifier = Modifier.fillMaxWidth().trackContentAuxFocus("clean_overview_header"),
  ) {
    Column(
      Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          Icons.Outlined.SdStorage,
          contentDescription = null,
          modifier = Modifier.size(22.dp),
          tint = cs.primary,
        )
        Column(Modifier.weight(1f)) {
          val activeVolLabel =
            localVolumes
              .firstOrNull {
                FsPath.normalize(it.path) == FsPath.normalize(cleanState.rootVolumePath)
              }
              ?.label ?: stringResource(R.string.nav_internal_storage)
          Text(
            text = activeVolLabel,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = cs.onSurface,
          )
          val fallbackSpace = cleanState.uninitializedVolumeSpace
          if (cleanState.scanning) {
            val prog = cleanState.progress
            val sub =
              if (prog != null && prog.filesScanned > 0) {
                stringResource(
                  R.string.clean_scanning_progress_format,
                  formatLocalizedNumber(prog.filesScanned.toLong(), locale),
                  formatLocalizedSize(prog.bytesScanned),
                )
              } else {
                stringResource(R.string.clean_scanning_title)
              }
            Text(
              text = sub,
              style =
                MaterialTheme.typography.bodySmall.merge(TextStyle(fontFeatureSettings = "tnum")),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              color = cs.onSurfaceVariant,
            )
          } else if (snap != null && snap.totalVolumeBytes > 0L) {
            Text(
              text =
                stringResource(
                  R.string.clean_storage_used_of_total,
                  formatLocalizedSize(snap.usedVolumeBytes),
                  formatLocalizedSize(snap.totalVolumeBytes),
                  formatLocalizedSize(snap.freeVolumeBytes),
                ),
              style =
                MaterialTheme.typography.bodySmall.merge(TextStyle(fontFeatureSettings = "tnum")),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              color = cs.onSurfaceVariant,
            )
          } else if (fallbackSpace != null && fallbackSpace.total > 0L) {
            val free = fallbackSpace.free.coerceIn(0L, fallbackSpace.total)
            val used = (fallbackSpace.total - free).coerceAtLeast(0L)
            Text(
              text =
                stringResource(
                  R.string.clean_storage_used_of_total,
                  formatLocalizedSize(used),
                  formatLocalizedSize(fallbackSpace.total),
                  formatLocalizedSize(free),
                ),
              style =
                MaterialTheme.typography.bodySmall.merge(TextStyle(fontFeatureSettings = "tnum")),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              color = cs.onSurfaceVariant,
            )
          }

          if (snap != null && !cleanState.scanning) {
            val elapsedMinutes = (cleanState.scanAgeMs / 60_000L).toInt()
            val elapsedHours = (cleanState.scanAgeMs / 3_600_000L).toInt()
            val lastScannedLabel =
              when {
                elapsedMinutes < 1 -> stringResource(R.string.clean_last_scanned_just_now)
                elapsedHours < 1 ->
                  icuStringResource(R.string.clean_last_scanned_minutes_plural, elapsedMinutes)
                else -> icuStringResource(R.string.clean_last_scanned_hours_plural, elapsedHours)
              }
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
              Icon(
                imageVector =
                  if (cleanState.recommendationsStale) Icons.Outlined.WarningAmber
                  else Icons.Outlined.History,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = if (cleanState.recommendationsStale) cs.tertiary else cs.onSurfaceVariant,
              )
              Text(
                text = lastScannedLabel,
                style =
                  MaterialTheme.typography.labelSmall.merge(
                    TextStyle(fontFeatureSettings = "tnum"),
                  ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (cleanState.recommendationsStale) cs.tertiary else cs.onSurfaceVariant,
              )
            }
          }
        }

        FilterChip(
          selected = cleanState.includeHidden,
          onClick = { controller.setIncludeHidden(!cleanState.includeHidden, defaultRoot) },
          enabled = !cleanState.checkingCache,
          // Material 3's default FilterChip elevation applies 1.dp shadowElevation on hover,
          // causing HWUI's opaque-occluder shadow cutout to draw an inner rectangle artifact.
          elevation = null,
          modifier = Modifier.heightIn(min = 48.dp).focusRing(RoundedCornerShape(12.dp)),
          label = {
            Text(
              stringResource(R.string.clean_include_hidden),
              maxLines = 1,
              softWrap = false,
            )
          },
        )

        if (cleanState.scanning) {
          OutlinedButton(
            onClick = { controller.cancelScan() },
            modifier =
              Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .testTag(CLEAN_CANCEL_SCAN_TAG)
                .focusRing(RoundedCornerShape(24.dp)),
          ) {
            Icon(Icons.Outlined.Close, contentDescription = null, modifier = Modifier.size(18.dp))
            if (!compact) {
              Spacer(Modifier.width(6.dp))
            }
            Text(
              text = stringResource(R.string.clean_action_cancel_scan),
              maxLines = 1,
              softWrap = false,
            )
          }
        } else {
          val rescanLabel = stringResource(R.string.clean_rescan)
          ActionTooltip(rescanLabel) {
            IconButton(
              onClick = { controller.rescan(defaultRoot) },
              enabled = !cleanState.checkingCache,
              modifier = Modifier.size(48.dp).focusRing(CircleShape),
            ) {
              Icon(
                Icons.Outlined.Refresh,
                contentDescription = rescanLabel,
                modifier = Modifier.size(20.dp),
              )
            }
          }
        }
      }

      if (localVolumes.size > 1) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          items(localVolumes, key = { it.path }) { vol ->
            val selected = FsPath.normalize(vol.path) == FsPath.normalize(cleanState.rootVolumePath)
            FilterChip(
              selected = selected,
              onClick = { controller.selectVolume(vol.path) },
              elevation = null,
              modifier = Modifier.heightIn(min = 48.dp).focusRing(RoundedCornerShape(12.dp)),
              label = { Text(vol.label, maxLines = 1, softWrap = false) },
            )
          }
        }
      }

      val uninitSpace = cleanState.uninitializedVolumeSpace
      if (cleanState.scanning || cleanState.checkingCache) {
        LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
      } else if (snap != null && snap.totalVolumeBytes > 0L) {
        val totalF = snap.totalVolumeBytes.toFloat().coerceAtLeast(1f)
        val filesFrac = (snap.scannedBytes.toFloat() / totalF).coerceIn(0f, 1f)
        val sysFrac = (snap.systemAndOtherBytes.toFloat() / totalF).coerceIn(0f, 1f - filesFrac)
        val freeFrac = (1f - filesFrac - sysFrac).coerceAtLeast(0f)

        Row(
          Modifier.fillMaxWidth()
            .height(10.dp)
            .clip(CircleShape)
            .background(cs.surfaceContainerHighest),
        ) {
          if (filesFrac > 0.002f) {
            Box(Modifier.weight(filesFrac).fillMaxHeight().background(cs.primary))
          }
          if (sysFrac > 0.002f) {
            Box(
              Modifier.weight(sysFrac).fillMaxHeight().background(cs.tertiary.copy(alpha = 0.72f)),
            )
          }
          if (freeFrac > 0.002f) {
            Box(Modifier.weight(freeFrac).fillMaxHeight())
          }
        }

        if (!compact) {
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            StorageLegendDot(
              color = cs.primary,
              text =
                stringResource(
                  R.string.clean_segment_files,
                  formatLocalizedSize(snap.scannedBytes),
                ),
            )
            StorageLegendDot(
              color = cs.tertiary.copy(alpha = 0.72f),
              text =
                stringResource(
                  R.string.clean_segment_system,
                  formatLocalizedSize(snap.systemAndOtherBytes),
                ),
            )
            StorageLegendDot(
              color = cs.surfaceContainerHighest,
              text =
                stringResource(
                  R.string.clean_segment_free,
                  formatLocalizedSize(snap.freeVolumeBytes),
                ),
            )
          }
        }
      } else if (uninitSpace != null && uninitSpace.total > 0L) {
        val totalF = uninitSpace.total.toFloat().coerceAtLeast(1f)
        val free = uninitSpace.free.coerceIn(0L, uninitSpace.total)
        val used = (uninitSpace.total - free).coerceAtLeast(0L)
        val usedFrac = (used.toFloat() / totalF).coerceIn(0f, 1f)
        val freeFrac = (1f - usedFrac).coerceAtLeast(0f)

        Row(
          Modifier.fillMaxWidth()
            .height(10.dp)
            .clip(CircleShape)
            .background(cs.surfaceContainerHighest),
        ) {
          if (usedFrac > 0.002f) {
            Box(
              Modifier.weight(usedFrac).fillMaxHeight().background(cs.primary.copy(alpha = 0.75f)),
            )
          }
          if (freeFrac > 0.002f) {
            Box(Modifier.weight(freeFrac).fillMaxHeight())
          }
        }
      }
    }
  }
}

@Composable
private fun StorageLegendDot(color: Color, text: String) {
  val cs = MaterialTheme.colorScheme
  Row(
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Box(Modifier.size(9.dp).clip(CircleShape).background(color))
    Text(
      text = text,
      style = MaterialTheme.typography.labelMedium.merge(TextStyle(fontFeatureSettings = "tnum")),
      color = cs.onSurfaceVariant,
      maxLines = 1,
      softWrap = false,
    )
  }
}

@Composable
private fun CleanRecommendationsColumn(
  cleanState: CleanUiState,
  controller: CleanController,
  defaultRoot: String,
  onOpenTrash: () -> Unit,
  onRequestEmptyTrash: () -> Unit,
  modifier: Modifier = Modifier,
  firstCardFocusRequester: FocusRequester? = null,
) {
  val cs = MaterialTheme.colorScheme
  val report = cleanState.report
  val listState = rememberLazyListState()
  val stalePaused = cleanState.recommendationsStale && !cleanState.scanning

  Surface(
    modifier = modifier.trackContentAuxFocus("clean_recommendations_col"),
    shape = RoundedCornerShape(16.dp),
    color = cs.surfaceContainerLow,
  ) {
    Column(
      Modifier.fillMaxSize().padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Column(Modifier.fillMaxWidth()) {
        Text(
          text = stringResource(R.string.clean_tab_recommendations),
          style = MaterialTheme.typography.titleMedium,
          color = cs.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        if (!stalePaused) {
          val subtitle =
            when {
              cleanState.scanning && report == null -> stringResource(R.string.clean_scanning_title)
              report != null && report.totalUniqueReclaimableBytes > 0L ->
                stringResource(
                  R.string.clean_reclaimable_summary_format,
                  formatLocalizedSize(report.totalUniqueReclaimableBytes),
                )
              else -> stringResource(R.string.clean_all_tidy_subtitle)
            }
          Text(
            text = subtitle,
            style =
              MaterialTheme.typography.bodySmall.merge(TextStyle(fontFeatureSettings = "tnum")),
            color =
              if (report != null && report.totalUniqueReclaimableBytes > 0L) cs.primary
              else cs.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }

      if (stalePaused) {
        Box(
          Modifier.weight(1f).fillMaxWidth(),
          contentAlignment = Alignment.Center,
        ) {
          Surface(
            shape = RoundedCornerShape(14.dp),
            color = cs.surfaceContainerLowest,
            modifier = Modifier.fillMaxWidth(),
          ) {
            Column(
              Modifier.fillMaxWidth().padding(18.dp),
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              Surface(
                shape = CircleShape,
                color = cs.tertiaryContainer,
                modifier = Modifier.size(48.dp),
              ) {
                Box(contentAlignment = Alignment.Center) {
                  Icon(
                    imageVector = Icons.Outlined.History,
                    contentDescription = null,
                    tint = cs.onTertiaryContainer,
                    modifier = Modifier.size(24.dp),
                  )
                }
              }
              Text(
                text = stringResource(R.string.clean_stale_recommendations_title),
                style = MaterialTheme.typography.titleSmall,
                color = cs.onSurface,
                textAlign = TextAlign.Center,
              )
              Text(
                text = stringResource(R.string.clean_stale_recommendations_body),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
              )
              FilledTonalButton(
                onClick = { controller.rescan(defaultRoot) },
                modifier =
                  Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .testTag(CLEAN_STALE_RESCAN_TAG)
                    .then(
                      if (firstCardFocusRequester != null)
                        Modifier.focusRequester(firstCardFocusRequester)
                      else Modifier,
                    )
                    .focusRing(RoundedCornerShape(24.dp)),
              ) {
                Icon(
                  Icons.Outlined.Refresh,
                  contentDescription = null,
                  modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                  text = stringResource(R.string.clean_rescan),
                  maxLines = 1,
                  softWrap = false,
                )
              }
            }
          }
        }
      } else {
        Box(Modifier.weight(1f).fillMaxWidth()) {
          val launchContext = LocalContext.current
          val cards = report?.cards.orEmpty()
          LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            items(cards.size, key = { idx -> cards[idx].id.name }) { idx ->
              val card = cards[idx]
              CleanRecommendationCard(
                card = card,
                buttonFocusRequester = if (idx == 0) firstCardFocusRequester else null,
                onReview = { controller.openCategoryReview(card.id, launchContext) },
                onOpenTrash = onOpenTrash,
                onRequestEmptyTrash = onRequestEmptyTrash,
              )
            }
          }
          LazyListScrollbar(listState, Modifier.align(Alignment.CenterEnd))
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CleanRecommendationCard(
  card: CleanRecommendationCardModel,
  buttonFocusRequester: FocusRequester?,
  onReview: () -> Unit,
  onOpenTrash: () -> Unit = {},
  onRequestEmptyTrash: () -> Unit = {},
) {
  val cs = MaterialTheme.colorScheme
  Surface(
    shape = RoundedCornerShape(14.dp),
    color = cs.surfaceContainerLowest,
    modifier = Modifier.fillMaxWidth(),
  ) {
    Column(
      Modifier.fillMaxWidth().padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Surface(
          shape = RoundedCornerShape(12.dp),
          color = cs.secondaryContainer,
          modifier = Modifier.size(40.dp),
        ) {
          Box(contentAlignment = Alignment.Center) {
            Icon(
              imageVector = card.id.icon(),
              contentDescription = null,
              tint = cs.onSecondaryContainer,
              modifier = Modifier.size(20.dp),
            )
          }
        }
        Column(Modifier.weight(1f)) {
          Text(
            text = card.id.localizedTitle(),
            style = MaterialTheme.typography.titleSmall,
            color = cs.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          if (!card.isSystemActionOnly) {
            Text(
              text =
                "${formatLocalizedSize(card.reclaimableBytes)} · ${icuStringResource(R.string.item_count_plural, card.itemCount)}",
              style =
                MaterialTheme.typography.labelLarge.merge(TextStyle(fontFeatureSettings = "tnum")),
              color = cs.primary,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
      }

      Text(
        text = card.id.localizedDescription(),
        style = MaterialTheme.typography.bodySmall,
        color = cs.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )

      // Preview up to 3 top file names right on the card (Files by Google preview strip)
      val previewFiles =
        remember(card) {
          if (card.id == CleanCategoryId.DuplicateFiles) {
            card.duplicateGroups.take(3).map { it.original }
          } else {
            card.files.take(3)
          }
        }
      if (previewFiles.isNotEmpty()) {
        Row(
          Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          previewFiles.forEach { f ->
            Row(
              Modifier.weight(1f, fill = false)
                .clip(RoundedCornerShape(8.dp))
                .background(cs.surfaceContainerLow)
                .padding(horizontal = 8.dp, vertical = 4.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
              Icon(f.kind.icon(), null, Modifier.size(14.dp), tint = f.kind.tint())
              Text(
                text = f.name,
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        }
      }

      FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        if (card.id == CleanCategoryId.Trash) {
          OutlinedButton(
            onClick = onOpenTrash,
            modifier =
              Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .testTag(CLEAN_TRASH_CARD_OPEN_TAG)
                .focusRing(RoundedCornerShape(24.dp)),
          ) {
            Text(
              text = stringResource(R.string.clean_action_open_trash),
              maxLines = 1,
              softWrap = false,
              overflow = TextOverflow.Ellipsis,
            )
          }
          FilledTonalButton(
            onClick = onRequestEmptyTrash,
            modifier =
              Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .testTag(CLEAN_TRASH_CARD_EMPTY_TAG)
                .then(
                  if (buttonFocusRequester != null) Modifier.focusRequester(buttonFocusRequester)
                  else Modifier,
                )
                .focusRing(RoundedCornerShape(24.dp)),
          ) {
            Icon(
              Icons.Outlined.DeleteForever,
              contentDescription = null,
              modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
              text = stringResource(R.string.action_empty_trash),
              maxLines = 1,
              softWrap = false,
              overflow = TextOverflow.Ellipsis,
            )
          }
        } else {
          val btnLabel =
            stringResource(
              if (card.isSystemActionOnly) R.string.clean_action_open_unused_apps
              else R.string.clean_action_review,
            )
          FilledTonalButton(
            onClick = onReview,
            modifier =
              Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .then(
                  if (buttonFocusRequester != null) Modifier.focusRequester(buttonFocusRequester)
                  else Modifier,
                )
                .focusRing(RoundedCornerShape(24.dp)),
          ) {
            Text(
              text = btnLabel,
              maxLines = 1,
              softWrap = false,
              overflow = TextOverflow.Ellipsis,
            )
            if (card.isSystemActionOnly) {
              Spacer(Modifier.width(6.dp))
              Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, Modifier.size(16.dp))
            }
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CleanCategoryReviewView(
  vm: BrowserViewModel,
  s: AppState,
  card: CleanRecommendationCardModel,
  cleanState: CleanUiState,
  controller: CleanController,
  firstRowRequester: FocusRequester,
  modifier: Modifier = Modifier,
) {
  val cs = MaterialTheme.colorScheme
  val menu = LocalMenu.current
  val listState = rememberLazyListState()
  val selectedBytes = cleanState.activeReviewSelectedBytes
  val hasSelectableItems =
    if (card.id == CleanCategoryId.DuplicateFiles) {
      card.duplicateGroups.isNotEmpty()
    } else {
      card.files.isNotEmpty()
    }
  val hasNoMatchingItems =
    when (card.id) {
      CleanCategoryId.DuplicateFiles -> card.duplicateGroups.isEmpty()
      CleanCategoryId.JunkFiles ->
        card.files.isEmpty() &&
          card.includesAppCacheBytes <= 0L &&
          card.includesTrashCount <= 0 &&
          card.includesTrashBytes <= 0L
      else -> card.files.isEmpty()
    }

  Surface(
    modifier = modifier.trackContentAuxFocus("clean_category_review"),
    shape = RoundedCornerShape(16.dp),
    color = cs.surfaceContainerLow,
  ) {
    Column(
      Modifier.fillMaxSize().padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      // Top bar: Back button + Category title + Select All / Select Duplicates / Clear
      Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        val backDesc = stringResource(R.string.action_back)
        ActionTooltip(backDesc) {
          IconButton(
            onClick = { controller.closeCategoryReview() },
            modifier =
              Modifier.size(48.dp).focusRequester(firstRowRequester).focusRing(CircleShape),
          ) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = backDesc)
          }
        }
        Column(Modifier.weight(1f)) {
          Text(
            text = card.id.localizedTitle(),
            style = MaterialTheme.typography.titleMedium,
            color = cs.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text =
              "${formatLocalizedSize(card.reclaimableBytes)} · ${icuStringResource(R.string.item_count_plural, card.itemCount)}",
            style =
              MaterialTheme.typography.bodySmall.merge(TextStyle(fontFeatureSettings = "tnum")),
            color = cs.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }

        val selectBtnLabel =
          stringResource(
            if (card.id == CleanCategoryId.DuplicateFiles) R.string.clean_dup_select_copies
            else R.string.action_select_all,
          )
        OutlinedButton(
          onClick = { controller.selectAllReviewPaths() },
          enabled = hasSelectableItems,
          modifier =
            Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
              .focusRing(RoundedCornerShape(24.dp)),
        ) {
          Text(selectBtnLabel, maxLines = 1, softWrap = false)
        }
        if (
          cleanState.reviewSelectedPaths.isNotEmpty() ||
            cleanState.reviewIncludeAppCache ||
            cleanState.reviewIncludeTrash
        ) {
          OutlinedButton(
            onClick = { controller.clearReviewSelection() },
            modifier =
              Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .focusRing(RoundedCornerShape(24.dp)),
          ) {
            Text(stringResource(R.string.palette_clear_selection), maxLines = 1, softWrap = false)
          }
        }
      }

      // Category-specific threshold filter chips (Screenshots age, Downloads age, Large Files
      // threshold)
      CategoryThresholdFilterRow(card.id, cleanState.filterOptions, controller)

      // Safety warning if user manually checks every copy (including Original) in a duplicate group
      if (card.id == CleanCategoryId.DuplicateFiles) {
        val unsafeGroupCount =
          remember(card.duplicateGroups, cleanState.reviewSelectedPaths) {
            CleanRecommendations.countGroupsWithAllCopiesSelected(
              card.duplicateGroups,
              cleanState.reviewSelectedPaths,
            )
          }
        if (unsafeGroupCount > 0) {
          Surface(
            shape = RoundedCornerShape(12.dp),
            color = cs.errorContainer,
            modifier = Modifier.fillMaxWidth(),
          ) {
            Row(
              Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Icon(
                Icons.Outlined.WarningAmber,
                null,
                tint = cs.onErrorContainer,
                modifier = Modifier.size(20.dp),
              )
              Text(
                text =
                  icuStringResource(
                    R.string.clean_dup_all_selected_warning_plural,
                    unsafeGroupCount,
                  ),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onErrorContainer,
                modifier = Modifier.weight(1f),
              )
            }
          }
        }
      }

      // Scrollable checklist of files (or clean empty state when a strict filter chip matches 0
      // files)
      Box(Modifier.weight(1f).fillMaxWidth()) {
        if (hasNoMatchingItems) {
          Column(
            modifier = Modifier.align(Alignment.Center).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(
              imageVector = card.id.icon(),
              contentDescription = null,
              tint = cs.onSurfaceVariant,
              modifier = Modifier.size(32.dp),
            )
            Text(
              text = stringResource(R.string.clean_filter_empty_title),
              style = MaterialTheme.typography.bodyLarge,
              color = cs.onSurfaceVariant,
              textAlign = TextAlign.Center,
            )
          }
        } else {
          LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            if (card.id == CleanCategoryId.JunkFiles) {
              if (card.includesAppCacheBytes > 0L) {
                item(key = "__app_cache__") {
                  SpecialJunkToggleRow(
                    title = stringResource(R.string.clean_junk_app_cache_row),
                    sizeText = formatLocalizedSize(card.includesAppCacheBytes),
                    checked = cleanState.reviewIncludeAppCache,
                    onToggle = { controller.setReviewIncludeAppCache(it) },
                  )
                }
              }
              if (card.includesTrashCount > 0 || card.includesTrashBytes > 0L) {
                item(key = "__trash_bin__") {
                  SpecialJunkToggleRow(
                    title =
                      icuStringResource(
                        R.string.clean_junk_trash_row_plural,
                        card.includesTrashCount,
                      ),
                    sizeText = formatLocalizedSize(card.includesTrashBytes),
                    checked = cleanState.reviewIncludeTrash,
                    onToggle = { controller.setReviewIncludeTrash(it) },
                  )
                }
              }
            }

            if (card.id == CleanCategoryId.DuplicateFiles) {
              items(card.duplicateGroups, key = { "dup_${it.sha256}_${it.original.path}" }) { group
                ->
                DuplicateGroupCard(
                  vm = vm,
                  s = s,
                  group = group,
                  selectedPaths = cleanState.reviewSelectedPaths,
                  onTogglePath = { controller.toggleReviewPath(it) },
                  onContextMenu = { offset, file ->
                    menu.show(offset, buildCleanReviewFileMenu(vm, file))
                  },
                )
              }
            } else {
              items(card.files, key = { it.path }) { file ->
                ReviewFileRow(
                  vm = vm,
                  s = s,
                  file = file,
                  isOriginalBadge = false,
                  checked = file.path in cleanState.reviewSelectedPaths,
                  onToggle = { controller.toggleReviewPath(file.path) },
                  onContextMenu = { offset ->
                    menu.show(offset, buildCleanReviewFileMenu(vm, file))
                  },
                )
              }
            }
          }
          LazyListScrollbar(listState, Modifier.align(Alignment.CenterEnd))
        }
      }

      HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.6f))

      // Bottom action bar: Move X to Trash (reversible via Undo) + Delete permanently
      FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        val selectedFilePaths =
          remember(cleanState.reviewSelectedPaths) {
            cleanState.reviewSelectedPaths.toList()
          }
        val hasSpecialJunk =
          card.id == CleanCategoryId.JunkFiles &&
            (cleanState.reviewIncludeAppCache || cleanState.reviewIncludeTrash)
        val canAct = selectedFilePaths.isNotEmpty() || hasSpecialJunk

        if (selectedFilePaths.isNotEmpty()) {
          OutlinedButton(
            onClick = { vm.cleanRequestPermanentDelete(selectedFilePaths, fromReview = true) },
            modifier =
              Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .focusRing(RoundedCornerShape(24.dp)),
          ) {
            Icon(Icons.Outlined.DeleteForever, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.action_delete_permanently), maxLines = 1, softWrap = false)
          }
        }

        val primaryLabel =
          if (card.id == CleanCategoryId.JunkFiles && hasSpecialJunk) {
            stringResource(R.string.clean_clean_size_now, formatLocalizedSize(selectedBytes))
          } else {
            stringResource(R.string.clean_move_size_to_trash, formatLocalizedSize(selectedBytes))
          }

        Button(
          onClick = {
            vm.executeCleanReviewAction(
              pathsToTrash = selectedFilePaths,
              clearAppCache =
                card.id == CleanCategoryId.JunkFiles && cleanState.reviewIncludeAppCache,
              emptyTrash = false,
            )
          },
          enabled = canAct,
          modifier =
            Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
              .testTag(CLEAN_REVIEW_PRIMARY_ACTION_TAG)
              .focusRing(RoundedCornerShape(24.dp)),
        ) {
          Icon(Icons.Outlined.Delete, null, Modifier.size(18.dp))
          Spacer(Modifier.width(6.dp))
          Text(primaryLabel, maxLines = 1, softWrap = false)
        }
      }
    }
  }
}

@Composable
private fun CategoryThresholdFilterRow(
  categoryId: CleanCategoryId,
  options: com.droid.wayfinder.data.CleanFilterOptions,
  controller: CleanController,
) {
  when (categoryId) {
    CleanCategoryId.OldScreenshots -> {
      Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        val choices =
          listOf(
            30 to R.string.clean_filter_older_30d,
            90 to R.string.clean_filter_older_90d,
            0 to R.string.clean_filter_all_ages,
          )
        choices.forEach { (days, labelRes) ->
          FilterChip(
            selected = options.screenshotMinAgeDays == days,
            onClick = { controller.updateFilterOptions { it.copy(screenshotMinAgeDays = days) } },
            elevation = null,
            modifier = Modifier.heightIn(min = 48.dp).focusRing(RoundedCornerShape(12.dp)),
            label = { Text(stringResource(labelRes), maxLines = 1, softWrap = false) },
          )
        }
      }
    }
    CleanCategoryId.OldDownloads -> {
      Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        val choices =
          listOf(
            30 to R.string.clean_filter_older_30d,
            90 to R.string.clean_filter_older_90d,
          )
        choices.forEach { (days, labelRes) ->
          FilterChip(
            selected = options.downloadMinAgeDays == days,
            onClick = { controller.updateFilterOptions { it.copy(downloadMinAgeDays = days) } },
            elevation = null,
            modifier = Modifier.heightIn(min = 48.dp).focusRing(RoundedCornerShape(12.dp)),
            label = { Text(stringResource(labelRes), maxLines = 1, softWrap = false) },
          )
        }
      }
    }
    CleanCategoryId.LargeFiles -> {
      Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        val thresholds = listOf(50_000_000L, 100_000_000L, 500_000_000L)
        thresholds.forEach { minBytes ->
          FilterChip(
            selected = options.largeFileMinBytes == minBytes,
            onClick = { controller.updateFilterOptions { it.copy(largeFileMinBytes = minBytes) } },
            elevation = null,
            modifier = Modifier.heightIn(min = 48.dp).focusRing(RoundedCornerShape(12.dp)),
            label = {
              Text(
                stringResource(
                  R.string.clean_filter_size_min_format,
                  formatLocalizedSize(minBytes),
                ),
                maxLines = 1,
                softWrap = false,
              )
            },
          )
        }
      }
    }
    else -> Unit
  }
}

@Composable
private fun SpecialJunkToggleRow(
  title: String,
  sizeText: String,
  checked: Boolean,
  onToggle: (Boolean) -> Unit,
) {
  val cs = MaterialTheme.colorScheme
  Surface(
    shape = RoundedCornerShape(12.dp),
    color = cs.surfaceContainerLowest,
    modifier = Modifier.fillMaxWidth(),
  ) {
    Row(
      Modifier.fillMaxWidth()
        .heightIn(min = 52.dp)
        .clip(RoundedCornerShape(12.dp))
        .toggleable(value = checked, role = Role.Checkbox, onValueChange = onToggle)
        .focusRing(RoundedCornerShape(12.dp))
        .padding(horizontal = 12.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Checkbox(checked = checked, onCheckedChange = null)
      Icon(
        Icons.Outlined.CleaningServices,
        null,
        tint = cs.primary,
        modifier = Modifier.size(20.dp),
      )
      Text(
        text = title,
        style = MaterialTheme.typography.bodyMedium,
        color = cs.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      Text(
        text = sizeText,
        style = MaterialTheme.typography.labelLarge.merge(TextStyle(fontFeatureSettings = "tnum")),
        color = cs.onSurfaceVariant,
        maxLines = 1,
        softWrap = false,
      )
    }
  }
}

@Composable
private fun DuplicateGroupCard(
  vm: BrowserViewModel,
  s: AppState,
  group: DuplicateGroup,
  selectedPaths: Set<String>,
  onTogglePath: (String) -> Unit,
  onContextMenu: (androidx.compose.ui.geometry.Offset, ScannedFile) -> Unit,
) {
  val cs = MaterialTheme.colorScheme
  Surface(
    shape = RoundedCornerShape(14.dp),
    color = cs.surfaceContainerLowest,
    modifier = Modifier.fillMaxWidth(),
  ) {
    Column(
      Modifier.fillMaxWidth().padding(10.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      ReviewFileRow(
        vm = vm,
        s = s,
        file = group.original,
        isOriginalBadge = true,
        checked = group.original.path in selectedPaths,
        onToggle = { onTogglePath(group.original.path) },
        onContextMenu = { onContextMenu(it, group.original) },
      )
      group.copies.forEach { copy ->
        ReviewFileRow(
          vm = vm,
          s = s,
          file = copy,
          isOriginalBadge = false,
          checked = copy.path in selectedPaths,
          onToggle = { onTogglePath(copy.path) },
          onContextMenu = { onContextMenu(it, copy) },
        )
      }
    }
  }
}

@Composable
private fun ReviewFileRow(
  vm: BrowserViewModel,
  s: AppState,
  file: ScannedFile,
  isOriginalBadge: Boolean,
  checked: Boolean,
  onToggle: () -> Unit,
  onContextMenu: (androidx.compose.ui.geometry.Offset) -> Unit,
) {
  val cs = MaterialTheme.colorScheme
  val locale = activeLocale()

  Row(
    Modifier.fillMaxWidth()
      .heightIn(min = 52.dp)
      .clip(RoundedCornerShape(12.dp))
      .background(
        if (checked) cs.secondaryContainer.copy(alpha = 0.55f) else cs.surfaceContainerLowest,
      )
      .keyboardFocusableItem(
        shape = RoundedCornerShape(12.dp),
        onActivate = { _, _ -> onToggle() },
        onContextMenu = onContextMenu,
      )
      .mouseGestures(
        key = file.path,
        role = Role.Checkbox,
        selected = checked,
        onClickLabel = file.name,
        onClick = { _, _, _ -> onToggle() },
        onSecondary = onContextMenu,
        onLongPress = onContextMenu,
      )
      .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Checkbox(checked = checked, onCheckedChange = null)
    Icon(file.kind.icon(), null, Modifier.size(22.dp), tint = file.kind.tint())

    Column(Modifier.weight(1f)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Text(
          text = file.name,
          style = MaterialTheme.typography.bodyMedium,
          fontWeight = if (isOriginalBadge) FontWeight.SemiBold else FontWeight.Normal,
          color = cs.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f, fill = false),
        )
        if (isOriginalBadge) {
          Surface(
            shape = RoundedCornerShape(6.dp),
            color = cs.tertiaryContainer,
          ) {
            Text(
              text = stringResource(R.string.clean_dup_original_badge),
              style = MaterialTheme.typography.labelSmall,
              color = cs.onTertiaryContainer,
              maxLines = 1,
              softWrap = false,
              modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
          }
        }
      }
      val folderLabel = s.displayPath(file.parentPath, " / ")
      val dateStr = if (file.modified > 0L) " · ${formatDate(file.modified, locale)}" else ""
      Text(
        text = folderLabel + dateStr,
        style = MaterialTheme.typography.bodySmall,
        color = cs.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }

    Text(
      text = formatLocalizedSize(file.size),
      style = MaterialTheme.typography.labelLarge.merge(TextStyle(fontFeatureSettings = "tnum")),
      color = cs.onSurfaceVariant,
      maxLines = 1,
      softWrap = false,
    )

    val previewTip = stringResource(R.string.action_quick_look)
    ActionTooltip(previewTip) {
      IconButton(
        onClick = { vm.previewPathInQuickLook(file.path) },
        modifier = Modifier.size(48.dp).focusRing(CircleShape),
      ) {
        Icon(
          Icons.Outlined.Preview,
          contentDescription = previewTip,
          modifier = Modifier.size(18.dp),
        )
      }
    }
    val revealTip = stringResource(R.string.action_show_in_enclosing_folder)
    ActionTooltip(revealTip) {
      IconButton(
        onClick = { vm.showInEnclosingFolder(file.path) },
        modifier = Modifier.size(48.dp).focusRing(CircleShape),
      ) {
        Icon(
          Icons.Outlined.FindInPage,
          contentDescription = revealTip,
          modifier = Modifier.size(18.dp),
        )
      }
    }
  }
}

private fun buildCleanReviewFileMenu(
  vm: BrowserViewModel,
  file: ScannedFile,
): List<MenuEntry> {
  val entry = file.toFileEntry()
  return listOf(
    MenuEntry.Item(
      label = vm.str(R.string.action_open),
      icon = file.kind.icon(),
    ) {
      vm.openCleanItem(entry)
    },
    MenuEntry.Item(
      label = vm.str(R.string.action_quick_look),
      icon = Icons.Outlined.Preview,
      shortcut = "Space",
    ) {
      vm.previewPathInQuickLook(file.path)
    },
    MenuEntry.Item(
      label = vm.str(R.string.action_show_in_enclosing_folder),
      icon = Icons.Outlined.FindInPage,
    ) {
      vm.showInEnclosingFolder(file.path)
    },
    MenuEntry.Divider,
    MenuEntry.Item(
      label = vm.str(R.string.palette_move_to_trash),
      icon = Icons.Outlined.Delete,
    ) {
      vm.cleanMovePathsToTrash(listOf(file.path), fromReview = true)
    },
    MenuEntry.Item(
      label = vm.str(R.string.action_delete_permanently),
      icon = Icons.Outlined.DeleteForever,
    ) {
      vm.cleanRequestPermanentDelete(listOf(file.path), fromReview = true)
    },
    MenuEntry.Divider,
    MenuEntry.Item(
      label = vm.str(R.string.action_copy_path),
      icon = Icons.Outlined.Link,
    ) {
      vm.copyValue(file.path, vm.str(R.string.copy_label_path))
    },
    MenuEntry.Item(
      label = vm.str(R.string.action_properties),
      icon = Icons.Outlined.Info,
    ) {
      vm.showProperties(listOf(entry))
    },
  )
}

private fun CleanCategoryId.icon(): ImageVector =
  when (this) {
    CleanCategoryId.Trash -> Icons.Outlined.Delete
    CleanCategoryId.JunkFiles -> Icons.Outlined.CleaningServices
    CleanCategoryId.DuplicateFiles -> Icons.Outlined.CopyAll
    CleanCategoryId.OldScreenshots -> Icons.Outlined.Image
    CleanCategoryId.LargeFiles -> Icons.Outlined.Movie
    CleanCategoryId.OldDownloads -> Icons.Outlined.Download
    CleanCategoryId.DownloadedApks -> Icons.Outlined.Android
    CleanCategoryId.UnusedApps -> Icons.Outlined.Apps
  }

@Composable
private fun CleanCategoryId.localizedTitle(): String =
  stringResource(
    when (this) {
      CleanCategoryId.Trash -> R.string.clean_cat_trash_title
      CleanCategoryId.JunkFiles -> R.string.clean_cat_junk_title
      CleanCategoryId.DuplicateFiles -> R.string.clean_cat_duplicates_title
      CleanCategoryId.OldScreenshots -> R.string.clean_cat_screenshots_title
      CleanCategoryId.LargeFiles -> R.string.clean_cat_large_title
      CleanCategoryId.OldDownloads -> R.string.clean_cat_downloads_title
      CleanCategoryId.DownloadedApks -> R.string.clean_cat_apks_title
      CleanCategoryId.UnusedApps -> R.string.clean_cat_unused_apps_title
    },
  )

@Composable
private fun CleanCategoryId.localizedDescription(): String =
  stringResource(
    when (this) {
      CleanCategoryId.Trash -> R.string.clean_cat_trash_desc
      CleanCategoryId.JunkFiles -> R.string.clean_cat_junk_desc
      CleanCategoryId.DuplicateFiles -> R.string.clean_cat_duplicates_desc
      CleanCategoryId.OldScreenshots -> R.string.clean_cat_screenshots_desc
      CleanCategoryId.LargeFiles -> R.string.clean_cat_large_desc
      CleanCategoryId.OldDownloads -> R.string.clean_cat_downloads_desc
      CleanCategoryId.DownloadedApks -> R.string.clean_cat_apks_desc
      CleanCategoryId.UnusedApps -> R.string.clean_cat_unused_apps_desc
    },
  )
