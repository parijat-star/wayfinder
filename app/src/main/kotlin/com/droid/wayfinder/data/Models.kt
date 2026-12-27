// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.util.Locale

enum class ViewMode {
  Details,
  List,
  Grid,
  Columns,
}

enum class SortKey {
  Name,
  Modified,
  Type,
  Size,
  Tags,
  Permissions,
}

const val MIN_NAME_COLUMN_WIDTH_DP = 140f
const val MIN_COLUMN_WIDTH_DP = 64f
const val MAX_COLUMN_WIDTH_DP = 360f

val DEFAULT_METADATA_COLUMNS: List<SortKey> =
  listOf(
    SortKey.Modified,
    SortKey.Type,
    SortKey.Size,
    SortKey.Tags,
    SortKey.Permissions,
  )

val DEFAULT_COLUMN_WIDTHS: Map<SortKey, Float> =
  mapOf(
    SortKey.Modified to 168f,
    SortKey.Type to 132f,
    SortKey.Size to 88f,
    SortKey.Tags to 96f,
    SortKey.Permissions to 118f,
  )

fun defaultColumnWidth(key: SortKey): Float = DEFAULT_COLUMN_WIDTHS[key] ?: 100f

fun defaultColumnVisible(key: SortKey): Boolean =
  when (key) {
    SortKey.Name,
    SortKey.Modified,
    SortKey.Type,
    SortKey.Size -> true
    SortKey.Tags,
    SortKey.Permissions -> false
  }

val SortKey.headerLabel: String
  get() =
    when (this) {
      SortKey.Name -> "Name"
      SortKey.Modified -> "Date modified"
      SortKey.Type -> "Type"
      SortKey.Size -> "Size"
      SortKey.Tags -> "Tags"
      SortKey.Permissions -> "Permissions"
    }

enum class ThemeMode(val label: String) {
  System("System"),
  Light("Light"),
  Dark("Dark"),
}

/**
 * What a touch tap-and-hold on a file does. Auto: select on compact (< 600.dp) screens, open the
 * menu elsewhere.
 */
enum class TouchHold(val label: String) {
  Auto("Auto"),
  Menu("Menu"),
  Select("Select"),
}

/**
 * When the file operations row shows. Auto: only on compact (< 600.dp) screens without a desktop
 * caption bar.
 */
enum class FileOpsBarMode {
  Auto,
  On,
  Off,
}

enum class SidebarModule {
  GoogleDrive,
  OneDrive,
  Dropbox,
  NetworkAndCloud,
  Phone,
  LinuxFiles,
  ColorTags,
}

data class SidebarVisibility(
  val hidden: Set<SidebarModule> = emptySet(),
) {
  fun isVisible(module: SidebarModule): Boolean = module !in hidden

  val googleDrive: Boolean
    get() = isVisible(SidebarModule.GoogleDrive)

  val oneDrive: Boolean
    get() = isVisible(SidebarModule.OneDrive)

  val dropbox: Boolean
    get() = isVisible(SidebarModule.Dropbox)

  val networkAndCloud: Boolean
    get() = isVisible(SidebarModule.NetworkAndCloud)

  val phone: Boolean
    get() = isVisible(SidebarModule.Phone)

  val linuxFiles: Boolean
    get() = isVisible(SidebarModule.LinuxFiles)

  val colorTags: Boolean
    get() = isVisible(SidebarModule.ColorTags)

  fun withVisible(module: SidebarModule, visible: Boolean): SidebarVisibility =
    copy(hidden = if (visible) hidden - module else hidden + module)

  fun serialize(): String = hidden.joinToString(",") { it.name }

  companion object {
    fun parse(raw: String?): SidebarVisibility {
      if (raw.isNullOrBlank()) return SidebarVisibility()
      val parsed =
        raw
          .split(',', '\n')
          .mapNotNull { token ->
            val t = token.trim()
            SidebarModule.entries.firstOrNull { it.name.equals(t, ignoreCase = true) }
          }
          .toSet()
      return SidebarVisibility(parsed)
    }
  }
}

