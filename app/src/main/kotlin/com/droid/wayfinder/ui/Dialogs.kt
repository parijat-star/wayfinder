// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WifiFind
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDataType
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isSensitiveData
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import com.droid.wayfinder.R
import com.droid.wayfinder.data.ApkFormatters
import com.droid.wayfinder.data.ApkInfo
import com.droid.wayfinder.data.ApkSignatureStatus
import com.droid.wayfinder.data.ArchiveFormat
import com.droid.wayfinder.data.Conflict
import com.droid.wayfinder.data.FileInfo
import com.droid.wayfinder.data.FsPath
import com.droid.wayfinder.data.ImageFormatters
import com.droid.wayfinder.data.ImageInfo
import com.droid.wayfinder.data.MediaFormatters
import com.droid.wayfinder.data.MediaInfo
import com.droid.wayfinder.data.RenameItem
import com.droid.wayfinder.data.RenamePlan
import com.droid.wayfinder.data.RenameRule
import com.droid.wayfinder.data.ZipCompressOptions
import com.droid.wayfinder.data.ZipCompressionLevel
import com.droid.wayfinder.data.planBatchRename

@Composable
fun Dialogs(vm: BrowserViewModel, s: AppState) {
  when (val d = s.dialog) {
    null -> {}
    is Dialog.Rename ->
      NameDialog(
        stringResource(R.string.action_rename),
        d.name,
        stringResource(R.string.action_rename),
        selectBase = true,
        onDismiss = vm::dismissDialog,
      ) {
        vm.rename(d.path, it)
      }
    is Dialog.NewItem ->
      NameDialog(
        if (d.folder) stringResource(R.string.action_new_folder)
        else stringResource(R.string.dialog_new_file_title),
        if (d.folder) stringResource(R.string.action_new_folder)
        else stringResource(R.string.dialog_new_file_default),
        stringResource(R.string.action_create),
        selectBase = true,
        onDismiss = vm::dismissDialog,
      ) {
        vm.createItem(it, d.folder)
      }
    is Dialog.Compress ->
      CompressDialog(d, onDismiss = vm::dismissDialog) { name, options ->
        vm.compress(d.sources, name, options)
      }
    is Dialog.ZipPassword ->
      ZipPasswordDialog(d, onDismiss = vm::dismissDialog) { pw ->
        vm.submitZipPassword(d.archivePath, pw)
      }
    is Dialog.Delete ->
      if (d.root)
        RootConfirmDialog(
          title = stringResource(R.string.dialog_root_delete_title),
          message = stringResource(R.string.dialog_root_delete_message),
          paths = d.paths,
          action = stringResource(R.string.action_delete),
          onDismiss = vm::dismissDialog,
        ) {
          vm.confirmDelete(d.paths)
        }
      else
        AlertDialog(
          onDismissRequest = vm::dismissDialog,
          title = { Text(stringResource(R.string.dialog_delete_permanent_title)) },
          text = {
            Text(
              if (d.paths.size == 1)
                stringResource(R.string.dialog_delete_single_message, FsPath.name(d.paths[0]))
              else icuStringResource(R.string.dialog_delete_many_plural, d.paths.size),
            )
          },
          confirmButton = {
            TextButton({ vm.confirmDelete(d.paths) }) {
              Text(stringResource(R.string.action_delete))
            }
          },
          dismissButton = {
            TextButton(vm::dismissDialog) { Text(stringResource(R.string.action_cancel)) }
          },
        )
    is Dialog.RootTransfer ->
      RootConfirmDialog(
        title =
          stringResource(
            if (d.move) R.string.dialog_root_move_title else R.string.dialog_root_copy_title,
          ),
        message = stringResource(R.string.dialog_root_transfer_message, d.dest),
        paths = d.sources,
        action = stringResource(if (d.move) R.string.action_move else R.string.action_copy),
        onDismiss = vm::dismissDialog,
      ) {
        vm.confirmRootTransfer(d)
      }
    is Dialog.ConflictPrompt -> ConflictPromptDialog(d, vm)
    is Dialog.Properties ->
      PropertiesDialog(d, s, vm::dismissDialog) { text, what -> vm.copyValue(text, what) }
    is Dialog.Connect -> ConnectDialog(vm, d.initial, s.savedServers, vm::dismissDialog)
    is Dialog.ConnectOneDrive -> ConnectOneDriveDialog(vm, s, d.reauthAccountId)
    is Dialog.ConnectDropbox -> ConnectDropboxDialog(vm, s, d.reauthAccountId)
    is Dialog.SmbAuth ->
      SmbDialog(
        stringResource(R.string.dialog_smb_sign_in_title, d.host),
        stringResource(R.string.dialog_smb_sign_in_hint),
        d.host,
        d.user,
        d.domain,
        askAddress = false,
        confirm = stringResource(R.string.action_sign_in),
        onDismiss = vm::dismissDialog,
        // Domains only exist for SMB; other protocols use `scheme://host` credential keys.
        askDomain = !d.host.contains("://"),
        allowLegacy0 = d.allowLegacy,
      ) { _, u, p, dom, r, legacy, guest ->
        vm.submitAuth(d.host, u, p, dom, r, legacy, guest)
      }
    Dialog.Shortcuts -> ShortcutsDialog(vm::dismissDialog)
    is Dialog.SafMountTip ->
      SafMountTipDialog(
        accountEmail = d.accountEmail,
        availableAccounts =
          s.driveAccounts
            .filter { it.isAccountLinked }
            .map { it.email }
            .distinctBy { it.lowercase() },
        onSelectAccount = vm::selectSafMountTipAccount,
        onAddGoogleAccount = { vm.requestAddGoogleAccount(reopenMountTip = true) },
        onDismiss = vm::dismissDialog,
        onProceed = { vm.confirmSafMountTip(it, d.accountEmail) },
      )
    is Dialog.BatchRename ->
      BatchRenameDialog(d, vm::dismissDialog) { plan -> vm.batchRename(d.dir, plan) }
    Dialog.About -> AboutDialog(vm::dismissDialog)
    Dialog.DefaultHandler -> DefaultHandlerDialog(vm::dismissDialog)
    is Dialog.Settings -> SettingsDialog(vm, s, d.initialSection)
    is Dialog.LocalNetworkPermission ->
      LocalNetworkPermissionDialog(
        forDiscovery = d.forDiscovery,
        permanentlyDenied = s.localNetworkPermissionPermanentlyDenied,
        onAllow = vm::confirmLocalNetworkRationale,
        onOpenSettings = vm::openAppDetailsSettings,
        onDismiss = vm::dismissLocalNetworkRationale,
      )
  }
}

