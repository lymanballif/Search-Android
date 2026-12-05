package com.searchbrowser.android.browser

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.searchbrowser.android.WebAppActivity
import com.searchbrowser.android.data.ShareFamily
import com.searchbrowser.android.data.WebApp
import com.searchbrowser.android.data.WebAppShareForms
import com.searchbrowser.android.data.WebApps
import kotlinx.serialization.Serializable

/** What a share hands to an installed app's window: the fields it asked for and copies of the files. */
@Serializable
data class SharePayload(
    val title: String? = null,
    val text: String? = null,
    val url: String? = null,
    val files: List<SharedFile> = emptyList(),
)

@Serializable
data class SharedFile(val path: String, val name: String, val type: String, val field: String)

/**
 * Puts installed web apps that take shares (their manifest's `share_target`) in Android's share
 * sheet, each with its own name and icon, the way Chrome's installed apps appear there.
 * Android lists them from "sharing shortcuts" matched against res/xml/shortcuts.xml.
 */
object WebAppShares {
    /** The share entry for files; switched on only while an installed app takes files. */
    const val FILES_ALIAS = "com.searchbrowser.android.ShareFiles"
    private const val PREFIX = "share-"

    fun shortcutId(app: WebApp) = PREFIX + app.key

    fun appForShortcut(id: String?): WebApp? =
        id?.takeIf { it.startsWith(PREFIX) }?.let { WebApps.byKey(it.removePrefix(PREFIX)) }?.takeIf { it.shareTarget != null }

    /**
     * Forgets apps whose icon is no longer on the home screen (removed, or the launcher's
     * "Add" was cancelled), so their sites can be installed again. Off the main thread.
     */
    fun prune(context: Context) {
        val pinned = runCatching {
            ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED).map { it.id }.toSet()
        }.getOrNull() ?: return
        WebApps.all().filter { it.key !in pinned }.forEach { WebApps.remove(it.key) }
    }

    /** Brings the share sheet entries in line with the installed apps. Off the main thread. */
    fun sync(context: Context) {
        val apps = WebApps.all()
        val sharing = apps.filter { it.shareTarget != null }
        val wanted = sharing.map(::shortcutId).toSet()
        runCatching {
            val stale = ShortcutManagerCompat.getDynamicShortcuts(context).map { it.id }.filter { it.startsWith(PREFIX) && it !in wanted }
            if (stale.isNotEmpty()) ShortcutManagerCompat.removeDynamicShortcuts(context, stale)
        }
        for (app in sharing) {
            val target = app.shareTarget ?: continue
            val icon = BitmapFactory.decodeFile(WebApps.iconFile(app.key).path) ?: continue
            val info = ShortcutInfoCompat.Builder(context, shortcutId(app))
                .setShortLabel(app.name)
                .setLongLabel(app.name)
                .setIcon(IconCompat.createWithAdaptiveBitmap(icon))
                .setIntent(WebAppActivity.launchIntent(context, app))
                .setCategories(WebAppShareForms.families(target).map { it.category }.toSet())
                .setLongLived(true)
                .build()
            runCatching { ShortcutManagerCompat.pushDynamicShortcut(context, info) }.onFailure { android.util.Log.w("WebAppShares", "push failed", it) }
        }
        val takesFiles = sharing.any { app ->
            WebAppShareForms.families(app.shareTarget!!).any { it != ShareFamily.TEXT }
        }
        val state = if (takesFiles) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        runCatching {
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, FILES_ALIAS),
                state,
                PackageManager.DONT_KILL_APP,
            )
        }
    }
}
