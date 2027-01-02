// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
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
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Date
import java.util.EnumSet
import java.util.LinkedHashMap
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.CorruptedInputException
import org.tukaani.xz.LZMA2InputStream
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.LZMAInputStream
import org.tukaani.xz.MemoryLimitException
import org.tukaani.xz.XZFormatException
import org.tukaani.xz.XZIOException

/**
 * Hardened `.7z` (and `.cb7`) browsing, password verification, streaming extraction, and archive
 * creation backed by Apache Commons Compress (`SevenZFile` / `SevenZOutputFile`) and AOSP's Public
 * Domain `xz-java`.
 */
object SevenZSupport {
  /** Hard ceiling on LZMA/LZMA2 decompression dictionary memory per stream (128 MiB). */
  const val MAX_MEMORY_LIMIT_KB: Int = 128 * 1024

  /** Hard ceiling on raw 7z `NextHeader` metadata size (32 MiB). */
  private const val MAX_HEADER_BYTES: Long = 32L shl 20

  /**
   * Hard ceiling on preceding solid-folder bytes skipped during random-access preview/read (256
   * MiB).
   */
  const val MAX_SOLID_SKIP_BYTES: Long = 256L shl 20

  /**
   * Opened [SevenZFile] bundled with post-decrypt header inspection metadata so `-mhe=on` archives
   * lease their true folder dictionary budget and enforce solid-folder random-access skip limits.
   */
  class OpenedSevenZ(
    val file: SevenZFile,
    val maxEstimatedDictBytes: Long,
    val folderByOrdinal: IntArray,
  ) : Closeable {
    override fun close() = file.close()
  }

  /**
   * Hard ceiling on `7zAES` SHA-256 key-stretching exponent (`2^22` = 4,194,304 iterations;
   * standard 7-Zip uses `19`). Prevents CPU-exhaustion DoS from crafted headers with
   * `numCyclesPower = 23..62`.
   */
  const val MAX_AES_CYCLES_POWER: Int = 22

  private const val SIGNATURE_HEADER_BYTES = 32
  private const val FILE_ATTRIBUTE_REPARSE_POINT = 0x0400
  private const val MAX_VERIFY_DECRYPT_BYTES = 4L shl 20
  private const val DEFAULT_AES_CYCLES_POWER = 19
  private const val PROBE_CACHE_MAX = 8

  private const val NID_END = 0x00
  private const val NID_HEADER = 0x01
  private const val NID_ARCHIVE_PROPERTIES = 0x02
  private const val NID_ADDITIONAL_STREAMS_INFO = 0x03
  private const val NID_MAIN_STREAMS_INFO = 0x04
  private const val NID_FILES_INFO = 0x05
  private const val NID_PACK_INFO = 0x06
  private const val NID_UNPACK_INFO = 0x07
  private const val NID_SUB_STREAMS_INFO = 0x08
  private const val NID_SIZE = 0x09
  private const val NID_CRC = 0x0A
  private const val NID_FOLDER = 0x0B
  private const val NID_CODERS_UNPACK_SIZE = 0x0C
  private const val NID_NUM_UNPACK_STREAM = 0x0D
  private const val NID_EMPTY_STREAM = 0x0E
  private const val NID_ENCODED_HEADER = 0x17

  data class EncryptionProbe(
    val headerEncrypted: Boolean,
    val encryptedOrdinals: Set<Int>,
    val maxEstimatedFolderDictBytes: Long = 4L shl 20,
  ) {
    val isAnyEncrypted: Boolean
      get() = headerEncrypted || encryptedOrdinals.isNotEmpty()
  }

  private data class ProbeCacheKey(val path: String, val length: Long, val modified: Long)

