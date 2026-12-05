package com.searchbrowser.android.data

import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/** Groups of shared content an installed app can show up for in the share sheet. */
enum class ShareFamily(val category: String) {
    TEXT("com.searchbrowser.android.share.TEXT"),
    IMAGE("com.searchbrowser.android.share.IMAGE"),
    VIDEO("com.searchbrowser.android.share.VIDEO"),
    AUDIO("com.searchbrowser.android.share.AUDIO"),
    FILE("com.searchbrowser.android.share.FILE"),
}

/** What someone shared, already split into the fields a web app asked for. */
data class SharedFields(val title: String?, val text: String?, val url: String?)

/**
 * How shared content becomes the request a web app's `share_target` asks for. Pure Kotlin so it
 * can be tested off the device; the share sheet and the window live in WebAppShares and
 * WebAppActivity.
 */
object WebAppShareForms {

    /** The share sheet groups [target] should appear in. */
    fun families(target: WebAppShareTarget): Set<ShareFamily> {
        val out = mutableSetOf<ShareFamily>()
        if (target.takesText) out += ShareFamily.TEXT
        for (accept in target.files.flatMap { it.accept }) out += familiesOf(accept)
        return out
    }

    private fun familiesOf(accept: String): Set<ShareFamily> {
        val value = accept.trim().lowercase(Locale.ROOT)
        val mime = if (value.startsWith(".")) EXTENSIONS[value.drop(1)] ?: "application/octet-stream" else value
        return when {
            mime == "*/*" || mime == "*" -> setOf(ShareFamily.IMAGE, ShareFamily.VIDEO, ShareFamily.AUDIO, ShareFamily.FILE)
            mime.startsWith("image/") -> setOf(ShareFamily.IMAGE)
            mime.startsWith("video/") -> setOf(ShareFamily.VIDEO)
            mime.startsWith("audio/") -> setOf(ShareFamily.AUDIO)
            else -> setOf(ShareFamily.FILE)
        }
    }

    /** The form field a file of [mime] named [name] goes in, or null when the app doesn't take it. */
    fun fieldFor(target: WebAppShareTarget, mime: String?, name: String?): String? {
        val type = mime?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val fileName = name?.lowercase(Locale.ROOT).orEmpty()
        return target.files.firstOrNull { entry ->
            entry.accept.any { accept ->
                when {
                    accept == "*/*" || accept == "*" -> true
                    accept.startsWith(".") -> fileName.endsWith(accept)
                    accept.endsWith("/*") -> type.startsWith(accept.dropLast(1))
                    else -> type == accept
                }
            }
        }?.name
    }

    /**
     * Android shares a subject and a text, with links usually inside the text. Like Chrome, a link
     * goes to the app's `url` field when it has one, and the rest of the text to `text`.
     */
    fun split(target: WebAppShareTarget, subject: String?, sharedText: String?): SharedFields {
        val text = sharedText?.trim()?.takeIf { it.isNotEmpty() }
        val title = subject?.trim()?.takeIf { it.isNotEmpty() }
        // The link found in the text, without sentence punctuation that follows it.
        val found = text?.let { LINK.find(it)?.value }
        val link = found?.trimEnd('.', ',', ')', ']', '"', '\'')
        var outText = text
        var outUrl: String? = null
        if (target.url != null && link != null) {
            outUrl = link
            outText = text.replace(found, "").replace(Regex("\\s+"), " ").trim().takeIf { it.isNotEmpty() }
        }
        if (target.text == null && outText != null) {
            // No text field: the rest of the text only fits the title.
            return SharedFields(
                title = if (target.title != null) title ?: outText else null,
                text = null,
                url = outUrl,
            )
        }
        return SharedFields(
            title = if (target.title != null) title else null,
            text = if (target.text != null) outText else null,
            url = outUrl,
        )
    }

    /** The form fields in the order the spec lists them, skipping empty ones. */
    fun fields(target: WebAppShareTarget, shared: SharedFields): List<Pair<String, String>> = listOfNotNull(
        target.title?.let { name -> shared.title?.let { name to it } },
        target.text?.let { name -> shared.text?.let { name to it } },
        target.url?.let { name -> shared.url?.let { name to it } },
    )

    fun urlEncoded(fields: List<Pair<String, String>>): String =
        fields.joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }

    /** For GET: the action with its query replaced by the fields. */
    fun getUrl(target: WebAppShareTarget, fields: List<Pair<String, String>>): String {
        val action = URI(target.action)
        val base = "${action.scheme}://${action.rawAuthority}${action.rawPath.orEmpty().ifEmpty { "/" }}"
        return if (fields.isEmpty()) base else "$base?${urlEncoded(fields)}"
    }

    private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")

    private val LINK = Regex("https?://[^\\s<>\"]+", RegexOption.IGNORE_CASE)

    private val EXTENSIONS = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif",
        "webp" to "image/webp", "heic" to "image/heic", "heif" to "image/heif", "avif" to "image/avif",
        "bmp" to "image/bmp", "svg" to "image/svg+xml",
        "mp4" to "video/mp4", "webm" to "video/webm", "mov" to "video/quicktime", "mkv" to "video/x-matroska",
        "3gp" to "video/3gpp", "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "ogg" to "audio/ogg",
        "oga" to "audio/ogg", "wav" to "audio/wav", "flac" to "audio/flac", "aac" to "audio/aac", "opus" to "audio/opus",
    )
}
