// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0
//
// Clean-room pure-Kotlin legacy RAR (RAR 2.0 / 2.6 / 2.9 / 3.x / 4.x) decompression engine:
// - RAR 2.9/3.x/4.x LZSS + canonical Huffman + PPMd Variant H mid-stream switching
// - RAR3 VM post-decompression filter queue (all 6 standard filters + bounded RarVM fallback)
// - RAR 2.0/2.6 LZSS + canonical Huffman + multi-channel audio predictor mode

package com.droid.wayfinder.data

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/**
 * MSB-first bitstream reader for RAR 2.0–4.x that supports exact byte-alignment without losing
 * buffered lookahead bytes when switching between LZSS bitstreams and byte-aligned PPMd streams.
 */
internal class Rar4BitReader(private var source: InputStream) {
  private var bitBuf = 0L
  private var bitCount = 0
  private var eofReached = false

  fun resetSource(newSource: InputStream) {
    source = newSource
    bitBuf = 0L
    bitCount = 0
    eofReached = false
  }

  private fun fillTo(needBits: Int) {
    while (bitCount < needBits && !eofReached) {
      val b = source.read()
      if (b < 0) {
        eofReached = true
        break
      }
      bitBuf = (bitBuf shl 8) or (b and 0xFF).toLong()
      bitCount += 8
    }
  }

  /** Peeks up to 24 bits MSB-first (zero-padded on EOF). */
  fun peekBits(n: Int): Int {
    if (n <= 0) return 0
    fillTo(n)
    return if (bitCount >= n) {
      ((bitBuf ushr (bitCount - n)) and ((1L shl n) - 1L)).toInt()
    } else if (bitCount > 0) {
      ((bitBuf shl (n - bitCount)) and ((1L shl n) - 1L)).toInt()
    } else {
      0
    }
  }

  /** Advances bitstream by [n] bits (throws on reading past real EOF). */
  fun skipBits(n: Int) {
    if (n <= 0) return
    fillTo(n)
    if (bitCount < n) throw IOException("Truncated RAR4 compressed stream")
    bitCount -= n
    bitBuf = if (bitCount == 0) 0L else bitBuf and ((1L shl bitCount) - 1L)
  }

  /** Reads [n] bits (`0..24`) MSB-first. */
  fun readBits(n: Int): Int {
    if (n == 0) return 0
    fillTo(n)
    if (bitCount < n) throw IOException("Truncated RAR4 compressed stream")
    val v = ((bitBuf ushr (bitCount - n)) and ((1L shl n) - 1L)).toInt()
    bitCount -= n
    bitBuf = if (bitCount == 0) 0L else bitBuf and ((1L shl bitCount) - 1L)
    return v
  }

  /**
   * Aligns the bitstream to the next byte boundary by discarding `bitCount mod 8` trailing bits.
   */
  fun alignToByte() {
    val rem = bitCount and 7
    if (rem != 0) {
      bitCount -= rem
      bitBuf = if (bitCount == 0) 0L else bitBuf and ((1L shl bitCount) - 1L)
    }
  }

  /** Reads one byte-aligned byte (`0..255`), or `-1` on EOF, draining buffered bits first. */
  fun readAlignedByte(): Int {
    alignToByte()
    if (bitCount >= 8) {
      return readBits(8)
    }
    return if (eofReached) -1 else source.read().also { if (it < 0) eofReached = true }
  }

  /** True if no buffered bits remain and the underlying source reached EOF. */
  fun isAtEof(): Boolean {
    if (bitCount > 0) return false
    fillTo(8)
    return bitCount == 0 && eofReached
  }
}

/** Canonical MSB-first Huffman decoder (max 15-bit code length) for RAR 2.0–4.x tables. */
internal class Rar4HuffmanTable {
  companion object {
    private const val MAX_BITS = 15
    private const val QUICK_BITS = 10
    private const val QUICK_SIZE = 1 shl QUICK_BITS
  }

  private val quickLen = ByteArray(QUICK_SIZE)
  private val quickSym = ShortArray(QUICK_SIZE)
  private val decodeLen = IntArray(MAX_BITS + 1)
  private val decodePos = IntArray(MAX_BITS + 1)
  private var decodeNum = ShortArray(0)
  private var maxSym = 0

  fun build(lengths: IntArray, offset: Int, count: Int) {
    maxSym = count
    val lenCount = IntArray(MAX_BITS + 1)
    for (i in 0 until count) {
      val l = lengths[offset + i]
      if (l < 0 || l > MAX_BITS) throw IOException("Invalid RAR4 Huffman code length ($l)")
      if (l > 0) lenCount[l]++
    }

    quickLen.fill(0)
    quickSym.fill(0)
    decodeLen.fill(0)
    decodePos.fill(0)

    var upperLimit = 0
    var pos = 0
    for (bits in 1..MAX_BITS) {
      upperLimit += lenCount[bits] shl (16 - bits)
      decodeLen[bits] = upperLimit
      decodePos[bits] = pos
      pos += lenCount[bits]
    }
    if (upperLimit > 0x10000) {
      throw IOException("Oversubscribed RAR4 Huffman table")
    }

    if (decodeNum.size < count) decodeNum = ShortArray(count)
    decodeNum.fill(0, 0, count)
    val tmpPos = decodePos.copyOf()
    for (sym in 0 until count) {
      val l = lengths[offset + sym]
      if (l > 0) {
        val idx = tmpPos[l]++
        if (idx < decodeNum.size) decodeNum[idx] = sym.toShort()
      }
    }

    // Populate 10-bit quick lookup table.
    var code = 0
    var symIdx = 0
    for (bits in 1..QUICK_BITS) {
      val cnt = lenCount[bits]
      val shift = QUICK_BITS - bits
      val step = 1 shl shift
      repeat(cnt) {
        val sym = decodeNum[symIdx++]
        val base = code ushr (16 - QUICK_BITS)
        val end = minOf(base + step, QUICK_SIZE)
        for (j in base until end) {
          quickLen[j] = bits.toByte()
          quickSym[j] = sym
        }
        code += 1 shl (16 - bits)
      }
    }
  }

  fun decode(br: Rar4BitReader): Int {
    val bits16 = br.peekBits(16)
    val qIdx = bits16 ushr (16 - QUICK_BITS)
    val qLen = quickLen[qIdx].toInt()
    if (qLen > 0) {
      br.skipBits(qLen)
      return quickSym[qIdx].toInt() and 0xFFFF
    }
    var bits = QUICK_BITS + 1
    while (bits <= MAX_BITS && bits16 >= decodeLen[bits]) {
      bits++
    }
    if (bits > MAX_BITS) {
      br.skipBits(1)
      return 0
    }
    br.skipBits(bits)
    val prevLimit = decodeLen[bits - 1]
    val dist = (bits16 - prevLimit) ushr (16 - bits)
    val idx = decodePos[bits] + dist
    if (idx !in decodeNum.indices) return 0
    return decodeNum[idx].toInt() and 0xFFFF
  }
}

// ---------------------------------------------------------------- RAR3 VM Filters & Bounded RarVM
// Interpreter

internal object Rar4VmFilters {
  const val VM_MEM_SIZE = 0x40000 // 256 KiB standard RarVM memory
  const val VM_MEM_MASK = VM_MEM_SIZE - 1
  const val VM_GLOBAL_ADDR = 0x3C000
  const val VM_GLOBAL_SIZE = 0x2000
  const val VM_FIXED_GLOBAL_SIZE = 64
  private const val MAX_VM_OPS = 250_000

  // Standard RAR3 filter signatures: (codeSize, CRC32(code))
  private const val CRC_E8 = 0xAD576887L
  private const val CRC_E8E9 = 0x3CD7E57EL
  private const val CRC_ITANIUM = 0x3769893FL
  private const val CRC_DELTA = 0x0E06077DL
  private const val CRC_RGB = 0x1C2C5DC8L
  private const val CRC_AUDIO = 0xBC85E701L
  private const val CRC_UPCASE = 0x53AD8AC2L // legacy

  enum class StdFilter {
    NONE,
    E8,
    E8E9,
    ITANIUM,
    DELTA,
    RGB,
    AUDIO,
    UPCASE,
  }

  class FilterProgram(
    val stdType: StdFilter,
    val rawCode: ByteArray,
    val staticData: ByteArray,
  ) {
    internal var cachedDecoded: Pair<List<VmCmd>, ByteArray>? = null
  }

  class QueuedFilter(
    val program: FilterProgram,
    val blockStartAbs: Long,
    val blockLength: Int,
    val execCount: Int,
    val initR: IntArray, // 7 registers R0..R6
    val globalData: ByteArray,
  )

  fun identifyStdFilter(code: ByteArray): StdFilter {
    val crc = CRC32().apply { update(code) }.value
    return when {
      code.size == 53 && crc == CRC_E8 -> StdFilter.E8
      code.size == 57 && crc == CRC_E8E9 -> StdFilter.E8E9
      code.size == 120 && crc == CRC_ITANIUM -> StdFilter.ITANIUM
      code.size == 29 && crc == CRC_DELTA -> StdFilter.DELTA
      code.size == 149 && crc == CRC_RGB -> StdFilter.RGB
      code.size == 216 && crc == CRC_AUDIO -> StdFilter.AUDIO
      code.size == 40 && crc == CRC_UPCASE -> StdFilter.UPCASE
      else -> StdFilter.NONE
    }
  }

  /**
   * Executes [filter] over [data] (length = `filter.blockLength`) and returns transformed bytes.
   */
  fun execute(
    filter: QueuedFilter,
    data: ByteArray,
    vmMemScratch: ByteArray? = null,
    cumulativeOpBudget: LongArray? = null,
  ): ByteArray {
    return when (filter.program.stdType) {
      StdFilter.E8 -> applyE8(data, filter.initR[6], includeE9 = false)
      StdFilter.E8E9 -> applyE8(data, filter.initR[6], includeE9 = true)
      StdFilter.ITANIUM -> applyItanium(data, filter.initR[6])
      StdFilter.DELTA -> applyDelta(data, filter.initR[0])
      StdFilter.RGB -> applyRgb(data, filter.initR[0], filter.initR[1])
      StdFilter.AUDIO -> applyAudio(data, filter.initR[0])
      StdFilter.UPCASE -> applyUpcase(data)
      StdFilter.NONE -> executeCustomVm(filter, data, vmMemScratch, cumulativeOpBudget)
    }
  }

