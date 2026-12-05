// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.droid.wayfinder.IntentGuard
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.ShortcutWidgetAction
import com.droid.wayfinder.data.ShortcutWidgetConfig
import com.droid.wayfinder.data.ShortcutWidgets
import com.droid.wayfinder.widget.CollectionWidgetItemsLoader
import com.droid.wayfinder.widget.ShortcutWidgetOpenActivity
import com.droid.wayfinder.widget.ShortcutWidgetProvider
import com.droid.wayfinder.widget.ShortcutWidgetStore
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor

/**
 * Fuzzes 1×1 file/folder shortcut widget config serialization, HMAC verification, and
 * path confinement against untrusted / hostile inputs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShortcutWidgetFuzzTest {
    private val k = FuzzKit
    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun setUp() {
        ShortcutWidgetProvider.updateExecutorOverride = Executor { it.run() }
        ShortcutWidgetStore(ctx).clearAllForTests()
    }

    @After
    fun tearDown() {
        ShortcutWidgetProvider.updateExecutorOverride = null
        CollectionWidgetItemsLoader.hasStorageAccessOverride = null
        CollectionWidgetItemsLoader.primaryStorageRootOverride = null
        MainActivity.hasAccessOverride = null
        ShortcutWidgetStore(ctx).clearAllForTests()
    }

    @Test
    fun shortcutWidgetConfigParseAndLabelSanitizerNeverThrowOrLeakBidi() {
        k.run("ShortcutWidgetConfig.parse", 2_000, { r -> k.input(r, 64) }, k.corpus) { raw ->
            val parsed = ShortcutWidgetConfig.parse(raw)
            if (parsed != null) {
                assertFalse("NUL remained in parsed path", parsed.path.contains('\u0000'))
                assertFalse("Virtual path parsed", FsPath.isVirtual(parsed.path))
                val label = parsed.resolvedLabel()
                assertTrue(
                    "BiDi override remained in ${k.escape(label)}",
                    label.none { it == '\u061C' || it in '\u200E'..'\u200F' || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' },
                )
            }
            val clean = ShortcutWidgetConfig.sanitizeLabel(raw)
            assertFalse("NUL remained in ${k.escape(clean)}", clean.contains('\u0000'))
        }
    }

    @Test
    fun forgedAndOutOfBoundsShortcutWidgetIntentsAreStrictlyRejected() {
        val outside = Files.createTempDirectory("wf-scwidget-outside-").toFile().apply {
            File(this, "secret.txt").writeText("outside")
        }
        val root = Files.createTempDirectory("wf-scwidget-root-").toFile().apply {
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
            File(root, "Documents").path,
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
            "trash://",
        )
        CollectionWidgetItemsLoader.hasStorageAccessOverride = { true }
        CollectionWidgetItemsLoader.primaryStorageRootOverride = root.path
        ShortcutWidgetStore(ctx).save(19, ShortcutWidgetConfig(okFile, "ok.txt", isDir = false))

        try {
            k.run("ShortcutWidgets.resolveTarget", 3_000, { r ->
                val base = seeds[r.nextInt(seeds.size)]
                if (r.nextBoolean()) k.mutate(r, base) else k.input(r, 48)
            }, k.corpus + seeds) { raw ->
                // 1. Forged intent never executes.
                val forgedIntent = Intent(ShortcutWidgets.ACTION_OPEN_SHORTCUT_WIDGET).apply {
                    putExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_ID, 19)
                    putExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_PATH, raw)
                    putExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_MAC, raw)
                }
                assertFalse(
                    "Forged shortcut widget intent should never execute: ${k.escape(raw)}",
                    ShortcutWidgetOpenActivity.handleIncomingIntent(ctx, forgedIntent),
                )

                // 2. Even with a valid MAC and matching stored config, confinement invariants hold strictly.
                val validMac = ShortcutWidgets.computeWidgetMac(secretKey, 21, raw)
                val stored = ShortcutWidgetConfig(path = raw, label = "test", isDir = false)
                val action = ShortcutWidgets.resolveTarget(
                    secretKey = secretKey,
                    appWidgetId = 21,
                    targetPath = raw,
                    presentedMac = validMac,
                    storedConfig = stored,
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
                        is ShortcutWidgetAction.OpenLocalFile -> action.path
                        is ShortcutWidgetAction.OpenInWayfinder -> action.path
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

                // 3. Invalid widget ID is always rejected.
                assertNull(
                    ShortcutWidgets.resolveTarget(
                        secretKey = secretKey,
                        appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID,
                        targetPath = okFile,
                        presentedMac = ShortcutWidgets.computeWidgetMac(secretKey, 1, okFile),
                        storedConfig = ShortcutWidgetConfig(okFile, "ok.txt", false),
                        trashRoot = trashDir,
                        isSafeLocalPath = { true },
                        isLocalDirectory = { false },
                    ),
                )
            }
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }
}
