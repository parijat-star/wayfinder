// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.R
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.PickerRequest
import com.droid.wayfinder.data.SortKey
import com.droid.wayfinder.data.formatSize
import com.droid.wayfinder.data.naturalCompare
import com.droid.wayfinder.data.sortEntries
import com.droid.wayfinder.ui.AppLocaleOption
import com.droid.wayfinder.ui.AppState
import com.droid.wayfinder.ui.RootVolume
import com.droid.wayfinder.ui.formatIcu
import com.droid.wayfinder.ui.formatLocalizedNumber
import com.droid.wayfinder.ui.getAppLocaleOverrideTag
import com.droid.wayfinder.ui.icuString
import com.droid.wayfinder.ui.loadConfiguredAppLocales
import com.droid.wayfinder.ui.localeEndonym
import com.droid.wayfinder.ui.localizedDescription
import com.droid.wayfinder.ui.localizedNameError
import com.droid.wayfinder.ui.resolveSelectedLocaleOptionTag
import com.droid.wayfinder.ui.systemLanguageDisplayName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class LocalizationSupportTest {

    private fun projectRoot(): File =
        sequenceOf(File("."), File(".."))
            .map { it.canonicalFile }
            .first { File(it, "app/src/main/res/values/strings.xml").isFile }

    @Test
    fun stringsXmlHasTranslatorDescriptionsCharLimitsIcuExactOneAndActiveReferences() {
        val root = projectRoot()
        val stringsFile = File(root, "app/src/main/res/values/strings.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(stringsFile)
        val nodes = doc.getElementsByTagName("string")
        assertTrue("Expected at least 180 localized string resources, got ${nodes.length}", nodes.length >= 180)

        val mainSources = buildString {
            File(root, "app/src/main").walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || (it.extension == "xml" && it.name != "strings.xml")) }
                .forEach { append(it.readText()).append('\n') }
        }
        assertFalse("UI sources must use ICU plurals rather than item(s)", mainSources.contains("item(s)"))
        assertFalse("UI sources must use ICU plurals rather than folder(s)", mainSources.contains("folder(s)"))
        assertFalse("UI sources must use ICU plurals rather than conflict(s)", mainSources.contains("conflict(s)"))
        assertFalse("UI sources must use ICU plurals rather than file(s)", mainSources.contains("file(s)"))
        assertFalse(
            "ActionTooltip calls must use strings.xml resources rather than hardcoded string literals",
            Regex("""ActionTooltip\(\s*(?:text\s*=\s*)?"""").containsMatchIn(mainSources),
        )
        assertFalse(
            "HeaderAction calls must use strings.xml resources rather than hardcoded string literals",
            Regex("""HeaderAction\([^,\n]+,\s*(?:tooltip\s*=\s*)?"""").containsMatchIn(mainSources),
        )

        val charLimitRegex = Regex("""\[CHAR_LIMIT=(\d+|NONE)]""")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as org.w3c.dom.Element
            val name = el.getAttribute("name")
            val desc = el.getAttribute("description")
            val value = el.textContent

            assertTrue("String '$name' must include a translator description", desc.isNotBlank())
            assertTrue("String '$name' description must include [CHAR_LIMIT=...]", charLimitRegex.containsMatchIn(desc))

            if (value.contains("plural,")) {
                assertTrue("ICU plural '$name' must define =1 branch", value.contains("=1 {"))
                assertTrue("ICU plural '$name' must define other branch", value.contains("other {"))
                assertFalse("ICU plural '$name' must use =1 rather than one {", Regex("""\bone\s*\{""").containsMatchIn(value))
            }

            val referenced = mainSources.contains("R.string.$name") || mainSources.contains("@string/$name")
            assertTrue("String '$name' should be wired into UI or manifest", referenced)
        }
    }

    @Test
    fun localesConfigDeclaresEnglishAndIsWiredInManifest() {
        val root = projectRoot()
        val localesXml = File(root, "app/src/main/res/xml/locales_config.xml").readText()
        assertTrue(localesXml.contains("<locale-config"))
        assertTrue(localesXml.contains("android:name=\"en\""))

        val manifestXml = File(root, "app/src/main/AndroidManifest.xml").readText()
        assertTrue(manifestXml.contains("android:localeConfig=\"@xml/locales_config\""))
    }

    @Test
    fun formatIcuAndFormatLocalizedNumberRespectActiveLocaleRules() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val bytePattern = ctx.getString(R.string.byte_count_plural)
        val itemPattern = ctx.getString(R.string.item_count_plural)

        assertEquals("1 byte", formatIcu(bytePattern, 1L, locale = Locale.US))
        assertEquals("1,048,576 bytes", formatIcu(bytePattern, 1_048_576L, locale = Locale.US))
        assertEquals("1.048.576 bytes", formatIcu(bytePattern, 1_048_576L, locale = Locale.GERMANY))

        val frenchBytes = formatIcu(bytePattern, 1_048_576L, locale = Locale.FRANCE)
        assertTrue("Expected grouped French number in '$frenchBytes'", frenchBytes.endsWith("048\u202F576 bytes") || frenchBytes.endsWith("048\u00A0576 bytes"))

        assertEquals("1 item", formatIcu(itemPattern, 1, locale = Locale.US))
        assertEquals("1,250 items", formatIcu(itemPattern, 1250, locale = Locale.US))
        assertEquals("1.250", formatLocalizedNumber(1250L, Locale.GERMANY))
        assertEquals("1 item will be deleted and can't be recovered.", ctx.icuString(R.string.dialog_delete_many_plural, 1))
        assertEquals("3 items will be deleted and can't be recovered.", ctx.icuString(R.string.dialog_delete_many_plural, 3))
    }

    @Test
    fun naturalCompareRespectsLocaleDiacriticsAndCaseInsensitivity() {
        assertTrue(naturalCompare("café", "carte", Locale.FRANCE) < 0)
        assertTrue(naturalCompare("été", "fête", Locale.FRANCE) < 0)
        assertTrue(naturalCompare("Äpfel", "Birne", Locale.GERMANY) < 0)
        assertTrue(naturalCompare("file2.txt", "file10.txt", Locale.FRANCE) < 0)
        assertEquals(0, naturalCompare("File", "file", Locale.FRANCE))
        assertEquals(0, naturalCompare("Été", "été", Locale.FRANCE))
    }

    @Test
    fun formatSizeUsesLocalizedUnitsPerLanguage() {
        val twoKb = 2L * 1024L
        assertEquals("2 KB", formatSize(twoKb, Locale.US))
        assertEquals("2 ko", formatSize(twoKb, Locale.FRANCE))
        assertEquals("2 ko", formatSize(twoKb, Locale.CANADA_FRENCH))
        assertEquals("2 kB", formatSize(twoKb, Locale.forLanguageTag("cs-CZ")))
        assertEquals("2 kB", formatSize(twoKb, Locale.forLanguageTag("sk-SK")))
        assertEquals("2 KB", formatSize(twoKb, Locale.GERMANY))
    }

    @Test
    fun localePickerDefaultsToSystemLanguageAndLoadsConfiguredLocales() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertNull("App should default to following system language", getAppLocaleOverrideTag(ctx))
        val configured = loadConfiguredAppLocales(ctx)
        assertTrue("Expected at least English in locales_config.xml", configured.any { it.tag == "en" })
        assertTrue(localeEndonym("fr-FR").startsWith("Français"))
        assertTrue(localeEndonym("fr-CA").contains("Canada"))
        assertTrue(systemLanguageDisplayName(ctx, Locale.US).isNotBlank())
    }

    @Test
    fun primaryRootPathRemainsStableWhenRootLabelIsLocalized() {
        val state = AppState(
            roots = listOf(
                RootVolume(
                    path = "/storage/emulated/0",
                    label = "Stockage interne",
                    removable = false,
                    isPrimary = true,
                ),
            ),
        )
        assertEquals("/storage/emulated/0", state.primaryRootPath)
        val frenchState = state.copy(
            localizedVirtualLabels = mapOf(
                com.droid.wayfinder.data.FsPath.RECENTS_ROOT to "Récents",
                com.droid.wayfinder.data.FsPath.SMB_ROOT to "Réseau",
            ),
        )
        assertEquals(
            listOf("Récents" to com.droid.wayfinder.data.FsPath.RECENTS_ROOT),
            com.droid.wayfinder.data.FsPath.breadcrumbs(com.droid.wayfinder.data.FsPath.RECENTS_ROOT, frenchState.rootLabels),
        )
        assertEquals(
            "Réseau",
            com.droid.wayfinder.data.FsPath.breadcrumbs("smb://nas/docs", frenchState.rootLabels).first().first,
        )
    }

    @Test
    fun formatIcuGuardsAgainstMalformedPatternsAndSortingHandlesUnicodeDigitsAndLocalizedTypes() {
        // Malformed ICU pattern must degrade gracefully instead of crashing UI composition
        assertEquals("{0, plural, unclosed", formatIcu("{0, plural, unclosed", 2, locale = Locale.FRANCE))

        // Unicode digits (Devanagari) sort numerically
        assertTrue(naturalCompare("file०१", "file९", Locale.forLanguageTag("hi-IN")) < 0)
        assertTrue(naturalCompare("file१", "file2", Locale.forLanguageTag("hi-IN")) < 0)

        // formatSize handles negative clamping and rounding boundaries cleanly
        assertEquals("0 B", formatSize(-1L, Locale.US))
        assertEquals("100 KB", formatSize(102_349L, Locale.US))
        assertEquals("101 KB", formatSize(103_423L, Locale.US))
        assertEquals("1 MB", formatSize(1_048_575L, Locale.US))

        // SortKey.Type respects localized type label provider
        val entries = listOf(
            FileEntry("/a.pdf", "a.pdf", isDir = false),
            FileEntry("/b.kt", "b.kt", isDir = false),
        )
        val frenchTypes = mapOf(FileKind.Code to "Code source", FileKind.Pdf to "Document PDF")
        val sortedFr = sortEntries(
            entries,
            SortKey.Type,
            ascending = true,
            locale = Locale.FRANCE,
            typeLabelProvider = { frenchTypes[it.kind] ?: it.typeLabel },
        )
        assertEquals(listOf("b.kt", "a.pdf"), sortedFr.map { it.name })

        // Locale override matching handles regionless & Unicode extension tags
        val opts = listOf(
            AppLocaleOption("en", "English"),
            AppLocaleOption("en-GB", "English (United Kingdom)"),
            AppLocaleOption("fr-FR", "Français (France)"),
            AppLocaleOption("fr-CA", "Français (Canada)"),
        )
        assertEquals("en", resolveSelectedLocaleOptionTag("en-US", opts))
        assertEquals("en-GB", resolveSelectedLocaleOptionTag("en-GB", opts))
        assertEquals("fr-FR", resolveSelectedLocaleOptionTag("fr-FR-u-fw-mon", opts))
        assertEquals("fr-FR", resolveSelectedLocaleOptionTag("fr", opts))
        assertEquals("fr-CA", resolveSelectedLocaleOptionTag("fr-CA", opts))

        // Validation & picker helper localization
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("Name can't be empty", localizedNameError(ctx.resources, "Name can't be empty"))
        assertEquals("Duplicate name", localizedNameError(ctx.resources, "Duplicate name"))
        assertEquals(
            "PDF documents, image files",
            PickerRequest(mimeTypes = listOf("application/pdf", "image/*")).localizedDescription(ctx.resources),
        )
    }
}
