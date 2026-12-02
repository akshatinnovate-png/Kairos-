package com.kairos.assistant.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.sin

object K {
    val bg = Color(0xFF07070B)
    val violet = Color(0xFF7B61FF)
    val cyan = Color(0xFF00D4FF)
    val pink = Color(0xFFFF4FD8)
    val green = Color(0xFF30D158)
    val amber = Color(0xFFFF9F0A)
    val red = Color(0xFFFF453A)
    val yellow = Color(0xFFFFD60A)
    val blue = Color(0xFF0A84FF)
    val text = Color(0xFFF5F5F7)
    val dim = Color(0xA6EBEBF5)
    val faint = Color(0x4DEBEBF5)
    val glass = Color(0x14FFFFFF)
    val stroke = Color(0x1FFFFFFF)
    val spectrum = listOf(violet, cyan, pink, Color(0xFFFFB84F), violet)

    val hero = TextStyle(fontSize = 40.sp, fontWeight = FontWeight.Black, letterSpacing = (-1.6).sp, lineHeight = 42.sp, color = text)
    val h1 = TextStyle(fontSize = 28.sp, fontWeight = FontWeight.Black, letterSpacing = (-0.9).sp, lineHeight = 31.sp, color = text)
    val h2 = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp, color = text)
    val body = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Normal, lineHeight = 22.sp, color = text)
    val small = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium, color = dim)
    val caps = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.6.sp, color = dim)

    val scheme: ColorScheme = darkColorScheme(
        primary = violet, onPrimary = Color.White, secondary = cyan, tertiary = pink,
        background = bg, surface = Color(0xFF111117), onSurface = text, onBackground = text,
        surfaceVariant = Color(0xFF1C1C24), onSurfaceVariant = dim, outline = stroke,
    )
}

@Composable
fun KairosTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = K.scheme, content = content)

/** Slow, living aurora behind every screen. Pure gradients: no blur needed, cheap on GPU. */
@Composable
fun Aurora(modifier: Modifier = Modifier, intensity: Float = 1f) {
    val t = rememberInfiniteTransition(label = "aurora")
    val a by t.animateFloat(0f, (2 * Math.PI).toFloat(), infiniteRepeatable(tween(26_000, easing = LinearEasing)), label = "a")
    Canvas(modifier.fillMaxSize()) {
        drawRect(K.bg)
        val w = size.width; val h = size.height
        fun blob(cx: Float, cy: Float, r: Float, c: Color, alpha: Float) =
            drawCircle(Brush.radialGradient(listOf(c.copy(alpha = alpha * intensity), Color.Transparent), Offset(cx, cy), r), r, Offset(cx, cy))
        blob(w * (0.2f + 0.15f * cos(a)), h * (0.12f + 0.06f * sin(a * 2)), w * 0.9f, K.violet, 0.38f)
        blob(w * (0.9f + 0.1f * sin(a)), h * (0.3f + 0.08f * cos(a)), w * 0.8f, K.cyan, 0.20f)
        blob(w * (0.6f + 0.2f * cos(a + 2f)), h * (0.75f + 0.05f * sin(a)), w * 1.0f, K.pink, 0.16f)
        blob(w * (0.1f + 0.1f * sin(a + 1f)), h * 0.95f, w * 0.7f, K.blue, 0.14f)
        drawRect(Brush.verticalGradient(listOf(Color.Transparent, K.bg.copy(alpha = 0.55f), K.bg)))
    }
}

/** The Kairos orb: three light-fields orbiting inside a glass sphere. Reacts to voice level and thinking. */
@Composable
fun KairosOrb(size: Dp, level: Float = 0f, thinking: Boolean = false, modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "orb")
    val speed = if (thinking) 2600 else 7000
    val a by t.animateFloat(0f, (2 * Math.PI).toFloat(), infiniteRepeatable(tween(speed, easing = LinearEasing)), label = "spin")
    val breathe by t.animateFloat(0.94f, 1.04f, infiniteRepeatable(tween(2200, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "breathe")
    val lv by animateFloatAsState(level, spring(dampingRatio = 0.55f, stiffness = 300f), label = "lv")
    Canvas(modifier.size(size).scale(breathe + lv * 0.18f)) {
        val r = this.size.minDimension / 2f
        val c = center
        // outer glow
        drawCircle(Brush.radialGradient(listOf(K.violet.copy(alpha = 0.45f + lv * 0.3f), Color.Transparent), c, r * 1.0f), r, c)
        val core = r * 0.72f
        drawCircle(Color(0xFF0B0B18), core, c)
        val fields = listOf(K.violet to 0f, K.cyan to 2.1f, K.pink to 4.2f)
        fields.forEachIndexed { i, (col, ph) ->
            val ang = a * (1f + i * 0.35f) + ph
            val d = core * (0.32f + 0.12f * sin(a * 2 + i) + lv * 0.15f)
            val p = Offset(c.x + cos(ang) * d, c.y + sin(ang) * d)
            drawCircle(Brush.radialGradient(listOf(col.copy(alpha = 0.95f), col.copy(alpha = 0f)), p, core * (0.85f + lv * 0.3f)), core, c, blendMode = BlendMode.Plus)
        }
        // glass highlight + rim
        drawCircle(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.55f), Color.Transparent), Offset(c.x - core * 0.35f, c.y - core * 0.45f), core * 0.55f), core, c)
        drawCircle(Brush.sweepGradient(K.spectrum, c), core, c, style = Stroke(width = r * 0.035f), alpha = 0.85f)
    }
}

