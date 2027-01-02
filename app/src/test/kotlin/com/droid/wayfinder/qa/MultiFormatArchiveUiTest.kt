// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.Rar4TestBuilder
import com.droid.wayfinder.data.Rar5TestBuilder
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.Dialog
import com.droid.wayfinder.ui.UiEvent
import com.droid.wayfinder.ui.theme.WayfinderTheme
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class MultiFormatArchiveUiTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
  private var h: VmHarness? = null

  @Before
  fun setUp() {
    MainActivity.hasAccessOverride = { true }
  }

  @After
  fun tearDown() {
    MainActivity.hasAccessOverride = null
    h?.close()
  }

  private fun launch(setup: VmHarness.() -> Unit): VmHarness {
    val harness = VmHarness().also { h = it }
    harness.setup()
    harness.settle()
    rule.setContent { WayfinderTheme(false) { AppRoot(harness.vm) } }
    idle(harness)
    return harness
  }

  private fun idle(harness: VmHarness) {
    rule.waitForIdle()
    harness.settle()
    rule.waitForIdle()
  }

  private fun field(label: String) = rule.onNode(hasSetTextAction() and hasText(label))

  private fun dialogField() = rule.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))

  private fun dialogButton(label: String) =
    rule.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))

  @Test
  fun compressDialogCreatesEncrypted7zAndBrowsingPromptsUnlocksAndOpensEntry() {
    val pw = "7z-ui-secret"
    val harness = launch {
      file("docs/guide.txt", "7-Zip UI end-to-end test body")
      navigate(root.path)
      select("docs")
    }

    harness.vm.requestCompress()
    idle(harness)

    // Default chip is ZIP; switch to 7z and expand Advanced options to set AES-256 password.
    rule.onNodeWithText("ZIP").assertIsSelected()
    rule.onNodeWithText("7z").performClick()
    idle(harness)
    rule.onNodeWithText("Compress to 7z").assertIsDisplayed()
    rule.onNodeWithText(".7z").assertIsDisplayed()

    rule.onNodeWithText("Advanced options").performClick()
    idle(harness)
    // Encrypt file names checkbox is only shown once a password is entered for 7z
    rule.onNodeWithText("Encrypt file names").assertDoesNotExist()
    field("Password (optional)").performScrollTo().performTextInput(pw)
    idle(harness)
    rule.onNodeWithText("Encrypted with AES-256 (including filenames).").assertExists()
    rule.onNodeWithText("Encrypt file names").performScrollTo().assertIsOn()
    field("Confirm password").performScrollTo().performTextInput(pw)
    idle(harness)
    // When the expanded 7z Compress dialog overflows and displays a scrollbar, the scrollbar must
    // sit
    // in the dialog's outer right margin rather than overlapping the text fields.
    val scrollbarBounds =
      rule.onNodeWithTag("wayfinder_scrollbar_track_compressDialog").getUnclippedBoundsInRoot()
    val pwFieldBounds = field("Password (optional)").getUnclippedBoundsInRoot()
    assertTrue(
      "Scrollbar track (${scrollbarBounds.left}) must sit to the right of text field (${pwFieldBounds.right})",
      scrollbarBounds.left >= pwFieldBounds.right,
    )

    dialogButton("Compress").assertIsEnabled().performClick()
    val archive7z = File(harness.root, "docs.7z")
    harness.until(what = "created docs.7z") { archive7z.isFile && harness.s.ops.isEmpty() }
    idle(harness)
    assertNull(harness.s.dialog)

    // Navigating into header-encrypted docs.7z immediately prompts ZipPasswordDialog.
    harness.vm.browseArchive(archive7z.path)
    harness.until(what = "7z password dialog") { harness.s.dialog is Dialog.ZipPassword }
    idle(harness)
    rule.onNodeWithText("“docs.7z” is password-protected.").assertIsDisplayed()

    // Wrong password shows inline error; right password unlocks and loads folder tree.
    dialogField().performTextInput("wrong")
    dialogButton("Unlock").performClick()
    harness.until(what = "wrong password error") {
      (harness.s.dialog as? Dialog.ZipPassword)?.error != null
    }
    idle(harness)

    dialogField().performTextReplacement(pw)
    dialogButton("Unlock").performClick()
    harness.until(what = "unlocked 7z root listing") {
      harness.s.dialog == null && harness.names() == listOf("docs")
    }
    idle(harness)

    // Navigate into docs/ inside docs.7z! and open guide.txt
    harness.vm.open(harness.s.active.entries.single())
    harness.until(what = "docs subfolder in 7z") { harness.names() == listOf("guide.txt") }
    idle(harness)

    harness.events.clear()
    harness.vm.open(harness.s.active.entries.single())
    harness.until(what = "OpenFile for guide.txt") {
      harness.events.filterIsInstance<UiEvent.OpenFile>().any { it.path.endsWith("guide.txt") }
    }
    val opened =
      harness.events.filterIsInstance<UiEvent.OpenFile>().first { it.path.endsWith("guide.txt") }
    assertEquals("7-Zip UI end-to-end test body", File(opened.path).readText())

    // Now create a second password-protected .7z with "Encrypt file names" unchecked:
    // browsing succeeds without a password, while opening the file prompts to unlock.
    harness.vm.navigate(harness.root.path)
    harness.until(what = "back in root") {
      harness.s.active.path == harness.root.path &&
        !harness.s.active.loading &&
        "docs" in harness.names()
    }
    harness.select("docs")
    idle(harness)

    harness.vm.requestCompress()
    idle(harness)
    dialogField().performTextReplacement("docs_visible")
    rule.onNodeWithText("7z").performClick()
    idle(harness)
    rule.onNodeWithText("Advanced options").performClick()
    idle(harness)
    field("Password (optional)").performScrollTo().performTextInput(pw)
    idle(harness)
    field("Confirm password").performScrollTo().performTextInput(pw)
    idle(harness)
    rule.onNodeWithText("Encrypt file names").performScrollTo().assertIsOn().performClick()
    idle(harness)
    rule.onNodeWithText("Encrypt file names").assertIsOff()
    rule.onNodeWithText("Encrypted with AES-256. Filenames remain visible.").assertExists()

    dialogButton("Compress").assertIsEnabled().performClick()
    val visible7z = File(harness.root, "docs_visible.7z")
    harness.until(what = "created docs_visible.7z") { visible7z.isFile && harness.s.ops.isEmpty() }
    idle(harness)

    // Browsing docs_visible.7z lists folders and filenames without prompting for a password!
    harness.vm.browseArchive(visible7z.path)
    harness.until(what = "browsed visible 7z root") {
      harness.s.dialog == null && harness.names() == listOf("docs")
    }
    idle(harness)
    harness.vm.open(harness.s.active.entries.single())
    harness.until(what = "browsed visible 7z docs") {
      harness.s.dialog == null && harness.names() == listOf("guide.txt")
    }
    idle(harness)

    // Opening guide.txt inside docs_visible.7z prompts for the password and unlocks cleanly!
    harness.events.clear()
    harness.vm.open(harness.s.active.entries.single())
    harness.until(what = "password dialog on opening encrypted 7z entry") {
      harness.s.dialog is Dialog.ZipPassword
    }
    idle(harness)
    dialogField().performTextInput(pw)
    dialogButton("Unlock").performClick()
    harness.until(what = "OpenFile for guide.txt from visible 7z") {
      harness.events.filterIsInstance<UiEvent.OpenFile>().any { it.path.endsWith("guide.txt") }
    }
    val openedVisible =
      harness.events.filterIsInstance<UiEvent.OpenFile>().first { it.path.endsWith("guide.txt") }
    assertEquals("7-Zip UI end-to-end test body", File(openedVisible.path).readText())
  }

  @Test
  fun compressDialogTarGzHidesPasswordAndRar5AndSingleXzExtractFromUiSelection() {
    val harness = launch {
      file("notes/todo.txt", "ship tar.gz and rar5")
      // Also drop a RAR5 archive and a standalone .xz file into root
      val rarBody = "RAR5 from UI".toByteArray()
      File(root, "pack.rar")
        .writeBytes(
          Rar5TestBuilder.RAR5_SIGNATURE +
            Rar5TestBuilder.buildMainArchiveBlock() +
            Rar5TestBuilder.buildFileBlockAndPayload(
              name = "hello_rar.txt",
              payloadData = rarBody,
              unpackedSize = rarBody.size.toLong(),
              crc32Bytes = Rar5TestBuilder.computeFileCrcBytes(rarBody),
            ) +
            Rar5TestBuilder.buildEndBlock(),
        )
      File(root, "single.txt.xz").outputStream().use { fos ->
        XZOutputStream(fos, LZMA2Options(1)).use { xz ->
          xz.write("Decompressed single XZ".toByteArray())
        }
      }
      navigate(root.path)
      select("notes")
    }

    // 1. Compress to TAR.GZ: password input is omitted
    harness.vm.requestCompress()
    idle(harness)
    rule.onNodeWithText("TAR.GZ").performClick()
    idle(harness)
    rule.onNodeWithText("Compress to TAR.GZ").assertIsDisplayed()
    rule.onNodeWithText(".tar.gz").assertIsDisplayed()

    rule.onNodeWithText("Advanced options").performClick()
    idle(harness)
    rule.onNodeWithText("Password (optional)").assertDoesNotExist()
    dialogButton("Compress").assertIsEnabled().performClick()

    val tarGz = File(harness.root, "notes.tar.gz")
    harness.until(what = "created notes.tar.gz") { tarGz.isFile && harness.s.ops.isEmpty() }
    idle(harness)

    // 2. Select pack.rar and single.txt.xz and extract both via extractSelection()
    harness.select("pack.rar", "single.txt.xz")
    idle(harness)
    harness.vm.extractSelection()
    harness.until(what = "extracted pack/ and single.txt") {
      File(harness.root, "pack/hello_rar.txt").isFile &&
        File(harness.root, "single.txt").isFile &&
        harness.s.ops.isEmpty()
    }
    assertEquals("RAR5 from UI", File(harness.root, "pack/hello_rar.txt").readText())
    assertEquals("Decompressed single XZ", File(harness.root, "single.txt").readText())

    // 3. Manifest resolves ACTION_VIEW for standard archives (.7z, .rar, .tar.xz, .tar.bz2, .cpio)
    //    and deliberately does NOT claim comic/document/package containers (.cbr, .cbz, .epub,
    // .deb, .jar) (H2)
    val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
    val supportedMimes =
      listOf(
        "content://downloads/a.7z" to "application/x-7z-compressed",
        "content://downloads/b.rar" to "application/vnd.rar",
        "content://downloads/c.tar.xz" to "application/x-xz-compressed-tar",
        "content://downloads/d.tar.bz2" to "application/x-bzip-compressed-tar",
        "content://downloads/f.cpio" to "application/x-cpio",
      )
    for ((uriStr, mime) in supportedMimes) {
      val resolved =
        ctx.packageManager.queryIntentActivities(
          Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uriStr), mime),
          0,
        )
      assertTrue(
        "MainActivity must resolve ACTION_VIEW for $mime",
        resolved.any { it.activityInfo?.packageName == ctx.packageName },
      )
    }
    val excludedMimes =
      listOf(
        "content://downloads/comic.cbr" to "application/vnd.comicbook-rar",
        "content://downloads/comic.cbz" to "application/vnd.comicbook+zip",
        "content://downloads/book.epub" to "application/epub+zip",
        "content://downloads/e.deb" to "application/vnd.debian.binary-package",
        "content://downloads/lib.jar" to "application/java-archive",
      )
    for ((uriStr, mime) in excludedMimes) {
      val resolved =
        ctx.packageManager.queryIntentActivities(
          Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uriStr), mime),
          0,
        )
      assertFalse(
        "MainActivity must NOT claim ACTION_VIEW for $mime",
        resolved.any { it.activityInfo?.packageName == ctx.packageName },
      )
    }
  }

  @Test
  fun documentContainersOpenExternallyMultiVolumeRarDeduplicatesAndLocalizedErrorsSurface() {
    val harness = launch {
      // 1. Document containers (.epub, .cbz) that are valid ZIPs
      for (docName in listOf("book.epub", "comic.cbz")) {
        java.util.zip.ZipOutputStream(File(root, docName).outputStream()).use { zos ->
          zos.putNextEntry(java.util.zip.ZipEntry("chapter1.txt"))
          zos.write("Chapter 1".toByteArray())
          zos.closeEntry()
        }
      }
      // 2. Multi-volume RAR5 split across 3 parts
      val fullPayload = "Multi-volume deduplication check! ".repeat(20).toByteArray()
      val c1 = fullPayload.copyOfRange(0, 200)
      val c2 = fullPayload.copyOfRange(200, 400)
      val c3 = fullPayload.copyOfRange(400, fullPayload.size)
      val crc = Rar5TestBuilder.computeFileCrcBytes(fullPayload)
      File(root, "bundle.part1.rar")
        .writeBytes(
          Rar5TestBuilder.RAR5_SIGNATURE +
            Rar5TestBuilder.buildMainArchiveBlock(multiVolume = true, volumeNumber = 0) +
            Rar5TestBuilder.buildFileBlockAndPayload(
              "data.txt",
              c1,
              fullPayload.size.toLong(),
              splitAfter = true,
            ) +
            Rar5TestBuilder.buildEndBlock(notLastVolume = true),
        )
      File(root, "bundle.part2.rar")
        .writeBytes(
          Rar5TestBuilder.RAR5_SIGNATURE +
            Rar5TestBuilder.buildMainArchiveBlock(multiVolume = true, volumeNumber = 1) +
            Rar5TestBuilder.buildFileBlockAndPayload(
              "data.txt",
              c2,
              fullPayload.size.toLong(),
              splitBefore = true,
              splitAfter = true,
            ) +
            Rar5TestBuilder.buildEndBlock(notLastVolume = true),
        )
      File(root, "bundle.part3.rar")
        .writeBytes(
          Rar5TestBuilder.RAR5_SIGNATURE +
            Rar5TestBuilder.buildMainArchiveBlock(multiVolume = true, volumeNumber = 2) +
            Rar5TestBuilder.buildFileBlockAndPayload(
              "data.txt",
              c3,
              fullPayload.size.toLong(),
              splitBefore = true,
              crc32Bytes = crc,
            ) +
            Rar5TestBuilder.buildEndBlock(notLastVolume = false),
        )
      // 3. Ancient pre-RAR 2.0 (RAR 1.4) & unsupported 7z ARM64
      File(root, "ancient.rar").writeBytes(Rar4TestBuilder.RAR14_SIGNATURE + ByteArray(32))
      val arm64Bytes =
        requireNotNull(javaClass.getResourceAsStream("/archive_fixtures/real_7z_arm64.7z")).use {
          it.readBytes()
        }
      File(root, "arm64_app.7z").writeBytes(arm64Bytes)
      // 4. Archive with a symlink to verify skipped-link toast
      File(root, "with_link.rar")
        .writeBytes(
          Rar5TestBuilder.RAR5_SIGNATURE +
            Rar5TestBuilder.buildMainArchiveBlock() +
            Rar5TestBuilder.buildFileBlockAndPayload(
              "bad_link",
              "/etc/passwd".toByteArray(),
              11L,
              extras = Rar5TestBuilder.buildSymlinkRedirectExtra("/etc/passwd"),
            ) +
            Rar5TestBuilder.buildFileBlockAndPayload(
              "ok.txt",
              "ok".toByteArray(),
              2L,
              crc32Bytes = Rar5TestBuilder.computeFileCrcBytes("ok".toByteArray()),
            ) +
            Rar5TestBuilder.buildEndBlock(),
        )
      // 5. Existing .tar.gz file to verify extension stripping + remembered format in Compress
      // dialog
      File(root, "photos.tar.gz").writeBytes(ByteArray(16))
      navigate(root.path)
    }

    // H2: Double-clicking / opening book.epub emits UiEvent.OpenFile (default external app), NOT
    // archive browsing!
    val epubEntry = harness.s.active.entries.first { it.name == "book.epub" }
    assertTrue(harness.vm.isBrowsableArchive(epubEntry))
    assertFalse(harness.vm.isDirectBrowseArchive(epubEntry))
    harness.events.clear()
    harness.vm.open(epubEntry)
    harness.until(what = "OpenFile for book.epub") {
      harness.events.filterIsInstance<UiEvent.OpenFile>().any { it.path.endsWith("book.epub") }
    }
    assertFalse("Must stay in folder, not enter epub!", harness.s.active.path.contains("!"))

    // Context-menu "Browse archive" still browses book.epub inline!
    harness.vm.browseArchive(epubEntry.path)
    harness.until(what = "browsed epub contents") { harness.names() == listOf("chapter1.txt") }
    harness.vm.navigate(harness.root.path)
    harness.until(what = "back in root") {
      harness.s.active.path == harness.root.path &&
        !harness.s.active.loading &&
        "bundle.part1.rar" in harness.names()
    }
    idle(harness)

    // H6: Selecting all 3 parts of bundle.part1..3.rar and extracting creates ONLY ONE `bundle/`
    // folder!
    harness.select("bundle.part1.rar", "bundle.part2.rar", "bundle.part3.rar")
    idle(harness)
    harness.vm.extractSelection()
    harness.until(what = "deduplicated multi-volume extract") {
      File(harness.root, "bundle/data.txt").isFile && harness.s.ops.isEmpty()
    }
    assertFalse(
      "Must not create duplicate bundle (2) folder",
      File(harness.root, "bundle (2)").exists(),
    )
    assertEquals(
      "Multi-volume deduplication check! ".repeat(20),
      File(harness.root, "bundle/data.txt").readText(),
    )

    // C1 + L12: Browsing pre-RAR 2.0 (RAR 1.4) surfaces localized error_archive_rar4_unsupported
    harness.vm.browseArchive(File(harness.root, "ancient.rar").path)
    harness.until(what = "RAR 1.4 tab error") { harness.s.active.error != null }
    assertTrue(harness.s.active.error!!.message.contains("RAR 1.4/1.5"))

    // H3 + L12: Browsing ARM64 7z surfaces localized error_archive_7z_codec_unsupported naming
    // ARM64
    harness.vm.browseArchive(File(harness.root, "arm64_app.7z").path)
    harness.until(what = "ARM64 7z tab error") { harness.s.active.error != null }
    assertTrue(harness.s.active.error!!.message.contains("ARM64"))

    // C2/C3: Extracting archive with symlink surfaces skipped-link toast
    harness.vm.navigate(harness.root.path)
    harness.until(what = "root reloaded") {
      harness.s.active.path == harness.root.path &&
        !harness.s.active.loading &&
        "with_link.rar" in harness.names()
    }
    harness.select("with_link.rar")
    idle(harness)
    harness.events.clear()
    harness.vm.extractSelection()
    harness.until(what = "with_link extracted") {
      File(harness.root, "with_link/ok.txt").isFile && harness.s.ops.isEmpty()
    }
    val toasts = harness.events.filterIsInstance<UiEvent.Toast>().map { it.message }
    assertTrue(
      "Expected skipped-symlink toast, got: $toasts",
      toasts.any { it.contains("symbolic link", ignoreCase = true) },
    )

    // L6: Compressing photos.tar.gz strips full .tar.gz extension; switching to TAR.GZ shows inline
    // no-password note
    harness.select("photos.tar.gz")
    idle(harness)
    harness.vm.requestCompress()
    idle(harness)
    val dlg = harness.s.dialog as Dialog.Compress
    assertEquals("photos", dlg.suggested)
    rule.onNodeWithText("TAR.GZ").performClick()
    idle(harness)
    rule.onNodeWithText("Advanced options").performClick()
    idle(harness)
    rule.onNodeWithText("TAR.GZ archives don't support password encryption.").assertExists()
  }

  @Test
  fun legacyRar4HeaderEncryptedBrowseUnlockOpenAndGenericCompressLabelWork() {
    val pw = "rar4-ui-pass"
    val secretBody = "Legacy RAR4 unlocked from UI!"
    val compBody = Rar4TestBuilder.encodeRar29Lzss { lit, _, _, _ ->
      for (b in secretBody.toByteArray()) lit(b.toInt())
    }
    val hdrSalt = byteArrayOf(11, 22, 33, 44, 55, 66, 77, 88)

    val harness = launch {
      file("sample.txt", "compress label check")
      File(root, "legacy_vault.rar")
        .writeBytes(
          Rar4TestBuilder.RAR4_SIGNATURE +
            Rar4TestBuilder.buildMainHeader(headerEncrypted = true) +
            Rar4TestBuilder.buildFileBlockAndPayload(
              name = "inside/secret_rar4.txt",
              payloadData = compBody,
              unpackedSize = secretBody.length.toLong(),
              plainForCrc = secretBody.toByteArray(),
              method = 0x33,
              encryptPassword = pw,
              headerEnc = pw to hdrSalt,
            ) +
            Rar4TestBuilder.buildEndBlock(headerEnc = pw to hdrSalt),
        )
      navigate(root.path)
      select("sample.txt")
    }

    // Toolbar action uses generic "Compress" contentDescription (not "Compress to ZIP")
    rule.onNodeWithContentDescription("Compress").assertIsDisplayed()
    rule.onNodeWithContentDescription("Compress to ZIP").assertDoesNotExist()

    // Browsing header-encrypted legacy RAR4 prompts ZipPasswordDialog, rejects bad password, and
    // opens entry
    val rar4File = File(harness.root, "legacy_vault.rar")
    harness.vm.browseArchive(rar4File.path)
    harness.until(what = "RAR4 password dialog") { harness.s.dialog is Dialog.ZipPassword }
    idle(harness)
    rule.onNodeWithText("“legacy_vault.rar” is password-protected.").assertIsDisplayed()

    dialogField().performTextInput("wrong-pw")
    dialogButton("Unlock").performClick()
    harness.until(what = "wrong password error") {
      (harness.s.dialog as? Dialog.ZipPassword)?.error != null
    }
    idle(harness)

    dialogField().performTextReplacement(pw)
    dialogButton("Unlock").performClick()
    harness.until(what = "unlocked RAR4 root listing") {
      harness.s.dialog == null && harness.names() == listOf("inside")
    }
    idle(harness)

    harness.vm.open(harness.s.active.entries.single())
    harness.until(what = "inside folder in RAR4") { harness.names() == listOf("secret_rar4.txt") }
    idle(harness)

    harness.events.clear()
    harness.vm.open(harness.s.active.entries.single())
    harness.until(what = "OpenFile for secret_rar4.txt") {
      harness.events.filterIsInstance<UiEvent.OpenFile>().any {
        it.path.endsWith("secret_rar4.txt")
      }
    }
    val opened =
      harness.events.filterIsInstance<UiEvent.OpenFile>().first {
        it.path.endsWith("secret_rar4.txt")
      }
    assertEquals(secretBody, File(opened.path).readText())
  }
}
