// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

/**
 * A parsed `smb://` path. [host] is the server authority exactly as it appears in paths, and is
 * also the key for sessions and saved credentials: `host`, or `host:port` when the server doesn't
 * listen on 445. [server] and [port] are what to connect to ([server] keeps IPv6 brackets, e.g.
 * `[fe80::1]`).
 */
data class SmbPath(
  val host: String,
  val share: String?,
  val rel: String,
  val server: String = host,
  val port: Int = Protocol.SMB.defaultPort,
)

/**
 * Path helpers working for local paths (`/storage/...`), SMB (`smb://host/share/x`), virtual roots
 * (Network, Trash, Recents, Starred, `tag://Name`) and read-only zip paths
 * (`/dir/a.zip!/inner/file`). WebDAV (`dav://`, `davs://`), FTP (`ftp://`, `ftps://`) and SAF
 * mounts (`saf://<mountId>/x`) share the SMB path shape `scheme://authority/seg/...`; see
 * [isRemote].
 */
object FsPath {
  const val SMB_ROOT = "smb://"
  const val TRASH_ROOT = "trash://"
  const val RECENTS_ROOT = "recents://"
  const val STARRED_ROOT = "starred://"
  const val PHONE_ROOT = "phone://"
  const val SAFE_ROOT = "safe://"
  const val TAG_PREFIX = "tag://"
  internal val SAFE_SLOT_REGEX = Regex("^slot_[0-9a-f]{32}$")

  fun isSmb(p: String) = p.startsWith(SMB_ROOT)

  fun isPhone(p: String) = p == PHONE_ROOT || p.startsWith(PHONE_ROOT)

  fun isSafe(p: String) = p == SAFE_ROOT || p.startsWith(SAFE_ROOT)

  /**
   * Any network or SAF location (SMB, WebDAV, FTP, cloud/document providers): not readable via
   * java.io.File.
   */
  fun isRemote(p: String) = RemoteUri.schemeOf(p) != null

  fun isSaf(p: String) = p.startsWith(RemoteUri.SAF_SCHEME + "://")

  fun isDoc(p: String) = p.startsWith(RemoteUri.DOC_SCHEME + "://")

  fun isGdrive(p: String) = p.startsWith("gdrive://")

  fun isOneDrive(p: String) = p.startsWith(RemoteUri.ONEDRIVE_SCHEME + "://")

  fun isDropbox(p: String) = p.startsWith(RemoteUri.DROPBOX_SCHEME + "://")

  fun isLocal(p: String) = p.startsWith("/")

  fun isVirtual(p: String) =
    p == SMB_ROOT || p == TRASH_ROOT || isCollection(p) || p == PHONE_ROOT || p == SAFE_ROOT

  /** Virtual listings gathered from many folders (Recents, Starred, color tags). */
  fun isCollection(p: String) = p == RECENTS_ROOT || p == STARRED_ROOT || p.startsWith(TAG_PREFIX)

  fun tagPath(tag: ColorTag) = TAG_PREFIX + tag.name

  fun tagOf(p: String): ColorTag? =
    if (p.startsWith(TAG_PREFIX)) ColorTag.fromName(p.removePrefix(TAG_PREFIX)) else null

  /** True for paths inside an archive (including the archive root `a.zip!`, `b.tar.gz!`). */
  fun isZip(p: String) = zipSplit(p) != null

  fun isArchive(p: String) = isZip(p)

  /** A local file that can be opened with java.io.File (not network, not inside an archive). */
  fun isLocalFile(p: String) = isLocal(p) && !isZip(p)

  /** Locations where nothing can be created, renamed or deleted. */
  fun isReadOnly(p: String) = (isVirtual(p) && p != SAFE_ROOT) || isZip(p)

  private val archiveMarker =
    Regex("(\\.(?:zip|tar\\.gz|tgz|tar))!(?=/|$)", RegexOption.IGNORE_CASE)

  private fun collapseSlashes(s: String): String {
    val trimmed = s.trim('/')
    if (!trimmed.contains("//")) return trimmed
    return buildString(trimmed.length) {
      var prevSlash = false
      for (c in trimmed) {
        if (c == '/') {
          if (!prevSlash) append('/')
          prevSlash = true
        } else {
          append(c)
          prevSlash = false
        }
      }
    }
  }

