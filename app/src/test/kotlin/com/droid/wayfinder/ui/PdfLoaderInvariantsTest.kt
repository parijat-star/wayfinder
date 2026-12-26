// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PdfLoaderInvariantsTest {
    private class FakePdfPageSource(
        override val pageCount: Int,
        private val closeCount: AtomicInteger,
        private val onRender: (index: Int, maxWidth: Int, maxHeight: Int) -> ImageBitmap? = { _, _, _ -> null },
    ) : PdfPageSource {
        override fun renderPage(index: Int, maxWidth: Int, maxHeight: Int): ImageBitmap? =
            onRender(index, maxWidth, maxHeight)

        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    @Test
    fun renderPdfPagesReturnsEmptyListOnTimeout() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val file = File(app.cacheDir, "timeout-sample.pdf").apply {
            writeBytes(byteArrayOf(0x25, 0x50, 0x44, 0x46))
        }
        try {
            val never = CompletableDeferred<PdfPageSource>()
            val pages = renderPdfPagesWithOpener(
                file = file,
                openTimeoutMs = 50L,
                opener = { never.await() },
            )
            assertTrue(pages.isEmpty())
        } finally {
            file.delete()
        }
    }

    @Test
    fun renderPdfPagesClosesSourceWhenCancelledDuringOpen() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val file = File(app.cacheDir, "cancel-sample.pdf").apply {
            writeBytes(byteArrayOf(0x25, 0x50, 0x44, 0x46))
        }
        try {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val closeCount = AtomicInteger(0)
            var sawCancellation = false
            val job = launch {
                try {
                    renderPdfPagesWithOpener(
                        file = file,
                        openTimeoutMs = 5_000L,
                        opener = {
                            entered.complete(Unit)
                            release.await()
                            FakePdfPageSource(pageCount = 0, closeCount = closeCount)
                        },
                    )
                } catch (_: CancellationException) {
                    sawCancellation = true
                }
            }
            entered.await()
            job.cancel()
            release.complete(Unit)
            job.join()
            assertTrue(sawCancellation)
            assertEquals(1, closeCount.get())
        } finally {
            file.delete()
        }
    }

    @Test
    fun renderPdfPagesCapsPageCountPassesBoundedLimitsAndClosesSource() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val file = File(app.cacheDir, "paged-sample.pdf").apply {
            writeBytes(byteArrayOf(0x25, 0x50, 0x44, 0x46))
        }
        try {
            val closeCount = AtomicInteger(0)
            val renderedIndices = mutableListOf<Int>()
            val seenLimits = mutableListOf<Pair<Int, Int>>()
            val pages = renderPdfPagesWithOpener(
                file = file,
                openTimeoutMs = 5_000L,
                opener = {
                    FakePdfPageSource(
                        pageCount = 200,
                        closeCount = closeCount,
                    ) { index, maxWidth, maxHeight ->
                        renderedIndices += index
                        seenLimits += (maxWidth to maxHeight)
                        Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).asImageBitmap()
                    }
                },
            )
            assertEquals(8, pages.size)
            assertEquals((0 until 8).toList(), renderedIndices)
            assertTrue(seenLimits.all { it == (PDF_MAX_PAGE_WIDTH to PDF_MAX_PAGE_HEIGHT) })
            assertEquals(1, closeCount.get())
        } finally {
            file.delete()
        }
    }

    @Test
    fun computeBoundedPdfPageSizeRejectsNonPositiveAndBoundsExtremeAspectRatios() {
        assertNull(computeBoundedPdfPageSize(0, 100))
        assertNull(computeBoundedPdfPageSize(100, 0))
        assertNull(computeBoundedPdfPageSize(-10, 100))
        assertNull(computeBoundedPdfPageSize(100, -10))

        // Huge square page is clamped inside PDF_MAX_PAGE_WIDTH x PDF_MAX_PAGE_HEIGHT.
        val huge = computeBoundedPdfPageSize(100_000, 100_000)!!
        assertEquals(PDF_MAX_PAGE_WIDTH, huge.width)
        assertEquals(PDF_MAX_PAGE_WIDTH, huge.height)

        // Extremely wide banner page never drops height below 1 or exceeds maxWidth.
        val wide = computeBoundedPdfPageSize(1_000_000, 1)!!
        assertEquals(PDF_MAX_PAGE_WIDTH, wide.width)
        assertEquals(1, wide.height)

        // Extremely tall page never drops width below 1 or exceeds maxHeight.
        val tall = computeBoundedPdfPageSize(1, 1_000_000)!!
        assertEquals(1, tall.width)
        assertEquals(PDF_MAX_PAGE_HEIGHT, tall.height)
    }
}
