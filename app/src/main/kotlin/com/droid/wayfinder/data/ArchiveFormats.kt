// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.Closeable
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** User-selectable output archive formats in the Compress dialog. */
enum class ArchiveFormat(
  val extension: String,
  val label: String,
  val supportsPassword: Boolean,
) {
  ZIP(".zip", "ZIP", supportsPassword = true),
  SEVEN_Z(".7z", "7z", supportsPassword = true),
  TAR_GZ(".tar.gz", "TAR.GZ", supportsPassword = false),
}

/**
 * Multi-entry container archive formats that Wayfinder can browse as virtual read-only folder
 * trees.
 */
enum class ArchiveContainerKind {
  ZIP,
  SEVEN_Z,
  RAR,
  TAR,
  CPIO,
  AR,
}

/** Outer stream compression wrapping a `.tar` container. */
enum class TarCompression {
  NONE,
  GZIP,
  BZIP2,
  XZ,
  LZ4,
  UNIX_Z,
}

/**
 * Standalone single-file compressed streams (extractable via "Extract here", not folder-browsable).
 */
enum class SingleStreamKind(val suffix: String) {
  GZIP(".gz"),
  BZIP2(".bz2"),
  XZ(".xz"),
  LZ4(".lz4"),
}

/**
 * Structured archive error codes mapped to localized UI messages without leaking internal paths.
 */
enum class ArchiveErrorKind {
  RAR4_UNSUPPORTED,
  SEVEN_Z_UNSUPPORTED_CODEC,
  ARCHIVE_DAMAGED,
  ARCHIVE_OUT_OF_MEMORY,
  REMOTE_MULTIVOLUME_RAR,
  ARCHIVE_KDF_LIMIT,
  ARCHIVE_DICTIONARY_LIMIT,
}

/**
 * [IOException] carrying a structured [kind] and optional user-safe [detail] (such as a codec label
 * like `"ARM64"` or `"BCJ2"`, or a megabyte size) so the UI layer can display localized messages.
 */
