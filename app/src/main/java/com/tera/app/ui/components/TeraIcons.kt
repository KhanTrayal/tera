package com.tera.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tera.app.ui.theme.NewsreaderFamily
import com.tera.app.ui.theme.TeraPalette

/**
 * Minimal vector icons and default typographic monogram mark.
 * Zero dependency on material-icons-extended; crisp at any display density.
 */

/**
 * Simple default "T" typographic monogram mark for Tera.
 */
@Composable
fun TeraBrandMark(
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    darkVariant: Boolean = true
) {
    val bg = if (darkVariant) TeraPalette.Ink else TeraPalette.Surface
    val fg = if (darkVariant) TeraPalette.Surface else TeraPalette.Ink

    Box(
        modifier = modifier
            .size(size)
            .clip(Sharp2dp)
            .background(bg)
            .then(
                if (!darkVariant) Modifier.border(1.dp, TeraPalette.Ink, Sharp2dp)
                else Modifier
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = "T",
            color = fg,
            fontFamily = NewsreaderFamily,
            fontWeight = FontWeight.Normal,
            fontSize = (size.value * 0.56f).sp
        )
    }
}

@Composable
fun DiamondBeaconIcon(
    modifier: Modifier = Modifier,
    size: Dp = 7.dp,
    fillColor: Color = TeraPalette.Signal,
    strokeColor: Color? = null
) {
    Canvas(modifier.size(size)) {
        drawDiamond(
            center = Offset(this.size.width / 2f, this.size.height / 2f),
            radius = this.size.minDimension / 2f,
            fill = fillColor,
            stroke = strokeColor
        )
    }
}

fun DrawScope.drawDiamond(
    center: Offset,
    radius: Float,
    fill: Color,
    stroke: Color? = null,
    strokeWidthPx: Float = 1.2f,
    reusablePath: Path? = null
) {
    val path = (reusablePath ?: Path()).apply {
        reset()
        moveTo(center.x, center.y - radius)
        lineTo(center.x + radius, center.y)
        lineTo(center.x, center.y + radius)
        lineTo(center.x - radius, center.y)
        close()
    }
    drawPath(path, color = fill)
    if (stroke != null) {
        drawPath(path, color = stroke, style = Stroke(width = strokeWidthPx))
    }
}

@Composable
fun StatusSquareMarker(
    color: Color,
    modifier: Modifier = Modifier,
    size: Dp = 5.5.dp,
    outlined: Boolean = false
) {
    Canvas(modifier.size(size)) {
        if (outlined) {
            drawRect(color = color, style = Stroke(width = 1.dp.toPx()))
        } else {
            drawRect(color = color)
        }
    }
}

@Composable
fun SignalBarsIcon(
    bars: Int,
    activeColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier.size(width = 12.dp, height = 9.dp)) {
        val w = 2.4.dp.toPx()
        val gap = 2.dp.toPx()
        val heights = floatArrayOf(0.35f, 0.67f, 1.0f)
        for (i in 0 until 3) {
            val h = size.height * heights[i]
            drawRect(
                color = if (i < bars) activeColor else TeraPalette.Hairline,
                topLeft = Offset(i * (w + gap), size.height - h),
                size = Size(w, h)
            )
        }
    }
}

@Composable
fun IcChatVector(color: Color, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    Canvas(modifier.size(size)) {
        val sw = 1.35.dp.toPx()
        val w = this.size.width
        val h = this.size.height
        val path = Path().apply {
            moveTo(w * 0.14f, h * 0.18f)
            lineTo(w * 0.86f, h * 0.18f)
            lineTo(w * 0.86f, h * 0.72f)
            lineTo(w * 0.42f, h * 0.72f)
            lineTo(w * 0.22f, h * 0.88f)
            lineTo(w * 0.22f, h * 0.72f)
            lineTo(w * 0.14f, h * 0.72f)
            close()
        }
        drawPath(path, color = color, style = Stroke(width = sw, join = StrokeJoin.Miter))
    }
}

