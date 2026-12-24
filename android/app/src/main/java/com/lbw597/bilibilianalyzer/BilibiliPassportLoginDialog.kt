package com.lbw597.bilibilianalyzer

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.SafeBrowsingResponse
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.net.http.SslError
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.lbw597.bilibilianalyzer.data.security.SessdataNormalizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

internal enum class PassportLoginVerification { VERIFIED, REJECTED, UNAVAILABLE, SAVE_FAILED }

private const val PASSPORT_LOGIN_URL = "https://passport.bilibili.com/login"
private const val LOGIN_PAGE_TIMEOUT_MILLIS = 45_000L

private val OFFICIAL_LOGIN_HOSTS = setOf(
    "passport.bilibili.com",
    "bilibili.com",
    "www.bilibili.com",
    "passport.biligame.com",
)

internal fun isAllowedBilibiliLoginNavigation(rawUrl: String): Boolean {
    val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
    return uri.scheme.equals("https", ignoreCase = true) &&
        uri.host?.lowercase() in OFFICIAL_LOGIN_HOSTS &&
        uri.port in setOf(-1, 443) &&
        uri.rawUserInfo == null &&
        uri.rawFragment == null
}

internal fun sessdataFromCookieHeader(header: String?): String? {
    if (header.isNullOrBlank()) return null
    return header.split(';').firstNotNullOfOrNull { field ->
        val separator = field.indexOf('=')
        if (separator <= 0 || !field.substring(0, separator).trim().equals("SESSDATA", ignoreCase = true)) {
            null
        } else {
            runCatching { SessdataNormalizer.normalize(field.substring(separator + 1).trim()) }.getOrNull()
        }
    }
}

private fun clearWebLoginSessionCookies() {
    val cookies = CookieManager.getInstance()
    cookies.removeAllCookies { cookies.flush() }
    cookies.flush()
    runCatching { WebStorage.getInstance().deleteAllData() }
}

