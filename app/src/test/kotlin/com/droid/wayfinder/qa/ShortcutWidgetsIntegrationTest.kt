// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.app.Activity
import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Environment
import android.os.Parcel
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.R
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.PickerMode
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.ShortcutWidgetConfig
import com.droid.wayfinder.data.ShortcutWidgets
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.theme.WayfinderTheme
import com.droid.wayfinder.widget.CollectionWidgetItemsLoader
import com.droid.wayfinder.widget.SHORTCUT_CONFIG_CARD_TAG
import com.droid.wayfinder.widget.SHORTCUT_CONFIG_ENTRY_PREFIX
import com.droid.wayfinder.widget.SHORTCUT_CONFIG_FILTER_FIELD_TAG
import com.droid.wayfinder.widget.SHORTCUT_CONFIG_LABEL_FIELD_TAG
import com.droid.wayfinder.widget.SHORTCUT_CONFIG_PIN_CURRENT_TAG
import com.droid.wayfinder.widget.SHORTCUT_CONFIG_PREVIEW_TAG
import com.droid.wayfinder.widget.SHORTCUT_CONFIG_SELECT_FOLDER_PREFIX
import com.droid.wayfinder.widget.ShortcutPickerEntry
import com.droid.wayfinder.widget.ShortcutQuickLocation
import com.droid.wayfinder.widget.ShortcutWidgetConfigureActivity
import com.droid.wayfinder.widget.ShortcutWidgetConfigureScreen
import com.droid.wayfinder.widget.ShortcutWidgetOpenActivity
import com.droid.wayfinder.widget.ShortcutWidgetProvider
import com.droid.wayfinder.widget.ShortcutWidgetStore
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
import java.util.concurrent.Executor

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi")
class ShortcutWidgetsIntegrationTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var h: VmHarness? = null

    @Before
    fun setUp() {
        runCatching {
            val field = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
            (field.get(null) as? MutableMap<*, *>)?.clear()
        }
        MainActivity.hasAccessOverride = { true }
        CollectionWidgetItemsLoader.hasStorageAccessOverride = { true }
        CollectionWidgetItemsLoader.primaryStorageRootOverride = null
        CollectionWidgetItemsLoader.clearThumbnailCacheForTests()
        ShortcutWidgetProvider.updateExecutorOverride = Executor { it.run() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        ShortcutWidgetStore(app).clearAllForTests()
        SharedUi.init(app)
        while (shadowOf(app).nextStartedActivity != null) {
            // Drain any stale intents queued by prior test rules.
        }
    }

    @After
    fun tearDown() {
        h?.close()
        h = null
        MainActivity.hasAccessOverride = null
        CollectionWidgetItemsLoader.hasStorageAccessOverride = null
        CollectionWidgetItemsLoader.primaryStorageRootOverride = null
        CollectionWidgetItemsLoader.clearThumbnailCacheForTests()
        ShortcutWidgetProvider.updateExecutorOverride = null
    }

    private fun writeValidPng(file: File, width: Int = 200, height: Int = 200) {
        file.parentFile?.mkdirs()
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(Color.rgb(48, 160, 96))
        FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bmp.recycle()
    }

    @Test
    fun manifestAndMetadataDeclare1x1ShortcutWidgetAndExcludePrefsFromBackup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pm = app.packageManager

        val widgetReceivers = pm.queryBroadcastReceivers(Intent(AppWidgetManager.ACTION_APPWIDGET_UPDATE), 0)
            .filter { it.activityInfo?.packageName == app.packageName }
        assertTrue(widgetReceivers.any { it.activityInfo.name == ShortcutWidgetProvider::class.java.name })

        val configActivities = pm.queryIntentActivities(Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE), 0)
            .filter { it.activityInfo?.packageName == app.packageName }
        val shortcutCfg = configActivities.firstOrNull { it.activityInfo.name == ShortcutWidgetConfigureActivity::class.java.name }
        assertNotNull(shortcutCfg)
        assertTrue(shortcutCfg!!.activityInfo.exported)

        val openInfo = pm.getActivityInfo(ComponentName(app, ShortcutWidgetOpenActivity::class.java), 0)
        assertFalse(openInfo.exported)

        val root = sequenceOf(File("."), File("..")).map { it.canonicalFile }
            .first { File(it, "app/src/main/res/xml/shortcut_widget_info.xml").isFile }
        val infoXml = File(root, "app/src/main/res/xml/shortcut_widget_info.xml").readText()
        assertTrue(infoXml.contains("ShortcutWidgetConfigureActivity"))
        assertTrue(infoXml.contains("targetCellWidth=\"1\""))
        assertTrue(infoXml.contains("targetCellHeight=\"1\""))
        assertTrue(infoXml.contains("reconfigurable"))
        assertTrue(infoXml.contains("initialLayout=\"@layout/widget_shortcut\""))
        assertTrue(infoXml.contains("previewLayout=\"@layout/widget_shortcut_preview\""))

        assertTrue(File(root, "app/src/main/res/xml/backup_rules.xml").readText().contains("shortcut_widgets.xml"))
        assertTrue(File(root, "app/src/main/res/xml/data_extraction_rules.xml").readText().contains("shortcut_widgets.xml"))
    }

    @Test
    fun providerRendersFileThumbnailsAndFolderIconsSurvivesParcelAndCleansUpStore() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val workDir = File(root, "ShortcutWidgetRenderTest").apply { mkdirs() }
        val photoFile = File(workDir, "avatar.png").also { writeValidPng(it) }
        val projectsDir = File(workDir, "Projects").apply { mkdirs() }

        try {
            val mgr = AppWidgetManager.getInstance(app)
            val shadowMgr = shadowOf(mgr)
            val fileWidgetId = shadowMgr.createWidget(ShortcutWidgetProvider::class.java, R.layout.widget_shortcut)
            val folderWidgetId = shadowMgr.createWidget(ShortcutWidgetProvider::class.java, R.layout.widget_shortcut)

            val store = ShortcutWidgetStore(app)
            store.save(fileWidgetId, ShortcutWidgetConfig(photoFile.path, "Avatar", isDir = false))
            store.save(folderWidgetId, ShortcutWidgetConfig(projectsDir.path, "Projects", isDir = true))

            ShortcutWidgetProvider.updateWidget(app, mgr, fileWidgetId)
            val fileTile = shadowMgr.getViewFor(fileWidgetId)
            assertEquals("Avatar", fileTile.findViewById<TextView>(R.id.widget_shortcut_label).text.toString())
            assertEquals(View.VISIBLE, fileTile.findViewById<ImageView>(R.id.widget_shortcut_thumb).visibility)
            assertEquals(View.GONE, fileTile.findViewById<ImageView>(R.id.widget_shortcut_icon).visibility)
            assertEquals(
                app.getString(R.string.widget_shortcut_open_file_desc, "Avatar"),
                fileTile.findViewById<View>(R.id.widget_shortcut_root).contentDescription.toString(),
            )

            ShortcutWidgetProvider.updateWidget(app, mgr, folderWidgetId)
            val folderTile = shadowMgr.getViewFor(folderWidgetId)
            assertEquals("Projects", folderTile.findViewById<TextView>(R.id.widget_shortcut_label).text.toString())
            assertEquals(View.GONE, folderTile.findViewById<ImageView>(R.id.widget_shortcut_thumb).visibility)
            assertEquals(View.VISIBLE, folderTile.findViewById<ImageView>(R.id.widget_shortcut_icon).visibility)
            assertEquals(
                app.getString(R.string.widget_shortcut_open_folder_desc, "Projects"),
                folderTile.findViewById<View>(R.id.widget_shortcut_root).contentDescription.toString(),
            )

            // Parcel round-trip mirrors cross-process AppWidgetService Binder IPC.
            val rawRv = ShortcutWidgetProvider.buildRemoteViews(
                context = app,
                appWidgetId = folderWidgetId,
                config = store.load(folderWidgetId)!!,
                heightDp = 120,
            )
            val parcel = Parcel.obtain()
            val roundTripped = try {
                rawRv.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                RemoteViews.CREATOR.createFromParcel(parcel)
            } finally {
                parcel.recycle()
            }
            val inflated = roundTripped.apply(app, FrameLayout(app))
            assertEquals("Projects", inflated.findViewById<TextView>(R.id.widget_shortcut_label).text.toString())

            // Migration & deletion clean up ShortcutWidgetStore cleanly.
            val provider = ShortcutWidgetProvider()
            provider.onRestored(app, intArrayOf(folderWidgetId), intArrayOf(505))
            assertNull(store.load(folderWidgetId))
            assertEquals(ShortcutWidgetConfig(projectsDir.path, "Projects", isDir = true), store.load(505))

            provider.onDeleted(app, intArrayOf(fileWidgetId, 505))
            assertNull(store.load(fileWidgetId))
            assertNull(store.load(505))
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun clickingPinnedFileOpensFileDirectlyAndClickingPinnedFolderOpensFolderInWayfinder() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val workDir = File(root, "ShortcutWidgetOpenTest").apply { mkdirs() }
        val notesFile = File(workDir, "notes.txt").apply { writeText("shortcut file body") }
        val targetFolder = File(workDir, "DesignAssets").apply { mkdirs() }
        val deletedFile = File(workDir, "removed.pdf").path

        try {
            val store = ShortcutWidgetStore(app)
            store.save(11, ShortcutWidgetConfig(notesFile.path, "notes.txt", isDir = false))
            store.save(12, ShortcutWidgetConfig(targetFolder.path, "DesignAssets", isDir = true))
            store.save(13, ShortcutWidgetConfig(deletedFile, "removed.pdf", isDir = false))

            // 1. Tapping a pinned regular file opens it directly via ACTION_VIEW content:// URI.
            val fileTap = ShortcutWidgetProvider.buildOpenShortcutIntent(app, 11, notesFile.path)
            assertTrue(ShortcutWidgetOpenActivity.handleIncomingIntent(app, fileTap))
            val launchedFile = shadowOf(app).nextStartedActivity
            assertNotNull(launchedFile)
            assertEquals(Intent.ACTION_VIEW, launchedFile.action)
            assertEquals("content", launchedFile.data?.scheme)
            assertTrue((launchedFile.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

            // 2. Tapping a pinned folder launches MainActivity with authenticated ACTION_OPEN_SHORTCUT_WIDGET.
            val folderTap = ShortcutWidgetProvider.buildOpenShortcutIntent(app, 12, targetFolder.path)
            assertTrue(ShortcutWidgetOpenActivity.handleIncomingIntent(app, folderTap))
            val launchedFolder = shadowOf(app).nextStartedActivity
            assertNotNull(launchedFolder)
            assertEquals(MainActivity::class.java.name, launchedFolder.component?.className)
            assertEquals(ShortcutWidgets.ACTION_OPEN_SHORTCUT_WIDGET, launchedFolder.action)

            // Warm routing opens the folder in Wayfinder.
            val harness = VmHarness().also { h = it }
            harness.navigate(workDir.path)
            assertTrue(MainActivity.routeNewIntent(app, launchedFolder, harness.vm))
            harness.settle()
            assertEquals(targetFolder.path, harness.s.active.path)

            // Cold start preserves existing saved tabs and opens the pinned folder in a new tab.
            val settings = Settings(app)
            settings.tabs = listOf(workDir.path)
            settings.activeTab = 0
            val coldController = Robolectric.buildActivity(MainActivity::class.java, launchedFolder).create()
            val prepared = coldController.get().intent
            assertEquals(targetFolder.path, prepared.getStringExtra(BrowserViewModel.EXTRA_PATH))
            assertTrue(prepared.getBooleanExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, false))
            val vm = BrowserViewModel(
                app,
                SavedStateHandle(
                    mapOf(
                        BrowserViewModel.EXTRA_PATH to prepared.getStringExtra(BrowserViewModel.EXTRA_PATH),
                        BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB to prepared.getBooleanExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, false),
                    ),
                ),
            )
            assertEquals(listOf(workDir.path, targetFolder.path), vm.state.value.tabs.map { it.path })
            assertEquals(targetFolder.path, vm.state.value.active.path)
            coldController.destroy()

            // 3. Missing / deleted target returns false without launching an activity.
            val missingTap = ShortcutWidgetProvider.buildOpenShortcutIntent(app, 13, deletedFile)
            assertFalse(ShortcutWidgetOpenActivity.handleIncomingIntent(app, missingTap))
            assertNull(shadowOf(app).nextStartedActivity)

            // 4. Forged intent is strictly rejected.
            val forged = Intent(app, MainActivity::class.java).apply {
                action = ShortcutWidgets.ACTION_OPEN_SHORTCUT_WIDGET
                putExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_ID, 12)
                putExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_PATH, targetFolder.path)
                putExtra(ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_MAC, "forged")
            }
            assertFalse(MainActivity.routeNewIntent(app, forged, harness.vm))
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun pinnedFolderShortcutDoesNotHijackActivePickerWindow() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val downloads = File(root, "Download").apply { mkdirs() }
        val targetFolder = File(root, "PickerSafeFolder").apply { mkdirs() }

        try {
            ShortcutWidgetStore(app).save(25, ShortcutWidgetConfig(targetFolder.path, "PickerSafeFolder", isDir = true))
            val pickerHarness = VmHarness(
                mapOf(
                    BrowserViewModel.EXTRA_PICKER to true,
                    BrowserViewModel.EXTRA_PICKER_MODE to PickerMode.OpenFile.name,
                ),
            ).also { h = it }
            pickerHarness.navigate(downloads.path)

            val valid = ShortcutWidgetProvider.buildOpenShortcutIntent(app, 25, targetFolder.path)
            assertTrue(MainActivity.routeNewIntent(app, valid, pickerHarness.vm))
            assertEquals(downloads.path, pickerHarness.s.active.path)
            val launched = shadowOf(app).nextStartedActivity
            assertNotNull(launched)
            assertTrue(launched.getBooleanExtra(BrowserViewModel.EXTRA_NEW_WINDOW, false))
            assertEquals(targetFolder.path, launched.getStringExtra(BrowserViewModel.EXTRA_PATH))
        } finally {
            targetFolder.deleteRecursively()
        }
    }

    @Test
    fun configureActivityRejectsInvalidWidgetIdAndLeavesValidIdOpenUntilConfirmed() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val invalid = Robolectric.buildActivity(ShortcutWidgetConfigureActivity::class.java, Intent()).setup()
        assertTrue(invalid.get().isFinishing)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(invalid.get()).resultCode)
        invalid.destroy()

        val unknownIntent = Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 777)
        }
        val unknown = Robolectric.buildActivity(ShortcutWidgetConfigureActivity::class.java, unknownIntent).setup()
        assertTrue(unknown.get().isFinishing)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(unknown.get()).resultCode)
        unknown.destroy()

        val shadowMgr = shadowOf(AppWidgetManager.getInstance(app))
        val foreignInfo = android.appwidget.AppWidgetProviderInfo().apply {
            provider = ComponentName(app, com.droid.wayfinder.widget.CollectionWidgetProvider::class.java)
        }
        shadowMgr.addBoundWidget(99, foreignInfo)
        val foreignIntent = Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 99)
        }
        val foreign = Robolectric.buildActivity(ShortcutWidgetConfigureActivity::class.java, foreignIntent).setup()
        assertTrue(foreign.get().isFinishing)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(foreign.get()).resultCode)
        foreign.destroy()

        val ownedInfo = android.appwidget.AppWidgetProviderInfo().apply {
            provider = ComponentName(app, ShortcutWidgetProvider::class.java)
        }
        shadowMgr.addBoundWidget(88, ownedInfo)
        val validIntent = Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 88)
        }
        val controller = Robolectric.buildActivity(ShortcutWidgetConfigureActivity::class.java, validIntent).setup()
        assertFalse(controller.get().isFinishing)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(controller.get()).resultCode)
        controller.destroy()
    }

    @Test
    fun configureScreenAllowsSelectingFileOrFolderFilteringEditingLabelAndMeets48dpTargets() {
        var confirmed: ShortcutWidgetConfig? = null
        var cancelled = false
        var navigatedTo: String? = null

        val primary = "/storage/emulated/0"
        val docsPath = "$primary/Documents"
        val entries = listOf(
            ShortcutPickerEntry("$docsPath/Specs", "Specs", isDir = true, kind = FileKind.Folder, sizeLabel = "", canThumbnail = false),
            ShortcutPickerEntry("$docsPath/roadmap.pdf", "roadmap.pdf", isDir = false, kind = FileKind.Pdf, sizeLabel = "42 KB", canThumbnail = false),
        )
        val quickLocations = listOf(
            ShortcutQuickLocation(primary, "Internal storage"),
            ShortcutQuickLocation(docsPath, "Documents"),
        )

        rule.setContent {
            WayfinderTheme(false) {
                ShortcutWidgetConfigureScreen(
                    initialConfig = null,
                    isReconfiguring = false,
                    hasStorageAccess = true,
                    primaryRoot = primary,
                    allowedRoots = listOf(primary),
                    quickLocations = quickLocations,
                    currentDir = docsPath,
                    entries = entries,
                    onNavigateDir = { navigatedTo = it },
                    onRequestStorageAccess = {},
                    onConfirm = { confirmed = it },
                    onCancel = { cancelled = true },
                )
            }
        }
        rule.waitForIdle()

        // Full-width desktop layout uses the entire maximized window without narrow centered margins.
        rule.onNodeWithTag(SHORTCUT_CONFIG_CARD_TAG)
            .assertIsDisplayed()
            .assertWidthIsAtLeast(1200.dp)
            .assertHeightIsAtLeast(700.dp)

        // Initially no target is selected so Add widget is disabled.
        rule.onNodeWithTag(SHORTCUT_CONFIG_PREVIEW_TAG).assertIsDisplayed()
        rule.onNodeWithText("Add widget").assertIsNotEnabled().assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("Cancel").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)

        // Clicking a folder row navigates into it; clicking its trailing select button pins it without navigating.
        rule.onNodeWithTag(SHORTCUT_CONFIG_ENTRY_PREFIX + "Specs")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertEquals("$docsPath/Specs", navigatedTo)

        rule.onNodeWithTag(SHORTCUT_CONFIG_SELECT_FOLDER_PREFIX + "Specs")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Add widget").assertIsEnabled()

        // Clicking "Pin this folder" selects the current directory.
        rule.onNodeWithTag(SHORTCUT_CONFIG_PIN_CURRENT_TAG)
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Add widget").performClick()
        assertEquals(ShortcutWidgetConfig(docsPath, "Documents", isDir = true), confirmed)

        // Filtering finds roadmap.pdf, clicking selects the file, and custom label updates the saved config.
        rule.onNodeWithTag(SHORTCUT_CONFIG_FILTER_FIELD_TAG).performTextInput("roadmap")
        rule.waitForIdle()
        rule.onNodeWithTag(SHORTCUT_CONFIG_ENTRY_PREFIX + "roadmap.pdf").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(SHORTCUT_CONFIG_LABEL_FIELD_TAG).performTextClearance()
        rule.onNodeWithTag(SHORTCUT_CONFIG_LABEL_FIELD_TAG).performTextInput("Q4 Plan")
        rule.waitForIdle()
        rule.onNodeWithText("Add widget").performClick()
        assertEquals(ShortcutWidgetConfig("$docsPath/roadmap.pdf", "Q4 Plan", isDir = false), confirmed)

        // Escape dismisses cleanly.
        rule.onNodeWithTag(SHORTCUT_CONFIG_CARD_TAG).performKeyInput { pressKey(Key.Escape) }
        rule.waitForIdle()
        assertTrue(cancelled)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-port-xhdpi")
    fun configureScreenHandlesCompactViewportAndPermissionPromptCleanly() {
        var requestedAccess = false
        rule.setContent {
            WayfinderTheme(true) {
                ShortcutWidgetConfigureScreen(
                    initialConfig = null,
                    isReconfiguring = false,
                    hasStorageAccess = false,
                    primaryRoot = "/storage/emulated/0",
                    allowedRoots = listOf("/storage/emulated/0"),
                    quickLocations = emptyList(),
                    currentDir = "/storage/emulated/0",
                    entries = emptyList(),
                    onNavigateDir = {},
                    onRequestStorageAccess = { requestedAccess = true },
                    onConfirm = {},
                    onCancel = {},
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Allow file access").assertIsDisplayed()
        rule.onNodeWithText("Open storage settings")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertTrue(requestedAccess)
    }

    @Test
    fun onNewIntentInPickerWindowRoutesShortcutWidgetToSeparateWindowAndRenameRemapsStore() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val workDir = File(root, "ShortcutAuditTest").apply { mkdirs() }
        val originalFile = File(workDir, "draft.txt").apply { writeText("draft") }
        val targetFolder = File(workDir, "SharedFolder").apply { mkdirs() }

        try {
            val store = ShortcutWidgetStore(app)
            val mgr = AppWidgetManager.getInstance(app)
            val shadowMgr = shadowOf(mgr)
            val fileWidgetId = shadowMgr.createWidget(ShortcutWidgetProvider::class.java, R.layout.widget_shortcut)
            val folderWidgetId = shadowMgr.createWidget(ShortcutWidgetProvider::class.java, R.layout.widget_shortcut)

            store.save(fileWidgetId, ShortcutWidgetConfig(originalFile.path, "draft.txt", isDir = false))
            store.save(folderWidgetId, ShortcutWidgetConfig(targetFolder.path, "SharedFolder", isDir = true))

            // 1. Active MainActivity in GET_CONTENT picker mode receiving onNewIntent(ACTION_OPEN_SHORTCUT_WIDGET)
            // opens a separate window instead of dropping the shortcut tap or hijacking the picker.
            val pickerLaunch = Intent(Intent.ACTION_GET_CONTENT).apply { type = "*/*" }
            val activityController = Robolectric.buildActivity(MainActivity::class.java, pickerLaunch).setup()
            while (shadowOf(app).nextStartedActivity != null) { /* clear initial intents */ }

            val incomingShortcut = ShortcutWidgetProvider.buildOpenShortcutIntent(app, folderWidgetId, targetFolder.path)
            activityController.newIntent(incomingShortcut)
            val separateWindow = shadowOf(app).nextStartedActivity
            assertNotNull("Picker window onNewIntent should launch shortcut widget in separate window", separateWindow)
            assertTrue(separateWindow.getBooleanExtra(BrowserViewModel.EXTRA_NEW_WINDOW, false))
            assertEquals(targetFolder.path, separateWindow.getStringExtra(BrowserViewModel.EXTRA_PATH))
            activityController.destroy()

            // 2. Renaming a file via BrowserViewModel automatically remaps ShortcutWidgetStore!
            val harness = VmHarness().also { h = it }
            harness.navigate(workDir.path)
            harness.vm.rename(originalFile.path, "final.txt")
            harness.settle()
            val renamedFile = File(workDir, "final.txt")
            assertEquals(renamedFile.path, store.load(fileWidgetId)?.path)
            assertEquals("final.txt", store.load(fileWidgetId)?.label)

            // 3. Deleting the file marks the 1x1 widget unavailable in contentDescription; revoking permission routes tap to MainActivity.
            renamedFile.delete()
            ShortcutWidgetProvider.updateWidget(app, mgr, fileWidgetId)
            val unavailableTile = shadowMgr.getViewFor(fileWidgetId)
            assertEquals(
                app.getString(R.string.widget_shortcut_unavailable_desc, "final.txt"),
                unavailableTile.findViewById<View>(R.id.widget_shortcut_root).contentDescription.toString(),
            )

            val restoredFile = File(workDir, "final.txt").apply { writeText("restored") }
            CollectionWidgetItemsLoader.hasStorageAccessOverride = { false }
            val revokedTap = ShortcutWidgetProvider.buildOpenShortcutIntent(app, fileWidgetId, restoredFile.path)
            assertTrue(ShortcutWidgetOpenActivity.handleIncomingIntent(app, revokedTap))
            val permActivity = shadowOf(app).nextStartedActivity
            assertNotNull(permActivity)
            assertEquals(MainActivity::class.java.name, permActivity.component?.className)
        } finally {
            CollectionWidgetItemsLoader.hasStorageAccessOverride = { true }
            workDir.deleteRecursively()
        }
    }

    @Test
    fun noDisplayWidgetTrampolineActivitiesFinishSynchronouslyBeforeOnResumeAndDispatchFromActivityInstance() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val workDir = File(root, "TrampolineNoDisplayTest").apply { mkdirs() }
        val shortcutFolder = File(workDir, "ShortcutDir").apply { mkdirs() }
        val starredFolder = File(workDir, "StarredDir").apply { mkdirs() }

        try {
            ShortcutWidgetStore(app).save(77, ShortcutWidgetConfig(shortcutFolder.path, "ShortcutDir", isDir = true))
            val shortcutIntent = ShortcutWidgetProvider.buildOpenShortcutIntent(app, 77, shortcutFolder.path)
            val shortcutController = Robolectric.buildActivity(ShortcutWidgetOpenActivity::class.java, shortcutIntent).create()
            assertTrue(
                "Theme.NoDisplay ShortcutWidgetOpenActivity must call finish() synchronously in onCreate prior to onResume()",
                shortcutController.get().isFinishing,
            )
            shortcutController.start().resume()
            val launchedFromShortcut = shadowOf(shortcutController.get()).nextStartedActivity
            assertNotNull("Expected startActivity from ShortcutWidgetOpenActivity instance", launchedFromShortcut)
            assertEquals(MainActivity::class.java.name, launchedFromShortcut.component?.className)
            assertEquals(ShortcutWidgets.ACTION_OPEN_SHORTCUT_WIDGET, launchedFromShortcut.action)

            Settings(app).marks = com.droid.wayfinder.data.Marks(starred = setOf(starredFolder.path)).serialize()
            val itemMac = com.droid.wayfinder.data.CollectionWidgets.computeItemMac(
                com.droid.wayfinder.IntentGuard.token(app),
                com.droid.wayfinder.data.WidgetCollection.Starred.id,
                starredFolder.path,
            )
            val collectionItemIntent = Intent(app, com.droid.wayfinder.widget.CollectionWidgetOpenActivity::class.java).apply {
                action = com.droid.wayfinder.data.CollectionWidgets.ACTION_OPEN_WIDGET_ITEM
                putExtra(com.droid.wayfinder.data.CollectionWidgets.EXTRA_WIDGET_COLLECTION, com.droid.wayfinder.data.WidgetCollection.Starred.id)
                putExtra(com.droid.wayfinder.data.CollectionWidgets.EXTRA_WIDGET_ITEM_PATH, starredFolder.path)
                putExtra(com.droid.wayfinder.data.CollectionWidgets.EXTRA_WIDGET_ITEM_IS_DIR, true)
                putExtra(com.droid.wayfinder.data.CollectionWidgets.EXTRA_WIDGET_MAC, itemMac)
            }
            val collectionController = Robolectric.buildActivity(
                com.droid.wayfinder.widget.CollectionWidgetOpenActivity::class.java,
                collectionItemIntent,
            ).create()
            assertTrue(
                "Theme.NoDisplay CollectionWidgetOpenActivity must call finish() synchronously in onCreate prior to onResume()",
                collectionController.get().isFinishing,
            )
            collectionController.start().resume()
            val launchedFromCollection = shadowOf(collectionController.get()).nextStartedActivity
            assertNotNull("Expected startActivity from CollectionWidgetOpenActivity instance", launchedFromCollection)
            assertEquals(MainActivity::class.java.name, launchedFromCollection.component?.className)
            assertEquals(com.droid.wayfinder.data.CollectionWidgets.ACTION_OPEN_WIDGET_ITEM, launchedFromCollection.action)
        } finally {
            workDir.deleteRecursively()
        }
    }
}
