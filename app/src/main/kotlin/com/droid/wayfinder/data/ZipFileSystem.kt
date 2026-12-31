// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import org.apache.commons.compress.MemoryLimitException as CommonsMemoryLimitException
import org.apache.commons.compress.archivers.ar.ArArchiveEntry
import org.apache.commons.compress.archivers.ar.ArArchiveInputStream
import org.apache.commons.compress.archivers.cpio.CpioArchiveEntry
import org.apache.commons.compress.archivers.cpio.CpioArchiveInputStream
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream
import org.apache.commons.compress.compressors.z.ZCompressorInputStream
import org.tukaani.xz.MemoryLimitException
import org.tukaani.xz.XZInputStream

/**
 * Quick Look summary of an archive: the first entries (name, size, dir), the entry count, total
 * size and lock flag.
 */
data class ZipSummary(
  val entries: List<Triple<String, Long, Boolean>>,
  val total: Int,
  val bytes: Long,
  val encrypted: Boolean = false,
)

/**
 * Read-only view of a local archive (`.zip`, `.7z`, `.rar`, `.tar`, `.tar.gz`/`.tgz`,
 * `.tar.bz2`/`.tbz2`, `.tar.xz`/`.txz`, `.tar.lz4`, `.tar.Z`, `.cpio`, `.deb`/`.ar`, and
 * comic/developer archive aliases) as a folder tree. Paths look like `/dir/a.zip!/inner/file` or
 * `/dir/a.7z!/inner/file` (see [FsPath.zipSplit]).
 *
 * Entry names are sanitised with [FileInfo.safeZipEntryPath], so unsafe entries (`../x`), symlinks,
 * and device nodes are hidden; implicit parent folders are synthesised. Corrupt archives only ever
 * surface as [IOException]s; entry streams never inflate more than the entry's declared size or
 * exceed bomb limits.
 *
 * Passwords for `.zip`, `.7z`, and `.rar` archives are held only in zeroable `CharArray`s in memory
 * for the active session and requested lazily when reading, browsing (for header-encrypted
 * `.7z`/`.rar`), or extracting.
 */
class ZipFileSystem : FileSystem {
  private class Index(
    val stamp: Long,
    val dirs: Map<String, List<FileEntry>>,
    val all: Map<String, FileEntry>,
    /** Sanitised inner path → original entry name in the archive. */
    val names: Map<String, String>,
    /** Sanitised inner path → local header offset (ZIP) or entry ordinal (7z). */
    val offsets: Map<String, Long>,
    /** Sanitised inner paths of encrypted entries. */
    val encrypted: Set<String>,
    /** True when the archive's directory header itself required a session password to read. */
    val headerEncrypted: Boolean = false,
  )

  data class PasswordLookup(
    val password: String,
    /**
     * True when [password] came from the archive-wide cache rather than an explicit entry unlock.
     */
    val isArchiveFallback: Boolean,
  )

  private class CachedPassword(val stamp: Long, private val chars: CharArray) {
    private var wiped = false

    @Synchronized fun valueOrNull(): String? = if (wiped) null else String(chars)

    @Synchronized
    fun wipe() {
      wiped = true
      chars.fill('\u0000')
    }
  }

  private val cacheLock = Any()
  private val indexLocks = ConcurrentHashMap<String, Any>()
  private val cache = LinkedHashMap<String, Index>()
  private val passwords = ConcurrentHashMap<String, CachedPassword>()
  private val entryPasswords = ConcurrentHashMap<String, CachedPassword>()
  private val verifiedArchiveStamps = ConcurrentHashMap<String, Long>()

  private fun split(path: String): Pair<String, String> =
    FsPath.zipSplit(path) ?: throw IOException("Not an archive path")

  private fun archiveKey(archivePath: String): String =
    if (FsPath.isLocal(archivePath)) {
      val f = File(archivePath)
      val resolved =
        if (ArchiveFormats.containerKindOf(f.name) == ArchiveContainerKind.RAR && f.isFile) {
          Rar5Archive.resolveFirstVolumeFile(f)
        } else {
          f
        }
      runCatching { resolved.canonicalPath }.getOrDefault(FsPath.normalize(resolved.path))
    } else {
      FsPath.normalize(archivePath)
    }

  private fun entryKey(archivePath: String, innerPath: String): String =
    "${archiveKey(archivePath)}!$innerPath"

  private fun hasAnyEntryPassword(archKey: String): Boolean {
    val prefix = "$archKey!"
    for (k in entryPasswords.keys) {
      if (k.startsWith(prefix)) return true
    }
    return false
  }

  private fun stampOfFile(f: File): Long {
    if (!f.isFile) return -1L
    return if (ArchiveFormats.containerKindOf(f.name) == ArchiveContainerKind.RAR) {
      val first = Rar5Archive.resolveFirstVolumeFile(f)
      first.lastModified() * 31 + Rar5Archive.totalVolumeBytes(first)
    } else {
      f.lastModified() * 31 + f.length()
    }
  }

  private fun stampOf(archivePath: String, remoteStamp: Long? = null): Long =
    if (FsPath.isLocal(archivePath)) stampOfFile(File(archivePath)) else (remoteStamp ?: 0L)

  /**
   * Stores [password] in memory for [archivePath] (and optionally [innerPath] for multi-password
   * ZIPs), keyed to its current file stamp and held in a zeroable `CharArray`. Never persisted.
   */
  fun setPassword(
    archivePath: String,
    password: String,
    innerPath: String? = null,
    remoteStamp: Long? = null,
  ) {
    val stamp = stampOf(archivePath, remoteStamp)
    val archKey = archiveKey(archivePath)
    if (!innerPath.isNullOrEmpty()) {
      entryPasswords
        .put(entryKey(archivePath, innerPath), CachedPassword(stamp, password.toCharArray()))
        ?.wipe()
    }
    passwords.put(archKey, CachedPassword(stamp, password.toCharArray()))?.wipe()
  }

  /**
   * Looks up the in-memory session password for [archivePath] (or [innerPath]), reporting whether
   * it came from an archive-wide fallback after another entry was unlocked.
   */
  fun lookupPassword(
    archivePath: String,
    innerPath: String? = null,
    remoteStamp: Long? = null,
  ): PasswordLookup? {
    val curStamp = stampOf(archivePath, remoteStamp)
    if (!innerPath.isNullOrEmpty()) {
      val eKey = entryKey(archivePath, innerPath)
      repeat(2) {
        val entryCached = entryPasswords[eKey] ?: return@repeat
        if (entryCached.stamp != curStamp) {
          if (entryPasswords.remove(eKey, entryCached)) entryCached.wipe()
          return@repeat
        }
        entryCached.valueOrNull()?.let {
          return PasswordLookup(it, isArchiveFallback = false)
        }
      }
    }
    val key = archiveKey(archivePath)
    repeat(2) {
      val cached = passwords[key] ?: return null
      if (cached.stamp != curStamp) {
        if (passwords.remove(key, cached)) cached.wipe()
        return null
      }
      val value = cached.valueOrNull()
      if (value != null) {
        val fallback = !innerPath.isNullOrEmpty() && hasAnyEntryPassword(key)
        return PasswordLookup(value, isArchiveFallback = fallback)
      }
    }
    return null
  }

