// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.content.ActivityNotFoundException
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.UserManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.R
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.LocalUriResolver
import com.droid.wayfinder.data.SystemDocumentsBridge
import com.droid.wayfinder.ui.UiEvent
import com.droid.wayfinder.ui.buildOpenWithSystemIntent
import com.droid.wayfinder.ui.isApkInstallRestrictedByPolicy
import com.droid.wayfinder.ui.openWithSystem
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.FileNotFoundException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ApkInstallSupportTest {
    private val harnesses = mutableListOf<VmHarness>()
    private val cleanupFiles = mutableListOf<File>()

    private fun harness() = VmHarness().also { harnesses += it }

    @Before
    fun resetState() {
        ShadowToast.reset()
        runCatching {
            val field = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
            (field.get(null) as? MutableMap<*, *>)?.clear()
        }
    }

    @After
    fun tearDown() {
        harnesses.forEach { it.close() }
        cleanupFiles.forEach { FileInfo.deleteTree(it) }
    }

    @Test
    fun localApkBypassesPersistedExternalSafTree_andBuildsReadOnlyPackageInstallerIntent() {
        val h = harness()
        val downloadDir = File(Environment.getExternalStorageDirectory(), "Download").apply { mkdirs() }
        val apk = File(downloadDir, "Sample_Notes_1.0.apk").apply { writeText("PK\u0003\u0004demo") }
        cleanupFiles += apk

        // Simulate a persisted ExternalStorageProvider SAF tree grant covering Download/.
        val extTreeUri = DocumentsContract.buildTreeDocumentUri(
            SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY,
            "primary:Download",
        )
        h.app.grantUriPermission(
            h.app.packageName,
            extTreeUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
        )
        h.app.contentResolver.takePersistableUriPermission(
            extTreeUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )

        h.navigate(downloadDir.path)
        h.events.clear()
        val entry = h.s.active.entries.single { it.name == apk.name }
        h.vm.open(entry)
        h.until(what = "local APK OpenFile") { h.events.any { it is UiEvent.OpenFile } }

        val openEvent = h.events.filterIsInstance<UiEvent.OpenFile>().single()
        assertEquals(apk.path, openEvent.path)
        assertFalse(openEvent.chooser)
        assertNull("Local APKs must bypass external SAF tree URIs and use WayfinderFileProvider", openEvent.uri)

        val intent = buildOpenWithSystemIntent(h.app, openEvent.path, openEvent.uri)
        assertNotNull(intent)
        intent!!
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(MainActivity.APK_MIME, intent.type)
        assertEquals("${h.app.packageName}.fileprovider", intent.data?.authority)
        assertTrue("Expected READ URI grant", (intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        assertEquals("APK install intent must never grant WRITE", 0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertEquals(intent.data, intent.clipData?.getItemAt(0)?.uri)
    }

    @Test
    fun safAndZipApksStageToReadOnlyLocalCacheBeforePackageInstallerHandoff() {
        val h = harness()

        // 1. Opaque SAF document named Sample.apk (even with read grant) stages to local cacheDir.
        val authority = "com.droid.wayfinder.test.apk.saf.${System.nanoTime()}"
        val backingDir = File(h.app.cacheDir, "test-saf-apk-${System.nanoTime()}").apply { mkdirs() }
        cleanupFiles += backingDir
        val apkBacking = File(backingDir, "cloud.apk").apply { writeText("PK\u0003\u0004saf-apk") }

        val providerInfo = ProviderInfo().apply {
            this.authority = authority
            exported = true
            grantUriPermissions = true
        }
        val controller = Robolectric.buildContentProvider(TestApkDocumentsProvider::class.java).create(providerInfo)
        controller.get().configure(
            rootId = "root-1",
            rootName = "CloudDrive",
            files = listOf(TestApkDocumentsProvider.Doc("opaque-doc-42", "Release_App.apk", MainActivity.APK_MIME, apkBacking)),
        )

        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, "root-1")
        h.app.grantUriPermission(
            h.app.packageName,
            treeUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
        )
        h.app.contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)

        h.vm.mountSaf(treeUri)
        h.settle()
        val mountPath = h.s.mounts.single { it.saf }.path
        h.navigate(mountPath)
        h.events.clear()
        h.vm.open(h.s.active.entries.single { it.name == "Release_App.apk" })
        h.until(what = "staged SAF APK OpenFile") { h.events.any { it is UiEvent.OpenFile } }

        val stagedSaf = h.events.filterIsInstance<UiEvent.OpenFile>().single()
        assertTrue(
            "SAF APK must be staged into cacheDir before PackageInstaller handoff: ${stagedSaf.path}",
            stagedSaf.path.startsWith(File(h.app.cacheDir, "remote-open").path),
        )
        assertNull(stagedSaf.uri)
        val safIntent = buildOpenWithSystemIntent(h.app, stagedSaf.path, stagedSaf.uri)!!
        assertEquals(MainActivity.APK_MIME, safIntent.type)
        assertEquals("${h.app.packageName}.fileprovider", safIntent.data?.authority)
        assertEquals(0, safIntent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try {
            h.app.contentResolver.openOutputStream(safIntent.data!!, "w")
            fail("Staged SAF APK FileProvider URI must reject write mode")
        } catch (_: SecurityException) {
            // Expected: staged cache files are strictly read-only.
        }

        // 2. APK inside a ZIP archive extracts into read-only zip-open cache.
        val zipFile = h.file("Download/bundle.zip", "")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("nested.apk"))
            zos.write("PK\u0003\u0004zip-apk".toByteArray())
            zos.closeEntry()
        }
        h.navigate(FsPath.zipRoot(zipFile.path))
        h.events.clear()
        h.vm.open(h.s.active.entries.single { it.name == "nested.apk" })
        h.until(what = "staged ZIP APK OpenFile") { h.events.any { it is UiEvent.OpenFile } }

        val stagedZip = h.events.filterIsInstance<UiEvent.OpenFile>().single()
        assertTrue(stagedZip.path.startsWith(File(h.app.cacheDir, "zip-open").path))
        val zipIntent = buildOpenWithSystemIntent(h.app, stagedZip.path, stagedZip.uri)!!
        assertEquals(MainActivity.APK_MIME, zipIntent.type)
        assertEquals(0, zipIntent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    @Test
    fun trashedApkBlocksDirectInstallAndOpenWithChooser() {
        val h = harness()
        val dir = File(h.root, "Download/trashed_pkg").apply { mkdirs() }
        val apk = File(dir, "old_build.apk").apply { writeText("PK\u0003\u0004old") }
        h.navigate(h.pathOf("Download"))
        h.vm.click(dir.path, ctrl = false, shift = false)
        h.vm.requestDelete(permanent = false)
        h.settle()

        // Navigate into the trashed folder so entry.path is directly inside Trash.
        h.navigate(FsPath.TRASH_ROOT)
        val trashedFolder = h.s.active.entries.single { it.name == "trashed_pkg" }
        h.navigate(trashedFolder.path)
        val trashedApk = h.s.active.entries.single { it.name == "old_build.apk" }

        h.events.clear()
        h.vm.open(trashedApk)
        h.settle()
        assertTrue("Direct install from Trash must be blocked", h.events.filterIsInstance<UiEvent.OpenFile>().isEmpty())
        assertTrue(
            "Expected restore-from-trash toast",
            h.events.filterIsInstance<UiEvent.Toast>().any {
                it.message == h.app.getString(R.string.apk_install_restore_from_trash)
            },
        )

        // "Open with..." must also refuse to expose trashed items via WayfinderFileProvider.
        h.events.clear()
        h.vm.click(trashedApk.path, ctrl = false, shift = false)
        h.vm.openWith()
        h.settle()
        assertTrue("Open with... from Trash must not emit OpenFile", h.events.filterIsInstance<UiEvent.OpenFile>().isEmpty())
        assertTrue(
            "Expected cannot-be-opened toast for trashed file",
            h.events.filterIsInstance<UiEvent.Toast>().any {
                it.message == h.app.getString(R.string.toast_file_cannot_be_opened)
            },
        )
    }

    @Test
    fun openWithSystemLaunchesPackageInstallerDirectlyWhenUnrestricted() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val downloadDir = File(Environment.getExternalStorageDirectory(), "Download").apply { mkdirs() }
        val apk = File(downloadDir, "Installable.apk").apply { writeText("PK\u0003\u0004ok") }
        cleanupFiles += apk

        val started = mutableListOf<Intent>()
        val ctx = object : ContextWrapper(base) {
            override fun startActivity(intent: Intent) {
                started += intent
            }
        }

        assertFalse(isApkInstallRestrictedByPolicy(ctx))
        openWithSystem(ctx, apk.path, chooser = false)

        assertEquals(1, started.size)
        val launched = started.single()
        assertEquals(Intent.ACTION_VIEW, launched.action)
        assertEquals(MainActivity.APK_MIME, launched.type)
        assertEquals("${base.packageName}.fileprovider", launched.data?.authority)
        assertTrue((launched.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        assertEquals(0, launched.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    @Test
    fun openWithSystemRespectsManagedUnknownSourcesRestrictions_whileAllowingOpenWithChooser() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val um = base.getSystemService(UserManager::class.java)!!
        val downloadDir = File(Environment.getExternalStorageDirectory(), "Download").apply { mkdirs() }
        val apk = File(downloadDir, "Managed.apk").apply { writeText("PK\u0003\u0004managed") }
        cleanupFiles += apk

        val started = mutableListOf<Intent>()
        val ctx = object : ContextWrapper(base) {
            override fun startActivity(intent: Intent) {
                started += intent
            }
        }

        for (restriction in listOf(
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY,
        )) {
            started.clear()
            ShadowToast.reset()
            shadowOf(um).setUserRestriction(Process.myUserHandle(), restriction, true)
            try {
                assertTrue("Restriction $restriction must be detected", isApkInstallRestrictedByPolicy(ctx))

                openWithSystem(ctx, apk.path, chooser = false)
                assertTrue("Direct install must not launch activity under $restriction", started.isEmpty())
                assertEquals(base.getString(R.string.apk_install_restricted_by_admin), ShadowToast.getTextOfLatestToast())

                // Explicit "Open with..." chooser still works (e.g., archive viewer / APK analyzer).
                openWithSystem(ctx, apk.path, chooser = true)
                assertEquals(1, started.size)
                assertEquals(Intent.ACTION_CHOOSER, started.single().action)
            } finally {
                shadowOf(um).setUserRestriction(Process.myUserHandle(), restriction, false)
            }
        }
    }

    @Test
    fun openWithSystemHandlesMissingInstallerAndSecurityExceptionGracefullyForApks() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val downloadDir = File(Environment.getExternalStorageDirectory(), "Download").apply { mkdirs() }
        val apk = File(downloadDir, "NoInstaller.apk").apply { writeText("PK\u0003\u0004none") }
        cleanupFiles += apk

        val attempts = mutableListOf<Intent>()
        val noInstallerCtx = object : ContextWrapper(base) {
            override fun startActivity(intent: Intent) {
                attempts += intent
                throw ActivityNotFoundException("No installer")
            }
        }
        openWithSystem(noInstallerCtx, apk.path, chooser = false)
        assertEquals("APK ActivityNotFoundException must not fall back to */* chooser", 1, attempts.size)
        assertEquals(
            base.getString(R.string.apk_install_no_installer, apk.name),
            ShadowToast.getTextOfLatestToast(),
        )

        ShadowToast.reset()
        val secExCtx = object : ContextWrapper(base) {
            override fun startActivity(intent: Intent) {
                throw SecurityException("Denied")
            }
        }
        openWithSystem(secExCtx, apk.path, chooser = false)
        assertEquals(
            base.getString(R.string.apk_install_failed, apk.name),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test
    fun localUriResolverAlwaysMapsApkExtensionsToPackageArchiveMime() {
        assertEquals(MainActivity.APK_MIME, LocalUriResolver.mimeTypeForPath("/storage/emulated/0/Download/app.apk"))
        assertEquals(MainActivity.APK_MIME, LocalUriResolver.mimeTypeForPath("/storage/emulated/0/Download/APP.APK"))
    }

    class TestApkDocumentsProvider : ContentProvider() {
        data class Doc(val id: String, val name: String, val mime: String, val file: File)

        private var rootId: String = "root"
        private var rootName: String = "Root"
        private var docs: List<Doc> = emptyList()

        fun configure(rootId: String, rootName: String, files: List<Doc>) {
            this.rootId = rootId
            this.rootName = rootName
            this.docs = files
        }

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val cols = projection ?: arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
                Document.COLUMN_SIZE,
                Document.COLUMN_LAST_MODIFIED,
                Document.COLUMN_FLAGS,
            )
            val cursor = MatrixCursor(cols)
            if (uri.pathSegments.contains("children")) {
                docs.forEach { d -> addRow(cursor, cols, d.id, d.name, d.mime, d.file.length(), d.file.lastModified(), 0) }
                return cursor
            }
            val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrDefault(rootId)
            if (docId == rootId) {
                addRow(cursor, cols, rootId, rootName, Document.MIME_TYPE_DIR, 0L, 0L, 0)
            } else {
                docs.firstOrNull { it.id == docId }?.let { d ->
                    addRow(cursor, cols, d.id, d.name, d.mime, d.file.length(), d.file.lastModified(), 0)
                }
            }
            return cursor
        }

        private fun addRow(
            cursor: MatrixCursor,
            cols: Array<out String>,
            id: String,
            name: String,
            mime: String,
            size: Long,
            modified: Long,
            flags: Int,
        ) {
            cursor.addRow(
                cols.map { col ->
                    when (col) {
                        Document.COLUMN_DOCUMENT_ID -> id
                        Document.COLUMN_DISPLAY_NAME -> name
                        Document.COLUMN_MIME_TYPE -> mime
                        Document.COLUMN_SIZE -> size
                        Document.COLUMN_LAST_MODIFIED -> modified
                        Document.COLUMN_FLAGS -> flags
                        else -> null
                    }
                }.toTypedArray<Any?>(),
            )
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val docId = DocumentsContract.getDocumentId(uri)
            val doc = docs.firstOrNull { it.id == docId } ?: throw FileNotFoundException(docId)
            return ParcelFileDescriptor.open(doc.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun getType(uri: Uri): String? =
            docs.firstOrNull { it.id == runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() }?.mime

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }
}
