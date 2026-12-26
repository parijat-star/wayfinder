// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.security

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Process
import android.os.UserManager
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import com.droid.wayfinder.data.DiscoveredRoot
import com.droid.wayfinder.data.DocFileSystem
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.GooglebookEcosystem
import com.droid.wayfinder.data.LocalUriResolver
import com.droid.wayfinder.data.PhoneDetector
import com.droid.wayfinder.data.PhoneFileSystem
import com.droid.wayfinder.data.SystemDocumentsBridge
import com.droid.wayfinder.qa.VmHarness
import com.droid.wayfinder.ui.UiEvent
import com.droid.wayfinder.ui.buildSystemDocumentOpenFilePickerIntent
import com.droid.wayfinder.ui.buildSystemDocumentTreePickerIntent
import com.droid.wayfinder.ui.buildSystemPhoneFilesWindowIntent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.IOException
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DocumentsProviderTrustTest {
    private val harnesses = mutableListOf<VmHarness>()

    private fun harness() = VmHarness().also { harnesses += it }

    @After
    fun tearDown() {
        harnesses.forEach { it.close() }
        harnesses.clear()
    }

    @Test
    fun isOwnFileProviderHandlesUserIdPrefixAndCase() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pkg = app.packageName
        assertTrue(LocalUriResolver.isOwnFileProvider(app, Uri.parse("content://$pkg.fileprovider/a/b")))
        assertTrue(LocalUriResolver.isOwnFileProvider(app, Uri.parse("content://0@$pkg.fileprovider/a/b")))
        assertTrue(LocalUriResolver.isOwnFileProvider(app, Uri.parse("content://10@${pkg.uppercase()}.FILEPROVIDER/a")))
        assertFalse(LocalUriResolver.isOwnFileProvider(app, Uri.parse("content://com.other.app.fileprovider/a")))
        assertFalse(LocalUriResolver.isOwnFileProvider(app, Uri.parse("file:///$pkg.fileprovider/a")))
        assertFalse(LocalUriResolver.isOwnFileProvider(app, null))
    }

    @Test
    fun trashAndRestrictedAndroidPathsMatchCaseInsensitively() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertTrue(LocalUriResolver.isTrashPath("/storage/emulated/0/.wayfinder-trash/item"))
        assertTrue(LocalUriResolver.isTrashPath("/storage/emulated/0/.WAYFINDER-TRASH/item"))
        assertTrue(
            LocalUriResolver.isExcludedFromExternalResolution(
                app,
                "/storage/emulated/0/android/data/com.example/files/a.txt",
                "/storage/emulated/0/android/data/com.example/files/a.txt",
            ),
        )
        assertTrue(
            LocalUriResolver.isExcludedFromExternalResolution(
                app,
                "/storage/emulated/0/ANDROID/OBB/com.example/main.obb",
                "/storage/emulated/0/ANDROID/OBB/com.example/main.obb",
            ),
        )
    }

    @Test
    fun symlinkDepthCapFailsClosedInLocalUriResolver() {
        val h = harness()
        val deepPath = buildString {
            append(h.root.path)
            repeat(FsPath.MAX_DEPTH + 10) { append("/d") }
        }
        assertTrue(
            "hasSymlinkAncestor must fail closed when depth exceeds FsPath.MAX_DEPTH",
            LocalUriResolver.hasSymlinkAncestor(deepPath, setOf(h.root.path)),
        )
        val normalFile = h.file("docs/readme.txt", "hello")
        assertFalse(
            "hasSymlinkAncestor must allow shallow real paths",
            LocalUriResolver.hasSymlinkAncestor(normalFile.path, setOf(h.root.path)),
        )
    }

    @Test
    fun documentsBridgeEnforcesTrustedSystemAuthorityRootTrackingAndLocalGuards() {
        val h = harness()
        val app = h.app
        val shadowPm = shadowOf(app.packageManager)
        val systemAuth = "com.android.system.test.documents"
        val updatedSystemAuth = "com.android.updated.test.documents"
        val thirdPartyAuth = "com.example.thirdparty.documents"

        shadowPm.addOrUpdateProvider(
            ProviderInfo().apply {
                authority = systemAuth
                packageName = "com.android.system.test"
                name = "com.android.system.test.DocsProvider"
                applicationInfo = ApplicationInfo().apply {
                    packageName = "com.android.system.test"
                    flags = ApplicationInfo.FLAG_SYSTEM
                }
            },
        )
        shadowPm.addOrUpdateProvider(
            ProviderInfo().apply {
                authority = updatedSystemAuth
                packageName = "com.android.updated.test"
                name = "com.android.updated.test.DocsProvider"
                applicationInfo = ApplicationInfo().apply {
                    packageName = "com.android.updated.test"
                    flags = ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
                }
            },
        )
        shadowPm.addOrUpdateProvider(
            ProviderInfo().apply {
                authority = thirdPartyAuth
                packageName = "com.example.thirdparty"
                name = "com.example.thirdparty.DocsProvider"
                applicationInfo = ApplicationInfo().apply {
                    packageName = "com.example.thirdparty"
                    flags = 0
                }
            },
        )

        assertTrue(SystemDocumentsBridge.isTrustedSystemAuthority(app, systemAuth))
        assertTrue(SystemDocumentsBridge.isTrustedSystemAuthority(app, updatedSystemAuth))
        assertFalse(SystemDocumentsBridge.isTrustedSystemAuthority(app, thirdPartyAuth))
        assertFalse(SystemDocumentsBridge.isTrustedSystemAuthority(app, "0@$systemAuth"))
        assertFalse(SystemDocumentsBridge.isTrustedSystemAuthority(app, "$systemAuth\u0000"))
        assertFalse(SystemDocumentsBridge.isTrustedSystemAuthority(app, "${app.packageName}.fileprovider"))
        assertFalse(SystemDocumentsBridge.isTrustedSystemAuthority(app, "com.unknown.missing"))

        val docFs = DocFileSystem(app)
        for (rejected in listOf(
            "doc://$thirdPartyAuth/doc1",
            "doc://0@$systemAuth/doc1",
            "doc://${app.packageName}.fileprovider/secret",
            "doc://${SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY}/primary:Android/data/com.foo/a.txt",
            "doc://${SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY}/primary:.Wayfinder-Trash/slot/a.txt",
            "doc://$systemAuth",
            "notdoc://$systemAuth/doc1",
        )) {
            try {
                docFs.list(rejected)
                fail("Expected DocFileSystem.list to reject $rejected")
            } catch (_: IOException) {
            }
            try {
                docFs.mkdir("$rejected/child")
                fail("Expected DocFileSystem.mkdir to reject $rejected")
            } catch (_: IOException) {
            }
            try {
                docFs.createFileWithMime("$rejected/file.txt")
                fail("Expected DocFileSystem.createFileWithMime to reject $rejected")
            } catch (_: IOException) {
            }
        }

        assertTrue(SystemDocumentsBridge.listChildren(app, thirdPartyAuth, "doc1").orEmpty().isEmpty())
        assertTrue(SystemDocumentsBridge.listChildren(app, "0@$systemAuth", "doc1").orEmpty().isEmpty())
        assertTrue(
            SystemDocumentsBridge.listChildren(
                app,
                SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY,
                "primary:Android/obb/com.foo",
            ).orEmpty().isEmpty(),
        )

        // toWayfinderPath checks authority trust, raw:/ validation, and volume validation
        assertNull(SystemDocumentsBridge.toWayfinderPath(app, Uri.parse("content://0@$systemAuth/document/doc1"), h.root.path))
        assertNull(SystemDocumentsBridge.toWayfinderPath(app, Uri.parse("content://${app.packageName}.fileprovider/document/a"), h.root.path))
        assertNull(SystemDocumentsBridge.toWayfinderPath(app, Uri.parse("content://$thirdPartyAuth/document/doc1"), h.root.path))
        assertEquals(
            "doc://$systemAuth/doc1",
            SystemDocumentsBridge.toWayfinderPath(app, Uri.parse("content://$systemAuth/document/doc1"), h.root.path),
        )
        assertNull(
            SystemDocumentsBridge.toWayfinderPath(
                app,
                DocumentsContract.buildDocumentUri(SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY, "primary:Android/data/com.foo/a.txt"),
                h.root.path,
            ),
        )
        assertNull(
            SystemDocumentsBridge.toWayfinderPath(
                app,
                DocumentsContract.buildDocumentUri(SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY, "primary:.Wayfinder-Trash/slot/a.txt"),
                h.root.path,
            ),
        )
        assertNull(
            SystemDocumentsBridge.toWayfinderPath(
                app,
                DocumentsContract.buildDocumentUri(SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY, "..:etc/passwd"),
                h.root.path,
            ),
        )
        assertNull(
            SystemDocumentsBridge.toWayfinderPath(
                app,
                DocumentsContract.buildDocumentUri(SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY, "emulated:0/Download"),
                h.root.path,
            ),
        )
        assertNull(
            SystemDocumentsBridge.toWayfinderPath(
                app,
                DocumentsContract.buildDocumentUri("com.android.providers.downloads.documents", "raw:/data/user/0/${app.packageName}/shared_prefs/a.xml"),
                h.root.path,
            ),
        )
        assertNull(
            SystemDocumentsBridge.toWayfinderPath(
                app,
                DocumentsContract.buildDocumentUri("com.android.providers.downloads.documents", "raw:${h.root.path}/../escape.txt"),
                h.root.path,
            ),
        )
        assertNull(
            SystemDocumentsBridge.toWayfinderPath(
                app,
                DocumentsContract.buildDocumentUri("com.android.providers.downloads.documents", "raw:/storage/emulated/0/Android/data/com.foo/a.txt"),
                h.root.path,
            ),
        )
        val okFile = h.file("Download/ok.txt", "ok")
        assertEquals(
            okFile.path,
            SystemDocumentsBridge.toWayfinderPath(
                app,
                DocumentsContract.buildDocumentUri("com.android.providers.downloads.documents", "raw:${okFile.path}"),
                h.root.path,
            ),
        )

        // Registered root with '/' in docId must have parentOf == null and refuse delete/rename
        val slashRootPath = "doc://$systemAuth/account/root"
        SystemDocumentsBridge.registerNode(slashRootPath, "Drive Root", parentPath = null)
        assertNull("Registered root with '/' in docId must have parentOf == null", SystemDocumentsBridge.parentOf(slashRootPath))
        try {
            docFs.delete(slashRootPath)
            fail("Expected DocFileSystem.delete to refuse root deletion")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("DocumentsProvider root"))
        }
        try {
            docFs.rename(slashRootPath, "NewRoot")
            fail("Expected DocFileSystem.rename to refuse root rename")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("DocumentsProvider root"))
        }

        // localPathForRelativeDocId skips symlinks, Trash, and /Android/{data,obb}
        val outsideDir = Files.createTempDirectory("wf_outside").toFile()
        try {
            File(outsideDir, "hit.txt").writeText("secret")
            Files.createSymbolicLink(File(h.root, "secret").toPath(), outsideDir.toPath())
            h.file(".Wayfinder-Trash/tdir/hit.txt", "trash")
            h.file("Android/data/pkg/hit.txt", "restricted")
            val safeHit = h.file("Documents/sub/ok.txt", "ok")

            assertNull(SystemDocumentsBridge.localPathForRelativeDocId("secret/hit.txt", h.root.path))
            assertNull(SystemDocumentsBridge.localPathForRelativeDocId("tdir/hit.txt", h.root.path))
            assertNull(SystemDocumentsBridge.localPathForRelativeDocId("pkg/hit.txt", h.root.path))
            assertEquals(safeHit.path, SystemDocumentsBridge.localPathForRelativeDocId("sub/ok.txt", h.root.path))
        } finally {
            outsideDir.deleteRecursively()
        }
    }

    @Test
    fun documentsBridgeHandlesNullableDisplayNameAndLogsNoSensitiveIds() {
        val h = harness()
        val app = h.app
        val auth = "com.android.nullable.test.documents"
        val secretRootId = "device_secret_root_98765"
        val secretDocId = "device_secret_doc_12345//PrivateFolder"
        val secretTitle = "AlicePixel (alice@example.com)"

        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?,
            ): Cursor {
                val path = uri.path.orEmpty()
                return when {
                    path.endsWith("/root") -> MatrixCursor(
                        arrayOf(
                            DocumentsContract.Root.COLUMN_ROOT_ID,
                            DocumentsContract.Root.COLUMN_TITLE,
                            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Root.COLUMN_FLAGS,
                            DocumentsContract.Root.COLUMN_SUMMARY,
                        ),
                    ).apply {
                        addRow(arrayOf<Any?>(secretRootId, secretTitle, secretDocId, 0, "alice@example.com"))
                    }
                    path.endsWith("/children") -> MatrixCursor(
                        arrayOf(
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE,
                            DocumentsContract.Document.COLUMN_SIZE,
                            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                        ),
                    ).apply {
                        addRow(arrayOf<Any?>("child_null_name", null, "text/plain", 12L, 1000L))
                        addRow(arrayOf<Any?>("child_ok", "notes.txt", "text/plain", 42L, 2000L))
                    }
                    else -> MatrixCursor(
                        arrayOf(
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE,
                            DocumentsContract.Document.COLUMN_SIZE,
                            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                        ),
                    ).apply {
                        addRow(arrayOf<Any?>("child_null_name", null, null, null, null))
                    }
                }
            }
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        }

        val pi = ProviderInfo().apply {
            authority = auth
            packageName = "com.android.nullable.test"
            name = "com.android.nullable.test.Provider"
            applicationInfo = ApplicationInfo().apply {
                packageName = "com.android.nullable.test"
                flags = ApplicationInfo.FLAG_SYSTEM
            }
        }
        provider.attachInfo(app, pi)
        ShadowContentResolver.registerProviderInternal(auth, provider)
        val shadowPm = shadowOf(app.packageManager)
        shadowPm.addOrUpdateProvider(pi)
        shadowPm.addResolveInfoForIntent(
            Intent("android.content.action.DOCUMENTS_PROVIDER"),
            ResolveInfo().apply { providerInfo = pi },
        )

        ShadowLog.clear()
        val roots = SystemDocumentsBridge.discoverRoots(app)
        assertTrue(roots.any { it.authority == auth && it.documentId == secretDocId })

        val children = SystemDocumentsBridge.listChildren(app, auth, secretDocId)
        assertNotNull(children)
        assertEquals(listOf("notes.txt"), children!!.map { it.name })

        val statNull = DocFileSystem(app).stat("doc://$auth/child_null_name")
        assertNotNull(statNull)
        assertEquals("Item", statNull!!.name)

        // Verify runtime logs never emit rootId, docId, title, or authority
        val logs = ShadowLog.getLogs()
        for (item in logs) {
            val combined = "${item.tag} ${item.msg}"
            assertFalse("Log must not contain rootId: $combined", combined.contains(secretRootId))
            assertFalse("Log must not contain docId: $combined", combined.contains(secretDocId))
            assertFalse("Log must not contain title/email: $combined", combined.contains("alice@example.com"))
        }

        // Static check: SystemDocumentsBridge.kt must not contain Log.d calls
        val candidates = listOf(
            File("src/main/kotlin/com/droid/wayfinder/data/SystemDocumentsBridge.kt"),
            File("app/src/main/kotlin/com/droid/wayfinder/data/SystemDocumentsBridge.kt"),
        )
        val sourceFile = candidates.firstOrNull { it.isFile }
        assertNotNull("Expected SystemDocumentsBridge.kt source file", sourceFile)
        val src = sourceFile!!.readText()
        assertFalse("SystemDocumentsBridge.kt must not call Log.d", src.contains("Log.d("))
    }

    @Test
    fun documentPickerBuildersRejectNonSystemDocumentsUiPackages() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowPm = shadowOf(app.packageManager)
        val spoofed = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.example.documentsui"
                name = "com.example.documentsui.Picker"
                applicationInfo = ApplicationInfo().apply {
                    packageName = "com.example.documentsui"
                    flags = 0
                }
            }
        }
        val unsignedGoogle = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.google.android.documentsui"
                name = "com.android.documentsui.picker.PickActivity"
                applicationInfo = ApplicationInfo().apply {
                    packageName = "com.google.android.documentsui"
                    flags = 0
                }
            }
        }
        val systemDocUi = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.google.android.documentsui"
                name = "com.android.documentsui.picker.PickActivity"
                applicationInfo = ApplicationInfo().apply {
                    packageName = "com.google.android.documentsui"
                    flags = ApplicationInfo.FLAG_SYSTEM
                }
            }
        }

        val openIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        shadowPm.addResolveInfoForIntent(openIntent, spoofed)
        shadowPm.addResolveInfoForIntent(openIntent, unsignedGoogle)
        assertNull(buildSystemDocumentOpenFilePickerIntent(app, null).component)

        val treeIntent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        shadowPm.addResolveInfoForIntent(treeIntent, spoofed)
        shadowPm.addResolveInfoForIntent(treeIntent, unsignedGoogle)
        assertNull(buildSystemDocumentTreePickerIntent(app, null))

        val rootsUri = DocumentsContract.buildRootsUri(PhoneDetector.QUICK_ACCESS_AUTHORITY)
        val browseIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(rootsUri, DocumentsContract.Root.MIME_TYPE_ITEM)
        }
        shadowPm.addResolveInfoForIntent(browseIntent, spoofed)
        assertNull(buildSystemPhoneFilesWindowIntent(app))

        shadowPm.addResolveInfoForIntent(openIntent, systemDocUi)
        shadowPm.addResolveInfoForIntent(treeIntent, systemDocUi)
        shadowPm.addResolveInfoForIntent(browseIntent, systemDocUi)
        assertEquals("com.google.android.documentsui", buildSystemDocumentOpenFilePickerIntent(app, null).component?.packageName)
        assertEquals("com.google.android.documentsui", buildSystemDocumentTreePickerIntent(app, null)?.component?.packageName)
        assertEquals("com.google.android.documentsui", buildSystemPhoneFilesWindowIntent(app)?.component?.packageName)
    }

    @Test
    fun phoneAndLinuxProviderLookupsEnforceExactAuthoritiesAndUserRestrictions() {
        val h = harness()
        val app = h.app
        assertFalse(PhoneDetector.isPhoneAuthority("com.evil.quickaccess.docs"))
        assertFalse(PhoneDetector.isPhoneAuthority("com.evil.mtp.documents"))
        assertTrue(PhoneDetector.isPhoneAuthority(PhoneDetector.MTP_AUTHORITY))
        assertTrue(PhoneDetector.isPhoneAuthority(PhoneDetector.QUICK_ACCESS_AUTHORITY))

        val knownLinuxAuth = GooglebookEcosystem.LINUX_AUTHORITIES.first()
        assertFalse(GooglebookEcosystem.isLinuxAuthority("com.evil.crostini.documents"))
        assertFalse(GooglebookEcosystem.isLinuxAuthority("com.evil.linuxfiles"))
        assertTrue(GooglebookEcosystem.isLinuxAuthority(knownLinuxAuth))

        // Enterprise USB file transfer restriction blocks MTP mount requests
        val um = app.getSystemService(UserManager::class.java)
        val shadowUm = shadowOf(um)
        val userHandle = Process.myUserHandle()
        val events = mutableListOf<UiEvent>()
        val job = CoroutineScope(Dispatchers.Unconfined).launch {
            h.vm.events.collect { events += it }
        }
        try {
            shadowUm.setUserRestriction(userHandle, UserManager.DISALLOW_USB_FILE_TRANSFER, true)
            shadowUm.setUserRestriction(userHandle, UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA, true)
            assertNull(PhoneFileSystem(app).resolveRealDirectory())
            h.vm.requestMountPhoneStorage()
            h.settle()
            assertTrue(
                "requestMountPhoneStorage must not launch MTP tree picker when DISALLOW_USB_FILE_TRANSFER is active",
                events.none { it is UiEvent.PickDocumentTree },
            )
        } finally {
            shadowUm.setUserRestriction(userHandle, UserManager.DISALLOW_USB_FILE_TRANSFER, false)
            shadowUm.setUserRestriction(userHandle, UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA, false)
            job.cancel()
        }

        // discoverLinuxRoot ignores third-party providers spoofing a known authority
        val spoofedLinuxAuth = knownLinuxAuth
        shadowOf(app.packageManager).addOrUpdateProvider(
            ProviderInfo().apply {
                authority = spoofedLinuxAuth
                packageName = "com.evil.terminal"
                name = "com.evil.terminal.Docs"
                applicationInfo = ApplicationInfo().apply {
                    packageName = "com.evil.terminal"
                    flags = 0
                }
            },
        )
        assertNull(GooglebookEcosystem.findInstalledLinuxProviderAuthority(app))
        assertNull(
            GooglebookEcosystem.discoverLinuxRoot(
                context = app,
                primaryStorage = h.root.path,
                discoveredRoots = listOf(DiscoveredRoot(spoofedLinuxAuth, "root", "Linux files", "root", 0, null)),
                candidateDirs = emptyList(),
            ),
        )
    }

    @Test
    fun phoneFileSystemRejectsSymlinkTraversal() {
        val h = harness()
        val phoneRoot = File(h.root, "phone_root").apply { mkdirs() }
        val outside = Files.createTempDirectory("wf_phone_outside").toFile()
        try {
            File(outside, "secret.txt").writeText("secret")
            val docsDir = File(phoneRoot, "Documents").apply { mkdirs() }
            Files.createSymbolicLink(File(docsDir, "escape").toPath(), outside.toPath())

            val phoneFs = PhoneFileSystem(h.app, rootOverride = phoneRoot)
            assertNull(phoneFs.stat("phone://Documents/escape/secret.txt"))
            try {
                phoneFs.openInput("phone://Documents/escape/secret.txt")
                fail("Expected PhoneFileSystem.openInput to reject symlink traversal")
            } catch (_: IOException) {
            }
            try {
                phoneFs.openOutput("phone://Documents/escape/pwn.txt")
                fail("Expected PhoneFileSystem.openOutput to reject symlink traversal")
            } catch (_: IOException) {
            }
        } finally {
            outside.deleteRecursively()
        }
    }
}
