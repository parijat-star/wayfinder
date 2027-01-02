// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FsPath
import java.io.File

internal const val APK_THUMB_LOADED_TAG = "wayfinder_apk_thumb_loaded"

/**
 * The local file a thumbnail of [e] can be decoded from: the verified regular file itself for safe
 * local storage, or a cached copy for network and cloud files (SMB/NAS, WebDAV, FTP, SAF). Null
 * while fetching or when unavailable/unsafe.
 */
@Composable
internal fun rememberThumbnailFile(vm: BrowserViewModel, e: FileEntry): File? {
  val file by
    produceState<File?>(null, e.path, e.modified, e.size, e.isLink, e.mode) {
      value = vm.thumbnailSource(e)
    }
  return file
}

/** Cached PNG file containing [e]'s extracted embedded APK app icon, or null when unavailable. */
@Composable
internal fun rememberApkThumbnailFile(vm: BrowserViewModel, e: FileEntry): File? {
  val file by
    produceState<File?>(null, e.path, e.modified, e.size, e.isLink, e.mode) {
      value = vm.apkThumbnailSource(e)
    }
  return file
}

/**
 * Image/video thumbnail (or embedded APK app icon when [allowApkIcon] is true), falling back to the
 * file-type icon.
 */
@Composable
internal fun EntryThumbnail(
  vm: BrowserViewModel,
  e: FileEntry,
  sizePx: Int,
  iconSize: Dp,
  contentScale: ContentScale,
  modifier: Modifier = Modifier,
  allowApkIcon: Boolean = false,
) {
  val isMediaThumb = vm.canThumbnail(e)
  val isApkThumb = !isMediaThumb && allowApkIcon && vm.canApkThumbnail(e)
  val file =
    when {
      isMediaThumb -> rememberThumbnailFile(vm, e)
      isApkThumb -> rememberApkThumbnailFile(vm, e)
      else -> null
    }
  var loaded by remember(e.path, e.modified, file) { mutableStateOf(false) }
  Box(modifier, contentAlignment = Alignment.Center) {
    if (!loaded) Icon(e.icon(), null, Modifier.size(iconSize), tint = e.tint())
    if (file != null) {
      val ctx = LocalContext.current
      val isSafe = FsPath.isSafe(e.path)
      val imageMod =
        if (isApkThumb) {
          Modifier.matchParentSize()
            .padding(12.dp)
            .then(
              if (loaded) Modifier.testTag(APK_THUMB_LOADED_TAG) else Modifier,
            )
        } else {
          Modifier.matchParentSize()
        }
      AsyncImage(
        model =
          remember(file, e.modified, sizePx, isSafe) {
            ImageRequest.Builder(ctx)
              .data(file)
              .size(sizePx)
              .apply {
                if (isSafe) {
                  memoryCachePolicy(coil3.request.CachePolicy.DISABLED)
                  diskCachePolicy(coil3.request.CachePolicy.DISABLED)
                }
              }
              .build()
          },
        contentDescription = e.name,
        contentScale = if (isApkThumb) ContentScale.Fit else contentScale,
        modifier = imageMod,
        onSuccess = { loaded = true },
        onError = { loaded = false },
      )
    }
  }
}