  private fun applyE8(buf: ByteArray, fileOffset: Int, includeE9: Boolean): ByteArray {
    val dataSize = buf.size
    if (dataSize > VM_GLOBAL_ADDR || dataSize < 5) return buf
    val fileSize = 0x1000000
    val cmpByte2 = if (includeE9) 0xE9.toByte() else 0xE8.toByte()
    var curPos = 0
    val le = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
    while (curPos < dataSize - 4) {
      val curByte = buf[curPos++]
      if (curByte == 0xE8.toByte() || curByte == cmpByte2) {
        val offset = curPos + fileOffset
        val addr = le.getInt(curPos)
        if (addr < 0) {
          if (addr + offset >= 0) le.putInt(curPos, addr + fileSize)
        } else if (addr < fileSize) {
          le.putInt(curPos, addr - offset)
        }
        curPos += 4
      }
    }
    return buf
  }

  private fun applyItanium(buf: ByteArray, fileOffsetIn: Int): ByteArray {
    val dataSize = buf.size
    if (dataSize > VM_GLOBAL_ADDR || dataSize < 16) return buf
    val masks = byteArrayOf(4, 4, 6, 6, 0, 0, 7, 7, 4, 4, 0, 0, 4, 4, 0, 0)
    var curPos = 0
    var fileOffset = fileOffsetIn ushr 4
    while (curPos <= dataSize - 16) {
      val byteMask = (buf[curPos].toInt() and 0x1F) - 0x10
      if (byteMask >= 0) {
        val cmdMask = masks[byteMask].toInt()
        if (cmdMask != 0) {
          for (i in 0..2) {
            if ((cmdMask and (1 shl i)) != 0) {
              val startPos = i * 41 + 5
              val opType = getBitsLe(buf, curPos, startPos + 37, 4)
              if (opType == 5) {
                val offset = getBitsLe(buf, curPos, startPos + 13, 20)
                setBitsLe(buf, curPos, (offset - fileOffset) and 0xFFFFF, startPos + 13, 20)
              }
            }
          }
        }
      }
      curPos += 16
      fileOffset++
    }
    return buf
  }

  private fun getBitsLe(buf: ByteArray, base: Int, bitPos: Int, bitCount: Int): Int {
    val bytePos = base + (bitPos ushr 3)
    val shift = bitPos and 7
    var v = (buf[bytePos].toInt() and 0xFF)
    if (bytePos + 1 < buf.size) v = v or ((buf[bytePos + 1].toInt() and 0xFF) shl 8)
    if (bytePos + 2 < buf.size) v = v or ((buf[bytePos + 2].toInt() and 0xFF) shl 16)
    if (bytePos + 3 < buf.size) v = v or ((buf[bytePos + 3].toInt() and 0xFF) shl 24)
    return (v ushr shift) and ((1 shl bitCount) - 1)
  }

  private fun setBitsLe(buf: ByteArray, base: Int, value: Int, bitPos: Int, bitCount: Int) {
    val bytePos = base + (bitPos ushr 3)
    val shift = bitPos and 7
    val mask = ((1 shl bitCount) - 1) shl shift
    val ins = (value shl shift) and mask
    for (i in 0 until 4) {
      if (bytePos + i >= buf.size) break
      val bm = (mask ushr (i * 8)) and 0xFF
      if (bm != 0) {
        val cur = buf[bytePos + i].toInt() and 0xFF
        buf[bytePos + i] = ((cur and bm.inv()) or ((ins ushr (i * 8)) and bm)).toByte()
      }
    }
  }

  private fun applyDelta(buf: ByteArray, channels: Int): ByteArray {
    val dataSize = buf.size
    if (dataSize > VM_GLOBAL_ADDR / 2) return buf
    if (channels == 0) return ByteArray(dataSize)
    if (channels < 0 || channels > 1024) return buf
    val out = ByteArray(dataSize)
    var srcPos = 0
    for (curChannel in 0 until channels) {
      var prevByte = 0
      var destPos = curChannel
      while (destPos < dataSize) {
        prevByte = (prevByte - (buf[srcPos++].toInt() and 0xFF)) and 0xFF
        out[destPos] = prevByte.toByte()
        destPos += channels
      }
    }
    return out
  }

  private fun applyRgb(buf: ByteArray, width: Int, posR: Int): ByteArray {
    val dataSize = buf.size
    if (dataSize > VM_GLOBAL_ADDR / 2 || width < 3 || posR < 0 || posR > 2) return buf
    val out = ByteArray(dataSize)
    var srcPos = 0
    for (curChannel in 0 until 3) {
      var prevByte = 0
      var i = curChannel
      while (i < dataSize) {
        val upperPos = i - width
        val predicted =
          if (upperPos >= 3) {
            val upperByte = out[upperPos].toInt() and 0xFF
            val upperLeftByte = out[upperPos - 3].toInt() and 0xFF
            val p = prevByte + upperByte - upperLeftByte
            val pa = kotlin.math.abs(p - prevByte)
            val pb = kotlin.math.abs(p - upperByte)
            val pc = kotlin.math.abs(p - upperLeftByte)
            when {
              pa <= pb && pa <= pc -> prevByte
              pb <= pc -> upperByte
              else -> upperLeftByte
            }
          } else {
            prevByte
          }
        prevByte = (predicted - (buf[srcPos++].toInt() and 0xFF)) and 0xFF
        out[i] = prevByte.toByte()
        i += 3
      }
    }
    val border = dataSize - 2
    var i = posR
    while (i < border) {
      val g = out[i + 1].toInt() and 0xFF
      out[i] = ((out[i].toInt() + g) and 0xFF).toByte()
      out[i + 2] = ((out[i + 2].toInt() + g) and 0xFF).toByte()
      i += 3
    }
    return out
  }

  private fun applyAudio(buf: ByteArray, channels: Int): ByteArray {
    val dataSize = buf.size
    if (channels <= 0 || channels > 128 || dataSize > VM_GLOBAL_ADDR / 2) return buf
    val out = ByteArray(dataSize)
    var srcPos = 0
    for (curChannel in 0 until channels) {
      var prevByte = 0
      var prevDelta = 0
      val dif = IntArray(7)
      var d1 = 0
      var d2 = 0
      var d3 = 0
      var k1 = 0
      var k2 = 0
      var k3 = 0
      var byteCount = 0
      var destPos = curChannel
      while (destPos < dataSize) {
        d3 = d2
        d2 = prevDelta - d1
        d1 = prevDelta
        var predicted = 8 * prevByte + k1 * d1 + k2 * d2 + k3 * d3
        predicted = (predicted ushr 3) and 0xFF
        val curByte = buf[srcPos++].toInt() and 0xFF
        predicted = (predicted - curByte) and 0xFF
        out[destPos] = predicted.toByte()
        prevDelta = (predicted - prevByte).toByte().toInt()
        prevByte = predicted
        val d = (curByte.toByte().toInt()) shl 3
        dif[0] += kotlin.math.abs(d)
        dif[1] += kotlin.math.abs(d - d1)
        dif[2] += kotlin.math.abs(d + d1)
        dif[3] += kotlin.math.abs(d - d2)
        dif[4] += kotlin.math.abs(d + d2)
        dif[5] += kotlin.math.abs(d - d3)
        dif[6] += kotlin.math.abs(d + d3)
        if ((byteCount and 0x1F) == 0) {
          var minDif = dif[0]
          var numMinDif = 0
          dif[0] = 0
          for (j in 1 until 7) {
            if (dif[j] < minDif) {
              minDif = dif[j]
              numMinDif = j
            }
            dif[j] = 0
          }
          when (numMinDif) {
            1 -> if (k1 >= -16) k1--
            2 -> if (k1 < 16) k1++
            3 -> if (k2 >= -16) k2--
            4 -> if (k2 < 16) k2++
            5 -> if (k3 >= -16) k3--
            6 -> if (k3 < 16) k3++
          }
        }
        byteCount++
        destPos += channels
      }
    }
    return out
  }

  private fun applyUpcase(buf: ByteArray): ByteArray {
    val out = java.io.ByteArrayOutputStream(buf.size)
    var i = 0
    while (i < buf.size) {
      val b = buf[i++].toInt() and 0xFF
      if (b == 2 && i < buf.size) {
        val next = buf[i++].toInt() and 0xFF
        if (next == 2) out.write(2) else out.write(next - 32)
      } else {
        out.write(b)
      }
    }
    return out.toByteArray()
  }

  // ---- Strictly bounded RarVM bytecode interpreter for non-standard RAR3 filters ----

  private class VmBitReader(private val data: ByteArray) {
    private var bitPos = 0
    val totalBits: Int
      get() = data.size * 8

    fun remainingBits(): Int = totalBits - bitPos

    fun readBits(n: Int): Int {
      if (n <= 0) return 0
      if (bitPos + n > totalBits) throw IOException("Truncated RAR3 VM bytecode")
      var v = 0
      for (i in 0 until n) {
        val byteIdx = bitPos ushr 3
        val shift = 7 - (bitPos and 7)
        v = (v shl 1) or ((data[byteIdx].toInt() ushr shift) and 1)
        bitPos++
      }
      return v
    }

    fun readVmUInt32(): Int {
      return when (readBits(2)) {
        0 -> readBits(4)
        1 -> {
          val v = readBits(4)
          if (v == 0) 0xFFFFFF00.toInt() or readBits(8) else (v shl 4) or readBits(4)
        }
        2 -> readBits(16)
        else -> (readBits(16) shl 16) or readBits(16)
      }
    }
  }

  internal class VmOperand(var type: Int = 0, var data: Int = 0, var base: Int = 0)

  internal class VmCmd(
    val op: Int,
    val byteMode: Boolean,
    val op1: VmOperand,
    val op2: VmOperand,
  )

