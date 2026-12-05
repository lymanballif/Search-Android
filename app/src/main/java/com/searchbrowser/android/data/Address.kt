package com.searchbrowser.android.data

import java.net.URI

/**
 * Exact port of Address.swift: distinguishes URLs from search queries,
 * normalizes hosts, and formats clean display strings.
 */
object Address {
    private val allowedSchemes = setOf("http", "https", "file", "about", "data")

    fun url(typed: String): String? {
        val text = typed.trim()
        if (text.isEmpty() || text.contains(' ')) return null

        val split = text.indexOf("://")
        if (split >= 0) {
            val scheme = text.substring(0, split).lowercase()
            if (scheme !in allowedSchemes) return null
            return text
        }

        val headEnd = text.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) text.length else it }
        val head = text.substring(0, headEnd)
        if (head.contains('@')) return null
        val host = if (head.startsWith('[')) {
            // IPv6 literal, optionally followed by :port.
            val close = head.indexOf(']')
            if (close < 0) return null
            val rest = head.substring(close + 1)
            if (rest.isNotEmpty() && !(rest.startsWith(':') && rest.drop(1).all { it.isDigit() })) return null
            head.substring(0, close + 1)
        } else {
            head.substringBefore(':')
        }
        if (!looksLikeHost(host)) return null

        return (if (isLocal(host)) "http://" else "https://") + text
    }

    /** Hosts on this device or the local network, which rarely serve HTTPS. */
    internal fun isLocal(host: String): Boolean {
        val h = host.lowercase()
        if (h == "localhost" || h.endsWith(".localhost")) return true
        if (h.startsWith('[')) {
            val ip = h.removePrefix("[").removeSuffix("]")
            return ip == "::1" || ip.startsWith("fe80:") || ip.startsWith("fc") || ip.startsWith("fd")
        }
        val octets = ipv4(h) ?: return false
        val (a, b) = octets
        return a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
    }

    private fun ipv4(host: String): List<Int>? {
        val labels = host.split('.')
        if (labels.size != 4) return null
        val octets = labels.map { label -> label.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toIntOrNull() ?: return null }
        return octets.takeIf { it.all { n -> n in 0..255 } }
    }

    private fun isIpv6Literal(host: String): Boolean {
        if (!host.startsWith('[') || !host.endsWith(']')) return false
        val ip = host.substring(1, host.length - 1)
        return ip.count { it == ':' } >= 2 && ip.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' || it == '.' }
    }

    internal fun looksLikeHost(host: String): Boolean {
        if (host.equals("localhost", ignoreCase = true)) return true
        if (isIpv6Literal(host)) return true
        if (ipv4(host) != null) return true
        val labels = host.split('.')
        if (labels.size < 2) return false
        val validLabels = labels.all { label ->
            label.isNotEmpty() &&
                !label.startsWith('-') &&
                !label.endsWith('-') &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }
        if (!validLabels) return false
        val tld = labels.last()
        return tld.length >= 2 && tld.all { it.isLetter() }
    }

    fun pretty(urlString: String): String {
        val uri = runCatching { URI(urlString) }.getOrNull() ?: return urlString
        val host = uri.host?.lowercase() ?: return urlString
        val bare = if (host.startsWith("www.")) host.substring(4) else host
        val path = uri.path ?: ""
        return if (path.isEmpty() || path == "/") bare else bare + path
    }

    /** Just the site domain (without www.): what the Pill shows. */
    fun host(urlString: String): String {
        val uri = runCatching { URI(urlString) }.getOrNull() ?: return urlString
        val host = uri.host?.lowercase() ?: return urlString
        return if (host.startsWith("www.")) host.substring(4) else host
    }

    fun hostOrNull(urlString: String?): String? {
        if (urlString.isNullOrBlank()) return null
        val uri = runCatching { URI(urlString) }.getOrNull() ?: return null
        return uri.host?.lowercase()?.takeIf { it.isNotEmpty() }
    }

    fun destination(typed: String, searchTemplate: String = Prefs.searchTemplate): String? {
        url(typed)?.let { return it }
        return Engine.url(typed, searchTemplate)
    }
}
