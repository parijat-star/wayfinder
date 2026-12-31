// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.droid.wayfinder.R
import com.droid.wayfinder.data.Checksums
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.MediaPreviewSupport
import com.droid.wayfinder.data.SortKey
import com.droid.wayfinder.data.sortEntries
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TEXT_PREVIEW_BYTES = 256 * 1024
private const val PDF_PREVIEW_PAGES = 8
private val TEXT_EXTS =
  setOf(
    "csv",
    "tsv",
    "srt",
    "properties",
    "toml",
    "env",
    "gitignore",
    "bat",
    "ps1",
    "sql",
    "ts",
    "tsx",
    "jsx",
    "swift",
    "rb",
    "php",
    "cs",
  )

/** macOS-style Quick Look overlay: Space opens/closes, arrows step through items, Enter opens. */
@Composable
fun QuickLook(vm: BrowserViewModel, s: AppState) {
  BackHandler(enabled = s.quickLook != null) { vm.closeQuickLook() }
  val path = s.quickLook ?: return
  val entry = (s.active.searchResults ?: s.active.entries).firstOrNull { it.path == path }
  LaunchedEffect(entry == null) { if (entry == null) vm.closeQuickLook() }
  if (entry == null) return
  val cs = MaterialTheme.colorScheme
  val noRipple = remember { MutableInteractionSource() }

  BoxWithConstraints(
    Modifier.fillMaxSize()
      .background(Color.Black.copy(alpha = 0.45f))
      .focusProperties { canFocus = false }
      .clickable(noRipple, indication = null) { vm.closeQuickLook() }
      .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)),
    contentAlignment = Alignment.Center,
  ) {
    val compact = maxWidth < 720.dp || maxHeight < 520.dp
    val hPad = if (compact) 12.dp else 64.dp
    val vPad = if (compact) 12.dp else 40.dp
    Surface(
      Modifier.fillMaxSize()
        .padding(horizontal = hPad, vertical = vPad)
        .focusProperties { canFocus = false }
        .clickable(noRipple, indication = null) {},
      shape = RoundedCornerShape(if (compact) 16.dp else 24.dp),
      color = cs.surfaceContainerLowest,
      shadowElevation = 12.dp,
    ) {
      Column(Modifier.fillMaxSize()) {
        Header(vm, entry)
        Box(
          Modifier.weight(1f)
            .fillMaxWidth()
            .padding(horizontal = if (compact) 8.dp else 16.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(cs.surfaceContainerLow),
          contentAlignment = Alignment.Center,
        ) {
          Body(vm, entry)
        }
        val mediaMode =
          LocalFocusCoordinator.current.activeQuickLookMediaActions?.mode ?: QuickLookMediaMode.None
        val footerHint =
          stringResource(
            when (mediaMode) {
              QuickLookMediaMode.Media -> R.string.quicklook_footer_media
              QuickLookMediaMode.AnimatedImage -> R.string.quicklook_footer_animated
              QuickLookMediaMode.None -> R.string.quicklook_footer_default
            },
          )
        Text(
          footerHint,
          Modifier.fillMaxWidth().padding(12.dp),
          style = MaterialTheme.typography.labelMedium,
          color = cs.onSurfaceVariant,
          textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
      }
    }
  }
}

@Composable
private fun Header(vm: BrowserViewModel, e: FileEntry) {
  val cs = MaterialTheme.colorScheme
  val focusCoord = LocalFocusCoordinator.current
  val firstReq = remember { FocusRequester() }
  val lastReq = remember { FocusRequester() }
  DisposableEffect(firstReq, lastReq) {
    focusCoord.activeQuickLookFirstRequester = firstReq
    focusCoord.activeQuickLookLastRequester = lastReq
    onDispose {
      if (focusCoord.activeQuickLookFirstRequester === firstReq) {
        focusCoord.activeQuickLookFirstRequester = null
      }
      if (focusCoord.activeQuickLookLastRequester === lastReq) {
        focusCoord.activeQuickLookLastRequester = null
      }
    }
  }
  val locale = activeLocale()
  val typeLabel = e.localizedTypeLabel()
  val facts = buildList {
    add(typeLabel)
    if (!e.isDir) add(formatLocalizedSize(e.size))
    if (e.modified > 0) add(formatDateFull(e.modified, locale))
  }
  val closeTooltip = stringResource(R.string.tooltip_quicklook_close)
  val closeDesc = stringResource(R.string.action_close)
  val prevTooltip = stringResource(R.string.tooltip_quicklook_previous)
  val prevDesc = stringResource(R.string.action_previous)
  val nextTooltip = stringResource(R.string.tooltip_quicklook_next)
  val nextDesc = stringResource(R.string.action_next)
  val showOpenButton = !FsPath.isSafe(e.path) || e.isDir
  BoxWithConstraints(Modifier.fillMaxWidth()) {
    val compact = maxWidth < 520.dp
    if (compact) {
      Column(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 8.dp),
      ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Icon(e.icon(), null, Modifier.size(24.dp), tint = e.tint())
          Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(
              e.name,
              style = MaterialTheme.typography.titleMedium,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            Text(
              facts.joinToString("  ·  "),
              style = MaterialTheme.typography.bodySmall,
              color = cs.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
          ActionTooltip(closeTooltip) {
            IconButton(
              { vm.closeQuickLook() },
              Modifier.size(48.dp).focusRequester(firstReq).focusRing(CircleShape),
            ) {
              Icon(Icons.Outlined.Close, closeDesc)
            }
          }
        }
        Row(
          Modifier.fillMaxWidth().padding(top = 4.dp),
          horizontalArrangement = Arrangement.End,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          ActionTooltip(prevTooltip) {
            IconButton({ vm.quickLookMove(-1) }, Modifier.size(48.dp).focusRing(CircleShape)) {
              Icon(Icons.AutoMirrored.Outlined.ArrowBack, prevDesc)
            }
          }
          ActionTooltip(nextTooltip) {
            IconButton(
              { vm.quickLookMove(1) },
              Modifier.size(48.dp)
                .then(if (!showOpenButton) Modifier.focusRequester(lastReq) else Modifier)
                .focusRing(CircleShape),
            ) {
              Icon(Icons.AutoMirrored.Outlined.ArrowForward, nextDesc)
            }
          }
          if (showOpenButton) {
            FilledTonalButton(
              {
                vm.closeQuickLook()
                vm.openSelection()
              },
              Modifier.padding(start = 4.dp, end = 4.dp)
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .focusRequester(lastReq)
                .focusRing(RoundedCornerShape(20.dp)),
            ) {
              Text(
                stringResource(if (e.isDir) R.string.action_open_folder else R.string.action_open),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
              )
            }
          }
        }
      }
    } else {
      Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Icon(e.icon(), null, Modifier.size(28.dp), tint = e.tint())
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
          Text(
            e.name,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            facts.joinToString("  ·  "),
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        ActionTooltip(prevTooltip) {
          IconButton(
            { vm.quickLookMove(-1) },
            Modifier.size(48.dp).focusRequester(firstReq).focusRing(CircleShape),
          ) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, prevDesc)
          }
        }
        ActionTooltip(nextTooltip) {
          IconButton({ vm.quickLookMove(1) }, Modifier.size(48.dp).focusRing(CircleShape)) {
            Icon(Icons.AutoMirrored.Outlined.ArrowForward, nextDesc)
          }
        }
        if (showOpenButton) {
          FilledTonalButton(
            {
              vm.closeQuickLook()
              vm.openSelection()
            },
            Modifier.padding(horizontal = 8.dp)
              .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
              .focusRing(RoundedCornerShape(20.dp)),
          ) {
            Text(
              stringResource(if (e.isDir) R.string.action_open_folder else R.string.action_open),
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
              textAlign = TextAlign.Center,
            )
          }
        }
        ActionTooltip(closeTooltip) {
          IconButton(
            { vm.closeQuickLook() },
            Modifier.size(48.dp).focusRequester(lastReq).focusRing(CircleShape),
          ) {
            Icon(Icons.Outlined.Close, closeDesc)
          }
        }
      }
    }
  }
}

