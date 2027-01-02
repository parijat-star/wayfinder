// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.content.Context
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.JceAesGcmTestCipher
import com.droid.wayfinder.data.SafeFolderAuth
import com.droid.wayfinder.data.SafeFolderDragGrantRegistry
import com.droid.wayfinder.data.SafeFolderManager
import com.droid.wayfinder.data.SafeLockType
import com.droid.wayfinder.data.SafeVerifyResult
import com.droid.wayfinder.data.TokenCipher
import com.droid.wayfinder.ui.SafeDeviceCredentialPurpose
import com.droid.wayfinder.ui.SafeFolderDialog
import com.droid.wayfinder.ui.onSafeFolderDeviceCredentialResult
import com.droid.wayfinder.ui.openSafeFolder
import com.droid.wayfinder.ui.requestSafeFolderDeviceCredential
import com.droid.wayfinder.ui.submitSafeFolderAuth
import com.droid.wayfinder.ui.submitSafeFolderSetup
import java.io.File
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** FIX-VERIFICATION PROBE (VM level) against commit 91cc60e. Failure confirms a defect. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class SafeFolderFixVerificationVmProbeTest {
  private var h: VmHarness? = null
  private var encryptWorks = true
  private val real = JceAesGcmTestCipher()

  @Before
  fun setUp() {
    runCatching {
      val field = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
      (field.get(null) as? MutableMap<*, *>)?.clear()
    }
    MainActivity.hasAccessOverride = { true }
    SafeFolderAuth.testCipherOverride =
      object : TokenCipher {
        override fun encrypt(plain: String): String? =
          if (encryptWorks) real.encrypt(plain) else null

        override fun decrypt(encoded: String): String? = real.decrypt(encoded)
      }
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
    SafeFolderAuth.testCipherOverride = null
    SafeFolderAuth.testIterationsOverride = null
    SafeFolderManager.clearInstancesForTesting()
  }

  /**
   * V5 (new, end-to-end): someone who knows only the DEVICE PIN must not be able to open Safe
   * Folder by making the lock-record write fail once (e.g. disk full) and then using "Recreate
   * lock".
   */
  @Test
  fun v5_devicePinHolderMustNotBypassSafeFolderPinViaInducedStorageError() {
    val harness = VmHarness().also { h = it }
    harness.settle()
    assertTrue(harness.vm.safeFolderAuth.setup(SafeLockType.Pin, "482915", "482915"))

    harness.vm.openSafeFolder()
    harness.settle()
    encryptWorks = false // attacker fills storage -> counter persist fails
    harness.vm.submitSafeFolderAuth("000000")
    harness.settle()
    val corruptedShown =
      (harness.s.safeFolderDialog as? SafeFolderDialog.Authenticate)?.storageCorrupted == true
    encryptWorks = true // attacker frees storage again

    harness.vm.requestSafeFolderDeviceCredential(SafeDeviceCredentialPurpose.RecreateCorruptedLock)
    harness.vm.onSafeFolderDeviceCredentialResult(
      SafeDeviceCredentialPurpose.RecreateCorruptedLock,
      verified = true,
    )
    harness.settle()
    harness.vm.submitSafeFolderSetup(SafeLockType.Pin, "111111", "111111")
    harness.settle()

    val openedVault =
      FsPath.isSafe(harness.s.active.path) && harness.s.safeFolderUnlockedTabIds.isNotEmpty()
    val oldPinStillWorks = harness.vm.safeFolderAuth.verify("482915") == SafeVerifyResult.Verified
    assertTrue(
      "AUTH BYPASS: corruptedShown=$corruptedShown, vault opened without Safe Folder PIN=$openedVault, original PIN still valid=$oldPinStillWorks",
      !openedVault && oldPinStillWorks,
    )
  }
}
