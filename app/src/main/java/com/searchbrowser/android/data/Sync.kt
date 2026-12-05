package com.searchbrowser.android.data

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.util.UUID

@Serializable
data class PinDef(
    val id: String = UUID.randomUUID().toString(),
    val letter: String,
    val home: String,
    val title: String,
    val name: String? = null,
)

@Serializable
data class SpaceInfo(
    val id: String,
    val name: String,
    val icon: String? = null,
)

@Serializable
data class DevicePage(
    val url: String,
    val title: String,
)

@Serializable
data class DeviceTabs(
    val name: String,
    val platform: String = "android",
    val at: Double = (System.currentTimeMillis() / 1000.0) - 978_307_200.0,
    val tabs: List<DevicePage> = emptyList(),
)

@Serializable
data class SharedSettings(
    val engine: String? = null,
    val custom: String? = null,
    val suggest: String? = null,
    val look: String? = null,
)

/**
 * Folder-based Sync compatible with Search's SYNC.md JSON schema.
 * Works over any Android Storage Access Framework (SAF) folder — Syncthing,
 * Nextcloud, Google Drive, or a local synced folder shared with Search on Mac —
 * with zero proprietary server and zero telemetry.
 */
object FolderSync {
    const val FIRST_SPACE_ID = "00000000-0000-0000-0000-000000000001"

    var others by mutableStateOf<Map<String, DeviceTabs>>(emptyMap())
        private set

    var spaces by mutableStateOf<List<SpaceInfo>>(emptyList())
        private set

    var problem by mutableStateOf<String?>(null)
        private set

    var deviceId: String = ""
        private set

    var pinsClearedByHand: Boolean
        get() = Store.prefs.getBoolean("sync.pinsCleared", false)
        set(value) = Store.prefs.edit().putBoolean("sync.pinsCleared", value).apply()

    val pinSpace: String
        get() = pinSpaceFor(Prefs.syncSpace, spaces)

    internal fun pinSpaceFor(chosen: String?, known: List<SpaceInfo>): String {
        val ids = known.map { it.id }
        if (chosen != null && (ids.isEmpty() || ids.contains(chosen))) return chosen
        return ids.firstOrNull() ?: FIRST_SPACE_ID
    }

    // Publishes run one at a time so two saves can't write the same file at once.
    private val publishing = Mutex()

    fun init() {
        var id = Store.prefs.getString("sync.deviceId", null)
        if (id.isNullOrBlank()) {
            id = UUID.randomUUID().toString()
            Store.prefs.edit().putString("sync.deviceId", id).apply()
        }
        deviceId = id
    }

    val deviceName: String
        get() = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"

    fun refresh(
        context: Context,
        onAdoptPins: (List<PinDef>) -> Unit,
    ) {
        if (!Prefs.sync) return
        val treeUriStr = Prefs.syncFolderUri ?: return
        val chosenSpace = Prefs.syncSpace
        val knownSpaces = spaces
        Store.ioScope.launch {
            runCatching {
                val treeUri = Uri.parse(treeUriStr)
                val root = DocumentFile.fromTreeUri(context, treeUri)
                if (root == null || !root.exists() || !root.canRead()) {
                    withContext(Dispatchers.Main) { problem = "Sync folder isn't accessible. Pick it again." }
                    return@launch
                }

                val foundOthers = LinkedHashMap<String, DeviceTabs>()
                var foundSpaces: List<SpaceInfo>? = null
                var foundBookmarks: List<Bookmark>? = null
                var foundPins: List<PinDef>? = null
                var foundSettings: SharedSettings? = null
                val pinFiles = HashMap<String, String>()

                for (doc in root.listFiles()) {
                    val name = doc.name ?: continue
                    if (!name.endsWith(".json")) continue
                    val raw = context.contentResolver.openInputStream(doc.uri)?.bufferedReader()?.use { it.readText() }
                        ?: continue
                    when {
                        name.startsWith("device.") && name != "device.$deviceId.json" -> {
                            runCatching { Store.json.decodeFromString<DeviceTabs>(raw) }.getOrNull()?.let {
                                foundOthers[name.removePrefix("device.").removeSuffix(".json")] = it
                            }
                        }
                        name == "spaces.json" -> {
                            foundSpaces = runCatching { Store.json.decodeFromString<List<SpaceInfo>>(raw) }.getOrNull()
                        }
                        name == "bookmarks.json" -> {
                            foundBookmarks = runCatching { Store.json.decodeFromString<List<Bookmark>>(raw) }.getOrNull()
                        }
                        name.startsWith("pins.") -> pinFiles[name] = raw
                        name == "settings.json" -> {
                            foundSettings = runCatching { Store.json.decodeFromString<SharedSettings>(raw) }.getOrNull()
                        }
                    }
                }

                // Which pins file applies depends on spaces.json, which may be listed after it.
                val space = pinSpaceFor(chosenSpace, foundSpaces ?: knownSpaces)
                pinFiles["pins.$space.json"]?.let { raw ->
                    foundPins = runCatching { Store.json.decodeFromString<List<PinDef>>(raw) }.getOrNull()
                }

                withContext(Dispatchers.Main) {
                    problem = null
                    others = foundOthers
                    foundSpaces?.let { spaces = it }
                    foundBookmarks?.let { incoming ->
                        if (incoming.isNotEmpty() || Bookmarks.emptiedByHand) {
                            Bookmarks.adopt(Bookmarks.union(incoming, Bookmarks.roots))
                        }
                    }
                    foundSettings?.let { Prefs.adopt(it) }
                    // An empty list is ignored, as before: pins are never removed here because
                    // another device has none.
                    val pins = foundPins
                    if (Prefs.syncPins && !pins.isNullOrEmpty()) {
                        onAdoptPins(pins)
                    }
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    problem = err.localizedMessage ?: "Couldn't read sync folder."
                }
            }
        }
    }

    fun publish(
        context: Context,
        deviceTabs: DeviceTabs,
        pinDefs: List<PinDef>,
    ) {
        if (!Prefs.sync) return
        val treeUriStr = Prefs.syncFolderUri ?: return
        // Read app state here on the main thread; the I/O below only sees these copies.
        val space = pinSpace
        val writePins = Prefs.syncPins && (pinDefs.isNotEmpty() || pinsClearedByHand)
        val bookmarks = Bookmarks.roots
        val writeBookmarks = bookmarks.isNotEmpty() || Bookmarks.emptiedByHand
        val settings = Prefs.shared
        Store.ioScope.launch {
            publishing.withLock {
                runCatching {
                    val root = DocumentFile.fromTreeUri(context, Uri.parse(treeUriStr)) ?: return@withLock
                    if (!root.canWrite()) return@withLock

                    writeJson(context, root, "device.$deviceId.json", Store.json.encodeToString(deviceTabs))
                    if (writePins) {
                        writeJson(context, root, "pins.$space.json", Store.json.encodeToString(pinDefs))
                        pinsClearedByHand = false
                    }
                    if (writeBookmarks) {
                        writeJson(context, root, "bookmarks.json", Store.json.encodeToString(bookmarks))
                    }
                    writeJson(context, root, "settings.json", Store.json.encodeToString(settings))
                }
            }
        }
    }

    private fun writeJson(context: Context, dir: DocumentFile, fileName: String, content: String) {
        val existing = dir.findFile(fileName)
        val file = existing ?: dir.createFile("application/json", fileName) ?: return
        context.contentResolver.openOutputStream(file.uri, "wt")?.use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
        }
    }
}
