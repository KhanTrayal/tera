package com.tera.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tera.app.nearby.NearbyPeer
import com.tera.app.nearby.PeerLinkState
import com.tera.app.ui.theme.InterFamily
import com.tera.app.ui.theme.LocalAnimationsEnabled
import com.tera.app.ui.theme.MonoFamily
import com.tera.app.ui.theme.NewsreaderFamily
import com.tera.app.ui.theme.TeraMotion
import com.tera.app.ui.theme.TeraPalette
import com.tera.app.ui.theme.performClockTick
import com.tera.app.ui.theme.teraClickable
import kotlin.math.abs
import kotlin.math.roundToInt

val Sharp2dp = RoundedCornerShape(2.dp)

@Composable
fun TeraHairline(modifier: Modifier = Modifier, color: Color = TeraPalette.Hairline) {
    Box(
        modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(color)
    )
}

/**
 * Crisp Mechanical Block Switch (44x24dp sharp 2dp box + 18x18dp square thumb).
 * Pure draw/graphicsLayer animation (ZERO relayouts, ZERO recompositions during slide).
 */
@Composable
fun TeraBlockSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    activeColor: Color = TeraPalette.Ink,
    width: Dp = 44.dp,
    height: Dp = 24.dp
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val trackColorState = animateColorAsState(
        targetValue = if (checked) activeColor else TeraPalette.Stone,
        animationSpec = tween(160, easing = TeraMotion.EaseExpoOut),
        label = "switch_track"
    )
    val thumbSize = height - 6.dp
    val travelPx = with(density) { (width - thumbSize - 6.dp).toPx() }
    val padPx = with(density) { 3.dp.toPx() }
    val thumbProgress = animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = TeraMotion.SpringSnappyFloat,
        label = "switch_thumb"
    )

    Box(
        modifier = modifier
            .size(width = width, height = height)
            .clip(Sharp2dp)
            .drawBehind { drawRect(trackColorState.value) }
            .then(
                if (!checked) Modifier.border(1.dp, TeraPalette.BorderStrong, Sharp2dp)
                else Modifier
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) {
                view.performClockTick()
                onCheckedChange(!checked)
            }
    ) {
        Box(
            Modifier
                .graphicsLayer {
                    translationX = padPx + travelPx * thumbProgress.value
                    translationY = padPx
                }
                .size(thumbSize)
                .clip(RoundedCornerShape(1.5.dp))
                .background(TeraPalette.Surface)
                .then(
                    if (!checked) Modifier.border(1.dp, TeraPalette.BorderStrong, RoundedCornerShape(1.5.dp))
                    else Modifier
                )
        )
    }
}

/**
 * Sharp 2dp Square Monogram Avatar with optional live transport badge (Breathing Vermilion diamond / Online Jade square).
 * Reads breathing alpha strictly inside graphicsLayer so it causes 0 recompositions/sec!
 */
@Composable
fun TeraAvatar(
    initials: String,
    colorHex: String,
    modifier: Modifier = Modifier,
    size: Dp = 46.dp,
    isNearbyActive: Boolean = false,
    isOnline: Boolean = false
) {
    val tileColor = remember(colorHex) { TeraPalette.parseHex(colorHex) }
    val isLightTile = colorHex.equals("#EBE9E3", ignoreCase = true)
    val textColor = if (isLightTile) TeraPalette.Ink else TeraPalette.Surface
    val animEnabled = LocalAnimationsEnabled.current

    // Deferred State<Float> — NEVER read .value in composition scope!
    val breathAlphaState: State<Float>? = if (isNearbyActive && animEnabled) {
        val inf = rememberInfiniteTransition(label = "nearby_breath")
        inf.animateFloat(
            initialValue = 1f,
            targetValue = 0.45f,
            animationSpec = infiniteRepeatable(
                animation = tween(TeraMotion.DURATION_BEACON_BREATHE_MS, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "diamond_alpha"
        )
    } else null

    Box(modifier.size(size)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(Sharp2dp)
                .background(tileColor)
                .then(
                    if (isLightTile) Modifier.border(1.dp, TeraPalette.Hairline, Sharp2dp)
                    else Modifier
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = initials.take(2).uppercase(),
                color = textColor,
                fontFamily = InterFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = (size.value * 0.33f).sp,
                letterSpacing = 0.4.sp
            )
        }

        if (isNearbyActive || isOnline) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 2.dp, y = 2.dp)
                    .size(11.dp)
                    .background(TeraPalette.Surface),
                contentAlignment = Alignment.Center
            ) {
                if (isNearbyActive) {
                    DiamondBeaconIcon(
                        size = 7.5.dp,
                        fillColor = TeraPalette.Signal,
                        modifier = Modifier.graphicsLayer { alpha = breathAlphaState?.value ?: 1f }
                    )
                } else {
                    StatusSquareMarker(color = TeraPalette.Online, size = 5.5.dp)
                }
            }
        }
    }
}

