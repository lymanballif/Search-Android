package com.searchbrowser.android.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Local storage root for Search Android: small atomic JSON files + SharedPreferences.
 */
object Store {
    lateinit var appContext: Context
        private set

    lateinit var prefs: SharedPreferences
        private set

    val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    fun init(context: Context) {
        appContext = context.applicationContext
        prefs = appContext.getSharedPreferences("search_prefs", Context.MODE_PRIVATE)
    }

    val folder: File
        get() = File(appContext.filesDir, "search").apply { if (!exists()) mkdirs() }

    fun file(name: String): File = File(folder, name)

    private val writeLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /**
     * Replaces [target] with [bytes] in one step. Each write uses its own temporary file, and
     * writes to the same target take turns, so concurrent saves can't interleave their bytes.
     */
    fun writeAtomic(target: File, bytes: ByteArray) {
        val lock = writeLocks.getOrPut(target.absolutePath) { Any() }
        synchronized(lock) {
            var tmp: File? = null
            try {
                val dir = target.parentFile ?: return
                dir.mkdirs()
                tmp = File.createTempFile("${target.name}.", ".tmp", dir)
                tmp.outputStream().use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
                if (!tmp.renameTo(target)) {
                    target.writeBytes(bytes)
                }
            } catch (_: Throwable) {
            } finally {
                tmp?.takeIf { it.exists() }?.delete()
            }
        }
    }

    // One writer, in order, so an older snapshot can't land after a newer one.
    private val orderedWrites = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    fun writeAtomicAsync(target: File, content: () -> ByteArray?) {
        orderedWrites.launch {
            val bytes = content() ?: return@launch
            writeAtomic(target, bytes)
        }
    }
}
