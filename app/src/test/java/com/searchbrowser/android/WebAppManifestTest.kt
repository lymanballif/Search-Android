package com.searchbrowser.android

import com.searchbrowser.android.data.ManifestIcon
import com.searchbrowser.android.data.WebAppDisplay
import com.searchbrowser.android.data.WebAppManifests
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebAppManifestTest {

    private val page = "https://app.example.com/inbox/today?x=1#top"
    private val manifestUrl = "https://app.example.com/static/app.webmanifest"

    @Test
    fun readsAFullManifest() {
        val m = WebAppManifests.parse(
            """
            {
              "name": "Example Mail for Teams",
              "short_name": "Mail",
              "start_url": "/inbox/?source=pwa",
              "scope": "/inbox/",
              "display": "standalone",
              "theme_color": "#1a73e8",
              "background_color": "white",
              "orientation": "portrait",
              "icons": [
                { "src": "icons/192.png", "sizes": "192x192", "type": "image/png" },
                { "src": "icons/mask.png", "sizes": "512x512", "purpose": "maskable" },
                { "src": "icons/logo.svg", "sizes": "any", "type": "image/svg+xml" },
                { "src": "icons/mono.png", "sizes": "512x512", "purpose": "monochrome" }
              ]
            }
            """.trimIndent(),
            manifestUrl,
            page,
        )
        assertNotNull(m)
        m!!
        assertEquals("Example Mail for Teams", m.name)
        assertEquals("Mail", m.shortName)
        assertEquals("https://app.example.com/inbox/?source=pwa", m.startUrl)
        assertEquals("https://app.example.com/inbox/", m.scope)
        assertEquals(m.startUrl, m.id)
        assertEquals(WebAppDisplay.STANDALONE, m.display)
        assertEquals(0xFF1A73E8.toInt(), m.themeColor)
        assertEquals(0xFFFFFFFF.toInt(), m.backgroundColor)
        assertEquals("portrait", m.orientation)
        // SVG and monochrome-only icons can't be used; relative sources resolve against the manifest.
        assertEquals(
            listOf("https://app.example.com/static/icons/192.png", "https://app.example.com/static/icons/mask.png"),
            m.icons.map { it.url },
        )
        // A maskable icon comes first: it fills the launcher's shape.
        val best = WebAppManifests.iconCandidates(m, WebAppManifests.PageHints()).first()
        assertTrue(best.maskable)
        assertEquals(512, best.size)
    }

    @Test
    fun aManifestCanNotPointTheAppAtAnotherSite() {
        val m = WebAppManifests.parse(
            """{ "name": "Trap", "start_url": "https://evil.example.net/", "scope": "https://evil.example.net/", "id": "https://evil.example.net/x", "display": "standalone" }""",
            manifestUrl,
            page,
        )!!
        // The start falls back to the page, the scope to its folder, the id to the start.
        assertEquals("https://app.example.com/inbox/today?x=1", m.startUrl)
        assertEquals("https://app.example.com/inbox/", m.scope)
        assertEquals(m.startUrl, m.id)
    }

    @Test
    fun scopeMustContainTheStart() {
        val m = WebAppManifests.parse(
            """{ "name": "A", "start_url": "/app/home", "scope": "/admin/", "display": "fullscreen" }""",
            manifestUrl,
            page,
        )!!
        assertEquals("https://app.example.com/app/", m.scope)
        assertEquals(WebAppDisplay.FULLSCREEN, m.display)
    }

    @Test
    fun displayOverrideAndDefaults() {
        val overridden = WebAppManifests.parse(
            """{ "name": "A", "display": "browser", "display_override": ["window-controls-overlay", "minimal-ui"] }""",
            manifestUrl,
            page,
        )!!
        assertEquals(WebAppDisplay.MINIMAL_UI, overridden.display)
        // No display at all means "browser": a shortcut that opens in a tab.
        val plain = WebAppManifests.parse("""{ "short_name": "Only short" }""", manifestUrl, page)!!
        assertEquals(WebAppDisplay.BROWSER, plain.display)
        assertEquals("Only short", plain.name)
        // Not JSON, or not an object: no manifest.
        assertNull(WebAppManifests.parse("<html>", manifestUrl, page))
        assertNull(WebAppManifests.parse("[1,2]", manifestUrl, page))
    }

    @Test
    fun idIsResolvedAgainstTheOrigin() {
        val m = WebAppManifests.parse(
            """{ "name": "A", "id": "mail-app", "start_url": "/inbox/" }""",
            manifestUrl,
            page,
        )!!
        assertEquals("https://app.example.com/mail-app", m.id)
    }

    @Test
    fun scopeMatchingIsAPrefixOnTheSameOrigin() {
        val scope = "https://app.example.com/inbox/"
        assertTrue(WebAppManifests.within("https://app.example.com/inbox/", scope))
        assertTrue(WebAppManifests.within("https://app.example.com/inbox/42?q=1#m", scope))
        assertFalse(WebAppManifests.within("https://app.example.com/", scope))
        assertFalse(WebAppManifests.within("https://app.example.com/inboxes", "https://app.example.com/inbox/"))
        assertFalse(WebAppManifests.within("http://app.example.com/inbox/", scope))
        assertFalse(WebAppManifests.within("https://evil.example.com/inbox/", scope))
        assertFalse(WebAppManifests.within("https://app.example.com:8443/inbox/", scope))
        assertTrue(WebAppManifests.within("https://app.example.com:443/inbox/x", scope))
    }

    @Test
    fun pagesWithoutAManifest() {
        val asks = WebAppManifests.fromPage(page, WebAppManifests.PageHints(title = "Inbox", appTitle = "Mail", capable = true))!!
        assertEquals("Mail", asks.name)
        assertEquals(WebAppDisplay.STANDALONE, asks.display)
        val plain = WebAppManifests.fromPage(page, WebAppManifests.PageHints(title = "  Some   article  "))!!
        assertEquals("Some article", plain.name)
        assertEquals(WebAppDisplay.BROWSER, plain.display)
        assertFalse(plain.display.isApp)
    }

    @Test
    fun iconsAreRankedBestFirst() {
        val hints = WebAppManifests.PageHints(
            touchIcons = listOf(ManifestIcon("https://a/touch.png", 180, false)),
            icons = listOf(ManifestIcon("https://a/fav16.png", 16, false), ManifestIcon("https://a/fav96.png", 96, false)),
        )
        val m = WebAppManifests.parse(
            """{ "name": "A", "icons": [ {"src": "/48.png", "sizes": "48x48"}, {"src": "/512.png", "sizes": "512x512"}, {"src": "/192.png", "sizes": "192x192"}, {"src": "/2048.png", "sizes": "2048x2048"} ] }""",
            "https://a/manifest.json",
            "https://a/",
        )!!
        val order = WebAppManifests.iconCandidates(m, hints).map { it.url.substringAfterLast('/') }
        assertEquals(listOf("512.png", "192.png", "2048.png", "48.png", "touch.png", "fav96.png", "fav16.png"), order)
        assertEquals(512, WebAppManifests.largestSize("192x192 512x512"))
        assertEquals(ManifestIcon.ANY_SIZE, WebAppManifests.largestSize("any"))
        assertEquals(0, WebAppManifests.largestSize("big"))
    }

    @Test
    fun cssColours() {
        assertEquals(0xFF112233.toInt(), WebAppManifests.parseColor("#123"))
        assertEquals(0xFF112233.toInt(), WebAppManifests.parseColor("#112233cc"))
        assertEquals(0xFF0A141E.toInt(), WebAppManifests.parseColor("rgb(10, 20, 30)"))
        assertEquals(0xFF0A141E.toInt(), WebAppManifests.parseColor("rgba(10 20 30 / 50%)"))
        assertEquals(0xFF000000.toInt(), WebAppManifests.parseColor(" Black "))
        assertNull(WebAppManifests.parseColor("#12"))
        assertNull(WebAppManifests.parseColor("papayawhipish"))
    }
}
