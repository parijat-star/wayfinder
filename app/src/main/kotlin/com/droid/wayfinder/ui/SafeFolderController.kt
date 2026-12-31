// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.os.Environment
import android.os.SystemClock
import androidx.lifecycle.viewModelScope
import com.droid.wayfinder.AppShortcutSync
import com.droid.wayfinder.R
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.InboundContentItem
import com.droid.wayfinder.data.OutboundDragResolver
import com.droid.wayfinder.data.Progress
import com.droid.wayfinder.data.SafeCredentialValidation
import com.droid.wayfinder.data.SafeFolderAuth
import com.droid.wayfinder.data.SafeFolderDragGrantRegistry
import com.droid.wayfinder.data.SafeFolderInsufficientSpaceException
import com.droid.wayfinder.data.SafeFolderManager
import com.droid.wayfinder.data.SafeFolderMovedIn
import com.droid.wayfinder.data.SafeFolderPartialMoveException
import com.droid.wayfinder.data.SafeFolderPartialMoveOutException
import com.droid.wayfinder.data.SafeLockType
import com.droid.wayfinder.data.SafeVerifyResult
import com.droid.wayfinder.data.WayfinderFileDragRegistry
import com.droid.wayfinder.widget.CollectionWidgetProvider
import com.droid.wayfinder.widget.CollectionWidgetStore
import com.droid.wayfinder.widget.ShortcutWidgetProvider
import com.droid.wayfinder.widget.ShortcutWidgetStore
import java.io.File
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** True when at least one open tab in this window is actively unlocked for Safe Folder. */
internal fun BrowserViewModel.isSafeFolderUnlocked(): Boolean {
  val s = _state.value
  val openSafeIds = buildSet {
    for (t in s.tabs) if (FsPath.isSafe(t.path)) add(t.id)
    val sec = s.secondary
    if (s.dualPane && sec != null && FsPath.isSafe(sec.path)) add(sec.id)
  }
  return synchronized(unlockedSafeTabIds) {
    unlockedSafeTabIds.any { it in openSafeIds }
  }
}

internal fun BrowserViewModel.isTabUnlockedForSafeFolder(tabId: Long): Boolean =
  synchronized(unlockedSafeTabIds) { tabId in unlockedSafeTabIds }

internal fun BrowserViewModel.syncUnlockedSafeTabState() {
  val snapshot = synchronized(unlockedSafeTabIds) { unlockedSafeTabIds.toSet() }
  val configured = safeFolderAuth.isConfigured()
  _state.update { s ->
    val openIds = buildSet {
      for (t in s.tabs) add(t.id)
      s.secondary?.let { add(it.id) }
    }
    val prunedReasons =
      s.safeFolderLockReasons.filterKeys { id ->
        id in openIds && id !in snapshot && s.tabById(id)?.let { FsPath.isSafe(it.path) } == true
      }
    if (
      s.safeFolderUnlockedTabIds == snapshot &&
        s.safeFolderConfigured == configured &&
        s.safeFolderLockReasons == prunedReasons
    ) {
      s
    } else {
      s.copy(
        safeFolderUnlockedTabIds = snapshot,
        safeFolderConfigured = configured,
        safeFolderLockReasons = prunedReasons,
      )
    }
  }
  if (isSafeFolderUnlocked()) {
    if (safeFolderIdleJob?.isActive != true) {
      scheduleSafeFolderIdleTimer()
    }
  } else {
    cancelSafeFolderIdleTimer()
  }
}

/**
 * Records user touch/key activity while Safe Folder is unlocked in O(1) without
 * cancelling/relaunching timers (M9, N9).
 */
fun BrowserViewModel.recordSafeFolderUserActivity() {
  if (!isSafeFolderUnlocked()) return
  lastSafeFolderActivityElapsedMs = SystemClock.elapsedRealtime()
  if (safeFolderIdleJob?.isActive != true) {
    scheduleSafeFolderIdleTimer()
  }
}

internal fun BrowserViewModel.scheduleSafeFolderIdleTimer() {
  cancelSafeFolderIdleTimer()
  val timeoutMs = _state.value.safeFolderIdleTimeoutMs
  if (timeoutMs <= 0L || !isSafeFolderUnlocked()) return
  lastSafeFolderActivityElapsedMs = SystemClock.elapsedRealtime()
  safeFolderIdleJob = viewModelScope.launch {
    while (isSafeFolderUnlocked()) {
      val activeTimeout = _state.value.safeFolderIdleTimeoutMs
      if (activeTimeout <= 0L) return@launch
      val now = SystemClock.elapsedRealtime()
      val elapsed = (now - lastSafeFolderActivityElapsedMs).coerceAtLeast(0L)
      val remaining = activeTimeout - elapsed
      if (remaining <= 0L) {
        if (isSafeFolderUnlocked()) {
          lockSafeFolder(showToast = true, reason = SafeFolderLockReason.Inactivity)
        }
        return@launch
      }
      delay(remaining)
    }
  }
}

internal fun BrowserViewModel.cancelSafeFolderIdleTimer() {
  safeFolderIdleJob?.cancel()
  safeFolderIdleJob = null
}

/** Updates Safe Folder inactivity auto-lock duration (ms; 0 disables idle timeout). */
fun BrowserViewModel.setSafeFolderIdleTimeout(timeoutMs: Long) {
  val clamped = timeoutMs.coerceAtLeast(0L)
  appSettings.safeFolderIdleTimeoutMs = clamped
  _state.update { it.copy(safeFolderIdleTimeoutMs = clamped) }
  if (isSafeFolderUnlocked()) {
    scheduleSafeFolderIdleTimer()
  } else {
    cancelSafeFolderIdleTimer()
  }
}

/**
 * Picks the most recent non-`safe://`, non-staged-cache folder from [t]'s back stack, or primary
 * storage / Recents.
 */
internal fun BrowserViewModel.nonSafeFallbackPath(t: TabState?): String {
  val fromBack = t?.back?.lastOrNull { !FsPath.isSafe(it) && !isStagedViewArchiveZip(it) }
  if (fromBack != null) return fromBack
  return _state.value.roots.firstOrNull()?.path
    ?: primaryStorageRoot.ifBlank { FsPath.RECENTS_ROOT }
}

/**
 * Called whenever tab [tabId] navigates to [newPath]. If it was unlocked for Safe Folder and
 * [newPath] is outside `safe://`, immediately revokes that tab's unlock grant and clears any lock
 * reason.
 */
internal fun BrowserViewModel.onTabLeavingSafeFolderIfNeeded(tabId: Long, newPath: String) {
  if (FsPath.isSafe(newPath)) return
  safeFolderReturnPaths.remove(tabId)
  val removed = synchronized(unlockedSafeTabIds) { unlockedSafeTabIds.remove(tabId) }
  val hadReason = tabId in _state.value.safeFolderLockReasons
  if (hadReason) {
    _state.update { s -> s.copy(safeFolderLockReasons = s.safeFolderLockReasons - tabId) }
  }
  if (removed) {
    syncUnlockedSafeTabState()
    if (!isSafeFolderUnlocked()) {
      onSafeFolderSessionEnded()
    }
  }
}

/**
 * Revokes unlock grants only for closed dual-pane secondary Safe Folder tabs (foreground tabs
 * remain unlocked while Wayfinder stays active in the foreground).
 */
internal fun BrowserViewModel.revokeSecondarySafeTabIfClosed() {
  val s = _state.value
  val sec = s.secondary ?: return
  if (s.dualPane) return
  val removed = synchronized(unlockedSafeTabIds) { unlockedSafeTabIds.remove(sec.id) }
  if (FsPath.isSafe(sec.path)) {
    scrubLockedSafeTabs(targetIds = setOf(sec.id), reason = SafeFolderLockReason.Manual)
  }
  if (removed) {
    syncUnlockedSafeTabState()
    if (!isSafeFolderUnlocked()) {
      onSafeFolderSessionEnded()
    }
  }
}

internal fun BrowserViewModel.onSafeFolderSessionEnded() {
  cancelSafeFolderIdleTimer()
  cancelActiveSafeSessionOps()
  SafeFolderDragGrantRegistry.revokeAll(appContext)
  WayfinderFileDragRegistry.revokeAllSafeOut()
  scrubSafeClipboardPaths()
  closeSafeFolderTransientInspections()
}

