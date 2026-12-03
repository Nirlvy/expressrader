package com.expressradar.hyper.ui

import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.expressradar.hyper.data.local.WebAccountPreferences
import com.expressradar.hyper.data.repository.ExpressRepository
import com.expressradar.hyper.data.repository.WebImportOutcome
import com.expressradar.hyper.tracking.WebAccount
import com.expressradar.hyper.tracking.ParsedWebParcel
import com.expressradar.hyper.tracking.WebTrackingPageParser
import com.expressradar.hyper.ui.hyper.HyperPill
import com.expressradar.hyper.ui.hyper.SmallText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

internal fun hasAccountAuthCookie(account: WebAccount, header: String?): Boolean {
    val keys = header.orEmpty().split(';').mapNotNull { cookie ->
        cookie.substringBefore('=').trim().takeIf {
            cookie.substringAfter('=', "").trim().removeSurrounding("\"").isNotBlank()
        }
    }.toSet()
    return when (account) {
        WebAccount.CAINIAO -> "cookie2" in keys && listOf("unb", "sgcookie", "munb").any(keys::contains)
    }
}

// Only a state flag crosses the WebView boundary.
internal fun webAccountStatusScript(account: WebAccount): String {
    val emptyOrders = when (account) {
        WebAccount.CAINIAO -> "您还没有相关的订单|还没有相关订单|暂无相关订单|没有找到相关订单|最近好像没有什么包裹|暂无订单"
    }
    return """
        (() => {
            if ($WEB_HAS_LOGIN_FORM) return 'signed-out';
            const title = document.title || '';
            const text = document.body?.innerText || '';
            if (/$WEB_CHALLENGE_TEXT/i.test(title) || /$WEB_CHALLENGE_TEXT/i.test(text)) return 'challenge';
            if (/$WEB_LOGIN_PROMPT|未登录|请先认证|游客(?:模式|访问|身份)|登录超时|access denied|login required|not logged in|(?:^|\n)\s*(?:手机号登录|短信登录|验证码登录|账号密码登录|手机验证码登录)\s*(?=\n|$)/i.test(title + '\n' + text)) return 'signed-out';
            if (document.readyState !== 'complete' || !navigator.onLine || text.length > 24000 || /\{\{/.test(text)) return 'pending';
            const navigation = performance.getEntriesByType('navigation')[0];
            if (navigation && location.protocol === 'https:' && (
                navigation.deliveryType === 'cache' || navigation.deliveryType === 'navigational-prefetch' ||
                navigation.type === 'back_forward' || navigation.workerStart > 0 ||
                (navigation.transferSize === 0 && navigation.encodedBodySize > 0)
            )) return 'pending';
            if (/网络(?:异常|错误|连接失败)|加载失败|页面(?:出错|无法访问)|系统繁忙|服务不可用|离线模式|failed to fetch|ERR_INTERNET_DISCONNECTED|offline/i.test(title + '\n' + text)) return 'pending';
            const orderTabs = /(?:^|\n)\s*(?:待收货|全部订单|待发货|待付款|待评价)\s*(?=\n|$)/;
            const orderNavigation = Array.from(document.querySelectorAll('nav, [role=navigation], [role=tablist]'))
                .some(nav => nav.getClientRects().length > 0 && getComputedStyle(nav).visibility !== 'hidden' &&
                    /我的订单|全部订单|待收货/.test(nav.innerText || ''));
            const hasOrderArea = orderTabs.test(text) || orderNavigation;
            if (/(?:^|\s)(?:确认收货|延长收货|申请售后|再次购买)(?=\s|$)/m.test(text) ||
                (hasOrderArea && /(?:^|\s)查看物流(?=\s|$)/m.test(text))) return 'signed-in';
            if (hasOrderArea && /$emptyOrders/.test(text)) return 'signed-in-empty';
            return 'pending';
        })()
    """.trimIndent()
}

internal enum class WebAccountPageStatus(val javascriptResult: String) {
    SIGNED_IN("\"signed-in\""),
    SIGNED_IN_EMPTY("\"signed-in-empty\""),
    SIGNED_OUT("\"signed-out\""),
    CHALLENGE("\"challenge\""),
    PENDING("\"pending\"");

    companion object {
        fun fromJavascript(value: String?) = entries.firstOrNull { it.javascriptResult == value }
    }
}

internal class WebAccountVerification(openedAccount: WebAccountPreferences) {
    private data class Observation(val navigation: Int, val dom: WebAccountPageStatus, val hasCookie: Boolean)