  // VM opcodes (exact RarVM opcode numbers 0..40)
  private const val VM_MOV = 0
  private const val VM_CMP = 1
  private const val VM_ADD = 2
  private const val VM_SUB = 3
  private const val VM_JZ = 4
  private const val VM_JNZ = 5
  private const val VM_INC = 6
  private const val VM_DEC = 7
  private const val VM_JMP = 8
  private const val VM_XOR = 9
  private const val VM_AND = 10
  private const val VM_OR = 11
  private const val VM_TEST = 12
  private const val VM_JS = 13
  private const val VM_JNS = 14
  private const val VM_JB = 15
  private const val VM_JBE = 16
  private const val VM_JA = 17
  private const val VM_JAE = 18
  private const val VM_PUSH = 19
  private const val VM_POP = 20
  private const val VM_CALL = 21
  private const val VM_RET = 22
  private const val VM_NOT = 23
  private const val VM_SHL = 24
  private const val VM_SHR = 25
  private const val VM_SAR = 26
  private const val VM_NEG = 27
  private const val VM_PUSHA = 28
  private const val VM_POPA = 29
  private const val VM_PUSHF = 30
  private const val VM_POPF = 31
  private const val VM_MOVZX = 32
  private const val VM_MOVSX = 33
  private const val VM_XCHG = 34
  private const val VM_MUL = 35
  private const val VM_DIV = 36
  private const val VM_ADC = 37
  private const val VM_SBB = 38
  private const val VM_PRINT = 39

  private const val VMCF_OP0 = 0
  private const val VMCF_OP1 = 1
  private const val VMCF_OP2 = 2
  private const val VMCF_BYTEMODE = 4
  private const val VMCF_JUMP = 8
  private const val VMCF_PROC = 16

  private val VM_CMD_FLAGS =
    intArrayOf(
      VMCF_OP2 or VMCF_BYTEMODE, // MOV
      VMCF_OP2 or VMCF_BYTEMODE, // CMP
      VMCF_OP2 or VMCF_BYTEMODE, // ADD
      VMCF_OP2 or VMCF_BYTEMODE, // SUB
      VMCF_OP1 or VMCF_JUMP, // JZ
      VMCF_OP1 or VMCF_JUMP, // JNZ
      VMCF_OP1 or VMCF_BYTEMODE, // INC
      VMCF_OP1 or VMCF_BYTEMODE, // DEC
      VMCF_OP1 or VMCF_JUMP, // JMP
      VMCF_OP2 or VMCF_BYTEMODE, // XOR
      VMCF_OP2 or VMCF_BYTEMODE, // AND
      VMCF_OP2 or VMCF_BYTEMODE, // OR
      VMCF_OP2 or VMCF_BYTEMODE, // TEST
      VMCF_OP1 or VMCF_JUMP, // JS
      VMCF_OP1 or VMCF_JUMP, // JNS
      VMCF_OP1 or VMCF_JUMP, // JB
      VMCF_OP1 or VMCF_JUMP, // JBE
      VMCF_OP1 or VMCF_JUMP, // JA
      VMCF_OP1 or VMCF_JUMP, // JAE
      VMCF_OP1, // PUSH
      VMCF_OP1, // POP
      VMCF_OP1 or VMCF_PROC, // CALL
      VMCF_OP0 or VMCF_PROC, // RET
      VMCF_OP1 or VMCF_BYTEMODE, // NOT
      VMCF_OP2 or VMCF_BYTEMODE, // SHL
      VMCF_OP2 or VMCF_BYTEMODE, // SHR
      VMCF_OP2 or VMCF_BYTEMODE, // SAR
      VMCF_OP1 or VMCF_BYTEMODE, // NEG
      VMCF_OP0, // PUSHA
      VMCF_OP0, // POPA
      VMCF_OP0, // PUSHF
      VMCF_OP0, // POPF
      VMCF_OP2, // MOVZX
      VMCF_OP2, // MOVSX
      VMCF_OP2 or VMCF_BYTEMODE, // XCHG
      VMCF_OP2 or VMCF_BYTEMODE, // MUL
      VMCF_OP2 or VMCF_BYTEMODE, // DIV
      VMCF_OP2 or VMCF_BYTEMODE, // ADC
      VMCF_OP2 or VMCF_BYTEMODE, // SBB
      VMCF_OP0, // PRINT
    )

  private const val OP_REG = 0
  private const val OP_INT = 1
  private const val OP_REGMEM = 2
  private const val OP_NONE = 3

  private fun decodeVmArg(br: VmBitReader, byteMode: Boolean): VmOperand {
    return if (br.readBits(1) != 0) {
      VmOperand(OP_REG, br.readBits(3))
    } else if (br.readBits(1) == 0) {
      val v = if (byteMode) br.readBits(8) else br.readVmUInt32()
      VmOperand(OP_INT, v)
    } else {
      if (br.readBits(1) == 0) {
        VmOperand(OP_REGMEM, 0, br.readBits(3))
      } else {
        val base = if (br.readBits(1) == 0) br.readBits(3) else -1
        val disp = br.readVmUInt32()
        VmOperand(OP_REGMEM, disp, base)
      }
    }
  }

  private fun decodeVmProgram(code: ByteArray): Pair<List<VmCmd>, ByteArray> {
    if (code.isEmpty()) throw IOException("Empty RAR3 VM filter code")
    var xor = 0
    for (i in 1 until code.size) xor = xor xor (code[i].toInt() and 0xFF)
    if (xor != (code[0].toInt() and 0xFF)) {
      throw IOException("Corrupted RAR3 VM filter checksum")
    }
    val br = VmBitReader(code)
    br.readBits(8) // skip XOR byte
    val staticData =
      if (br.remainingBits() >= 1 && br.readBits(1) != 0) {
        val rawDataSize = br.readVmUInt32()
        if (rawDataSize < 0 || rawDataSize >= VM_GLOBAL_SIZE - VM_FIXED_GLOBAL_SIZE) {
          throw IOException("RAR3 VM filter static data exceeds limit ($rawDataSize)")
        }
        val dataSize = rawDataSize + 1
        val out = java.io.ByteArrayOutputStream(minOf(dataSize, br.remainingBits() / 8))
        var i = 0
        while (i < dataSize && br.remainingBits() >= 8) {
          out.write(br.readBits(8))
          i++
        }
        out.toByteArray()
      } else {
        ByteArray(0)
      }
    val cmds = ArrayList<VmCmd>()
    while (br.remainingBits() >= 8) {
      if (cmds.size >= 8192) throw IOException("RAR3 VM program exceeds instruction limit")
      var op = br.readBits(4)
      if ((op and 8) != 0) op = ((op shl 2) or br.readBits(2)) - 24
      if (op !in VM_CMD_FLAGS.indices) throw IOException("Invalid RAR3 VM opcode ($op)")
      val fl = VM_CMD_FLAGS[op]
      val byteMode = (fl and VMCF_BYTEMODE) != 0 && br.readBits(1) != 0
      val opCount = fl and 3
      val op1 = if (opCount >= 1) decodeVmArg(br, byteMode) else VmOperand(OP_NONE)
      val op2 = if (opCount >= 2) decodeVmArg(br, byteMode) else VmOperand(OP_NONE)
      if ((fl and (VMCF_JUMP or VMCF_PROC)) != 0 && op1.type == OP_INT) {
        var rel = op1.data
        if (rel >= 256) rel -= 256
        else {
          if (rel >= 136) rel -= 264 else if (rel >= 16) rel -= 8 else if (rel >= 8) rel -= 16
          rel += cmds.size
        }
        op1.data = rel
      }
      cmds += VmCmd(op, byteMode, op1, op2)
    }
    cmds += VmCmd(VM_RET, false, VmOperand(OP_NONE), VmOperand(OP_NONE))
    return cmds to staticData
  }

