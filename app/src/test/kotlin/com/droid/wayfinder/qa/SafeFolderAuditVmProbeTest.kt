// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.R
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.InboundContentItem
import com.droid.wayfinder.data.InboundDropPlan
import com.droid.wayfinder.data.InboundDropResolver
import com.droid.wayfinder.data.JceAesGcmTestCipher
import com.droid.wayfinder.data.SafeFolderAuth
import com.droid.wayfinder.data.SafeFolderDragGrantRegistry
import com.droid.wayfinder.data.SafeFolderManager
import com.droid.wayfinder.data.SafeLockType
import com.droid.wayfinder.data.WayfinderFileDragRegistry
import com.droid.wayfinder.ui.SafeAuthPurpose
import com.droid.wayfinder.ui.SafeDeviceCredentialPurpose
import com.droid.wayfinder.ui.SafeFolderDialog
import com.droid.wayfinder.ui.SafeFolderLockReason
import com.droid.wayfinder.ui.UiEvent
import com.droid.wayfinder.ui.confirmDangerousMoveToSafeFolder
import com.droid.wayfinder.ui.confirmResetSafeFolder
import com.droid.wayfinder.ui.handleCrossWindowSafeDragOut
import com.droid.wayfinder.ui.lockSafeFolder
import com.droid.wayfinder.ui.onSafeFolderAppStopped
import com.droid.wayfinder.ui.onSafeFolderDeviceCredentialResult
import com.droid.wayfinder.ui.openSafeFolder
import com.droid.wayfinder.ui.recordSafeFolderUserActivity
import com.droid.wayfinder.ui.requestExportSafeFolderBackup
import com.droid.wayfinder.ui.requestImportItemsToSafeFolder
import com.droid.wayfinder.ui.requestMovePathsToSafeFolder
import com.droid.wayfinder.ui.requestResetSafeFolder
import com.droid.wayfinder.ui.setSafeFolderIdleTimeout
import com.droid.wayfinder.ui.submitExportSafeFolderBackup
import com.droid.wayfinder.ui.submitSafeFolderAuth
import com.droid.wayfinder.ui.toggleResetSafeFolderForgotMode
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Audit proof & regression tests at ViewModel level (C3, H1, M2, M5, M7, M9). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class SafeFolderAuditVmProbeTest {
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
    WayfinderFileDragRegistry.clearForTesting()
    SafeFolderManager.clearInstancesForTesting()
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
    WayfinderFileDragRegistry.clearForTesting()
    SafeFolderManager.clearInstancesForTesting()
    SafeFolderAuth.testCipherOverride = null
    SafeFolderAuth.testIterationsOverride = null
  }

  private fun vaultFiles(harness: VmHarness): List<String> =
    File(harness.app.filesDir, SafeFolderManager.VAULT_DIR_NAME)
      .walkTopDown()
      .filter { it.isFile && !it.name.startsWith(".") }
      .map { it.name }
      .toList()

  /**
   * P4 (H1): an inbound drop/import onto Safe Folder (while not viewing it) must land in the vault
   * after auth, without misleading "Moved" toast if original remains.
   */
  @Test
  fun probe4_importWhileSafeFolderNotVisibleMustSucceed() {
    val harness = VmHarness().also { h = it }
    harness.settle()
    assertTrue(harness.vm.safeFolderAuth.setup(SafeLockType.Pin, "4815", "4815"))
    val photo = harness.file("Pictures/passport.jpg", "jpeg")
    harness.vm.requestImportItemsToSafeFolder(
      listOf(
        InboundContentItem(Uri.fromFile(photo), "passport.jpg", false, localPath = photo.path),
      ),
      FsPath.SAFE_ROOT,
    )
    harness.settle()
    assertTrue(harness.s.safeFolderDialog is SafeFolderDialog.Authenticate)
    harness.vm.submitSafeFolderAuth("4815")
    harness.settle()
    harness.until(4000, "op done") { harness.s.ops.isEmpty() }
    val inVault = vaultFiles(harness)
    assertTrue(
      "IMPORT BROKEN: vault=$inVault, original exists=${photo.exists()}, toasts=${harness.toasts()}",
      "passport.jpg" in inVault,
    )
    // If it did import as a copy, the UI must not claim "Moved" while the public original is still
    // there.
    val claimsMoved = harness.toasts().any { it.contains("Moved", ignoreCase = true) }
    assertTrue(
      "MISLEADING: toast claims moved (${harness.toasts()}) but public original still exists=${photo.exists()}",
      !(claimsMoved && photo.exists()),
    )
  }

  /**
   * P5 (C3): wiping every Safe Folder file must require proof of authority (PIN/password or device
   * credential + RESET).
   */
  @Test
  fun probe5_resetMustRequireAuthentication() {
    val harness = VmHarness().also { h = it }
    harness.settle()
    assertTrue(harness.vm.safeFolderAuth.setup(SafeLockType.Pin, "4815", "4815"))
    val vault =
      File(
        harness.app.filesDir,
        "${SafeFolderManager.VAULT_DIR_NAME}/items/slot_0123456789abcdef0123456789abcdef/payload",
      )
    vault.mkdirs()
    File(vault, "will.pdf").writeText("last will")
    File(vault.parentFile, ".meta")
      .writeText(
        """{"v":1,"rootName":"will.pdf","origPath":"","addedAtMs":1,"origModifiedMs":1,"isDir":false}""",
      )
    harness.vm.requestResetSafeFolder()
    harness.settle()
    harness.vm.confirmResetSafeFolder() // no PIN was ever entered
    harness.settle()
    assertTrue(
      "UNAUTHENTICATED WIPE: Reset deleted all Safe Folder files without any credential (remaining=${vaultFiles(harness)})",
      "will.pdf" in vaultFiles(harness),
    )

    // Forgot-PIN path requires BOTH device credential verification AND typing exact "RESET".
    harness.vm.toggleResetSafeFolderForgotMode(true)
    harness.settle()
    harness.vm.confirmResetSafeFolder(typedResetWord = "RESET") // device lock NOT verified yet
    harness.settle()
    assertTrue(
      "Must not wipe before device credential is verified",
      "will.pdf" in vaultFiles(harness),
    )

    harness.vm.onSafeFolderDeviceCredentialResult(
      SafeDeviceCredentialPurpose.ForgotReset,
      verified = true,
    )
    harness.settle()
    harness.vm.confirmResetSafeFolder(typedResetWord = "WRONG")
    harness.settle()
    assertTrue(
      "Must not wipe if RESET confirmation word does not match",
      "will.pdf" in vaultFiles(harness),
    )

    harness.vm.confirmResetSafeFolder(typedResetWord = "RESET")
    harness.settle()
    assertTrue("Authenticated Forgot-PIN reset should wipe vault", vaultFiles(harness).isEmpty())
    assertFalse(harness.s.safeFolderConfigured)
  }

  /**
   * M5: Ctrl-drag (copy = true) onto Safe Folder must COPY without deleting the original and say
   * Copied.
   */
  @Test
  fun m5_copyDragOntoSafeFolderKeepsOriginalAndToastsCopied() {
    val harness = VmHarness().also { h = it }
    harness.settle()
    assertTrue(harness.vm.safeFolderAuth.setup(SafeLockType.Pin, "4815", "4815"))
    val doc = harness.file("Documents/draft.txt", "keep-original")
    harness.events.clear()

    harness.vm.dropOn(FsPath.SAFE_ROOT, listOf(doc.path), copy = true)
    harness.settle()
    val auth = harness.s.safeFolderDialog as? SafeFolderDialog.Authenticate
    assertTrue(
      auth != null &&
        (auth.purpose as? com.droid.wayfinder.ui.SafeAuthPurpose.MoveIntoSafeFolder)?.copyOnly ==
          true,
    )

    harness.vm.submitSafeFolderAuth("4815")
    harness.settle()
    harness.until(4000, "copy done") { harness.s.ops.isEmpty() }

    assertTrue("Copy onto Safe Folder must keep original file intact", doc.isFile)
    assertTrue("Copied file must exist in Safe Folder", "draft.txt" in vaultFiles(harness))
    assertTrue(
      "Toast must say Copied, not Moved: ${harness.toasts()}",
      harness.toasts().any { it.contains("Copied", ignoreCase = true) } &&
        harness.toasts().none { it.contains("Moved", ignoreCase = true) },
    )
  }

  /**
   * M2: moving a standard top-level folder (DCIM) prompts ConfirmDangerousMove before
   * authentication.
   */
  @Test
  fun m2_movingStandardTopLevelFolderPromptsConfirmationFirst() {
    val harness = VmHarness().also { h = it }
    harness.settle()
    assertTrue(harness.vm.safeFolderAuth.setup(SafeLockType.Pin, "4815", "4815"))
    val dcim = harness.dir("DCIM")
    harness.file("DCIM/img.jpg", "photo")

    harness.vm.requestMovePathsToSafeFolder(listOf(dcim.path))
    harness.settle()
    assertTrue(
      "Moving top-level DCIM must show ConfirmDangerousMove before auth",
      harness.s.safeFolderDialog is SafeFolderDialog.ConfirmDangerousMove,
    )
    harness.vm.confirmDangerousMoveToSafeFolder()
    harness.settle()
    assertTrue(harness.s.safeFolderDialog is SafeFolderDialog.Authenticate)
  }

  /**
   * M7 + M9: locking scrubs safe:// clipboard entries, and inactivity timer auto-locks Safe Folder.
   */
  @Test
  fun m7_m9_lockScrubsSafeClipboardAndInactivityAutoLocks() {
    val harness = VmHarness().also { h = it }
    harness.settle()
    assertTrue(harness.vm.safeFolderAuth.setup(SafeLockType.Pin, "4815", "4815"))
    harness.vm.setSafeFolderIdleTimeout(250L)

    val secret = harness.file("Documents/note.txt", "classified")
    harness.vm.dropOn(FsPath.SAFE_ROOT, listOf(secret.path), copy = false)
    harness.settle()
    harness.vm.submitSafeFolderAuth("4815")
    harness.settle()
    harness.until(4000, "move done") { harness.s.ops.isEmpty() }

    // Unlock Safe Folder, copy item to clipboard, verify M7 lock scrubs clipboard.
    harness.vm.openSafeFolder()
    harness.settle()
    harness.vm.submitSafeFolderAuth("4815")
    harness.settle()
    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)
    val entry = harness.s.active.entries.single { it.name == "note.txt" }
    harness.vm.setSelection(setOf(entry.path))
    harness.vm.copy()
    harness.settle()
    assertTrue(harness.s.clipboard?.paths?.any { FsPath.isSafe(it) } == true)

    harness.vm.lockSafeFolder()
    harness.settle()
    assertNull("Locking Safe Folder must scrub safe:// paths from clipboard", harness.s.clipboard)

    // Unlock again and verify M9 inactivity timeout automatically locks Safe Folder.
    harness.vm.openSafeFolder()
    harness.settle()
    harness.vm.submitSafeFolderAuth("4815")
    harness.settle()
    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)

    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
      .idleFor(java.time.Duration.ofMillis(350))
    harness.until(4000, "inactivity auto-lock") {
      harness.s.safeFolderUnlockedTabIds.isEmpty() &&
        harness.s.safeFolderLockReasons[harness.s.active.id] == SafeFolderLockReason.Inactivity
    }
    assertEquals(
      "Inactivity auto-lock must keep the Safe Folder tab open in locked state",
      FsPath.SAFE_ROOT,
      harness.s.active.path,
    )
    assertTrue("Inactivity auto-lock must scrub tab entries", harness.s.active.entries.isEmpty())
    assertTrue(
      "Inactivity auto-lock must notify user",
      harness.toasts().contains(harness.app.getString(R.string.toast_safe_folder_locked)),
    )
  }

  /**
   * N1 + N3 + N5 + N9 (VM level): noDeviceLock rejected for Recreate/ClearCooldown, fresh PIN
   * before Export, throttled idle timer.
   */
  @Test
  fun n1_n3_n5_n9_round2VmSecurityAndThrottlingChecks() {
    val harness = VmHarness().also { h = it }
    harness.settle()
    assertTrue(harness.vm.safeFolderAuth.setup(SafeLockType.Pin, "482915", "482915"))

    // N5: trigger cooldown, verify noDeviceLock is rejected, then verified device auth clears
    // cooldown WITHOUT unlocking!
    harness.vm.openSafeFolder()
    harness.settle()
    repeat(5) {
      harness.vm.submitSafeFolderAuth("000000")
      harness.settle()
    }
    assertTrue(
      (harness.s.safeFolderDialog as? SafeFolderDialog.Authenticate)?.cooldownRemainingMs ?: 0L >
        0L,
    )

    harness.vm.onSafeFolderDeviceCredentialResult(
      SafeDeviceCredentialPurpose.ClearLockoutCooldown,
      verified = false,
      noDeviceLock = true,
    )
    harness.settle()
    assertTrue(
      "noDeviceLock must NEVER clear lockout cooldown",
      harness.vm.safeFolderAuth.remainingCooldownMs() > 0L,
    )

    harness.vm.onSafeFolderDeviceCredentialResult(
      SafeDeviceCredentialPurpose.ClearLockoutCooldown,
      verified = true,
      noDeviceLock = false,
    )
    harness.settle()
    assertEquals(0L, harness.vm.safeFolderAuth.remainingCooldownMs())
    assertTrue(
      "Clearing cooldown must NOT unlock Safe Folder",
      harness.s.safeFolderUnlockedTabIds.isEmpty() && !FsPath.isSafe(harness.s.active.path),
    )

    // Now unlock legitimately with the real PIN.
    harness.vm.submitSafeFolderAuth("482915")
    harness.settle()
    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)

    // N9: recordSafeFolderUserActivity updates timestamp without cancelling/relaunching the idle
    // timer Job.
    val timerJobBefore = harness.vm.safeFolderIdleJob
    harness.vm.recordSafeFolderUserActivity()
    assertSame(
      "Idle timer coroutine must not be cancelled/relaunched on every input event",
      timerJobBefore,
      harness.vm.safeFolderIdleJob,
    )

    // N3: requesting Export requires fresh Safe Folder PIN authentication before showing
    // ExportBackup.
    harness.vm.requestExportSafeFolderBackup()
    harness.settle()
    val exportAuth = harness.s.safeFolderDialog as? SafeFolderDialog.Authenticate
    assertEquals(SafeAuthPurpose.ExportSafeFolderBackup, exportAuth?.purpose)

    harness.vm.submitSafeFolderAuth("482915")
    harness.settle()
    assertTrue(harness.s.safeFolderDialog is SafeFolderDialog.ExportBackup)

    // ExportBackup enforces the 8-char minimum floor for WinZip AE-2 offline backups.
    harness.vm.submitExportSafeFolderBackup("1234567", "1234567")
    harness.settle()
    val errDialog = harness.s.safeFolderDialog as? SafeFolderDialog.ExportBackup
    assertTrue(
      "7-char export password must keep dialog open with an error",
      errDialog?.error != null,
    )

    harness.vm.submitExportSafeFolderBackup("12345678", "12345678")
    harness.settle()
    harness.until(4000, "export done") { harness.s.ops.isEmpty() }
    assertNull(
      "Valid 8-char export password must dismiss dialog and complete export",
      harness.s.safeFolderDialog,
    )

    // N1: even when auth record IS genuinely corrupted, noDeviceLock must NOT allow recreating the
    // lock.
    harness.vm.lockSafeFolder()
    harness.settle()
    harness.app
      .getSharedPreferences(SafeFolderAuth.PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putString("auth_record_v1", "corrupted")
      .commit()
    assertTrue(harness.vm.safeFolderAuth.isCorrupted())
    harness.vm.openSafeFolder()
    harness.settle()
    harness.vm.onSafeFolderDeviceCredentialResult(
      SafeDeviceCredentialPurpose.RecreateCorruptedLock,
      verified = false,
      noDeviceLock = true,
    )
    harness.settle()
    assertFalse(
      "noDeviceLock must NEVER open Setup(recreateAfterCorruption=true)",
      harness.s.safeFolderDialog is SafeFolderDialog.Setup,
    )
  }

  /**
   * Issue #3: opening/switching tabs in foreground keeps Safe Folder unlocked; ON_STOP locks in
   * place with reason and unlock CTA.
   */
  @Test
  fun issue3_foregroundTabSwitchRetainsSafeFolder_andBackgroundLocksInPlaceWithReason() {
    val harness = VmHarness().also { h = it }
    harness.settle()
    assertTrue(harness.vm.safeFolderAuth.setup(SafeLockType.Pin, "4815", "4815"))
    val docsDir = harness.dir("Docs")
    val note = harness.file("Docs/secret.txt", "top-secret")
    harness.vm.dropOn(FsPath.SAFE_ROOT, listOf(note.path), copy = false)
    harness.settle()
    harness.vm.submitSafeFolderAuth("4815")
    harness.settle()
    harness.until(4000, "move in done") { harness.s.ops.isEmpty() }

    harness.vm.openSafeFolder()
    harness.settle()
    harness.vm.submitSafeFolderAuth("4815")
    harness.settle()
    val safeTabId = harness.s.active.id
    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)
    assertTrue(safeTabId in harness.s.safeFolderUnlockedTabIds)
    assertTrue(harness.s.isSafeFolderScreenSecure)

    // Opening another tab in the foreground must NOT close or lock the Safe Folder tab.
    harness.vm.newTab(docsDir.path, activate = true)
    harness.settle()
    val bgSafeTab = harness.s.tabs.first { it.id == safeTabId }
    assertEquals(FsPath.SAFE_ROOT, bgSafeTab.path)
    assertTrue(
      "Safe Folder tab must stay unlocked while Wayfinder is active in foreground",
      safeTabId in harness.s.safeFolderUnlockedTabIds,
    )
    assertFalse(
      "FLAG_SECURE should only apply when an unlocked Safe Folder pane or dialog is visible",
      harness.s.isSafeFolderScreenSecure,
    )

    // Switching back to the Safe Folder tab resumes seamlessly without re-auth.
    harness.vm.selectTab(safeTabId)
    harness.settle()
    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)
    assertTrue(safeTabId in harness.s.safeFolderUnlockedTabIds)
    assertEquals(listOf("secret.txt"), harness.names())
    assertTrue(harness.s.isSafeFolderScreenSecure)

    // Minimizing/backgrounding Wayfinder locks Safe Folder in place with AppBackgrounded reason and
    // scrubs entries.
    harness.vm.onSafeFolderAppStopped()
    harness.settle()
    assertEquals(FsPath.SAFE_ROOT, harness.s.active.path)
    assertTrue(harness.s.safeFolderUnlockedTabIds.isEmpty())
    assertTrue(harness.s.active.entries.isEmpty())
    assertEquals(SafeFolderLockReason.AppBackgrounded, harness.s.safeFolderLockReasons[safeTabId])
    assertFalse(harness.s.isSafeFolderScreenSecure)

    // Refreshing a locked Safe Folder tab must stay clean (no ErrorView).
    harness.vm.refresh()
    harness.settle()
    assertNull(harness.s.active.error)
    assertTrue(harness.s.active.entries.isEmpty())

    // Clicking Unlock re-opens Safe Folder in place.
    harness.vm.openSafeFolder(targetPath = harness.s.active.path, tabId = safeTabId)
    harness.settle()
    assertTrue(harness.s.safeFolderDialog is SafeFolderDialog.Authenticate)
    harness.vm.submitSafeFolderAuth("4815")
    harness.settle()
    assertTrue(safeTabId in harness.s.safeFolderUnlockedTabIds)
    assertNull(harness.s.safeFolderLockReasons[safeTabId])
    assertEquals(listOf("secret.txt"), harness.names())
  }

  /**
   * Issue #4: cross-window drag out of Safe Folder moves or copies cleanly, syncs source window,
   * and revokes on lock.
   */
  @Test
  fun issue4_crossWindowSafeDragOutMovesOrCopiesAndRevokesOnLock() {
    val winA = VmHarness().also { h = it }
    winA.settle()
    assertTrue(winA.vm.safeFolderAuth.setup(SafeLockType.Pin, "4815", "4815"))
    val destDir = winA.dir("Outbox")
    val f1 = winA.file("Docs/move_me.txt", "move-payload")
    val f2 = winA.file("Docs/copy_me.txt", "copy-payload")

    winA.vm.dropOn(FsPath.SAFE_ROOT, listOf(f1.path, f2.path), copy = false)
    winA.settle()
    winA.vm.submitSafeFolderAuth("4815")
    winA.settle()
    winA.until(4000, "move in") { winA.s.ops.isEmpty() }

    winA.vm.openSafeFolder()
    winA.settle()
    winA.vm.submitSafeFolderAuth("4815")
    winA.settle()
    val safeMoveEntry = winA.s.active.entries.first { it.name == "move_me.txt" }
    val safeCopyEntry = winA.s.active.entries.first { it.name == "copy_me.txt" }

    // Simulate Window B (separate BrowserViewModel whose own Safe Folder is locked) receiving the
    // cross-window drag.
    val winB =
      VmHarness(
        startExtras = mapOf(com.droid.wayfinder.ui.BrowserViewModel.EXTRA_NEW_WINDOW to true),
      )
    try {
      winB.settle()
      assertTrue("Window B itself must remain locked", winB.s.safeFolderUnlockedTabIds.isEmpty())

      // 1. Registry session works across windows, ignores same window, and revokes when Window A
      // locks.
      val sid =
        WayfinderFileDragRegistry.register(
          sourceWindowId = 101,
          paths = listOf(safeMoveEntry.path),
          initialCopyMode = false,
          authorizedSafeOut = true,
        )
      assertNull(
        "Same window must not consume its own cross-window session",
        WayfinderFileDragRegistry.peek(sid, 101),
      )
      val session = WayfinderFileDragRegistry.consume(sid, 202)
      assertTrue(session != null && session.authorizedSafeOut)
      assertNull("Consumed session must be one-shot", WayfinderFileDragRegistry.consume(sid, 202))

      // 2. Cross-window MOVE out of Safe Folder moves file into destDir and reloads Window A via
      // vaultChangeSeq.
      winB.vm.handleCrossWindowSafeDragOut(session!!.paths, destDir.path, copy = false)
      winB.settle()
      winB.until(4000, "cross-window move out") { winB.s.ops.isEmpty() }
      assertEquals("move-payload", File(destDir, "move_me.txt").readText())
      winA.until(4000, "window A sync") { winA.names() == listOf("copy_me.txt") }

      // 3. Cross-window COPY (Ctrl) out of Safe Folder copies file into destDir while keeping
      // original in vault.
      winB.vm.handleCrossWindowSafeDragOut(listOf(safeCopyEntry.path), destDir.path, copy = true)
      winB.settle()
      winB.until(4000, "cross-window copy out") { winB.s.ops.isEmpty() }
      assertEquals("copy-payload", File(destDir, "copy_me.txt").readText())
      winA.settle()
      assertEquals(listOf("copy_me.txt"), winA.names())

      // 4. Locking Safe Folder in Window A immediately revokes all authorized Safe-out drag
      // sessions.
      val liveSid =
        WayfinderFileDragRegistry.register(
          sourceWindowId = 101,
          paths = listOf(safeCopyEntry.path),
          initialCopyMode = false,
          authorizedSafeOut = true,
        )
      winA.vm.lockSafeFolder()
      winA.settle()
      assertNull(
        "Locking Safe Folder must immediately revoke pending Safe-out drag sessions",
        WayfinderFileDragRegistry.peek(liveSid, 202),
      )
    } finally {
      winB.close()
    }
  }

  /**
   * Issue #6: opening nested vault.zip inside an exported Safe Folder backup opens directly inside
   * Wayfinder.
   */
  @Test
  fun issue6_openingNestedVaultZipInsideBackupNavigatesDirectlyInWayfinder() {
    val harness = VmHarness().also { h = it }
    harness.settle()
    assertTrue(harness.vm.safeFolderAuth.setup(SafeLockType.Pin, "4815", "4815"))
    val dlDir = harness.dir("Download")
    val doc = harness.file("Docs/tax_return.txt", "refund-2026")
    harness.vm.dropOn(FsPath.SAFE_ROOT, listOf(doc.path), copy = false)
    harness.settle()
    harness.vm.submitSafeFolderAuth("4815")
    harness.settle()
    harness.until(4000, "move in") { harness.s.ops.isEmpty() }

    val backupZip =
      kotlinx.coroutines.runBlocking {
        harness.vm.safeFolderManager.exportEncryptedBackupZip(
          destDir = dlDir,
          password = "backup-pass",
          validRestoreRoots = listOf(harness.root.path),
        )
      }

    // Open outer backup ZIP in Wayfinder, then open nested vault.zip.
    harness.navigate(FsPath.zipRoot(backupZip.path))
    harness.settle()
    val vaultZipEntry = harness.s.active.entries.single { it.name == "vault.zip" }

    harness.events.clear()
    harness.vm.open(vaultZipEntry)
    harness.settle()
    val pwdDialog = harness.s.dialog as? com.droid.wayfinder.ui.Dialog.ZipPassword
    assertTrue("Opening encrypted vault.zip must prompt ZIP password dialog", pwdDialog != null)

    harness.vm.submitZipPassword(pwdDialog!!.archivePath, "backup-pass")
    harness.settle()
    harness.until(6000, "nested vault.zip opened in Wayfinder") {
      harness.s.ops.isEmpty() &&
        FsPath.isZip(harness.s.active.path) &&
        harness.s.active.path.contains("vault.zip") &&
        harness.s.active.entries.isNotEmpty()
    }
    assertFalse(
      "Opening nested vault.zip must NOT hand off to an external app",
      harness.events.any { it is UiEvent.OpenFile },
    )
    assertEquals(listOf("tax_return.txt"), harness.names())
    assertTrue(harness.vm.isStagedViewArchiveZip(harness.s.active.path))
    assertTrue(
      "Browsing staged encrypted vault.zip must enforce FLAG_SECURE",
      harness.s.isSafeFolderScreenSecure,
    )

    // Blocking #2: opening a file inside nested unencrypted vault.zip must stage under
    // zip-open/enc/ (NOT plain zip-open/).
    harness.events.clear()
    harness.vm.open(harness.s.active.entries.single())
    harness.settle()
    val opened = harness.events.filterIsInstance<UiEvent.OpenFile>().lastOrNull()
    org.junit.Assert.assertNotNull("Expected OpenFile event for extracted tax_return.txt", opened)
    assertTrue(
      "File extracted from nested vault.zip must live under cacheDir/zip-open/enc/, got ${opened?.path}",
      harness.vm.isUnderEncryptedZipStaging(opened?.path),
    )
  }

  /**
   * Issue #7: dragging local files onto Safe Folder defaults to MOVE, while holding Ctrl switches
   * to COPY.
   */
  @Test
  fun issue7_dragIntoSafeFolderDefaultsToMoveAndAllowsCtrlCopy() {
    val harness = VmHarness().also { h = it }
    harness.settle()
    val docs = harness.dir("Documents")
    val targetFile = harness.file("Documents/report.txt", "quarterly")
    val docUri =
      android.provider.DocumentsContract.buildDocumentUri(
        "com.android.externalstorage.documents",
        "primary:Documents/report.txt",
      )

    val defaultPlan =
      InboundDropResolver.resolve(
        ctx = harness.app,
        uris = listOf(docUri),
        destDir = FsPath.SAFE_ROOT,
        ctrlPressed = false,
        primaryStorageRoot = harness.root.path,
      )
    assertTrue(
      "Default drop onto Safe Folder must resolve as LocalTransfer(move = true), got $defaultPlan",
      defaultPlan is InboundDropPlan.LocalTransfer && defaultPlan.move,
    )

    val ctrlPlan =
      InboundDropResolver.resolve(
        ctx = harness.app,
        uris = listOf(docUri),
        destDir = FsPath.SAFE_ROOT,
        ctrlPressed = true,
        primaryStorageRoot = harness.root.path,
      )
    assertTrue(
      "Ctrl-drop onto Safe Folder must resolve as LocalTransfer(move = false), got $ctrlPlan",
      ctrlPlan is InboundDropPlan.LocalTransfer && !ctrlPlan.move,
    )
    assertTrue(docs.isDirectory && targetFile.isFile)
  }

  @Test
  fun reviewRegressions_widgetCleanupSubfolderLockMaskingAndAuthStopRace() {
    val harness = VmHarness().also { h = it }
    harness.settle()
    assertTrue(harness.vm.safeFolderAuth.setup(SafeLockType.Pin, "7391", "7391"))

    val secretDir = harness.dir("Docs/SecretFolder")
    val nestedFile = harness.file("Docs/SecretFolder/Taxes.pdf", "tax-data")
    val unrelated = harness.file("Docs/Public.txt", "public")

    // Blocking #4: ShortcutWidgetStore & CollectionWidgetStore remove exact & descendant paths
    // cleanly without "/child" corruption.
    val scStore =
      com.droid.wayfinder.widget.ShortcutWidgetStore(harness.app).apply { clearAllForTests() }
    val colStore =
      com.droid.wayfinder.widget.CollectionWidgetStore(harness.app).apply { clearAllForTests() }
    scStore.save(
      101,
      com.droid.wayfinder.data.ShortcutWidgetConfig(
        path = secretDir.path,
        label = "SecretFolder",
        isDir = true,
      ),
    )
    scStore.save(
      102,
      com.droid.wayfinder.data.ShortcutWidgetConfig(
        path = nestedFile.path,
        label = "Taxes.pdf",
        isDir = false,
      ),
    )
    scStore.save(
      103,
      com.droid.wayfinder.data.ShortcutWidgetConfig(
        path = unrelated.path,
        label = "Public.txt",
        isDir = false,
      ),
    )
    colStore.recordEntryIsDirHints(
      mapOf(secretDir.path to true, nestedFile.path to false, unrelated.path to false),
    )

    harness.vm.dropOn(FsPath.SAFE_ROOT, listOf(secretDir.path), copy = false)
    harness.settle()
    harness.vm.submitSafeFolderAuth("7391")
    harness.settle()
    harness.until(4000, "move secretDir into safe folder") { harness.s.ops.isEmpty() }

    harness.until(4000, "widget stores purged") {
      scStore.load(101) == null && scStore.load(102) == null
    }
    assertNull("Moved folder shortcut widget must be deleted completely", scStore.load(101))
    assertNull(
      "Descendant shortcut widget must be deleted completely (no /Taxes.pdf corruption)",
      scStore.load(102),
    )
    assertEquals(unrelated.path, scStore.load(103)?.path)
    val remainingHints = colStore.loadEntryIsDirHints()
    assertFalse(secretDir.path in remainingHints)
    assertFalse(nestedFile.path in remainingHints)
    assertFalse("" in remainingHints)
    assertFalse("/Taxes.pdf" in remainingHints)
    assertEquals(false, remainingHints[unrelated.path])

    // Important #1: locking inside a subfolder resets tab.path to safe:// (hiding subfolder name)
    // and unlocking restores it.
    harness.vm.openSafeFolder()
    harness.settle()
    harness.vm.submitSafeFolderAuth("7391")
    harness.settle()
    val safeFolderEntry = harness.s.active.entries.single { it.name == "SecretFolder" }
    harness.vm.navigate(safeFolderEntry.path)
    harness.settle()
    assertTrue(harness.s.active.path.contains("SecretFolder"))

    harness.vm.lockSafeFolder()
    harness.settle()
    assertEquals(
      "Locking inside a Safe Folder subfolder must reset tab.path to safe://",
      FsPath.SAFE_ROOT,
      harness.s.active.path,
    )
    assertTrue(harness.s.active.entries.isEmpty())

    // Re-unlocking restores the subfolder path seamlessly.
    harness.vm.openSafeFolder(tabId = harness.s.active.id)
    harness.settle()
    harness.vm.submitSafeFolderAuth("7391")
    harness.settle()
    assertEquals(safeFolderEntry.path, harness.s.active.path)

    // Blocking #1: calling onSafeFolderAppStopped() immediately after submitting auth prevents
    // background unlock.
    harness.vm.lockSafeFolder()
    harness.settle()
    harness.vm.openSafeFolder(tabId = harness.s.active.id)
    harness.settle()
    harness.vm.submitSafeFolderAuth("7391")
    harness.vm.onSafeFolderAppStopped()
    harness.settle()
    assertTrue(
      "onSafeFolderAppStopped must prevent in-flight auth from unlocking Safe Folder",
      harness.s.safeFolderUnlockedTabIds.isEmpty(),
    )
  }
}
