// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.content.ClipDescription
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ImageClipboardTest {

  @Test
  fun classifiesSupportedImagesAndRejectsNonImagesLinksDirsAndEncryptedEntries() {
    val png = FileEntry("/storage/emulated/0/Pictures/shot.png", "shot.png", isDir = false)
    val avif = FileEntry("/storage/emulated/0/Pictures/hero.AVIF", "hero.AVIF", isDir = false)
    val dng = FileEntry("/storage/emulated/0/DCIM/RAW_001.dng", "RAW_001.dng", isDir = false)
    val svg =
      FileEntry(
        "doc://com.android.virtualization.terminal.guestdocuments/plot.svg",
        "plot.svg",
        isDir = false,
      )
    val zipImg =
      FileEntry("/storage/emulated/0/pack.zip!/diagram.webp", "diagram.webp", isDir = false)

    assertTrue(ImageClipboard.isClipboardImage(png))
    assertTrue(ImageClipboard.isClipboardImage(avif))
    assertTrue(ImageClipboard.isClipboardImage(dng))
    assertTrue(ImageClipboard.isClipboardImage(svg))
    assertTrue(ImageClipboard.isClipboardImage(zipImg))
    assertTrue(ImageClipboard.areAllClipboardImages(listOf(png, avif, dng)))

    val dir = FileEntry("/storage/emulated/0/Pictures/album.png", "album.png", isDir = true)
    val link =
      FileEntry("/storage/emulated/0/Pictures/sym.png", "sym.png", isDir = false, isLink = true)
    val encrypted =
      FileEntry(
        "/storage/emulated/0/secret.zip!/id.png",
        "id.png",
        isDir = false,
        isEncrypted = true,
      )
    val server = FileEntry("smb://nas", "nas.png", isDir = false, isServer = true)
    val share = FileEntry("smb://nas/photos", "photos.png", isDir = false, isShare = true)
    val txt = FileEntry("/storage/emulated/0/notes.txt", "notes.txt", isDir = false)
    val mp4 = FileEntry("/storage/emulated/0/clip.mp4", "clip.mp4", isDir = false)

    assertFalse(ImageClipboard.isClipboardImage(dir))
    assertFalse(ImageClipboard.isClipboardImage(link))
    assertFalse(ImageClipboard.isClipboardImage(encrypted))
    assertFalse(ImageClipboard.isClipboardImage(server))
    assertFalse(ImageClipboard.isClipboardImage(share))
    assertFalse(ImageClipboard.isClipboardImage(txt))
    assertFalse(ImageClipboard.isClipboardImage(mp4))
    assertFalse(ImageClipboard.areAllClipboardImages(emptyList()))
    assertFalse(ImageClipboard.areAllClipboardImages(listOf(png, txt)))
  }

  @Test
  fun resolvesConcreteImageMimeTypesAndBuildsGooglebookCompatibleClipData() {
    assertEquals("image/png", ImageClipboard.imageMimeTypeForName("screenshot.png"))
    assertEquals("image/jpeg", ImageClipboard.imageMimeTypeForName("PHOTO.JPG"))
    assertEquals("image/webp", ImageClipboard.imageMimeTypeForName("sticker.webp"))
    assertEquals("image/avif", ImageClipboard.imageMimeTypeForName("banner.avif"))
    assertEquals("image/heic", ImageClipboard.imageMimeTypeForName("IMG_1234.HEIC"))
    assertEquals("image/svg+xml", ImageClipboard.imageMimeTypeForName("vector.svg"))
    assertNull(
      "Gzip-compressed .svgz must not be advertised as raw image/svg+xml",
      ImageClipboard.imageMimeTypeForName("vector.svgz"),
    )
    assertEquals("image/x-adobe-dng", ImageClipboard.imageMimeTypeForName("frame.dng"))
    assertEquals("image/tiff", ImageClipboard.imageMimeTypeForName("scan.tiff"))
    assertEquals(
      "image/webp",
      ImageClipboard.imageMimeTypeForName("unknown.bin", queriedMime = "image/webp"),
    )
    assertNull(ImageClipboard.imageMimeTypeForName("document.pdf"))
    assertNull(ImageClipboard.imageMimeTypeForName("archive.zip", queriedMime = "application/zip"))

    val uri1 = Uri.parse("content://media/external/images/media/101")
    val fp1 = Uri.parse("content://com.droid.wayfinder.fileprovider/external/Pictures/a.png")
    val uri2 = Uri.parse("content://media/external/images/media/102")
    val clip =
      ImageClipboard.buildImageClipData(
        label = "2 images",
        items =
          listOf(
            ResolvedClipboardImage(
              uri = uri1,
              mimeType = "image/png",
              fallbackFileProviderUri = fp1,
            ),
            ResolvedClipboardImage(
              uri = uri2,
              mimeType = "image/webp",
              fallbackFileProviderUri = null,
            ),
          ),
      )
    assertNotNull(clip)
    assertEquals(2, clip!!.itemCount)
    assertEquals(uri1, clip.getItemAt(0).uri)
    assertEquals(uri2, clip.getItemAt(1).uri)
    assertTrue(clip.description.hasMimeType("image/*"))
    assertTrue(clip.description.hasMimeType("image/png"))
    assertTrue(clip.description.hasMimeType("image/webp"))
    assertFalse(clip.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN))
    assertEquals(
      InboundDropResolver.DOCS_UI_OP_COPY,
      clip.description.extras?.getInt(InboundDropResolver.CLIPPER_OP_TYPE_EXTRA),
    )

    val fallbackClip =
      ImageClipboard.buildImageClipData(
        label = "2 images",
        items =
          listOf(
            ResolvedClipboardImage(
              uri = uri1,
              mimeType = "image/png",
              fallbackFileProviderUri = fp1,
            ),
            ResolvedClipboardImage(
              uri = uri2,
              mimeType = "image/webp",
              fallbackFileProviderUri = null,
            ),
          ),
        useFallbackUris = true,
      )
    assertNotNull(fallbackClip)
    assertEquals(
      "Fallback clip must skip items without a verified fallback FileProvider URI",
      1,
      fallbackClip!!.itemCount,
    )
    assertEquals(fp1, fallbackClip.getItemAt(0).uri)
    assertNull(
      ImageClipboard.buildImageClipData(
        label = "none",
        items =
          listOf(
            ResolvedClipboardImage(
              uri = uri2,
              mimeType = "image/webp",
              fallbackFileProviderUri = null,
            ),
          ),
        useFallbackUris = true,
      ),
    )
  }

  @Test
  fun fuzzImageMimeAndStagingNameSanitization() {
    val rng = Random(20261223L)
    val chars =
      "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-/\\\u0000\n\t\u202E :*?"
    repeat(1_000) {
      val raw = buildString {
        repeat(rng.nextInt(0, 120)) { append(chars[rng.nextInt(chars.length)]) }
      }
      val safe = ImageClipboard.sanitizeStagingName(raw, fallbackExt = "png")
      assertTrue(safe.isNotEmpty())
      assertFalse(safe.contains('/'))
      assertFalse(safe.contains('\\'))
      assertFalse(safe.contains('\u0000'))
      assertTrue(safe != "." && safe != "..")

      val mime = ImageClipboard.imageMimeTypeForName(raw, queriedMime = raw)
      if (mime != null) {
        assertTrue(
          "Expected concrete image/* MIME, got $mime",
          mime.startsWith("image/") && !mime.endsWith("/*"),
        )
      }
    }
  }
}
