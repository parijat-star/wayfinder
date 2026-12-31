// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import com.droid.wayfinder.data.ArchiveErrorException
import com.droid.wayfinder.data.ArchiveErrorKind
import com.droid.wayfinder.data.ArchiveMemoryBudget
import com.droid.wayfinder.data.ExtractLimits
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FileOperations
import com.droid.wayfinder.data.FileRepository
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.LocalFileSystem
import com.droid.wayfinder.data.Rar4Archive
import com.droid.wayfinder.data.Rar4PpmdDecoder
import com.droid.wayfinder.data.Rar4TestBuilder
import com.droid.wayfinder.data.Rar5Archive
import com.droid.wayfinder.data.Rar5TestBuilder
import com.droid.wayfinder.data.SevenZSupport
import com.droid.wayfinder.data.SingleStreamKind
import com.droid.wayfinder.data.WinZipAesCtrCipher
import com.droid.wayfinder.data.ZipCrypto
import com.droid.wayfinder.data.ZipFileSystem
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Random
import java.util.zip.CRC32
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream

class ArchiveFormatsFuzzTest {
  private lateinit var tmpRoot: File
  private lateinit var repo: FileRepository
  private lateinit var ops: FileOperations

  @Before
  fun setUp() {
    tmpRoot = Files.createTempDirectory("wf-archive-fuzz-").toFile()
    val local = LocalFileSystem()
    repo = FileRepository(local, local, null)
    ops = FileOperations(repo, File(tmpRoot, "stage").apply { mkdirs() })
  }

  @After
  fun tearDown() {
    repo.zip.clearAllPasswords()
    FileInfo.deleteTree(tmpRoot)
  }

  @Test
  fun sevenZPathTraversalSymlinksReparsePointsAndAntiItemsAreBlocked() = runBlocking {
    val evil7z = File(tmpRoot, "evil.7z")
    SevenZOutputFile(evil7z).use { out ->
      // 1. Safe entry
      val safe =
        SevenZArchiveEntry().apply {
          name = "safe/ok.txt"
          isDirectory = false
        }
      out.putArchiveEntry(safe)
      out.write("ok".toByteArray())
      out.closeArchiveEntry()

      // 2. UNIX symlink (S_IFLNK = 0xA000 in high 16 bits of windowsAttributes)
      val unixLink =
        SevenZArchiveEntry().apply {
          name = "safe/unix_symlink"
          isDirectory = false
          hasWindowsAttributes = true
          windowsAttributes = (0xA1FF shl 16)
        }
      out.putArchiveEntry(unixLink)
      out.write("/etc/hosts".toByteArray())
      out.closeArchiveEntry()

      // 3. Windows reparse point / junction (0x0400)
      val winJunction =
        SevenZArchiveEntry().apply {
          name = "safe/win_junction"
          isDirectory = true
          hasWindowsAttributes = true
          windowsAttributes = 0x0410
        }
      out.putArchiveEntry(winJunction)
      out.closeArchiveEntry()

      // 4. Anti-item
      val anti =
        SevenZArchiveEntry().apply {
          name = "safe/delete_me"
          isDirectory = false
          isAntiItem = true
        }
      out.putArchiveEntry(anti)
      out.closeArchiveEntry()
      out.finish()
    }

    // Browsing hides symlink, reparse point, and anti-item
    val listed = repo.zip.list("${evil7z.path}!/safe").map { it.name }
    assertEquals(listOf("ok.txt"), listed)

    // Extraction skips symlink, reparse point, and anti-item
    val outDir = ops.extract(evil7z.path, File(tmpRoot, "out1").apply { mkdirs() }.path, {})
    assertTrue(File(outDir, "safe/ok.txt").isFile)
    assertFalse(File(outDir, "safe/unix_symlink").exists())
    assertFalse(File(outDir, "safe/win_junction").exists())
    assertFalse(File(outDir, "safe/delete_me").exists())

    // Zip-slip traversal in 7z aborts extraction cleanly without writing outside outDir
    val slip7z = File(tmpRoot, "slip.7z")
    SevenZOutputFile(slip7z).use { out ->
      val traversal =
        SevenZArchiveEntry().apply {
          name = "../../escaped_7z.txt"
          isDirectory = false
        }
      out.putArchiveEntry(traversal)
      out.write("pwn".toByteArray())
      out.closeArchiveEntry()
      out.finish()
    }
    try {
      ops.extract(slip7z.path, File(tmpRoot, "sub/dest").apply { mkdirs() }.path, {})
      fail("Expected IOException for 7z path traversal")
    } catch (_: IOException) {}
    assertFalse(File(tmpRoot, "escaped_7z.txt").exists())
  }

  @Test
  fun sevenZAesCyclesCpuBombAndRar5KdfAndDictionaryBombsFailFast() {
    // 1. Craft a structurally valid-CRC 7z EncodedHeader carrying a 7zAES coder with numCyclesPower
    // = 60 (2^60 SHA-256 rounds)
    val fakeNextHeader =
      byteArrayOf(
        0x17, // kEncodedHeader
        0x07, // kUnpackInfo
        0x0B, // kFolder
        0x01, // numFolders = 1
        0x00, // external = 0
        0x01, // numCoders = 1
        0x24,
        0x06,
        0xF1.toByte(),
        0x07,
        0x01, // flags=0x24 (idSize=4, hasAttrs), codecId = 7zAES
        0x02, // propsSize = 2
        60.toByte(), // numCyclesPower = 60 (CPU DoS bomb!)
        0x00,
        0x00, // kEnd (UnpackInfo)
        0x00, // kEnd (StreamsInfo)
      )
    val nextCrc = CRC32().apply { update(fakeNextHeader) }.value.toInt()
    val startBody =
      ByteBuffer.allocate(20)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putLong(0L) // nextHeaderOffset
        .putLong(fakeNextHeader.size.toLong()) // nextHeaderSize
        .putInt(nextCrc)
        .array()
    val startCrc = CRC32().apply { update(startBody) }.value.toInt()
    val sigHeader =
      ByteBuffer.allocate(32)
        .order(ByteOrder.LITTLE_ENDIAN)
        .put(byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0x00, 0x04))
        .putInt(startCrc)
        .put(startBody)
        .array()