private enum class LocalPreviewSafety {
  Checking,
  Safe,
  Blocked,
}

private sealed interface SafeRegularFileState {
  data object Checking : SafeRegularFileState

  data object Blocked : SafeRegularFileState

  data class Safe(val file: File) : SafeRegularFileState
}

@Composable
private fun Body(vm: BrowserViewModel, e: FileEntry) {
  if (e.isDir && !e.isServer) {
    if (
      FsPath.isLocalFile(e.path) && (e.isLink || (e.mode != 0 && FileInfo.typeChar(e.mode) != 'd'))
    ) {
      Placeholder(e, stringResource(R.string.quicklook_unsafe_local_file))
      return
    }
    FolderPreview(vm, e)
    return
  }
  if (vm.needsRoot(e.path)) {
    Placeholder(e, stringResource(R.string.root_preview_unavailable))
    return
  }
  if (FsPath.isSafe(e.path)) {
    val safeState by
      produceState<SafeRegularFileState>(
        SafeRegularFileState.Checking,
        e.path,
        e.modified,
        e.isLink,
        e.mode,
      ) {
        value =
          withContext(Dispatchers.IO) {
            val resolved = vm.resolveUnlockedSafeRegularFile(e)
            if (resolved != null) SafeRegularFileState.Safe(resolved)
            else SafeRegularFileState.Blocked
          }
      }
    when (val st = safeState) {
      SafeRegularFileState.Checking -> CircularProgressIndicator()
      SafeRegularFileState.Blocked ->
        Placeholder(e, stringResource(R.string.quicklook_unsafe_local_file))
      is SafeRegularFileState.Safe -> {
        val ext = e.extension.lowercase()
        val safeFile = st.file
        val safeUri = remember(safeFile.path) { Uri.fromFile(safeFile) }
        when {
          e.kind == FileKind.Image -> ImagePreview(vm, e, safeUri, fileOverride = safeFile)
          e.kind == FileKind.Video -> VideoPlayerPreview(vm, e, safeUri)
          e.kind == FileKind.Pdf -> PdfPreview(e, fileOverride = safeFile)
          e.kind == FileKind.Audio -> AudioPlayerPreview(vm, e, safeUri)
          e.kind == FileKind.Text || e.kind == FileKind.Code || ext in TEXT_EXTS ->
            TextPreview(e, fileOverride = safeFile)
          ext == "zip" || ext == "tar" || ext == "tgz" || e.name.endsWith(".tar.gz", true) ->
            ZipPreview(e, fileOverride = safeFile)
          else ->
            BinaryPreview(
              e = e,
              message = stringResource(R.string.safe_folder_quicklook_binary_notice),
              fileOverride = safeFile,
            )
        }
      }
    }
    return
  }
  if (!FsPath.isLocalFile(e.path)) {
    if (
      (FsPath.isSaf(e.path) || FsPath.isDoc(e.path)) &&
        (e.kind == FileKind.Image || e.kind == FileKind.Video || e.kind == FileKind.Audio)
    ) {
      LocalDocumentMediaPreview(vm, e)
      return
    }
    if (vm.canThumbnail(e)) {
      RemoteMediaPreview(vm, e)
      return
    }
    Placeholder(
      e,
      stringResource(
        if (FsPath.isZip(e.path)) R.string.quicklook_no_preview_archive
        else R.string.quicklook_no_preview_remote,
      ),
    )
    return
  }
  if (e.isLink || (e.mode != 0 && FileInfo.typeChar(e.mode) != '-')) {
    Placeholder(e, stringResource(R.string.quicklook_unsafe_local_file))
    return
  }
  val safety by
    produceState(LocalPreviewSafety.Checking, e.path, e.modified, e.isLink, e.mode) {
      value =
        withContext(Dispatchers.IO) {
          if (vm.isSafeLocalRegularFile(e)) LocalPreviewSafety.Safe else LocalPreviewSafety.Blocked
        }
    }
  when (safety) {
    LocalPreviewSafety.Checking -> CircularProgressIndicator()
    LocalPreviewSafety.Blocked ->
      Placeholder(e, stringResource(R.string.quicklook_unsafe_local_file))
    LocalPreviewSafety.Safe -> {
      val ext = e.extension.lowercase()
      val localUri = remember(e.path) { Uri.fromFile(File(e.path)) }
      when {
        e.kind == FileKind.Image -> ImagePreview(vm, e, localUri)
        e.kind == FileKind.Video -> VideoPlayerPreview(vm, e, localUri)
        e.kind == FileKind.Pdf -> PdfPreview(e)
        e.kind == FileKind.Audio -> AudioPlayerPreview(vm, e, localUri)
        e.kind == FileKind.Text || e.kind == FileKind.Code || ext in TEXT_EXTS -> TextPreview(e)
        ext == "zip" || ext == "tar" || ext == "tgz" || e.name.endsWith(".tar.gz", true) ->
          ZipPreview(e)
        else -> BinaryPreview(e)
      }
    }
  }
}

