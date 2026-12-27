// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.app.LocaleManager
import android.content.Context
import android.content.res.Resources
import android.icu.text.MessageFormat
import android.icu.text.NumberFormat
import android.os.Build
import android.os.LocaleList
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import com.droid.wayfinder.R
import com.droid.wayfinder.data.ColorTag
import com.droid.wayfinder.data.Conflict
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.HomeFolderKind
import com.droid.wayfinder.data.HomeRecentsCategory
import com.droid.wayfinder.data.ModifiedRange
import com.droid.wayfinder.data.SearchCategory
import com.droid.wayfinder.data.SearchScope
import com.droid.wayfinder.data.SortKey
import com.droid.wayfinder.data.StartupLocation
import com.droid.wayfinder.data.ThemeMode
import com.droid.wayfinder.data.formatSize
import java.util.Locale
import org.xmlpull.v1.XmlPullParser

/**
 * Formats an ICU [MessageFormat] [pattern] (such as `{0, plural, =1 {# item} other {# items}}`)
 * using [locale]-appropriate plural rules and number grouping.
 */
fun formatIcu(pattern: String, vararg args: Any, locale: Locale = Locale.getDefault()): String =
  runCatching {
    MessageFormat(pattern, locale).format(args)
  }
  .getOrElse { pattern }

/**
 * Formats an integer [value] with [locale]-aware grouping separators (for example `1,024` in
 * `en-US`).
 */
fun formatLocalizedNumber(value: Long, locale: Locale = Locale.getDefault()): String =
  NumberFormat.getIntegerInstance(locale).format(value)

/**
 * Returns the active [Locale] from this [Context]'s configuration, falling back to
 * [Locale.getDefault].
 */
fun Context.activeLocale(): Locale =
  resources.configuration.locales.takeIf { !it.isEmpty }?.get(0) ?: Locale.getDefault()

/** Returns the active [Locale] for the current Compose configuration. */
@Composable
@ReadOnlyComposable
fun activeLocale(): Locale {
  val configuration = LocalConfiguration.current
  return configuration.locales.takeIf { !it.isEmpty }?.get(0)
    ?: androidx.compose.ui.text.intl.Locale.current.platformLocale
}

/**
 * Resolves the Android string resource [id] from this [Context] and evaluates its ICU
 * [MessageFormat] pattern against [activeLocale].
 */
fun Context.icuString(@StringRes id: Int, vararg args: Any): String =
  formatIcu(getString(id), *args, locale = activeLocale())

/**
 * Resolves the Android string resource [id] for the current Compose configuration and evaluates its
 * ICU [MessageFormat] pattern against the active [Locale].
 */
@Composable
@ReadOnlyComposable
fun icuStringResource(@StringRes id: Int, vararg args: Any): String {
  val locale = activeLocale()
  return formatIcu(stringResource(id), *args, locale = locale)
}

/**
 * Formats [bytes] with [formatSize] using [activeLocale] so per-app Android 13+ language overrides
 * stay consistent with [icuStringResource].
 */
@Composable
@ReadOnlyComposable
fun formatLocalizedSize(bytes: Long): String = formatSize(bytes, activeLocale())

@StringRes
fun SortKey.labelRes(): Int =
  when (this) {
    SortKey.Name -> R.string.sort_key_name
    SortKey.Modified -> R.string.sort_key_modified
    SortKey.Type -> R.string.sort_key_type
    SortKey.Size -> R.string.sort_key_size
    SortKey.Tags -> R.string.sort_key_tags
    SortKey.Permissions -> R.string.sort_key_permissions
  }

fun SortKey.localizedLabel(ctx: Context): String = ctx.getString(labelRes())

@Composable @ReadOnlyComposable fun SortKey.localizedLabel(): String = stringResource(labelRes())

@StringRes
fun ThemeMode.labelRes(): Int =
  when (this) {
    ThemeMode.System -> R.string.theme_mode_system
    ThemeMode.Light -> R.string.theme_mode_light
    ThemeMode.Dark -> R.string.theme_mode_dark
  }

fun ThemeMode.localizedLabel(ctx: Context): String = ctx.getString(labelRes())

@Composable @ReadOnlyComposable fun ThemeMode.localizedLabel(): String = stringResource(labelRes())

