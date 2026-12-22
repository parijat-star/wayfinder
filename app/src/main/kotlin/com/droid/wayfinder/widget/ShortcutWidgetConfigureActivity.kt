// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.storage.StorageManager
import android.provider.Settings
import android.text.format.Formatter
import android.view.WindowInsetsController
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Slideshow
import androidx.compose.material.icons.outlined.TableChart
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.graphics.asImageBitmap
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.droid.wayfinder.AppShortcutSync
import com.droid.wayfinder.R
import com.droid.wayfinder.data.CollectionWidgets
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.ShortcutWidgetConfig
import com.droid.wayfinder.data.ThemeMode
import com.droid.wayfinder.data.WidgetCollection
import com.droid.wayfinder.data.WidgetFileItem
import com.droid.wayfinder.ui.ActionTooltip
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.VerticalScrollbar
import com.droid.wayfinder.ui.theme.LocalIsDarkTheme
import com.droid.wayfinder.ui.theme.WayfinderTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

internal data class ShortcutQuickLocation(
    val path: String,
    val label: String,
    val isStarred: Boolean = false,
)

internal data class ShortcutPickerEntry(
    val path: String,
    val name: String,
    val isDir: Boolean,
    val kind: FileKind,
    val sizeLabel: String,
    val canThumbnail: Boolean,
)

/**
 * Widget configuration activity launched when placing or reconfiguring a Wayfinder 1×1
 * File or Folder Shortcut widget. Built for Googlebooks, large-screen tablets, and phones
 * with a live 1×1 preview, quick roots, folder navigation, filter box, custom label, and
 * full keyboard / hover / 48dp touch-target support.
 */
class ShortcutWidgetConfigureActivity : ComponentActivity() {

