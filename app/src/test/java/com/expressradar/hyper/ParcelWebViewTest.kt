package com.expressradar.hyper

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import com.expressradar.hyper.capture.Carrier
import com.expressradar.hyper.tracking.WebAccount
import com.expressradar.hyper.ui.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.URI

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ParcelWebViewTest {
    private val official = WebTrackingSource.OFFICIAL
    private val baidu = WebTrackingSource.BAIDU
    private val cainiao = WebTrackingSource.CAINIAO
    private val resultUrls = mapOf(
        Carrier.SF to "https://www.sf-express.com/chn/sc/waybill/list",
        Carrier.JD to "https://m.jdl.com/orderSearch/",
        Carrier.ZTO to "https://www.zto.com/check",
        Carrier.YTO to "https://www.yto.net.cn/ytoExpress/waybill/search/",
        Carrier.YUNDA to "https://web.yundaex.com/infoInquiry?cid=0&nav_id=262",
        Carrier.JT to "https://www.jtexpress.com.cn/track",
        Carrier.EMS to "https://www.ems.com.cn/queryLogistics?current=0",
        Carrier.CAINIAO to "https://express.cainiao.com/query-mail.html",
        Carrier.STO to "https://wap.sto.cn/Track/Index"
    )

    @Test fun allOfficialEntriesAndResultPagesStayWithinTheSelectedCarrier() {
        for (carrier in Carrier.entries) {
            val entry = carrier.officialUrl
            val url = resultUrls.getValue(carrier)
            val host = URI(url).host
            assertEquals(entry, official.url(carrier, "SF1490827361542"))
            assertTrue(allowedTrackingNavigation(entry, official, carrier))
            assertTrue(trackingResultPage(official, url, carrier))
            assertTrue(allowedTrackingNavigation("https://$host:443/", official, carrier))
            assertTrue(allowedTrackingResource("https://turing.captcha.qcloud.com/TCaptcha.js", official, carrier))
            assertFalse(allowedTrackingNavigation("https://turing.captcha.qcloud.com/TCaptcha.js", official, carrier))
            assertFalse(trackingResultPage(official, "https://$host/?next=$url", carrier))
            assertFalse(trackingResultPage(official, "$url#login", carrier))
            assertFalse(trackingResultPage(official, url, null))
            for (other in Carrier.entries.filter { it != carrier }) {
                assertFalse(allowedTrackingNavigation(other.officialUrl, official, carrier))
                assertFalse(allowedTrackingResource(other.officialUrl, official, carrier))
                assertFalse(trackingResultPage(official, resultUrls.getValue(other), carrier))
            }
            for (blocked in listOf("http://$host/", "intent://$host/", "sto://$host/", "https://$host:444/",
                "https://$host:/", "https://user@$host/", "https://$host.evil.invalid/", "https://anything.$host/")) {
                assertFalse(blocked, allowedTrackingNavigation(blocked, official, carrier))
                assertFalse(blocked, allowedTrackingResource(blocked, official, carrier))
            }
        }
        for ((carrier, asset) in listOf(Carrier.STO to "imgcdn.sto.cn", Carrier.ZTO to "fscdn.zto.com",
            Carrier.YUNDA to "wcdn.yundaex.com", Carrier.CAINIAO to "cn.alicdn.com")) {
            val url = "https://$asset/widget.js"
            assertTrue(allowedTrackingResource(url, official, carrier))
            assertFalse(allowedTrackingNavigation(url, official, carrier))
            assertFalse(allowedTrackingResource(url, official, Carrier.JD))
        }
    }

    @Test fun baiduAndCainiaoRoutesCannotReadLoginPagesOrCrossIntoOfficialCourierSite() {
        assertTrue(trackingResultPage(baidu, "https://m.baidu.com/s?word=YT0000001234567"))
        assertTrue(allowedTrackingNavigation("https://wappass.baidu.com/passport/login", baidu))
        assertFalse(trackingResultPage(baidu, "https://wappass.baidu.com/s"))
        assertTrue(allowedTrackingResource("https://ss0.bdstatic.com/script.js", baidu))
        for (url in listOf("https://m.kuaidi100.com/result.jsp", "https://www.kuaidi100.com/", "http://sso.kuaidi100.com/pcweb/")) {
            assertFalse(allowedTrackingNavigation(url, baidu))
            assertFalse(allowedTrackingResource(url, baidu))
            assertFalse(trackingResultPage(baidu, url))
        }
        val account = WebAccount.CAINIAO
        for (url in listOf(account.url, "https://h5.m.taobao.com/awp/mtb/olist.htm?tabCode=waitConfirm",
            "https://page.cainiao.com/guoguo/app-myexpress-taobao", "https://page.cainiao.com/guoguo/app-myexpress-taobao/")) {
            assertTrue(isWebAccountStatusPage(account, url))
            assertFalse(trackingResultPage(cainiao, url))
            assertFalse(allowedTrackingNavigation(url, official, Carrier.CAINIAO))
            assertFalse(allowedTrackingResource(url, official, Carrier.CAINIAO))
        }
        val cainiaoResult = "https://page.cainiao.com/guoguo/app-myexpress-taobao/express-detail.html"
        assertTrue(trackingResultPage(cainiao, cainiaoResult))
        assertTrue(trackingResultPage(cainiao, "https://wuliu.taobao.com/user/order_detail_new.htm"))
        assertTrue(allowedTrackingResource("https://g.alicdn.com/script.js", cainiao))
        assertFalse(allowedTrackingNavigation(Carrier.CAINIAO.officialUrl, cainiao))
        assertFalse(allowedTrackingResource(Carrier.CAINIAO.officialUrl, cainiao))
        for (url in listOf(account.loginUrl, cainiaoResult, account.url.replace("/olist/", "/other/"),
            "https://h5.m.taobao.com/awp/mtb/olist.htm/extra", "https://main.m.taobao.com/olist/index.html#signin",
            "https://main.m.taobao.com/olist/%69ndex.html", "https://page.cainiao.com/guoguo/app-myexpress-taobao-extra")) {
            assertFalse(isWebAccountStatusPage(account, url))
        }
    }

    @Test fun mainDocumentHttpErrorAndBlockedNavigationInvalidateReadiness() {
        val view = WebView(RuntimeEnvironment.getApplication())
        val url = resultUrls.getValue(Carrier.ZTO)
        val events = mutableListOf<Pair<String?, String?>>()
        val client = ParcelWebViewClient(official, Carrier.ZTO) { page, error -> events.add(page to error) }
        view.loadAllowedTrackingUrl(url, official, Carrier.ZTO)
        assertEquals(url, shadowOf(view).lastLoadedUrl)
        client.onPageStarted(view, url, null)
        client.onPageFinished(view, url)
        assertEquals(url, events.last().first)
        val error = WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), null)
        client.onReceivedHttpError(view, request(url, main = false), error)
        assertEquals(url, events.last().first)
        client.onReceivedHttpError(view, request(url, main = true), error)
        client.onPageFinished(view, url)
        assertNull(events.last().first)
        assertNotNull(events.last().second)
        assertTrue(client.shouldOverrideUrlLoading(view, request(Carrier.STO.officialUrl, main = true)))
        assertEquals(BLOCKED_MAIN_NAVIGATION, events.last().second)
        assertNotNull(client.shouldInterceptRequest(view, request(Carrier.STO.officialUrl, main = true, verb = "POST")))
        assertNull(client.shouldInterceptRequest(view, request("https://fscdn.zto.com/a.js", main = false)))
        configureParcelWebView(view, login = false)
        assertFalse(CookieManager.getInstance().acceptThirdPartyCookies(view))
        view.destroy()
    }

    @Test fun retiredShoppingSitesCannotEnterCainiaoOrJdCourierWebViews() {
        val retired = listOf("https://plogin.m.jd.com/login/login", "https://wqs.jd.com/order/orderlist_merge.shtml",
            "https://mobile.yangkeduo.com/orders.html?type=3", "https://mobile.yangkeduo.com/login.html")
        for (url in retired) {
            assertFalse(allowedTrackingNavigation(url, cainiao))
            assertFalse(allowedTrackingResource(url, cainiao))
            assertFalse(allowedTrackingNavigation(url, official, Carrier.JD))
        }
        assertTrue(allowedTrackingNavigation(Carrier.JD.officialUrl, official, Carrier.JD))
    }

    @Test fun shoppingLoginAndStatusPathsAreDistinctAndRejectAmbiguousOrderPaths() {
        for (account in WebAccount.entries) {
            assertTrue(isWebAccountLoginPage(account, account.loginUrl))
            assertFalse(isWebAccountLoginPage(account, account.url))
            assertTrue(isWebAccountStatusPage(account, account.url))
            assertFalse(isWebAccountStatusPage(account, account.loginUrl))
            assertEquals(account.url, account.source.url(null, "unused"))
            assertTrue(allowedTrackingNavigation(account.url, account.source))
            assertTrue(allowedTrackingNavigation(account.loginUrl, account.source))
            for (other in WebAccount.entries.filter { it != account }) {
                assertFalse(isWebAccountStatusPage(account, other.url))
                assertFalse(isWebAccountLoginPage(account, other.loginUrl))
            }
        }
    }

    private fun request(url: String, main: Boolean, verb: String = "GET") = object : WebResourceRequest {
        override fun getUrl() = Uri.parse(url)
        override fun isForMainFrame() = main
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = verb
        override fun getRequestHeaders() = emptyMap<String, String>()
    }
}
