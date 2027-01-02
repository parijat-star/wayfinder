// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0
//
// Clean-room pure-Kotlin implementation of Dmitry Shkarin's Public Domain PPMd Variant H
// range-coded statistical model as used in RAR 2.9 / 3.x / 4.x (`unpVer == 29`).
// All allocations live inside a single bounds-checked ByteArray heap (no unsafe pointers).

package com.droid.wayfinder.data

import java.io.IOException

/**
 * Memory-safe pure-Kotlin RAR3 PPMd Variant H decoder. Uses a flat bounds-checked [ByteArray]
 * sub-allocator (capped by [ArchiveMemoryBudget]) so malformed RAR3 PPMd streams can never trigger
 * out-of-bounds or use-after-free failures.
 */
internal class Rar4PpmdDecoder {
  companion object {
    private const val UNIT_SIZE = 12
    private const val N1 = 4
    private const val N2 = 4
    private const val N3 = 4
    private const val N4 = (128 + 3 - 1 * N1 - 2 * N2 - 3 * N3) / 4 // 26
    private const val N_INDEXES = N1 + N2 + N3 + N4 // 38

    private const val TOP = 1L shl 24
    private const val BOT = 1L shl 15
    private const val MASK32 = 0xFFFFFFFFL

    private const val INT_BITS = 7
    private const val PERIOD_BITS = 7
    private const val TOT_BITS = INT_BITS + PERIOD_BITS // 14
    private const val INTERVAL = 1 shl INT_BITS // 128
    private const val BIN_SCALE = 1 shl TOT_BITS // 16384
    private const val MAX_FREQ = 124

    // Reserve unit 0 (bytes 0..11) as sentinel NULL pointer.
    private const val HEAP_START = UNIT_SIZE
    private const val MAX_PPMD_MB = 64
    private const val MAX_EOF_ZERO_READS = 8

    private val INIT_BIN_ESC =
      intArrayOf(
        0x3CDD,
        0x1F3F,
        0x59BF,
        0x48F3,
        0x64A1,
        0x5ABC,
        0x6632,
        0x6051,
      )
    private val EXP_ESCAPE = intArrayOf(25, 14, 9, 7, 5, 5, 4, 4, 4, 3, 3, 3, 2, 2, 2, 2)

    private val INDX_2_UNITS =
      IntArray(N_INDEXES).apply {
        var k = 0
        var i = 0
        for (j in 0 until N1) {
          k += 1
          this[i++] = k
        }
        for (j in 0 until N2) {
          k += 2
          this[i++] = k
        }
        for (j in 0 until N3) {
          k += 3
          this[i++] = k
        }
        for (j in 0 until N4) {
          k += 4
          this[i++] = k
        }
      }

    private val UNITS_2_INDX =
      IntArray(128).apply {
        var k = 0
        for (i in 0 until 128) {
          if (INDX_2_UNITS[k] < i + 1) k++
          this[i] = k
        }
      }

    private val NS_2_BS_INDX =
      IntArray(256).apply {
        this[0] = 0
        this[1] = 2
        for (i in 2 until 11) this[i] = 4
        for (i in 11 until 256) this[i] = 6
      }

    private val NS_2_INDX =
      IntArray(256).apply {
        var i = 0
        while (i < 3) {
          this[i] = i
          i++
        }
        var m = i
        var k = 1
        var step = 1
        while (i < 256) {
          this[i] = m
          if (--k == 0) {
            step++
            k = step
            m++
          }
          i++
        }
      }

    private val HB_2_FLAG = IntArray(256) { if (it < 0x40) 0 else 0x08 }
  }

  // ---- 32-bit unsigned RangeCoder ----
  private var rcLow = 0L
  private var rcCode = 0L
  private var rcRange = MASK32
  private var subLow = 0L
  private var subHigh = 0L
  private var subScale = 1L

  private fun rcInit(readByte: () -> Int) {
    rcLow = 0L
    rcCode = 0L
    rcRange = MASK32
    eofZeroReads = 0
    repeat(4) {
      val b = readByte()
      if (b < 0) throw IOException("Truncated RAR4 PPMd range coder header")
      rcCode = ((rcCode shl 8) or (b and 0xFF).toLong()) and MASK32
    }
  }

  private fun rcGetCurrentCount(): Long {
    if (subScale <= 0L) throw IOException("Corrupted RAR4 PPMd scale")
    rcRange = (rcRange / subScale) and MASK32
    if (rcRange == 0L) throw IOException("Corrupted RAR4 PPMd range")
    return ((rcCode - rcLow) and MASK32) / rcRange
  }

  private fun rcGetCurrentShiftCount(shift: Int): Long {
    rcRange = rcRange ushr shift
    if (rcRange == 0L) throw IOException("Corrupted RAR4 PPMd shift range")
    return ((rcCode - rcLow) and MASK32) / rcRange
  }

  private fun rcDecode() {
    rcLow = (rcLow + rcRange * subLow) and MASK32
    rcRange = (rcRange * (subHigh - subLow)) and MASK32
  }

  private var eofZeroReads = 0

