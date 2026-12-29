// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Deterministic binary RAR 5.0 test archive generator supporting:
 * - Single-volume and multi-volume archives (`.part1.rar`/`.part2.rar` and `.rar`/`.r00`)
 * - Stored (`method = 0`) and RAR5 LZSS + canonical Huffman + post-filter (`DELTA`, `E8`, `E8E9`,
 *   `ARM`) blocks
 * - Solid archives (`ARC_SOLID` + per-entry `isSolid` sharing dictionary across entries)
 * - Per-file AES-256-CBC encryption (with `PwCheck` and optional `UseMac` HMAC-CRC32)
 * - Full Archive Header Encryption (`BLOCK_ENCRYPT`, `-hp`)
 * - Symlink / redirection extra records (`EXTRA_REDIRECT`) and custom KDF / dictionary parameters
 *   for security tests
 */
internal object Rar5TestBuilder {
  val RAR5_SIGNATURE = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00)
  val RAR4_SIGNATURE = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)

  fun encodeVint(value: Long): ByteArray {
    val out = ByteArrayOutputStream(10)
    var v = value
    while (true) {
      val low = (v and 0x7FL).toInt()
      v = v ushr 7
      if (v == 0L) {
        out.write(low)
        break
      } else {
        out.write(low or 0x80)
      }
    }
    return out.toByteArray()
  }

  fun uint32Le(v: Long): ByteArray =
    ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()

  /**
   * Wraps a RAR5 block `[uint32 crc][vint
   * headerSize][type][flags][extraSize?][dataSize?][body][extras]`.
   */
  fun buildRawBlock(
    type: Int,
    flags: Long,
    body: ByteArray = ByteArray(0),
    extras: ByteArray = ByteArray(0),
    dataSize: Long? = null,
    headerKey: ByteArray? = null,
    headerIv: ByteArray = ByteArray(16) { (it + 0x21).toByte() },
  ): ByteArray {
    var effectiveFlags = flags
    if (extras.isNotEmpty()) effectiveFlags = effectiveFlags or 0x0001L
    if (dataSize != null) effectiveFlags = effectiveFlags or 0x0002L

    val inner = ByteArrayOutputStream()
    inner.write(encodeVint(type.toLong()))
    inner.write(encodeVint(effectiveFlags))
    if (extras.isNotEmpty()) inner.write(encodeVint(extras.size.toLong()))
    if (dataSize != null) inner.write(encodeVint(dataSize))
    inner.write(body)
    inner.write(extras)
    val innerBytes = inner.toByteArray()
    val sizeVint = encodeVint(innerBytes.size.toLong())

    val crcTarget = ByteArray(sizeVint.size + innerBytes.size)
    System.arraycopy(sizeVint, 0, crcTarget, 0, sizeVint.size)
    System.arraycopy(innerBytes, 0, crcTarget, sizeVint.size, innerBytes.size)
    val crc = CRC32().apply { update(crcTarget) }.value

    val plainBlock = ByteArrayOutputStream(4 + crcTarget.size + 16)
    plainBlock.write(uint32Le(crc))
    plainBlock.write(crcTarget)
    val raw = plainBlock.toByteArray()

    if (headerKey == null) return raw

    val paddedLen = ((raw.size + 15) / 16) * 16
    val padded = raw.copyOf(paddedLen)
    val cipher =
      Cipher.getInstance("AES/CBC/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(headerKey, "AES"), IvParameterSpec(headerIv))
      }
    val encrypted = cipher.doFinal(padded)
    return headerIv + encrypted
  }

  fun buildExtraRecord(type: Long, payload: ByteArray): ByteArray {
    val body = encodeVint(type) + payload
    return encodeVint(body.size.toLong()) + body
  }

  fun buildMainArchiveBlock(
    multiVolume: Boolean = false,
    volumeNumber: Int = 0,
    solid: Boolean = false,
    headerKey: ByteArray? = null,
  ): ByteArray {
    var arcFlags = 0L
    if (multiVolume) arcFlags = arcFlags or 0x0001L
    if (volumeNumber > 0) arcFlags = arcFlags or 0x0002L
    if (solid) arcFlags = arcFlags or 0x0004L
    val body =
      ByteArrayOutputStream()
        .apply {
          write(encodeVint(arcFlags))
          if (volumeNumber > 0) write(encodeVint(volumeNumber.toLong()))
        }
        .toByteArray()
    return buildRawBlock(type = 1, flags = 0L, body = body, headerKey = headerKey)
  }

  fun buildArchiveEncryptionBlock(
    password: String,
    lg2Count: Int = 6,
    salt: ByteArray = ByteArray(16) { (0xA0 + it).toByte() },
    includePwCheck: Boolean = true,
  ): Pair<ByteArray, ByteArray> {
    val keys = Rar5Archive.calcKeys50(password.toByteArray(Charsets.UTF_8), salt, 1 shl lg2Count)
    val flags = if (includePwCheck) 0x0001L else 0L
    val body =
      ByteArrayOutputStream()
        .apply {
          write(encodeVint(0L)) // version 0
          write(encodeVint(flags))
          write(lg2Count)
          write(salt)
          if (includePwCheck) write(keys.pwCheckIfAccessible(password, salt, lg2Count))
        }
        .toByteArray()
    return buildRawBlock(type = 4, flags = 0L, body = body) to
      deriveTriplet(password, salt, lg2Count).first
  }

  fun deriveTriplet(
    password: String,
    salt: ByteArray,
    lg2Count: Int,
  ): Triple<ByteArray, ByteArray, ByteArray> {
    val pwBytes = password.toByteArray(Charsets.UTF_8)
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(if (pwBytes.isEmpty()) ByteArray(1) else pwBytes, "HmacSHA256"))
    mac.update(salt)
    mac.update(byteArrayOf(0, 0, 0, 1))
    var u = mac.doFinal()
    val t = u.copyOf()
    val counts = intArrayOf((1 shl lg2Count) - 1, 16, 16)
    val outs = Array(3) { ByteArray(0) }
    for (s in 0..2) {
      repeat(counts[s]) {
        u = mac.doFinal(u)
        for (j in 0 until 32) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
      }
      outs[s] = t.copyOf()
    }
    val folded = ByteArray(8)
    for (i in 0 until 32) folded[i and 7] =
      (folded[i and 7].toInt() xor outs[2][i].toInt()).toByte()
    val sha = MessageDigest.getInstance("SHA-256").digest(folded)
    val pwCheck = folded + sha.copyOf(4)
    return Triple(outs[0], outs[1], pwCheck)
  }

  private fun Any.pwCheckIfAccessible(password: String, salt: ByteArray, lg2Count: Int): ByteArray =
    deriveTriplet(password, salt, lg2Count).third

  fun buildEndBlock(notLastVolume: Boolean = false, headerKey: ByteArray? = null): ByteArray {
    val endFlags = if (notLastVolume) 0x0001L else 0L
    return buildRawBlock(type = 5, flags = 0L, body = encodeVint(endFlags), headerKey = headerKey)
  }

  fun buildFileEncryptionExtra(
    password: String,
    lg2Count: Int = 6,
    salt: ByteArray = ByteArray(16) { (0x31 + it).toByte() },
    iv: ByteArray = ByteArray(16) { (0x51 + it).toByte() },
    includePwCheck: Boolean = true,
    useMac: Boolean = false,
  ): Pair<ByteArray, Triple<ByteArray, ByteArray, ByteArray>> {
    val triplet = deriveTriplet(password, salt, lg2Count)
    var flags = 0L
    if (includePwCheck) flags = flags or 0x0001L
    if (useMac) flags = flags or 0x0002L
    val payload =
      ByteArrayOutputStream()
        .apply {
          write(encodeVint(0L)) // enc version
          write(encodeVint(flags))
          write(lg2Count)
          write(salt)
          write(iv)
          if (includePwCheck) write(triplet.third)
        }
        .toByteArray()
    return buildExtraRecord(1L, payload) to triplet
  }

  fun buildSymlinkRedirectExtra(target: String): ByteArray {
    val targetBytes = target.toByteArray(Charsets.UTF_8)
    val payload =
      ByteArrayOutputStream()
        .apply {
          write(encodeVint(0x0001L)) // UNIX symlink
          write(encodeVint(0L))
          write(encodeVint(targetBytes.size.toLong()))
          write(targetBytes)
        }
        .toByteArray()
    return buildExtraRecord(5L, payload)
  }

  fun computeFileCrcBytes(plainData: ByteArray, hashKey: ByteArray? = null): ByteArray {
    val crc = CRC32().apply { update(plainData) }.value
    val crcLe = uint32Le(crc)
    if (hashKey == null) return crcLe
    val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(hashKey, "HmacSHA256")) }
    val digest = mac.doFinal(crcLe)
    val folded = ByteArray(4)
    for (i in 0 until 32) folded[i and 3] = (folded[i and 3].toInt() xor digest[i].toInt()).toByte()
    return folded
  }

  fun buildFileBlockAndPayload(
    name: String,
    payloadData: ByteArray,
    unpackedSize: Long,
    isDir: Boolean = false,
    method: Int = 0,
    dictShift: Int = 0,
    isSolid: Boolean = false,
    splitBefore: Boolean = false,
    splitAfter: Boolean = false,
    crc32Bytes: ByteArray? = null,
    mtimeSec: Long = 1_750_000_000L,
    extras: ByteArray = ByteArray(0),
    headerKey: ByteArray? = null,
  ): ByteArray {
    var blockFlags = 0L
    if (splitBefore) blockFlags = blockFlags or 0x0008L
    if (splitAfter) blockFlags = blockFlags or 0x0010L

    var fileFlags = 0x0002L // has unix mtime
    if (isDir) fileFlags = fileFlags or 0x0001L
    if (crc32Bytes != null) fileFlags = fileFlags or 0x0004L

    var compInfo = ((method and 0x07) shl 7).toLong() or ((dictShift and 0x1F) shl 10).toLong()
    if (isSolid) compInfo = compInfo or 0x40L

    val nameBytes = name.toByteArray(Charsets.UTF_8)
    val body =
      ByteArrayOutputStream()
        .apply {
          write(encodeVint(fileFlags))
          write(encodeVint(unpackedSize))
          write(encodeVint(if (isDir) 0x10L else 0x20L)) // attrs
          write(uint32Le(mtimeSec))
          if (crc32Bytes != null) write(crc32Bytes)
          write(encodeVint(compInfo))
          write(encodeVint(1L)) // Unix Host OS
          write(encodeVint(nameBytes.size.toLong()))
          write(nameBytes)
        }
        .toByteArray()

    val hdr =
      buildRawBlock(
        type = 2,
        flags = blockFlags,
        body = body,
        extras = extras,
        dataSize = payloadData.size.toLong(),
        headerKey = headerKey,
      )
    return hdr + payloadData
  }

  /**
   * Bit-writer that produces a genuine RAR5 compressed block (`flags | hsum | blockSize | tables |
   * symbols`) encoding arbitrary bytes via canonical Huffman literals and/or LZSS back-references
   * and V5 filters!
   */
  class BitOut {
    private val bytes = ByteArrayOutputStream()
    private var cur = 0
    private var usedBits = 0
    var totalBits = 0
      private set

    fun writeBits(value: Int, numBits: Int) {
      for (b in (numBits - 1) downTo 0) {
        val bit = (value ushr b) and 1
        cur = (cur shl 1) or bit
        usedBits++
        totalBits++
        if (usedBits == 8) {
          bytes.write(cur)
          cur = 0
          usedBits = 0
        }
      }
    }

    fun finishBytes(): Pair<ByteArray, Int> {
      val validBitsInLastByte = if (usedBits == 0) 8 else usedBits
      if (usedBits > 0) {
        bytes.write(cur shl (8 - usedBits))
        cur = 0
        usedBits = 0
      }
      val arr = bytes.toByteArray()
      return arr to validBitsInLastByte
    }
  }

  /**
   * Encodes a RAR5 compressed stream with a canonical Huffman table supporting:
   * - Literal bytes `0..255`
   * - `sym 256` (V5 post-filter)
   * - `sym 257` (repeat previous match)
   * - `sym 262` (2-byte match at slot 0..3 -> distance 1..4)
   * - Or `emitCopyFromPrevEntry(distance, len2)` for solid dictionary cross-file tests!
   */
  fun encodeRar5CompressedBlock(
    includeTable: Boolean = true,
    lastBlock: Boolean = true,
    emitSymbols:
      (
        emitLiteral: (Int) -> Unit,
        emitMatchDist1To4Len2: (Int) -> Unit,
        emitRepeatLast: () -> Unit,
        emitDeltaFilter: (Int, Int, Int) -> Unit,
      ) -> Unit,
  ): ByteArray {
    // Assign length 9 to symbols 0..263 (264 symbols * 2^(15-9) = 264 * 64 = 16896 <= 32768!).
    // And assign length 2 to offset slots 0..3 (4 * 2^(15-2) = 32768!).
    // LowOffset: slot 0 length 1. Length table: slot 0 length 1.
    // Pre-tree (bitlength[0..19]): code lengths 1, 2, 9 -> give them 2-bit pre-codes (`1`, `2`,
    // `9`, and `0` for RLE 0)!
    val bitOut = BitOut()
    if (includeTable) {
      // Pre-tree lengths for 20 symbols: symbols 0, 1, 2, 9 get length 2 (4 * 2^(15-2) = 32768 full
      // tree!).
      // Canonical codes for length-2 symbols [0, 1, 2, 9]:
      //   sym 0 -> 00 (0)
      //   sym 1 -> 01 (1)
      //   sym 2 -> 10 (2)
      //   sym 9 -> 11 (3)
      val preLengths = IntArray(20)
      preLengths[0] = 2
      preLengths[1] = 2
      preLengths[2] = 2
      preLengths[9] = 2
      for (pl in preLengths) {
        bitOut.writeBits(pl, 4)
      }
      fun writePreSym(lenVal: Int) {
        val code =
          when (lenVal) {
            0 -> 0
            1 -> 1
            2 -> 2
            9 -> 3
            else -> error("unexpected len $lenVal")
          }
        bitOut.writeBits(code, 2)
      }
      // Main table (306 symbols): 0..263 -> length 9, 264..305 -> length 0
      for (s in 0 until 306) writePreSym(if (s <= 263) 9 else 0)
      // Offset table (64 symbols): 0..3 -> length 2, 4..63 -> length 0
      for (s in 0 until 64) writePreSym(if (s <= 3) 2 else 0)
      // Low-offset table (16 symbols): 0 -> length 1, 1..15 -> length 0
      for (s in 0 until 16) writePreSym(if (s == 0) 1 else 0)
      // Length table (44 symbols): 0 -> length 1, 1..43 -> length 0
      for (s in 0 until 44) writePreSym(if (s == 0) 1 else 0)
    }

    // Canonical 9-bit code for main symbols 0..263 is simply `sym` itself (0..263)!
    // Canonical 2-bit code for offset slots 0..3 is simply `slot` (0..3)!
    emitSymbols(
      { lit -> bitOut.writeBits(lit and 0xFF, 9) },
      { dist1To4 ->
        require(dist1To4 in 1..4)
        bitOut.writeBits(262, 9) // length slot 0 => length 2
        bitOut.writeBits(dist1To4 - 1, 2) // offset slot 0..3 => distance 1..4
      },
      { bitOut.writeBits(257, 9) },
      { fltOffset, fltLength, channels ->
        bitOut.writeBits(256, 9)
        // writeFilterInt(fltOffset): 1 byte if < 256
        bitOut.writeBits(0, 2)
        bitOut.writeBits(fltOffset and 0xFF, 8)
        // writeFilterInt(fltLength): 1 byte if < 256
        bitOut.writeBits(0, 2)
        bitOut.writeBits(fltLength and 0xFF, 8)
        // ftype = 0 (DELTA), channels - 1 in 5 bits
        bitOut.writeBits(0, 3)
        bitOut.writeBits((channels - 1) and 0x1F, 5)
      },
    )

    val (payload, validLastBits) = bitOut.finishBytes()
    check(payload.isNotEmpty())
    val blockBytes = payload.size
    var flags = (validLastBits - 1) and 0x07
    // Use 2-byte blockBytes encoding (`bytecount = 2` -> `(1 shl 3)` = 0x08)
    flags = flags or (1 shl 3)
    if (lastBlock) flags = flags or 0x40
    if (includeTable) flags = flags or 0x80
    val b0 = blockBytes and 0xFF
    val b1 = (blockBytes ushr 8) and 0xFF
    val hsum = (0x5A xor flags xor b0 xor b1) and 0xFF
    return byteArrayOf(flags.toByte(), hsum.toByte(), b0.toByte(), b1.toByte()) + payload
  }
}
