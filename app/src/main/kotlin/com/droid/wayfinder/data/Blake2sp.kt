// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0
//
// Clean-room pure-Kotlin implementation of BLAKE2sp (8-way parallel BLAKE2s tree hash, RFC 7693)
// used by RAR 5.0 `-htb` integrity verification.

package com.droid.wayfinder.data

/** Streaming BLAKE2sp-256 (32-byte digest) hasher matching RAR 5.0's `EXTRA_HASH` (`type = 0`). */
internal class Blake2sp {
  private val leaves = Array(PARALLELISM) { i -> Blake2sNode(nodeOffset = i, nodeDepth = 0) }
  private val root = Blake2sNode(nodeOffset = 0, nodeDepth = 1)
  private val buf = ByteArray(STRIPE_BYTES)
  private var bufLen = 0

  fun update(input: ByteArray, offset: Int = 0, length: Int = input.size) {
    var pos = offset
    var rem = length
    if (rem <= 0) return

    if (bufLen > 0) {
      val fill = minOf(rem, STRIPE_BYTES - bufLen)
      System.arraycopy(input, pos, buf, bufLen, fill)
      bufLen += fill
      pos += fill
      rem -= fill
      if (bufLen == STRIPE_BYTES) {
        for (i in 0 until PARALLELISM) {
          leaves[i].update(buf, i * BLOCK_BYTES, BLOCK_BYTES)
        }
        bufLen = 0
      }
    }

    while (rem >= STRIPE_BYTES) {
      for (i in 0 until PARALLELISM) {
        leaves[i].update(input, pos + i * BLOCK_BYTES, BLOCK_BYTES)
      }
      pos += STRIPE_BYTES
      rem -= STRIPE_BYTES
    }

    if (rem > 0) {
      System.arraycopy(input, pos, buf, 0, rem)
      bufLen = rem
    }
  }

  fun digest(): ByteArray {
    var pos = 0
    var leafIdx = 0
    while (pos < bufLen && leafIdx < PARALLELISM) {
      val take = minOf(BLOCK_BYTES, bufLen - pos)
      leaves[leafIdx].update(buf, pos, take)
      pos += take
      leafIdx++
    }
    bufLen = 0

    for (i in 0 until PARALLELISM) {
      val leafDigest = leaves[i].finish(isLastNode = i == PARALLELISM - 1)
      root.update(leafDigest, 0, DIGEST_BYTES)
    }
    return root.finish(isLastNode = true)
  }

  private class Blake2sNode(nodeOffset: Int, nodeDepth: Int) {
    private val h = IntArray(8)
    private val block = ByteArray(BLOCK_BYTES)
    private var blockLen = 0
    private var t0 = 0
    private var t1 = 0
    private val m = IntArray(16)
    private val v = IntArray(16)

    init {
      System.arraycopy(IV, 0, h, 0, 8)
      // Parameter block P[0..3]:
      // P[0]: digest_len=32 | key_len=0<<8 | fanout=8<<16 | depth=2<<24
      h[0] = h[0] xor 0x02080020
      // P[1]: leaf_length = 0
      // P[2]: node_offset (low 32 bits)
      h[2] = h[2] xor nodeOffset
      // P[3]: node_offset_hi=0 (16b) | node_depth<<16 | inner_length=32<<24
      h[3] = h[3] xor ((DIGEST_BYTES shl 24) or ((nodeDepth and 0xFF) shl 16))
    }

    fun update(src: ByteArray, offset: Int, length: Int) {
      var pos = offset
      var rem = length
      while (rem > 0) {
        if (blockLen == BLOCK_BYTES) {
          incrementCounter(BLOCK_BYTES)
          compress(block, 0, isLastBlock = false, isLastNode = false)
          blockLen = 0
        }
        val take = minOf(rem, BLOCK_BYTES - blockLen)
        System.arraycopy(src, pos, block, blockLen, take)
        blockLen += take
        pos += take
        rem -= take
      }
    }

    fun finish(isLastNode: Boolean): ByteArray {
      incrementCounter(blockLen)
      if (blockLen < BLOCK_BYTES) {
        block.fill(0, blockLen, BLOCK_BYTES)
      }
      compress(block, 0, isLastBlock = true, isLastNode = isLastNode)
      val out = ByteArray(DIGEST_BYTES)
      for (i in 0 until 8) {
        val w = h[i]
        val off = i * 4
        out[off] = w.toByte()
        out[off + 1] = (w ushr 8).toByte()
        out[off + 2] = (w ushr 16).toByte()
        out[off + 3] = (w ushr 24).toByte()
      }
      return out
    }

    private fun incrementCounter(inc: Int) {
      val prev = t0.toLong() and 0xFFFFFFFFL
      val next = prev + inc.toLong()
      t0 = next.toInt()
      if (next > 0xFFFFFFFFL) {
        t1++
      }
    }

    private fun compress(data: ByteArray, offset: Int, isLastBlock: Boolean, isLastNode: Boolean) {
      for (i in 0 until 16) {
        val j = offset + i * 4
        m[i] =
          (data[j].toInt() and 0xFF) or
            ((data[j + 1].toInt() and 0xFF) shl 8) or
            ((data[j + 2].toInt() and 0xFF) shl 16) or
            ((data[j + 3].toInt() and 0xFF) shl 24)
      }

      System.arraycopy(h, 0, v, 0, 8)
      System.arraycopy(IV, 0, v, 8, 8)
      v[12] = v[12] xor t0
      v[13] = v[13] xor t1
      if (isLastBlock) v[14] = v[14] xor -1
      if (isLastNode) v[15] = v[15] xor -1

      for (r in 0 until 10) {
        val s = SIGMA[r]
        g(0, 4, 8, 12, m[s[0]], m[s[1]])
        g(1, 5, 9, 13, m[s[2]], m[s[3]])
        g(2, 6, 10, 14, m[s[4]], m[s[5]])
        g(3, 7, 11, 15, m[s[6]], m[s[7]])
        g(0, 5, 10, 15, m[s[8]], m[s[9]])
        g(1, 6, 11, 12, m[s[10]], m[s[11]])
        g(2, 7, 8, 13, m[s[12]], m[s[13]])
        g(3, 4, 9, 14, m[s[14]], m[s[15]])
      }

      for (i in 0 until 8) {
        h[i] = h[i] xor v[i] xor v[i + 8]
      }
    }

    private fun g(a: Int, b: Int, c: Int, d: Int, x: Int, y: Int) {
      var va = v[a]
      var vb = v[b]
      var vc = v[c]
      var vd = v[d]

      va = va + vb + x
      vd = Integer.rotateRight(vd xor va, 16)
      vc += vd
      vb = Integer.rotateRight(vb xor vc, 12)
      va = va + vb + y
      vd = Integer.rotateRight(vd xor va, 8)
      vc += vd
      vb = Integer.rotateRight(vb xor vc, 7)

      v[a] = va
      v[b] = vb
      v[c] = vc
      v[d] = vd
    }
  }

  companion object {
    private const val PARALLELISM = 8
    private const val BLOCK_BYTES = 64
    private const val STRIPE_BYTES = PARALLELISM * BLOCK_BYTES // 512 bytes
    const val DIGEST_BYTES = 32

    private val IV =
      intArrayOf(
        0x6A09E667,
        0xBB67AE85.toInt(),
        0x3C6EF372,
        0xA54FF53A.toInt(),
        0x510E527F,
        0x9B05688C.toInt(),
        0x1F83D9AB,
        0x5BE0CD19,
      )

    private val SIGMA =
      arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
        intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
        intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
        intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
        intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
        intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
        intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
        intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
        intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0),
      )
  }
}
