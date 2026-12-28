package com.tera.app.ui.screens

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.util.Size as AndroidSize
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.FilterQuality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.tera.app.nearby.NearbyPermissionHelper
import com.tera.app.ui.components.IcBackChevronVector
import com.tera.app.ui.components.Sharp2dp
import com.tera.app.ui.components.TeraHairline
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
import com.tera.app.viewmodel.AddContactViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

@Composable
fun AddContactScreen(
    onBack: () -> Unit,
    onContactAdded: (String) -> Unit,
    onFindNearby: () -> Unit,
    initialTab: Int = 0,
    vm: AddContactViewModel = hiltViewModel()
) {
    val state by vm.state.collectAsState()
    var activeTab by remember { mutableIntStateOf(initialTab) } // 0 = My code, 1 = Scan or enter
    val view = LocalView.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TeraPalette.Ground)
            .navigationBarsPadding()
            .imePadding()
    ) {
        // White Header + Sliding 2dp Tab Underline
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(TeraPalette.Surface)
                .statusBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(Sharp2dp)
                        .clickable {
                            view.performClockTick()
                            onBack()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    IcBackChevronVector()
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "Add contact",
                    fontFamily = NewsreaderFamily,
                    fontSize = 24.sp,
                    color = TeraPalette.Ink
                )
            }

            // Tabs: My code | Scan or enter
            BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                val half = maxWidth / 2f
                val indicatorX by animateDpAsState(
                    targetValue = if (activeTab == 0) 0.dp else half,
                    animationSpec = TeraMotion.springSnappy(),
                    label = "add_tab_x"
                )
                Column {
                    Row(Modifier.fillMaxWidth().height(40.dp)) {
                        listOf("My code", "Scan or enter").forEachIndexed { idx, label ->
                            val selected = activeTab == idx
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxSize()
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null
                                    ) {
                                        if (!selected) {
                                            view.performClockTick()
                                            activeTab = idx
                                        }
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = label,
                                    fontFamily = InterFamily,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    fontSize = 13.5.sp,
                                    color = if (selected) TeraPalette.Ink else TeraPalette.Muted
                                )
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(2.dp)) {
                        Box(
                            Modifier
                                .offset(x = indicatorX)
                                .size(width = half, height = 2.dp)
                                .background(TeraPalette.Ink)
                        )
                    }
                }
            }
            TeraHairline()
        }

        // Directional 16dp slide + fade between tabs
        AnimatedContent(
            targetState = activeTab,
            transitionSpec = {
                val dir = if (targetState > initialState) 1 else -1
                (slideInHorizontally(tween(220, easing = TeraMotion.EaseExpoOut)) { dir * 48 } +
                    fadeIn(tween(180))) togetherWith
                    (slideOutHorizontally(tween(180, easing = TeraMotion.EaseExpoOut)) { -dir * 32 } +
                        fadeOut(tween(140)))
            },
            label = "add_contact_tab_content",
            modifier = Modifier.weight(1f)
        ) { tab ->
            if (tab == 0) {
                MyCodeTab(
                    displayName = state.myDisplayName,
                    shareCode = state.myShareCode.ifBlank { state.myNpub },
                    shortNpub = state.myShortNpub,
                    hasCustomRelayHint = state.hasCustomRelayHint,
                    onFindNearby = onFindNearby
                )
            } else {
                ScanOrEnterTab(
                    inviteCode = state.inviteCodeInput,
                    nameInput = state.nameInput,
                    error = state.error,
                    isConnecting = state.isConnecting,
                    onInviteChange = vm::onInviteCodeChange,
                    onNameChange = vm::onNameChange,
                    onQrScanned = { raw -> vm.onQrScanned(raw, onContactAdded) },
                    onStartChat = { vm.connectWithCode(onContactAdded) },
                    onFindNearby = onFindNearby
                )
            }
        }
    }
}