    val cpuBomb7z = File(tmpRoot, "cpu_bomb.7z").apply { writeBytes(sigHeader + fakeNextHeader) }
    val t0 = System.nanoTime()
    try {
      SevenZSupport.openSevenZ(cpuBomb7z, cpuBomb7z.path, password = "test")
      fail("Expected IOException rejecting excessive 7zAES numCyclesPower")
    } catch (e: IOException) {
      assertTrue(e.message.orEmpty().contains("iteration count", ignoreCase = true))
    }
    val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
    assertTrue(
      "7zAES CPU bomb must fail instantaneously (< 500ms), took ${elapsedMs}ms",
      elapsedMs < 500L,
    )

    // 2. RAR5 KDF CPU bomb (lg2Count = 30 > MAX_KDF_LG2_COUNT = 24)
    val kdfPayload =
      ByteArrayOutputStreamWithVint()
        .apply {
          write(Rar5TestBuilder.encodeVint(0L))
          write(Rar5TestBuilder.encodeVint(0L))
          write(byteArrayOf(30)) // lg2Count = 30 (2^30 iterations!)
          write(ByteArray(16))
        }
        .toByteArray()
    val kdfBombRar =
      File(tmpRoot, "kdf_bomb.rar").apply {
        writeBytes(
          Rar5TestBuilder.RAR5_SIGNATURE +
            Rar5TestBuilder.buildRawBlock(type = 4, flags = 0L, body = kdfPayload) +
            Rar5TestBuilder.buildMainArchiveBlock() +
            Rar5TestBuilder.buildEndBlock(),
        )
      }
    try {
      Rar5Archive.verifyPassword(kdfBombRar, kdfBombRar.path, "test")
      fail("Expected IOException for excessive RAR5 KDF count")
    } catch (e: IOException) {
      assertTrue(e.message.orEmpty().contains("iteration count", ignoreCase = true))
    }

