// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Deterministic binary legacy RAR (RAR 2.0 / 2.9 / 3.x / 4.x) test archive generator supporting:
 * - Single-volume and multi-volume archives (`.part1.rar`/`.part2.rar` and classic `.rar`/`.r00`)
 * - Stored (`0x30`), RAR 2.9 LZSS + canonical Huffman (`unpVer = 29`), RAR 2.0 LZSS (`unpVer =
 *   20`), solid archives (`MHD_SOLID` + `LHD_SOLID`), and RAR3 VM standard filters (`DELTA`, `E8`)
 * - `LHD_UNICODE` compressed UTF-16LE filenames and UNIX symlinks (`S_IFLNK`)
 * - Per-file AES-128-CBC encryption (`LHD_PASSWORD | LHD_SALT`) and header encryption
 *   (`MHD_PASSWORD`)
 */
internal object Rar4TestBuilder {
  val RAR4_SIGNATURE = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)
  val RAR14_SIGNATURE = byteArrayOf(0x52, 0x45, 0x7E, 0x5E)

  private fun le16(v: Int): ByteArray =
    byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())

  private fun le32(v: Long): ByteArray =
    ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()

  fun buildRawBlock(
    type: Int,
    flags: Int,
    body: ByteArray = ByteArray(0),
    headerEnc: Pair<String, ByteArray>? = null,
  ): ByteArray {
    val totalSize = 7 + body.size
    val raw = ByteArray(totalSize)
    raw[2] = type.toByte()
    raw[3] = (flags and 0xFF).toByte()
    raw[4] = ((flags ushr 8) and 0xFF).toByte()
    raw[5] = (totalSize and 0xFF).toByte()
    raw[6] = ((totalSize ushr 8) and 0xFF).toByte()
    System.arraycopy(body, 0, raw, 7, body.size)
    val crc = (CRC32().apply { update(raw, 2, totalSize - 2) }.value and 0xFFFFL).toInt()
    raw[0] = (crc and 0xFF).toByte()
    raw[1] = ((crc ushr 8) and 0xFF).toByte()

    if (headerEnc == null) return raw
    val (password, salt) = headerEnc
    val keys = Rar4Archive.deriveRar3Keys(password, salt)
    try {
      val alignedLen = ((raw.size + 15) / 16) * 16
      val padded = raw.copyOf(alignedLen)
      val cipher =
        Cipher.getInstance("AES/CBC/NoPadding").apply {
          init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.aesKey, "AES"), IvParameterSpec(keys.aesIv))
        }
      return salt + cipher.doFinal(padded)
    } finally {
      keys.wipe()
    }
  }

  fun buildMainHeader(
    multiVolume: Boolean = false,
    solid: Boolean = false,
    newNumbering: Boolean = false,
    headerEncrypted: Boolean = false,
    firstVolume: Boolean = false,
  ): ByteArray {
    var flags = 0
    if (multiVolume) flags = flags or 0x0001
    if (solid) flags = flags or 0x0008
    if (newNumbering) flags = flags or 0x0010
    if (headerEncrypted) flags = flags or 0x0080
    if (firstVolume) flags = flags or 0x0100
    return buildRawBlock(type = 0x73, flags = flags, body = ByteArray(6))
  }

  fun buildEndBlock(
    nextVolume: Boolean = false,
    headerEnc: Pair<String, ByteArray>? = null,
  ): ByteArray {
    val flags = if (nextVolume) 0x0001 else 0x0000
    return buildRawBlock(type = 0x7B, flags = flags, body = ByteArray(0), headerEnc = headerEnc)
  }

  /**
   * Encodes a filename into RAR4 `LHD_UNICODE` format (`ascii\0[highByte=0][mode=2 UTF-16LE
   * pairs]`).
   */
  fun encodeRar4UnicodeName(name: String): ByteArray {
    val ascii =
      name
        .map { ch -> if (ch.code in 0x20..0x7E) ch.code.toByte() else '_'.code.toByte() }
        .toByteArray()
    val enc = ByteArrayOutputStream()
    enc.write(0) // highByte = 0
    var i = 0
    while (i < name.length) {
      // Emit up to 4 chars per flag byte using mode=2 (literal 2-byte UTF-16LE) = 0b10 per slot.
      val chunk = minOf(4, name.length - i)
      var flagByte = 0
      for (slot in 0 until 4) {
        flagByte = (flagByte shl 2) or (if (slot < chunk) 2 else 0)
      }
      enc.write(flagByte)
      for (slot in 0 until chunk) {
        val c = name[i + slot].code
        enc.write(c and 0xFF)
        enc.write((c ushr 8) and 0xFF)
      }
      i += chunk
    }
    return ascii + byteArrayOf(0) + enc.toByteArray()
  }

  fun buildFileBlockAndPayload(
    name: String,
    payloadData: ByteArray,
    unpackedSize: Long,
    plainForCrc: ByteArray = payloadData,
    method: Int = 0x30,
    unpVer: Int = 29,
    isDir: Boolean = false,
    isSolid: Boolean = false,
    splitBefore: Boolean = false,
    splitAfter: Boolean = false,
    isUnixSymlink: Boolean = false,
    useUnicodeName: Boolean = false,
    encryptPassword: String? = null,
    encryptSalt: ByteArray = ByteArray(8) { (0x41 + it).toByte() },
    headerEnc: Pair<String, ByteArray>? = null,
  ): ByteArray {
    val effectivePayload =
      if (encryptPassword != null) {
        val keys = Rar4Archive.deriveRar3Keys(encryptPassword, encryptSalt)
        try {
          val aligned = ((payloadData.size + 15) / 16) * 16
          val padded = payloadData.copyOf(if (aligned == 0) 16 else aligned)
          val cipher =
            Cipher.getInstance("AES/CBC/NoPadding").apply {
              init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(keys.aesKey, "AES"),
                IvParameterSpec(keys.aesIv),
              )
            }
          cipher.doFinal(padded)
        } finally {
          keys.wipe()
        }
      } else {
        payloadData
      }

    var flags = 0x8000 // FLAG_LONG_BLOCK
    if (splitBefore) flags = flags or 0x0001
    if (splitAfter) flags = flags or 0x0002
    if (encryptPassword != null) flags = flags or 0x0004 or 0x0400 // LHD_PASSWORD | LHD_SALT
    if (isSolid) flags = flags or 0x0010
    if (isDir) flags = flags or 0x00E0 // LHD_DIRECTORY
    if (useUnicodeName) flags = flags or 0x0200

    val nameBytes =
      if (useUnicodeName) encodeRar4UnicodeName(name) else name.toByteArray(Charsets.UTF_8)
    val crc = CRC32().apply { update(plainForCrc) }.value
    val fileAttr =
      when {
        isUnixSymlink -> 0xA1FFL
        isDir -> 0x41EDL
        else -> 0x81A4L
      }

    val body =
      ByteArrayOutputStream()
        .apply {
          write(le32(effectivePayload.size.toLong())) // packSize
          write(le32(unpackedSize)) // unpSize
          write(3) // HOST_UNIX
          write(le32(crc)) // fileCrc
          write(le32(0x58210000L)) // DOS timestamp (2024-01-01 00:00:00)
          write(unpVer and 0xFF) // unpVer
          write(method and 0xFF) // method
          write(le16(nameBytes.size)) // nameSize
          write(le32(fileAttr)) // fileAttr
          write(nameBytes)
          if (encryptPassword != null) write(encryptSalt)
        }
        .toByteArray()

    val hdr = buildRawBlock(type = 0x74, flags = flags, body = body, headerEnc = headerEnc)
    return hdr + effectivePayload
  }

  /**
   * Generates a genuine RAR 2.9 (`unpVer = 29`) LZSS + canonical Huffman compressed stream
   * supporting literals `0..255`, EOF (`256`), VM filter (`257`), repeat-last (`258`),
   * `oldDist[0..3]` (`259..262`), short matches (`263..270`), and full matches (`271`, length 3+,
   * dist 1..4).
   */
  fun encodeRar29Lzss(
    includeTable: Boolean = true,
    emitEof: Boolean = true,
    eofNewTable: Boolean = false,
    emitSymbols:
      (
        emitLit: (Int) -> Unit,
        emitMatchLen3Dist1To4: (Int) -> Unit,
        emitRepeatOldDist0Len2: () -> Unit,
        emitVmFilter: (firstByte: Int, vmData: ByteArray) -> Unit,
      ) -> Unit,
  ): ByteArray {
    val bitOut = Rar5TestBuilder.BitOut()
    if (includeTable) {
      // Bit 0 = 0 (LZSS), Bit 1 = 0 (clear old table)
      bitOut.writeBits(0, 2)
      // BC29 = 20 pre-tree lengths: assign length 2 to symbols 0, 1, 2, 9 (4 * 2^13 = 32768 exact)
      val pre = IntArray(20)
      pre[0] = 2 // 00
      pre[1] = 2 // 01
      pre[2] = 2 // 10
      pre[9] = 2 // 11
      for (l in pre) bitOut.writeBits(l, 4)

      fun writePre(len: Int) {
        val c =
          when (len) {
            0 -> 0
            1 -> 1
            2 -> 2
            9 -> 3
            else -> error("unexpected length $len")
          }
        bitOut.writeBits(c, 2)
      }
      // Total 404 entries = NC29(299) + DC29(60) + LDC29(17) + RC29(28)
      // LD: 0..271 get length 9 (272 * 2^6 = 17408 <= 32768); canonical code for sym s in 0..271 is
      // literally s!
      for (s in 0 until 299) writePre(if (s <= 271) 9 else 0)
      // DD: 0..3 get length 2 (canonical codes 00, 01, 10, 11 -> distances 1..4)
      for (s in 0 until 60) writePre(if (s <= 3) 2 else 0)
      // LDD: 0 gets length 1
      for (s in 0 until 17) writePre(if (s == 0) 1 else 0)
      // RD: 0 gets length 1 (code 0 -> length 2)
      for (s in 0 until 28) writePre(if (s == 0) 1 else 0)
    }

    emitSymbols(
      { lit -> bitOut.writeBits(lit and 0xFF, 9) },
      { dist ->
        require(dist in 1..4)
        bitOut.writeBits(271, 9) // lenIdx 0 -> length 3
        bitOut.writeBits(dist - 1, 2) // dist slot 0..3 -> dist 1..4
      },
      {
        bitOut.writeBits(259, 9) // oldDist[0]
        bitOut.writeBits(0, 1) // rd29 sym 0 -> length 2
      },
      { firstByte, vmData ->
        bitOut.writeBits(257, 9)
        val lenCode =
          when {
            vmData.size <= 6 -> (vmData.size - 1)
            vmData.size <= 262 -> 6
            else -> 7
          }
        val fb = (firstByte and 0xF8) or lenCode
        bitOut.writeBits(fb, 8)
        if (lenCode == 6) {
          bitOut.writeBits(vmData.size - 7, 8)
        } else if (lenCode == 7) {
          bitOut.writeBits(vmData.size, 16)
        }
        for (b in vmData) bitOut.writeBits(b.toInt() and 0xFF, 8)
      },
    )

    if (emitEof) {
      bitOut.writeBits(256, 9)
      bitOut.writeBits(0, 1) // NewFile = true
      bitOut.writeBits(if (eofNewTable) 1 else 0, 1)
    }
    return bitOut.finishBytes().first
  }

  /**
   * Builds a RAR3 VM filter payload (`firstByte`, `vmData`) invoking the standard `VMSF_DELTA`
   * filter (identified by exact `(29, 0x0E06077D)` signature) for [blockLength] bytes with
   * [channels].
   */
  fun buildDeltaVmFilterPayload(
    blockStart: Int,
    blockLength: Int,
    channels: Int,
  ): Pair<Int, ByteArray> {
    // Synthesize a 29-byte code buffer whose CRC-32 matches CRC_DELTA (0x0E06077D) via standard
    // CRC-32 patch.
    val code = forgeBytesWithCrc32(29, 0x0E06077DL)
    val out = Rar5TestBuilder.BitOut()
    fun writeVmUInt32(v: Int) {
      when {
        v in 0..15 -> {
          out.writeBits(0, 2)
          out.writeBits(v, 4)
        }
        v in 16..255 -> {
          out.writeBits(1, 2)
          out.writeBits(v, 8)
        }
        else -> {
          out.writeBits(2, 2)
          out.writeBits(v and 0xFFFF, 16)
        }
      }
    }
    // firstByte flags: 0x80 (new filter pos) | 0x20 (blockLength) | 0x10 (initR mask)
    val firstByte = 0x80 or 0x20 or 0x10
    writeVmUInt32(0) // rawPos = 0 -> reset & slot 0
    writeVmUInt32(blockStart)
    writeVmUInt32(blockLength)
    out.writeBits(0x01, 7) // initMask: bit 0 -> R0 = channels
    writeVmUInt32(channels)
    writeVmUInt32(code.size)
    for (b in code) out.writeBits(b.toInt() and 0xFF, 8)
    return firstByte to out.finishBytes().first
  }

  /** Generates a [size]-byte buffer (`>= 4`) whose IEEE CRC-32 equals [targetCrc]. */
  private fun forgeBytesWithCrc32(size: Int, targetCrc: Long): ByteArray {
    val buf = ByteArray(size)
    val poly = 0xEDB88320.toInt()
    val prefixCrc = CRC32().apply { update(buf, 0, size - 4) }.value.toInt() xor -1
    var state = targetCrc.toInt() xor -1
    for (i in 31 downTo 0) {
      state = if ((state and Int.MIN_VALUE) != 0) ((state xor poly) shl 1) or 1 else state shl 1
    }
    val patchBytes = state xor prefixCrc
    buf[size - 4] = (patchBytes and 0xFF).toByte()
    buf[size - 3] = ((patchBytes ushr 8) and 0xFF).toByte()
    buf[size - 2] = ((patchBytes ushr 16) and 0xFF).toByte()
    buf[size - 1] = ((patchBytes ushr 24) and 0xFF).toByte()
    check(CRC32().apply { update(buf) }.value == targetCrc) {
      "CRC-32 forge mismatch: got 0x${CRC32().apply { update(buf) }.value.toString(16)}"
    }
    return buf
  }

  /** Generates a genuine RAR 2.0 (`unpVer = 20`) LZSS + canonical Huffman compressed stream. */
  fun encodeRar20Lzss(
    emitSymbols: (emitLit: (Int) -> Unit, emitMatchLen3Dist1To4: (Int) -> Unit) -> Unit,
  ): ByteArray {
    val bitOut = Rar5TestBuilder.BitOut()
    // 2-bit flag: bit 1 = 0 (LZSS, not audio), bit 0 = 0 (clear old table)
    bitOut.writeBits(0, 2)
    // BC20 = 19 4-bit pre-tree lengths: assign length 2 to symbols 0, 1, 2, 9
    val pre = IntArray(19)
    pre[0] = 2
    pre[1] = 2
    pre[2] = 2
    pre[9] = 2
    for (l in pre) bitOut.writeBits(l, 4)
    fun writePre(len: Int) {
      val c =
        when (len) {
          0 -> 0
          1 -> 1
          2 -> 2
          9 -> 3
          else -> error("bad $len")
        }
      bitOut.writeBits(c, 2)
    }
    // NC20(298) + DC20(48) + RC20(28) = 374
    for (s in 0 until 298) writePre(if (s <= 270) 9 else 0)
    for (s in 0 until 48) writePre(if (s <= 3) 2 else 0)
    for (s in 0 until 28) writePre(if (s == 0) 1 else 0)

    emitSymbols(
      { lit -> bitOut.writeBits(lit and 0xFF, 9) },
      { dist ->
        require(dist in 1..4)
        bitOut.writeBits(270, 9) // RAR 2.0 lenIdx 0 -> length 3
        bitOut.writeBits(dist - 1, 2)
      },
    )
    return bitOut.finishBytes().first
  }
}
