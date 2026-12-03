package com.expressradar.hyper.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.expressradar.hyper.capture.*
import com.expressradar.hyper.data.local.*
import com.expressradar.hyper.notification.ParcelActions
import com.expressradar.hyper.ui.hyper.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class ParcelFilter(val label: String) { ALL("全部"), PICKUP("待取件"), TRANSIT("在途"), DONE("已完成") }

private val pickupTimeFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())

internal fun homeParcelSection(parcel: ParcelEntity): ParcelFilter = when {
    isParcelWaitingPickup(parcel) -> ParcelFilter.PICKUP
    isParcelProcessed(parcel) -> ParcelFilter.DONE
    else -> ParcelFilter.TRANSIT
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    parcels: List<ParcelWithNodes>, refreshing: Boolean, onRefresh: () -> Unit,
    onAdd: () -> Unit, onPaste: () -> Unit,
    onDetails: (String) -> Unit, onPickup: (ParcelEntity) -> Unit, onDelete: (String) -> Unit
) {
    var filter by rememberSaveable { mutableStateOf(ParcelFilter.ALL) }
    val sections = remember(parcels) {
        parcels.groupBy { (parcel) -> homeParcelSection(parcel) }
    }
    val waiting = sections[ParcelFilter.PICKUP].orEmpty().sortedWith(waitingPickupOrder)
    val done = sections[ParcelFilter.DONE].orEmpty()
    val active = sections[ParcelFilter.TRANSIT].orEmpty()
    val collisions = waiting.mapNotNull { it.parcel.pickupCode }.groupingBy { it }.eachCount()
    val realWaitingCount = waiting.count { !it.parcel.isDemo && it.parcel.pickupCode != null }

    PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) {
        LazyColumn(contentPadding = PaddingValues(start = 19.dp, end = 19.dp, bottom = 112.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
            item {
                HyperTitle("快递")
                Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    HyperPill("＋ 手动添加", selected = true, onClick = onAdd)
                    HyperPill("粘贴导入", onClick = onPaste)
                }
            }
            item {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ParcelFilter.entries.forEach { option -> HyperPill(option.label, selected = filter == option) { filter = option } }
                }
            }
            if (filter in setOf(ParcelFilter.ALL, ParcelFilter.PICKUP) && waiting.isNotEmpty()) {
                item {
                    SectionTitle(if (realWaitingCount == 0 && waiting.all { it.parcel.isDemo }) {
                        "演示待取件 · ${waiting.size}"
                    } else "待取件 · $realWaitingCount")
                }
                items(waiting, key = { it.parcel.parcelId }) { entry ->
                    val p = entry.parcel
                    val collision = (collisions[p.pickupCode] ?: 0) > 1
                    PickupCard(entry, collision, { onDetails(p.parcelId) }, { onPickup(p) }, { onDelete(p.parcelId) })
                }
            }
            val groups = when (filter) {
                ParcelFilter.ALL -> listOf("在途与待更新" to active, "已完成" to done)
                ParcelFilter.TRANSIT -> listOf("在途与待更新" to active)
                ParcelFilter.DONE -> listOf("已完成" to done)
                else -> emptyList()
            }
            for ((heading, entries) in groups.filter { it.second.isNotEmpty() }) {
                item { SectionTitle(heading) }
                items(entries, key = { it.parcel.parcelId }) { entry ->
                    ParcelRow(entry.parcel, { onDetails(entry.parcel.parcelId) }, { onDelete(entry.parcel.parcelId) })
                }
            }
            val count = when (filter) {
                ParcelFilter.ALL -> parcels.size
                ParcelFilter.PICKUP -> waiting.size
                ParcelFilter.TRANSIT -> active.size
                ParcelFilter.DONE -> done.size
            }
            if (count == 0) item {
                HyperCard { SmallText(if (filter == ParcelFilter.ALL) "添加包裹，或从短信和其他 App 分享物流文本。" else "这个分类暂无包裹。") }
            }
        }
    }
}

@Composable
private fun PickupCard(entry: ParcelWithNodes, collision: Boolean, details: () -> Unit, pickup: () -> Unit, delete: () -> Unit) {
    val context = LocalContext.current
    val p = entry.parcel
    HyperCard {
        ParcelHeading(p)
        Text(p.pickupCode.orEmpty(), fontSize = if (p.pickupCode.orEmpty().length > 16) 27.sp else 37.sp, lineHeight = 48.sp,
            color = hyper.orange, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
        val pickupTime = p.pickupEvidenceAt.takeIf { it > 0 }?.let { pickupTimeFormat.format(Instant.ofEpochMilli(it)) }
        val station = listOfNotNull(p.pickupStation, p.pickupShelf?.let { "货架 $it" })
            .joinToString(" · ").ifBlank { "驿站未记录" }
        SmallText(listOfNotNull(pickupTime, station).joinToString(" · "))
        if (collision) SmallText("存在相同取件码的多条记录，请核对驿站后核销", Modifier.padding(top = 4.dp))
        GroupDivider()
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            HyperPill("复制", selected = true) { p.pickupCode?.let { ParcelActions.copySensitive(context, "取件码", it) } }
            HyperPill("已取", onClick = pickup)
            HyperPill("详情", onClick = details)
            HyperPill("删除", onClick = delete)
        }
    }
}