@Composable
private fun LocalNetworkPermissionDialog(
  forDiscovery: Boolean,
  permanentlyDenied: Boolean,
  onAllow: () -> Unit,
  onOpenSettings: () -> Unit,
  onDismiss: () -> Unit,
) {
  val cs = MaterialTheme.colorScheme
  val bodyRes =
    when {
      permanentlyDenied -> R.string.local_network_settings_hint
      forDiscovery -> R.string.local_network_discovery_body
      else -> R.string.local_network_tab_body
    }
  val btnMod =
    Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(RoundedCornerShape(20.dp))
  AlertDialog(
    onDismissRequest = onDismiss,
    icon = { Icon(Icons.Outlined.WifiFind, null, Modifier.size(28.dp), tint = cs.primary) },
    title = { Text(stringResource(R.string.local_network_needed_title)) },
    text = { Text(stringResource(bodyRes)) },
    confirmButton = {
      if (permanentlyDenied) {
        Button(onClick = onOpenSettings, modifier = btnMod) {
          Text(stringResource(R.string.action_open_app_settings))
        }
      } else {
        Button(onClick = onAllow, modifier = btnMod) {
          Text(stringResource(R.string.action_allow_local_network))
        }
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, modifier = btnMod) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConflictPromptDialog(d: Dialog.ConflictPrompt, vm: BrowserViewModel) {
  AlertDialog(
    onDismissRequest = vm::dismissDialog,
    title = {
      Text(
        if (d.names.size == 1) {
          stringResource(R.string.dialog_conflict_single_title, d.names[0])
        } else {
          icuStringResource(R.string.dialog_conflict_many_plural, d.names.size)
        },
      )
    },
    text = { Text(stringResource(R.string.dialog_conflict_message)) },
    confirmButton = {
      FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        TextButton(vm::dismissDialog) {
          Text(
            stringResource(R.string.action_cancel),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }
        TextButton({ vm.resolveConflict(d, Conflict.Skip) }) {
          Text(stringResource(R.string.action_skip), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        TextButton({ vm.resolveConflict(d, Conflict.KeepBoth) }) {
          Text(
            stringResource(R.string.action_keep_both),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }
        TextButton({ vm.resolveConflict(d, Conflict.Replace) }) {
          Text(
            stringResource(R.string.action_replace),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    },
  )
}

@Composable
private fun NameDialog(
  title: String,
  initial: String,
  confirm: String,
  selectBase: Boolean,
  onDismiss: () -> Unit,
  suffix: String = "",
  onConfirm: (String) -> Unit,
) {
  val fr = remember { FocusRequester() }
  var tf by remember {
    val dot = initial.lastIndexOf('.')
    mutableStateOf(
      TextFieldValue(
        initial,
        if (selectBase && dot > 0) TextRange(0, dot) else TextRange(0, initial.length),
      ),
    )
  }
  LaunchedEffect(Unit) { fr.requestFocus() }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = {
      OutlinedTextField(
        tf,
        { tf = it },
        Modifier.fillMaxWidth().focusRequester(fr),
        singleLine = true,
        suffix = if (suffix.isNotEmpty()) ({ Text(suffix) }) else null,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onConfirm(tf.text) }),
      )
    },
    confirmButton = {
      TextButton({ onConfirm(tf.text) }, enabled = tf.text.isNotBlank()) { Text(confirm) }
    },
    dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.action_cancel)) } },
  )
}

private val PROPERTIES_LABEL_WIDTH = 116.dp
private const val PROPERTIES_STACK_WIDTH_THRESHOLD_DP = 380f
private const val PROPERTIES_STACK_FONT_SCALE_THRESHOLD = 1.2f

internal fun shouldStackPropertiesRows(availableWidthDp: Float, fontScale: Float): Boolean =
  availableWidthDp < PROPERTIES_STACK_WIDTH_THRESHOLD_DP ||
    fontScale > PROPERTIES_STACK_FONT_SCALE_THRESHOLD

internal fun propertiesValueTextStyle(base: TextStyle, mono: Boolean): TextStyle =
  if (mono) base.copy(fontFamily = FontFamily.Monospace, textDirection = TextDirection.Ltr)
  else base

private val LocalPropertiesStacked = compositionLocalOf { false }

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun CompressDialog(
  d: Dialog.Compress,
  onDismiss: () -> Unit,
  onConfirm: (name: String, options: ZipCompressOptions) -> Unit,
) {
  val cs = MaterialTheme.colorScheme
  val fr = remember { FocusRequester() }
  var tf by
    remember(d.suggested) {
      mutableStateOf(TextFieldValue(d.suggested, TextRange(0, d.suggested.length)))
    }
  var format by remember(d.initialFormat) { mutableStateOf(d.initialFormat) }
  var showAdvanced by remember { mutableStateOf(false) }
  var level by remember { mutableStateOf(ZipCompressionLevel.Normal) }
  var password by remember { mutableStateOf("") }
  var confirmPassword by remember { mutableStateOf("") }
  var showPassword by remember { mutableStateOf(false) }
  var encryptFileNames by remember { mutableStateOf(true) }
  var excludeHidden by remember { mutableStateOf(false) }

  val supportsPassword = format.supportsPassword
  val passwordMismatch = supportsPassword && password.isNotEmpty() && confirmPassword != password
  val canConfirm = tf.text.isNotBlank() && !passwordMismatch
  val submit = {
    if (canConfirm) {
      onConfirm(
        tf.text,
        ZipCompressOptions(
          level = level,
          password = if (supportsPassword) password.ifEmpty { null } else null,
          excludeHidden = excludeHidden,
          format = format,
          encryptFileNames = format == ArchiveFormat.SEVEN_Z && encryptFileNames,
        ),
      )
    }
  }

  val levelLabel: @Composable (ZipCompressionLevel) -> String = { l ->
    when (l) {
      ZipCompressionLevel.None -> stringResource(R.string.compress_level_none)
      ZipCompressionLevel.Fast -> stringResource(R.string.compress_level_fast)
      ZipCompressionLevel.Normal -> stringResource(R.string.compress_level_normal)
      ZipCompressionLevel.Maximum -> stringResource(R.string.compress_level_maximum)
    }
  }

  val summaryParts = buildList {
    if (level != ZipCompressionLevel.Normal) add(levelLabel(level))
    if (supportsPassword && password.isNotEmpty()) add("AES-256")
    if (excludeHidden) add(stringResource(R.string.compress_exclude_hidden_label))
  }

  val dialogTitle = stringResource(R.string.compress_title_format, format.label)
  val dividerColor = cs.outlineVariant.copy(alpha = 0.65f)

  BasicAlertDialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false),
    modifier =
      Modifier.padding(horizontal = 16.dp, vertical = 16.dp).widthIn(max = 520.dp).fillMaxWidth(),
  ) {
    Surface(
      shape = AlertDialogDefaults.shape,
      color = AlertDialogDefaults.containerColor,
      tonalElevation = AlertDialogDefaults.TonalElevation,
      modifier = Modifier.fillMaxWidth(),
    ) {
      DisableDialogAutofill()
      DialogSecureFlag(enabled = supportsPassword && (password.isNotEmpty() || showPassword))
      LaunchedEffect(Unit) { fr.requestFocus() }
      val compressScroll = rememberScrollState()
      Column(
        Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 16.dp),
      ) {
        Text(
          text = dialogTitle,
          style = MaterialTheme.typography.headlineSmall,
          color = AlertDialogDefaults.titleContentColor,
          modifier = Modifier.padding(horizontal = 24.dp).padding(bottom = 16.dp),
        )
        CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.textContentColor) {
          Box(
            Modifier.weight(1f, fill = false)
              .fillMaxWidth()
              .heightIn(max = 520.dp)
              .drawWithContent {
                drawContent()
                val strokePx = 1.dp.toPx()
                if (compressScroll.canScrollBackward) {
                  drawLine(
                    color = dividerColor,
                    start = Offset(0f, strokePx / 2f),
                    end = Offset(size.width, strokePx / 2f),
                    strokeWidth = strokePx,
                  )
                }
                if (compressScroll.canScrollForward) {
                  val y = size.height - strokePx / 2f
                  drawLine(
                    color = dividerColor,
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = strokePx,
                  )
                }
              },
          ) {
            Column(
              Modifier.fillMaxWidth().verticalScroll(compressScroll).padding(horizontal = 24.dp),
              verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
              OutlinedTextField(
                value = tf,
                onValueChange = { tf = it },
                modifier = Modifier.fillMaxWidth().focusRequester(fr),
                singleLine = true,
                label = { Text(stringResource(R.string.compress_archive_name_label)) },
                suffix = { Text(format.extension) },
                keyboardOptions =
                  KeyboardOptions(imeAction = if (showAdvanced) ImeAction.Next else ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
              )

              Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                  stringResource(R.string.compress_format_label),
                  style = MaterialTheme.typography.labelMedium,
                  color = cs.onSurfaceVariant,
                )
                FlowRow(
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
                  verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                  ArchiveFormat.entries.forEach { candidate ->
                    FilterChip(
                      selected = candidate == format,
                      onClick = { format = candidate },
                      elevation = null,
                      label = { Text(candidate.label, maxLines = 1, softWrap = false) },
                    )
                  }
                }
              }

              Row(
                modifier =
                  Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button) { showAdvanced = !showAdvanced }
                    .focusRing(RoundedCornerShape(10.dp))
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                Icon(Icons.Outlined.Tune, null, Modifier.size(18.dp), tint = cs.primary)
                Column(Modifier.weight(1f)) {
                  Text(
                    stringResource(R.string.compress_advanced_options),
                    style = MaterialTheme.typography.labelLarge,
                    color = cs.primary,
                  )
                  if (!showAdvanced && summaryParts.isNotEmpty()) {
                    Text(
                      summaryParts.joinToString(" · "),
                      style = MaterialTheme.typography.bodySmall,
                      color = cs.onSurfaceVariant,
                      maxLines = 1,
                      overflow = TextOverflow.Ellipsis,
                    )
                  }
                }
                Icon(
                  if (showAdvanced) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                  contentDescription =
                    stringResource(
                      if (showAdvanced) R.string.action_collapse else R.string.action_expand,
                    ),
                  modifier = Modifier.size(20.dp),
                  tint = cs.onSurfaceVariant,
                )
              }

              if (showAdvanced) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                  Text(
                    stringResource(R.string.compress_level_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.onSurfaceVariant,
                  )
                  FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                  ) {
                    ZipCompressionLevel.entries.forEach { candidate ->
                      FilterChip(
                        selected = candidate == level,
                        onClick = { level = candidate },
                        // Material 3's default FilterChip elevation applies 1.dp shadowElevation on
                        // hover
                        // even for transparent unselected chips, causing HWUI's opaque-occluder
                        // shadow
                        // cutout to show a white inner rectangle surrounded by gray edges.
                        elevation = null,
                        label = {
                          Text(
                            levelLabel(candidate),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                          )
                        },
                      )
                    }
                  }

                  if (supportsPassword) {
                    val togglePwLabel =
                      stringResource(
                        if (showPassword) R.string.action_hide_password
                        else R.string.action_show_password,
                      )
                    val visTransform =
                      if (showPassword) VisualTransformation.None
                      else PasswordVisualTransformation()
                    val passwordTooLongFor7Zip =
                      format == ArchiveFormat.ZIP && password.toByteArray(Charsets.UTF_8).size > 99
                    OutlinedTextField(
                      value = password,
                      onValueChange = {
                        password = it
                        if (it.isEmpty()) confirmPassword = ""
                      },
                      modifier =
                        Modifier.fillMaxWidth().semantics {
                          contentDataType = ContentDataType.None
                          isSensitiveData = true
                        },
                      singleLine = true,
                      label = { Text(stringResource(R.string.compress_password_optional_label)) },
                      visualTransformation = visTransform,
                      trailingIcon = {
                        ActionTooltip(togglePwLabel) {
                          IconButton(
                            onClick = { showPassword = !showPassword },
                            modifier = Modifier.size(48.dp).focusRing(CircleShape),
                          ) {
                            Icon(
                              if (showPassword) Icons.Outlined.VisibilityOff
                              else Icons.Outlined.Visibility,
                              contentDescription = togglePwLabel,
                              modifier = Modifier.size(20.dp),
                            )
                          }
                        }
                      },
                      supportingText = {
                        Text(
                          stringResource(
                            when {
                              password.isEmpty() -> R.string.compress_password_hint
                              format == ArchiveFormat.SEVEN_Z && encryptFileNames ->
                                R.string.compress_password_7z_encrypted_note
                              passwordTooLongFor7Zip -> R.string.compress_password_7zip_note
                              else -> R.string.compress_password_aes_note
                            },
                          ),
                        )
                      },
                      keyboardOptions =
                        KeyboardOptions(
                          autoCorrectEnabled = false,
                          keyboardType = KeyboardType.Password,
                          imeAction = if (password.isNotEmpty()) ImeAction.Next else ImeAction.Done,
                        ),
                      keyboardActions = KeyboardActions(onDone = { submit() }),
                    )

                    if (password.isNotEmpty()) {
                      OutlinedTextField(
                        value = confirmPassword,
                        onValueChange = { confirmPassword = it },
                        modifier =
                          Modifier.fillMaxWidth().semantics {
                            contentDataType = ContentDataType.None
                            isSensitiveData = true
                          },
                        singleLine = true,
                        label = { Text(stringResource(R.string.compress_password_confirm_label)) },
                        visualTransformation = visTransform,
                        isError = confirmPassword.isNotEmpty() && passwordMismatch,
                        supportingText =
                          if (confirmPassword.isNotEmpty() && passwordMismatch) {
                            { Text(stringResource(R.string.compress_password_mismatch)) }
                          } else null,
                        keyboardOptions =
                          KeyboardOptions(
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Done,
                          ),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                      )
                      if (format == ArchiveFormat.SEVEN_Z) {
                        Row(
                          modifier =
                            Modifier.fillMaxWidth()
                              .heightIn(min = 48.dp)
                              .clip(RoundedCornerShape(10.dp))
                              .toggleable(
                                value = encryptFileNames,
                                role = Role.Checkbox,
                                onValueChange = { encryptFileNames = it },
                              )
                              .focusRing(RoundedCornerShape(10.dp))
                              .padding(horizontal = 4.dp, vertical = 4.dp),
                          verticalAlignment = Alignment.CenterVertically,
                          horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                          Checkbox(checked = encryptFileNames, onCheckedChange = null)
                          Column(Modifier.weight(1f)) {
                            Text(
                              stringResource(R.string.compress_encrypt_filenames_label),
                              style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                              stringResource(R.string.compress_encrypt_filenames_desc),
                              style = MaterialTheme.typography.bodySmall,
                              color = cs.onSurfaceVariant,
                            )
                          }
                        }
                      }
                    }
                  } else {
                    Text(
                      stringResource(R.string.compress_format_no_password_note, format.label),
                      style = MaterialTheme.typography.bodySmall,
                      color = cs.onSurfaceVariant,
                    )
                  }

                  Row(
                    modifier =
                      Modifier.fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .toggleable(
                          value = excludeHidden,
                          role = Role.Checkbox,
                          onValueChange = { excludeHidden = it },
                        )
                        .focusRing(RoundedCornerShape(10.dp))
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                  ) {
                    Checkbox(checked = excludeHidden, onCheckedChange = null)
                    Column(Modifier.weight(1f)) {
                      Text(
                        stringResource(R.string.compress_exclude_hidden_label),
                        style = MaterialTheme.typography.bodyMedium,
                      )
                      Text(
                        stringResource(R.string.compress_exclude_hidden_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                      )
                    }
                  }
                }
              }
            }
            VerticalScrollbar(
              compressScroll,
              Modifier.align(Alignment.TopEnd).padding(end = 4.dp),
              tag = "compressDialog",
            )
          }
        }
        Row(
          Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(top = 16.dp),
          horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
          TextButton(onClick = onDismiss) {
            Text(stringResource(R.string.action_cancel))
          }
          TextButton(onClick = submit, enabled = canConfirm) {
            Text(stringResource(R.string.action_compress))
          }
        }
      }
    }
  }
}

