package com.legitimateapps.dulcet

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay

/** The cookie that holds a field's value once the person has signed in. */
internal data class ServiceCookie(val field: String, val name: String, val required: Boolean, /** All of the site's once this one is there. */ val whole: Boolean = false)

/**
 * A service's own sign-in page. It ends by itself once the [cookies] it is there for exist: they are what the person's
 * server needs. Nothing of the page stays on this device.
 */
@Composable
internal fun ServiceSignIn(url: String, cookies: List<ServiceCookie>, modifier: Modifier = Modifier, finished: (Map<String, String>) -> Unit) {
    val done by rememberUpdatedState(finished)
    var page by remember(url) { mutableStateOf<ServiceSignInView?>(null) }
    // Where a link on the page led, its terms for one, Back comes from; only from the page itself does it leave.
    var inside by remember(url) { mutableStateOf(false) }
    // Signed in: what the service shows next, its home page or an advertisement, is nothing anybody came for.
    var signedIn by remember(url) { mutableStateOf(false) }
    var atHome by remember(url) { mutableStateOf(false) }
    var came by remember(url) { mutableStateOf(false) }
    BackHandler(enabled = inside && !signedIn) { page?.goBack() }
    LaunchedEffect(url, page) {
        val view = page ?: return@LaunchedEffect
        fun whole(found: Map<String, String>) = cookies.all { !it.required || it.field in found }
        var covered = 0L
        while (true) {
            delay(COOKIE_READ_MILLIS)
            // The home page comes seconds before the cookies are there. Whoever got there another way, by the logo for one, has it back after a while.
            atHome = view.isAtHome && covered++ < HOME_COVERED_MILLIS / COOKIE_READ_MILLIS
            if (!whole(view.values(cookies))) continue
            signedIn = true
            // The ones it can do without come with the next answer, if at all.
            delay(COOKIE_REST_MILLIS)
            val found = view.values(cookies)
            if (whole(found)) { done(found); return@LaunchedEffect }
            signedIn = false
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        AndroidView(factory = { context -> ServiceSignInView(context, url, { came = true }) { inside = it }.also { page = it } },
            modifier = Modifier.fillMaxSize().alpha(if (signedIn || atHome) 0f else 1f), onRelease = { it.forget() })
        if (signedIn || atHome || !came) CircularProgressIndicator()
    }
}

@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
internal class ServiceSignInView(context: Context, private val start: String, private val came: () -> Unit,
                                 private val placeChanged: (canGoBack: Boolean) -> Unit) : FrameLayout(context) {
    private val windows = mutableListOf<WebView>()
    private var forgotten = false

    init {
        // The store belongs to the whole app, so what an earlier sign-in left goes first.
        CookieManager.getInstance().removeAllCookies { if (!forgotten) open().loadUrl(start) }
    }

    private fun open(): WebView = WebView(context).also { view ->
        view.settings.javaScriptEnabled = true
        // Google turns away a page shown inside an app.
        view.settings.userAgentString = view.settings.userAgentString.replace("; wv", "").replace(Regex(" Version/[0-9.]+"), "")
        view.settings.domStorageEnabled = true
        view.settings.javaScriptCanOpenWindowsAutomatically = true
        view.settings.setSupportMultipleWindows(true)
        view.settings.allowFileAccess = false
        view.settings.allowContentAccess = false
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        view.webViewClient = object : WebViewClient() {
            // A page that would open another app stays where it is.
            override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest) =
                request.url.scheme != "https" && request.url.scheme != "http"
            override fun onPageCommitVisible(view: WebView, url: String?) { if (!forgotten) came() }
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) = tellPlace()
        }
        view.webChromeClient = object : WebChromeClient() {
            // Signing in with Apple or another account opens a window of its own.
            override fun onCreateWindow(parent: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                (resultMsg.obj as WebView.WebViewTransport).webView = open()
                resultMsg.sendToTarget()
                return true
            }
            override fun onCloseWindow(window: WebView) = close(window)
        }
        addView(view, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        windows += view
        tellPlace()
    }

    private fun close(window: WebView) { windows -= window; removeView(window); window.destroy(); tellPlace() }

    private fun tellPlace() { if (!forgotten) placeChanged(windows.size > 1 || windows.lastOrNull()?.canGoBack() == true) }

    /** One page back; out of a window that has none, to the page that opened it. */
    fun goBack() {
        val window = windows.lastOrNull() ?: return
        if (window.canGoBack()) window.goBack() else if (windows.size > 1) close(window)
    }

    /** It has left its sign-in page for the service's home page. */
    val isAtHome: Boolean get() = windows.singleOrNull()?.url?.let { isHome(Uri.parse(it)) } == true && !isHome(Uri.parse(start))

    private fun isHome(page: Uri): Boolean {
        val site = Uri.parse(start).host?.split('.')?.takeLast(2)?.joinToString(".") ?: return false
        return (page.host == site || page.host?.endsWith(".$site") == true) && page.path.orEmpty().trim('/') in HOMES
    }

    /** By field, what the site's cookies hold now. */
    fun values(cookies: List<ServiceCookie>): Map<String, String> {
        val host = Uri.parse(start).host ?: return emptyMap()
        val site = host.split('.').takeLast(2).joinToString(".")
        val pages = listOf(start, "https://$site/", "https://www.$site/") +
            windows.mapNotNull { it.url }.filter { page -> Uri.parse(page).host.let { it == site || it?.endsWith(".$site") == true } }
        val held = pages.flatMap { CookieManager.getInstance().getCookie(it).orEmpty().split(';') }
            .mapNotNull { pair -> pair.trim().split('=', limit = 2).takeIf { it.size == 2 && it[1].isNotEmpty() } }
            .associate { it[0] to it[1] }
        return cookies.mapNotNull { wanted -> held[wanted.name]?.let { wanted.field to if (wanted.whole) held.entries.joinToString("; ") { (name, value) -> "$name=$value" } else Uri.decode(it) } }.toMap()
    }

    fun forget() {
        forgotten = true
        windows.toList().forEach { it.clearCache(true); close(it) }
        CookieManager.getInstance().removeAllCookies(null)
        WebStorage.getInstance().deleteAllData()
    }
}

private val HOMES = setOf("", "discover", "home", "feed", "stream")
private const val HOME_COVERED_MILLIS = 8_000L
private const val COOKIE_READ_MILLIS = 500L
private const val COOKIE_REST_MILLIS = 1_500L