  /**
   * Splits `/dir/a.zip!/x/y` or `/dir/a.tar.gz!/x/y` into (`/dir/a.tar.gz`, `x/y`); the archive
   * root yields an empty inner path.
   */
  fun zipSplit(p: String): Pair<String, String>? {
    if (!isLocal(p)) return null
    val m = archiveMarker.find(p) ?: return null
    val archive = p.substring(0, m.groups[1]!!.range.last + 1)
    val inner = collapseSlashes(p.substring(m.range.last + 1))
    return archive to inner
  }

  /** Virtual folder path that browses archive [zipFile]. */
  fun zipRoot(zipFile: String) = normalize(zipFile) + "!"

  fun normalize(p: String): String =
    when {
      isPhone(p) -> {
        val sub = collapseSlashes(p.removePrefix(PHONE_ROOT))
        if (sub.isEmpty()) PHONE_ROOT else "$PHONE_ROOT$sub"
      }
      isSafe(p) -> {
        val sub = collapseSlashes(p.removePrefix(SAFE_ROOT))
        if (sub.isEmpty()) SAFE_ROOT else "$SAFE_ROOT$sub"
      }
      isDoc(p) -> "doc://" + p.removePrefix("doc://").trimEnd('/')
      isRemote(p) -> {
        val scheme = p.substringBefore("://") + "://"
        scheme + collapseSlashes(p.removePrefix(scheme))
      }
      isVirtual(p) -> p
      else -> p.trimEnd('/').ifEmpty { "/" }
    }

  fun name(p: String): String =
    when {
      p == SMB_ROOT -> "Network"
      p == TRASH_ROOT -> "Trash"
      p == RECENTS_ROOT -> "Recents"
      p == STARRED_ROOT -> "Starred"
      p == PHONE_ROOT || (isPhone(p) && normalize(p) == PHONE_ROOT) -> "Phone"
      isPhone(p) -> normalize(p).removePrefix(PHONE_ROOT).substringAfterLast('/')
      p == SAFE_ROOT || (isSafe(p) && normalize(p) == SAFE_ROOT) -> "Safe Folder"
      isSafe(p) -> {
        val segs = normalize(p).removePrefix(SAFE_ROOT).split('/').filter { it.isNotEmpty() }
        when {
          segs.isEmpty() -> "Safe Folder"
          segs.size == 1 && SAFE_SLOT_REGEX.matches(segs[0]) -> "Safe Folder"
          else -> segs.last()
        }
      }
      isDoc(p) -> SystemDocumentsBridge.displayNameOf(p) ?: SystemDocumentsBridge.fallbackNameOf(p)
      p.startsWith(TAG_PREFIX) -> tagOf(p)?.label ?: p.removePrefix(TAG_PREFIX)
      p == "/" -> "/"
      else -> {
        val s = normalize(p).substringAfterLast('/')
        if (s.endsWith('!')) s.dropLast(1) else s
      }
    }

  fun parent(p: String): String? {
    val n = normalize(p)
    return when {
      n == "/" || isVirtual(n) || n == PHONE_ROOT -> null
      isPhone(n) -> {
        val sub = n.removePrefix(PHONE_ROOT).trim('/')
        if (!sub.contains('/')) PHONE_ROOT else "$PHONE_ROOT${sub.substringBeforeLast('/')}"
      }
      isSafe(n) -> {
        val segs = n.removePrefix(SAFE_ROOT).trim('/').split('/').filter { it.isNotEmpty() }
        when {
          segs.isEmpty() -> null
          segs.size == 1 -> SAFE_ROOT
          segs.size == 2 && SAFE_SLOT_REGEX.matches(segs[0]) -> SAFE_ROOT
          else -> SAFE_ROOT + segs.dropLast(1).joinToString("/")
        }
      }
      isDoc(n) -> {
        SystemDocumentsBridge.parentOf(n)
      }
      isOneDrive(n) -> {
        val scheme = RemoteUri.ONEDRIVE_SCHEME + "://"
        val rest = n.removePrefix(scheme)
        if (!rest.contains('/')) null else scheme + rest.substringBeforeLast('/')
      }
      isDropbox(n) -> {
        val scheme = RemoteUri.DROPBOX_SCHEME + "://"
        val rest = n.removePrefix(scheme)
        if (!rest.contains('/')) null else scheme + rest.substringBeforeLast('/')
      }
      isRemote(n) -> {
        // Server / mount roots sit under the virtual "Network" location.
        val scheme = n.substringBefore("://") + "://"
        val rest = n.removePrefix(scheme)
        if (!rest.contains('/')) SMB_ROOT else scheme + rest.substringBeforeLast('/')
      }
      // A relative path without '/' has no parent; substringBeforeLast would return it unchanged
      // and make parent() chains loop forever.
      !n.contains('/') -> null
      else -> n.substringBeforeLast('/').ifEmpty { "/" }
    }
  }

