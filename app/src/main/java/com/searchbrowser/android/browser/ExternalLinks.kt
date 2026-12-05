package com.searchbrowser.android.browser

import android.content.Intent
import android.net.Uri

/**
 * Builds the Intent for a link a page asks another app to open. Like other browsers, a page may
 * only reach exported activities that accept BROWSABLE links: it can't name a component,
 * hand out URI permissions or attach clip data.
 */
internal object ExternalLinks {
    private const val FALLBACK_EXTRA = "browser_fallback_url"

    private const val GRANT_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or
        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION

    fun intentFor(uri: Uri): Intent? {
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme in blockedSchemes) return null
        val intent = if (scheme == "intent") {
            runCatching { Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME) }.getOrNull() ?: return null
        } else {
            Intent(Intent.ACTION_VIEW, uri)
        }
        sanitize(intent)
        intent.selector?.let(::sanitize)
        return intent
    }

    /** The http(s) page an intent:// link names for when no app can open it. */
    fun fallbackUrl(intent: Intent): String? {
        val url = runCatching { intent.getStringExtra(FALLBACK_EXTRA) }.getOrNull() ?: return null
        val scheme = runCatching { Uri.parse(url).scheme?.lowercase() }.getOrNull()
        return url.takeIf { scheme == "http" || scheme == "https" }
    }

    private fun sanitize(intent: Intent) {
        intent.component = null
        intent.clipData = null
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        intent.flags = (intent.flags and GRANT_FLAGS.inv() and ALLOWED_FLAGS) or Intent.FLAG_ACTIVITY_NEW_TASK
    }

    // Launch flags a page may keep; everything else (including grant and task-hijacking flags) is dropped.
    private const val ALLOWED_FLAGS = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT

    // Schemes that would reach the browser's own files or other apps' private data.
    private val blockedSchemes = setOf("javascript", "content", "file", "android-app", "chrome", "filesystem")
}