private fun BrowserViewModel.scrubSafeClipboardPaths() {
  if (sensitiveSafeClipboardWritten) {
    sensitiveSafeClipboardWritten = false
    runCatching {
      val cm = appContext.getSystemService(android.content.ClipboardManager::class.java)
      if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
        cm?.clearPrimaryClip()
      } else {
        cm?.setPrimaryClip(android.content.ClipData.newPlainText("", ""))
      }
    }
  }
  _state.update { s ->
    val clip = s.clipboard ?: return@update s
    if (clip.paths.none { FsPath.isSafe(it) }) return@update s
    val kept = clip.paths.filterNot { FsPath.isSafe(it) }
    s.copy(clipboard = if (kept.isEmpty()) null else clip.copy(paths = kept))
  }
}

private fun BrowserViewModel.closeSafeFolderTransientInspections() {
  _state.update { s ->
    val qlSafe = s.quickLook?.let { FsPath.isSafe(it) } == true
    val propsSafe =
      (s.dialog as? Dialog.Properties)?.entries?.any { FsPath.isSafe(it.path) } == true
    val exportOpen = s.safeFolderDialog is SafeFolderDialog.ExportBackup
    if (!qlSafe && !propsSafe && !exportOpen) {
      s
    } else {
      s.copy(
        quickLook = if (qlSafe) null else s.quickLook,
        dialog = if (propsSafe) null else s.dialog,
        safeFolderDialog = if (exportOpen) null else s.safeFolderDialog,
      )
    }
  }
}

/**
 * Scrubs all in-memory file listings, selections, and queries from locked `safe://` tabs while
 * keeping the tab open at `safe://` with [reason] so the UI shows the locked state and Unlock CTA
 * instead of silently reverting the user to a previous folder.
 */
private fun BrowserViewModel.scrubLockedSafeTabs(
  targetIds: Set<Long>? = null,
  reason: SafeFolderLockReason = SafeFolderLockReason.Manual,
) {
  val curState = _state.value
  val affectedIds = buildList {
    for (t in curState.tabs) {
      if ((targetIds == null || t.id in targetIds) && FsPath.isSafe(t.path)) add(t.id)
    }
    curState.secondary?.let { sec ->
      if ((targetIds == null || sec.id in targetIds) && FsPath.isSafe(sec.path)) add(sec.id)
    }
  }
  for (id in affectedIds) {
    clearTabLoadTracking(id)
  }
  if (affectedIds.isNotEmpty()) {
    cancelSearchIfForTabs(affectedIds)
  }
  _state.update { s ->
    val updatedReasons = LinkedHashMap(s.safeFolderLockReasons)
    fun scrubTab(t: TabState): TabState {
      val shouldScrub = (targetIds == null || t.id in targetIds) && FsPath.isSafe(t.path)
      if (!shouldScrub) return t
      if (t.path != FsPath.SAFE_ROOT) {
        safeFolderReturnPaths[t.id] = t.path
      }
      updatedReasons[t.id] = reason
      return t.copy(
        path = FsPath.SAFE_ROOT,
        back = t.back.filterNot { FsPath.isSafe(it) },
        forward = t.forward.filterNot { FsPath.isSafe(it) },
        entries = emptyList(),
        selection = emptySet(),
        focused = null,
        anchor = null,
        query = "",
        searchResults = null,
        searching = false,
        loading = false,
        error = null,
      )
    }
    s.copy(
      tabs = s.tabs.map(::scrubTab),
      secondary = s.secondary?.let(::scrubTab),
      safeFolderLockReasons = updatedReasons,
    )
  }
}

/**
 * Requests opening Safe Folder (or a subfolder [targetPath] inside it).
 *
 * - Blocked completely when Wayfinder is acting as an external file/folder picker.
 * - Prompts [SafeFolderDialog.Setup] if Safe Folder has not been configured yet.
 * - Prompts [SafeFolderDialog.Authenticate] whenever entering Safe Folder from a non-unlocked tab
 *   or unlocking a locked Safe Folder tab.
 */
fun BrowserViewModel.openSafeFolder(
  targetPath: String = FsPath.SAFE_ROOT,
  tabId: Long = _state.value.active.id,
  inNewTab: Boolean = false,
) {
  if (_state.value.picker != null) {
    toast(str(R.string.toast_safe_folder_no_external_expose))
    return
  }
  val normTarget =
    FsPath.normalize(targetPath).let { if (FsPath.isSafe(it)) it else FsPath.SAFE_ROOT }
  val curTab = _state.value.tabById(tabId)
  if (
    !inNewTab && curTab != null && FsPath.isSafe(curTab.path) && isTabUnlockedForSafeFolder(tabId)
  ) {
    recordSafeFolderUserActivity()
    navigateUnlockedSafeTab(normTarget, tabId)
    return
  }
  val effectiveTarget =
    if (
      !inNewTab && normTarget == FsPath.SAFE_ROOT && curTab != null && FsPath.isSafe(curTab.path)
    ) {
      safeFolderReturnPaths[tabId]?.takeIf { FsPath.isSafe(it) } ?: FsPath.SAFE_ROOT
    } else {
      normTarget
    }
  val purpose =
    SafeAuthPurpose.OpenSafeFolder(
      targetSafePath = effectiveTarget,
      tabId = tabId,
      inNewTab = inNewTab,
    )
  promptSafeFolderAuthOrSetup(purpose)
}

/**
 * `Ctrl+Shift+L`: locks Safe Folder when currently viewing it unlocked; otherwise prompts to
 * open/unlock it.
 */
fun BrowserViewModel.toggleOpenOrLockSafeFolder() {
  val s = _state.value
  if (FsPath.isSafe(s.active.path) && isTabUnlockedForSafeFolder(s.active.id)) {
    lockSafeFolder(showToast = true, reason = SafeFolderLockReason.Manual)
  } else {
    openSafeFolder(
      targetPath = if (FsPath.isSafe(s.active.path)) s.active.path else FsPath.SAFE_ROOT,
    )
  }
}

/**
 * Locks Safe Folder immediately, cancelling vault-reading ops, scrubbing clipboard, URI grants, and
 * entries while keeping the tab in locked state.
 */
fun BrowserViewModel.lockSafeFolder(
  showToast: Boolean = false,
  reason: SafeFolderLockReason = SafeFolderLockReason.Manual,
) {
  val hadUnlocked =
    synchronized(unlockedSafeTabIds) {
      val nonEmpty = unlockedSafeTabIds.isNotEmpty()
      unlockedSafeTabIds.clear()
      nonEmpty
    }
  val hadSafeTabs =
    _state.value.tabs.any { FsPath.isSafe(it.path) } ||
      (_state.value.secondary?.let { FsPath.isSafe(it.path) } == true)
  onSafeFolderSessionEnded()
  if (hadSafeTabs) {
    scrubLockedSafeTabs(targetIds = null, reason = reason)
  }
  syncUnlockedSafeTabState()
  if (showToast && hadUnlocked) {
    toast(str(R.string.toast_safe_folder_locked))
  }
}

/**
 * Lifecycle `ON_STOP` / `ACTION_SCREEN_OFF` hook: locks Safe Folder in place and dismisses
 * in-flight Safe Folder dialogs.
 */
fun BrowserViewModel.onSafeFolderAppStopped() {
  safeFolderDialogGen.incrementAndGet()
  if (_state.value.safeFolderDialog != null && pendingSafeDeviceCredentialPurpose == null) {
    dismissSafeFolderDialog(restoreSettings = false)
  }
  lockSafeFolder(showToast = false, reason = SafeFolderLockReason.AppBackgrounded)
}

fun BrowserViewModel.requestSetupSafeFolder() {
  if (_state.value.picker != null) return
  rememberSettingsIfOpenForSafeDialog()
  showSafeFolderDialog(SafeFolderDialog.Setup(afterSetup = null))
}

fun BrowserViewModel.requestChangeSafeFolderLock() {
  if (!safeFolderAuth.isConfigured()) {
    requestSetupSafeFolder()
    return
  }
  val lockType = safeFolderAuth.configuredLockType()
  rememberSettingsIfOpenForSafeDialog()
  if (lockType == null) {
    val unavailable = safeFolderAuth.isStorageUnavailable()
    showSafeFolderDialog(
      SafeFolderDialog.ChangeLock(
        currentLockType = SafeLockType.Pin,
        error =
          str(
            if (unavailable) R.string.safe_folder_err_storage_unavailable
            else R.string.safe_folder_err_corrupted,
          ),
        storageCorrupted = !unavailable,
      ),
    )
    return
  }
  showSafeFolderDialog(
    SafeFolderDialog.ChangeLock(
      currentLockType = lockType,
      cooldownRemainingMs = safeFolderAuth.remainingCooldownMs(),
    ),
  )
}

