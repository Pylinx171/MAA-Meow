package com.aliothmoon.maameow.presentation.view.home

import android.annotation.SuppressLint
import android.net.Uri
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.Keep
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.aliothmoon.maameow.presentation.LocalInputFocusManager
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.extension.assets.EffectiveGachaCounts
import com.aliothmoon.maameow.extension.assets.buildLastSettingsMergeJs
import timber.log.Timber

private const val GACHA_URL = "https://ark.yituliu.cn/tools/gachaCalc"

/** 网页仅在展开后创建；折叠时释放原生资源并废止已排队的桥接回调。 */
@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
fun YituliuGachaInlinePanel(
    counts: EffectiveGachaCounts,
    onCollapse: () -> Unit,
    onSummary: (String, String) -> Unit,
) {
    val context = LocalContext.current
    val inputFocusManager = rememberUpdatedState(LocalInputFocusManager.current)
    val latestSummary = rememberUpdatedState(onSummary)
    val webView = remember(context) { WebView(context) }
    val bridge: MaaGachaBridge = remember(webView) { MaaGachaBridge(webView) { pool, summary -> latestSummary.value(pool, summary) } }
    DisposableEffect(webView) {
        onDispose {
            bridge.active = false
            webView.removeJavascriptInterface("MaaGachaBridge")
            webView.stopLoading()
            webView.webViewClient = WebViewClient()
            // 移除前禁止原生焦点搜索，清除 Compose 输入目标及键盘。
            webView.isFocusable = false
            webView.isFocusableInTouchMode = false
            webView.clearFocus()
            inputFocusManager.value.clear(force = true)
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
    }
    Column(Modifier.fillMaxWidth()) {
        GachaWebToolbar(onRefresh = { webView.reload() }, onCollapse = onCollapse)
        AndroidView(
            modifier = Modifier.fillMaxWidth().height(380.dp),
            factory = {
                webView.apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    // 网页滚动期间阻止外层列表抢占触摸，结束后恢复父级拦截。
                    setOnTouchListener { v, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                                v.parent?.requestDisallowInterceptTouchEvent(true)
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                                v.parent?.requestDisallowInterceptTouchEvent(false)
                        }
                        false
                    }
                    bridge.registerTo(this)
                    webViewClient = GachaWebClient(counts, bridge)
                    loadUrl(GACHA_URL)
                }
            },
        )
    }
}

/** 紧凑工具栏独立于网页滚动，刷新与折叠各有独立按钮。 */
@Composable
private fun GachaWebToolbar(onRefresh: () -> Unit, onCollapse: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.home_assets_web_title), Modifier.weight(1f))
        IconButton(onClick = onRefresh) {
            Icon(Icons.Rounded.Refresh, stringResource(R.string.home_assets_refresh))
        }
        IconButton(onClick = onCollapse) {
            Icon(Icons.Rounded.KeyboardArrowUp, stringResource(R.string.home_assets_collapse))
        }
    }
}

/** WebView 桥接从后台线程进入；URL 校验与落库均在主线程执行。 */
private class MaaGachaBridge(
    private val webView: WebView,
    private val onSummary: (String, String) -> Unit,
) {
    // 主线程置为失效后，旧网页的已排队回调不再写回资产。
    var active = true

    /** 由具象桥接类型直接注册，避免 Lint 将 Compose remember 泛型误判为缺失 @JavascriptInterface。 */
    fun registerTo(webView: WebView) {
        webView.addJavascriptInterface(this, "MaaGachaBridge")
    }

    // Release 混淆保留网页按名称调用的方法。
    @Keep
    @JavascriptInterface
    fun onSummaryChanged(poolName: String, summary: String) {
        webView.post {
            if (!active || !isGachaOrigin(webView.url) || summary.isBlank()) return@post
            onSummary(poolName.take(512), summary.take(4096))
            Timber.d("攒抽网页摘要回写：卡池长度=%d，摘要长度=%d", poolName.length, summary.length)
        }
    }
}

/** 每次展开最多一次库存合并刷新；后续 DOM 变化只观察并回写摘要。 */
private class GachaWebClient(
    private val counts: EffectiveGachaCounts,
    private val bridge: MaaGachaBridge,
) : WebViewClient() {
    private var hasInjectedReload = false

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        !isGachaOrigin(request.url.toString())

    override fun onPageFinished(view: WebView, url: String) {
        if (!bridge.active || !isGachaOrigin(url) || !isGachaOrigin(view.url)) return
        if (hasInjectedReload) {
            view.evaluateJavascript(summaryObserverJs(), null)
            return
        }
        view.evaluateJavascript(buildLastSettingsMergeJs(counts)) { result ->
            if (!bridge.active || !isGachaOrigin(view.url)) return@evaluateJavascript
            if (result.trim('"') == "RELOAD") {
                hasInjectedReload = true
                Timber.d("攒抽网页库存已合并，执行一次刷新")
                view.reload()
            } else {
                view.evaluateJavascript(summaryObserverJs(), null)
            }
        }
    }
}

/** 只允许一图流 HTTPS 来源访问桥接与注入，站外跳转留在当前页面。 */
private fun isGachaOrigin(url: String?): Boolean {
    val uri = url?.let(Uri::parse) ?: return false
    return uri.scheme == "https" && uri.host == "ark.yituliu.cn"
}

/** 观察器可重复注入；300ms 防抖并按文本去重，首次立即尝试读取异步渲染结果。 */
private fun summaryObserverJs(): String = """
    (function() {
        if (window.__maaGachaObserver) window.__maaGachaObserver.disconnect();
        clearTimeout(window.__maaGachaTimer);
        var last = "";
        function text(selector) {
            var node = document.querySelector(selector);
            return node ? (node.textContent || "").replace(/\s+/g, " ").trim() : "";
        }
        function read() {
            var summary = text(".collapse-title-font");
            var pool = text(".el-radio-button.is-active .radio-title");
            var key = JSON.stringify([pool, summary]);
            if (summary && key !== last) {
                last = key;
                MaaGachaBridge.onSummaryChanged(pool, summary);
            }
        }
        window.__maaGachaObserver = new MutationObserver(function() {
            clearTimeout(window.__maaGachaTimer);
            window.__maaGachaTimer = setTimeout(read, 300);
        });
        window.__maaGachaObserver.observe(document.documentElement,
            {subtree:true, childList:true, characterData:true, attributes:true});
        read();
    })();
""".trimIndent()