  fun child(dir: String, name: String): String = if (dir.endsWith("/")) dir + name else "$dir/$name"

  /**
   * Longest file name (in UTF-8 bytes) accepted by common file systems (ext4, f2fs, FAT/exFAT via
   * FUSE).
   */
  const val MAX_NAME_BYTES = 255

  /**
   * Maximum folder nesting followed by recursive operations (copy, delete, measure, compress,
   * search).
   */
  const val MAX_DEPTH = 256

  /**
   * True when [name] is a single path segment that can be joined to a folder without escaping it:
   * not empty, not `.` / `..`, and free of `/` and NUL. Used to drop hostile names from server
   * listings.
   */
  fun isSafeName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && name.none { it == '/' || it == '\u0000' }

  /**
   * Why [name] can't be used for a new / renamed item, or null when it's fine. Stricter than
   * [isSafeName]: also rejects backslashes, control characters, blank names and over-long names.
   */
  fun nameError(name: String): String? =
    when {
      name.isBlank() -> "Name can't be empty"
      name == "." || name == ".." -> "Invalid name"
      name.contains('/') || name.contains('\\') -> "Names can't contain slashes"
      name.any { it < ' ' || it == '\u007f' } -> "Names can't contain control characters"
      name.toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES -> "Name is too long"
      else -> null
    }

  /** True when [p] equals [ancestor] or lies beneath it. */
  fun isWithin(ancestor: String, p: String): Boolean {
    if (ancestor == p) return true
    val a = normalize(ancestor)
    val n = normalize(p)
    if (a == n) return true
    if (a.endsWith("://")) return n.startsWith(a)
    val aTrim = a.trimEnd('/')
    return n.startsWith("$aTrim/") || aTrim.isEmpty()
  }

  fun parseSmb(p: String): SmbPath {
    val parts = p.removePrefix(SMB_ROOT).split('/').filter { it.isNotEmpty() }
    val authority = parts.getOrElse(0) { "" }
    // smb://host/... (port 445), smb://host:1445/..., smb://[fe80::1]:1445/...
    val (server, port) = RemoteUri.splitAuthority(authority, Protocol.SMB.defaultPort)
    return SmbPath(
      host = authority,
      share = parts.getOrNull(1),
      rel = parts.drop(2).joinToString("/"),
      server = server,
      port = port,
    )
  }

  /** Parses user input such as `smb://user@host/share/dir`, `\\host\share`, or `host`. */
  fun parseServerInput(input: String): ServerInput? {
    var s = input.trim()
    if (s.isEmpty()) return null
    s = s.removePrefix("smb://").removePrefix("SMB://").replace('\\', '/').trim('/')
    var user: String? = null
    if (s.contains('@')) {
      user = s.substringBefore('@').takeIf { it.isNotEmpty() }
      s = s.substringAfter('@')
    }
    val parts = s.split('/').filter { it.isNotEmpty() }
    val host = parts.getOrNull(0) ?: return null
    val path = SMB_ROOT + parts.joinToString("/")
    return ServerInput(host, user, path)
  }