  private fun executeCustomVm(
    filter: QueuedFilter,
    data: ByteArray,
    vmMemScratch: ByteArray?,
    cumulativeOpBudget: LongArray?,
  ): ByteArray {
    if (data.size > VM_GLOBAL_ADDR) throw IOException("RAR3 VM input block exceeds 240 KiB limit")
    val (cmds, decodedStatic) =
      filter.program.cachedDecoded
        ?: decodeVmProgram(filter.program.rawCode).also {
          filter.program.cachedDecoded = it
        }
    val staticData = if (decodedStatic.isNotEmpty()) decodedStatic else filter.program.staticData
    val mem =
      if (vmMemScratch != null && vmMemScratch.size >= VM_MEM_SIZE + 4) {
        vmMemScratch.fill(0, 0, VM_MEM_SIZE + 4)
        vmMemScratch
      } else {
        ByteArray(VM_MEM_SIZE + 4)
      }
    System.arraycopy(data, 0, mem, 0, data.size)

    val r = IntArray(8)
    for (i in 0 until 7) r[i] = filter.initR[i]
    r[3] = VM_GLOBAL_ADDR
    r[4] = data.size
    r[5] = filter.execCount
    r[7] = VM_MEM_SIZE // stack pointer

    // Write fixed global header (64 bytes) and optional global/static data.
    fun putMem32(addr: Int, v: Int) {
      val a = addr and VM_MEM_MASK
      mem[a] = v.toByte()
      mem[(a + 1) and VM_MEM_MASK] = (v ushr 8).toByte()
      mem[(a + 2) and VM_MEM_MASK] = (v ushr 16).toByte()
      mem[(a + 3) and VM_MEM_MASK] = (v ushr 24).toByte()
    }

    fun getMem32(addr: Int): Int {
      val a = addr and VM_MEM_MASK
      return (mem[a].toInt() and 0xFF) or
        ((mem[(a + 1) and VM_MEM_MASK].toInt() and 0xFF) shl 8) or
        ((mem[(a + 2) and VM_MEM_MASK].toInt() and 0xFF) shl 16) or
        ((mem[(a + 3) and VM_MEM_MASK].toInt() and 0xFF) shl 24)
    }

    val globCopy = minOf(filter.globalData.size, VM_GLOBAL_SIZE)
    if (globCopy > 0) System.arraycopy(filter.globalData, 0, mem, VM_GLOBAL_ADDR, globCopy)
    val staticStart = maxOf(globCopy, VM_FIXED_GLOBAL_SIZE)
    val statCopy = minOf(staticData.size, (VM_GLOBAL_SIZE - staticStart).coerceAtLeast(0))
    if (statCopy > 0) {
      System.arraycopy(staticData, 0, mem, VM_GLOBAL_ADDR + staticStart, statCopy)
    }
    for (i in 0 until 7) putMem32(VM_GLOBAL_ADDR + i * 4, r[i])
    putMem32(VM_GLOBAL_ADDR + 0x1C, data.size)
    putMem32(VM_GLOBAL_ADDR + 0x20, 0)
    putMem32(VM_GLOBAL_ADDR + 0x24, r[6])
    putMem32(VM_GLOBAL_ADDR + 0x28, 0)
    putMem32(VM_GLOBAL_ADDR + 0x2C, filter.execCount)

    // Push sentinel return address so top-level RET exits cleanly.
    r[7] = (r[7] - 4) and VM_MEM_MASK
    putMem32(r[7], cmds.size)

    var ip = 0
    var flags = 0 // bit 0 = CF, bit 1 = ZF, bit 31 = SF
    var steps = 0

    fun readOp(op: VmOperand, byteMode: Boolean): Int {
      val v =
        when (op.type) {
          OP_REG -> r[op.data and 7]
          OP_INT -> op.data
          OP_REGMEM -> {
            val addr = if (op.base >= 0) r[op.base and 7] + op.data else op.data
            if (byteMode) mem[addr and VM_MEM_MASK].toInt() and 0xFF else getMem32(addr)
          }
          else -> 0
        }
      return if (byteMode) v and 0xFF else v
    }

    fun writeOp(op: VmOperand, value: Int, byteMode: Boolean) {
      when (op.type) {
        OP_REG -> {
          val idx = op.data and 7
          r[idx] = if (byteMode) value and 0xFF else value
        }
        OP_REGMEM -> {
          val addr = if (op.base >= 0) r[op.base and 7] + op.data else op.data
          if (byteMode) mem[addr and VM_MEM_MASK] = value.toByte() else putMem32(addr, value)
        }
      }
    }

    fun setFlags(res: Int, byteMode: Boolean, carry: Boolean = false) {
      val v = if (byteMode) res.toByte().toInt() else res
      flags = (if (carry) 1 else 0) or (if (v == 0) 2 else 0) or (if (v < 0) Int.MIN_VALUE else 0)
    }

    while (ip in cmds.indices) {
      if (++steps > MAX_VM_OPS)
        throw IOException("RAR3 VM filter exceeded step budget ($MAX_VM_OPS)")
      if (cumulativeOpBudget != null && --cumulativeOpBudget[0] < 0L) {
        throw IOException("RAR3 archive exceeded cumulative VM step budget")
      }
      if ((steps and 0xFFF) == 0 && Thread.currentThread().isInterrupted) {
        throw InterruptedIOException("Cancelled")
      }
      val cmd = cmds[ip++]
      val bm = cmd.byteMode
      when (cmd.op) {
        VM_MOV -> writeOp(cmd.op1, readOp(cmd.op2, bm), bm)
        VM_CMP -> {
          val a = readOp(cmd.op1, bm).toLong() and 0xFFFFFFFFL
          val b = readOp(cmd.op2, bm).toLong() and 0xFFFFFFFFL
          val res = (a - b).toInt()
          setFlags(res, bm, carry = a < b)
        }
        VM_ADD -> {
          val a = readOp(cmd.op1, bm).toLong() and 0xFFFFFFFFL
          val b = readOp(cmd.op2, bm).toLong() and 0xFFFFFFFFL
          val sum = a + b
          val res = sum.toInt()
          writeOp(cmd.op1, res, bm)
          val carry = if (bm) sum > 0xFFL else sum > 0xFFFFFFFFL
          setFlags(res, bm, carry)
        }
        VM_SUB -> {
          val a = readOp(cmd.op1, bm).toLong() and 0xFFFFFFFFL
          val b = readOp(cmd.op2, bm).toLong() and 0xFFFFFFFFL
          val res = (a - b).toInt()
          writeOp(cmd.op1, res, bm)
          setFlags(res, bm, carry = a < b)
        }
        VM_JZ -> if ((flags and 2) != 0) ip = cmd.op1.data
        VM_JNZ -> if ((flags and 2) == 0) ip = cmd.op1.data
        VM_INC -> {
          val res = readOp(cmd.op1, bm) + 1
          writeOp(cmd.op1, res, bm)
          setFlags(res, bm, (flags and 1) != 0)
        }
        VM_DEC -> {
          val res = readOp(cmd.op1, bm) - 1
          writeOp(cmd.op1, res, bm)
          setFlags(res, bm, (flags and 1) != 0)
        }
        VM_JMP -> ip = cmd.op1.data
        VM_XOR -> {
          val res = readOp(cmd.op1, bm) xor readOp(cmd.op2, bm)
          writeOp(cmd.op1, res, bm)
          setFlags(res, bm)
        }
        VM_AND -> {
          val res = readOp(cmd.op1, bm) and readOp(cmd.op2, bm)
          writeOp(cmd.op1, res, bm)
          setFlags(res, bm)
        }
        VM_OR -> {
          val res = readOp(cmd.op1, bm) or readOp(cmd.op2, bm)
          writeOp(cmd.op1, res, bm)
          setFlags(res, bm)
        }
        VM_TEST -> {
          val res = readOp(cmd.op1, bm) and readOp(cmd.op2, bm)
          setFlags(res, bm)
        }
        VM_JS -> if (flags < 0) ip = cmd.op1.data
        VM_JNS -> if (flags >= 0) ip = cmd.op1.data
        VM_JB -> if ((flags and 1) != 0) ip = cmd.op1.data
        VM_JBE -> if ((flags and 3) != 0) ip = cmd.op1.data
        VM_JA -> if ((flags and 3) == 0) ip = cmd.op1.data
        VM_JAE -> if ((flags and 1) == 0) ip = cmd.op1.data
        VM_PUSH -> {
          r[7] = (r[7] - 4) and VM_MEM_MASK
          putMem32(r[7], readOp(cmd.op1, false))
        }
        VM_POP -> {
          writeOp(cmd.op1, getMem32(r[7]), false)
          r[7] = (r[7] + 4) and VM_MEM_MASK
        }
        VM_CALL -> {
          r[7] = (r[7] - 4) and VM_MEM_MASK
          putMem32(r[7], ip)
          ip = cmd.op1.data
        }
        VM_RET -> {
          if (r[7] >= VM_MEM_SIZE) break
          ip = getMem32(r[7])
          r[7] = (r[7] + 4) and VM_MEM_MASK
          if (ip >= cmds.size) break
        }
        VM_NOT -> writeOp(cmd.op1, readOp(cmd.op1, bm).inv(), bm)
        VM_SHL -> {
          val a = readOp(cmd.op1, bm)
          val b = readOp(cmd.op2, bm) and 31
          val res = a shl b
          writeOp(cmd.op1, res, bm)
          setFlags(res, bm, b > 0 && ((a shl (b - 1)) and Int.MIN_VALUE) != 0)
        }
        VM_SHR -> {
          val a = readOp(cmd.op1, bm)
          val b = readOp(cmd.op2, bm) and 31
          val res = a ushr b
          writeOp(cmd.op1, res, bm)
          setFlags(res, bm, b > 0 && ((a ushr (b - 1)) and 1) != 0)
        }
        VM_SAR -> {
          val a = if (bm) readOp(cmd.op1, true).toByte().toInt() else readOp(cmd.op1, false)
          val b = readOp(cmd.op2, bm) and 31
          val res = a shr b
          writeOp(cmd.op1, res, bm)
          setFlags(res, bm, b > 0 && ((a shr (b - 1)) and 1) != 0)
        }
        VM_NEG -> {
          val a = readOp(cmd.op1, bm)
          val res = -a
          writeOp(cmd.op1, res, bm)
          setFlags(res, bm, a != 0)
        }
        VM_PUSHA -> {
          val sp0 = r[7]
          for (i in 0 until 8) {
            val v = if (i == 7) sp0 else r[i]
            putMem32((sp0 - (i + 1) * 4) and VM_MEM_MASK, v)
          }
          r[7] = (sp0 - 32) and VM_MEM_MASK
        }
        VM_POPA -> {
          for (i in 7 downTo 0) {
            val v = getMem32(r[7])
            r[7] = (r[7] + 4) and VM_MEM_MASK
            if (i != 7) r[i] = v
          }
        }
        VM_PUSHF -> {
          r[7] = (r[7] - 4) and VM_MEM_MASK
          putMem32(r[7], flags)
        }
        VM_POPF -> {
          flags = getMem32(r[7])
          r[7] = (r[7] + 4) and VM_MEM_MASK
        }
        VM_MOVZX -> writeOp(cmd.op1, readOp(cmd.op2, true) and 0xFF, false)
        VM_MOVSX -> writeOp(cmd.op1, readOp(cmd.op2, true).toByte().toInt(), false)
        VM_XCHG -> {
          val a = readOp(cmd.op1, bm)
          val b = readOp(cmd.op2, bm)
          writeOp(cmd.op1, b, bm)
          writeOp(cmd.op2, a, bm)
        }
        VM_MUL -> writeOp(cmd.op1, readOp(cmd.op1, bm) * readOp(cmd.op2, bm), bm)
        VM_DIV -> {
          val denom = readOp(cmd.op2, bm).toLong() and 0xFFFFFFFFL
          if (denom != 0L) {
            val num = readOp(cmd.op1, bm).toLong() and 0xFFFFFFFFL
            writeOp(cmd.op1, (num / denom).toInt(), bm)
          }
        }
        VM_ADC -> {
          val c = (flags and 1).toLong()
          val a = readOp(cmd.op1, bm).toLong() and 0xFFFFFFFFL
          val b = readOp(cmd.op2, bm).toLong() and 0xFFFFFFFFL
          val sum = a + b + c
          val res = sum.toInt()
          writeOp(cmd.op1, res, bm)
          setFlags(res, bm, if (bm) sum > 0xFFL else sum > 0xFFFFFFFFL)
        }
        VM_SBB -> {
          val c = (flags and 1).toLong()
          val a = readOp(cmd.op1, bm).toLong() and 0xFFFFFFFFL
          val b = readOp(cmd.op2, bm).toLong() and 0xFFFFFFFFL
          val res = (a - b - c).toInt()
          writeOp(cmd.op1, res, bm)
          setFlags(res, bm, a < b + c)
        }
        VM_PRINT -> Unit
      }
    }

    val outPos = getMem32(VM_GLOBAL_ADDR + 0x20) and VM_MEM_MASK
    val outLen = getMem32(VM_GLOBAL_ADDR + 0x1C) and VM_MEM_MASK
    if (outPos + outLen > VM_MEM_SIZE || outLen > VM_GLOBAL_ADDR) {
      throw IOException("RAR3 VM filter produced out-of-bounds output ($outPos + $outLen)")
    }
    return mem.copyOfRange(outPos, outPos + outLen)
  }
}

// ---------------------------------------------------------------- Stateful RAR4 Decompressor (v20
// & v29)