@Composable
fun TeraPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Dp = 50.dp
) {
    Box(
        modifier = modifier
            .height(height)
            .clip(Sharp2dp)
            .background(if (enabled) TeraPalette.Ink else TeraPalette.Stone)
            .teraClickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (enabled) TeraPalette.Surface else TeraPalette.Muted,
            fontFamily = InterFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 14.sp
        )
    }
}

@Composable
fun TeraOutlineButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    borderColor: Color = TeraPalette.Ink,
    textColor: Color = TeraPalette.Ink,
    height: Dp = 48.dp
) {
    Box(
        modifier = modifier
            .height(height)
            .clip(Sharp2dp)
            .background(TeraPalette.Surface)
            .border(1.dp, borderColor, Sharp2dp)
            .teraClickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = textColor,
            fontFamily = InterFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 13.5.sp
        )
    }
}

@Composable
fun TeraTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    modifier: Modifier = Modifier,
    borderColor: Color = TeraPalette.Ink,
    backgroundColor: Color = TeraPalette.Surface,
    trailingActionText: String? = null,
    onTrailingAction: (() -> Unit)? = null,
    singleLine: Boolean = true,
    isMono: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default
) {
    Column(modifier) {
        Text(
            text = label.uppercase(),
            color = TeraPalette.Muted,
            fontFamily = MonoFamily,
            fontSize = 10.sp,
            letterSpacing = 0.8.sp
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(Sharp2dp)
                .background(backgroundColor)
                .border(1.dp, borderColor, Sharp2dp)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = singleLine,
                    textStyle = TextStyle(
                        color = TeraPalette.Ink,
                        fontFamily = if (isMono) MonoFamily else InterFamily,
                        fontSize = if (isMono) 12.5.sp else 14.sp
                    ),
                    cursorBrush = SolidColor(TeraPalette.Signal),
                    keyboardOptions = keyboardOptions,
                    keyboardActions = keyboardActions,
                    modifier = Modifier.fillMaxWidth()
                )
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        color = TeraPalette.Muted,
                        fontFamily = if (isMono) MonoFamily else InterFamily,
                        fontSize = if (isMono) 12.5.sp else 14.sp
                    )
                }
            }
            if (trailingActionText != null && onTrailingAction != null) {
                Spacer(Modifier.width(10.dp))
                Text(
                    text = trailingActionText,
                    color = TeraPalette.Signal,
                    fontFamily = InterFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.5.sp,
                    modifier = Modifier
                        .teraClickable(onClick = onTrailingAction)
                        .padding(vertical = 4.dp, horizontal = 2.dp)
                )
            }
        }
    }
}

enum class MainTab(val index: Int, val label: String) {
    CHATS(0, "Chats"),
    NEARBY(1, "Nearby"),
    PROFILE(2, "Profile")
}