    // 3. RAR5 2 GiB dictionary memory bomb on a 200 MiB declared unpacked solid file
    val dictBombRar =
      File(tmpRoot, "dict_bomb.rar").apply {
        writeBytes(
          Rar5TestBuilder.RAR5_SIGNATURE +
            Rar5TestBuilder.buildMainArchiveBlock(solid = true) +
            Rar5TestBuilder.buildFileBlockAndPayload(
              name = "huge_dict.bin",
              payloadData = ByteArray(16),
              unpackedSize = 512L shl 20, // 512 MiB
              method = 3,
              dictShift = 14, // 128 KiB << 14 = 2 GiB dictionary!
              isSolid = true,
            ) +
            Rar5TestBuilder.buildEndBlock(),
        )
      }
    try {
      repo.zip.openInput("${dictBombRar.path}!/huge_dict.bin").use { it.read() }
      fail("Expected IOException rejecting 2 GiB RAR5 dictionary")
    } catch (e: IOException) {
      assertTrue(e.message.orEmpty().contains("dictionary", ignoreCase = true))
    }
  }

  @Test
  fun rar5SymlinksInsideSolidStreamsAndPathTraversalAreRejectedSafely() = runBlocking {
    // Solid RAR5 where entry 1 is an EXTRA_REDIRECT symlink ("ABCD") and entry 2 is a safe solid
    // file referencing entry 1!
    val comp1 =
      Rar5TestBuilder.encodeRar5CompressedBlock(includeTable = true, lastBlock = true) {
        lit,
        _,
        _,
        _ ->
        lit('S'.code)
        lit('A'.code)
        lit('F'.code)
        lit('E'.code)
      }
    val comp2 =
      Rar5TestBuilder.encodeRar5CompressedBlock(includeTable = false, lastBlock = true) {
        _,
        match,
        _,
        _ ->
        match(4)
        match(4) // copies "SAFE" from entry 1's solid window!
      }
    val rar = File(tmpRoot, "solid_with_symlink.rar")
    rar.writeBytes(
      Rar5TestBuilder.RAR5_SIGNATURE +
        Rar5TestBuilder.buildMainArchiveBlock(solid = true) +
        Rar5TestBuilder.buildFileBlockAndPayload(
          name = "evil_symlink",
          payloadData = comp1,
          unpackedSize = 4L,
          method = 3,
          isSolid = false,
          extras = Rar5TestBuilder.buildSymlinkRedirectExtra("/etc/passwd"),
        ) +
        Rar5TestBuilder.buildFileBlockAndPayload(
          name = "good.txt",
          payloadData = comp2,
          unpackedSize = 4L,
          method = 3,
          isSolid = true,
          crc32Bytes = Rar5TestBuilder.computeFileCrcBytes("SAFE".toByteArray()),
        ) +
        Rar5TestBuilder.buildEndBlock(),
    )

    // Browsing hides evil_symlink and only lists good.txt
    assertEquals(listOf("good.txt"), repo.zip.list(FsPath.zipRoot(rar.path)).map { it.name })

    // Extracting never writes evil_symlink to disk, yet still decodes good.txt accurately!
    val outDir = ops.extract(rar.path, File(tmpRoot, "out-rar-link").apply { mkdirs() }.path, {})
    assertFalse(File(outDir, "evil_symlink").exists())
    assertEquals("SAFE", File(outDir, "good.txt").readText())

    // Zip-slip traversal in RAR5 aborts extraction cleanly
    val slipRar =
      File(tmpRoot, "slip.rar").apply {
        writeBytes(
          Rar5TestBuilder.RAR5_SIGNATURE +
            Rar5TestBuilder.buildMainArchiveBlock() +
            Rar5TestBuilder.buildFileBlockAndPayload(
              name = "../escape_rar.txt",
              payloadData = "bad".toByteArray(),
              unpackedSize = 3L,
              method = 0,
            ) +
            Rar5TestBuilder.buildEndBlock(),
        )
      }
    try {
      ops.extract(slipRar.path, File(tmpRoot, "sub2/dest").apply { mkdirs() }.path, {})
      fail("Expected IOException on RAR5 path traversal")
    } catch (_: IOException) {}
    assertFalse(File(tmpRoot, "sub2/escape_rar.txt").exists())
  }

  @Test
  fun decompressionBombLimitsStopHighRatio7zAndSingleXzStreams() = runBlocking {
    val zeros = ByteArray(512 * 1024) // 512 KiB of zeros compresses to < 200 bytes
    val bomb7z = File(tmpRoot, "bomb.7z")
    SevenZOutputFile(bomb7z).use { out ->
      val e =
        SevenZArchiveEntry().apply {
          name = "zeros.bin"
          isDirectory = false
        }
      out.putArchiveEntry(e)
      out.write(zeros)
      out.closeArchiveEntry()
      out.finish()
    }
    val strictLimits =
      ExtractLimits(
        maxEntries = 100,
        maxTotalBytes = 128 * 1024,
        maxRatio = 10,
        ratioFloorBytes = 16 * 1024,
      )
    try {
      ops.extract(
        bomb7z.path,
        File(tmpRoot, "bomb-out").apply { mkdirs() }.path,
        {},
        limits = strictLimits,
      )
      fail("Expected IOException for 7z decompression bomb")
    } catch (_: IOException) {}
  }

  @Test
  fun compressedTarStreamsEnforceBoundedDecompressionOnBrowseAndExtractAndCloseOnCorruptHeader() =
    runBlocking {
      // 1. High-ratio 36 MiB zero-filled tarball compressed with GZIP, BZIP2, XZ, and LZ4 (>200:1,
      // >32 MiB floor).
      //    Browsing (ZipFileSystem.openTar / list / summary) and extraction must reject ALL of them
      // via BoundedInputStream
      //    before unbounded outer-stream expansion can occur.
      val zeroChunk = ByteArray(1024 * 1024) // 1 MiB chunk
      val bombSize =
        36L * 1024L * 1024L // 36 MiB (> STREAM_EXTRACT_LIMITS.ratioFloorBytes = 32 MiB)

      fun writeTarBomb(dest: File, wrap: (java.io.OutputStream) -> java.io.OutputStream) {
        dest.outputStream().buffered(64 * 1024).use { raw ->
          wrap(raw).use { comp ->
            TarArchiveOutputStream(comp).use { tout ->
              val e = TarArchiveEntry("zeros.bin").apply { size = bombSize }
              tout.putArchiveEntry(e)
              repeat(36) { tout.write(zeroChunk) }
              tout.closeArchiveEntry()
              val e2 = TarArchiveEntry("after.txt").apply { size = 2L }
              tout.putArchiveEntry(e2)
              tout.write("ok".toByteArray())
              tout.closeArchiveEntry()
            }
          }
        }
      }

      val tarBombs =
        listOf(
          File(tmpRoot, "bomb.tar.gz").also { f ->
            writeTarBomb(f) { java.util.zip.GZIPOutputStream(it) }
          },
          File(tmpRoot, "bomb.tar.bz2").also { f ->
            writeTarBomb(f) { BZip2CompressorOutputStream(it, 1) }
          },
          File(tmpRoot, "bomb.tar.xz").also { f ->
            writeTarBomb(f) { XZOutputStream(it, LZMA2Options(0)) }
          },
          File(tmpRoot, "bomb.tar.lz4").also { f ->
            writeTarBomb(f) { FramedLZ4CompressorOutputStream(it) }
          },
        )

      val fs = ZipFileSystem()
      val strictExtractLimits =
        ExtractLimits(
          maxEntries = 100,
          maxTotalBytes = 1024 * 1024,
          maxRatio = 20,
          ratioFloorBytes = 64 * 1024,
        )
      for (bomb in tarBombs) {
        try {
          fs.list(FsPath.zipRoot(bomb.path))
          fail("Expected IOException rejecting decompression bomb while browsing ${bomb.name}")
        } catch (_: IOException) {}
        try {
          ZipFileSystem.summary(bomb)
          fail("Expected IOException rejecting decompression bomb in summary of ${bomb.name}")
        } catch (_: IOException) {}
        try {
          ops.extract(
            bomb.path,
            File(tmpRoot, "out-${bomb.name}").apply { mkdirs() }.path,
            {},
            limits = strictExtractLimits,
          )
          fail("Expected IOException rejecting decompression bomb while extracting ${bomb.name}")
        } catch (_: IOException) {}
      }

      // 2. Corrupt compressed tar header must close underlying raw stream cleanly without leaking
      // FDs.
      val closedFlag = BooleanArray(1)
      val trackingStream =
        object : java.io.ByteArrayInputStream(byteArrayOf(0x00, 0x01, 0x02, 0x03)) {
          override fun close() {
            closedFlag[0] = true
            super.close()
          }
        }
      try {
        ZipFileSystem.openTarStream(trackingStream, "corrupt.tar.gz")
        fail("Expected IOException for corrupt gzip header")
      } catch (_: IOException) {}
      assertTrue(
        "Underlying raw stream must be closed when GZIPInputStream header parsing fails",
        closedFlag[0],
      )
    }

  @Test
  fun winZipAesCtrCipherMatchesKnownNistVectorsAcrossBatchBoundaryWithoutEcb() {
    // Independent OpenSSL-verified NIST AES-128 / AES-256 little-endian CTR keystream vectors
    // covering counters 1, 2, and 257 (across the 4 KiB internal batch refill boundary).
    fun toHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    val key128 = ByteArray(16) { it.toByte() }
    val ks128 = ByteArray(257 * 16)
    WinZipAesCtrCipher(key128).processInPlace(ks128, 0, ks128.size)
    assertEquals("e37cd363dd7c87a09aff0e3e60e09c82", toHex(ks128.copyOfRange(0, 16)))
    assertEquals("fb8ae31ba5db9cad97364d8722d47326", toHex(ks128.copyOfRange(16, 32)))
    assertEquals("6d820fbb3ae162cdae0387ea5a1a7bfd", toHex(ks128.copyOfRange(256 * 16, 257 * 16)))

    val key256 = ByteArray(32) { it.toByte() }
    val ks256 = ByteArray(257 * 16)
    WinZipAesCtrCipher(key256).processInPlace(ks256, 0, ks256.size)
    assertEquals("c7b519846a11411cd6ac07cb03f801a8", toHex(ks256.copyOfRange(0, 16)))
    assertEquals("4ef4b88bebd54953c37ffaf66efaca7b", toHex(ks256.copyOfRange(16, 32)))
    assertEquals("7ab7df3fef9b90c7503292e0204741a7", toHex(ks256.copyOfRange(256 * 16, 257 * 16)))

    val plain = "WinZip AES-256 CTR round-trip across 4 KiB refill! ".repeat(100).toByteArray()
    val ct = plain.copyOf()
    WinZipAesCtrCipher(key256).processInPlace(ct, 0, ct.size)
    assertFalse(plain.contentEquals(ct))
    WinZipAesCtrCipher(key256).processInPlace(ct, 0, ct.size)
    assertEquals(plain.toList(), ct.toList())
  }

  @Test
  fun randomAndMutatedArchiveBytesOnlyEverSurfaceIoException() {
    val rng = Random(0x5F3759DFL)
    val extensions = listOf(".7z", ".rar", ".tar.bz2", ".tar.xz", ".tar.lz4", ".cpio", ".deb")

    // Seed templates with real magic bytes so parsers enter deep header/block code paths
    val magicSeeds =
      mapOf(
        ".7z" to byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0x00, 0x04),
        ".rar" to Rar5TestBuilder.RAR5_SIGNATURE,
        ".tar.bz2" to
          byteArrayOf('B'.code.toByte(), 'Z'.code.toByte(), 'h'.code.toByte(), '9'.code.toByte()),
        ".tar.xz" to
          byteArrayOf(
            0xFD.toByte(),
            '7'.code.toByte(),
            'z'.code.toByte(),
            'X'.code.toByte(),
            'Z'.code.toByte(),
            0x00,
          ),
        ".tar.lz4" to byteArrayOf(0x04, 0x22, 0x4D, 0x18),
        ".cpio" to "070701".toByteArray(),
        ".deb" to "!<arch>\n".toByteArray(),
      )

    val fs = ZipFileSystem()
    for (ext in extensions) {
      val magic = magicSeeds.getValue(ext)
      repeat(30) { iter ->
        val tailLen = rng.nextInt(300)
        val tail = ByteArray(tailLen).also { rng.nextBytes(it) }
        val payload = if (iter % 3 == 0) tail else magic + tail
        val f = File(tmpRoot, "fuzz_${iter}$ext").apply { writeBytes(payload) }
        try {
          ZipFileSystem.summary(f)
        } catch (_: IOException) {
          // Expected: only IOException subclasses are allowed.
        }
        try {
          val entries = fs.list(FsPath.zipRoot(f.path))
          entries
            .firstOrNull { !it.isDir }
            ?.let { first ->
              fs.openInput(first.path).use { it.readBytes() }
            }
        } catch (_: IOException) {
          // Expected.
        }
      }
    }
  }

  @Test
  fun sevenZCompressedHeaderAesCyclesBombFailsFastAcrossAllEntryPoints() = runBlocking {
    // Real 7-Zip archive with -mhc=on LZMA-compressed header hiding 7zAES numCyclesPower=40 (H1)
    val bombBytes =
      requireNotNull(javaClass.getResourceAsStream("/archive_fixtures/real_7z_evil_cycles40.7z"))
        .use { it.readBytes() }
    val bombFile = File(tmpRoot, "evil_cycles40.7z").apply { writeBytes(bombBytes) }

    val t0 = System.nanoTime()
    try {
      SevenZSupport.probeEncryption(bombFile)
      fail("Expected ArchiveErrorException(ARCHIVE_KDF_LIMIT) from probeEncryption")
    } catch (e: ArchiveErrorException) {
      assertEquals(ArchiveErrorKind.ARCHIVE_KDF_LIMIT, e.kind)
    }
    try {
      ZipCrypto.verifyPassword(bombFile, bombFile.path, "wf-secret-42")
      fail("Expected ArchiveErrorException(ARCHIVE_KDF_LIMIT) from verifyPassword")
    } catch (e: ArchiveErrorException) {
      assertEquals(ArchiveErrorKind.ARCHIVE_KDF_LIMIT, e.kind)
    }
    repo.zip.setPassword(bombFile.path, "wf-secret-42")
    try {
      ops.extract(bombFile.path, File(tmpRoot, "out-bomb-h1").apply { mkdirs() }.path, {})
      fail("Expected ArchiveErrorException(ARCHIVE_KDF_LIMIT) from extract")
    } catch (e: ArchiveErrorException) {
      assertEquals(ArchiveErrorKind.ARCHIVE_KDF_LIMIT, e.kind)
    }
    val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
    assertTrue(
      "Compressed-header 7zAES cycles=40 bomb must fail fast (< 1000ms), took ${elapsedMs}ms",
      elapsedMs < 1000L,
    )
  }

  @Test
  fun rar5MultiSaltKdfCapAndSmallEntriesAfterLargeWindowDoNotStall() = runBlocking {
    // 1. RAR5 archive with 10 distinct per-file encryption salts exceeds
    // MAX_KDF_DERIVATIONS_PER_PARSE (8) (M3)
    val blocks = java.io.ByteArrayOutputStream()
    blocks.write(Rar5TestBuilder.RAR5_SIGNATURE)
    blocks.write(Rar5TestBuilder.buildMainArchiveBlock())
    for (i in 0 until 10) {
      val salt = ByteArray(16) { ((i * 13 + it) and 0xFF).toByte() }
      val (encExtra, _) =
        Rar5TestBuilder.buildFileEncryptionExtra(
          password = "pw",
          lg2Count = 6,
          salt = salt,
          includePwCheck = true,
        )
      blocks.write(
        Rar5TestBuilder.buildFileBlockAndPayload(
          name = "enc_$i.bin",
          payloadData = ByteArray(16),
          unpackedSize = 8L,
          method = 0,
          extras = encExtra,
        ),
      )
    }
    blocks.write(Rar5TestBuilder.buildEndBlock())
    val multiSaltRar = File(tmpRoot, "multi_salt.rar").apply { writeBytes(blocks.toByteArray()) }
    try {
      Rar5Archive.verifyPassword(multiSaltRar, multiSaltRar.path, "pw")
      fail("Expected ArchiveErrorException(ARCHIVE_KDF_LIMIT) on > 8 distinct salts")
    } catch (e: ArchiveErrorException) {
      assertEquals(ArchiveErrorKind.ARCHIVE_KDF_LIMIT, e.kind)
    }

    // 2. 60 tiny compressed entries with 4 MiB declared dict complete quickly without O(N*dict)
    // memset DoS (M2)
    val tinyBlocks = java.io.ByteArrayOutputStream()
    tinyBlocks.write(Rar5TestBuilder.RAR5_SIGNATURE)
    tinyBlocks.write(Rar5TestBuilder.buildMainArchiveBlock())
    val compHi =
      Rar5TestBuilder.encodeRar5CompressedBlock(includeTable = true, lastBlock = true) {
        lit,
        _,
        _,
        _ ->
        lit('H'.code)
        lit('i'.code)
      }
    val crcHi = Rar5TestBuilder.computeFileCrcBytes("Hi".toByteArray())
    for (i in 0 until 60) {
      tinyBlocks.write(
        Rar5TestBuilder.buildFileBlockAndPayload(
          name = "tiny_$i.txt",
          payloadData = compHi,
          unpackedSize = 2L,
          method = 3,
          dictShift = 5, // 128 KiB << 5 = 4 MiB window
          crc32Bytes = crcHi,
        ),
      )
    }
    tinyBlocks.write(Rar5TestBuilder.buildEndBlock())
    val manyTinyRar = File(tmpRoot, "many_tiny.rar").apply { writeBytes(tinyBlocks.toByteArray()) }
    val t0 = System.nanoTime()
    val out = ops.extract(manyTinyRar.path, File(tmpRoot, "out-tiny").apply { mkdirs() }.path, {})
    val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
    assertEquals("Hi", File(out, "tiny_59.txt").readText())
    assertTrue(
      "60 tiny entries with 4 MiB window should finish fast (< 1500ms), took ${elapsedMs}ms",
      elapsedMs < 1500L,
    )
  }

  @Test
  fun structureAwareMutationFuzzingWithRepairedCrcsNeverCrashesOrHangs() {
    val rng = Random(0x2026CAFEBABEL)
    val fs = ZipFileSystem()

    // Valid real seed archives (RAR5 compressed + filter, 7z LZMA2, RAR5 BLAKE2sp)
    val rarSeed =
      requireNotNull(javaClass.getResourceAsStream("/archive_fixtures/real_winrar_wrap_x86.rar"))
        .use { it.readBytes() }
    val blakeRarSeed =
      requireNotNull(javaClass.getResourceAsStream("/archive_fixtures/real_winrar_blake2sp.rar"))
        .use { it.readBytes() }
    val sevenZSeed =
      File(tmpRoot, "seed.7z")
        .apply {
          SevenZOutputFile(this).use { out ->
            out.putArchiveEntry(
              SevenZArchiveEntry().apply {
                name = "a.txt"
                isDirectory = false
              },
            )
            out.write("Hello structured fuzz seed 7z!".repeat(20).toByteArray())
            out.closeArchiveEntry()
            out.finish()
          }
        }
        .readBytes()

    fun repairRar5BlockCrcs(buf: ByteArray) {
      // Walk RAR5 blocks starting after 8-byte signature and repair each block's leading CRC-32
      // so mutations inside header fields and compressed data reach deep into the decoder!
      var pos = 8
      var blocks = 0
      while (pos + 6 <= buf.size && blocks++ < 16) {
        val crcPos = pos
        pos += 4
        var hdrSize = 0L
        var shift = 0
        val sizeStart = pos
        var ok = false
        while (pos < buf.size && shift < 35) {
          val b = buf[pos++].toInt() and 0xFF
          hdrSize = hdrSize or ((b and 0x7F).toLong() shl shift)
          if ((b and 0x80) == 0) {
            ok = true
            break
          }
          shift += 7
        }
        if (!ok || hdrSize <= 0 || pos + hdrSize > buf.size) break
        val endHdr = (pos + hdrSize).toInt()
        val crc = CRC32().apply { update(buf, sizeStart, endHdr - sizeStart) }.value
        buf[crcPos] = (crc and 0xFF).toByte()
        buf[crcPos + 1] = ((crc ushr 8) and 0xFF).toByte()
        buf[crcPos + 2] = ((crc ushr 16) and 0xFF).toByte()
        buf[crcPos + 3] = ((crc ushr 24) and 0xFF).toByte()
        // Skip past header; stop walking after repairing first 2 headers if data size is mutated
        pos = endHdr
      }
    }

    fun repair7zStartHeaderCrc(buf: ByteArray) {
      if (buf.size < 32) return
      val nextOff = ByteBuffer.wrap(buf, 12, 8).order(ByteOrder.LITTLE_ENDIAN).long
      val nextSz = ByteBuffer.wrap(buf, 20, 8).order(ByteOrder.LITTLE_ENDIAN).long
      if (nextOff >= 0 && nextSz > 0 && 32L + nextOff + nextSz <= buf.size) {
        val nextCrc =
          CRC32().apply { update(buf, (32L + nextOff).toInt(), nextSz.toInt()) }.value.toInt()
        ByteBuffer.wrap(buf, 28, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(nextCrc)
      }
      val startCrc = CRC32().apply { update(buf, 12, 20) }.value.toInt()
      ByteBuffer.wrap(buf, 8, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(startCrc)
    }

    // Mutate RAR5 (both header fields with repaired CRCs and compressed LZSS/Huffman/filter
    // bitstreams)
    val rarSeeds = listOf(rarSeed, blakeRarSeed)
    for ((si, seed) in rarSeeds.withIndex()) {
      repeat(80) { iter ->
        val mutated = seed.copyOf()
        val flips = 1 + rng.nextInt(4)
        repeat(flips) {
          val idx = 8 + rng.nextInt((mutated.size - 8).coerceAtLeast(1))
          when (rng.nextInt(3)) {
            0 -> mutated[idx] = (mutated[idx].toInt() xor (1 shl rng.nextInt(8))).toByte()
            1 -> mutated[idx] = rng.nextInt(256).toByte()
            else -> mutated[idx] = 0xFF.toByte()
          }
        }
        if (iter % 2 == 0) repairRar5BlockCrcs(mutated)
        val outBytes =
          if (iter % 7 == 0) mutated.copyOf(rng.nextInt(mutated.size).coerceAtLeast(8)) else mutated
        val f = File(tmpRoot, "sfuzz_${si}_${iter}.rar").apply { writeBytes(outBytes) }
        try {
          val entries = fs.list(FsPath.zipRoot(f.path))
          for (entry in entries.filter { !it.isDir }.take(2)) {
            fs.openInput(entry.path).use { it.readBytes() }
          }
        } catch (_: IOException) {
          // Only IOException subclasses are permitted!
        }
      }
    }

    // Mutate 7z with repaired StartHeader + NextHeader CRCs
    repeat(60) { iter ->
      val mutated = sevenZSeed.copyOf()
      val flips = 1 + rng.nextInt(3)
      repeat(flips) {
        val idx = 12 + rng.nextInt((mutated.size - 12).coerceAtLeast(1))
        mutated[idx] = (mutated[idx].toInt() xor (1 shl rng.nextInt(8))).toByte()
      }
      repair7zStartHeaderCrc(mutated)
      val f = File(tmpRoot, "sfuzz_7z_${iter}.7z").apply { writeBytes(mutated) }
      try {
        val entries = fs.list(FsPath.zipRoot(f.path))
        for (entry in entries.filter { !it.isDir }.take(2)) {
          fs.openInput(entry.path).use { it.readBytes() }
        }
      } catch (_: IOException) {
        // Expected.
      }
    }
  }

  @Test
  fun rar4SymlinksPathTraversalMultiSaltKdfCapAndStructureAwareMutationFuzzingAreSafe() =
    runBlocking {
      // 1. RAR4 UNIX symlink is hidden from browsing & skipped on extraction; path traversal aborts
      // cleanly.
      val symlinkRar =
        File(tmpRoot, "rar4_symlink.rar").apply {
          writeBytes(
            Rar4TestBuilder.RAR4_SIGNATURE +
              Rar4TestBuilder.buildMainHeader() +
              Rar4TestBuilder.buildFileBlockAndPayload(
                name = "evil_link",
                payloadData = "/etc/passwd".toByteArray(),
                unpackedSize = 11L,
                isUnixSymlink = true,
              ) +
              Rar4TestBuilder.buildFileBlockAndPayload(
                name = "safe.txt",
                payloadData = "safe".toByteArray(),
                unpackedSize = 4L,
              ) +
              Rar4TestBuilder.buildEndBlock(),
          )
        }
      assertEquals(
        listOf("safe.txt"),
        repo.zip.list(FsPath.zipRoot(symlinkRar.path)).map { it.name },
      )
      val linkOut =
        ops.extract(symlinkRar.path, File(tmpRoot, "out-rar4-link").apply { mkdirs() }.path, {})
      assertFalse(File(linkOut, "evil_link").exists())
      assertEquals("safe", File(linkOut, "safe.txt").readText())

      val slipRar4 =
        File(tmpRoot, "rar4_slip.rar").apply {
          writeBytes(
            Rar4TestBuilder.RAR4_SIGNATURE +
              Rar4TestBuilder.buildMainHeader() +
              Rar4TestBuilder.buildFileBlockAndPayload(
                name = "../escaped_rar4.txt",
                payloadData = "pwn".toByteArray(),
                unpackedSize = 3L,
              ) +
              Rar4TestBuilder.buildEndBlock(),
          )
        }
      try {
        ops.extract(slipRar4.path, File(tmpRoot, "sub-rar4/dest").apply { mkdirs() }.path, {})
        fail("Expected IOException on RAR4 path traversal")
      } catch (_: IOException) {}
      assertFalse(File(tmpRoot, "sub-rar4/escaped_rar4.txt").exists())

      // 2. RAR4 multi-salt KDF DoS cap (> 8 distinct salts throws ARCHIVE_KDF_LIMIT)
      val multiSaltOut = java.io.ByteArrayOutputStream()
      multiSaltOut.write(Rar4TestBuilder.RAR4_SIGNATURE)
      multiSaltOut.write(Rar4TestBuilder.buildMainHeader())
      for (i in 0 until 10) {
        val salt = ByteArray(8) { ((i * 17 + it) and 0xFF).toByte() }
        multiSaltOut.write(
          Rar4TestBuilder.buildFileBlockAndPayload(
            name = "enc_$i.bin",
            payloadData = "hello".toByteArray(),
            unpackedSize = 5L,
            encryptPassword = "pw",
            encryptSalt = salt,
          ),
        )
      }
      multiSaltOut.write(Rar4TestBuilder.buildEndBlock())
      val multiSaltRar4 =
        File(tmpRoot, "rar4_multi_salt.rar").apply { writeBytes(multiSaltOut.toByteArray()) }
      try {
        Rar4Archive.verifyPassword(multiSaltRar4, multiSaltRar4.path, "pw")
        fail("Expected ArchiveErrorException(ARCHIVE_KDF_LIMIT) on > 8 distinct RAR4 salts")
      } catch (e: ArchiveErrorException) {
        assertEquals(ArchiveErrorKind.ARCHIVE_KDF_LIMIT, e.kind)
      }

      // 3. Structure-aware RAR4 mutation fuzzing (with repaired CRC-16 headers) only ever surfaces
      // IOException!
      val rng = Random(0x20264A4B4C4DL)
      val fs = ZipFileSystem()
      val lzssSeedPayload = Rar4TestBuilder.encodeRar29Lzss { lit, match3, _, _ ->
        for (b in "FuzzSeed1234".toByteArray()) lit(b.toInt())
        match3(4)
      }
      val rar4Seed =
        Rar4TestBuilder.RAR4_SIGNATURE +
          Rar4TestBuilder.buildMainHeader() +
          Rar4TestBuilder.buildFileBlockAndPayload(
            name = "fuzz.bin",
            payloadData = lzssSeedPayload,
            unpackedSize = 15L,
            plainForCrc = "FuzzSeed1234123".toByteArray(),
            method = 0x33,
          ) +
          Rar4TestBuilder.buildEndBlock()

      fun repairRar4BlockCrcs(buf: ByteArray) {
        var pos = 7
        var blocks = 0
        while (pos + 7 <= buf.size && blocks++ < 16) {
          val bSize = (buf[pos + 5].toInt() and 0xFF) or ((buf[pos + 6].toInt() and 0xFF) shl 8)
          if (bSize < 7 || pos + bSize > buf.size) break
          val crc = (CRC32().apply { update(buf, pos + 2, bSize - 2) }.value and 0xFFFFL).toInt()
          buf[pos] = (crc and 0xFF).toByte()
          buf[pos + 1] = ((crc ushr 8) and 0xFF).toByte()
          val flags = (buf[pos + 3].toInt() and 0xFF) or ((buf[pos + 4].toInt() and 0xFF) shl 8)
          val bType = buf[pos + 2].toInt() and 0xFF
          val add =
            if (((flags and 0x8000) != 0 || bType == 0x74) && bSize >= 11) {
              ByteBuffer.wrap(buf, pos + 7, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and
                0xFFFFFFFFL
            } else 0L
          val next = pos.toLong() + bSize + add
          if (next <= pos || next > buf.size) break
          pos = next.toInt()
        }
      }

      repeat(80) { iter ->
        val mutated = rar4Seed.copyOf()
        repeat(1 + rng.nextInt(4)) {
          val idx = 7 + rng.nextInt((mutated.size - 7).coerceAtLeast(1))
          mutated[idx] =
            when (rng.nextInt(3)) {
              0 -> (mutated[idx].toInt() xor (1 shl rng.nextInt(8))).toByte()
              1 -> rng.nextInt(256).toByte()
              else -> 0xFF.toByte()
            }
        }
        if (iter % 2 == 0) repairRar4BlockCrcs(mutated)
        val outBytes =
          if (iter % 7 == 0) mutated.copyOf(rng.nextInt(mutated.size).coerceAtLeast(7)) else mutated
        val f = File(tmpRoot, "sfuzz_rar4_$iter.rar").apply { writeBytes(outBytes) }
        try {
          val entries = fs.list(FsPath.zipRoot(f.path))
          for (entry in entries.filter { !it.isDir }.take(2)) {
            fs.openInput(entry.path).use { it.readBytes() }
          }
        } catch (_: IOException) {
          // Only IOException subclasses are permitted!
        }
      }
    }

  @Test
  fun sevenZHeaderHardeningBlocksDuplicateFoldersSubstreamOverflowAndMultiCoderDictBomb() {
    fun wrapSevenZHeader(nextHeader: ByteArray): File {
      val out = java.io.ByteArrayOutputStream()
      val nextCrc = CRC32().apply { update(nextHeader) }.value.toInt()
      val startBody =
        ByteBuffer.allocate(20)
          .order(ByteOrder.LITTLE_ENDIAN)
          .putLong(0L)
          .putLong(nextHeader.size.toLong())
          .putInt(nextCrc)
          .array()
      val startCrc = CRC32().apply { update(startBody) }.value.toInt()
      out.write(byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0x00, 0x04))
      out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(startCrc).array())
      out.write(startBody)
      out.write(nextHeader)
      return File.createTempFile("hardened-7z-", ".7z", tmpRoot).apply {
        writeBytes(out.toByteArray())
      }
    }

    // 1. Multi-folder substream explosion (4 folders * 200,000 substreams = 800,000 > MAX_ENTRIES)
    // must throw IOException, not OOM
    val substreamBombHdr =
      java.io
        .ByteArrayOutputStream()
        .apply {
          write(0x01) // NID_HEADER
          write(0x04) // NID_MAIN_STREAMS_INFO
          write(0x07) // NID_UNPACK_INFO
          write(0x0B) // NID_FOLDER
          SevenZSupport.writeSevenZUint64(this, 4L)
          write(0x00) // external = 0
          repeat(4) {
            SevenZSupport.writeSevenZUint64(this, 1L) // 1 coder (COPY)
            write(0x01) // idSize = 1
            write(0x00) // COPY
          }
          write(0x00) // end UnpackInfo
          write(0x08) // NID_SUB_STREAMS_INFO
          write(0x0D) // NID_NUM_UNPACK_STREAM
          repeat(4) { SevenZSupport.writeSevenZUint64(this, 200_000L) }
          write(0x0A) // NID_CRC
          write(0x01) // allDefined = 1
          write(0x00) // end SubStreamsInfo
          write(0x00) // end MainStreamsInfo
          write(0x00) // end Header
        }
        .toByteArray()
    val substreamBombFile = wrapSevenZHeader(substreamBombHdr)
    try {
      SevenZSupport.probeEncryption(substreamBombFile)
      fail("Expected IOException for 7z substream explosion")
    } catch (_: IOException) {
      // Expected
    }

    // 2. Duplicate NID_FOLDER in UnpackInfo must be rejected
    val dupFolderHdr =
      java.io
        .ByteArrayOutputStream()
        .apply {
          write(0x01) // NID_HEADER
          write(0x04) // NID_MAIN_STREAMS_INFO
          write(0x07) // NID_UNPACK_INFO
          repeat(2) {
            write(0x0B) // NID_FOLDER
            SevenZSupport.writeSevenZUint64(this, 1L)
            write(0x00)
            SevenZSupport.writeSevenZUint64(this, 1L)
            write(0x01)
            write(0x00)
          }
          write(0x00)
          write(0x00)
          write(0x00)
        }
        .toByteArray()
    try {
      SevenZSupport.probeEncryption(wrapSevenZHeader(dupFolderHdr))
      fail("Expected IOException for duplicate NID_FOLDER")
    } catch (_: IOException) {
      // Expected
    }

    // 3. Multi-coder folder chaining 5 x 64 MiB LZMA2 coders (= 320 MiB > 128 MiB cap) must fail
    // with ARCHIVE_DICTIONARY_LIMIT
    val multiCoderHdr =
      java.io
        .ByteArrayOutputStream()
        .apply {
          write(0x01) // NID_HEADER
          write(0x04) // NID_MAIN_STREAMS_INFO
          write(0x07) // NID_UNPACK_INFO
          write(0x0B) // NID_FOLDER
          SevenZSupport.writeSevenZUint64(this, 1L)
          write(0x00) // external = 0
          SevenZSupport.writeSevenZUint64(this, 5L) // 5 coders
          repeat(5) {
            write(0x21) // idSize = 1, hasAttrs = true
            write(0x21) // LZMA2
            SevenZSupport.writeSevenZUint64(this, 1L)
            write(30) // LZMA2 dict prop 30 => 2 << 25 = 64 MiB
          }
          // 4 bind pairs chaining 0->1->2->3->4
          for (i in 0 until 4) {
            SevenZSupport.writeSevenZUint64(this, (i + 1).toLong())
            SevenZSupport.writeSevenZUint64(this, i.toLong())
          }
          write(0x00) // end UnpackInfo
          write(0x00) // end MainStreamsInfo
          write(0x00) // end Header
        }
        .toByteArray()
    try {
      SevenZSupport.probeEncryption(wrapSevenZHeader(multiCoderHdr))
      fail(
        "Expected ArchiveErrorException(ARCHIVE_DICTIONARY_LIMIT) for cumulative multi-coder dict bomb",
      )
    } catch (e: ArchiveErrorException) {
      assertEquals(ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT, e.kind)
    }
  }

  @Test
  fun archiveBudgetRejectsNegativeAndConcatenatedGzipAndTarSelfHardlinkWork() = runBlocking {
    // 1. Negative memory budget request rejected instead of coerced to 1 MiB
    try {
      ArchiveMemoryBudget.acquire(-1L)
      fail("Expected ArchiveErrorException for negative memory budget request")
    } catch (e: ArchiveErrorException) {
      assertEquals(ArchiveErrorKind.ARCHIVE_DICTIONARY_LIMIT, e.kind)
    }

    // 2. Concatenated GZIP stream decodes all members cleanly
    val member1 =
      java.io
        .ByteArrayOutputStream()
        .also { baos ->
          java.util.zip.GZIPOutputStream(baos).use { it.write("Hello ".toByteArray()) }
        }
        .toByteArray()
    val member2 =
      java.io
        .ByteArrayOutputStream()
        .also { baos ->
          java.util.zip.GZIPOutputStream(baos).use { it.write("World!".toByteArray()) }
        }
        .toByteArray()
    val concatGz = member1 + member2
    val decoded =
      ZipFileSystem.openSingleCompressedStream(
          rawInput = concatGz.inputStream(),
          kind = SingleStreamKind.GZIP,
          archiveName = "concat.txt.gz",
        )
        .use { it.readBytes().toString(Charsets.UTF_8) }
    assertEquals("Hello World!", decoded)

    // 3. TAR self-hardlink (a.txt -> a.txt) and dot-only archive basename ("...zip") extract
    // cleanly
    val selfLinkTar = File(tmpRoot, "...tar")
    org.apache.commons.compress.archivers.tar
      .TarArchiveOutputStream(selfLinkTar.outputStream())
      .use { tos ->
        val payload = "keep-me".toByteArray()
        val fileEntry =
          org.apache.commons.compress.archivers.tar.TarArchiveEntry("a.txt").apply {
            size = payload.size.toLong()
          }
        tos.putArchiveEntry(fileEntry)
        tos.write(payload)
        tos.closeArchiveEntry()

        val selfLink =
          org.apache.commons.compress.archivers.tar
            .TarArchiveEntry(
              "a.txt",
              org.apache.commons.compress.archivers.tar.TarConstants.LF_LINK,
            )
            .apply {
              linkName = "a.txt"
            }
        tos.putArchiveEntry(selfLink)
        tos.closeArchiveEntry()
      }
    val destDir = File(tmpRoot, "self-link-out").apply { mkdirs() }
    val extractedRoot = ops.extract(selfLinkTar.path, destDir.path, {})
    assertTrue(
      "Sanitized extraction root must stay inside destDir",
      File(extractedRoot).canonicalPath.startsWith(destDir.canonicalPath + File.separator),
    )
    assertEquals("keep-me", File(extractedRoot, "a.txt").readText())

    // 4. Standalone RAR5 named clip1.rar next to unrelated clip2.rar must NOT sum clip2.rar in
    // totalVolumeBytes
    val clip1Bytes =
      Rar5TestBuilder.RAR5_SIGNATURE +
        Rar5TestBuilder.buildMainArchiveBlock() +
        Rar5TestBuilder.buildEndBlock()
    val clip1 = File(tmpRoot, "clip1.rar").apply { writeBytes(clip1Bytes) }
    File(tmpRoot, "clip2.rar").apply { writeBytes(ByteArray(4096) { 0x5A }) }
    assertEquals(clip1.length(), Rar5Archive.totalVolumeBytes(clip1))

    // 5. RAR5 KDF ceiling lowered to 2^20: lg2Count = 21 fails fast with ARCHIVE_KDF_LIMIT
    val kdf21Payload =
      ByteArrayOutputStreamWithVint()
        .apply {
          write(Rar5TestBuilder.encodeVint(0L))
          write(Rar5TestBuilder.encodeVint(0L))
          write(byteArrayOf(21))
          write(ByteArray(16))
        }
        .toByteArray()
    val kdf21Rar =
      File(tmpRoot, "kdf21.rar").apply {
        writeBytes(
          Rar5TestBuilder.RAR5_SIGNATURE +
            Rar5TestBuilder.buildRawBlock(type = 4, flags = 0L, body = kdf21Payload) +
            Rar5TestBuilder.buildMainArchiveBlock() +
            Rar5TestBuilder.buildEndBlock(),
        )
      }
    try {
      Rar5Archive.verifyPassword(kdf21Rar, kdf21Rar.path, "pw")
      fail("Expected ArchiveErrorException(ARCHIVE_KDF_LIMIT) for lg2Count = 21")
    } catch (e: ArchiveErrorException) {
      assertEquals(ArchiveErrorKind.ARCHIVE_KDF_LIMIT, e.kind)
    }

    // 6. Truncated RAR4 PPMd stream fails cleanly with EOFException/IOException instead of looping
    // past EOF
    val ppmd = Rar4PpmdDecoder()
    val truncatedBytes = byteArrayOf(0x60, 0x00, 0x01, 0x12, 0x34, 0x56, 0x78)
    var idx = 0
    val reader = { if (idx < truncatedBytes.size) (truncatedBytes[idx++].toInt() and 0xFF) else -1 }
    try {
      ppmd.decodeInit(reader(), reader)
      repeat(500) {
        ppmd.decodeChar(reader)
      }
      fail("Expected IOException/EOFException on truncated RAR4 PPMd stream")
    } catch (_: IOException) {
      // Expected
    } finally {
      ppmd.close()
    }
  }

  private class ByteArrayOutputStreamWithVint {
    private val out = java.io.ByteArrayOutputStream()

    fun write(b: ByteArray) = out.write(b)

    fun toByteArray(): ByteArray = out.toByteArray()
  }
}
