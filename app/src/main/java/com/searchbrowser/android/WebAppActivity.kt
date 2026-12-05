package com.searchbrowser.android

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.searchbrowser.android.browser.ExternalLinks
import com.searchbrowser.android.browser.Tab
import com.searchbrowser.android.data.Address
import com.searchbrowser.android.data.Downloads
import com.searchbrowser.android.data.Prefs
import com.searchbrowser.android.data.Store
import com.searchbrowser.android.data.WebApp
import com.searchbrowser.android.data.WebAppDisplay
import com.searchbrowser.android.data.WebAppIcons
import com.searchbrowser.android.data.WebAppManifests
import com.searchbrowser.android.data.WebApps
import com.searchbrowser.android.design.Palette
import com.searchbrowser.android.design.SearchTheme
import com.searchbrowser.android.design.Strings
import com.searchbrowser.android.design.tr
import com.searchbrowser.android.engine.SearchWebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * An installed web app, in its own window and its own task in Recents: no browser bars, the
 * site's theme colour behind the status bar, a splash while it starts, and a small bar only
 * when it leaves its scope (so sign-in pages on other sites still work, and you can get back).
 * It shares the browser's cookies, so being signed in carries over.
 */
class WebAppActivity : AppCompatActivity() {

    private lateinit var app: WebApp
    private var icon: Bitmap? = null
    private var web: WebView? = null

    private var currentUrl by mutableStateOf<String?>(null)
    private var canGoBack by mutableStateOf(false)
    private var loading by mutableStateOf(false)
    private var progress by mutableFloatStateOf(0f)
    private var pageTheme by mutableStateOf<Int?>(null)
    private var sampledTop by mutableStateOf<Int?>(null)
    private var sampledBottom by mutableStateOf<Int?>(null)
    private var splash by mutableStateOf(true)
    private var popup by mutableStateOf<WebView?>(null)
    private var popupUrl by mutableStateOf<String?>(null)
    private var fullscreenView by mutableStateOf<View?>(null)
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private var generation by mutableIntStateOf(0)

    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private val webMediaPermissions = WebMediaPermissions(this)
    private val fileChooserLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val cb = fileUploadCallback
        fileUploadCallback = null
        cb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Strings.appLocale = resources.configuration.locales[0]

        val found = WebApps.byKey(intent.getStringExtra(EXTRA_KEY))
        if (found == null) {
            // The app was removed from the browser's list: open the link as a page instead.
            intent.data?.let { startActivity(Intent(Intent.ACTION_VIEW, it).setClass(this, MainActivity::class.java)) }
            finish()
            return
        }
        app = found
        icon = BitmapFactory.decodeFile(WebApps.iconFile(app.key).path)?.let { WebAppIcons.visible(it, 192) }
        describeTask()
        applyOrientation()

        val view = buildWebView(isPopup = false)
        web = view
        val restored = savedInstanceState?.getBundle(STATE_WEB)?.let { view.restoreState(it) }
        if (restored == null || view.url.isNullOrBlank()) {
            view.loadUrl(startUrlFor(intent))
        } else {
            splash = false
        }
        registerBack()

