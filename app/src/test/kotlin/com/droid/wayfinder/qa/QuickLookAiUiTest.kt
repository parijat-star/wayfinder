// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.AiDownloadProgress
import com.droid.wayfinder.data.AiFeatureAvailability
import com.droid.wayfinder.data.ExtractedEntityKind
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.MlKitQuickLookAiClient
import com.droid.wayfinder.data.OcrExtractionResult
import com.droid.wayfinder.data.OcrTextLine
import com.droid.wayfinder.data.QuickLookAiClient
import com.droid.wayfinder.data.QuickLookAiErrorClassifier
import com.droid.wayfinder.data.QuickLookAiFeature
import com.droid.wayfinder.data.QuickLookAiQuotaException
import com.droid.wayfinder.data.QuickLookEntityMapper
import com.droid.wayfinder.data.RawDetectedEntity
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.SettingsSection
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.Dialog
import com.droid.wayfinder.ui.MenuEntry
import com.droid.wayfinder.ui.QuickLookAiPanelState
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.fileMenu
import com.droid.wayfinder.ui.theme.WayfinderTheme
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class QuickLookAiUiTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
  private var h: VmHarness? = null

  private class FakeQuickLookAiClient(
    initialOcrStatus: AiFeatureAvailability = AiFeatureAvailability.Available,
    initialImageDescStatus: AiFeatureAvailability = AiFeatureAvailability.Available,
    initialSummarizerStatus: AiFeatureAvailability = AiFeatureAvailability.Available,
  ) : QuickLookAiClient {
    val availability =
      mutableMapOf(
        QuickLookAiFeature.OcrAndEntities to initialOcrStatus,
        QuickLookAiFeature.ImageDescription to initialImageDescStatus,
        QuickLookAiFeature.TextSummarization to initialSummarizerStatus,
      )
    val availabilityChecks = AtomicInteger(0)
    val prepareCalls = AtomicInteger(0)
    val ocrCalls = AtomicInteger(0)
    val describeCalls = AtomicInteger(0)
    val summarizeCalls = AtomicInteger(0)
    val downloadCalls = AtomicInteger(0)

    var describeOverride: ((callIndex: Int) -> String)? = null
    var nextDescription: String = "A photo of a golden retriever playing on a sunny beach."
    var nextSummary: String = "• First key takeaway\n• Second key takeaway\n• Third key takeaway"
    var nextOcrResult: OcrExtractionResult =
      OcrExtractionResult(
        fullText =
          "Invoice #402\nContact billing@example.com or +1 (650) 253-0000\n1600 Amphitheatre Parkway, Mountain View, CA\nhttps://developers.google.com/ml-kit",
        blocks = listOf("Invoice #402", "Contact billing@example.com"),
        entities =
          QuickLookEntityMapper.mapEntities(
            listOf(
              RawDetectedEntity(ExtractedEntityKind.Email, "billing@example.com"),
              RawDetectedEntity(ExtractedEntityKind.Phone, "+1 (650) 253-0000"),
              RawDetectedEntity(
                ExtractedEntityKind.Address,
                "1600 Amphitheatre Parkway, Mountain View, CA",
              ),
              RawDetectedEntity(ExtractedEntityKind.Url, "https://developers.google.com/ml-kit"),
            ),
          ),
        imageWidthPx = 640,
        imageHeightPx = 480,
        lines =
          listOf(
            OcrTextLine(
              "Invoice #402",
              leftFraction = 0.08f,
              topFraction = 0.12f,
              rightFraction = 0.45f,
              bottomFraction = 0.20f,
            ),
            OcrTextLine(
              "Contact billing@example.com or +1 (650) 253-0000",
              leftFraction = 0.08f,
              topFraction = 0.34f,
              rightFraction = 0.88f,
              bottomFraction = 0.42f,
            ),
            OcrTextLine(
              "1600 Amphitheatre Parkway, Mountain View, CA",
              leftFraction = 0.08f,
              topFraction = 0.56f,
              rightFraction = 0.84f,
              bottomFraction = 0.64f,
            ),
            OcrTextLine(
              "https://developers.google.com/ml-kit",
              leftFraction = 0.08f,
              topFraction = 0.76f,
              rightFraction = 0.72f,
              bottomFraction = 0.84f,
            ),
          ),
      )

    override suspend fun checkFeatureAvailability(
      feature: QuickLookAiFeature,
    ): AiFeatureAvailability {
      availabilityChecks.incrementAndGet()
      return availability[feature] ?: AiFeatureAvailability.Unavailable
    }

    override fun downloadFeatureModel(feature: QuickLookAiFeature): Flow<AiDownloadProgress> =
      flow {
        downloadCalls.incrementAndGet()
        emit(
          AiDownloadProgress(
            bytesDownloaded = 4_000_000L,
            totalBytesToDownload = 10_000_000L,
            completed = false,
          ),
        )
        availability[feature] = AiFeatureAvailability.Available
        emit(
          AiDownloadProgress(
            bytesDownloaded = 10_000_000L,
            totalBytesToDownload = 10_000_000L,
            completed = true,
          ),
        )
      }

    override suspend fun recognizeTextAndEntities(
      bitmap: Bitmap,
      locale: Locale,
    ): OcrExtractionResult {
      ocrCalls.incrementAndGet()
      assertTrue("Expected non-empty decoded bitmap", bitmap.width > 0 && bitmap.height > 0)
      return nextOcrResult
    }

    override suspend fun prepareImageDescriber() {
      prepareCalls.incrementAndGet()
    }

    override suspend fun describeImage(bitmap: Bitmap, onPartialText: ((String) -> Unit)?): String {
      val callIdx = describeCalls.incrementAndGet()
      val out = describeOverride?.invoke(callIdx) ?: nextDescription
      onPartialText?.invoke(out)
      return out
    }

    override suspend fun summarizeText(text: String, onPartialText: ((String) -> Unit)?): String {
      summarizeCalls.incrementAndGet()
      onPartialText?.invoke(nextSummary)
      return nextSummary
    }

    override fun close() = Unit
  }

  @Before
  fun setUp() {
    MainActivity.hasAccessOverride = { true }
    ApplicationProvider.getApplicationContext<Context>()
      .getSharedPreferences("settings", Context.MODE_PRIVATE)
      .edit()
      .remove("aiFeaturesEnabled")
      .commit()
  }

  @After
  fun tearDown() {
    BrowserViewModel.quickLookAiClientFactory = null
    MainActivity.hasAccessOverride = null
    ApplicationProvider.getApplicationContext<Context>()
      .getSharedPreferences("settings", Context.MODE_PRIVATE)
      .edit()
      .remove("aiFeaturesEnabled")
      .commit()
    h?.close()
  }

  private fun writePngFile(harness: VmHarness, relPath: String, color: Int = Color.BLUE): File {
    val target = File(harness.root, relPath).apply { parentFile?.mkdirs() }
    val bmp = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    target.outputStream().use { out ->
      assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
    }
    bmp.recycle()
    return target
  }

  private fun idle(harness: VmHarness) {
    rule.waitForIdle()
    harness.settle()
    rule.waitForIdle()
  }

  @Test
  fun imageQuickLookPlacesSparkleNextToArrowsAndRunsOcrWithActionableEntityShortcuts() {
    val fakeClient = FakeQuickLookAiClient()
    BrowserViewModel.quickLookAiClientFactory = { fakeClient }
    val harness = VmHarness().also { h = it }
    harness.vm.setAiFeaturesEnabled(true)
    writePngFile(harness, "Photos/invoice.png")
    harness.navigate(harness.pathOf("Photos"))
    harness.select("Photos/invoice.png")
    harness.vm.toggleQuickLook()

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    val aiBtn =
      rule
        .onNodeWithContentDescription("AI actions")
        .assertIsDisplayed()
        .assertWidthIsAtLeast(48.dp)
        .assertHeightIsAtLeast(48.dp)
    val prevBtn = rule.onNodeWithContentDescription("Previous").assertIsDisplayed()
    assertTrue(
      "Expected ✨ AI actions button immediately left of Previous arrow",
      aiBtn.getUnclippedBoundsInRoot().right <= prevBtn.getUnclippedBoundsInRoot().left + 4.dp,
    )

    aiBtn.performClick()
    rule.waitForIdle()
    rule.onNodeWithText("Select text").assertIsDisplayed()
    rule.onNodeWithText("Describe image").assertIsDisplayed()
    rule.onNodeWithText("Suggest rename").assertIsDisplayed()

    rule.onNodeWithText("Select text").performClick()
    idle(harness)

    assertEquals(1, fakeClient.ocrCalls.get())
    val topLineBounds =
      rule
        .onNodeWithText("Invoice #402", substring = true, useUnmergedTree = true)
        .assertIsDisplayed()
        .getUnclippedBoundsInRoot()
    val bottomLineBounds =
      rule
        .onNodeWithText("https://developers.google.com/ml-kit", useUnmergedTree = true)
        .assertIsDisplayed()
        .getUnclippedBoundsInRoot()
    assertTrue(
      "Expected spatial OCR lines positioned vertically over the image (top=${topLineBounds.top}, bottom=${bottomLineBounds.top})",
      bottomLineBounds.top > topLineBounds.bottom + 40.dp,
    )
    val emailBubble =
      rule
        .onNodeWithContentDescription("Email billing@example.com")
        .assertIsDisplayed()
        .assertWidthIsAtLeast(48.dp)
        .assertHeightIsAtLeast(48.dp)
    assertTrue(
      "Expected entity shortcut bubble positioned along the right side of Quick Look",
      emailBubble.getUnclippedBoundsInRoot().left > bottomLineBounds.right,
    )
    emailBubble.performClick()
    rule.waitForIdle()

    val startedIntent: Intent? = shadowOf(rule.activity).nextStartedActivity
    assertNotNull("Expected email entity chip to launch mailto intent", startedIntent)
    assertEquals(Intent.ACTION_SENDTO, startedIntent!!.action)
    assertEquals("mailto:billing@example.com", startedIntent.dataString)
  }

  @Test
  fun imageDescribeAndSuggestRenameShareCachedInferenceAndKeepQuickLookOpenOnRename() {
    val fakeClient = FakeQuickLookAiClient()
    BrowserViewModel.quickLookAiClientFactory = { fakeClient }
    val harness = VmHarness().also { h = it }
    harness.vm.setAiFeaturesEnabled(true)
    writePngFile(harness, "Album/IMG_1001.png")
    writePngFile(harness, "Album/IMG_1002.png", color = Color.GREEN)
    harness.navigate(harness.pathOf("Album"))
    harness.select("Album/IMG_1001.png")
    harness.vm.toggleQuickLook()

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    // 1) Describe first -> Suggest rename second: inference runs strictly once
    rule.onNodeWithContentDescription("AI actions").performClick()
    rule.waitForIdle()
    rule.onNodeWithText("Describe image").performClick()
    idle(harness)

    assertEquals(1, fakeClient.describeCalls.get())
    rule
      .onNodeWithText("A photo of a golden retriever playing on a sunny beach.")
      .assertIsDisplayed()

    // Trigger Suggest rename directly from the description panel button
    rule.onNodeWithText("Suggest rename").performClick()
    idle(harness)
    assertEquals(
      "Cached description must be reused without second inference",
      1,
      fakeClient.describeCalls.get(),
    )

    val renameDialog = harness.s.dialog as? Dialog.Rename
    assertNotNull("Expected Rename dialog pre-filled with AI suggestion", renameDialog)
    assertEquals("golden-retriever-playing-on-sunny-beach.png", renameDialog!!.name)

    // Confirm rename and verify Quick Look stays open on the new path and preserves cached
    // description
    rule.onAllNodesWithText("Rename").onLast().performClick()
    idle(harness)

    val expectedNewPath = harness.pathOf("Album/golden-retriever-playing-on-sunny-beach.png")
    assertTrue("Renamed file should exist on disk", File(expectedNewPath).isFile)
    assertEquals(
      "Quick Look should remain open on renamed file",
      expectedNewPath,
      harness.s.quickLook,
    )

    harness.vm.quickLookAi.dismissPanel()
    idle(harness)
    rule.onNodeWithContentDescription("AI actions").performClick()
    rule.waitForIdle()
    rule.onNodeWithText("Describe image").performClick()
    idle(harness)
    assertEquals(
      "Renamed image must hit remapped description cache",
      1,
      fakeClient.describeCalls.get(),
    )

    // 2) Reverse order on IMG_1002.png: Suggest rename first -> Describe second: inference runs
    // strictly once
    fakeClient.nextDescription = "A mountain cabin at dusk."
    harness.vm.quickLookMove(1)
    idle(harness)
    assertEquals(harness.pathOf("Album/IMG_1002.png"), harness.s.quickLook)

    rule.onNodeWithContentDescription("AI actions").performClick()
    rule.waitForIdle()
    rule.onNodeWithText("Suggest rename").performClick()
    idle(harness)
    assertEquals(2, fakeClient.describeCalls.get())
    val secondDialog = harness.s.dialog as? Dialog.Rename
    assertNotNull(secondDialog)
    assertEquals("mountain-cabin-at-dusk.png", secondDialog!!.name)

    // Cancel rename dialog, then click Describe image -> reuses cached description (still 2 calls
    // total)
    rule.onNodeWithText("Cancel").performClick()
    idle(harness)
    rule.onNodeWithContentDescription("AI actions").performClick()
    rule.waitForIdle()
    rule.onNodeWithText("Describe image").performClick()
    idle(harness)
    assertEquals(
      "Describe after Suggest rename must reuse saved description",
      2,
      fakeClient.describeCalls.get(),
    )
    rule.onNodeWithText("A mountain cabin at dusk.").assertIsDisplayed()
  }

  @Test
  fun textQuickLookSummarizesDocumentAndPromptsPlayServicesDownloadWhenModelNotInstalled() {
    val fakeClient =
      FakeQuickLookAiClient(
        initialSummarizerStatus = AiFeatureAvailability.Downloadable,
      )
    BrowserViewModel.quickLookAiClientFactory = { fakeClient }
    val harness = VmHarness().also { h = it }
    harness.vm.setAiFeaturesEnabled(true)
    harness.file(
      "Notes/meeting.md",
      "# Q4 Planning\nWe decided to adopt unbundled on-device ML Kit models via Google Play Services.",
    )
    harness.navigate(harness.pathOf("Notes"))
    harness.select("Notes/meeting.md")
    harness.vm.toggleQuickLook()

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    rule.onNodeWithContentDescription("AI actions").assertIsDisplayed().performClick()
    rule.waitForIdle()
    rule.onNodeWithText("Summarize document").assertIsDisplayed().performClick()
    idle(harness)

    // Inline Play Services download confirmation prompt appears before inference
    rule.onNodeWithText("Download on-device model").assertIsDisplayed()
    rule.onNodeWithText("Google Play Services", substring = true).assertIsDisplayed()
    assertEquals(0, fakeClient.summarizeCalls.get())

    rule.onNodeWithText("Download").performClick()
    idle(harness)

    assertEquals(1, fakeClient.downloadCalls.get())
    assertEquals(1, fakeClient.summarizeCalls.get())
    rule.onNodeWithText("First key takeaway", substring = true).assertIsDisplayed()
  }

  @Test
  fun nonAiCoreDeviceHidesSummarizeDescribeAndRenameWhileKeepingImageOcrAvailable() {
    val fakeClient =
      FakeQuickLookAiClient(
        initialOcrStatus = AiFeatureAvailability.Available,
        initialImageDescStatus = AiFeatureAvailability.Unavailable,
        initialSummarizerStatus = AiFeatureAvailability.Unavailable,
      )
    BrowserViewModel.quickLookAiClientFactory = { fakeClient }
    val harness = VmHarness().also { h = it }
    harness.vm.setAiFeaturesEnabled(true)
    harness.file("Mixed/1_notes.txt", "Plain text file on a device without AICore.")
    writePngFile(harness, "Mixed/2_poster.png")
    harness.navigate(harness.pathOf("Mixed"))
    harness.select("Mixed/1_notes.txt")
    harness.vm.toggleQuickLook()

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    // Text file on non-AICore device: ✨ button must NOT be shown
    assertEquals(
      "Expected no ✨ button for text file when AICore is unavailable",
      0,
      rule.onAllNodesWithText("Summarize document").fetchSemanticsNodes().size +
        rule
          .onAllNodes(androidx.compose.ui.test.hasContentDescription("AI actions"))
          .fetchSemanticsNodes()
          .size,
    )

    // Move to image file on non-AICore device: ✨ button IS shown, with ONLY Recognize text (no
    // Describe / Suggest rename)
    harness.vm.quickLookMove(1)
    idle(harness)
    assertEquals(harness.pathOf("Mixed/2_poster.png"), harness.s.quickLook)

    rule.onNodeWithContentDescription("AI actions").assertIsDisplayed().performClick()
    rule.waitForIdle()
    rule.onNodeWithText("Select text").assertIsDisplayed()
    assertFalse(
      "Describe image must be hidden when AICore is unavailable",
      rule.onAllNodesWithText("Describe image").fetchSemanticsNodes().isNotEmpty(),
    )
    assertFalse(
      "Suggest rename must be hidden when AICore is unavailable",
      rule.onAllNodesWithText("Suggest rename").fetchSemanticsNodes().isNotEmpty(),
    )

    rule.onNodeWithText("Select text").performClick()
    idle(harness)
    assertEquals(1, fakeClient.ocrCalls.get())
    rule
      .onNodeWithText("Invoice #402", substring = true, useUnmergedTree = true)
      .assertIsDisplayed()
  }

  @Test
  fun virtualCollectionRenameResolvesRealParentCollisionsRemapsCacheOnUndoAndBlocksBinaryTextMasquerade() {
    val fakeClient =
      FakeQuickLookAiClient().apply {
        nextDescription = "A photo of a sunset over coral reef."
      }
    BrowserViewModel.quickLookAiClientFactory = { fakeClient }
    val harness = VmHarness().also { h = it }
    harness.vm.setAiFeaturesEnabled(true)

    // Create two sibling files in Vacation/: only IMG_5555.png is starred, while
    // sunset-over-coral-reef.png is NOT in Starred.
    val starredImg = writePngFile(harness, "Vacation/IMG_5555.png")
    writePngFile(harness, "Vacation/sunset-over-coral-reef.png", color = Color.RED)
    SharedUi.updateMarks { it.copy(starred = setOf(starredImg.path)) }

    harness.navigate(FsPath.STARRED_ROOT)
    harness.vm.setSelection(setOf(starredImg.path))
    harness.vm.toggleQuickLook()

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    // Trigger Suggest rename from Starred virtual collection -> must detect unstarred sibling
    // collision on disk (-2.png)
    rule.onNodeWithContentDescription("AI actions").performClick()
    rule.waitForIdle()
    rule.onNodeWithText("Suggest rename").performClick()
    idle(harness)

    assertEquals(1, fakeClient.describeCalls.get())
    val renameDialog = harness.s.dialog as? Dialog.Rename
    assertNotNull("Expected Rename dialog from Starred Quick Look", renameDialog)
    assertEquals(
      "Suggest rename from virtual collection must avoid colliding with unstarred sibling in real parent folder",
      "sunset-over-coral-reef-2.png",
      renameDialog!!.name,
    )

    // Confirm rename, then Undo -> cached AI description must remap back to IMG_5555.png without
    // re-running inference
    rule.onAllNodesWithText("Rename").onLast().performClick()
    idle(harness)
    val renamedFile = File(harness.pathOf("Vacation/sunset-over-coral-reef-2.png"))
    assertTrue(renamedFile.isFile)

    harness.vm.closeQuickLook()
    idle(harness)
    harness.vm.undo()
    idle(harness)
    assertTrue("Original file must be restored after Undo", starredImg.isFile)

    harness.navigate(harness.pathOf("Vacation"))
    harness.select("Vacation/IMG_5555.png")
    harness.vm.toggleQuickLook()
    idle(harness)

    rule.onNodeWithContentDescription("AI actions").performClick()
    rule.waitForIdle()
    rule.onNodeWithText("Describe image").performClick()
    idle(harness)
    assertEquals(
      "Undo must remap cached description back to original filename",
      1,
      fakeClient.describeCalls.get(),
    )
    rule.onNodeWithText("A photo of a sunset over coral reef.").assertIsDisplayed()

    // Binary ELF masquerading as .txt must be rejected before ever calling Summarizer
    harness.vm.closeQuickLook()
    idle(harness)
    val binaryTxt =
      File(harness.root, "Notes/corrupt.txt").apply {
        parentFile?.mkdirs()
        writeBytes(
          byteArrayOf(
            0x7F,
            'E'.code.toByte(),
            'L'.code.toByte(),
            'F'.code.toByte(),
            0x00,
            0x01,
            0x02,
          ),
        )
      }
    assertTrue(binaryTxt.isFile)
    harness.navigate(harness.pathOf("Notes"))
    harness.select("Notes/corrupt.txt")
    harness.vm.toggleQuickLook()
    idle(harness)

    rule.onNodeWithContentDescription("AI actions").performClick()
    rule.waitForIdle()
    rule.onNodeWithText("Summarize document").performClick()
    idle(harness)

    assertEquals(
      "Binary masquerade must never be sent to Summarizer",
      0,
      fakeClient.summarizeCalls.get(),
    )
    assertTrue(harness.vm.quickLookAi.state.value.panel is QuickLookAiPanelState.Error)
    rule.onNodeWithText("Couldn't complete AI action", substring = true).assertIsDisplayed()
  }

  @Test
  fun aiFeaturesDefaultToDisabledHidingSparkleAndCanBeToggledInSettingsWithOnDevicePrivacyNotice() {
    val fakeClient = FakeQuickLookAiClient()
    BrowserViewModel.quickLookAiClientFactory = { fakeClient }
    val harness = VmHarness().also { h = it }

    // Out of the box, AI features must be disabled by default
    assertFalse("Expected AI features disabled by default", Settings(harness.app).aiFeaturesEnabled)
    assertFalse(harness.vm.quickLookAi.state.value.aiFeaturesEnabled)

    writePngFile(harness, "DefaultOff/1_photo.png")
    harness.file("DefaultOff/2_notes.txt", "Document content while AI features are disabled.")
    harness.navigate(harness.pathOf("DefaultOff"))
    harness.select("DefaultOff/1_photo.png")
    harness.vm.toggleQuickLook()

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    // ✨ button is hidden on image Quick Look and no ML Kit / AICore probes run while disabled
    rule.onAllNodes(hasContentDescription("AI actions")).assertCountEquals(0)
    harness.vm.quickLookMove(1)
    idle(harness)
    // ✨ button is also hidden on text Quick Look
    rule.onAllNodes(hasContentDescription("AI actions")).assertCountEquals(0)
    assertEquals(
      "No ML Kit availability probes should run while AI features are disabled",
      0,
      fakeClient.availabilityChecks.get(),
    )

    // Open Settings -> Files & View: verify default-off toggle and local on-device privacy
    // disclosure
    harness.vm.closeQuickLook()
    harness.vm.showSettings(SettingsSection.FilesAndView)
    idle(harness)

    rule.onNodeWithText("On-device AI").assertIsDisplayed()
    rule.onNodeWithText("Enable AI features").assertIsDisplayed()
    rule.onNodeWithText("run locally using on-device models", substring = true).assertIsDisplayed()
    rule
      .onNodeWithText(
        "neither your files nor their contents are uploaded to the cloud",
        substring = true,
      )
      .assertIsDisplayed()

    val aiToggle = rule.onAllNodes(isToggleable())[0]
    aiToggle.assertIsOff()

    // Enable AI features in Settings UI
    rule.onNodeWithText("Enable AI features").performClick()
    idle(harness)
    aiToggle.assertIsOn()
    assertTrue(Settings(harness.app).aiFeaturesEnabled)

    // Reopen Quick Look -> ✨ button is now visible; disabling hides both the panel and the ✨ button
    harness.vm.closeSettings()
    harness.select("DefaultOff/1_photo.png")
    harness.vm.toggleQuickLook()
    idle(harness)

    rule.onNodeWithContentDescription("AI actions").assertIsDisplayed().performClick()
    rule.waitForIdle()
    rule.onNodeWithText("Describe image").performClick()
    idle(harness)
    rule
      .onNodeWithText("A photo of a golden retriever playing on a sunny beach.")
      .assertIsDisplayed()

    harness.vm.setAiFeaturesEnabled(false)
    idle(harness)
    rule.onAllNodes(hasContentDescription("AI actions")).assertCountEquals(0)
    assertEquals(
      0,
      rule
        .onAllNodesWithText("A photo of a golden retriever playing on a sunny beach.")
        .fetchSemanticsNodes()
        .size,
    )
  }

  @Test
  @Config(sdk = [35], qualifiers = "w360dp-h800dp-port-xhdpi")
  fun compactPhoneQuickLookHidesSparkleWhenDisabledAndShowsItWhenEnabled() {
    val fakeClient = FakeQuickLookAiClient()
    BrowserViewModel.quickLookAiClientFactory = { fakeClient }
    val harness = VmHarness().also { h = it }
    writePngFile(harness, "Compact/poster.png")
    harness.navigate(harness.pathOf("Compact"))
    harness.select("Compact/poster.png")
    harness.vm.toggleQuickLook()

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    // Disabled by default on compact phone Quick Look header too
    rule.onAllNodes(hasContentDescription("AI actions")).assertCountEquals(0)

    // Turning on AI features reveals ✨ button immediately on compact phone Quick Look header
    harness.vm.setAiFeaturesEnabled(true)
    idle(harness)
    rule
      .onNodeWithContentDescription("AI actions")
      .assertIsDisplayed()
      .assertWidthIsAtLeast(48.dp)
      .assertHeightIsAtLeast(48.dp)
  }

  @Test
  fun realImageDescriberOptionsBuilderSucceedsWithApplicationContext() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val options = MlKitQuickLookAiClient.buildImageDescriberOptions(context)
    assertNotNull("ImageDescriberOptions must build cleanly with non-null Context", options)
  }

  @Test
  fun rightClickContextMenuExposesSummarizeAndImageAiFlyoutUnderOpenWithWhenEnabled() {
    val fakeClient =
      FakeQuickLookAiClient().apply {
        nextDescription =
          "The image is a promotional poster for 'The Legend of Korra In Concert,' featuring the main character Korra in a dynamic pose surrounded by stylized depictions of fire and water, suggesting a concert experience based on the animated series."
      }
    BrowserViewModel.quickLookAiClientFactory = { fakeClient }
    val harness = VmHarness().also { h = it }
    harness.file("Ctx/report.md", "# Quarterly Summary\nAll milestones delivered on time.")
    writePngFile(harness, "Ctx/korra_tile.png")
    harness.navigate(harness.pathOf("Ctx"))

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    val docEntry = harness.s.active.entries.single { it.name == "report.md" }
    val imgEntry = harness.s.active.entries.single { it.name == "korra_tile.png" }

    // 1) Disabled by default -> no AI items in right-click context menu
    harness.select("Ctx/report.md")
    val disabledDocLabels =
      fileMenu(harness.vm, harness.s, docEntry).filterIsInstance<MenuEntry.Item>().map { it.label }
    assertFalse(disabledDocLabels.contains("Summarize document"))
    harness.select("Ctx/korra_tile.png")
    val disabledImgLabels =
      fileMenu(harness.vm, harness.s, imgEntry).filterIsInstance<MenuEntry.Item>().map { it.label }
    assertFalse(disabledImgLabels.contains("AI actions"))

    // 2) Enable AI features -> capabilities probe automatically even before Quick Look has ever
    // been opened
    harness.vm.setAiFeaturesEnabled(true)
    idle(harness)

    // Document right-click menu: "Summarize document" sits immediately under "Open with"
    harness.select("Ctx/report.md")
    val docItems = fileMenu(harness.vm, harness.s, docEntry).filterIsInstance<MenuEntry.Item>()
    val docOpenWithIdx = docItems.indexOfFirst { it.label == "Open with…" }
    assertTrue("Expected 'Open with' in document fileMenu", docOpenWithIdx >= 0)
    assertEquals("Summarize document", docItems[docOpenWithIdx + 1].label)

    docItems[docOpenWithIdx + 1].action()
    idle(harness)
    assertEquals(docEntry.path, harness.s.quickLook)
    assertEquals(1, fakeClient.summarizeCalls.get())
    rule.onNodeWithText("First key takeaway", substring = true).assertIsDisplayed()
    harness.vm.closeQuickLook()
    idle(harness)

    // Image right-click menu: "AI actions" flyout sits immediately under "Open with" (not flat
    // individual items)
    harness.select("Ctx/korra_tile.png")
    val imgItems = fileMenu(harness.vm, harness.s, imgEntry).filterIsInstance<MenuEntry.Item>()
    val imgOpenWithIdx = imgItems.indexOfFirst { it.label == "Open with…" }
    assertTrue("Expected 'Open with' in image fileMenu", imgOpenWithIdx >= 0)
    val aiFlyout = imgItems[imgOpenWithIdx + 1]
    assertEquals("AI actions", aiFlyout.label)
    assertNotNull(
      "Expected image AI actions to be a flyout submenu like Color tags",
      aiFlyout.submenu,
    )
    assertFalse(
      "Top-level image menu must not flatten Describe image",
      imgItems.any { it.label == "Describe image" },
    )
    assertFalse(
      "Top-level image menu must not flatten Suggest rename",
      imgItems.any { it.label == "Suggest rename" },
    )

    val subItems = aiFlyout.submenu!!.invoke().filterIsInstance<MenuEntry.Item>()
    assertEquals(listOf("Back", "Describe image", "Suggest rename"), subItems.map { it.label })

    // Invoke Suggest rename from right-click flyout -> opens Dialog.Rename directly without opening
    // Quick Look
    subItems.single { it.label == "Suggest rename" }.action()
    idle(harness)
    assertEquals(null, harness.s.quickLook)
    assertEquals(1, fakeClient.describeCalls.get())
    val renameDialog = harness.s.dialog as? Dialog.Rename
    assertNotNull("Expected Dialog.Rename from right-click Suggest rename", renameDialog)
    assertEquals("legend-of-korra-in-concert-poster.png", renameDialog!!.name)
    harness.vm.dismissDialog()
    idle(harness)

    // Invoke Describe image from right-click flyout -> reuses cached description (still 1 describe
    // call!)
    subItems.single { it.label == "Describe image" }.action()
    idle(harness)
    assertEquals(imgEntry.path, harness.s.quickLook)
    assertEquals(
      "Describe from context menu must reuse cached description",
      1,
      fakeClient.describeCalls.get(),
    )
    rule.onNodeWithText("The image is a promotional poster", substring = true).assertIsDisplayed()
  }

  @Test
  fun batchAiRenameStrictImageMenuWarningDialogAutoRenamesWithCollisionsAndSingleStepUndo() {
    val fakeClient =
      FakeQuickLookAiClient().apply {
        val responses =
          listOf(
            "A photo of a sunny beach at noon.",
            "A photo of a sunny beach at noon.",
            "A photo of a snow-capped mountain peak.",
          )
        describeOverride = { idx -> responses[(idx - 1).coerceIn(0, responses.lastIndex)] }
      }
    BrowserViewModel.quickLookAiClientFactory = { fakeClient }
    val harness = VmHarness().also { h = it }
    writePngFile(harness, "Trip/IMG_01.png", Color.BLUE)
    writePngFile(harness, "Trip/IMG_02.png", Color.GREEN)
    writePngFile(harness, "Trip/IMG_03.png", Color.RED)
    harness.file("Trip/notes.txt", "travel notes")
    harness.file("Trip/vector.svg", "<svg/>")
    harness.navigate(harness.pathOf("Trip"))

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    val img1 = harness.s.active.entries.single { it.name == "IMG_01.png" }

    // 1) Disabled by default -> Batch rename with AI hidden
    harness.select("Trip/IMG_01.png", "Trip/IMG_02.png", "Trip/IMG_03.png")
    assertFalse(
      fileMenu(harness.vm, harness.s, img1).filterIsInstance<MenuEntry.Item>().any {
        it.label.contains("with AI")
      },
    )

    // 2) Enable AI features
    harness.vm.setAiFeaturesEnabled(true)
    idle(harness)

    // Single image -> hidden
    harness.select("Trip/IMG_01.png")
    assertFalse(
      fileMenu(harness.vm, harness.s, img1).filterIsInstance<MenuEntry.Item>().any {
        it.label.contains("with AI")
      },
    )

    // Mixed selection (images + .txt) -> hidden (strict all-images only)
    harness.select("Trip/IMG_01.png", "Trip/IMG_02.png", "Trip/notes.txt")
    assertFalse(
      fileMenu(harness.vm, harness.s, img1).filterIsInstance<MenuEntry.Item>().any {
        it.label.contains("with AI")
      },
    )

    // Mixed selection (raster images + .svg) -> hidden
    harness.select("Trip/IMG_01.png", "Trip/IMG_02.png", "Trip/vector.svg")
    assertFalse(
      fileMenu(harness.vm, harness.s, img1).filterIsInstance<MenuEntry.Item>().any {
        it.label.contains("with AI")
      },
    )

    // 3) Select 3 raster images -> appears directly under "Batch rename 3 items…"
    harness.select("Trip/IMG_01.png", "Trip/IMG_02.png", "Trip/IMG_03.png")
    val menuItems = fileMenu(harness.vm, harness.s, img1).filterIsInstance<MenuEntry.Item>()
    val batchIdx = menuItems.indexOfFirst { it.label == "Batch rename 3 items…" }
    assertTrue("Expected standard Batch rename item", batchIdx >= 0)
    assertEquals("Batch rename 3 images with AI…", menuItems[batchIdx + 1].label)

    // Trigger Batch rename with AI -> shows warning dialog (without >15 large-batch notice)
    menuItems[batchIdx + 1].action()
    idle(harness)

    rule.onNodeWithText("Rename 3 images with AI?").assertIsDisplayed()
    rule.onNodeWithText("AI can make mistakes", substring = true).assertIsDisplayed()
    rule.onNodeWithText("Undo (Ctrl+Z)", substring = true).assertIsDisplayed()
    assertTrue(
      "Expected no large-batch quota banner for 3 images",
      rule.onAllNodesWithText("Large batch:", substring = true).fetchSemanticsNodes().isEmpty(),
    )

    // Confirm -> runs headlessly without opening Quick Look, deduplicates collisions, and records
    // one Undo step
    rule.onNodeWithText("Rename with AI").assertIsDisplayed().performClick()
    idle(harness)

    assertEquals("Batch AI rename must not open Quick Look", null, harness.s.quickLook)
    assertEquals(1, fakeClient.prepareCalls.get())
    assertEquals(3, fakeClient.describeCalls.get())
    assertTrue(File(harness.pathOf("Trip/sunny-beach-at-noon.png")).isFile)
    assertTrue(File(harness.pathOf("Trip/sunny-beach-at-noon-2.png")).isFile)
    assertTrue(File(harness.pathOf("Trip/snow-capped-mountain-peak.png")).isFile)
    assertFalse(File(harness.pathOf("Trip/IMG_01.png")).exists())
    assertTrue(harness.toasts().any { it == "Renamed 3 images with AI" })

    // Single Undo reverts all 3 images cleanly
    harness.vm.undo()
    idle(harness)
    assertTrue(File(harness.pathOf("Trip/IMG_01.png")).isFile)
    assertTrue(File(harness.pathOf("Trip/IMG_02.png")).isFile)
    assertTrue(File(harness.pathOf("Trip/IMG_03.png")).isFile)
  }

  @Test
  fun batchAiRenameLargeBatchShowsQuotaAndDownloadNoticeRetriesBusyAndStopsCleanlyOnQuotaWithUndo() {
    val fakeClient =
      FakeQuickLookAiClient(
          initialImageDescStatus = AiFeatureAvailability.Downloadable,
        )
        .apply {
          // Call 1: transient BUSY (retries cleanly), Call 2: img1 OK, Call 3: img2 OK, Call 4:
          // daily quota hit (stops batch)
          describeOverride = { idx ->
            when (idx) {
              1 ->
                throw QuickLookAiQuotaException(
                  QuickLookAiErrorClassifier.ERROR_CODE_BUSY,
                  retryDelayMillis = 1_500L,
                )
              2 -> "A photo of an alpine cabin."
              3 -> "A photo of a coastal lighthouse."
              else ->
                throw QuickLookAiQuotaException(
                  QuickLookAiErrorClassifier.ERROR_CODE_PER_APP_BATTERY_USE_QUOTA_EXCEEDED,
                  retryDelayMillis = 1_800_000L,
                )
            }
          }
        }
    BrowserViewModel.quickLookAiClientFactory = { fakeClient }
    val harness = VmHarness().also { h = it }
    harness.vm.quickLookAi.busyRetryDelayMapper = { 0L }
    harness.vm.setAiFeaturesEnabled(true)

    val relPaths = (1..16).map { i -> "Large/IMG_%02d.png".format(i) }
    relPaths.forEach { writePngFile(harness, it) }
    harness.navigate(harness.pathOf("Large"))
    harness.select(*relPaths.toTypedArray())

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    harness.vm.requestBatchAiRename()
    idle(harness)

    // Large batch (>15) + downloadable model displays both notices and "Download & rename" CTA
    rule.onNodeWithText("Rename 16 images with AI?").assertIsDisplayed()
    rule.onNodeWithText("Large batch:", substring = true).assertIsDisplayed()
    rule.onNodeWithText("Google Play Services", substring = true).assertIsDisplayed()
    rule.onNodeWithText("Download & rename").assertIsDisplayed().performClick()
    idle(harness)

    assertEquals(1, fakeClient.downloadCalls.get())
    assertEquals(
      "Should stop immediately on quota without continuing through remaining 13 images",
      4,
      fakeClient.describeCalls.get(),
    )
    assertTrue(File(harness.pathOf("Large/alpine-cabin.png")).isFile)
    assertTrue(File(harness.pathOf("Large/coastal-lighthouse.png")).isFile)
    assertTrue(
      "Unprocessed images must keep original names",
      File(harness.pathOf("Large/IMG_03.png")).isFile,
    )
    assertTrue(
      "Expected quota toast with retry minutes and partial count, got ${harness.toasts()}",
      harness.toasts().any {
        it == "On-device AI quota reached (try again in ~30 min) — renamed 2 of 16 images"
      },
    )

    // Partial progress must still be revertible via single Undo
    harness.vm.undo()
    idle(harness)
    assertTrue(File(harness.pathOf("Large/IMG_01.png")).isFile)
    assertTrue(File(harness.pathOf("Large/IMG_02.png")).isFile)
  }

  @Test
  fun auditRegressionsMultiFolderSearchBatchMidBatchDisableAndPaletteDismissal() {
    val fakeClient =
      FakeQuickLookAiClient().apply {
        nextDescription = "A photo of a sunny beach."
      }
    BrowserViewModel.quickLookAiClientFactory = { fakeClient }
    val harness = VmHarness().also { h = it }
    harness.vm.setAiFeaturesEnabled(true)

    // SubA already has an unselected "sunny-beach.png" on disk; SubB does not.
    writePngFile(harness, "SearchRoot/SubA/sunny-beach.png", Color.YELLOW)
    writePngFile(harness, "SearchRoot/SubA/IMG_01.png", Color.BLUE)
    writePngFile(harness, "SearchRoot/SubB/IMG_01.png", Color.GREEN)
    harness.navigate(harness.pathOf("SearchRoot"))

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    // 1) Recursive search matching IMG_01.png in both SubA and SubB
    harness.vm.setQuery("IMG_01")
    val deadline = System.nanoTime() + 5_000_000_000L
    while (System.nanoTime() < deadline && (harness.s.active.searchResults?.size ?: 0) < 2) {
      idle(harness)
    }
    assertEquals(2, harness.s.active.searchResults?.size)
    harness.select("SearchRoot/SubA/IMG_01.png", "SearchRoot/SubB/IMG_01.png")

    harness.vm.requestBatchAiRename()
    idle(harness)
    rule.onNodeWithText("Rename with AI").assertIsDisplayed().performClick()
    idle(harness)

    // SubA detects existing unselected SubA/sunny-beach.png -> SubA/sunny-beach-2.png;
    // SubB tracks its own folder independently -> SubB/sunny-beach.png (no false -2!).
    assertTrue(File(harness.pathOf("SearchRoot/SubA/sunny-beach.png")).isFile)
    assertTrue(File(harness.pathOf("SearchRoot/SubA/sunny-beach-2.png")).isFile)
    assertTrue(File(harness.pathOf("SearchRoot/SubB/sunny-beach.png")).isFile)

    // Single Undo restores both subfolders cleanly
    harness.vm.undo()
    idle(harness)
    assertTrue(File(harness.pathOf("SearchRoot/SubA/IMG_01.png")).isFile)
    assertTrue(File(harness.pathOf("SearchRoot/SubB/IMG_01.png")).isFile)

    harness.vm.setQuery("")
    idle(harness)

    // 2) Opening Quick Look + AI panel and dismissing via openPalette() (Ctrl+K) resets quickLookAi
    // state
    harness.navigate(harness.pathOf("SearchRoot/SubB"))
    harness.select("SearchRoot/SubB/IMG_01.png")
    harness.vm.toggleQuickLook()
    idle(harness)
    rule.onNodeWithContentDescription("AI actions").performClick()
    idle(harness)
    rule.onNodeWithText("Describe image").performClick()
    idle(harness)
    assertTrue(harness.vm.quickLookAi.state.value.isPanelOpen)

    harness.vm.openPalette()
    idle(harness)
    assertEquals(null, harness.s.quickLook)
    assertEquals(null, harness.vm.quickLookAi.state.value.activePath)
    assertFalse(harness.vm.quickLookAi.state.value.isPanelOpen)
    harness.vm.closePalette()
    idle(harness)

    // 3) Turning off global AI toggle mid-batch halts before mutating in-flight or remaining files,
    // keeping partial progress undoable
    writePngFile(harness, "MidBatch/A.png", Color.BLUE)
    writePngFile(harness, "MidBatch/B.png", Color.RED)
    writePngFile(harness, "MidBatch/C.png", Color.CYAN)
    harness.navigate(harness.pathOf("MidBatch"))
    var batchCall = 0
    fakeClient.describeOverride = {
      batchCall++
      if (batchCall == 2) {
        // While item B is mid-inference, user turns off Enable AI features
        harness.vm.setAiFeaturesEnabled(false)
      }
      "A photo of a forest trail $batchCall."
    }
    harness.select("MidBatch/A.png", "MidBatch/B.png", "MidBatch/C.png")
    harness.vm.requestBatchAiRename()
    idle(harness)
    rule.onNodeWithText("Rename with AI").assertIsDisplayed().performClick()
    idle(harness)

    // Item A renamed before toggle turned off; B (in-flight when disabled) and C (not started)
    // remain untouched
    assertFalse(File(harness.pathOf("MidBatch/A.png")).exists())
    assertTrue(File(harness.pathOf("MidBatch/B.png")).isFile)
    assertTrue(File(harness.pathOf("MidBatch/C.png")).isFile)
    assertEquals("Item C must not even start inference after AI toggle is disabled", 2, batchCall)

    // Completed item A is still revertible via single Undo
    harness.vm.undo()
    idle(harness)
    assertTrue(File(harness.pathOf("MidBatch/A.png")).isFile)
  }

  @OptIn(ExperimentalTestApi::class)
  @Test
  fun cancelOpMidBatchAiRenamePreservesUndoBlocksDanglingSymlinkAndEscapeClosesAiPanelFirst() {
    val fakeClient = FakeQuickLookAiClient()
    BrowserViewModel.quickLookAiClientFactory = { fakeClient }
    val harness = VmHarness().also { h = it }
    harness.vm.setAiFeaturesEnabled(true)

    writePngFile(harness, "CancelBatch/IMG_01.png", Color.BLUE)
    writePngFile(harness, "CancelBatch/IMG_02.png", Color.GREEN)
    writePngFile(harness, "CancelBatch/IMG_03.png", Color.RED)
    harness.navigate(harness.pathOf("CancelBatch"))

    rule.setContent {
      WayfinderTheme(false) {
        AppRoot(harness.vm)
      }
    }
    idle(harness)

    // 1) Cancelling the active batch AI rename via vm.cancelOp(id) mid-batch must preserve
    // Undo.Renames
    var callNum = 0
    fakeClient.describeOverride = {
      callNum++
      when (callNum) {
        1 -> "Blue kayak."
        2 -> {
          val activeId = harness.s.ops.firstOrNull()?.id
          assertNotNull("Expected active batch AI op in state.ops", activeId)
          harness.vm.cancelOp(activeId!!)
          "Green forest."
        }
        else -> "Red barn."
      }
    }

    harness.select("CancelBatch/IMG_01.png", "CancelBatch/IMG_02.png", "CancelBatch/IMG_03.png")
    harness.vm.requestBatchAiRename()
    idle(harness)
    rule.onNodeWithText("Rename with AI").assertIsDisplayed().performClick()
    idle(harness)

    assertFalse(
      "IMG_01 should have been renamed before cancelOp",
      File(harness.pathOf("CancelBatch/IMG_01.png")).exists(),
    )
    assertTrue(
      "IMG_01 renamed target should exist",
      File(harness.pathOf("CancelBatch/blue-kayak.png")).isFile,
    )
    assertTrue(
      "IMG_02 in-flight when cancelOp fired must remain untouched",
      File(harness.pathOf("CancelBatch/IMG_02.png")).isFile,
    )
    assertTrue(
      "IMG_03 must stay untouched after cancelOp",
      File(harness.pathOf("CancelBatch/IMG_03.png")).isFile,
    )
    assertTrue("Undo must be recorded for completed renames after cancelOp(id)", harness.s.canUndo)

    harness.vm.undo()
    idle(harness)
    assertTrue(
      "Undo after cancelOp must restore IMG_01.png",
      File(harness.pathOf("CancelBatch/IMG_01.png")).isFile,
    )
    assertFalse(File(harness.pathOf("CancelBatch/blue-kayak.png")).exists())

    // 2) Dangling symlink at destination must never be clobbered by batch AI rename
    val symlinkDir = File(harness.root, "SymlinkDest").apply { mkdirs() }
    writePngFile(harness, "SymlinkDest/IMG_A.png", Color.BLUE)
    writePngFile(harness, "SymlinkDest/IMG_B.png", Color.GREEN)
    val danglingTarget = File(symlinkDir, "nonexistent_target_xyz")
    val danglingLink = File(symlinkDir, "sunny-harbor.png")
    val linkCreated = runCatching {
      java.nio.file.Files.createSymbolicLink(danglingLink.toPath(), danglingTarget.toPath())
      true
    }
      .getOrDefault(false)
    if (linkCreated) {
      fakeClient.describeOverride = { idx ->
        if (idx == 1) "Sunny harbor." else "Mountain ridge."
      }
      harness.navigate(symlinkDir.path)
      harness.select("SymlinkDest/IMG_A.png", "SymlinkDest/IMG_B.png")
      harness.vm.requestBatchAiRename()
      idle(harness)
      rule.onNodeWithText("Rename with AI").assertIsDisplayed().performClick()
      idle(harness)
      assertTrue(
        "Dangling symlink at destination must remain untouched",
        java.nio.file.Files.isSymbolicLink(danglingLink.toPath()),
      )
      assertTrue(
        "Non-symlink sibling IMG_B should still rename cleanly",
        File(symlinkDir, "mountain-ridge.png").isFile,
      )
    }

    // 3) In Quick Look with AI panel open, first Escape closes ONLY the AI panel; second Escape
    // closes Quick Look
    fakeClient.describeOverride = null
    fakeClient.nextDescription = "A cozy wooden cabin in snow."
    harness.navigate(harness.pathOf("CancelBatch"))
    harness.select("CancelBatch/IMG_01.png")
    harness.vm.toggleQuickLook()
    idle(harness)
    rule.onNodeWithContentDescription("AI actions").performClick()
    idle(harness)
    rule.onNodeWithText("Describe image").performClick()
    idle(harness)
    assertTrue(harness.vm.quickLookAi.state.value.isPanelOpen)

    rule.onRoot().performKeyInput { pressKey(Key.Escape) }
    idle(harness)
    assertFalse(
      "First Escape should dismiss AI panel",
      harness.vm.quickLookAi.state.value.isPanelOpen,
    )
    assertNotNull("First Escape must keep Quick Look open", harness.s.quickLook)

    rule.onRoot().performKeyInput { pressKey(Key.Escape) }
    idle(harness)
    assertEquals("Second Escape closes Quick Look", null, harness.s.quickLook)
  }
}
