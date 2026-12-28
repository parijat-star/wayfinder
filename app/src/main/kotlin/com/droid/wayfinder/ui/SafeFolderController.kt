// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.os.Environment
import androidx.lifecycle.viewModelScope
import com.droid.wayfinder.AppShortcutSync
import com.droid.wayfinder.R
import com.droid.wayfinder.data.Conflict
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.InboundContentItem
import com.droid.wayfinder.data.OutboundDragResolver
import com.droid.wayfinder.data.Progress
import com.droid.wayfinder.data.SafeCredentialValidation
import com.droid.wayfinder.data.SafeFolderAuth
import com.droid.wayfinder.data.SafeFolderDragGrantRegistry
import com.droid.wayfinder.data.SafeFolderInsufficientSpaceException
import com.droid.wayfinder.data.SafeFolderMovedIn
import com.droid.wayfinder.data.SafeLockType
import com.droid.wayfinder.data.SafeVerifyResult
import com.droid.wayfinder.widget.CollectionWidgetProvider
import com.droid.wayfinder.widget.CollectionWidgetStore
import com.droid.wayfinder.widget.ShortcutWidgetProvider
import com.droid.wayfinder.widget.ShortcutWidgetStore
import java.io.File
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * True when at least one currently visible pane in this window is actively unlocked for Safe
 * Folder.
 */
internal fun BrowserViewModel.isSafeFolderUnlocked(): Boolean {
  val s = _state.value
  val vis = visibleTabIds(s)
  return synchronized(unlockedSafeTabIds) {
    unlockedSafeTabIds.any { id ->
      id in vis && s.tabById(id)?.let { FsPath.isSafe(it.path) } == true
    }
  }
}

internal fun BrowserViewModel.isTabUnlockedForSafeFolder(tabId: Long): Boolean =
  synchronized(unlockedSafeTabIds) { tabId in unlockedSafeTabIds }

internal fun BrowserViewModel.syncUnlockedSafeTabState() {
  val snapshot = synchronized(unlockedSafeTabIds) { unlockedSafeTabIds.toSet() }
  val configured = safeFolderAuth.isConfigured()
  _state.update { s ->
    if (s.safeFolderUnlockedTabIds == snapshot && s.safeFolderConfigured == configured) {
      s
    } else {
      s.copy(safeFolderUnlockedTabIds = snapshot, safeFolderConfigured = configured)
    }
  }
}

/**
 * Picks the most recent non-`safe://` folder from [t]'s back stack, or primary storage / Recents.
 */
internal fun BrowserViewModel.nonSafeFallbackPath(t: TabState?): String {
  val fromBack = t?.back?.lastOrNull { !FsPath.isSafe(it) }
  if (fromBack != null) return fromBack
  return _state.value.roots.firstOrNull()?.path
    ?: primaryStorageRoot.ifBlank { FsPath.RECENTS_ROOT }
}

/**
 * Called whenever tab [tabId] navigates to [newPath]. If it was unlocked for Safe Folder and
 * [newPath] is outside `safe://`, immediately revokes that tab's unlock grant so returning requires
 * fresh authentication.
 */
internal fun BrowserViewModel.onTabLeavingSafeFolderIfNeeded(tabId: Long, newPath: String) {
  if (FsPath.isSafe(newPath)) return
  val removed = synchronized(unlockedSafeTabIds) { unlockedSafeTabIds.remove(tabId) }
  if (removed) {
    syncUnlockedSafeTabState()
    if (!isSafeFolderUnlocked()) {
      SafeFolderDragGrantRegistry.revokeAll(appContext)
      closeSafeFolderTransientInspections()
    }
  }
}

/**
 * Immediately locks and scrubs any tab that is at `safe://...` when it is no longer among the
 * visible panes (e.g., after switching tabs, opening a new active tab, or closing dual-pane).
 */
