// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.droid.wayfinder.data.AndroidFileObserverFactory
import com.droid.wayfinder.data.ColorTag
import com.droid.wayfinder.data.Conflict
import com.droid.wayfinder.data.DirectoryIndex
import com.droid.wayfinder.data.DirectorySource
import com.droid.wayfinder.data.DocFileSystem
import com.droid.wayfinder.data.DriveRestFileSystem
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileKind
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FileOperations
import com.droid.wayfinder.data.FileOpsBarMode
import com.droid.wayfinder.data.FileRepository
import com.droid.wayfinder.data.GoogleDriveManager
import com.droid.wayfinder.data.GooglebookEcosystem
import com.droid.wayfinder.data.IndexedDirectory
import com.droid.wayfinder.data.LiveFolderWatchPlanner
import com.droid.wayfinder.data.LiveFolderWatcher
import com.droid.wayfinder.data.LiveRefreshPlan
import com.droid.wayfinder.data.LiveWatchContext
import com.droid.wayfinder.data.LocalDirObserverFactory
import com.droid.wayfinder.data.WatchedTabSnapshot
import com.droid.wayfinder.data.WorkProfileTarget
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.InboundContentItem
import com.droid.wayfinder.data.InboundDropPlan
import com.droid.wayfinder.data.InboundDropResolver
import com.droid.wayfinder.data.LocalFileSystem
import com.droid.wayfinder.data.LocalNetworkAccess
import com.droid.wayfinder.data.LocalNetworkBlockedException
import com.droid.wayfinder.data.RootAwareFileSystem
import com.droid.wayfinder.data.RootError
import com.droid.wayfinder.data.RootException
import com.droid.wayfinder.data.RootFileSystem
import com.droid.wayfinder.data.RootRoute
import com.droid.wayfinder.data.ServerAddress
import com.droid.wayfinder.data.rootRoute
import com.droid.wayfinder.data.LocalUriResolver
import com.droid.wayfinder.data.NetworkDiscovery
import com.droid.wayfinder.data.DropboxAccount
import com.droid.wayfinder.data.DropboxAccountStore
import com.droid.wayfinder.data.DropboxAuthManager
import com.droid.wayfinder.data.DropboxRestFileSystem
import com.droid.wayfinder.data.OneDriveAccount
import com.droid.wayfinder.data.OneDriveAccountStore
import com.droid.wayfinder.data.OneDriveAuthManager
import com.droid.wayfinder.data.OneDriveRestFileSystem
import com.droid.wayfinder.data.PickerMode
import com.droid.wayfinder.data.Progress
import com.droid.wayfinder.data.RecentFiles
import com.droid.wayfinder.data.RecentsFilter
import com.droid.wayfinder.data.RenamePlan
import com.droid.wayfinder.data.SearchFilter
import com.droid.wayfinder.data.SearchScope
import com.droid.wayfinder.data.ServerStore
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.ConnectConfig
import com.droid.wayfinder.data.CredentialProvider
import com.droid.wayfinder.data.FtpFileSystem
import com.droid.wayfinder.data.MimeFilter
import com.droid.wayfinder.data.PhoneDetector
import com.droid.wayfinder.data.PhoneFileSystem
import com.droid.wayfinder.data.PickerRequest
import com.droid.wayfinder.data.Protocol
import com.droid.wayfinder.data.ZipCompressOptions
import com.droid.wayfinder.data.ZipCrypto
import com.droid.wayfinder.data.ZipPasswordRequiredException
import com.droid.wayfinder.data.RemoteAuthException
import com.droid.wayfinder.data.RemoteFileSystem
import com.droid.wayfinder.data.RemoteUri
import com.droid.wayfinder.data.SafFileSystem
import com.droid.wayfinder.data.SafLabels
import com.droid.wayfinder.data.SafMount
import com.droid.wayfinder.data.SavedServer
import com.droid.wayfinder.data.SmbCred
import com.droid.wayfinder.data.SmbFileSystem
import com.droid.wayfinder.data.WebDavFileSystem
import com.droid.wayfinder.data.SettingsSection
import com.droid.wayfinder.data.SidebarModule
import com.droid.wayfinder.data.SidebarVisibility
import com.droid.wayfinder.data.SortKey
import com.droid.wayfinder.data.ThemeMode
import com.droid.wayfinder.data.TouchHold
import com.droid.wayfinder.data.Transfer
import com.droid.wayfinder.data.Trashed
import com.droid.wayfinder.data.TrashManager
import com.droid.wayfinder.data.ViewMode
import com.droid.wayfinder.data.foldForSearch
import com.droid.wayfinder.data.formatSize
import com.droid.wayfinder.data.naturalCompare
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * Undo/redo records. Performing a record's inverse yields the record that reverses it again, so the same
 * types serve both stacks: Renames ↔ Renames, Moves ↔ Moves, Created ↔ TrashOp.
 */
private sealed interface Undo {
    /** Items renamed from `first` to `second` (full paths). */
    data class Renames(val pairs: List<Pair<String, String>>) : Undo
    data class Moves(val items: List<Transfer>) : Undo
    data class TrashOp(val items: List<Trashed>) : Undo
    data class Created(val paths: List<String>) : Undo
    data class SidebarModuleToggle(val module: SidebarModule, val previousVisible: Boolean) : Undo
}

private sealed interface PendingLocalNetworkAction {
    data class ReloadTab(val tabId: Long, val rescanNetwork: Boolean = false) : PendingLocalNetworkAction
    data class ExpandTree(val path: String) : PendingLocalNetworkAction
}

/**
 * State holder for one window. [handle] carries the launching intent's extras: windows opened with Ctrl+N
 * pass [EXTRA_NEW_WINDOW] (and optionally [EXTRA_PATH]) and don't persist their tabs. File-picker windows
 * (GET_CONTENT / OPEN_DOCUMENT, see MainActivity) pass [EXTRA_PICKER] and don't persist their tabs either.
 */
class BrowserViewModel(private val app: Application, private val handle: SavedStateHandle) : AndroidViewModel(app) {
    companion object {
        const val EXTRA_PATH = "com.droid.wayfinder.extra.PATH"
        /** [EXTRA_PATH] is a folder the user picked in Wayfinder, not one another app, shortcut or widget asked for. */
        const val EXTRA_USER_PATH = "com.droid.wayfinder.extra.USER_PATH"
        const val EXTRA_NEW_WINDOW = "com.droid.wayfinder.extra.NEW_WINDOW"
        const val EXTRA_OPEN_IN_NEW_TAB = "com.droid.wayfinder.extra.OPEN_IN_NEW_TAB"
        const val EXTRA_WIDGET_OPEN_FILE = "com.droid.wayfinder.extra.WIDGET_OPEN_FILE"
        const val EXTRA_INITIAL_SEARCH_QUERY = "com.droid.wayfinder.extra.INITIAL_SEARCH_QUERY"
        const val EXTRA_OPEN_DIRECT_TARGET = "com.droid.wayfinder.extra.OPEN_DIRECT_TARGET"
        const val EXTRA_BOOKLIGHT_REVEAL = "com.droid.wayfinder.extra.BOOKLIGHT_REVEAL"
        const val EXTRA_PICKER = "com.droid.wayfinder.extra.PICKER"
        const val EXTRA_PICKER_MULTIPLE = "com.droid.wayfinder.extra.PICKER_MULTIPLE"
        const val EXTRA_PICKER_MIME = "com.droid.wayfinder.extra.PICKER_MIME"
        const val EXTRA_PICKER_MODE = "com.droid.wayfinder.extra.PICKER_MODE"
        const val EXTRA_PICKER_TITLE = "com.droid.wayfinder.extra.PICKER_TITLE"
        private const val STATE_SECONDARY_TABS = "com.droid.wayfinder.state.SECONDARY_TABS"
        private const val STATE_EXTERNAL_TABS = "com.droid.wayfinder.state.EXTERNAL_TABS"
        private const val RECENT_DAYS = 30
        internal const val RECENTS_CACHE_TTL_MS = 60_000L
        private const val MAX_PENDING_RECENTS_DIRS_PER_TAB = 16
        internal const val THUMBS_DIR = "thumbs"
        internal const val REMOTE_THUMB_MAX_IMAGE_BYTES = 40L * 1024 * 1024
        internal const val REMOTE_THUMB_VIDEO_PREFIX_BYTES = 16L * 1024 * 1024
        internal const val CLIPBOARD_STAGING_MAX_FILES = 64
        internal const val CLIPBOARD_STAGING_MAX_BYTES = 96L * 1024 * 1024
        internal const val EPHEMERAL_TOAST_DURATION_MS = 1_500L
        internal const val PREVIEW_ARCHIVE_DEBOUNCE_MS = 200L
        private const val PREVIEW_META_CACHE_MAX = 64
        private const val MAX_IMPORT_TREE_DEPTH = 32
        private const val MAX_IMPORT_TREE_ITEMS = 10_000
        private val ADDRESS_SCHEME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")

        @Volatile
        @androidx.annotation.VisibleForTesting
        internal var testConnectionFsFactoryOverride: ((ServerAddress, CredentialProvider) -> RemoteFileSystem)? = null

        @Volatile
        @androidx.annotation.VisibleForTesting
        internal var remoteFsBySchemeOverride: Map<String, RemoteFileSystem>? = null

        internal fun thumbCacheKey(raw: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return digest.take(16).joinToString("") { "%02x".format(it) }
        }

        private val stagedClipboardSources = java.util.concurrent.ConcurrentHashMap<String, String>()

        /** Test hook allowing Robolectric tests to simulate ClipboardManager failures or smaller batch budgets. */
        internal var clipboardSetterOverride: ((android.content.ClipboardManager, android.content.ClipData) -> Unit)? = null
        internal var clipboardStagingMaxBytesOverride: Long? = null

        internal data class ClipboardSnapshot(
            val timestamp: Long,
            val label: String?,
            val mimeTypes: List<String>,
        )

        internal fun snapshotClipboard(desc: ClipDescription?): ClipboardSnapshot? {
            if (desc == null) return null
            val mimes = List(desc.mimeTypeCount) { desc.getMimeType(it) }
            return ClipboardSnapshot(
                timestamp = desc.timestamp,
                label = desc.label?.toString(),
                mimeTypes = mimes,
            )
        }

        internal fun hasExternalClipboardChanged(
            initial: ClipboardSnapshot?,
            currentDesc: ClipDescription?,
        ): Boolean {
            val current = snapshotClipboard(currentDesc) ?: return false
            return current != initial
        }

        /**
         * Prunes [dir] to stay within [maxFiles] and [maxBytes] while never evicting any file in [protectedNames].
         * Returns the surviving filenames (or `null` if [dir] could not be listed).
         */
        internal fun pruneClipboardStagingDir(
            dir: File,
            protectedNames: Set<String>,
            maxFiles: Int = CLIPBOARD_STAGING_MAX_FILES,
            maxBytes: Long = CLIPBOARD_STAGING_MAX_BYTES,
        ): Set<String>? {
            val allFiles = dir.listFiles()
                ?.filter { it.isFile && !it.name.endsWith(".part") }
                ?: return null
            val keptNames = HashSet<String>(allFiles.size)
            var keptFiles = 0
            var keptBytes = 0L
            val evictable = ArrayList<File>(allFiles.size)
            for (f in allFiles) {
                if (f.name in protectedNames) {
                    keptNames += f.name
                    keptFiles++
                    keptBytes += f.length().coerceAtLeast(0L)
                } else {
                    evictable += f
                }
            }
            evictable.sortByDescending { it.lastModified() }
            for (f in evictable) {
                val len = f.length().coerceAtLeast(0L)
                if (keptFiles >= maxFiles || keptBytes + len > maxBytes) {
                    if (!runCatching { f.delete() }.getOrDefault(false)) {
                        keptNames += f.name
                    }
                } else {
                    keptNames += f.name
                    keptFiles++
                    keptBytes += len
                }
            }
            return keptNames
        }
    }

    private val settings = Settings(app)
    private var secondaryWindow: Boolean = handle.get<Any>(EXTRA_NEW_WINDOW) as? Boolean == true
    private val openStartInNewTab: Boolean = handle.get<Any>(EXTRA_OPEN_IN_NEW_TAB) as? Boolean == true
    private val openStartAsWidgetFile: Boolean = handle.get<Any>(EXTRA_WIDGET_OPEN_FILE) as? Boolean == true
    private val startPath: String? = (handle.get<Any>(EXTRA_PATH) as? String)?.takeIf { it.isNotBlank() && !it.contains('\u0000') }
    private val initialSearchQuery: String? = (handle.get<Any>(EXTRA_INITIAL_SEARCH_QUERY) as? String)
        ?.let(com.droid.wayfinder.data.BooklightAppSearch::sanitizeQuery)
    private val initialOpenDirectTarget: String? = (handle.get<Any>(EXTRA_OPEN_DIRECT_TARGET) as? String)
        ?.takeIf { it.isNotBlank() && !it.contains('\u0000') }
    private val initialBooklightReveal: Boolean = handle.get<Any>(EXTRA_BOOKLIGHT_REVEAL) as? Boolean == true
    private val initialTearSessionId: String? = (handle.get<Any>(com.droid.wayfinder.data.EXTRA_TEAR_SESSION_ID) as? String)
    private val initialTearLaunchSecret: String? = (handle.get<Any>(com.droid.wayfinder.data.EXTRA_TEAR_LAUNCH_SECRET) as? String)
    internal val vmOwnerId: Int = System.identityHashCode(this)
    internal var registeredWindowId: Int = vmOwnerId
    private val picker: PickerRequest? = if (handle.get<Any>(EXTRA_PICKER) as? Boolean == true) {
        val rawMode = handle.get<Any>(EXTRA_PICKER_MODE) as? String
        val mode = runCatching { com.droid.wayfinder.data.PickerMode.valueOf(rawMode.orEmpty()) }
            .getOrDefault(com.droid.wayfinder.data.PickerMode.OpenFile)
        val suggested = (handle.get<Any>(EXTRA_PICKER_TITLE) as? String)?.takeIf { it.isNotBlank() }.orEmpty()
        PickerRequest(
            allowMultiple = handle.get<Any>(EXTRA_PICKER_MULTIPLE) as? Boolean == true,
            mimeTypes = (handle.get<Any>(EXTRA_PICKER_MIME) as? Array<*>)?.filterIsInstance<String>().orEmpty(),
            mode = mode,
            suggestedName = if (mode == com.droid.wayfinder.data.PickerMode.CreateDocument && suggested.isEmpty()) app.getString(com.droid.wayfinder.R.string.untitled_file_default) else suggested,
        )
    } else null
    private val servers = ServerStore(app)
    private val smb: RemoteFileSystem = remoteFsBySchemeOverride?.get("smb")
        ?: SmbFileSystem(servers, allowLegacyCheck = servers::isLegacyAllowed)
    private val dav: RemoteFileSystem = remoteFsBySchemeOverride?.get("dav") ?: WebDavFileSystem(
        servers,
        app,
        allowCleartextCheck = { RemoteUri.isLoopbackCredKey(it) || servers.isCleartextAllowed(it) },
    )
    private val ftp: RemoteFileSystem = remoteFsBySchemeOverride?.get("ftp") ?: FtpFileSystem(
        servers,
        allowCleartextServer = { RemoteUri.isLoopbackCredKey(it) || servers.isCleartextAllowed(it) },
    )
    private val safMountsLock = Any()
    private val inFlightSafMountUris: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile private var safMounts: List<SafMount> = settings.safMounts
    private val saf = SafFileSystem(app) { safMounts }
    private val gdrive = DriveRestFileSystem(app)
    internal val oneDriveStore = OneDriveAccountStore(app)
    internal val oneDriveAuth = OneDriveAuthManager(oneDriveStore)
    internal val onedrive = OneDriveRestFileSystem(app, oneDriveAuth)
    internal val dropboxStore = DropboxAccountStore(app)
    internal val dropboxAuth = DropboxAuthManager(dropboxStore, redirectScheme = DropboxAuthManager.redirectScheme(app.packageName))
    internal val dropbox = DropboxRestFileSystem(app, dropboxStore, dropboxAuth)
    private val docFs = DocFileSystem(app)
    private val phoneFs = PhoneFileSystem(app)
    private val primary: String = Environment.getExternalStorageDirectory().path
    private val trash = TrashManager(File(primary, ".Wayfinder-Trash"))
    private val discovery = NetworkDiscovery(app, viewModelScope)
    private val repo = FileRepository(
        RootAwareFileSystem(LocalFileSystem(), root = { RootFileSystem.shared(app) }, route = ::routeOf),
        smb, trash, networkRoot = { networkEntries() },
        byScheme = mapOf(
            "dav" to dav, "davs" to dav, "ftp" to ftp, "ftps" to ftp,
            RemoteUri.SAF_SCHEME to saf, RemoteUri.GDRIVE_SCHEME to gdrive,
            RemoteUri.ONEDRIVE_SCHEME to onedrive,
            RemoteUri.DROPBOX_SCHEME to dropbox,
            RemoteUri.DOC_SCHEME to docFs,
            RemoteUri.PHONE_SCHEME to phoneFs,
        ),
    )
    internal val vmSessionId: String = java.util.UUID.randomUUID().toString()
    private val ops = FileOperations(repo, stagingRoot = File(app.cacheDir, "zip-stage/$vmSessionId"))

    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()
    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()

    private var nextTabId = 1L
    private var opSeq = 0L
    private var loadSeq = 0L
    private val opJobs = HashMap<Long, Job>()
    private val loadJobs = HashMap<Long, Job>()
    private val activeExplicitLoadTokens = HashMap<Long, Long>()
    private val pendingSilentReloadAfterExplicit = HashSet<Long>()
    private val pendingSilentRecentsDirsByTab = HashMap<Long, LinkedHashSet<String>>()
    private val pendingSilentRecentsOverflowTabs = HashSet<Long>()
    private var liveWatchEverStarted = false
    private var liveWatchNeedsCatchUpOnStart = false
    private var searchJob: Job? = null
    private var searchTabId: Long = -1L
    private val pendingPinOpens = java.util.concurrent.atomic.AtomicInteger(0)
    internal val isOpeningPin: Boolean get() = pendingPinOpens.get() > 0
    private val pendingSystemClipboardSyncs = java.util.concurrent.atomic.AtomicInteger(0)
    internal val isSyncingSystemClipboard: Boolean get() = pendingSystemClipboardSyncs.get() > 0
    private var systemClipboardJob: Job? = null
    private val systemClipboardGen = java.util.concurrent.atomic.AtomicLong(0L)
    private val pendingDirectOpens = java.util.concurrent.atomic.AtomicInteger(0)
    internal val isOpeningDirectTarget: Boolean get() = pendingDirectOpens.get() > 0
    private val stale = HashSet<Long>()
    private val undoStack = ArrayDeque<Undo>()
    private val redoStack = ArrayDeque<Undo>()
    private val recentHosts = LinkedHashSet<String>()
    private var hashJob: Job? = null
    private var mediaJob: Job? = null
    private var imageJob: Job? = null
    private var apkJob: Job? = null
    private val previewMetaCache = LinkedHashMap<String, com.droid.wayfinder.data.PreviewMetadata?>(PREVIEW_META_CACHE_MAX, 0.75f, true)
    private var zipVerifyJob: Job? = null
    private var pendingZipAction: (() -> Unit)? = null
    private var pendingZipCancel: (() -> Unit)? = null
    private var pendingZipRemoteStamp: Long? = null
    @Volatile private var stagedRemoteZip: Pair<String, File>? = null
    private val encryptedStagedDirs = java.util.Collections.synchronizedSet(LinkedHashSet<File>())
    private val encryptedStagedUris = java.util.Collections.synchronizedSet(LinkedHashSet<Uri>())
    @Volatile private var recentsCache: Pair<Long, List<FileEntry>>? = null
    private val recentsGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private var phoneReceiver: BroadcastReceiver? = null
    private var packageReceiver: BroadcastReceiver? = null
    private var rootsObserver: android.database.ContentObserver? = null
    private val observedPhoneTreeUris = HashSet<String>()
    private var phoneRetryJob: Job? = null
    private var oneDriveAuthJob: Job? = null
    private var dropboxAuthJob: Job? = null
    private var shortcutSyncJob: Job? = null
    private val shortcutSyncMutex = kotlinx.coroutines.sync.Mutex()
    private val shortcutSyncGen = java.util.concurrent.atomic.AtomicLong(0L)
    private var externalDragRefreshJob: Job? = null
    internal var externalDragProbeDelaysMs: LongArray = longArrayOf(200L, 450L, 900L, 1600L)
    @Volatile private var lastPublishedShortcuts: Pair<java.util.Locale, List<com.droid.wayfinder.data.AppShortcutSpec>>? = null
    private var booklightSyncJob: Job? = null
    private var booklightClearJob: Job? = null
    private val booklightSyncOwnerKey: String = "vm-$vmSessionId"
    private val booklightSyncGen = java.util.concurrent.atomic.AtomicLong(0L)
    private val booklightSyncImmediate = java.util.concurrent.atomic.AtomicBoolean(false)
    private val booklightSyncToast = java.util.concurrent.atomic.AtomicBoolean(false)
    private val visitedBooklightFiles = java.util.Collections.synchronizedMap(LinkedHashMap<String, FileEntry>())
    private var directoryIndexJob: Job? = null
    private val directoryIndexGen = java.util.concurrent.atomic.AtomicLong(0L)
    private val lastDirectoryScanCompletedMs = java.util.concurrent.atomic.AtomicLong(-1L)
    internal var directoryScanMinIntervalMs: Long = 60_000L
    internal var directoryScanClockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }
    private var addressSegmentJob: Job? = null
    private val addressSegmentGen = java.util.concurrent.atomic.AtomicLong(0L)
    private var activeAddressSegmentParent: String? = null
    private val liveListedParents = LinkedHashSet<String>()
    internal var remoteAddressDebounceMs: Long = 200L
    internal var remoteAddressTimeoutMs: Long = 4_000L
    /** Wayfinder's own internal and device-protected storage (saved servers, settings). */
    private val ownDataDirs: List<String> by lazy {
        buildList {
            addAll(RootFileSystem.privateStorage(app))
            runCatching { app.createDeviceProtectedStorageContext().dataDir?.path }
                .getOrNull()?.takeIf { it.isNotBlank() }?.let { add(FsPath.normalize(it)) }
        }.distinct()
    }
    /** Folders Wayfinder may always use without root. */
    private val ownFolders: List<String> by lazy { ownDataDirs + "$primary/Android/data/${app.packageName}" }
    private val privateLocalDataDirs: List<String> by lazy { (ownDataDirs + DirectoryIndex.FORBIDDEN_LOCAL_PREFIXES).distinct() }
    private var storageVolumeCallback: Any? = null
    private var pendingMountAccount: String? = null
    private var pendingMountInitialRootId: String? = null
    private var pendingLinkDriveSqlId: String? = null
    private var pendingLinkMountId: String? = null
    private var reopenSafTipAfterAccountPick: Boolean = false
    private var returnToSettingsSection: SettingsSection? = null
    private var pendingLocalNetworkAction: PendingLocalNetworkAction? = null
    private var sidebarVisibleBeforeOnboarding: Boolean? = null
    internal val isNetworkDiscoveryRunning: Boolean get() = discovery.isStarted
    internal var phoneConnectRetryDelaysMs: LongArray = longArrayOf(0L, 1_000L, 3_000L, 6_000L)
    internal var phoneDisconnectRetryDelaysMs: LongArray = longArrayOf(0L, 1_000L)
    internal var safPhoneMountReachabilityOverride: ((SafMount) -> Boolean)? = null
    internal var liveWatchDebounceMs: Long = LiveFolderWatcher.DEFAULT_DEBOUNCE_MS
    internal var liveWatchDirObserverFactory: LocalDirObserverFactory = AndroidFileObserverFactory
    private val liveWatcher: LiveFolderWatcher = LiveFolderWatcher(
        context = app,
        scope = viewModelScope,
        ioDispatcher = Dispatchers.IO,
        dirObserverFactory = LocalDirObserverFactory { dir, roots, priv, cb ->
            liveWatchDirObserverFactory.watch(dir, roots, priv, cb)
        },
        debounceMsProvider = { liveWatchDebounceMs },
        snapshotProvider = { buildLiveWatchContext() },
        rootsAndPrivateDirsProvider = {
            _state.value.roots.map { it.path }.filter { FsPath.isLocalFile(it) } to privateLocalDataDirs
        },
        onRefreshPlan = { plan -> applyLiveRefreshPlan(plan) },
    )
    internal val isLiveMediaObserverRegistered: Boolean get() = liveWatcher.isMediaObserverRegistered
    internal fun activeLiveWatchedDirs(): Set<String> = liveWatcher.activeWatchedDirs()

    init {
        com.droid.wayfinder.data.CacheJanitor.registerSession(vmSessionId)
        SharedUi.init(app)
        // Downloaded network files / extracted archive entries may be sensitive: don't keep them around forever.
        viewModelScope.launch(Dispatchers.IO) { cleanCaches() }
        syncPersistedSafMounts()
        if (openStartInNewTab || (startPath != null && !secondaryWindow && picker == null)) {
            handle.remove<Any>(EXTRA_OPEN_IN_NEW_TAB)
            handle.remove<Any>(EXTRA_PATH)
        }
        val roots = loadRoots()
        val pins = settings.pins ?: defaultPins(roots)
        // Clear one-shot launch extras immediately so process-death recreation never re-consumes stale start paths.
        handle.remove<Any>(EXTRA_PATH)
        val userPickedStart = handle.remove<Any>(EXTRA_USER_PATH) == true
        handle.remove<Any>(EXTRA_WIDGET_OPEN_FILE)
        handle.remove<Any>(EXTRA_OPEN_DIRECT_TARGET)
        handle.remove<Any>(EXTRA_INITIAL_SEARCH_QUERY)
        handle.remove<Any>(EXTRA_BOOKLIGHT_REVEAL)
        handle.remove<Any>(com.droid.wayfinder.data.EXTRA_TEAR_SESSION_ID)
        handle.remove<Any>(com.droid.wayfinder.data.EXTRA_TEAR_LAUNCH_SECRET)

        val savedExternal = if (secondaryWindow) {
            (handle.get<Any>(STATE_EXTERNAL_TABS) as? List<*>)?.filterIsInstance<String>().orEmpty()
        } else {
            settings.externalTabs
        }
        val validSavedPath: (String) -> Boolean = {
            FsPath.isVirtual(it) ||
                (FsPath.isRemote(it) &&
                    (!FsPath.isSaf(it) || safMounts.any { m -> FsPath.isWithin(m.path, it) }) &&
                    (!FsPath.isOneDrive(it) || oneDriveStore.getAccount(it.removePrefix("onedrive://").substringBefore('/')) != null) &&
                    (!FsPath.isDropbox(it) || dropboxStore.getAccount(it.removePrefix("dropbox://").substringBefore('/')) != null)) ||
                File(it).isDirectory || FsPath.zipSplit(it)?.let { z -> File(z.first).isFile } == true ||
                (needsRoot(it) && !FsPath.isZip(it) && it !in savedExternal)
        }
        val savedTabs = settings.tabs.filter(validSavedPath)
        val savedSecondaryTabs = (handle.get<Any>(STATE_SECONDARY_TABS) as? List<*>)
            ?.filterIsInstance<String>()
            ?.filter(validSavedPath)
            .orEmpty()

        // A torn/moved tab transferred from another Wayfinder window brings its full TabState snapshot.
        val claimedTransfer = if (picker == null) {
            com.droid.wayfinder.data.TabTransferRegistry.claimForNewWindow(initialTearSessionId, initialTearLaunchSecret)
        } else null
        if (claimedTransfer != null) {
            secondaryWindow = !claimedTransfer.promoteTargetToPrimary
            handle[EXTRA_NEW_WINDOW] = secondaryWindow
            if (!secondaryWindow) handle.remove<Any>(STATE_SECONDARY_TABS)
        }
        // A requested file (e.g. an .apk or Booklight file target) opens its enclosing folder with the file selected.
        val initialKnownRoots = buildSet {
            add(FsPath.normalize(primary))
            roots.forEach { add(FsPath.normalize(it.path)) }
            safMounts.forEach { add(FsPath.normalize(it.path)) }
            servers.saved().filter { it.mounted }.forEach { add(FsPath.normalize(it.rootPath)) }
            oneDriveStore.accounts().forEach { add(FsPath.normalize(it.rootPath)) }
            dropboxStore.accounts().forEach { add(FsPath.normalize(it.rootPath)) }
        }
        val startNorm = startPath?.let { localizeDocPath(FsPath.normalize(it)) }
        val startResolved = if (claimedTransfer == null && startNorm != null) {
            if (openStartAsWidgetFile && !FsPath.isVirtual(startNorm)) {
                val widgetFile = fileTarget(startNorm)
                    ?: FsPath.parent(startNorm)?.takeIf { it != FsPath.SMB_ROOT }?.let { it to startNorm }
                if (widgetFile != null) {
                    widgetFile.first to widgetFile.second
                } else {
                    archiveTarget(startNorm)?.let { it to null }
                }
            } else {
                resolveLaunchTabTarget(startNorm, revealInFolder = initialBooklightReveal, knownRoots = initialKnownRoots)
            }
        } else {
            null
        }
        val startFile = startResolved?.let { (dir, sel) -> sel?.let { dir to it } }
        val start = startResolved?.first
        val startShowsHidden = if (claimedTransfer != null) {
            hasHiddenSegment(claimedTransfer.path) || claimedTransfer.selection.any { hasHiddenSegment(it) }
        } else {
            start != null && (hasHiddenSegment(start) || startFile?.second?.let { hasHiddenSegment(it) } == true)
        }
        val startPaths = when {
            claimedTransfer != null -> listOf(claimedTransfer.path)
            picker != null -> listOf(start ?: File(primary, Environment.DIRECTORY_DOWNLOADS).path.takeIf { File(it).isDirectory } ?: primary)
            secondaryWindow -> if (start != null) listOf(start) else savedSecondaryTabs.ifEmpty { listOf(FsPath.RECENTS_ROOT) }
            start != null && openStartInNewTab -> savedTabs + start
            start != null -> listOf(start)
            else -> savedTabs.ifEmpty { listOf(FsPath.RECENTS_ROOT) }
        }
        if (!settings.isColumnVisible(settings.sortKey)) {
            settings.sortKey = SortKey.Name
            settings.sortAsc = true
        }
        val tabs = if (claimedTransfer != null) {
            listOf(tabStateFromTransfer(claimedTransfer))
        } else {
            startPaths.map { newTabState(it, external = if (it == start) !userPickedStart else it in savedExternal) }
        }
        val initialActiveIdx = when {
            claimedTransfer != null || secondaryWindow || picker != null -> 0
            start != null && openStartInNewTab -> tabs.lastIndex
            start != null -> 0
            else -> settings.activeTab
        }.coerceIn(0, tabs.lastIndex)
        val initialDrive = discoverDriveAccounts()
        val initialPhone = detectPhone(emptyList(), safMounts)
        val initialBtGranted = PhoneDetector.hasBluetoothConnectPermission(app)
        val initialLocalNetGranted = LocalNetworkAccess.hasPermission(app)
        val initialQuickAccess = PhoneDetector.isQuickAccessProviderAvailable(app)
        val initialLinux = GooglebookEcosystem.discoverLinuxRoot(app, primary, safMounts = safMounts)?.path
        val initialLinuxProvider = GooglebookEcosystem.findInstalledLinuxProviderAuthority(app)
        val initialWorkProfiles = GooglebookEcosystem.discoverWorkProfiles(app)
        val initialVisibility = SharedUi.sidebarVisibility.value
        val initialBooklightEnabled = com.droid.wayfinder.BooklightAppSearchSync.isSupported() &&
            SharedUi.booklightSearchEnabled.value
        val initialBooklightStatus = if (initialBooklightEnabled) {
            SharedUi.booklightStatus.value
        } else {
            BooklightStatusSnapshot(syncing = SharedUi.booklightStatus.value.syncing)
        }
        _state.value = AppState(
            tabs = tabs,
            activeId = tabs[initialActiveIdx].id,
            roots = roots, pins = pins, showHidden = settings.showHidden || startShowsHidden,
            sidebarVisible = settings.sidebarVisible, previewVisible = settings.previewVisible,
            sidebarWidth = settings.sidebarWidth, gridSize = settings.gridSize,
            marks = SharedUi.marks.value, zoom = settings.zoom.coerceIn(0.7f, 1.6f), theme = SharedUi.theme.value,
            modifiedColumn = settings.modifiedColumn,
            typeColumn = settings.typeColumn,
            sizeColumn = settings.sizeColumn,
            tagsColumn = settings.tagsColumn,
            permsColumn = settings.permsColumn,
            columnOrder = settings.columnOrder,
            columnWidths = settings.columnWidths,
            statusBarVisible = settings.statusBarVisible,
            rootAccess = rootMode,
            fileOpsBar = settings.fileOpsBar,
            touchHold = settings.touchHold,
            hideStatusBar = SharedUi.hideStatusBar.value,
            secondaryWindow = secondaryWindow,
            picker = picker,
            createFileName = picker?.suggestedName.orEmpty(),
            booklightSearchEnabled = initialBooklightEnabled,
            booklightIndexedCount = initialBooklightStatus.indexedCount,
            booklightCertStatus = initialBooklightStatus.certStatus,
            booklightSyncing = initialBooklightStatus.syncing,
            driveAccounts = initialDrive,
            oneDriveAccounts = oneDriveStore.accounts(),
            oneDriveDefaultClientId = oneDriveStore.defaultClientId,
            dropboxAccounts = dropboxStore.accounts(),
            dropboxDefaultAppKey = dropboxStore.defaultAppKey,
            pairedPhone = initialPhone,
            phoneConnected = initialPhone != null,
            bluetoothPermissionGranted = initialBtGranted,
            localNetworkPermissionGranted = initialLocalNetGranted,
            quickAccessAvailable = initialQuickAccess,
            linuxRootPath = initialLinux,
            linuxProviderAuthority = initialLinuxProvider,
            workProfiles = initialWorkProfiles,
            sidebarVisibility = initialVisibility,
            showSafMountTip = settings.showSafMountTip,
            localizedVirtualLabels = buildLocalizedVirtualLabels(),
        )
        refreshMounts()
        refreshDirectoryIndex()
        migrateLegacyDropboxAccounts()
        if (claimedTransfer != null) {
            persist()
            load(tabs[0].id, keepSelection = true)
            if (claimedTransfer.wasSearching && claimedTransfer.query.isNotBlank()) {
                setQuery(claimedTransfer.query)
            }
        } else {
            if (openStartInNewTab && start != null && picker == null && !secondaryWindow) persist()
            if (secondaryWindow) persist()
            tabs.forEachIndexed { i, t -> load(t.id, select = startFile?.second?.takeIf { i == initialActiveIdx }) }
            if (openStartAsWidgetFile && startNorm != null && picker == null && !FsPath.isVirtual(startNorm)) {
                openFile(startNorm, displayName = FsPath.name(startNorm))
            } else if (initialSearchQuery != null && picker == null) {
                openExternalSearch(initialSearchQuery)
            } else if (initialOpenDirectTarget != null && picker == null) {
                triggerBooklightDirectOpen(initialOpenDirectTarget, awaitSubscriber = true)
            }
        }
        revealInTree(_state.value.active.path)
        roots.firstOrNull()?.let { ensureChildren(it.path) }
        if (initialVisibility.networkAndCloud && initialLocalNetGranted) {
            discovery.start()
        }
        viewModelScope.launch {
            discovery.hosts.collect { _state.update { s -> s.copy(network = networkEntries()) } }
        }
        viewModelScope.launch {
            discovery.scanning.collect { sc -> _state.update { s -> s.copy(scanning = sc) } }
        }
        _state.update { it.copy(network = networkEntries()) }
        viewModelScope.launch {
            SharedUi.marks.collect { m ->
                val changed = m != _state.value.marks
                _state.update { it.copy(marks = m) }
                // Starred / tag views list marked items, so they follow changes (also from other windows).
                if (changed) {
                    listOfNotNull(_state.value.mainTab, _state.value.secondary)
                        .filter { it.path == FsPath.STARRED_ROOT || FsPath.tagOf(it.path) != null }
                        .forEach { load(it.id, keepSelection = true) }
                    syncBooklightIndex()
                }
            }
        }
        viewModelScope.launch { SharedUi.theme.collect { t -> _state.update { it.copy(theme = t) } } }
        viewModelScope.launch { SharedUi.hideStatusBar.collect { h -> _state.update { it.copy(hideStatusBar = h) } } }
        viewModelScope.launch { SharedUi.sidebarVisibility.collect { vis -> onSidebarVisibilityUpdated(vis) } }
        viewModelScope.launch { SharedUi.rootAccess.collect { onRootAccessChanged() } }
        viewModelScope.launch {
            SharedUi.booklightSearchEnabled.collect { enabled ->
                val effective = enabled && com.droid.wayfinder.BooklightAppSearchSync.isSupported()
                if (!effective) {
                    booklightSyncGen.incrementAndGet()
                    booklightSyncImmediate.set(false)
                    booklightSyncToast.set(false)
                    booklightSyncJob?.cancel()
                    booklightSyncJob = null
                    SharedUi.setBooklightSyncActive(booklightSyncOwnerKey, false)
                    synchronized(visitedBooklightFiles) { visitedBooklightFiles.clear() }
                }
                _state.update {
                    it.copy(
                        booklightSearchEnabled = effective,
                        booklightIndexedCount = if (effective) it.booklightIndexedCount else 0,
                        booklightCertStatus = if (effective) it.booklightCertStatus else com.droid.wayfinder.BooklightCertStatus.NotInstalled,
                        booklightSyncing = SharedUi.booklightStatus.value.syncing,
                    )
                }
            }
        }
        viewModelScope.launch {
            SharedUi.booklightStatus.collect { status ->
                _state.update {
                    it.copy(
                        booklightIndexedCount = if (it.booklightSearchEnabled) status.indexedCount else 0,
                        booklightCertStatus = if (it.booklightSearchEnabled) status.certStatus else com.droid.wayfinder.BooklightCertStatus.NotInstalled,
                        booklightSyncing = status.syncing,
                    )
                }
            }
        }

        if (initialVisibility.phone) {
            PhoneDetector.warmConnectedClassicProfiles(app) {
                if (_state.value.sidebarVisibility.phone) refreshPhoneStatus()
            }
            refreshPhoneStatus()
        }
        phoneReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!_state.value.sidebarVisibility.phone) return
                val btDevice = intent?.let {
                    androidx.core.content.IntentCompat.getParcelableExtra(it, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                }
                when (intent?.action) {
                    BluetoothDevice.ACTION_ACL_CONNECTED -> {
                        PhoneDetector.onBluetoothAclChanged(btDevice, connected = true)
                        refreshPhoneStatus(stagedRetry = true)
                    }
                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                        PhoneDetector.onBluetoothAclChanged(btDevice, connected = false)
                        refreshPhoneStatus(disconnectRetry = true)
                    }
                    BluetoothAdapter.ACTION_STATE_CHANGED -> {
                        val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                        if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                            PhoneDetector.clearActiveBluetoothPhones()
                            refreshPhoneStatus(disconnectRetry = true)
                        } else if (state == BluetoothAdapter.STATE_ON) {
                            PhoneDetector.warmConnectedClassicProfiles(app) { refreshPhoneStatus() }
                            refreshPhoneStatus(stagedRetry = true)
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> refreshPhoneStatus(disconnectRetry = true)
                    else -> refreshPhoneStatus(stagedRetry = true)
                }
            }
        }
        val phoneFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        runCatching {
            ContextCompat.registerReceiver(app, phoneReceiver, phoneFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        packageReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val pkg = intent?.data?.schemeSpecificPart.orEmpty()
                if (
                    pkg.isEmpty() ||
                    pkg == "com.google.ambient.streaming" ||
                    pkg == "com.android.mtp" ||
                    pkg == "com.google.android.apps.docs" ||
                    pkg.contains("virtualization.terminal")
                ) {
                    refreshMounts()
                    if (_state.value.sidebarVisibility.phone) {
                        refreshPhoneStatus(stagedRetry = true)
                    }
                }
            }
        }
        val pkgFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        runCatching {
            ContextCompat.registerReceiver(app, packageReceiver, pkgFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            runCatching {
                val sm = app.getSystemService(StorageManager::class.java)
                val cb = object : StorageManager.StorageVolumeCallback() {
                    override fun onStateChanged(volume: android.os.storage.StorageVolume) {
                        _state.update { it.copy(roots = loadRoots()) }
                        if (_state.value.sidebarVisibility.phone) {
                            refreshPhoneStatus(stagedRetry = true)
                        }
                        refreshDirectoryIndex()
                    }
                }
                sm?.registerStorageVolumeCallback(ContextCompat.getMainExecutor(app), cb)
                storageVolumeCallback = cb
            }
        }
        val observer = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                if (!_state.value.sidebarVisibility.phone && PhoneDetector.isPhoneAuthority(uri?.authority)) return
                refreshMounts()
            }
        }
        rootsObserver = observer
        for (auth in listOf(GoogleDriveManager.DOCS_AUTHORITY, PhoneDetector.QUICK_ACCESS_AUTHORITY, PhoneDetector.MTP_AUTHORITY)) {
            runCatching {
                val rootsUri = android.provider.DocumentsContract.buildRootsUri(auth)
                app.contentResolver.registerContentObserver(rootsUri, true, observer)
            }
        }
        if (initialVisibility.phone) {
            registerPhoneTreeObservers()
        }
        viewModelScope.launch {
            _state
                .map { s -> visibleWatchableLocalDirs(s) }
                .distinctUntilChanged()
                .collect { dirs -> liveWatcher.updateVisibleLocalDirs(dirs) }
        }
    }

    /**
     * Starts or stops lightweight live folder watching (MediaStore [android.database.ContentObserver] plus
     * targeted [android.os.FileObserver]s on the 1–2 currently visible local folders). Driven by
     * `MainActivity` `ON_START` / `ON_STOP` so backgrounded windows hold zero active watchers, and performs
     * a silent catch-up refresh when returning from `ON_STOP -> ON_START` (e.g. desktop multi-window where
     * another window retains focus and `ON_RESUME` does not fire).
     */
    fun setLiveWatchActive(active: Boolean) {
        val shouldCatchUp = if (active) {
            val catchUp = liveWatchNeedsCatchUpOnStart
            liveWatchEverStarted = true
            liveWatchNeedsCatchUpOnStart = false
            catchUp
        } else {
            if (liveWatchEverStarted) {
                liveWatchNeedsCatchUpOnStart = true
            }
            false
        }
        liveWatcher.setActive(active, visibleWatchableLocalDirs(_state.value))
        if (shouldCatchUp) {
            catchUpAfterLiveWatchStopped()
        }
    }

    private fun catchUpAfterLiveWatchStopped() {
        invalidateRecentsCache()
        val s = _state.value
        val vis = visibleTabIds(s)
        val allOpenTabs = buildList(s.tabs.size + 1) {
            addAll(s.tabs)
            s.secondary?.let { sec -> if (s.tabs.none { it.id == sec.id }) add(sec) }
        }
        val deferReloads = s.ops.isNotEmpty()
        for (t in allOpenTabs) {
            if (!LiveFolderWatchPlanner.isLocalOrCollectionPath(t.path)) continue
            if (t.id !in vis) {
                stale += t.id
            } else if (!deferReloads) {
                if (t.id in activeExplicitLoadTokens) {
                    pendingSilentReloadAfterExplicit += t.id
                    if (t.path == FsPath.RECENTS_ROOT) {
                        pendingSilentRecentsDirsByTab.remove(t.id)
                        pendingSilentRecentsOverflowTabs += t.id
                    }
                } else if (t.path == FsPath.RECENTS_ROOT) {
                    silentRefreshRecents(t.id, emptySet(), includeFullScan = true)
                } else {
                    load(t.id, keepSelection = true, silent = true)
                }
            }
        }
    }

    private fun visibleTabIds(s: AppState): Set<Long> = buildSet(2) {
        if (s.tabs.isNotEmpty()) add(s.mainTab.id)
        if (s.dualPane) s.secondary?.let { add(it.id) }
    }

    private fun visibleWatchableLocalDirs(s: AppState = _state.value): Set<String> {
        val vis = visibleTabIds(s)
        val snapshots = buildList(s.tabs.size + 1) {
            s.tabs.forEach { t -> add(WatchedTabSnapshot(t.id, t.path, t.id in vis)) }
            s.secondary?.let { sec -> add(WatchedTabSnapshot(sec.id, sec.path, sec.id in vis)) }
        }
        val localRoots = s.roots.map { it.path }.filter { FsPath.isLocalFile(it) }
        return LiveFolderWatchPlanner.visibleWatchableLocalDirs(snapshots, localRoots, privateLocalDataDirs)
    }

    private fun buildLiveWatchContext(): LiveWatchContext {
        val s = _state.value
        val vis = visibleTabIds(s)
        val snapshots = buildList(s.tabs.size + 1) {
            for (t in s.tabs) {
                add(
                    WatchedTabSnapshot(
                        id = t.id,
                        path = t.path,
                        isVisible = t.id in vis,
                        existingChildPaths = if (t.id in vis) t.entries.mapTo(HashSet(t.entries.size)) { it.path } else emptySet(),
                    ),
                )
            }
            s.secondary?.let { sec ->
                add(
                    WatchedTabSnapshot(
                        id = sec.id,
                        path = sec.path,
                        isVisible = sec.id in vis,
                        existingChildPaths = if (sec.id in vis) sec.entries.mapTo(HashSet(sec.entries.size)) { it.path } else emptySet(),
                    ),
                )
            }
        }
        val markedPaths = buildSet {
            addAll(s.marks.starred)
            addAll(s.marks.tags.keys)
        }
        return LiveWatchContext(
            tabs = snapshots,
            localRoots = s.roots.map { it.path }.filter { FsPath.isLocalFile(it) },
            primaryRoot = primary,
            trashDir = File(primary, ".Wayfinder-Trash").path,
            markedPaths = markedPaths,
            privateDirs = privateLocalDataDirs,
            showHidden = s.showHidden,
        )
    }

    private fun queuePendingSilentRecentsDirs(tabId: Long, dirs: Set<String>) {
        if (tabId in pendingSilentRecentsOverflowTabs || dirs.isEmpty()) return
        val bucket = pendingSilentRecentsDirsByTab.getOrPut(tabId) { LinkedHashSet() }
        for (d in dirs) {
            if (d !in bucket && bucket.size >= MAX_PENDING_RECENTS_DIRS_PER_TAB) {
                pendingSilentRecentsDirsByTab.remove(tabId)
                pendingSilentRecentsOverflowTabs += tabId
                return
            }
            bucket += d
        }
    }

    private fun clearQueuedSilentRecentsDirs(tabId: Long) {
        pendingSilentRecentsDirsByTab.remove(tabId)
        pendingSilentRecentsOverflowTabs.remove(tabId)
    }

    private fun applyLiveRefreshPlan(plan: LiveRefreshPlan) {
        if (plan.staleBackgroundTabIds.isNotEmpty()) {
            for (id in plan.staleBackgroundTabIds) {
                if (_state.value.tabById(id) != null) stale += id
            }
        }
        if (plan.invalidateRecentsCache) {
            invalidateRecentsCache()
        }
        if (_state.value.ops.isNotEmpty()) {
            // Defer mid-operation UI reloads while internal file operations are in flight;
            // launchOp's finally block runs refreshAll() once the operation completes.
            return
        }
        for (id in plan.reloadVisibleLocalTabIds) {
            if (id in activeExplicitLoadTokens) {
                pendingSilentReloadAfterExplicit += id
                continue
            }
            load(id, keepSelection = true, silent = true)
        }
        for (id in plan.reloadVisibleMarkedTabIds) {
            if (id in activeExplicitLoadTokens) {
                pendingSilentReloadAfterExplicit += id
                continue
            }
            load(id, keepSelection = true, silent = true)
        }
        for (id in plan.reloadVisibleRecentsTabIds) {
            if (id in activeExplicitLoadTokens) {
                pendingSilentReloadAfterExplicit += id
                queuePendingSilentRecentsDirs(id, plan.changedLocalDirs)
                continue
            }
            silentRefreshRecents(id, plan.changedLocalDirs)
        }
    }

    private fun clearTabLoadTracking(id: Long) {
        loadJobs.remove(id)?.cancel()
        activeExplicitLoadTokens.remove(id)
        pendingSilentReloadAfterExplicit.remove(id)
        clearQueuedSilentRecentsDirs(id)
        stale.remove(id)
    }

    internal fun reconcileDirectSearchResults(
        cur: TabState,
        dirPath: String,
        freshDirectEntries: List<FileEntry>,
        nowMs: Long,
    ): List<FileEntry>? {
        val prevResults = cur.searchResults ?: return null
        if (cur.searching || cur.query.isBlank() || !FsPath.isLocalFile(dirPath)) return prevResults
        val normDir = LiveFolderWatchPlanner.normalizeLocalSlashes(dirPath)
        val freshByPath = freshDirectEntries.associateBy { LiveFolderWatchPlanner.normalizeLocalSlashes(it.path) }
        val seenPaths = HashSet<String>(prevResults.size + freshDirectEntries.size)
        val reconciled = ArrayList<FileEntry>(prevResults.size + 4)
        for (item in prevResults) {
            val normItem = LiveFolderWatchPlanner.normalizeLocalSlashes(item.path)
            if (FsPath.parent(normItem) == normDir) {
                val updated = freshByPath[normItem]
                if (updated != null && seenPaths.add(normItem)) {
                    reconciled += updated
                }
            } else if (seenPaths.add(normItem)) {
                reconciled += item
            }
        }
        val needle = foldForSearch(cur.query.trim())
        for (entry in freshDirectEntries) {
            val normEntry = LiveFolderWatchPlanner.normalizeLocalSlashes(entry.path)
            if (normEntry !in seenPaths &&
                GooglebookEcosystem.matchesSearchQuery(entry, needle) &&
                cur.searchFilter.matches(entry, nowMs) &&
                seenPaths.add(normEntry)
            ) {
                reconciled += entry
            }
        }
        return reconciled
    }

    private fun pruneSearchResultsForMissingFolder(cur: TabState, missingDirPath: String): List<FileEntry>? {
        val prev = cur.searchResults ?: return null
        if (!FsPath.isLocalFile(missingDirPath) || cur.searchFilter.scope == SearchScope.Folder) {
            return null
        }
        val normMissing = LiveFolderWatchPlanner.normalizeLocalSlashes(missingDirPath)
        return prev.filterNot { item ->
            FsPath.isLocal(item.path) &&
                FsPath.isWithin(normMissing, LiveFolderWatchPlanner.normalizeLocalSlashes(item.path))
        }.takeIf { it.isNotEmpty() }
    }

    /** Registers [rootsObserver] on persisted phone tree URIs so 3P installs receive live Cross-Device / MTP updates. */
    private fun registerPhoneTreeObservers() {
        val observer = rootsObserver ?: return
        for (sm in safMounts) {
            if (!isPhoneSafMount(sm)) continue
            if (observedPhoneTreeUris.add(sm.uri)) {
                runCatching {
                    app.contentResolver.registerContentObserver(Uri.parse(sm.uri), true, observer)
                }
            }
        }
    }

    /** Removes cached downloads (open / picker results) older than TTL, and sweeps orphaned encrypted staging. */
    private fun cleanCaches() {
        com.droid.wayfinder.data.CacheJanitor.sweepOrphanedEncryptedStaging(app.cacheDir)
        com.droid.wayfinder.data.CacheJanitor.pruneStaleCaches(app.cacheDir)
    }

    private fun trackEncryptedStagedFile(dir: File, filePath: String) {
        encryptedStagedDirs += dir
        runCatching {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                app,
                "${app.packageName}.fileprovider",
                File(filePath),
            )
            encryptedStagedUris += uri
        }
    }

    private fun clearStagedRemoteZip() {
        val prev = stagedRemoteZip
        stagedRemoteZip = null
        prev?.second?.let { runCatching { it.delete() } }
    }

    private fun wipeEncryptedStagedFiles() {
        clearStagedRemoteZip()
        val uris = synchronized(encryptedStagedUris) { encryptedStagedUris.toList().also { encryptedStagedUris.clear() } }
        for (uri in uris) {
            runCatching {
                app.revokeUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
        }
        val dirs = synchronized(encryptedStagedDirs) { encryptedStagedDirs.toList().also { encryptedStagedDirs.clear() } }
        for (dir in dirs) {
            runCatching { FileInfo.deleteTree(dir) }
        }
        // Unregister and delete only this window's encrypted staging subtrees so sibling desktop
        // windows and freshly returned picker/enc/ URIs remain undisturbed.
        runCatching { com.droid.wayfinder.data.CacheJanitor.unregisterSession(app.cacheDir, vmSessionId) }
    }

    override fun onCleared() {
        liveWatcher.close()
        activeExplicitLoadTokens.clear()
        pendingSilentReloadAfterExplicit.clear()
        pendingSilentRecentsDirsByTab.clear()
        pendingSilentRecentsOverflowTabs.clear()
        pendingLocalNetworkAction = null
        stale.clear()
        discovery.stop()
        zipVerifyJob?.cancel()
        zipVerifyJob = null
        pendingZipAction = null
        pendingZipCancel = null
        pendingZipRemoteStamp = null
        repo.zip.clearAllPasswords()
        wipeEncryptedStagedFiles()
        phoneRetryJob?.cancel()
        phoneRetryJob = null
        oneDriveAuthJob?.cancel()
        oneDriveAuthJob = null
        dropboxAuthJob?.cancel()
        dropboxAuthJob = null
        shortcutSyncJob?.cancel()
        shortcutSyncJob = null
        systemClipboardJob?.cancel()
        systemClipboardJob = null
        externalDragRefreshJob?.cancel()
        externalDragRefreshJob = null
        booklightSyncGen.incrementAndGet()
        booklightSyncJob?.cancel()
        booklightSyncJob = null
        booklightClearJob?.cancel()
        booklightClearJob = null
        SharedUi.setBooklightSyncActive(booklightSyncOwnerKey, false)
        directoryIndexGen.incrementAndGet()
        directoryIndexJob?.cancel()
        directoryIndexJob = null
        addressSegmentGen.incrementAndGet()
        addressSegmentJob?.cancel()
        addressSegmentJob = null
        phoneReceiver?.let {
            runCatching { app.unregisterReceiver(it) }
            phoneReceiver = null
        }
        packageReceiver?.let {
            runCatching { app.unregisterReceiver(it) }
            packageReceiver = null
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            (storageVolumeCallback as? StorageManager.StorageVolumeCallback)?.let { cb ->
                runCatching { app.getSystemService(StorageManager::class.java)?.unregisterStorageVolumeCallback(cb) }
            }
            storageVolumeCallback = null
        }
        rootsObserver?.let {
            runCatching { app.contentResolver.unregisterContentObserver(it) }
            rootsObserver = null
        }
        observedPhoneTreeUris.clear()
    }

    private fun detectPhone(
        mounts: List<Mount>,
        safs: List<SafMount> = safMounts,
    ): com.droid.wayfinder.data.PairedPhone? {
        val override = safPhoneMountReachabilityOverride
        return if (override != null) {
            PhoneDetector.detectPairedPhone(app, mounts, safs, override)
        } else {
            PhoneDetector.detectPairedPhone(app, mounts, safs)
        }
    }

    private fun isPhoneSafMount(m: SafMount): Boolean {
        val auth = runCatching { Uri.parse(m.uri).authority }.getOrNull()
        return PhoneDetector.isPhoneAuthority(auth) || PhoneDetector.isPhoneMount(m.label)
    }

    /**
     * Updates tabs and sidebar tree state when a phone dynamically mounts or disconnects:
     *  - On auto-mount: tabs waiting at `phone://` automatically enter the newly mounted phone path.
     *  - On disconnect: tabs inside the disconnected phone mount fall back cleanly to `phone://`.
     */
    private fun applyPhoneTransition(
        previousPhone: com.droid.wayfinder.data.PairedPhone?,
        newPhone: com.droid.wayfinder.data.PairedPhone?,
    ) {
        val prevMountedPath = previousPhone?.takeIf { it.isMounted && it.path != FsPath.PHONE_ROOT }?.path
        val newMountedPath = newPhone?.takeIf { it.isMounted && it.path != FsPath.PHONE_ROOT }?.path
        if (prevMountedPath == newMountedPath) return

        val tabsToReload = ArrayList<Long>()
        if (newMountedPath != null) {
            _state.update { s ->
                val updatedTabs = s.tabs.map { t ->
                    if (t.path == FsPath.PHONE_ROOT) {
                        tabsToReload += t.id
                        t.navigatedTo(newMountedPath)
                    } else {
                        t
                    }
                }
                val updatedSecondary = s.secondary?.let { t ->
                    if (t.path == FsPath.PHONE_ROOT) {
                        tabsToReload += t.id
                        t.navigatedTo(newMountedPath)
                    } else {
                        t
                    }
                }
                s.copy(tabs = updatedTabs, secondary = updatedSecondary)
            }
        }
        if (prevMountedPath != null && newMountedPath != prevMountedPath) {
            val fallbackPath = newMountedPath ?: FsPath.PHONE_ROOT
            _state.update { s ->
                val updatedTabs = s.tabs.map { t ->
                    if (FsPath.isWithin(prevMountedPath, t.path)) {
                        tabsToReload += t.id
                        t.navigatedTo(fallbackPath).copy(
                            back = t.back.filterNot { FsPath.isWithin(prevMountedPath, it) },
                        )
                    } else {
                        t
                    }
                }
                val updatedSecondary = s.secondary?.let { t ->
                    if (FsPath.isWithin(prevMountedPath, t.path)) {
                        tabsToReload += t.id
                        t.navigatedTo(fallbackPath).copy(
                            back = t.back.filterNot { FsPath.isWithin(prevMountedPath, it) },
                        )
                    } else {
                        t
                    }
                }
                val prunedTree = s.tree.copy(
                    expanded = s.tree.expanded.filterNotTo(HashSet()) { FsPath.isWithin(prevMountedPath, it) },
                    children = s.tree.children.filterKeys { !FsPath.isWithin(prevMountedPath, it) },
                    loading = s.tree.loading.filterNotTo(HashSet()) { FsPath.isWithin(prevMountedPath, it) },
                )
                s.copy(tabs = updatedTabs, secondary = updatedSecondary, tree = prunedTree)
            }
        }
        if (tabsToReload.isNotEmpty()) {
            persist()
            tabsToReload.distinct().forEach { load(it) }
        }
    }

    fun requestBluetoothPermission() {
        emit(UiEvent.RequestBluetoothPermission)
    }

    fun onBluetoothPermissionResult(granted: Boolean) {
        val localNetNow = LocalNetworkAccess.hasPermission(app)
        _state.update {
            it.copy(
                bluetoothPermissionGranted = granted || PhoneDetector.hasBluetoothConnectPermission(app),
                localNetworkPermissionGranted = localNetNow,
                localNetworkPermissionPermanentlyDenied = if (localNetNow) false else it.localNetworkPermissionPermanentlyDenied,
            )
        }
        if (localNetNow && _state.value.sidebarVisibility.networkAndCloud && !discovery.isStarted) {
            discovery.start()
        } else if (!localNetNow && discovery.isStarted) {
            discovery.stop()
        }
        if (granted) {
            PhoneDetector.warmConnectedClassicProfiles(app) { refreshPhoneStatus() }
        }
        refreshPhoneStatus(stagedRetry = granted)
    }

    fun requestLocalNetworkPermission(
        directPrompt: Boolean = true,
        rescanOnGrant: Boolean = false,
        reloadTabId: Long? = null,
    ) {
        if (LocalNetworkAccess.hasPermission(app)) {
            onLocalNetworkPermissionResult(granted = true)
            return
        }
        if (reloadTabId != null || rescanOnGrant) {
            pendingLocalNetworkAction = PendingLocalNetworkAction.ReloadTab(
                tabId = reloadTabId ?: tab.id,
                rescanNetwork = rescanOnGrant,
            )
        }
        if (_state.value.localNetworkPermissionPermanentlyDenied) {
            if (directPrompt) {
                openAppDetailsSettings()
            } else {
                showDialog(Dialog.LocalNetworkPermission(forDiscovery = rescanOnGrant))
            }
            return
        }
        if (directPrompt) {
            emit(UiEvent.RequestLocalNetworkPermission)
        } else {
            showDialog(Dialog.LocalNetworkPermission(forDiscovery = rescanOnGrant))
        }
    }

    fun confirmLocalNetworkRationale() {
        val pending = pendingLocalNetworkAction
        if (_state.value.dialog is Dialog.LocalNetworkPermission) {
            showDialog(null)
            pendingLocalNetworkAction = pending
        }
        if (_state.value.localNetworkPermissionPermanentlyDenied) {
            openAppDetailsSettings()
        } else {
            emit(UiEvent.RequestLocalNetworkPermission)
        }
    }

    fun dismissLocalNetworkRationale() {
        pendingLocalNetworkAction = null
        dismissDialog()
    }

    fun openAppDetailsSettings() {
        pendingLocalNetworkAction = null
        if (_state.value.dialog is Dialog.LocalNetworkPermission) {
            showDialog(null)
        }
        emit(UiEvent.OpenAppDetailsSettings)
    }

    fun onLocalNetworkPermissionResult(granted: Boolean, permanentlyDenied: Boolean = false) {
        val effectiveGranted = granted || LocalNetworkAccess.hasPermission(app)
        val btGranted = PhoneDetector.hasBluetoothConnectPermission(app)
        _state.update {
            it.copy(
                localNetworkPermissionGranted = effectiveGranted,
                localNetworkPermissionPermanentlyDenied = if (effectiveGranted) false else permanentlyDenied,
                bluetoothPermissionGranted = btGranted,
            )
        }
        val action = pendingLocalNetworkAction
        pendingLocalNetworkAction = null
        if (!effectiveGranted) {
            if (discovery.isStarted) discovery.stop()
            return
        }

        if (_state.value.sidebarVisibility.networkAndCloud && !discovery.isStarted) {
            discovery.start()
        }
        var handledTabId: Long? = null
        when (action) {
            is PendingLocalNetworkAction.ReloadTab -> {
                handledTabId = action.tabId
                if (action.rescanNetwork) {
                    if (!discovery.isStarted) discovery.start()
                    discovery.scan(force = true)
                }
                load(action.tabId, keepSelection = true)
            }
            is PendingLocalNetworkAction.ExpandTree -> {
                expandTree(action.path)
            }
            null -> Unit
        }
        val s = _state.value
        val visIds = visibleTabIds(s)
        for (t in s.tabs + listOfNotNull(s.secondary)) {
            if (t.id == handledTabId) continue
            val waitedOnLocalNet = t.error?.requiresLocalNetwork == true ||
                LocalNetworkAccess.requiresPermissionForServerPath(t.path)
            if (!waitedOnLocalNet) continue
            if (t.id in visIds) {
                load(t.id, keepSelection = true)
            } else {
                stale += t.id
            }
        }
    }

    fun refreshPhoneStatus(stagedRetry: Boolean = false, disconnectRetry: Boolean = false) {
        if (stagedRetry || disconnectRetry) {
            phoneRetryJob?.cancel()
        }
        val delays = when {
            stagedRetry -> phoneConnectRetryDelaysMs
            disconnectRetry -> phoneDisconnectRetryDelaysMs
            else -> longArrayOf(0L)
        }
        val job = viewModelScope.launch {
            for (delayMs in delays) {
                if (delayMs > 0L) withContext(Dispatchers.Default) { kotlinx.coroutines.delay(delayMs) }
                val snapshot = withContext(Dispatchers.IO) {
                    synchronized(safMountsLock) {
                        syncPersistedSafMounts()
                    }
                    val saved = servers.saved()
                    val serverMounts = saved.filter { it.mounted }.map { sv ->
                        Mount(
                            sv.rootPath,
                            sv.label,
                            "${sv.protocol.label}${if (sv.user.isNotEmpty() && !sv.guest) " · ${sv.user}" else ""}",
                            sv.key,
                            saf = false,
                        )
                    }
                    val phone = detectPhone(serverMounts, safMounts)
                    val btGranted = PhoneDetector.hasBluetoothConnectPermission(app)
                    val qaAvailable = PhoneDetector.isQuickAccessProviderAvailable(app)
                    (saved to phone) to (btGranted to qaAvailable)
                }
                val (pair, flags) = snapshot
                val (btGranted, qaAvailable) = flags
                val (saved, phone) = pair
                val prevPhone = _state.value.pairedPhone
                _state.update {
                    val freshMounts = computeMounts(saved, phone?.takeIf { p -> p.isMounted }?.path, it.linuxRootPath)
                    it.copy(
                        savedServers = saved,
                        mounts = freshMounts,
                        network = networkEntries(saved, freshMounts),
                        pairedPhone = phone,
                        phoneConnected = phone != null,
                        bluetoothPermissionGranted = btGranted,
                        quickAccessAvailable = qaAvailable,
                    )
                }
                registerPhoneTreeObservers()
                applyPhoneTransition(prevPhone, phone)
                if (stagedRetry && phone?.isMounted == true) break
                if (disconnectRetry && phone?.isMounted != true) break
            }
        }
        if (stagedRetry || disconnectRetry) {
            phoneRetryJob = job
        }
    }

    // ---------------------------------------------------------------- setup helpers

    private fun loadRoots(): List<RootVolume> {
        val sm = app.getSystemService(StorageManager::class.java)
        val disallowPhysicalMedia = GooglebookEcosystem.isPhysicalMediaMountDisallowed(app)
        val primaryFree = runCatching {
            val stat = android.os.StatFs(primary)
            str(com.droid.wayfinder.R.string.storage_free_format, com.droid.wayfinder.data.formatSize(stat.availableBytes.coerceAtLeast(0L), app.activeLocale()))
        }.getOrNull()
        val vols = sm.storageVolumes
            .filter { it.state == Environment.MEDIA_MOUNTED && it.directory != null && (!disallowPhysicalMedia || it.isPrimary) }
            .map { RootVolume(it.directory!!.path, if (it.isPrimary) str(com.droid.wayfinder.R.string.nav_internal_storage) else it.getDescription(app), !it.isPrimary, if (it.isPrimary) primaryFree else null, isPrimary = it.isPrimary) }
            .toMutableList()

        // Also discover any additional mounted storage directories under /storage (SD cards, USB drives, MTP mounts)
        if (!disallowPhysicalMedia) {
            runCatching {
                File("/storage").listFiles()?.forEach { f ->
                    if (f.isDirectory && f.name != "emulated" && f.name != "self") {
                        val p = f.absolutePath
                        if (vols.none { it.path == p }) {
                            vols += RootVolume(p, f.name, true)
                        }
                    }
                }
            }
        }
        GooglebookEcosystem.discoverLinuxRoot(app, primary, safMounts = safMounts)?.let { linuxRoot ->
            if (vols.none { it.path == linuxRoot.path }) {
                val locLabel = if (linuxRoot.label.equals("Linux files", ignoreCase = true)) {
                    str(com.droid.wayfinder.R.string.palette_linux_files)
                } else linuxRoot.label
                val locSub = if (linuxRoot.subtitle.equals("Linux development environment", ignoreCase = true)) {
                    str(com.droid.wayfinder.R.string.settings_linux_default_subtitle)
                } else linuxRoot.subtitle
                vols += linuxRoot.copy(label = locLabel, subtitle = locSub)
            }
        }
        return vols.ifEmpty { listOf(RootVolume(primary, str(com.droid.wayfinder.R.string.nav_internal_storage), false, primaryFree, isPrimary = true)) }
            .sortedByDescending { !it.removable }
    }

    private fun defaultPins(roots: List<RootVolume>): List<String> {
        val base = roots.first().path
        return listOf("Download", "Documents", "Pictures", "Music", "Movies")
            .map { File(base, it) }.filter { it.isDirectory }.map { it.path }
    }

    private fun newTabState(path: String, external: Boolean = false) = TabState(
        id = nextTabId++, path = FsPath.normalize(path), external = external,
        viewMode = settings.viewMode, sortKey = settings.sortKey, sortAsc = settings.sortAsc,
        recentsNowMs = System.currentTimeMillis(),
    )

    private fun tabStateFromTransfer(transferred: com.droid.wayfinder.data.TransferredTab): TabState {
        val safeSortKey = if (!settings.isColumnVisible(transferred.sortKey) && transferred.viewMode == ViewMode.Details) {
            SortKey.Name
        } else {
            transferred.sortKey
        }
        return TabState(
            id = nextTabId++,
            path = FsPath.normalize(transferred.path),
            external = transferred.external,
            back = transferred.back,
            forward = transferred.forward,
            entries = transferred.entries,
            loading = false,
            error = null,
            selection = transferred.selection,
            anchor = transferred.anchor,
            focused = transferred.focused,
            viewMode = transferred.viewMode,
            sortKey = safeSortKey,
            sortAsc = if (safeSortKey != transferred.sortKey) true else transferred.sortAsc,
            query = transferred.query,
            searchResults = transferred.searchResults,
            searching = false,
            searchFilter = transferred.searchFilter,
            recentsFilter = transferred.recentsFilter,
            recentsNowMs = transferred.recentsNowMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
        )
    }

    /** Saved (mounted) servers and SAF mounts for the sidebar's "Network & cloud" section. */
    private fun computeMounts(
        saved: List<SavedServer>,
        mountedPhonePath: String? = _state.value.pairedPhone?.takeIf { it.isMounted }?.path,
        linuxPath: String? = _state.value.linuxRootPath,
    ): List<Mount> =
        saved.filter { it.mounted }.map { sv ->
            Mount(sv.rootPath, sv.label, "${sv.protocol.label}${if (sv.user.isNotEmpty() && !sv.guest) " · ${sv.user}" else ""}", sv.key, saf = false)
        } + safMounts
            .filter { m -> (!isPhoneSafMount(m) || m.path == mountedPhonePath) && m.path != linuxPath }
            .map { m -> Mount(m.path, m.label, str(com.droid.wayfinder.R.string.mount_cloud_provider_subtitle), m.id, saf = true) }

    private fun rewriteSafPath(path: String, redirects: Map<String, String>): String {
        for ((oldId, newId) in redirects) {
            val oldRoot = "${RemoteUri.SAF_SCHEME}://$oldId"
            if (path == oldRoot) return "${RemoteUri.SAF_SCHEME}://$newId"
            if (path.startsWith("$oldRoot/")) return "${RemoteUri.SAF_SCHEME}://$newId${path.substring(oldRoot.length)}"
        }
        return path
    }

    private fun migrateRedirectedSafPaths(redirects: Map<String, String>) {
        if (redirects.isEmpty()) return
        settings.pins?.let { pins ->
            val updatedPins = pins.map { rewriteSafPath(it, redirects) }.distinct()
            if (updatedPins != pins) settings.pins = updatedPins
        }
        val tabs = settings.tabs
        if (tabs.isNotEmpty()) {
            val updatedTabs = tabs.map { rewriteSafPath(it, redirects) }
            if (updatedTabs != tabs) settings.tabs = updatedTabs
        }
    }

    private fun discoverDriveAccounts(mounts: List<SafMount> = safMounts): List<com.droid.wayfinder.data.DriveAccount> =
        GoogleDriveManager.discoverAccounts(
            context = app,
            mounts = mounts,
            savedRoots = settings.driveAccountRoots,
            unlinkedLabelFormatter = { sqlId ->
                if (!sqlId.isNullOrBlank()) {
                    str(com.droid.wayfinder.R.string.google_drive_unlinked_numbered_subtitle, sqlId)
                } else {
                    str(com.droid.wayfinder.R.string.google_drive_unlinked_subtitle)
                }
            },
        )

    private fun buildSafMountLabel(
        uri: Uri,
        explicitDriveEmail: String?,
        expectedDriveRootId: String?,
        existingMounts: List<SafMount>,
    ): String {
        val treeId = runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri) }.getOrDefault("")
        val authority = uri.authority.orEmpty()
        val provider = SafLabels.providerLabel(authority, treeId)
        val name = GoogleDriveManager.queryTreeDisplayName(app, uri)
        if (authority == GoogleDriveManager.DOCS_AUTHORITY) {
            val resolvedEmail = GoogleDriveManager.resolveDriveAccountEmail(
                context = app,
                treeUri = uri,
                explicitEmail = explicitDriveEmail,
                expectedRootId = expectedDriveRootId,
                mounts = existingMounts,
                savedRoots = settings.driveAccountRoots,
            )
            return GoogleDriveManager.buildDriveSafLabel(name, resolvedEmail)
        }
        return when {
            PhoneDetector.isPhoneAuthority(authority) -> name?.takeIf { it.isNotBlank() } ?: provider
            name.isNullOrBlank() || name == provider -> provider
            else -> "$provider · $name"
        }
    }

    /**
     * Synchronizes any persisted SAF tree URI permissions held by the app into [safMounts]
     * so tree grants received on startup or across sessions are automatically mounted.
     */
    private fun syncPersistedSafMounts() {
        synchronized(safMountsLock) {
            val redirects = settings.deduplicatePersistedSafMounts()
            migrateRedirectedSafPaths(redirects)
            val savedRoots = settings.driveAccountRoots
            val rawMounts = settings.safMounts
            val (sqlIdToEmail, emailToSqlId) = GoogleDriveManager.buildAccountRootMappings(app, rawMounts, savedRoots)
            var updated = GoogleDriveManager.sanitizeConflictingDriveMounts(rawMounts, sqlIdToEmail, emailToSqlId)
            var changed = updated != rawMounts
            safMounts = updated
            val persisted = runCatching {
                app.contentResolver.persistedUriPermissions.filter { perm ->
                    perm.isReadPermission && android.provider.DocumentsContract.isTreeUri(perm.uri)
                }
            }.getOrDefault(emptyList())
            for (perm in persisted) {
                val uri = SafMount.canonicalTreeUri(perm.uri)
                val uriStr = uri.toString()
                if (uriStr in inFlightSafMountUris) continue
                if (updated.any { SafMount.canonicalTreeUriString(it.uri) == uriStr }) continue
                val label = buildSafMountLabel(uri, explicitDriveEmail = null, expectedDriveRootId = null, existingMounts = updated)
                val mount = SafMount(java.util.UUID.randomUUID().toString().replace("-", "").take(8), label, uriStr)
                updated = updated + mount
                changed = true
            }
            if (changed) {
                val deduped = SafMount.deduplicate(updated)
                safMounts = deduped
                settings.safMounts = deduped
            }
        }
    }

    private fun refreshMounts() {
        syncPersistedSafMounts()
        val saved = servers.saved()
        val serverMounts = saved.filter { it.mounted }.map { sv ->
            Mount(sv.rootPath, sv.label, "${sv.protocol.label}${if (sv.user.isNotEmpty() && !sv.guest) " · ${sv.user}" else ""}", sv.key, saf = false)
        }
        val driveAccs = discoverDriveAccounts(safMounts)
        val phoneVisible = _state.value.sidebarVisibility.phone
        val phone = if (phoneVisible) detectPhone(serverMounts, safMounts) else null
        val btGranted = if (phoneVisible) PhoneDetector.hasBluetoothConnectPermission(app) else _state.value.bluetoothPermissionGranted
        val qaAvailable = if (phoneVisible) PhoneDetector.isQuickAccessProviderAvailable(app) else false
        val linuxPath = GooglebookEcosystem.discoverLinuxRoot(app, primary, safMounts = safMounts)?.path
        val linuxProvider = GooglebookEcosystem.findInstalledLinuxProviderAuthority(app)
        val currentMounts = computeMounts(saved, phone?.takeIf { it.isMounted }?.path, linuxPath)
        val workProfiles = GooglebookEcosystem.discoverWorkProfiles(app)
        val prevPhone = _state.value.pairedPhone
        val prevLinux = _state.value.linuxRootPath
        val updatedRoots = if (linuxPath != prevLinux) loadRoots() else null
        val persistedPins = settings.pins
        _state.update { it.copy(
            roots = updatedRoots ?: it.roots,
            pins = persistedPins ?: it.pins,
            savedServers = saved,
            mounts = currentMounts,
            network = networkEntries(saved, currentMounts),
            driveAccounts = driveAccs,
            oneDriveAccounts = oneDriveStore.accounts(),
            oneDriveDefaultClientId = oneDriveStore.defaultClientId,
            dropboxAccounts = dropboxStore.accounts(),
            dropboxDefaultAppKey = dropboxStore.defaultAppKey,
            pairedPhone = phone,
            phoneConnected = phone != null,
            bluetoothPermissionGranted = btGranted,
            quickAccessAvailable = qaAvailable,
            linuxRootPath = linuxPath,
            linuxProviderAuthority = linuxProvider,
            workProfiles = workProfiles,
        ) }
        if (phoneVisible) {
            registerPhoneTreeObservers()
            applyPhoneTransition(prevPhone, phone)
        }
        syncAppShortcuts()
        syncBooklightIndex()
    }

    /** The Network root listing: mounts first, then servers seen this session or found on the LAN. */
    private fun networkEntries(
        saved: List<SavedServer> = servers.saved(),
        activeMounts: List<Mount> = computeMounts(saved),
    ): List<FileEntry> {
        val mounts = activeMounts.map { FileEntry(it.path, it.label, true, isServer = true, subtitle = it.subtitle) }
        val map = LinkedHashMap<String, FileEntry>()
        saved.filter { it.protocol == Protocol.SMB }.forEach { sv ->
            val authority = sv.address.authority
            map[authority] = FileEntry("smb://$authority", authority, true, isServer = true)
        }
        recentHosts.forEach { h -> map.putIfAbsent(h, FileEntry("smb://$h", h, true, isServer = true)) }
        discovery.hosts.value.forEach { d ->
            val existing = map[d.address]
            if (existing == null || existing.name == existing.path.removePrefix("smb://")) {
                map[d.address] = FileEntry("smb://${d.address}", d.label, true, isServer = true, subtitle = d.address.takeIf { it != d.label })
            }
        }
        val mountPaths = mounts.mapTo(HashSet()) { it.path }
        val loc = app.activeLocale()
        return mounts + map.values.filter { it.path !in mountPaths }.sortedWith { a, b -> naturalCompare(a.name, b.name, loc) }
    }

    private fun updateTab(id: Long, f: (TabState) -> TabState) =
        _state.update { s ->
            s.copy(
                tabs = s.tabs.map { if (it.id == id) f(it) else it },
                secondary = s.secondary?.let { if (it.id == id) f(it) else it },
            )
        }

    private val tab: TabState get() = _state.value.active
    private val hidden: Boolean get() = _state.value.showHidden

    private fun emit(e: UiEvent) { _events.tryEmit(e) }
    private fun toast(msg: String, undo: Boolean = false, key: String? = null, durationMs: Long? = null) =
        emit(UiEvent.Toast(msg, undo, key, durationMs))
    internal fun str(@androidx.annotation.StringRes id: Int, vararg args: Any): String =
        if (args.isEmpty()) app.getString(id) else app.getString(id, *args)
    internal fun icuStr(@androidx.annotation.StringRes id: Int, vararg args: Any): String = app.icuString(id, *args)

    private var lastLocaleTag: String? = app.activeLocale().toLanguageTag()

    private fun buildLocalizedVirtualLabels(): Map<String, String> = buildMap {
        put(FsPath.RECENTS_ROOT, str(com.droid.wayfinder.R.string.nav_recents))
        put(FsPath.STARRED_ROOT, str(com.droid.wayfinder.R.string.nav_starred))
        put(FsPath.TRASH_ROOT, str(com.droid.wayfinder.R.string.nav_trash))
        put(FsPath.SMB_ROOT, str(com.droid.wayfinder.R.string.palette_network))
        put(FsPath.PHONE_ROOT, str(com.droid.wayfinder.R.string.settings_phone_title))
        put("__linux__", str(com.droid.wayfinder.R.string.palette_linux_files))
        ColorTag.entries.forEach { tag -> put(FsPath.tagPath(tag), str(tag.labelRes())) }
    }

    /** Refreshes cached localized labels, dynamic shortcuts, and autocomplete seeds after a live locale change. */
    fun onLocaleChanged(localeTag: String) {
        if (localeTag.isBlank()) return
        if (localeTag == lastLocaleTag && _state.value.localizedVirtualLabels.isNotEmpty()) return
        lastLocaleTag = localeTag
        viewModelScope.launch {
            val newRoots = withContext(Dispatchers.IO) { loadRoots() }
            val newWorkProfiles = withContext(Dispatchers.IO) { GooglebookEcosystem.discoverWorkProfiles(app) }
            val vLabels = buildLocalizedVirtualLabels()
            _state.update { s ->
                val newMounts = computeMounts(s.savedServers, s.pairedPhone?.takeIf { it.isMounted }?.path, s.linuxRootPath)
                val newNetwork = networkEntries(s.savedServers, newMounts)
                val updated = s.copy(
                    roots = newRoots,
                    mounts = newMounts,
                    network = newNetwork,
                    workProfiles = newWorkProfiles,
                    localizedVirtualLabels = vLabels,
                )
                updated.copy(directoryIndex = updated.directoryIndex.withEntries(seedKnownDirectories(updated)))
            }
            syncAppShortcuts()
        }
    }

    internal fun promoteToPrimaryWindow() {
        if (picker != null) return
        secondaryWindow = false
        handle[EXTRA_NEW_WINDOW] = false
        handle.remove<Any>(EXTRA_PATH)
        handle.remove<Any>(STATE_SECONDARY_TABS)
        if (_state.value.secondaryWindow) {
            _state.update { it.copy(secondaryWindow = false) }
        }
        persist()
    }

    internal fun demoteToSecondaryWindow() {
        if (picker != null) return
        secondaryWindow = true
        handle[EXTRA_NEW_WINDOW] = true
        persist()
        if (!_state.value.secondaryWindow) {
            _state.update { it.copy(secondaryWindow = true) }
        }
    }

    private fun cancelSearchIfForTabs(ids: Collection<Long>) {
        if (searchTabId in ids) {
            searchJob?.cancel()
            searchJob = null
            searchTabId = -1L
        }
    }

    private fun persist() {
        if (picker != null) return
        val s = _state.value
        val external = s.tabs.filter { it.external }.map { it.path }
        if (secondaryWindow) {
            handle[STATE_SECONDARY_TABS] = ArrayList(s.tabs.map { it.path })
            handle[STATE_EXTERNAL_TABS] = ArrayList(external)
            return
        }
        settings.tabs = s.tabs.map { it.path }
        settings.externalTabs = external
        settings.activeTab = s.tabs.indexOfFirst { it.id == s.activeId }.coerceAtLeast(0)
    }

    // ---------------------------------------------------------------- loading

    /** Loads the listing of tab [id]; [select] (a child path) is selected and focused once loaded. */
    private fun load(
        id: Long,
        keepSelection: Boolean = false,
        select: String? = null,
        recordRecent: Boolean = false,
        silent: Boolean = false,
    ) {
        val (path, external) = _state.value.tabById(id)?.let { it.path to it.external } ?: return
        loadJobs[id]?.cancel()
        pendingSilentReloadAfterExplicit.remove(id)
        clearQueuedSilentRecentsDirs(id)
        stale.remove(id)
        if (path == FsPath.RECENTS_ROOT) {
            if (silent) {
                silentRefreshRecents(id, emptySet())
            } else {
                loadRecents(id, keepSelection, select)
            }
            return
        }
        if (LocalNetworkAccess.requiresPermissionForServerPath(path) && !LocalNetworkAccess.hasPermission(app)) {
            _state.update { it.copy(localNetworkPermissionGranted = false) }
            activeExplicitLoadTokens.remove(id)
            if (!silent) {
                updateTab(id) { cur ->
                    if (cur.path == path) {
                        cur.copy(
                            loading = false,
                            entries = emptyList(),
                            error = TabError(
                                message = str(com.droid.wayfinder.R.string.local_network_tab_body),
                                requiresLocalNetwork = true,
                            ),
                        )
                    } else {
                        cur
                    }
                }
            }
            return
        }
        val explicitToken = if (!silent) {
            val tok = ++loadSeq
            activeExplicitLoadTokens[id] = tok
            updateTab(id) { it.copy(loading = true, error = null) }
            tok
        } else {
            activeExplicitLoadTokens.remove(id)
            null
        }
        var completedNormally = false
        loadJobs[id] = viewModelScope.launch {
            try {
                val list = withContext(Dispatchers.IO) {
                    if (FsPath.isLocal(path) && isUnsafeLocalLoadTarget(path, allKnownRootPaths(), external)) {
                        throw java.io.IOException(if (!external && needsRoot(path)) str(com.droid.wayfinder.R.string.root_error_own_files) else "Access denied")
                    }
                    if (external && needsRoot(path)) LocalFileSystem().list(path) else listAny(path)
                }
                if (FsPath.isLocalFile(path)) {
                    liveWatcher.ensureWatchingIfDesired(path)
                }
                if (recordRecent && _state.value.tabById(id)?.path == path) {
                    noteRecent(path)
                }
                val prevTab = _state.value.tabById(id)
                if (silent && prevTab != null && prevTab.path == path && prevTab.error == null && !prevTab.loading &&
                    LiveFolderWatchPlanner.entriesEquivalent(prevTab.entries, list)
                ) {
                    completedNormally = true
                    return@launch
                }
                if (!FsPath.isVirtual(path) && !FsPath.isZip(path) && !trash.isInTrash(path) &&
                    (!FsPath.isLocal(path) || !isLexicalPrivateLocalPath(path))
                ) {
                    val childDirs = if (path in _state.value.tree.expanded) {
                        val loc = app.activeLocale()
                        list.filter { it.isDir && !it.isLink }.sortedWith { a, b -> naturalCompare(a.name, b.name, loc) }
                    } else {
                        null
                    }
                    if (_state.value.booklightSearchEnabled) {
                        val knownRootsForBooklight = allKnownRootPaths()
                        val parentNorm = FsPath.normalize(path)
                        if (!com.droid.wayfinder.data.BooklightAppSearch.isClutterPath(parentNorm, knownRootsForBooklight, isDir = true) &&
                            !DirectoryIndex.hasHiddenSegment(parentNorm, knownRootsForBooklight)
                        ) {
                            list.take(256).forEach { entry ->
                                if (!entry.isLink && !entry.isServer && !entry.isShare && !entry.isHidden && !entry.name.startsWith(".")) {
                                    val normEntry = FsPath.normalize(entry.path)
                                    if (!com.droid.wayfinder.data.BooklightAppSearch.isClutterPath(normEntry, knownRootsForBooklight, isDir = entry.isDir)) {
                                        synchronized(visitedBooklightFiles) {
                                            if (visitedBooklightFiles.size >= 1_500) {
                                                val firstKey = visitedBooklightFiles.keys.firstOrNull()
                                                if (firstKey != null) visitedBooklightFiles.remove(firstKey)
                                            }
                                            visitedBooklightFiles[normEntry] = entry
                                        }
                                    }
                                }
                            }
                        }
                    }
                    _state.update { s ->
                        val knownRoots = allKnownRootPaths(s)
                        if (s.tabById(id)?.path != path || !isWithinKnownRoots(path, knownRoots)) {
                            s
                        } else {
                            val updatedTree = if (childDirs != null && path in s.tree.expanded) {
                                s.tree.copy(children = s.tree.children + (path to childDirs))
                            } else {
                                s.tree
                            }
                            s.copy(
                                tree = updatedTree,
                                directoryIndex = s.directoryIndex.withChildDirectories(path, list, knownRoots),
                            )
                        }
                    }
                }
                if (silent) {
                    updateTabPruningVisible(id) { t, now ->
                        val reconciledSearch = reconcileDirectSearchResults(t, path, list, now)
                        val withSearch = if (reconciledSearch != null) t.copy(searchResults = reconciledSearch) else t
                        applyLoadedEntries(withSearch, path, list, stillLoading = false, keepSelection = keepSelection, select = select, nowMs = now)
                    }
                } else {
                    updateTab(id) { t -> applyLoadedEntries(t, path, list, stillLoading = false, keepSelection = keepSelection, select = select) }
                }
                completedNormally = true
                if (_state.value.booklightSearchEnabled) syncBooklightIndex()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RemoteAuthException) {
                if (!silent) {
                    updateTab(id) { if (it.path == path) it.copy(loading = false, entries = emptyList(), error = TabError(e.message ?: str(com.droid.wayfinder.R.string.error_sign_in_required), e.host)) else it }
                    if (tab.id == id && _state.value.tabById(id)?.path == path) promptAuth(e.host)
                }
            } catch (e: Exception) {
                if (!silent) {
                    if (searchTabId == id && _state.value.tabById(id)?.searchFilter?.scope == SearchScope.Folder) {
                        searchJob?.cancel()
                    }
                    val blockedByLocalNet = isLocalNetworkBlockedException(path, e)
                    if (blockedByLocalNet) {
                        _state.update { it.copy(localNetworkPermissionGranted = false) }
                    }
                    updateTabPruningVisible(id) { cur, _ ->
                        if (cur.path == path) {
                            val nextSearch = pruneSearchResultsForMissingFolder(cur, path)
                            cur.copy(
                                loading = false,
                                entries = emptyList(),
                                searching = if (cur.searchFilter.scope == SearchScope.Folder) false else cur.searching,
                                searchResults = nextSearch,
                                error = if (blockedByLocalNet) {
                                    TabError(
                                        message = str(com.droid.wayfinder.R.string.local_network_tab_body),
                                        requiresLocalNetwork = true,
                                    )
                                } else {
                                    TabError(e.message ?: str(com.droid.wayfinder.R.string.error_cannot_open_folder))
                                },
                            )
                        } else {
                            cur
                        }
                    }
                } else if (FsPath.isLocalFile(path)) {
                    val stillExists = withContext(Dispatchers.IO) { File(path).exists() }
                    if (!stillExists) {
                        if (searchTabId == id && _state.value.tabById(id)?.searchFilter?.scope == SearchScope.Folder) {
                            searchJob?.cancel()
                        }
                        updateTabPruningVisible(id) { cur, _ ->
                            if (cur.path == path) {
                                val nextSearch = pruneSearchResultsForMissingFolder(cur, path)
                                cur.copy(
                                    loading = false,
                                    entries = emptyList(),
                                    searching = if (cur.searchFilter.scope == SearchScope.Folder) false else cur.searching,
                                    searchResults = nextSearch,
                                    error = TabError(e.message ?: "This folder no longer exists"),
                                )
                            } else {
                                cur
                            }
                        }
                    }
                }
            } finally {
                if (explicitToken != null && activeExplicitLoadTokens[id] == explicitToken) {
                    activeExplicitLoadTokens.remove(id)
                    if (pendingSilentReloadAfterExplicit.remove(id) && completedNormally) {
                        load(id, keepSelection = true, silent = true)
                    }
                }
            }
        }
    }

    private fun isLocalNetworkBlockedException(path: String, t: Throwable): Boolean {
        if (RemoteUri.protocolOf(path) == null) return false
        if (LocalNetworkAccess.hasPermission(app)) return false
        if (LocalNetworkAccess.requiresPermissionForServerPath(path)) return true
        return LocalNetworkAccess.isKernelLocalNetworkDenial(t)
    }

    private fun blockedRemoteOperationPath(t: Throwable, involvedPaths: Collection<String>): String? {
        if (LocalNetworkAccess.hasPermission(app)) return null
        val candidates = if (involvedPaths.isNotEmpty()) {
            involvedPaths
        } else {
            listOf(_state.value.active.path)
        }
        val remoteCandidates = candidates
            .map { FsPath.zipSplit(it)?.first ?: it }
            .filter { RemoteUri.protocolOf(it) != null }
        if (remoteCandidates.isEmpty()) return null
        remoteCandidates.firstOrNull { LocalNetworkAccess.requiresPermissionForServerPath(it) }
            ?.let { return it }
        if (LocalNetworkAccess.isKernelLocalNetworkDenial(t)) {
            return remoteCandidates.first()
        }
        return null
    }

    internal fun hasCachedRecents(now: Long = System.currentTimeMillis()): Boolean =
        freshCachedRecents(now) != null

    private fun freshCachedRecents(now: Long = System.currentTimeMillis()): List<FileEntry>? =
        recentsCache?.takeIf { now - it.first < RECENTS_CACHE_TTL_MS }?.second

    private fun invalidateRecentsCache() {
        recentsGeneration.incrementAndGet()
        recentsCache = null
    }

    @androidx.annotation.VisibleForTesting
    internal fun putRecentsCacheForTest(timestampMs: Long, entries: List<FileEntry>) {
        recentsCache = timestampMs to entries
    }

    @androidx.annotation.VisibleForTesting
    internal fun bumpRecentsGenerationForTest(): Long = recentsGeneration.incrementAndGet()

    private fun applyLoadedEntries(
        t: TabState,
        expectedPath: String,
        list: List<FileEntry>,
        stillLoading: Boolean,
        keepSelection: Boolean,
        select: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): TabState {
        if (t.path != expectedPath) return t
        val base = t.copy(
            entries = list,
            loading = stillLoading,
            error = null,
            recentsNowMs = if (expectedPath == FsPath.RECENTS_ROOT) nowMs else t.recentsNowMs,
        )
        val validPaths = if (expectedPath == FsPath.RECENTS_ROOT) {
            base.visible(hidden, nowMs).mapTo(HashSet()) { it.path }
        } else {
            val paths = list.mapTo(HashSet()) { it.path }
            t.searchResults?.let { sr ->
                HashSet<String>(paths.size + sr.size).apply {
                    addAll(paths)
                    sr.forEach { add(it.path) }
                }
            } ?: paths
        }
        val sel = select?.takeIf { it in validPaths }
        return base.copy(
            selection = if (sel != null) setOf(sel) else if (keepSelection) t.selection.filterTo(HashSet()) { it in validPaths } else emptySet(),
            focused = sel ?: t.focused?.takeIf { keepSelection && it in validPaths },
            anchor = sel ?: t.anchor?.takeIf { keepSelection && it in validPaths },
        )
    }

    private suspend fun queryMediaStoreCancellable(
        roots: List<String>,
        since: Long,
        skip: (File) -> Boolean,
    ): List<FileEntry> = kotlinx.coroutines.coroutineScope {
        val outerScope = this
        val signal = android.os.CancellationSignal()
        val cancelRelay = launch(Dispatchers.Unconfined, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                if (!outerScope.isActive) {
                    signal.cancel()
                }
            }
        }
        if (!outerScope.isActive) signal.cancel()
        try {
            RecentFiles.queryMediaStore(
                context = app,
                roots = roots,
                since = since,
                limit = 200,
                skip = skip,
                isActive = { outerScope.isActive },
                cancellationSignal = signal,
            )
        } finally {
            cancelRelay.cancel()
        }
    }

    /**
     * Loads `recents://` with a 3-tier fast path:
     *  1. Warm [recentsCache] (within [RECENTS_CACHE_TTL_MS]) renders cached entries immediately on the main thread.
     *  2. Cold/expired cache queries [android.provider.MediaStore] first (~10 ms) and prunes deleted items right away.
     *  3. Runs a pruned single-syscall NIO scan on IO to merge any unindexed POSIX / Linux VM files.
     */
    private fun loadRecents(id: Long, keepSelection: Boolean = false, select: String? = null) {
        val initialNow = System.currentTimeMillis()
        val cached = freshCachedRecents(initialNow)
        val gen = recentsGeneration.get()
        val explicitToken = ++loadSeq
        activeExplicitLoadTokens[id] = explicitToken
        clearQueuedSilentRecentsDirs(id)
        updateTab(id) { cur ->
            if (cached != null && cur.entries.isEmpty()) {
                applyLoadedEntries(cur, FsPath.RECENTS_ROOT, cached, stillLoading = true, keepSelection = keepSelection, select = select, nowMs = initialNow)
            } else if (keepSelection) {
                cur.copy(loading = true, error = null, recentsNowMs = initialNow)
            } else {
                cur.copy(loading = true, error = null, selection = emptySet(), focused = null, anchor = null, recentsNowMs = initialNow)
            }
        }
        var completedNormally = false
        loadJobs[id] = viewModelScope.launch {
            try {
                val now = System.currentTimeMillis()
                val since = now - RECENT_DAYS * 24L * 3600 * 1000
                val rootPaths = roots().map { it.path }.filter { FsPath.isLocalFile(it) }
                val trashDir = File(primary, ".Wayfinder-Trash").path
                val skipFn: (File) -> Boolean = { trash.isInTrash(it.path) || TrashManager.isWithinIgnoreCase(trashDir, it.path) }

                val prevEntries = _state.value.tabById(id)?.entries.orEmpty()
                val (mediaEntries, tier2Entries) = if (cached == null) {
                    withContext(Dispatchers.IO) {
                        val media = queryMediaStoreCancellable(rootPaths, since, skipFn)
                        val surviving = if (prevEntries.isEmpty()) {
                            emptyList()
                        } else {
                            prevEntries.filter { RecentFiles.isValidRegularFileNoFollow(it.path) && !skipFn(File(it.path)) }
                        }
                        media to RecentFiles.merge(surviving, media, limitPerCategory = 200)
                    }
                } else {
                    emptyList<FileEntry>() to emptyList()
                }
                if (cached == null && (tier2Entries.isNotEmpty() || prevEntries.isNotEmpty())) {
                    val midNow = System.currentTimeMillis()
                    updateTab(id) { cur ->
                        applyLoadedEntries(cur, FsPath.RECENTS_ROOT, tier2Entries, stillLoading = true, keepSelection = true, select = select, nowMs = midNow)
                    }
                }

                val merged = withContext(Dispatchers.IO) {
                    val ctx = kotlin.coroutines.coroutineContext
                    val privateDirs = RecentFiles.privateAppDirs(app)
                    val baseMedia = if (cached != null) {
                        queryMediaStoreCancellable(rootPaths, since, skipFn)
                    } else {
                        mediaEntries
                    }
                    val scanned = RecentFiles.scan(
                        roots = rootPaths,
                        since = since,
                        limit = 200,
                        perCategory = true,
                        privateDirs = privateDirs,
                        skip = skipFn,
                        isActive = { ctx.isActive },
                    )
                    RecentFiles.merge(baseMedia, scanned, limitPerCategory = 200)
                }
                val endNow = System.currentTimeMillis()
                if (recentsGeneration.get() == gen) {
                    recentsCache = endNow to merged
                }
                updateTab(id) { cur ->
                    applyLoadedEntries(
                        cur,
                        FsPath.RECENTS_ROOT,
                        merged,
                        stillLoading = false,
                        keepSelection = true,
                        select = select,
                        nowMs = endNow,
                    )
                }
                completedNormally = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                updateTab(id) { if (it.path == FsPath.RECENTS_ROOT) it.copy(loading = false, error = TabError(e.message ?: str(com.droid.wayfinder.R.string.error_cannot_open_recents))) else it }
            } finally {
                if (activeExplicitLoadTokens[id] == explicitToken) {
                    activeExplicitLoadTokens.remove(id)
                    val queuedSilent = pendingSilentReloadAfterExplicit.remove(id)
                    val dirs = pendingSilentRecentsDirsByTab.remove(id)?.toSet().orEmpty()
                    val overflowed = pendingSilentRecentsOverflowTabs.remove(id)
                    if (queuedSilent && completedNormally) {
                        silentRefreshRecents(id, dirs, includeFullScan = overflowed)
                    }
                }
            }
        }
    }

    /**
     * Lightweight, silent live refresh for a visible `recents://` tab: queries [android.provider.MediaStore]
     * (plus a single-directory non-recursive check of [changedLocalDirs] when known, or a full NIO scan when
     * [includeFullScan] is requested for `ON_STOP -> ON_START` catch-up / burst overflow) and prunes deleted
     * entries without flashing a loading spinner.
     */
    private fun silentRefreshRecents(
        id: Long,
        changedLocalDirs: Set<String>,
        includeFullScan: Boolean = false,
    ) {
        val prevTab = _state.value.tabById(id) ?: return
        if (prevTab.path != FsPath.RECENTS_ROOT) return
        loadJobs[id]?.cancel()
        activeExplicitLoadTokens.remove(id)
        pendingSilentReloadAfterExplicit.remove(id)
        clearQueuedSilentRecentsDirs(id)
        stale.remove(id)
        val gen = recentsGeneration.get()
        val prevEntries = prevTab.entries
        loadJobs[id] = viewModelScope.launch {
            try {
                val now = System.currentTimeMillis()
                val since = now - RECENT_DAYS * 24L * 3600 * 1000
                val rootPaths = roots().map { it.path }.filter { FsPath.isLocalFile(it) }
                val trashDir = File(primary, ".Wayfinder-Trash").path
                val skipFn: (File) -> Boolean = { trash.isInTrash(it.path) || TrashManager.isWithinIgnoreCase(trashDir, it.path) }

                val merged = withContext(Dispatchers.IO) {
                    val ctx = kotlin.coroutines.coroutineContext
                    val privateDirs = RecentFiles.privateAppDirs(app)
                    val media = queryMediaStoreCancellable(rootPaths, since, skipFn)
                    val directNew = when {
                        includeFullScan -> RecentFiles.scan(
                            roots = rootPaths,
                            since = since,
                            limit = 200,
                            perCategory = true,
                            privateDirs = privateDirs,
                            skip = skipFn,
                            isActive = { ctx.isActive },
                        )
                        changedLocalDirs.isNotEmpty() -> RecentFiles.scanSingleDirectories(
                            dirs = changedLocalDirs,
                            roots = rootPaths,
                            since = since,
                            privateDirs = privateDirs,
                            skip = skipFn,
                            isActive = { ctx.isActive },
                        )
                        else -> emptyList()
                    }
                    val surviving = if (prevEntries.isEmpty()) {
                        emptyList()
                    } else {
                        prevEntries.filter { RecentFiles.isValidRegularFileNoFollow(it.path) && !skipFn(File(it.path)) }
                    }
                    val withMedia = RecentFiles.merge(surviving, media, limitPerCategory = 200)
                    if (directNew.isEmpty()) withMedia else RecentFiles.merge(withMedia, directNew, limitPerCategory = 200)
                }
                val endNow = System.currentTimeMillis()
                if (recentsGeneration.get() == gen) {
                    recentsCache = endNow to merged
                }
                val curTab = _state.value.tabById(id)
                if (curTab != null && curTab.path == FsPath.RECENTS_ROOT && curTab.error == null && !curTab.loading &&
                    LiveFolderWatchPlanner.entriesEquivalent(curTab.entries, merged)
                ) {
                    return@launch
                }
                updateTabPruningVisible(id) { cur, _ ->
                    applyLoadedEntries(
                        cur,
                        FsPath.RECENTS_ROOT,
                        merged,
                        stillLoading = false,
                        keepSelection = true,
                        select = null,
                        nowMs = endNow,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep existing Recents entries on transient provider errors.
            }
        }
    }

    /** Lists real folders, archives and the virtual collections (Recents, Starred, Phone, color tags). */
    private suspend fun listAny(path: String, fresh: Boolean = false): List<FileEntry> = when {
        path == FsPath.RECENTS_ROOT -> recents(fresh)
        path == FsPath.STARRED_ROOT -> statAll(_state.value.marks.starred)
        FsPath.isPhone(path) -> phoneFs.list(path)
        FsPath.tagOf(path) != null -> statAll(_state.value.marks.pathsWith(FsPath.tagOf(path)!!))
        else -> repo.list(path)
    }

    private fun statAll(paths: Collection<String>): List<FileEntry> =
        paths.mapNotNull { p -> try { repo.fs(p).stat(p) } catch (_: Exception) { null } }

    private fun quickShareDir(): File =
        (runCatching { File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Quick Share") }.getOrNull()
            ?: File(Environment.getExternalStorageDirectory(), "Download/Quick Share")).apply { mkdirs() }

    /** Files from phone integration (Quick Share / Nearby Share transfers, connected phone MTP storage). */
    private suspend fun phoneFiles(): List<FileEntry> {
        val results = mutableListOf<FileEntry>()
        val seen = HashSet<String>()
        val downloadsDir = runCatching { Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) }.getOrNull()
        val candidates = listOfNotNull(
            downloadsDir?.let { File(it, "Quick Share") },
            downloadsDir?.let { File(it, "Nearby Share") },
        )
        for (dir in candidates) {
            if (dir.isDirectory) {
                dir.listFiles()?.filter { !it.name.startsWith(".") }?.forEach { f ->
                    if (seen.add(f.absolutePath)) {
                        results += FileEntry(
                            path = f.absolutePath,
                            name = f.name,
                            isDir = f.isDirectory,
                            size = f.length(),
                            modified = f.lastModified(),
                            subtitle = "Quick Share",
                        )
                    }
                }
            }
        }
        for (m in _state.value.mounts) {
            val lbl = m.label.lowercase()
            if (lbl.contains("phone") || lbl.contains("mtp") || lbl.contains("pixel") || lbl.contains("galaxy")) {
                try {
                    repo.list(m.path).forEach { e ->
                        if (seen.add(e.path)) results += e.copy(subtitle = m.label)
                    }
                } catch (_: Exception) {}
            }
        }
        // Also check any secondary volume mounted under /storage (e.g. Pixel 9 MTP / external storage)
        runCatching {
            File("/storage").listFiles()?.forEach { sub ->
                if (sub.isDirectory && sub.name != "emulated" && sub.name != "self") {
                    sub.listFiles()?.filter { !it.name.startsWith(".") }?.forEach { f ->
                        if (seen.add(f.absolutePath)) {
                            results += FileEntry(
                                path = f.absolutePath,
                                name = f.name,
                                isDir = f.isDirectory,
                                size = if (f.isDirectory) 0L else f.length(),
                                modified = f.lastModified(),
                                subtitle = "Pixel 9",
                            )
                        }
                    }
                }
            }
        }
        return results.sortedByDescending { it.modified }
    }

    fun openQuickShareFolder() {
        navigate(quickShareDir().absolutePath)
    }

    fun openPhoneHubSettings() {
        val context = app
        val intents = listOf(
            Intent("android.settings.CROSS_DEVICE_SETTINGS"),
            Intent("com.google.android.gms.nearby.sharing.ACTION_NEARBY_SHARING_SETTINGS"),
            Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS),
            Intent(android.provider.Settings.ACTION_SETTINGS),
        )
        for (intent in intents) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                return
            } catch (_: Exception) {}
        }
        toast(str(com.droid.wayfinder.R.string.toast_unable_open_settings))
    }

    /** Recently modified files across all storage roots (hybrid MediaStore + pruned scan, cached for a short while). */
    private suspend fun recents(fresh: Boolean): List<FileEntry> {
        val now = System.currentTimeMillis()
        if (!fresh) {
            freshCachedRecents(now)?.let { list ->
                return list.filter { RecentFiles.isValidRegularFileNoFollow(it.path) }
            }
        }
        val gen = recentsGeneration.get()
        val ctx = kotlin.coroutines.coroutineContext
        val trashDir = File(primary, ".Wayfinder-Trash").path
        val since = now - RECENT_DAYS * 24L * 3600 * 1000
        val rootPaths = roots().map { it.path }.filter { FsPath.isLocalFile(it) }
        val privateDirs = RecentFiles.privateAppDirs(app)
        val skipFn: (File) -> Boolean = { trash.isInTrash(it.path) || TrashManager.isWithinIgnoreCase(trashDir, it.path) }
        val media = queryMediaStoreCancellable(rootPaths, since, skipFn)
        val scanned = RecentFiles.scan(
            roots = rootPaths,
            since = since,
            limit = 200,
            perCategory = true,
            privateDirs = privateDirs,
            skip = skipFn,
            isActive = { ctx.isActive },
        )
        val list = RecentFiles.merge(media, scanned, limitPerCategory = 200)
        if (recentsGeneration.get() == gen) {
            recentsCache = System.currentTimeMillis() to list
        }
        return list
    }

    private fun promptAuth(host: String) {
        if (FsPath.isOneDrive(host)) {
            if (_state.value.dialog is Dialog.ConnectOneDrive) return
            val accId = host.removePrefix("onedrive://").substringBefore('/').takeIf { it.isNotBlank() }
            showConnectOneDriveDialog(accId)
            return
        }
        if (FsPath.isDropbox(host)) {
            if (_state.value.dialog is Dialog.ConnectDropbox) return
            val accId = host.removePrefix("dropbox://").substringBefore('/').takeIf { it.isNotBlank() }
            showConnectDropboxDialog(accId)
            return
        }
        if (_state.value.dialog is Dialog.SmbAuth) return
        val saved = servers.get(host)
        _state.update {
            it.copy(dialog = Dialog.SmbAuth(host, saved?.user.orEmpty(), saved?.domain.orEmpty(), servers.isLegacyAllowed(host)))
        }
    }

    fun currentSafMounts(): List<SafMount> = safMounts

    /**
     * Called when an outbound system drag initiated from this window is accepted by an external
     * drop target (such as the desktop Home Screen, the system Files app, or another Wayfinder
     * window). Because external targets move files asynchronously, this probes briefly on IO and
     * refreshes affected tabs as soon as moved items leave their source directory.
     */
    fun onExternalDragAccepted(draggedPaths: List<String>) {
        if (draggedPaths.isEmpty()) return
        com.droid.wayfinder.data.OutboundDragResolver.invalidateCache()
        val localPaths = draggedPaths.filter { FsPath.isLocalFile(it) }
        val docOrSafPaths = draggedPaths.filter { FsPath.isDoc(it) || FsPath.isSaf(it) }
        if (localPaths.isEmpty() && docOrSafPaths.isEmpty()) return

        externalDragRefreshJob?.cancel()
        externalDragRefreshJob = viewModelScope.launch {
            val homeScreenDir = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(Environment.getExternalStorageDirectory(), "Home screen")
                    FsPath.normalize(runCatching { dir.canonicalPath }.getOrDefault(dir.path))
                }.getOrNull()
            }
            val affectedParents = HashSet<String>().apply {
                for (p in draggedPaths) {
                    FsPath.parent(p)?.let { add(FsPath.normalize(it)) }
                }
                if (homeScreenDir != null) add(homeScreenDir)
            }

            val remaining = localPaths.toMutableList()
            var refreshedHomeScreen = false
            val probeDelaysMs = externalDragProbeDelaysMs
            for ((idx, delayMs) in probeDelaysMs.withIndex()) {
                delay(delayMs)
                val missing = if (remaining.isEmpty()) {
                    emptyList()
                } else {
                    withContext(Dispatchers.IO) { remaining.filter { !File(it).exists() } }
                }
                val showingHomeScreen = homeScreenDir != null && _state.value.tabs.any {
                    FsPath.normalize(it.path).equals(homeScreenDir, ignoreCase = true)
                }
                val shouldRefreshDocOrSaf = docOrSafPaths.isNotEmpty() && idx == 0
                if (missing.isNotEmpty() || shouldRefreshDocOrSaf || (showingHomeScreen && !refreshedHomeScreen)) {
                    if (missing.isNotEmpty()) {
                        remaining.removeAll(missing.toSet())
                        invalidateRecentsCache()
                        refreshDirectoryIndex(force = false)
                    }
                    if (showingHomeScreen) refreshedHomeScreen = true
                    reloadTabsAffectedByExternalChange(affectedParents)
                    if (remaining.isEmpty()) break
                }
            }
        }
    }

    private fun reloadTabsAffectedByExternalChange(affectedParents: Set<String>) {
        val s = _state.value
        fun isAffected(tabPath: String): Boolean {
            val norm = FsPath.normalize(tabPath)
            if (norm == FsPath.RECENTS_ROOT) return true
            return affectedParents.any { parent ->
                norm.equals(parent, ignoreCase = true) ||
                    FsPath.isWithin(parent, norm) ||
                    FsPath.isWithin(norm, parent)
            }
        }
        val visibleIds = buildSet {
            add(s.activeId)
            if (s.dualPane) s.secondary?.let { add(it.id) }
        }
        for (t in s.tabs) {
            if (!isAffected(t.path)) continue
            if (t.id in visibleIds) {
                load(t.id, keepSelection = true)
            } else {
                loadJobs.remove(t.id)?.cancel()
                stale += t.id
            }
        }
        s.tree.expanded.filter { isAffected(it) }.forEach { ensureChildren(it, force = true) }
    }

    fun refresh() {
        val t = tab
        if (t.path == FsPath.SMB_ROOT) {
            if (LocalNetworkAccess.hasPermission(app)) {
                if (!discovery.isStarted) discovery.start()
                discovery.scan(force = true)
            } else {
                _state.update { it.copy(localNetworkPermissionGranted = false) }
                pendingLocalNetworkAction = PendingLocalNetworkAction.ReloadTab(t.id, rescanNetwork = true)
                showDialog(Dialog.LocalNetworkPermission(forDiscovery = true))
                return
            }
        }
        if (t.path == FsPath.RECENTS_ROOT) invalidateRecentsCache()
        if (_state.value.sidebarVisibility.phone) refreshPhoneStatus()
        refreshDirectoryIndex()
        load(t.id, keepSelection = true)
        _state.update { s -> s.copy(tree = s.tree.copy(children = s.tree.children.filterKeys { k -> k in s.tree.expanded })) }
        _state.value.tree.expanded.forEach { ensureChildren(it, force = true) }
    }

    fun refreshAll() {
        val localNetNow = LocalNetworkAccess.hasPermission(app)
        if (localNetNow != _state.value.localNetworkPermissionGranted || (localNetNow && _state.value.localNetworkPermissionPermanentlyDenied)) {
            _state.update {
                it.copy(
                    localNetworkPermissionGranted = localNetNow,
                    localNetworkPermissionPermanentlyDenied = if (localNetNow) false else it.localNetworkPermissionPermanentlyDenied,
                )
            }
        }
        if (localNetNow && _state.value.sidebarVisibility.networkAndCloud && !discovery.isStarted) {
            discovery.start()
        } else if (!localNetNow && discovery.isStarted) {
            discovery.stop()
        }
        invalidateRecentsCache()
        refreshMounts()
        if (_state.value.sidebarVisibility.phone) {
            PhoneDetector.warmConnectedClassicProfiles(app) {
                if (_state.value.sidebarVisibility.phone) refreshPhoneStatus()
            }
            refreshPhoneStatus()
        }
        refreshDirectoryIndex(force = false)
        val s = _state.value
        s.tabs.filter { it.id != s.activeId && (!s.dualPane || it.id != s.secondary?.id) }.forEach {
            loadJobs.remove(it.id)?.cancel()
            activeExplicitLoadTokens.remove(it.id)
            pendingSilentReloadAfterExplicit.remove(it.id)
            clearQueuedSilentRecentsDirs(it.id)
            stale += it.id
        }
        load(s.activeId, keepSelection = true)
        if (s.dualPane) s.secondary?.let { load(it.id, keepSelection = true) }
        s.tree.expanded.forEach { ensureChildren(it, force = true) }
    }

    // ---------------------------------------------------------------- tabs

    fun newTab(path: String? = null, activate: Boolean = true) {
        val t = newTabState(path ?: roots().first().path)
        if (activate) cancelAddressAutocomplete()
        _state.update { s ->
            val idx = (s.tabs.indexOfFirst { it.id == s.activeId } + 1).coerceIn(0, s.tabs.size)
            s.copy(
                tabs = s.tabs.toMutableList().also { it.add(if (activate) idx else s.tabs.size, t) },
                activeId = if (activate) t.id else s.activeId,
                addressEditing = if (activate) false else s.addressEditing,
                addressTabCompletable = if (activate) false else s.addressTabCompletable,
            )
        }
        load(t.id); persist()
        if (activate) revealInTree(t.path)
    }

    fun newTabAfter(anchorTabId: Long, path: String? = null, activate: Boolean = true) {
        val t = newTabState(path ?: roots().first().path)
        if (activate) cancelAddressAutocomplete()
        _state.update { s ->
            val anchorIdx = s.tabs.indexOfFirst { it.id == anchorTabId }
            val insertAt = if (anchorIdx >= 0) anchorIdx + 1 else (s.tabs.indexOfFirst { it.id == s.activeId } + 1).coerceIn(0, s.tabs.size)
            s.copy(
                tabs = s.tabs.toMutableList().also { it.add(insertAt.coerceIn(0, s.tabs.size), t) },
                activeId = if (activate) t.id else s.activeId,
                rightActive = if (activate) false else s.rightActive,
                addressEditing = if (activate) false else s.addressEditing,
                addressTabCompletable = if (activate) false else s.addressTabCompletable,
            )
        }
        load(t.id); persist()
        if (activate) revealInTree(t.path)
    }

    private fun roots() = _state.value.roots

    fun duplicateTab(id: Long) {
        val s = _state.value
        val srcIdx = s.tabs.indexOfFirst { it.id == id }
        if (srcIdx < 0) return
        val src = s.tabs[srcIdx]
        val dup = newTabState(src.path, src.external).copy(
            back = src.back,
            forward = src.forward,
            viewMode = src.viewMode,
            sortKey = src.sortKey,
            sortAsc = src.sortAsc,
            recentsFilter = src.recentsFilter,
            recentsNowMs = src.recentsNowMs,
        )
        cancelAddressAutocomplete()
        _state.update { st ->
            val curIdx = st.tabs.indexOfFirst { it.id == id }
            val insertAt = if (curIdx >= 0) curIdx + 1 else st.tabs.size
            st.copy(
                tabs = st.tabs.toMutableList().also { it.add(insertAt.coerceIn(0, st.tabs.size), dup) },
                activeId = dup.id,
                rightActive = false,
                addressEditing = false,
                addressTabCompletable = false,
            )
        }
        load(dup.id); persist()
        revealInTree(dup.path)
    }

    fun closeTab(id: Long) {
        val s = _state.value
        if (s.dualPane && s.secondary?.id == id) {
            val sec = s.secondary
            clearTabLoadTracking(sec.id)
            cancelSearchIfForTabs(listOf(sec.id))
            _state.update {
                it.copy(
                    dualPane = false,
                    secondary = null,
                    rightActive = false,
                    closedTabs = (it.closedTabs + sec.path).takeLast(20),
                )
            }
            revealInTree(_state.value.active.path)
            return
        }
        if (s.tabs.size <= 1) {
            val sec = s.secondary?.takeIf { s.dualPane }
            if (sec != null) {
                val closing = s.tabs.firstOrNull()
                closing?.let {
                    clearTabLoadTracking(it.id)
                    cancelSearchIfForTabs(listOf(it.id))
                }
                _state.update {
                    it.copy(
                        tabs = listOf(sec),
                        activeId = sec.id,
                        dualPane = false,
                        secondary = null,
                        rightActive = false,
                        closedTabs = if (closing != null) (it.closedTabs + closing.path).takeLast(20) else it.closedTabs,
                        detachedTabId = null,
                    )
                }
                activateStale(sec.id); persist(); revealInTree(sec.path)
                return
            }
            if (!secondaryWindow && picker == null && registeredWindowId != 0) {
                com.droid.wayfinder.data.TabTransferRegistry.notifyPrimaryWindowClosing(registeredWindowId)
            }
            emit(UiEvent.Finish)
            return
        }
        val idx = s.tabs.indexOfFirst { it.id == id }
        if (idx < 0) return
        val closing = s.tabs[idx]
        clearTabLoadTracking(id)
        cancelSearchIfForTabs(listOf(id))
        val wasActive = s.activeId == id && !s.rightActive
        if (wasActive) cancelAddressAutocomplete()
        val remaining = s.tabs.filter { it.id != id }
        _state.update {
            it.copy(
                tabs = remaining,
                activeId = if (it.activeId == id) remaining[idx.coerceAtMost(remaining.lastIndex)].id else it.activeId,
                closedTabs = (it.closedTabs + closing.path).takeLast(20),
                detachedTabId = if (it.detachedTabId == id) null else it.detachedTabId,
                addressEditing = if (wasActive) false else it.addressEditing,
                addressTabCompletable = if (wasActive) false else it.addressTabCompletable,
            )
        }
        activateStale(_state.value.activeId); persist()
    }

    fun closeOtherTabs(id: Long) {
        val s = _state.value
        val keep = s.tabs.firstOrNull { it.id == id } ?: return
        val others = s.tabs.filter { it.id != id }
        if (others.isEmpty()) return
        val closedIds = others.map { it.id }
        closedIds.forEach { clearTabLoadTracking(it) }
        cancelSearchIfForTabs(closedIds)
        val switched = s.activeId != id
        if (switched) cancelAddressAutocomplete()
        _state.update {
            it.copy(
                tabs = listOf(keep),
                activeId = id,
                rightActive = false,
                closedTabs = (it.closedTabs + others.map { t -> t.path }).takeLast(20),
                detachedTabId = if (it.detachedTabId != id) null else it.detachedTabId,
                addressEditing = if (switched) false else it.addressEditing,
                addressTabCompletable = if (switched) false else it.addressTabCompletable,
            )
        }
        activateStale(id); persist(); revealInTree(keep.path)
    }

    fun closeTabsToRight(id: Long) {
        val s = _state.value
        val idx = s.tabs.indexOfFirst { it.id == id }
        if (idx < 0 || idx >= s.tabs.lastIndex) return
        val closing = s.tabs.subList(idx + 1, s.tabs.size)
        val closedIds = closing.map { it.id }
        closedIds.forEach { clearTabLoadTracking(it) }
        cancelSearchIfForTabs(closedIds)
        val remaining = s.tabs.subList(0, idx + 1)
        val nextActive = if (remaining.any { it.id == s.activeId }) s.activeId else id
        if (nextActive != s.activeId) cancelAddressAutocomplete()
        _state.update {
            it.copy(
                tabs = remaining,
                activeId = nextActive,
                rightActive = if (nextActive != s.activeId) false else it.rightActive,
                closedTabs = (it.closedTabs + closing.map { t -> t.path }).takeLast(20),
                detachedTabId = it.detachedTabId?.takeIf { d -> remaining.any { r -> r.id == d } },
                addressEditing = if (nextActive != s.activeId) false else it.addressEditing,
                addressTabCompletable = if (nextActive != s.activeId) false else it.addressTabCompletable,
            )
        }
        activateStale(nextActive); persist(); revealInTree(_state.value.active.path)
    }

    fun reopenClosedTab() {
        val p = _state.value.closedTabs.lastOrNull() ?: return
        _state.update { it.copy(closedTabs = it.closedTabs.dropLast(1)) }
        newTab(p)
    }

    fun selectTab(id: Long) {
        val s = _state.value
        if (s.tabs.none { it.id == id }) return
        val changed = s.activeId != id || s.rightActive
        if (changed) cancelAddressAutocomplete()
        _state.update {
            it.copy(
                activeId = id,
                rightActive = false,
                addressEditing = if (changed) false else it.addressEditing,
                addressTabCompletable = if (changed) false else it.addressTabCompletable,
            )
        }
        activateStale(id); persist(); revealInTree(tab.path)
    }

    private fun activateStale(id: Long) { if (id in stale) load(id, keepSelection = true) }

    fun cycleTab(delta: Int) {
        val s = _state.value
        if (s.tabs.isEmpty()) return
        val i = s.tabs.indexOfFirst { it.id == s.activeId }.coerceAtLeast(0)
        selectTab(s.tabs[(i + delta).mod(s.tabs.size)].id)
    }

    fun selectTabIndex(i: Int) {
        val s = _state.value
        selectTab(if (i == 8) s.tabs.last().id else s.tabs.getOrNull(i)?.id ?: return)
    }

    fun moveTabBy(id: Long, delta: Int) {
        val i = _state.value.tabs.indexOfFirst { it.id == id }
        if (i >= 0) moveTab(i, i + delta)
    }

    fun moveTabToEdge(id: Long, toEnd: Boolean) {
        val s = _state.value
        val i = s.tabs.indexOfFirst { it.id == id }
        if (i >= 0) moveTab(i, if (toEnd) s.tabs.lastIndex else 0)
    }

    fun moveTab(from: Int, to: Int) {
        _state.update { s ->
            if (from !in s.tabs.indices || to !in s.tabs.indices || from == to) s
            else s.copy(tabs = s.tabs.toMutableList().also { it.add(to, it.removeAt(from)) })
        }
        persist()
    }

    /** Re-attaches [id] at [slotInRemaining] (`0..remainingCount`) inside this window's tab strip. */
    fun moveTabToInsertionSlot(id: Long, slotInRemaining: Int) {
        _state.update { s ->
            val curIdx = s.tabs.indexOfFirst { it.id == id }
            if (curIdx < 0) return@update s.copy(detachedTabId = null)
            val list = s.tabs.toMutableList()
            val item = list.removeAt(curIdx)
            list.add(slotInRemaining.coerceIn(0, list.size), item)
            s.copy(tabs = list, activeId = id, rightActive = false, detachedTabId = null)
        }
        activateStale(id); persist(); revealInTree(tab.path)
    }

    fun setDetachedTab(id: Long?) {
        _state.update { s ->
            if (id != null && s.tabs.none { it.id == id }) s else s.copy(detachedTabId = id)
        }
        if (id == null) activateStale(_state.value.activeId)
    }

    fun snapshotTabForTransfer(
        id: Long,
        willDrainWindow: Boolean = _state.value.tabs.size <= 1 && !(_state.value.dualPane && _state.value.secondary != null),
    ): com.droid.wayfinder.data.TransferredTab? {
        val s = _state.value
        val t = s.tabById(id) ?: return null
        val effectiveDrain = willDrainWindow && !(s.dualPane && s.secondary != null) && s.secondary?.id != id
        return com.droid.wayfinder.data.TransferredTab(
            path = t.path,
            external = t.external,
            back = t.back,
            forward = t.forward,
            entries = t.entries,
            selection = t.selection,
            anchor = t.anchor,
            focused = t.focused,
            viewMode = t.viewMode,
            sortKey = t.sortKey,
            sortAsc = t.sortAsc,
            query = t.query,
            searchResults = t.searchResults,
            wasSearching = t.searching,
            searchFilter = t.searchFilter,
            recentsFilter = t.recentsFilter,
            recentsNowMs = t.recentsNowMs,
            promoteTargetToPrimary = effectiveDrain && !secondaryWindow && picker == null,
        )
    }

    /** Commits removal of a tab that was merged into another window or torn into a newly spawned window. */
    fun commitDetachedTab(id: Long) {
        val s = _state.value
        if (s.dualPane && s.secondary?.id == id) {
            clearTabLoadTracking(id)
            cancelSearchIfForTabs(listOf(id))
            _state.update {
                it.copy(
                    dualPane = false,
                    secondary = null,
                    rightActive = false,
                    detachedTabId = if (it.detachedTabId == id) null else it.detachedTabId,
                )
            }
            revealInTree(_state.value.active.path)
            return
        }
        val idx = s.tabs.indexOfFirst { it.id == id }
        if (idx < 0) {
            if (s.detachedTabId == id) _state.update { it.copy(detachedTabId = null) }
            return
        }
        clearTabLoadTracking(id)
        cancelSearchIfForTabs(listOf(id))
        val remaining = s.tabs.filter { it.id != id }
        if (remaining.isEmpty()) {
            val sec = s.secondary?.takeIf { s.dualPane }
            if (sec != null) {
                _state.update {
                    it.copy(
                        tabs = listOf(sec),
                        activeId = sec.id,
                        dualPane = false,
                        secondary = null,
                        rightActive = false,
                        detachedTabId = null,
                    )
                }
                activateStale(sec.id); persist(); revealInTree(sec.path)
            } else if (_state.value.ops.isNotEmpty()) {
                val fallback = newTabState(roots().firstOrNull()?.path ?: primary)
                _state.update { it.copy(tabs = listOf(fallback), activeId = fallback.id, rightActive = false, detachedTabId = null) }
                load(fallback.id); persist(); revealInTree(fallback.path)
            } else {
                // Do not overwrite saved primary-window tabs with an empty list; the target window inherits persistence.
                if (!secondaryWindow && picker == null && registeredWindowId != 0) {
                    com.droid.wayfinder.data.TabTransferRegistry.notifyPrimaryWindowClosing(registeredWindowId)
                }
                _state.update { it.copy(detachedTabId = null) }
                emit(UiEvent.Finish)
            }
            return
        }
        val nextActive = if (s.activeId == id) remaining[idx.coerceAtMost(remaining.lastIndex)].id else s.activeId
        _state.update {
            it.copy(
                tabs = remaining,
                activeId = nextActive,
                rightActive = if (s.activeId == id) false else it.rightActive,
                detachedTabId = if (it.detachedTabId == id) null else it.detachedTabId,
            )
        }
        activateStale(nextActive); persist(); revealInTree(_state.value.active.path)
    }

    /** Adopts a [com.droid.wayfinder.data.TransferredTab] merged from another Wayfinder window. */
    fun adoptTransferredTab(
        transferred: com.droid.wayfinder.data.TransferredTab,
        insertIndex: Int? = null,
    ): Boolean {
        if (picker != null) return false
        if (transferred.promoteTargetToPrimary) {
            if (registeredWindowId != 0) {
                com.droid.wayfinder.data.TabTransferRegistry.promoteWindowToPrimary(registeredWindowId)
            }
            promoteToPrimaryWindow()
        }
        val adopted = tabStateFromTransfer(transferred)
        revealHiddenFor(adopted.path, adopted.selection.firstOrNull())
        cancelAddressAutocomplete()
        _state.update { s ->
            val list = s.tabs.toMutableList()
            val targetIdx = (insertIndex ?: list.size).coerceIn(0, list.size)
            list.add(targetIdx, adopted)
            s.copy(
                tabs = list,
                activeId = adopted.id,
                rightActive = false,
                secondaryWindow = secondaryWindow,
                addressEditing = false,
                addressTabCompletable = false,
            )
        }
        load(adopted.id, keepSelection = true)
        if (transferred.wasSearching && adopted.query.isNotBlank()) {
            setQuery(adopted.query)
        }
        persist()
        revealInTree(adopted.path)
        return true
    }

    /**
     * Detaches tab [id] into its own window (optionally on [targetDisplayId] or at `[dropX, dropY]`).
     * Single-tab windows without a dual-pane secondary only allow moving to a different connected display.
     */
    fun moveTabToNewWindow(
        id: Long = _state.value.active.id,
        targetDisplayId: Int? = null,
        dropX: Int? = null,
        dropY: Int? = null,
    ): Boolean {
        if (picker != null) return false
        val s = _state.value
        val isSecondaryPane = s.dualPane && s.secondary?.id == id
        val inStrip = s.tabs.any { it.id == id }
        if (!inStrip && !isSecondaryPane) return false

        val hasDualPanePartner = s.dualPane && s.secondary != null
        val willDrainWindow = !isSecondaryPane && s.tabs.size <= 1 && !hasDualPanePartner
        if (willDrainWindow && s.ops.isNotEmpty()) {
            toast(str(com.droid.wayfinder.R.string.toast_wait_file_ops_before_moving_tab))
            return false
        }
        if (willDrainWindow && targetDisplayId == null) return false
        val snap = snapshotTabForTransfer(id, willDrainWindow = willDrainWindow) ?: return false
        if (inStrip) setDetachedTab(id)
        val session = com.droid.wayfinder.data.TabTransferRegistry.createDirectNewWindowSession(
            snapshot = snap,
            sourceWindowId = registeredWindowId,
            sourceOwnerId = vmOwnerId,
            sourceTabId = id,
            onCommitSource = { commitDetachedTab(id) },
            onRestoreSource = { if (inStrip) setDetachedTab(null) },
        )
        emit(
            UiEvent.LaunchTransferredTabWindow(
                sessionId = session.sessionId,
                launchSecret = session.launchSecret,
                promoteToPrimary = snap.promoteTargetToPrimary,
                targetDisplayId = targetDisplayId,
                dropX = dropX,
                dropY = dropY,
                onLaunchFailed = {
                    com.droid.wayfinder.data.TabTransferRegistry.cancelSession(session.sessionId)
                },
            ),
        )
        return true
    }

    fun moveTabToDisplay(id: Long, targetDisplayId: Int): Boolean =
        moveTabToNewWindow(id = id, targetDisplayId = targetDisplayId)

    /** Merges tab [id] into an already-running Wayfinder window [targetWindowId]. */
    fun moveTabToWindow(id: Long, targetWindowId: Int): Boolean {
        if (picker != null) return false
        val s = _state.value
        if (s.tabById(id) == null) return false
        val hasDualPanePartner = s.dualPane && s.secondary != null
        val willDrain = s.secondary?.id != id && s.tabs.size <= 1 && !hasDualPanePartner
        if (willDrain && s.ops.isNotEmpty()) {
            toast(str(com.droid.wayfinder.R.string.toast_wait_file_ops_before_moving_tab))
            return false
        }
        val snap = snapshotTabForTransfer(id, willDrainWindow = willDrain) ?: return false
        if (!com.droid.wayfinder.data.TabTransferRegistry.mergeIntoRegisteredWindow(targetWindowId, snap, insertIndex = null, bringToFront = true)) {
            return false
        }
        commitDetachedTab(id)
        return true
    }

    /** Emits a window launch for an active drag session that was dropped into tear-off space. */
    internal fun launchDetachedSessionWindow(
        sessionId: String,
        launchSecret: String,
        promoteToPrimary: Boolean,
        targetDisplayId: Int? = null,
        dropX: Int? = null,
        dropY: Int? = null,
        onLaunchFailed: (() -> Unit)? = null,
    ) {
        emit(
            UiEvent.LaunchTransferredTabWindow(
                sessionId = sessionId,
                launchSecret = launchSecret,
                promoteToPrimary = promoteToPrimary,
                targetDisplayId = targetDisplayId,
                dropX = dropX,
                dropY = dropY,
                onLaunchFailed = onLaunchFailed,
            ),
        )
    }

    // ---------------------------------------------------------------- dual pane

    fun toggleDualPane() {
        val s = _state.value
        if (s.dualPane) {
            if (s.rightActive) cancelAddressAutocomplete()
            _state.update {
                it.copy(
                    dualPane = false,
                    rightActive = false,
                    addressEditing = if (s.rightActive) false else it.addressEditing,
                    addressTabCompletable = if (s.rightActive) false else it.addressTabCompletable,
                )
            }
            revealInTree(tab.path)
            return
        }
        val sec = s.secondary ?: newTabState(s.mainTab.path, s.mainTab.external).also { _state.update { st -> st.copy(secondary = it) } }
        _state.update { it.copy(dualPane = true) }
        load(sec.id, keepSelection = true)
    }

    /** Focuses the left (false) or right (true) pane. */
    fun activatePane(right: Boolean) {
        val s = _state.value
        if (!s.dualPane || s.rightActive == right) return
        cancelAddressAutocomplete()
        _state.update { it.copy(rightActive = right, quickLook = null, addressEditing = false, addressTabCompletable = false) }
        revealInTree(tab.path)
    }

    fun switchPane() = activatePane(!_state.value.rightActive)

    /** F5 / F6 in dual-pane mode: copy or move the selection to the other pane's folder. */
    fun transferToOtherPane(move: Boolean) {
        val other = _state.value.otherPane ?: return
        val dest = other.path
        val sources = selectionPaths().filter { !FsPath.isVirtual(it) }
        if (sources.isEmpty()) { toast(str(if (move) com.droid.wayfinder.R.string.toast_select_items_move else com.droid.wayfinder.R.string.toast_select_items_copy)); return }
        if (FsPath.isReadOnly(dest) || trash.isInTrash(dest) || dest == tab.path) { toast(str(if (move) com.droid.wayfinder.R.string.toast_cannot_move_there else com.droid.wayfinder.R.string.toast_cannot_copy_there)); return }
        if (isLexicalUnsafeLocalMutationTarget(dest)) { toast(str(com.droid.wayfinder.R.string.toast_cannot_copy_here)); return }
        if (move && sources.any { trash.isInTrash(it) }) { toast(str(com.droid.wayfinder.R.string.toast_cannot_move_out_of_trash)); return }
        transferWithPrompt(sources, dest, move && sources.none { FsPath.isZip(it) })
    }

    // ---------------------------------------------------------------- navigation

    /** [external]: another app asked for the location, so root mode never serves this tab from now on. */
    fun navigate(path: String, id: Long = tab.id, select: String? = null, external: Boolean = false) {
        var p = storageName(localizeDocPath(FsPath.normalize(path)))
        if (refuseRootArchive(FsPath.zipSplit(p)?.first)) return
        val rootOpens = !external && needsRoot(p)
        // The user goes on from a tab another app opened to a folder that needs root: that gets a tab of its own.
        if (rootOpens && _state.value.tabById(id)?.external == true) { newTab(p); return }
        if (!rootOpens && FsPath.isLocal(p) && !isStagedViewArchiveZip(p) && isLexicalPrivateLocalPath(FsPath.zipSplit(p)?.first ?: p)) {
            toast(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
            cancelAddressAutocomplete()
            _state.update { it.copy(addressEditing = false, addressTabCompletable = false) }
            return
        }
        var sel = select
        var requestedFile: String? = null
        // Asked to open a file (e.g. an .apk): open the folder that contains it, with the file selected.
        fileTarget(p)?.let { (folder, file) -> p = folder; sel = file; requestedFile = file }
            ?: archiveTarget(p)?.let { p = it }
        if (!rootOpens && FsPath.isLocal(p) && !isStagedViewArchiveZip(p) && isLexicalPrivateLocalPath(FsPath.zipSplit(p)?.first ?: p)) {
            toast(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
            cancelAddressAutocomplete()
            _state.update { it.copy(addressEditing = false, addressTabCompletable = false) }
            return
        }
        if (p != FsPath.TRASH_ROOT && trash.isInTrash(p)) {
            val outer = FsPath.zipSplit(p)?.takeIf { it.second.isEmpty() }?.first ?: p
            if (!trash.isTopLevelItem(outer) && !trash.isNestedItem(outer)) {
                p = FsPath.TRASH_ROOT
            }
        }
        revealHiddenFor(p, requestedFile)
        if ((p == FsPath.SMB_ROOT || FsPath.isSmb(p)) && LocalNetworkAccess.hasPermission(app) && !discovery.isStarted) {
            discovery.start()
        }
        updateTab(id) { it.navigatedTo(p).copy(external = it.external || external) }
        load(id, select = sel, recordRecent = true); persist()
        if (id == tab.id) revealInTree(p)
        cancelAddressAutocomplete()
        _state.update { it.copy(addressEditing = false, addressTabCompletable = false, compactSidebarOpen = false) }
    }

    /**
     * doc:// paths from providers that mirror shared storage with relative-path IDs (e.g. Antigravity) map to the
     * local path. Locations Wayfinder can already browse (phone, Linux files, Drive and SAF mounts) are left alone.
     */
    private fun localizeDocPath(p: String): String {
        if (!FsPath.isDoc(p) || com.droid.wayfinder.data.SystemDocumentsBridge.isPhonePath(p)) return p
        val s = _state.value
        val browsable = listOfNotNull(s.pairedPhone?.path, s.linuxRootPath) +
            s.driveAccounts.filter { it.isMounted }.mapNotNull { it.mountPath } + s.mounts.map { it.path }
        if (browsable.any { FsPath.isWithin(it, p) }) return p
        return com.droid.wayfinder.data.SystemDocumentsBridge.localPathForRelativeDocId(p.removePrefix("doc://").substringAfter('/', ""), primary) ?: p
    }

    /** Opens a location requested by another app (folder, archive, or a file such as an .apk) in the active tab. */
    fun openExternalPath(path: String) {
        if (path.isBlank() || path.contains('\u0000')) return
        // In root mode the current tab may have root folders in its history, so the request gets its own tab.
        if (rootMode) openShortcutPath(path) else navigate(path, external = true)
    }

    /** Opens a taskbar / launcher app shortcut folder in a new active tab in this window. */
    fun openShortcutPath(path: String) {
        openLaunchedTargetInNewTab(path, revealInFolder = false)
    }

    /** Opens or reveals an authenticated Booklight AppSearch item in a new active tab. */
    fun openBooklightTarget(path: String, revealInFolder: Boolean = true) {
        if (picker != null || path.isBlank() || path.contains('\u0000')) return
        openLaunchedTargetInNewTab(path, revealInFolder = revealInFolder)
        if (!revealInFolder) {
            triggerBooklightDirectOpen(path, awaitSubscriber = true)
        }
    }

    private fun openLaunchedTargetInNewTab(path: String, revealInFolder: Boolean) {
        if (picker != null || path.isBlank() || path.contains('\u0000')) return
        val target = localizeDocPath(FsPath.normalize(path))
        val (tabDir, selectFile) = resolveLaunchTabTarget(
            target = target,
            revealInFolder = revealInFolder,
            knownRoots = allKnownRootPaths(),
        )
        revealHiddenFor(tabDir, selectFile)
        val t = newTabState(tabDir, external = true)
        _state.update { s ->
            val idx = s.tabs.indexOfFirst { it.id == s.activeId } + 1
            s.copy(
                tabs = s.tabs.toMutableList().also { it.add(idx.coerceIn(0, it.size), t) },
                activeId = t.id,
                rightActive = false,
                compactSidebarOpen = false,
                paletteOpen = false,
                quickLook = null,
            )
        }
        load(t.id, select = selectFile)
        persist()
        revealInTree(t.path)
    }

    /** Opens a home-screen widget collection (`starred://` or `tag://<Tag>`), reusing an existing tab if open. */
    fun openWidgetCollection(collectionPath: String) {
        if (picker != null || !FsPath.isCollection(collectionPath)) return
        val existing = _state.value.tabs.firstOrNull { it.path == collectionPath }
        if (existing != null) {
            _state.update { s ->
                s.copy(
                    activeId = existing.id,
                    rightActive = false,
                    compactSidebarOpen = false,
                    paletteOpen = false,
                    quickLook = null,
                )
            }
            load(existing.id, keepSelection = true)
            persist()
            revealInTree(existing.path)
        } else {
            openShortcutPath(collectionPath)
        }
    }

    /** Opens an authenticated item tapped inside a home-screen collection widget. */
    fun openWidgetTarget(path: String, openFile: Boolean) {
        if (picker != null || path.isBlank() || path.contains('\u0000')) return
        val norm = FsPath.normalize(path)
        if (openFile && !FsPath.isVirtual(norm)) {
            openFile(norm, displayName = FsPath.name(norm))
        } else {
            openShortcutPath(norm)
        }
    }

    private fun remoteFileTarget(target: String): Pair<String, String>? {
        if (!FsPath.isRemote(target) || com.droid.wayfinder.data.RemoteUri.relOf(target).isEmpty()) return null
        val cached = synchronized(visitedBooklightFiles) { visitedBooklightFiles[target] }
        val isRegularFile = when {
            cached != null -> !cached.isDir && !cached.isLink && !cached.isServer && !cached.isShare
            !FsPath.isGdrive(target) ->
                com.droid.wayfinder.data.AppShortcuts.looksLikeRegularFileName(FsPath.name(target))
            else -> false
        }
        if (!isRegularFile) return null
        val parent = if (FsPath.isGdrive(target)) {
            val email = target.removePrefix("${RemoteUri.GDRIVE_SCHEME}://").substringBefore('/')
            gdrive.parentOf(target) ?: if (email.isNotBlank()) "${RemoteUri.GDRIVE_SCHEME}://$email/root" else null
        } else {
            FsPath.parent(target)?.takeIf { it != FsPath.SMB_ROOT }
        } ?: return null
        return parent to target
    }

    /**
     * Maps a normalized launch target [target] to `(tabDirectory, selectedItemPath?)`, distinguishing
     * "Open" ([revealInFolder] = `false`) from "Show in folder" ([revealInFolder] = `true`) for folders and archives.
     */
    private fun resolveLaunchTabTarget(
        target: String,
        revealInFolder: Boolean,
        knownRoots: Collection<String>,
    ): Pair<String, String?> {
        fileTarget(target)?.let { (dir, sel) -> return dir to sel }
        remoteFileTarget(target)?.let { (dir, sel) -> return dir to sel }

        val archiveRoot = archiveTarget(target)
        if (archiveRoot != null) {
            if (revealInFolder) {
                val parent = FsPath.parent(target)
                if (parent != null) return parent to target
            }
            return archiveRoot to null
        }

        if (revealInFolder) {
            val rootSet = knownRoots.mapTo(HashSet()) { FsPath.normalize(it) }
            val isGdriveRoot = FsPath.isGdrive(target) &&
                target.removePrefix("${RemoteUri.GDRIVE_SCHEME}://").substringAfter('/', "root") == "root"
            if (target !in rootSet && !isGdriveRoot) {
                val parent = if (FsPath.isGdrive(target)) {
                    gdrive.parentOf(target)
                } else {
                    FsPath.parent(target)?.takeIf {
                        it != FsPath.SMB_ROOT && it != "/" && isWithinKnownRoots(it, rootSet)
                    }
                }
                if (parent != null) return parent to target
            }
        }
        return target to null
    }

    /**
     * Dispatches direct file opening (`revealInFolder = false`) for regular local and remote/cloud/SAF files
     * while leaving folders, browsable local archives, and APKs opened/revealed inline in Wayfinder.
     * When [awaitSubscriber] is `true`, waits until at least one collector subscribes to [events] so cold-start
     * `UiEvent.OpenFile` emissions during `BrowserViewModel.init` are never dropped by [MutableSharedFlow].
     */
    private fun triggerBooklightDirectOpen(rawPath: String, awaitSubscriber: Boolean) {
        if (picker != null || rawPath.isBlank() || rawPath.contains('\u0000')) return
        val norm = localizeDocPath(FsPath.normalize(rawPath))
        if (com.droid.wayfinder.MainActivity.isApkName(FsPath.name(norm))) return
        viewModelScope.launch {
            if (awaitSubscriber) {
                _events.subscriptionCount.first { it > 0 }
            }
            pendingDirectOpens.incrementAndGet()
            var handedOffToOpenFile = false
            try {
                val directOpenTarget: Pair<String, String>? = withContext(Dispatchers.IO) {
                    when {
                        FsPath.isLocalFile(norm) -> {
                            if (archiveTarget(norm) != null) return@withContext null
                            val f = File(norm)
                            if (runCatching { f.isFile }.getOrDefault(false) && !FileInfo.isSymlink(norm)) {
                                f.path to FsPath.name(f.path)
                            } else {
                                null
                            }
                        }
                        FsPath.isRemote(norm) && com.droid.wayfinder.data.RemoteUri.relOf(norm).isNotEmpty() -> {
                            val cached = synchronized(visitedBooklightFiles) { visitedBooklightFiles[norm] }
                            val entry = cached ?: runCatching { repo.fs(norm).stat(norm) }.getOrNull()
                            val isRegularFile = when {
                                entry != null -> !entry.isDir && !entry.isLink && !entry.isServer && !entry.isShare
                                !FsPath.isGdrive(norm) ->
                                    com.droid.wayfinder.data.AppShortcuts.looksLikeRegularFileName(FsPath.name(norm))
                                else -> false
                            }
                            val displayName = entry?.name?.takeIf { it.isNotBlank() } ?: FsPath.name(norm)
                            if (!isRegularFile || com.droid.wayfinder.MainActivity.isApkName(displayName)) {
                                null
                            } else {
                                norm to displayName
                            }
                        }
                        else -> null
                    }
                }
                if (directOpenTarget != null) {
                    handedOffToOpenFile = true
                    openFile(
                        path = directOpenTarget.first,
                        displayName = directOpenTarget.second,
                        onDispatched = { pendingDirectOpens.decrementAndGet() },
                    )
                }
            } finally {
                if (!handedOffToOpenFile) {
                    pendingDirectOpens.decrementAndGet()
                }
            }
        }
    }

    /** Opens a global search tab triggered from Booklight's `"Search Wayfinder for …"` scope. */
    fun openExternalSearch(rawQuery: String) {
        if (picker != null) return
        val clean = com.droid.wayfinder.data.BooklightAppSearch.sanitizeQuery(rawQuery) ?: return
        val searchTab = newTabState(primary).copy(
            searchFilter = SearchFilter(scope = SearchScope.Everywhere),
        )
        _state.update { s ->
            val idx = s.tabs.indexOfFirst { it.id == s.activeId } + 1
            s.copy(
                tabs = s.tabs.toMutableList().also { it.add(idx.coerceIn(0, it.size), searchTab) },
                activeId = searchTab.id,
                rightActive = false,
                compactSidebarOpen = false,
                paletteOpen = false,
                quickLook = null,
                focusSearch = s.focusSearch + 1,
            )
        }
        load(searchTab.id)
        setQuery(clean)
    }

    /**
     * If [p] points at a file rather than a folder (e.g. `/…/app-debug.apk`), returns the enclosing folder
     * and the file. Browsable archives, folders and virtual locations return null.
     */
    private fun fileTarget(p: String): Pair<String, String>? {
        if (FsPath.isVirtual(p) || FsPath.isZip(p) || FsPath.isDoc(p) || FsPath.isPhone(p)) return null
        val name = FsPath.name(p)
        val apk = com.droid.wayfinder.MainActivity.isApkName(name)
        val isFile = if (FsPath.isLocalFile(p)) {
            val f = File(p)
            if (f.isDirectory) false
            else if (f.isFile) apk || !com.droid.wayfinder.MainActivity.isSupportedArchiveName(name)
            else apk
        } else {
            apk
        }
        if (!isFile) return null
        if (trash.isTopLevelItem(p)) return FsPath.TRASH_ROOT to p
        val parent = FsPath.parent(p) ?: return null
        return parent to p
    }

    /** A local archive file path opens as its browsable root. */
    private fun archiveTarget(p: String): String? =
        p.takeIf {
            FsPath.isLocalFile(it) && com.droid.wayfinder.MainActivity.isSupportedArchiveName(FsPath.name(it)) &&
                runCatching {
                    java.nio.file.Files.isRegularFile(
                        java.nio.file.Paths.get(it),
                        java.nio.file.LinkOption.NOFOLLOW_LINKS,
                    )
                }.getOrDefault(false)
        }?.let { FsPath.zipRoot(it) }

    /** True when [p] goes through a hidden (dot) folder or names a hidden file. */
    internal fun hasHiddenSegment(p: String): Boolean {
        if (FsPath.isVirtual(p) || FsPath.isDoc(p) || trash.isInTrash(p)) return false
        return p.split('/', '!').any { it.length > 1 && it.startsWith('.') && it != ".." }
    }

    /**
     * Opening a path that goes through hidden folders (or selects a hidden file) turns hidden files on for
     * this session so the requested location is actually visible. The saved preference is left alone.
     */
    private fun revealHiddenFor(path: String, select: String?) {
        if (hidden) return
        if (hasHiddenSegment(path) || (select != null && hasHiddenSegment(select))) {
            _state.update { it.copy(showHidden = true) }
            toast(str(com.droid.wayfinder.R.string.toast_showing_hidden))
        }
    }

    private fun noteRecent(p: String) {
        if (FsPath.isVirtual(p) || trash.isInTrash(p) || isStagedViewArchiveZip(p)) return
        val norm = FsPath.normalize(p)
        val localCheck = FsPath.zipSplit(norm)?.first ?: norm
        if (FsPath.isLocal(localCheck) && isLexicalPrivateLocalPath(localCheck)) return
        _state.update { s ->
            val rootsNow = allKnownRootPaths(s)
            val nextIndex = if (
                DirectoryIndex.isIndexablePath(norm) &&
                DirectoryIndex.isAllowedForPicker(norm, s.picker?.mode) &&
                isWithinKnownRoots(norm, rootsNow)
            ) {
                val entry = IndexedDirectory(
                    path = norm,
                    name = FsPath.name(norm),
                    isHidden = hasHiddenSegment(norm),
                    depth = DirectoryIndex.depthRelativeToRoots(norm, rootsNow),
                    source = DirectorySource.RECENT,
                )
                s.directoryIndex.withEntries(listOf(entry))
            } else {
                s.directoryIndex
            }
            s.copy(
                recentFolders = (listOf(p) + s.recentFolders.filter { it != p }).take(20),
                directoryIndex = nextIndex,
            )
        }
    }

    fun back() = step { it.goBack() }
    fun forward() = step { it.goForward() }
    fun up() {
        val cur = tab.path
        val outerRoot = FsPath.zipSplit(cur)?.takeIf { it.second.isEmpty() }?.first ?: cur
        if (cur != FsPath.TRASH_ROOT && trash.isInTrash(cur)) {
            if (trash.isTopLevelItem(outerRoot) || !trash.isNestedItem(outerRoot)) {
                navigate(FsPath.TRASH_ROOT, select = outerRoot.takeIf { trash.isTopLevelItem(it) })
                return
            }
        }
        FsPath.parent(cur)?.let { parent ->
            val selectTarget = if (outerRoot != cur && FsPath.parent(outerRoot) == parent) outerRoot else cur
            navigate(parent, select = selectTarget)
        }
    }

    private fun step(f: (TabState) -> TabState) {
        val id = tab.id
        val from = tab.path
        updateTab(id, f)
        // Going back to an ancestor re-selects the folder we came from.
        load(id, select = from.takeIf { FsPath.parent(it) == tab.path }); persist(); revealInTree(tab.path)
    }

    fun open(entry: FileEntry, newTab: Boolean = false) {
        // Picker mode: double-clicking a file selects it and returns it to the calling app.
        if (picker != null && picker.mode == com.droid.wayfinder.data.PickerMode.OpenFile && !entry.isDir) { pick(listOf(entry)); return }
        when {
            entry.isDir && newTab -> newTab(entry.path, activate = false)
            entry.isDir -> navigate(entry.path)
            isBrowsableArchive(entry) && refuseRootArchive(entry.path) -> {}
            isBrowsableArchive(entry) && newTab -> newTab(FsPath.zipRoot(entry.path), activate = false)
            isBrowsableArchive(entry) -> navigate(FsPath.zipRoot(entry.path))
            // APKs found via Recents / Starred / tags / search open their containing folder, with the APK selected.
            com.droid.wayfinder.MainActivity.isApkName(entry.name) &&
                (FsPath.isVirtual(tab.path) || tab.searchResults != null || FsPath.parent(entry.path) != tab.path) ->
                showInEnclosingFolder(entry.path)
            else -> openFile(entry.path, displayName = entry.name)
        }
    }

    /** Local archives (.zip, .tar.gz, .tgz, .tar) open as read-only folders (archives inside archives aren't supported). */
    fun isBrowsableArchive(e: FileEntry): Boolean {
        if (e.isDir || !FsPath.isLocalFile(e.path)) return false
        val n = e.name.lowercase()
        return n.endsWith(".zip") || n.endsWith(".tar.gz") || n.endsWith(".tgz") || n.endsWith(".tar")
    }

    /** Archives are read with plain file access, which root folders don't allow. Says so and returns true for those. */
    private fun refuseRootArchive(path: String?): Boolean {
        if (path == null || !needsRoot(path)) return false
        toast(str(com.droid.wayfinder.R.string.toast_root_archive))
        return true
    }

    fun isBrowsableZip(e: FileEntry) = isBrowsableArchive(e)

    /** "Browse archive": open the selected archive as a folder. */
    fun browseArchive(path: String) = navigate(FsPath.zipRoot(path))

    /** "Show in enclosing folder" for search results and collection items. */
    fun showInEnclosingFolder(path: String) {
        val outer = FsPath.zipSplit(path)?.takeIf { it.second.isEmpty() }?.first ?: path
        if (outer != FsPath.TRASH_ROOT && trash.isInTrash(outer)) {
            if (trash.isTopLevelItem(outer) || !trash.isNestedItem(outer)) {
                navigate(FsPath.TRASH_ROOT, select = outer.takeIf { trash.isTopLevelItem(it) })
                return
            }
        }
        val parent = FsPath.parent(path) ?: return
        revealHiddenFor(parent, path)
        navigate(parent, select = path)
    }

    /** "Open with…": always offers the app chooser. */
    fun openWith() {
        val e = tab.selectedEntries(hidden).singleOrNull()?.takeIf { !it.isDir && !it.isServer && !it.isShare } ?: return
        openFile(e.path, chooser = true, displayName = e.name)
    }

    fun openSelection(newTab: Boolean = false) {
        val sel = tab.selectedEntries(hidden)
        if (sel.size == 1) open(sel.first(), newTab)
        else if (sel.isNotEmpty()) sel.filter { it.isDir }.forEach { open(it, newTab = true) }
        else {
            val fallback = tab.focused?.let { f -> tab.visible(hidden).firstOrNull { it.path == f } }
                ?: tab.visible(hidden).firstOrNull()
            if (fallback != null) open(fallback, newTab)
        }
    }

    private fun openFile(
        path: String,
        chooser: Boolean = false,
        displayName: String = FsPath.name(path),
        onDispatched: (() -> Unit)? = null,
    ) {
        setCompactSidebarOpen(false)
        val isApk = com.droid.wayfinder.MainActivity.isApkName(displayName) ||
            com.droid.wayfinder.MainActivity.isApkName(FsPath.name(path))
        val isSingleApk = com.droid.wayfinder.MainActivity.isSingleApkName(displayName) ||
            com.droid.wayfinder.MainActivity.isSingleApkName(FsPath.name(path))
        if (isSingleApk && !chooser && trash.isInTrash(path)) {
            toast(app.getString(com.droid.wayfinder.R.string.apk_install_restore_from_trash))
            onDispatched?.invoke()
            return
        }
        if (FsPath.isLocalFile(path)) {
            if (trash.isInTrash(path)) {
                toast(str(com.droid.wayfinder.R.string.toast_file_cannot_be_opened))
                onDispatched?.invoke()
                return
            }
            // Other apps can't read root-only files, so they open a cached copy. The root process refuses links and Wayfinder's own files.
            if (needsRoot(path)) { stageAndOpenFile(path, chooser, displayName); onDispatched?.invoke(); return }
            if (isUnsafeToExpose(path)) {
                toast(str(com.droid.wayfinder.R.string.toast_file_cannot_be_opened))
                onDispatched?.invoke()
                return
            }
            // APKs always use a read-only WayfinderFileProvider URI rather than MediaStore or
            // persisted ExternalStorageProvider SAF trees so Android's PackageInstaller receives
            // an owned content:// grant with application/vnd.android.package-archive.
            if (isApk || !com.droid.wayfinder.data.LocalUriResolver.anyMayResolveExternalLocalUri(app, listOf(path))) {
                if (isDirectlyServableByFileProvider(path)) {
                    emit(UiEvent.OpenFile(path, chooser))
                } else {
                    stageAndOpenFile(path, chooser, displayName)
                }
                onDispatched?.invoke()
                return
            }
            viewModelScope.launch {
                try {
                    val directUri = withContext(Dispatchers.IO) {
                        com.droid.wayfinder.data.LocalUriResolver.resolvePreferredLocalUri(
                            ctx = app,
                            path = path,
                            primaryStorageRoot = primary,
                            allowScan = true,
                        )
                    }
                    when {
                        directUri != null -> emit(UiEvent.OpenFile(path, chooser, uri = directUri))
                        isDirectlyServableByFileProvider(path) -> emit(UiEvent.OpenFile(path, chooser))
                        else -> stageAndOpenFile(path, chooser, displayName)
                    }
                } finally {
                    onDispatched?.invoke()
                }
            }
            return
        }
        if (FsPath.isSaf(path) || FsPath.isDoc(path)) {
            // Stage remote/cloud SAF & DocumentsProvider APKs to local read-only cache so
            // PackageInstaller does not rely on cross-app forwarding of external provider URIs.
            if (isApk) {
                stageAndOpenFile(path, chooser, displayName)
                onDispatched?.invoke()
                return
            }
            viewModelScope.launch {
                try {
                    val directUri = withContext(Dispatchers.IO) { resolveDirectOpenDocumentUri(path) }
                    if (directUri != null) {
                        emit(UiEvent.OpenFile(path, chooser, uri = directUri))
                    } else {
                        stageAndOpenFile(path, chooser, displayName)
                    }
                } finally {
                    onDispatched?.invoke()
                }
            }
            return
        }
        stageAndOpenFile(path, chooser, displayName)
        onDispatched?.invoke()
    }

    private fun resolveDirectOpenDocumentUri(path: String): Uri? {
        val docUri = when {
            FsPath.isSaf(path) -> saf.documentUriOf(path)
            FsPath.isDoc(path) -> com.droid.wayfinder.data.SystemDocumentsBridge.toDocumentsContractUri(path, tree = false)
            else -> null
        } ?: return null
        return docUri.takeIf { hasSelfReadUriGrant(app, it) }
    }

    private fun stageAndOpenFile(path: String, chooser: Boolean, displayName: String = FsPath.name(path)) {
        // Network files, archive entries, and removable/Linux local volumes outside FileProvider roots
        // are staged into cacheDir first so external apps receive a valid FileProvider URI.
        val zip = FsPath.isZip(path)
        var stagedDir: File? = null
        var isEncryptedZipEntry = false
        launchOp(
            title = str(if (zip) com.droid.wayfinder.R.string.op_extracting else if (FsPath.isLocalFile(path)) com.droid.wayfinder.R.string.op_preparing else com.droid.wayfinder.R.string.op_downloading),
            work = { report ->
                if (zip) {
                    val archiveOuter = FsPath.zipSplit(path)?.first?.let { FsPath.normalize(it) }
                    if (archiveOuter == null ||
                        (FileRepository.localTestOverride == null && !FileInfo.isRegularFileNoFollow(archiveOuter)) ||
                        isUnsafeLocalLoadTarget(path, allKnownRootPaths())
                    ) {
                        throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_file_cannot_be_opened))
                    }
                    isEncryptedZipEntry = repo.zip.hasEncryptedEntry(path)
                    if (repo.zip.needsPassword(path)) {
                        val split = FsPath.zipSplit(path)
                        throw ZipPasswordRequiredException(
                            archivePath = split?.first ?: path,
                            wrongPassword = false,
                            targetInnerPath = repo.zip.firstLockedInnerPath(path) ?: split?.second?.ifEmpty { null },
                        )
                    }
                } else if (FsPath.isLocalFile(path) && (trash.isInTrash(path) || if (needsRoot(path)) isOwnStorage(path) else isUnsafeToExpose(path))) {
                    throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_file_cannot_be_opened))
                }
                val subdir = when {
                    zip && isEncryptedZipEntry -> "zip-open/enc/$vmSessionId"
                    zip -> "zip-open"
                    needsRoot(path) -> "root-open"
                    else -> "remote-open"
                }
                val dir = File(app.cacheDir, "$subdir/${cacheKeyFor(path)}").apply { mkdirs() }
                stagedDir = dir
                ops.transfer(listOf(path), dir.path, move = false, conflict = Conflict.Replace, onProgress = report)
            },
            onPasswordRequired = { e ->
                promptZipPassword(
                    archivePath = e.archivePath,
                    targetInnerPath = e.targetInnerPath,
                    error = zipPasswordErrorMessage(e),
                ) { stageAndOpenFile(path, chooser, displayName) }
            },
            involvedPaths = listOf(path),
        ) { res ->
            val dir = stagedDir
            val fallbackName = FileInfo.sanitizeFileName(displayName.ifBlank { FsPath.name(path) }, "file")
            val staged = res.firstOrNull()?.target
                ?: dir?.let { File(it, fallbackName).path }
                ?: return@launchOp
            // Opaque provider IDs (e.g. doc://…/msf:1234) stage without the real extension; restore it so
            // MIME inference (e.g. application/vnd.android.package-archive for .apk) works downstream.
            val wantedExt = fallbackName.substringAfterLast('.', "").lowercase()
            val target = if (wantedExt.isNotEmpty() && !staged.lowercase().endsWith(".$wantedExt")) {
                val renamed = File(File(staged).parentFile, fallbackName)
                if (File(staged).renameTo(renamed)) renamed.path else staged
            } else staged
            if (isEncryptedZipEntry && dir != null) {
                trackEncryptedStagedFile(dir, target)
            }
            emit(UiEvent.OpenFile(target, chooser))
        }
    }

    private fun cacheKeyFor(path: String): String = thumbCacheKey(path)

    // ---------------------------------------------------------------- thumbnails for network / cloud files

    /** Bounds parallel downloads so scrolling a big SMB/NAS grid doesn't open dozens of streams at once. */
    private val thumbSlots = kotlinx.coroutines.sync.Semaphore(3)
    private val thumbLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()
    private val missingApkIcons = android.util.LruCache<String, Boolean>(256)

    /** True if [e] can get an image/video thumbnail (local files, and network/cloud files such as SMB, NAS, WebDAV, FTP, SAF). */
    fun canThumbnail(e: FileEntry): Boolean {
        if (e.isDir || e.isLink || e.isServer || e.isShare) return false
        if (e.kind != FileKind.Image && e.kind != FileKind.Video) return false
        if (FsPath.isLocalFile(e.path)) {
            return e.mode == 0 || FileInfo.typeChar(e.mode) == '-'
        }
        if (!FsPath.isRemote(e.path) || FsPath.isZip(e.path) || FsPath.isPhone(e.path)) return false
        return e.kind == FileKind.Video || e.size <= REMOTE_THUMB_MAX_IMAGE_BYTES
    }

    /** True if [e] is an `.apk` file eligible for embedded app-icon thumbnail extraction in Grid view. */
    fun canApkThumbnail(e: FileEntry): Boolean {
        if (e.isDir || e.isLink || e.isServer || e.isShare) return false
        if (!com.droid.wayfinder.data.ApkInspector.isInspectableApk(e)) return false
        if (FsPath.isLocalFile(e.path)) {
            return e.mode == 0 || FileInfo.typeChar(e.mode) == '-'
        }
        if (FsPath.isSaf(e.path) || FsPath.isDoc(e.path)) {
            return e.size <= com.droid.wayfinder.data.ApkIconExtractor.GRID_STAGE_MAX_BYTES
        }
        return false
    }

    /**
     * Extracts and caches a PNG thumbnail of [e]'s embedded APK app icon in `cacheDir/thumbs`,
     * or returns `null` when the APK has no embedded app icon (or is unsafe/inaccessible).
     */
    suspend fun apkThumbnailSource(e: FileEntry): File? {
        if (!canApkThumbnail(e)) return null
        return withContext(Dispatchers.IO) {
            val isLocal = FsPath.isLocalFile(e.path)
            if (isLocal) {
                if (!isSafeLocalRegularFile(e)) return@withContext null
            } else if (!isLocalDocumentEntry(e)) {
                return@withContext null
            }

            val rawKey = "apk-icon|v1|${e.path}|${e.size}|${e.modified}"
            val dir = File(app.cacheDir, THUMBS_DIR)
            val target = File(dir, "${cacheKeyFor(rawKey)}.png")
            if (target.isFile && target.length() > 0L) return@withContext target
            val knownMissing = synchronized(missingApkIcons) { missingApkIcons.get(rawKey) == true }
            if (knownMissing) return@withContext null

            val lock = thumbLocks.getOrPut(target.name) { kotlinx.coroutines.sync.Mutex() }
            lock.withLock {
                if (target.isFile && target.length() > 0L) return@withLock target
                val cachedMissing = synchronized(missingApkIcons) { missingApkIcons.get(rawKey) == true }
                if (cachedMissing) return@withLock null
                thumbSlots.withPermit {
                    try {
                        val bmp = if (isLocal) {
                            com.droid.wayfinder.data.ApkIconExtractor.extractIconBitmap(app, File(e.path))
                        } else {
                            com.droid.wayfinder.data.ApkIconExtractor.extractStagedStreamIconBitmap(
                                context = app,
                                openInput = { repo.fs(e.path).openInput(e.path) },
                                maxBytes = com.droid.wayfinder.data.ApkIconExtractor.GRID_STAGE_MAX_BYTES,
                            )
                        }
                        currentCoroutineContext().ensureActive()
                        if (bmp == null) {
                            synchronized(missingApkIcons) { missingApkIcons.put(rawKey, true) }
                            return@withPermit null
                        }
                        dir.mkdirs()
                        val tmp = File(dir, "${target.name}.part")
                        try {
                            val compressed = tmp.outputStream().use { out ->
                                bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
                            }
                            if (compressed && tmp.length() > 0L && tmp.renameTo(target)) {
                                target
                            } else {
                                null
                            }
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                            tmp.delete()
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
        }
    }

    /**
     * Local file to decode a thumbnail/preview from. Local files are used after verifying regular-file
     * and non-private path safety; network and cloud files (SMB/NAS, WebDAV, FTP, SAF/Drive) are fetched
     * once into `cacheDir/thumbs` keyed by path, size and modification time. Large videos only fetch
     * their first [REMOTE_THUMB_VIDEO_PREFIX_BYTES], which is enough for a frame from most streamable files.
     * Returns null when no thumbnail can be produced.
     */
    suspend fun thumbnailSource(e: FileEntry): File? {
        if (!canThumbnail(e)) return null
        return withContext(Dispatchers.IO) {
            if (FsPath.isLocalFile(e.path)) {
                return@withContext File(e.path).takeIf { isSafeLocalRegularFile(e) }
            }
            val ext = e.extension.lowercase().filter { it.isLetterOrDigit() }.take(8).ifEmpty { "bin" }
            val dir = File(app.cacheDir, THUMBS_DIR)
            val target = File(dir, "${cacheKeyFor("${e.path}|${e.size}|${e.modified}")}.$ext")
            val pathAlias = File(dir, "${cacheKeyFor(e.path)}.$ext")
            fun ensureWidgetAlias(src: File): File {
                if (src.length() > 0 && (!pathAlias.isFile || pathAlias.lastModified() < src.lastModified() || pathAlias.length() == 0L)) {
                    runCatching { src.copyTo(pathAlias, overwrite = true) }
                }
                return src
            }
            if (target.length() > 0) return@withContext ensureWidgetAlias(target)
            val lock = thumbLocks.getOrPut(target.name) { kotlinx.coroutines.sync.Mutex() }
            lock.withLock {
                if (target.length() > 0) return@withLock ensureWidgetAlias(target)
                thumbSlots.withPermit {
                    runCatching {
                        dir.mkdirs()
                        val limit = if (e.kind == FileKind.Video) REMOTE_THUMB_VIDEO_PREFIX_BYTES else REMOTE_THUMB_MAX_IMAGE_BYTES
                        val tmp = File(dir, "${target.name}.part")
                        try {
                            val canUseCloudThumb = e.kind == FileKind.Image &&
                                !com.droid.wayfinder.data.MediaPreviewSupport.isAnimatedImageExtension(e.extension)
                            val fetchedCloudThumb = canUseCloudThumb && (
                                (FsPath.isOneDrive(e.path) && onedrive.downloadThumbnailToFile(e.path, tmp)) ||
                                    (FsPath.isDropbox(e.path) && dropbox.downloadThumbnailToFile(e.path, tmp))
                                )
                            if (!fetchedCloudThumb) {
                                repo.fs(e.path).openInput(e.path).use { inp ->
                                    tmp.outputStream().use { out ->
                                        val buf = ByteArray(64 * 1024)
                                        var total = 0L
                                        while (total < limit) {
                                            currentCoroutineContext().ensureActive()
                                            val n = inp.read(buf, 0, minOf(buf.size.toLong(), limit - total).toInt())
                                            if (n < 0) break
                                            out.write(buf, 0, n)
                                            total += n
                                        }
                                    }
                                }
                            }
                            if (tmp.length() > 0 && tmp.renameTo(target)) ensureWidgetAlias(target) else null
                        } finally {
                            tmp.delete()
                        }
                    }.getOrNull()
                }
            }
        }
    }

    // ---------------------------------------------------------------- selection & focus

    fun click(path: String, ctrl: Boolean, shift: Boolean) =
        updateTab(tab.id) { it.clicked(path, ctrl, shift, hidden) }

    fun clearSelection(tabId: Long = tab.id) = updateTab(tabId) { it.copy(selection = emptySet()) }
    fun selectAll() = updateTab(tab.id) { it.selectAll(hidden) }
    fun invertSelection() = updateTab(tab.id) { it.invertSelection(hidden) }
    fun setSelection(paths: Set<String>, tabId: Long = tab.id) = updateTab(tabId) { t ->
        val orderedAnchor = when {
            paths.isEmpty() -> t.anchor
            t.anchor != null && t.anchor in paths -> t.anchor
            else -> t.visible(hidden).firstOrNull { it.path in paths }?.path ?: paths.first()
        }
        t.copy(selection = paths, anchor = orderedAnchor)
    }

    /** Moves keyboard roving focus into the visible portion of [TabState.selection] after a marquee drag finishes. */
    fun syncFocusToSelection(tabId: Long = tab.id, preferVisible: List<String> = emptyList()) = updateTab(tabId) { t ->
        if (t.selection.isEmpty()) return@updateTab t
        val curFocused = t.focused
        if (curFocused != null && curFocused in t.selection && (preferVisible.isEmpty() || curFocused in preferVisible)) {
            return@updateTab t
        }
        val nextFocus = preferVisible.lastOrNull { it in t.selection }
            ?: t.anchor?.takeIf { it in t.selection }
            ?: t.visible(hidden).firstOrNull { it.path in t.selection }?.path
        t.copy(focused = nextFocus)
    }
    fun setSelectionIfNotSelected(path: String) { if (path !in tab.selection) updateTab(tab.id) { it.copy(selection = setOf(path), anchor = path, focused = path) } }

    fun moveFocus(delta: Int, extend: Boolean = false, keepSelection: Boolean = false) =
        updateTab(tab.id) { it.moveFocus(delta, extend, keepSelection, hidden) }

    fun focusEdge(last: Boolean, extend: Boolean) =
        updateTab(tab.id) { it.moveFocus(if (last) Int.MAX_VALUE / 2 else -Int.MAX_VALUE / 2, extend, false, hidden) }

    fun typeAhead(prefix: String) {
        val t = tab
        val match = t.visible(hidden).firstOrNull { it.name.startsWith(prefix, ignoreCase = true) } ?: return
        updateTab(t.id) { it.copy(selection = setOf(match.path), anchor = match.path, focused = match.path) }
    }

    fun toggleFocusedSelection() {
        val f = tab.focused ?: return
        updateTab(tab.id) { it.copy(selection = if (f in it.selection) it.selection - f else it.selection + f, anchor = f) }
    }

    // ---------------------------------------------------------------- quick look (Space)

    fun toggleQuickLook() {
        if (_state.value.quickLook != null) { closeQuickLook(); return }
        val t = tab
        val target = t.focused?.takeIf { it in t.selection }
            ?: t.selectedEntries(hidden).firstOrNull()?.path
            ?: t.focused
            ?: t.visible(hidden).firstOrNull()?.path
            ?: return
        if (target !in t.selection) updateTab(t.id) { it.copy(selection = setOf(target), anchor = target, focused = target) }
        _state.update { it.copy(quickLook = target) }
    }

    fun closeQuickLook() { if (_state.value.quickLook != null) _state.update { it.copy(quickLook = null) } }

    /** Moves to the previous/next item while Quick Look stays open. */
    fun quickLookMove(delta: Int) {
        val t = tab
        val cur = _state.value.quickLook ?: return
        if (t.focused != cur) updateTab(t.id) { it.copy(focused = cur, anchor = cur, selection = setOf(cur)) }
        moveFocus(delta)
        tab.focused?.let { f -> _state.update { it.copy(quickLook = f) } }
    }

    /**
     * Resolves a direct seekable [Uri] suitable for in-place Quick Look media playback or native
     * [android.graphics.ImageDecoder] decoding. Only returns `file://` URIs for local files and
     * local-storage-backed `content://` URIs for SAF/DocumentsContract entries so remote/cloud
     * storage never triggers unbounded streaming.
     */
    suspend fun resolvePreviewUri(entry: FileEntry): Uri? = withContext(Dispatchers.IO) {
        when {
            FsPath.isLocalFile(entry.path) -> if (isSafeLocalRegularFile(entry)) Uri.fromFile(File(entry.path)) else null
            FsPath.isSaf(entry.path) -> saf.documentUriOf(entry.path)
                ?.takeIf { com.droid.wayfinder.data.MediaInspector.isLocalSeekableContentUri(it) }
            FsPath.isDoc(entry.path) -> com.droid.wayfinder.data.SystemDocumentsBridge.toDocumentsContractUri(entry.path, tree = false)
                ?.takeIf { com.droid.wayfinder.data.MediaInspector.isLocalSeekableContentUri(it) }
            else -> null
        }
    }

    // ---------------------------------------------------------------- view options

    fun setViewMode(m: ViewMode) {
        settings.viewMode = m
        val s = _state.value
        val t = tab
        if (m == ViewMode.Details && !s.isColumnVisible(t.sortKey) && settings.sortKey == t.sortKey) {
            settings.sortKey = SortKey.Name
            settings.sortAsc = true
        }
        updateTab(t.id) { cur ->
            if (m == ViewMode.Details && !s.isColumnVisible(cur.sortKey)) {
                cur.copy(viewMode = m, sortKey = SortKey.Name, sortAsc = true)
            } else {
                cur.copy(viewMode = m)
            }
        }
    }

    fun setSort(key: SortKey, asc: Boolean? = null) {
        val t = tab
        val a = asc ?: if (t.sortKey == key) !t.sortAsc else true
        settings.sortKey = key; settings.sortAsc = a
        updateTab(t.id) { it.copy(sortKey = key, sortAsc = a) }
    }

    fun toggleHidden() {
        val next = !hidden
        settings.showHidden = next
        val now = System.currentTimeMillis()
        _state.update { s ->
            val tabs = s.tabs.map { if (next) it else pruneTabToVisible(it, next, if (it.recentsNowMs != 0L) it.recentsNowMs else now) }
            val sec = s.secondary?.let { if (next) it else pruneTabToVisible(it, next, if (it.recentsNowMs != 0L) it.recentsNowMs else now) }
            val activeAfter = (if (s.rightActive && s.dualPane) sec else null)
                ?: tabs.firstOrNull { it.id == s.activeId }
                ?: tabs.first()
            val visibleActive = activeAfter.visible(next, if (activeAfter.recentsNowMs != 0L) activeAfter.recentsNowMs else now).mapTo(HashSet()) { it.path }
            s.copy(
                showHidden = next,
                tabs = tabs,
                secondary = sec,
                quickLook = s.quickLook?.takeIf { it in visibleActive },
            )
        }
    }
    fun toggleSidebar() { settings.sidebarVisible = !_state.value.sidebarVisible; _state.update { it.copy(sidebarVisible = !it.sidebarVisible) } }
    fun setCompactSidebarOpen(open: Boolean) {
        if (_state.value.compactSidebarOpen != open) {
            _state.update { it.copy(compactSidebarOpen = open) }
        }
    }
    fun toggleCompactSidebar() = setCompactSidebarOpen(!_state.value.compactSidebarOpen)
    fun togglePreview() { settings.previewVisible = !_state.value.previewVisible; _state.update { it.copy(previewVisible = !it.previewVisible) } }
    fun setSidebarWidth(w: Float) { settings.sidebarWidth = w; _state.update { it.copy(sidebarWidth = w) } }
    fun setGridSize(s: Float) { val v = s.coerceIn(80f, 280f); settings.gridSize = v; _state.update { it.copy(gridSize = v) } }
    fun setGridColumns(c: Int, page: Int) { if (c != _state.value.gridColumns || page != _state.value.pageSize) _state.update { it.copy(gridColumns = c, pageSize = page) } }
    private fun cancelAddressAutocomplete() {
        addressSegmentGen.incrementAndGet()
        addressSegmentJob?.cancel()
        addressSegmentJob = null
        activeAddressSegmentParent = null
        liveListedParents.clear()
    }

    fun setAddressEditing(on: Boolean) {
        val wasEditing = _state.value.addressEditing
        if (!on) {
            cancelAddressAutocomplete()
        }
        _state.update { it.copy(addressEditing = on, addressTabCompletable = if (on) it.addressTabCompletable else false) }
        if (on && !wasEditing) refreshDirectoryIndex(force = false)
    }
    fun setAddressTabCompletable(completable: Boolean) {
        if (_state.value.addressTabCompletable != completable) {
            _state.update { it.copy(addressTabCompletable = completable) }
        }
    }
    fun setTextFocus(on: Boolean) { if (_state.value.textFocus != on) _state.update { it.copy(textFocus = on) } }
    fun requestSearchFocus() = _state.update { it.copy(focusSearch = it.focusSearch + 1) }
    fun showDialog(d: Dialog?) {
        if (d !is Dialog.Properties) {
            hashJob?.cancel(); hashJob = null
            mediaJob?.cancel(); mediaJob = null
            imageJob?.cancel(); imageJob = null
            apkJob?.cancel(); apkJob = null
        }
        val cur = _state.value.dialog
        if (d != null && d !is Dialog.Settings && cur is Dialog.Settings) {
            returnToSettingsSection = cur.initialSection
        } else if (d == null || d is Dialog.Settings) {
            returnToSettingsSection = null
        }
        if (d !is Dialog.ZipPassword) {
            zipVerifyJob?.cancel(); zipVerifyJob = null
            val onCancel = pendingZipCancel
            pendingZipAction = null
            pendingZipCancel = null
            pendingZipRemoteStamp = null
            onCancel?.invoke()
        }
        if (d !is Dialog.LocalNetworkPermission) {
            pendingLocalNetworkAction = null
        }
        if (d != null) cancelAddressAutocomplete()
        _state.update {
            it.copy(
                dialog = d,
                compactSidebarOpen = if (d != null) false else it.compactSidebarOpen,
                addressEditing = if (d != null) false else it.addressEditing,
                addressTabCompletable = if (d != null) false else it.addressTabCompletable,
            )
        }
    }

    fun dismissDialog() {
        val cur = _state.value.dialog
        if (cur is Dialog.Settings) {
            returnToSettingsSection = null
            showDialog(null)
        } else {
            val back = returnToSettingsSection
            returnToSettingsSection = null
            showDialog(back?.let { Dialog.Settings(it) })
        }
    }

    fun showSettings(section: SettingsSection = SettingsSection.Integrations) {
        returnToSettingsSection = null
        showDialog(Dialog.Settings(section))
    }

    fun updateSettingsSection(section: SettingsSection) {
        if (_state.value.dialog is Dialog.Settings) {
            _state.update { it.copy(dialog = Dialog.Settings(section)) }
        }
    }

    fun closeSettings() {
        returnToSettingsSection = null
        showDialog(null)
    }

    fun setShowSafMountTip(enabled: Boolean) {
        settings.showSafMountTip = enabled
        _state.update { it.copy(showSafMountTip = enabled) }
    }

    fun sidebarModuleTitle(module: SidebarModule): String = when (module) {
        SidebarModule.GoogleDrive -> str(com.droid.wayfinder.R.string.google_drive_section)
        SidebarModule.OneDrive -> str(com.droid.wayfinder.R.string.onedrive_section)
        SidebarModule.Dropbox -> str(com.droid.wayfinder.R.string.dropbox_section)
        SidebarModule.NetworkAndCloud -> str(com.droid.wayfinder.R.string.network_and_cloud_section)
        SidebarModule.Phone -> str(com.droid.wayfinder.R.string.settings_phone_title)
        SidebarModule.LinuxFiles -> str(com.droid.wayfinder.R.string.palette_linux_files)
        SidebarModule.ColorTags -> str(com.droid.wayfinder.R.string.color_tags_section)
    }

    private fun onSidebarVisibilityUpdated(vis: SidebarVisibility) {
        val prev = _state.value.sidebarVisibility
        if (prev != vis) {
            _state.update { it.copy(sidebarVisibility = vis) }
        }
        if (!vis.networkAndCloud) {
            discovery.stop()
        } else if (!discovery.isStarted && LocalNetworkAccess.hasPermission(app)) {
            discovery.start()
        }
        if (!vis.phone) {
            phoneRetryJob?.cancel()
            phoneRetryJob = null
            if (prev.phone) refreshMounts()
        } else if (!prev.phone) {
            refreshMounts()
            PhoneDetector.warmConnectedClassicProfiles(app) {
                if (_state.value.sidebarVisibility.phone) refreshPhoneStatus()
            }
            refreshPhoneStatus()
        }
        if (prev != vis && _state.value.booklightSearchEnabled) {
            syncBooklightIndex(debounceMs = 0L)
        }
    }

    fun setSidebarModuleVisible(module: SidebarModule, visible: Boolean, withUndoToast: Boolean = false) {
        val prev = _state.value.sidebarVisibility.isVisible(module)
        if (prev == visible) return
        val next = SharedUi.setSidebarModuleVisible(module, visible)
        onSidebarVisibilityUpdated(next)
        if (withUndoToast && !visible) {
            record(Undo.SidebarModuleToggle(module, previousVisible = true))
            toast(
                msg = str(com.droid.wayfinder.R.string.toast_sidebar_section_hidden, sidebarModuleTitle(module)),
                undo = true,
            )
        }
    }

    fun hideSidebarModuleWithUndo(module: SidebarModule) =
        setSidebarModuleVisible(module, visible = false, withUndoToast = true)

    private fun zipPasswordErrorMessage(e: ZipPasswordRequiredException): String? =
        if (e.wrongPassword && !e.fromArchiveFallback) {
            str(com.droid.wayfinder.R.string.dialog_zip_password_incorrect)
        } else {
            null
        }

    private fun promptZipPassword(
        archivePath: String,
        targetInnerPath: String? = null,
        remoteStamp: Long? = null,
        error: String? = null,
        onCancel: (() -> Unit)? = null,
        retry: () -> Unit,
    ) {
        pendingZipAction = retry
        pendingZipCancel = onCancel
        pendingZipRemoteStamp = remoteStamp
        showDialog(
            Dialog.ZipPassword(
                archivePath = archivePath,
                archiveName = FsPath.name(archivePath),
                error = error,
                targetInnerPath = targetInnerPath,
            ),
        )
    }

    fun submitZipPassword(archivePath: String, password: String) {
        val cur = _state.value.dialog as? Dialog.ZipPassword ?: return
        if (cur.archivePath != archivePath || cur.verifying || password.isEmpty()) return
        val targetInner = cur.targetInnerPath
        val remoteStamp = pendingZipRemoteStamp
        _state.update { s ->
            val d = s.dialog as? Dialog.ZipPassword
            if (d?.archivePath == archivePath) s.copy(dialog = d.copy(verifying = true, error = null)) else s
        }
        zipVerifyJob?.cancel()
        zipVerifyJob = viewModelScope.launch {
            var resolvedInner: String? = targetInner
            try {
                withContext(Dispatchers.IO) {
                    val verifyFile = if (FsPath.isLocal(archivePath) && File(archivePath).isFile) {
                        File(archivePath)
                    } else {
                        // Stage remote encrypted archive once under cacheDir/zip-stage/<vmSessionId>/ and reuse across retries.
                        val existing = stagedRemoteZip?.takeIf { it.first == archivePath && it.second.isFile }?.second
                        existing ?: ops.stageRemoteArchive(archivePath).also { staged ->
                            clearStagedRemoteZip()
                            stagedRemoteZip = archivePath to staged
                        }
                    }
                    if (resolvedInner == null) {
                        resolvedInner = ZipCrypto.firstEncryptedInnerPath(verifyFile) { inner ->
                            repo.zip.passwordFor(archivePath, innerPath = inner, remoteStamp = remoteStamp) == null
                        }
                    }
                    ZipCrypto.verifyPassword(verifyFile, archivePath, password, targetInnerPath = resolvedInner)
                }
                if ((_state.value.dialog as? Dialog.ZipPassword)?.archivePath != archivePath) return@launch
                repo.zip.setPassword(archivePath, password, innerPath = resolvedInner, remoteStamp = remoteStamp)
                val action = pendingZipAction
                pendingZipAction = null
                pendingZipCancel = null
                pendingZipRemoteStamp = null
                dismissDialog()
                action?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (_: ZipPasswordRequiredException) {
                _state.update { s ->
                    val d = s.dialog as? Dialog.ZipPassword
                    if (d?.archivePath == archivePath) {
                        s.copy(
                            dialog = d.copy(
                                verifying = false,
                                targetInnerPath = d.targetInnerPath ?: resolvedInner,
                                error = str(com.droid.wayfinder.R.string.dialog_zip_password_incorrect),
                            ),
                        )
                    } else s
                }
            } catch (e: Throwable) {
                clearStagedRemoteZip()
                dismissDialog()
                toast(e.message ?: str(com.droid.wayfinder.R.string.toast_cannot_unlock_archive))
            }
        }
    }

    /**
     * Shows the one-time default file handler dialog on demand / legacy check
     * (skipped in secondary windows and file-picker mode).
     */
    fun maybeShowDefaultHandlerPrompt() {
        if (!secondaryWindow && picker == null && !settings.shownDefaultHandlerPrompt && _state.value.dialog == null) {
            settings.shownDefaultHandlerPrompt = true
            showDialog(Dialog.DefaultHandler)
        }
    }

    fun showDefaultHandlerDialog() {
        settings.shownDefaultHandlerPrompt = true
        showDialog(Dialog.DefaultHandler)
    }

    /**
     * Starts the post-access onboarding flow once per installation (skipped in secondary windows
     * and file-picker mode). If returning from All-files-access settings, resumes directly at the
     * Open-with setup step; otherwise begins at the Welcome card.
     */
    fun maybeStartOnboarding() {
        if (secondaryWindow || picker != null || settings.onboardingCompleted) return
        val cur = _state.value
        if (cur.onboarding.isActive || cur.dialog != null) return
        if (settings.shownDefaultHandlerPrompt &&
            !settings.onboardingAwaitingFileAccess &&
            !settings.onboardingAtOpenWith
        ) {
            // Existing user upgrading from a prior version: migrate cleanly without re-prompting.
            settings.onboardingCompleted = true
            return
        }
        if (settings.onboardingAtOpenWith && OnboardingOpenWithBridge.consumeHandledSignal(app)) {
            onboardingStartSpotlight()
            return
        }
        val initial = if (settings.onboardingAwaitingFileAccess || settings.onboardingAtOpenWith) {
            settings.onboardingAwaitingFileAccess = false
            settings.onboardingAtOpenWith = true
            settings.shownDefaultHandlerPrompt = true
            com.droid.wayfinder.data.OnboardingState.startAtOpenWith()
        } else {
            com.droid.wayfinder.data.OnboardingState.startInitial(hasFileAccess = true)
        }
        _state.update {
            it.copy(
                paletteOpen = false,
                quickLook = null,
                addressEditing = false,
                addressTabCompletable = false,
                onboarding = initial,
            )
        }
    }

    /** Replays the full Welcome -> Open-with -> Spotlight onboarding tour from Settings or Command Palette. */
    fun startOnboardingReplay() {
        returnToSettingsSection = null
        OnboardingOpenWithBridge.clear(app)
        clearSelection()
        _state.update {
            it.copy(
                dialog = null,
                paletteOpen = false,
                quickLook = null,
                addressEditing = false,
                addressTabCompletable = false,
                onboarding = com.droid.wayfinder.data.OnboardingState.startReplay(),
            )
        }
    }

    fun onboardingAdvanceFromWelcome() {
        settings.shownDefaultHandlerPrompt = true
        if (!_state.value.onboarding.isReplay) {
            settings.onboardingAtOpenWith = true
        }
        _state.update { s ->
            s.copy(onboarding = s.onboarding.advanceFromWelcome(hasFileAccess = true))
        }
    }

    fun onboardingOnOpenWithPromptLaunched() {
        settings.shownDefaultHandlerPrompt = true
        if (!_state.value.onboarding.isReplay) {
            settings.onboardingAtOpenWith = true
        }
        _state.update { s ->
            s.copy(onboarding = s.onboarding.onOpenWithPromptLaunched())
        }
    }

    fun onboardingStartSpotlight() {
        OnboardingOpenWithBridge.clear(app)
        settings.shownDefaultHandlerPrompt = true
        settings.onboardingAtOpenWith = false
        clearSelection()
        if (sidebarVisibleBeforeOnboarding == null) {
            sidebarVisibleBeforeOnboarding = _state.value.sidebarVisible
        }
        _state.update { s ->
            s.copy(
                addressEditing = false,
                addressTabCompletable = false,
                onboarding = s.onboarding.advanceToSpotlight(),
            )
        }
    }

    fun onboardingEnsureSidebarForSpotlight(target: com.droid.wayfinder.data.SpotlightTarget, compact: Boolean) {
        if (_state.value.onboarding.phase != com.droid.wayfinder.data.OnboardingPhase.Spotlight) return
        if (target.requiresSidebar) {
            if (compact) {
                if (!_state.value.compactSidebarOpen) setCompactSidebarOpen(true)
            } else {
                if (!_state.value.sidebarVisible) _state.update { it.copy(sidebarVisible = true) }
            }
        } else if (compact && _state.value.compactSidebarOpen) {
            setCompactSidebarOpen(false)
        }
    }

    fun onboardingNextSpotlight() {
        val next = _state.value.onboarding.nextSpotlightStep()
        if (!next.isActive) {
            onboardingFinish()
        } else {
            _state.update { it.copy(onboarding = next) }
        }
    }

    fun onboardingPreviousSpotlight() {
        _state.update { s ->
            s.copy(onboarding = s.onboarding.previousSpotlightStep())
        }
    }

    fun onboardingFinish() {
        OnboardingOpenWithBridge.clear(app)
        settings.onboardingCompleted = true
        settings.shownDefaultHandlerPrompt = true
        settings.onboardingAwaitingFileAccess = false
        settings.onboardingAtOpenWith = false
        val restoreSidebar = sidebarVisibleBeforeOnboarding
        sidebarVisibleBeforeOnboarding = null
        _state.update { s ->
            s.copy(
                onboarding = s.onboarding.complete(),
                sidebarVisible = restoreSidebar ?: s.sidebarVisible,
                compactSidebarOpen = false,
            )
        }
    }

    // ---------------------------------------------------------------- zoom, theme, columns, windows

    /** Ctrl+= / Ctrl+- in 10% steps; [steps] = 0 resets to 100%. Range 70%–160%. */
    fun zoomBy(steps: Int) {
        val z = if (steps == 0) 1f else (((_state.value.zoom * 10).roundToInt() + steps).coerceIn(7, 16)) / 10f
        settings.zoom = z
        _state.update { it.copy(zoom = z) }
        toast(
            msg = str(com.droid.wayfinder.R.string.toast_zoom_percent, (z * 100).roundToInt()),
            key = "zoom",
            durationMs = EPHEMERAL_TOAST_DURATION_MS,
        )
    }

    fun setZoom(zoomFactor: Float) {
        val z = ((zoomFactor * 20f).roundToInt().coerceIn(14, 32)) / 20f
        settings.zoom = z
        _state.update { it.copy(zoom = z) }
    }

    fun setFileOpsBar(mode: FileOpsBarMode) { settings.fileOpsBar = mode; _state.update { it.copy(fileOpsBar = mode) } }
    fun setTouchHold(mode: TouchHold) { settings.touchHold = mode; _state.update { it.copy(touchHold = mode) } }

    private var rootStart: Job? = null

    /** Turning root on starts the helper first (the root manager may ask), and stays off if that fails. */
    fun setRootAccess(on: Boolean) {
        if (!on) {
            SharedUi.setRootAccess(false)
            // Also gives up a request the root manager is still asking about.
            rootStart?.cancel()
            _state.update { it.copy(rootStarting = false, rootError = null) }
            RootFileSystem.instance?.disconnect()
            viewModelScope.launch(Dispatchers.IO) { File(app.cacheDir, "root-open").deleteRecursively() }
            return
        }
        if (_state.value.rootStarting) return
        _state.update { it.copy(rootStarting = true, rootError = null) }
        val root = RootFileSystem.shared(app).apply { allow() }
        rootStart = viewModelScope.launch {
            val error = withContext(Dispatchers.IO) { runCatching { root.start() }.exceptionOrNull() }
            _state.update { it.copy(rootStarting = false) }
            when {
                error == null -> { SharedUi.setRootAccess(true); toast(str(com.droid.wayfinder.R.string.toast_root_on)) }
                (error as? RootException)?.error != RootError.Off ->
                    _state.update { it.copy(rootError = error.message ?: str(com.droid.wayfinder.R.string.root_error_unavailable)) }
            }
        }
    }

    /** Runs in every window, whichever one changed the setting. */
    private fun onRootAccessChanged() {
        if (_state.value.rootAccess == rootMode) return
        _state.update { it.copy(rootAccess = rootMode) }
        reloadLocalTree()
        val s = _state.value
        (s.tabs + listOfNotNull(s.secondary)).distinctBy { it.id }
            .filter { FsPath.isLocal(it.path) && rootRoute(it.path, ownFolders, allKnownRootPaths()) != RootRoute.Local }
            .forEach { load(it.id, keepSelection = true) }
    }

    /** Root access changes which local folders can be listed, so the sidebar tree lists them again. */
    private fun reloadLocalTree() {
        _state.update { it.copy(tree = it.tree.copy(children = it.tree.children.filterKeys { k -> !FsPath.isLocal(k) })) }
        _state.value.tree.expanded.filter(FsPath::isLocal).forEach { ensureChildren(it) }
    }

    fun setThemeMode(mode: ThemeMode) {
        if (_state.value.theme == mode) return
        SharedUi.setTheme(mode)
        toast(
            msg = str(com.droid.wayfinder.R.string.toast_theme_changed, str(mode.labelRes())),
            key = "theme",
            durationMs = EPHEMERAL_TOAST_DURATION_MS,
        )
    }

    /** System → Light → Dark → System. */
    fun cycleTheme() {
        val next = ThemeMode.entries[(_state.value.theme.ordinal + 1) % ThemeMode.entries.size]
        SharedUi.setTheme(next)
        toast(
            msg = str(com.droid.wayfinder.R.string.toast_theme_changed, str(next.labelRes())),
            key = "theme",
            durationMs = EPHEMERAL_TOAST_DURATION_MS,
        )
    }

    private fun AppState.resetSortForHiddenColumns(): AppState = copy(
        tabs = tabs.map { t -> if (!isColumnVisible(t.sortKey)) t.copy(sortKey = SortKey.Name, sortAsc = true) else t },
        secondary = secondary?.let { t -> if (!isColumnVisible(t.sortKey)) t.copy(sortKey = SortKey.Name, sortAsc = true) else t },
    )

    fun setColumnVisible(key: SortKey, visible: Boolean) {
        if (key == SortKey.Name) return
        settings.setColumnVisible(key, visible)
        if (!visible && settings.sortKey == key) {
            settings.sortKey = SortKey.Name
            settings.sortAsc = true
        }
        _state.update { s ->
            val updated = when (key) {
                SortKey.Name -> s
                SortKey.Modified -> s.copy(modifiedColumn = visible)
                SortKey.Type -> s.copy(typeColumn = visible)
                SortKey.Size -> s.copy(sizeColumn = visible)
                SortKey.Tags -> s.copy(tagsColumn = visible)
                SortKey.Permissions -> s.copy(permsColumn = visible)
            }
            if (visible) updated else updated.resetSortForHiddenColumns()
        }
    }

    fun toggleColumn(key: SortKey) {
        if (key == SortKey.Name) return
        setColumnVisible(key, !_state.value.isColumnVisible(key))
    }

    fun toggleModifiedColumn() = toggleColumn(SortKey.Modified)
    fun toggleTypeColumn() = toggleColumn(SortKey.Type)
    fun toggleSizeColumn() = toggleColumn(SortKey.Size)
    fun toggleTagsColumn() = toggleColumn(SortKey.Tags)
    fun togglePermsColumn() = toggleColumn(SortKey.Permissions)

    fun setColumnWidth(key: SortKey, widthDp: Float) {
        if (key == SortKey.Name) return
        setColumnWidths(mapOf(key to widthDp))
    }

    fun setColumnWidths(updates: Map<SortKey, Float>) {
        val clamped = updates.filterKeys { it != SortKey.Name }.mapValues { (_, w) ->
            w.coerceIn(com.droid.wayfinder.data.MIN_COLUMN_WIDTH_DP, com.droid.wayfinder.data.MAX_COLUMN_WIDTH_DP)
        }
        if (clamped.isEmpty()) return
        val next = _state.value.columnWidths + clamped
        settings.columnWidths = next
        _state.update { s -> s.copy(columnWidths = s.columnWidths + clamped) }
    }

    fun resetColumnWidth(key: SortKey) {
        if (key == SortKey.Name) return
        setColumnWidth(key, com.droid.wayfinder.data.defaultColumnWidth(key))
    }

    fun resetColumnWidths(vararg keys: SortKey) {
        val updates = keys.filter { it != SortKey.Name }
            .associateWith { com.droid.wayfinder.data.defaultColumnWidth(it) }
        setColumnWidths(updates)
    }

    fun setActiveDetailsViewport(widthDp: Float?, fontScale: Float = 1f) {
        val cur = _state.value
        val sameWidth = when {
            cur.activeDetailsWidthDp == null && widthDp == null -> true
            cur.activeDetailsWidthDp != null && widthDp != null -> kotlin.math.abs(cur.activeDetailsWidthDp - widthDp) < 0.5f
            else -> false
        }
        if (sameWidth && kotlin.math.abs(cur.activeFontScale - fontScale) < 0.01f) return
        _state.update { it.copy(activeDetailsWidthDp = widthDp, activeFontScale = fontScale) }
    }

    fun moveColumn(key: SortKey, delta: Int, scope: List<SortKey>? = null) {
        if (key == SortKey.Name || delta == 0) return
        val s = _state.value
        val order = com.droid.wayfinder.data.normalizeColumnOrder(s.columnOrder).toMutableList()
        val visible = scope ?: s.displayedMetadataColumns
        val visIdx = visible.indexOf(key)
        val fromIdx = order.indexOf(key)
        if (fromIdx < 0 || visIdx < 0) return
        val targetVisIdx = visIdx + delta
        if (targetVisIdx !in visible.indices) return
        val targetIdx = order.indexOf(visible[targetVisIdx])
        if (targetIdx < 0 || targetIdx == fromIdx) return
        order.add(targetIdx, order.removeAt(fromIdx))
        settings.columnOrder = order
        _state.update { it.copy(columnOrder = order) }
    }

    fun setColumnOrder(order: List<SortKey>) {
        val normalized = com.droid.wayfinder.data.normalizeColumnOrder(order)
        settings.columnOrder = normalized
        _state.update { it.copy(columnOrder = normalized) }
    }

    fun resetColumns() {
        settings.resetColumns()
        if (!settings.isColumnVisible(settings.sortKey)) {
            settings.sortKey = SortKey.Name
            settings.sortAsc = true
        }
        _state.update { s ->
            s.copy(
                modifiedColumn = true,
                typeColumn = true,
                sizeColumn = true,
                tagsColumn = false,
                permsColumn = false,
                columnOrder = com.droid.wayfinder.data.DEFAULT_METADATA_COLUMNS,
                columnWidths = com.droid.wayfinder.data.DEFAULT_COLUMN_WIDTHS,
            ).resetSortForHiddenColumns()
        }
    }

    fun toggleStatusBar() {
        val next = !_state.value.statusBarVisible
        settings.statusBarVisible = next
        _state.update { it.copy(statusBarVisible = next) }
    }

    fun toggleHideStatusBar() {
        val next = !_state.value.hideStatusBar
        SharedUi.setHideStatusBar(next)
        toast(str(if (next) com.droid.wayfinder.R.string.toast_status_bar_hidden else com.droid.wayfinder.R.string.toast_status_bar_shown))
    }

    /** Ctrl+N / "Open in new window". */
    fun newWindow(path: String? = null, targetDisplayId: Int? = null) =
        emit(UiEvent.NewWindow(path ?: FsPath.RECENTS_ROOT, targetDisplayId, external = _state.value.tabs.any { it.external && it.path == path }))

    // ---------------------------------------------------------------- stars & color tags

    private fun isMarkablePath(p: String): Boolean {
        if (FsPath.isVirtual(p) || trash.isInTrash(p)) return false
        if (FsPath.isSmb(p) && FsPath.parseSmb(p).share == null) return false
        return true
    }

    private fun markTargets(): List<String> {
        val selectedEntries = tab.selectedEntries(hidden)
        if (selectedEntries.isNotEmpty()) {
            return selectedEntries
                .filter { !it.isServer && !it.isShare && isMarkablePath(it.path) }
                .map { it.path }
        }
        return listOf(tab.path).filter { isMarkablePath(it) }
    }

    private fun recordWidgetEntryDirHints(paths: List<String>) {
        if (paths.isEmpty()) return
        val snapshot = _state.value
        val known = HashMap<String, Boolean>()
        (snapshot.tabs + listOfNotNull(snapshot.secondary)).forEach { t ->
            t.entries.forEach { e -> known[FsPath.normalize(e.path)] = e.isDir }
            t.searchResults?.forEach { e -> known[FsPath.normalize(e.path)] = e.isDir }
        }
        snapshot.tree.children.values.flatten().forEach { e -> known[FsPath.normalize(e.path)] = e.isDir }
        val hints = HashMap<String, Boolean>()
        for (raw in paths) {
            val norm = FsPath.normalize(raw)
            val isDir = known[norm] ?: when {
                norm == FsPath.normalize(snapshot.active.path) && !FsPath.isVirtual(norm) -> true
                FsPath.isLocalFile(norm) -> File(norm).let { if (it.exists()) it.isDirectory else null }
                else -> null
            }
            if (isDir != null) hints[norm] = isDir
        }
        if (hints.isNotEmpty()) {
            com.droid.wayfinder.widget.CollectionWidgetStore(app).recordEntryIsDirHints(hints)
        }
    }

    /** Stars (or unstars, if all are starred) the selection — the current folder when nothing is selected. */
    fun toggleStar(paths: List<String> = markTargets()) {
        val nonMarkableSelected = tab.selectedEntries(hidden).filter { it.isServer || it.isShare }.mapTo(HashSet()) { it.path }
        val valid = paths.filter { it !in nonMarkableSelected && isMarkablePath(it) }
        if (valid.isEmpty()) return
        val starring = !valid.all { _state.value.marks.isStarred(it) }
        recordWidgetEntryDirHints(valid)
        SharedUi.updateMarks { it.toggleStar(valid) }
        toast(if (starring) str(com.droid.wayfinder.R.string.toast_added_to_starred) else str(com.droid.wayfinder.R.string.toast_removed_from_starred))
    }

    fun toggleTag(tag: ColorTag, paths: List<String> = markTargets()) {
        val nonMarkableSelected = tab.selectedEntries(hidden).filter { it.isServer || it.isShare }.mapTo(HashSet()) { it.path }
        val valid = paths.filter { it !in nonMarkableSelected && isMarkablePath(it) }
        if (valid.isNotEmpty()) {
            recordWidgetEntryDirHints(valid)
            SharedUi.updateMarks { it.toggleTag(valid, tag) }
        }
    }

    private fun remapMarks(pairs: List<Pair<String, String>>, preserveShortcutLabels: Boolean = false) {
        if (pairs.isEmpty()) return
        com.droid.wayfinder.widget.CollectionWidgetStore(app).remapEntryIsDirHints(pairs)
        val remappedShortcuts = com.droid.wayfinder.widget.ShortcutWidgetStore(app).remapPaths(
            pairs,
            preserveLabels = preserveShortcutLabels,
        )
        SharedUi.updateMarks { m -> pairs.fold(m) { acc, (a, b) -> acc.renamed(a, b) } }
        _state.update { s ->
            val rootsNow = allKnownRootPaths(s)
            s.copy(directoryIndex = pairs.fold(s.directoryIndex) { idx, (from, to) -> idx.renamed(from, to, rootsNow) })
        }
        val curPins = currentPins()
        if (curPins.isNotEmpty()) {
            val updatedPins = pairs.fold(curPins) { pins, (from, to) ->
                if (from == to) pins
                else pins.map { p ->
                    when {
                        p == from -> to
                        p.startsWith("$from/") -> to + p.substring(from.length)
                        else -> p
                    }
                }.distinct()
            }
            if (updatedPins != curPins) setPins(updatedPins)
        }
        val oldPaths = pairs.filter { it.first != it.second }.map { it.first }
        if (oldPaths.isNotEmpty() || remappedShortcuts) {
            if (oldPaths.isNotEmpty()) {
                synchronized(visitedBooklightFiles) {
                    visitedBooklightFiles.keys.removeIf { k -> oldPaths.any { old -> FsPath.isWithin(FsPath.normalize(old), k) } }
                }
            }
            viewModelScope.launch(Dispatchers.IO) {
                if (oldPaths.isNotEmpty()) {
                    shortcutSyncMutex.withLock {
                        com.droid.wayfinder.AppShortcutSync.disablePinnedShortcutsForPaths(app, oldPaths)
                    }
                }
                com.droid.wayfinder.widget.CollectionWidgetProvider.refreshAll(app)
                com.droid.wayfinder.widget.ShortcutWidgetProvider.refreshAll(app)
            }
            if (_state.value.booklightSearchEnabled) syncBooklightIndex()
        }
    }

    fun openPalette() {
        cancelAddressAutocomplete()
        _state.update { it.copy(paletteOpen = true, quickLook = null, addressEditing = false, addressTabCompletable = false) }
    }
    fun closePalette() = _state.update { it.copy(paletteOpen = false, textFocus = false) }

    // ---------------------------------------------------------------- Miller columns

    /** Listing of an ancestor column (current folder uses the tab's own entries). Errors yield an empty list. */
    suspend fun listForColumn(path: String): List<FileEntry> = withContext(Dispatchers.IO) {
        val external = tab.external
        if (FsPath.isLocal(path) && isUnsafeLocalLoadTarget(path, allKnownRootPaths(), external)) return@withContext emptyList()
        try {
            if (external && needsRoot(path)) LocalFileSystem().list(path) else listAny(path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Click in an ancestor column: folders become the current folder, files are revealed in their folder. */
    fun columnClick(entry: FileEntry) {
        if (entry.isDir) navigate(entry.path)
        else FsPath.parent(entry.path)?.let { navigate(it, select = entry.path) }
    }

    /** → in columns view: enter the focused/selected folder. */
    fun columnEnter() {
        val t = tab
        val e = t.focused?.let { f -> t.visible(hidden).firstOrNull { it.path == f } } ?: t.selectedEntries(hidden).singleOrNull() ?: return
        if (e.isDir) navigate(e.path)
    }

    // ---------------------------------------------------------------- search

    private fun pruneTabToVisible(cur: TabState, showHidden: Boolean, nowMs: Long): TabState {
        val visiblePaths = cur.visible(showHidden, nowMs).mapTo(HashSet()) { it.path }
        return cur.copy(
            selection = cur.selection.filterTo(HashSet()) { it in visiblePaths },
            focused = cur.focused?.takeIf { it in visiblePaths },
            anchor = cur.anchor?.takeIf { it in visiblePaths },
        )
    }

    private fun updateTabPruningVisible(tabId: Long, transform: (TabState, Long) -> TabState) {
        val now = System.currentTimeMillis()
        _state.update { s ->
            var nextQuickLook = s.quickLook
            fun applyTo(cur: TabState): TabState {
                val updated = transform(cur, now)
                val effNow = if (updated.recentsNowMs != 0L) updated.recentsNowMs else now
                val pruned = pruneTabToVisible(updated, s.showHidden, effNow)
                if (cur.id == s.active.id && nextQuickLook != null) {
                    val visiblePaths = pruned.visible(s.showHidden, effNow).mapTo(HashSet()) { it.path }
                    if (nextQuickLook !in visiblePaths) nextQuickLook = null
                }
                return pruned
            }
            s.copy(
                tabs = s.tabs.map { if (it.id == tabId) applyTo(it) else it },
                secondary = s.secondary?.let { if (it.id == tabId) applyTo(it) else it },
                quickLook = nextQuickLook,
            )
        }
    }

    /** Changes the search scope/category/date filters and re-runs the current search. */
    fun setSearchFilter(f: SearchFilter) {
        updateTab(tab.id) { it.copy(searchFilter = f) }
        setQuery(tab.query)
    }

    /** Updates the category / date filter in the Recents view, pruning selection and Quick Look to items that remain visible. */
    fun setRecentsFilter(f: RecentsFilter, tabId: Long = tab.id) {
        updateTabPruningVisible(tabId) { cur, now ->
            cur.copy(recentsFilter = f, recentsNowMs = now)
        }
    }

    fun setQuery(q: String) {
        searchJob?.cancel()
        val id = tab.id
        searchTabId = id
        val root = tab.path
        val filter = tab.searchFilter
        val external = tab.external
        // "Everywhere" walks every storage volume; "This folder" walks the current folder (not virtual views).
        val starts = when {
            filter.scope == SearchScope.Everywhere -> roots().map { it.path }
            FsPath.isVirtual(root) -> emptyList()
            else -> listOf(root)
        }
        if (q.isBlank() || starts.isEmpty()) {
            searchTabId = -1L
            updateTabPruningVisible(id) { cur, now ->
                cur.copy(
                    query = q,
                    searching = false,
                    searchResults = if (q.isBlank()) null else emptyList(),
                    recentsNowMs = if (cur.path == FsPath.RECENTS_ROOT) now else cur.recentsNowMs,
                )
            }
            return
        }
        if (q.isNotBlank() && filter.scope == SearchScope.Folder &&
            LocalNetworkAccess.requiresPermissionForServerPath(root) && !LocalNetworkAccess.hasPermission(app)
        ) {
            searchTabId = -1L
            _state.update { it.copy(localNetworkPermissionGranted = false) }
            updateTabPruningVisible(id) { cur, _ ->
                if (cur.path == root) {
                    cur.copy(
                        query = q,
                        loading = false,
                        entries = emptyList(),
                        searching = false,
                        searchResults = null,
                        error = TabError(
                            message = str(com.droid.wayfinder.R.string.local_network_tab_body),
                            requiresLocalNetwork = true,
                        ),
                    )
                } else {
                    cur
                }
            }
            return
        }
        updateTab(id) { it.copy(query = q, searchResults = it.searchResults ?: emptyList(), searching = true) }
        val needle = foldForSearch(q.trim())
        val now = System.currentTimeMillis()
        searchJob = viewModelScope.launch(Dispatchers.IO) {
            val found = ArrayList<FileEntry>()
            val knownRoots = allKnownRootPaths()
            val safeStarts = starts.filter { startDir ->
                if (!FsPath.isLocal(startDir)) return@filter true
                if (isStagedViewArchiveZip(startDir)) return@filter true
                if (trash.isInTrash(startDir)) return@filter false
                if (!external && filter.scope != SearchScope.Everywhere && needsRoot(startDir)) {
                    !isOwnStorage(startDir)
                } else {
                    !isUnsafeLocalLoadTarget(startDir, knownRoots, external) &&
                        !DirectoryIndex.hasRestrictedAndroidAppSegment(startDir) &&
                        !isLexicalPrivateLocalPath(startDir)
                }
            }
            val queue = ArrayDeque<String>().apply { addAll(safeStarts) }
            val seen = HashSet<String>().apply { addAll(safeStarts) }
            var dirs = 0
            var lastPush = 0L
            var blockedByLocalNet = false
            try {
                while (queue.isNotEmpty() && found.size < 5000 && dirs < 200_000 && isActive) {
                    val dir = queue.removeFirst()
                    if (FsPath.isLocal(dir) && !isStagedViewArchiveZip(dir)) {
                        val blocked = if (!external && filter.scope != SearchScope.Everywhere && needsRoot(dir)) {
                            trash.isInTrash(dir) || isLexicalOwnStorage(dir)
                        } else {
                            DirectoryIndex.hasRestrictedAndroidAppSegment(dir) ||
                                trash.isInTrash(dir) ||
                                isLexicalPrivateLocalPath(dir)
                        }
                        if (blocked) continue
                    }
                    dirs++
                    val fs = if (external && needsRoot(dir)) LocalFileSystem() else repo.fs(dir)
                    val list = try {
                        fs.list(dir)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (filter.scope == SearchScope.Folder && isLocalNetworkBlockedException(dir, e)) {
                            blockedByLocalNet = true
                            break
                        }
                        continue
                    }
                    for (e in list) {
                        if (FsPath.isLocal(e.path) && !isStagedViewArchiveZip(e.path)) {
                            val blocked = if (!external && filter.scope != SearchScope.Everywhere && needsRoot(e.path)) {
                                trash.isInTrash(e.path) || isLexicalOwnStorage(e.path)
                            } else {
                                DirectoryIndex.hasRestrictedAndroidAppSegment(e.path) ||
                                    trash.isInTrash(e.path) ||
                                    isLexicalPrivateLocalPath(e.path)
                            }
                            if (blocked) continue
                        }
                        // Linked folders are not followed (symlink loops would make the walk endless).
                        if (e.isDir && !e.isLink && (hidden || !e.isHidden) && seen.add(e.path)) queue.add(e.path)
                        if (GooglebookEcosystem.matchesSearchQuery(e, needle) && filter.matches(e, now)) found += e
                    }
                    val tick = System.currentTimeMillis()
                    if (tick - lastPush > 150) {
                        lastPush = tick
                        val snapshot = found.toList()
                        updateTab(id) { if (it.query == q) it.copy(searchResults = snapshot) else it }
                    }
                }
            } finally {
                if (blockedByLocalNet) {
                    _state.update { it.copy(localNetworkPermissionGranted = false) }
                    updateTabPruningVisible(id) { cur, _ ->
                        if (cur.query == q && cur.path == root) {
                            cur.copy(
                                loading = false,
                                entries = emptyList(),
                                searching = false,
                                searchResults = null,
                                error = TabError(
                                    message = str(com.droid.wayfinder.R.string.local_network_tab_body),
                                    requiresLocalNetwork = true,
                                ),
                            )
                        } else if (cur.query == q) {
                            cur.copy(searching = false)
                        } else {
                            cur
                        }
                    }
                } else {
                    val snapshot = found.toList()
                    updateTabPruningVisible(id) { cur, _ ->
                        if (cur.query == q) cur.copy(searchResults = snapshot, searching = false) else cur
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- tree & pins

    fun toggleTree(path: String) {
        if (path in _state.value.tree.expanded) {
            _state.update { it.copy(tree = it.tree.copy(expanded = it.tree.expanded - path)) }
        } else {
            _state.update { it.copy(tree = it.tree.copy(expanded = it.tree.expanded + path)) }
            ensureChildren(path, interactive = true)
        }
    }

    private fun expandTree(path: String) {
        _state.update { it.copy(tree = it.tree.copy(expanded = it.tree.expanded + path)) }
        ensureChildren(path)
    }

    private fun ensureChildren(path: String, force: Boolean = false, interactive: Boolean = false) {
        val t = _state.value.tree
        if ((!force && path in t.children) || path in t.loading) return
        // Root mode also expands blocked folders and the sidebar's Root tree outside the known storage.
        val viaRoot = needsRoot(path)
        if (FsPath.isLocal(path) && !viaRoot && isLexicalPrivateLocalPath(path)) return
        if (LocalNetworkAccess.requiresPermissionForServerPath(path) && !LocalNetworkAccess.hasPermission(app)) {
            _state.update {
                it.copy(
                    localNetworkPermissionGranted = false,
                    tree = it.tree.copy(expanded = it.tree.expanded - path, loading = it.tree.loading - path),
                )
            }
            if (interactive) {
                pendingLocalNetworkAction = PendingLocalNetworkAction.ExpandTree(path)
                showDialog(Dialog.LocalNetworkPermission(forDiscovery = false))
            }
            return
        }
        _state.update { it.copy(tree = it.tree.copy(loading = it.tree.loading + path)) }
        viewModelScope.launch {
            var accessDenied = false
            try {
                val dirs = withContext(Dispatchers.IO) {
                    if (FsPath.isLocal(path) && isUnsafeLocalLoadTarget(path, allKnownRootPaths())) {
                        accessDenied = true
                        throw java.io.IOException("Access denied")
                    }
                    val loc = app.activeLocale()
                    repo.list(path).filter { it.isDir && !it.isLink }.sortedWith { a, b -> naturalCompare(a.name, b.name, loc) }
                }
                _state.update {
                    val knownRoots = allKnownRootPaths(it)
                    if (isWithinKnownRoots(path, knownRoots)) {
                        it.copy(
                            tree = it.tree.copy(children = it.tree.children + (path to dirs), loading = it.tree.loading - path),
                            directoryIndex = it.directoryIndex.withChildDirectories(path, dirs, knownRoots),
                        )
                    } else if (viaRoot && it.rootAccess) {
                        // Root tree: shown, but kept out of the address bar's autocomplete index.
                        it.copy(tree = it.tree.copy(children = it.tree.children + (path to dirs), loading = it.tree.loading - path))
                    } else {
                        it.copy(tree = it.tree.copy(expanded = it.tree.expanded - path, loading = it.tree.loading - path))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RemoteAuthException) {
                _state.update { it.copy(tree = it.tree.copy(expanded = it.tree.expanded - path, loading = it.tree.loading - path)) }
                promptAuth(e.host)
            } catch (e: Exception) {
                val blockedByLocalNet = isLocalNetworkBlockedException(path, e)
                if (blockedByLocalNet) {
                    _state.update {
                        it.copy(
                            localNetworkPermissionGranted = false,
                            tree = it.tree.copy(expanded = it.tree.expanded - path, loading = it.tree.loading - path),
                        )
                    }
                    if (interactive) {
                        pendingLocalNetworkAction = PendingLocalNetworkAction.ExpandTree(path)
                        showDialog(Dialog.LocalNetworkPermission(forDiscovery = false))
                    }
                } else {
                    _state.update {
                        if (accessDenied || !isWithinKnownRoots(path, allKnownRootPaths(it))) {
                            it.copy(tree = it.tree.copy(expanded = it.tree.expanded - path, loading = it.tree.loading - path))
                        } else {
                            it.copy(tree = it.tree.copy(children = it.tree.children + (path to emptyList()), loading = it.tree.loading - path))
                        }
                    }
                }
            }
        }
    }

    /** Alt+Shift+L: expand the tree down to the current folder and scroll the sidebar to it. */
    fun locateInTree() {
        if (!_state.value.sidebarVisible) toggleSidebar()
        revealInTree(tab.path)
        _state.update { it.copy(treeLocate = it.treeLocate + 1) }
    }

    fun collapseTree() = _state.update { it.copy(tree = it.tree.copy(expanded = emptySet())) }

    private fun revealInTree(p: String) {
        // Inside an archive, reveal the folder that contains the .zip.
        val path = FsPath.zipSplit(p)?.first ?: p
        if (FsPath.isVirtual(path) || trash.isInTrash(path)) return
        // Stop at the sidebar roots so we never list (and maybe prompt for) folders above a mount's base path.
        val rootPaths = _state.value.roots.map { it.path } +
            _state.value.network.map { it.path } +
            _state.value.mounts.map { it.path } +
            _state.value.driveAccounts.mapNotNull { it.mountPath } +
            _state.value.oneDriveAccounts.map { it.rootPath } +
            _state.value.dropboxAccounts.map { it.rootPath } +
            listOfNotNull(_state.value.pairedPhone?.path).filter { it != FsPath.PHONE_ROOT }
        if (rootPaths.none { FsPath.isWithin(it, path) }) return
        var cur = FsPath.parent(path)
        while (cur != null && cur != FsPath.SMB_ROOT) {
            if (cur !in _state.value.tree.expanded) expandTree(cur) else ensureChildren(cur)
            if (cur in rootPaths) break
            cur = FsPath.parent(cur)
        }
    }

    private fun currentPins(): List<String> = settings.pins ?: _state.value.pins

    fun togglePin(path: String) { if (path in currentPins()) unpin(path) else pin(path) }

    /** Pins all [paths] unless every one is already pinned, in which case they are all unpinned. */
    fun togglePins(paths: List<String> = markTargets()) {
        val valid = paths.filter { !FsPath.isVirtual(it) && !trash.isInTrash(it) }
        if (valid.isEmpty()) return
        if (valid.any { FsPath.isZip(it) }) { toast(str(com.droid.wayfinder.R.string.toast_archive_pin_unsupported)); return }
        val cur = currentPins()
        if (valid.all { it in cur }) {
            val next = cur.filter { it !in valid.toSet() }
            setPins(next)
            toast(if (valid.size == 1) str(com.droid.wayfinder.R.string.toast_unpinned_single, FsPath.name(valid[0])) else icuStr(com.droid.wayfinder.R.string.toast_unpinned_many_plural, valid.size))
        } else {
            val added = valid.filter { it !in cur }
            setPins(cur + added)
            toast(if (added.size == 1) str(com.droid.wayfinder.R.string.toast_pinned_single, FsPath.name(added[0])) else icuStr(com.droid.wayfinder.R.string.toast_pinned_many_plural, added.size))
        }
    }

    fun pin(path: String) {
        val cur = currentPins()
        if (path in cur || FsPath.isVirtual(path) || trash.isInTrash(path)) return
        if (FsPath.isZip(path)) { toast(str(com.droid.wayfinder.R.string.toast_archive_folders_cannot_be_pinned)); return }
        setPins(cur + path)
        toast(str(com.droid.wayfinder.R.string.toast_pinned_single, FsPath.name(path)))
    }

    fun unpin(path: String) {
        val cur = currentPins()
        if (path !in cur) return
        setPins(cur - path)
        toast(str(com.droid.wayfinder.R.string.toast_unpinned_single, FsPath.name(path)))
    }

    /** Opens a pinned folder or file from the sidebar (navigates into folders/archives, opens and reveals regular files). */
    fun openPinned(path: String, newTab: Boolean = false) {
        pendingPinOpens.incrementAndGet()
        viewModelScope.launch {
            try {
                if (FsPath.isLocalFile(path)) {
                    val localEntry = withContext(Dispatchers.IO) {
                        val f = File(path)
                        if (f.isFile) FileEntry(path = path, name = f.name, isDir = false, size = f.length(), modified = f.lastModified()) else null
                    }
                    if (localEntry != null) {
                        if (isBrowsableArchive(localEntry)) {
                            if (newTab) newTab(FsPath.zipRoot(path), activate = false) else navigate(FsPath.zipRoot(path))
                        } else {
                            val parent = FsPath.parent(path)
                            if (newTab && parent != null) {
                                newTab(parent, activate = true)
                            } else {
                                if (parent != null && tab.path != parent) navigate(parent, select = path)
                                else if (parent != null) updateTab(tab.id) { it.copy(selection = setOf(path), anchor = path, focused = path) }
                                openFile(path, displayName = localEntry.name)
                            }
                        }
                        return@launch
                    }
                    if (newTab) newTab(path, activate = false) else navigate(path)
                    return@launch
                }
                val stat = withContext(Dispatchers.IO) { runCatching { repo.fs(path).stat(path) }.getOrNull() }
                if (stat != null && !stat.isDir) {
                    val parent = FsPath.parent(path)
                    if (newTab && parent != null) {
                        newTab(parent, activate = true)
                    } else {
                        if (parent != null && tab.path != parent) navigate(parent, select = path)
                        else if (parent != null) updateTab(tab.id) { it.copy(selection = setOf(path), anchor = path, focused = path) }
                        openFile(path, displayName = stat.name)
                    }
                } else {
                    if (newTab) newTab(path, activate = false) else navigate(path)
                }
            } finally {
                pendingPinOpens.decrementAndGet()
            }
        }
    }

    fun movePin(path: String, delta: Int) {
        val l = currentPins().toMutableList()
        val i = l.indexOf(path)
        val j = i + delta
        if (i < 0 || j !in l.indices) return
        l.add(j, l.removeAt(i))
        setPins(l)
    }

    private fun setPins(l: List<String>) {
        val prev = _state.value.pins.toSet()
        settings.pins = l
        if (l.any { it !in prev }) lastDirectoryScanCompletedMs.set(-1L)
        _state.update { it.copy(pins = l) }
        syncAppShortcuts()
        syncBooklightIndex()
    }

    private fun pruneDeletedPins(deletedPaths: Collection<String>) {
        val normalizedDeleted = deletedPaths.map { FsPath.normalize(it) }
        if (normalizedDeleted.isEmpty()) return
        val cur = currentPins()
        val remaining = cur.filter { pin ->
            val normPin = FsPath.normalize(pin)
            normalizedDeleted.none { del -> FsPath.isWithin(del, normPin) }
        }
        if (remaining != cur) {
            setPins(remaining)
        }
        synchronized(visitedBooklightFiles) {
            visitedBooklightFiles.keys.removeIf { k -> normalizedDeleted.any { del -> FsPath.isWithin(del, k) } }
        }
        viewModelScope.launch(Dispatchers.IO) {
            shortcutSyncMutex.withLock {
                com.droid.wayfinder.AppShortcutSync.disablePinnedShortcutsForPaths(app, normalizedDeleted)
            }
            com.droid.wayfinder.widget.CollectionWidgetProvider.refreshAll(app)
            com.droid.wayfinder.widget.ShortcutWidgetProvider.refreshAll(app)
        }
        if (_state.value.booklightSearchEnabled) syncBooklightIndex(debounceMs = 0L)
    }

    /** Mirrors the top sidebar folder pins into Android's dynamic launcher / taskbar app shortcuts. */
    private fun syncAppShortcuts() {
        if (picker != null) return
        val snapshot = _state.value
        val pins = settings.pins ?: snapshot.pins
        val knownEntries = HashMap<String, FileEntry>()
        (snapshot.tabs + listOfNotNull(snapshot.secondary)).forEach { t ->
            t.entries.forEach { e -> knownEntries[FsPath.normalize(e.path)] = e }
            t.searchResults?.forEach { e -> knownEntries[FsPath.normalize(e.path)] = e }
        }
        snapshot.tree.children.values.flatten().forEach { e -> knownEntries[FsPath.normalize(e.path)] = e }
        val knownDriveTitles = knownEntries.values
            .filter { it.isDir && FsPath.isGdrive(it.path) }
            .associate { FsPath.normalize(it.path) to it.name }
        val rootLabels = knownDriveTitles + snapshot.rootLabels
        val primaryRoot = primary
        val trashRoot = File(primaryRoot, ".Wayfinder-Trash").path
        val gen = shortcutSyncGen.incrementAndGet()
        shortcutSyncJob?.cancel()
        shortcutSyncJob = viewModelScope.launch(Dispatchers.IO) {
            shortcutSyncMutex.withLock {
                if (shortcutSyncGen.get() != gen) return@withLock
                val maxCount = com.droid.wayfinder.AppShortcutSync.maxShortcutCount(app)
                val labels = com.droid.wayfinder.AppShortcutSync.standardLabels(app)
                val secretKey = com.droid.wayfinder.IntentGuard.token(app)
                val allowedRoots = com.droid.wayfinder.AppShortcutSync.allowedLocalStorageRoots(app, primaryRoot)
                val specs = com.droid.wayfinder.data.AppShortcuts.planShortcuts(
                    pins = pins,
                    maxCount = maxCount,
                    primaryStorageRoot = primaryRoot,
                    rootLabels = rootLabels,
                    standardLabels = labels,
                    trashRoot = trashRoot,
                    secretKey = secretKey,
                    isPinEligible = { path ->
                        when {
                            FsPath.isLocalFile(path) ->
                                com.droid.wayfinder.AppShortcutSync.isSafeLocalDirectory(app, path, trashRoot, allowedRoots)
                            FsPath.isRemote(path) -> {
                                val known = knownEntries[path]
                                if (known != null && !known.isDir) {
                                    false
                                } else if (!com.droid.wayfinder.AppShortcutSync.isValidRemotePin(app, path)) {
                                    false
                                } else if (known == null && (FsPath.isSaf(path) || FsPath.isDoc(path))) {
                                    runCatching { repo.fs(path).stat(path)?.isDir == true }.getOrDefault(false)
                                } else {
                                    true
                                }
                            }
                            else -> false
                        }
                    },
                )
                currentCoroutineContext().ensureActive()
                if (shortcutSyncGen.get() != gen) return@withLock
                val key = app.activeLocale() to specs
                val changed = lastPublishedShortcuts != key
                if (com.droid.wayfinder.AppShortcutSync.publish(app, specs, updateDynamic = changed)) {
                    lastPublishedShortcuts = key
                }
            }
        }
    }

    private fun pruneBooklightVisitedWithin(rootPath: String) {
        val normRoot = FsPath.normalize(rootPath)
        synchronized(visitedBooklightFiles) {
            visitedBooklightFiles.keys.removeIf { k -> FsPath.isWithin(normRoot, k) }
        }
    }

    /** Enables or disables Wayfinder's opt-in on-device AppSearch index shared with Booklight. */
    fun setBooklightSearchEnabled(enabled: Boolean) {
        if (picker != null || !com.droid.wayfinder.BooklightAppSearchSync.isSupported()) return
        if (enabled) {
            SharedUi.setBooklightSearchEnabled(true)
            _state.update { it.copy(booklightSearchEnabled = true) }
            syncBooklightIndex(showToast = false, debounceMs = 0L)
        } else {
            synchronized(visitedBooklightFiles) { visitedBooklightFiles.clear() }
            booklightSyncGen.incrementAndGet()
            booklightSyncImmediate.set(false)
            booklightSyncToast.set(false)
            booklightSyncJob?.cancel()
            booklightSyncJob = null
            SharedUi.setBooklightSyncActive(booklightSyncOwnerKey, false)
            val clearOwnerKey = "clear-${java.util.UUID.randomUUID()}"
            val syncing = SharedUi.setBooklightSyncActive(clearOwnerKey, true)
            SharedUi.setBooklightSearchEnabled(false)
            _state.update {
                it.copy(
                    booklightSearchEnabled = false,
                    booklightIndexedCount = 0,
                    booklightCertStatus = com.droid.wayfinder.BooklightCertStatus.NotInstalled,
                    booklightSyncing = syncing,
                )
            }
            // Run AppSearch/ledger wipe on process-scoped cleanupScope so closing the window cannot cancel it.
            val appCtx = app.applicationContext ?: app
            val clearJob = com.droid.wayfinder.BooklightAppSearchSync.enqueueDisableAndClear(appCtx) {
                SharedUi.setBooklightSyncActive(clearOwnerKey, false)
            }
            booklightClearJob?.cancel()
            booklightClearJob = viewModelScope.launch {
                try {
                    clearJob.join()
                } finally {
                    _state.update { it.copy(booklightSyncing = SharedUi.booklightStatus.value.syncing) }
                }
            }
        }
    }

    /** Rebuilds Wayfinder's Booklight AppSearch index on demand. */
    fun rebuildBooklightIndex() {
        if (picker != null || !com.droid.wayfinder.BooklightAppSearchSync.isSupported()) return
        if (!_state.value.booklightSearchEnabled) {
            SharedUi.setBooklightSearchEnabled(true)
            _state.update { it.copy(booklightSearchEnabled = true) }
        }
        syncBooklightIndex(showToast = true, debounceMs = 0L)
    }

    private fun syncBooklightIndex(showToast: Boolean = false, debounceMs: Long = 1_000L) {
        if (picker != null ||
            !com.droid.wayfinder.BooklightAppSearchSync.isSupported() ||
            !_state.value.booklightSearchEnabled ||
            !SharedUi.isCurrentApp(app)
        ) {
            return
        }
        if (debounceMs <= 0L) booklightSyncImmediate.set(true)
        if (showToast) booklightSyncToast.set(true)
        val effectiveDebounceMs = if (booklightSyncImmediate.get()) 0L else debounceMs
        val effectiveShowToast = booklightSyncToast.get()
        val gen = booklightSyncGen.incrementAndGet()
        booklightSyncJob?.cancel()
        val syncingNow = SharedUi.setBooklightSyncActive(booklightSyncOwnerKey, effectiveDebounceMs <= 0L)
        _state.update { it.copy(booklightSyncing = syncingNow) }
        booklightSyncJob = viewModelScope.launch {
            var markedSyncing = effectiveDebounceMs <= 0L
            try {
                if (effectiveDebounceMs > 0L) {
                    withContext(Dispatchers.Default) { delay(effectiveDebounceMs) }
                    if (booklightSyncGen.get() != gen || !_state.value.booklightSearchEnabled) return@launch
                    markedSyncing = true
                    val activeSyncing = SharedUi.setBooklightSyncActive(booklightSyncOwnerKey, true)
                    _state.update { it.copy(booklightSyncing = activeSyncing) }
                }
                val snapshot = _state.value
                val primaryRoot = primary
                val trashRoot = File(primaryRoot, ".Wayfinder-Trash").path
                val pins = settings.pins ?: snapshot.pins
                val cachedRecents = recentsCache?.second.orEmpty()
                val tabEntries = buildList {
                    (snapshot.tabs + listOfNotNull(snapshot.secondary)).forEach { t ->
                        addAll(t.entries)
                        t.searchResults?.let(::addAll)
                    }
                    snapshot.tree.children.values.forEach(::addAll)
                    synchronized(visitedBooklightFiles) {
                        addAll(visitedBooklightFiles.values)
                    }
                }
                val (ok, count, certStatus) = withContext(Dispatchers.IO) {
                    val ioCtx = kotlin.coroutines.coroutineContext
                    val allowedRoots = buildList {
                        addAll(com.droid.wayfinder.AppShortcutSync.allowedLocalStorageRoots(app, primaryRoot))
                        snapshot.roots.map { it.path }
                            .filter { FsPath.isLocalFile(it) && !com.droid.wayfinder.MainActivity.isPrivateAppPath(app, it) }
                            .forEach(::add)
                    }.distinct()
                    val scannedFiles = if (cachedRecents.isNotEmpty()) {
                        cachedRecents
                    } else {
                        val privateDirs = RecentFiles.privateAppDirs(app)
                        RecentFiles.scan(
                            roots = allowedRoots,
                            since = 0L,
                            limit = 150,
                            maxDirs = 400,
                            perCategory = true,
                            privateDirs = privateDirs,
                            skip = { f -> trash.isInTrash(f.path) },
                            isActive = { ioCtx.isActive && booklightSyncGen.get() == gen },
                        )
                    }
                    val mergedFiles = LinkedHashMap<String, FileEntry>()
                    for (e in scannedFiles) mergedFiles[FsPath.normalize(e.path)] = e
                    for (e in tabEntries) mergedFiles[FsPath.normalize(e.path)] = e

                    val vis = snapshot.sidebarVisibility
                    val activeOneDriveIds = oneDriveStore.accounts().mapTo(HashSet()) { it.accountId }
                    val activeDropboxIds = dropboxStore.accounts().mapTo(HashSet()) { it.accountId }
                    val activeDriveEmails = snapshot.driveAccounts
                        .filter { it.isMounted }
                        .mapTo(HashSet()) { it.email.lowercase(java.util.Locale.ROOT) }
                    val activeDriveMountPaths = snapshot.driveAccounts
                        .filter { it.isMounted }
                        .mapNotNull { it.mountPath?.let(FsPath::normalize) }
                    val activeSafRoots = settings.safMounts.map { FsPath.normalize(it.path) }
                    val activeMountedServerKeys = servers.saved()
                        .filter { it.mounted }
                        .mapTo(HashSet()) { it.key }
                    val activeDocMounts = (
                        snapshot.mounts.map { it.path } +
                            listOfNotNull(
                                snapshot.linuxRootPath,
                                snapshot.pairedPhone?.takeIf { it.isMounted }?.path,
                            )
                        ).filter { FsPath.isDoc(it) }.map(FsPath::normalize)

                    val localExclusionFilter = com.droid.wayfinder.BooklightAppSearchSync.createLocalExclusionFilter(
                        context = app,
                        allowedRoots = allowedRoots,
                        trashRoot = trashRoot,
                    )
                    val unifiedExclusionFilter: (String) -> Boolean = filter@{ rawPath ->
                        val norm = FsPath.normalize(rawPath)
                        if (FsPath.isLocalFile(norm)) {
                            if (!vis.linuxFiles && GooglebookEcosystem.isLinuxLocation(norm, linuxRootPath = snapshot.linuxRootPath)) {
                                return@filter true
                            }
                            return@filter localExclusionFilter(norm)
                        }
                        if (!FsPath.isRemote(norm)) return@filter true
                        when {
                            FsPath.isGdrive(norm) -> {
                                if (!vis.googleDrive) return@filter true
                                val email = norm.removePrefix("${RemoteUri.GDRIVE_SCHEME}://").substringBefore('/').lowercase(java.util.Locale.ROOT)
                                email.isBlank() || email !in activeDriveEmails
                            }
                            FsPath.isOneDrive(norm) -> {
                                if (!vis.oneDrive) return@filter true
                                val accountId = norm.removePrefix("${RemoteUri.ONEDRIVE_SCHEME}://").substringBefore('/')
                                accountId.isBlank() || accountId !in activeOneDriveIds
                            }
                            FsPath.isDropbox(norm) -> {
                                if (!vis.dropbox) return@filter true
                                val accountId = norm.removePrefix("${RemoteUri.DROPBOX_SCHEME}://").substringBefore('/')
                                accountId.isBlank() || accountId !in activeDropboxIds
                            }
                            FsPath.isSaf(norm) -> {
                                val isDriveSaf = activeDriveMountPaths.any { FsPath.isWithin(it, norm) }
                                if (isDriveSaf) {
                                    if (!vis.googleDrive) return@filter true
                                } else if (!vis.networkAndCloud) {
                                    return@filter true
                                }
                                activeSafRoots.none { FsPath.isWithin(it, norm) }
                            }
                            FsPath.isDoc(norm) -> {
                                val auth = norm.removePrefix("${RemoteUri.DOC_SCHEME}://").substringBefore('/')
                                when {
                                    GooglebookEcosystem.isLinuxAuthority(auth) ->
                                        !vis.linuxFiles || activeDocMounts.none { FsPath.isWithin(it, norm) }
                                    com.droid.wayfinder.data.SystemDocumentsBridge.isPhonePath(norm) ->
                                        !vis.phone || activeDocMounts.none { FsPath.isWithin(it, norm) }
                                    activeDriveMountPaths.any { FsPath.isWithin(it, norm) } ->
                                        !vis.googleDrive
                                    else ->
                                        !vis.networkAndCloud || activeDocMounts.none { FsPath.isWithin(it, norm) }
                                }
                            }
                            RemoteUri.protocolOf(norm) != null -> {
                                if (!vis.networkAndCloud) return@filter true
                                val credKey = RemoteUri.credKeyOf(norm)
                                credKey == null || credKey !in activeMountedServerKeys
                            }
                            else -> true
                        }
                    }

                    val labels = com.droid.wayfinder.AppShortcutSync.standardLabels(app)
                    val launchSecret = com.droid.wayfinder.BooklightAppSearchSync.getOrCreateLaunchSecretIfEnabled(app)
                        ?: return@withContext Triple(false, 0, com.droid.wayfinder.BooklightCertStatus.NotInstalled)
                    val docs = com.droid.wayfinder.data.BooklightAppSearch.planDocuments(
                        primaryStorageRoot = primaryRoot,
                        rootLabels = snapshot.rootLabels,
                        standardLabels = labels,
                        pins = pins,
                        marks = snapshot.marks,
                        directoryIndex = snapshot.directoryIndex,
                        knownFiles = mergedFiles.values,
                        includeHidden = false,
                        trashRoot = trashRoot,
                        secretKey = launchSecret,
                        isPathExcluded = unifiedExclusionFilter,
                    )
                    if (!ioCtx.isActive || booklightSyncGen.get() != gen) {
                        return@withContext Triple(false, snapshot.booklightIndexedCount, snapshot.booklightCertStatus)
                    }
                    val (publishedOk, status) = com.droid.wayfinder.BooklightAppSearchSync.publishDocuments(
                        context = app,
                        documents = docs,
                        launchSecret = launchSecret,
                    )
                    Triple(publishedOk, if (publishedOk) docs.size else 0, status)
                }
                if (booklightSyncGen.get() == gen && _state.value.booklightSearchEnabled) {
                    if (ok) {
                        _state.update {
                            it.copy(
                                booklightIndexedCount = count,
                                booklightCertStatus = certStatus,
                            )
                        }
                        SharedUi.updateBooklightStatus {
                            it.copy(indexedCount = count, certStatus = certStatus)
                        }
                        if (effectiveShowToast) {
                            toast(app.icuString(com.droid.wayfinder.R.string.toast_booklight_index_updated_plural, count))
                        }
                    } else if (certStatus == com.droid.wayfinder.BooklightCertStatus.UntrustedSigner) {
                        _state.update {
                            it.copy(
                                booklightIndexedCount = 0,
                                booklightCertStatus = certStatus,
                            )
                        }
                        SharedUi.updateBooklightStatus {
                            it.copy(indexedCount = 0, certStatus = certStatus)
                        }
                    } else {
                        _state.update { it.copy(booklightCertStatus = certStatus) }
                        SharedUi.updateBooklightStatus { it.copy(certStatus = certStatus) }
                        if (effectiveShowToast) {
                            toast(str(com.droid.wayfinder.R.string.toast_booklight_index_failed))
                        }
                    }
                }
            } finally {
                if (booklightSyncGen.get() == gen) {
                    booklightSyncImmediate.set(false)
                    booklightSyncToast.set(false)
                    if (markedSyncing) {
                        val stillSyncing = SharedUi.setBooklightSyncActive(booklightSyncOwnerKey, false)
                        _state.update { it.copy(booklightSyncing = stillSyncing) }
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- operations

    private fun <T> launchOp(
        title: String,
        work: suspend (report: (Progress) -> Unit) -> T,
        onPasswordRequired: ((ZipPasswordRequiredException) -> Unit)? = null,
        involvedPaths: Collection<String> = emptyList(),
        after: (T) -> Unit = {},
    ) {
        val id = ++opSeq
        _state.update { it.copy(ops = it.ops + OpStatus(id, Progress(title))) }
        opJobs[id] = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    com.droid.wayfinder.data.CacheJanitor.pruneIfDue(app.cacheDir)
                    work { p -> _state.update { s -> s.copy(ops = s.ops.map { if (it.id == id) it.copy(progress = p.copy(title = title)) else it }) } }
                }
                after(result)
            } catch (e: CancellationException) {
                toast(str(com.droid.wayfinder.R.string.toast_cancelled))
            } catch (e: ZipPasswordRequiredException) {
                if (e.wrongPassword) repo.zip.clearPassword(e.archivePath, e.targetInnerPath)
                if (onPasswordRequired != null) onPasswordRequired(e)
                else toast(e.message ?: str(com.droid.wayfinder.R.string.toast_op_failed, title))
            } catch (e: Throwable) {
                val blockedRemotePath = blockedRemoteOperationPath(e, involvedPaths)
                if (blockedRemotePath != null) {
                    _state.update { it.copy(localNetworkPermissionGranted = false) }
                    val blockedRoot = RemoteUri.rootOf(blockedRemotePath)
                    val sNow = _state.value
                    val visibleOnServer = listOfNotNull(sNow.active, sNow.secondary).any { visTab ->
                        blockedRoot != null && RemoteUri.rootOf(visTab.path) == blockedRoot
                    }
                    if (!visibleOnServer) {
                        showDialog(Dialog.LocalNetworkPermission(forDiscovery = false))
                    } else {
                        toast(str(com.droid.wayfinder.R.string.local_network_tab_body))
                    }
                } else {
                    toast(e.message ?: str(com.droid.wayfinder.R.string.toast_op_failed, title))
                }
            } finally {
                opJobs.remove(id)
                _state.update { s -> s.copy(ops = s.ops.filter { it.id != id }) }
                refreshAll()
            }
        }
    }

    fun cancelOp(id: Long) { opJobs[id]?.cancel() }

    private fun selectionPaths(): List<String> = tab.selectedEntries(hidden).map { it.path }

    fun copy() = clip(false)
    fun cut() = clip(true)

    private fun cancelPendingSystemClipboardSync() {
        systemClipboardGen.incrementAndGet()
        systemClipboardJob?.cancel()
        systemClipboardJob = null
    }

    fun copyEntry(entry: FileEntry) {
        if (FsPath.isVirtual(entry.path) || entry.isServer || entry.isShare) return
        _state.update { it.copy(clipboard = Clipboard(listOf(entry.path), cut = false)) }
        toast(icuStr(com.droid.wayfinder.R.string.toast_clipboard_copy_plural, 1))
        if (com.droid.wayfinder.data.ImageClipboard.isClipboardImage(entry)) {
            syncImagesToSystemClipboard(listOf(entry))
        } else {
            cancelPendingSystemClipboardSync()
        }
    }

    private fun clip(cut: Boolean) {
        val selected = tab.selectedEntries(hidden).filter { !FsPath.isVirtual(it.path) }
        val p = selected.map { it.path }
        if (p.isEmpty()) return
        if (cut && p.any { FsPath.isZip(it) }) { toast(str(com.droid.wayfinder.R.string.toast_archive_copy_only)); return }
        if (cut && p.any { trash.isInTrash(it) }) return
        _state.update { it.copy(clipboard = Clipboard(p, cut)) }
        toast(if (cut) icuStr(com.droid.wayfinder.R.string.toast_clipboard_cut_plural, p.size) else icuStr(com.droid.wayfinder.R.string.toast_clipboard_copy_plural, p.size))
        if (!cut && com.droid.wayfinder.data.ImageClipboard.areAllClipboardImages(selected)) {
            syncImagesToSystemClipboard(selected)
        } else {
            cancelPendingSystemClipboardSync()
        }
    }

    private class ClipboardStagingBatch(
        val maxFiles: Int = CLIPBOARD_STAGING_MAX_FILES,
        val maxBytes: Long = clipboardStagingMaxBytesOverride ?: CLIPBOARD_STAGING_MAX_BYTES,
    ) {
        private val stagedSizes = LinkedHashMap<String, Long>()
        val protectedNames: Set<String> get() = stagedSizes.keys
        var totalBytes: Long = 0L
            private set

        fun remainingBytes(name: String): Long {
            if (name in stagedSizes) return REMOTE_THUMB_MAX_IMAGE_BYTES
            if (stagedSizes.size >= maxFiles) return 0L
            return (maxBytes - totalBytes).coerceAtLeast(0L)
        }

        fun record(name: String, sizeBytes: Long) {
            val clamped = sizeBytes.coerceAtLeast(0L)
            val prev = stagedSizes.put(name, clamped)
            if (prev != null) {
                totalBytes = (totalBytes - prev + clamped).coerceAtLeast(0L)
            } else {
                totalBytes += clamped
            }
        }
    }

    private fun clipboardLabelFor(entries: List<FileEntry>): String =
        if (entries.size == 1) {
            entries[0].name.ifBlank { str(com.droid.wayfinder.R.string.drag_single_file_fallback) }
        } else {
            icuStr(com.droid.wayfinder.R.string.drag_items_count_plural, entries.size)
        }

    private fun publishPrimaryClip(cm: android.content.ClipboardManager, clip: android.content.ClipData) {
        val override = clipboardSetterOverride
        if (override != null) override(cm, clip) else cm.setPrimaryClip(clip)
    }

    /**
     * Copies [entries] to Android's system [android.content.ClipboardManager] off the main thread
     * so images copied in Wayfinder can be pasted directly into Chrome, Google Docs, Gmail, Keep,
     * and the Googlebook clipboard history (`Search+V`), matching system Files on Googlebook.
     */
    private fun syncImagesToSystemClipboard(entries: List<FileEntry>) {
        val capped = if (entries.size > com.droid.wayfinder.data.ImageClipboard.MAX_CLIPBOARD_IMAGES) {
            entries.subList(0, com.droid.wayfinder.data.ImageClipboard.MAX_CLIPBOARD_IMAGES)
        } else {
            entries
        }
        val gen = systemClipboardGen.incrementAndGet()
        systemClipboardJob?.cancel()
        pendingSystemClipboardSyncs.incrementAndGet()
        systemClipboardJob = viewModelScope.launch {
            try {
                val cm = app.getSystemService(android.content.ClipboardManager::class.java) ?: return@launch
                val initialClipSnapshot = snapshotClipboard(runCatching { cm.primaryClipDescription }.getOrNull())
                val stagingBatch = ClipboardStagingBatch()

                val resolved = withContext(Dispatchers.IO) {
                    val ioPerms = runCatching { app.contentResolver.persistedUriPermissions }.getOrDefault(emptyList())
                    val out = ArrayList<Pair<FileEntry, com.droid.wayfinder.data.ResolvedClipboardImage>>(capped.size)
                    for (entry in capped) {
                        currentCoroutineContext().ensureActive()
                        resolveClipboardImageItem(entry, ioPerms, stagingBatch)?.let { out += entry to it }
                    }
                    if (stagingBatch.protectedNames.isNotEmpty()) {
                        pruneClipboardStaging(stagingBatch.protectedNames)
                    }
                    out
                }
                if (gen != systemClipboardGen.get() || resolved.isEmpty()) return@launch
                if (hasExternalClipboardChanged(
                        initial = initialClipSnapshot,
                        currentDesc = runCatching { cm.primaryClipDescription }.getOrNull(),
                    )
                ) {
                    return@launch
                }
                val label = clipboardLabelFor(resolved.map { it.first })
                val primaryClip = com.droid.wayfinder.data.ImageClipboard.buildImageClipData(
                    label = label,
                    items = resolved.map { it.second },
                    useFallbackUris = false,
                ) ?: return@launch
                try {
                    publishPrimaryClip(cm, primaryClip)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: SecurityException) {
                    val hydrated = withContext(Dispatchers.IO) {
                        val out = ArrayList<Pair<FileEntry, com.droid.wayfinder.data.ResolvedClipboardImage>>(resolved.size)
                        for ((srcEntry, item) in resolved) {
                            currentCoroutineContext().ensureActive()
                            val fpUri = item.fallbackFileProviderUri
                                ?: stageImageToClipboardCache(srcEntry, stagingBatch)
                            if (fpUri != null) {
                                out += srcEntry to item.copy(fallbackFileProviderUri = fpUri)
                            }
                        }
                        if (stagingBatch.protectedNames.isNotEmpty()) {
                            pruneClipboardStaging(stagingBatch.protectedNames)
                        }
                        out
                    }
                    if (gen != systemClipboardGen.get() || hydrated.isEmpty()) return@launch
                    if (hasExternalClipboardChanged(
                            initial = initialClipSnapshot,
                            currentDesc = runCatching { cm.primaryClipDescription }.getOrNull(),
                        )
                    ) {
                        return@launch
                    }
                    val fallbackLabel = clipboardLabelFor(hydrated.map { it.first })
                    val fallbackClip = com.droid.wayfinder.data.ImageClipboard.buildImageClipData(
                        label = fallbackLabel,
                        items = hydrated.map { it.second },
                        useFallbackUris = true,
                    )
                    if (fallbackClip != null) {
                        try {
                            publishPrimaryClip(cm, fallbackClip)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            // Best-effort system clipboard sync; internal Wayfinder copy already succeeded.
                        }
                    }
                } catch (_: Exception) {
                    // Best-effort system clipboard sync; internal Wayfinder copy already succeeded.
                }
            } finally {
                pendingSystemClipboardSyncs.decrementAndGet()
            }
        }
    }

    private suspend fun resolveClipboardImageItem(
        entry: FileEntry,
        cachedPerms: List<android.content.UriPermission>,
        stagingBatch: ClipboardStagingBatch,
    ): com.droid.wayfinder.data.ResolvedClipboardImage? {
        if (!com.droid.wayfinder.data.ImageClipboard.isClipboardImage(entry)) return null
        val path = entry.path
        var primaryUri: Uri? = null
        var fallbackFpUri: Uri? = null

        when {
            FsPath.isLocalFile(path) -> {
                if (needsRoot(path)) return null
                if (!isSafeLocalRegularFile(entry)) return null
                if (FileRepository.localTestOverride == null && File(path).length() <= 0L) return null
                val inTrash = trash.isInTrash(path) || LocalUriResolver.isTrashPath(path)
                if (!inTrash) {
                    val preferred = LocalUriResolver.resolvePreferredLocalUri(
                        ctx = app,
                        path = path,
                        primaryStorageRoot = primary,
                        allowScan = false,
                        cachedPerms = cachedPerms,
                    )
                    val directFp = if (isDirectlyServableByFileProvider(path)) {
                        runCatching {
                            androidx.core.content.FileProvider.getUriForFile(
                                app,
                                "${app.packageName}.fileprovider",
                                File(path).canonicalFile,
                            )
                        }.getOrNull()
                    } else {
                        null
                    }
                    fallbackFpUri = directFp ?: if (preferred == null) {
                        stageImageToClipboardCache(entry, stagingBatch)
                    } else {
                        null
                    }
                    primaryUri = preferred ?: fallbackFpUri
                } else {
                    // Stage trashed image copies into read-only cache rather than exposing trash directory paths.
                    fallbackFpUri = stageImageToClipboardCache(entry, stagingBatch)
                    primaryUri = fallbackFpUri
                }
            }
            FsPath.isZip(path) -> {
                if (entry.isEncrypted || repo.zip.needsPassword(path)) return null
                val outerArchive = FsPath.zipSplit(path)?.first ?: return null
                if (FsPath.isLocal(outerArchive) && !isSafeLocalArchiveEntry(entry)) return null
                if (entry.size > REMOTE_THUMB_MAX_IMAGE_BYTES) return null
                fallbackFpUri = stageImageToClipboardCache(entry, stagingBatch)
                primaryUri = fallbackFpUri
            }
            FsPath.isSaf(path) || FsPath.isDoc(path) -> {
                if (entry.size > REMOTE_THUMB_MAX_IMAGE_BYTES) return null
                val docUri = if (FsPath.isSaf(path)) {
                    saf.documentUriOf(path)
                } else {
                    com.droid.wayfinder.data.SystemDocumentsBridge.toDocumentsContractUri(
                        path = path,
                        tree = false,
                        safMounts = safMounts,
                        primaryStorageRoot = primary,
                    )
                }
                val grantableDocUri = docUri?.takeIf { hasSelfReadUriGrant(app, it) }
                fallbackFpUri = if (grantableDocUri == null) stageImageToClipboardCache(entry, stagingBatch) else null
                primaryUri = grantableDocUri ?: fallbackFpUri
            }
            FsPath.isRemote(path) && !FsPath.isPhone(path) -> {
                if (LocalNetworkAccess.requiresPermissionForServerPath(path) && !LocalNetworkAccess.hasPermission(app)) return null
                if (entry.size > REMOTE_THUMB_MAX_IMAGE_BYTES) return null
                fallbackFpUri = stageImageToClipboardCache(entry, stagingBatch)
                primaryUri = fallbackFpUri
            }
        }

        val resolvedUri = primaryUri ?: return null
        val queriedMime = runCatching { app.contentResolver.getType(resolvedUri) }.getOrNull()
        val mime = com.droid.wayfinder.data.ImageClipboard.imageMimeTypeForName(entry.name, queriedMime) ?: return null
        return com.droid.wayfinder.data.ResolvedClipboardImage(
            uri = resolvedUri,
            mimeType = mime,
            fallbackFileProviderUri = fallbackFpUri,
        )
    }

    private suspend fun stageImageToClipboardCache(
        entry: FileEntry,
        stagingBatch: ClipboardStagingBatch,
    ): Uri? {
        if (!com.droid.wayfinder.data.ImageClipboard.isClipboardImage(entry)) return null
        if (FsPath.isLocalFile(entry.path) && !isSafeLocalRegularFile(entry)) return null
        if (FsPath.isZip(entry.path)) {
            if (entry.isEncrypted || repo.zip.needsPassword(entry.path)) return null
            val outer = FsPath.zipSplit(entry.path)?.first ?: return null
            if (FsPath.isLocal(outer) && !isSafeLocalArchiveEntry(entry)) return null
        }
        val dir = File(app.cacheDir, "remote-open/clipboard").apply { mkdirs() }
        val safeLeaf = com.droid.wayfinder.data.ImageClipboard.sanitizeStagingName(entry.name)
        val key = cacheKeyFor("${entry.path}|${entry.size}|${entry.modified}")
        val inTrash = trash.isInTrash(entry.path) || LocalUriResolver.isTrashPath(entry.path)
        val prefix = if (inTrash) "trash-" else ""
        val target = File(dir, "$prefix$key-$safeLeaf")
        if (FileInfo.isSymlink(target.path)) return null
        val remaining = stagingBatch.remainingBytes(target.name)
        val maxItemBytes = minOf(REMOTE_THUMB_MAX_IMAGE_BYTES, remaining)
        if (maxItemBytes <= 0L) return null
        if (!target.isFile || target.length() == 0L) {
            if (entry.size > 0L && entry.size > maxItemBytes) return null
            val tmp = runCatching { File.createTempFile(".clip-", ".part", dir) }.getOrNull() ?: return null
            val copied = try {
                repo.fs(entry.path).openInput(entry.path).use { inp ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = inp.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > maxItemBytes) return@use false
                            out.write(buf, 0, n)
                        }
                        total > 0L
                    }
                }
            } catch (ce: CancellationException) {
                tmp.delete()
                throw ce
            } catch (_: Throwable) {
                false
            }
            if (!copied || !tmp.renameTo(target)) {
                tmp.delete()
                return null
            }
            val finalLen = target.length().coerceAtLeast(0L)
            if (finalLen <= 0L) {
                runCatching { target.delete() }
                return null
            }
            stagingBatch.record(target.name, finalLen)
        } else {
            val existingLen = target.length().coerceAtLeast(0L)
            if (existingLen > maxItemBytes) return null
            runCatching { target.setLastModified(System.currentTimeMillis()) }
            stagingBatch.record(target.name, existingLen)
        }
        stagedClipboardSources[target.name] = entry.path
        return runCatching {
            androidx.core.content.FileProvider.getUriForFile(
                app,
                "${app.packageName}.fileprovider",
                target.canonicalFile,
            )
        }.getOrNull()
    }

    private fun pruneClipboardStaging(protectedNames: Set<String>) {
        val dir = File(app.cacheDir, "remote-open/clipboard")
        if (!dir.isDirectory) return
        val maxBytes = clipboardStagingMaxBytesOverride ?: CLIPBOARD_STAGING_MAX_BYTES
        val surviving = pruneClipboardStagingDir(dir, protectedNames, maxBytes = maxBytes) ?: return
        stagedClipboardSources.keys.retainAll(surviving)
    }

    private fun pruneStagedClipboardFilesForDeletedPaths(deletedPaths: Collection<String>) {
        if (deletedPaths.isEmpty() || stagedClipboardSources.isEmpty()) return
        val normalizedDeleted = deletedPaths.map { FsPath.normalize(it) }.distinct()
        val dir = File(app.cacheDir, "remote-open/clipboard")
        val it = stagedClipboardSources.entries.iterator()
        while (it.hasNext()) {
            val (fileName, sourcePath) = it.next()
            val normSource = FsPath.normalize(sourcePath)
            val outerSource = FsPath.zipSplit(sourcePath)?.first?.let { FsPath.normalize(it) }
            val matches = normalizedDeleted.any { del ->
                normSource == del ||
                    FsPath.isWithin(del, normSource) ||
                    (outerSource != null && (outerSource == del || FsPath.isWithin(del, outerSource)))
            }
            if (matches) {
                if (dir.isDirectory) runCatching { File(dir, fileName).delete() }
                it.remove()
            }
        }
    }

    private fun pruneStagedClipboardFilesForTrash() {
        val dir = File(app.cacheDir, "remote-open/clipboard")
        val it = stagedClipboardSources.entries.iterator()
        while (it.hasNext()) {
            val (fileName, sourcePath) = it.next()
            if (fileName.startsWith("trash-") || trash.isInTrash(sourcePath) || LocalUriResolver.isTrashPath(sourcePath)) {
                if (dir.isDirectory) runCatching { File(dir, fileName).delete() }
                it.remove()
            }
        }
        if (dir.isDirectory) {
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("trash-")) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    fun paste() {
        val c = _state.value.clipboard ?: return
        val dest = if (tab.path == FsPath.PHONE_ROOT) {
            quickShareDir().absolutePath
        } else tab.path
        if (FsPath.isReadOnly(dest) || trash.isInTrash(dest)) { toast(if (FsPath.isZip(dest)) str(com.droid.wayfinder.R.string.toast_archives_read_only) else str(com.droid.wayfinder.R.string.toast_cannot_paste_here)); return }
        if (isLexicalUnsafeLocalMutationTarget(dest)) { toast(str(com.droid.wayfinder.R.string.toast_cannot_copy_here)); return }
        transferWithPrompt(c.paths, dest, move = c.cut)
    }

    fun dropOn(targetDir: String, paths: List<String>, copy: Boolean) {
        // Dropping onto Starred or a color tag marks the items instead of moving them.
        if (targetDir == FsPath.STARRED_ROOT) {
            val markable = paths.filter { !FsPath.isVirtual(it) && !trash.isInTrash(it) }
            if (markable.isEmpty()) return
            SharedUi.updateMarks { m -> m.copy(starred = m.starred + markable) }
            toast(str(com.droid.wayfinder.R.string.toast_added_to_starred)); return
        }
        FsPath.tagOf(targetDir)?.let { t ->
            val markable = paths.filter { !FsPath.isVirtual(it) && !trash.isInTrash(it) }
            if (markable.isEmpty()) return
            SharedUi.updateMarks { m -> m.copy(tags = m.tags + markable.associateWith { p -> m.tagsOf(p) + t }) }
            toast(str(com.droid.wayfinder.R.string.toast_tagged_color, str(t.labelRes()))); return
        }
        if (targetDir == FsPath.TRASH_ROOT) {
            if (paths.any(::needsRoot)) toast(str(com.droid.wayfinder.R.string.toast_root_no_trash))
            val local = paths.filter { !FsPath.isRemote(it) && !trash.isInTrash(it) && !needsRoot(it) }
            if (local.isNotEmpty()) moveToTrash(local)
            return
        }
        val dest = if (targetDir == FsPath.PHONE_ROOT) {
            quickShareDir().absolutePath
        } else targetDir
        if (isLexicalUnsafeLocalMutationTarget(dest)) { toast(str(com.droid.wayfinder.R.string.toast_cannot_copy_here)); return }
        val real = paths.filter { p -> FsPath.parent(p) != dest && !FsPath.isWithin(p, dest) }
        if (FsPath.isZip(dest)) { toast(str(com.droid.wayfinder.R.string.toast_archives_read_only)); return }
        if (real.isEmpty() || FsPath.isVirtual(dest) || trash.isInTrash(dest)) return
        // Items dragged out of an archive or Trash are always copied so slots/archives stay intact.
        val move = !copy && real.none { FsPath.isZip(it) || trash.isInTrash(it) }
        if (needsRoot(dest) || real.any(::needsRoot)) showDialog(Dialog.RootTransfer(real, dest, move)) else transferWithPrompt(real, dest, move)
    }

    fun confirmRootTransfer(d: Dialog.RootTransfer) {
        dismissDialog()
        transferWithPrompt(d.sources, d.dest, d.move)
    }

    private fun transferWithPrompt(sources: List<String>, dest: String, move: Boolean) {
        viewModelScope.launch {
            val unsafeDest = withContext(Dispatchers.IO) {
                FsPath.isLocal(dest) && isUnsafeLocalMutationTarget(dest, allKnownRootPaths())
            }
            if (unsafeDest) {
                toast(str(com.droid.wayfinder.R.string.toast_cannot_copy_here))
                return@launch
            }
            val names = withContext(Dispatchers.IO) {
                try { ops.conflicts(sources.filter { FsPath.parent(it) != dest }, dest) } catch (_: Exception) { emptyList() }
            }
            if (names.isEmpty()) runTransfer(sources, dest, move, Conflict.KeepBoth)
            else showDialog(Dialog.ConflictPrompt(sources, dest, move, names))
        }
    }

    fun resolveConflict(d: Dialog.ConflictPrompt, how: Conflict) {
        dismissDialog()
        runTransfer(d.sources, d.dest, d.move, how)
    }

    private fun runTransfer(sources: List<String>, dest: String, move: Boolean, how: Conflict) {
        launchOp(
            title = if (move) str(com.droid.wayfinder.R.string.op_moving) else str(com.droid.wayfinder.R.string.op_copying),
            work = { report ->
                val knownRoots = allKnownRootPaths()
                if (FsPath.isLocal(dest) && isUnsafeLocalMutationTarget(dest, knownRoots)) {
                    throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_cannot_copy_here))
                }
                for (src in sources) {
                    if (FsPath.isLocal(src) &&
                        (isUnsafeLocalLoadTarget(src, knownRoots) || (move && isUnsafeLocalMutationTarget(src, knownRoots)))
                    ) {
                        throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_cannot_copy_here))
                    }
                    if (FsPath.isZip(src) && repo.zip.needsPassword(src)) {
                        val split = FsPath.zipSplit(src)
                        throw ZipPasswordRequiredException(
                            archivePath = split?.first ?: src,
                            wrongPassword = false,
                            targetInnerPath = repo.zip.firstLockedInnerPath(src) ?: split?.second?.ifEmpty { null },
                        )
                    }
                }
                ops.transfer(sources, dest, move, how, report)
            },
            onPasswordRequired = { e ->
                promptZipPassword(
                    archivePath = e.archivePath,
                    targetInnerPath = e.targetInnerPath,
                    error = zipPasswordErrorMessage(e),
                ) { runTransfer(sources, dest, move, how) }
            },
            involvedPaths = sources + dest,
        ) { res ->
            if (res.isNotEmpty()) {
                record(if (move) Undo.Moves(res) else Undo.Created(res.map { it.target }))
                if (move) remapMarks(res.map { it.source to it.target })
                if (move) _state.update { s ->
                    val rootsNow = allKnownRootPaths(s)
                    s.copy(
                        clipboard = null,
                        directoryIndex = res.fold(s.directoryIndex) { idx, r -> idx.renamed(r.source, r.target, rootsNow) },
                    )
                }
                // Select the results in whichever visible pane shows the destination (e.g. the other pane after F5/F6).
                val s = _state.value
                val target = listOfNotNull(s.active, s.otherPane).firstOrNull { it.path == dest } ?: s.active
                updateTab(target.id) { it.copy(selection = res.map { r -> r.target }.toSet()) }
                scanLocalMediaPaths(
                    buildList {
                        for (r in res) {
                            if (FsPath.isLocalFile(r.target)) add(r.target)
                            if (move && FsPath.isLocalFile(r.source)) add(r.source)
                        }
                    },
                )
            }
        }
    }

    /**
     * Triggers an asynchronous, non-blocking MediaStore scan for affected local file/directory paths
     * so external MediaStore observers (including Android desktop Launcher3's `HomeScreenFilesProvider`)
     * stay immediately in sync when Wayfinder moves, copies, trashes, deletes, or restores items.
     */
    private fun scanLocalMediaPaths(paths: Collection<String>) {
        com.droid.wayfinder.data.OutboundDragResolver.invalidateCache()
        if (Build.FINGERPRINT == "robolectric") return
        val local = paths.filter { FsPath.isLocalFile(it) }.distinct()
        if (local.isEmpty()) return
        runCatching {
            MediaScannerConnection.scanFile(app, local.toTypedArray(), null, null)
        }
    }

    fun requestDelete(permanent: Boolean = false) {
        val paths = selectionPaths()
        if (paths.isEmpty()) return
        if (paths.any { FsPath.isZip(it) }) { toast(str(com.droid.wayfinder.R.string.toast_archives_read_only)); return }
        val p = tab.path
        // Network and provider items can't go to the local Trash.
        val mustBePermanent = permanent || FsPath.isRemote(p) || paths.any { FsPath.isRemote(it) } || trash.isInTrash(p) || paths.any { trash.isInTrash(it) }
        // Root items can't either; anything else selected with them still does.
        val (root, others) = paths.partition(::needsRoot)
        if (!mustBePermanent && others.isNotEmpty()) moveToTrash(others)
        if (mustBePermanent) showDialog(Dialog.Delete(paths, root = root.isNotEmpty()))
        else if (root.isNotEmpty()) showDialog(Dialog.Delete(root, root = true))
    }

    private fun moveToTrash(paths: List<String>) {
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_moving_to_trash),
            work = { _ ->
                val knownRoots = allKnownRootPaths()
                for (p in paths) {
                    if (isUnsafeLocalDeleteOrTrashTarget(p, knownRoots) ||
                        trash.isInTrash(p)
                    ) {
                        throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
                    }
                }
                val res = trash.moveToTrash(paths)
                pruneStagedClipboardFilesForDeletedPaths(paths)
                res
            },
            involvedPaths = paths,
        ) { res ->
            record(Undo.TrashOp(res))
            paths.forEach(::pruneBooklightVisitedWithin)
            res.forEach { pruneBooklightVisitedWithin(it.original) }
            _state.update { s ->
                s.copy(directoryIndex = paths.fold(s.directoryIndex) { idx, p -> idx.removedWithin(p) })
            }
            scanLocalMediaPaths(res.map { it.original })
            toast(
                if (res.size == 1) str(com.droid.wayfinder.R.string.toast_moved_single_to_trash, FsPath.name(res[0].original))
                else icuStr(com.droid.wayfinder.R.string.toast_moved_many_to_trash_plural, res.size),
                undo = true,
            )
            viewModelScope.launch(Dispatchers.IO) {
                com.droid.wayfinder.widget.CollectionWidgetProvider.refreshAll(app)
                com.droid.wayfinder.widget.ShortcutWidgetProvider.refreshAll(app)
            }
            if (_state.value.booklightSearchEnabled) syncBooklightIndex(debounceMs = 0L)
        }
    }

    fun confirmDelete(paths: List<String>) {
        dismissDialog()
        val originals = paths.mapNotNull { trash.originalOf(it) }
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_deleting),
            work = { report ->
                val knownRoots = allKnownRootPaths()
                paths.forEach { p ->
                    if (trash.isInTrash(p)) {
                        trash.deletePermanently(p)
                    } else {
                        if (isUnsafeLocalDeleteOrTrashTarget(p, knownRoots)) {
                            throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
                        }
                        ops.deletePermanently(listOf(p), report)
                    }
                }
                pruneStagedClipboardFilesForDeletedPaths(paths + originals)
            },
            involvedPaths = paths,
        ) {
            if (undoStack.removeAll { it is Undo.Created && paths.containsAll(it.paths) }) syncUndo()
            pruneDeletedPins(paths + originals)
            _state.update { s ->
                s.copy(directoryIndex = paths.fold(s.directoryIndex) { idx, p -> idx.removedWithin(p) })
            }
            scanLocalMediaPaths(paths)
        }
    }

    fun isInTrash(path: String): Boolean = trash.isInTrash(path)

    /** Never in file pickers: what they return goes to another app. */
    private val rootMode: Boolean get() = settings.rootAccess && picker == null

    private fun routeOf(path: String): RootRoute =
        if (rootMode && FsPath.isLocal(path)) rootRoute(path, ownFolders, allKnownRootPaths()) else RootRoute.Local

    /** Root mode serves this path: no Trash or previews, and other apps get copies. */
    internal fun needsRoot(path: String): Boolean = routeOf(path) != RootRoute.Local

    /** Android's other names for the primary storage, by the name Wayfinder knows it. */
    private fun storageName(path: String): String =
        listOf("/sdcard", "/storage/self/primary").firstOrNull { FsPath.isWithin(it, path) }?.let { primary + path.removePrefix(it) } ?: path

    fun canRestoreFromTrash(path: String): Boolean = trash.originalOf(path) != null
    internal fun trashBreadcrumbs(path: String): List<Pair<String, String>>? =
        trash.breadcrumbsOf(path, str(com.droid.wayfinder.R.string.nav_trash))

    fun restoreFromTrash() {
        val paths = selectionPaths().filter { trash.originalOf(it) != null }
        if (paths.isEmpty()) return
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_restoring),
            work = { _ -> paths.map { trash.restore(it) } },
            involvedPaths = paths,
        ) { restored ->
            scanLocalMediaPaths(restored)
            toast(icuStr(com.droid.wayfinder.R.string.toast_restored_plural, restored.size))
            viewModelScope.launch(Dispatchers.IO) {
                com.droid.wayfinder.widget.CollectionWidgetProvider.refreshAll(app)
                com.droid.wayfinder.widget.ShortcutWidgetProvider.refreshAll(app)
            }
        }
    }

    fun emptyTrash() {
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_emptying_trash),
            work = { _ ->
                trash.empty()
                pruneStagedClipboardFilesForTrash()
            },
            involvedPaths = listOf(FsPath.TRASH_ROOT),
        ) { toast(str(com.droid.wayfinder.R.string.toast_trash_emptied)) }
    }

    fun requestRename() {
        val e = tab.selectedEntries(hidden).singleOrNull() ?: tab.focused?.let { f -> tab.visible(hidden).firstOrNull { it.path == f } } ?: return
        if (e.isServer || e.isShare || trash.isInTrash(e.path) || FsPath.isZip(e.path)) return
        showDialog(Dialog.Rename(e.path, e.name))
    }

    fun rename(path: String, newName: String) {
        dismissDialog()
        val parent = FsPath.parent(path)
        if (trash.isInTrash(path) || FsPath.isReadOnly(path) ||
            isLexicalUnsafeLocalMutationTarget(path) ||
            (parent != null && isLexicalUnsafeLocalMutationTarget(parent))
        ) return
        val name = newName.trim()
        if (name.isEmpty() || name == FsPath.name(path)) return
        FsPath.nameError(name)?.let { toast(localizedNameError(app.resources, it)); return }
        val target = parent?.let { FsPath.child(it, name) }
        if (target != null && (trash.isInTrash(target) || isLexicalUnsafeLocalMutationTarget(target))) return
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_renaming),
            work = { _ ->
                val knownRoots = allKnownRootPaths()
                if (isUnsafeLocalMutationTarget(path, knownRoots) ||
                    (parent != null && isUnsafeLocalMutationTarget(parent, knownRoots)) ||
                    (target != null && (trash.isInTrash(target) || isUnsafeLocalMutationTarget(target, knownRoots)))
                ) {
                    throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
                }
                repo.fs(path).rename(path, name)
            },
            involvedPaths = listOf(path),
        ) { to ->
            record(Undo.Renames(listOf(path to to)))
            remapMarks(listOf(path to to))
            updateTab(tab.id) { it.copy(selection = setOf(to), focused = to, anchor = to) }
        }
    }

    /** Ctrl+Shift+R: batch rename the selection (all visible items when nothing is selected). */
    fun requestBatchRename() {
        val t = tab
        if (FsPath.isReadOnly(t.path) || trash.isInTrash(t.path)) return
        val items = t.selectedEntries(hidden).ifEmpty { t.visible(hidden) }.filter { !it.isServer && !it.isShare }
        if (items.isEmpty()) return
        showDialog(Dialog.BatchRename(t.path, items, t.entries.map { it.name }))
    }

    /** Applies a batch rename plan (old name → new name within [dir]) as one undoable step. */
    fun batchRename(dir: String, plan: List<RenamePlan>) {
        dismissDialog()
        if (FsPath.isReadOnly(dir) || trash.isInTrash(dir) || isLexicalUnsafeLocalMutationTarget(dir)) return
        if (plan.any { it.changed && (it.conflict != null || FsPath.nameError(it.new) != null || !FsPath.isSafeName(it.old)) }) {
            toast(str(com.droid.wayfinder.R.string.toast_invalid_batch_names)); return
        }
        val pairs = plan.filter { it.changed }.map { FsPath.child(dir, it.old) to FsPath.child(dir, it.new) }
        if (pairs.isEmpty()) return
        if (pairs.any { (p, dst) ->
                val parent = FsPath.parent(p)
                trash.isInTrash(p) || trash.isInTrash(dst) ||
                    isLexicalUnsafeLocalMutationTarget(p) ||
                    isLexicalUnsafeLocalMutationTarget(dst) ||
                    (parent != null && isLexicalUnsafeLocalMutationTarget(parent))
            }
        ) return
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_renaming),
            work = { _ ->
                val knownRoots = allKnownRootPaths()
                if (isUnsafeLocalMutationTarget(dir, knownRoots) || pairs.any { (p, dst) ->
                        val parent = FsPath.parent(p)
                        isUnsafeLocalMutationTarget(p, knownRoots) ||
                            isUnsafeLocalMutationTarget(dst, knownRoots) ||
                            (parent != null && isUnsafeLocalMutationTarget(parent, knownRoots))
                    }
                ) {
                    throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
                }
                applyRenames(pairs)
            },
            involvedPaths = listOf(dir),
        ) { done ->
            record(Undo.Renames(done))
            val targets = done.map { it.second }.toSet()
            updateTab(tab.id) { it.copy(selection = targets) }
            toast(icuStr(com.droid.wayfinder.R.string.toast_renamed_plural, done.size))
        }
    }

    /**
     * Renames each `first` to the file name of `second` (same folder). Goes through temporary names so that
     * swaps and case-only changes work; returns the pairs actually applied.
     */
    private fun applyRenames(pairs: List<Pair<String, String>>): List<Pair<String, String>> {
        val tmp = pairs.mapIndexed { i, (from, _) ->
            val fs = repo.fs(from)
            from to fs.rename(from, ".wf-rename-${System.nanoTime()}-$i")
        }
        val out = ArrayList<Pair<String, String>>()
        var error: Exception? = null
        tmp.forEachIndexed { i, (from, t) ->
            val wanted = FsPath.name(pairs[i].second)
            try {
                out += from to repo.fs(t).rename(t, wanted)
            } catch (e: Exception) {
                // Put it back under its original name so nothing is left with a temporary name.
                runCatching { repo.fs(t).rename(t, FsPath.name(from)) }
                error = error ?: e
            }
        }
        val err = error
        if (err != null && out.isEmpty()) throw err
        error?.let { toast(it.message ?: str(com.droid.wayfinder.R.string.toast_rename_partial_error)) }
        remapMarks(out)
        return out
    }

    /** Ctrl+D: duplicate the selection next to the originals ("name copy.ext"). */
    fun duplicate() {
        val paths = selectionPaths().filter { !FsPath.isReadOnly(it) && !trash.isInTrash(it) }
        val t = tab
        if (paths.isEmpty() || FsPath.isReadOnly(t.path) || trash.isInTrash(t.path) ||
            isLexicalUnsafeLocalMutationTarget(t.path) ||
            paths.any { p ->
                val parent = FsPath.parent(p)
                isLexicalUnsafeLocalMutationTarget(p) || (parent != null && isLexicalUnsafeLocalMutationTarget(parent))
            }
        ) return
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_duplicating),
            work = { report ->
                val knownRoots = allKnownRootPaths()
                if (isUnsafeLocalMutationTarget(t.path, knownRoots) ||
                    paths.any { p ->
                        val parent = FsPath.parent(p)
                        isUnsafeLocalMutationTarget(p, knownRoots) || (parent != null && isUnsafeLocalMutationTarget(parent, knownRoots))
                    }
                ) {
                    throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_cannot_copy_here))
                }
                ops.duplicate(paths, report)
            },
            involvedPaths = paths,
        ) { out ->
            record(Undo.Created(out))
            updateTab(t.id) { it.copy(selection = out.toSet(), focused = out.lastOrNull(), anchor = out.firstOrNull()) }
        }
    }

    fun requestNewItem(folder: Boolean) {
        if (FsPath.isReadOnly(tab.path) || trash.isInTrash(tab.path)) { if (FsPath.isZip(tab.path)) toast(str(com.droid.wayfinder.R.string.toast_archives_read_only)); return }
        showDialog(Dialog.NewItem(folder))
    }

    fun createItem(name: String, folder: Boolean) {
        dismissDialog()
        val n = name.trim()
        if (n.isEmpty()) return
        // Typed names must stay inside the current folder ("../x", "a/b", NUL, ...).
        FsPath.nameError(n)?.let { toast(localizedNameError(app.resources, it)); return }
        val dir = tab.path
        val candidateTarget = FsPath.child(dir, n)
        if (FsPath.isReadOnly(dir) || trash.isInTrash(dir) || trash.isInTrash(candidateTarget) ||
            isLexicalUnsafeLocalMutationTarget(dir) || isLexicalUnsafeLocalMutationTarget(candidateTarget)
        ) return
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_creating),
            work = { _ ->
                val knownRoots = allKnownRootPaths()
                val target = FsPath.child(dir, n)
                if (isUnsafeLocalMutationTarget(dir, knownRoots) ||
                    trash.isInTrash(target) ||
                    isUnsafeLocalMutationTarget(target, knownRoots)
                ) {
                    throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_cannot_create_file))
                }
                if (repo.fs(dir).exists(target)) throw java.io.IOException("\"$n\" already exists")
                if (folder) repo.fs(dir).mkdir(target) else repo.fs(dir).createFile(target)
                scanLocalMediaPaths(listOf(target))
                target
            },
            involvedPaths = listOf(dir),
        ) { target ->
            record(Undo.Created(listOf(target)))
            if (folder) {
                _state.update { s ->
                    val norm = FsPath.normalize(target)
                    val entry = IndexedDirectory(
                        path = norm,
                        name = FsPath.name(norm),
                        isHidden = FsPath.name(norm).startsWith(".") || hasHiddenSegment(norm),
                        depth = DirectoryIndex.depthRelativeToRoots(norm, allKnownRootPaths(s)),
                        source = DirectorySource.VISITED,
                    )
                    s.copy(directoryIndex = s.directoryIndex.withEntries(listOf(entry)))
                }
            }
            updateTab(tab.id) { it.copy(selection = setOf(target), focused = target, anchor = target) }
        }
    }

    fun requestCompress() {
        val paths = selectionPaths()
        if (paths.isEmpty() || FsPath.isReadOnly(tab.path) || trash.isInTrash(tab.path) || paths.any { trash.isInTrash(it) }) return
        val suggested = if (paths.size == 1) FsPath.name(paths[0]).substringBeforeLast('.', FsPath.name(paths[0])) else FsPath.name(tab.path).ifEmpty { str(com.droid.wayfinder.R.string.file_kind_archive) }
        showDialog(Dialog.Compress(paths, suggested))
    }

    fun compress(sources: List<String>, name: String, options: ZipCompressOptions = ZipCompressOptions()) {
        dismissDialog()
        val dir = tab.path
        if (FsPath.isReadOnly(dir) || trash.isInTrash(dir) || sources.any { trash.isInTrash(it) } ||
            isLexicalUnsafeLocalMutationTarget(dir) || sources.any { isLexicalUnsafeLocalMutationTarget(it) }
        ) return
        val wanted = name.trim().removeSuffix(".zip") + ".zip"
        FsPath.nameError(wanted)?.let { toast(localizedNameError(app.resources, it)); return }
        val candidateZip = FsPath.child(dir, wanted)
        if (trash.isInTrash(candidateZip) || isLexicalUnsafeLocalMutationTarget(candidateZip)) return
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_compressing),
            work = { report ->
                val knownRoots = allKnownRootPaths()
                if (isUnsafeLocalMutationTarget(dir, knownRoots) ||
                    isUnsafeLocalMutationTarget(candidateZip, knownRoots) ||
                    sources.any { isUnsafeLocalMutationTarget(it, knownRoots) }
                ) {
                    throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_cannot_copy_here))
                }
                val fileName = ops.uniqueName(dir, wanted)
                ops.compress(sources, FsPath.child(dir, fileName), options, report)
            },
            involvedPaths = sources + dir,
        ) { zip ->
            record(Undo.Created(listOf(zip)))
            updateTab(tab.id) { it.copy(selection = setOf(zip), focused = zip) }
        }
    }

    private fun extractOutDir(dir: String, archivePath: String): String {
        val archiveName = FsPath.name(archivePath)
        val base = when {
            archiveName.endsWith(".tar.gz", ignoreCase = true) -> archiveName.dropLast(7)
            archiveName.endsWith(".tgz", ignoreCase = true) -> archiveName.dropLast(4)
            archiveName.endsWith(".tar", ignoreCase = true) -> archiveName.dropLast(4)
            archiveName.endsWith(".zip", ignoreCase = true) -> archiveName.dropLast(4)
            else -> archiveName.substringBeforeLast('.', archiveName)
        }
        return if (base.isNotEmpty() && FsPath.isSafeName(base)) FsPath.child(dir, base) else dir
    }

    fun extractSelection() {
        val z = tab.selectedEntries(hidden).filter { isBrowsableArchive(it) }
        val dir = tab.path
        if (z.isEmpty() || FsPath.isReadOnly(dir) || trash.isInTrash(dir) ||
            isLexicalUnsafeLocalMutationTarget(dir) ||
            z.any { item ->
                val outDir = extractOutDir(dir, item.path)
                trash.isInTrash(item.path) || trash.isInTrash(outDir) ||
                    isLexicalUnsafeLocalMutationTarget(item.path) ||
                    isLexicalUnsafeLocalMutationTarget(outDir)
            }
        ) return
        if (z.any { refuseRootArchive(it.path) }) return
        extractArchives(z, dir, emptyList())
    }

    private fun extractArchives(
        remaining: List<FileEntry>,
        dir: String,
        doneSoFar: List<String>,
        preStagedRemote: Pair<String, File>? = null,
    ) {
        if (remaining.isEmpty()) {
            clearStagedRemoteZip()
            if (doneSoFar.isNotEmpty()) {
                record(Undo.Created(doneSoFar))
                updateTab(tab.id) { it.copy(selection = doneSoFar.toSet()) }
            }
            return
        }
        if (FsPath.isReadOnly(dir) || trash.isInTrash(dir) || isLexicalUnsafeLocalMutationTarget(dir) ||
            remaining.any { item ->
                val outDir = extractOutDir(dir, item.path)
                trash.isInTrash(item.path) || trash.isInTrash(outDir) ||
                    isLexicalUnsafeLocalMutationTarget(item.path) ||
                    isLexicalUnsafeLocalMutationTarget(outDir)
            }
        ) return
        var idx = 0
        val newlyDone = ArrayList<String>()
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_extracting),
            work = { report ->
                val knownRoots = allKnownRootPaths()
                if (isUnsafeLocalMutationTarget(dir, knownRoots)) {
                    throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_cannot_copy_here))
                }
                while (idx < remaining.size) {
                    val item = remaining[idx]
                    val outDir = extractOutDir(dir, item.path)
                    if (isUnsafeLocalMutationTarget(item.path, knownRoots) ||
                        trash.isInTrash(outDir) ||
                        isUnsafeLocalMutationTarget(outDir, knownRoots)
                    ) {
                        throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_cannot_copy_here))
                    }
                    val staged = preStagedRemote?.takeIf { it.first == item.path }?.second
                    val remoteStamp = if (FsPath.isLocal(item.path)) null else (item.modified * 31 + item.size)
                    if (staged == null && FsPath.isLocal(item.path) && repo.zip.needsPassword(item.path)) {
                        throw ZipPasswordRequiredException(
                            archivePath = item.path,
                            wrongPassword = false,
                            targetInnerPath = repo.zip.firstLockedInnerPath(item.path),
                        )
                    }
                    try {
                        newlyDone += ops.extract(
                            zipPath = item.path,
                            destDir = dir,
                            onProgress = report,
                            stagedLocalArchive = staged,
                            remoteStamp = remoteStamp,
                        )
                        if (staged != null) {
                            if (stagedRemoteZip?.second == staged) stagedRemoteZip = null
                            runCatching { staged.delete() }
                        }
                    } catch (e: ZipPasswordRequiredException) {
                        throw e
                    } catch (t: Throwable) {
                        if (staged != null) {
                            if (stagedRemoteZip?.second == staged) stagedRemoteZip = null
                            runCatching { staged.delete() }
                        }
                        throw t
                    }
                    idx++
                }
                doneSoFar + newlyDone
            },
            onPasswordRequired = { e ->
                val combined = doneSoFar + newlyDone
                val rest = remaining.drop(idx)
                val lockedEntry = rest.firstOrNull()
                val remoteStamp = lockedEntry?.takeIf { !FsPath.isLocal(it.path) }?.let { it.modified * 31 + it.size }
                promptZipPassword(
                    archivePath = e.archivePath,
                    targetInnerPath = e.targetInnerPath,
                    remoteStamp = remoteStamp,
                    error = zipPasswordErrorMessage(e),
                    onCancel = {
                        clearStagedRemoteZip()
                        if (combined.isNotEmpty()) {
                            record(Undo.Created(combined))
                            updateTab(tab.id) { it.copy(selection = combined.toSet()) }
                        }
                    },
                ) {
                    extractArchives(rest, dir, combined, preStagedRemote = stagedRemoteZip)
                }
            },
            involvedPaths = remaining.map { it.path } + dir,
        ) { out ->
            if (out.isNotEmpty()) {
                record(Undo.Created(out))
                updateTab(tab.id) { it.copy(selection = out.toSet()) }
            }
        }
    }

    fun share() {
        val files = tab.selectedEntries(hidden).filter { !it.isDir && FsPath.isLocalFile(it.path) }.map { it.path }
        if (files.isEmpty()) { toast(str(com.droid.wayfinder.R.string.toast_select_local_files_share)); return }
        if (files.any { trash.isInTrash(it) }) {
            toast(str(com.droid.wayfinder.R.string.toast_file_cannot_be_shared))
            return
        }
        val (root, plain) = files.partition(::needsRoot)
        if (plain.any { isUnsafeToExpose(it) }) {
            toast(str(com.droid.wayfinder.R.string.toast_file_cannot_be_shared))
            return
        }
        if (root.isNotEmpty()) { stageAndShareFiles(emptyList(), files, emptyMap()); return }
        if (!com.droid.wayfinder.data.LocalUriResolver.anyMayResolveExternalLocalUri(app, files)) {
            val (direct, needsStaging) = files.partition { isDirectlyServableByFileProvider(it) }
            if (needsStaging.isEmpty()) {
                emit(UiEvent.Share(direct))
                return
            }
            stageAndShareFiles(direct, needsStaging, emptyMap())
            return
        }
        viewModelScope.launch {
            val preferred = withContext(Dispatchers.IO) {
                val ioPerms = runCatching { app.contentResolver.persistedUriPermissions }.getOrDefault(emptyList())
                files.mapNotNull { path ->
                    com.droid.wayfinder.data.LocalUriResolver.resolvePreferredLocalUri(
                        ctx = app,
                        path = path,
                        primaryStorageRoot = primary,
                        allowScan = true,
                        cachedPerms = ioPerms,
                    )?.let { uri -> path to uri }
                }.toMap()
            }
            val (direct, needsStaging) = files.partition {
                it in preferred || isDirectlyServableByFileProvider(it)
            }
            if (needsStaging.isEmpty()) {
                emit(UiEvent.Share(direct, preferred))
            } else {
                stageAndShareFiles(direct, needsStaging, preferred)
            }
        }
    }

    private fun stageAndShareFiles(
        direct: List<String>,
        needsStaging: List<String>,
        preferredUris: Map<String, Uri>,
    ) {
        val base = File(app.cacheDir, if (needsStaging.any(::needsRoot)) "root-open" else "remote-open")
        val now = System.currentTimeMillis()
        val dir = File(base, "share-$now").apply { mkdirs() }
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_preparing_share),
            work = { report ->
                val knownRoots = allKnownRootPaths()
                if (needsStaging.any {
                    FsPath.isLocal(it) && (
                        trash.isInTrash(it) ||
                            if (needsRoot(it)) isOwnStorage(it)
                            else (isUnsafeToExpose(it) || isUnsafeLocalAddressTarget(it, knownRoots))
                        )
                }
                ) {
                    throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_file_cannot_be_shared))
                }
                ops.transfer(needsStaging, dir.path, move = false, conflict = Conflict.KeepBoth, onProgress = report).map { it.target }
            },
            involvedPaths = needsStaging,
        ) { staged -> emit(UiEvent.Share(direct + staged, preferredUris)) }
    }

    /** Copies the selected items into the Googlebook Linux development environment (`Linux files`). */
    fun shareWithLinux() {
        val linuxDest = _state.value.linuxRootPath ?: GooglebookEcosystem.discoverLinuxRoot(app, primary)?.path
        if (linuxDest == null) {
            toast(str(com.droid.wayfinder.R.string.toast_linux_not_enabled))
            return
        }
        val sources = selectionPaths().filter { !FsPath.isVirtual(it) }
        if (sources.isEmpty()) {
            toast(str(com.droid.wayfinder.R.string.toast_select_items_for_linux))
            return
        }
        if (tab.path == linuxDest) {
            toast(str(com.droid.wayfinder.R.string.toast_already_in_linux))
            return
        }
        transferWithPrompt(sources, linuxDest, move = false)
    }

    /** Switches to the selected managed Work / Personal profile via [CrossProfileApps]. */
    fun openWorkProfile(target: WorkProfileTarget) {
        if (!GooglebookEcosystem.switchToWorkProfile(app, target)) {
            toast(str(com.droid.wayfinder.R.string.toast_unable_switch_profile, target.label))
        }
    }

    fun copyPathToClipboard() {
        cancelPendingSystemClipboardSync()
        val p = selectionPaths().ifEmpty { listOf(tab.path) }
        emit(UiEvent.CopyText(p.joinToString("\n"), str(com.droid.wayfinder.R.string.copy_label_path)))
    }

    fun showProperties() {
        val sel = tab.selectedEntries(hidden)
        viewModelScope.launch {
            val entries = sel.ifEmpty {
                listOfNotNull(withContext(Dispatchers.IO) { try { repo.fs(tab.path).stat(tab.path) } catch (_: Exception) { null } })
            }
            if (entries.isEmpty()) return@launch
            val root = entries.any { needsRoot(it.path) }
            showDialog(Dialog.Properties(entries, root = root))
            fun patch(f: (Dialog.Properties) -> Dialog.Properties) =
                _state.update { s -> (s.dialog as? Dialog.Properties)?.takeIf { it.entries == entries }?.let { s.copy(dialog = f(it)) } ?: s }
            val single = entries.singleOrNull()
            if (single != null && FsPath.isLocalFile(single.path)) {
                val (posix, space) = withContext(Dispatchers.IO) { FileInfo.lstat(single.path) to FileInfo.space(single.path) }
                patch { it.copy(posix = posix, space = space) }
            } else if (entries.all { FsPath.isLocalFile(it.path) }) {
                val space = withContext(Dispatchers.IO) { FileInfo.space(entries.first().path) }
                patch { it.copy(space = space) }
            }
            if (single != null && !root && !single.isDir && !single.isServer && !single.isShare) {
                if (single.kind == FileKind.Video || single.kind == FileKind.Audio) {
                    patch { it.copy(mediaLoading = true, mediaError = null) }
                    mediaJob?.cancel()
                    mediaJob = viewModelScope.launch {
                        try {
                            val info = withContext(Dispatchers.IO) { inspectMediaEntry(single) }
                            if (info != null) {
                                patch { it.copy(mediaInfo = info, mediaLoading = false, mediaError = null) }
                            } else {
                                patch { it.copy(mediaLoading = false, mediaError = str(com.droid.wayfinder.R.string.properties_media_unavailable)) }
                            }
                        } catch (e: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            patch { it.copy(mediaLoading = false, mediaError = str(com.droid.wayfinder.R.string.properties_media_unavailable)) }
                        } catch (_: Exception) {
                            patch { it.copy(mediaLoading = false, mediaError = str(com.droid.wayfinder.R.string.properties_media_unavailable)) }
                        }
                    }
                } else if (com.droid.wayfinder.data.ImageInspector.isInspectableImage(single)) {
                    patch { it.copy(imageLoading = true, imageError = null) }
                    imageJob?.cancel()
                    imageJob = viewModelScope.launch {
                        try {
                            val info = withContext(Dispatchers.IO) { inspectImageEntry(single) }
                            if (info != null) {
                                patch { it.copy(imageInfo = info, imageLoading = false, imageError = null) }
                            } else {
                                patch { it.copy(imageLoading = false, imageError = str(com.droid.wayfinder.R.string.properties_image_unavailable)) }
                            }
                        } catch (e: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            patch { it.copy(imageLoading = false, imageError = str(com.droid.wayfinder.R.string.properties_image_unavailable)) }
                        } catch (_: Exception) {
                            patch { it.copy(imageLoading = false, imageError = str(com.droid.wayfinder.R.string.properties_image_unavailable)) }
                        }
                    }
                } else if (com.droid.wayfinder.data.ApkInspector.isInspectableApk(single)) {
                    if (single.isLink) {
                        patch { it.copy(apkLoading = false, apkError = str(com.droid.wayfinder.R.string.properties_apk_unavailable)) }
                    } else if (!FsPath.isLocalFile(single.path) && !FsPath.isSaf(single.path) && !FsPath.isDoc(single.path)) {
                        patch { it.copy(apkLoading = false, apkError = str(com.droid.wayfinder.R.string.properties_apk_local_only)) }
                    } else {
                        patch { it.copy(apkLoading = true, apkError = null) }
                        apkJob?.cancel()
                        apkJob = viewModelScope.launch {
                            try {
                                val (info, err) = withContext(Dispatchers.IO) {
                                    if (FsPath.isLocalFile(single.path)) {
                                        if (!isSafeLocalRegularFile(single)) {
                                            null to str(com.droid.wayfinder.R.string.properties_apk_unavailable)
                                        } else {
                                            val parsed = com.droid.wayfinder.data.ApkInspector.inspectFile(app, File(single.path))
                                            parsed to (if (parsed == null) str(com.droid.wayfinder.R.string.properties_apk_unavailable) else null)
                                        }
                                    } else if (!isLocalDocumentEntry(single)) {
                                        null to str(com.droid.wayfinder.R.string.properties_apk_local_only)
                                    } else {
                                        val parsed = com.droid.wayfinder.data.ApkInspector.inspectStagedStream(
                                            context = app,
                                            openInput = { repo.fs(single.path).openInput(single.path) },
                                        )
                                        parsed to (if (parsed == null) str(com.droid.wayfinder.R.string.properties_apk_unavailable) else null)
                                    }
                                }
                                patch { it.copy(apkInfo = info, apkLoading = false, apkError = err) }
                            } catch (e: CancellationException) {
                                currentCoroutineContext().ensureActive()
                                patch { it.copy(apkLoading = false, apkError = str(com.droid.wayfinder.R.string.properties_apk_unavailable)) }
                            } catch (_: Exception) {
                                patch { it.copy(apkLoading = false, apkError = str(com.droid.wayfinder.R.string.properties_apk_unavailable)) }
                            }
                        }
                    }
                }
                patch { it.copy(hashProgress = str(com.droid.wayfinder.R.string.quicklook_computing_hashes)) }
                hashJob?.cancel()
                hashJob = viewModelScope.launch {
                    try {
                        val sums = withContext(Dispatchers.IO) {
                            val unsafeLocalOrArchive = single.isLink ||
                                (single.mode != 0 && FileInfo.typeChar(single.mode) != '-') ||
                                (FsPath.isLocalFile(single.path) && !isSafeLocalRegularFile(single)) ||
                                (FsPath.isZip(single.path) && !isSafeLocalArchiveEntry(single))
                            if (unsafeLocalOrArchive) {
                                null
                            } else {
                                FileInfo.checksums(repo.fs(single.path).openInput(single.path)) { done ->
                                    val pctVal = ((done.coerceAtLeast(0L).toDouble() / single.size.coerceAtLeast(1L).toDouble()) * 100.0).toInt().coerceIn(0, 100)
                                    val progress = if (single.size > 0L) str(com.droid.wayfinder.R.string.quicklook_computing_hashes_pct, pctVal)
                                    else str(com.droid.wayfinder.R.string.quicklook_computing_hashes)
                                    patch { it.copy(hashProgress = progress) }
                                }
                            }
                        }
                        if (sums != null) {
                            patch { it.copy(checksums = sums, hashProgress = null) }
                        } else {
                            patch { it.copy(checksums = null, hashProgress = "Unavailable for symbolic links or restricted files") }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        patch { it.copy(hashProgress = str(com.droid.wayfinder.R.string.quicklook_cant_read_file, e.message.orEmpty())) }
                    }
                }
            }
            val (bytes, items) = withContext(Dispatchers.IO) {
                try { ops.measure(entries.map { it.path }) } catch (_: Exception) { 0L to 0 }
            }
            patch { it.copy(bytes = bytes, items = items) }
        }
    }

    fun copyValue(text: String, what: String) {
        cancelPendingSystemClipboardSync()
        emit(UiEvent.CopyText(text, what))
    }

    /**
     * Loads compact preview-pane metadata off the main thread with an in-memory LRU cache:
     * - Images: dimensions + optional EXIF GPS location
     * - Videos: duration + resolution
     * - Audio: duration
     *
     * Network/cloud shares (SMB, WebDAV, FTP, OneDrive, Dropbox, remote SAF, Cross-Device Phone)
     * are intentionally skipped during passive Details-pane selection changes so arrow-keying
     * never triggers multi-megabyte prefix downloads; full remote inspection runs on explicit
     * Properties (`Ctrl+I`). Safe local archive entries are debounced before opening streams.
     */
    internal suspend fun inspectPreviewMetadata(entry: FileEntry): com.droid.wayfinder.data.PreviewMetadata? {
        if (entry.isDir || entry.isServer || entry.isShare || entry.isLink) return null
        if (entry.mode != 0 && FileInfo.typeChar(entry.mode) != '-') return null
        val isMedia = entry.kind == FileKind.Video || entry.kind == FileKind.Audio
        val isImage = !isMedia && com.droid.wayfinder.data.ImageInspector.isInspectableImage(entry)
        if (!isMedia && !isImage) return null

        val isLocal = FsPath.isLocalFile(entry.path)
        val isArchive = !isLocal && FsPath.isZip(entry.path)
        val isDocOrSaf = !isLocal && !isArchive && (FsPath.isSaf(entry.path) || FsPath.isDoc(entry.path))
        if (!isLocal && !isArchive && !isDocOrSaf) return null

        val key = "${entry.path}|${entry.size}|${entry.modified}|${entry.isLink}|${entry.mode}"
        synchronized(previewMetaCache) {
            if (previewMetaCache.containsKey(key)) return previewMetaCache[key]
        }

        if (isArchive) {
            kotlinx.coroutines.delay(PREVIEW_ARCHIVE_DEBOUNCE_MS)
        }

        return withContext(Dispatchers.IO) {
            val allowed = when {
                isLocal -> isSafeLocalRegularFile(entry)
                isArchive -> isSafeLocalArchiveEntry(entry)
                isDocOrSaf -> isLocalDocumentEntry(entry)
                else -> false
            }
            if (!allowed) {
                synchronized(previewMetaCache) { putPreviewMetaCache(key, null) }
                return@withContext null
            }
            try {
                val meta = when {
                    isMedia -> com.droid.wayfinder.data.PreviewMetadata.fromMediaInfo(inspectMediaEntry(entry), entry.kind)
                    isImage -> com.droid.wayfinder.data.PreviewMetadata.fromImageInfo(inspectImageEntry(entry))
                    else -> null
                }
                synchronized(previewMetaCache) { putPreviewMetaCache(key, meta) }
                meta
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun putPreviewMetaCache(key: String, value: com.droid.wayfinder.data.PreviewMetadata?) {
        previewMetaCache[key] = value
        while (previewMetaCache.size > PREVIEW_META_CACHE_MAX) {
            val eldest = previewMetaCache.entries.iterator().next().key
            previewMetaCache.remove(eldest)
        }
    }

    private suspend fun inspectMediaEntry(entry: FileEntry): com.droid.wayfinder.data.MediaInfo? {
        if (entry.isDir || entry.isServer || entry.isShare || entry.isLink) return null
        if (entry.mode != 0 && FileInfo.typeChar(entry.mode) != '-') return null
        if (FsPath.isZip(entry.path) && !isSafeLocalArchiveEntry(entry)) return null
        val ext = entry.extension.takeIf { it.isNotBlank() }
        val directUri = when {
            FsPath.isLocalFile(entry.path) -> {
                if (!isSafeLocalRegularFile(entry)) return null
                Uri.fromFile(File(entry.path))
            }
            FsPath.isSaf(entry.path) -> saf.documentUriOf(entry.path)
                ?.takeIf { com.droid.wayfinder.data.MediaInspector.isLocalSeekableContentUri(it) }
            FsPath.isDoc(entry.path) -> com.droid.wayfinder.data.SystemDocumentsBridge.toDocumentsContractUri(entry.path, tree = false)
                ?.takeIf { com.droid.wayfinder.data.MediaInspector.isLocalSeekableContentUri(it) }
            else -> null
        }
        return if (directUri != null) {
            com.droid.wayfinder.data.MediaInspector.inspectUri(app, directUri, entry.size, ext)
        } else {
            com.droid.wayfinder.data.MediaInspector.inspectStream(
                context = app,
                fileName = entry.name,
                fileSizeBytes = entry.size,
                openInput = { repo.fs(entry.path).openInput(entry.path) },
            )
        }
    }

    private suspend fun inspectImageEntry(entry: FileEntry): com.droid.wayfinder.data.ImageInfo? {
        if (entry.isDir || entry.isServer || entry.isShare || entry.isLink) return null
        if (entry.mode != 0 && FileInfo.typeChar(entry.mode) != '-') return null
        if (FsPath.isLocalFile(entry.path)) {
            if (!isSafeLocalRegularFile(entry)) return null
            return com.droid.wayfinder.data.ImageInspector.inspectFile(File(entry.path))
        }
        if (FsPath.isZip(entry.path) && !isSafeLocalArchiveEntry(entry)) return null
        val contentUri = when {
            FsPath.isSaf(entry.path) -> saf.documentUriOf(entry.path)
            FsPath.isDoc(entry.path) -> com.droid.wayfinder.data.SystemDocumentsBridge.toDocumentsContractUri(entry.path, tree = false)
            else -> null
        }
        return if (contentUri != null && com.droid.wayfinder.data.ImageInspector.isLocalDocumentAuthority(contentUri.authority)) {
            com.droid.wayfinder.data.ImageInspector.inspectUri(app, contentUri)
        } else {
            com.droid.wayfinder.data.ImageInspector.inspectStream(
                openInput = { repo.fs(entry.path).openInput(entry.path) },
            )
        }
    }

    private fun isLocalDocumentEntry(entry: FileEntry): Boolean {
        val contentUri = when {
            FsPath.isSaf(entry.path) -> saf.documentUriOf(entry.path)
            FsPath.isDoc(entry.path) -> com.droid.wayfinder.data.SystemDocumentsBridge.toDocumentsContractUri(entry.path, tree = false)
            else -> null
        }
        return contentUri != null && com.droid.wayfinder.data.ImageInspector.isLocalDocumentAuthority(contentUri.authority)
    }

    private suspend fun inspectApkEntry(entry: FileEntry): com.droid.wayfinder.data.ApkInfo? {
        if (entry.isLink) return null
        if (FsPath.isLocalFile(entry.path)) {
            if (!isSafeLocalRegularFile(entry)) return null
            return com.droid.wayfinder.data.ApkInspector.inspectFile(app, File(entry.path))
        }
        if (isLocalDocumentEntry(entry)) {
            return com.droid.wayfinder.data.ApkInspector.inspectStagedStream(
                context = app,
                openInput = { repo.fs(entry.path).openInput(entry.path) },
            )
        }
        return null
    }

    // ---------------------------------------------------------------- import (drop from other apps)

    /**
     * Handles an inbound system drag-and-drop from another app (such as Android's desktop Home Screen
     * via Launcher3, the system Files app, or browsers/messaging apps) into [dest].
     *
     * Resolves URIs off the main thread:
     * - Local shared-storage files and folders (e.g. `MediaStore.Files` URIs from the desktop Home Screen
     *   or `ExternalStorageProvider` URIs from Files) transfer directly via [dropOn] — moving on the
     *   same local volume by default (or copying when [copy] / `Ctrl` is active or across volumes/remotes)
     *   and supporting both files and nested folders without `EISDIR`.
     * - Other `content://` URIs import cleanly via [importContentItems], including recursive SAF trees.
     */
    fun handleExternalDrop(
        uris: List<Uri>,
        dest: String,
        clipDescription: ClipDescription? = null,
        copy: Boolean = false,
        onDone: () -> Unit = {},
    ) {
        if (uris.isEmpty()) { onDone(); return }
        if (!InboundDropResolver.isAcceptableExternalDropTarget(dest) ||
            isLexicalUnsafeLocalMutationTarget(dest)
        ) {
            toast(str(com.droid.wayfinder.R.string.toast_cannot_copy_here))
            onDone()
            return
        }
        val primaryRoot = _state.value.primaryRootPath ?: LocalUriResolver.defaultPrimaryRoot()
        viewModelScope.launch {
            val plan = try {
                withContext(Dispatchers.IO) {
                    InboundDropResolver.resolve(
                        ctx = app,
                        uris = uris,
                        destDir = dest,
                        clipDescription = clipDescription,
                        ctrlPressed = copy,
                        primaryStorageRoot = primaryRoot,
                    )
                }
            } catch (e: CancellationException) {
                onDone()
                throw e
            } catch (t: Throwable) {
                onDone()
                toast(t.message ?: str(com.droid.wayfinder.R.string.toast_cannot_copy_here))
                return@launch
            }
            when (plan) {
                is InboundDropPlan.LocalTransfer -> {
                    onDone()
                    dropOn(dest, plan.paths, copy = !plan.move)
                }
                is InboundDropPlan.ContentImport -> {
                    if (plan.items.isEmpty()) {
                        onDone()
                        return@launch
                    }
                    // Other apps' content doesn't go into a root folder on a mere drop; pasting it there works.
                    if (needsRoot(dest)) {
                        onDone()
                        toast(str(com.droid.wayfinder.R.string.toast_cannot_copy_here))
                        return@launch
                    }
                    importContentItems(plan.items, dest, onDone)
                }
            }
        }
    }

    /** Copies content URIs dropped or picked from other apps into [dest]; [onDone] releases drag permissions. */
    fun importUris(uris: List<Uri>, dest: String, onDone: () -> Unit = {}) {
        if (uris.isEmpty()) { onDone(); return }
        val destDir = if (dest == FsPath.PHONE_ROOT) {
            quickShareDir().absolutePath
        } else dest
        if (FsPath.isReadOnly(destDir) || trash.isInTrash(destDir) ||
            (FsPath.isLocal(destDir) && isLexicalPrivateLocalPath(destDir))
        ) { toast(str(com.droid.wayfinder.R.string.toast_cannot_copy_here)); onDone(); return }
        val primaryRoot = _state.value.primaryRootPath ?: LocalUriResolver.defaultPrimaryRoot()
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_importing),
            work = { report ->
                try {
                    val plan = InboundDropResolver.resolve(
                        ctx = app,
                        uris = uris,
                        destDir = destDir,
                        ctrlPressed = true,
                        primaryStorageRoot = primaryRoot,
                    )
                    val items = when (plan) {
                        is InboundDropPlan.LocalTransfer -> plan.paths.map { p ->
                            InboundContentItem(
                                uri = uris.first(),
                                displayName = FileInfo.sanitizeFileName(
                                    FsPath.name(p),
                                    str(com.droid.wayfinder.R.string.import_fallback_item_name),
                                ),
                                isDirectory = java.io.File(p).isDirectory,
                                localPath = p,
                            )
                        }
                        is InboundDropPlan.ContentImport -> plan.items
                    }
                    executeContentImport(items, destDir, report)
                } finally { onDone() }
            },
            involvedPaths = listOf(destDir),
        ) { out ->
            onContentImportFinished(out, dest, destDir)
        }
    }

    private fun importContentItems(items: List<InboundContentItem>, dest: String, onDone: () -> Unit) {
        if (items.isEmpty()) { onDone(); return }
        val destDir = if (dest == FsPath.PHONE_ROOT) {
            quickShareDir().absolutePath
        } else dest
        if (FsPath.isReadOnly(destDir) || trash.isInTrash(destDir) ||
            (FsPath.isLocal(destDir) && isLexicalPrivateLocalPath(destDir))
        ) { toast(str(com.droid.wayfinder.R.string.toast_cannot_copy_here)); onDone(); return }
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_importing),
            work = { report ->
                try {
                    executeContentImport(items, destDir, report)
                } finally { onDone() }
            },
            involvedPaths = listOf(destDir),
        ) { out ->
            onContentImportFinished(out, dest, destDir)
        }
    }

    private fun uniqueImportChildName(parentDir: String, desiredName: String): String {
        val fs = repo.fs(parentDir)
        if (!FsPath.isDoc(parentDir)) {
            return ops.uniqueName(parentDir, desiredName)
        }
        // Opaque-ID DocumentsProviders assign arbitrary document IDs rather than path suffixes,
        // so check existing child display names directly via list(parentDir).
        val existingNames = runCatching { fs.list(parentDir).mapTo(HashSet()) { it.name } }.getOrDefault(emptySet())
        if (desiredName !in existingNames) return desiredName
        val dot = desiredName.lastIndexOf('.')
        val (base, ext) = if (dot > 0) desiredName.substring(0, dot) to desiredName.substring(dot) else desiredName to ""
        var n = 1
        while ("$base ($n)$ext" in existingNames) {
            if (++n > 10_000) throw java.io.IOException("Couldn't find a free name for $desiredName")
        }
        return "$base ($n)$ext"
    }

    private suspend fun executeContentImport(
        items: List<InboundContentItem>,
        destDir: String,
        report: (Progress) -> Unit,
    ): List<String> {
        if (FsPath.isLocal(destDir) && isUnsafeLocalAddressTarget(destDir, allKnownRootPaths())) {
            throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_cannot_copy_here))
        }
        val progressTitle = str(com.droid.wayfinder.R.string.op_importing)
        val out = ArrayList<String>()
        items.forEachIndexed { i, item ->
            // Only content:// URIs from other apps: file:// (or our own provider) would let the dragging app
            // make us copy our private files (e.g. saved server credentials) to shared storage.
            if (item.localPath == null && !isImportable(item.uri)) {
                throw java.io.IOException(str(com.droid.wayfinder.R.string.import_error_unsupported_source))
            }
            PhoneDetector.extractQuickAccessRootId(item.uri)?.let { settings.lastQuickAccessRootId = it }
            report(Progress(progressTitle, doneItems = i, totalItems = items.size, current = item.displayName))
            if (item.localPath != null) {
                val copied = ops.transfer(listOf(item.localPath), destDir, move = false, Conflict.KeepBoth, report)
                out += copied.map { it.target }
            } else if (item.isDirectory) {
                if (DocumentsContract.isTreeUri(item.uri)) {
                    val docId = runCatching { DocumentsContract.getDocumentId(item.uri) }
                        .getOrElse { runCatching { DocumentsContract.getTreeDocumentId(item.uri) }.getOrNull() }
                        ?: throw java.io.IOException(
                            str(com.droid.wayfinder.R.string.import_error_folder_unsupported, item.displayName),
                        )
                    val uniqueDirName = uniqueImportChildName(destDir, item.displayName)
                    val importedCount = intArrayOf(0)
                    var createdTopDir: String? = null
                    try {
                        val actualDir = importSafTreeDirectory(
                            treeUri = item.uri,
                            parentDocId = docId,
                            parentDestDir = destDir,
                            dirName = uniqueDirName,
                            destRoot = destDir,
                            depth = 0,
                            importedCount = importedCount,
                            progressTitle = progressTitle,
                            doneTopItems = i,
                            totalTopItems = items.size,
                            report = report,
                            onTopDirCreated = { createdTopDir = it },
                        )
                        out += actualDir
                    } catch (t: Throwable) {
                        createdTopDir?.let { partial ->
                            runCatching { repo.fs(destDir).delete(partial) }
                        }
                        throw t
                    }
                } else {
                    throw java.io.IOException(
                        str(com.droid.wayfinder.R.string.import_error_folder_unsupported, item.displayName),
                    )
                }
            } else {
                val uniqueFileName = uniqueImportChildName(destDir, item.displayName)
                out += streamContentUri(
                    uri = item.uri,
                    name = uniqueFileName,
                    parentDir = destDir,
                    destRoot = destDir,
                    progressTitle = progressTitle,
                    doneItems = i,
                    totalItems = items.size,
                    report = report,
                )
            }
        }
        return out
    }

    private suspend fun importSafTreeDirectory(
        treeUri: Uri,
        parentDocId: String,
        parentDestDir: String,
        dirName: String,
        destRoot: String,
        depth: Int,
        importedCount: IntArray,
        progressTitle: String,
        doneTopItems: Int,
        totalTopItems: Int,
        report: (Progress) -> Unit,
        onTopDirCreated: ((String) -> Unit)? = null,
    ): String {
        if (depth > MAX_IMPORT_TREE_DEPTH) {
            throw java.io.IOException(str(com.droid.wayfinder.R.string.import_error_nesting_too_deep))
        }
        currentCoroutineContext().ensureActive()
        val fs = repo.fs(destRoot)
        val actualDir = if (fs is com.droid.wayfinder.data.DocFileSystem) {
            fs.createDirectoryIn(parentDestDir, dirName)
        } else {
            val targetDir = FsPath.child(parentDestDir, dirName)
            fs.mkdir(targetDir)
            targetDir
        }
        if (depth == 0) {
            onTopDirCreated?.invoke(actualDir)
        }

        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val children = ArrayList<Triple<String, String, Boolean>>()
        app.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
            val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            if (idIdx < 0) return@use
            while (c.moveToNext()) {
                currentCoroutineContext().ensureActive()
                if (importedCount[0]++ >= MAX_IMPORT_TREE_ITEMS) {
                    throw java.io.IOException(str(com.droid.wayfinder.R.string.import_error_too_many_items))
                }
                val childId = c.getString(idIdx)?.takeIf { it.isNotBlank() } ?: continue
                val rawName = if (nameIdx >= 0 && !c.isNull(nameIdx)) c.getString(nameIdx) else null
                val name = FileInfo.sanitizeFileName(
                    rawName,
                    str(com.droid.wayfinder.R.string.import_fallback_numbered_name, importedCount[0]),
                )
                val mime = if (mimeIdx >= 0 && !c.isNull(mimeIdx)) c.getString(mimeIdx) else null
                val isDir = mime.equals(DocumentsContract.Document.MIME_TYPE_DIR, ignoreCase = true)
                children += Triple(childId, name, isDir)
            }
        }
        for ((childId, name, isDir) in children) {
            val uniqueChild = uniqueImportChildName(actualDir, name)
            if (isDir) {
                importSafTreeDirectory(
                    treeUri = treeUri,
                    parentDocId = childId,
                    parentDestDir = actualDir,
                    dirName = uniqueChild,
                    destRoot = destRoot,
                    depth = depth + 1,
                    importedCount = importedCount,
                    progressTitle = progressTitle,
                    doneTopItems = doneTopItems,
                    totalTopItems = totalTopItems,
                    report = report,
                )
            } else {
                val childDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                streamContentUri(
                    uri = childDocUri,
                    name = uniqueChild,
                    parentDir = actualDir,
                    destRoot = destRoot,
                    progressTitle = progressTitle,
                    doneItems = doneTopItems,
                    totalItems = totalTopItems,
                    report = report,
                )
            }
        }
        return actualDir
    }

    private suspend fun streamContentUri(
        uri: Uri,
        name: String,
        parentDir: String,
        destRoot: String,
        progressTitle: String,
        doneItems: Int,
        totalItems: Int,
        report: (Progress) -> Unit,
    ): String {
        val knownSize = runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0).coerceAtLeast(0L) else 0L
            } ?: 0L
        }.getOrDefault(0L)
        val input = app.contentResolver.openInputStream(uri)
            ?: throw java.io.IOException(str(com.droid.wayfinder.R.string.import_error_cannot_read, name))
        val fs = repo.fs(destRoot)
        input.use { inp ->
            val (actualTarget, outStream) = if (fs is com.droid.wayfinder.data.DocFileSystem) {
                fs.openNewChildOutput(parentDir, name)
            } else {
                val target = FsPath.child(parentDir, name)
                target to fs.openOutput(target)
            }
            var failed = false
            try {
                outStream.apply {
                    try {
                        val buf = ByteArray(256 * 1024)
                        var written = 0L
                        var lastReportNs = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive() // cancellable (endless / huge streams)
                            val n = inp.read(buf)
                            if (n < 0) break
                            write(buf, 0, n)
                            written += n
                            val nowNs = System.nanoTime()
                            if (nowNs - lastReportNs >= 80_000_000L) {
                                report(
                                    Progress(
                                        title = progressTitle,
                                        doneBytes = written,
                                        totalBytes = knownSize,
                                        doneItems = doneItems,
                                        totalItems = totalItems,
                                        current = name,
                                    ),
                                )
                                lastReportNs = nowNs
                            }
                        }
                    } catch (t: Throwable) {
                        failed = true
                        (this as? com.droid.wayfinder.data.AbortableOutputStream)?.abort()
                        throw t
                    } finally {
                        runCatching { close() }
                    }
                }
            } catch (t: Throwable) {
                if (failed) {
                    runCatching { fs.delete(actualTarget) }
                }
                throw t
            }
            return actualTarget
        }
    }

    private fun onContentImportFinished(out: List<String>, dest: String, destDir: String) {
        if (out.isNotEmpty()) {
            record(Undo.Created(out))
            scanLocalMediaPaths(out)
            if (dest == FsPath.PHONE_ROOT) {
                navigate(destDir, select = out.first())
            }
            listOfNotNull(_state.value.active, _state.value.otherPane).firstOrNull { it.path == destDir || it.path == dest }?.let { t ->
                updateTab(t.id) { it.copy(selection = out.toSet()) }
            }
            toast(
                if (out.size == 1) {
                    str(com.droid.wayfinder.R.string.toast_copied_single_here, FsPath.name(out[0]))
                } else {
                    icuStr(com.droid.wayfinder.R.string.toast_copied_many_here_plural, out.size)
                },
            )
        }
    }

    /** content:// URIs of other apps only (never file://, never our own FileProvider). */
    private fun isImportable(uri: Uri): Boolean =
        uri.scheme.equals("content", ignoreCase = true) && !uri.authority.isNullOrBlank() && !LocalUriResolver.isOwnFileProvider(app, uri)

    // ---------------------------------------------------------------- undo / redo

    private fun syncUndo() = _state.update { it.copy(canUndo = undoStack.isNotEmpty(), canRedo = redoStack.isNotEmpty()) }

    /** Records a new user operation: it becomes undoable and invalidates the redo history. */
    private fun record(u: Undo) {
        undoStack.addLast(u)
        while (undoStack.size > 50) undoStack.removeFirst()
        redoStack.clear()
        syncUndo()
    }

    fun undo() {
        // Undoing a copy into a root folder deletes it for good, so that asks first.
        val copied = (undoStack.lastOrNull() as? Undo.Created)?.paths.orEmpty()
        if (copied.any(::needsRoot)) showDialog(Dialog.Delete(copied, root = true)) else undoLast()
    }

    private fun undoLast() = replay(undoStack, redoStack, str(com.droid.wayfinder.R.string.op_undoing))
    fun redo() = replay(redoStack, undoStack, str(com.droid.wayfinder.R.string.op_redoing))

    private fun replay(from: ArrayDeque<Undo>, to: ArrayDeque<Undo>, title: String) {
        val u = from.removeLastOrNull() ?: return
        if (u is Undo.SidebarModuleToggle) {
            setSidebarModuleVisible(u.module, u.previousVisible, withUndoToast = false)
            to.addLast(Undo.SidebarModuleToggle(u.module, !u.previousVisible))
            syncUndo()
            return
        }
        syncUndo()
        launchOp(
            title = title,
            work = { report -> reverse(u, report) },
            involvedPaths = undoInvolvedPaths(u),
        ) { inverse ->
            if (inverse != null) to.addLast(inverse)
            syncUndo()
            viewModelScope.launch(Dispatchers.IO) {
                com.droid.wayfinder.widget.CollectionWidgetProvider.refreshAll(app)
                com.droid.wayfinder.widget.ShortcutWidgetProvider.refreshAll(app)
            }
        }
    }

    private fun undoInvolvedPaths(u: Undo): List<String> = when (u) {
        is Undo.SidebarModuleToggle -> emptyList()
        is Undo.Renames -> u.pairs.flatMap { (from, to) -> listOf(from, to) }
        is Undo.Moves -> u.items.flatMap { listOf(it.source, it.target) }
        is Undo.TrashOp -> u.items.flatMap { listOf(it.original, it.trashed) }
        is Undo.Created -> u.paths
    }

    /** Reverses [u] on disk and returns the record that would reverse it again (null if not reversible). */
    private suspend fun reverse(u: Undo, report: (Progress) -> Unit): Undo? = when (u) {
        is Undo.SidebarModuleToggle -> {
            setSidebarModuleVisible(u.module, u.previousVisible, withUndoToast = false)
            Undo.SidebarModuleToggle(u.module, !u.previousVisible)
        }
        is Undo.Renames -> Undo.Renames(applyRenames(u.pairs.map { (from, to) -> to to from }))
        is Undo.Moves -> Undo.Moves(
            u.items.groupBy { FsPath.parent(it.source)!! }.flatMap { (dir, list) ->
                ops.transfer(list.map { it.target }, dir, true, Conflict.KeepBoth, report)
            }.also { back ->
                remapMarks(back.map { it.source to it.target })
                scanLocalMediaPaths(back.flatMap { listOf(it.source, it.target) })
            },
        )
        is Undo.TrashOp -> Undo.Created(
            u.items.map { trash.restore(it.trashed) }.also { restored -> scanLocalMediaPaths(restored) },
        )
        is Undo.Created -> {
            // Local items go to the Trash so the step can be redone; network items are deleted.
            val (remote, local) = u.paths.partition(FsPath::isRemote)
            if (remote.isNotEmpty()) ops.deletePermanently(remote, report)
            if (local.isEmpty()) null else Undo.TrashOp(
                trash.moveToTrash(local).also { trashed -> scanLocalMediaPaths(trashed.map { it.original }) },
            )
        }
    }

    // ---------------------------------------------------------------- servers (SMB, WebDAV, FTP)

    fun showConnectDialog(initial: ConnectConfig? = null) = showDialog(Dialog.Connect(initial))

    /** Connect dialog values for a saved server (the stored password is reused when the field is left empty). */
    fun connectConfigFor(sv: SavedServer) =
        ConnectConfig(
            sv.protocol, sv.host, sv.port, sv.path, sv.user, "", sv.domain, sv.guest, sv.alias,
            remember = sv.hasPassword || sv.guest,
            allowLegacy = sv.allowLegacy,
        )

    private fun liveFs(proto: Protocol): RemoteFileSystem = when {
        proto == Protocol.SMB -> smb
        proto.isWebDav -> dav
        else -> ftp
    }

    private fun disconnectKey(key: String) {
        val proto = if (key.contains("://")) RemoteUri.protocolOf(key) else Protocol.SMB
        proto?.let { liveFs(it).disconnect(key) }
    }

    /** Credentials from the dialog; an empty password falls back to the remembered one for the same user. */
    private fun effectiveCred(cfg: ConnectConfig): SmbCred {
        val c = cfg.cred
        if (cfg.guest || c.password.isNotEmpty() || c.user.isBlank()) return c
        val saved = servers.get(cfg.address.credKey)
        return if (saved != null && saved.user == c.user) c.copy(password = saved.password) else c
    }

    /** "Test connection": signs in on a throw-away connection and lists the location; returns the latency in ms. */
    suspend fun testConnection(cfg: ConnectConfig): Result<Long> = withContext(Dispatchers.IO) {
        val addr = cfg.address
        if (!RemoteUri.isValidHost(addr.host)) return@withContext Result.failure(java.io.IOException(str(com.droid.wayfinder.R.string.error_enter_valid_server)))
        if (LocalNetworkAccess.requiresPermission(addr.protocol, addr.host) && !LocalNetworkAccess.hasPermission(app)) {
            _state.update { it.copy(localNetworkPermissionGranted = false) }
            return@withContext Result.failure(LocalNetworkBlockedException(str(com.droid.wayfinder.R.string.local_network_tab_body)))
        }
        val cred = effectiveCred(cfg)
        val creds = CredentialProvider { cred }
        val fs: RemoteFileSystem = testConnectionFsFactoryOverride?.invoke(addr, creds) ?: when {
            addr.protocol == Protocol.SMB -> SmbFileSystem(creds, allowLegacyCheck = { cfg.allowLegacy })
            addr.protocol.isWebDav -> WebDavFileSystem(
                creds,
                app,
                allowCleartextCheck = { addr.protocol == Protocol.DAV || RemoteUri.isLoopbackCredKey(it) },
            )
            else -> FtpFileSystem(creds, allowCleartextServer = { addr.protocol == Protocol.FTP || RemoteUri.isLoopbackCredKey(it) })
        }
        val t0 = System.nanoTime()
        try {
            fs.list(addr.rootPath)
            Result.success((System.nanoTime() - t0) / 1_000_000)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RemoteAuthException) {
            Result.failure(java.io.IOException(str(if (cred.user.isBlank()) com.droid.wayfinder.R.string.error_server_needs_credentials else com.droid.wayfinder.R.string.error_sign_in_failed_creds)))
        } catch (e: Exception) {
            if (isLocalNetworkBlockedException(addr.rootPath, e)) {
                _state.update { it.copy(localNetworkPermissionGranted = false) }
                Result.failure(LocalNetworkBlockedException(str(com.droid.wayfinder.R.string.local_network_tab_body), e))
            } else {
                Result.failure(e)
            }
        } finally {
            runCatching { fs.disconnect(addr.credKey) }
        }
    }

    /** "Connect & Mount": remembers the server (alias, credentials), shows it in the sidebar and opens it. */
    fun connectMount(cfg: ConnectConfig) {
        val addr = cfg.address
        if (!RemoteUri.isValidHost(addr.host)) { toast(str(com.droid.wayfinder.R.string.toast_invalid_server_address)); return }
        returnToSettingsSection = null
        showDialog(null)
        val allowLegacy = addr.protocol == Protocol.SMB && cfg.allowLegacy
        val guest = if (addr.protocol == Protocol.SMB) (allowLegacy && cfg.guest) else cfg.guest
        val cred = effectiveCred(cfg.copy(guest = guest, allowLegacy = allowLegacy))
        servers.save(
            SavedServer(
                key = addr.credKey, user = cred.user, domain = cred.domain, hasPassword = false, protocol = addr.protocol,
                host = addr.host, port = addr.port, path = addr.path, alias = cfg.alias.trim(), guest = guest, mounted = true,
                allowLegacy = allowLegacy,
            ),
            cred, cfg.remember,
        )
        disconnectKey(addr.credKey)
        if (addr.protocol == Protocol.SMB) recentHosts += addr.authority
        refreshMounts()
        navigate(addr.rootPath)
        if (LocalNetworkAccess.requiresPermission(addr.protocol, addr.host) &&
            !LocalNetworkAccess.hasPermission(app) &&
            !_state.value.localNetworkPermissionPermanentlyDenied
        ) {
            requestLocalNetworkPermission(directPrompt = true, reloadTabId = tab.id)
        }
    }

    /**
     * Address bar input for remote locations (`smb://`, `\\server\share`, `dav(s)://`, `http(s)://`, `ftp(s)://`,
     * `saf://`). User info in the URL becomes session credentials. Returns false if [input] isn't an address.
     */
    fun openAddress(input: String): Boolean {
        val t = input.trim()
        if (t.isEmpty() || t.length > DirectoryIndex.MAX_PATH_CHARS) return false
        if (t.any { it == '\u0000' || it < ' ' || it == '\u007f' }) return false
        val pickerMode = _state.value.picker?.mode
        if (FsPath.isDoc(t) || FsPath.isPhone(t) || FsPath.isOneDrive(t) || FsPath.isDropbox(t)) {
            val resolved = resolveAddress(t, _state.value, allowPrimaryRelativeFallback = false) ?: return false
            if (!DirectoryIndex.isAllowedForPicker(resolved, pickerMode)) {
                toast(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
                setAddressEditing(false)
                return false
            }
            navigateValidatedFromAddress(resolved, allKnownRootPaths())
            return true
        }
        if (FsPath.isSaf(t)) {
            val rest = t.removePrefix("saf://").trim('/')
            val segs = rest.split('/').filter { it.isNotEmpty() }
            if (segs.isEmpty() || segs.size > FsPath.MAX_DEPTH ||
                segs.any { !FsPath.isSafeName(it) || it.contains('\\') || it.equals(".Wayfinder-Trash", ignoreCase = true) }
            ) {
                return false
            }
            val norm = "saf://${segs.joinToString("/")}"
            if (!DirectoryIndex.isAllowedForPicker(norm, pickerMode)) {
                toast(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
                setAddressEditing(false)
                return false
            }
            navigate(norm)
            return true
        }
        val a = RemoteUri.parse(t) ?: return false
        if (a.host == "." || a.host == "..") return false
        if (!DirectoryIndex.isAllowedForPicker(a.rootPath, pickerMode)) {
            toast(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
            setAddressEditing(false)
            return false
        }
        if (a.user != null) {
            val stored = servers.get(a.credKey)
            if (a.password != null || stored == null || stored.user != a.user) servers.putSession(a.credKey, SmbCred(a.user, a.password.orEmpty()))
            disconnectKey(a.credKey)
        }
        if (a.protocol == Protocol.SMB) { recentHosts += a.authority; _state.update { it.copy(network = networkEntries()) } }
        navigate(a.rootPath)
        return true
    }

    // ---------------------------------------------------------------- directory index & address autocomplete

    private fun allKnownRootPaths(s: AppState = _state.value): List<String> = buildList {
        s.roots.forEach { add(FsPath.normalize(it.path)) }
        s.mounts.forEach { add(FsPath.normalize(it.path)) }
        s.driveAccounts.filter { it.isMounted }.mapNotNull { it.mountPath }.forEach { add(FsPath.normalize(it)) }
        s.oneDriveAccounts.forEach { add(FsPath.normalize(it.rootPath)) }
        s.dropboxAccounts.forEach { add(FsPath.normalize(it.rootPath)) }
        s.pairedPhone?.takeIf { it.isMounted && it.path != FsPath.PHONE_ROOT }?.let { add(FsPath.normalize(it.path)) }
        if (s.phoneConnected) add(FsPath.PHONE_ROOT)
        s.linuxRootPath?.let { add(FsPath.normalize(it)) }
    }

    private fun isWithinKnownRoots(path: String, knownRoots: Collection<String>): Boolean {
        val norm = FsPath.normalize(path)
        val checkPath = if (FsPath.isLocal(norm)) FsPath.normalize(FsPath.zipSplit(norm)?.first ?: norm) else norm
        if (knownRoots.any { FsPath.isWithin(it, checkPath) }) return true
        if (FsPath.isDoc(checkPath)) {
            var cur = com.droid.wayfinder.data.SystemDocumentsBridge.parentOf(checkPath)
            var steps = 0
            while (cur != null && steps++ < FsPath.MAX_DEPTH) {
                val c = cur
                if (knownRoots.any { FsPath.isWithin(it, c) }) return true
                cur = com.droid.wayfinder.data.SystemDocumentsBridge.parentOf(c)
            }
        }
        return false
    }

    private fun seedKnownDirectories(s: AppState): List<IndexedDirectory> {
        val knownRoots = allKnownRootPaths(s)
        val pickerMode = s.picker?.mode
        return buildList {
            add(IndexedDirectory(FsPath.RECENTS_ROOT, str(com.droid.wayfinder.R.string.nav_recents), depth = 0, source = DirectorySource.VIRTUAL))
            add(IndexedDirectory(FsPath.STARRED_ROOT, str(com.droid.wayfinder.R.string.nav_starred), depth = 0, source = DirectorySource.VIRTUAL))
            add(IndexedDirectory(FsPath.TRASH_ROOT, str(com.droid.wayfinder.R.string.nav_trash), depth = 0, source = DirectorySource.VIRTUAL))
            add(IndexedDirectory(FsPath.SMB_ROOT, str(com.droid.wayfinder.R.string.palette_network), depth = 0, source = DirectorySource.VIRTUAL))
            if (s.phoneConnected || s.pairedPhone != null) {
                val phonePath = s.pairedPhone?.takeIf { it.isMounted && it.path != FsPath.PHONE_ROOT }?.path ?: FsPath.PHONE_ROOT
                add(IndexedDirectory(FsPath.normalize(phonePath), s.pairedPhone?.name ?: str(com.droid.wayfinder.R.string.settings_phone_title), depth = 0, source = DirectorySource.ROOT))
            }
            ColorTag.entries.forEach { tag ->
                add(IndexedDirectory(FsPath.tagPath(tag), str(tag.labelRes()), depth = 0, source = DirectorySource.VIRTUAL))
            }
            s.roots.forEach { r ->
                add(IndexedDirectory(FsPath.normalize(r.path), r.label, depth = 0, source = DirectorySource.ROOT))
            }
            s.mounts.forEach { m ->
                add(IndexedDirectory(FsPath.normalize(m.path), m.label, depth = 0, source = DirectorySource.ROOT))
            }
            s.driveAccounts.filter { it.isMounted }.forEach { acc ->
                acc.mountPath?.let { mp ->
                    add(IndexedDirectory(FsPath.normalize(mp), "Drive (${acc.email})", depth = 0, source = DirectorySource.ROOT))
                }
            }
            s.oneDriveAccounts.forEach { acc ->
                add(IndexedDirectory(FsPath.normalize(acc.rootPath), acc.sidebarTitle, depth = 0, source = DirectorySource.ROOT))
            }
            s.dropboxAccounts.forEach { acc ->
                add(IndexedDirectory(FsPath.normalize(acc.rootPath), acc.sidebarTitle, depth = 0, source = DirectorySource.ROOT))
            }
            s.linuxRootPath?.let { lp ->
                add(IndexedDirectory(FsPath.normalize(lp), str(com.droid.wayfinder.R.string.palette_linux_files), depth = 0, source = DirectorySource.ROOT))
            }
            s.recentFolders.forEach { rf ->
                val norm = FsPath.normalize(rf)
                val localCheck = FsPath.zipSplit(norm)?.first ?: norm
                if (!FsPath.isVirtual(norm) && !trash.isInTrash(norm) &&
                    DirectoryIndex.isIndexablePath(norm) &&
                    isWithinKnownRoots(norm, knownRoots) &&
                    (!FsPath.isLocal(localCheck) || !isLexicalPrivateLocalPath(localCheck))
                ) {
                    add(
                        IndexedDirectory(
                            path = norm,
                            name = FsPath.name(norm),
                            isHidden = hasHiddenSegment(norm),
                            depth = DirectoryIndex.depthRelativeToRoots(norm, knownRoots),
                            source = DirectorySource.RECENT,
                        ),
                    )
                }
            }
        }.filter { DirectoryIndex.isAllowedForPicker(it.path, pickerMode) }
    }

    /** Seeds known roots/recents immediately and launches a bounded background BFS across local storage roots. */
    fun refreshDirectoryIndex(force: Boolean = true) {
        val snapshotState = _state.value
        val seeds = seedKnownDirectories(snapshotState)
        if (!force) {
            val lastMs = lastDirectoryScanCompletedMs.get()
            val recentlyScanned = lastMs >= 0L && directoryScanClockMs() - lastMs < directoryScanMinIntervalMs
            if (snapshotState.directoryIndexing || recentlyScanned) {
                _state.update { s -> s.copy(directoryIndex = s.directoryIndex.withEntries(seeds)) }
                return
            }
        }
        val gen = directoryIndexGen.incrementAndGet()
        directoryIndexJob?.cancel()
        _state.update { s ->
            s.copy(
                directoryIndex = s.directoryIndex.withEntries(seeds),
                directoryIndexing = true,
            )
        }
        val localRoots = snapshotState.roots
            .map { it.path }
            .filter { FsPath.isLocalFile(it) && !isLexicalPrivateLocalPath(it) }
        val pinCandidates = snapshotState.pins
        val pickerMode = snapshotState.picker?.mode
        directoryIndexJob = viewModelScope.launch {
            try {
                val (pinnedDirs, scanned) = withContext(Dispatchers.IO) {
                    val ioCtx = kotlin.coroutines.coroutineContext
                    val overrideFs = FileRepository.localTestOverride
                    val rootPathsNow = allKnownRootPaths()
                    val pinsResolved = pinCandidates.mapNotNull { rawPin ->
                        val normPin = FsPath.normalize(rawPin)
                        if (!DirectoryIndex.isIndexablePath(normPin) ||
                            !DirectoryIndex.isAllowedForPicker(normPin, pickerMode) ||
                            FsPath.isVirtual(normPin) ||
                            FsPath.isZip(normPin) ||
                            trash.isInTrash(normPin) ||
                            !isWithinKnownRoots(normPin, rootPathsNow)
                        ) {
                            return@mapNotNull null
                        }
                        if (FsPath.isLocalFile(normPin) && isUnsafeLocalAddressTarget(normPin, rootPathsNow)) {
                            return@mapNotNull null
                        }
                        val isDir = when {
                            FsPath.isLocalFile(normPin) && overrideFs == null ->
                                runCatching {
                                    java.nio.file.Files.isDirectory(
                                        java.nio.file.Paths.get(normPin),
                                        java.nio.file.LinkOption.NOFOLLOW_LINKS,
                                    )
                                }.getOrDefault(false)
                            FsPath.isLocalFile(normPin) -> runCatching {
                                val st = overrideFs?.stat(normPin)
                                st?.isDir == true && !st.isLink
                            }.getOrDefault(false)
                            else -> true
                        }
                        if (!isDir) null
                        else IndexedDirectory(
                            path = normPin,
                            name = FsPath.name(normPin),
                            isHidden = hasHiddenSegment(normPin),
                            depth = DirectoryIndex.depthRelativeToRoots(normPin, rootPathsNow),
                            source = DirectorySource.PINNED,
                        )
                    }
                    val allowedWalkRoots = localRoots.filter { !isUnsafeLocalAddressTarget(it, rootPathsNow) }
                    val walked = DirectoryIndex.scanLocalRoots(
                        roots = allowedWalkRoots,
                        includeHidden = true,
                        listSubdirectories = overrideFs?.let { fs -> { dirPath -> fs.list(dirPath) } },
                        onShallowPass = { shallow ->
                            if (directoryIndexGen.get() == gen) {
                                val allowedShallow = shallow.filter { DirectoryIndex.isAllowedForPicker(it.path, pickerMode) }
                                _state.update { s -> s.copy(directoryIndex = s.directoryIndex.withEntries(pinsResolved + allowedShallow)) }
                            }
                        },
                        isActive = { ioCtx.isActive && directoryIndexGen.get() == gen },
                    )
                    pinsResolved to walked.filter { DirectoryIndex.isAllowedForPicker(it.path, pickerMode) }
                }
                if (directoryIndexGen.get() == gen) {
                    lastDirectoryScanCompletedMs.set(directoryScanClockMs())
                    _state.update { s ->
                        s.copy(directoryIndex = s.directoryIndex.withEntries(pinnedDirs + scanned))
                    }
                    if (_state.value.booklightSearchEnabled) syncBooklightIndex()
                }
            } finally {
                if (directoryIndexGen.get() == gen) {
                    _state.update { it.copy(directoryIndexing = false) }
                }
            }
        }
    }

    /**
     * Triggered while editing the address bar: when [input] contains `/` beneath a resolvable folder,
     * asynchronously lists that parent folder once per edit session so completion works at arbitrary depth.
     */
    fun onAddressInputChanged(input: String) {
        if (input.length > DirectoryIndex.MAX_PATH_CHARS) return
        val normalized = input.trim().replace('\\', '/')
        if (!normalized.contains('/')) return
        val parentInput = normalized.substringBeforeLast('/').trim()
        if (parentInput.isEmpty()) return
        val sNow = _state.value
        val knownRoots = allKnownRootPaths(sNow)
        val parentPath = resolveAddress(parentInput, sNow)
            ?: parentInput.takeIf { FsPath.isRemote(it) }
                ?.let(FsPath::normalize)
                ?.takeIf { norm -> isWithinKnownRoots(norm, knownRoots) }
            ?: return
        if (!DirectoryIndex.isIndexablePath(parentPath) ||
            !DirectoryIndex.isAllowedForPicker(parentPath, sNow.picker?.mode) ||
            FsPath.isVirtual(parentPath) ||
            FsPath.isZip(parentPath) ||
            trash.isInTrash(parentPath) ||
            !isWithinKnownRoots(parentPath, knownRoots)
        ) {
            return
        }
        if (FsPath.isLocal(parentPath) && isLexicalPrivateLocalPath(parentPath)) return
        if (parentPath in liveListedParents || parentPath == activeAddressSegmentParent) return
        val segGen = addressSegmentGen.incrementAndGet()
        addressSegmentJob?.cancel()
        activeAddressSegmentParent = parentPath
        val isRemoteParent = FsPath.isRemote(parentPath)
        val debounceMs = if (isRemoteParent) remoteAddressDebounceMs else 0L
        val timeoutMs = remoteAddressTimeoutMs
        addressSegmentJob = viewModelScope.launch {
            try {
                if (debounceMs > 0L) {
                    withContext(Dispatchers.Default) { kotlinx.coroutines.delay(debounceMs) }
                }
                val children = withContext(Dispatchers.IO) {
                    if (isRemoteParent) {
                        if (LocalNetworkAccess.requiresPermissionForServerPath(parentPath) && !LocalNetworkAccess.hasPermission(app)) {
                            null
                        } else {
                            kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                                runCatching { repo.list(parentPath) }.getOrNull()
                            }
                        }
                    } else if (isUnsafeLocalAddressTarget(parentPath, knownRoots)) {
                        null
                    } else {
                        runCatching { repo.list(parentPath) }.getOrNull()
                    }
                } ?: return@launch
                if (addressSegmentGen.get() == segGen) {
                    if (liveListedParents.size >= 256) {
                        liveListedParents.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
                    }
                    liveListedParents.add(parentPath)
                    _state.update { s ->
                        s.copy(directoryIndex = s.directoryIndex.withChildDirectories(parentPath, children, allKnownRootPaths(s)))
                    }
                }
            } finally {
                if (addressSegmentGen.get() == segGen) {
                    activeAddressSegmentParent = null
                }
            }
        }
    }

    private fun isLocalTargetAllowedForAddress(
        target: String,
        rootPathsSnap: Collection<String>,
        pickerMode: PickerMode? = _state.value.picker?.mode,
    ): Boolean {
        if (!DirectoryIndex.isAllowedForPicker(target, pickerMode)) return false
        val localPart = FsPath.normalize(FsPath.zipSplit(target)?.first ?: target)
        if (!FsPath.isLocal(localPart)) return true
        if (!isWithinKnownRoots(localPart, rootPathsSnap)) return false
        if (isUnsafeLocalAddressTarget(target, rootPathsSnap)) return false
        if ((pickerMode == PickerMode.OpenTree || pickerMode == PickerMode.CreateDocument) &&
            archiveTarget(target) != null
        ) {
            return false
        }
        return true
    }

    /** In root mode, the absolute local path typed in [input] when the normal address checks would refuse it. */
    private fun rootAddress(input: String): String? {
        if (!rootMode || !input.startsWith("/") || input.startsWith("//") || FsPath.isZip(input)) return null
        if (input.length > DirectoryIndex.MAX_PATH_CHARS || input.any { it < ' ' || it == '\u007f' }) return null
        val typed = File(FsPath.normalize(input)).normalize().path
        if (typed.split('/').any { it == ".." }) return null
        val p = storageName(typed)
        return p.takeIf { p != typed || needsRoot(p) }
    }

    private fun navigateValidatedFromAddress(target: String, rootPathsSnap: List<String>) {
        val pickerMode = _state.value.picker?.mode
        if (!DirectoryIndex.isAllowedForPicker(target, pickerMode)) {
            toast(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
            setAddressEditing(false)
            return
        }
        if (!FsPath.isLocal(target)) {
            navigate(target)
            return
        }
        val localPart = FsPath.normalize(FsPath.zipSplit(target)?.first ?: target)
        if (isLexicalPrivateLocalPath(localPart) || !isWithinKnownRoots(localPart, rootPathsSnap)) {
            toast(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
            setAddressEditing(false)
            return
        }
        viewModelScope.launch {
            val allowed = withContext(Dispatchers.IO) {
                isLocalTargetAllowedForAddress(target, rootPathsSnap, pickerMode)
            }
            if (allowed) {
                navigate(target)
            } else {
                toast(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
                setAddressEditing(false)
            }
        }
    }

    private fun isExplicitUncAddress(trimmed: String): Boolean {
        val rest = when {
            trimmed.startsWith("\\\\") -> trimmed.removePrefix("\\\\")
            trimmed.startsWith("//") -> trimmed.removePrefix("//")
            else -> return false
        }
        if (rest.isEmpty() || rest[0] == '/' || rest[0] == '\\') return false
        val auth = rest.substringBefore('/').substringBefore('\\')
        return auth.isNotEmpty() && auth != "." && auth != ".."
    }

    private fun isStrictlyLocalOrRestrictedAddressInput(trimmed: String, s: AppState): Boolean {
        if (isExplicitUncAddress(trimmed) || ADDRESS_SCHEME_REGEX.containsMatchIn(trimmed)) return false
        if (trimmed.startsWith("/") || trimmed.startsWith("~") || trimmed.startsWith("\\")) return true
        val slashNorm = trimmed.replace('\\', '/')
        val rawSegs = slashNorm.split('/').filter { it.isNotEmpty() }
        if (rawSegs.any { it == "." || it == ".." || it.equals(".Wayfinder-Trash", ignoreCase = true) }) return true
        if (DirectoryIndex.hasRestrictedAndroidAppSegment("/" + rawSegs.joinToString("/"))) return true
        if (slashNorm.equals("phone", ignoreCase = true) || slashNorm.startsWith("phone/", ignoreCase = true)) return true
        return s.rootLabels.values.any { label ->
            label.isNotBlank() && (
                slashNorm.equals(label, ignoreCase = true) ||
                    slashNorm.startsWith("$label/", ignoreCase = true)
                )
        }
    }

    private fun canBareInputFallbackToNetwork(trimmed: String, s: AppState, topLevelLocalExists: Boolean): Boolean {
        if (topLevelLocalExists) return false
        val firstSeg = trimmed.replace('\\', '/').substringBefore('/').trim()
        if (firstSeg.isEmpty() || firstSeg == "." || firstSeg == "..") return false
        if (firstSeg.equals("localhost", ignoreCase = true)) return true
        if (firstSeg.any { it == ':' || it == '@' || it == '[' || it == ']' }) return true
        if (!firstSeg.startsWith('.') && !firstSeg.endsWith('.') && !firstSeg.contains("..") && firstSeg.contains('.')) {
            return true
        }
        if (recentHosts.any { h ->
                h.equals(firstSeg, ignoreCase = true) ||
                    RemoteUri.splitAuthority(h, Protocol.SMB.defaultPort).first.equals(firstSeg, ignoreCase = true)
            }
        ) {
            return true
        }
        if (s.savedServers.any { sv ->
                sv.host.equals(firstSeg, ignoreCase = true) ||
                    sv.address.authority.equals(firstSeg, ignoreCase = true)
            }
        ) {
            return true
        }
        if (s.mounts.any { m ->
                !m.saf && RemoteUri.rootOf(m.path)?.substringAfter("://")?.let { auth ->
                    auth.equals(firstSeg, ignoreCase = true) ||
                        RemoteUri.splitAuthority(auth, Protocol.SMB.defaultPort).first.equals(firstSeg, ignoreCase = true)
                } == true
            }
        ) {
            return true
        }
        return s.network.any { e ->
            e.path.startsWith("smb://") && e.path.removePrefix("smb://").substringBefore('/').let { auth ->
                auth.isNotEmpty() && (
                    auth.equals(firstSeg, ignoreCase = true) ||
                        RemoteUri.splitAuthority(auth, Protocol.SMB.defaultPort).first.equals(firstSeg, ignoreCase = true)
                    )
            }
        }
    }

    /**
     * Submits the address bar on `Enter` / IME `Go`.
     * Navigates immediately to [suggestionPath] when highlighted, while still honoring exact existing paths
     * (such as direct file paths) when the user hasn't explicitly arrow-selected a lower suggestion.
     */
    fun submitAddressInput(rawInput: String, suggestionPath: String?, userPickedSuggestion: Boolean) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            setAddressEditing(false)
            return
        }
        val sNow = _state.value
        val pickerMode = sNow.picker?.mode
        val rootPathsSnap = allKnownRootPaths(sNow)
        if (userPickedSuggestion && suggestionPath != null) {
            navigateValidatedFromAddress(suggestionPath, rootPathsSnap)
            return
        }
        // Root mode opens typed paths the checks below refuse (/data, /system, Android/data, ...).
        rootAddress(trimmed)?.let { navigate(it); return }
        if (suggestionPath != null) {
            val direct = resolveAddress(trimmed, sNow)
            if (direct == null || FsPath.normalize(direct) == FsPath.normalize(suggestionPath)) {
                navigateValidatedFromAddress(suggestionPath, rootPathsSnap)
                return
            }
            if (FsPath.isVirtual(direct)) {
                navigateValidatedFromAddress(direct, rootPathsSnap)
                return
            }
            viewModelScope.launch {
                val chosen = withContext(Dispatchers.IO) {
                    val directOk = isLocalTargetAllowedForAddress(direct, rootPathsSnap, pickerMode) &&
                        runCatching { repo.fs(direct).exists(direct) }.getOrDefault(false)
                    if (directOk) direct
                    else if (isLocalTargetAllowedForAddress(suggestionPath, rootPathsSnap, pickerMode)) suggestionPath
                    else null
                }
                if (chosen != null) {
                    navigate(chosen)
                } else {
                    toast(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
                    setAddressEditing(false)
                }
            }
            return
        }
        val explicit = resolveAddress(trimmed, sNow, allowPrimaryRelativeFallback = false)
        if (explicit != null) {
            navigateValidatedFromAddress(explicit, rootPathsSnap)
            return
        }
        if (isStrictlyLocalOrRestrictedAddressInput(trimmed, sNow)) {
            toast(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
            setAddressEditing(false)
            return
        }
        val relCandidate = resolveAddress(trimmed, sNow, allowPrimaryRelativeFallback = true)
        if (relCandidate != null) {
            val localPart = FsPath.normalize(FsPath.zipSplit(relCandidate)?.first ?: relCandidate)
            if (!DirectoryIndex.isAllowedForPicker(relCandidate, pickerMode) ||
                (FsPath.isLocal(localPart) &&
                    (isLexicalPrivateLocalPath(localPart) || !isWithinKnownRoots(localPart, rootPathsSnap)))
            ) {
                toast(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
                setAddressEditing(false)
                return
            }
            val primaryRoot = sNow.primaryRootPath
            val firstSeg = trimmed.replace('\\', '/').substringBefore('/').trim()
            viewModelScope.launch {
                val (status, topLevelExists) = withContext(Dispatchers.IO) {
                    if (!isLocalTargetAllowedForAddress(relCandidate, rootPathsSnap, pickerMode)) {
                        -1 to false
                    } else if (runCatching { repo.fs(relCandidate).exists(relCandidate) }.getOrDefault(false)) {
                        1 to true
                    } else {
                        val topExists = primaryRoot != null && FsPath.isSafeName(firstSeg) &&
                            runCatching { repo.fs("$primaryRoot/$firstSeg").exists("$primaryRoot/$firstSeg") }.getOrDefault(false)
                        0 to topExists
                    }
                }
                when (status) {
                    1 -> navigate(relCandidate)
                    -1 -> {
                        toast(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
                        setAddressEditing(false)
                    }
                    else -> {
                        if (canBareInputFallbackToNetwork(trimmed, _state.value, topLevelExists)) {
                            if (!openAddress(trimmed)) {
                                setAddressEditing(false)
                            }
                        } else {
                            toast(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
                            setAddressEditing(false)
                        }
                    }
                }
            }
            return
        }
        if (isExplicitUncAddress(trimmed) || ADDRESS_SCHEME_REGEX.containsMatchIn(trimmed)) {
            if (!openAddress(trimmed)) {
                setAddressEditing(false)
            }
            return
        }
        val primaryRoot = sNow.primaryRootPath
        val firstSeg = trimmed.replace('\\', '/').substringBefore('/').trim()
        viewModelScope.launch {
            val topLevelExists = withContext(Dispatchers.IO) {
                primaryRoot != null && FsPath.isSafeName(firstSeg) &&
                    runCatching { repo.fs("$primaryRoot/$firstSeg").exists("$primaryRoot/$firstSeg") }.getOrDefault(false)
            }
            if (canBareInputFallbackToNetwork(trimmed, _state.value, topLevelExists)) {
                if (!openAddress(trimmed)) {
                    setAddressEditing(false)
                }
            } else {
                toast(str(com.droid.wayfinder.R.string.toast_cannot_open_location))
                setAddressEditing(false)
            }
        }
    }

    fun submitAuth(
        host: String,
        user: String,
        password: String,
        domain: String,
        remember: Boolean,
        allowLegacy: Boolean = false,
        guest: Boolean = false,
    ) {
        dismissDialog()
        val isSmb = !host.contains("://")
        val effectiveLegacy = isSmb && allowLegacy
        val effectiveGuest = if (isSmb) (effectiveLegacy && guest) else guest
        servers.put(
            host,
            SmbCred(if (effectiveGuest) "" else user, if (effectiveGuest) "" else password, if (effectiveGuest) "" else domain),
            remember,
            allowLegacy = if (isSmb) effectiveLegacy else null,
            guest = effectiveGuest,
        )
        disconnectKey(host)
        val root = if (host.contains("://")) host else "smb://$host"
        _state.update { s ->
            s.copy(tree = s.tree.copy(children = s.tree.children.filterKeys { !FsPath.isWithin(root, it) }))
        }
        (_state.value.tabs + listOfNotNull(_state.value.secondary)).filter { FsPath.isWithin(root, it.path) }.forEach { load(it.id) }
        _state.value.tree.expanded.filter { FsPath.isWithin(root, it) }.forEach { ensureChildren(it, force = true) }
        refreshMounts()
    }

    fun forgetServer(host: String) {
        val root = if (host.contains("://")) host else "smb://$host"
        servers.forget(host); disconnectKey(host); recentHosts.remove(host)
        leave(root)
        refreshMounts()
        if (_state.value.booklightSearchEnabled) syncBooklightIndex(debounceMs = 0L)
    }

    /** Sends tabs showing [root] (or below) back to Network and prunes the sidebar tree. */
    private fun leave(root: String) {
        pruneBooklightVisitedWithin(root)
        val s = _state.value
        (s.tabs + listOfNotNull(s.secondary)).filter { FsPath.isWithin(root, it.path) }.forEach { navigate(FsPath.SMB_ROOT, it.id) }
        _state.update { st ->
            st.copy(
                tree = st.tree.copy(
                    children = st.tree.children.filterKeys { !FsPath.isWithin(root, it) },
                    expanded = st.tree.expanded.filterTo(HashSet()) { !FsPath.isWithin(root, it) },
                ),
                recentFolders = st.recentFolders.filter { !FsPath.isWithin(root, it) },
                directoryIndex = st.directoryIndex.removedWithin(root),
            )
        }
    }

    /** Eject: disconnects and hides a mount (saved servers stay available in the Connect dialog). */
    fun eject(m: Mount) {
        if (m.saf) unmountSaf(m.key) else { servers.setMounted(m.key, false); disconnectKey(m.key) }
        leave(m.path)
        refreshMounts()
        if (_state.value.booklightSearchEnabled) syncBooklightIndex(debounceMs = 0L)
        toast(if (m.saf) str(com.droid.wayfinder.R.string.toast_unmounted_label, m.label) else str(com.droid.wayfinder.R.string.toast_disconnected_label, m.label))
    }

    /** Forget: removes the mount and any remembered credentials. */
    fun forgetMount(m: Mount) {
        if (m.saf) unmountSaf(m.key) else { servers.forget(m.key); disconnectKey(m.key); recentHosts.remove(m.key) }
        val rootToLeave = if (!m.saf) (RemoteUri.rootOf(m.path) ?: m.path) else m.path
        leave(rootToLeave)
        refreshMounts()
        if (_state.value.booklightSearchEnabled) syncBooklightIndex(debounceMs = 0L)
    }

    // ---------------------------------------------------------------- cloud / SAF mounts, Google Drive & Microsoft OneDrive

    fun openExternalUrl(url: String) {
        if (url.isNotBlank()) emit(UiEvent.OpenExternalUrl(url))
    }

    fun showConnectOneDriveDialog(reauthAccountId: String? = null) {
        val cur = _state.value.dialog
        returnToSettingsSection = (cur as? Dialog.Settings)?.initialSection
        oneDriveAuthJob?.cancel()
        oneDriveAuthJob = null
        dropboxAuthJob?.cancel()
        dropboxAuthJob = null
        val savedClientId = reauthAccountId?.let { oneDriveStore.getAccount(it)?.clientId }
            ?.takeIf { it.isNotBlank() }
            ?: oneDriveStore.defaultClientId
        _state.update {
            it.copy(
                dialog = Dialog.ConnectOneDrive(reauthAccountId),
                oneDriveDefaultClientId = savedClientId,
                oneDriveSigningIn = false,
                oneDriveAuthError = null,
                oneDriveDeviceSession = null,
                compactSidebarOpen = false,
            )
        }
    }

    fun dismissOneDriveDialog() {
        oneDriveAuthJob?.cancel()
        oneDriveAuthJob = null
        val back = returnToSettingsSection
        returnToSettingsSection = null
        _state.update {
            it.copy(
                dialog = back?.let { sec -> Dialog.Settings(sec) },
                oneDriveSigningIn = false,
                oneDriveAuthError = null,
                oneDriveDeviceSession = null,
            )
        }
    }

    fun cancelOneDriveSignIn() {
        oneDriveAuthJob?.cancel()
        oneDriveAuthJob = null
        _state.update {
            it.copy(
                oneDriveSigningIn = false,
                oneDriveDeviceSession = null,
            )
        }
    }

    fun startOneDriveBrowserSignIn(clientId: String, aliasLabel: String) {
        val cid = clientId.trim()
        if (!OneDriveAuthManager.isValidClientId(cid)) {
            _state.update { it.copy(oneDriveAuthError = str(com.droid.wayfinder.R.string.error_onedrive_invalid_client_id)) }
            return
        }
        oneDriveStore.defaultClientId = cid
        oneDriveAuthJob?.cancel()
        _state.update {
            it.copy(
                oneDriveDefaultClientId = cid,
                oneDriveSigningIn = true,
                oneDriveAuthError = null,
                oneDriveDeviceSession = null,
            )
        }
        oneDriveAuthJob = viewModelScope.launch {
            try {
                val account = withContext(Dispatchers.IO) {
                    oneDriveAuth.authorizeViaLoopback(
                        clientIdInput = cid,
                        aliasLabel = aliasLabel,
                        onLaunchBrowser = { url -> emit(UiEvent.OpenExternalUrl(url)) },
                    )
                }
                onOneDriveAccountConnected(account)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        oneDriveSigningIn = false,
                        oneDriveAuthError = e.message ?: str(com.droid.wayfinder.R.string.error_onedrive_sign_in_failed),
                    )
                }
            }
        }
    }

    fun startOneDriveDeviceCodeSignIn(clientId: String, aliasLabel: String) {
        val cid = clientId.trim()
        if (!OneDriveAuthManager.isValidClientId(cid)) {
            _state.update { it.copy(oneDriveAuthError = str(com.droid.wayfinder.R.string.error_onedrive_invalid_client_id)) }
            return
        }
        oneDriveStore.defaultClientId = cid
        oneDriveAuthJob?.cancel()
        _state.update {
            it.copy(
                oneDriveDefaultClientId = cid,
                oneDriveSigningIn = true,
                oneDriveAuthError = null,
                oneDriveDeviceSession = null,
            )
        }
        oneDriveAuthJob = viewModelScope.launch {
            try {
                val session = withContext(Dispatchers.IO) { oneDriveAuth.startDeviceCode(cid) }
                _state.update { it.copy(oneDriveDeviceSession = session) }
                val account = withContext(Dispatchers.IO) {
                    oneDriveAuth.pollDeviceCode(
                        session = session,
                        aliasLabel = aliasLabel,
                    )
                }
                onOneDriveAccountConnected(account)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        oneDriveSigningIn = false,
                        oneDriveAuthError = e.message ?: str(com.droid.wayfinder.R.string.error_onedrive_device_code_failed),
                    )
                }
            }
        }
    }

    private fun onOneDriveAccountConnected(account: OneDriveAccount) {
        onedrive.disconnect(account.accountId)
        returnToSettingsSection = null
        _state.update {
            it.copy(
                dialog = null,
                oneDriveSigningIn = false,
                oneDriveAuthError = null,
                oneDriveDeviceSession = null,
            )
        }
        refreshMounts()
        val matchingTabs = (_state.value.tabs + listOfNotNull(_state.value.secondary))
            .filter { FsPath.isWithin(account.rootPath, it.path) }
        if (matchingTabs.isNotEmpty()) {
            matchingTabs.forEach { load(it.id) }
        } else {
            navigate(account.rootPath)
        }
        toast(str(com.droid.wayfinder.R.string.toast_onedrive_connected, account.sidebarTitle))
    }

    fun signOutOneDrive(accountId: String) {
        val acc = oneDriveStore.getAccount(accountId)
        val rootPath = acc?.rootPath ?: "${RemoteUri.ONEDRIVE_SCHEME}://${OneDriveAccountStore.sanitizeAccountKey(accountId)}"
        oneDriveStore.remove(accountId)
        onedrive.disconnect(accountId)
        pruneBooklightVisitedWithin(rootPath)
        val fallback = roots().firstOrNull()?.path ?: FsPath.RECENTS_ROOT
        val s = _state.value
        (s.tabs + listOfNotNull(s.secondary))
            .filter { FsPath.isWithin(rootPath, it.path) }
            .forEach { navigate(fallback, it.id) }
        _state.update { st ->
            st.copy(
                tree = st.tree.copy(
                    children = st.tree.children.filterKeys { !FsPath.isWithin(rootPath, it) },
                    expanded = st.tree.expanded.filterTo(HashSet()) { !FsPath.isWithin(rootPath, it) },
                ),
                recentFolders = st.recentFolders.filter { !FsPath.isWithin(rootPath, it) },
                directoryIndex = st.directoryIndex.removedWithin(rootPath),
            )
        }
        refreshMounts()
        if (_state.value.booklightSearchEnabled) syncBooklightIndex(debounceMs = 0L)
        toast(str(com.droid.wayfinder.R.string.toast_onedrive_signed_out, acc?.sidebarTitle ?: accountId))
    }

    fun refreshOneDriveQuota(accountId: String) {
        viewModelScope.launch {
            val updated = withContext(Dispatchers.IO) {
                runCatching { oneDriveAuth.refreshAccountQuota(accountId) }.getOrNull()
            }
            refreshMounts()
            if (updated != null) {
                toast("${updated.sidebarTitle}: ${updated.sidebarSubtitle}")
            } else {
                toast(str(com.droid.wayfinder.R.string.toast_onedrive_quota_failed))
            }
        }
    }

    fun openInOneDriveWeb(path: String) {
        viewModelScope.launch {
            val url = withContext(Dispatchers.IO) {
                runCatching { onedrive.resolveWebUrl(path) }.getOrNull()
            }
            if (!url.isNullOrBlank()) {
                emit(UiEvent.OpenExternalUrl(url))
            } else {
                toast(str(com.droid.wayfinder.R.string.toast_onedrive_link_failed))
            }
        }
    }

    fun showConnectDropboxDialog(reauthAccountId: String? = null) {
        val cur = _state.value.dialog
        returnToSettingsSection = (cur as? Dialog.Settings)?.initialSection
        oneDriveAuthJob?.cancel()
        oneDriveAuthJob = null
        dropboxAuthJob?.cancel()
        dropboxAuthJob = null
        val savedAppKey = reauthAccountId?.let { dropboxStore.getAccount(it)?.appKey }
            ?.takeIf { it.isNotBlank() }
            ?: dropboxStore.defaultAppKey
        _state.update {
            it.copy(
                dialog = Dialog.ConnectDropbox(reauthAccountId),
                dropboxDefaultAppKey = savedAppKey,
                dropboxSigningIn = false,
                dropboxAuthError = null,
                dropboxCodeSession = null,
                compactSidebarOpen = false,
            )
        }
    }

    fun dismissDropboxDialog() {
        dropboxAuthJob?.cancel()
        dropboxAuthJob = null
        val back = returnToSettingsSection
        returnToSettingsSection = null
        _state.update {
            it.copy(
                dialog = back?.let { sec -> Dialog.Settings(sec) },
                dropboxSigningIn = false,
                dropboxAuthError = null,
                dropboxCodeSession = null,
            )
        }
    }

    fun cancelDropboxSignIn() {
        dropboxAuthJob?.cancel()
        dropboxAuthJob = null
        _state.update {
            it.copy(
                dropboxSigningIn = false,
            )
        }
    }

    fun startDropboxBrowserSignIn(appKey: String, aliasLabel: String) {
        val key = appKey.trim()
        if (!DropboxAuthManager.isValidAppKey(key)) {
            _state.update { it.copy(dropboxAuthError = str(com.droid.wayfinder.R.string.error_dropbox_invalid_app_key)) }
            return
        }
        val reauthAccountId = (_state.value.dialog as? Dialog.ConnectDropbox)?.reauthAccountId
        val forceReapprove = reauthAccountId != null || dropboxStore.accounts().isNotEmpty()
        dropboxStore.defaultAppKey = key
        dropboxAuthJob?.cancel()
        _state.update {
            it.copy(
                dropboxDefaultAppKey = key,
                dropboxSigningIn = true,
                dropboxAuthError = null,
                dropboxCodeSession = null,
            )
        }
        dropboxAuthJob = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    dropboxAuth.authorizeViaRedirectResult(
                        appKeyInput = key,
                        aliasLabel = aliasLabel,
                        reauthAccountId = reauthAccountId,
                        forceReapprove = forceReapprove,
                        onLaunchBrowser = { url -> emit(UiEvent.OpenExternalUrl(url)) },
                    )
                }
                onDropboxAccountConnected(result.account, result.migratedFromAccountId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        dropboxSigningIn = false,
                        dropboxAuthError = e.message ?: str(com.droid.wayfinder.R.string.error_dropbox_sign_in_failed),
                    )
                }
            }
        }
    }

    fun startDropboxCodePasteSession(appKey: String) {
        val key = appKey.trim()
        if (!DropboxAuthManager.isValidAppKey(key)) {
            _state.update { it.copy(dropboxAuthError = str(com.droid.wayfinder.R.string.error_dropbox_invalid_app_key)) }
            return
        }
        val reauthAccountId = (_state.value.dialog as? Dialog.ConnectDropbox)?.reauthAccountId
        val forceReapprove = reauthAccountId != null || dropboxStore.accounts().isNotEmpty()
        try {
            val session = dropboxAuth.startCodePasteSession(key, forceReapprove = forceReapprove)
            _state.update {
                it.copy(
                    dropboxDefaultAppKey = key,
                    dropboxAuthError = null,
                    dropboxCodeSession = session,
                )
            }
            emit(UiEvent.OpenExternalUrl(session.authorizeUrl))
        } catch (e: Exception) {
            _state.update {
                it.copy(dropboxAuthError = e.message ?: str(com.droid.wayfinder.R.string.error_dropbox_start_failed))
            }
        }
    }

    fun completeDropboxCodePasteSignIn(pastedCode: String, aliasLabel: String) {
        val session = _state.value.dropboxCodeSession
        if (session == null) {
            _state.update { it.copy(dropboxAuthError = str(com.droid.wayfinder.R.string.error_dropbox_request_code_first)) }
            return
        }
        val code = pastedCode.trim()
        if (!DropboxAuthManager.isValidAuthorizationCode(code)) {
            _state.update { it.copy(dropboxAuthError = str(com.droid.wayfinder.R.string.error_dropbox_paste_valid_code)) }
            return
        }
        val reauthAccountId = (_state.value.dialog as? Dialog.ConnectDropbox)?.reauthAccountId
        dropboxAuthJob?.cancel()
        _state.update {
            it.copy(
                dropboxSigningIn = true,
                dropboxAuthError = null,
            )
        }
        dropboxAuthJob = viewModelScope.launch {
            try {
                val result = dropboxAuth.completeCodePasteSignInResult(
                    session = session,
                    pastedCode = code,
                    aliasLabel = aliasLabel,
                    reauthAccountId = reauthAccountId,
                )
                onDropboxAccountConnected(result.account, result.migratedFromAccountId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        dropboxSigningIn = false,
                        dropboxAuthError = e.message ?: str(com.droid.wayfinder.R.string.error_dropbox_code_verify_failed),
                    )
                }
            }
        }
    }

    private fun onDropboxAccountConnected(account: DropboxAccount, migratedFromAccountId: String? = null) {
        dropbox.disconnect(account.accountId)
        if (!migratedFromAccountId.isNullOrBlank() && migratedFromAccountId != account.accountId) {
            remapDropboxAccountPaths(migratedFromAccountId, account.accountId)
        }
        returnToSettingsSection = null
        _state.update {
            it.copy(
                dialog = null,
                dropboxSigningIn = false,
                dropboxAuthError = null,
                dropboxCodeSession = null,
            )
        }
        refreshMounts()
        val matchingTabs = (_state.value.tabs + listOfNotNull(_state.value.secondary))
            .filter { FsPath.isWithin(account.rootPath, it.path) }
        if (matchingTabs.isNotEmpty()) {
            matchingTabs.forEach { load(it.id) }
        } else {
            navigate(account.rootPath)
        }
        toast(str(com.droid.wayfinder.R.string.toast_dropbox_connected, account.sidebarTitle))
    }

    private fun migrateLegacyDropboxAccounts() {
        val legacyIds = _state.value.dropboxAccounts.filter { it.isLegacyKey }.map { it.accountId }
        if (legacyIds.isEmpty()) return
        viewModelScope.launch {
            var anyMigrated = false
            val tabsToReload = LinkedHashSet<Long>()
            for (oldId in legacyIds) {
                val migrated = withContext(Dispatchers.IO) {
                    runCatching { dropboxAuth.migrateLegacyAccount(oldId) }.getOrNull()
                }
                if (migrated != null && migrated.accountId != oldId) {
                    tabsToReload += remapDropboxAccountPaths(oldId, migrated.accountId, dismissIdleReauthDialog = true)
                    anyMigrated = true
                }
            }
            if (anyMigrated) refreshMounts()
            tabsToReload.forEach { load(it) }
        }
    }

    internal fun remapDropboxAccountPaths(
        oldAccountId: String,
        newAccountId: String,
        dismissIdleReauthDialog: Boolean = false,
    ): List<Long> {
        val oldKey = DropboxAccountStore.sanitizeAccountKey(oldAccountId)
        val newKey = DropboxAccountStore.sanitizeAccountKey(newAccountId)
        if (oldKey.isEmpty() || newKey.isEmpty() || oldKey == newKey) return emptyList()
        val oldRoot = "${RemoteUri.DROPBOX_SCHEME}://$oldKey"
        val newRoot = "${RemoteUri.DROPBOX_SCHEME}://$newKey"
        val tabsToReload = (_state.value.tabs + listOfNotNull(_state.value.secondary))
            .filter { FsPath.isWithin(oldRoot, it.path) && (it.loading || it.error != null) }
            .map { it.id }
        fun rewrite(p: String): String = when {
            p == oldRoot -> newRoot
            p.startsWith("$oldRoot/") -> newRoot + p.substring(oldRoot.length)
            else -> p
        }
        fun rewriteEntry(e: FileEntry): FileEntry {
            val mapped = rewrite(e.path)
            return if (mapped == e.path) e else e.copy(path = mapped)
        }
        fun rewriteTab(t: TabState): TabState = t.copy(
            path = rewrite(t.path),
            back = t.back.map(::rewrite),
            forward = t.forward.map(::rewrite),
            entries = t.entries.map(::rewriteEntry),
            selection = t.selection.mapTo(LinkedHashSet(), ::rewrite),
            anchor = t.anchor?.let(::rewrite),
            focused = t.focused?.let(::rewrite),
            searchResults = t.searchResults?.map(::rewriteEntry),
            error = t.error?.let { err ->
                val mappedHost = err.authHost?.let(::rewrite)
                if (mappedHost == err.authHost) err else err.copy(authHost = mappedHost)
            },
        )
        dropbox.disconnect(oldKey)
        _state.update { st ->
            val matchingDialog = (st.dialog as? Dialog.ConnectDropbox)
                ?.takeIf { it.reauthAccountId?.let(DropboxAccountStore::sanitizeAccountKey) == oldKey }
            val updatedDialog = when {
                matchingDialog == null -> st.dialog
                dismissIdleReauthDialog && !st.dropboxSigningIn && st.dropboxCodeSession == null -> null
                else -> Dialog.ConnectDropbox(newKey)
            }
            st.copy(
                tabs = st.tabs.map(::rewriteTab),
                secondary = st.secondary?.let(::rewriteTab),
                tree = st.tree.copy(
                    expanded = st.tree.expanded.mapTo(HashSet(), ::rewrite),
                    loading = st.tree.loading.mapTo(HashSet(), ::rewrite),
                    children = st.tree.children.entries.associate { (k, v) -> rewrite(k) to v.map(::rewriteEntry) },
                ),
                recentFolders = st.recentFolders.map(::rewrite).distinct(),
                closedTabs = st.closedTabs.map(::rewrite),
                clipboard = st.clipboard?.let { cb -> cb.copy(paths = cb.paths.map(::rewrite)) },
                dialog = updatedDialog,
                dropboxAccounts = dropboxStore.accounts(),
            )
        }
        val savedTabs = settings.tabs
        if (savedTabs.isNotEmpty()) {
            val updatedTabs = savedTabs.map(::rewrite)
            if (updatedTabs != savedTabs) settings.tabs = updatedTabs
        }
        if (secondaryWindow && picker == null) {
            handle[STATE_SECONDARY_TABS] = ArrayList(_state.value.tabs.map { it.path })
        }
        remapMarks(listOf(oldRoot to newRoot), preserveShortcutLabels = true)
        return tabsToReload
    }

    fun signOutDropbox(accountId: String) {
        val acc = dropboxStore.getAccount(accountId)
        val rootPath = acc?.rootPath ?: "${RemoteUri.DROPBOX_SCHEME}://${DropboxAccountStore.sanitizeAccountKey(accountId)}"
        dropboxStore.remove(accountId)
        dropbox.disconnect(accountId)
        pruneBooklightVisitedWithin(rootPath)
        val fallback = roots().firstOrNull()?.path ?: FsPath.RECENTS_ROOT
        val s = _state.value
        (s.tabs + listOfNotNull(s.secondary))
            .filter { FsPath.isWithin(rootPath, it.path) }
            .forEach { navigate(fallback, it.id) }
        _state.update { st ->
            st.copy(
                tree = st.tree.copy(
                    children = st.tree.children.filterKeys { !FsPath.isWithin(rootPath, it) },
                    expanded = st.tree.expanded.filterTo(HashSet()) { !FsPath.isWithin(rootPath, it) },
                ),
                recentFolders = st.recentFolders.filter { !FsPath.isWithin(rootPath, it) },
                directoryIndex = st.directoryIndex.removedWithin(rootPath),
            )
        }
        refreshMounts()
        if (_state.value.booklightSearchEnabled) syncBooklightIndex(debounceMs = 0L)
        toast(str(com.droid.wayfinder.R.string.toast_dropbox_signed_out, acc?.sidebarTitle ?: str(com.droid.wayfinder.R.string.dropbox_section)))
    }

    fun refreshDropboxQuota(accountId: String) {
        val oldKey = DropboxAccountStore.sanitizeAccountKey(accountId)
        viewModelScope.launch {
            val updated = withContext(Dispatchers.IO) {
                runCatching { dropboxAuth.refreshAccountQuota(accountId) }.getOrNull()
            }
            val tabsToReload = if (updated != null && updated.accountId != oldKey) {
                remapDropboxAccountPaths(oldKey, updated.accountId)
            } else {
                emptyList()
            }
            refreshMounts()
            tabsToReload.forEach { load(it) }
            if (updated != null) {
                toast("${updated.sidebarTitle}: ${updated.sidebarSubtitle}")
            } else {
                toast(str(com.droid.wayfinder.R.string.toast_dropbox_quota_failed))
            }
        }
    }

    fun openInDropboxWeb(path: String) {
        viewModelScope.launch {
            val url = withContext(Dispatchers.IO) {
                runCatching { dropbox.resolveWebUrl(path) }.getOrNull()
            }
            if (!url.isNullOrBlank()) {
                emit(UiEvent.OpenExternalUrl(url))
            } else {
                toast(str(com.droid.wayfinder.R.string.toast_dropbox_link_failed))
            }
        }
    }

    fun requestGoogleAccountSignIn() {
        pendingLinkDriveSqlId = null
        pendingLinkMountId = null
        reopenSafTipAfterAccountPick = false
        setCompactSidebarOpen(false)
        emit(UiEvent.PickGoogleAccount())
    }

    fun requestAddGoogleAccount(reopenMountTip: Boolean = false) {
        pendingLinkDriveSqlId = null
        pendingLinkMountId = null
        reopenSafTipAfterAccountPick = reopenMountTip
        setCompactSidebarOpen(false)
        if (reopenMountTip && _state.value.dialog is Dialog.SafMountTip) {
            dismissDialog()
        }
        emit(UiEvent.PickGoogleAccount())
    }

    fun requestMountDriveFolder() {
        val firstLinked = _state.value.driveAccounts.firstOrNull { it.isAccountLinked }?.email
        if (firstLinked == null) {
            requestGoogleAccountSignIn()
        } else {
            requestMountSaf(firstLinked)
        }
    }

    fun selectSafMountTipAccount(email: String) {
        if (email.isNotBlank()) {
            showDialog(Dialog.SafMountTip(email))
        }
    }

    fun requestLinkDriveAccount(acc: com.droid.wayfinder.data.DriveAccount) {
        val sqlId = acc.unlinkedSqlId?.takeIf { it.isNotBlank() }
        val mountId = acc.mountPath?.takeIf { it.startsWith("saf://") }?.removePrefix("saf://")
        pendingLinkDriveSqlId = sqlId
        pendingLinkMountId = mountId
        reopenSafTipAfterAccountPick = false
        setCompactSidebarOpen(false)
        val folderTitle = acc.title.substringAfterLast('·').trim().ifEmpty { str(com.droid.wayfinder.R.string.google_drive_section) }
        emit(UiEvent.PickGoogleAccount(promptText = str(com.droid.wayfinder.R.string.google_drive_choose_owner_prompt, folderTitle)))
    }

    fun onGoogleAccountPickCancelled() {
        pendingLinkDriveSqlId = null
        pendingLinkMountId = null
        reopenSafTipAfterAccountPick = false
    }

    fun onGoogleAccountPicked(email: String?) {
        val linkSqlId = pendingLinkDriveSqlId
        val linkMountId = pendingLinkMountId
        val reopenTip = reopenSafTipAfterAccountPick
        pendingLinkDriveSqlId = null
        pendingLinkMountId = null
        reopenSafTipAfterAccountPick = false

        val cleanEmail = email?.trim()?.takeIf { it.isNotBlank() }
        if (cleanEmail != null && (linkSqlId != null || linkMountId != null)) {
            val (_, emailToSqlId) = GoogleDriveManager.buildAccountRootMappings(app, safMounts, settings.driveAccountRoots)
            val existingSqlId = emailToSqlId[cleanEmail.lowercase()]
            if (linkSqlId != null && existingSqlId != null && existingSqlId != linkSqlId) {
                refreshMounts()
                toast(str(com.droid.wayfinder.R.string.toast_drive_account_conflict, cleanEmail))
                return
            }
            synchronized(safMountsLock) {
                if (linkSqlId != null) {
                    settings.driveAccountRoots = settings.driveAccountRoots + (linkSqlId to cleanEmail)
                }
                val updated = settings.safMounts.map { m ->
                    val mSqlId = GoogleDriveManager.extractDriveAccountRootId(m.uri)
                    val matches = (linkSqlId != null && mSqlId == linkSqlId) || (linkSqlId == null && m.id == linkMountId)
                    if (matches) {
                        val subfolder = GoogleDriveManager.extractDriveSubfolderName(m.label, cleanEmail)
                        m.copy(label = GoogleDriveManager.buildDriveSafLabel(subfolder, cleanEmail))
                    } else {
                        m
                    }
                }
                safMounts = updated
                settings.safMounts = updated
            }
            refreshMounts()
            toast(str(com.droid.wayfinder.R.string.toast_drive_account_linked, cleanEmail))
            return
        }

        refreshMounts()
        if (cleanEmail != null) {
            if (reopenTip) {
                showDialog(Dialog.SafMountTip(cleanEmail))
                return
            }
            val existing = _state.value.driveAccounts.firstOrNull { it.email.equals(cleanEmail, ignoreCase = true) }
            if (existing != null && existing.isMounted && existing.mountPath != null) {
                navigate(existing.mountPath)
            } else {
                requestMountSaf(cleanEmail)
            }
        }
    }

    fun openDriveAccount(acc: com.droid.wayfinder.data.DriveAccount) {
        if (acc.isMounted && acc.mountPath != null) {
            navigate(acc.mountPath)
        } else if (acc.isAccountLinked) {
            requestMountSaf(acc.email)
        } else {
            requestLinkDriveAccount(acc)
        }
    }

    fun openPairedPhone(phone: com.droid.wayfinder.data.PairedPhone) {
        if (phone.isMounted && phone.path != FsPath.PHONE_ROOT) {
            navigate(phone.path)
        } else {
            navigate(FsPath.PHONE_ROOT)
        }
    }

    fun requestMountPhoneStorage(phone: com.droid.wayfinder.data.PairedPhone? = _state.value.pairedPhone) {
        setCompactSidebarOpen(false)
        // QuickAccessDocumentsProvider omits FLAG_SUPPORTS_IS_CHILD on user builds, so folder-tree
        // mounting via ACTION_OPEN_DOCUMENT_TREE targets MTP (or another tree-capable provider).
        val targetAuth = phone?.authority?.takeIf { it != PhoneDetector.QUICK_ACCESS_AUTHORITY }
            ?: PhoneDetector.MTP_AUTHORITY
        if (PhoneDetector.isMtpAuthority(targetAuth) && GooglebookEcosystem.isUsbFileTransferDisallowed(app)) {
            return
        }
        // Only pass a valid 2-segment DocumentsContract.buildRootUri(authority, rootId) when a concrete
        // rootId is discoverable; passing 1-segment buildRootsUri causes DocumentsUI to fall back to its
        // last-accessed folder (e.g. Movies).
        val initialUri = runCatching {
            val root = com.droid.wayfinder.data.SystemDocumentsBridge.discoverRoots(app)
                .firstOrNull { it.authority == targetAuth && it.rootId.isNotBlank() }
            root?.let { android.provider.DocumentsContract.buildRootUri(targetAuth, it.rootId) }
        }.getOrNull()
        emit(UiEvent.PickDocumentTree(initialUri = initialUri))
    }

    fun openCrossDevicePhoneInSystemFiles() {
        setCompactSidebarOpen(false)
        emit(UiEvent.OpenSystemPhoneFiles)
    }

    fun requestImportFromPhone() {
        setCompactSidebarOpen(false)
        val initialUri = PhoneDetector.buildInitialQuickAccessRootUri(settings.lastQuickAccessRootId)
        emit(UiEvent.ImportPhoneDocuments(initialUri = initialUri))
    }

    fun requestMountLinuxFiles() {
        setCompactSidebarOpen(false)
        val auth = _state.value.linuxProviderAuthority
            ?: GooglebookEcosystem.findInstalledLinuxProviderAuthority(app)
        val initialUri = auth?.let {
            runCatching { GooglebookEcosystem.buildInitialLinuxRootUri(it) }.getOrNull()
        }
        emit(UiEvent.PickDocumentTree(initialUri = initialUri))
    }

    /**
     * Streams documents selected via `ACTION_OPEN_DOCUMENT` (such as wireless Cross-Device
     * `QuickAccessDocumentsProvider` items on `user` builds) into the active writable local
     * directory, or `<primaryStorage>/Download` when viewing a virtual/read-only root.
     */
    fun importExternalUrisToDownloads(uris: List<Uri>) {
        val allowedUris = uris.filter { isImportable(it) && !InboundDropResolver.isOwnFileProvider(app, it) }
        if (allowedUris.isEmpty()) return
        allowedUris.forEach { uri ->
            PhoneDetector.extractQuickAccessRootId(uri)?.let { settings.lastQuickAccessRootId = it }
        }
        val currentPath = tab.path
        val stopRoots = allKnownRootPaths().toSet()
        val fallbackDownloads = File(primary, Environment.DIRECTORY_DOWNLOADS).path
        val destDir = if (
            FsPath.isLocalFile(currentPath) &&
            !FsPath.isReadOnly(currentPath) &&
            !trash.isInTrash(currentPath) &&
            !isPrivatePath(currentPath) &&
            !FileInfo.isSymlink(currentPath) &&
            !LocalUriResolver.hasSymlinkAncestor(currentPath, stopRoots) &&
            File(currentPath).isDirectory
        ) {
            currentPath
        } else {
            if (isPrivatePath(fallbackDownloads) ||
                FileInfo.isSymlink(fallbackDownloads) ||
                LocalUriResolver.hasSymlinkAncestor(fallbackDownloads, stopRoots)
            ) {
                return
            }
            File(fallbackDownloads).apply { mkdirs() }.path
        }
        val maxImportBytes = 4L shl 30
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_importing),
            work = { report ->
                val created = mutableListOf<String>()
                for ((idx, uri) in allowedUris.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    var displayName: String? = null
                    var declaredSize = 0L
                    runCatching {
                        app.contentResolver.query(
                            uri,
                            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                            null,
                            null,
                            null,
                        )?.use { c ->
                            if (c.moveToFirst()) {
                                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (nameIdx >= 0 && !c.isNull(nameIdx)) displayName = c.getString(nameIdx)
                                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                                if (sizeIdx >= 0 && !c.isNull(sizeIdx)) declaredSize = c.getLong(sizeIdx).coerceAtLeast(0L)
                            }
                        }
                    }
                    val baseName = sanitizeImportedFileName(
                        displayName ?: uri.lastPathSegment?.substringAfterLast(':'),
                    )
                    val finalName = ops.uniqueName(destDir, baseName)
                    val targetFile = File(destDir, finalName)
                    val importingTitle = str(com.droid.wayfinder.R.string.op_importing)
                    report(Progress(importingTitle, 0L, declaredSize, idx, allowedUris.size, finalName))
                    try {
                        val inp = app.contentResolver.openInputStream(uri)
                            ?: throw java.io.IOException("Couldn't read \"$finalName\"")
                        inp.use { src ->
                            targetFile.outputStream().use { dst ->
                                val buf = ByteArray(128 * 1024)
                                var copied = 0L
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val n = src.read(buf)
                                    if (n < 0) break
                                    copied += n
                                    if (copied > maxImportBytes) {
                                        throw java.io.IOException("File is too large to import")
                                    }
                                    dst.write(buf, 0, n)
                                    report(Progress(importingTitle, copied, declaredSize, idx, allowedUris.size, finalName))
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        runCatching { targetFile.delete() }
                        throw t
                    }
                    created += targetFile.path
                }
                created
            },
            involvedPaths = listOf(destDir),
            after = { imported ->
                if (imported.isNotEmpty()) {
                    record(Undo.Created(imported))
                    if (tab.path != destDir) {
                        navigate(destDir, select = imported.first())
                    }
                    updateTab(tab.id) {
                        it.copy(selection = imported.toSet(), focused = imported.first())
                    }
                    toast(icuStr(com.droid.wayfinder.R.string.toast_imported_files_plural, imported.size, FsPath.name(destDir)), undo = true)
                }
            },
        )
    }

    fun requestMountSaf(accountEmail: String? = null) {
        // Google Drive always explains why the top-level "My Drive" can't be mounted by a non-system app.
        if (accountEmail != null || settings.showSafMountTip) {
            showDialog(Dialog.SafMountTip(accountEmail))
        } else {
            confirmSafMountTip(dontShowAgain = false, accountEmail = accountEmail)
        }
    }

    fun confirmSafMountTip(dontShowAgain: Boolean, accountEmail: String? = null) {
        if (dontShowAgain) setShowSafMountTip(false)
        if (_state.value.dialog is Dialog.SafMountTip) {
            dismissDialog()
        }
        pendingMountAccount = accountEmail
        val initialUri = if (accountEmail != null) {
            runCatching {
                GoogleDriveManager.buildInitialDriveRootUri(app, accountEmail, safMounts, settings.driveAccountRoots)
            }.getOrNull()
        } else {
            null
        }
        pendingMountInitialRootId = if (initialUri?.authority == GoogleDriveManager.DOCS_AUTHORITY) {
            initialUri.pathSegments?.getOrNull(1)
        } else {
            null
        }
        emit(UiEvent.PickDocumentTree(initialUri = initialUri, accountEmail = accountEmail))
    }

    fun onMountSafCancelled() {
        pendingMountAccount = null
        pendingMountInitialRootId = null
    }

    /** Keeps access to a tree picked with ACTION_OPEN_DOCUMENT_TREE and mounts it as `saf://<id>`. */
    fun mountSaf(rawUri: Uri) {
        val targetAcc = pendingMountAccount
        val expectedDriveRootId = pendingMountInitialRootId
        pendingMountAccount = null
        pendingMountInitialRootId = null
        val cr = app.contentResolver
        val auth = rawUri.authority.orEmpty()
        val strippedUri = if (auth.contains('@')) rawUri.buildUpon().authority(auth.substringAfter('@')).build() else rawUri
        val canonicalUri = SafMount.canonicalTreeUri(rawUri)
        val canonicalUriStr = canonicalUri.toString()
        val rw = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION

        // Guard canonicalUriStr before persisting permission so ON_RESUME / ContentObserver calls to
        // syncPersistedSafMounts() never race ahead and insert a second genericSafMount while we query IO.
        inFlightSafMountUris += canonicalUriStr
        val persisted = listOf(rawUri, strippedUri, canonicalUri).distinct().any { candidate ->
            try {
                cr.takePersistableUriPermission(candidate, rw)
                true
            } catch (_: SecurityException) {
                try {
                    cr.takePersistableUriPermission(candidate, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    true
                } catch (_: SecurityException) {
                    false
                }
            }
        }
        val hasPersistedGrant = persisted || runCatching {
            cr.persistedUriPermissions.any { SafMount.canonicalTreeUriString(it.uri.toString()) == canonicalUriStr }
        }.getOrDefault(false)
        if (!hasPersistedGrant) {
            inFlightSafMountUris -= canonicalUriStr
            toast(str(com.droid.wayfinder.R.string.toast_cannot_keep_access))
            return
        }

        val isDriveTree = canonicalUri.authority == GoogleDriveManager.DOCS_AUTHORITY
        val driveEmail = targetAcc?.takeIf { isDriveTree }
        val existingImmediate = synchronized(safMountsLock) {
            safMounts = settings.safMounts
            safMounts.firstOrNull { SafMount.canonicalTreeUriString(it.uri) == canonicalUriStr }
        }
        if (existingImmediate != null &&
            (driveEmail == null || GoogleDriveManager.extractEmail(existingImmediate.label) != null)
        ) {
            inFlightSafMountUris -= canonicalUriStr
            if (_state.value.dialog is Dialog.Settings) closeSettings()
            refreshMounts()
            navigate(existingImmediate.path)
            return
        }

        viewModelScope.launch {
            try {
                val snapshotMounts = safMounts
                val label = withContext(Dispatchers.IO) {
                    buildSafMountLabel(canonicalUri, driveEmail, expectedDriveRootId, snapshotMounts)
                }
                val resolvedEmail = if (isDriveTree) GoogleDriveManager.extractEmail(label) else null
                val sqlId = if (isDriveTree) GoogleDriveManager.extractDriveAccountRootId(canonicalUriStr) else null
                val mounted = synchronized(safMountsLock) {
                    if (sqlId != null && resolvedEmail != null) {
                        settings.driveAccountRoots = settings.driveAccountRoots + (sqlId to resolvedEmail)
                    }
                    val current = settings.safMounts
                    val existing = current.firstOrNull { SafMount.canonicalTreeUriString(it.uri) == canonicalUriStr }
                    val target = if (existing != null) {
                        val upgradedLabel = if (resolvedEmail != null && GoogleDriveManager.extractEmail(existing.label) == null) {
                            label
                        } else {
                            existing.label
                        }
                        existing.copy(label = upgradedLabel, uri = canonicalUriStr)
                    } else {
                        SafMount(
                            id = java.util.UUID.randomUUID().toString().replace("-", "").take(8),
                            label = label,
                            uri = canonicalUriStr,
                        )
                    }
                    val next = if (existing != null) {
                        current.map { if (it.id == existing.id) target else it }
                    } else {
                        current + target
                    }
                    val deduped = SafMount.deduplicate(next)
                    safMounts = deduped
                    settings.safMounts = deduped
                    target
                }
                inFlightSafMountUris -= canonicalUriStr
                if (_state.value.dialog is Dialog.Settings) closeSettings()
                refreshMounts()
                navigate(mounted.path)
                if (existingImmediate == null) {
                    toast(str(com.droid.wayfinder.R.string.toast_mounted_label, mounted.label))
                }
                if (isDriveTree && GoogleDriveManager.extractEmail(mounted.label) == null) {
                    pendingLinkDriveSqlId = sqlId
                    pendingLinkMountId = mounted.id
                    reopenSafTipAfterAccountPick = false
                    val folderName = GoogleDriveManager.extractDriveSubfolderName(mounted.label)
                        .ifEmpty { str(com.droid.wayfinder.R.string.google_drive_section) }
                    emit(
                        UiEvent.PickGoogleAccount(
                            promptText = str(com.droid.wayfinder.R.string.google_drive_choose_owner_prompt, folderName),
                        ),
                    )
                }
            } finally {
                inFlightSafMountUris -= canonicalUriStr
            }
        }
    }

    private fun unmountSaf(id: String) {
        val m = safMounts.firstOrNull { it.id == id } ?: settings.safMounts.firstOrNull { it.id == id } ?: return
        val targetCanonical = SafMount.canonicalTreeUriString(m.uri)
        val rwFlags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val matchingPerms = runCatching {
            app.contentResolver.persistedUriPermissions.filter { perm ->
                SafMount.canonicalTreeUriString(perm.uri.toString()) == targetCanonical
            }
        }.getOrDefault(emptyList())
        for (perm in matchingPerms) {
            val grantedFlags = (if (perm.isReadPermission) android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                (if (perm.isWritePermission) android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            val releaseFlags = if (grantedFlags != 0) grantedFlags else rwFlags
            val canonical = SafMount.canonicalTreeUri(perm.uri)
            for (candidate in listOf(perm.uri, canonical).distinct()) {
                runCatching { app.contentResolver.releasePersistableUriPermission(candidate, releaseFlags) }
            }
        }
        runCatching {
            app.contentResolver.releasePersistableUriPermission(Uri.parse(m.uri), rwFlags)
        }
        val removedIds = ArrayList<String>()
        synchronized(safMountsLock) {
            val remaining = settings.safMounts.filter { existing ->
                val remove = existing.id == id || SafMount.canonicalTreeUriString(existing.uri) == targetCanonical
                if (remove) removedIds += existing.id
                !remove
            }
            safMounts = remaining
            settings.safMounts = remaining
            val unmountedSqlId = GoogleDriveManager.extractDriveAccountRootId(targetCanonical)
            if (unmountedSqlId != null && remaining.none { GoogleDriveManager.extractDriveAccountRootId(it.uri) == unmountedSqlId }) {
                val curRoots = settings.driveAccountRoots
                val boundEmail = curRoots[unmountedSqlId]
                if (boundEmail != null) {
                    val stillInAccountManager = runCatching {
                        android.accounts.AccountManager.get(app).getAccountsByType("com.google")
                            .any { it.name.equals(boundEmail, ignoreCase = true) }
                    }.getOrDefault(true)
                    if (!stillInAccountManager) {
                        settings.driveAccountRoots = curRoots - unmountedSqlId
                    }
                }
            }
        }
        if (id !in removedIds) removedIds += id
        removedIds.forEach { saf.disconnect(it) }
    }

    // ---------------------------------------------------------------- picker mode (GET_CONTENT / OPEN_DOCUMENT / OPEN_DOCUMENT_TREE / CREATE_DOCUMENT)

    private fun mimeOf(name: String): String? =
        android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())

    /** True if the requesting app accepts [e] (light MIME check on the file extension). */
    fun acceptsForPick(e: FileEntry): Boolean = !e.isDir && MimeFilter.matches(mimeOf(e.name), picker?.mimeTypes.orEmpty())

    /** Files of the current selection that can be returned ("Select File" is enabled when non-empty). */
    fun pickableSelection(): List<FileEntry> =
        tab.selectedEntries(hidden).filter { !it.isDir && !it.isServer && !it.isShare && acceptsForPick(it) }
            .let { if (picker?.allowMultiple == true) it else it.take(1) }

    fun pickSelection() = pick(tab.selectedEntries(hidden).filter { !it.isDir && !it.isServer && !it.isShare })

    fun setCreateFileName(name: String) {
        _state.update { it.copy(createFileName = name) }
    }

    /** True when the active folder (or single selected subfolder) can be granted via ACTION_OPEN_DOCUMENT_TREE. */
    fun canPickFolder(folderPath: String = targetTreeFolder()): Boolean {
        if (FsPath.isVirtual(folderPath) || FsPath.isZip(folderPath) || trash.isInTrash(folderPath)) return false
        if (FsPath.isLocalFile(folderPath) && (
                FileInfo.isSymlink(folderPath) ||
                    isPrivatePath(folderPath) ||
                    isUnsafeLocalMutationTarget(folderPath, allKnownRootPaths())
                )
        ) return false
        return FsPath.isLocalFile(folderPath) || folderPath.startsWith("doc://") || folderPath.startsWith("saf://")
    }

    fun targetTreeFolder(): String =
        tab.selectedEntries(hidden).singleOrNull()?.takeIf { it.isDir && !it.isServer && !it.isShare }?.path ?: tab.path

    /** Returns the selected (or active) folder tree URI to the calling app for ACTION_OPEN_DOCUMENT_TREE. */
    fun pickCurrentFolder() {
        val p = picker ?: return
        if (p.mode != com.droid.wayfinder.data.PickerMode.OpenTree) return
        val folder = targetTreeFolder()
        if (!canPickFolder(folder)) {
            toast(str(com.droid.wayfinder.R.string.toast_select_tree_folder)); return
        }
        val uri = com.droid.wayfinder.data.SystemDocumentsBridge.toDocumentsContractUri(
            path = folder,
            tree = true,
            safMounts = safMounts,
            primaryStorageRoot = primary,
        )
        emit(UiEvent.PickTreeResult(folder, uri))
    }

    /** Creates the target document in the active folder and returns its URI for ACTION_CREATE_DOCUMENT. */
    fun confirmCreateDocument() {
        val p = picker ?: return
        if (p.mode != com.droid.wayfinder.data.PickerMode.CreateDocument) return
        val dir = tab.path
        if (FsPath.isReadOnly(dir) || trash.isInTrash(dir) || isLexicalUnsafeLocalMutationTarget(dir)) {
            toast(str(com.droid.wayfinder.R.string.toast_cannot_save_here)); return
        }
        if (FsPath.isLocalFile(dir) && (
                FileInfo.isSymlink(dir) ||
                    isPrivatePath(dir) ||
                    isUnsafeLocalMutationTarget(dir, allKnownRootPaths()) ||
                    (!isDirectlyServableByFileProvider(dir) &&
                        com.droid.wayfinder.data.LocalUriResolver.findPersistedTreeDocumentUri(
                            ctx = app,
                            path = dir,
                            primaryStorageRoot = primary,
                            requireWrite = true,
                        ) == null)
                )
        ) {
            toast(str(com.droid.wayfinder.R.string.toast_cannot_save_here)); return
        }
        val name = _state.value.createFileName.trim()
        val err = FsPath.nameError(name)
        if (err != null) {
            toast(localizedNameError(app.resources, err)); return
        }
        val requestedMime = p.mimeTypes.firstOrNull { it.isNotBlank() && it != "*/*" }
            ?: mimeOf(name)
            ?: "application/octet-stream"
        val candidatePath = FsPath.child(dir, name)
        if (trash.isInTrash(candidatePath) || isLexicalUnsafeLocalMutationTarget(candidatePath)) {
            toast(str(com.droid.wayfinder.R.string.toast_cannot_save_here)); return
        }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val knownRoots = allKnownRootPaths()
                    if (isUnsafeLocalMutationTarget(dir, knownRoots) ||
                        trash.isInTrash(candidatePath) ||
                        isUnsafeLocalMutationTarget(candidatePath, knownRoots)
                    ) {
                        throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_cannot_save_here))
                    }
                    val createdPath = if (dir.startsWith("doc://")) {
                        docFs.createFileWithMime(candidatePath, requestedMime)
                    } else {
                        repo.fs(dir).createFile(candidatePath)
                        candidatePath
                    }
                    val uri = if (FsPath.isLocalFile(createdPath)) {
                        com.droid.wayfinder.data.LocalUriResolver.findPersistedTreeDocumentUri(
                            ctx = app,
                            path = createdPath,
                            primaryStorageRoot = primary,
                            requireWrite = true,
                        ) ?: com.droid.wayfinder.data.SystemDocumentsBridge.toDocumentsContractUri(
                            path = createdPath,
                            tree = false,
                            safMounts = safMounts,
                            primaryStorageRoot = primary,
                        )
                    } else {
                        com.droid.wayfinder.data.SystemDocumentsBridge.toDocumentsContractUri(
                            path = createdPath,
                            tree = false,
                            safMounts = safMounts,
                            primaryStorageRoot = primary,
                        )
                    }
                    createdPath to uri
                }
            }
            result.onSuccess { (createdPath, uri) ->
                load(tab.id, select = createdPath)
                emit(UiEvent.CreateDocumentResult(createdPath, uri, requestedMime))
            }.onFailure { e ->
                if (e is CancellationException) throw e
                toast(e.message ?: str(com.droid.wayfinder.R.string.toast_cannot_create_file))
            }
        }
    }

    /** Returns [entries] to the calling app; network / archive files are downloaded to the cache first. */
    fun pick(entries: List<FileEntry>) {
        val p = picker ?: return
        val files = entries.filter { !it.isDir }
        if (files.isEmpty()) { toast(str(com.droid.wayfinder.R.string.toast_select_a_file)); return }
        if (!p.allowMultiple && files.size > 1) { toast(str(com.droid.wayfinder.R.string.toast_picker_single_file_only)); return }
        if (files.any { !acceptsForPick(it) }) { toast(str(com.droid.wayfinder.R.string.toast_picker_expects_kind, p.localizedDescription(app.resources) ?: str(com.droid.wayfinder.R.string.picker_different_file_kind))); return }
        // Never hand out symbolic links, trashed items, or the app's private files (settings, saved servers) to external apps.
        if (files.any { FsPath.isLocalFile(it.path) && (isUnsafeToExpose(it.path) || trash.isInTrash(it.path)) }) {
            toast(str(com.droid.wayfinder.R.string.toast_file_cannot_be_shared))
            return
        }
        val cachedPerms = runCatching { app.contentResolver.persistedUriPermissions }.getOrDefault(emptyList())
        fun isServableForPick(path: String): Boolean =
            FsPath.isLocalFile(path) && (
                isDirectlyServableByFileProvider(path) ||
                    com.droid.wayfinder.data.LocalUriResolver.findPersistedTreeDocumentUri(
                        ctx = app,
                        path = path,
                        primaryStorageRoot = primary,
                        requireWrite = false,
                        cachedPerms = cachedPerms,
                    ) != null
                )
        val directLocal = files.filter { isServableForPick(it.path) }.map { it.path }
        val toStage = files.filter { !isServableForPick(it.path) }.map { it.path }
        if (toStage.isEmpty()) { emit(UiEvent.PickResult(directLocal)); return }
        val hasZip = toStage.any { FsPath.isZip(it) }
        var usedEncryptedDir = false
        launchOp(
            title = str(com.droid.wayfinder.R.string.op_downloading),
            work = { report ->
                val knownRoots = allKnownRootPaths()
                for (src in toStage) {
                    if (FsPath.isZip(src)) {
                        val archiveOuter = FsPath.zipSplit(src)?.first?.let { FsPath.normalize(it) }
                        if (archiveOuter == null ||
                            (FileRepository.localTestOverride == null && !FileInfo.isRegularFileNoFollow(archiveOuter)) ||
                            isUnsafeLocalAddressTarget(archiveOuter, knownRoots) ||
                            isUnsafeToExpose(archiveOuter) ||
                            trash.isInTrash(archiveOuter)
                        ) {
                            throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_file_cannot_be_shared))
                        }
                    } else if (FsPath.isLocalFile(src) && (isUnsafeToExpose(src) || trash.isInTrash(src))) {
                        throw java.io.IOException(str(com.droid.wayfinder.R.string.toast_file_cannot_be_shared))
                    }
                }
                if (hasZip) {
                    for (src in toStage) {
                        if (FsPath.isZip(src)) {
                            if (repo.zip.hasEncryptedEntry(src)) usedEncryptedDir = true
                            if (repo.zip.needsPassword(src)) {
                                val split = FsPath.zipSplit(src)
                                throw ZipPasswordRequiredException(
                                    archivePath = split?.first ?: src,
                                    wrongPassword = false,
                                    targetInnerPath = repo.zip.firstLockedInnerPath(src) ?: split?.second?.ifEmpty { null },
                                )
                            }
                        }
                    }
                }
                val base = File(app.cacheDir, if (usedEncryptedDir) "picker/enc" else "picker")
                val now = System.currentTimeMillis()
                val ttl = if (usedEncryptedDir) {
                    com.droid.wayfinder.data.CacheJanitor.PICKER_ENC_TTL_MS
                } else {
                    com.droid.wayfinder.data.CacheJanitor.DEFAULT_TTL_MS
                }
                base.listFiles()?.filter { it.name != "enc" && now - it.lastModified() > ttl }?.forEach { FileInfo.deleteTree(it) }
                val dir = File(base, now.toString()).apply { mkdirs() }
                ops.transfer(toStage, dir.path, move = false, conflict = Conflict.KeepBoth, onProgress = report).map { it.target }
            },
            onPasswordRequired = { e ->
                promptZipPassword(
                    archivePath = e.archivePath,
                    targetInnerPath = e.targetInnerPath,
                    error = zipPasswordErrorMessage(e),
                ) { pick(entries) }
            },
            involvedPaths = toStage,
        ) { got ->
            emit(UiEvent.PickResult(directLocal + got))
        }
    }

    fun cancelPick() = emit(UiEvent.PickCancel)

    /** True when [path] is a safe local path covered by `res/xml/file_paths.xml` so [androidx.core.content.FileProvider] can serve it directly. */
    internal fun isDirectlyServableByFileProvider(path: String): Boolean {
        if (!FsPath.isLocalFile(path) ||
            isUnsafeToExpose(path) ||
            trash.isInTrash(path) ||
            TrashManager.isTrashSegmentPath(path)
        ) {
            return false
        }
        val target = runCatching { File(path).canonicalPath }.getOrDefault(FsPath.normalize(path))
        val configuredRoots = listOfNotNull(
            runCatching { Environment.getExternalStorageDirectory().canonicalPath }.getOrNull() ?: primary,
            runCatching { app.getExternalFilesDir(null)?.canonicalPath }.getOrNull(),
        )
        return configuredRoots.any { root -> FsPath.isWithin(root, target) }
    }

    /**
     * Verifies off-main-thread that [entry] is a safe, non-symlink regular local file (`S_ISREG`)
     * outside Wayfinder's private app storage — rejecting symlinks, named FIFOs, and internal app data.
     */
    internal fun isSafeLocalRegularFile(entry: FileEntry): Boolean {
        if (entry.isDir || entry.isLink || !FsPath.isLocalFile(entry.path)) return false
        if (entry.mode != 0 && FileInfo.typeChar(entry.mode) != '-') return false
        val overrideFs = FileRepository.localTestOverride
        if (overrideFs != null) {
            val st = runCatching { overrideFs.stat(entry.path) }.getOrNull() ?: return false
            if (st.isDir || st.isLink) return false
        } else if (!FileInfo.isRegularFileNoFollow(entry.path)) {
            return false
        }
        if (isUnsafeToExpose(entry.path)) return false
        return !isUnsafeLocalLoadTarget(entry.path, allKnownRootPaths())
    }

    /**
     * Verifies off-main-thread that [entry] is a safe non-symlink entry inside a real, non-symlink
     * local archive (`a.zip!/photo.jpg`) outside Wayfinder's private app storage (except staged
     * `view-archive` copies opened via `ACTION_VIEW`).
     */
    internal fun isSafeLocalArchiveEntry(entry: FileEntry): Boolean {
        if (entry.isDir || entry.isServer || entry.isShare || entry.isLink) return false
        if (entry.mode != 0 && FileInfo.typeChar(entry.mode) != '-') return false
        val zipParts = FsPath.zipSplit(entry.path) ?: return false
        if (zipParts.second.isEmpty()) return false
        val archivePath = FsPath.normalize(zipParts.first)
        if (!FsPath.isLocalFile(archivePath)) return false
        val overrideFs = FileRepository.localTestOverride
        if (overrideFs != null) {
            val st = runCatching { overrideFs.stat(archivePath) }.getOrNull() ?: return false
            if (st.isDir || st.isLink) return false
        } else if (!FileInfo.isRegularFileNoFollow(archivePath)) {
            return false
        }
        if (!isStagedViewArchiveZip(entry.path) && isUnsafeToExpose(archivePath)) return false
        return !isUnsafeLocalLoadTarget(entry.path, allKnownRootPaths())
    }

    /**
     * Verifies off-main-thread that [entry] is a real, non-symlink local directory (`S_ISDIR`)
     * outside Wayfinder's private app storage — rejecting directory symlinks and internal app data.
     */
    internal fun isSafeLocalDirectory(entry: FileEntry): Boolean {
        if (!entry.isDir || entry.isLink || !FsPath.isLocalFile(entry.path)) return false
        if (entry.mode != 0 && FileInfo.typeChar(entry.mode) != 'd') return false
        if (!FileInfo.isDirectoryNoFollow(entry.path)) return false
        return !isUnsafeToExpose(entry.path)
    }

    /** True for symbolic links, symlink-ancestor paths, or files resolving inside private/restricted storage, which must never leave the app. */
    internal fun isUnsafeToExpose(path: String): Boolean {
        if (FileInfo.isSymlink(path)) return true
        if (isPrivatePath(path)) return true
        return FsPath.isLocal(path) && isUnsafeLocalAddressTargetImpl(path, allKnownRootPaths(), checkOverrideFs = false)
    }

    internal fun isStagedViewArchiveZip(path: String): Boolean {
        val zipParts = FsPath.zipSplit(path) ?: return false
        val rawArchive = zipParts.first
        if (rawArchive.split('/').any { it == "." || it == ".." }) return false
        val stagedArchiveDir = FsPath.normalize(File(app.cacheDir, "view-archive").path)
        val archiveFile = FsPath.normalize(rawArchive)
        if (archiveFile == stagedArchiveDir || !FsPath.isWithin(stagedArchiveDir, archiveFile)) return false
        if (FileInfo.isSymlink(stagedArchiveDir) ||
            LocalUriResolver.hasSymlinkAncestor(archiveFile, setOf(stagedArchiveDir))
        ) {
            return false
        }
        return try {
            val canonStaged = FsPath.normalize(File(stagedArchiveDir).canonicalPath)
            val canonArchive = FsPath.normalize(File(archiveFile).canonicalPath)
            canonArchive != canonStaged && canonArchive.startsWith("$canonStaged/")
        } catch (_: java.io.IOException) {
            false
        }
    }

    /** Pure lexical check (no disk I/O) for app-private or protected system directories. */
    private fun isLexicalPrivateLocalPath(path: String): Boolean {
        val norm = FsPath.normalize(path)
        val resolved = TrashManager.resolveLexicalDotSegments(norm)
        return privateLocalDataDirs.any {
            TrashManager.isWithinIgnoreCase(it, norm) || TrashManager.isWithinIgnoreCase(it, resolved)
        } ||
            DirectoryIndex.hasRestrictedAndroidAppSegment(norm) ||
            DirectoryIndex.hasRestrictedAndroidAppSegment(resolved)
    }

    /** True inside Wayfinder's own storage, also when reached through a link such as /data/user/0 → /data/data. */
    private fun isOwnStorage(path: String): Boolean {
        val canonical = FsPath.normalize(runCatching { File(path).canonicalPath }.getOrDefault(path))
        return ownDataDirs.any { dir ->
            val canonDir = FsPath.normalize(runCatching { File(dir).canonicalPath }.getOrDefault(dir))
            FsPath.isWithin(dir, FsPath.normalize(path)) || FsPath.isWithin(canonDir, canonical) || FsPath.isWithin(dir, canonical)
        }
    }

    /** True for files in the app's internal/device-protected storage (resolving links) or system private roots. */
    private fun isPrivatePath(path: String): Boolean {
        if (isLexicalPrivateLocalPath(path)) return true
        val canonical = FsPath.normalize(runCatching { File(path).canonicalPath }.getOrDefault(path))
        if (DirectoryIndex.hasRestrictedAndroidAppSegment(canonical)) return true
        return privateLocalDataDirs.any { root ->
            val canonRoot = FsPath.normalize(runCatching { File(root).canonicalPath }.getOrDefault(root))
            FsPath.isWithin(canonRoot, canonical) || FsPath.isWithin(root, canonical)
        }
    }

    private fun isUnsafeLocalLoadTarget(path: String, stopRoots: Collection<String>, external: Boolean = false): Boolean {
        if (isStagedViewArchiveZip(path)) return false
        // Root mode opens any folder the user browses to, except Wayfinder's own; locations other apps ask for are still checked.
        if (!external && needsRoot(path)) return isOwnStorage(path)
        return isUnsafeLocalAddressTarget(path, stopRoots)
    }

    /**
     * Off-main-thread check for local address bar / directory index targets: rejects app-private or protected
     * system paths (both lexical and canonical) and any path whose leaf or intermediate segment inside storage
     * roots is a symbolic link.
     */
    private fun isUnsafeLocalAddressTarget(path: String, stopRoots: Collection<String>): Boolean =
        isUnsafeLocalAddressTargetImpl(path, stopRoots, checkOverrideFs = true)

    private fun isUnsafeLocalAddressTargetImpl(
        path: String,
        stopRoots: Collection<String>,
        checkOverrideFs: Boolean,
    ): Boolean {
        val localPart = FsPath.normalize(FsPath.zipSplit(path)?.first ?: path)
        if (!FsPath.isLocal(localPart)) return false
        if (isPrivatePath(localPart)) return true
        val overrideFs = if (checkOverrideFs) FileRepository.localTestOverride else null
        val stopSet = buildSet {
            stopRoots.forEach { add(FsPath.normalize(it)) }
            System.getProperty("java.io.tmpdir")?.takeIf { it.isNotBlank() }?.let { add(FsPath.normalize(it)) }
        }
        var cur: File? = File(localPart)
        var steps = 0
        while (cur != null) {
            if (++steps > FsPath.MAX_DEPTH + 1) return true
            val curNorm = FsPath.normalize(cur.path)
            if (FileInfo.isSymlink(curNorm)) return true
            if (overrideFs != null && runCatching { overrideFs.stat(curNorm)?.isLink == true }.getOrDefault(false)) {
                return true
            }
            if (curNorm in stopSet || curNorm == "/") return false
            cur = cur.parentFile
        }
        return false
    }

    private fun isLexicalOwnStorage(path: String): Boolean {
        val norm = FsPath.normalize(path)
        val resolved = TrashManager.resolveLexicalDotSegments(norm)
        return ownDataDirs.any {
            TrashManager.isWithinIgnoreCase(it, norm) || TrashManager.isWithinIgnoreCase(it, resolved)
        }
    }

    private fun isLexicalUnsafeLocalMutationTarget(path: String): Boolean {
        val localPart = FsPath.zipSplit(path)?.first ?: path
        if (!FsPath.isLocal(localPart)) return false
        if (needsRoot(localPart)) return isLexicalOwnStorage(localPart)
        return isLexicalPrivateLocalPath(localPart)
    }

    private fun isUnsafeLocalMutationTarget(path: String, knownRoots: Collection<String>): Boolean {
        val localPart = FsPath.zipSplit(path)?.first ?: path
        if (!FsPath.isLocal(localPart)) return false
        if (needsRoot(localPart)) return isOwnStorage(localPart)
        if (isUnsafeLocalAddressTarget(localPart, knownRoots)) return true
        val canonical = runCatching { File(localPart).canonicalPath }.getOrNull()
        return canonical != null && trash.isInTrash(canonical)
    }

    private fun isUnsafeLocalDeleteOrTrashTarget(path: String, knownRoots: Collection<String>): Boolean {
        if (!FsPath.isLocal(path)) return false
        if (path.contains('\u0000') || path.split('/').any { it == "." || it == ".." }) return true
        val norm = FsPath.normalize(path)
        if (norm == "/") return true
        if (needsRoot(norm)) return isOwnStorage(norm)
        if (isLexicalPrivateLocalPath(norm) || DirectoryIndex.hasRestrictedAndroidAppSegment(norm)) {
            return true
        }
        val parent = FsPath.parent(norm)
        if (parent != null) {
            if (isUnsafeLocalAddressTarget(parent, knownRoots)) return true
            val canonParent = runCatching { File(parent).canonicalPath }.getOrNull()
            if (canonParent != null && trash.isInTrash(canonParent)) return true
        }
        if (!FileInfo.isSymlink(norm) && isPrivatePath(norm)) return true
        return false
    }
}

internal fun sanitizeImportedFileName(raw: String?, fallback: String = "imported-file"): String {
    if (raw.isNullOrBlank()) return fallback
    val leaf = raw.replace('\\', '/').trim().trimEnd('/').substringAfterLast('/')
    val cleaned = buildString(leaf.length) {
        for (ch in leaf) {
            if (ch == '/' || ch == '\\' || ch < ' ' || ch == '\u007f') append('_') else append(ch)
        }
    }.trim()
    if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return fallback
    if (cleaned.toByteArray(Charsets.UTF_8).size <= FsPath.MAX_NAME_BYTES) return cleaned
    val dot = cleaned.lastIndexOf('.')
    val ext = if (dot > 0 && cleaned.length - dot <= 16) cleaned.substring(dot) else ""
    val maxBaseBytes = (FsPath.MAX_NAME_BYTES - ext.toByteArray(Charsets.UTF_8).size).coerceAtLeast(16)
    val base = buildString {
        var bytes = 0
        for (ch in if (ext.isEmpty()) cleaned else cleaned.substring(0, dot)) {
            val chBytes = ch.toString().toByteArray(Charsets.UTF_8).size
            if (bytes + chBytes > maxBaseBytes) break
            append(ch)
            bytes += chBytes
        }
    }.trim().ifEmpty { fallback }
    return (base + ext).takeIf { FsPath.nameError(it) == null } ?: fallback
}
