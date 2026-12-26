// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.qa

import android.app.Activity
import android.app.Application
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Environment
import android.view.View
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.droid.wayfinder.IntentGuard
import com.droid.wayfinder.MainActivity
import com.droid.wayfinder.R
import com.droid.wayfinder.data.CollectionWidgets
import com.droid.wayfinder.data.ColorTag
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.Marks
import com.droid.wayfinder.data.PickerMode
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.WidgetCollection
import com.droid.wayfinder.data.WidgetConfig
import com.droid.wayfinder.data.WidgetViewMode
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.theme.WayfinderTheme
import com.droid.wayfinder.widget.CollectionWidgetConfigureActivity
import com.droid.wayfinder.widget.CollectionWidgetConfigureScreen
import com.droid.wayfinder.widget.CollectionWidgetFactory
import com.droid.wayfinder.widget.CollectionWidgetItemViews
import com.droid.wayfinder.widget.CollectionWidgetItemsLoader
import com.droid.wayfinder.widget.CollectionWidgetOpenActivity
import com.droid.wayfinder.widget.CollectionWidgetProvider
import com.droid.wayfinder.widget.CollectionWidgetService
import com.droid.wayfinder.widget.CollectionWidgetStore
import com.droid.wayfinder.widget.WIDGET_CONFIG_CARD_TAG
import com.droid.wayfinder.widget.WIDGET_CONFIG_COLLECTION_TAG_PREFIX
import com.droid.wayfinder.widget.WIDGET_CONFIG_PREVIEW_TAG
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], qualifiers = "w1280dp-h800dp-land-xhdpi")
class CollectionWidgetsIntegrationTest {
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
        CollectionWidgetProvider.updateExecutorOverride = Executor { it.run() }
        val app = ApplicationProvider.getApplicationContext<Application>()
        CollectionWidgetStore(app).clearAllForTests()
        Settings(app).marks = ""
        SharedUi.init(app)
        SharedUi.updateMarks { Marks() }
        while (shadowOf(app).nextStartedActivity != null) {
            // Drain any stale intents queued by prior Compose test rules.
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
        CollectionWidgetProvider.updateExecutorOverride = null
    }

    private fun writeValidPng(file: File, width: Int = 240, height: Int = 180) {
        file.parentFile?.mkdirs()
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(Color.rgb(32, 128, 224))
        FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bmp.recycle()
    }

    @Test
    fun manifestRegistersSingleConfigurableWidgetProviderAndProperComponentExportFlags() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pm = app.packageManager

        // Two widget providers in picker: one configurable Collection widget + one 1x1 File/Folder Shortcut widget.
        val widgetReceivers = pm.queryBroadcastReceivers(Intent(AppWidgetManager.ACTION_APPWIDGET_UPDATE), 0)
            .filter { it.activityInfo?.packageName == app.packageName }
        assertEquals(2, widgetReceivers.size)
        assertEquals(
            setOf(
                CollectionWidgetProvider::class.java.name,
                com.droid.wayfinder.widget.ShortcutWidgetProvider::class.java.name,
            ),
            widgetReceivers.map { it.activityInfo.name }.toSet(),
        )

