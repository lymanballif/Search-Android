package com.searchbrowser.android.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.Base64
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Fetches a web app's icons and turns them into Android adaptive icons, so the home screen
 * shows the app's own icon in the launcher's shape instead of a small picture on a white disc.
 *
 * An adaptive icon is a 108dp layer of which the launcher shows the middle 72dp, cut to its
 * mask; anything inside the middle 66dp circle is always visible.
 */
object WebAppIcons {
    /** Full adaptive layer, in pixels (108dp at the densest launcher scale). */
    const val SIZE = 432
    private const val VIEWPORT = SIZE * 72 / 108
    private const val INSET = (SIZE - VIEWPORT) / 2
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /** Downloads and decodes an icon (http(s) or data: URL). Off the main thread. */
    fun fetch(url: String, cookies: String?): Bitmap? {
        val bytes = when {
            url.startsWith("data:", ignoreCase = true) -> decodeDataUrl(url)
            else -> fetchBytes(url, cookies, MAX_BYTES)
        } ?: return null
        return decode(bytes)
    }

    /** Downloads text such as a manifest. Off the main thread. */
    fun fetchText(url: String, cookies: String?): String? =
        fetchBytes(url, cookies, 512 * 1024)?.toString(Charsets.UTF_8)

    private fun fetchBytes(url: String, cookies: String?, limit: Int): ByteArray? = runCatching {
        var target = URL(url)
        var sendCookies = !cookies.isNullOrBlank()
        repeat(6) {
            val conn = (target.openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 10000
                // Redirects are followed here, so the page's cookies never go to another site.
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", USER_AGENT)
                if (sendCookies) setRequestProperty("Cookie", cookies)
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val next = URL(target, conn.getHeaderField("Location") ?: return@runCatching null)
                    if (next.protocol !in setOf("http", "https")) return@runCatching null
                    if (!next.host.equals(target.host, ignoreCase = true) || next.protocol != target.protocol) sendCookies = false
                    target = next
                    return@repeat
                }
                if (code !in 200..299) return@runCatching null
                return@runCatching conn.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > limit) return@runCatching null
                    }
                    out.toByteArray()
                }
            } finally {
                conn.disconnect()
            }
        }
        null
    }.getOrNull()

    private fun decodeDataUrl(url: String): ByteArray? = runCatching {
        val comma = url.indexOf(',')
        if (comma < 0) return null
        val meta = url.substring(0, comma)
        val data = url.substring(comma + 1)
        if (meta.endsWith(";base64", ignoreCase = true)) Base64.decode(data, Base64.DEFAULT)
        else java.net.URLDecoder.decode(data, "UTF-8").toByteArray()
    }.getOrNull()

    private fun decode(bytes: ByteArray): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= SIZE) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    /**
     * The adaptive layer for [source]. A maskable icon is made to be cut to any shape, so it
     * fills the visible area. Any other icon is checked: a full-bleed square (like an Apple touch
     * icon) fills it on its own edge colour; a shape with transparent edges is centred inside the
     * always-visible circle on a plain background.
     */
    fun render(source: Bitmap, maskable: Boolean, themeColor: Int?): Bitmap {
        val out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val look = Look.of(source)
        val viewport = Rect(INSET, INSET, INSET + VIEWPORT, INSET + VIEWPORT)

        if (maskable || look.fullBleed) {
            canvas.drawColor(look.edge)
            canvas.drawBitmap(source, null, viewport, paint)
            return out
        }

        val background = when {
            !look.light -> Color.WHITE
            themeColor != null && luminance(themeColor) < 0.6f -> themeColor
            else -> Color.rgb(32, 33, 36)
        }
        canvas.drawColor(background)
        val content = look.content
        val side = SIZE * 52f / 108f
        val scale = side / max(content.width(), content.height()).coerceAtLeast(1)
        val w = content.width() * scale
        val h = content.height() * scale
        val dst = RectF((SIZE - w) / 2f, (SIZE - h) / 2f, (SIZE + w) / 2f, (SIZE + h) / 2f)
        canvas.drawBitmap(source, content, dst, paint)
        return out
    }

    /** A letter on a colour, for sites with no usable icon at all. */
    fun letter(name: String, color: Int?): Bitmap {
        val background = color ?: PALETTE[Math.floorMod(name.lowercase().hashCode(), PALETTE.size)]
        val out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(background)
        val glyph = name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = if (luminance(background) > 0.6f) Color.rgb(32, 33, 36) else Color.WHITE
            textSize = SIZE * 0.30f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val y = SIZE / 2f - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(glyph, SIZE / 2f, y, paint)
        return out
    }

    /** What a launcher shows of [adaptive], as a rounded square: for previews, Recents and the splash. */
    fun visible(adaptive: Bitmap, sizePx: Int = 192): Bitmap {
        val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val radius = sizePx * 0.24f
        val clip = Path().apply { addRoundRect(RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), radius, radius, Path.Direction.CW) }
        canvas.clipPath(clip)
        val src = Rect(INSET, INSET, INSET + VIEWPORT, INSET + VIEWPORT)
        canvas.drawBitmap(adaptive, src, Rect(0, 0, sizePx, sizePx), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        return out
    }

    fun luminance(color: Int): Float =
        (0.2126f * Color.red(color) + 0.7152f * Color.green(color) + 0.0722f * Color.blue(color)) / 255f

    private val PALETTE = intArrayOf(
        Color.rgb(26, 115, 232), Color.rgb(217, 48, 37), Color.rgb(24, 128, 56), Color.rgb(227, 116, 0),
        Color.rgb(161, 66, 244), Color.rgb(0, 137, 123), Color.rgb(95, 99, 104), Color.rgb(194, 24, 91),
    )

    /** A cheap look at an icon on a small copy: its edges, its content box and how light it is. */
    private class Look(val fullBleed: Boolean, val edge: Int, val content: Rect, val light: Boolean) {
        companion object {
            fun of(source: Bitmap): Look {
                val n = 48
                val small = Bitmap.createScaledBitmap(source, n, n, true)
                val px = IntArray(n * n)
                small.getPixels(px, 0, n, 0, 0, n, n)
                if (small !== source) small.recycle()

                var opaqueEdge = 0
                var edgeCount = 0
                var r = 0L
                var g = 0L
                var b = 0L
                for (i in 0 until n) for (j in 0 until n) {
                    if (i != 0 && j != 0 && i != n - 1 && j != n - 1) continue
                    val c = px[j * n + i]
                    edgeCount++
                    if (Color.alpha(c) > 200) {
                        opaqueEdge++
                        r += Color.red(c); g += Color.green(c); b += Color.blue(c)
                    }
                }
                val fullBleed = opaqueEdge >= edgeCount * 0.9
                val edge = if (opaqueEdge > 0) Color.rgb((r / opaqueEdge).toInt(), (g / opaqueEdge).toInt(), (b / opaqueEdge).toInt()) else Color.WHITE

                var minX = n
                var minY = n
                var maxX = -1
                var maxY = -1
                var lum = 0f
                var opaque = 0
                for (y in 0 until n) for (x in 0 until n) {
                    val c = px[y * n + x]
                    if (Color.alpha(c) > 24) {
                        minX = minOf(minX, x); minY = minOf(minY, y); maxX = maxOf(maxX, x); maxY = maxOf(maxY, y)
                        lum += luminance(c)
                        opaque++
                    }
                }
                val content = if (maxX < 0) {
                    Rect(0, 0, source.width, source.height)
                } else {
                    val sx = source.width / n.toFloat()
                    val sy = source.height / n.toFloat()
                    Rect(
                        (minX * sx).roundToInt(), (minY * sy).roundToInt(),
                        ((maxX + 1) * sx).roundToInt().coerceAtMost(source.width),
                        ((maxY + 1) * sy).roundToInt().coerceAtMost(source.height),
                    )
                }
                val light = opaque > 0 && lum / opaque > 0.85f
                return Look(fullBleed, edge, content, light)
            }
        }
    }
}