@Composable
fun IcNearbyVector(
    waveColor: Color,
    beaconColor: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp
) {
    Canvas(modifier.size(size)) {
        val sw = 1.35.dp.toPx()
        val w = this.size.width
        val h = this.size.height
        val cx = w / 2f
        val cy = h / 2f
        // Center diamond beacon
        drawDiamond(Offset(cx, cy), radius = this.size.minDimension * 0.16f, fill = beaconColor)
        // Left & right angular waves (exact Affinity ic_nearby geometry)
        val left = Path().apply {
            moveTo(cx - w * 0.22f, cy - h * 0.28f)
            lineTo(cx - w * 0.36f, cy)
            lineTo(cx - w * 0.22f, cy + h * 0.28f)
        }
        val right = Path().apply {
            moveTo(cx + w * 0.22f, cy - h * 0.28f)
            lineTo(cx + w * 0.36f, cy)
            lineTo(cx + w * 0.22f, cy + h * 0.28f)
        }
        drawPath(left, color = waveColor, style = Stroke(width = sw, cap = StrokeCap.Square))
        drawPath(right, color = waveColor, style = Stroke(width = sw, cap = StrokeCap.Square))
    }
}

@Composable
fun IcProfileVector(color: Color, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    Canvas(modifier.size(size)) {
        val sw = 1.35.dp.toPx()
        val w = this.size.width
        val h = this.size.height
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.34f, h * 0.16f),
            size = Size(w * 0.32f, h * 0.32f),
            cornerRadius = CornerRadius(1.dp.toPx(), 1.dp.toPx()),
            style = Stroke(width = sw)
        )
        val shoulders = Path().apply {
            moveTo(w * 0.18f, h * 0.84f)
            lineTo(w * 0.18f, h * 0.66f)
            lineTo(w * 0.82f, h * 0.66f)
            lineTo(w * 0.82f, h * 0.84f)
        }
        drawPath(shoulders, color = color, style = Stroke(width = sw, cap = StrokeCap.Square))
    }
}

@Composable
fun IcSearchVector(color: Color = TeraPalette.Ink, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    Canvas(modifier.size(size)) {
        val sw = 1.4.dp.toPx()
        val w = this.size.width
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.14f, w * 0.14f),
            size = Size(w * 0.54f, w * 0.54f),
            cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()),
            style = Stroke(width = sw)
        )
        drawLine(
            color = color,
            start = Offset(w * 0.64f, w * 0.64f),
            end = Offset(w * 0.88f, w * 0.88f),
            strokeWidth = sw,
            cap = StrokeCap.Square
        )
    }
}

@Composable
fun IcBackChevronVector(color: Color = TeraPalette.Ink, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    Canvas(modifier.size(size)) {
        val sw = 1.5.dp.toPx()
        val w = this.size.width
        val h = this.size.height
        val path = Path().apply {
            moveTo(w * 0.65f, h * 0.16f)
            lineTo(w * 0.28f, h * 0.50f)
            lineTo(w * 0.65f, h * 0.84f)
        }
        drawPath(path, color = color, style = Stroke(width = sw, cap = StrokeCap.Square, join = StrokeJoin.Miter))
    }
}

@Composable
fun IcSendArrowVector(color: Color = TeraPalette.Surface, modifier: Modifier = Modifier, size: Dp = 16.dp) {
    Canvas(modifier.size(size)) {
        val sw = 1.5.dp.toPx()
        val w = this.size.width
        val h = this.size.height
        drawLine(color, Offset(w * 0.12f, h * 0.50f), Offset(w * 0.86f, h * 0.50f), strokeWidth = sw)
        val head = Path().apply {
            moveTo(w * 0.56f, h * 0.20f)
            lineTo(w * 0.86f, h * 0.50f)
            lineTo(w * 0.56f, h * 0.80f)
        }
        drawPath(head, color = color, style = Stroke(width = sw, cap = StrokeCap.Square, join = StrokeJoin.Miter))
    }
}

@Composable
fun IcPlusVector(color: Color = TeraPalette.Surface, modifier: Modifier = Modifier, size: Dp = 16.dp) {
    Canvas(modifier.size(size)) {
        val sw = 1.6.dp.toPx()
        val w = this.size.width
        val h = this.size.height
        drawLine(color, Offset(w * 0.12f, h * 0.50f), Offset(w * 0.88f, h * 0.50f), strokeWidth = sw)
        drawLine(color, Offset(w * 0.50f, h * 0.12f), Offset(w * 0.50f, h * 0.88f), strokeWidth = sw)
    }
}

