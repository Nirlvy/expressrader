package com.expressradar.hyper.ui

import android.content.ActivityNotFoundException
import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.expressradar.hyper.MainActivity
import com.expressradar.hyper.RadarContainer
import com.expressradar.hyper.capture.*
import com.expressradar.hyper.data.local.*
import com.expressradar.hyper.data.repository.Observation
import com.expressradar.hyper.data.repository.enableDemo
import com.expressradar.hyper.data.repository.uniqueActiveWaybill
import com.expressradar.hyper.tracking.WebAccount
import com.expressradar.hyper.ui.hyper.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

private data class ImportDraft(val source: SourceType, val entries: List<CaptureFields>)

internal data class ImportEntryState(val fields: CaptureFields) {
    fun selectCarrier(carrier: Carrier?) = ImportEntryState(fields.copy(confirmedCarrierCode = carrier?.name))
}

internal fun prepareImportEntries(entries: List<CaptureFields>): List<ImportEntryState> = entries.map { ImportEntryState(it.copy(confirmedCarrierCode = Carrier.fromCode(it.confirmedCarrierCode)?.name)) }

internal fun smsRefreshMessage(scan: ScanResult): String = when (scan) {
    ScanResult.Disabled -> "历史短信扫描已关闭"
    ScanResult.NoPermission -> "未授予读取短信权限"
    ScanResult.Unavailable -> "暂时无法读取历史短信"
    is ScanResult.Done -> {
        val changes = listOfNotNull(
            scan.insertedParcels.takeIf { it > 0 }?.let { "新增 $it 件" },
            scan.updatedParcels.takeIf { it > 0 }?.let { "补全 $it 件" }
        )
        val summary = if (changes.isEmpty()) "扫描 ${scan.searched} 条近期短信，暂无新包裹"
        else "扫描 ${scan.searched} 条短信 · ${changes.joinToString(" · ")}"
        if (scan.limited) "$summary · 已达单次扫描上限" else summary
    }
}

private data class OpenWebAccount(
    val account: WebAccount, val sessionVersion: Long, val preferences: WebAccountPreferences
)