/** Animated light running around the screen edges (the "assistant is here" cue). */
@Composable
fun EdgeGlow(level: Float, thinking: Boolean, modifier: Modifier = Modifier, cornerDp: Dp = 44.dp) {
    val t = rememberInfiniteTransition(label = "edge")
    val ang by t.animateFloat(0f, 360f, infiniteRepeatable(tween(if (thinking) 1800 else 4200, easing = LinearEasing)), label = "ang")
    val pulse by t.animateFloat(0.75f, 1f, infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "pulse")
    val lv by animateFloatAsState(level, spring(dampingRatio = 0.6f, stiffness = 260f), label = "lv")
    val colors = remember { K.spectrum.map { it.toArgb() }.toIntArray() }
    Canvas(modifier.fillMaxSize()) {
        val sh = android.graphics.SweepGradient(center.x, center.y, colors, null).apply {
            setLocalMatrix(android.graphics.Matrix().apply { setRotate(ang, center.x, center.y) })
        }
        val brush = ShaderBrush(sh)
        val cr = cornerDp.toPx()
        val boost = (if (thinking) pulse else 0.85f) + lv * 0.9f
        listOf(46f to 0.10f, 26f to 0.20f, 12f to 0.45f, 4f to 1f).forEach { (wDp, alpha) ->
            val sw = wDp.dp.toPx() * (0.7f + boost * 0.5f)
            drawRoundRect(brush, Offset(-sw * 0.15f, -sw * 0.15f), Size(size.width + sw * 0.3f, size.height + sw * 0.3f), CornerRadius(cr, cr),
                style = Stroke(sw), alpha = (alpha * boost).coerceIn(0f, 1f))
        }
    }
}

@Composable
fun Glass(
    modifier: Modifier = Modifier,
    corner: Dp = 28.dp,
    tint: Color = Color.Transparent,
    padding: PaddingValues = PaddingValues(18.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(corner)
    var m = modifier.clip(shape)
        .background(Brush.verticalGradient(listOf(Color(0x1FFFFFFF), Color(0x0AFFFFFF))))
        .background(Brush.linearGradient(listOf(tint.copy(alpha = tint.alpha * 0.35f), Color.Transparent)))
        .border(1.dp, Brush.verticalGradient(listOf(Color(0x33FFFFFF), Color(0x0DFFFFFF))), shape)
    if (onClick != null) m = m.clickable(onClick = onClick)
    Column(m.padding(padding), content = content)
}

@Composable
fun Pill(text: String, icon: ImageVector? = null, color: Color = K.text, bg: Color = Color(0x1AFFFFFF), modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    var m = modifier.clip(CircleShape).background(bg).border(1.dp, Color(0x14FFFFFF), CircleShape)
    if (onClick != null) m = m.clickable(onClick = onClick)
    Row(m.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (icon != null) Icon(icon, null, tint = color, modifier = Modifier.size(15.dp))
        Text(text, color = color, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
fun GradientButton(text: String, modifier: Modifier = Modifier, icon: ImageVector? = null, enabled: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Row(
        modifier.clip(shape).background(if (enabled) Brush.linearGradient(listOf(K.violet, Color(0xFF4F7BFF), K.cyan)) else Brush.linearGradient(listOf(Color(0x33FFFFFF), Color(0x22FFFFFF))))
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
    ) {
        if (icon != null) Icon(icon, null, tint = Color.White, modifier = Modifier.size(18.dp))
        Text(text, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
    }
}

@Composable
fun Dot(color: Color, size: Dp = 8.dp) = Box(Modifier.size(size).clip(CircleShape).background(color))

@Composable
fun Scrim(onTap: () -> Unit, content: @Composable BoxScope.() -> Unit) {
    Box(Modifier.fillMaxSize().clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onTap), content = content)
}