@StringRes
fun ColorTag.labelRes(): Int =
  when (this) {
    ColorTag.Urgent -> R.string.color_tag_urgent
    ColorTag.Review -> R.string.color_tag_review
    ColorTag.WIP -> R.string.color_tag_wip
    ColorTag.Approved -> R.string.color_tag_approved
    ColorTag.Spec -> R.string.color_tag_spec
    ColorTag.Build -> R.string.color_tag_build
    ColorTag.Archive -> R.string.color_tag_archive
  }

fun ColorTag.localizedLabel(ctx: Context): String = ctx.getString(labelRes())

@Composable @ReadOnlyComposable fun ColorTag.localizedLabel(): String = stringResource(labelRes())

@StringRes
fun FileKind.labelRes(): Int =
  when (this) {
    FileKind.Folder -> R.string.file_kind_folder
    FileKind.Image -> R.string.file_kind_image
    FileKind.Video -> R.string.file_kind_video
    FileKind.Audio -> R.string.file_kind_audio
    FileKind.Pdf -> R.string.file_kind_pdf
    FileKind.Document -> R.string.file_kind_document
    FileKind.Sheet -> R.string.file_kind_sheet
    FileKind.Slides -> R.string.file_kind_slides
    FileKind.Archive -> R.string.file_kind_archive
    FileKind.Code -> R.string.file_kind_code
    FileKind.Apk -> R.string.file_kind_apk
    FileKind.Text -> R.string.file_kind_text
    FileKind.Other -> R.string.file_kind_other
  }

fun FileKind.localizedLabel(ctx: Context): String = ctx.getString(labelRes())

@Composable @ReadOnlyComposable fun FileKind.localizedLabel(): String = stringResource(labelRes())

fun FileEntry.localizedTypeLabel(res: Resources): String =
  when {
    isServer -> res.getString(R.string.file_type_server)
    isShare -> res.getString(R.string.file_type_network_share)
    isDir -> res.getString(R.string.file_kind_folder)
    extension.isNotEmpty() && kind == FileKind.Other ->
      res.getString(R.string.file_type_ext_format, extension.uppercase(Locale.ROOT))
    else -> res.getString(kind.labelRes())
  }

fun FileEntry.localizedTypeLabel(ctx: Context): String = localizedTypeLabel(ctx.resources)

@Composable
@ReadOnlyComposable
fun FileEntry.localizedTypeLabel(): String =
  when {
    isServer -> stringResource(R.string.file_type_server)
    isShare -> stringResource(R.string.file_type_network_share)
    isDir -> stringResource(R.string.file_kind_folder)
    extension.isNotEmpty() && kind == FileKind.Other ->
      stringResource(R.string.file_type_ext_format, extension.uppercase(Locale.ROOT))
    else -> kind.localizedLabel()
  }

@StringRes
fun SearchScope.labelRes(): Int =
  when (this) {
    SearchScope.Folder -> R.string.filter_scope_folder
    SearchScope.Everywhere -> R.string.filter_scope_everywhere
  }

@Composable
@ReadOnlyComposable
fun SearchScope.localizedLabel(): String = stringResource(labelRes())

@StringRes
fun SearchCategory.labelRes(): Int =
  when (this) {
    SearchCategory.All -> R.string.filter_cat_all
    SearchCategory.Images -> R.string.filter_cat_images
    SearchCategory.Videos -> R.string.filter_cat_videos
    SearchCategory.Audio -> R.string.filter_cat_audio
    SearchCategory.Docs -> R.string.filter_cat_docs
    SearchCategory.Archives -> R.string.filter_cat_archives
    SearchCategory.Code -> R.string.filter_cat_code
    SearchCategory.Apks -> R.string.filter_cat_apks
    SearchCategory.Other -> R.string.filter_cat_other
  }

fun SearchCategory.localizedLabel(ctx: Context): String = ctx.getString(labelRes())

@Composable
@ReadOnlyComposable
fun SearchCategory.localizedLabel(): String = stringResource(labelRes())

@StringRes
fun ModifiedRange.labelRes(): Int =
  when (this) {
    ModifiedRange.Any -> R.string.filter_date_any
    ModifiedRange.Today -> R.string.filter_date_today
    ModifiedRange.Week -> R.string.filter_date_week
    ModifiedRange.Month -> R.string.filter_date_month
    ModifiedRange.Year -> R.string.filter_date_year
  }

