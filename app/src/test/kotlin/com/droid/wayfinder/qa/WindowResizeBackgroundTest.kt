// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.ContextThemeWrapper
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.R
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.ThemeMode
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.theme.wayfinderColorScheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Verifies Wayfinder's window background, [ActivityManager.TaskDescription] background color,
 * and manifest configChanges setup so both Android Desktop Windowing fluid resizing (when enabled
 * via `ENABLE_FLUID_RESIZING`) and default veiled resizing (`ResizeVeil`) match Wayfinder's active
 * theme without edge flashes, wrong-polarity veils, or activity recreation.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w1360dp-h860dp-land-xhdpi")
class WindowResizeBackgroundTest {

    @get:Rule
    val rule = createEmptyComposeRule()

    @Before
    fun setUp() {
        // Keep MainActivity on the pre-access host inside WayfinderTheme so BrowserViewModel
        // does not kick off background storage scans or loading-spinner animations during the test,
        // and mark onboarding complete so first-run desktop maximization does not relaunch the task.
        MainActivity.hasAccessOverride = { false }
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val settings = Settings(ctx)
        settings.onboardingCompleted = true
        settings.themeMode = ThemeMode.System
        SharedUi.setTheme(ThemeMode.System)
    }

    @After
    fun tearDown() {
        MainActivity.hasAccessOverride = null
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val settings = Settings(ctx)
        settings.onboardingCompleted = false
        settings.themeMode = ThemeMode.System
        SharedUi.setTheme(ThemeMode.System)
    }

    private fun readActivityTaskDescription(activity: Activity): ActivityManager.TaskDescription? {
        val field = Activity::class.java.getDeclaredField("mTaskDescription")
        field.isAccessible = true
        return field.get(activity) as? ActivityManager.TaskDescription
    }

