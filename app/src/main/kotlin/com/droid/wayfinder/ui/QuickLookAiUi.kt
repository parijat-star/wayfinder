// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Subject
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.Event
import androidx.compose.material.icons.outlined.ImageSearch
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextGeometricTransform
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.droid.wayfinder.R
import com.droid.wayfinder.data.EntityShortcutTarget
import com.droid.wayfinder.data.ExtractedEntityKind
import com.droid.wayfinder.data.ExtractedEntityShortcut
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.OcrSpatialLayout

@Composable
internal fun SyncQuickLookAiEntry(vm: BrowserViewModel, entry: FileEntry?) {
  LaunchedEffect(vm.quickLookAi, entry?.path, entry?.size, entry?.modified) {
    vm.quickLookAi.onEntryChanged(entry)
  }
}

/**
 * Confirmation warning dialog shown before automatically batch-renaming multiple images with AI.
 * Hosted via [QuickLook] (mounted unconditionally in [AppRoot]) so no changes to `AppState` or
 * `Dialogs` are needed.
 */
@Composable
internal fun QuickLookBatchAiRenameConfirmDialog(vm: BrowserViewModel) {
  val aiState by vm.quickLookAi.state.collectAsState()
  val pending = aiState.pendingBatchRename ?: return
  if (!aiState.aiFeaturesEnabled) return

  val cs = MaterialTheme.colorScheme
  val count = pending.items.size
  val isLargeBatch = count > QuickLookAiController.LARGE_BATCH_QUOTA_WARNING_THRESHOLD
  val confirmLabel =
    stringResource(
      if (pending.needsModelDownload) {
        R.string.quicklook_ai_batch_rename_download_confirm
      } else {
        R.string.quicklook_ai_batch_rename_confirm
      },
    )

  AlertDialog(
    onDismissRequest = vm::dismissBatchAiRenamePrompt,
    icon = {
      Icon(
        imageVector = Icons.Outlined.AutoAwesome,
        contentDescription = null,
        tint = cs.primary,
      )
    },
    title = {
      Text(icuStringResource(R.string.quicklook_ai_batch_rename_dialog_title_plural, count))
    },
    text = {
      Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Text(
          text = stringResource(R.string.quicklook_ai_batch_rename_warning_body),
          style = MaterialTheme.typography.bodyMedium,
          color = cs.onSurfaceVariant,
        )
        if (isLargeBatch) {
          Surface(
            shape = RoundedCornerShape(12.dp),
            color = cs.secondaryContainer,
          ) {
            Text(
              text = stringResource(R.string.quicklook_ai_batch_rename_quota_warning),
              style = MaterialTheme.typography.bodySmall,
              color = cs.onSecondaryContainer,
              modifier = Modifier.padding(12.dp),
            )
          }
        }
        if (pending.needsModelDownload) {
          Surface(
            shape = RoundedCornerShape(12.dp),
            color = cs.surfaceContainerHighest,
          ) {
            Text(
              text = stringResource(R.string.quicklook_ai_download_body),
              style = MaterialTheme.typography.bodySmall,
              color = cs.onSurfaceVariant,
              modifier = Modifier.padding(12.dp),
            )
          }
        }
      }
    },
    dismissButton = {
      TextButton(
        onClick = vm::dismissBatchAiRenamePrompt,
        modifier =
          Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(RoundedCornerShape(16.dp)),
      ) {
        Text(stringResource(R.string.action_cancel), maxLines = 1)
      }
    },
    confirmButton = {
      Button(
        onClick = vm::confirmBatchAiRename,
        modifier =
          Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(RoundedCornerShape(16.dp)),
      ) {
        Text(confirmLabel, maxLines = 1)
      }
    },
  )
}

/**
 * Sparkle (`✨`) button placed next to Quick Look's Previous/Next arrow buttons when on-device AI
 * actions apply to the previewed file (all previewable images; text files when AICore is
 * supported).
 */