@Composable
private fun ParcelRow(p: ParcelEntity, details: () -> Unit, delete: () -> Unit) {
    HyperCard {
        ParcelHeading(p)
        SmallText(listOfNotNull(Carrier.fromCode(p.confirmedCarrierCode)?.label, p.normalizedTrackingNumber,
            p.userPickupState.label.takeIf { p.userPickupState == UserPickupState.PICKED_UP } ?: p.logisticsStatus.label)
            .joinToString(" · "))
        GroupDivider()
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HyperPill("详情", selected = true, onClick = details)
            HyperPill("删除", onClick = delete)
        }
    }
}

@Composable
internal fun ParcelHeading(p: ParcelEntity) {
    val title = p.title ?: Carrier.fromCode(p.confirmedCarrierCode)?.label ?: "包裹"
    Text(if (p.isDemo && !title.startsWith("演示")) "演示 · $title" else title,
        fontSize = 16.sp, color = hyper.text, fontWeight = FontWeight.SemiBold)
}

internal data class ManualWaybillInput(val text: String = "", val carrier: Carrier? = null, val carrierSelected: Boolean = false) {
    fun edit(value: String) = if (text == value) this else ManualWaybillInput(value)
    fun select(value: Carrier?) = copy(carrier = value, carrierSelected = true)

    fun waybill(): CaptureFields? = CarrierDetector.detectBareOrPrefixedNumber(text)?.let {
        val selected = if (carrierSelected) carrier else Carrier.fromCode(it.confirmedCarrierCode)
        it.copy(confirmedCarrierCode = selected?.name)
    }
}

@Composable
internal fun ManualParcelDialog(
    onDismiss: () -> Unit, onPaste: () -> String?, onSave: (CaptureFields) -> Unit,
    onPreview: (List<CaptureFields>) -> Unit,
    customRules: List<CustomPickupRule> = emptyList()
) {
    var input by remember { mutableStateOf(ManualWaybillInput()) }
    var expanded by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var station by remember { mutableStateOf("") }
    var shelf by remember { mutableStateOf("") }
    val waybill = remember(input) { input.waybill() }
    val preview = remember(input.text, waybill == null, customRules) {
        if (waybill == null) SmsPickupParser.parseUserImport(input.text, customRules) else emptyList()
    }
    val pickupCode = SmsPickupParser.normalizeCode(code)
    val valid = preview.isNotEmpty() ||
        ((title.isNotBlank() || pickupCode != null || waybill != null) &&
            (code.isBlank() || pickupCode != null) && (input.text.isBlank() || waybill != null))

    fun edit(value: String, pasted: Boolean) {
        val bounded = value.take(SmsPickupParser.MAX_TEXT + 1)
        if (pasted) {
            val items = SmsPickupParser.parseUserImport(bounded, customRules)
            if (items.size > 1) {
                onPreview(items)
                return
            }
        }
        input = input.edit(bounded)
    }

    AlertDialog(onDismissRequest = onDismiss, title = { Text("手动添加") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(input.text, { edit(it, pasted = it.length - input.text.length > 1) },
                    label = { Text("快递单号（或粘贴取件短信）") },
                    maxLines = 4, modifier = Modifier.weight(1f))
                HyperPill("粘贴") { onPaste()?.let { edit(it, pasted = true) } }
            }
            if (waybill != null) CarrierPicker(
                confirmed = Carrier.fromCode(waybill.confirmedCarrierCode),
                suggestion = CarrierDetector.suggestedCarrier(waybill.trackingNumber),
                select = { input = input.select(it) }
            )
            if (preview.isNotEmpty()) SmallText("已识别 ${preview.size} 条，可逐项预览")
            else if (input.text.isNotBlank() && waybill == null) SmallText("请输入完整快递单号或取件短信")
            if (preview.isEmpty()) {
                HyperPill(if (expanded) "收起更多信息" else "更多信息（可选）") { expanded = !expanded }
                if (expanded) {
                    EditField("备注", title, 80) { title = it }
                    EditField("取件码", code, 36, code.isNotBlank() && pickupCode == null) { code = it }
                    EditField("驿站名称", station, 60) { station = it }
                    EditField("货架或格口", shelf, 18) { shelf = it }
                }
            }
        }
    }, confirmButton = {
        TextButton(enabled = valid, onClick = {
            if (preview.isNotEmpty()) {
                onPreview(preview)
            } else {
                onSave((waybill ?: CaptureFields()).copy(
                    title = title.trim().ifBlank { null }, pickupCode = pickupCode,
                    pickupStation = station.trim().ifBlank { null }, pickupShelf = shelf.trim().ifBlank { null },
                    status = if (pickupCode != null) LogisticsStatus.ARRIVED_STATION else LogisticsStatus.UNKNOWN
                ))
            }
        }) { Text("添加") }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable
internal fun CarrierPicker(
    confirmed: Carrier?, suggestion: Carrier?, select: (Carrier?) -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (confirmed == null && suggestion != null) {
            HyperPill("可能是${suggestion.label} · 点此确认") { select(suggestion) }
        }
        Box {
            val label = when {
                confirmed == null -> "选择承运商"
                else -> "${confirmed.label} · 切换"
            }
            HyperPill(label) { menu = true }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text("未确认") }, onClick = { select(null); menu = false })
                Carrier.entries.forEach { item ->
                    DropdownMenuItem(text = { Text(item.label) }, onClick = { select(item); menu = false })
                }
            }
        }
    }
}

@Composable
internal fun EditField(label: String, value: String, limit: Int, error: Boolean = false, change: (String) -> Unit) {
    OutlinedTextField(value, { change(it.take(limit)) }, label = { Text(label) }, singleLine = true,
        isError = error, modifier = Modifier.fillMaxWidth())
}