    private var observed: Observation? = null
    private var generation = openedAccount.generation
    private var verified = openedAccount.isVerified
    private var saved = openedAccount.saved

    suspend fun check(
        navigation: Int, dom: WebAccountPageStatus, hasCookie: Boolean,
        onSaved: suspend (Long) -> Boolean, onLoggedOut: suspend (Long) -> Long?
    ): String? {
        val evidence = Observation(navigation, dom, hasCookie)
        if (observed == evidence) return null

        if (verified && (!hasCookie || dom == WebAccountPageStatus.SIGNED_OUT || dom == WebAccountPageStatus.CHALLENGE)) {
            onLoggedOut(generation)?.let { generation = it }
            verified = false
        }
        val feedback = when (dom) {
            WebAccountPageStatus.SIGNED_IN, WebAccountPageStatus.SIGNED_IN_EMPTY -> when {
                !hasCookie -> if (saved) "待验证 · 登录 Cookie 缺失，请重新登录" else "等待登录会话同步"
                !onSaved(generation) -> "待验证 · 请重新打开账号页面"
                else -> {
                    verified = true
                    saved = true
                    if (dom == WebAccountPageStatus.SIGNED_IN_EMPTY) "已自动保存登录 Cookie（当前暂无待收包裹）"
                    else "账号已登录 · 已保存 Cookie"
                }
            }
            WebAccountPageStatus.SIGNED_OUT -> if (saved) "待验证 · 请在网页内重新登录" else "请在网页内登录"
            WebAccountPageStatus.CHALLENGE, WebAccountPageStatus.PENDING -> "待验证 · 请按网页提示操作"
        }
        observed = evidence
        return feedback
    }
}

internal data class WebImportSession(val version: Long, val accountGeneration: Long)