@Composable
internal fun QuickLookAiHeaderButton(
  controller: QuickLookAiController,
  firstFocusRequester: FocusRequester? = null,
) {
  val aiState by controller.state.collectAsState()
  if (!aiState.isSparkleVisible) return

  val aiActionsLabel = stringResource(R.string.quicklook_ai_actions)
  Box {
    ActionTooltip(aiActionsLabel) {
      IconButton(
        onClick = { controller.setMenuExpanded(!aiState.menuExpanded) },
        modifier =
          Modifier.size(48.dp)
            .then(
              if (firstFocusRequester != null) Modifier.focusRequester(firstFocusRequester)
              else Modifier,
            )
            .focusRing(CircleShape),
      ) {
        Icon(
          imageVector = Icons.Outlined.AutoAwesome,
          contentDescription = aiActionsLabel,
          tint = MaterialTheme.colorScheme.primary,
        )
      }
    }
    DropdownMenu(
      expanded = aiState.menuExpanded,
      onDismissRequest = { controller.setMenuExpanded(false) },
    ) {
      for (action in aiState.availableActions) {
        val label = actionLabel(action)
        DropdownMenuItem(
          text = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
          leadingIcon = { Icon(actionIcon(action), contentDescription = null) },
          onClick = { controller.triggerAction(action) },
          modifier = Modifier.defaultMinSize(minHeight = 48.dp),
        )
      }
    }
  }
}

@Composable
private fun actionLabel(action: QuickLookAiAction): String =
  stringResource(
    when (action) {
      QuickLookAiAction.RecognizeText -> R.string.quicklook_ai_recognize_text
      QuickLookAiAction.DescribeImage -> R.string.quicklook_ai_describe_image
      QuickLookAiAction.SuggestRename -> R.string.quicklook_ai_suggest_rename
      QuickLookAiAction.SummarizeDocument -> R.string.quicklook_ai_summarize_document
    },
  )

private fun actionIcon(action: QuickLookAiAction) =
  when (action) {
    QuickLookAiAction.RecognizeText -> Icons.Outlined.DocumentScanner
    QuickLookAiAction.DescribeImage -> Icons.Outlined.ImageSearch
    QuickLookAiAction.SuggestRename -> Icons.Outlined.DriveFileRenameOutline
    QuickLookAiAction.SummarizeDocument -> Icons.AutoMirrored.Outlined.Subject
  }

/**
 * Circle-to-Search-style spatial OCR overlay drawn directly over the fitted image inside Quick
 * Look:
 * - Positions recognized text lines at their exact bounding boxes on the image inside a unified
 *   [SelectionContainer] so users can drag-select or long-press-select text directly on the photo
 *   without opening a separate raw-text dialog.
 * - Anchors a slim floating capsule bar at the bottom edge for extracted entity shortcuts (email,
 *   map, phone, link, calendar), one-tap Copy, and dismissing text-selection mode.
 */
