// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.data

import android.icu.text.MessageFormat
import java.math.BigDecimal
import java.text.Normalizer
import java.text.NumberFormat
import java.util.Locale

/** Case-insensitive comparison that orders embedded numbers numerically (file2 < file10). */
fun naturalCompare(a: String, b: String): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        val ca = a[i]
        val cb = b[j]
        if (ca.isDigit() && cb.isDigit()) {
            var ei = i
            while (ei < a.length && a[ei].isDigit()) ei++
            var ej = j
            while (ej < b.length && b[ej].isDigit()) ej++
            val na = a.substring(i, ei).trimStart('0')
            val nb = b.substring(j, ej).trimStart('0')
            if (na.length != nb.length) return na.length.compareTo(nb.length)
            val c = na.compareTo(nb)
            if (c != 0) return c
            i = ei
            j = ej
        } else {
            val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
            if (c != 0) return c
            i++
            j++
        }
    }
    return (a.length - i).compareTo(b.length - j)
}

fun sortEntries(
    entries: List<FileEntry>,
    key: SortKey,
    ascending: Boolean,
    foldersFirst: Boolean = true,
): List<FileEntry> {
    val base: Comparator<FileEntry> = when (key) {
        SortKey.Name -> Comparator { x, y -> naturalCompare(x.name, y.name) }
        SortKey.Modified -> Comparator { x, y -> x.modified.compareTo(y.modified) }
        SortKey.Size -> Comparator { x, y -> x.size.compareTo(y.size) }
        SortKey.Type -> Comparator { x, y ->
            val c = x.typeLabel.compareTo(y.typeLabel, ignoreCase = true)
            if (c != 0) c else naturalCompare(x.name, y.name)
        }
        SortKey.Tags -> {
            val marks = TagIndex.marks
            Comparator { x, y ->
                val c = marks.rank(x.path).compareTo(marks.rank(y.path))
                if (c != 0) c else naturalCompare(x.name, y.name)
            }
        }
        SortKey.Permissions -> Comparator { x, y ->
            val c = (x.mode and 0xFFF).compareTo(y.mode and 0xFFF)
            if (c != 0) c else naturalCompare(x.name, y.name)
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
 * Android's [android.text.format.Formatter.formatFileSize], the system Files app, and Chrome) and
 * locale-aware decimal and grouping separators.
 *
 * Negative inputs (such as `-1L` unknown-size sentinels) are clamped to `0 B`. Values under 100 in the
 * chosen unit show up to 2 decimal places (omitting redundant trailing zeros); values >= 100 are half-up
 * rounded to whole numbers, promoting to the next unit if rounding reaches 1,000.
 */
fun formatSize(bytes: Long, locale: Locale = Locale.getDefault()): String {
    if (bytes <= 0L) {
        val intFmt = NumberFormat.getIntegerInstance(locale)
        return "${intFmt.format(0L)} B"
    }
    if (bytes < 1_000L) {
        val intFmt = NumberFormat.getIntegerInstance(locale)
        return "${intFmt.format(bytes)} B"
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
            return "${intFmt.format(hundredths / 100L)} ${SI_UNITS[u]}"
        }
        val decFmt = NumberFormat.getNumberInstance(locale).apply {
            minimumFractionDigits = 0
            maximumFractionDigits = 2
        }
        return "${decFmt.format(BigDecimal.valueOf(hundredths, 2))} ${SI_UNITS[u]}"
    }
    var whole = (bytes / divisor) + if (bytes % divisor >= divisor / 2L) 1L else 0L
    if (whole >= 1_000L && u < SI_UNITS.lastIndex) {
        whole = 1L
        u++
    }
    val intFmt = NumberFormat.getIntegerInstance(locale)
    return "${intFmt.format(whole)} ${SI_UNITS[u]}"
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
