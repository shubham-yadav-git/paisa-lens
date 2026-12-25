package com.shubhamy.paisalens.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.shubhamy.paisalens.core.*

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier, trailing: @Composable (() -> Unit)? = null) {
    Row(modifier.fillMaxWidth().padding(top = 20.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        trailing?.invoke()
    }
}

@Composable
fun StatTile(label: String, value: String, modifier: Modifier = Modifier, accent: Color = MaterialTheme.colorScheme.onSurface, onClick: (() -> Unit)? = null) {
    val m = if (onClick != null) modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick) else modifier
    Surface(m, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(14.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = accent, maxLines = 1)
        }
    }
}

/** Horizontal bar with label and value: used for category and merchant breakdowns. */
@Composable
fun BarRow(label: String, value: Long, max: Long, color: Color, leading: String? = null, sub: String? = null, onClick: (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick) else Modifier).padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (leading != null) Text(leading, modifier = Modifier.width(28.dp))
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub != null) Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(end = 8.dp))
            Text(Amounts.format(value), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        }
        Spacer(Modifier.height(4.dp))
        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
            Box(Modifier.fillMaxWidth(if (max <= 0) 0f else (value.toFloat() / max).coerceIn(0.02f, 1f)).fillMaxHeight().background(color, RoundedCornerShape(3.dp)))
        }
    }
}

/** Simple vertical bar chart; the last bar (current period) is highlighted. [onBarClick] makes each bar tappable. */
@Composable
fun ColumnChart(values: List<Pair<String, Long>>, modifier: Modifier = Modifier, highlightLast: Boolean = true, onBarClick: ((Int) -> Unit)? = null) {
    val base = MaterialTheme.colorScheme.primary
    val dim = base.copy(alpha = 0.35f)
    val max = values.maxOfOrNull { it.second }?.coerceAtLeast(1) ?: 1
    Column(modifier) {
      Box(Modifier.fillMaxWidth().height(120.dp)) {
        if (onBarClick != null) Row(Modifier.matchParentSize()) {
            values.forEachIndexed { i, (l, v) ->
                Box(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(6.dp)).clickable(onClickLabel = "Show transactions") { onBarClick(i) }
                    .semantics { contentDescription = "$l: ${Amounts.format(v)}" })
            }
        }
        Canvas(Modifier.matchParentSize()) {
            val n = values.size.coerceAtLeast(1)
            val slot = size.width / n
            val w = slot * 0.56f
            values.forEachIndexed { i, (_, v) ->
                val h = size.height * v / max
                val c = if (!highlightLast || i == values.lastIndex) base else dim
                drawRoundRect(c, Offset(i * slot + (slot - w) / 2, size.height - h), Size(w, h.coerceAtLeast(2f)), CornerRadius(6f, 6f))
            }
        }
      }
        Row(Modifier.fillMaxWidth()) {
            values.forEach { (l, _) -> Text(l, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center) }
        }
    }
}

@Composable
fun CategoryDot(c: Category) {
    Box(Modifier.size(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        Text(c.emoji)
    }
}

fun categoryColor(c: Category): Color = Brand.Series[c.ordinal % Brand.Series.size]

@Composable
fun EmptyState(title: String, body: String, action: @Composable (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().padding(vertical = 40.dp, horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        LensMark(64.dp)
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (action != null) { Spacer(Modifier.height(16.dp)); action() }
    }
}
