package com.expressradar.hyper.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.LinearProgressIndicator
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionSendBroadcast
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.*
import androidx.glance.text.FontFamily
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.expressradar.hyper.MainActivity
import com.expressradar.hyper.R
import com.expressradar.hyper.data.local.UserPickupState
import com.expressradar.hyper.data.local.WidgetParcel
import com.expressradar.hyper.notification.ParcelActions
import com.expressradar.hyper.radar
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

enum class WidgetLayout { VAULT, STRIP, COMPACT }

class ExpressVaultLargeWidget : ExpressWidget(WidgetLayout.VAULT)
class ExpressPickupStripWidget : ExpressWidget(WidgetLayout.STRIP)
class ExpressCompactWidget : ExpressWidget(WidgetLayout.COMPACT)
class ExpressVaultLargeReceiver : GlanceAppWidgetReceiver() { override val glanceAppWidget = ExpressVaultLargeWidget() }
class ExpressPickupStripReceiver : GlanceAppWidgetReceiver() { override val glanceAppWidget = ExpressPickupStripWidget() }
class ExpressCompactReceiver : GlanceAppWidgetReceiver() { override val glanceAppWidget = ExpressCompactWidget() }

abstract class ExpressWidget(private val layout: WidgetLayout) : GlanceAppWidget() {
    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        context.radar.prepareDatabase()
        val repository = context.radar.repository
        val snapshots = combine(repository.widgetParcels, repository.waitingCount, WidgetDataSnapshot::from)
        val initial = snapshots.first()
        provideContent {
            val snapshot by snapshots.collectAsState(initial)
            WidgetContent(layout, snapshot)
        }
    }
}

private val surface = ColorProvider(day = Color.White, night = Color(0xFF1C1C1E))
private val text = ColorProvider(day = Color(0xFF19191B), night = Color(0xFFF7F7F7))
private val secondary = ColorProvider(day = Color(0xFF585860), night = Color(0xFFB6B6BE))
private val pill = ColorProvider(day = Color(0xFFF0F0F2), night = Color(0xFF2C2C2E))
private val blue = ColorProvider(Color(0xFF3482FF))
private val orange = ColorProvider(day = Color(0xFFB34300), night = Color(0xFFFFA160))

@Composable
private fun WidgetContent(layout: WidgetLayout, snapshot: WidgetDataSnapshot) {
    val size = LocalSize.current
    val context = LocalContext.current
    val compact = layout == WidgetLayout.COMPACT || size.width < 190.dp
    val spacious = layout == WidgetLayout.VAULT && size.height >= 180.dp
    val count = if (compact || (!spacious && size.height < 100.dp)) 1 else 2
    val padding = if (compact) 10.dp else 14.dp
    val openApp = actionStartActivity(MainActivity.homeIntent(context))
    Column(GlanceModifier.fillMaxSize().appWidgetBackground().background(surface).cornerRadius(22.dp).padding(padding)) {
        if (spacious || snapshot.pickups.isEmpty()) {
            Row(
                GlanceModifier.fillMaxWidth().clickable(openApp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Image(ImageProvider(R.drawable.ic_notice), null, GlanceModifier.size(18.dp), colorFilter = ColorFilter.tint(blue))
                Spacer(GlanceModifier.width(6.dp))
                Text("速递雷达", style = TextStyle(color = text, fontSize = 13.sp, fontWeight = FontWeight.Bold))
            }
            Spacer(GlanceModifier.height(6.dp))
        }
        val displayed = snapshot.pickups.take(count)
        displayed.forEach { PickupRow(it, compact) }
        snapshot.overflowLabel(displayed.size)?.let { label ->
            Spacer(GlanceModifier.height(3.dp))
            Text(label, GlanceModifier.fillMaxWidth().clickable(openApp),
                style = TextStyle(color = secondary, fontSize = 11.sp), maxLines = 1)
        }
        if (snapshot.pickups.isEmpty() || spacious) {
            snapshot.transit?.let { TransitRow(it) }
                ?: if (snapshot.pickups.isEmpty()) Text("暂无待取件", style = TextStyle(color = secondary, fontSize = 13.sp)) else Unit
        }
    }
}

@Composable
private fun PickupRow(parcel: WidgetParcel, compact: Boolean) {
    val context = LocalContext.current
    val copy = actionStartActivity(ParcelActions.copyIntent(context, parcel.parcelId))
    val picked = actionSendBroadcast(
        ParcelActions.markPickedIntent(context, parcel.parcelId, UserPickupState.WAITING_PICKUP, parcel.pickupRevision)
    )
    val details = actionStartActivity(MainActivity.parcelIntent(context, parcel.parcelId))
    if (compact) {
        Text(parcel.pickupCode.orEmpty(), GlanceModifier.fillMaxWidth().clickable(details),
            style = TextStyle(color = orange, fontSize = 17.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace),
            maxLines = 1)
        Text(parcel.pickupStation ?: "待取件", GlanceModifier.fillMaxWidth().clickable(details), style = TextStyle(color = secondary, fontSize = 11.sp), maxLines = 1)
        Spacer(GlanceModifier.height(3.dp))
        Row {
            WidgetPill("复制", GlanceModifier.clickable(copy))
            Spacer(GlanceModifier.width(4.dp))
            WidgetPill("已取", GlanceModifier.clickable(picked))
        }
    } else {
        Row(GlanceModifier.fillMaxWidth().padding(bottom = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(GlanceModifier.defaultWeight().clickable(details)) {
                Text(parcel.pickupCode.orEmpty(), style = TextStyle(color = orange, fontSize = 17.sp,
                    fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace), maxLines = 1)
                Text(listOfNotNull(parcel.pickupStation, parcel.pickupShelf?.let { "货架 $it" }).joinToString(" · ").ifBlank { "待取件" },
                    style = TextStyle(color = secondary, fontSize = 11.sp), maxLines = 1)
            }
            WidgetPill("复制", GlanceModifier.clickable(copy))
            Spacer(GlanceModifier.width(4.dp))
            WidgetPill("已取", GlanceModifier.clickable(picked))
        }
    }
}

@Composable
private fun WidgetPill(label: String, modifier: GlanceModifier) {
    Box(modifier.background(pill).cornerRadius(16.dp).padding(horizontal = 7.dp, vertical = 5.dp)) {
        Text(label, style = TextStyle(color = text, fontSize = 12.sp))
    }
}

@Composable
private fun TransitRow(parcel: WidgetParcel) {
    val context = LocalContext.current
    Column(GlanceModifier.fillMaxWidth().clickable(actionStartActivity(MainActivity.parcelIntent(context, parcel.parcelId)))) {
        Spacer(GlanceModifier.height(4.dp))
        Text(listOfNotNull(parcel.logisticsStatus.label, parcel.latestCity).joinToString(" · "),
            style = TextStyle(color = text, fontSize = 13.sp), maxLines = 1)
        Spacer(GlanceModifier.height(5.dp))
        LinearProgressIndicator(progress = parcel.logisticsStatus.progress / 5f,
            modifier = GlanceModifier.fillMaxWidth(), color = blue, backgroundColor = pill)
    }
}
