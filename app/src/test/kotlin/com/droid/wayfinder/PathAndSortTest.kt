// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder

import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileOperations
import com.droid.wayfinder.data.FileRepository
import com.droid.wayfinder.data.FileSystem
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.SortKey
import com.droid.wayfinder.data.formatSize
import com.droid.wayfinder.data.naturalCompare
import com.droid.wayfinder.data.saturatingAddBytes
import com.droid.wayfinder.data.saturatingMultiplyBytes
import com.droid.wayfinder.data.saturatingTotalBytes
import com.droid.wayfinder.data.sortEntries
import kotlinx.coroutines.runBlocking
import java.io.InputStream
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FsPathTest {
    @Test fun parentOfLocal() {
        assertEquals("/a", FsPath.parent("/a/b"))
        assertEquals("/", FsPath.parent("/a"))
        assertNull(FsPath.parent("/"))
    }

    @Test fun parentOfSmb() {
        assertEquals("smb://nas/media", FsPath.parent("smb://nas/media/x"))
        assertEquals("smb://nas", FsPath.parent("smb://nas/media"))
        assertEquals("smb://", FsPath.parent("smb://nas"))
        assertNull(FsPath.parent("smb://"))
    }

    @Test fun parseSmbParts() {
        val p = FsPath.parseSmb("smb://nas/media/Movies/2020")
        assertEquals("nas", p.host); assertEquals("media", p.share); assertEquals("Movies/2020", p.rel)
        assertNull(FsPath.parseSmb("smb://nas").share)
    }

    @Test fun serverInputFormats() {
        assertEquals("smb://nas/media", FsPath.parseServerInput("smb://nas/media/")!!.path)
        assertEquals("smb://192.168.1.20/photos", FsPath.parseServerInput("\\\\192.168.1.20\\photos")!!.path)
        val u = FsPath.parseServerInput("smb://bob@nas/docs")!!
        assertEquals("bob", u.user); assertEquals("nas", u.host); assertEquals("smb://nas/docs", u.path)
        assertNull(FsPath.parseServerInput("  "))
    }

    @Test fun withinChecks() {
        assertTrue(FsPath.isWithin("/a/b", "/a/b/c"))
        assertTrue(FsPath.isWithin("/a/b", "/a/b"))
        assertTrue(!FsPath.isWithin("/a/b", "/a/bc"))
    }

    @Test fun breadcrumbsUseRootLabel() {
        val roots = mapOf("/storage/emulated/0" to "Internal storage")
        val c = FsPath.breadcrumbs("/storage/emulated/0/Documents/Work", roots)
        assertEquals(listOf("Internal storage", "Documents", "Work"), c.map { it.first })
        assertEquals("/storage/emulated/0/Documents", c[1].second)
        val smb = FsPath.breadcrumbs("smb://nas/media/x", roots)
        assertEquals(listOf("Network", "nas", "media", "x"), smb.map { it.first })
    }

    @Test fun childJoin() {
        assertEquals("/a/b", FsPath.child("/a", "b"))
        assertEquals("/b", FsPath.child("/", "b"))
    }
}

class SortingTest {
    private fun f(name: String, dir: Boolean = false, size: Long = 0, mod: Long = 0) =
        FileEntry("/x/$name", name, dir, size, mod)

    @Test fun naturalOrder() {
        assertTrue(naturalCompare("file2", "file10") < 0)
        assertTrue(naturalCompare("File", "file") == 0)
        assertTrue(naturalCompare("a", "B") < 0)
    }

    @Test fun foldersFirstThenName() {
        val out = sortEntries(listOf(f("b.txt"), f("a", dir = true), f("a.txt")), SortKey.Name, true).map { it.name }
        assertEquals(listOf("a", "a.txt", "b.txt"), out)
    }

    @Test fun descendingKeepsFoldersFirst() {
        val out = sortEntries(listOf(f("a.txt", size = 5), f("z", dir = true), f("b.txt", size = 9)), SortKey.Size, false).map { it.name }
        assertEquals(listOf("z", "b.txt", "a.txt"), out)
    }

    @Test fun sizeFormatting() {
        val us = java.util.Locale.US
        assertEquals("0 B", formatSize(0, us))
        assertEquals("512 B", formatSize(512, us))
        assertEquals("999 B", formatSize(999, us))
        assertEquals("1 KB", formatSize(1_000, us))
        assertEquals("1.02 KB", formatSize(1_024, us))
        assertEquals("1.01 MB", formatSize(1_005_000, us))
        assertEquals("1.5 MB", formatSize(1_500_000, us))
        assertEquals("24.68 MB", formatSize(24_680_000, us))

        // Regression cases matching Android system Files (Formatter.formatFileSize) and Chrome SI units:
        assertEquals("100 MB", formatSize(100_000_000, us))
        assertEquals("100 MB", formatSize(100_139_008, us))
        assertEquals("109 MB", formatSize(109_000_000, us))
        assertEquals("109 MB", formatSize(109_051_904, us))
        assertEquals("110 MB", formatSize(109_800_000, us))
        assertEquals("6.48 GB", formatSize(6_480_000_000L, us))

        // Rounding and unit-promotion boundaries:
        assertEquals("99.99 MB", formatSize(99_994_999, us))
        assertEquals("100 MB", formatSize(99_995_000, us))
        assertEquals("999 KB", formatSize(999_499, us))
        assertEquals("1 MB", formatSize(999_500, us))
        assertEquals("1 GB", formatSize(999_500_000, us))
        assertEquals("2 TB", formatSize(2_000_000_000_000L, us))
        assertEquals("9.22 EB", formatSize(Long.MAX_VALUE, us))
        assertEquals("0 B", formatSize(-1L, us))
        assertEquals("0 B", formatSize(Long.MIN_VALUE, us))
    }

