package com.expressradar.hyper.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.expressradar.hyper.capture.Carrier
import com.expressradar.hyper.tracking.CAINIAO_PARCELS
import com.expressradar.hyper.tracking.WebAccount
import com.expressradar.hyper.tracking.WebTrackingPageParser
import com.expressradar.hyper.tracking.mobileChromeUserAgent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URISyntaxException

private val baiduPages = setOf("m.baidu.com", "www.baidu.com", "wappass.baidu.com", "verify.baidu.com", "passport.baidu.com")
private val cainiaoLoginPages = setOf(
    "login.m.taobao.com", "login.taobao.com", "h5.m.taobao.com", "m.taobao.com", "www.taobao.com",
    "reg.taobao.com", "market.m.taobao.com", "passport.taobao.com", "havana.taobao.com", "sec.taobao.com",
    "baxia.taobao.com", "passport.alibaba.com", "auth.alipay.com", "auth.alipay.com.cn", "m.alipay.com",
    "account.alipay.com", "render.alipay.com", "main.m.taobao.com", "wuliu.taobao.com"
)
private val cainiaoParcelPath = URI(CAINIAO_PARCELS).path.removeSuffix("/")
private val cainiaoStatusPaths = setOf(cainiaoParcelPath, "$cainiaoParcelPath/")
private val taobaoLogisticsPaths = setOf(
    "/user/order_detail_new.htm", "/logistics/detail", "/logistics/detail.html", "/detail.html"
)
internal val WebAccount.source: WebTrackingSource get() = when (this) {
    WebAccount.CAINIAO -> WebTrackingSource.CAINIAO
}

private data class OfficialSite(
    val mainHosts: Set<String>,
    val resourceHosts: Set<String>,
    val resultPaths: Set<String>
)

private val officialSites = Carrier.entries.associateWith { officialSite(it) }

private fun officialSite(carrier: Carrier): OfficialSite = when (carrier) {
    Carrier.SF -> OfficialSite(
        setOf("www.sf-express.com", "sf-express.com"),
        setOf("www-static.sf-express.com", "cdn.sf-express.com", "ucmp.sf-express.com"),
        setOf("/chn/sc/waybill", "/chn/sc/waybill/list", "/mobile/cn/sc/dynamic_functions/waybill/search")
    )
    Carrier.JD -> OfficialSite(
        setOf("www.jdl.com", "m.jdl.com", "jdl.com"),
        setOf(
            "jfe.s3-cache-accelerate.cn-north-1.jdcloud-oss.com",
            "jdl-oss.s3-cache-accelerate.cn-north-1.jdcloud-oss.com",
            "jff.s3-cache-accelerate.cn-north-1.jdcloud-oss.com", "jcap.m.jd.com",
            "static.jdl.com", "cdn.jdl.com", "at.alicdn.com"
        ),
        setOf("/orderSearch", "/orderSearch/")
    )
    Carrier.ZTO -> OfficialSite(
        setOf("www.zto.com", "m.zto.com", "zto.com"),
        setOf("fscdn.zto.com", "hdgateway.zto.com", "mapi.zto.com", "cdn.dingxiang-inc.com"),
        setOf("/check", "/home/query")
    )
    Carrier.YTO -> OfficialSite(
        setOf("www.yto.net.cn", "m.yto.net.cn", "yto.net.cn"),
        setOf("ec-rs-cdn.yto56.com.cn", "static.yto.net.cn", "api.yto.net.cn"),
        setOf("/ytoExpress/waybill/search", "/ytoExpress/waybill/search/")
    )
    Carrier.YUNDA -> OfficialSite(
        setOf("www.yundaex.com", "m.yundaex.com", "web.yundaex.com", "yundaex.com"),
        setOf("wcdn.yundaex.com", "ydgw.yundasys.com"),
        setOf("/infoInquiry")
    )
    Carrier.JT -> OfficialSite(
        setOf("www.jtexpress.com.cn", "m.jtexpress.com.cn", "jtexpress.com.cn"),
        setOf("cms.jtexpress.com", "api.jtexpress.com.cn", "at.alicdn.com"),
        setOf("/track")
    )
    Carrier.EMS -> OfficialSite(
        setOf("www.ems.com.cn", "m.ems.com.cn", "ems.com.cn"),
        setOf("static.ems.com.cn", "api.ems.com.cn"),
        setOf("/queryLogistics")
    )
    Carrier.CAINIAO -> OfficialSite(
        setOf("express.cainiao.com"),
        setOf("g.alicdn.com", "cn.alicdn.com", "gw.alicdn.com", "img.alicdn.com"),
        setOf("/query-mail.html")
    )
    Carrier.STO -> OfficialSite(
        setOf("www.sto.cn", "m.sto.cn", "wap.sto.cn", "sto.cn"),
        setOf("imgcdn.sto.cn", "assets.sto.cn", "asgard-api.sto.cn", "site.sto.cn", "o.alicdn.com"),
        setOf("/Track/Index")
    )
}