/**
 * Stateful legacy RAR (RAR 2.0/2.6 & RAR 2.9/3.x/4.x) decompression engine supporting solid
 * archives, LZSS + canonical Huffman, PPMd Variant H mid-stream switching, and RAR3 VM
 * post-filters.
 */
internal class Rar4Decompressor {
  companion object {
    private const val MAX_WIN_SIZE = 4 shl 20 // 4 MiB max RAR3/4 sliding window
    private const val MAX_WIN_MASK = MAX_WIN_SIZE - 1
    private const val MAX_FILTERS = 1024
    private const val MAX_FILTER_BLOCK_BYTES = 0x3C000 // 240 KiB RarVM limit
    private const val MAX_STACKED_FILTERS_PER_OFFSET = 16
    private const val MAX_CONSECUTIVE_EMPTY_FILTERS = 64
    private const val MAX_CUMULATIVE_VM_OPS_PER_ENTRY = 20_000_000L
    private const val MAX_CUMULATIVE_FILTER_BYTES_PER_ENTRY = 256L shl 20
    private const val MAX_RETAINED_VM_MEMORY_BYTES =
      4 shl 20 // 4 MiB total retained filter bytecode + globals

    // RAR 2.9/3.x table sizes
    private const val NC29 = 299
    private const val DC29 = 60
    private const val LDC29 = 17
    private const val RC29 = 28
    private const val BC29 = 20
    private const val HUFF_TABLE_SIZE_29 = NC29 + DC29 + LDC29 + RC29 // 404

    // RAR 2.0 table sizes
    private const val NC20 = 298
    private const val DC20 = 48
    private const val RC20 = 28
    private const val BC20 = 19
    private const val MC20 = 257

    private val L_DECODE =
      intArrayOf(
        0,
        1,
        2,
        3,
        4,
        5,
        6,
        7,
        8,
        10,
        12,
        14,
        16,
        20,
        24,
        28,
        32,
        40,
        48,
        56,
        64,
        80,
        96,
        112,
        128,
        160,
        192,
        224,
      )
    private val L_BITS =
      intArrayOf(
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        0,
        1,
        1,
        1,
        1,
        2,
        2,
        2,
        2,
        3,
        3,
        3,
        3,
        4,
        4,
        4,
        4,
        5,
        5,
        5,
        5,
      )

    private val SD_DECODE = intArrayOf(0, 4, 8, 16, 32, 64, 128, 192)
    private val SD_BITS = intArrayOf(2, 2, 3, 4, 5, 6, 6, 6)

    private val D_BITS_20 =
      IntArray(DC20).apply {
        // Exact RAR 2.0 DBits (48 slots -> 1 MiB):
        // 0..3: 0, 4..35: (i / 2) - 1 (up to 256 KiB), 36..47: 16 (+768 KiB = 1 MiB)
        for (i in 0 until 4) this[i] = 0
        for (i in 4 until 36) this[i] = (i ushr 1) - 1
        for (i in 36 until 48) this[i] = 16
      }
    private val D_DECODE_20 =
      IntArray(DC20).apply {
        var d = 0
        for (i in 0 until DC20) {
          this[i] = d
          d += 1 shl D_BITS_20[i]
        }
      }

    private val D_BITS_29 =
      IntArray(DC29).apply {
        // Exact RAR 2.9/3.x/4.x DBits (60 slots -> 4 MiB):
        // 0..47 match RAR 2.0 (1 MiB); 48..59 add 12 × 256 KiB = +3 MiB -> 4 MiB exact.
        for (i in 0 until 4) this[i] = 0
        for (i in 4 until 36) this[i] = (i ushr 1) - 1
        for (i in 36 until 48) this[i] = 16
        for (i in 48 until 60) this[i] = 18
      }
    private val D_DECODE_29 =
      IntArray(DC29).apply {
        var d = 0
        for (i in 0 until DC29) {
          this[i] = d
          d += 1 shl D_BITS_29[i]
        }
      }
  }

  // Sliding window (4 MiB max, allocated lazily & zeroed only up to dirtyHighWater)
  private var window = ByteArray(0)
  private var winMask = 0
  private var winPos = 0
  private var dirtyHighWater = 0
  private var unpWrittenTotal = 0L

  // LZSS persistent history across solid files
  private val oldDist = IntArray(4)
  private var oldDistPtr = 0
  private var lastDist = 0
  private var lastLength = 0
  private var lowDistRepCount = 0
  private var prevLowDist = 0

  // RAR 2.9 Huffman & PPMd state
  private val oldTable29 = IntArray(HUFF_TABLE_SIZE_29)
  private val ld29 = Rar4HuffmanTable()
  private val dd29 = Rar4HuffmanTable()
  private val ldd29 = Rar4HuffmanTable()
  private val rd29 = Rar4HuffmanTable()
  private val bd29 = Rar4HuffmanTable()
  private val ppmd = Rar4PpmdDecoder()
  private var inPpmdMode = false
  private var tablesRead29 = false

  // RAR3 VM filter state
  private val filterPrograms = ArrayList<Rar4VmFilters.FilterProgram>()
  private val oldFilterLengths = ArrayList<Int>()
  private val filterExecCounts = ArrayList<Int>()
  private val filterQueue = ArrayDeque<Rar4VmFilters.QueuedFilter>()
  private var retainedVmProgramBytes = 0
  private var retainedQueuedGlobalBytes = 0
  private var vmMemScratch: ByteArray? = null
  private var lastFilterIndex = 0
  private var writtenFileSize = 0L

  // RAR 2.0 Huffman & Audio state
  private val oldTable20 = IntArray(NC20 + DC20 + RC20)
  private val ld20 = Rar4HuffmanTable()
  private val dd20 = Rar4HuffmanTable()
  private val rd20 = Rar4HuffmanTable()
  private val bd20 = Rar4HuffmanTable()
  private val md20 = Array(4) { Rar4HuffmanTable() }
  private var audioBlock20 = false
  private var channels20 = 1
  private var curChannel20 = 0
  private var channelDelta20 = 0
  private val audVars20 = Array(4) { AudioVar20() }

  private class AudioVar20 {
    var k1 = 0
    var k2 = 0
    var k3 = 0
    var k4 = 0
    var k5 = 0
    var d1 = 0
    var d2 = 0
    var d3 = 0
    var d4 = 0
    var lastDelta = 0
    val dif = IntArray(11)
    var byteCount = 0
    var lastChar = 0

    fun reset() {
      k1 = 0
      k2 = 0
      k3 = 0
      k4 = 0
      k5 = 0
      d1 = 0
      d2 = 0
      d3 = 0
      d4 = 0
      lastDelta = 0
      dif.fill(0)
      byteCount = 0
      lastChar = 0
    }
  }

  fun close() {
    ppmd.close()
    window = ByteArray(0)
    vmMemScratch = null
    filterPrograms.clear()
    filterQueue.clear()
    retainedVmProgramBytes = 0
    retainedQueuedGlobalBytes = 0
    dirtyHighWater = 0
  }

  private fun ensureWindow(requiredSize: Int, resetSolid: Boolean) {
    var target = 65536
    val clamped = requiredSize.coerceIn(65536, MAX_WIN_SIZE)
    while (target < clamped) target = target shl 1
    // Always allocate at least 4 MiB for RAR29 or 1 MiB for RAR20 so wrap offsets never collide.
    if (window.size < target) {
      val newWin =
        try {
          ByteArray(target)
        } catch (e: OutOfMemoryError) {
          throw ArchiveErrorException(
            kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
            message = "Not enough memory for RAR4 decompression window",
            cause = e,
          )
        }
      if (!resetSolid && window.isNotEmpty()) {
        val oldSize = window.size
        val copyLen = minOf(oldSize, dirtyHighWater)
        if (copyLen > 0) {
          val start = (winPos - copyLen) and (oldSize - 1)
          for (i in 0 until copyLen) {
            newWin[(newWin.size - copyLen + i)] = window[(start + i) and (oldSize - 1)]
          }
        }
        winPos = 0
        dirtyHighWater = copyLen
      } else {
        winPos = 0
        dirtyHighWater = 0
      }
      window = newWin
      winMask = target - 1
    } else if (resetSolid) {
      if (dirtyHighWater > 0) {
        window.fill(0, 0, minOf(dirtyHighWater, window.size))
        dirtyHighWater = 0
      }
      winPos = 0
    }
  }

  private fun resetStateForNonSolid() {
    oldDist.fill(0)
    oldDistPtr = 0
    lastDist = 0
    lastLength = 0
    lowDistRepCount = 0
    prevLowDist = 0
    oldTable29.fill(0)
    oldTable20.fill(0)
    inPpmdMode = false
    tablesRead29 = false
    ppmd.resetForNewFile()
    filterPrograms.clear()
    oldFilterLengths.clear()
    filterExecCounts.clear()
    filterQueue.clear()
    retainedVmProgramBytes = 0
    retainedQueuedGlobalBytes = 0
    lastFilterIndex = 0
    audioBlock20 = false
    channels20 = 1
    curChannel20 = 0
    channelDelta20 = 0
    audVars20.forEach { it.reset() }
  }

  fun openEntry(
    source: InputStream,
    unpackedSize: Long,
    unpVer: Int,
    windowSize: Int,
    isSolid: Boolean,
  ): InputStream {
    val resetSolid = !isSolid
    val allocWin =
      when {
        unpVer >= 29 -> MAX_WIN_SIZE
        unpVer >= 20 -> maxOf(windowSize, 1 shl 20)
        else ->
          throw ArchiveErrorException(
            kind = ArchiveErrorKind.RAR4_UNSUPPORTED,
            message = "Very old RAR compression version ($unpVer) isn't supported",
          )
      }
    ensureWindow(allocWin, resetSolid)
    if (resetSolid) {
      resetStateForNonSolid()
    } else {
      // Solid continuation resets per-file filter queue and file offset counter, keeping window &
      // tables.
      filterQueue.clear()
      retainedQueuedGlobalBytes = 0
      filterExecCounts.fill(0)
    }
    writtenFileSize = 0L
    val br = Rar4BitReader(source)
    return when {
      unpVer >= 29 -> Rar29EntryInputStream(br, unpackedSize, isSolid)
      else -> Rar20EntryInputStream(br, unpackedSize, isSolid)
    }
  }

