package com.tera.app.ui.screens

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.tera.app.nearby.IncomingNearbyRequest
import com.tera.app.nearby.NearbyPeer
import com.tera.app.nearby.NearbyPermissionHelper
import com.tera.app.nearby.PeerLinkState
import com.tera.app.ui.components.HorizontalProximityField
import com.tera.app.ui.components.IcBluetoothVector
import com.tera.app.ui.components.IcWifiVector
import com.tera.app.ui.components.NearbyPermissionCard
import com.tera.app.ui.components.Sharp2dp
import com.tera.app.ui.components.SignalBarsIcon
import com.tera.app.ui.components.TeraAvatar
import com.tera.app.ui.components.TeraBlockSwitch
import com.tera.app.ui.components.TeraHairline
import com.tera.app.ui.components.TeraOutlineButton
import com.tera.app.ui.components.TeraPrimaryButton
import com.tera.app.ui.theme.InterFamily
import com.tera.app.ui.theme.MonoFamily
import com.tera.app.ui.theme.NewsreaderFamily
import com.tera.app.ui.theme.TeraPalette
import com.tera.app.ui.theme.performClockTick
import com.tera.app.ui.theme.teraClickable
import com.tera.app.viewmodel.NearbyViewModel

@Composable
fun NearbyRadarScreen(
    isActiveTab: Boolean = true,
    onOpenChat: (String) -> Unit,
    vm: NearbyViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val view = LocalView.current
    val nearbyEnabled by vm.nearbyEnabled.collectAsState()
    val peers by vm.peers.collectAsState()
    val incomingRequests by vm.incomingRequests.collectAsState()
    val sentRequestHashes by vm.sentRequestHashes.collectAsState()
    val busyPeerHashes by vm.busyPeerHashes.collectAsState()
    val statusBanner by vm.statusBanner.collectAsState()
    val readiness by vm.radioReadiness.collectAsState()

    val hasPermissions = readiness.hasPermissions
    val needsLocationToggle = readiness.needsLocationToggle
    val btEnabled = readiness.btEnabled
    val wifiEnabled = readiness.wifiEnabled

    DisposableEffect(Unit) {
        onDispose {
            vm.setScreenVisible(false)
        }
    }

    val btEnableLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        vm.onPermissionsOrHardwareChanged()
    }

    val wifiEnableLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        vm.onPermissionsOrHardwareChanged()
    }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        vm.onPermissionsOrHardwareChanged()
        if (NearbyPermissionHelper.hasNearbyPermissions(context) && nearbyEnabled && isActiveTab) {
            vm.setNearbyEnabled(true)
            vm.refreshRadios()
            vm.setScreenVisible(true)
        }
    }

    LaunchedEffect(isActiveTab) {
        if (isActiveTab) {
            vm.onPermissionsOrHardwareChanged()
        }
        vm.setScreenVisible(isActiveTab)
    }

    val activeScanning = isActiveTab && nearbyEnabled && hasPermissions && !needsLocationToggle && (btEnabled || wifiEnabled)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TeraPalette.Surface)
            .statusBarsPadding()
    ) {
        // Header: Nearby | Bluetooth & Wi-Fi · Offline  + Master Vermilion Block Switch
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "Nearby",
                    fontFamily = NewsreaderFamily,
                    fontSize = 28.sp,
                    lineHeight = 32.sp,
                    color = TeraPalette.Ink
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Bluetooth & Wi-Fi · Offline",
                    fontFamily = MonoFamily,
                    fontSize = 10.5.sp,
                    color = TeraPalette.Graphite
                )
            }
            TeraBlockSwitch(
                checked = nearbyEnabled,
                onCheckedChange = { enabled ->
                    vm.setNearbyEnabled(enabled)
                    if (enabled && !hasPermissions) {
                        permLauncher.launch(NearbyPermissionHelper.requiredNearbyPermissions())
                    }
                },
                activeColor = TeraPalette.Signal,
                width = 46.dp,
                height = 26.dp
            )
        }

        TeraHairline()

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp)
        ) {
            // Crisp Monochrome Inline Feedback Banner (replaces unreadable system Toast)
            statusBanner?.let { msg ->
                item(key = "status_banner") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(TeraPalette.Ground)
                            .padding(horizontal = 24.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .background(TeraPalette.Signal)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = msg,
                            fontFamily = InterFamily,
                            fontSize = 12.5.sp,
                            color = TeraPalette.Ink
                        )
                    }
                    TeraHairline()
                }
            }

            // Explicit Incoming Connection Requests (Accept / Decline)
            if (incomingRequests.isNotEmpty()) {
                items(items = incomingRequests, key = { "req_${it.pubkeyHex}" }) { req ->
                    IncomingNearbyRequestCard(
                        req = req,
                        onAccept = { vm.acceptRequest(req, onOpenChat) },
                        onDecline = { vm.declineRequest(req) },
                        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp)
                    )
                }
            }

            if (!hasPermissions) {
                item(key = "perm_card") {
                    Box(Modifier.padding(horizontal = 24.dp, vertical = 20.dp)) {
                        NearbyPermissionCard(
                            onAllow = {
                                permLauncher.launch(NearbyPermissionHelper.requiredNearbyPermissions())
                            }
                        )
                    }
                }
            } else if (needsLocationToggle) {
                item(key = "loc_card") {
                    Box(Modifier.padding(horizontal = 24.dp, vertical = 20.dp)) {
                        NearbyPermissionCard(
                            title = "Location services required",
                            description = "Android 8–11 requires system Location Services to be enabled for offline Bluetooth discovery.",
                            buttonText = "Open settings",
                            onAllow = {
                                context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                            }
                        )
                    }
                }
            }

            // Compact 1-tap Radio Readiness Strip (Bluetooth & Wi-Fi status)
            if (hasPermissions && nearbyEnabled && (!btEnabled || !wifiEnabled)) {
                item(key = "radio_readiness") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 24.dp, end = 24.dp, top = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (!btEnabled) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(Sharp2dp)
                                    .background(TeraPalette.Ground)
                                    .border(1.dp, TeraPalette.Signal, Sharp2dp)
                                    .clickable {
                                        view.performClockTick()
                                        runCatching {
                                            btEnableLauncher.launch(NearbyPermissionHelper.createEnableBluetoothIntent())
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                IcBluetoothVector(color = TeraPalette.Signal, size = 14.dp)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Turn on BT",
                                    fontFamily = MonoFamily,
                                    fontSize = 10.sp,
                                    color = TeraPalette.Ink
                                )
                            }
                        }
                        if (!wifiEnabled) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(Sharp2dp)
                                    .background(TeraPalette.Ground)
                                    .border(1.dp, TeraPalette.Ink, Sharp2dp)
                                    .clickable {
                                        view.performClockTick()
                                        runCatching {
                                            wifiEnableLauncher.launch(NearbyPermissionHelper.createEnableWifiIntent())
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                IcWifiVector(color = TeraPalette.Ink, size = 14.dp)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Turn on Wi-Fi",
                                    fontFamily = MonoFamily,
                                    fontSize = 10.sp,
                                    color = TeraPalette.Ink
                                )
                            }
                        }
                    }
                }
            }

            // Architectural Horizontal Proximity Field
            item(key = "proximity_field") {
                Box(Modifier.padding(horizontal = 24.dp, vertical = 20.dp)) {
                    HorizontalProximityField(
                        isScanning = activeScanning,
                        peers = peers
                    )
                }
            }

            // IN RANGE section header
            item(key = "in_range_header") {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        text = "IN RANGE",
                        fontFamily = MonoFamily,
                        fontSize = 10.sp,
                        letterSpacing = 0.8.sp,
                        color = TeraPalette.Muted,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
                    )
                    TeraHairline()
                }
            }

            if (peers.isEmpty()) {
                item(key = "empty_nearby") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 32.dp)
                    ) {
                        Text(
                            text = if (activeScanning) {
                                "Listening for nearby Tera devices over Bluetooth and local Wi-Fi."
                            } else {
                                "Nearby offline mode is paused. Toggle on to chat within range without internet."
                            },
                            fontFamily = InterFamily,
                            fontSize = 13.sp,
                            lineHeight = 19.sp,
                            color = TeraPalette.Muted
                        )
                    }
                }
            } else {
                itemsIndexed(
                    items = peers,
                    key = { _, peer -> peer.id },
                    contentType = { _, _ -> "nearby_peer" }
                ) { index, peer ->
                    val hash = peer.shortHashHex.lowercase()
                    val isPending = !peer.isContact && sentRequestHashes.contains(hash)
                    val isSending = busyPeerHashes.contains(hash)
                    NearbyPeerRow(
                        peer = peer,
                        isPendingRequest = isPending,
                        isSendingRequest = isSending,
                        isLast = index == peers.lastIndex,
                        onAction = { vm.onPeerAction(peer = peer, onOpenChat = onOpenChat) },
                        modifier = Modifier.animateItem()
                    )
                }
            }
        }
    }
}

