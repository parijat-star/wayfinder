// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import com.droid.wayfinder.R
import com.droid.wayfinder.data.ColorTag
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.MediaPreviewLoader
import com.droid.wayfinder.data.formatSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun PreviewPane(vm: BrowserViewModel, s: AppState, modifier: Modifier) {
    val cs = MaterialTheme.colorScheme
    val focusCoord = LocalFocusCoordinator.current
    val closeRequester = remember { FocusRequester() }
    androidx.compose.runtime.DisposableEffect(closeRequester) {
        focusCoord.activePreviewFirstRequester = closeRequester
        onDispose {
            if (focusCoord.activePreviewFirstRequester === closeRequester) {
                focusCoord.activePreviewFirstRequester = null
            }
        }
    }
    val tab = s.active
    val sel = tab.selectedEntries(s.showHidden)
    Surface(modifier, shape = RoundedCornerShape(16.dp), color = cs.surfaceContainerLowest) {
        val scroll = rememberScrollState()
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.details_pane_title), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    val closeDetailsDesc = stringResource(R.string.action_close_details)
                    ActionTooltip(stringResource(R.string.tooltip_close_details)) {
                        IconButton(
                            { vm.togglePreview() },
                            Modifier.size(48.dp).focusRequester(closeRequester).focusRing(CircleShape),
                        ) {
                            Icon(Icons.Outlined.Close, closeDetailsDesc, Modifier.size(18.dp))
                        }
                    }
                }
            val locale = activeLocale()
            when (sel.size) {
                0 -> {
                    val itemCount = if (tab.path == FsPath.RECENTS_ROOT) tab.visible(s.showHidden).size else tab.entries.size
                    Preview(null, s.titleOf(tab.path).ifEmpty { "/" }, stringResource(R.string.file_kind_folder))
                    Fact(stringResource(R.string.preview_items_label), formatLocalizedNumber(itemCount.toLong(), locale))
                    Fact(stringResource(R.string.preview_location_label), s.titleOf(tab.path))
                }
                1 -> {
                    val e = sel[0]
                    Preview(null, e.name, e.kind.localizedLabel(), e, vm)
                    Fact(stringResource(R.string.preview_type_label), e.localizedTypeLabel())
                    if (e.isEncrypted) Fact(stringResource(R.string.preview_encryption_label), stringResource(R.string.archive_password_protected))
                    e.subtitle?.takeIf { it.isNotBlank() }?.let { Fact(stringResource(R.string.preview_summary_label), it) }
                    if (!e.isDir) Fact(stringResource(R.string.properties_size_label), formatSize(e.size, locale))
                    Fact(stringResource(R.string.properties_modified_label), formatDateFull(e.modified, locale))
                    Fact(stringResource(R.string.preview_location_label), s.displayPath(FsPath.parent(e.path) ?: e.path, " / "))
                    val inTrash = vm.isInTrash(e.path) || vm.isInTrash(tab.path)
                    if (FsPath.isLocalFile(e.path)) PosixFact(e)
                    if (!e.isServer && !e.isShare && !inTrash) MarksEditor(vm, s, e)
                    val btnPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                    val btnMod = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(RoundedCornerShape(20.dp))
                    FlowRow(
                        Modifier.padding(top = 16.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PreviewActionButton(stringResource(R.string.action_open), btnMod, btnPadding) { vm.openSelection() }
                        if (FsPath.isOneDrive(e.path)) {
                            PreviewActionButton(stringResource(R.string.onedrive_action_open_web), btnMod, btnPadding) { vm.openInOneDriveWeb(e.path) }
                        }
                        if (FsPath.isDropbox(e.path)) {
                            PreviewActionButton(stringResource(R.string.dropbox_action_open_web), btnMod, btnPadding) { vm.openInDropboxWeb(e.path) }
                        }
                        if (FsPath.isLocalFile(e.path) && !e.isDir && !inTrash) {
                            PreviewActionButton(stringResource(R.string.action_share), btnMod, btnPadding) { vm.share() }
                        }
                        if (!e.isServer && !e.isShare && !FsPath.isZip(e.path) && !FsPath.isVirtual(e.path) && !inTrash) {
                            val pinned = e.path in s.pins
                            PreviewActionButton(stringResource(if (pinned) R.string.action_unpin else R.string.action_pin), btnMod, btnPadding) {
                                vm.togglePin(e.path)
                            }
                        }
                        if (!e.isServer && !e.isShare && !FsPath.isZip(e.path) && !inTrash) {
                            PreviewActionButton(stringResource(R.string.action_rename), btnMod, btnPadding) { vm.requestRename() }
                        }
                    }
                    if (!e.isDir && !e.isLink && FsPath.isLocalFile(e.path) && (e.kind == FileKind.Text || e.kind == FileKind.Code)) TextSnippet(vm, e)
                }
                else -> {
                    Preview(null, icuStringResource(R.string.selected_count_plural, sel.size), stringResource(R.string.preview_multiple_subtitle))
                    Fact(stringResource(R.string.preview_total_size_label), formatSize(sel.filter { !it.isDir }.sumOf { it.size }, locale))
                    Fact(stringResource(R.string.preview_folders_label), formatLocalizedNumber(sel.count { it.isDir }.toLong(), locale))
                    Fact(stringResource(R.string.properties_files_label), formatLocalizedNumber(sel.count { !it.isDir }.toLong(), locale))
                }
            }
            }
            ColumnScrollbar(scroll, Modifier.align(Alignment.CenterEnd))
        }
    }
}

