package com.tera.app.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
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
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.tera.app.ui.components.Sharp2dp
import com.tera.app.ui.components.TeraBrandMark
import com.tera.app.ui.components.TeraHairline
import com.tera.app.ui.components.TeraPrimaryButton
import com.tera.app.ui.components.TeraTextField
import com.tera.app.ui.theme.InterFamily
import com.tera.app.ui.theme.MonoFamily
import com.tera.app.ui.theme.NewsreaderFamily
import com.tera.app.ui.theme.TeraMotion
import com.tera.app.ui.theme.TeraPalette
import com.tera.app.ui.theme.performClockTick
import com.tera.app.ui.theme.staggerReveal
import com.tera.app.viewmodel.OnboardingViewModel

@Composable
fun OnboardingScreen(
    onComplete: () -> Unit,
    vm: OnboardingViewModel = hiltViewModel()
) {
    val state by vm.state.collectAsState()
    val context = LocalContext.current
    val view = LocalView.current

    var pendingRestoreUri by remember { mutableStateOf<Uri?>(null) }
    var restorePassphrase by remember { mutableStateOf("") }

    val openBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            pendingRestoreUri = uri
            restorePassphrase = ""
        }
    }

    val selectedIdx = TeraPalette.AvatarSwatches.indexOf(state.selectedAvatarHex).coerceAtLeast(0)
    val previewColor by animateColorAsState(
        targetValue = TeraPalette.parseHex(state.selectedAvatarHex),
        animationSpec = tween(200, easing = TeraMotion.EaseExpoOut),
        label = "avatar_preview_color"
    )
    val underlineOffset by animateDpAsState(
        targetValue = (selectedIdx * 38).dp,
        animationSpec = TeraMotion.springSnappy(),
        label = "swatch_underline"
    )
    val isLightPreview = state.selectedAvatarHex.equals("#EBE9E3", ignoreCase = true)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TeraPalette.Ground)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 28.dp)
    ) {
        Spacer(Modifier.height(54.dp))

        // 1. Brand mark + wordmark (stagger 0ms)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.staggerReveal(delayMillis = 0, offsetY = 10.dp)
        ) {
            TeraBrandMark(size = 44.dp, darkVariant = true)
            Spacer(Modifier.width(12.dp))
            Text(
                text = "Tera",
                fontFamily = NewsreaderFamily,
                fontWeight = FontWeight.Normal,
                fontSize = 24.sp,
                color = TeraPalette.Ink
            )
        }

        Spacer(Modifier.height(36.dp))

        // 2. Editorial headline with selective italic (stagger 45ms)
        Column(Modifier.staggerReveal(delayMillis = 45, offsetY = 16.dp)) {
            Text(
                text = buildAnnotatedString {
                    append("Private chat,\n")
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        append("near or far.")
                    }
                },
                fontFamily = NewsreaderFamily,
                fontWeight = FontWeight.Light,
                fontSize = 36.sp,
                lineHeight = 41.sp,
                letterSpacing = (-0.4).sp,
                color = TeraPalette.Ink
            )
            Spacer(Modifier.height(14.dp))
            Text(
                text = "No server account needed. Works online\nor directly nearby without internet.",
                fontFamily = InterFamily,
                fontSize = 13.5.sp,
                lineHeight = 20.sp,
                color = TeraPalette.Graphite
            )
        }

        Spacer(Modifier.height(28.dp))
        TeraHairline()
        Spacer(Modifier.height(28.dp))

        // 3. Avatar selector + Display Name form (stagger 90ms)
        Column(Modifier.staggerReveal(delayMillis = 90, offsetY = 16.dp)) {
            Text(
                text = "AVATAR",
                fontFamily = MonoFamily,
                fontSize = 10.sp,
                letterSpacing = 0.8.sp,
                color = TeraPalette.Muted
            )
            Spacer(Modifier.height(10.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(Sharp2dp)
                        .background(previewColor)
                        .then(
                            if (isLightPreview) Modifier.border(1.dp, TeraPalette.BorderStrong, Sharp2dp)
                            else Modifier
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = state.initials,
                        color = if (isLightPreview) TeraPalette.Ink else TeraPalette.Surface,
                        fontFamily = InterFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 19.sp
                    )
                }

                Spacer(Modifier.width(20.dp))

                Column {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TeraPalette.AvatarSwatches.forEach { hex ->
                            val swatchColor = remember(hex) { TeraPalette.parseHex(hex) }
                            val isLight = hex.equals("#EBE9E3", ignoreCase = true)
                            Box(
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(Sharp2dp)
                                    .background(swatchColor)
                                    .then(
                                        if (isLight) Modifier.border(1.dp, TeraPalette.BorderStrong, Sharp2dp)
                                        else Modifier
                                    )
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null
                                    ) {
                                        view.performClockTick()
                                        vm.onSelectAvatar(hex)
                                    }
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    // Smooth sliding 2dp Vermilion active underline
                    Box(Modifier.width(140.dp).height(2.dp)) {
                        Box(
                            Modifier
                                .offset(x = underlineOffset)
                                .size(width = 26.dp, height = 2.dp)
                                .background(TeraPalette.Signal)
                        )
                    }
                }
            }

            Spacer(Modifier.height(28.dp))

            TeraTextField(
                value = state.displayName,
                onValueChange = vm::onNameChange,
                label = "Display name",
                placeholder = "Your name",
                borderColor = TeraPalette.Ink,
                backgroundColor = TeraPalette.Surface,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { vm.createAccount(onComplete) })
            )

            state.error?.let { err ->
                Spacer(Modifier.height(10.dp))
                Text(
                    text = err,
                    fontFamily = MonoFamily,
                    fontSize = 11.sp,
                    color = TeraPalette.Signal
                )
            }
        }

        Spacer(Modifier.weight(1f, fill = true))
        Spacer(Modifier.height(32.dp))

        // 4. Primary Continue + Restore Backup link (stagger 135ms)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .staggerReveal(delayMillis = 135, offsetY = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            TeraPrimaryButton(
                text = if (state.isWorking) "Setting up..." else "Continue",
                enabled = !state.isWorking && state.displayName.isNotBlank(),
                onClick = { vm.createAccount(onComplete) },
                modifier = Modifier.fillMaxWidth(),
                height = 52.dp
            )
            Spacer(Modifier.height(18.dp))
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        view.performClockTick()
                        openBackupLauncher.launch(arrayOf("*/*"))
                    }
                    .padding(vertical = 4.dp)
            ) {
                Text(
                    text = "Restore backup",
                    fontFamily = InterFamily,
                    fontSize = 13.sp,
                    color = TeraPalette.Graphite
                )
                Spacer(Modifier.height(2.dp))
                Box(Modifier.width(94.dp).height(1.dp).background(TeraPalette.BorderStrong))
            }
            Spacer(Modifier.height(26.dp))
        }
    }

    // Passphrase dialog for .tera restore
    pendingRestoreUri?.let { uri ->
        AlertDialog(
            onDismissRequest = { pendingRestoreUri = null },
            containerColor = TeraPalette.Surface,
            shape = Sharp2dp,
            title = {
                Text("Restore encrypted backup", fontFamily = NewsreaderFamily, fontSize = 22.sp, color = TeraPalette.Ink)
            },
            text = {
                TeraTextField(
                    value = restorePassphrase,
                    onValueChange = { restorePassphrase = it },
                    label = "Backup passphrase",
                    placeholder = "Enter passphrase",
                    backgroundColor = TeraPalette.Ground
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val stream = context.contentResolver.openInputStream(uri)
                        if (stream != null && restorePassphrase.isNotBlank()) {
                            pendingRestoreUri = null
                            vm.restoreBackup(stream, restorePassphrase, onComplete)
                        }
                    }
                ) {
                    Text("Restore", color = TeraPalette.Ink, fontFamily = InterFamily, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestoreUri = null }) {
                    Text("Cancel", color = TeraPalette.Muted, fontFamily = InterFamily)
                }
            }
        )
    }
}
