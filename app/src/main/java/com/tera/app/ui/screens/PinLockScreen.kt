package com.tera.app.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tera.app.ui.components.Sharp2dp
import com.tera.app.ui.components.TeraBrandMark
import com.tera.app.ui.components.TeraPrimaryButton
import com.tera.app.ui.theme.InterFamily
import com.tera.app.ui.theme.MonoFamily
import com.tera.app.ui.theme.NewsreaderFamily
import com.tera.app.ui.theme.TeraPalette
import com.tera.app.ui.theme.teraClickable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Lightweight Monochrome Paper PIN Lock Screen (only displayed when user opts into App lock).
 */
@Composable
fun PinLockScreen(
    onVerifyPin: (String) -> Boolean
) {
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf(false) }
    val shakeX = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()

    fun submit() {
        if (pin.length < 4) return
        val candidate = pin
        scope.launch {
            val ok = withContext(Dispatchers.Default) { onVerifyPin(candidate) }
            if (!ok) {
                error = true
                pin = ""
                repeat(4) { i ->
                    shakeX.animateTo(if (i % 2 == 0) 10f else -10f, tween(45))
                }
                shakeX.animateTo(0f, tween(60))
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TeraPalette.Ground)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 28.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        TeraBrandMark(size = 44.dp, darkVariant = true)
        Spacer(Modifier.height(18.dp))
        Text("Unlock Tera", fontFamily = NewsreaderFamily, fontSize = 26.sp, color = TeraPalette.Ink)
        Spacer(Modifier.height(6.dp))
        Text(
            if (error) "INCORRECT PIN" else "ENTER PIN",
            fontFamily = MonoFamily,
            fontSize = 10.sp,
            letterSpacing = 0.8.sp,
            color = if (error) TeraPalette.Signal else TeraPalette.Muted
        )

        Spacer(Modifier.height(36.dp))

        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.graphicsLayer { translationX = shakeX.value }
        ) {
            repeat(6) { idx ->
                val filled = idx < pin.length
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(Sharp2dp)
                        .background(if (filled) TeraPalette.Ink else TeraPalette.Surface)
                        .border(1.dp, if (filled) TeraPalette.Ink else TeraPalette.BorderStrong, Sharp2dp)
                )
            }
        }

        Spacer(Modifier.weight(1f))

        val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "", "0", "⌫")
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            keys.chunked(3).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { k ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(54.dp)
                                .clip(Sharp2dp)
                                .background(if (k.isEmpty()) TeraPalette.Ground else TeraPalette.Surface)
                                .then(
                                    if (k.isNotEmpty()) Modifier.border(1.dp, TeraPalette.Hairline, Sharp2dp)
                                    else Modifier
                                )
                                .teraClickable(enabled = k.isNotEmpty()) {
                                    error = false
                                    when (k) {
                                        "⌫" -> pin = pin.dropLast(1)
                                        else -> if (pin.length < 6) pin += k
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(k, fontFamily = InterFamily, fontSize = 20.sp, color = TeraPalette.Ink)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        TeraPrimaryButton(
            text = "Unlock",
            enabled = pin.length >= 4,
            onClick = { submit() },
            modifier = Modifier.fillMaxWidth(),
            height = 48.dp
        )
    }
}