@Composable
@ReadOnlyComposable
fun ModifiedRange.localizedLabel(): String = stringResource(labelRes())

@StringRes
fun Conflict.labelRes(): Int =
  when (this) {
    Conflict.Replace -> R.string.action_replace
    Conflict.KeepBoth -> R.string.action_keep_both
    Conflict.Skip -> R.string.action_skip
  }

@Composable @ReadOnlyComposable fun Conflict.localizedLabel(): String = stringResource(labelRes())

@StringRes
fun StartupLocation.labelRes(): Int =
  when (this) {
    StartupLocation.RecentFolders -> R.string.settings_startup_recent_folders
    StartupLocation.Home -> R.string.settings_startup_home
  }

@Composable
@ReadOnlyComposable
fun StartupLocation.localizedLabel(): String = stringResource(labelRes())

@StringRes
fun HomeRecentsCategory.labelRes(): Int =
  when (this) {
    HomeRecentsCategory.All -> R.string.filter_cat_all
    HomeRecentsCategory.Images -> R.string.filter_cat_images
    HomeRecentsCategory.Videos -> R.string.filter_cat_videos
    HomeRecentsCategory.Audio -> R.string.filter_cat_audio
    HomeRecentsCategory.Documents -> R.string.shortcut_documents
  }

@Composable
@ReadOnlyComposable
fun HomeRecentsCategory.localizedLabel(): String = stringResource(labelRes())

@StringRes
fun HomeFolderKind.labelRes(): Int =
  when (this) {
    HomeFolderKind.Downloads -> R.string.shortcut_downloads
    HomeFolderKind.Documents -> R.string.shortcut_documents
    HomeFolderKind.Pictures -> R.string.shortcut_pictures
    HomeFolderKind.Videos -> R.string.shortcut_movies
    HomeFolderKind.Audio -> R.string.shortcut_music
    HomeFolderKind.Screenshots -> R.string.home_folder_screenshots
  }

@Composable
@ReadOnlyComposable
fun HomeFolderKind.localizedLabel(): String = stringResource(labelRes())

/** One selectable language declared in `res/xml/locales_config.xml`. */
data class AppLocaleOption(
  val tag: String,
  val endonym: String,
)

/** Formats a BCP-47 [tag] in its own native language (endonym), capitalized for its locale. */
fun localeEndonym(tag: String): String {
  val locale = Locale.forLanguageTag(tag)
  val raw = locale.getDisplayName(locale).ifBlank { tag }
  return raw.replaceFirstChar { if (it.isLowerCase()) it.titlecase(locale) else it.toString() }
}

/**
 * Reads the list of supported per-app locales directly from `res/xml/locales_config.xml` so the
 * in-app Language picker stays in lockstep with Android's system per-app language list.
 */
fun loadConfiguredAppLocales(ctx: Context): List<AppLocaleOption> {
  val tags = mutableListOf<String>()
  runCatching {
    ctx.resources.getXml(R.xml.locales_config).use { parser ->
      var event = parser.eventType
      while (event != XmlPullParser.END_DOCUMENT) {
        if (event == XmlPullParser.START_TAG && parser.name == "locale") {
          val tag =
            parser
              .getAttributeValue("http://schemas.android.com/apk/res/android", "name")
              ?.trim()
              ?.takeIf { it.isNotEmpty() }
          if (tag != null && tag !in tags) tags += tag
        }
        event = parser.next()
      }
    }
  }
  if (tags.isEmpty()) tags += "en"
  return tags.map { AppLocaleOption(tag = it, endonym = localeEndonym(it)) }
}

/**
 * Returns the active per-app locale override BCP-47 tag on API 33+, or `null` when Wayfinder is
 * following the device's system language (the default).
 */
fun getAppLocaleOverrideTag(ctx: Context): String? {
  if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
  val lm =
    runCatching { ctx.getSystemService(LocaleManager::class.java) }.getOrNull() ?: return null
  val locales = runCatching { lm.applicationLocales }.getOrNull() ?: return null
  if (locales.isEmpty) return null
  return locales.get(0)?.toLanguageTag()?.takeIf { it.isNotBlank() }
}

/**
 * Sets Wayfinder's per-app locale on API 33+. Passing `null` clears any per-app override
 * (`LocaleList.getEmptyLocaleList()`) so Wayfinder automatically follows the device's system
 * language.
 */
