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

private enum class ParcelFilter(val label: String) { PICKUP("待取件"), DONE("已取件"), ALL("全部") }

internal fun pickupParcels(parcels: List<ParcelWithNodes>): List<ParcelWithNodes> =
    parcels.filter { it.parcel.pickupCode != null }

internal fun sameWaitingCode(parcels: List<ParcelWithNodes>, parcel: ParcelEntity): Boolean =
    isParcelWaitingPickup(parcel) && parcels.count {
        isParcelWaitingPickup(it.parcel) && it.parcel.pickupCode == parcel.pickupCode && it.parcel.isDemo == parcel.isDemo
    } > 1

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    parcels: List<ParcelWithNodes>, refreshing: Boolean, onRefresh: () -> Unit,
    onAdd: () -> Unit, onPaste: () -> Unit,
    onDetails: (String) -> Unit, onPickup: (ParcelEntity) -> Unit, onDelete: (String) -> Unit
) {
    var filter by rememberSaveable { mutableStateOf(ParcelFilter.ALL) }
    val (waiting, done) = remember(parcels) {
        val (pending, collected) = pickupParcels(parcels).partition { isParcelWaitingPickup(it.parcel) }
        pending.sortedWith(waitingPickupOrder) to collected
    }
    val realWaitingCount = waiting.count { !it.parcel.isDemo }
    val shownWaiting = waiting.takeUnless { filter == ParcelFilter.DONE }.orEmpty()
    val shownDone = done.takeUnless { filter == ParcelFilter.PICKUP }.orEmpty()

    PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) {
        LazyColumn(contentPadding = PaddingValues(start = 19.dp, end = 19.dp, bottom = 112.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
            item {
                HyperTitle("取件")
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
            if (shownWaiting.isNotEmpty()) {
                item {
                    SectionTitle(if (realWaitingCount == 0) "演示待取件 · ${waiting.size}"
                        else "待取件 · $realWaitingCount")
                }
                items(shownWaiting, key = { it.parcel.parcelId }) { (p) ->
                    PickupCard(p, sameWaitingCode(waiting, p), { onDetails(p.parcelId) },
                        { onPickup(p) }, { onDelete(p.parcelId) })
                }
            }
            if (shownDone.isNotEmpty()) {
                item { SectionTitle("已取件") }
                items(shownDone, key = { it.parcel.parcelId }) { (p) ->
                    PickupCard(p, false, { onDetails(p.parcelId) }, { onPickup(p) }, { onDelete(p.parcelId) })
                }
            }
            if (shownWaiting.isEmpty() && shownDone.isEmpty()) item {
                HyperCard { SmallText(if (filter == ParcelFilter.ALL) "手动添加取件码，或粘贴、分享取件短信。" else "这个分类暂无取件记录。") }
            }
        }
    }
}

@Composable
internal fun PickupCodeText(code: String) {
    Text(code, fontSize = if (code.length > 16) 27.sp else 37.sp, lineHeight = 48.sp,
        color = hyper.orange, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
}

@Composable
private fun PickupCard(p: ParcelEntity, collision: Boolean, details: () -> Unit, pickup: () -> Unit, delete: () -> Unit) {
    val context = LocalContext.current
    val code = p.pickupCode ?: return
    HyperCard {
        p.title?.let { SmallText(it) }
        PickupCodeText(code)
        val pickupTime = p.pickupEvidenceAt.takeIf { it > 0 }?.let(::formatTime)
        val station = listOfNotNull(p.pickupStation, p.pickupShelf?.let { "货架 $it" })
            .joinToString(" · ").ifBlank { "驿站未记录" }
        SmallText(listOfNotNull(pickupTime, station).joinToString(" · "))
        if (collision) SmallText("存在相同取件码的多条记录，请核对驿站后核销", Modifier.padding(top = 4.dp))
        GroupDivider()
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            HyperPill("复制", selected = true) { ParcelActions.copySensitive(context, "取件码", code) }
            if (isParcelWaitingPickup(p)) HyperPill("已取", onClick = pickup)
            HyperPill("详情", onClick = details)
            HyperPill("删除", onClick = delete)
        }
    }
}

@Composable
internal fun ManualParcelDialog(
    onDismiss: () -> Unit, onPaste: () -> String?, onSave: (CaptureFields) -> Unit,
    onPreview: (List<CaptureFields>) -> Unit, customRules: List<CustomPickupRule>
) {
    var input by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var title by rememberSaveable { mutableStateOf("") }
    var station by rememberSaveable { mutableStateOf("") }
    var shelf by rememberSaveable { mutableStateOf("") }
    val code = remember(input) { SmsPickupParser.standalonePickupCode(input) }
    val preview = remember(input, code, customRules) {
        if (code == null) SmsPickupParser.parseUserImport(input, customRules) else emptyList()
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("手动添加取件码") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(input, { input = it.take(SmsPickupParser.MAX_TEXT + 1) },
                    label = { Text("取件码（或粘贴取件短信）") }, maxLines = 4, modifier = Modifier.weight(1f))
                HyperPill("粘贴") { onPaste()?.let { input = it } }
            }
            if (preview.isNotEmpty()) SmallText("已识别 ${preview.size} 条取件码")
            else if (input.isNotBlank() && code == null) SmallText("请输入有效取件码或粘贴取件短信。")
            if (preview.isEmpty()) {
                HyperPill(if (expanded) "收起更多信息" else "更多信息（可选）") { expanded = !expanded }
                if (expanded) {
                    EditField("驿站名称", station, 60) { station = it }
                    EditField("货架或格口", shelf, 18) { shelf = it }
                    EditField("备注", title, 80) { title = it }
                }
            }
        }
    }, confirmButton = {
        TextButton(enabled = code != null || preview.isNotEmpty(), onClick = {
            if (code != null) {
                onSave(CaptureFields(
                    title = title.trim().ifBlank { null }, pickupCode = code,
                    pickupStation = station.trim().ifBlank { null }, pickupShelf = shelf.trim().ifBlank { null },
                    status = LogisticsStatus.ARRIVED_STATION
                ))
            } else onPreview(preview)
        }) { Text(if (preview.isEmpty()) "保存" else "预览") }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable
internal fun EditField(label: String, value: String, limit: Int, error: Boolean = false, change: (String) -> Unit) {
    OutlinedTextField(value, { change(it.take(limit)) }, label = { Text(label) }, singleLine = true,
        isError = error, modifier = Modifier.fillMaxWidth())
}
