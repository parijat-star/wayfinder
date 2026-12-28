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
import com.droid.wayfinder.data.JceAesGcmTestCipher
import com.droid.wayfinder.data.SafeFolderAuth
import com.droid.wayfinder.data.SafeFolderDragGrantRegistry
import com.droid.wayfinder.data.SafeFolderManager
import com.droid.wayfinder.data.SafeLockType
import com.droid.wayfinder.ui.SafeDeviceCredentialPurpose
import com.droid.wayfinder.ui.SafeFolderDialog
import com.droid.wayfinder.ui.confirmDangerousMoveToSafeFolder
import com.droid.wayfinder.ui.confirmResetSafeFolder
import com.droid.wayfinder.ui.lockSafeFolder
import com.droid.wayfinder.ui.onSafeFolderDeviceCredentialResult
import com.droid.wayfinder.ui.openSafeFolder
import com.droid.wayfinder.ui.requestImportItemsToSafeFolder
import com.droid.wayfinder.ui.requestMovePathsToSafeFolder
import com.droid.wayfinder.ui.requestResetSafeFolder
import com.droid.wayfinder.ui.setSafeFolderIdleTimeout
import com.droid.wayfinder.ui.submitSafeFolderAuth
import com.droid.wayfinder.ui.toggleResetSafeFolderForgotMode
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
      !FsPath.isSafe(harness.s.active.path) && harness.s.safeFolderUnlockedTabIds.isEmpty()
    }
    assertTrue(
      "Inactivity auto-lock must notify user",
      harness.toasts().contains(harness.app.getString(R.string.toast_safe_folder_locked)),
    )
  }
}