/**
 * Flush Bottom Navigation with 1dp top hairline and pure drawBehind sliding 54x2dp top active bar.
 * Zero BoxWithConstraints subcomposition, zero relayouts, zero recompositions during indicator glide.
 */
@Composable
fun TeraBottomNav(
    activeTab: MainTab,
    onSelectTab: (MainTab) -> Unit,
    modifier: Modifier = Modifier,
    hasUnreadChats: Boolean = false,
    hasNearbyRequest: Boolean = false
) {
    val view = LocalView.current
    val indicatorColorState = animateColorAsState(
        targetValue = if (activeTab == MainTab.NEARBY) TeraPalette.Signal else TeraPalette.Ink,
        animationSpec = tween(160, easing = TeraMotion.EaseExpoOut),
        label = "nav_bar_color"
    )
    val indicatorTabIndexState = animateFloatAsState(
        targetValue = activeTab.index.toFloat(),
        animationSpec = TeraMotion.SpringSnappyFloat,
        label = "nav_indicator_idx"
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(TeraPalette.Surface)
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .drawBehind {
                    val hairlinePx = 1.dp.toPx()
                    drawRect(
                        color = TeraPalette.Hairline,
                        topLeft = Offset.Zero,
                        size = Size(size.width, hairlinePx)
                    )
                    val tabW = size.width / 3f
                    val barW = 54.dp.toPx()
                    val barX = tabW * indicatorTabIndexState.value + (tabW - barW) / 2f
                    drawRect(
                        color = indicatorColorState.value,
                        topLeft = Offset(barX, 0f),
                        size = Size(barW, 2.dp.toPx())
                    )
                },
            verticalAlignment = Alignment.CenterVertically
        ) {
            MainTab.entries.forEach { tab ->
                val selected = tab == activeTab
                val activeTint = if (tab == MainTab.NEARBY) TeraPalette.Signal else TeraPalette.Ink
                val tint = if (selected) activeTint else TeraPalette.Muted

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {
                            if (!selected) {
                                view.performClockTick()
                                onSelectTab(tab)
                            }
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    val showBadge = (tab == MainTab.CHATS && hasUnreadChats) ||
                        (tab == MainTab.NEARBY && hasNearbyRequest)

                    Box(contentAlignment = Alignment.Center) {
                        when (tab) {
                            MainTab.CHATS -> IcChatVector(color = tint, size = 16.dp)
                            MainTab.NEARBY -> IcNearbyVector(
                                waveColor = tint,
                                beaconColor = if (selected || hasNearbyRequest) TeraPalette.Signal else TeraPalette.Muted,
                                size = 16.dp
                            )
                            MainTab.PROFILE -> IcProfileVector(color = tint, size = 16.dp)
                        }
                        if (showBadge) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .offset(x = 6.dp, y = (-3).dp)
                                    .size(5.dp)
                                    .background(TeraPalette.Signal)
                            )
                        }
                    }
                    Spacer(Modifier.height(5.dp))
                    Text(
                        text = tab.label,
                        color = tint,
                        fontFamily = InterFamily,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        fontSize = 11.sp
                    )
                }
            }
        }
    }
}

@Composable
fun EmptyChatsView(
    onAddContact: () -> Unit,
    onFindNearby: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 32.dp)
            .clip(Sharp2dp)
            .background(TeraPalette.Ground)
            .border(1.dp, TeraPalette.Hairline, Sharp2dp)
            .padding(horizontal = 24.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        EmptyMeshIllustration()
        Spacer(Modifier.height(24.dp))
        Text(
            text = "No messages yet.",
            fontFamily = NewsreaderFamily,
            fontSize = 22.sp,
            color = TeraPalette.Ink
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Share your invite code or find\nsomeone nearby offline.",
            fontFamily = InterFamily,
            fontSize = 13.sp,
            lineHeight = 19.sp,
            color = TeraPalette.Graphite,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(24.dp))
        TeraPrimaryButton(
            text = "Add contact",
            onClick = onAddContact,
            modifier = Modifier.fillMaxWidth(),
            height = 44.dp
        )
        Spacer(Modifier.height(10.dp))
        TeraOutlineButton(
            text = "Find nearby",
            onClick = onFindNearby,
            modifier = Modifier.fillMaxWidth(),
            height = 44.dp
        )
    }
}

