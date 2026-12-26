// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.view.WindowInsetsController
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.droid.wayfinder.R
import com.droid.wayfinder.data.CollectionWidgets
import com.droid.wayfinder.data.ThemeMode
import com.droid.wayfinder.data.WidgetCollection
import com.droid.wayfinder.data.WidgetConfig
import com.droid.wayfinder.data.WidgetViewMode
import com.droid.wayfinder.ui.ActionTooltip
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.VerticalScrollbar
import com.droid.wayfinder.ui.formatLocalizedNumber
import com.droid.wayfinder.ui.icuStringResource
import com.droid.wayfinder.ui.theme.LocalIsDarkTheme
import com.droid.wayfinder.ui.theme.WayfinderTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Widget configuration activity launched when placing or reconfiguring a Wayfinder collection widget.
 * Designed for Googlebooks and large-screen Android tablets with responsive 2-pane preview, keyboard
 * navigation (Tab/Escape/Ctrl+Enter), hover states, visible draggable scrollbars, and 48dp+ targets.
 */
class CollectionWidgetConfigureActivity : ComponentActivity() {

    private var appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Default to CANCELED so pressing Back or Escape cleanly aborts adding a new widget.
        setResult(RESULT_CANCELED)

        appWidgetId = runCatching {
            intent?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                ?: AppWidgetManager.INVALID_APPWIDGET_ID
        }.getOrDefault(AppWidgetManager.INVALID_APPWIDGET_ID)
        val expectedProvider = ComponentName(this, CollectionWidgetProvider::class.java)
        val actualProvider = runCatching {
            AppWidgetManager.getInstance(this)?.getAppWidgetInfo(appWidgetId)?.provider
        }.getOrNull()
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID || actualProvider != expectedProvider) {
            finish()
            return
        }

        enableEdgeToEdge()
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        SharedUi.init(this)

        val store = CollectionWidgetStore(this)
        val existing = store.load(appWidgetId)
        val initialConfig = existing ?: WidgetConfig()
        val isReconfiguring = existing != null

        setContent {
            val mode by SharedUi.theme.collectAsState()
            val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
            val dark = when (mode) {
                ThemeMode.System -> systemDark
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
            }
            SideEffect {
                window.insetsController?.setSystemBarsAppearance(
                    if (dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                )
            }
            WayfinderTheme(dark) {
                var itemCounts by remember { mutableStateOf<Map<WidgetCollection, Int>>(emptyMap()) }
                val ctx = LocalContext.current
                LaunchedEffect(Unit) {
                    itemCounts = withContext(Dispatchers.IO) {
                        CollectionWidgets.itemCountsByCollection(
                            CollectionWidgetItemsLoader.loadMarks(ctx),
                            trashRoot = CollectionWidgetItemsLoader.trashRoot(),
                        )
                    }
                    itemCounts = withContext(Dispatchers.IO) {
                        CollectionWidgetItemsLoader.loadVerifiedCounts(ctx)
                    }
                }
                CollectionWidgetConfigureScreen(
                    initialConfig = initialConfig,
                    isReconfiguring = isReconfiguring,
                    itemCounts = itemCounts,
                    onConfirm = { chosen -> confirmSelection(chosen) },
                    onCancel = { cancelConfiguration() },
                )
            }
        }
    }

    private fun confirmSelection(config: WidgetConfig) {
        val appCtx = applicationContext ?: this
        val store = CollectionWidgetStore(appCtx)
        store.save(appWidgetId, config)
        CollectionWidgetProvider.enqueueUpdate(appCtx, appWidgetId)
        setResult(
            RESULT_OK,
            Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId),
        )
        finish()
    }

    private fun cancelConfiguration() {
        setResult(RESULT_CANCELED)
        finish()
    }
}