@Composable
internal fun BoxScope.QuickLookSpatialOcrOverlay(
  vm: BrowserViewModel,
  containerWidth: Dp,
  containerHeight: Dp,
) {
  val controller = vm.quickLookAi
  val aiState by controller.state.collectAsState()
  if (!aiState.aiFeaturesEnabled) return
  val panel = aiState.panel
  val isScanningOcr =
    panel is QuickLookAiPanelState.Running && panel.action == QuickLookAiAction.RecognizeText
  val ocrPanel = panel as? QuickLookAiPanelState.OcrReady
  if (!isScanningOcr && ocrPanel == null) return

  BackHandler(enabled = true) { controller.dismissPanel() }

  val cs = MaterialTheme.colorScheme
  val ctx = LocalContext.current
  val density = LocalDensity.current
  val closeDesc = stringResource(R.string.action_close)
  val bodyLastReq = rememberQuickLookBodyLastRequester()

  if (ocrPanel != null && ocrPanel.result.fullText.isNotBlank()) {
    val result = ocrPanel.result
    val lines = remember(result) { OcrSpatialLayout.resolveDisplayLines(result) }
    if (lines.isNotEmpty()) {
      val containerWpx = with(density) { containerWidth.toPx() }
      val containerHpx = with(density) { containerHeight.toPx() }
      val padPx = with(density) { 8.dp.toPx() }
      val fitted =
        remember(containerWpx, containerHpx, padPx, result.imageWidthPx, result.imageHeightPx) {
          OcrSpatialLayout.computeFittedImageRect(
            containerWidthPx = containerWpx,
            containerHeightPx = containerHpx,
            paddingPx = padPx,
            imageWidthPx = result.imageWidthPx,
            imageHeightPx = result.imageHeightPx,
          )
        }
      val fittedLeftDp = with(density) { fitted.leftPx.toDp() }
      val fittedTopDp = with(density) { fitted.topPx.toDp() }
      val fittedWidthDp = with(density) { fitted.widthPx.toDp() }
      val fittedHeightDp = with(density) { fitted.heightPx.toDp() }
      val textMeasurer = rememberTextMeasurer()
      val selectionColors =
        remember(cs.primary) {
          TextSelectionColors(
            handleColor = cs.primary,
            backgroundColor = cs.primary.copy(alpha = 0.42f),
          )
        }

      // ML Kit OCR coordinates and AsyncImage pixels are always physical LTR regardless of UI
      // locale direction.
      CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(
          modifier =
            Modifier.align(AbsoluteAlignment.TopLeft)
              .absoluteOffset(x = fittedLeftDp, y = fittedTopDp)
              .size(width = fittedWidthDp, height = fittedHeightDp)
              .background(Color.Black.copy(alpha = 0.10f)),
        ) {
          CompositionLocalProvider(LocalTextSelectionColors provides selectionColors) {
            SelectionContainer(Modifier.fillMaxSize()) {
              Box(Modifier.fillMaxSize()) {
                lines.forEachIndexed { index, line ->
                  val boxLeftPx = line.leftFraction * fitted.widthPx
                  val boxTopPx = line.topFraction * fitted.heightPx
                  val boxWidthPx =
                    (line.widthFraction * fitted.widthPx).coerceAtLeast(
                      with(density) { 16.dp.toPx() },
                    )
                  val boxHeightPx =
                    (line.heightFraction * fitted.heightPx).coerceAtLeast(
                      with(density) { 12.dp.toPx() },
                    )

                  val boxLeftDp = with(density) { boxLeftPx.toDp() }
                  val boxTopDp = with(density) { boxTopPx.toDp() }
                  val boxWidthDp = with(density) { boxWidthPx.toDp() }
                  val boxHeightDp = with(density) { boxHeightPx.toDp() }

                  val baseFontSp = with(density) { (boxHeightPx * 0.76f).coerceAtLeast(9f).toSp() }
                  val baseStyle = TextStyle(fontSize = baseFontSp, lineHeight = baseFontSp)
                  val scaleX =
                    remember(line.text, boxWidthPx, baseFontSp) {
                      val naturalW = runCatching {
                        textMeasurer
                          .measure(
                            text = line.text,
                            style = baseStyle,
                            maxLines = 1,
                            softWrap = false,
                          )
                          .size
                          .width
                          .toFloat()
                      }
                        .getOrDefault(0f)
                      if (naturalW > 1f) (boxWidthPx / naturalW).coerceIn(0.30f, 3.50f) else 1f
                    }
                  val selectableText = if (index < lines.lastIndex) "${line.text} " else line.text
                  val pillShape = RoundedCornerShape(4.dp)

                  Box(
                    modifier =
                      Modifier.align(AbsoluteAlignment.TopLeft)
                        .absoluteOffset(x = boxLeftDp, y = boxTopDp)
                        .size(width = boxWidthDp, height = boxHeightDp)
                        .then(
                          if (kotlin.math.abs(line.angleDegrees) >= 1.5f) {
                            Modifier.graphicsLayer { rotationZ = line.angleDegrees }
                          } else {
                            Modifier
                          },
                        )
                        .background(Color.White.copy(alpha = 0.20f), pillShape)
                        .border(1.dp, cs.primary.copy(alpha = 0.55f), pillShape),
                    contentAlignment = AbsoluteAlignment.CenterLeft,
                  ) {
                    Text(
                      text = selectableText,
                      color = Color.Transparent,
                      maxLines = 1,
                      softWrap = false,
                      overflow = TextOverflow.Visible,
                      style =
                        baseStyle.copy(
                          textGeometricTransform = TextGeometricTransform(scaleX = scaleX),
                        ),
                      modifier = Modifier.fillMaxSize(),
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

  // Googlebook Viewer-style tiny floating circular bubbles stacked along the right margin so
  // extracted entity shortcuts never cover selectable text on the image.
  Column(
    modifier =
      Modifier.align(Alignment.CenterEnd)
        .padding(end = 10.dp)
        .heightIn(max = (containerHeight - 24.dp).coerceAtLeast(96.dp))
        .verticalScroll(rememberScrollState()),
    horizontalAlignment = Alignment.End,
    verticalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    if (isScanningOcr) {
      Box(
        modifier = Modifier.size(48.dp),
        contentAlignment = Alignment.Center,
      ) {
        Surface(
          modifier = Modifier.size(36.dp),
          shape = CircleShape,
          color = cs.surfaceContainerHighest.copy(alpha = 0.96f),
          shadowElevation = 4.dp,
          tonalElevation = 2.dp,
          border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.55f)),
        ) {
          Box(contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
          }
        }
      }
    } else if (ocrPanel != null) {
      val result = ocrPanel.result
      if (result.fullText.isBlank()) {
        Surface(
          shape = RoundedCornerShape(18.dp),
          color = cs.surfaceContainerHighest.copy(alpha = 0.96f),
          shadowElevation = 4.dp,
          tonalElevation = 2.dp,
          border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.55f)),
          modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
        ) {
          Text(
            text = stringResource(R.string.quicklook_ai_no_text_found),
            style = MaterialTheme.typography.labelMedium,
            color = cs.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
          )
        }
      } else {
        for (shortcut in result.entities) {
          EntityShortcutBubble(
            shortcut = shortcut,
            onClick = { executeEntityShortcut(ctx, vm, shortcut) },
          )
        }
      }
    }
    OcrSideBubbleButton(
      tooltipAndDesc = closeDesc,
      focusRequester = bodyLastReq,
      onClick = { controller.dismissPanel() },
    ) {
      Icon(
        imageVector = Icons.Outlined.Close,
        contentDescription = closeDesc,
        modifier = Modifier.size(18.dp),
        tint = cs.onSurface,
      )
    }
  }
}

/**
 * Floating AI result & Google Play Services model download card anchored inside the Quick Look body
 * for image descriptions, document summaries, download prompts, and errors.
 */
@Composable
internal fun BoxScope.QuickLookAiOverlaySheet(
  vm: BrowserViewModel,
  maxSheetHeight: Dp,
) {
  val controller = vm.quickLookAi
  val aiState by controller.state.collectAsState()
  val panel = aiState.panel
  if (
    !aiState.aiFeaturesEnabled ||
      panel == QuickLookAiPanelState.Hidden ||
      panel is QuickLookAiPanelState.OcrReady ||
      (panel is QuickLookAiPanelState.Running && panel.action == QuickLookAiAction.RecognizeText)
  ) {
    return
  }

  BackHandler(enabled = true) { controller.dismissPanel() }

  val cs = MaterialTheme.colorScheme
  val closeDesc = stringResource(R.string.action_close)
  val closeTooltip = stringResource(R.string.action_close)
  val copyLabel = stringResource(R.string.quicklook_ai_copy_text)
  val suggestRenameLabel = stringResource(R.string.quicklook_ai_suggest_rename)
  val bodyLastReq = rememberQuickLookBodyLastRequester()

  Surface(
    modifier =
      Modifier.align(Alignment.BottomCenter)
        .padding(12.dp)
        .widthIn(max = 680.dp)
        .fillMaxWidth()
        .heightIn(max = maxSheetHeight.coerceAtLeast(180.dp)),
    shape = RoundedCornerShape(20.dp),
    color = cs.surfaceContainerHigh,
    shadowElevation = 10.dp,
    tonalElevation = 4.dp,
  ) {
    Column(Modifier.fillMaxWidth()) {
      Row(
        modifier =
          Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = Icons.Outlined.AutoAwesome,
          contentDescription = null,
          modifier = Modifier.size(20.dp),
          tint = cs.primary,
        )
        Text(
          text = panelTitle(panel),
          style = MaterialTheme.typography.titleSmall,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        val copyableText =
          when (panel) {
            is QuickLookAiPanelState.OcrReady -> panel.result.fullText.takeIf { it.isNotBlank() }
            is QuickLookAiPanelState.DescriptionReady ->
              panel.description.takeIf { it.isNotBlank() }
            is QuickLookAiPanelState.SummaryReady -> panel.summary.takeIf { it.isNotBlank() }
            else -> null
          }
        if (panel is QuickLookAiPanelState.DescriptionReady && panel.canSuggestRename) {
          FilledTonalButton(
            onClick = { controller.triggerAction(QuickLookAiAction.SuggestRename) },
            modifier =
              Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .focusRing(RoundedCornerShape(16.dp)),
          ) {
            Icon(
              imageVector = Icons.Outlined.DriveFileRenameOutline,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Text(
              text = suggestRenameLabel,
              modifier = Modifier.padding(start = 6.dp),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
        if (copyableText != null) {
          TextButton(
            onClick = { vm.copyValue(copyableText, copyLabel) },
            modifier =
              Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .focusRing(RoundedCornerShape(16.dp)),
          ) {
            Icon(
              imageVector = Icons.Outlined.ContentCopy,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Text(
              text = copyLabel,
              modifier = Modifier.padding(start = 6.dp),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
        ActionTooltip(closeTooltip) {
          IconButton(
            onClick = { controller.dismissPanel() },
            modifier =
              Modifier.size(48.dp)
                .then(
                  if (panel !is QuickLookAiPanelState.ConfirmDownload) {
                    Modifier.focusRequester(bodyLastReq)
                  } else {
                    Modifier
                  },
                )
                .focusRing(CircleShape),
          ) {
            Icon(Icons.Outlined.Close, contentDescription = closeDesc)
          }
        }
      }

      HorizontalDivider(color = cs.outlineVariant)

      when (panel) {
        QuickLookAiPanelState.Hidden -> Unit
        is QuickLookAiPanelState.ConfirmDownload -> {
          Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            Text(
              text = stringResource(R.string.quicklook_ai_download_body),
              style = MaterialTheme.typography.bodyMedium,
              color = cs.onSurfaceVariant,
            )
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              TextButton(
                onClick = { controller.dismissPanel() },
                modifier =
                  Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .focusRing(RoundedCornerShape(16.dp)),
              ) {
                Text(stringResource(R.string.action_cancel), maxLines = 1)
              }
              Button(
                onClick = { controller.confirmModelDownload() },
                modifier =
                  Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .focusRequester(bodyLastReq)
                    .focusRing(RoundedCornerShape(16.dp)),
              ) {
                Text(stringResource(R.string.quicklook_ai_download_confirm), maxLines = 1)
              }
            }
          }
        }
        is QuickLookAiPanelState.DownloadingModel -> {
          val prog = panel.progress
          val fraction = prog.fraction
          val statusText =
            if (prog.totalBytesToDownload > 0L) {
              stringResource(
                R.string.quicklook_ai_downloading_progress,
                formatLocalizedSize(prog.bytesDownloaded),
                formatLocalizedSize(prog.totalBytesToDownload),
              )
            } else {
              stringResource(R.string.quicklook_ai_downloading)
            }
          Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Text(text = statusText, style = MaterialTheme.typography.bodyMedium)
            if (fraction != null) {
              LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth(),
              )
            } else {
              LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
          }
        }
        is QuickLookAiPanelState.Running -> {
          val statusMsg =
            stringResource(
              when (panel.action) {
                QuickLookAiAction.RecognizeText -> R.string.quicklook_ai_recognizing_text
                QuickLookAiAction.DescribeImage -> R.string.quicklook_ai_describing_image
                QuickLookAiAction.SuggestRename -> R.string.quicklook_ai_suggesting_rename
                QuickLookAiAction.SummarizeDocument -> R.string.quicklook_ai_summarizing
              },
            )
          Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
              Text(statusMsg, style = MaterialTheme.typography.bodyMedium)
            }
            if (!panel.partialText.isNullOrBlank()) {
              val partialScroll = rememberScrollState()
              Box(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
              ) {
                Text(
                  text = panel.partialText,
                  style = MaterialTheme.typography.bodyMedium,
                  color = cs.onSurfaceVariant,
                  modifier = Modifier.fillMaxWidth().verticalScroll(partialScroll),
                )
                ColumnScrollbar(partialScroll, Modifier.align(Alignment.CenterEnd))
              }
            }
          }
        }
        is QuickLookAiPanelState.OcrReady -> Unit
        is QuickLookAiPanelState.DescriptionReady -> {
          val scroll = rememberScrollState()
          Box(Modifier.fillMaxWidth()) {
            SelectionContainer {
              Text(
                text = panel.description,
                style = MaterialTheme.typography.bodyLarge,
                modifier =
                  Modifier.fillMaxWidth()
                    .verticalScroll(scroll)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
              )
            }
            ColumnScrollbar(scroll, Modifier.align(Alignment.CenterEnd))
          }
        }
        is QuickLookAiPanelState.SummaryReady -> {
          val scroll = rememberScrollState()
          Box(Modifier.fillMaxWidth()) {
            SelectionContainer {
              Text(
                text = panel.summary,
                style = MaterialTheme.typography.bodyMedium,
                modifier =
                  Modifier.fillMaxWidth()
                    .verticalScroll(scroll)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
              )
            }
            ColumnScrollbar(scroll, Modifier.align(Alignment.CenterEnd))
          }
        }
        QuickLookAiPanelState.EmptyDocument -> {
          Text(
            text = stringResource(R.string.quicklook_ai_empty_document),
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
          )
        }
        is QuickLookAiPanelState.Error -> {
          Text(
            text = stringResource(R.string.quicklook_ai_error_failed, panel.detail),
            style = MaterialTheme.typography.bodyMedium,
            color = cs.error,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
          )
        }
      }
    }
  }
}

@Composable
private fun panelTitle(panel: QuickLookAiPanelState): String =
  when (panel) {
    QuickLookAiPanelState.Hidden -> ""
    is QuickLookAiPanelState.ConfirmDownload,
    is QuickLookAiPanelState.DownloadingModel ->
      stringResource(R.string.quicklook_ai_download_title)
    is QuickLookAiPanelState.Running -> actionLabel(panel.action)
    is QuickLookAiPanelState.OcrReady -> stringResource(R.string.quicklook_ai_recognize_text)
    is QuickLookAiPanelState.DescriptionReady ->
      stringResource(R.string.quicklook_ai_describe_image)
    is QuickLookAiPanelState.SummaryReady,
    QuickLookAiPanelState.EmptyDocument -> stringResource(R.string.quicklook_ai_summarize_document)
    is QuickLookAiPanelState.Error -> actionLabel(panel.action)
  }

@Composable
private fun OcrSideBubbleButton(
  tooltipAndDesc: String,
  focusRequester: FocusRequester? = null,
  onClick: () -> Unit,
  content: @Composable () -> Unit,
) {
  val cs = MaterialTheme.colorScheme
  ActionTooltip(tooltipAndDesc) {
    IconButton(
      onClick = onClick,
      modifier =
        Modifier.size(48.dp)
          .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
          .focusRing(CircleShape),
    ) {
      Surface(
        modifier = Modifier.size(36.dp),
        shape = CircleShape,
        color = cs.surfaceContainerHighest.copy(alpha = 0.96f),
        shadowElevation = 4.dp,
        tonalElevation = 2.dp,
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.55f)),
      ) {
        Box(contentAlignment = Alignment.Center) {
          content()
        }
      }
    }
  }
}

@Composable
private fun EntityShortcutBubble(
  shortcut: ExtractedEntityShortcut,
  onClick: () -> Unit,
) {
  val cs = MaterialTheme.colorScheme
  val label =
    when (shortcut.target) {
      is EntityShortcutTarget.SendEmail ->
        stringResource(R.string.quicklook_ai_entity_email, shortcut.displayText)
      is EntityShortcutTarget.OpenMap ->
        stringResource(R.string.quicklook_ai_entity_map, shortcut.displayText)
      is EntityShortcutTarget.DialPhone ->
        stringResource(R.string.quicklook_ai_entity_call, shortcut.displayText)
      is EntityShortcutTarget.OpenWebUrl ->
        stringResource(R.string.quicklook_ai_entity_open_url, shortcut.displayText)
      is EntityShortcutTarget.AddCalendarEvent ->
        stringResource(R.string.quicklook_ai_entity_calendar, shortcut.displayText)
      EntityShortcutTarget.CopyOnly ->
        stringResource(R.string.quicklook_ai_entity_copy, shortcut.displayText)
    }
  val icon =
    when (shortcut.kind) {
      ExtractedEntityKind.Email -> Icons.Outlined.Email
      ExtractedEntityKind.Address -> Icons.Outlined.Place
      ExtractedEntityKind.Phone -> Icons.Outlined.Call
      ExtractedEntityKind.Url -> Icons.Outlined.Language
      ExtractedEntityKind.DateTime ->
        if (shortcut.target is EntityShortcutTarget.AddCalendarEvent) {
          Icons.Outlined.Event
        } else {
          Icons.Outlined.ContentCopy
        }
      ExtractedEntityKind.FlightNumber,
      ExtractedEntityKind.TrackingNumber,
      ExtractedEntityKind.Money,
      ExtractedEntityKind.Iban,
      ExtractedEntityKind.Isbn -> Icons.Outlined.ContentCopy
    }

  val previewText =
    when (val t = shortcut.target) {
      is EntityShortcutTarget.OpenWebUrl -> t.url.removePrefix("https://").removePrefix("http://")
      else -> shortcut.displayText
    }

  ActionTooltip(label) {
    Box(
      modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
      contentAlignment = Alignment.CenterEnd,
    ) {
      Surface(
        onClick = onClick,
        modifier =
          Modifier.heightIn(min = 36.dp)
            .widthIn(max = 176.dp)
            .focusRing(RoundedCornerShape(18.dp))
            .semantics(mergeDescendants = true) {
              contentDescription = label
              role = Role.Button
            },
        shape = RoundedCornerShape(18.dp),
        color = cs.surfaceContainerHighest.copy(alpha = 0.96f),
        shadowElevation = 4.dp,
        tonalElevation = 2.dp,
        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.55f)),
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = cs.primary,
          )
          Text(
            text = previewText,
            style = MaterialTheme.typography.labelMedium,
            color = cs.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
  }
}

internal fun executeEntityShortcut(
  context: Context,
  vm: BrowserViewModel,
  shortcut: ExtractedEntityShortcut,
) {
  val intent: Intent? =
    when (val t = shortcut.target) {
      is EntityShortcutTarget.SendEmail -> Intent(Intent.ACTION_SENDTO, Uri.parse(t.uriString))
      is EntityShortcutTarget.OpenMap -> Intent(Intent.ACTION_VIEW, Uri.parse(t.uriString))
      is EntityShortcutTarget.DialPhone -> Intent(Intent.ACTION_DIAL, Uri.parse(t.uriString))
      is EntityShortcutTarget.OpenWebUrl ->
        Intent(Intent.ACTION_VIEW, Uri.parse(t.url)).apply {
          addCategory(Intent.CATEGORY_BROWSABLE)
        }
      is EntityShortcutTarget.AddCalendarEvent ->
        Intent(Intent.ACTION_INSERT).apply {
          data = CalendarContract.Events.CONTENT_URI
          putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, t.timestampMillis)
          putExtra(CalendarContract.Events.TITLE, t.titleHint)
        }
      EntityShortcutTarget.CopyOnly -> null
    }

  if (intent == null) {
    vm.copyValue(shortcut.copyText, shortcut.displayText)
    return
  }

  // Defense-in-depth: clear any selector and forbid URI permission grant flags on implicit entity
  // intents.
  intent.selector = null
  val forbiddenGrantFlags =
    Intent.FLAG_GRANT_READ_URI_PERMISSION or
      Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
      Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
      Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
  intent.flags = intent.flags and forbiddenGrantFlags.inv()

  if (context !is Activity) {
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
  }
  val launched = runCatching {
    context.startActivity(intent)
    true
  }
    .getOrDefault(false)

  if (!launched) {
    vm.copyValue(shortcut.copyText, shortcut.displayText)
  }
}
