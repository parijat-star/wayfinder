// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.TouchHold
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.theme.WayfinderTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The "Tap and hold on a file" setting: whether a touch long-press opens the right-click menu or only selects. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1360dp-h860dp-land-xhdpi")
class TouchHoldUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private lateinit var h: VmHarness

    @After fun tearDown() { if (::h.isInitialized) h.close() }

    /** [phone] renders AppRoot in a 360dp-wide box, which the app treats as a compact screen. */
    private fun launch(phone: Boolean = false, setup: VmHarness.() -> Unit = {}) {
        h = VmHarness()
        h.setup()
        h.settle()
        rule.setContent {
            WayfinderTheme(false) {
                if (phone) Box(Modifier.size(width = 360.dp, height = 640.dp)) { AppRoot(h.vm) } else AppRoot(h.vm)
            }
        }
        idle()
    }

    private fun idle() {
        rule.waitForIdle()
        h.settle()
        rule.waitForIdle()
    }

    @Test
    fun autoHoldOnPhoneOnlySelects() {
        launch(phone = true) {
            file("a.txt", "a")
            navigate(root.path)
        }
        assertEquals(TouchHold.Auto, Settings(h.app).touchHold)
        rule.onNodeWithText("a.txt").performTouchInput { longClick() }
        idle()
        assertEquals(setOf(h.pathOf("a.txt")), h.s.active.selection)
        rule.onAllNodesWithText("Properties").assertCountEquals(0)
    }

    @Test
    fun menuHoldOnPhoneOpensTheRightClickMenu() {
        launch(phone = true) {
            file("a.txt", "a")
            navigate(root.path)
            vm.setTouchHold(TouchHold.Menu)
        }
        assertEquals(TouchHold.Menu, Settings(h.app).touchHold)
        rule.onNodeWithText("a.txt").performTouchInput { longClick() }
        idle()
        rule.onNodeWithText("Properties").assertIsDisplayed()
    }

    @Test
    fun selectHoldOnWideScreenOnlySelects() {
        launch {
            file("a.txt", "a")
            navigate(root.path)
            vm.setTouchHold(TouchHold.Select)
        }
        rule.onNodeWithText("a.txt").performTouchInput { longClick() }
        idle()
        assertEquals(setOf(h.pathOf("a.txt")), h.s.active.selection)
        rule.onAllNodesWithText("Properties").assertCountEquals(0)
    }
}
