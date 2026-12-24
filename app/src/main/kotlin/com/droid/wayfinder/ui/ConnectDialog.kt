// Copyright 2026 The Wayfinder Authors
// SPDX-License-Identifier: Apache-2.0

package com.droid.wayfinder.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.WifiFind
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.isSensitiveData
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.droid.wayfinder.R
import com.droid.wayfinder.data.ConnectConfig
import com.droid.wayfinder.data.LocalNetworkAccess
import com.droid.wayfinder.data.LocalNetworkBlockedException
import com.droid.wayfinder.data.Protocol
import com.droid.wayfinder.data.RemoteUri
import com.droid.wayfinder.data.SavedServer
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * "Connect to Server" (Ctrl+Shift+K): protocol, address (URL or UNC path, auto-parsed into the fields), port,
 * share / base path, credentials or guest, sidebar alias, Test connection and Connect & Mount.
 */
@Composable
fun ConnectDialog(vm: BrowserViewModel, initial: ConnectConfig?, saved: List<SavedServer>, onDismiss: () -> Unit) {
    val s by vm.state.collectAsState()
    val cs = MaterialTheme.colorScheme
    val res = LocalResources.current
    var protocol by remember { mutableStateOf(initial?.protocol ?: Protocol.SMB) }
    var address by remember { mutableStateOf(initial?.address?.rootPath.orEmpty()) }
    var host by remember { mutableStateOf(initial?.host.orEmpty()) }
    var port by remember { mutableStateOf((initial?.port ?: Protocol.SMB.defaultPort).toString()) }
    var path by remember { mutableStateOf(initial?.path.orEmpty()) }
    var user by remember { mutableStateOf(initial?.user.orEmpty()) }
    var pass by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf(initial?.domain.orEmpty()) }
    var allowLegacy by remember { mutableStateOf(if (protocol == Protocol.SMB) initial?.allowLegacy ?: false else false) }
    var guest by remember { mutableStateOf(if (protocol == Protocol.SMB) (allowLegacy && (initial?.guest ?: false)) else initial?.guest ?: false) }
    var alias by remember { mutableStateOf(initial?.alias.orEmpty()) }
    var rememberPw by remember { mutableStateOf(initial?.remember ?: true) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var runtimeLocalNetBlocked by remember { mutableStateOf(false) }
    var testJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val fr = remember { FocusRequester() }
    LaunchedEffect(Unit) { fr.requestFocus() }
    LaunchedEffect(s.localNetworkPermissionGranted) {
        if (s.localNetworkPermissionGranted) runtimeLocalNetBlocked = false
    }

    fun config() = ConnectConfig(
        protocol, host.trim(), port.toIntOrNull()?.takeIf { it in 1..65535 } ?: protocol.defaultPort, path,
        user, pass, domain, if (protocol == Protocol.SMB) (allowLegacy && guest) else guest, alias, rememberPw,
        allowLegacy = protocol == Protocol.SMB && allowLegacy,
    )

    fun fill(c: ConnectConfig) {
        protocol = c.protocol; host = c.host; port = c.port.toString(); path = c.path; user = c.user; pass = c.password
        domain = c.domain; allowLegacy = c.protocol == Protocol.SMB && c.allowLegacy
        guest = if (c.protocol == Protocol.SMB) (allowLegacy && c.guest) else c.guest
        alias = c.alias; rememberPw = c.remember; address = c.address.rootPath; result = null
        runtimeLocalNetBlocked = false
    }

    fun setProtocol(p: Protocol) {
        if (port.isBlank() || port.toIntOrNull() == protocol.defaultPort) port = p.defaultPort.toString()
        protocol = p
        if (p != Protocol.SMB) {
            allowLegacy = false
        } else if (!allowLegacy) {
            guest = false
        }
        result = null
        runtimeLocalNetBlocked = false
    }

    fun onAddress(text: String) {
        address = text
        result = null
        runtimeLocalNetBlocked = false
        val explicit = text.contains("://") || text.trimStart().startsWith("\\\\") || text.trimStart().startsWith("//")
        val a = RemoteUri.parse(text, protocol) ?: return
        if (explicit) {
            protocol = a.protocol
            if (a.protocol != Protocol.SMB) {
                allowLegacy = false
            } else if (!allowLegacy) {
                guest = false
            }
        }
        host = a.host
        port = a.port.toString()
        path = a.path
        a.user?.let { user = it; guest = false }
        a.password?.let { pass = it }
    }

    val canGo = host.isNotBlank()
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, usePlatformDefaultWidth = false),
        modifier = Modifier.padding(horizontal = 16.dp).widthIn(max = 560.dp).fillMaxWidth(),
        title = { Text(stringResource(R.string.connect_server_title)) },
        text = {
            @OptIn(ExperimentalLayoutApi::class)
            val narrow = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 400
            Column(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Protocol.entries.forEach { p ->
                            FilterChip(
                                selected = p == protocol,
                                onClick = { setProtocol(p) },
                                elevation = null,
                                label = { Text(p.label) },
                            )
                        }
                    }
                    if (protocol == Protocol.FTP || protocol == Protocol.DAV) {
                        val secureAlt = if (protocol == Protocol.FTP) Protocol.FTPS.label else Protocol.DAVS.label
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Outlined.ErrorOutline, null, Modifier.size(16.dp), tint = cs.error)
                            Text(
                                stringResource(R.string.connect_cleartext_warning, protocol.label, secureAlt),
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.error,
                            )
                        }
                    }
                    OutlinedTextField(
                        address, ::onAddress, Modifier.fillMaxWidth().focusRequester(fr), singleLine = true,
                        label = { Text(stringResource(R.string.connect_address_label)) },
                        placeholder = { Text("smb://nas/media  •  \\\\nas\\media  •  davs://cloud/dav  •  ftp://user@host:21/pub") },
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(host, { host = it.trim(); result = null; runtimeLocalNetBlocked = false }, Modifier.weight(1f), singleLine = true, label = { Text(stringResource(R.string.connect_host_label)) })
                        OutlinedTextField(
                            port, { v -> port = v.filter { it.isDigit() }.take(5); result = null }, Modifier.width(92.dp), singleLine = true,
                            label = { Text(stringResource(R.string.connect_port_label)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                    }
                    if (host.isNotBlank() && !s.localNetworkPermissionGranted && (LocalNetworkAccess.requiresPermission(protocol, host.trim()) || runtimeLocalNetBlocked)) {
                        val localNetBtnMod = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).focusRing(RoundedCornerShape(20.dp))
                        Surface(
                            Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            color = cs.surfaceContainerHigh,
                        ) {
                            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Icon(Icons.Outlined.WifiFind, null, Modifier.size(18.dp), tint = cs.primary)
                                    Text(stringResource(R.string.local_network_needed_title), style = MaterialTheme.typography.labelLarge, color = cs.onSurface)
                                }
                                Text(
                                    stringResource(
                                        if (s.localNetworkPermissionPermanentlyDenied) {
                                            R.string.local_network_settings_hint
                                        } else {
                                            R.string.local_network_tab_body
                                        },
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant,
                                )
                                if (s.localNetworkPermissionPermanentlyDenied) {
                                    OutlinedButton(onClick = { vm.openAppDetailsSettings() }, modifier = localNetBtnMod) {
                                        Text(stringResource(R.string.action_open_app_settings))
                                    }
                                } else {
                                    OutlinedButton(onClick = { vm.requestLocalNetworkPermission(directPrompt = true) }, modifier = localNetBtnMod) {
                                        Text(stringResource(R.string.action_allow_local_network))
                                    }
                                }
                            }
                        }
                    }
                    OutlinedTextField(
                        path, { path = it; result = null }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(if (protocol == Protocol.SMB) R.string.connect_share_optional_label else R.string.connect_base_path_optional_label)) },
                        placeholder = { Text(if (protocol == Protocol.SMB) "media" else if (protocol.isWebDav) "remote.php/dav/files/me" else "pub") },
                    )
                    if (protocol == Protocol.SMB) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = allowLegacy,
                                    role = androidx.compose.ui.semantics.Role.Switch,
                                    onValueChange = {
                                        allowLegacy = it
                                        if (!it) guest = false
                                        result = null
                                    },
                                )
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Switch(allowLegacy, onCheckedChange = null)
                            Text(
                                stringResource(R.string.connect_allow_legacy_smb_label),
                                Modifier.padding(start = 8.dp),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        if (allowLegacy) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Icon(Icons.Outlined.ErrorOutline, null, Modifier.size(16.dp), tint = cs.error)
                                Text(
                                    stringResource(R.string.connect_legacy_smb_warning),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.error,
                                )
                            }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = guest,
                                        role = androidx.compose.ui.semantics.Role.Switch,
                                        onValueChange = { guest = it; result = null },
                                    )
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Switch(guest, onCheckedChange = null)
                                Text(
                                    stringResource(R.string.connect_guest_label),
                                    Modifier.padding(start = 8.dp),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    } else {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = guest,
                                    role = androidx.compose.ui.semantics.Role.Switch,
                                    onValueChange = { guest = it; result = null },
                                )
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Switch(guest, onCheckedChange = null)
                            Text(
                                stringResource(R.string.connect_anonymous_label),
                                Modifier.padding(start = 8.dp),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    val passwordLabel = stringResource(
                        if (initial?.user?.isNotEmpty() == true && initial.remember) R.string.connect_password_saved_label else R.string.dialog_password_label,
                    )
                    if (narrow) {
                        OutlinedTextField(
                            user, { user = it; result = null },
                            Modifier.fillMaxWidth().semantics {
                                isSensitiveData = true
                                contentType = ContentType.Username
                            },
                            enabled = !guest, singleLine = true, label = { Text(stringResource(R.string.connect_username_label)) },
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
                        )
                        OutlinedTextField(
                            pass, { pass = it; result = null },
                            Modifier.fillMaxWidth().semantics {
                                isSensitiveData = true
                                contentType = ContentType.Password
                            },
                            enabled = !guest, singleLine = true,
                            label = { Text(passwordLabel) },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                        )
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                user, { user = it; result = null },
                                Modifier.weight(1f).semantics {
                                    isSensitiveData = true
                                    contentType = ContentType.Username
                                },
                                enabled = !guest, singleLine = true, label = { Text(stringResource(R.string.connect_username_label)) },
                                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
                            )
                            OutlinedTextField(
                                pass, { pass = it; result = null },
                                Modifier.weight(1f).semantics {
                                    isSensitiveData = true
                                    contentType = ContentType.Password
                                },
                                enabled = !guest, singleLine = true,
                                label = { Text(passwordLabel) },
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                            )
                        }
                    }
                    if (protocol == Protocol.SMB) OutlinedTextField(
                        domain, { domain = it }, Modifier.fillMaxWidth(), enabled = !guest, singleLine = true, label = { Text(stringResource(R.string.dialog_domain_optional_label)) },
                    )
                    OutlinedTextField(
                        alias, { alias = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.connect_sidebar_name_optional_label)) },
                    )
                    Row(
                        Modifier
                            .fillMaxWidth()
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
                        Text(stringResource(R.string.connect_remember_credentials), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            {
                                testJob?.cancel()
                                testJob = scope.launch {
                                    testing = true
                                    result = null
                                    val r = vm.testConnection(config())
                                    runtimeLocalNetBlocked = r.exceptionOrNull() is LocalNetworkBlockedException
                                    result = r.fold(
                                        { res.getString(R.string.connect_connected_ms, it) to true },
                                        { (it.message ?: res.getString(R.string.connect_failed)) to false },
                                    )
                                    testing = false
                                }
                            },
                            enabled = canGo && !testing,
                        ) { Text(stringResource(R.string.connect_test_connection), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
                        when {
                            testing -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            result != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                                val (msg, ok) = result!!
                                val okColor = com.droid.wayfinder.data.FileKind.Image.tint()
                                Icon(
                                    if (ok) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline, null, Modifier.size(18.dp),
                                    tint = if (ok) okColor else cs.error,
                                )
                                Text(msg, Modifier.padding(start = 6.dp), style = MaterialTheme.typography.bodyMedium, color = if (ok) cs.onSurface else cs.error)
                            }
                        }
                    }
                if (saved.isNotEmpty()) {
                    Text(stringResource(R.string.connect_saved_servers), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelLarge, color = cs.primary)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        saved.forEach { sv ->
                            AssistChip({ fill(vm.connectConfigFor(sv)) }, label = { Text("${sv.label} (${sv.protocol.label})") })
                        }
                    }
                    }
                }
        },
        confirmButton = { TextButton({ vm.connectMount(config()) }, enabled = canGo) { Text(stringResource(R.string.connect_and_mount)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
