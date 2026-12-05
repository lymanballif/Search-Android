package com.searchbrowser.android.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/** How an installed web app wants to be shown, from the manifest's `display` (and `display_override`). */
enum class WebAppDisplay(val css: String) {
    FULLSCREEN("fullscreen"),
    STANDALONE("standalone"),
    MINIMAL_UI("minimal-ui"),
    BROWSER("browser");

    /** Shown in its own window, not as a browser tab. */
    val isApp: Boolean get() = this != BROWSER

    companion object {
        fun of(value: String?): WebAppDisplay? = entries.firstOrNull { it.css == value?.trim()?.lowercase(Locale.ROOT) }
    }
}

/** One entry of the manifest's `icons`, already resolved to an absolute URL. */
data class ManifestIcon(
    val url: String,
    /** Largest side among `sizes`; [ANY_SIZE] for "any" (vector), 0 when not given. */
    val size: Int,
    val maskable: Boolean,
) {
    companion object {
        const val ANY_SIZE = 4096
    }
}

/** What a page says about itself as an app: its manifest, or failing that its HTML hints. */
data class WebAppManifest(
    val id: String,
    val name: String,
    val shortName: String?,
    val startUrl: String,
    val scope: String,
    val display: WebAppDisplay,
    val themeColor: Int?,
    val backgroundColor: Int?,
    val orientation: String?,
    val icons: List<ManifestIcon>,
    val manifestUrl: String?,
    val shareTarget: WebAppShareTarget? = null,
)

/**
 * The manifest's `share_target` (https://w3c.github.io/web-share-target/): where shared text and
 * files go. Each parameter field holds the form field name the site asked for, or null.
 */
@Serializable
data class WebAppShareTarget(
    val action: String,
    val post: Boolean = false,
    val multipart: Boolean = false,
    val title: String? = null,
    val text: String? = null,
    val url: String? = null,
    val files: List<WebAppShareFiles> = emptyList(),
) {
    /** Takes shared text (or a shared link). */
    val takesText: Boolean get() = title != null || text != null || url != null
}

/** One `params.files` entry: a form field and the file types it takes (MIME types or ".ext"). */
@Serializable
data class WebAppShareFiles(val name: String, val accept: List<String>)

/** An app installed on the home screen. The shortcut carries only [id]; everything else lives here. */
@Serializable
data class WebApp(
    val id: String,
    val name: String,
    val startUrl: String,
    val scope: String,
    val display: String = WebAppDisplay.STANDALONE.css,
    val themeColor: Int? = null,
    val backgroundColor: Int? = null,
    val orientation: String? = null,
    val manifestUrl: String? = null,
    val shareTarget: WebAppShareTarget? = null,
    val addedMs: Long = 0L,
    val checkedMs: Long = 0L,
) {
    val displayMode: WebAppDisplay get() = WebAppDisplay.of(display) ?: WebAppDisplay.STANDALONE
    /** Name for the shortcut, the icon file and Recents. */
    val key: String get() = WebApps.keyFor(id)
}

/**
 * Reads web app manifests the way browsers do (https://www.w3.org/TR/appmanifest/), with the
 * defaults and same-origin rules that keep a manifest from pointing an app at someone else's site.
 * Pure Kotlin on java.net.URI so it can be tested off the device.
 */
object WebAppManifests {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Page hints used when there is no manifest (or as its fallbacks), read by the install probe. */
    data class PageHints(
        val title: String? = null,
        val appTitle: String? = null,
        val themeColor: Int? = null,
        val capable: Boolean = false,
        val touchIcons: List<ManifestIcon> = emptyList(),
        val icons: List<ManifestIcon> = emptyList(),
    )

