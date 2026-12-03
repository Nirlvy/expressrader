package com.expressradar.hyper.ui.hyper

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import android.os.Build

private object HyperCardShape : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val r = with(density) { 22.dp.toPx() }.coerceAtMost(minOf(size.width, size.height) / 2)
        val c = r * 0.72f
        val w = size.width
        val h = size.height
        return Outline.Generic(Path().apply {
            moveTo(r, 0f)
            lineTo(w - r, 0f)
            cubicTo(w - r + c, 0f, w, r - c, w, r)
            lineTo(w, h - r)
            cubicTo(w, h - r + c, w - r + c, h, w - r, h)
            lineTo(r, h)
            cubicTo(r - c, h, 0f, h - r + c, 0f, h - r)
            lineTo(0f, r)
            cubicTo(0f, r - c, r - c, 0f, r, 0f)
            close()
        })
    }
}

@Composable
fun HyperTitle(title: String) {
    Text(title, modifier = Modifier.padding(top = 17.dp, bottom = 4.dp), fontSize = 35.sp,
        lineHeight = 44.sp, color = hyper.text, fontWeight = FontWeight.Bold)
}

@Composable
fun HyperCard(
    modifier: Modifier = Modifier, verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(modifier.fillMaxWidth().clip(HyperCardShape).background(hyper.card).padding(16.dp),
        verticalArrangement = verticalArrangement, content = content)
}

@Composable
fun HyperSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Switch(checked, onCheckedChange, modifier = modifier, colors = SwitchDefaults.colors(
        checkedTrackColor = hyper.blue, checkedThumbColor = Color.White, checkedBorderColor = Color.Transparent,
        uncheckedTrackColor = hyper.switchOff, uncheckedThumbColor = Color.White, uncheckedBorderColor = Color.Transparent
    ))
}

@Composable
fun HyperPill(label: String, modifier: Modifier = Modifier, selected: Boolean = false,
              enabled: Boolean = true, onClick: () -> Unit) {
    val background = if (selected) hyper.blue else hyper.pill
    val text = if (selected) Color.White else hyper.text
    Box(modifier.heightIn(min = 44.dp).clip(CircleShape).background(background)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
        Text(label, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = text.copy(alpha = if (enabled) 1f else 0.45f))
    }
}

@Composable
fun GroupDivider() {
    HorizontalDivider(Modifier.padding(vertical = 9.dp), thickness = 0.5.dp, color = hyper.divider)
}

@Composable
fun SmallText(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, color = hyper.secondary, fontSize = 13.sp, lineHeight = 19.sp)

@Composable
fun SectionTitle(text: String) = Text(text, color = hyper.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)

enum class Tab(val label: String) { PARCELS("快递"), LOCATIONS("位置"), CAPTURE("采集") }

@Composable
fun rememberDockBackdrop(): Pair<Modifier, Modifier> {
    if (Build.VERSION.SDK_INT < 31) return Modifier to Modifier
    val page = rememberGraphicsLayer()
    val frost = rememberGraphicsLayer()
    var pageOrigin by remember { mutableStateOf(Offset.Zero) }
    var dockOrigin by remember { mutableStateOf(Offset.Zero) }
    val surface = Modifier.onGloballyPositioned { pageOrigin = it.positionInRoot() }
        .drawWithContent {
            page.record { this@drawWithContent.drawContent() }
            drawLayer(page)
        }
    val backdrop = Modifier.onGloballyPositioned { dockOrigin = it.positionInRoot() }
        .drawWithContent {
            val offset = pageOrigin - dockOrigin
            val radius = 14.dp.toPx()
            frost.renderEffect = BlurEffect(radius, radius, TileMode.Clamp)
            frost.record {
                translate(offset.x, offset.y) { drawLayer(page) }
            }
            drawLayer(frost)
            drawContent()
        }
    return surface to backdrop
}

@Composable
fun FloatingDock(selected: Tab, onSelect: (Tab) -> Unit, modifier: Modifier = Modifier, backdrop: Modifier = Modifier) {
    Row(
        modifier.widthIn(max = 420.dp).fillMaxWidth().height(62.dp)
            .shadow(12.dp, CircleShape).clip(CircleShape).then(backdrop)
            .background(hyper.card.copy(alpha = 0.84f)).padding(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Tab.entries.forEach { tab ->
            val active = selected == tab
            val accent = if (active) hyper.link else hyper.secondary
            Row(Modifier.weight(1f).fillMaxHeight().clip(CircleShape)
                .background(if (active) hyper.blue.copy(alpha = 0.14f) else Color.Transparent)
                .selectable(active, role = Role.Tab) { onSelect(tab) },
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                TabIcon(tab, accent)
                Spacer(Modifier.width(5.dp))
                Text(tab.label, fontSize = 14.sp, color = accent, fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun TabIcon(tab: Tab, color: Color) {
    Canvas(Modifier.size(19.dp)) {
        val u = size.width / 20
        val stroke = Stroke(1.65f * u)
        fun path(vararg points: Pair<Int, Int>, closed: Boolean = false) = Path().apply {
            moveTo(points.first().first * u, points.first().second * u)
            points.drop(1).forEach { (x, y) -> lineTo(x * u, y * u) }
            if (closed) close()
        }
        when (tab) {
            Tab.PARCELS -> {
                drawPath(path(10 to 2, 18 to 6, 18 to 14, 10 to 18, 2 to 14, 2 to 6, closed = true), color, style = stroke)
                drawPath(path(2 to 6, 10 to 10, 18 to 6), color, style = stroke)
                drawPath(path(10 to 10, 10 to 18), color, style = stroke)
            }
            Tab.LOCATIONS -> {
                drawPath(Path().apply {
                    moveTo(10 * u, 18 * u)
                    cubicTo(7 * u, 15 * u, 3 * u, 11 * u, 3 * u, 8 * u)
                    cubicTo(3 * u, 0f, 17 * u, 0f, 17 * u, 8 * u)
                    cubicTo(17 * u, 11 * u, 13 * u, 15 * u, 10 * u, 18 * u)
                    close()
                }, color, style = stroke)
                drawCircle(color, 2 * u, Offset(10 * u, 8 * u), style = stroke)
            }
            Tab.CAPTURE -> {
                drawPath(path(2 to 7, 2 to 2, 7 to 2), color, style = stroke)
                drawPath(path(13 to 2, 18 to 2, 18 to 7), color, style = stroke)
                drawPath(path(18 to 13, 18 to 18, 13 to 18), color, style = stroke)
                drawPath(path(7 to 18, 2 to 18, 2 to 13), color, style = stroke)
                drawLine(color, Offset(5 * u, 10 * u), Offset(15 * u, 10 * u), 1.6f * u)
            }
        }
    }
}
