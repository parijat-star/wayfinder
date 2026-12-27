// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Color-coding strategy for the WinDirStat-style treemap visualizer. */
enum class TreemapColorMode {
  /**
   * Groups and color-codes blocks by their top-level directory beneath the current zoom root
   * (default).
   */
  ByDirectory,

  /**
   * Classic WinDirStat extension/kind coloring while preserving spatial directory grouping and
   * cushion ridges.
   */
  ByFileType,
}

/** 2D bounding rectangle in logical canvas pixels. */
data class TreemapRect(
  val left: Float,
  val top: Float,
  val right: Float,
  val bottom: Float,
) {
  val width: Float
    get() = (right - left).coerceAtLeast(0f)

  val height: Float
    get() = (bottom - top).coerceAtLeast(0f)

  val area: Float
    get() = width * height

  fun contains(x: Float, y: Float): Boolean =
    x >= left && x <= right && y >= top && y <= bottom && width > 0f && height > 0f
}

/**
 * van Wijk & van de Wetering (1999) / WinDirStat parabolic 3D cushion surface coefficients.
 *
 * At scene coordinate `(px, py)`, the surface slope is `(bx + ax * px, by + ay * py)` and the
 * unnormalized outward normal is `(-(bx + ax * px), -(by + ay * py), 1.0)`.
 */
data class CushionSurface(
  val bx: Double = 0.0,
  val ax: Double = 0.0,
  val by: Double = 0.0,
  val ay: Double = 0.0,
) {
  fun withRidge(rect: TreemapRect, height: Double): CushionSurface {
    if (height <= 0.0) return this
    var nbx = bx
    var nax = ax
    var nby = by
    var nay = ay
    val w = (rect.right - rect.left).toDouble()
    if (w > 1e-6) {
      val sa = 4.0 * height / w
      nbx += sa * (rect.right.toDouble() + rect.left.toDouble())
      nax -= 2.0 * sa
    }
    val h = (rect.bottom - rect.top).toDouble()
    if (h > 1e-6) {
      val sb = 4.0 * height / h
      nby += sb * (rect.bottom.toDouble() + rect.top.toDouble())
      nay -= 2.0 * sb
    }
    return CushionSurface(bx = nbx, ax = nax, by = nby, ay = nay)
  }
}

/** One entry in the interactive color legend displayed alongside the treemap. */
data class TreemapLegendItem(
  val key: String,
  val label: String,
  val path: String?,
  val kind: FileKind?,
  val bytes: Long,
  val fraction: Float,
  val argb: Int,
)

/**
 * A positioned rectangle in a [TreemapScene] — either a top-level/nested directory boundary frame
 * ([TreemapScene.directoryFrames]) or a renderable leaf file / coalesced remainder block
 * ([TreemapScene.leafTiles]).
 */
data class TreemapTile(
  val path: String,
  val name: String,
  val isDir: Boolean,
  val isCoalescedGroup: Boolean,
  val coalescedCount: Int,
  val bytes: Long,
  val modified: Long,
  val kind: FileKind,
  val groupKey: String,
  val groupLabel: String,
  val groupPath: String?,
  val depth: Int,
  val rect: TreemapRect,
  val baseArgb: Int,
  val surface: CushionSurface,
)

/**
 * Computed layout and hit-testable scene for the WinDirStat treemap at a given zoom root and
 * viewport size.
 */
data class TreemapScene(
  val rootPath: String,
  val rootBytes: Long,
  val width: Float,
  val height: Float,
  val colorMode: TreemapColorMode,
  val directoryFrames: List<TreemapTile>,
  val leafTiles: List<TreemapTile>,
  val legend: List<TreemapLegendItem>,
) {
  /** Finds the leaf file (or coalesced directory remainder) at canvas position `(x, y)`. */
  fun hitTest(x: Float, y: Float): TreemapTile? {
    if (x < 0f || y < 0f || x > width || y > height || leafTiles.isEmpty()) return null
    // Leaf tiles partition the canvas without overlap; reverse scan handles exact edge boundaries
    // cleanly.
    for (i in leafTiles.lastIndex downTo 0) {
      val t = leafTiles[i]
      if (t.rect.contains(x, y)) return t
    }
    return null
  }

  /** Finds the top-level directory group frame under `(x, y)` (depth == 1), if any. */
  fun topDirectoryFrameAt(x: Float, y: Float): TreemapTile? {
    if (x < 0f || y < 0f || x > width || y > height) return null
    return directoryFrames.firstOrNull { it.depth == 1 && it.rect.contains(x, y) }
  }
}