enum class SettingsSection {
  Integrations,
  Appearance,
  FilesAndView,
  SystemAndAbout,
}

/** Google Drive account discovered on the device. */
data class DriveAccount(
  val email: String,
  val title: String = "Drive",
  val mountPath: String? = null,
  val isMounted: Boolean = mountPath != null,
  val unlinkedSqlId: String? = null,
) {
  val isAccountLinked: Boolean
    get() = unlinkedSqlId == null && email.contains('@')
}

enum class PhoneTransport {
  QUICK_ACCESS,
  USB_MTP,
  STORAGE_VOLUME,
  BLUETOOTH_UNMOUNTED,
}

/** Paired smartphone (e.g. Pixel 9) discovered on the device. */
data class PairedPhone(
  val name: String = "Pixel 9",
  val subtitle: String = "Internal Storage",
  val path: String = FsPath.PHONE_ROOT,
  val isConnected: Boolean = true,
  val authority: String? = null,
  val isMounted: Boolean = path != FsPath.PHONE_ROOT,
  val transport: PhoneTransport = PhoneTransport.QUICK_ACCESS,
)

/** Finder-style color labels; [argb] is the dot color. */
enum class ColorTag(val label: String, val argb: Long) {
  Urgent("Urgent", 0xFFD93025),
  Review("Review", 0xFFE8710A),
  WIP("WIP", 0xFFF9AB00),
  Approved("Approved", 0xFF1E8E3E),
  Spec("Spec", 0xFF1A73E8),
  Build("Build", 0xFF9334E6),
  Archive("Archive", 0xFF80868B);

  companion object {
    fun fromName(n: String): ColorTag? = entries.firstOrNull {
      it.name.equals(n, ignoreCase = true)
    }
  }
}

enum class FileKind(val label: String) {
  Folder("Folder"),
  Image("Image"),
  Video("Video"),
  Audio("Audio"),
  Pdf("PDF document"),
  Document("Document"),
  Sheet("Spreadsheet"),
  Slides("Presentation"),
  Archive("Archive"),
  Code("Source code"),
  Apk("Android app"),
  Text("Text file"),
  Other("File");

