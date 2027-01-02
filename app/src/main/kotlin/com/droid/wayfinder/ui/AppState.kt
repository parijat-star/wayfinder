// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import com.droid.wayfinder.data.ApkInfo
import com.droid.wayfinder.data.Checksums
import com.droid.wayfinder.data.Conflict
import com.droid.wayfinder.data.ConnectConfig
import com.droid.wayfinder.data.DirectoryIndex
import com.droid.wayfinder.data.DropboxAccount
import com.droid.wayfinder.data.DropboxCodeSession
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FileOpsBarMode
import com.droid.wayfinder.data.FsSpace
import com.droid.wayfinder.data.ImageInfo
import com.droid.wayfinder.data.InboundContentItem
import com.droid.wayfinder.data.Marks
import com.droid.wayfinder.data.MediaInfo
import com.droid.wayfinder.data.OneDriveAccount
import com.droid.wayfinder.data.OneDriveDeviceCodeSession
import com.droid.wayfinder.data.PickerRequest
import com.droid.wayfinder.data.PosixInfo
import com.droid.wayfinder.data.Progress
import com.droid.wayfinder.data.SafeLockType
import com.droid.wayfinder.data.SavedServer
import com.droid.wayfinder.data.ThemeMode
import com.droid.wayfinder.data.TouchHold

data class RootVolume(
  val path: String,
  val label: String,
  val removable: Boolean,
  val subtitle: String? = null,
  val isPrimary: Boolean = false,
)

/**
 * A mounted location in the sidebar's "Network & cloud" section: a saved server ([key] = credential
 * key) or a SAF document tree ([saf] = true, [key] = mount id).
 */
data class Mount(
  val path: String,
  val label: String,
  val subtitle: String?,
  val key: String,
  val saf: Boolean,
)

data class Clipboard(val paths: List<String>, val cut: Boolean)

data class TreeState(
  val expanded: Set<String> = emptySet(),
  val children: Map<String, List<FileEntry>> = emptyMap(),
  val loading: Set<String> = emptySet(),
)

data class OpStatus(
  val id: Long,
  val progress: Progress,
  val error: String? = null,
  val finished: Boolean = false,
)

sealed interface Dialog {
  data class Rename(val path: String, val name: String) : Dialog

  data class NewItem(val folder: Boolean) : Dialog

  /** [root]: deleted with root access, so the dialog lists the paths. */
  data class Delete(val paths: List<String>, val root: Boolean = false) : Dialog

  /** Items dropped into or out of a folder that needs root access. */
  data class RootTransfer(val sources: List<String>, val dest: String, val move: Boolean) : Dialog

  /**
   * [posix]/[space] are filled for local items; [checksums] (SHA-256 + CRC32) for a single regular
   * file, with [hashProgress] shown while they are being computed; [mediaInfo] for a single
   * audio/video file; [imageInfo] for a single raster/RAW image file; [apkInfo] for a single
   * Android `.apk` package.
   */
  data class Properties(
    val entries: List<FileEntry>,
    val bytes: Long? = null,
    val items: Int? = null,
    val posix: PosixInfo? = null,
    val space: FsSpace? = null,
    val checksums: Checksums? = null,
    val hashProgress: String? = null,
    val mediaInfo: MediaInfo? = null,
    val mediaLoading: Boolean = false,
    val mediaError: String? = null,
    val imageInfo: ImageInfo? = null,
    val imageLoading: Boolean = false,
    val imageError: String? = null,
    val apkInfo: ApkInfo? = null,
    val apkLoading: Boolean = false,
    val apkError: String? = null,
    val root: Boolean = false,
  ) : Dialog

  data class ConflictPrompt(
    val sources: List<String>,
    val dest: String,
    val move: Boolean,
    val names: List<String>,
  ) : Dialog

  data class Compress(val sources: List<String>, val suggested: String) : Dialog

