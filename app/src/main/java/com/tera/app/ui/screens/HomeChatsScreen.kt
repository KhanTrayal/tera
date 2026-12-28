package com.tera.app.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.tera.app.ui.components.DiamondBeaconIcon
import com.tera.app.ui.components.EmptyChatsView
import com.tera.app.ui.components.IcPlusVector
import com.tera.app.ui.components.IcSearchVector
import com.tera.app.ui.components.Sharp2dp
import com.tera.app.ui.components.StatusSquareMarker
import com.tera.app.ui.components.TeraAvatar
import com.tera.app.ui.components.TeraHairline
import com.tera.app.ui.components.TeraOutlineButton
import com.tera.app.ui.components.TeraTextField
import com.tera.app.ui.theme.InterFamily
import com.tera.app.ui.theme.MonoFamily
import com.tera.app.ui.theme.NewsreaderFamily
import com.tera.app.ui.theme.TeraMotion
import com.tera.app.ui.theme.TeraPalette
import com.tera.app.ui.theme.performClockTick
import com.tera.app.viewmodel.ChatRowUi
import com.tera.app.viewmodel.HomeViewModel

@Composable
fun HomeChatsScreen(
    onOpenChat: (String) -> Unit,
    onAddContact: () -> Unit,
    onGoToNearby: () -> Unit,
    vm: HomeViewModel = hiltViewModel()
) {
    val state by vm.uiState.collectAsState()
    val searchOpen by vm.isSearchOpen.collectAsState()
    val searchQuery by vm.searchQuery.collectAsState()
    val view = LocalView.current
    var longPressedRow by remember { mutableStateOf<ChatRowUi?>(null) }

    var fabRotationTarget by remember { mutableFloatStateOf(0f) }
    val fabRotationState = animateFloatAsState(
        targetValue = fabRotationTarget,
        animationSpec = TeraMotion.SpringSnappyFloat,
        label = "fab_rot"
    )
    val fabInteraction = remember { MutableInteractionSource() }
    val fabPressed by fabInteraction.collectIsPressedAsState()
    val fabScaleState = animateFloatAsState(
        targetValue = if (fabPressed) 0.94f else 1f,
        animationSpec = TeraMotion.SpringSnappyFloat,
        label = "fab_scale"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TeraPalette.Surface)
            .statusBarsPadding()
    ) {
        Column(Modifier.fillMaxSize()) {
            // Top Header (matches 02_Home_Chats)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 20.dp, top = 16.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "Chats",
                        fontFamily = NewsreaderFamily,
                        fontSize = 28.sp,
                        lineHeight = 32.sp,
                        color = TeraPalette.Ink
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        when {
                            state.isNearbyActive -> DiamondBeaconIcon(size = 6.dp, fillColor = TeraPalette.Signal)
                            state.isOnlineConnected -> StatusSquareMarker(color = TeraPalette.Online, size = 5.5.dp)
                            else -> StatusSquareMarker(color = TeraPalette.Muted, size = 5.5.dp, outlined = true)
                        }
                        Spacer(Modifier.width(7.dp))
                        Text(
                            text = state.statusText,
                            fontFamily = MonoFamily,
                            fontSize = 10.5.sp,
                            color = TeraPalette.Graphite
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(Sharp2dp)
                        .clickable {
                            view.performClockTick()
                            vm.toggleSearch()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    IcSearchVector(color = if (searchOpen) TeraPalette.Signal else TeraPalette.Ink)
                }
            }

            AnimatedVisibility(
                visible = searchOpen,
                enter = expandVertically(tween(200, easing = TeraMotion.EaseExpoOut)) + fadeIn(tween(160)),
                exit = shrinkVertically(tween(180, easing = TeraMotion.EaseExpoOut)) + fadeOut(tween(120))
            ) {
                Box(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 12.dp)) {
                    TeraTextField(
                        value = searchQuery,
                        onValueChange = vm::onSearchQueryChange,
                        label = "Search chats",
                        placeholder = "Filter by name...",
                        backgroundColor = TeraPalette.Ground,
                        borderColor = TeraPalette.Hairline
                    )
                }
            }

            TeraHairline()

            if (state.chats.isEmpty() && searchQuery.isBlank()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    EmptyChatsView(
                        onAddContact = onAddContact,
                        onFindNearby = onGoToNearby
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 96.dp)
                ) {
                    itemsIndexed(
                        items = state.chats,
                        key = { _, row -> row.pubkeyHex },
                        contentType = { _, _ -> "chat_row" }
                    ) { index, row ->
                        val isLast = index == state.chats.lastIndex
                        ChatListRow(
                            row = row,
                            isLast = isLast,
                            onClick = { onOpenChat(row.pubkeyHex) },
                            onLongClick = {
                                view.performClockTick()
                                longPressedRow = row
                            },
                            modifier = Modifier.animateItem()
                        )
                    }
                }
            }
        }

        // Sharp 48x48dp square + FAB (GPU graphicsLayer only, 0 recompositions)
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 24.dp, bottom = 20.dp)
                .size(48.dp)
                .graphicsLayer {
                    val s = fabScaleState.value
                    scaleX = s
                    scaleY = s
                }
                .clip(Sharp2dp)
                .background(TeraPalette.Ink)
                .clickable(
                    interactionSource = fabInteraction,
                    indication = null
                ) {
                    view.performClockTick()
                    fabRotationTarget += 90f
                    onAddContact()
                },
            contentAlignment = Alignment.Center
        ) {
            IcPlusVector(
                color = TeraPalette.Surface,
                size = 16.dp,
                modifier = Modifier.graphicsLayer { rotationZ = fabRotationState.value }
            )
        }
    }

    // Long-press quick utility dialog on a chat row (Mark read / Clear chat / Delete contact)
    longPressedRow?.let { row ->
        AlertDialog(
            onDismissRequest = { longPressedRow = null },
            containerColor = TeraPalette.Surface,
            shape = Sharp2dp,
            title = { Text(row.displayName, fontFamily = NewsreaderFamily, fontSize = 21.sp, color = TeraPalette.Ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (row.unreadCount > 0) {
                        TeraOutlineButton(
                            text = "Mark as read",
                            onClick = {
                                vm.markRead(row.pubkeyHex)
                                longPressedRow = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                            height = 42.dp
                        )
                    }
                    TeraOutlineButton(
                        text = "Clear chat history",
                        onClick = {
                            vm.clearConversation(row.pubkeyHex)
                            longPressedRow = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        height = 42.dp
                    )
                    TeraOutlineButton(
                        text = "Delete contact",
                        borderColor = TeraPalette.Signal,
                        textColor = TeraPalette.Signal,
                        onClick = {
                            vm.deleteContact(row.pubkeyHex)
                            longPressedRow = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        height = 42.dp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { longPressedRow = null }) {
                    Text("Close", color = TeraPalette.Muted, fontFamily = InterFamily)
                }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatListRow(
    row: ChatRowUi,
    isLast: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TeraAvatar(
                initials = row.initials,
                colorHex = row.avatarColorHex,
                size = 46.dp,
                isNearbyActive = row.isNearby,
                isOnline = row.isOnline
            )

            Spacer(Modifier.width(14.dp))

            Column(Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = row.displayName,
                            fontFamily = InterFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            color = TeraPalette.Ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (row.isNearby && row.nearbyDistanceLabel != null) {
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = row.nearbyDistanceLabel,
                                fontFamily = MonoFamily,
                                fontSize = 10.sp,
                                color = TeraPalette.Signal
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = row.timeLabel,
                        fontFamily = MonoFamily,
                        fontSize = 10.sp,
                        color = TeraPalette.Muted
                    )
                }

                Spacer(Modifier.height(5.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = row.lastMessagePreview,
                        fontFamily = InterFamily,
                        fontSize = 13.5.sp,
                        color = TeraPalette.Graphite,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )

                    if (row.unreadCount > 0) {
                        Spacer(Modifier.width(10.dp))
                        Box(
                            modifier = Modifier
                                .size(width = 20.dp, height = 19.dp)
                                .clip(Sharp2dp)
                                .background(if (row.isNearby) TeraPalette.Signal else TeraPalette.Ink),
                            contentAlignment = Alignment.Center
                        ) {
                            AnimatedContent(
                                targetState = row.unreadCount,
                                transitionSpec = {
                                    (slideInVertically { -it } + fadeIn(tween(160))) togetherWith
                                        (slideOutVertically { it } + fadeOut(tween(120)))
                                },
                                label = "unread_roll"
                            ) { count ->
                                Text(
                                    text = if (count > 99) "99" else count.toString(),
                                    fontFamily = MonoFamily,
                                    fontSize = 10.sp,
                                    color = TeraPalette.Surface
                                )
                            }
                        }
                    }
                }
            }
        }

        TeraHairline(
            modifier = if (isLast) Modifier else Modifier.padding(start = 84.dp, end = 24.dp)
        )
    }
}