private sealed interface PreviewUriState {
  data object Resolving : PreviewUriState

  data class Resolved(val uri: Uri?) : PreviewUriState
}

@Composable
private fun LocalDocumentMediaPreview(vm: BrowserViewModel, e: FileEntry) {
  val state by
    produceState<PreviewUriState>(PreviewUriState.Resolving, e.path) {
      value = PreviewUriState.Resolved(vm.resolvePreviewUri(e))
    }
  when (val s = state) {
    PreviewUriState.Resolving -> CircularProgressIndicator()
    is PreviewUriState.Resolved -> {
      val uri = s.uri
      if (uri != null) {
        when (e.kind) {
          FileKind.Image -> ImagePreview(vm, e, uri)
          FileKind.Video -> VideoPlayerPreview(vm, e, uri)
          FileKind.Audio -> AudioPlayerPreview(vm, e, uri)
          else -> Placeholder(e, stringResource(R.string.quicklook_no_preview_remote))
        }
      } else if (vm.canThumbnail(e)) {
        RemoteMediaPreview(vm, e)
      } else {
        Placeholder(e, stringResource(R.string.quicklook_no_preview_remote))
      }
    }
  }
}

private sealed interface FolderPreviewState {
  data object Loading : FolderPreviewState

  data object Blocked : FolderPreviewState

