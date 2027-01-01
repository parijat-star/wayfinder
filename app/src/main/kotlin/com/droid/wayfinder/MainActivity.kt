// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder

import android.app.ActivityManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.WindowInsetsController
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.drawable.toDrawable
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SAVED_STATE_REGISTRY_OWNER_KEY
import androidx.lifecycle.VIEW_MODEL_STORE_OWNER_KEY
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.MutableCreationExtras
import com.droid.wayfinder.ui.AppRoot
import com.droid.wayfinder.data.ThemeMode
import com.droid.wayfinder.ui.BrowserViewModel
import com.droid.wayfinder.ui.SharedUi
import com.droid.wayfinder.ui.activeLocale
import com.droid.wayfinder.ui.theme.WayfinderTheme
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : ComponentActivity() {
    private var vmOrNull: BrowserViewModel? = null
    private var lastAppliedWindowBgArgb: Int? = null
    private var intentExtrasPrepared = false
    private var pendingExternalViewIntent: Intent? = null
    private var pendingExternalTargetPath: String? = null
    private var externalViewJob: Job? = null

    // Forward only the explicit set of extras read by BrowserViewModel after
    // prepareIntentExtras() runs IntentGuard.sanitize(), and return null until then so
    // unsanitized intent extras cannot populate SavedStateHandle.
    internal val sanitizedViewModelArgs: Bundle?
        get() {
            if (!intentExtrasPrepared) return null
            val src = runCatching { intent?.extras }.getOrNull() ?: return null
            return runCatching {
                Bundle().apply {
                    for (key in VM_BOOLEAN_EXTRAS) {
                        if (src.containsKey(key)) putBoolean(key, src.getBoolean(key, false))
                    }
                    for (key in VM_STRING_EXTRAS) {
                        src.getString(key)?.let { putString(key, it) }
                    }
                    src.getStringArray(BrowserViewModel.EXTRA_PICKER_MIME)?.let {
                        putStringArray(BrowserViewModel.EXTRA_PICKER_MIME, it)
                    }
                }.takeUnless { it.isEmpty }
            }.getOrNull()
        }

    override val defaultViewModelCreationExtras: CreationExtras
        get() {
            val base = super.defaultViewModelCreationExtras
            return MutableCreationExtras().apply {
                base[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]?.let {
                    set(ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY, it)
                }
                base[SAVED_STATE_REGISTRY_OWNER_KEY]?.let { set(SAVED_STATE_REGISTRY_OWNER_KEY, it) }
                base[VIEW_MODEL_STORE_OWNER_KEY]?.let { set(VIEW_MODEL_STORE_OWNER_KEY, it) }
                sanitizedViewModelArgs?.let { set(DEFAULT_ARGS_KEY, it) }
            }
        }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        com.droid.wayfinder.ui.PointerSource.update(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null &&
            intent?.action == android.app.DownloadManager.ACTION_VIEW_DOWNLOADS &&
            com.droid.wayfinder.ui.OnboardingOpenWithBridge.consumeIfAwaiting(this)
        ) {
            finish()
            return
        }
        if (savedInstanceState == null && BooklightDirectOpener.tryHandleFromMainActivity(this, intent)) {
            return
        }
        PrivilegedDocumentsAlias.sync(this)
        if (!prepareIntentExtras(isInitialLaunch = savedInstanceState == null)) {
            finish()
            return
        }
        if (pendingExternalViewIntent != null) {
            intent?.putExtra(BrowserViewModel.EXTRA_NEW_WINDOW, true)
        }
        intentExtrasPrepared = true
        pendingExternalViewIntent?.let { deferred ->
            pendingExternalViewIntent = null
            launchAsyncExternalView(deferred, finishIfUnsupportedPlainGzip = true)
        }
        if (maybeRelaunchMaximizedForOnboarding(savedInstanceState)) {
            return
        }
        // Video frame decoding for thumbnails and Quick Look.
        runCatching {
            coil3.SingletonImageLoader.setSafe { ctx ->
                coil3.ImageLoader.Builder(ctx).components { add(coil3.video.VideoFrameDecoder.Factory()) }.build()
            }
        }
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        SharedUi.init(this)
        setContent {
            // Light / Dark / System setting (shared by all windows) drives both the theme and the caption bar.
            val mode by SharedUi.theme.collectAsState()
            val hideStatusBar by SharedUi.hideStatusBar.collectAsState()
            val systemDark = isSystemInDarkTheme()
            val dark = when (mode) { ThemeMode.System -> systemDark; ThemeMode.Light -> false; ThemeMode.Dark -> true }
            // Draw our tab strip into the desktop-mode caption bar instead of a separate system title bar.
            SideEffect {
                applyStatusBarVisibility(hideStatusBar)
                window.insetsController?.setSystemBarsAppearance(
                    if (dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                )
                if (Build.VERSION.SDK_INT >= 35) {
                    val c = window.insetsController
                    c?.setSystemBarsAppearance(
                        WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND,
                        WindowInsetsController.APPEARANCE_TRANSPARENT_CAPTION_BAR_BACKGROUND,
                    )
                    c?.setSystemBarsAppearance(
                        if (dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS,
                        WindowInsetsController.APPEARANCE_LIGHT_CAPTION_BARS,
                    )
                }
            }
            WayfinderTheme(dark) {
                val windowBgArgb = MaterialTheme.colorScheme.surfaceContainerLow.toArgb()
                SideEffect {
                    applyWindowAndTaskBackground(windowBgArgb)
                }
                val appSettings = remember { com.droid.wayfinder.data.Settings(this@MainActivity) }
                var granted by remember { mutableStateOf(hasAccess()) }
                val showWelcomeBeforeAccess = rememberSaveable {
                    !isPickerActivityIntent(intent) &&
                        !appSettings.onboardingCompleted &&
                        !appSettings.shownDefaultHandlerPrompt &&
                        !appSettings.onboardingAwaitingFileAccess &&
                        !appSettings.onboardingAtOpenWith
                }
                var sawPreAccessHost by rememberSaveable { mutableStateOf(!granted) }
                var attemptedGrant by rememberSaveable { mutableStateOf(false) }
                var returnedWithoutGrant by rememberSaveable { mutableStateOf(false) }
                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    PrivilegedDocumentsAlias.sync(this@MainActivity)
                    val nowGranted = hasAccess()
                    if (attemptedGrant && !nowGranted) {
                        returnedWithoutGrant = true
                    }
                    if (sawPreAccessHost && nowGranted) {
                        sawPreAccessHost = false
                        if (!isPickerActivityIntent(intent) &&
                            !appSettings.onboardingCompleted &&
                            !appSettings.shownDefaultHandlerPrompt
                        ) {
                            appSettings.onboardingAwaitingFileAccess = true
                        }
                    }
                    granted = nowGranted
                    applyStatusBarVisibility(SharedUi.hideStatusBar.value)
                    if (nowGranted &&
                        vmOrNull?.state?.value?.onboarding?.phase == com.droid.wayfinder.data.OnboardingPhase.OpenWith
                    ) {
                        if (com.droid.wayfinder.ui.OnboardingOpenWithBridge.consumeHandledSignal(this@MainActivity)) {
                            vmOrNull?.onboardingStartSpotlight()
                        } else {
                            com.droid.wayfinder.ui.OnboardingOpenWithBridge.disarmAwaiting(this@MainActivity)
                        }
                    }
                    vmOrNull?.refreshAll()
                }
                if (granted) {
                    val vm: BrowserViewModel by viewModels()
                    vmOrNull = vm
                    val activeLocaleTag = activeLocale().toLanguageTag()
                    androidx.compose.runtime.LaunchedEffect(vm, activeLocaleTag) {
                        vm.onLocaleChanged(activeLocaleTag)
                    }
                    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
                    androidx.compose.runtime.DisposableEffect(vm, lifecycleOwner) {
                        val lifecycle = lifecycleOwner.lifecycle
                        vm.setLiveWatchActive(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                            when (event) {
                                Lifecycle.Event.ON_START -> vm.setLiveWatchActive(true)
                                Lifecycle.Event.ON_STOP -> vm.setLiveWatchActive(false)
                                else -> {}
                            }
                        }
                        lifecycle.addObserver(observer)
                        onDispose {
                            lifecycle.removeObserver(observer)
                            vm.setLiveWatchActive(false)
                        }
                    }
                    androidx.compose.runtime.LaunchedEffect(vm) {
                        pendingExternalTargetPath?.let { target ->
                            pendingExternalTargetPath = null
                            if (vm.state.value.picker == null) {
                                vm.openExternalPath(target)
                            }
                        }
                        if (intent?.action == com.droid.wayfinder.data.AppShortcuts.ACTION_OPEN_SHORTCUT ||
                            intent?.action == com.droid.wayfinder.data.CollectionWidgets.ACTION_OPEN_WIDGET_COLLECTION ||
                            intent?.action == com.droid.wayfinder.data.CollectionWidgets.ACTION_OPEN_WIDGET_ITEM ||
                            intent?.action == com.droid.wayfinder.data.ShortcutWidgets.ACTION_OPEN_SHORTCUT_WIDGET ||
                            intent?.action == com.droid.wayfinder.data.BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM ||
                            intent?.action == com.droid.wayfinder.data.BooklightAppSearch.ACTION_BOOKLIGHT_SEARCH ||
                            intent?.action == com.droid.wayfinder.data.BooklightAppSearch.ACTION_BOOKLIGHT_COMMAND ||
                            intent?.action == Intent.ACTION_SEARCH
                        ) {
                            intent?.removeExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB)
                            intent?.removeExtra(BrowserViewModel.EXTRA_PATH)
                            intent?.removeExtra(BrowserViewModel.EXTRA_WIDGET_OPEN_FILE)
                            intent?.removeExtra(BrowserViewModel.EXTRA_INITIAL_SEARCH_QUERY)
                            intent?.removeExtra(BrowserViewModel.EXTRA_OPEN_DIRECT_TARGET)
                            intent?.removeExtra(BrowserViewModel.EXTRA_BOOKLIGHT_REVEAL)
                        }
                        val shouldAutoStartOnboarding = onboardingAutoStartOverride
                            ?: (hasAccessOverride == null ||
                                appSettings.onboardingAwaitingFileAccess ||
                                appSettings.onboardingAtOpenWith)
                        if (shouldAutoStartOnboarding) {
                            vm.maybeStartOnboarding()
                        }
                    }
                    AppRoot(vm)
                } else {
                    sawPreAccessHost = true
                    com.droid.wayfinder.ui.PreAccessOnboardingHost(
                        showWelcomeFirst = showWelcomeBeforeAccess,
                        returnedWithoutGrant = returnedWithoutGrant,
                        onGrantFileAccess = {
                            attemptedGrant = true
                            returnedWithoutGrant = false
                            if (!isPickerActivityIntent(intent) && !appSettings.onboardingCompleted) {
                                appSettings.onboardingAwaitingFileAccess = true
                            }
                            requestAccess()
                        },
                    )
                }
            }
        }
    }

    /**
     * The view model reads its options from the intent extras (SavedStateHandle), so picker requests
     * (GET_CONTENT / OPEN_DOCUMENT / PICK), VIEW_DOWNLOADS, and ACTION_VIEW are translated into those extras here.
     */
    private fun prepareIntentExtras(isInitialLaunch: Boolean = true): Boolean {
        pendingExternalViewIntent = null
        // Exported activity: other apps may send anything. Internal extras need our token (see IntentGuard).
        val i = IntentGuard.sanitize(this, intent ?: return true).also { if (it !== intent) intent = it }
        try {
            when (i.action) {
                Intent.ACTION_GET_CONTENT, Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_PICK -> {
                    val mimes = (runCatching { i.getStringArrayExtra(Intent.EXTRA_MIME_TYPES) }.getOrNull())
                        ?.filter { !it.isNullOrBlank() }?.take(64)?.map { it.take(255) }
                        ?.takeIf { it.isNotEmpty() } ?: listOfNotNull(i.type)
                    i.putExtra(BrowserViewModel.EXTRA_PICKER, true)
                    i.putExtra(BrowserViewModel.EXTRA_PICKER_MODE, com.droid.wayfinder.data.PickerMode.OpenFile.name)
                    i.putExtra(BrowserViewModel.EXTRA_PICKER_MULTIPLE, runCatching { i.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false) }.getOrDefault(false))
                    i.putExtra(BrowserViewModel.EXTRA_PICKER_MIME, mimes.toTypedArray())
                }
                Intent.ACTION_OPEN_DOCUMENT_TREE -> {
                    i.putExtra(BrowserViewModel.EXTRA_PICKER, true)
                    i.putExtra(BrowserViewModel.EXTRA_PICKER_MODE, com.droid.wayfinder.data.PickerMode.OpenTree.name)
                }
                Intent.ACTION_CREATE_DOCUMENT -> {
                    val title = runCatching { i.getStringExtra(Intent.EXTRA_TITLE) }.getOrNull()
                        ?.takeIf { it.isNotBlank() }?.take(255) ?: getString(R.string.untitled_file_default)
                    val mimes = listOfNotNull(i.type?.takeIf { it.isNotBlank() })
                    i.putExtra(BrowserViewModel.EXTRA_PICKER, true)
                    i.putExtra(BrowserViewModel.EXTRA_PICKER_MODE, com.droid.wayfinder.data.PickerMode.CreateDocument.name)
                    i.putExtra(BrowserViewModel.EXTRA_PICKER_TITLE, title)
                    i.putExtra(BrowserViewModel.EXTRA_PICKER_MIME, mimes.toTypedArray())
                }
                "android.provider.action.BROWSE", "android.provider.action.MANAGE_DOCUMENT" -> {
                    if (PrivilegedDocumentsAlias.hasManageDocuments(this)) {
                        if (requiresAsyncExternalResolution(i)) {
                            if (isInitialLaunch) {
                                pendingExternalViewIntent = Intent(i)
                            }
                        } else {
                            val targetPath = externalTargetPath(i)
                            if (targetPath != null) {
                                i.putExtra(BrowserViewModel.EXTRA_NEW_WINDOW, true)
                                i.putExtra(BrowserViewModel.EXTRA_PATH, targetPath)
                            }
                        }
                    }
                }
                Intent.ACTION_VIEW, android.app.DownloadManager.ACTION_VIEW_DOWNLOADS -> {
                    if (requiresAsyncExternalResolution(i)) {
                        if (isInitialLaunch) {
                            pendingExternalViewIntent = Intent(i)
                        }
                    } else {
                        // Opened like an extra window so the main window's saved tabs stay untouched.
                        // File targets (e.g. an .apk) open their enclosing folder with the file selected (see BrowserViewModel).
                        val targetPath = externalTargetPath(i)
                        if (targetPath != null) {
                            i.putExtra(BrowserViewModel.EXTRA_NEW_WINDOW, true)
                            i.putExtra(BrowserViewModel.EXTRA_PATH, targetPath)
                        } else if (isInitialLaunch && isUnsupportedPlainGzipViewIntent(this, i)) {
                            showUnsupportedPlainGzipToast(this)
                            return false
                        }
                    }
                }
                com.droid.wayfinder.data.AppShortcuts.ACTION_OPEN_SHORTCUT -> {
                    if (isInitialLaunch) {
                        val targetPath = AppShortcutSync.resolveIncomingShortcut(this, i)
                        if (targetPath != null) {
                            i.putExtra(BrowserViewModel.EXTRA_PATH, targetPath)
                            i.putExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, true)
                            IntentGuard.sign(this, i)
                        }
                    }
                }
                com.droid.wayfinder.data.BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM -> {
                    if (isInitialLaunch) {
                        val resolved = BooklightAppSearchSync.resolveIncomingLaunch(this, i)
                        if (resolved != null) {
                            i.putExtra(BrowserViewModel.EXTRA_PATH, resolved.path)
                            i.putExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, true)
                            if (resolved.revealInFolder) {
                                i.putExtra(BrowserViewModel.EXTRA_BOOKLIGHT_REVEAL, true)
                            } else {
                                i.putExtra(BrowserViewModel.EXTRA_OPEN_DIRECT_TARGET, resolved.path)
                            }
                            IntentGuard.sign(this, i)
                        }
                    }
                }
                com.droid.wayfinder.data.BooklightAppSearch.ACTION_BOOKLIGHT_SEARCH,
                Intent.ACTION_SEARCH -> {
                    if (isInitialLaunch) {
                        val rawQuery = runCatching { i.getStringExtra(com.droid.wayfinder.data.BooklightAppSearch.EXTRA_BOOKLIGHT_QUERY) }.getOrNull()
                            ?: runCatching { i.getStringExtra(android.app.SearchManager.QUERY) }.getOrNull()
                        val cleanQuery = com.droid.wayfinder.data.BooklightAppSearch.sanitizeQuery(rawQuery)
                        if (cleanQuery != null) {
                            i.putExtra(BrowserViewModel.EXTRA_INITIAL_SEARCH_QUERY, cleanQuery)
                            IntentGuard.sign(this, i)
                        }
                    }
                }
                com.droid.wayfinder.data.BooklightAppSearch.ACTION_BOOKLIGHT_COMMAND -> {
                    if (isInitialLaunch) {
                        val cmdTarget = runCatching { i.getStringExtra(com.droid.wayfinder.data.BooklightAppSearch.EXTRA_BOOKLIGHT_TARGET) }.getOrNull()
                        if (cmdTarget.equals(com.droid.wayfinder.data.BooklightAppSearch.CMD_NEW_WINDOW, ignoreCase = true)) {
                            i.putExtra(BrowserViewModel.EXTRA_NEW_WINDOW, true)
                            IntentGuard.sign(this, i)
                        } else {
                            val destPath = BooklightAppSearchSync.resolveBooklightCommandPath(cmdTarget)
                            if (destPath != null) {
                                i.putExtra(BrowserViewModel.EXTRA_PATH, destPath)
                                i.putExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, true)
                                IntentGuard.sign(this, i)
                            }
                        }
                    }
                }
                com.droid.wayfinder.data.CollectionWidgets.ACTION_OPEN_WIDGET_COLLECTION -> {
                    if (isInitialLaunch) {
                        val collection = resolveIncomingWidgetCollection(this, i)
                        if (collection != null) {
                            i.putExtra(BrowserViewModel.EXTRA_PATH, collection.path)
                            i.putExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, true)
                        }
                    }
                }
                com.droid.wayfinder.data.CollectionWidgets.ACTION_OPEN_WIDGET_ITEM -> {
                    if (isInitialLaunch) {
                        val item = resolveIncomingWidgetItem(this, i)
                        if (item != null) {
                            i.putExtra(BrowserViewModel.EXTRA_PATH, item.path)
                            i.putExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, true)
                            if (item.openFile) {
                                i.putExtra(BrowserViewModel.EXTRA_WIDGET_OPEN_FILE, true)
                            }
                        }
                    }
                }
                com.droid.wayfinder.data.ShortcutWidgets.ACTION_OPEN_SHORTCUT_WIDGET -> {
                    if (isInitialLaunch) {
                        val item = resolveIncomingShortcutWidget(this, i)
                        if (item != null) {
                            i.putExtra(BrowserViewModel.EXTRA_PATH, item.path)
                            i.putExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, true)
                            if (item.openFile) {
                                i.putExtra(BrowserViewModel.EXTRA_WIDGET_OPEN_FILE, true)
                            }
                        }
                    }
                }
                Intent.ACTION_MAIN -> {
                    if ((i.flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK) != 0 &&
                        !i.getBooleanExtra(EXTRA_ONBOARDING_MAXIMIZED, false)
                    ) {
                        i.putExtra(BrowserViewModel.EXTRA_NEW_WINDOW, true)
                    }
                }
            }
        } catch (_: Exception) {
            intent = Intent(i.action)
        }
        return true
    }

    override fun onProvideKeyboardShortcuts(
        data: MutableList<KeyboardShortcutGroup>?,
        menu: Menu?,
        deviceId: Int,
    ) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        val vm = vmOrNull ?: return
        data?.addAll(com.droid.wayfinder.data.KeyboardShortcuts.toSystemGroups(this, dualPane = vm.state.value.dualPane))
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyStatusBarVisibility(SharedUi.hideStatusBar.value)
        }
    }

    /**
     * Syncs the window backing drawable and [ActivityManager.TaskDescription] background color
     * with Wayfinder's active tonal/dynamic surface color. WM Shell reads
     * `taskDescription.backgroundColor` for the freeform backing surface during fluid resizing
     * and for `ResizeVeil` light/dark theme polarity during veiled resizing. Deduplicated by
     * opaque ARGB value so frame-by-frame drag-resizing incurs zero allocations or Binder IPCs.
     */
    internal fun applyWindowAndTaskBackground(colorArgb: Int) {
        val opaqueArgb = colorArgb or (0xFF shl 24)
        if (lastAppliedWindowBgArgb == opaqueArgb) return
        lastAppliedWindowBgArgb = opaqueArgb
        window.setBackgroundDrawable(opaqueArgb.toDrawable())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setTaskDescription(
                ActivityManager.TaskDescription.Builder()
                    .setBackgroundColor(opaqueArgb)
                    .setPrimaryColor(opaqueArgb)
                    .build(),
            )
        }
    }

    internal fun applyStatusBarVisibility(hide: Boolean) {
        val hasDesktopCaption = window.decorView.rootWindowInsets
            ?.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.captionBar())
            ?.top?.let { it > 0 } == true
        val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hide && !hasDesktopCaption) {
            controller.hide(androidx.core.view.WindowInsetsCompat.Type.statusBars())
        } else {
            controller.show(androidx.core.view.WindowInsetsCompat.Type.statusBars())
        }
    }

    private fun hasAccess(): Boolean = hasAccessNow(this)

    /**
     * On Googlebooks and other large-screen desktop-windowing devices, first-run onboarding looks
     * best in a maximized window without forcing regular subsequent launches to always maximize.
     * When the initial unmaximized task opens before onboarding is complete, relaunch once into a
     * fresh maximized root task via [android.app.ActivityOptions.setLaunchBounds] and remove the
     * transient unmaximized task.
     */
    private fun maybeRelaunchMaximizedForOnboarding(savedInstanceState: Bundle?): Boolean {
        if (savedInstanceState != null) return false
        val appSettings = com.droid.wayfinder.data.Settings(this)
        val i = intent
        val isPicker = isPickerActivityIntent(i) || i?.getBooleanExtra(BrowserViewModel.EXTRA_PICKER, false) == true
        val isSecondaryOrExternal = (i?.action != null && i.action != Intent.ACTION_MAIN) ||
            i?.data != null ||
            i?.clipData != null ||
            i?.getBooleanExtra(BrowserViewModel.EXTRA_NEW_WINDOW, false) == true ||
            i?.getBooleanExtra(BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB, false) == true ||
            i?.getStringExtra(BrowserViewModel.EXTRA_PATH) != null ||
            i?.getStringExtra(com.droid.wayfinder.data.EXTRA_TEAR_SESSION_ID) != null
        val alreadyAttempted = i?.getBooleanExtra(EXTRA_ONBOARDING_MAXIMIZED, false) == true
        val alreadyPromptedLegacy = appSettings.shownDefaultHandlerPrompt &&
            !appSettings.onboardingAwaitingFileAccess &&
            !appSettings.onboardingAtOpenWith
        val snapshot = readDesktopWindowSnapshot()
        val targetBounds = com.droid.wayfinder.data.computeFirstRunMaximizeLaunchBounds(
            onboardingCompleted = appSettings.onboardingCompleted,
            isPickerIntent = isPicker,
            isSecondaryOrExternalLaunch = isSecondaryOrExternal,
            alreadyAttemptedMaximizedLaunch = alreadyAttempted,
            isInMultiWindowMode = snapshot.isInMultiWindowMode,
            supportsDesktopFreeform = snapshot.supportsDesktopFreeform,
            smallestDisplayWidthDp = snapshot.smallestDisplayWidthDp,
            currentBounds = snapshot.currentBounds,
            stableMaxBounds = snapshot.stableMaxBounds,
            isChromeOsArc = snapshot.isChromeOsArc,
            alreadyPromptedLegacyDefaultHandler = alreadyPromptedLegacy,
        ) ?: return false

        val relaunch = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            putExtra(EXTRA_ONBOARDING_MAXIMIZED, true)
        }
        IntentGuard.sign(this, relaunch)
        val opts = android.app.ActivityOptions.makeBasic().apply {
            setLaunchBounds(android.graphics.Rect(targetBounds.left, targetBounds.top, targetBounds.right, targetBounds.bottom))
            if (snapshot.displayId != android.view.Display.INVALID_DISPLAY) {
                setLaunchDisplayId(snapshot.displayId)
            }
        }
        val launched = runCatching {
            startActivity(relaunch, opts.toBundle())
            true
        }.getOrDefault(false)
        if (!launched) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
        finishAndRemoveTask()
        return true
    }

    private fun readDesktopWindowSnapshot(): DesktopWindowSnapshot {
        firstRunDesktopSnapshotOverride?.let { return it() }
        val wm = windowManager
        val curMetrics = wm.currentWindowMetrics
        val maxMetrics = wm.maximumWindowMetrics
        val curRect = curMetrics.bounds
        val maxRect = maxMetrics.bounds
        val stableInsets = maxMetrics.windowInsets.getInsetsIgnoringVisibility(
            android.view.WindowInsets.Type.statusBars() or
                android.view.WindowInsets.Type.navigationBars() or
                android.view.WindowInsets.Type.displayCutout(),
        )
        val rawStable = com.droid.wayfinder.data.WindowPixelBounds(
            left = maxRect.left + stableInsets.left,
            top = maxRect.top + stableInsets.top,
            right = maxRect.right - stableInsets.right,
            bottom = maxRect.bottom - stableInsets.bottom,
        )
        val stableBounds = if (rawStable.isEmpty) {
            com.droid.wayfinder.data.WindowPixelBounds(maxRect.left, maxRect.top, maxRect.right, maxRect.bottom)
        } else {
            rawStable
        }
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val smallestDisplayWidthDp = minOf(maxRect.width(), maxRect.height()) / density
        val pm = packageManager
        val isChromeOsArc = pm.hasSystemFeature("org.chromium.arc") ||
            pm.hasSystemFeature("org.chromium.arc.device_management")
        val captionTop = curMetrics.windowInsets.getInsetsIgnoringVisibility(
            android.view.WindowInsets.Type.captionBar(),
        ).top
        val supportsDesktopFreeform =
            pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_FREEFORM_WINDOW_MANAGEMENT) ||
                isChromeOsArc ||
                captionTop > 0
        val displayId = runCatching { display?.displayId ?: android.view.Display.INVALID_DISPLAY }
            .getOrDefault(android.view.Display.INVALID_DISPLAY)
        return DesktopWindowSnapshot(
            isInMultiWindowMode = isInMultiWindowMode,
            supportsDesktopFreeform = supportsDesktopFreeform,
            smallestDisplayWidthDp = smallestDisplayWidthDp,
            currentBounds = com.droid.wayfinder.data.WindowPixelBounds(
                curRect.left,
                curRect.top,
                curRect.right,
                curRect.bottom,
            ),
            stableMaxBounds = stableBounds,
            isChromeOsArc = isChromeOsArc,
            displayId = displayId,
        )
    }

    /** Location requested by an external "show/open this" intent, or null if [i] isn't one. */
    private fun externalTargetPath(i: Intent): String? = externalTargetPath(this, i)

    private fun requiresAsyncExternalResolution(i: Intent): Boolean {
        val action = i.action
        if (action == "android.provider.action.BROWSE" || action == "android.provider.action.MANAGE_DOCUMENT") {
            if (!PrivilegedDocumentsAlias.hasManageDocuments(this)) return false
        } else if (action != Intent.ACTION_VIEW) {
            return false
        }
        return runCatching { i.data?.scheme.equals("content", ignoreCase = true) }.getOrDefault(false)
    }

    private fun launchAsyncExternalView(
        incoming: Intent,
        finishIfUnsupportedPlainGzip: Boolean,
    ) {
        externalViewJob?.cancel()
        pendingExternalTargetPath = null
        val snapshot = Intent(incoming)
        externalViewJob = lifecycleScope.launch {
            val target = withTimeoutOrNull(EXTERNAL_VIEW_TIMEOUT_MS) {
                runInterruptible(Dispatchers.IO) {
                    runCatching { externalTargetPath(this@MainActivity, snapshot) }.getOrNull()
                }
            }
            if (target != null) {
                val vm = vmOrNull
                if (vm != null) {
                    if (vm.state.value.picker == null) {
                        vm.openExternalPath(target)
                    }
                } else {
                    pendingExternalTargetPath = target
                }
                return@launch
            }
            val unsupportedGz = withTimeoutOrNull(EXTERNAL_VIEW_TIMEOUT_MS) {
                runInterruptible(Dispatchers.IO) {
                    runCatching { isUnsupportedPlainGzipViewIntent(this@MainActivity, snapshot) }.getOrDefault(false)
                }
            } == true
            if (unsupportedGz) {
                showUnsupportedPlainGzipToast(this@MainActivity)
                if (finishIfUnsupportedPlainGzip) {
                    finish()
                }
            } else if (!finishIfUnsupportedPlainGzip) {
                vmOrNull?.refreshAll()
            }
        }
    }

    internal data class DesktopWindowSnapshot(
        val isInMultiWindowMode: Boolean,
        val supportsDesktopFreeform: Boolean,
        val smallestDisplayWidthDp: Float,
        val currentBounds: com.droid.wayfinder.data.WindowPixelBounds,
        val stableMaxBounds: com.droid.wayfinder.data.WindowPixelBounds,
        val isChromeOsArc: Boolean,
        val displayId: Int = android.view.Display.INVALID_DISPLAY,
    )

    companion object {
        internal const val EXTRA_ONBOARDING_MAXIMIZED = "com.droid.wayfinder.extra.ONBOARDING_MAXIMIZED"
        internal var hasAccessOverride: (() -> Boolean)? = null
        internal var onboardingAutoStartOverride: Boolean? = null
        internal var firstRunDesktopSnapshotOverride: (() -> DesktopWindowSnapshot)? = null

        internal const val MAX_VIEW_ARCHIVE_TOTAL_BYTES = 512L * 1024 * 1024
        private const val EXTERNAL_VIEW_TIMEOUT_MS = 30_000L
        private val viewArchiveLock = Any()
        private val activeStagingDirs = HashSet<String>()

        internal fun hasAccessNow(context: android.content.Context): Boolean =
            hasAccessOverride?.invoke() ?: runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)

        private val ARCHIVE_MIMES = setOf(
            "application/zip",
            "application/x-zip-compressed",
            "application/gzip",
            "application/x-gzip",
            "application/x-tar",
            "application/x-gtar",
            "application/x-gtar-compressed",
        )

        internal fun isSupportedArchiveName(name: String): Boolean {
            val lower = name.lowercase()
            return lower.endsWith(".zip") || lower.endsWith(".tar.gz") || lower.endsWith(".tgz") || lower.endsWith(".tar")
        }

        internal const val APK_MIME = "application/vnd.android.package-archive"

        /** True only for monolithic `.apk` files that Android's platform PackageInstaller can parse directly. */
        internal fun isSingleApkName(name: String): Boolean {
            val t = name.trim()
            return t.length > 4 && t.endsWith(".apk", ignoreCase = true)
        }

        internal fun isApkName(name: String): Boolean {
            val lower = name.lowercase()
            return lower.endsWith(".apk") || lower.endsWith(".apks") || lower.endsWith(".xapk") || lower.endsWith(".apkm")
        }

        /**
         * Resolves an incoming [Intent.ACTION_VIEW] / BROWSE data URI into a navigable Wayfinder path:
         * a folder, an inline archive root `path!`, or a file (e.g. an .apk). File paths are opened by
         * [BrowserViewModel] as their enclosing folder with the file selected.
         */
        internal fun resolveViewTargetPath(
            context: android.content.Context,
            uri: Uri?,
            mimeType: String? = null,
            primaryStorageRoot: String = runCatching { Environment.getExternalStorageDirectory().path }.getOrDefault("/storage/emulated/0"),
        ): String? {
            if (uri == null) return null
            val rawTarget = when (uri.scheme?.lowercase()) {
                "file" -> uri.path?.takeIf { it.startsWith("/") && !it.contains('\u0000') }
                "content" -> {
                    val auth = uri.authority
                    if (auth.isNullOrBlank() || auth.contains('@') || auth.contains('\u0000') ||
                        isOwnFileProvider(context, uri)
                    ) {
                        return null
                    }
                    val bridged = com.droid.wayfinder.data.SystemDocumentsBridge.toWayfinderPath(uri, primaryStorageRoot)
                    val trustedBridged = when {
                        bridged != null && com.droid.wayfinder.data.FsPath.isDoc(bridged) ->
                            bridged.takeIf { isTrustedDocPath(context, it) }
                        bridged != null -> bridged
                        else -> extractDocumentId(uri)?.let { docId ->
                            com.droid.wayfinder.data.SystemDocumentsBridge.localPathForRelativeDocId(docId, primaryStorageRoot)
                                ?: "doc://$auth/$docId".takeIf {
                                    auth != com.droid.wayfinder.data.SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY &&
                                        !docId.startsWith("raw:/") &&
                                        !docId.contains('\u0000') &&
                                        isTrustedDocPath(context, it)
                                }
                        }
                    }
                    trustedBridged
                        ?: extractDocumentId(uri)?.let { docId ->
                            com.droid.wayfinder.data.SystemDocumentsBridge.localPathForRelativeDocId(docId, primaryStorageRoot)
                        }
                        ?: localPathForContentUri(context, uri, primaryStorageRoot)
                }
                else -> null
            }
            // Providers that mirror shared storage with relative-path document IDs (e.g. Antigravity's
            // `doc://…antigravity.documents/antigravity/scratch/…/apk/debug`) can't be listed without a grant:
            // open the same folder (or file) on shared storage instead.
            val mappedTarget = rawTarget?.takeIf { com.droid.wayfinder.data.FsPath.isDoc(it) }?.let { doc ->
                val docId = doc.removePrefix("doc://").substringAfter('/', "")
                com.droid.wayfinder.data.SystemDocumentsBridge.localPathForRelativeDocId(docId, primaryStorageRoot)
            } ?: rawTarget
            return resolveTarget(context, mappedTarget, uri, mimeType, primaryStorageRoot)?.takeIf { !it.contains('\u0000') }
        }

        /**
         * Routes a "show/open this location" intent (folder, file, .apk) delivered to an already-running window.
         * Returns true when [vm] was navigated.
         */
        internal fun externalTargetPath(context: android.content.Context, i: Intent): String? = when (i.action) {
            "android.provider.action.BROWSE", "android.provider.action.MANAGE_DOCUMENT" ->
                if (PrivilegedDocumentsAlias.hasManageDocuments(context)) {
                    resolveViewTargetPath(context, i.data, i.type)
                } else {
                    null
                }
            Intent.ACTION_VIEW ->
                resolveViewTargetPath(context, i.data, i.type)
            android.app.DownloadManager.ACTION_VIEW_DOWNLOADS ->
                java.io.File(Environment.getExternalStorageDirectory(), Environment.DIRECTORY_DOWNLOADS).path
            else -> null
        }

        private val VM_BOOLEAN_EXTRAS = arrayOf(
            BrowserViewModel.EXTRA_NEW_WINDOW,
            BrowserViewModel.EXTRA_OPEN_IN_NEW_TAB,
            BrowserViewModel.EXTRA_USER_PATH,
            BrowserViewModel.EXTRA_WIDGET_OPEN_FILE,
            BrowserViewModel.EXTRA_PICKER,
            BrowserViewModel.EXTRA_PICKER_MULTIPLE,
        )

        private val VM_STRING_EXTRAS = arrayOf(
            BrowserViewModel.EXTRA_PATH,
            BrowserViewModel.EXTRA_PICKER_MODE,
            BrowserViewModel.EXTRA_PICKER_TITLE,
            com.droid.wayfinder.data.EXTRA_TEAR_SESSION_ID,
            com.droid.wayfinder.data.EXTRA_TEAR_LAUNCH_SECRET,
        )

        private val PICKER_ACTIONS = setOf(
            Intent.ACTION_GET_CONTENT,
            Intent.ACTION_OPEN_DOCUMENT,
            Intent.ACTION_PICK,
            Intent.ACTION_OPEN_DOCUMENT_TREE,
            Intent.ACTION_CREATE_DOCUMENT,
        )

        internal fun isPickerActivityIntent(intent: Intent?): Boolean {
            if (intent == null) return false
            if (intent.action in PICKER_ACTIONS) return true
            return runCatching { intent.getBooleanExtra(BrowserViewModel.EXTRA_PICKER, false) }.getOrDefault(false)
        }

        internal data class ResolvedWidgetItemIntent(val path: String, val openFile: Boolean)

        internal fun resolveIncomingWidgetCollection(
            context: android.content.Context,
            intent: Intent,
        ): com.droid.wayfinder.data.WidgetCollection? {
            if (intent.action != com.droid.wayfinder.data.CollectionWidgets.ACTION_OPEN_WIDGET_COLLECTION) return null
            val colId = runCatching {
                intent.getStringExtra(com.droid.wayfinder.data.CollectionWidgets.EXTRA_WIDGET_COLLECTION)
            }.getOrNull()
            val mac = runCatching {
                intent.getStringExtra(com.droid.wayfinder.data.CollectionWidgets.EXTRA_WIDGET_MAC)
            }.getOrNull()
            return com.droid.wayfinder.data.CollectionWidgets.resolveCollectionTarget(
                secretKey = IntentGuard.token(context),
                collectionId = colId,
                presentedMac = mac,
            )
        }

        internal fun resolveIncomingWidgetItem(
            context: android.content.Context,
            intent: Intent,
        ): ResolvedWidgetItemIntent? {
            if (intent.action != com.droid.wayfinder.data.CollectionWidgets.ACTION_OPEN_WIDGET_ITEM) return null
            val colId = runCatching {
                intent.getStringExtra(com.droid.wayfinder.data.CollectionWidgets.EXTRA_WIDGET_COLLECTION)
            }.getOrNull()
            val path = runCatching {
                intent.getStringExtra(com.droid.wayfinder.data.CollectionWidgets.EXTRA_WIDGET_ITEM_PATH)
            }.getOrNull()
            val mac = runCatching {
                intent.getStringExtra(com.droid.wayfinder.data.CollectionWidgets.EXTRA_WIDGET_MAC)
            }.getOrNull()
            val openFileHint = runCatching {
                intent.getBooleanExtra(com.droid.wayfinder.data.CollectionWidgets.EXTRA_WIDGET_OPEN_FILE, false)
            }.getOrDefault(false)
            val marks = com.droid.wayfinder.widget.CollectionWidgetItemsLoader.loadMarks(context)
            val trash = com.droid.wayfinder.widget.CollectionWidgetItemsLoader.trashRoot()
            val resolved = com.droid.wayfinder.data.CollectionWidgets.resolveItemTarget(
                secretKey = IntentGuard.token(context),
                collectionId = colId,
                itemPath = path,
                presentedMac = mac,
                marks = marks,
                trashRoot = trash,
                isDirHint = !openFileHint,
                isSafeLocalPath = { p -> com.droid.wayfinder.widget.CollectionWidgetItemsLoader.isSafeLocalPath(context, p) },
                isLocalDirectory = { p -> runCatching { java.io.File(p).isDirectory }.getOrDefault(false) },
            ) ?: return null
            return when (resolved) {
                is com.droid.wayfinder.data.WidgetItemAction.OpenLocalFile ->
                    ResolvedWidgetItemIntent(resolved.path, openFile = false)
                is com.droid.wayfinder.data.WidgetItemAction.OpenInWayfinder ->
                    ResolvedWidgetItemIntent(resolved.path, openFile = resolved.openFile)
            }
        }

        internal fun resolveIncomingShortcutWidget(
            context: android.content.Context,
            intent: Intent,
        ): ResolvedWidgetItemIntent? {
            if (intent.action != com.droid.wayfinder.data.ShortcutWidgets.ACTION_OPEN_SHORTCUT_WIDGET) return null
            val appWidgetId = runCatching {
                intent.getIntExtra(
                    com.droid.wayfinder.data.ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_ID,
                    android.appwidget.AppWidgetManager.INVALID_APPWIDGET_ID,
                )
            }.getOrDefault(android.appwidget.AppWidgetManager.INVALID_APPWIDGET_ID)
            val path = runCatching {
                intent.getStringExtra(com.droid.wayfinder.data.ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_PATH)
            }.getOrNull()
            val mac = runCatching {
                intent.getStringExtra(com.droid.wayfinder.data.ShortcutWidgets.EXTRA_SHORTCUT_WIDGET_MAC)
            }.getOrNull()
            val stored = com.droid.wayfinder.widget.ShortcutWidgetStore(context).load(appWidgetId)
            val trash = com.droid.wayfinder.widget.CollectionWidgetItemsLoader.trashRoot()
            val resolved = com.droid.wayfinder.data.ShortcutWidgets.resolveTarget(
                secretKey = IntentGuard.token(context),
                appWidgetId = appWidgetId,
                targetPath = path,
                presentedMac = mac,
                storedConfig = stored,
                trashRoot = trash,
                isSafeLocalPath = { p -> com.droid.wayfinder.widget.CollectionWidgetItemsLoader.isSafeLocalPath(context, p) },
                isLocalDirectory = { p -> runCatching { java.io.File(p).isDirectory }.getOrDefault(false) },
            ) ?: return null
            return when (resolved) {
                is com.droid.wayfinder.data.ShortcutWidgetAction.OpenLocalFile ->
                    ResolvedWidgetItemIntent(resolved.path, openFile = false)
                is com.droid.wayfinder.data.ShortcutWidgetAction.OpenInWayfinder ->
                    ResolvedWidgetItemIntent(resolved.path, openFile = resolved.openFile)
            }
        }

        private fun launchShortcutInSeparateWindow(
            context: android.content.Context,
            targetPath: String,
            openWidgetFile: Boolean = false,
            openDirect: Boolean = false,
            booklightReveal: Boolean = false,
        ): Boolean {
            val out = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(BrowserViewModel.EXTRA_NEW_WINDOW, true)
                .putExtra(BrowserViewModel.EXTRA_PATH, targetPath)
                .apply {
                    if (openWidgetFile) {
                        putExtra(BrowserViewModel.EXTRA_WIDGET_OPEN_FILE, true)
                    }
                    if (openDirect) {
                        putExtra(BrowserViewModel.EXTRA_OPEN_DIRECT_TARGET, targetPath)
                    } else if (booklightReveal) {
                        putExtra(BrowserViewModel.EXTRA_BOOKLIGHT_REVEAL, true)
                    }
                }
            IntentGuard.sign(context, out)
            return runCatching {
                context.startActivity(out)
                true
            }.getOrDefault(false)
        }

        internal fun routeNewIntent(context: android.content.Context, intent: Intent, vm: BrowserViewModel?): Boolean {
            val i = runCatching { IntentGuard.sanitize(context, intent) }.getOrNull() ?: return false
            if (i.action == com.droid.wayfinder.data.AppShortcuts.ACTION_OPEN_SHORTCUT) {
                val target = runCatching { AppShortcutSync.resolveIncomingShortcut(context, i) }.getOrNull() ?: return false
                if (vm == null) return false
                if (vm.state.value.picker != null) {
                    return launchShortcutInSeparateWindow(context, target)
                }
                vm.openShortcutPath(target)
                return true
            }
            if (i.action == com.droid.wayfinder.data.CollectionWidgets.ACTION_OPEN_WIDGET_COLLECTION) {
                val collection = runCatching { resolveIncomingWidgetCollection(context, i) }.getOrNull() ?: return false
                if (vm == null) return false
                if (vm.state.value.picker != null) {
                    return launchShortcutInSeparateWindow(context, collection.path)
                }
                vm.openWidgetCollection(collection.path)
                return true
            }
            if (i.action == com.droid.wayfinder.data.CollectionWidgets.ACTION_OPEN_WIDGET_ITEM) {
                val item = runCatching { resolveIncomingWidgetItem(context, i) }.getOrNull() ?: return false
                if (vm == null) return false
                if (vm.state.value.picker != null) {
                    return launchShortcutInSeparateWindow(context, item.path, openWidgetFile = item.openFile)
                }
                vm.openWidgetTarget(item.path, item.openFile)
                return true
            }
            if (i.action == com.droid.wayfinder.data.ShortcutWidgets.ACTION_OPEN_SHORTCUT_WIDGET) {
                val item = runCatching { resolveIncomingShortcutWidget(context, i) }.getOrNull() ?: return false
                if (vm == null) return false
                if (vm.state.value.picker != null) {
                    return launchShortcutInSeparateWindow(context, item.path, openWidgetFile = item.openFile)
                }
                vm.openWidgetTarget(item.path, item.openFile)
                return true
            }
            if (i.action == com.droid.wayfinder.data.BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM) {
                val resolved = runCatching { BooklightAppSearchSync.resolveIncomingLaunch(context, i) }.getOrNull() ?: return false
                if (vm == null) return false
                if (vm.state.value.picker != null) {
                    return launchShortcutInSeparateWindow(
                        context = context,
                        targetPath = resolved.path,
                        openDirect = !resolved.revealInFolder,
                        booklightReveal = resolved.revealInFolder,
                    )
                }
                vm.openBooklightTarget(resolved.path, revealInFolder = resolved.revealInFolder)
                return true
            }
            val forwardedDirectTarget = runCatching { i.getStringExtra(BrowserViewModel.EXTRA_OPEN_DIRECT_TARGET) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
            val forwardedReveal = runCatching { i.getBooleanExtra(BrowserViewModel.EXTRA_BOOKLIGHT_REVEAL, false) }.getOrDefault(false)
            if (forwardedDirectTarget != null || forwardedReveal) {
                val targetPath = forwardedDirectTarget
                    ?: runCatching { i.getStringExtra(BrowserViewModel.EXTRA_PATH) }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: return false
                if (vm == null) return false
                if (vm.state.value.picker != null) {
                    return launchShortcutInSeparateWindow(
                        context = context,
                        targetPath = targetPath,
                        openDirect = !forwardedReveal,
                        booklightReveal = forwardedReveal,
                    )
                }
                vm.openBooklightTarget(targetPath, revealInFolder = forwardedReveal)
                return true
            }
            if (i.action == com.droid.wayfinder.data.BooklightAppSearch.ACTION_BOOKLIGHT_SEARCH || i.action == Intent.ACTION_SEARCH) {
                val rawQuery = runCatching { i.getStringExtra(com.droid.wayfinder.data.BooklightAppSearch.EXTRA_BOOKLIGHT_QUERY) }.getOrNull()
                    ?: runCatching { i.getStringExtra(android.app.SearchManager.QUERY) }.getOrNull()
                val cleanQuery = com.droid.wayfinder.data.BooklightAppSearch.sanitizeQuery(rawQuery) ?: return false
                if (vm == null || vm.state.value.picker != null) return false
                vm.openExternalSearch(cleanQuery)
                return true
            }
            if (i.action == com.droid.wayfinder.data.BooklightAppSearch.ACTION_BOOKLIGHT_COMMAND) {
                if (vm == null || vm.state.value.picker != null) return false
                val cmdTarget = runCatching { i.getStringExtra(com.droid.wayfinder.data.BooklightAppSearch.EXTRA_BOOKLIGHT_TARGET) }.getOrNull()
                if (cmdTarget.equals(com.droid.wayfinder.data.BooklightAppSearch.CMD_NEW_WINDOW, ignoreCase = true)) {
                    vm.newWindow()
                    return true
                }
                val destPath = BooklightAppSearchSync.resolveBooklightCommandPath(cmdTarget) ?: return false
                vm.openShortcutPath(destPath)
                return true
            }
            val tearSid = runCatching { i.getStringExtra(com.droid.wayfinder.data.EXTRA_TEAR_SESSION_ID) }.getOrNull()
            if (tearSid != null && vm != null) {
                val tearSecret = runCatching { i.getStringExtra(com.droid.wayfinder.data.EXTRA_TEAR_LAUNCH_SECRET) }.getOrNull()
                val handled = com.droid.wayfinder.data.TabTransferRegistry.routeTearToExistingWindow(
                    rawSessionId = tearSid,
                    rawLaunchSecret = tearSecret,
                    targetWindowId = vm.registeredWindowId,
                    targetOwnerId = vm.vmOwnerId,
                    targetIsPicker = vm.state.value.picker != null,
                    onAdopt = { claimed -> vm.adoptTransferredTab(claimed) },
                )
                if (handled) return true
            }
            if (vm?.state?.value?.picker != null) return false
            val target = runCatching { externalTargetPath(context, i) }.getOrNull()
            if (target == null) {
                if (isUnsupportedPlainGzipViewIntent(context, i)) {
                    showUnsupportedPlainGzipToast(context)
                    return true
                }
                return false
            }
            if (vm == null) return false
            vm.openExternalPath(target)
            return true
        }

        internal fun isUnsupportedPlainGzipViewIntent(context: android.content.Context, intent: Intent): Boolean {
            if (intent.action != Intent.ACTION_VIEW) return false
            val uri = intent.data ?: return false
            if (!uri.scheme.equals("content", ignoreCase = true) || isOwnFileProvider(context, uri)) {
                return false
            }
            val segName = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':').orEmpty()
            if (isSupportedArchiveName(segName)) return false
            val candidateName = queryDisplayName(context, uri) ?: segName
            return isPlainGzipName(candidateName)
        }

        private fun showUnsupportedPlainGzipToast(context: android.content.Context) {
            android.widget.Toast.makeText(
                context,
                context.getString(R.string.toast_plain_gzip_unsupported),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }

        internal fun isOwnFileProvider(context: android.content.Context, uri: Uri?): Boolean {
            if (uri == null || !uri.scheme.equals("content", ignoreCase = true)) return false
            val authority = uri.authority?.substringAfterLast('@') ?: return false
            return authority.equals("${context.packageName}.fileprovider", ignoreCase = true)
        }

        private fun isWithinIgnoreCase(root: String, path: String): Boolean {
            if (root.isBlank() || path.isBlank()) return false
            if (root.equals(path, ignoreCase = true)) return true
            val a = com.droid.wayfinder.data.FsPath.normalize(root)
            val n = com.droid.wayfinder.data.FsPath.normalize(path)
            if (a.equals(n, ignoreCase = true)) return true
            if (a.endsWith("://")) return n.startsWith(a, ignoreCase = true)
            val aTrim = a.trimEnd('/')
            return aTrim.isEmpty() || n.startsWith("$aTrim/", ignoreCase = true)
        }

        private fun isTrashPathIgnoreCase(path: String): Boolean =
            com.droid.wayfinder.data.FsPath.normalize(path).split('/').any {
                it.equals(".Wayfinder-Trash", ignoreCase = true)
            }

        private fun extractDocumentId(uri: Uri): String? = runCatching {
            val segs = uri.pathSegments.orEmpty()
            val docIdx = segs.indexOf("document")
            val treeIdx = segs.indexOf("tree")
            val rootIdx = segs.indexOf("root")
            when {
                docIdx >= 0 && docIdx + 1 < segs.size -> segs[docIdx + 1]
                treeIdx >= 0 && treeIdx + 1 < segs.size -> segs[treeIdx + 1]
                rootIdx >= 0 && rootIdx + 1 < segs.size -> {
                    val rootId = segs[rootIdx + 1]
                    if (uri.authority == com.droid.wayfinder.data.SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY &&
                        rootId == "primary"
                    ) {
                        "primary:"
                    } else {
                        rootId
                    }
                }
                else -> null
            }
        }.getOrNull()

        private fun isTrustedSystemAuthority(context: android.content.Context, auth: String): Boolean {
            if (auth.isBlank() || auth.contains('@') || auth.contains('\u0000')) return false
            if (auth.equals("${context.packageName}.fileprovider", ignoreCase = true)) return false
            val pi = runCatching { context.packageManager.resolveContentProvider(auth, 0) }.getOrNull()
            val flags = pi?.applicationInfo?.flags ?: return false
            return (flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or
                android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        }

        private fun isRestrictedExternalStorageDocId(docId: String): Boolean {
            val afterColon = docId.substringAfter(':', docId).trimStart('/')
            if (afterColon.split('/').any { it == "." || it == ".." }) return true
            val probe = "/storage/emulated/0/$afterColon"
            return com.droid.wayfinder.data.DirectoryIndex.hasRestrictedAndroidAppSegment(probe) ||
                isTrashPathIgnoreCase(probe) ||
                com.droid.wayfinder.data.DirectoryIndex.hasRestrictedAndroidAppSegment("/$docId") ||
                isTrashPathIgnoreCase("/$docId")
        }

        private fun isTrustedDocPath(context: android.content.Context, rawTarget: String): Boolean {
            val trimmed = rawTarget.removePrefix("doc://")
            val slash = trimmed.indexOf('/')
            if (slash <= 0) return false
            val auth = trimmed.substring(0, slash)
            val docId = trimmed.substring(slash + 1)
            if (docId.isBlank() || !isTrustedSystemAuthority(context, auth)) return false
            if (auth == com.droid.wayfinder.data.SystemDocumentsBridge.EXTERNAL_STORAGE_AUTHORITY &&
                isRestrictedExternalStorageDocId(docId)
            ) {
                return false
            }
            return true
        }

        private fun allowedMountedLocalRoots(
            context: android.content.Context,
            primaryStorageRoot: String,
        ): List<String> = buildList {
            fun addRoot(raw: String?) {
                val norm = raw?.takeIf { it.isNotBlank() && it.startsWith("/") }
                    ?.let { com.droid.wayfinder.data.FsPath.normalize(it) } ?: return
                add(norm)
                runCatching { java.io.File(norm).canonicalPath }
                    .getOrNull()
                    ?.takeIf { it.startsWith("/") }
                    ?.let { add(com.droid.wayfinder.data.FsPath.normalize(it)) }
            }
            addRoot(primaryStorageRoot)
            val sm = runCatching { context.getSystemService(android.os.storage.StorageManager::class.java) }.getOrNull()
            val volumes = runCatching { sm?.storageVolumes }.getOrNull().orEmpty()
            for (v in volumes) {
                val state = runCatching { v.state }.getOrNull()
                if (state == Environment.MEDIA_MOUNTED || state == Environment.MEDIA_MOUNTED_READ_ONLY) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        addRoot(runCatching { v.directory?.path }.getOrNull())
                    }
                }
            }
        }.distinct()

        private fun resolveTarget(
            context: android.content.Context,
            rawTarget: String?,
            uri: Uri,
            mimeType: String?,
            primaryStorageRoot: String,
        ): String? {
            if (rawTarget != null) {
                if (com.droid.wayfinder.data.FsPath.isLocal(rawTarget)) {
                    if (com.droid.wayfinder.data.FsPath.isZip(rawTarget)) {
                        return null
                    }
                    val localPart = com.droid.wayfinder.data.FsPath.zipSplit(rawTarget)?.first ?: rawTarget
                    if (localPart.split('/').any { it == "." || it == ".." }) {
                        return null
                    }
                    val mountedRoots = allowedMountedLocalRoots(context, primaryStorageRoot)
                    val stopRoots = buildSet {
                        addAll(mountedRoots)
                        System.getProperty("java.io.tmpdir")?.let { add(it) }
                        add("/storage")
                        add("/storage/emulated")
                    }
                    val normLocal = com.droid.wayfinder.data.FsPath.normalize(localPart)
                    val canonLocal = com.droid.wayfinder.data.FsPath.normalize(
                        runCatching { java.io.File(localPart).canonicalPath }.getOrDefault(normLocal),
                    )
                    val withinMountedRoot = mountedRoots.any { isWithinIgnoreCase(it, normLocal) } &&
                        mountedRoots.any { isWithinIgnoreCase(it, canonLocal) }
                    if (!withinMountedRoot ||
                        com.droid.wayfinder.data.FileInfo.isSymlink(localPart) ||
                        com.droid.wayfinder.data.LocalUriResolver.hasSymlinkAncestor(localPart, stopRoots) ||
                        isPrivateAppPath(context, localPart) ||
                        com.droid.wayfinder.data.DirectoryIndex.FORBIDDEN_LOCAL_PREFIXES.any {
                            isWithinIgnoreCase(it, normLocal) || isWithinIgnoreCase(it, canonLocal)
                        } ||
                        com.droid.wayfinder.data.DirectoryIndex.hasRestrictedAndroidAppSegment(normLocal) ||
                        com.droid.wayfinder.data.DirectoryIndex.hasRestrictedAndroidAppSegment(canonLocal) ||
                        isTrashPathIgnoreCase(normLocal) ||
                        isTrashPathIgnoreCase(canonLocal)
                    ) {
                        return null
                    }
                    val f = java.io.File(localPart)
                    val apk = isApkName(f.name) || mimeType.equals(APK_MIME, ignoreCase = true)
                    return when {
                        !apk && isSupportedArchiveName(f.name) && !f.isDirectory -> com.droid.wayfinder.data.FsPath.zipRoot(f.path)
                        else -> f.path
                    }
                }
                if (com.droid.wayfinder.data.FsPath.isDoc(rawTarget)) {
                    return if (isTrustedDocPath(context, rawTarget)) rawTarget else null
                }
                return null
            }
            // Fallback for non-DocumentsContract content:// URIs pointing to an archive (e.g. browser downloads / FileProvider).
            if (uri.scheme.equals("content", ignoreCase = true) && !isOwnFileProvider(context, uri)) {
                val segName = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':').orEmpty()
                val isArchive = isSupportedArchiveName(segName) || mimeType?.lowercase() in ARCHIVE_MIMES
                if (isArchive) {
                    return stageExternalArchiveToCache(context, uri, segName, mimeType)
                }
            }
            return null
        }

        /**
         * Best-effort mapping of a non-DocumentsContract `content://` URI (another app's FileProvider,
         * MediaStore, DownloadsProvider) to the shared-storage file it refers to. Only returns paths
         * of files that actually exist on shared storage.
         */
        internal fun localPathForContentUri(context: android.content.Context, uri: Uri, primaryStorageRoot: String): String? {
            if (isOwnFileProvider(context, uri)) return null
            if (com.droid.wayfinder.data.InboundDropResolver.isMediaAuthority(uri)) {
                return com.droid.wayfinder.data.InboundDropResolver
                    .resolveMediaStoreLocalPath(context, uri, primaryStorageRoot)
            }
            fun ok(p: String?): String? =
                com.droid.wayfinder.data.InboundDropResolver.validateLocalSharedPath(context, p, primaryStorageRoot)
            var displayName: String? = null
            runCatching {
                context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val dataIdx = c.getColumnIndex(android.provider.MediaStore.MediaColumns.DATA)
                        if (dataIdx >= 0 && !c.isNull(dataIdx)) ok(c.getString(dataIdx))?.let { return it }
                        val nameIdx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0 && !c.isNull(nameIdx)) displayName = c.getString(nameIdx)
                    }
                }
            }
            // FileProvider-style URIs: content://<auth>/<root-name>/<path relative to shared storage>
            val segs = uri.pathSegments.orEmpty()
            val decoded = uri.path.orEmpty()
            ok(decoded.substringAfter("/storage/", "").takeIf { it.isNotEmpty() }?.let { "/storage/$it" })?.let { return it }
            if (segs.size >= 2) ok(primaryStorageRoot + "/" + segs.drop(1).joinToString("/"))?.let { return it }
            // Downloads: fall back to the Download folder by display name.
            val name = displayName?.takeIf { !it.contains('/') && it.isNotBlank() }
            if (name != null) ok("$primaryStorageRoot/${Environment.DIRECTORY_DOWNLOADS}/$name")?.let { return it }
            return null
        }

        internal fun isPrivateAppPath(context: android.content.Context, path: String): Boolean {
            val appInfo = context.applicationInfo
            val privateDirs = buildList {
                appInfo?.dataDir?.takeIf { it.isNotBlank() }?.let { add(it) }
                appInfo?.deviceProtectedDataDir?.takeIf { it.isNotBlank() }?.let { add(it) }
                runCatching { context.createDeviceProtectedStorageContext()?.dataDir?.path }
                    .getOrNull()?.takeIf { it.isNotBlank() }?.let { add(it) }
            }.distinct()
            if (privateDirs.isEmpty()) return true
            val canonical = runCatching { java.io.File(path).canonicalPath }.getOrDefault(path)
            return privateDirs.any { rawDir ->
                val canonDir = runCatching { java.io.File(rawDir).canonicalPath }.getOrDefault(rawDir)
                com.droid.wayfinder.data.FsPath.isWithin(canonDir, canonical) ||
                    com.droid.wayfinder.data.FsPath.isWithin(rawDir, path)
            }
        }

        private fun isPlainGzipName(name: String): Boolean {
            val lower = name.trim().lowercase()
            return lower.endsWith(".gz") && !lower.endsWith(".tar.gz")
        }

        private fun queryDisplayName(context: android.content.Context, uri: Uri): String? = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && !c.isNull(idx)) c.getString(idx)?.trim()?.takeIf { it.isNotEmpty() } else null
                } else {
                    null
                }
            }
        }.getOrNull()

        private fun stageExternalArchiveToCache(
            context: android.content.Context,
            uri: Uri,
            fallbackSeg: String,
            mimeType: String?,
        ): String? = runCatching {
            val defaultExt = when (mimeType?.lowercase()) {
                "application/x-gtar-compressed" -> ".tgz"
                "application/gzip", "application/x-gzip", "application/x-gtar" -> ".tar.gz"
                "application/x-tar" -> ".tar"
                else -> ".zip"
            }
            val fallbackArchiveName = "archive$defaultExt"
            val rawName = if (isSupportedArchiveName(fallbackSeg)) {
                fallbackSeg
            } else {
                val displayName = queryDisplayName(context, uri)
                if (displayName != null) {
                    if (isPlainGzipName(displayName)) return null
                    displayName.takeIf { isSupportedArchiveName(it) } ?: fallbackArchiveName
                } else {
                    if (isPlainGzipName(fallbackSeg)) return null
                    fallbackArchiveName
                }
            }
            val safeName = com.droid.wayfinder.data.FileInfo.sanitizeFileName(rawName, fallbackArchiveName)
                .let { if (isSupportedArchiveName(it)) it else fallbackArchiveName }
            val dir = java.io.File(context.cacheDir, "view-archive").apply { mkdirs() }
            val reqId = UUID.randomUUID().toString()
            val reqDir = java.io.File(dir, reqId).apply { mkdirs() }
            val dstFile = java.io.File(reqDir, safeName)
            val maxBytes = MAX_VIEW_ARCHIVE_TOTAL_BYTES
            synchronized(viewArchiveLock) {
                activeStagingDirs += reqId
            }
            try {
                synchronized(viewArchiveLock) {
                    pruneViewArchiveDirLocked(dir, maxBytes, keep = reqDir)
                }
                context.contentResolver.openInputStream(uri)?.use { inp ->
                    dstFile.outputStream().use { out ->
                        val buf = ByteArray(128 * 1024)
                        var total = 0L
                        var nextQuotaCheck = 16L * 1024 * 1024
                        while (true) {
                            if (Thread.currentThread().isInterrupted) {
                                throw java.io.InterruptedIOException("Archive staging interrupted")
                            }
                            val n = inp.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > maxBytes) throw java.io.IOException("Archive too large to stage")
                            out.write(buf, 0, n)
                            if (total >= nextQuotaCheck) {
                                out.flush()
                                synchronized(viewArchiveLock) {
                                    pruneViewArchiveDirLocked(dir, maxBytes, keep = reqDir)
                                }
                                nextQuotaCheck += 16L * 1024 * 1024
                            }
                        }
                    }
                } ?: run {
                    runCatching { com.droid.wayfinder.data.FileInfo.deleteTree(reqDir) }
                    return null
                }
                synchronized(viewArchiveLock) {
                    pruneViewArchiveDirLocked(dir, maxBytes, keep = reqDir)
                }
            } catch (t: Throwable) {
                runCatching { com.droid.wayfinder.data.FileInfo.deleteTree(reqDir) }
                throw t
            } finally {
                synchronized(viewArchiveLock) {
                    activeStagingDirs -= reqId
                }
            }
            com.droid.wayfinder.data.FsPath.zipRoot(dstFile.path)
        }.getOrNull()

        private fun dirSizeBytes(file: java.io.File): Long {
            if (com.droid.wayfinder.data.FileInfo.isSymlink(file.path)) return 0L
            if (file.isFile) return file.length().coerceAtLeast(0L)
            val children = file.listFiles() ?: return 0L
            var sum = 0L
            for (child in children) sum += dirSizeBytes(child)
            return sum
        }

        internal fun pruneViewArchiveDir(
            dir: java.io.File,
            maxBytes: Long = MAX_VIEW_ARCHIVE_TOTAL_BYTES,
            keep: java.io.File,
        ) {
            synchronized(viewArchiveLock) {
                pruneViewArchiveDirLocked(dir, maxBytes, keep)
            }
        }

        private fun pruneViewArchiveDirLocked(dir: java.io.File, maxBytes: Long, keep: java.io.File) {
            val entries = dir.listFiles()?.toList().orEmpty()
            var total = entries.sumOf { dirSizeBytes(it) }
            if (total <= maxBytes) return
            val evictable = entries
                .filter { it.name != keep.name && it.name !in activeStagingDirs }
                .sortedBy { it.lastModified() }
            for (candidate in evictable) {
                if (total <= maxBytes) break
                val size = dirSizeBytes(candidate)
                if (com.droid.wayfinder.data.FileInfo.deleteTree(candidate) || !candidate.exists()) {
                    total = (total - size).coerceAtLeast(0L)
                }
            }
            if (total > maxBytes) {
                throw java.io.IOException("Archive cache quota exceeded")
            }
        }
    }

    private fun requestAccess() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val vm = vmOrNull
        if (intent.action == android.app.DownloadManager.ACTION_VIEW_DOWNLOADS &&
            vm?.state?.value?.onboarding?.phase == com.droid.wayfinder.data.OnboardingPhase.OpenWith
        ) {
            com.droid.wayfinder.ui.OnboardingOpenWithBridge.clear(this)
            vm.onboardingStartSpotlight()
            return
        }
        if (vm?.state?.value?.picker != null || isPickerActivityIntent(this.intent)) {
            // Never allow incoming intents to overwrite or steer an active picker window.
            when (intent.action) {
                com.droid.wayfinder.data.AppShortcuts.ACTION_OPEN_SHORTCUT -> {
                    val clean = runCatching { IntentGuard.sanitize(this, intent) }.getOrNull()
                    val target = clean?.let { runCatching { AppShortcutSync.resolveIncomingShortcut(this, it) }.getOrNull() }
                    if (target != null) {
                        launchShortcutInSeparateWindow(this, target)
                    }
                }
                com.droid.wayfinder.data.CollectionWidgets.ACTION_OPEN_WIDGET_COLLECTION -> {
                    val clean = runCatching { IntentGuard.sanitize(this, intent) }.getOrNull()
                    val col = clean?.let { runCatching { resolveIncomingWidgetCollection(this, it) }.getOrNull() }
                    if (col != null) {
                        launchShortcutInSeparateWindow(this, col.path)
                    }
                }
                com.droid.wayfinder.data.CollectionWidgets.ACTION_OPEN_WIDGET_ITEM -> {
                    val clean = runCatching { IntentGuard.sanitize(this, intent) }.getOrNull()
                    val item = clean?.let { runCatching { resolveIncomingWidgetItem(this, it) }.getOrNull() }
                    if (item != null) {
                        launchShortcutInSeparateWindow(this, item.path, openWidgetFile = item.openFile)
                    }
                }
                com.droid.wayfinder.data.ShortcutWidgets.ACTION_OPEN_SHORTCUT_WIDGET -> {
                    val clean = runCatching { IntentGuard.sanitize(this, intent) }.getOrNull()
                    val item = clean?.let { runCatching { resolveIncomingShortcutWidget(this, it) }.getOrNull() }
                    if (item != null) {
                        launchShortcutInSeparateWindow(this, item.path, openWidgetFile = item.openFile)
                    }
                }
                com.droid.wayfinder.data.BooklightAppSearch.ACTION_OPEN_APPSEARCH_ITEM -> {
                    val clean = runCatching { IntentGuard.sanitize(this, intent) }.getOrNull()
                    val resolved = clean?.let { runCatching { BooklightAppSearchSync.resolveIncomingLaunch(this, it) }.getOrNull() }
                    if (resolved != null) {
                        launchShortcutInSeparateWindow(
                            context = this,
                            targetPath = resolved.path,
                            openDirect = !resolved.revealInFolder,
                            booklightReveal = resolved.revealInFolder,
                        )
                    }
                }
                else -> {
                    val clean = runCatching { IntentGuard.sanitize(this, intent) }.getOrNull()
                    val directTarget = clean?.let { runCatching { it.getStringExtra(BrowserViewModel.EXTRA_OPEN_DIRECT_TARGET) }.getOrNull() }
                        ?.takeIf { it.isNotBlank() }
                    val reveal = clean?.let { runCatching { it.getBooleanExtra(BrowserViewModel.EXTRA_BOOKLIGHT_REVEAL, false) }.getOrDefault(false) } == true
                    val targetPath = directTarget ?: clean?.let { runCatching { it.getStringExtra(BrowserViewModel.EXTRA_PATH) }.getOrNull() }?.takeIf { it.isNotBlank() }
                    if ((directTarget != null || reveal) && targetPath != null) {
                        launchShortcutInSeparateWindow(
                            context = this,
                            targetPath = targetPath,
                            openDirect = !reveal,
                            booklightReveal = reveal,
                        )
                    }
                }
            }
            return
        }
        intentExtrasPrepared = false
        val clean = runCatching { IntentGuard.sanitize(this, intent) }.getOrElse {
            Intent(intent.action).apply {
                runCatching { setDataAndType(intent.data, intent.type) }
            }
        }
        setIntent(clean)
        if (vm == null) {
            prepareIntentExtras(isInitialLaunch = true)
            if (pendingExternalViewIntent != null) {
                clean.putExtra(BrowserViewModel.EXTRA_NEW_WINDOW, true)
            }
            intentExtrasPrepared = true
            pendingExternalViewIntent?.let { deferred ->
                pendingExternalViewIntent = null
                launchAsyncExternalView(deferred, finishIfUnsupportedPlainGzip = false)
            }
            return
        }
        intentExtrasPrepared = true
        // Already running: app shortcuts open in a new tab; other "show/open this location" requests navigate this window.
        if (requiresAsyncExternalResolution(clean)) {
            launchAsyncExternalView(clean, finishIfUnsupportedPlainGzip = false)
            return
        }
        if (!routeNewIntent(this, clean, vm)) vm.refreshAll()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        vmOrNull?.refreshAll()
    }
}