  /**
   * Password prompt shown only when extracting, opening, or copying out of a password-protected
   * ZIP.
   */
  data class ZipPassword(
    val archivePath: String,
    val archiveName: String,
    val error: String? = null,
    val verifying: Boolean = false,
    val targetInnerPath: String? = null,
  ) : Dialog

  /**
   * "Connect to Server" (Ctrl+Shift+K); [initial] pre-fills the form (e.g. when reconnecting a
   * saved server).
   */
  data class Connect(val initial: ConnectConfig? = null) : Dialog

  /**
   * "Connect Microsoft OneDrive"; [reauthAccountId] pre-selects an existing account when re-signing
   * in.
   */
  data class ConnectOneDrive(val reauthAccountId: String? = null) : Dialog

  /** "Connect Dropbox"; [reauthAccountId] pre-selects an existing account when re-signing in. */
  data class ConnectDropbox(val reauthAccountId: String? = null) : Dialog

  data class SmbAuth(
    val host: String,
    val user: String = "",
    val domain: String = "",
    val allowLegacy: Boolean = false,
  ) : Dialog

  data object Shortcuts : Dialog

  /** Pre-flight guidance dialog shown before launching the system document tree picker. */
  data class SafMountTip(val accountEmail: String? = null) : Dialog

  /** [existing] = every name in [dir], used for conflict detection. */
  data class BatchRename(val dir: String, val items: List<FileEntry>, val existing: List<String>) :
    Dialog

  /** App version, Apache-2.0 license summary, and bundled open-source third-party notices. */
  data object About : Dialog

  /**
   * First-install / on-demand guide for setting or resetting Wayfinder as the default file handler.
   */
  data object DefaultHandler : Dialog

  /** Unified Settings modal/sheet (`Ctrl+,`), opening at [initialSection]. */
  data class Settings(
    val initialSection: com.droid.wayfinder.data.SettingsSection =
      com.droid.wayfinder.data.SettingsSection.Integrations,
  ) : Dialog

  /**
   * Pre-permission rationale or settings-recovery dialog for Android 17+ `ACCESS_LOCAL_NETWORK`.
   */
  data class LocalNetworkPermission(val forDiscovery: Boolean = false) : Dialog
}

/** Pending action gated by Safe Folder setup or PIN/password verification. */
sealed interface SafeAuthPurpose {
  data class OpenSafeFolder(
    val targetSafePath: String = com.droid.wayfinder.data.FsPath.SAFE_ROOT,
    val tabId: Long? = null,
    val inNewTab: Boolean = false,
  ) : SafeAuthPurpose

  data class MoveIntoSafeFolder(
    val sources: List<String>,
    val targetSafeDir: String = com.droid.wayfinder.data.FsPath.SAFE_ROOT,
    val copyOnly: Boolean = false,
    val hasRemoteOrCloudSources: Boolean = false,
  ) : SafeAuthPurpose

  data class ImportIntoSafeFolder(
    val items: List<InboundContentItem>,
    val targetSafeDir: String = com.droid.wayfinder.data.FsPath.SAFE_ROOT,
    val copyOnly: Boolean = true,
  ) : SafeAuthPurpose

  data object ExportSafeFolderBackup : SafeAuthPurpose
}

/** Reason for requesting Android's system device-lock confirmation (`KeyguardManager`). */
enum class SafeDeviceCredentialPurpose {
  ForgotReset,
  RecreateCorruptedLock,
  ClearLockoutCooldown,
}

/** Reason why an open Safe Folder tab is currently displaying its locked screen. */
enum class SafeFolderLockReason {
  Inactivity,
  AppBackgrounded,
  Manual,
}

/**
 * Modal dialogs dedicated to Safe Folder setup, authentication, lock management, reset, export, and
 * disclosures.
 */
sealed interface SafeFolderDialog {
  data class Setup(
    val afterSetup: SafeAuthPurpose? = null,
    val recreateAfterCorruption: Boolean = false,
    val error: String? = null,
    val verifying: Boolean = false,
  ) : SafeFolderDialog