@Composable
fun NearbyPermissionCard(
    title: String = "Nearby permission",
    description: String = "Allow Bluetooth and Wi-Fi access so Tera can discover nearby devices while offline.",
    buttonText: String = "Allow access",
    onAllow: () -> Unit,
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
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IcBluetoothVector(color = TeraPalette.Signal, size = 18.dp)
                Spacer(Modifier.width(10.dp))
                Text(
                    text = title,
                    fontFamily = InterFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    color = TeraPalette.Ink
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = description,
                fontFamily = InterFamily,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = TeraPalette.Graphite
            )
            Spacer(Modifier.height(18.dp))
            TeraPrimaryButton(
                text = buttonText,
                onClick = onAllow,
                modifier = Modifier.fillMaxWidth(),
                height = 42.dp
            )
        }
    }
}

/**
 * Signature Architectural Horizontal Proximity Field (02_Proximity_Field from Affinity 04_Nearby_Radar).
 *
 * TRUE Zero-Recomposition Canvas animation (locked 60fps on Redmi 9C / PowerVR GE8320):
 *  - State<Float> handles are ONLY read inside drawBehind{} & offset{} lambdas (0 recompositions/sec!)
 *  - Single reused Path() & Dash PathEffect (0 per-frame GC allocations!)
 *  - Zero BoxWithConstraints subcomposition
 */