  private fun rcNormalize(readByte: () -> Int) {
    while (true) {
      if (rcRange == 0L) throw IOException("Corrupted RAR4 PPMd range")
      val xor = (rcLow xor ((rcLow + rcRange) and MASK32)) and MASK32
      if (xor >= TOP) {
        if (rcRange >= BOT) break
        rcRange = (-rcLow and (BOT - 1L)) and MASK32
        if (rcRange == 0L) throw IOException("Corrupted RAR4 PPMd range")
      }
      val b = readByte()
      val byteVal =
        if (b < 0) {
          if (++eofZeroReads > MAX_EOF_ZERO_READS) {
            throw java.io.EOFException("Truncated RAR4 PPMd stream")
          }
          0L
        } else {
          eofZeroReads = 0
          (b and 0xFF).toLong()
        }
      rcCode = ((rcCode shl 8) or byteVal) and MASK32
      rcRange = (rcRange shl 8) and MASK32
      rcLow = (rcLow shl 8) and MASK32
    }
  }

  // ---- SubAllocator (flat bounds-checked ByteArray heap) ----
  private var heap = ByteArray(0)
  private var subAllocSize = 0
  private var heapEnd = 0
  private var pText = 0
  private var unitsStart = 0
  private var loUnit = 0
  private var hiUnit = 0
  private var fakeUnitsStart = 0
  private var glueCount = 0
  private val freeList = IntArray(N_INDEXES)

  private var allocLease: ArchiveMemoryBudget.Lease? = null

  fun close() {
    allocLease?.close()
    allocLease = null
    heap = ByteArray(0)
    subAllocSize = 0
  }