  data class Authenticate(
    val purpose: SafeAuthPurpose,
    val lockType: SafeLockType,
    val error: String? = null,
    val cooldownRemainingMs: Long = 0L,
    val storageCorrupted: Boolean = false,
    val verifying: Boolean = false,
  ) : SafeFolderDialog

  data class ChangeLock(
    val currentLockType: SafeLockType,
    val error: String? = null,
    val cooldownRemainingMs: Long = 0L,
    val storageCorrupted: Boolean = false,
    val verifying: Boolean = false,
  ) : SafeFolderDialog

  data class ResetConfirm(
    val lockType: SafeLockType? = null,
    val forgotMode: Boolean = false,
    val deviceCredentialVerified: Boolean = false,
    val error: String? = null,
    val cooldownRemainingMs: Long = 0L,
    val verifying: Boolean = false,
  ) : SafeFolderDialog

  data class ConfirmDangerousMove(
    val sources: List<String>,
    val targetSafeDir: String,
    val copyOnly: Boolean,
    val folderNames: List<String>,
  ) : SafeFolderDialog

  data class ExportBackup(
    val error: String? = null,
  ) : SafeFolderDialog

  data object Info : SafeFolderDialog
}

sealed interface UiEvent {
  /**
   * [chooser] = always show the "Open with" app chooser. [uri] = optional pre-resolved
   * [android.provider.MediaStore] or [android.provider.DocumentsContract] URI.
   */
  data class OpenFile(
    val path: String,
    val chooser: Boolean = false,
    val uri: android.net.Uri? = null,
  ) : UiEvent

  data class Share(val paths: List<String>, val uris: Map<String, android.net.Uri> = emptyMap()) :
    UiEvent

  data class Toast(
    val message: String,
    val undo: Boolean = false,
    val key: String? = null,
    val durationMs: Long? = null,
  ) : UiEvent

  /** [what] names the copied value in the confirmation ("Path copied", "SHA-256 copied"). */
  data class CopyText(val text: String, val what: String = "Path", val sensitive: Boolean = false) :
    UiEvent

  data object Finish : UiEvent

  /** Open an independent window, optionally at [path] and/or on [targetDisplayId]. */
  data class NewWindow(
    val path: String?,
    val targetDisplayId: Int? = null,
    val external: Boolean = false,
  ) : UiEvent

  /**
   * Spawn a new window adopting a torn/moved tab stored in
   * [com.droid.wayfinder.data.TabTransferRegistry].
   */
  data class LaunchTransferredTabWindow(
    val sessionId: String,
    val launchSecret: String,
    val promoteToPrimary: Boolean = false,
    val targetDisplayId: Int? = null,
    val dropX: Int? = null,
    val dropY: Int? = null,
    val onLaunched: (() -> Unit)? = null,
    val onLaunchFailed: (() -> Unit)? = null,
  ) : UiEvent

  /** Open an HTTPS URL in the system browser (e.g. Microsoft OAuth sign-in or OneDrive Web). */
  data class OpenExternalUrl(val url: String) : UiEvent

  /** Launch ACTION_OPEN_DOCUMENT_TREE to mount a cloud / SAF location. */
  data class PickDocumentTree(
    val initialUri: android.net.Uri? = null,
    val accountEmail: String? = null,
  ) : UiEvent

  /** Launch the system Google Account picker to grant account visibility to Wayfinder. */
  data class PickGoogleAccount(val promptText: String? = null) : UiEvent

  /**
   * Launch ACTION_OPEN_DOCUMENT in system DocumentsUI to import files from a wireless Cross-Device
   * phone.
   */
  data class ImportPhoneDocuments(val initialUri: android.net.Uri? = null) : UiEvent

  /**
   * Open the wireless Cross-Device phone root directly inside a side-by-side system Files
   * (`DocumentsUI`) window.
   */
  data object OpenSystemPhoneFiles : UiEvent

  /** Request Android 12+ BLUETOOTH_CONNECT runtime permission for wireless phone detection. */
  data object RequestBluetoothPermission : UiEvent