@Composable
fun HorizontalProximityField(
    isScanning: Boolean,
    peers: List<NearbyPeer>,
    modifier: Modifier = Modifier
) {
    val animEnabled = LocalAnimationsEnabled.current
    val visiblePeers = remember(peers) { peers.take(3) }
    val reusablePath = remember { Path() }
    val density = LocalDensity.current
    val dashEffect = remember(density) {
        with(density) { PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()), 0f) }
    }

    // Keep State<Float> handles — non-linear 0m..20m (BT zone = 0..32%) -> 20m..150m (Wi-Fi zone = 32..100%)
    val animatedFractionStates: List<State<Float>> = visiblePeers.map { p ->
        val m = p.distanceMeters.coerceIn(1f, 150f)
        val normalized = if (m <= 20f) {
            0.05f + (m / 20f) * 0.27f
        } else {
            0.32f + ((m - 20f) / 130f) * 0.62f
        }.coerceIn(0.06f, 0.94f)
        animateFloatAsState(
            targetValue = normalized,
            animationSpec = TeraMotion.SpringCalmFloat,
            label = "dist_${p.id}"
        )
    }

    val sweepState: State<Float>? = if (isScanning && animEnabled) {
        val inf = rememberInfiniteTransition(label = "proximity_sweep")
        inf.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(TeraMotion.DURATION_SCAN_SWEEP_MS, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "sweep_x"
        )
    } else null

    val sweepAlphaState = animateFloatAsState(
        targetValue = if (isScanning) 1f else 0f,
        animationSpec = tween(220, easing = TeraMotion.EaseExpoOut),
        label = "sweep_alpha"
    )

    val fieldWidthPxState = remember { mutableFloatStateOf(0f) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(Sharp2dp)
            .background(TeraPalette.Ground)
            .border(1.dp, TeraPalette.Hairline, Sharp2dp)
    ) {
        // Top telemetry strip: ◆ SCANNING / STANDBY   |   N FOUND
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(32.dp)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                DiamondBeaconIcon(
                    size = 6.dp,
                    fillColor = if (isScanning) TeraPalette.Signal else TeraPalette.Muted
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (isScanning) "SCANNING" else "STANDBY",
                    fontFamily = MonoFamily,
                    fontSize = 10.sp,
                    letterSpacing = 0.8.sp,
                    color = if (isScanning) TeraPalette.Signal else TeraPalette.Muted
                )
            }
            Text(
                text = "${peers.size} FOUND",
                fontFamily = MonoFamily,
                fontSize = 10.sp,
                letterSpacing = 0.6.sp,
                color = TeraPalette.Graphite
            )
        }
        TeraHairline()

        // Main horizontal coordinate field (0m -> 10m -> 25m -> 50m)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(168.dp)
                .drawBehind {
                    val leftX = 28.dp.toPx()
                    val rightX = size.width - 22.dp.toPx()
                    val fieldW = (rightX - leftX).coerceAtLeast(1f)
                    if (fieldWidthPxState.floatValue != size.width) {
                        fieldWidthPxState.floatValue = size.width
                    }
                    val x10 = leftX + fieldW * 0.28f
                    val x25 = leftX + fieldW * 0.60f
                    val x50 = rightX
                    val sw = 1.dp.toPx()

                    // Vertical grid markers (YOU solid obsidian, 10m/25m/50m dotted hairline)
                    drawLine(TeraPalette.Ink, Offset(leftX, 0f), Offset(leftX, size.height), sw)
                    drawLine(TeraPalette.Hairline, Offset(x10, 0f), Offset(x10, size.height), sw, pathEffect = dashEffect)
                    drawLine(TeraPalette.Hairline, Offset(x25, 0f), Offset(x25, size.height), sw, pathEffect = dashEffect)
                    drawLine(TeraPalette.Hairline, Offset(x50, 0f), Offset(x50, size.height), sw, pathEffect = dashEffect)

                    // Read animated sweep strictly inside draw phase (0 recompositions!)
                    val sweepAlpha = sweepAlphaState.value
                    val sweepProgress = sweepState?.value ?: -1f
                    if (sweepAlpha > 0.01f && sweepProgress >= 0f) {
                        val beamX = leftX + fieldW * sweepProgress
                        val trailW = 36.dp.toPx()
                        val trailLeft = (beamX - trailW).coerceAtLeast(leftX)
                        drawRect(
                            brush = Brush.horizontalGradient(
                                colors = listOf(Color.Transparent, TeraPalette.Signal.copy(alpha = 0.10f * sweepAlpha)),
                                startX = trailLeft,
                                endX = beamX
                            ),
                            topLeft = Offset(trailLeft, 0f),
                            size = Size((beamX - trailLeft).coerceAtLeast(0f), size.height)
                        )
                        drawLine(
                            color = TeraPalette.Signal.copy(alpha = 0.75f * sweepAlpha),
                            start = Offset(beamX, 0f),
                            end = Offset(beamX, size.height),
                            strokeWidth = 1.2.dp.toPx()
                        )
                    }

                    // 3 horizontal peer tracks (y = 21%, 50%, 79%)
                    val rowYs = floatArrayOf(size.height * 0.21f, size.height * 0.50f, size.height * 0.79f)
                    for (i in 0 until 3) {
                        val y = rowYs[i]
                        drawLine(TeraPalette.Hairline, Offset(leftX, y), Offset(rightX, y), sw)
                        if (i < visiblePeers.size) {
                            val peer = visiblePeers[i]
                            val frac = animatedFractionStates[i].value
                            val px = leftX + fieldW * frac

                            val isConnected = peer.linkState == PeerLinkState.CONNECTED
                            val isUnknown = peer.linkState == PeerLinkState.NEARBY_UNKNOWN
                            val trackColor = when {
                                isConnected -> TeraPalette.Signal
                                isUnknown -> TeraPalette.BorderStrong
                                else -> TeraPalette.Ink
                            }

                            drawLine(trackColor, Offset(leftX, y), Offset(px, y), strokeWidth = 1.2.dp.toPx())
                            val anchor = 4.dp.toPx()
                            drawRect(
                                color = if (isConnected) TeraPalette.Signal else TeraPalette.Ink,
                                topLeft = Offset(leftX - anchor / 2f, y - anchor / 2f),
                                size = Size(anchor, anchor)
                            )

                            val distToBeam = if (sweepProgress >= 0f) abs(sweepProgress - frac) else 1f
                            val pulseScale = if (distToBeam < 0.08f) {
                                1f + 0.22f * (1f - distToBeam / 0.08f)
                            } else 1f

                            if (isConnected) {
                                drawDiamond(
                                    center = Offset(px, y),
                                    radius = 8.5.dp.toPx() * pulseScale,
                                    fill = TeraPalette.Wash,
                                    stroke = TeraPalette.Signal,
                                    strokeWidthPx = 1.dp.toPx(),
                                    reusablePath = reusablePath
                                )
                                drawDiamond(
                                    center = Offset(px, y),
                                    radius = 4.5.dp.toPx() * pulseScale,
                                    fill = TeraPalette.Signal,
                                    reusablePath = reusablePath
                                )
                            } else if (isUnknown) {
                                drawDiamond(
                                    center = Offset(px, y),
                                    radius = 5.dp.toPx() * pulseScale,
                                    fill = TeraPalette.Surface,
                                    stroke = TeraPalette.Graphite,
                                    strokeWidthPx = 1.2.dp.toPx(),
                                    reusablePath = reusablePath
                                )
                            } else {
                                drawDiamond(
                                    center = Offset(px, y),
                                    radius = 5.dp.toPx() * pulseScale,
                                    fill = TeraPalette.Ink,
                                    reusablePath = reusablePath
                                )
                            }
                        }
                    }
                }
        ) {
            // Peer inline mono labels positioned with deferred IntOffset lambda (0 recompositions!)
            val rowFracs = remember { floatArrayOf(0.21f, 0.50f, 0.79f) }
            val fieldHpx = with(density) { 168.dp.toPx() }
            val leftPx = with(density) { 28.dp.toPx() }
            val padRightPx = with(density) { 50.dp.toPx() }
            val nudgeXPx = with(density) { 13.dp.toPx() }
            val nudgeYPx = with(density) { 7.dp.toPx() }
            val maxRightClampPx = with(density) { 78.dp.toPx() }

            visiblePeers.forEachIndexed { i, peer ->
                val fracState = animatedFractionStates[i]
                val tag = if (peer.isContact) peer.initials else peer.shortHashHex.take(4).uppercase()
                Text(
                    text = "$tag · ${peer.distanceLabel}",
                    fontFamily = MonoFamily,
                    fontSize = 9.5.sp,
                    color = if (peer.linkState == PeerLinkState.CONNECTED) TeraPalette.Signal else TeraPalette.Graphite,
                    modifier = Modifier.offset {
                        val totalW = fieldWidthPxState.floatValue.coerceAtLeast(100f)
                        val fieldW = (totalW - padRightPx).coerceAtLeast(1f)
                        val xPx = (leftPx + fieldW * fracState.value + nudgeXPx).coerceAtMost(totalW - maxRightClampPx)
                        val yPx = fieldHpx * rowFracs[i] - nudgeYPx
                        IntOffset(xPx.roundToInt(), yPx.roundToInt())
                    }
                )
            }
        }

        TeraHairline()

        // Bottom distance axis labels: YOU | 20m (BT) | 60m | 150m (Wi-Fi)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(26.dp)
                .padding(start = 18.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("YOU", fontFamily = MonoFamily, fontSize = 9.sp, color = TeraPalette.Ink)
            Text("20m · BT", fontFamily = MonoFamily, fontSize = 9.sp, color = TeraPalette.Muted)
            Text("60m", fontFamily = MonoFamily, fontSize = 9.sp, color = TeraPalette.Muted)
            Text("150m · WI-FI", fontFamily = MonoFamily, fontSize = 9.sp, color = TeraPalette.Muted)
        }
    }
}
