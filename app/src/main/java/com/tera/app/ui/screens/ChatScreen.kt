package com.tera.app.ui.screens

import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.tera.app.data.DeliveryState
import com.tera.app.nearby.NearbyTransportKind
import com.tera.app.ui.components.DiamondBeaconIcon
import com.tera.app.ui.components.IcBackChevronVector
import com.tera.app.ui.components.IcBluetoothVector
import com.tera.app.ui.components.IcMoreSquareDots
import com.tera.app.ui.components.IcSendArrowVector
import com.tera.app.ui.components.IcWifiVector
import com.tera.app.ui.components.Sharp2dp
import com.tera.app.ui.components.StatusSquareMarker
import com.tera.app.ui.components.TeraAvatar
import com.tera.app.ui.components.TeraHairline
import com.tera.app.ui.components.TeraOutlineButton
import com.tera.app.ui.components.TeraPrimaryButton
import com.tera.app.ui.components.TeraTextField
import com.tera.app.ui.theme.InterFamily
import com.tera.app.ui.theme.MonoFamily
import com.tera.app.ui.theme.NewsreaderFamily
import com.tera.app.ui.theme.TeraMotion
import com.tera.app.ui.theme.TeraPalette
import com.tera.app.ui.theme.performClockTick
import com.tera.app.ui.theme.rememberAnimationsEnabled
import com.tera.app.ui.theme.teraClickable
import com.tera.app.viewmodel.ChatMessageUi
import com.tera.app.viewmodel.ChatViewModel
import kotlinx.coroutines.launch

private val SentBubbleShape = RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp, bottomEnd = 0.dp, bottomStart = 6.dp)
private val ReceivedBubbleShape = RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp, bottomEnd = 6.dp, bottomStart = 0.dp)

