package io.github.kengirie.bouquet.cache

import com.vitorpamplona.quartz.nip5aStaticWebsites.RootSiteEvent
import io.github.kengirie.bouquet.ui.timeline.AuthorProfile
import io.github.kengirie.bouquet.ui.timeline.TimelineEntry
import io.github.kengirie.bouquet.ui.timeline.TimelineItem
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TimelineSnapshotCacheTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `file written by version 0_3_1 is read`() = runTest {
        val file = File(tempFolder.root, "timeline-cache.json")
        val event = """{\"id\":\"${"1".repeat(64)}\",\"pubkey\":\"${"a".repeat(64)}\",\"created_at\":1700000000,""" +
            """\"kind\":15128,\"tags\":[],\"content\":\"\",\"sig\":\"${"2".repeat(128)}\"}"""
        file.writeText(
            """{"version":2,"items":[{"event":"$event","author":{"pubkey":"${"a".repeat(64)}","displayName":"花 \"A\""}},5,{"event":"broken"},{},{"event":"$event"}]}""",
        )
        val items = TimelineSnapshotCache(file).load()
        assertEquals(listOf("花 \"A\"", null), items.map { it.author?.displayName })
        assertEquals(null, items[0].author?.pictureUrl)

        // And what we write can be read back unchanged.
        TimelineSnapshotCache(file).save(items)
        assertEquals(items.map { it.author }, TimelineSnapshotCache(file).load().map { it.author })
    }

    @Test
    fun `authors are saved with the picture or without`() = runTest {
        val file = File(tempFolder.root, "timeline-cache.json")
        val event = RootSiteEvent("0".repeat(64), "a".repeat(64), 1_700_000_000L, emptyArray(), "", "0".repeat(128))
        val authors = listOf(
            AuthorProfile("a".repeat(64), "A", "https://example.com/a.png"),
            AuthorProfile("a".repeat(64), null, null),
            null,
        )
        TimelineSnapshotCache(file).save(authors.map { TimelineItem(TimelineEntry.Root(event), it) })
        assertEquals(authors, TimelineSnapshotCache(file).load().map { it.author })
    }

    @Test
    fun `reads back its own file but discards one saved before signatures were checked`() = runTest {
        val file = File(tempFolder.root, "timeline-cache.json")
        val event = RootSiteEvent(
            id = "0".repeat(64),
            pubKey = "a".repeat(64),
            createdAt = 1_700_000_000L,
            tags = arrayOf(arrayOf("path", "/index.html", "b".repeat(64))),
            content = "",
            sig = "0".repeat(128),
        )
        val cache = TimelineSnapshotCache(file)
        cache.save(listOf(TimelineItem(entry = TimelineEntry.Root(event), author = null)))
        assertEquals(listOf(event.id), cache.load().map { it.entry.eventId })

        val current = file.readText()
        val old = current.replace("\"version\":2", "\"version\":1")
        assertTrue(old != current)
        file.writeText(old)
        assertTrue(cache.load().isEmpty())
    }
}