/** An app-owned Bilibili passport page; it never exposes cookies to page JavaScript. */
@Composable
internal fun BilibiliPassportLoginDialog(
    onDismissRequest: () -> Unit,
    onVerifySession: suspend (String) -> PassportLoginVerification,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("正在打开 B 站官方登录页…") }
    var pageLoading by remember { mutableStateOf(true) }
    var pageProgress by remember { mutableStateOf(0) }
    var verifying by remember { mutableStateOf(false) }
    var pageFailed by remember { mutableStateOf(false) }
    var externalUrl by remember { mutableStateOf<String?>(null) }
    val disposed = remember(context, lifecycleOwner) { AtomicBoolean(false) }
    val webView = remember(context, lifecycleOwner) {
        WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) settings.safeBrowsingEnabled = true
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        }
    }

    fun readSessdata(): String? {
        val cookies = CookieManager.getInstance()
        return listOf(
            "https://passport.bilibili.com/",
            "https://www.bilibili.com/",
            "https://bilibili.com/",
            "https://passport.biligame.com/",
        ).firstNotNullOfOrNull { url -> sessdataFromCookieHeader(cookies.getCookie(url)) }
    }

    fun verifyCurrentCookie() {
        if (verifying) return
        val sessdata = readSessdata()
        if (sessdata == null) {
            status = "尚未检测到 B 站登录状态，请先完成登录。"
            return
        }
        verifying = true
        pageFailed = false
        status = "正在加密保存并验证登录状态…"
        scope.launch {
            val result = try {
                onVerifySession(sessdata)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                PassportLoginVerification.UNAVAILABLE
            } finally {
                verifying = false
            }
            when (result) {
                PassportLoginVerification.VERIFIED -> {
                    status = "登录已通过 B 站验证。"
                    onDismissRequest()
                }
                PassportLoginVerification.REJECTED -> {
                    status = "B 站未确认当前登录，请在页面完成验证后重试。"
                }
                PassportLoginVerification.UNAVAILABLE -> {
                    status = "会话已加密保存，但暂时无法在线验证；检查网络后可重新验证。"
                }
                PassportLoginVerification.SAVE_FAILED -> {
                    status = "无法安全保存登录凭证，请检查设备状态后重试。"
                }
            }
        }
    }

    DisposableEffect(webView, lifecycleOwner) {
        disposed.set(false)
        var pageLoadGeneration = 0
        val client = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                handleNavigation(request.url.toString())

            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = handleNavigation(url)

            private fun handleNavigation(url: String): Boolean {
                if (disposed.get()) return true
                if (isAllowedBilibiliLoginNavigation(url)) return false
                val uri = runCatching { URI(url) }.getOrNull()
                val host = uri?.host
                if (uri != null && uri.scheme.equals("https", ignoreCase = true) && host != null) {
                    externalUrl = url
                    status = "此链接不属于允许的 B 站登录域名，已拦截。"
                } else {
                    status = "已拦截非 HTTPS 或无效跳转。"
                }
                return true
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                val loadGeneration = ++pageLoadGeneration
                pageLoading = true
                pageProgress = 0
                pageFailed = false
                status = "正在连接 B 站官方登录页面…"
                Handler(Looper.getMainLooper()).postDelayed({
                    if (!disposed.get() && loadGeneration == pageLoadGeneration && view.progress < 100) {
                        pageLoading = false
                        pageFailed = true
                        status = "B 站登录页加载超时，可重新加载或关闭后使用备用扫码登录。"
                        view.stopLoading()
                    }
                }, LOGIN_PAGE_TIMEOUT_MILLIS)
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                pageLoading = false
                pageProgress = 100
                if (pageFailed) return
                if (isAllowedBilibiliLoginNavigation(url) && !verifying) {
                    status = "请在官方页面完成登录；验证成功后会自动加密保存。"
                    if (readSessdata() != null) verifyCurrentCookie()
                }
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: android.webkit.WebResourceResponse,
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request.isForMainFrame) {
                    pageLoading = false
                    pageFailed = true
                    status = "B 站登录页面返回 HTTP " + errorResponse.statusCode + "，可重新加载或使用备用扫码登录。"
                }
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: android.webkit.WebResourceError,
            ) {
                super.onReceivedError(view, request, error)
                if (request.isForMainFrame) {
                    pageLoading = false
                    pageFailed = true
                    status = "登录页面暂时无法打开，请检查网络后重试。"
                }
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel()
                pageLoading = false
                pageFailed = true
                status = "B 站登录页的 HTTPS 证书验证失败，已停止加载。"
            }

            override fun onSafeBrowsingHit(
                view: WebView,
                request: WebResourceRequest,
                threatType: Int,
                callback: SafeBrowsingResponse,
            ) {
                callback.backToSafety(true)
                pageLoading = false
                pageFailed = true
                status = "系统安全浏览已拦截此页面。"
            }
        }
        webView.webViewClient = client
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true

            override fun onProgressChanged(view: WebView, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                pageProgress = newProgress
                if (newProgress in 1..99 && !verifying && !pageFailed) {
                    status = "正在加载 B 站官方登录页面（" + newProgress + "%）…"
                }
            }
        }
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.flush()
        // Keep lifecycle changes local; WebView timer APIs affect every WebView in the process.
        val lifecycle = lifecycleOwner.lifecycle
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (!disposed.get()) {
                when (event) {
                    Lifecycle.Event.ON_RESUME -> webView.onResume()
                    Lifecycle.Event.ON_PAUSE -> webView.onPause()
                    else -> Unit
                }
            }
        }
        lifecycle.addObserver(lifecycleObserver)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            webView.onResume()
        } else {
            webView.onPause()
        }
        webView.loadUrl(PASSPORT_LOGIN_URL)

        onDispose {
            disposed.set(true)
            lifecycle.removeObserver(lifecycleObserver)
            runCatching {
                webView.stopLoading()
                webView.onPause()
                webView.loadUrl("about:blank")
                webView.clearHistory()
                webView.clearCache(true)
                webView.clearFormData()
                webView.removeAllViews()
                webView.destroy()
            }
            clearWebLoginSessionCookies()
        }
    }

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.98f).fillMaxHeight(0.92f)
                .semantics { paneTitle = "B 站网页登录" },
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("B 站账号登录", style = MaterialTheme.typography.titleLarge)
                        Text("官方 passport 页面", style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = onDismissRequest, enabled = !verifying) { Text("关闭") }
                }
                Text(status, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "若 B 站官方页不允许应用内登录，请关闭此页后使用备用扫码登录。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(16.dp))) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { webView },
                        update = {},
                    )
                    if (pageLoading || verifying) {
                        CircularProgressIndicator(Modifier.align(Alignment.Center))
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { pageFailed = false; status = "正在重新加载官方登录页…"; webView.reload() },
                        enabled = pageFailed && !verifying,
                        modifier = Modifier.weight(1f),
                    ) { Text("重新加载") }
                    TextButton(onClick = ::verifyCurrentCookie, enabled = !verifying) {
                        Text(if (verifying) "正在验证…" else "重新验证登录")
                    }
                }
                Text(
                    "应用只保存 SESSDATA，并用 AndroidKeyStore 加密；关闭页面会清除内嵌浏览器 Cookie。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }

    externalUrl?.let { blockedUrl ->
        val host = runCatching { URI(blockedUrl).host }.getOrNull().orEmpty()
        AlertDialog(
            onDismissRequest = { externalUrl = null },
            title = { Text("打开外部网页？") },
            text = { Text("$host 不属于允许的 B 站登录域名。系统浏览器不会共享本页登录会话，仍需确认后才会打开。") },
            confirmButton = {
                TextButton(onClick = {
                    externalUrl = null
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(blockedUrl))) }
                        .onFailure { status = "系统无法打开该链接。" }
                }) { Text("确认打开") }
            },
            dismissButton = {
                TextButton(onClick = { externalUrl = null }) { Text("取消") }
            },
        )
    }
}
