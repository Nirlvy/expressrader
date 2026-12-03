package com.expressradar.hyper.ui

import android.content.Context
import android.os.SystemClock
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.expressradar.hyper.capture.Carrier
import com.expressradar.hyper.capture.fingerprintOf
import com.expressradar.hyper.data.repository.ExpressRepository
import com.expressradar.hyper.notification.ParcelActions
import com.expressradar.hyper.tracking.TAOBAO_WAITING_ORDERS
import com.expressradar.hyper.tracking.WebTrackingPageParser
import com.expressradar.hyper.tracking.ParsedWebNode
import com.expressradar.hyper.ui.hyper.HyperPill
import com.expressradar.hyper.ui.hyper.SmallText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl

internal enum class WebTrackingSource(val label: String) {
    OFFICIAL("官网"), BAIDU("百度"), CAINIAO("淘宝／菜鸟");

    val isAccountSource: Boolean get() = this == CAINIAO

    fun url(carrier: Carrier?, number: String): String = when (this) {
        BAIDU -> "https://m.baidu.com/s".toHttpUrl().newBuilder()
            .addQueryParameter("word", listOfNotNull(carrier?.label, number).joinToString(" ")).build().toString()
        OFFICIAL -> requireNotNull(carrier).officialUrl
        CAINIAO -> TAOBAO_WAITING_ORDERS
    }

    fun disclosure() = when (this) {
        OFFICIAL -> "打开承运商官网后，可粘贴运单号查件。"
        BAIDU -> "将在百度网页内发送本单运单号查询物流。"
        CAINIAO -> "打开淘宝待收货订单，进入单票物流详情后可同步到这里。"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun InAppTrackingWebDialog(
    parcelId: String, number: String, carrier: Carrier?, repository: ExpressRepository,
    initialSource: WebTrackingSource? = null, dismiss: () -> Unit
) {
    val context = LocalContext.current
    var source by remember { mutableStateOf(initialSource) }
    var requested by remember { mutableStateOf<WebTrackingSource?>(null) }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(
        usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn
    )) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("内嵌查物流", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = dismiss) { Text("关闭") }
                }
                FlowRow(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (option in WebTrackingSource.entries) {
                        if (option == WebTrackingSource.OFFICIAL && carrier == null) continue
                        val label = if (option == WebTrackingSource.OFFICIAL) "${carrier?.label}官网" else option.label
                        HyperPill(label, selected = source == option || (source == null && requested == option)) {
                            if (source != option) requested = option
                        }
                    }
                }
                val current = source
                if (current == null) {
                    val first = requested ?: WebTrackingSource.BAIDU
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallText(first.disclosure())
                        HyperPill("查询 · ${first.label}", selected = true) {
                            if (first == WebTrackingSource.OFFICIAL) ParcelActions.copySensitive(context, "运单号", number)
                            source = first
                            requested = null
                        }
                    }
                } else {
                    key(current) { TrackingWebPage(current, parcelId, number, carrier, repository, visible = requested == null) }
                }
            }
        }
        val next = requested
        if (source != null && next != null && source != next) {
            AlertDialog(onDismissRequest = { requested = null }, title = { Text("切换到${next.label}") },
                text = { Text(next.disclosure()) },
                confirmButton = {
                    TextButton(onClick = {
                        if (next == WebTrackingSource.OFFICIAL) ParcelActions.copySensitive(context, "运单号", number)
                        source = next
                        requested = null
                    }) { Text("查询") }
                },
                dismissButton = { TextButton(onClick = { requested = null }) { Text("取消") } })
        }
    }
}

private const val NO_TRACKING = "未识别到本单物流，可完成网页查件后重试"
private const val POLL_INTERVAL_MS = 2000L
private const val POLL_TIMEOUT_MS = 30_000L

internal suspend fun pollTrackingPage(budgetMillis: Long, finished: () -> Boolean, sync: suspend () -> Unit) {
    withTimeoutOrNull(budgetMillis) {
        while (!finished()) {
            sync()
            if (!finished()) delay(POLL_INTERVAL_MS)
        }
    }
}

internal sealed interface TrackingCaptureResult {
    data class Stored(val count: Int) : TrackingCaptureResult
    data object NoTracking : TrackingCaptureResult
    data object ParcelUnavailable : TrackingCaptureResult
}