internal data class WebImportPreview(
    val url: String, val navigation: Int, val session: WebImportSession, val parcel: ParsedWebParcel
) {
    fun matches(url: String?, navigation: Int, session: WebImportSession?, number: String?): Boolean =
        url == this.url && trackingResultPage(WebTrackingSource.CAINIAO, this.url) &&
            navigation == this.navigation && session == this.session && number == parcel.number
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WebAccountDialog(
    account: WebAccount, openedAccount: WebAccountPreferences,
    repository: ExpressRepository, readSession: suspend () -> WebImportSession?,
    onImported: (WebImportOutcome) -> Unit,
    onSaved: suspend (Long) -> Boolean, onLoggedOut: suspend (Long) -> Long?, onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val source = account.source
    val script = remember(account) { webAccountStatusScript(account) }
    val reader = remember { WebPageScript() }
    val verification = remember(account, openedAccount) { WebAccountVerification(openedAccount) }
    var web by remember { mutableStateOf<WebView?>(null) }
    var readyUrl by remember { mutableStateOf<String?>(null) }
    var gone by remember { mutableStateOf(false) }
    var canGoBack by remember { mutableStateOf(false) }
    var navigation by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<WebImportPreview?>(null) }
    var importing by remember { mutableStateOf(false) }
    val sessionNow by rememberUpdatedState(readSession)
    val importedNow by rememberUpdatedState(onImported)
    val savedNow by rememberUpdatedState(onSaved)
    val loggedOutNow by rememberUpdatedState(onLoggedOut)

    fun navigate(action: (WebView) -> Unit) {
        val view = web ?: return
        navigation++
        readyUrl = null
        status = "正在加载网页…"
        action(view)
    }

    suspend fun readParcel(view: WebView, url: String): ParsedWebParcel? = withTimeoutOrNull(5_000) {
        val text = reader.readTrackingText(view, url)
        withContext(Dispatchers.Default) { WebTrackingPageParser.extractParcelForImport(text) }
    }

    fun previewImport() {
        val view = web ?: return
        val url = readyUrl?.takeIf { trackingResultPage(source, it) } ?: return
        val version = navigation
        importing = true
        scope.launch {
            try {
                val session = sessionNow()
                val parcel = readParcel(view, url)
                if (web !== view || gone || navigation != version || readyUrl != url || view.url != url) return@launch
                if (session == null || session != sessionNow()) status = "账号会话已变更，请重新打开账号页面"
                else if (parcel == null) status = "未识别到完整单票物流，请打开单票详情后重试"
                else preview = WebImportPreview(url, version, session, parcel)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "暂时无法读取本单物流，请重试"
            } finally {
                importing = false
            }
        }
    }

    fun confirmImport(approved: WebImportPreview) {
        val view = web ?: return
        importing = true
        scope.launch {
            try {
                fun current() = web === view && !gone && preview === approved &&
                    navigation == approved.navigation && readyUrl == approved.url && view.url == approved.url
                val result = repository.importWebParcel(approved.parcel) {
                    withContext(Dispatchers.Main.immediate) {
                        if (!current() || sessionNow() != approved.session) return@withContext false
                        val checked = readParcel(view, approved.url)
                        val session = sessionNow()
                        current() && approved.matches(readyUrl, navigation, session, checked?.number)
                    }
                }
                if (result != null) importedNow(result)
                else status = "页面、账号或本地同号记录已变化，请重新预览本单物流"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = "暂时无法导入本单物流，请重试"
            } finally {
                preview = null
                importing = false
            }
        }
    }

    suspend fun check(view: WebView) {
        val url = readyUrl ?: return
        val version = navigation
        fun current() = web === view && !gone && navigation == version && readyUrl == url && view.url == url
        if (!current()) return

        val cookieManager = CookieManager.getInstance()
        val (dom, hasCookie) = when {
            isWebAccountLoginPage(account, url) -> WebAccountPageStatus.SIGNED_OUT to false
            isWebAccountStatusPage(account, url) -> {
                val value = WebAccountPageStatus.fromJavascript(reader.read(view, url, script)) ?: return
                if (!current()) return
                value to hasAccountAuthCookie(account, cookieManager.getCookie(url))
            }
            else -> return
        }
        val feedback = try {
            verification.check(version, dom, hasCookie, onSaved = { generation ->
                cookieManager.flush()
                savedNow(generation)
            }, onLoggedOut = loggedOutNow)
        } catch (_: IOException) {
            "待验证 · 暂时无法更新登录状态"
        }
        if (current() && feedback != null) status = feedback
    }

    // A single loop keeps generation changes ordered even when a repository write spans navigation.
    LaunchedEffect(web, gone) {
        val view = web ?: return@LaunchedEffect
        if (gone) return@LaunchedEffect
        while (true) {
            check(view)
            delay(1500)
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(
        usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn
    )) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(account.label, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
                FlowRow(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HyperPill("返回", enabled = canGoBack && !gone) { navigate { it.goBack() } }
                    HyperPill("登录页", enabled = !gone) { navigate { it.loadAllowedTrackingUrl(account.loginUrl, source) } }
                    HyperPill("待收货", enabled = !gone) { navigate { it.loadAllowedTrackingUrl(account.url, source) } }
                    val canImport = readyUrl?.let { trackingResultPage(source, it) } == true
                    HyperPill("导入本单物流", selected = canImport, enabled = canImport && !gone && !importing) {
                        previewImport()
                    }
                    HyperPill("重新检测 Cookie", enabled = !gone) {
                        navigate { it.loadAllowedTrackingUrl(account.url, source) }
                    }
                }
                if (status.isNotBlank()) SmallText(status, Modifier.padding(horizontal = 12.dp, vertical = 5.dp))
                if (!gone) AndroidView(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    factory = { context ->
                        WebView(context).also { view ->
                            web = view
                            configureParcelWebView(view, login = true)
                            view.settings.cacheMode = WebSettings.LOAD_NO_CACHE
                            view.webViewClient = object : ParcelWebViewClient(source, onDocumentChanged = { url, error ->
                                navigation++
                                readyUrl = url
                                canGoBack = view.canGoBack()
                                status = error ?: if (url == null) "正在加载网页…" else "待验证 · 请按网页提示操作"
                            }) {
                                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                                    navigation++
                                    readyUrl = null
                                    gone = true
                                    status = "网页已关闭，请重新打开"
                                    return true
                                }
                            }
                            view.loadAllowedTrackingUrl(if (openedAccount.isVerified) account.url else account.loginUrl, source)
                        }
                    },
                    onRelease = { view ->
                        web = null
                        if (!gone) view.stopLoading()
                        view.destroy()
                    },
                    update = {}
                )
            }
        }
    }
    preview?.let { approved ->
        val parcel = approved.parcel
        AlertDialog(
            onDismissRequest = { if (!importing) preview = null },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("导入本单物流") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("运单号 ${parcel.number}")
                    Text("承运商 ${parcel.carrier?.label ?: "未识别"}")
                    Text("最新状态 ${parcel.nodes.last().status.label}")
                    Text("物流节点 ${parcel.nodes.size} 条")
                }
            },
            confirmButton = {
                TextButton(enabled = !importing, onClick = { confirmImport(approved) }) {
                    Text(if (importing) "正在确认…" else "确认导入")
                }
            },
            dismissButton = { TextButton(enabled = !importing, onClick = { preview = null }) { Text("取消") } }
        )
    }
}