@Composable
fun IncomingNearbyRequestCard(
    req: IncomingNearbyRequest,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(Sharp2dp)
            .background(TeraPalette.Surface)
            .border(1.dp, TeraPalette.Ink, Sharp2dp)
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(3.dp)
                .background(TeraPalette.Signal)
        )
        Column(Modifier.padding(16.dp)) {
            Text(
                text = "NEARBY REQUEST",
                fontFamily = MonoFamily,
                fontSize = 9.5.sp,
                letterSpacing = 0.8.sp,
                color = TeraPalette.Signal
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "${req.displayName} wants to connect nearby",
                fontFamily = InterFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.5.sp,
                color = TeraPalette.Ink
            )
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TeraPrimaryButton(
                    text = "Accept",
                    onClick = onAccept,
                    modifier = Modifier.weight(1f),
                    height = 38.dp
                )
                TeraOutlineButton(
                    text = "Decline",
                    borderColor = TeraPalette.BorderStrong,
                    textColor = TeraPalette.Graphite,
                    onClick = onDecline,
                    modifier = Modifier.weight(1f),
                    height = 38.dp
                )
            }
        }
    }
}

@Composable
private fun NearbyPeerRow(
    peer: NearbyPeer,
    isPendingRequest: Boolean,
    isSendingRequest: Boolean,
    isLast: Boolean,
    onAction: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isConnected = peer.linkState == PeerLinkState.CONNECTED
    val isUnknown = !peer.isContact

    val btIconColor = when {
        peer.isBluetoothPreferred -> TeraPalette.Signal
        peer.btSignalBars > 0 -> TeraPalette.Graphite
        else -> TeraPalette.BorderStrong
    }
    val wifiIconColor = when {
        peer.isWifiPreferred -> TeraPalette.Signal
        peer.wifiSignalBars > 0 -> TeraPalette.Graphite
        else -> TeraPalette.BorderStrong
    }
    val statusText = "${peer.transportLabel} · ${peer.distanceLabel}"

    Column(modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TeraAvatar(
                initials = peer.initials,
                colorHex = peer.avatarColorHex,
                size = 44.dp
            )
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = peer.displayName,
                    fontFamily = InterFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    color = TeraPalette.Ink
                )
                Spacer(Modifier.height(5.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IcBluetoothVector(color = btIconColor, size = 12.dp)
                    Spacer(Modifier.width(5.dp))
                    IcWifiVector(color = wifiIconColor, size = 12.dp)
                    Spacer(Modifier.width(8.dp))
                    SignalBarsIcon(
                        bars = peer.signalBars,
                        activeColor = if (isConnected) TeraPalette.Signal else TeraPalette.Ink
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = statusText,
                        fontFamily = MonoFamily,
                        fontSize = 10.sp,
                        color = if (isConnected) TeraPalette.Signal else TeraPalette.Graphite
                    )
                }
            }

            // Contextual action button: Chat (solid/outline) | Pending (stone) | Sending | Add (Vermilion border)
            val btnBg = when {
                isConnected && !isUnknown -> TeraPalette.Ink
                isPendingRequest || isSendingRequest -> TeraPalette.Ground
                else -> TeraPalette.Surface
            }
            val btnText = when {
                !isUnknown -> "Chat"
                isSendingRequest -> "..."
                isPendingRequest -> "Pending"
                else -> "Add"
            }
            val btnTextColor = when {
                isConnected && !isUnknown -> TeraPalette.Surface
                isPendingRequest || isSendingRequest -> TeraPalette.Graphite
                isUnknown -> TeraPalette.Signal
                else -> TeraPalette.Ink
            }
            val btnBorder = when {
                isConnected && !isUnknown -> null
                isPendingRequest || isSendingRequest -> TeraPalette.Hairline
                isUnknown -> TeraPalette.Signal
                else -> TeraPalette.BorderStrong
            }

            Box(
                modifier = Modifier
                    .size(width = 76.dp, height = 34.dp)
                    .clip(Sharp2dp)
                    .background(btnBg)
                    .then(if (btnBorder != null) Modifier.border(1.dp, btnBorder, Sharp2dp) else Modifier)
                    .teraClickable(enabled = !isSendingRequest, onClick = onAction),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = btnText,
                    fontFamily = InterFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 12.5.sp,
                    color = btnTextColor
                )
            }
        }
        TeraHairline(
            modifier = if (isLast) Modifier else Modifier.padding(start = 82.dp, end = 24.dp)
        )
    }
}