  /**
   * Returns the in-memory session password for [archivePath] (or [innerPath]), or null if unset or
   * stale.
   */
  fun passwordFor(
    archivePath: String,
    innerPath: String? = null,
    remoteStamp: Long? = null,
  ): String? = lookupPassword(archivePath, innerPath, remoteStamp)?.password

  private fun evictHeaderEncryptedIndexFor(archKey: String) {
    synchronized(cacheLock) {
      val iter = cache.entries.iterator()
      while (iter.hasNext()) {
        val e = iter.next()
        if (e.value.headerEncrypted && archiveKey(e.key) == archKey) {
          iter.remove()
        }
      }
    }
  }

  private fun evictAllHeaderEncryptedIndices() {
    synchronized(cacheLock) {
      val iter = cache.entries.iterator()
      while (iter.hasNext()) {
        if (iter.next().value.headerEncrypted) iter.remove()
      }
    }
  }

  /**
   * Records that the cached session password for [archivePath] was positively verified for its
   * current stamp.
   */
  fun markPasswordVerified(archivePath: String, remoteStamp: Long? = null) {
    val key = archiveKey(archivePath)
    verifiedArchiveStamps[key] = stampOf(archivePath, remoteStamp)
  }

  /**
   * Returns true if the current cached password for [archivePath] has already been
   * cryptographically verified.
   */
  fun isPasswordVerified(archivePath: String, remoteStamp: Long? = null): Boolean {
    val key = archiveKey(archivePath)
    val recorded = verifiedArchiveStamps[key] ?: return false
    return recorded == stampOf(archivePath, remoteStamp)
  }

  /**
   * Evicts and zeroes cached session password(s) for [archivePath] (or specifically [innerPath]).
   */
  fun clearPassword(archivePath: String, innerPath: String? = null) {
    val archKey = archiveKey(archivePath)
    verifiedArchiveStamps.remove(archKey)
    Rar5Archive.clearDerivedKeys(archivePath)
    if (!innerPath.isNullOrEmpty()) {
      entryPasswords.remove(entryKey(archivePath, innerPath))?.wipe()
      passwords.remove(archKey)?.wipe()
      evictHeaderEncryptedIndexFor(archKey)
      return
    }
    passwords.remove(archKey)?.wipe()
    val prefix = "$archKey!"
    val iter = entryPasswords.entries.iterator()
    while (iter.hasNext()) {
      val e = iter.next()
      if (e.key.startsWith(prefix)) {
        iter.remove()
        e.value.wipe()
      }
    }
    evictHeaderEncryptedIndexFor(archKey)
  }

  /** Evicts and zeroes all cached session passwords. */
  fun clearAllPasswords() {
    verifiedArchiveStamps.clear()
    Rar5Archive.clearDerivedKeys(null)
    val pIter = passwords.entries.iterator()
    while (pIter.hasNext()) {
      val e = pIter.next()
      pIter.remove()
      e.value.wipe()
    }
    val eIter = entryPasswords.entries.iterator()
    while (eIter.hasNext()) {
      val e = eIter.next()
      eIter.remove()
      e.value.wipe()
    }
    evictAllHeaderEncryptedIndices()
  }

  /**
   * Returns true if [path] (either an archive file `/dir/a.7z` or an inner archive file/folder
   * `/dir/a.zip!/sub`) has an encrypted header or contains at least one encrypted entry.
   */
  fun hasEncryptedEntry(path: String): Boolean {
    val archive = FsPath.zipSplit(path)?.first ?: path
    if (isHeaderLockedWithoutCachedIndex(archive)) return true
    return encryptedEntriesFor(path).isNotEmpty()
  }

  /**
   * Returns the first encrypted inner path under [path] that does not currently have a cached
   * password.
   */
  fun firstLockedInnerPath(path: String): String? {
    val archive = FsPath.zipSplit(path)?.first ?: path
    return encryptedEntriesFor(path).firstOrNull { inner ->
      passwordFor(archive, innerPath = inner) == null
    }
  }

  /**
   * Returns true if reading or extracting [path] requires a password that is not yet cached in
   * memory.
   */
  fun needsPassword(path: String): Boolean {
    val archive = FsPath.zipSplit(path)?.first ?: path
    if (isHeaderLockedWithoutCachedIndex(archive)) return true
    return firstLockedInnerPath(path) != null
  }

  private fun isHeaderLockedWithoutCachedIndex(archivePath: String): Boolean {
    val f = File(archivePath)
    if (!f.isFile) return false
    val kind = ArchiveFormats.containerKindOf(f.name) ?: return false
    if (kind != ArchiveContainerKind.SEVEN_Z && kind != ArchiveContainerKind.RAR) return false
    return try {
      index(archivePath)
      false
    } catch (_: ZipPasswordRequiredException) {
      true
    } catch (_: Exception) {
      false
    }
  }

  private fun encryptedEntriesFor(path: String): List<String> {
    val split = FsPath.zipSplit(path)
    val archive = split?.first ?: path
    val inner = split?.second ?: ""
    val f = File(archive)
    if (!f.isFile) return emptyList()
    val kind = ArchiveFormats.containerKindOf(f.name) ?: return emptyList()
    if (
      kind != ArchiveContainerKind.ZIP &&
        kind != ArchiveContainerKind.SEVEN_Z &&
        kind != ArchiveContainerKind.RAR
    ) {
      return emptyList()
    }
    val idx =
      try {
        index(archive)
      } catch (_: Exception) {
        return emptyList()
      }
    if (inner.isEmpty()) return idx.encrypted.toList()
    if (inner in idx.encrypted) return listOf(inner)
    val entry = idx.all[inner] ?: return emptyList()
    if (!entry.isDir) return emptyList()
    val prefix = "$inner/"
    return idx.encrypted.filter { it.startsWith(prefix) }
  }

  private fun index(archive: String): Index {
    val f = File(archive)
    if (!f.isFile) throw IOException("This archive no longer exists")
    val stamp = stampOfFile(f)
    synchronized(cacheLock) {
      cache[archive]
        ?.takeIf { it.stamp == stamp && (!it.headerEncrypted || passwordFor(archive) != null) }
        ?.let {
          return it
        }
    }
    val stripeLock = indexLocks.computeIfAbsent(archiveKey(archive)) { Any() }
    return synchronized(stripeLock) {
      synchronized(cacheLock) {
        cache[archive]
          ?.takeIf { it.stamp == stamp && (!it.headerEncrypted || passwordFor(archive) != null) }
          ?.let {
            return@synchronized it
          }
      }
      val kind = ArchiveFormats.containerKindOf(f.name) ?: ArchiveContainerKind.ZIP
      val idx =
        when (kind) {
          ArchiveContainerKind.TAR -> ZipCrypto.wrapZipIo { buildTar(f, stamp) }
          ArchiveContainerKind.SEVEN_Z -> buildSevenZ(f, archive, stamp)
          ArchiveContainerKind.RAR -> buildRar(f, archive, stamp)
          ArchiveContainerKind.CPIO -> ZipCrypto.wrapZipIo { buildCpio(f, stamp) }
          ArchiveContainerKind.AR -> ZipCrypto.wrapZipIo { buildAr(f, stamp) }
          ArchiveContainerKind.ZIP -> ZipCrypto.wrapZipIo { buildZip(f, stamp) }
        }
      synchronized(cacheLock) {
        cache[archive] = idx
        while (cache.size > 4) cache.remove(cache.keys.first())
      }
      idx
    }
  }

