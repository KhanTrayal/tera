package com.tera.app.ui.screens

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.tera.app.nearby.NearbyPermissionHelper
import com.tera.app.nostr.RelayHealth
import com.tera.app.BuildConfig
import com.tera.app.ui.components.DiamondBeaconIcon
import com.tera.app.ui.components.IcQrVector
import com.tera.app.ui.components.Sharp2dp
import com.tera.app.ui.components.StatusSquareMarker
import com.tera.app.ui.components.TeraAvatar
import com.tera.app.ui.components.TeraBlockSwitch
import com.tera.app.ui.components.TeraHairline
import com.tera.app.ui.components.TeraOutlineButton
import com.tera.app.ui.components.TeraPrimaryButton
import com.tera.app.ui.components.TeraTextField
import com.tera.app.ui.theme.InterFamily
import com.tera.app.ui.theme.MonoFamily
import com.tera.app.ui.theme.NewsreaderFamily
import com.tera.app.ui.theme.TeraPalette
import com.tera.app.ui.theme.performClockTick
import com.tera.app.ui.theme.teraClickable
import com.tera.app.viewmodel.ProfileViewModel
import com.tera.app.viewmodel.RelayItemUi
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.text.style.TextOverflow

@Composable
fun ProfileSettingsScreen(
    onOpenMyCode: () -> Unit,
    vm: ProfileViewModel = hiltViewModel()
) {
    val state by vm.uiState.collectAsState()
    val context = LocalContext.current
    val view = LocalView.current

    var showEditNameDialog by remember { mutableStateOf(false) }
    var editNameInput by remember { mutableStateOf("") }

    var showBackupDialog by remember { mutableStateOf(false) }
    var backupPassphrase by remember { mutableStateOf("") }
    var pendingExportUri by remember { mutableStateOf<Uri?>(null) }
    var pendingRestoreUri by remember { mutableStateOf<Uri?>(null) }

    var showPinSetupDialog by remember { mutableStateOf(false) }
    var pinInput by remember { mutableStateOf("") }

    var showRelaysDialog by remember { mutableStateOf(false) }
    var customRelayInput by remember { mutableStateOf("") }
    var relayError by remember { mutableStateOf<String?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            pendingExportUri = uri
            pendingRestoreUri = null
            backupPassphrase = ""
        }
    }

    val restoreLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            pendingRestoreUri = uri
            pendingExportUri = null
            backupPassphrase = ""
        }
    }

    val nearbyPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        vm.onPermissionsUpdated()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TeraPalette.Surface)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
    ) {
        // Header: Profile
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 18.dp)
        ) {
            Text(
                text = "Profile",
                fontFamily = NewsreaderFamily,
                fontSize = 28.sp,
                color = TeraPalette.Ink
            )
        }
        TeraHairline()

        // Identity Row (54x54dp avatar + name + short npub + Edit stone button)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 22.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TeraAvatar(
                initials = state.profile.initials,
                colorHex = state.profile.avatarColorHex,
                size = 54.dp
            )
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = state.profile.displayName.ifBlank { "Tera" },
                    fontFamily = InterFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 17.sp,
                    color = TeraPalette.Ink
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = state.shortNpub,
                    fontFamily = MonoFamily,
                    fontSize = 10.5.sp,
                    color = TeraPalette.Muted
                )
            }
            Box(
                modifier = Modifier
                    .size(width = 54.dp, height = 32.dp)
                    .clip(Sharp2dp)
                    .background(TeraPalette.Ground)
                    .border(1.dp, TeraPalette.Hairline, Sharp2dp)
                    .teraClickable {
                        editNameInput = state.profile.displayName
                        showEditNameDialog = true
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Edit",
                    fontFamily = InterFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 12.5.sp,
                    color = TeraPalette.Ink
                )
            }
        }

        TeraHairline(Modifier.padding(horizontal = 24.dp))

        // My QR & invite code ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    view.performClockTick()
                    onOpenMyCode()
                }
                .padding(horizontal = 24.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IcQrVector(size = 18.dp)
            Spacer(Modifier.width(12.dp))
            Text(
                text = "My QR & invite code",
                fontFamily = InterFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 14.5.sp,
                color = TeraPalette.Ink,
                modifier = Modifier.weight(1f)
            )
            Text("→", fontFamily = MonoFamily, fontSize = 15.sp, color = TeraPalette.Muted)
        }

        TeraHairline()

        // Section Header: CONNECTION
        SettingsSectionHeader("CONNECTION")

        // Online relays
        SettingsSwitchRow(
            title = "Online relays",
            subtitle = if (state.settings.onlineRelaysEnabled) {
                "${state.connectedRelayCount} connected · ${state.totalActivePoolSize} in pool"
            } else {
                "Disconnected"
            },
            checked = state.settings.onlineRelaysEnabled,
            activeSwitchColor = TeraPalette.Ink,
            statusMarker = {
                StatusSquareMarker(
                    color = if (state.settings.onlineRelaysEnabled && state.connectedRelayCount > 0) TeraPalette.Online else TeraPalette.Muted,
                    size = 5.dp,
                    outlined = !state.settings.onlineRelaysEnabled || state.connectedRelayCount == 0
                )
            },
            onCheckedChange = vm::setOnlineRelays
        )
        TeraHairline(Modifier.padding(horizontal = 24.dp))

        // Manage custom & failover relays ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    view.performClockTick()
                    relayError = null
                    showRelaysDialog = true
                }
                .padding(horizontal = 24.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "Manage relays",
                    fontFamily = InterFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 14.5.sp,
                    color = TeraPalette.Ink
                )
                Spacer(Modifier.height(4.dp))
                val customCount = state.settings.customRelays.size
                Text(
                    text = if (customCount > 0) {
                        "$customCount custom · auto-failover pool"
                    } else {
                        "Add custom wss:// relay or inspect pool"
                    },
                    fontFamily = InterFamily,
                    fontSize = 12.5.sp,
                    color = TeraPalette.Graphite
                )
            }
            Text("→", fontFamily = MonoFamily, fontSize = 15.sp, color = TeraPalette.Muted)
        }
        TeraHairline(Modifier.padding(horizontal = 24.dp))

        // Offline nearby
        SettingsSwitchRow(
            title = "Offline nearby",
            subtitle = if (state.settings.offlineNearbyEnabled) {
                "Bluetooth & Wi-Fi active"
            } else {
                "Radio standby off"
            },
            checked = state.settings.offlineNearbyEnabled,
            activeSwitchColor = TeraPalette.Signal,
            statusMarker = {
                DiamondBeaconIcon(
                    size = 6.dp,
                    fillColor = if (state.settings.offlineNearbyEnabled) TeraPalette.Signal else TeraPalette.Muted
                )
            },
            onCheckedChange = { enable ->
                vm.setOfflineNearby(enable)
                if (enable && !NearbyPermissionHelper.hasNearbyPermissions(context)) {
                    nearbyPermLauncher.launch(NearbyPermissionHelper.requiredNearbyPermissions())
                }
            }
        )
        TeraHairline(Modifier.padding(horizontal = 24.dp))

        // Multi-hop mesh relay (Optional toggle, default OFF per user requirement)
        SettingsSwitchRow(
            title = "Multi-hop mesh relay",
            subtitle = if (state.settings.multiHopRelayEnabled) {
                "Relays encrypted packets (>30% battery)"
            } else {
                "Direct range only · Saves battery"
            },
            checked = state.settings.multiHopRelayEnabled,
            activeSwitchColor = TeraPalette.Ink,
            statusMarker = null,
            onCheckedChange = vm::setMultiHopRelay
        )

        TeraHairline()

        // Section Header: SECURITY
        SettingsSectionHeader("SECURITY")

        // Encrypted backup ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    view.performClockTick()
                    showBackupDialog = true
                }
                .padding(horizontal = 24.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "Encrypted backup",
                    fontFamily = InterFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 14.5.sp,
                    color = TeraPalette.Ink
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Export or restore .tera file",
                    fontFamily = InterFamily,
                    fontSize = 12.5.sp,
                    color = TeraPalette.Graphite
                )
            }
            Text("→", fontFamily = MonoFamily, fontSize = 15.sp, color = TeraPalette.Muted)
        }

        TeraHairline(Modifier.padding(horizontal = 24.dp))

        // App lock (Optional PIN)
        SettingsSwitchRow(
            title = "App lock",
            subtitle = if (state.settings.appLockEnabled) "PIN & screen shield active" else "Optional PIN",
            checked = state.settings.appLockEnabled,
            activeSwitchColor = TeraPalette.Ink,
            statusMarker = null,
            onCheckedChange = { enable ->
                if (enable) {
                    pinInput = ""
                    showPinSetupDialog = true
                } else {
                    vm.disableAppLock()
                }
            }
        )

        TeraHairline()

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 28.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Tera ${BuildConfig.VERSION_NAME}",
                fontFamily = MonoFamily,
                fontSize = 10.5.sp,
                color = TeraPalette.Muted
            )
        }
    }

    // Relays Manager Dialog (Custom wss:// + 7-relay failover pool)
    if (showRelaysDialog) {
        AlertDialog(
            onDismissRequest = { showRelaysDialog = false },
            containerColor = TeraPalette.Surface,
            shape = Sharp2dp,
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Relays", fontFamily = NewsreaderFamily, fontSize = 22.sp, color = TeraPalette.Ink)
                    Text(
                        text = "${state.connectedRelayCount}/3 ACTIVE",
                        fontFamily = MonoFamily,
                        fontSize = 10.sp,
                        color = if (state.connectedRelayCount > 0) TeraPalette.Online else TeraPalette.Muted
                    )
                }
            },
            text = {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        text = "Custom relays take priority. Up to 3 sockets stay open to save battery; standby relays auto-rotate on failure.",
                        fontFamily = InterFamily,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = TeraPalette.Graphite
                    )
                    Spacer(Modifier.height(14.dp))

                    TeraTextField(
                        value = customRelayInput,
                        onValueChange = {
                            customRelayInput = it
                            relayError = null
                        },
                        label = "Add custom relay",
                        placeholder = "wss://relay.example.com",
                        backgroundColor = TeraPalette.Ground,
                        isMono = true,
                        trailingActionText = "Add",
                        onTrailingAction = {
                            val ok = vm.addCustomRelay(customRelayInput)
                            if (ok) {
                                customRelayInput = ""
                                relayError = null
                            } else {
                                relayError = "Enter a valid wss:// relay domain"
                            }
                        }
                    )
                    relayError?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, fontFamily = MonoFamily, fontSize = 10.sp, color = TeraPalette.Signal)
                    }

                    Spacer(Modifier.height(14.dp))
                    TeraHairline()

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        state.relays.forEach { item ->
                            RelayDialogRow(
                                item = item,
                                onToggleDefault = { en -> vm.setDefaultRelayEnabled(item.url, en) },
                                onRemoveCustom = { vm.removeCustomRelay(item.url) }
                            )
                            TeraHairline()
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "RESET DEFAULTS",
                            fontFamily = MonoFamily,
                            fontSize = 10.sp,
                            color = TeraPalette.Muted,
                            modifier = Modifier
                                .clickable {
                                    view.performClockTick()
                                    vm.resetRelaysToDefault()
                                }
                                .padding(vertical = 6.dp)
                        )
                        Text(
                            text = "RECONNECT",
                            fontFamily = MonoFamily,
                            fontSize = 10.sp,
                            color = TeraPalette.Signal,
                            modifier = Modifier
                                .clickable {
                                    view.performClockTick()
                                    vm.reconnectRelays()
                                }
                                .padding(vertical = 6.dp)
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showRelaysDialog = false }) {
                    Text("Done", color = TeraPalette.Ink, fontFamily = InterFamily, fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }

    // Rename Dialog
    if (showEditNameDialog) {
        AlertDialog(
            onDismissRequest = { showEditNameDialog = false },
            containerColor = TeraPalette.Surface,
            shape = Sharp2dp,
            title = { Text("Edit display name", fontFamily = NewsreaderFamily, fontSize = 22.sp, color = TeraPalette.Ink) },
            text = {
                TeraTextField(
                    value = editNameInput,
                    onValueChange = { if (it.length <= 28) editNameInput = it },
                    label = "Display name",
                    placeholder = "Your name",
                    backgroundColor = TeraPalette.Ground
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.updateDisplayName(editNameInput)
                    showEditNameDialog = false
                }) {
                    Text("Save", color = TeraPalette.Ink, fontFamily = InterFamily, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showEditNameDialog = false }) {
                    Text("Cancel", color = TeraPalette.Muted, fontFamily = InterFamily)
                }
            }
        )
    }

    // Encrypted Backup Action Picker
    if (showBackupDialog) {
        AlertDialog(
            onDismissRequest = { showBackupDialog = false },
            containerColor = TeraPalette.Surface,
            shape = Sharp2dp,
            title = { Text("Encrypted backup", fontFamily = NewsreaderFamily, fontSize = 22.sp, color = TeraPalette.Ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Backups are encrypted locally with Argon2id and AES-256-GCM (.tera v2).",
                        fontFamily = InterFamily,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = TeraPalette.Graphite
                    )
                    Spacer(Modifier.height(6.dp))
                    TeraPrimaryButton(
                        text = "Export .tera file",
                        onClick = {
                            showBackupDialog = false
                            exportLauncher.launch("tera-backup.tera")
                        },
                        modifier = Modifier.fillMaxWidth(),
                        height = 44.dp
                    )
                    TeraOutlineButton(
                        text = "Restore .tera file",
                        onClick = {
                            showBackupDialog = false
                            restoreLauncher.launch(arrayOf("*/*"))
                        },
                        modifier = Modifier.fillMaxWidth(),
                        height = 44.dp
                    )
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showBackupDialog = false }) {
                    Text("Close", color = TeraPalette.Muted, fontFamily = InterFamily)
                }
            }
        )
    }

    // Passphrase Prompt for SAF Export / Restore
    if (pendingExportUri != null || pendingRestoreUri != null) {
        val isExport = pendingExportUri != null
        AlertDialog(
            onDismissRequest = {
                pendingExportUri = null
                pendingRestoreUri = null
            },
            containerColor = TeraPalette.Surface,
            shape = Sharp2dp,
            title = {
                Text(
                    if (isExport) "Protect backup" else "Decrypt backup",
                    fontFamily = NewsreaderFamily,
                    fontSize = 22.sp,
                    color = TeraPalette.Ink
                )
            },
            text = {
                TeraTextField(
                    value = backupPassphrase,
                    onValueChange = { backupPassphrase = it },
                    label = "Passphrase",
                    placeholder = "Enter strong passphrase",
                    backgroundColor = TeraPalette.Ground
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val pass = backupPassphrase
                    if (pass.isBlank()) return@TextButton
                    if (isExport) {
                        val uri = pendingExportUri!!
                        pendingExportUri = null
                        val out = context.contentResolver.openOutputStream(uri)
                        if (out != null) {
                            vm.exportBackup(pass, out) { res ->
                                Toast.makeText(
                                    context,
                                    if (res.isSuccess) "Backup exported cleanly." else "Export failed.",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    } else {
                        val uri = pendingRestoreUri!!
                        pendingRestoreUri = null
                        val inp = context.contentResolver.openInputStream(uri)
                        if (inp != null) {
                            vm.restoreBackup(pass, inp) { res ->
                                Toast.makeText(
                                    context,
                                    if (res.isSuccess) "Backup restored." else "Wrong passphrase or invalid file.",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }) {
                    Text(if (isExport) "Export" else "Restore", color = TeraPalette.Ink, fontFamily = InterFamily, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingExportUri = null
                    pendingRestoreUri = null
                }) {
                    Text("Cancel", color = TeraPalette.Muted, fontFamily = InterFamily)
                }
            }
        )
    }

    // Optional App Lock PIN Setup Dialog
    if (showPinSetupDialog) {
        AlertDialog(
            onDismissRequest = { showPinSetupDialog = false },
            containerColor = TeraPalette.Surface,
            shape = Sharp2dp,
            title = { Text("Enable app lock", fontFamily = NewsreaderFamily, fontSize = 22.sp, color = TeraPalette.Ink) },
            text = {
                TeraTextField(
                    value = pinInput,
                    onValueChange = { v -> if (v.length <= 6 && v.all { it.isDigit() }) pinInput = v },
                    label = "6-digit PIN",
                    placeholder = "Enter 4–6 digits",
                    isMono = true,
                    backgroundColor = TeraPalette.Ground,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
                )
            },
            confirmButton = {
                TextButton(
                    enabled = pinInput.length in 4..6,
                    onClick = {
                        vm.enableAppLockWithPin(pinInput)
                        showPinSetupDialog = false
                    }
                ) {
                    Text("Enable", color = TeraPalette.Ink, fontFamily = InterFamily, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showPinSetupDialog = false }) {
                    Text("Cancel", color = TeraPalette.Muted, fontFamily = InterFamily)
                }
            }
        )
    }
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Column(Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp)
                .background(TeraPalette.Ground)
                .padding(horizontal = 24.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Text(
                text = title,
                fontFamily = MonoFamily,
                fontSize = 10.sp,
                letterSpacing = 0.8.sp,
                color = TeraPalette.Muted
            )
        }
        TeraHairline()
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    activeSwitchColor: androidx.compose.ui.graphics.Color,
    statusMarker: (@Composable () -> Unit)?,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                fontFamily = InterFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 14.5.sp,
                color = TeraPalette.Ink
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (statusMarker != null) {
                    statusMarker()
                    Spacer(Modifier.width(7.dp))
                }
                Text(
                    text = subtitle,
                    fontFamily = InterFamily,
                    fontSize = 12.5.sp,
                    color = TeraPalette.Graphite
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        TeraBlockSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            activeColor = activeSwitchColor
        )
    }
}

@Composable
private fun RelayDialogRow(
    item: RelayItemUi,
    onToggleDefault: (Boolean) -> Unit,
    onRemoveCustom: () -> Unit
) {
    val hostLabel = item.url.removePrefix("wss://").removePrefix("ws://")
    val (statusColor, outlined, statusLabel) = when (item.health) {
        RelayHealth.CONNECTED -> Triple(TeraPalette.Online, false, "Connected")
        RelayHealth.CONNECTING -> Triple(TeraPalette.Queued, false, "Connecting")
        RelayHealth.STANDBY -> Triple(TeraPalette.Muted, true, "Standby")
        RelayHealth.BACKOFF -> Triple(TeraPalette.Queued, true, "Retrying")
        RelayHealth.OFFLINE -> Triple(TeraPalette.Muted, true, if (item.enabled) "Offline" else "Disabled")
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        StatusSquareMarker(color = statusColor, size = 5.5.dp, outlined = outlined)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = hostLabel,
                fontFamily = MonoFamily,
                fontSize = 11.5.sp,
                color = if (item.enabled) TeraPalette.Ink else TeraPalette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = if (item.isCustom) "CUSTOM · $statusLabel" else statusLabel.uppercase(),
                fontFamily = MonoFamily,
                fontSize = 9.sp,
                color = if (item.isCustom) TeraPalette.Signal else TeraPalette.Muted
            )
        }
        Spacer(Modifier.width(8.dp))
        if (item.isCustom) {
            Text(
                text = "Remove",
                fontFamily = InterFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 11.5.sp,
                color = TeraPalette.Signal,
                modifier = Modifier
                    .clickable(onClick = onRemoveCustom)
                    .padding(horizontal = 4.dp, vertical = 4.dp)
            )
        } else {
            TeraBlockSwitch(
                checked = item.enabled,
                onCheckedChange = onToggleDefault,
                width = 36.dp,
                height = 20.dp
            )
        }
    }
}
