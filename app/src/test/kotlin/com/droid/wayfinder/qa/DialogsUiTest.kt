// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.app.DownloadManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.data.ConnectConfig
import com.droid.wayfinder.data.Protocol
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.Dialog
import com.droid.wayfinder.ui.UiEvent
import com.droid.wayfinder.ui.paletteCommands
import com.droid.wayfinder.ui.theme.WayfinderTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** Dialog flows (batch rename, connect, new folder, conflicts, delete, properties) and the picker banner. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class DialogsUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private lateinit var h: VmHarness

    @After fun tearDown() { if (::h.isInitialized) h.close() }

    private fun launch(extras: Map<String, Any?> = emptyMap(), setup: VmHarness.() -> Unit) {
        h = VmHarness(extras)
        h.setup()
        h.settle()
        rule.setContent { WayfinderTheme(false) { AppRoot(h.vm) } }
        idle()
    }

    private fun idle() { rule.waitForIdle(); h.settle(); rule.waitForIdle() }

    private fun dialogField() = rule.onNode(hasSetTextAction() and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.isDialog()))
    private fun field(label: String) = rule.onNode(hasSetTextAction() and hasText(label))

    @Test fun batchRenamePreviewFlagsConflictsAndDisablesApply() {
        launch { file("br/a.txt"); file("br/b.txt"); file("br/c.txt"); navigate(pathOf("br")); select("br/a.txt", "br/b.txt") }
        h.vm.requestBatchRename(); idle()
        rule.onNodeWithText("Batch rename 2 items").assertIsDisplayed()
        rule.onNodeWithText("No changes yet").assertIsDisplayed()
        rule.onNodeWithText("Apply").assertIsNotEnabled()
        field("Find").performTextInput("a")
        field("Replace with").performTextInput("c")
        idle()
        // a.txt → c.txt clashes with the existing, unselected c.txt.
        rule.onNodeWithText("1 conflict — fix it to continue").assertIsDisplayed()
        rule.onNodeWithText("c.txt  (Already exists)").assertIsDisplayed()
        rule.onNodeWithText("Apply").assertIsNotEnabled()
        field("Replace with").performTextReplacement("z")
        idle()
        rule.onNodeWithText("1 item will be renamed").assertIsDisplayed()
        rule.onNodeWithText("Apply").assertIsEnabled().performClick()
        idle()
        assertTrue(File(h.root, "br/z.txt").exists())
        assertFalse(File(h.root, "br/a.txt").exists())
        assertNull(h.s.dialog)
    }

    @Test fun batchRenameNumberedAndPrefixModes() {
        launch { file("n/x.jpg"); file("n/y.jpg"); navigate(pathOf("n")); select("n/x.jpg", "n/y.jpg") }
        h.vm.requestBatchRename(); idle()
        rule.onNodeWithText("Numbered sequence").performClick(); idle()
        field("Base name").performTextReplacement("Trip")
        idle()
        rule.onNodeWithText("Trip 1.jpg").assertIsDisplayed()
        rule.onNodeWithText("Trip 2.jpg").assertIsDisplayed()
        rule.onNodeWithText("Add prefix / suffix").performClick(); idle()
        field("Prefix").performTextInput("2026-")
        idle()
        rule.onNodeWithText("2026-x.jpg").assertIsDisplayed()
        rule.onNodeWithText("Apply").performClick(); idle()
        assertTrue(File(h.root, "n/2026-x.jpg").exists() && File(h.root, "n/2026-y.jpg").exists())
    }

    @Test fun connectDialogAutofillsFieldsFromUri() {
        launch { }
        h.vm.showConnectDialog(); idle()
        rule.onNodeWithText("Connect to Server").assertIsDisplayed()
        rule.onNodeWithText("Connect & Mount").assertIsNotEnabled()
        field("Server address or UNC path").performTextInput("ftp://bob:pa%40ss@nas.local:2121/pub/music")
        idle()
        field("Host").assert(hasText("nas.local"))
        field("Port").assert(hasText("2121"))
        field("Base path (optional)").assert(hasText("pub/music"))
        field("User name").assert(hasText("bob"))
        rule.onNodeWithText("FTP").assertIsSelected()
        rule.onNodeWithText("Connect & Mount").assertIsEnabled()
        // UNC path switches to SMB and shows the domain field.
        field("Server address or UNC path").performTextReplacement("\\\\fileserver\\media\\films")
        idle()
        rule.onNodeWithText("SMB2/3").assertIsSelected()
        field("Host").assert(hasText("fileserver"))
        field("Share / folder (optional)").assert(hasText("media/films"))
        field("Port").assert(hasText("445"))
        rule.onNodeWithText("Domain / workgroup (optional)").assertExists()
        // Switching protocol updates the default port.
        rule.onNodeWithText("WebDAVS").performClick(); idle()
        field("Port").assert(hasText("443"))
    }

    @Test fun connectDialogPrefillsSavedServer() {
        launch { }
        h.vm.showConnectDialog(ConnectConfig(Protocol.DAVS, "cloud.example", 8443, "remote.php/dav", "me", alias = "My cloud")); idle()
        field("Host").assert(hasText("cloud.example"))
        field("Port").assert(hasText("8443"))
        field("Sidebar name (optional)").assert(hasText("My cloud"))
        rule.onNodeWithText("WebDAVS").assertIsSelected()
        rule.onNodeWithText("Cancel").performClick(); idle()
        assertNull(h.s.dialog)
    }

    @Test fun connectDialogTestConnectionReportsUnreachableServer() {
        launch { }
        val port = java.net.ServerSocket(0).use { it.localPort }
        h.vm.showConnectDialog(ConnectConfig(Protocol.FTP, "127.0.0.1", port, guest = true)); idle()
        // Cleartext warning is shown for FTP even when Anonymous is enabled.
        rule.onNodeWithText("sent unencrypted over FTP", substring = true).assertExists()
        rule.onNodeWithText("Test connection").performScrollTo().performClick()
        rule.waitUntil(15_000) { rule.onAllNodesWithText("Can't reach", substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun connectDialogSmbLegacyOptInGatesGuestAndShowsWarning() {
        launch { }
        h.vm.showConnectDialog(); idle()
        rule.onNodeWithText("SMB2/3").assertIsSelected()
        rule.onNodeWithText("Allow legacy / guest connection").assertExists()
        rule.onNodeWithText("Guest").assertDoesNotExist()
        rule.onNodeWithText("unsigned or unencrypted SMB2", substring = true).assertDoesNotExist()
        // Enabling per-server legacy opt-in reveals the warning and Guest toggle.
        rule.onNodeWithText("Allow legacy / guest connection").performScrollTo().performClick(); idle()
        rule.onNodeWithText("unsigned or unencrypted SMB2", substring = true).assertExists()
        rule.onNodeWithText("Guest").assertExists()
        // Disabling hides them again.
        rule.onNodeWithText("Allow legacy / guest connection").performScrollTo().performClick(); idle()
        rule.onNodeWithText("Guest").assertDoesNotExist()
        rule.onNodeWithText("unsigned or unencrypted SMB2", substring = true).assertDoesNotExist()
    }

    @Test fun newFolderDialogCreatesFolder() {
        launch { dir("nf"); navigate(pathOf("nf")) }
        h.vm.requestNewItem(folder = true); idle()
        rule.onNodeWithText("Create").assertIsEnabled()
        dialogField().performTextReplacement("Invoices 2026")
        rule.onNodeWithText("Create").performClick(); idle()
        assertTrue(File(h.root, "nf/Invoices 2026").isDirectory)
        assertEquals(setOf(h.pathOf("nf/Invoices 2026")), h.s.active.selection)
        h.vm.requestNewItem(folder = true); idle()
        dialogField().performTextReplacement("   ")
        rule.onNodeWithText("Create").assertIsNotEnabled()
    }

    @Test fun renameDialogPreselectsBaseNameAndRenames() {
        launch { file("rn/photo.jpg"); navigate(pathOf("rn")); select("rn/photo.jpg") }
        h.vm.requestRename(); idle()
        dialogField().performTextReplacement("holiday.jpg")
        rule.onNode(hasText("Rename") and androidx.compose.ui.test.hasClickAction() and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.isDialog())).performClick(); idle()
        assertTrue(File(h.root, "rn/holiday.jpg").exists())
    }

    @Test fun conflictPromptButtons() {
        launch { file("src/a.txt", "new"); file("dst/a.txt", "old"); navigate(pathOf("src")); select("src/a.txt") }
        h.vm.copy(); h.navigate(h.pathOf("dst")); h.vm.paste()
        h.until { h.s.dialog is Dialog.ConflictPrompt }; rule.waitForIdle()
        rule.onNodeWithText("“a.txt” already exists").assertIsDisplayed()
        rule.onNodeWithText("Skip").assertExists(); rule.onNodeWithText("Replace").assertExists()
        rule.onNodeWithText("Keep both").performClick()
        h.until { File(h.root, "dst/a (1).txt").exists() }; idle()
        assertEquals("old", File(h.root, "dst/a.txt").readText())
    }

    @Test fun permanentDeleteDialogConfirms() {
        launch { file("del/x.txt"); navigate(pathOf("del")); select("del/x.txt") }
        h.vm.requestDelete(permanent = true); idle()
        rule.onNodeWithText("Delete permanently?").assertIsDisplayed()
        rule.onNodeWithText("“x.txt” will be deleted and can't be recovered.").assertIsDisplayed()
        rule.onNodeWithText("Delete").performClick(); idle()
        assertFalse(File(h.root, "del/x.txt").exists())
    }

    @Test fun propertiesDialogShowsChecksums() {
        launch { file("pp/abc.txt", "abc"); navigate(pathOf("pp")); select("pp/abc.txt") }
        h.vm.showProperties()
        h.until { (h.s.dialog as? Dialog.Properties)?.checksums != null }; idle()
        rule.onNodeWithText("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad").assertExists()
        rule.onNodeWithText("352441c2").assertExists()
        rule.onNodeWithText("Close").performClick(); idle()
        assertNull(h.s.dialog)
    }

    @Test fun propertiesDialogShowsMediaMetadataForAudioFile() {
        launch {
            val dir = File(root, "media").apply { mkdirs() }
            val sampleRate = 48_000
            val channels = 2
            val bitsPerSample = 16
            val byteRate = sampleRate * channels * (bitsPerSample / 8)
            val dataSize = byteRate * 2 // 2 seconds
            val buf = java.nio.ByteBuffer.allocate(44 + dataSize).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray(Charsets.US_ASCII))
            buf.putInt(36 + dataSize)
            buf.put("WAVE".toByteArray(Charsets.US_ASCII))
            buf.put("fmt ".toByteArray(Charsets.US_ASCII))
            buf.putInt(16)
            buf.putShort(1)
            buf.putShort(channels.toShort())
            buf.putInt(sampleRate)
            buf.putInt(byteRate)
            buf.putShort((channels * (bitsPerSample / 8)).toShort())
            buf.putShort(bitsPerSample.toShort())
            buf.put("data".toByteArray(Charsets.US_ASCII))
            buf.putInt(dataSize)
            File(dir, "clip.wav").writeBytes(buf.array())
            navigate(pathOf("media")); select("media/clip.wav")
        }
        h.vm.showProperties()
        h.until(what = "media info") { (h.s.dialog as? Dialog.Properties)?.mediaInfo != null }; idle()
        rule.onNodeWithText("Media").assertExists()
        rule.onNodeWithText("WAV").assertExists()
        rule.onNodeWithText("PCM").assertExists()
        rule.onNodeWithText("2 (Stereo)").assertExists()
        rule.onNodeWithText("48 kHz").assertExists()
        rule.onNodeWithText("16-bit").assertExists()
        rule.onNodeWithText("Close").performClick(); idle()
        assertNull(h.s.dialog)
    }

    @Test fun propertiesDialogShowsNonEmptyExifMetadataForImageFile() {
        launch {
            val dir = File(root, "photos").apply { mkdirs() }
            val jpeg = File(dir, "shot.jpg")
            // Valid 1x1 JPEG via Bitmap.compress so ExifInterface can write standard APP1 EXIF tags.
            val bmp = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
            jpeg.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
            bmp.recycle()
            androidx.exifinterface.media.ExifInterface(jpeg).apply {
                setAttribute(androidx.exifinterface.media.ExifInterface.TAG_MAKE, "Google")
                setAttribute(androidx.exifinterface.media.ExifInterface.TAG_MODEL, "Pixel 9")
                setAttribute(androidx.exifinterface.media.ExifInterface.TAG_F_NUMBER, "1.8")
                setAttribute(androidx.exifinterface.media.ExifInterface.TAG_EXPOSURE_TIME, "0.004")
                setAttribute(androidx.exifinterface.media.ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, "100")
                setAttribute(androidx.exifinterface.media.ExifInterface.TAG_FOCAL_LENGTH, "68/10")
                setAttribute(androidx.exifinterface.media.ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, "24")
                saveAttributes()
            }
            navigate(pathOf("photos")); select("photos/shot.jpg")
        }
        h.vm.showProperties()
        h.until(what = "image exif") { (h.s.dialog as? Dialog.Properties)?.imageInfo != null }; idle()
        rule.onNodeWithText("Image & EXIF").assertExists()
        rule.onNodeWithText("Google Pixel 9").assertExists()
        rule.onNodeWithText("f/1.8").assertExists()
        rule.onNodeWithText("1/250 s").assertExists()
        rule.onNodeWithText("ISO 100").assertExists()
        rule.onNodeWithText("6.8 mm (24 mm equiv.)").assertExists()
        // Empty EXIF fields must not be shown.
        rule.onNodeWithText("Artist").assertDoesNotExist()
        rule.onNodeWithText("Copyright").assertDoesNotExist()
        rule.onNodeWithText("Location").assertDoesNotExist()
        rule.onNodeWithText("Close").performClick(); idle()
        assertNull(h.s.dialog)
    }

    @Test fun propertiesDialogAlignsLabelsUniformlyAndKeeps48dpCopyTargets() {
        launch {
            file("docs/sample.bin", "payload")
            navigate(pathOf("docs")); select("docs/sample.bin")
        }
        val entry = h.s.active.entries.single { it.name == "sample.bin" }
        val sha = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
        h.vm.showDialog(
            Dialog.Properties(
                entries = listOf(entry),
                bytes = 7L,
                checksums = com.droid.wayfinder.data.Checksums(sha256 = sha, crc32 = "352441c2"),
                imageInfo = com.droid.wayfinder.data.ImageInfo(
                    exposureBias = "+0.3 EV",
                    whiteBalance = "Auto",
                    location = "37.42200° N, 122.08400° W",
                ),
            ),
        ); idle()

        // Non-copyable rows use a fixed label column width so values share the exact same left X.
        val sizeValBounds = rule.onNodeWithText("7 B (7 bytes)").fetchSemanticsNode().boundsInRoot
        val wbValBounds = rule.onNodeWithText("Auto").fetchSemanticsNode().boundsInRoot
        val ebValBounds = rule.onNodeWithText("+0.3 EV").fetchSemanticsNode().boundsInRoot
        assertEquals(sizeValBounds.left, wbValBounds.left, 1f)
        assertEquals(sizeValBounds.left, ebValBounds.left, 1f)

        // Section headers expose TalkBack heading semantics; mono values force TextDirection.Ltr.
        for (headingText in listOf("Image & EXIF", "Checksums")) {
            val headingNode = rule.onNodeWithText(headingText).fetchSemanticsNode()
            assertTrue(
                "Expected $headingText to expose SemanticsProperties.Heading",
                androidx.compose.ui.semantics.SemanticsProperties.Heading in headingNode.config,
            )
        }
        val monoLayouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        val fetched = rule.onNodeWithText("+0.3 EV").fetchSemanticsNode()
            .config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult)
            ?.action?.invoke(monoLayouts)
        assertEquals(true, fetched)
        assertEquals(
            androidx.compose.ui.text.style.TextDirection.Ltr,
            monoLayouts.single().layoutInput.style.textDirection,
        )

        // Copyable rows and section headers preserve >= 48dp touch targets and emit CopyText.
        for (desc in listOf("Copy Path", "Copy Location", "Copy SHA-256", "Copy CRC32", "Copy EXIF info")) {
            rule.onNodeWithContentDescription(desc)
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
        }
        rule.onNodeWithContentDescription("Copy SHA-256").performClick(); idle()
        val copied = h.events.filterIsInstance<UiEvent.CopyText>().last()
        assertEquals("SHA-256", copied.what)
        assertEquals(sha, copied.text)

        rule.onNodeWithText("Close").performClick(); idle()
        assertNull(h.s.dialog)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w1360dp-h1000dp-land-xhdpi")
    fun propertiesDialogLeavesNoEmptyGapAboveCloseButtonWhenScrollable() {
        launch {
            file("wallpapers/Dark_Bot holding laptop left.jpg", "jpeg-bytes")
            navigate(pathOf("wallpapers")); select("wallpapers/Dark_Bot holding laptop left.jpg")
        }
        val entry = h.s.active.entries.single { it.name == "Dark_Bot holding laptop left.jpg" }
        val sha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        h.vm.showDialog(
            Dialog.Properties(
                entries = listOf(entry),
                bytes = 278_455L,
                space = com.droid.wayfinder.data.FsSpace(free = 234_000_000_000L, total = 447_000_000_000L),
                posix = com.droid.wayfinder.data.PosixInfo(mode = 432, inode = 14327822L, links = 1L, uid = 1010198, gid = 1023),
                imageInfo = com.droid.wayfinder.data.ImageInfo(
                    width = 3840,
                    height = 2160,
                    camera = "Google Pixel 9",
                    lens = "24mm f/1.8",
                    aperture = "f/1.8",
                    shutterSpeed = "1/250 s",
                    iso = "ISO 100",
                    focalLength = "6.8 mm (24 mm equiv.)",
                    exposureBias = "+0.3 EV",
                    whiteBalance = "Auto",
                    location = "37.42200° N, 122.08400° W",
                ),
                checksums = com.droid.wayfinder.data.Checksums(sha256 = sha, crc32 = "352441c2"),
            ),
        )
        idle()

        val densityPx = rule.density.density
        val scrollNode = rule.onNode(
            androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange) and
                androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.isDialog()),
            useUnmergedTree = true,
        ).fetchSemanticsNode()
        val trackBounds = rule.onNode(
            androidx.compose.ui.test.hasTestTag(com.droid.wayfinder.ui.SCROLLBAR_TRACK_TAG_PREFIX + "propertiesDialog"),
            useUnmergedTree = true,
        ).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val closeBounds = rule.onNode(
            hasText("Close") and androidx.compose.ui.test.hasClickAction() and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.isDialog()),
        ).assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        val scrollBounds = scrollNode.boundsInRoot
        val gapToCloseDp = (closeBounds.top - scrollBounds.bottom) / densityPx
        assertTrue(
            "Expected Close button flush below properties scroll viewport (<= 8dp layout gap), but found ${gapToCloseDp}dp gap",
            gapToCloseDp in 0f..8f,
        )
        assertEquals(scrollBounds.top, trackBounds.top - 4f * densityPx, 2f * densityPx)
        assertEquals(scrollBounds.bottom, trackBounds.bottom + 4f * densityPx, 2f * densityPx)

        // Short Properties content (non-overflowing) also keeps Close immediately beneath the content with no scrollbar.
        h.vm.showDialog(Dialog.Properties(entries = listOf(entry), bytes = 278_455L))
        idle()
        val shortScrollBounds = rule.onNode(
            androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange) and
                androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.isDialog()),
            useUnmergedTree = true,
        ).fetchSemanticsNode().boundsInRoot
        val shortCloseBounds = rule.onNode(
            hasText("Close") and androidx.compose.ui.test.hasClickAction() and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.isDialog()),
        ).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val shortGapDp = (shortCloseBounds.top - shortScrollBounds.bottom) / densityPx
        assertTrue(
            "Expected Close button flush below non-overflowing properties content (<= 8dp layout gap), got ${shortGapDp}dp",
            shortGapDp in 0f..8f,
        )
        rule.onNode(
            androidx.compose.ui.test.hasTestTag(com.droid.wayfinder.ui.SCROLLBAR_TRACK_TAG_PREFIX + "propertiesDialog"),
            useUnmergedTree = true,
        ).assertDoesNotExist()
        rule.onNodeWithText("Close").performClick(); idle()
        assertNull(h.s.dialog)
    }

    @Test fun propertiesDialogDisplaysApkMetadataAndSigningCertificate() {
        launch {
            file("apps/sample.apk", "not-a-real-apk")
            navigate(pathOf("apps")); select("apps/sample.apk")
        }
        // Corrupt/non-APK file degrades gracefully without crashing.
        h.vm.showProperties()
        h.until(what = "apk unavailable") {
            val p = h.s.dialog as? Dialog.Properties
            p != null && !p.apkLoading && p.apkError != null
        }; idle()
        rule.onNodeWithText("Android Package").assertExists()
        rule.onNodeWithText("APK metadata unavailable").assertExists()

        // Populated ApkInfo renders package, SDKs, ABIs, signing cert SHA-256, and signer subject.
        val entry = h.s.active.entries.single { it.name == "sample.apk" }
        val certSha = "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99"
        h.vm.showDialog(
            Dialog.Properties(
                entries = listOf(entry),
                apkInfo = com.droid.wayfinder.data.ApkInfo(
                    appName = "Sample App",
                    packageName = "com.example.sample",
                    versionName = "2.1.0",
                    versionCode = 42L,
                    minSdk = 30,
                    targetSdk = 36,
                    supportedAbis = listOf("arm64-v8a", "x86_64"),
                    zipInspected = true,
                    certificates = listOf(com.droid.wayfinder.data.ApkCertificateInfo(certSha, "CN=Sample Dev")),
                    signatureStatus = com.droid.wayfinder.data.ApkSignatureStatus.Verified,
                ),
            ),
        ); idle()
        rule.onNodeWithText("Android Package").assertExists()
        assertTrue(
            androidx.compose.ui.semantics.SemanticsProperties.Heading in
                rule.onNodeWithText("Android Package").fetchSemanticsNode().config,
        )
        rule.onNodeWithText("Sample App").assertExists()
        rule.onNodeWithText("com.example.sample").assertExists()
        rule.onNodeWithText("2.1.0 (42)").assertExists()
        rule.onNodeWithText("API 36 (Android 16)").assertExists()
        rule.onNodeWithText("API 30 (Android 11)").assertExists()
        rule.onNodeWithText("arm64-v8a, x86_64").assertExists()
        rule.onNodeWithText("Cert SHA-256").assertExists()
        rule.onNodeWithText(certSha).assertExists()
        rule.onNodeWithText("CN=Sample Dev").assertExists()
        rule.onNodeWithContentDescription("Copy Signer").performScrollTo().performClick(); idle()
        val copiedSigner = h.events.filterIsInstance<UiEvent.CopyText>().last()
        assertEquals("Signer", copiedSigner.what)
        assertEquals("CN=Sample Dev", copiedSigner.text)
        rule.onNodeWithText("Unsigned or unverified").assertDoesNotExist()
        rule.onNodeWithText("Legacy v1 (JAR only)").assertDoesNotExist()
        rule.onNodeWithContentDescription("Copy APK info").performScrollTo().performClick(); idle()
        val copied = h.events.filterIsInstance<UiEvent.CopyText>().last()
        assertEquals("Android Package", copied.what)
        assertTrue(copied.text.contains("Package: com.example.sample"))
        assertTrue(copied.text.contains("Cert SHA-256: $certSha"))

        // Legacy v1 JAR-only signed APK surfaces the explicit warning row alongside certificate info.
        h.vm.showDialog(
            Dialog.Properties(
                entries = listOf(entry),
                apkInfo = com.droid.wayfinder.data.ApkInfo(
                    packageName = "com.example.legacy",
                    targetSdk = 28,
                    certificates = listOf(com.droid.wayfinder.data.ApkCertificateInfo(certSha, "CN=Legacy Dev")),
                    signatureStatus = com.droid.wayfinder.data.ApkSignatureStatus.LegacyV1JarOnly,
                ),
            ),
        ); idle()
        rule.onNodeWithText("Legacy v1 (JAR only)").assertExists()
        rule.onNodeWithText("Close").performClick(); idle()
        assertNull(h.s.dialog)
    }

    @Test fun pickerBannerEnablesSelectOnlyForAcceptedFiles() {
        launch(mapOf(BrowserViewModel.EXTRA_PICKER to true, BrowserViewModel.EXTRA_PICKER_MIME to arrayOf("text/plain"))) {
            file("pk/a.txt"); file("pk/b.zip"); navigate(pathOf("pk"))
        }
        rule.onNodeWithText("Select a file to open in the requesting app").assertIsDisplayed()
        rule.onNodeWithText("Select File").assertIsNotEnabled()
        h.select("pk/b.zip"); idle()
        rule.onNodeWithText("Select File").assertIsNotEnabled()
        h.select("pk/a.txt"); idle()
        rule.onNodeWithText("Select File").assertIsEnabled().performClick(); idle()
        assertEquals(listOf(h.pathOf("pk/a.txt")), h.events.filterIsInstance<UiEvent.PickResult>().single().paths)
    }

    @Test fun defaultHandlerDialogClarifiesSystemPickerAndTriggersViewDownloads() {
        launch { }
        val shadowActivity = shadowOf(rule.activity)
        while (shadowActivity.nextStartedActivity != null) { /* clear any launch intents */ }

        // Open via Command Palette command to verify keyboard-accessible entry point as well.
        val paletteCmd = paletteCommands(h.vm, h.s).single { it.name == "Default file handler…" }
        assertFalse(paletteCmd.description.contains("file picking", ignoreCase = true))
        paletteCmd.action()
        idle()
        assertEquals(Dialog.DefaultHandler, h.s.dialog)

        // Renders clean Open-with explanation and system File Picker note (no confusing "Test Open-With Prompt").
        rule.onNodeWithText("Handle “Open with” prompts").assertIsDisplayed()
        rule.onNodeWithText("Folders & Downloads", substring = true).assertExists()
        rule.onNodeWithText("Archives (.zip, .tar.gz, .tgz, .tar)", substring = true).assertExists()
        rule.onNodeWithText("System Open / Save As pickers stay managed by Android’s Files app", substring = true).assertExists()
        rule.onNodeWithText("Test Open-With Prompt", substring = true).assertDoesNotExist()

        // On wide viewports, all three buttons align on a single horizontal row from left to right.
        val wideNotNow = rule.onNodeWithText("Not now").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val wideAppSettings = rule.onNodeWithText("App settings").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val wideSetup = rule.onNodeWithText("Set up “Open with”").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(wideNotNow.center.y, wideAppSettings.center.y, 4f * rule.density.density)
        assertEquals(wideAppSettings.center.y, wideSetup.center.y, 4f * rule.density.density)
        assertTrue(wideNotNow.right < wideAppSettings.left)
        assertTrue(wideAppSettings.right < wideSetup.left)

        // "Not now" dismisses cleanly without launching any external intent.
        rule.onNodeWithText("Not now").performClick()
        idle()
        assertNull(h.s.dialog)
        assertNull(shadowActivity.nextStartedActivity)

        // Primary "Set up “Open with”" button fires DownloadManager.ACTION_VIEW_DOWNLOADS and dismisses the dialog.
        h.vm.showDialog(Dialog.DefaultHandler)
        idle()
        rule.onNodeWithText("Set up “Open with”").performClick()
        idle()
        assertNull(h.s.dialog)
        val started = shadowActivity.nextStartedActivity
        assertNotNull(started)
        assertEquals(DownloadManager.ACTION_VIEW_DOWNLOADS, started.action)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-port-xhdpi")
    fun defaultHandlerDialogButtonsStackCleanlyWithoutVerticalWrappingInCompactPortrait() {
        launch { }
        val shadowActivity = shadowOf(rule.activity)
        while (shadowActivity.nextStartedActivity != null) { /* clear any launch intents */ }

        h.vm.showDialog(Dialog.DefaultHandler)
        idle()

        val densityPx = rule.density.density
        val setupBounds = rule.onNodeWithText("Set up “Open with”").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val appSettingsBounds = rule.onNodeWithText("App settings").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val notNowBounds = rule.onNodeWithText("Not now").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        // None of the buttons may squish into a multi-line vertical strip or overlap each other.
        for ((label, rect) in listOf(
            "Set up “Open with”" to setupBounds,
            "App settings" to appSettingsBounds,
            "Not now" to notNowBounds,
        )) {
            assertTrue("$label width (${rect.width / densityPx}dp) should stay wide enough for a single-line label", rect.width >= 80f * densityPx)
            assertTrue("$label height (${rect.height / densityPx}dp) should stay single-line (<= 64dp)", rect.height <= 64f * densityPx)
        }
        assertFalse("Set up Open with and App settings must not overlap", setupBounds.overlaps(appSettingsBounds))
        assertFalse("App settings and Not now must not overlap", appSettingsBounds.overlaps(notNowBounds))
        assertFalse("Set up Open with and Not now must not overlap", setupBounds.overlaps(notNowBounds))
        assertTrue("Primary button sits above secondary button in stacked compact layout", setupBounds.top < appSettingsBounds.top)
        assertTrue("Secondary button sits above dismiss button in stacked compact layout", appSettingsBounds.top < notNowBounds.top)

        // Clicking "App settings" opens application details settings and dismisses the dialog.
        rule.onNodeWithText("App settings").performClick()
        idle()
        assertNull(h.s.dialog)
        val started = shadowActivity.nextStartedActivity
        assertNotNull(started)
        assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, started.action)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w890dp-h412dp-land-xhdpi")
    fun defaultHandlerDialogExpandsToSingleRowFooterInPhoneLandscape() {
        launch { }
        h.vm.showDialog(Dialog.DefaultHandler)
        idle()

        val densityPx = rule.density.density
        rule.onNodeWithText("Handle “Open with” prompts").assertIsDisplayed()
        val notNowBounds = rule.onNodeWithText("Not now").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val appSettingsBounds = rule.onNodeWithText("App settings").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val setupBounds = rule.onNodeWithText("Set up “Open with”").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        assertEquals(notNowBounds.center.y, appSettingsBounds.center.y, 4f * densityPx)
        assertEquals(appSettingsBounds.center.y, setupBounds.center.y, 4f * densityPx)
        assertTrue(notNowBounds.right < appSettingsBounds.left)
        assertTrue(appSettingsBounds.right < setupBounds.left)
    }
}