  private class TreeBuilder(private val root: String) {
    val dirs = HashMap<String, MutableList<FileEntry>>().apply { put("", mutableListOf()) }
    val all = HashMap<String, FileEntry>()
    val names = HashMap<String, String>()
    val offsets = HashMap<String, Long>()
    val encrypted = LinkedHashSet<String>()

    fun ensureDir(inner: String, time: Long) {
      // Iterative: entry names may be nested hundreds of levels deep.
      val missing = ArrayList<String>()
      var cur = inner
      while (cur.isNotEmpty() && cur !in all) {
        missing += cur
        cur = cur.substringBeforeLast('/', "")
      }
      for (d in missing.asReversed()) {
        val parent = d.substringBeforeLast('/', "")
        val e =
          FileEntry(
            FsPath.child(root, d),
            d.substringAfterLast('/'),
            true,
            modified = time.coerceAtLeast(0L),
          )
        all[d] = e
        dirs.getOrPut(parent) { mutableListOf() }.add(e)
        dirs.getOrPut(d) { mutableListOf() }
      }
    }

    fun addFile(
      inner: String,
      rawName: String,
      size: Long,
      modified: Long,
      isEncrypted: Boolean = false,
      offsetOrOrdinal: Long? = null,
    ) {
      if (inner in all) return
      val parent = inner.substringBeforeLast('/', "")
      ensureDir(parent, modified)
      // A file shadowing a synthesised folder path segment ("a" file + "a/b"): keep the folder.
      if (all[parent]?.isDir == false) return
      val e =
        FileEntry(
          path = FsPath.child(root, inner),
          name = inner.substringAfterLast('/'),
          isDir = false,
          size = size.coerceAtLeast(0L),
          modified = modified.coerceAtLeast(0L),
          isEncrypted = isEncrypted,
        )
      all[inner] = e
      names[inner] = rawName
      if (offsetOrOrdinal != null) offsets[inner] = offsetOrOrdinal
      if (isEncrypted) encrypted += inner
      dirs.getOrPut(parent) { mutableListOf() }.add(e)
    }

    fun toIndex(stamp: Long, headerEncrypted: Boolean = false): Index =
      Index(stamp, dirs, all, names, offsets, encrypted, headerEncrypted)
  }

  private fun buildZip(f: File, stamp: Long): Index {
    val tb = TreeBuilder(FsPath.zipRoot(f.path))
    ZipCrypto.openZipFile(f).use { z ->
      var count = 0
      val en = z.entries
      while (en.hasMoreElements()) {
        if (++count > MAX_ENTRIES)
          throw IOException("This archive has too many entries to browse ($count)")
        val ze = en.nextElement()
        if (!ZipCrypto.isSafeZipEntry(ze)) continue
        val decoded = ZipCrypto.decodeEntryName(ze)
        val inner = FileInfo.safeZipEntryPath(decoded) ?: continue
        if (ze.isDirectory) {
          tb.ensureDir(inner, ze.time)
          continue
        }
        val isEnc =
          ze.generalPurposeBit.usesEncryption() || ze.method == ZipCrypto.METHOD_WINZIP_AES
        tb.addFile(
          inner = inner,
          rawName = ze.name,
          size = ze.size,
          modified = ze.time,
          isEncrypted = isEnc,
          offsetOrOrdinal = ze.localHeaderOffset,
        )
      }
    }
    return tb.toIndex(stamp)
  }

  private fun buildSevenZ(f: File, archivePath: String, stamp: Long): Index {
    val tb = TreeBuilder(FsPath.zipRoot(f.path))
    val pw = passwordFor(archivePath)
    val probe = SevenZSupport.probeEncryption(f)
    val headerEnc = probe.headerEncrypted
    val sz =
      try {
        SevenZSupport.openSevenZ(f, archivePath, pw)
      } catch (e: ZipPasswordRequiredException) {
        if (e.wrongPassword) clearPassword(archivePath)
        throw e
      }
    sz.use { archive ->
      var count = 0
      var ordinal = 0L
      for (ze in archive.entries) {
        val curOrdinal = ordinal++
        if (++count > MAX_ENTRIES)
          throw IOException("This archive has too many entries to browse ($count)")
        if (!SevenZSupport.isSafeEntry(ze)) continue
        val rawName = ze.name ?: continue
        val inner = FileInfo.safeZipEntryPath(rawName) ?: continue
        val modTime = if (ze.hasLastModifiedDate) ze.lastModifiedDate?.time ?: 0L else 0L
        if (ze.isDirectory) {
          tb.ensureDir(inner, modTime)
        } else {
          val isEnc = headerEnc || (curOrdinal.toInt() in probe.encryptedOrdinals)
          tb.addFile(
            inner = inner,
            rawName = rawName,
            size = ze.size,
            modified = modTime,
            isEncrypted = isEnc,
            offsetOrOrdinal = curOrdinal,
          )
        }
      }
    }
    return tb.toIndex(stamp, headerEncrypted = headerEnc)
  }

  private fun buildRar(f: File, archivePath: String, stamp: Long): Index {
    val tb = TreeBuilder(FsPath.zipRoot(f.path))
    val pw = passwordFor(archivePath)
    val catalog =
      try {
        Rar5Archive.parseCatalog(f, archivePath, password = pw, deriveFileKeys = false)
      } catch (e: ZipPasswordRequiredException) {
        if (e.wrongPassword) clearPassword(archivePath)
        throw e
      }
    var count = 0
    for (entry in catalog.entries) {
      if (++count > MAX_ENTRIES)
        throw IOException("This archive has too many entries to browse ($count)")
      if (!entry.isSafe) continue
      val inner = entry.safePath ?: continue
      if (entry.isDir) {
        tb.ensureDir(inner, entry.modifiedMs)
      } else {
        tb.addFile(
          inner = inner,
          rawName = entry.rawName,
          size = entry.unpackedSize,
          modified = entry.modifiedMs,
          isEncrypted = entry.isEncrypted,
        )
      }
    }
    return tb.toIndex(stamp, headerEncrypted = catalog.headerEncrypted)
  }

