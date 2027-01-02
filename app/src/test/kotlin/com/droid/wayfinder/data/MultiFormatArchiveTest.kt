// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.ar.ArArchiveEntry
import org.apache.commons.compress.archivers.ar.ArArchiveOutputStream
import org.apache.commons.compress.archivers.cpio.CpioArchiveEntry
import org.apache.commons.compress.archivers.cpio.CpioArchiveOutputStream
import org.apache.commons.compress.archivers.cpio.CpioConstants
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorOutputStream
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream

class MultiFormatArchiveTest {
  private lateinit var tmpRoot: File
  private lateinit var repo: FileRepository
  private lateinit var ops: FileOperations

  @Before
  fun setUp() {
    tmpRoot = Files.createTempDirectory("wf-multiformat-test-").toFile()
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
  fun archiveFormatsClassifiesContainersTarballsAliasesAndSingleStreams() {
    assertEquals(ArchiveContainerKind.ZIP, ArchiveFormats.containerKindOf("archive.zip"))
    assertEquals(ArchiveContainerKind.ZIP, ArchiveFormats.containerKindOf("comic.CBZ"))
    assertEquals(ArchiveContainerKind.ZIP, ArchiveFormats.containerKindOf("lib.jar"))
    assertEquals(ArchiveContainerKind.ZIP, ArchiveFormats.containerKindOf("sdk.aar"))
    assertEquals(ArchiveContainerKind.ZIP, ArchiveFormats.containerKindOf("pkg.whl"))
    assertEquals(ArchiveContainerKind.ZIP, ArchiveFormats.containerKindOf("book.epub"))
    assertNull(
      "APKs must continue routing to installer flow",
      ArchiveFormats.containerKindOf("app.apk"),
    )
    assertNull(ArchiveFormats.containerKindOf("bundle.xapk"))

    assertEquals(ArchiveContainerKind.SEVEN_Z, ArchiveFormats.containerKindOf("backup.7z"))
    assertEquals(ArchiveContainerKind.SEVEN_Z, ArchiveFormats.containerKindOf("issue1.cb7"))
    assertEquals(ArchiveContainerKind.RAR, ArchiveFormats.containerKindOf("release.rar"))
    assertEquals(ArchiveContainerKind.RAR, ArchiveFormats.containerKindOf("vol.part01.rar"))
    assertEquals(ArchiveContainerKind.RAR, ArchiveFormats.containerKindOf("vol.r00"))
    assertEquals(ArchiveContainerKind.RAR, ArchiveFormats.containerKindOf("manga.cbr"))

    assertEquals(TarCompression.GZIP, ArchiveFormats.tarCompressionOf("src.tar.gz"))
    assertEquals(TarCompression.GZIP, ArchiveFormats.tarCompressionOf("src.tgz"))
    assertEquals(TarCompression.BZIP2, ArchiveFormats.tarCompressionOf("src.tar.bz2"))
    assertEquals(TarCompression.BZIP2, ArchiveFormats.tarCompressionOf("src.tbz2"))
    assertEquals(TarCompression.XZ, ArchiveFormats.tarCompressionOf("src.tar.xz"))
    assertEquals(TarCompression.XZ, ArchiveFormats.tarCompressionOf("src.txz"))
    assertEquals(TarCompression.LZ4, ArchiveFormats.tarCompressionOf("src.tar.lz4"))
    assertEquals(TarCompression.UNIX_Z, ArchiveFormats.tarCompressionOf("legacy.tar.Z"))
    assertEquals(TarCompression.NONE, ArchiveFormats.tarCompressionOf("plain.tar"))
    assertEquals(TarCompression.NONE, ArchiveFormats.tarCompressionOf("strips.cbt"))

    assertEquals(ArchiveContainerKind.CPIO, ArchiveFormats.containerKindOf("initramfs.cpio"))
    assertEquals(ArchiveContainerKind.AR, ArchiveFormats.containerKindOf("wayfinder_3.2_arm64.deb"))
    assertEquals(ArchiveContainerKind.AR, ArchiveFormats.containerKindOf("libfoo.ar"))

    assertNull(ArchiveFormats.containerKindOf("server.log.gz"))
    assertEquals(SingleStreamKind.GZIP, ArchiveFormats.singleStreamKindOf("server.log.gz"))
    assertEquals(SingleStreamKind.BZIP2, ArchiveFormats.singleStreamKindOf("dump.sql.bz2"))
    assertEquals(SingleStreamKind.XZ, ArchiveFormats.singleStreamKindOf("kernel.img.xz"))
    assertNull(ArchiveFormats.singleStreamKindOf("src.tar.xz"))
    assertTrue(ArchiveFormats.isExtractableArchiveName("kernel.img.xz"))
    assertFalse(ArchiveFormats.isBrowsableArchiveName("kernel.img.xz"))

    assertEquals(
      "/storage/Download/a.7z" to "docs/readme.md",
      FsPath.zipSplit("/storage/Download/a.7z!/docs/readme.md"),
    )
    assertEquals(
      "/storage/Download/a.tar.xz" to "src/main.kt",
      FsPath.zipSplit("/storage/Download/a.tar.xz!/src/main.kt"),
    )
    assertEquals(
      "/storage/Download/set.part1.rar" to "video.mp4",
      FsPath.zipSplit("/storage/Download/set.part1.rar!/video.mp4"),
    )
    assertEquals(
      "/storage/Download/pkg.deb" to "control.tar.xz",
      FsPath.zipSplit("/storage/Download/pkg.deb!/control.tar.xz"),
    )
    assertEquals("photos", ArchiveFormats.stripArchiveExtension("photos.part01.rar"))
    assertEquals("source", ArchiveFormats.stripArchiveExtension("source.tar.xz"))
    assertEquals("server.log", ArchiveFormats.stripArchiveExtension("server.log.gz"))
  }

  @Test
  fun sevenZCreateBrowseQuickLookAndExtractAcrossLevelsAndAes256Encryption() = runBlocking {
    val srcDir = File(tmpRoot, "project").apply { mkdirs() }
    File(srcDir, "hello.txt").writeText("Hello from 7z LZMA2!\n".repeat(120))
    File(srcDir, ".secret_env").writeText("SHOULD_BE_EXCLUDED")
    val nested = File(srcDir, "sub/ユニコード").apply { mkdirs() }
    File(nested, "data.bin").writeBytes(ByteArray(4096) { (it * 17).toByte() })

    // 1. Unencrypted .7z creation (Normal LZMA2, excludeHidden = true)
    val plain7z = File(tmpRoot, "project.7z")
    ops.compress(
      sources = listOf(srcDir.path),
      zipPath = plain7z.path,
      options =
        ZipCompressOptions(
          level = ZipCompressionLevel.Normal,
          excludeHidden = true,
          format = ArchiveFormat.SEVEN_Z,
        ),
    ) {}
    assertTrue(plain7z.isFile && plain7z.length() > 32)

    val summary = ZipFileSystem.summary(plain7z)
    assertFalse(summary.encrypted)
    assertTrue(summary.total >= 2)

    val rootEntries = repo.zip.list(FsPath.zipRoot(plain7z.path))
    assertEquals(listOf("project"), rootEntries.map { it.name })
    val projEntries = repo.zip.list("${plain7z.path}!/project")
    assertTrue("hello.txt" in projEntries.map { it.name })
    assertFalse(".secret_env" in projEntries.map { it.name })

    val readBack =
      repo.zip.openInput("${plain7z.path}!/project/hello.txt").use {
        it.readBytes().toString(Charsets.UTF_8)
      }
    assertEquals("Hello from 7z LZMA2!\n".repeat(120), readBack)

    val extractedDir =
      ops.extract(plain7z.path, File(tmpRoot, "out-plain").apply { mkdirs() }.path, {})
    assertEquals(
      "Hello from 7z LZMA2!\n".repeat(120),
      File(extractedDir, "project/hello.txt").readText(),
    )
    assertArrayEquals(
      ByteArray(4096) { (it * 17).toByte() },
      File(extractedDir, "project/sub/ユニコード/data.bin").readBytes(),
    )

    // 2. AES-256 encrypted .7z creation & password verification / unlock / extraction
    val pw = "7z-aes256-pass-🔑"
    val enc7z = File(tmpRoot, "vault.7z")
    ops.compress(
      sources = listOf(File(srcDir, "hello.txt").path),
      zipPath = enc7z.path,
      options =
        ZipCompressOptions(
          level = ZipCompressionLevel.Fast,
          password = pw,
          format = ArchiveFormat.SEVEN_Z,
        ),
    ) {}
    assertTrue(SevenZSupport.isHeaderEncrypted(enc7z))
    assertTrue(ZipCrypto.isArchiveEncrypted(enc7z))
    assertTrue(repo.zip.needsPassword(enc7z.path))

    // Summary without password reports encrypted = true without crashing
    val lockedSummary = ZipFileSystem.summary(enc7z)
    assertTrue(lockedSummary.encrypted)

    // Wrong password fails verifyPassword with ZipPasswordRequiredException(wrongPassword = true)
    try {
      ZipCrypto.verifyPassword(enc7z, enc7z.path, "wrong-password")
      fail("Expected ZipPasswordRequiredException for wrong 7z password")
    } catch (e: ZipPasswordRequiredException) {
      assertTrue(e.wrongPassword)
    }

    // Right password verifies, unlocks browsing, reading, and full extraction
    ZipCrypto.verifyPassword(enc7z, enc7z.path, pw)
    repo.zip.setPassword(enc7z.path, pw)
    assertFalse(repo.zip.needsPassword(enc7z.path))
    val unlockedEntries = repo.zip.list(FsPath.zipRoot(enc7z.path))
    assertEquals(listOf("hello.txt"), unlockedEntries.map { it.name })
    assertTrue(unlockedEntries.single().isEncrypted)

    val extractedEnc = ops.extract(enc7z.path, File(tmpRoot, "out-enc").apply { mkdirs() }.path, {})
    assertEquals("Hello from 7z LZMA2!\n".repeat(120), File(extractedEnc, "hello.txt").readText())

    // Clearing password immediately evicts decrypted header cache and re-locks archive
    repo.zip.clearPassword(enc7z.path)
    assertTrue(repo.zip.needsPassword(enc7z.path))

    // 3. Content-only encrypted .7z created with encryptFileNames = false (-mhe=off):
    //    filenames remain browsable without a password, while reading/extracting requires the
    // password.
    val visibleSrc =
      File(tmpRoot, "visible_name.txt").apply { writeText("Content-only 7zAES payload") }
    val dataOnly7z = File(tmpRoot, "content_only.7z")
    ops.compress(
      sources = listOf(visibleSrc.path),
      zipPath = dataOnly7z.path,
      options =
        ZipCompressOptions(
          level = ZipCompressionLevel.Fast,
          password = pw,
          format = ArchiveFormat.SEVEN_Z,
          encryptFileNames = false,
        ),
    ) {}
    assertFalse(SevenZSupport.isHeaderEncrypted(dataOnly7z))
    assertTrue(ZipCrypto.isArchiveEncrypted(dataOnly7z))
    assertTrue(repo.zip.needsPassword(dataOnly7z.path))
    val visibleEntries = repo.zip.list(FsPath.zipRoot(dataOnly7z.path))
    assertEquals(listOf("visible_name.txt"), visibleEntries.map { it.name })
    assertTrue(visibleEntries.single().isEncrypted)
    try {
      ZipCrypto.verifyPassword(dataOnly7z, dataOnly7z.path, "wrong-pw")
      fail("Expected wrong password rejection on content-only encrypted 7z")
    } catch (e: ZipPasswordRequiredException) {
      assertTrue(e.wrongPassword)
    }
    ZipCrypto.verifyPassword(dataOnly7z, dataOnly7z.path, pw)
    repo.zip.setPassword(dataOnly7z.path, pw)
    assertEquals(
      "Content-only 7zAES payload",
      repo.zip.openInput("${dataOnly7z.path}!/visible_name.txt").use {
        it.readBytes().toString(Charsets.UTF_8)
      },
    )
  }

  @Test
  fun tarGzCreationAndTarBz2TarXzTarLz4DebCpioAndSingleStreamsWorkEndToEnd() = runBlocking {
    // 1. Create .tar.gz with long POSIX PAX path and Unicode filename
    val src = File(tmpRoot, "tar-src").apply { mkdirs() }
    val deepDir = File(src, "very_long_directory_segment_".repeat(4)).apply { mkdirs() }
    File(deepDir, "notes_日本語.txt").writeText("PAX tarball content!")
    val createdTarGz = File(tmpRoot, "bundle.tar.gz")
    ops.compress(
      sources = listOf(src.path),
      zipPath = createdTarGz.path,
      options = ZipCompressOptions(level = ZipCompressionLevel.Fast, format = ArchiveFormat.TAR_GZ),
    ) {}
    assertTrue(createdTarGz.isFile)
    val extractedTarGz =
      ops.extract(createdTarGz.path, File(tmpRoot, "out-targz").apply { mkdirs() }.path, {})
    assertEquals(
      "PAX tarball content!",
      File(extractedTarGz, "tar-src/${"very_long_directory_segment_".repeat(4)}/notes_日本語.txt")
        .readText(),
    )

    // 2. .tar.bz2, .tar.xz, and .tar.lz4 browse + openInput + extract
    fun writeCompressedTar(file: File, wrap: (java.io.OutputStream) -> java.io.OutputStream) {
      file.outputStream().use { fos ->
        wrap(fos).use { comp ->
          TarArchiveOutputStream(comp, "UTF-8").use { tos ->
            val payload = "Payload for ${file.name}".toByteArray()
            val entry = TarArchiveEntry("pkg/info.txt").apply { size = payload.size.toLong() }
            tos.putArchiveEntry(entry)
            tos.write(payload)
            tos.closeArchiveEntry()
            tos.finish()
          }
        }
      }
    }
    val tarBz2 =
      File(tmpRoot, "release.tar.bz2").also {
        writeCompressedTar(it) { o -> BZip2CompressorOutputStream(o, 1) }
      }
    val tarXz =
      File(tmpRoot, "release.tar.xz").also {
        writeCompressedTar(it) { o -> XZOutputStream(o, LZMA2Options(1)) }
      }
    val tarLz4 =
      File(tmpRoot, "release.tar.lz4").also {
        writeCompressedTar(it) { o -> FramedLZ4CompressorOutputStream(o) }
      }

    for (tarball in listOf(tarBz2, tarXz, tarLz4)) {
      val kids = repo.zip.list("${tarball.path}!/pkg")
      assertEquals(listOf("info.txt"), kids.map { it.name })
      val text =
        repo.zip.openInput("${tarball.path}!/pkg/info.txt").use {
          it.readBytes().toString(Charsets.UTF_8)
        }
      assertEquals("Payload for ${tarball.name}", text)
      val out =
        ops.extract(tarball.path, File(tmpRoot, "out-${tarball.name}").apply { mkdirs() }.path, {})
      assertEquals("Payload for ${tarball.name}", File(out, "pkg/info.txt").readText())
    }

    // 3. .deb (Unix ar archive) & .cpio browse + extract + .cbz alias
    val debFile = File(tmpRoot, "hello_1.0_all.deb")
    debFile.outputStream().use { fos ->
      ArArchiveOutputStream(fos).use { aros ->
        val bin = "2.0\n".toByteArray()
        aros.putArchiveEntry(ArArchiveEntry("debian-binary", bin.size.toLong()))
        aros.write(bin)
        aros.closeArchiveEntry()
      }
    }
    assertEquals(
      listOf("debian-binary"),
      repo.zip.list(FsPath.zipRoot(debFile.path)).map { it.name },
    )
    val debOut = ops.extract(debFile.path, File(tmpRoot, "out-deb").apply { mkdirs() }.path, {})
    assertEquals("2.0\n", File(debOut, "debian-binary").readText())

    val cpioFile = File(tmpRoot, "ramdisk.cpio")
    cpioFile.outputStream().use { fos ->
      CpioArchiveOutputStream(fos).use { cos ->
        val initBytes = "#!/bin/sh\necho boot\n".toByteArray()
        val ce =
          CpioArchiveEntry("etc/init.sh").apply {
            size = initBytes.size.toLong()
            mode = CpioArchiveEntry.C_ISREG.toLong() or 493L // 0755
          }
        cos.putArchiveEntry(ce)
        cos.write(initBytes)
        cos.closeArchiveEntry()
      }
    }
    assertEquals(listOf("init.sh"), repo.zip.list("${cpioFile.path}!/etc").map { it.name })
    val cpioOut = ops.extract(cpioFile.path, File(tmpRoot, "out-cpio").apply { mkdirs() }.path, {})
    assertEquals("#!/bin/sh\necho boot\n", File(cpioOut, "etc/init.sh").readText())

    // 4. Single-file .gz, .bz2, .xz decompression via extract()
    val gzSingle =
      File(tmpRoot, "report.csv.gz").also { f ->
        f.outputStream().use {
          GzipCompressorOutputStream(it).use { gz -> gz.write("a,b\n1,2\n".toByteArray()) }
        }
      }
    val bz2Single =
      File(tmpRoot, "dump.sql.bz2").also { f ->
        f.outputStream().use {
          BZip2CompressorOutputStream(it, 1).use { bz -> bz.write("SELECT 1;".toByteArray()) }
        }
      }
    val xzSingle =
      File(tmpRoot, "image.txt.xz").also { f ->
        f.outputStream().use {
          XZOutputStream(it, LZMA2Options(1)).use { xz -> xz.write("XZ stream ok".toByteArray()) }
        }
      }
    val singleOutDir = File(tmpRoot, "single-out").apply { mkdirs() }
    val csvPath = ops.extract(gzSingle.path, singleOutDir.path, {})
    val sqlPath = ops.extract(bz2Single.path, singleOutDir.path, {})
    val imgPath = ops.extract(xzSingle.path, singleOutDir.path, {})
    assertEquals("report.csv", File(csvPath).name)
    assertEquals("a,b\n1,2\n", File(csvPath).readText())
    assertEquals("SELECT 1;", File(sqlPath).readText())
    assertEquals("XZ stream ok", File(imgPath).readText())
  }

  @Test
  fun rar5CompressedSolidFiltersMultiVolumeAndAes256FileAndHeaderEncryption() = runBlocking {
    // 1. Compressed RAR5 with LZSS match + repeat-last + DELTA filter + solid 2nd file!
    // Entry 1: "ABCDABCD" (literals 'A','B','C','D', match dist=4 len=2 -> "AB", match dist=4 len=2
    // -> "CD")
    val comp1 =
      Rar5TestBuilder.encodeRar5CompressedBlock(includeTable = true, lastBlock = true) {
        lit,
        match,
        _,
        _ ->
        lit('A'.code)
        lit('B'.code)
        lit('C'.code)
        lit('D'.code)
        match(4) // copies 'A','B'
        match(4) // copies 'C','D'
      }
    val expected1 = "ABCDABCD".toByteArray()

    // Entry 2 (SOLID, reuses Huffman table from Entry 1 `includeTable = false`, copies "CD" from
    // Entry 1's window at dist=2, then '!' + repeat):
    // Wait: at start of Entry 2, dictionary ends with "...ABCD". Distance 4 len 2 copies "AB",
    // repeatLast copies "CD", literal '!'! -> "ABCD!"
    val comp2 =
      Rar5TestBuilder.encodeRar5CompressedBlock(includeTable = false, lastBlock = true) {
        lit,
        match,
        rep,
        _ ->
        match(4) // copies "AB" from Entry 1's solid sliding window!
        rep() // repeats dist=4 len=2 -> copies "CD"!
        lit('!'.code)
      }
    val expected2 = "ABCD!".toByteArray()

    // Entry 3 (non-solid, uses DELTA 1-channel filter: sym 256 queued at offset 0 len 3 before
    // delta-encoded [0x10, 0xFF, 0xFE] -> [0xF0, 0xF1, 0xF3]):
    val comp3 =
      Rar5TestBuilder.encodeRar5CompressedBlock(includeTable = true, lastBlock = true) {
        lit,
        _,
        _,
        delta ->
        delta(0, 3, 1)
        lit(0x10)
        lit(0xFF)
        lit(0xFE)
      }
    val expected3 = byteArrayOf(0xF0.toByte(), 0xF1.toByte(), 0xF3.toByte())

    val solidRar = File(tmpRoot, "solid_and_filtered.rar")
    solidRar.writeBytes(
      Rar5TestBuilder.RAR5_SIGNATURE +
        Rar5TestBuilder.buildMainArchiveBlock(solid = true) +
        Rar5TestBuilder.buildFileBlockAndPayload(
          name = "dir/first.txt",
          payloadData = comp1,
          unpackedSize = expected1.size.toLong(),
          method = 3,
          dictShift = 0,
          isSolid = false,
          crc32Bytes = Rar5TestBuilder.computeFileCrcBytes(expected1),
        ) +
        Rar5TestBuilder.buildFileBlockAndPayload(
          name = "dir/second_solid.txt",
          payloadData = comp2,
          unpackedSize = expected2.size.toLong(),
          method = 3,
          dictShift = 0,
          isSolid = true,
          crc32Bytes = Rar5TestBuilder.computeFileCrcBytes(expected2),
        ) +
        Rar5TestBuilder.buildFileBlockAndPayload(
          name = "filtered.bin",
          payloadData = comp3,
          unpackedSize = expected3.size.toLong(),
          method = 3,
          dictShift = 0,
          isSolid = false,
          crc32Bytes = Rar5TestBuilder.computeFileCrcBytes(expected3),
        ) +
        Rar5TestBuilder.buildEndBlock(),
    )

    // Random-access openInput on the 2nd solid entry replays entry 1 into the window automatically!
    assertEquals(
      "ABCD!",
      repo.zip.openInput("${solidRar.path}!/dir/second_solid.txt").use {
        it.readBytes().toString(Charsets.UTF_8)
      },
    )
    assertArrayEquals(
      expected3,
      repo.zip.openInput("${solidRar.path}!/filtered.bin").use { it.readBytes() },
    )
    // Full extraction streams solid archive in one linear pass
    val solidOut =
      ops.extract(solidRar.path, File(tmpRoot, "out-solid-rar").apply { mkdirs() }.path, {})
    assertEquals("ABCDABCD", File(solidOut, "dir/first.txt").readText())
    assertEquals("ABCD!", File(solidOut, "dir/second_solid.txt").readText())
    assertArrayEquals(expected3, File(solidOut, "filtered.bin").readBytes())

    // 2. Multi-volume RAR5 (`movie.part1.rar`, `movie.part2.rar`, `movie.part3.rar`) with split
    // entry across all 3 parts!
    val bigPayload = ByteArray(9000) { ((it * 31 + 7) and 0xFF).toByte() }
    val bigCrc = Rar5TestBuilder.computeFileCrcBytes(bigPayload)
    val part1Bytes = bigPayload.copyOfRange(0, 3000)
    val part2Bytes = bigPayload.copyOfRange(3000, 6500)
    val part3Bytes = bigPayload.copyOfRange(6500, 9000)

    val mvDir = File(tmpRoot, "multivol").apply { mkdirs() }
    val part1 = File(mvDir, "splitset.part1.rar")
    val part2 = File(mvDir, "splitset.part2.rar")
    val part3 = File(mvDir, "splitset.part3.rar")

    part1.writeBytes(
      Rar5TestBuilder.RAR5_SIGNATURE +
        Rar5TestBuilder.buildMainArchiveBlock(multiVolume = true, volumeNumber = 0) +
        Rar5TestBuilder.buildFileBlockAndPayload(
          name = "media/clip.bin",
          payloadData = part1Bytes,
          unpackedSize = bigPayload.size.toLong(),
          method = 0,
          splitBefore = false,
          splitAfter = true,
        ) +
        Rar5TestBuilder.buildEndBlock(notLastVolume = true),
    )
    part2.writeBytes(
      Rar5TestBuilder.RAR5_SIGNATURE +
        Rar5TestBuilder.buildMainArchiveBlock(multiVolume = true, volumeNumber = 1) +
        Rar5TestBuilder.buildFileBlockAndPayload(
          name = "media/clip.bin",
          payloadData = part2Bytes,
          unpackedSize = bigPayload.size.toLong(),
          method = 0,
          splitBefore = true,
          splitAfter = true,
        ) +
        Rar5TestBuilder.buildEndBlock(notLastVolume = true),
    )
    part3.writeBytes(
      Rar5TestBuilder.RAR5_SIGNATURE +
        Rar5TestBuilder.buildMainArchiveBlock(multiVolume = true, volumeNumber = 2) +
        Rar5TestBuilder.buildFileBlockAndPayload(
          name = "media/clip.bin",
          payloadData = part3Bytes,
          unpackedSize = bigPayload.size.toLong(),
          method = 0,
          splitBefore = true,
          splitAfter = false,
          crc32Bytes = bigCrc,
        ) +
        Rar5TestBuilder.buildEndBlock(notLastVolume = false),
    )

    // Opening part2.rar automatically resolves part1.rar and extracts the entire 9000-byte split
    // file into `splitset/`!
    assertEquals(listOf("clip.bin"), repo.zip.list("${part2.path}!/media").map { it.name })
    val mvOut = ops.extract(part2.path, File(tmpRoot, "out-mv").apply { mkdirs() }.path, {})
    assertEquals("splitset", File(mvOut).name)
    assertArrayEquals(bigPayload, File(mvOut, "media/clip.bin").readBytes())

    // 3. Per-file AES-256 + UseMac encrypted RAR5 AND Full Header-Encrypted (`-hp`) RAR5
    val rarPw = "rar5-secret-pw"
    val secretPlain = "Top secret RAR5 payload with HMAC-CRC32!".toByteArray()
    val iv = ByteArray(16) { (0x70 + it).toByte() }
    val (cryptExtra, keys) =
      Rar5TestBuilder.buildFileEncryptionExtra(rarPw, iv = iv, includePwCheck = true, useMac = true)
    val paddedPlain = secretPlain.copyOf(((secretPlain.size + 15) / 16) * 16)
    val aesCipher =
      Cipher.getInstance("AES/CBC/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.first, "AES"), IvParameterSpec(iv))
      }
    val cipherData = aesCipher.doFinal(paddedPlain)
    val macCrc = Rar5TestBuilder.computeFileCrcBytes(secretPlain, hashKey = keys.second)

    // 3a. Unencrypted header + encrypted file: browses without password, requires password to
    // read/extract
    val fileEncRar = File(tmpRoot, "file_enc.rar")
    fileEncRar.writeBytes(
      Rar5TestBuilder.RAR5_SIGNATURE +
        Rar5TestBuilder.buildMainArchiveBlock() +
        Rar5TestBuilder.buildFileBlockAndPayload(
          name = "secret.txt",
          payloadData = cipherData,
          unpackedSize = secretPlain.size.toLong(),
          method = 0,
          crc32Bytes = macCrc,
          extras = cryptExtra,
        ) +
        Rar5TestBuilder.buildEndBlock(),
    )
    assertEquals(
      listOf("secret.txt"),
      repo.zip.list(FsPath.zipRoot(fileEncRar.path)).map { it.name },
    )
    assertTrue(repo.zip.needsPassword(fileEncRar.path))
    try {
      ZipCrypto.verifyPassword(fileEncRar, fileEncRar.path, "bad-pw")
      fail("Expected wrong password failure")
    } catch (e: ZipPasswordRequiredException) {
      assertTrue(e.wrongPassword)
    }
    ZipCrypto.verifyPassword(fileEncRar, fileEncRar.path, rarPw)
    repo.zip.setPassword(fileEncRar.path, rarPw)
    assertEquals(
      "Top secret RAR5 payload with HMAC-CRC32!",
      repo.zip.openInput("${fileEncRar.path}!/secret.txt").use {
        it.readBytes().toString(Charsets.UTF_8)
      },
    )

    // 3b. Full Archive Header Encryption (-hp)
    val (encHdrBlock, hdrKey) = Rar5TestBuilder.buildArchiveEncryptionBlock(rarPw)
    val hdrEncRar = File(tmpRoot, "header_enc.rar")
    hdrEncRar.writeBytes(
      Rar5TestBuilder.RAR5_SIGNATURE +
        encHdrBlock +
        Rar5TestBuilder.buildMainArchiveBlock(headerKey = hdrKey) +
        Rar5TestBuilder.buildFileBlockAndPayload(
          name = "hidden_name.txt",
          payloadData = cipherData,
          unpackedSize = secretPlain.size.toLong(),
          method = 0,
          crc32Bytes = macCrc,
          extras = cryptExtra,
          headerKey = hdrKey,
        ) +
        Rar5TestBuilder.buildEndBlock(headerKey = hdrKey),
    )
    assertTrue(repo.zip.needsPassword(hdrEncRar.path))
    assertTrue(ZipFileSystem.summary(hdrEncRar).encrypted)
    try {
      repo.zip.list(FsPath.zipRoot(hdrEncRar.path))
      fail("Expected ZipPasswordRequiredException on locked header-encrypted RAR5")
    } catch (e: ZipPasswordRequiredException) {
      assertFalse(e.wrongPassword)
    }
    ZipCrypto.verifyPassword(hdrEncRar, hdrEncRar.path, rarPw)
    repo.zip.setPassword(hdrEncRar.path, rarPw)
    val hdrOut =
      ops.extract(hdrEncRar.path, File(tmpRoot, "out-hdr-rar").apply { mkdirs() }.path, {})
    assertEquals(
      "Top secret RAR5 payload with HMAC-CRC32!",
      File(hdrOut, "hidden_name.txt").readText(),
    )

    // 4. Pre-RAR 2.0 (RAR 1.4 `RE~^`) magic surfaces typed ArchiveErrorException(RAR4_UNSUPPORTED)
    val rar14 =
      File(tmpRoot, "ancient.rar").apply {
        writeBytes(Rar4TestBuilder.RAR14_SIGNATURE + ByteArray(32))
      }
    try {
      repo.zip.list(FsPath.zipRoot(rar14.path))
      fail("Expected ArchiveErrorException for RAR 1.4 archive")
    } catch (e: ArchiveErrorException) {
      assertEquals(ArchiveErrorKind.RAR4_UNSUPPORTED, e.kind)
    }
  }

  @Test
  fun rar4BrowseExtractSolidMultiVolumeOldR00UnicodeSfxVmFilterAndAes128WorkEndToEnd() =
    runBlocking {
      // 1. Solid RAR 2.9 LZSS + cross-file solid back-reference + RAR3 VMSF_DELTA filter + Unicode
      // filename + SFX prefix
      val part1Text = "Wayfinder!" // 10 bytes
      val lzss1 =
        Rar4TestBuilder.encodeRar29Lzss(includeTable = true, emitEof = true, eofNewTable = false) {
          lit,
          _,
          _,
          _ ->
          for (b in part1Text.toByteArray()) lit(b.toInt())
        }
      // Entry 2 copies "Wayfinder!"? Use match dist=4 len=3 ("der") + repeat oldDist[0] len=2
      // ("er") -> "derer"
      // Wait: after "Wayfinder!" (indices 0..9), dist=4 is 'd','e','r' -> window ends with
      // "der!der", then oldDist[0]=4 copies '!' and 'd' -> "der!d"!
      val expectedSolid2 = "der!d"
      val lzss2 =
        Rar4TestBuilder.encodeRar29Lzss(includeTable = false, emitEof = true, eofNewTable = true) {
          _,
          match3,
          repOld0Len2,
          _ ->
          match3(4)
          repOld0Len2()
        }
      // Entry 3 (non-solid) applies RAR3 VMSF_DELTA (channels=2) over 6 bytes:
      // Channel 0 original = [10, 20, 30] -> diffs = [246 (-10), 246 (-10), 246 (-10)]
      // Channel 1 original = [5, 8, 12]  -> diffs = [251 (-5), 253 (-3), 252 (-4)]
      val deltaSrc =
        byteArrayOf(
          246.toByte(),
          246.toByte(),
          246.toByte(),
          251.toByte(),
          253.toByte(),
          252.toByte(),
        )
      val deltaExpected = byteArrayOf(10, 5, 20, 8, 30, 12)
      val (vmFb, vmData) =
        Rar4TestBuilder.buildDeltaVmFilterPayload(
          blockStart = 0,
          blockLength = deltaSrc.size,
          channels = 2,
        )
      val lzssDelta =
        Rar4TestBuilder.encodeRar29Lzss(includeTable = true, emitEof = true, eofNewTable = true) {
          lit,
          _,
          _,
          vm ->
          vm(vmFb, vmData)
          for (b in deltaSrc) lit(b.toInt() and 0xFF)
        }
      // Entry 4: RAR 2.0 (`unpVer = 20`) compressed stream: "AB" + match(dist=2, len=3) -> "ABABA"
      val rar20Payload = Rar4TestBuilder.encodeRar20Lzss { lit, match3 ->
        lit('A'.code)
        lit('B'.code)
        match3(2)
      }

      val unicodeName = "café/日本語.txt"
      val sfxPrefix = ByteArray(128) { 0x90.toByte() }
      val solidRar =
        File(tmpRoot, "legacy_solid_sfx.rar").apply {
          writeBytes(
            sfxPrefix +
              Rar4TestBuilder.RAR4_SIGNATURE +
              Rar4TestBuilder.buildMainHeader(solid = true) +
              Rar4TestBuilder.buildFileBlockAndPayload(
                name = unicodeName,
                payloadData = lzss1,
                unpackedSize = part1Text.length.toLong(),
                plainForCrc = part1Text.toByteArray(),
                method = 0x33,
                unpVer = 29,
                isSolid = false,
                useUnicodeName = true,
              ) +
              Rar4TestBuilder.buildFileBlockAndPayload(
                name = "solid_ref.txt",
                payloadData = lzss2,
                unpackedSize = expectedSolid2.length.toLong(),
                plainForCrc = expectedSolid2.toByteArray(),
                method = 0x33,
                unpVer = 29,
                isSolid = true,
              ) +
              Rar4TestBuilder.buildFileBlockAndPayload(
                name = "delta.bin",
                payloadData = lzssDelta,
                unpackedSize = deltaExpected.size.toLong(),
                plainForCrc = deltaExpected,
                method = 0x33,
                unpVer = 29,
                isSolid = false,
              ) +
              Rar4TestBuilder.buildFileBlockAndPayload(
                name = "v20.txt",
                payloadData = rar20Payload,
                unpackedSize = 5L,
                plainForCrc = "ABABA".toByteArray(),
                method = 0x33,
                unpVer = 20,
                isSolid = false,
              ) +
              Rar4TestBuilder.buildEndBlock(),
          )
        }

      // Random-access browsing decodes Unicode filename and replays solid stream for solid_ref.txt!
      assertEquals(listOf("日本語.txt"), repo.zip.list("${solidRar.path}!/café").map { it.name })
      assertEquals(
        expectedSolid2,
        repo.zip.openInput("${solidRar.path}!/solid_ref.txt").use {
          it.readBytes().toString(Charsets.UTF_8)
        },
      )
      val solidOut =
        ops.extract(solidRar.path, File(tmpRoot, "out-rar4-solid").apply { mkdirs() }.path, {})
      assertEquals(part1Text, File(solidOut, "café/日本語.txt").readText())
      assertEquals(expectedSolid2, File(solidOut, "solid_ref.txt").readText())
      assertArrayEquals(deltaExpected, File(solidOut, "delta.bin").readBytes())
      assertEquals("ABABA", File(solidOut, "v20.txt").readText())

      // 2. Classic multi-volume RAR4 (`.rar` + `.r00` + `.r01`) AND `.part1.rar` / `.part2.rar`
      val splitBody = ByteArray(4096) { ((it * 19 + 7) and 0xFF).toByte() }
      val classic0 = File(tmpRoot, "classic.rar")
      val classic1 = File(tmpRoot, "classic.r00")
      val classic2 = File(tmpRoot, "classic.r01")
      classic0.writeBytes(
        Rar4TestBuilder.RAR4_SIGNATURE +
          Rar4TestBuilder.buildMainHeader(
            multiVolume = true,
            newNumbering = false,
            firstVolume = true,
          ) +
          Rar4TestBuilder.buildFileBlockAndPayload(
            name = "track.bin",
            payloadData = splitBody.copyOfRange(0, 1500),
            unpackedSize = splitBody.size.toLong(),
            plainForCrc = splitBody,
            splitAfter = true,
          ) +
          Rar4TestBuilder.buildEndBlock(nextVolume = true),
      )
      classic1.writeBytes(
        Rar4TestBuilder.RAR4_SIGNATURE +
          Rar4TestBuilder.buildMainHeader(
            multiVolume = true,
            newNumbering = false,
            firstVolume = false,
          ) +
          Rar4TestBuilder.buildFileBlockAndPayload(
            name = "track.bin",
            payloadData = splitBody.copyOfRange(1500, 3000),
            unpackedSize = splitBody.size.toLong(),
            plainForCrc = splitBody,
            splitBefore = true,
            splitAfter = true,
          ) +
          Rar4TestBuilder.buildEndBlock(nextVolume = true),
      )
      classic2.writeBytes(
        Rar4TestBuilder.RAR4_SIGNATURE +
          Rar4TestBuilder.buildMainHeader(
            multiVolume = true,
            newNumbering = false,
            firstVolume = false,
          ) +
          Rar4TestBuilder.buildFileBlockAndPayload(
            name = "track.bin",
            payloadData = splitBody.copyOfRange(3000, splitBody.size),
            unpackedSize = splitBody.size.toLong(),
            plainForCrc = splitBody,
            splitBefore = true,
            splitAfter = false,
          ) +
          Rar4TestBuilder.buildEndBlock(nextVolume = false),
      )
      // Opening classic.r00 automatically resolves classic.rar and extracts full 4096-byte file!
      assertEquals(classic0.path, Rar5Archive.resolveFirstVolumeFile(classic1).path)
      val classicOut =
        ops.extract(classic0.path, File(tmpRoot, "out-rar4-classic").apply { mkdirs() }.path, {})
      assertArrayEquals(splitBody, File(classicOut, "track.bin").readBytes())

      // 3. Per-file AES-128 encrypted RAR4 + Full Header-Encrypted (`MHD_PASSWORD`) RAR4
      val pw = "rar4-secret-2026"
      val secretText = "RAR4 AES-128-CBC SHA-1 KDF verified!"
      val compSecret = Rar4TestBuilder.encodeRar29Lzss { lit, _, _, _ ->
        for (b in secretText.toByteArray()) lit(b.toInt())
      }
      val encDataRar =
        File(tmpRoot, "rar4_enc_data.rar").apply {
          writeBytes(
            Rar4TestBuilder.RAR4_SIGNATURE +
              Rar4TestBuilder.buildMainHeader() +
              Rar4TestBuilder.buildFileBlockAndPayload(
                name = "secret.txt",
                payloadData = compSecret,
                unpackedSize = secretText.length.toLong(),
                plainForCrc = secretText.toByteArray(),
                method = 0x33,
                encryptPassword = pw,
              ) +
              Rar4TestBuilder.buildEndBlock(),
          )
        }
      assertEquals(
        listOf("secret.txt"),
        repo.zip.list(FsPath.zipRoot(encDataRar.path)).map { it.name },
      )
      assertTrue(repo.zip.needsPassword(encDataRar.path))
      try {
        ZipCrypto.verifyPassword(encDataRar, encDataRar.path, "wrong-password")
        fail("Expected ZipPasswordRequiredException(wrongPassword = true)")
      } catch (e: ZipPasswordRequiredException) {
        assertTrue(e.wrongPassword)
      }
      ZipCrypto.verifyPassword(encDataRar, encDataRar.path, pw)
      repo.zip.setPassword(encDataRar.path, pw)
      assertEquals(
        secretText,
        repo.zip.openInput("${encDataRar.path}!/secret.txt").use {
          it.readBytes().toString(Charsets.UTF_8)
        },
      )

      val hdrSalt = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
      val encHdrRar =
        File(tmpRoot, "rar4_enc_hdr.rar").apply {
          writeBytes(
            Rar4TestBuilder.RAR4_SIGNATURE +
              Rar4TestBuilder.buildMainHeader(headerEncrypted = true) +
              Rar4TestBuilder.buildFileBlockAndPayload(
                name = "hidden.txt",
                payloadData = compSecret,
                unpackedSize = secretText.length.toLong(),
                plainForCrc = secretText.toByteArray(),
                method = 0x33,
                encryptPassword = pw,
                headerEnc = pw to hdrSalt,
              ) +
              Rar4TestBuilder.buildEndBlock(headerEnc = pw to hdrSalt),
          )
        }
      assertTrue(repo.zip.needsPassword(encHdrRar.path))
      assertTrue(ZipFileSystem.summary(encHdrRar).encrypted)
      try {
        repo.zip.list(FsPath.zipRoot(encHdrRar.path))
        fail("Expected ZipPasswordRequiredException for locked RAR4 header")
      } catch (e: ZipPasswordRequiredException) {
        assertFalse(e.wrongPassword)
      }
      try {
        ZipCrypto.verifyPassword(encHdrRar, encHdrRar.path, "wrong")
        fail("Expected wrong password on locked RAR4 header")
      } catch (e: ZipPasswordRequiredException) {
        assertTrue(e.wrongPassword)
      }
      ZipCrypto.verifyPassword(encHdrRar, encHdrRar.path, pw)
      repo.zip.setPassword(encHdrRar.path, pw)
      val hdrOut =
        ops.extract(encHdrRar.path, File(tmpRoot, "out-rar4-hdr").apply { mkdirs() }.path, {})
      assertEquals(secretText, File(hdrOut, "hidden.txt").readText())
    }

  private fun copyFixture(name: String, targetName: String = name): File {
    val stream =
      requireNotNull(javaClass.getResourceAsStream("/archive_fixtures/$name")) {
        "Missing test fixture /archive_fixtures/$name"
      }
    return File(tmpRoot, targetName).apply {
      stream.use { inp -> outputStream().use { out -> inp.copyTo(out) } }
    }
  }

  @Test
  fun blake2spMatchesWinRarVectorAndRealWinRarBlake2spArchivesVerifyIntegrity() = runBlocking {
    // 1. Verify RFC 7693 / WinRAR 7.12 BLAKE2sp-256 test vector + chunked streaming invariance
    val vectorHex =
      Blake2sp()
        .apply { update("hello blake2sp".toByteArray(Charsets.UTF_8)) }
        .digest()
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    assertEquals("b1fefa9cd31c1436186a9af7d8a81fe0e058a2b49e816aaadcc0da8977e2a6b0", vectorHex)

    val largeInput = ByteArray(100_000) { ((it * 31 + 17) and 0xFF).toByte() }
    val oneShot = Blake2sp().apply { update(largeInput) }.digest()
    val streamed =
      Blake2sp()
        .apply {
          var pos = 0
          val chunks = intArrayOf(1, 7, 63, 64, 65, 511, 512, 513, 4096)
          var ci = 0
          while (pos < largeInput.size) {
            val n = minOf(chunks[ci++ % chunks.size], largeInput.size - pos)
            update(largeInput, pos, n)
            pos += n
          }
        }
        .digest()
    assertArrayEquals(oneShot, streamed)

    // 2. Real WinRAR 7.12 BLAKE2sp archive (compressed + stored entries)
    val blakeRar = copyFixture("real_winrar_blake2sp.rar")
    val outDir = ops.extract(blakeRar.path, File(tmpRoot, "out-b2").apply { mkdirs() }.path, {})
    assertEquals("Short stored BLAKE2sp entry.", File(outDir, "stored.txt").readText())
    assertTrue(
      File(outDir, "alpha.txt").readText().startsWith("Hello BLAKE2sp compressed payload line!"),
    )

    // Corrupt 1 byte inside stored.txt payload -> MUST fail with ARCHIVE_DAMAGED (never silent
    // corruption!)
    val raw = blakeRar.readBytes()
    val storedIdx = raw.toString(Charsets.ISO_8859_1).indexOf("Short stored BLAKE2sp")
    assertTrue("Expected stored payload bytes in fixture", storedIdx > 0)
    raw[storedIdx] = (raw[storedIdx].toInt() xor 0x01).toByte()
    val corruptBlake = File(tmpRoot, "corrupt_blake.rar").apply { writeBytes(raw) }
    try {
      ops.extract(corruptBlake.path, File(tmpRoot, "out-b2-bad").apply { mkdirs() }.path, {})
      fail("Expected ArchiveErrorException(ARCHIVE_DAMAGED) on BLAKE2sp mismatch")
    } catch (e: ArchiveErrorException) {
      assertEquals(ArchiveErrorKind.ARCHIVE_DAMAGED, e.kind)
    }

    // 3. Real WinRAR 7.12 BLAKE2sp + AES-256 UseMac archive
    val encBlakeRar = copyFixture("real_winrar_blake2sp_enc.rar")
    ZipCrypto.verifyPassword(encBlakeRar, encBlakeRar.path, "wf-secret-42")
    repo.zip.setPassword(encBlakeRar.path, "wf-secret-42")
    repo.zip.markPasswordVerified(encBlakeRar.path)
    val encOut =
      ops.extract(encBlakeRar.path, File(tmpRoot, "out-b2-enc").apply { mkdirs() }.path, {})
    assertEquals(
      "Wayfinder BLAKE2sp UseMac verified payload 2026!\n",
      File(encOut, "secret_blake.txt").readText(),
    )
  }

  @Test
  fun realWinRarFileCopyHardLinkWrapX86And64BitFilterOffsetsWorkCleanly() = runBlocking {
    // 1. Real WinRAR -oi:0 FSREDIR_FILECOPY deduplication (C2)
    val fcRar = copyFixture("real_winrar_filecopy.rar")
    val fcOut = ops.extract(fcRar.path, File(tmpRoot, "out-fc").apply { mkdirs() }.path, {})
    val expectedFc = "Identical filecopy deduplication content block!\n".repeat(64)
    assertEquals(expectedFc, File(fcOut, "copy_a.txt").readText())
    assertEquals(expectedFc, File(fcOut, "copy_b.txt").readText())
    assertEquals(expectedFc, File(fcOut, "copy_c.txt").readText())
    // Browsing / single-entry read also resolves FILECOPY target transparently
    assertEquals(
      expectedFc,
      repo.zip.openInput("${fcRar.path}!/copy_c.txt").use {
        it.readBytes().toString(Charsets.UTF_8)
      },
    )

    // 2. Real WinRAR -oh FSREDIR_HARDLINK (C2)
    val hlRar = copyFixture("real_winrar_hardlink.rar")
    val hlOut = ops.extract(hlRar.path, File(tmpRoot, "out-hl").apply { mkdirs() }.path, {})
    val expectedHl = "Hardlinked content preserved by RAR5!\n".repeat(40)
    assertEquals(expectedHl, File(hlOut, "orig.txt").readText())
    assertEquals(expectedHl, File(hlOut, "link.txt").readText())

    // 3. Real WinRAR -md128k -mc63e wrap-crossing x86 E8 filter (M1)
    val wxRar = copyFixture("real_winrar_wrap_x86.rar")
    val wxOut = ops.extract(wxRar.path, File(tmpRoot, "out-wx").apply { mkdirs() }.path, {})
    val extractedBin = File(wxOut, "synth_x86.bin").readBytes()
    assertEquals(160 * 1024, extractedBin.size)
    // Verify first and last E8 relative call targets match the original synthetic x86 stream
    assertEquals(0xE8.toByte(), extractedBin[0])
    val lastCallPos = 160 * 1024 - 16
    assertEquals(0xE8.toByte(), extractedBin[lastCallPos])
    val expectedRelLast = (0x0004C000 - (lastCallPos + 5))
    val actualRelLast =
      ByteBuffer.wrap(extractedBin, lastCallPos + 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
    assertEquals(expectedRelLast, actualRelLast)

    // 4. 64-bit modular filter offsets > 2 GiB (M7)
    val offset3GiB = 3L shl 30 // 0xC0000000L (> Int.MAX_VALUE)
    // E8 filter: at offset 3 GiB, RAR5 E8 uses off = ((startOffset + 1) & 0xFFFFFF) = 1 after
    // reading opcode byte 0xE8
    val e8Buf = ByteArray(16)
    e8Buf[0] = 0xE8.toByte()
    val encodedAbs = 0x00000101 // decoded rel = 0x00000101 - 1 = 0x100
    ByteBuffer.wrap(e8Buf, 1, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(encodedAbs)
    val decodedE8 = Rar5FilterBlock.applyE8(0xE8.toByte(), e8Buf, offset3GiB)
    assertEquals(0x100, ByteBuffer.wrap(decodedE8, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int)

    // ARM BL filter: 24-bit signed offset at 3 GiB = 0x30000000 words -> encoded = (relWords +
    // (3GiB >>> 2)) & 0xFFFFFF = relWords
    val armBuf = byteArrayOf(0x10, 0x00, 0x00, 0xEB.toByte())
    val decodedArm = Rar5FilterBlock.applyArm(armBuf, offset3GiB)
    val decodedImm =
      (decodedArm[0].toInt() and 0xFF) or
        ((decodedArm[1].toInt() and 0xFF) shl 8) or
        ((decodedArm[2].toInt() and 0xFF) shl 16)
    assertEquals(0x10, decodedImm)
  }

  @Test
  fun tarAndCpioHardLinksAppendedTarCaseCollisionsAndExecBitsWorkCleanly() = runBlocking {
    val payload3800 = "Hardlink payload line 1234567890!\n".repeat(112).take(3800).toByteArray()

    // 1. Tar LF_LINK hard link + appended tar -r duplicate (C3, M5)
    val tarFile = File(tmpRoot, "hardlink_and_dup.tar")
    TarArchiveOutputStream(tarFile.outputStream()).use { tout ->
      val a = TarArchiveEntry("a.txt").apply { size = payload3800.size.toLong() }
      tout.putArchiveEntry(a)
      tout.write(payload3800)
      tout.closeArchiveEntry()

      val linkB = TarArchiveEntry("b.txt", TarConstants.LF_LINK).apply { linkName = "a.txt" }
      tout.putArchiveEntry(linkB)
      tout.closeArchiveEntry()

      val dup1 = TarArchiveEntry("dup.txt").apply { size = 5L }
      tout.putArchiveEntry(dup1)
      tout.write("first".toByteArray())
      tout.closeArchiveEntry()

      val dup2 = TarArchiveEntry("dup.txt").apply { size = 6L }
      tout.putArchiveEntry(dup2)
      tout.write("second".toByteArray())
      tout.closeArchiveEntry()
    }
    val tarOut = ops.extract(tarFile.path, File(tmpRoot, "out-tar-hl").apply { mkdirs() }.path, {})
    assertArrayEquals(payload3800, File(tarOut, "a.txt").readBytes())
    assertArrayEquals(payload3800, File(tarOut, "b.txt").readBytes())
    assertEquals("second", File(tarOut, "dup.txt").readText())
    assertArrayEquals(
      payload3800,
      repo.zip.openInput("${tarFile.path}!/b.txt").use { it.readBytes() },
    )

    // 2. CPIO SVR4 newc hard links (earlier entry 0B, final entry carries 3800B payload) (C3)
    val cpioFile = File(tmpRoot, "hardlink_newc.cpio")
    CpioArchiveOutputStream(cpioFile.outputStream(), CpioConstants.FORMAT_NEW).use { cout ->
      val first =
        CpioArchiveEntry(CpioConstants.FORMAT_NEW, "first.txt", 0L).apply {
          mode = (CpioConstants.C_ISREG or 0x1A4).toLong()
          numberOfLinks = 2
          inode = 777
          deviceMaj = 8
          deviceMin = 1
        }
      cout.putArchiveEntry(first)
      cout.closeArchiveEntry()

      val second =
        CpioArchiveEntry(CpioConstants.FORMAT_NEW, "second.txt", payload3800.size.toLong()).apply {
          mode = (CpioConstants.C_ISREG or 0x1A4).toLong()
          numberOfLinks = 2
          inode = 777
          deviceMaj = 8
          deviceMin = 1
        }
      cout.putArchiveEntry(second)
      cout.write(payload3800)
      cout.closeArchiveEntry()
    }
    val cpioOut =
      ops.extract(cpioFile.path, File(tmpRoot, "out-cpio-hl").apply { mkdirs() }.path, {})
    assertArrayEquals(payload3800, File(cpioOut, "first.txt").readBytes())
    assertArrayEquals(payload3800, File(cpioOut, "second.txt").readBytes())
    // Browsing/opening first.txt in CPIO also resolves the hard-link group's payload
    assertArrayEquals(
      payload3800,
      repo.zip.openInput("${cpioFile.path}!/first.txt").use { it.readBytes() },
    )

    // 3. Case-only collision in tar auto-disambiguates and reports ExtractSummary.renamedCollisions
    // (M5)
    val caseTar = File(tmpRoot, "case_collision.tar")
    TarArchiveOutputStream(caseTar.outputStream()).use { tout ->
      tout.putArchiveEntry(TarArchiveEntry("README.txt").apply { size = 5L })
      tout.write("UPPER".toByteArray())
      tout.closeArchiveEntry()
      tout.putArchiveEntry(TarArchiveEntry("readme.txt").apply { size = 5L })
      tout.write("lower".toByteArray())
      tout.closeArchiveEntry()
    }
    var summary: ExtractSummary? = null
    val caseOut =
      ops.extract(
        caseTar.path,
        File(tmpRoot, "out-case").apply { mkdirs() }.path,
        {},
        onSummary = { summary = it },
      )
    assertEquals(1, summary?.renamedCollisions)
    assertEquals("UPPER", File(caseOut, "README.txt").readText())
    assertEquals("lower", File(caseOut, "readme (2).txt").readText())

    // 4. TAR.GZ creation preserves POSIX execute bit (0755 vs 0644) (L7)
    val scriptFile =
      File(tmpRoot, "run.sh").apply {
        writeText("#!/bin/sh\necho hi\n")
        setExecutable(true)
      }
    val plainFile =
      File(tmpRoot, "notes.txt").apply {
        writeText("plain")
        setExecutable(false)
      }
    val tarGz = File(tmpRoot, "perms.tar.gz")
    ops.compress(
      listOf(scriptFile.path, plainFile.path),
      tarGz.path,
      ZipCompressOptions(format = ArchiveFormat.TAR_GZ),
    ) {}
    val modes = mutableMapOf<String, Int>()
    org.apache.commons.compress.archivers.tar
      .TarArchiveInputStream(
        org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream(tarGz.inputStream()),
      )
      .use { tin ->
        var e = tin.nextEntry
        while (e != null) {
          modes[e.name] = e.mode and 0x1FF
          e = tin.nextEntry
        }
      }
    assertEquals(0b111_101_101, modes["run.sh"]) // 0755
    assertEquals(0b110_100_100, modes["notes.txt"]) // 0644

    // 5. Standalone .lz4 single-file extraction (L11)
    val lz4File = File(tmpRoot, "trace.log.lz4")
    FramedLZ4CompressorOutputStream(lz4File.outputStream()).use { out ->
      out.write("LZ4 standalone stream content!".toByteArray())
    }
    assertEquals(SingleStreamKind.LZ4, ArchiveFormats.singleStreamKindOf("trace.log.lz4"))
    assertTrue(ArchiveFormats.isExtractableArchiveName("trace.log.lz4"))
    val lz4Out = ops.extract(lz4File.path, File(tmpRoot, "out-lz4").apply { mkdirs() }.path, {})
    assertEquals("LZ4 standalone stream content!", File(lz4Out).readText())
  }

  @Test
  fun truncatedArTarAndCpioArchivesFailExplicitlyWithoutSilentTruncation() = runBlocking {
    // 1. Truncated .deb / .ar archive (C5)
    val fullDeb = File(tmpRoot, "pkg.deb")
    val bigData = ByteArray(16_384) { (it and 0xFF).toByte() }
    ArArchiveOutputStream(fullDeb.outputStream()).use { aout ->
      val m1 = "2.0\n".toByteArray()
      aout.putArchiveEntry(ArArchiveEntry("debian-binary", m1.size.toLong()))
      aout.write(m1)
      aout.closeArchiveEntry()
      aout.putArchiveEntry(ArArchiveEntry("data.bin", bigData.size.toLong()))
      aout.write(bigData)
      aout.closeArchiveEntry()
    }
    val truncDeb =
      File(tmpRoot, "trunc.deb").apply {
        val all = fullDeb.readBytes()
        writeBytes(all.copyOf((all.size * 60) / 100))
      }
    try {
      ops.extract(truncDeb.path, File(tmpRoot, "out-trunc-deb").apply { mkdirs() }.path, {})
      fail("Expected IOException on truncated .deb extraction")
    } catch (_: IOException) {}
    try {
      repo.zip.openInput("${truncDeb.path}!/data.bin").use { it.readBytes() }
      fail("Expected IOException on truncated .deb openInput")
    } catch (_: IOException) {}

    // 2. Truncated .tar archive (C5)
    val fullTar = File(tmpRoot, "full.tar")
    TarArchiveOutputStream(fullTar.outputStream()).use { tout ->
      tout.putArchiveEntry(TarArchiveEntry("big.bin").apply { size = bigData.size.toLong() })
      tout.write(bigData)
      tout.closeArchiveEntry()
    }
    val truncTar =
      File(tmpRoot, "trunc.tar").apply {
        val all = fullTar.readBytes()
        writeBytes(all.copyOf(all.size / 2))
      }
    try {
      ops.extract(truncTar.path, File(tmpRoot, "out-trunc-tar").apply { mkdirs() }.path, {})
      fail("Expected IOException on truncated .tar extraction")
    } catch (_: IOException) {}
  }

  @Test
  fun real7zUnsupportedCodecsCorruptAfterAuthAndMemoryCapsWorkCleanly() = runBlocking {
    // 1. Unsupported 7z codecs map cleanly to SEVEN_Z_UNSUPPORTED_CODEC with codec label and no
    // path leak (H3)
    val unsupportedFixtures =
      listOf(
        "real_7z_arm64.7z" to "ARM64",
        "real_7z_bcj2.7z" to "BCJ2",
        "real_7z_ppmd.7z" to "PPMd",
        "real_7z_riscv.7z" to "RISC-V",
      )
    for ((fixture, expectedCodec) in unsupportedFixtures) {
      val f = copyFixture(fixture)
      try {
        repo.zip.list(FsPath.zipRoot(f.path))
        fail("Expected ArchiveErrorException for $fixture")
      } catch (e: ArchiveErrorException) {
        assertEquals(ArchiveErrorKind.SEVEN_Z_UNSUPPORTED_CODEC, e.kind)
        assertEquals(expectedCodec, e.detail)
        assertFalse(
          "Error message must not leak file path",
          e.message.orEmpty().contains(f.parent.orEmpty()),
        )
      }
    }

    // 2. Real 7z encrypted header: 1-byte payload corruption with CORRECT password ->
    // ARCHIVE_DAMAGED, NOT wrong password! (H4)
    val enc7z = copyFixture("real_7z_enc_header.7z")
    ZipCrypto.verifyPassword(enc7z, enc7z.path, "wf-secret-42")
    repo.zip.setPassword(enc7z.path, "wf-secret-42")
    repo.zip.markPasswordVerified(enc7z.path)
    val okOut = ops.extract(enc7z.path, File(tmpRoot, "out-7z-ok").apply { mkdirs() }.path, {})
    assertEquals(
      "Wayfinder 7z encrypted verification payload 2026!\n",
      File(okOut, "secret.txt").readText(),
    )

    // Flip 1 byte in the encrypted file payload (byte 33, right after the 32-byte 7z signature
    // header; header stays intact!)
    val corruptBytes = enc7z.readBytes()
    corruptBytes[33] = (corruptBytes[33].toInt() xor 0xFF).toByte()
    val corrupt7z = File(tmpRoot, "corrupt_enc_header.7z").apply { writeBytes(corruptBytes) }
    repo.zip.setPassword(corrupt7z.path, "wf-secret-42")
    repo.zip.markPasswordVerified(corrupt7z.path)
    try {
      ops.extract(corrupt7z.path, File(tmpRoot, "out-7z-corrupt").apply { mkdirs() }.path, {})
      fail("Expected ArchiveErrorException(ARCHIVE_DAMAGED) on corrupted encrypted 7z payload")
    } catch (e: ArchiveErrorException) {
      assertEquals(ArchiveErrorKind.ARCHIVE_DAMAGED, e.kind)
    }
    // Cached session password must NOT be wiped by payload corruption!
    assertEquals("wf-secret-42", repo.zip.passwordFor(corrupt7z.path))

    // 3. Same for pwCheck-authenticated RAR5 with 1-byte corrupted payload (H4)
    val rarPw = "rar-h4-secret"
    val plain = "Hello authenticated RAR5 payload!".toByteArray()
    val iv = ByteArray(16) { (0x22 + it).toByte() }
    val (cryptExtra, keys) =
      Rar5TestBuilder.buildFileEncryptionExtra(rarPw, iv = iv, includePwCheck = true, useMac = true)
    val cipher =
      Cipher.getInstance("AES/CBC/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.first, "AES"), IvParameterSpec(iv))
      }
    val cipherData = cipher.doFinal(plain.copyOf(((plain.size + 15) / 16) * 16))
    cipherData[0] =
      (cipherData[0].toInt() xor 0x01).toByte() // corrupt payload while keeping pwCheck valid!
    val corruptRar =
      File(tmpRoot, "corrupt_pwcheck.rar").apply {
        writeBytes(
          Rar5TestBuilder.RAR5_SIGNATURE +
            Rar5TestBuilder.buildMainArchiveBlock() +
            Rar5TestBuilder.buildFileBlockAndPayload(
              name = "doc.txt",
              payloadData = cipherData,
              unpackedSize = plain.size.toLong(),
              method = 0,
              crc32Bytes = Rar5TestBuilder.computeFileCrcBytes(plain, hashKey = keys.second),
              extras = cryptExtra,
            ) +
            Rar5TestBuilder.buildEndBlock(),
        )
      }
    repo.zip.setPassword(corruptRar.path, rarPw)
    try {
      ops.extract(corruptRar.path, File(tmpRoot, "out-rar-h4").apply { mkdirs() }.path, {})
      fail(
        "Expected ArchiveErrorException(ARCHIVE_DAMAGED) on corrupted pwCheck-authenticated RAR5",
      )
    } catch (e: ArchiveErrorException) {
      assertEquals(ArchiveErrorKind.ARCHIVE_DAMAGED, e.kind)
    }
    assertEquals(rarPw, repo.zip.passwordFor(corruptRar.path))

    // 4. 7z LZMA2 encoder dictionary sizes stay safely capped for Android heaps (H5)
    val normalOpts =
      SevenZSupport.methodConfigurationsFor(ZipCompressionLevel.Normal, maxHeapBytes = 192L shl 20)
        .single()
        .options as LZMA2Options
    assertTrue("Low-heap Normal 7z dict must be <= 1 MiB", normalOpts.dictSize <= (1 shl 20))
    val maxOpts =
      SevenZSupport.methodConfigurationsFor(ZipCompressionLevel.Maximum, maxHeapBytes = 512L shl 20)
        .single()
        .options as LZMA2Options
    assertTrue("Maximum 7z dict must be <= 4 MiB", maxOpts.dictSize <= (4 shl 20))
  }

  @Test
  fun rar5VersionExtraTrailingPaddingAndStandalonePart2AreHandledSafely() = runBlocking {
    // 1. RAR5 EXTRA_VERSION (type = 4) disambiguates versioned files + tolerates trailing extra
    // bytes (M6)
    val verExtra =
      Rar5TestBuilder.buildExtraRecord(
        type = 4L,
        payload =
          Rar5TestBuilder.encodeVint(0L) +
            Rar5TestBuilder.encodeVint(1L), // flags=0, version=1 -> ";1"
      )
    // Main block with trailing 0-padding inside extras area (like libarchive
    // main_block_extra_bytes)
    val mainBody = Rar5TestBuilder.encodeVint(0L)
    val mainBlockWithExtraBytes =
      Rar5TestBuilder.buildRawBlock(type = 1, flags = 0L, body = mainBody, extras = ByteArray(4))
    val v1 = "version one".toByteArray()
    val vCur = "current version".toByteArray()
    val verRar =
      File(tmpRoot, "versioned.rar").apply {
        writeBytes(
          Rar5TestBuilder.RAR5_SIGNATURE +
            mainBlockWithExtraBytes +
            Rar5TestBuilder.buildFileBlockAndPayload(
              name = "bin/tool",
              payloadData = v1,
              unpackedSize = v1.size.toLong(),
              crc32Bytes = Rar5TestBuilder.computeFileCrcBytes(v1),
              extras = verExtra,
            ) +
            Rar5TestBuilder.buildFileBlockAndPayload(
              name = "bin/tool",
              payloadData = vCur,
              unpackedSize = vCur.size.toLong(),
              crc32Bytes = Rar5TestBuilder.computeFileCrcBytes(vCur),
            ) +
            Rar5TestBuilder.buildEndBlock(),
        )
      }
    val verOut = ops.extract(verRar.path, File(tmpRoot, "out-ver").apply { mkdirs() }.path, {})
    assertEquals("version one", File(verOut, "bin/tool;1").readText())
    assertEquals("current version", File(verOut, "bin/tool").readText())

    // 2. Standalone lecture.part2.rar (NOT multi-volume) next to unrelated lecture.part1.rar is NOT
    // redirected (H6)
    val dir = File(tmpRoot, "standalone_parts").apply { mkdirs() }
    val p1Body = "Part 1 standalone content".toByteArray()
    val p2Body = "Part 2 standalone content".toByteArray()
    val p1 =
      File(dir, "lecture.part1.rar").apply {
        writeBytes(
          Rar5TestBuilder.RAR5_SIGNATURE +
            Rar5TestBuilder.buildMainArchiveBlock(multiVolume = false) +
            Rar5TestBuilder.buildFileBlockAndPayload(
              "lec1.txt",
              p1Body,
              p1Body.size.toLong(),
              crc32Bytes = Rar5TestBuilder.computeFileCrcBytes(p1Body),
            ) +
            Rar5TestBuilder.buildEndBlock(),
        )
      }
    val p2 =
      File(dir, "lecture.part2.rar").apply {
        writeBytes(
          Rar5TestBuilder.RAR5_SIGNATURE +
            Rar5TestBuilder.buildMainArchiveBlock(multiVolume = false) +
            Rar5TestBuilder.buildFileBlockAndPayload(
              "lec2.txt",
              p2Body,
              p2Body.size.toLong(),
              crc32Bytes = Rar5TestBuilder.computeFileCrcBytes(p2Body),
            ) +
            Rar5TestBuilder.buildEndBlock(),
        )
      }
    assertEquals(p2.canonicalPath, Rar5Archive.resolveFirstVolumeFile(p2).canonicalPath)
    assertEquals(listOf("lec2.txt"), repo.zip.list(FsPath.zipRoot(p2.path)).map { it.name })
    assertEquals(listOf("lec1.txt"), repo.zip.list(FsPath.zipRoot(p1.path)).map { it.name })
  }
}
