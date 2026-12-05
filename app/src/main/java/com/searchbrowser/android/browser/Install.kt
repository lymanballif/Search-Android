package com.searchbrowser.android.browser

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.searchbrowser.android.MainActivity
import com.searchbrowser.android.WebAppActivity
import com.searchbrowser.android.data.Favicons
import com.searchbrowser.android.data.ManifestIcon
import com.searchbrowser.android.data.Store
import com.searchbrowser.android.data.WebApp
import com.searchbrowser.android.data.WebAppIcons
import com.searchbrowser.android.data.WebAppManifest
import com.searchbrowser.android.data.WebAppManifests
import com.searchbrowser.android.data.WebApps
import com.searchbrowser.android.engine.SearchWebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream

/** The install dialog's state: filled in once the manifest and icon have been fetched. */
class InstallOffer(val tabId: String, val fromPage: Boolean) {
    var manifest by mutableStateOf<WebAppManifest?>(null)
    /** The full adaptive icon layer. */
    var icon by mutableStateOf<Bitmap?>(null)
    var name by mutableStateOf("")
    val ready: Boolean get() = manifest != null && icon != null
}

/**
 * Adds the page in a tab to the home screen. A site with a web app manifest becomes an app
 * that opens in its own window ([WebAppActivity]) with its own icon and name; any other page
 * becomes a shortcut that opens in a tab, as in other browsers.
 */
class Installer(private val browser: Browser) {
    var offer by mutableStateOf<InstallOffer?>(null)
        private set

    private val context: Context get() = browser.appContext

    init {
        ContextCompat.registerReceiver(
            context,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    browser.say("Added to Home Screen")
                    syncShares()
                }
            },
            IntentFilter(ACTION_PINNED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Apps whose icon was removed (or never placed) are forgotten, then the share sheet follows.
        Store.ioScope.launch {
            WebAppShares.prune(context)
            WebAppShares.sync(context)
        }
    }

    private fun syncShares() {
        Store.ioScope.launch { WebAppShares.sync(context) }
    }

    @Serializable
    private data class Probe(
        val url: String = "",
        val manifest: String? = null,
        val title: String = "",
        val appTitle: String = "",
        val theme: String = "",
        val capable: Boolean = false,
        val touch: List<ProbeIcon> = emptyList(),
        val icons: List<ProbeIcon> = emptyList(),
    )

    @Serializable
    private data class ProbeIcon(val url: String = "", val sizes: String = "", val type: String = "")

    /** Opens the dialog for [tab] and starts fetching what it needs. */
    fun offer(tab: Tab, fromPage: Boolean = false) {
        if (tab.isPrivate || tab.isBlank) return
        val wv = tab.webView ?: return
        val next = InstallOffer(tab.id, fromPage)
        offer = next
        val pageIcon = tab.icon
        wv.evaluateJavascript(PROBE_SCRIPT) { raw ->
            if (offer !== next) return@evaluateJavascript
            val probe = runCatching {
                Store.json.decodeFromString(Probe.serializer(), Store.json.decodeFromString<String>(raw ?: "null"))
            }.getOrNull()
            val pageUrl = probe?.url?.takeIf { it.startsWith("http") } ?: tab.address
            if (pageUrl == null) {
                fail(next)
                return@evaluateJavascript
            }
            // Cookies are read here, on the main thread, and only sent back to the page's own site.
            val cookies = SearchWebView.cookieManager(false)?.let { cm -> runCatching { cm.getCookie(pageUrl) }.getOrNull() }
            Store.ioScope.launch { prepare(next, pageUrl, probe ?: Probe(url = pageUrl), cookies, pageIcon) }
        }
    }