  private fun buildTar(f: File, stamp: Long): Index {
    val tb = TreeBuilder(FsPath.zipRoot(f.path))
    var entryCount = 0
    openTar(f).use { tin ->
      var ze = tin.nextEntry
      while (ze != null) {
        if (++entryCount > MAX_ENTRIES)
          throw IOException("This archive has too many entries to browse ($entryCount)")
        if (isSafeTarEntry(ze)) {
          val inner = FileInfo.safeZipEntryPath(ze.name)
          if (inner != null) {
            val time = ze.modTime?.time ?: 0L
            if (ze.isDirectory) {
              tb.ensureDir(inner, time)
            } else {
              tb.addFile(inner, ze.name, ze.size, time)
            }
          }
        } else if (isSafeTarHardLink(ze)) {
          val inner = FileInfo.safeZipEntryPath(ze.name)
          val targetInner = FileInfo.safeZipEntryPath(ze.linkName)
          if (inner != null && targetInner != null) {
            val targetRaw = tb.names[targetInner]
            val targetEntry = tb.all[targetInner]
            if (targetRaw != null && targetEntry != null && !targetEntry.isDir) {
              val time = ze.modTime?.time ?: targetEntry.modified
              tb.addFile(inner, targetRaw, targetEntry.size, time)
            }
          }
        }
        ze = tin.nextEntry
      }
    }
    return tb.toIndex(stamp)
  }

  private fun buildCpio(f: File, stamp: Long): Index {
    val tb = TreeBuilder(FsPath.zipRoot(f.path))
    var entryCount = 0
    val groupData = HashMap<String, Pair<String, Long>>() // linkKey -> (rawName, size)
    val deferredLinks =
      LinkedHashMap<
        String,
        MutableList<Triple<String, String, Long>>,
      >() // linkKey -> [(inner, ownRawName, time)]
    openCpio(f).use { cin ->
      var ce = cin.nextEntry
      while (ce != null) {
        if (++entryCount > MAX_ENTRIES)
          throw IOException("This archive has too many entries to browse ($entryCount)")
        if (isSafeCpioEntry(ce)) {
          val inner = FileInfo.safeZipEntryPath(ce.name)
          if (inner != null) {
            val time = ce.lastModifiedDate?.time ?: 0L
            if (ce.isDirectory) {
              tb.ensureDir(inner, time)
            } else {
              val linkKey = cpioHardLinkKey(ce)
              if (linkKey != null && ce.size == 0L) {
                val data = groupData[linkKey]
                if (data != null) {
                  tb.addFile(inner, data.first, data.second, time)
                } else {
                  deferredLinks
                    .getOrPut(linkKey) { mutableListOf() }
                    .add(Triple(inner, ce.name, time))
                }
              } else {
                tb.addFile(inner, ce.name, ce.size, time)
                if (linkKey != null) {
                  groupData[linkKey] = ce.name to ce.size
                  deferredLinks.remove(linkKey)?.forEach { (defInner, _, defTime) ->
                    tb.addFile(defInner, ce.name, ce.size, defTime)
                  }
                }
              }
            }
          }
        }
        ce = cin.nextEntry
      }
    }
    // Any remaining deferred links belong to genuinely 0-byte linked files.
    for (group in deferredLinks.values) {
      for ((defInner, ownRaw, defTime) in group) {
        tb.addFile(defInner, ownRaw, 0L, defTime)
      }
    }
    return tb.toIndex(stamp)
  }

  private fun buildAr(f: File, stamp: Long): Index {
    val tb = TreeBuilder(FsPath.zipRoot(f.path))
    var entryCount = 0
    openAr(f).use { ain ->
      var ae = ain.nextEntry
      while (ae != null) {
        if (++entryCount > MAX_ENTRIES)
          throw IOException("This archive has too many entries to browse ($entryCount)")
        val inner = FileInfo.safeZipEntryPath(ae.name)
        if (inner != null) {
          val time = ae.lastModifiedDate?.time ?: 0L
          if (ae.isDirectory) {
            tb.ensureDir(inner, time)
          } else {
            tb.addFile(inner, ae.name, ae.length, time)
          }
        }
        ae = ain.nextEntry
      }
    }
    return tb.toIndex(stamp)
  }

  override fun list(path: String): List<FileEntry> {
    val (archive, inner) = split(path)
    return index(archive).dirs[inner]
      ?: throw IOException("This folder doesn't exist in the archive")
  }

  override fun stat(path: String): FileEntry? {
    val (archive, inner) = split(path)
    val f = File(archive)
    if (inner.isEmpty())
      return if (f.isFile)
        FileEntry(FsPath.zipRoot(archive), f.name, true, modified = f.lastModified())
      else null
    return runCatching { index(archive).all[inner] }.getOrNull()
  }

  override fun openInput(path: String): InputStream {
    val (archive, inner) = split(path)
    val f = File(archive)
    val idx = index(archive)
    val name =
      idx.names[inner] ?: throw IOException("${FsPath.name(path)} isn't a file in the archive")
    val kind = ArchiveFormats.containerKindOf(f.name) ?: ArchiveContainerKind.ZIP
    val entrySize = idx.all[inner]?.size ?: -1L
    val limit = if (entrySize >= 0L) minOf(entrySize, MAX_ENTRY_BYTES) else MAX_ENTRY_BYTES

    return when (kind) {
      ArchiveContainerKind.TAR -> openSequentialTarEntry(f, path, name, limit)
      ArchiveContainerKind.CPIO -> openSequentialCpioEntry(f, path, name, limit)
      ArchiveContainerKind.AR -> openSequentialArEntry(f, path, name, limit)
      ArchiveContainerKind.SEVEN_Z ->
        openSevenZEntry(f, archive, inner, path, name, idx.offsets[inner], limit)
      ArchiveContainerKind.RAR -> openRarEntry(f, archive, inner, path, limit)
      ArchiveContainerKind.ZIP -> openZipEntry(f, archive, inner, path, name, idx.offsets[inner])
    }
  }

  private fun openSequentialTarEntry(
    f: File,
    path: String,
    rawName: String,
    limit: Long,
  ): InputStream {
    val archiveSize = f.length()
    val tin = ZipCrypto.wrapZipIo { openTar(f) }
    try {
      var ze = tin.nextEntry
      while (ze != null) {
        if (ze.name == rawName && isSafeTarEntry(ze)) {
          val expected = ze.size.takeIf { it >= 0L } ?: -1L
          return wrapSequentialBoundedStream(
            tin,
            tin,
            limit,
            FsPath.name(path),
            archiveSize,
            expectedExactSize = expected,
          )
        }
        ze = tin.nextEntry
      }
      tin.close()
      throw IOException("${FsPath.name(path)} is missing from the archive")
    } catch (e: Exception) {
      runCatching { tin.close() }
      throw if (e is IOException) e
      else IOException("Can't read ${FsPath.name(path)}: ${e.message}", e)
    }
  }