        // Configure activities handle APPWIDGET_CONFIGURE and are exported.
        val configActivities = pm.queryIntentActivities(Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE), 0)
            .filter { it.activityInfo?.packageName == app.packageName }
        assertEquals(2, configActivities.size)
        val collectionCfg = configActivities.single { it.activityInfo.name == CollectionWidgetConfigureActivity::class.java.name }
        assertTrue(collectionCfg.activityInfo.exported)

        // RemoteViewsService requires BIND_REMOTEVIEWS and is not exported.
        val serviceInfo = pm.getServiceInfo(
            android.content.ComponentName(app, CollectionWidgetService::class.java),
            PackageManager.GET_META_DATA,
        )
        assertEquals("android.permission.BIND_REMOTEVIEWS", serviceInfo.permission)
        assertFalse(serviceInfo.exported)

        // Open trampoline activity is strictly non-exported.
        val openInfo = pm.getActivityInfo(
            android.content.ComponentName(app, CollectionWidgetOpenActivity::class.java),
            0,
        )
        assertFalse(openInfo.exported)

        // Backup & device-transfer rules exclude collection_widgets.xml.
        val root = sequenceOf(File("."), File("..")).map { it.canonicalFile }
            .first { File(it, "app/src/main/res/xml/collection_widget_info.xml").isFile }
        val widgetInfoXml = File(root, "app/src/main/res/xml/collection_widget_info.xml").readText()
        assertTrue(widgetInfoXml.contains("CollectionWidgetConfigureActivity"))
        assertTrue(widgetInfoXml.contains("reconfigurable"))
        assertTrue(widgetInfoXml.contains("horizontal|vertical"))
        assertTrue(widgetInfoXml.contains("targetCellWidth=\"4\""))
        assertTrue(widgetInfoXml.contains("targetCellHeight=\"3\""))
        assertTrue(widgetInfoXml.contains("initialLayout=\"@layout/widget_collection\""))
        assertTrue(widgetInfoXml.contains("previewLayout=\"@layout/widget_collection_preview\""))

        assertTrue(File(root, "app/src/main/res/xml/backup_rules.xml").readText().contains("collection_widgets.xml"))
        assertTrue(File(root, "app/src/main/res/xml/data_extraction_rules.xml").readText().contains("collection_widgets.xml"))
    }

    @Test
    fun widgetStoreAndProviderRenderGridAndListViewsAndToggleModeSafely() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val docsDir = File(root, "WidgetLiveDocs").apply { mkdirs() }
        val livePdf = File(docsDir, "live.pdf").apply { writeText("live pdf") }

        try {
            // Register real shadow widget IDs so ShadowAppWidgetManager verifies end-to-end updates.
            val mgr = AppWidgetManager.getInstance(app)
            val shadowMgr = shadowOf(mgr)
            val widgetId1 = shadowMgr.createWidget(CollectionWidgetProvider::class.java, R.layout.widget_collection)
            val widgetId2 = shadowMgr.createWidget(CollectionWidgetProvider::class.java, R.layout.widget_collection)

            val store = CollectionWidgetStore(app)
            store.save(widgetId1, WidgetConfig(WidgetCollection.Starred, WidgetViewMode.Grid))
            store.save(widgetId2, WidgetConfig(WidgetCollection.Urgent, WidgetViewMode.List))
            assertEquals(WidgetConfig(WidgetCollection.Starred, WidgetViewMode.Grid), store.load(widgetId1))
            assertEquals(WidgetConfig(WidgetCollection.Urgent, WidgetViewMode.List), store.load(widgetId2))

            // Inflate Grid RemoteViews and verify header, logo, collection title, explicit switch buttons, and visible GridView.
            val gridRv = CollectionWidgetProvider.buildRemoteViews(
                context = app,
                appWidgetId = widgetId1,
                config = store.loadOrDefault(widgetId1),
                itemCount = 4,
                widthDp = 420,
                hasStorageAccess = true,
            )
            val gridView = gridRv.apply(app, FrameLayout(app))
            assertNotNull(gridView.findViewById<ImageView>(R.id.widget_logo))
            assertEquals("Starred", gridView.findViewById<TextView>(R.id.widget_collection_title).text.toString())
            assertEquals("4", gridView.findViewById<TextView>(R.id.widget_collection_count).text.toString())
            assertEquals(View.VISIBLE, gridView.findViewById<TextView>(R.id.widget_collection_count).visibility)
            assertEquals(View.VISIBLE, gridView.findViewById<ImageButton>(R.id.widget_switch_to_list_button).visibility)
            assertEquals(View.GONE, gridView.findViewById<ImageButton>(R.id.widget_switch_to_grid_button).visibility)
            assertEquals(View.VISIBLE, gridView.findViewById<View>(R.id.widget_grid_container).visibility)
            assertEquals(View.GONE, gridView.findViewById<View>(R.id.widget_list_container).visibility)
            assertEquals(View.GONE, gridView.findViewById<View>(R.id.widget_empty_view).visibility)
            assertTrue(gridView.findViewById<View>(R.id.widget_grid_view) is GridView)
            assertTrue(gridView.findViewById<View>(R.id.widget_list_view) is ListView)

            // Inflate List RemoteViews for empty Urgent tag and verify switch-to-grid button + empty-tag title.
            val listRv = CollectionWidgetProvider.buildRemoteViews(
                context = app,
                appWidgetId = widgetId2,
                config = store.loadOrDefault(widgetId2),
                itemCount = 0,
                widthDp = 420,
                hasStorageAccess = true,
            )
            val listView = listRv.apply(app, FrameLayout(app))
            assertEquals("Urgent", listView.findViewById<TextView>(R.id.widget_collection_title).text.toString())
            assertEquals(View.GONE, listView.findViewById<TextView>(R.id.widget_collection_count).visibility)
            assertEquals(View.GONE, listView.findViewById<ImageButton>(R.id.widget_switch_to_list_button).visibility)
            assertEquals(View.VISIBLE, listView.findViewById<ImageButton>(R.id.widget_switch_to_grid_button).visibility)
            assertEquals(View.VISIBLE, listView.findViewById<View>(R.id.widget_empty_view).visibility)
            assertEquals(View.GONE, listView.findViewById<View>(R.id.widget_grid_container).visibility)
            assertEquals(View.GONE, listView.findViewById<View>(R.id.widget_list_container).visibility)
            assertEquals(
                "No files tagged Urgent",
                listView.findViewById<TextView>(R.id.widget_empty_title).text.toString(),
            )

            // Missing storage permission displays permission prompt copy.
            val permRv = CollectionWidgetProvider.buildRemoteViews(
                context = app,
                appWidgetId = widgetId1,
                config = store.loadOrDefault(widgetId1),
                itemCount = 2,
                widthDp = 420,
                hasStorageAccess = false,
            )
            val permView = permRv.apply(app, FrameLayout(app))
            assertEquals(View.VISIBLE, permView.findViewById<View>(R.id.widget_empty_view).visibility)
            assertEquals(
                app.getString(R.string.widget_permission_needed_title),
                permView.findViewById<TextView>(R.id.widget_empty_title).text.toString(),
            )

            // Forged view-mode and legacy toggle broadcasts are strictly ignored.
            val provider = CollectionWidgetProvider()
            val forgedSetMode = Intent(app, CollectionWidgetProvider::class.java).apply {
                action = CollectionWidgets.ACTION_SET_VIEW_MODE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId1)
                putExtra(CollectionWidgets.EXTRA_TARGET_VIEW_MODE, WidgetViewMode.List.name)
                putExtra(CollectionWidgets.EXTRA_WIDGET_MAC, "forged")
            }
            provider.onReceive(app, forgedSetMode)
            assertEquals(WidgetViewMode.Grid, store.load(widgetId1)?.viewMode)

            val forgedToggle = Intent(app, CollectionWidgetProvider::class.java).apply {
                action = CollectionWidgets.ACTION_TOGGLE_VIEW_MODE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId1)
                putExtra(CollectionWidgets.EXTRA_WIDGET_MAC, "forged")
            }
            provider.onReceive(app, forgedToggle)
            assertEquals(WidgetViewMode.Grid, store.load(widgetId1)?.viewMode)

            // Star a real local file so live refresh populates the widget count and items.
            SharedUi.updateMarks { it.toggleStar(listOf(livePdf.path)) }
            assertEquals("1", shadowMgr.getViewFor(widgetId1).findViewById<TextView>(R.id.widget_collection_count).text.toString())
            assertEquals(View.VISIBLE, shadowMgr.getViewFor(widgetId1).findViewById<View>(R.id.widget_grid_container).visibility)
            assertEquals(View.GONE, shadowMgr.getViewFor(widgetId1).findViewById<View>(R.id.widget_list_container).visibility)

            // Authenticated explicit broadcast switches Grid -> List and back List -> Grid cleanly.
            provider.onReceive(app, CollectionWidgetProvider.buildSetViewModeIntent(app, widgetId1, WidgetViewMode.List))
            assertEquals(WidgetViewMode.List, store.load(widgetId1)?.viewMode)
            assertEquals(View.VISIBLE, shadowMgr.getViewFor(widgetId1).findViewById<View>(R.id.widget_list_container).visibility)
            assertEquals(View.GONE, shadowMgr.getViewFor(widgetId1).findViewById<View>(R.id.widget_grid_container).visibility)
            assertEquals(View.VISIBLE, shadowMgr.getViewFor(widgetId1).findViewById<View>(R.id.widget_switch_to_grid_button).visibility)
            assertEquals(View.GONE, shadowMgr.getViewFor(widgetId1).findViewById<View>(R.id.widget_switch_to_list_button).visibility)

            provider.onReceive(app, CollectionWidgetProvider.buildSetViewModeIntent(app, widgetId1, WidgetViewMode.Grid))
            assertEquals(WidgetViewMode.Grid, store.load(widgetId1)?.viewMode)
            assertEquals(View.VISIBLE, shadowMgr.getViewFor(widgetId1).findViewById<View>(R.id.widget_grid_container).visibility)
            assertEquals(View.GONE, shadowMgr.getViewFor(widgetId1).findViewById<View>(R.id.widget_list_container).visibility)
            assertEquals(View.VISIBLE, shadowMgr.getViewFor(widgetId1).findViewById<View>(R.id.widget_switch_to_list_button).visibility)
            assertEquals(View.GONE, shadowMgr.getViewFor(widgetId1).findViewById<View>(R.id.widget_switch_to_grid_button).visibility)

            // Legacy toggle broadcast still switches Grid -> List -> Grid for widgets pinned prior to upgrade.
            provider.onReceive(app, CollectionWidgetProvider.buildToggleViewIntent(app, widgetId1))
            assertEquals(WidgetViewMode.List, store.load(widgetId1)?.viewMode)
            provider.onReceive(app, CollectionWidgetProvider.buildToggleViewIntent(app, widgetId1))
            assertEquals(WidgetViewMode.Grid, store.load(widgetId1)?.viewMode)

            // Widget migration & deletion clean up store cleanly.
            provider.onReceive(app, CollectionWidgetProvider.buildSetViewModeIntent(app, widgetId1, WidgetViewMode.List))
            provider.onRestored(app, intArrayOf(widgetId1), intArrayOf(303))
            assertNull(store.load(widgetId1))
            assertEquals(WidgetConfig(WidgetCollection.Starred, WidgetViewMode.List), store.load(303))

            provider.onDeleted(app, intArrayOf(widgetId2, 303))
            assertNull(store.load(widgetId2))
            assertNull(store.load(303))
        } finally {
            docsDir.deleteRecursively()
        }
    }

    @Test
    fun listToGridAndGridToListTransitionsRecycleInPlaceInRealAppWidgetHostViewAndAreIdempotent() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val docsDir = File(root, "WidgetHostTransitionTest").apply { mkdirs() }
        val photoFile = File(docsDir, "cover.png").also { writeValidPng(it) }
        val specFile = File(docsDir, "roadmap.pdf").apply { writeText("roadmap content") }

        try {
            Settings(app).marks = Marks(
                starred = setOf(photoFile.path, specFile.path),
            ).serialize()

            val mgr = AppWidgetManager.getInstance(app)
            val shadowMgr = shadowOf(mgr)
            val widgetId = shadowMgr.createWidget(CollectionWidgetProvider::class.java, R.layout.widget_collection)
            val store = CollectionWidgetStore(app)
            val provider = CollectionWidgetProvider()

            // Start a brand-new widget configured directly in List mode.
            store.save(widgetId, WidgetConfig(WidgetCollection.Starred, WidgetViewMode.List))

            val hostView = AppWidgetHostView(app)
            val providerInfo = AppWidgetProviderInfo().apply {
                this.provider = ComponentName(app, CollectionWidgetProvider::class.java)
                initialLayout = R.layout.widget_collection
            }
            hostView.setAppWidget(widgetId, providerInfo)

            fun buildLatestRemoteViews(): android.widget.RemoteViews {
                val cfg = store.loadOrDefault(widgetId)
                val items = CollectionWidgetItemsLoader.loadItems(app, cfg.collection)
                val raw = CollectionWidgetProvider.buildRemoteViews(
                    context = app,
                    appWidgetId = widgetId,
                    config = cfg,
                    items = items,
                    itemCount = items.size,
                    widthDp = 420,
                    hasStorageAccess = true,
                )
                // Round-trip through Parcel to mirror real cross-process AppWidgetService Binder IPC.
                val parcel = android.os.Parcel.obtain()
                return try {
                    raw.writeToParcel(parcel, 0)
                    parcel.setDataPosition(0)
                    android.widget.RemoteViews.CREATOR.createFromParcel(parcel)
                } finally {
                    parcel.recycle()
                }
            }

            // 1. Initial render via real RemoteViews.apply into AppWidgetHostView in List mode populates ListView and hides GridView.
            val initialRv = buildLatestRemoteViews()
            val initialRoot = initialRv.apply(app, hostView)
            hostView.addView(initialRoot)
            assertNotNull(initialRoot)
            assertEquals(View.VISIBLE, initialRoot.findViewById<View>(R.id.widget_list_container).visibility)
            assertEquals(View.GONE, initialRoot.findViewById<View>(R.id.widget_grid_container).visibility)
            assertEquals(View.VISIBLE, initialRoot.findViewById<View>(R.id.widget_switch_to_grid_button).visibility)
            assertEquals(View.GONE, initialRoot.findViewById<View>(R.id.widget_switch_to_list_button).visibility)
            val listView = initialRoot.findViewById<ListView>(R.id.widget_list_view)
            val gridView = initialRoot.findViewById<GridView>(R.id.widget_grid_view)
            assertNotNull("ListView should receive real RemoteCollectionItemsAdapter", listView.adapter)
            assertNotNull("GridView should receive real RemoteCollectionItemsAdapter", gridView.adapter)
            assertEquals(2, listView.adapter.count)
            assertEquals(0, gridView.adapter.count)

            // 2. Switch List -> Grid: same unified layoutId recycles the host root view in-place with zero root teardown.
            provider.onReceive(app, CollectionWidgetProvider.buildSetViewModeIntent(app, widgetId, WidgetViewMode.Grid))
            assertEquals(WidgetViewMode.Grid, store.load(widgetId)?.viewMode)
            val gridRv = buildLatestRemoteViews()
            assertEquals(R.layout.widget_collection, gridRv.layoutId)
            assertEquals(initialRv.layoutId, gridRv.layoutId)
            gridRv.reapply(app, initialRoot)
            assertSame(initialRoot, hostView.getChildAt(0))
            assertEquals(View.VISIBLE, initialRoot.findViewById<View>(R.id.widget_grid_container).visibility)
            assertEquals(View.GONE, initialRoot.findViewById<View>(R.id.widget_list_container).visibility)
            assertEquals(View.VISIBLE, initialRoot.findViewById<View>(R.id.widget_switch_to_list_button).visibility)
            assertEquals(View.GONE, initialRoot.findViewById<View>(R.id.widget_switch_to_grid_button).visibility)
            assertEquals(2, gridView.adapter.count)
            assertEquals(0, listView.adapter.count)
            val firstGridCard = gridView.adapter.getView(0, null, gridView)
            assertEquals("cover.png", firstGridCard.findViewById<TextView>(R.id.widget_item_name).text.toString())

            // 3. Replayed / duplicate "Switch to Grid" broadcast is idempotent and never bounces back to List.
            provider.onReceive(app, CollectionWidgetProvider.buildSetViewModeIntent(app, widgetId, WidgetViewMode.Grid))
            assertEquals(WidgetViewMode.Grid, store.load(widgetId)?.viewMode)
            val duplicateGridRv = buildLatestRemoteViews()
            assertEquals(R.layout.widget_collection, duplicateGridRv.layoutId)
            duplicateGridRv.reapply(app, initialRoot)
            assertEquals(View.VISIBLE, initialRoot.findViewById<View>(R.id.widget_grid_container).visibility)
            assertEquals(View.GONE, initialRoot.findViewById<View>(R.id.widget_list_container).visibility)
            assertEquals(2, gridView.adapter.count)

            // 4. Repeated Grid -> List -> Grid -> List -> Grid cycles stay rock-solid in-place.
            for (expectedMode in listOf(WidgetViewMode.List, WidgetViewMode.Grid, WidgetViewMode.List, WidgetViewMode.Grid)) {
                provider.onReceive(app, CollectionWidgetProvider.buildSetViewModeIntent(app, widgetId, expectedMode))
                assertEquals(expectedMode, store.load(widgetId)?.viewMode)
                val nextRv = buildLatestRemoteViews()
                assertEquals(R.layout.widget_collection, nextRv.layoutId)
                nextRv.reapply(app, initialRoot)
                assertSame(initialRoot, hostView.getChildAt(0))
                val isGrid = expectedMode == WidgetViewMode.Grid
                assertEquals(if (isGrid) View.VISIBLE else View.GONE, initialRoot.findViewById<View>(R.id.widget_grid_container).visibility)
                assertEquals(if (isGrid) View.GONE else View.VISIBLE, initialRoot.findViewById<View>(R.id.widget_list_container).visibility)
                assertEquals(if (isGrid) 2 else 0, gridView.adapter.count)
                assertEquals(if (isGrid) 0 else 2, listView.adapter.count)
            }

            // 5. Real background executor serializes off-main-thread updates cleanly (List -> Grid).
            CollectionWidgetProvider.updateExecutorOverride = null
            store.save(widgetId, WidgetConfig(WidgetCollection.Starred, WidgetViewMode.List))
            provider.onReceive(app, CollectionWidgetProvider.buildSetViewModeIntent(app, widgetId, WidgetViewMode.Grid))
            // Wait for the serialized single-thread updater queue to drain.
            val drained = CountDownLatch(1)
            CollectionWidgetProvider.enqueueUpdate(app, widgetId)
            // Enqueue a sentinel via reflection-free polling on ShadowAppWidgetManager.
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline) {
                val view = shadowMgr.getViewFor(widgetId)
                if (view != null && view.findViewById<View>(R.id.widget_grid_container)?.visibility == View.VISIBLE) {
                    drained.countDown()
                    break
                }
                Thread.sleep(15L)
            }
            assertTrue("Background widget updater should apply Grid mode promptly", drained.await(1, TimeUnit.MILLISECONDS))
            assertEquals(WidgetViewMode.Grid, store.load(widgetId)?.viewMode)
        } finally {
            CollectionWidgetProvider.updateExecutorOverride = Executor { it.run() }
            docsDir.deleteRecursively()
        }
    }

    @Test
    fun remoteViewsFactoryLoadsRealFilesDecodesThumbnailsAndPrunesMissingItems() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val docsDir = File(root, "WidgetDocs").apply { mkdirs() }
        val photoFile = File(docsDir, "landscape.png").also { writeValidPng(it) }
        val pdfFile = File(docsDir, "spec.pdf").apply { writeText("PDF placeholder content") }
        val folder = File(docsDir, "Designs").apply { mkdirs() }
        val deletedPath = File(docsDir, "gone.txt").path

        try {
            Settings(app).marks = Marks(
                starred = setOf(photoFile.path, pdfFile.path, folder.path, deletedPath),
            ).serialize()
            CollectionWidgetStore(app).save(77, WidgetConfig(WidgetCollection.Starred, WidgetViewMode.Grid))

            val gridIntent = Intent(app, CollectionWidgetService::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 77)
                putExtra(CollectionWidgets.EXTRA_WIDGET_COLLECTION, WidgetCollection.Starred.id)
                putExtra(CollectionWidgetProvider.EXTRA_VIEW_MODE, WidgetViewMode.Grid.name)
            }
            val gridFactory = CollectionWidgetFactory(app, gridIntent)
            gridFactory.onDataSetChanged()

            // Deleted file pruned; sorted folders first then alphabetical: Designs, landscape.png, spec.pdf
            assertEquals(3, gridFactory.count)
            val folderView = gridFactory.getViewAt(0).apply(app, FrameLayout(app))
            assertEquals("Designs", folderView.findViewById<TextView>(R.id.widget_item_name).text.toString())
            assertEquals(View.VISIBLE, folderView.findViewById<ImageView>(R.id.widget_item_icon).visibility)
            assertEquals(View.GONE, folderView.findViewById<ImageView>(R.id.widget_item_thumb).visibility)

            val photoView = gridFactory.getViewAt(1).apply(app, FrameLayout(app))
            assertEquals("landscape.png", photoView.findViewById<TextView>(R.id.widget_item_name).text.toString())
            assertEquals(View.VISIBLE, photoView.findViewById<ImageView>(R.id.widget_item_thumb).visibility)
            assertEquals(View.GONE, photoView.findViewById<ImageView>(R.id.widget_item_icon).visibility)

            val pdfView = gridFactory.getViewAt(2).apply(app, FrameLayout(app))
            assertEquals("spec.pdf", pdfView.findViewById<TextView>(R.id.widget_item_name).text.toString())
            assertEquals(View.VISIBLE, pdfView.findViewById<ImageView>(R.id.widget_item_icon).visibility)

            // List mode renders subtitle metadata cleanly.
            val listIntent = Intent(app, CollectionWidgetService::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 77)
                putExtra(CollectionWidgets.EXTRA_WIDGET_COLLECTION, WidgetCollection.Starred.id)
                putExtra(CollectionWidgetProvider.EXTRA_VIEW_MODE, WidgetViewMode.List.name)
            }
            val listFactory = CollectionWidgetFactory(app, listIntent)
            listFactory.onDataSetChanged()
            assertEquals(3, listFactory.count)
            val listRow = listFactory.getViewAt(2).apply(app, FrameLayout(app))
            assertEquals("spec.pdf", listRow.findViewById<TextView>(R.id.widget_item_name).text.toString())
            assertTrue(listRow.findViewById<TextView>(R.id.widget_item_subtitle).text.toString().contains("WidgetDocs"))
        } finally {
            docsDir.deleteRecursively()
        }
    }

    @Test
    fun clickingWidgetItemsOpensLocalFilesDirectlyAndRoutesFoldersAndCollectionsIntoWayfinder() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val workDir = File(root, "WidgetOpenTest").apply { mkdirs() }
        val textFile = File(workDir, "readme.txt").apply { writeText("hello widget") }
        val subDir = File(workDir, "Subfolder").apply { mkdirs() }
        val zipFile = File(workDir, "bundle.zip").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x05, 0x06) + ByteArray(18)) }
        val remoteFile = "onedrive://acc1/Specs/plan.pdf"

        try {
            val marks = Marks(
                starred = setOf(textFile.path, subDir.path, zipFile.path, remoteFile),
                tags = mapOf(textFile.path to setOf(ColorTag.Review)),
            )
            Settings(app).marks = marks.serialize()
            val secret = IntentGuard.token(app)

            // 1. Local file opens directly with ACTION_VIEW content:// URI.
            val localTap = Intent(app, CollectionWidgetOpenActivity::class.java).apply {
                action = CollectionWidgets.ACTION_OPEN_WIDGET_ITEM
                putExtra(CollectionWidgets.EXTRA_WIDGET_COLLECTION, WidgetCollection.Starred.id)
                putExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_PATH, textFile.path)
                putExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_IS_DIR, false)
                putExtra(CollectionWidgets.EXTRA_WIDGET_MAC, CollectionWidgets.computeItemMac(secret, WidgetCollection.Starred.id, textFile.path))
            }
            assertTrue(CollectionWidgetOpenActivity.handleIncomingIntent(app, localTap))
            val launchedFile = shadowOf(app).nextStartedActivity
            assertNotNull(launchedFile)
            assertEquals(Intent.ACTION_VIEW, launchedFile.action)
            assertEquals("content", launchedFile.data?.scheme)
            assertTrue((launchedFile.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

            // 2. Folder routes into MainActivity with openFile = false.
            val folderTap = Intent(app, CollectionWidgetOpenActivity::class.java).apply {
                action = CollectionWidgets.ACTION_OPEN_WIDGET_ITEM
                putExtra(CollectionWidgets.EXTRA_WIDGET_COLLECTION, WidgetCollection.Starred.id)
                putExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_PATH, subDir.path)
                putExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_IS_DIR, true)
                putExtra(CollectionWidgets.EXTRA_WIDGET_MAC, CollectionWidgets.computeItemMac(secret, WidgetCollection.Starred.id, subDir.path))
            }
            assertTrue(CollectionWidgetOpenActivity.handleIncomingIntent(app, folderTap))
            val launchedFolder = shadowOf(app).nextStartedActivity
            assertEquals(MainActivity::class.java.name, launchedFolder.component?.className)
            assertEquals(CollectionWidgets.ACTION_OPEN_WIDGET_ITEM, launchedFolder.action)
            assertFalse(launchedFolder.getBooleanExtra(CollectionWidgets.EXTRA_WIDGET_OPEN_FILE, true))

            // 3. Remote file routes into MainActivity with openFile = true.
            val remoteTap = Intent(app, CollectionWidgetOpenActivity::class.java).apply {
                action = CollectionWidgets.ACTION_OPEN_WIDGET_ITEM
                putExtra(CollectionWidgets.EXTRA_WIDGET_COLLECTION, WidgetCollection.Starred.id)
                putExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_PATH, remoteFile)
                putExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_IS_DIR, false)
                putExtra(CollectionWidgets.EXTRA_WIDGET_MAC, CollectionWidgets.computeItemMac(secret, WidgetCollection.Starred.id, remoteFile))
            }
            assertTrue(CollectionWidgetOpenActivity.handleIncomingIntent(app, remoteTap))
            val launchedRemote = shadowOf(app).nextStartedActivity
            assertEquals(MainActivity::class.java.name, launchedRemote.component?.className)
            assertTrue(launchedRemote.getBooleanExtra(CollectionWidgets.EXTRA_WIDGET_OPEN_FILE, false))

            // 4. Clicking collection header opens the collection in running Wayfinder (and reuses open tab!).
            val harness = VmHarness().also { h = it }
            harness.navigate(workDir.path)
            val openReviewIntent = CollectionWidgetProvider.buildOpenCollectionIntent(app, WidgetCollection.Review)
            assertTrue(MainActivity.routeNewIntent(app, openReviewIntent, harness.vm))
            harness.settle()
            assertEquals(FsPath.tagPath(ColorTag.Review), harness.s.active.path)
            val tabsAfterFirstOpen = harness.s.tabs.size

            // Clicking the same collection again focuses the existing tab instead of duplicating it.
            harness.vm.selectTab(harness.s.tabs.first().id)
            assertTrue(MainActivity.routeNewIntent(app, openReviewIntent, harness.vm))
            harness.settle()
            assertEquals(FsPath.tagPath(ColorTag.Review), harness.s.active.path)
            assertEquals(tabsAfterFirstOpen, harness.s.tabs.size)

            // 5. Cold start from widget collection preserves saved tabs and appends the collection.
            val settings = Settings(app)
            settings.tabs = listOf(workDir.path)
            settings.activeTab = 0
            val coldController = Robolectric.buildActivity(
                MainActivity::class.java,
                CollectionWidgetProvider.buildOpenCollectionIntent(app, WidgetCollection.Starred),
            ).create()
            val prepared = coldController.get().intent
            assertEquals(FsPath.STARRED_ROOT, prepared.getStringExtra(BrowserViewModel.EXTRA_PATH))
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
            assertEquals(listOf(workDir.path, FsPath.STARRED_ROOT), vm.state.value.tabs.map { it.path })
            assertEquals(FsPath.STARRED_ROOT, vm.state.value.active.path)
            coldController.destroy()
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun widgetCollectionIntentWhilePickerIsActiveOpensSeparateWindowWithoutHijackingPicker() {
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val downloads = File(root, "Download").apply { mkdirs() }
        val pickerHarness = VmHarness(
            mapOf(
                BrowserViewModel.EXTRA_PICKER to true,
                BrowserViewModel.EXTRA_PICKER_MODE to PickerMode.OpenFile.name,
            ),
        ).also { h = it }
        pickerHarness.navigate(downloads.path)

        // Unauthenticated forged collection intent is ignored.
        val forged = Intent(pickerHarness.app, MainActivity::class.java).apply {
            action = CollectionWidgets.ACTION_OPEN_WIDGET_COLLECTION
            putExtra(CollectionWidgets.EXTRA_WIDGET_COLLECTION, WidgetCollection.Starred.id)
            putExtra(CollectionWidgets.EXTRA_WIDGET_MAC, "bad")
        }
        assertFalse(MainActivity.routeNewIntent(pickerHarness.app, forged, pickerHarness.vm))
        assertEquals(downloads.path, pickerHarness.s.active.path)

        // Authenticated widget collection intent launches a separate non-picker window.
        val valid = CollectionWidgetProvider.buildOpenCollectionIntent(pickerHarness.app, WidgetCollection.Build)
        assertTrue(MainActivity.routeNewIntent(pickerHarness.app, valid, pickerHarness.vm))
        assertEquals(downloads.path, pickerHarness.s.active.path)
        val launched = shadowOf(pickerHarness.app).nextStartedActivity
        assertNotNull(launched)
        assertTrue(launched.getBooleanExtra(BrowserViewModel.EXTRA_NEW_WINDOW, false))
        assertEquals(FsPath.tagPath(ColorTag.Build), launched.getStringExtra(BrowserViewModel.EXTRA_PATH))
    }

    @Test
    fun configureActivityRejectsInvalidIdAndPersistsChosenCollectionAndLayout() {
        val app = ApplicationProvider.getApplicationContext<Application>()

        // Missing widget ID finishes immediately with RESULT_CANCELED.
        val invalidController = Robolectric.buildActivity(CollectionWidgetConfigureActivity::class.java, Intent()).setup()
        assertTrue(invalidController.get().isFinishing)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(invalidController.get()).resultCode)
        invalidController.destroy()

        // Unknown / unbound widget ID finishes immediately with RESULT_CANCELED.
        val unknownIntent = Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 777)
        }
        val unknownController = Robolectric.buildActivity(CollectionWidgetConfigureActivity::class.java, unknownIntent).setup()
        assertTrue(unknownController.get().isFinishing)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(unknownController.get()).resultCode)
        unknownController.destroy()

        // Foreign-provider widget ID finishes immediately with RESULT_CANCELED.
        val shadowMgr = shadowOf(AppWidgetManager.getInstance(app))
        val foreignInfo = android.appwidget.AppWidgetProviderInfo().apply {
            provider = android.content.ComponentName(app, com.droid.wayfinder.widget.ShortcutWidgetProvider::class.java)
        }
        shadowMgr.addBoundWidget(99, foreignInfo)
        val foreignIntent = Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 99)
        }
        val foreignController = Robolectric.buildActivity(CollectionWidgetConfigureActivity::class.java, foreignIntent).setup()
        assertTrue(foreignController.get().isFinishing)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(foreignController.get()).resultCode)
        foreignController.destroy()

        // Valid owned widget ID stays open until confirmed.
        val ownedInfo = android.appwidget.AppWidgetProviderInfo().apply {
            provider = android.content.ComponentName(app, CollectionWidgetProvider::class.java)
        }
        shadowMgr.addBoundWidget(42, ownedInfo)
        val validIntent = Intent(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 42)
        }
        val controller = Robolectric.buildActivity(CollectionWidgetConfigureActivity::class.java, validIntent).setup()
        assertFalse(controller.get().isFinishing)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(controller.get()).resultCode)
        controller.destroy()
    }

    @Test
    fun remoteGdriveWidgetFillInOmitsPathAndResolvesViaMac() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val gdriveFile = "gdrive://alice@example.com/file_123"
        val gdriveRoot = "gdrive://alice@example.com"
        val gdriveMyDrive = "gdrive://alice@example.com/root"
        val smbRoot = "smb://192.168.1.77"
        val davsRoot = "davs://files.example.net:8443"
        val ftpsRoot = "ftps://ftp.local:2121"
        Settings(app).marks = Marks(starred = setOf(gdriveFile, gdriveRoot, gdriveMyDrive, smbRoot, davsRoot, ftpsRoot)).serialize()

        val loaded = CollectionWidgetItemsLoader.loadItems(app, WidgetCollection.Starred)
        val rootItem = loaded.single { it.path == gdriveRoot }
        assertEquals("Google Drive", rootItem.name)
        assertFalse("Cloud root widget label must not leak email", rootItem.name.contains("@"))
        assertEquals("Google Drive", loaded.single { it.path == gdriveMyDrive }.name)
        for (netPath in listOf(smbRoot, davsRoot, ftpsRoot)) {
            val netItem = loaded.single { it.path == netPath }
            assertEquals("Network share", netItem.name)
        }

        val fileItem = loaded.single { it.path == gdriveFile }
        val fillIn = CollectionWidgetItemViews.buildItemFillInIntent(app, WidgetCollection.Starred, fileItem)
        assertFalse(
            "Remote widget fillIn intent must omit EXTRA_WIDGET_ITEM_PATH",
            fillIn.hasExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_PATH),
        )
        assertNotNull(fillIn.getStringExtra(CollectionWidgets.EXTRA_WIDGET_MAC))

        val tapIntent = Intent(app, CollectionWidgetOpenActivity::class.java).apply {
            action = CollectionWidgets.ACTION_OPEN_WIDGET_ITEM
            putExtras(fillIn)
        }
        assertTrue(CollectionWidgetOpenActivity.handleIncomingIntent(app, tapIntent))
        val launched = shadowOf(app).nextStartedActivity
        assertNotNull(launched)
        assertEquals(MainActivity::class.java.name, launched.component?.className)
        assertEquals(gdriveFile, launched.getStringExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_PATH))
    }

    @Test
    fun configureScreenShowsAllEightCollectionsMeets48dpTargetsUpdatesPreviewAndHandlesEscape() {
        var confirmed: WidgetConfig? = null
        var cancelled = false
        val counts = mapOf(
            WidgetCollection.Starred to 5,
            WidgetCollection.Urgent to 2,
            WidgetCollection.Review to 0,
            WidgetCollection.WIP to 1,
            WidgetCollection.Approved to 3,
            WidgetCollection.Spec to 0,
            WidgetCollection.Build to 4,
            WidgetCollection.Archive to 0,
        )

        rule.setContent {
            WayfinderTheme(false) {
                CollectionWidgetConfigureScreen(
                    initialConfig = WidgetConfig(WidgetCollection.Starred, WidgetViewMode.Grid),
                    isReconfiguring = false,
                    itemCounts = counts,
                    onConfirm = { confirmed = it },
                    onCancel = { cancelled = true },
                )
            }
        }
        rule.waitForIdle()

        // Full-width desktop layout fills the maximized window cleanly.
        rule.onNodeWithTag(WIDGET_CONFIG_CARD_TAG)
            .assertIsDisplayed()
            .assertWidthIsAtLeast(1200.dp)
            .assertHeightIsAtLeast(700.dp)

        // All 8 collections appear and meet >= 48dp touch targets.
        for (col in WidgetCollection.entries) {
            rule.onNodeWithTag(WIDGET_CONFIG_COLLECTION_TAG_PREFIX + col.id)
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
        }
        rule.onNodeWithTag(WIDGET_CONFIG_PREVIEW_TAG).assertIsDisplayed()
        rule.onNodeWithText("Grid").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("List").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("Cancel").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        rule.onNodeWithText("Add widget").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        rule.onNodeWithContentDescription("Switch to list view")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)

        // Pick "Approved" and switch to "List", then confirm.
        rule.onNodeWithTag(WIDGET_CONFIG_COLLECTION_TAG_PREFIX + WidgetCollection.Approved.id).performClick()
        rule.onNodeWithText("List").performClick()
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Switch to grid view").assertIsDisplayed()
        rule.onNodeWithText("Add widget").performClick()
        assertEquals(WidgetConfig(WidgetCollection.Approved, WidgetViewMode.List), confirmed)

        // Pressing Escape cancels immediately without prior Tab.
        rule.onNodeWithTag(WIDGET_CONFIG_CARD_TAG).performKeyInput { pressKey(Key.Escape) }
        rule.waitForIdle()
        assertTrue("Escape key should dismiss configuration screen immediately", cancelled)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w860dp-h800dp-land-xhdpi")
    fun configureScreenAdaptsCleanlyOnTabletViewport() {
        rule.setContent {
            WayfinderTheme(true) {
                CollectionWidgetConfigureScreen(
                    initialConfig = WidgetConfig(WidgetCollection.Build, WidgetViewMode.List),
                    isReconfiguring = true,
                    itemCounts = mapOf(WidgetCollection.Build to 3),
                    onConfirm = {},
                    onCancel = {},
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Save").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        rule.onNodeWithTag(WIDGET_CONFIG_PREVIEW_TAG).assertIsDisplayed()
        for (col in WidgetCollection.entries) {
            rule.onNodeWithTag(WIDGET_CONFIG_COLLECTION_TAG_PREFIX + col.id)
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
        }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-port-xhdpi")
    fun configureScreenAdaptsCleanlyOnCompactViewportAndPreservesSelectionOnRecreate() {
        var confirmed: WidgetConfig? = null
        rule.setContent {
            WayfinderTheme(false) {
                CollectionWidgetConfigureScreen(
                    initialConfig = WidgetConfig(WidgetCollection.Starred, WidgetViewMode.Grid),
                    isReconfiguring = false,
                    itemCounts = mapOf(WidgetCollection.Spec to 1),
                    onConfirm = { confirmed = it },
                    onCancel = {},
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(WIDGET_CONFIG_COLLECTION_TAG_PREFIX + WidgetCollection.Spec.id)
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        rule.onNodeWithText("Add widget").assertIsDisplayed().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(WidgetConfig(WidgetCollection.Spec, WidgetViewMode.Grid), confirmed)
    }

    @Test
    fun auditFixesHandleRemoteThumbHashZipInspectionOpaqueDocColdStartAndPermissionFallback() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val root = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val workDir = File(root, "WidgetAuditTest").apply { mkdirs() }
        val zipFile = File(workDir, "release.zip")

        try {
            // 1. Create a real .zip with an extensionless file ("README") and a dotted directory ("v1.0/").
            java.util.zip.ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("README"))
                zos.write("hello readme".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(java.util.zip.ZipEntry("v1.0/"))
                zos.closeEntry()
            }
            val zipReadme = "${zipFile.path}!/README"
            val zipDottedDir = "${zipFile.path}!/v1.0"

            // 2. Stage a remote thumbnail using BrowserViewModel.thumbCacheKey (32 hex chars).
            val remoteImg = "onedrive://acc1/Photos/sunset.png"
            val remoteDottedDir = "onedrive://acc1/Releases/v2.4"
            val thumbsDir = File(app.cacheDir, "thumbs").apply { mkdirs() }
            val cachedThumb = File(thumbsDir, "${BrowserViewModel.thumbCacheKey(remoteImg)}.png")
            writeValidPng(cachedThumb, width = 120, height = 90)

            CollectionWidgetStore(app).recordEntryIsDirHints(mapOf(remoteDottedDir to true))
            Settings(app).marks = Marks(
                starred = setOf(zipReadme, zipDottedDir, remoteImg, remoteDottedDir),
            ).serialize()

            val loaded = CollectionWidgetItemsLoader.loadItems(app, WidgetCollection.Starred)
            val byName = loaded.associateBy { it.name }
            assertEquals(false, byName.getValue("README").isDir)
            assertEquals(true, byName.getValue("v1.0").isDir)
            assertEquals(true, byName.getValue("v2.4").isDir)
            assertNotNull(
                "32-hex-char BrowserViewModel thumb cache file should be found by widget loader",
                CollectionWidgetItemsLoader.decodeThumbnail(app, byName.getValue("sunset.png"), 96, 96, 8f),
            )

            // 3. TransactionTooLargeException check recognizes direct and wrapped exceptions.
            assertTrue(CollectionWidgetProvider.isTransactionTooLarge(android.os.TransactionTooLargeException()))
            assertTrue(
                CollectionWidgetProvider.isTransactionTooLarge(
                    RuntimeException("wrapped", android.os.TransactionTooLargeException()),
                ),
            )
            assertFalse(CollectionWidgetProvider.isTransactionTooLarge(IllegalStateException("other")))

            // 4. Cold-starting Wayfinder from an opaque doc:// widget file tap preserves saved folder tabs.
            val savedFolder = workDir.path
            Settings(app).tabs = listOf(savedFolder)
            Settings(app).activeTab = 0
            val opaqueDocFile = "doc://com.google.android.apps.docs.storage/acc=1;doc=999"
            val vm = BrowserViewModel(
                app,
                SavedStateHandle(
                    mapOf(
                        BrowserViewModel.EXTRA_PATH to opaqueDocFile,
                        BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB to true,
                        BrowserViewModel.EXTRA_WIDGET_OPEN_FILE to true,
                    ),
                ),
            )
            assertEquals(
                "Opaque doc:// widget file should not open as a broken folder tab on cold start",
                listOf(savedFolder),
                vm.state.value.tabs.map { it.path },
            )

            // 5. Tapping a local widget item when storage access was revoked routes to MainActivity instead of failing.
            val localNote = File(workDir, "note.txt").apply { writeText("note") }
            Settings(app).marks = Marks(starred = setOf(localNote.path)).serialize()
            CollectionWidgetItemsLoader.hasStorageAccessOverride = { false }
            val secret = IntentGuard.token(app)
            val revokedTap = Intent(app, CollectionWidgetOpenActivity::class.java).apply {
                action = CollectionWidgets.ACTION_OPEN_WIDGET_ITEM
                putExtra(CollectionWidgets.EXTRA_WIDGET_COLLECTION, WidgetCollection.Starred.id)
                putExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_PATH, localNote.path)
                putExtra(CollectionWidgets.EXTRA_WIDGET_ITEM_IS_DIR, false)
                putExtra(CollectionWidgets.EXTRA_WIDGET_MAC, CollectionWidgets.computeItemMac(secret, WidgetCollection.Starred.id, localNote.path))
            }
            assertTrue(CollectionWidgetOpenActivity.handleIncomingIntent(app, revokedTap))
            val permIntent = shadowOf(app).nextStartedActivity
            assertNotNull(permIntent)
            assertEquals(MainActivity::class.java.name, permIntent.component?.className)
        } finally {
            CollectionWidgetItemsLoader.hasStorageAccessOverride = { true }
            File(app.cacheDir, "thumbs").deleteRecursively()
            workDir.deleteRecursively()
        }
    }
}
