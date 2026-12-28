package com.tera.app.ui.theme

import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * Global Motion & Tactile Interaction Tokens for Tera.
 *
 * Tuned specifically for locked 60fps on entry-level GPUs (e.g. Helio G35 / PowerVR GE8320):
 *  - Zero Settings.Global Binder IPC per composable (cached once in LocalAnimationsEnabled)
 *  - Pure GPU graphicsLayer transforms (zero relayouts, zero recompositions during animation)
 *  - Crisp mechanical-serene Braun / Teenage Engineering physics (zero cartoon bounce)
 */
object TeraMotion {
    val EaseExpoOut = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)

    val SpringSnappyFloat: SpringSpec<Float> = spring(
        dampingRatio = 0.90f,
        stiffness = 620f
    )

    val SpringCalmFloat: SpringSpec<Float> = spring(
        dampingRatio = 0.96f,
        stiffness = 220f
    )

    fun <T> springSnappy(): SpringSpec<T> = spring(
        dampingRatio = 0.90f,
        stiffness = 620f
    )

    fun <T> springCalm(): SpringSpec<T> = spring(
        dampingRatio = 0.96f,
        stiffness = 220f
    )

    const val DURATION_ROUTE_MS = 240
    const val DURATION_CROSSFADE_MS = 140
    const val DURATION_MESSAGE_MS = 200
    const val DURATION_MORPH_MS = 260
    const val DURATION_BEACON_BREATHE_MS = 2200
    const val DURATION_SCAN_SWEEP_MS = 2600
    const val DURATION_QR_BEAM_MS = 1800
}

@Composable
fun rememberAnimationsEnabled(): Boolean = LocalAnimationsEnabled.current

fun View.performClockTick() {
    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
}

/**
 * Fast press-scale modifier reading LocalAnimationsEnabled (0 Binder IPCs, GPU graphicsLayer only).
 * Uses lambda state-read inside graphicsLayer so press animation triggers 0 recompositions.
 */
@Composable
fun Modifier.teraClickable(
    enabled: Boolean = true,
    pressedScale: Float = 0.97f,
    haptic: Boolean = true,
    onClick: () -> Unit
): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val animEnabled = LocalAnimationsEnabled.current
    val view = LocalView.current

    val scaleState = animateFloatAsState(
        targetValue = if (pressed && enabled && animEnabled) pressedScale else 1f,
        animationSpec = TeraMotion.SpringSnappyFloat,
        label = "press_scale"
    )

    return this
        .graphicsLayer {
            val s = scaleState.value
            scaleX = s
            scaleY = s
        }
        .clickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled
        ) {
            if (haptic) view.performClockTick()
            onClick()
        }
}

/**
 * Crisp upward settle + fade reveal (compositor graphicsLayer only, 0 recompositions per frame).
 */
@Composable
fun Modifier.staggerReveal(
    delayMillis: Int,
    offsetY: Dp = 14.dp,
    durationMillis: Int = 240
): Modifier {
    val animEnabled = LocalAnimationsEnabled.current
    val progress = remember { Animatable(if (animEnabled) 0f else 1f) }
    val offsetPx = with(LocalDensity.current) { offsetY.toPx() }

    LaunchedEffect(animEnabled) {
        if (!animEnabled) {
            progress.snapTo(1f)
            return@LaunchedEffect
        }
        if (delayMillis > 0) delay(delayMillis.toLong())
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis, easing = TeraMotion.EaseExpoOut)
        )
    }

    return this.graphicsLayer {
        val p = progress.value
        alpha = p
        translationY = offsetPx * (1f - p)
    }
}
