package com.searchbrowser.android.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.CookieManager
import android.webkit.URLUtil
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.searchbrowser.android.design.Feel
import com.searchbrowser.android.engine.SearchWebView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

sealed class DownloadShown {
    data object Going : DownloadShown()
    data class Done(val uri: Uri, val fileName: String, val mimeType: String) : DownloadShown()
    data object Failed : DownloadShown()
}

/**
 * In-app coroutine downloader saving directly to Android Downloads (MediaStore on Q+),
 * driving the floating circular progress button matching Downloads.swift.
 */
object Downloads {
    var shown by mutableStateOf<DownloadShown?>(null)
        private set

    var progress by mutableFloatStateOf(0f)
        private set

    private var activeJob: Job? = null
    @Volatile private var activeConnection: HttpURLConnection? = null
    private const val MAX_REDIRECTS = 10
    private var hideJob: Job? = null

    fun start(
        context: Context,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        isPrivate: Boolean = false,
        onFailed: (String) -> Unit,
    ) {
        val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType).ifBlank { "Download" }
        val resolvedMime = mimeType?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        // Profile lookups belong on the main thread; the cookie reads below can run anywhere.
        val cookies = SearchWebView.cookieManager(isPrivate)
        Feel.tick()
        hideJob?.cancel()
        progress = 0.04f
        shown = DownloadShown.Going

        stopActive()
        val job = Store.ioScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            val result = runCatching {
                val conn = open(url, userAgent, cookies) { self?.isActive != true }
                try {
                    val total = conn.contentLengthLong
                    saveStream(context, conn.inputStream, fileName, resolvedMime, total)
                } finally {
                    if (activeConnection === conn) activeConnection = null
                    conn.disconnect()
                }
            }
            val cancelled = result.exceptionOrNull() is CancellationException || !isActive
            withContext(NonCancellable + Dispatchers.Main) {
                // A newer download, or a cancel, owns the button now.
                if (cancelled || activeJob !== self) return@withContext
                finish(result, fileName, resolvedMime, onFailed)
            }
        }
        activeJob = job
        job.start()
    }

    /** Follows redirects by hand so cookies are only ever sent to the host they belong to. */
    private fun open(
        url: String,
        userAgent: String?,
        cookies: CookieManager?,
        stopped: () -> Boolean,
    ): HttpURLConnection {
        var current = url
        repeat(MAX_REDIRECTS + 1) {
            val target = URL(current)
            if (target.protocol != "http" && target.protocol != "https") error("Unsupported scheme")
            val conn = (target.openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
                val cookie = runCatching { cookies?.getCookie(current) }.getOrNull()
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
            }
            // Known before connecting, so a stop can also end a connection still being made.
            activeConnection = conn
            if (stopped()) {
                conn.disconnect()
                throw CancellationException("Download stopped")
            }
            val code = conn.responseCode
            if (code in 300..399 && code != 304) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) error("Redirect without a location")
                current = URL(target, location).toString()
                return@repeat
            }
            if (code !in 200..299) {
                conn.disconnect()
                error("HTTP $code")
            }
            return conn
        }
        error("Too many redirects")
    }

    private fun finish(result: Result<Uri>, fileName: String, mimeType: String, onFailed: (String) -> Unit) {
        activeJob = null
        result.onSuccess { uri ->
            Feel.done()
            progress = 1f
            shown = DownloadShown.Done(uri, fileName, mimeType)
            scheduleHide(12_000L)
        }.onFailure {
            Feel.refuse()
            onFailed("The download didn't finish")
            shown = DownloadShown.Failed
            scheduleHide(3_000L)
        }
    }

    private suspend fun saveStream(
        context: Context,
        input: java.io.InputStream,
        fileName: String,
        mimeType: String,
        totalBytes: Long,
    ): Uri {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Could not create download entry")
            try {
                val out = resolver.openOutputStream(uri) ?: error("Could not open output stream")
                out.use { copy(input, it, totalBytes) }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return uri
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
        } else {
            // Before Android 10, downloads stay in app storage and are shared through the FileProvider.
            val dir = File(context.filesDir, "downloads").apply { mkdirs() }
            var target = File(dir, fileName)
            var count = 2
            val stem = target.nameWithoutExtension
            val ext = target.extension
            while (target.exists()) {
                target = File(dir, if (ext.isEmpty()) "$stem $count" else "$stem $count.$ext")
                count++
            }
            try {
                target.outputStream().use { copy(input, it, totalBytes) }
            } catch (t: Throwable) {
                target.delete()
                throw t
            }
            return androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                target,
            )
        }
    }

    private suspend fun copy(input: java.io.InputStream, out: java.io.OutputStream, totalBytes: Long) {
        val buf = ByteArray(16 * 1024)
        var readSoFar = 0L
        var lastShown = 0f
        while (true) {
            coroutineContext.ensureActive()
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            out.write(buf, 0, n)
            readSoFar += n
            if (totalBytes > 0) {
                val frac = (readSoFar.toFloat() / totalBytes.toFloat()).coerceIn(0.04f, 0.99f)
                if (frac - lastShown >= 0.01f) {
                    lastShown = frac
                    withContext(Dispatchers.Main) { progress = frac }
                }
            }
        }
        coroutineContext.ensureActive()
        if (totalBytes > 0 && readSoFar < totalBytes) error("Download ended early")
    }

    private fun stopActive() {
        activeJob?.cancel()
        activeJob = null
        // Closing the connection unblocks a read that cancellation alone can't interrupt.
        activeConnection?.let { conn -> Store.ioScope.launch { runCatching { conn.disconnect() } } }
        activeConnection = null
    }

    fun cancel() {
        stopActive()
        hideJob?.cancel()
        Feel.tick()
        shown = null
    }

    fun dismiss() {
        hideJob?.cancel()
        shown = null
    }

    private fun scheduleHide(ms: Long) {
        hideJob?.cancel()
        hideJob = Store.ioScope.launch {
            delay(ms)
            withContext(Dispatchers.Main) { shown = null }
        }
    }
}
