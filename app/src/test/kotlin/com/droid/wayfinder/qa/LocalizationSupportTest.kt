// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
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
import com.droid.wayfinder.ui.formatDate
import com.droid.wayfinder.ui.formatDateFull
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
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
    fun localesConfigDeclaresAllSupportedLocalesAndIsWiredInManifest() {
        val root = projectRoot()
        val localesXml = File(root, "app/src/main/res/xml/locales_config.xml").readText()
        assertTrue(localesXml.contains("<locale-config"))
        val expectedLocales = listOf(
            "en", "en-GB", "fr-FR", "fr-CA", "de-DE", "es-ES", "es-US",
            "it-IT", "nl-NL", "pt-PT", "cs-CZ", "sk-SK", "hi-IN", "ja-JP",
        )
        for (tag in expectedLocales) {
            assertTrue("locales_config.xml must declare $tag", localesXml.contains("android:name=\"$tag\""))
        }

        val manifestXml = File(root, "app/src/main/AndroidManifest.xml").readText()
        assertTrue(manifestXml.contains("android:localeConfig=\"@xml/locales_config\""))

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val loaded = loadConfiguredAppLocales(ctx)
        assertEquals(expectedLocales, loaded.map { it.tag })
        assertTrue(loaded.all { it.endonym.isNotBlank() })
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

    private fun localizedContext(tag: String): Context {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocales(LocaleList.forLanguageTags(tag))
        return base.createConfigurationContext(cfg)
    }

    private fun parseStringsXml(file: File): Map<String, Pair<String, Map<String, String>>> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        val out = LinkedHashMap<String, Pair<String, Map<String, String>>>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as org.w3c.dom.Element
            val name = el.getAttribute("name")
            assertFalse("Duplicate string '$name' in ${file.path}", out.containsKey(name))
            val attrs = mutableMapOf<String, String>()
            for (a in 0 until el.attributes.length) {
                val attr = el.attributes.item(a)
                attrs[attr.nodeName] = attr.nodeValue
            }
            out[name] = el.textContent to attrs
        }
        return out
    }

    @Test
    fun allLocaleXmlFilesHaveKeyPlaceholderRuntimeFormatAndIcuParity() {
        val root = projectRoot()
        val base = parseStringsXml(File(root, "app/src/main/res/values/strings.xml"))
        val translatableKeys = base.filterValues { (_, a) -> a["translatable"] != "false" }.keys
        val nonTranslatableKeys = base.keys - translatableKeys
        val printfRegex = Regex("""%(?:(\d+)\$)?[-+# 0,(]*(?:\d+)?(?:\.\d+)?([sdfxXbc])|%%""")

        val fullQualifiers = mapOf(
            "fr" to ("fr-FR" to Locale.FRANCE),
            "de" to ("de-DE" to Locale.GERMANY),
            "es" to ("es-ES" to Locale.forLanguageTag("es-ES")),
            "it" to ("it-IT" to Locale.ITALY),
            "nl" to ("nl-NL" to Locale.forLanguageTag("nl-NL")),
            "pt" to ("pt-PT" to Locale.forLanguageTag("pt-PT")),
            "cs" to ("cs-CZ" to Locale.forLanguageTag("cs-CZ")),
            "sk" to ("sk-SK" to Locale.forLanguageTag("sk-SK")),
            "hi" to ("hi-IN" to Locale.forLanguageTag("hi-IN")),
            "ja" to ("ja-JP" to Locale.JAPAN),
        )
        val deltaQualifiers = mapOf(
            "en-rGB" to Triple("values", "en-GB", Locale.UK),
            "fr-rCA" to Triple("values-fr", "fr-CA", Locale.CANADA_FRENCH),
            "es-rUS" to Triple("values-es", "es-US", Locale.forLanguageTag("es-US")),
        )

        val resIdByName = R.string::class.java.fields.associate { it.name to it.getInt(null) }
        val parsedCache = mutableMapOf("values" to base)

        fun verifyEntries(
            qual: String,
            bcp47: String,
            locale: Locale,
            entries: Map<String, Pair<String, Map<String, String>>>,
        ) {
            val locCtx = localizedContext(bcp47)
            for ((name, pair) in entries) {
                val (value, attrs) = pair
                assertFalse("[$qual] must not translate translatable=\"false\" key '$name'", name in nonTranslatableKeys)
                assertTrue("[$qual] unknown orphan key '$name'", name in translatableKeys)
                assertTrue("[$qual] empty value for '$name'", value.isNotBlank())

                val (baseVal, baseAttrs) = base.getValue(name)
                val baseFormatted = baseAttrs["formatted"] != "false"
                val locFormatted = attrs["formatted"] != "false"
                assertEquals("[$qual] formatted attr mismatch on '$name'", baseFormatted, locFormatted)

                val resId = resIdByName[name]
                assertTrue("[$qual] missing R.string.$name", resId != null)
                val resolved = locCtx.getString(resId!!)
                assertTrue("[$qual] runtime getString('$name') was blank", resolved.isNotBlank())

                if (baseFormatted) {
                    val baseMatches = printfRegex.findAll(baseVal).toList()
                    val locMatches = printfRegex.findAll(value).toList()
                    assertEquals(
                        "[$qual] placeholder mismatch on '$name'",
                        baseMatches.map { it.value }.sorted(),
                        locMatches.map { it.value }.sorted(),
                    )
                    val argSpecs = baseMatches.filter { it.value != "%%" }
                    if (argSpecs.isNotEmpty()) {
                        val maxIdx = argSpecs.mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: argSpecs.size
                        val dummyArgs = Array<Any>(maxIdx) { idx ->
                            val type = argSpecs.firstOrNull { (it.groupValues[1].toIntOrNull() ?: (idx + 1)) == idx + 1 }
                                ?.groupValues?.get(2) ?: "s"
                            when (type) {
                                "d", "x", "X" -> 42
                                "f" -> 1.5
                                "b" -> true
                                "c" -> 'A'
                                else -> "sample"
                            }
                        }
                        // Exercise real Android runtime String.format on the aapt2-resolved string
                        val formatted = String.format(locale, resolved, *dummyArgs)
                        assertTrue("[$qual] runtime String.format('$name') was blank", formatted.isNotBlank())
                    }
                }

                if (baseVal.contains("plural,")) {
                    val unescaped = value.replace("\\'", "'").replace("\\\"", "\"")
                    assertFalse("[$qual] ICU string '$name' must not contain ASCII apostrophe", unescaped.contains('\''))
                    val needsSecondArg = baseVal.contains("{1}")
                    for (count in listOf(0, 1, 2, 3, 5, 1250)) {
                        val rendered = if (needsSecondArg) {
                            locCtx.icuString(resId, count, "Downloads")
                        } else {
                            locCtx.icuString(resId, count)
                        }
                        assertTrue("[$qual] ICU '$name' rendered blank for $count", rendered.isNotBlank())
                        assertFalse("[$qual] ICU '$name' left unexpanded token in '$rendered'", rendered.contains("{0}") || rendered.contains("{1}"))
                    }
                }
            }
        }

        for ((qual, pair) in fullQualifiers) {
            val (bcp47, locale) = pair
            val file = File(root, "app/src/main/res/values-$qual/strings.xml")
            assertTrue("Missing $file", file.isFile)
            val entries = parseStringsXml(file)
            parsedCache["values-$qual"] = entries
            assertEquals("[$qual] key count mismatch", translatableKeys.size, entries.size)
            verifyEntries(qual, bcp47, locale, entries)
        }

        for ((qual, triple) in deltaQualifiers) {
            val (parentDir, bcp47, locale) = triple
            val file = File(root, "app/src/main/res/values-$qual/strings.xml")
            assertTrue("Missing $file", file.isFile)
            val entries = parseStringsXml(file)
            assertTrue("[$qual] delta should have at least 10 regional overrides", entries.size >= 10)
            val parent = parsedCache.getValue(parentDir)
            for ((k, v) in entries) {
                assertTrue("[$qual] redundant delta key '$k' identical to $parentDir", parent[k]?.first != v.first)
            }
            verifyEntries(qual, bcp47, locale, entries)
        }
    }

    @Test
    fun runtimeResourceResolutionCoversAll14LocalesRegionalDeltasAndFallbacks() {
        val enUs = localizedContext("en-US")
        val enGb = localizedContext("en-GB")
        val frFr = localizedContext("fr-FR")
        val frCa = localizedContext("fr-CA")
        val frBe = localizedContext("fr-BE")
        val deDe = localizedContext("de-DE")
        val esEs = localizedContext("es-ES")
        val esUs = localizedContext("es-US")
        val itIt = localizedContext("it-IT")
        val nlNl = localizedContext("nl-NL")
        val ptPt = localizedContext("pt-PT")
        val csCz = localizedContext("cs-CZ")
        val skSk = localizedContext("sk-SK")
        val hiIn = localizedContext("hi-IN")
        val jaJp = localizedContext("ja-JP")

        // Brand name remains Wayfinder across all 14 configured locales + fr-BE fallback
        for (c in listOf(enUs, enGb, frFr, frCa, frBe, deDe, esEs, esUs, itIt, nlNl, ptPt, csCz, skSk, hiIn, jaJp)) {
            assertEquals("Wayfinder", c.getString(R.string.app_name))
        }

        // en-US vs en-GB
        assertEquals("Color tags", enUs.getString(R.string.color_tags_section))
        assertEquals("Colour tags", enGb.getString(R.string.color_tags_section))

        // fr-FR vs fr-CA vs fr-BE fallback
        assertEquals("Accès rapide", frFr.getString(R.string.quick_access_section))
        assertEquals("Accès rapide", frCa.getString(R.string.quick_access_section))
        assertEquals("Accès rapide", frBe.getString(R.string.quick_access_section))
        assertEquals("Trackpad", frFr.getString(R.string.shortcuts_trackpad_heading))
        assertEquals("Pavé tactile", frCa.getString(R.string.shortcuts_trackpad_heading))
        assertTrue(frFr.getString(R.string.default_handler_picker_note_body).contains("e-mail"))
        assertTrue(frCa.getString(R.string.default_handler_picker_note_body).contains("courriel"))
        assertEquals("1 octet", frFr.icuString(R.string.byte_count_plural, 1L))
        assertEquals("0 octet", frFr.icuString(R.string.byte_count_plural, 0L))
        assertEquals("2 octets", frFr.icuString(R.string.byte_count_plural, 2L))
        // CLDR one-matches-zero guard: picker_select_files_plural uses =1 so 0 never drops the count
        assertEquals("Sélectionner 0 fichiers", frFr.icuString(R.string.picker_select_files_plural, 0))
        assertEquals("Sélectionner le fichier", frFr.icuString(R.string.picker_select_files_plural, 1))
        assertEquals("Selecionar 0 ficheiros", ptPt.icuString(R.string.picker_select_files_plural, 0))
        assertEquals("0 फ़ाइलें चुनें", hiIn.icuString(R.string.picker_select_files_plural, 0))

        // de-DE, it-IT, nl-NL
        assertEquals("Einstellungen", deDe.getString(R.string.settings_title))
        assertEquals("Geteilte Ansicht", deDe.getString(R.string.action_dual_pane))
        assertEquals("Impostazioni", itIt.getString(R.string.settings_title))
        assertEquals("Instellingen", nlNl.getString(R.string.settings_title))

        // es-ES vs es-US (including archive != file fix & Del keycap)
        assertEquals("Ajustes", esEs.getString(R.string.settings_title))
        assertEquals("Configuración", esUs.getString(R.string.settings_title))
        assertTrue(esEs.getString(R.string.toast_archives_read_only).contains("comprimidos"))
        assertEquals("Eliminar (Supr)", esEs.getString(R.string.tooltip_delete))
        assertEquals("Eliminar (Del)", esUs.getString(R.string.tooltip_delete))

        // European Portuguese (pt-PT)
        assertEquals("Definições", ptPt.getString(R.string.settings_title))
        assertEquals("Partilhar", ptPt.getString(R.string.action_share))

        // Czech & Slovak 3-branch CLDR plurals (one / few / other)
        assertEquals("1 položka", csCz.icuString(R.string.item_count_plural, 1))
        assertEquals("2 položky", csCz.icuString(R.string.item_count_plural, 2))
        assertEquals("5 položek", csCz.icuString(R.string.item_count_plural, 5))
        assertEquals("1 vybraná položka", csCz.icuString(R.string.selected_count_plural, 1))
        assertEquals("1 položka", skSk.icuString(R.string.item_count_plural, 1))
        assertEquals("2 položky", skSk.icuString(R.string.item_count_plural, 2))
        assertEquals("5 položiek", skSk.icuString(R.string.item_count_plural, 5))

        // Hindi & Japanese
        assertEquals("सेटिंग्स", hiIn.getString(R.string.settings_title))
        assertEquals("Dropbox ऐप कुंजी", hiIn.getString(R.string.dropbox_app_key_label))
        assertEquals("設定", jaJp.getString(R.string.settings_title))
        assertEquals("5 件", jaJp.icuString(R.string.item_count_plural, 5))

        // Deterministic current-year timestamp so sameYear branch always executes across calendar years
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(Calendar.MONTH, Calendar.JULY)
            set(Calendar.DAY_OF_MONTH, 15)
            set(Calendar.HOUR_OF_DAY, 14)
            set(Calendar.MINUTE, 30)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val frDate = formatDate(cal.timeInMillis, Locale.FRANCE)
        val frCaDate = formatDate(cal.timeInMillis, Locale.CANADA_FRENCH)
        assertTrue(frDate.isNotBlank())
        assertTrue(frCaDate.isNotBlank())
        assertNotEquals("Expected distinct fr-FR vs fr-CA date/time formatting", frDate, frCaDate)
        assertNotEquals(
            "Expected distinct fr-FR vs fr-CA full date/time formatting",
            formatDateFull(cal.timeInMillis, Locale.FRANCE),
            formatDateFull(cal.timeInMillis, Locale.CANADA_FRENCH),
        )
    }
}
