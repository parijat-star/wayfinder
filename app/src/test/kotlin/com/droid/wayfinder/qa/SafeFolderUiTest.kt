// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.content.Context
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.R
import com.droid.wayfinder.data.ColorTag
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.JceAesGcmTestCipher
import com.droid.wayfinder.data.OutboundDragResolver
import com.droid.wayfinder.data.SafeFolderAuth
import com.droid.wayfinder.data.SafeFolderDragGrantRegistry
import com.droid.wayfinder.data.SafeFolderManager
import com.droid.wayfinder.data.SafeLockType
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.FocusCoordinator
import com.droid.wayfinder.ui.LocalFocusCoordinator
import com.droid.wayfinder.ui.MenuEntry
import com.droid.wayfinder.ui.SafeFolderDialog
import com.droid.wayfinder.ui.SafeFolderLockReason
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.UiEvent
import com.droid.wayfinder.ui.fileMenu
import com.droid.wayfinder.ui.lockSafeFolder
import com.droid.wayfinder.ui.onSafeFolderAppStopped
import com.droid.wayfinder.ui.openSafeFolder
import com.droid.wayfinder.ui.requestChangeSafeFolderLock
import com.droid.wayfinder.ui.requestMoveOutOfSafeFolder
import com.droid.wayfinder.ui.requestMoveSelectionToSafeFolder
import com.droid.wayfinder.ui.requestResetSafeFolder
import com.droid.wayfinder.ui.setShowSafeFolderInSidebar
import com.droid.wayfinder.ui.theme.WayfinderTheme
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class SafeFolderUiTest {
  @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
  private var h: VmHarness? = null

  @Before
  fun setUp() {
    runCatching {
      val field = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
      (field.get(null) as? MutableMap<*, *>)?.clear()
    }
    MainActivity.hasAccessOverride = { true }
    SafeFolderAuth.testCipherOverride = JceAesGcmTestCipher()
    SafeFolderAuth.testIterationsOverride = 1_500
    SafeFolderDragGrantRegistry.clearForTesting()
    SafeFolderManager.clearInstancesForTesting()
    OutboundDragResolver.invalidateCache()
    val app = ApplicationProvider.getApplicationContext<Context>()
    app
      .getSharedPreferences(SafeFolderAuth.PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()
    File(app.filesDir, SafeFolderManager.VAULT_DIR_NAME).deleteRecursively()
  }

  @After
  fun tearDown() {
    MainActivity.hasAccessOverride = null
    h?.close()
    SafeFolderDragGrantRegistry.clearForTesting()
    SafeFolderManager.clearInstancesForTesting()
    SafeFolderAuth.testCipherOverride = null
    SafeFolderAuth.testIterationsOverride = null
    val app = ApplicationProvider.getApplicationContext<Context>()
    app
      .getSharedPreferences(SafeFolderAuth.PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .clear()
      .commit()
    File(app.filesDir, SafeFolderManager.VAULT_DIR_NAME).deleteRecursively()
  }

  private fun idle(harness: VmHarness) {
    rule.waitForIdle()
    harness.settle()
    rule.waitForIdle()
  }

  private fun isWindowFlagSecure(): Boolean {
    val flags = rule.activity.window.attributes.flags
    return (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
  }

  private fun scrollSidebarToKey(harness: VmHarness, itemKey: String) {
    val trashLabel = harness.app.getString(R.string.nav_trash)
    val recentsLabel = harness.app.getString(R.string.nav_recents)
    val sidebarListMatcher =
      hasScrollToKeyAction() and
        (hasAnyDescendant(hasText(recentsLabel)) or hasAnyDescendant(hasText(trashLabel)))
    rule.onNode(sidebarListMatcher).performScrollToKey(itemKey)
    idle(harness)
  }

  @Test
  fun setupRequiresDisclaimerAck_movesPurgeIndexes_reauthRequiredEveryAccess_andResetWipesVault() {
    val harness = VmHarness().also { h = it }
    val focusCoord = FocusCoordinator()
    rule.setContent {
      CompositionLocalProvider(LocalFocusCoordinator provides focusCoord) {
        WayfinderTheme(false) {
          AppRoot(harness.vm)
        }
      }
    }
    idle(harness)

    val docsDir = harness.dir("Docs")
    val contractFile = harness.file("Docs/contract.txt", "confidential terms")
    harness.dir("Docs/Receipts")
    val receiptFile = harness.file("Docs/Receipts/q4.txt", "receipt-42")
    val docsPath = docsDir.path
    val contractPath = contractFile.path
    val receiptsPath = harness.pathOf("Docs/Receipts")

    harness.navigate(docsPath)
    idle(harness)
    assertFalse("Window must not set FLAG_SECURE during normal browsing", isWindowFlagSecure())

    // 1. Clicking Safe Folder in the Sidebar opens Setup with all mandatory disclaimers.
    val safeFolderLabel = harness.app.getString(R.string.nav_safe_folder)
    scrollSidebarToKey(harness, "safe_folder")
    rule.onNodeWithText(safeFolderLabel).performClick()
    idle(harness)

    assertTrue(
      "Expected Setup dialog on first open",
      harness.s.safeFolderDialog is SafeFolderDialog.Setup,
    )
    assertTrue(
      "FLAG_SECURE must be active while Safe Folder Setup dialog is open",
      isWindowFlagSecure(),
    )

    val noRecoveryText = "• " + harness.app.getString(R.string.safe_folder_disclaimer_no_recovery)
    val uninstallText = "• " + harness.app.getString(R.string.safe_folder_disclaimer_uninstall)
    val sandboxText =
      "• " + harness.app.getString(R.string.safe_folder_disclaimer_unencrypted_sandbox)
    assertTrue(rule.onAllNodesWithText(noRecoveryText).fetchSemanticsNodes().isNotEmpty())
    assertTrue(rule.onAllNodesWithText(uninstallText).fetchSemanticsNodes().isNotEmpty())
    assertTrue(rule.onAllNodesWithText(sandboxText).fetchSemanticsNodes().isNotEmpty())

    rule.onNodeWithTag("safe_setup_submit").assertIsNotEnabled()
    rule.onNodeWithTag("safe_setup_secret").performTextInput("2580")
    rule.onNodeWithTag("safe_setup_confirm").performTextInput("2580")
    idle(harness)

    // Still disabled until the user explicitly checks the disclaimer acknowledgment checkbox.
    rule.onNodeWithTag("safe_setup_submit").assertIsNotEnabled()
    rule.onNodeWithTag("safe_setup_ack_checkbox").performScrollTo().performClick()
    idle(harness)
    rule.onNodeWithTag("safe_setup_submit").assertIsEnabled()
    rule.onNodeWithTag("safe_setup_submit").performClick()
    idle(harness)

    // Setup opens Safe Folder unlocked.
    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)
    assertTrue(harness.s.safeFolderConfigured)
    assertTrue(harness.s.safeFolderUnlockedTabIds.contains(harness.s.active.id))
    assertTrue(
      "FLAG_SECURE must remain active while viewing unlocked Safe Folder",
      isWindowFlagSecure(),
    )

    // Lock via the Safe Folder banner button: tab stays open in locked state, entries scrubbed,
    // FLAG_SECURE clears.
    rule.onNodeWithTag("safe_banner_lock").performClick()
    idle(harness)
    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)
    assertTrue(harness.s.safeFolderUnlockedTabIds.isEmpty())
    assertTrue(harness.s.active.entries.isEmpty())
    assertEquals(SafeFolderLockReason.Manual, harness.s.safeFolderLockReasons[harness.s.active.id])
    assertFalse("FLAG_SECURE must clear once Safe Folder locks", isWindowFlagSecure())
    rule.onNodeWithTag("safe_folder_locked_pane").assertIsDisplayed()
    rule.onNodeWithTag("safe_locked_unlock_btn").assertIsDisplayed()

    // Navigate back to Docs for Step 2.
    harness.navigate(docsPath)
    idle(harness)
    assertEquals(docsPath, harness.s.active.path)

    // 2. Star, tag, and pin items in public storage, then move them into Safe Folder.
    harness.vm.toggleStar(listOf(contractPath, receiptFile.path))
    harness.vm.toggleTag(ColorTag.entries.first(), listOf(contractPath))
    harness.vm.pin(receiptsPath)
    idle(harness)
    assertTrue(contractPath in SharedUi.marks.value.starred)
    assertTrue(contractPath in SharedUi.marks.value.tags)
    assertTrue(receiptsPath in harness.s.pins)

    harness.select("Docs/contract.txt", "Docs/Receipts")
    idle(harness)
    val contractEntry = harness.s.active.entries.first { it.path == contractPath }
    val localMenuLabels =
      fileMenu(harness.vm, harness.s, contractEntry).filterIsInstance<MenuEntry.Item>().map {
        it.label
      }
    assertTrue(
      "Local file context menu must offer Move to Safe Folder",
      harness.app.getString(R.string.action_move_to_safe_folder) in localMenuLabels,
    )

    harness.vm.requestMoveSelectionToSafeFolder()
    idle(harness)
    assertTrue(
      "Moving into Safe Folder must prompt authentication",
      harness.s.safeFolderDialog is SafeFolderDialog.Authenticate,
    )
    assertTrue("Source file must not move before authentication succeeds", contractFile.exists())

    // Wrong PIN rejected; files remain untouched in public storage.
    rule.onNodeWithTag("safe_auth_secret").performTextInput("0000")
    rule.onNodeWithTag("safe_auth_submit").performClick()
    idle(harness)
    assertTrue(harness.s.safeFolderDialog is SafeFolderDialog.Authenticate)
    assertTrue(contractFile.exists())

    // Authenticate with the real PIN to complete the move.
    rule.onNodeWithTag("safe_auth_secret").performTextInput("2580")
    rule.onNodeWithTag("safe_auth_submit").performClick()
    idle(harness)

    assertNull(harness.s.safeFolderDialog)
    assertFalse("Moved file must be deleted from public storage", contractFile.exists())
    assertFalse("Moved folder must be deleted from public storage", File(receiptsPath).exists())
    assertEquals(
      "Completing a move must not navigate into or leave Safe Folder unlocked",
      docsPath,
      harness.s.active.path,
    )
    assertTrue(
      "Safe Folder must stay locked after completing an inbound move",
      harness.s.safeFolderUnlockedTabIds.isEmpty(),
    )
    assertFalse("Undo must not record moves into Safe Folder", harness.s.canUndo)

    // Stars, color tags, and sidebar pins for moved paths (and nested descendants) must be purged.
    assertFalse(contractPath in SharedUi.marks.value.starred)
    assertFalse(receiptFile.path in SharedUi.marks.value.starred)
    assertFalse(contractPath in SharedUi.marks.value.tags)
    assertFalse(receiptsPath in harness.s.pins)

    val vaultItemsDir = File(harness.app.filesDir, "${SafeFolderManager.VAULT_DIR_NAME}/items")
    assertTrue(
      "Items must reside inside private filesDir/safe_folder/items",
      vaultItemsDir.isDirectory && (vaultItemsDir.list()?.size ?: 0) == 2,
    )

    // 3. Accessing Safe Folder requires re-authentication EVERY time, even in the same session.
    scrollSidebarToKey(harness, "safe_folder")
    rule.onNodeWithText(safeFolderLabel).performClick()
    idle(harness)
    assertTrue(
      "Opening Safe Folder must prompt authentication",
      harness.s.safeFolderDialog is SafeFolderDialog.Authenticate,
    )

    rule.onNodeWithTag("safe_auth_secret").performTextInput("2580")
    rule.onNodeWithTag("safe_auth_submit").performClick()
    idle(harness)

    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)
    assertEquals(setOf("Receipts", "contract.txt"), harness.names().toSet())
    assertTrue(isWindowFlagSecure())

    // Inside Safe Folder: external Open with / Share / Star / Pin are omitted, and Open uses Quick
    // Look in-process.
    val safeContract = harness.s.active.entries.first { it.name == "contract.txt" }
    val safeReceipts = harness.s.active.entries.first { it.name == "Receipts" }
    val safeMenuLabels =
      fileMenu(harness.vm, harness.s, safeContract).filterIsInstance<MenuEntry.Item>().map {
        it.label
      }
    assertTrue(harness.app.getString(R.string.action_move_out_of_safe_folder) in safeMenuLabels)
    assertFalse(harness.app.getString(R.string.action_open_with) in safeMenuLabels)
    assertFalse(harness.app.getString(R.string.action_share) in safeMenuLabels)
    assertFalse(harness.app.getString(R.string.action_add_to_starred) in safeMenuLabels)

    harness.events.clear()
    harness.vm.open(safeContract)
    idle(harness)
    assertEquals(
      "Opening a file inside Safe Folder must open in-process Quick Look",
      safeContract.path,
      harness.s.quickLook,
    )
    assertFalse(
      "Must never emit external UiEvent.OpenFile for Safe Folder files",
      harness.events.any { it is UiEvent.OpenFile },
    )
    harness.vm.closeQuickLook()
    idle(harness)

    // Verify subfolder hierarchy was preserved inside Safe Folder and breadcrumbs hide slot_
    // segments.
    harness.navigate(safeReceipts.path)
    idle(harness)
    assertEquals(listOf("q4.txt"), harness.names())
    assertEquals(
      listOf(safeFolderLabel, "Receipts"),
      FsPath.breadcrumbs(safeReceipts.path, harness.s.rootLabels).map { it.first },
    )

    // Navigating away to any non-safe folder immediately locks Safe Folder; returning requires
    // fresh auth!
    harness.navigate(docsPath)
    idle(harness)
    assertTrue(
      "Leaving Safe Folder must revoke unlock state immediately",
      harness.s.safeFolderUnlockedTabIds.isEmpty(),
    )
    assertFalse("FLAG_SECURE must clear after leaving Safe Folder", isWindowFlagSecure())

    scrollSidebarToKey(harness, "safe_folder")
    rule.onNodeWithText(safeFolderLabel).performClick()
    idle(harness)
    assertTrue(
      "Re-entering Safe Folder in the same session must prompt authentication again",
      harness.s.safeFolderDialog is SafeFolderDialog.Authenticate,
    )
    rule.onNodeWithTag("safe_auth_secret").performTextInput("2580")
    rule.onNodeWithTag("safe_auth_submit").performClick()
    idle(harness)
    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)

    // App backgrounding (ON_STOP) locks Safe Folder in place, scrubs entries, and shows locked pane
    // with reason + Unlock button.
    harness.vm.onSafeFolderAppStopped()
    idle(harness)
    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)
    assertTrue(harness.s.safeFolderUnlockedTabIds.isEmpty())
    assertTrue(harness.s.active.entries.isEmpty())
    assertEquals(
      SafeFolderLockReason.AppBackgrounded,
      harness.s.safeFolderLockReasons[harness.s.active.id],
    )
    assertFalse(isWindowFlagSecure())
    rule.onNodeWithTag("safe_folder_locked_pane").assertIsDisplayed()
    rule
      .onNodeWithText(harness.app.getString(R.string.safe_folder_locked_reason_background))
      .assertIsDisplayed()

    // Clicking Unlock prompts auth (with autofill disabled via ContentDataType.None +
    // isSensitiveData) and unlocks in place.
    rule.onNodeWithTag("safe_locked_unlock_btn").performClick()
    idle(harness)
    assertTrue(harness.s.safeFolderDialog is SafeFolderDialog.Authenticate)
    val authNodeCfg = rule.onNodeWithTag("safe_auth_secret").fetchSemanticsNode().config
    assertEquals(ContentDataType.None, authNodeCfg[SemanticsProperties.ContentDataType])
    assertTrue(SemanticsProperties.IsSensitiveData in authNodeCfg)
    rule.onNodeWithTag("safe_auth_secret").performTextInput("2580")
    rule.onNodeWithTag("safe_auth_submit").performClick()
    idle(harness)
    val safeTabId = harness.s.active.id
    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)
    assertTrue(safeTabId in harness.s.safeFolderUnlockedTabIds)

    // Opening another tab while Wayfinder stays in the foreground keeps the Safe Folder tab open
    // and unlocked.
    harness.vm.newTab(docsPath, activate = true)
    idle(harness)
    val bgSafeTab = harness.s.tabs.first { it.id == safeTabId }
    assertEquals(FsPath.SAFE_ROOT, bgSafeTab.path)
    assertTrue(
      "Safe Folder tab must stay unlocked when switching tabs in foreground",
      safeTabId in harness.s.safeFolderUnlockedTabIds,
    )
    assertFalse("FLAG_SECURE must clear while viewing a non-Safe Folder tab", isWindowFlagSecure())
    harness.vm.closeTab(harness.s.active.id)
    idle(harness)
    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)
    assertTrue(isWindowFlagSecure())

    // 4. Move item out of Safe Folder, change lock from PIN to Password, hide/show sidebar, and
    // reset.

    val contractToRestore = harness.s.active.entries.first { it.name == "contract.txt" }
    harness.vm.setSelection(setOf(contractToRestore.path))
    harness.vm.requestMoveOutOfSafeFolder()
    idle(harness)
    assertTrue("Restored file must return to original public folder", contractFile.isFile)
    assertEquals("confidential terms", contractFile.readText())
    assertEquals(listOf("Receipts"), harness.names())
    assertFalse(harness.s.canUndo)

    // Change lock from PIN to Password.
    harness.vm.requestChangeSafeFolderLock()
    idle(harness)
    assertTrue(harness.s.safeFolderDialog is SafeFolderDialog.ChangeLock)
    rule.onNodeWithTag("safe_change_current").performTextInput("2580")
    rule
      .onNodeWithText(harness.app.getString(R.string.safe_folder_lock_type_password))
      .performClick()
    idle(harness)
    rule.onNodeWithTag("safe_change_new").performTextInput("VaultPass99!")
    rule.onNodeWithTag("safe_change_confirm").performTextInput("VaultPass99!")
    idle(harness)
    rule.onNodeWithTag("safe_change_submit").assertIsEnabled()
    rule.onNodeWithTag("safe_change_submit").performClick()
    idle(harness)

    assertNull(harness.s.safeFolderDialog)
    assertTrue(
      "Changing lock must lock Safe Folder so new credential is verified on next access",
      harness.s.safeFolderUnlockedTabIds.isEmpty(),
    )

    // Old PIN no longer unlocks; new Password unlocks.
    harness.vm.openSafeFolder()
    idle(harness)
    rule.onNodeWithTag("safe_auth_secret").performTextInput("2580")
    rule.onNodeWithTag("safe_auth_submit").performClick()
    idle(harness)
    assertTrue(harness.s.safeFolderDialog is SafeFolderDialog.Authenticate)

    rule.onNodeWithTag("safe_auth_secret").performTextInput("VaultPass99!")
    rule.onNodeWithTag("safe_auth_submit").performClick()
    idle(harness)
    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)
    harness.vm.lockSafeFolder()
    idle(harness)
    harness.navigate(docsPath)
    idle(harness)

    // Hide and re-show Safe Folder in the sidebar.
    harness.vm.setShowSafeFolderInSidebar(visible = false, fromSidebarMenu = true)
    idle(harness)
    assertFalse(harness.s.showSafeFolderInSidebar)
    scrollSidebarToKey(harness, "customize_sidebar")
    assertEquals(0, rule.onAllNodesWithText(safeFolderLabel).fetchSemanticsNodes().size)
    harness.vm.setShowSafeFolderInSidebar(visible = true)
    idle(harness)
    assertTrue(harness.s.showSafeFolderInSidebar)
    scrollSidebarToKey(harness, "safe_folder")
    rule.onNodeWithText(safeFolderLabel).assertIsDisplayed()

    // Reset Safe Folder requires authenticating (C3) before deleting remaining vault items.
    harness.vm.requestResetSafeFolder()
    idle(harness)
    assertNotNull(harness.s.safeFolderDialog as? SafeFolderDialog.ResetConfirm)
    rule.onNodeWithTag("safe_reset_confirm").assertIsNotEnabled()
    rule.onNodeWithTag("safe_reset_secret").performTextInput("VaultPass99!")
    idle(harness)
    rule.onNodeWithTag("safe_reset_confirm").assertIsEnabled()
    rule.onNodeWithTag("safe_reset_confirm").performClick()
    idle(harness)

    assertFalse(harness.s.safeFolderConfigured)
    assertTrue(
      "Resetting Safe Folder must delete all vaulted items",
      (vaultItemsDir.list()?.size ?: 0) == 0,
    )

    // Clicking Safe Folder after reset opens first-time Setup again.
    scrollSidebarToKey(harness, "safe_folder")
    rule.onNodeWithText(safeFolderLabel).performClick()
    idle(harness)
    assertTrue(harness.s.safeFolderDialog is SafeFolderDialog.Setup)
  }

  @Test
  fun dragAndDropRequiresAuth_outboundDragIsReadOnlyCopyRevokedOnLock_andPickerBlocksSafeFolder() {
    val harness = VmHarness().also { h = it }
    val focusCoord = FocusCoordinator()
    rule.setContent {
      CompositionLocalProvider(LocalFocusCoordinator provides focusCoord) {
        WayfinderTheme(false) {
          AppRoot(harness.vm)
        }
      }
    }
    idle(harness)

    val photosDir = harness.dir("Photos")
    val secretPhoto = harness.file("Photos/passport.jpg", "jpeg-bytes-payload")
    harness.navigate(photosDir.path)
    idle(harness)

    // Configure Safe Folder PIN and lock it.
    assertTrue(harness.vm.safeFolderAuth.setup(SafeLockType.Pin, "4815", "4815"))

    // 1. Drag-and-drop onto Safe Folder requires authentication before moving the file.
    harness.vm.dropOn(FsPath.SAFE_ROOT, listOf(secretPhoto.path), copy = false)
    idle(harness)
    assertTrue(
      "Drag-and-drop into Safe Folder must prompt authentication",
      harness.s.safeFolderDialog is SafeFolderDialog.Authenticate,
    )
    assertTrue("Dragged file must not move until authenticated", secretPhoto.exists())

    rule.onNodeWithTag("safe_auth_secret").performTextInput("4815")
    rule.onNodeWithTag("safe_auth_submit").performClick()
    idle(harness)

    assertFalse(
      "Authenticated drag-and-drop must move source out of public storage",
      secretPhoto.exists(),
    )
    assertTrue(
      "Completing inbound drag-and-drop must keep Safe Folder locked",
      harness.s.safeFolderUnlockedTabIds.isEmpty(),
    )

    // 2. Unlock Safe Folder and verify outbound drag payload uses read-only copy semantics and
    // revokes on lock.
    harness.vm.openSafeFolder()
    idle(harness)
    rule.onNodeWithTag("safe_auth_secret").performTextInput("4815")
    rule.onNodeWithTag("safe_auth_submit").performClick()
    idle(harness)
    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)

    val safePhoto = harness.s.active.entries.single { it.name == "passport.jpg" }
    val unlockedPayload =
      OutboundDragResolver.buildPayload(
        ctx = harness.app,
        paths = listOf(safePhoto.path),
        safeFolderUnlocked = true,
      )
    assertNotNull(unlockedPayload)
    assertTrue(
      "Unlocked Safe Folder outbound drag must emit a content URI",
      unlockedPayload!!.hasContentUris,
    )
    assertFalse(
      "External Safe Folder drag must be read-only (Copy) so drop targets cannot delete vault items",
      unlockedPayload.allWritable,
    )
    val dragUri = unlockedPayload.clipData.getItemAt(0).uri
    assertEquals("safe_drag", dragUri.pathSegments.firstOrNull())
    val readText =
      harness.app.contentResolver.openInputStream(dragUri)!!.bufferedReader().use { it.readText() }
    assertEquals("jpeg-bytes-payload", readText)
    assertTrue(
      "Write access to Safe Folder drag URI must always throw SecurityException",
      runCatching { harness.app.contentResolver.openOutputStream(dragUri, "w")?.close() }
        .exceptionOrNull() is SecurityException,
    )

    // Locking Safe Folder immediately revokes all temporary outbound drag grants.
    harness.vm.lockSafeFolder()
    idle(harness)
    assertTrue(
      "Locking Safe Folder must immediately revoke read access to outbound drag URIs",
      runCatching { harness.app.contentResolver.openInputStream(dragUri)?.close() }
        .exceptionOrNull() is SecurityException,
    )
    val lockedPayload =
      OutboundDragResolver.buildPayload(
        ctx = harness.app,
        paths = listOf(safePhoto.path),
        safeFolderUnlocked = false,
      )
    assertNotNull(lockedPayload)
    assertFalse(
      "Locked Safe Folder must never produce outbound content URIs",
      lockedPayload!!.hasContentUris,
    )

    // 3. Picker mode completely hides and blocks Safe Folder so external caller apps can never
    // browse or pick from it.
    harness.close()
    val pickerHarness =
      VmHarness(startExtras = mapOf(BrowserViewModel.EXTRA_PICKER to true)).also { h = it }
    assertNotNull(pickerHarness.s.picker)
    pickerHarness.events.clear()
    pickerHarness.vm.openSafeFolder()
    pickerHarness.settle()
    assertFalse(FsPath.isSafe(pickerHarness.s.active.path))
    assertNull(pickerHarness.s.safeFolderDialog)
    assertTrue(
      pickerHarness
        .toasts()
        .contains(pickerHarness.app.getString(R.string.toast_safe_folder_no_external_expose)),
    )
  }
}