@Composable
private fun MyCodeTab(
    displayName: String,
    shareCode: String,
    shortNpub: String,
    hasCustomRelayHint: Boolean,
    onFindNearby: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val animEnabled = rememberAnimationsEnabled()

    var copied by remember { mutableStateOf(false) }

    // QR frame 4 corner L-brackets subtly lock inward (+5dp -> 0dp, 280ms EaseExpoOut)
    val bracketInset = remember { Animatable(if (animEnabled) 5f else 0f) }
    LaunchedEffect(animEnabled) {
        if (animEnabled) {
            bracketInset.animateTo(0f, tween(280, easing = TeraMotion.EaseExpoOut))
        }
    }

    // Generate crisp 256px QR bitmap off Main Thread so screen entry never drops frames on Redmi 9C
    val qrBitmap by produceState<Bitmap?>(initialValue = null, shareCode) {
        value = if (shareCode.isNotBlank()) {
            withContext(Dispatchers.Default) { generateQrBitmap(shareCode, 256) }
        } else null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(44.dp))

        // QR Stage with locking architectural L-brackets
        Box(
            modifier = Modifier.size(248.dp),
            contentAlignment = Alignment.Center
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val expand = bracketInset.value.dp.toPx()
                val pad = 8.dp.toPx() - expand
                val arm = 12.dp.toPx()
                val sw = 1.4.dp.toPx()
                drawCornerBrackets(pad, size.width - pad, pad, size.height - pad, arm, TeraPalette.Ink, sw)
            }
            Box(
                modifier = Modifier
                    .size(232.dp)
                    .clip(Sharp2dp)
                    .background(TeraPalette.Surface)
                    .border(1.dp, TeraPalette.Hairline, Sharp2dp)
                    .padding(16.dp),
                contentAlignment = Alignment.Center
            ) {
                qrBitmap?.let { bmp ->
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "My Tera QR Code",
                        filterQuality = FilterQuality.None,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }

        Spacer(Modifier.height(24.dp))

        Text(
            text = displayName,
            fontFamily = NewsreaderFamily,
            fontSize = 20.sp,
            color = TeraPalette.Ink
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = if (hasCustomRelayHint) "$shortNpub · +relay" else shortNpub,
            fontFamily = MonoFamily,
            fontSize = 11.5.sp,
            color = TeraPalette.Muted
        )
        Spacer(Modifier.height(14.dp))
        Text(
            text = "Let a friend scan this code or share your\ninvite token to start a private chat.",
            fontFamily = InterFamily,
            fontSize = 13.sp,
            lineHeight = 19.sp,
            color = TeraPalette.Graphite,
            textAlign = TextAlign.Center
        )

        Spacer(Modifier.height(34.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Copy code button with vertical text swap (Copy code -> Copied for 1.4s)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .clip(Sharp2dp)
                    .background(TeraPalette.Surface)
                    .border(1.dp, TeraPalette.Ink, Sharp2dp)
                    .teraClickable {
                        clipboard.setText(AnnotatedString(shareCode))
                        copied = true
                        scope.launch {
                            delay(1400L)
                            copied = false
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                AnimatedContent(
                    targetState = copied,
                    transitionSpec = {
                        (slideInVertically { it / 2 } + fadeIn(tween(150))) togetherWith
                            (slideOutVertically { -it / 2 } + fadeOut(tween(120)))
                    },
                    label = "copy_swap"
                ) { isCopied ->
                    Text(
                        text = if (isCopied) "Copied" else "Copy code",
                        fontFamily = InterFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.5.sp,
                        color = if (isCopied) TeraPalette.Signal else TeraPalette.Ink
                    )
                }
            }

            TeraPrimaryButton(
                text = "Share",
                onClick = {
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, shareCode)
                    }
                    context.startActivity(Intent.createChooser(shareIntent, "Share Tera invite code"))
                },
                modifier = Modifier.weight(1f),
                height = 48.dp
            )
        }

        Spacer(Modifier.weight(1f, fill = true))
        Spacer(Modifier.height(32.dp))
        TeraHairline()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    view.performClockTick()
                    onFindNearby()
                }
                .padding(vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Standing next to them?", fontFamily = InterFamily, fontSize = 12.5.sp, color = TeraPalette.Muted)
                Spacer(Modifier.height(2.dp))
                Text("Find nearby instead", fontFamily = InterFamily, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = TeraPalette.Ink)
            }
            Text("→", fontFamily = MonoFamily, fontSize = 16.sp, color = TeraPalette.Signal)
        }
    }
}