class ArchiveErrorException(
  val kind: ArchiveErrorKind,
  message: String,
  val detail: String? = null,
  cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Process-wide memory budget for large 7z / RAR5 decompression dictionaries & sliding windows so
 * concurrent thumbnails, Quick Look previews, and extractions never OOM the Android JVM heap.
 */
object ArchiveMemoryBudget {
  private const val MIN_PER_DECODER_BYTES = 32L shl 20
  private const val HARD_MAX_PER_DECODER_BYTES = 128L shl 20
  private const val ACQUIRE_TIMEOUT_MS = 5_000L

  private val totalBudgetMb: Int = run {
    val heapMb = (Runtime.getRuntime().maxMemory() ushr 20).coerceAtLeast(64L)
    (heapMb / 2L).toInt().coerceIn(64, 192)
  }

  private val permits = Semaphore(totalBudgetMb, true)

  /** Maximum per-stream dictionary/window memory allowed for this device's JVM heap ceiling. */
  fun maxPerDecoderBytes(maxHeapBytes: Long = Runtime.getRuntime().maxMemory()): Long {
    val third = (maxHeapBytes / 3L).coerceAtLeast(MIN_PER_DECODER_BYTES)
    return minOf(HARD_MAX_PER_DECODER_BYTES, third)
  }

  /** Same limit as [maxPerDecoderBytes] expressed in KiB for `SevenZFile` and `XZInputStream`. */
  fun maxPerDecoderKb(maxHeapBytes: Long = Runtime.getRuntime().maxMemory()): Int =
    (maxPerDecoderBytes(maxHeapBytes) ushr 10).toInt()

  /** Holds [mb] MiB of reserved decoder budget until [close] is invoked. */
  class Lease internal constructor(private val mb: Int) : Closeable {
    private val released = AtomicBoolean(false)

    override fun close() {
      if (released.compareAndSet(false, true) && mb > 0) {
        permits.release(mb)
      }
    }
  }

  /**
   * Reserves [requestedBytes] from the global decoder budget, throwing [ArchiveErrorException] with
   * [ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY] if the request exceeds heap limits or times out.
   */
  fun acquire(requestedBytes: Long): Lease {
    if (requestedBytes < 0L) {
      throw ArchiveErrorException(
        kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
        message = "Invalid archive dictionary memory request",
      )
    }
    val perCap = maxPerDecoderBytes()
    if (requestedBytes > perCap) {
      throw ArchiveErrorException(
        kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
        message =
          "Archive dictionary requires ${(requestedBytes + (1L shl 20) - 1) ushr 20} MB (limit ${perCap ushr 20} MB)",
        detail = "${perCap ushr 20}",
      )
    }
    val mb = ((requestedBytes + (1L shl 20) - 1L) ushr 20).toInt().coerceIn(1, totalBudgetMb)
    val acquired =
      try {
        permits.tryAcquire(mb, ACQUIRE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
      } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw java.io.InterruptedIOException("Cancelled").also { it.initCause(e) }
      }
    if (!acquired) {
      throw ArchiveErrorException(
        kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
        message = "Not enough memory available to open this archive right now",
      )
    }
    return Lease(mb)
  }
}

/**
 * Centralized registry of archive and compressed-stream file extensions, MIME types, and path
 * splitting.
 */
object ArchiveFormats {
  /**
   * Matches `<archiveExt>!` followed by `/` or end-of-string for virtual archive paths
   * (`/dir/a.7z!/inner/file`, `/dir/b.tar.xz!`). Compound `.tar.*` extensions precede single
   * extensions.
   */
  val ARCHIVE_PATH_MARKER: Regex =
    Regex(
      "(\\.(?:tar\\.gz|tar\\.bz2|tar\\.xz|tar\\.lz4|tar\\.z|" +
        "zip|7z|rar|tar|tgz|tbz2|tbz|txz|tlz4|taz|" +
        "cbz|cb7|cbr|cbt|cpio|deb|ar|jar|aar|whl|epub|r\\d{2,3}))!(?=/|$)",
      RegexOption.IGNORE_CASE,
    )

  private val MULTI_PART_RAR_SUFFIX = Regex("\\.part\\d+\\.rar$", RegexOption.IGNORE_CASE)
  private val OLD_NUMBERED_RAR_SUFFIX = Regex("\\.r\\d{2,3}$", RegexOption.IGNORE_CASE)

  private val APK_EXTENSIONS = setOf(".apk", ".apks", ".xapk", ".apkm")

  /**
   * Document and package container extensions that users expect to open in their dedicated reader
   * or default handler on double-click/Enter, while still supporting explicit "Browse archive" and
   * "Extract archive here" actions from context menus and the command palette.
   */
  private val DOCUMENT_CONTAINER_EXTENSIONS =
    setOf(
      ".epub",
      ".cbz",
      ".cbr",
      ".cb7",
      ".cbt",
      ".jar",
      ".aar",
      ".whl",
      ".deb",
    )

  private val ZIP_EXTENSIONS =
    setOf(
      ".zip",
      ".cbz",
      ".jar",
      ".aar",
      ".whl",
      ".epub",
    )

  private val SEVEN_Z_EXTENSIONS =
    setOf(
      ".7z",
      ".cb7",
    )

  private val RAR_EXTENSIONS =
    setOf(
      ".rar",
      ".cbr",
    )

  private val CPIO_EXTENSIONS = setOf(".cpio")

  private val AR_EXTENSIONS = setOf(".ar", ".deb")

  /**
   * Standard MIME types registered in `AndroidManifest.xml` for `ACTION_VIEW` archive browsing.
   * Deliberately excludes document/package containers (ebooks, comics, jars, debs) so Android's
   * "Open with" respects dedicated reader/installer apps.
   */
  val BROWSABLE_ARCHIVE_MIMES: Set<String> =
    setOf(
      "application/zip",
      "application/x-zip",
      "application/x-zip-compressed",
      "application/x-7z-compressed",
      "application/vnd.rar",
      "application/x-rar-compressed",
      "application/x-rar",
      "application/gzip",
      "application/x-gzip",
      "application/x-tar",
      "application/x-gtar",
      "application/x-gtar-compressed",
      "application/x-compressed-tar",
      "application/x-bzip-compressed-tar",
      "application/x-xz-compressed-tar",
      "application/x-lz4-compressed-tar",
      "application/x-cpio",
      "application/x-archive",
    )

  private fun isApkLike(lower: String): Boolean = APK_EXTENSIONS.any { ext ->
    lower.length > ext.length && lower.endsWith(ext)
  }

  private fun hasNonEmptyStem(lower: String, ext: String): Boolean =
    lower.length > ext.length && lower.endsWith(ext)

  /**
   * Returns the [TarCompression] if [name] is a `.tar` or compressed tarball, or null otherwise.
   */
  fun tarCompressionOf(name: String): TarCompression? {
    val lower = name.trim().lowercase(Locale.ROOT)
    return when {
      hasNonEmptyStem(lower, ".tar.gz") || hasNonEmptyStem(lower, ".tgz") -> TarCompression.GZIP
      hasNonEmptyStem(lower, ".tar.bz2") ||
        hasNonEmptyStem(lower, ".tbz2") ||
        hasNonEmptyStem(lower, ".tbz") -> TarCompression.BZIP2
      hasNonEmptyStem(lower, ".tar.xz") || hasNonEmptyStem(lower, ".txz") -> TarCompression.XZ
      hasNonEmptyStem(lower, ".tar.lz4") || hasNonEmptyStem(lower, ".tlz4") -> TarCompression.LZ4
      hasNonEmptyStem(lower, ".tar.z") || hasNonEmptyStem(lower, ".taz") -> TarCompression.UNIX_Z
      hasNonEmptyStem(lower, ".tar") || hasNonEmptyStem(lower, ".cbt") -> TarCompression.NONE
      else -> null
    }
  }

  /**
   * Classifies [name] into a folder-browsable [ArchiveContainerKind], or null if not a browsable
   * archive.
   */
  fun containerKindOf(name: String): ArchiveContainerKind? {
    val lower = name.trim().lowercase(Locale.ROOT)
    if (lower.isEmpty() || isApkLike(lower)) return null
    if (tarCompressionOf(lower) != null) return ArchiveContainerKind.TAR
    if (ZIP_EXTENSIONS.any { hasNonEmptyStem(lower, it) }) return ArchiveContainerKind.ZIP
    if (SEVEN_Z_EXTENSIONS.any { hasNonEmptyStem(lower, it) }) return ArchiveContainerKind.SEVEN_Z
    if (RAR_EXTENSIONS.any { hasNonEmptyStem(lower, it) }) return ArchiveContainerKind.RAR
    if (
      OLD_NUMBERED_RAR_SUFFIX.containsMatchIn(lower) && lower.substringBeforeLast('.').isNotEmpty()
    ) {
      return ArchiveContainerKind.RAR
    }
    if (CPIO_EXTENSIONS.any { hasNonEmptyStem(lower, it) }) return ArchiveContainerKind.CPIO
    if (AR_EXTENSIONS.any { hasNonEmptyStem(lower, it) }) return ArchiveContainerKind.AR
    return null
  }

  /**
   * Returns the [SingleStreamKind] when [name] is a standalone compressed single-file stream (e.g.
   * `server.log.gz`, `dump.sql.bz2`, `image.raw.xz`, `trace.bin.lz4`) rather than a `.tar.*`
   * archive.
   */
  fun singleStreamKindOf(name: String): SingleStreamKind? {
    val lower = name.trim().lowercase(Locale.ROOT)
    if (lower.isEmpty() || tarCompressionOf(lower) != null) return null
    return when {
      hasNonEmptyStem(lower, ".gz") -> SingleStreamKind.GZIP
      hasNonEmptyStem(lower, ".bz2") -> SingleStreamKind.BZIP2
      hasNonEmptyStem(lower, ".xz") -> SingleStreamKind.XZ
      hasNonEmptyStem(lower, ".lz4") -> SingleStreamKind.LZ4
      else -> null
    }
  }

  /**
   * True when [name] is a document/package container that opens externally by default (browse via
   * context menu).
   */
  fun isDocumentContainerArchiveName(name: String): Boolean {
    val lower = name.trim().lowercase(Locale.ROOT)
    return DOCUMENT_CONTAINER_EXTENSIONS.any { hasNonEmptyStem(lower, it) }
  }

  /**
   * True when [name] is a multi-entry archive that Wayfinder can mount and browse as a folder tree.
   */
  fun isBrowsableArchiveName(name: String): Boolean = containerKindOf(name) != null

  /** True when double-clicking / pressing Enter on [name] should browse it directly as a folder. */
  fun isDirectBrowseArchiveName(name: String): Boolean =
    isBrowsableArchiveName(name) && !isDocumentContainerArchiveName(name)

  /**
   * True when [name] can be extracted via "Extract archive here" (browsable containers +
   * `.gz`/`.bz2`/`.xz`/`.lz4`).
   */
  fun isExtractableArchiveName(name: String): Boolean =
    isBrowsableArchiveName(name) || singleStreamKindOf(name) != null

  /**
   * True for plain `.gz` files (excluding `.tar.gz`), used to reject ambiguous `application/gzip`
   * VIEW intents.
   */
  fun isPlainGzipName(name: String): Boolean = singleStreamKindOf(name) == SingleStreamKind.GZIP

  /** Maps an `ACTION_VIEW` archive MIME type to its canonical fallback file extension. */
  fun defaultExtensionForMime(mimeType: String?): String =
    when (mimeType?.lowercase(Locale.ROOT)) {
      "application/x-7z-compressed" -> ".7z"
      "application/x-cb7" -> ".cb7"
      "application/vnd.rar",
      "application/x-rar-compressed",
      "application/x-rar" -> ".rar"
      "application/vnd.comicbook-rar",
      "application/x-cbr" -> ".cbr"
      "application/vnd.comicbook+zip",
      "application/x-cbz" -> ".cbz"
      "application/x-cbt" -> ".cbt"
      "application/x-gtar-compressed" -> ".tgz"
      "application/gzip",
      "application/x-gzip",
      "application/x-gtar",
      "application/x-compressed-tar" -> ".tar.gz"
      "application/x-bzip-compressed-tar" -> ".tar.bz2"
      "application/x-xz-compressed-tar" -> ".tar.xz"
      "application/x-lz4-compressed-tar" -> ".tar.lz4"
      "application/x-tar" -> ".tar"
      "application/x-cpio" -> ".cpio"
      "application/vnd.debian.binary-package",
      "application/x-debian-package" -> ".deb"
      "application/x-archive" -> ".ar"
      "application/java-archive" -> ".jar"
      "application/epub+zip" -> ".epub"
      else -> ".zip"
    }

  /**
   * Returns the full extension suffix of [name] preserving compound suffixes (`.tar.gz`,
   * `.tar.bz2`, `.tar.xz`, `.tar.lz4`, `.tar.Z`), or falls back to the last `.ext`.
   */
  fun compoundExtensionOf(name: String): String {
    val lower = name.lowercase(Locale.ROOT)
    for (compound in listOf(".tar.gz", ".tar.bz2", ".tar.xz", ".tar.lz4", ".tar.z")) {
      if (lower.length > compound.length && lower.endsWith(compound)) {
        return name.substring(name.length - compound.length)
      }
    }
    val dot = name.lastIndexOf('.')
    return if (dot > 0 && name.length - dot <= 32) name.substring(dot) else ""
  }

  /**
   * Strips the archive or compressed-stream suffix from [archiveName] to produce a clean
   * folder/file base name (e.g. `backup.tar.xz` → `backup`, `photos.part01.rar` → `photos`,
   * `server.log.gz` → `server.log`).
   */
  fun stripArchiveExtension(archiveName: String): String {
    val trimmed = archiveName.trim()
    val lower = trimmed.lowercase(Locale.ROOT)
    for (compound in listOf(".tar.gz", ".tar.bz2", ".tar.xz", ".tar.lz4", ".tar.z")) {
      if (lower.length > compound.length && lower.endsWith(compound)) {
        return trimmed.dropLast(compound.length).ifBlank { "archive" }
      }
    }
    MULTI_PART_RAR_SUFFIX.find(trimmed)?.let { m ->
      val stem = trimmed.substring(0, m.range.first)
      if (stem.isNotBlank()) return stem
    }
    OLD_NUMBERED_RAR_SUFFIX.find(trimmed)?.let { m ->
      val stem = trimmed.substring(0, m.range.first)
      if (stem.isNotBlank()) return stem
    }
    for (ext in
      listOf(
        ".tbz2",
        ".tlz4",
        ".cpio",
        ".epub",
        ".zip",
        ".7z",
        ".rar",
        ".tar",
        ".tgz",
        ".tbz",
        ".txz",
        ".taz",
        ".cbz",
        ".cb7",
        ".cbr",
        ".cbt",
        ".deb",
        ".ar",
        ".jar",
        ".aar",
        ".whl",
        ".gz",
        ".bz2",
        ".xz",
        ".lz4",
      )) {
      if (lower.length > ext.length && lower.endsWith(ext)) {
        return trimmed.dropLast(ext.length).ifBlank { "archive" }
      }
    }
    return trimmed.substringBeforeLast('.', trimmed).ifBlank { "archive" }
  }
}