  private val probeCache =
    object : LinkedHashMap<ProbeCacheKey, EncryptionProbe>(PROBE_CACHE_MAX + 1, 0.75f, true) {
      override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<ProbeCacheKey, EncryptionProbe>?,
      ): Boolean = size > PROBE_CACHE_MAX
    }

  private val SEVEN_Z_MAGIC =
    byteArrayOf(
      0x37,
      0x7A,
      0xBC.toByte(),
      0xAF.toByte(),
      0x27,
      0x1C,
    )

  private val AES_CODER_ID = byteArrayOf(0x06, 0xF1.toByte(), 0x07, 0x01)
  private val LZMA_CODER_ID = byteArrayOf(0x03, 0x01, 0x01)
  private val LZMA2_CODER_ID = byteArrayOf(0x21)
  private val ARM64_CODER_ID = byteArrayOf(0x0A)
  private val RISCV_CODER_ID = byteArrayOf(0x0B)
  private val PPMD_CODER_ID = byteArrayOf(0x03, 0x04, 0x01)
  private val ZSTD_CODER_ID = byteArrayOf(0x04, 0xF7.toByte(), 0x11, 0x01)
  private val BCJ2_CODER_ID = byteArrayOf(0x03, 0x03, 0x01, 0x1B)

  private val COPY_CODER_ID = byteArrayOf(0x00)
  private val DEFLATE_CODER_ID = byteArrayOf(0x04, 0x01, 0x08)
  private val BZIP2_CODER_ID = byteArrayOf(0x04, 0x02, 0x02)

  private val SUPPORTED_CODER_IDS: List<ByteArray> =
    listOf(
      COPY_CODER_ID,
      LZMA_CODER_ID,
      LZMA2_CODER_ID,
      DEFLATE_CODER_ID,
      byteArrayOf(0x04, 0x01, 0x09), // DEFLATE64
      BZIP2_CODER_ID,
      AES_CODER_ID,
      byteArrayOf(0x03, 0x03, 0x01, 0x03), // BCJ_X86
      byteArrayOf(0x03, 0x03, 0x02, 0x05), // BCJ_PPC
      byteArrayOf(0x03, 0x03, 0x04, 0x01), // BCJ_IA64
      byteArrayOf(0x03, 0x03, 0x05, 0x01), // BCJ_ARM
      byteArrayOf(0x03, 0x03, 0x07, 0x01), // BCJ_ARM_THUMB
      byteArrayOf(0x03, 0x03, 0x08, 0x05), // BCJ_SPARC
      byteArrayOf(0x03), // DELTA
    )

  /**
   * Zero-reflection pure-Kotlin 7z header inspector. Parses `SignatureHeader` + `NextHeader`
   * (including decompressing `-mhc=on` LZMA/LZMA2/Copy/Deflate/BZip2 `EncodedHeader` streams and
   * decrypting `-mhe=on` AES-encrypted headers when a password is supplied) BEFORE `SevenZFile` is
   * instantiated, so:
   * 1. `7zAES` `numCyclesPower` > [MAX_AES_CYCLES_POWER] is rejected instantaneously even inside
   *    compressed or encrypted headers (eliminating KDF CPU DoS).
   * 2. Unsupported codecs (`ARM64`, `RISC-V`, `BCJ2`, `PPMd`, `Zstd`, etc.) fail fast with clean
   *    localized [ArchiveErrorException] messages and zero path leakage.
   * 3. Per-entry encryption ordinals and folder dictionary memory estimates are computed without
   *    allocating file payload decoders or reflecting into Apache Commons Compress private fields.
   */
  private object SevenZHeaderInspector {
    private data class ParsedCoder(
      val id: ByteArray,
      val numIn: Long,
      val numOut: Long,
      val props: ByteArray?,
    )

    private data class ParsedFolder(
      val coders: List<ParsedCoder>,
      val bindPairs: List<Pair<Int, Int>>, // (inIndex, outIndex)
      val packedIndices: List<Int>,
      val totalOutStreams: Int,
      var unpackSizes: LongArray = LongArray(0),
      var hasCrc: Boolean = false,
      var crc: Long = 0L,
    ) {
      fun finalUnpackSize(): Long {
        if (unpackSizes.isEmpty()) return 0L
        val boundOuts = bindPairs.mapTo(HashSet()) { it.second }
        for (i in unpackSizes.indices.reversed()) {
          if (i !in boundOuts) return unpackSizes[i]
        }
        return unpackSizes.last()
      }
    }

    private data class ParsedStreamsInfo(
      val packPos: Long,
      val packSizes: LongArray,
      val folders: List<ParsedFolder>,
      val numUnpackStreamsInFolders: IntArray,
    )

    private class ByteCursor(private val data: ByteArray) {
      var pos: Int = 0
        private set

      val remaining: Int
        get() = data.size - pos

      fun readByte(): Int {
        if (pos >= data.size) throw EOFException("Truncated 7z header")
        return data[pos++].toInt() and 0xFF
      }

      fun peekByte(): Int {
        if (pos >= data.size) throw EOFException("Truncated 7z header")
        return data[pos].toInt() and 0xFF
      }

      fun readBytes(len: Int): ByteArray {
        if (len < 0 || len > remaining) throw EOFException("Truncated 7z header")
        val out = data.copyOfRange(pos, pos + len)
        pos += len
        return out
      }

      fun skip(len: Long) {
        if (len < 0L || len > remaining.toLong()) throw EOFException("Truncated 7z header")
        pos += len.toInt()
      }

      fun readUint32Le(): Long {
        if (remaining < 4) throw EOFException("Truncated 7z header")
        val v =
          ByteBuffer.wrap(data, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
        pos += 4
        return v
      }

      fun readUint64(): Long {
        val first = readByte()
        var mask = 0x80
        var value = 0L
        for (i in 0 until 8) {
          if ((first and mask) == 0) {
            value = value or ((first and (mask - 1)).toLong() shl (8 * i))
            return value
          }
          value = value or (readByte().toLong() shl (8 * i))
          mask = mask ushr 1
        }
        return value
      }

      fun readBitSet(count: Int): BooleanArray {
        if (count < 0 || count > ZipFileSystem.MAX_ENTRIES) {
          throw IOException("Invalid 7z bitset length ($count)")
        }
        val bytesNeeded = (count.toLong() + 7L) / 8L
        if (bytesNeeded > remaining.toLong()) {
          throw EOFException("Truncated 7z bitset ($count bits)")
        }
        val bits = BooleanArray(count)
        var mask = 0
        var cur = 0
        for (i in 0 until count) {
          if (mask == 0) {
            cur = readByte()
            mask = 0x80
          }
          bits[i] = (cur and mask) != 0
          mask = mask ushr 1
        }
        return bits
      }

      fun readAllOrBitSet(count: Int): BooleanArray {
        if (count < 0 || count > ZipFileSystem.MAX_ENTRIES) {
          throw IOException("Invalid 7z bitset length ($count)")
        }
        val allDefined = readByte()
        return if (allDefined != 0) BooleanArray(count) { true } else readBitSet(count)
      }
    }

    data class InspectionResult(
      val headerEncrypted: Boolean,
      val encryptedOrdinals: Set<Int>,
      val maxEstimatedDictBytes: Long,
      val folderByOrdinal: IntArray = IntArray(0),
    )

    fun inspect(
      file: File,
      archivePath: String,
      password: String?,
      nextHeader: ByteArray,
      maxMemBytes: Long = ArchiveMemoryBudget.maxPerDecoderBytes(),
    ): InspectionResult {
      val effectiveMaxMem = minOf(maxMemBytes, ArchiveMemoryBudget.maxPerDecoderBytes())
      if (nextHeader.isEmpty()) {
        return InspectionResult(
          headerEncrypted = false,
          encryptedOrdinals = emptySet(),
          maxEstimatedDictBytes = 4L shl 20,
        )
      }
      val firstNid = nextHeader[0].toInt() and 0xFF
      if (firstNid == NID_HEADER) {
        return parsePlainHeader(nextHeader, headerEncrypted = false, maxMemBytes = effectiveMaxMem)
      }
      if (firstNid != NID_ENCODED_HEADER) {
        return InspectionResult(
          headerEncrypted = false,
          encryptedOrdinals = emptySet(),
          maxEstimatedDictBytes = 4L shl 20,
        )
      }

      val cursor = ByteCursor(nextHeader)
      cursor.readByte() // NID_ENCODED_HEADER
      val encStreams =
        try {
          parseStreamsInfo(cursor)
        } catch (e: ArchiveErrorException) {
          throw e
        } catch (e: IOException) {
          throw e
        }
      validateFolders(encStreams.folders, effectiveMaxMem)

      val headerFolder =
        encStreams.folders.firstOrNull()
          ?: return InspectionResult(
            headerEncrypted = false,
            encryptedOrdinals = emptySet(),
            maxEstimatedDictBytes = 4L shl 20,
          )
      val headerEncrypted = headerFolder.coders.any { it.id.contentEquals(AES_CODER_ID) }
      if (headerEncrypted && password == null) {
        return InspectionResult(
          headerEncrypted = true,
          encryptedOrdinals = emptySet(),
          maxEstimatedDictBytes = 4L shl 20,
        )
      }

      // Decode the EncodedHeader stream (decompressing -mhc=on and/or decrypting -mhe=on) so we can
      // validate EVERY inner folder coder before SevenZFile ever opens!
      val plainHeader =
        try {
          decodeEncodedHeaderFolder(file, encStreams, headerFolder, password, effectiveMaxMem)
        } catch (e: ArchiveErrorException) {
          throw e
        } catch (e: ZipPasswordRequiredException) {
          throw e
        } catch (e: OutOfMemoryError) {
          throw ArchiveErrorException(
            kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
            message = "Not enough memory to open this archive",
            cause = e,
          )
        } catch (e: Error) {
          throw e
        } catch (e: Exception) {
          if (headerEncrypted) {
            throw ZipPasswordRequiredException(
                archivePath = archivePath,
                wrongPassword = true,
              )
              .also { it.initCause(e) }
          }
          throw translateOpenError(e)
        }

      if (plainHeader.isEmpty() || (plainHeader[0].toInt() and 0xFF) != NID_HEADER) {
        if (headerEncrypted) {
          throw ZipPasswordRequiredException(archivePath = archivePath, wrongPassword = true)
        }
        throw IOException("Corrupted 7z decoded metadata header")
      }
      return parsePlainHeader(
        plainHeader,
        headerEncrypted = headerEncrypted,
        maxMemBytes = effectiveMaxMem,
      )
    }

    private fun parsePlainHeader(
      plainHeader: ByteArray,
      headerEncrypted: Boolean,
      maxMemBytes: Long,
    ): InspectionResult {
      val c = ByteCursor(plainHeader)
      if (c.readByte() != NID_HEADER) {
        return InspectionResult(headerEncrypted, emptySet(), 4L shl 20)
      }
      var mainStreams: ParsedStreamsInfo? = null
      var maxDict = 4L shl 20
      var folderHasAes = BooleanArray(0)
      val encryptedOrdinals = HashSet<Int>()
      var folderByOrdinal = IntArray(0)

      while (c.remaining > 0) {
        val nid = c.readByte()
        when (nid) {
          NID_END -> break
          NID_ARCHIVE_PROPERTIES -> {
            while (c.remaining > 0) {
              val propType = c.readByte()
              if (propType == NID_END) break
              val propSize = c.readUint64()
              c.skip(propSize)
            }
          }
          NID_ADDITIONAL_STREAMS_INFO -> {
            val add = parseStreamsInfo(c)
            val (_, addDict) = validateFolders(add.folders, maxMemBytes)
            if (addDict > maxDict) maxDict = addDict
          }
          NID_MAIN_STREAMS_INFO -> {
            val ms = parseStreamsInfo(c)
            val (aesFlags, dict) = validateFolders(ms.folders, maxMemBytes)
            folderHasAes = aesFlags
            if (dict > maxDict) maxDict = dict
            mainStreams = ms
          }
          NID_FILES_INFO -> {
            val numFilesLong = c.readUint64()
            if (numFilesLong < 0L || numFilesLong > ZipFileSystem.MAX_ENTRIES.toLong()) {
              throw IOException("This 7z archive has too many entries ($numFilesLong)")
            }
            val numFiles = numFilesLong.toInt()
            var emptyStreams: BooleanArray? = null
            while (c.remaining > 0) {
              val propType = c.readByte()
              if (propType == NID_END) break
              val propSize = c.readUint64()
              if (propType == NID_EMPTY_STREAM) {
                val propStart = c.pos
                emptyStreams = c.readBitSet(numFiles)
                val consumed = c.pos - propStart
                if (propSize > consumed) c.skip(propSize - consumed)
              } else {
                c.skip(propSize)
              }
            }
            val ms = mainStreams
            if (ms != null) {
              val foldersMap = IntArray(numFiles) { -1 }
              val subCounts = ms.numUnpackStreamsInFolders
              var curFolder = 0
              var remInFolder = if (subCounts.isNotEmpty()) subCounts[0] else 0
              for (entryIdx in 0 until numFiles) {
                if (emptyStreams != null && emptyStreams[entryIdx]) continue
                while (curFolder < subCounts.size && remInFolder <= 0) {
                  curFolder++
                  remInFolder = if (curFolder < subCounts.size) subCounts[curFolder] else 0
                }
                if (curFolder < subCounts.size) {
                  foldersMap[entryIdx] = curFolder
                  if (curFolder < folderHasAes.size && folderHasAes[curFolder]) {
                    encryptedOrdinals += entryIdx
                  }
                }
                remInFolder--
              }
              folderByOrdinal = foldersMap
            }
          }
          else -> break
        }
      }
      return InspectionResult(
        headerEncrypted = headerEncrypted,
        encryptedOrdinals = encryptedOrdinals,
        maxEstimatedDictBytes = maxDict.coerceAtMost(maxMemBytes),
        folderByOrdinal = folderByOrdinal,
      )
    }

    private fun parseStreamsInfo(c: ByteCursor): ParsedStreamsInfo {
      var packPos = 0L
      var packSizes = LongArray(0)
      var folders: List<ParsedFolder> = emptyList()
      var numUnpackStreams = IntArray(0)

      var nid = c.readByte()
      if (nid == NID_PACK_INFO) {
        packPos = c.readUint64()
        val numPackLong = c.readUint64()
        if (numPackLong < 0L || numPackLong > MAX_PARSED_FOLDERS) {
          throw IOException("Invalid 7z pack stream count ($numPackLong)")
        }
        val numPack = numPackLong.toInt()
        packSizes = LongArray(numPack)
        while (true) {
          val sub = c.readByte()
          when (sub) {
            NID_END -> break
            NID_SIZE -> {
              for (i in 0 until numPack) packSizes[i] = c.readUint64()
            }
            NID_CRC -> {
              val defined = c.readAllOrBitSet(numPack)
              for (d in defined) if (d) c.readUint32Le()
            }
            else -> throw IOException("Unexpected 7z PackInfo NID ($sub)")
          }
        }
        nid = c.readByte()
      }

      if (nid == NID_UNPACK_INFO) {
        val parsedFolders = ArrayList<ParsedFolder>()
        var sawFolders = false
        while (true) {
          val sub = c.readByte()
          when (sub) {
            NID_END -> break
            NID_FOLDER -> {
              if (sawFolders) throw IOException("Duplicate 7z folder block")
              sawFolders = true
              val numFoldersLong = c.readUint64()
              if (numFoldersLong < 0L || numFoldersLong > MAX_PARSED_FOLDERS) {
                throw IOException("Invalid 7z folder count ($numFoldersLong)")
              }
              val external = c.readByte()
              if (external != 0) throw IOException("Unsupported external 7z folder data")
              for (fIdx in 0 until numFoldersLong.toInt()) {
                parsedFolders += parseFolder(c)
              }
            }
            NID_CODERS_UNPACK_SIZE -> {
              for (f in parsedFolders) {
                val sizes = LongArray(f.totalOutStreams)
                for (i in sizes.indices) sizes[i] = c.readUint64()
                f.unpackSizes = sizes
              }
            }
            NID_CRC -> {
              val defined = c.readAllOrBitSet(parsedFolders.size)
              for (i in parsedFolders.indices) {
                if (defined[i]) {
                  parsedFolders[i].hasCrc = true
                  parsedFolders[i].crc = c.readUint32Le()
                }
              }
            }
            else -> throw IOException("Unexpected 7z UnpackInfo NID ($sub)")
          }
        }
        folders = parsedFolders
        numUnpackStreams = IntArray(folders.size) { 1 }
        nid = c.readByte()
      }

      if (nid == NID_SUB_STREAMS_INFO) {
        while (true) {
          val sub = c.readByte()
          when (sub) {
            NID_END -> break
            NID_NUM_UNPACK_STREAM -> {
              var totalSubstreams = 0L
              for (i in folders.indices) {
                val cnt = c.readUint64()
                if (cnt < 0L || cnt > ZipFileSystem.MAX_ENTRIES.toLong()) {
                  throw IOException("Invalid 7z substream count ($cnt)")
                }
                totalSubstreams += cnt
                if (totalSubstreams > ZipFileSystem.MAX_ENTRIES.toLong()) {
                  throw IOException("This 7z archive has too many substreams ($totalSubstreams)")
                }
                numUnpackStreams[i] = cnt.toInt()
              }
            }
            NID_SIZE -> {
              for (i in folders.indices) {
                val n = numUnpackStreams[i]
                if (n > 1) {
                  repeat(n - 1) { c.readUint64() }
                }
              }
            }
            NID_CRC -> {
              var numDigests = 0L
              for (i in folders.indices) {
                if (numUnpackStreams[i] != 1 || !folders[i].hasCrc) {
                  numDigests += numUnpackStreams[i].toLong()
                  if (numDigests > ZipFileSystem.MAX_ENTRIES.toLong()) {
                    throw IOException("This 7z archive has too many CRC digests ($numDigests)")
                  }
                }
              }
              val defined = c.readAllOrBitSet(numDigests.toInt())
              for (d in defined) if (d) c.readUint32Le()
            }
            else -> throw IOException("Unexpected 7z SubStreamsInfo NID ($sub)")
          }
        }
        nid = c.readByte()
      }

      if (nid != NID_END) {
        throw IOException("Expected 7z StreamsInfo end marker (got $nid)")
      }
      return ParsedStreamsInfo(packPos, packSizes, folders, numUnpackStreams)
    }

    private fun parseFolder(c: ByteCursor): ParsedFolder {
      val numCodersLong = c.readUint64()
      if (numCodersLong <= 0L || numCodersLong > 64L) {
        throw IOException("Invalid 7z coder count ($numCodersLong)")
      }
      val coders = ArrayList<ParsedCoder>(numCodersLong.toInt())
      var totalIn = 0L
      var totalOut = 0L
      for (i in 0 until numCodersLong.toInt()) {
        val flags = c.readByte()
        val idSize = flags and 0x0F
        val isComplex = (flags and 0x10) != 0
        val hasAttrs = (flags and 0x20) != 0
        val id = c.readBytes(idSize)
        val numIn = if (isComplex) c.readUint64() else 1L
        val numOut = if (isComplex) c.readUint64() else 1L
        val props =
          if (hasAttrs) {
            val ps = c.readUint64()
            if (ps < 0L || ps > 65536L) throw IOException("Invalid 7z coder properties size ($ps)")
            c.readBytes(ps.toInt())
          } else {
            null
          }
        if (numIn <= 0L || numOut <= 0L || totalIn + numIn > 256L || totalOut + numOut > 256L) {
          throw IOException("Invalid 7z folder stream count")
        }
        coders += ParsedCoder(id, numIn, numOut, props)
        totalIn += numIn
        totalOut += numOut
      }
      val numBindPairs = (totalOut - 1L).toInt()
      val bindPairs = ArrayList<Pair<Int, Int>>(numBindPairs.coerceAtLeast(0))
      val boundIn = HashSet<Int>()
      for (i in 0 until numBindPairs) {
        val inIdx = c.readUint64().toInt()
        val outIdx = c.readUint64().toInt()
        bindPairs += inIdx to outIdx
        boundIn += inIdx
      }
      val numPacked = (totalIn - numBindPairs).toInt()
      if (numPacked <= 0) throw IOException("Invalid 7z packed stream count")
      val packedIndices = ArrayList<Int>(numPacked)
      if (numPacked == 1) {
        var found = -1
        for (i in 0 until totalIn.toInt()) {
          if (i !in boundIn) {
            found = i
            break
          }
        }
        if (found < 0) throw IOException("Corrupted 7z folder bind pairs")
        packedIndices += found
      } else {
        for (i in 0 until numPacked) packedIndices += c.readUint64().toInt()
      }
      return ParsedFolder(coders, bindPairs, packedIndices, totalOut.toInt())
    }

    private fun estimateCoderMemoryBytes(coder: ParsedCoder): Long =
      when {
        coder.id.contentEquals(LZMA2_CODER_ID) -> {
          val props = coder.props
          if (props != null && props.isNotEmpty()) estimateLzma2DictBytes(props[0].toInt() and 0xFF)
          else 4L shl 20
        }
        coder.id.contentEquals(LZMA_CODER_ID) -> {
          val props = coder.props
          if (props != null && props.size >= 5) {
            ByteBuffer.wrap(props, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
          } else {
            4L shl 20
          }
        }
        coder.id.contentEquals(BZIP2_CODER_ID) -> 4L shl 20
        coder.id.contentEquals(DEFLATE_CODER_ID) || coder.id.contentEquals(AES_CODER_ID) ->
          64L shl 10
        else -> 0L
      }

    private fun validateFolders(
      folders: List<ParsedFolder>,
      maxAllowedDict: Long = ArchiveMemoryBudget.maxPerDecoderBytes(),
    ): Pair<BooleanArray, Long> {
      val folderHasAes = BooleanArray(folders.size)
      var maxDictBytes = 4L shl 20

      for (fIdx in folders.indices) {
        val folder = folders[fIdx]
        var folderMemBytes = 0L
        for (coder in folder.coders) {
          if (coder.numIn != 1L || coder.numOut != 1L || coder.id.contentEquals(BCJ2_CODER_ID)) {
            throw ArchiveErrorException(
              kind = ArchiveErrorKind.SEVEN_Z_UNSUPPORTED_CODEC,
              message = "This 7z archive uses BCJ2 compression, which isn't supported yet",
              detail = "BCJ2",
            )
          }
          if (coder.id.contentEquals(AES_CODER_ID)) {
            folderHasAes[fIdx] = true
            val props = coder.props
            if (props == null || props.isEmpty()) {
              throw ArchiveErrorException(
                kind = ArchiveErrorKind.ARCHIVE_DAMAGED,
                message = "This 7z archive has damaged encryption metadata",
              )
            }
            val cycles = props[0].toInt() and 0x3F
            // 0x3F (63) skips SHA-256 stretching per 7z spec; 23..62 cause exponential CPU DoS.
            if (cycles > MAX_AES_CYCLES_POWER && cycles != 63) {
              throw ArchiveErrorException(
                kind = ArchiveErrorKind.ARCHIVE_KDF_LIMIT,
                message = "7z encryption iteration count (2^$cycles) exceeds safety limit",
                detail = cycles.toString(),
              )
            }
          } else if (!isSupportedCoderId(coder.id)) {
            val label = friendlyCodecName(coder.id)
            throw ArchiveErrorException(
              kind = ArchiveErrorKind.SEVEN_Z_UNSUPPORTED_CODEC,
              message = "This 7z archive uses $label compression, which isn't supported yet",
              detail = label,
            )
          }
          val coderMem = estimateCoderMemoryBytes(coder)
          folderMemBytes =
            if (Long.MAX_VALUE - folderMemBytes < coderMem) {
              Long.MAX_VALUE
            } else {
              folderMemBytes + coderMem
            }
          if (folderMemBytes > maxAllowedDict) {
            throw ArchiveErrorException(
              kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
              message =
                "7z folder dictionary requires ${(folderMemBytes + (1L shl 20) - 1L) ushr 20} MB (limit ${maxAllowedDict ushr 20} MB)",
              detail = "${maxAllowedDict ushr 20}",
            )
          }
        }
        if (folderMemBytes > maxDictBytes) maxDictBytes = folderMemBytes
      }
      return folderHasAes to maxDictBytes.coerceAtMost(maxAllowedDict)
    }

    private fun decodeEncodedHeaderFolder(
      file: File,
      streams: ParsedStreamsInfo,
      folder: ParsedFolder,
      password: String?,
      maxMemBytes: Long = ArchiveMemoryBudget.maxPerDecoderBytes(),
    ): ByteArray {
      if (streams.packSizes.isEmpty() || folder.packedIndices.size != 1) {
        throw IOException("Unsupported 7z encoded header layout")
      }
      val packSize = streams.packSizes[0]
      val finalUnpackSize = folder.finalUnpackSize()
      if (
        packSize < 0L ||
          packSize > MAX_HEADER_BYTES ||
          finalUnpackSize < 0L ||
          finalUnpackSize > MAX_HEADER_BYTES
      ) {
        throw IOException("7z encoded header exceeds safety limit")
      }
      val fileLen = file.length()
      val availableAfterSig = fileLen - SIGNATURE_HEADER_BYTES.toLong()
      if (
        streams.packPos < 0L ||
          availableAfterSig < 0L ||
          streams.packPos > availableAfterSig ||
          packSize > availableAfterSig - streams.packPos
      ) {
        throw IOException("Truncated 7z encoded header stream")
      }
      val fileOff = SIGNATURE_HEADER_BYTES.toLong() + streams.packPos
      val rawPacked = ByteArray(packSize.toInt())
      RandomAccessFile(file, "r").use { raf ->
        raf.seek(fileOff)
        raf.readFully(rawPacked)
      }

      // Build coder execution order by following bindPairs from packedIndices[0].
      val chainOrder = ArrayList<Int>(folder.coders.size)
      val visited = HashSet<Int>()
      var cur = folder.packedIndices[0]
      while (cur in folder.coders.indices && visited.add(cur)) {
        chainOrder += cur
        cur = folder.bindPairs.firstOrNull { it.second == cur }?.first ?: break
      }
      if (chainOrder.isEmpty()) throw IOException("Empty 7z encoded header coder chain")

      var cumulativeMemBytes = 0L
      for (coderIdx in chainOrder) {
        val coder = folder.coders[coderIdx]
        val outSize = folder.unpackSizes.getOrElse(coderIdx) { finalUnpackSize }
        if (outSize < 0L || outSize > MAX_HEADER_BYTES + 16L) {
          throw IOException("7z encoded header exceeds safety limit")
        }
        val coderMem = estimateCoderMemoryBytes(coder)
        cumulativeMemBytes =
          if (Long.MAX_VALUE - cumulativeMemBytes < coderMem) {
            Long.MAX_VALUE
          } else {
            cumulativeMemBytes + coderMem
          }
        if (cumulativeMemBytes > maxMemBytes) {
          throw ArchiveErrorException(
            kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
            message = "7z header dictionary exceeds memory safety limit",
            detail = "${maxMemBytes shr 20}",
          )
        }
      }

      ArchiveMemoryBudget.acquire(cumulativeMemBytes.coerceAtLeast(1L shl 20)).use {
        var stream: InputStream = ByteArrayInputStream(rawPacked)
        try {
          for (coderIdx in chainOrder) {
            val coder = folder.coders[coderIdx]
            val outSize = folder.unpackSizes.getOrElse(coderIdx) { finalUnpackSize }
            stream = wrapHeaderCoderStream(stream, coder, outSize, password, maxMemBytes)
          }
          val expected = finalUnpackSize.toInt()
          val out = ByteArray(expected)
          var off = 0
          while (off < expected) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
            val n = stream.read(out, off, expected - off)
            if (n < 0) throw EOFException("Truncated 7z decoded header")
            off += n
          }
          if (folder.hasCrc) {
            val actualCrc = CRC32().apply { update(out) }.value
            if (actualCrc != folder.crc) {
              throw IOException("Corrupted 7z decoded header (CRC mismatch)")
            }
          }
          return out
        } finally {
          runCatching { stream.close() }
        }
      }
    }

    private fun readBoundedHeaderBytes(input: InputStream, maxBytes: Long): ByteArray {
      val out = ByteArrayOutputStream()
      val buf = ByteArray(16 * 1024)
      var total = 0L
      while (true) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
        val n = input.read(buf)
        if (n < 0) break
        total += n
        if (total > maxBytes) {
          throw IOException("7z encoded header exceeds safety limit")
        }
        out.write(buf, 0, n)
      }
      return out.toByteArray()
    }

    private fun wrapHeaderCoderStream(
      input: InputStream,
      coder: ParsedCoder,
      unpackSize: Long,
      password: String?,
      maxMemBytes: Long,
    ): InputStream =
      when {
        coder.id.contentEquals(COPY_CODER_ID) -> input
        coder.id.contentEquals(AES_CODER_ID) -> {
          val pw = password ?: throw IOException("Password required for encrypted 7z header")
          val props = coder.props ?: throw IOException("Missing 7zAES header properties")
          val b0 = props[0].toInt() and 0xFF
          val cycles = b0 and 0x3F
          var saltSize = (b0 ushr 7) and 1
          var ivSize = (b0 ushr 6) and 1
          var off = 1
          if (props.size >= 2) {
            val b1 = props[1].toInt() and 0xFF
            saltSize += (b1 ushr 4) and 0x0F
            ivSize += b1 and 0x0F
            off = 2
          }
          if (off + saltSize + ivSize > props.size || ivSize > 16) {
            throw IOException("Corrupted 7zAES properties")
          }
          val salt = props.copyOfRange(off, off + saltSize)
          val iv = ByteArray(16)
          System.arraycopy(props, off + saltSize, iv, 0, ivSize)
          val key = deriveAes256Key(pw, salt, cycles)
          try {
            val cipher =
              Cipher.getInstance("AES/CBC/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
              }
            val encBytes = readBoundedHeaderBytes(input, MAX_HEADER_BYTES + 16L)
            if (encBytes.size % 16 != 0) throw IOException("Unaligned 7zAES stream")
            val dec = if (encBytes.isEmpty()) ByteArray(0) else cipher.doFinal(encBytes)
            val len = minOf(dec.size.toLong(), unpackSize.coerceAtLeast(0L)).toInt()
            ByteArrayInputStream(dec, 0, len)
          } finally {
            key.fill(0)
          }
        }
        coder.id.contentEquals(LZMA_CODER_ID) -> {
          val props = coder.props ?: throw IOException("Missing LZMA properties")
          if (props.size < 5) throw IOException("Truncated LZMA properties")
          val dict =
            ByteBuffer.wrap(props, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
          if (dict > maxMemBytes) {
            throw ArchiveErrorException(
              kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
              message = "7z header dictionary exceeds memory safety limit",
              detail = "${maxMemBytes shr 20}",
            )
          }
          LZMAInputStream(input, unpackSize, props[0], dict.toInt()).apply {
            enableRelaxedEndCondition()
          }
        }
        coder.id.contentEquals(LZMA2_CODER_ID) -> {
          val props = coder.props ?: throw IOException("Missing LZMA2 properties")
          if (props.isEmpty()) throw IOException("Empty LZMA2 properties")
          val dict = estimateLzma2DictBytes(props[0].toInt() and 0xFF)
          if (dict > maxMemBytes) {
            throw ArchiveErrorException(
              kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
              message = "7z header dictionary exceeds memory safety limit",
              detail = "${maxMemBytes shr 20}",
            )
          }
          LZMA2InputStream(input, dict.toInt().coerceAtLeast(LZMA2Options.DICT_SIZE_MIN))
        }
        coder.id.contentEquals(DEFLATE_CODER_ID) -> {
          val inf = Inflater(true)
          object : InflaterInputStream(input, inf) {
            override fun close() {
              try {
                super.close()
              } finally {
                inf.end()
              }
            }
          }
        }
        coder.id.contentEquals(BZIP2_CODER_ID) -> BZip2CompressorInputStream(input)
        else -> {
          val label = friendlyCodecName(coder.id)
          throw ArchiveErrorException(
            kind = ArchiveErrorKind.SEVEN_Z_UNSUPPORTED_CODEC,
            message = "This 7z archive uses $label compression, which isn't supported yet",
            detail = label,
          )
        }
      }

    private const val MAX_PARSED_FOLDERS = 65_536L

    private fun estimateLzma2DictBytes(prop: Int): Long {
      val bits = prop and 0x3F
      if (bits > 40) return 4L shl 20
      if (bits == 40) return 0xFFFFFFFFL
      return (2L or (bits.toLong() and 1L)) shl (bits / 2 + 11)
    }

    private fun isSupportedCoderId(id: ByteArray): Boolean = SUPPORTED_CODER_IDS.any {
      it.contentEquals(id)
    }

    internal fun friendlyCodecName(id: ByteArray): String =
      when {
        id.contentEquals(ARM64_CODER_ID) -> "ARM64"
        id.contentEquals(RISCV_CODER_ID) -> "RISC-V"
        id.contentEquals(PPMD_CODER_ID) -> "PPMd"
        id.contentEquals(ZSTD_CODER_ID) -> "Zstd"
        id.contentEquals(BCJ2_CODER_ID) -> "BCJ2"
        else -> id.joinToString("") { "%02X".format(it.toInt() and 0xFF) }.ifEmpty { "unknown" }
      }
  }

  internal fun deriveAes256Key(password: String, salt: ByteArray, numCyclesPower: Int): ByteArray {
    val pwUtf16Le = password.toByteArray(Charsets.UTF_16LE)
    try {
      val md = MessageDigest.getInstance("SHA-256")
      if (numCyclesPower == 63) {
        val key = ByteArray(32)
        System.arraycopy(salt, 0, key, 0, minOf(salt.size, 32))
        val rem = 32 - minOf(salt.size, 32)
        if (rem > 0) System.arraycopy(pwUtf16Le, 0, key, salt.size, minOf(pwUtf16Le.size, rem))
        return key
      }
      val rounds = 1L shl numCyclesPower
      val counter = ByteArray(8)
      for (r in 0L until rounds) {
        if ((r and 0xFFF) == 0L && Thread.currentThread().isInterrupted) {
          throw InterruptedIOException("Cancelled")
        }
        md.update(salt)
        md.update(pwUtf16Le)
        md.update(counter)
        for (k in 0 until 8) {
          val next = ((counter[k].toInt() and 0xFF) + 1) and 0xFF
          counter[k] = next.toByte()
          if (next != 0) break
        }
      }
      return md.digest()
    } finally {
      pwUtf16Le.fill(0)
    }
  }

  /**
   * Rejects 7z anti-items (differential deletion markers), Windows reparse points / junctions, and
   * UNIX symlinks / FIFOs / sockets / device nodes stored in the high 16 bits of
   * `windowsAttributes`.
   */
  fun isSafeEntry(entry: SevenZArchiveEntry): Boolean {
    if (entry.isAntiItem) return false
    if (entry.hasWindowsAttributes) {
      val attrs = entry.windowsAttributes
      if ((attrs and FILE_ATTRIBUTE_REPARSE_POINT) != 0) return false
      val unixType = (attrs ushr 16) and 0xF000
      if (unixType != 0 && unixType != 0x8000 && unixType != 0x4000) return false
    }
    return true
  }

  /**
   * True if [entry] is a symlink/junction/special node that should be reported as skipped (not an
   * anti-item).
   */
  fun isSkippedLinkEntry(entry: SevenZArchiveEntry): Boolean {
    if (entry.isAntiItem) return false
    if (!entry.hasWindowsAttributes) return false
    val attrs = entry.windowsAttributes
    if ((attrs and FILE_ATTRIBUTE_REPARSE_POINT) != 0) return true
    val unixType = (attrs ushr 16) and 0xF000
    return unixType == 0xA000 // S_IFLNK
  }

  /** True if [entry]'s coder chain includes `7zAES` (`AES256SHA256`). */
  fun isEntryEncrypted(entry: SevenZArchiveEntry): Boolean =
    entry.contentMethods?.any { it.method == SevenZMethod.AES256SHA256 } == true

  /**
   * Pre-validates the 32-byte 7z `SignatureHeader` (magic, version, start-header CRC-32, bounded
   * `NextHeader` offset/size) and scans raw `NextHeader` for hostile `7zAES` `numCyclesPower`
   * values before `SevenZFile` can invoke `AES256SHA256Decoder` on an encrypted header.
   */
  fun validateUntrustedHeader(file: File) {
    readValidatedNextHeader(file)
  }

  private fun readValidatedNextHeader(file: File): ByteArray {
    val len = file.length()
    if (len < SIGNATURE_HEADER_BYTES) {
      throw IOException("7z archive is truncated")
    }
    RandomAccessFile(file, "r").use { raf ->
      val sig = ByteArray(SIGNATURE_HEADER_BYTES)
      raf.readFully(sig)
      for (i in SEVEN_Z_MAGIC.indices) {
        if (sig[i] != SEVEN_Z_MAGIC[i]) {
          throw IOException("Not a valid 7z archive")
        }
      }
      val majorVersion = sig[6].toInt() and 0xFF
      if (majorVersion != 0) {
        throw IOException("Unsupported 7z format major version ($majorVersion)")
      }
      val buf = ByteBuffer.wrap(sig).order(ByteOrder.LITTLE_ENDIAN)
      val expectedStartCrc = buf.getInt(8).toLong() and 0xFFFFFFFFL
      val crc = CRC32().apply { update(sig, 12, 20) }
      if (crc.value != expectedStartCrc) {
        throw IOException("Corrupted 7z signature header (CRC mismatch)")
      }
      val nextHeaderOffset = buf.getLong(12)
      val nextHeaderSize = buf.getLong(20)
      val expectedNextCrc = buf.getInt(28).toLong() and 0xFFFFFFFFL
      if (nextHeaderOffset < 0L || nextHeaderSize < 0L) {
        throw IOException("Corrupted 7z header bounds")
      }
      if (nextHeaderSize > MAX_HEADER_BYTES) {
        throw IOException("7z metadata header exceeds ${MAX_HEADER_BYTES shr 20} MB safety limit")
      }
      val remaining = len - SIGNATURE_HEADER_BYTES
      if (nextHeaderOffset > remaining || nextHeaderSize > remaining - nextHeaderOffset) {
        throw IOException("Truncated 7z archive (missing metadata header)")
      }
      if (nextHeaderSize == 0L) return ByteArray(0)
      val nextHeader = ByteArray(nextHeaderSize.toInt())
      raf.seek(SIGNATURE_HEADER_BYTES + nextHeaderOffset)
      raf.readFully(nextHeader)
      val nextCrc = CRC32().apply { update(nextHeader) }
      if (nextCrc.value != expectedNextCrc) {
        throw IOException("Corrupted 7z metadata header (CRC mismatch)")
      }
      return nextHeader
    }
  }

  /**
   * Returns true when opening [file] without a password fails specifically because the header is
   * encrypted.
   */
  fun isHeaderEncrypted(file: File): Boolean = probeEncryption(file).headerEncrypted

  /**
   * Inspects [file] without deriving any password keys or allocating file decoder dictionaries,
   * caching the result per `(path, length, mtime)`.
   */
  fun probeEncryption(file: File): EncryptionProbe {
    val key = ProbeCacheKey(file.path, file.length(), file.lastModified())
    synchronized(probeCache) {
      probeCache[key]?.let {
        return it
      }
    }
    val inspected =
      try {
        val nextHeader = readValidatedNextHeader(file)
        if (nextHeader.isEmpty()) return EncryptionProbe(false, emptySet())
        SevenZHeaderInspector.inspect(file, file.path, password = null, nextHeader = nextHeader)
      } catch (e: OutOfMemoryError) {
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
          message = "Not enough memory to open this archive",
          cause = e,
        )
      }
    val res =
      EncryptionProbe(
        headerEncrypted = inspected.headerEncrypted,
        encryptedOrdinals = inspected.encryptedOrdinals,
        maxEstimatedFolderDictBytes = inspected.maxEstimatedDictBytes,
      )
    synchronized(probeCache) { probeCache[key] = res }
    return res
  }

  /**
   * Opens [file] as an [OpenedSevenZ] carrying the post-decrypt folder dictionary estimate and
   * entry-to-folder mapping (for `-mhe=on` global memory leasing and solid random-access bounds).
   */
  fun openSevenZWithEstimate(
    file: File,
    archivePath: String,
    password: String?,
    maxMemoryLimitKb: Int = ArchiveMemoryBudget.maxPerDecoderKb(),
  ): OpenedSevenZ {
    val maxMemBytes = maxMemoryLimitKb.toLong() shl 10
    val inspected =
      try {
        val nextHeader = readValidatedNextHeader(file)
        SevenZHeaderInspector.inspect(
          file = file,
          archivePath = archivePath,
          password = password,
          nextHeader = nextHeader,
          maxMemBytes = maxMemBytes,
        )
      } catch (e: OutOfMemoryError) {
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
          message = "Not enough memory to open this archive",
          cause = e,
        )
      }
    val sz =
      try {
        openRawSevenZ(file, password, maxMemoryLimitKb)
      } catch (e: PasswordRequiredException) {
        throw ZipPasswordRequiredException(
            archivePath = archivePath,
            wrongPassword = password != null,
          )
          .also { it.initCause(e) }
      } catch (e: MemoryLimitException) {
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
          message =
            "7z dictionary requires ${e.memoryNeeded / 1024} MB (limit ${maxMemoryLimitKb / 1024} MB)",
          detail = "${maxMemoryLimitKb / 1024}",
          cause = e,
        )
      } catch (e: OutOfMemoryError) {
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
          message = "Not enough memory to open this archive",
          cause = e,
        )
      } catch (e: Throwable) {
        if (password != null && runCatching { isHeaderEncrypted(file) }.getOrDefault(false)) {
          throw ZipPasswordRequiredException(
              archivePath = archivePath,
              wrongPassword = true,
            )
            .also { it.initCause(e) }
        }
        throw translateOpenError(e)
      }
    return OpenedSevenZ(
      file = sz,
      maxEstimatedDictBytes = inspected.maxEstimatedDictBytes,
      folderByOrdinal = inspected.folderByOrdinal,
    )
  }

  /**
   * Opens [file] as a [SevenZFile] with bounded memory limits after structurally validating all
   * folder coders (enforcing KDF cycle caps even inside compressed/encrypted headers and checking
   * codec support without reflection).
   */
  fun openSevenZ(
    file: File,
    archivePath: String,
    password: String?,
    maxMemoryLimitKb: Int = ArchiveMemoryBudget.maxPerDecoderKb(),
  ): SevenZFile = openSevenZWithEstimate(file, archivePath, password, maxMemoryLimitKb).file

  private fun translateOpenError(e: Throwable): IOException {
    if (e is ArchiveErrorException) return e
    val msg = e.message.orEmpty()
    if (msg.contains("Multi input/output stream coders", ignoreCase = true)) {
      return ArchiveErrorException(
        kind = ArchiveErrorKind.SEVEN_Z_UNSUPPORTED_CODEC,
        message = "This 7z archive uses BCJ2 compression, which isn't supported yet",
        detail = "BCJ2",
        cause = e,
      )
    }
    if (msg.contains("Unsupported compression method", ignoreCase = true)) {
      val label =
        when {
          msg.contains("[10]") -> "ARM64"
          msg.contains("[11]") -> "RISC-V"
          msg.contains("[3, 4, 1]") -> "PPMd"
          msg.contains("[4, -9, 17, 1]") -> "Zstd"
          else -> "unknown"
        }
      return ArchiveErrorException(
        kind = ArchiveErrorKind.SEVEN_Z_UNSUPPORTED_CODEC,
        message = "This 7z archive uses $label compression, which isn't supported yet",
        detail = label,
        cause = e,
      )
    }
    return if (e is IOException) e else IOException("Can't read 7z archive: ${e.message}", e)
  }

  private fun openRawSevenZ(
    file: File,
    password: String?,
    maxMemoryLimitKb: Int = ArchiveMemoryBudget.maxPerDecoderKb(),
  ): SevenZFile {
    val builder =
      SevenZFile.builder()
        .setFile(file)
        .setMaxMemoryLimitKb(maxMemoryLimitKb)
        .setTryToRecoverBrokenArchives(false)
    val pwChars = password?.toCharArray()
    return try {
      if (pwChars != null) builder.setPassword(pwChars)
      builder.get()
    } finally {
      pwChars?.fill('\u0000')
    }
  }

  /** Returns true if [file] has either an encrypted header or at least one encrypted file entry. */
  fun isArchiveEncrypted(file: File, archivePath: String = file.path): Boolean {
    val probe = probeEncryption(file)
    if (probe.headerEncrypted) return true
    if (probe.encryptedOrdinals.isEmpty()) return false
    return openSevenZ(file, archivePath, password = null).use { sz ->
      var ordinal = 0
      for (e in sz.entries) {
        val cur = ordinal++
        if (cur >= ZipFileSystem.MAX_ENTRIES) break
        if (!isSafeEntry(e) || e.isDirectory) continue
        if (cur in probe.encryptedOrdinals) return@use true
      }
      false
    }
  }

  /**
   * Returns the normalized inner path of the first encrypted entry in [file] matching [accept], or
   * `null` if the header itself is encrypted (archive-level password) or no encrypted entries
   * match.
   */
  fun firstEncryptedInnerPath(
    file: File,
    password: String? = null,
    accept: (String) -> Boolean = { true },
  ): String? {
    return try {
      val probe = probeEncryption(file)
      if (probe.headerEncrypted && password == null) return null
      if (!probe.isAnyEncrypted) return null
      openSevenZ(file, file.path, password = password).use { sz ->
        var ordinal = 0
        for (e in sz.entries) {
          val cur = ordinal++
          if (cur >= ZipFileSystem.MAX_ENTRIES) break
          if (!isSafeEntry(e) || e.isDirectory) continue
          if (!probe.headerEncrypted && cur !in probe.encryptedOrdinals) continue
          val rawName = e.name ?: continue
          val safe = FileInfo.safeZipEntryPath(rawName) ?: continue
          if (accept(safe)) return@use safe
        }
        null
      }
    } catch (_: ZipPasswordRequiredException) {
      null
    }
  }

  /**
   * Verifies [password] against a header-encrypted or data-encrypted `.7z` archive before caching
   * the password in session memory or starting extraction.
   */
  fun verifyPassword(
    file: File,
    archivePath: String,
    password: String,
    targetInnerPath: String? = null,
  ) {
    val probe = probeEncryption(file)
    openSevenZWithEstimate(file, archivePath, password = password).use { opened ->
      val sz = opened.file
      // For header-encrypted (-mhe=on) archives, openSevenZ already decrypted the header AND
      // validated its CRC-32; the password is now positively verified, so any downstream data
      // corruption must be reported as a damaged archive instead of "Incorrect password".
      val headerAuthenticated = probe.headerEncrypted
      val targetPrefix = targetInnerPath?.let { "$it/" }
      var chosen: SevenZArchiveEntry? = null
      var ordinal = 0
      for (e in sz.entries) {
        val cur = ordinal++
        if (cur >= ZipFileSystem.MAX_ENTRIES) break
        if (!isSafeEntry(e) || e.isDirectory || !e.hasStream()) continue
        val enc = headerAuthenticated || cur in probe.encryptedOrdinals
        if (!enc) continue
        val safe = e.name?.let { FileInfo.safeZipEntryPath(it) }
        if (targetInnerPath != null) {
          if (safe == targetInnerPath) {
            chosen = e
            break
          }
          if (targetPrefix != null && safe != null && safe.startsWith(targetPrefix)) {
            if (chosen == null || (e.size in 1..MAX_VERIFY_DECRYPT_BYTES && e.size < chosen.size)) {
              chosen = e
            }
          }
          continue
        }
        if (
          chosen == null ||
            (e.size in 0..MAX_VERIFY_DECRYPT_BYTES && (chosen.size < 0 || e.size < chosen.size))
        ) {
          chosen = e
        }
      }
      val entry = chosen ?: return
      drainEntryForVerification(
        sz = sz,
        entry = entry,
        archivePath = archivePath,
        targetInnerPath = targetInnerPath,
        passwordAlreadyVerified = headerAuthenticated,
        estimatedDictBytes = opened.maxEstimatedDictBytes,
      )
    }
  }

  private fun drainEntryForVerification(
    sz: SevenZFile,
    entry: SevenZArchiveEntry,
    archivePath: String,
    targetInnerPath: String?,
    passwordAlreadyVerified: Boolean,
    estimatedDictBytes: Long,
  ) {
    val buf = ByteArray(16 * 1024)
    val lease = ArchiveMemoryBudget.acquire(estimatedDictBytes)
    try {
      val inp = sz.getInputStream(entry)
      inp.use { stream ->
        var totalRead = 0L
        val maxToRead =
          if (entry.size in 0..MAX_VERIFY_DECRYPT_BYTES) {
            Long.MAX_VALUE // Read to EOF so SevenZFile's ChecksumInputStream validates CRC-32!
          } else {
            MAX_VERIFY_DECRYPT_BYTES
          }
        while (totalRead < maxToRead) {
          if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Cancelled")
          val toRead = minOf(buf.size.toLong(), maxToRead - totalRead).toInt()
          val n = stream.read(buf, 0, toRead)
          if (n < 0) break
          totalRead += n
        }
      }
    } catch (e: PasswordRequiredException) {
      throw ZipPasswordRequiredException(
          archivePath,
          wrongPassword = true,
          targetInnerPath = targetInnerPath,
        )
        .also {
          it.initCause(e)
        }
    } catch (e: OutOfMemoryError) {
      throw ArchiveErrorException(
        kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
        message = "Not enough memory to open this archive",
        cause = e,
      )
    } catch (e: Throwable) {
      if (passwordAlreadyVerified) {
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_DAMAGED,
          message = "This 7z archive appears to be damaged",
          cause = e,
        )
      }
      if (isLikelyWrongPasswordError(e)) {
        throw ZipPasswordRequiredException(
            archivePath = archivePath,
            wrongPassword = true,
            targetInnerPath = targetInnerPath,
          )
          .also { it.initCause(e) }
      }
      throw translateOpenError(e)
    } finally {
      buf.fill(0)
      lease.close()
    }
  }

  internal fun isLikelyWrongPasswordError(t: Throwable): Boolean {
    var cur: Throwable? = t
    while (cur != null) {
      if (
        cur is PasswordRequiredException ||
          cur is CorruptedInputException ||
          cur is XZFormatException ||
          cur is EOFException
      ) {
        return true
      }
      if (cur is XZIOException) return true
      val msg = cur.message.orEmpty()
      if (
        msg.contains("CRC error", ignoreCase = true) ||
          msg.contains("Checksum verification failed", ignoreCase = true) ||
          msg.contains("premature end of stream", ignoreCase = true) ||
          msg.contains("Corrupted", ignoreCase = true) ||
          msg.contains("bad padding", ignoreCase = true) ||
          msg.contains("oversubscribed", ignoreCase = true) ||
          msg.contains("invalid", ignoreCase = true)
      ) {
        return true
      }
      cur = cur.cause
    }
    return false
  }

  /**
   * Opens a decrypted, decompressed stream for [entry] inside an open [SevenZFile]. When
   * [passwordVerified] is `true` (header CRC matched or a prior entry succeeded with this
   * password), data/CRC failures surface as [ArchiveErrorKind.ARCHIVE_DAMAGED] instead of evicting
   * the valid password.
   */
  fun openEntryInputStream(
    sz: SevenZFile,
    entry: SevenZArchiveEntry,
    archivePath: String,
    passwordSupplied: Boolean,
    targetInnerPath: String?,
    passwordVerified: Boolean = false,
    estimatedDictBytes: Long = 4L shl 20,
  ): InputStream {
    val lease = ArchiveMemoryBudget.acquire(estimatedDictBytes)
    val raw =
      try {
        sz.getInputStream(entry)
      } catch (e: PasswordRequiredException) {
        lease.close()
        throw ZipPasswordRequiredException(
            archivePath = archivePath,
            wrongPassword = passwordSupplied,
            targetInnerPath = targetInnerPath,
          )
          .also { it.initCause(e) }
      } catch (e: MemoryLimitException) {
        lease.close()
        val capMb = ArchiveMemoryBudget.maxPerDecoderKb() / 1024
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
          message = "7z dictionary exceeds $capMb MB memory safety limit",
          detail = capMb.toString(),
          cause = e,
        )
      } catch (e: OutOfMemoryError) {
        lease.close()
        throw ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
          message = "Not enough memory to open this archive",
          cause = e,
        )
      } catch (e: Throwable) {
        lease.close()
        if (passwordVerified) {
          throw ArchiveErrorException(
            kind = ArchiveErrorKind.ARCHIVE_DAMAGED,
            message = "This 7z archive appears to be damaged",
            cause = e,
          )
        }
        val encNow = isEntryEncrypted(entry)
        if ((encNow || passwordSupplied) && isLikelyWrongPasswordError(e)) {
          throw ZipPasswordRequiredException(
              archivePath = archivePath,
              wrongPassword = passwordSupplied,
              targetInnerPath = targetInnerPath,
            )
            .also { it.initCause(e) }
        }
        throw translateOpenError(e)
      }
    // `sz.getInputStream(entry)` builds the folder decoder chain and populates
    // `entry.contentMethods`.
    val encrypted = isEntryEncrypted(entry)
    if (encrypted && !passwordSupplied) {
      runCatching { raw.close() }
      lease.close()
      throw ZipPasswordRequiredException(
        archivePath,
        wrongPassword = false,
        targetInnerPath = targetInnerPath,
      )
    }
    return object : FilterInputStream(raw) {
      override fun read(): Int =
        try {
          super.read()
        } catch (t: Throwable) {
          throw translateStreamError(
            t,
            encrypted,
            passwordSupplied,
            passwordVerified,
            archivePath,
            targetInnerPath,
          )
        }

      override fun read(b: ByteArray, off: Int, len: Int): Int =
        try {
          super.read(b, off, len)
        } catch (t: Throwable) {
          throw translateStreamError(
            t,
            encrypted,
            passwordSupplied,
            passwordVerified,
            archivePath,
            targetInnerPath,
          )
        }

      override fun close() {
        try {
          super.close()
        } finally {
          lease.close()
        }
      }
    }
  }

  private fun translateStreamError(
    t: Throwable,
    encrypted: Boolean,
    passwordSupplied: Boolean,
    passwordVerified: Boolean,
    archivePath: String,
    targetInnerPath: String?,
  ): IOException {
    if (t is ZipPasswordRequiredException) return t
    if (t is ArchiveErrorException) return t
    if (t is OutOfMemoryError) {
      return ArchiveErrorException(
        kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
        message = "Not enough memory to open this archive",
        cause = t,
      )
    }
    if (t is PasswordRequiredException) {
      return ZipPasswordRequiredException(
          archivePath = archivePath,
          wrongPassword = passwordSupplied,
          targetInnerPath = targetInnerPath,
        )
        .also { it.initCause(t) }
    }
    if (t is MemoryLimitException) {
      val capMb = ArchiveMemoryBudget.maxPerDecoderKb() / 1024
      return ArchiveErrorException(
        kind = ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT,
        message = "7z dictionary exceeds $capMb MB memory safety limit",
        detail = capMb.toString(),
        cause = t,
      )
    }
    if (encrypted && passwordSupplied) {
      if (passwordVerified) {
        return ArchiveErrorException(
          kind = ArchiveErrorKind.ARCHIVE_DAMAGED,
          message = "This 7z archive appears to be damaged",
          cause = t,
        )
      }
      if (isLikelyWrongPasswordError(t)) {
        return ZipPasswordRequiredException(
            archivePath = archivePath,
            wrongPassword = true,
            targetInnerPath = targetInnerPath,
          )
          .also { it.initCause(t) }
      }
    }
    return translateOpenError(t)
  }

  /** Quick Look summary of a local `.7z` archive. */
  fun summary(f: File, password: String? = null, maxListed: Int = 3000): ZipSummary {
    val probe = probeEncryption(f)
    if (probe.headerEncrypted && password == null) {
      return ZipSummary(emptyList(), 0, 0L, encrypted = true)
    }
    return try {
      openSevenZ(f, f.path, password = password).use { sz ->
        val listed = ArrayList<Triple<String, Long, Boolean>>()
        var ordinal = 0
        var safeCount = 0
        var bytes = 0L
        var encrypted = probe.headerEncrypted
        for (e in sz.entries) {
          val cur = ordinal++
          if (cur >= ZipFileSystem.MAX_ENTRIES) {
            throw IOException("This archive has too many entries to browse ($ordinal)")
          }
          if (!isSafeEntry(e)) continue
          val name = e.name ?: continue
          if (FileInfo.safeZipEntryPath(name) == null) continue
          safeCount++
          if (!e.isDirectory && cur in probe.encryptedOrdinals) encrypted = true
          val s = e.size.coerceAtLeast(0L)
          bytes = if (Long.MAX_VALUE - bytes < s) Long.MAX_VALUE else bytes + s
          if (listed.size < maxListed) listed += Triple(name, s, e.isDirectory)
        }
        ZipSummary(listed, safeCount, bytes, encrypted = encrypted)
      }
    } catch (e: ZipPasswordRequiredException) {
      if (password == null) {
        ZipSummary(emptyList(), 0, 0L, encrypted = true)
      } else {
        throw e
      }
    }
  }

  /**
   * Maps Wayfinder's [ZipCompressionLevel] to a heap-safe `.7z` LZMA2 configuration bounded to
   * `maxHeapBytes` so even devices with 192 MiB standard Android heaps never OOM during creation:
   * - `Fast`: 1 MiB HC4 (~8 MiB encoder RAM)
   * - `Normal`: 2 MiB BT4 (~25 MiB RAM; 1 MiB / ~14 MiB on `< 256 MiB` heaps)
   * - `Maximum`: 4 MiB BT4 (~48 MiB RAM; 2 MiB / ~25 MiB on `< 256 MiB` heaps)
   */
  fun methodConfigurationsFor(
    level: ZipCompressionLevel,
    maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
  ): List<SevenZMethodConfiguration> {
    val smallHeap = maxHeapBytes < (256L shl 20)
    return when (level) {
      ZipCompressionLevel.None -> listOf(SevenZMethodConfiguration(SevenZMethod.COPY))
      ZipCompressionLevel.Fast ->
        listOf(SevenZMethodConfiguration(SevenZMethod.LZMA2, LZMA2Options(1)))
      ZipCompressionLevel.Normal -> {
        val opts =
          LZMA2Options(4).apply {
            dictSize = if (smallHeap) (1 shl 20) else (2 shl 20)
            niceLen = 32
          }
        listOf(SevenZMethodConfiguration(SevenZMethod.LZMA2, opts))
      }
      ZipCompressionLevel.Maximum -> {
        val opts =
          LZMA2Options(6).apply {
            dictSize = if (smallHeap) (2 shl 20) else (4 shl 20)
            niceLen = 64
          }
        listOf(SevenZMethodConfiguration(SevenZMethod.LZMA2, opts))
      }
    }
  }

  /**
   * Opens a writable [SevenZOutputFile] over [file] with [level] and optional AES-256 [password].
   */
  fun openOutput(
    file: File,
    level: ZipCompressionLevel,
    password: String?,
  ): SevenZOutputFile {
    val channel: SeekableByteChannel =
      Files.newByteChannel(
        file.toPath(),
        EnumSet.of(
          StandardOpenOption.CREATE,
          StandardOpenOption.WRITE,
          StandardOpenOption.TRUNCATE_EXISTING,
        ),
      )
    val pwChars = password?.takeIf { it.isNotEmpty() }?.toCharArray()
    var ok = false
    try {
      val out =
        if (pwChars != null) {
          SevenZOutputFile(channel, pwChars)
        } else {
          SevenZOutputFile(channel)
        }
      out.setContentMethods(methodConfigurationsFor(level))
      ok = true
      return out
    } catch (e: OutOfMemoryError) {
      throw ArchiveErrorException(
        kind = ArchiveErrorKind.ARCHIVE_OUT_OF_MEMORY,
        message = "Not enough memory to create this 7z archive",
        cause = e,
      )
    } finally {
      pwChars?.fill('\u0000')
      if (!ok) runCatching { channel.close() }
    }
  }

  /** Adds a directory record to [out]. */
  fun putDirectory(out: SevenZOutputFile, name: String, modifiedMs: Long) {
    val entry =
      SevenZArchiveEntry().apply {
        this.name = name.trimEnd('/')
        isDirectory = true
        setHasStream(false)
        if (modifiedMs > 0L) lastModifiedDate = Date(modifiedMs)
      }
    out.putArchiveEntry(entry)
    out.closeArchiveEntry()
  }

  /** Streams a regular file entry into [out]. */
  suspend fun putFile(
    out: SevenZOutputFile,
    name: String,
    modifiedMs: Long,
    openInput: () -> InputStream,
    checkCancel: suspend () -> Unit = {},
    onBytesRead: (Int) -> Unit = {},
  ) {
    val entry =
      SevenZArchiveEntry().apply {
        this.name = name
        isDirectory = false
        if (modifiedMs > 0L) lastModifiedDate = Date(modifiedMs)
      }
    out.putArchiveEntry(entry)
    val buf = ByteArray(128 * 1024)
    openInput().use { inp ->
      while (true) {
        checkCancel()
        val n = inp.read(buf)
        if (n < 0) break
        if (n > 0) {
          out.write(buf, 0, n)
          onBytesRead(n)
        }
      }
    }
    out.closeArchiveEntry()
  }

  /**
   * Upgrades a finished `.7z` archive's trailing plain `Header` (`0x01`) into a 7-Zip `-mhe=on`
   * `EncodedHeader` (`0x17`) encrypted with `7zAES` (`AES-256-CBC` + 16-byte random salt + 16-byte
   * random IV + `2^19` SHA-256 key-stretching iterations + CRC-32 verification), concealing all
   * filenames, sizes, timestamps, and directory structure until unlocked.
   */
  fun encryptArchiveHeader(file: File, password: String) {
    if (password.isEmpty()) return
    val rng = SecureRandom()
    val salt = ByteArray(16).also { rng.nextBytes(it) }
    val iv = ByteArray(16).also { rng.nextBytes(it) }
    var aesKey: ByteArray? = null
    var paddedHeader: ByteArray? = null
    try {
      val key = deriveAes256Key(password, salt, DEFAULT_AES_CYCLES_POWER).also { aesKey = it }

      RandomAccessFile(file, "rw").use { raf ->
        if (raf.length() < SIGNATURE_HEADER_BYTES) {
          throw IOException("Truncated 7z output before header encryption")
        }
        val sig = ByteArray(SIGNATURE_HEADER_BYTES)
        raf.seek(0L)
        raf.readFully(sig)
        val sigBuf = ByteBuffer.wrap(sig).order(ByteOrder.LITTLE_ENDIAN)
        val plainHeaderOffset = sigBuf.getLong(12)
        val plainHeaderSize = sigBuf.getLong(20)
        val plainHeaderCrc = sigBuf.getInt(28)
        if (plainHeaderOffset < 0L || plainHeaderSize <= 0L || plainHeaderSize > MAX_HEADER_BYTES) {
          throw IOException("Invalid 7z plain header bounds during encryption")
        }
        val plainHeader = ByteArray(plainHeaderSize.toInt())
        raf.seek(SIGNATURE_HEADER_BYTES + plainHeaderOffset)
        raf.readFully(plainHeader)
        if ((plainHeader[0].toInt() and 0xFF) != NID_HEADER) {
          throw IOException("Unexpected 7z header layout (cannot encrypt filenames)")
        }

        val paddedLen = maxOf(16, ((plainHeader.size + 15) / 16) * 16)
        val padded = plainHeader.copyOf(paddedLen).also { paddedHeader = it }
        plainHeader.fill(0)

        val cipher =
          Cipher.getInstance("AES/CBC/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
          }
        val encryptedHeaderStream = cipher.doFinal(padded)

        val props = ByteArray(34)
        props[0] = (0xC0 or (DEFAULT_AES_CYCLES_POWER and 0x3F)).toByte()
        props[1] = 0xFF.toByte() // (saltLen - 1 = 15) << 4 | (ivLen - 1 = 15)
        System.arraycopy(salt, 0, props, 2, 16)
        System.arraycopy(iv, 0, props, 18, 16)

        val encodedHeader =
          ByteArrayOutputStream(96)
            .apply {
              write(NID_ENCODED_HEADER)
              write(NID_PACK_INFO)
              writeSevenZUint64(this, plainHeaderOffset)
              writeSevenZUint64(this, 1L) // 1 packed stream
              write(NID_SIZE)
              writeSevenZUint64(this, encryptedHeaderStream.size.toLong())
              write(NID_END)

              write(NID_UNPACK_INFO)
              write(NID_FOLDER)
              writeSevenZUint64(this, 1L) // 1 folder
              write(0x00) // external = 0
              writeSevenZUint64(this, 1L) // 1 coder (7zAES)
              write(0x24) // idSize = 4, hasAttributes = true
              write(AES_CODER_ID)
              writeSevenZUint64(this, props.size.toLong())
              write(props)
              write(NID_CODERS_UNPACK_SIZE)
              writeSevenZUint64(this, plainHeaderSize)
              write(NID_CRC)
              write(0x01) // allAreDefined = true
              write(
                ByteBuffer.allocate(4)
                  .order(ByteOrder.LITTLE_ENDIAN)
                  .putInt(plainHeaderCrc)
                  .array(),
              )
              write(NID_END)
              write(NID_END)
            }
            .toByteArray()

        raf.seek(SIGNATURE_HEADER_BYTES + plainHeaderOffset)
        raf.write(encryptedHeaderStream)
        raf.write(encodedHeader)
        raf.setLength(raf.filePointer)

        val newNextHeaderOffset = plainHeaderOffset + encryptedHeaderStream.size.toLong()
        val newNextHeaderSize = encodedHeader.size.toLong()
        val newNextHeaderCrc = CRC32().apply { update(encodedHeader) }.value.toInt()
        val startBody =
          ByteBuffer.allocate(20)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putLong(newNextHeaderOffset)
            .putLong(newNextHeaderSize)
            .putInt(newNextHeaderCrc)
            .array()
        val newStartCrc = CRC32().apply { update(startBody) }.value.toInt()
        val startPatch =
          ByteBuffer.allocate(24)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(newStartCrc)
            .put(startBody)
            .array()
        raf.seek(8L)
        raf.write(startPatch)
      }
    } finally {
      aesKey?.fill(0)
      paddedHeader?.fill(0)
    }
  }

  internal fun writeSevenZUint64(out: ByteArrayOutputStream, value: Long) {
    var firstByte = 0
    var mask = 0x80
    var count = 0
    while (count < 8) {
      if (value >= 0L && value < (1L shl (7 * (count + 1)))) {
        firstByte = firstByte or ((value ushr (8 * count)).toInt() and 0xFF)
        break
      }
      firstByte = firstByte or mask
      mask = mask ushr 1
      count++
    }
    out.write(firstByte)
    var v = value
    while (count > 0) {
      out.write((v and 0xFFL).toInt())
      v = v ushr 8
      count--
    }
  }
}
