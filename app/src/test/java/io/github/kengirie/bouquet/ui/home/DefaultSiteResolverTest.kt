package io.github.kengirie.bouquet.ui.home

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub
import com.vitorpamplona.quartz.nip5aStaticWebsites.RootSiteEvent
import com.vitorpamplona.quartz.nipB7Blossom.BlossomServersEvent
import io.github.kengirie.bouquet.cache.InMemoryBlobCacheAdapter
import io.github.kengirie.bouquet.cache.InMemoryEventCacheAdapter
import io.github.kengirie.bouquet.core.BlobFetchResult
import io.github.kengirie.bouquet.core.GatewayDeps
import io.github.kengirie.bouquet.core.GatewayError
import io.github.kengirie.bouquet.core.NoRelayAnsweredException
import io.github.kengirie.bouquet.core.SiteAddress
import io.github.kengirie.bouquet.core.resolveSiteResource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DefaultSiteResolverTest {
    private val pubkey = "a".repeat(64)
    private val address = SiteAddress.Root(pubkey)
    private val asked = mutableListOf<String>()
    private var onRelays: () -> Event? = { null }
    private var servers: () -> Event? = { null }
    private var relayList: () -> Event? = { null }
    private var onManifestServers = true
    private var now = 0L

    private val deps = GatewayDeps(
        eventCache = InMemoryEventCacheAdapter(ttlMs = 60_000, now = { now }),
        blobCache = InMemoryBlobCacheAdapter(),
        fetchRelayList = { _, _ -> asked += "relays"; relayList() },
        fetchManifest = { _, _ -> asked += "manifest"; onRelays() },
        fetchBlossomList = { _, _ -> asked += "servers"; servers() },
        fetchBlob = { hash, servers ->
            if (onManifestServers || "https://other.example" in servers) BlobFetchResult(hash.toByteArray(), null) else null
        },
    )
    private val resolver = DefaultSiteResolver(deps)

    private fun site(createdAt: Long, hash: String, servers: List<String> = listOf("https://server.example")): Event = RootSiteEvent(
        id = "0".repeat(64),
        pubKey = pubkey,
        createdAt = createdAt,
        tags = arrayOf(arrayOf("path", "/index.html", hash)) + servers.map { arrayOf("server", it) },
        content = "",
        sig = "0".repeat(128),
    )

    private suspend fun open() = resolver.resolve(address) {}
    private suspend fun page() = String(resolveSiteResource(NPub.create(pubkey), "/", deps).body)

    @Test
    fun `the gateway does not repeat the lookups`() = runBlocking {
        onRelays = { site(1, "1".repeat(64)) }
        open()
        page()
        page()
        assertEquals(listOf("relays", "manifest"), asked)
    }

    @Test
    fun `the author's servers are looked up if the site names none`() = runBlocking {
        onRelays = { site(1, "1".repeat(64), servers = emptyList()) }
        open()
        assertEquals(listOf("relays", "manifest", "servers"), asked)
    }

    @Test
    fun `opening a site again shows its latest version`() = runBlocking {
        onRelays = { site(1, "1".repeat(64)) }
        open()
        assertEquals("1".repeat(64), page())
        onRelays = { site(2, "2".repeat(64)) }
        open()
        assertEquals("2".repeat(64), page())
    }

    @Test
    fun `a site opened before can be opened offline`() = runBlocking {
        onRelays = { site(1, "1".repeat(64)) }
        open()
        onRelays = { throw NoRelayAnsweredException() }
        open()
        assertEquals("1".repeat(64), page())
    }

    @Test
    fun `a site that does not exist is reported`() {
        assertThrows(SiteNotFoundException::class.java) { runBlocking { open() } }
    }

    @Test
    fun `a site that was deleted is not opened any more`() {
        onRelays = { site(1, "1".repeat(64)) }
        runBlocking { open() }
        onRelays = { null }
        assertThrows(SiteNotFoundException::class.java) { runBlocking { open() } }
    }

    @Test
    fun `being offline is not reported as a site that does not exist`() {
        onRelays = { throw NoRelayAnsweredException() }
        assertThrows(NoRelayAnsweredException::class.java) { runBlocking { open() } }
    }

    @Test
    fun `the page does not wait again for relays that did not answer`() = runBlocking {
        onRelays = { site(1, "1".repeat(64)) }
        open()
        page()
        now += 1_000_000
        asked.clear()
        onRelays = { throw NoRelayAnsweredException() }
        open()
        page()
        assertEquals(listOf("relays", "manifest"), asked)
    }

    @Test
    fun `a site opens even if its servers cannot be looked up`() = runBlocking {
        onRelays = { site(1, "1".repeat(64), servers = emptyList()) }
        servers = { throw NoRelayAnsweredException() }
        open()
        assertEquals(listOf("relays", "manifest", "servers"), asked)
    }

    @Test
    fun `opening a site again helps if a file was not found`() = runBlocking {
        onRelays = { site(1, "1".repeat(64)) }
        onManifestServers = false
        open()
        assertThrows(GatewayError::class.java) { runBlocking { page() } }
        // Now the author's list is there, and names the server that has the file.
        servers = { BlossomServersEvent("0".repeat(64), pubkey, 1, arrayOf(arrayOf("server", "https://other.example")), "", "0".repeat(128)) }
        open()
        assertEquals("1".repeat(64), page())
    }

    @Test
    fun `a site is not called missing if the author's relays are unknown`() {
        relayList = { throw NoRelayAnsweredException() }
        onRelays = { null }
        assertThrows(NoRelayAnsweredException::class.java) { runBlocking { open() } }
    }

    @Test
    fun `opening a site again looks up again what was missing`() = runBlocking {
        onRelays = { site(1, "1".repeat(64), servers = emptyList()) }
        open()
        open()
        assertEquals(listOf("relays", "manifest", "servers", "relays", "manifest", "servers"), asked)
    }
}