        setContent {
            SearchTheme(look = Prefs.look) {
                Screen()
            }
        }
        refreshFromManifest()
    }

    // MARK: - Screen

    @Composable
    private fun Screen() {
        val colors = Palette.current
        val ground = colors.ground.toArgb()
        val top = pageTheme ?: app.themeColor ?: sampledTop ?: ground
        val bottom = sampledBottom ?: ground
        val display = app.displayMode
        val url = currentUrl
        val outside = url != null && url.startsWith("http") && !WebAppManifests.within(url, app.scope)
        val showBar = outside || display == WebAppDisplay.MINIMAL_UI
        val immersive = display == WebAppDisplay.FULLSCREEN || fullscreenView != null

        SideEffect {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            val barTop = if (showBar && popup == null) ground else top
            controller.isAppearanceLightStatusBars = WebAppIcons.luminance(if (popup != null) ground else barTop) >= 0.55f
            controller.isAppearanceLightNavigationBars = WebAppIcons.luminance(if (popup != null) ground else bottom) >= 0.55f
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (immersive) controller.hide(WindowInsetsCompat.Type.systemBars()) else controller.show(WindowInsetsCompat.Type.systemBars())
        }

        Box(modifier = Modifier.fillMaxSize().background(Color(bottom))) {
            Column(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .windowInsetsTopHeight(WindowInsets.statusBars)
                        .background(Color(if (showBar) ground else top)),
                )
                if (showBar) {
                    AppBar(
                        url = url,
                        outside = outside,
                        busy = loading,
                        onLeave = ::returnToApp,
                        onBack = { web?.goBack() },
                        onReload = { web?.reload() },
                        onOpenInBrowser = { url?.let(::openInBrowser) },
                    )
                }
                androidx.compose.runtime.key(generation) {
                    web?.let { view ->
                        AndroidView(factory = { view.also { (it.parent as? ViewGroup)?.removeView(it) } }, modifier = Modifier.fillMaxWidth().weight(1f))
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .windowInsetsBottomHeight(WindowInsets.navigationBars.union(WindowInsets.ime))
                        .background(Color(bottom)),
                )
            }

            popup?.let { child ->
                Column(modifier = Modifier.fillMaxSize().background(colors.ground)) {
                    Box(modifier = Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars))
                    AppBar(
                        url = popupUrl,
                        outside = true,
                        busy = false,
                        onLeave = ::closePopup,
                        onBack = {},
                        onReload = {},
                        onOpenInBrowser = { popupUrl?.let(::openInBrowser) },
                    )
                    AndroidView(factory = { child }, modifier = Modifier.fillMaxWidth().weight(1f))
                    Box(modifier = Modifier.fillMaxWidth().windowInsetsBottomHeight(WindowInsets.navigationBars.union(WindowInsets.ime)))
                }
            }

            AnimatedVisibility(visible = splash, exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
                Splash(top = top)
            }

            fullscreenView?.let { custom ->
                AndroidView(factory = { custom }, modifier = Modifier.fillMaxSize().background(Color.Black))
            }
        }

        LaunchedEffect(Unit) {
            // Don't hold the app behind its splash if the page is slow to draw.
            delay(SPLASH_LIMIT_MS)
            splash = false
        }
    }

    @Composable
    private fun Splash(top: Int) {
        val background = app.backgroundColor ?: Palette.current.ground.toArgb()
        val ink = if (WebAppIcons.luminance(background) >= 0.55f) Color(0xFF202124) else Color.White
        Column(modifier = Modifier.fillMaxSize().background(Color(background))) {
            Box(modifier = Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars).background(Color(top)))
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) {
                icon?.let {
                    Image(
                        bitmap = it.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier.size(112.dp).clip(RoundedCornerShape(26.dp)),
                    )
                }
                Text(
                    text = app.name,
                    color = ink,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 20.dp),
                )
            }
        }
    }

    /** A slim bar: shown outside the app's scope (to get back) and always for "minimal-ui" apps. */
    @Composable
    private fun AppBar(
        url: String?,
        outside: Boolean,
        busy: Boolean,
        onLeave: () -> Unit,
        onBack: () -> Unit,
        onReload: () -> Unit,
        onOpenInBrowser: () -> Unit,
    ) {
        val colors = Palette.current
        Column(modifier = Modifier.fillMaxWidth().background(colors.ground)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 6.dp),
            ) {
                if (outside) {
                    BarButton(Icons.Rounded.Close, tr("Back to %s", app.name), onLeave)
                } else {
                    BarButton(Icons.AutoMirrored.Rounded.ArrowBack, tr("Back"), onBack, enabled = canGoBack)
                }
                Column(modifier = Modifier.weight(1f).padding(horizontal = 6.dp)) {
                    Text(
                        text = url?.let { Address.host(it) } ?: "",
                        color = colors.ink,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (url?.startsWith("http://", ignoreCase = true) == true) {
                        Text(text = tr("Not secure"), color = colors.muted, fontSize = 12.sp, maxLines = 1)
                    }
                }
                if (outside) {
                    BarButton(Icons.Rounded.OpenInBrowser, tr("Open in Search"), onOpenInBrowser)
                } else {
                    BarButton(Icons.Rounded.Refresh, tr("Reload"), onReload)
                }
            }
            Box(modifier = Modifier.fillMaxWidth().height(2.dp)) {
                if (busy) {
                    Box(modifier = Modifier.fillMaxWidth(progress.coerceIn(0.05f, 1f)).height(2.dp).background(colors.ink.copy(alpha = 0.5f)))
                }
            }
            Box(modifier = Modifier.fillMaxWidth().height(0.75.dp).background(colors.hairline))
        }
    }

    @Composable
    private fun BarButton(
        image: androidx.compose.ui.graphics.vector.ImageVector,
        label: String,
        onClick: () -> Unit,
        enabled: Boolean = true,
    ) {
        val colors = Palette.current
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(44.dp).clip(CircleShape).clickable(enabled = enabled, onClick = onClick),
        ) {
            Icon(image, contentDescription = label, tint = if (enabled) colors.ink else colors.off, modifier = Modifier.size(22.dp))
        }
    }

    // MARK: - WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWebView(isPopup: Boolean): WebView {
        val view = WebView(this)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(view, true)
        }
        // A page with no background of its own is white, as in any browser; the splash covers the wait.
        view.setBackgroundColor(android.graphics.Color.WHITE)
        view.overScrollMode = View.OVER_SCROLL_NEVER

        // Pages ask matchMedia('(display-mode: standalone)') to know they were installed.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching { WebViewCompat.addDocumentStartJavaScript(view, displayModeScript(app.displayMode), setOf("*")) }
        }

        view.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            Downloads.start(applicationContext, url, userAgent, contentDisposition, mimeType, isPrivate = false) { err ->
                Toast.makeText(this, tr(err), Toast.LENGTH_LONG).show()
            }
            val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
            Toast.makeText(this, tr("Downloading %s", name), Toast.LENGTH_SHORT).show()
        }

        if (!isPopup) {
            view.addJavascriptInterface(object {
                @android.webkit.JavascriptInterface
                fun theme(css: String?) {
                    runOnUiThread {
                        pageTheme = css?.takeIf { it.isNotBlank() }?.let { Tab.parseCssColor(it) ?: WebAppManifests.parseColor(it) }
                    }
                }
            }, "SearchWebApp")
        }

        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme in setOf("http", "https", "about", "data", "blob")) return false
                // Other apps' links (mailto:, tel:, intent://) only open from a tap, as in the browser.
                if (!request.hasGesture()) return true
                val target = ExternalLinks.intentFor(uri) ?: return true
                if (runCatching { startActivity(target) }.isFailure) {
                    ExternalLinks.fallbackUrl(target)?.let(view::loadUrl)
                }
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (isPopup) popupUrl = url else {
                    loading = true
                    currentUrl = url
                    pageTheme = null
                }
            }

            override fun onPageCommitVisible(view: WebView, url: String?) {
                if (isPopup) return
                splash = false
                watchPage(view)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (isPopup) {
                    popupUrl = url
                    return
                }
                loading = false
                currentUrl = url
                canGoBack = view.canGoBack()
                watchPage(view)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                if (isPopup) popupUrl = url else {
                    currentUrl = url
                    canGoBack = view.canGoBack()
                    sampleEdges(view)
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!isPopup && request.isForMainFrame) splash = false
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // The page's renderer died: start this window over rather than crash the app.
                if (isPopup) closePopup() else {
                    web = null
                    (view.parent as? ViewGroup)?.removeView(view)
                    view.destroy()
                    val fresh = buildWebView(isPopup = false)
                    web = fresh
                    fresh.loadUrl(currentUrl ?: app.startUrl)
                    generation++
                }
                return true
            }
        }

        view.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (!isPopup) {
                    progress = newProgress / 100f
                    canGoBack = view.canGoBack()
                }
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                // Pop-ups (sign-in windows, links that open "in a new tab") need a tap and come one at a time.
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                if (!isUserGesture || popup != null || isPopup) return false
                val child = buildWebView(isPopup = true)
                popup = child
                popupUrl = null
                transport.webView = child
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                if (window != null && window === popup) closePopup()
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                webMediaPermissions.request(request) {
                    !isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                webMediaPermissions.cancel(request)
            }

            override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
                callback?.invoke(origin, true, false)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams,
            ): Boolean {
                val chooser = runCatching { fileChooserParams.createIntent() }.getOrNull() ?: return false
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                return runCatching { fileChooserLauncher.launch(chooser) }.onFailure {
                    fileUploadCallback = null
                }.isSuccess
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                fullscreenView = view
                fullscreenCallback = callback
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }

            override fun onHideCustomView() {
                exitFullscreen()
            }
        }
        return view
    }

    /** Follows the page's theme-color as it changes, and samples its edges for the system bars. */
    private fun watchPage(view: WebView) {
        view.evaluateJavascript(THEME_WATCH_SCRIPT, null)
        sampleEdges(view)
    }

    private fun sampleEdges(view: WebView) {
        view.evaluateJavascript(Tab.EDGE_SCRIPT) { raw ->
            val parts = raw?.trim()?.removeSurrounding("\"")?.split("|").orEmpty()
            sampledTop = Tab.parseCssColor(parts.getOrNull(0))
            sampledBottom = Tab.parseCssColor(parts.getOrNull(1))
        }
    }

    // MARK: - Navigation

    private fun startUrlFor(intent: Intent?): String {
        val asked = intent?.dataString
        return if (asked != null && WebAppManifests.within(asked, app.scope)) asked else app.startUrl
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Tapping the icon again comes back to where you were; a link into the app opens there.
        val asked = intent.dataString
        if (asked != null && asked != app.startUrl && WebAppManifests.within(asked, app.scope)) web?.loadUrl(asked)
    }

    /** Leaves pages outside the app: back to the last page inside it, or to its start. */
    private fun returnToApp() {
        val view = web ?: return
        val list = view.copyBackForwardList()
        for (i in list.currentIndex - 1 downTo 0) {
            val entry = list.getItemAtIndex(i)?.url ?: continue
            if (WebAppManifests.within(entry, app.scope)) {
                view.goBackOrForward(i - list.currentIndex)
                return
            }
        }
        view.loadUrl(app.startUrl)
    }

    private fun openInBrowser(url: String) {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).setClass(this, MainActivity::class.java))
    }

    private fun closePopup() {
        val child = popup ?: return
        popup = null
        popupUrl = null
        (child.parent as? ViewGroup)?.removeView(child)
        child.stopLoading()
        child.destroy()
    }

    private fun exitFullscreen(): Boolean {
        if (fullscreenView == null) return false
        fullscreenCallback?.onCustomViewHidden()
        fullscreenCallback = null
        fullscreenView = null
        applyOrientation()
        return true
    }

    private fun registerBack() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val child = popup
                when {
                    exitFullscreen() -> Unit
                    child != null -> if (child.canGoBack()) child.goBack() else closePopup()
                    web?.canGoBack() == true -> web?.goBack()
                    // Like a native app: back on the first page leaves it running in Recents.
                    else -> moveTaskToBack(true)
                }
            }
        })
    }

    // MARK: - Window

    private fun describeTask() {
        val color = (app.themeColor ?: android.graphics.Color.WHITE) or 0xFF000000.toInt()
        @Suppress("DEPRECATION")
        setTaskDescription(ActivityManager.TaskDescription(app.name, icon, color))
    }

    private fun applyOrientation() {
        requestedOrientation = when (app.orientation) {
            "portrait", "portrait-primary" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            "portrait-secondary" -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            "landscape", "landscape-primary" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            "landscape-secondary" -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    /**
     * Once a day, re-reads the app's manifest so a site's new colours, scope or icon reach the
     * installed app, as browsers that install apps do. The name stays the one chosen at install.
     */
    private fun refreshFromManifest() {
        val manifestUrl = app.manifestUrl ?: return
        if (System.currentTimeMillis() - app.checkedMs < REFRESH_EVERY_MS) return
        val installed = app
        val cookies = runCatching { CookieManager.getInstance().getCookie(manifestUrl) }.getOrNull()
        val host = Uri.parse(manifestUrl).host
        Store.ioScope.launch {
            val text = WebAppIcons.fetchText(manifestUrl, cookies) ?: return@launch
            val manifest = WebAppManifests.parse(text, manifestUrl, installed.startUrl) ?: return@launch
            if (manifest.id != installed.id) return@launch
            val updated = installed.copy(
                scope = manifest.scope,
                display = manifest.display.css.takeIf { manifest.display.isApp } ?: installed.display,
                themeColor = manifest.themeColor ?: installed.themeColor,
                backgroundColor = manifest.backgroundColor ?: installed.backgroundColor,
                orientation = manifest.orientation,
                checkedMs = System.currentTimeMillis(),
            )
            WebApps.save(updated)
            val best = WebAppManifests.iconCandidates(manifest, WebAppManifests.PageHints()).firstOrNull { it.size >= 144 }
            val bmp = best?.let { WebAppIcons.fetch(it.url, cookies.takeIf { _ -> Uri.parse(it.url).host == host }) }
            val rendered = bmp?.let { WebAppIcons.render(it, best.maskable, updated.themeColor) }
            if (rendered != null) {
                val bytes = ByteArrayOutputStream().also { rendered.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                Store.writeAtomic(WebApps.iconFile(updated.key), bytes)
            }
            withContext(Dispatchers.Main) {
                if (isDestroyed) return@withContext
                app = updated
                if (rendered != null) {
                    icon = WebAppIcons.visible(rendered, 192)
                    describeTask()
                    val info = ShortcutInfoCompat.Builder(this@WebAppActivity, updated.key)
                        .setShortLabel(updated.name)
                        .setLongLabel(updated.name)
                        .setIcon(IconCompat.createWithAdaptiveBitmap(rendered))
                        .setIntent(launchIntent(this@WebAppActivity, updated))
                        .build()
                    runCatching { ShortcutManagerCompat.updateShortcuts(this@WebAppActivity, listOf(info)) }
                }
            }
        }
    }

    // MARK: - Lifecycle

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web?.let { view -> Bundle().also { view.saveState(it); outState.putBundle(STATE_WEB, it) } }
    }

    override fun onResume() {
        super.onResume()
        Prefs.look.applyNightMode()
        web?.onResume()
        popup?.onResume()
    }

    override fun onPause() {
        super.onPause()
        web?.onPause()
        popup?.onPause()
    }

    override fun onDestroy() {
        webMediaPermissions.close()
        fileUploadCallback?.onReceiveValue(null)
        fileUploadCallback = null
        closePopup()
        web?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.stopLoading()
            view.destroy()
        }
        web = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_KEY = "com.searchbrowser.android.WEB_APP"
        private const val STATE_WEB = "web"
        private const val SPLASH_LIMIT_MS = 5_000L
        private const val REFRESH_EVERY_MS = 24L * 60 * 60 * 1000

        /** The intent a home screen shortcut keeps. Its data gives each app its own task. */
        fun launchIntent(context: Context, app: WebApp): Intent =
            Intent(Intent.ACTION_VIEW, Uri.parse(app.startUrl))
                .setClass(context, WebAppActivity::class.java)
                .putExtra(EXTRA_KEY, app.key)

        private fun displayModeScript(mode: WebAppDisplay): String = """
            (function(){
              var mode = '${mode.css}';
              var original = window.matchMedia;
              if (!original || original.__search) return;
              var feature = /\(\s*display-mode\s*:\s*([a-z-]+)\s*\)/gi;
              var patched = function(query){
                var text = String(query);
                if (!/display-mode/i.test(text)) return original.call(window, query);
                return original.call(window, text.replace(feature, function(_, value){
                  return value.toLowerCase() === mode ? '(min-width: 0px)' : '(max-width: 0.001px)';
                }));
              };
              patched.__search = true;
              window.matchMedia = patched;
            })();
        """.trimIndent()

        private val THEME_WATCH_SCRIPT = """
            (function(){
              if (window.__searchThemeWatch || typeof SearchWebApp === 'undefined') return;
              window.__searchThemeWatch = true;
              var pen = document.createElement('canvas').getContext('2d');
              var last = null;
              function pick(){
                var metas = document.querySelectorAll('meta[name="theme-color"]');
                for (var i = 0; i < metas.length; i++) {
                  var media = metas[i].getAttribute('media');
                  if (!media || matchMedia(media).matches) {
                    var c = metas[i].getAttribute('content') || '';
                    if (!c) return '';
                    pen.fillStyle = '#010203'; pen.fillStyle = c;
                    return pen.fillStyle === '#010203' ? '' : pen.fillStyle;
                  }
                }
                return '';
              }
              function send(){ var c = pick(); if (c !== last) { last = c; SearchWebApp.theme(c); } }
              send();
              new MutationObserver(send).observe(document.head || document.documentElement, { subtree: true, childList: true, attributes: true, attributeFilter: ['content', 'media'] });
              if (window.matchMedia) {
                var dark = matchMedia('(prefers-color-scheme: dark)');
                if (dark.addEventListener) dark.addEventListener('change', send);
              }
            })();
        """.trimIndent()
    }
}