  private fun startSubAllocator(mb: Int) {
    val maxBudgetMb =
      (ArchiveMemoryBudget.maxPerDecoderBytes() ushr 20).toInt().coerceIn(1, MAX_PPMD_MB)
    val clampedMb = mb.coerceIn(1, maxBudgetMb)
    if (mb > maxBudgetMb) {
      throw ArchiveErrorException(
        kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
        message = "RAR4 PPMd memory ($mb MB) exceeds safety limit ($maxBudgetMb MB)",
        detail = maxBudgetMb.toString(),
      )
    }
    val size = clampedMb shl 20
    if (subAllocSize != size) {
      allocLease?.close()
      allocLease = ArchiveMemoryBudget.acquire(size.toLong())
      try {
        // Extra 2 units: unit 0 reserved as NULL sentinel, 1 trailing sentinel unit for
        // glueFreeBlocks.
        heap = ByteArray(HEAP_START + size + UNIT_SIZE)
        subAllocSize = size
      } catch (e: OutOfMemoryError) {
        allocLease?.close()
        allocLease = null
        heap = ByteArray(0)
        subAllocSize = 0
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
          message = "Not enough memory for RAR4 PPMd decoder",
          cause = e,
        )
      }
    }
  }

  private fun initSubAllocator() {
    freeList.fill(0)
    pText = HEAP_START
    val size2 = (subAllocSize / 8 / UNIT_SIZE) * 7 * UNIT_SIZE
    val realSize1 = subAllocSize - size2
    hiUnit = HEAP_START + subAllocSize
    heapEnd = hiUnit
    loUnit = hiUnit - size2
    unitsStart = loUnit
    fakeUnitsStart = pText + realSize1
    glueCount = 0
    // Sentinel block right after hiUnit (stamp = 0 so glueFreeBlocks never reads past end).
    putU16(hiUnit, 0)
  }

  private fun checkPtr(ptr: Int, len: Int = 1) {
    if (ptr < HEAP_START || ptr + len > heap.size) {
      throw IOException("Corrupted RAR4 PPMd heap pointer ($ptr)")
    }
  }

  private fun getU8(off: Int): Int {
    if (off < HEAP_START || off >= heap.size) throw IOException("Corrupted RAR4 PPMd memory read")
    return heap[off].toInt() and 0xFF
  }

  private fun putU8(off: Int, v: Int) {
    if (off < HEAP_START || off >= heap.size) throw IOException("Corrupted RAR4 PPMd memory write")
    heap[off] = v.toByte()
  }

  private fun getU16(off: Int): Int {
    if (off < HEAP_START || off + 1 >= heap.size)
      throw IOException("Corrupted RAR4 PPMd memory read")
    return (heap[off].toInt() and 0xFF) or ((heap[off + 1].toInt() and 0xFF) shl 8)
  }

  private fun putU16(off: Int, v: Int) {
    if (off < HEAP_START || off + 1 >= heap.size)
      throw IOException("Corrupted RAR4 PPMd memory write")
    heap[off] = v.toByte()
    heap[off + 1] = (v ushr 8).toByte()
  }

  private fun getI32(off: Int): Int {
    if (off < HEAP_START || off + 3 >= heap.size)
      throw IOException("Corrupted RAR4 PPMd memory read")
    return (heap[off].toInt() and 0xFF) or
      ((heap[off + 1].toInt() and 0xFF) shl 8) or
      ((heap[off + 2].toInt() and 0xFF) shl 16) or
      ((heap[off + 3].toInt() and 0xFF) shl 24)
  }

  private fun putI32(off: Int, v: Int) {
    if (off < HEAP_START || off + 3 >= heap.size)
      throw IOException("Corrupted RAR4 PPMd memory write")
    heap[off] = v.toByte()
    heap[off + 1] = (v ushr 8).toByte()
    heap[off + 2] = (v ushr 16).toByte()
    heap[off + 3] = (v ushr 24).toByte()
  }

  // Free-list helpers (free node stores `next` at +0, or when glued stores stamp=0xFFFF at +0, nu
  // at +2, next at +4, prev at +8).
  private fun insertNode(ptr: Int, indx: Int) {
    putI32(ptr, freeList[indx])
    freeList[indx] = ptr
  }

  private fun removeNode(indx: Int): Int {
    val ptr = freeList[indx]
    if (ptr == 0) return 0
    freeList[indx] = getI32(ptr)
    return ptr
  }

  private fun splitBlock(ptr: Int, oldIndx: Int, newIndx: Int) {
    val uDiff = INDX_2_UNITS[oldIndx] - INDX_2_UNITS[newIndx]
    var p = ptr + INDX_2_UNITS[newIndx] * UNIT_SIZE
    var i = UNITS_2_INDX[uDiff - 1]
    if (INDX_2_UNITS[i] != uDiff) {
      i--
      insertNode(p, i)
      val k = INDX_2_UNITS[i]
      p += k * UNIT_SIZE
      insertNode(p, UNITS_2_INDX[uDiff - k - 1])
    } else {
      insertNode(p, i)
    }
  }

  private fun glueFreeBlocks() {
    // Use the dedicated sentinel node at heapEnd (12 bytes past the last usable unit).
    val s0 = heapEnd
    if (loUnit != hiUnit) putU8(loUnit, 0)
    // Initialize doubly-linked circular list at s0: next=+4, prev=+8.
    putI32(s0 + 4, s0)
    putI32(s0 + 8, s0)

    for (i in 0 until N_INDEXES) {
      while (freeList[i] != 0) {
        val p = removeNode(i)
        // Insert p right after s0.
        val next = getI32(s0 + 4)
        putU16(p, 0xFFFF) // stamp = free
        putU16(p + 2, INDX_2_UNITS[i]) // nu
        putI32(p + 4, next)
        putI32(p + 8, s0)
        putI32(next + 8, p)
        putI32(s0 + 4, p)
      }
    }

    // Coalesce adjacent free blocks.
    var p = getI32(s0 + 4)
    while (p != s0) {
      var nu = getU16(p + 2)
      while (true) {
        val p1 = p + nu * UNIT_SIZE
        if (p1 >= heapEnd || getU16(p1) != 0xFFFF) break
        val nu1 = getU16(p1 + 2)
        if (nu + nu1 >= 0x10000) break
        // Unlink p1
        val p1Next = getI32(p1 + 4)
        val p1Prev = getI32(p1 + 8)
        putI32(p1Prev + 4, p1Next)
        putI32(p1Next + 8, p1Prev)
        nu += nu1
        putU16(p + 2, nu)
      }
      p = getI32(p + 4)
    }

    // Return coalesced blocks to free lists.
    while (true) {
      val head = getI32(s0 + 4)
      if (head == s0) break
      val next = getI32(head + 4)
      putI32(s0 + 4, next)
      putI32(next + 8, s0)
      var sz = getU16(head + 2)
      var cur = head
      while (sz > 128) {
        insertNode(cur, N_INDEXES - 1)
        sz -= 128
        cur += 128 * UNIT_SIZE
      }
      var i = UNITS_2_INDX[sz - 1]
      if (INDX_2_UNITS[i] != sz) {
        val k = sz - INDX_2_UNITS[--i]
        insertNode(cur + (sz - k) * UNIT_SIZE, k - 1)
      }
      insertNode(cur, i)
    }
  }

  private fun allocUnitsRare(indx: Int): Int {
    if (glueCount == 0) {
      glueCount = 255
      glueFreeBlocks()
      if (freeList[indx] != 0) return removeNode(indx)
    }
    var i = indx
    while (++i < N_INDEXES) {
      if (freeList[i] != 0) {
        val ptr = removeNode(i)
        splitBlock(ptr, i, indx)
        return ptr
      }
    }
    glueCount--
    val bytes = INDX_2_UNITS[indx] * UNIT_SIZE
    if (unitsStart - pText > bytes) {
      unitsStart -= bytes
      return unitsStart
    }
    return 0
  }

  private fun allocUnits(nu: Int): Int {
    val indx = UNITS_2_INDX[nu - 1]
    if (freeList[indx] != 0) return removeNode(indx)
    val ret = loUnit
    loUnit += INDX_2_UNITS[indx] * UNIT_SIZE
    if (loUnit <= hiUnit) return ret
    loUnit -= INDX_2_UNITS[indx] * UNIT_SIZE
    return allocUnitsRare(indx)
  }

  private fun allocContext(): Int {
    if (hiUnit != loUnit) {
      hiUnit -= UNIT_SIZE
      return hiUnit
    }
    if (freeList[0] != 0) return removeNode(0)
    return allocUnitsRare(0)
  }

  private fun expandUnits(oldPtr: Int, oldNu: Int): Int {
    val i0 = UNITS_2_INDX[oldNu - 1]
    val i1 = UNITS_2_INDX[oldNu]
    if (i0 == i1) return oldPtr
    val ptr = allocUnits(oldNu + 1)
    if (ptr != 0) {
      System.arraycopy(heap, oldPtr, heap, ptr, oldNu * UNIT_SIZE)
      insertNode(oldPtr, i0)
    }
    return ptr
  }

  private fun shrinkUnits(oldPtr: Int, oldNu: Int, newNu: Int): Int {
    val i0 = UNITS_2_INDX[oldNu - 1]
    val i1 = UNITS_2_INDX[newNu - 1]
    if (i0 == i1) return oldPtr
    if (freeList[i1] != 0) {
      val ptr = removeNode(i1)
      System.arraycopy(heap, oldPtr, heap, ptr, newNu * UNIT_SIZE)
      insertNode(oldPtr, i0)
      return ptr
    }
    splitBlock(oldPtr, i0, i1)
    return oldPtr
  }

  private fun freeUnits(ptr: Int, oldNu: Int) {
    insertNode(ptr, UNITS_2_INDX[oldNu - 1])
  }

  // ---- Context & State field accessors ----
  // PPM_CONTEXT (12 bytes):
  //   +0..+1: numStats (U16)
  //   +2..+3: summFreq (U16)  [when numStats > 1]  OR  oneState.symbol (+2), oneState.freq (+3)
  // [when numStats == 1]
  //   +4..+7: stats ptr (I32) [when numStats > 1]  OR  oneState.successor (+4) [when numStats == 1]
  //   +8..+11: suffix ptr (I32)
  // STATE (6 bytes):
  //   +0: symbol (U8)
  //   +1: freq (U8)
  //   +2..+5: successor (I32)

  private fun ctxNumStats(ctx: Int): Int = getU16(ctx)

  private fun setCtxNumStats(ctx: Int, v: Int) = putU16(ctx, v)

  private fun ctxSummFreq(ctx: Int): Int = getU16(ctx + 2)

  private fun setCtxSummFreq(ctx: Int, v: Int) = putU16(ctx + 2, v)

  private fun ctxStats(ctx: Int): Int = getI32(ctx + 4)

  private fun setCtxStats(ctx: Int, v: Int) = putI32(ctx + 4, v)

  private fun ctxSuffix(ctx: Int): Int = getI32(ctx + 8)

  private fun setCtxSuffix(ctx: Int, v: Int) = putI32(ctx + 8, v)

  private fun ctxOneState(ctx: Int): Int = ctx + 2

  private fun stSym(st: Int): Int = getU8(st)

  private fun setStSym(st: Int, v: Int) = putU8(st, v)

  private fun stFreq(st: Int): Int = getU8(st + 1)

  private fun setStFreq(st: Int, v: Int) = putU8(st + 1, v)

  private fun stSucc(st: Int): Int = getI32(st + 2)

  private fun setStSucc(st: Int, v: Int) = putI32(st + 2, v)

  private fun copyState(dst: Int, src: Int) {
    checkPtr(dst, 6)
    checkPtr(src, 6)
    System.arraycopy(heap, src, heap, dst, 6)
  }

  private fun swapStates(a: Int, b: Int) {
    checkPtr(a, 6)
    checkPtr(b, 6)
    for (i in 0 until 6) {
      val t = heap[a + i]
      heap[a + i] = heap[b + i]
      heap[b + i] = t
    }
  }

  // ---- SEE2 Context ----
  private class See2Context {
    var summ = 0
    var shift = 0
    var count = 0

    fun init(initVal: Int) {
      shift = PERIOD_BITS - 4
      summ = (initVal shl shift) and 0xFFFF
      count = 4
    }

    fun getMean(): Int {
      val ret = summ ushr shift
      summ = (summ - ret) and 0xFFFF
      return ret + if (ret == 0) 1 else 0
    }

    fun update() {
      if (shift < PERIOD_BITS && --count == 0) {
        summ = (summ + summ) and 0xFFFF
        count = 3 shl shift++
      }
    }
  }

  // ---- ModelPPM state ----
  private val see2Cont = Array(25) { Array(16) { See2Context() } }
  private val dummySee2 =
    See2Context().apply {
      summ = 0
      shift = PERIOD_BITS
      count = 64
    }
  private val binSumm = Array(128) { IntArray(64) }
  private val charMask = IntArray(256)

  private var minContext = 0
  private var maxContext = 0
  private var foundState = 0
  private var numMasked = 0
  private var initEsc = 0
  private var orderFall = 0
  private var maxOrder = 0
  private var runLength = 0
  private var initRL = 0
  private var escCount = 1
  private var prevSuccess = 0
  private var hiBitsFlag = 0

  var escChar: Int = 2
    private set

  var initialized: Boolean = false
    private set

  fun resetForNewFile() {
    escChar = 2
    initialized = false
  }

  /**
   * Initializes or resumes the RAR3 PPMd decoder from the block header byte already peeked after
   * byte-aligning the bitstream. Returns true on success.
   */
  fun decodeInit(firstByte: Int, readByte: () -> Int) {
    val reset = (firstByte and 0x20) != 0
    var maxMb = 0
    if (reset) {
      maxMb = readByte()
      if (maxMb < 0) throw IOException("Truncated RAR4 PPMd memory header")
    } else if (!initialized || subAllocSize == 0) {
      throw IOException("RAR4 PPMd stream resumed without prior initialization")
    }
    if ((firstByte and 0x40) != 0) {
      val esc = readByte()
      if (esc < 0) throw IOException("Truncated RAR4 PPMd escape character")
      escChar = esc and 0xFF
    }
    rcInit(readByte)
    if (reset) {
      var order = (firstByte and 0x1F) + 1
      if (order > 16) order = 16 + (order - 16) * 3
      if (order == 1) {
        close()
        throw IOException("Invalid RAR4 PPMd order (1)")
      }
      startSubAllocator(maxMb + 1)
      startModelRare(order)
      initialized = true
    }
  }

  private fun startModelRare(maxOrderIn: Int) {
    escCount = 1
    maxOrder = maxOrderIn
    restartModelRare()
  }

  private fun restartModelRare() {
    charMask.fill(0)
    initSubAllocator()
    initRL = -(if (maxOrder < 12) maxOrder else 12) - 1
    val mc = allocContext()
    if (mc == 0) throw IOException("RAR4 PPMd out of sub-allocator memory")
    minContext = mc
    maxContext = mc
    setCtxSuffix(mc, 0)
    orderFall = maxOrder
    setCtxNumStats(mc, 256)
    setCtxSummFreq(mc, 257)
    val st = allocUnits(256 / 2)
    if (st == 0) throw IOException("RAR4 PPMd out of sub-allocator memory")
    setCtxStats(mc, st)
    foundState = st
    prevSuccess = 0
    runLength = initRL
    hiBitsFlag = 0
    for (i in 0 until 256) {
      val s = st + i * 6
      setStSym(s, i)
      setStFreq(s, 1)
      setStSucc(s, 0)
    }
    for (i in 0 until 128) {
      for (k in 0 until 8) {
        val v = BIN_SCALE - INIT_BIN_ESC[k] / (i + 2)
        for (m in 0 until 64 step 8) {
          binSumm[i][k + m] = v
        }
      }
    }
    for (i in 0 until 25) {
      for (k in 0 until 16) {
        see2Cont[i][k].init(5 * i + 10)
      }
    }
  }

  /** Decodes one symbol (`0..255`), or throws [IOException] on corrupt stream. */
  fun decodeChar(readByte: () -> Int): Int {
    if (minContext < unitsStart || minContext > heapEnd - UNIT_SIZE) {
      throw IOException("Corrupted RAR4 PPMd context pointer")
    }
    if (ctxNumStats(minContext) != 1) {
      val stats = ctxStats(minContext)
      if (stats < unitsStart || stats > heapEnd - UNIT_SIZE) {
        throw IOException("Corrupted RAR4 PPMd stats pointer")
      }
      decodeSymbol1(minContext)
    } else {
      decodeBinSymbol(minContext)
    }
    rcDecode()
    while (foundState == 0) {
      rcNormalize(readByte)
      do {
        orderFall++
        minContext = ctxSuffix(minContext)
        if (minContext == 0) {
          return -1
        }
        if (minContext < unitsStart || minContext > heapEnd - UNIT_SIZE) {
          throw IOException("Corrupted RAR4 PPMd suffix pointer")
        }
      } while (ctxNumStats(minContext) == numMasked)
      decodeSymbol2(minContext)
      rcDecode()
    }
    val symbol = stSym(foundState)
    if (orderFall == 0 && stSucc(foundState) > pText) {
      val succ = stSucc(foundState)
      minContext = succ
      maxContext = succ
    } else {
      updateModel()
      if (escCount == 0) clearMask()
    }
    rcNormalize(readByte)
    return symbol
  }

  private fun clearMask() {
    escCount = 1
    charMask.fill(0)
  }

  private fun decodeBinSymbol(ctx: Int) {
    val rs = ctxOneState(ctx)
    hiBitsFlag = HB_2_FLAG[stSym(foundState)]
    val freq = stFreq(rs)
    val suffix = ctxSuffix(ctx)
    val suffNumStats = if (suffix != 0) ctxNumStats(suffix) else 1
    val bsIdx =
      NS_2_BS_INDX[(suffNumStats - 1).coerceIn(0, 255)] +
        prevSuccess +
        hiBitsFlag +
        2 * HB_2_FLAG[stSym(rs)] +
        ((runLength ushr 26) and 0x20)
    val bsRow = (freq - 1).coerceIn(0, 127)
    val bsCol = bsIdx.coerceIn(0, 63)
    val bs = binSumm[bsRow][bsCol]
    if (rcGetCurrentShiftCount(TOT_BITS) < bs) {
      foundState = rs
      if (freq < 128) setStFreq(rs, freq + 1)
      subLow = 0L
      subHigh = bs.toLong()
      binSumm[bsRow][bsCol] =
        (bs + INTERVAL - ((bs + (1 shl (PERIOD_BITS - 2))) ushr PERIOD_BITS)) and 0xFFFF
      prevSuccess = 1
      runLength++
    } else {
      subLow = bs.toLong()
      binSumm[bsRow][bsCol] = (bs - ((bs + (1 shl (PERIOD_BITS - 2))) ushr PERIOD_BITS)) and 0xFFFF
      subHigh = BIN_SCALE.toLong()
      initEsc = EXP_ESCAPE[binSumm[bsRow][bsCol] ushr 10]
      numMasked = 1
      charMask[stSym(rs)] = escCount
      prevSuccess = 0
      foundState = 0
    }
  }

  private fun decodeSymbol1(ctx: Int) {
    subScale = ctxSummFreq(ctx).toLong()
    val p0 = ctxStats(ctx)
    val count = rcGetCurrentCount()
    if (count >= subScale) throw IOException("Corrupted RAR4 PPMd symbol1 count")
    val f0 = stFreq(p0)
    if (count < f0) {
      subHigh = f0.toLong()
      prevSuccess = if (2L * f0 > subScale) 1 else 0
      runLength += prevSuccess
      foundState = p0
      val newFreq = f0 + 4
      setStFreq(p0, newFreq)
      setCtxSummFreq(ctx, ctxSummFreq(ctx) + 4)
      if (newFreq > MAX_FREQ) rescale(ctx)
      subLow = 0L
      return
    }
    prevSuccess = 0
    val n = ctxNumStats(ctx)
    var hiCnt = f0
    var p = p0
    var i = n - 1
    while (i > 0) {
      p += 6
      hiCnt += stFreq(p)
      if (hiCnt > count) {
        subHigh = hiCnt.toLong()
        subLow = (hiCnt - stFreq(p)).toLong()
        update1(ctx, p)
        return
      }
      i--
    }
    hiBitsFlag = HB_2_FLAG[stSym(foundState)]
    subLow = hiCnt.toLong()
    charMask[stSym(p)] = escCount
    var j = n - 1
    var q = p
    while (j > 0) {
      q -= 6
      charMask[stSym(q)] = escCount
      j--
    }
    subHigh = subScale
    numMasked = n
    foundState = 0
  }

  private fun update1(ctx: Int, p: Int) {
    foundState = p
    val newFreq = stFreq(p) + 4
    setStFreq(p, newFreq)
    setCtxSummFreq(ctx, ctxSummFreq(ctx) + 4)
    if (newFreq > stFreq(p - 6)) {
      swapStates(p, p - 6)
      foundState = p - 6
      if (newFreq > MAX_FREQ) rescale(ctx)
    }
  }

  private fun makeEscFreq2(ctx: Int, diff: Int): See2Context {
    val numStats = ctxNumStats(ctx)
    return if (numStats != 256) {
      val suffix = ctxSuffix(ctx)
      val suffNumStats = if (suffix != 0) ctxNumStats(suffix) else 1
      val row = NS_2_INDX[(diff - 1).coerceIn(0, 255)].coerceIn(0, 24)
      val col =
        ((if (diff < suffNumStats - numStats) 1 else 0) +
            2 * (if (ctxSummFreq(ctx) < 11 * numStats) 1 else 0) +
            4 * (if (numMasked > diff) 1 else 0) +
            hiBitsFlag)
          .coerceIn(0, 15)
      val see = see2Cont[row][col]
      subScale = see.getMean().toLong()
      see
    } else {
      subScale = 1L
      dummySee2
    }
  }

  private fun decodeSymbol2(ctx: Int) {
    val n = ctxNumStats(ctx)
    val diff = n - numMasked
    if (diff <= 0) throw IOException("Corrupted RAR4 PPMd masked count")
    val see = makeEscFreq2(ctx, diff)
    var p = ctxStats(ctx) - 6
    val ps = IntArray(256)
    var psLen = 0
    var hiCnt = 0
    var rem = diff
    val statsEnd = ctxStats(ctx) + n * 6
    while (rem > 0) {
      do {
        p += 6
        if (p >= statsEnd) throw IOException("Corrupted RAR4 PPMd symbol2 scan")
      } while (charMask[stSym(p)] == escCount)
      hiCnt += stFreq(p)
      ps[psLen++] = p
      rem--
    }
    subScale += hiCnt.toLong()
    val count = rcGetCurrentCount()
    if (count >= subScale) throw IOException("Corrupted RAR4 PPMd symbol2 count")
    if (count < hiCnt) {
      var acc = 0
      var idx = 0
      while (idx < psLen) {
        acc += stFreq(ps[idx])
        if (acc > count) break
        idx++
      }
      val chosen = ps[idx]
      subHigh = acc.toLong()
      subLow = (acc - stFreq(chosen)).toLong()
      see.update()
      update2(ctx, chosen)
    } else {
      subLow = hiCnt.toLong()
      subHigh = subScale
      for (i in 0 until psLen) {
        charMask[stSym(ps[i])] = escCount
      }
      see.summ = (see.summ + subScale.toInt()) and 0xFFFF
      numMasked = n
      foundState = 0
    }
  }

  private fun update2(ctx: Int, p: Int) {
    foundState = p
    val newFreq = stFreq(p) + 4
    setStFreq(p, newFreq)
    setCtxSummFreq(ctx, ctxSummFreq(ctx) + 4)
    if (newFreq > MAX_FREQ) rescale(ctx)
    escCount = (escCount + 1) and 0xFF
    runLength = initRL
  }

  private fun rescale(ctx: Int) {
    val oldNs = ctxNumStats(ctx)
    val stats = ctxStats(ctx)
    var p = foundState
    while (p != stats) {
      swapStates(p, p - 6)
      p -= 6
    }
    setStFreq(stats, stFreq(stats) + 4)
    setCtxSummFreq(ctx, ctxSummFreq(ctx) + 4)
    var escFreq = ctxSummFreq(ctx) - stFreq(stats)
    val adder = if (orderFall != 0) 1 else 0
    val newF0 = (stFreq(stats) + adder) ushr 1
    setStFreq(stats, newF0)
    var sum = newF0
    var i = oldNs - 1
    var cur = stats
    while (i > 0) {
      cur += 6
      escFreq -= stFreq(cur)
      val nf = (stFreq(cur) + adder) ushr 1
      setStFreq(cur, nf)
      sum += nf
      if (nf > stFreq(cur - 6)) {
        val tmpSym = stSym(cur)
        val tmpFreq = nf
        val tmpSucc = stSucc(cur)
        var q = cur
        while (q != stats && tmpFreq > stFreq(q - 6)) {
          copyState(q, q - 6)
          q -= 6
        }
        setStSym(q, tmpSym)
        setStFreq(q, tmpFreq)
        setStSucc(q, tmpSucc)
      }
      i--
    }

    // Remove zero-frequency states.
    if (stFreq(cur) == 0) {
      var zeros = 0
      while (cur > stats && stFreq(cur) == 0) {
        zeros++
        cur -= 6
      }
      escFreq += zeros
      val newNs = oldNs - zeros
      setCtxNumStats(ctx, newNs)
      if (newNs == 1) {
        val tmpSym = stSym(stats)
        var tmpFreq = stFreq(stats)
        val tmpSucc = stSucc(stats)
        do {
          tmpFreq -= (tmpFreq ushr 1)
          escFreq = escFreq ushr 1
        } while (escFreq > 1)
        freeUnits(stats, (oldNs + 1) ushr 1)
        val one = ctxOneState(ctx)
        setStSym(one, tmpSym)
        setStFreq(one, tmpFreq)
        setStSucc(one, tmpSucc)
        foundState = one
        return
      }
      escFreq -= (escFreq ushr 1)
      setCtxSummFreq(ctx, sum + escFreq)
      val n0 = (oldNs + 1) ushr 1
      val n1 = (newNs + 1) ushr 1
      if (n0 != n1) {
        setCtxStats(ctx, shrinkUnits(stats, n0, n1))
      }
      foundState = ctxStats(ctx)
      return
    }
    escFreq -= (escFreq ushr 1)
    setCtxSummFreq(ctx, sum + escFreq)
    foundState = ctxStats(ctx)
  }

  private fun createSuccessors(skip: Boolean, p1Init: Int): Int {
    var upBranch = stSucc(foundState)
    var pc = minContext
    var p1 = p1Init
    val ps = IntArray(maxOrder + 2)
    var psLen = 0

    if (!skip) {
      ps[psLen++] = foundState
      if (ctxSuffix(pc) == 0) {
        // Jump straight to context creation loop
      } else {
        var reachedEnd = false
        if (p1 != 0) {
          pc = ctxSuffix(pc)
          if (stSucc(p1) != upBranch) {
            pc = stSucc(p1)
            reachedEnd = true
          } else {
            ps[psLen++] = p1
          }
        }
        while (!reachedEnd && ctxSuffix(pc) != 0) {
          pc = ctxSuffix(pc)
          val p =
            if (ctxNumStats(pc) != 1) {
              var s = ctxStats(pc)
              val end = s + ctxNumStats(pc) * 6
              val target = stSym(foundState)
              while (s < end && stSym(s) != target) s += 6
              if (s >= end) return 0
              s
            } else {
              ctxOneState(pc)
            }
          if (stSucc(p) != upBranch) {
            pc = stSucc(p)
            break
          }
          ps[psLen++] = p
        }
      }
    } else {
      while (ctxSuffix(pc) != 0) {
        if (p1 != 0) {
          pc = ctxSuffix(pc)
          if (stSucc(p1) != upBranch) {
            pc = stSucc(p1)
            break
          }
          ps[psLen++] = p1
          p1 = 0
        } else {
          pc = ctxSuffix(pc)
          val p =
            if (ctxNumStats(pc) != 1) {
              var s = ctxStats(pc)
              val end = s + ctxNumStats(pc) * 6
              val target = stSym(foundState)
              while (s < end && stSym(s) != target) s += 6
              if (s >= end) return 0
              s
            } else {
              ctxOneState(pc)
            }
          if (stSucc(p) != upBranch) {
            pc = stSucc(p)
            break
          }
          ps[psLen++] = p
        }
      }
    }

    if (psLen == 0) return pc
    val upSym = getU8(upBranch)
    val upSucc = upBranch + 1
    var upFreq: Int
    if (pc <= pText || pc < unitsStart || pc > heapEnd - UNIT_SIZE) return 0
    if (ctxNumStats(pc) != 1) {
      var p = ctxStats(pc)
      val ns = ctxNumStats(pc)
      val end = p + ns * 6
      while (p < end && stSym(p) != upSym) p += 6
      if (p >= end) return 0
      val cf = stFreq(p) - 1
      val s0 = ctxSummFreq(pc) - ns - cf
      upFreq =
        1 +
          if (2 * cf <= s0) {
            if (5 * cf > s0) 1 else 0
          } else if (s0 > 0) {
            (2 * cf + 3 * s0 - 1) / (2 * s0)
          } else {
            1
          }
    } else {
      upFreq = stFreq(ctxOneState(pc))
    }

    while (psLen > 0) {
      val nc = allocContext()
      if (nc == 0) return 0
      setCtxNumStats(nc, 1)
      val one = ctxOneState(nc)
      setStSym(one, upSym)
      setStFreq(one, upFreq)
      setStSucc(one, upSucc)
      setCtxSuffix(nc, pc)
      pc = nc
      setStSucc(ps[--psLen], pc)
    }
    return pc
  }

  private fun updateModel() {
    val fsSym = stSym(foundState)
    val fsFreq = stFreq(foundState)
    val fsSucc = stSucc(foundState)
    var p = 0
    val minSuff = ctxSuffix(minContext)
    if (fsFreq < MAX_FREQ / 4 && minSuff != 0) {
      if (ctxNumStats(minSuff) != 1) {
        p = ctxStats(minSuff)
        if (stSym(p) != fsSym) {
          val end = p + ctxNumStats(minSuff) * 6
          do {
            p += 6
          } while (p < end && stSym(p) != fsSym)
          if (p < end && stFreq(p) >= stFreq(p - 6)) {
            swapStates(p, p - 6)
            p -= 6
          }
        }
        if (p < ctxStats(minSuff) + ctxNumStats(minSuff) * 6 && stFreq(p) < MAX_FREQ - 9) {
          setStFreq(p, stFreq(p) + 2)
          setCtxSummFreq(minSuff, ctxSummFreq(minSuff) + 2)
        }
      } else {
        p = ctxOneState(minSuff)
        if (stFreq(p) < 32) setStFreq(p, stFreq(p) + 1)
      }
    }

    if (orderFall == 0) {
      val nc = createSuccessors(skip = true, p1Init = p)
      minContext = nc
      maxContext = nc
      if (minContext == 0) {
        restartModelRare()
        escCount = 0
        return
      }
      setStSucc(foundState, minContext)
      return
    }

    putU8(pText++, fsSym)
    var successor = pText
    if (pText >= fakeUnitsStart) {
      restartModelRare()
      escCount = 0
      return
    }
    var curSucc = fsSucc
    if (curSucc != 0) {
      if (curSucc <= pText) {
        curSucc = createSuccessors(skip = false, p1Init = p)
        if (curSucc == 0) {
          restartModelRare()
          escCount = 0
          return
        }
      }
      if (--orderFall == 0) {
        successor = curSucc
        if (maxContext != minContext) pText--
      }
    } else {
      setStSucc(foundState, successor)
      curSucc = minContext
    }

    val ns = ctxNumStats(minContext)
    val s0 = ctxSummFreq(minContext) - ns - (fsFreq - 1)
    var pc = maxContext
    while (pc != minContext && pc != 0) {
      val ns1 = ctxNumStats(pc)
      if (ns1 != 1) {
        if ((ns1 and 1) == 0) {
          val oldNu = ns1 ushr 1
          if (ns1 >= 256 || oldNu >= UNITS_2_INDX.size) {
            restartModelRare()
            escCount = 0
            return
          }
          val expanded = expandUnits(ctxStats(pc), oldNu)
          if (expanded == 0) {
            restartModelRare()
            escCount = 0
            return
          }
          setCtxStats(pc, expanded)
        }
        val sf =
          ctxSummFreq(pc) +
            (if (2 * ns1 < ns) 1 else 0) +
            2 * ((if (4 * ns1 <= ns) 1 else 0) and (if (ctxSummFreq(pc) <= 8 * ns1) 1 else 0))
        setCtxSummFreq(pc, sf)
      } else {
        val st = allocUnits(1)
        if (st == 0) {
          restartModelRare()
          escCount = 0
          return
        }
        val one = ctxOneState(pc)
        val sym0 = stSym(one)
        var freq0 = stFreq(one)
        val succ0 = stSucc(one)
        setCtxStats(pc, st)
        setStSym(st, sym0)
        freq0 = if (freq0 < MAX_FREQ / 4 - 1) freq0 * 2 else MAX_FREQ - 4
        setStFreq(st, freq0)
        setStSucc(st, succ0)
        setCtxSummFreq(pc, freq0 + initEsc + if (ns > 3) 1 else 0)
      }
      var cf = 2 * fsFreq * (ctxSummFreq(pc) + 6)
      val sf = s0 + ctxSummFreq(pc)
      if (cf < 6 * sf) {
        cf = 1 + (if (cf > sf) 1 else 0) + (if (cf >= 4 * sf) 1 else 0)
        setCtxSummFreq(pc, ctxSummFreq(pc) + 3)
      } else {
        cf =
          4 +
            (if (cf >= 9 * sf) 1 else 0) +
            (if (cf >= 12 * sf) 1 else 0) +
            (if (cf >= 15 * sf) 1 else 0)
        setCtxSummFreq(pc, ctxSummFreq(pc) + cf)
      }
      val newState = ctxStats(pc) + ns1 * 6
      setStSucc(newState, successor)
      setStSym(newState, fsSym)
      setStFreq(newState, cf)
      setCtxNumStats(pc, ns1 + 1)
      pc = ctxSuffix(pc)
    }
    maxContext = curSucc
    minContext = curSucc
  }
}
