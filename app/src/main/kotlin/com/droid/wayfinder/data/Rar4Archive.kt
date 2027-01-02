// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0
//
// Clean-room Kotlin legacy RAR (RAR 2.0–4.x / RAR4) container parser, multi-volume resolver
// (.partN.rar and classic .rar/.r00/.s00), Unicode filename decoder, and RAR3 AES-128-CBC /
// SHA-1 KDF decryption engine.

package com.droid.wayfinder.data

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.Calendar
import java.util.LinkedHashMap
import java.util.TimeZone
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin legacy RAR (RAR 2.0–4.x, signature `Rar!\x1A\x07\x00`) container parser, multi-volume
 * stitcher, password verifier, and entry stream reader.
 */
object Rar4Archive {
  internal val RAR4_MAGIC = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)
  internal val RAR5_MAGIC = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00)

  private const val MAX_SFX_PREFIX_BYTES = 1 shl 20 // 1 MiB bounded SFX scan
  private const val MAX_HEADER_BYTES = 2 shl 20
  private const val MAX_VOLUMES = 4096
  private const val MAX_SOLID_SKIP_BYTES = 256L shl 20
  private const val MAX_VERIFY_DECRYPT_BYTES = 4L shl 20
  private const val MAX_KDF_DERIVATIONS_PER_PARSE = 8
  private const val MAX_DICTIONARY_BYTES = 4L shl 20 // RAR3/4 max sliding window is 4 MiB

  // Block types
  private const val BLOCK_MARK = 0x72
  private const val BLOCK_MAIN = 0x73
  private const val BLOCK_FILE = 0x74
  private const val BLOCK_OLD_COMMENT = 0x75
  private const val BLOCK_OLD_AUTH = 0x76
  private const val BLOCK_OLD_SUB = 0x77
  private const val BLOCK_OLD_RECOVERY = 0x78
  private const val BLOCK_OLD_AUTH2 = 0x79
  private const val BLOCK_SUB = 0x7A
  private const val BLOCK_ENDARC = 0x7B

  // Common block flags
  private const val FLAG_LONG_BLOCK = 0x8000

  // Main archive header flags (BLOCK_MAIN)
  private const val MHD_VOLUME = 0x0001
  private const val MHD_SOLID = 0x0008
  private const val MHD_NEWNUMBERING = 0x0010
  private const val MHD_PASSWORD = 0x0080
  private const val MHD_FIRSTVOLUME = 0x0100

  // File header flags (BLOCK_FILE)
  private const val LHD_SPLIT_BEFORE = 0x0001
  private const val LHD_SPLIT_AFTER = 0x0002
  private const val LHD_PASSWORD = 0x0004
  private const val LHD_SOLID = 0x0010
  private const val LHD_WINDOWMASK = 0x00E0
  private const val LHD_DIRECTORY = 0x00E0
  private const val LHD_LARGE = 0x0100
  private const val LHD_UNICODE = 0x0200
  private const val LHD_SALT = 0x0400
  private const val LHD_EXTTIME = 0x1000

  // End-of-archive flags (BLOCK_ENDARC)
  private const val EARC_NEXT_VOLUME = 0x0001

  // Host OS identifiers
  private const val HOST_MSDOS = 0
  private const val HOST_OS2 = 1
  private const val HOST_WIN32 = 2
  private const val HOST_UNIX = 3
  private const val HOST_MACOS = 4
  private const val HOST_BEOS = 5

  // Compression methods
  private const val METHOD_STORE = 0x30
  private const val METHOD_FASTEST = 0x31
  private const val METHOD_BEST = 0x35

  private const val CATALOG_CACHE_MAX = 6
  private const val SESSION_KEY_CACHE_MAX = 16

  private val PART_N_REGEX = Regex("""^(.*)\.part(\d+)\.rar$""", RegexOption.IGNORE_CASE)
  private val OLD_VOL_REGEX = Regex("""^(.*)\.([r-z])(\d\d)$""", RegexOption.IGNORE_CASE)

  private data class CatalogCacheKey(val path: String, val length: Long, val modified: Long)

  private val catalogCache =
    object :
      LinkedHashMap<CatalogCacheKey, Rar5Archive.ParsedCatalog>(
        CATALOG_CACHE_MAX + 1,
        0.75f,
        true,
      ) {
      override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<CatalogCacheKey, Rar5Archive.ParsedCatalog>?,
      ): Boolean = size > CATALOG_CACHE_MAX
    }

  private data class KeyCacheKey(
    val archivePath: String,
    val stamp: Long,
    val pwSaltDigestHex: String,
  )

  internal class Rar3Keys(
    val aesKey: ByteArray,
    val aesIv: ByteArray,
  ) {
    fun copy(): Rar3Keys = Rar3Keys(aesKey.copyOf(), aesIv.copyOf())

    fun wipe() {
      aesKey.fill(0)
      aesIv.fill(0)
    }
  }

  private val sessionKeyCache =
    object : LinkedHashMap<KeyCacheKey, Rar3Keys>(SESSION_KEY_CACHE_MAX + 1, 0.75f, true) {
      override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<KeyCacheKey, Rar3Keys>?,
      ): Boolean {
        if (size > SESSION_KEY_CACHE_MAX) {
          eldest?.value?.wipe()
          return true
        }
        return false
      }
    }

  private fun canonicalArchiveKey(archivePath: String, resolvedFirstVolume: File? = null): String {
    if (!FsPath.isLocal(archivePath)) return FsPath.normalize(archivePath)
    val target =
      resolvedFirstVolume
        ?: run {
          val f = File(archivePath)
          if (FileInfo.isRegularFileNoFollow(f.path) || f.isFile) resolveFirstVolumeFile(f) else f
        }
    return runCatching { target.canonicalPath }.getOrDefault(FsPath.normalize(target.path))
  }

  /**
   * Clears cached RAR4 AES-128 derived keys (for one archive or all archives) and wipes key
   * material.
   */
  fun clearDerivedKeys(archivePath: String? = null) {
    synchronized(sessionKeyCache) {
      if (archivePath == null) {
        sessionKeyCache.values.forEach { it.wipe() }
        sessionKeyCache.clear()
      } else {
        val norm = FsPath.normalize(archivePath)
        val canonical = canonicalArchiveKey(archivePath)
        val it = sessionKeyCache.entries.iterator()
        while (it.hasNext()) {
          val e = it.next()
          if (e.key.archivePath == norm || e.key.archivePath == canonical) {
            e.value.wipe()
            it.remove()
          }
        }
      }
    }
  }

  // ---------------------------------------------------------------- SHA-1 (snapshot-capable) &
  // RAR3 KDF

  /**
   * Compact pure-Kotlin FIPS 180-4 SHA-1 supporting zero-allocation state snapshots for RAR3's
   * 262,144-round key derivation (which samples intermediate SHA-1 state every 16,384 rounds for
   * the IV).
   */
  internal class Sha1State {
    private var h0 = 0x67452301
    private var h1 = 0xEFCDAB89.toInt()
    private var h2 = 0x98BADCFE.toInt()
    private var h3 = 0x10325476
    private var h4 = 0xC3D2E1F0.toInt()
    private val block = ByteArray(64)
    private var blockLen = 0
    private var totalBytes = 0L
    private val w = IntArray(80)

    fun update(data: ByteArray, offset: Int = 0, length: Int = data.size) {
      var pos = offset
      var rem = length
      totalBytes += rem.toLong()
      if (blockLen > 0) {
        val take = minOf(64 - blockLen, rem)
        System.arraycopy(data, pos, block, blockLen, take)
        blockLen += take
        pos += take
        rem -= take
        if (blockLen == 64) {
          compress(block, 0)
          blockLen = 0
        }
      }
      while (rem >= 64) {
        compress(data, pos)
        pos += 64
        rem -= 64
      }
      if (rem > 0) {
        System.arraycopy(data, pos, block, 0, rem)
        blockLen = rem
      }
    }

    fun update3(b0: Int, b1: Int, b2: Int) {
      totalBytes += 3L
      block[blockLen++] = b0.toByte()
      if (blockLen == 64) {
        compress(block, 0)
        blockLen = 0
      }
      block[blockLen++] = b1.toByte()
      if (blockLen == 64) {
        compress(block, 0)
        blockLen = 0
      }
      block[blockLen++] = b2.toByte()
      if (blockLen == 64) {
        compress(block, 0)
        blockLen = 0
      }
    }

    /** Computes the 20-byte SHA-1 digest of data fed so far WITHOUT mutating running state. */
    fun snapshotDigest(out: ByteArray = ByteArray(20)): ByteArray {
      val savedH0 = h0
      val savedH1 = h1
      val savedH2 = h2
      val savedH3 = h3
      val savedH4 = h4
      val pad = ByteArray(128)
      System.arraycopy(block, 0, pad, 0, blockLen)
      var p = blockLen
      pad[p++] = 0x80.toByte()
      val padEnd = if (p <= 56) 56 else 120
      val totalBits = totalBytes shl 3
      pad[padEnd] = (totalBits ushr 56).toByte()
      pad[padEnd + 1] = (totalBits ushr 48).toByte()
      pad[padEnd + 2] = (totalBits ushr 40).toByte()
      pad[padEnd + 3] = (totalBits ushr 32).toByte()
      pad[padEnd + 4] = (totalBits ushr 24).toByte()
      pad[padEnd + 5] = (totalBits ushr 16).toByte()
      pad[padEnd + 6] = (totalBits ushr 8).toByte()
      pad[padEnd + 7] = totalBits.toByte()
      compress(pad, 0)
      if (padEnd == 120) compress(pad, 64)

      writeBeInt(out, 0, h0)
      writeBeInt(out, 4, h1)
      writeBeInt(out, 8, h2)
      writeBeInt(out, 12, h3)
      writeBeInt(out, 16, h4)

      h0 = savedH0
      h1 = savedH1
      h2 = savedH2
      h3 = savedH3
      h4 = savedH4
      return out
    }

    private fun writeBeInt(dst: ByteArray, off: Int, v: Int) {
      dst[off] = (v ushr 24).toByte()
      dst[off + 1] = (v ushr 16).toByte()
      dst[off + 2] = (v ushr 8).toByte()
      dst[off + 3] = v.toByte()
    }

    private fun compress(src: ByteArray, off: Int) {
      val w = this.w
      for (i in 0 until 16) {
        val j = off + (i shl 2)
        w[i] =
          ((src[j].toInt() and 0xFF) shl 24) or
            ((src[j + 1].toInt() and 0xFF) shl 16) or
            ((src[j + 2].toInt() and 0xFF) shl 8) or
            (src[j + 3].toInt() and 0xFF)
      }
      for (i in 16 until 80) {
        val x = w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16]
        w[i] = (x shl 1) or (x ushr 31)
      }
      var a = h0
      var b = h1
      var c = h2
      var d = h3
      var e = h4
      for (i in 0 until 80) {
        val f: Int
        val k: Int
        when {
          i < 20 -> {
            f = (b and c) or (b.inv() and d)
            k = 0x5A827999
          }
          i < 40 -> {
            f = b xor c xor d
            k = 0x6ED9EBA1
          }
          i < 60 -> {
            f = (b and c) or (b and d) or (c and d)
            k = 0x8F1BBCDC.toInt()
          }
          else -> {
            f = b xor c xor d
            k = 0xCA62C1D6.toInt()
          }
        }
        val temp = ((a shl 5) or (a ushr 27)) + f + e + k + w[i]
        e = d
        d = c
        c = (b shl 30) or (b ushr 2)
        b = a
        a = temp
      }
      h0 += a
      h1 += b
      h2 += c
      h3 += d
      h4 += e
    }
  }

  /** Derives the 16-byte AES-128 key and 16-byte CBC IV for RAR 3.x / 4.x (`unpVer >= 29`). */
  internal fun deriveRar3Keys(password: String, salt: ByteArray): Rar3Keys {
    val pwRaw = password.toByteArray(Charsets.UTF_16LE)
    val pwLen = minOf(pwRaw.size, 254) // RAR3 limits password to 127 UTF-16 code units
    val rawBuf = ByteArray(pwLen + salt.size)
    System.arraycopy(pwRaw, 0, rawBuf, 0, pwLen)
    System.arraycopy(salt, 0, rawBuf, pwLen, salt.size)
    pwRaw.fill(0)

    try {
      val sha = Sha1State()
      val iv = ByteArray(16)
      val snap = ByteArray(20)
      val rounds = 0x40000 // 262,144 iterations
      for (i in 0 until rounds) {
        if ((i and 0xFFF) == 0 && Thread.currentThread().isInterrupted) {
          throw InterruptedIOException("Cancelled")
        }
        sha.update(rawBuf, 0, rawBuf.size)
        sha.update3(i and 0xFF, (i ushr 8) and 0xFF, (i ushr 16) and 0xFF)
        if ((i and 0x3FFF) == 0) {
          sha.snapshotDigest(snap)
          // Byte 19 of big-endian SHA-1 digest = LSB of H4.
          iv[i ushr 14] = snap[19]
        }
      }
      sha.snapshotDigest(snap)
      val key = ByteArray(16)
      for (w in 0 until 4) {
        val base = w shl 2
        key[base] = snap[base + 3]
        key[base + 1] = snap[base + 2]
        key[base + 2] = snap[base + 1]
        key[base + 3] = snap[base]
      }
      snap.fill(0)
      return Rar3Keys(key, iv)
    } finally {
      rawBuf.fill(0)
    }
  }

  private fun deriveKeysCached(
    archiveKey: String,
    stamp: Long,
    password: String,
    salt: ByteArray,
    derivationCounter: IntArray,
  ): Rar3Keys {
    val pwBytes = password.toByteArray(Charsets.UTF_8)
    val digestHex =
      try {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update(salt)
        md.update(0.toByte())
        md.update(pwBytes)
        md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
      } finally {
        pwBytes.fill(0)
      }
    val cacheKey = KeyCacheKey(archiveKey, stamp, digestHex)
    synchronized(sessionKeyCache) {
      sessionKeyCache[cacheKey]?.let {
        return it.copy()
      }
    }
    if (++derivationCounter[0] > MAX_KDF_DERIVATIONS_PER_PARSE) {
      throw ArchiveErrorException(
        kind = ArchiveErrorKind.ARCHIVE_KDF_LIMIT,
        message =
          "RAR archive exceeds maximum encryption key derivations ($MAX_KDF_DERIVATIONS_PER_PARSE)",
        detail = MAX_KDF_DERIVATIONS_PER_PARSE.toString(),
      )
    }
    val derived = deriveRar3Keys(password, salt)
    synchronized(sessionKeyCache) {
      sessionKeyCache[cacheKey]?.wipe()
      sessionKeyCache[cacheKey] = derived.copy()
    }
    return derived
  }

  // ---------------------------------------------------------------- Signature & multi-volume
  // resolution

  /**
   * Locates the byte offset of the 7-byte RAR4 signature (`Rar!\x1A\x07\x00`), checking offset 0
   * first and scanning up to 1 MiB when [allowSfxScan] is true (SFX archives). Returns `-1L` if
   * absent.
   */
  fun findRar4HeaderStart(file: File, allowSfxScan: Boolean = true): Long {
    val len = file.length()
    if (len < RAR4_MAGIC.size) return -1L
    RandomAccessFile(file, "r").use { raf ->
      val head = ByteArray(minOf(len, 8L).toInt())
      raf.readFully(head)
      if (head.size >= 8 && matchesAt(head, 0, RAR5_MAGIC)) return -1L
      if (matchesAt(head, 0, RAR4_MAGIC)) return 0L
      if (!allowSfxScan) return -1L

      val maxScan = minOf(len, MAX_SFX_PREFIX_BYTES.toLong()).toInt()
      val buf = ByteArray(maxScan)
      raf.seek(0L)
      raf.readFully(buf)
      var i = 1
      val limit = maxScan - RAR4_MAGIC.size
      while (i <= limit) {
        if (buf[i] == 0x52.toByte() && buf[i + 1] == 0x61.toByte() && buf[i + 2] == 0x72.toByte()) {
          if (i + 8 <= maxScan && matchesAt(buf, i, RAR5_MAGIC)) return -1L
          if (matchesAt(buf, i, RAR4_MAGIC)) return i.toLong()
        }
        i++
      }
      return -1L
    }
  }

  /** True when [file] starts with (or contains as SFX) a valid legacy RAR4 signature. */
  fun isRar4File(file: File, allowSfxScan: Boolean = true): Boolean =
    findRar4HeaderStart(file, allowSfxScan) >= 0L

  private fun matchesAt(buf: ByteArray, offset: Int, target: ByteArray): Boolean {
    if (offset + target.size > buf.size) return false
    for (i in target.indices) {
      if (buf[offset + i] != target[i]) return false
    }
    return true
  }

  private data class MainHeaderInfo(
    val isVolume: Boolean,
    val isSolid: Boolean,
    val useNewNumbering: Boolean,
    val isHeaderEncrypted: Boolean,
    val isFirstVolume: Boolean,
    val headerEndOffset: Long,
  )

  private fun readMainHeaderInfo(file: File, allowSfxScan: Boolean): MainHeaderInfo? {
    val sigOff = findRar4HeaderStart(file, allowSfxScan)
    if (sigOff < 0L) return null
    val fileLen = file.length()
    val mainOff = sigOff + RAR4_MAGIC.size
    if (mainOff + 7 > fileLen) return null
    RandomAccessFile(file, "r").use { raf ->
      raf.seek(mainOff)
      val hdr = ByteArray(7)
      raf.readFully(hdr)
      val crc = le16(hdr, 0)
      val type = hdr[2].toInt() and 0xFF
      val flags = le16(hdr, 3)
      val size = le16(hdr, 5)
      if (type != BLOCK_MAIN || size < 7 || mainOff + size > fileLen) return null
      val full = ByteArray(size)
      System.arraycopy(hdr, 0, full, 0, 7)
      if (size > 7) raf.readFully(full, 7, size - 7)
      val calcCrc = (CRC32().apply { update(full, 2, size - 2) }.value and 0xFFFFL).toInt()
      if (calcCrc != crc) return null
      return MainHeaderInfo(
        isVolume = (flags and MHD_VOLUME) != 0,
        isSolid = (flags and MHD_SOLID) != 0,
        useNewNumbering = (flags and MHD_NEWNUMBERING) != 0,
        isHeaderEncrypted = (flags and MHD_PASSWORD) != 0,
        isFirstVolume = (flags and MHD_FIRSTVOLUME) != 0,
        headerEndOffset = mainOff + size,
      )
    }
  }

  /**
   * Header-verified first-volume resolution for local multi-volume RAR4 archives (supporting both
   * `.part01.rar` / `.part1.rar` and classic `.rar` + `.r00`/`.s00`). Standalone files like
   * `lecture.part2.rar` (`MHD_VOLUME == 0`) are never redirected.
   */
  fun resolveFirstVolumeFile(file: File): File {
    val parent = file.parentFile ?: return file
    val name = file.name
    val info =
      runCatching { readMainHeaderInfo(file, allowSfxScan = true) }.getOrNull() ?: return file
    if (!info.isVolume || info.isFirstVolume) return file

    PART_N_REGEX.matchEntire(name)?.let { m ->
      val stem = m.groupValues[1]
      val digits = m.groupValues[2]
      val partNum = digits.toIntOrNull() ?: return file
      if (partNum <= 1) return file
      val padded = "1".padStart(digits.length, '0')
      val candidates =
        linkedSetOf(
          File(parent, "$stem.part$padded.rar"),
          File(parent, "$stem.part1.rar"),
          File(parent, "$stem.part01.rar"),
          File(parent, "$stem.part001.rar"),
          File(parent, "$stem.part0001.rar"),
        )
      for (cand in candidates) {
        if (FileInfo.isRegularFileNoFollow(cand.path) && cand != file) {
          val cInfo = runCatching { readMainHeaderInfo(cand, allowSfxScan = true) }.getOrNull()
          if (cInfo != null && cInfo.isVolume) return cand
        }
      }
      return file
    }

    OLD_VOL_REGEX.matchEntire(name)?.let { m ->
      val stem = m.groupValues[1]
      val cand = File(parent, "$stem.rar")
      if (FileInfo.isRegularFileNoFollow(cand.path) && cand != file) {
        val cInfo = runCatching { readMainHeaderInfo(cand, allowSfxScan = true) }.getOrNull()
        if (cInfo != null && cInfo.isVolume) return cand
      }
    }
    return file
  }

  internal fun nextVolumeFile(current: File, useNewNumbering: Boolean): File? {
    val parent = current.parentFile ?: return null
    val name = current.name

    PART_N_REGEX.matchEntire(name)?.let { m ->
      val stem = m.groupValues[1]
      val digits = m.groupValues[2]
      val next = (digits.toIntOrNull() ?: return null) + 1
      val nextStr = next.toString().padStart(digits.length, '0')
      val direct = File(parent, "$stem.part$nextStr.rar")
      if (FileInfo.isRegularFileNoFollow(direct.path)) return direct
      // Fallback for unpadded rollover (e.g. part9.rar -> part10.rar)
      val unpadded = File(parent, "$stem.part$next.rar")
      return unpadded.takeIf { FileInfo.isRegularFileNoFollow(it.path) }
    }

    if (!useNewNumbering) {
      OLD_VOL_REGEX.matchEntire(name)?.let { m ->
        val stem = m.groupValues[1]
        val letter = m.groupValues[2][0]
        val num = m.groupValues[3].toIntOrNull() ?: return null
        val isUpper = letter.isUpperCase()
        val nextNum = if (num < 99) num + 1 else 0
        val nextLetter = if (num < 99) letter else (letter + 1)
        if (nextLetter.lowercaseChar() > 'z') return null
        val ext =
          "${if (isUpper) nextLetter.uppercaseChar() else nextLetter.lowercaseChar()}${nextNum.toString().padStart(2, '0')}"
        return File(parent, "$stem.$ext").takeIf { FileInfo.isRegularFileNoFollow(it.path) }
      }
      if (name.endsWith(".rar", ignoreCase = true)) {
        val stem = name.dropLast(4)
        val upper = name.endsWith(".RAR")
        return File(parent, "$stem.${if (upper) "R00" else "r00"}").takeIf {
          FileInfo.isRegularFileNoFollow(it.path)
        } ?: File(parent, "$stem.r00").takeIf { FileInfo.isRegularFileNoFollow(it.path) }
      }
    }
    return null
  }

  /** Returns combined size of all volumes belonging to a local RAR4 archive. */
  fun totalVolumeBytes(file: File): Long {
    val first = resolveFirstVolumeFile(file)
    val info =
      runCatching { readMainHeaderInfo(first, allowSfxScan = true) }.getOrNull()
        ?: return first.length()
    if (!info.isVolume) return first.length()
    var total = first.length()
    var cur = first
    val seen = HashSet<String>().apply { add(cur.path) }
    repeat(MAX_VOLUMES) {
      val next = nextVolumeFile(cur, info.useNewNumbering) ?: return total
      if (!seen.add(next.path)) return total
      total += next.length()
      cur = next
    }
    return total
  }

  // ---------------------------------------------------------------- Filename & timestamp decoding

  /**
   * Decodes a RAR4 filename entry (handling `LHD_UNICODE` custom compressed UTF-16LE encoding as
   * well as UTF-8 / Windows-1252 fallback).
   */
  internal fun decodeRar4Filename(raw: ByteArray, isUnicode: Boolean): String {
    if (raw.isEmpty()) return ""
    if (!isUnicode) {
      return decodeUtf8OrFallback(raw)
    }
    val nulIdx = raw.indexOf(0.toByte())
    if (nulIdx < 0) {
      return decodeUtf8OrFallback(raw)
    }
    val ascii = raw.copyOfRange(0, nulIdx)
    val enc = raw.copyOfRange(nulIdx + 1, raw.size)
    if (enc.isEmpty()) return decodeUtf8OrFallback(ascii)

    return try {
      val sb = StringBuilder(ascii.size + 16)
      var encPos = 0
      val highByte = enc[encPos++].toInt() and 0xFF
      var flags = 0
      var flagBits = 0
      var namePos = 0
      while (encPos < enc.size) {
        if (flagBits == 0) {
          flags = enc[encPos++].toInt() and 0xFF
          flagBits = 8
        }
        val mode = (flags ushr 6) and 0x03
        flags = (flags shl 2) and 0xFF
        flagBits -= 2
        when (mode) {
          0 -> {
            if (encPos >= enc.size) break
            sb.append((enc[encPos++].toInt() and 0xFF).toChar())
          }
          1 -> {
            if (encPos >= enc.size) break
            sb.append(((highByte shl 8) or (enc[encPos++].toInt() and 0xFF)).toChar())
          }
          2 -> {
            if (encPos + 1 >= enc.size) break
            val lo = enc[encPos++].toInt() and 0xFF
            val hi = enc[encPos++].toInt() and 0xFF
            sb.append(((hi shl 8) or lo).toChar())
          }
          3 -> {
            if (encPos >= enc.size) break
            val lenByte = enc[encPos++].toInt() and 0xFF
            if ((lenByte and 0x80) != 0) {
              if (encPos >= enc.size) break
              val correction = enc[encPos++].toInt() and 0xFF
              val count = (lenByte and 0x7F) + 2
              repeat(count) {
                if (namePos < ascii.size) {
                  val lo = ((ascii[namePos++].toInt() and 0xFF) + correction) and 0xFF
                  sb.append(((highByte shl 8) or lo).toChar())
                }
              }
            } else {
              val count = lenByte + 2
              repeat(count) {
                if (namePos < ascii.size) {
                  sb.append((ascii[namePos++].toInt() and 0xFF).toChar())
                }
              }
            }
          }
        }
      }
      if (sb.isNotEmpty()) sb.toString() else decodeUtf8OrFallback(ascii)
    } catch (_: Exception) {
      decodeUtf8OrFallback(ascii)
    }
  }

  private fun decodeUtf8OrFallback(bytes: ByteArray): String {
    val decoder =
      Charsets.UTF_8.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
    return try {
      decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) {
      String(bytes, Charset.forName("windows-1252"))
    }
  }

  private fun decodeDosTimeMs(dosTime: Long): Long {
    if (dosTime == 0L) return 0L
    val sec = ((dosTime and 0x1FL) * 2L).toInt().coerceIn(0, 59)
    val min = ((dosTime ushr 5) and 0x3FL).toInt().coerceIn(0, 59)
    val hr = ((dosTime ushr 11) and 0x1FL).toInt().coerceIn(0, 23)
    val day = ((dosTime ushr 16) and 0x1FL).toInt().coerceIn(1, 31)
    val month = (((dosTime ushr 21) and 0x0FL).toInt() - 1).coerceIn(0, 11)
    val year = (((dosTime ushr 25) and 0x7FL).toInt() + 1980).coerceIn(1980, 2107)
    return Calendar.getInstance(TimeZone.getDefault())
      .apply {
        clear()
        set(year, month, day, hr, min, sec)
      }
      .timeInMillis
  }

  // ---------------------------------------------------------------- Catalog parsing

  private class MutableLogicalEntry(
    val rawName: String,
    val safePath: String?,
    val isSafe: Boolean,
    val isSkippedLink: Boolean,
    val hasTraversal: Boolean,
    val isDir: Boolean,
    var unpackedSize: Long,
    var modifiedMs: Long,
    val isEncrypted: Boolean,
    var passwordAuthenticated: Boolean,
    val isSolid: Boolean,
    val archiveIsSolid: Boolean,
    val method: Int,
    val unpVer: Int,
    val windowSize: Long,
    var expectedCrc32Le: ByteArray?,
    val segments: MutableList<Rar5Archive.DataSegment>,
  )

  private fun readBlockHeader(
    raf: RandomAccessFile,
    fileLen: Long,
    headerEncrypted: Boolean,
    archivePath: String,
    archiveKey: String,
    stamp: Long,
    password: String?,
    derivationCounter: IntArray,
  ): Pair<ByteArray, Long>? {
    val pos = raf.filePointer
    if (pos >= fileLen) return null
    if (!headerEncrypted) {
      if (pos + 7 > fileLen) return null
      val prefix = ByteArray(7)
      raf.readFully(prefix)
      val expectedCrc = le16(prefix, 0)
      val size = le16(prefix, 5)
      if (size < 7 || size > MAX_HEADER_BYTES || pos + size > fileLen) {
        throw IOException("Invalid RAR4 block header size ($size)")
      }
      val full = ByteArray(size)
      System.arraycopy(prefix, 0, full, 0, 7)
      if (size > 7) raf.readFully(full, 7, size - 7)
      val actualCrc = (CRC32().apply { update(full, 2, size - 2) }.value and 0xFFFFL).toInt()
      if (actualCrc != expectedCrc) {
        throw IOException("Corrupted RAR4 header (CRC mismatch)")
      }
      return full to raf.filePointer
    }

    // Encrypted RAR4 header block (`MHD_PASSWORD`): `[8-byte salt][16-byte-aligned AES-128-CBC
    // ciphertext]`
    if (pos + 24 > fileLen) return null // need 8-byte salt + at least one 16-byte AES block
    val pw =
      password
        ?: throw ZipPasswordRequiredException(archivePath = archivePath, wrongPassword = false)
    val salt = ByteArray(8)
    raf.readFully(salt)
    val keys = deriveKeysCached(archiveKey, stamp, pw, salt, derivationCounter)
    try {
      val cipher =
        Cipher.getInstance("AES/CBC/NoPadding").apply {
          init(Cipher.DECRYPT_MODE, SecretKeySpec(keys.aesKey, "AES"), IvParameterSpec(keys.aesIv))
        }
      val firstCt = ByteArray(16)
      raf.readFully(firstCt)
      val firstPt = cipher.update(firstCt) ?: ByteArray(0)
      if (firstPt.size < 7) {
        throw ZipPasswordRequiredException(archivePath = archivePath, wrongPassword = true)
      }
      val expectedCrc = le16(firstPt, 0)
      val size = le16(firstPt, 5)
      val alignedSize = ((size + 15) / 16) * 16
      if (size < 7 || alignedSize > MAX_HEADER_BYTES || pos + 8L + alignedSize > fileLen) {
        throw ZipPasswordRequiredException(archivePath = archivePath, wrongPassword = true)
      }
      val fullAligned = ByteArray(alignedSize)
      System.arraycopy(firstPt, 0, fullAligned, 0, 16)
      if (alignedSize > 16) {
        val restCt = ByteArray(alignedSize - 16)
        raf.readFully(restCt)
        val restPt = cipher.doFinal(restCt)
        System.arraycopy(restPt, 0, fullAligned, 16, restPt.size)
      }
      val full = fullAligned.copyOf(size)
      val actualCrc = (CRC32().apply { update(full, 2, size - 2) }.value and 0xFFFFL).toInt()
      if (actualCrc != expectedCrc) {
        throw ZipPasswordRequiredException(archivePath = archivePath, wrongPassword = true)
      }
      return full to (pos + 8L + alignedSize)
    } finally {
      keys.wipe()
    }
  }

  /**
   * Parses a single-volume or multi-volume legacy RAR4 archive catalog, validating block CRCs and
   * stitching split file segments across volumes.
   */
  internal fun parseCatalog(
    rawFile: File,
    archivePath: String,
    password: String?,
    deriveFileKeys: Boolean,
    targetKeyInnerPath: String? = null,
  ): Rar5Archive.ParsedCatalog {
    val firstFile = resolveFirstVolumeFile(rawFile)
    val firstStamp = firstFile.lastModified() * 31L + firstFile.length()
    val archiveKey = canonicalArchiveKey(archivePath, firstFile)
    val canUseCatalogCache = password == null && !deriveFileKeys
    val cacheKey =
      if (canUseCatalogCache)
        CatalogCacheKey(firstFile.path, firstFile.length(), firstFile.lastModified())
      else null
    if (cacheKey != null) {
      synchronized(catalogCache) {
        catalogCache[cacheKey]?.let {
          return it
        }
      }
    }

    val entries = ArrayList<MutableLogicalEntry>()
    val activeSplits = HashMap<String, MutableLogicalEntry>()
    val volumes = ArrayList<File>()
    val seenVols = HashSet<String>()
    var curFile: File? = firstFile
    var volIndex = 0
    var archiveIsSolid = false
    var archiveIsMultiVol = false
    var useNewNumbering = false
    var archiveHeaderEncrypted = false
    val derivationCounter = IntArray(1)
    var totalFileBlocksSeen = 0
    var succeeded = false

    try {
      while (curFile != null) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
        if (++volIndex > MAX_VOLUMES) throw IOException("Too many RAR4 volumes (over $MAX_VOLUMES)")
        if (!seenVols.add(curFile.path)) break
        volumes += curFile

        val sigOff = findRar4HeaderStart(curFile, allowSfxScan = volIndex == 1)
        if (sigOff < 0L) {
          throw IOException("Not a valid RAR4 volume: ${curFile.name}")
        }
        val fileLen = curFile.length()
        var sawEndArc = false
        var hasNextVolFlag = false
        var volHeaderEncrypted = false

        RandomAccessFile(curFile, "r").use { raf ->
          raf.seek(sigOff + RAR4_MAGIC.size)

          // Main archive header (0x73) is always unencrypted and immediately follows the 7-byte
          // signature.
          val (mainBytes, _) =
            readBlockHeader(
              raf = raf,
              fileLen = fileLen,
              headerEncrypted = false,
              archivePath = archivePath,
              archiveKey = archiveKey,
              stamp = firstStamp,
              password = null,
              derivationCounter = derivationCounter,
            ) ?: throw IOException("Truncated RAR4 main archive header")
          val mainType = mainBytes[2].toInt() and 0xFF
          val mainFlags = le16(mainBytes, 3)
          if (mainType == BLOCK_MAIN) {
            if (volIndex == 1) {
              archiveIsMultiVol = (mainFlags and MHD_VOLUME) != 0
              archiveIsSolid = (mainFlags and MHD_SOLID) != 0
              useNewNumbering = (mainFlags and MHD_NEWNUMBERING) != 0
              archiveHeaderEncrypted = (mainFlags and MHD_PASSWORD) != 0
            } else if (((mainFlags and MHD_PASSWORD) != 0) != archiveHeaderEncrypted) {
              throw IOException("Inconsistent RAR4 header encryption across volumes")
            }
            volHeaderEncrypted = (mainFlags and MHD_PASSWORD) != 0
            if (volHeaderEncrypted && password == null) {
              throw ZipPasswordRequiredException(archivePath = archivePath, wrongPassword = false)
            }
          } else {
            // Rare archive starting directly with a file/end block (rewind to re-parse it below).
            raf.seek(sigOff + RAR4_MAGIC.size)
          }

          while (raf.filePointer < fileLen) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
            val hdrResult =
              readBlockHeader(
                raf = raf,
                fileLen = fileLen,
                headerEncrypted = volHeaderEncrypted,
                archivePath = archivePath,
                archiveKey = archiveKey,
                stamp = firstStamp,
                password = password,
                derivationCounter = derivationCounter,
              ) ?: break
            val blk = hdrResult.first
            val dataStart = hdrResult.second
            val bType = blk[2].toInt() and 0xFF
            val bFlags = le16(blk, 3)
            val bSize = blk.size

            // Compute ADD_SIZE (data bytes immediately following the header block).
            var addSize =
              if (
                (bFlags and FLAG_LONG_BLOCK) != 0 ||
                  bType == BLOCK_FILE ||
                  bType == BLOCK_SUB ||
                  bType == BLOCK_OLD_SUB
              ) {
                if (bSize >= 11) le32(blk, 7) else 0L
              } else {
                0L
              }

            when (bType) {
              BLOCK_ENDARC -> {
                sawEndArc = true
                hasNextVolFlag = (bFlags and EARC_NEXT_VOLUME) != 0
                break
              }
              BLOCK_FILE -> {
                if (++totalFileBlocksSeen > ZipFileSystem.MAX_ENTRIES * 2) {
                  throw IOException(
                    "This RAR archive has too many entries (over ${ZipFileSystem.MAX_ENTRIES})",
                  )
                }
                if (bSize < 32) throw IOException("Truncated RAR4 file header")
                val packSizeLo = le32(blk, 7)
                val unpSizeLo = le32(blk, 11)
                val hostOs = blk[15].toInt() and 0xFF
                val fileCrc = le32(blk, 16)
                val dosTime = le32(blk, 20)
                val unpVer = blk[24].toInt() and 0xFF
                val method = blk[25].toInt() and 0xFF
                val nameSize = le16(blk, 26)
                val fileAttr = le32(blk, 28)

                var pos = 32
                var packSize = packSizeLo
                var unpSize = unpSizeLo
                if ((bFlags and LHD_LARGE) != 0) {
                  if (pos + 8 > bSize) throw IOException("Truncated RAR4 64-bit file sizes")
                  val highPack = le32(blk, pos)
                  val highUnp = le32(blk, pos + 4)
                  pos += 8
                  if (highPack > 0x7FFFFFFFL || highUnp > 0x7FFFFFFFL) {
                    throw IOException("Invalid RAR4 64-bit entry size")
                  }
                  packSize = packSizeLo or (highPack shl 32)
                  unpSize = unpSizeLo or (highUnp shl 32)
                }
                addSize = packSize

                if (pos + nameSize > bSize) throw IOException("Truncated RAR4 entry filename")
                val rawNameBytes = blk.copyOfRange(pos, pos + nameSize)
                pos += nameSize
                val rawName = decodeRar4Filename(rawNameBytes, (bFlags and LHD_UNICODE) != 0)

                var salt: ByteArray? = null
                if ((bFlags and LHD_SALT) != 0) {
                  if (pos + 8 > bSize) throw IOException("Truncated RAR4 encryption salt")
                  salt = blk.copyOfRange(pos, pos + 8)
                  pos += 8
                }

                var modifiedMs = decodeDosTimeMs(dosTime)
                if ((bFlags and LHD_EXTTIME) != 0 && pos + 2 <= bSize) {
                  val extMs = parseExtTimeMtimeMs(blk, pos, modifiedMs)
                  if (extMs > 0L) modifiedMs = extMs
                }

                val isDir =
                  (bFlags and LHD_WINDOWMASK) == LHD_DIRECTORY ||
                    (hostOs == HOST_UNIX && (fileAttr and 0xF000L) == 0x4000L) ||
                    ((hostOs == HOST_MSDOS || hostOs == HOST_WIN32 || hostOs == HOST_OS2) &&
                      (fileAttr and 0x10L) != 0L)
                val isUnixSymlink = hostOs == HOST_UNIX && (fileAttr and 0xF000L) == 0xA000L
                val isUnixSpecial =
                  hostOs == HOST_UNIX &&
                    (fileAttr and 0xF000L).let { t ->
                      t != 0L && t != 0x8000L && t != 0x4000L && t != 0xA000L
                    }
                val isWinReparse =
                  (hostOs == HOST_WIN32 || hostOs == HOST_MSDOS) && (fileAttr and 0x0400L) != 0L
                val isSkippedLink = isUnixSymlink || isWinReparse
                val isSafe = !isSkippedLink && !isUnixSpecial

                val safePath = FileInfo.safeZipEntryPath(rawName)
                val hasTraversal =
                  safePath == null && rawName.replace('\\', '/').split('/').any { it == ".." }

                val isEncrypted = (bFlags and LHD_PASSWORD) != 0
                val splitBefore = (bFlags and LHD_SPLIT_BEFORE) != 0
                val splitAfter = (bFlags and LHD_SPLIT_AFTER) != 0
                val isSolid = (bFlags and LHD_SOLID) != 0
                val winBits = (bFlags and LHD_WINDOWMASK) ushr 5
                val windowSize =
                  if (isDir) 0L else minOf(MAX_DICTIONARY_BYTES, 65536L shl winBits.coerceAtMost(6))

                if (addSize < 0L || dataStart + addSize > fileLen) {
                  throw IOException("Truncated RAR4 file payload (${rawName.take(64)})")
                }

                val crcBytes =
                  ByteBuffer.allocate(4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(fileCrc.toInt())
                    .array()

                var segKey: ByteArray? = null
                var segIv: ByteArray? = null
                if (isEncrypted && deriveFileKeys) {
                  if (unpVer < 29 || salt == null) {
                    throw ArchiveErrorException(
                      kind = ArchiveErrorKind.RAR4_UNSUPPORTED,
                      message = "Legacy RAR 1.5/2.0 encryption isn't supported",
                    )
                  }
                  val needKey =
                    targetKeyInnerPath == null ||
                      safePath == targetKeyInnerPath ||
                      (safePath != null && targetKeyInnerPath.startsWith("$safePath/")) ||
                      isSolid ||
                      archiveIsSolid
                  if (needKey) {
                    val pw =
                      password
                        ?: throw ZipPasswordRequiredException(
                          archivePath = archivePath,
                          wrongPassword = false,
                          targetInnerPath = safePath,
                        )
                    val k = deriveKeysCached(archiveKey, firstStamp, pw, salt, derivationCounter)
                    segKey = k.aesKey
                    segIv = k.aesIv
                  }
                }

                val segment =
                  if (!isDir && addSize > 0L) {
                    Rar5Archive.DataSegment(
                      volumeFile = curFile,
                      dataOffset = dataStart,
                      packedSize = addSize,
                      aesKey = segKey,
                      aesIv = segIv,
                    )
                  } else {
                    segKey?.fill(0)
                    segIv?.fill(0)
                    null
                  }

                if (splitBefore) {
                  val existing = activeSplits[rawName]
                  if (existing != null) {
                    if (segment != null) existing.segments += segment
                    if (!splitAfter) {
                      existing.expectedCrc32Le = crcBytes
                      activeSplits.remove(rawName)
                    }
                  } else {
                    segment?.wipeSecrets()
                  }
                } else {
                  if (entries.size >= ZipFileSystem.MAX_ENTRIES) {
                    segment?.wipeSecrets()
                    throw IOException(
                      "This RAR archive has too many entries (over ${ZipFileSystem.MAX_ENTRIES})",
                    )
                  }
                  val segList = mutableListOf<Rar5Archive.DataSegment>()
                  if (segment != null) segList += segment
                  val logical =
                    MutableLogicalEntry(
                      rawName = rawName,
                      safePath = safePath,
                      isSafe = isSafe,
                      isSkippedLink = isSkippedLink,
                      hasTraversal = hasTraversal,
                      isDir = isDir,
                      unpackedSize = unpSize,
                      modifiedMs = modifiedMs,
                      isEncrypted = isEncrypted,
                      passwordAuthenticated = volHeaderEncrypted && password != null,
                      isSolid = isSolid,
                      archiveIsSolid = archiveIsSolid,
                      method = method,
                      unpVer = unpVer,
                      windowSize = windowSize,
                      expectedCrc32Le = if (splitAfter) null else crcBytes,
                      segments = segList,
                    )
                  entries += logical
                  if (splitAfter) activeSplits[rawName] = logical
                }
              }
              BLOCK_SUB -> {
                // Subblock (e.g. NTFS streams, recovery records RR, comments): handle 64-bit
                // ADD_SIZE if LHD_LARGE.
                if ((bFlags and LHD_LARGE) != 0 && bSize >= 36) {
                  val highPack = le32(blk, 32)
                  if (highPack > 0x7FFFFFFFL) throw IOException("Invalid RAR4 subblock size")
                  addSize = addSize or (highPack shl 32)
                }
              }
              BLOCK_MARK,
              BLOCK_MAIN,
              BLOCK_OLD_COMMENT,
              BLOCK_OLD_AUTH,
              BLOCK_OLD_SUB,
              BLOCK_OLD_RECOVERY,
              BLOCK_OLD_AUTH2 -> Unit
              else -> {
                // Unknown block type: advance safely if within file bounds, otherwise stop.
                if (addSize < 0L || dataStart + addSize > fileLen) break
              }
            }

            if (addSize < 0L || dataStart + addSize > fileLen) {
              throw IOException("Truncated RAR4 block payload")
            }
            raf.seek(dataStart + addSize)
          }
        }

        val shouldAdvance =
          archiveIsMultiVol && (hasNextVolFlag || !sawEndArc || activeSplits.isNotEmpty())
        curFile = if (shouldAdvance) nextVolumeFile(curFile, useNewNumbering) else null
        if (curFile == null && activeSplits.isNotEmpty()) {
          throw IOException("Missing next RAR volume (${volumes.last().name})")
        }
      }

      val finalEntries = entries.map { m ->
        Rar5Archive.LogicalEntry(
          rawName = m.rawName,
          safePath = m.safePath,
          isSafe = m.isSafe,
          isSkippedLink = m.isSkippedLink,
          hasTraversal = m.hasTraversal,
          isDir = m.isDir,
          unpackedSize = m.unpackedSize,
          unknownUnpackedSize = false,
          modifiedMs = m.modifiedMs,
          isEncrypted = m.isEncrypted,
          passwordAuthenticated = m.passwordAuthenticated,
          isSolid = m.isSolid,
          archiveIsSolid = m.archiveIsSolid,
          method = m.method,
          windowSize = m.windowSize,
          decoderVersion = m.unpVer,
          expectedCrc32Le = m.expectedCrc32Le,
          expectedBlake2sp = null,
          unsupportedHashType = null,
          hashKey = null,
          encSpecFirst = null,
          encSpecLast = null,
          redirectCopyTarget = null,
          segments = m.segments,
          isRar4 = true,
        )
      }
      val catalog =
        Rar5Archive.ParsedCatalog(
          entries = finalEntries,
          headerEncrypted = archiveHeaderEncrypted,
          archiveSolid = archiveIsSolid,
          multiVolume = archiveIsMultiVol,
          isRar4 = true,
        )
      if (cacheKey != null) {
        synchronized(catalogCache) { catalogCache[cacheKey] = catalog }
      }
      succeeded = true
      return catalog
    } finally {
      if (!succeeded) {
        entries.forEach { e -> e.segments.forEach { it.wipeSecrets() } }
      }
    }
  }

  private fun parseExtTimeMtimeMs(blk: ByteArray, startOffset: Int, baseDosMs: Long): Long {
    if (startOffset + 2 > blk.size || baseDosMs <= 0L) return baseDosMs
    val flags = le16(blk, startOffset)
    val rMode = (flags ushr 12) and 0x0F // mtime is the first (highest) nibble
    if ((rMode and 0x08) == 0) return baseDosMs
    val extraBytes = rMode and 0x03
    val oneSecAdd = if ((rMode and 0x04) != 0) 1000L else 0L
    var rem100ns = 0L
    var p = startOffset + 2
    if (p + extraBytes > blk.size) return baseDosMs
    for (j in 0 until extraBytes) {
      rem100ns = (rem100ns ushr 8) or ((blk[p++].toLong() and 0xFFL) shl 16)
    }
    // rem100ns is in 100-nanosecond ticks (max ~9,999,999 = 999 ms).
    val msAdd = (rem100ns / 10_000L).coerceIn(0L, 999L)
    return baseDosMs + oneSecAdd + msAdd
  }

  // ---------------------------------------------------------------- Entry decoding & verification

  /**
   * Opens a decoded, checksum-verified [InputStream] for a single RAR4 [entry]. Reuses
   * [decompressor] across solid extraction runs.
   */
  internal fun openDecodedEntryStream(
    entry: Rar5Archive.LogicalEntry,
    archivePath: String,
    passwordSupplied: Boolean,
    decompressor: Rar4Decompressor?,
    verifyChecksum: Boolean = true,
    acquireBudgetLease: Boolean = true,
  ): InputStream {
    if (
      entry.isEncrypted && entry.segments.isNotEmpty() && entry.segments.any { it.aesKey == null }
    ) {
      throw ZipPasswordRequiredException(
        archivePath = archivePath,
        wrongPassword = passwordSupplied,
        targetInnerPath = entry.safePath ?: entry.rawName,
      )
    }
    if (entry.isDir) return ByteArray(0).inputStream()
    if (entry.unpackedSize == 0L && entry.segments.isEmpty()) {
      return ByteArray(0).inputStream()
    }

    val effectiveWin =
      if (entry.method == METHOD_STORE) 0L
      else {
        val w = entry.windowSize.coerceIn(65536L, MAX_DICTIONARY_BYTES)
        w
      }
    val ownedLease: ArchiveMemoryBudget.Lease? =
      if (acquireBudgetLease && effectiveWin > 0L) {
        ArchiveMemoryBudget.acquire(effectiveWin)
      } else {
        null
      }

    val rawSegmented =
      BufferedInputStream(Rar5Archive.SegmentedVolumeInputStream(entry.segments), 64 * 1024)
    var ownedDecompressor: Rar4Decompressor? = null
    var ok = false
    try {
      val firstSeg = entry.segments.firstOrNull()
      val decryptedStream: InputStream =
        if (firstSeg?.aesKey != null && firstSeg.aesIv != null) {
          Rar5Archive.AesCbcNoPaddingInputStream(rawSegmented, firstSeg.aesKey, firstSeg.aesIv)
        } else {
          rawSegmented
        }
      val unpackedStream: InputStream =
        when (entry.method) {
          METHOD_STORE -> Rar5Archive.ExactLimitInputStream(decryptedStream, entry.unpackedSize)
          in METHOD_FASTEST..METHOD_BEST -> {
            val dec = decompressor ?: Rar4Decompressor().also { ownedDecompressor = it }
            dec.openEntry(
              source = decryptedStream,
              unpackedSize = entry.unpackedSize,
              unpVer = entry.decoderVersion,
              windowSize = effectiveWin.toInt(),
              isSolid = entry.isSolid,
            )
          }
          else ->
            throw IOException(
              "Unsupported RAR4 compression method (0x${entry.method.toString(16)})",
            )
        }

      val cleanup = Closeable {
        try {
          rawSegmented.close()
        } finally {
          ownedDecompressor?.close()
          ownedLease?.close()
        }
      }

      val result =
        if (verifyChecksum) {
          Rar5Archive.Rar5VerifyingInputStream(
            source = unpackedStream,
            expectedCrc32Le = entry.expectedCrc32Le,
            expectedBlake2sp = null,
            unsupportedHashType = null,
            hashKey = null,
            expectedSize = entry.unpackedSize,
            isEncrypted = entry.isEncrypted,
            passwordSupplied = passwordSupplied,
            passwordAuthenticated = entry.passwordAuthenticated,
            archivePath = archivePath,
            targetInnerPath = entry.safePath ?: entry.rawName,
            onClose = cleanup,
            formatLabel = "RAR",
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
        ownedDecompressor?.close()
        ownedLease?.close()
      }
    }
  }

  /**
   * Opens a single RAR4 entry for random-access reading, replaying preceding solid entries when
   * needed.
   */
  fun openSingleEntry(
    file: File,
    archivePath: String,
    innerSafePath: String,
    password: String?,
  ): InputStream {
    val cat =
      parseCatalog(
        rawFile = file,
        archivePath = archivePath,
        password = password,
        deriveFileKeys = true,
        targetKeyInnerPath = innerSafePath,
      )
    val targetIdx =
      cat.entries.indexOfFirst { it.isSafe && !it.isDir && it.safePath == innerSafePath }
    if (targetIdx < 0) {
      throw IOException("${FsPath.name(innerSafePath)} is missing from the archive")
    }
    val target = cat.entries[targetIdx]
    val decompressor = Rar4Decompressor()
    val lease =
      if (target.method != METHOD_STORE) {
        ArchiveMemoryBudget.acquire(target.windowSize.coerceIn(65536L, MAX_DICTIONARY_BYTES))
      } else {
        null
      }

    try {
      if (target.isSolid) {
        var runStart = targetIdx
        while (runStart > 0 && cat.entries[runStart].isSolid) runStart--
        var skipped = 0L
        val discard = ByteArray(64 * 1024)
        for (i in runStart until targetIdx) {
          val prev = cat.entries[i]
          if (prev.isDir) continue
          if (prev.unpackedSize > 0L && prev.unpackedSize > MAX_SOLID_SKIP_BYTES - skipped) {
            throw IOException(
              "Solid RAR4 entry requires unpacking over ${MAX_SOLID_SKIP_BYTES shr 20} MB — extract the archive instead",
            )
          }
          openDecodedEntryStream(
              entry = prev,
              archivePath = archivePath,
              passwordSupplied = password != null,
              decompressor = decompressor,
              verifyChecksum = false,
              acquireBudgetLease = false,
            )
            .use { inp ->
              while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
                val n = inp.read(discard)
                if (n < 0) break
                skipped += n
                if (skipped > MAX_SOLID_SKIP_BYTES) {
                  throw IOException(
                    "Solid RAR4 entry exceeds streaming replay limit — extract the archive instead",
                  )
                }
              }
            }
        }
      }

      val stream =
        openDecodedEntryStream(
          entry = target,
          archivePath = archivePath,
          passwordSupplied = password != null,
          decompressor = decompressor,
          verifyChecksum = true,
          acquireBudgetLease = false,
        )
      return object : FilterInputStream(stream) {
        override fun close() {
          try {
            super.close()
          } finally {
            runCatching { decompressor.close() }
            lease?.close()
            cat.wipeSecrets()
          }
        }
      }
    } catch (t: Throwable) {
      runCatching { decompressor.close() }
      lease?.close()
      cat.wipeSecrets()
      throw t
    }
  }

  /** Verifies [password] against a legacy RAR4 archive. */
  fun verifyPassword(
    file: File,
    archivePath: String,
    password: String,
    targetInnerPath: String? = null,
  ) {
    try {
      val cat =
        parseCatalog(
          rawFile = file,
          archivePath = archivePath,
          password = password,
          deriveFileKeys = true,
          targetKeyInnerPath = targetInnerPath,
        )
      val targetPrefix = targetInnerPath?.let { "$it/" }
      val candidates =
        cat.entries.filter { e ->
          e.isSafe &&
            e.safePath != null &&
            !e.isDir &&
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
      if (
        cat.headerEncrypted && (chosen.isSolid || chosen.unpackedSize > MAX_VERIFY_DECRYPT_BYTES)
      ) {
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
    } catch (e: ZipPasswordRequiredException) {
      clearDerivedKeys(archivePath)
      throw e
    }
  }

  /** Quick Look summary of a local RAR4 archive. */
  fun summary(file: File, password: String? = null, maxListed: Int = 3000): ZipSummary {
    return try {
      val cat = parseCatalog(file, file.path, password = password, deriveFileKeys = false)
      val listed = ArrayList<Triple<String, Long, Boolean>>()
      var safeCount = 0
      var bytes = 0L
      var anyEncrypted = cat.headerEncrypted
      for (e in cat.entries) {
        if (!e.isSafe || e.safePath == null) continue
        safeCount++
        if (!e.isDir && e.isEncrypted) anyEncrypted = true
        val s = e.unpackedSize.coerceAtLeast(0L)
        bytes = if (Long.MAX_VALUE - bytes < s) Long.MAX_VALUE else bytes + s
        if (listed.size < maxListed) listed += Triple(e.safePath, s, e.isDir)
      }
      ZipSummary(listed, safeCount, bytes, encrypted = anyEncrypted)
    } catch (e: ZipPasswordRequiredException) {
      if (password == null) {
        ZipSummary(emptyList(), 0, 0L, encrypted = true)
      } else {
        throw e
      }
    }
  }

  private fun le16(b: ByteArray, off: Int): Int =
    (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

  private fun le32(b: ByteArray, off: Int): Long =
    (b[off].toLong() and 0xFFL) or
      ((b[off + 1].toLong() and 0xFFL) shl 8) or
      ((b[off + 2].toLong() and 0xFFL) shl 16) or
      ((b[off + 3].toLong() and 0xFFL) shl 24)
}
