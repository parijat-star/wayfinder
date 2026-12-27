// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.app.appsearch.AppSearchResult
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.net.Uri
import android.os.Environment
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.BooklightAppSearchSync
import com.droid.wayfinder.BooklightCertStatus
import com.droid.wayfinder.BooklightDirectOpener
import com.droid.wayfinder.BooklightOpenActivity
import com.droid.wayfinder.BooklightSearchStore
import com.droid.wayfinder.InMemoryBooklightSearchStore
import com.droid.wayfinder.IntentGuard
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.PlatformAppSearchStore
import com.droid.wayfinder.R
import com.droid.wayfinder.data.BooklightAppSearch
import com.droid.wayfinder.data.BooklightIndexedDocument
import com.droid.wayfinder.data.DropboxAccount
import com.droid.wayfinder.data.DropboxAccountStore
import com.droid.wayfinder.data.DropboxTokens
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FileRepository
import com.droid.wayfinder.data.FileSystem
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.OneDriveAccount
import com.droid.wayfinder.data.OneDriveAccountStore
import com.droid.wayfinder.data.OneDriveTokens
import com.droid.wayfinder.data.SafMount
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.SettingsSection
import com.droid.wayfinder.data.SidebarModule
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.Mount
import com.droid.wayfinder.ui.SettingsDialog
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.UiEvent
import com.droid.wayfinder.ui.paletteCommands
import com.droid.wayfinder.ui.theme.WayfinderTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h860dp-land-xhdpi")
class BooklightAppSearchIntegrationTest {

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var h: VmHarness? = null
    private lateinit var fakeStore: InMemoryBooklightSearchStore

    @Before
    fun setUp() {
        runCatching {
            val field = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache").apply {
                isAccessible = true
            }
            (field.get(null) as? MutableMap<*, *>)?.clear()
        }
        MainActivity.hasAccessOverride = { true }
        val app = ApplicationProvider.getApplicationContext<Context>()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(OneDriveAccountStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(DropboxAccountStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        BooklightAppSearchSync.clearLedger(app)
        fakeStore = InMemoryBooklightSearchStore()
        BooklightAppSearchSync.storeFactoryOverride = { fakeStore }
        BooklightAppSearchSync.debugBuildOverride = null
        BooklightAppSearchSync.sdkIntOverride = null
        BooklightAppSearchSync.packageCertDigestsOverride = null
        SharedUi.init(app)
        SharedUi.setBooklightSearchEnabled(false)
    }

    @After
    fun tearDown() {
        h?.close()
        h = null
        FileRepository.schemeTestOverrides.clear()
        BooklightAppSearchSync.storeFactoryOverride = null
        BooklightAppSearchSync.debugBuildOverride = null
        BooklightAppSearchSync.sdkIntOverride = null
        BooklightAppSearchSync.packageCertDigestsOverride = null
        MainActivity.hasAccessOverride = null
        val app = ApplicationProvider.getApplicationContext<Context>()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(OneDriveAccountStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(DropboxAccountStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        BooklightAppSearchSync.clearLedger(app)
        SharedUi.init(app)
        SharedUi.setBooklightSearchEnabled(false)
    }

    @Test
    fun platformAppSearchBuildersConfigureVisibilityStrictlyForBooklightPackageAndCert() {
        val certBytes = ByteArray(32) { (it + 7).toByte() }
        val schema = PlatformAppSearchStore.buildSchema()
        assertEquals(BooklightAppSearch.SCHEMA_TYPE, schema.schemaType)

        val request = PlatformAppSearchStore.buildSetSchemaRequest(listOf(certBytes))
        assertTrue(
            "WayfinderItem must opt out of generic System UI display",
            BooklightAppSearch.SCHEMA_TYPE in request.schemasNotDisplayedBySystem,
        )
        val allowed = request.schemasVisibleToPackages[BooklightAppSearch.SCHEMA_TYPE].orEmpty()
        assertEquals(1, allowed.size)
        val pkgId = allowed.single()
        assertEquals(BooklightAppSearch.BOOKLIGHT_PACKAGE, pkgId.packageName)
        assertTrue(pkgId.sha256Certificate.contentEquals(certBytes))
    }

    @Test
    fun enablingBooklightSearchTrustsOfficialPlayCertIndexesFilesAndRoutesTapIntents() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val playCertBytes = BooklightAppSearch.hexToSha256Bytes(BooklightAppSearch.BOOKLIGHT_PLAY_RELEASE_CERT_SHA256)!!
        BooklightAppSearchSync.debugBuildOverride = false
        BooklightAppSearchSync.packageCertDigestsOverride = { _, pkg ->
            if (pkg == BooklightAppSearch.BOOKLIGHT_PACKAGE) listOf(playCertBytes) else emptyList()
        }

        val harness = VmHarness().also { h = it }
        harness.until(what = "initial directoryIndex scan") { !harness.s.directoryIndexing }
        harness.dir("Documents")
        harness.file("Documents/TaxReturn2026.pdf", "pdf-bytes")
        harness.file("Documents/roadmap.md", "Launch Googlebook Spotlight search")
        harness.settle()

        // Default is opt-in false; nothing indexed yet
        assertFalse(harness.s.booklightSearchEnabled)
        assertTrue(fakeStore.documents.isEmpty())

        // Enable Booklight search -> authorizes ONLY the hardcoded official Google Play cert & indexes files/folders
        harness.vm.setBooklightSearchEnabled(true)
        harness.settle()

        assertTrue(harness.s.booklightSearchEnabled)
        assertTrue(Settings(app).booklightSearchEnabled)
        assertEquals(BooklightCertStatus.Trusted, harness.s.booklightCertStatus)
        assertTrue("Expected indexed documents in store", fakeStore.documents.isNotEmpty())
        assertEquals(1, fakeStore.allowedCerts.size)
        assertTrue(fakeStore.allowedCerts.single().contentEquals(playCertBytes))

        val taxDoc = fakeStore.documents.values.firstOrNull { it.name == "TaxReturn2026.pdf" }
        assertNotNull(
            "Expected TaxReturn2026.pdf in AppSearch index, got: ${fakeStore.documents.values.map { it.name }}",
            taxDoc,
        )
        val roadmapDoc = fakeStore.documents.values.firstOrNull { it.name == "roadmap.md" }
        assertNotNull("Expected roadmap.md in AppSearch index", roadmapDoc)
        assertNull("AppSearch indexing must stay strictly metadata-only (no file content snippets)", roadmapDoc!!.snippet)

        // buildLaunchIntent must target BooklightOpenActivity (not MainActivity) so warm windows are not interrupted
        val openIntent = BooklightAppSearchSync.buildLaunchIntent(
            context = app,
            documentId = taxDoc!!.id,
            launchToken = taxDoc.launchToken,
            localFallbackPath = taxDoc.localFallbackPath,
            revealInFolder = true,
        )
        assertEquals(BooklightOpenActivity::class.java.name, openIntent.component?.className)
        assertTrue(MainActivity.routeNewIntent(app, openIntent, harness.vm))
        harness.settle()

        assertEquals(harness.pathOf("Documents"), harness.s.active.path)
        assertEquals(setOf(harness.pathOf("Documents/TaxReturn2026.pdf")), harness.s.active.selection)

        // Simulate Booklight 2.0 XML scope search intent ("files roadmap")
        val searchIntent = Intent(BooklightAppSearch.ACTION_BOOKLIGHT_SEARCH)
            .setClass(app, MainActivity::class.java)
            .putExtra(BooklightAppSearch.EXTRA_BOOKLIGHT_QUERY, "roadmap")
        assertTrue(MainActivity.routeNewIntent(app, searchIntent, harness.vm))
        harness.settle()
        assertEquals("roadmap", harness.s.active.query)

        // Disabling Booklight search wipes the AppSearch store, ledger, and rotates/revokes launch tokens
        val capturedBeforeDisable = BooklightAppSearchSync.buildLaunchIntent(
            context = app,
            documentId = taxDoc.id,
            launchToken = taxDoc.launchToken,
            localFallbackPath = taxDoc.localFallbackPath,
            revealInFolder = false,
        )
        harness.vm.setBooklightSearchEnabled(false)
        harness.settle()
        assertFalse(harness.s.booklightSearchEnabled)
        assertTrue(fakeStore.documents.isEmpty())
        assertTrue(BooklightAppSearchSync.readLedger(app).isEmpty())
        assertNull(BooklightAppSearchSync.currentLaunchSecret(app))

        // Replaying the captured local token after disable must be rejected by both resolver and trampoline
        assertNull(
            "Captured launch token must be rejected after disabling Booklight search",
            BooklightAppSearchSync.resolveIncomingLaunch(app, capturedBeforeDisable),
        )
        Robolectric.buildActivity(BooklightOpenActivity::class.java, capturedBeforeDisable).create().use { ctrl ->
            assertTrue(ctrl.get().isFinishing)
            assertNull(
                "Trampoline must not launch any activity for revoked token",
                Shadows.shadowOf(ctrl.get()).nextStartedActivity,
            )
        }

        // Re-enabling Booklight search mints a brand-new launch secret so pre-disable tokens remain permanently invalid
        harness.vm.setBooklightSearchEnabled(true)
        harness.settle()
        assertNull(
            "Pre-disable launch token must remain rejected after re-enabling Booklight search",
            BooklightAppSearchSync.resolveIncomingLaunch(app, capturedBeforeDisable),
        )
    }

    @Test
    fun manifestDeclaresBooklightQueriesVisibilityAndValidBooklightCommandsXml() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val appInfo = ctx.packageManager.getApplicationInfo(ctx.packageName, PackageManager.GET_META_DATA)
        val resId = appInfo.metaData?.getInt("com.meridian11.books.booklight.commands", 0) ?: 0
        assertEquals(R.xml.booklight_commands, resId)

        val tags = ArrayList<String>()
        var scopeKeywords: String? = null
        ctx.resources.getXml(resId).use { parser ->
            var ev = parser.eventType
            while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (ev == org.xmlpull.v1.XmlPullParser.START_TAG) {
                    tags += parser.name
                    if (parser.name == "scope") {
                        val resAttr = parser.getAttributeResourceValue(null, "keywords", 0)
                        scopeKeywords = if (resAttr != 0) ctx.getString(resAttr) else parser.getAttributeValue(null, "keywords")
                    }
                }
                ev = parser.next()
            }
        }
        assertTrue(tags.contains("booklight"))
        assertTrue(tags.contains("scope"))
        assertTrue(tags.contains("command"))
        assertTrue(tags.contains("open"))
        assertEquals("files,wf", scopeKeywords)
    }

