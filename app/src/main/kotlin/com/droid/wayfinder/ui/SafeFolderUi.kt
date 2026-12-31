// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.content.Context
import android.text.InputType
import android.view.View
import android.view.autofill.AutofillManager
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.CopyAll
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VerticalSplit
import androidx.compose.material.icons.outlined.ViewColumn
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDataType
import androidx.compose.ui.semantics.isSensitiveData
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import com.droid.wayfinder.R
import com.droid.wayfinder.data.FileEntry
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.SafeCredentialValidation
import com.droid.wayfinder.data.SafeFolderAuth
import com.droid.wayfinder.data.SafeLockType
import com.droid.wayfinder.data.Settings
import com.droid.wayfinder.data.SettingsSection
import com.droid.wayfinder.data.ViewMode
import kotlin.math.ceil
import kotlinx.coroutines.delay

private fun cancelPlatformAutofill(context: Context) {
  runCatching {
    context.getSystemService(AutofillManager::class.java)?.cancel()
  }
}

private fun applyNoAutofillOnDialogTree(view: View) {
  view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
  view.rootView?.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
  val dialogDecor = (view.parent as? DialogWindowProvider)?.window?.decorView
  dialogDecor?.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
}

/**
 * Completely opts this Safe Folder dialog window out of Android Autofill and Compose's semantic
 * autofill manager so password managers and Gboard inline autofill popups never appear and never
 * offer to save the user's Safe Folder PIN or password.
 */
@Composable
private fun SuppressSafeDialogAutofill(content: @Composable () -> Unit) {
  val view = LocalView.current
  val context = LocalContext.current
  val composeAutofill = LocalAutofillManager.current
  SideEffect {
    applyNoAutofillOnDialogTree(view)
  }
  DisposableEffect(view, context, composeAutofill) {
    applyNoAutofillOnDialogTree(view)
    runCatching { composeAutofill?.cancel() }
    cancelPlatformAutofill(context)
    onDispose {
      runCatching { composeAutofill?.cancel() }
      cancelPlatformAutofill(context)
    }
  }
  CompositionLocalProvider(LocalAutofillManager provides null) {
    content()
  }
}

@Composable
fun SafeFolderDialogs(vm: BrowserViewModel, s: AppState) {
  when (val d = s.safeFolderDialog) {
    null -> {}
    is SafeFolderDialog.Setup -> SafeFolderSetupDialog(vm, d)
    is SafeFolderDialog.Authenticate -> SafeFolderAuthDialog(vm, d)
    is SafeFolderDialog.ChangeLock -> SafeFolderChangeLockDialog(vm, d)
    is SafeFolderDialog.ResetConfirm -> SafeFolderResetDialog(vm, d)
    is SafeFolderDialog.ConfirmDangerousMove -> SafeFolderConfirmStandardMoveDialog(vm, d)
    is SafeFolderDialog.ExportBackup -> SafeFolderExportBackupDialog(vm, d)
    SafeFolderDialog.Info -> SafeFolderInfoDialog(vm)
  }
}