    fun parse(text: String, manifestUrl: String, documentUrl: String, hints: PageHints = PageHints()): WebAppManifest? {
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
        val base = uri(manifestUrl) ?: return null
        val document = uri(documentUrl)?.withoutFragment() ?: return null

        // start_url must be on the page's origin; otherwise the page itself is the start.
        val start = root.string("start_url")?.let { resolve(base, it) }?.withoutFragment()
            ?.takeIf { sameOrigin(it, document) } ?: document

        // scope must be on the start's origin and contain it; otherwise the start's folder.
        val scope = root.string("scope")?.let { resolve(base, it) }?.withoutQueryOrFragment()
            ?.takeIf { sameOrigin(it, start) && within(start.toString(), it.toString()) }
            ?: defaultScope(start)

        // id is resolved against the start's origin and defaults to the start.
        val id = root.string("id")?.let { resolve(origin(start), it) }?.withoutFragment()
            ?.takeIf { sameOrigin(it, start) } ?: start

        val override = (root["display_override"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let(WebAppDisplay::of) }
            ?.firstOrNull()
        val display = override ?: WebAppDisplay.of(root.string("display")) ?: WebAppDisplay.BROWSER

        val name = root.string("name")?.clean() ?: root.string("short_name")?.clean()
            ?: hints.appTitle?.clean() ?: hints.title?.clean() ?: start.host ?: return null
        val shortName = root.string("short_name")?.clean()

        val icons = (root["icons"] as? JsonArray).orEmpty().mapNotNull { element ->
            val icon = element as? JsonObject ?: return@mapNotNull null
            val src = icon.string("src") ?: return@mapNotNull null
            val type = icon.string("type")?.lowercase(Locale.ROOT)
            val url = resolve(base, src)?.toString() ?: return@mapNotNull null
            if (!usableIconUrl(url) || type == "image/svg+xml" || url.substringBefore('?').endsWith(".svg", true)) {
                return@mapNotNull null
            }
            val purposes = (icon.string("purpose") ?: "any").lowercase(Locale.ROOT).split(' ', '\t').filter { it.isNotBlank() }
            val maskable = "maskable" in purposes
            if (!maskable && "any" !in purposes) return@mapNotNull null // monochrome only
            ManifestIcon(url, largestSize(icon.string("sizes")), maskable)
        }

        return WebAppManifest(
            id = id.toString(),
            name = name,
            shortName = shortName,
            startUrl = start.toString(),
            scope = scope.toString(),
            display = display,
            themeColor = root.string("theme_color")?.let(::parseColor) ?: hints.themeColor,
            backgroundColor = root.string("background_color")?.let(::parseColor),
            orientation = root.string("orientation")?.lowercase(Locale.ROOT),
            icons = icons,
            manifestUrl = base.toString(),
            shareTarget = (root["share_target"] as? JsonObject)?.let { shareTarget(it, base, scope) },
        )
    }

    /**
     * Reads `share_target` as Chrome does: the action must be inside the app's scope; GET takes
     * only text; files need POST with multipart/form-data. Anything invalid drops the target.
     */
    private fun shareTarget(root: JsonObject, base: URI, scope: URI): WebAppShareTarget? {
        val action = root.string("action")?.let { resolve(base, it) }?.withoutFragment() ?: return null
        if (!within(action.toString(), scope.toString())) return null
        val post = when (root.string("method")?.uppercase(Locale.ROOT) ?: "GET") {
            "GET" -> false
            "POST" -> true
            else -> return null
        }
        val multipart = when (root.string("enctype")?.lowercase(Locale.ROOT) ?: "application/x-www-form-urlencoded") {
            "application/x-www-form-urlencoded" -> false
            "multipart/form-data" -> true
            else -> return null
        }
        if (multipart && !post) return null
        val params = root["params"] as? JsonObject ?: return null
        val files = when (val raw = params["files"]) {
            is JsonObject -> listOf(raw)
            is JsonArray -> raw.mapNotNull { it as? JsonObject }
            else -> emptyList()
        }.mapNotNull { entry ->
            val name = entry.string("name") ?: return@mapNotNull null
            val accept = when (val a = entry["accept"]) {
                is JsonPrimitive -> listOfNotNull(a.contentOrNull)
                is JsonArray -> a.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                else -> emptyList()
            }.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
            if (accept.isEmpty()) null else WebAppShareFiles(name, accept)
        }
        if (files.isNotEmpty() && !multipart) return null
        val target = WebAppShareTarget(
            action = action.toString(),
            post = post,
            multipart = multipart,
            title = params.string("title"),
            text = params.string("text"),
            url = params.string("url"),
            files = files,
        )
        return target.takeIf { it.takesText || it.files.isNotEmpty() }
    }

    /** A page with no (usable) manifest: a shortcut to the page, opened as an app only if it asks to be. */
    fun fromPage(documentUrl: String, hints: PageHints): WebAppManifest? {
        val document = uri(documentUrl)?.withoutFragment() ?: return null
        val display = if (hints.capable) WebAppDisplay.STANDALONE else WebAppDisplay.BROWSER
        return WebAppManifest(
            id = document.toString(),
            name = hints.appTitle?.clean() ?: hints.title?.clean() ?: document.host ?: return null,
            shortName = null,
            startUrl = document.toString(),
            scope = defaultScope(document).toString(),
            display = display,
            themeColor = hints.themeColor,
            backgroundColor = null,
            orientation = null,
            icons = emptyList(),
            manifestUrl = null,
        )
    }

    /**
     * Icons to try, best first: a maskable icon fills the launcher's shape; otherwise the
     * manifest's other icons, then the page's touch icons, then its favicons. Bigger is better
     * up to what a launcher can show; tiny icons go last.
     */
    fun iconCandidates(manifest: WebAppManifest?, hints: PageHints): List<ManifestIcon> {
        fun ranked(icons: List<ManifestIcon>): List<ManifestIcon> {
            val (big, small) = icons.partition { it.size == 0 || it.size >= MIN_GOOD_ICON }
            // Known sizes closest to the ideal first, then unknown sizes, then small ones biggest first.
            val sized = big.filter { it.size > 0 }.sortedBy { kotlin.math.abs(it.size - IDEAL_ICON) }
            return sized + big.filter { it.size == 0 } + small.sortedByDescending { it.size }
        }
        val fromManifest = manifest?.icons.orEmpty()
        val maskable = ranked(fromManifest.filter { it.maskable && (it.size == 0 || it.size >= MIN_GOOD_ICON) })
        val plain = ranked(fromManifest.filter { !it.maskable })
        return (maskable + plain + ranked(hints.touchIcons) + ranked(hints.icons)).distinctBy { it.url to it.maskable }
    }

    /** Whether [url] is inside [scope]: a plain prefix match, as the spec defines it. */
    fun within(url: String, scope: String): Boolean {
        val target = uri(url)?.withoutFragment() ?: return false
        val area = uri(scope)?.withoutQueryOrFragment() ?: return false
        if (!sameOrigin(target, area)) return false
        val path = target.rawPath.orEmpty().ifEmpty { "/" }
        val scopePath = area.rawPath.orEmpty().ifEmpty { "/" }
        return path.startsWith(scopePath)
    }

    /** CSS colours as manifests write them: hex, rgb()/rgba() and the common names. Alpha is dropped. */
    fun parseColor(css: String): Int? {
        val value = css.trim().lowercase(Locale.ROOT)
        if (value.startsWith("#")) {
            val hex = value.drop(1)
            val full = when (hex.length) {
                3, 4 -> hex.take(3).map { "$it$it" }.joinToString("")
                6, 8 -> hex.take(6)
                else -> return null
            }
            val rgb = full.toIntOrNull(16) ?: return null
            return (0xFF shl 24) or rgb
        }
        if (value.startsWith("rgb")) {
            val inside = value.substringAfter('(', "").substringBefore(')', "")
            val parts = inside.split(',', ' ', '/').filter { it.isNotBlank() }.take(3)
            if (parts.size < 3) return null
            val channels = parts.map { part ->
                val n = part.removeSuffix("%").toFloatOrNull() ?: return null
                (if (part.endsWith("%")) n * 2.55f else n).toInt().coerceIn(0, 255)
            }
            return (0xFF shl 24) or (channels[0] shl 16) or (channels[1] shl 8) or channels[2]
        }
        return NAMED[value]
    }

    private val NAMED = mapOf(
        "white" to 0xFFFFFFFF.toInt(), "black" to 0xFF000000.toInt(), "red" to 0xFFFF0000.toInt(),
        "green" to 0xFF008000.toInt(), "blue" to 0xFF0000FF.toInt(), "yellow" to 0xFFFFFF00.toInt(),
        "orange" to 0xFFFFA500.toInt(), "purple" to 0xFF800080.toInt(), "gray" to 0xFF808080.toInt(),
        "grey" to 0xFF808080.toInt(), "navy" to 0xFF000080.toInt(), "teal" to 0xFF008080.toInt(),
        "silver" to 0xFFC0C0C0.toInt(), "maroon" to 0xFF800000.toInt(),
    )

    internal fun largestSize(sizes: String?): Int {
        if (sizes.isNullOrBlank()) return 0
        return sizes.lowercase(Locale.ROOT).split(' ', '\t').filter { it.isNotBlank() }.maxOfOrNull { token ->
            if (token == "any") ManifestIcon.ANY_SIZE
            else token.split('x').mapNotNull { it.toIntOrNull() }.takeIf { it.size == 2 }?.max() ?: 0
        } ?: 0
    }

    fun usableIconUrl(url: String): Boolean {
        val scheme = url.substringBefore(':').lowercase(Locale.ROOT)
        return scheme == "https" || scheme == "http" || (scheme == "data" && url.startsWith("data:image/", true))
    }

    private const val MIN_GOOD_ICON = 144
    private const val IDEAL_ICON = 512

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun String.clean(): String? = replace(Regex("\\s+"), " ").trim().takeIf { it.isNotEmpty() }?.take(80)

    internal fun uri(value: String): URI? = runCatching { URI(value.trim()) }.getOrNull()
        ?.takeIf { it.isAbsolute && (it.scheme.equals("http", true) || it.scheme.equals("https", true)) && !it.host.isNullOrEmpty() }

    private fun resolve(base: URI, ref: String): URI? = runCatching { base.resolve(ref.trim()) }.getOrNull()
        ?.takeIf { it.isAbsolute && it.scheme.lowercase(Locale.ROOT) in setOf("http", "https", "data") }

    private fun URI.withoutFragment(): URI = if (rawFragment == null) this else URI(toString().substringBefore('#'))

    private fun URI.withoutQueryOrFragment(): URI = URI("$scheme://$rawAuthority${rawPath.orEmpty().ifEmpty { "/" }}")

    private fun origin(u: URI): URI = URI("${u.scheme}://${u.rawAuthority}/")

    private fun port(u: URI): Int = if (u.port != -1) u.port else if (u.scheme.equals("https", true)) 443 else 80

    private fun sameOrigin(a: URI, b: URI): Boolean =
        a.scheme.equals(b.scheme, true) && a.host.equals(b.host, true) && port(a) == port(b)

    private fun defaultScope(start: URI): URI {
        val path = start.rawPath.orEmpty().ifEmpty { "/" }
        return URI("${start.scheme}://${start.rawAuthority}${path.substring(0, path.lastIndexOf('/') + 1)}")
    }
}

/** The installed apps, kept in webapps.json with their rendered icons beside it. */
object WebApps {
    private val listSerializer = ListSerializer(WebApp.serializer())
    private val apps = java.util.concurrent.ConcurrentHashMap<String, WebApp>()
    private val file get() = Store.file("webapps.json")
    val iconFolder: java.io.File get() = java.io.File(Store.folder, "webapps").apply { if (!exists()) mkdirs() }