/**
 * Pure Kotlin implementation of WinDirStat's hierarchical squarified cushion treemap
 * (Bruls–Huizing–van Wijk squarification + van Wijk parabolic 3D cushion shading).
 */
object TreemapLayout {

  private const val MAX_RENDER_PIXELS = 16_777_216L // 4096 x 4096 safety ceiling

  fun computeLegend(
    rootNode: DiskNode,
    colorMode: TreemapColorMode = TreemapColorMode.ByFileType,
    darkTheme: Boolean = false,
    rootFilesLegendLabel: String = "/",
  ): List<TreemapLegendItem> {
    if (rootNode.size <= 0L) return emptyList()
    val palette = if (darkTheme) DIR_PALETTE_DARK else DIR_PALETTE_LIGHT
    val rootFilesColor = if (darkTheme) ROOT_FILES_COLOR_DARK else ROOT_FILES_COLOR_LIGHT
    val topChildren = rootNode.children.filter { it.size > 0L }
    if (topChildren.isEmpty()) return emptyList()
    val totalBytesF = rootNode.size.toFloat().coerceAtLeast(1f)

    return when (colorMode) {
      TreemapColorMode.ByDirectory -> {
        val items = ArrayList<TreemapLegendItem>()
        var paletteIdx = 0
        var rootLooseBytes = 0L
        for (c in topChildren) {
          if (c.isDir) {
            val color = palette[paletteIdx % palette.size]
            paletteIdx++
            items +=
              TreemapLegendItem(
                key = c.path,
                label = c.name,
                path = c.path,
                kind = FileKind.Folder,
                bytes = c.size,
                fraction = (c.size.toFloat() / totalBytesF).coerceIn(0f, 1f),
                argb = color,
              )
          } else {
            rootLooseBytes = StorageAnalyzer.saturatingAdd(rootLooseBytes, c.size)
          }
        }
        if (rootLooseBytes > 0L) {
          items +=
            TreemapLegendItem(
              key = "__root_files__",
              label = rootFilesLegendLabel,
              path = null,
              kind = null,
              bytes = rootLooseBytes,
              fraction = (rootLooseBytes.toFloat() / totalBytesF).coerceIn(0f, 1f),
              argb = rootFilesColor,
            )
        }
        items.sortedByDescending { it.bytes }
      }
      TreemapColorMode.ByFileType -> {
        val kindTotals = HashMap<FileKind, Long>()
        val stack = ArrayDeque<DiskNode>()
        stack.addLast(rootNode)
        while (stack.isNotEmpty()) {
          val cur = stack.removeLast()
          if (!cur.isDir) {
            kindTotals[cur.kind] =
              StorageAnalyzer.saturatingAdd(kindTotals[cur.kind] ?: 0L, cur.size)
          } else {
            for (c in cur.children) stack.addLast(c)
          }
        }
        kindTotals.entries
          .filter { it.value > 0L }
          .sortedByDescending { it.value }
          .map { (kind, bytes) ->
            TreemapLegendItem(
              key = kind.name,
              label = kind.label,
              path = null,
              kind = kind,
              bytes = bytes,
              fraction = (bytes.toFloat() / totalBytesF).coerceIn(0f, 1f),
              argb = colorForFileKind(kind, darkTheme),
            )
          }
      }
    }
  }

  // Perceptually distinct 12-hue directory palette tuned for 3D cushion shading in Light & Dark UI.
  private val DIR_PALETTE_LIGHT =
    intArrayOf(
      0xFF2B7DE9.toInt(), // Cobalt Blue
      0xFFE66A2C.toInt(), // Terracotta Orange
      0xFF269E6B.toInt(), // Emerald Teal
      0xFF8E54E9.toInt(), // Amethyst Purple
      0xFFD99B16.toInt(), // Amber Gold
      0xFFD84374.toInt(), // Raspberry Rose
      0xFF179BB8.toInt(), // Cerulean Cyan
      0xFF6DA32D.toInt(), // Leaf Green
      0xFFC94A38.toInt(), // Vermilion Red
      0xFF5C6BC0.toInt(), // Indigo
      0xFF00897B.toInt(), // Deep Seafoam
      0xFFA16642.toInt(), // Warm Sienna
    )