  /**
   * Ancestors from root to [p] inclusive, restricted to those at or below [root] (for local paths).
   */
  fun breadcrumbs(p: String, rootLabels: Map<String, String>): List<Pair<String, String>> {
    val n = normalize(p)
    if (isVirtual(n)) return listOf((rootLabels[n] ?: name(n)) to n)
    if (isPhone(n)) {
      val out = mutableListOf((rootLabels[PHONE_ROOT] ?: "Phone") to PHONE_ROOT)
      val rest = n.removePrefix(PHONE_ROOT).trim('/')
      if (rest.isNotEmpty()) {
        var cur = PHONE_ROOT
        rest
          .split('/')
          .filter { it.isNotEmpty() }
          .forEach { seg ->
            cur = if (cur.endsWith('/')) "$cur$seg" else "$cur/$seg"
            out += seg to cur
          }
      }
      return out
    }
    if (isSafe(n)) {
      val out = mutableListOf((rootLabels[SAFE_ROOT] ?: "Safe Folder") to SAFE_ROOT)
      val segs = n.removePrefix(SAFE_ROOT).trim('/').split('/').filter { it.isNotEmpty() }
      if (segs.size >= 2 && SAFE_SLOT_REGEX.matches(segs[0])) {
        var cur = "$SAFE_ROOT${segs[0]}/${segs[1]}"
        out += segs[1] to cur
        for (seg in segs.drop(2)) {
          cur = "$cur/$seg"
          out += seg to cur
        }
      } else if (segs.isNotEmpty() && !SAFE_SLOT_REGEX.matches(segs[0])) {
        var cur = SAFE_ROOT
        for (seg in segs) {
          cur = if (cur.endsWith('/')) "$cur$seg" else "$cur/$seg"
          out += seg to cur
        }
      }
      return out
    }
    if (isDoc(n)) {
      val chain = ArrayDeque<Pair<String, String>>()
      var cur: String? = n
      val visited = HashSet<String>()
      while (cur != null && visited.add(cur)) {
        val label = rootLabels[cur] ?: SystemDocumentsBridge.displayNameOf(cur) ?: name(cur)
        chain.addFirst(label to cur)
        cur = SystemDocumentsBridge.parentOf(cur)
      }
      return chain.toList()
    }
    if (isOneDrive(n)) {
      val root = RemoteUri.rootOf(n) ?: return listOf("OneDrive" to n)
      val out = mutableListOf((rootLabels[root] ?: name(root)) to root)
      var cur = root
      n.removePrefix(root)
        .split('/')
        .filter { it.isNotEmpty() }
        .forEach { seg ->
          cur = "$cur/$seg"
          out += seg to cur
        }
      return out
    }
    if (isDropbox(n)) {
      val root = RemoteUri.rootOf(n) ?: return listOf("Dropbox" to n)
      val out = mutableListOf((rootLabels[root] ?: name(root)) to root)
      var cur = root
      n.removePrefix(root)
        .split('/')
        .filter { it.isNotEmpty() }
        .forEach { seg ->
          cur = "$cur/$seg"
          out += seg to cur
        }
      return out
    }
    if (isRemote(n)) {
      // Saved servers / mounts with an alias start their crumbs at the labelled root.
      val mount =
        rootLabels.keys.filter { isRemote(it) && isWithin(it, n) }.maxByOrNull { it.length }
      if (mount != null || !isSmb(n)) {
        val root =
          mount ?: (n.substringBefore("://") + "://" + n.substringAfter("://").substringBefore('/'))
        val out =
          mutableListOf(
            (rootLabels[SMB_ROOT] ?: "Network") to SMB_ROOT,
            (rootLabels[root] ?: name(root)) to root,
          )
        var cur = root
        n.removePrefix(root)
          .split('/')
          .filter { it.isNotEmpty() }
          .forEach { seg ->
            cur = "$cur/$seg"
            out += seg to cur
          }
        return out
      }
    }
    if (isSmb(n)) {
      val sp = parseSmb(n)
      val out =
        mutableListOf(
          (rootLabels[SMB_ROOT] ?: "Network") to SMB_ROOT,
          sp.host to (SMB_ROOT + sp.host),
        )
      var cur = SMB_ROOT + sp.host
      if (sp.share != null) {
        cur = "$cur/${sp.share}"
        out += sp.share to cur
        sp.rel
          .split('/')
          .filter { it.isNotEmpty() }
          .forEach { seg ->
            cur = "$cur/$seg"
            out += seg to cur
          }
      }
      return out
    }
    // Hide internal `.Wayfinder-Trash/<slot>` segments so Miller columns, pane headers, and
    // Location rows stay rooted at Trash.
    val allSegments = n.split('/').filter { it.isNotEmpty() }
    val trashIdx = allSegments.indexOfFirst { it.equals(".Wayfinder-Trash", ignoreCase = true) }
    if (trashIdx >= 0 && allSegments.none { it == ".." }) {
      val trashLabel = rootLabels[TRASH_ROOT] ?: "Trash"
      val out = mutableListOf(trashLabel to TRASH_ROOT)
      if (allSegments.size >= trashIdx + 3) {
        var cur = "/" + allSegments.take(trashIdx + 3).joinToString("/")
        out += crumbLabel(allSegments[trashIdx + 2]) to cur
        for (seg in allSegments.drop(trashIdx + 3)) {
          cur = "$cur/$seg"
          out += crumbLabel(seg) to cur
        }
      }
      return out
    }
    val root = rootLabels.keys.filter { isWithin(it, n) }.maxByOrNull { it.length }
    // Hide internal cache/private ancestors for staged `view-archive` or private-directory archives
    // so
    // Miller columns, toolbar breadcrumbs, and display labels stay rooted at the archive itself.
    val zipParts = zipSplit(n)
    if (zipParts != null) {
      val archivePath = normalize(zipParts.first)
      val archiveSegs = archivePath.split('/').filter { it.isNotEmpty() }
      val isStagedViewArchive =
        root == null &&
          archiveSegs.none { it == ".." } &&
          ((archiveSegs.size >= 3 && archiveSegs[archiveSegs.size - 3] == "view-archive") ||
            (archiveSegs.size >= 2 && archiveSegs[archiveSegs.size - 2] == "view-archive"))
      val lowerArchive = archivePath.lowercase(java.util.Locale.ROOT)
      val isPrivateArchive =
        DirectoryIndex.FORBIDDEN_LOCAL_PREFIXES.any { isWithin(it, lowerArchive) } ||
          DirectoryIndex.hasRestrictedAndroidAppSegment(archivePath) ||
          lowerArchive == "/data" ||
          lowerArchive.startsWith("/data/")
      if (isStagedViewArchive || isPrivateArchive) {
        val archiveRoot = zipRoot(archivePath)
        val out = mutableListOf(name(archiveRoot) to archiveRoot)
        if (zipParts.second.isNotEmpty()) {
          var cur = archiveRoot
          zipParts.second
            .split('/')
            .filter { it.isNotEmpty() }
            .forEach { seg ->
              cur = "$cur/$seg"
              out += crumbLabel(seg) to cur
            }
        }
        return out
      }
    }
    val out = mutableListOf<Pair<String, String>>()
    var cur: String
    if (root != null) {
      out += (rootLabels[root] ?: name(root)) to root
      cur = root.trimEnd('/')
      n.removePrefix(cur)
        .split('/')
        .filter { it.isNotEmpty() }
        .forEach { seg ->
          cur = "$cur/$seg"
          out += crumbLabel(seg) to cur
        }
    } else {
      out += "/" to "/"
      cur = ""
      n.split('/')
        .filter { it.isNotEmpty() }
        .forEach { seg ->
          cur = "$cur/$seg"
          out += crumbLabel(seg) to cur
        }
    }
    return out
  }

  /**
   * Formats [p] as a human-friendly path using [rootLabels] and [breadcrumbs] (e.g. `Pixel
   * 8a/Documents` or `Internal storage/Download`) instead of raw `doc://...` or
   * `/storage/emulated/...` URIs.
   */
  fun friendlyPath(p: String, rootLabels: Map<String, String>, separator: String = "/"): String {
    val n = normalize(p)
    if (isVirtual(n)) return rootLabels[n] ?: name(n)
    val crumbs = breadcrumbs(n, rootLabels)
    val displayCrumbs =
      if ((isSaf(n) || isGdrive(n)) && crumbs.size >= 2 && crumbs[0].second == SMB_ROOT) {
        crumbs.drop(1)
      } else {
        crumbs
      }
    return displayCrumbs.joinToString(separator) { it.first }
  }

  private fun crumbLabel(seg: String) = if (seg.endsWith('!')) seg.dropLast(1) else seg
}

data class ServerInput(val host: String, val user: String?, val path: String)
