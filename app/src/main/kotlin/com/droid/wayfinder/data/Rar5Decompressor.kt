// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0
//
// Clean-room Kotlin implementation of RAR 5.0 decompression (LZSS + canonical Huffman + V5
// post-filters),
// referencing the public RAR 5.0 format specification and BSD-2-Clause nwaples/rardecode &
// libarchive.

package com.droid.wayfinder.data

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Bit-bounded reader for RAR5 compressed blocks. Each RAR5 compression block declares its exact bit
 * length in its block header; reading past that bit limit signals end-of-block (`-1`) so the
 * decoder transitions to the next block header.
 */
internal class Rar5BitReader(private var source: InputStream) {
  private var bitCache: Int = 0
  private var bitsInCache: Int = 0
  private var unreadBitsAllowedFromSource: Int = 0

  fun reset(newSource: InputStream) {
    source = newSource
    bitCache = 0
    bitsInCache = 0
    unreadBitsAllowedFromSource = 0
  }

  fun setBlockBitLimit(totalBlockBits: Int) {
    unreadBitsAllowedFromSource = totalBlockBits
    bitsInCache = 0
    bitCache = 0
  }

  fun unreadBits(count: Int) {
    bitsInCache += count
  }

  /**
   * Reads an unaligned or byte-aligned raw byte directly (used for block headers). Returns -1 on
   * stream EOF.
   */
  fun readHeaderByteOrEof(): Int {
    if (bitsInCache == 0) {
      return source.read()
    }
    return readBitsOrBlockEof(8)
  }

  fun readHeaderByteStrict(): Int {
    val b = readHeaderByteOrEof()
    if (b < 0) throw EOFException("Unexpected end of RAR5 compressed stream")
    return b
  }

  /**
   * Reads [n] bits (`1..24`). Returns `-1` when the current RAR5 block's bit limit is reached, or
   * throws [IOException] if the underlying packed stream ends prematurely before the block bit
   * limit.
   */
  fun readBitsOrBlockEof(n: Int): Int {
    if (n == 0) return 0
    while (bitsInCache < n) {
      if (unreadBitsAllowedFromSource == 0) {
        return -1
      }
      val c = source.read()
      if (c < 0) {
        throw IOException("Truncated RAR5 compressed data block")
      }
      bitCache = (bitCache shl 8) or (c and 0xFF)
      bitsInCache += 8
      unreadBitsAllowedFromSource -= 8
      if (unreadBitsAllowedFromSource < 0) {
        val extraBits = -unreadBitsAllowedFromSource
        unreadBitsAllowedFromSource = 0
        bitCache = bitCache ushr extraBits
        bitsInCache -= extraBits
      }
    }
    bitsInCache -= n
    return (bitCache ushr bitsInCache) and ((1 shl n) - 1)
  }

  fun readBitsStrict(n: Int): Int {
    val v = readBitsOrBlockEof(n)
    if (v < 0) throw IOException("Unexpected end of RAR5 Huffman block")
    return v
  }
}

/** Canonical 15-bit Huffman decoder with 10-bit fast lookup table for RAR5 symbol streams. */
internal class Rar5HuffmanDecoder {
  private val limit = IntArray(MAX_CODE_LENGTH + 1)
  private val pos = IntArray(MAX_CODE_LENGTH + 1)
  private var symbols = IntArray(0)
  private var minLen: Int = 0
  private var quickBits: Int = 0
  private val quickLen = IntArray(MAX_QUICK_SIZE)
  private val quickSym = IntArray(MAX_QUICK_SIZE)

  fun init(codeLengths: ByteArray, offset: Int, length: Int) {
    val count = IntArray(MAX_CODE_LENGTH + 1)
    for (i in 0 until length) {
      val len = codeLengths[offset + i].toInt() and 0xFF
      if (len == 0) continue
      if (len > MAX_CODE_LENGTH) throw IOException("Invalid RAR5 Huffman code length ($len)")
      count[len]++
    }

    pos[0] = 0
    limit[0] = 0
    minLen = 0
    for (i in 1..MAX_CODE_LENGTH) {
      val nextLimit = limit[i - 1] + (count[i] shl (MAX_CODE_LENGTH - i))
      if (nextLimit > 0x8000) {
        throw IOException("Oversubscribed RAR5 Huffman tree")
      }
      limit[i] = nextLimit
      pos[i] = pos[i - 1] + count[i - 1]
      if (minLen == 0 && limit[i] > 0) {
        minLen = i
      }
    }

    if (symbols.size < length) {
      symbols = IntArray(length)
    } else {
      symbols.fill(0, 0, length)
    }

    val curPos = pos.copyOf()
    for (i in 0 until length) {
      val len = codeLengths[offset + i].toInt() and 0xFF
      if (len != 0) {
        symbols[curPos[len]] = i
        curPos[len]++
      }
    }

    quickBits = if (length >= 298) MAX_QUICK_BITS else (MAX_QUICK_BITS - 3)
    val quickSize = 1 shl quickBits
    var bits = 1
    for (i in 0 until quickSize) {
      val v = i shl (MAX_CODE_LENGTH - quickBits)
      while (v >= limit[bits] && bits < MAX_CODE_LENGTH) {
        bits++
      }
      quickLen[i] = bits
      val dist = (v - limit[bits - 1]) ushr (MAX_CODE_LENGTH - bits)
      val symIdx = pos[bits] + dist
      quickSym[i] = if (symIdx < length) symbols[symIdx] else 0
    }
  }

