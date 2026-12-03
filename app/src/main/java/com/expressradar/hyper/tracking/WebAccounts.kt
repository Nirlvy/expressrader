package com.expressradar.hyper.tracking

internal const val TAOBAO_WAITING_ORDERS = "https://main.m.taobao.com/olist/index.html?tabCode=waitConfirm"
internal const val CAINIAO_PARCELS = "https://page.cainiao.com/guoguo/app-myexpress-taobao/"
internal const val CAINIAO_LOGIN_URL = "https://login.m.taobao.com/login.htm?redirectURL=https%3A%2F%2Fmain.m.taobao.com%2Folist%2Findex.html%3FtabCode%3DwaitConfirm"
internal enum class WebAccount(val label: String, val url: String, val loginUrl: String) {
    CAINIAO("淘宝／菜鸟", TAOBAO_WAITING_ORDERS, CAINIAO_LOGIN_URL)
}

internal fun mobileChromeUserAgent(webViewAgent: String): String =
    webViewAgent.replace("; wv)", ")").replace(Regex(" Version/[0-9.]+"), "")