    private suspend fun prepare(next: InstallOffer, pageUrl: String, probe: Probe, cookies: String?, pageIcon: Bitmap?) {
        val pageHost = Uri.parse(pageUrl).host
        fun cookiesFor(url: String) = cookies.takeIf { Uri.parse(url).host.equals(pageHost, ignoreCase = true) }
        fun icons(list: List<ProbeIcon>) = list.filter { it.url.isNotBlank() && it.type != "image/svg+xml" && WebAppManifests.usableIconUrl(it.url) }
            .map { ManifestIcon(it.url, WebAppManifests.largestSize(it.sizes), maskable = false) }

        val origin = Uri.parse(pageUrl).let { "${it.scheme}://${it.encodedAuthority}" }
        val hints = WebAppManifests.PageHints(
            title = probe.title,
            appTitle = probe.appTitle.ifBlank { null },
            themeColor = probe.theme.takeIf { it.isNotBlank() }?.let { Tab.parseCssColor(it) ?: WebAppManifests.parseColor(it) },
            capable = probe.capable,
            // iOS looks for /apple-touch-icon.png even when a page doesn't name one.
            touchIcons = icons(probe.touch) + ManifestIcon("$origin/apple-touch-icon.png", 180, maskable = false),
            icons = icons(probe.icons),
        )
        val fromManifest = probe.manifest?.let { url ->
            WebAppIcons.fetchText(url, cookiesFor(url))?.let { WebAppManifests.parse(it, url, pageUrl, hints) }
        }
        val manifest = fromManifest ?: WebAppManifests.fromPage(pageUrl, hints)
        if (manifest == null) {
            withContext(Dispatchers.Main) { fail(next) }
            return
        }

        var icon: Bitmap? = null
        for (candidate in WebAppManifests.iconCandidates(fromManifest, hints).take(8)) {
            if (offer !== next) return
            val bmp = WebAppIcons.fetch(candidate.url, cookiesFor(candidate.url)) ?: continue
            if (minOf(bmp.width, bmp.height) < 48) continue
            icon = WebAppIcons.render(bmp, candidate.maskable, manifest.themeColor)
            break
        }
        if (icon == null) {
            val favicon = Favicons.cached(pageUrl) ?: pageIcon
            icon = if (favicon != null && minOf(favicon.width, favicon.height) >= 64) {
                WebAppIcons.render(favicon, maskable = false, themeColor = manifest.themeColor)
            } else {
                WebAppIcons.letter(manifest.shortName ?: manifest.name, manifest.themeColor)
            }
        }
        withContext(Dispatchers.Main) {
            if (offer !== next) return@withContext
            next.manifest = manifest
            next.icon = icon
            next.name = labelFor(manifest)
        }
    }

    private fun fail(next: InstallOffer) {
        if (offer !== next) return
        offer = null
        answerPage(next, accepted = false)
        browser.say("Couldn't add this page")
    }

    fun dismiss() {
        val current = offer ?: return
        offer = null
        answerPage(current, accepted = false)
    }

    /** Pins the shortcut. The launcher asks the person to confirm and says so when it's done. */
    fun confirm() {
        val current = offer ?: return
        val manifest = current.manifest ?: return
        val icon = current.icon ?: return
        offer = null
        val label = current.name.trim().ifEmpty { labelFor(manifest) }

        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
            answerPage(current, accepted = false)
            browser.say("Your home screen can't add apps")
            return
        }
        val now = System.currentTimeMillis()
        val app = WebApp(
            id = manifest.id,
            name = label,
            startUrl = manifest.startUrl,
            scope = manifest.scope,
            display = manifest.display.css,
            themeColor = manifest.themeColor,
            backgroundColor = manifest.backgroundColor,
            orientation = manifest.orientation,
            manifestUrl = manifest.manifestUrl,
            shareTarget = manifest.shareTarget,
            addedMs = now,
            checkedMs = now,
        )
        val intent = if (manifest.display.isApp) {
            WebApps.save(app)
            saveIcon(app.key, icon)
            WebAppActivity.launchIntent(context, app)
        } else {
            Intent(Intent.ACTION_VIEW, Uri.parse(manifest.startUrl)).setClass(context, MainActivity::class.java)
        }
        val info = ShortcutInfoCompat.Builder(context, app.key)
            .setShortLabel(label)
            .setLongLabel(label)
            .setIcon(IconCompat.createWithAdaptiveBitmap(icon))
            .setIntent(intent)
            .build()

