// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TreemapLayoutTest {

  private fun fileNode(
    path: String,
    size: Long,
    kind: FileKind = FileKind.fromName(path.substringAfterLast('/')),
  ): DiskNode =
    DiskNode(
      path = path,
      name = path.substringAfterLast('/'),
      isDir = false,
      size = size,
      modified = 1_700_000_000_000L,
      isHidden = false,
      kind = kind,
      fileCount = 1,
    )

  private fun dirNode(path: String, children: List<DiskNode>): DiskNode {
    val sorted = children.sortedByDescending { it.size }
    return DiskNode(
      path = path,
      name = path.substringAfterLast('/').ifEmpty { "/" },
      isDir = true,
      size = sorted.sumOf { it.size },
      modified = 1_700_000_000_000L,
      isHidden = false,
      kind = FileKind.Folder,
      fileCount = sorted.sumOf { it.fileCount },
      children = sorted,
    )
  }

  @Test
  fun squarifiedLayoutConservesAreaAndGroupsFilesInsideParentDirectories() {
    val movies =
      dirNode(
        "/storage/Movies",
        listOf(
          fileNode("/storage/Movies/film1.mp4", 600_000L),
          fileNode("/storage/Movies/film2.mp4", 400_000L),
        ),
      )
    val pictures =
      dirNode(
        "/storage/Pictures",
        listOf(
          fileNode("/storage/Pictures/a.jpg", 300_000L),
          fileNode("/storage/Pictures/b.jpg", 200_000L),
          fileNode("/storage/Pictures/c.jpg", 100_000L),
        ),
      )
    val root =
      dirNode(
        "/storage",
        listOf(
          movies,
          pictures,
          fileNode("/storage/root_backup.zip", 400_000L),
        ),
      )

    val scene =
      TreemapLayout.layout(
        rootNode = root,
        width = 1000f,
        height = 600f,
        colorMode = TreemapColorMode.ByDirectory,
        darkTheme = false,
      )

    val totalCanvasArea = 1000f * 600f
    val leafAreaSum = scene.leafTiles.sumOf { it.rect.area.toDouble() }.toFloat()
    assertEquals(totalCanvasArea, leafAreaSum, totalCanvasArea * 0.005f)

    val moviesFrame = scene.directoryFrames.single { it.path == "/storage/Movies" }
    val picturesFrame = scene.directoryFrames.single { it.path == "/storage/Pictures" }
    // Movies is 1,000,000 / 2,000,000 = 50% of total area
    assertEquals(totalCanvasArea * 0.5f, moviesFrame.rect.area, totalCanvasArea * 0.005f)
    // Pictures is 600,000 / 2,000,000 = 30% of total area
    assertEquals(totalCanvasArea * 0.3f, picturesFrame.rect.area, totalCanvasArea * 0.005f)

    // Every leaf file inside Movies must lie strictly within moviesFrame bounds
    val movieLeaves = scene.leafTiles.filter { it.path.startsWith("/storage/Movies/") }
    assertEquals(2, movieLeaves.size)
    for (leaf in movieLeaves) {
      assertTrue(leaf.rect.left >= moviesFrame.rect.left - 0.01f)
      assertTrue(leaf.rect.top >= moviesFrame.rect.top - 0.01f)
      assertTrue(leaf.rect.right <= moviesFrame.rect.right + 0.01f)
      assertTrue(leaf.rect.bottom <= moviesFrame.rect.bottom + 0.01f)
      // Aspect ratio should be well-squarified (far from thin slivers)
      val aspect = maxOf(leaf.rect.width / leaf.rect.height, leaf.rect.height / leaf.rect.width)
      assertTrue("Expected squarified aspect ratio <= 3.0, got $aspect", aspect <= 3.0f)
    }

    // Hit-testing center of each leaf returns that exact leaf
    for (leaf in scene.leafTiles) {
      val cx = (leaf.rect.left + leaf.rect.right) * 0.5f
      val cy = (leaf.rect.top + leaf.rect.bottom) * 0.5f
      val hit = scene.hitTest(cx, cy)
      assertNotNull(hit)
      assertEquals(leaf.path, hit!!.path)
    }
    assertNull(scene.hitTest(-5f, -5f))
    assertNull(scene.hitTest(1005f, 605f))
  }

  @Test
  fun colorModesAssignDistinctDirectoryColorsOrFileTypeColorsWithMatchingLegend() {
    val dirA =
      dirNode(
        "/storage/Download",
        listOf(
          fileNode("/storage/Download/a.mp4", 500L),
          fileNode("/storage/Download/b.pdf", 500L),
        ),
      )
    val dirB = dirNode("/storage/DCIM", listOf(fileNode("/storage/DCIM/c.mp4", 500L)))
    val root = dirNode("/storage", listOf(dirA, dirB))

    val byDir = TreemapLayout.layout(root, 800f, 500f, colorMode = TreemapColorMode.ByDirectory)
    val dlMp4DirColor = byDir.leafTiles.single { it.path == "/storage/Download/a.mp4" }.baseArgb
    val dlPdfDirColor = byDir.leafTiles.single { it.path == "/storage/Download/b.pdf" }.baseArgb
    val dcimMp4DirColor = byDir.leafTiles.single { it.path == "/storage/DCIM/c.mp4" }.baseArgb

    // In ByDirectory mode, sibling files in Download share Download's directory color family,
    // distinct from DCIM
    assertEquals(dlMp4DirColor, dlPdfDirColor)
    assertNotEquals(dlMp4DirColor, dcimMp4DirColor)
    assertTrue(byDir.legend.any { it.label == "Download" && it.path == "/storage/Download" })
    assertTrue(byDir.legend.any { it.label == "DCIM" && it.path == "/storage/DCIM" })

    val byType = TreemapLayout.layout(root, 800f, 500f, colorMode = TreemapColorMode.ByFileType)
    val dlMp4TypeColor = byType.leafTiles.single { it.path == "/storage/Download/a.mp4" }.baseArgb
    val dlPdfTypeColor = byType.leafTiles.single { it.path == "/storage/Download/b.pdf" }.baseArgb
    val dcimMp4TypeColor = byType.leafTiles.single { it.path == "/storage/DCIM/c.mp4" }.baseArgb

    // In ByFileType mode, both .mp4 files share Video color while .pdf gets Pdf color
    assertEquals(dlMp4TypeColor, dcimMp4TypeColor)
    assertNotEquals(dlMp4TypeColor, dlPdfTypeColor)
    assertTrue(byType.legend.any { it.kind == FileKind.Video })
    assertTrue(byType.legend.any { it.kind == FileKind.Pdf })
  }

  @Test
  fun cushionShadingProduces3DRidgeGradientAndHandlesZeroResizeBoundsSafely() {
    val root =
      dirNode(
        "/storage",
        listOf(
          dirNode("/storage/Movies", listOf(fileNode("/storage/Movies/big.mp4", 1_000_000L))),
        ),
      )

    // Zero / negative dimensions during transient window resize must never crash or divide by zero
    val emptyScene = TreemapLayout.layout(root, 0f, 0f)
    assertTrue(emptyScene.leafTiles.isEmpty())
    assertEquals(0, TreemapLayout.renderCushionPixels(emptyScene, 0, 0).size)

    val scene = TreemapLayout.layout(root, 120f, 80f)
    val pixels = TreemapLayout.renderCushionPixels(scene, 120, 80)
    assertEquals(120 * 80, pixels.size)

    // Cushion shading lights the top-left ridge brighter than the bottom-right shadow slope
    fun luminance(argb: Int): Int {
      val r = (argb ushr 16) and 0xFF
      val g = (argb ushr 8) and 0xFF
      val b = argb and 0xFF
      return r * 299 + g * 587 + b * 114
    }
    val topLeftLum = luminance(pixels[10 * 120 + 15])
    val centerLum = luminance(pixels[40 * 120 + 60])
    val bottomRightLum = luminance(pixels[70 * 120 + 105])

    assertTrue(
      "Expected 3D cushion highlight/shadow variation across tile ($topLeftLum, $centerLum, $bottomRightLum)",
      topLeftLum > bottomRightLum && abs(centerLum - bottomRightLum) > 500,
    )
  }

  @Test
  fun coalescesThousandsOfTinyTailFilesWithoutLosingTotalAreaAndPreservesPerTypeColors() {
    val files = buildList {
      add(fileNode("/storage/big.iso", 900_000L))
      for (i in 1..1_200) {
        add(fileNode("/storage/clip_$i.mkv", 50L))
      }
      for (i in 1..800) {
        add(fileNode("/storage/song_$i.flac", 50L))
      }
    }
    val root = dirNode("/storage", files)
    // Omitting colorMode must default to WinDirStat's TreemapColorMode.ByFileType
    val scene = TreemapLayout.layout(root, 400f, 300f, minTilePx = 6f)

    assertEquals(TreemapColorMode.ByFileType, scene.colorMode)
    assertTrue(
      "Expected tiny tail files to coalesce into bounded leaf count, got ${scene.leafTiles.size}",
      scene.leafTiles.size < 100,
    )
    val coalescedVideo =
      scene.leafTiles.firstOrNull { it.isCoalescedGroup && it.kind == FileKind.Video }
    val coalescedAudio =
      scene.leafTiles.firstOrNull { it.isCoalescedGroup && it.kind == FileKind.Audio }
    assertNotNull(
      "Tiny .mkv files must coalesce under FileKind.Video rather than grey FileKind.Other",
      coalescedVideo,
    )
    assertNotNull(
      "Tiny .flac files must coalesce under FileKind.Audio rather than grey FileKind.Other",
      coalescedAudio,
    )
    assertNotEquals(coalescedVideo!!.baseArgb, coalescedAudio!!.baseArgb)

    val totalArea = scene.leafTiles.sumOf { it.rect.area.toDouble() }.toFloat()
    assertEquals(400f * 300f, totalArea, 400f * 300f * 0.01f)
  }

  @Test
  fun comprehensiveFileKindClassificationCoversModernVideoAudioImageArchiveAndInstallerFormats() {
    assertEquals(FileKind.Video, FileKind.fromName("movie_remux.MKV"))
    assertEquals(FileKind.Video, FileKind.fromName("camcorder.m2ts"))
    assertEquals(FileKind.Video, FileKind.fromName("screen_capture.webm"))
    assertEquals(FileKind.Video, FileKind.fromName("stream.flv"))
    assertEquals(FileKind.Video, FileKind.fromName("legacy.wmv"))

    assertEquals(FileKind.Audio, FileKind.fromName("album.flac"))
    assertEquals(FileKind.Audio, FileKind.fromName("voice.opus"))
    assertEquals(FileKind.Audio, FileKind.fromName("track.wma"))
    assertEquals(FileKind.Audio, FileKind.fromName("soundtrack.mka"))

    assertEquals(FileKind.Image, FileKind.fromName("photo.heic"))
    assertEquals(FileKind.Image, FileKind.fromName("camera_raw.dng"))
    assertEquals(FileKind.Image, FileKind.fromName("hdr_shot.jxl"))
    assertEquals(FileKind.Image, FileKind.fromName("artwork.psd"))

    assertEquals(FileKind.Archive, FileKind.fromName("backup.tar.zst"))
    assertEquals(FileKind.Archive, FileKind.fromName("comic.cbz"))
    assertEquals(FileKind.Archive, FileKind.fromName("system.iso"))

    assertEquals(FileKind.Apk, FileKind.fromName("bundle.apks"))
    assertEquals(FileKind.Apk, FileKind.fromName("split_installer.xapk"))
    assertEquals(FileKind.Text, FileKind.fromName("subtitles.srt"))
  }
}