@Composable
private fun ZipPasswordDialog(
  d: Dialog.ZipPassword,
  onDismiss: () -> Unit,
  onSubmit: (String) -> Unit,
) {
  val cs = MaterialTheme.colorScheme
  val fr = remember { FocusRequester() }
  var password by remember(d.archivePath, d.targetInnerPath) { mutableStateOf("") }
  var showPassword by remember(d.archivePath, d.targetInnerPath) { mutableStateOf(false) }

  val submit = {
    if (password.isNotEmpty() && !d.verifying) onSubmit(password)
  }

  AlertDialog(
    onDismissRequest = onDismiss,
    // Disable platform WRAP_CONTENT width to avoid Android's two-pass measureHierarchy loop
    // oscillating CoreTextField's layoutResult on narrow portrait viewports (e.g. 360dp).
    properties =
      DialogProperties(
        securePolicy = SecureFlagPolicy.SecureOn,
        usePlatformDefaultWidth = false,
      ),
    modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 460.dp).fillMaxWidth(),
    icon = { Icon(Icons.Outlined.Lock, null, Modifier.size(28.dp), tint = cs.primary) },
    title = { Text(stringResource(R.string.dialog_zip_password_title)) },
    text = {
      DisableDialogAutofill()
      LaunchedEffect(d.archivePath, d.targetInnerPath, d.error) { fr.requestFocus() }
      val pwScroll = rememberScrollState()
      Box(Modifier.fillMaxWidth()) {
        Column(
          Modifier.fillMaxWidth().verticalScroll(pwScroll),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Text(
            stringResource(R.string.dialog_zip_password_message, d.archiveName),
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurface,
          )
          if (!d.targetInnerPath.isNullOrEmpty()) {
            Text(
              stringResource(R.string.dialog_zip_password_entry, d.targetInnerPath),
              style = MaterialTheme.typography.bodySmall,
              color = cs.onSurfaceVariant,
            )
          }
          val togglePwLabel =
            stringResource(
              if (showPassword) R.string.action_hide_password else R.string.action_show_password,
            )
          OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            modifier =
              Modifier.fillMaxWidth().focusRequester(fr).semantics {
                contentDataType = ContentDataType.None
                isSensitiveData = true
              },
            singleLine = true,
            enabled = !d.verifying,
            label = { Text(stringResource(R.string.dialog_password_label)) },
            visualTransformation =
              if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
            isError = d.error != null,
            supportingText = {
              Text(d.error ?: stringResource(R.string.dialog_zip_password_session_note))
            },
            trailingIcon = {
              ActionTooltip(togglePwLabel) {
                IconButton(
                  onClick = { showPassword = !showPassword },
                  modifier = Modifier.size(48.dp).focusRing(CircleShape),
                ) {
                  Icon(
                    if (showPassword) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                    contentDescription = togglePwLabel,
                    modifier = Modifier.size(20.dp),
                  )
                }
              }
            },
            keyboardOptions =
              KeyboardOptions(
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
              ),
            keyboardActions = KeyboardActions(onDone = { submit() }),
          )
        }
        VerticalScrollbar(pwScroll, Modifier.align(Alignment.CenterEnd), tag = "zipPasswordDialog")
      }
    },
    confirmButton = {
      TextButton(onClick = submit, enabled = password.isNotEmpty() && !d.verifying) {
        Text(stringResource(R.string.action_unlock))
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}

/**
 * Opts this dialog's isolated window out of Android Autofill (preventing autofill popups and "Save
 * password?" offers) while keeping standard clipboard copy/paste fully intact.
 */
@Composable
private fun DisableDialogAutofill() {
  val view = LocalView.current
  val autofillManager = LocalAutofillManager.current
  SideEffect {
    view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    view.rootView?.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
  }
  DisposableEffect(view, autofillManager) {
    view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    view.rootView?.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    autofillManager?.cancel()
    onDispose {
      autofillManager?.cancel()
    }
  }
}

/**
 * Toggles [WindowManager.LayoutParams.FLAG_SECURE] directly on this dialog's [android.view.Window]
 * without mutating [DialogProperties.securePolicy], avoiding dialog window recreation or IME
 * interruption while the user types a password.
 */
@Composable
private fun DialogSecureFlag(enabled: Boolean) {
  val view = LocalView.current
  LaunchedEffect(view, enabled) {
    val window = (view.parent as? DialogWindowProvider)?.window ?: return@LaunchedEffect
    if (enabled) {
      window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    } else {
      window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
  }
  DisposableEffect(view) {
    onDispose {
      val window = (view.parent as? DialogWindowProvider)?.window
      window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
  }
}

/** Asks before a root operation, naming every item by its full path. */
@Composable
private fun RootConfirmDialog(
  title: String,
  message: String,
  paths: List<String>,
  action: String,
  onDismiss: () -> Unit,
  onConfirm: () -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(message)
        LazyColumn(Modifier.heightIn(max = 240.dp)) {
          items(paths) { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
      }
    },
    confirmButton = { TextButton(onConfirm) { Text(action) } },
    dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.action_cancel)) } },
  )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PropertiesDialog(
  d: Dialog.Properties,
  s: AppState,
  onDismiss: () -> Unit,
  onCopy: (text: String, what: String) -> Unit,
) {
  val e = d.entries
  val locale = activeLocale()
  val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
  BasicAlertDialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false),
    modifier =
      Modifier.padding(horizontal = 16.dp, vertical = 16.dp).widthIn(max = 560.dp).fillMaxWidth(),
  ) {
    Surface(
      shape = AlertDialogDefaults.shape,
      color = AlertDialogDefaults.containerColor,
      tonalElevation = AlertDialogDefaults.TonalElevation,
      modifier = Modifier.fillMaxWidth(),
    ) {
      val fontScale = LocalDensity.current.fontScale
      val propScroll = rememberScrollState()
      Column(
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 6.dp),
      ) {
        Text(
          text =
            if (e.size == 1) e[0].name else icuStringResource(R.string.item_count_plural, e.size),
          style = MaterialTheme.typography.headlineSmall,
          color = AlertDialogDefaults.titleContentColor,
          modifier = Modifier.padding(bottom = 12.dp),
        )
        CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.textContentColor) {
          BoxWithConstraints(
            Modifier.weight(1f, fill = false)
              .fillMaxWidth()
              .heightIn(max = 560.dp)
              .drawWithContent {
                drawContent()
                val strokePx = 1.dp.toPx()
                if (propScroll.canScrollBackward) {
                  drawLine(
                    color = dividerColor,
                    start = Offset(0f, strokePx / 2f),
                    end = Offset(size.width, strokePx / 2f),
                    strokeWidth = strokePx,
                  )
                }
                if (propScroll.canScrollForward) {
                  val y = size.height - strokePx / 2f
                  drawLine(
                    color = dividerColor,
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = strokePx,
                  )
                }
              },
          ) {
            val stacked = shouldStackPropertiesRows(maxWidth.value, fontScale)
            CompositionLocalProvider(LocalPropertiesStacked provides stacked) {
              Column(
                Modifier.fillMaxWidth().verticalScroll(propScroll).padding(bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
              ) {
                if (d.root)
                  Text(
                    stringResource(R.string.root_properties_limited),
                    style = MaterialTheme.typography.bodySmall,
                  )
                if (e.size == 1) {
                  Row2(stringResource(R.string.properties_name_label), e[0].name)
                  Row2(stringResource(R.string.properties_kind_label), e[0].localizedTypeLabel())
                  Row2(
                    stringResource(R.string.properties_modified_label),
                    formatDateFull(e[0].modified, locale),
                  )
                }
                Row2(
                  stringResource(R.string.properties_size_label),
                  d.bytes?.let { rawBytes ->
                    val safeBytes = rawBytes.coerceAtLeast(0L)
                    "${formatLocalizedSize(safeBytes)} (${icuStringResource(R.string.byte_count_plural, safeBytes)})"
                  } ?: stringResource(R.string.properties_calculating),
                )
                d.items?.let {
                  if (e.size > 1 || e[0].isDir)
                    Row2(
                      stringResource(R.string.properties_files_label),
                      formatLocalizedNumber(it.toLong(), locale),
                    )
                }
                if (e.size > 1)
                  Row2(
                    stringResource(R.string.properties_contains_label),
                    stringResource(
                      R.string.properties_contains_format,
                      icuStringResource(R.string.folder_count_plural, e.count { it.isDir }),
                      icuStringResource(R.string.file_count_plural, e.count { !it.isDir }),
                    ),
                  )
                d.space?.let { sp ->
                  Row2(
                    stringResource(R.string.properties_volume_label),
                    stringResource(
                      R.string.properties_volume_free_of_total,
                      formatLocalizedSize(sp.free),
                      formatLocalizedSize(sp.total),
                    ),
                  )
                }
                if (e.size == 1) {
                  val shownPath =
                    if (FsPath.isDoc(e[0].path) || FsPath.isPhone(e[0].path))
                      s.displayPath(e[0].path, "/")
                    else e[0].path
                  val pathLabel = stringResource(R.string.properties_path_label)
                  Row2(pathLabel, shownPath, mono = true) { onCopy(shownPath, pathLabel) }
                }
                d.posix?.let { p ->
                  PropertiesSectionHeader(stringResource(R.string.properties_posix_section))
                  Row2(
                    stringResource(R.string.properties_permissions_label),
                    "${FileInfo.posixString(p.mode)}  (${FileInfo.octal(p.mode)})",
                    mono = true,
                  )
                  Row2(
                    stringResource(R.string.properties_inode_label),
                    p.inode.toString(),
                    mono = true,
                  )
                  Row2(
                    stringResource(R.string.properties_links_label),
                    p.links.toString(),
                    mono = true,
                  )
                  Row2(
                    stringResource(R.string.properties_owner_label),
                    "uid ${p.uid}  •  gid ${p.gid}",
                    mono = true,
                  )
                }
                if (d.mediaLoading || d.mediaInfo != null || d.mediaError != null) {
                  MediaPropertiesSection(d.mediaInfo, d.mediaLoading, d.mediaError, onCopy)
                }
                if (d.imageLoading || d.imageInfo != null || d.imageError != null) {
                  ImagePropertiesSection(d.imageInfo, d.imageLoading, d.imageError, onCopy)
                }
                if (d.apkLoading || d.apkInfo != null || d.apkError != null) {
                  ApkPropertiesSection(d.apkInfo, d.apkLoading, d.apkError, onCopy)
                }
                if (d.checksums != null || d.hashProgress != null) {
                  PropertiesSectionHeader(stringResource(R.string.properties_checksums_section))
                  d.hashProgress?.let {
                    Text(
                      it,
                      style = MaterialTheme.typography.bodyMedium,
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                  }
                  d.checksums?.let { c ->
                    Row2("SHA-256", c.sha256, mono = true) { onCopy(c.sha256, "SHA-256") }
                    Row2("CRC32", c.crc32, mono = true) { onCopy(c.crc32, "CRC32") }
                  }
                }
              }
              VerticalScrollbar(
                propScroll,
                Modifier.align(Alignment.TopEnd),
                tag = "propertiesDialog",
              )
            }
          }
        }
        Row(
          Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.End,
        ) {
          TextButton(onClick = onDismiss) {
            Text(stringResource(R.string.action_close))
          }
        }
      }
    }
  }
}

