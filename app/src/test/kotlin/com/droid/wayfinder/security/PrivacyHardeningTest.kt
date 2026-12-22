// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.data.ConnectConfig
import com.droid.wayfinder.data.DropboxRestFileSystem
import com.droid.wayfinder.data.OneDriveRestFileSystem
import com.droid.wayfinder.data.Protocol
import com.droid.wayfinder.qa.VmHarness
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.Dialog
import com.droid.wayfinder.ui.theme.WayfinderTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.IOException

/**
 * Privacy hardening tests for credential dialogs (`FLAG_SECURE`, sensitive semantics, autofill
 * content types) and sanitized cloud path parser errors.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class PrivacyHardeningTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private lateinit var h: VmHarness

    @After fun tearDown() {
        if (::h.isInitialized) h.close()
    }

    private fun launch() {
        h = VmHarness()
        h.settle()
        rule.setContent { WayfinderTheme(false) { AppRoot(h.vm) } }
        idle()
    }

    private fun idle() {
        rule.waitForIdle()
        h.settle()
        rule.waitForIdle()
    }

    private fun field(label: String) = rule.onNode(hasSetTextAction() and hasText(label))

    private fun assertLatestDialogHasFlagSecure() {
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("Expected an active dialog window", dialog)
        val flags = dialog!!.window?.attributes?.flags ?: 0
        assertTrue(
            "Credential dialog window must set FLAG_SECURE",
            (flags and WindowManager.LayoutParams.FLAG_SECURE) != 0,
        )
    }

    @Test fun connectDialogSetsFlagSecureAndSensitiveSemantics_wideViewport() {
        launch()
        h.vm.showConnectDialog(ConnectConfig(Protocol.SMB, "nas.local", 445, "media", "alice"))
        idle()
        rule.onNodeWithText("Connect to Server").assertIsDisplayed()
        assertLatestDialogHasFlagSecure()

        val userNode = field("User name").performScrollTo().fetchSemanticsNode()
        assertEquals(true, userNode.config.getOrNull(SemanticsProperties.IsSensitiveData))
        assertEquals(ContentType.Username, userNode.config.getOrNull(SemanticsProperties.ContentType))

        val passNode = field("Password (saved)").performScrollTo().fetchSemanticsNode()
        assertEquals(true, passNode.config.getOrNull(SemanticsProperties.IsSensitiveData))
        assertEquals(ContentType.Password, passNode.config.getOrNull(SemanticsProperties.ContentType))
    }

    @Config(sdk = [35], qualifiers = "w360dp-h780dp-port-xhdpi")
    @Test fun connectDialogSetsFlagSecureAndSensitiveSemantics_narrowViewport() {
        launch()
        h.vm.showConnectDialog(ConnectConfig(Protocol.DAVS, "cloud.example", 443, "dav", "bob"))
        idle()
        rule.onNodeWithText("Connect to Server").assertIsDisplayed()
        assertLatestDialogHasFlagSecure()

        val userNode = field("User name").performScrollTo().fetchSemanticsNode()
        assertEquals(true, userNode.config.getOrNull(SemanticsProperties.IsSensitiveData))
        assertEquals(ContentType.Username, userNode.config.getOrNull(SemanticsProperties.ContentType))

        val passNode = field("Password (saved)").performScrollTo().fetchSemanticsNode()
        assertEquals(true, passNode.config.getOrNull(SemanticsProperties.IsSensitiveData))
        assertEquals(ContentType.Password, passNode.config.getOrNull(SemanticsProperties.ContentType))
    }

    @Test fun smbAuthDialogSetsFlagSecureAndSensitiveSemantics() {
        launch()
        h.vm.showDialog(Dialog.SmbAuth(host = "davs://cloud.example:443", user = "alice", domain = ""))
        idle()
        rule.onNodeWithText("Sign in to davs://cloud.example:443").assertIsDisplayed()
        assertLatestDialogHasFlagSecure()

        val userNode = field("User name (blank = guest)").performScrollTo().fetchSemanticsNode()
        assertEquals(true, userNode.config.getOrNull(SemanticsProperties.IsSensitiveData))
        assertEquals(ContentType.Username, userNode.config.getOrNull(SemanticsProperties.ContentType))

        val passNode = field("Password").performScrollTo().fetchSemanticsNode()
        assertEquals(true, passNode.config.getOrNull(SemanticsProperties.IsSensitiveData))
        assertEquals(ContentType.Password, passNode.config.getOrNull(SemanticsProperties.ContentType))
    }

    @Test fun cloudPathParsersDoNotEchoRawPathsOrEmailsInErrors() {
        val sensitive = "https://alice@example.com/private/tax-return-2026.pdf"
        try {
            DropboxRestFileSystem.parsePath(sensitive)
            fail("Expected IOException for non-Dropbox path")
        } catch (e: IOException) {
            val msg = e.message.orEmpty()
            assertFalse("Dropbox error must not echo raw email/path: $msg", msg.contains("alice@example.com"))
            assertFalse("Dropbox error must not echo raw filename: $msg", msg.contains("tax-return-2026"))
        }

        try {
            OneDriveRestFileSystem.parsePath(sensitive)
            fail("Expected IOException for non-OneDrive path")
        } catch (e: IOException) {
            val msg = e.message.orEmpty()
            assertFalse("OneDrive error must not echo raw email/path: $msg", msg.contains("alice@example.com"))
            assertFalse("OneDrive error must not echo raw filename: $msg", msg.contains("tax-return-2026"))
        }
    }
}