    private var appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID
    private var resumeTick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)

        appWidgetId = runCatching {
            intent?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                ?: AppWidgetManager.INVALID_APPWIDGET_ID
        }.getOrDefault(AppWidgetManager.INVALID_APPWIDGET_ID)
        val expectedProvider = ComponentName(this, ShortcutWidgetProvider::class.java)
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

        val store = ShortcutWidgetStore(this)
        val existing = store.load(appWidgetId)
        val isReconfiguring = existing != null
        val primaryRoot = FsPath.normalize(CollectionWidgetItemsLoader.primaryStorageRoot())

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
                val ctx = LocalContext.current
                val tick = resumeTick
                var hasAccess by remember { mutableStateOf(CollectionWidgetItemsLoader.hasStorageAccess()) }
                var quickLocations by remember { mutableStateOf<List<ShortcutQuickLocation>>(emptyList()) }
                var allowedRoots by remember { mutableStateOf(listOf(primaryRoot)) }

                val initialDir = remember(existing, primaryRoot) {
                    val existingNorm = existing?.path?.let { FsPath.normalize(it) }
                    when {
                        existingNorm != null && FsPath.isLocalFile(existingNorm) -> {
                            FsPath.parent(existingNorm)?.takeIf { it.isNotBlank() } ?: primaryRoot
                        }
                        else -> primaryRoot
                    }
                }
                var currentDir by rememberSaveable { mutableStateOf(initialDir) }
                var entries by remember { mutableStateOf<List<ShortcutPickerEntry>>(emptyList()) }

                LaunchedEffect(tick) {
                    val snapshot = withContext(Dispatchers.IO) {
                        val access = CollectionWidgetItemsLoader.hasStorageAccess()
                        val roots = AppShortcutSync.allowedLocalStorageRoots(ctx, primaryRoot)
                            .ifEmpty { listOf(primaryRoot) }
                        val locations = buildQuickLocations(ctx, primaryRoot, roots)
                        Triple(access, roots, locations)
                    }
                    hasAccess = snapshot.first
                    allowedRoots = snapshot.second
                    quickLocations = snapshot.third
                    if (currentDir != FsPath.STARRED_ROOT && allowedRoots.none { FsPath.isWithin(it, currentDir) }) {
                        currentDir = primaryRoot
                    }
                }

                LaunchedEffect(currentDir, hasAccess, tick) {
                    entries = withContext(Dispatchers.IO) {
                        if (!hasAccess) {
                            emptyList()
                        } else if (currentDir == FsPath.STARRED_ROOT) {
                            loadStarredPickerEntries(ctx, primaryRoot, allowedRoots)
                        } else {
                            loadDirectoryPickerEntries(ctx, currentDir, primaryRoot, allowedRoots)
                        }
                    }
                }

                ShortcutWidgetConfigureScreen(
                    initialConfig = existing,
                    isReconfiguring = isReconfiguring,
                    hasStorageAccess = hasAccess,
                    primaryRoot = primaryRoot,
                    allowedRoots = allowedRoots,
                    quickLocations = quickLocations,
                    currentDir = currentDir,
                    entries = entries,
                    onNavigateDir = { dir -> currentDir = dir },
                    onRequestStorageAccess = { openAllFilesAccessSettings() },
                    onConfirm = { chosen -> confirmSelection(chosen) },
                    onCancel = { cancelConfiguration() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeTick++
    }

    private fun openAllFilesAccessSettings() {
        val pkgIntent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        runCatching { startActivity(pkgIntent) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }
    }

    private fun confirmSelection(config: ShortcutWidgetConfig) {
        val appCtx = applicationContext ?: this
        ShortcutWidgetStore(appCtx).save(appWidgetId, config)
        ShortcutWidgetProvider.enqueueUpdate(appCtx, appWidgetId)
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

    companion object {
        internal fun buildQuickLocations(
            context: Context,
            primaryRoot: String,
            allowedRoots: List<String>,
        ): List<ShortcutQuickLocation> {
            val out = ArrayList<ShortcutQuickLocation>()
            val seen = HashSet<String>()
            val internalLabel = context.getString(R.string.nav_internal_storage)
            val normPrimary = FsPath.normalize(primaryRoot)
            if (seen.add(normPrimary)) {
                out += ShortcutQuickLocation(normPrimary, internalLabel)
            }

            // Standard top-level folders under internal storage when present.
            val standardFolders = listOf(
                "Download" to R.string.shortcut_downloads,
                "Documents" to R.string.shortcut_documents,
                "Pictures" to R.string.shortcut_pictures,
                "Music" to R.string.shortcut_music,
                "Movies" to R.string.shortcut_movies,
            )
            for ((dirName, labelRes) in standardFolders) {
                val f = File(normPrimary, dirName)
                if (runCatching { f.isDirectory }.getOrDefault(false)) {
                    val norm = FsPath.normalize(f.path)
                    if (seen.add(norm)) {
                        out += ShortcutQuickLocation(norm, context.getString(labelRes))
                    }
                }
            }

            // Additional mounted storage volumes (SD cards, USB drives, Linux files).
            val sm = runCatching { context.getSystemService(StorageManager::class.java) }.getOrNull()
            val volumeLabels = buildMap {
                runCatching {
                    sm?.storageVolumes?.forEach { v ->
                        val p = v.directory?.path?.let { FsPath.normalize(it) } ?: return@forEach
                        val desc = runCatching { v.getDescription(context) }.getOrNull()?.takeIf { it.isNotBlank() }
                        if (desc != null) put(p, desc)
                    }
                }
            }
            for (root in allowedRoots) {
                val norm = FsPath.normalize(root)
                if (seen.add(norm)) {
                    val label = volumeLabels[norm] ?: FsPath.name(norm).ifEmpty { norm }
                    out += ShortcutQuickLocation(norm, label)
                }
            }

            // Starred quick tab so users can also jump straight to a starred item.
            out += ShortcutQuickLocation(
                path = FsPath.STARRED_ROOT,
                label = context.getString(R.string.nav_starred),
                isStarred = true,
            )
            return out
        }

        internal fun loadDirectoryPickerEntries(
            context: Context,
            dirPath: String,
            primaryRoot: String,
            allowedRoots: List<String>,
        ): List<ShortcutPickerEntry> {
            val normDir = FsPath.normalize(dirPath)
            if (!CollectionWidgetItemsLoader.isSafeLocalPath(context, normDir, primaryRoot, allowedRoots)) {
                return emptyList()
            }
            val dir = File(normDir)
            val children = runCatching { dir.listFiles() }.getOrNull() ?: return emptyList()
            val trash = CollectionWidgetItemsLoader.trashRoot(primaryRoot)
            val result = ArrayList<ShortcutPickerEntry>(children.size)
            for (child in children) {
                val name = child.name
                if (name.startsWith(".")) continue
                val norm = FsPath.normalize(child.path)
                if (!CollectionWidgets.isEligibleWidgetPath(norm, trash)) continue
                if (!CollectionWidgetItemsLoader.isSafeLocalPath(context, norm, primaryRoot, allowedRoots)) continue
                val isDir = runCatching { child.isDirectory }.getOrDefault(false)
                val isFile = runCatching { child.isFile }.getOrDefault(false)
                if (!isDir && !isFile) continue
                val cleanName = CollectionWidgets.sanitizeDisplayName(name).ifEmpty { name }
                val kind = if (isDir) FileKind.Folder else FileKind.fromName(cleanName)
                val sizeLabel = if (isDir) {
                    ""
                } else {
                    val bytes = runCatching { child.length() }.getOrDefault(0L)
                    if (bytes > 0L) Formatter.formatShortFileSize(context, bytes) else ""
                }
                result += ShortcutPickerEntry(
                    path = norm,
                    name = cleanName,
                    isDir = isDir,
                    kind = kind,
                    sizeLabel = sizeLabel,
                    canThumbnail = !isDir && CollectionWidgets.isDecodableThumbnailName(cleanName, isDir = false),
                )
            }
            return result.sortedWith(
                compareByDescending<ShortcutPickerEntry> { it.isDir }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
                    .thenBy { it.path },
            )
        }

        internal fun loadStarredPickerEntries(
            context: Context,
            primaryRoot: String,
            allowedRoots: List<String>,
        ): List<ShortcutPickerEntry> {
            val items = CollectionWidgetItemsLoader.loadItems(
                context = context,
                collection = WidgetCollection.Starred,
                primaryRoot = primaryRoot,
                allowedRoots = allowedRoots,
            )
            return items.map { item ->
                ShortcutPickerEntry(
                    path = item.path,
                    name = item.name,
                    isDir = item.isDir,
                    kind = item.kind,
                    sizeLabel = item.subtitle,
                    canThumbnail = item.canThumbnail,
                )
            }
        }
    }
}

internal const val SHORTCUT_CONFIG_CARD_TAG = "shortcut_widget_config_card"
internal const val SHORTCUT_CONFIG_PREVIEW_TAG = "shortcut_widget_config_preview"
internal const val SHORTCUT_CONFIG_PIN_CURRENT_TAG = "shortcut_widget_pin_current_folder"
internal const val SHORTCUT_CONFIG_LABEL_FIELD_TAG = "shortcut_widget_label_field"
internal const val SHORTCUT_CONFIG_FILTER_FIELD_TAG = "shortcut_widget_filter_field"
internal const val SHORTCUT_CONFIG_ENTRY_PREFIX = "shortcut_widget_entry_"
internal const val SHORTCUT_CONFIG_SELECT_FOLDER_PREFIX = "shortcut_widget_select_folder_"

@Composable
internal fun ShortcutWidgetConfigureScreen(
    initialConfig: ShortcutWidgetConfig?,
    isReconfiguring: Boolean,
    hasStorageAccess: Boolean,
    primaryRoot: String,
    allowedRoots: List<String>,
    quickLocations: List<ShortcutQuickLocation>,
    currentDir: String,
    entries: List<ShortcutPickerEntry>,
    onNavigateDir: (String) -> Unit,
    onRequestStorageAccess: () -> Unit,
    onConfirm: (ShortcutWidgetConfig) -> Unit,
    onCancel: () -> Unit,
) {
    var selectedPath by rememberSaveable { mutableStateOf(initialConfig?.path) }
    var selectedIsDir by rememberSaveable { mutableStateOf(initialConfig?.isDir ?: true) }
    var customLabel by rememberSaveable { mutableStateOf(initialConfig?.label.orEmpty()) }
    var filterQuery by rememberSaveable { mutableStateOf("") }

    val cs = MaterialTheme.colorScheme
    val ctx = LocalContext.current
    val rootFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { rootFocus.requestFocus() }
    }

    val normalizedPrimary = FsPath.normalize(primaryRoot)
    val internalStorageLabel = stringResource(R.string.nav_internal_storage)
    val starredLabel = stringResource(R.string.nav_starred)
    val rootLabels = remember(normalizedPrimary, internalStorageLabel, quickLocations) {
        buildMap {
            put(normalizedPrimary, internalStorageLabel)
            quickLocations.filter { !it.isStarred }.forEach { loc ->
                if (!containsKey(loc.path)) put(loc.path, loc.label)
            }
        }
    }

    fun selectTarget(path: String, isDir: Boolean, defaultName: String) {
        val norm = FsPath.normalize(path)
        selectedPath = norm
        selectedIsDir = isDir
        customLabel = ShortcutWidgetConfig.sanitizeLabel(defaultName)
    }

    val currentConfig = selectedPath?.takeIf { it.isNotBlank() }?.let { p ->
        val fallbackName = rootLabels[FsPath.normalize(p)] ?: FsPath.name(FsPath.normalize(p))
        val cleanLabel = ShortcutWidgetConfig.sanitizeLabel(customLabel).ifEmpty {
            ShortcutWidgetConfig.sanitizeLabel(fallbackName)
        }
        ShortcutWidgetConfig(path = FsPath.normalize(p), label = cleanLabel, isDir = selectedIsDir)
    }

    val isStarredView = currentDir == FsPath.STARRED_ROOT
    val parentDir = remember(currentDir, allowedRoots, isStarredView) {
        if (isStarredView) {
            null
        } else {
            val normCur = FsPath.normalize(currentDir)
            val parent = FsPath.parent(normCur)
            if (parent != null && allowedRoots.any { FsPath.isWithin(it, parent) }) parent else null
        }
    }

    val currentDirLabel = remember(currentDir, rootLabels, isStarredView, starredLabel) {
        if (isStarredView) {
            starredLabel
        } else {
            val norm = FsPath.normalize(currentDir)
            rootLabels[norm] ?: FsPath.name(norm).ifEmpty { norm }
        }
    }

    val currentBreadcrumb = remember(currentDir, rootLabels, isStarredView, starredLabel) {
        if (isStarredView) starredLabel else FsPath.friendlyPath(currentDir, rootLabels)
    }

    val filteredEntries = remember(entries, filterQuery) {
        val q = filterQuery.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) entries else entries.filter { it.name.lowercase(Locale.ROOT).contains(q) }
    }

    // Decode miniature preview thumbnail off the main thread when a photo/video file is selected.
    var previewThumbnail by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(selectedPath, selectedIsDir, hasStorageAccess) {
        val p = selectedPath
        if (p == null || selectedIsDir || !hasStorageAccess || !FsPath.isLocalFile(p)) {
            previewThumbnail = null
        } else {
            val fileName = FsPath.name(p)
            if (!CollectionWidgets.isDecodableThumbnailName(fileName, isDir = false)) {
                previewThumbnail = null
            } else {
                previewThumbnail = withContext(Dispatchers.IO) {
                    val kind = FileKind.fromName(fileName)
                    val item = WidgetFileItem(
                        path = p,
                        name = fileName,
                        isDir = false,
                        kind = kind,
                        size = 0L,
                        modified = 0L,
                        subtitle = "",
                        isRemote = false,
                        isArchive = false,
                        isApk = false,
                        canThumbnail = true,
                    )
                    CollectionWidgetItemsLoader.decodeThumbnail(ctx, item, 96, 96, 16f)
                }
            }
        }
    }

    Surface(
        modifier = Modifier
            .testTag(SHORTCUT_CONFIG_CARD_TAG)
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
                    ev.key == Key.Enter && (ev.isCtrlPressed || ev.isMetaPressed) && currentConfig != null -> {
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
            val extraWide = maxWidth >= 960.dp
            val wideDesktop = maxWidth >= 720.dp
            val horizontalPad = if (wideDesktop) 24.dp else 16.dp

            Column(modifier = Modifier.fillMaxSize()) {
                // Full-width header bar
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
                            text = stringResource(R.string.widget_shortcut_configure_title),
                            style = MaterialTheme.typography.headlineSmall,
                            color = cs.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.widget_shortcut_configure_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

                // Body: full-width 3-pane desktop browser on >= 960dp, 2-pane on >= 720dp, stacked on compact windows.
                if (extraWide) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = horizontalPad, vertical = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        if (hasStorageAccess && quickLocations.isNotEmpty()) {
                            ShortcutQuickLocationsSidebar(
                                modifier = Modifier
                                    .width(220.dp)
                                    .fillMaxHeight(),
                                quickLocations = quickLocations,
                                currentDir = currentDir,
                                onNavigateDir = { dir ->
                                    filterQuery = ""
                                    onNavigateDir(dir)
                                },
                            )
                        }
                        ShortcutBrowserPane(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            hasStorageAccess = hasStorageAccess,
                            quickLocations = emptyList(),
                            currentDir = currentDir,
                            currentDirLabel = currentDirLabel,
                            currentBreadcrumb = currentBreadcrumb,
                            parentDir = parentDir,
                            isStarredView = isStarredView,
                            inlineToolbarFilter = true,
                            filterQuery = filterQuery,
                            onFilterChange = { filterQuery = it },
                            entries = filteredEntries,
                            hasAnyEntries = entries.isNotEmpty(),
                            selectedPath = selectedPath,
                            onNavigateDir = { dir ->
                                filterQuery = ""
                                onNavigateDir(dir)
                            },
                            onSelectTarget = { path, isDir, label -> selectTarget(path, isDir, label) },
                            onRequestStorageAccess = onRequestStorageAccess,
                        )
                        ShortcutPreviewPane(
                            modifier = Modifier
                                .width(320.dp)
                                .fillMaxHeight(),
                            config = currentConfig,
                            customLabel = customLabel,
                            onCustomLabelChange = { customLabel = it.take(64) },
                            previewThumbnail = previewThumbnail,
                            rootLabels = rootLabels,
                        )
                    }
                } else if (wideDesktop) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = horizontalPad, vertical = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        ShortcutBrowserPane(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            hasStorageAccess = hasStorageAccess,
                            quickLocations = quickLocations,
                            currentDir = currentDir,
                            currentDirLabel = currentDirLabel,
                            currentBreadcrumb = currentBreadcrumb,
                            parentDir = parentDir,
                            isStarredView = isStarredView,
                            inlineToolbarFilter = false,
                            filterQuery = filterQuery,
                            onFilterChange = { filterQuery = it },
                            entries = filteredEntries,
                            hasAnyEntries = entries.isNotEmpty(),
                            selectedPath = selectedPath,
                            onNavigateDir = { dir ->
                                filterQuery = ""
                                onNavigateDir(dir)
                            },
                            onSelectTarget = { path, isDir, label -> selectTarget(path, isDir, label) },
                            onRequestStorageAccess = onRequestStorageAccess,
                        )
                        ShortcutPreviewPane(
                            modifier = Modifier
                                .width(296.dp)
                                .fillMaxHeight(),
                            config = currentConfig,
                            customLabel = customLabel,
                            onCustomLabelChange = { customLabel = it.take(64) },
                            previewThumbnail = previewThumbnail,
                            rootLabels = rootLabels,
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = horizontalPad, vertical = 12.dp),
                    ) {
                        ShortcutBrowserPane(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            hasStorageAccess = hasStorageAccess,
                            quickLocations = quickLocations,
                            currentDir = currentDir,
                            currentDirLabel = currentDirLabel,
                            currentBreadcrumb = currentBreadcrumb,
                            parentDir = parentDir,
                            isStarredView = isStarredView,
                            inlineToolbarFilter = false,
                            filterQuery = filterQuery,
                            onFilterChange = { filterQuery = it },
                            entries = filteredEntries,
                            hasAnyEntries = entries.isNotEmpty(),
                            selectedPath = selectedPath,
                            onNavigateDir = { dir ->
                                filterQuery = ""
                                onNavigateDir(dir)
                            },
                            onSelectTarget = { path, isDir, label -> selectTarget(path, isDir, label) },
                            onRequestStorageAccess = onRequestStorageAccess,
                        )
                        Spacer(Modifier.height(10.dp))
                        ShortcutCompactPreviewStrip(
                            config = currentConfig,
                            customLabel = customLabel,
                            onCustomLabelChange = { customLabel = it.take(64) },
                            previewThumbnail = previewThumbnail,
                        )
                    }
                }

                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

                // Full-width bottom action bar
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
                        onClick = { currentConfig?.let(onConfirm) },
                        enabled = currentConfig != null,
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
private fun ShortcutQuickLocationsSidebar(
    modifier: Modifier,
    quickLocations: List<ShortcutQuickLocation>,
    currentDir: String,
    onNavigateDir: (String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val dark = LocalIsDarkTheme.current
    val scrollState = rememberScrollState()

    Surface(
        modifier = modifier.border(1.dp, cs.outlineVariant.copy(alpha = 0.45f), RoundedCornerShape(16.dp)),
        shape = RoundedCornerShape(16.dp),
        color = cs.surfaceContainer,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                quickLocations.forEach { loc ->
                    val active = FsPath.normalize(currentDir) == FsPath.normalize(loc.path)
                    val interaction = remember { MutableInteractionSource() }
                    val hovered by interaction.collectIsHoveredAsState()
                    val focused by interaction.collectIsFocusedAsState()
                    val bg = when {
                        active -> cs.secondaryContainer
                        hovered -> cs.surfaceContainerHigh
                        else -> Color.Transparent
                    }
                    val borderColor = if (focused) cs.primary else Color.Transparent
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize()
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(bg)
                            .border(width = if (focused) 2.dp else 0.dp, color = borderColor, shape = RoundedCornerShape(12.dp))
                            .hoverable(interaction)
                            .pointerHoverIcon(PointerIcon.Hand)
                            .selectable(
                                selected = active,
                                interactionSource = interaction,
                                indication = null,
                                role = Role.Tab,
                                onClick = { onNavigateDir(loc.path) },
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (loc.isStarred) {
                            Icon(
                                imageVector = Icons.Filled.Star,
                                contentDescription = null,
                                tint = if (dark) Color(0xFFFBBF24) else Color(0xFFD97706),
                                modifier = Modifier.size(18.dp),
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Outlined.Folder,
                                contentDescription = null,
                                tint = if (active) cs.onSecondaryContainer else shortcutKindTint(FileKind.Folder, dark),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = loc.label,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = if (active) cs.onSecondaryContainer else cs.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            VerticalScrollbar(
                state = scrollState,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight(),
                tag = "shortcut_widget_sidebar",
            )
        }
    }
}

@Composable
private fun ShortcutBrowserPane(
    modifier: Modifier,
    hasStorageAccess: Boolean,
    quickLocations: List<ShortcutQuickLocation>,
    currentDir: String,
    currentDirLabel: String,
    currentBreadcrumb: String,
    parentDir: String?,
    isStarredView: Boolean,
    inlineToolbarFilter: Boolean,
    filterQuery: String,
    onFilterChange: (String) -> Unit,
    entries: List<ShortcutPickerEntry>,
    hasAnyEntries: Boolean,
    selectedPath: String?,
    onNavigateDir: (String) -> Unit,
    onSelectTarget: (path: String, isDir: Boolean, label: String) -> Unit,
    onRequestStorageAccess: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val dark = LocalIsDarkTheme.current

    Column(modifier = modifier) {
        if (!hasStorageAccess) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                shape = RoundedCornerShape(16.dp),
                color = cs.surfaceContainer,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Folder,
                        contentDescription = null,
                        tint = cs.primary,
                        modifier = Modifier.size(40.dp),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.widget_permission_needed_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = cs.onSurface,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.widget_shortcut_allow_access_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = onRequestStorageAccess,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Text(
                            text = stringResource(R.string.widget_shortcut_allow_access_button),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
            return
        }

        // Quick-access root & standard folder chips
        if (quickLocations.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                quickLocations.forEach { loc ->
                    val active = FsPath.normalize(currentDir) == FsPath.normalize(loc.path)
                    FilterChip(
                        selected = active,
                        onClick = { onNavigateDir(loc.path) },
                        label = { Text(loc.label, maxLines = 1, softWrap = false) },
                        leadingIcon = {
                            if (loc.isStarred) {
                                Icon(
                                    imageVector = Icons.Filled.Star,
                                    contentDescription = null,
                                    tint = if (dark) Color(0xFFFBBF24) else Color(0xFFD97706),
                                    modifier = Modifier.size(16.dp),
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Outlined.Folder,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        },
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .pointerHoverIcon(PointerIcon.Hand),
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        // Path breadcrumb + Up button (+ inline filter on wide desktop windows)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val upTooltip = stringResource(R.string.widget_shortcut_up_folder_tooltip)
            ActionTooltip(text = upTooltip) {
                IconButton(
                    onClick = { parentDir?.let(onNavigateDir) },
                    enabled = parentDir != null,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ArrowUpward,
                        contentDescription = upTooltip,
                    )
                }
            }
            Text(
                text = currentBreadcrumb,
                style = MaterialTheme.typography.titleSmall,
                color = cs.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (inlineToolbarFilter) {
                ShortcutFilterField(
                    filterQuery = filterQuery,
                    onFilterChange = onFilterChange,
                    modifier = Modifier
                        .widthIn(min = 220.dp, max = 320.dp)
                        .fillMaxWidth(0.42f),
                )
            }
        }

        if (!inlineToolbarFilter) {
            Spacer(Modifier.height(6.dp))
            ShortcutFilterField(
                filterQuery = filterQuery,
                onFilterChange = onFilterChange,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Prominent "Pin this folder: <name>" card when browsing any real folder
        if (!isStarredView) {
            Spacer(Modifier.height(8.dp))
            val curSelected = selectedPath != null && FsPath.normalize(selectedPath) == FsPath.normalize(currentDir)
            val interaction = remember { MutableInteractionSource() }
            val hovered by interaction.collectIsHoveredAsState()
            val focused by interaction.collectIsFocusedAsState()
            Row(
                modifier = Modifier
                    .testTag(SHORTCUT_CONFIG_PIN_CURRENT_TAG)
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .defaultMinSize(minWidth = 48.dp, minHeight = 52.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        when {
                            curSelected -> cs.secondaryContainer
                            hovered -> cs.surfaceContainerHigh
                            else -> cs.surfaceContainer
                        },
                    )
                    .border(
                        width = if (focused) 2.dp else 1.dp,
                        color = when {
                            focused -> cs.primary
                            curSelected -> cs.primary.copy(alpha = 0.45f)
                            else -> cs.outlineVariant.copy(alpha = 0.5f)
                        },
                        shape = RoundedCornerShape(14.dp),
                    )
                    .hoverable(interaction)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .selectable(
                        selected = curSelected,
                        interactionSource = interaction,
                        indication = null,
                        role = Role.RadioButton,
                        onClick = { onSelectTarget(currentDir, true, currentDirLabel) },
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Folder,
                    contentDescription = null,
                    tint = shortcutKindTint(FileKind.Folder, dark),
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = stringResource(R.string.widget_shortcut_pin_current_folder, currentDirLabel),
                    style = MaterialTheme.typography.titleSmall,
                    color = if (curSelected) cs.onSecondaryContainer else cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Icon(
                    imageVector = if (curSelected) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                    contentDescription = null,
                    tint = if (curSelected) cs.primary else cs.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        // Scrollable directory contents with visible desktop scrollbar
        val listState = rememberLazyListState()
        Surface(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .border(1.dp, cs.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(16.dp)),
            shape = RoundedCornerShape(16.dp),
            color = cs.surfaceContainer,
        ) {
            if (entries.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(
                            if (hasAnyEntries && filterQuery.isNotBlank()) {
                                R.string.widget_shortcut_no_matches
                            } else {
                                R.string.widget_shortcut_folder_empty
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                Box(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(end = 10.dp)
                            .selectableGroup(),
                        contentPadding = PaddingValues(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(entries, key = { it.path }) { entry ->
                            val isSelected = selectedPath != null &&
                                FsPath.normalize(selectedPath) == FsPath.normalize(entry.path)
                            ShortcutPickerEntryRow(
                                entry = entry,
                                selected = isSelected,
                                onRowClick = {
                                    if (entry.isDir) {
                                        onNavigateDir(entry.path)
                                    } else {
                                        onSelectTarget(entry.path, false, entry.name)
                                    }
                                },
                                onSelectEntry = { onSelectTarget(entry.path, entry.isDir, entry.name) },
                            )
                        }
                    }
                    VerticalScrollbar(
                        state = listState,
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .fillMaxHeight(),
                        tag = "shortcut_widget_browser",
                    )
                }
            }
        }
    }
}

@Composable
private fun ShortcutFilterField(
    filterQuery: String,
    onFilterChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = filterQuery,
        onValueChange = onFilterChange,
        singleLine = true,
        placeholder = {
            Text(
                text = stringResource(R.string.widget_shortcut_filter_placeholder),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
        trailingIcon = if (filterQuery.isNotEmpty()) {
            {
                val clearText = stringResource(R.string.widget_shortcut_clear_filter)
                ActionTooltip(text = clearText) {
                    IconButton(
                        onClick = { onFilterChange("") },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = clearText)
                    }
                }
            }
        } else {
            null
        },
        shape = RoundedCornerShape(14.dp),
        modifier = modifier.testTag(SHORTCUT_CONFIG_FILTER_FIELD_TAG),
    )
}

@Composable
private fun ShortcutPickerEntryRow(
    entry: ShortcutPickerEntry,
    selected: Boolean,
    onRowClick: () -> Unit,
    onSelectEntry: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val dark = LocalIsDarkTheme.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()

    val bg = when {
        selected -> cs.secondaryContainer
        hovered -> cs.surfaceContainerHigh
        else -> cs.surfaceContainerLowest
    }
    val borderColor = when {
        focused -> cs.primary
        selected -> cs.primary.copy(alpha = 0.4f)
        else -> Color.Transparent
    }

    Row(
        modifier = Modifier
            .testTag(SHORTCUT_CONFIG_ENTRY_PREFIX + entry.name)
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .defaultMinSize(minWidth = 48.dp, minHeight = 52.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(width = if (focused) 2.dp else 1.dp, color = borderColor, shape = RoundedCornerShape(12.dp))
            .hoverable(interaction)
            .pointerHoverIcon(PointerIcon.Hand)
            .selectable(
                selected = selected,
                interactionSource = interaction,
                indication = null,
                role = Role.RadioButton,
                onClick = onRowClick,
            )
            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(cs.surfaceContainerLow),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = shortcutKindIcon(entry.kind),
                contentDescription = null,
                tint = shortcutKindTint(entry.kind, dark),
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        val ctx = LocalContext.current
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.name,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = if (selected) cs.onSecondaryContainer else cs.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = if (entry.isDir) {
                CollectionWidgetItemsLoader.localizedLabel(ctx, FileKind.Folder)
            } else {
                entry.sizeLabel.ifEmpty { CollectionWidgetItemsLoader.localizedLabel(ctx, entry.kind) }
            }
            Text(
                text = meta,
                style = MaterialTheme.typography.bodySmall,
                color = if (selected) cs.onSecondaryContainer.copy(alpha = 0.8f) else cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (entry.isDir) {
            val selectTooltip = stringResource(R.string.widget_shortcut_select_folder_tooltip)
            ActionTooltip(text = selectTooltip) {
                IconButton(
                    onClick = onSelectEntry,
                    modifier = Modifier
                        .testTag(SHORTCUT_CONFIG_SELECT_FOLDER_PREFIX + entry.name)
                        .minimumInteractiveComponentSize()
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(
                        imageVector = if (selected) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                        contentDescription = selectTooltip,
                        tint = if (selected) cs.primary else cs.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier.size(48.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (selected) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                    contentDescription = null,
                    tint = if (selected) cs.primary else cs.onSurfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun ShortcutPreviewPane(
    modifier: Modifier,
    config: ShortcutWidgetConfig?,
    customLabel: String,
    onCustomLabelChange: (String) -> Unit,
    previewThumbnail: Bitmap?,
    rootLabels: Map<String, String>,
) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.Top,
    ) {
        Text(
            text = stringResource(R.string.widget_configure_preview_label),
            style = MaterialTheme.typography.labelLarge,
            color = cs.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 10.dp),
        )
        Surface(
            modifier = Modifier
                .testTag(SHORTCUT_CONFIG_PREVIEW_TAG)
                .fillMaxWidth()
                .border(1.dp, cs.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(20.dp)),
            shape = RoundedCornerShape(20.dp),
            color = cs.surfaceContainer,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                ShortcutTilePreviewBox(
                    config = config,
                    previewThumbnail = previewThumbnail,
                )
                Spacer(Modifier.height(14.dp))
                Text(
                    text = when {
                        config == null -> stringResource(R.string.widget_shortcut_no_selection)
                        config.isDir -> stringResource(R.string.widget_shortcut_target_folder)
                        else -> stringResource(R.string.widget_shortcut_target_file)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (config != null) cs.primary else cs.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                if (config != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = FsPath.friendlyPath(config.path, rootLabels),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Spacer(Modifier.height(18.dp))

        OutlinedTextField(
            value = customLabel,
            onValueChange = onCustomLabelChange,
            enabled = config != null,
            singleLine = true,
            label = { Text(stringResource(R.string.widget_shortcut_label_field)) },
            placeholder = { Text(stringResource(R.string.widget_shortcut_label_hint)) },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .testTag(SHORTCUT_CONFIG_LABEL_FIELD_TAG)
                .fillMaxWidth(),
        )
    }
}

@Composable
private fun ShortcutCompactPreviewStrip(
    config: ShortcutWidgetConfig?,
    customLabel: String,
    onCustomLabelChange: (String) -> Unit,
    previewThumbnail: Bitmap?,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .testTag(SHORTCUT_CONFIG_PREVIEW_TAG)
            .fillMaxWidth()
            .border(1.dp, cs.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(16.dp)),
        shape = RoundedCornerShape(16.dp),
        color = cs.surfaceContainer,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ShortcutTilePreviewBox(
                config = config,
                previewThumbnail = previewThumbnail,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = when {
                        config == null -> stringResource(R.string.widget_shortcut_no_selection)
                        config.isDir -> stringResource(R.string.widget_shortcut_target_folder)
                        else -> stringResource(R.string.widget_shortcut_target_file)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (config != null) cs.primary else cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = customLabel,
                    onValueChange = onCustomLabelChange,
                    enabled = config != null,
                    singleLine = true,
                    label = { Text(stringResource(R.string.widget_shortcut_label_field)) },
                    placeholder = { Text(stringResource(R.string.widget_shortcut_label_hint)) },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .testTag(SHORTCUT_CONFIG_LABEL_FIELD_TAG)
                        .fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun ShortcutTilePreviewBox(
    config: ShortcutWidgetConfig?,
    previewThumbnail: Bitmap?,
) {
    val cs = MaterialTheme.colorScheme
    val dark = LocalIsDarkTheme.current
    val kind = when {
        config == null -> FileKind.Folder
        config.isDir -> FileKind.Folder
        else -> FileKind.fromName(FsPath.name(config.path))
    }
    val tileLabel = config?.resolvedLabel() ?: stringResource(R.string.widget_shortcut_tile_placeholder)

    Surface(
        modifier = Modifier
            .size(84.dp)
            .border(1.dp, cs.outlineVariant, RoundedCornerShape(22.dp)),
        shape = RoundedCornerShape(22.dp),
        color = cs.surfaceContainerLowest,
        tonalElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(6.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(modifier = Modifier.size(44.dp)) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(12.dp))
                        .background(cs.surfaceContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    if (previewThumbnail != null) {
                        Image(
                            bitmap = previewThumbnail.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                        if (kind == FileKind.Video) {
                            Icon(
                                imageVector = Icons.Outlined.PlayCircleOutline,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    } else {
                        Icon(
                            imageVector = shortcutKindIcon(kind),
                            contentDescription = null,
                            tint = shortcutKindTint(kind, dark),
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .size(16.dp)
                        .align(Alignment.BottomEnd)
                        .clip(CircleShape)
                        .background(cs.surfaceContainerLowest)
                        .padding(1.5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_widget_wayfinder_logo),
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = tileLabel,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                color = cs.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private fun shortcutKindIcon(kind: FileKind): ImageVector = when (kind) {
    FileKind.Folder -> Icons.Outlined.Folder
    FileKind.Image -> Icons.Outlined.Image
    FileKind.Video -> Icons.Outlined.VideoFile
    FileKind.Audio -> Icons.Outlined.AudioFile
    FileKind.Pdf -> Icons.Outlined.PictureAsPdf
    FileKind.Document -> Icons.Outlined.Description
    FileKind.Sheet -> Icons.Outlined.TableChart
    FileKind.Slides -> Icons.Outlined.Slideshow
    FileKind.Archive -> Icons.Outlined.FolderZip
    FileKind.Code -> Icons.Outlined.Code
    FileKind.Apk -> Icons.Outlined.Android
    FileKind.Text, FileKind.Other -> Icons.AutoMirrored.Outlined.InsertDriveFile
}

private fun shortcutKindTint(kind: FileKind, dark: Boolean): Color = when (kind) {
    FileKind.Folder -> if (dark) Color(0xFF8AB4F8) else Color(0xFF2B57B5)
    FileKind.Image -> if (dark) Color(0xFF81C995) else Color(0xFF137333)
    FileKind.Video -> if (dark) Color(0xFFF28B82) else Color(0xFFB31412)
    FileKind.Audio -> if (dark) Color(0xFFC58AF9) else Color(0xFF7627BB)
    FileKind.Pdf -> if (dark) Color(0xFFF28B82) else Color(0xFFB31412)
    FileKind.Document -> if (dark) Color(0xFF669DF6) else Color(0xFF175ABC)
    FileKind.Sheet -> if (dark) Color(0xFF81C995) else Color(0xFF137333)
    FileKind.Slides -> if (dark) Color(0xFFFDD663) else Color(0xFF9A6700)
    FileKind.Archive -> if (dark) Color(0xFFFDD663) else Color(0xFF7A5E00)
    FileKind.Code -> if (dark) Color(0xFF78D9EC) else Color(0xFF007B83)
    FileKind.Apk -> if (dark) Color(0xFF81C995) else Color(0xFF188038)
    FileKind.Text, FileKind.Other -> if (dark) Color(0xFF9AA0A6) else Color(0xFF5F6368)
}
