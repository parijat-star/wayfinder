// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.icu.text.MessageFormat
import java.math.BigDecimal
import java.text.Collator
import java.text.Normalizer
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToLong

private class CachedCollators(
    val localeTag: String,
    val primary: Collator,
    val tie: Collator,
)

private val threadLocalCollators = ThreadLocal<CachedCollators>()

private fun collatorsFor(locale: Locale): CachedCollators {
    val tag = locale.toLanguageTag()
    val existing = threadLocalCollators.get()
    if (existing != null && existing.localeTag == tag) return existing
    val created = CachedCollators(
        localeTag = tag,
        primary = Collator.getInstance(locale).apply { strength = Collator.PRIMARY },
        tie = Collator.getInstance(locale).apply { strength = Collator.SECONDARY },
    )
    threadLocalCollators.set(created)
    return created
}

private fun compareNumericRuns(a: String, ai: Int, ae: Int, b: String, bi: Int, be: Int): Int {
    var pa = ai
    while (pa < ae && Character.digit(a[pa], 10) == 0) pa++
    var pb = bi
    while (pb < be && Character.digit(b[pb], 10) == 0) pb++
    val lenA = ae - pa
    val lenB = be - pb
    if (lenA != lenB) return lenA.compareTo(lenB)
    for (k in 0 until lenA) {
        val da = Character.digit(a[pa + k], 10)
        val db = Character.digit(b[pb + k], 10)
        if (da != db) return da.compareTo(db)
    }
    return 0
}

/**
 * Case-insensitive, locale-aware comparison that orders embedded numbers numerically (`file2 < file10`,
 * including Unicode decimal digits) and collates diacritics naturally for the active [locale]
 * (e.g. `école` alongside `eau`, not after `z`).
 */
fun naturalCompare(a: String, b: String, locale: Locale = Locale.getDefault()): Int {
    val collators = collatorsFor(locale)
    val primaryCollator = collators.primary
    val tieCollator = collators.tie
    var i = 0
    var j = 0
    var firstTieBreak = 0
    while (i < a.length && j < b.length) {
        val ca = a[i]
        val cb = b[j]
        val da = ca.isDigit()
        val db = cb.isDigit()
        if (da && db) {
            var ei = i
            while (ei < a.length && a[ei].isDigit()) ei++
            var ej = j
            while (ej < b.length && b[ej].isDigit()) ej++
            val c = compareNumericRuns(a, i, ei, b, j, ej)
            if (c != 0) return c
            if (firstTieBreak == 0 && (ei - i) != (ej - j)) {
                firstTieBreak = (ei - i).compareTo(ej - j)
            }
            i = ei
            j = ej
        } else if (da != db) {
            return if (da) -1 else 1
        } else {
            var ei = i
            while (ei < a.length && !a[ei].isDigit()) ei++
            var ej = j
            while (ej < b.length && !b[ej].isDigit()) ej++
            val sa = a.substring(i, ei)
            val sb = b.substring(j, ej)
            val c = primaryCollator.compare(sa, sb)
            if (c != 0) return c
            if (firstTieBreak == 0) {
                val tie = tieCollator.compare(sa, sb)
                if (tie != 0) firstTieBreak = tie
            }
            i = ei
            j = ej
        }
    }
    val lenCmp = (a.length - i).compareTo(b.length - j)
    return if (lenCmp != 0) lenCmp else firstTieBreak
}

fun sortEntries(
    entries: List<FileEntry>,
    key: SortKey,
    ascending: Boolean,
    foldersFirst: Boolean = true,
    locale: Locale = Locale.getDefault(),
    typeLabelProvider: (FileEntry) -> String = FileEntry::typeLabel,
): List<FileEntry> {
    val base: Comparator<FileEntry> = when (key) {
        SortKey.Name -> Comparator { x, y -> naturalCompare(x.name, y.name, locale) }
        SortKey.Modified -> Comparator { x, y -> x.modified.compareTo(y.modified) }
        SortKey.Size -> Comparator { x, y -> x.size.compareTo(y.size) }
        SortKey.Type -> Comparator { x, y ->
            val c = naturalCompare(typeLabelProvider(x), typeLabelProvider(y), locale)
            if (c != 0) c else naturalCompare(x.name, y.name, locale)
        }
        SortKey.Tags -> {
            val marks = TagIndex.marks
            Comparator { x, y ->
                val c = marks.rank(x.path).compareTo(marks.rank(y.path))
                if (c != 0) c else naturalCompare(x.name, y.name, locale)
            }
        }
        SortKey.Permissions -> Comparator { x, y ->
            val c = (x.mode and 0xFFF).compareTo(y.mode and 0xFFF)
            if (c != 0) c else naturalCompare(x.name, y.name, locale)
        }
    }
    val directed = if (ascending) base else base.reversed()
    val cmp = if (foldersFirst) {
        Comparator<FileEntry> { x, y ->
            if (x.isDir != y.isDir) if (x.isDir) -1 else 1 else directed.compare(x, y)
        }
    } else directed
    return entries.sortedWith(cmp)
}

private val SI_UNITS = arrayOf("KB", "MB", "GB", "TB", "PB", "EB")
private val SI_DIVISORS = longArrayOf(
    1_000L,
    1_000_000L,
    1_000_000_000L,
    1_000_000_000_000L,
    1_000_000_000_000_000L,
    1_000_000_000_000_000_000L,
)

