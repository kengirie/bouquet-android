package io.github.kengirie.bouquet.cache

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip5aStaticWebsites.NamedSiteEvent
import com.vitorpamplona.quartz.nip5aStaticWebsites.RootSiteEvent
import io.github.kengirie.bouquet.ui.timeline.AuthorProfile
import io.github.kengirie.bouquet.ui.timeline.TimelineEntry
import io.github.kengirie.bouquet.ui.timeline.TimelineItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Best-effort snapshot of the most-recent Timeline page so cold launches
 * can render content immediately without waiting for relays.
 *
 * Unlike [JsonEventCache], this cache has no TTL, no in-memory mirror,
 * and no debounced flush — the timeline screen calls [save] exactly once
 * per successful refresh and [load] exactly once per cold start. Failures
 * (parse errors, missing file, IO) silently degrade to "no snapshot
 * available" so a corrupted file never blocks startup.
 *
 * Storage format mirrors [JsonEventCache]: events are embedded as their
 * canonical JSON string and reconstructed via [Event.fromJson], which
 * routes them back to the typed subclass.
 */
class TimelineSnapshotCache(private val file: File) {

    suspend fun save(items: List<TimelineItem>): Unit = withContext(Dispatchers.IO) {
        try {
            val root = buildJsonObject {
                put("version", FILE_FORMAT_VERSION)
                putJsonArray("items") {
                    for (item in items) {
                        val event = when (val e = item.entry) {
                            is TimelineEntry.Named -> e.event
                            is TimelineEntry.Root -> e.event
                        }
                        addJsonObject {
                            put("event", event.toJson())
                            item.author?.let { author ->
                                putJsonObject("author") {
                                    put("pubkey", author.pubkey)
                                    author.displayName?.let { put("displayName", it) }
                                    author.pictureUrl?.let { put("pictureUrl", it) }
                                }
                            }
                        }
                    }
                }
            }

            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (e: Exception) {
            // Snapshot is purely an optimization — a write failure must
            // not surface as a UI error. Log to stderr to stay consistent
            // with JsonEventCache.
            System.err.println("[TimelineSnapshotCache] save failed: ${e.message}")
        }
    }

    suspend fun load(): List<TimelineItem> = withContext(Dispatchers.IO) {
        if (!file.exists()) return@withContext emptyList()
        try {
            val root = Json.parseToJsonElement(file.readText()).jsonObject
            if (root["version"]?.jsonPrimitive?.intOrNull != FILE_FORMAT_VERSION) return@withContext emptyList()
            root.getValue("items").jsonArray.mapNotNull(::parseItem)
        } catch (e: Exception) {
            System.err.println("[TimelineSnapshotCache] load failed: ${e.message}")
            emptyList()
        }
    }

    /** Returns null for an item that is unusable, so that the others can still be shown. */
    private fun parseItem(item: JsonElement): TimelineItem? = try {
        val node = item.jsonObject
        val entry = when (val event = Event.fromJson(node.getValue("event").jsonPrimitive.content)) {
            is NamedSiteEvent -> TimelineEntry.Named(event)
            is RootSiteEvent -> TimelineEntry.Root(event)
            else -> null
        }
        entry?.let {
            val author = node["author"]?.jsonObject?.let { author ->
                AuthorProfile(
                    pubkey = author["pubkey"]?.jsonPrimitive?.content ?: entry.pubkey,
                    displayName = author["displayName"]?.jsonPrimitive?.contentOrNull,
                    pictureUrl = author["pictureUrl"]?.jsonPrimitive?.contentOrNull,
                )
            }
            TimelineItem(entry, author)
        }
    } catch (_: Exception) {
        null
    }

    companion object {
        // 2: version 1 files may hold events saved before signatures were
        // checked, so they are discarded.
        private const val FILE_FORMAT_VERSION = 2
    }
}
