package com.searchbrowser.android

import android.app.AlertDialog
import android.app.SearchManager
import android.content.ContentResolver
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.IntentCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.lifecycle.lifecycleScope
import com.searchbrowser.android.browser.SharePayload
import com.searchbrowser.android.browser.SharedFile
import com.searchbrowser.android.browser.WebAppShares
import com.searchbrowser.android.data.Store
import com.searchbrowser.android.data.WebApp
import com.searchbrowser.android.data.WebAppShareForms
import com.searchbrowser.android.data.WebApps
import com.searchbrowser.android.design.Strings
import com.searchbrowser.android.design.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Receives Android shares. Picked from an installed web app's entry in the share sheet, it hands
 * the text and files to that app the way its manifest's `share_target` asks. Picked as "Search",
 * shared text opens in a tab (a link opens, other text is searched).
 */
class ShareActivity : ComponentActivity() {

    private class Incoming(val uri: Uri, val name: String, val type: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Strings.appLocale = resources.configuration.locales[0]
        if (savedInstanceState != null) {
            finish()
            return
        }
        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) {
            finish()
            return
        }
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT) ?: intent.getStringExtra(Intent.EXTRA_TITLE)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        val streams = streams(intent)
        val chosen = WebAppShares.appForShortcut(intent.getStringExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID))

        if (chosen != null) {
            deliver(chosen, subject, text, streams)
            return
        }
        if (streams.isEmpty()) {
            openInSearch(text ?: subject)
            return
        }
        // Files shared to "Search": the installed apps that take them.
        val takers = WebApps.all().filter { app ->
            val target = app.shareTarget ?: return@filter false
            streams.any { WebAppShareForms.fieldFor(target, it.type, it.name) != null }
        }
        when (takers.size) {
            0 -> {
                Toast.makeText(this, tr("No installed app takes this"), Toast.LENGTH_LONG).show()
                finish()
            }
            1 -> deliver(takers[0], subject, text, streams)
            else -> {
                val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                AlertDialog.Builder(this, if (night) android.R.style.Theme_DeviceDefault_Dialog_Alert else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
                    .setTitle(tr("Share to"))
                    .setItems(takers.map { it.name }.toTypedArray()) { _, which -> deliver(takers[which], subject, text, streams) }
                    .setOnCancelListener { finish() }
                    .show()
            }
        }
    }

    /** Copies the files the app takes (shares only lend them briefly) and opens the app with them. */
    private fun deliver(app: WebApp, subject: String?, text: String?, streams: List<Incoming>) {
        val target = app.shareTarget ?: return finish()
        lifecycleScope.launch {
            val payload = withContext(Dispatchers.IO) {
                val folder = File(cacheDir, "shared").also { clean(it) }
                val dir = File(folder, UUID.randomUUID().toString())
                var total = 0L
                val files = streams.take(MAX_FILES).mapNotNull { item ->
                    val field = WebAppShareForms.fieldFor(target, item.type, item.name) ?: return@mapNotNull null
                    dir.mkdirs()
                    val copy = File(dir, "${System.nanoTime()}")
                    val ok = runCatching {
                        contentResolver.openInputStream(item.uri)?.use { input ->
                            copy.outputStream().use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    total += n
                                    if (total > MAX_BYTES) error("too big")
                                    out.write(buf, 0, n)
                                }
                            }
                        } != null
                    }.getOrDefault(false)
                    if (!ok) {
                        copy.delete()
                        null
                    } else {
                        SharedFile(copy.path, item.name, item.type, field)
                    }
                }
                val fields = WebAppShareForms.split(target, subject, text)
                SharePayload(fields.title, fields.text, fields.url, files)
            }
            if (payload.files.isEmpty() && payload.title == null && payload.text == null && payload.url == null) {
                Toast.makeText(this@ShareActivity, tr("%s can't take this", app.name), Toast.LENGTH_LONG).show()
            } else {
                val open = WebAppActivity.launchIntent(this@ShareActivity, app)
                    .putExtra(WebAppActivity.EXTRA_SHARE, Store.json.encodeToString(SharePayload.serializer(), payload))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(open)
            }
            finish()
        }
    }

    private fun openInSearch(text: String?) {
        val query = text?.trim()?.takeIf { it.isNotEmpty() }
        if (query != null) {
            // A link anywhere in the text is what people mean to open.
            val link = Regex("https?://\\S+", RegexOption.IGNORE_CASE).find(query)?.value
            startActivity(
                Intent(Intent.ACTION_WEB_SEARCH)
                    .setClass(this, MainActivity::class.java)
                    .putExtra(SearchManager.QUERY, link ?: query.take(2000))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        finish()
    }

    /** The shared files, without anything that would read Search's own files for the sender. */
    private fun streams(intent: Intent): List<Incoming> {
        val uris = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        } else {
            listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        }
        return uris.filter { uri ->
            // Search's own providers are left out: a sender can't use a share to read them.
            val authority = uri.authority
            uri.scheme == ContentResolver.SCHEME_CONTENT && authority != null && !authority.startsWith(packageName)
        }.map { uri ->
            val name = runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
            val type = runCatching { contentResolver.getType(uri) }.getOrNull()
                ?: intent.type?.takeIf { !it.contains('*') }
                ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT))
                ?: "application/octet-stream"
            Incoming(uri, name.take(200), type.lowercase(Locale.ROOT))
        }
    }

    /** Copies from earlier shares, once the app had time to send them. */
    private fun clean(folder: File) {
        val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
        folder.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
    }

    companion object {
        private const val MAX_FILES = 10
        private const val MAX_BYTES = 100L * 1024 * 1024
    }
}