  private fun openSequentialCpioEntry(
    f: File,
    path: String,
    rawName: String,
    limit: Long,
  ): InputStream {
    val archiveSize = f.length()
    val cin = ZipCrypto.wrapZipIo { openCpio(f) }
    try {
      var ce = cin.nextEntry
      while (ce != null) {
        if (ce.name == rawName && isSafeCpioEntry(ce)) {
          val expected = ce.size.takeIf { it >= 0L } ?: -1L
          return wrapSequentialBoundedStream(
            cin,
            cin,
            limit,
            FsPath.name(path),
            archiveSize,
            expectedExactSize = expected,
          )
        }
        ce = cin.nextEntry
      }
      cin.close()
      throw IOException("${FsPath.name(path)} is missing from the archive")
    } catch (e: Exception) {
      runCatching { cin.close() }
      throw if (e is IOException) e
      else IOException("Can't read ${FsPath.name(path)}: ${e.message}", e)
    }
  }

  private fun openSequentialArEntry(
    f: File,
    path: String,
    rawName: String,
    limit: Long,
  ): InputStream {
    val archiveSize = f.length()
    val ain = ZipCrypto.wrapZipIo { openAr(f) }
    try {
      var ae = ain.nextEntry
      while (ae != null) {
        if (ae.name == rawName) {
          val expected = ae.length.takeIf { it >= 0L } ?: -1L
          return wrapSequentialBoundedStream(
            ain,
            ain,
            limit,
            FsPath.name(path),
            archiveSize,
            expectedExactSize = expected,
          )
        }
        ae = ain.nextEntry
      }
      ain.close()
      throw IOException("${FsPath.name(path)} is missing from the archive")
    } catch (e: Exception) {
      runCatching { ain.close() }
      throw if (e is IOException) e
      else IOException("Can't read ${FsPath.name(path)}: ${e.message}", e)
    }
  }