private val sfWaybillDetail = Regex("/chn/sc/waybill/waybill-detail/[0-9]{1,32}")
private val captchaResourceDomains = setOf("geetest.com", "gtimg.com", "gtimg.cn", "captcha.qq.com")
private val captchaResourceHosts = setOf("turing.captcha.qcloud.com", "captcha.qcloud.com")


private fun webUri(url: String): URI? = try {
    URI(url)
} catch (_: URISyntaxException) {
    null
}

internal fun secureWebHost(url: String): String? = webUri(url)?.let { uri ->
    uri.host?.lowercase()?.takeIf {
        uri.scheme.equals("https", ignoreCase = true) && uri.rawUserInfo == null &&
            uri.rawAuthority.lowercase() in setOf(it, "$it:443")
    }
}

private fun String.inDomain(domain: String) = this == domain || endsWith(".$domain")

internal fun allowedTrackingNavigation(url: String, source: WebTrackingSource, carrier: Carrier? = null): Boolean {
    val host = secureWebHost(url) ?: return false
    return when (source) {
        WebTrackingSource.OFFICIAL -> officialSites[carrier]?.mainHosts?.contains(host) == true
        WebTrackingSource.BAIDU -> host in baiduPages
        WebTrackingSource.CAINIAO -> host == "page.cainiao.com" || host in cainiaoLoginPages
    }
}

internal fun allowedTrackingResource(url: String, source: WebTrackingSource, carrier: Carrier? = null): Boolean {
    val host = secureWebHost(url) ?: return false
    if (allowedTrackingNavigation(url, source, carrier)) return true
    return when (source) {
        WebTrackingSource.OFFICIAL -> officialSites[carrier]?.let { site ->
            host in site.resourceHosts || host in captchaResourceHosts || captchaResourceDomains.any(host::inDomain)
        } == true
        WebTrackingSource.BAIDU -> listOf("baidu.com", "bdstatic.com", "bdimg.com", "baidustatic.com", "bcebos.com",
            "baidubce.com").any(host::inDomain)
        WebTrackingSource.CAINIAO -> !host.inDomain("express.cainiao.com") && (host == "ynuf.aliapp.org" || listOf(
            "alicdn.com", "alipayobjects.com", "taobao.com", "tmall.com", "aliyun.com",
            "alibaba.com", "tbcdn.cn", "mmstat.com", "alipay.com", "taobaocdn.com", "cainiao.com"
        ).any(host::inDomain))
    }
}

internal fun isAllowedRequest(
    url: String, isForMainFrame: Boolean, source: WebTrackingSource, carrier: Carrier? = null
): Boolean =
    if (isForMainFrame) allowedTrackingNavigation(url, source, carrier) else allowedTrackingResource(url, source, carrier)

internal fun WebView.loadAllowedTrackingUrl(url: String, source: WebTrackingSource, carrier: Carrier? = null) {
    if (allowedTrackingNavigation(url, source, carrier)) loadUrl(url)
}

internal fun isWebAccountLoginPage(account: WebAccount, url: String): Boolean {
    val host = secureWebHost(url) ?: return false
    return when (account) {
        WebAccount.CAINIAO -> host in setOf("login.m.taobao.com", "login.taobao.com", "auth.alipay.com", "auth.alipay.com.cn")
    }
}

internal fun isWebAccountStatusPage(account: WebAccount, url: String): Boolean {
    val host = secureWebHost(url) ?: return false
    val uri = webUri(url) ?: return false
    if (!uri.rawFragment.isNullOrEmpty()) return false
    return when (account) {
        WebAccount.CAINIAO -> when (host) {
            "main.m.taobao.com" -> uri.rawPath == "/olist/index.html"
            "h5.m.taobao.com" -> uri.rawPath == "/awp/mtb/olist.htm"
            "page.cainiao.com" -> uri.rawPath in cainiaoStatusPaths
            else -> false
        }
    }
}