@Composable
fun IcQrVector(modifier: Modifier = Modifier, size: Dp = 18.dp) {
    Canvas(modifier.size(size)) {
        val sw = 1.2.dp.toPx()
        val w = this.size.width
        val box = w * 0.34f
        drawRect(TeraPalette.Ink, Offset(w * 0.10f, w * 0.10f), Size(box, box), style = Stroke(sw))
        drawRect(TeraPalette.Ink, Offset(w * 0.56f, w * 0.10f), Size(box, box), style = Stroke(sw))
        drawRect(TeraPalette.Ink, Offset(w * 0.10f, w * 0.56f), Size(box, box), style = Stroke(sw))
        drawRect(TeraPalette.Ink, Offset(w * 0.58f, w * 0.58f), Size(w * 0.14f, w * 0.14f))
        drawRect(TeraPalette.Signal, Offset(w * 0.76f, w * 0.76f), Size(w * 0.14f, w * 0.14f))
    }
}

@Composable
fun IcBluetoothVector(color: Color = TeraPalette.Signal, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    Canvas(modifier.size(size)) {
        val sw = 1.4.dp.toPx()
        val w = this.size.width
        val h = this.size.height
        val path = Path().apply {
            moveTo(w * 0.25f, h * 0.30f)
            lineTo(w * 0.75f, h * 0.70f)
            lineTo(w * 0.50f, h * 0.90f)
            lineTo(w * 0.50f, h * 0.10f)
            lineTo(w * 0.75f, h * 0.30f)
            lineTo(w * 0.25f, h * 0.70f)
        }
        drawPath(path, color = color, style = Stroke(width = sw, cap = StrokeCap.Square, join = StrokeJoin.Miter))
    }
}

@Composable
fun IcWifiVector(color: Color = TeraPalette.Signal, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    Canvas(modifier.size(size)) {
        val sw = 1.35.dp.toPx()
        val w = this.size.width
        val h = this.size.height
        // Outer arc
        drawArc(
            color = color,
            startAngle = 225f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(w * 0.04f, h * 0.18f),
            size = Size(w * 0.92f, h * 0.92f),
            style = Stroke(width = sw, cap = StrokeCap.Square)
        )
        // Middle arc
        drawArc(
            color = color,
            startAngle = 225f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(w * 0.21f, h * 0.37f),
            size = Size(w * 0.58f, h * 0.58f),
            style = Stroke(width = sw, cap = StrokeCap.Square)
        )
        // Center anchor square (sharp architectural dot)
        val dot = (w * 0.14f).coerceAtLeast(2.dp.toPx())
        drawRect(
            color = color,
            topLeft = Offset((w - dot) / 2f, h * 0.72f),
            size = Size(dot, dot)
        )
    }
}

@Composable
fun IcMoreSquareDots(color: Color = TeraPalette.Ink, modifier: Modifier = Modifier) {
    Canvas(modifier.size(width = 16.dp, height = 18.dp)) {
        val d = 2.8.dp.toPx()
        val x = (size.width - d) / 2f
        drawRect(color, Offset(x, 1.dp.toPx()), Size(d, d))
        drawRect(color, Offset(x, 7.5.dp.toPx()), Size(d, d))
        drawRect(color, Offset(x, 14.dp.toPx()), Size(d, d))
    }
}

@Composable
fun EmptyMeshIllustration(modifier: Modifier = Modifier) {
    Canvas(modifier.size(width = 144.dp, height = 104.dp)) {
        val sw = 1.dp.toPx()
        val cx = size.width / 2f
        val cy = size.height / 2f
        // Subtle crosshair grid
        drawLine(TeraPalette.Hairline, Offset(0f, cy), Offset(size.width, cy), sw)
        drawLine(TeraPalette.Hairline, Offset(cx, 0f), Offset(cx, size.height), sw)
        // Left box (self) & right box (peer)
        val box = 44.dp.toPx()
        val leftTop = Offset(cx - box - 4.dp.toPx(), cy - box * 0.64f)
        val rightTop = Offset(cx + 6.dp.toPx(), cy - box * 0.36f)
        drawRect(TeraPalette.Surface, leftTop, Size(box, box))
        drawRect(TeraPalette.Ink, leftTop, Size(box, box), style = Stroke(sw))
        drawRect(TeraPalette.Surface, rightTop, Size(box, box))
        drawRect(TeraPalette.BorderStrong, rightTop, Size(box, box), style = Stroke(sw))
        // Link line + diamonds
        val p1 = Offset(leftTop.x + box / 2f, leftTop.y + box / 2f)
        val p2 = Offset(rightTop.x + box / 2f, rightTop.y + box / 2f)
        drawLine(TeraPalette.Signal, p1, p2, strokeWidth = 1.2.dp.toPx())
        drawDiamond(p1, 4.dp.toPx(), TeraPalette.Ink)
        drawDiamond(p2, 4.dp.toPx(), TeraPalette.Signal)
    }
}