  data class Ready(val kids: List<FileEntry>) : FolderPreviewState
}

/** Folders list their children (works for local, network and archive folders). */
@Composable
private fun FolderPreview(vm: BrowserViewModel, e: FileEntry) {
  val cs = MaterialTheme.colorScheme
  val locale = activeLocale()
  val state by
    produceState<FolderPreviewState>(
      FolderPreviewState.Loading,
      e.path,
      e.modified,
      e.isLink,
      e.mode,
      locale,
    ) {
      value =
        withContext(Dispatchers.IO) {
          if (FsPath.isLocalFile(e.path) && !vm.isSafeLocalDirectory(e)) {
            FolderPreviewState.Blocked
          } else {
            val entries =
              sortEntries(
                vm.listForColumn(e.path).filter { vm.state.value.showHidden || !it.isHidden },
                SortKey.Name,
                true,
                locale = locale,
              )
            FolderPreviewState.Ready(entries)
          }
        }
    }
  when (val s = state) {
    FolderPreviewState.Loading -> CircularProgressIndicator()
    FolderPreviewState.Blocked ->
      Placeholder(e, stringResource(R.string.quicklook_unsafe_local_file))
    is FolderPreviewState.Ready -> {
      val k = s.kids
      if (k.isEmpty()) {
        Placeholder(e, stringResource(R.string.quicklook_empty_folder))
      } else {
        Column(Modifier.fillMaxSize()) {
          Text(
            stringResource(
              R.string.quicklook_folder_summary,
              icuStringResource(R.string.item_count_plural, k.size),
              icuStringResource(R.string.folder_count_plural, k.count { it.isDir }),
            ),
            Modifier.padding(start = 20.dp, top = 12.dp, bottom = 4.dp),
            style = MaterialTheme.typography.labelLarge,
            color = cs.onSurfaceVariant,
          )
          val locale = activeLocale()
          LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding =
              androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 4.dp),
          ) {
            items(k.take(2000)) { c ->
              ListingRow(
                c.icon(),
                c.tint(),
                c.name,
                if (c.isDir) "—" else formatLocalizedSize(c.size),
              )
            }
          }
        }
      }
    }
  }
}