  /**
   * Request Android 17+ ACCESS_LOCAL_NETWORK runtime permission for LAN discovery or LAN server
   * connections.
   */
  data object RequestLocalNetworkPermission : UiEvent

  /**
   * Open Wayfinder's system Application Details Settings screen when a runtime permission is
   * permanently denied.
   */
  data object OpenAppDetailsSettings : UiEvent

  /**
   * Request Android's system device-lock confirmation (PIN/pattern/biometric) for Safe Folder
   * recovery/forgot-PIN reset.
   */
  data class ConfirmDeviceCredential(val purpose: SafeDeviceCredentialPurpose) : UiEvent

  /** Picker mode: return these local files (already downloaded if remote) to the calling app. */
  data class PickResult(val paths: List<String>) : UiEvent

  /**
   * Folder picker mode (ACTION_OPEN_DOCUMENT_TREE): return the selected directory tree URI to the
   * calling app.
   */
  data class PickTreeResult(val path: String, val uri: android.net.Uri? = null) : UiEvent

  /**
   * Save-as mode (ACTION_CREATE_DOCUMENT): return the newly created document URI to the calling
   * app.
   */
  data class CreateDocumentResult(
    val path: String,
    val uri: android.net.Uri? = null,
    val mimeType: String = "application/octet-stream",
  ) : UiEvent

  data object PickCancel : UiEvent
}

