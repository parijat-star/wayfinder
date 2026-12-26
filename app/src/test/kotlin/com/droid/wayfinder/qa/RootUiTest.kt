// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.R
import com.droid.wayfinder.data.RootConnection
import com.droid.wayfinder.data.RootError
import com.droid.wayfinder.data.RootException
import com.droid.wayfinder.data.RootFileSystem
import com.droid.wayfinder.data.SettingsSection
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.Dialog
import com.droid.wayfinder.ui.theme.WayfinderTheme
import java.io.ByteArrayOutputStream
import java.nio.channels.Channels
import java.nio.channels.Pipe
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class RootUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var h: VmHarness? = null

    @After
    fun tearDown() {
        h?.close()
        RootFileSystem.instance?.disconnect()
        RootFileSystem.instance = null
    }

    private fun show(dialog: Dialog): VmHarness {
        val t = VmHarness().also { h = it }
        rule.setContent { WayfinderTheme(false) { AppRoot(t.vm) } }
        t.vm.showDialog(dialog)
        rule.waitForIdle()
        return t
    }

    private fun text(id: Int) = rule.activity.getString(id)

    @Test
    fun theSwitchShowsThatTheRootManagerIsAskingAndCanBeTurnedBack() {
        RootFileSystem.instance = RootFileSystem { RootConnection(Channels.newInputStream(Pipe.open().source()), ByteArrayOutputStream()) }
        val t = show(Dialog.Settings(SettingsSection.FilesAndView))
        rule.onNodeWithText(text(R.string.settings_root_title)).performScrollTo().assertIsOff().performClick()
        rule.onNodeWithText(text(R.string.dialog_root_confirm)).performClick()
        rule.onNodeWithText(text(R.string.settings_root_waiting)).assertIsDisplayed().assertIsOn().performClick()
        rule.waitForIdle()
        assertFalse(t.s.rootStarting || t.s.rootAccess)
        rule.onNodeWithText(text(R.string.settings_root_title)).assertIsOff()
        rule.onNodeWithText(text(R.string.settings_root_subtitle)).assertIsDisplayed()
    }

    /** KernelSU never asks: until the app is allowed in its manager, there is simply no `su`. */
    @Test
    fun withoutSuTheSwitchSaysWhy() {
        val t = show(Dialog.Settings(SettingsSection.FilesAndView))
        RootFileSystem.instance = RootFileSystem { throw RootException(RootError.Unavailable) }
        rule.onNodeWithText(text(R.string.settings_root_title)).performScrollTo().performClick()
        rule.onNodeWithText(text(R.string.dialog_root_confirm)).performClick()
        t.until(what = "refusal") { t.s.rootError != null }; rule.waitForIdle()
        rule.onNodeWithText(t.s.rootError!!).assertIsDisplayed().assertIsOff()
    }

    @Test
    fun aRootDeleteNamesEveryPathBeforeItAsks() {
        val paths = listOf("/data/data/com.game/files", "/data/data/com.game/cache")
        val t = show(Dialog.Delete(paths, root = true))
        rule.onNodeWithText(text(R.string.dialog_root_delete_title)).assertIsDisplayed()
        paths.forEach { rule.onNodeWithText(it).assertIsDisplayed() }
        rule.onNodeWithText(text(R.string.action_cancel)).performClick()
        rule.waitForIdle()
        assertNull(t.s.dialog)
    }
}
