// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Contrast
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.ViewHeadline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog as ComposeDialog
import androidx.compose.ui.window.DialogProperties
import com.droid.wayfinder.R
import com.droid.wayfinder.data.SettingsSection
import com.droid.wayfinder.data.SidebarModule
import com.droid.wayfinder.data.SortKey
import com.droid.wayfinder.data.ThemeMode
import com.droid.wayfinder.data.FileOpsBarMode
import com.droid.wayfinder.data.TouchHold
import com.droid.wayfinder.data.headerLabel
import com.droid.wayfinder.data.normalizeColumnOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private const val PRIVACY_POLICY_URL = "https://parijat-star.github.io/wayfinder/privacy.html"

@Composable
private fun SettingsSection.label(): String = when (this) {
    SettingsSection.Integrations -> stringResource(R.string.settings_section_integrations)
    SettingsSection.Appearance -> stringResource(R.string.settings_section_appearance)
    SettingsSection.FilesAndView -> stringResource(R.string.settings_section_files_view)
    SettingsSection.SystemAndAbout -> stringResource(R.string.settings_section_system_about)
}

private fun SettingsSection.icon(): ImageVector = when (this) {
    SettingsSection.Integrations -> Icons.Outlined.Extension
    SettingsSection.Appearance -> Icons.Outlined.Contrast
    SettingsSection.FilesAndView -> Icons.Outlined.ViewHeadline
    SettingsSection.SystemAndAbout -> Icons.Outlined.Info
}

@Composable
fun SettingsDialog(
    vm: BrowserViewModel,
    s: AppState,
    initialSection: SettingsSection = SettingsSection.Integrations,
    hasDesktopCaption: Boolean = WindowInsets.captionBar.getTop(LocalDensity.current) > 0,
) {
    val cs = MaterialTheme.colorScheme
    val activeSection = (s.dialog as? Dialog.Settings)?.initialSection ?: initialSection

    ComposeDialog(
        onDismissRequest = vm::closeSettings,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        BoxWithConstraints(
            contentAlignment = Alignment.Center,
        ) {
            val isTwoPane = maxWidth >= 720.dp
            val scrollState = rememberScrollState(0)
            LaunchedEffect(activeSection) {
                scrollState.scrollTo(0)
            }

            if (isTwoPane) {
                Surface(
                    modifier = Modifier
                        .padding(24.dp)
                        .widthIn(max = 840.dp)
                        .fillMaxWidth(0.92f)
                        .heightIn(min = 460.dp, max = 660.dp),
                    shape = RoundedCornerShape(24.dp),
                    color = cs.surface,
                    tonalElevation = 3.dp,
                    border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.55f)),
                ) {
                    Row(Modifier.fillMaxSize()) {
                        Column(
                            modifier = Modifier
                                .width(252.dp)
                                .fillMaxHeight()
                                .background(cs.surfaceContainerLow)
                                .padding(horizontal = 12.dp, vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.settings_title),
                                style = MaterialTheme.typography.titleLarge,
                                color = cs.onSurface,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                            SettingsSection.entries.forEach { section ->
                                val selected = section == activeSection
                                val itemShape = RoundedCornerShape(16.dp)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .focusRing(itemShape)
                                        .clip(itemShape)
                                        .background(if (selected) cs.secondaryContainer else Color.Transparent)
                                        .selectable(
                                            selected = selected,
                                            role = Role.Tab,
                                            onClick = { vm.updateSettingsSection(section) },
                                        )
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Icon(
                                        section.icon(),
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp),
                                        tint = if (selected) cs.onSecondaryContainer else cs.onSurfaceVariant,
                                    )
                                    Text(
                                        text = section.label(),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (selected) cs.onSecondaryContainer else cs.onSurface,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        VerticalDivider(color = cs.outlineVariant.copy(alpha = 0.5f))
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 24.dp, end = 12.dp, top = 12.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = activeSection.label(),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = cs.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                ActionTooltip(stringResource(R.string.action_close)) {
                                    IconButton(
                                        onClick = vm::closeSettings,
                                        modifier = Modifier.size(48.dp).focusRing(CircleShape),
                                    ) {
                                        Icon(Icons.Outlined.Close, stringResource(R.string.action_close))
                                    }
                                }
                            }
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .verticalScroll(scrollState)
                                        .padding(horizontal = 24.dp, vertical = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(14.dp),
                                ) {
                                    SettingsSectionBody(vm, s, activeSection, hasDesktopCaption)
                                    Spacer(Modifier.height(8.dp))
                                }
                                VerticalScrollbar(scrollState, Modifier.align(Alignment.CenterEnd), tag = "settingsTwoPane")
                            }
                        }
                    }
                }
            } else {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = cs.surface,
                ) {
                    Column(Modifier.fillMaxSize().systemBarsPadding()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ActionTooltip(stringResource(R.string.action_close)) {
                                IconButton(
                                    onClick = vm::closeSettings,
                                    modifier = Modifier.size(48.dp).focusRing(CircleShape),
                                ) {
                                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.action_close))
                                }
                            }
                            Text(
                                text = stringResource(R.string.settings_title),
                                style = MaterialTheme.typography.titleLarge,
                                color = cs.onSurface,
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SettingsSection.entries.forEach { section ->
                                FilterChip(
                                    selected = section == activeSection,
                                    onClick = { vm.updateSettingsSection(section) },
                                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                    leadingIcon = { Icon(section.icon(), null, Modifier.size(16.dp)) },
                                    label = { Text(section.label(), maxLines = 1) },
                                )
                            }
                        }
                        HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.5f))
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(scrollState)
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                SettingsSectionBody(vm, s, activeSection, hasDesktopCaption)
                                Spacer(Modifier.height(16.dp))
                            }
                            VerticalScrollbar(scrollState, Modifier.align(Alignment.CenterEnd), tag = "settingsCompact")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSectionBody(
    vm: BrowserViewModel,
    s: AppState,
    section: SettingsSection,
    hasDesktopCaption: Boolean,
) {
    when (section) {
        SettingsSection.Integrations -> IntegrationsSettingsContent(vm, s)
        SettingsSection.Appearance -> AppearanceSettingsContent(vm, s, hasDesktopCaption)
        SettingsSection.FilesAndView -> FilesAndViewSettingsContent(vm, s)
        SettingsSection.SystemAndAbout -> SystemAndAboutSettingsContent(vm, s)
    }
}