        val pinned = runCatching {
            ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED).any { it.id == app.key }
        }.getOrDefault(false)
        if (pinned) {
            // Already on the home screen: bring its icon and name up to date instead of adding a copy.
            runCatching { ShortcutManagerCompat.updateShortcuts(context, listOf(info)) }
            syncShares()
            browser.say("Already on your Home Screen")
            answerPage(current, accepted = true)
            return
        }
        val callback = PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION_PINNED).setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val asked = runCatching { ShortcutManagerCompat.requestPinShortcut(context, info, callback.intentSender) }.getOrDefault(false)
        if (!asked) browser.say("Couldn't add this page")
        answerPage(current, accepted = asked)
    }

    /** Settles a page's own install button (its `beforeinstallprompt` event), if it started this. */
    private fun answerPage(offer: InstallOffer, accepted: Boolean) {
        if (!offer.fromPage) return
        val wv = browser.tabs.firstOrNull { it.id == offer.tabId }?.webView ?: return
        val outcome = if (accepted) "accepted" else "dismissed"
        wv.evaluateJavascript("window.__searchInstallChoice && window.__searchInstallChoice('$outcome')", null)
    }

    private fun saveIcon(key: String, icon: Bitmap) {
        val bytes = ByteArrayOutputStream().also { icon.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        Store.writeAtomicAsync(WebApps.iconFile(key)) { bytes }
    }

    companion object {
        private const val ACTION_PINNED = "com.searchbrowser.android.WEB_APP_PINNED"

        /** Launchers fit about a dozen characters under an icon; a manifest's short_name is made for that. */
        fun labelFor(manifest: WebAppManifest): String =
            manifest.shortName?.takeIf { manifest.name.length > 12 } ?: manifest.name

        /** Whether the page names a manifest: marks the menu item "Install App". Returns "true"/"false". */
        const val HAS_MANIFEST_SCRIPT = "!!document.querySelector('link[rel~=\"manifest\" i]')"

        private val PROBE_SCRIPT = """
            (function(){
              function abs(h){ try { return h ? new URL(h, document.baseURI).href : null; } catch (e) { return null; } }
              function meta(n){ var e = document.querySelector('meta[name="' + n + '"]'); return e ? (e.getAttribute('content') || '') : ''; }
              var theme = '';
              var metas = document.querySelectorAll('meta[name="theme-color"]');
              for (var i = 0; i < metas.length; i++) {
                var media = metas[i].getAttribute('media');
                if (!media || matchMedia(media).matches) { theme = metas[i].getAttribute('content') || ''; break; }
              }
              if (theme) {
                var pen = document.createElement('canvas').getContext('2d');
                pen.fillStyle = '#010203'; pen.fillStyle = theme;
                theme = pen.fillStyle === '#010203' ? '' : pen.fillStyle;
              }
              var touch = [], icons = [];
              document.querySelectorAll('link[rel][href]').forEach(function(l){
                var rel = (l.getAttribute('rel') || '').toLowerCase().split(/\s+/);
                var item = { url: abs(l.getAttribute('href')) || '', sizes: (l.getAttribute('sizes') || '').toLowerCase(), type: (l.getAttribute('type') || '').toLowerCase() };
                if (rel.indexOf('apple-touch-icon') >= 0 || rel.indexOf('apple-touch-icon-precomposed') >= 0) touch.push(item);
                else if (rel.indexOf('icon') >= 0) icons.push(item);
              });
              var manifest = document.querySelector('link[rel~="manifest" i]');
              return JSON.stringify({
                url: location.href,
                manifest: manifest ? abs(manifest.getAttribute('href')) : null,
                title: document.title || '',
                appTitle: meta('apple-mobile-web-app-title') || meta('application-name'),
                theme: theme,
                capable: meta('apple-mobile-web-app-capable') === 'yes' || meta('mobile-web-app-capable') === 'yes',
                touch: touch,
                icons: icons
              });
            })()
        """.trimIndent()

        /**
         * Gives pages the `beforeinstallprompt` event Chrome sends installable sites, so a site's
         * own "Install" button opens this dialog. Only in normal tabs, only in the top frame, only
         * for pages with a manifest, and only when the site isn't installed already.
         */
        val INSTALL_PROMPT_SCRIPT = """
            (function(){
              if (window.top !== window || window.__searchInstallPrompt) return;
              window.__searchInstallPrompt = true;
              function offer(){
                if (!document.querySelector('link[rel~="manifest" i]') || typeof SearchInstallBridge === 'undefined') return;
                var settle;
                var choice = new Promise(function(resolve){ settle = resolve; });
                var asked = false;
                var event = new Event('beforeinstallprompt', { cancelable: true });
                event.platforms = ['web'];
                event.userChoice = choice;
                event.prompt = function(){
                  if (asked) return Promise.reject(new DOMException('The prompt() method can only be called once.', 'InvalidStateError'));
                  asked = true;
                  window.__searchInstallChoice = function(outcome){
                    window.__searchInstallChoice = null;
                    settle({ outcome: outcome, platform: 'web' });
                    if (outcome === 'accepted') setTimeout(function(){ window.dispatchEvent(new Event('appinstalled')); }, 0);
                  };
                  SearchInstallBridge.prompt();
                  return choice;
                };
                window.dispatchEvent(event);
              }
              if (document.readyState === 'complete') setTimeout(offer, 0);
              else window.addEventListener('load', function(){ setTimeout(offer, 0); });
            })();
        """.trimIndent()
    }
}