internal const val WIDGET_CONFIG_CARD_TAG = "widget_config_card"
internal const val WIDGET_CONFIG_PREVIEW_TAG = "widget_config_preview"
internal const val WIDGET_CONFIG_COLLECTION_TAG_PREFIX = "widget_config_collection_"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CollectionWidgetConfigureScreen(
    initialConfig: WidgetConfig,
    isReconfiguring: Boolean,
    itemCounts: Map<WidgetCollection, Int>,
    onConfirm: (WidgetConfig) -> Unit,
    onCancel: () -> Unit,
) {
    var selectedCollectionId by rememberSaveable { mutableStateOf(initialConfig.collection.id) }
    var selectedViewModeName by rememberSaveable { mutableStateOf(initialConfig.viewMode.name) }

    val selectedCollection = WidgetCollection.fromId(selectedCollectionId) ?: WidgetCollection.Starred
    val selectedViewMode = WidgetViewMode.fromName(selectedViewModeName)
    val currentConfig = WidgetConfig(selectedCollection, selectedViewMode)

    val cs = MaterialTheme.colorScheme
    val rootFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { rootFocus.requestFocus() }
    }

    Surface(
        modifier = Modifier
            .testTag(WIDGET_CONFIG_CARD_TAG)
            .fillMaxSize()
            .focusRequester(rootFocus)
            .focusable()
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when {
                    ev.key == Key.Escape -> {
                        onCancel()
                        true
                    }
                    ev.key == Key.Enter && (ev.isCtrlPressed || ev.isMetaPressed) -> {
                        onConfirm(currentConfig)
                        true
                    }
                    else -> false
                }
            },
        color = cs.surfaceContainerLowest,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            val wideDesktop = maxWidth >= 720.dp
            val twoColumnPicker = maxWidth >= 480.dp
            val horizontalPad = if (wideDesktop) 24.dp else 16.dp

            Column(modifier = Modifier.fillMaxSize()) {
                // Full-width header row with Wayfinder logo & title
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = horizontalPad, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_widget_wayfinder_logo),
                        contentDescription = stringResource(R.string.app_name),
                        modifier = Modifier.size(36.dp),
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.widget_configure_title),
                            style = MaterialTheme.typography.headlineSmall,
                            color = cs.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.widget_configure_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

                // Main full-width scrollable body with visible desktop scrollbar
                val scrollState = rememberScrollState()
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    if (wideDesktop) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(scrollState)
                                .padding(start = horizontalPad, end = horizontalPad + 4.dp, top = 16.dp, bottom = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(24.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Column(modifier = Modifier.weight(1.35f)) {
                                CollectionPickerGrid(
                                    selected = selectedCollection,
                                    itemCounts = itemCounts,
                                    twoColumns = true,
                                    onSelect = { selectedCollectionId = it.id },
                                )
                                Spacer(Modifier.height(18.dp))
                                DefaultLayoutPicker(
                                    selected = selectedViewMode,
                                    onSelect = { selectedViewModeName = it.name },
                                )
                            }
                            Column(
                                modifier = Modifier
                                    .weight(0.9f)
                                    .widthIn(min = 280.dp, max = 460.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.widget_configure_preview_label),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = cs.onSurfaceVariant,
                                    modifier = Modifier.padding(bottom = 10.dp),
                                )
                                WidgetLivePreviewCard(
                                    collection = selectedCollection,
                                    viewMode = selectedViewMode,
                                    itemCount = itemCounts[selectedCollection] ?: 0,
                                    onToggleViewMode = { selectedViewModeName = selectedViewMode.toggled().name },
                                )
                            }
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(scrollState)
                                .padding(start = horizontalPad, end = horizontalPad + 4.dp, top = 12.dp, bottom = 12.dp),
                        ) {
                            CollectionPickerGrid(
                                selected = selectedCollection,
                                itemCounts = itemCounts,
                                twoColumns = twoColumnPicker,
                                onSelect = { selectedCollectionId = it.id },
                            )
                            Spacer(Modifier.height(16.dp))
                            DefaultLayoutPicker(
                                selected = selectedViewMode,
                                onSelect = { selectedViewModeName = it.name },
                            )
                            Spacer(Modifier.height(16.dp))
                            Text(
                                text = stringResource(R.string.widget_configure_preview_label),
                                style = MaterialTheme.typography.labelLarge,
                                color = cs.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 8.dp),
                            )
                            WidgetLivePreviewCard(
                                collection = selectedCollection,
                                viewMode = selectedViewMode,
                                itemCount = itemCounts[selectedCollection] ?: 0,
                                onToggleViewMode = { selectedViewModeName = selectedViewMode.toggled().name },
                            )
                        }
                    }

                    VerticalScrollbar(
                        state = scrollState,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxHeight(),
                        tag = "widget_configure",
                    )
                }

                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

                // Full-width bottom action bar (single primary CTA + secondary Cancel)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = horizontalPad, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Text(
                            text = stringResource(R.string.action_cancel),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    Button(
                        onClick = { onConfirm(currentConfig) },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Text(
                            text = stringResource(
                                if (isReconfiguring) R.string.widget_configure_save else R.string.widget_configure_add,
                            ),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CollectionPickerGrid(
    selected: WidgetCollection,
    itemCounts: Map<WidgetCollection, Int>,
    twoColumns: Boolean,
    onSelect: (WidgetCollection) -> Unit,
) {
    val entries = WidgetCollection.entries
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (twoColumns) {
            entries.chunked(2).forEach { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    for (col in pair) {
                        CollectionOptionCard(
                            collection = col,
                            count = itemCounts[col] ?: 0,
                            selected = col == selected,
                            onSelect = { onSelect(col) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (pair.size == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        } else {
            entries.forEach { col ->
                CollectionOptionCard(
                    collection = col,
                    count = itemCounts[col] ?: 0,
                    selected = col == selected,
                    onSelect = { onSelect(col) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun CollectionOptionCard(
    collection: WidgetCollection,
    count: Int,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val dark = LocalIsDarkTheme.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()

    val containerColor = when {
        selected -> cs.secondaryContainer
        hovered -> cs.surfaceContainerHigh
        else -> cs.surfaceContainer
    }
    val borderColor = when {
        focused -> cs.primary
        selected -> cs.primary.copy(alpha = 0.45f)
        else -> Color.Transparent
    }
    val ctx = LocalContext.current
    val tag = collection.colorTag
    val label = if (tag == null) {
        stringResource(R.string.nav_starred)
    } else {
        CollectionWidgetItemsLoader.localizedLabel(ctx, tag)
    }
    val countLabel = if (count <= 0) {
        stringResource(R.string.widget_configure_empty_count)
    } else {
        icuStringResource(R.string.item_count_plural, count)
    }

    Row(
        modifier = modifier
            .testTag(WIDGET_CONFIG_COLLECTION_TAG_PREFIX + collection.id)
            .minimumInteractiveComponentSize()
            .defaultMinSize(minWidth = 48.dp, minHeight = 56.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(containerColor)
            .border(width = if (focused) 2.dp else 1.dp, color = borderColor, shape = RoundedCornerShape(14.dp))
            .hoverable(interaction)
            .pointerHoverIcon(PointerIcon.Hand)
            .selectable(
                selected = selected,
                interactionSource = interaction,
                indication = null,
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (tag == null) {
            Icon(
                imageVector = Icons.Filled.Star,
                contentDescription = null,
                tint = if (dark) Color(0xFFFBBF24) else Color(0xFFD97706),
                modifier = Modifier.size(20.dp),
            )
        } else {
            Canvas(modifier = Modifier.size(14.dp)) {
                if (size.minDimension > 0f) {
                    drawCircle(color = Color(tag.argb))
                }
            }
            Spacer(Modifier.width(6.dp))
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                color = if (selected) cs.onSecondaryContainer else cs.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = countLabel,
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = if (selected) cs.onSecondaryContainer.copy(alpha = 0.8f) else cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) {
            Spacer(Modifier.width(8.dp))
            Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = cs.primary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DefaultLayoutPicker(
    selected: WidgetViewMode,
    onSelect: (WidgetViewMode) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.widget_configure_layout_label),
            style = MaterialTheme.typography.labelLarge,
            color = cs.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .widthIn(max = 320.dp)
                .fillMaxWidth(),
        ) {
            SegmentedButton(
                selected = selected == WidgetViewMode.Grid,
                onClick = { onSelect(WidgetViewMode.Grid) },
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                icon = { Icon(Icons.Outlined.GridView, contentDescription = null, modifier = Modifier.size(18.dp)) },
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .pointerHoverIcon(PointerIcon.Hand),
            ) {
                Text(
                    text = stringResource(R.string.widget_configure_layout_grid),
                    maxLines = 1,
                    softWrap = false,
                )
            }
            SegmentedButton(
                selected = selected == WidgetViewMode.List,
                onClick = { onSelect(WidgetViewMode.List) },
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                icon = { Icon(Icons.AutoMirrored.Outlined.ViewList, contentDescription = null, modifier = Modifier.size(18.dp)) },
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .pointerHoverIcon(PointerIcon.Hand),
            ) {
                Text(
                    text = stringResource(R.string.widget_configure_layout_list),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun WidgetLivePreviewCard(
    collection: WidgetCollection,
    viewMode: WidgetViewMode,
    itemCount: Int,
    onToggleViewMode: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val dark = LocalIsDarkTheme.current
    val ctx = LocalContext.current
    val tag = collection.colorTag
    val title = if (tag == null) {
        stringResource(R.string.nav_starred)
    } else {
        CollectionWidgetItemsLoader.localizedLabel(ctx, tag)
    }
    val toggleTooltip = stringResource(
        if (viewMode == WidgetViewMode.Grid) R.string.widget_switch_to_list else R.string.widget_switch_to_grid,
    )

    val previewEntries: List<Triple<String, ImageVector, Color>> = listOf(
        Triple(stringResource(R.string.widget_preview_documents), Icons.Outlined.PictureAsPdf, if (dark) Color(0xFFF28B82) else Color(0xFFB31412)),
        Triple(stringResource(R.string.widget_preview_photos), Icons.Outlined.Image, if (dark) Color(0xFF81C995) else Color(0xFF137333)),
        Triple(stringResource(R.string.widget_preview_notes), Icons.Outlined.Description, if (dark) Color(0xFF669DF6) else Color(0xFF175ABC)),
        Triple(stringResource(R.string.widget_preview_media), Icons.Outlined.VideoFile, if (dark) Color(0xFFF28B82) else Color(0xFFB31412)),
        Triple(stringResource(R.string.widget_preview_slides), Icons.Outlined.Folder, if (dark) Color(0xFF8AB4F8) else Color(0xFF2B57B5)),
        Triple(stringResource(R.string.widget_preview_archives), Icons.Outlined.Folder, if (dark) Color(0xFFFDD663) else Color(0xFF7A5E00)),
    )

    Surface(
        modifier = Modifier
            .testTag(WIDGET_CONFIG_PREVIEW_TAG)
            .fillMaxWidth()
            .border(1.dp, cs.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(20.dp)),
        shape = RoundedCornerShape(20.dp),
        color = cs.surfaceContainer,
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_widget_wayfinder_logo),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                )
                Spacer(Modifier.width(8.dp))
                if (tag == null) {
                    Icon(
                        imageVector = Icons.Filled.Star,
                        contentDescription = null,
                        tint = if (dark) Color(0xFFFBBF24) else Color(0xFFD97706),
                        modifier = Modifier.size(15.dp),
                    )
                } else {
                    Canvas(modifier = Modifier.size(12.dp)) {
                        if (size.minDimension > 0f) {
                            drawCircle(color = Color(tag.argb))
                        }
                    }
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (itemCount > 0) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(cs.surfaceContainerHigh)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = formatLocalizedNumber(itemCount.toLong()),
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                }
                ActionTooltip(text = toggleTooltip) {
                    IconButton(
                        onClick = onToggleViewMode,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clip(CircleShape)
                            .background(cs.secondaryContainer)
                            .pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Icon(
                            imageVector = if (viewMode == WidgetViewMode.Grid) {
                                Icons.AutoMirrored.Outlined.ViewList
                            } else {
                                Icons.Outlined.GridView
                            },
                            contentDescription = toggleTooltip,
                            tint = cs.onSecondaryContainer,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            if (viewMode == WidgetViewMode.Grid) {
                previewEntries.chunked(3).forEachIndexed { rowIdx, rowItems ->
                    if (rowIdx > 0) Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowItems.forEach { (name, icon, tint) ->
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(cs.surfaceContainerLowest)
                                    .padding(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(cs.surfaceContainerLow),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
                                }
                                Spacer(Modifier.height(5.dp))
                                Text(
                                    text = name,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    previewEntries.take(4).forEach { (name, icon, tint) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(cs.surfaceContainerLowest)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(cs.surfaceContainerLow),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
                            }
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = name,
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}