fun BrowserViewModel.requestResetSafeFolder() {
  rememberSettingsIfOpenForSafeDialog()
  val configured = safeFolderAuth.isConfigured()
  val lockType = safeFolderAuth.configuredLockType()
  val corrupted = configured && lockType == null && !safeFolderAuth.isStorageUnavailable()
  showSafeFolderDialog(
    SafeFolderDialog.ResetConfirm(
      lockType = lockType,
      forgotMode = corrupted || !configured,
      cooldownRemainingMs = if (lockType != null) safeFolderAuth.remainingCooldownMs() else 0L,
    ),
  )
}

fun BrowserViewModel.toggleResetSafeFolderForgotMode(forgot: Boolean) {
  _state.update { s ->
    val cur = s.safeFolderDialog as? SafeFolderDialog.ResetConfirm ?: return@update s
    s.copy(
      safeFolderDialog =
        cur.copy(
          forgotMode = forgot,
          error = null,
        ),
    )
  }
}

fun BrowserViewModel.requestSafeFolderDeviceCredential(purpose: SafeDeviceCredentialPurpose) {
  // Refuse launching lock-recreation device auth unless the persisted record is genuinely
  // unreadable (N1).
  if (
    purpose == SafeDeviceCredentialPurpose.RecreateCorruptedLock && !safeFolderAuth.isCorrupted()
  ) {
    return
  }
  pendingSafeDeviceCredentialPurpose = purpose
  emitEvent(UiEvent.ConfirmDeviceCredential(purpose))
}

fun BrowserViewModel.onSafeFolderDeviceCredentialResult(
  purpose: SafeDeviceCredentialPurpose,
  verified: Boolean,
  noDeviceLock: Boolean = false,
) {
  pendingSafeDeviceCredentialPurpose = null
  when (purpose) {
    SafeDeviceCredentialPurpose.ForgotReset -> {
      // Destructive Forgot-PIN reset still requires typing "RESET"; allow noDeviceLock devices to
      // reset.
      val authorized = verified || noDeviceLock
      if (!authorized) {
        toast(str(R.string.toast_safe_folder_device_lock_failed))
        return
      }
      _state.update { s ->
        val cur = s.safeFolderDialog as? SafeFolderDialog.ResetConfirm ?: return@update s
        s.copy(
          safeFolderDialog =
            cur.copy(
              forgotMode = true,
              deviceCredentialVerified = true,
              error = null,
            ),
        )
      }
    }
    SafeDeviceCredentialPurpose.RecreateCorruptedLock -> {
      // NEVER treat noDeviceLock as authorization to recreate a Safe Folder lock, and strictly
      // verify that the stored auth record is actually unreadable/corrupted right now (N1).
      if (noDeviceLock) {
        toast(str(R.string.safe_folder_err_recreate_requires_device_lock))
        return
      }
      if (!verified) {
        toast(str(R.string.toast_safe_folder_device_lock_failed))
        return
      }
      if (!safeFolderAuth.isCorrupted()) {
        return
      }
      val pendingAfter = (_state.value.safeFolderDialog as? SafeFolderDialog.Authenticate)?.purpose
      showSafeFolderDialog(
        SafeFolderDialog.Setup(
          afterSetup = pendingAfter,
          recreateAfterCorruption = true,
        ),
      )
    }
    SafeDeviceCredentialPurpose.ClearLockoutCooldown -> {
      // Clearing lockout cooldown requires an actual device screen lock credential (never
      // noDeviceLock)
      // and NEVER unlocks Safe Folder or modifies its PIN/password (N5).
      if (noDeviceLock) {
        toast(str(R.string.safe_folder_err_recreate_requires_device_lock))
        return
      }
      if (!verified) {
        toast(str(R.string.toast_safe_folder_device_lock_failed))
        return
      }
      viewModelScope.launch {
        val cleared =
          withContext(Dispatchers.IO) {
            safeFolderAuth.clearCooldownAfterDeviceAuth()
          }
        if (!cleared) {
          _state.update { s ->
            val updated =
              when (val d = s.safeFolderDialog) {
                is SafeFolderDialog.Authenticate ->
                  d.copy(error = str(R.string.safe_folder_err_storage_unavailable))
                is SafeFolderDialog.ChangeLock ->
                  d.copy(error = str(R.string.safe_folder_err_storage_unavailable))
                is SafeFolderDialog.ResetConfirm ->
                  d.copy(error = str(R.string.safe_folder_err_storage_unavailable))
                else -> d
              }
            s.copy(safeFolderDialog = updated)
          }
          return@launch
        }
        _state.update { s ->
          val updated =
            when (val d = s.safeFolderDialog) {
              is SafeFolderDialog.Authenticate -> d.copy(cooldownRemainingMs = 0L, error = null)
              is SafeFolderDialog.ChangeLock -> d.copy(cooldownRemainingMs = 0L, error = null)
              is SafeFolderDialog.ResetConfirm -> d.copy(cooldownRemainingMs = 0L, error = null)
              else -> d
            }
          s.copy(safeFolderDialog = updated)
        }
        toast(str(R.string.toast_safe_folder_cooldown_cleared))
      }
    }
  }
}

fun BrowserViewModel.requestExportSafeFolderBackup() {
  if (!isSafeFolderUnlocked() || _state.value.picker != null) return
  recordSafeFolderUserActivity()
  // Require fresh Safe Folder PIN/password confirmation before dumping an encrypted backup (N3).
  promptSafeFolderAuthOrSetup(SafeAuthPurpose.ExportSafeFolderBackup)
}

fun BrowserViewModel.submitExportSafeFolderBackup(password: String, confirmation: String) {
  if (!isSafeFolderUnlocked()) {
    dismissSafeFolderDialog(restoreSettings = false)
    return
  }
  val validation = SafeFolderAuth.validateExportPassword(password, confirmation)
  val validationErr =
    when (validation) {
      is SafeCredentialValidation.TooShort ->
        str(R.string.safe_folder_export_password_too_short, validation.minLength)
      else -> formatSafeCredentialValidationError(validation)
    }
  if (validationErr != null) {
    _state.update { s ->
      val cur = s.safeFolderDialog as? SafeFolderDialog.ExportBackup ?: return@update s
      s.copy(safeFolderDialog = cur.copy(error = validationErr))
    }
    return
  }
  _state.update { it.copy(safeFolderDialog = null) }
  val validRoots = validLocalStorageRootsForSafeFolder()
  val destDir = File(primaryStorageRoot, Environment.DIRECTORY_DOWNLOADS)
  val title = str(R.string.op_exporting_safe_folder_backup)
  runSafeFolderTransferOp(
    title = title,
    trackForSafeLock = true,
    work = { report ->
      safeFolderManager.exportEncryptedBackupZip(
        destDir = destDir,
        password = password,
        validRestoreRoots = validRoots,
        onProgress = { done, total, current ->
          report(Progress(title, doneItems = done, totalItems = total, current = current))
        },
      )
    },
    after = { createdZip ->
      scanLocalMediaPaths(listOf(createdZip.path))
      toast(str(R.string.toast_safe_folder_backup_exported, createdZip.name))
    },
  )
}

fun BrowserViewModel.showSafeFolderInfo() {
  rememberSettingsIfOpenForSafeDialog()
  showSafeFolderDialog(SafeFolderDialog.Info)
}

fun BrowserViewModel.setShowSafeFolderInSidebar(
  visible: Boolean,
  fromSidebarMenu: Boolean = false,
) {
  appSettings.showSafeFolderInSidebar = visible
  _state.update { it.copy(showSafeFolderInSidebar = visible) }
  if (!visible && fromSidebarMenu) {
    toast(str(R.string.toast_safe_folder_hidden))
  }
}

fun BrowserViewModel.dismissSafeFolderDialog(restoreSettings: Boolean = true) {
  safeFolderDialogGen.incrementAndGet()
  pendingSafeDeviceCredentialPurpose = null
  val pendingCallback = pendingSafeImportCallback
  pendingSafeImportCallback = null
  pendingCallback?.invoke()
  val backSection = returnToSettingsAfterSafeDialog.takeIf { restoreSettings }
  returnToSettingsAfterSafeDialog = null
  _state.update { s ->
    s.copy(
      safeFolderDialog = null,
      dialog =
        if (backSection != null && s.dialog == null) Dialog.Settings(backSection) else s.dialog,
    )
  }
}

private fun BrowserViewModel.rememberSettingsIfOpenForSafeDialog() {
  val cur = _state.value.dialog
  if (cur is Dialog.Settings) {
    returnToSettingsAfterSafeDialog = cur.initialSection
    showDialog(null)
  }
}

private fun BrowserViewModel.showSafeFolderDialog(d: SafeFolderDialog) {
  safeFolderDialogGen.incrementAndGet()
  cancelAddressAutocomplete()
  _state.update {
    it.copy(
      safeFolderDialog = d,
      paletteOpen = false,
      compactSidebarOpen = false,
      addressEditing = false,
      addressTabCompletable = false,
    )
  }
}

