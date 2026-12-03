package com.expressradar.hyper.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.expressradar.hyper.capture.StationSanitizer
import com.expressradar.hyper.data.local.ParcelEntity
import com.expressradar.hyper.data.local.isParcelWaitingPickup
import com.expressradar.hyper.notification.ParcelActions
import com.expressradar.hyper.ui.hyper.HyperPill
import com.expressradar.hyper.ui.hyper.SmallText
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PickupDetailDialog(
    parcel: ParcelEntity, collision: Boolean, phoneLastFour: String, message: (String) -> Unit,
    pickup: () -> Unit, delete: () -> Unit, dismiss: () -> Unit
) {
    val code = parcel.pickupCode ?: return
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("取件详情") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PickupCodeText(code)
                SmallText(parcel.pickupStation ?: "驿站未记录")
                parcel.pickupShelf?.let { SmallText("货架或格口 $it") }
                parcel.pickupEvidenceAt.takeIf { it > 0 }?.let { SmallText("记录于 ${formatTime(it)}") }
                parcel.title?.let { SmallText(it) }
                if (collision) SmallText("存在相同取件码的多条记录，请核对驿站后核销")
                if (!isParcelWaitingPickup(parcel)) SmallText(parcel.userPickupState.label)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val pkg = parcel.sourceAppPackage
                    val label = sourceAppLabel(pkg)
                    if (pkg != null && label != null) {
                        HyperPill("打开$label") {
                            val intent = context.packageManager.getLaunchIntentForPackage(pkg)
                            if (intent == null || !launchIntent(context, intent)) message("未找到可打开的$label")
                        }
                    }
                    stationMapIntent(parcel, phoneLastFour)?.let { intent ->
                        HyperPill("地图搜索驿站") {
                            if (!launchIntent(context, intent)) message("未找到可打开地图的应用")
                        }
                    }
                    HyperPill("复制取件码", selected = true) { ParcelActions.copySensitive(context, "取件码", code) }
                    if (isParcelWaitingPickup(parcel)) HyperPill("已取", onClick = pickup)
                    HyperPill("删除", onClick = delete)
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("关闭") } }
    )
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


private val pickupTimeFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())

internal fun formatTime(time: Long): String = pickupTimeFormat.format(Instant.ofEpochMilli(time))