/**
 * Clamps negative (unknown or untrusted) byte counts to `0L` and adds [delta] to [total],
 * saturating at [Long.MAX_VALUE] so crafted remote or archive listings cannot wrap 64-bit sums negative.
 */
fun saturatingAddBytes(total: Long, delta: Long): Long {
    val safeTotal = total.coerceAtLeast(0L)
    val safeDelta = delta.coerceAtLeast(0L)
    return if (Long.MAX_VALUE - safeTotal < safeDelta) Long.MAX_VALUE else safeTotal + safeDelta
}

/**
 * Multiplies [count] by [unitBytes] (e.g. `statvfs` block count × fragment size), returning `0L` for
 * non-positive inputs and saturating at [Long.MAX_VALUE] on overflow.
 */
fun saturatingMultiplyBytes(count: Long, unitBytes: Long): Long {
    if (count <= 0L || unitBytes <= 0L) return 0L
    return if (count > Long.MAX_VALUE / unitBytes) Long.MAX_VALUE else count * unitBytes
}

/** Sums non-directory [FileEntry.size] values, clamping negative untrusted sizes to `0L` and saturating at [Long.MAX_VALUE]. */
fun Iterable<FileEntry>.saturatingTotalBytes(): Long {
    var total = 0L
    for (e in this) {
        if (!e.isDir) total = saturatingAddBytes(total, e.size)
    }
    return total
}

/**
 * Formats [bytes] into a human-readable size string using SI decimal units (powers of 1,000, matching
 * Android's [android.text.format.Formatter.formatFileSize], the system Files app, and Chrome),
 * locale-aware decimal and grouping separators, and localized byte units (`o / ko / Mo / Go / To`
 * for French, `kB` for Czech/Slovak, `B / KB / MB / GB / TB / PB / EB` otherwise).
 */
fun formatSize(bytes: Long, locale: Locale = Locale.getDefault()): String {
    val lang = locale.language.lowercase(Locale.ROOT)
    val byteUnit = if (lang == "fr") "o" else "B"
    if (bytes <= 0L) {
        val intFmt = NumberFormat.getIntegerInstance(locale)
        return "${intFmt.format(0L)} $byteUnit"
    }
    if (bytes < 1_000L) {
        val intFmt = NumberFormat.getIntegerInstance(locale)
        return "${intFmt.format(bytes)} $byteUnit"
    }
    val units = when (lang) {
        "fr" -> arrayOf("ko", "Mo", "Go", "To", "Po", "Eo")
        "cs", "sk" -> arrayOf("kB", "MB", "GB", "TB", "PB", "EB")
        else -> SI_UNITS
    }
    var u = 0
    while (u < SI_DIVISORS.lastIndex && bytes >= SI_DIVISORS[u + 1]) {
        u++
    }
    val divisor = SI_DIVISORS[u]
    val hundredthStep = divisor / 100L
    val hundredths = (bytes / hundredthStep) + if (bytes % hundredthStep >= hundredthStep / 2L) 1L else 0L
    if (hundredths < 10_000L) {
        if (hundredths % 100L == 0L) {
            val intFmt = NumberFormat.getIntegerInstance(locale)
            return "${intFmt.format(hundredths / 100L)} ${units[u]}"
        }
        val decFmt = NumberFormat.getNumberInstance(locale).apply {
            minimumFractionDigits = 0
            maximumFractionDigits = 2
        }
        return "${decFmt.format(BigDecimal.valueOf(hundredths, 2))} ${units[u]}"
    }
    var whole = (bytes / divisor) + if (bytes % divisor >= divisor / 2L) 1L else 0L
    if (whole >= 1_000L && u < units.lastIndex) {
        whole = 1L
        u++
    }
    val intFmt = NumberFormat.getIntegerInstance(locale)
    return "${intFmt.format(whole)} ${units[u]}"
}

/** Formats an item count using ICU MessageFormat plural rules (`=1` and `other`). */
fun formatItemCount(count: Int, locale: Locale = Locale.getDefault()): String =
    runCatching {
        MessageFormat("{0, plural, =1 {# item} other {# items}}", locale).format(arrayOf(count))
    }.getOrElse {
        if (count == 1) "1 item" else "${NumberFormat.getIntegerInstance(locale).format(count)} items"
    }

/** Formats a selected-item count using ICU MessageFormat plural rules (`=1` and `other`). */
fun formatSelectedCount(count: Int, locale: Locale = Locale.getDefault()): String =
    runCatching {
        MessageFormat("{0, plural, =1 {# selected} other {# selected}}", locale).format(arrayOf(count))
    }.getOrElse {
        "${NumberFormat.getIntegerInstance(locale).format(count)} selected"
    }

/** Formats a search result count using ICU MessageFormat plural rules (`=1` and `other`). */
fun formatResultCount(count: Int, locale: Locale = Locale.getDefault()): String =
    runCatching {
        MessageFormat("{0, plural, =1 {# result} other {# results}}", locale).format(arrayOf(count))
    }.getOrElse {
        if (count == 1) "1 result" else "${NumberFormat.getIntegerInstance(locale).format(count)} results"
    }

/** Strips accents for forgiving search matching. */
fun foldForSearch(s: String): String =
    Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase()
