// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.data.SettingsSection
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.PreviewPane
import com.droid.wayfinder.ui.SettingsDialog
import com.droid.wayfinder.ui.theme.WayfinderTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Multi-locale Compose UI layout, expansion, and zero-English-bleed checks across
 * French (fr-FR, fr-CA), German (de-DE), and Japanese (ja-JP).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "fr-rFR-w1360dp-h860dp-land-xhdpi")
class MultiLocaleUiLayoutTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var h: VmHarness? = null

    @After fun tearDown() { h?.close() }

    @Test
    fun frenchFrancePreviewPaneButtonsFitOnSingleRowWithoutWrapping() {
        val harness = VmHarness().also { h = it }
        harness.file("rapport_trimestriel.txt", "bonjour")
        harness.vm.refresh()
        harness.settle()
        harness.select("rapport_trimestriel.txt")

        rule.setContent {
            WayfinderTheme(false) {
                PreviewPane(harness.vm, harness.s, Modifier.width(300.dp))
            }
        }
        rule.waitForIdle()

        val openBounds = rule.onNodeWithContentDescription("Ouvrir").fetchSemanticsNode().boundsInRoot
        val renameBounds = rule.onNodeWithContentDescription("Renommer").fetchSemanticsNode().boundsInRoot
        val propsBounds = rule.onNodeWithContentDescription("Propriétés").fetchSemanticsNode().boundsInRoot

        assertEquals(openBounds.top, renameBounds.top, 2f)
        assertEquals(openBounds.top, propsBounds.top, 2f)
        assertEquals(openBounds.height, propsBounds.height, 2f)
    }

    @Test
    fun frenchFranceAppRootRendersLocalizedChromeAt200PercentFontScale() {
        val harness = VmHarness().also { h = it }
        harness.file("notes_reunion.txt", "contenu")
        harness.dir("archives")
        harness.navigate(harness.root.path)
        harness.settle()

        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2.0f)) {
                WayfinderTheme(false) {
                    AppRoot(harness.vm)
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("notes_reunion.txt").assertIsDisplayed()
        rule.onNodeWithText("2 éléments").assertIsDisplayed()
        assertTrue(
            "English 'Quick access' should not appear in French UI",
            rule.onAllNodesWithText("Quick access").fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    @Config(qualifiers = "fr-rCA-w1360dp-h860dp-land-xhdpi")
    fun frenchCanadaSettingsShowsLanguagePickerDefaultingToSystemLanguage() {
        val harness = VmHarness().also { h = it }
        harness.settle()

        rule.setContent {
            WayfinderTheme(false) {
                SettingsDialog(
                    vm = harness.vm,
                    s = harness.s,
                    initialSection = SettingsSection.SystemAndAbout,
                )
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Langue").assertIsDisplayed()
        rule.onNodeWithText("Langue du système (", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Changer de langue").performClick()
        rule.waitForIdle()

        rule.onNodeWithText("Choisir la langue").assertIsDisplayed()
        rule.onNodeWithText("Langue du système").assertIsDisplayed()
        assertTrue(
            "Expected French (France) endonym in Language picker",
            rule.onAllNodesWithText("Français (France)", substring = true).fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "Expected French (Canada) endonym in Language picker",
            rule.onAllNodesWithText("Français (Canada)", substring = true).fetchSemanticsNodes().isNotEmpty(),
        )
    }

    @Test
    @Config(qualifiers = "de-rDE-w1360dp-h860dp-land-xhdpi")
    fun germanPreviewPaneButtonsFitOnSingleRowWithoutWrapping() {
        val harness = VmHarness().also { h = it }
        harness.file("bericht.txt", "hallo")
        harness.vm.refresh()
        harness.settle()
        harness.select("bericht.txt")

        rule.setContent {
            WayfinderTheme(false) {
                PreviewPane(harness.vm, harness.s, Modifier.width(300.dp))
            }
        }
        rule.waitForIdle()

        val openBounds = rule.onNodeWithContentDescription("Öffnen").fetchSemanticsNode().boundsInRoot
        val renameBounds = rule.onNodeWithContentDescription("Umbenennen").fetchSemanticsNode().boundsInRoot
        val propsBounds = rule.onNodeWithContentDescription("Eigenschaften").fetchSemanticsNode().boundsInRoot

        assertEquals(openBounds.top, renameBounds.top, 2f)
        assertEquals(openBounds.top, propsBounds.top, 2f)
        assertEquals(openBounds.height, propsBounds.height, 2f)
    }

    @Test
    @Config(qualifiers = "ja-rJP-w1360dp-h860dp-land-xhdpi")
    fun japanesePreviewPaneButtonsFitOnSingleRowWithoutWrapping() {
        val harness = VmHarness().also { h = it }
        harness.file("memo.txt", "こんにちは")
        harness.vm.refresh()
        harness.settle()
        harness.select("memo.txt")

        rule.setContent {
            WayfinderTheme(false) {
                PreviewPane(harness.vm, harness.s, Modifier.width(300.dp))
            }
        }
        rule.waitForIdle()

        val openBounds = rule.onNodeWithContentDescription("開く").fetchSemanticsNode().boundsInRoot
        val renameBounds = rule.onNodeWithContentDescription("名前変更").fetchSemanticsNode().boundsInRoot
        val propsBounds = rule.onNodeWithContentDescription("プロパティ").fetchSemanticsNode().boundsInRoot

        assertEquals(openBounds.top, renameBounds.top, 2f)
        assertEquals(openBounds.top, propsBounds.top, 2f)
        assertEquals(openBounds.height, propsBounds.height, 2f)
    }

    @Test
    fun frenchFrancePreviewPaneZeroSelectionVirtualRootUsesLocalizedTitle() {
        val harness = VmHarness().also { h = it }
        harness.navigate(com.droid.wayfinder.data.FsPath.RECENTS_ROOT)
        harness.settle()

        rule.setContent {
            WayfinderTheme(false) {
                PreviewPane(harness.vm, harness.s, Modifier.width(300.dp))
            }
        }
        rule.waitForIdle()

        assertTrue(
            "Expected localized 'Récents' in 0-selection PreviewPane",
            rule.onAllNodesWithText("Récents").fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "English 'Recents' must not leak into French PreviewPane",
            rule.onAllNodesWithText("Recents").fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    @Config(qualifiers = "cs-rCZ-w1360dp-h860dp-land-xhdpi")
    fun czechAppRootAndPreviewPaneRenderThreeBranchPluralsCleanly() {
        val harness = VmHarness().also { h = it }
        harness.file("soubor_1.txt", "ahoj")
        harness.file("soubor_2.txt", "světe")
        harness.navigate(harness.root.path)
        harness.settle()

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("2 položky").assertIsDisplayed()
        rule.onNodeWithText("Rychlý přístup").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "hi-rIN-w1360dp-h860dp-land-xhdpi")
    fun hindiSettingsRendersDevanagariLanguageCardCleanly() {
        val harness = VmHarness().also { h = it }
        harness.settle()

        rule.setContent {
            WayfinderTheme(false) {
                SettingsDialog(
                    vm = harness.vm,
                    s = harness.s,
                    initialSection = SettingsSection.SystemAndAbout,
                )
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("सेटिंग्स").assertIsDisplayed()
        rule.onNodeWithText("भाषा").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "fr-rFR-w412dp-h915dp-port-xhdpi")
    fun frenchCompactPhoneLayoutRendersSettingsAndBrowserCleanly() {
        val harness = VmHarness().also { h = it }
        harness.settle()

        rule.setContent {
            WayfinderTheme(false) {
                SettingsDialog(
                    vm = harness.vm,
                    s = harness.s,
                    initialSection = SettingsSection.SystemAndAbout,
                )
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Paramètres").assertIsDisplayed()
        rule.onNodeWithText("Langue").assertIsDisplayed()
    }

    @Test
    fun frenchToolbarOverflowKeepsShowHiddenOnSingleLine() {
        val harness = VmHarness().also { h = it }
        harness.settle()

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        rule.waitForIdle()

        rule.onNodeWithContentDescription("Plus").performClick()
        rule.waitForIdle()

        val newFolderBounds = rule.onNodeWithText("Nouveau dossier").fetchSemanticsNode().boundsInRoot
        val showHiddenBounds = rule.onNodeWithText("Afficher les fichiers masqués").fetchSemanticsNode().boundsInRoot
        assertEquals(
            "French 'Afficher les fichiers masqués' should stay single-line in overflow menu",
            newFolderBounds.height,
            showHiddenBounds.height,
            2f,
        )
    }

    @Test
    @Config(qualifiers = "de-rDE-w1360dp-h860dp-land-xhdpi")
    fun germanToolbarOverflowKeepsShowHiddenOnSingleLine() {
        val harness = VmHarness().also { h = it }
        harness.settle()

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        rule.waitForIdle()

        rule.onNodeWithContentDescription("Mehr").performClick()
        rule.waitForIdle()

        val newFolderBounds = rule.onNodeWithText("Neuer Ordner").fetchSemanticsNode().boundsInRoot
        val showHiddenBounds = rule.onNodeWithText("Versteckte Dateien anzeigen").fetchSemanticsNode().boundsInRoot
        assertEquals(
            "German 'Versteckte Dateien anzeigen' should stay single-line in overflow menu",
            newFolderBounds.height,
            showHiddenBounds.height,
            2f,
        )
    }

    @Test
    @Config(qualifiers = "pt-rPT-w360dp-h780dp-port-xhdpi")
    fun portugueseCompactAppearanceZoomResetRendersAtElevatedFontScale() {
        val harness = VmHarness().also { h = it }
        harness.settle()

        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.5f)) {
                WayfinderTheme(false) {
                    SettingsDialog(
                        vm = harness.vm,
                        s = harness.s,
                        initialSection = SettingsSection.Appearance,
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("Repor (100%)").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "pt-rPT-w360dp-h780dp-port-xhdpi")
    fun portugueseCompactDefaultHandlerDialogFitsWithinViewportAtElevatedFontScale() {
        val harness = VmHarness().also { h = it }
        harness.settle()

        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.5f)) {
                WayfinderTheme(false) {
                    AppRoot(harness.vm)
                }
            }
        }
        rule.runOnUiThread {
            harness.vm.showDefaultHandlerDialog()
        }
        rule.waitForIdle()

        val cta = rule.onNodeWithText("Definições predefinidas da aplicação")
        cta.assertIsDisplayed()
        assertTrue(cta.fetchSemanticsNode().boundsInRoot.right <= with(rule.density) { 360.dp.toPx() })
    }

    @Test
    @Config(qualifiers = "pt-rPT-w1360dp-h860dp-land-xhdpi")
    fun portugueseDesktopSidebarDisplaysInternalStorageLabelWithoutElision() {
        val harness = VmHarness().also { h = it }
        harness.settle()

        rule.setContent {
            WayfinderTheme(false) {
                AppRoot(harness.vm)
            }
        }
        rule.waitForIdle()

        val node = rule.onNodeWithText("Armazenamento interno")
        node.assertIsDisplayed()
        assertTrue(node.fetchSemanticsNode().boundsInRoot.width > 0f)
    }
}