private fun BrowserViewModel.promptSafeFolderAuthOrSetup(purpose: SafeAuthPurpose) {
  if (!safeFolderAuth.isConfigured()) {
    showSafeFolderDialog(SafeFolderDialog.Setup(afterSetup = purpose))
    return
  }
  val lockType = safeFolderAuth.configuredLockType()
  if (lockType == null) {
    val unavailable = safeFolderAuth.isStorageUnavailable()
    showSafeFolderDialog(
      SafeFolderDialog.Authenticate(
        purpose = purpose,
        lockType = SafeLockType.Pin,
        error =
          str(
            if (unavailable) R.string.safe_folder_err_storage_unavailable
            else R.string.safe_folder_err_corrupted,
          ),
        storageCorrupted = !unavailable,
      ),
    )
    return
  }
  val cooldownMs = safeFolderAuth.remainingCooldownMs()
  val cooldownError =
    if (cooldownMs > 0L) {
      str(R.string.safe_folder_err_cooldown_seconds, cooldownSeconds(cooldownMs))
    } else {
      null
    }
  showSafeFolderDialog(
    SafeFolderDialog.Authenticate(
      purpose = purpose,
      lockType = lockType,
      error = cooldownError,
      cooldownRemainingMs = cooldownMs,
    ),
  )
}

internal fun BrowserViewModel.formatSafeCredentialValidationError(
  validation: SafeCredentialValidation,
): String? =
  when (validation) {
    SafeCredentialValidation.Valid -> null
    SafeCredentialValidation.PinDigitsOnly -> str(R.string.safe_folder_err_pin_digits)
    is SafeCredentialValidation.TooShort ->
      str(R.string.safe_folder_err_too_short, validation.minLength)
    is SafeCredentialValidation.TooLong ->
      str(R.string.safe_folder_err_too_long, validation.maxLength)
    SafeCredentialValidation.ConfirmationMismatch -> str(R.string.safe_folder_err_mismatch)
  }

private fun cooldownSeconds(ms: Long): Int =
  ceil(ms.coerceAtLeast(1L) / 1000.0).toInt().coerceAtLeast(1)

fun BrowserViewModel.submitSafeFolderSetup(
  type: SafeLockType,
  secret: String,
  confirmation: String,
) {
  val setupDialog = _state.value.safeFolderDialog as? SafeFolderDialog.Setup ?: return
  if (setupDialog.verifying) return
  val validation = SafeFolderAuth.validateNewCredential(type, secret, confirmation)
  val validationErr = formatSafeCredentialValidationError(validation)
  if (validationErr != null) {
    _state.update { s ->
      val cur = s.safeFolderDialog as? SafeFolderDialog.Setup ?: return@update s
      s.copy(safeFolderDialog = cur.copy(error = validationErr))
    }
    return
  }
  val expectedGen = safeFolderDialogGen.get()
  _state.update { s ->
    val cur = s.safeFolderDialog as? SafeFolderDialog.Setup ?: return@update s
    s.copy(safeFolderDialog = cur.copy(error = null, verifying = true))
  }
  viewModelScope.launch {
    val created =
      withContext(Dispatchers.Default) {
        if (setupDialog.recreateAfterCorruption) {
          safeFolderAuth.recreateLockAfterCorruption(type, secret, confirmation)
        } else {
          safeFolderAuth.setup(type, secret, confirmation)
        }
      }
    if (
      safeFolderDialogGen.get() != expectedGen ||
        _state.value.safeFolderDialog !is SafeFolderDialog.Setup
    ) {
      if (created) {
        _state.update { it.copy(safeFolderConfigured = true) }
      }
      return@launch
    }
    if (!created) {
      _state.update { s ->
        val cur = s.safeFolderDialog as? SafeFolderDialog.Setup ?: return@update s
        s.copy(
          safeFolderDialog =
            cur.copy(error = str(R.string.safe_folder_err_corrupted), verifying = false),
        )
      }
      return@launch
    }
    val afterPurpose = setupDialog.afterSetup
    val importDone = pendingSafeImportCallback
    pendingSafeImportCallback = null
    val backSection = if (afterPurpose == null) returnToSettingsAfterSafeDialog else null
    returnToSettingsAfterSafeDialog = null
    _state.update { s ->
      s.copy(
        safeFolderConfigured = true,
        safeFolderDialog = null,
        dialog =
          if (backSection != null && s.dialog == null) Dialog.Settings(backSection) else s.dialog,
      )
    }
    toast(
      str(
        if (setupDialog.recreateAfterCorruption) R.string.toast_safe_folder_lock_recreated
        else R.string.toast_safe_folder_lock_created,
      ),
    )
    if (afterPurpose != null) {
      fulfillAuthenticatedSafePurpose(afterPurpose, importDone)
    }
  }
}

fun BrowserViewModel.submitSafeFolderAuth(secret: String) {
  val authDialog = _state.value.safeFolderDialog as? SafeFolderDialog.Authenticate ?: return
  if (authDialog.verifying || secret.isEmpty()) return
  val expectedGen = safeFolderDialogGen.get()
  _state.update { s ->
    val cur = s.safeFolderDialog as? SafeFolderDialog.Authenticate ?: return@update s
    s.copy(safeFolderDialog = cur.copy(error = null, verifying = true))
  }
  viewModelScope.launch {
    val result = withContext(Dispatchers.Default) { safeFolderAuth.verify(secret) }
    if (
      safeFolderDialogGen.get() != expectedGen ||
        _state.value.safeFolderDialog !is SafeFolderDialog.Authenticate
    ) {
      return@launch
    }
    when (result) {
      SafeVerifyResult.Verified -> {
        val purpose = authDialog.purpose
        val importDone = pendingSafeImportCallback
        pendingSafeImportCallback = null
        returnToSettingsAfterSafeDialog = null
        _state.update { it.copy(safeFolderDialog = null, safeFolderConfigured = true) }
        fulfillAuthenticatedSafePurpose(purpose, importDone)
      }
      is SafeVerifyResult.CooldownActive -> {
        val secs = cooldownSeconds(result.remainingMs)
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.Authenticate ?: return@update s
          s.copy(
            safeFolderDialog =
              cur.copy(
                error = str(R.string.safe_folder_err_cooldown_seconds, secs),
                cooldownRemainingMs = result.remainingMs,
                verifying = false,
              ),
          )
        }
      }
      is SafeVerifyResult.WrongCredential -> {
        val msg =
          if (result.cooldownRemainingMs > 0L) {
            str(
              R.string.safe_folder_err_cooldown_seconds,
              cooldownSeconds(result.cooldownRemainingMs),
            )
          } else if (authDialog.lockType == SafeLockType.Pin) {
            str(R.string.safe_folder_err_wrong_pin)
          } else {
            str(R.string.safe_folder_err_wrong_password)
          }
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.Authenticate ?: return@update s
          s.copy(
            safeFolderDialog =
              cur.copy(
                error = msg,
                cooldownRemainingMs = result.cooldownRemainingMs,
                verifying = false,
              ),
          )
        }
      }
      SafeVerifyResult.NotConfigured -> {
        _state.update { s ->
          s.copy(
            safeFolderConfigured = false,
            safeFolderDialog = SafeFolderDialog.Setup(afterSetup = authDialog.purpose),
          )
        }
      }
      SafeVerifyResult.StorageCorrupted -> {
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.Authenticate ?: return@update s
          s.copy(
            safeFolderDialog =
              cur.copy(
                error = str(R.string.safe_folder_err_corrupted),
                storageCorrupted = true,
                verifying = false,
              ),
          )
        }
      }
      SafeVerifyResult.StorageUnavailable -> {
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.Authenticate ?: return@update s
          s.copy(
            safeFolderDialog =
              cur.copy(
                error = str(R.string.safe_folder_err_storage_unavailable),
                storageCorrupted = false,
                verifying = false,
              ),
          )
        }
      }
      is SafeVerifyResult.InvalidNewCredential -> {
        val msg = formatSafeCredentialValidationError(result.validation)
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.Authenticate ?: return@update s
          s.copy(safeFolderDialog = cur.copy(error = msg, verifying = false))
        }
      }
    }
  }
}