@Composable
fun ChatScreen(
    onBack: () -> Unit,
    vm: ChatViewModel = hiltViewModel()
) {
    val state by vm.uiState.collectAsState()
    val listState = rememberLazyListState()
    var input by remember { mutableStateOf("") }
    var menuExpanded by remember { mutableStateOf(false) }

    // Practical utility dialog states
    var selectedMessage by remember { mutableStateOf<ChatMessageUi?>(null) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameInput by remember { mutableStateOf("") }
    var showSafetyDialog by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var showDeleteContactConfirm by remember { mutableStateOf(false) }

    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val animEnabled = rememberAnimationsEnabled()
    val arrowFlyX = remember { Animatable(0f) }
    val flyPx = with(LocalDensity.current) { 6.dp.toPx() }

    LaunchedEffect(state.messages.size) {
        if (state.messages.isNotEmpty()) {
            listState.animateScrollToItem(state.messages.lastIndex)
            vm.markRead()
        }
    }

    fun triggerSend() {
        val text = input.trim()
        if (text.isEmpty()) return
        vm.send(text)
        input = ""
        view.performClockTick()
        if (animEnabled) {
            scope.launch {
                arrowFlyX.animateTo(flyPx, tween(90, easing = TeraMotion.EaseExpoOut))
                arrowFlyX.snapTo(-flyPx)
                arrowFlyX.animateTo(0f, tween(140, easing = TeraMotion.EaseExpoOut))
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TeraPalette.Ground)
    ) {
        // White Top Header with Single Active Transport Indicator (BT or Wi-Fi or Online)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(TeraPalette.Surface)
                .statusBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(Sharp2dp)
                        .clickable {
                            view.performClockTick()
                            onBack()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    IcBackChevronVector()
                }

                Spacer(Modifier.width(8.dp))

                TeraAvatar(
                    initials = state.initials,
                    colorHex = state.avatarColorHex,
                    size = 38.dp
                )

                Spacer(Modifier.width(12.dp))

                Column(Modifier.weight(1f)) {
                    Text(
                        text = state.displayName,
                        fontFamily = InterFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.5.sp,
                        color = TeraPalette.Ink
                    )
                    Spacer(Modifier.height(2.dp))
                    // Quiet vertical AnimatedContent ticker showing the SINGLE active link
                    AnimatedContent(
                        targetState = Triple(state.routeStatusText, state.activeTransportKind, state.isOnlineRoute),
                        transitionSpec = {
                            (slideInVertically { it / 2 } + fadeIn(tween(180))) togetherWith
                                (slideOutVertically { -it / 2 } + fadeOut(tween(140)))
                        },
                        label = "header_route_ticker"
                    ) { (label, activeKind, isOnline) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            when (activeKind) {
                                NearbyTransportKind.BLE_L2CAP, NearbyTransportKind.BLE_GATT -> {
                                    IcBluetoothVector(color = TeraPalette.Signal, size = 11.dp)
                                }
                                NearbyTransportKind.WIFI_DIRECT, NearbyTransportKind.LAN_WIFI -> {
                                    IcWifiVector(color = TeraPalette.Signal, size = 11.dp)
                                }
                                null -> {
                                    if (isOnline) {
                                        StatusSquareMarker(color = TeraPalette.Online, size = 5.dp)
                                    } else {
                                        StatusSquareMarker(color = TeraPalette.Muted, size = 5.dp, outlined = true)
                                    }
                                }
                            }
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = label,
                                fontFamily = MonoFamily,
                                fontSize = 10.sp,
                                color = if (activeKind != null) TeraPalette.Signal else TeraPalette.Graphite
                            )
                        }
                    }
                }

                Box {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(Sharp2dp)
                            .clickable {
                                view.performClockTick()
                                menuExpanded = true
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        IcMoreSquareDots()
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        containerColor = TeraPalette.Surface
                    ) {
                        DropdownMenuItem(
                            text = { Text("Rename contact", fontFamily = InterFamily, fontSize = 13.5.sp, color = TeraPalette.Ink) },
                            onClick = {
                                menuExpanded = false
                                renameInput = state.displayName
                                showRenameDialog = true
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Copy invite key", fontFamily = InterFamily, fontSize = 13.5.sp, color = TeraPalette.Ink) },
                            onClick = {
                                menuExpanded = false
                                clipboard.setText(AnnotatedString(state.peerNpub))
                                Toast.makeText(context, "Contact key copied", Toast.LENGTH_SHORT).show()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Verify safety code", fontFamily = InterFamily, fontSize = 13.5.sp, color = TeraPalette.Ink) },
                            onClick = {
                                menuExpanded = false
                                showSafetyDialog = true
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Clear chat history", fontFamily = InterFamily, fontSize = 13.5.sp, color = TeraPalette.Graphite) },
                            onClick = {
                                menuExpanded = false
                                showClearConfirm = true
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Delete contact", fontFamily = InterFamily, fontSize = 13.5.sp, color = TeraPalette.Signal) },
                            onClick = {
                                menuExpanded = false
                                showDeleteContactConfirm = true
                            }
                        )
                    }
                }
            }
            TeraHairline()
        }

        // Message List
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "e2e_header") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "End-to-end encrypted  ·  Hybrid PQ",
                        fontFamily = MonoFamily,
                        fontSize = 10.sp,
                        letterSpacing = 0.4.sp,
                        color = TeraPalette.Muted
                    )
                }
            }

            items(
                items = state.messages,
                key = { it.id },
                contentType = { if (it.isOwn) "sent" else "recv" }
            ) { msg ->
                ChatBubbleItem(
                    msg = msg,
                    onLongPress = {
                        view.performClockTick()
                        selectedMessage = msg
                    },
                    modifier = Modifier.animateItem(
                        fadeInSpec = tween(TeraMotion.DURATION_MESSAGE_MS, easing = TeraMotion.EaseExpoOut),
                        placementSpec = TeraMotion.springSnappy()
                    )
                )
            }
        }

        // Seamless 1:1 IME-tracked Composer Bar
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(TeraPalette.Surface)
                .navigationBarsPadding()
                .imePadding()
        ) {
            TeraHairline()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(Sharp2dp)
                        .background(TeraPalette.Ground)
                        .border(1.dp, TeraPalette.Hairline, Sharp2dp)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    BasicTextField(
                        value = input,
                        onValueChange = { input = it },
                        maxLines = 4,
                        textStyle = TextStyle(
                            color = TeraPalette.Ink,
                            fontFamily = InterFamily,
                            fontSize = 14.sp,
                            lineHeight = 20.sp
                        ),
                        cursorBrush = SolidColor(TeraPalette.Signal),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { triggerSend() }),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (input.isEmpty()) {
                        Text(
                            text = "Message...",
                            fontFamily = InterFamily,
                            fontSize = 14.sp,
                            color = TeraPalette.Muted
                        )
                    }
                }

                val canSend = input.isNotBlank()
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(Sharp2dp)
                        .background(if (canSend) TeraPalette.Ink else TeraPalette.Stone)
                        .teraClickable(enabled = canSend, pressedScale = 0.94f, haptic = false) {
                            triggerSend()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    IcSendArrowVector(
                        color = if (canSend) TeraPalette.Surface else TeraPalette.Muted,
                        size = 16.dp,
                        modifier = Modifier.graphicsLayer { translationX = arrowFlyX.value }
                    )
                }
            }
        }
    }

    // Long-Press Message Action Dialog (Copy / Retry / Delete)
    selectedMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = { selectedMessage = null },
            containerColor = TeraPalette.Surface,
            shape = Sharp2dp,
            title = { Text("Message", fontFamily = NewsreaderFamily, fontSize = 21.sp, color = TeraPalette.Ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    TeraOutlineButton(
                        text = "Copy text",
                        onClick = {
                            clipboard.setText(AnnotatedString(msg.text))
                            selectedMessage = null
                            Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        height = 42.dp
                    )
                    if (msg.isOwn && msg.deliveryState == DeliveryState.QUEUED) {
                        TeraPrimaryButton(
                            text = "Retry send now",
                            onClick = {
                                vm.retryMessage(msg.id)
                                selectedMessage = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                            height = 42.dp
                        )
                    }
                    TeraOutlineButton(
                        text = "Delete message",
                        borderColor = TeraPalette.Signal,
                        textColor = TeraPalette.Signal,
                        onClick = {
                            vm.deleteMessage(msg.id)
                            selectedMessage = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        height = 42.dp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { selectedMessage = null }) {
                    Text("Close", color = TeraPalette.Muted, fontFamily = InterFamily)
                }
            }
        )
    }

    // Rename Contact Dialog
    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            containerColor = TeraPalette.Surface,
            shape = Sharp2dp,
            title = { Text("Rename contact", fontFamily = NewsreaderFamily, fontSize = 21.sp, color = TeraPalette.Ink) },
            text = {
                TeraTextField(
                    value = renameInput,
                    onValueChange = { if (it.length <= 28) renameInput = it },
                    label = "Display name",
                    placeholder = "Contact name",
                    backgroundColor = TeraPalette.Ground
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.renameContact(renameInput)
                    showRenameDialog = false
                }) {
                    Text("Save", color = TeraPalette.Ink, fontFamily = InterFamily, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) {
                    Text("Cancel", color = TeraPalette.Muted, fontFamily = InterFamily)
                }
            }
        )
    }

    // Safety Code Verification Dialog
    if (showSafetyDialog) {
        AlertDialog(
            onDismissRequest = { showSafetyDialog = false },
            containerColor = TeraPalette.Surface,
            shape = Sharp2dp,
            title = { Text("Safety code", fontFamily = NewsreaderFamily, fontSize = 21.sp, color = TeraPalette.Ink) },
            text = {
                Column {
                    Text(
                        text = "Compare this code in person with ${state.displayName}. Matching numbers confirm end-to-end encryption.",
                        fontFamily = InterFamily,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = TeraPalette.Graphite
                    )
                    Spacer(Modifier.height(16.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(Sharp2dp)
                            .background(TeraPalette.Ground)
                            .border(1.dp, TeraPalette.Hairline, Sharp2dp)
                            .padding(vertical = 14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = state.safetyCode,
                            fontFamily = MonoFamily,
                            fontSize = 18.sp,
                            letterSpacing = 1.6.sp,
                            color = TeraPalette.Ink
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSafetyDialog = false }) {
                    Text("Done", color = TeraPalette.Ink, fontFamily = InterFamily, fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }

    // Clear Chat Confirmation
    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            containerColor = TeraPalette.Surface,
            shape = Sharp2dp,
            title = { Text("Clear chat history?", fontFamily = NewsreaderFamily, fontSize = 21.sp, color = TeraPalette.Ink) },
            text = {
                Text(
                    text = "Deletes all local messages with ${state.displayName}. The contact stays saved.",
                    fontFamily = InterFamily,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = TeraPalette.Graphite
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.clearConversation()
                    showClearConfirm = false
                }) {
                    Text("Clear", color = TeraPalette.Signal, fontFamily = InterFamily, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("Cancel", color = TeraPalette.Muted, fontFamily = InterFamily)
                }
            }
        )
    }

    // Delete Contact Confirmation
    if (showDeleteContactConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteContactConfirm = false },
            containerColor = TeraPalette.Surface,
            shape = Sharp2dp,
            title = { Text("Delete contact?", fontFamily = NewsreaderFamily, fontSize = 21.sp, color = TeraPalette.Ink) },
            text = {
                Text(
                    text = "Removes ${state.displayName}, all local chat history, and encryption session keys from this device.",
                    fontFamily = InterFamily,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = TeraPalette.Graphite
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteContactConfirm = false
                    vm.deleteContact(onDeleted = onBack)
                }) {
                    Text("Delete", color = TeraPalette.Signal, fontFamily = InterFamily, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteContactConfirm = false }) {
                    Text("Cancel", color = TeraPalette.Muted, fontFamily = InterFamily)
                }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatBubbleItem(
    msg: ChatMessageUi,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isQueued = msg.isOwn && msg.deliveryState == DeliveryState.QUEUED

    val bubbleBg by animateColorAsState(
        targetValue = when {
            !msg.isOwn -> TeraPalette.Surface
            isQueued -> TeraPalette.Stone
            else -> TeraPalette.Ink
        },
        animationSpec = tween(TeraMotion.DURATION_MORPH_MS, easing = TeraMotion.EaseExpoOut),
        label = "bubble_bg_morph"
    )
    val textColor by animateColorAsState(
        targetValue = when {
            !msg.isOwn -> TeraPalette.Ink
            isQueued -> TeraPalette.Graphite
            else -> TeraPalette.Surface
        },
        animationSpec = tween(TeraMotion.DURATION_MORPH_MS, easing = TeraMotion.EaseExpoOut),
        label = "bubble_text_morph"
    )
    val metaColor by animateColorAsState(
        targetValue = when {
            !msg.isOwn -> TeraPalette.Muted
            isQueued -> TeraPalette.Graphite
            else -> TeraPalette.Muted
        },
        animationSpec = tween(TeraMotion.DURATION_MORPH_MS, easing = TeraMotion.EaseExpoOut),
        label = "bubble_meta_morph"
    )

    val shape = if (msg.isOwn) SentBubbleShape else ReceivedBubbleShape
    val showBorder = !msg.isOwn || isQueued

    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = if (msg.isOwn) Alignment.CenterEnd else Alignment.CenterStart
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 120.dp, max = 282.dp)
                .clip(shape)
                .background(bubbleBg)
                .then(if (showBorder) Modifier.border(1.dp, TeraPalette.Hairline, shape) else Modifier)
                .combinedClickable(
                    onClick = {},
                    onLongClick = onLongPress
                )
                .padding(horizontal = 14.dp, vertical = 11.dp)
        ) {
            Text(
                text = msg.text,
                fontFamily = InterFamily,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = textColor
            )
            Spacer(Modifier.height(7.dp))

            AnimatedContent(
                targetState = msg.deliveryState,
                transitionSpec = {
                    (slideInVertically { it / 2 } + fadeIn(tween(180))) togetherWith
                        (slideOutVertically { -it / 2 } + fadeOut(tween(130)))
                },
                label = "route_tick_roll",
                modifier = Modifier.align(if (msg.isOwn) Alignment.End else Alignment.Start)
            ) { state ->
                val isBt = state == DeliveryState.SENT_NEARBY_BT || state == DeliveryState.RECEIVED_NEARBY_BT
                val isWifi = state == DeliveryState.SENT_NEARBY_WIFI || state == DeliveryState.RECEIVED_NEARBY_WIFI
                val isGenericNearby = state == DeliveryState.SENT_NEARBY || state == DeliveryState.RECEIVED_NEARBY
                val isOnline = state == DeliveryState.SENT_ONLINE || state == DeliveryState.RECEIVED_ONLINE

                val routeName = when {
                    isBt -> "BT"
                    isWifi -> "Wi-Fi"
                    isGenericNearby -> "Nearby"
                    isOnline -> "Online"
                    else -> "Queued"
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    when {
                        isBt -> IcBluetoothVector(color = TeraPalette.Signal, size = 10.dp)
                        isWifi -> IcWifiVector(color = TeraPalette.Signal, size = 10.dp)
                        isGenericNearby -> DiamondBeaconIcon(size = 5.5.dp, fillColor = TeraPalette.Signal)
                        isOnline -> StatusSquareMarker(color = TeraPalette.Online, size = 5.dp)
                        else -> StatusSquareMarker(color = TeraPalette.Queued, size = 5.dp)
                    }
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = "${msg.timeLabel} · $routeName",
                        fontFamily = MonoFamily,
                        fontSize = 9.5.sp,
                        color = metaColor
                    )
                }
            }
        }
    }
}