  /**
   * Decodes the next Huffman symbol, or returns `-1` if the block bit limit has been reached
   * cleanly.
   */
  fun readSymbolOrBlockEof(br: Rar5BitReader, tableSymbolCount: Int): Int {
    if (minLen == 0) {
      val probe = br.readBitsOrBlockEof(1)
      if (probe < 0) return -1
      throw IOException("Corrupted RAR5 Huffman stream (empty table)")
    }
    val peek = br.readBitsOrBlockEof(MAX_CODE_LENGTH)
    val bits: Int
    val v: Int
    if (peek < 0) {
      var acc = 0
      var foundBits = 0
      for (bLen in 1..MAX_CODE_LENGTH) {
        val bit = br.readBitsOrBlockEof(1)
        if (bit < 0) {
          if (bLen == 1) return -1
          throw IOException("Truncated Huffman symbol at end of RAR5 block")
        }
        acc = acc or (bit shl (MAX_CODE_LENGTH - bLen))
        if (acc < limit[bLen]) {
          foundBits = bLen
          break
        }
      }
      if (foundBits == 0) throw IOException("Invalid RAR5 Huffman code at end of block")
      bits = foundBits
      v = acc
    } else {
      v = peek
      if (v < limit[quickBits]) {
        val idx = v ushr (MAX_CODE_LENGTH - quickBits)
        br.unreadBits(MAX_CODE_LENGTH - quickLen[idx])
        return quickSym[idx]
      }
      var foundBits = MAX_CODE_LENGTH
      for (bLen in minLen until MAX_CODE_LENGTH) {
        if (v < limit[bLen]) {
          br.unreadBits(MAX_CODE_LENGTH - bLen)
          foundBits = bLen
          break
        }
      }
      bits = foundBits
    }

    val dist = (v - limit[bits - 1]) ushr (MAX_CODE_LENGTH - bits)
    val symIdx = pos[bits] + dist
    if (symIdx < 0 || symIdx >= tableSymbolCount) {
      throw IOException("RAR5 Huffman symbol index out of bounds")
    }
    return symbols[symIdx]
  }

  companion object {
    private const val MAX_CODE_LENGTH = 15
    private const val MAX_QUICK_BITS = 10
    private const val MAX_QUICK_SIZE = 1 shl MAX_QUICK_BITS

    fun readCodeLengthTable(br: Rar5BitReader, codeLengths: ByteArray, tableLen: Int) {
      val bitLength = ByteArray(20)
      var i = 0
      while (i < 20) {
        val n = br.readBitsStrict(4)
        if (n == 0x0F) {
          val zeroCount = br.readBitsStrict(4)
          if (zeroCount > 0) {
            i += zeroCount + 2
            continue
          }
        }
        bitLength[i] = n.toByte()
        i++
      }

      val preTree = Rar5HuffmanDecoder()
      preTree.init(bitLength, 0, 20)

      i = 0
      while (i < tableLen) {
        val sym = preTree.readSymbolOrBlockEof(br, 20)
        if (sym < 0) throw IOException("Truncated RAR5 Huffman code-length table")
        if (sym < 16) {
          codeLengths[i] = sym.toByte()
          i++
          continue
        }
        val repeatCount =
          when (sym) {
            16,
            18 -> br.readBitsStrict(3) + 3
            else -> br.readBitsStrict(7) + 11
          }
        val repeatVal: Byte =
          if (sym < 18) {
            if (i == 0) throw IOException("RAR5 code-length repeat before first symbol")
            codeLengths[i - 1]
          } else {
            0
          }
        var rem = repeatCount
        while (rem > 0 && i < tableLen) {
          codeLengths[i] = repeatVal
          i++
          rem--
        }
      }
    }
  }
}

