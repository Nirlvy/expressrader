package com.expressradar.hyper

import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.expressradar.hyper.data.local.WebAccountPreferences
import com.expressradar.hyper.tracking.WebAccount
import com.expressradar.hyper.tracking.WebTrackingPageParser
import com.expressradar.hyper.ui.WebAccountPageStatus
import com.expressradar.hyper.ui.WebAccountVerification
import com.expressradar.hyper.ui.hasAccountAuthCookie
import com.expressradar.hyper.ui.trackingPageTextScript
import com.expressradar.hyper.ui.webAccountStatusScript
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class WebTrackingInstrumentedTest {
    private val number = "JT5291847362019"
    private val parcel = """
        物流轨迹
        极兔速递
        $number 复制
        在途中 2025年12月02日 17:40
        快件到达杭州市分拨中心
    """.trimIndent()

    @Test fun taobaoStatusScriptRequiresAccountSpecificContent() {
        val script = webAccountStatusScript(WebAccount.CAINIAO)
        val fixtures = listOf(
            "待收货\n我的订单" to "pending",
            "待收货\n暂无相关订单" to "signed-in-empty",
            "我的订单\n如何查看物流" to "pending",
            "查看物流\n{{order}}" to "pending",
            "待收货\n确认收货\n查看物流" to "signed-in",
            "待收货\n您还没有相关的订单" to "signed-in-empty",
            "立即登录\n您还没有相关的订单" to "signed-out",
            "待收货\n查看物流\n安全校验" to "challenge",
            "游客模式\n暂无相关订单" to "signed-out",
            "加载失败\n暂无相关订单" to "pending"
        )
        for ((text, expected) in fixtures) {
            assertEquals(expected, evaluate("<pre>$text</pre>", script))
        }
    }

    @Test fun identicalCookieOnlySavesWithCurrentAuthenticatedPageEvidence() = runBlocking {
        val accounts = mapOf(
            WebAccount.CAINIAO to ("cookie2=fixture; unb=001" to "暂无相关订单")
        )
        for ((account, data) in accounts) {
            val (strongCookie, emptyOrders) = data
            val script = webAccountStatusScript(account)
            val fixtures = listOf(
                "<pre>待收货\n$emptyOrders</pre>" to "signed-in-empty",
                "<nav>我的订单</nav><p>暂无订单</p>" to "signed-in-empty",
                "<h1>我的订单</h1><p>暂无订单</p>" to "pending",
                "<nav style='display:none'>我的订单</nav><p>暂无订单</p>" to "pending",
                "<pre>$emptyOrders</pre>" to "pending",
                "<pre>待收货\n$emptyOrders\n{{order}}\n请先登录</pre>" to "signed-out",
                "<pre>待收货\n$emptyOrders\n{{order}}\n安全验证</pre>" to "challenge",
                "<pre>待收货\n$emptyOrders\n{{order}}</pre>" to "pending",
                "<pre>待收货\n$emptyOrders</pre><input type=password>" to "signed-out",
                "<script>Object.defineProperty(navigator,'onLine',{value:false})</script><pre>待收货\n$emptyOrders</pre>" to "pending"
            )
            for ((html, expected) in fixtures) {
                val result = evaluate(html, script)
                assertEquals(html, expected, result)
                val status = requireNotNull(WebAccountPageStatus.fromJavascript(Json.encodeToString(result)))
                val verification = WebAccountVerification(WebAccountPreferences(false, false, 0))
                var saves = 0
                verification.check(1, status, hasAccountAuthCookie(account, strongCookie),
                    onSaved = { saves++; true }, onLoggedOut = { error("No saved account yet") })
                assertEquals(html, if (expected == "signed-in-empty") 1 else 0, saves)
            }
        }
    }

    @Test fun textScriptKeepsHeaderNavigationAndRejectsVisibleLoginAndChallenges() {
        val result = "<nav>登录/注册</nav><pre class='tracking-result'>$parcel</pre>"
        val text = requireNotNull(evaluate(result, trackingPageTextScript))
        assertEquals("杭州", WebTrackingPageParser.parse(text, number).single().city)
        assertFalse(text.contains("登录"))
        val other = requireNotNull(evaluate("$result<p>运单号：SF1490827361542</p>", trackingPageTextScript))
        assertTrue(WebTrackingPageParser.parse(other, number).isEmpty())
        assertEquals("", evaluate("<title>安全验证</title>$result", trackingPageTextScript))
        assertEquals("", evaluate("$result<div role='dialog'>请拖动下方滑块</div>", trackingPageTextScript))
        assertEquals("", evaluate("$result<div aria-modal='true'>请登录后查看</div>", trackingPageTextScript))
        assertEquals("", evaluate("$result<input placeholder='短信验证码'>", trackingPageTextScript))
        assertEquals("", evaluate("$result<form action='/login'><input type=tel></form>", trackingPageTextScript))
        assertEquals("", evaluate("$result<pre>" + "x".repeat(24_000) + "</pre>", trackingPageTextScript))
        val login = requireNotNull(evaluate("<pre>$parcel\n登录后可查看全部物流动态</pre>", trackingPageTextScript))
        assertTrue(WebTrackingPageParser.parse(login, number).isEmpty())
        val hidden = requireNotNull(evaluate("$result<input style='display:none' autocomplete=one-time-code>", trackingPageTextScript))
        assertEquals(1, WebTrackingPageParser.parse(hidden, number).size)
    }

    private fun evaluate(html: String, script: String): String? {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val complete = CountDownLatch(1)
        var value: String? = null
        lateinit var view: WebView
        instrumentation.runOnMainSync {
            view = WebView(instrumentation.targetContext).apply {
                settings.javaScriptEnabled = true
                settings.blockNetworkLoads = true
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        view.evaluateJavascript(script) {
                            value = it
                            complete.countDown()
                        }
                    }
                }
                loadDataWithBaseURL(null, "<meta charset=utf-8>$html", "text/html", "UTF-8", null)
            }
        }
        try {
            assertTrue("WebView script timed out", complete.await(15, TimeUnit.SECONDS))
            return value?.let { Json.decodeFromString<String?>(it) }
        } finally {
            instrumentation.runOnMainSync { view.destroy() }
        }
    }
}