fun BrowserViewModel.submitSafeFolderChangeLock(
  currentSecret: String,
  newType: SafeLockType,
  newSecret: String,
  confirmation: String,
) {
  val changeDialog = _state.value.safeFolderDialog as? SafeFolderDialog.ChangeLock ?: return
  if (changeDialog.verifying) return
  val validation = SafeFolderAuth.validateNewCredential(newType, newSecret, confirmation)
  val validationErr = formatSafeCredentialValidationError(validation)
  if (validationErr != null) {
    _state.update { s ->
      val cur = s.safeFolderDialog as? SafeFolderDialog.ChangeLock ?: return@update s
      s.copy(safeFolderDialog = cur.copy(error = validationErr))
    }
    return
  }
  val expectedGen = safeFolderDialogGen.get()
  _state.update { s ->
    val cur = s.safeFolderDialog as? SafeFolderDialog.ChangeLock ?: return@update s
    s.copy(safeFolderDialog = cur.copy(error = null, verifying = true))
  }
  viewModelScope.launch {
    val result =
      withContext(Dispatchers.Default) {
        safeFolderAuth.changeLock(currentSecret, newType, newSecret, confirmation)
      }
    if (
      safeFolderDialogGen.get() != expectedGen ||
        _state.value.safeFolderDialog !is SafeFolderDialog.ChangeLock
    ) {
      if (result == SafeVerifyResult.Verified) {
        lockSafeFolder(showToast = false, reason = SafeFolderLockReason.Manual)
      }
      return@launch
    }
    when (result) {
      SafeVerifyResult.Verified -> {
        val backSection = returnToSettingsAfterSafeDialog
        returnToSettingsAfterSafeDialog = null
        lockSafeFolder(showToast = false, reason = SafeFolderLockReason.Manual)
        _state.update { s ->
          s.copy(
            safeFolderConfigured = true,
            safeFolderDialog = null,
            dialog =
              if (backSection != null && s.dialog == null) Dialog.Settings(backSection)
              else s.dialog,
          )
        }
        toast(str(R.string.toast_safe_folder_lock_changed))
      }
      is SafeVerifyResult.CooldownActive -> {
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.ChangeLock ?: return@update s
          s.copy(
            safeFolderDialog =
              cur.copy(
                error =
                  str(
                    R.string.safe_folder_err_cooldown_seconds,
                    cooldownSeconds(result.remainingMs),
                  ),
                cooldownRemainingMs = result.remainingMs,
                verifying = false,
              ),
          )
        }
      }
      is SafeVerifyResult.WrongCredential -> {
        val msg =
          if (result.cooldownRemainingMs > 0L) {
            str(
              R.string.safe_folder_err_cooldown_seconds,
              cooldownSeconds(result.cooldownRemainingMs),
            )
          } else if (changeDialog.currentLockType == SafeLockType.Pin) {
            str(R.string.safe_folder_err_wrong_pin)
          } else {
            str(R.string.safe_folder_err_wrong_password)
          }
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.ChangeLock ?: return@update s
          s.copy(
            safeFolderDialog =
              cur.copy(
                error = msg,
                cooldownRemainingMs = result.cooldownRemainingMs,
                verifying = false,
              ),
          )
        }
      }
      is SafeVerifyResult.InvalidNewCredential -> {
        val msg = formatSafeCredentialValidationError(result.validation)
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.ChangeLock ?: return@update s
          s.copy(safeFolderDialog = cur.copy(error = msg, verifying = false))
        }
      }
      SafeVerifyResult.NotConfigured,
      SafeVerifyResult.StorageCorrupted -> {
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.ChangeLock ?: return@update s
          s.copy(
            safeFolderDialog =
              cur.copy(
                error = str(R.string.safe_folder_err_corrupted),
                storageCorrupted = true,
                verifying = false,
              ),
          )
        }
      }
      SafeVerifyResult.StorageUnavailable -> {
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.ChangeLock ?: return@update s
          s.copy(
            safeFolderDialog =
              cur.copy(
                error = str(R.string.safe_folder_err_storage_unavailable),
                storageCorrupted = false,
                verifying = false,
              ),
          )
        }
      }
    }
  }
}

/**
 * Permanently resets Safe Folder and wipes all vaulted files ONLY after verifying either:
 * 1. The user's current Safe Folder PIN/password (`secret`), OR
 * 2. Android's system device lock (`deviceCredentialVerified == true`) PLUS typing `RESET` in
 *    Forgot-PIN mode.
 *
 * Refuses unauthenticated calls (C3) so an unlocked phone cannot wipe Safe Folder in one tap.
 */
fun BrowserViewModel.confirmResetSafeFolder(
  secret: String = "",
  typedResetWord: String = "",
) {
  val resetDialog = _state.value.safeFolderDialog as? SafeFolderDialog.ResetConfirm ?: return
  if (resetDialog.verifying) return
  if (resetDialog.forgotMode) {
    if (!resetDialog.deviceCredentialVerified || typedResetWord.trim() != "RESET") {
      _state.update { s ->
        val cur = s.safeFolderDialog as? SafeFolderDialog.ResetConfirm ?: return@update s
        s.copy(
          safeFolderDialog = cur.copy(error = str(R.string.safe_folder_err_reset_auth_required)),
        )
      }
      return
    }
    executeAuthenticatedSafeFolderReset()
    return
  }
  if (secret.isEmpty()) {
    _state.update { s ->
      val cur = s.safeFolderDialog as? SafeFolderDialog.ResetConfirm ?: return@update s
      s.copy(safeFolderDialog = cur.copy(error = str(R.string.safe_folder_err_reset_auth_required)))
    }
    return
  }
  val expectedGen = safeFolderDialogGen.get()
  _state.update { s ->
    val cur = s.safeFolderDialog as? SafeFolderDialog.ResetConfirm ?: return@update s
    s.copy(safeFolderDialog = cur.copy(error = null, verifying = true))
  }
  viewModelScope.launch {
    val result = withContext(Dispatchers.Default) { safeFolderAuth.verify(secret) }
    if (
      safeFolderDialogGen.get() != expectedGen ||
        _state.value.safeFolderDialog !is SafeFolderDialog.ResetConfirm
    ) {
      return@launch
    }
    when (result) {
      SafeVerifyResult.Verified -> executeAuthenticatedSafeFolderReset()
      is SafeVerifyResult.CooldownActive -> {
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.ResetConfirm ?: return@update s
          s.copy(
            safeFolderDialog =
              cur.copy(
                error =
                  str(
                    R.string.safe_folder_err_cooldown_seconds,
                    cooldownSeconds(result.remainingMs),
                  ),
                cooldownRemainingMs = result.remainingMs,
                verifying = false,
              ),
          )
        }
      }
      is SafeVerifyResult.WrongCredential -> {
        val msg =
          if (result.cooldownRemainingMs > 0L) {
            str(
              R.string.safe_folder_err_cooldown_seconds,
              cooldownSeconds(result.cooldownRemainingMs),
            )
          } else if (resetDialog.lockType == SafeLockType.Pin) {
            str(R.string.safe_folder_err_wrong_pin)
          } else {
            str(R.string.safe_folder_err_wrong_password)
          }
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.ResetConfirm ?: return@update s
          s.copy(
            safeFolderDialog =
              cur.copy(
                error = msg,
                cooldownRemainingMs = result.cooldownRemainingMs,
                verifying = false,
              ),
          )
        }
      }
      SafeVerifyResult.NotConfigured -> {
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.ResetConfirm ?: return@update s
          s.copy(
            safeFolderDialog =
              cur.copy(
                forgotMode = true,
                error = str(R.string.safe_folder_err_reset_auth_required),
                verifying = false,
              ),
          )
        }
      }
      SafeVerifyResult.StorageCorrupted,
      is SafeVerifyResult.InvalidNewCredential -> {
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.ResetConfirm ?: return@update s
          s.copy(
            safeFolderDialog =
              cur.copy(
                forgotMode = true,
                error = str(R.string.safe_folder_err_corrupted),
                verifying = false,
              ),
          )
        }
      }
      SafeVerifyResult.StorageUnavailable -> {
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.ResetConfirm ?: return@update s
          s.copy(
            safeFolderDialog =
              cur.copy(
                error = str(R.string.safe_folder_err_storage_unavailable),
                verifying = false,
              ),
          )
        }
      }
    }
  }
}