@Composable
fun ExpressScreen(
    radar: RadarContainer, sharedText: String?, consumeShare: () -> Unit,
    parcelTarget: String?, consumeTarget: () -> Unit, resumeCount: Int
) {
    val context = LocalContext.current
    val loadedParcels by radar.repository.parcels.collectAsStateWithLifecycle<List<ParcelWithNodes>?>(null)
    val parcels = loadedParcels.orEmpty()
    val prefs by radar.prefs.flow.collectAsStateWithLifecycle(UserPreferences())
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableStateOf(Tab.PARCELS) }
    var pendingImportedId by remember { mutableStateOf<String?>(null) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var manual by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<ImportDraft?>(null) }
    var account by remember { mutableStateOf<OpenWebAccount?>(null) }
    var clearingCookies by radar.clearingWebCookies
    var refreshing by remember { mutableStateOf(false) }
    var deletion by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingId by remember { mutableStateOf<String?>(null) }
    val message: (String) -> Unit = { scope.launch { snackbar.showSnackbar(it) } }
    val (pageLayer, dockBackdrop) = rememberDockBackdrop()
    val windowInfo = LocalWindowInfo.current
    val focused = windowInfo.isWindowFocused
    val autoClipboard = prefs.enabled(CaptureSwitch.CLIPBOARD_AUTO)
    val homeVisible = tab == Tab.PARCELS && !manual && draft == null && deletion == null &&
        sharedText == null && account == null && parcelTarget == null

    LaunchedEffect(tab) { if (tab == Tab.PARCELS) selectedId = null }

    LaunchedEffect(autoClipboard, homeVisible, focused, resumeCount, prefs.customRules) {
        if (!autoClipboard || !homeVisible || !focused) return@LaunchedEffect
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val entries = radar.clipboardImports.detect(
            enabled = autoClipboard,
            homeUnlocked = homeVisible && keyguard?.isDeviceLocked == false,
            focused = windowInfo.isWindowFocused,
            customRules = prefs.customRules,
            description = { clipboard.primaryClipDescription },
            read = { clipboard.primaryClip }
        )
        if (entries.isNotEmpty()) draft = ImportDraft(SourceType.CLIPBOARD, entries)
    }

    fun pasteText(): String? = when (val result = radar.clipboardImports.readExplicit(
        context.getSystemService(ClipboardManager::class.java)
    )) {
        is ClipboardText.Ready -> result.text
        ClipboardText.Empty -> { message("剪贴板没有文本"); null }
        ClipboardText.Unsupported -> { message("剪贴板首项为链接、操作或其他非文本内容，请复制单号或短信文字"); null }
        ClipboardText.Unavailable -> { message("系统未允许读取剪贴板"); null }
    }

    LaunchedEffect(sharedText) {
        if (sharedText != null) {
            draft = ImportDraft(SourceType.SHARE, SmsPickupParser.parseUserImport(sharedText, radar.prefs.current().customRules))
            tab = Tab.PARCELS
            consumeShare()
        }
    }
    LaunchedEffect(parcelTarget, loadedParcels, selectedId, deletingId) {
        if (parcelTarget == MainActivity.HOME_TARGET) {
            tab = Tab.PARCELS
            selectedId = null
            consumeTarget()
            return@LaunchedEffect
        }
        val current = loadedParcels ?: return@LaunchedEffect
        if (parcelTarget != null) {
            tab = Tab.LOCATIONS
            selectedId = parcelTarget.takeIf { id -> current.any { it.parcel.parcelId == id } }
            if (selectedId == null) message("该包裹已不存在")
            consumeTarget()
        } else {
            val id = selectedId
            if (id != null && id != deletingId && current.none { it.parcel.parcelId == id }) {
                selectedId = null
                message("该包裹已不存在")
            }
        }
    }
    LaunchedEffect(pendingImportedId, loadedParcels) {
        val id = pendingImportedId ?: return@LaunchedEffect
        if (loadedParcels?.any { it.parcel.parcelId == id } == true) {
            selectedId = id
            tab = Tab.LOCATIONS
            pendingImportedId = null
        }
    }
    BackHandler(tab != Tab.PARCELS || selectedId != null) {
        if (selectedId != null) selectedId = null else tab = Tab.PARCELS
    }

    fun save(fields: List<CaptureFields>, source: SourceType) {
        scope.launch {
            radar.prepareDatabase()
            val now = System.currentTimeMillis()
            val key = UUID.randomUUID().toString()
            val outcome = radar.repository.captureOutcome(fields.map { Observation(source, key + ":" + it.fingerprint(), it, now) })
            val changes = listOfNotNull(
                outcome.insertedParcels.takeIf { it > 0 }?.let { "已新增 $it 条" },
                outcome.updatedParcels.takeIf { it > 0 }?.let { "已补全 $it 条" },
                "该包裹已存在".takeIf { outcome.existingParcels > 0 }
            )
            if (changes.isNotEmpty()) message(changes.joinToString(" · "))

        }
    }
    fun openWebAccount(platform: WebAccount) {
        if (clearingCookies || account != null) return
        scope.launch {
            try {
                val current = radar.prefs.current()
                if (!clearingCookies && account == null && tab == Tab.CAPTURE) {
                    account = OpenWebAccount(platform, current.cookieSessionVersion, current.webAccount(platform))
                }
            } catch (_: IOException) {
                message("暂时无法读取账号状态，请重试")
            }
        }
    }

    fun clearWebAccounts() {
        if (clearingCookies) return
        clearingCookies = true
        account = null
        radar.scope.launch(Dispatchers.Main.immediate) {
            try {
                radar.prefs.clearWebAccounts()
                val cookies = CookieManager.getInstance()
                suspendCoroutine<Unit> { done -> cookies.removeAllCookies { done.resume(Unit) } }
                cookies.flush()
                WebStorage.getInstance().deleteAllData()
                message("已退出淘宝／菜鸟并清除内嵌网页数据")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message("暂时无法清除内嵌网页数据，请重试")
            } finally {
                clearingCookies = false
            }
        }
    }
    val onPickup: (ParcelEntity) -> Unit = { parcel ->
        scope.launch {
            val id = parcel.parcelId
            radar.prepareDatabase()
            if (radar.repository.markPickedUp(id, parcel.userPickupState, parcel.pickupRevision)) {
                if (selectedId == id) selectedId = null
                val result = snackbar.showSnackbar("已标记为已取件", actionLabel = "撤销", duration = SnackbarDuration.Long)
                if (result == SnackbarResult.ActionPerformed &&
                    !radar.repository.undoMarkPickedUp(id, parcel.pickupRevision + 1)) {
                    message("包裹已更新，无法撤销")
                }
            } else message("取件码已更新或已处理，请点击查看详情")
        }
    }

    Box(Modifier.fillMaxSize().background(hyper.canvas)) {
        val bars = WindowInsets.safeDrawing
        Box(Modifier.fillMaxSize().then(pageLayer).background(hyper.canvas)
            .windowInsetsPadding(bars.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
            when (tab) {
                Tab.PARCELS -> HomeScreen(
                    parcels, refreshing = refreshing,
                    onRefresh = {
                        if (!refreshing) {
                            refreshing = true
                            scope.launch {
                                try {
                                    message(smsRefreshMessage(radar.refreshFromHome()))
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    message("暂时无法刷新，请重试")
                                } finally {
                                    refreshing = false
                                }
                            }
                        }
                    },
                    onAdd = { manual = true },
                    onPaste = {
                        pasteText()?.let { draft = ImportDraft(SourceType.CLIPBOARD, SmsPickupParser.parseUserImport(it, prefs.customRules)) }
                    },
                    onDetails = { selectedId = it; tab = Tab.LOCATIONS },
                    onPickup = onPickup,
                    onDelete = { deletion = it }
                )
                Tab.LOCATIONS -> TrackScreen(
                    parcels, selectedId, prefs, resumeCount, clearingCookies,
                    select = { selectedId = it }, pickUp = onPickup,
                    delete = { deletion = it }, message = message,
                    updateCarrier = { id, number, carrier ->
                        scope.launch {
                            radar.prepareDatabase()
                            val changed = radar.repository.updateCarrier(id, number, carrier)
                            message(when {
                                !changed -> "更新失败，包裹已变更或已有同承运商的同号包裹"
                                carrier == null -> "已清空承运商"
                                else -> "承运商已更新为${carrier.label}"
                            })
                        }
                    }
                )
                Tab.CAPTURE -> CaptureSettingsScreen(
                    radar, prefs, resumeCount, parcels.any { it.parcel.isDemo }, message, openAccount = ::openWebAccount,
                    clearingCookies = clearingCookies, clearWebAccounts = ::clearWebAccounts,
                    enableDemo = { scope.launch { radar.repository.enableDemo() } },
                    clearDemo = { scope.launch { radar.repository.clearDemo() } }
                )
            }
        }
        FloatingDock(tab, { tab = it; if (it != Tab.CAPTURE) selectedId = null },
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(horizontal = 25.dp, vertical = 10.dp),
            backdrop = dockBackdrop)
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 80.dp))
    }

    if (!clearingCookies) account?.let { snapshot ->
        WebAccountDialog(snapshot.account, snapshot.preferences, radar.repository, readSession = {
            val current = radar.prefs.current()
            if (clearingCookies || current.cookieSessionVersion != snapshot.sessionVersion) null
            else WebImportSession(current.cookieSessionVersion, current.webAccount(snapshot.account).generation)
        }, onImported = { imported ->
            account = null
            pendingImportedId = imported.parcelId
            message(if (imported.addedNodes == 0) "已是最新，无新增节点" else "已导入 · 新增 ${imported.addedNodes} 条物流节点")
        }, onSaved = { generation ->
            !clearingCookies && radar.prefs.setWebAccountSaved(snapshot.account, snapshot.sessionVersion, generation)
        }, onLoggedOut = { generation ->
            if (clearingCookies) null
            else radar.prefs.markWebAccountLoggedOut(snapshot.account, snapshot.sessionVersion, generation)
        }, onDismiss = { account = null })
    }

    if (manual) ManualParcelDialog(
        onDismiss = { manual = false }, onPaste = ::pasteText, customRules = prefs.customRules,
        onSave = {
            manual = false
            if (it.trackingNumber != null) draft = ImportDraft(SourceType.MANUAL, listOf(it))
            else save(listOf(it), SourceType.MANUAL)
        },
        onPreview = {
            manual = false
            draft = ImportDraft(SourceType.MANUAL, it)
        }
    )
    draft?.let { input ->
        ImportPreview(input.entries, parcels.map { it.parcel }, onDismiss = { draft = null }, onManual = {
            draft = null
            manual = true
        }, onSave = {
            draft = null
            save(it, input.source)
        })
    }
    deletion?.let { id ->
        AlertDialog(onDismissRequest = { deletion = null }, title = { Text("删除这件包裹？") },
            text = { Text("包裹和物流时间轴将从本机删除。") },
            confirmButton = {
                TextButton(enabled = deletingId == null, onClick = {
                    deletion = null
                    deletingId = id
                    scope.launch {
                        try {
                            if (radar.repository.delete(id)) {
                                if (selectedId == id) selectedId = null
                            } else message("该包裹已处理")
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            message("暂时无法删除，请重试")
                        } finally {
                            deletingId = null
                        }
                    }
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { deletion = null }) { Text("取消") } }
        )
    }
}

