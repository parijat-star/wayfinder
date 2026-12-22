// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import com.droid.wayfinder.data.GoogleDriveManager
import com.droid.wayfinder.data.SafMount
import com.droid.wayfinder.data.SystemDocumentsBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GoogleDriveDiscoveryTest {

    @Test
    fun discoverAccounts_returnsEmptyWithoutContextOrMounts_noHardcodedDeveloperAccounts() {
        val accounts = GoogleDriveManager.discoverAccounts(context = null, mounts = emptyList())
        assertTrue("Expected no hardcoded developer Gmail accounts", accounts.isEmpty())
    }

    @Test
    fun discoverAccounts_discoversAndBindsSafDriveMounts() {
        val mounts = listOf(
            SafMount(
                id = "drv1",
                label = "Drive (alice@example.com) · My Drive",
                uri = "content://com.google.android.apps.docs.storage/tree/acc%3D1%3Bdoc%3Dencoded",
            ),
            SafMount(
                id = "other1",
                label = "Downloads",
                uri = "content://com.android.externalstorage.documents/tree/primary%3ADownload",
            ),
        )
        val accounts = GoogleDriveManager.discoverAccounts(context = null, mounts = mounts)
        assertEquals(1, accounts.size)
        val acc = accounts.single()
        assertEquals("alice@example.com", acc.email)
        assertEquals("Drive", acc.title)
        assertEquals("saf://drv1", acc.mountPath)
        assertTrue(acc.isMounted)
    }

    @Test
    fun buildInitialDriveRootUri_returnsValidTwoSegmentRootUriNeverOneSegmentRootsUri() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val shadowPm = org.robolectric.Shadows.shadowOf(context.packageManager)
        val docsPkg = "com.google.android.apps.docs"
        val docsCls = "com.google.android.apps.docs.storagebackend.StorageBackendContentProvider"
        shadowPm.addOrUpdateProvider(
            android.content.pm.ProviderInfo().apply {
                packageName = docsPkg
                name = docsCls
                authority = GoogleDriveManager.DOCS_AUTHORITY
                exported = true
                grantUriPermissions = true
                applicationInfo = android.content.pm.ApplicationInfo().apply {
                    packageName = docsPkg
                    flags = android.content.pm.ApplicationInfo.FLAG_SYSTEM
                }
            },
        )
        shadowPm.addIntentFilterForProvider(
            android.content.ComponentName(docsPkg, docsCls),
            android.content.IntentFilter(DocumentsContract.PROVIDER_INTERFACE),
        )

        // Demonstrate why 1-segment buildRootsUri failed (isRootUri == false -> fallback to last folder),
        // whereas buildInitialDriveRootUri produces a valid 2-segment /root/1 URI (isRootUri == true).
        val brokenRootsUri = DocumentsContract.buildRootsUri(GoogleDriveManager.DOCS_AUTHORITY)
        org.junit.Assert.assertFalse(DocumentsContract.isRootUri(context, brokenRootsUri))

        val uri = GoogleDriveManager.buildInitialDriveRootUri(
            context = context,
            accountEmail = "alain@example.com",
            mounts = emptyList(),
        )
        assertEquals(GoogleDriveManager.DOCS_AUTHORITY, uri.authority)
        assertEquals(listOf("root", "1"), uri.pathSegments)
        assertTrue(
            "DocumentsUI PickActivity requires DocumentsContract.isRootUri == true (/root/<rootId>)",
            DocumentsContract.isRootUri(context, uri),
        )

        // When a first account already mounted acc=1;, a second account picks root/2 instead of colliding
        val existingMounts = listOf(
            SafMount(
                id = "drv1",
                label = "Drive (first@example.com) · Projects",
                uri = "content://com.google.android.apps.docs.storage/tree/acc%3D1%3B1FolderA",
            ),
        )
        val secondUri = GoogleDriveManager.buildInitialDriveRootUri(
            context = null,
            accountEmail = "second@example.com",
            mounts = existingMounts,
        )
        assertEquals(listOf("root", "2"), secondUri.pathSegments)

        // Re-mounting another folder for the same account reuses its discovered acc=<id>; root
        val sameSecondMounts = existingMounts + SafMount(
            id = "drv2",
            label = "Drive (second@example.com) · Photos",
            uri = "content://com.google.android.apps.docs.storage/tree/acc%3D2%3B1FolderB",
        )
        val remountSecondUri = GoogleDriveManager.buildInitialDriveRootUri(
            context = null,
            accountEmail = "second@example.com",
            mounts = sameSecondMounts,
        )
        assertEquals(listOf("root", "2"), remountSecondUri.pathSegments)
    }

    @Test
    fun discoverAccounts_supportsMultipleMountedDriveFoldersPerAccountWithFolderTitles() {
        val mounts = listOf(
            SafMount(
                id = "drv_proj",
                label = "Drive (alice@example.com) · Projects",
                uri = "content://com.google.android.apps.docs.storage/tree/acc%3D1%3B1Proj",
            ),
            SafMount(
                id = "drv_photos",
                label = "Drive (alice@example.com) · Photos",
                uri = "content://com.google.android.apps.docs.storage/tree/acc%3D1%3B1Photos",
            ),
        )
        val accounts = GoogleDriveManager.discoverAccounts(context = null, mounts = mounts)
        assertEquals(2, accounts.size)
        assertEquals(listOf("Drive · Projects", "Drive · Photos"), accounts.map { it.title })
        assertEquals(listOf("saf://drv_proj", "saf://drv_photos"), accounts.map { it.mountPath })
        assertTrue(accounts.all { it.email == "alice@example.com" && it.isMounted })
    }

    class FakeDriveRootDocumentsProvider : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            return MatrixCursor(
                arrayOf(
                    DocumentsContract.Root.COLUMN_ROOT_ID,
                    DocumentsContract.Root.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Root.COLUMN_TITLE,
                    DocumentsContract.Root.COLUMN_SUMMARY,
                    DocumentsContract.Root.COLUMN_FLAGS,
                ),
            ).apply {
                if (uri.path == "/root") {
                    addRow(arrayOf<Any?>("1", "acc=1;0", "Drive", "alice@example.com", 0))
                }
            }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    @Test
    fun discoverAccounts_surfacesTopLevelDocRootAlongsideSubfolderSafMountWhenManageDocumentsGranted() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val shadowPm = org.robolectric.Shadows.shadowOf(context.packageManager)
        val docsPkg = "com.google.android.apps.docs"
        val docsCls = FakeDriveRootDocumentsProvider::class.java.name
        Robolectric.setupContentProvider(FakeDriveRootDocumentsProvider::class.java, GoogleDriveManager.DOCS_AUTHORITY)
        shadowPm.addOrUpdateProvider(
            android.content.pm.ProviderInfo().apply {
                packageName = docsPkg
                name = docsCls
                authority = GoogleDriveManager.DOCS_AUTHORITY
                exported = true
                grantUriPermissions = true
                applicationInfo = android.content.pm.ApplicationInfo().apply {
                    packageName = docsPkg
                    flags = android.content.pm.ApplicationInfo.FLAG_SYSTEM
                }
            },
        )
        shadowPm.addIntentFilterForProvider(
            android.content.ComponentName(docsPkg, docsCls),
            android.content.IntentFilter(DocumentsContract.PROVIDER_INTERFACE),
        )

        val mounts = listOf(
            SafMount(
                id = "drv_movies",
                label = "Drive (alice@example.com) · Movies",
                uri = "content://com.google.android.apps.docs.storage/tree/acc%3D1%3B1Movies",
            ),
        )
        val accounts = GoogleDriveManager.discoverAccounts(context = context, mounts = mounts)
        assertEquals(listOf("Drive", "Drive · Movies"), accounts.map { it.title })
        assertEquals(
            listOf("doc://com.google.android.apps.docs.storage/acc=1;0", "saf://drv_movies"),
            accounts.map { it.mountPath },
        )
    }

    @Test
    fun extractEmail_extractsValidAddressAndRejectsNonEmailStrings() {
        assertEquals("user.name+tag@gmail.com", GoogleDriveManager.extractEmail("Drive (user.name+tag@gmail.com) · My Drive"))
        assertEquals("corp@domain.co.uk", GoogleDriveManager.extractEmail("Account: corp@domain.co.uk"))
        assertNull(GoogleDriveManager.extractEmail("Internal storage"))
        assertNull(GoogleDriveManager.extractEmail(null))
    }

    class FakeLoadingDocumentsProvider : ContentProvider() {
        val attempts = AtomicInteger(0)
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val call = attempts.incrementAndGet()
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            )
            return MatrixCursor(cols).apply {
                if (call < 2) {
                    extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
                } else {
                    extras = Bundle.EMPTY
                    addRow(arrayOf("doc-1", "Quarterly Report.pdf"))
                }
            }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    @Test
    fun queryWithLoadingWait_retriesWhenCursorReportsExtraLoading() {
        val authority = "com.example.fake.docs"
        val provider = Robolectric.setupContentProvider(FakeLoadingDocumentsProvider::class.java, authority)
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val uri = Uri.parse("content://$authority/children")

        val rows = SystemDocumentsBridge.queryWithLoadingWait(
            cr = context.contentResolver,
            uri = uri,
            projection = null,
            maxAttempts = 3,
            waitMs = 50L,
        ) { cursor ->
            val names = mutableListOf<String>()
            while (cursor.moveToNext()) {
                names += cursor.getString(1)
            }
            names
        }

        assertEquals(2, provider.attempts.get())
        assertEquals(listOf("Quarterly Report.pdf"), rows)
    }

    class FakeDriveFolderDocumentsProvider : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val path = uri.path.orEmpty()
            if (path.endsWith("/children")) {
                return MatrixCursor(
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_SIZE,
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                    ),
                )
            }
            val cols = projection ?: arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            val valuesByCol = mapOf<String, Any?>(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID to "acc=1;1Temp",
                DocumentsContract.Document.COLUMN_DISPLAY_NAME to "Temporary",
                DocumentsContract.Document.COLUMN_MIME_TYPE to DocumentsContract.Document.MIME_TYPE_DIR,
            )
            return MatrixCursor(cols).apply {
                addRow(cols.map { valuesByCol[it] }.toTypedArray())
            }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    @Test
    fun mountSaf_withDriveSubfolderAndImmediateRefreshAll_createsSingleSidebarAndNetworkEntry() {
        Robolectric.setupContentProvider(FakeDriveFolderDocumentsProvider::class.java, GoogleDriveManager.DOCS_AUTHORITY)
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        com.droid.wayfinder.data.Settings(app).safMounts = emptyList()

        val harness = com.droid.wayfinder.qa.VmHarness()
        try {
            // Simulate AOSP DocumentsUI + UriGrantsManagerService:
            // DocumentsUI returns a 4-segment /tree/<id>/document/<id> URI from ACTION_OPEN_DOCUMENT_TREE,
            // while UriGrantsManagerService canonicalizes persisted tree grants to 2-segment /tree/<id>.
            val canonicalTreeUri = DocumentsContract.buildTreeDocumentUri(GoogleDriveManager.DOCS_AUTHORITY, "acc=1;1Temp")
            val pickerReturnedUri = DocumentsContract.buildDocumentUriUsingTree(canonicalTreeUri, "acc=1;1Temp")
            val rwFlags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            app.contentResolver.takePersistableUriPermission(canonicalTreeUri, rwFlags)

            harness.vm.confirmSafMountTip(dontShowAgain = false, accountEmail = "alice@example.com")
            harness.vm.mountSaf(pickerReturnedUri)
            // MainActivity's ON_RESUME immediately invokes refreshAll() before mountSaf's IO coroutine finishes.
            harness.vm.refreshAll()
            harness.settle()

            assertEquals(
                "Expected exactly 1 persisted SafMount, got: ${com.droid.wayfinder.data.Settings(app).safMounts}",
                1,
                com.droid.wayfinder.data.Settings(app).safMounts.size,
            )
            assertEquals(
                "Expected a single Google Drive sidebar entry, got: ${harness.s.driveAccounts}",
                1,
                harness.s.driveAccounts.size,
            )
            val driveEntry = harness.s.driveAccounts.single()
            assertEquals("alice@example.com", driveEntry.email)
            assertEquals("Drive · Temporary", driveEntry.title)
            assertTrue(driveEntry.isMounted)

            assertEquals(
                "Expected a single active mount, got: ${harness.s.mounts}",
                1,
                harness.s.mounts.size,
            )
            assertEquals("Drive (alice@example.com) · Temporary", harness.s.mounts.single().label)

            val networkDriveEntries = harness.s.network.filter { it.name.contains("Temporary") || it.name.contains("Drive") }
            assertEquals(
                "Expected a single Drive entry in Network location, got: $networkDriveEntries",
                listOf("Drive (alice@example.com) · Temporary"),
                networkDriveEntries.map { it.name },
            )

            // Ejecting must cleanly release both URI forms so refreshMounts() does not re-mount it.
            harness.vm.eject(harness.s.mounts.single())
            harness.settle()
            assertTrue("Expected SafMounts to be empty after eject", harness.s.mounts.isEmpty())
            assertTrue("Expected persisted SafMounts setting to be empty after eject", com.droid.wayfinder.data.Settings(app).safMounts.isEmpty())
        } finally {
            harness.close()
            com.droid.wayfinder.data.Settings(app).safMounts = emptyList()
        }
    }

    @Test
    fun discoverAccountsAndSettings_deduplicateExistingDuplicateDriveSafMounts() {
        val canonical = "content://com.google.android.apps.docs.storage/tree/acc%3D1%3B1Temp"
        val pickerForm = "content://10@com.google.android.apps.docs.storage/tree/acc%3D1%3B1Temp/document/acc%3D1%3B1Temp"
        val duplicateMounts = listOf(
            SafMount("id_generic", "Google Drive · Temporary", canonical),
            SafMount("id_drive", "Drive (alice@example.com) · Temporary", pickerForm),
        )

        val accounts = GoogleDriveManager.discoverAccounts(context = null, mounts = duplicateMounts)
        assertEquals("Expected duplicate SafMounts for same Drive folder to collapse to 1 row", 1, accounts.size)
        assertEquals("alice@example.com", accounts.single().email)
        assertEquals("Drive · Temporary", accounts.single().title)
        assertEquals("saf://id_drive", accounts.single().mountPath)

        val reparsed = SafMount.parse(SafMount.serialize(duplicateMounts))
        assertEquals(1, reparsed.size)
        assertEquals("id_drive", reparsed.single().id)
        assertEquals("Drive (alice@example.com) · Temporary", reparsed.single().label)
        assertEquals(canonical, reparsed.single().uri)
    }

    @Test
    fun canonicalTreeUri_and_extractEmail_handleMultiUserPrefixesEncodingsAndMalformedInputs() {
        val expected = DocumentsContract.buildTreeDocumentUri(GoogleDriveManager.DOCS_AUTHORITY, "acc=1;1Temp").toString()
        val variants = listOf(
            "content://com.google.android.apps.docs.storage/tree/acc%3D1%3B1Temp",
            "content://com.google.android.apps.docs.storage/tree/acc%3D1%3B1Temp/document/acc%3D1%3B1Temp",
            "content://10@com.google.android.apps.docs.storage/tree/acc%3D1%3B1Temp/document/acc%3D1%3B1Temp",
            "content://com.google.android.apps.docs.storage/tree/acc%3d1%3b1Temp",
            "content://com.google.android.apps.docs.storage/tree/acc=1;1Temp",
        )
        for (variant in variants) {
            assertEquals("Failed for variant $variant", expected, SafMount.canonicalTreeUriString(variant))
        }

        // Malformed / untrusted URI inputs must never throw
        for (untrusted in listOf("", "smb://nas/share", "content://", "content:///tree/", "content://auth/tree/%ZZ%2", "content://10@auth/raw")) {
            val res = SafMount.canonicalTreeUriString(untrusted)
            org.junit.Assert.assertNotNull(res)
        }

        // Android multi-user authority prefixes (e.g. user 10) must never be misclassified as email addresses
        assertNull(GoogleDriveManager.extractEmail("content://10@com.google.android.apps.docs.storage/tree/acc%3D1%3B1Temp"))
        assertNull(GoogleDriveManager.extractEmail("10@com.google.android.apps.docs.storage"))
        assertEquals("123@gmail.com", GoogleDriveManager.extractEmail("Drive (123@gmail.com) · Work"))
    }

    @Test
    fun legacyDuplicateSafMountsInPreferences_migratePinsAndTabsToSurvivingMount() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val prefs = app.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        val canonical = "content://com.google.android.apps.docs.storage/tree/acc%3D1%3B1Temp"
        val pickerForm = "content://com.google.android.apps.docs.storage/tree/acc%3D1%3B1Temp/document/acc%3D1%3B1Temp"
        prefs.edit()
            .putString(
                "safMounts",
                "dup_generic\tGoogle Drive · Temporary\t$canonical\ndup_drive\tDrive (alice@example.com) · Temporary\t$pickerForm",
            )
            .putString("pins", "saf://dup_generic/Notes")
            .putString("tabs", "saf://dup_generic")
            .commit()

        val harness = com.droid.wayfinder.qa.VmHarness()
        try {
            val settings = com.droid.wayfinder.data.Settings(app)
            assertEquals(1, settings.safMounts.size)
            assertEquals("dup_drive", settings.safMounts.single().id)
            assertEquals(listOf("saf://dup_drive/Notes"), settings.pins)
            assertEquals(listOf("saf://dup_drive"), settings.tabs)
        } finally {
            harness.close()
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun mountSaf_nonDriveTreeAfterDriveTip_doesNotMislabelAsDriveAccount() {
        val extAuthority = "com.android.externalstorage.documents"
        Robolectric.setupContentProvider(FakeDriveFolderDocumentsProvider::class.java, extAuthority)
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        com.droid.wayfinder.data.Settings(app).safMounts = emptyList()

        val harness = com.droid.wayfinder.qa.VmHarness()
        try {
            val sdTreeUri = DocumentsContract.buildTreeDocumentUri(extAuthority, "ABCD-1234:Temporary")
            val rwFlags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            app.contentResolver.takePersistableUriPermission(sdTreeUri, rwFlags)

            harness.vm.confirmSafMountTip(dontShowAgain = false, accountEmail = "alice@example.com")
            harness.vm.mountSaf(sdTreeUri)
            harness.settle()

            val mount = harness.s.mounts.single()
            assertEquals("USB / SD card · Temporary", mount.label)
            assertTrue("Non-Drive mount must not appear under Google Drive accounts", harness.s.driveAccounts.isEmpty())
        } finally {
            harness.close()
            com.droid.wayfinder.data.Settings(app).safMounts = emptyList()
        }
    }

    class MultiAccountDriveDocumentsProvider : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val path = uri.path.orEmpty()
            if (path.endsWith("/children")) {
                return MatrixCursor(
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_SIZE,
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                    ),
                )
            }
            val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrDefault("")
            val folderName = when {
                docId.endsWith("1Temp") -> "Temporary"
                docId.endsWith("1Work") -> "Work"
                docId.endsWith("1Photos") -> "Photos"
                else -> "Other"
            }
            val cols = projection ?: arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            val valuesByCol = mapOf<String, Any?>(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID to docId,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME to folderName,
                DocumentsContract.Document.COLUMN_MIME_TYPE to DocumentsContract.Document.MIME_TYPE_DIR,
            )
            return MatrixCursor(cols).apply {
                addRow(cols.map { valuesByCol[it] }.toTypedArray())
            }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    @Test
    fun mountSaf_whenUserSelectsSecondGoogleAccountInFilesApp_doesNotAttributeToPrimaryAndLinksSecondAccount() {
        Robolectric.setupContentProvider(MultiAccountDriveDocumentsProvider::class.java, GoogleDriveManager.DOCS_AUTHORITY)
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val prefs = app.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val am = android.accounts.AccountManager.get(app)
        org.robolectric.Shadows.shadowOf(am).addAccount(android.accounts.Account("primary@gmail.com", "com.google"))

        val rwFlags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val acc1TempUri = DocumentsContract.buildTreeDocumentUri(GoogleDriveManager.DOCS_AUTHORITY, "acc=1;1Temp")
        val acc2WorkUri = DocumentsContract.buildTreeDocumentUri(GoogleDriveManager.DOCS_AUTHORITY, "acc=2;1Work")
        val acc2PhotosUri = DocumentsContract.buildTreeDocumentUri(GoogleDriveManager.DOCS_AUTHORITY, "acc=2;1Photos")
        app.contentResolver.takePersistableUriPermission(acc1TempUri, rwFlags)

        // Start with primary@gmail.com owning acc=1;1Temp
        com.droid.wayfinder.data.Settings(app).safMounts = listOf(
            SafMount("m_temp", "Drive (primary@gmail.com) · Temporary", acc1TempUri.toString()),
        )

        val harness = com.droid.wayfinder.qa.VmHarness()
        try {
            harness.events.clear()
            // User clicks mount from primary@gmail.com, then switches to their 2nd Google Account in Files app (acc=2;1Work)
            harness.vm.confirmSafMountTip(dontShowAgain = false, accountEmail = "primary@gmail.com")
            app.contentResolver.takePersistableUriPermission(acc2WorkUri, rwFlags)
            harness.vm.mountSaf(DocumentsContract.buildDocumentUriUsingTree(acc2WorkUri, "acc=2;1Work"))
            harness.settle()

            // Must NEVER be attributed to primary@gmail.com
            val primaryEntries = harness.s.driveAccounts.filter { it.email == "primary@gmail.com" }
            assertEquals("primary@gmail.com must only keep its own acc=1 folder", listOf("Drive · Temporary"), primaryEntries.map { it.title })

            val unlinkedEntry = harness.s.driveAccounts.single { !it.isAccountLinked }
            assertEquals("Drive · Work", unlinkedEntry.title)
            assertEquals("2", unlinkedEntry.unlinkedSqlId)
            assertTrue(
                "Expected PickGoogleAccount prompt to link the new Drive account root",
                harness.events.any { it is com.droid.wayfinder.ui.UiEvent.PickGoogleAccount },
            )

            // Simulate user selecting secondary@gmail.com in Android's system account chooser
            org.robolectric.Shadows.shadowOf(am).addAccount(android.accounts.Account("secondary@gmail.com", "com.google"))
            harness.vm.onGoogleAccountPicked("secondary@gmail.com")
            harness.settle()

            assertEquals(
                listOf("primary@gmail.com" to "Drive · Temporary", "secondary@gmail.com" to "Drive · Work"),
                harness.s.driveAccounts.map { it.email to it.title },
            )

            // Mounting another folder from acc=2 now automatically attributes to secondary@gmail.com even if started from primary
            harness.vm.confirmSafMountTip(dontShowAgain = false, accountEmail = "primary@gmail.com")
            app.contentResolver.takePersistableUriPermission(acc2PhotosUri, rwFlags)
            harness.vm.mountSaf(DocumentsContract.buildDocumentUriUsingTree(acc2PhotosUri, "acc=2;1Photos"))
            harness.settle()

            assertEquals(
                listOf(
                    "primary@gmail.com" to "Drive · Temporary",
                    "secondary@gmail.com" to "Drive · Work",
                    "secondary@gmail.com" to "Drive · Photos",
                ),
                harness.s.driveAccounts.map { it.email to it.title },
            )
        } finally {
            harness.close()
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun mountSaf_onFirstMountWhenPickerReturnsDifferentRootId_doesNotMisattributeToPrimaryAccount() {
        Robolectric.setupContentProvider(MultiAccountDriveDocumentsProvider::class.java, GoogleDriveManager.DOCS_AUTHORITY)
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val prefs = app.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val am = android.accounts.AccountManager.get(app)
        org.robolectric.Shadows.shadowOf(am).addAccount(android.accounts.Account("primary@gmail.com", "com.google"))

        val rwFlags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val acc2WorkUri = DocumentsContract.buildTreeDocumentUri(GoogleDriveManager.DOCS_AUTHORITY, "acc=2;1Work")

        val harness = com.droid.wayfinder.qa.VmHarness()
        try {
            harness.events.clear()
            // primary@gmail.com has 0 prior mounts; confirmSafMountTip opens /root/1, but user picks acc=2;1Work in Files app
            harness.vm.confirmSafMountTip(dontShowAgain = false, accountEmail = "primary@gmail.com")
            app.contentResolver.takePersistableUriPermission(acc2WorkUri, rwFlags)
            harness.vm.mountSaf(DocumentsContract.buildDocumentUriUsingTree(acc2WorkUri, "acc=2;1Work"))
            harness.settle()

            val primaryEntry = harness.s.driveAccounts.single { it.email == "primary@gmail.com" }
            org.junit.Assert.assertFalse("primary@gmail.com must remain unmounted when user picked acc=2", primaryEntry.isMounted)

            val unlinkedEntry = harness.s.driveAccounts.single { !it.isAccountLinked }
            assertEquals("Drive · Work", unlinkedEntry.title)
            assertEquals("2", unlinkedEntry.unlinkedSqlId)
        } finally {
            harness.close()
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun discoverAccounts_repairsExistingMisattributedMountsAcrossDifferentDriveAccountIds() {
        val misattributed = listOf(
            SafMount("m1", "Drive (primary@gmail.com) · Temporary", "content://com.google.android.apps.docs.storage/tree/acc%3D1%3B1Temp"),
            SafMount("m2", "Drive (primary@gmail.com) · Secret", "content://com.google.android.apps.docs.storage/tree/acc%3D2%3B1Secret"),
        )
        val accounts = GoogleDriveManager.discoverAccounts(context = null, mounts = misattributed)
        assertEquals(2, accounts.size)
        assertEquals("primary@gmail.com", accounts[0].email)
        assertEquals("Drive · Temporary", accounts[0].title)
        assertEquals("saf://m1", accounts[0].mountPath)

        org.junit.Assert.assertFalse("Second mount with acc=2 must not be attributed to primary@gmail.com", accounts[1].isAccountLinked)
        assertEquals("2", accounts[1].unlinkedSqlId)
        assertEquals("Drive · Secret", accounts[1].title)
        assertEquals("saf://m2", accounts[1].mountPath)
    }

    @Test
    fun discoverAccounts_doesNotSubstringMatchSuffixEmailsAcrossAccounts() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val am = android.accounts.AccountManager.get(app)
        org.robolectric.Shadows.shadowOf(am).addAccount(android.accounts.Account("ben@example.com", "com.google"))
        org.robolectric.Shadows.shadowOf(am).addAccount(android.accounts.Account("ruben@example.com", "com.google"))

        val mounts = listOf(
            SafMount(
                id = "m_ruben",
                label = "Drive (ruben@example.com) · Work",
                uri = "content://com.google.android.apps.docs.storage/tree/acc%3D1%3B1Work",
            ),
        )
        val accounts = GoogleDriveManager.discoverAccounts(context = app, mounts = mounts)
        assertEquals(2, accounts.size)

        val ben = accounts.single { it.email == "ben@example.com" }
        org.junit.Assert.assertFalse("Suffix email ben@example.com must not match ruben@example.com's mount", ben.isMounted)
        assertNull(ben.mountPath)

        val ruben = accounts.single { it.email == "ruben@example.com" }
        assertTrue(ruben.isMounted)
        assertEquals("Drive · Work", ruben.title)
        assertEquals("saf://m_ruben", ruben.mountPath)

        // buildInitialDriveRootUri for ben@example.com must pick root/2 rather than colliding with ruben's acc=1 root.
        val benInitialUri = GoogleDriveManager.buildInitialDriveRootUri(
            context = app,
            accountEmail = "ben@example.com",
            mounts = mounts,
        )
        assertEquals(listOf("root", "2"), benInitialUri.pathSegments)
    }

    @Test
    fun settingsDriveAccountRoots_stripsControlDelimitersAndExtractsValidEmails() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val prefs = app.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            val settings = com.droid.wayfinder.data.Settings(app)
            settings.driveAccountRoots = mapOf(
                "1\n2\tinjected@evil.com" to "alice@example.com\n3\tother@evil.com",
                "  " to "nobody@example.com",
                "4" to "not-an-email",
            )
            assertEquals(mapOf("12injected@evil.com" to "alice@example.com"), settings.driveAccountRoots)
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test
    fun isDriveDocumentUri_matchesExactAuthorityWithOptionalUserPrefixOnly() {
        assertTrue(
            GoogleDriveManager.isDriveDocumentUri(
                "content://com.google.android.apps.docs.storage/tree/acc%3D1%3B0",
            ),
        )
        assertTrue(
            GoogleDriveManager.isDriveDocumentUri(
                "content://10@com.google.android.apps.docs.storage/tree/acc%3D1%3B0",
            ),
        )
        assertFalse(
            GoogleDriveManager.isDriveDocumentUri(
                "content://com.evil.com.google.android.apps.docs.storage/tree/acc%3D1%3B0",
            ),
        )
        assertFalse(
            GoogleDriveManager.isDriveDocumentUri(
                "content://com.evil.docs.storage/tree/acc%3D1%3B0",
            ),
        )
        assertFalse(
            GoogleDriveManager.isDriveDocumentUri(
                "content://com.evil.provider/com.google.android.apps.docs.storage/file",
            ),
        )
    }
}