/**
 * Queued RAR5 post-decompression byte filter (`DELTA`, `E8`, `E8E9`, `ARM`) keyed by absolute
 * 64-bit file offset [blockStart] (matching unrar's `BlockStart`) so filters that cross circular
 * window wraps or trigger nested `fillWindow()` calls never drift.
 */
internal class Rar5FilterBlock(
  val blockStart: Long,
  val length: Int,
  val type: Int,
  val channels: Int = 0,
) {
  fun apply(
    input: ByteArray,
    length: Int,
    fileOffset: Long,
    deltaOut: ByteArray? = null,
  ): ByteArray =
    when (type) {
      FILTER_DELTA -> applyDelta(channels, input, length, deltaOut)
      FILTER_E8 -> applyE8(0xE8.toByte(), input, length, fileOffset)
      FILTER_E8E9 -> applyE8(0xE9.toByte(), input, length, fileOffset)
      FILTER_ARM -> applyArm(input, length, fileOffset)
      else -> throw IOException("Unsupported RAR5 post-filter ($type)")
    }

  companion object {
    const val FILTER_DELTA = 0
    const val FILTER_E8 = 1
    const val FILTER_E8E9 = 2
    const val FILTER_ARM = 3
    private const val E8_FILE_SIZE = 0x1000000
    private const val E8_FILE_MASK = E8_FILE_SIZE - 1

    private fun applyDelta(
      channels: Int,
      buf: ByteArray,
      len: Int,
      reuseOut: ByteArray?,
    ): ByteArray {
      val out = if (reuseOut != null && reuseOut.size >= len) reuseOut else ByteArray(len)
      var srcIdx = 0
      for (ch in 0 until channels) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
        var acc = 0
        var dstIdx = ch
        var iter = 0
        while (dstIdx < len) {
          if ((++iter and 0xFFFF) == 0 && Thread.currentThread().isInterrupted) {
            throw InterruptedIOException("Cancelled")
          }
          acc = (acc - (buf[srcIdx].toInt() and 0xFF)) and 0xFF
          srcIdx++
          out[dstIdx] = acc.toByte()
          dstIdx += channels
        }
      }
      return out
    }

    internal fun applyE8(secondOpcode: Byte, buf: ByteArray, startOffset: Long): ByteArray =
      applyE8(secondOpcode, buf, buf.size, startOffset)

    internal fun applyE8(
      secondOpcode: Byte,
      buf: ByteArray,
      len: Int,
      startOffset: Long,
    ): ByteArray {
      var curPos = 0
      // 64-bit modular arithmetic prevents signed 32-bit overflow at file offsets >= 2 GiB.
      var off = (startOffset and E8_FILE_MASK.toLong()).toInt()
      val leBuf = ByteBuffer.wrap(buf, 0, len).order(ByteOrder.LITTLE_ENDIAN)
      while (len - curPos >= 5) {
        if ((curPos and 0xFFFF) == 0 && Thread.currentThread().isInterrupted) {
          throw InterruptedIOException("Cancelled")
        }
        val op = buf[curPos]
        curPos++
        off = (off + 1) and E8_FILE_MASK
        if (op != 0xE8.toByte() && op != secondOpcode) continue
        val addr = leBuf.getInt(curPos)
        if (addr < 0) {
          if (addr + off >= 0) {
            leBuf.putInt(curPos, addr + E8_FILE_SIZE)
          }
        } else if (addr < E8_FILE_SIZE) {
          leBuf.putInt(curPos, addr - off)
        }
        curPos += 4
        off = (off + 4) and E8_FILE_MASK
      }
      return buf
    }

    internal fun applyArm(buf: ByteArray, startOffset: Long): ByteArray =
      applyArm(buf, buf.size, startOffset)

    internal fun applyArm(buf: ByteArray, len: Int, startOffset: Long): ByteArray {
      var i = 0
      while (len - i > 3) {
        if ((i and 0xFFFF) == 0 && Thread.currentThread().isInterrupted) {
          throw InterruptedIOException("Cancelled")
        }
        if (buf[i + 3] == 0xEB.toByte()) {
          var n =
            (buf[i].toInt() and 0xFF) or
              ((buf[i + 1].toInt() and 0xFF) shl 8) or
              ((buf[i + 2].toInt() and 0xFF) shl 16)
          val rel = ((startOffset + i.toLong()) ushr 2).toInt()
          n -= rel
          buf[i] = n.toByte()
          buf[i + 1] = (n ushr 8).toByte()
          buf[i + 2] = (n ushr 16).toByte()
        }
        i += 4
      }
      return buf
    }
  }
}