@Composable
private fun Preview(
    imagePath: String?,
    name: String,
    kindLabel: String,
    entry: com.droid.wayfinder.data.FileEntry? = null,
    vm: BrowserViewModel? = null,
) {
    val cs = MaterialTheme.colorScheme
    val ctx = LocalContext.current
    val canQuickLook = entry != null && vm != null && !entry.isServer && !entry.isShare
    val quickLookLabel = stringResource(R.string.action_quick_look)
    val audioArt by produceState<ImageBitmap?>(null, entry?.path, entry?.modified, entry?.isLink, entry?.mode) {
        value = if (
            entry != null &&
            vm != null &&
            !entry.isDir &&
            !entry.isLink &&
            entry.kind == FileKind.Audio &&
            FsPath.isLocalFile(entry.path)
        ) {
            withContext(Dispatchers.IO) {
                if (!vm.isSafeLocalRegularFile(entry)) return@withContext null
                val meta = MediaPreviewLoader.extractFallbackAudioMetadata(ctx, Uri.fromFile(File(entry.path)))
                MediaPreviewLoader.decodeArtworkBitmap(meta.artworkBytes, maxEdgePx = 480)?.asImageBitmap()
            }
        } else {
            null
        }
    }
    Box(
        Modifier.padding(top = 12.dp).fillMaxWidth().aspectRatio(1.5f)
            .clip(RoundedCornerShape(16.dp)).background(cs.surfaceContainerLow)
            .then(
                if (canQuickLook) {
                    Modifier.focusRing(RoundedCornerShape(16.dp))
                        .clickable(role = Role.Button, onClickLabel = quickLookLabel) { vm.toggleQuickLook() }
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (entry != null && vm != null && vm.canThumbnail(entry)) {
            // Local and network/cloud (SMB, NAS, WebDAV, FTP, SAF) images and videos.
            EntryThumbnail(vm, entry, sizePx = 720, iconSize = 64.dp, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else if (audioArt != null) {
            Image(
                bitmap = audioArt!!,
                contentDescription = stringResource(R.string.quicklook_album_art),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (imagePath != null) {
            AsyncImage(
                remember(imagePath) { ImageRequest.Builder(ctx).data(File(imagePath)).size(720).build() },
                name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
            )
        } else {
            val k = entry?.kind ?: FileKind.Folder
            Icon(entry?.icon() ?: k.icon(), null, Modifier.size(64.dp), tint = entry?.tint() ?: k.tint())
        }
    }
    Text(name, Modifier.padding(top = 12.dp, bottom = 8.dp), style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
}

/** POSIX mode summary, e.g. `-rw-rw---- (0660) • uid 1000 / gid 1015`. */
@Composable
private fun PosixFact(e: FileEntry) {
    val info by produceState<com.droid.wayfinder.data.PosixInfo?>(null, e.path, e.modified) {
        value = withContext(Dispatchers.IO) { FileInfo.lstat(e.path) }
    }
    info?.let { p -> Fact(stringResource(R.string.preview_mode_label), "${FileInfo.posixString(p.mode)} (${FileInfo.octal(p.mode)})\nuid ${p.uid} / gid ${p.gid}", mono = true) }
}

/** Star, pin, and color-tag chips for one item. */
@Composable
private fun MarksEditor(vm: BrowserViewModel, s: AppState, e: FileEntry) {
    val cs = MaterialTheme.colorScheme
    val starred = s.marks.isStarred(e.path)
    val pinned = e.path in s.pins
    val tags = s.marks.tagsOf(e.path)
    Column(Modifier.padding(top = 10.dp)) {
        Text(stringResource(R.string.preview_tags_label), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
        FlowRow(
            Modifier.padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (!FsPath.isVirtual(e.path) && !FsPath.isZip(e.path)) {
                val pinDesc = stringResource(if (pinned) R.string.action_unpin_from_sidebar else R.string.action_pin_to_sidebar)
                ActionTooltip(pinDesc) {
                    Box(
                        Modifier.size(48.dp)
                            .focusRing(CircleShape)
                            .semantics {
                                role = Role.Checkbox
                                this.selected = pinned
                            }
                            .clip(CircleShape)
                            .clickable(role = Role.Checkbox, onClickLabel = pinDesc) { vm.togglePin(e.path) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (pinned) androidx.compose.material.icons.Icons.Filled.PushPin else androidx.compose.material.icons.Icons.Outlined.PushPin,
                            pinDesc,
                            Modifier.size(20.dp),
                            tint = if (pinned) cs.primary else cs.onSurfaceVariant,
                        )
                    }
                }
            }
            val starDesc = stringResource(if (starred) R.string.action_remove_from_starred else R.string.action_add_to_starred)
            ActionTooltip(starDesc) {
                Box(
                    Modifier.size(48.dp)
                        .focusRing(CircleShape)
                        .semantics {
                            role = Role.Checkbox
                            this.selected = starred
                        }
                        .clip(CircleShape)
                        .clickable(role = Role.Checkbox, onClickLabel = starDesc) { vm.toggleStar(listOf(e.path)) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (starred) Icons.Filled.Star else Icons.Outlined.StarOutline,
                        starDesc,
                        Modifier.size(20.dp),
                        tint = if (starred) StarColor else cs.onSurfaceVariant,
                    )
                }
            }
            ColorTag.entries.forEach { t ->
                val on = t in tags
                val tagLabel = t.localizedLabel()
                val tagDesc = stringResource(if (on) R.string.action_remove_color_tag else R.string.action_add_color_tag, tagLabel)
                val tagTooltip = stringResource(R.string.tooltip_color_tag, tagLabel)
                val tagA11y = stringResource(R.string.a11y_color_tag, tagLabel)
                ActionTooltip(tagTooltip) {
                    Box(
                        Modifier.size(48.dp)
                            .focusRing(CircleShape)
                            .semantics {
                                role = Role.Checkbox
                                this.selected = on
                                contentDescription = tagA11y
                            }
                            .clip(CircleShape)
                            .clickable(role = Role.Checkbox, onClickLabel = tagDesc) { vm.toggleTag(t, listOf(e.path)) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(28.dp).clip(CircleShape)
                                .background(Color(t.argb).copy(alpha = if (on) 1f else 0.25f))
                                .then(if (on) Modifier.border(2.dp, cs.onSurface.copy(alpha = 0.5f), CircleShape) else Modifier),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (on) Icon(Icons.Filled.Check, tagLabel, Modifier.size(14.dp), tint = Color.White)
                        }
                    }
                }
            }
        }
    }
    if (tags.isNotEmpty()) {
        val tagSummary = tags.sortedBy { it.ordinal }.map { it.localizedLabel() }.joinToString(" • ")
        Text(
            tagSummary, Modifier.padding(start = 84.dp, top = 4.dp),
            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant,
        )
    }
}

/** First lines of a text/code file. */
@Composable
private fun TextSnippet(vm: BrowserViewModel, e: FileEntry) {
    val cs = MaterialTheme.colorScheme
    val text by produceState<String?>(null, e.path, e.modified, e.isLink, e.mode) {
        value = withContext(Dispatchers.IO) {
            if (!vm.isSafeLocalRegularFile(e)) return@withContext null
            runCatching {
                File(e.path).inputStream().use { inp ->
                    val buf = ByteArray(1200)
                    val n = inp.read(buf).coerceAtLeast(0)
                    String(buf, 0, n, Charsets.UTF_8).lines().take(14).joinToString("\n")
                }
            }.getOrNull()
        }
    }
    val t = text?.takeIf { it.isNotBlank() } ?: return
    Text(stringResource(R.string.preview_section_heading), Modifier.padding(top = 16.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
    Surface(shape = RoundedCornerShape(10.dp), color = cs.surfaceContainerLow) {
        Text(t, Modifier.fillMaxWidth().padding(10.dp), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, maxLines = 14)
    }
}

@Composable
private fun PreviewActionButton(
    label: String,
    modifier: Modifier,
    contentPadding: PaddingValues,
    onClick: () -> Unit,
) {
    FilledTonalButton(onClick, modifier = modifier, contentPadding = contentPadding) {
        Text(
            text = label,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun Fact(label: String, value: String, mono: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(
            text = label,
            modifier = Modifier.widthIn(min = 84.dp, max = 128.dp).padding(end = 8.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontFamily = if (mono) FontFamily.Monospace else null)
    }
}