private data class ZipListing(
  val entries: List<Triple<String, Long, Boolean>>,
  val total: Int,
  val bytes: Long,
  val encrypted: Boolean,
)

/** Zip archives show their entry list (name, uncompressed size). */
@Composable
private fun ZipPreview(e: FileEntry, fileOverride: File? = null) {
  val cs = MaterialTheme.colorScheme
  val targetFile = remember(e.path, fileOverride) { fileOverride ?: File(e.path) }
  val listing by
    produceState<Result<ZipListing>?>(null, targetFile.path) {
      value =
        withContext(Dispatchers.IO) {
          runCatching {
            val s = com.droid.wayfinder.data.ZipFileSystem.summary(targetFile)
            ZipListing(s.entries, s.total, s.bytes, s.encrypted)
          }
        }
    }
  val locale = activeLocale()
  val r =
    listing
      ?: run {
        CircularProgressIndicator()
        return
      }
  val l =
    r.getOrNull()
      ?: run {
        BinaryPreview(
          e,
          stringResource(
            R.string.quicklook_cant_read_archive,
            r.exceptionOrNull()?.message.orEmpty(),
          ),
          fileOverride = targetFile,
        )
        return
      }
  Column(Modifier.fillMaxSize()) {
    Row(
      Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Text(
        androidx.compose.ui.res.stringResource(
          R.string.quicklook_archive_summary,
          icuStringResource(R.string.archive_entry_count_plural, l.total),
          formatLocalizedSize(l.bytes),
        ),
        style = MaterialTheme.typography.labelLarge,
        color = cs.onSurfaceVariant,
      )
      if (l.encrypted) {
        Icon(Icons.Outlined.Lock, null, Modifier.size(15.dp), tint = cs.primary)
        Text(
          androidx.compose.ui.res.stringResource(R.string.archive_password_protected),
          style = MaterialTheme.typography.labelLarge,
          color = cs.primary,
        )
      }
    }
    LazyColumn(
      Modifier.fillMaxSize(),
      contentPadding =
        androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 4.dp),
    ) {
      items(l.entries) { (name, size, dir) ->
        val k = if (dir) FileKind.Folder else FileKind.fromName(name)
        ListingRow(k.icon(), k.tint(), name, if (dir) "—" else formatLocalizedSize(size))
      }
    }
  }
}

