package com.expressradar.hyper.ui

import android.Manifest
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.expressradar.hyper.RadarContainer
import com.expressradar.hyper.capture.*
import com.expressradar.hyper.data.local.CaptureSwitch
import com.expressradar.hyper.data.local.SMS_HISTORY_DAY_OPTIONS
import com.expressradar.hyper.data.local.UserPreferences
import com.expressradar.hyper.data.local.smsHistoryCutoff
import com.expressradar.hyper.notification.NoticeCapability
import com.expressradar.hyper.tracking.WebAccount
import com.expressradar.hyper.ui.hyper.*
import com.expressradar.hyper.widget.WidgetUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val captureTime = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CaptureSettingsScreen(
    radar: RadarContainer, prefs: UserPreferences, resumeCount: Int, demoPresent: Boolean,
    message: (String) -> Unit, openAccount: (WebAccount) -> Unit, clearingCookies: Boolean,
    clearWebAccounts: () -> Unit, enableDemo: () -> Unit, clearDemo: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
    var check by remember { mutableIntStateOf(0) }
    var capability by remember { mutableStateOf<NoticeCapability?>(null) }
    val lastCapture by ClosedAppAccessibilityService.lastCapture.collectAsState()
    var disclosure by remember { mutableStateOf(false) }
    var editPhone by remember { mutableStateOf(false) }
    var clearCookies by remember { mutableStateOf(false) }
    var pruneSmsDays by remember { mutableStateOf<Int?>(null) }
    val readSms = remember(resumeCount, check) { context.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED }
    val receiveSms = remember(resumeCount, check) { context.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED }
    val miuiSms = remember(resumeCount, check) { checkMiuiNotificationSmsState(context) }
    val listener = remember(resumeCount, check) {
        context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(
            ComponentName(context, ExpressNotificationListenerService::class.java)
        )
    }
    val accessibility = remember(resumeCount, check) {
        val service = ComponentName(context, ClosedAppAccessibilityService::class.java)
        context.getSystemService(AccessibilityManager::class.java)
            .getEnabledAccessibilityServiceList(-1).any { info ->
                val entry = info.resolveInfo.serviceInfo
                ComponentName(entry.packageName, entry.name) == service
            }
    }
    val canPin = remember(resumeCount) { WidgetUpdater.canPin(context) }
    val batteryExempt = remember(resumeCount) {
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        check++
        if (!granted) message("系统尚未授予权限")
        radar.refresh()
    }
    LaunchedEffect(resumeCount, check) {
        capability = withContext(Dispatchers.IO) { radar.notifications.capabilities() }
    }
    fun set(switch: CaptureSwitch, allowed: Boolean) = scope.launch {
        radar.prefs.set(switch, allowed)
        radar.refresh()
    }
    fun details(intent: Intent) { if (!launchIntent(context, intent)) launchIntent(context, appDetails) }
    fun sms(switch: CaptureSwitch, name: String, enabled: Boolean, granted: Boolean) {
        set(switch, enabled)
        if (enabled && !granted) permission.launch(name)
    }

    LazyColumn(contentPadding = PaddingValues(start = 19.dp, end = 19.dp, bottom = 112.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
        item { HyperTitle("采集") }
        item {
            HyperCard(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle("本地采集")
                GroupDivider()
                SettingToggle("实时取件短信", if (receiveSms) "系统已授权 · 提取运单、取件码和驿站" else "等待系统接收短信授权",
                    prefs.enabled(CaptureSwitch.REALTIME_SMS)) { sms(CaptureSwitch.REALTIME_SMS, Manifest.permission.RECEIVE_SMS, it, receiveSms) }
                if (prefs.enabled(CaptureSwitch.REALTIME_SMS) && !receiveSms) HyperPill("授权接收短信") { permission.launch(Manifest.permission.RECEIVE_SMS) }
                GroupDivider()
                SettingToggle("历史短信扫描",
                    if (readSms) "系统已授权 · 最近 ${prefs.smsHistoryDays} 天" else "等待系统读取短信授权",
                    prefs.enabled(CaptureSwitch.HISTORY_SMS)) { sms(CaptureSwitch.HISTORY_SMS, Manifest.permission.READ_SMS, it, readSms) }
                if (prefs.enabled(CaptureSwitch.HISTORY_SMS) && !readSms) {
                    HyperPill("授权读取短信") { permission.launch(Manifest.permission.READ_SMS) }
                }
                SmallText("筛选范围")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (days in SMS_HISTORY_DAY_OPTIONS) {
                        HyperPill("$days 天", selected = prefs.smsHistoryDays == days) {
                            scope.launch {
                                radar.prefs.setSmsHistoryDays(days)
                                if (radar.rescanSmsHistory() == ScanResult.Unavailable) message("暂时无法读取历史短信")
                            }
                        }
                    }
                }
                HyperPill("清理 ${prefs.smsHistoryDays} 天前旧短信码") { pruneSmsDays = prefs.smsHistoryDays }
                when (miuiSms) {
                    MiuiNotificationSmsState.DENIED -> {
                        SmallText("小米「通知类短信」未允许。请在权限设置中设为允许，再返回扫描。")
                        HyperPill("开启小米『通知类短信』权限", selected = true) {
                            if (!miuiSmsPermissionIntents(context.packageName).any { launchIntent(context, it) }) {
                                message("无法打开应用设置")
                            }
                        }
                    }
                    MiuiNotificationSmsState.UNKNOWN -> Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically
                    ) {
                        SmallText("通知类短信 · 状态未知")
                        HyperPill("设置") {
                            if (!miuiSmsPermissionIntents(context.packageName).any { launchIntent(context, it) }) {
                                message("无法打开应用设置")
                            }
                        }
                    }
                    MiuiNotificationSmsState.ALLOWED -> SmallText("小米「通知类短信」已允许")
                    MiuiNotificationSmsState.NOT_MIUI -> Unit
                }
                GroupDivider()
                SettingToggle("通知栏采集", if (listener) "系统已允许通知访问 · 仅处理白名单物流通知" else "等待系统通知访问授权",
                    prefs.enabled(CaptureSwitch.NOTIFICATIONS)) {
                    set(CaptureSwitch.NOTIFICATIONS, it)
                    if (it && !listener) details(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
                if (prefs.enabled(CaptureSwitch.NOTIFICATIONS) && !listener) HyperPill("设置通知访问") { details(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                GroupDivider()
                SettingToggle("封闭 App 物流页", if (accessibility) "系统已开启无障碍服务" else "等待系统无障碍授权",
                    prefs.enabled(CaptureSwitch.ACCESSIBILITY)) {
                    if (it) disclosure = true else set(CaptureSwitch.ACCESSIBILITY, false)
                }
                if (prefs.enabled(CaptureSwitch.ACCESSIBILITY) && !accessibility) HyperPill("设置无障碍") { disclosure = true }
                if (prefs.enabled(CaptureSwitch.ACCESSIBILITY)) lastCapture?.let {
                    val time = captureTime.format(Instant.ofEpochMilli(it.at))
                    SmallText("最近触发 $time · 读取 ${it.nodeCount} 节点 · 匹配 ${it.matchedCount} 件（新增 ${it.insertedCount} · 补全 ${it.updatedCount}）")
                }
                GroupDivider()
                SettingToggle("前台自动检测剪贴板", "首页解锁并获焦时可预览新复制的物流文本",
                    prefs.enabled(CaptureSwitch.CLIPBOARD_AUTO)) { set(CaptureSwitch.CLIPBOARD_AUTO, it) }
                SmallText("短信授权受安装来源和系统设置影响。文本解析在本机完成，仅保存识别字段。")
            }
        }
        item { PickupRuleSettings(prefs.customRules, radar.prefs::editCustomRules, message) }
        item {
            HyperCard(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle("包裹通知")
                GroupDivider()
                SettingToggle("标准进度通知", capability?.let {
                    if (!it.permission) "系统通知权限未开启" else if (!it.channelEnabled) "包裹动态频道已关闭" else "系统通知权限与频道已开启"
                } ?: "正在读取通知能力", prefs.enabled(CaptureSwitch.POST_NOTICES)) {
                    set(CaptureSwitch.POST_NOTICES, it)
                    if (it && capability?.permission != true && Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                HyperPill("系统通知设置") {
                    details(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                }
                GroupDivider()
                SettingToggle("小米焦点通知", "当前使用标准通知 · 超级岛需系统正式准入",
                    prefs.enabled(CaptureSwitch.FOCUS)) { set(CaptureSwitch.FOCUS, it) }
            }
        }
        item {
            HyperCard(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle("账号登录（本机 Cookie）")
                SmallText("可登录淘宝／菜鸟查看待收货订单并导入单票物流。")
                for (account in WebAccount.entries) {
                    GroupDivider()
                    val status = prefs.webAccount(account)
                    val state = when {
                        clearingCookies -> "正在清除"
                        status.needsVerification -> "待验证"
                        status.saved -> "已保存登录 Cookie"
                        else -> "未登录"
                    }
                    SmallText("${account.label} · $state")
                    val action = when {
                        status.needsVerification -> "重新登录${account.label}"
                        !status.saved -> "登录${account.label}"
                        else -> "查看淘宝待收货订单"
                    }
                    HyperPill(action, enabled = !clearingCookies) { openAccount(account) }
                }
                HyperPill("退出淘宝／菜鸟并清除内嵌网页数据", enabled = !clearingCookies) { clearCookies = true }
                GroupDivider()
                SmallText("手机号尾号 · " + if (prefs.phoneLastFour.length == 4) "已在本机保存" else "未保存")
                HyperPill("设置手机号尾号") { editPhone = true }
            }
        }
        item {
            HyperCard(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle("桌面和负一屏")
                SmallText("小米组件中心审核上架决定组件能否直接加入负一屏。桌面宿主的「安卓小部件」入口可查看聚合卡、取件条和精简卡。")
                if (canPin) {
                    Spacer(Modifier.height(5.dp))
                    SmallText("支持桌面一键固定。推荐添加到桌面最左屏，作为快递专屏。")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("桌面 4×4", "桌面 4×2", "桌面 2×2").forEachIndexed { index, label ->
                            HyperPill(label) { if (!WidgetUpdater.pin(context, index)) message("桌面未受理固定请求") }
                        }
                    }
                } else {
                    SmallText("可从桌面的「安卓小部件」入口添加，推荐放在桌面最左屏作为快递专屏。")
                }
                GroupDivider()
                SmallText("刷新在数据变更时触发。省电或强行停止可能推迟更新，重新打开速递雷达可恢复。")
                SmallText(if (batteryExempt) "已加入 Android 电池优化豁免"
                    else "未加入 Android 电池优化豁免（可能延迟后台刷新）")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HyperPill("Android 电池优化设置") { openBatteryOptimizationSettings(context, appDetails) }
                    HyperPill("小米自启动设置") {
                        details(Intent().setComponent(ComponentName("com.miui.securitycenter",
                            "com.miui.permcenter.autostart.AutoStartManagementActivity")))
                    }
                }
            }
        }
        item {
            HyperCard(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionTitle("演示数据")
                SmallText("演示包裹只在 App 内展示，便于体验取件和物流节点。")
                HyperPill(if (demoPresent) "清除演示包裹" else "开启演示") {
                    if (demoPresent) clearDemo() else enableDemo()
                }
            }
        }
    }

    if (disclosure) AlertDialog(onDismissRequest = { disclosure = false }, title = { Text("授权读取物流页？") },
        text = { Text("在你打开拼多多、抖音或淘宝的物流页面时，读取同一包裹卡内可见的承运商、运单号、商品名、取件码、驿站和物流状态，保存在本机。无需登录操作、模拟点击或截图。部分页面的字段可能被隐藏，可分享文本或手动录入。") },
        confirmButton = {
            TextButton(onClick = { disclosure = false; set(CaptureSwitch.ACCESSIBILITY, true); details(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
                Text("同意并前往设置")
            }
        }, dismissButton = { TextButton(onClick = { disclosure = false }) { Text("取消") } })
    pruneSmsDays?.let { days ->
        AlertDialog(
            onDismissRequest = { pruneSmsDays = null },
            title = { Text("清理 $days 天前旧短信码？") },
            text = { Text("清理超过 $days 天、仅来自短信且无运单号的待取件记录。") },
            confirmButton = {
                TextButton(onClick = {
                    pruneSmsDays = null
                    scope.launch {
                        radar.prepareDatabase()
                        val result = radar.repository.pruneExpiredSmsWaitingParcels(smsHistoryCutoff(days))
                        val skipped = if (result.skippedMultiCode > 0) " · 跳过同短信关联 ${result.skippedMultiCode} 条" else ""
                        message("已清理 ${result.deletedParcels} 条$skipped")
                    }
                }) { Text("清理") }
            },
            dismissButton = { TextButton(onClick = { pruneSmsDays = null }) { Text("取消") } }
        )
    }
    if (clearCookies) AlertDialog(
        onDismissRequest = { clearCookies = false },
        title = { Text("退出淘宝／菜鸟并清除内嵌网页数据？") },
        text = { Text("将退出淘宝／菜鸟、京东和拼多多，清除内嵌网页的 Cookie 和网页存储。") },
        confirmButton = {
            TextButton(enabled = !clearingCookies, onClick = {
                clearCookies = false
                clearWebAccounts()
            }) { Text("清除") }
        },
        dismissButton = { TextButton(onClick = { clearCookies = false }) { Text("取消") } }
    )
    if (editPhone) {
        var tail by remember { mutableStateOf(prefs.phoneLastFour) }
        AlertDialog(onDismissRequest = { editPhone = false }, title = { Text("手机号后四位") },
            text = {
                Column {
                    SmallText("仅保存在本机，用于驿站名称脱敏处理，避免显示你的手机号尾号")
                    EditField("后四位，留空清除", tail, 4) { value -> tail = value.filter { it in '0'..'9' } }
                }
            }, confirmButton = {
                TextButton(enabled = tail.isEmpty() || tail.length == 4, onClick = {
                    editPhone = false
                    scope.launch { radar.prefs.setPhone(tail) }
                }) { Text("保存") }
            }, dismissButton = { TextButton(onClick = { editPhone = false }) { Text("取消") } })
    }
}

internal enum class MiuiNotificationSmsState { NOT_MIUI, ALLOWED, DENIED, UNKNOWN }

internal fun checkMiuiNotificationSmsState(context: Context): MiuiNotificationSmsState =
    checkMiuiNotificationSmsState(Build.MANUFACTURER, Build.BRAND) {
        val appOps = context.getSystemService(AppOpsManager::class.java)
        AppOpsManager::class.java.getMethod(
            "checkOpNoThrow", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java
        ).invoke(appOps, 10018, Process.myUid(), context.packageName) as? Int
    }

internal fun checkMiuiNotificationSmsState(
    manufacturer: String, brand: String, checkOp: () -> Int?
): MiuiNotificationSmsState {
    if (listOf("xiaomi", "redmi", "poco").none {
            manufacturer.contains(it, ignoreCase = true) || brand.contains(it, ignoreCase = true)
        }) return MiuiNotificationSmsState.NOT_MIUI
    val mode = try {
        checkOp()
    } catch (_: Exception) {
        null
    } catch (_: LinkageError) {
        null
    }
    return when (mode) {
        AppOpsManager.MODE_ALLOWED -> MiuiNotificationSmsState.ALLOWED
        AppOpsManager.MODE_IGNORED, AppOpsManager.MODE_ERRORED -> MiuiNotificationSmsState.DENIED
        else -> MiuiNotificationSmsState.UNKNOWN
    }
}

internal fun miuiSmsPermissionIntents(packageName: String): List<Intent> = listOf(
    "com.miui.permcenter.permissions.PermissionsEditorActivity",
    "com.miui.permcenter.permissions.AppPermissionsEditorActivity"
).map { activity ->
    Intent("miui.intent.action.APP_PERM_EDITOR")
        .setClassName("com.miui.securitycenter", activity)
        .putExtra("extra_pkgname", packageName)
} + Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri())

internal fun openBatteryOptimizationSettings(context: Context, appDetails: Intent) {
    if (!launchIntent(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) {
        launchIntent(context, appDetails)
    }
}

@Composable
private fun SettingToggle(title: String, description: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, color = hyper.text, fontWeight = FontWeight.Medium)
            SmallText(description)
        }
        HyperSwitch(checked, change)
    }
}
