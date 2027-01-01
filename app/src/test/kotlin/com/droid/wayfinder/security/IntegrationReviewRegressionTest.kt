// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.test.core.app.ApplicationProvider
import com.droid.wayfinder.IntentGuard
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.BoundedInputStream
import com.droid.wayfinder.data.ExtractLimits
import com.droid.wayfinder.data.GoogleDriveManager
import com.droid.wayfinder.ui.BrowserViewModel
import java.io.ByteArrayInputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression tests for security and cross-PR integration blockers discovered during local PR
 * integration review.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IntegrationReviewRegressionTest {

  @Test
  fun nonRootFileUriCannotNavigateToArbitrarySchemes() {
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    val payloads =
      listOf(
        Uri.Builder().scheme("file").authority("").encodedPath("smb://attacker/share").build(),
        Uri.Builder().scheme("file").authority("").encodedPath("dav://attacker/share").build(),
        Uri.Builder().scheme("file").authority("").encodedPath("ftp://attacker/pub").build(),
        Uri.Builder().scheme("file").authority("").encodedPath("trash://").build(),
        Uri.Builder()
          .scheme("file")
          .authority("")
          .encodedPath("gdrive://victim@example.com/root")
          .build(),
      )
    for (uri in payloads) {
      assertNull(
        "Crafted file URI must fail closed: $uri",
        MainActivity.resolveViewTargetPath(ctx, uri),
      )
    }
  }

  @Test
  fun boundedInputStreamSkipEnforcesLimitsIncrementally() {
    val hugeStream =
      object : ByteArrayInputStream(ByteArray(0)) {
        override fun skip(n: Long): Long = n
      }
    val bounded =
      BoundedInputStream(
        input = hugeStream,
        limit = 128L * 1024L,
        what = "bomb.tar.gz",
        archiveSize = 1024L,
        limits =
          ExtractLimits(
            maxTotalBytes = 128L * 1024L,
            maxRatio = 10L,
            ratioFloorBytes = 32L * 1024L,
          ),
      )
    try {
      bounded.skip(2L * 1024L * 1024L * 1024L)
      fail("Expected BoundedInputStream.skip to reject decompression bomb incrementally")
    } catch (_: IOException) {
      // Expected
    }
  }

  @Test
  fun sanitizedViewModelArgsPreservesSignedExtraUserPathAndStripsUnsigned() {
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    val signedIntent =
      Intent(ctx, MainActivity::class.java).apply {
        putExtra(BrowserViewModel.EXTRA_NEW_WINDOW, true)
        putExtra(BrowserViewModel.EXTRA_USER_PATH, true)
        putExtra(BrowserViewModel.EXTRA_PATH, "/data/local/tmp")
      }
    IntentGuard.sign(ctx, signedIntent)
    val signedController =
      Robolectric.buildActivity(MainActivity::class.java, signedIntent).create()
    try {
      val args = signedController.get().defaultViewModelCreationExtras[DEFAULT_ARGS_KEY]
      assertEquals(true, args?.getBoolean(BrowserViewModel.EXTRA_USER_PATH))
      assertEquals(true, args?.getBoolean(BrowserViewModel.EXTRA_NEW_WINDOW))
    } finally {
      signedController.destroy()
    }

    val unsignedIntent =
      Intent(ctx, MainActivity::class.java).apply {
        putExtra(BrowserViewModel.EXTRA_USER_PATH, true)
      }
    val unsignedController =
      Robolectric.buildActivity(MainActivity::class.java, unsignedIntent).create()
    try {
      val args = unsignedController.get().defaultViewModelCreationExtras[DEFAULT_ARGS_KEY]
      assertFalse(args?.getBoolean(BrowserViewModel.EXTRA_USER_PATH, false) == true)
    } finally {
      unsignedController.destroy()
    }
  }

  @Test
  fun googleDriveDocumentUriRequiresContentSchemeAndNumericUserPrefix() {
    assertTrue(
      GoogleDriveManager.isDriveDocumentUri(
        "content://com.google.android.apps.docs.storage/document/acc=1;doc=2",
      ),
    )
    assertTrue(
      GoogleDriveManager.isDriveDocumentUri(
        "content://10@com.google.android.apps.docs.storage/document/acc=1;doc=2",
      ),
    )
    assertFalse(
      GoogleDriveManager.isDriveDocumentUri(
        "http://evil@com.google.android.apps.docs.storage/document/1",
      ),
    )
    assertFalse(
      GoogleDriveManager.isDriveDocumentUri(
        "https://com.google.android.apps.docs.storage/document/1",
      ),
    )
    assertFalse(
      GoogleDriveManager.isDriveDocumentUri(
        "content://evil@com.google.android.apps.docs.storage/document/1",
      ),
    )
  }
}