    @Test
    fun settingsIntegrationsRendersBooklightToggleAndRebuildButton() {
        val harness = VmHarness().also { h = it }
        val vm = harness.vm
        vm.showSettings(SettingsSection.Integrations)

        rule.setContent {
            val s by vm.state.collectAsState()
            WayfinderTheme(false) {
                SettingsDialog(vm, s, SettingsSection.Integrations)
            }
        }
        rule.waitForIdle()

        val scroller = rule.onNode(hasScrollAction())
        scroller.performScrollToNode(hasText("Booklight search"))
        rule.onNodeWithText("Booklight search").assertIsDisplayed().performClick()
        rule.waitForIdle()
        harness.settle()

        assertTrue(harness.s.booklightSearchEnabled)
        scroller.performScrollToNode(hasText("Rebuild index"))
        rule.onNodeWithText("Rebuild index").assertIsDisplayed().performClick()
        rule.waitForIdle()
    }

    @Test
    fun coldStartDirectOpenDeliversOpenFileEventAfterEventsSubscription() {
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val docsDir = File(root, "Documents").apply { mkdirs() }
        val report = File(docsDir, "Report.pdf").apply { writeText("quarterly-report") }

        // VmHarness constructs BrowserViewModel synchronously BEFORE launching vm.events.collect,
        // reproducing MainActivity.onCreate() -> viewModels() -> AppRoot LaunchedEffect timing.
        val harness = VmHarness(
            startExtras = mapOf(
                BrowserViewModel.EXTRA_PATH to report.path,
                BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB to true,
                BrowserViewModel.EXTRA_OPEN_DIRECT_TARGET to report.path,
            ),
        ).also { h = it }
        harness.until(what = "cold-start UiEvent.OpenFile") {
            harness.events.any { it is UiEvent.OpenFile }
        }
        harness.settle()

        assertEquals(docsDir.path, harness.s.active.path)
        assertEquals(setOf(report.path), harness.s.active.selection)
        val openEvents = harness.events.filterIsInstance<UiEvent.OpenFile>()
        assertEquals(listOf(report.path), openEvents.map { it.path })
        harness.close()
        h = null

        // Full MainActivity.onCreate() -> viewModels() -> AppRoot -> openWithSystem(ACTION_VIEW) cold-start verification
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        Settings(app).booklightSearchEnabled = true
        val secretKey = BooklightAppSearchSync.getOrCreateLaunchSecret(app)
        val reportId = BooklightAppSearch.documentId(report.path, secretKey)
        val reportToken = BooklightAppSearch.computeLaunchToken(secretKey, reportId, report.path)
        app.getSharedPreferences(BooklightAppSearchSync.LEDGER_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(reportId, report.path)
            .commit()

        val coldBooklightIntent = Intent(BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM)
            .setClass(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_ID, reportId)
            .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_TOKEN, reportToken)
            .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_REVEAL, false)
            .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_LOCAL_PATH, report.path)

        Robolectric.buildActivity(MainActivity::class.java, coldBooklightIntent).create().use { controller ->
            val activity = controller.get()
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(
                "Cold-start MainActivity.onCreate() with reveal=false on a local file must finish immediately without opening a Wayfinder window",
                activity.isFinishing,
            )
            val viewerIntent = Shadows.shadowOf(activity).nextStartedActivity
            assertNotNull(
                "Cold-start MainActivity.onCreate() from Booklight with reveal=false must launch ACTION_VIEW viewer",
                viewerIntent,
            )
            assertEquals(Intent.ACTION_VIEW, viewerIntent!!.action)
            assertEquals("application/pdf", viewerIntent.type)
            assertTrue(
                "Viewer intent from finishing trampoline must carry FLAG_ACTIVITY_NEW_TASK",
                (viewerIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0,
            )
        }
    }

    @Test
    fun coldStartRevealSelectsFileWithoutOpeningAndRevealsFolderInParent() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val docsDir = File(root, "Documents").apply { mkdirs() }
        val report = File(docsDir, "Report.pdf").apply { writeText("quarterly-report") }
        val workDir = File(docsDir, "Work").apply { mkdirs() }

        val harness = VmHarness(
            startExtras = mapOf(
                BrowserViewModel.EXTRA_PATH to report.path,
                BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB to true,
            ),
        ).also { h = it }
        harness.settle()

        assertEquals(docsDir.path, harness.s.active.path)
        assertEquals(setOf(report.path), harness.s.active.selection)
        assertTrue(
            "Show in folder (reveal=true) must never emit UiEvent.OpenFile",
            harness.events.filterIsInstance<UiEvent.OpenFile>().isEmpty(),
        )

        // Register Work folder in ledger and verify reveal=false enters folder while reveal=true selects it in parent
        Settings(app).booklightSearchEnabled = true
        val secretKey = BooklightAppSearchSync.getOrCreateLaunchSecret(app)
        val workId = BooklightAppSearch.documentId(workDir.path, secretKey)
        val workToken = BooklightAppSearch.computeLaunchToken(secretKey, workId, workDir.path)
        app.getSharedPreferences(BooklightAppSearchSync.LEDGER_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(workId, workDir.path)
            .commit()

        val openFolderIntent = BooklightAppSearchSync.buildLaunchIntent(
            context = app,
            documentId = workId,
            launchToken = workToken,
            localFallbackPath = workDir.path,
            revealInFolder = false,
        )
        assertTrue(MainActivity.routeNewIntent(app, openFolderIntent, harness.vm))
        harness.settle()
        assertEquals(workDir.path, harness.s.active.path)
        assertTrue(harness.events.filterIsInstance<UiEvent.OpenFile>().isEmpty())

        val revealFolderIntent = BooklightAppSearchSync.buildLaunchIntent(
            context = app,
            documentId = workId,
            launchToken = workToken,
            localFallbackPath = workDir.path,
            revealInFolder = true,
        )
        assertTrue(MainActivity.routeNewIntent(app, revealFolderIntent, harness.vm))
        harness.settle()
        assertEquals(docsDir.path, harness.s.active.path)
        assertEquals(setOf(workDir.path), harness.s.active.selection)
        assertTrue(harness.events.filterIsInstance<UiEvent.OpenFile>().isEmpty())
    }

    @Test
    fun coldAndWarmArchiveAndApkTargetsFollowInlineBrowseAndSafetyRules() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val docsDir = File(root, "Documents").apply { mkdirs() }
        val downloadsDir = File(root, "Download").apply { mkdirs() }

        val zipFile = File(docsDir, "bundle.zip").apply {
            outputStream().use { fos ->
                ZipOutputStream(fos).use { zos ->
                    zos.putNextEntry(ZipEntry("readme.txt"))
                    zos.write("archive-contents".toByteArray())
                    zos.closeEntry()
                }
            }
        }
        val apkFile = File(downloadsDir, "sample.apk").apply { writeText("fake-apk-bytes") }

        // 1. Cold-start direct open on a local .zip archive browses inline without external OpenFile
        val zipHarness = VmHarness(
            startExtras = mapOf(
                BrowserViewModel.EXTRA_PATH to zipFile.path,
                BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB to true,
                BrowserViewModel.EXTRA_OPEN_DIRECT_TARGET to zipFile.path,
            ),
        ).also { h = it }
        zipHarness.settle()
        assertEquals(FsPath.zipRoot(zipFile.path), zipHarness.s.active.path)
        assertTrue(
            "Browsable archives must open inline without firing external OpenFile",
            zipHarness.events.filterIsInstance<UiEvent.OpenFile>().isEmpty(),
        )

        // Warm reveal=true on the same .zip selects bundle.zip inside Documents rather than entering the archive
        Settings(app).booklightSearchEnabled = true
        val secretKey = BooklightAppSearchSync.getOrCreateLaunchSecret(app)
        val zipId = BooklightAppSearch.documentId(zipFile.path, secretKey)
        val zipToken = BooklightAppSearch.computeLaunchToken(secretKey, zipId, zipFile.path)
        app.getSharedPreferences(BooklightAppSearchSync.LEDGER_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(zipId, zipFile.path)
            .commit()
        val revealZipIntent = BooklightAppSearchSync.buildLaunchIntent(
            context = app,
            documentId = zipId,
            launchToken = zipToken,
            localFallbackPath = zipFile.path,
            revealInFolder = true,
        )
        assertTrue(MainActivity.routeNewIntent(app, revealZipIntent, zipHarness.vm))
        zipHarness.settle()
        assertEquals(docsDir.path, zipHarness.s.active.path)
        assertEquals(setOf(zipFile.path), zipHarness.s.active.selection)
        assertTrue(zipHarness.events.filterIsInstance<UiEvent.OpenFile>().isEmpty())
        zipHarness.close()
        h = null

        // 2. Cold-start direct open on an .apk reveals in enclosing folder without auto-launching PackageInstaller
        val apkHarness = VmHarness(
            startExtras = mapOf(
                BrowserViewModel.EXTRA_PATH to apkFile.path,
                BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB to true,
                BrowserViewModel.EXTRA_OPEN_DIRECT_TARGET to apkFile.path,
            ),
        ).also { h = it }
        apkHarness.settle()
        assertEquals(downloadsDir.path, apkHarness.s.active.path)
        assertEquals(setOf(apkFile.path), apkHarness.s.active.selection)
        assertTrue(
            "APK direct open from external launcher must reveal in folder without auto-firing OpenFile",
            apkHarness.events.filterIsInstance<UiEvent.OpenFile>().isEmpty(),
        )
    }

    @Test
    fun warmDirectOpenPickerRedirectAndRemoteFileDirectOpenAllWorkEndToEnd() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val docsDir = File(root, "Documents").apply { mkdirs() }
        val localNote = File(docsDir, "Notes.txt").apply { writeText("hello booklight") }

        val mount = SafMount("cloud1", "Cloud Docs", "content://com.example.cloud/tree/root")
        Settings(app).safMounts = listOf(mount)
        val remoteFolder = "saf://cloud1/Projects"
        val remoteFile = "saf://cloud1/Projects/Specs.pdf"
        FileRepository.schemeTestOverrides["saf"] = object : FileSystem {
            val entries = mapOf(
                "saf://cloud1" to listOf(FileEntry(remoteFolder, "Projects", true)),
                remoteFolder to listOf(FileEntry(remoteFile, "Specs.pdf", false, size = 12L, modified = 1_000L)),
            )

            override fun list(path: String): List<FileEntry> = entries[FsPath.normalize(path)].orEmpty()
            override fun stat(path: String): FileEntry? = when (FsPath.normalize(path)) {
                "saf://cloud1" -> FileEntry("saf://cloud1", "Cloud Docs", true)
                remoteFolder -> FileEntry(remoteFolder, "Projects", true)
                remoteFile -> FileEntry(remoteFile, "Specs.pdf", false, size = 12L, modified = 1_000L)
                else -> null
            }

            override fun mkdir(path: String) {}
            override fun createFile(path: String) {}
            override fun delete(path: String) {}
            override fun rename(path: String, newName: String): String = path
            override fun openInput(path: String): InputStream = ByteArrayInputStream("%PDF-1.7-remote".toByteArray())
            override fun openOutput(path: String): OutputStream = ByteArrayOutputStream()
        }

        Settings(app).booklightSearchEnabled = true
        val secretKey = BooklightAppSearchSync.getOrCreateLaunchSecret(app)
        val noteId = BooklightAppSearch.documentId(localNote.path, secretKey)
        val noteToken = BooklightAppSearch.computeLaunchToken(secretKey, noteId, localNote.path)
        val remoteId = BooklightAppSearch.documentId(remoteFile, secretKey)
        val remoteToken = BooklightAppSearch.computeLaunchToken(secretKey, remoteId, remoteFile)
        app.getSharedPreferences(BooklightAppSearchSync.LEDGER_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(noteId, localNote.path)
            .putString(remoteId, remoteFile)
            .commit()

        // 1. Picker window redirect forwards EXTRA_OPEN_DIRECT_TARGET when revealInFolder = false
        val pickerIntent = Intent(app, MainActivity::class.java).apply {
            action = Intent.ACTION_GET_CONTENT
            type = "*/*"
        }
        Robolectric.buildActivity(MainActivity::class.java, pickerIntent).setup().use { controller ->
            val pickerActivity = controller.get()
            val incomingDirectOpen = BooklightAppSearchSync.buildLaunchIntent(
                context = app,
                documentId = noteId,
                launchToken = noteToken,
                localFallbackPath = localNote.path,
                revealInFolder = false,
            )
            controller.newIntent(incomingDirectOpen)
            val redirected = Shadows.shadowOf(pickerActivity).nextStartedActivity
            assertNotNull("Picker window must redirect Booklight launch to a separate window", redirected)
            val sanitizedRedirect = IntentGuard.sanitize(app, redirected)
            assertTrue(sanitizedRedirect.getBooleanExtra(BrowserViewModel.EXTRA_NEW_WINDOW, false))
            assertEquals(localNote.path, sanitizedRedirect.getStringExtra(BrowserViewModel.EXTRA_PATH))
            assertEquals(
                "Picker redirect must preserve EXTRA_OPEN_DIRECT_TARGET when reveal=false",
                localNote.path,
                sanitizedRedirect.getStringExtra(BrowserViewModel.EXTRA_OPEN_DIRECT_TARGET),
            )
        }

        // 2. Warm routeNewIntent with revealInFolder=false on local file opens folder AND emits OpenFile
        val harness = VmHarness().also { h = it }
        val warmLocalOpen = BooklightAppSearchSync.buildLaunchIntent(
            context = app,
            documentId = noteId,
            launchToken = noteToken,
            localFallbackPath = localNote.path,
            revealInFolder = false,
        )
        assertTrue(MainActivity.routeNewIntent(app, warmLocalOpen, harness.vm))
        harness.until(what = "warm local OpenFile") {
            harness.events.any { it is UiEvent.OpenFile && it.path == localNote.path }
        }
        harness.settle()
        assertEquals(docsDir.path, harness.s.active.path)
        assertEquals(setOf(localNote.path), harness.s.active.selection)

        // 3. Remote SAF file: reveal=true only selects in parent folder; reveal=false stages and emits OpenFile
        harness.events.clear()
        val warmRemoteReveal = BooklightAppSearchSync.buildLaunchIntent(
            context = app,
            documentId = remoteId,
            launchToken = remoteToken,
            revealInFolder = true,
        )
        assertTrue(MainActivity.routeNewIntent(app, warmRemoteReveal, harness.vm))
        harness.settle()
        assertEquals(remoteFolder, harness.s.active.path)
        assertEquals(setOf(remoteFile), harness.s.active.selection)
        assertTrue(harness.events.filterIsInstance<UiEvent.OpenFile>().isEmpty())

        val warmRemoteOpen = BooklightAppSearchSync.buildLaunchIntent(
            context = app,
            documentId = remoteId,
            launchToken = remoteToken,
            revealInFolder = false,
        )
        assertTrue(MainActivity.routeNewIntent(app, warmRemoteOpen, harness.vm))
        harness.until(what = "staged remote OpenFile") {
            harness.events.any { it is UiEvent.OpenFile && it.path.endsWith("Specs.pdf") }
        }
        harness.settle()
        assertEquals(remoteFolder, harness.s.active.path)
    }

    @Test
    fun booklightOpenActivityLaunchesFilesInvisiblyAndForwardsFoldersArchivesApksAndRevealsToMainActivity() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val docsDir = File(root, "Documents").apply { mkdirs() }
        val picsDir = File(root, "Pictures").apply { mkdirs() }
        val pdfFile = File(docsDir, "Deck.pdf").apply { writeText("pdf-data") }
        val photoFile = File(picsDir, "Photo.jpg").apply { writeText("jpeg-data") }
        val apkFile = File(docsDir, "Tool.apk").apply { writeText("apk-data") }

        Settings(app).booklightSearchEnabled = true
        val secretKey = BooklightAppSearchSync.getOrCreateLaunchSecret(app)
        val pdfId = BooklightAppSearch.documentId(pdfFile.path, secretKey)
        val pdfToken = BooklightAppSearch.computeLaunchToken(secretKey, pdfId, pdfFile.path)
        val photoId = BooklightAppSearch.documentId(photoFile.path, secretKey)
        val photoToken = BooklightAppSearch.computeLaunchToken(secretKey, photoId, photoFile.path)
        val folderId = BooklightAppSearch.documentId(docsDir.path, secretKey)
        val folderToken = BooklightAppSearch.computeLaunchToken(secretKey, folderId, docsDir.path)
        val apkId = BooklightAppSearch.documentId(apkFile.path, secretKey)
        val apkToken = BooklightAppSearch.computeLaunchToken(secretKey, apkId, apkFile.path)

        app.getSharedPreferences(BooklightAppSearchSync.LEDGER_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(pdfId, pdfFile.path)
            .putString(photoId, photoFile.path)
            .putString(folderId, docsDir.path)
            .putString(apkId, apkFile.path)
            .commit()

        // 1. Forged / unauthenticated intent finishes immediately with zero started activities
        val forged = Intent(BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM)
            .setClass(app, com.droid.wayfinder.BooklightOpenActivity::class.java)
            .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_ID, pdfId)
            .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_TOKEN, "0".repeat(64))
            .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_REVEAL, false)
        Robolectric.buildActivity(com.droid.wayfinder.BooklightOpenActivity::class.java, forged).create().use { ctrl ->
            assertTrue(ctrl.get().isFinishing)
            org.junit.Assert.assertNull(Shadows.shadowOf(ctrl.get()).nextStartedActivity)
        }

        // 2. Direct open (reveal=false) on PDF opens ACTION_VIEW directly without starting MainActivity
        val openPdf = Intent(BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM)
            .setClass(app, com.droid.wayfinder.BooklightOpenActivity::class.java)
            .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_ID, pdfId)
            .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_TOKEN, pdfToken)
            .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_REVEAL, false)
            .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_LOCAL_PATH, pdfFile.path)
        Robolectric.buildActivity(com.droid.wayfinder.BooklightOpenActivity::class.java, openPdf).create().use { ctrl ->
            assertTrue(ctrl.get().isFinishing)
            val started = Shadows.shadowOf(ctrl.get()).nextStartedActivity
            assertNotNull(started)
            assertEquals(Intent.ACTION_VIEW, started!!.action)
            assertEquals("application/pdf", started.type)
            assertTrue((started.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        }

        // 3. Direct open (reveal=false) on media file via MainActivity hands off cleanly (without cloning attacker data/clipData)
        //    to BooklightOpenActivity, which asynchronously resolves & launches ACTION_VIEW and finishes invisibly
        com.droid.wayfinder.data.LocalUriResolver.mediaScannerOverride = { _, _, _ -> null }
        try {
            val openPhotoOnMain = Intent(BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM)
                .setClass(app, MainActivity::class.java)
                .setData(Uri.parse("content://attacker.example/secret"))
                .apply { clipData = ClipData.newRawUri("evil", Uri.parse("content://attacker.example/clip")) }
                .putExtra("attacker_extra", "should-not-forward")
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_ID, photoId)
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_TOKEN, photoToken)
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_REVEAL, false)
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_LOCAL_PATH, photoFile.path)
            val handoffIntent = Robolectric.buildActivity(MainActivity::class.java, openPhotoOnMain).create().use { mainCtrl ->
                assertTrue("MainActivity must finish immediately on media handoff", mainCtrl.get().isFinishing)
                val next = Shadows.shadowOf(mainCtrl.get()).nextStartedActivity
                assertNotNull(next)
                assertEquals(BooklightOpenActivity::class.java.name, next!!.component?.className)
                assertNull("Handoff intent must not clone rawIntent data URI", next.data)
                assertNull("Handoff intent must not clone rawIntent clipData", next.clipData)
                assertNull("Handoff intent must not clone arbitrary extras", next.getStringExtra("attacker_extra"))
                next
            }
            Robolectric.buildActivity(BooklightOpenActivity::class.java, handoffIntent).create().use { trCtrl ->
                val tr = trCtrl.get()
                val deadline = System.currentTimeMillis() + 5_000L
                while (!tr.isFinishing && System.currentTimeMillis() < deadline) {
                    Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    if (!tr.isFinishing) Thread.sleep(10)
                }
                assertTrue("BooklightOpenActivity must finish after launching media viewer", tr.isFinishing)
                val viewer = Shadows.shadowOf(tr).nextStartedActivity
                assertNotNull(viewer)
                assertEquals(Intent.ACTION_VIEW, viewer!!.action)
                assertEquals("image/jpeg", viewer.type)
            }
        } finally {
            com.droid.wayfinder.data.LocalUriResolver.mediaScannerOverride = null
        }

        // 4. Folder, APK, and reveal=true forward signed CLEAR_TOP|SINGLE_TOP browser intents to MainActivity
        //    and MainActivity.routeNewIntent handles those forwarded intents on an existing warm window
        val warmHarness = VmHarness().also { h = it }
        for ((id, token, path, reveal) in listOf(
            listOf(folderId, folderToken, docsDir.path, "false"),
            listOf(apkId, apkToken, apkFile.path, "false"),
            listOf(pdfId, pdfToken, pdfFile.path, "true"),
        )) {
            val i = Intent(BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM)
                .setClass(app, BooklightOpenActivity::class.java)
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_ID, id)
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_TOKEN, token)
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_REVEAL, reveal.toBoolean())
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_LOCAL_PATH, path)
            val forwarded = Robolectric.buildActivity(BooklightOpenActivity::class.java, i).create().use { ctrl ->
                assertTrue(ctrl.get().isFinishing)
                val out = Shadows.shadowOf(ctrl.get()).nextStartedActivity
                assertNotNull(out)
                assertEquals(MainActivity::class.java.name, out!!.component?.className)
                assertTrue(
                    "Forwarded MainActivity intent must include CLEAR_TOP|SINGLE_TOP to avoid task stacking",
                    (out.flags and (Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)) ==
                        (Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
                val verified = IntentGuard.sanitize(app, out)
                assertEquals(path, verified.getStringExtra(BrowserViewModel.EXTRA_PATH))
                assertTrue(verified.getBooleanExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, false))
                out
            }
            assertTrue(
                "Warm MainActivity.routeNewIntent must handle forwarded Booklight intent for $path",
                MainActivity.routeNewIntent(app, forwarded, warmHarness.vm),
            )
            warmHarness.settle()
        }
        assertEquals(docsDir.path, warmHarness.s.active.path)
        assertEquals(setOf(pdfFile.path), warmHarness.s.active.selection)
        warmHarness.close()
        h = null

        // 5. Adding .nomedia to an already-indexed folder immediately blocks launch replay
        val noMediaMarker = File(docsDir, ".nomedia").apply { writeText("") }
        try {
            assertNull(
                "resolveIncomingLaunch must reject files inside newly .nomedia-marked directories",
                BooklightAppSearchSync.resolveIncomingLaunch(app, openPdf),
            )
            assertFalse(
                "isSafeLocalFileOrDirectory must reject files inside .nomedia directories",
                BooklightAppSearchSync.isSafeLocalFileOrDirectory(app, pdfFile.path),
            )
        } finally {
            noMediaMarker.delete()
        }

        // 6. stageLocalExternalFile overwrites read-only staged file cleanly on second open and rejects oversized files
        runBlocking {
            val firstStage = BooklightDirectOpener.stageLocalExternalFile(app, pdfFile.path, "Deck.pdf")
            assertNotNull(firstStage)
            val secondStage = BooklightDirectOpener.stageLocalExternalFile(app, pdfFile.path, "Deck.pdf")
            assertNotNull("Second stage of same external file must succeed even after read-only chmod", secondStage)
            assertEquals(firstStage, secondStage)

            val hugeFile = File(docsDir, "huge.bin")
            java.io.RandomAccessFile(hugeFile, "rw").use { raf ->
                raf.setLength(BooklightDirectOpener.MAX_TRAMPOLINE_STAGE_BYTES + 1024L)
            }
            try {
                assertNull(
                    "Files exceeding MAX_TRAMPOLINE_STAGE_BYTES must return null so MainActivity handles staging with progress UI",
                    BooklightDirectOpener.stageLocalExternalFile(app, hugeFile.path, "huge.bin"),
                )
            } finally {
                hugeFile.delete()
            }

            // Near-255-byte filename must stage without ENAMETOOLONG from temp prefix
            val longLeaf = "a".repeat(244) + ".pdf"
            val longFile = File(docsDir, longLeaf).apply { writeText("long-pdf-bytes") }
            try {
                val longStage = BooklightDirectOpener.stageLocalExternalFile(app, longFile.path, longLeaf)
                assertNotNull("Near-NAME_MAX filename must stage cleanly via short temp file", longStage)
                assertEquals("long-pdf-bytes", File(longStage!!).readText())

                // Pre-existing dangling symlink at dstFile (exists() == false, isSymlink() == true) must be replaced cleanly
                val stagedFile = File(longStage)
                stagedFile.setWritable(true, false)
                assertTrue(stagedFile.delete())
                Files.createSymbolicLink(Paths.get(longStage), Paths.get("/nonexistent/dangling-target"))
                assertTrue("Precondition: dstFile must be a dangling symlink", FileInfo.isSymlink(longStage))
                assertFalse("Precondition: dangling symlink reports exists() == false", stagedFile.exists())

                val replacedStage = BooklightDirectOpener.stageLocalExternalFile(app, longFile.path, longLeaf)
                assertNotNull("stageLocalExternalFile must replace a dangling symlink at dstFile", replacedStage)
                assertEquals(longStage, replacedStage)
                assertFalse("Staged result must be a regular file, not a symlink", FileInfo.isSymlink(longStage))
                assertEquals("long-pdf-bytes", File(longStage).readText())
            } finally {
                longFile.delete()
            }
        }
    }

    @Test
    fun releaseBuildOnlyTrustsPlayBooklightAndDebugBuildAlsoTrustsPersonalKeysWhileRejectingAttackers() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val playCertBytes = BooklightAppSearch.hexToSha256Bytes(BooklightAppSearch.BOOKLIGHT_PLAY_RELEASE_CERT_SHA256)!!

        // 1. Real PackageManager attacker cert: rejected in BOTH release and debug builds
        val attackerRaw = "attacker-fake-booklight-cert".toByteArray()
        installFakePackageCert(app, BooklightAppSearch.BOOKLIGHT_PACKAGE, attackerRaw)

        BooklightAppSearchSync.debugBuildOverride = false
        val (relAttackerStatus, relAttackerCerts) = BooklightAppSearchSync.resolveAuthorizedBooklightCerts(app)
        assertEquals(BooklightCertStatus.UntrustedSigner, relAttackerStatus)
        assertTrue("Release build must revoke visibility for untrusted signer", relAttackerCerts.isEmpty())

        BooklightAppSearchSync.debugBuildOverride = true
        val (dbgAttackerStatus, dbgAttackerCerts) = BooklightAppSearchSync.resolveAuthorizedBooklightCerts(app)
        assertEquals(BooklightCertStatus.UntrustedSigner, dbgAttackerStatus)
        assertTrue("Debug build must also reject unknown attacker signer", dbgAttackerCerts.isEmpty())

        // 2. Real PackageManager self-signed developer key (shared between Wayfinder-debug and Booklight-debug):
        //    rejected in release build, trusted in debug build
        val devSharedRaw = "shared-developer-debug-keystore-cert".toByteArray()
        val devSharedSha = MessageDigest.getInstance("SHA-256").digest(devSharedRaw)
        installFakePackageCert(app, app.packageName, devSharedRaw)
        installFakePackageCert(app, BooklightAppSearch.BOOKLIGHT_PACKAGE, devSharedRaw)

        BooklightAppSearchSync.debugBuildOverride = false
        val (relSelfStatus, relSelfCerts) = BooklightAppSearchSync.resolveAuthorizedBooklightCerts(app)
        assertEquals(BooklightCertStatus.UntrustedSigner, relSelfStatus)
        assertTrue("Release build must never trust self/debug key", relSelfCerts.isEmpty())

        BooklightAppSearchSync.debugBuildOverride = true
        val (dbgSelfStatus, dbgSelfCerts) = BooklightAppSearchSync.resolveAuthorizedBooklightCerts(app)
        assertEquals(BooklightCertStatus.Trusted, dbgSelfStatus)
        assertTrue(dbgSelfCerts.any { it.contentEquals(devSharedSha) })
        assertTrue(dbgSelfCerts.any { it.contentEquals(playCertBytes) })

        // 3. Rotated-away historical cert in signingCertificateHistory (NOT in apkContentsSigners) must be REJECTED
        val rotatedOutRaw = devSharedRaw
        val unknownCurrentRaw = "unknown-rotated-current-cert".toByteArray()
        installFakePackageCert(
            app = app,
            pkgName = BooklightAppSearch.BOOKLIGHT_PACKAGE,
            rawCertBytes = unknownCurrentRaw,
            historyCertBytes = listOf(rotatedOutRaw, unknownCurrentRaw),
        )
        BooklightAppSearchSync.debugBuildOverride = true
        val (histStatus, histCerts) = BooklightAppSearchSync.resolveAuthorizedBooklightCerts(app)
        assertEquals(BooklightCertStatus.UntrustedSigner, histStatus)
        assertTrue("Rotated-away historical cert must never be trusted", histCerts.isEmpty())

        // UntrustedSigner in publishDocuments must skip publishing and wipe ledger + store
        runBlocking {
            val doc = BooklightIndexedDocument(
                id = "wf_dummy",
                targetPath = "/storage/emulated/0/Documents/test.pdf",
                name = "test.pdf",
                subtitle = "Documents",
                keywords = "pdf",
                snippet = null,
                kind = "Pdf",
                mimeType = "application/pdf",
                isDirectory = false,
                sizeBytes = 10L,
                lastModifiedMillis = 1_000L,
                score = 500,
                launchToken = "a".repeat(64),
                localFallbackPath = "/storage/emulated/0/Documents/test.pdf",
            )
            Settings(app).booklightSearchEnabled = true
            try {
                fakeStore.sync(listOf(doc), listOf(playCertBytes))
                BooklightAppSearchSync.writeLedger(app, listOf(doc))
                val (publishedOk, pubStatus) = BooklightAppSearchSync.publishDocuments(app, listOf(doc))
                assertFalse("publishDocuments must return false on UntrustedSigner", publishedOk)
                assertEquals(BooklightCertStatus.UntrustedSigner, pubStatus)
                assertTrue("UntrustedSigner must clear AppSearch store", fakeStore.documents.isEmpty())
                assertTrue("UntrustedSigner must clear private ledger", BooklightAppSearchSync.readLedger(app).isEmpty())
            } finally {
                Settings(app).booklightSearchEnabled = false
            }
        }

        // 4. Official Google Play release cert: trusted in BOTH release and debug builds
        BooklightAppSearchSync.packageCertDigestsOverride = { _, pkg ->
            if (pkg == BooklightAppSearch.BOOKLIGHT_PACKAGE) listOf(playCertBytes) else emptyList()
        }
        BooklightAppSearchSync.debugBuildOverride = false
        val (relPlayStatus, relPlayCerts) = BooklightAppSearchSync.resolveAuthorizedBooklightCerts(app)
        assertEquals(BooklightCertStatus.Trusted, relPlayStatus)
        assertEquals(1, relPlayCerts.size)
        assertTrue(relPlayCerts.single().contentEquals(playCertBytes))

        BooklightAppSearchSync.debugBuildOverride = true
        val (dbgPlayStatus, dbgPlayCerts) = BooklightAppSearchSync.resolveAuthorizedBooklightCerts(app)
        assertEquals(BooklightCertStatus.Trusted, dbgPlayStatus)
        assertTrue(dbgPlayCerts.any { it.contentEquals(playCertBytes) })

        // 5. Not installed: status is NotInstalled, pre-authorizing ONLY the hardcoded allowed cert(s)
        BooklightAppSearchSync.packageCertDigestsOverride = { _, _ -> emptyList() }
        BooklightAppSearchSync.debugBuildOverride = false
        val (relMissingStatus, relMissingCerts) = BooklightAppSearchSync.resolveAuthorizedBooklightCerts(app)
        assertEquals(BooklightCertStatus.NotInstalled, relMissingStatus)
        assertEquals(1, relMissingCerts.size)
        assertTrue(relMissingCerts.single().contentEquals(playCertBytes))
    }

    @Test
    fun booklightIndexExcludesNoMediaSubtreesPyvenvBuildDirsAndClutterEvenAfterBrowsingWithShowHidden() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val playCertBytes = BooklightAppSearch.hexToSha256Bytes(BooklightAppSearch.BOOKLIGHT_PLAY_RELEASE_CERT_SHA256)!!
        BooklightAppSearchSync.debugBuildOverride = false
        BooklightAppSearchSync.packageCertDigestsOverride = { _, pkg ->
            if (pkg == BooklightAppSearch.BOOKLIGHT_PACKAGE) listOf(playCertBytes) else emptyList()
        }

        val harness = VmHarness().also { h = it }
        harness.until(what = "initial directoryIndex scan") { !harness.s.directoryIndexing }

        // Clean user files that MUST be indexed
        harness.dir("Documents")
        harness.file("Documents/QuarterlySummary.pdf", "quarterly-pdf-bytes")

        // Clutter files in a clean folder that MUST be excluded
        harness.file("Documents/partial.crdownload", "in-progress")
        harness.file("Documents/scratch.tmp", "tmp-bytes")
        harness.file("Documents/Thumbs.db", "thumb-cache")
        harness.file("Documents/notes.txt~", "backup")

        // .nomedia folder and deeply nested subfolder that MUST be excluded across all sources
        harness.dir("Pictures/PrivateStickers/NestedPack")
        harness.file("Pictures/PrivateStickers/.nomedia", "")
        harness.file("Pictures/PrivateStickers/sticker01.webp", "webp-data")
        harness.file("Pictures/PrivateStickers/NestedPack/sticker02.png", "png-data")

        // Python virtualenv, Rust Cargo target/, Android/media, and build/node_modules clutter
        harness.dir("Projects/MyVenv/bin")
        harness.file("Projects/MyVenv/pyvenv.cfg", "home = /usr/bin")
        harness.file("Projects/MyVenv/bin/activate.py", "print('venv')")

        harness.dir("Projects/RustTool/target/debug")
        harness.file("Projects/RustTool/Cargo.toml", "[package]\nname=\"demo\"")
        harness.file("Projects/RustTool/target/debug/demo.bin", "elf")

        harness.dir("Projects/WebApp/node_modules/leftpad")
        harness.file("Projects/WebApp/node_modules/leftpad/index.js", "module.exports = {}")

        harness.dir("Android/media/com.whatsapp/WhatsApp Images")
        harness.file("Android/media/com.whatsapp/WhatsApp Images/IMG_001.jpg", "jpg")

        // System .trash-storage and removable/Linux volume trash folders (even if starred)
        harness.dir(".trash-storage")
        val sysTrashed = harness.file(".trash-storage/sys-deleted.pdf", "trashed-pdf").path
        harness.dir(".Trash")
        val linuxTrashed = harness.file(".Trash/linux-deleted.txt", "trashed-txt").path
        harness.dir(".Trashes/501")
        val macTrashed = harness.file(".Trashes/501/mac-deleted.jpg", "trashed-jpg").path
        harness.dir(".Trash-1000/files")
        val fdTrashed = harness.file(".Trash-1000/files/fd-deleted.md", "trashed-md").path

        // Star the trashed items to verify explicit user marks cannot override trash exclusion
        harness.vm.toggleStar(listOf(sysTrashed, linuxTrashed, macTrashed, fdTrashed))
        harness.settle()

        // Turn on "Show hidden files" and actively browse into .nomedia and .trash-storage trees
        harness.vm.toggleHidden()
        harness.vm.navigate(harness.pathOf("Pictures/PrivateStickers"))
        harness.settle()
        harness.vm.navigate(harness.pathOf("Pictures/PrivateStickers/NestedPack"))
        harness.settle()
        harness.vm.navigate(harness.pathOf(".trash-storage"))
        harness.settle()

        // Enable Booklight search and force a full rebuild
        harness.vm.setBooklightSearchEnabled(true)
        harness.settle()
        harness.vm.rebuildBooklightIndex()
        harness.settle()

        val indexedNames = fakeStore.documents.values.map { it.name }.toSet()
        val indexedPaths = fakeStore.documents.values.map { it.targetPath }.toSet()
        assertTrue("Expected QuarterlySummary.pdf to be indexed, got $indexedNames", "QuarterlySummary.pdf" in indexedNames)

        for (forbidden in listOf(
            "PrivateStickers", "NestedPack", ".nomedia", "sticker01.webp", "sticker02.png",
            "MyVenv", "pyvenv.cfg", "activate.py",
            "target", "demo.bin",
            "node_modules", "leftpad", "index.js",
            "Android", "com.whatsapp", "IMG_001.jpg",
            "partial.crdownload", "scratch.tmp", "Thumbs.db", "notes.txt~",
            ".trash-storage", "sys-deleted.pdf", ".Trash", "linux-deleted.txt",
            ".Trashes", "mac-deleted.jpg", ".Trash-1000", "fd-deleted.md",
        )) {
            assertFalse("Expected clutter '$forbidden' to be excluded, got $indexedNames", forbidden in indexedNames)
        }
        assertTrue(
            "No path inside PrivateStickers (.nomedia) may enter AppSearch: $indexedPaths",
            indexedPaths.none { it.contains("PrivateStickers") },
        )
        assertTrue(
            "No trash path may enter AppSearch: $indexedPaths",
            indexedPaths.none { BooklightAppSearch.isTrashPath(it) },
        )

        // Launch guard: BooklightAppSearchSync.resolveIncomingLaunch must reject every trash path even with a valid token
        val secretKey = BooklightAppSearchSync.getOrCreateLaunchSecret(app)
        for (trashedPath in listOf(sysTrashed, linuxTrashed, macTrashed, fdTrashed)) {
            val tid = BooklightAppSearch.documentId(trashedPath, secretKey)
            val ttok = BooklightAppSearch.computeLaunchToken(secretKey, tid, trashedPath)
            app.getSharedPreferences(BooklightAppSearchSync.LEDGER_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(tid, trashedPath)
                .commit()
            val intent = BooklightAppSearchSync.buildLaunchIntent(
                context = app,
                documentId = tid,
                launchToken = ttok,
                localFallbackPath = trashedPath,
                revealInFolder = false,
            )
            assertNull(
                "resolveIncomingLaunch must reject trashed file $trashedPath",
                BooklightAppSearchSync.resolveIncomingLaunch(app, intent),
            )
            assertFalse(
                "isSafeLocalFileOrDirectory must reject trashed file $trashedPath",
                BooklightAppSearchSync.isSafeLocalFileOrDirectory(app, trashedPath),
            )
        }
    }

    @Test
    fun syncFailurePropagatesErrorWithoutReportingSuccessAndRemoveBatchChecksFailureCodes() {
        assertTrue(PlatformAppSearchStore.isBenignRemoveBatchResult(isSuccess = true, failureResultCodes = emptyList()))
        assertFalse(
            "Empty failure list with isSuccess=false must not be treated as benign",
            PlatformAppSearchStore.isBenignRemoveBatchResult(isSuccess = false, failureResultCodes = emptyList()),
        )
        assertTrue(
            PlatformAppSearchStore.isBenignRemoveBatchResult(
                isSuccess = false,
                failureResultCodes = listOf(AppSearchResult.RESULT_NOT_FOUND, AppSearchResult.RESULT_NOT_FOUND),
            ),
        )
        assertFalse(
            PlatformAppSearchStore.isBenignRemoveBatchResult(
                isSuccess = false,
                failureResultCodes = listOf(AppSearchResult.RESULT_NOT_FOUND, AppSearchResult.RESULT_IO_ERROR),
            ),
        )

        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val playCertBytes = BooklightAppSearch.hexToSha256Bytes(BooklightAppSearch.BOOKLIGHT_PLAY_RELEASE_CERT_SHA256)!!
        BooklightAppSearchSync.debugBuildOverride = false
        BooklightAppSearchSync.packageCertDigestsOverride = { _, pkg ->
            if (pkg == BooklightAppSearch.BOOKLIGHT_PACKAGE) listOf(playCertBytes) else emptyList()
        }
        BooklightAppSearchSync.storeFactoryOverride = {
            object : BooklightSearchStore {
                override suspend fun sync(documents: List<BooklightIndexedDocument>, allowedBooklightCerts: List<ByteArray>) = false
                override suspend fun removeByIds(ids: Collection<String>) = false
                override suspend fun clear() = false
            }
        }

        val harness = VmHarness().also { h = it }
        harness.dir("Documents")
        harness.file("Documents/Report.pdf", "pdf")
        harness.settle()

        harness.vm.rebuildBooklightIndex()
        harness.settle()

        assertEquals(0, harness.s.booklightIndexedCount)
        assertTrue(
            "Expected failure toast when AppSearch sync returns false, got ${harness.toasts()}",
            harness.toasts().any { it == app.getString(R.string.toast_booklight_index_failed) },
        )
        assertFalse(
            "Must never show success toast when AppSearch sync fails",
            harness.toasts().any { it.contains("Booklight index updated") },
        )
    }

    @Test
    fun signOutEjectTrashAndHidingSidebarSectionsPruneIndexedItemsImmediately() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val playCertBytes = BooklightAppSearch.hexToSha256Bytes(BooklightAppSearch.BOOKLIGHT_PLAY_RELEASE_CERT_SHA256)!!
        BooklightAppSearchSync.debugBuildOverride = false
        BooklightAppSearchSync.packageCertDigestsOverride = { _, pkg ->
            if (pkg == BooklightAppSearch.BOOKLIGHT_PACKAGE) listOf(playCertBytes) else emptyList()
        }

        val safMount = SafMount("saf1", "Team SAF", "content://com.example.saf/tree/root")
        Settings(app).safMounts = listOf(safMount)
        FileRepository.schemeTestOverrides["onedrive"] = object : FileSystem {
            override fun list(path: String) = when (FsPath.normalize(path)) {
                "onedrive://od1" -> listOf(
                    FileEntry("onedrive://od1/Work", "Work", true),
                    FileEntry("onedrive://od1/Budget.xlsx", "Budget.xlsx", false, size = 100L, modified = 1_000L),
                )
                else -> emptyList()
            }
            override fun stat(path: String) = null
            override fun mkdir(path: String) {}
            override fun createFile(path: String) {}
            override fun delete(path: String) {}
            override fun rename(path: String, newName: String) = path
            override fun openInput(path: String) = ByteArrayInputStream(ByteArray(0))
            override fun openOutput(path: String) = ByteArrayOutputStream()
        }
        FileRepository.schemeTestOverrides["dropbox"] = object : FileSystem {
            override fun list(path: String) = when (FsPath.normalize(path)) {
                "dropbox://db1" -> listOf(
                    FileEntry("dropbox://db1/Archive", "Archive", true),
                    FileEntry("dropbox://db1/Specs.pdf", "Specs.pdf", false, size = 100L, modified = 1_000L),
                )
                else -> emptyList()
            }
            override fun stat(path: String) = null
            override fun mkdir(path: String) {}
            override fun createFile(path: String) {}
            override fun delete(path: String) {}
            override fun rename(path: String, newName: String) = path
            override fun openInput(path: String) = ByteArrayInputStream(ByteArray(0))
            override fun openOutput(path: String) = ByteArrayOutputStream()
        }
        FileRepository.schemeTestOverrides["saf"] = object : FileSystem {
            override fun list(path: String) = when (FsPath.normalize(path)) {
                "saf://saf1" -> listOf(FileEntry("saf://saf1/SlideDeck.pptx", "SlideDeck.pptx", false, size = 100L, modified = 1_000L))
                else -> emptyList()
            }
            override fun stat(path: String) = null
            override fun mkdir(path: String) {}
            override fun createFile(path: String) {}
            override fun delete(path: String) {}
            override fun rename(path: String, newName: String) = path
            override fun openInput(path: String) = ByteArrayInputStream(ByteArray(0))
            override fun openOutput(path: String) = ByteArrayOutputStream()
        }

        OneDriveAccountStore(app).save(
            OneDriveAccount(
                accountId = "od1",
                email = "od@example.com",
                displayName = "OneDrive",
                aliasLabel = "",
                clientId = "client-1",
            ),
            OneDriveTokens("tok", "ref", Long.MAX_VALUE),
        )
        DropboxAccountStore(app).save(
            DropboxAccount(
                accountId = "db1",
                email = "db@example.com",
                displayName = "Dropbox",
                aliasLabel = "",
                appKey = "key-1",
            ),
            DropboxTokens("tok", "ref", Long.MAX_VALUE),
        )
        val harness = VmHarness().also { h = it }
        val localFile = harness.file("Documents/Disposable.txt", "temp-note")
        harness.vm.setBooklightSearchEnabled(true)
        harness.settle()

        // Visit all three remote roots and star/pin items inside them
        harness.navigate("onedrive://od1")
        harness.navigate("dropbox://db1")
        harness.navigate("saf://saf1")
        harness.vm.toggleStar(listOf("onedrive://od1/Budget.xlsx", "dropbox://db1/Specs.pdf", "saf://saf1/SlideDeck.pptx"))
        harness.vm.rebuildBooklightIndex()
        harness.settle()

        val initialNames = fakeStore.documents.values.map { it.name }.toSet()
        assertTrue("Budget.xlsx" in initialNames)
        assertTrue("Specs.pdf" in initialNames)
        assertTrue("SlideDeck.pptx" in initialNames)
        assertTrue("Disposable.txt" in initialNames)

        // 1. Hiding OneDrive sidebar section immediately removes even starred OneDrive items
        harness.vm.setSidebarModuleVisible(SidebarModule.OneDrive, false)
        harness.settle()
        assertFalse(fakeStore.documents.values.any { it.targetPath.startsWith("onedrive://od1") })
        harness.vm.setSidebarModuleVisible(SidebarModule.OneDrive, true)
        harness.settle()
        assertTrue(fakeStore.documents.values.any { it.targetPath == "onedrive://od1/Budget.xlsx" })

        // 2. Signing out of OneDrive & Dropbox removes all indexed items and prunes Dropbox directoryIndex
        harness.vm.signOutOneDrive("od1")
        harness.vm.signOutDropbox("db1")
        harness.settle()
        assertFalse(fakeStore.documents.values.any { it.targetPath.startsWith("onedrive://od1") })
        assertFalse(fakeStore.documents.values.any { it.targetPath.startsWith("dropbox://db1") })
        assertFalse(
            "signOutDropbox must prune directoryIndex under dropbox://db1",
            harness.s.directoryIndex.entriesByPath.keys.any { FsPath.isWithin("dropbox://db1", it) },
        )

        // 3. Ejecting SAF mount immediately removes all SAF items
        harness.vm.eject(Mount(path = "saf://saf1", label = "Team SAF", subtitle = null, key = "saf1", saf = true))
        harness.settle()
        assertFalse(fakeStore.documents.values.any { it.targetPath.startsWith("saf://saf1") })

        // 4. Moving a local file to Trash immediately removes it from AppSearch
        harness.navigate(harness.pathOf("Documents"))
        harness.select("Documents/Disposable.txt")
        harness.vm.requestDelete(permanent = false)
        harness.settle()
        assertFalse(
            "Trashed file must be pruned from AppSearch immediately",
            fakeStore.documents.values.any { it.targetPath == localFile.path },
        )
    }

    @Test
    fun api30HidesBooklightSettingsAndCommandPaletteAndBlocksEnabling() {
        BooklightAppSearchSync.storeFactoryOverride = null
        BooklightAppSearchSync.sdkIntOverride = 30
        assertFalse("Booklight AppSearch must be unsupported on API 30", BooklightAppSearchSync.isSupported())

        val harness = VmHarness().also { h = it }
        harness.vm.setBooklightSearchEnabled(true)
        harness.settle()
        assertFalse(harness.s.booklightSearchEnabled)

        val cmds = paletteCommands(harness.vm, harness.s)
        assertFalse(
            "Command palette must omit Booklight actions on API 30",
            cmds.any { it.name.contains("Booklight", ignoreCase = true) },
        )

        harness.vm.showSettings(SettingsSection.Integrations)
        rule.setContent {
            val s by harness.vm.state.collectAsState()
            WayfinderTheme(false) {
                SettingsDialog(harness.vm, s, SettingsSection.Integrations)
            }
        }
        rule.waitForIdle()
        rule.onAllNodesWithText("Booklight search").assertCountEquals(0)
    }

    @Test
    fun multiWindowStatusStaysConsistentWhenBooklightEnabledInWindowA() {
        val playCertBytes = BooklightAppSearch.hexToSha256Bytes(BooklightAppSearch.BOOKLIGHT_PLAY_RELEASE_CERT_SHA256)!!
        BooklightAppSearchSync.debugBuildOverride = false
        BooklightAppSearchSync.packageCertDigestsOverride = { _, pkg ->
            if (pkg == BooklightAppSearch.BOOKLIGHT_PACKAGE) listOf(playCertBytes) else emptyList()
        }

        val winA = VmHarness().also { h = it }
        val winB = VmHarness()
        try {
            winA.dir("Documents")
            winA.file("Documents/SharedWindowCheck.pdf", "pdf-bytes")
            winA.settle()
            winB.settle()

            winA.vm.setBooklightSearchEnabled(true)
            winA.settle()
            winB.settle()

            assertTrue(winB.s.booklightSearchEnabled)
            assertEquals(winA.s.booklightIndexedCount, winB.s.booklightIndexedCount)
            assertTrue(winB.s.booklightIndexedCount > 0)
            assertEquals(BooklightCertStatus.Trusted, winB.s.booklightCertStatus)
        } finally {
            winB.close()
        }
    }

    @Test
    fun publishDocumentsAndDisableRaceCannotResurrectLedgerOrLaunchSecretAcrossWindows() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val playCertBytes = BooklightAppSearch.hexToSha256Bytes(BooklightAppSearch.BOOKLIGHT_PLAY_RELEASE_CERT_SHA256)!!
        BooklightAppSearchSync.debugBuildOverride = false
        BooklightAppSearchSync.packageCertDigestsOverride = { _, pkg ->
            if (pkg == BooklightAppSearch.BOOKLIGHT_PACKAGE) listOf(playCertBytes) else emptyList()
        }

        val dummyDoc = BooklightIndexedDocument(
            id = "wf_race_doc",
            targetPath = "/storage/emulated/0/Documents/Race.pdf",
            name = "Race.pdf",
            subtitle = "Documents",
            keywords = "pdf",
            snippet = null,
            kind = "Pdf",
            mimeType = "application/pdf",
            isDirectory = false,
            sizeBytes = 12L,
            lastModifiedMillis = 1_000L,
            score = 500,
            launchToken = "b".repeat(64),
            localFallbackPath = "/storage/emulated/0/Documents/Race.pdf",
        )

        runBlocking {
            // 1. Disabled: getOrCreateLaunchSecretIfEnabled and publishDocuments must never create secret or ledger
            Settings(app).booklightSearchEnabled = false
            assertNull(BooklightAppSearchSync.getOrCreateLaunchSecretIfEnabled(app))
            assertNull(BooklightAppSearchSync.currentLaunchSecret(app))
            val (disabledOk, _) = BooklightAppSearchSync.publishDocuments(app, listOf(dummyDoc))
            assertFalse(disabledOk)
            assertNull("publishDocuments while disabled must not write KEY_LAUNCH_SECRET", BooklightAppSearchSync.currentLaunchSecret(app))
            assertTrue("publishDocuments while disabled must not write ledger", BooklightAppSearchSync.readLedger(app).isEmpty())
            assertTrue("publishDocuments while disabled must not touch AppSearch store", fakeStore.documents.isEmpty())

            // 2. Stale secret from before disable/re-enable rotation must be rejected without overwriting rotated secret
            Settings(app).booklightSearchEnabled = true
            val staleSecret = BooklightAppSearchSync.getOrCreateLaunchSecretIfEnabled(app)
            assertNotNull(staleSecret)
            Settings(app).booklightSearchEnabled = false
            BooklightAppSearchSync.disableAndClear(app)
            Settings(app).booklightSearchEnabled = true
            val freshSecret = BooklightAppSearchSync.getOrCreateLaunchSecretIfEnabled(app)
            assertNotNull(freshSecret)
            assertFalse("Re-enabling must rotate launch secret", staleSecret == freshSecret)

            val (staleOk, _) = BooklightAppSearchSync.publishDocuments(app, listOf(dummyDoc), launchSecret = staleSecret)
            assertFalse("Stale pre-disable launchSecret must be rejected", staleOk)
            assertEquals("Fresh launch secret must remain intact", freshSecret, BooklightAppSearchSync.currentLaunchSecret(app))
            assertTrue("Stale sync must not resurrect ledger entries", BooklightAppSearchSync.readLedger(app).isEmpty())
            assertTrue("Stale sync must not resurrect AppSearch documents", fakeStore.documents.isEmpty())

            // 3. Already-cancelled coroutine entering uncontended publishMutex must throw CancellationException without touching disk
            val cancelledJob = Job().apply { cancel() }
            var sawCancellation = false
            try {
                withContext(cancelledJob) {
                    BooklightAppSearchSync.publishDocuments(app, listOf(dummyDoc), launchSecret = freshSecret)
                }
            } catch (_: CancellationException) {
                sawCancellation = true
            }
            assertTrue("Cancelled coroutine must abort inside publishMutex.withLock", sawCancellation)
            assertTrue("Cancelled coroutine must not write ledger", BooklightAppSearchSync.readLedger(app).isEmpty())
            assertTrue("Cancelled coroutine must not write AppSearch store", fakeStore.documents.isEmpty())

            Settings(app).booklightSearchEnabled = false
            BooklightAppSearchSync.disableAndClear(app)
        }

        // 4. Cross-window disable while Window B has an in-flight sync must cancel Window B and leave ledger + secret wiped
        val syncEntered = CompletableDeferred<Unit>()
        val allowSyncFinish = CompletableDeferred<Unit>()
        var blockNextSync = false
        BooklightAppSearchSync.storeFactoryOverride = {
            object : BooklightSearchStore {
                override suspend fun sync(
                    documents: List<BooklightIndexedDocument>,
                    allowedBooklightCerts: List<ByteArray>,
                ): Boolean {
                    if (blockNextSync) {
                        blockNextSync = false
                        syncEntered.complete(Unit)
                        allowSyncFinish.await()
                    }
                    return fakeStore.sync(documents, allowedBooklightCerts)
                }

                override suspend fun removeByIds(ids: Collection<String>): Boolean = fakeStore.removeByIds(ids)
                override suspend fun clear(): Boolean = fakeStore.clear()
            }
        }

        val winA = VmHarness().also { h = it }
        val winB = VmHarness()
        try {
            winA.dir("Documents")
            winA.file("Documents/CrossWindowRace.pdf", "pdf-bytes")
            winA.settle()
            winB.settle()

            winA.vm.setBooklightSearchEnabled(true)
            winA.settle()
            winB.settle()
            assertTrue(winB.s.booklightSearchEnabled)

            // Pause Window B mid-publish, then disable from Window A before releasing Window B
            blockNextSync = true
            winB.vm.rebuildBooklightIndex()
            val deadline = System.currentTimeMillis() + 5_000L
            while (!syncEntered.isCompleted && System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                if (!syncEntered.isCompleted) Thread.sleep(10)
            }
            assertTrue("Window B sync should have reached store.sync()", syncEntered.isCompleted)

            winA.vm.setBooklightSearchEnabled(false)
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            allowSyncFinish.complete(Unit)
            winA.settle()
            winB.settle()

            assertFalse(Settings(app).booklightSearchEnabled)
            assertFalse(winA.s.booklightSearchEnabled)
            assertFalse(winB.s.booklightSearchEnabled)
            assertFalse(winA.s.booklightSyncing)
            assertFalse(winB.s.booklightSyncing)
            assertNull("Disable must wipe KEY_LAUNCH_SECRET even when another window was mid-sync", BooklightAppSearchSync.currentLaunchSecret(app))
            assertTrue("Disable must leave ledger empty", BooklightAppSearchSync.readLedger(app).isEmpty())
            assertTrue("Disable must leave AppSearch store empty", fakeStore.documents.isEmpty())
        } finally {
            allowSyncFinish.complete(Unit)
            winB.close()
        }
    }

    @Test
    fun booklightOpenActivityRejectsLocalizedDocTargetsInsideNoMediaAndTrash() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val docsDir = File(root, "Documents").apply { mkdirs() }
        val noMediaDir = File(root, "Pictures/HiddenPack").apply { mkdirs() }
        val trashDir = File(root, ".trash-storage").apply { mkdirs() }
        val safePdf = File(docsDir, "DocBridgeSafe.pdf").apply { writeText("safe-pdf") }
        val noMediaMarker = File(noMediaDir, ".nomedia").apply { writeText("") }
        val hiddenPdf = File(noMediaDir, "sticker.pdf").apply { writeText("hidden-pdf") }
        val trashedPdf = File(trashDir, "deleted.pdf").apply { writeText("trashed-pdf") }

        try {
            Settings(app).booklightSearchEnabled = true
            val secretKey = BooklightAppSearchSync.getOrCreateLaunchSecret(app)
            val hiddenDocPath = "doc://com.example.docs/Pictures/HiddenPack/sticker.pdf"
            val trashedDocPath = "doc://com.example.docs/.trash-storage/deleted.pdf"
            val safeDocPath = "doc://com.example.docs/Documents/DocBridgeSafe.pdf"

            val hiddenId = BooklightAppSearch.documentId(hiddenDocPath, secretKey)
            val hiddenToken = BooklightAppSearch.computeLaunchToken(secretKey, hiddenId, hiddenDocPath)
            val trashedId = BooklightAppSearch.documentId(trashedDocPath, secretKey)
            val trashedToken = BooklightAppSearch.computeLaunchToken(secretKey, trashedId, trashedDocPath)
            val safeId = BooklightAppSearch.documentId(safeDocPath, secretKey)
            val safeToken = BooklightAppSearch.computeLaunchToken(secretKey, safeId, safeDocPath)

            app.getSharedPreferences(BooklightAppSearchSync.LEDGER_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(hiddenId, hiddenDocPath)
                .putString(trashedId, trashedDocPath)
                .putString(safeId, safeDocPath)
                .commit()

            fun launchAndAwait(id: String, token: String): Intent? {
                val intent = Intent(BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM)
                    .setClass(app, BooklightOpenActivity::class.java)
                    .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_ID, id)
                    .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_TOKEN, token)
                    .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_REVEAL, false)
                return Robolectric.buildActivity(BooklightOpenActivity::class.java, intent).create().use { ctrl ->
                    val act = ctrl.get()
                    val deadline = System.currentTimeMillis() + 5_000L
                    while (!act.isFinishing && System.currentTimeMillis() < deadline) {
                        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                        if (!act.isFinishing) Thread.sleep(10)
                    }
                    assertTrue("BooklightOpenActivity must finish cleanly", act.isFinishing)
                    Shadows.shadowOf(act).nextStartedActivity
                }
            }

            assertNull(
                "Localized doc:// inside .nomedia must neither open a viewer nor forward to MainActivity",
                launchAndAwait(hiddenId, hiddenToken),
            )
            assertNull(
                "Localized doc:// inside .trash-storage must neither open a viewer nor forward to MainActivity",
                launchAndAwait(trashedId, trashedToken),
            )
            val startedSafe = launchAndAwait(safeId, safeToken)
            assertNotNull("Safe localized doc:// regular file must launch directly", startedSafe)
            assertEquals(Intent.ACTION_VIEW, startedSafe!!.action)
            assertEquals("application/pdf", startedSafe.type)
        } finally {
            noMediaMarker.delete()
            hiddenPdf.delete()
            trashedPdf.delete()
            safePdf.delete()
        }
    }

    @Test
    fun multiWindowDebouncedPassiveLoadDoesNotClearActiveSyncIndicatorOfAnotherWindow() {
        val playCertBytes = BooklightAppSearch.hexToSha256Bytes(BooklightAppSearch.BOOKLIGHT_PLAY_RELEASE_CERT_SHA256)!!
        BooklightAppSearchSync.debugBuildOverride = false
        BooklightAppSearchSync.packageCertDigestsOverride = { _, pkg ->
            if (pkg == BooklightAppSearch.BOOKLIGHT_PACKAGE) listOf(playCertBytes) else emptyList()
        }

        val syncEntered = CompletableDeferred<Unit>()
        val allowSyncFinish = CompletableDeferred<Unit>()
        var blockNextSync = false
        BooklightAppSearchSync.storeFactoryOverride = {
            object : BooklightSearchStore {
                override suspend fun sync(
                    documents: List<BooklightIndexedDocument>,
                    allowedBooklightCerts: List<ByteArray>,
                ): Boolean {
                    if (blockNextSync) {
                        blockNextSync = false
                        syncEntered.complete(Unit)
                        allowSyncFinish.await()
                    }
                    return fakeStore.sync(documents, allowedBooklightCerts)
                }

                override suspend fun removeByIds(ids: Collection<String>): Boolean = fakeStore.removeByIds(ids)
                override suspend fun clear(): Boolean = fakeStore.clear()
            }
        }

        val winA = VmHarness().also { h = it }
        val winB = VmHarness()
        try {
            winA.dir("Documents")
            winA.dir("Pictures")
            winA.file("Documents/WindowSyncCheck.pdf", "pdf-bytes")
            winA.settle()
            winB.settle()

            winA.vm.setBooklightSearchEnabled(true)
            winA.settle()
            winB.settle()

            // Start an active sync in Window A and hold it open inside store.sync()
            blockNextSync = true
            winA.vm.rebuildBooklightIndex()
            val deadline = System.currentTimeMillis() + 5_000L
            while (!syncEntered.isCompleted && System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                if (!syncEntered.isCompleted) Thread.sleep(10)
            }
            assertTrue("Window A sync must be actively running", syncEntered.isCompleted)
            assertTrue(SharedUi.booklightStatus.value.syncing)
            assertTrue(winA.s.booklightSyncing)
            assertTrue(winB.s.booklightSyncing)

            // Trigger a debounced passive load in Window B (navigating to Pictures)
            winB.vm.navigate(winB.pathOf("Pictures"))
            val navDeadline = System.currentTimeMillis() + 3_000L
            while (winB.s.active.path != winB.pathOf("Pictures") && System.currentTimeMillis() < navDeadline) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                if (winB.s.active.path != winB.pathOf("Pictures")) Thread.sleep(10)
            }
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

            assertTrue(
                "Window B debounced passive load must not clear Window A's active syncing flag",
                SharedUi.booklightStatus.value.syncing,
            )
            assertTrue(
                "Window A must still report booklightSyncing=true while its sync is active",
                winA.s.booklightSyncing,
            )

            allowSyncFinish.complete(Unit)
            winA.settle()
            winB.settle()
            assertFalse(SharedUi.booklightStatus.value.syncing)
            assertFalse(winA.s.booklightSyncing)
            assertFalse(winB.s.booklightSyncing)
        } finally {
            allowSyncFinish.complete(Unit)
            winB.close()
        }
    }

    private fun installFakePackageCert(
        app: android.app.Application,
        pkgName: String,
        rawCertBytes: ByteArray,
        historyCertBytes: List<ByteArray> = listOf(rawCertBytes),
    ) {
        val currentSig = Signature(rawCertBytes)
        val historySigs = historyCertBytes.map { Signature(it) }.toTypedArray()
        val info = SigningInfo().also {
            Shadows.shadowOf(it).setSignatures(arrayOf(currentSig))
            Shadows.shadowOf(it).setPastSigningCertificates(historySigs)
        }
        val pkgInfo = PackageInfo().apply {
            packageName = pkgName
            signingInfo = info
        }
        Shadows.shadowOf(app.packageManager).installPackage(pkgInfo)
    }
}