internal fun trackingResultPage(source: WebTrackingSource, url: String, carrier: Carrier? = null): Boolean {
    if (!allowedTrackingNavigation(url, source, carrier)) return false
    val uri = webUri(url) ?: return false
    if (!uri.rawFragment.isNullOrEmpty()) return false
    val path = uri.rawPath
    return when (source) {
        WebTrackingSource.OFFICIAL -> when (carrier) {
            Carrier.SF -> path in officialSites.getValue(carrier).resultPaths || sfWaybillDetail.matches(path)
            Carrier.STO -> path in officialSites.getValue(carrier).resultPaths &&
                uri.host.lowercase() in setOf("wap.sto.cn", "m.sto.cn")
            else -> officialSites[carrier]?.resultPaths?.contains(path) == true
        }
        WebTrackingSource.BAIDU -> uri.host.lowercase() in setOf("m.baidu.com", "www.baidu.com") && path == "/s"
        WebTrackingSource.CAINIAO -> when (uri.host.lowercase()) {
            "page.cainiao.com" -> path == "$cainiaoParcelPath/express-detail.html"
            "wuliu.taobao.com" -> path in taobaoLogisticsPaths
            else -> false
        }
    }
}

internal const val WEB_CHALLENGE_TEXT = """安全验证|安全校验|人机验证|访问验证|访问异常|访问受限|风险验证|风控验证|滑块验证|滑动.{0,12}验证|拖动.{0,12}滑块|(?:输入|填写|获取).{0,12}验证码|(?:^|\n)\s*验证码(?:[：:\s]|$)|输入.{0,24}手机(?:号|号码).{0,12}(?:验证|后四位|后4位)|请(?:先)?完成验证|captcha required|verify you are human"""
internal const val WEB_LOGIN_PROMPT = """登录\s*[／/]\s*注册|立即登录|马上登录|点击登录|去登录|请(?:先|重新)?登录|登录后.{0,12}(?:查看|享受|查询)|登录已过期|登录失效|登录状态失效|尚未登录|暂未登录|会话已过期|(?:^|\n)\s*(?:登录|登录淘宝|淘宝登录|登录账号|账号登录)\s*(?=\n|$)"""
internal const val WEB_IS_VISIBLE = """element => {
    if (!element.getClientRects().length || element.closest('[hidden], [aria-hidden="true"]')) return false;
    for (let parent = element; parent; parent = parent.parentElement) {
        const style = getComputedStyle(parent);
        if (style.visibility !== 'visible' || style.opacity === '0' || style.display === 'none') return false;
    }
    const rect = element.getBoundingClientRect();
    return rect.width > 0 && rect.height > 0;
}"""
internal const val WEB_HAS_LOGIN_FORM = """Array.from(document.querySelectorAll(
    'input[type=password], input[autocomplete=one-time-code], input[placeholder*="验证码"], input[aria-label*="验证码"], input[placeholder*="校验码"], input[name*=verifycode i], input[name*=captcha i], input[id*=captcha i], input[name*=smscode i], input[id*=smscode i], form[action*=login i] input:not([type=hidden])'
)).some($WEB_IS_VISIBLE)"""
internal val trackingPageTextScript = """
    (() => {
        if (document.readyState !== 'complete' || !navigator.onLine) return '';
        const challenge = /$WEB_CHALLENGE_TEXT/i;
        if (challenge.test(document.title || '') || $WEB_HAS_LOGIN_FORM) return '';
        const visible = $WEB_IS_VISIBLE;
        const dialogs = document.querySelectorAll(
            '[aria-modal=true], dialog[open], [role=dialog], [class*=captcha i], [id*=captcha i], iframe[src*=captcha i], iframe[src*=challenge i], iframe[src*=login i]'
        );
        if (Array.from(dialogs).some(el => visible(el) && (
            el.matches('[aria-modal=true], dialog[open], iframe') ||
            challenge.test(el.innerText || '') || /登录|验证码/.test(el.innerText || '') ||
            getComputedStyle(el).position === 'fixed'
        ))) return '';
        const body = document.body?.innerText || '';
        if (body.length > ${WebTrackingPageParser.MAX_PAGE_TEXT}) return '';
        const selectors =
            '[data-testid=tracking-result], [data-testid=waybill-detail], #trackingResult, #waybillDetail, ' +
            '#logisticsDetail, #logisticsResult, .tracking-result, .waybill-detail, .logistics-detail, .logistics-result, .express-detail';
        const timeline = /[0-9０-９]{1,2}[-/.月][0-9０-９]{1,2}日?\s+[0-9０-９]{1,2}[:：][0-9０-９]{2}/;
        const results = Array.from(document.querySelectorAll(selectors)).filter(el => {
            if (!visible(el)) return false;
            const text = el.innerText || '';
            return /运单|快递单|物流单|复制/.test(text) && timeline.test(text);
        });
        const outermost = results.filter(el => !results.some(other => other !== el && other.contains(el)));
        if (outermost.length > 1) return '';
        const result = outermost[0]?.innerText;
        if (!result || !body.includes(result)) return body;
        const outside = body.replace(result, '\n');
        if (challenge.test(outside) ||
            /(?:^|\n)\s*(?:请(?:先|重新)?登录|登录后.{0,12}(?:查看|查询))/.test(outside)) return '';
        // A result embedded in a list still needs the surrounding identity checks.
        if (/运单号|运单编号|物流单号|快递单号|(?:^|\n)\s*(?:单号|复制单号|复制|订单列表|包裹列表|物流列表)\s*(?:[：:]|\n|$)/.test(outside)) return body;
        return result;
    })()
""".trimIndent()