data class AppState(
  val tabs: List<TabState> = emptyList(),
  val activeId: Long = -1,
  val roots: List<RootVolume> = emptyList(),
  val pins: List<String> = emptyList(),
  val network: List<FileEntry> = emptyList(),
  val scanning: Boolean = false,
  val clipboard: Clipboard? = null,
  val showHidden: Boolean = false,
  val sidebarVisible: Boolean = true,
  val previewVisible: Boolean = false,
  val sidebarWidth: Float = 248f,
  val gridSize: Float = 128f,
  val tree: TreeState = TreeState(),
  val ops: List<OpStatus> = emptyList(),
  val dialog: Dialog? = null,
  /** Active onboarding / spotlight tour state (inactive when phase == OnboardingPhase.None). */
  val onboarding: com.droid.wayfinder.data.OnboardingState =
    com.droid.wayfinder.data.OnboardingState(),
  val addressEditing: Boolean = false,
  val textFocus: Boolean = false,
  val canUndo: Boolean = false,
  val closedTabs: List<String> = emptyList(),
  val gridColumns: Int = 1,
  val pageSize: Int = 10,
  val focusSearch: Int = 0,
  /** Path shown in the Quick Look overlay (Space), or null when closed. */
  val quickLook: String? = null,
  val canRedo: Boolean = false,
  /** Dual-pane commander: [secondary] is the right pane (not shown in the tab strip). */
  val dualPane: Boolean = false,
  val secondary: TabState? = null,
  val rightActive: Boolean = false,
  val paletteOpen: Boolean = false,
  /** Most recently visited folders, newest first. */
  val recentFolders: List<String> = emptyList(),
  /** Stars and color tags (shared by all windows). */
  val marks: Marks = Marks(),
  /** Interface zoom factor (0.7–1.6). */
  val zoom: Float = 1f,
  val theme: ThemeMode = ThemeMode.System,
  val rootAccess: Boolean = false,
  /** Waiting for the root manager to allow root access. */
  val rootStarting: Boolean = false,
  /**
   * Why root access couldn't be turned on; Settings shows it, because its dialog covers the toasts.
   */
  val rootError: String? = null,
  /** File operations row above the file list; see [showsFileOpsBar]. */
  val fileOpsBar: FileOpsBarMode = FileOpsBarMode.Auto,
  val touchHold: TouchHold = TouchHold.Auto,
  /** Optional Details-view columns. */
  val modifiedColumn: Boolean = true,
  val typeColumn: Boolean = true,
  val sizeColumn: Boolean = true,
  val tagsColumn: Boolean = false,
  val permsColumn: Boolean = false,
  val columnOrder: List<com.droid.wayfinder.data.SortKey> =
    com.droid.wayfinder.data.DEFAULT_METADATA_COLUMNS,
  val columnWidths: Map<com.droid.wayfinder.data.SortKey, Float> =
    com.droid.wayfinder.data.DEFAULT_COLUMN_WIDTHS,
  /** Whether Wayfinder's bottom item-count bar is visible inside the file pane. */
  val statusBarVisible: Boolean = true,
  /** True when the Android system status bar is hidden by user preference. */
  val hideStatusBar: Boolean = false,
  /** Transient modal navigation drawer open state on compact (< 600.dp) viewports. */
  val compactSidebarOpen: Boolean = false,
  /** Incremented to ask the sidebar to scroll to the active folder (Alt+Shift+L). */
  val treeLocate: Int = 0,
  /** True in windows opened with Ctrl+N (they don't persist the tab session). */
  val secondaryWindow: Boolean = false,
  /** Saved servers and SAF mounts shown in the sidebar. */
  val mounts: List<Mount> = emptyList(),
  /** Every remembered server (also ejected ones), offered in the Connect dialog. */
  val savedServers: List<SavedServer> = emptyList(),
  /** Non-null when launched by another app to pick a file (GET_CONTENT / OPEN_DOCUMENT). */
  val picker: PickerRequest? = null,
  /** Editable target filename in ACTION_CREATE_DOCUMENT ("Save As") picker mode. */
  val createFileName: String = "",
  /** True when a phone is actively connected or paired (USB / Bluetooth / MTP). */
  val phoneConnected: Boolean = false,
  /** True when BLUETOOTH_CONNECT is granted (or not required on API <= 30). */
  val bluetoothPermissionGranted: Boolean = true,
  /** True when Android 17+ ACCESS_LOCAL_NETWORK is granted (or implicitly allowed on API <= 36). */
  val localNetworkPermissionGranted: Boolean = true,
  /**
   * True when Android will no longer display the ACCESS_LOCAL_NETWORK runtime dialog and requires
   * App Settings.
   */
  val localNetworkPermissionPermanentlyDenied: Boolean = false,
  /**
   * True when Googlebook Cross-Device `QuickAccessDocumentsProvider` is enabled in
   * `PackageManager`.
   */
  val quickAccessAvailable: Boolean = false,
  /** Discovered Google Drive accounts on the device. */
  val driveAccounts: List<com.droid.wayfinder.data.DriveAccount> = emptyList(),
  /** Connected Microsoft OneDrive Personal / Microsoft 365 accounts. */
  val oneDriveAccounts: List<OneDriveAccount> = emptyList(),
  /** Saved default Entra Application (Client) ID for Microsoft OneDrive OAuth 2.0. */
  val oneDriveDefaultClientId: String = "",
  /**
   * True while an interactive OneDrive Browser PKCE or Device Code sign-in flow is awaiting
   * completion.
   */
  val oneDriveSigningIn: Boolean = false,
  /** Non-null inline error message for the active ConnectOneDrive dialog. */
  val oneDriveAuthError: String? = null,
  /** Active OAuth 2.0 Device Code session being polled in the ConnectOneDrive dialog, if any. */
  val oneDriveDeviceSession: OneDriveDeviceCodeSession? = null,
  /** Connected Dropbox Personal / Business accounts. */
  val dropboxAccounts: List<DropboxAccount> = emptyList(),
  /** Saved default Dropbox App Key for OAuth 2.0 + PKCE. */
  val dropboxDefaultAppKey: String = "",
  /**
   * True while an interactive Dropbox Browser PKCE or Code Paste sign-in flow is awaiting
   * completion.
   */
  val dropboxSigningIn: Boolean = false,
  /** Non-null inline error message for the active ConnectDropbox dialog. */
  val dropboxAuthError: String? = null,
  /** Active no-redirect PKCE code-paste session in the ConnectDropbox dialog, if any. */
  val dropboxCodeSession: DropboxCodeSession? = null,
  /** Paired smartphone (e.g. Pixel 9) details. */
  val pairedPhone: com.droid.wayfinder.data.PairedPhone? = null,
  /**
   * Discovered Linux development environment root path (`doc://...`, `saf://...`, or local
   * `LinuxFiles`), if available.
   */
  val linuxRootPath: String? = null,
  /**
   * Installed Linux `DocumentsProvider` authority (e.g. AVF Terminal `guestdocuments`) when
   * detected on device.
   */
  val linuxProviderAuthority: String? = null,
  /** Discovered managed Work / Personal profiles via CrossProfileApps. */
  val workProfiles: List<com.droid.wayfinder.data.WorkProfileTarget> = emptyList(),
  /**
   * Width in dp of the active Details-view pane when mounted, used to scope column-move actions to
   * displayed columns.
   */
  val activeDetailsWidthDp: Float? = null,
  /** Effective font scale of the active Details-view pane. */
  val activeFontScale: Float = 1f,
  /** Visibility flags for optional sidebar integrations and sections. */
  val sidebarVisibility: com.droid.wayfinder.data.SidebarVisibility =
    com.droid.wayfinder.data.SidebarVisibility(),
  /** Whether Safe Folder appears in the sidebar and Home Collections when registered. */
  val showSafeFolderInSidebar: Boolean = true,
  /** Whether the pre-flight SAF folder-picker helper tip is enabled. */
  val showSafMountTip: Boolean = true,
  /**
   * Non-null while a tab is detached during a tear/merge drag gesture (hidden from strip until
   * drop/cancel).
   */
  val detachedTabId: Long? = null,
  /** Bounded directory index backing omnibox-style autocomplete in the toolbar address bar. */
  val directoryIndex: DirectoryIndex = DirectoryIndex.EMPTY,
  /** True while a background directory index scan is actively running. */
  val directoryIndexing: Boolean = false,
  /**
   * True while the address bar has an active suggestion that `Tab` should complete rather than
   * moving focus.
   */
  val addressTabCompletable: Boolean = false,
  /**
   * Localized display labels for virtual locations (`Recents`, `Starred`, `Trash`, `Safe Folder`,
   * `Network`, tags, Linux).
   */
  val localizedVirtualLabels: Map<String, String> = emptyMap(),
  /** True when Wayfinder's opt-in on-device AppSearch index for Booklight is enabled. */
  val booklightSearchEnabled: Boolean = false,
  /** Number of files and folders currently published to the Booklight AppSearch index. */
  val booklightIndexedCount: Int = 0,
  /** Installed/paired status of Booklight (`com.meridian11.books.booklight`). */
  val booklightCertStatus: com.droid.wayfinder.BooklightCertStatus =
    com.droid.wayfinder.BooklightCertStatus.NotInstalled,
  /** True while a Booklight AppSearch sync job is running. */
  val booklightSyncing: Boolean = false,
  /** Active Safe Folder modal dialog (setup, authentication, change lock, reset, or info). */
  val safeFolderDialog: SafeFolderDialog? = null,
  /** True when a Safe Folder PIN or password has been configured on this device. */
  val safeFolderConfigured: Boolean = false,
  /**
   * Tab IDs currently unlocked to view `safe://...` (cleared on leaving `safe://`, manual lock,
   * idle timeout, or `ON_STOP`).
   */
  val safeFolderUnlockedTabIds: Set<Long> = emptySet(),
  /**
   * Reason each open locked `safe://` tab was locked so its in-tab locked view informs the user
   * accurately.
   */
  val safeFolderLockReasons: Map<Long, SafeFolderLockReason> = emptyMap(),
  /** Inactivity auto-lock duration (ms) for an unlocked Safe Folder window (0 = disabled). */
  val safeFolderIdleTimeoutMs: Long =
    com.droid.wayfinder.data.Settings.DEFAULT_SAFE_FOLDER_IDLE_TIMEOUT_MS,
  /**
   * Normalized root of `cacheDir/zip-open/enc` so browsing extracted encrypted archives enforces
   * `FLAG_SECURE`.
   */
  val encryptedZipStagingRoot: String = "",
) {
  private fun isEncryptedStagingPath(path: String): Boolean {
    if (encryptedZipStagingRoot.isEmpty()) return false
    val outer = com.droid.wayfinder.data.FsPath.zipSplit(path)?.first ?: path
    if (!com.droid.wayfinder.data.FsPath.isLocalFile(outer)) return false
    return com.droid.wayfinder.data.FsPath.isWithin(
      encryptedZipStagingRoot,
      com.droid.wayfinder.data.FsPath.normalize(outer),
    )
  }

  /**
   * True when `FLAG_SECURE` must be enforced on the window to prevent screenshots/recents
   * thumbnails of Safe Folder or encrypted backups.
   */
  val isSafeFolderScreenSecure: Boolean
    get() =
      safeFolderDialog != null ||
        (tabs.isNotEmpty() &&
          ((com.droid.wayfinder.data.FsPath.isSafe(mainTab.path) &&
            mainTab.id in safeFolderUnlockedTabIds) || isEncryptedStagingPath(mainTab.path))) ||
        (dualPane &&
          secondary != null &&
          ((com.droid.wayfinder.data.FsPath.isSafe(secondary.path) &&
            secondary.id in safeFolderUnlockedTabIds) || isEncryptedStagingPath(secondary.path)))

  /**
   * Tabs currently rendered in the tab strip (excludes [detachedTabId] while torn off mid-drag).
   */
  val visibleTabs: List<TabState>
    get() = if (detachedTabId == null) tabs else tabs.filter { it.id != detachedTabId }

  /**
   * The tab selected in the tab strip (left pane in dual-pane mode), previewing the remaining tab
   * while torn.
   */
  val mainTab: TabState
    get() {
      val pool = visibleTabs.ifEmpty { tabs }
      return pool.firstOrNull { it.id == activeId } ?: pool.first()
    }

  /** The pane that keyboard shortcuts and menus act on. */
  val active: TabState
    get() = if (dualPane && rightActive && secondary != null) secondary else mainTab

  /** The non-focused pane in dual-pane mode. */
  val otherPane: TabState?
    get() = if (!dualPane || secondary == null) null else if (rightActive) mainTab else secondary

  fun tabById(id: Long): TabState? =
    tabs.firstOrNull { it.id == id } ?: secondary?.takeIf { it.id == id }

  val rootLabels: Map<String, String>
    get() =
      localizedVirtualLabels +
        roots.associate { com.droid.wayfinder.data.FsPath.normalize(it.path) to it.label } +
        mounts.associate { com.droid.wayfinder.data.FsPath.normalize(it.path) to it.label } +
        driveAccounts
          .mapNotNull { acc ->
            acc.mountPath
              ?.takeIf { acc.isAccountLinked }
              ?.let {
                com.droid.wayfinder.data.FsPath.normalize(it) to "Drive (${acc.email})"
              }
          }
          .toMap() +
        oneDriveAccounts.associate {
          com.droid.wayfinder.data.FsPath.normalize(it.rootPath) to it.sidebarTitle
        } +
        dropboxAccounts.associate {
          com.droid.wayfinder.data.FsPath.normalize(it.rootPath) to it.sidebarTitle
        } +
        pairedPhone
          ?.takeIf { it.isMounted && it.path != com.droid.wayfinder.data.FsPath.PHONE_ROOT }
          ?.let {
            mapOf(
              com.droid.wayfinder.data.FsPath.normalize(it.path) to it.name,
              com.droid.wayfinder.data.FsPath.PHONE_ROOT to it.name,
            )
          }
          .orEmpty() +
        linuxRootPath
          ?.let {
            mapOf(
              com.droid.wayfinder.data.FsPath.normalize(it) to
                (localizedVirtualLabels["__linux__"] ?: "Linux files"),
            )
          }
          .orEmpty()

  fun titleOf(path: String): String =
    when {
      com.droid.wayfinder.data.FsPath.isVirtual(path) ->
        rootLabels[path] ?: com.droid.wayfinder.data.FsPath.name(path)
      else ->
        rootLabels[com.droid.wayfinder.data.FsPath.normalize(path)]
          ?: com.droid.wayfinder.data.FsPath.name(path)
    }

  /** Normalized path of the primary non-removable Internal storage root, if present. */
  val primaryRootPath: String?
    get() =
      (roots.firstOrNull { !it.removable && it.isPrimary }
          ?: roots.firstOrNull {
            !it.removable && it.label.equals("Internal storage", ignoreCase = true)
          })
        ?.path
        ?.let { com.droid.wayfinder.data.FsPath.normalize(it) }

  /**
   * Human-readable path for headers, details, and the editable address bar (e.g. `Pixel
   * 8a/Documents`).
   */
  fun displayPath(path: String, separator: String = "/"): String =
    com.droid.wayfinder.data.FsPath.friendlyPath(path, rootLabels, separator)

  /**
   * Compact path for the toolbar address bar: omits the redundant `Internal storage` prefix for
   * primary storage.
   */
  fun addressBarPath(path: String): String {
    val norm = com.droid.wayfinder.data.FsPath.normalize(path)
    val primary = primaryRootPath
    if (primary != null) {
      if (norm == primary) return ""
      if (com.droid.wayfinder.data.FsPath.isWithin(primary, norm)) {
        return norm.removePrefix(primary).trimStart('/')
      }
    }
    return displayPath(norm, "/")
  }

  fun isColumnVisible(key: com.droid.wayfinder.data.SortKey): Boolean =
    when (key) {
      com.droid.wayfinder.data.SortKey.Name -> true
      com.droid.wayfinder.data.SortKey.Modified -> modifiedColumn
      com.droid.wayfinder.data.SortKey.Type -> typeColumn
      com.droid.wayfinder.data.SortKey.Size -> sizeColumn
      com.droid.wayfinder.data.SortKey.Tags -> tagsColumn
      com.droid.wayfinder.data.SortKey.Permissions -> permsColumn
    }

  fun isSortKeyAvailable(
    key: com.droid.wayfinder.data.SortKey,
    viewMode: com.droid.wayfinder.data.ViewMode = active.viewMode,
  ): Boolean = viewMode != com.droid.wayfinder.data.ViewMode.Details || isColumnVisible(key)

  fun columnWidth(key: com.droid.wayfinder.data.SortKey): Float =
    (columnWidths[key] ?: com.droid.wayfinder.data.defaultColumnWidth(key)).coerceIn(
      com.droid.wayfinder.data.MIN_COLUMN_WIDTH_DP,
      com.droid.wayfinder.data.MAX_COLUMN_WIDTH_DP,
    )

  val visibleMetadataColumns: List<com.droid.wayfinder.data.SortKey>
    get() =
      com.droid.wayfinder.data.normalizeColumnOrder(columnOrder).filter { isColumnVisible(it) }

  val displayedMetadataColumns: List<com.droid.wayfinder.data.SortKey>
    get() =
      activeDetailsWidthDp?.let { w -> visibleColumnsForWidthDp(this, w, activeFontScale) }
        ?: visibleMetadataColumns
}

val Conflict.label: String
  get() =
    when (this) {
      Conflict.Replace -> "Replace"
      Conflict.KeepBoth -> "Keep both"
      Conflict.Skip -> "Skip"
    }

/** Whether the file operations row shows in a window of this kind. File pickers never show it. */
internal fun AppState.showsFileOpsBar(compact: Boolean, hasDesktopCaption: Boolean): Boolean =
  picker == null &&
    when (fileOpsBar) {
      FileOpsBarMode.On -> true
      FileOpsBarMode.Off -> false
      FileOpsBarMode.Auto -> compact && !hasDesktopCaption
    }