@Composable
internal fun SafeFolderDisclaimersCard(modifier: Modifier = Modifier) {
  val cs = MaterialTheme.colorScheme
  Surface(
    modifier = modifier.fillMaxWidth(),
    shape = RoundedCornerShape(12.dp),
    color = cs.surfaceContainerHigh,
    border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.6f)),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(Icons.Outlined.WarningAmber, null, Modifier.size(18.dp), tint = cs.primary)
        Text(
          stringResource(R.string.safe_folder_disclaimers_heading),
          style = MaterialTheme.typography.titleSmall,
          color = cs.onSurface,
        )
      }
      Text(
        "• " + stringResource(R.string.safe_folder_disclaimer_no_recovery),
        style = MaterialTheme.typography.bodySmall,
        color = cs.onSurfaceVariant,
      )
      Text(
        "• " + stringResource(R.string.safe_folder_disclaimer_uninstall),
        style = MaterialTheme.typography.bodySmall,
        color = cs.onSurfaceVariant,
      )
      Text(
        "• " + stringResource(R.string.safe_folder_disclaimer_unencrypted_sandbox),
        style = MaterialTheme.typography.bodySmall,
        color = cs.onSurfaceVariant,
      )
      Text(
        "• " + stringResource(R.string.safe_folder_disclaimer_no_backup_transfer),
        style = MaterialTheme.typography.bodySmall,
        color = cs.onSurfaceVariant,
      )
      Text(
        "• " + stringResource(R.string.safe_folder_disclaimer_cloud_copies),
        style = MaterialTheme.typography.bodySmall,
        color = cs.onSurfaceVariant,
      )
    }
  }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun SafeCredentialField(
  value: String,
  onValueChange: (String) -> Unit,
  label: String,
  lockType: SafeLockType,
  showSecret: Boolean,
  onToggleShowSecret: () -> Unit,
  imeAction: ImeAction,
  onDone: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  isError: Boolean = false,
  supportingText: String? = null,
) {
  val toggleLabel =
    stringResource(if (showSecret) R.string.action_hide_password else R.string.action_show_password)
  // Intercept the platform EditorInfo so keyboards (e.g. Gboard) receive
  // IME_FLAG_NO_PERSONALIZED_LEARNING
  // + TYPE_TEXT_FLAG_NO_SUGGESTIONS without TYPE_TEXT_VARIATION_PASSWORD /
  // TYPE_NUMBER_VARIATION_PASSWORD
  // heuristics that trigger system autofill strips and "Save password?" prompts on Android 14-16.
  // On-screen masking is still enforced via PasswordVisualTransformation(), and accessibility
  // sensitivity
  // is preserved via isSensitiveData = true.
  InterceptPlatformTextInput(
    interceptor = { request, nextHandler ->
      val hardenedRequest = PlatformTextInputMethodRequest { outAttributes ->
        request.createInputConnection(outAttributes).also {
          outAttributes.imeOptions =
            outAttributes.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
          val typeClass = outAttributes.inputType and InputType.TYPE_MASK_CLASS
          when (typeClass) {
            InputType.TYPE_CLASS_TEXT -> {
              outAttributes.inputType =
                (outAttributes.inputType and InputType.TYPE_MASK_VARIATION.inv()) or
                  InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            InputType.TYPE_CLASS_NUMBER -> {
              outAttributes.inputType =
                outAttributes.inputType and InputType.TYPE_MASK_VARIATION.inv()
            }
          }
        }
      }
      nextHandler.startInputMethod(hardenedRequest)
    },
  ) {
    OutlinedTextField(
      value = value,
      onValueChange = { next ->
        if (lockType == SafeLockType.Pin) {
          onValueChange(next.filter { it in '0'..'9' }.take(SafeFolderAuth.MAX_PIN_LENGTH))
        } else {
          onValueChange(next.take(SafeFolderAuth.MAX_PASSWORD_LENGTH))
        }
      },
      modifier =
        modifier.fillMaxWidth().semantics {
          contentDataType = ContentDataType.None
          isSensitiveData = true
        },
      enabled = enabled,
      singleLine = true,
      isError = isError,
      label = { Text(label) },
      visualTransformation =
        if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
      trailingIcon = {
        ActionTooltip(toggleLabel) {
          IconButton(
            onClick = onToggleShowSecret,
            modifier = Modifier.size(48.dp).focusRing(CircleShape),
          ) {
            Icon(
              if (showSecret) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
              contentDescription = toggleLabel,
              modifier = Modifier.size(20.dp),
            )
          }
        }
      },
      supportingText = supportingText?.let { msg -> { Text(msg) } },
      keyboardOptions =
        KeyboardOptions(
          autoCorrectEnabled = false,
          keyboardType =
            if (lockType == SafeLockType.Pin) KeyboardType.Number else KeyboardType.Text,
          imeAction = imeAction,
        ),
      keyboardActions = KeyboardActions(onDone = { onDone() }),
    )
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SafeFolderSetupDialog(vm: BrowserViewModel, d: SafeFolderDialog.Setup) {
  val cs = MaterialTheme.colorScheme
  val fr = remember { FocusRequester() }
  var lockType by remember { mutableStateOf(SafeLockType.Pin) }
  var secret by remember { mutableStateOf("") }
  var confirm by remember { mutableStateOf("") }
  var showSecret by remember { mutableStateOf(false) }
  var acknowledged by
    remember(d.recreateAfterCorruption) { mutableStateOf(d.recreateAfterCorruption) }

  val liveValidation =
    remember(lockType, secret, confirm) {
      SafeFolderAuth.validateNewCredential(lockType, secret, confirm)
    }
  val weakPin = remember(lockType, secret) { SafeFolderAuth.isWeakPin(lockType, secret) }
  val inlineHint =
    when {
      d.error != null -> d.error
      secret.isEmpty() -> null
      liveValidation == SafeCredentialValidation.ConfirmationMismatch && confirm.isEmpty() -> null
      liveValidation != SafeCredentialValidation.Valid ->
        vm.formatSafeCredentialValidationError(liveValidation)
      else -> null
    }
  val canSubmit = acknowledged && !d.verifying && liveValidation == SafeCredentialValidation.Valid
  val ctx = LocalContext.current
  val submit = {
    if (canSubmit) {
      cancelPlatformAutofill(ctx)
      vm.submitSafeFolderSetup(lockType, secret, confirm)
    }
  }

  AlertDialog(
    onDismissRequest = { if (!d.verifying) vm.dismissSafeFolderDialog() },
    properties =
      DialogProperties(
        securePolicy = SecureFlagPolicy.SecureOn,
        usePlatformDefaultWidth = false,
      ),
    modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 520.dp).fillMaxWidth(),
    icon = { Icon(Icons.Outlined.Lock, null, Modifier.size(28.dp), tint = cs.primary) },
    title = {
      Text(
        stringResource(
          if (d.recreateAfterCorruption) R.string.safe_folder_recreate_lock_title
          else R.string.safe_folder_setup_title,
        ),
      )
    },
    text = {
      SuppressSafeDialogAutofill {
        LaunchedEffect(lockType) { runCatching { fr.requestFocus() } }
        val scroll = rememberScrollState()
        Box(Modifier.fillMaxWidth().heightIn(max = 540.dp)) {
          Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(scroll).padding(end = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            Text(
              stringResource(
                if (d.recreateAfterCorruption) R.string.safe_folder_recreate_lock_intro
                else R.string.safe_folder_setup_intro,
              ),
              style = MaterialTheme.typography.bodyMedium,
              color = cs.onSurfaceVariant,
            )
            FlowRow(
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              FilterChip(
                selected = lockType == SafeLockType.Pin,
                enabled = !d.verifying,
                onClick = {
                  if (lockType != SafeLockType.Pin) {
                    lockType = SafeLockType.Pin
                    secret = ""
                    confirm = ""
                  }
                },
                elevation = null,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                label = { Text(stringResource(R.string.safe_folder_lock_type_pin)) },
              )
              FilterChip(
                selected = lockType == SafeLockType.Password,
                enabled = !d.verifying,
                onClick = {
                  if (lockType != SafeLockType.Password) {
                    lockType = SafeLockType.Password
                    secret = ""
                    confirm = ""
                  }
                },
                elevation = null,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                label = { Text(stringResource(R.string.safe_folder_lock_type_password)) },
              )
            }
            SafeCredentialField(
              value = secret,
              onValueChange = { secret = it },
              label =
                stringResource(
                  if (lockType == SafeLockType.Pin) R.string.safe_folder_pin_label
                  else R.string.safe_folder_password_label,
                ),
              lockType = lockType,
              showSecret = showSecret,
              onToggleShowSecret = { showSecret = !showSecret },
              imeAction = ImeAction.Next,
              onDone = submit,
              enabled = !d.verifying,
              supportingText =
                if (weakPin) stringResource(R.string.safe_folder_pin_weak_hint) else null,
              modifier = Modifier.focusRequester(fr).testTag("safe_setup_secret"),
            )
            SafeCredentialField(
              value = confirm,
              onValueChange = { confirm = it },
              label =
                stringResource(
                  if (lockType == SafeLockType.Pin) R.string.safe_folder_confirm_pin_label
                  else R.string.safe_folder_confirm_password_label,
                ),
              lockType = lockType,
              showSecret = showSecret,
              onToggleShowSecret = { showSecret = !showSecret },
              imeAction = ImeAction.Done,
              onDone = submit,
              enabled = !d.verifying,
              isError = inlineHint != null,
              supportingText = inlineHint,
              modifier = Modifier.testTag("safe_setup_confirm"),
            )
            SafeFolderDisclaimersCard()
            if (!d.recreateAfterCorruption) {
              Row(
                modifier =
                  Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .toggleable(
                      value = acknowledged,
                      enabled = !d.verifying,
                      role = Role.Checkbox,
                      onValueChange = { acknowledged = it },
                    )
                    .focusRing(RoundedCornerShape(10.dp))
                    .testTag("safe_setup_ack_checkbox")
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
              ) {
                Checkbox(checked = acknowledged, onCheckedChange = null)
                Text(
                  stringResource(R.string.safe_folder_acknowledge_checkbox),
                  style = MaterialTheme.typography.bodySmall,
                  color = cs.onSurface,
                  modifier = Modifier.weight(1f),
                )
              }
            }
          }
          VerticalScrollbar(scroll, Modifier.align(Alignment.CenterEnd), tag = "safeSetup")
        }
      }
    },
    confirmButton = {
      Button(
        onClick = submit,
        enabled = canSubmit,
        modifier =
          Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("safe_setup_submit"),
      ) {
        if (d.verifying) {
          CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = cs.onPrimary)
        } else {
          Text(stringResource(R.string.safe_folder_create_lock))
        }
      }
    },
    dismissButton = {
      TextButton(
        onClick = { vm.dismissSafeFolderDialog() },
        enabled = !d.verifying,
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
      ) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}

@Composable
private fun SafeFolderAuthDialog(vm: BrowserViewModel, d: SafeFolderDialog.Authenticate) {
  val cs = MaterialTheme.colorScheme
  val fr = remember { FocusRequester() }
  var secret by remember(d.purpose) { mutableStateOf("") }
  var showSecret by remember(d.purpose) { mutableStateOf(false) }
  var liveCooldownMs by
    remember(d.cooldownRemainingMs, d.error) { mutableLongStateOf(d.cooldownRemainingMs) }

  LaunchedEffect(d.cooldownRemainingMs, d.error) {
    liveCooldownMs = d.cooldownRemainingMs
    while (liveCooldownMs > 0L) {
      delay(1_000L)
      liveCooldownMs = vm.safeFolderAuth.remainingCooldownMs()
    }
  }

  val coolingDown = liveCooldownMs > 0L
  val shownError =
    if (coolingDown) {
      val secs = ceil(liveCooldownMs / 1000.0).toInt().coerceAtLeast(1)
      stringResource(R.string.safe_folder_err_cooldown_seconds, secs)
    } else if (d.cooldownRemainingMs > 0L && liveCooldownMs <= 0L) {
      null
    } else {
      d.error
    }

  val transferCount =
    when (val p = d.purpose) {
      is SafeAuthPurpose.OpenSafeFolder -> 0
      is SafeAuthPurpose.MoveIntoSafeFolder -> p.sources.size
      is SafeAuthPurpose.ImportIntoSafeFolder -> p.items.size
      SafeAuthPurpose.ExportSafeFolderBackup -> 0
    }
  val isExportPurpose = d.purpose is SafeAuthPurpose.ExportSafeFolderBackup
  val isCopyPurpose =
    when (val p = d.purpose) {
      is SafeAuthPurpose.MoveIntoSafeFolder -> p.copyOnly
      is SafeAuthPurpose.ImportIntoSafeFolder -> p.copyOnly || p.items.any { it.localPath == null }
      else -> false
    }
  val hasRemoteWarning =
    (d.purpose as? SafeAuthPurpose.MoveIntoSafeFolder)?.hasRemoteOrCloudSources == true
  val isTransferPurpose = transferCount > 0
  val titleText =
    stringResource(
      when {
        isExportPurpose -> R.string.safe_folder_auth_export_title
        isTransferPurpose && isCopyPurpose -> R.string.safe_folder_auth_copy_title
        isTransferPurpose -> R.string.safe_folder_auth_move_title
        else -> R.string.safe_folder_unlock_title
      },
    )
  val promptText =
    when {
      isExportPurpose -> stringResource(R.string.safe_folder_auth_export_prompt)
      isTransferPurpose && isCopyPurpose ->
        icuStringResource(R.string.safe_folder_auth_copy_prompt_plural, transferCount)
      isTransferPurpose ->
        icuStringResource(R.string.safe_folder_auth_move_prompt_plural, transferCount)
      d.lockType == SafeLockType.Pin -> stringResource(R.string.safe_folder_unlock_prompt_pin)
      else -> stringResource(R.string.safe_folder_unlock_prompt_password)
    }
  val canSubmit = !coolingDown && !d.storageCorrupted && !d.verifying && secret.isNotEmpty()
  val ctx = LocalContext.current
  val submit = {
    if (canSubmit) {
      cancelPlatformAutofill(ctx)
      val entered = secret
      secret = ""
      vm.submitSafeFolderAuth(entered)
    }
  }

  AlertDialog(
    onDismissRequest = { if (!d.verifying) vm.dismissSafeFolderDialog() },
    properties =
      DialogProperties(
        securePolicy = SecureFlagPolicy.SecureOn,
        usePlatformDefaultWidth = false,
      ),
    modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 460.dp).fillMaxWidth(),
    icon = { Icon(Icons.Outlined.Lock, null, Modifier.size(28.dp), tint = cs.primary) },
    title = { Text(titleText) },
    text = {
      SuppressSafeDialogAutofill {
        LaunchedEffect(d.purpose, d.error, coolingDown, d.storageCorrupted, d.verifying) {
          if (!coolingDown && !d.storageCorrupted && !d.verifying) runCatching { fr.requestFocus() }
        }
        Column(
          modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          Text(promptText, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
          if (hasRemoteWarning) {
            Surface(
              shape = RoundedCornerShape(10.dp),
              color = cs.secondaryContainer.copy(alpha = 0.65f),
              modifier = Modifier.fillMaxWidth(),
            ) {
              Row(
                modifier = Modifier.fillMaxWidth().padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Icon(
                  Icons.Outlined.WarningAmber,
                  null,
                  Modifier.size(18.dp),
                  tint = cs.onSecondaryContainer,
                )
                Text(
                  stringResource(R.string.safe_folder_remote_source_warning),
                  style = MaterialTheme.typography.bodySmall,
                  color = cs.onSecondaryContainer,
                )
              }
            }
          }
          SafeCredentialField(
            value = secret,
            onValueChange = { secret = it },
            label =
              stringResource(
                if (d.lockType == SafeLockType.Pin) R.string.safe_folder_pin_label
                else R.string.safe_folder_password_label,
              ),
            lockType = d.lockType,
            showSecret = showSecret,
            onToggleShowSecret = { showSecret = !showSecret },
            imeAction = ImeAction.Done,
            onDone = submit,
            enabled = !coolingDown && !d.storageCorrupted && !d.verifying,
            isError = shownError != null,
            supportingText = shownError,
            modifier = Modifier.focusRequester(fr).testTag("safe_auth_secret"),
          )
          if (coolingDown && !d.storageCorrupted) {
            OutlinedButton(
              onClick = {
                vm.requestSafeFolderDeviceCredential(
                  SafeDeviceCredentialPurpose.ClearLockoutCooldown,
                )
              },
              modifier =
                Modifier.fillMaxWidth()
                  .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                  .testTag("safe_clear_cooldown_btn"),
            ) {
              Text(stringResource(R.string.safe_folder_clear_cooldown_button))
            }
          }
          if (d.storageCorrupted) {
            OutlinedButton(
              onClick = {
                vm.requestSafeFolderDeviceCredential(
                  SafeDeviceCredentialPurpose.RecreateCorruptedLock,
                )
              },
              modifier =
                Modifier.fillMaxWidth()
                  .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                  .testTag("safe_auth_recreate_lock"),
            ) {
              Text(stringResource(R.string.safe_folder_recreate_lock_button))
            }
          }
        }
      }
    },
    confirmButton = {
      Button(
        onClick = submit,
        enabled = canSubmit,
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("safe_auth_submit"),
      ) {
        if (d.verifying) {
          CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = cs.onPrimary)
        } else {
          Text(
            stringResource(
              when {
                isExportPurpose -> R.string.safe_folder_export_submit
                isTransferPurpose && isCopyPurpose -> R.string.action_copy_to_safe_folder
                isTransferPurpose -> R.string.action_move_to_safe_folder
                else -> R.string.safe_folder_unlock_title
              },
            ),
          )
        }
      }
    },
    dismissButton = {
      TextButton(
        onClick = { vm.dismissSafeFolderDialog() },
        enabled = !d.verifying,
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
      ) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SafeFolderChangeLockDialog(vm: BrowserViewModel, d: SafeFolderDialog.ChangeLock) {
  val cs = MaterialTheme.colorScheme
  val fr = remember { FocusRequester() }
  var currentSecret by remember { mutableStateOf("") }
  var newLockType by remember { mutableStateOf(d.currentLockType) }
  var newSecret by remember { mutableStateOf("") }
  var confirmSecret by remember { mutableStateOf("") }
  var showSecrets by remember { mutableStateOf(false) }
  var liveCooldownMs by
    remember(d.cooldownRemainingMs, d.error) { mutableLongStateOf(d.cooldownRemainingMs) }

  LaunchedEffect(d.cooldownRemainingMs, d.error) {
    liveCooldownMs = d.cooldownRemainingMs
    while (liveCooldownMs > 0L) {
      delay(1_000L)
      liveCooldownMs = vm.safeFolderAuth.remainingCooldownMs()
    }
  }
  val coolingDown = liveCooldownMs > 0L
  val liveValidation =
    remember(newLockType, newSecret, confirmSecret) {
      SafeFolderAuth.validateNewCredential(newLockType, newSecret, confirmSecret)
    }
  val weakPin =
    remember(newLockType, newSecret) { SafeFolderAuth.isWeakPin(newLockType, newSecret) }
  val shownError =
    when {
      coolingDown ->
        stringResource(
          R.string.safe_folder_err_cooldown_seconds,
          ceil(liveCooldownMs / 1000.0).toInt().coerceAtLeast(1),
        )
      d.error != null && !(d.cooldownRemainingMs > 0L && liveCooldownMs <= 0L) -> d.error
      newSecret.isNotEmpty() &&
        !(liveValidation == SafeCredentialValidation.ConfirmationMismatch &&
          confirmSecret.isEmpty()) &&
        liveValidation != SafeCredentialValidation.Valid ->
        vm.formatSafeCredentialValidationError(liveValidation)
      else -> null
    }
  val canSubmit =
    !coolingDown &&
      !d.storageCorrupted &&
      !d.verifying &&
      currentSecret.isNotEmpty() &&
      liveValidation == SafeCredentialValidation.Valid
  val ctx = LocalContext.current
  val submit = {
    if (canSubmit) {
      cancelPlatformAutofill(ctx)
      vm.submitSafeFolderChangeLock(currentSecret, newLockType, newSecret, confirmSecret)
    }
  }

  AlertDialog(
    onDismissRequest = { if (!d.verifying) vm.dismissSafeFolderDialog() },
    properties =
      DialogProperties(
        securePolicy = SecureFlagPolicy.SecureOn,
        usePlatformDefaultWidth = false,
      ),
    modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 500.dp).fillMaxWidth(),
    icon = { Icon(Icons.Outlined.Lock, null, Modifier.size(28.dp), tint = cs.primary) },
    title = { Text(stringResource(R.string.safe_folder_change_lock_title)) },
    text = {
      SuppressSafeDialogAutofill {
        LaunchedEffect(Unit) { if (!d.storageCorrupted) runCatching { fr.requestFocus() } }
        val scroll = rememberScrollState()
        Box(Modifier.fillMaxWidth().heightIn(max = 500.dp)) {
          Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(scroll).padding(end = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            if (d.storageCorrupted) {
              Text(
                d.error ?: stringResource(R.string.safe_folder_err_corrupted),
                style = MaterialTheme.typography.bodyMedium,
                color = cs.error,
              )
              OutlinedButton(
                onClick = {
                  vm.requestSafeFolderDeviceCredential(
                    SafeDeviceCredentialPurpose.RecreateCorruptedLock,
                  )
                },
                modifier = Modifier.fillMaxWidth().sizeIn(minWidth = 48.dp, minHeight = 48.dp),
              ) {
                Text(stringResource(R.string.safe_folder_recreate_lock_button))
              }
            } else {
              SafeCredentialField(
                value = currentSecret,
                onValueChange = { currentSecret = it },
                label =
                  stringResource(
                    if (d.currentLockType == SafeLockType.Pin)
                      R.string.safe_folder_current_pin_label
                    else R.string.safe_folder_current_password_label,
                  ),
                lockType = d.currentLockType,
                showSecret = showSecrets,
                onToggleShowSecret = { showSecrets = !showSecrets },
                imeAction = ImeAction.Next,
                onDone = submit,
                enabled = !coolingDown && !d.verifying,
                modifier = Modifier.focusRequester(fr).testTag("safe_change_current"),
              )
              FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
              ) {
                FilterChip(
                  selected = newLockType == SafeLockType.Pin,
                  enabled = !d.verifying,
                  onClick = {
                    if (newLockType != SafeLockType.Pin) {
                      newLockType = SafeLockType.Pin
                      newSecret = ""
                      confirmSecret = ""
                    }
                  },
                  elevation = null,
                  modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                  label = { Text(stringResource(R.string.safe_folder_lock_type_pin)) },
                )
                FilterChip(
                  selected = newLockType == SafeLockType.Password,
                  enabled = !d.verifying,
                  onClick = {
                    if (newLockType != SafeLockType.Password) {
                      newLockType = SafeLockType.Password
                      newSecret = ""
                      confirmSecret = ""
                    }
                  },
                  elevation = null,
                  modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                  label = { Text(stringResource(R.string.safe_folder_lock_type_password)) },
                )
              }
              SafeCredentialField(
                value = newSecret,
                onValueChange = { newSecret = it },
                label =
                  stringResource(
                    if (newLockType == SafeLockType.Pin) R.string.safe_folder_new_pin_label
                    else R.string.safe_folder_new_password_label,
                  ),
                lockType = newLockType,
                showSecret = showSecrets,
                onToggleShowSecret = { showSecrets = !showSecrets },
                imeAction = ImeAction.Next,
                onDone = submit,
                enabled = !coolingDown && !d.verifying,
                supportingText =
                  if (weakPin) stringResource(R.string.safe_folder_pin_weak_hint) else null,
                modifier = Modifier.testTag("safe_change_new"),
              )
              SafeCredentialField(
                value = confirmSecret,
                onValueChange = { confirmSecret = it },
                label =
                  stringResource(
                    if (newLockType == SafeLockType.Pin) R.string.safe_folder_confirm_pin_label
                    else R.string.safe_folder_confirm_password_label,
                  ),
                lockType = newLockType,
                showSecret = showSecrets,
                onToggleShowSecret = { showSecrets = !showSecrets },
                imeAction = ImeAction.Done,
                onDone = submit,
                enabled = !coolingDown && !d.verifying,
                isError = shownError != null,
                supportingText = shownError,
                modifier = Modifier.testTag("safe_change_confirm"),
              )
              if (coolingDown) {
                OutlinedButton(
                  onClick = {
                    vm.requestSafeFolderDeviceCredential(
                      SafeDeviceCredentialPurpose.ClearLockoutCooldown,
                    )
                  },
                  modifier =
                    Modifier.fillMaxWidth()
                      .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                      .testTag("safe_clear_cooldown_btn"),
                ) {
                  Text(stringResource(R.string.safe_folder_clear_cooldown_button))
                }
              }
            }
          }
          VerticalScrollbar(scroll, Modifier.align(Alignment.CenterEnd), tag = "safeChangeLock")
        }
      }
    },
    confirmButton = {
      Button(
        onClick = submit,
        enabled = canSubmit,
        modifier =
          Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("safe_change_submit"),
      ) {
        if (d.verifying) {
          CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = cs.onPrimary)
        } else {
          Text(stringResource(R.string.safe_folder_save_lock))
        }
      }
    },
    dismissButton = {
      TextButton(
        onClick = { vm.dismissSafeFolderDialog() },
        enabled = !d.verifying,
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
      ) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}

@Composable
private fun SafeFolderResetDialog(vm: BrowserViewModel, d: SafeFolderDialog.ResetConfirm) {
  val cs = MaterialTheme.colorScheme
  val fr = remember { FocusRequester() }
  var secret by remember(d.forgotMode) { mutableStateOf("") }
  var showSecret by remember { mutableStateOf(false) }
  var typedWord by remember(d.forgotMode) { mutableStateOf("") }
  var liveCooldownMs by
    remember(d.cooldownRemainingMs, d.error) { mutableLongStateOf(d.cooldownRemainingMs) }

  LaunchedEffect(d.cooldownRemainingMs, d.error) {
    liveCooldownMs = d.cooldownRemainingMs
    while (liveCooldownMs > 0L) {
      delay(1_000L)
      liveCooldownMs = vm.safeFolderAuth.remainingCooldownMs()
    }
  }
  val coolingDown = !d.forgotMode && liveCooldownMs > 0L
  val shownError =
    when {
      coolingDown ->
        stringResource(
          R.string.safe_folder_err_cooldown_seconds,
          ceil(liveCooldownMs / 1000.0).toInt().coerceAtLeast(1),
        )
      d.error != null && !(d.cooldownRemainingMs > 0L && liveCooldownMs <= 0L) -> d.error
      else -> null
    }
  val lockType = d.lockType ?: SafeLockType.Pin
  val canConfirm =
    !d.verifying &&
      if (d.forgotMode) {
        d.deviceCredentialVerified && typedWord.trim() == "RESET"
      } else {
        !coolingDown && secret.isNotEmpty()
      }
  val ctx = LocalContext.current
  val submit = {
    if (canConfirm) {
      cancelPlatformAutofill(ctx)
      val entered = secret
      secret = ""
      vm.confirmResetSafeFolder(secret = entered, typedResetWord = typedWord)
    }
  }

  AlertDialog(
    onDismissRequest = { if (!d.verifying) vm.dismissSafeFolderDialog() },
    properties =
      DialogProperties(
        securePolicy = SecureFlagPolicy.SecureOn,
        usePlatformDefaultWidth = false,
      ),
    modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 520.dp).fillMaxWidth(),
    icon = { Icon(Icons.Outlined.DeleteForever, null, Modifier.size(28.dp), tint = cs.error) },
    title = { Text(stringResource(R.string.safe_folder_reset_title)) },
    text = {
      SuppressSafeDialogAutofill {
        val scroll = rememberScrollState()
        Box(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
          Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(scroll).padding(end = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            Text(
              stringResource(R.string.safe_folder_reset_warning),
              style = MaterialTheme.typography.bodyMedium,
              color = cs.onSurface,
            )
            if (!d.forgotMode && d.lockType != null) {
              Text(
                stringResource(R.string.safe_folder_reset_pin_prompt),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
              )
              SafeCredentialField(
                value = secret,
                onValueChange = { secret = it },
                label =
                  stringResource(
                    if (lockType == SafeLockType.Pin) R.string.safe_folder_current_pin_label
                    else R.string.safe_folder_current_password_label,
                  ),
                lockType = lockType,
                showSecret = showSecret,
                onToggleShowSecret = { showSecret = !showSecret },
                imeAction = ImeAction.Done,
                onDone = submit,
                enabled = !coolingDown && !d.verifying,
                isError = shownError != null,
                supportingText = shownError,
                modifier = Modifier.focusRequester(fr).testTag("safe_reset_secret"),
              )
              if (coolingDown) {
                OutlinedButton(
                  onClick = {
                    vm.requestSafeFolderDeviceCredential(
                      SafeDeviceCredentialPurpose.ClearLockoutCooldown,
                    )
                  },
                  modifier =
                    Modifier.fillMaxWidth()
                      .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                      .testTag("safe_clear_cooldown_btn"),
                ) {
                  Text(stringResource(R.string.safe_folder_clear_cooldown_button))
                }
              }
              TextButton(
                onClick = { vm.toggleResetSafeFolderForgotMode(true) },
                enabled = !d.verifying,
                modifier =
                  Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .testTag("safe_reset_forgot_toggle"),
              ) {
                Text(stringResource(R.string.safe_folder_reset_forgot_link))
              }
            } else {
              if (!d.deviceCredentialVerified) {
                OutlinedButton(
                  onClick = {
                    vm.requestSafeFolderDeviceCredential(SafeDeviceCredentialPurpose.ForgotReset)
                  },
                  modifier =
                    Modifier.fillMaxWidth()
                      .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                      .testTag("safe_reset_verify_device"),
                ) {
                  Text(stringResource(R.string.safe_folder_reset_verify_device_button))
                }
              } else {
                Text(
                  stringResource(R.string.safe_folder_reset_device_verified),
                  style = MaterialTheme.typography.bodySmall,
                  color = cs.primary,
                )
                OutlinedTextField(
                  value = typedWord,
                  onValueChange = { typedWord = it.take(16) },
                  singleLine = true,
                  enabled = !d.verifying,
                  label = { Text(stringResource(R.string.safe_folder_reset_type_confirm_label)) },
                  isError = shownError != null,
                  supportingText = shownError?.let { msg -> { Text(msg) } },
                  modifier = Modifier.fillMaxWidth().testTag("safe_reset_type_word"),
                  keyboardOptions =
                    KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                  keyboardActions = KeyboardActions(onDone = { submit() }),
                )
              }
              if (d.lockType != null) {
                TextButton(
                  onClick = { vm.toggleResetSafeFolderForgotMode(false) },
                  enabled = !d.verifying,
                  modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                ) {
                  Text(stringResource(R.string.safe_folder_reset_use_lock_link))
                }
              }
            }
            SafeFolderDisclaimersCard()
          }
          VerticalScrollbar(scroll, Modifier.align(Alignment.CenterEnd), tag = "safeReset")
        }
      }
    },
    confirmButton = {
      Button(
        onClick = submit,
        enabled = canConfirm,
        colors =
          ButtonDefaults.buttonColors(
            containerColor = cs.error,
            contentColor = cs.onError,
          ),
        modifier =
          Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("safe_reset_confirm"),
      ) {
        if (d.verifying) {
          CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = cs.onError)
        } else {
          Text(stringResource(R.string.safe_folder_reset_confirm_button))
        }
      }
    },
    dismissButton = {
      TextButton(
        onClick = { vm.dismissSafeFolderDialog() },
        enabled = !d.verifying,
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
      ) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}

@Composable
private fun SafeFolderConfirmStandardMoveDialog(
  vm: BrowserViewModel,
  d: SafeFolderDialog.ConfirmDangerousMove,
) {
  val cs = MaterialTheme.colorScheme
  AlertDialog(
    onDismissRequest = { vm.dismissSafeFolderDialog() },
    properties =
      DialogProperties(
        securePolicy = SecureFlagPolicy.SecureOn,
        usePlatformDefaultWidth = false,
      ),
    modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 460.dp).fillMaxWidth(),
    icon = { Icon(Icons.Outlined.WarningAmber, null, Modifier.size(28.dp), tint = cs.error) },
    title = { Text(stringResource(R.string.safe_folder_confirm_standard_title)) },
    text = {
      Text(
        stringResource(
          R.string.safe_folder_confirm_standard_body,
          d.folderNames.joinToString(", "),
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = cs.onSurfaceVariant,
      )
    },
    confirmButton = {
      Button(
        onClick = { vm.confirmDangerousMoveToSafeFolder() },
        modifier =
          Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .testTag("safe_confirm_standard_continue"),
      ) {
        Text(stringResource(R.string.safe_folder_confirm_standard_continue))
      }
    },
    dismissButton = {
      TextButton(
        onClick = { vm.dismissSafeFolderDialog() },
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
      ) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}

@Composable
private fun SafeFolderExportBackupDialog(vm: BrowserViewModel, d: SafeFolderDialog.ExportBackup) {
  val cs = MaterialTheme.colorScheme
  val fr = remember { FocusRequester() }
  var password by remember { mutableStateOf("") }
  var confirm by remember { mutableStateOf("") }
  var showSecret by remember { mutableStateOf(false) }

  val validation =
    remember(password, confirm) {
      SafeFolderAuth.validateExportPassword(password, confirm)
    }
  val strength = remember(password) { SafeFolderAuth.exportPasswordStrength(password) }
  val strengthLabel =
    when {
      password.isEmpty() -> null
      strength >= 2 -> stringResource(R.string.safe_folder_export_strength_strong)
      strength == 1 -> stringResource(R.string.safe_folder_export_strength_fair)
      password.length in
        SafeFolderAuth.MIN_EXPORT_PASSWORD_LENGTH until
          SafeFolderAuth.RECOMMENDED_EXPORT_PASSWORD_LENGTH ->
        stringResource(R.string.safe_folder_export_strength_weak_hint)
      else -> stringResource(R.string.safe_folder_export_strength_weak)
    }
  val inlineHint =
    when {
      d.error != null -> d.error
      password.isEmpty() -> null
      validation == SafeCredentialValidation.ConfirmationMismatch && confirm.isEmpty() -> null
      validation is SafeCredentialValidation.TooShort ->
        stringResource(R.string.safe_folder_export_password_too_short, validation.minLength)
      validation != SafeCredentialValidation.Valid ->
        vm.formatSafeCredentialValidationError(validation)
      else -> null
    }
  val canSubmit = validation == SafeCredentialValidation.Valid
  val ctx = LocalContext.current
  val submit = {
    if (canSubmit) {
      cancelPlatformAutofill(ctx)
      vm.submitExportSafeFolderBackup(password, confirm)
    }
  }

  AlertDialog(
    onDismissRequest = { vm.dismissSafeFolderDialog() },
    properties =
      DialogProperties(
        securePolicy = SecureFlagPolicy.SecureOn,
        usePlatformDefaultWidth = false,
      ),
    modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 480.dp).fillMaxWidth(),
    icon = { Icon(Icons.Outlined.Archive, null, Modifier.size(28.dp), tint = cs.primary) },
    title = { Text(stringResource(R.string.safe_folder_export_title)) },
    text = {
      SuppressSafeDialogAutofill {
        LaunchedEffect(Unit) { runCatching { fr.requestFocus() } }
        Column(
          modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          Text(
            stringResource(R.string.safe_folder_export_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
          )
          Surface(
            shape = RoundedCornerShape(10.dp),
            color = cs.secondaryContainer.copy(alpha = 0.65f),
            modifier = Modifier.fillMaxWidth(),
          ) {
            Row(
              modifier = Modifier.fillMaxWidth().padding(10.dp),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Icon(
                Icons.Outlined.WarningAmber,
                null,
                Modifier.size(18.dp),
                tint = cs.onSecondaryContainer,
              )
              Text(
                stringResource(R.string.safe_folder_export_cloud_warning),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSecondaryContainer,
              )
            }
          }
          SafeCredentialField(
            value = password,
            onValueChange = { password = it },
            label = stringResource(R.string.safe_folder_export_password_label),
            lockType = SafeLockType.Password,
            showSecret = showSecret,
            onToggleShowSecret = { showSecret = !showSecret },
            imeAction = ImeAction.Next,
            onDone = submit,
            supportingText = strengthLabel,
            modifier = Modifier.focusRequester(fr).testTag("safe_export_password"),
          )
          SafeCredentialField(
            value = confirm,
            onValueChange = { confirm = it },
            label = stringResource(R.string.safe_folder_export_confirm_label),
            lockType = SafeLockType.Password,
            showSecret = showSecret,
            onToggleShowSecret = { showSecret = !showSecret },
            imeAction = ImeAction.Done,
            onDone = submit,
            isError = inlineHint != null,
            supportingText = inlineHint,
            modifier = Modifier.testTag("safe_export_confirm"),
          )
        }
      }
    },
    confirmButton = {
      Button(
        onClick = submit,
        enabled = canSubmit,
        modifier =
          Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("safe_export_submit"),
      ) {
        Text(stringResource(R.string.safe_folder_export_submit))
      }
    },
    dismissButton = {
      TextButton(
        onClick = { vm.dismissSafeFolderDialog() },
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
      ) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}

@Composable
private fun SafeFolderInfoDialog(vm: BrowserViewModel) {
  val cs = MaterialTheme.colorScheme
  AlertDialog(
    onDismissRequest = { vm.dismissSafeFolderDialog() },
    properties =
      DialogProperties(
        securePolicy = SecureFlagPolicy.SecureOn,
        usePlatformDefaultWidth = false,
      ),
    modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 500.dp).fillMaxWidth(),
    icon = { Icon(Icons.Outlined.Lock, null, Modifier.size(28.dp), tint = cs.primary) },
    title = { Text(stringResource(R.string.safe_folder_info_dialog_title)) },
    text = {
      Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
          stringResource(R.string.safe_folder_settings_subtitle),
          style = MaterialTheme.typography.bodyMedium,
          color = cs.onSurfaceVariant,
        )
        SafeFolderDisclaimersCard()
      }
    },
    confirmButton = {
      TextButton(
        onClick = { vm.dismissSafeFolderDialog() },
        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
      ) {
        Text(stringResource(R.string.action_close))
      }
    },
  )
}

/**
 * Locked state placeholder shown inside an open Safe Folder tab when locked due to inactivity,
 * minimizing/backgrounding Wayfinder, or manual Lock — informing the user why it locked and
 * offering a direct Unlock button instead of silently navigating back to a previous folder.
 */
@Composable
internal fun SafeFolderLockedPane(
  vm: BrowserViewModel,
  tab: TabState,
  lockReason: SafeFolderLockReason?,
) {
  val cs = MaterialTheme.colorScheme
  val reasonText =
    stringResource(
      when (lockReason) {
        SafeFolderLockReason.Inactivity -> R.string.safe_folder_locked_reason_inactivity
        SafeFolderLockReason.AppBackgrounded -> R.string.safe_folder_locked_reason_background
        SafeFolderLockReason.Manual,
        null -> R.string.safe_folder_locked_reason_manual
      },
    )
  Box(
    modifier = Modifier.fillMaxSize().padding(24.dp).testTag("safe_folder_locked_pane"),
    contentAlignment = Alignment.Center,
  ) {
    Column(
      modifier = Modifier.widthIn(max = 380.dp).verticalScroll(rememberScrollState()),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Surface(
        shape = CircleShape,
        color = cs.secondaryContainer,
        modifier = Modifier.size(64.dp),
      ) {
        Box(contentAlignment = Alignment.Center) {
          Icon(
            Icons.Outlined.Lock,
            contentDescription = null,
            modifier = Modifier.size(30.dp),
            tint = cs.onSecondaryContainer,
          )
        }
      }
      Text(
        text = stringResource(R.string.safe_folder_locked_title),
        style = MaterialTheme.typography.titleMedium,
        color = cs.onSurface,
        textAlign = TextAlign.Center,
      )
      Text(
        text = reasonText,
        style = MaterialTheme.typography.bodyMedium,
        color = cs.onSurfaceVariant,
        textAlign = TextAlign.Center,
      )
      Button(
        onClick = { vm.openSafeFolder(targetPath = tab.path, tabId = tab.id) },
        modifier =
          Modifier.padding(top = 4.dp)
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .focusRing(RoundedCornerShape(24.dp))
            .testTag("safe_locked_unlock_btn"),
      ) {
        Icon(Icons.Outlined.Lock, null, Modifier.size(18.dp))
        Text(
          text = stringResource(R.string.safe_folder_unlock_button),
          modifier = Modifier.padding(start = 8.dp),
        )
      }
    }
  }
}

/**
 * Header banner rendered inside an unlocked Safe Folder pane with Export, Info disclosures, and
 * one-tap Lock.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SafeFolderBanner(vm: BrowserViewModel) {
  val cs = MaterialTheme.colorScheme
  val exportTooltip = stringResource(R.string.action_export_safe_folder_backup)
  val infoTooltip = stringResource(R.string.safe_folder_info_tooltip)
  val lockTooltip = stringResource(R.string.action_lock_safe_folder)
  val btnMod =
    Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(RoundedCornerShape(20.dp))
  Surface(
    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
    shape = RoundedCornerShape(12.dp),
    color = cs.surfaceContainerHigh,
    tonalElevation = 1.dp,
  ) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
      val fontScale = LocalDensity.current.fontScale
      val compact = maxWidth < (620f * fontScale).dp
      val controls: @Composable () -> Unit = {
        ActionTooltip(exportTooltip) {
          IconButton(
            onClick = { vm.requestExportSafeFolderBackup() },
            modifier = Modifier.size(48.dp).focusRing(CircleShape).testTag("safe_banner_export"),
          ) {
            Icon(
              Icons.Outlined.Archive,
              exportTooltip,
              Modifier.size(20.dp),
              tint = cs.onSurfaceVariant,
            )
          }
        }
        ActionTooltip(infoTooltip) {
          IconButton(
            onClick = { vm.showSafeFolderInfo() },
            modifier = Modifier.size(48.dp).focusRing(CircleShape).testTag("safe_banner_info"),
          ) {
            Icon(Icons.Outlined.Info, infoTooltip, Modifier.size(20.dp), tint = cs.onSurfaceVariant)
          }
        }
        ActionTooltip(lockTooltip) {
          FilledTonalButton(
            onClick = { vm.lockSafeFolder(showToast = true) },
            modifier = btnMod.testTag("safe_banner_lock"),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
          ) {
            Icon(Icons.Outlined.Lock, null, Modifier.size(16.dp))
            Text(
              stringResource(R.string.action_lock),
              Modifier.padding(start = 6.dp),
              style = MaterialTheme.typography.labelLarge,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
      }
      if (compact) {
        Column(
          Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Lock, null, Modifier.size(22.dp), tint = cs.primary)
            Column(Modifier.padding(start = 12.dp)) {
              Text(
                stringResource(R.string.nav_safe_folder),
                style = MaterialTheme.typography.titleSmall,
                color = cs.onSurface,
              )
              Text(
                stringResource(R.string.safe_folder_banner_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
              )
            }
          }
          FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            controls()
          }
        }
      } else {
        Row(
          Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
            Icon(Icons.Outlined.Lock, null, Modifier.size(22.dp), tint = cs.primary)
            Column(Modifier.padding(start = 12.dp, end = 12.dp)) {
              Text(
                stringResource(R.string.nav_safe_folder),
                style = MaterialTheme.typography.titleSmall,
                color = cs.onSurface,
              )
              Text(
                stringResource(R.string.safe_folder_banner_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
              )
            }
          }
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            controls()
          }
        }
      }
    }
  }
}

/**
 * Settings card rendered in `Settings -> Files & View` for Safe Folder visibility, idle auto-lock,
 * lock changes, and reset.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SafeFolderSettingsCard(vm: BrowserViewModel, s: AppState) {
  val cs = MaterialTheme.colorScheme
  val btnMod = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
  val rowShape = RoundedCornerShape(12.dp)
  val idleChoices =
    listOf(
      Settings.SAFE_FOLDER_IDLE_1_MIN_MS to R.string.safe_folder_idle_1m,
      Settings.DEFAULT_SAFE_FOLDER_IDLE_TIMEOUT_MS to R.string.safe_folder_idle_5m,
      Settings.SAFE_FOLDER_IDLE_15_MIN_MS to R.string.safe_folder_idle_15m,
      Settings.SAFE_FOLDER_IDLE_NEVER_MS to R.string.safe_folder_idle_never,
    )

  Surface(
    shape = RoundedCornerShape(16.dp),
    color = cs.surfaceContainerLow,
    border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.55f)),
    modifier = Modifier.fillMaxWidth(),
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          stringResource(R.string.nav_safe_folder),
          style = MaterialTheme.typography.titleSmall,
          color = cs.primary,
        )
        Text(
          stringResource(R.string.safe_folder_settings_subtitle),
          style = MaterialTheme.typography.bodySmall,
          color = cs.onSurfaceVariant,
        )
      }
      Row(
        modifier =
          Modifier.fillMaxWidth()
            .heightIn(min = 52.dp)
            .focusRing(rowShape)
            .clip(rowShape)
            .toggleable(
              value = s.showSafeFolderInSidebar,
              role = Role.Switch,
              onValueChange = { vm.setShowSafeFolderInSidebar(it) },
            )
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Icon(Icons.Outlined.Lock, null, Modifier.size(22.dp), tint = cs.onSurfaceVariant)
        Text(
          text = stringResource(R.string.safe_folder_settings_show_in_sidebar),
          style = MaterialTheme.typography.bodyLarge,
          color = cs.onSurface,
          modifier = Modifier.weight(1f),
        )
        Switch(checked = s.showSafeFolderInSidebar, onCheckedChange = null)
      }
      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
          text = stringResource(R.string.safe_folder_settings_idle_lock_label),
          style = MaterialTheme.typography.labelLarge,
          color = cs.onSurfaceVariant,
        )
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          for ((ms, labelRes) in idleChoices) {
            FilterChip(
              selected = s.safeFolderIdleTimeoutMs == ms,
              onClick = { vm.setSafeFolderIdleTimeout(ms) },
              elevation = null,
              modifier = btnMod,
              label = { Text(stringResource(labelRes)) },
            )
          }
        }
      }
      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        if (!s.safeFolderConfigured) {
          OutlinedButton(
            onClick = { vm.requestSetupSafeFolder() },
            modifier = btnMod,
          ) {
            Icon(Icons.Outlined.Lock, null, Modifier.size(16.dp))
            Text(stringResource(R.string.safe_folder_setup_title), Modifier.padding(start = 6.dp))
          }
        } else {
          OutlinedButton(
            onClick = { vm.requestChangeSafeFolderLock() },
            modifier = btnMod,
          ) {
            Text(stringResource(R.string.safe_folder_settings_change_lock))
          }
          OutlinedButton(
            onClick = { vm.requestResetSafeFolder() },
            modifier = btnMod,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.error),
          ) {
            Text(stringResource(R.string.safe_folder_settings_reset))
          }
        }
        OutlinedButton(
          onClick = { vm.showSafeFolderInfo() },
          modifier = btnMod,
        ) {
          Icon(Icons.Outlined.Info, null, Modifier.size(16.dp))
          Text(
            stringResource(R.string.safe_folder_info_dialog_title),
            Modifier.padding(start = 6.dp),
          )
        }
      }
    }
  }
}

/**
 * Context menu for items inside an unlocked Safe Folder (omits external Open with, Share, Star,
 * Tags, and Pin).
 */
internal fun safeFolderFileMenu(
  vm: BrowserViewModel,
  s: AppState,
  entry: FileEntry,
): List<MenuEntry> {
  val tab = s.active
  val sel = tab.selectedEntries(s.showHidden)
  val single = sel.size == 1
  return buildList {
    add(
      MenuEntry.Item(vm.str(R.string.action_open), Icons.AutoMirrored.Outlined.OpenInNew, "Enter") {
        vm.openSelection()
      },
    )
    if (single) {
      add(
        MenuEntry.Item(vm.str(R.string.action_quick_look), Icons.Outlined.Visibility, "Space") {
          vm.toggleQuickLook()
        },
      )
    }
    add(MenuEntry.Divider)
    add(
      MenuEntry.Item(
        vm.str(R.string.action_move_out_of_safe_folder),
        Icons.AutoMirrored.Outlined.DriveFileMove,
        enabled = sel.isNotEmpty(),
      ) {
        vm.requestMoveOutOfSafeFolder()
      },
    )
    s.otherPane
      ?.takeIf { !FsPath.isVirtual(it.path) && it.path != tab.path }
      ?.let {
        add(
          MenuEntry.Item(
            vm.str(R.string.action_copy_to_other_pane),
            Icons.Outlined.ContentCopy,
            "F5",
          ) {
            vm.transferToOtherPane(false)
          },
        )
        add(
          MenuEntry.Item(
            vm.str(R.string.action_move_to_other_pane),
            Icons.AutoMirrored.Outlined.DriveFileMove,
            "F6",
          ) {
            vm.transferToOtherPane(true)
          },
        )
      }
    add(MenuEntry.Divider)
    add(
      MenuEntry.Item(vm.str(R.string.action_cut), Icons.Outlined.ContentCut, "Ctrl+X") { vm.cut() },
    )
    add(
      MenuEntry.Item(vm.str(R.string.action_copy), Icons.Outlined.ContentCopy, "Ctrl+C") {
        vm.copy()
      },
    )
    if (entry.isDir && s.clipboard != null) {
      add(
        MenuEntry.Item(vm.str(R.string.action_paste_into_folder), Icons.Outlined.ContentPaste) {
          vm.navigate(entry.path)
          vm.paste()
        },
      )
    }
    add(
      MenuEntry.Item(vm.str(R.string.action_copy_path), Icons.Outlined.Link, "Ctrl+Shift+C") {
        vm.copyPathToClipboard()
      },
    )
    add(
      MenuEntry.Item(vm.str(R.string.action_duplicate), Icons.Outlined.CopyAll, "Ctrl+D") {
        vm.duplicate()
      },
    )
    add(MenuEntry.Divider)
    add(
      MenuEntry.Item(vm.str(R.string.action_rename), Icons.Outlined.Edit, "F2", enabled = single) {
        vm.requestRename()
      },
    )
    if (sel.size > 1) {
      add(
        MenuEntry.Item(
          vm.icuStr(R.string.menu_batch_rename_plural, sel.size),
          Icons.Outlined.DriveFileRenameOutline,
          "Ctrl+Shift+R",
        ) {
          vm.requestBatchRename()
        },
      )
    }
    add(MenuEntry.Divider)
    add(
      MenuEntry.Item(
        vm.str(R.string.action_delete_permanently),
        Icons.Outlined.DeleteForever,
        "Del",
      ) {
        vm.requestDelete(true)
      },
    )
    add(
      MenuEntry.Item(vm.str(R.string.action_properties), Icons.Outlined.Info, "Ctrl+I") {
        vm.showProperties()
      },
    )
  }
    .trimDividersPublic()
}

/**
 * Background context menu inside a Safe Folder pane (hides unlocked vault actions while locked).
 */
internal fun safeFolderBackgroundMenu(vm: BrowserViewModel, s: AppState): List<MenuEntry> {
  val tab = s.active
  if (tab.id !in s.safeFolderUnlockedTabIds) {
    return listOf(
      MenuEntry.Item(vm.str(R.string.safe_folder_unlock_button), Icons.Outlined.Lock) {
        vm.openSafeFolder(tabId = tab.id)
      },
      MenuEntry.Item(vm.str(R.string.safe_folder_info_dialog_title), Icons.Outlined.Info) {
        vm.showSafeFolderInfo()
      },
    )
  }
  return listOf(
      MenuEntry.Item(
        vm.str(R.string.action_new_folder),
        Icons.Outlined.CreateNewFolder,
        "Ctrl+Shift+N",
      ) {
        vm.requestNewItem(true)
      },
      MenuEntry.Item(
        vm.str(R.string.action_new_text_file),
        Icons.AutoMirrored.Outlined.NoteAdd,
        "Ctrl+Shift+M",
      ) {
        vm.requestNewItem(false)
      },
      MenuEntry.Divider,
      MenuEntry.Item(
        vm.str(R.string.action_paste),
        Icons.Outlined.ContentPaste,
        "Ctrl+V",
        enabled = s.clipboard != null,
      ) {
        vm.paste()
      },
      MenuEntry.Item(vm.str(R.string.action_select_all), Icons.Outlined.SelectAll, "Ctrl+A") {
        vm.selectAll()
      },
      MenuEntry.Divider,
      MenuEntry.Item(
        vm.str(R.string.action_details_view),
        Icons.AutoMirrored.Outlined.ViewList,
        "Ctrl+1",
        enabled = tab.viewMode != ViewMode.Details,
      ) {
        vm.setViewMode(ViewMode.Details)
      },
      MenuEntry.Item(
        vm.str(R.string.action_list_view),
        Icons.AutoMirrored.Outlined.ViewList,
        enabled = tab.viewMode != ViewMode.List,
      ) {
        vm.setViewMode(ViewMode.List)
      },
      MenuEntry.Item(
        vm.str(R.string.action_grid_view),
        Icons.Outlined.GridView,
        "Ctrl+2",
        enabled = tab.viewMode != ViewMode.Grid,
      ) {
        vm.setViewMode(ViewMode.Grid)
      },
      MenuEntry.Item(
        vm.str(R.string.action_columns_view),
        Icons.Outlined.ViewColumn,
        "Ctrl+3",
        enabled = tab.viewMode != ViewMode.Columns,
      ) {
        vm.setViewMode(ViewMode.Columns)
      },
      MenuEntry.Item(
        if (s.dualPane) vm.str(R.string.action_close_dual_pane)
        else vm.str(R.string.action_dual_pane),
        Icons.Outlined.VerticalSplit,
        "Ctrl+4",
      ) {
        vm.toggleDualPane()
      },
      MenuEntry.Divider,
      MenuEntry.Item(
        vm.str(R.string.action_refresh),
        Icons.Outlined.Refresh,
        if (s.dualPane) "Ctrl+R" else "F5",
      ) {
        vm.refresh()
      },
      MenuEntry.Item(vm.str(R.string.action_export_safe_folder_backup), Icons.Outlined.Archive) {
        vm.requestExportSafeFolderBackup()
      },
      MenuEntry.Item(
        vm.str(R.string.action_lock_safe_folder),
        Icons.Outlined.Lock,
        "Ctrl+Shift+L",
      ) {
        vm.lockSafeFolder(showToast = true)
      },
      MenuEntry.Item(vm.str(R.string.safe_folder_info_dialog_title), Icons.Outlined.Info) {
        vm.showSafeFolderInfo()
      },
      MenuEntry.Item(vm.str(R.string.action_properties), Icons.Outlined.Info, "Ctrl+I") {
        vm.showProperties()
      },
    )
    .trimDividersPublic()
}

/** Right-click / long-press menu for the Safe Folder row in the sidebar. */
internal fun safeFolderSidebarMenu(vm: BrowserViewModel, s: AppState): List<MenuEntry> = buildList {
  add(
    MenuEntry.Item(vm.str(R.string.action_open), Icons.Outlined.FolderOpen) { vm.openSafeFolder() },
  )
  if (s.safeFolderUnlockedTabIds.isNotEmpty()) {
    add(
      MenuEntry.Item(
        vm.str(R.string.action_lock_safe_folder),
        Icons.Outlined.Lock,
        "Ctrl+Shift+L",
      ) {
        vm.lockSafeFolder(showToast = true)
      },
    )
  }
  add(MenuEntry.Divider)
  if (s.safeFolderConfigured) {
    add(
      MenuEntry.Item(vm.str(R.string.safe_folder_settings_change_lock), Icons.Outlined.Lock) {
        vm.requestChangeSafeFolderLock()
      },
    )
    add(
      MenuEntry.Item(vm.str(R.string.safe_folder_settings_reset), Icons.Outlined.DeleteForever) {
        vm.requestResetSafeFolder()
      },
    )
  } else {
    add(
      MenuEntry.Item(vm.str(R.string.safe_folder_setup_title), Icons.Outlined.Lock) {
        vm.requestSetupSafeFolder()
      },
    )
  }
  add(
    MenuEntry.Item(vm.str(R.string.safe_folder_info_dialog_title), Icons.Outlined.Info) {
      vm.showSafeFolderInfo()
    },
  )
  add(MenuEntry.Divider)
  add(
    MenuEntry.Item(vm.str(R.string.action_hide_safe_folder), Icons.Outlined.VisibilityOff) {
      vm.setShowSafeFolderInSidebar(visible = false, fromSidebarMenu = true)
    },
  )
  add(
    MenuEntry.Item(vm.str(R.string.action_settings), Icons.Outlined.Settings) {
      vm.showSettings(SettingsSection.FilesAndView)
    },
  )
}
  .trimDividersPublic()
