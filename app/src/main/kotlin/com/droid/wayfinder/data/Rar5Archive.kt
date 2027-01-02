// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0
//
// Clean-room Kotlin RAR 5.0 container, multi-volume resolver, and AES-256-CBC / PBKDF2-HMAC-SHA256
// reader referencing the public RAR 5.0 technical note and BSD-2-Clause nwaples/rardecode &
// libarchive.

package com.droid.wayfinder.data

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.Locale
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin RAR 5.0 (`.rar`, `.cbr`, and multi-volume `.partN.rar` / `.r00` sets) container
 * parser, password verifier, random-access entry reader, and streaming extractor.
 */
object Rar5Archive {
  private val RAR5_MAGIC = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00)
  private val RAR4_MAGIC = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)
  private val RAR14_MAGIC = byteArrayOf(0x52, 0x45, 0x7E, 0x5E)

  private const val MAX_SFX_PREFIX_BYTES = 1 shl 20 // 1 MiB bounded SFX scan
  private const val MAX_HEADER_BYTES = 2 shl 20 // RAR5 spec max header size = 2 MiB
  private const val MAX_VOLUMES = 4096
  private const val MAX_SOLID_SKIP_BYTES = 256L shl 20
  private const val MAX_VERIFY_DECRYPT_BYTES = 4L shl 20
  private const val MAX_REDIRECT_HOPS = 4

  /**
   * Hard ceiling on RAR5 decompression window size (128 MiB; dynamically lowered on small heaps).
   */
  const val MAX_DICTIONARY_BYTES: Long = 128L shl 20

  /**
   * Hard ceiling on RAR5 PBKDF2-HMAC-SHA256 exponent (`2^20` = 1,048,576 iterations, 32× WinRAR
   * default `15`).
   */
  const val MAX_KDF_LG2_COUNT: Int = 20

  /** Hard cap on distinct PBKDF2 derivations per archive parse to block multi-salt KDF CPU DoS. */
  const val MAX_KDF_DERIVATIONS_PER_PARSE: Int = 8

  /**
   * Hard cap on cumulative PBKDF2 iterations across distinct salts in a single parse (`2^21` =
   * 2,097,152).
   */
  const val MAX_CUMULATIVE_KDF_ITERATIONS: Long = 1L shl 21

  // Block header types
  private const val BLOCK_ARC = 1
  private const val BLOCK_FILE = 2
  private const val BLOCK_SERVICE = 3
  private const val BLOCK_ENCRYPT = 4
  private const val BLOCK_END = 5

  // Common block flags
  private const val HFL_EXTRA = 0x0001L
  private const val HFL_DATA = 0x0002L
  private const val HFL_SKIP_IF_UNKNOWN = 0x0004L
  private const val HFL_SPLIT_BEFORE = 0x0008L
  private const val HFL_SPLIT_AFTER = 0x0010L

  // Archive block flags
  private const val ARC_MULTIVOL = 0x0001L
  private const val ARC_VOLNUM = 0x0002L
  private const val ARC_SOLID = 0x0004L

  // End block flags
  private const val END_NOT_LAST = 0x0001L

  // File flags
  private const val FFL_DIR = 0x0001L
  private const val FFL_UNIX_MTIME = 0x0002L
  private const val FFL_CRC32 = 0x0004L
  private const val FFL_UNP_UNKNOWN = 0x0008L

  // Extra record types inside BLOCK_FILE
  private const val EXTRA_CRYPT = 1L
  private const val EXTRA_HASH = 2L
  private const val EXTRA_TIME = 3L
  private const val EXTRA_VERSION = 4L
  private const val EXTRA_REDIRECT = 5L

  // Redirection subtypes (`EXTRA_REDIRECT`)
  private const val FSREDIR_UNIXSYMLINK = 1
  private const val FSREDIR_WINSYMLINK = 2
  private const val FSREDIR_JUNCTION = 3
  private const val FSREDIR_HARDLINK = 4
  private const val FSREDIR_FILECOPY = 5

  // Hash subtypes (`EXTRA_HASH`)
  private const val HASH_BLAKE2SP = 0L

  // Encryption flags
  private const val ENC_CHECK_PRESENT = 0x0001L
  private const val FCRYPT_CHECK_PRESENT = 0x0001L
  private const val FCRYPT_USE_MAC = 0x0002L

  // Time extra record flags
  private const val FTIME_UNIX = 0x01L
  private const val FTIME_MTIME = 0x02L
  private const val FTIME_CTIME = 0x04L
  private const val FTIME_ATIME = 0x08L
  private const val FTIME_UNIX_NS = 0x10L

  private const val CATALOG_CACHE_MAX = 6
  private const val SESSION_KEY_CACHE_MAX = 16

  internal class DataSegment(
    val volumeFile: File,
    val dataOffset: Long,
    val packedSize: Long,
    val aesKey: ByteArray?,
    val aesIv: ByteArray?,
  ) {
    fun wipeSecrets() {
      aesKey?.fill(0)
      aesIv?.fill(0)
    }
  }

  internal class EntryEncryptionSpec(
    val kdfLg2Count: Int,
    val salt: ByteArray,
    val iv: ByteArray,
    val pwCheck: ByteArray?,
    val useMac: Boolean,
  )

  internal class LogicalEntry(
    val rawName: String,
    val safePath: String?,
    val isSafe: Boolean,
    val isSkippedLink: Boolean,
    val hasTraversal: Boolean,
    val isDir: Boolean,
    val unpackedSize: Long,
    val unknownUnpackedSize: Boolean,
    val modifiedMs: Long,
    val isEncrypted: Boolean,
    val passwordAuthenticated: Boolean,
    val isSolid: Boolean,
    val archiveIsSolid: Boolean,
    val method: Int,
    val windowSize: Long,
    val decoderVersion: Int,
    val expectedCrc32Le: ByteArray?,
    val expectedBlake2sp: ByteArray?,
    val unsupportedHashType: Long?,
    val hashKey: ByteArray?,
    val encSpecFirst: EntryEncryptionSpec?,
    val encSpecLast: EntryEncryptionSpec?,
    /**
     * When non-null, this entry is an in-archive `FSREDIR_FILECOPY` / `FSREDIR_HARDLINK`
     * referencing [redirectCopyTarget].
     */
    val redirectCopyTarget: String?,
    val segments: List<DataSegment>,
    val isRar4: Boolean = false,
  ) {
    val totalPackedSize: Long
      get() = segments.sumOf { it.packedSize }

    fun wipeSecrets() {
      hashKey?.fill(0)
      segments.forEach { it.wipeSecrets() }
    }
  }

  internal class ParsedCatalog(
    val entries: List<LogicalEntry>,
    val headerEncrypted: Boolean,
    val archiveSolid: Boolean,
    val multiVolume: Boolean,
    val isRar4: Boolean = false,
  ) {
    fun wipeSecrets() {
      entries.forEach { it.wipeSecrets() }
    }
  }

  internal class DerivedKeys(
    val aesKey: ByteArray,
    val hashKey: ByteArray,
    val pwCheck: ByteArray,
  ) {
    fun copy(): DerivedKeys = DerivedKeys(aesKey.copyOf(), hashKey.copyOf(), pwCheck.copyOf())

    fun wipe() {
      aesKey.fill(0)
      hashKey.fill(0)
      pwCheck.fill(0)
    }
  }

  private data class CatalogCacheKey(val firstVolPath: String, val length: Long, val modified: Long)

  private val keylessCatalogCache =
    object : LinkedHashMap<CatalogCacheKey, ParsedCatalog>(CATALOG_CACHE_MAX + 1, 0.75f, true) {
      override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<CatalogCacheKey, ParsedCatalog>?,
      ): Boolean = size > CATALOG_CACHE_MAX
    }

  private data class SessionKeyId(
    val archiveKey: String,
    val lg2Count: Int,
    val saltHex: String,
    val passwordHashHex: String,
  )

  private val sessionKeyCache =
    object : LinkedHashMap<SessionKeyId, DerivedKeys>(SESSION_KEY_CACHE_MAX + 1, 0.75f, true) {
      override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<SessionKeyId, DerivedKeys>?,
      ): Boolean {
        if (size > SESSION_KEY_CACHE_MAX) {
          eldest?.value?.wipe()
          return true
        }
        return false
      }
    }

  internal fun canonicalArchiveKey(archivePath: String, resolvedFirstVolume: File? = null): String {
    if (!FsPath.isLocal(archivePath)) return FsPath.normalize(archivePath)
    val target =
      resolvedFirstVolume
        ?: run {
          val f = File(archivePath)
          if (FileInfo.isRegularFileNoFollow(f.path) || f.isFile) resolveFirstVolumeFile(f) else f
        }
    return runCatching { target.canonicalPath }.getOrDefault(FsPath.normalize(target.path))
  }

  /** Wipes cached derived RAR4 & RAR5 keys for [archivePath] (or all archives when null). */
  fun clearDerivedKeys(archivePath: String? = null) {
    Rar4Archive.clearDerivedKeys(archivePath)
    synchronized(sessionKeyCache) {
      if (archivePath == null) {
        sessionKeyCache.values.forEach { it.wipe() }
        sessionKeyCache.clear()
        return
      }
      val norm = FsPath.normalize(archivePath)
      val canonical = canonicalArchiveKey(archivePath)
      val iter = sessionKeyCache.entries.iterator()
      while (iter.hasNext()) {
        val e = iter.next()
        if (e.key.archiveKey == norm || e.key.archiveKey == canonical) {
          e.value.wipe()
          iter.remove()
        }
      }
    }
  }

  private class KeyCache(private val archiveKey: String, passwordUtf8: ByteArray?) {
    private class Slot(val lg2Count: Int, val salt: ByteArray, val keys: DerivedKeys)

    private val slots = ArrayList<Slot>(4)
    private var distinctDerivations = 0
    private var cumulativeIterations = 0L
    private val pwHashHex: String =
      if (passwordUtf8 != null) {
        MessageDigest.getInstance("SHA-256").digest(passwordUtf8).joinToString("") {
          "%02x".format(it.toInt() and 0xFF)
        }
      } else {
        ""
      }

    fun derive(
      passwordUtf8: ByteArray,
      lg2Count: Int,
      salt: ByteArray,
      expectedCheck: ByteArray?,
      archivePath: String,
      targetInnerPath: String?,
    ): Pair<DerivedKeys, Boolean> {
      if (lg2Count < 0 || lg2Count > MAX_KDF_LG2_COUNT) {
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_KDF_LIMIT,
          message = "RAR5 encryption iteration count (2^$lg2Count) exceeds safety limit",
          detail = lg2Count.toString(),
        )
      }
      val sessionId =
        SessionKeyId(
          archiveKey = archiveKey,
          lg2Count = lg2Count,
          saltHex = salt.joinToString("") { "%02x".format(it.toInt() and 0xFF) },
          passwordHashHex = pwHashHex,
        )
      val found =
        slots.firstOrNull { it.lg2Count == lg2Count && it.salt.contentEquals(salt) }?.keys
          ?: synchronized(sessionKeyCache) { sessionKeyCache[sessionId]?.copy() }
            ?.also { fromSession ->
              if (slots.size >= 4) slots.removeAt(slots.lastIndex).keys.wipe()
              slots.add(0, Slot(lg2Count, salt.copyOf(), fromSession))
            }
          ?: run {
            val iterCount = 1L shl lg2Count
            if (
              ++distinctDerivations > MAX_KDF_DERIVATIONS_PER_PARSE ||
                cumulativeIterations > MAX_CUMULATIVE_KDF_ITERATIONS - iterCount
            ) {
              throw ArchiveErrorException(
                kind = ArchiveErrorKind.ARCHIVE_KDF_LIMIT,
                message = "RAR5 archive requires too many encryption key derivations",
                detail = distinctDerivations.toString(),
              )
            }
            cumulativeIterations += iterCount
            calcKeys50(passwordUtf8, salt, iterCount.toInt()).also { derived ->
              if (slots.size >= 4) slots.removeAt(slots.lastIndex).keys.wipe()
              slots.add(0, Slot(lg2Count, salt.copyOf(), derived))
              synchronized(sessionKeyCache) {
                sessionKeyCache[sessionId]?.wipe()
                sessionKeyCache[sessionId] = derived.copy()
              }
            }
          }

      var authenticated = false
      if (expectedCheck != null && expectedCheck.size == 12) {
        // Per RAR5 spec & unrar: bytes [8..11] are SHA-256(bytes [0..7])[0..3].
        // Only reject the password when the archive's own pwCheck checksum is valid.
        val fileCheckVal = expectedCheck.copyOfRange(0, 8)
        val fileCheckSum = expectedCheck.copyOfRange(8, 12)
        val validCheckSum = MessageDigest.getInstance("SHA-256").digest(fileCheckVal).copyOf(4)
        if (MessageDigest.isEqual(fileCheckSum, validCheckSum)) {
          val computedVal = found.pwCheck.copyOfRange(0, 8)
          if (!MessageDigest.isEqual(fileCheckVal, computedVal)) {
            throw ZipPasswordRequiredException(
              archivePath = archivePath,
              wrongPassword = true,
              targetInnerPath = targetInnerPath,
            )
          }
          authenticated = true
        }
      }
      return found to authenticated
    }

    fun wipe() {
      slots.forEach { it.keys.wipe() }
      slots.clear()
    }
  }

  /**
   * Computes RAR5's 3-stage PBKDF2-HMAC-SHA256 keys (`aesKey`, `hashKey`, and 12-byte `pwCheck`).
   */
  internal fun calcKeys50(
    passwordUtf8: ByteArray,
    rawSalt: ByteArray,
    iterations: Int,
  ): DerivedKeys {
    require(iterations >= 1) { "iterations must be >= 1" }
    val salt = if (rawSalt.size > 64) rawSalt.copyOf(64) else rawSalt
    val mac = Mac.getInstance("HmacSHA256")
    val keyBytes = if (passwordUtf8.isEmpty()) ByteArray(1) else passwordUtf8
    mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))

    mac.update(salt)
    mac.update(byteArrayOf(0, 0, 0, 1))
    var u = mac.doFinal()
    val t = u.copyOf()

    val stageCounts = intArrayOf(iterations - 1, 16, 16)
    val outputs = Array(3) { ByteArray(0) }
    try {
      for (stage in 0..2) {
        var rem = stageCounts[stage]
        while (rem > 0) {
          if ((rem and 0xFFF) == 0 && Thread.currentThread().isInterrupted) {
            throw InterruptedIOException("Cancelled")
          }
          u = mac.doFinal(u)
          for (j in 0 until 32) {
            t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
          }
          rem--
        }
        outputs[stage] = t.copyOf()
      }

      val folded = ByteArray(8)
      val k2 = outputs[2]
      for (i in 0 until 32) {
        folded[i and 7] = (folded[i and 7].toInt() xor k2[i].toInt()).toByte()
      }
      val checkSha = MessageDigest.getInstance("SHA-256").digest(folded)
      val pwCheck = ByteArray(12)
      System.arraycopy(folded, 0, pwCheck, 0, 8)
      System.arraycopy(checkSha, 0, pwCheck, 8, 4)

      return DerivedKeys(
        aesKey = outputs[0],
        hashKey = outputs[1],
        pwCheck = pwCheck,
      )
    } finally {
      u.fill(0)
      t.fill(0)
      outputs[2].fill(0)
    }
  }

  /** Buffer slice cursor with RAR5 `vint` (`uvarint`) decoding. */
  private class BufReader(
    private val buf: ByteArray,
    private var pos: Int = 0,
    private val end: Int = buf.size,
  ) {
    val remaining: Int
      get() = (end - pos).coerceAtLeast(0)

    fun readByte(): Int {
      if (pos >= end) throw IOException("Truncated RAR5 header field")
      return buf[pos++].toInt() and 0xFF
    }

    fun readBytes(n: Int): ByteArray {
      if (n < 0 || n > remaining) throw IOException("Truncated RAR5 header slice")
      val out = buf.copyOfRange(pos, pos + n)
      pos += n
      return out
    }

    fun slice(n: Int): BufReader {
      if (n < 0 || n > remaining) throw IOException("Truncated RAR5 header sub-slice")
      val sub = BufReader(buf, pos, pos + n)
      pos += n
      return sub
    }

    fun readUint32Le(): Long {
      if (remaining < 4) throw IOException("Truncated RAR5 uint32")
      val v =
        (buf[pos].toLong() and 0xFFL) or
          ((buf[pos + 1].toLong() and 0xFFL) shl 8) or
          ((buf[pos + 2].toLong() and 0xFFL) shl 16) or
          ((buf[pos + 3].toLong() and 0xFFL) shl 24)
      pos += 4
      return v
    }

    fun readUint64Le(): Long {
      if (remaining < 8) throw IOException("Truncated RAR5 uint64")
      val v = ByteBuffer.wrap(buf, pos, 8).order(ByteOrder.LITTLE_ENDIAN).long
      pos += 8
      return v
    }

    /** Reads a RAR5 variable-length unsigned integer (up to 10 bytes / 64 bits). */
    fun readVint(): Long {
      var result = 0L
      var shift = 0
      var count = 0
      while (true) {
        if (pos >= end) throw IOException("Truncated RAR5 vint")
        val b = buf[pos++].toInt() and 0xFF
        count++
        if (count > 10 || (count == 10 && (b and 0xFE) != 0)) {
          throw IOException("Overflowing RAR5 vint")
        }
        result = result or ((b.toLong() and 0x7FL) shl shift)
        if ((b and 0x80) == 0) return result
        shift += 7
      }
    }
  }

  private class RawBlockHeader(
    val type: Int,
    val flags: Long,
    val body: BufReader,
    val extras: List<Pair<Long, BufReader>>,
    val dataSize: Long,
    val dataOffsetInFile: Long,
  )

  // ---------------------------------------------------------------- multi-volume naming

  private val NEW_PART_REGEX = Regex("^(.*\\.part)(\\d+)(\\.rar)$", RegexOption.IGNORE_CASE)
  private val OLD_R_EXT_REGEX = Regex("^(.*)\\.([r-z])(\\d{2,3})$", RegexOption.IGNORE_CASE)
  private val TRAILING_DIGITS_REGEX = Regex("\\d+")

  /**
   * When the user opens a non-first volume of a local multi-part RAR5 archive (e.g. `foo.part2.rar`
   * or `foo.r00`), verifies from its RAR5 header that it is actually a non-first multi-volume part
   * (never blindly redirecting an unrelated standalone `lecture.part2.rar`!) before returning the
   * first volume (`foo.part1.rar` / `foo.part01.rar` or `foo.rar`).
   */
  fun resolveFirstVolumeFile(file: File): File {
    if (Rar4Archive.isRar4File(file, allowSfxScan = true)) {
      return Rar4Archive.resolveFirstVolumeFile(file)
    }
    val parent = file.parentFile ?: return file
    val name = file.name
    val candidate: File? =
      NEW_PART_REGEX.matchEntire(name)?.let { m ->
        val prefix = m.groupValues[1]
        val digits = m.groupValues[2]
        val suffix = m.groupValues[3]
        val num = digits.toIntOrNull() ?: return file
        if (num <= 1) return file
        val width = digits.length
        val firstCand = File(parent, prefix + "1".padStart(width, '0') + suffix)
        val zeroCand = File(parent, prefix + "0".padStart(width, '0') + suffix)
        when {
          FileInfo.isRegularFileNoFollow(firstCand.path) -> firstCand
          FileInfo.isRegularFileNoFollow(zeroCand.path) -> zeroCand
          else -> null
        }
      }
        ?: OLD_R_EXT_REGEX.matchEntire(name)?.let { m ->
          val stem = m.groupValues[1]
          listOf(".rar", ".RAR")
            .map { File(parent, stem + it) }
            .firstOrNull { FileInfo.isRegularFileNoFollow(it.path) }
        }
    if (candidate == null || candidate == file) return file
    return if (shouldRedirectToCandidateVolumeOne(file, candidate)) candidate else file
  }

  /**
   * Checks [opened] header to confirm it is genuinely a non-first multi-volume RAR5 part before
   * redirecting to [firstCand]. Standalone single-volume archives named `*.part2.rar` stay as-is!
   */
  private fun shouldRedirectToCandidateVolumeOne(opened: File, firstCand: File): Boolean {
    return try {
      RandomAccessFile(opened, "r").use { raf ->
        val start = findRar5HeaderStart(raf, opened.name, allowSfxScan = false)
        raf.seek(start)
        val firstHdr = readBlockHeader(raf, null, opened.path, passwordSupplied = false)
        when (firstHdr.type) {
          BLOCK_ARC -> {
            val arcFlags = firstHdr.body.readVint()
            val isMulti = (arcFlags and ARC_MULTIVOL) != 0L
            val volNum =
              if ((arcFlags and ARC_VOLNUM) != 0L) firstHdr.body.readVint().toInt() else 0
            isMulti && volNum > 0
          }
          BLOCK_ENCRYPT -> {
            // Header-encrypted (-hp) volume: ARC_MULTIVOL is encrypted, so confirm firstCand
            // is also a header-encrypted RAR5 volume before redirecting.
            isHeaderEncryptedRar5Volume(firstCand)
          }
          else -> false
        }
      }
    } catch (_: Exception) {
      false
    }
  }

  private fun isHeaderEncryptedRar5Volume(file: File): Boolean =
    try {
      RandomAccessFile(file, "r").use { raf ->
        val start = findRar5HeaderStart(raf, file.name, allowSfxScan = true)
        raf.seek(start)
        val hdr = readBlockHeader(raf, null, file.path, passwordSupplied = false)
        hdr.type == BLOCK_ENCRYPT
      }
    } catch (_: Exception) {
      false
    }

  /**
   * True if [name] matches a non-first RAR multi-volume naming pattern (`*.part2.rar`, `*.r00`,
   * etc.).
   */
  fun looksLikeMultiVolumePartName(name: String): Boolean {
    if (NEW_PART_REGEX.matches(name)) return true
    return OLD_R_EXT_REGEX.matches(name)
  }

  /**
   * Computes the next volume filename following WinRAR's modern (`part1.rar` → `part2.rar`) rule.
   */
  internal fun nextNewVolumeName(fileName: String): String {
    val baseFixed = run {
      val dot = fileName.lastIndexOf('.')
      if (dot < 0) "$fileName.rar"
      else {
        val ext = fileName.substring(dot + 1).lowercase(Locale.ROOT)
        if (ext.isEmpty() || ext == "exe" || ext == "sfx") fileName.substring(0, dot + 1) + "rar"
        else fileName
      }
    }
    val matches = TRAILING_DIGITS_REGEX.findAll(baseFixed).toList()
    if (matches.isEmpty()) return nextOldVolumeName(baseFixed)
    var chosen = matches.last()
    if (matches.size >= 2) {
      val prev = matches[matches.size - 2]
      val between = baseFixed.substring(prev.range.last + 1, chosen.range.first)
      val beforePrev = baseFixed.substring(0, prev.range.first)
      if (!between.contains('.') && beforePrev.contains('.')) {
        chosen = prev
      }
    }
    val digits = chosen.value
    val nextNum = (digits.toLongOrNull() ?: 0L) + 1L
    val formatted = nextNum.toString().padStart(digits.length, '0')
    return baseFixed.substring(0, chosen.range.first) +
      formatted +
      baseFixed.substring(chosen.range.last + 1)
  }

  /** Computes the next volume filename following legacy `.rar` → `.r00` → `.r01` naming. */
  internal fun nextOldVolumeName(fileName: String): String {
    val dot = fileName.lastIndexOf('.')
    if (dot < 0) return "$fileName.r00"
    val prefix = fileName.substring(0, dot + 1)
    val ext = fileName.substring(dot + 1)
    if (ext.length < 3 || !ext[1].isDigit() || !ext[2].isDigit()) {
      val lead = if (ext.isNotEmpty()) ext[0] else 'r'
      return "$prefix${lead}00"
    }
    val chars = ext.toCharArray()
    for (j in 2 downTo 0) {
      if (chars[j] != '9') {
        chars[j] = chars[j] + 1
        break
      }
      if (j == 0) {
        chars[j] = 'A'
      } else {
        chars[j] = '0'
      }
    }
    return prefix + String(chars)
  }

  private fun locateNextVolume(currentFile: File, preferOldNaming: Boolean): Pair<File, Boolean> {
    val parent =
      currentFile.parentFile
        ?: throw IOException("Missing next RAR volume after ${currentFile.name}")
    if (!preferOldNaming && currentFile.name.any { it.isDigit() }) {
      val newName = nextNewVolumeName(currentFile.name)
      val newCand = File(parent, newName)
      if (FileInfo.isRegularFileNoFollow(newCand.path)) return newCand to false
      val oldName = nextOldVolumeName(currentFile.name)
      val oldCand = File(parent, oldName)
      if (FileInfo.isRegularFileNoFollow(oldCand.path)) return oldCand to true
      throw IOException("Missing next RAR volume ($newName)")
    } else {
      val oldName = nextOldVolumeName(currentFile.name)
      val oldCand = File(parent, oldName)
      if (FileInfo.isRegularFileNoFollow(oldCand.path)) return oldCand to true
      val newName = nextNewVolumeName(currentFile.name)
      val newCand = File(parent, newName)
      if (FileInfo.isRegularFileNoFollow(newCand.path)) return newCand to false
      throw IOException("Missing next RAR volume ($oldName)")
    }
  }

  // ---------------------------------------------------------------- signature & block parsing

  /**
   * Finds the byte offset immediately *after* the 8-byte RAR 5.0 magic signature in [raf], using an
   * 8-byte fast path at offset 0 and only scanning up to [MAX_SFX_PREFIX_BYTES] on volume 0 when
   * [allowSfxScan] is true. Throws [ArchiveErrorKind.RAR4_UNSUPPORTED] for pre-RAR 2.0 (`RE~^`).
   */
  private fun findRar5HeaderStart(
    raf: RandomAccessFile,
    fileName: String,
    allowSfxScan: Boolean,
  ): Long {
    val len = raf.length()
    if (len < 7L) throw IOException("Truncated RAR archive: $fileName")
    val head = ByteArray(minOf(len, 8L).toInt())
    raf.seek(0L)
    raf.readFully(head)

    // Fast path at offset 0 (99.9% of .rar files): 8-byte read instead of 1 MiB.
    if (matchesAt(head, 0, RAR5_MAGIC)) return RAR5_MAGIC.size.toLong()
    if (matchesAt(head, 0, RAR14_MAGIC)) {
      throw ArchiveErrorException(
        kind = ArchiveErrorKind.RAR4_UNSUPPORTED,
        message = "Very old RAR (RAR 1.4/1.5) archives aren't supported",
      )
    }
    if (!allowSfxScan) {
      throw IOException("Not a valid RAR 5.0 archive: $fileName")
    }

    val probeLen = minOf(len, (MAX_SFX_PREFIX_BYTES + 16).toLong()).toInt()
    val buf = ByteArray(probeLen)
    raf.seek(0L)
    raf.readFully(buf)
    var i = 1
    val maxOff = buf.size - RAR5_MAGIC.size
    while (i <= maxOff) {
      if (buf[i] == 0x52.toByte() && matchesAt(buf, i, RAR5_MAGIC)) {
        return (i + RAR5_MAGIC.size).toLong()
      }
      i++
    }
    throw IOException("Not a valid RAR 5.0 archive: $fileName")
  }

  private fun matchesAt(buf: ByteArray, off: Int, sig: ByteArray): Boolean {
    if (off + sig.size > buf.size) return false
    for (j in sig.indices) {
      if (buf[off + j] != sig[j]) return false
    }
    return true
  }

  /**
   * Reads one RAR5 block header at [raf]'s current position (decrypting the header with
   * [headerBlockKey] if Archive Header Encryption is active) and leaves [raf] positioned at
   * `dataOffsetInFile`.
   */
  private fun readBlockHeader(
    raf: RandomAccessFile,
    headerBlockKey: ByteArray?,
    archivePath: String,
    passwordSupplied: Boolean,
    headerPwAuthenticated: Boolean = false,
  ): RawBlockHeader {
    val startPos = raf.filePointer
    val fileLen = raf.length()
    if (startPos >= fileLen) throw EOFException("Unexpected EOF reading RAR5 block header")

    if (headerBlockKey == null) {
      val avail = (fileLen - startPos).coerceAtMost(7L).toInt()
      if (avail < 7) throw IOException("Truncated RAR5 block header")
      val prefix = ByteArray(7)
      raf.readFully(prefix)
      val crcExpected =
        ByteBuffer.wrap(prefix, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
      val sizeReader = BufReader(prefix, 4, 7)
      val headerSizeLong = sizeReader.readVint()
      val vintLen = 3 - sizeReader.remaining
      if (headerSizeLong <= 0L || headerSizeLong > MAX_HEADER_BYTES.toLong()) {
        throw IOException("Invalid RAR5 block header size ($headerSizeLong)")
      }
      val headerSize = headerSizeLong.toInt()
      val totalCrcCheckedBytes = vintLen + headerSize
      val alreadyReadAfterCrc = 3
      val remainingToRead = totalCrcCheckedBytes - alreadyReadAfterCrc
      if (remainingToRead > 0 && raf.filePointer + remainingToRead > fileLen) {
        throw IOException("Truncated RAR5 block header body")
      }
      val crcBuf = ByteArray(totalCrcCheckedBytes)
      System.arraycopy(prefix, 4, crcBuf, 0, minOf(alreadyReadAfterCrc, totalCrcCheckedBytes))
      if (remainingToRead > 0) {
        raf.readFully(crcBuf, alreadyReadAfterCrc, remainingToRead)
      } else if (remainingToRead < 0) {
        raf.seek(startPos + 4 + totalCrcCheckedBytes)
      }
      val actualCrc = CRC32().apply { update(crcBuf) }.value
      if (actualCrc != crcExpected) {
        throw IOException("Corrupted RAR5 block header (CRC mismatch)")
      }
      val dataOffset = raf.filePointer
      return decodeParsedBlockHeader(crcBuf, vintLen, totalCrcCheckedBytes, dataOffset)
    } else {
      if (fileLen - startPos < 32L) {
        throw IOException("Truncated encrypted RAR5 block header")
      }
      val iv = ByteArray(16)
      raf.readFully(iv)
      val cipher =
        Cipher.getInstance("AES/CBC/NoPadding").apply {
          init(Cipher.DECRYPT_MODE, SecretKeySpec(headerBlockKey, "AES"), IvParameterSpec(iv))
        }
      val firstCipherBlock = ByteArray(16)
      raf.readFully(firstCipherBlock)
      val firstPlain =
        cipher.update(firstCipherBlock) ?: throw IOException("Failed to decrypt RAR5 header block")
      check(firstPlain.size == 16)

      fun headerDecryptFail(msg: String, cause: Throwable? = null): Nothing {
        if (passwordSupplied && !headerPwAuthenticated) {
          throw ZipPasswordRequiredException(archivePath, wrongPassword = true).also {
            if (cause != null) it.initCause(cause)
          }
        }
        throw ArchiveErrorException(ArchiveErrorKind.ARCHIVE_DAMAGED, msg, cause = cause)
      }

      val crcExpected =
        ByteBuffer.wrap(firstPlain, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and
          0xFFFFFFFFL
      val sizeReader = BufReader(firstPlain, 4, 7)
      val headerSizeLong =
        try {
          sizeReader.readVint()
        } catch (e: IOException) {
          headerDecryptFail("Corrupted encrypted RAR5 header size", e)
        }
      val vintLen = 3 - sizeReader.remaining
      if (headerSizeLong <= 0L || headerSizeLong > MAX_HEADER_BYTES.toLong()) {
        headerDecryptFail("Invalid encrypted RAR5 header size")
      }
      val totalPlainNeeded = 4 + vintLen + headerSizeLong.toInt()
      val totalAlignedBytes = ((totalPlainNeeded + 15) / 16) * 16
      val extraCipherBytes = totalAlignedBytes - 16
      if (raf.filePointer + extraCipherBytes > fileLen) {
        headerDecryptFail("Truncated encrypted RAR5 block header")
      }
      val fullPlain = ByteArray(totalAlignedBytes)
      System.arraycopy(firstPlain, 0, fullPlain, 0, 16)
      if (extraCipherBytes > 0) {
        val restCipher = ByteArray(extraCipherBytes)
        raf.readFully(restCipher)
        val restPlain = cipher.doFinal(restCipher)
        System.arraycopy(restPlain, 0, fullPlain, 16, restPlain.size)
      }
      val crcLen = vintLen + headerSizeLong.toInt()
      val crc = CRC32().apply { update(fullPlain, 4, crcLen) }.value
      if (crc != crcExpected) {
        headerDecryptFail("Encrypted RAR5 block header CRC mismatch")
      }
      val dataOffset = raf.filePointer
      return decodeParsedBlockHeader(fullPlain, 4 + vintLen, 4 + crcLen, dataOffset)
    }
  }

  private fun decodeParsedBlockHeader(
    buf: ByteArray,
    bodyStart: Int,
    bodyEnd: Int,
    dataOffset: Long,
  ): RawBlockHeader {
    val reader = BufReader(buf, bodyStart, bodyEnd)
    val hType = reader.readVint()
    val flags = reader.readVint()
    val skipIfUnknown = (flags and HFL_SKIP_IF_UNKNOWN) != 0L
    if (hType < 0L || (hType > 32L && !skipIfUnknown)) {
      throw IOException("Unknown RAR5 block header type ($hType)")
    }
    val extraSize = if ((flags and HFL_EXTRA) != 0L) reader.readVint() else 0L
    val dataSize = if ((flags and HFL_DATA) != 0L) reader.readVint() else 0L
    if (extraSize < 0L || extraSize > reader.remaining.toLong()) {
      throw IOException("Corrupted RAR5 header extra-area size")
    }
    if (dataSize < 0L) {
      throw IOException("Negative RAR5 block data size")
    }
    val mainBodyLen = reader.remaining - extraSize.toInt()
    val mainBody = reader.slice(mainBodyLen)
    val extras = ArrayList<Pair<Long, BufReader>>()
    // Match WinRAR/unrar tolerance: stop parsing extra records cleanly on trailing zero padding
    // or a truncated trailing extra record (`main_block_extra_bytes`, `extra_field_underflow`).
    while (reader.remaining > 0) {
      val recSize =
        try {
          reader.readVint()
        } catch (_: IOException) {
          break
        }
      if (recSize <= 0L || recSize > reader.remaining.toLong()) {
        break
      }
      val recSlice = reader.slice(recSize.toInt())
      val recType =
        try {
          recSlice.readVint()
        } catch (_: IOException) {
          break
        }
      extras += recType to recSlice
    }
    return RawBlockHeader(
      type = hType.toInt(),
      flags = flags,
      body = mainBody,
      extras = extras,
      dataSize = dataSize,
      dataOffsetInFile = dataOffset,
    )
  }

  // ---------------------------------------------------------------- catalog parser across volumes

  private class PartialEntryState(
    val rawName: String,
    val safePath: String?,
    val isSafe: Boolean,
    val isSkippedLink: Boolean,
    val hasTraversal: Boolean,
    val isDir: Boolean,
    var unpackedSize: Long,
    var unknownUnpackedSize: Boolean,
    var modifiedMs: Long,
    var isEncrypted: Boolean,
    var passwordAuthenticated: Boolean,
    val isSolid: Boolean,
    val archiveIsSolid: Boolean,
    val method: Int,
    val windowSize: Long,
    val decoderVersion: Int,
    var expectedCrc32Le: ByteArray?,
    var expectedBlake2sp: ByteArray?,
    var unsupportedHashType: Long?,
    var hashKey: ByteArray?,
    val encSpecFirst: EntryEncryptionSpec?,
    var encSpecLast: EntryEncryptionSpec?,
    val redirectCopyTarget: String?,
    val segments: MutableList<DataSegment>,
  ) {
    fun toLogicalEntry(): LogicalEntry =
      LogicalEntry(
        rawName = rawName,
        safePath = safePath,
        isSafe = isSafe,
        isSkippedLink = isSkippedLink,
        hasTraversal = hasTraversal,
        isDir = isDir,
        unpackedSize = unpackedSize,
        unknownUnpackedSize = unknownUnpackedSize,
        modifiedMs = modifiedMs,
        isEncrypted = isEncrypted,
        passwordAuthenticated = passwordAuthenticated,
        isSolid = isSolid,
        archiveIsSolid = archiveIsSolid,
        method = method,
        windowSize = windowSize,
        decoderVersion = decoderVersion,
        expectedCrc32Le = expectedCrc32Le,
        expectedBlake2sp = expectedBlake2sp,
        unsupportedHashType = unsupportedHashType,
        hashKey = hashKey,
        encSpecFirst = encSpecFirst,
        encSpecLast = encSpecLast,
        redirectCopyTarget = redirectCopyTarget,
        segments = segments.toList(),
      )
  }

  /**
   * Scans all volume headers of the RAR5 archive containing [rawFile], returning the full entry
   * catalog. Keyless catalogs (for unencrypted headers during browsing / Quick Look) are cached per
   * volume stamp.
   */
  internal fun parseCatalog(
    rawFile: File,
    archivePath: String,
    password: String?,
    deriveFileKeys: Boolean,
    targetKeyInnerPath: String? = null,
  ): ParsedCatalog {
    if (Rar4Archive.isRar4File(rawFile, allowSfxScan = true)) {
      return Rar4Archive.parseCatalog(
        rawFile = rawFile,
        archivePath = archivePath,
        password = password,
        deriveFileKeys = deriveFileKeys,
        targetKeyInnerPath = targetKeyInnerPath,
      )
    }
    val firstVolume = resolveFirstVolumeFile(rawFile)
    val cacheKey =
      CatalogCacheKey(firstVolume.path, firstVolume.length(), firstVolume.lastModified())
    if (!deriveFileKeys && password == null) {
      synchronized(keylessCatalogCache) {
        keylessCatalogCache[cacheKey]?.let {
          return it
        }
      }
    }

    val pwBytes = password?.toByteArray(Charsets.UTF_8)
    val keyCache = KeyCache(canonicalArchiveKey(archivePath, firstVolume), pwBytes)
    val entries = ArrayList<LogicalEntry>()
    var splitPending: PartialEntryState? = null
    var succeeded = false

    var curVolume = firstVolume
    var volIndex = 0
    var preferOldNaming = false
    var headerEncrypted = false
    var archiveSolid = false
    var archiveMultiVol = false
    var totalEntriesSeen = 0

    try {
      while (true) {
        if (volIndex >= MAX_VOLUMES) {
          throw IOException("RAR5 archive exceeds $MAX_VOLUMES volumes")
        }
        var advanceToNextVolume = false
        RandomAccessFile(curVolume, "r").use { raf ->
          val headerStart = findRar5HeaderStart(raf, curVolume.name, allowSfxScan = volIndex == 0)
          raf.seek(headerStart)
          var volumeBlockKey: ByteArray? = null
          try {
            var headerPwAuthenticated = false

            var firstHdr = readBlockHeader(raf, null, archivePath, pwBytes != null)
            val volHasEncHeader = firstHdr.type == BLOCK_ENCRYPT
            if (volIndex == 0) {
              headerEncrypted = volHasEncHeader
            } else if (volHasEncHeader != headerEncrypted) {
              throw IOException(
                "Inconsistent encryption state across RAR5 volumes (${curVolume.name})",
              )
            }

            if (volHasEncHeader) {
              if (pwBytes == null) {
                throw ZipPasswordRequiredException(archivePath, wrongPassword = false)
              }
              val (key, checkOk) =
                parseArchiveEncryptionBlock(firstHdr.body, pwBytes, keyCache, archivePath)
              volumeBlockKey = key
              headerPwAuthenticated = checkOk
              firstHdr =
                readBlockHeader(
                  raf = raf,
                  headerBlockKey = volumeBlockKey,
                  archivePath = archivePath,
                  passwordSupplied = true,
                  headerPwAuthenticated = headerPwAuthenticated,
                )
              // Decrypting BLOCK_ARC with a matching 32-bit header CRC also confirms the header
              // key.
              headerPwAuthenticated = true
            }
            if (firstHdr.type != BLOCK_ARC) {
              throw IOException("Missing RAR5 main archive header in ${curVolume.name}")
            }
            val arcFlags = firstHdr.body.readVint()
            val isMulti = (arcFlags and ARC_MULTIVOL) != 0L
            val declaredVolNum =
              if ((arcFlags and ARC_VOLNUM) != 0L) firstHdr.body.readVint().toInt() else 0
            if (volIndex == 0) {
              archiveMultiVol = isMulti
              archiveSolid = (arcFlags and ARC_SOLID) != 0L
              if (isMulti && declaredVolNum != 0) {
                throw IOException(
                  "Please open the first volume (part 1) of this multi-part RAR archive (${curVolume.name} is part ${declaredVolNum + 1})",
                )
              }
            } else if (declaredVolNum != volIndex) {
              throw IOException(
                "Out-of-sequence RAR5 volume ${curVolume.name} (expected part ${volIndex + 1}, got ${declaredVolNum + 1})",
              )
            }
            skipPayload(raf, firstHdr)

            while (raf.filePointer < raf.length()) {
              val hdr =
                readBlockHeader(
                  raf = raf,
                  headerBlockKey = volumeBlockKey,
                  archivePath = archivePath,
                  passwordSupplied = pwBytes != null,
                  headerPwAuthenticated = headerPwAuthenticated,
                )
              when (hdr.type) {
                BLOCK_FILE -> {
                  splitPending =
                    processFileBlock(
                      hdr = hdr,
                      volumeFile = curVolume,
                      headerEncrypted = headerEncrypted,
                      headerPwAuthenticated = headerPwAuthenticated,
                      archiveSolid = archiveSolid,
                      pwBytes = pwBytes,
                      deriveFileKeys = deriveFileKeys,
                      targetKeyInnerPath = targetKeyInnerPath,
                      keyCache = keyCache,
                      archivePath = archivePath,
                      splitPending = splitPending,
                      completed = entries,
                    )
                  if (
                    entries.size > ZipFileSystem.MAX_ENTRIES ||
                      ++totalEntriesSeen > ZipFileSystem.MAX_ENTRIES * 2
                  ) {
                    throw IOException(
                      "This archive has too many entries to browse (${entries.size})",
                    )
                  }
                  skipPayload(raf, hdr)
                }
                BLOCK_END -> {
                  val endFlags = if (hdr.body.remaining > 0) hdr.body.readVint() else 0L
                  advanceToNextVolume = archiveMultiVol && (endFlags and END_NOT_LAST) != 0L
                  break
                }
                BLOCK_SERVICE -> skipPayload(raf, hdr)
                else -> {
                  if ((hdr.flags and HFL_SKIP_IF_UNKNOWN) == 0L && hdr.type > 5) {
                    throw IOException("Unsupported RAR5 block type (${hdr.type})")
                  }
                  skipPayload(raf, hdr)
                }
              }
            }
          } finally {
            volumeBlockKey?.fill(0)
          }
        }

        if (!advanceToNextVolume) break
        val (nextFile, isOld) = locateNextVolume(curVolume, preferOldNaming)
        curVolume = nextFile
        preferOldNaming = isOld
        volIndex++
      }

      if (splitPending != null) {
        throw IOException(
          "Truncated multi-volume RAR5 archive (incomplete split entry ${splitPending.rawName})",
        )
      }

      val result =
        ParsedCatalog(
          entries = entries,
          headerEncrypted = headerEncrypted,
          archiveSolid = archiveSolid,
          multiVolume = archiveMultiVol,
        )
      if (!deriveFileKeys && password == null && !headerEncrypted) {
        synchronized(keylessCatalogCache) {
          keylessCatalogCache[cacheKey] = result
        }
      }
      succeeded = true
      return result
    } finally {
      pwBytes?.fill(0)
      keyCache.wipe()
      if (!succeeded) {
        entries.forEach { it.wipeSecrets() }
        splitPending?.let { p ->
          p.hashKey?.fill(0)
          p.segments.forEach { it.wipeSecrets() }
        }
      }
    }
  }

  private fun skipPayload(raf: RandomAccessFile, hdr: RawBlockHeader) {
    val nextPos = hdr.dataOffsetInFile + hdr.dataSize
    if (nextPos < hdr.dataOffsetInFile || nextPos > raf.length()) {
      throw IOException("Truncated RAR5 data block")
    }
    raf.seek(nextPos)
  }

  private fun parseArchiveEncryptionBlock(
    body: BufReader,
    pwBytes: ByteArray,
    keyCache: KeyCache,
    archivePath: String,
  ): Pair<ByteArray, Boolean> {
    val encVer = body.readVint()
    if (encVer != 0L) throw IOException("Unsupported RAR5 encryption version ($encVer)")
    val flags = body.readVint()
    if (body.remaining < 17) throw IOException("Truncated RAR5 archive encryption header")
    val lg2Count = body.readByte()
    val salt = body.readBytes(16)
    val pwCheck =
      if ((flags and ENC_CHECK_PRESENT) != 0L) {
        if (body.remaining < 12) throw IOException("Truncated RAR5 password check value")
        body.readBytes(12)
      } else {
        null
      }
    val (derived, checkOk) =
      keyCache.derive(pwBytes, lg2Count, salt, pwCheck, archivePath, targetInnerPath = null)
    return derived.aesKey.copyOf() to checkOk
  }

  private fun processFileBlock(
    hdr: RawBlockHeader,
    volumeFile: File,
    headerEncrypted: Boolean,
    headerPwAuthenticated: Boolean,
    archiveSolid: Boolean,
    pwBytes: ByteArray?,
    deriveFileKeys: Boolean,
    targetKeyInnerPath: String?,
    keyCache: KeyCache,
    archivePath: String,
    splitPending: PartialEntryState?,
    completed: MutableList<LogicalEntry>,
  ): PartialEntryState? {
    val isFirst = (hdr.flags and HFL_SPLIT_BEFORE) == 0L
    val isLast = (hdr.flags and HFL_SPLIT_AFTER) == 0L

    val b = hdr.body
    val fileFlags = b.readVint()
    val isDir = (fileFlags and FFL_DIR) != 0L
    val unknownSize = (fileFlags and FFL_UNP_UNKNOWN) != 0L
    val unpSize = b.readVint()
    if (unpSize < 0L) throw IOException("Invalid RAR5 unpacked file size")
    b.readVint() // attributes
    var modTimeMs =
      if ((fileFlags and FFL_UNIX_MTIME) != 0L) {
        b.readUint32Le() * 1000L
      } else {
        0L
      }
    val crcBytesLe = if ((fileFlags and FFL_CRC32) != 0L) b.readBytes(4) else null

    val compInfo = b.readVint()
    val isSolid = (compInfo and 0x40L) != 0L
    val method = ((compInfo ushr 7) and 0x07L).toInt()
    var winSize = 0L
    var decVer = Rar5Decompressor.DEC_VER_50
    if (isFirst && method != 0) {
      val algVer = (compInfo and 0x3FL).toInt()
      when (algVer) {
        0 -> {
          val dictShift = ((compInfo ushr 10) and 0x0FL).toInt()
          winSize = 0x20000L shl dictShift
          decVer = Rar5Decompressor.DEC_VER_50
        }
        1 -> {
          val dictShift = ((compInfo ushr 10) and 0x1FL).toInt()
          winSize = 0x20000L shl dictShift
          val v5Compat = (compInfo and 0x00100000L) != 0L
          decVer = if (v5Compat) Rar5Decompressor.DEC_VER_50 else Rar5Decompressor.DEC_VER_70
          val fract = ((compInfo ushr 15) and 0x1FL)
          winSize += (winSize / 32L) * fract
        }
        else -> throw IOException("Unsupported RAR5 compression version ($algVer)")
      }
    }

    b.readVint() // host OS
    val nameLenLong = b.readVint()
    if (nameLenLong < 0L || nameLenLong > 0x10000L || nameLenLong > b.remaining.toLong()) {
      throw IOException("Invalid RAR5 filename length")
    }
    var rawName = String(b.readBytes(nameLenLong.toInt()), Charsets.UTF_8)

    var encSpec: EntryEncryptionSpec? = null
    var blake2spBytes: ByteArray? = null
    var unsupportedHashType: Long? = null
    var fileVersion = 0L
    var redirectType: Int? = null
    var redirectIsDir = false
    var redirectTargetRaw: String? = null

    for ((extraType, extraBuf) in hdr.extras) {
      when (extraType) {
        EXTRA_CRYPT -> encSpec = parseFileEncryptionExtra(extraBuf)
        EXTRA_HASH -> {
          if (extraBuf.remaining > 0) {
            val hashType = extraBuf.readVint()
            if (hashType == HASH_BLAKE2SP && extraBuf.remaining >= Blake2sp.DIGEST_BYTES) {
              blake2spBytes = extraBuf.readBytes(Blake2sp.DIGEST_BYTES)
            } else if (hashType != HASH_BLAKE2SP) {
              unsupportedHashType = hashType
            }
          }
        }
        EXTRA_TIME -> parseTimeExtra(extraBuf)?.let { modTimeMs = it }
        EXTRA_VERSION -> {
          if (extraBuf.remaining > 0) {
            extraBuf.readVint() // flags
            if (extraBuf.remaining > 0) {
              fileVersion = extraBuf.readVint()
            }
          }
        }
        EXTRA_REDIRECT -> {
          if (extraBuf.remaining > 0) {
            redirectType = extraBuf.readVint().toInt()
            val rFlags = if (extraBuf.remaining > 0) extraBuf.readVint() else 0L
            redirectIsDir = (rFlags and 0x01L) != 0L
            val tLen = if (extraBuf.remaining > 0) extraBuf.readVint() else 0L
            if (tLen in 1L..0x10000L && tLen <= extraBuf.remaining.toLong()) {
              redirectTargetRaw = String(extraBuf.readBytes(tLen.toInt()), Charsets.UTF_8)
            }
          }
        }
      }
    }

    if (fileVersion > 0L) {
      rawName = "$rawName;$fileVersion"
    }

    val normalizedEntryPath = FileInfo.safeZipEntryPath(rawName)
    var safePath: String? = normalizedEntryPath
    var redirectCopyTarget: String? = null
    var isSkippedLink = false
    var hasTraversal = false
    var isSafe = false

    when (redirectType) {
      null -> {
        hasTraversal = safePath == null && rawName.replace('\\', '/').split('/').any { it == ".." }
        isSafe = safePath != null
      }
      FSREDIR_HARDLINK,
      FSREDIR_FILECOPY -> {
        val targetSafe =
          if (!redirectIsDir) redirectTargetRaw?.let { FileInfo.safeZipEntryPath(it) } else null
        if (safePath != null && targetSafe != null) {
          redirectCopyTarget = targetSafe
          isSafe = true
        } else {
          safePath = null
          isSkippedLink = true
          isSafe = false
        }
      }
      FSREDIR_UNIXSYMLINK,
      FSREDIR_WINSYMLINK,
      FSREDIR_JUNCTION -> {
        safePath = null
        isSkippedLink = true
        isSafe = false
      }
      else -> {
        safePath = null
        isSkippedLink = true
        isSafe = false
      }
    }

    val activeEnc = encSpec
    var segKey: ByteArray? = null
    var segHashKey: ByteArray? = null
    var entryPwAuthenticated = headerPwAuthenticated
    if (
      deriveFileKeys &&
        activeEnc != null &&
        (targetKeyInnerPath == null || safePath == targetKeyInnerPath || isSolid || archiveSolid)
    ) {
      val pw =
        pwBytes
          ?: throw ZipPasswordRequiredException(
            archivePath = archivePath,
            wrongPassword = false,
            targetInnerPath = safePath,
          )
      val (derived, checkOk) =
        keyCache.derive(
          pw,
          activeEnc.kdfLg2Count,
          activeEnc.salt,
          activeEnc.pwCheck,
          archivePath,
          safePath,
        )
      segKey = derived.aesKey.copyOf()
      if (activeEnc.useMac) segHashKey = derived.hashKey.copyOf()
      if (checkOk) entryPwAuthenticated = true
    }

    val seg =
      DataSegment(
        volumeFile = volumeFile,
        dataOffset = hdr.dataOffsetInFile,
        packedSize = hdr.dataSize,
        aesKey = segKey,
        aesIv = encSpec?.iv,
      )

    if (isFirst) {
      if (splitPending != null) {
        throw IOException(
          "Unexpected new RAR5 entry before split entry ${splitPending.rawName} completed",
        )
      }
      val state =
        PartialEntryState(
          rawName = rawName,
          safePath = safePath,
          isSafe = isSafe,
          isSkippedLink = isSkippedLink,
          hasTraversal = hasTraversal,
          isDir = isDir,
          unpackedSize = unpSize,
          unknownUnpackedSize = unknownSize,
          modifiedMs = modTimeMs,
          isEncrypted = headerEncrypted || encSpec != null,
          passwordAuthenticated = entryPwAuthenticated,
          isSolid = isSolid,
          archiveIsSolid = archiveSolid,
          method = method,
          windowSize = winSize,
          decoderVersion = decVer,
          expectedCrc32Le = crcBytesLe,
          expectedBlake2sp = blake2spBytes,
          unsupportedHashType = unsupportedHashType,
          hashKey = segHashKey,
          encSpecFirst = encSpec,
          encSpecLast = if (isLast) encSpec else null,
          redirectCopyTarget = redirectCopyTarget,
          segments = mutableListOf(seg),
        )
      return if (isLast) {
        completed += state.toLogicalEntry()
        null
      } else {
        state
      }
    } else {
      val pending =
        splitPending
          ?: throw IOException("Continuation RAR5 file block ($rawName) without initial segment")
      if (pending.rawName != rawName) {
        throw IOException("Mismatched RAR5 split-volume entry (${pending.rawName} vs $rawName)")
      }
      pending.segments += seg
      if (!unknownSize && unpSize > 0L) pending.unpackedSize = unpSize
      pending.unknownUnpackedSize = unknownSize
      if (crcBytesLe != null) pending.expectedCrc32Le = crcBytesLe
      if (blake2spBytes != null) pending.expectedBlake2sp = blake2spBytes
      if (unsupportedHashType != null) pending.unsupportedHashType = unsupportedHashType
      if (segHashKey != null) pending.hashKey = segHashKey
      if (encSpec != null) pending.isEncrypted = true
      if (entryPwAuthenticated) pending.passwordAuthenticated = true
      if (isLast) {
        pending.encSpecLast = encSpec
        completed += pending.toLogicalEntry()
        return null
      }
      return pending
    }
  }

  private fun parseFileEncryptionExtra(b: BufReader): EntryEncryptionSpec {
    val ver = b.readVint()
    if (ver != 0L) throw IOException("Unsupported RAR5 file encryption version ($ver)")
    val flags = b.readVint()
    if (b.remaining < 33) throw IOException("Truncated RAR5 file encryption extra record")
    val lg2Count = b.readByte()
    val salt = b.readBytes(16)
    val iv = b.readBytes(16)
    val pwCheck =
      if ((flags and FCRYPT_CHECK_PRESENT) != 0L) {
        if (b.remaining < 12) throw IOException("Truncated RAR5 file password check")
        b.readBytes(12)
      } else {
        null
      }
    val useMac = (flags and FCRYPT_USE_MAC) != 0L
    return EntryEncryptionSpec(
      kdfLg2Count = lg2Count,
      salt = salt,
      iv = iv,
      pwCheck = pwCheck,
      useMac = useMac,
    )
  }

  private fun parseTimeExtra(b: BufReader): Long? {
    val flags = b.readVint()
    val isUnix = (flags and FTIME_UNIX) != 0L
    var mtimeMs: Long? = null
    fun readOneTime(): Long =
      if (isUnix) {
        b.readUint32Le() * 1000L
      } else {
        val ticks = b.readUint64Le()
        val unix100Ns = ticks - 116444736000000000L
        if (unix100Ns <= 0L) 0L else unix100Ns / 10_000L
      }
    if ((flags and FTIME_MTIME) != 0L) mtimeMs = readOneTime()
    if ((flags and FTIME_CTIME) != 0L) readOneTime()
    if ((flags and FTIME_ATIME) != 0L) readOneTime()
    if (
      isUnix && (flags and FTIME_UNIX_NS) != 0L && (flags and FTIME_MTIME) != 0L && b.remaining >= 4
    ) {
      val ns = b.readUint32Le() and 0x3FFFFFFFL
      mtimeMs = (mtimeMs ?: 0L) + (ns / 1_000_000L)
    }
    return mtimeMs
  }

  // ---------------------------------------------------------------- packed & decrypted entry
  // stream pipeline

  /** Streams concatenated raw packed segments across 1..N volume files. */
  internal class SegmentedVolumeInputStream(private val segments: List<DataSegment>) :
    InputStream() {
    private var segIdx = 0
    private var raf: RandomAccessFile? = null
    private var remInSeg = 0L
    private val single = ByteArray(1)

    private fun advanceSegment(): Boolean {
      raf?.let { runCatching { it.close() } }
      raf = null
      while (segIdx < segments.size) {
        val seg = segments[segIdx++]
        if (seg.packedSize <= 0L) continue
        val f = RandomAccessFile(seg.volumeFile, "r")
        try {
          if (seg.dataOffset < 0L || seg.dataOffset + seg.packedSize > f.length()) {
            throw IOException("Truncated RAR5 data segment in ${seg.volumeFile.name}")
          }
          f.seek(seg.dataOffset)
        } catch (t: Throwable) {
          runCatching { f.close() }
          throw t
        }
        raf = f
        remInSeg = seg.packedSize
        return true
      }
      return false
    }

    override fun read(): Int {
      val n = read(single, 0, 1)
      return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (len == 0) return 0
      while (true) {
        val cur = raf
        if (cur == null || remInSeg <= 0L) {
          if (!advanceSegment()) return -1
          continue
        }
        val toRead = minOf(len.toLong(), remInSeg).toInt()
        val n = cur.read(b, off, toRead)
        if (n < 0) throw IOException("Unexpected EOF inside RAR5 volume segment")
        remInSeg -= n
        return n
      }
    }

    override fun close() {
      raf?.let { runCatching { it.close() } }
      raf = null
      segIdx = segments.size
      remInSeg = 0L
    }
  }

  internal class ExactLimitInputStream(
    source: InputStream,
    private var rem: Long,
  ) : FilterInputStream(source) {
    override fun read(): Int {
      if (rem <= 0L) return -1
      val b = `in`.read()
      if (b >= 0) rem--
      return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (len == 0) return 0
      if (rem <= 0L) return -1
      val n = `in`.read(b, off, minOf(len.toLong(), rem).toInt())
      if (n > 0) rem -= n
      return n
    }
  }

  /**
   * Buffered block-mode AES-CBC decryption stream (NoPadding: RAR4/RAR5 pad ciphertext to 16-byte
   * blocks and truncate unpacked output to `unpackedSize`). Decrypts in 64 KiB batches reusing an
   * internal buffer so bit-level Huffman reads never invoke AES per 16-byte block.
   */
  internal class AesCbcNoPaddingInputStream(
    private val raw: InputStream,
    aesKey: ByteArray,
    aesIv: ByteArray,
  ) : InputStream() {
    private val cipher =
      Cipher.getInstance("AES/CBC/NoPadding").apply {
        init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(aesIv))
      }
    private val cipherBuf = ByteArray(BATCH_BYTES)
    private val plainBuf = ByteArray(BATCH_BYTES)
    private val partialBlock = ByteArray(16)
    private var outPos = 0
    private var outLen = 0
    private var eof = false
    private val single = ByteArray(1)

    override fun read(): Int {
      val n = read(single, 0, 1)
      return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (len == 0) return 0
      if (outPos < outLen) {
        val n = minOf(len, outLen - outPos)
        System.arraycopy(plainBuf, outPos, b, off, n)
        outPos += n
        return n
      }
      if (eof) return -1

      var got = 0
      while (got < 16) {
        val n = raw.read(cipherBuf, got, BATCH_BYTES - got)
        if (n < 0) break
        got += n
      }
      if (got < 16) {
        eof = true
        return -1
      }
      val remMod = got % 16
      var usable = got
      if (remMod != 0) {
        val needed = 16 - remMod
        var filled = 0
        while (filled < needed) {
          val n = raw.read(partialBlock, filled, needed - filled)
          if (n < 0) break
          filled += n
        }
        if (filled == needed) {
          System.arraycopy(partialBlock, 0, cipherBuf, got, needed)
          usable = got + needed
        } else {
          usable = got - remMod
          eof = true
        }
      }
      outLen = cipher.update(cipherBuf, 0, usable, plainBuf, 0)
      outPos = 0
      if (outLen <= 0) return -1
      val n = minOf(len, outLen)
      System.arraycopy(plainBuf, 0, b, off, n)
      outPos = n
      return n
    }

    override fun close() {
      cipherBuf.fill(0)
      plainBuf.fill(0)
      partialBlock.fill(0)
      raw.close()
    }

    companion object {
      private const val BATCH_BYTES = 64 * 1024 // multiple of 16
    }
  }

  /**
   * Verifies RAR5 file integrity via CRC-32 (`FFL_CRC32`) and/or BLAKE2sp (`EXTRA_HASH`), with
   * `HMAC-SHA256(hashKey, digest)` authentication when `UseMac` is active.
   */
  internal class Rar5VerifyingInputStream(
    source: InputStream,
    private val expectedCrc32Le: ByteArray?,
    private val expectedBlake2sp: ByteArray?,
    private val unsupportedHashType: Long?,
    private val hashKey: ByteArray?,
    private val expectedSize: Long,
    private val isEncrypted: Boolean,
    private val passwordSupplied: Boolean,
    private val passwordAuthenticated: Boolean,
    private val archivePath: String,
    private val targetInnerPath: String,
    private val onClose: Closeable? = null,
    private val formatLabel: String = "RAR5",
  ) : FilterInputStream(source) {
    private val crc = if (expectedCrc32Le != null) CRC32() else null
    private val blake2sp = if (expectedBlake2sp != null) Blake2sp() else null
    private var count = 0L
    private var verified = false
    private val single = ByteArray(1)

    override fun read(): Int {
      val n = read(single, 0, 1)
      return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (len == 0) return 0
      val n =
        try {
          `in`.read(b, off, len)
        } catch (e: IOException) {
          if (e is ZipPasswordRequiredException) throw e
          if (
            e is ArchiveErrorException &&
              !(isEncrypted &&
                passwordSupplied &&
                !passwordAuthenticated &&
                (e.kind == ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT ||
                  e.kind == ArchiveErrorKind.ARCHIVE_DAMAGED))
          ) {
            throw e
          }
          if (isEncrypted && passwordSupplied) {
            if (passwordAuthenticated) {
              throw ArchiveErrorException(
                kind = ArchiveErrorKind.ARCHIVE_DAMAGED,
                message = "This $formatLabel archive appears to be damaged",
                cause = e,
              )
            }
            throw ZipPasswordRequiredException(
                archivePath = archivePath,
                wrongPassword = true,
                message = "Incorrect password or corrupted $formatLabel archive",
                targetInnerPath = targetInnerPath,
              )
              .also { it.initCause(e) }
          }
          throw e
        }
      if (n > 0) {
        crc?.update(b, off, n)
        blake2sp?.update(b, off, n)
        count += n
        if (expectedSize >= 0L && count > expectedSize) {
          throw IOException("RAR5 entry expanded beyond declared size")
        }
      } else {
        verifyAtEof()
      }
      return n
    }

    private fun verifyAtEof() {
      if (verified) return
      verified = true
      if (expectedSize >= 0L && count != expectedSize) {
        failIntegrity("Truncated $formatLabel unpacked data")
      }
      if (unsupportedHashType != null && expectedCrc32Le == null && expectedBlake2sp == null) {
        throw IOException("Unsupported $formatLabel integrity hash type ($unsupportedHashType)")
      }
      if (expectedCrc32Le != null && crc != null) {
        val crcLe =
          ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc.value.toInt()).array()
        val computed =
          if (hashKey != null) {
            val mac =
              Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(hashKey, "HmacSHA256"))
              }
            val digest = mac.doFinal(crcLe)
            val folded = ByteArray(4)
            for (i in 0 until 32) {
              folded[i and 3] = (folded[i and 3].toInt() xor digest[i].toInt()).toByte()
            }
            folded
          } else {
            crcLe
          }
        if (!MessageDigest.isEqual(computed, expectedCrc32Le)) {
          failIntegrity("$formatLabel checksum mismatch")
        }
      }
      if (expectedBlake2sp != null && blake2sp != null) {
        val digest = blake2sp.digest()
        val computed =
          if (hashKey != null) {
            val mac =
              Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(hashKey, "HmacSHA256"))
              }
            mac.doFinal(digest)
          } else {
            digest
          }
        if (!MessageDigest.isEqual(computed, expectedBlake2sp)) {
          failIntegrity("RAR5 BLAKE2sp checksum mismatch")
        }
      }
    }

    private fun failIntegrity(msg: String): Nothing {
      if (isEncrypted && passwordSupplied) {
        if (passwordAuthenticated) {
          throw ArchiveErrorException(
            kind = ArchiveErrorKind.ARCHIVE_DAMAGED,
            message = "This $formatLabel archive appears to be damaged ($msg)",
          )
        }
        throw ZipPasswordRequiredException(
          archivePath = archivePath,
          wrongPassword = true,
          message = "Incorrect password or corrupted $formatLabel archive",
          targetInnerPath = targetInnerPath,
        )
      }
      throw ArchiveErrorException(
        kind = ArchiveErrorKind.ARCHIVE_DAMAGED,
        message = "Corrupted $formatLabel archive ($msg)",
      )
    }

    override fun close() {
      try {
        super.close()
      } finally {
        runCatching { onClose?.close() }
      }
    }
  }

  /**
   * Builds the unpacked [InputStream] for [entry], reusing [decompressor] for solid archives and
   * enforcing [ArchiveMemoryBudget] permits around LZSS sliding window allocations.
   */
  internal fun openDecodedEntryStream(
    entry: LogicalEntry,
    decompressor: Rar5Decompressor,
    archivePath: String,
    passwordSupplied: Boolean,
    verifyChecksum: Boolean = true,
    existingBudgetLease: ArchiveMemoryBudget.Lease? = null,
  ): InputStream {
    if (entry.isDir) return ByteArray(0).inputStream()
    val firstSeg = entry.segments.firstOrNull() ?: return ByteArray(0).inputStream()

    if (entry.encSpecFirst != null && firstSeg.aesKey == null) {
      throw ZipPasswordRequiredException(
        archivePath = archivePath,
        wrongPassword = false,
        targetInnerPath = entry.safePath,
      )
    }

    val rawSegmented = SegmentedVolumeInputStream(entry.segments)
    var ownedLease: ArchiveMemoryBudget.Lease? = null
    var ok = false
    try {
      val packedBuffered: InputStream = BufferedInputStream(rawSegmented, 64 * 1024)
      val decryptedStream: InputStream =
        if (firstSeg.aesKey != null && firstSeg.aesIv != null) {
          AesCbcNoPaddingInputStream(packedBuffered, firstSeg.aesKey, firstSeg.aesIv)
        } else {
          packedBuffered
        }

      val unpackedStream: InputStream =
        if (entry.method == 0) {
          object : FilterInputStream(decryptedStream) {
            private var rem = if (entry.unknownUnpackedSize) Long.MAX_VALUE else entry.unpackedSize

            override fun read(): Int {
              if (rem <= 0L) return -1
              val b = `in`.read()
              if (b >= 0) rem--
              return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
              if (len == 0) return 0
              if (rem <= 0L) return -1
              val n = `in`.read(b, off, minOf(len.toLong(), rem).toInt())
              if (n > 0) rem -= n
              return n
            }
          }
        } else {
          var effectiveWin = entry.windowSize
          if (!entry.isSolid && !entry.unknownUnpackedSize && effectiveWin > entry.unpackedSize) {
            effectiveWin = entry.unpackedSize
          }
          val perCap = minOf(MAX_DICTIONARY_BYTES, ArchiveMemoryBudget.maxPerDecoderBytes())
          if (effectiveWin > perCap) {
            throw ArchiveErrorException(
              kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
              message =
                "RAR5 dictionary requires ${effectiveWin ushr 20} MB (limit ${perCap ushr 20} MB)",
              detail = "${perCap ushr 20}",
            )
          }
          if (existingBudgetLease == null) {
            ownedLease = ArchiveMemoryBudget.acquire(maxOf(effectiveWin, 256L shl 10))
          }
          decompressor.startEntry(
            packedInput = decryptedStream,
            packedSize = entry.totalPackedSize,
            unpackedSize = if (entry.unknownUnpackedSize) -1L else entry.unpackedSize,
            requiredWindowSize = effectiveWin.toInt(),
            decoderVersion = entry.decoderVersion,
            resetSolid = !entry.isSolid,
            archiveIsSolid = entry.archiveIsSolid,
          )
        }

      val cleanup = Closeable {
        try {
          rawSegmented.close()
        } finally {
          ownedLease?.close()
        }
      }

      val result =
        if (verifyChecksum) {
          Rar5VerifyingInputStream(
            source = unpackedStream,
            expectedCrc32Le = entry.expectedCrc32Le,
            expectedBlake2sp = entry.expectedBlake2sp,
            unsupportedHashType = entry.unsupportedHashType,
            hashKey = entry.hashKey,
            expectedSize = if (entry.unknownUnpackedSize) -1L else entry.unpackedSize,
            isEncrypted = entry.isEncrypted,
            passwordSupplied = passwordSupplied,
            passwordAuthenticated = entry.passwordAuthenticated,
            archivePath = archivePath,
            targetInnerPath = entry.safePath ?: entry.rawName,
            onClose = cleanup,
          )
        } else {
          object : FilterInputStream(unpackedStream) {
            override fun close() {
              try {
                super.close()
              } finally {
                cleanup.close()
              }
            }
          }
        }
      ok = true
      return result
    } finally {
      if (!ok) {
        runCatching { rawSegmented.close() }
        ownedLease?.close()
      }
    }
  }

  // ---------------------------------------------------------------- public helpers for
  // ZipFileSystem & FileOperations

  /** Returns true if [file] has encrypted headers or at least one encrypted file entry. */
  fun isArchiveEncrypted(file: File, archivePath: String = file.path): Boolean {
    return try {
      val cat = parseCatalog(file, archivePath, password = null, deriveFileKeys = false)
      cat.headerEncrypted || cat.entries.any { it.isSafe && !it.isDir && it.isEncrypted }
    } catch (_: ZipPasswordRequiredException) {
      true
    }
  }

  /**
   * Returns the first encrypted inner path matching [accept], or null if header-encrypted / none.
   */
  fun firstEncryptedInnerPath(
    file: File,
    password: String? = null,
    accept: (String) -> Boolean = { true },
  ): String? {
    return try {
      val cat = parseCatalog(file, file.path, password = password, deriveFileKeys = false)
      cat.entries
        .firstOrNull {
          it.isSafe && it.safePath != null && !it.isDir && it.isEncrypted && accept(it.safePath)
        }
        ?.safePath
    } catch (_: ZipPasswordRequiredException) {
      null
    }
  }

  /**
   * Verifies [password] against [file] (checking `PwCheck`, header CRC, and/or entry decompression
   * & CRC/BLAKE2sp).
   */
  fun verifyPassword(
    file: File,
    archivePath: String,
    password: String,
    targetInnerPath: String? = null,
  ) {
    if (Rar4Archive.isRar4File(file, allowSfxScan = true)) {
      Rar4Archive.verifyPassword(file, archivePath, password, targetInnerPath)
      return
    }
    val cat =
      parseCatalog(
        rawFile = file,
        archivePath = archivePath,
        password = password,
        deriveFileKeys = true,
        targetKeyInnerPath = targetInnerPath,
      )
    try {
      val targetPrefix = targetInnerPath?.let { "$it/" }
      val candidates =
        cat.entries.filter { e ->
          e.isSafe &&
            e.safePath != null &&
            !e.isDir &&
            e.redirectCopyTarget == null &&
            e.isEncrypted &&
            (targetInnerPath == null ||
              e.safePath == targetInnerPath ||
              (targetPrefix != null && e.safePath.startsWith(targetPrefix)))
        }
      val chosen =
        candidates.firstOrNull { !it.isSolid && it.unpackedSize in 0..MAX_VERIFY_DECRYPT_BYTES }
          ?: candidates.firstOrNull { !it.isSolid }
          ?: candidates.firstOrNull()
          ?: return

      // If header CRC or PwCheck already authenticated the password, avoid costly solid replay on
      // large files.
      val hasPwCheck = chosen.passwordAuthenticated || cat.headerEncrypted
      if (hasPwCheck && (chosen.isSolid || chosen.unpackedSize > MAX_VERIFY_DECRYPT_BYTES)) {
        return
      }
      openSingleEntry(file, archivePath, chosen.safePath!!, password).use { inp ->
        val buf = ByteArray(16 * 1024)
        var read = 0L
        val cap =
          if (chosen.unpackedSize in 0..MAX_VERIFY_DECRYPT_BYTES) Long.MAX_VALUE
          else MAX_VERIFY_DECRYPT_BYTES
        while (read < cap) {
          if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
          val n = inp.read(buf, 0, minOf(buf.size.toLong(), cap - read).toInt())
          if (n < 0) break
          read += n
        }
      }
    } finally {
      cat.wipeSecrets()
    }
  }

  /**
   * Opens a single entry [innerSafePath] for random-access reading (`ZipFileSystem.openInput`).
   * Resolves `FSREDIR_FILECOPY` / `FSREDIR_HARDLINK` redirects to their target entry and replays
   * only the solid run leading up to the target when needed (with interruption checks).
   */
  fun openSingleEntry(
    file: File,
    archivePath: String,
    innerSafePath: String,
    password: String?,
  ): InputStream {
    if (Rar4Archive.isRar4File(file, allowSfxScan = true)) {
      return Rar4Archive.openSingleEntry(file, archivePath, innerSafePath, password)
    }
    val cat =
      parseCatalog(
        rawFile = file,
        archivePath = archivePath,
        password = password,
        deriveFileKeys = true,
        targetKeyInnerPath = innerSafePath,
      )
    var resolvedPath = innerSafePath
    var hops = 0
    var targetIdx = -1
    while (hops < MAX_REDIRECT_HOPS) {
      targetIdx = cat.entries.indexOfFirst { it.isSafe && !it.isDir && it.safePath == resolvedPath }
      if (targetIdx < 0) {
        throw IOException("${FsPath.name(innerSafePath)} is missing from the archive")
      }
      val nextTarget = cat.entries[targetIdx].redirectCopyTarget ?: break
      resolvedPath = nextTarget
      hops++
    }
    val target = cat.entries[targetIdx]
    if (target.redirectCopyTarget != null) {
      throw IOException("Circular file reference in RAR5 archive: $innerSafePath")
    }

    // If redirect jumped to a different encrypted file, ensure keys for the resolved target are
    // derived.
    val resolvedCat =
      try {
        if (
          resolvedPath != innerSafePath &&
            target.encSpecFirst != null &&
            target.segments.firstOrNull()?.aesKey == null
        ) {
          parseCatalog(
            file,
            archivePath,
            password,
            deriveFileKeys = true,
            targetKeyInnerPath = resolvedPath,
          )
        } else {
          cat
        }
      } catch (t: Throwable) {
        cat.wipeSecrets()
        throw t
      }
    if (resolvedCat !== cat) cat.wipeSecrets()
    val finalIdx =
      resolvedCat.entries.indexOfFirst { it.isSafe && !it.isDir && it.safePath == resolvedPath }
    val finalTarget = resolvedCat.entries[finalIdx]

    var transferredOwnership = false
    var lease: ArchiveMemoryBudget.Lease? = null
    val decompressor = Rar5Decompressor()
    try {
      var startIdx = finalIdx
      if (finalTarget.isSolid && finalTarget.method != 0) {
        var skipBytes = 0L
        while (startIdx > 0) {
          val cur = resolvedCat.entries[startIdx]
          if (!cur.isSolid && cur.method != 0) break
          startIdx--
          val prev = resolvedCat.entries[startIdx]
          if (!prev.isDir && prev.method != 0 && prev.redirectCopyTarget == null) {
            val declared = prev.unpackedSize.coerceAtLeast(0L)
            if (!prev.unknownUnpackedSize && declared > MAX_SOLID_SKIP_BYTES - skipBytes) {
              throw IOException(
                "Solid RAR5 block exceeds ${MAX_SOLID_SKIP_BYTES shr 20} MB random-access preview limit — extract the archive first",
              )
            }
            if (!prev.unknownUnpackedSize) skipBytes += declared
          }
        }
      }

      fun effectiveWindowFor(e: LogicalEntry): Long {
        if (e.isDir || e.method == 0 || e.redirectCopyTarget != null) return 0L
        val w =
          if (!e.isSolid && !e.unknownUnpackedSize && e.windowSize > e.unpackedSize) {
            e.unpackedSize
          } else {
            e.windowSize
          }
        return maxOf(w, 256L shl 10)
      }

      var maxWinNeeded = 0L
      for (idx in startIdx..finalIdx) {
        val w = effectiveWindowFor(resolvedCat.entries[idx])
        if (w > maxWinNeeded) maxWinNeeded = w
      }
      val perCap = minOf(MAX_DICTIONARY_BYTES, ArchiveMemoryBudget.maxPerDecoderBytes())
      if (maxWinNeeded > perCap) {
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
          message =
            "RAR5 dictionary requires ${maxWinNeeded ushr 20} MB (limit ${perCap ushr 20} MB)",
          detail = "${perCap ushr 20}",
        )
      }
      lease = if (maxWinNeeded > 0L) ArchiveMemoryBudget.acquire(maxWinNeeded) else null

      if (finalTarget.isSolid && finalTarget.method != 0) {
        val discard = ByteArray(64 * 1024)
        var actualSkipped = 0L
        for (idx in startIdx until finalIdx) {
          val pre = resolvedCat.entries[idx]
          if (pre.isDir || pre.method == 0 || pre.redirectCopyTarget != null) continue
          openDecodedEntryStream(
              entry = pre,
              decompressor = decompressor,
              archivePath = archivePath,
              passwordSupplied = password != null,
              verifyChecksum = false,
              existingBudgetLease = lease,
            )
            .use { preStream ->
              while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
                val n = preStream.read(discard)
                if (n < 0) break
                actualSkipped += n
                if (actualSkipped > MAX_SOLID_SKIP_BYTES) {
                  throw IOException(
                    "Solid RAR5 block exceeds ${MAX_SOLID_SKIP_BYTES shr 20} MB random-access preview limit — extract the archive first",
                  )
                }
              }
            }
        }
      }

      val stream =
        openDecodedEntryStream(
          entry = finalTarget,
          decompressor = decompressor,
          archivePath = archivePath,
          passwordSupplied = password != null,
          verifyChecksum = true,
          existingBudgetLease = lease,
        )
      transferredOwnership = true
      return object : FilterInputStream(stream) {
        override fun close() {
          try {
            super.close()
          } finally {
            decompressor.close()
            lease?.close()
            resolvedCat.wipeSecrets()
          }
        }
      }
    } finally {
      if (!transferredOwnership) {
        decompressor.close()
        lease?.close()
        resolvedCat.wipeSecrets()
      }
    }
  }

  private enum class VolumeMultiState {
    SINGLE,
    PLAIN_MULTIVOL,
    HEADER_ENCRYPTED,
  }

  private fun inspectMultiVolumeState(file: File): VolumeMultiState =
    try {
      RandomAccessFile(file, "r").use { raf ->
        val start = findRar5HeaderStart(raf, file.name, allowSfxScan = true)
        raf.seek(start)
        val hdr = readBlockHeader(raf, null, file.path, passwordSupplied = false)
        when (hdr.type) {
          BLOCK_ARC -> {
            val arcFlags = hdr.body.readVint()
            if ((arcFlags and ARC_MULTIVOL) != 0L) VolumeMultiState.PLAIN_MULTIVOL
            else VolumeMultiState.SINGLE
          }
          BLOCK_ENCRYPT -> VolumeMultiState.HEADER_ENCRYPTED
          else -> VolumeMultiState.SINGLE
        }
      }
    } catch (_: Exception) {
      VolumeMultiState.SINGLE
    }

  /** Total byte size across all resolved volumes of [rawFile]. */
  fun totalVolumeBytes(rawFile: File): Long {
    if (Rar4Archive.isRar4File(rawFile, allowSfxScan = true)) {
      return Rar4Archive.totalVolumeBytes(rawFile)
    }
    val first = resolveFirstVolumeFile(rawFile)
    var total = first.length().coerceAtLeast(0L)
    val multiState = inspectMultiVolumeState(first)
    if (multiState == VolumeMultiState.SINGLE) return total
    var cur = first
    var preferOld = false
    var count = 1
    while (count < MAX_VOLUMES) {
      val nextPair = runCatching { locateNextVolume(cur, preferOld) }.getOrNull() ?: break
      val nextFile = nextPair.first
      if (nextFile == cur || !FileInfo.isRegularFileNoFollow(nextFile.path)) break
      if (multiState == VolumeMultiState.HEADER_ENCRYPTED && !isHeaderEncryptedRar5Volume(nextFile))
        break
      total =
        if (Long.MAX_VALUE - total < nextFile.length()) Long.MAX_VALUE
        else total + nextFile.length()
      cur = nextFile
      preferOld = nextPair.second
      count++
    }
    return total
  }

  /** Quick Look summary of a local RAR5 archive (single or multi-volume). */
  fun summary(f: File, password: String? = null, maxListed: Int = 3000): ZipSummary {
    return try {
      val cat = parseCatalog(f, f.path, password = password, deriveFileKeys = false)
      val listed = ArrayList<Triple<String, Long, Boolean>>()
      var bytes = 0L
      var encrypted = cat.headerEncrypted
      var safeCount = 0
      for (e in cat.entries) {
        if (!e.isSafe) continue
        safeCount++
        if (!e.isDir && e.isEncrypted) encrypted = true
        val s = e.unpackedSize.coerceAtLeast(0L)
        bytes = if (Long.MAX_VALUE - bytes < s) Long.MAX_VALUE else bytes + s
        if (listed.size < maxListed) listed += Triple(e.rawName, s, e.isDir)
      }
      ZipSummary(listed, safeCount, bytes, encrypted = encrypted)
    } catch (e: ZipPasswordRequiredException) {
      if (password == null) {
        ZipSummary(emptyList(), 0, 0L, encrypted = true)
      } else {
        throw e
      }
    }
  }
}