    @Test fun saturatingByteMathPreventsOverflowAndNegativeSpoofing() = runBlocking {
        assertEquals(0L, saturatingAddBytes(-100L, -50L))
        assertEquals(100L, saturatingAddBytes(100L, -50L))
        assertEquals(Long.MAX_VALUE, saturatingAddBytes(Long.MAX_VALUE, 1L))
        assertEquals(Long.MAX_VALUE, saturatingAddBytes(Long.MAX_VALUE - 10L, 100L))

        assertEquals(0L, saturatingMultiplyBytes(-1L, 4096L))
        assertEquals(0L, saturatingMultiplyBytes(1024L, 0L))
        assertEquals(4_096_000L, saturatingMultiplyBytes(1_000L, 4_096L))
        assertEquals(Long.MAX_VALUE, saturatingMultiplyBytes(Long.MAX_VALUE, 4_096L))

        val entries = listOf(
            f("huge1.bin", size = Long.MAX_VALUE - 5L),
            f("huge2.bin", size = 1_000L),
            f("spoof.bin", size = -1_000L),
            f("subdir", dir = true, size = 999_999L),
        )
        assertEquals(Long.MAX_VALUE, entries.saturatingTotalBytes())

        // Verify FileOperations.measure (used by PropertiesDialog and transfer progress) saturates cleanly:
        val byPath = entries.associateBy { it.path }
        val rootDir = FileEntry("/x", "x", isDir = true)
        val fakeFs = object : FileSystem {
            override fun list(path: String): List<FileEntry> = if (path == "/x") entries else emptyList()
            override fun stat(path: String): FileEntry? = if (path == "/x") rootDir else byPath[path]
            override fun mkdir(path: String) = throw UnsupportedOperationException()
            override fun createFile(path: String) = throw UnsupportedOperationException()
            override fun delete(path: String) = throw UnsupportedOperationException()
            override fun rename(path: String, newName: String): String = throw UnsupportedOperationException()
            override fun openInput(path: String): InputStream = throw UnsupportedOperationException()
            override fun openOutput(path: String): OutputStream = throw UnsupportedOperationException()
        }
        val ops = FileOperations(FileRepository(local = fakeFs, smb = fakeFs, trash = null))
        val (measuredBytes, measuredItems) = ops.measure(listOf("/x"))
        assertEquals(Long.MAX_VALUE, measuredBytes)
        assertEquals(3, measuredItems)

        val (spoofBytes, _) = ops.measure(listOf("/x/spoof.bin"))
        assertEquals(0L, spoofBytes)
    }

    @Test fun sizeFormattingInvariantsAcrossEntireLongRange() {
        val us = java.util.Locale.US
        assertEquals("0 B", formatSize(Long.MIN_VALUE, us))

        val validUnits = setOf("B", "KB", "MB", "GB", "TB", "PB", "EB")
        val rng = java.util.Random(0x51_1000L)
        val samples = mutableListOf(0L, 1L, 999L, Long.MAX_VALUE)
        var pow = 1_000L
        repeat(6) {
            for (delta in longArrayOf(-501L, -500L, -1L, 0L, 1L, 500L)) {
                val a = pow + delta
                if (a >= 0L) samples += a
                val b = (pow / 10L) * 999L + (pow / 1_000L) * 500L + delta
                if (b >= 0L) samples += b
                val c = (pow * 99L) + (pow / 1_000L) * 995L + delta
                if (c >= 0L) samples += c
            }
            if (pow <= Long.MAX_VALUE / 1_000L) pow *= 1_000L
        }
        repeat(2_000) {
            samples += (rng.nextLong() and Long.MAX_VALUE)
        }

        for (bytes in samples) {
            val formatted = formatSize(bytes, us)
            val parts = formatted.split(' ')
            assertEquals("Unexpected token count for $bytes -> '$formatted'", 2, parts.size)
            val (numStr, unit) = parts
            assertTrue("Invalid unit in '$formatted'", unit in validUnits)
            assertTrue("Unpromoted 1,000 rollover in '$formatted'", !numStr.startsWith("1,000"))
            if ('.' in numStr) {
                assertTrue("Trailing zero in '$formatted'", !numStr.endsWith("0"))
                val intPart = numStr.substringBefore('.').replace(",", "").toLong()
                assertTrue("Values >= 100 must omit decimals: '$formatted'", intPart < 100L)
            }
        }
    }

    @Test fun localizedDateFormattingRespectsLocaleAndZeroTimestamps() {
        assertEquals("", com.droid.wayfinder.ui.formatDate(0L))
        assertEquals("—", com.droid.wayfinder.ui.formatDateFull(0L))
        val now = System.currentTimeMillis()
        val usFormatted = com.droid.wayfinder.ui.formatDate(now, java.util.Locale.US)
        val ukFormatted = com.droid.wayfinder.ui.formatDate(now, java.util.Locale.UK)
        assertTrue(usFormatted.isNotBlank())
        assertTrue(ukFormatted.isNotBlank())
        assertTrue(com.droid.wayfinder.ui.formatDateFull(now, java.util.Locale.US).isNotBlank())
    }
}
