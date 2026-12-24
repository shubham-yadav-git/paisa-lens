package com.shubhamy.paisalens.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object Brand {
    val Teal = Color(0xFF0F5E5C)
    val TealDark = Color(0xFF0A3F3E)
    val Mint = Color(0xFF3DDC97)
    val Paper = Color(0xFFFAF8F3)
    val Ink = Color(0xFF1C2321)
    val Coral = Color(0xFFE76F51)
    /** Categorical palette for charts, colour-blind-friendly order. */
    val Series = listOf(Color(0xFF0F5E5C), Color(0xFF3DDC97), Color(0xFFE9C46A), Color(0xFFE76F51), Color(0xFF5B8DEF),
        Color(0xFF9B6BCE), Color(0xFF2A9D8F), Color(0xFFF4A261), Color(0xFF8D99AE), Color(0xFFD6668C))
}

private val Light = lightColorScheme(
    primary = Brand.Teal, onPrimary = Color.White, primaryContainer = Color(0xFFCDEDE4), onPrimaryContainer = Brand.TealDark,
    secondary = Color(0xFF1E8A63), onSecondary = Color.White, secondaryContainer = Color(0xFFD5F7E8), onSecondaryContainer = Color(0xFF0B3D2A),
    tertiary = Brand.Coral,
    background = Brand.Paper, onBackground = Brand.Ink, surface = Brand.Paper, onSurface = Brand.Ink,
    surfaceVariant = Color(0xFFECE9E1), onSurfaceVariant = Color(0xFF4A524F),
    surfaceContainer = Color(0xFFF2EFE8), surfaceContainerHigh = Color(0xFFECE9E1), surfaceContainerLow = Color(0xFFF6F3EC),
    outline = Color(0xFF7A827F), outlineVariant = Color(0xFFD5D2CA),
)

private val Dark = darkColorScheme(
    primary = Brand.Mint, onPrimary = Color(0xFF00382A), primaryContainer = Brand.TealDark, onPrimaryContainer = Color(0xFFCDEDE4),
    secondary = Color(0xFF8FD9BC), onSecondary = Color(0xFF00382A), secondaryContainer = Color(0xFF16473A), onSecondaryContainer = Color(0xFFD5F7E8),
    tertiary = Color(0xFFF4A28C),
    background = Color(0xFF121816), onBackground = Color(0xFFE3E8E5), surface = Color(0xFF121816), onSurface = Color(0xFFE3E8E5),
    surfaceVariant = Color(0xFF2A3230), onSurfaceVariant = Color(0xFFBEC6C3),
    surfaceContainer = Color(0xFF1B2220), surfaceContainerHigh = Color(0xFF232B29), surfaceContainerLow = Color(0xFF171E1C),
    outline = Color(0xFF89928F), outlineVariant = Color(0xFF3B4441),
)

@Composable
fun PaisaTheme(content: @Composable () -> Unit) {
    // Dynamic colour is intentionally off: the brand stays recognisable.
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}

/** The privacy promise, shown on every main screen. */
@Composable
fun PrivacyTag(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, compact: Boolean = false) {
    val shape = RoundedCornerShape(50)
    Surface(
        modifier = modifier,
        shape = shape,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        onClick = onClick ?: {},
        enabled = onClick != null,
    ) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Lock, null, Modifier.size(12.dp))
            Spacer(Modifier.width(5.dp))
            // Compact form for the app bar; the full promise is one tap away (Privacy tab).
            Text(if (compact) "Offline · No ads" else "Offline · No internet · No ads · No tracking", fontSize = 11.sp, fontWeight = FontWeight.Medium)
        }
    }
}

/** The logo mark drawn in Compose (same geometry as the launcher icon). */
@Composable
fun LensMark(size: Dp, ring: Color = Brand.Mint, glyph: Color = Brand.Paper, background: Color? = Brand.Teal) {
    Canvas(Modifier.size(size).let { m -> if (background != null) m.background(background, RoundedCornerShape(size * 0.28f)) else m }) {
        val s = this.size.minDimension / 108f
        fun o(x: Float, y: Float) = Offset(x * s, y * s)
        drawLine(ring, o(63f, 63f), o(74f, 74f), strokeWidth = 8 * s, cap = StrokeCap.Round)
        drawCircle(ring, radius = 18 * s, center = o(50f, 50f), style = Stroke(5.5f * s))
        val p = Path().apply {
            moveTo(43 * s, 40.5f * s); lineTo(57 * s, 40.5f * s)
            moveTo(43 * s, 46 * s); lineTo(57 * s, 46 * s)
            moveTo(47 * s, 40.5f * s); cubicTo(55 * s, 40.5f * s, 55 * s, 51.5f * s, 47 * s, 51.5f * s)
            lineTo(43 * s, 51.5f * s); lineTo(54 * s, 61 * s)
        }
        drawPath(p, glyph, style = Stroke(3 * s, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}
