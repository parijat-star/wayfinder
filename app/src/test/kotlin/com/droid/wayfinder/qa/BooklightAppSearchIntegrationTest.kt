// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.os.Environment
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.BooklightAppSearchSync
import com.droid.wayfinder.InMemoryBooklightSearchStore
import com.droid.wayfinder.IntentGuard
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.PlatformAppSearchStore
import com.droid.wayfinder.R
import com.droid.wayfinder.data.BooklightAppSearch
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileRepository
import com.droid.wayfinder.data.FileSystem
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.SafMount
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.SettingsSection
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.SettingsDialog
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.UiEvent
import com.droid.wayfinder.ui.theme.WayfinderTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        BooklightAppSearchSync.clearLedger(app)
        fakeStore = InMemoryBooklightSearchStore()
        BooklightAppSearchSync.storeFactoryOverride = { fakeStore }
        SharedUi.init(app)
        SharedUi.setBooklightSearchEnabled(false)
    }

    @After
    fun tearDown() {
        h?.close()
        h = null
        FileRepository.schemeTestOverrides.clear()
        BooklightAppSearchSync.storeFactoryOverride = null
        MainActivity.hasAccessOverride = null
        val app = ApplicationProvider.getApplicationContext<Context>()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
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
    fun enablingBooklightSearchPairsCertificateIndexesFilesAndRoutesTapIntents() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val rawCert = "booklight-test-signing-cert-v1".toByteArray()
        val expectedSha256 = MessageDigest.getInstance("SHA-256").digest(rawCert)
        installFakeBooklightPackage(app, rawCert)

        val harness = VmHarness().also { h = it }
        harness.until(what = "initial directoryIndex scan") { !harness.s.directoryIndexing }
        harness.dir("Documents")
        harness.file("Documents/TaxReturn2026.pdf", "pdf-bytes")
        harness.file("Documents/roadmap.md", "Launch Googlebook Spotlight search")
        harness.settle()

        // Default is opt-in false; nothing indexed yet
        assertFalse(harness.s.booklightSearchEnabled)
        assertTrue(fakeStore.documents.isEmpty())

        // Enable Booklight search -> pairs installed Booklight cert & indexes files/folders
        harness.vm.setBooklightSearchEnabled(true)
        harness.settle()

        assertTrue(harness.s.booklightSearchEnabled)
        assertTrue(Settings(app).booklightSearchEnabled)
        assertTrue("Expected indexed documents in store", fakeStore.documents.isNotEmpty())
        assertEquals(1, fakeStore.allowedCerts.size)
        assertTrue(fakeStore.allowedCerts.single().contentEquals(expectedSha256))

        val taxDoc = fakeStore.documents.values.firstOrNull { it.name == "TaxReturn2026.pdf" }
        assertNotNull(
            "Expected TaxReturn2026.pdf in AppSearch index, got: ${fakeStore.documents.values.map { it.name }}",
            taxDoc,
        )
        val roadmapDoc = fakeStore.documents.values.firstOrNull { it.name == "roadmap.md" }
        assertNotNull("Expected roadmap.md in AppSearch index", roadmapDoc)
        assertEquals("Launch Googlebook Spotlight search", roadmapDoc!!.snippet)

        // Simulate Booklight launching MainActivity.routeNewIntent on user Enter (reveal in Wayfinder)
        val openIntent = BooklightAppSearchSync.buildLaunchIntent(
            context = app,
            documentId = taxDoc!!.id,
            launchToken = taxDoc.launchToken,
            revealInFolder = true,
        )
        assertTrue(MainActivity.routeNewIntent(app, openIntent, harness.vm))
        harness.settle()

        assertEquals(harness.pathOf("Documents"), harness.s.active.path)
        assertEquals(setOf(harness.pathOf("Documents/TaxReturn2026.pdf")), harness.s.active.selection)

        // Simulate Booklight 2.0 XML scope search intent ("wf roadmap")
        val searchIntent = Intent(BooklightAppSearch.ACTION_BOOKLIGHT_SEARCH)
            .setClass(app, MainActivity::class.java)
            .putExtra(BooklightAppSearch.EXTRA_BOOKLIGHT_QUERY, "roadmap")
        assertTrue(MainActivity.routeNewIntent(app, searchIntent, harness.vm))
        harness.settle()
        assertEquals("roadmap", harness.s.active.query)

        // Disabling Booklight search wipes the AppSearch store and private ledger
        harness.vm.setBooklightSearchEnabled(false)
        harness.settle()
        assertFalse(harness.s.booklightSearchEnabled)
        assertTrue(fakeStore.documents.isEmpty())
    }

    @Test
    fun manifestDeclaresBooklightQueriesVisibilityAndValidBooklightCommandsXml() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val appInfo = ctx.packageManager.getApplicationInfo(ctx.packageName, PackageManager.GET_META_DATA)
        val resId = appInfo.metaData?.getInt("com.meridian11.books.booklight.commands", 0) ?: 0
        assertEquals(R.xml.booklight_commands, resId)

        val tags = ArrayList<String>()
        ctx.resources.getXml(resId).use { parser ->
            var ev = parser.eventType
            while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (ev == org.xmlpull.v1.XmlPullParser.START_TAG) {
                    tags += parser.name
                }
                ev = parser.next()
            }
        }
        assertTrue(tags.contains("booklight"))
        assertTrue(tags.contains("scope"))
        assertTrue(tags.contains("command"))
        assertTrue(tags.contains("open"))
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
        val secretKey = IntentGuard.token(app)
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
        val secretKey = IntentGuard.token(app)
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
        val secretKey = IntentGuard.token(app)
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

        val secretKey = IntentGuard.token(app)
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

        val secretKey = IntentGuard.token(app)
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

        // 3. Direct open (reveal=false) on media file via MainActivity hands off synchronously to BooklightOpenActivity,
        //    which asynchronously resolves & launches ACTION_VIEW and finishes invisibly
        com.droid.wayfinder.data.LocalUriResolver.mediaScannerOverride = { _, _, _ -> null }
        try {
            val openPhotoOnMain = Intent(BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM)
                .setClass(app, MainActivity::class.java)
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_ID, photoId)
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_TOKEN, photoToken)
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_REVEAL, false)
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_LOCAL_PATH, photoFile.path)
            val handoffIntent = Robolectric.buildActivity(MainActivity::class.java, openPhotoOnMain).create().use { mainCtrl ->
                assertTrue("MainActivity must finish immediately on media handoff", mainCtrl.get().isFinishing)
                val next = Shadows.shadowOf(mainCtrl.get()).nextStartedActivity
                assertNotNull(next)
                assertEquals(com.droid.wayfinder.BooklightOpenActivity::class.java.name, next!!.component?.className)
                next
            }
            Robolectric.buildActivity(com.droid.wayfinder.BooklightOpenActivity::class.java, handoffIntent).create().use { trCtrl ->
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

        // 4. Folder, APK, and reveal=true forward signed browser intents to MainActivity
        for ((id, token, path, reveal) in listOf(
            listOf(folderId, folderToken, docsDir.path, "false"),
            listOf(apkId, apkToken, apkFile.path, "false"),
            listOf(pdfId, pdfToken, pdfFile.path, "true"),
        )) {
            val i = Intent(BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM)
                .setClass(app, com.droid.wayfinder.BooklightOpenActivity::class.java)
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_ID, id)
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_TOKEN, token)
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_REVEAL, reveal.toBoolean())
                .putExtra(BooklightAppSearch.EXTRA_APPSEARCH_LOCAL_PATH, path)
            Robolectric.buildActivity(com.droid.wayfinder.BooklightOpenActivity::class.java, i).create().use { ctrl ->
                assertTrue(ctrl.get().isFinishing)
                val forwarded = Shadows.shadowOf(ctrl.get()).nextStartedActivity
                assertNotNull(forwarded)
                assertEquals(MainActivity::class.java.name, forwarded!!.component?.className)
                val verified = IntentGuard.sanitize(app, forwarded)
                assertEquals(path, verified.getStringExtra(BrowserViewModel.EXTRA_PATH))
                assertTrue(verified.getBooleanExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, false))
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun installFakeBooklightPackage(app: android.app.Application, rawCertBytes: ByteArray) {
        val sig = Signature(rawCertBytes)
        val pkgInfo = PackageInfo().apply {
            packageName = BooklightAppSearch.BOOKLIGHT_PACKAGE
            signatures = arrayOf(sig)
            signingInfo = Shadows.shadowOf(app.packageManager).let {
                runCatching {
                    val ctor = SigningInfo::class.java.getDeclaredConstructor()
                    ctor.isAccessible = true
                    ctor.newInstance()
                }.getOrNull()
            }
        }
        Shadows.shadowOf(app.packageManager).installPackage(pkgInfo)
    }
}
