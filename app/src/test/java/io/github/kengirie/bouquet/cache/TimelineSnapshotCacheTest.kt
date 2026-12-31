package io.github.kengirie.bouquet.cache

import com.vitorpamplona.quartz.nip5aStaticWebsites.RootSiteEvent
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