@Composable
private fun ScanOrEnterTab(
    inviteCode: String,
    nameInput: String,
    error: String?,
    isConnecting: Boolean,
    onInviteChange: (String) -> Unit,
    onNameChange: (String) -> Unit,
    onQrScanned: (String) -> Unit,
    onStartChat: () -> Unit,
    onFindNearby: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val view = LocalView.current

    var hasCameraPerm by remember { mutableStateOf(NearbyPermissionHelper.hasCameraPermission(context)) }
    var flashOn by remember { mutableStateOf(false) }
    var qrLocked by remember { mutableStateOf(false) }

    val camPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted -> hasCameraPerm = granted }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp)
    ) {
        Spacer(Modifier.height(20.dp))

        // Camera QR Viewfinder with continuous 1.5dp Vermilion scan line + lock-on bracket snap
        QrCameraViewfinder(
            hasPermission = hasCameraPerm,
            flashEnabled = flashOn,
            qrLocked = qrLocked,
            onRequestPermission = { camPermLauncher.launch(Manifest.permission.CAMERA) },
            onToggleFlash = {
                view.performClockTick()
                flashOn = !flashOn
            },
            onBarcodeDetected = { raw ->
                if (!qrLocked) {
                    qrLocked = true
                    view.performClockTick()
                    onQrScanned(raw)
                }
            }
        )

        Spacer(Modifier.height(24.dp))

        TeraTextField(
            value = inviteCode,
            onValueChange = onInviteChange,
            label = "Invite code",
            placeholder = "npub1...",
            isMono = true,
            borderColor = TeraPalette.Ink,
            backgroundColor = TeraPalette.Surface,
            trailingActionText = "Paste",
            onTrailingAction = {
                clipboard.getText()?.text?.let { onInviteChange(it.trim()) }
            }
        )

        Spacer(Modifier.height(18.dp))

        TeraTextField(
            value = nameInput,
            onValueChange = onNameChange,
            label = "Name (optional)",
            placeholder = "Contact name",
            borderColor = TeraPalette.Hairline,
            backgroundColor = TeraPalette.Surface
        )

        error?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, fontFamily = MonoFamily, fontSize = 11.sp, color = TeraPalette.Signal)
        }

        Spacer(Modifier.height(22.dp))

        TeraPrimaryButton(
            text = if (isConnecting) "Connecting..." else "Start chat",
            enabled = !isConnecting && inviteCode.isNotBlank(),
            onClick = onStartChat,
            modifier = Modifier.fillMaxWidth(),
            height = 50.dp
        )

        Spacer(Modifier.weight(1f, fill = true))
        Spacer(Modifier.height(28.dp))
        TeraHairline()

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    view.performClockTick()
                    onFindNearby()
                }
                .padding(vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("No code? Connect directly", fontFamily = InterFamily, fontSize = 12.5.sp, color = TeraPalette.Muted)
                Spacer(Modifier.height(2.dp))
                Text("Find someone nearby", fontFamily = InterFamily, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = TeraPalette.Ink)
            }
            Text("→", fontFamily = MonoFamily, fontSize = 16.sp, color = TeraPalette.Signal)
        }
    }
}