@Composable
private fun SettingsCard(
    title: String? = null,
    subtitle: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val cs = MaterialTheme.colorScheme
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
            if (title != null) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = MaterialTheme.typography.titleSmall, color = cs.primary)
                    if (subtitle != null) {
                        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                }
            }
            content()
        }
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String? = null,
    badge: String? = null,
    checked: Boolean,
    leading: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    onCheckedChange: (Boolean) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val rowShape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .focusRing(rowShape)
            .clip(rowShape)
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (leading != null) {
            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                leading()
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = cs.onSurface,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (badge != null) {
                    BetaBadge(badge)
                }
            }
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )
            }
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IntegrationsSettingsContent(vm: BrowserViewModel, s: AppState) {
    val cs = MaterialTheme.colorScheme
    val vis = s.sidebarVisibility
    val btnMod = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)

    Text(
        text = stringResource(R.string.settings_integrations_intro),
        style = MaterialTheme.typography.bodySmall,
        color = cs.onSurfaceVariant,
    )

    // 1. Google Drive
    SettingsCard {
        val linkedDriveEmails = s.driveAccounts.filter { it.isAccountLinked }.map { it.email }.distinctBy { it.lowercase() }
        val unlinkedDriveRows = s.driveAccounts.filter { !it.isAccountLinked }
        val driveSub = if (linkedDriveEmails.isEmpty()) {
            stringResource(R.string.settings_drive_connect_subtitle)
        } else {
            linkedDriveEmails.joinToString()
        }
        SettingsToggleRow(
            title = stringResource(R.string.google_drive_section),
            subtitle = driveSub,
            checked = vis.googleDrive,
            leading = { GoogleDriveIcon(Modifier.size(22.dp)) },
            onCheckedChange = { vm.setSidebarModuleVisible(SidebarModule.GoogleDrive, it) },
        )
        linkedDriveEmails.forEach { email ->
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(start = 36.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    email,
                    modifier = Modifier.padding(end = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = { vm.requestMountSaf(email) },
                    modifier = btnMod,
                ) {
                    Text(stringResource(R.string.action_mount_drive_saf), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        unlinkedDriveRows.forEach { acc ->
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(start = 36.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.padding(end = 8.dp)) {
                    Text(acc.title, style = MaterialTheme.typography.bodyMedium, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(acc.email, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                TextButton(
                    onClick = { vm.requestLinkDriveAccount(acc) },
                    modifier = btnMod,
                ) {
                    Text(stringResource(R.string.google_drive_link_account), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        FlowRow(
            modifier = Modifier.padding(start = 36.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(
                onClick = { vm.requestAddGoogleAccount() },
                modifier = btnMod,
            ) {
                Icon(Icons.Outlined.Add, null, Modifier.size(16.dp))
                Text(stringResource(R.string.google_drive_add_account), Modifier.padding(start = 6.dp))
            }
            if (linkedDriveEmails.isNotEmpty()) {
                OutlinedButton(
                    onClick = { vm.requestMountDriveFolder() },
                    modifier = btnMod,
                ) {
                    Text(stringResource(R.string.action_mount_drive_folder))
                }
            }
        }
    }

    // 2. Microsoft OneDrive
    SettingsCard {
        val oneDriveSub = when (val count = s.oneDriveAccounts.size) {
            0 -> stringResource(R.string.onedrive_sign_in_subtitle)
            else -> icuStringResource(R.string.settings_accounts_connected_plural, count)
        }
        SettingsToggleRow(
            title = stringResource(R.string.onedrive_section),
            subtitle = oneDriveSub,
            checked = vis.oneDrive,
            leading = { OneDriveIcon(Modifier.size(22.dp)) },
            onCheckedChange = { vm.setSidebarModuleVisible(SidebarModule.OneDrive, it) },
        )
        s.oneDriveAccounts.forEach { acc ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 36.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(acc.sidebarTitle, style = MaterialTheme.typography.bodyMedium, color = cs.onSurface)
                    Text(acc.sidebarSubtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
                TextButton(
                    onClick = { vm.signOutOneDrive(acc.accountId) },
                    modifier = btnMod,
                ) {
                    Text(stringResource(R.string.onedrive_action_sign_out))
                }
            }
        }
        FlowRow(
            modifier = Modifier.padding(start = 36.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(
                onClick = { vm.showConnectOneDriveDialog() },
                modifier = btnMod,
            ) {
                Icon(Icons.Outlined.Add, null, Modifier.size(16.dp))
                Text(stringResource(R.string.palette_connect_onedrive), Modifier.padding(start = 6.dp))
            }
        }
    }

    // 3. Dropbox (Beta)
    SettingsCard {
        val dropboxSub = when (val count = s.dropboxAccounts.size) {
            0 -> stringResource(R.string.dropbox_sign_in_subtitle)
            else -> icuStringResource(R.string.settings_accounts_connected_plural, count)
        }
        SettingsToggleRow(
            title = stringResource(R.string.dropbox_section),
            subtitle = dropboxSub,
            badge = stringResource(R.string.badge_beta),
            checked = vis.dropbox,
            leading = { DropboxIcon(Modifier.size(22.dp)) },
            onCheckedChange = { vm.setSidebarModuleVisible(SidebarModule.Dropbox, it) },
        )
        s.dropboxAccounts.forEach { acc ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 36.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(acc.sidebarTitle, style = MaterialTheme.typography.bodyMedium, color = cs.onSurface)
                    Text(acc.sidebarSubtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
                TextButton(
                    onClick = { vm.signOutDropbox(acc.accountId) },
                    modifier = btnMod,
                ) {
                    Text(stringResource(R.string.dropbox_action_sign_out))
                }
            }
        }
        FlowRow(
            modifier = Modifier.padding(start = 36.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(
                onClick = { vm.showConnectDropboxDialog() },
                modifier = btnMod,
            ) {
                Icon(Icons.Outlined.Add, null, Modifier.size(16.dp))
                Text(stringResource(R.string.palette_connect_dropbox), Modifier.padding(start = 6.dp))
            }
        }
    }

    // 4. Network & Cloud (SMB / SFTP / WebDAV / FTP / SAF)
    SettingsCard {
        val serverCountText = icuStringResource(R.string.settings_saved_servers_plural, s.savedServers.size)
        val netSub = if (vis.networkAndCloud) {
            stringResource(R.string.settings_network_subtitle, serverCountText)
        } else {
            stringResource(R.string.settings_network_hidden_subtitle, serverCountText)
        }
        SettingsToggleRow(
            title = stringResource(R.string.network_and_cloud_section),
            subtitle = netSub,
            checked = vis.networkAndCloud,
            leading = { Icon(Icons.Outlined.Dns, null, Modifier.size(22.dp), tint = cs.onSurfaceVariant) },
            onCheckedChange = { vm.setSidebarModuleVisible(SidebarModule.NetworkAndCloud, it) },
        )
        FlowRow(
            modifier = Modifier.padding(start = 36.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(onClick = { vm.showConnectDialog() }, modifier = btnMod) {
                Icon(Icons.Outlined.Add, null, Modifier.size(16.dp))
                Text(stringResource(R.string.palette_connect_server), Modifier.padding(start = 6.dp))
            }
            OutlinedButton(onClick = { vm.requestMountSaf() }, modifier = btnMod) {
                Text(stringResource(R.string.palette_mount_provider))
            }
        }
    }

    // 5. Phone (Beta)
    SettingsCard {
        val phoneSub = when {
            !vis.phone -> stringResource(R.string.settings_phone_hidden_subtitle)
            s.pairedPhone != null -> "${s.pairedPhone.name} · ${s.pairedPhone.subtitle}"
            else -> stringResource(R.string.settings_phone_default_subtitle)
        }
        SettingsToggleRow(
            title = stringResource(R.string.settings_phone_title),
            subtitle = phoneSub,
            badge = stringResource(R.string.badge_beta),
            checked = vis.phone,
            leading = { Icon(Icons.Outlined.Smartphone, null, Modifier.size(22.dp), tint = cs.onSurfaceVariant) },
            onCheckedChange = { vm.setSidebarModuleVisible(SidebarModule.Phone, it) },
        )
    }

    // 6. Linux files (Beta)
    SettingsCard {
        val linuxSub = when {
            s.linuxRootPath != null -> stringResource(R.string.settings_linux_mounted_subtitle, s.linuxRootPath)
            s.linuxProviderAuthority != null -> stringResource(R.string.settings_linux_available_subtitle)
            else -> stringResource(R.string.settings_linux_default_subtitle)
        }
        SettingsToggleRow(
            title = stringResource(R.string.palette_linux_files),
            subtitle = linuxSub,
            badge = stringResource(R.string.badge_beta),
            checked = vis.linuxFiles,
            leading = { Icon(Icons.Outlined.Dns, null, Modifier.size(22.dp), tint = cs.onSurfaceVariant) },
            onCheckedChange = { vm.setSidebarModuleVisible(SidebarModule.LinuxFiles, it) },
        )
    }

    // 7. Color tags
    SettingsCard {
        SettingsToggleRow(
            title = stringResource(R.string.color_tags_section),
            subtitle = icuStringResource(R.string.item_count_plural, s.marks.tags.size),
            checked = vis.colorTags,
            leading = { Icon(Icons.AutoMirrored.Outlined.Label, null, Modifier.size(22.dp), tint = cs.onSurfaceVariant) },
            onCheckedChange = { vm.setSidebarModuleVisible(SidebarModule.ColorTags, it) },
        )
    }

    // 8. Booklight AppSearch (Beta)
    val ctx = LocalContext.current
    val booklightInstalled by produceState(initialValue = false, key1 = s.booklightSearchEnabled, key2 = s.booklightCertStatus) {
        value = withContext(Dispatchers.IO) {
            com.droid.wayfinder.BooklightAppSearchSync.isBooklightInstalled(ctx)
        }
    }
    SettingsCard {
        val booklightSub = when {
            !s.booklightSearchEnabled && booklightInstalled ->
                stringResource(R.string.booklight_search_off_installed)
            !s.booklightSearchEnabled ->
                stringResource(R.string.booklight_search_off_not_installed)
            s.booklightSyncing ->
                stringResource(R.string.booklight_status_syncing)
            s.booklightCertStatus == com.droid.wayfinder.BooklightCertStatus.UntrustedKeyChanged ->
                stringResource(R.string.booklight_status_key_changed)
            s.booklightCertStatus == com.droid.wayfinder.BooklightCertStatus.Trusted || booklightInstalled ->
                icuStringResource(R.string.booklight_status_connected_plural, s.booklightIndexedCount)
            else ->
                icuStringResource(R.string.booklight_status_waiting_plural, s.booklightIndexedCount)
        }
        SettingsToggleRow(
            title = stringResource(R.string.booklight_search_title),
            subtitle = booklightSub,
            badge = stringResource(R.string.badge_beta),
            checked = s.booklightSearchEnabled,
            leading = { Icon(Icons.Outlined.Search, null, Modifier.size(22.dp), tint = cs.onSurfaceVariant) },
            onCheckedChange = { vm.setBooklightSearchEnabled(it) },
        )
        if (s.booklightSearchEnabled) {
            FlowRow(
                modifier = Modifier.padding(start = 36.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = { vm.rebuildBooklightIndex() },
                    enabled = !s.booklightSyncing,
                    modifier = btnMod,
                ) {
                    Icon(Icons.Outlined.Refresh, null, Modifier.size(16.dp))
                    Text(stringResource(R.string.booklight_action_rebuild_index), Modifier.padding(start = 6.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppearanceSettingsContent(
    vm: BrowserViewModel,
    s: AppState,
    hasDesktopCaption: Boolean,
) {
    val cs = MaterialTheme.colorScheme
    val btnMod = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)

    SettingsCard(
        title = stringResource(R.string.settings_theme_title),
        subtitle = stringResource(R.string.settings_theme_subtitle),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ThemeMode.entries.forEach { mode ->
                FilterChip(
                    selected = s.theme == mode,
                    onClick = { vm.setThemeMode(mode) },
                    modifier = btnMod,
                    label = { Text(mode.localizedLabel()) },
                )
            }
        }
    }

    val zoomA11y = stringResource(R.string.settings_zoom_a11y)
    SettingsCard(
        title = stringResource(R.string.settings_zoom_title, (s.zoom * 100).roundToInt()),
        subtitle = stringResource(R.string.settings_zoom_subtitle),
    ) {
        Slider(
            value = s.zoom,
            onValueChange = { vm.setZoom(it) },
            valueRange = 0.7f..1.6f,
            steps = 17,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .semantics { contentDescription = zoomA11y },
        )
        val zoomOutDesc = stringResource(R.string.palette_zoom_out)
        val zoomInDesc = stringResource(R.string.palette_zoom_in)
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ActionTooltip(zoomOutDesc) {
                OutlinedIconButton(
                    onClick = { vm.zoomBy(-1) },
                    modifier = Modifier.size(48.dp).focusRing(CircleShape),
                    enabled = s.zoom > 0.71f,
                ) {
                    Icon(Icons.Outlined.Remove, zoomOutDesc, Modifier.size(18.dp))
                }
            }
            OutlinedButton(
                onClick = { vm.zoomBy(0) },
                modifier = btnMod.weight(1f, fill = false),
                enabled = s.zoom != 1f,
            ) {
                Text(
                    stringResource(R.string.settings_zoom_reset),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
            ActionTooltip(zoomInDesc) {
                OutlinedIconButton(
                    onClick = { vm.zoomBy(1) },
                    modifier = Modifier.size(48.dp).focusRing(CircleShape),
                    enabled = s.zoom < 1.59f,
                ) {
                    Icon(Icons.Outlined.Add, zoomInDesc, Modifier.size(18.dp))
                }
            }
        }
    }

    SettingsCard(title = stringResource(R.string.settings_status_bars_title)) {
        SettingsToggleRow(
            title = stringResource(R.string.menu_status_bar),
            subtitle = stringResource(R.string.palette_app_status_bar_desc),
            checked = s.statusBarVisible,
            onCheckedChange = { if (s.statusBarVisible != it) vm.toggleStatusBar() },
        )
        if (!hasDesktopCaption) {
            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.4f))
            SettingsToggleRow(
                title = stringResource(R.string.menu_hide_status_bar),
                subtitle = stringResource(R.string.palette_status_bar_desc),
                checked = s.hideStatusBar,
                onCheckedChange = { if (s.hideStatusBar != it) vm.toggleHideStatusBar() },
            )
        }
    }
}

@Composable
private fun FilesAndViewSettingsContent(vm: BrowserViewModel, s: AppState) {
    val cs = MaterialTheme.colorScheme
    val btnMod = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)

    SettingsCard(title = stringResource(R.string.settings_browsing_title)) {
        SettingsToggleRow(
            title = stringResource(R.string.action_show_hidden_files),
            subtitle = stringResource(R.string.settings_show_hidden_subtitle),
            checked = s.showHidden,
            onCheckedChange = { if (s.showHidden != it) vm.toggleHidden() },
        )
        HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.4f))
        var confirmRoot by rememberSaveable { mutableStateOf(false) }
        SettingsToggleRow(
            title = stringResource(R.string.settings_root_title),
            subtitle = s.rootError?.takeUnless { s.rootAccess }
                ?: stringResource(if (s.rootStarting) R.string.settings_root_waiting else R.string.settings_root_subtitle),
            checked = s.rootAccess || s.rootStarting,
            // Read out when the wait begins and ends, and why it failed.
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            onCheckedChange = { if (it) confirmRoot = true else vm.setRootAccess(false) },
        )
        if (confirmRoot) {
            AlertDialog(
                onDismissRequest = { confirmRoot = false },
                title = { Text(stringResource(R.string.dialog_root_title)) },
                text = { Text(stringResource(R.string.dialog_root_message)) },
                confirmButton = { TextButton({ confirmRoot = false; vm.setRootAccess(true) }) { Text(stringResource(R.string.dialog_root_confirm)) } },
                dismissButton = { TextButton({ confirmRoot = false }) { Text(stringResource(R.string.action_cancel)) } },
            )
        }
    }

    SettingsCard(
        title = stringResource(R.string.settings_file_ops_title),
        subtitle = stringResource(R.string.settings_file_ops_subtitle),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FileOpsBarMode.entries.forEach { mode ->
                FilterChip(
                    selected = s.fileOpsBar == mode,
                    onClick = { vm.setFileOpsBar(mode) },
                    elevation = null,
                    modifier = btnMod,
                    label = {
                        val label = when (mode) {
                            FileOpsBarMode.Auto -> R.string.settings_file_ops_auto
                            FileOpsBarMode.On -> R.string.settings_file_ops_on
                            FileOpsBarMode.Off -> R.string.settings_file_ops_off
                        }
                        Text(stringResource(label), maxLines = 1, softWrap = false)
                    },
                )
            }
        }
    }

    val gridSizeA11y = stringResource(R.string.settings_grid_size_a11y)
    SettingsCard(
        title = "Tap and hold on a file",
        subtitle = "Menu opens the right-click menu; Select only selects the file. Auto uses Select on screens narrower than 600 dp and Menu on wider ones.",
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TouchHold.entries.forEach { mode ->
                FilterChip(
                    selected = s.touchHold == mode,
                    onClick = { vm.setTouchHold(mode) },
                    elevation = null,
                    modifier = btnMod,
                    label = { Text(mode.label, maxLines = 1, softWrap = false) },
                )
            }
        }
    }

    SettingsCard(
        title = stringResource(R.string.settings_grid_size_title, s.gridSize.roundToInt()),
        subtitle = stringResource(R.string.settings_grid_size_subtitle),
    ) {
        Slider(
            value = s.gridSize,
            onValueChange = { vm.setGridSize(it) },
            valueRange = 80f..280f,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .semantics { contentDescription = gridSizeA11y },
        )
        OutlinedButton(
            onClick = { vm.setGridSize(128f) },
            modifier = btnMod,
            enabled = s.gridSize.roundToInt() != 128,
        ) {
            Text(stringResource(R.string.settings_grid_size_reset))
        }
    }

    val orderedColumns = remember(s.columnOrder) { normalizeColumnOrder(s.columnOrder) }
    SettingsCard(
        title = stringResource(R.string.settings_columns_title),
        subtitle = stringResource(R.string.settings_columns_subtitle),
    ) {
        orderedColumns.forEachIndexed { idx, col ->
            val colTitle = when (col) {
                SortKey.Modified -> stringResource(R.string.menu_modified_column)
                SortKey.Type -> stringResource(R.string.menu_type_column)
                SortKey.Size -> stringResource(R.string.menu_size_column)
                SortKey.Tags -> stringResource(R.string.menu_tags_column)
                SortKey.Permissions -> stringResource(R.string.menu_perms_column)
                SortKey.Name -> col.localizedLabel()
            }
            val colShortLabel = col.localizedLabel()
            if (idx > 0) {
                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    SettingsToggleRow(
                        title = colTitle,
                        checked = s.isColumnVisible(col),
                        onCheckedChange = { vm.setColumnVisible(col, it) },
                    )
                }
                val moveUpDesc = stringResource(R.string.action_move_column_up, colShortLabel)
                val moveDownDesc = stringResource(R.string.action_move_column_down, colShortLabel)
                ActionTooltip(moveUpDesc) {
                    IconButton(
                        onClick = { vm.moveColumn(col, -1, scope = orderedColumns) },
                        enabled = idx > 0,
                        modifier = Modifier.size(48.dp).focusRing(CircleShape),
                    ) {
                        Icon(Icons.Outlined.KeyboardArrowUp, moveUpDesc)
                    }
                }
                ActionTooltip(moveDownDesc) {
                    IconButton(
                        onClick = { vm.moveColumn(col, 1, scope = orderedColumns) },
                        enabled = idx < orderedColumns.lastIndex,
                        modifier = Modifier.size(48.dp).focusRing(CircleShape),
                    ) {
                        Icon(Icons.Outlined.KeyboardArrowDown, moveDownDesc)
                    }
                }
            }
        }
        OutlinedButton(
            onClick = { vm.resetColumns() },
            modifier = btnMod,
        ) {
            Text(stringResource(R.string.action_reset_columns))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SystemAndAboutSettingsContent(vm: BrowserViewModel, s: AppState) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val btnMod = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
    var showLicenses by rememberSaveable { mutableStateOf(false) }
    var showLanguagePicker by rememberSaveable { mutableStateOf(false) }
    val uiLocale = activeLocale()
    val configuredLocales = remember(ctx) { loadConfiguredAppLocales(ctx) }
    var selectedOverrideTag by remember(uiLocale) { mutableStateOf(getAppLocaleOverrideTag(ctx)) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, ctx) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                selectedOverrideTag = getAppLocaleOverrideTag(ctx)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val matchedOptionTag = remember(selectedOverrideTag, configuredLocales) {
        resolveSelectedLocaleOptionTag(selectedOverrideTag, configuredLocales)
    }
    val systemLangName = remember(ctx, uiLocale) { systemLanguageDisplayName(ctx, uiLocale) }
    val supportsPerAppLocales = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    val versionName = remember(ctx) {
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull()?.takeIf { it.isNotBlank() }
    }
    val noticesUnavailable = stringResource(R.string.settings_notices_unavailable)
    val noticesText by produceState<String?>(initialValue = null, key1 = showLicenses) {
        if (showLicenses && value == null) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    ctx.assets.open("THIRD_PARTY_NOTICES.md").bufferedReader().use { it.readText() }
                }.getOrDefault(noticesUnavailable)
            }
        }
    }

    val currentLanguageSummary = selectedOverrideTag?.let { tag ->
        configuredLocales.firstOrNull { it.tag == matchedOptionTag }?.endonym ?: localeEndonym(tag)
    } ?: stringResource(R.string.settings_language_system_default_named, systemLangName)

    SettingsCard(
        title = stringResource(R.string.settings_language_title),
        subtitle = stringResource(
            if (supportsPerAppLocales) R.string.settings_language_subtitle
            else R.string.settings_language_subtitle_legacy,
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Outlined.Language, null, Modifier.size(22.dp), tint = cs.onSurfaceVariant)
            Text(
                text = currentLanguageSummary,
                style = MaterialTheme.typography.bodyLarge,
                color = cs.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (supportsPerAppLocales) {
                OutlinedButton(
                    onClick = { showLanguagePicker = true },
                    modifier = btnMod,
                ) {
                    Text(stringResource(R.string.settings_language_change))
                }
            }
            OutlinedButton(
                onClick = {
                    val intent = if (supportsPerAppLocales) {
                        Intent(Settings.ACTION_APP_LOCALE_SETTINGS, Uri.fromParts("package", ctx.packageName, null))
                    } else {
                        Intent(Settings.ACTION_LOCALE_SETTINGS)
                    }
                    runCatching { ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure {
                            runCatching {
                                ctx.startActivity(Intent(Settings.ACTION_LOCALE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }
                },
                modifier = btnMod,
            ) {
                Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, Modifier.size(16.dp))
                Text(
                    stringResource(
                        if (supportsPerAppLocales) R.string.settings_language_system_settings
                        else R.string.settings_language_device_settings,
                    ),
                    Modifier.padding(start = 6.dp),
                )
            }
        }
    }

    if (showLanguagePicker && supportsPerAppLocales) {
        AlertDialog(
            onDismissRequest = { showLanguagePicker = false },
            title = { Text(stringResource(R.string.settings_language_dialog_title)) },
            text = {
                val pickerScroll = rememberScrollState()
                Box(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().verticalScroll(pickerScroll).padding(end = 10.dp),
                    ) {
                        val systemSelected = selectedOverrideTag == null
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .focusRing(RoundedCornerShape(10.dp))
                                .clip(RoundedCornerShape(10.dp))
                                .selectable(
                                    selected = systemSelected,
                                    role = Role.RadioButton,
                                    onClick = {
                                        if (setAppLocaleOverride(ctx, null)) {
                                            selectedOverrideTag = getAppLocaleOverrideTag(ctx)
                                        }
                                        showLanguagePicker = false
                                    },
                                )
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            RadioButton(selected = systemSelected, onClick = null)
                            Column {
                                Text(stringResource(R.string.settings_language_system_default), style = MaterialTheme.typography.bodyLarge)
                                Text(systemLangName, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            }
                        }
                        configuredLocales.forEach { option ->
                            val isSelected = matchedOptionTag == option.tag
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .focusRing(RoundedCornerShape(10.dp))
                                    .clip(RoundedCornerShape(10.dp))
                                    .selectable(
                                        selected = isSelected,
                                        role = Role.RadioButton,
                                        onClick = {
                                            if (setAppLocaleOverride(ctx, option.tag)) {
                                                selectedOverrideTag = getAppLocaleOverrideTag(ctx) ?: option.tag
                                            }
                                            showLanguagePicker = false
                                        },
                                    )
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                RadioButton(selected = isSelected, onClick = null)
                                Text(option.endonym, style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }
                    VerticalScrollbar(pickerScroll, Modifier.align(Alignment.CenterEnd), tag = "languagePicker")
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { showLanguagePicker = false },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                ) {
                    Text(stringResource(R.string.action_close))
                }
            },
        )
    }

    SettingsCard(title = stringResource(R.string.settings_system_prompts_title)) {
        SettingsToggleRow(
            title = stringResource(R.string.settings_saf_tip_title),
            subtitle = stringResource(R.string.settings_saf_tip_subtitle),
            checked = s.showSafMountTip,
            onCheckedChange = { vm.setShowSafMountTip(it) },
        )
        HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.4f))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { vm.showDefaultHandlerDialog() },
                modifier = btnMod,
            ) {
                Text(stringResource(R.string.action_default_file_handler))
            }
            OutlinedButton(
                onClick = { vm.startOnboardingReplay() },
                modifier = btnMod,
            ) {
                Text(stringResource(R.string.action_replay_onboarding))
            }
            OutlinedButton(
                onClick = { vm.showDialog(Dialog.Shortcuts) },
                modifier = btnMod,
            ) {
                Icon(Icons.Outlined.Keyboard, null, Modifier.size(16.dp))
                Text(stringResource(R.string.shortcut_help), Modifier.padding(start = 6.dp))
            }
        }
    }

    SettingsCard(title = stringResource(R.string.settings_about_title)) {
        if (versionName != null) {
            Text(stringResource(R.string.settings_version_format, versionName), style = MaterialTheme.typography.titleSmall, color = cs.primary)
        }
        Text(
            text = stringResource(R.string.settings_about_description),
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurface,
        )
        Text(
            text = stringResource(R.string.settings_about_copyright),
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.google_drive_trademark_notice),
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { vm.openExternalUrl(PRIVACY_POLICY_URL) },
                modifier = btnMod,
            ) {
                Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, Modifier.size(16.dp))
                Text(stringResource(R.string.settings_privacy_policy), Modifier.padding(start = 6.dp))
            }
            OutlinedButton(
                onClick = { showLicenses = !showLicenses },
                modifier = btnMod,
            ) {
                Text(stringResource(if (showLicenses) R.string.settings_hide_open_source_licenses else R.string.settings_open_source_licenses))
            }
        }
        if (showLicenses) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = cs.surface,
                border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.5f)),
            ) {
                SelectionContainer {
                    Text(
                        text = noticesText ?: stringResource(R.string.settings_loading_notices),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = cs.onSurface,
                    )
                }
            }
        }
    }
}