  private fun insertOldDist(dist: Int) {
    oldDist[3] = oldDist[2]
    oldDist[2] = oldDist[1]
    oldDist[1] = oldDist[0]
    oldDist[0] = dist
  }

  private fun putByte(b: Byte) {
    window[winPos] = b
    winPos = (winPos + 1) and winMask
    if (winPos > dirtyHighWater) dirtyHighWater = winPos
    if (dirtyHighWater < window.size && winPos == 0) dirtyHighWater = window.size
    unpWrittenTotal++
  }

  private fun copyMatch(dist: Int, length: Int) {
    if (dist <= 0 || dist > window.size) {
      throw IOException("Invalid RAR4 match distance ($dist)")
    }
    var src = (winPos - dist) and winMask
    var dst = winPos
    val mask = winMask
    val win = window
    for (i in 0 until length) {
      win[dst] = win[src]
      src = (src + 1) and mask
      dst = (dst + 1) and mask
    }
    winPos = dst
    unpWrittenTotal += length.toLong()
    if (dirtyHighWater < window.size) {
      dirtyHighWater = minOf(window.size, maxOf(dirtyHighWater, dst))
      if (unpWrittenTotal >= window.size) dirtyHighWater = window.size
    }
  }

  // ---------------------------------------------------------------- RAR 2.9 / 3.x / 4.x Decoder

  private fun readTables29(br: Rar4BitReader) {
    lowDistRepCount = 0
    prevLowDist = 0
    br.alignToByte()
    val bitField = br.peekBits(8)
    if ((bitField and 0x80) != 0) {
      val firstByte = br.readAlignedByte()
      ppmd.decodeInit(firstByte) { br.readAlignedByte() }
      inPpmdMode = true
      tablesRead29 = true
      return
    }
    inPpmdMode = false
    val keepOld = (bitField and 0x40) != 0
    br.skipBits(2)
    if (!keepOld) oldTable29.fill(0)

    val bitLengths = IntArray(BC29)
    var i = 0
    while (i < BC29) {
      val len = br.readBits(4)
      if (len == 15) {
        val zeroCount = br.readBits(4)
        if (zeroCount == 0) {
          bitLengths[i++] = 15
        } else {
          val run = zeroCount + 2
          repeat(run) {
            if (i < BC29) bitLengths[i++] = 0
          }
        }
      } else {
        bitLengths[i++] = len
      }
    }
    bd29.build(bitLengths, 0, BC29)

    val table = IntArray(HUFF_TABLE_SIZE_29)
    i = 0
    while (i < HUFF_TABLE_SIZE_29) {
      val sym = bd29.decode(br)
      when {
        sym < 16 -> {
          table[i] = (oldTable29[i] + sym) and 0x0F
          i++
        }
        sym < 18 -> {
          val run = if (sym == 16) br.readBits(3) + 3 else br.readBits(7) + 11
          if (i == 0) throw IOException("Corrupted RAR4 Huffman repeat at index 0")
          val prev = table[i - 1]
          repeat(run) {
            if (i < HUFF_TABLE_SIZE_29) table[i++] = prev
          }
        }
        else -> {
          val run = if (sym == 18) br.readBits(3) + 3 else br.readBits(7) + 11
          repeat(run) {
            if (i < HUFF_TABLE_SIZE_29) table[i++] = 0
          }
        }
      }
    }
    System.arraycopy(table, 0, oldTable29, 0, HUFF_TABLE_SIZE_29)
    ld29.build(table, 0, NC29)
    dd29.build(table, NC29, DC29)
    ldd29.build(table, NC29 + DC29, LDC29)
    rd29.build(table, NC29 + DC29 + LDC29, RC29)
    tablesRead29 = true
  }

  private fun readFilter29Lzss(br: Rar4BitReader) {
    val firstByte = br.readBits(8)
    var length = (firstByte and 7) + 1
    if (length == 7) {
      length = br.readBits(8) + 7
    } else if (length == 8) {
      length = br.readBits(16)
    }
    if (length <= 0 || length > 65536)
      throw IOException("Invalid RAR3 VM filter payload length ($length)")
    val vmData = ByteArray(length) { br.readBits(8).toByte() }
    addVmCode(firstByte, vmData)
  }

  private fun readFilter29Ppmd(br: Rar4BitReader) {
    val firstByte = ppmd.decodeChar { br.readAlignedByte() }
    if (firstByte < 0) throw IOException("Truncated RAR3 PPMd VM filter")
    var length = (firstByte and 7) + 1
    if (length == 7) {
      val b = ppmd.decodeChar { br.readAlignedByte() }
      if (b < 0) throw IOException("Truncated RAR3 PPMd VM filter length")
      length = b + 7
    } else if (length == 8) {
      val hi = ppmd.decodeChar { br.readAlignedByte() }
      val lo = ppmd.decodeChar { br.readAlignedByte() }
      if (hi < 0 || lo < 0) throw IOException("Truncated RAR3 PPMd VM filter length")
      length = (hi shl 8) or lo
    }
    if (length <= 0 || length > 65536)
      throw IOException("Invalid RAR3 PPMd VM filter length ($length)")
    val vmData = ByteArray(length)
    for (i in 0 until length) {
      val b = ppmd.decodeChar { br.readAlignedByte() }
      if (b < 0) throw IOException("Truncated RAR3 PPMd VM filter data")
      vmData[i] = b.toByte()
    }
    addVmCode(firstByte, vmData)
  }

  private class FilterBitCursor(private val data: ByteArray) {
    private var bitPos = 0

    fun readBits(n: Int): Int {
      if (n <= 0) return 0
      if (bitPos + n > data.size * 8) throw IOException("Truncated RAR3 VM filter header")
      var v = 0
      for (i in 0 until n) {
        v = (v shl 1) or ((data[bitPos ushr 3].toInt() ushr (7 - (bitPos and 7))) and 1)
        bitPos++
      }
      return v
    }

    fun readVmUInt32(): Int =
      when (readBits(2)) {
        0 -> readBits(4)
        1 -> {
          val v = readBits(4)
          if (v == 0) 0xFFFFFF00.toInt() or readBits(8) else (v shl 4) or readBits(4)
        }
        2 -> readBits(16)
        else -> (readBits(16) shl 16) or readBits(16)
      }
  }

  private fun addVmCode(firstByte: Int, vmData: ByteArray) {
    if (filterQueue.size >= MAX_FILTERS) {
      throw IOException("RAR3 archive exceeds maximum queued VM filters ($MAX_FILTERS)")
    }
    val fc = FilterBitCursor(vmData)
    val filtPos: Int
    if ((firstByte and 0x80) != 0) {
      val rawPos = fc.readVmUInt32()
      if (rawPos == 0) {
        filterPrograms.clear()
        oldFilterLengths.clear()
        filterExecCounts.clear()
        retainedVmProgramBytes = 0
        filtPos = 0
      } else {
        filtPos = rawPos - 1
      }
    } else {
      filtPos = lastFilterIndex
    }
    if (filtPos < 0 || filtPos > filterPrograms.size || filtPos >= MAX_FILTERS) {
      throw IOException("Invalid RAR3 VM filter index ($filtPos)")
    }
    lastFilterIndex = filtPos
    val newFilter = filtPos == filterPrograms.size

    var blockStart = fc.readVmUInt32()
    if ((firstByte and 0x40) != 0) blockStart += 258
    val blockStartAbs = unpWrittenTotal + (blockStart.toLong() and 0xFFFFFFFFL)

    var stackedAtOffset = 0
    for (i in filterQueue.indices.reversed()) {
      if (filterQueue[i].blockStartAbs == blockStartAbs) {
        stackedAtOffset++
      } else if (filterQueue[i].blockStartAbs < blockStartAbs) {
        break
      }
    }
    if (stackedAtOffset >= MAX_STACKED_FILTERS_PER_OFFSET) {
      throw IOException(
        "RAR3 archive exceeds stacked VM filter limit at a single offset ($MAX_STACKED_FILTERS_PER_OFFSET)",
      )
    }

    val blockLength =
      if ((firstByte and 0x20) != 0) {
        fc.readVmUInt32()
      } else {
        if (filtPos < oldFilterLengths.size) oldFilterLengths[filtPos] else 0
      }
    if (blockLength < 0 || blockLength > MAX_FILTER_BLOCK_BYTES) {
      throw IOException("Invalid RAR3 VM filter block length ($blockLength)")
    }
    if (newFilter) {
      oldFilterLengths.add(blockLength)
      filterExecCounts.add(0)
    } else {
      oldFilterLengths[filtPos] = blockLength
    }

    val initR = IntArray(7)
    initR[3] = Rar4VmFilters.VM_GLOBAL_ADDR
    initR[4] = blockLength
    val execCount = if (newFilter) 0 else filterExecCounts[filtPos] + 1
    filterExecCounts[filtPos] = execCount
    initR[5] = execCount

    if ((firstByte and 0x10) != 0) {
      val initMask = fc.readBits(7)
      for (i in 0 until 7) {
        if ((initMask and (1 shl i)) != 0) {
          initR[i] = fc.readVmUInt32()
        }
      }
    }

    val program: Rar4VmFilters.FilterProgram
    if (newFilter) {
      val vmCodeSize = fc.readVmUInt32()
      if (vmCodeSize <= 0 || vmCodeSize >= 0x10000) {
        throw IOException("Invalid RAR3 VM code size ($vmCodeSize)")
      }
      if (
        retainedVmProgramBytes.toLong() + retainedQueuedGlobalBytes.toLong() + vmCodeSize.toLong() >
          MAX_RETAINED_VM_MEMORY_BYTES
      ) {
        throw IOException("RAR3 archive exceeds retained VM filter memory budget")
      }
      val vmCode = ByteArray(vmCodeSize) { fc.readBits(8).toByte() }
      val stdType = Rar4VmFilters.identifyStdFilter(vmCode)
      program = Rar4VmFilters.FilterProgram(stdType, vmCode, ByteArray(0))
      filterPrograms.add(program)
      retainedVmProgramBytes += vmCodeSize
    } else {
      program = filterPrograms[filtPos]
    }

    val globalData =
      if ((firstByte and 0x08) != 0) {
        val dataSize = fc.readVmUInt32()
        if (
          dataSize < 0 ||
            dataSize > Rar4VmFilters.VM_GLOBAL_SIZE - Rar4VmFilters.VM_FIXED_GLOBAL_SIZE
        ) {
          throw IOException("Invalid RAR3 VM global data size ($dataSize)")
        }
        val totalGlobal = Rar4VmFilters.VM_FIXED_GLOBAL_SIZE + dataSize
        if (
          retainedVmProgramBytes.toLong() +
            retainedQueuedGlobalBytes.toLong() +
            totalGlobal.toLong() > MAX_RETAINED_VM_MEMORY_BYTES
        ) {
          throw IOException("RAR3 archive exceeds retained VM filter memory budget")
        }
        val g = ByteArray(totalGlobal)
        for (i in 0 until dataSize) {
          g[Rar4VmFilters.VM_FIXED_GLOBAL_SIZE + i] = fc.readBits(8).toByte()
        }
        retainedQueuedGlobalBytes += totalGlobal
        g
      } else {
        ByteArray(0)
      }

    filterQueue.addLast(
      Rar4VmFilters.QueuedFilter(
        program = program,
        blockStartAbs = blockStartAbs,
        blockLength = blockLength,
        execCount = execCount,
        initR = initR,
        globalData = globalData,
      ),
    )
  }