@Composable
private fun QrCameraViewfinder(
    hasPermission: Boolean,
    flashEnabled: Boolean,
    qrLocked: Boolean,
    onRequestPermission: () -> Unit,
    onToggleFlash: () -> Unit,
    onBarcodeDetected: (String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val animEnabled = rememberAnimationsEnabled()

    // Deferred State<Float> — NEVER dereference .value in composition scope (prevents 60fps AndroidView recomposition!)
    val scanProgressState: State<Float>? = if (animEnabled && !qrLocked) {
        val inf = rememberInfiniteTransition(label = "qr_beam")
        inf.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(TeraMotion.DURATION_QR_BEAM_MS, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "qr_y"
        )
    } else null

    val lockSnapState = animateDpAsState(
        targetValue = if (qrLocked) 4.dp else 0.dp,
        animationSpec = TeraMotion.springSnappy(),
        label = "qr_lock_snap"
    )

    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    LaunchedEffect(flashEnabled, boundCamera) {
        try {
            boundCamera?.cameraControl?.enableTorch(flashEnabled)
        } catch (_: Exception) {
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(232.dp)
            .clip(Sharp2dp)
            .background(TeraPalette.Ink)
    ) {
        if (hasPermission) {
            val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
            val scanner = remember { BarcodeScanning.getClient() }
            val previewView = remember { PreviewView(context) }

            DisposableEffect(lifecycleOwner) {
                val future = ProcessCameraProvider.getInstance(context)
                future.addListener({
                    try {
                        val provider = future.get()
                        provider.unbindAll()
                        val preview = Preview.Builder().build().apply {
                            surfaceProvider = previewView.surfaceProvider
                        }
                        val resSelector = ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    AndroidSize(640, 480),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                )
                            )
                            .build()
                        val analysis = ImageAnalysis.Builder()
                            .setResolutionSelector(resSelector)
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                        analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                            val mediaImage = imageProxy.image
                            if (mediaImage != null) {
                                val img = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                                scanner.process(img)
                                    .addOnSuccessListener { barcodes ->
                                        val hit = barcodes.firstOrNull { !it.rawValue.isNullOrBlank() }?.rawValue
                                        if (hit != null) onBarcodeDetected(hit)
                                    }
                                    .addOnCompleteListener { imageProxy.close() }
                            } else {
                                imageProxy.close()
                            }
                        }
                        boundCamera = provider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            analysis
                        )
                    } catch (_: Exception) {
                    }
                }, ContextCompat.getMainExecutor(context))

                onDispose {
                    try {
                        ProcessCameraProvider.getInstance(context).get().unbindAll()
                    } catch (_: Exception) {
                    }
                    scanner.close()
                    analysisExecutor.shutdown()
                }
            }

            AndroidView(
                factory = { previewView },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(onClick = onRequestPermission),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Camera access needed for QR scan", fontFamily = InterFamily, fontSize = 13.sp, color = TeraPalette.Surface)
                    Spacer(Modifier.height(6.dp))
                    Text("TAP TO ENABLE CAMERA", fontFamily = MonoFamily, fontSize = 10.sp, color = TeraPalette.Signal)
                }
            }
        }

        // Architectural reticle brackets + continuous 1.5dp Vermilion scan beam (TRUE 0-recomposition Canvas!)
        Canvas(Modifier.fillMaxSize()) {
            val boxW = 144.dp.toPx()
            val snap = lockSnapState.value.toPx()
            val left = (size.width - boxW) / 2f + snap
            val right = (size.width + boxW) / 2f - snap
            val top = (size.height - boxW) / 2f - 4.dp.toPx() + snap
            val bottom = top + boxW - 2f * snap
            val arm = 16.dp.toPx()
            drawCornerBrackets(
                left, right, top, bottom, arm,
                color = if (qrLocked) TeraPalette.Signal else TeraPalette.Surface,
                strokeWidth = 1.5.dp.toPx()
            )
            // Smooth Vermilion horizontal scan line (read strictly inside DrawScope)
            val progress = scanProgressState?.value ?: 0.5f
            val beamY = top + (bottom - top) * progress
            drawLine(
                color = TeraPalette.Signal,
                start = Offset(left + 8.dp.toPx(), beamY),
                end = Offset(right - 8.dp.toPx(), beamY),
                strokeWidth = 1.5.dp.toPx()
            )
        }

        // Top-right FLASH toggle
        if (hasPermission) {
            Text(
                text = if (flashEnabled) "FLASH ON" else "FLASH",
                fontFamily = MonoFamily,
                fontSize = 10.sp,
                letterSpacing = 0.8.sp,
                color = if (flashEnabled) TeraPalette.Signal else TeraPalette.Surface.copy(alpha = 0.85f),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(14.dp)
                    .clickable(onClick = onToggleFlash)
            )
        }

        Text(
            text = "Point camera at a Tera QR code",
            fontFamily = InterFamily,
            fontSize = 11.5.sp,
            color = TeraPalette.Surface.copy(alpha = 0.78f),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 12.dp)
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawCornerBrackets(
    left: Float,
    right: Float,
    top: Float,
    bottom: Float,
    arm: Float,
    color: Color,
    strokeWidth: Float
) {
    val style = Stroke(width = strokeWidth, cap = StrokeCap.Square)
    drawPath(Path().apply { moveTo(left, top + arm); lineTo(left, top); lineTo(left + arm, top) }, color, style = style)
    drawPath(Path().apply { moveTo(right - arm, top); lineTo(right, top); lineTo(right, top + arm) }, color, style = style)
    drawPath(Path().apply { moveTo(left, bottom - arm); lineTo(left, bottom); lineTo(left + arm, bottom) }, color, style = style)
    drawPath(Path().apply { moveTo(right - arm, bottom); lineTo(right, bottom); lineTo(right, bottom - arm) }, color, style = style)
}

private fun generateQrBitmap(content: String, sizePx: Int): Bitmap {
    val matrix = QRCodeWriter().encode(
        content,
        BarcodeFormat.QR_CODE,
        sizePx,
        sizePx,
        mapOf(EncodeHintType.MARGIN to 0)
    )
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
    val ink = android.graphics.Color.rgb(0x12, 0x12, 0x11)
    val white = android.graphics.Color.WHITE
    for (x in 0 until sizePx) {
        for (y in 0 until sizePx) {
            bmp.setPixel(x, y, if (matrix[x, y]) ink else white)
        }
    }
    return bmp
}