/**
 * Stateful RAR5 LZSS + Huffman + post-filter decompression engine. Can be reused across solid
 * entries so the sliding dictionary and repeat-offset history persist.
 */
internal class Rar5Decompressor {
  private var window = ByteArray(0)
  private var winSize = 0
  private var dirtyWindowHighWater = 0
  private var readIdx = 0
  private var writeIdx = 0
  private var pendingCopyLen = 0
  private var pendingCopyOff = 0

  private val filters = ArrayDeque<Rar5FilterBlock>()
  private var filterScratch = ByteArray(0)
  private var deltaScratch = ByteArray(0)
  private var filterScratchLease: ArchiveMemoryBudget.Lease? = null
  private var cumulativeFilterBytesForFile = 0L
  private var outChunk: ByteArray? = null
  private var outPos = 0
  private var outEnd = 0
  /** Monotonic count of decoded bytes written into [window] for the current file. */
  private var unpWrittenTotal = 0L
  /** Monotonic count of bytes already consumed/emitted from [window] for the current file. */
  private var totalEmittedForFile = 0L
  private var reachedEof = false

  private var bitReader = Rar5BitReader(EMPTY_BYTES.inputStream())
  private val codeLengths = ByteArray(TABLE_SIZE_V7)
  private var offsetSymbolCount = OFFSET_SIZE_V5
  private var currentDecoderVer = DEC_VER_50
  private var hasDecoderInit = false
  private var tablesLoaded = false
  private var emptySolid = false
  private var lastBlock = false

  private val mainDecoder = Rar5HuffmanDecoder()
  private val offsetDecoder = Rar5HuffmanDecoder()
  private val lowOffsetDecoder = Rar5HuffmanDecoder()
  private val lengthDecoder = Rar5HuffmanDecoder()

  private val prevOffsets = IntArray(4)
  private var prevLength = 0