internal const val BLOCKED_MAIN_NAVIGATION = "已拦截非查单或外部跳转"

@SuppressLint("SetJavaScriptEnabled")
internal fun configureParcelWebView(web: WebView, login: Boolean) {
    web.settings.apply {
        userAgentString = mobileChromeUserAgent(userAgentString)
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = false
        allowContentAccess = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        javaScriptCanOpenWindowsAutomatically = false
        // Keep user-initiated target=_blank links inside the navigation policy.
        setSupportMultipleWindows(false)
    }
    CookieManager.getInstance().apply {
        setAcceptCookie(true)
        setAcceptThirdPartyCookies(web, login)
    }
    web.webChromeClient = object : WebChromeClient() {
        override fun onConsoleMessage(consoleMessage: ConsoleMessage?) = true
    }
}

internal open class ParcelWebViewClient(
    private val source: WebTrackingSource,
    private val carrier: Carrier? = null,
    private val onDocumentChanged: (String?, String?) -> Unit = { _, _ -> }
) : WebViewClient() {
    private var completedUrl: String? = null
    private var loadFailed = false

    private fun invalidate(message: String? = null) {
        completedUrl = null
        onDocumentChanged(null, message)
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val allowed = isAllowedRequest(request.url.toString(), request.isForMainFrame, source, carrier)
        if (request.isForMainFrame) {
            loadFailed = !allowed
            invalidate(if (allowed) null else BLOCKED_MAIN_NAVIGATION)
        }
        return !allowed
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
        if (!isAllowedRequest(request.url.toString(), request.isForMainFrame, source, carrier)) {
            WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        } else null

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        loadFailed = !allowedTrackingNavigation(url, source, carrier)
        invalidate(if (loadFailed) BLOCKED_MAIN_NAVIGATION else null)
        if (loadFailed) view.stopLoading()
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
        if (completedUrl != null && completedUrl != url) {
            if (!isReload && view.url == url && allowedTrackingNavigation(url, source, carrier)) {
                completedUrl = url
                onDocumentChanged(url, null)
            } else invalidate()
        }
    }

    override fun onPageFinished(view: WebView, url: String) {
        if (!loadFailed && completedUrl != url && view.url == url && allowedTrackingNavigation(url, source, carrier)) {
            completedUrl = url
            onDocumentChanged(url, null)
        }
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (request.isForMainFrame) failDocument()
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
        if (request.isForMainFrame) failDocument()
    }

    private fun failDocument() {
        loadFailed = true
        invalidate("网页加载失败，可重新加载或使用外部浏览器")
    }
}

internal class WebPageScript {
    private var pending: CompletableDeferred<String?>? = null

    suspend fun readTrackingText(view: WebView, url: String): String = try {
        read(view, url, trackingPageTextScript)?.let { Json.decodeFromString<String?>(it) }.orEmpty()
    } catch (_: SerializationException) {
        ""
    }

    suspend fun read(view: WebView, url: String, script: String): String? {
        // A queued WebView callback cannot be cancelled. Wait for it before starting another read.
        while (true) {
            val previous = pending ?: break
            previous.await()
        }
        if (view.url != url) return null
        val reply = CompletableDeferred<String?>()
        pending = reply
        val documentScript = "location.href === ${Json.encodeToString(url)} ? $script : null"
        try {
            view.evaluateJavascript(documentScript) { result ->
                pending = null
                reply.complete(result)
            }
        } catch (_: IllegalStateException) {
            pending = null
            return null
        }
        return reply.await()
    }
}
