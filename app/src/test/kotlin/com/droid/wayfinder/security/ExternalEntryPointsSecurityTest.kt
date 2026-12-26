// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.SystemDocumentsBridge
import com.droid.wayfinder.qa.VmHarness
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.widget.CollectionWidgetProvider
import com.droid.wayfinder.widget.ShortcutWidgetProvider
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ExternalEntryPointsSecurityTest {
    private val harnesses = mutableListOf<VmHarness>()
    private fun harness() = VmHarness().also { harnesses += it }

    @After
    fun tearDown() {
        harnesses.forEach { it.close() }
    }

    @Test
    fun isOwnFileProviderHandlesUserIdPrefixAndCase() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pkg = app.packageName
        assertTrue(MainActivity.isOwnFileProvider(app, Uri.parse("content://$pkg.fileprovider/a/b")))
        assertTrue(MainActivity.isOwnFileProvider(app, Uri.parse("content://0@$pkg.fileprovider/a/b")))
        assertTrue(MainActivity.isOwnFileProvider(app, Uri.parse("content://10@${pkg.uppercase()}.FILEPROVIDER/a")))
        assertFalse(MainActivity.isOwnFileProvider(app, Uri.parse("content://com.other.app.fileprovider/a")))
        assertFalse(MainActivity.isOwnFileProvider(app, Uri.parse("file:///$pkg.fileprovider/a")))
        assertFalse(MainActivity.isOwnFileProvider(app, null))
    }

    @Test
    fun externalLocalUriRejectsZipSyntaxDotDotSymlinksForbiddenRestrictedTrashAndUnmountedRoots() {
        val h = harness()
        val realDir = h.dir("shared")
        val realFile = File(realDir, "sample.txt").apply { writeText("ok") }
        val linkDir = File(h.root, "linked")
        Files.createSymbolicLink(linkDir.toPath(), realDir.toPath())

        val androidDataFile = h.file("Android/data/com.other.app/files/secret.txt", "secret")
        val androidObbFile = h.file("android/OBB/com.other.app/main.obb", "obb")
        val trashedFile = h.file(".Wayfinder-Trash/slot1/deleted.txt", "trashed")
        val trashedLowerFile = h.file(".wayfinder-trash/slot2/deleted.txt", "trashed")

        // Legitimate file under primaryStorageRoot resolves.
        assertEquals(
            realFile.path,
            MainActivity.resolveViewTargetPath(h.app, Uri.fromFile(realFile), "text/plain", h.root.path),
        )

        // Archive syntax (!), dot-dot traversal, and symlink ancestors are rejected.
        for (rejectedUri in listOf(
            Uri.parse("file://${h.root.path}/shared/archive.zip!"),
            Uri.parse("file://${h.root.path}/shared/archive.tar.gz!"),
            Uri.parse("file://${h.root.path}/shared/archive.tgz!"),
            Uri.parse("file://${h.root.path}/shared/archive.tar!"),
            Uri.parse("file://${h.root.path}/shared/../shared/sample.txt"),
            Uri.parse("file://${h.root.path}/shared/./sample.txt"),
            Uri.parse("file://${linkDir.path}/sample.txt"),
            Uri.fromFile(androidDataFile),
            Uri.fromFile(androidObbFile),
            Uri.fromFile(trashedFile),
            Uri.fromFile(trashedLowerFile),
            Uri.parse("file:///etc/hosts"),
            Uri.parse("file:///proc/self/cmdline"),
            Uri.parse("file:///mnt/vendor/secret.txt"),
            Uri.parse("file:///storage/UNMOUNTED-1234/file.txt"),
            DocumentsContract.buildDocumentUri(
                "com.android.providers.downloads.documents",
                "raw:${h.root.path}/shared/archive.zip!",
            ),
            DocumentsContract.buildDocumentUri(
                SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY,
                "primary:Android/data/com.other.app/files/secret.txt",
            ),
            DocumentsContract.buildDocumentUri(
                SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY,
                "primary:.Wayfinder-Trash/slot1/deleted.txt",
            ),
        )) {
            assertNull(
                "Expected resolveViewTargetPath to reject $rejectedUri",
                MainActivity.resolveViewTargetPath(h.app, rejectedUri, "text/plain", h.root.path),
            )
        }
    }

    @Test
    fun externalContentUriEnforcesTrustedSystemDocAuthoritiesAndRejectsSelfOrUserPrefix() {
        val h = harness()
        val app = h.app
        val shadowPm = shadowOf(app.packageManager)

        val thirdPartyAuth = "com.thirdparty.evil.documents"
        shadowPm.addOrUpdateProvider(
            ProviderInfo().apply {
                authority = thirdPartyAuth
                packageName = "com.thirdparty.evil"
                name = "com.thirdparty.evil.DocsProvider"
                applicationInfo = ApplicationInfo().apply {
                    packageName = "com.thirdparty.evil"
                    flags = 0
                }
            },
        )
        val systemAuth = "com.system.trusted.documents"
        shadowPm.addOrUpdateProvider(
            ProviderInfo().apply {
                authority = systemAuth
                packageName = "com.system.trusted"
                name = "com.system.trusted.DocsProvider"
                applicationInfo = ApplicationInfo().apply {
                    packageName = "com.system.trusted"
                    flags = ApplicationInfo.FLAG_SYSTEM
                }
            },
        )

        assertEquals(
            "doc://$systemAuth/doc1",
            MainActivity.resolveViewTargetPath(
                app,
                Uri.parse("content://$systemAuth/document/doc1"),
                null,
                h.root.path,
            ),
        )
        assertNull(
            MainActivity.resolveViewTargetPath(
                app,
                Uri.parse("content://$thirdPartyAuth/document/doc1"),
                null,
                h.root.path,
            ),
        )
        assertNull(
            MainActivity.resolveViewTargetPath(
                app,
                Uri.parse("content://0@$systemAuth/document/doc1"),
                null,
                h.root.path,
            ),
        )
        assertNull(
            MainActivity.resolveViewTargetPath(
                app,
                Uri.parse("content://0@${app.packageName}.fileprovider/remote-open/secret.zip"),
                "application/zip",
                h.root.path,
            ),
        )
    }

    @Test
    fun browseAndManageDocumentIntentsRequireManageDocumentsPermission() {
        val h = harness()
        val app = h.app
        val shadowPm = shadowOf(app.packageManager)
        val systemAuth = "com.system.trusted.documents"
        shadowPm.addOrUpdateProvider(
            ProviderInfo().apply {
                authority = systemAuth
                packageName = "com.system.trusted"
                name = "com.system.trusted.DocsProvider"
                applicationInfo = ApplicationInfo().apply {
                    packageName = "com.system.trusted"
                    flags = ApplicationInfo.FLAG_SYSTEM
                }
            },
        )

        val browseIntent = Intent("android.provider.action.BROWSE", Uri.parse("content://$systemAuth/document/doc1"))
        val manageIntent = Intent("android.provider.action.MANAGE_DOCUMENT", Uri.parse("content://$systemAuth/document/doc1"))

        // Without MANAGE_DOCUMENTS, both intents are rejected.
        shadowOf(app).denyPermissions(Manifest.permission.MANAGE_DOCUMENTS)
        assertNull(MainActivity.externalTargetPath(app, browseIntent))
        assertNull(MainActivity.externalTargetPath(app, manageIntent))

        // With MANAGE_DOCUMENTS, both intents resolve.
        shadowOf(app).grantPermissions(Manifest.permission.MANAGE_DOCUMENTS)
        assertEquals("doc://$systemAuth/doc1", MainActivity.externalTargetPath(app, browseIntent))
        assertEquals("doc://$systemAuth/doc1", MainActivity.externalTargetPath(app, manageIntent))
    }

    @Test
    fun onNewIntentSanitizesExtrasBeforeSetIntentAndNeverPersistsUnsolicitedTreeGrants() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prevAccess = MainActivity.hasAccessOverride
        MainActivity.hasAccessOverride = { false }
        try {
            Robolectric.buildActivity(MainActivity::class.java, Intent(Intent.ACTION_MAIN))
                .create()
                .use { controller ->
                    val spoofed = Intent(Intent.ACTION_VIEW).apply {
                        data = DocumentsContract.buildTreeDocumentUri("com.example.provider", "root")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                        putExtra(BrowserViewModel.EXTRA_PATH, "/data/local/tmp")
                        putExtra(BrowserViewModel.EXTRA_NEW_WINDOW, true)
                        putExtra("com.attacker.extra.UNTRUSTED", "payload")
                    }
                    controller.newIntent(spoofed)
                    val args = controller.get().defaultViewModelCreationExtras[DEFAULT_ARGS_KEY]
                    assertNull(args?.getString(BrowserViewModel.EXTRA_PATH))
                    assertNull(args?.getString("com.attacker.extra.UNTRUSTED"))
                    assertTrue(
                        "Unsolicited incoming tree URI must not be persisted",
                        app.contentResolver.persistedUriPermissions.isEmpty(),
                    )
                }
        } finally {
            MainActivity.hasAccessOverride = prevAccess
        }
    }

    @Test
    fun coldContentViewSetsNewWindowAndForwardsOnlyWhitelistedViewModelExtras() {
        val prevAccess = MainActivity.hasAccessOverride
        MainActivity.hasAccessOverride = { false }
        try {
            val coldContentIntent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(Uri.parse("content://com.example.other/archive.zip"), "application/zip")
                .putExtra("com.attacker.extra.UNKNOWN", "drop-me")
            Robolectric.buildActivity(MainActivity::class.java, coldContentIntent)
                .create()
                .use { controller ->
                    val args = controller.get().defaultViewModelCreationExtras[DEFAULT_ARGS_KEY]
                    assertNotNull(args)
                    assertTrue(
                        "Cold content:// ACTION_VIEW must set EXTRA_NEW_WINDOW before VM creation",
                        args?.getBoolean(BrowserViewModel.EXTRA_NEW_WINDOW, false) == true,
                    )
                    assertFalse(args?.containsKey("com.attacker.extra.UNKNOWN") == true)
                }
        } finally {
            MainActivity.hasAccessOverride = prevAccess
        }
    }

    @Test
    fun isPrivateAppPathFailsClosedWhenPrivateDirsUnavailable() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val emptyInfoCtx = object : ContextWrapper(app) {
            override fun getApplicationInfo(): ApplicationInfo = ApplicationInfo().apply {
                dataDir = ""
                deviceProtectedDataDir = ""
            }

            override fun createDeviceProtectedStorageContext(): android.content.Context = this
            override fun getDataDir(): File = File("")
        }
        assertTrue(MainActivity.isPrivateAppPath(emptyInfoCtx, "/storage/emulated/0/Download/file.txt"))
    }

    @Test
    fun widgetProviderReceiversAreNotExportedInManifest() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pm = app.packageManager
        val collectionReceiver = pm.getReceiverInfo(ComponentName(app, CollectionWidgetProvider::class.java), 0)
        val shortcutReceiver = pm.getReceiverInfo(ComponentName(app, ShortcutWidgetProvider::class.java), 0)
        assertFalse("CollectionWidgetProvider must not be exported", collectionReceiver.exported)
        assertFalse("ShortcutWidgetProvider must not be exported", shortcutReceiver.exported)
    }

    @Test
    fun viewArchiveQuotaEvictsOldestEntriesAndThrowsWhenKeepExceedsLimit() {
        val baseDir = Files.createTempDirectory("wf-view-archive-quota-").toFile()
        try {
            val oldest = File(baseDir, "req-oldest").apply { mkdirs() }
            File(oldest, "a.zip").writeBytes(ByteArray(600))
            oldest.setLastModified(1_000L)

            val middle = File(baseDir, "req-middle").apply { mkdirs() }
            File(middle, "b.zip").writeBytes(ByteArray(600))
            middle.setLastModified(2_000L)

            val keep = File(baseDir, "req-keep").apply { mkdirs() }
            File(keep, "c.zip").writeBytes(ByteArray(400))
            keep.setLastModified(3_000L)

            // Total is 1600 bytes; 1000-byte quota should evict oldest (600 bytes) and keep middle + keep.
            MainActivity.pruneViewArchiveDir(baseDir, maxBytes = 1_000L, keep = keep)
            assertFalse("Oldest entry should be evicted first", oldest.exists())
            assertTrue("Newer entry within quota should remain", middle.exists())
            assertTrue("Active keep entry should remain", keep.exists())

            // When keep alone exceeds quota, pruning throws IOException.
            var threw = false
            try {
                MainActivity.pruneViewArchiveDir(baseDir, maxBytes = 200L, keep = keep)
            } catch (_: java.io.IOException) {
                threw = true
            }
            assertTrue("Expected IOException when keep directory alone exceeds quota", threw)
            assertFalse("Middle entry should be evicted before failing", middle.exists())
            assertTrue("Active keep entry is not deleted by prune", keep.exists())
        } finally {
            baseDir.deleteRecursively()
        }
    }
}