private fun BrowserViewModel.executeAuthenticatedSafeFolderReset() {
  val backSection = returnToSettingsAfterSafeDialog
  returnToSettingsAfterSafeDialog = null
  // On permanent reset, evict any open Safe Folder tabs back to a valid folder since the vault &
  // lock are wiped.
  synchronized(unlockedSafeTabIds) { unlockedSafeTabIds.clear() }
  safeFolderReturnPaths.clear()
  onSafeFolderSessionEnded()
  val reloadIds = ArrayList<Long>()
  _state.update { s ->
    fun evictTab(t: TabState): TabState {
      if (!FsPath.isSafe(t.path)) return t
      reloadIds += t.id
      return t.copy(
        path = nonSafeFallbackPath(t),
        back = t.back.filterNot { FsPath.isSafe(it) },
        forward = t.forward.filterNot { FsPath.isSafe(it) },
        entries = emptyList(),
        selection = emptySet(),
        focused = null,
        anchor = null,
        query = "",
        searchResults = null,
        searching = false,
        loading = false,
        error = null,
      )
    }
    s.copy(
      tabs = s.tabs.map(::evictTab),
      secondary = s.secondary?.let(::evictTab),
      safeFolderUnlockedTabIds = emptySet(),
      safeFolderLockReasons = emptyMap(),
    )
  }
  if (reloadIds.isNotEmpty()) {
    persist()
    val vis = visibleTabIds(_state.value)
    for (id in reloadIds.distinct()) {
      if (id in vis) load(id) else markTabStale(id)
    }
    revealInTree(_state.value.active.path)
  }
  viewModelScope.launch {
    withContext(Dispatchers.IO) {
      safeFolderManager.resetAllAsync(appContext)
      safeFolderAuth.reset()
    }
    _state.update { s ->
      s.copy(
        safeFolderConfigured = false,
        safeFolderDialog = null,
        dialog =
          if (backSection != null && s.dialog == null) Dialog.Settings(backSection) else s.dialog,
      )
    }
    toast(str(R.string.toast_safe_folder_reset))
  }
}

private fun BrowserViewModel.fulfillAuthenticatedSafePurpose(
  purpose: SafeAuthPurpose,
  importOnDone: (() -> Unit)?,
) {
  when (purpose) {
    is SafeAuthPurpose.OpenSafeFolder -> {
      if (purpose.inNewTab) {
        val t = newTabState(purpose.targetSafePath)
        synchronized(unlockedSafeTabIds) { unlockedSafeTabIds.add(t.id) }
        cancelAddressAutocomplete()
        _state.update { s ->
          val idx = (s.tabs.indexOfFirst { it.id == s.activeId } + 1).coerceIn(0, s.tabs.size)
          s.copy(
            tabs = s.tabs.toMutableList().also { it.add(idx, t) },
            activeId = t.id,
            rightActive = false,
            addressEditing = false,
            addressTabCompletable = false,
            compactSidebarOpen = false,
            safeFolderUnlockedTabIds =
              synchronized(unlockedSafeTabIds) { unlockedSafeTabIds.toSet() },
            safeFolderLockReasons = s.safeFolderLockReasons - t.id,
          )
        }
        syncUnlockedSafeTabState()
        load(t.id)
        persist()
      } else {
        val targetTabId =
          purpose.tabId?.takeIf { _state.value.tabById(it) != null } ?: _state.value.active.id
        safeFolderReturnPaths.remove(targetTabId)
        synchronized(unlockedSafeTabIds) { unlockedSafeTabIds.add(targetTabId) }
        _state.update { s -> s.copy(safeFolderLockReasons = s.safeFolderLockReasons - targetTabId) }
        navigateUnlockedSafeTab(purpose.targetSafePath, targetTabId)
        syncUnlockedSafeTabState()
      }
    }
    is SafeAuthPurpose.MoveIntoSafeFolder -> {
      executeAuthenticatedMoveToSafeFolder(purpose.sources, purpose.targetSafeDir, purpose.copyOnly)
    }
    is SafeAuthPurpose.ImportIntoSafeFolder -> {
      executeAuthenticatedImportToSafeFolder(
        items = purpose.items,
        targetSafeDir = purpose.targetSafeDir,
        copyOnly = purpose.copyOnly,
        onDone = importOnDone ?: {},
      )
    }
    SafeAuthPurpose.ExportSafeFolderBackup -> {
      if (isSafeFolderUnlocked()) {
        recordSafeFolderUserActivity()
        showSafeFolderDialog(SafeFolderDialog.ExportBackup())
      }
    }
  }
}

internal fun BrowserViewModel.navigateUnlockedSafeTab(targetSafePath: String, tabId: Long) {
  val norm =
    FsPath.normalize(targetSafePath).let { if (FsPath.isSafe(it)) it else FsPath.SAFE_ROOT }
  updateTab(tabId) { it.navigatedTo(norm) }
  load(tabId, recordRecent = false)
  persist()
  cancelAddressAutocomplete()
  _state.update {
    it.copy(
      addressEditing = false,
      addressTabCompletable = false,
      compactSidebarOpen = false,
    )
  }
}

fun BrowserViewModel.requestMoveSelectionToSafeFolder() {
  val s = _state.value
  if (s.picker != null) return
  val activeTab = s.active
  val sources =
    activeTab
      .selectedEntries(s.showHidden)
      .filter { !it.isServer && !it.isShare && FsPath.isLocalFile(it.path) && !isInTrash(it.path) }
      .map { it.path }
  if (sources.isEmpty()) return
  requestMovePathsToSafeFolder(sources, FsPath.SAFE_ROOT, copyOnly = false)
}

fun BrowserViewModel.requestMovePathsToSafeFolder(
  sources: List<String>,
  targetSafeDir: String = FsPath.SAFE_ROOT,
  copyOnly: Boolean = false,
  skipStandardFolderConfirm: Boolean = false,
) {
  if (_state.value.picker != null) return
  val eligible =
    sources
      .map { FsPath.normalize(it) }
      .filter { src ->
        !FsPath.isVirtual(src) &&
          !FsPath.isSafe(src) &&
          !FsPath.isZip(src) &&
          !FsPath.isReadOnly(src) &&
          !isInTrash(src)
      }
      .distinct()
  if (eligible.isEmpty()) return
  val destSafe =
    FsPath.normalize(targetSafeDir).let { if (FsPath.isSafe(it)) it else FsPath.SAFE_ROOT }
  val validRoots = validLocalStorageRootsForSafeFolder()
  if (!copyOnly && !skipStandardFolderConfirm) {
    val standardFolders = eligible.filter {
      SafeFolderManager.isStandardTopLevelFolder(it, validRoots)
    }
    if (standardFolders.isNotEmpty()) {
      showSafeFolderDialog(
        SafeFolderDialog.ConfirmDangerousMove(
          sources = eligible,
          targetSafeDir = destSafe,
          copyOnly = false,
          folderNames = standardFolders.map { FsPath.name(it) },
        ),
      )
      return
    }
  }
  val hasRemoteOrCloud = eligible.any { !FsPath.isLocalFile(it) }
  promptSafeFolderAuthOrSetup(
    SafeAuthPurpose.MoveIntoSafeFolder(
      sources = eligible,
      targetSafeDir = destSafe,
      copyOnly = copyOnly,
      hasRemoteOrCloudSources = hasRemoteOrCloud,
    ),
  )
}

fun BrowserViewModel.confirmDangerousMoveToSafeFolder() {
  val d = _state.value.safeFolderDialog as? SafeFolderDialog.ConfirmDangerousMove ?: return
  requestMovePathsToSafeFolder(
    sources = d.sources,
    targetSafeDir = d.targetSafeDir,
    copyOnly = d.copyOnly,
    skipStandardFolderConfirm = true,
  )
}

internal fun BrowserViewModel.requestImportItemsToSafeFolder(
  items: List<InboundContentItem>,
  targetSafeDir: String = FsPath.SAFE_ROOT,
  copyOnly: Boolean = true,
  onDone: () -> Unit = {},
) {
  if (_state.value.picker != null || items.isEmpty()) {
    onDone()
    return
  }
  pendingSafeImportCallback?.invoke()
  pendingSafeImportCallback = onDone
  val destSafe =
    FsPath.normalize(targetSafeDir).let { if (FsPath.isSafe(it)) it else FsPath.SAFE_ROOT }
  promptSafeFolderAuthOrSetup(
    SafeAuthPurpose.ImportIntoSafeFolder(items, destSafe, copyOnly = copyOnly),
  )
}

private fun BrowserViewModel.validLocalStorageRootsForSafeFolder(): List<String> =
  _state.value.roots
    .map { FsPath.normalize(it.path) }
    .filter { FsPath.isLocalFile(it) }
    .ifEmpty { listOf(FsPath.normalize(primaryStorageRoot)) }