internal fun BrowserViewModel.lockNonVisibleSafeTabs() {
  val s = _state.value
  val vis = visibleTabIds(s)
  val toEvict = buildList {
    for (t in s.tabs) {
      if (t.id !in vis && (FsPath.isSafe(t.path) || isTabUnlockedForSafeFolder(t.id))) {
        add(t.id)
      }
    }
    val sec = s.secondary
    if (
      sec != null &&
        (!s.dualPane || sec.id !in vis) &&
        (FsPath.isSafe(sec.path) || isTabUnlockedForSafeFolder(sec.id))
    ) {
      add(sec.id)
    }
  }
  if (toEvict.isEmpty()) return
  synchronized(unlockedSafeTabIds) {
    unlockedSafeTabIds.removeAll(toEvict.toSet())
  }
  evictLockedSafeTabs(toEvict.toSet())
  syncUnlockedSafeTabState()
  if (!isSafeFolderUnlocked()) {
    SafeFolderDragGrantRegistry.revokeAll(appContext)
    closeSafeFolderTransientInspections()
  }
}

private fun BrowserViewModel.closeSafeFolderTransientInspections() {
  _state.update { s ->
    val qlSafe = s.quickLook?.let { FsPath.isSafe(it) } == true
    val propsSafe =
      (s.dialog as? Dialog.Properties)?.entries?.any { FsPath.isSafe(it.path) } == true
    if (!qlSafe && !propsSafe) {
      s
    } else {
      s.copy(
        quickLook = if (qlSafe) null else s.quickLook,
        dialog = if (propsSafe) null else s.dialog,
      )
    }
  }
}