    fun init() {
        runCatching {
            if (file.exists()) Store.json.decodeFromString(listSerializer, file.readText()).forEach { apps[it.key] = it }
        }
    }

    fun keyFor(id: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
        return "webapp-" + digest.take(10).joinToString("") { "%02x".format(it) }
    }

    fun byKey(key: String?): WebApp? = key?.let { apps[it] }

    fun all(): List<WebApp> = apps.values.sortedBy { it.addedMs }

    /** Forgets an app whose icon left the home screen. */
    fun remove(key: String) {
        if (apps.remove(key) == null) return
        iconFile(key).delete()
        val snapshot = all()
        Store.writeAtomicAsync(file) { Store.json.encodeToString(listSerializer, snapshot).toByteArray() }
    }

    /** The installed app whose scope holds [url], if any (the longest scope wins). */
    fun covering(url: String?): WebApp? {
        if (url.isNullOrBlank()) return null
        return apps.values.filter { it.displayMode.isApp && WebAppManifests.within(url, it.scope) }.maxByOrNull { it.scope.length }
    }

    fun save(app: WebApp) {
        apps[app.key] = app
        val snapshot = all()
        Store.writeAtomicAsync(file) { Store.json.encodeToString(listSerializer, snapshot).toByteArray() }
    }

    fun iconFile(key: String): java.io.File = java.io.File(iconFolder, "$key.png")
}