@Composable
internal fun ImportPreview(
    entries: List<CaptureFields>, parcels: List<ParcelEntity>, onDismiss: () -> Unit, onManual: () -> Unit,
    onSave: (List<CaptureFields>) -> Unit
) {
    val fields = remember(entries) { prepareImportEntries(entries).toMutableStateList() }
    val selected = remember(entries) { List(entries.size) { true }.toMutableStateList() }
    val singleUnconfirmed = fields.singleOrNull()?.fields?.let {
        it.pickupCode == null && Carrier.fromCode(it.confirmedCarrierCode) == null
    } == true
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导入包裹") },
        text = {
            if (fields.isEmpty()) Text("没有识别到取件码或物流信息，可手动录入。")
            else Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                fields.forEachIndexed { index, state ->
                    val item = state.fields
                    if (index > 0) GroupDivider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (fields.size > 1) Checkbox(selected[index], { selected[index] = it })
                        Column {
                            item.trackingNumber?.let { Text("运单号 ${it}") }
                            item.pickupCode?.let { Text("取件码 ${it}") }
                            item.pickupStation?.let { SmallText(it) }
                        }
                    }
                    val number = item.trackingNumber
                    if (number != null) {
                        if (uniqueActiveWaybill(parcels, number, item.confirmedCarrierCode) != null) {
                            SmallText("将合并到已有同号包裹")
                        }
                        val confirmed = Carrier.fromCode(item.confirmedCarrierCode)
                        if (confirmed == null) SmallText("未确认运单")
                        CarrierPicker(confirmed = confirmed, suggestion = CarrierDetector.suggestedCarrier(number)) {
                            fields[index] = state.selectCarrier(it)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = entries.isEmpty() || selected.any { it }, onClick = {
                if (fields.isEmpty()) onManual()
                else onSave(fields.filterIndexed { index, _ -> selected[index] }.map { it.fields })
            }) {
                Text(when {
                    fields.isEmpty() -> "手动录入"
                    singleUnconfirmed -> "以运单号添加"
                    fields.size == 1 -> "添加"
                    else -> "保存"
                })
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

internal fun openUri(context: Context, uri: Uri): Boolean = launchIntent(context, Intent(Intent.ACTION_VIEW, uri))

internal fun launchIntent(context: Context, intent: Intent): Boolean = try {
    context.startActivity(intent)
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}