    private fun expectedSurfaceLowArgb(context: Context, dark: Boolean): Int {
        val color = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (dark) dynamicDarkColorScheme(context).surfaceContainerLow
            else dynamicLightColorScheme(context).surfaceContainerLow
        } else {
            wayfinderColorScheme(dark).surfaceContainerLow
        }
        return color.toArgb() or (0xFF shl 24)
    }

    private fun resolveThemeWindowBackgroundColor(context: Context, night: Boolean): Int {
        val cfg = Configuration(context.resources.configuration)
        cfg.uiMode = (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
            if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        val themedCtx = ContextThemeWrapper(context.createConfigurationContext(cfg), R.style.Theme_Wayfinder)
        val ta = themedCtx.obtainStyledAttributes(intArrayOf(android.R.attr.windowBackground))
        return try {
            val drawable = ta.getDrawable(0)
            assertTrue("Expected ColorDrawable for Theme.Wayfinder windowBackground (night=$night)", drawable is ColorDrawable)
            (drawable as ColorDrawable).color
        } finally {
            ta.recycle()
        }
    }

    @Test
    @Config(sdk = [33])
    fun xmlThemesPreApi34DefineStaticSurfaceContainerLowWindowBackground() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(
            wayfinderColorScheme(dark = false).surfaceContainerLow.toArgb(),
            resolveThemeWindowBackgroundColor(ctx, night = false),
        )
        assertEquals(
            wayfinderColorScheme(dark = true).surfaceContainerLow.toArgb(),
            resolveThemeWindowBackgroundColor(ctx, night = true),
        )
    }

    @Test
    @Config(sdk = [34])
    fun xmlThemesApi34PlusDefineDynamicSystemSurfaceContainerLowWindowBackground() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(
            ctx.getColor(android.R.color.system_surface_container_low_light),
            resolveThemeWindowBackgroundColor(ctx, night = false),
        )
        assertEquals(
            ctx.getColor(android.R.color.system_surface_container_low_dark),
            resolveThemeWindowBackgroundColor(ctx, night = true),
        )
    }

    @Test
    fun mainActivitySyncsWindowBackgroundAndTaskDescriptionAcrossThemeOverrides() {
        val appCtx = ApplicationProvider.getApplicationContext<Context>()
        Settings(appCtx).themeMode = ThemeMode.Light
        SharedUi.setTheme(ThemeMode.Light)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.waitForIdle()
            scenario.onActivity { activity ->
                val expectedLight = expectedSurfaceLowArgb(activity, dark = false)
                val lightDrawable = activity.window.decorView.background as? ColorDrawable
                assertNotNull("Expected opaque ColorDrawable window background in light mode", lightDrawable)
                assertEquals(expectedLight, lightDrawable!!.color)
                assertTrue(
                    "Light window background must have luminance >= 0.5 for DecorThemeUtil light veil",
                    AndroidColor.luminance(lightDrawable.color) >= 0.5f,
                )

                val lightTd = readActivityTaskDescription(activity)
                assertNotNull("Expected TaskDescription to be populated on API 33+", lightTd)
                assertEquals(expectedLight, lightTd!!.backgroundColor)
                assertEquals(expectedLight, lightTd.primaryColor)
                assertNull("TaskDescription label should remain null to preserve manifest app name", lightTd.label)
                @Suppress("DEPRECATION")
                assertNull("TaskDescription icon should remain null to preserve manifest adaptive icon", lightTd.icon)
            }

            // Toggle in-app Dark theme override while the OS remains in Light mode.
            rule.runOnIdle {
                SharedUi.setTheme(ThemeMode.Dark)
            }
            rule.waitForIdle()

            scenario.onActivity { activity ->
                val expectedDark = expectedSurfaceLowArgb(activity, dark = true)
                val darkDrawable = activity.window.decorView.background as? ColorDrawable
                assertNotNull("Expected opaque ColorDrawable window background in dark mode", darkDrawable)
                assertEquals(expectedDark, darkDrawable!!.color)
                assertTrue(
                    "Dark window background must have luminance < 0.5 for DecorThemeUtil dark veil",
                    AndroidColor.luminance(darkDrawable.color) < 0.5f,
                )

                val darkTd = readActivityTaskDescription(activity)
                assertNotNull(darkTd)
                assertEquals(expectedDark, darkTd!!.backgroundColor)
                assertEquals(expectedDark, darkTd.primaryColor)

                // Repeated calls with the same color must be a no-op (no churn during fluid resize frames).
                val stableDrawable = activity.window.decorView.background
                activity.applyWindowAndTaskBackground(expectedDark)
                assertSame(
                    "Repeated sync with unchanged color must reuse existing ColorDrawable without churn",
                    stableDrawable,
                    activity.window.decorView.background,
                )

                // Translucent colors must be forced opaque before passing to TaskDescription.
                activity.applyWindowAndTaskBackground(0x40123456)
                val forcedOpaque = 0xFF123456.toInt()
                assertEquals(forcedOpaque, (activity.window.decorView.background as ColorDrawable).color)
                assertEquals(forcedOpaque, readActivityTaskDescription(activity)?.backgroundColor)
                val opaqueDrawable = activity.window.decorView.background
                activity.applyWindowAndTaskBackground(0x80123456.toInt())
                assertSame(
                    "Different translucent alphas resolving to the same opaque color must deduplicate",
                    opaqueDrawable,
                    activity.window.decorView.background,
                )
            }
        }
    }

    @Test
    fun manifestDeclaresDesktopResizeAndDisplayTransitionConfigChanges() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val info = ctx.packageManager.getActivityInfo(
            ComponentName(ctx, MainActivity::class.java),
            0,
        )
        val required = ActivityInfo.CONFIG_ORIENTATION or
            ActivityInfo.CONFIG_SCREEN_SIZE or
            ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or
            ActivityInfo.CONFIG_SCREEN_LAYOUT or
            ActivityInfo.CONFIG_DENSITY or
            ActivityInfo.CONFIG_UI_MODE or
            ActivityInfo.CONFIG_FONT_SCALE or
            ActivityInfo.CONFIG_LAYOUT_DIRECTION or
            ActivityInfo.CONFIG_COLOR_MODE or
            ActivityInfo.CONFIG_TOUCHSCREEN
        assertEquals(
            "MainActivity configChanges must cover all desktop resize and cross-display transitions",
            required,
            info.configChanges and required,
        )
    }
}