internal class TrackingPageCapture(
    private val number: String, private val source: WebTrackingSource, private val carrier: Carrier? = null
) {
    private val mutex = Mutex()
    private var lastUnrecognizedText: String? = null

    fun resultUrl(url: String?): String? = url?.takeIf { source != WebTrackingSource.OFFICIAL && trackingResultPage(source, it, carrier) }

    suspend fun capture(
        url: String?, automatic: Boolean, current: () -> Boolean, read: suspend () -> String,
        save: suspend (List<ParsedWebNode>) -> Int?
    ): TrackingCaptureResult? {
        if (resultUrl(url) == null || !current() || !mutex.tryLock()) return null
        try {
            val text = read()
            if (!current() || text.isBlank()) return TrackingCaptureResult.NoTracking
            val fingerprint = fingerprintOf(text)
            if (automatic && fingerprint == lastUnrecognizedText) return null
            val nodes = withContext(Dispatchers.Default) { WebTrackingPageParser.parse(text, number) }
            if (!current()) return null
            if (nodes.isEmpty()) {
                lastUnrecognizedText = fingerprint
                return TrackingCaptureResult.NoTracking
            }
            val count = save(nodes) ?: return TrackingCaptureResult.ParcelUnavailable
            return TrackingCaptureResult.Stored(count)
        } finally {
            mutex.unlock()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrackingWebPage(
    source: WebTrackingSource, parcelId: String, number: String, carrier: Carrier?,
    repository: ExpressRepository, visible: Boolean
) {
    val scope = rememberCoroutineScope()
    val page = remember { TrackingWebPageState() }
    val context = LocalContext.current
    val windowInfo = LocalWindowInfo.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val visibleNow by rememberUpdatedState(visible)
    val foreground = visible && windowInfo.isWindowFocused && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val navigation = page.navigation
    val capture = remember(navigation) { TrackingPageCapture(number, source, carrier) }
    val resultUrl = capture.resultUrl(page.readyUrl)

    suspend fun sync(automatic: Boolean) {
        val view = page.view ?: return
        val url = resultUrl ?: return
        fun current() = page.view === view && page.navigation == navigation && page.readyUrl == url &&
            view.url == url && visibleNow && windowInfo.isWindowFocused &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        if (!current() || page.syncing) return
        val job = currentCoroutineContext()[Job]
        page.syncJob = job
        page.syncing = true
        try {
            val result = capture.capture(url, automatic, ::current, read = {
                page.script.readTrackingText(view, url)
            }, save = { nodes ->
                repository.recordManualWebSync(parcelId, number, nodes, nodes.last().status, automatic = automatic) {
                    withContext(Dispatchers.Main.immediate) { current() }
                }
            })
            if (!current()) return
            when (result) {
                is TrackingCaptureResult.Stored -> {
                    page.autoFinished = true
                    if (result.count > 0) {
                        val label = if (automatic) "已自动捕获物流" else "同步完成"
                        page.message = "$label · 新增 ${result.count} 条"
                    } else page.message = "已是最新，无新增节点"
                }
                TrackingCaptureResult.ParcelUnavailable -> {
                    page.autoFinished = true
                    if (!automatic) page.message = "包裹或运单号已变更，请重新打开查询"
                }
                TrackingCaptureResult.NoTracking -> if (!automatic) { page.message = NO_TRACKING }
                null -> Unit
            }
        } finally {
            if (page.syncJob === job) {
                page.syncJob = null
                page.syncing = false
            }
        }
    }

    LaunchedEffect(foreground, resultUrl, navigation) {
        if (!foreground || resultUrl == null || page.autoFinished) return@LaunchedEffect
        val now = SystemClock.elapsedRealtime()
        if (page.autoDeadline == 0L) page.autoDeadline = now + POLL_TIMEOUT_MS
        pollTrackingPage(page.autoDeadline - now, finished = { page.autoFinished }) { sync(automatic = true) }
    }
    LaunchedEffect(foreground) {
        if (!foreground) page.syncJob?.cancel()
    }

    Column(Modifier.fillMaxSize()) {
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            HyperPill("返回", enabled = page.canGoBack && !page.rendererGone) { page.back() }
            HyperPill("刷新", enabled = page.view != null && !page.rendererGone) { page.reload() }
            HyperPill("打开官网") {
                val externalUrl = carrier?.officialUrl ?: source.url(carrier, number)
                if (carrier != null) ParcelActions.copySensitive(context, "运单号", number)
                if (!openUri(context, externalUrl.toUri())) page.message = "没有可打开官网的浏览器"
            }
            if (source != WebTrackingSource.OFFICIAL) {
                HyperPill("同步本页物流", selected = true, enabled = resultUrl != null && foreground && !page.syncing) {
                    scope.launch { sync(automatic = false) }
                }
            }
        }
        val feedback = page.message ?: when {
            source == WebTrackingSource.OFFICIAL -> null
            page.syncing -> "正在同步…"
            else -> "等待查询"
        }
        if (source == WebTrackingSource.OFFICIAL) {
            SmallText("本页供查件浏览，暂未开放自动同步", Modifier.padding(horizontal = 12.dp))
        }
        feedback?.let { SmallText(it, Modifier.padding(horizontal = 12.dp)) }
        if (!page.rendererGone) {
            AndroidView(
                modifier = Modifier.fillMaxWidth().weight(1f),
                factory = { context -> page.createView(context, source, carrier, source.url(carrier, number)) },
                onRelease = { view ->
                    page.view = null
                    page.syncJob?.cancel()
                    if (!page.rendererGone) view.stopLoading()
                    view.destroy()
                },
                update = {}
            )
        }
    }
}

private class TrackingWebPageState {
    val script = WebPageScript()
    var view: WebView? = null
    var navigation by mutableIntStateOf(0)
        private set
    var readyUrl by mutableStateOf<String?>(null)
        private set
    var rendererGone by mutableStateOf(false)
        private set
    var canGoBack by mutableStateOf(false)
        private set
    var syncing by mutableStateOf(false)
    var syncJob: Job? = null
    var message by mutableStateOf<String?>(null)
    var autoFinished = false
    var autoDeadline = 0L

    private fun changeDocument(url: String?, feedback: String?) {
        navigation++
        syncJob?.cancel()
        readyUrl = url
        canGoBack = view?.canGoBack() == true
        message = feedback
        autoFinished = false
        autoDeadline = 0L
    }

    fun back() {
        val web = view ?: return
        if (!web.canGoBack()) return
        changeDocument(null, null)
        web.goBack()
    }

    fun reload() {
        val web = view ?: return
        changeDocument(null, null)
        web.reload()
    }

    fun createView(context: Context, source: WebTrackingSource, carrier: Carrier?, initialUrl: String): WebView =
        WebView(context).also { web ->
            view = web
            configureParcelWebView(web, login = source.isAccountSource)
            web.webViewClient = object : ParcelWebViewClient(source, carrier, ::changeDocument) {
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    changeDocument(null, "网页已关闭，可重新打开或使用外部浏览器")
                    rendererGone = true
                    return true
                }
            }
            web.loadAllowedTrackingUrl(initialUrl, source, carrier)
        }
}