  /**
   * Prepares the decompressor for the next compressed entry stream, preserving dictionary and
   * Huffman state when `resetSolid == false`.
   */
  fun startEntry(
    packedInput: InputStream,
    packedSize: Long,
    unpackedSize: Long,
    requiredWindowSize: Int,
    decoderVersion: Int,
    resetSolid: Boolean,
    archiveIsSolid: Boolean,
  ): InputStream {
    if (decoderVersion != DEC_VER_50 && decoderVersion != DEC_VER_70) {
      throw IOException("Unsupported RAR5 compression algorithm version ($decoderVersion)")
    }
    if (hasDecoderInit && !resetSolid && decoderVersion != currentDecoderVer) {
      throw IOException("Inconsistent RAR5 solid decoder versions")
    }
    currentDecoderVer = decoderVersion
    hasDecoderInit = true

    outChunk = null
    outPos = 0
    outEnd = 0
    unpWrittenTotal = 0L
    totalEmittedForFile = 0L
    reachedEof = false
    pendingCopyLen = 0
    pendingCopyOff = 0
    // RAR5 post-filters are strictly scoped to the current file even inside solid blocks.
    filters.clear()
    cumulativeFilterBytesForFile = 0L
    if (filterScratch.size > SHRINK_THRESHOLD_BYTES || deltaScratch.size > SHRINK_THRESHOLD_BYTES) {
      releaseFilterScratch()
    }

    val targetWin = maxOf(requiredWindowSize, MIN_WINDOW_SIZE)
    if (
      targetWin > window.size ||
        (resetSolid && window.size > targetWin * 4 && window.size > SHRINK_THRESHOLD_BYTES)
    ) {
      val newWin = allocateByteArraySafe(targetWin)
      if (resetSolid || winSize == 0) {
        writeIdx = 0
        dirtyWindowHighWater = 0
      } else {
        // Linearize existing circular dictionary history into the enlarged window.
        val tailLen = winSize - writeIdx
        System.arraycopy(window, writeIdx, newWin, 0, tailLen)
        System.arraycopy(window, 0, newWin, tailLen, writeIdx)
        writeIdx = winSize
        dirtyWindowHighWater = winSize
      }
      window = newWin
      winSize = targetWin
    } else if (resetSolid) {
      // Only zero the portion of the window actually written by previous entries (prevents
      // N * 128 MiB memset CPU DoS when many tiny entries follow one large-window entry).
      val toZero = minOf(targetWin, dirtyWindowHighWater)
      if (toZero > 0) {
        window.fill(0, 0, toZero)
      }
      winSize = targetWin
      dirtyWindowHighWater = 0
      writeIdx = 0
    }
    readIdx = writeIdx

    emptySolid = archiveIsSolid && packedSize == 0L
    bitReader.reset(packedInput)
    lastBlock = false
    offsetSymbolCount = if (decoderVersion == DEC_VER_70) OFFSET_SIZE_V7 else OFFSET_SIZE_V5
    if (resetSolid) {
      prevOffsets.fill(0)
      prevLength = 0
      codeLengths.fill(0)
      tablesLoaded = false
    }
    bitReader.setBlockBitLimit(0)

    return object : InputStream() {
      private var emitted = 0L
      private val single = ByteArray(1)

      override fun read(): Int {
        val n = read(single, 0, 1)
        return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
      }

      override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (unpackedSize >= 0L && emitted >= unpackedSize) return -1
        val maxLen =
          if (unpackedSize >= 0L) {
            minOf(len.toLong(), unpackedSize - emitted).toInt()
          } else {
            len
          }
        val n = readDecoded(b, off, maxLen)
        if (n > 0) {
          emitted += n
        } else if (unpackedSize >= 0L && emitted < unpackedSize) {
          throw IOException(
            "Truncated RAR5 entry stream (expected $unpackedSize bytes, got $emitted)",
          )
        }
        return n
      }
    }
  }

  fun close() {
    releaseFilterScratch()
    window = ByteArray(0)
    winSize = 0
    dirtyWindowHighWater = 0
    outChunk = null
    filters.clear()
  }

  private fun releaseFilterScratch() {
    filterScratch = ByteArray(0)
    deltaScratch = ByteArray(0)
    filterScratchLease?.close()
    filterScratchLease = null
  }

  private fun ensureFilterScratchBudget(bytesNeeded: Long) {
    if (bytesNeeded <= SHRINK_THRESHOLD_BYTES) return
    val existingSize = filterScratch.size.toLong() + deltaScratch.size.toLong()
    if (bytesNeeded > existingSize) {
      filterScratchLease?.close()
      filterScratchLease = ArchiveMemoryBudget.acquire(bytesNeeded)
    }
  }

  private fun allocateByteArraySafe(size: Int): ByteArray =
    try {
      ByteArray(size)
    } catch (e: OutOfMemoryError) {
      throw ArchiveErrorException(
        kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
        message = "Not enough memory to open this RAR5 archive",
        cause = e,
      )
    }

  private fun readDecoded(dst: ByteArray, dstOff: Int, dstLen: Int): Int {
    if (outPos >= outEnd) {
      if (!decodeNextChunk()) return -1
    }
    val chunk = outChunk ?: return -1
    val toCopy = minOf(dstLen, outEnd - outPos)
    System.arraycopy(chunk, outPos, dst, dstOff, toCopy)
    outPos += toCopy
    return toCopy
  }

  private fun decodeNextChunk(): Boolean {
    while (true) {
      if (writeIdx == readIdx) {
        if (reachedEof) return false
        fillWindow()
        if (writeIdx == readIdx) {
          reachedEof = true
          return false
        }
      }

      val unreadInWin = writeIdx - readIdx
      if (filters.isEmpty()) {
        outChunk = window
        outPos = readIdx
        outEnd = writeIdx
        readIdx = writeIdx
        totalEmittedForFile += unreadInWin
        return true
      }

      val nextFilter = filters.first()
      val distToFilter = nextFilter.blockStart - totalEmittedForFile
      if (distToFilter < 0L) {
        throw IOException("Invalid RAR5 filter offset")
      }
      if (distToFilter > 0L) {
        val beforeFilter = minOf(distToFilter, unreadInWin.toLong()).toInt()
        outChunk = window
        outPos = readIdx
        outEnd = readIdx + beforeFilter
        readIdx += beforeFilter
        totalEmittedForFile += beforeFilter
        return true
      }

      val filtered = processFiltersAtCurrentOffset()
      if (filtered == 0) {
        continue
      }
      return true
    }
  }

  private fun fillWindow() {
    if (writeIdx == winSize) {
      readIdx = 0
      writeIdx = 0
      if (pendingCopyLen > 0) {
        copyFromDictionary(pendingCopyLen, pendingCopyOff)
      }
    }
    val reachedBlockEnd = fillSymbolsIntoWindow()
    if (reachedBlockEnd && writeIdx == readIdx) {
      reachedEof = true
    }
  }

  /** Returns `true` when the final compressed block of this entry finished cleanly. */
  private fun fillSymbolsIntoWindow(): Boolean {
    val mainCount = MAIN_SIZE
    val offCount = offsetSymbolCount
    val lowCount = LOW_OFFSET_SIZE
    val lenCount = LENGTH_SIZE

    while (writeIdx < winSize) {
      val sym =
        if (tablesLoaded) {
          mainDecoder.readSymbolOrBlockEof(bitReader, mainCount)
        } else {
          -1
        }
      if (sym >= 0) {
        when {
          sym < 256 -> {
            window[writeIdx++] = sym.toByte()
            if (writeIdx > dirtyWindowHighWater) dirtyWindowHighWater = writeIdx
            unpWrittenTotal++
          }
          sym >= 262 -> {
            decodeOffsetMatch(sym - 262, offCount, lowCount)
          }
          sym >= 258 -> {
            decodeRepeatOffsetNewLength(sym - 258, lenCount)
          }
          sym == 257 -> {
            if (prevOffsets[0] <= 0 || prevLength <= 0) {
              throw IOException("Invalid RAR5 repeat-last match before first match")
            }
            copyFromDictionary(prevLength, prevOffsets[0])
          }
          else -> { // sym == 256: post-filter descriptor
            readAndQueueFilter()
          }
        }
      } else {
        if (lastBlock) {
          return true
        }
        if (!readNextBlockHeader()) {
          if (emptySolid) return true
          throw IOException("Truncated RAR5 compressed stream (missing last-block marker)")
        }
      }
    }
    return false
  }

  private fun readNextBlockHeader(): Boolean {
    val flags = bitReader.readHeaderByteOrEof()
    if (flags < 0) return false
    val byteCount = ((flags ushr 3) and 3) + 1
    if (byteCount == 4) {
      throw IOException("Corrupted RAR5 compression block header")
    }
    val expectedChecksum = bitReader.readHeaderByteStrict()
    var blockBits = (flags and 0x07) + 1
    var blockBytes = 0
    var sum = 0x5A xor flags
    for (i in 0 until byteCount) {
      val b = bitReader.readHeaderByteStrict()
      sum = sum xor b
      blockBytes = blockBytes or (b shl (i * 8))
    }
    if ((sum and 0xFF) != expectedChecksum) {
      throw IOException(
        "Corrupted RAR5 block header checksum (incorrect password or damaged archive)",
      )
    }
    if (blockBytes == 0 && blockBits < 8) {
      throw IOException("Invalid RAR5 empty compression block size")
    }
    val totalBits = blockBits.toLong() + (blockBytes.toLong() - 1L) * 8L
    if (totalBits < 0L || totalBits > Int.MAX_VALUE.toLong()) {
      throw IOException("RAR5 compression block bit length out of bounds")
    }
    blockBits = totalBits.toInt()
    bitReader.setBlockBitLimit(blockBits)
    lastBlock = (flags and 0x40) != 0

    if ((flags and 0x80) != 0) {
      val totalSyms = MAIN_SIZE + offsetSymbolCount + LOW_OFFSET_SIZE + LENGTH_SIZE
      Rar5HuffmanDecoder.readCodeLengthTable(bitReader, codeLengths, totalSyms)
      var pos = 0
      mainDecoder.init(codeLengths, pos, MAIN_SIZE)
      pos += MAIN_SIZE
      offsetDecoder.init(codeLengths, pos, offsetSymbolCount)
      pos += offsetSymbolCount
      lowOffsetDecoder.init(codeLengths, pos, LOW_OFFSET_SIZE)
      pos += LOW_OFFSET_SIZE
      lengthDecoder.init(codeLengths, pos, LENGTH_SIZE)
      tablesLoaded = true
    } else if (!tablesLoaded) {
      throw IOException("RAR5 compression block omits Huffman table before initialization")
    }
    return true
  }

  private fun slotToLength(slot: Int): Int {
    var n = slot
    if (n >= 8) {
      val bits = (n / 4) - 1
      n = (4 or (n and 3)) shl bits
      if (bits > 0) {
        n = n or bitReader.readBitsStrict(bits)
      }
    }
    return n + 2
  }

  private fun decodeRepeatOffsetNewLength(mruIdx: Int, lenCount: Int) {
    val off = prevOffsets[mruIdx]
    if (off <= 0) throw IOException("Invalid RAR5 MRU match offset")
    for (k in mruIdx downTo 1) {
      prevOffsets[k] = prevOffsets[k - 1]
    }
    prevOffsets[0] = off
    val lenSlot = lengthDecoder.readSymbolOrBlockEof(bitReader, lenCount)
    if (lenSlot < 0) throw IOException("Truncated RAR5 match length symbol")
    prevLength = slotToLength(lenSlot)
    copyFromDictionary(prevLength, off)
  }

  private fun decodeOffsetMatch(lenSlot: Int, offCount: Int, lowCount: Int) {
    var length = slotToLength(lenSlot)
    val slot = offsetDecoder.readSymbolOrBlockEof(bitReader, offCount)
    if (slot < 0) throw IOException("Truncated RAR5 match offset symbol")

    var offset = 1L
    if (slot < 4) {
      offset += slot
    } else {
      var bitCount = (slot / 2) - 1
      offset += (2L or (slot.toLong() and 1L)) shl bitCount
      if (bitCount >= 4) {
        bitCount -= 4
        if (bitCount > 0) {
          if (bitCount > 24) {
            val hi = bitReader.readBitsStrict(24).toLong()
            bitCount -= 24
            offset += hi shl (4 + bitCount)
          }
          val mid = bitReader.readBitsStrict(bitCount).toLong()
          offset += mid shl 4
        }
        val low = lowOffsetDecoder.readSymbolOrBlockEof(bitReader, lowCount)
        if (low < 0) throw IOException("Truncated RAR5 low-offset symbol")
        offset += low
      } else {
        offset += bitReader.readBitsStrict(bitCount)
      }
    }

    if (offset <= 0L || offset > winSize.toLong()) {
      throw IOException("RAR5 match offset ($offset) exceeds dictionary window ($winSize)")
    }
    if (offset > 0x100L) {
      length++
      if (offset > 0x2000L) {
        length++
        if (offset > 0x40000L) {
          length++
        }
      }
    }

    val offInt = offset.toInt()
    prevOffsets[3] = prevOffsets[2]
    prevOffsets[2] = prevOffsets[1]
    prevOffsets[1] = prevOffsets[0]
    prevOffsets[0] = offInt
    prevLength = length
    copyFromDictionary(length, offInt)
  }

  private fun copyFromDictionary(rawLength: Int, offset: Int) {
    var length = ((rawLength % winSize) + winSize) % winSize
    if (length == 0 && rawLength > 0) length = winSize
    val startWrite = writeIdx
    val wEnd = minOf(writeIdx + length, winSize)
    var src = (writeIdx - offset) % winSize
    if (src < 0) src += winSize

    if (src == writeIdx) {
      length -= (wEnd - writeIdx)
      writeIdx = wEnd
    } else if (src > writeIdx) {
      val availTail = minOf(wEnd - writeIdx, winSize - src)
      System.arraycopy(window, src, window, writeIdx, availTail)
      writeIdx += availTail
      length -= availTail
      src = 0
      while (writeIdx < wEnd) {
        val n = minOf(wEnd - writeIdx, writeIdx - src)
        System.arraycopy(window, src, window, writeIdx, n)
        writeIdx += n
        length -= n
        src += n
      }
    } else {
      while (writeIdx < wEnd) {
        val n = minOf(wEnd - writeIdx, writeIdx - src)
        System.arraycopy(window, src, window, writeIdx, n)
        writeIdx += n
        length -= n
        src += n
      }
    }
    val writtenNow = writeIdx - startWrite
    if (writeIdx > dirtyWindowHighWater) dirtyWindowHighWater = writeIdx
    unpWrittenTotal += writtenNow.toLong()
    pendingCopyLen = length
    pendingCopyOff = offset
  }

  private fun readFilterInt(): Long {
    val byteCount = bitReader.readBitsStrict(2) + 1
    var value = 0L
    for (i in 0 until byteCount) {
      value = value or (bitReader.readBitsStrict(8).toLong() shl (i * 8))
    }
    return value
  }

  private fun readAndQueueFilter() {
    if (filters.size >= MAX_QUEUED_FILTERS) {
      throw IOException("RAR5 archive exceeds maximum queued filter limit")
    }
    val rawOffset = readFilterInt()
    val rawLength = readFilterInt()
    val type = bitReader.readBitsStrict(3)
    val channels =
      if (type == Rar5FilterBlock.FILTER_DELTA) {
        bitReader.readBitsStrict(5) + 1
      } else if (type in Rar5FilterBlock.FILTER_E8..Rar5FilterBlock.FILTER_ARM) {
        0
      } else {
        throw IOException("Unsupported RAR5 post-filter type ($type)")
      }

    if (rawLength < 0L || rawLength > MAX_FILTER_BLOCK_BYTES.toLong()) {
      throw IOException("RAR5 filter block exceeds ${MAX_FILTER_BLOCK_BYTES shr 20} MB limit")
    }
    val blockStart = unpWrittenTotal + rawOffset
    val prev = filters.lastOrNull()
    if (prev != null && blockStart < prev.blockStart) {
      throw IOException("Out-of-order RAR5 filter block")
    }
    var stackedAtOffset = 0
    for (i in filters.indices.reversed()) {
      if (filters[i].blockStart == blockStart) {
        stackedAtOffset++
      } else {
        break
      }
    }
    if (stackedAtOffset >= MAX_STACKED_FILTERS_PER_OFFSET) {
      throw IOException(
        "RAR5 archive exceeds stacked filter limit at a single offset ($MAX_STACKED_FILTERS_PER_OFFSET)",
      )
    }
    filters.addLast(Rar5FilterBlock(blockStart, rawLength.toInt(), type, channels))
  }

  private fun fillFilterScratchFromWindow(count: Int) {
    if (count == 0) return
    if (filterScratch.size < count) {
      ensureFilterScratchBudget(count.toLong() + deltaScratch.size.toLong())
      filterScratch = allocateByteArraySafe(count)
    }
    var copied = 0
    while (copied < count) {
      if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
      if (writeIdx == readIdx) {
        fillWindow()
        if (writeIdx == readIdx) {
          throw IOException("Truncated RAR5 stream inside post-filter region")
        }
      }
      val n = minOf(count - copied, writeIdx - readIdx)
      System.arraycopy(window, readIdx, filterScratch, copied, n)
      readIdx += n
      copied += n
    }
  }

  private fun processFiltersAtCurrentOffset(): Int {
    var curFilter = filters.removeFirst()
    val filterStartOffset = curFilter.blockStart
    val fLen = curFilter.length
    fillFilterScratchFromWindow(fLen)
    totalEmittedForFile += fLen.toLong()
    var activeBuf = filterScratch
    var stackedCount = 0
    while (true) {
      if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
      if (++stackedCount > MAX_STACKED_FILTERS_PER_OFFSET) {
        throw IOException(
          "RAR5 archive exceeds stacked filter limit at a single offset ($MAX_STACKED_FILTERS_PER_OFFSET)",
        )
      }
      cumulativeFilterBytesForFile += fLen.toLong()
      if (cumulativeFilterBytesForFile > MAX_CUMULATIVE_FILTER_BYTES_PER_ENTRY) {
        throw IOException("RAR5 archive exceeds cumulative filter byte limit")
      }
      val targetDeltaBuf =
        if (curFilter.type == Rar5FilterBlock.FILTER_DELTA && fLen > 0) {
          if (activeBuf === filterScratch) {
            if (deltaScratch.size < fLen) {
              ensureFilterScratchBudget(filterScratch.size.toLong() + fLen.toLong())
              deltaScratch = allocateByteArraySafe(fLen)
            }
            deltaScratch
          } else {
            filterScratch
          }
        } else {
          null
        }
      activeBuf = curFilter.apply(activeBuf, fLen, filterStartOffset, targetDeltaBuf)
      val next = filters.firstOrNull()
      if (next == null || next.blockStart != filterStartOffset) {
        if (next != null && next.blockStart < totalEmittedForFile) {
          throw IOException("Overlapping RAR5 filter blocks")
        }
        outChunk = activeBuf
        outPos = 0
        outEnd = fLen
        return fLen
      }
      if (next.length != fLen) {
        throw IOException("Mismatched stacked RAR5 filter block lengths")
      }
      curFilter = filters.removeFirst()
    }
  }

  companion object {
    const val DEC_VER_50 = 0
    const val DEC_VER_70 = 1

    private const val MIN_WINDOW_SIZE = 0x40000 // 256 KiB
    private const val SHRINK_THRESHOLD_BYTES = 4 shl 20
    private const val MAX_FILTER_BLOCK_BYTES = 16 shl 20 // 16 MiB
    private const val MAX_QUEUED_FILTERS = 8192
    private const val MAX_STACKED_FILTERS_PER_OFFSET = 16
    private const val MAX_CUMULATIVE_FILTER_BYTES_PER_ENTRY = 256L shl 20

    private const val MAIN_SIZE = 306
    private const val OFFSET_SIZE_V5 = 64
    private const val OFFSET_SIZE_V7 = 80
    private const val LOW_OFFSET_SIZE = 16
    private const val LENGTH_SIZE = 44
    private const val TABLE_SIZE_V7 = MAIN_SIZE + OFFSET_SIZE_V7 + LOW_OFFSET_SIZE + LENGTH_SIZE
    private val EMPTY_BYTES = ByteArray(0)
  }
}