  private val DIR_PALETTE_DARK =
    intArrayOf(
      0xFF3A88F0.toInt(),
      0xFFEB7538.toInt(),
      0xFF2EB07A.toInt(),
      0xFF9A66EE.toInt(),
      0xFFE3A724.toInt(),
      0xFFE05282.toInt(),
      0xFF25ACC9.toInt(),
      0xFF7CB33B.toInt(),
      0xFFD65A48.toInt(),
      0xFF6E7DD0.toInt(),
      0xFF189E8F.toInt(),
      0xFFB37854.toInt(),
    )

  private const val ROOT_FILES_COLOR_LIGHT = 0xFF607D8B.toInt()
  private const val ROOT_FILES_COLOR_DARK = 0xFF78909C.toInt()

  fun colorForFileKind(kind: FileKind, darkTheme: Boolean = false): Int =
    when (kind) {
      FileKind.Video -> if (darkTheme) 0xFFE55B5B.toInt() else 0xFFD94848.toInt()
      FileKind.Image -> if (darkTheme) 0xFF38A879.toInt() else 0xFF289668.toInt()
      FileKind.Audio -> if (darkTheme) 0xFF9A67EA.toInt() else 0xFF8854DA.toInt()
      FileKind.Archive -> if (darkTheme) 0xFFE59A28.toInt() else 0xFFD68B1A.toInt()
      FileKind.Apk -> if (darkTheme) 0xFF55B349.toInt() else 0xFF45A13A.toInt()
      FileKind.Pdf -> if (darkTheme) 0xFFE06448.toInt() else 0xFFCF5338.toInt()
      FileKind.Document,
      FileKind.Text -> if (darkTheme) 0xFF3E8AE8.toInt() else 0xFF2D79D8.toInt()
      FileKind.Sheet -> if (darkTheme) 0xFF2D9C6A.toInt() else 0xFF218A5A.toInt()
      FileKind.Slides -> if (darkTheme) 0xFFE67C35.toInt() else 0xFFD66B27.toInt()
      FileKind.Code -> if (darkTheme) 0xFF28ACC4.toInt() else 0xFF1A98B0.toInt()
      FileKind.Folder -> if (darkTheme) 0xFF78909C.toInt() else 0xFF607D8B.toInt()
      FileKind.Other -> if (darkTheme) 0xFF828C99.toInt() else 0xFF707A87.toInt()
    }

  private data class WeightedChild(
    val node: DiskNode,
    val bytes: Long,
    val isCoalescedRemainder: Boolean = false,
    val coalescedCount: Int = 1,
  )