private fun BrowserViewModel.executeAuthenticatedMoveToSafeFolder(
  sources: List<String>,
  targetSafeDir: String,
  copyOnly: Boolean,
) {
  val validRoots = validLocalStorageRootsForSafeFolder()
  val title =
    str(if (copyOnly) R.string.op_copying_to_safe_folder else R.string.op_moving_to_safe_folder)
  runSafeFolderTransferOp(
    title = title,
    trackForSafeLock = false,
    work = { report ->
      safeFolderManager.moveIntoSafeFolder(
        sources = sources,
        validLocalOriginRoots = validRoots,
        repo = fileRepo,
        targetSafeDir = targetSafeDir,
        copyOnly = copyOnly,
        onProgress = { done, total, current ->
          report(Progress(title, doneItems = done, totalItems = total, current = current))
        },
      )
    },
    onPartialError = { err ->
      if (err is SafeFolderPartialMoveException) {
        if (!copyOnly && err.moved.isNotEmpty()) {
          val leftoverSet = err.leftoverOriginals.map { FsPath.normalize(it) }.toSet()
          val cleanedOriginals =
            err.moved
              .map { it.originalPath }
              .filter { orig ->
                val normOrig = FsPath.normalize(orig)
                leftoverSet.none { it == normOrig || FsPath.isWithin(normOrig, it) }
              }
          if (cleanedOriginals.isNotEmpty()) {
            val cleanedDescendants =
              err.moved
                .flatMap { it.movedLocalDescendantPaths }
                .filter { desc ->
                  val normDesc = FsPath.normalize(desc)
                  leftoverSet.none { it == normDesc || FsPath.isWithin(normDesc, it) }
                }
            onPathsMovedToSafeFolder(cleanedOriginals, cleanedDescendants)
          }
        }
        when {
          err.leftoverOriginals.isNotEmpty() && err.failures.isEmpty() ->
            toast(
              icuStr(R.string.toast_moved_leftover_originals_plural, err.leftoverOriginals.size),
            )
          err.moved.isNotEmpty() && err.failures.isNotEmpty() ->
            toast(str(R.string.toast_moved_partial_failure, err.moved.size, err.failures.size))
          else -> toast(err.message ?: str(R.string.toast_op_failed, title))
        }
        true
      } else {
        false
      }
    },
    after = { moved: List<SafeFolderMovedIn> ->
      if (moved.isNotEmpty()) {
        if (copyOnly) {
          toast(icuStr(R.string.toast_copied_to_safe_folder_plural, moved.size))
        } else {
          val originals = moved.map { it.originalPath }
          val descendants = moved.flatMap { it.movedLocalDescendantPaths }
          onPathsMovedToSafeFolder(originals, descendants)
          if (moved.any { it.hasSkippedNewOrModifiedFiles }) {
            toast(str(R.string.toast_moved_skipped_new_files))
          } else {
            toast(icuStr(R.string.toast_moved_to_safe_folder_plural, moved.size))
          }
        }
      }
    },
  )
}

private data class SafeImportOutcome(
  val movedOriginals: List<String>,
  val movedLocalDescendants: List<String> = emptyList(),
  val copiedCount: Int,
  val leftoverOriginals: List<String>,
  val failureCount: Int,
)

private fun BrowserViewModel.executeAuthenticatedImportToSafeFolder(
  items: List<InboundContentItem>,
  targetSafeDir: String,
  copyOnly: Boolean,
  onDone: () -> Unit,
) {
  val validRoots = validLocalStorageRootsForSafeFolder()
  val hasLocalMoves = !copyOnly && items.any { it.localPath != null }
  val title =
    str(
      if (hasLocalMoves) R.string.op_moving_to_safe_folder else R.string.op_copying_to_safe_folder,
    )
  runSafeFolderTransferOp(
    title = title,
    trackForSafeLock = false,
    work = { report ->
      try {
        val movedOriginals = ArrayList<String>()
        val movedLocalDescendants = ArrayList<String>()
        val leftoverOriginals = ArrayList<String>()
        var copiedCount = 0
        var failureCount = 0

        val localItems = items.mapNotNull { it.localPath }
        val uriOnlyItems = items.filter { it.localPath == null }

        if (localItems.isNotEmpty()) {
          try {
            val res =
              safeFolderManager.moveIntoSafeFolder(
                sources = localItems,
                validLocalOriginRoots = validRoots,
                repo = fileRepo,
                targetSafeDir = targetSafeDir,
                copyOnly = copyOnly,
                onProgress = { done, total, current ->
                  report(Progress(title, doneItems = done, totalItems = total, current = current))
                },
              )
            if (copyOnly) {
              copiedCount += res.size
            } else {
              movedOriginals += res.map { it.originalPath }
              movedLocalDescendants += res.flatMap { it.movedLocalDescendantPaths }
            }
          } catch (partial: SafeFolderPartialMoveException) {
            if (copyOnly) {
              copiedCount += partial.moved.size
            } else {
              val leftoverSet = partial.leftoverOriginals.map { FsPath.normalize(it) }.toSet()
              movedOriginals +=
                partial.moved
                  .map { it.originalPath }
                  .filter { orig ->
                    val normOrig = FsPath.normalize(orig)
                    leftoverSet.none { it == normOrig || FsPath.isWithin(normOrig, it) }
                  }
              movedLocalDescendants +=
                partial.moved
                  .flatMap { it.movedLocalDescendantPaths }
                  .filter { desc ->
                    val normDesc = FsPath.normalize(desc)
                    leftoverSet.none { it == normDesc || FsPath.isWithin(normDesc, it) }
                  }
            }
            leftoverOriginals += partial.leftoverOriginals
            failureCount += partial.failures.size
          }
        }

        if (uriOnlyItems.isNotEmpty()) {
          // Uses a job-scoped authorized SafeFileSystem without unlocking the window's
          // FileRepository (H1, N9).
          val imported = executeContentImportForSafeFolder(uriOnlyItems, targetSafeDir, report)
          // External content:// URIs are owned by the source app and always copied, never moved.
          copiedCount += imported.size
        }

        SafeImportOutcome(
          movedOriginals = movedOriginals,
          movedLocalDescendants = movedLocalDescendants,
          copiedCount = copiedCount,
          leftoverOriginals = leftoverOriginals,
          failureCount = failureCount,
        )
      } finally {
        onDone()
      }
    },
    after = { outcome ->
      if (outcome.movedOriginals.isNotEmpty()) {
        onPathsMovedToSafeFolder(outcome.movedOriginals, outcome.movedLocalDescendants)
      }
      val totalSucceeded = outcome.movedOriginals.size + outcome.copiedCount
      when {
        outcome.leftoverOriginals.isNotEmpty() ->
          toast(
            icuStr(R.string.toast_moved_leftover_originals_plural, outcome.leftoverOriginals.size),
          )
        outcome.failureCount > 0 && totalSucceeded > 0 ->
          toast(str(R.string.toast_moved_partial_failure, totalSucceeded, outcome.failureCount))
        outcome.copiedCount > 0 ->
          toast(icuStr(R.string.toast_copied_to_safe_folder_plural, totalSucceeded))
        outcome.movedOriginals.isNotEmpty() ->
          toast(icuStr(R.string.toast_moved_to_safe_folder_plural, outcome.movedOriginals.size))
      }
    },
  )
}

fun BrowserViewModel.requestMoveOutOfSafeFolder(
  explicitSafePaths: List<String>? = null,
  explicitDestDir: File? = null,
  copyOnly: Boolean = false,
) {
  if (!isSafeFolderUnlocked()) return
  recordSafeFolderUserActivity()
  val s = _state.value
  val safePaths =
    (explicitSafePaths ?: s.active.selectedEntries(s.showHidden).map { it.path })
      .map { FsPath.normalize(it) }
      .filter { FsPath.isSafe(it) && it != FsPath.SAFE_ROOT }
      .distinct()
  if (safePaths.isEmpty()) return
  executeSafeMoveOutInternal(
    safePaths = safePaths,
    explicitDestDir = explicitDestDir,
    copyOnly = copyOnly,
    trackForSafeLock = true,
  )
}

/**
 * Handles a cross-window drag out of another Wayfinder window's unlocked Safe Folder pane,
 * authorized via [WayfinderFileDragRegistry]'s ephemeral in-process session token.
 */
internal fun BrowserViewModel.handleCrossWindowSafeDragOut(
  safePaths: List<String>,
  targetDest: String,
  copy: Boolean,
) {
  val validPaths =
    safePaths
      .map { FsPath.normalize(it) }
      .filter { FsPath.isSafe(it) && it != FsPath.SAFE_ROOT }
      .distinct()
  if (validPaths.isEmpty()) return
  if (FsPath.isSafe(targetDest)) return
  val dest = if (targetDest == FsPath.PHONE_ROOT) quickShareDir().absolutePath else targetDest
  if (!FsPath.isLocalFile(dest) || isInTrash(dest)) {
    toast(str(R.string.toast_cannot_copy_here))
    return
  }
  executeSafeMoveOutInternal(
    safePaths = validPaths,
    explicitDestDir = File(dest),
    copyOnly = copy,
    trackForSafeLock = true,
  )
}

