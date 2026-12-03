package com.expressradar.hyper.ui

import android.content.ActivityNotFoundException
import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.expressradar.hyper.MainActivity
import com.expressradar.hyper.RadarContainer
import com.expressradar.hyper.capture.*
import com.expressradar.hyper.data.local.*
import com.expressradar.hyper.data.repository.Observation
import com.expressradar.hyper.data.repository.enableDemo
import com.expressradar.hyper.ui.hyper.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID

private data class ImportDraft(val source: SourceType, val entries: List<CaptureFields>)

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

@Composable
fun ExpressScreen(
    radar: RadarContainer, sharedText: String?, consumeShare: () -> Unit,
    parcelTarget: String?, consumeTarget: () -> Unit, resumeCount: Int
) {
    val context = LocalContext.current
    val loadedParcels by radar.repository.parcels.collectAsStateWithLifecycle<List<ParcelWithNodes>?>(null)
    val parcels = remember(loadedParcels) { pickupParcels(loadedParcels.orEmpty()) }
    val prefs by radar.prefs.flow.collectAsStateWithLifecycle(UserPreferences())
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableStateOf(Tab.PICKUPS) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var manual by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<ImportDraft?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var deletion by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingId by remember { mutableStateOf<String?>(null) }
    val message: (String) -> Unit = { scope.launch { snackbar.showSnackbar(it) } }
    val (pageLayer, dockBackdrop) = rememberDockBackdrop()
    val windowInfo = LocalWindowInfo.current
    val focused = windowInfo.isWindowFocused
    val autoClipboard = prefs.enabled(CaptureSwitch.CLIPBOARD_AUTO)
    val homeVisible = tab == Tab.PICKUPS && !manual && draft == null && deletion == null &&
        sharedText == null && selectedId == null && parcelTarget == null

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
        ClipboardText.Unsupported -> { message("剪贴板首项为链接、操作或其他非文本内容，请复制取件码或短信文字"); null }
        ClipboardText.Unavailable -> { message("系统未允许读取剪贴板"); null }
    }

    LaunchedEffect(sharedText) {
        if (sharedText != null) {
            selectedId = null
            manual = false
            deletion = null
            draft = ImportDraft(SourceType.SHARE, SmsPickupParser.parseUserImport(sharedText, radar.prefs.current().customRules))
            tab = Tab.PICKUPS
            consumeShare()
        }
    }
    LaunchedEffect(parcelTarget, loadedParcels, selectedId, deletingId) {
        if (parcelTarget != null) {
            manual = false
            draft = null
            deletion = null
        }
        if (parcelTarget == MainActivity.HOME_TARGET) {
            tab = Tab.PICKUPS
            selectedId = null
            consumeTarget()
            return@LaunchedEffect
        }
        if (loadedParcels == null) return@LaunchedEffect
        val current = parcels
        if (parcelTarget != null) {
            tab = Tab.PICKUPS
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
    BackHandler(tab != Tab.PICKUPS || selectedId != null) {
        if (selectedId != null) selectedId = null else tab = Tab.PICKUPS
    }

    fun save(fields: List<CaptureFields>, source: SourceType) {
        scope.launch {
            radar.prepareDatabase()
            val now = System.currentTimeMillis()
            val key = UUID.randomUUID().toString()
            val observations = fields.filter { it.pickupCode != null }.map {
                Observation(source, "$key:${it.fingerprint()}", it, now)
            }
            val outcome = radar.repository.captureOutcome(observations)
            val changes = listOfNotNull(
                outcome.insertedParcels.takeIf { it > 0 }?.let { "已新增 $it 条" },
                outcome.updatedParcels.takeIf { it > 0 }?.let { "已补全 $it 条" },
                "该包裹已存在".takeIf { outcome.existingParcels > 0 }
            )
            if (changes.isNotEmpty()) message(changes.joinToString(" · "))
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
                Tab.PICKUPS -> HomeScreen(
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
                    onDetails = { selectedId = it },
                    onPickup = onPickup,
                    onDelete = { deletion = it }
                )
                Tab.CAPTURE -> CaptureSettingsScreen(
                    radar, prefs, resumeCount, parcels.any { it.parcel.isDemo }, message,
                    enableDemo = { scope.launch { radar.repository.enableDemo() } },
                    clearDemo = { scope.launch { radar.repository.clearDemo() } }
                )
            }
        }
        FloatingDock(tab, { tab = it; selectedId = null },
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(horizontal = 25.dp, vertical = 10.dp),
            backdrop = dockBackdrop)
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 80.dp))
    }

    val selected = parcels.firstOrNull { it.parcel.parcelId == selectedId }?.parcel
    if (selected != null && deletion == null && deletingId != selected.parcelId) {
        PickupDetailDialog(
            selected, sameWaitingCode(parcels, selected), prefs.phoneLastFour, message,
            pickup = { onPickup(selected) }, delete = { deletion = selected.parcelId }, dismiss = { selectedId = null }
        )
    }

    if (manual) ManualParcelDialog(
        onDismiss = { manual = false }, onPaste = ::pasteText, customRules = prefs.customRules,
        onSave = {
            manual = false
            save(listOf(it), SourceType.MANUAL)
        },
        onPreview = {
            manual = false
            draft = ImportDraft(SourceType.MANUAL, it)
        }
    )
    draft?.let { input ->
        ImportPreview(input.entries, onDismiss = { draft = null }, onManual = {
            draft = null
            manual = true
        }, onSave = {
            draft = null
            save(it, input.source)
        })
    }
    deletion?.let { id ->
        AlertDialog(onDismissRequest = { deletion = null }, title = { Text("删除这件包裹？") },
            text = { Text("这条取件记录将从本机删除。") },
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
    entries: List<CaptureFields>, onDismiss: () -> Unit, onManual: () -> Unit,
    onSave: (List<CaptureFields>) -> Unit
) {
    val fields = remember(entries) { entries.filter { it.pickupCode != null } }
    val selected = remember(fields) { List(fields.size) { true }.toMutableStateList() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导入取件码") },
        text = {
            if (fields.isEmpty()) Text("未识别到取件码，可以手动录入。")
            else Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                fields.forEachIndexed { index, item ->
                    if (index > 0) GroupDivider()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (fields.size > 1) Checkbox(selected[index], { selected[index] = it },
                            modifier = Modifier.semantics { contentDescription = "选择取件码 ${item.pickupCode}" })
                        Column {
                            Text("取件码 ${item.pickupCode}")
                            item.pickupStation?.let { SmallText(it) }
                            item.pickupShelf?.let { SmallText("货架或格口 $it") }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = fields.isEmpty() || selected.any { it }, onClick = {
                if (fields.isEmpty()) onManual()
                else onSave(fields.filterIndexed { index, _ -> selected[index] })
            }) { Text(if (fields.isEmpty()) "手动录入" else "保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

internal fun launchIntent(context: Context, intent: Intent): Boolean = try {
    context.startActivity(intent)
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}