@Composable
private fun PropertiesSectionHeader(
  title: String,
  copyDescription: String? = null,
  onCopy: (() -> Unit)? = null,
) {
  Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
    androidx.compose.material3.HorizontalDivider(
      color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
    )
    if (onCopy != null && copyDescription != null) {
      Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          title,
          Modifier.semantics { heading() },
          style = MaterialTheme.typography.labelLarge,
          color = MaterialTheme.colorScheme.primary,
        )
        ActionTooltip(copyDescription) {
          IconButton(
            onClick = onCopy,
            modifier =
              Modifier.size(48.dp).focusRing(androidx.compose.foundation.shape.CircleShape),
          ) {
            Icon(Icons.Outlined.ContentCopy, copyDescription, Modifier.size(16.dp))
          }
        }
      }
    } else {
      Text(
        title,
        Modifier.padding(top = 12.dp, bottom = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
      )
    }
  }
}

@Composable
private fun MediaPropertiesSection(
  info: MediaInfo?,
  loading: Boolean,
  error: String?,
  onCopy: (text: String, what: String) -> Unit,
) {
  val sectionTitle = stringResource(R.string.properties_media_section)
  PropertiesSectionHeader(
    title = sectionTitle,
    copyDescription = if (info != null) stringResource(R.string.properties_media_copy) else null,
    onCopy =
      if (info != null) {
        { onCopy(MediaFormatters.formatSummary(info), sectionTitle) }
      } else {
        null
      },
  )
  if (loading) {
    Text(
      stringResource(R.string.properties_media_inspecting),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    return
  }
  if (error != null) {
    Text(
      error,
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    return
  }
  if (info == null) return

  info.container?.let { Row2(stringResource(R.string.properties_media_container_label), it) }
  info.durationUs?.let {
    Row2(
      stringResource(R.string.properties_media_duration_label),
      MediaFormatters.formatDuration(it),
      mono = true,
    )
  }
  info.overallBitrateBps?.let {
    Row2(
      stringResource(R.string.properties_media_bitrate_label),
      MediaFormatters.formatBitrate(it),
      mono = true,
    )
  }

  val videoHeading = stringResource(R.string.properties_media_video_heading)
  info.videoTracks.forEachIndexed { idx, v ->
    val sub = if (info.videoTracks.size > 1) "$videoHeading #${idx + 1}" else videoHeading
    Text(
      sub,
      Modifier.padding(top = 4.dp),
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row2(
      stringResource(R.string.properties_media_codec_label),
      MediaFormatters.formatCodec(v.codec, v.codecProfile),
      mono = true,
    )
    if (v.width != null && v.height != null) {
      Row2(
        stringResource(R.string.properties_media_resolution_label),
        MediaFormatters.formatResolution(v.width, v.height, v.rotationDegrees, v.pixelAspectRatio),
        mono = true,
      )
    }
    v.frameRate?.let {
      Row2(
        stringResource(R.string.properties_media_framerate_label),
        MediaFormatters.formatFrameRate(it),
        mono = true,
      )
    }
    v.bitrateBps?.let {
      Row2(
        stringResource(R.string.properties_media_bitrate_label),
        MediaFormatters.formatBitrate(it),
        mono = true,
      )
    }
    MediaFormatters.formatColorSummary(v)?.let {
      Row2(stringResource(R.string.properties_media_color_label), it)
    }
  }

  val audioHeading = stringResource(R.string.properties_media_audio_heading)
  info.audioTracks.forEachIndexed { idx, a ->
    val sub = if (info.audioTracks.size > 1) "$audioHeading #${idx + 1}" else audioHeading
    Text(
      sub,
      Modifier.padding(top = 4.dp),
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row2(
      stringResource(R.string.properties_media_codec_label),
      MediaFormatters.formatCodec(a.codec, a.codecProfile),
      mono = true,
    )
    a.channelCount?.let {
      Row2(
        stringResource(R.string.properties_media_channels_label),
        MediaFormatters.formatChannels(it),
      )
    }
    a.sampleRateHz?.let {
      Row2(
        stringResource(R.string.properties_media_samplerate_label),
        MediaFormatters.formatSampleRate(it),
        mono = true,
      )
    }
    a.bitDepth?.let {
      Row2(
        stringResource(R.string.properties_media_bitdepth_label),
        stringResource(R.string.properties_media_bit_depth_fmt, it),
        mono = true,
      )
    }
    a.bitrateBps?.let {
      Row2(
        stringResource(R.string.properties_media_bitrate_label),
        MediaFormatters.formatBitrate(it),
        mono = true,
      )
    }
    a.language?.let { Row2(stringResource(R.string.properties_media_language_label), it) }
  }

  if (info.subtitleTracks.isNotEmpty()) {
    val subs =
      info.subtitleTracks.joinToString(", ") { s ->
        val name = listOfNotNull(s.language, s.label).firstOrNull()
        if (name != null) "$name (${s.codec})" else s.codec
      }
    Row2(stringResource(R.string.properties_media_subtitles_label), subs)
  }

  info.tags?.let { t ->
    Text(
      stringResource(R.string.properties_media_tags_heading),
      Modifier.padding(top = 4.dp),
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    t.title?.let { Row2(stringResource(R.string.properties_media_title_label), it) }
    t.artist?.let { Row2(stringResource(R.string.properties_media_artist_label), it) }
    t.album?.let { Row2(stringResource(R.string.properties_media_album_label), it) }
    t.year?.let { Row2(stringResource(R.string.properties_media_year_label), it, mono = true) }
    t.genre?.let { Row2(stringResource(R.string.properties_media_genre_label), it) }
    t.encoder?.let {
      Row2(stringResource(R.string.properties_media_encoder_label), it, mono = true)
    }
  }
}

@Composable
private fun ImagePropertiesSection(
  info: ImageInfo?,
  loading: Boolean,
  error: String?,
  onCopy: (text: String, what: String) -> Unit,
) {
  val sectionTitle = stringResource(R.string.properties_image_section)
  PropertiesSectionHeader(
    title = sectionTitle,
    copyDescription = if (info != null) stringResource(R.string.properties_image_copy) else null,
    onCopy =
      if (info != null) {
        { onCopy(ImageFormatters.formatSummary(info), sectionTitle) }
      } else {
        null
      },
  )
  if (loading) {
    Text(
      stringResource(R.string.properties_image_inspecting),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    return
  }
  if (error != null) {
    Text(
      error,
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    return
  }
  if (info == null) return

  if (info.width != null && info.height != null) {
    Row2(
      stringResource(R.string.properties_image_dimensions_label),
      ImageFormatters.formatDimensions(info.width, info.height),
      mono = true,
    )
  }
  info.orientation?.let { Row2(stringResource(R.string.properties_image_orientation_label), it) }
  info.colorSpace?.let { Row2(stringResource(R.string.properties_image_colorspace_label), it) }
  info.dateTaken?.let {
    Row2(stringResource(R.string.properties_image_date_taken_label), it, mono = true)
  }
  info.camera?.let { Row2(stringResource(R.string.properties_image_camera_label), it) }
  info.lens?.let { Row2(stringResource(R.string.properties_image_lens_label), it) }
  info.software?.let { Row2(stringResource(R.string.properties_image_software_label), it) }
  info.aperture?.let {
    Row2(stringResource(R.string.properties_image_aperture_label), it, mono = true)
  }
  info.shutterSpeed?.let {
    Row2(stringResource(R.string.properties_image_shutter_label), it, mono = true)
  }
  info.iso?.let { Row2(stringResource(R.string.properties_image_iso_label), it, mono = true) }
  info.focalLength?.let {
    Row2(stringResource(R.string.properties_image_focal_label), it, mono = true)
  }
  info.exposureBias?.let {
    Row2(stringResource(R.string.properties_image_exposure_bias_label), it, mono = true)
  }
  info.exposureProgram?.let {
    Row2(stringResource(R.string.properties_image_exposure_program_label), it)
  }
  info.meteringMode?.let { Row2(stringResource(R.string.properties_image_metering_label), it) }
  info.flash?.let { Row2(stringResource(R.string.properties_image_flash_label), it) }
  info.whiteBalance?.let { Row2(stringResource(R.string.properties_image_white_balance_label), it) }
  info.location?.let { loc ->
    val label = stringResource(R.string.properties_image_location_label)
    Row2(label, loc, mono = true) { onCopy(loc, label) }
  }
  info.altitude?.let {
    Row2(stringResource(R.string.properties_image_altitude_label), it, mono = true)
  }
  info.artist?.let { Row2(stringResource(R.string.properties_image_artist_label), it) }
  info.copyright?.let { Row2(stringResource(R.string.properties_image_copyright_label), it) }
  info.description?.let { Row2(stringResource(R.string.properties_image_description_label), it) }
}

@Composable
private fun ApkPropertiesSection(
  info: ApkInfo?,
  loading: Boolean,
  error: String?,
  onCopy: (text: String, what: String) -> Unit,
) {
  val sectionTitle = stringResource(R.string.properties_apk_section)
  PropertiesSectionHeader(
    title = sectionTitle,
    copyDescription = if (info != null) stringResource(R.string.properties_apk_copy) else null,
    onCopy =
      if (info != null) {
        { onCopy(ApkFormatters.formatSummary(info), sectionTitle) }
      } else {
        null
      },
  )
  if (loading) {
    Text(
      stringResource(R.string.properties_apk_inspecting),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    return
  }
  if (error != null) {
    Text(
      error,
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    return
  }
  if (info == null) return

  info.appName?.let { Row2(stringResource(R.string.properties_apk_app_label), it) }
  ApkFormatters.formatVersion(info.versionName, info.versionCode)?.let {
    Row2(stringResource(R.string.properties_apk_version_label), it, mono = true)
  }
  ApkFormatters.formatSdk(info.targetSdk)?.let {
    Row2(stringResource(R.string.properties_apk_target_sdk_label), it, mono = true)
  }
  ApkFormatters.formatSdk(info.minSdk)?.let {
    Row2(stringResource(R.string.properties_apk_min_sdk_label), it, mono = true)
  }
  ApkFormatters.formatAbis(info.supportedAbis, info.zipInspected, info.zipTruncated)?.let {
    Row2(stringResource(R.string.properties_apk_abis_label), it, mono = true)
  }
  if (info.signatureStatus == ApkSignatureStatus.LegacyV1JarOnly) {
    Row2(
      stringResource(R.string.properties_apk_signature_label),
      stringResource(R.string.properties_apk_legacy_v1),
    )
  } else if (
    info.certificates.isEmpty() && info.signatureStatus == ApkSignatureStatus.UnsignedOrUnverified
  ) {
    Row2(
      stringResource(R.string.properties_apk_signature_label),
      stringResource(R.string.properties_apk_unsigned),
    )
  }
  info.packageName?.let { pkg ->
    val label = stringResource(R.string.properties_apk_package_label)
    Row2(label, pkg, mono = true) { onCopy(pkg, label) }
  }
  if (info.certificates.isNotEmpty()) {
    val multiCert = info.certificates.size > 1
    info.certificates.forEachIndexed { idx, cert ->
      val certLabel =
        if (multiCert) {
          stringResource(R.string.properties_apk_cert_sha256_indexed_label, idx + 1)
        } else {
          stringResource(R.string.properties_apk_cert_sha256_label)
        }
      Row2(certLabel, cert.sha256Fingerprint, mono = true) {
        onCopy(cert.sha256Fingerprint, certLabel)
      }
      cert.subject?.let { subj ->
        val signerLabel =
          if (multiCert) {
            stringResource(R.string.properties_apk_signer_indexed_label, idx + 1)
          } else {
            stringResource(R.string.properties_apk_signer_label)
          }
        Row2(signerLabel, subj, mono = true) { onCopy(subj, signerLabel) }
      }
    }
  }
}

@Composable
private fun Row2(
  label: String,
  value: String,
  mono: Boolean = false,
  onCopy: (() -> Unit)? = null,
) {
  if (onCopy != null) {
    Column(
      Modifier.fillMaxWidth().padding(vertical = 2.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Text(
        label,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelMedium,
      )
      Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Row(
          Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          androidx.compose.foundation.text.selection.SelectionContainer(
            Modifier.weight(1f).padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
          ) {
            Text(
              value,
              style = propertiesValueTextStyle(MaterialTheme.typography.bodySmall, mono),
              color = MaterialTheme.colorScheme.onSurface,
            )
          }
          val copyLabel = stringResource(R.string.properties_copy_field, label)
          ActionTooltip(copyLabel) {
            IconButton(
              onClick = onCopy,
              modifier =
                Modifier.size(48.dp).focusRing(androidx.compose.foundation.shape.CircleShape),
            ) {
              Icon(Icons.Outlined.ContentCopy, copyLabel, Modifier.size(16.dp))
            }
          }
        }
      }
    }
    return
  }
  val valueStyle = propertiesValueTextStyle(MaterialTheme.typography.bodyMedium, mono)
  if (LocalPropertiesStacked.current) {
    Column(
      Modifier.fillMaxWidth().padding(vertical = 2.dp),
      verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
      Text(
        label,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelMedium,
      )
      androidx.compose.foundation.text.selection.SelectionContainer(Modifier.fillMaxWidth()) {
        Text(value, style = valueStyle)
      }
    }
    return
  }
  Row(
    Modifier.fillMaxWidth().padding(vertical = 2.dp),
    verticalAlignment = Alignment.Top,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Text(
      label,
      Modifier.width(PROPERTIES_LABEL_WIDTH),
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      style = MaterialTheme.typography.bodyMedium,
    )
    androidx.compose.foundation.text.selection.SelectionContainer(Modifier.weight(1f)) {
      Text(value, style = valueStyle)
    }
  }
}

@Composable
private fun SmbDialog(
  title: String,
  hint: String,
  address0: String,
  user0: String,
  domain0: String,
  askAddress: Boolean,
  confirm: String,
  onDismiss: () -> Unit,
  askDomain: Boolean = true,
  allowLegacy0: Boolean = false,
  onConfirm:
    (
      address: String,
      user: String,
      password: String,
      domain: String,
      remember: Boolean,
      allowLegacy: Boolean,
      guest: Boolean,
    ) -> Unit,
) {
  var address by remember { mutableStateOf(address0) }
  var user by remember { mutableStateOf(user0) }
  var pass by remember { mutableStateOf("") }
  var domain by remember { mutableStateOf(domain0) }
  var rememberPw by remember { mutableStateOf(true) }
  var allowLegacy by remember { mutableStateOf(askDomain && allowLegacy0) }
  var guest by remember { mutableStateOf(false) }
  val fr = remember { FocusRequester() }
  LaunchedEffect(Unit) { fr.requestFocus() }
  val canConfirm =
    (!askAddress || address.isNotBlank()) && (!askDomain || guest || user.isNotBlank())
  val go = {
    if (canConfirm) onConfirm(address, user, pass, domain, rememberPw, allowLegacy, guest)
  }
  AlertDialog(
    onDismissRequest = onDismiss,
    properties =
      DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn),
    modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 560.dp).fillMaxWidth(),
    title = { Text(title) },
    text = {
      Column(
        Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Text(
          hint,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (askAddress)
          OutlinedTextField(
            address,
            { address = it },
            Modifier.fillMaxWidth().focusRequester(fr),
            singleLine = true,
            label = { Text(stringResource(R.string.dialog_server_address_label)) },
            placeholder = { Text("smb://server/share") },
            keyboardOptions =
              KeyboardOptions(
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Next,
              ),
          )
        if (askDomain) {
          Row(
            Modifier.fillMaxWidth()
              .heightIn(min = 48.dp)
              .toggleable(
                value = allowLegacy,
                role = androidx.compose.ui.semantics.Role.Switch,
                onValueChange = {
                  allowLegacy = it
                  if (!it) guest = false
                },
              )
              .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            androidx.compose.material3.Switch(allowLegacy, onCheckedChange = null)
            Text(
              stringResource(R.string.connect_allow_legacy_smb_label),
              Modifier.padding(start = 8.dp),
              style = MaterialTheme.typography.bodyMedium,
            )
          }
          if (allowLegacy) {
            Text(
              stringResource(R.string.connect_legacy_smb_warning),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.error,
            )
            Row(
              Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(
                  value = guest,
                  role = androidx.compose.ui.semantics.Role.Switch,
                  onValueChange = { guest = it },
                )
                .padding(vertical = 2.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              androidx.compose.material3.Switch(guest, onCheckedChange = null)
              Text(
                stringResource(R.string.connect_guest_label),
                Modifier.padding(start = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
              )
            }
          }
        }
        OutlinedTextField(
          user,
          { user = it },
          Modifier.fillMaxWidth()
            .then(if (!askAddress) Modifier.focusRequester(fr) else Modifier)
            .semantics {
              isSensitiveData = true
              contentType = ContentType.Username
            },
          enabled = !guest,
          singleLine = true,
          label = {
            Text(
              stringResource(
                if (askDomain) R.string.connect_username_label
                else R.string.dialog_username_guest_label,
              ),
            )
          },
          keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
          pass,
          { pass = it },
          Modifier.fillMaxWidth().semantics {
            isSensitiveData = true
            contentType = ContentType.Password
          },
          enabled = !guest,
          singleLine = true,
          label = { Text(stringResource(R.string.dialog_password_label)) },
          visualTransformation = PasswordVisualTransformation(),
          keyboardOptions =
            KeyboardOptions(
              autoCorrectEnabled = false,
              keyboardType = KeyboardType.Password,
              imeAction = ImeAction.Done,
            ),
          keyboardActions = KeyboardActions(onDone = { go() }),
        )
        if (askDomain)
          OutlinedTextField(
            domain,
            { domain = it },
            Modifier.fillMaxWidth(),
            enabled = !guest,
            singleLine = true,
            label = { Text(stringResource(R.string.dialog_domain_optional_label)) },
            keyboardOptions =
              KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { go() }),
          )
        Row(
          Modifier.fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(
              value = rememberPw,
              enabled = !guest,
              role = androidx.compose.ui.semantics.Role.Checkbox,
              onValueChange = { rememberPw = it },
            )
            .padding(vertical = 2.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Checkbox(rememberPw, onCheckedChange = null, enabled = !guest)
          Text(
            stringResource(R.string.dialog_remember_password),
            Modifier.padding(start = 8.dp),
            style = MaterialTheme.typography.bodyMedium,
          )
        }
      }
    },
    confirmButton = { TextButton({ go() }, enabled = canConfirm) { Text(confirm) } },
    dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.action_cancel)) } },
  )
}

@Composable
private fun shortcutGroups(): List<Pair<String, List<Pair<String, String>>>> {
  return listOf(
    stringResource(R.string.shortcut_group_tabs_windows) to
      listOf(
        stringResource(R.string.shortcut_new_tab) to "Ctrl+T",
        stringResource(R.string.shortcut_close_tab) to "Ctrl+W",
        stringResource(R.string.shortcut_row_next_prev_tab) to "Ctrl+Tab / Ctrl+Shift+Tab",
        stringResource(R.string.shortcut_row_move_tab_lr) to "Ctrl+Shift+PgUp / PgDn",
        stringResource(R.string.shortcut_go_to_tab) to "Alt+1 … Alt+9",
        stringResource(R.string.shortcut_reopen_closed_tab) to "Ctrl+Shift+T",
        stringResource(R.string.shortcut_open_folder_new_tab) to
          stringResource(R.string.shortcut_chord_open_new_tab),
        stringResource(R.string.shortcut_move_tab_new_window) to "Alt+Shift+N",
        stringResource(R.string.shortcut_command_palette) to "Ctrl+K",
        stringResource(R.string.shortcut_settings) to "Ctrl+,",
        stringResource(R.string.shortcut_new_window) to "Ctrl+N",
      ),
    stringResource(R.string.shortcut_group_navigate) to
      listOf(
        stringResource(R.string.shortcut_row_back_forward) to
          stringResource(R.string.shortcut_chord_back_forward),
        stringResource(R.string.shortcut_up_one_level) to "Alt+↑",
        stringResource(R.string.shortcut_open) to stringResource(R.string.shortcut_chord_open),
        stringResource(R.string.shortcut_quick_look) to "Space",
        stringResource(R.string.shortcut_address_bar) to
          stringResource(R.string.shortcut_chord_address_bar),
        stringResource(R.string.shortcut_autocomplete_address) to "↑↓ / Tab / → / Enter",
        stringResource(R.string.shortcut_search) to stringResource(R.string.shortcut_chord_search),
        stringResource(R.string.shortcut_refresh) to "F5 / Ctrl+R",
        stringResource(R.string.shortcut_connect_server) to "Ctrl+Shift+K",
      ),
    stringResource(R.string.shortcuts_group_quick_look) to
      listOf(
        stringResource(R.string.shortcut_row_ql_open_close) to "Space / Esc",
        stringResource(R.string.shortcut_row_ql_prev_next) to "← → ↑ ↓",
        stringResource(R.string.shortcut_row_ql_play_pause) to "K / P",
        stringResource(R.string.shortcut_row_ql_seek_10s) to
          stringResource(R.string.shortcut_chord_seek),
        stringResource(R.string.shortcut_row_ql_mute) to "M",
      ),
    stringResource(R.string.shortcut_group_select_edit) to
      listOf(
        stringResource(R.string.shortcut_row_select_all_invert_none) to
          "Ctrl+A / Ctrl+Shift+I / Ctrl+Shift+A",
        stringResource(R.string.shortcut_row_extend_selection) to
          stringResource(R.string.shortcut_chord_extend_selection),
        stringResource(R.string.shortcut_row_toggle_item) to
          stringResource(R.string.shortcut_chord_toggle_item),
        stringResource(R.string.shortcut_row_cut_copy_paste) to "Ctrl+X / Ctrl+C / Ctrl+V",
        stringResource(R.string.shortcut_row_undo_redo) to
          stringResource(R.string.shortcut_chord_undo_redo),
        stringResource(R.string.shortcut_duplicate) to "Ctrl+D",
        stringResource(R.string.shortcut_row_rename_batch) to "F2 / Ctrl+Shift+R",
        stringResource(R.string.shortcut_copy_path) to "Ctrl+Shift+C",
        stringResource(R.string.shortcut_row_delete_perm) to "Del / Shift+Del",
        stringResource(R.string.shortcut_row_new_folder_file) to "Ctrl+Shift+N / Ctrl+Shift+M",
        stringResource(R.string.shortcut_row_starred) to "Ctrl+S",
        stringResource(R.string.shortcut_properties) to "Ctrl+I / Alt+Enter",
      ),
    stringResource(R.string.shortcut_group_view) to
      listOf(
        stringResource(R.string.shortcut_row_view_modes) to "Ctrl+1 / Ctrl+2 / Ctrl+3",
        stringResource(R.string.shortcut_row_zoom_grid) to
          stringResource(R.string.shortcut_chord_zoom_grid),
        stringResource(R.string.shortcut_row_hidden_files) to "Ctrl+H",
        stringResource(R.string.shortcut_pin_folder) to "Ctrl+B",
        stringResource(R.string.menu_sidebar) to "Ctrl+\\",
        stringResource(R.string.details_pane_title) to "Alt+P",
        stringResource(R.string.shortcut_locate_in_tree) to "Alt+Shift+L",
        stringResource(R.string.shortcut_row_zoom_controls) to "Ctrl+= / Ctrl+- / Ctrl+0",
        stringResource(R.string.shortcut_row_this_help) to "F1",
      ),
    stringResource(R.string.shortcut_group_dual_pane) to
      listOf(
        stringResource(R.string.shortcut_toggle_dual_pane) to "Ctrl+4 / F3",
        stringResource(R.string.shortcut_switch_pane) to "Tab",
        stringResource(R.string.shortcut_row_copy_move_pane) to "F5 / F6",
      ),
  )
}

@Composable
private fun ShortcutsDialog(onDismiss: () -> Unit) {
  val groups = shortcutGroups()
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.shortcuts_dialog_title)) },
    properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 560.dp).fillMaxWidth(),
    text = {
      BoxWithConstraints(Modifier.fillMaxWidth()) {
        val chordMaxWidth = if (maxWidth < 460.dp) 150.dp else 230.dp
        Column(
          Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
        ) {
          groups.forEach { (group, items) ->
            Text(
              group,
              Modifier.padding(top = 10.dp, bottom = 4.dp),
              style = MaterialTheme.typography.labelLarge,
              color = MaterialTheme.colorScheme.primary,
            )
            items.forEach { (a, k) ->
              Row(
                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
              ) {
                Text(a, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text(
                  k,
                  Modifier.widthIn(max = chordMaxWidth),
                  style = MaterialTheme.typography.bodyMedium,
                  fontFamily = FontFamily.Monospace,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  textAlign = TextAlign.End,
                )
              }
            }
          }
          Text(
            stringResource(R.string.shortcuts_trackpad_heading),
            Modifier.padding(top = 10.dp, bottom = 4.dp),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
          )
          Text(
            stringResource(R.string.shortcuts_trackpad_body),
            style = MaterialTheme.typography.bodyMedium,
          )
        }
      }
    },
    confirmButton = { TextButton(onDismiss) { Text(stringResource(R.string.action_close)) } },
  )
}

private enum class RenameMode(@param:androidx.annotation.StringRes val labelRes: Int) {
  FindReplace(R.string.batch_rename_mode_find_replace),
  Affix(R.string.batch_rename_mode_affix),
  Numbered(R.string.batch_rename_mode_numbered),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BatchRenameDialog(
  d: Dialog.BatchRename,
  onDismiss: () -> Unit,
  onApply: (List<RenamePlan>) -> Unit,
) {
  val cs = MaterialTheme.colorScheme
  var mode by remember { mutableStateOf(RenameMode.FindReplace) }
  var find by remember { mutableStateOf("") }
  var replace by remember { mutableStateOf("") }
  var matchCase by remember { mutableStateOf(false) }
  var prefix by remember { mutableStateOf("") }
  var suffix by remember { mutableStateOf("") }
  val defaultBase = stringResource(R.string.file_kind_other)
  var base by remember { mutableStateOf(FsPath.name(d.dir).ifEmpty { defaultBase }) }
  var start by remember { mutableStateOf("1") }
  val rule =
    when (mode) {
      RenameMode.FindReplace -> RenameRule.FindReplace(find, replace, matchCase)
      RenameMode.Affix -> RenameRule.PrefixSuffix(prefix, suffix)
      RenameMode.Numbered -> RenameRule.Numbered(base.trim(), start.toIntOrNull() ?: 1)
    }
  val plan =
    remember(rule, d) {
      planBatchRename(d.items.map { RenameItem(it.name, it.isDir) }, rule, d.existing)
    }
  val conflicts = plan.count { it.conflict != null }
  val changes = plan.count { it.changed }
  AlertDialog(
    onDismissRequest = onDismiss,
    properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 560.dp).fillMaxWidth(),
    title = { Text(icuStringResource(R.string.dialog_rename_count_plural, d.items.size)) },
    text = {
      val stackFields = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 400
      Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          RenameMode.entries.forEach { m ->
            FilterChip(
              selected = m == mode,
              onClick = { mode = m },
              elevation = null,
              label = {
                Text(stringResource(m.labelRes), maxLines = 2, overflow = TextOverflow.Ellipsis)
              },
            )
          }
        }
        when (mode) {
          RenameMode.FindReplace -> {
            if (stackFields) {
              OutlinedTextField(
                find,
                { find = it },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.batch_rename_find_label)) },
              )
              OutlinedTextField(
                replace,
                { replace = it },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.batch_rename_replace_label)) },
              )
            } else {
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                  find,
                  { find = it },
                  Modifier.weight(1f),
                  singleLine = true,
                  label = { Text(stringResource(R.string.batch_rename_find_label)) },
                )
                OutlinedTextField(
                  replace,
                  { replace = it },
                  Modifier.weight(1f),
                  singleLine = true,
                  label = { Text(stringResource(R.string.batch_rename_replace_label)) },
                )
              }
            }
            Row(
              Modifier.fillMaxWidth().clickable { matchCase = !matchCase },
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Checkbox(matchCase, { matchCase = it })
              Text(
                stringResource(R.string.batch_rename_match_case),
                style = MaterialTheme.typography.bodyMedium,
              )
            }
          }
          RenameMode.Affix ->
            if (stackFields) {
              OutlinedTextField(
                prefix,
                { prefix = it },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.batch_rename_prefix_label)) },
              )
              OutlinedTextField(
                suffix,
                { suffix = it },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.batch_rename_suffix_label)) },
              )
            } else {
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                  prefix,
                  { prefix = it },
                  Modifier.weight(1f),
                  singleLine = true,
                  label = { Text(stringResource(R.string.batch_rename_prefix_label)) },
                )
                OutlinedTextField(
                  suffix,
                  { suffix = it },
                  Modifier.weight(1f),
                  singleLine = true,
                  label = { Text(stringResource(R.string.batch_rename_suffix_label)) },
                )
              }
            }
          RenameMode.Numbered ->
            if (stackFields) {
              OutlinedTextField(
                base,
                { base = it },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.batch_rename_base_name_label)) },
              )
              OutlinedTextField(
                start,
                { v -> start = v.filter { it.isDigit() }.take(6) },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.batch_rename_start_num_label)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
              )
            } else {
              Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                  base,
                  { base = it },
                  Modifier.weight(1f),
                  singleLine = true,
                  label = { Text(stringResource(R.string.batch_rename_base_name_label)) },
                )
                OutlinedTextField(
                  start,
                  { v -> start = v.filter { it.isDigit() }.take(6) },
                  Modifier.width(120.dp),
                  singleLine = true,
                  label = { Text(stringResource(R.string.batch_rename_start_num_label)) },
                  keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
              }
            }
        }
        Text(
          when {
            conflicts > 0 -> icuStringResource(R.string.batch_rename_conflicts_plural, conflicts)
            changes == 0 -> stringResource(R.string.batch_rename_no_changes)
            else -> icuStringResource(R.string.batch_rename_changes_plural, changes)
          },
          style = MaterialTheme.typography.labelLarge,
          color = if (conflicts > 0) cs.error else cs.onSurfaceVariant,
        )
        val res = androidx.compose.ui.platform.LocalResources.current
        Surface(shape = RoundedCornerShape(12.dp), color = cs.surfaceContainerLow) {
          LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp).padding(vertical = 4.dp)) {
            items(plan) { p ->
              val bad = p.conflict != null
              val conflictLabel = p.conflict?.let { localizedNameError(res, it) }
              Row(
                Modifier.fillMaxWidth()
                  .background(if (bad) cs.errorContainer else Color.Transparent)
                  .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  p.old,
                  Modifier.weight(1f),
                  style = MaterialTheme.typography.bodySmall,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                  color = if (bad) cs.onErrorContainer else cs.onSurfaceVariant,
                )
                Text(
                  "→",
                  Modifier.padding(horizontal = 8.dp),
                  style = MaterialTheme.typography.bodySmall,
                  color = cs.onSurfaceVariant,
                )
                Text(
                  p.new + (conflictLabel?.let { "  ($it)" } ?: ""),
                  Modifier.weight(1f),
                  style = MaterialTheme.typography.bodySmall,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                  color =
                    if (bad) cs.onErrorContainer
                    else if (p.changed) cs.onSurface else cs.onSurfaceVariant,
                )
              }
            }
          }
        }
      }
    },
    confirmButton = {
      TextButton({ onApply(plan) }, enabled = conflicts == 0 && changes > 0) {
        Text(stringResource(R.string.action_apply))
      }
    },
    dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.action_cancel)) } },
  )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SafMountTipDialog(
  accountEmail: String? = null,
  availableAccounts: List<String> = emptyList(),
  onSelectAccount: (String) -> Unit = {},
  onAddGoogleAccount: () -> Unit = {},
  onDismiss: () -> Unit,
  onProceed: (dontShowAgain: Boolean) -> Unit,
) {
  val cs = MaterialTheme.colorScheme
  var dontShowAgain by rememberSaveable { mutableStateOf(false) }
  val isDrive = accountEmail != null
  val selectableAccounts =
    remember(accountEmail, availableAccounts) {
      if (accountEmail == null) emptyList()
      else (listOf(accountEmail) + availableAccounts).distinctBy { it.lowercase() }
    }

  AlertDialog(
    onDismissRequest = onDismiss,
    icon = {
      if (isDrive) GoogleDriveIcon(Modifier.size(32.dp))
      else Icon(Icons.Outlined.Cloud, null, Modifier.size(28.dp), tint = cs.primary)
    },
    title = {
      Text(
        if (isDrive) stringResource(R.string.saf_tip_drive_title)
        else stringResource(R.string.saf_tip_generic_title),
      )
    },
    text = {
      Column(
        Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
      ) {
        if (isDrive) {
          Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
              stringResource(R.string.saf_tip_drive_account_label),
              style = MaterialTheme.typography.titleSmall,
              color = cs.onSurface,
            )
            FlowRow(
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
              selectableAccounts.forEach { email ->
                FilterChip(
                  selected = email.equals(accountEmail, ignoreCase = true),
                  onClick = {
                    if (!email.equals(accountEmail, ignoreCase = true)) onSelectAccount(email)
                  },
                  label = { Text(email, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
              }
              OutlinedButton(
                onClick = onAddGoogleAccount,
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
              ) {
                Text(stringResource(R.string.saf_tip_drive_switch_account))
              }
            }
          }
        }
        Text(
          if (isDrive) {
            stringResource(R.string.saf_tip_drive_intro, accountEmail.orEmpty())
          } else {
            stringResource(R.string.saf_tip_generic_intro)
          },
          style = MaterialTheme.typography.bodyMedium,
          color = cs.onSurface,
        )
        Surface(
          shape = RoundedCornerShape(12.dp),
          color = cs.surfaceContainerHigh,
          border = BorderStroke(1.dp, cs.outlineVariant),
        ) {
          Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Icon(Icons.Outlined.Info, null, Modifier.size(20.dp), tint = cs.primary)
              Text(
                if (isDrive) stringResource(R.string.saf_tip_drive_callout_title)
                else stringResource(R.string.saf_tip_generic_callout_title),
                style = MaterialTheme.typography.titleSmall,
                color = cs.primary,
              )
            }
            Text(
              if (isDrive) {
                stringResource(R.string.saf_tip_drive_why_body)
              } else {
                stringResource(R.string.saf_tip_generic_body)
              },
              style = MaterialTheme.typography.bodySmall,
              color = cs.onSurfaceVariant,
            )
          }
        }
        if (isDrive) {
          Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
              stringResource(R.string.saf_tip_drive_steps_title),
              style = MaterialTheme.typography.titleSmall,
              color = cs.onSurface,
            )
            Text(
              stringResource(R.string.saf_tip_drive_steps, accountEmail.orEmpty()),
              style = MaterialTheme.typography.bodyMedium,
              color = cs.onSurfaceVariant,
            )
          }
        } else {
          // The Drive explanation is always shown so users understand why "My Drive" can't be
          // mounted;
          // only the generic storage tip can be silenced.
          Row(
            Modifier.fillMaxWidth().clickable { dontShowAgain = !dontShowAgain },
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Checkbox(checked = dontShowAgain, onCheckedChange = { dontShowAgain = it })
            Text(
              stringResource(R.string.saf_tip_dont_show_again),
              Modifier.padding(start = 4.dp),
              style = MaterialTheme.typography.bodyMedium,
            )
          }
        }
      }
    },
    confirmButton = {
      Button(onClick = { onProceed(dontShowAgain) }) {
        Text(
          if (isDrive) stringResource(R.string.saf_tip_open_drive_picker)
          else stringResource(R.string.saf_tip_open_folder_picker),
        )
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) {
        Text(stringResource(R.string.action_cancel))
      }
    },
  )
}

