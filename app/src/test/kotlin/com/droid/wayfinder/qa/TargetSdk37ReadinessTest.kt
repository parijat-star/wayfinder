// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.Settings as AndroidSettings
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.R
import com.droid.wayfinder.data.ConnectConfig
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.LocalNetworkAccess
import com.droid.wayfinder.data.LocalNetworkBlockedException
import com.droid.wayfinder.data.Marks
import com.droid.wayfinder.data.Protocol
import com.droid.wayfinder.data.RemoteFileSystem
import com.droid.wayfinder.data.SavedServer
import com.droid.wayfinder.data.ServerStore
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.ShortcutWidgetConfig
import com.droid.wayfinder.data.SmbCred
import com.droid.wayfinder.data.WidgetCollection
import com.droid.wayfinder.data.WidgetConfig
import com.droid.wayfinder.data.WidgetViewMode
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.Dialog
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.UiEvent
import com.droid.wayfinder.ui.theme.WayfinderTheme
import com.droid.wayfinder.widget.CollectionWidgetItemsLoader
import com.droid.wayfinder.widget.CollectionWidgetProvider
import com.droid.wayfinder.widget.CollectionWidgetStore
import com.droid.wayfinder.widget.ShortcutWidgetProvider
import com.droid.wayfinder.widget.ShortcutWidgetStore
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.Executor

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h860dp-land-xhdpi")
class TargetSdk37ReadinessTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var h: VmHarness? = null

    private fun findLocalLanIpv4(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList().asSequence() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .firstOrNull { LocalNetworkAccess.isLocalNetworkHost(it) }
    }.getOrNull()

    private fun unusedLocalPort(): Int = ServerSocket(0).use { it.localPort }

    @Before
    fun setUp() {
        MainActivity.hasAccessOverride = { true }
        CollectionWidgetItemsLoader.hasStorageAccessOverride = { true }
        CollectionWidgetProvider.updateExecutorOverride = Executor { it.run() }
        ShortcutWidgetProvider.updateExecutorOverride = Executor { it.run() }
        BrowserViewModel.testConnectionFsFactoryOverride = null
        BrowserViewModel.remoteFsBySchemeOverride = null
        LocalNetworkAccess.hasPermissionOverride = null
        val app = ApplicationProvider.getApplicationContext<Context>()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("servers", Context.MODE_PRIVATE).edit().clear().commit()
        SharedUi.init(app)
    }

    @After
    fun tearDown() {
        BrowserViewModel.testConnectionFsFactoryOverride = null
        BrowserViewModel.remoteFsBySchemeOverride = null
        LocalNetworkAccess.hasPermissionOverride = null
        MainActivity.hasAccessOverride = null
        CollectionWidgetItemsLoader.hasStorageAccessOverride = null
        CollectionWidgetProvider.updateExecutorOverride = null
        ShortcutWidgetProvider.updateExecutorOverride = null
        h?.close()
        val app = ApplicationProvider.getApplicationContext<Context>()
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("servers", Context.MODE_PRIVATE).edit().clear().commit()
        SharedUi.init(app)
    }

    @Test
    fun targetSdkIs37AndColdLaunchPerformsZeroNsdDiscoveryOrPromptsWhenLocalNetworkUngranted() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertEquals(
            "App manifest/Gradle targetSdkVersion must be bumped to Android 17 (API 37)",
            37,
            app.applicationInfo.targetSdkVersion,
        )

        LocalNetworkAccess.hasPermissionOverride = { false }
        val harness = VmHarness().also { h = it }
        val vm = harness.vm

        assertTrue(harness.s.sidebarVisibility.networkAndCloud)
        assertFalse("Cold launch must not start NSD discovery without ACCESS_LOCAL_NETWORK", vm.isNetworkDiscoveryRunning)
        assertFalse(harness.s.localNetworkPermissionGranted)
        assertNull("Cold launch on Recents must not pop any permission rationale dialog", harness.s.dialog)
        assertFalse(
            "Cold launch must not request ACCESS_LOCAL_NETWORK runtime permission automatically",
            harness.events.any { it is UiEvent.RequestLocalNetworkPermission },
        )
    }

    @Test
    fun reopeningPersistedLanSmbTabRendersInlinePromptAndReloadsOnPermissionGrant() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        var localNetGranted = false
        LocalNetworkAccess.hasPermissionOverride = { localNetGranted }
        val lanHost = findLocalLanIpv4() ?: "192.168.1.50"
        val closedPort = unusedLocalPort()
        val persistedSmbPath = "smb://$lanHost:$closedPort/media"

        // Save an SMB LAN mount and a persisted smb:// tab prior to reopening Wayfinder.
        ServerStore(app).save(
            SavedServer(
                key = "$lanHost:$closedPort",
                user = "alex",
                domain = "",
                hasPassword = false,
                protocol = Protocol.SMB,
                host = lanHost,
                port = closedPort,
                path = "media",
                alias = "Home NAS",
                guest = true,
                mounted = true,
            ),
            SmbCred("", "", ""),
            remember = true,
        )
        Settings(app).apply {
            tabs = listOf(persistedSmbPath)
            activeTab = 0
        }

        val harness = VmHarness().also { h = it }
        val vm = harness.vm

        // Must NOT pop a modal dialog on startup; instead the tab state itself carries requiresLocalNetwork.
        assertNull("Reopening a persisted smb:// tab must not pop a startup modal dialog", harness.s.dialog)
        assertFalse(vm.isNetworkDiscoveryRunning)
        assertEquals(persistedSmbPath, harness.s.active.path)
        assertNotNull(harness.s.active.error)
        assertTrue(harness.s.active.error!!.requiresLocalNetwork)

        rule.setContent {
            WayfinderTheme {
                AppRoot(vm)
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText(app.getString(R.string.local_network_needed_title)).assertIsDisplayed()
        rule.onNodeWithText(app.getString(R.string.action_allow_local_network)).assertIsDisplayed().performClick()
        rule.waitForIdle()

        assertTrue(
            "Clicking inline 'Allow access' must emit RequestLocalNetworkPermission",
            harness.events.any { it is UiEvent.RequestLocalNetworkPermission },
        )

        // Simulate user granting ACCESS_LOCAL_NETWORK in the system permission dialog.
        localNetGranted = true
        rule.runOnIdle {
            vm.onLocalNetworkPermissionResult(granted = true)
        }
        if (lanHost != "192.168.1.50") {
            harness.settle()
        } else {
            rule.waitForIdle()
        }

        assertTrue(harness.s.localNetworkPermissionGranted)
        assertTrue("Granting ACCESS_LOCAL_NETWORK starts passive LAN discovery when Network & cloud is visible", vm.isNetworkDiscoveryRunning)
        assertFalse(
            "Tab must automatically reload and clear the local-network gate once permission is granted",
            harness.s.active.error?.requiresLocalNetwork == true,
        )
    }

    @Test
    fun permanentDenialSwitchesInlineTabCtaToOpenAppSettingsAndRecoversOnResume() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        var localNetGranted = false
        LocalNetworkAccess.hasPermissionOverride = { localNetGranted }
        val lanHost = findLocalLanIpv4()

        val lanDavServer = MockWebServer()
        lanDavServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(207)
                    .setHeader("Content-Type", "application/xml; charset=utf-8")
                    .setBody(
                        """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:">
                        <d:response><d:href>/DCIM/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                        <d:response><d:href>/DCIM/IMG_0001.JPG</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>1024</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                        </d:multistatus>""",
                    )
        }
        lanDavServer.start(InetAddress.getByName("0.0.0.0"), 0)
        try {
            val targetHost = lanHost ?: "192.168.1.20"
            val lanPath = "dav://$targetHost:${lanDavServer.port}/DCIM"
            ServerStore(app).save(
                SavedServer(
                    key = "dav://$targetHost:${lanDavServer.port}",
                    user = "",
                    domain = "",
                    hasPassword = false,
                    protocol = Protocol.DAV,
                    host = targetHost,
                    port = lanDavServer.port,
                    path = "DCIM",
                    guest = true,
                ),
                SmbCred("", ""),
                remember = false,
            )

            val harness = VmHarness().also { h = it }
            val vm = harness.vm
            harness.navigate(lanPath)
            assertTrue(harness.s.active.error?.requiresLocalNetwork == true)

            vm.onLocalNetworkPermissionResult(granted = false, permanentlyDenied = true)
            assertTrue(harness.s.localNetworkPermissionPermanentlyDenied)

            rule.setContent {
                WayfinderTheme {
                    AppRoot(vm)
                }
            }
            rule.waitForIdle()

            rule.onNodeWithText(app.getString(R.string.action_open_app_settings)).assertIsDisplayed().performClick()
            rule.waitForIdle()

            assertTrue(harness.events.any { it is UiEvent.OpenAppDetailsSettings })
            val settingsIntent = shadowOf(rule.activity).nextStartedActivity
            assertNotNull("Expected ACTION_APPLICATION_DETAILS_SETTINGS intent", settingsIntent)
            assertEquals(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, settingsIntent.action)
            assertEquals("package:${app.packageName}", settingsIntent.dataString)

            // Simulate user enabling Local network in Android Settings and returning to Wayfinder (ON_RESUME -> refreshAll).
            localNetGranted = true
            rule.runOnIdle {
                vm.refreshAll()
            }
            if (lanHost != null) {
                harness.settle()
                assertNull(harness.s.active.error)
                assertEquals(listOf("IMG_0001.JPG"), harness.names())
            } else {
                rule.waitForIdle()
            }

            assertTrue(harness.s.localNetworkPermissionGranted)
            assertFalse(harness.s.localNetworkPermissionPermanentlyDenied)
            assertTrue(vm.isNetworkDiscoveryRunning)
        } finally {
            runCatching { lanDavServer.shutdown() }
        }
    }

    @Test
    fun networkRootRescanAndTreeExpandShowRationaleWhileLoopbackWebDavWorksWithoutPermission() {
        var localNetGranted = false
        LocalNetworkAccess.hasPermissionOverride = { localNetGranted }

        val davServer = MockWebServer()
        davServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(207)
                    .setHeader("Content-Type", "application/xml; charset=utf-8")
                    .setBody(
                        """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:">
                        <d:response><d:href>/dav/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                        <d:response><d:href>/dav/report.pdf</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>42</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                        </d:multistatus>""",
                    )
        }
        davServer.start()
        try {
            val harness = VmHarness().also { h = it }
            val vm = harness.vm

            // 1. Navigating to smb:// without permission does not auto-fire OS prompt; clicking Rescan shows rationale dialog.
            harness.navigate(FsPath.SMB_ROOT)
            assertNull(harness.s.dialog)
            assertFalse(harness.events.any { it is UiEvent.RequestLocalNetworkPermission })

            vm.refresh()
            assertEquals(Dialog.LocalNetworkPermission(forDiscovery = true), harness.s.dialog)
            vm.confirmLocalNetworkRationale()
            assertNull(harness.s.dialog)
            assertTrue(harness.events.any { it is UiEvent.RequestLocalNetworkPermission })

            // 2. Test connection to a LAN SMB host fails fast without waiting on a socket timeout when denied.
            val lanTestResult = runBlocking { vm.testConnection(ConnectConfig(Protocol.SMB, "192.168.1.50")) }
            assertTrue(lanTestResult.isFailure)

            // 3. Loopback / non-LAN WebDAV works cleanly even when ACCESS_LOCAL_NETWORK is denied.
            val app = ApplicationProvider.getApplicationContext<Application>()
            ServerStore(app).save(
                SavedServer(
                    key = "dav://127.0.0.1:${davServer.port}",
                    user = "",
                    domain = "",
                    hasPassword = false,
                    protocol = Protocol.DAV,
                    host = "127.0.0.1",
                    port = davServer.port,
                    path = "dav",
                    guest = true,
                ),
                SmbCred("", ""),
                remember = false,
            )
            harness.navigate("dav://127.0.0.1:${davServer.port}/dav")
            assertNull(harness.s.active.error)
            assertEquals(listOf("report.pdf"), harness.names())
        } finally {
            runCatching { davServer.shutdown() }
        }
    }

    @Test
    fun widgetsFallBackToZeroBitmapRemoteViewsWhenAndroid17ThrowsBitmapMemoryIllegalArgumentException() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val workDir = File(root, "TargetSdk37WidgetBitmapTest").apply { mkdirs() }
        val photo = File(workDir, "poster.png")
        Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF336699.toInt())
            FileOutputStream(photo).use { out -> compress(Bitmap.CompressFormat.PNG, 100, out) }
            recycle()
        }

        try {
            val mgr = AppWidgetManager.getInstance(app)
            val shadowMgr = shadowOf(mgr)

            // 1. CollectionWidgetProvider fallback on Android 17 IllegalArgumentException
            val collectionWidgetId = shadowMgr.createWidget(CollectionWidgetProvider::class.java, R.layout.widget_collection)
            CollectionWidgetStore(app).save(collectionWidgetId, WidgetConfig(WidgetCollection.Starred, WidgetViewMode.Grid))
            Settings(app).marks = Marks(starred = setOf(photo.path)).serialize()

            var collectionCalls = 0
            CollectionWidgetProvider.updateWidget(app, mgr, collectionWidgetId) { m, id, rv ->
                collectionCalls++
                if (collectionCalls == 1) {
                    throw IllegalArgumentException("RemoteViews for widget update exceeds maximum bitmap memory usage (used: 18000000, max: 12441600)")
                }
                m.updateAppWidget(id, rv)
            }
            assertEquals("CollectionWidgetProvider must retry once with allowBitmaps = false", 2, collectionCalls)
            val collectionRendered = shadowMgr.getViewFor(collectionWidgetId)
            assertEquals("1", collectionRendered.findViewById<TextView>(R.id.widget_collection_count).text.toString())

            // 2. ShortcutWidgetProvider fallback on Android 17 IllegalArgumentException
            val shortcutWidgetId = shadowMgr.createWidget(ShortcutWidgetProvider::class.java, R.layout.widget_shortcut)
            ShortcutWidgetStore(app).save(shortcutWidgetId, ShortcutWidgetConfig(photo.path, "Poster", isDir = false))

            var shortcutCalls = 0
            ShortcutWidgetProvider.updateWidget(app, mgr, shortcutWidgetId) { m, id, rv ->
                shortcutCalls++
                if (shortcutCalls == 1) {
                    throw IllegalArgumentException("RemoteViews for widget update exceeds maximum bitmap memory usage")
                }
                m.updateAppWidget(id, rv)
            }
            assertEquals("ShortcutWidgetProvider must retry once with thumbnail = null", 2, shortcutCalls)
            val shortcutRendered = shadowMgr.getViewFor(shortcutWidgetId)
            assertEquals("Poster", shortcutRendered.findViewById<TextView>(R.id.widget_shortcut_label).text.toString())
            assertEquals(View.GONE, shortcutRendered.findViewById<ImageView>(R.id.widget_shortcut_thumb).visibility)
            assertEquals(View.VISIBLE, shortcutRendered.findViewById<ImageView>(R.id.widget_shortcut_icon).visibility)

            // 3. Unrelated IllegalArgumentException bugs must NOT be masked as bitmap-memory overflows
            assertTrue(
                CollectionWidgetProvider.isRemoteViewsPayloadOrMemoryExceeded(
                    IllegalArgumentException("RemoteViews for widget update exceeds maximum bitmap memory usage"),
                ),
            )
            assertFalse(
                CollectionWidgetProvider.isRemoteViewsPayloadOrMemoryExceeded(
                    IllegalArgumentException("Invalid view id -1"),
                ),
            )
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun revokingLocalNetworkPermissionStopsRunningDiscoveryAndHandlesSplitHorizonRuntimeEperm() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        var localNetGranted = true
        LocalNetworkAccess.hasPermissionOverride = { localNetGranted }

        val splitHorizonRoot = "dav://nas.home.example.com/share"
        val splitHorizonFs = object : RemoteFileSystem {
            override fun list(path: String): List<FileEntry> {
                if (!localNetGranted) {
                    throw SocketException("socket failed: EPERM (Operation not permitted)")
                }
                return listOf(
                    FileEntry(
                        path = "$splitHorizonRoot/notes.txt",
                        name = "notes.txt",
                        isDir = false,
                        size = 128L,
                        modified = 1_700_000_000_000L,
                    ),
                )
            }

            override fun stat(path: String): FileEntry? {
                if (!localNetGranted) {
                    throw SocketException("socket failed: EPERM (Operation not permitted)")
                }
                return null
            }

            override fun mkdir(path: String) {
                if (!localNetGranted) {
                    throw SocketException("socket failed: EPERM (Operation not permitted)")
                }
            }

            override fun createFile(path: String) = mkdir(path)
            override fun delete(path: String) = mkdir(path)
            override fun rename(path: String, newName: String): String {
                mkdir(path)
                return "$splitHorizonRoot/$newName"
            }
            override fun openInput(path: String): InputStream = throw UnsupportedOperationException()
            override fun openOutput(path: String): OutputStream = throw UnsupportedOperationException()
            override fun disconnect(key: String) {}
        }
        BrowserViewModel.testConnectionFsFactoryOverride = { _, _ -> splitHorizonFs }
        BrowserViewModel.remoteFsBySchemeOverride = mapOf("dav" to splitHorizonFs)

        val harness = VmHarness().also { h = it }
        val vm = harness.vm

        assertTrue("Discovery starts when ACCESS_LOCAL_NETWORK is initially granted", vm.isNetworkDiscoveryRunning)
        harness.navigate(splitHorizonRoot)
        assertEquals(listOf("notes.txt"), harness.names())

        // 1. User backgrounds Wayfinder, revokes ACCESS_LOCAL_NETWORK in Settings, and returns (refreshAll).
        localNetGranted = false
        vm.refreshAll()
        harness.settle()

        assertFalse("refreshAll must stop an already-running NetworkDiscovery when permission is revoked", vm.isNetworkDiscoveryRunning)
        assertFalse(harness.s.localNetworkPermissionGranted)
        assertTrue(
            "Split-horizon LAN tab must surface inline local-network prompt on runtime EPERM",
            harness.s.active.error?.requiresLocalNetwork == true,
        )

        // 2. testConnection() on a split-horizon DNS host catches runtime EPERM and returns LocalNetworkBlockedException.
        val testRes = runBlocking { vm.testConnection(ConnectConfig(Protocol.DAV, "nas.home.example.com", path = "share")) }
        assertTrue(testRes.isFailure)
        assertTrue(
            "Expected LocalNetworkBlockedException on split-horizon EPERM, got ${testRes.exceptionOrNull()}",
            testRes.exceptionOrNull() is LocalNetworkBlockedException,
        )
        assertEquals(app.getString(R.string.local_network_tab_body), testRes.exceptionOrNull()?.message)

        // 3. Re-grant permission, reload split-horizon tab, then revoke mid-session and trigger folder search & createItem.
        localNetGranted = true
        vm.onLocalNetworkPermissionResult(granted = true)
        harness.settle()
        assertTrue(vm.isNetworkDiscoveryRunning)
        assertNull(harness.s.active.error)
        assertEquals(listOf("notes.txt"), harness.names())

        localNetGranted = false
        vm.setQuery("notes")
        harness.settle()
        assertFalse(harness.s.localNetworkPermissionGranted)
        assertFalse(harness.s.active.searching)
        assertNull(harness.s.active.searchResults)
        assertTrue(
            "Remote folder search hitting EPERM after permission revocation must transition tab to local-network prompt",
            harness.s.active.error?.requiresLocalNetwork == true,
        )

        // Re-grant, load tab, then revoke and run a non-listing file operation (createItem / mkdir).
        localNetGranted = true
        vm.setQuery("")
        vm.onLocalNetworkPermissionResult(granted = true)
        harness.settle()
        assertEquals(listOf("notes.txt"), harness.names())

        localNetGranted = false
        vm.createItem("NewFolder", folder = true)
        harness.settle()
        assertFalse(harness.s.localNetworkPermissionGranted)
        assertFalse(vm.isNetworkDiscoveryRunning)
        assertTrue(
            "Non-listing file operation hitting EPERM must transition open LAN tab to local-network prompt",
            harness.s.active.error?.requiresLocalNetwork == true,
        )
    }

    class SecurityDenyingContentProvider : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
        override fun getType(uri: Uri): String = "text/plain"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            throw SecurityException("Permission denied reading external provider URI")
        }
    }

    @Test
    fun localOperationSecurityFailureWithRemoteSecondaryOrClipboardAndPublicFtp550NeverMisclassifyAsLocalNetworkBlock() {
        LocalNetworkAccess.hasPermissionOverride = { false }

        val publicFtpRoot = "ftp://ftp.example.org/pub"
        val publicFtpFs = object : RemoteFileSystem {
            override fun list(path: String): List<FileEntry> {
                if (path.endsWith("/restricted")) {
                    throw IOException("Couldn't list /pub/restricted: 550 Permission denied")
                }
                return listOf(
                    FileEntry("$publicFtpRoot/readme.txt", "readme.txt", isDir = false, size = 64L, modified = 1_700_000_000_000L),
                    FileEntry("$publicFtpRoot/restricted", "restricted", isDir = true, size = 0L, modified = 1_700_000_000_000L),
                )
            }

            override fun stat(path: String): FileEntry? = null
            override fun mkdir(path: String) {
                throw IOException("Couldn't create folder: 550 Permission denied")
            }
            override fun createFile(path: String) = mkdir(path)
            override fun delete(path: String) = mkdir(path)
            override fun rename(path: String, newName: String): String {
                mkdir(path)
                return "$publicFtpRoot/$newName"
            }
            override fun openInput(path: String): InputStream = throw UnsupportedOperationException()
            override fun openOutput(path: String): OutputStream = throw UnsupportedOperationException()
            override fun disconnect(key: String) {}
        }
        BrowserViewModel.testConnectionFsFactoryOverride = { _, _ -> publicFtpFs }
        BrowserViewModel.remoteFsBySchemeOverride = mapOf("ftp" to publicFtpFs)
        Robolectric.buildContentProvider(SecurityDenyingContentProvider::class.java).create("com.other.denied.provider")

        val harness = VmHarness().also { h = it }
        val vm = harness.vm

        // 1. Public FTP server returning protocol-level "550 Permission denied" (plain IOException) must NOT be misclassified.
        val ftpTestRes = runBlocking { vm.testConnection(ConnectConfig(Protocol.FTP, "ftp.example.org", path = "pub/restricted")) }
        assertTrue(ftpTestRes.isFailure)
        assertFalse(
            "Protocol-level FTP 550 Permission denied must not be classified as LocalNetworkBlockedException",
            ftpTestRes.exceptionOrNull() is LocalNetworkBlockedException,
        )
        assertTrue(ftpTestRes.exceptionOrNull()?.message.orEmpty().contains("550 Permission denied"))

        harness.navigate(publicFtpRoot)
        assertEquals(listOf("restricted", "readme.txt"), harness.names())

        vm.setQuery("secret")
        harness.settle()
        assertNull("FTP 550 in subfolder during search must not block public tab on local network", harness.s.active.error)

        vm.setQuery("")
        harness.settle()
        vm.createItem("forbidden", folder = true)
        harness.settle()
        assertNull("FTP 550 on mkdir must not open Dialog.LocalNetworkPermission", harness.s.dialog)
        assertFalse(harness.s.active.error?.requiresLocalNetwork == true)

        // 2. Open dual-pane with remote secondary tab AND remote clipboard item, then run a purely local launchOp
        // that throws SecurityException("Permission denied..."): must NOT blame the remote secondary/clipboard path.
        val localDir = harness.dir("LocalOnlyWork")
        harness.navigate(localDir.path)
        vm.toggleDualPane()
        harness.settle()
        vm.activatePane(right = true)
        harness.navigate(publicFtpRoot)
        vm.setSelection(setOf("$publicFtpRoot/readme.txt"))
        vm.copy()
        assertEquals(listOf("$publicFtpRoot/readme.txt"), harness.s.clipboard?.paths)

        vm.activatePane(right = false)
        assertEquals(localDir.path, harness.s.active.path)
        assertEquals(publicFtpRoot, harness.s.secondary?.path)

        harness.events.clear()
        vm.importUris(listOf(Uri.parse("content://com.other.denied.provider/doc.txt")), localDir.path)
        harness.settle()

        assertNull(
            "Purely local launchOp throwing SecurityException must not open Dialog.LocalNetworkPermission via secondary/clipboard remote paths",
            harness.s.dialog,
        )
        val toasts = harness.events.filterIsInstance<UiEvent.Toast>().map { it.message }
        assertTrue(
            "Expected actual local SecurityException toast, got $toasts",
            toasts.any { it.contains("Permission denied reading external provider URI") },
        )
    }
}