  companion object {
    private val map: Map<String, FileKind> = buildMap {
      fun add(kind: FileKind, vararg exts: String) = exts.forEach { put(it, kind) }
      add(
        Image,
        "jpg",
        "jpeg",
        "jpe",
        "jfif",
        "png",
        "gif",
        "webp",
        "bmp",
        "dib",
        "heic",
        "heif",
        "avif",
        "jxl",
        "svg",
        "svgz",
        "tif",
        "tiff",
        "ico",
        "cur",
        "dng",
        "raw",
        "cr2",
        "cr3",
        "nef",
        "arw",
        "orf",
        "rw2",
        "pef",
        "raf",
        "srw",
        "psd",
        "xcf",
      )
      add(
        Video,
        "mp4",
        "mkv",
        "mov",
        "avi",
        "webm",
        "3gp",
        "3g2",
        "m4v",
        "ts",
        "m2ts",
        "flv",
        "f4v",
        "wmv",
        "asf",
        "mpg",
        "mpeg",
        "mpe",
        "m2v",
        "vob",
        "ogv",
        "divx",
        "rm",
        "rmvb",
      )
      add(
        Audio,
        "mp3",
        "wav",
        "flac",
        "ogg",
        "oga",
        "m4a",
        "aac",
        "opus",
        "amr",
        "wma",
        "aiff",
        "aif",
        "aifc",
        "alac",
        "ape",
        "wv",
        "mid",
        "midi",
        "mka",
        "ac3",
        "dts",
        "dsf",
        "dff",
        "mp2",
      )
      add(Pdf, "pdf")
      add(
        Document,
        "doc",
        "docx",
        "docm",
        "dot",
        "dotx",
        "odt",
        "ott",
        "rtf",
        "pages",
        "tex",
        "wps",
        "abw",
      )
      add(
        Sheet,
        "xls",
        "xlsx",
        "xlsm",
        "xlsb",
        "xltx",
        "ods",
        "ots",
        "csv",
        "tsv",
        "numbers",
        "parquet",
      )
      add(Slides, "ppt", "pptx", "pptm", "pps", "ppsx", "odp", "otp", "key")
      add(
        Archive,
        "zip",
        "rar",
        "7z",
        "tar",
        "gz",
        "tgz",
        "bz2",
        "tbz",
        "tbz2",
        "xz",
        "txz",
        "zst",
        "tzst",
        "lz4",
        "lzma",
        "cab",
        "iso",
        "img",
        "dmg",
        "vhd",
        "vhdx",
        "qcow2",
        "jar",
        "war",
        "deb",
        "rpm",
        "cbz",
        "cbr",
      )
      add(
        Code,
        "kt",
        "java",
        "py",
        "pyi",
        "js",
        "jsx",
        "tsx",
        "mjs",
        "cjs",
        "mts",
        "cts",
        "html",
        "htm",
        "css",
        "scss",
        "sass",
        "less",
        "json",
        "jsonc",
        "xml",
        "c",
        "cpp",
        "cc",
        "cxx",
        "h",
        "hpp",
        "rs",
        "go",
        "dart",
        "swift",
        "rb",
        "php",
        "cs",
        "sql",
        "sh",
        "bash",
        "zsh",
        "fish",
        "bat",
        "ps1",
        "gradle",
        "kts",
        "toml",
        "properties",
        "pro",
        "cmake",
        "mk",
        "lock",
        "proto",
        "graphql",
        "vue",
        "svelte",
        "yml",
        "yaml",
        "md",
        "lua",
        "r",
        "scala",
        "groovy",
        "zig",
        "nim",
      )
      add(Apk, "apk", "apks", "apkm", "aab", "xapk")
      add(Text, "txt", "log", "ini", "conf", "cfg", "nfo", "srt", "vtt", "ass", "ssa", "sub")
    }

    fun fromName(name: String): FileKind {
      val dot = name.lastIndexOf('.')
      if (dot <= 0 || dot >= name.lastIndex) return Other
      val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
      return map[ext] ?: Other
    }
  }
}

/**
 * True when [name] has a non-empty file extension after a non-leading dot (e.g. `a.txt`,
 * `.hidden.png`).
 */
fun hasFileExtension(name: String): Boolean {
  val dot = name.lastIndexOf('.')
  return dot > 0 && dot < name.lastIndex
}

/** A single item in a folder listing (local file, SMB entry, SMB share/server, ...). */
data class FileEntry(
  val path: String,
  val name: String,
  val isDir: Boolean,
  val size: Long = 0L,
  val modified: Long = 0L,
  val isHidden: Boolean = name.startsWith("."),
  val isServer: Boolean = false,
  val isShare: Boolean = false,
  val subtitle: String? = null,
  /** POSIX st_mode for local files (0 = unknown). */
  val mode: Int = 0,
  /**
   * True for symbolic links (local files): recursive operations never descend into linked folders.
   */
  val isLink: Boolean = false,
  /** True for password-protected entries inside an archive. */
  val isEncrypted: Boolean = false,
) {
  val kind: FileKind
    get() = if (isDir) FileKind.Folder else FileKind.fromName(name)

  val extension: String
    get() {
      if (isDir) return ""
      val dot = name.lastIndexOf('.')
      return if (dot > 0 && dot < name.lastIndex) name.substring(dot + 1) else ""
    }

  val typeLabel: String
    get() =
      when {
        isServer -> "Server"
        isShare -> "Network share"
        isDir -> "Folder"
        extension.isNotEmpty() && kind == FileKind.Other -> "${extension.uppercase()} file"
        else -> kind.label
      }
}