private fun BrowserViewModel.evictLockedSafeTabs(targetIds: Set<Long>? = null) {
  val reloadIds = ArrayList<Long>()
  _state.update { s ->
    fun scrubTab(t: TabState): TabState {
      val shouldScrub = (targetIds == null || t.id in targetIds) && FsPath.isSafe(t.path)
      if (!shouldScrub) return t
      val fallback = nonSafeFallbackPath(t)
      reloadIds += t.id
      return t.copy(
        path = fallback,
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
    )
  }
  if (reloadIds.isNotEmpty()) {
    persist()
    val vis = visibleTabIds(_state.value)
    for (id in reloadIds.distinct()) {
      if (id in vis) {
        load(id)
      } else {
        markTabStale(id)
      }
    }
    revealInTree(_state.value.active.path)
  }
}

/**
 * Requests opening Safe Folder (or a subfolder [targetPath] inside it).
 *
 * Enforces Wayfinder's every-access authentication requirement:
 * - Blocked completely when Wayfinder is acting as an external file/folder picker.
 * - Prompts [SafeFolderDialog.Setup] if Safe Folder has not been configured yet.
 * - Prompts [SafeFolderDialog.Authenticate] every time Safe Folder is entered from outside an
 *   actively unlocked Safe Folder pane, even if the user authenticated earlier in this session.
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
    navigateUnlockedSafeTab(normTarget, tabId)
    return
  }
  val purpose =
    SafeAuthPurpose.OpenSafeFolder(
      targetSafePath = normTarget,
      tabId = tabId,
      inNewTab = inNewTab,
    )
  promptSafeFolderAuthOrSetup(purpose)
}

/**
 * `Ctrl+Shift+L`: locks Safe Folder when currently viewing it unlocked; otherwise prompts to open
 * it.
 */
fun BrowserViewModel.toggleOpenOrLockSafeFolder() {
  val s = _state.value
  if (FsPath.isSafe(s.active.path) && isSafeFolderUnlocked()) {
    lockSafeFolder(showToast = true)
  } else {
    openSafeFolder()
  }
}

/**
 * Locks Safe Folder immediately, scrubbing all `safe://` listings, URI grants, and active panes.
 */
fun BrowserViewModel.lockSafeFolder(showToast: Boolean = false) {
  val hadUnlocked =
    synchronized(unlockedSafeTabIds) {
      val nonEmpty = unlockedSafeTabIds.isNotEmpty()
      unlockedSafeTabIds.clear()
      nonEmpty
    }
  val hadSafeTabs =
    _state.value.tabs.any { FsPath.isSafe(it.path) } ||
      (_state.value.secondary?.let { FsPath.isSafe(it.path) } == true)
  SafeFolderDragGrantRegistry.revokeAll(appContext)
  closeSafeFolderTransientInspections()
  if (hadSafeTabs) {
    evictLockedSafeTabs(targetIds = null)
  }
  syncUnlockedSafeTabState()
  if (showToast && (hadUnlocked || hadSafeTabs)) {
    toast(str(R.string.toast_safe_folder_locked))
  }
}

/**
 * Lifecycle `ON_STOP` hook: locks Safe Folder and dismisses any in-flight Safe Folder auth/setup
 * dialog.
 */
fun BrowserViewModel.onSafeFolderAppStopped() {
  if (_state.value.safeFolderDialog != null) {
    dismissSafeFolderDialog(restoreSettings = false)
  }
  lockSafeFolder(showToast = false)
}

fun BrowserViewModel.requestSetupSafeFolder() {
  if (_state.value.picker != null) return
  rememberSettingsIfOpenForSafeDialog()
  showSafeFolderDialog(SafeFolderDialog.Setup(afterSetup = null))
}

fun BrowserViewModel.requestChangeSafeFolderLock() {
  val lockType = safeFolderAuth.configuredLockType()
  if (lockType == null) {
    requestSetupSafeFolder()
    return
  }
  rememberSettingsIfOpenForSafeDialog()
  showSafeFolderDialog(
    SafeFolderDialog.ChangeLock(
      currentLockType = lockType,
      cooldownRemainingMs = safeFolderAuth.remainingCooldownMs(),
    ),
  )
}

fun BrowserViewModel.requestResetSafeFolder() {
  rememberSettingsIfOpenForSafeDialog()
  showSafeFolderDialog(SafeFolderDialog.ResetConfirm)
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
    showSafeFolderDialog(
      SafeFolderDialog.Authenticate(
        purpose = purpose,
        lockType = SafeLockType.Pin,
        error = str(R.string.safe_folder_err_corrupted),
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
  val validation = SafeFolderAuth.validateNewCredential(type, secret, confirmation)
  val validationErr = formatSafeCredentialValidationError(validation)
  if (validationErr != null) {
    _state.update { s ->
      val cur = s.safeFolderDialog as? SafeFolderDialog.Setup ?: return@update s
      s.copy(safeFolderDialog = cur.copy(error = validationErr))
    }
    return
  }
  viewModelScope.launch {
    val created =
      withContext(Dispatchers.IO) {
        safeFolderAuth.setup(type, secret, confirmation)
      }
    if (!created) {
      _state.update { s ->
        val cur = s.safeFolderDialog as? SafeFolderDialog.Setup ?: return@update s
        s.copy(safeFolderDialog = cur.copy(error = str(R.string.safe_folder_err_corrupted)))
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
    toast(str(R.string.toast_safe_folder_lock_created))
    if (afterPurpose != null) {
      fulfillAuthenticatedSafePurpose(afterPurpose, importDone)
    }
  }
}

fun BrowserViewModel.submitSafeFolderAuth(secret: String) {
  val authDialog = _state.value.safeFolderDialog as? SafeFolderDialog.Authenticate ?: return
  if (secret.isEmpty()) return
  viewModelScope.launch {
    val result = withContext(Dispatchers.IO) { safeFolderAuth.verify(secret) }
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
          s.copy(safeFolderDialog = cur.copy(error = str(R.string.safe_folder_err_corrupted)))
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
  val validation = SafeFolderAuth.validateNewCredential(newType, newSecret, confirmation)
  val validationErr = formatSafeCredentialValidationError(validation)
  if (validationErr != null) {
    _state.update { s ->
      val cur = s.safeFolderDialog as? SafeFolderDialog.ChangeLock ?: return@update s
      s.copy(safeFolderDialog = cur.copy(error = validationErr))
    }
    return
  }
  viewModelScope.launch {
    val result =
      withContext(Dispatchers.IO) {
        safeFolderAuth.changeLock(currentSecret, newType, newSecret, confirmation)
      }
    when (result) {
      SafeVerifyResult.Verified -> {
        val backSection = returnToSettingsAfterSafeDialog
        returnToSettingsAfterSafeDialog = null
        lockSafeFolder(showToast = false)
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
              ),
          )
        }
      }
      SafeVerifyResult.NotConfigured,
      SafeVerifyResult.StorageCorrupted -> {
        _state.update { s ->
          val cur = s.safeFolderDialog as? SafeFolderDialog.ChangeLock ?: return@update s
          s.copy(safeFolderDialog = cur.copy(error = str(R.string.safe_folder_err_corrupted)))
        }
      }
    }
  }
}

fun BrowserViewModel.confirmResetSafeFolder() {
  val backSection = returnToSettingsAfterSafeDialog
  returnToSettingsAfterSafeDialog = null
  lockSafeFolder(showToast = false)
  viewModelScope.launch {
    withContext(Dispatchers.IO) {
      safeFolderManager.resetAll(appContext)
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
          )
        }
        lockNonVisibleSafeTabs()
        load(t.id)
        persist()
      } else {
        val targetTabId =
          purpose.tabId?.takeIf { _state.value.tabById(it) != null } ?: _state.value.active.id
        synchronized(unlockedSafeTabIds) { unlockedSafeTabIds.add(targetTabId) }
        syncUnlockedSafeTabState()
        navigateUnlockedSafeTab(purpose.targetSafePath, targetTabId)
      }
    }
    is SafeAuthPurpose.MoveIntoSafeFolder -> {
      executeAuthenticatedMoveToSafeFolder(purpose.sources, purpose.targetSafeDir)
    }
    is SafeAuthPurpose.ImportIntoSafeFolder -> {
      executeAuthenticatedImportToSafeFolder(
        purpose.items,
        purpose.targetSafeDir,
        importOnDone ?: {},
      )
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
  requestMovePathsToSafeFolder(sources, FsPath.SAFE_ROOT)
}

fun BrowserViewModel.requestMovePathsToSafeFolder(
  sources: List<String>,
  targetSafeDir: String = FsPath.SAFE_ROOT,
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
  promptSafeFolderAuthOrSetup(SafeAuthPurpose.MoveIntoSafeFolder(eligible, destSafe))
}

internal fun BrowserViewModel.requestImportItemsToSafeFolder(
  items: List<InboundContentItem>,
  targetSafeDir: String = FsPath.SAFE_ROOT,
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
  promptSafeFolderAuthOrSetup(SafeAuthPurpose.ImportIntoSafeFolder(items, destSafe))
}

private fun BrowserViewModel.validLocalStorageRootsForSafeFolder(): List<String> =
  _state.value.roots
    .map { FsPath.normalize(it.path) }
    .filter { FsPath.isLocalFile(it) }
    .ifEmpty { listOf(FsPath.normalize(primaryStorageRoot)) }

private fun BrowserViewModel.executeAuthenticatedMoveToSafeFolder(
  sources: List<String>,
  targetSafeDir: String,
) {
  val validRoots = validLocalStorageRootsForSafeFolder()
  val title = str(R.string.op_moving_to_safe_folder)
  runSafeFolderTransferOp(
    title = title,
    work = { report ->
      if (targetSafeDir == FsPath.SAFE_ROOT) {
        safeFolderManager.moveIntoSafeFolder(
          sources = sources,
          validLocalOriginRoots = validRoots,
          repo = fileRepo,
          onProgress = { done, total, current ->
            report(Progress(title, doneItems = done, totalItems = total, current = current))
          },
        )
      } else {
        val movedTop =
          safeFolderManager.moveIntoSafeFolder(
            sources = sources,
            validLocalOriginRoots = validRoots,
            repo = fileRepo,
            onProgress = { done, total, current ->
              report(Progress(title, doneItems = done, totalItems = total, current = current))
            },
          )
        if (isSafeFolderUnlocked()) {
          fileOps.transfer(
            sources = movedTop.map { it.safePath },
            destDir = targetSafeDir,
            move = true,
            conflict = Conflict.KeepBoth,
            onProgress = report,
          )
        }
        movedTop
      }
    },
    after = { moved: List<SafeFolderMovedIn> ->
      if (moved.isNotEmpty()) {
        val originals = moved.map { it.originalPath }
        onPathsMovedToSafeFolder(originals)
        toast(icuStr(R.string.toast_moved_to_safe_folder_plural, moved.size))
      }
    },
  )
}

private fun BrowserViewModel.executeAuthenticatedImportToSafeFolder(
  items: List<InboundContentItem>,
  targetSafeDir: String,
  onDone: () -> Unit,
) {
  val title = str(R.string.op_moving_to_safe_folder)
  val tempToken = -999_999L
  runSafeFolderTransferOp(
    title = title,
    work = { report ->
      synchronized(unlockedSafeTabIds) { unlockedSafeTabIds.add(tempToken) }
      try {
        executeContentImportForSafeFolder(items, targetSafeDir, report)
      } finally {
        synchronized(unlockedSafeTabIds) { unlockedSafeTabIds.remove(tempToken) }
        onDone()
      }
    },
    after = { imported: List<String> ->
      val movedLocals = items.mapNotNull { it.localPath }.filter { !File(it).exists() }
      if (movedLocals.isNotEmpty()) {
        onPathsMovedToSafeFolder(movedLocals)
      }
      if (imported.isNotEmpty()) {
        toast(icuStr(R.string.toast_moved_to_safe_folder_plural, imported.size))
      }
    },
  )
}

fun BrowserViewModel.requestMoveOutOfSafeFolder(
  explicitSafePaths: List<String>? = null,
  explicitDestDir: File? = null,
) {
  if (!isSafeFolderUnlocked()) return
  val s = _state.value
  val safePaths =
    (explicitSafePaths ?: s.active.selectedEntries(s.showHidden).map { it.path })
      .map { FsPath.normalize(it) }
      .filter { FsPath.isSafe(it) && it != FsPath.SAFE_ROOT }
      .distinct()
  if (safePaths.isEmpty()) return

  val validRoots = validLocalStorageRootsForSafeFolder()
  val fallbackDir = File(primaryStorageRoot, Environment.DIRECTORY_DOWNLOADS)
  val title = str(R.string.op_moving_out_of_safe_folder)
  runSafeFolderTransferOp(
    title = title,
    work = { report ->
      safeFolderManager.moveOutOfSafeFolder(
        safePaths = safePaths,
        fallbackDir = fallbackDir,
        validRestoreRoots = validRoots,
        explicitDestDir = explicitDestDir,
        onProgress = { done, total, current ->
          report(Progress(title, doneItems = done, totalItems = total, current = current))
        },
      )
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
        toast(icuStr(R.string.toast_moved_out_of_safe_folder_plural, restored.size))
      }
    },
  )
}

private fun <T> BrowserViewModel.runSafeFolderTransferOp(
  title: String,
  work: suspend (report: (Progress) -> Unit) -> T,
  after: (T) -> Unit,
) {
  launchSafeOp(
    title = title,
    work = work,
    onError = { err ->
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
internal fun BrowserViewModel.onPathsMovedToSafeFolder(originalPaths: List<String>) {
  val normalized = originalPaths.map { FsPath.normalize(it) }.filter { it.isNotBlank() }.distinct()
  if (normalized.isEmpty()) return

  fun isMovedPath(candidate: String): Boolean {
    val normCand = FsPath.normalize(candidate)
    return normalized.any { root -> FsPath.isWithin(root, normCand) }
  }

  invalidateRecentsCache()
  OutboundDragResolver.invalidateCache()
  purgePathsFromUndoAndPreviewCaches(normalized)

  SharedUi.updateMarks { it.removePathsWithin(normalized) }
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

  scanLocalMediaPaths(normalized)

  viewModelScope.launch(Dispatchers.IO) {
    val thumbsDir = File(appContext.cacheDir, BrowserViewModel.THUMBS_DIR)
    if (thumbsDir.isDirectory) {
      val aliasPrefixes = normalized.map { BrowserViewModel.thumbCacheKey(it) }.toSet()
      thumbsDir.listFiles()?.forEach { f ->
        val base = f.name.substringBefore('.')
        if (base in aliasPrefixes) {
          runCatching { f.delete() }
        }
      }
    }
    runCatching {
      val zeroPairs = normalized.map { it to "" }
      CollectionWidgetStore(appContext).remapEntryIsDirHints(zeroPairs)
      ShortcutWidgetStore(appContext).remapPaths(zeroPairs)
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
