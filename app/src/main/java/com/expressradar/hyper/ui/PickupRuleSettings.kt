package com.expressradar.hyper.ui

import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.expressradar.hyper.capture.*
import com.expressradar.hyper.notification.ParcelActions
import com.expressradar.hyper.ui.hyper.*
import kotlinx.coroutines.launch
import java.io.IOException

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PickupRuleSettings(
    rules: List<CustomPickupRule>,
    editRules: suspend ((List<CustomPickupRule>) -> List<CustomPickupRule>) -> Unit,
    message: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var editor by remember { mutableStateOf<CustomPickupRule?>(null) }
    var diagnosing by remember { mutableStateOf(false) }
    fun edit(change: (List<CustomPickupRule>) -> List<CustomPickupRule>) {
        scope.launch {
            try {
                editRules(change)
                editor = null
            } catch (_: IllegalArgumentException) {
                message("规则字段无效，或已达到 20 条／存储容量上限")
            } catch (_: IOException) {
                message("暂时无法保存取件规则")
            }
        }
    }
    HyperCard(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionTitle("自定义取件规则与测试")
        rules.forEach { rule ->
            GroupDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(rule.name, Modifier.weight(1f))
                HyperSwitch(rule.enabled, { value -> edit { items ->
                    items.map { if (it.id == rule.id) it.copy(enabled = value) else it }
                } }, modifier = Modifier.padding(start = 8.dp))
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HyperPill("编辑") { editor = rule }
                HyperPill("删除") { edit { items -> items.filterNot { it.id == rule.id } } }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HyperPill("新增规则", enabled = rules.size < CustomPickupRuleCodec.MAX_RULES) {
                editor = CustomPickupRule(name = "", keyword = "", codePrefix = "")
            }
            HyperPill("测试短信识别") { diagnosing = true }
        }
    }
    editor?.let { current ->
        RuleEditor(current, { editor = null }) { updated ->
            edit { items ->
                if (items.any { it.id == current.id }) items.map {
                    if (it.id == current.id) updated.copy(enabled = it.enabled) else it
                } else items + updated
            }
        }
    }
    if (diagnosing) PickupDiagnosticDialog(rules) { diagnosing = false }
}

@Composable
private fun RuleEditor(initial: CustomPickupRule, dismiss: () -> Unit, save: (CustomPickupRule) -> Unit) {
    var rule by remember(initial) { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = dismiss, title = { Text("取件规则") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallText("按字面文字匹配。码前文字须与码相邻，中间可有空格。")
            HyperPill("填入示例") {
                rule = rule.copy(name = "示例驿站", keyword = "示例驿站", codePrefix = "包裹凭证：",
                    codeSuffix = "领取", stationPrefix = "位置：", stationSuffix = "")
            }
            EditField("规则名称", rule.name, 32) { rule = rule.copy(name = it) }
            EditField("正文必含词", rule.keyword, 40) { rule = rule.copy(keyword = it) }
            EditField("码前文字", rule.codePrefix, 32) { rule = rule.copy(codePrefix = it) }
            EditField("码后文字（可选）", rule.codeSuffix, 20) { rule = rule.copy(codeSuffix = it) }
            EditField("站名前文字（可选）", rule.stationPrefix, 32) { rule = rule.copy(stationPrefix = it) }
            EditField("站名后文字（可选）", rule.stationSuffix, 20) { rule = rule.copy(stationSuffix = it) }
        }
    }, confirmButton = {
        TextButton(onClick = { save(rule) }, enabled = rule.valid()) { Text("保存") }
    }, dismissButton = { TextButton(dismiss) { Text("取消") } })
}

internal class PickupDiagnosticSession {
    var input by mutableStateOf("")
        private set
    var result by mutableStateOf<PickupDiagnosis?>(null)
        private set
    var reveal by mutableStateOf(false)
        private set

    fun edit(value: String) {
        input = value.take(SmsPickupParser.MAX_TEXT + 1)
        result = null
        reveal = false
    }

    fun test(rules: List<CustomPickupRule>) {
        result = SmsPickupParser.diagnose(input, rules)
        reveal = false
    }

    fun toggleReveal() { reveal = !reveal }
    fun clear() = edit("")

    fun clearOnStopOrScreenOff(context: Context, lifecycle: Lifecycle, onClear: () -> Unit): () -> Unit {
        fun discard() {
            clear()
            onClear()
        }
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) discard() }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) discard()
            }
        }
        lifecycle.addObserver(observer)
        ContextCompat.registerReceiver(context, receiver, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        return {
            clear()
            lifecycle.removeObserver(observer)
            context.unregisterReceiver(receiver)
        }
    }
}

@Composable
private fun PickupDiagnosticDialog(rules: List<CustomPickupRule>, dismiss: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val session = remember { PickupDiagnosticSession() }
    val latestDismiss by rememberUpdatedState(dismiss)
    fun close() {
        session.clear()
        latestDismiss()
    }
    fun locked() = ParcelActions.locked(context) || !context.getSystemService(PowerManager::class.java).isInteractive
    var pasteUnavailable by remember { mutableStateOf(false) }
    DisposableEffect(context, lifecycle, session) {
        val unbind = session.clearOnStopOrScreenOff(context, lifecycle) { latestDismiss() }
        if (locked()) close()
        onDispose { unbind() }
    }
    AlertDialog(onDismissRequest = ::close, title = { Text("测试短信识别") },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(session.input, { session.edit(it); pasteUnavailable = false },
                    label = { Text("短信正文") }, modifier = Modifier.fillMaxWidth(), maxLines = 5,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
                HyperPill("粘贴") {
                    if (locked()) close() else {
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        val value = try { clipboardText(clipboard.primaryClip) } catch (_: SecurityException) {
                            ClipboardText.Unavailable
                        }
                        pasteUnavailable = value !is ClipboardText.Ready
                        if (value is ClipboardText.Ready) session.edit(value.text)
                    }
                }
                if (pasteUnavailable) SmallText("剪贴板没有可读取的纯文本")
                session.result?.let { result ->
                    SmallText(result.reason ?: if (result.customRuleNames.isEmpty()) "命中内置规则"
                    else "命中自定义规则 · " + result.customRuleNames.joinToString("、"))
                    result.entries(session.reveal).forEach { entry ->
                        val details = listOfNotNull(entry.pickupCode?.let { "取件码 $it" },
                            entry.trackingNumber?.let { "运单号 $it" }, entry.station)
                        SmallText(details.joinToString(" · "))
                    }
                    if (result.reason == null) HyperPill(if (session.reveal) "遮盖敏感字段" else "临时显示明文") {
                        if (locked()) close() else session.toggleReveal()
                    }
                }
            }
        }, confirmButton = {
            TextButton(enabled = session.input.isNotBlank(), onClick = {
                if (locked()) close() else session.test(rules)
            }) { Text("识别") }
        }, dismissButton = { TextButton(onClick = ::close) { Text("关闭") } })
}