  private fun wrapSequentialBoundedStream(
    entryStream: InputStream,
    ownerToClose: InputStream,
    limit: Long,
    displayName: String,
    archiveSize: Long,
    expectedExactSize: Long = -1L,
  ): InputStream {
    val lengthChecked =
      if (expectedExactSize >= 0L) {
        object : FilterInputStream(entryStream) {
          private var readTotal = 0L

          override fun read(): Int {
            val b = super.read()
            if (b >= 0) readTotal++
            else if (readTotal < expectedExactSize) {
              throw IOException("Truncated archive entry ($displayName)")
            }
            return b
          }

          override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) readTotal += n
            else if (n < 0 && readTotal < expectedExactSize) {
              throw IOException("Truncated archive entry ($displayName)")
            }
            return n
          }
        }
      } else {
        entryStream
      }
    val bounded =
      BoundedInputStream(
        input = lengthChecked,
        limit = limit,
        what = displayName,
        archiveSize = archiveSize,
        limits = STREAM_EXTRACT_LIMITS,
      )
    return object : FilterInputStream(bounded.buffered(64 * 1024)) {
      override fun read(): Int = ZipCrypto.wrapZipIo { super.read() }

      override fun read(b: ByteArray, off: Int, len: Int): Int = ZipCrypto.wrapZipIo {
        super.read(b, off, len)
      }

      override fun close() {
        try {
          super.close()
        } finally {
          ownerToClose.close()
        }
      }
    }
  }

  private fun openSevenZEntry(
    f: File,
    archive: String,
    inner: String,
    path: String,
    rawName: String,
    targetOrdinal: Long?,
    limit: Long,
  ): InputStream {
    val pwLookup = lookupPassword(archive, innerPath = inner)
    val isFallbackPw = pwLookup?.isArchiveFallback == true
    val probe = SevenZSupport.probeEncryption(f)
    val pwVerified =
      probe.headerEncrypted || (pwLookup?.password != null && isPasswordVerified(archive))
    val opened =
      try {
        SevenZSupport.openSevenZWithEstimate(f, archive, pwLookup?.password)
      } catch (e: ZipPasswordRequiredException) {
        if (e.wrongPassword) clearPassword(archive, inner)
        throw e.withArchiveFallback(isFallbackPw)
      }
    val sz = opened.file
    val entry: SevenZArchiveEntry =
      try {
        var matchByOrdinal: SevenZArchiveEntry? = null
        var matchByOrdinalIdx = -1
        var matchByName: SevenZArchiveEntry? = null
        var matchByNameIdx = -1
        val sizesByOrdinal = ArrayList<Long>()
        var ord = 0L
        for (cand in sz.entries) {
          val cur = ord++
          sizesByOrdinal += cand.size.coerceAtLeast(0L)
          if (!SevenZSupport.isSafeEntry(cand) || cand.isDirectory) continue
          if (targetOrdinal != null && cur == targetOrdinal) {
            matchByOrdinal = cand
            matchByOrdinalIdx = cur.toInt()
            break
          }
          if (matchByName == null && cand.name == rawName) {
            matchByName = cand
            matchByNameIdx = cur.toInt()
          }
        }
        val resolved =
          matchByOrdinal
            ?: matchByName
            ?: throw IOException("${FsPath.name(path)} is missing from the archive")
        val resolvedIdx = if (matchByOrdinal != null) matchByOrdinalIdx else matchByNameIdx
        val folderByOrd = opened.folderByOrdinal
        val targetFolder = if (resolvedIdx in folderByOrd.indices) folderByOrd[resolvedIdx] else -1
        if (targetFolder >= 0) {
          var solidSkipBytes = 0L
          for (i in 0 until resolvedIdx) {
            if (folderByOrd[i] == targetFolder) {
              val prevSize = sizesByOrdinal[i]
              if (prevSize > SevenZSupport.MAX_SOLID_SKIP_BYTES - solidSkipBytes) {
                throw IOException(
                  "Solid 7z block exceeds ${SevenZSupport.MAX_SOLID_SKIP_BYTES shr 20} MB random-access preview limit — extract the archive first",
                )
              }
              solidSkipBytes += prevSize
            }
          }
        }
        resolved
      } catch (t: Throwable) {
        runCatching { sz.close() }
        throw t
      }

    val raw =
      try {
        SevenZSupport.openEntryInputStream(
          sz = sz,
          entry = entry,
          archivePath = archive,
          passwordSupplied = pwLookup?.password != null,
          targetInnerPath = inner,
          passwordVerified = pwVerified,
          estimatedDictBytes = opened.maxEstimatedDictBytes,
        )
      } catch (e: ZipPasswordRequiredException) {
        runCatching { sz.close() }
        if (e.wrongPassword) clearPassword(archive, inner)
        throw e.withArchiveFallback(isFallbackPw)
      } catch (t: Throwable) {
        runCatching { sz.close() }
        if (t is Error) throw t
        throw if (t is IOException) t
        else IOException("Can't read ${FsPath.name(path)}: ${t.message}", t)
      }

    val bounded =
      BoundedInputStream(
        input = raw,
        limit = limit,
        what = FsPath.name(path),
        archiveSize = f.length(),
        limits = STREAM_EXTRACT_LIMITS,
      )
    return wrapPasswordAwareStream(bounded, archive, inner, path, isFallbackPw) { sz.close() }
  }

  private fun openRarEntry(
    f: File,
    archive: String,
    inner: String,
    path: String,
    limit: Long,
  ): InputStream {
    val pwLookup = lookupPassword(archive, innerPath = inner)
    val isFallbackPw = pwLookup?.isArchiveFallback == true
    val raw =
      try {
        Rar5Archive.openSingleEntry(f, archive, inner, pwLookup?.password)
      } catch (e: ZipPasswordRequiredException) {
        if (e.wrongPassword) clearPassword(archive, inner)
        throw e.withArchiveFallback(isFallbackPw)
      } catch (e: Exception) {
        throw if (e is IOException) e
        else IOException("Can't read ${FsPath.name(path)}: ${e.message}", e)
      }
    val bounded =
      BoundedInputStream(
        input = raw,
        limit = limit,
        what = FsPath.name(path),
        archiveSize = Rar5Archive.totalVolumeBytes(f),
        limits = STREAM_EXTRACT_LIMITS,
      )
    return wrapPasswordAwareStream(bounded, archive, inner, path, isFallbackPw) {}
  }

  private fun openZipEntry(
    f: File,
    archive: String,
    inner: String,
    path: String,
    rawName: String,
    targetOffset: Long?,
  ): InputStream {
    val archiveSize = f.length()
    val z = ZipCrypto.openZipFile(f)
    val entry: ZipArchiveEntry =
      try {
        findEntry(z, rawName, targetOffset)
          ?: throw IOException("${FsPath.name(path)} is missing from the archive")
      } catch (t: Throwable) {
        runCatching { z.close() }
        throw t
      }
    // Never inflate more than min(declared size, 4 GiB) or exceed bomb compression ratios.
    val limit = if (entry.size >= 0L) minOf(entry.size, MAX_ENTRY_BYTES) else MAX_ENTRY_BYTES
    val pwLookup = lookupPassword(archive, innerPath = inner)
    val isFallbackPw = pwLookup?.isArchiveFallback == true
    val raw =
      try {
        ZipCrypto.openEntryInputStream(
          z,
          f,
          entry,
          archive,
          pwLookup?.password,
          verifyCrc = true,
          targetInnerPath = inner,
        )
      } catch (e: ZipPasswordRequiredException) {
        runCatching { z.close() }
        if (e.wrongPassword) clearPassword(archive, inner)
        throw e.withArchiveFallback(isFallbackPw)
      } catch (e: Exception) {
        runCatching { z.close() }
        throw if (e is IOException) e
        else IOException("Can't read ${FsPath.name(path)}: ${e.message}", e)
      }
    val bounded =
      BoundedInputStream(
        input = raw,
        limit = limit,
        what = FsPath.name(path),
        archiveSize = archiveSize,
        limits = STREAM_EXTRACT_LIMITS,
      )
    return wrapPasswordAwareStream(bounded, archive, inner, path, isFallbackPw) { z.close() }
  }

  private fun wrapPasswordAwareStream(
    bounded: InputStream,
    archive: String,
    inner: String,
    path: String,
    isFallbackPw: Boolean,
    onFinallyClose: () -> Unit,
  ): InputStream =
    object : FilterInputStream(bounded.buffered(64 * 1024)) {
      override fun read(): Int =
        try {
          super.read()
        } catch (e: ZipPasswordRequiredException) {
          if (e.wrongPassword) clearPassword(archive, e.targetInnerPath ?: inner)
          throw e.withArchiveFallback(isFallbackPw)
        } catch (e: IOException) {
          throw e
        } catch (e: Exception) {
          throw IOException("Can't read ${FsPath.name(path)}: ${e.message}", e)
        }

      override fun read(b: ByteArray, off: Int, len: Int): Int =
        try {
          super.read(b, off, len)
        } catch (e: ZipPasswordRequiredException) {
          if (e.wrongPassword) clearPassword(archive, e.targetInnerPath ?: inner)
          throw e.withArchiveFallback(isFallbackPw)
        } catch (e: IOException) {
          throw e
        } catch (e: Exception) {
          throw IOException("Can't read ${FsPath.name(path)}: ${e.message}", e)
        }

      override fun close() {
        try {
          super.close()
        } finally {
          onFinallyClose()
        }
      }
    }

  private fun findEntry(
    z: org.apache.commons.compress.archivers.zip.ZipFile,
    rawName: String,
    targetOffset: Long?,
  ): ZipArchiveEntry? {
    if (targetOffset != null && targetOffset >= 0) {
      val byName = z.getEntries(rawName)
      for (cand in byName) {
        if (cand.localHeaderOffset == targetOffset) return cand
      }
      val all = z.entries
      while (all.hasMoreElements()) {
        val cand = all.nextElement()
        if (cand.localHeaderOffset == targetOffset) return cand
      }
    }
    return z.getEntry(rawName)
  }

  private fun readOnly(): Nothing = throw IOException("Archives are read-only — extract it first")

  override fun mkdir(path: String) = readOnly()

  override fun createFile(path: String) = readOnly()

  override fun delete(path: String) = readOnly()

  override fun rename(path: String, newName: String): String = readOnly()

  override fun openOutput(path: String): OutputStream = readOnly()

  companion object {
    /** Archives with more entries than this are not indexed (memory). */
    const val MAX_ENTRIES = 500_000
    private const val MAX_ENTRY_BYTES = 4L shl 30
    private val STREAM_EXTRACT_LIMITS =
      ExtractLimits(
        maxTotalBytes = MAX_ENTRY_BYTES,
        maxRatio = 200,
        ratioFloorBytes = 32L shl 20,
      )

    fun isSafeTarEntry(ze: TarArchiveEntry): Boolean =
      !ze.isSymbolicLink &&
        !ze.isLink &&
        !ze.isCharacterDevice &&
        !ze.isBlockDevice &&
        !ze.isFIFO &&
        (ze.isDirectory || ze.isFile)

    fun isSafeTarHardLink(ze: TarArchiveEntry): Boolean =
      ze.isLink && !ze.isSymbolicLink && !ze.isCharacterDevice && !ze.isBlockDevice && !ze.isFIFO

    fun isSafeCpioEntry(ce: CpioArchiveEntry): Boolean =
      !ce.isSymbolicLink &&
        !ce.isBlockDevice &&
        !ce.isCharacterDevice &&
        !ce.isPipe &&
        !ce.isSocket &&
        !ce.isNetwork &&
        (ce.isDirectory || ce.isRegularFile)

    /**
     * Returns a stable `(device, inode)` grouping key for CPIO entries with `numberOfLinks > 1`,
     * handling both SVR4 `newc`/`crc` (`deviceMaj`/`deviceMin`) and legacy `odc`/`bin` (`device`)
     * headers without triggering Commons Compress's format assertion.
     */
    fun cpioHardLinkKey(ce: CpioArchiveEntry): String? {
      if (ce.numberOfLinks <= 1L) return null
      val fmt = ce.format.toInt()
      val devKey =
        if (
          (fmt and
            org.apache.commons.compress.archivers.cpio.CpioConstants.FORMAT_NEW_MASK.toInt()) != 0
        ) {
          "new:${ce.deviceMaj}:${ce.deviceMin}"
        } else {
          "old:${ce.device}"
        }
      return "$devKey:${ce.inode}"
    }

    /**
     * Returns true when random-access thumbnail generation for entries inside [archivePath] would
     * incur O(n²) sequential re-decompression on large compressed tarballs, CPIO, or solid
     * archives.
     */
    fun isExpensiveThumbnailArchive(archivePath: String): Boolean {
      val f = File(archivePath)
      if (!f.isFile) return false
      val size = f.length()
      val kind = ArchiveFormats.containerKindOf(f.name) ?: return false
      return when (kind) {
        ArchiveContainerKind.TAR -> {
          val comp = ArchiveFormats.tarCompressionOf(f.name)
          if (comp != null && comp != TarCompression.NONE) size > 16L shl 20 else size > 64L shl 20
        }
        ArchiveContainerKind.CPIO,
        ArchiveContainerKind.AR -> size > 32L shl 20
        ArchiveContainerKind.SEVEN_Z,
        ArchiveContainerKind.RAR -> size > 32L shl 20
        ArchiveContainerKind.ZIP -> false
      }
    }

    fun isTar(f: File): Boolean = ArchiveFormats.tarCompressionOf(f.name) != null

    fun isGz(f: File): Boolean = ArchiveFormats.tarCompressionOf(f.name) == TarCompression.GZIP

    private fun wrapBudgetedDecompressorStream(
      stream: InputStream,
      lease: ArchiveMemoryBudget.Lease,
      memKb: Int,
      label: String,
    ): InputStream =
      object : FilterInputStream(stream) {
        private fun translateReadError(t: Throwable): Nothing {
          when (t) {
            is MemoryLimitException,
            is CommonsMemoryLimitException ->
              throw ArchiveErrorException(
                kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
                message = "$label dictionary exceeds ${memKb / 1024} MB safety limit",
                detail = "${memKb / 1024}",
                cause = t,
              )
            is OutOfMemoryError ->
              throw ArchiveErrorException(
                kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
                message = "Not enough memory to open this archive",
                cause = t,
              )
            else -> throw t
          }
        }

        override fun read(): Int =
          try {
            super.read()
          } catch (t: Throwable) {
            translateReadError(t)
          }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
          try {
            super.read(b, off, len)
          } catch (t: Throwable) {
            translateReadError(t)
          }

        override fun close() {
          try {
            super.close()
          } finally {
            lease.close()
          }
        }
      }

    /**
     * Wraps [rawInput] in the outer decompressor matching [archiveName]'s tarball compression,
     * closing [rawInput] on failure.
     */
    fun wrapTarDecompressor(rawInput: InputStream, archiveName: String): InputStream {
      val buffered = rawInput.buffered(64 * 1024)
      val memKb = ArchiveMemoryBudget.maxPerDecoderKb()
      var lease: ArchiveMemoryBudget.Lease? = null
      var transferredLease = false
      return try {
        when (ArchiveFormats.tarCompressionOf(archiveName)) {
          TarCompression.GZIP -> GzipCompressorInputStream(buffered, true)
          TarCompression.BZIP2 -> BZip2CompressorInputStream(buffered, true)
          TarCompression.XZ -> {
            val l = ArchiveMemoryBudget.acquire(8L shl 20).also { lease = it }
            val xz = XZInputStream(buffered, memKb)
            transferredLease = true
            wrapBudgetedDecompressorStream(xz, l, memKb, "XZ")
          }
          TarCompression.LZ4 -> FramedLZ4CompressorInputStream(buffered, true)
          TarCompression.UNIX_Z -> {
            val l = ArchiveMemoryBudget.acquire(1L shl 20).also { lease = it }
            val z = ZCompressorInputStream(buffered, memKb)
            transferredLease = true
            wrapBudgetedDecompressorStream(z, l, memKb, "Unix compress")
          }
          TarCompression.NONE,
          null -> buffered
        }
      } catch (e: MemoryLimitException) {
        runCatching { buffered.close() }
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
          message = "XZ dictionary exceeds ${memKb / 1024} MB safety limit",
          detail = "${memKb / 1024}",
          cause = e,
        )
      } catch (e: CommonsMemoryLimitException) {
        runCatching { buffered.close() }
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
          message = "Archive dictionary exceeds ${memKb / 1024} MB safety limit",
          detail = "${memKb / 1024}",
          cause = e,
        )
      } catch (e: OutOfMemoryError) {
        runCatching { buffered.close() }
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
          message = "Not enough memory to open this archive",
          cause = e,
        )
      } catch (t: Throwable) {
        runCatching { buffered.close() }
        throw t
      } finally {
        if (!transferredLease) lease?.close()
      }
    }

    /**
     * Wraps [rawInput] in a standalone single-file stream decompressor (`.gz`, `.bz2`, `.xz`,
     * `.lz4`), closing on failure.
     */
    fun openSingleCompressedStream(
      rawInput: InputStream,
      kind: SingleStreamKind,
      archiveName: String = "Compressed file",
      archiveSize: Long = 0L,
      limits: ExtractLimits? = null,
    ): InputStream {
      val buffered = rawInput.buffered(64 * 1024)
      val memKb = ArchiveMemoryBudget.maxPerDecoderKb()
      var decomp: InputStream? = null
      var lease: ArchiveMemoryBudget.Lease? = null
      var transferredLease = false
      return try {
        decomp =
          when (kind) {
            SingleStreamKind.GZIP -> GzipCompressorInputStream(buffered, true)
            SingleStreamKind.BZIP2 -> BZip2CompressorInputStream(buffered, true)
            SingleStreamKind.XZ -> {
              val l = ArchiveMemoryBudget.acquire(8L shl 20).also { lease = it }
              val xz = XZInputStream(buffered, memKb)
              transferredLease = true
              wrapBudgetedDecompressorStream(xz, l, memKb, "XZ")
            }
            SingleStreamKind.LZ4 -> FramedLZ4CompressorInputStream(buffered, true)
          }
        if (limits != null) {
          BoundedInputStream(
            input = decomp,
            limit = limits.maxTotalBytes,
            what = archiveName,
            archiveSize = archiveSize,
            limits = limits,
          )
        } else {
          decomp
        }
      } catch (e: MemoryLimitException) {
        runCatching { decomp?.close() }
        runCatching { buffered.close() }
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
          message = "XZ dictionary exceeds ${memKb / 1024} MB safety limit",
          detail = "${memKb / 1024}",
          cause = e,
        )
      } catch (e: CommonsMemoryLimitException) {
        runCatching { decomp?.close() }
        runCatching { buffered.close() }
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
          message = "Compressed stream dictionary exceeds ${memKb / 1024} MB safety limit",
          detail = "${memKb / 1024}",
          cause = e,
        )
      } catch (e: OutOfMemoryError) {
        runCatching { decomp?.close() }
        runCatching { buffered.close() }
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
          message = "Not enough memory to open this compressed file",
          cause = e,
        )
      } catch (t: Throwable) {
        runCatching { decomp?.close() }
        runCatching { buffered.close() }
        throw t
      } finally {
        if (!transferredLease) lease?.close()
      }
    }

    fun openTarStream(
      rawInput: InputStream,
      archiveName: String,
      archiveSize: Long = 0L,
      limits: ExtractLimits = STREAM_EXTRACT_LIMITS,
    ): TarArchiveInputStream {
      val comp = ArchiveFormats.tarCompressionOf(archiveName)
      val decomp = wrapTarDecompressor(rawInput, archiveName)
      var tarSource: InputStream = decomp
      return try {
        if (comp != null && comp != TarCompression.NONE) {
          tarSource =
            BoundedInputStream(
              input = decomp,
              limit = limits.maxTotalBytes,
              what = archiveName,
              archiveSize = archiveSize,
              limits = limits,
            )
        }
        TarArchiveInputStream(tarSource, "UTF-8")
      } catch (t: Throwable) {
        runCatching { tarSource.close() }
        if (tarSource !== decomp) runCatching { decomp.close() }
        throw t
      }
    }

    fun openTar(f: File): TarArchiveInputStream {
      val raw = FileInputStream(f)
      return try {
        openTarStream(raw, f.name, archiveSize = f.length(), limits = STREAM_EXTRACT_LIMITS)
      } catch (t: Throwable) {
        runCatching { raw.close() }
        throw t
      }
    }

    fun openCpio(f: File): CpioArchiveInputStream {
      val raw = FileInputStream(f).buffered(64 * 1024)
      return try {
        CpioArchiveInputStream(raw, "UTF-8")
      } catch (t: Throwable) {
        runCatching { raw.close() }
        throw t
      }
    }

    fun openAr(f: File): ArArchiveInputStream {
      val raw = FileInputStream(f).buffered(64 * 1024)
      return try {
        ArArchiveInputStream(raw)
      } catch (t: Throwable) {
        runCatching { raw.close() }
        throw t
      }
    }

    /**
     * Entry count, the first [maxListed] entries (name, size, dir), the saturating total size, and
     * encryption flag of [f]. Throws only [IOException] for unreadable archives.
     */
    fun summary(f: File, maxListed: Int = 3000, password: String? = null): ZipSummary {
      return when (ArchiveFormats.containerKindOf(f.name)) {
        ArchiveContainerKind.TAR ->
          ZipCrypto.wrapZipIo {
            val listed = ArrayList<Triple<String, Long, Boolean>>()
            var count = 0
            var bytes = 0L
            openTar(f).use { tin ->
              var ze = tin.nextEntry
              while (ze != null) {
                if (++count > MAX_ENTRIES)
                  throw IOException("This archive has too many entries to browse ($count)")
                if (isSafeTarEntry(ze)) {
                  val s = ze.size.coerceAtLeast(0L)
                  bytes = if (Long.MAX_VALUE - bytes < s) Long.MAX_VALUE else bytes + s
                  if (listed.size < maxListed) listed += Triple(ze.name, ze.size, ze.isDirectory)
                }
                ze = tin.nextEntry
              }
            }
            ZipSummary(listed, count, bytes, encrypted = false)
          }
        ArchiveContainerKind.SEVEN_Z ->
          SevenZSupport.summary(f, password = password, maxListed = maxListed)
        ArchiveContainerKind.RAR ->
          Rar5Archive.summary(f, password = password, maxListed = maxListed)
        ArchiveContainerKind.CPIO ->
          ZipCrypto.wrapZipIo {
            val listed = ArrayList<Triple<String, Long, Boolean>>()
            var scanned = 0
            var safeCount = 0
            var bytes = 0L
            openCpio(f).use { cin ->
              var ce = cin.nextEntry
              while (ce != null) {
                if (++scanned > MAX_ENTRIES)
                  throw IOException("This archive has too many entries to browse ($scanned)")
                if (isSafeCpioEntry(ce) && FileInfo.safeZipEntryPath(ce.name) != null) {
                  safeCount++
                  val s = ce.size.coerceAtLeast(0L)
                  bytes = if (Long.MAX_VALUE - bytes < s) Long.MAX_VALUE else bytes + s
                  if (listed.size < maxListed) listed += Triple(ce.name, s, ce.isDirectory)
                }
                ce = cin.nextEntry
              }
            }
            ZipSummary(listed, safeCount, bytes, encrypted = false)
          }
        ArchiveContainerKind.AR ->
          ZipCrypto.wrapZipIo {
            val listed = ArrayList<Triple<String, Long, Boolean>>()
            var scanned = 0
            var safeCount = 0
            var bytes = 0L
            openAr(f).use { ain ->
              var ae: ArArchiveEntry? = ain.nextEntry
              while (ae != null) {
                if (++scanned > MAX_ENTRIES)
                  throw IOException("This archive has too many entries to browse ($scanned)")
                if (FileInfo.safeZipEntryPath(ae.name) != null) {
                  safeCount++
                  val s = ae.length.coerceAtLeast(0L)
                  bytes = if (Long.MAX_VALUE - bytes < s) Long.MAX_VALUE else bytes + s
                  if (listed.size < maxListed) listed += Triple(ae.name, s, ae.isDirectory)
                }
                ae = ain.nextEntry
              }
            }
            ZipSummary(listed, safeCount, bytes, encrypted = false)
          }
        ArchiveContainerKind.ZIP,
        null ->
          ZipCrypto.wrapZipIo {
            val listed = ArrayList<Triple<String, Long, Boolean>>()
            var scanned = 0
            var safeCount = 0
            var bytes = 0L
            var encrypted = false
            ZipCrypto.openZipFile(f).use { z ->
              val en = z.entries
              while (en.hasMoreElements()) {
                if (++scanned > MAX_ENTRIES)
                  throw IOException("This archive has too many entries to browse ($scanned)")
                val e = en.nextElement()
                if (!ZipCrypto.isSafeZipEntry(e)) continue
                safeCount++
                if (
                  !e.isDirectory &&
                    (e.generalPurposeBit.usesEncryption() ||
                      e.method == ZipCrypto.METHOD_WINZIP_AES)
                )
                  encrypted = true
                val s = e.size.coerceAtLeast(0L)
                bytes = if (Long.MAX_VALUE - bytes < s) Long.MAX_VALUE else bytes + s
                if (listed.size < maxListed)
                  listed += Triple(ZipCrypto.decodeEntryName(e), e.size, e.isDirectory)
              }
            }
            ZipSummary(listed, safeCount, bytes, encrypted = encrypted)
          }
      }
    }
  }
}
