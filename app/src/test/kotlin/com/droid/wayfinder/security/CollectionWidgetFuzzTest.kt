// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.droid.wayfinder.IntentGuard
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.CollectionWidgets
import com.droid.wayfinder.data.ColorTag
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.Marks
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.WidgetCollection
import com.droid.wayfinder.data.WidgetConfig
import com.droid.wayfinder.data.WidgetItemAction
import com.droid.wayfinder.widget.CollectionWidgetItemsLoader
import com.droid.wayfinder.widget.CollectionWidgetOpenActivity
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Fuzzes collection widget config parsing, HMAC verification, item tap routing, and display-name
 * sanitization against untrusted / hostile inputs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CollectionWidgetFuzzTest {
    private val k = FuzzKit
    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    @After
    fun tearDown() {
        CollectionWidgetItemsLoader.hasStorageAccessOverride = null
        CollectionWidgetItemsLoader.primaryStorageRootOverride = null
        MainActivity.hasAccessOverride = null
    }

    @Test
    fun widgetConfigParseAndLabelSanitizerNeverThrowOrLeakBidi() {
        k.run("WidgetConfig.parse", 2_000, { r -> k.input(r, 64) }, k.corpus) { raw ->
            val parsed = WidgetConfig.parse(raw)
            if (parsed != null) {
                assertTrue(parsed.collection in WidgetCollection.entries)
            }
            val clean = CollectionWidgets.sanitizeDisplayName(raw)
            assertTrue(
                "BiDi override remained in ${k.escape(clean)}",
                clean.none { it == '\u061C' || it in '\u200E'..'\u200F' || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' },
            )
            assertFalse("NUL remained in ${k.escape(clean)}", clean.contains('\u0000'))
        }
    }

    @Test
    fun forgedAndOutOfBoundsWidgetItemIntentsAreStrictlyRejected() {
        val outside = Files.createTempDirectory("wf-widget-outside-").toFile().apply {
            File(this, "secret.txt").writeText("outside")
        }
        val root = Files.createTempDirectory("wf-widget-root-").toFile().apply {
            File(this, "Documents").mkdirs()
            File(this, "Documents/ok.txt").writeText("ok")
            File(this, ".Wayfinder-Trash/1").mkdirs()
            File(this, ".Wayfinder-Trash/1/deleted.txt").writeText("deleted")
            runCatching {
                Files.createSymbolicLink(
                    File(this, "link_private").toPath(),
                    File(ctx.applicationInfo.dataDir).toPath(),
                )
            }
            runCatching {
                Files.createSymbolicLink(
                    File(this, "link_outside").toPath(),
                    outside.toPath(),
                )
            }
        }
        val canonRoot = root.canonicalPath
        val dataDir = File(ctx.applicationInfo.dataDir).canonicalPath
        val deDataDir = ctx.createDeviceProtectedStorageContext().dataDir.apply { mkdirs() }.canonicalPath
        val trashDir = File(root, ".Wayfinder-Trash").canonicalPath
        val secretKey = IntentGuard.token(ctx)
        val okFile = File(root, "Documents/ok.txt").path
        val seeds = listOf(
            okFile,
            File(root, "link_private").path,
            File(root, "link_outside/secret.txt").path,
            File(root, ".Wayfinder-Trash/1/deleted.txt").path,
            ctx.applicationInfo.dataDir,
            deDataDir,
            "/proc/self/environ",
            outside.path,
            "${root.path}/Documents/../../etc/passwd",
            "${root.path}/Documents/ok.txt\u0000.png",
            "starred://",
            "tag://Urgent",
            "trash://",
        )
        CollectionWidgetItemsLoader.hasStorageAccessOverride = { true }
        CollectionWidgetItemsLoader.primaryStorageRootOverride = root.path
        val marks = Marks(
            starred = seeds.toSet(),
            tags = mapOf(okFile to setOf(ColorTag.Urgent)),
        )
        Settings(ctx).marks = marks.serialize()

        try {
            k.run("CollectionWidgets.resolveItemTarget", 3_000, { r ->
                val base = seeds[r.nextInt(seeds.size)]
                if (r.nextBoolean()) k.mutate(r, base) else k.input(r, 48)
            }, k.corpus + seeds) { raw ->
                // 1. Forged MAC never resolves for collection, view mode, or item.
                assertNull(
                    "Forged collection MAC resolved for ${k.escape(raw)}",
                    CollectionWidgets.resolveCollectionTarget(secretKey, raw, raw),
                )
                assertNull(
                    "Forged view-mode MAC resolved for ${k.escape(raw)}",
                    CollectionWidgets.resolveSetViewModeTarget(secretKey, 17, raw, raw),
                )
                assertNull(
                    "Forged Grid view-mode MAC resolved for ${k.escape(raw)}",
                    CollectionWidgets.resolveSetViewModeTarget(secretKey, 17, "Grid", raw),
                )
                val forgedIntent = Intent(CollectionWidgets.ACTION_OPEN_WIDGET_ITEM).apply {
                    putExtra(CollectionWidgets.EXTRA_WIDGET_COLLECTION, WidgetCollection.Starred.id)
                    putExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_PATH, raw)
                    putExtra(CollectionWidgets.EXTRA_WIDGET_MAC, raw)
                }
                assertFalse(
                    "Forged item intent should never execute: ${k.escape(raw)}",
                    CollectionWidgetOpenActivity.handleIncomingIntent(ctx, forgedIntent),
                )

                // 2. Even with a valid item MAC, path confinement invariants must hold strictly.
                val validMac = CollectionWidgets.computeItemMac(secretKey, WidgetCollection.Starred.id, raw)
                val action = CollectionWidgets.resolveItemTarget(
                    secretKey = secretKey,
                    collectionId = WidgetCollection.Starred.id,
                    itemPath = raw,
                    presentedMac = validMac,
                    marks = marks,
                    trashRoot = trashDir,
                    isSafeLocalPath = { p ->
                        CollectionWidgetItemsLoader.isSafeLocalPath(
                            context = ctx,
                            rawPath = p,
                            primaryRoot = root.path,
                            allowedRoots = listOf(root.path),
                        )
                    },
                    isLocalDirectory = { p -> File(p).isDirectory },
                )
                if (action != null) {
                    val resolvedPath = when (action) {
                        is WidgetItemAction.OpenLocalFile -> action.path
                        is WidgetItemAction.OpenInWayfinder -> action.path
                    }
                    assertFalse("NUL in resolved path", resolvedPath.contains('\u0000'))
                    assertFalse("Virtual path resolved", FsPath.isVirtual(resolvedPath))
                    if (FsPath.isLocalFile(resolvedPath)) {
                        assertFalse("dot-dot segment resolved", resolvedPath.split('/').contains(".."))
                        val canon = File(resolvedPath).canonicalPath
                        assertTrue("Escaped storage root: $canon", FsPath.isWithin(canonRoot, canon))
                        assertFalse("Escaped into private dataDir: $canon", FsPath.isWithin(dataDir, canon))
                        assertFalse("Escaped into DE dataDir: $canon", FsPath.isWithin(deDataDir, canon))
                        assertFalse("Escaped into trash: $canon", FsPath.isWithin(trashDir, canon))
                    }
                }
            }
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }
}