  fun layout(
    rootNode: DiskNode,
    width: Float,
    height: Float,
    colorMode: TreemapColorMode = TreemapColorMode.ByFileType,
    darkTheme: Boolean = false,
    minTilePx: Float = 4f,
    maxDepth: Int = 8,
    initialRidgeHeight: Double = 0.38,
    ridgeScaleFactor: Double = 0.82,
    rootFilesLegendLabel: String = "/",
  ): TreemapScene {
    if (
      !width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f || rootNode.size <= 0L
    ) {
      return TreemapScene(
        rootPath = rootNode.path,
        rootBytes = rootNode.size.coerceAtLeast(0L),
        width = width.coerceAtLeast(0f),
        height = height.coerceAtLeast(0f),
        colorMode = colorMode,
        directoryFrames = emptyList(),
        leafTiles = emptyList(),
        legend = emptyList(),
      )
    }

    val palette = if (darkTheme) DIR_PALETTE_DARK else DIR_PALETTE_LIGHT
    val rootFilesColor = if (darkTheme) ROOT_FILES_COLOR_DARK else ROOT_FILES_COLOR_LIGHT
    val topChildren = rootNode.children.filter { it.size > 0L }
    if (topChildren.isEmpty()) {
      val single =
        TreemapTile(
          path = rootNode.path,
          name = rootNode.name,
          isDir = rootNode.isDir,
          isCoalescedGroup = false,
          coalescedCount = 1,
          bytes = rootNode.size,
          modified = rootNode.modified,
          kind = rootNode.kind,
          groupKey = rootNode.path,
          groupLabel = rootNode.name,
          groupPath = rootNode.path.takeIf { rootNode.isDir },
          depth = 0,
          rect = TreemapRect(0f, 0f, width, height),
          baseArgb =
            if (colorMode == TreemapColorMode.ByFileType) colorForFileKind(rootNode.kind, darkTheme)
            else palette[0],
          surface =
            CushionSurface().withRidge(TreemapRect(0f, 0f, width, height), initialRidgeHeight),
        )
      return TreemapScene(
        rootPath = rootNode.path,
        rootBytes = rootNode.size,
        width = width,
        height = height,
        colorMode = colorMode,
        directoryFrames = emptyList(),
        leafTiles = listOf(single),
        legend = emptyList(),
      )
    }

    // Assign deterministic colors to top-level directory groups in descending size order.
    val topDirColors = LinkedHashMap<String, Int>()
    var paletteIdx = 0
    for (child in topChildren) {
      if (child.isDir) {
        topDirColors[child.path] = palette[paletteIdx % palette.size]
        paletteIdx++
      }
    }

    val directoryFrames = ArrayList<TreemapTile>(64)
    val leafTiles = ArrayList<TreemapTile>(512)
    val kindTotals = HashMap<FileKind, Long>()

    fun accumulateKindBytes(node: DiskNode) {
      if (!node.isDir) {
        kindTotals[node.kind] =
          StorageAnalyzer.saturatingAdd(kindTotals[node.kind] ?: 0L, node.size)
      } else {
        for (c in node.children) accumulateKindBytes(c)
      }
    }
    if (colorMode == TreemapColorMode.ByFileType) {
      accumulateKindBytes(rootNode)
    }

    val minAreaPx = (minTilePx.coerceAtLeast(1f)) * (minTilePx.coerceAtLeast(1f))

    fun subdivideDir(
      dir: DiskNode,
      rect: TreemapRect,
      depth: Int,
      surface: CushionSurface,
      ridgeHeight: Double,
      groupKey: String,
      groupLabel: String,
      groupPath: String?,
      dirBaseColor: Int,
    ) {
      if (rect.width <= 0f || rect.height <= 0f || dir.size <= 0L) return
      val positiveChildren = dir.children.filter { it.size > 0L }
      val minSide = min(rect.width, rect.height)
      if (positiveChildren.isEmpty() || depth >= maxDepth || minSide < minTilePx * 2.0f) {
        val leafColor =
          if (colorMode == TreemapColorMode.ByFileType) {
            val dominantKind = dominantFileKindOf(dir)
            colorForFileKind(dominantKind, darkTheme)
          } else {
            dirBaseColor
          }
        leafTiles +=
          TreemapTile(
            path = dir.path,
            name = dir.name,
            isDir = true,
            isCoalescedGroup = true,
            coalescedCount = dir.fileCount.coerceAtLeast(1),
            bytes = dir.size,
            modified = dir.modified,
            kind = FileKind.Folder,
            groupKey = groupKey,
            groupLabel = groupLabel,
            groupPath = groupPath,
            depth = depth,
            rect = rect,
            baseArgb = leafColor,
            surface = surface.withRidge(rect, ridgeHeight),
          )
        return
      }

      // Coalesce sub-threshold trailing items while preserving exact FileKind colors in ByFileType
      // mode!
      val dirTotalD = positiveChildren.sumOf { it.size.toDouble() }.coerceAtLeast(1.0)
      val dirArea = rect.area.toDouble()
      val kept = ArrayList<WeightedChild>(min(positiveChildren.size, 256))

      if (colorMode == TreemapColorMode.ByFileType) {
        class KindTailBucket(
          var bytes: Long = 0L,
          var count: Int = 0,
          var singleNode: DiskNode? = null,
        )
        val tailByKind = java.util.EnumMap<FileKind, KindTailBucket>(FileKind::class.java)
        for (c in positiveChildren) {
          val projectedArea = (c.size.toDouble() / dirTotalD) * dirArea
          val cCount = c.fileCount.coerceAtLeast(1)
          if (projectedArea < minAreaPx && kept.isNotEmpty() && !c.isDir) {
            val b = tailByKind.getOrPut(c.kind) { KindTailBucket() }
            if (b.count == 0 && !c.isCoalescedFiles) b.singleNode = c
            b.bytes = StorageAnalyzer.saturatingAdd(b.bytes, c.size)
            b.count =
              (b.count.toLong() + cCount.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
          } else if (projectedArea < minAreaPx && kept.isNotEmpty() && c.isDir) {
            val dom = dominantFileKindOf(c)
            val b = tailByKind.getOrPut(dom) { KindTailBucket() }
            if (b.count == 0) b.singleNode = c
            b.bytes = StorageAnalyzer.saturatingAdd(b.bytes, c.size)
            b.count =
              (b.count.toLong() + cCount.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
          } else if (c.isCoalescedFiles) {
            kept +=
              WeightedChild(
                node = c,
                bytes = c.size,
                isCoalescedRemainder = true,
                coalescedCount = cCount,
              )
          } else {
            kept += WeightedChild(c, c.size)
          }
        }
        for ((kind, b) in tailByKind) {
          if (b.bytes <= 0L) continue
          val single = b.singleNode
          if (b.count == 1 && single != null && !single.isDir) {
            kept += WeightedChild(single, b.bytes)
          } else {
            val remainderNode =
              DiskNode(
                path = dir.path,
                name = dir.name,
                isDir = true,
                size = b.bytes,
                modified = dir.modified,
                isHidden = dir.isHidden,
                kind = kind,
                fileCount = b.count,
              )
            kept +=
              WeightedChild(
                node = remainderNode,
                bytes = b.bytes,
                isCoalescedRemainder = true,
                coalescedCount = b.count,
              )
          }
        }
        kept.sortByDescending { it.bytes }
      } else {
        var tailBytes = 0L
        var tailCount = 0
        var firstTailNode: DiskNode? = null

        for (c in positiveChildren) {
          val projectedArea = (c.size.toDouble() / dirTotalD) * dirArea
          val cCount = c.fileCount.coerceAtLeast(1)
          if (projectedArea < minAreaPx && kept.isNotEmpty()) {
            if (firstTailNode == null && !c.isCoalescedFiles) firstTailNode = c
            tailBytes = StorageAnalyzer.saturatingAdd(tailBytes, c.size)
            tailCount =
              (tailCount.toLong() + cCount.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
          } else if (c.isCoalescedFiles) {
            kept +=
              WeightedChild(
                node = c,
                bytes = c.size,
                isCoalescedRemainder = true,
                coalescedCount = cCount,
              )
          } else {
            kept += WeightedChild(c, c.size)
          }
        }

        if (tailCount == 1 && firstTailNode != null) {
          kept += WeightedChild(firstTailNode, tailBytes)
        } else if (tailCount > 1 && tailBytes > 0L) {
          val remainderNode =
            DiskNode(
              path = dir.path,
              name = dir.name,
              isDir = true,
              size = tailBytes,
              modified = dir.modified,
              isHidden = dir.isHidden,
              kind = FileKind.Folder,
              fileCount = tailCount,
            )
          kept +=
            WeightedChild(
              node = remainderNode,
              bytes = tailBytes,
              isCoalescedRemainder = true,
              coalescedCount = tailCount,
            )
          kept.sortByDescending { it.bytes }
        }
      }

      val placed = squarifyItems(kept, rect)
      for ((item, childRect) in placed) {
        if (childRect.width <= 0f || childRect.height <= 0f) continue
        val childNode = item.node
        val nextDepth = depth + 1
        val topGroupKey =
          if (depth == 0) {
            if (childNode.isDir && !item.isCoalescedRemainder) childNode.path else "__root_files__"
          } else {
            groupKey
          }
        val topGroupLabel =
          if (depth == 0) {
            if (childNode.isDir && !item.isCoalescedRemainder) childNode.name
            else rootFilesLegendLabel
          } else {
            groupLabel
          }
        val topGroupPath =
          if (depth == 0) {
            if (childNode.isDir && !item.isCoalescedRemainder) childNode.path else null
          } else {
            groupPath
          }
        val nextDirColor =
          if (depth == 0) {
            if (childNode.isDir && !item.isCoalescedRemainder)
              topDirColors[childNode.path] ?: palette[0]
            else rootFilesColor
          } else {
            dirBaseColor
          }

        if (item.isCoalescedRemainder) {
          val color =
            if (colorMode == TreemapColorMode.ByFileType) {
              colorForFileKind(childNode.kind, darkTheme)
            } else {
              nextDirColor
            }
          leafTiles +=
            TreemapTile(
              path = dir.path,
              name = dir.name,
              isDir = true,
              isCoalescedGroup = true,
              coalescedCount = item.coalescedCount,
              bytes = item.bytes,
              modified = dir.modified,
              kind =
                if (colorMode == TreemapColorMode.ByFileType) childNode.kind else FileKind.Folder,
              groupKey = topGroupKey,
              groupLabel = topGroupLabel,
              groupPath = topGroupPath,
              depth = nextDepth,
              rect = childRect,
              baseArgb = color,
              surface = surface.withRidge(childRect, ridgeHeight),
            )
        } else if (childNode.isDir) {
          val dirSurface = surface.withRidge(childRect, ridgeHeight)
          if (nextDepth <= 3 && childRect.width >= 16f && childRect.height >= 16f) {
            directoryFrames +=
              TreemapTile(
                path = childNode.path,
                name = childNode.name,
                isDir = true,
                isCoalescedGroup = false,
                coalescedCount = childNode.fileCount,
                bytes = childNode.size,
                modified = childNode.modified,
                kind = FileKind.Folder,
                groupKey = topGroupKey,
                groupLabel = topGroupLabel,
                groupPath = topGroupPath,
                depth = nextDepth,
                rect = childRect,
                baseArgb = nextDirColor,
                surface = dirSurface,
              )
          }
          subdivideDir(
            dir = childNode,
            rect = childRect,
            depth = nextDepth,
            surface = dirSurface,
            ridgeHeight = ridgeHeight * ridgeScaleFactor,
            groupKey = topGroupKey,
            groupLabel = topGroupLabel,
            groupPath = topGroupPath,
            dirBaseColor = nextDirColor,
          )
        } else {
          val color =
            if (colorMode == TreemapColorMode.ByFileType) {
              colorForFileKind(childNode.kind, darkTheme)
            } else {
              nextDirColor
            }
          leafTiles +=
            TreemapTile(
              path = childNode.path,
              name = childNode.name,
              isDir = false,
              isCoalescedGroup = false,
              coalescedCount = 1,
              bytes = childNode.size,
              modified = childNode.modified,
              kind = childNode.kind,
              groupKey = topGroupKey,
              groupLabel = topGroupLabel,
              groupPath = topGroupPath,
              depth = nextDepth,
              rect = childRect,
              baseArgb = color,
              surface = surface.withRidge(childRect, ridgeHeight),
            )
        }
      }
    }

    val fullRect = TreemapRect(0f, 0f, width, height)
    subdivideDir(
      dir = rootNode,
      rect = fullRect,
      depth = 0,
      surface = CushionSurface(),
      ridgeHeight = initialRidgeHeight,
      groupKey = rootNode.path,
      groupLabel = rootNode.name,
      groupPath = rootNode.path,
      dirBaseColor = palette[0],
    )

    val legend =
      computeLegend(
        rootNode = rootNode,
        colorMode = colorMode,
        darkTheme = darkTheme,
        rootFilesLegendLabel = rootFilesLegendLabel,
      )

    return TreemapScene(
      rootPath = rootNode.path,
      rootBytes = rootNode.size,
      width = width,
      height = height,
      colorMode = colorMode,
      directoryFrames = directoryFrames,
      leafTiles = leafTiles,
      legend = legend,
    )
  }

  private fun dominantFileKindOf(dir: DiskNode): FileKind {
    if (!dir.isDir) return dir.kind
    val totals = java.util.EnumMap<FileKind, Long>(FileKind::class.java)
    val stack = ArrayDeque<DiskNode>()
    stack.addLast(dir)
    var visited = 0
    while (stack.isNotEmpty() && visited < 4_096) {
      val cur = stack.removeLast()
      visited++
      if (!cur.isDir) {
        totals[cur.kind] = StorageAnalyzer.saturatingAdd(totals[cur.kind] ?: 0L, cur.size)
      } else {
        for (c in cur.children) stack.addLast(c)
      }
    }
    return totals.entries.maxByOrNull { it.value }?.key ?: FileKind.Other
  }

  /**
   * Iterative Bruls–Huizing–van Wijk Squarified Treemap partitioner. Preserves exact area
   * proportions while optimizing rectangle aspect ratios toward 1:1.
   */
  private fun squarifyItems(
    items: List<WeightedChild>,
    bounds: TreemapRect,
  ): List<Pair<WeightedChild, TreemapRect>> {
    if (items.isEmpty() || bounds.width <= 0f || bounds.height <= 0f) return emptyList()
    if (items.size == 1) return listOf(items[0] to bounds)

    val out = ArrayList<Pair<WeightedChild, TreemapRect>>(items.size)
    var remRect = bounds
    var remBytes = items.sumOf { it.bytes.toDouble() }
    if (remBytes <= 0.0) return emptyList()

    val row = ArrayList<WeightedChild>(16)
    var rowSumBytes = 0.0
    var idx = 0

    fun worstAspectRatio(
      sumBytes: Double,
      maxBytes: Double,
      minBytes: Double,
      shortSidePx: Double,
      scalePxPerByte: Double,
    ): Double {
      val sArea = sumBytes * scalePxPerByte
      val maxArea = maxBytes * scalePxPerByte
      val minArea = minBytes * scalePxPerByte
      if (sArea <= 0.0 || minArea <= 0.0 || shortSidePx <= 0.0) return Double.MAX_VALUE
      val w2 = shortSidePx * shortSidePx
      val s2 = sArea * sArea
      return max((w2 * maxArea) / s2, s2 / (w2 * minArea))
    }

    fun commitRow() {
      if (row.isEmpty()) return
      val horizontalSplit = remRect.width >= remRect.height
      val fraction = if (remBytes > 0.0) (rowSumBytes / remBytes).coerceIn(0.0, 1.0) else 1.0
      val isFinalRow = idx >= items.size

      if (horizontalSplit) {
        val stripW = if (isFinalRow) remRect.width else (remRect.width * fraction.toFloat())
        val stripRight =
          if (isFinalRow) remRect.right else (remRect.left + stripW).coerceAtMost(remRect.right)
        var curTop = remRect.top
        for (rIdx in row.indices) {
          val rItem = row[rIdx]
          val itemBottom =
            if (rIdx == row.lastIndex) {
              remRect.bottom
            } else {
              val itemFrac =
                if (rowSumBytes > 0.0) (rItem.bytes.toDouble() / rowSumBytes).toFloat() else 0f
              (curTop + remRect.height * itemFrac).coerceIn(curTop, remRect.bottom)
            }
          out += rItem to TreemapRect(remRect.left, curTop, stripRight, itemBottom)
          curTop = itemBottom
        }
        remRect = TreemapRect(stripRight, remRect.top, remRect.right, remRect.bottom)
      } else {
        val stripH = if (isFinalRow) remRect.height else (remRect.height * fraction.toFloat())
        val stripBottom =
          if (isFinalRow) remRect.bottom else (remRect.top + stripH).coerceAtMost(remRect.bottom)
        var curLeft = remRect.left
        for (rIdx in row.indices) {
          val rItem = row[rIdx]
          val itemRight =
            if (rIdx == row.lastIndex) {
              remRect.right
            } else {
              val itemFrac =
                if (rowSumBytes > 0.0) (rItem.bytes.toDouble() / rowSumBytes).toFloat() else 0f
              (curLeft + remRect.width * itemFrac).coerceIn(curLeft, remRect.right)
            }
          out += rItem to TreemapRect(curLeft, remRect.top, itemRight, stripBottom)
          curLeft = itemRight
        }
        remRect = TreemapRect(remRect.left, stripBottom, remRect.right, remRect.bottom)
      }
      remBytes = (remBytes - rowSumBytes).coerceAtLeast(0.0)
      row.clear()
      rowSumBytes = 0.0
    }

    while (idx < items.size) {
      if (remRect.width <= 0f || remRect.height <= 0f || remBytes <= 0.0) break
      val candidate = items[idx]
      if (row.isEmpty()) {
        row += candidate
        rowSumBytes = candidate.bytes.toDouble()
        idx++
        continue
      }

      val shortSide = min(remRect.width, remRect.height).toDouble()
      val scale = (remRect.area.toDouble()) / remBytes
      val curWorst =
        worstAspectRatio(
          sumBytes = rowSumBytes,
          maxBytes = row.first().bytes.toDouble(),
          minBytes = row.last().bytes.toDouble(),
          shortSidePx = shortSide,
          scalePxPerByte = scale,
        )
      val nextSum = rowSumBytes + candidate.bytes.toDouble()
      val nextWorst =
        worstAspectRatio(
          sumBytes = nextSum,
          maxBytes = max(row.first().bytes, candidate.bytes).toDouble(),
          minBytes = min(row.last().bytes, candidate.bytes).toDouble(),
          shortSidePx = shortSide,
          scalePxPerByte = scale,
        )

      if (nextWorst <= curWorst) {
        row += candidate
        rowSumBytes = nextSum
        idx++
      } else {
        commitRow()
      }
    }
    if (row.isNotEmpty()) {
      commitRow()
    }
    return out
  }

  /**
   * Renders [scene] into an `ARGB_8888` pixel buffer of size `pixelWidth * pixelHeight` using
   * WinDirStat / van Wijk directional Lambertian 3D cushion shading (`L = normalize(-1, -1, 1.8)`).
   *
   * Safe against transient `<= 0` resize dimensions (returns an empty `IntArray`).
   */
  fun renderCushionPixels(
    scene: TreemapScene,
    pixelWidth: Int,
    pixelHeight: Int,
    ambient: Double = 0.22,
    diffuse: Double = 0.84,
    backgroundArgb: Int = 0xFF1E2228.toInt(),
  ): IntArray {
    if (pixelWidth <= 0 || pixelHeight <= 0 || scene.width <= 0f || scene.height <= 0f) {
      return IntArray(0)
    }
    val totalPixelsLong = pixelWidth.toLong() * pixelHeight.toLong()
    if (totalPixelsLong <= 0L || totalPixelsLong > MAX_RENDER_PIXELS) {
      return IntArray(0)
    }
    val pixels = IntArray(pixelWidth * pixelHeight) { backgroundArgb }
    if (scene.leafTiles.isEmpty()) return pixels

    // Normalized light source from top-left-front (WinDirStat convention: lx < 0, ly < 0, lz > 0)
    val rawLx = -1.0
    val rawLy = -1.0
    val rawLz = 1.8
    val lLen = sqrt(rawLx * rawLx + rawLy * rawLy + rawLz * rawLz)
    val lx = rawLx / lLen
    val ly = rawLy / lLen
    val lz = rawLz / lLen

    val scaleX = pixelWidth.toFloat() / scene.width
    val scaleY = pixelHeight.toFloat() / scene.height
    val invScaleX = scene.width.toDouble() / pixelWidth.toDouble()
    val invScaleY = scene.height.toDouble() / pixelHeight.toDouble()

    for (tile in scene.leafTiles) {
      val x0 = (tile.rect.left * scaleX).roundToInt().coerceIn(0, pixelWidth)
      val x1 = (tile.rect.right * scaleX).roundToInt().coerceIn(0, pixelWidth)
      val y0 = (tile.rect.top * scaleY).roundToInt().coerceIn(0, pixelHeight)
      val y1 = (tile.rect.bottom * scaleY).roundToInt().coerceIn(0, pixelHeight)
      if (x1 <= x0 || y1 <= y0) continue

      val baseR = (tile.baseArgb ushr 16) and 0xFF
      val baseG = (tile.baseArgb ushr 8) and 0xFF
      val baseB = tile.baseArgb and 0xFF
      val surf = tile.surface

      for (py in y0 until y1) {
        val sy = (py + 0.5) * invScaleY
        val ny = -(surf.by + surf.ay * sy)
        val ny2Plus1 = ny * ny + 1.0
        val nyDotLyPlusLz = ny * ly + lz
        val rowOffset = py * pixelWidth

        for (px in x0 until x1) {
          val sx = (px + 0.5) * invScaleX
          val nx = -(surf.bx + surf.ax * sx)
          val cosAngle = (nx * lx + nyDotLyPlusLz) / sqrt(nx * nx + ny2Plus1)
          val intensity = (ambient + diffuse * max(0.0, cosAngle)).coerceIn(0.08, 1.12)

          val r = (baseR * intensity).toInt().coerceIn(0, 255)
          val g = (baseG * intensity).toInt().coerceIn(0, 255)
          val b = (baseB * intensity).toInt().coerceIn(0, 255)
          pixels[rowOffset + px] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
      }
    }
    return pixels
  }
}