  private inner class Rar29EntryInputStream(
    private val br: Rar4BitReader,
    private val unpackedSize: Long,
    private val isSolid: Boolean,
  ) : InputStream() {
    private var emittedForFile = 0L
    private var readAbs = unpWrittenTotal
    private var pendingOut: ByteArray? = null
    private var pendingOff = 0
    private var pendingLen = 0
    private var eof = false
    private var tablesInitialized = false
    private val vmOpBudget = LongArray(1) { MAX_CUMULATIVE_VM_OPS_PER_ENTRY }
    private var cumulativeFilterBytes = 0L

    private fun popQueuedFilter(): Rar4VmFilters.QueuedFilter {
      val f = filterQueue.removeFirst()
      retainedQueuedGlobalBytes = (retainedQueuedGlobalBytes - f.globalData.size).coerceAtLeast(0)
      return f
    }

    private fun ensureVmMemScratch(): ByteArray {
      val existing = vmMemScratch
      if (existing != null) return existing
      return try {
        ByteArray(Rar4VmFilters.VM_MEM_SIZE + 4).also { vmMemScratch = it }
      } catch (e: OutOfMemoryError) {
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
          message = "Not enough memory for RAR3 VM filter",
          cause = e,
        )
      }
    }

    private fun ensureTablesInitialized() {
      if (!tablesInitialized) {
        tablesInitialized = true
        if (!isSolid || !tablesRead29) {
          readTables29(br)
        }
      }
    }

    override fun read(): Int {
      val one = ByteArray(1)
      val n = read(one, 0, 1)
      return if (n < 0) -1 else (one[0].toInt() and 0xFF)
    }