@Composable
private fun ListingRow(
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  tint: Color,
  name: String,
  size: String,
) {
  Row(
    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Icon(icon, null, Modifier.size(18.dp), tint = tint)
    Text(
      name,
      Modifier.weight(1f).padding(horizontal = 10.dp),
      style = MaterialTheme.typography.bodyMedium,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
    Text(
      size,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

/** Unknown/binary files: size plus SHA-256 and CRC32 computed in the background. */
@Composable
private fun BinaryPreview(e: FileEntry, message: String? = null, fileOverride: File? = null) {
  val cs = MaterialTheme.colorScheme
  val locale = activeLocale()
  val shownMessage = message ?: stringResource(R.string.quicklook_no_preview_type)
  val targetFile = remember(e.path, fileOverride) { fileOverride ?: File(e.path) }
  var done by remember(targetFile.path) { mutableStateOf(0L) }
  val sums by
    produceState<Result<Checksums>?>(null, targetFile.path) {
      value =
        withContext(Dispatchers.IO) {
          runCatching { FileInfo.checksums(targetFile.inputStream()) { done = it } }
        }
    }
  val safeSize = e.size.coerceAtLeast(0L)
  Column(
    Modifier.padding(24.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Icon(e.icon(), null, Modifier.size(96.dp), tint = e.tint())
    Text(shownMessage, style = MaterialTheme.typography.bodyLarge, color = cs.onSurfaceVariant)
    Text(
      "${formatLocalizedSize(safeSize)}  (${icuStringResource(R.string.byte_count_plural, safeSize)})",
      style = MaterialTheme.typography.bodyMedium,
    )
    val r = sums
    when {
      r == null -> {
        val pct =
          ((done.coerceAtLeast(0L).toDouble() / safeSize.coerceAtLeast(1L).toDouble()) * 100.0)
            .toInt()
            .coerceIn(0, 100)
        Text(
          if (safeSize > 0L) stringResource(R.string.quicklook_computing_hashes_pct, pct)
          else stringResource(R.string.quicklook_computing_hashes),
          style = MaterialTheme.typography.bodySmall,
          color = cs.onSurfaceVariant,
        )
      }
      r.isFailure ->
        Text(
          stringResource(R.string.quicklook_cant_read_file, r.exceptionOrNull()?.message.orEmpty()),
          style = MaterialTheme.typography.bodySmall,
          color = cs.error,
        )
      else ->
        SelectionContainer {
          Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
              "SHA-256  ${r.getOrThrow().sha256}",
              style = MaterialTheme.typography.bodySmall,
              fontFamily = FontFamily.Monospace,
            )
            Text(
              "CRC32  ${r.getOrThrow().crc32}",
              style = MaterialTheme.typography.bodySmall,
              fontFamily = FontFamily.Monospace,
            )
          }
        }
    }
  }
}

@Composable
private fun Placeholder(e: FileEntry, message: String) {
  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    Icon(e.icon(), null, Modifier.size(120.dp), tint = e.tint())
    Text(
      message,
      style = MaterialTheme.typography.bodyLarge,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
internal fun rememberQuickLookBodyLastRequester(): FocusRequester {
  val focusCoord = LocalFocusCoordinator.current
  val req = remember { FocusRequester() }
  DisposableEffect(req) {
    focusCoord.activeQuickLookBodyLastRequester = req
    onDispose {
      if (focusCoord.activeQuickLookBodyLastRequester === req) {
        focusCoord.activeQuickLookBodyLastRequester = null
      }
    }
  }
  return req
}

/**
 * Images and videos on network/cloud storage (SMB, NAS, WebDAV, FTP, SAF), fetched into the
 * thumbnail cache.
 */
@Composable
private fun RemoteMediaPreview(vm: BrowserViewModel, e: FileEntry) {
  if (e.kind == FileKind.Image && MediaPreviewSupport.isAnimatedImageExtension(e.extension)) {
    val cachedFile = rememberThumbnailFile(vm, e)
    if (cachedFile != null) {
      val cachedUri = remember(cachedFile) { Uri.fromFile(cachedFile) }
      AnimatedImagePreview(
        e = e,
        uri = cachedUri,
        fallbackModel = cachedFile,
        onOpenExternal = {
          vm.closeQuickLook()
          vm.openSelection()
        },
      )
      return
    }
  }
  Box(contentAlignment = Alignment.Center) {
    EntryThumbnail(
      vm,
      e,
      sizePx = if (e.kind == FileKind.Video) 1920 else 2048,
      iconSize = 120.dp,
      contentScale = ContentScale.Fit,
      modifier = Modifier.fillMaxSize().padding(8.dp),
    )
    if (e.kind == FileKind.Video) {
      val playLabel = stringResource(R.string.action_play)
      val bodyReq = rememberQuickLookBodyLastRequester()
      ActionTooltip(playLabel) {
        FilledTonalIconButton(
          {
            vm.closeQuickLook()
            vm.openSelection()
          },
          Modifier.size(72.dp).focusRequester(bodyReq).focusRing(CircleShape),
          shape = CircleShape,
        ) {
          Icon(Icons.Outlined.PlayArrow, playLabel, Modifier.size(40.dp))
        }
      }
    }
  }
}

@Composable
private fun ImagePreview(vm: BrowserViewModel, e: FileEntry, uri: Uri, fileOverride: File? = null) {
  if (MediaPreviewSupport.isAnimatedImageExtension(e.extension)) {
    val fallback: Any = fileOverride ?: if (FsPath.isLocalFile(e.path)) File(e.path) else uri
    AnimatedImagePreview(
      e = e,
      uri = uri,
      fallbackModel = fallback,
      onOpenExternal = {
        vm.closeQuickLook()
        vm.openSelection()
      },
    )
    return
  }
  val ctx = LocalContext.current
  val model: Any =
    remember(e.path, uri, fileOverride) {
      fileOverride ?: if (FsPath.isLocalFile(e.path)) File(e.path) else uri
    }
  val isSafe = FsPath.isSafe(e.path)
  AsyncImage(
    remember(model, e.modified, isSafe) {
      ImageRequest.Builder(ctx)
        .data(model)
        .size(2048)
        .apply {
          if (isSafe) {
            memoryCachePolicy(coil3.request.CachePolicy.DISABLED)
            diskCachePolicy(coil3.request.CachePolicy.DISABLED)
          }
        }
        .build()
    },
    e.name,
    Modifier.fillMaxSize().padding(8.dp),
    contentScale = ContentScale.Fit,
  )
}

internal data class PdfPageBounds(val width: Int, val height: Int)

internal interface PdfPageSource : AutoCloseable {
  val pageCount: Int

  fun renderPage(index: Int, maxWidth: Int, maxHeight: Int): ImageBitmap?
}

internal const val PDF_MAX_PAGE_WIDTH = 1400
internal const val PDF_MAX_PAGE_HEIGHT = 2048
private const val PDF_OPEN_TIMEOUT_MS = 15_000L
private val pdfDispatcher = Dispatchers.IO.limitedParallelism(1)

internal fun computeBoundedPdfPageSize(
  pageWidth: Int,
  pageHeight: Int,
  maxWidth: Int = PDF_MAX_PAGE_WIDTH,
  maxHeight: Int = PDF_MAX_PAGE_HEIGHT,
): PdfPageBounds? {
  if (pageWidth <= 0 || pageHeight <= 0 || maxWidth <= 0 || maxHeight <= 0) return null
  val scale = minOf(maxWidth.toFloat() / pageWidth, maxHeight.toFloat() / pageHeight)
  val bmpWidth = (pageWidth * scale).toInt().coerceIn(1, maxWidth)
  val bmpHeight = (pageHeight * scale).toInt().coerceIn(1, maxHeight)
  return PdfPageBounds(bmpWidth, bmpHeight)
}

private class PlatformPdfPageSource(
  private val fd: ParcelFileDescriptor,
  private val renderer: PdfRenderer,
) : PdfPageSource {
  override val pageCount: Int
    get() = renderer.pageCount

  override fun renderPage(index: Int, maxWidth: Int, maxHeight: Int): ImageBitmap? =
    renderer.openPage(index).use { p ->
      val bounds =
        computeBoundedPdfPageSize(p.width, p.height, maxWidth, maxHeight) ?: return@use null
      val bmp = Bitmap.createBitmap(bounds.width, bounds.height, Bitmap.Config.ARGB_8888)
      try {
        bmp.eraseColor(android.graphics.Color.WHITE)
        p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        bmp.asImageBitmap()
      } catch (t: Throwable) {
        bmp.recycle()
        throw t
      }
    }

  override fun close() {
    runCatching { renderer.close() }
    runCatching { fd.close() }
  }
}

private fun openPlatformPdfPageSource(file: File): PdfPageSource {
  val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
  return try {
    PlatformPdfPageSource(fd, PdfRenderer(fd))
  } catch (t: Throwable) {
    runCatching { fd.close() }
    throw t
  }
}

internal val LocalPdfPreviewLoader =
  staticCompositionLocalOf<suspend (File) -> List<ImageBitmap>> { ::renderPdfPages }

private suspend fun renderPdfPages(file: File): List<ImageBitmap> = renderPdfPagesWithOpener(file)

internal suspend fun renderPdfPagesWithOpener(
  file: File,
  openTimeoutMs: Long = PDF_OPEN_TIMEOUT_MS,
  opener: suspend (File) -> PdfPageSource = ::openPlatformPdfPageSource,
): List<ImageBitmap> =
  withContext(pdfDispatcher) {
    var source: PdfPageSource? = null
    try {
      val opened =
        withContext(NonCancellable) {
          withTimeoutOrNull(openTimeoutMs) {
            opener(file).also { source = it }
          }
        }
          ?: run {
            currentCoroutineContext().ensureActive()
            return@withContext emptyList()
          }
      source = opened
      currentCoroutineContext().ensureActive()
      val pageCount = opened.pageCount.coerceIn(0, PDF_PREVIEW_PAGES)
      (0 until pageCount).mapNotNull { i ->
        currentCoroutineContext().ensureActive()
        opened.renderPage(i, PDF_MAX_PAGE_WIDTH, PDF_MAX_PAGE_HEIGHT)
      }
    } catch (ce: CancellationException) {
      throw ce
    } catch (_: Exception) {
      emptyList()
    } catch (_: LinkageError) {
      emptyList()
    } finally {
      runCatching { source?.close() }
    }
  }

@Composable
private fun PdfPreview(e: FileEntry, fileOverride: File? = null) {
  val pdfLoader = LocalPdfPreviewLoader.current
  val targetFile = remember(e.path, fileOverride) { fileOverride ?: File(e.path) }
  val pages by
    produceState<List<ImageBitmap>?>(null, targetFile.path, pdfLoader) {
      value = pdfLoader(targetFile)
    }
  val listState = rememberLazyListState()
  when {
    pages == null -> CircularProgressIndicator()
    pages!!.isEmpty() -> Placeholder(e, stringResource(R.string.quicklook_cant_render_pdf))
    else ->
      Box(Modifier.fillMaxSize()) {
        LazyColumn(
          Modifier.fillMaxSize(),
          state = listState,
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(12.dp),
          contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        ) {
          items(pages!!) { img ->
            Image(
              img,
              null,
              Modifier.fillMaxWidth(0.8f).clip(RoundedCornerShape(4.dp)),
              contentScale = ContentScale.FillWidth,
            )
          }
        }
        LazyListScrollbar(listState, Modifier.align(Alignment.CenterEnd))
      }
  }
}

@Composable
private fun TextPreview(e: FileEntry, fileOverride: File? = null) {
  val res = LocalResources.current
  val targetFile = remember(e.path, fileOverride) { fileOverride ?: File(e.path) }
  val text by
    produceState<String?>(null, targetFile.path, res) {
      value =
        withContext(Dispatchers.IO) {
          runCatching {
            targetFile.inputStream().use { input ->
              val buf = ByteArray(TEXT_PREVIEW_BYTES)
              var n = 0
              while (n < buf.size) {
                val r = input.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
              }
              val s = String(buf, 0, n, Charsets.UTF_8)
              if (e.size > TEXT_PREVIEW_BYTES)
                "$s\n\n${res.getString(R.string.quicklook_preview_truncated)}"
              else s
            }
          }
            .getOrElse { res.getString(R.string.quicklook_cant_read_file, it.message.orEmpty()) }
        }
    }
  val t = text
  if (t == null) {
    CircularProgressIndicator()
    return
  }
  // Line numbers in a dimmed gutter.
  val numColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
  val numbered =
    remember(t, numColor) {
      val lines = t.split('\n')
      val w = lines.size.toString().length
      buildAnnotatedString {
        lines.forEachIndexed { i, line ->
          withStyle(SpanStyle(color = numColor)) {
            append((i + 1).toString().padStart(w))
            append("  ")
          }
          append(line)
          if (i < lines.lastIndex) append('\n')
        }
      }
    }
  val vScroll = rememberScrollState()
  val hScroll = rememberScrollState()
  Box(Modifier.fillMaxSize()) {
    if (FsPath.isSafe(e.path)) {
      Text(
        numbered,
        Modifier.fillMaxSize().verticalScroll(vScroll).horizontalScroll(hScroll).padding(16.dp),
        fontFamily = FontFamily.Monospace,
        style = MaterialTheme.typography.bodyMedium,
      )
    } else {
      SelectionContainer(Modifier.fillMaxSize()) {
        Text(
          numbered,
          Modifier.fillMaxSize().verticalScroll(vScroll).horizontalScroll(hScroll).padding(16.dp),
          fontFamily = FontFamily.Monospace,
          style = MaterialTheme.typography.bodyMedium,
        )
      }
    }
    ColumnScrollbar(vScroll, Modifier.align(Alignment.CenterEnd))
    HorizontalScrollbar(hScroll, Modifier.align(Alignment.BottomCenter), tag = "quicklook_text_h")
  }
}