private fun BrowserViewModel.executeSafeMoveOutInternal(
  safePaths: List<String>,
  explicitDestDir: File?,
  copyOnly: Boolean,
  trackForSafeLock: Boolean,
) {
  val validRoots = validLocalStorageRootsForSafeFolder()
  val fallbackDir = File(primaryStorageRoot, Environment.DIRECTORY_DOWNLOADS)
  val title = str(if (copyOnly) R.string.op_copying else R.string.op_moving_out_of_safe_folder)
  val doneToastRes =
    if (copyOnly) R.string.toast_copied_out_of_safe_folder_plural
    else R.string.toast_moved_out_of_safe_folder_plural
  runSafeFolderTransferOp(
    title = title,
    trackForSafeLock = trackForSafeLock,
    work = { report ->
      safeFolderManager.moveOutOfSafeFolder(
        safePaths = safePaths,
        fallbackDir = fallbackDir,
        validRestoreRoots = validRoots,
        explicitDestDir = explicitDestDir,
        copyOnly = copyOnly,
        onProgress = { done, total, current ->
          report(Progress(title, doneItems = done, totalItems = total, current = current))
        },
      )
    },
    onPartialError = { err ->
      if (err is SafeFolderPartialMoveOutException) {
        if (err.restored.isNotEmpty()) {
          onPathsMovedOutOfSafeFolder(err.restored.map { it.restoredPath })
          if (err.wasCancelled && err.failures.isEmpty()) {
            toast(icuStr(doneToastRes, err.restored.size))
          } else {
            toast(
              str(R.string.toast_restored_partial_failure, err.restored.size, err.failures.size),
            )
          }
        } else if (err.wasCancelled) {
          toast(str(R.string.toast_cancelled))
        } else {
          toast(err.message ?: str(R.string.toast_op_failed, title))
        }
        true
      } else {
        false
      }
    },
    after = { restored ->
      if (restored.isNotEmpty()) {
        val restoredPaths = restored.map { it.restoredPath }
        onPathsMovedOutOfSafeFolder(restoredPaths)
        if (explicitDestDir != null) {
          val destNorm = FsPath.normalize(explicitDestDir.path)
          listOfNotNull(_state.value.active, _state.value.otherPane)
            .firstOrNull { FsPath.normalize(it.path) == destNorm }
            ?.let { pane -> updateTab(pane.id) { it.copy(selection = restoredPaths.toSet()) } }
        }
        toast(icuStr(doneToastRes, restored.size))
      }
    },
  )
}

private fun <T> BrowserViewModel.runSafeFolderTransferOp(
  title: String,
  trackForSafeLock: Boolean = false,
  work: suspend (report: (Progress) -> Unit) -> T,
  onPartialError: (Throwable) -> Boolean = { false },
  after: (T) -> Unit,
) {
  launchSafeOp(
    title = title,
    trackForSafeLock = trackForSafeLock,
    work = work,
    onError = { err ->
      if (onPartialError(err)) return@launchSafeOp
      when (err) {
        is SafeFolderInsufficientSpaceException ->
          toast(str(R.string.safe_folder_err_not_enough_space))
        is CancellationException -> toast(str(R.string.toast_cancelled))
        else -> toast(err.message ?: str(R.string.toast_op_failed, title))
      }
    },
    after = after,
  )
}

/**
 * Purges every app and system index (`MediaStore`, `DirectoryIndex`, `RecentFiles`, `Marks` stars &
 * color tags, sidebar `pins`, `recentFolders`, `AppShortcutSync` pinned shortcuts,
 * `CollectionWidget` & `ShortcutWidget` stores, `clipboard`, `undo`/`redo`, `previewMetaCache`,
 * `cacheDir/thumbs`, and `OutboundDragResolver`) whenever paths move into Safe Folder.
 */
internal fun BrowserViewModel.onPathsMovedToSafeFolder(
  originalPaths: List<String>,
  descendantPaths: List<String> = emptyList(),
) {
  val normalized = originalPaths.map { FsPath.normalize(it) }.filter { it.isNotBlank() }.distinct()
  if (normalized.isEmpty()) return
  val mediaAndThumbPaths =
    (normalized + descendantPaths.map { FsPath.normalize(it) }.filter { it.isNotBlank() })
      .distinct()

  fun isMovedPath(candidate: String): Boolean {
    val normCand = FsPath.normalize(candidate)
    return normalized.any { root -> FsPath.isWithin(root, normCand) }
  }

  invalidateRecentsCache()
  OutboundDragResolver.invalidateCache()
  purgePathsFromUndoAndPreviewCaches(normalized)

  SharedUi.updateMarks { it.removePathsWithin(normalized) }
  SharedUi.notifyRecentFolderRootsPruned(normalized)
  pruneDeletedPins(normalized)

  _state.update { s ->
    val nextClip =
      s.clipboard?.let { clip ->
        val kept = clip.paths.filterNot(::isMovedPath)
        if (kept.isEmpty()) null else clip.copy(paths = kept)
      }
    val nextRecentFolders = s.recentFolders.filterNot(::isMovedPath)
    val nextDirIndex = normalized.fold(s.directoryIndex) { idx, p -> idx.removedWithin(p) }
    val nextTree =
      s.tree.copy(
        expanded = s.tree.expanded.filterNotTo(HashSet()) { isMovedPath(it) },
        children =
          s.tree.children
            .filterKeys { !isMovedPath(it) }
            .mapValues { (_, kids) -> kids.filterNot { isMovedPath(it.path) } },
        loading = s.tree.loading.filterNotTo(HashSet()) { isMovedPath(it) },
      )
    val nextQuickLook = s.quickLook?.takeUnless(::isMovedPath)
    s.copy(
      clipboard = nextClip,
      recentFolders = nextRecentFolders,
      directoryIndex = nextDirIndex,
      tree = nextTree,
      quickLook = nextQuickLook,
    )
  }

  scanLocalMediaPaths(mediaAndThumbPaths)

  viewModelScope.launch(Dispatchers.IO) {
    val thumbsDir = File(appContext.cacheDir, BrowserViewModel.THUMBS_DIR)
    if (thumbsDir.isDirectory) {
      val aliasPrefixes = mediaAndThumbPaths.map { BrowserViewModel.thumbCacheKey(it) }.toSet()
      thumbsDir.listFiles()?.forEach { f ->
        val base = f.name.substringBefore('.')
        if (base in aliasPrefixes) {
          runCatching { f.delete() }
        }
      }
    }
    runCatching {
      CollectionWidgetStore(appContext).removePathsWithin(normalized)
      ShortcutWidgetStore(appContext).removePathsWithin(normalized)
    }
    shortcutSyncMutex.withLock {
      runCatching { AppShortcutSync.disablePinnedShortcutsForPaths(appContext, normalized) }
    }
    runCatching { CollectionWidgetProvider.refreshAll(appContext) }
    runCatching { ShortcutWidgetProvider.refreshAll(appContext) }
  }
}

/**
 * Re-indexes restored local paths in `MediaStore`, `RecentFiles`, `DirectoryIndex`, and widgets.
 */
internal fun BrowserViewModel.onPathsMovedOutOfSafeFolder(restoredPaths: List<String>) {
  val normalized = restoredPaths.map { FsPath.normalize(it) }.filter { it.isNotBlank() }.distinct()
  if (normalized.isEmpty()) return

  invalidateRecentsCache()
  OutboundDragResolver.invalidateCache()
  scanLocalMediaPaths(normalized)
  refreshDirectoryIndex(force = true)

  viewModelScope.launch(Dispatchers.IO) {
    runCatching { CollectionWidgetProvider.refreshAll(appContext) }
    runCatching { ShortcutWidgetProvider.refreshAll(appContext) }
  }
}

/**
 * Resolves a verified non-symlink regular file inside Safe Folder ONLY while Safe Folder is
 * unlocked in this window. Never copies bytes into `cacheDir`.
 */
internal fun BrowserViewModel.resolveUnlockedSafeRegularFile(entry: FileEntry): File? {
  if (entry.isDir || entry.isLink || !FsPath.isSafe(entry.path)) return null
  if (!isSafeFolderUnlocked()) return null
  return safeFolderManager.resolveRegularFile(entry.path)
}

/** Resolves a verified non-symlink file or directory inside Safe Folder ONLY while unlocked. */
internal fun BrowserViewModel.resolveUnlockedSafePhysicalEntry(entry: FileEntry): File? {
  if (entry.isLink || !FsPath.isSafe(entry.path)) return null
  if (!isSafeFolderUnlocked()) return null
  return safeFolderManager.resolvePhysicalEntry(entry.path)
}