    private var readLastTablesDone = false

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (len == 0) return 0
      if (emittedForFile >= unpackedSize) {
        finishEntryIfNeeded()
        return -1
      }
      var copied = 0
      while (copied < len && emittedForFile < unpackedSize) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
        if (pendingLen > 0) {
          val take =
            minOf(
                (len - copied).toLong(),
                pendingLen.toLong(),
                (unpackedSize - emittedForFile).coerceAtLeast(1L),
              )
              .toInt()
          System.arraycopy(pendingOut!!, pendingOff, b, off + copied, take)
          pendingOff += take
          pendingLen -= take
          copied += take
          emittedForFile += take.toLong()
          writtenFileSize += take.toLong()
          continue
        }
        if (!produceChunk()) break
      }
      if (emittedForFile >= unpackedSize) {
        finishEntryIfNeeded()
      }
      return if (copied == 0) -1 else copied
    }

    private fun finishEntryIfNeeded() {
      if (readLastTablesDone || eof) return
      readLastTablesDone = true
      if (!br.isAtEof()) {
        try {
          if (inPpmdMode) {
            val ch = ppmd.decodeChar { br.readAlignedByte() }
            if (ch == ppmd.escChar) {
              when (ppmd.decodeChar { br.readAlignedByte() }) {
                0 -> readTables29(br)
                2 -> {
                  tablesRead29 = false
                  eof = true
                }
              }
            }
          } else if (ld29.decode(br) == 256) {
            if (br.readBits(1) == 0) {
              val newTable = br.readBits(1) != 0
              tablesRead29 = !newTable
              eof = true
            } else {
              readTables29(br)
            }
          }
        } catch (_: Exception) {
          // Best-effort trailing table/EOF marker consumption for solid boundaries.
        }
      }
    }

    private fun produceChunk(): Boolean {
      var consecutiveEmptyFilters = 0
      while (true) {
        if (emittedForFile >= unpackedSize) return false
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
        ensureTablesInitialized()
        val targetAhead = minOf(unpackedSize - emittedForFile, 32768L)
        while (!eof && (unpWrittenTotal - readAbs) < targetAhead) {
          if (filterQueue.isNotEmpty() && readAbs == filterQueue.first().blockStartAbs) {
            break
          }
          decodeStep29()
        }

        // Drop any stale filters before readAbs and execute filters starting exactly at readAbs.
        while (filterQueue.isNotEmpty() && filterQueue.first().blockStartAbs < readAbs) {
          popQueuedFilter()
        }
        val firstFilter = filterQueue.firstOrNull()
        if (firstFilter != null && firstFilter.blockStartAbs == readAbs) {
          // Decode until the full filter block is in the sliding window.
          val needEnd = firstFilter.blockStartAbs + firstFilter.blockLength.toLong()
          while (!eof && unpWrittenTotal < needEnd) {
            decodeStep29()
          }
          if (unpWrittenTotal < needEnd) {
            throw IOException("Truncated RAR3 stream inside VM filter block")
          }
          popQueuedFilter()
          cumulativeFilterBytes += firstFilter.blockLength.toLong()
          if (cumulativeFilterBytes > MAX_CUMULATIVE_FILTER_BYTES_PER_ENTRY) {
            throw IOException("RAR3 archive exceeded cumulative VM filter byte limit")
          }
          val blockBytes = ByteArray(firstFilter.blockLength)
          val startWin = (winPos - (unpWrittenTotal - readAbs).toInt()) and winMask
          for (i in blockBytes.indices) {
            blockBytes[i] = window[(startWin + i) and winMask]
          }
          firstFilter.initR[6] = writtenFileSize.toInt()
          val scratch =
            if (firstFilter.program.stdType == Rar4VmFilters.StdFilter.NONE) ensureVmMemScratch()
            else null
          var transformed = Rar4VmFilters.execute(firstFilter, blockBytes, scratch, vmOpBudget)
          // Support multiple filters chained at the same blockStartAbs and blockLength.
          var stackedCount = 1
          while (
            filterQueue.isNotEmpty() &&
              filterQueue.first().blockStartAbs == firstFilter.blockStartAbs &&
              filterQueue.first().blockLength == transformed.size
          ) {
            if (++stackedCount > MAX_STACKED_FILTERS_PER_OFFSET) {
              throw IOException(
                "RAR3 archive exceeds stacked VM filter limit at a single offset ($MAX_STACKED_FILTERS_PER_OFFSET)",
              )
            }
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
            val chained = popQueuedFilter()
            cumulativeFilterBytes += chained.blockLength.toLong()
            if (cumulativeFilterBytes > MAX_CUMULATIVE_FILTER_BYTES_PER_ENTRY) {
              throw IOException("RAR3 archive exceeded cumulative VM filter byte limit")
            }
            chained.initR[6] = writtenFileSize.toInt()
            val chainedScratch =
              if (chained.program.stdType == Rar4VmFilters.StdFilter.NONE) ensureVmMemScratch()
              else null
            transformed = Rar4VmFilters.execute(chained, transformed, chainedScratch, vmOpBudget)
          }
          readAbs += firstFilter.blockLength.toLong()
          pendingOut = transformed
          pendingOff = 0
          pendingLen = transformed.size
          if (pendingLen > 0) return true
          if (++consecutiveEmptyFilters > MAX_CONSECUTIVE_EMPTY_FILTERS) {
            throw IOException("RAR3 archive exceeded consecutive empty VM filter limit")
          }
          continue
        }

        if (unpWrittenTotal == readAbs) return false

        var availLong = unpWrittenTotal - readAbs
        if (firstFilter != null && firstFilter.blockStartAbs > readAbs) {
          availLong = minOf(availLong, firstFilter.blockStartAbs - readAbs)
        }
        availLong = minOf(availLong, (unpackedSize - emittedForFile).coerceAtMost(65536L))
        val avail = availLong.toInt()
        if (avail <= 0) return false
        val out = ByteArray(avail)
        val startWin = (winPos - (unpWrittenTotal - readAbs).toInt()) and winMask
        for (i in 0 until avail) {
          out[i] = window[(startWin + i) and winMask]
        }
        readAbs += avail.toLong()
        pendingOut = out
        pendingOff = 0
        pendingLen = avail
        return true
      }
    }

    private fun decodeStep29() {
      if (inPpmdMode) {
        val ch = ppmd.decodeChar { br.readAlignedByte() }
        if (ch < 0) {
          throw IOException("Corrupted RAR4 PPMd stream")
        }
        if (ch == ppmd.escChar) {
          val nextCh = ppmd.decodeChar { br.readAlignedByte() }
          when (nextCh) {
            0 -> readTables29(br)
            2 -> {
              eof = true
              tablesRead29 = false
            }
            3 -> readFilter29Ppmd(br)
            4 -> {
              var dist = 0
              repeat(3) {
                val d = ppmd.decodeChar { br.readAlignedByte() }
                if (d < 0) throw IOException("Truncated RAR4 PPMd LZ distance")
                dist = (dist shl 8) or d
              }
              val len = ppmd.decodeChar { br.readAlignedByte() }
              if (len < 0) throw IOException("Truncated RAR4 PPMd LZ length")
              copyMatch(dist + 2, len + 32)
            }
            5 -> {
              val len = ppmd.decodeChar { br.readAlignedByte() }
              if (len < 0) throw IOException("Truncated RAR4 PPMd RLE length")
              copyMatch(1, len + 4)
            }
            else -> {
              if (nextCh < 0) throw IOException("Truncated RAR4 PPMd escape sequence")
              putByte(ch.toByte())
            }
          }
        } else {
          putByte(ch.toByte())
        }
        return
      }

      // LZSS mode
      val num = ld29.decode(br)
      when {
        num < 256 -> putByte(num.toByte())
        num >= 271 -> {
          val lenIdx = num - 271
          var length = L_DECODE[lenIdx] + 3
          val lBits = L_BITS[lenIdx]
          if (lBits > 0) length += br.readBits(lBits)

          val distNum = dd29.decode(br)
          var dist = D_DECODE_29[distNum] + 1
          val dBits = D_BITS_29[distNum]
          if (dBits > 0) {
            if (distNum > 9) {
              if (dBits > 4) dist += br.readBits(dBits - 4) shl 4
              if (lowDistRepCount > 0) {
                lowDistRepCount--
                dist += prevLowDist
              } else {
                val lowDist = ldd29.decode(br)
                if (lowDist == 16) {
                  lowDistRepCount = 15
                  dist += prevLowDist
                } else {
                  dist += lowDist
                  prevLowDist = lowDist
                }
              }
            } else {
              dist += br.readBits(dBits)
            }
          }
          if (dist >= 0x2000) {
            length++
            if (dist >= 0x40000) length++
          }
          insertOldDist(dist)
          lastDist = dist
          lastLength = length
          copyMatch(dist, length)
        }
        num == 256 -> {
          // End of block / end of file (ReadEndOfBlock):
          // bit 0 == 1 -> NewTable = true in same file
          // bit 0 == 0 -> NewFile = true, bit 1 == NewTable (tablesRead29 = !newTable)
          if (br.readBits(1) == 0) {
            val newTable = br.readBits(1) != 0
            tablesRead29 = !newTable
            eof = true
          } else {
            readTables29(br)
          }
        }
        num == 257 -> readFilter29Lzss(br)
        num == 258 -> {
          if (lastLength > 0) copyMatch(lastDist, lastLength)
        }
        num < 263 -> {
          val distNum = num - 259
          val dist = oldDist[distNum]
          for (i in distNum downTo 1) oldDist[i] = oldDist[i - 1]
          oldDist[0] = dist
          val lenNum = rd29.decode(br)
          var length = L_DECODE[lenNum] + 2
          val lBits = L_BITS[lenNum]
          if (lBits > 0) length += br.readBits(lBits)
          lastDist = dist
          lastLength = length
          copyMatch(dist, length)
        }
        else -> {
          // 263..270: short 2-byte match
          val idx = num - 263
          var dist = SD_DECODE[idx] + 1
          val bits = SD_BITS[idx]
          if (bits > 0) dist += br.readBits(bits)
          insertOldDist(dist)
          lastDist = dist
          lastLength = 2
          copyMatch(dist, 2)
        }
      }
    }
  }

  // ---------------------------------------------------------------- RAR 2.0 / 2.6 Decoder

  private fun readTables20(br: Rar4BitReader) {
    val bitLengths = IntArray(BC20)
    val flag = br.readBits(2)
    audioBlock20 = (flag and 2) != 0
    if ((flag and 1) == 0) oldTable20.fill(0)
    val tableSize: Int
    if (audioBlock20) {
      channels20 = br.readBits(2) + 1
      if (curChannel20 >= channels20) curChannel20 = 0
      tableSize = MC20 * channels20
    } else {
      tableSize = NC20 + DC20 + RC20
    }
    for (i in 0 until BC20) bitLengths[i] = br.readBits(4)
    bd20.build(bitLengths, 0, BC20)

    val table = IntArray(tableSize)
    var i = 0
    while (i < tableSize) {
      val sym = bd20.decode(br)
      when {
        sym < 16 -> {
          table[i] = ((if (audioBlock20) 0 else oldTable20[i]) + sym) and 0x0F
          i++
        }
        sym == 16 -> {
          val run = br.readBits(2) + 3
          if (i == 0) throw IOException("Corrupted RAR2.0 Huffman repeat")
          val prev = table[i - 1]
          repeat(run) { if (i < tableSize) table[i++] = prev }
        }
        sym == 17 -> {
          val run = br.readBits(3) + 3
          repeat(run) { if (i < tableSize) table[i++] = 0 }
        }
        else -> {
          val run = br.readBits(7) + 11
          repeat(run) { if (i < tableSize) table[i++] = 0 }
        }
      }
    }
    if (audioBlock20) {
      for (c in 0 until channels20) {
        md20[c].build(table, c * MC20, MC20)
      }
    } else {
      System.arraycopy(table, 0, oldTable20, 0, tableSize)
      ld20.build(table, 0, NC20)
      dd20.build(table, NC20, DC20)
      rd20.build(table, NC20 + DC20, RC20)
    }
  }

  private fun decodeAudio20(deltaIn: Int): Byte {
    val v = audVars20[curChannel20]
    v.byteCount++
    v.d4 = v.d3
    v.d3 = v.d2
    v.d2 = v.lastDelta - v.d1
    v.d1 = v.lastDelta
    var pch =
      8 * v.lastChar + v.k1 * v.d1 + v.k2 * v.d2 + v.k3 * v.d3 + v.k4 * v.d4 + v.k5 * channelDelta20
    pch = (pch ushr 3) and 0xFF
    val ch = (pch - deltaIn) and 0xFF
    val d = (deltaIn.toByte().toInt()) shl 3
    v.dif[0] += kotlin.math.abs(d)
    v.dif[1] += kotlin.math.abs(d - v.d1)
    v.dif[2] += kotlin.math.abs(d + v.d1)
    v.dif[3] += kotlin.math.abs(d - v.d2)
    v.dif[4] += kotlin.math.abs(d + v.d2)
    v.dif[5] += kotlin.math.abs(d - v.d3)
    v.dif[6] += kotlin.math.abs(d + v.d3)
    v.dif[7] += kotlin.math.abs(d - v.d4)
    v.dif[8] += kotlin.math.abs(d + v.d4)
    v.dif[9] += kotlin.math.abs(d - channelDelta20)
    v.dif[10] += kotlin.math.abs(d + channelDelta20)
    channelDelta20 = (ch - v.lastChar).toByte().toInt()
    v.lastDelta = channelDelta20
    v.lastChar = ch
    if ((v.byteCount and 0x1F) == 0) {
      var minDif = v.dif[0]
      var numMinDif = 0
      v.dif[0] = 0
      for (i in 1 until 11) {
        if (v.dif[i] < minDif) {
          minDif = v.dif[i]
          numMinDif = i
        }
        v.dif[i] = 0
      }
      when (numMinDif) {
        1 -> if (v.k1 >= -16) v.k1--
        2 -> if (v.k1 < 16) v.k1++
        3 -> if (v.k2 >= -16) v.k2--
        4 -> if (v.k2 < 16) v.k2++
        5 -> if (v.k3 >= -16) v.k3--
        6 -> if (v.k3 < 16) v.k3++
        7 -> if (v.k4 >= -16) v.k4--
        8 -> if (v.k4 < 16) v.k4++
        9 -> if (v.k5 >= -16) v.k5--
        10 -> if (v.k5 < 16) v.k5++
      }
    }
    return ch.toByte()
  }

  private inner class Rar20EntryInputStream(
    private val br: Rar4BitReader,
    private val unpackedSize: Long,
    private val isSolid: Boolean,
  ) : InputStream() {
    private var emittedForFile = 0L
    private var readAbs = unpWrittenTotal
    private var tablesInitialized = false

    override fun read(): Int {
      val one = ByteArray(1)
      val n = read(one, 0, 1)
      return if (n < 0) -1 else (one[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      if (len == 0) return 0
      if (emittedForFile >= unpackedSize) return -1
      if (!tablesInitialized) {
        tablesInitialized = true
        if (!isSolid) readTables20(br)
      }
      var copied = 0
      while (copied < len && emittedForFile < unpackedSize) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
        val targetAhead = minOf(unpackedSize - emittedForFile, 16384L)
        while ((unpWrittenTotal - readAbs) < targetAhead) {
          if (audioBlock20) {
            val sym = md20[curChannel20].decode(br)
            if (sym == 256) {
              readTables20(br)
              break
            }
            putByte(decodeAudio20(sym))
            if (++curChannel20 == channels20) curChannel20 = 0
          } else {
            val num = ld20.decode(br)
            when {
              num < 256 -> putByte(num.toByte())
              num > 269 -> {
                val idx = num - 270
                var length = L_DECODE[idx] + 3
                val lBits = L_BITS[idx]
                if (lBits > 0) length += br.readBits(lBits)
                val distNum = dd20.decode(br)
                var dist = D_DECODE_20[distNum] + 1
                val dBits = D_BITS_20[distNum]
                if (dBits > 0) dist += br.readBits(dBits)
                if (dist >= 0x2000) {
                  length++
                  if (dist >= 0x40000) length++
                }
                insertOldDist(dist)
                lastDist = dist
                lastLength = length
                copyMatch(dist, length)
              }
              num == 269 -> {
                readTables20(br)
                break
              }
              num == 256 -> {
                if (lastLength > 0) copyMatch(lastDist, lastLength)
              }
              num < 261 -> {
                val distNum = num - 257
                val dist = oldDist[distNum]
                for (i in distNum downTo 1) oldDist[i] = oldDist[i - 1]
                oldDist[0] = dist
                val lenNum = rd20.decode(br)
                var length = L_DECODE[lenNum] + 2
                val lBits = L_BITS[lenNum]
                if (lBits > 0) length += br.readBits(lBits)
                if (dist >= 0x101) {
                  length++
                  if (dist >= 0x2000) {
                    length++
                    if (dist >= 0x40000) length++
                  }
                }
                lastDist = dist
                lastLength = length
                copyMatch(dist, length)
              }
              else -> {
                val idx = num - 261
                var dist = SD_DECODE[idx] + 1
                val bits = SD_BITS[idx]
                if (bits > 0) dist += br.readBits(bits)
                insertOldDist(dist)
                lastDist = dist
                lastLength = 2
                copyMatch(dist, 2)
              }
            }
          }
        }
        val avail =
          minOf(
              unpWrittenTotal - readAbs,
              (len - copied).toLong(),
              (unpackedSize - emittedForFile).coerceAtMost(65536L),
            )
            .toInt()
        if (avail <= 0) break
        val startWin = (winPos - (unpWrittenTotal - readAbs).toInt()) and winMask
        for (i in 0 until avail) {
          b[off + copied + i] = window[(startWin + i) and winMask]
        }
        readAbs += avail.toLong()
        copied += avail
        emittedForFile += avail.toLong()
      }
      return if (copied == 0) -1 else copied
    }
  }
}
