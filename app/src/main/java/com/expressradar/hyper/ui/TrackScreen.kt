package com.expressradar.hyper.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import com.expressradar.hyper.capture.Carrier
import com.expressradar.hyper.capture.CarrierDetector
import com.expressradar.hyper.capture.StationSanitizer
import com.expressradar.hyper.data.local.*
import com.expressradar.hyper.notification.ParcelActions
import com.expressradar.hyper.radar
import com.expressradar.hyper.tracking.ChinaCityLocator
import com.expressradar.hyper.tracking.City
import com.expressradar.hyper.ui.hyper.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun partitionTrackParcels(all: List<ParcelWithNodes>): Pair<List<ParcelWithNodes>, List<ParcelWithNodes>> =
    all.partition { !isParcelProcessed(it.parcel) }

@Composable
fun TrackScreen(
    all: List<ParcelWithNodes>, selectedId: String?, prefs: UserPreferences, resumeCount: Int, clearingCookies: Boolean,
    select: (String?) -> Unit, pickUp: (ParcelEntity) -> Unit, delete: (String) -> Unit,
    message: (String) -> Unit,
    updateCarrier: (String, String, Carrier?) -> Unit
) {
    val context = LocalContext.current
    val selected = all.firstOrNull { it.parcel.parcelId == selectedId }
    val number = selected?.parcel?.normalizedTrackingNumber?.takeIf(String::isNotBlank)
    var webOpen by remember(selectedId, number, clearingCookies) { mutableStateOf(false) }
    var initialSource by remember(selectedId, number) { mutableStateOf<WebTrackingSource?>(null) }
    var processedExpanded by rememberSaveable { mutableStateOf(false) }
    var shortcutRefresh by remember { mutableIntStateOf(0) }
    val shortcuts = if (selected == null) {
        remember(context, resumeCount, shortcutRefresh) { installedQuickJumpShortcuts(context) }
    } else emptyList()
    val (active, processed) = remember(all) { partitionTrackParcels(all) }
    val overviewScroll = rememberLazyListState()
    val detailScroll = key(selectedId) { rememberLazyListState() }
    if (!clearingCookies && webOpen && selected != null && number != null) {
        val queryCarrier = Carrier.fromCode(selected.parcel.confirmedCarrierCode) ?: CarrierDetector.suggestedCarrier(number)
        InAppTrackingWebDialog(selected.parcel.parcelId, number, queryCarrier,
            context.radar.repository, initialSource, dismiss = { webOpen = false })
    }
    LazyColumn(state = if (selected == null) overviewScroll else detailScroll, contentPadding = PaddingValues(start = 19.dp, end = 19.dp, bottom = 112.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
        item { HyperTitle("位置") }
        if (selected != null) {
            item { HyperPill("‹ 全部包裹") { select(null) } }
            item {
                ParcelLocation(selected, prefs, pickUp, delete, message, updateCarrier, webEnabled = !clearingCookies) { source ->
                    if (!clearingCookies) {
                        initialSource = source
                        webOpen = true
                    }
                }
            }
            item { SectionTitle("物流时间轴") }
            item {
                HyperCard {
                    val nodes = selected.chronologicalNodes.asReversed()
                    if (nodes.isEmpty()) SmallText("暂无本地物流节点")
                    nodes.forEachIndexed { index, node ->
                        if (index > 0) GroupDivider()
                        val detail = node.description.takeIf { it != node.status.label }
                        Text(listOfNotNull(node.status.label, node.city).joinToString(" · "), color = hyper.text)
                        SmallText(listOfNotNull(formatTime(node.eventAt), detail).joinToString(" · "))
                    }
                }
            }
        } else {
            if (all.isEmpty()) item { HyperCard { SmallText("添加包裹后可在这里查看物流节点和驿站。") } }
            items(active, key = { it.parcel.parcelId }) { entry ->
                HyperCard {
                    ParcelHeading(entry.parcel)
                    val latest = entry.chronologicalNodes.lastOrNull()
                    SmallText(listOfNotNull(entry.parcel.logisticsStatus.label, latest?.city, latest?.let { formatTime(it.eventAt) })
                        .joinToString(" · "))
                    Spacer(Modifier.height(5.dp))
                    HyperPill("查看位置") { select(entry.parcel.parcelId) }
                }
            }
            item { OfficialLinks(message) }
            if (shortcuts.isNotEmpty()) item {
                QuickJumpCard(shortcuts) { shortcut ->
                    openQuickJumpFromTrack(context, shortcut, message) { shortcutRefresh++ }
                }
            }
            if (processed.isNotEmpty()) {
                item {
                    HyperCard {
                        HyperPill("已处理 · ${processed.size}", selected = processedExpanded) {
                            processedExpanded = !processedExpanded
                        }
                    }
                }
                if (processedExpanded) items(processed, key = { it.parcel.parcelId }) { entry ->
                    HyperCard {
                        ParcelHeading(entry.parcel)
                        SmallText(entry.parcel.userPickupState.label)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            HyperPill("查看详情") { select(entry.parcel.parcelId) }
                            HyperPill("删除") { delete(entry.parcel.parcelId) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ParcelLocation(
    entry: ParcelWithNodes, prefs: UserPreferences, pickUp: (ParcelEntity) -> Unit, delete: (String) -> Unit,
    message: (String) -> Unit,
    updateCarrier: (String, String, Carrier?) -> Unit, webEnabled: Boolean, openWeb: (WebTrackingSource?) -> Unit
) {
    val context = LocalContext.current
    val parcel = entry.parcel
    val id = parcel.parcelId
    val carrier = Carrier.fromCode(parcel.confirmedCarrierCode)
    val number = parcel.normalizedTrackingNumber
    val suggestion = if (carrier == null && !parcel.isDemo) CarrierDetector.suggestedCarrier(number) else null
    val officialCarrier = carrier ?: suggestion
    val node = entry.chronologicalNodes.lastOrNull()
    val city = node?.city?.let(ChinaCityLocator::locate)
    val station = StationSanitizer.clean(parcel.pickupStation, parcel.pickupCode, prefs.phoneLastFour)
    HyperCard {
        parcel.pickupCode?.let { code ->
            Text(code, color = hyper.orange, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold,
                fontSize = if (code.length > 16) 27.sp else 37.sp, lineHeight = 46.sp)
            SmallText(listOfNotNull(station ?: "驿站未记录", parcel.pickupShelf?.let { "货架 $it" },
                parcel.pickupEvidenceAt.takeIf { it > 0 }?.let { "记录于 ${formatTime(it)}" }).joinToString(" · "))
            GroupDivider()
        }
        ParcelHeading(parcel)
        SmallText(listOfNotNull(carrier?.label, parcel.normalizedTrackingNumber, parcel.logisticsStatus.label)
            .joinToString(" · "))
        SmallText(parcel.userPickupState.label)
        if (parcel.logisticsStatus.progress > 0) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(progress = { parcel.logisticsStatus.progress / 5f }, modifier = Modifier.fillMaxWidth(),
                color = hyper.blue, trackColor = hyper.pill)
        }
        GroupDivider()
        if (city != null) {
            SectionTitle("最近物流节点")
            SmallText("${city.name} · ${formatTime(node.eventAt)}")
            Spacer(Modifier.height(8.dp))
            VectorCity(city)
        } else {
            SmallText(node?.let { "最近物流节点 · ${formatTime(it.eventAt)} · 城市未识别" } ?: "暂无可定位的物流节点")
        }
        GroupDivider()
        if (!number.isNullOrBlank()) {
            HyperPill("内嵌查物流", selected = true, enabled = webEnabled, onClick = { openWeb(null) })
            GroupDivider()
        }
        if (number != null && !parcel.isDemo) {
            CarrierPicker(carrier, suggestion) { updateCarrier(id, number, it) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            parcel.sourceAppPackage?.let { pkg ->
                val label = sourceAppLabel(pkg)
                if (label != null) HyperPill("打开$label") {
                    val intent = context.packageManager.getLaunchIntentForPackage(pkg)
                    if (intent == null || !launchIntent(context, intent)) message("未找到可打开的$label")
                }
            }
            if (!parcel.isDemo && officialCarrier != null && number != null &&
                CarrierDetector.normalizeNumber(number)?.let(CarrierDetector::isImportWaybill) == true) {
                HyperPill("${officialCarrier.label}官网查件", enabled = webEnabled) {
                    ParcelActions.copySensitive(context, "运单号", number)
                    Toast.makeText(context, "已复制运单号，正前往${officialCarrier.label}官网查件", Toast.LENGTH_SHORT).show()
                    openWeb(WebTrackingSource.OFFICIAL)
                }
            }
            if (number != null) HyperPill("复制运单号", selected = true) {
                ParcelActions.copySensitive(context, "运单号", number)
            }
        }
        if (station != null) {
            GroupDivider()
            SectionTitle("取件驿站")
            if (parcel.pickupCode == null) SmallText(station)
            val intent = stationMapIntent(parcel, prefs.phoneLastFour)
            if (intent != null) HyperPill("地图搜索驿站") {
                if (!launchIntent(context, intent)) message("没有可处理地图搜索的应用")
            }
        }
        GroupDivider()
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (isParcelWaitingPickup(parcel)) {
                parcel.pickupCode?.let { code -> HyperPill("复制取件码", selected = true) { ParcelActions.copySensitive(context, "取件码", code) } }
                HyperPill("已取") { pickUp(parcel) }
            }
            HyperPill("删除") { delete(id) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickJumpCard(shortcuts: List<QuickJumpShortcut>, open: (QuickJumpShortcut) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    HyperCard(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HyperPill(if (expanded) "收起购物 App" else "快速打开购物 App", selected = expanded) { expanded = !expanded }
        if (expanded) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            shortcuts.forEach { shortcut -> HyperPill(shortcut.label) { open(shortcut) } }
        }
    }
}

internal fun openQuickJumpFromTrack(
    context: Context, shortcut: QuickJumpShortcut, message: (String) -> Unit, refresh: () -> Unit
) {
    if (!launchQuickJumpShortcut(context, shortcut)) {
        refresh()
        message("无法打开${shortcut.appLabel}，可能已卸载或禁用")
    }
}

internal fun sourceAppLabel(packageName: String?): String? = when (packageName) {
    "com.xunmeng.pinduoduo" -> "拼多多"
    "com.taobao.taobao" -> "淘宝"
    "com.jingdong.app.mall" -> "京东"
    "com.ss.android.ugc.aweme" -> "抖音"
    "com.cainiao.wireless" -> "菜鸟"
    else -> null
}

internal fun stationMapIntent(parcel: ParcelEntity, phoneLastFour: String): Intent? {
    if (parcel.isDemo) return null
    val station = StationSanitizer.forMapQuery(parcel.pickupStation, parcel.pickupCode, phoneLastFour) ?: return null
    return Intent(Intent.ACTION_VIEW, "geo:0,0?q=${Uri.encode(station)}".toUri())
}

@Composable
private fun OfficialLinks(message: (String) -> Unit) {
    val context = LocalContext.current
    HyperCard {
        SectionTitle("官方查件")
        Spacer(Modifier.height(5.dp))
        Carrier.entries.chunked(3).forEach { group ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                group.forEach { carrier ->
                    HyperPill(carrier.label) {
                        if (!openUri(context, carrier.officialUrl.toUri())) message("没有可打开查件页面的应用")
                    }
                }
            }
            Spacer(Modifier.height(5.dp))
        }
    }
}

@Composable
private fun VectorCity(city: City) {
    val line = hyper.divider
    val fill = hyper.blue.copy(alpha = 0.13f)
    val blue = hyper.blue
    val background = hyper.pill
    var rendered by remember(city) { mutableStateOf(false) }
    LaunchedEffect(city) { rendered = true }
    val opacity by animateFloatAsState(if (rendered) 1f else 0f, label = "最近物流节点")
    val contour = listOf(
        75 to 39, 79 to 42, 87 to 49, 91 to 45, 96 to 42, 104 to 42, 112 to 46, 120 to 48, 123 to 53,
        134 to 48, 130 to 43, 123 to 39, 122 to 32, 120 to 27, 114 to 22, 108 to 21, 103 to 23,
        98 to 24, 97 to 28, 92 to 27, 86 to 28, 81 to 31, 79 to 35
    )
    Canvas(Modifier.fillMaxWidth().height(133.dp).clip(RoundedCornerShape(16.dp)).background(background)) {
        fun point(lon: Double, lat: Double): Offset = Offset(
            ((lon - 68) / 73 * size.width).toFloat(), ((55 - lat) / 38 * size.height).toFloat()
        )
        for (lon in 80..130 step 10) drawLine(line, point(lon.toDouble(), 17.0), point(lon.toDouble(), 55.0))
        for (lat in 20..50 step 10) drawLine(line, point(68.0, lat.toDouble()), point(141.0, lat.toDouble()))
        drawPath(Path().apply {
            contour.forEachIndexed { index, (lon, lat) ->
                val p = point(lon.toDouble(), lat.toDouble())
                if (index == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y)
            }
            close()
        }, fill)
        val location = point(city.longitude, city.latitude)
        drawCircle(blue.copy(alpha = 0.23f * opacity), 11.dp.toPx(), location)
        drawCircle(blue.copy(alpha = opacity), 5.dp.toPx(), location)
    }
    Text("离线城市示意", color = hyper.secondary, fontSize = 11.sp)
}

internal fun formatTime(time: Long): String =
    DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(time))