fun setAppLocaleOverride(ctx: Context, tag: String?): Boolean {
  if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
  val lm =
    runCatching { ctx.getSystemService(LocaleManager::class.java) }.getOrNull() ?: return false
  return runCatching {
      lm.applicationLocales =
        if (tag.isNullOrBlank()) {
          LocaleList.getEmptyLocaleList()
        } else {
          LocaleList.forLanguageTags(tag)
        }
      true
    }
    .getOrDefault(false)
}

/** Returns the display name of the device's current system language in the active UI locale. */
fun systemLanguageDisplayName(ctx: Context, uiLocale: Locale): String {
  val sysLocale = runCatching {
    val list =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ctx.getSystemService(LocaleManager::class.java)?.systemLocales?.takeIf { !it.isEmpty }
      } else {
        null
      } ?: Resources.getSystem().configuration.locales
    if (!list.isEmpty) list.get(0) else Locale.getDefault()
  }
    .getOrElse { Locale.getDefault() }
  val raw = sysLocale.getDisplayName(uiLocale).ifBlank { sysLocale.toLanguageTag() }
  return raw.replaceFirstChar { if (it.isLowerCase()) it.titlecase(uiLocale) else it.toString() }
}

/**
 * Matches a persisted per-app [overrideTag] (which may include Unicode extensions such as
 * `-u-fw-mon` or omit/vary a region like `fr` vs `fr-FR` or `en-US` vs `en`) against the configured
 * [options].
 */
fun resolveSelectedLocaleOptionTag(overrideTag: String?, options: List<AppLocaleOption>): String? {
  val raw = overrideTag?.trim()?.takeIf { it.isNotEmpty() } ?: return null
  val target = Locale.forLanguageTag(raw)
  val parsed = options.map { it.tag to Locale.forLanguageTag(it.tag) }
  parsed
    .firstOrNull { (_, loc) ->
      loc.language.equals(target.language, ignoreCase = true) &&
        loc.script.equals(target.script, ignoreCase = true) &&
        loc.country.equals(target.country, ignoreCase = true)
    }
    ?.let {
      return it.first
    }
  val langMatches = parsed.filter { (_, loc) ->
    loc.language.equals(target.language, ignoreCase = true)
  }
  if (langMatches.size == 1) return langMatches[0].first
  // When e.g. Android stores "en-US" and options contain ["en", "en-GB"], prefer the regionless
  // base tag.
  langMatches
    .firstOrNull { (_, loc) -> loc.country.isEmpty() }
    ?.let {
      return it.first
    }
  // When e.g. Android stores regionless "fr" and options contain ["fr-FR", "fr-CA"], prefer the
  // first declared regional tag.
  if (target.country.isEmpty() && langMatches.isNotEmpty()) return langMatches[0].first
  return null
}

/**
 * Maps a [com.droid.wayfinder.data.FsPath.nameError] or batch-rename conflict string to its
 * localized message.
 */
fun localizedNameError(res: Resources, rawError: String): String =
  when (rawError) {
    "Name can't be empty" -> res.getString(R.string.err_name_empty)
    "Invalid name" -> res.getString(R.string.err_name_invalid)
    "Names can't contain slashes" -> res.getString(R.string.err_name_slashes)
    "Names can't contain control characters" -> res.getString(R.string.err_name_control_chars)
    "Name is too long" -> res.getString(R.string.err_name_too_long)
    "Duplicate name" -> res.getString(R.string.err_batch_duplicate_name)
    "Already exists" -> res.getString(R.string.err_batch_already_exists)
    else -> rawError
  }

/**
 * Formats [com.droid.wayfinder.data.PickerRequest.mimeTypes] into a localized summary, or `null`
 * for any file.
 */
fun com.droid.wayfinder.data.PickerRequest.localizedDescription(res: Resources): String? =
  mimeTypes
    .filter { it != "*/*" }
    .takeIf { it.isNotEmpty() }
    ?.joinToString(", ") { m ->
      when {
        m == "application/pdf" -> res.getString(R.string.picker_accepts_pdf)
        m.endsWith("/*") ->
          res.getString(R.string.picker_accepts_type_files, m.substringBefore('/'))
        else -> m
      }
    }
