// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.app.Application
import android.content.Intent
import android.os.Environment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.AppShortcutSync
import com.droid.wayfinder.IntentGuard
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.data.AppShortcutSpec
import com.droid.wayfinder.data.AppShortcuts
import com.droid.wayfinder.data.OneDriveAccount
import com.droid.wayfinder.data.OneDriveAccountStore
import com.droid.wayfinder.data.OneDriveTokens
import com.droid.wayfinder.data.PickerMode
import com.droid.wayfinder.data.Protocol
import com.droid.wayfinder.data.SavedServer
import com.droid.wayfinder.data.ServerStore
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.ShortcutIconKind
import com.droid.wayfinder.data.SmbCred
import com.droid.wayfinder.ui.BrowserViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import kotlin.math.max
import kotlin.math.min

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class AppShortcutsIntegrationTest {
    private var h: VmHarness? = null
    private var h2: VmHarness? = null

    @Before
    fun setUp() {
        MainActivity.hasAccessOverride = { true }
        val app = ApplicationProvider.getApplicationContext<Application>()
        ShortcutManagerCompat.removeAllDynamicShortcuts(app)
        AppShortcutSync.clearCachedStateForTests()
    }

    @After
    fun tearDown() {
        h2?.close()
        h2 = null
        h?.close()
        h = null
        MainActivity.hasAccessOverride = null
    }

    private fun createStandardDirs(root: File): List<File> =
        listOf("Download", "Documents", "Pictures", "Music", "Movies").map { name ->
            File(root, name).apply { mkdirs() }
        }

    private fun signedShortcutIntent(app: Application, path: String, exposePath: Boolean = true): Intent {
        val secretKey = IntentGuard.token(app)
        val id = AppShortcuts.shortcutId(path, secretKey)
        val spec = AppShortcutSpec(
            id = id,
            path = path,
            shortLabel = "Folder",
            longLabel = "Folder",
            icon = ShortcutIconKind.Folder,
            rank = 0,
            exposePathExtra = exposePath,
        )
        return AppShortcutSync.buildShortcutIntent(app, spec)
    }

    @Test
    fun startupPublishesAuthenticatedDynamicShortcutsMirroringDefaultSidebarPins() {
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        createStandardDirs(root)

        val harness = VmHarness().also { h = it }
        harness.until(what = "dynamic shortcuts published") {
            ShortcutManagerCompat.getDynamicShortcuts(harness.app).size == 5
        }

        val published = ShortcutManagerCompat.getDynamicShortcuts(harness.app).sortedBy { it.rank }
        assertEquals(listOf("Downloads", "Documents", "Pictures", "Music", "Movies"), published.map { it.shortLabel.toString() })
        assertEquals(listOf(0, 1, 2, 3, 4), published.map { it.rank })

        for (shortcut in published) {
            val intent = shortcut.intent
            assertEquals(AppShortcuts.ACTION_OPEN_SHORTCUT, intent.action)
            assertEquals(MainActivity::class.java.name, intent.component?.className)
            assertTrue(
                "Shortcut intent must reuse existing window via CLEAR_TOP | SINGLE_TOP",
                (intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0 &&
                    (intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0,
            )
            assertNotNull("Shortcut intent must carry HMAC authenticator", intent.getStringExtra(AppShortcuts.EXTRA_SHORTCUT_MAC))
            assertFalse("Shortcut intent must never leak IntentGuard token", intent.hasExtra(IntentGuard.EXTRA_TOKEN))
            for (internalExtra in IntentGuard.INTERNAL_EXTRAS) {
                assertFalse("Shortcut intent must not include $internalExtra", intent.hasExtra(internalExtra))
            }
            assertNotNull("Published shortcut must resolve cleanly", AppShortcutSync.resolveIncomingShortcut(harness.app, intent))
        }
    }

    @Test
    fun pinningCustomFolderReorderingAndSkippingFilesUpdatesDynamicShortcuts() {
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        createStandardDirs(root)
        val projects = File(root, "Projects").apply { mkdirs() }
        val readme = File(root, "README.txt").apply { writeText("hello") }

        val harness = VmHarness().also { h = it }
        harness.until(what = "initial shortcuts published") {
            ShortcutManagerCompat.getDynamicShortcuts(harness.app).size == 5
        }

        harness.vm.pin(readme.path)
        harness.vm.pin(projects.path)
        repeat(6) { harness.vm.movePin(projects.path, -1) }
        repeat(6) { harness.vm.movePin(readme.path, -1) }

        harness.until(what = "custom folder promoted to rank 0 and file skipped") {
            val list = ShortcutManagerCompat.getDynamicShortcuts(harness.app).sortedBy { it.rank }
            list.firstOrNull()?.shortLabel?.toString() == "Projects"
        }

        val published = ShortcutManagerCompat.getDynamicShortcuts(harness.app).sortedBy { it.rank }
        assertEquals(listOf("Projects", "Downloads", "Documents", "Pictures", "Music"), published.map { it.shortLabel.toString() })
        assertTrue("Pinned files must not be published as folder shortcuts", published.none { it.shortLabel.toString() == "README.txt" })

        harness.s.pins.toList().forEach { harness.vm.unpin(it) }
        harness.until(what = "dynamic shortcuts cleared") {
            ShortcutManagerCompat.getDynamicShortcuts(harness.app).isEmpty()
        }
    }

    @Test
    fun clickingShortcutWhileRunningOpensFolderInNewActiveTabWithoutDisturbingExistingTabs() {
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val dirs = createStandardDirs(root)
        val docsDir = dirs[1]
        val picturesDir = dirs[2]
        val projectsDir = File(root, "Projects").apply { mkdirs() }

        val harness = VmHarness().also { h = it }
        harness.navigate(docsDir.path)
        harness.vm.pin(projectsDir.path)
        repeat(6) { harness.vm.movePin(projectsDir.path, -1) }
        harness.vm.toggleDualPane()
        harness.vm.switchPane()
        assertTrue("Expected right pane focused before shortcut tap", harness.s.rightActive)

        harness.until(what = "Projects shortcut published") {
            ShortcutManagerCompat.getDynamicShortcuts(harness.app).any { it.shortLabel.toString() == "Projects" }
        }
        val projectsShortcut = ShortcutManagerCompat.getDynamicShortcuts(harness.app)
            .first { it.shortLabel.toString() == "Projects" }

        val tabsBefore = harness.s.tabs.map { it.path }
        assertTrue(MainActivity.routeNewIntent(harness.app, projectsShortcut.intent, harness.vm))
        harness.settle()

        assertEquals("Existing tabs must be preserved with one new tab added", tabsBefore.size + 1, harness.s.tabs.size)
        assertEquals(projectsDir.path, harness.s.active.path)
        assertFalse("Opening a shortcut tab should focus the main tab pane", harness.s.rightActive)
        assertTrue("Previous tab must still be open", harness.s.tabs.any { it.path == docsDir.path })

        val picturesShortcut = ShortcutManagerCompat.getDynamicShortcuts(harness.app)
            .first { it.shortLabel.toString() == "Pictures" }
        assertTrue(MainActivity.routeNewIntent(harness.app, picturesShortcut.intent, harness.vm))
        harness.settle()

        assertEquals(tabsBefore.size + 2, harness.s.tabs.size)
        assertEquals(picturesDir.path, harness.s.active.path)
        assertTrue(harness.s.tabs.any { it.path == projectsDir.path })
    }

    @Test
    fun coldStartFromAuthenticatedShortcutPreservesSavedMultiTabSessionAndAppendsNewTab() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val dirs = createStandardDirs(root)
        val downloadsDir = dirs[0]
        val docsDir = dirs[1]
        val picturesDir = dirs[2]

        val settings = Settings(app)
        settings.tabs = listOf(downloadsDir.path, picturesDir.path)
        settings.activeTab = 0
        settings.pins = dirs.map { it.path }

        val shortcutIntent = signedShortcutIntent(app, docsDir.path)
        val controller = Robolectric.buildActivity(MainActivity::class.java, shortcutIntent).create()
        val activity = controller.get()
        val prepared = activity.intent
        assertEquals(docsDir.path, prepared.getStringExtra(BrowserViewModel.EXTRA_PATH))
        assertTrue(prepared.getBooleanExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, false))
        assertFalse(
            "Cold start from shortcut must stay in main window so session tabs persist",
            prepared.getBooleanExtra(BrowserViewModel.EXTRA_NEW_WINDOW, false),
        )

        val vm = BrowserViewModel(
            app,
            SavedStateHandle(
                mapOf(
                    BrowserViewModel.EXTRA_PATH to prepared.getStringExtra(BrowserViewModel.EXTRA_PATH),
                    BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB to prepared.getBooleanExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, false),
                ),
            ),
        )
        assertEquals(
            "Cold start from shortcut must preserve saved tabs and append requested folder",
            listOf(downloadsDir.path, picturesDir.path, docsDir.path),
            vm.state.value.tabs.map { it.path },
        )
        assertEquals(docsDir.path, vm.state.value.active.path)
        assertEquals(listOf(downloadsDir.path, picturesDir.path, docsDir.path), settings.tabs)
        assertEquals(2, settings.activeTab)
        controller.destroy()
    }

    @Test
    fun activePickerWindowRejectsHijackAttemptsAndRoutesAuthenticatedShortcutsToSeparateWindow() {
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val dirs = createStandardDirs(root)
        val downloadsDir = dirs[0]
        val docsDir = dirs[1]
        val hiddenAttackerDir = File(root, ".attacker_target").apply { mkdirs() }

        val pickerHarness = VmHarness(
            mapOf(
                BrowserViewModel.EXTRA_PICKER to true,
                BrowserViewModel.EXTRA_PICKER_MODE to PickerMode.OpenTree.name,
            ),
        ).also { h = it }
        pickerHarness.navigate(downloadsDir.path)
        assertNotNull(pickerHarness.s.picker)
        assertFalse(pickerHarness.s.showHidden)

        // 1. Unauthenticated 3P ACTION_OPEN_SHORTCUT trying to hijack the active picker directory is blocked.
        val forgedHijack = Intent(pickerHarness.app, MainActivity::class.java).apply {
            action = AppShortcuts.ACTION_OPEN_SHORTCUT
            putExtra(AppShortcuts.EXTRA_SHORTCUT_ID, AppShortcuts.shortcutId(hiddenAttackerDir.path))
            putExtra(AppShortcuts.EXTRA_SHORTCUT_PATH, hiddenAttackerDir.path)
        }
        assertFalse(MainActivity.routeNewIntent(pickerHarness.app, forgedHijack, pickerHarness.vm))
        pickerHarness.vm.openShortcutPath(hiddenAttackerDir.path)
        assertEquals("Picker path must remain untouched", downloadsDir.path, pickerHarness.s.active.path)
        assertFalse("Picker showHidden must not flip", pickerHarness.s.showHidden)

        // 2. Genuine authenticated taskbar shortcut tap while picker is open launches a separate window without mutating picker.
        val validShortcut = signedShortcutIntent(pickerHarness.app, docsDir.path)
        assertTrue(MainActivity.routeNewIntent(pickerHarness.app, validShortcut, pickerHarness.vm))
        assertEquals("Picker tab count must remain 1", 1, pickerHarness.s.tabs.size)
        assertEquals("Picker active directory must remain untouched", downloadsDir.path, pickerHarness.s.active.path)

        val launched = shadowOf(pickerHarness.app).nextStartedActivity
        assertNotNull("Expected separate non-picker window intent to be launched", launched)
        assertTrue(launched.getBooleanExtra(BrowserViewModel.EXTRA_NEW_WINDOW, false))
        assertEquals(docsDir.path, launched.getStringExtra(BrowserViewModel.EXTRA_PATH))
    }

    @Test
    fun pathConfinementBlocksDeviceProtectedDataNonStoragePathsAndAncestorSymlinks() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val externalOutside = Files.createTempDirectory("wf-outside-storage-").toFile()
        val realSubdirOutside = File(externalOutside, "real_subdir").apply { mkdirs() }
        val symlinkParent = File(root, "parent_link")

        try {
            val symlinkCreated = runCatching {
                Files.createSymbolicLink(symlinkParent.toPath(), externalOutside.toPath())
                true
            }.getOrDefault(false)

            // Direct Boot deviceProtectedDataDir is blocked by isPrivateAppPath and resolveIncomingShortcut.
            val deDir = app.createDeviceProtectedStorageContext().dataDir.apply { mkdirs() }
            assertTrue(MainActivity.isPrivateAppPath(app, deDir.path))
            assertNull(AppShortcutSync.resolveIncomingShortcut(app, signedShortcutIntent(app, deDir.path)))

            // Non-storage system directory (/proc/self or external temp outside storage roots) is blocked.
            assertNull(AppShortcutSync.resolveIncomingShortcut(app, signedShortcutIntent(app, "/proc")))
            assertNull(AppShortcutSync.resolveIncomingShortcut(app, signedShortcutIntent(app, realSubdirOutside.path)))

            // Ancestor symlink inside storage root (`<root>/parent_link/real_subdir`) is blocked.
            if (symlinkCreated) {
                val viaAncestorSymlink = File(symlinkParent, "real_subdir").path
                assertFalse(AppShortcutSync.isSafeLocalDirectory(app, viaAncestorSymlink))
                assertNull(AppShortcutSync.resolveIncomingShortcut(app, signedShortcutIntent(app, viaAncestorSymlink)))
            }
        } finally {
            symlinkParent.delete()
            externalOutside.deleteRecursively()
        }
    }

    @Test
    fun pinnedRemoteFolderOmitsPathExtraSkipsRemoteFilesAndRejectsEjectedServers() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val oneDriveStore = OneDriveAccountStore(app)
        val account = OneDriveAccount(
            accountId = "alex@example.com",
            email = "alex@example.com",
            displayName = "Alex",
            clientId = "client-1",
        )
        oneDriveStore.save(account, OneDriveTokens(accessToken = "access-1", refreshToken = "", expiresAtMillis = 0L))

        val serverStore = ServerStore(app)
        val smbServer = SavedServer(
            key = "10.20.30.40",
            user = "guest",
            domain = "",
            hasPassword = false,
            protocol = Protocol.SMB,
            host = "10.20.30.40",
            path = "finance",
            guest = true,
            mounted = true,
        )
        serverStore.save(smbServer, SmbCred("", "", ""), remember = false)

        val remoteFolderPin = "${account.rootPath}/Specs"
        val remoteFilePin = "${account.rootPath}/budget.pdf"
        val smbSharePin = smbServer.rootPath

        val harness = VmHarness().also { h = it }
        harness.vm.pin(remoteFilePin)
        harness.vm.pin(remoteFolderPin)
        harness.vm.pin(smbSharePin)
        repeat(8) { harness.vm.movePin(smbSharePin, -1) }
        repeat(8) { harness.vm.movePin(remoteFolderPin, -1) }
        repeat(8) { harness.vm.movePin(remoteFilePin, -1) }

        harness.until(what = "mounted remote folders published without remote file") {
            val labels = ShortcutManagerCompat.getDynamicShortcuts(harness.app).map { it.shortLabel.toString() }
            "Specs" in labels && "finance" in labels
        }

        val dynamic = ShortcutManagerCompat.getDynamicShortcuts(harness.app)
        assertTrue("Pinned remote file must not be published", dynamic.none { it.shortLabel.toString() == "budget.pdf" })
        val smbShortcut = dynamic.first { it.shortLabel.toString() == "finance" }
        assertFalse("SMB label must not leak server IP", smbShortcut.longLabel.toString().contains("10.20.30.40"))
        assertNull(smbShortcut.intent.getStringExtra(AppShortcuts.EXTRA_SHORTCUT_PATH))
        assertEquals(smbSharePin, AppShortcutSync.resolveIncomingShortcut(harness.app, smbShortcut.intent))

        // Ejecting the server removes it from dynamic shortcuts and invalidates its shortcut intent.
        serverStore.setMounted(smbServer.key, false)
        harness.vm.refreshAll()
        harness.until(what = "ejected server removed from dynamic shortcuts") {
            ShortcutManagerCompat.getDynamicShortcuts(harness.app).none { it.shortLabel.toString() == "finance" }
        }
        assertNull("Ejected server shortcut must not resolve", AppShortcutSync.resolveIncomingShortcut(harness.app, smbShortcut.intent))
    }

    @Test
    fun confirmDeletePrunesPinsAndDisablesHomeScreenPinnedShortcutsAndMultiWindowSyncsPins() {
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        createStandardDirs(root)
        val projectDir = File(root, "TempProject").apply { mkdirs() }

        val mainWin = VmHarness().also { h = it }
        val secondWin = VmHarness(mapOf(BrowserViewModel.EXTRA_NEW_WINDOW to true)).also { h2 = it }

        mainWin.vm.pin(projectDir.path)
        repeat(6) { mainWin.vm.movePin(projectDir.path, -1) }
        mainWin.until(what = "TempProject published") {
            ShortcutManagerCompat.getDynamicShortcuts(mainWin.app).any { it.shortLabel.toString() == "TempProject" }
        }

        // Secondary window picks up updated pins on refreshAll without clobbering them.
        secondWin.vm.refreshAll()
        secondWin.settle()
        assertTrue("Secondary window must reload persisted pins", projectDir.path in secondWin.s.pins)

        // Simulate user pinning TempProject shortcut onto the home screen.
        shadowOf(mainWin.app.getSystemService(android.content.pm.ShortcutManager::class.java))
            .setIsRequestPinShortcutSupported(true)
        val publishedShortcut: ShortcutInfoCompat = ShortcutManagerCompat.getDynamicShortcuts(mainWin.app)
            .first { it.shortLabel.toString() == "TempProject" }
        assertTrue(ShortcutManagerCompat.requestPinShortcut(mainWin.app, publishedShortcut, null))
        assertTrue(
            AppShortcutSync.queryPinnedShortcuts(mainWin.app)
                .any { it.id == publishedShortcut.id && it.isEnabled },
        )

        // Permanently deleting TempProject prunes it from pins and disables the home-screen pinned shortcut.
        mainWin.vm.confirmDelete(listOf(projectDir.path))
        mainWin.settle()
        mainWin.until(what = "deleted folder pruned from pins and pinned shortcut disabled") {
            if (projectDir.path in mainWin.s.pins) return@until false
            // ShadowShortcutManager moves disabled shortcuts into disabledPinnedShortcuts (causing requestPinShortcut
            // to throw IllegalArgumentException("... is disabled.")).
            val disabledInManager = runCatching {
                ShortcutManagerCompat.requestPinShortcut(mainWin.app, publishedShortcut, null)
                false
            }.getOrElse { it is IllegalArgumentException && it.message.orEmpty().contains("disabled") }
            disabledInManager
        }
        assertNull(AppShortcutSync.resolveIncomingShortcut(mainWin.app, publishedShortcut.intent))
    }

    @Test
    fun adaptiveShortcutIconsDeclareMonochromeLayerAndMeetWcagContrast() {
        val projectDir = sequenceOf(File("."), File(".."))
            .map { it.canonicalFile }
            .first { File(it, "app/src/main/res/drawable").isDirectory }
        val drawablesDir = File(projectDir, "app/src/main/res/drawable")

        val adaptiveNames = listOf(
            "ic_shortcut_downloads.xml",
            "ic_shortcut_documents.xml",
            "ic_shortcut_pictures.xml",
            "ic_shortcut_music.xml",
            "ic_shortcut_movies.xml",
            "ic_shortcut_cloud.xml",
            "ic_shortcut_network.xml",
            "ic_shortcut_folder.xml",
        )
        for (name in adaptiveNames) {
            val xml = File(drawablesDir, name).readText()
            assertTrue("$name must declare <monochrome> layer", xml.contains("<monochrome"))
        }

        // Verify foreground fill colors against #FFF5F5F5 background meet WCAG 3:1 non-text contrast.
        val bg = Color(0xFFF5F5F5)
        val colorRegex = Regex("""fillColor="#(?:FF)?([0-9A-Fa-f]{6})"""")
        for (name in adaptiveNames) {
            val fgFile = File(drawablesDir, name.removeSuffix(".xml") + "_fg.xml")
            val hex = colorRegex.find(fgFile.readText())?.groupValues?.get(1)
            assertNotNull("Expected fillColor in ${fgFile.name}", hex)
            val fg = Color((0xFF000000L or hex!!.toLong(16)).toInt())
            val l1 = max(fg.luminance(), bg.luminance())
            val l2 = min(fg.luminance(), bg.luminance())
            val ratio = (l1 + 0.05f) / (l2 + 0.05f)
            assertTrue("${fgFile.name} contrast $ratio must be >= 3.0", ratio >= 3.0f)
        }
    }

    @Test
    fun coldStartShortcutClearsSavedStateHandleSoRecreationDoesNotDuplicateOrResurrectTab() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val dirs = createStandardDirs(root)
        val downloadsDir = dirs[0]
        val docsDir = dirs[1]
        val picturesDir = dirs[2]

        val settings = Settings(app)
        settings.tabs = listOf(downloadsDir.path, picturesDir.path)
        settings.activeTab = 0
        settings.pins = dirs.map { it.path }

        val initialHandle = SavedStateHandle(
            mapOf(
                BrowserViewModel.EXTRA_PATH to docsDir.path,
                BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB to true,
            ),
        )
        val vm1 = BrowserViewModel(app, initialHandle)
        assertEquals(
            listOf(downloadsDir.path, picturesDir.path, docsDir.path),
            vm1.state.value.tabs.map { it.path },
        )
        assertFalse("EXTRA_PATH must be cleared after initial consumption", initialHandle.contains(BrowserViewModel.EXTRA_PATH))
        assertFalse(
            "EXTRA_OPEN_IN_NEW_TAB must be cleared after initial consumption",
            initialHandle.contains(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB),
        )

        // Case 1: Recreate from saved SavedStateHandle while all 3 tabs are open -> must NOT duplicate Documents.
        val savedAfterOpen = initialHandle.savedStateProvider().saveState()
        val defaultArgsWithStaleShortcut = android.os.Bundle().apply {
            putString(BrowserViewModel.EXTRA_PATH, docsDir.path)
            putBoolean(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, true)
        }
        val restoredHandle1 = SavedStateHandle.createHandle(savedAfterOpen, defaultArgsWithStaleShortcut)
        val vm2 = BrowserViewModel(app, restoredHandle1)
        assertEquals(
            "Recreation after process death or locale change must not duplicate shortcut tab",
            listOf(downloadsDir.path, picturesDir.path, docsDir.path),
            vm2.state.value.tabs.map { it.path },
        )

        // Case 2: Close Documents tab, save state, and recreate -> must NOT resurrect closed shortcut tab.
        vm2.closeTab(vm2.state.value.activeId)
        assertEquals(listOf(downloadsDir.path, picturesDir.path), vm2.state.value.tabs.map { it.path })
        val savedAfterClose = restoredHandle1.savedStateProvider().saveState()
        val restoredHandle2 = SavedStateHandle.createHandle(savedAfterClose, defaultArgsWithStaleShortcut)
        val vm3 = BrowserViewModel(app, restoredHandle2)
        assertEquals(
            "Closed shortcut tab must not be resurrected upon ViewModel recreation",
            listOf(downloadsDir.path, picturesDir.path),
            vm3.state.value.tabs.map { it.path },
        )
    }

    @Test
    fun disabledHomeScreenPinnedShortcutsReenableAfterTrashUndoAndServerReconnect() {
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        createStandardDirs(root)
        val topFolder = File(root, "TopPinnedFolder").apply { mkdirs() }
        val unpinnedHomeFolder = File(root, "UnpinnedHomeFolder").apply { mkdirs() }

        val harness = VmHarness().also { h = it }
        val sm = harness.app.getSystemService(android.content.pm.ShortcutManager::class.java)
        shadowOf(sm).setIsRequestPinShortcutSupported(true)

        // Pin both folders in sidebar so they publish as dynamic shortcuts, pin both to home screen,
        // then unpin UnpinnedHomeFolder from the sidebar so it lies outside activeById.
        harness.vm.pin(topFolder.path)
        harness.vm.pin(unpinnedHomeFolder.path)
        repeat(8) { harness.vm.movePin(unpinnedHomeFolder.path, -1) }
        repeat(8) { harness.vm.movePin(topFolder.path, -1) }

        harness.until(what = "both custom folders published") {
            val labels = ShortcutManagerCompat.getDynamicShortcuts(harness.app).map { it.shortLabel.toString() }
            "TopPinnedFolder" in labels && "UnpinnedHomeFolder" in labels
        }
        val topShortcut = ShortcutManagerCompat.getDynamicShortcuts(harness.app)
            .first { it.shortLabel.toString() == "TopPinnedFolder" }
        val unpinnedShortcut = ShortcutManagerCompat.getDynamicShortcuts(harness.app)
            .first { it.shortLabel.toString() == "UnpinnedHomeFolder" }
        assertTrue(ShortcutManagerCompat.requestPinShortcut(harness.app, topShortcut, null))
        assertTrue(ShortcutManagerCompat.requestPinShortcut(harness.app, unpinnedShortcut, null))

        harness.vm.unpin(unpinnedHomeFolder.path)
        harness.until(what = "UnpinnedHomeFolder removed from dynamic shortcuts") {
            ShortcutManagerCompat.getDynamicShortcuts(harness.app).none { it.id == unpinnedShortcut.id }
        }

        @Suppress("UNCHECKED_CAST")
        fun isDisabledInShadow(shortcutId: String): Boolean {
            val field = org.robolectric.shadows.ShadowShortcutManager::class.java
                .getDeclaredField("disabledPinnedShortcuts")
                .apply { isAccessible = true }
            val disabledMap = field.get(null) as Map<String, *>
            return shortcutId in disabledMap
        }

        // Move both folders to Trash -> both home-screen pinned shortcuts must disable.
        harness.navigate(root.path)
        harness.vm.setSelection(setOf(topFolder.path, unpinnedHomeFolder.path))
        harness.vm.requestDelete(permanent = false)
        harness.settle()
        harness.until(what = "both trashed home-screen shortcuts disabled") {
            isDisabledInShadow(topShortcut.id) && isDisabledInShadow(unpinnedShortcut.id)
        }

        // Undo Trash -> both home-screen pinned shortcuts (inside and outside activeById) must re-enable!
        harness.vm.undo()
        harness.settle()
        harness.until(what = "both restored home-screen shortcuts re-enabled") {
            !isDisabledInShadow(topShortcut.id) && !isDisabledInShadow(unpinnedShortcut.id)
        }
        assertEquals(topFolder.path, AppShortcutSync.resolveIncomingShortcut(harness.app, topShortcut.intent))
        assertEquals(unpinnedHomeFolder.path, AppShortcutSync.resolveIncomingShortcut(harness.app, unpinnedShortcut.intent))

        // Also verify SMB share disconnect -> disabled -> reconnect -> re-enabled.
        val serverStore = ServerStore(harness.app)
        val smbServer = SavedServer(
            key = "10.20.30.55",
            user = "guest",
            domain = "",
            hasPassword = false,
            protocol = Protocol.SMB,
            host = "10.20.30.55",
            path = "projects",
            guest = true,
            mounted = true,
        )
        serverStore.save(smbServer, SmbCred("", "", ""), remember = false)
        harness.vm.pin(smbServer.rootPath)
        repeat(10) { harness.vm.movePin(smbServer.rootPath, -1) }
        harness.until(what = "SMB share published") {
            ShortcutManagerCompat.getDynamicShortcuts(harness.app).any { it.shortLabel.toString() == "projects" }
        }
        val smbShortcut = ShortcutManagerCompat.getDynamicShortcuts(harness.app)
            .first { it.shortLabel.toString() == "projects" }
        assertTrue(ShortcutManagerCompat.requestPinShortcut(harness.app, smbShortcut, null))

        serverStore.setMounted(smbServer.key, false)
        harness.vm.refreshAll()
        harness.until(what = "disconnected SMB pinned shortcut disabled") {
            isDisabledInShadow(smbShortcut.id)
        }

        serverStore.setMounted(smbServer.key, true)
        harness.vm.refreshAll()
        harness.until(what = "reconnected SMB pinned shortcut re-enabled") {
            !isDisabledInShadow(smbShortcut.id)
        }
        assertEquals(smbServer.rootPath, AppShortcutSync.resolveIncomingShortcut(harness.app, smbShortcut.intent))
    }

    @Test
    @Suppress("DEPRECATION")
    fun disallowMountPhysicalMediaBlocksNonPrimaryStorageVolumeShortcuts() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val primaryRoot = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val primaryDownloads = File(primaryRoot, "Download").apply { mkdirs() }
        val usbDir = Files.createTempDirectory("wf-usb-vol-").toFile()
        val usbPhotos = File(usbDir, "Photos").apply { mkdirs() }

        val sm = app.getSystemService(android.os.storage.StorageManager::class.java)
        val um = app.getSystemService(android.os.UserManager::class.java)
        val userHandle = android.os.Process.myUserHandle()
        val usbVolume = org.robolectric.shadows.StorageVolumeBuilder(
            "usb-1",
            usbDir,
            "USB Drive",
            userHandle,
            Environment.MEDIA_MOUNTED,
        ).setIsPrimary(false).setIsRemovable(true).build()
        shadowOf(sm).addStorageVolume(usbVolume)

        try {
            shadowOf(um).setUserRestriction(userHandle, android.os.UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA, false)
            assertTrue(usbDir.path in AppShortcutSync.allowedLocalStorageRoots(app, primaryRoot.path))
            assertEquals(usbPhotos.path, AppShortcutSync.resolveIncomingShortcut(app, signedShortcutIntent(app, usbPhotos.path)))

            shadowOf(um).setUserRestriction(userHandle, android.os.UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA, true)
            assertFalse(
                "Removable volume must be excluded when DISALLOW_MOUNT_PHYSICAL_MEDIA is active",
                usbDir.path in AppShortcutSync.allowedLocalStorageRoots(app, primaryRoot.path),
            )
            assertNull(
                "Removable volume shortcut must be rejected when DISALLOW_MOUNT_PHYSICAL_MEDIA is active",
                AppShortcutSync.resolveIncomingShortcut(app, signedShortcutIntent(app, usbPhotos.path)),
            )
            assertEquals(
                "Primary storage shortcuts must remain allowed",
                primaryDownloads.path,
                AppShortcutSync.resolveIncomingShortcut(app, signedShortcutIntent(app, primaryDownloads.path)),
            )
        } finally {
            shadowOf(um).setUserRestriction(userHandle, android.os.UserManager.DISALLOW_MOUNT_PHYSICAL_MEDIA, false)
            shadowOf(sm).resetStorageVolumeList()
            usbDir.deleteRecursively()
        }
    }
}
