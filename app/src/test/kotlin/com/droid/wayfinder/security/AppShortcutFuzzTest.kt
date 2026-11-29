// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.droid.wayfinder.AppShortcutSync
import com.droid.wayfinder.IntentGuard
import com.droid.wayfinder.data.AppShortcuts
import com.droid.wayfinder.data.FsPath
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
 * Fuzzes dynamic app shortcut planning and incoming ACTION_OPEN_SHORTCUT intent resolution.
 * Invariants:
 * - Unauthenticated / forged intents NEVER resolve.
 * - Authenticated intents never throw and never resolve to Wayfinder's private/Direct Boot data dirs,
 *   outside mounted storage roots, trash dirs, leaf or ancestor symlinks, NUL / dot-dot paths, or unpinned remotes.
 * - Planned shortcut labels never contain BiDi overrides, dangling UTF-16 surrogates, or leaked emails/IPs,
 *   and shortcut intents never expose IntentGuard.EXTRA_TOKEN or remote paths.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppShortcutFuzzTest {
    private val k = FuzzKit
    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private fun sharedRoot(): Pair<File, File> {
        val outside = Files.createTempDirectory("wf-fuzz-outside-").toFile().apply {
            File(this, "sub").mkdirs()
        }
        val root = Files.createTempDirectory("wf-fuzz-shortcuts-").toFile().apply {
            File(this, "Download").mkdirs()
            File(this, "Documents/Work").mkdirs()
            File(this, ".Wayfinder-Trash/deleted").mkdirs()
            File(this, "notes.txt").writeText("not a directory")
            runCatching {
                Files.createSymbolicLink(File(this, "link_to_private").toPath(), File(ctx.applicationInfo.dataDir).toPath())
            }
            runCatching {
                Files.createSymbolicLink(File(this, "link_to_outside").toPath(), outside.toPath())
            }
            runCatching {
                Files.createSymbolicLink(File(this, "link_to_trash").toPath(), File(this, ".Wayfinder-Trash").toPath())
            }
        }
        return root to outside
    }

    @Test
    fun unauthenticatedShortcutIntentsAlwaysRejectAndAuthenticatedOnesStayConfined() {
        val (root, outside) = sharedRoot()
        val canonRoot = root.canonicalPath
        val dataDir = File(ctx.applicationInfo.dataDir).canonicalPath
        val deDataDir = ctx.createDeviceProtectedStorageContext().dataDir.apply { mkdirs() }.canonicalPath
        val trashDir = File(root, ".Wayfinder-Trash").canonicalPath
        val pinned = listOf(File(root, "Download").path, File(root, "Documents/Work").path)
        val secretKey = IntentGuard.token(ctx)
        val seeds = listOf(
            File(root, "Download").path,
            File(root, "link_to_private").path,
            File(root, "link_to_outside/sub").path,
            File(root, "link_to_trash").path,
            File(root, "notes.txt").path,
            File(root, ".Wayfinder-Trash/deleted").path,
            ctx.applicationInfo.dataDir,
            deDataDir,
            "/proc/self/task",
            outside.path,
            "${root.path}/Download/../../etc/passwd",
            "smb://attacker.local/share",
            "onedrive://spoof@example.com/root",
            "gdrive://victim@example.com/root",
            "trash://",
            "recents://",
            "${root.path}/Download\u0000/x",
        )
        try {
            k.run("AppShortcutSync.resolveIncomingShortcut", 4_000, { r ->
                val base = seeds[r.nextInt(seeds.size)]
                if (r.nextBoolean()) k.mutate(r, base) else k.input(r, 48)
            }, k.corpus + seeds) { raw ->
                // 1. Forged / unauthenticated intent must always return null.
                val forged = Intent(AppShortcuts.ACTION_OPEN_SHORTCUT).apply {
                    putExtra(AppShortcuts.EXTRA_SHORTCUT_ID, raw)
                    putExtra(AppShortcuts.EXTRA_SHORTCUT_PATH, raw)
                    putExtra(AppShortcuts.EXTRA_SHORTCUT_MAC, raw)
                }
                assertNull(
                    "Unauthenticated intent resolved for ${k.escape(raw)}",
                    AppShortcutSync.resolveIncomingShortcut(
                        context = ctx,
                        intent = forged,
                        primaryStorageRoot = root.path,
                        pinnedOverride = pinned,
                        allowedRootsOverride = listOf(root.path),
                    ),
                )

                // 2. Even with a valid MAC, path confinement invariants must hold strictly.
                val id = AppShortcuts.shortcutId(raw, secretKey)
                val mac = AppShortcuts.computeShortcutMac(secretKey, id, raw)
                val signed = Intent(AppShortcuts.ACTION_OPEN_SHORTCUT).apply {
                    putExtra(AppShortcuts.EXTRA_SHORTCUT_ID, id)
                    putExtra(AppShortcuts.EXTRA_SHORTCUT_PATH, raw)
                    putExtra(AppShortcuts.EXTRA_SHORTCUT_MAC, mac)
                }
                val resolved = AppShortcutSync.resolveIncomingShortcut(
                    context = ctx,
                    intent = signed,
                    primaryStorageRoot = root.path,
                    pinnedOverride = pinned,
                    allowedRootsOverride = listOf(root.path),
                )
                if (resolved != null) {
                    assertFalse("NUL in output for ${k.escape(raw)}", resolved.contains('\u0000'))
                    assertFalse("virtual path resolved: ${k.escape(resolved)}", FsPath.isVirtual(resolved))
                    assertFalse("archive path resolved: ${k.escape(resolved)}", FsPath.isZip(resolved))
                    assertFalse("unpinned remote resolved: ${k.escape(resolved)}", FsPath.isRemote(resolved) && resolved !in pinned)
                    if (FsPath.isLocalFile(resolved)) {
                        assertFalse("dot-dot segment in ${k.escape(resolved)}", resolved.split('/').contains(".."))
                        val file = File(resolved)
                        assertTrue("resolved local path must exist as dir: ${k.escape(resolved)}", file.isDirectory)
                        val canon = file.canonicalPath
                        assertTrue("escaped storage root: ${k.escape(canon)}", FsPath.isWithin(canonRoot, canon))
                        assertFalse("private app path escaped: ${k.escape(canon)}", FsPath.isWithin(dataDir, canon))
                        assertFalse("device-protected path escaped: ${k.escape(canon)}", FsPath.isWithin(deDataDir, canon))
                        assertFalse("trash dir escaped: ${k.escape(canon)}", FsPath.isWithin(trashDir, canon))
                    }
                }
            }
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun plannedShortcutsScrubSensitiveMetadataStripBidiAndPreserveSurrogates() {
        val (root, outside) = sharedRoot()
        val secretKey = IntentGuard.token(ctx)
        try {
            k.run("AppShortcuts.planShortcuts", 1_500, { r ->
                val prefix = listOf(
                    "${root.path}/",
                    "smb://10.20.30.40/",
                    "onedrive://alex@example.com/",
                    "gdrive://alex@example.com/",
                    "saf://m/",
                    "\u202E",
                    "\uD83D\uDCC1",
                    "",
                ).random(r)
                prefix + k.input(r, 36)
            }, k.corpus) { candidate ->
                val rootLabels = mapOf(
                    "saf://m" to "Drive (alex@example.com)",
                    candidate to "${FsPath.name(candidate)} on 10.20.30.40",
                )
                val specs = AppShortcuts.planShortcuts(
                    pins = listOf(candidate, "${root.path}/Download"),
                    maxCount = 5,
                    primaryStorageRoot = root.path,
                    rootLabels = rootLabels,
                    trashRoot = File(root, ".Wayfinder-Trash").path,
                    secretKey = secretKey,
                )
                for (spec in specs) {
                    assertTrue(spec.shortLabel.isNotBlank())
                    assertTrue(spec.longLabel.isNotBlank())
                    assertFalse(spec.id.contains('\u0000'))
                    for (label in listOf(spec.shortLabel, spec.longLabel)) {
                        assertTrue(
                            "BiDi override remained in ${k.escape(label)}",
                            label.none { it == '\u061C' || it in '\u200E'..'\u200F' || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' },
                        )
                        // Verify no newly introduced dangling high surrogate at truncation boundary.
                        if (label.endsWith("…") && label.length >= 2) {
                            assertFalse("Dangling high surrogate before ellipsis in ${k.escape(label)}", label[label.length - 2].isHighSurrogate())
                        }
                    }
                    val intent = AppShortcutSync.buildShortcutIntent(ctx, spec)
                    assertFalse(intent.hasExtra(IntentGuard.EXTRA_TOKEN))
                    for (internalExtra in IntentGuard.INTERNAL_EXTRAS) {
                        assertFalse(intent.hasExtra(internalExtra))
                    }
                    if (FsPath.isRemote(spec.path)) {
                        assertFalse("Remote shortcut must not expose path extra", intent.hasExtra(AppShortcuts.EXTRA_SHORTCUT_PATH))
                        assertFalse("Remote label leaked email: ${spec.longLabel}", spec.longLabel.contains("alex@example.com"))
                        assertFalse("Remote label leaked IP: ${spec.longLabel}", spec.longLabel.contains("10.20.30.40"))
                    }
                }
            }
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }
}