@Composable
private fun AboutDialog(onDismiss: () -> Unit) {
  val ctx = androidx.compose.ui.platform.LocalContext.current
  val cs = MaterialTheme.colorScheme
  var showLicenses by remember { mutableStateOf(false) }
  val versionName =
    remember(ctx) {
      runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
    }
  val noticesUnavailable = stringResource(R.string.settings_notices_unavailable)
  val noticesText by
    androidx.compose.runtime.produceState<String?>(initialValue = null, key1 = showLicenses) {
      if (showLicenses && value == null) {
        value =
          kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                ctx.assets.open("THIRD_PARTY_NOTICES.md").bufferedReader().use { it.readText() }
              }
              .getOrDefault(noticesUnavailable)
          }
      }
    }

  AlertDialog(
    onDismissRequest = onDismiss,
    properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 560.dp).fillMaxWidth(),
    title = {
      Text(
        stringResource(
          if (showLicenses) R.string.settings_open_source_licenses
          else R.string.settings_about_title,
        ),
      )
    },
    text = {
      if (!showLicenses) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
          // The version line is left out if the installed version can't be read.
          if (versionName != null)
            Text(
              stringResource(R.string.settings_version_format, versionName),
              style = MaterialTheme.typography.titleSmall,
              color = cs.primary,
            )
          Text(
            stringResource(R.string.settings_about_description),
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurface,
          )
          Text(
            stringResource(R.string.settings_about_copyright),
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant,
          )
          Text(
            stringResource(R.string.google_drive_trademark_notice),
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant,
          )
        }
      } else {
        Surface(shape = RoundedCornerShape(12.dp), color = cs.surfaceContainerLow) {
          androidx.compose.foundation.text.selection.SelectionContainer {
            Text(
              text = noticesText ?: stringResource(R.string.settings_loading_notices),
              modifier =
                Modifier.fillMaxWidth()
                  .heightIn(max = 420.dp)
                  .verticalScroll(rememberScrollState())
                  .padding(12.dp),
              style = MaterialTheme.typography.bodySmall,
              fontFamily = FontFamily.Monospace,
              color = cs.onSurface,
            )
          }
        }
      }
    },
    dismissButton = {
      TextButton(onClick = { showLicenses = !showLicenses }) {
        Text(
          stringResource(
            if (showLicenses) R.string.action_back else R.string.settings_open_source_licenses,
          ),
        )
      }
    },
    confirmButton = {
      TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
    },
  )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DefaultHandlerDialog(onDismiss: () -> Unit) {
  val ctx = androidx.compose.ui.platform.LocalContext.current
  val cs = MaterialTheme.colorScheme
  val btnMod = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)

  AlertDialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false),
    modifier =
      Modifier.padding(horizontal = 24.dp, vertical = 16.dp).widthIn(max = 580.dp).fillMaxWidth(),
    title = { Text(stringResource(R.string.default_handler_title)) },
    text = {
      Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        OpenWithSetupBody()
      }
    },
    confirmButton = {
      @OptIn(ExperimentalLayoutApi::class)
      BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth < 475.dp) {
          Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Button(
              onClick = {
                onDismiss()
                launchOpenWithChooser(ctx, fromOnboarding = false)
              },
              modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
              Text(
                stringResource(R.string.default_handler_setup_button),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
            OutlinedButton(
              onClick = {
                onDismiss()
                openAppDefaultSettings(ctx)
              },
              modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
              Text(
                stringResource(R.string.default_handler_app_settings),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
              )
            }
            TextButton(
              onClick = onDismiss,
              modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
              Text(
                stringResource(R.string.default_handler_not_now),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
              )
            }
          }
        } else {
          FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            TextButton(onClick = onDismiss, modifier = btnMod) {
              Text(
                stringResource(R.string.default_handler_not_now),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
            }
            OutlinedButton(
              onClick = {
                onDismiss()
                openAppDefaultSettings(ctx)
              },
              modifier = btnMod,
            ) {
              Text(
                stringResource(R.string.default_handler_app_settings),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
            }
            Button(
              onClick = {
                onDismiss()
                launchOpenWithChooser(ctx, fromOnboarding = false)
              },
              modifier = btnMod,
            ) {
              Text(
                stringResource(R.string.default_handler_setup_button),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        }
      }
    },
  )
}
