package io.github.kengirie.bouquet.core

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub
import com.vitorpamplona.quartz.nip5aStaticWebsites.NamedSiteEvent
import com.vitorpamplona.quartz.nip5aStaticWebsites.RootSiteEvent
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import com.vitorpamplona.quartz.nipB7Blossom.BlossomServersEvent
import io.github.kengirie.bouquet.cache.InMemoryBlobCacheAdapter
import io.github.kengirie.bouquet.config.Defaults
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * Unit tests for [resolveSiteResource] and the cache-key helpers.
 *
 * Uses in-memory [FakeEventCache] / [FakeBlobCache] adapters and lambda
 * fetchers so the test exercises the full happy/error paths without any
 * IO. The `tags: Array<Array<String>>` plumbing is intentionally hand-rolled
 * (see [buildRelayListEvent] / [buildRootSiteEvent] / [buildNamedSiteEvent] /
 * [buildBlossomListEvent]) — each typed event subclass is constructed
 * directly rather than going through a signer.
 */
class GatewayTest {

    private val pubkey = "a".repeat(64)
    private val sha256Index = "abcdef0123456789".repeat(4)
    private val sha256NotFound = "fedcba9876543210".repeat(4)

    // ── manifestKey helper micro-tests ─────────────────────────────────────

    @Test
    fun `manifestKey without identifier omits suffix`() {
        assertEquals("manifest:$pubkey", manifestKey(pubkey, null))
    }

    @Test
    fun `manifestKey with identifier appends colon and id`() {
        assertEquals("manifest:$pubkey:my-blog", manifestKey(pubkey, "my-blog"))
    }

    // ── 1. Invalid address → 400 ──────────────────────────────────────────

    @Test
    fun `invalid address segment throws GatewayError 400`() = runTest {
        val eventCache = FakeEventCache()
        val blobCache = FakeBlobCache()
        var fetchRelayListCalls = 0
        var fetchManifestCalls = 0
        var fetchBlossomListCalls = 0
        var fetchBlobCalls = 0

        val deps = GatewayDeps(
            eventCache = eventCache,
            blobCache = blobCache,
            fetchRelayList = { _, _ -> fetchRelayListCalls++; null },
            fetchManifest = { _, _ -> fetchManifestCalls++; null },
            fetchBlossomList = { _, _ -> fetchBlossomListCalls++; null },
            fetchBlob = { _, _ -> fetchBlobCalls++; null },
        )

        try {
            resolveSiteResource("garbage", "/", deps)
            fail("expected GatewayError")
        } catch (e: GatewayError) {
            assertEquals(400, e.status)
            assertEquals("Bad Request", e.statusText)
        }

        // No cache reads / network calls.
        assertTrue(eventCache.gets.isEmpty())
        assertTrue(eventCache.sets.isEmpty())
        assertTrue(blobCache.gets.isEmpty())
        assertEquals(0, fetchRelayListCalls)
        assertEquals(0, fetchManifestCalls)
        assertEquals(0, fetchBlossomListCalls)
        assertEquals(0, fetchBlobCalls)
    }

    // ── 2. No manifest → 404 ──────────────────────────────────────────────

    @Test
    fun `manifest event missing throws GatewayError 404 site not found`() = runTest {
        val deps = GatewayDeps(
            eventCache = FakeEventCache(),
            blobCache = FakeBlobCache(),
            fetchRelayList = { _, _ -> null },
            fetchManifest = { _, _ -> null },
            fetchBlossomList = { _, _ -> null },
            fetchBlob = { _, _ -> null },
        )

        try {
            resolveSiteResource(npubFor(pubkey), "/", deps)
            fail("expected GatewayError")
        } catch (e: GatewayError) {
            assertEquals(404, e.status)
            assertEquals("Not Found", e.statusText)
            assertTrue("expected 'Site not found' in: ${e.message}", e.message!!.contains("Site not found"))
        }
    }

    // ── 3. Path not found (no /404.html) → 404 ────────────────────────────

    @Test
    fun `path not found without 404 page throws GatewayError 404`() = runTest {
        val manifest = buildRootSiteEvent(
            pubkey,
            paths = listOf("/index.html" to sha256Index),
            servers = emptyList(),
        )

        val deps = GatewayDeps(
            eventCache = FakeEventCache(),
            blobCache = FakeBlobCache(),
            fetchRelayList = { _, _ -> null },
            fetchManifest = { _, _ -> manifest },
            fetchBlossomList = { _, _ -> null },
            fetchBlob = { _, _ -> null },
        )

        try {
            resolveSiteResource(npubFor(pubkey), "/missing", deps)
            fail("expected GatewayError")
        } catch (e: GatewayError) {
            assertEquals(404, e.status)
            assertTrue("expected 'Path not found' in: ${e.message}", e.message!!.contains("Path not found"))
        }
    }

    // ── 4. Falls back to /404.html (is404 = true) ─────────────────────────

    @Test
    fun `path missing falls back to 404 html with is404 true`() = runTest {
        val notFoundBytes = "not-found-page".toByteArray()
        val manifest = buildRootSiteEvent(
            pubkey,
            paths = listOf("/404.html" to sha256NotFound),
            servers = listOf("https://server.example"),
        )

        val deps = GatewayDeps(
            eventCache = FakeEventCache(),
            blobCache = FakeBlobCache(),
            fetchRelayList = { _, _ -> null },
            fetchManifest = { _, _ -> manifest },
            fetchBlossomList = { _, _ -> null },
            fetchBlob = { sha, _ ->
                assertEquals(sha256NotFound, sha)
                BlobFetchResult(notFoundBytes, "text/html; charset=utf-8")
            },
        )

        val result = resolveSiteResource(npubFor(pubkey), "/missing", deps)

        assertEquals(404, result.status)
        assertTrue(result.is404)
        assertEquals("/404.html", result.resolvedPath)
        assertArrayEquals(notFoundBytes, result.body)
        assertEquals("text/html; charset=utf-8", result.contentType)
    }

    // ── 5. Happy path (npub) ──────────────────────────────────────────────

    @Test
    fun `happy path npub populates caches and returns 200`() = runTest {
        val indexBytes = "<html>hi</html>".toByteArray()
        val relayList = buildRelayListEvent(
            pubkey,
            relayMarkers = listOf("wss://relay.example" to null),
        )
        val manifest = buildRootSiteEvent(
            pubkey,
            paths = listOf("/index.html" to sha256Index),
            servers = listOf("https://manifest.server"),
        )
        val blossomList = buildBlossomListEvent(
            pubkey,
            servers = listOf("https://user.server"),
        )

        val eventCache = FakeEventCache()
        val blobCache = FakeBlobCache()
        var blobServersUsed: List<String>? = null

        val deps = GatewayDeps(
            eventCache = eventCache,
            blobCache = blobCache,
            fetchRelayList = { _, _ -> relayList },
            fetchManifest = { _, _ -> manifest },
            fetchBlossomList = { _, _ -> blossomList },
            fetchBlob = { sha, servers ->
                assertEquals(sha256Index, sha)
                blobServersUsed = servers
                BlobFetchResult(indexBytes, null) // no content-type → MIME map fires
            },
        )

        val result = resolveSiteResource(npubFor(pubkey), "/", deps)

        assertEquals(200, result.status)
        assertFalse(result.is404)
        assertEquals("/index.html", result.resolvedPath)
        assertArrayEquals(indexBytes, result.body)
        // Blossom returned no content-type → MIME map fires for `.html`.
        assertEquals("text/html; charset=utf-8", result.contentType)

        // Caches populated.
        assertTrue(eventCache.sets.contains("relay:$pubkey"))
        assertTrue(eventCache.sets.contains("manifest:$pubkey"))
        assertTrue(blobCache.sets.contains(sha256Index))
        // Cached blob has the resolved content-type stored.
        assertEquals("text/html; charset=utf-8", blobCache.store[sha256Index]!!.contentType)

        // The server in the manifest had it, so nobody else was asked.
        assertEquals(listOf("https://manifest.server"), blobServersUsed)
    }

    // ── 6. Happy path (naddr / named site) ────────────────────────────────

    @Test
    fun `happy path naddr uses identifier in manifest cache key`() = runTest {
        val identifier = "my-blog"
        val indexBytes = "<html>blog</html>".toByteArray()

        val manifest = buildNamedSiteEvent(
            pubkey,
            identifier = identifier,
            paths = listOf("/index.html" to sha256Index),
            servers = listOf("https://server.example"),
        )

        val eventCache = FakeEventCache()
        val blobCache = FakeBlobCache()

        val deps = GatewayDeps(
            eventCache = eventCache,
            blobCache = blobCache,
            fetchRelayList = { _, _ -> null }, // no relay list event → defaults
            fetchManifest = { addr, _ ->
                assertTrue(addr is SiteAddress.Named)
                assertEquals(identifier, (addr as SiteAddress.Named).identifier)
                manifest
            },
            fetchBlossomList = { _, _ -> null },
            fetchBlob = { _, _ -> BlobFetchResult(indexBytes, "text/html; charset=utf-8") },
        )

        val canonicalLabel = "${encodePubkeyB36(pubkey)!!}$identifier"
        val result = resolveSiteResource(canonicalLabel, "/", deps)

        assertEquals(200, result.status)
        assertEquals("/index.html", result.resolvedPath)
        // Cache key uses the identifier.
        assertTrue(
            "expected manifest:$pubkey:$identifier in sets ${eventCache.sets}",
            eventCache.sets.contains("manifest:$pubkey:$identifier"),
        )
    }

    // ── 7. Blob cache hit short-circuits network ──────────────────────────

    @Test
    fun `blob cache hit skips fetchBlob`() = runTest {
        val cachedBytes = "cached-bytes".toByteArray()
        val cachedContentType = "text/html; charset=utf-8"

        val manifest = buildRootSiteEvent(
            pubkey,
            paths = listOf("/index.html" to sha256Index),
            servers = listOf("https://server.example"),
        )

        val eventCache = FakeEventCache()
        val blobCache = FakeBlobCache().apply {
            store[sha256Index] = CachedBlob(cachedBytes, cachedContentType)
        }
        var fetchBlobCalls = 0

        val deps = GatewayDeps(
            eventCache = eventCache,
            blobCache = blobCache,
            fetchRelayList = { _, _ -> null },
            fetchManifest = { _, _ -> manifest },
            fetchBlossomList = { _, _ -> null },
            fetchBlob = { _, _ -> fetchBlobCalls++; null },
        )

        val result = resolveSiteResource(npubFor(pubkey), "/", deps)

        assertEquals(200, result.status)
        assertArrayEquals(cachedBytes, result.body)
        assertEquals(cachedContentType, result.contentType)
        // Critical: fetchBlob never called.
        assertEquals(0, fetchBlobCalls)
        // Blob cache wasn't re-set either.
        assertFalse(blobCache.sets.contains(sha256Index))
    }

    // ── 8. Octet-stream is overridden by MIME map ─────────────────────────

    @Test
    fun `octet-stream blossom content type is overridden by mime map`() = runTest {
        val indexBytes = "<html>x</html>".toByteArray()
        val manifest = buildRootSiteEvent(
            pubkey,
            paths = listOf("/index.html" to sha256Index),
            servers = listOf("https://server.example"),
        )

        val deps = GatewayDeps(
            eventCache = FakeEventCache(),
            blobCache = FakeBlobCache(),
            fetchRelayList = { _, _ -> null },
            fetchManifest = { _, _ -> manifest },
            fetchBlossomList = { _, _ -> null },
            fetchBlob = { _, _ -> BlobFetchResult(indexBytes, "application/octet-stream") },
        )

        val result = resolveSiteResource(npubFor(pubkey), "/", deps)

        assertEquals("text/html; charset=utf-8", result.contentType)
    }

    // ── 9. Wrong blossom content types are corrected ──────────────────────

    @Test
    fun `wrong content type from blossom or the cache is corrected by extension`() = runTest {
        val body = "body { color: red }".toByteArray()
        val manifest = buildRootSiteEvent(
            pubkey,
            paths = listOf("/style.css" to sha256Index, "/style.txt" to sha256Index, "/LICENSE" to sha256Index),
            servers = listOf("https://server.example"),
        )
        val blobCache = FakeBlobCache()
        val deps = GatewayDeps(
            eventCache = FakeEventCache(),
            blobCache = blobCache,
            fetchRelayList = { _, _ -> null },
            fetchManifest = { _, _ -> manifest },
            fetchBlossomList = { _, _ -> null },
            fetchBlob = { _, _ -> BlobFetchResult(body, "text/x-asm") },
        )
        suspend fun typeOf(path: String) = resolveSiteResource(npubFor(pubkey), path, deps).contentType

        assertEquals("text/css; charset=utf-8", typeOf("/style.css"))
        // From here on the blob comes from the cache.
        assertEquals("text/css; charset=utf-8", typeOf("/style.css"))
        assertEquals("same bytes, other extension", "text/plain; charset=utf-8", typeOf("/style.txt"))

        blobCache.store[sha256Index] = CachedBlob(body, "text/x-asm")
        assertEquals("cached by an older version", "text/css; charset=utf-8", typeOf("/style.css"))
        assertEquals("unknown extension", "text/x-asm", typeOf("/LICENSE"))
    }

    // ── 10. Stale event cache fallback ────────────────────────────────────

    @Test
    fun `stale relay list cache is used when network fetch fails`() = runTest {
        val staleRelayList = buildRelayListEvent(
            pubkey,
            relayMarkers = listOf("wss://stale.relay.example" to null),
        )
        val manifest = buildRootSiteEvent(
            pubkey,
            paths = listOf("/index.html" to sha256Index),
            servers = listOf("https://server.example"),
        )

        val eventCache = FakeEventCache().apply {
            // Pre-populate the stale layer only — no fresh hit.
            stale["relay:$pubkey"] = staleRelayList
        }

        val deps = GatewayDeps(
            eventCache = eventCache,
            blobCache = FakeBlobCache(),
            fetchRelayList = { _, _ -> null }, // network fails
            fetchManifest = { _, _ -> manifest },
            fetchBlossomList = { _, _ -> null },
            fetchBlob = { _, _ -> BlobFetchResult("x".toByteArray(), null) },
        )

        val result = resolveSiteResource(npubFor(pubkey), "/", deps)

        assertEquals(200, result.status)
        // Both fresh and stale gets happened.
        val relayKeyGets = eventCache.gets.filter { it.first == "relay:$pubkey" }
        assertTrue(
            "expected fresh + stale relay list gets, got: $relayKeyGets",
            relayKeyGets.contains("relay:$pubkey" to false) &&
                relayKeyGets.contains("relay:$pubkey" to true),
        )
    }

    // ── 11. No relay list anywhere → defaults are used for manifest fetch ─

    @Test
    fun `defaults are used as relays when no relay list event exists`() = runTest {
        val manifest = buildRootSiteEvent(
            pubkey,
            paths = listOf("/index.html" to sha256Index),
            servers = listOf("https://server.example"),
        )
        var manifestRelays: Set<NormalizedRelayUrl>? = null

        val deps = GatewayDeps(
            eventCache = FakeEventCache(),
            blobCache = FakeBlobCache(),
            fetchRelayList = { _, _ -> null },
            fetchManifest = { _, relays ->
                manifestRelays = relays
                manifest
            },
            fetchBlossomList = { _, _ -> null },
            fetchBlob = { _, _ -> BlobFetchResult("x".toByteArray(), null) },
        )

        val result = resolveSiteResource(npubFor(pubkey), "/", deps)
        assertEquals(200, result.status)

        // Default lookup relays are passed to fetchManifest (no relay hints
        // for a plain npub).
        assertNotNull(manifestRelays)
        for (default in Defaults.DEFAULT_LOOKUP_RELAYS) {
            assertTrue(
                "expected default relay $default in: $manifestRelays",
                manifestRelays!!.contains(default),
            )
        }
    }

    // ── Lookups that find nothing ─────────────────────────────────────────

    /** A site with one file per hash, whose author publishes neither a relay nor a server list. */
    private inner class SiteWithoutLists(
        files: Int,
        servers: List<String> = listOf("https://server.example"),
        private val answer: () -> Event? = { null },
    ) {
        var relayListFetches = 0
        var blossomListFetches = 0
        var time = 0L
        val paths = (1..files).map { "/$it.html" to "%064x".format(it) }
        val deps = GatewayDeps(
            eventCache = FakeEventCache(),
            blobCache = FakeBlobCache(),
            fetchRelayList = { _, _ -> relayListFetches++; answer() },
            fetchManifest = { _, _ -> buildRootSiteEvent(pubkey, paths, servers) },
            fetchBlossomList = { _, _ -> blossomListFetches++; answer() },
            fetchBlob = { _, _ -> BlobFetchResult("x".toByteArray(), null) },
            failedLookups = FailedLookups(ttlMs = 1_000, now = { time }),
        )

        suspend fun openAll() = paths.map { (path, _) ->
            try {
                resolveSiteResource(npubFor(pubkey), path, deps).status
            } catch (e: GatewayError) {
                e.status
            }
        }
    }

    @Test
    fun `lists that do not exist are looked up once for all files of a site`() = runTest {
        val site = SiteWithoutLists(files = 8, servers = emptyList())
        assertEquals(List(8) { 404 }, site.openAll())
        assertEquals(1, site.relayListFetches)
        assertEquals(1, site.blossomListFetches)
    }

    @Test
    fun `lists that did not exist are looked up again after a while`() = runTest {
        val site = SiteWithoutLists(files = 2)
        site.time = 5_000
        SiteLookup(SiteAddress.Root(pubkey), site.deps).relays()
        site.time = 5_999
        SiteLookup(SiteAddress.Root(pubkey), site.deps).relays()
        assertEquals(1, site.relayListFetches)
        site.time = 6_000
        SiteLookup(SiteAddress.Root(pubkey), site.deps).relays()
        assertEquals(2, site.relayListFetches)
    }

    @Test
    fun `without an answer, lists are not looked up again for every file either`() = runTest {
        val site = SiteWithoutLists(files = 3, servers = emptyList()) { throw NoRelayAnsweredException() }
        assertEquals(List(3) { 502 }, site.openAll())
        assertEquals(1, site.relayListFetches)
        assertEquals(1, site.blossomListFetches)
    }

    @Test
    fun `what one author lacks is not assumed of another`() = runTest {
        val site = SiteWithoutLists(files = 1)
        SiteLookup(SiteAddress.Root(pubkey), site.deps).blossomServers()
        SiteLookup(SiteAddress.Root("b".repeat(64)), site.deps).blossomServers()
        assertEquals(2, site.blossomListFetches)
    }

    @Test
    fun `relays are not looked up for a file that is saved`() = runTest {
        val site = SiteWithoutLists(files = 1)
        site.openAll()
        site.time = 1_000_000
        site.openAll()
        assertEquals(1, site.relayListFetches)
    }

    @Test
    fun `an opened site keeps working when its manifest cannot be renewed`() = runTest {
        for (answer in listOf<() -> Event?>({ null }, { throw NoRelayAnsweredException() })) {
            var fetches = 0
            val cache = FakeEventCache()
            val site = SiteWithoutLists(files = 5)
            val original = site.deps.fetchManifest
            site.deps.copy(eventCache = cache).let { SiteLookup(SiteAddress.Root(pubkey), it).manifest() }
            cache.moveToStale("manifest:$pubkey")

            val deps = site.deps.copy(eventCache = cache, fetchManifest = { _, _ -> fetches++; answer() })
            for ((path, _) in site.paths) {
                assertEquals(200, resolveSiteResource(npubFor(pubkey), path, deps).status)
            }
            assertEquals("not for every file", 1, fetches)

            // After a while it tries again, and finds the manifest.
            site.time += 1_000
            var renewed = false
            val online = deps.copy(fetchManifest = { address, relays -> renewed = true; original(address, relays) })
            resolveSiteResource(npubFor(pubkey), "/1.html", online)
            assertTrue(renewed)
        }
    }

    @Test
    fun `it is not said that something does not exist if no relay answered`() = runTest {
        suspend fun errorOf(deps: GatewayDeps) =
            assertThrows(GatewayError::class.java) { runBlocking { resolveSiteResource(npubFor(pubkey), "/1.html", deps) } }

        val noManifest = SiteWithoutLists(files = 1).deps.copy(fetchManifest = { _, _ -> throw NoRelayAnsweredException() })
        val noServers = SiteWithoutLists(files = 1, servers = emptyList()) { throw NoRelayAnsweredException() }.deps
        for (deps in listOf(noManifest, noServers)) {
            assertEquals(502, errorOf(deps).status)
            assertTrue(errorOf(deps).message!!.startsWith("No relay answered"))
        }
    }

    @Test
    fun `the newest manifest is kept`() = runTest {
        val now = System.currentTimeMillis() / 1000
        fun manifest(createdAt: Long, id: Int = 5) =
            RootSiteEvent("%064x".format(id), pubkey, createdAt, emptyArray(), "", "0".repeat(128))

        /** Which one is used after [first] and then [second] came from the relays. */
        suspend fun after(first: Event, second: Event): Event? {
            var onRelay = first
            val deps = SiteWithoutLists(files = 1).deps.copy(eventCache = FakeEventCache(), fetchManifest = { _, _ -> onRelay })
            val lookup = SiteLookup(SiteAddress.Root(pubkey), deps, refresh = true)
            assertSame(first, lookup.manifest())
            onRelay = second
            val latest = lookup.manifest()
            assertSame("the gateway serves the same one", latest, SiteLookup(SiteAddress.Root(pubkey), deps).manifest())
            return latest
        }

        val older = manifest(now - 200)
        val newer = manifest(now - 100)
        assertSame(newer, after(older, newer))
        // A relay that lags behind must not bring back the old site.
        assertSame(newer, after(newer, older))
        // Same date: the lower id counts.
        val low = manifest(now - 100, id = 1)
        assertSame(low, after(newer, low))
        assertSame(low, after(low, newer))
        // An author who got the date wrong can still publish a new version.
        assertSame(newer, after(manifest(now * 1000), newer))
        assertSame(newer, after(manifest(now + 3_600), newer))
    }

    @Test
    fun `a site cannot find out which files of other authors are saved`() = runTest {
        val site = SiteWithoutLists(files = 1)
        val cache = InMemoryBlobCacheAdapter()
        val visited = site.deps.copy(blobCache = cache)
        assertEquals(200, resolveSiteResource(npubFor(pubkey), "/1.html", visited).status)

        assertNotNull(cache.get(pubkey, site.paths.single().second))

        // Another author names the same file, but it is not on their server.
        val probing = visited.copy(eventCache = FakeEventCache(), fetchBlob = { _, _ -> null })
        val other = npubFor("b".repeat(64))
        val error = assertThrows(GatewayError::class.java) { runBlocking { resolveSiteResource(other, "/1.html", probing) } }
        assertEquals(502, error.status)
    }

    @Test
    fun `a site whose author moved to other relays is found when it is opened`() = runTest {
        for (answerOfOldRelays in listOf<() -> Event?>({ null }, { throw NoRelayAnsweredException() })) {
            val cache = FakeEventCache()
            val manifest = buildRootSiteEvent(pubkey, emptyList(), emptyList())
            var list = buildRelayListEvent(pubkey, listOf("wss://old.example" to "write"))
            var listFetches = 0
            val askedForLists = mutableListOf<Set<String>>()
            val deps = SiteWithoutLists(files = 1).deps.copy(
                eventCache = cache,
                fetchRelayList = { _, _ -> listFetches++; list },
                fetchManifest = { _, relays ->
                    if (relays.any { "new.example" in it.url }) manifest else answerOfOldRelays()
                },
                fetchBlossomList = { _, relays -> askedForLists += relays.map { it.url }.toSet(); null },
            )
            SiteLookup(SiteAddress.Root(pubkey), deps).relays()
            list = buildRelayListEvent(pubkey, listOf("wss://new.example" to "write"), createdAt = 1_700_000_001L)

            val lookup = SiteLookup(SiteAddress.Root(pubkey), deps, refresh = true)
            assertSame(manifest, lookup.manifest())
            assertEquals(2, listFetches)
            lookup.blossomServers()
            assertEquals(listOf(setOf("wss://new.example/")), askedForLists)
        }
    }

    // ── 12. All Blossom servers fail → 502 ────────────────────────────────

    @Test
    fun `all blossom servers fail throws GatewayError 502`() = runTest {
        val manifest = buildRootSiteEvent(
            pubkey,
            paths = listOf("/index.html" to sha256Index),
            servers = listOf("https://server.example"),
        )

        val deps = GatewayDeps(
            eventCache = FakeEventCache(),
            blobCache = FakeBlobCache(),
            fetchRelayList = { _, _ -> null },
            fetchManifest = { _, _ -> manifest },
            fetchBlossomList = { _, _ -> null },
            fetchBlob = { _, _ -> null }, // all servers fail
        )

        try {
            resolveSiteResource(npubFor(pubkey), "/", deps)
            fail("expected GatewayError")
        } catch (e: GatewayError) {
            assertEquals(502, e.status)
            assertEquals("Bad Gateway", e.statusText)
            assertTrue(
                "expected 'Could not fetch' in: ${e.message}",
                e.message!!.contains("Could not fetch"),
            )
        }
    }

    @Test
    fun `unreachable blossom servers throw GatewayError 502 naming the network`() = runTest {
        val manifest = buildRootSiteEvent(
            pubkey,
            paths = listOf("/index.html" to sha256Index),
            servers = listOf("https://server.example"),
        )
        val deps = GatewayDeps(
            eventCache = FakeEventCache(),
            blobCache = FakeBlobCache(),
            fetchRelayList = { _, _ -> null },
            fetchManifest = { _, _ -> manifest },
            fetchBlossomList = { _, _ -> null },
            fetchBlob = { _, _ ->
                throw BlobServersUnreachableException(java.net.UnknownHostException("x"))
            },
        )

        try {
            resolveSiteResource(npubFor(pubkey), "/", deps)
            fail("expected GatewayError")
        } catch (e: GatewayError) {
            assertEquals(502, e.status)
            assertEquals("Bad Gateway", e.statusText)
            assertTrue(e.message!!.contains("Could not download"))
            assertTrue(e.message!!.contains("UnknownHostException"))
        }
    }

    // ── 13. Blossom server dedup (manifest + user) ────────────────────────

    @Test
    fun `servers of the author are tried after those in the manifest, each once`() = runTest {
        val manifest = buildRootSiteEvent(
            pubkey,
            paths = listOf("/index.html" to sha256Index),
            servers = listOf("https://server1.example", "https://server2.example/"),
        )
        val blossomList = buildBlossomListEvent(
            pubkey,
            servers = listOf("https://server2.example", "https://server3.example", "https://server4.example"),
        )

        val seenServers = mutableListOf<List<String>>()
        val deps = GatewayDeps(
            eventCache = FakeEventCache(),
            blobCache = FakeBlobCache(),
            fetchRelayList = { _, _ -> null },
            fetchManifest = { _, _ -> manifest },
            fetchBlossomList = { _, _ -> blossomList },
            fetchBlob = { _, servers ->
                seenServers += servers
                if ("https://server4.example" in servers) BlobFetchResult("x".toByteArray(), null) else null
            },
        )

        assertEquals(200, resolveSiteResource(npubFor(pubkey), "/", deps).status)

        // The trailing slash does not make server2.example another server.
        val expected = listOf(
            listOf("https://server1.example", "https://server2.example/"),
            listOf("https://server3.example", "https://server4.example"),
        )
        assertEquals(expected, seenServers)
    }

    @Test
    fun `the server list of the author is only looked up when needed`() = runTest {
        val site = SiteWithoutLists(files = 2)
        assertEquals(listOf(200, 200), site.openAll())
        assertEquals(0, site.blossomListFetches)
    }

    @Test
    fun `a file is found on the author's server if those in the manifest are unreachable`() = runTest {
        val deps = SiteWithoutLists(files = 1).deps.copy(
            fetchBlossomList = { _, _ -> buildBlossomListEvent(pubkey, listOf("https://other.example")) },
            fetchBlob = { _, servers ->
                if (servers == listOf("https://other.example")) BlobFetchResult("x".toByteArray(), null)
                else throw BlobServersUnreachableException(IOException())
            },
        )
        assertEquals(200, resolveSiteResource(npubFor(pubkey), "/1.html", deps).status)
    }

    @Test
    fun `the network is only blamed if no server answered`() = runTest {
        suspend fun messageFor(vararg answers: Boolean): String {
            val remaining = answers.toMutableList()
            val deps = SiteWithoutLists(files = 1).deps.copy(
                fetchBlossomList = { _, _ -> buildBlossomListEvent(pubkey, listOf("https://other.example")) },
                fetchBlob = { _, _ -> if (remaining.removeAt(0)) null else throw BlobServersUnreachableException(IOException()) },
            )
            return try {
                resolveSiteResource(npubFor(pubkey), "/1.html", deps)
                "found"
            } catch (e: GatewayError) {
                assertEquals(502, e.status)
                e.message!!
            }
        }
        assertTrue(messageFor(false, false).contains("offline"))
        for (answers in listOf(booleanArrayOf(true, false), booleanArrayOf(false, true), booleanArrayOf(true, true))) {
            assertFalse(messageFor(*answers).contains("offline"))
        }
    }

    // ── 14. Empty manifest paths → 404 ────────────────────────────────────

    @Test
    fun `empty manifest paths and no 404 page returns GatewayError 404`() = runTest {
        val manifest = buildRootSiteEvent(
            pubkey,
            paths = emptyList(),
            servers = listOf("https://server.example"),
        )

        val deps = GatewayDeps(
            eventCache = FakeEventCache(),
            blobCache = FakeBlobCache(),
            fetchRelayList = { _, _ -> null },
            fetchManifest = { _, _ -> manifest },
            fetchBlossomList = { _, _ -> null },
            fetchBlob = { _, _ -> null },
        )

        try {
            resolveSiteResource(npubFor(pubkey), "/anything", deps)
            fail("expected GatewayError")
        } catch (e: GatewayError) {
            assertEquals(404, e.status)
            assertTrue(
                "expected 'Path not found' in: ${e.message}",
                e.message!!.contains("Path not found"),
            )
        }
    }

    // ── 15. No manifest servers and no 10063 event → 404 (NIP-5A MUST) ────

    @Test
    fun `no manifest servers and no blossom list throws GatewayError 404`() = runTest {
        // Manifest has paths but no `server` tags; no kind 10063 event for
        // the pubkey. NIP-5A: host MUST respond 404 — fetchBlob must never
        // be called.
        val manifest = buildRootSiteEvent(
            pubkey,
            paths = listOf("/index.html" to sha256Index),
            servers = emptyList(),
        )

        var fetchBlobCalls = 0
        val deps = GatewayDeps(
            eventCache = FakeEventCache(),
            blobCache = FakeBlobCache(),
            fetchRelayList = { _, _ -> null },
            fetchManifest = { _, _ -> manifest },
            fetchBlossomList = { _, _ -> null },
            fetchBlob = { _, _ -> fetchBlobCalls++; null },
        )

        try {
            resolveSiteResource(npubFor(pubkey), "/", deps)
            fail("expected GatewayError")
        } catch (e: GatewayError) {
            assertEquals(404, e.status)
            assertEquals("Not Found", e.statusText)
            assertTrue(
                "expected 'No Blossom servers' in: ${e.message}",
                e.message!!.contains("No Blossom servers"),
            )
        }
        assertEquals(0, fetchBlobCalls)
    }

    // ── In-memory fakes ───────────────────────────────────────────────────

    /**
     * Two-tier in-memory event cache. `fresh` is what `get(key, false)` sees;
     * `stale` is only visible to `get(key, true)`. Tests can call
     * [moveToStale] to simulate TTL expiry.
     */
    class FakeEventCache : EventCacheAdapter {
        val fresh = mutableMapOf<String, Event>()
        val stale = mutableMapOf<String, Event>()
        val gets = mutableListOf<Pair<String, Boolean>>()
        val sets = mutableListOf<String>()

        override suspend fun get(key: String, allowStale: Boolean): Event? {
            gets.add(key to allowStale)
            return fresh[key] ?: if (allowStale) stale[key] else null
        }

        override suspend fun set(key: String, event: Event) {
            sets.add(key)
            fresh[key] = event
        }

        @Suppress("unused")
        fun moveToStale(key: String) {
            fresh.remove(key)?.let { stale[key] = it }
        }
    }

    class FakeBlobCache : BlobCacheAdapter {
        val store = mutableMapOf<String, CachedBlob>()
        val gets = mutableListOf<String>()
        val sets = mutableListOf<String>()

        override suspend fun get(author: String, sha256: String): CachedBlob? {
            gets.add(sha256)
            return store[sha256]
        }

        override suspend fun set(author: String, sha256: String, body: ByteArray, contentType: String) {
            sets.add(sha256)
            store[sha256] = CachedBlob(body, contentType)
        }
    }

    // ── Test event builders ───────────────────────────────────────────────

    /**
     * Build an `AdvertisedRelayListEvent` (NIP-65) with the given relay URLs.
     * Each entry is a (url, marker) pair; marker is null/"read"/"write".
     */
    private fun buildRelayListEvent(
        pubkey: String,
        relayMarkers: List<Pair<String, String?>>,
        createdAt: Long = 1_700_000_000L,
    ): AdvertisedRelayListEvent {
        val tags: Array<Array<String>> = relayMarkers.map { (url, marker) ->
            if (marker != null) arrayOf("r", url, marker) else arrayOf("r", url)
        }.toTypedArray()
        return AdvertisedRelayListEvent(
            id = "0".repeat(64),
            pubKey = pubkey,
            createdAt = createdAt,
            tags = tags,
            content = "",
            sig = "0".repeat(128),
        )
    }

    /** Build a `RootSiteEvent` (kind 15128). */
    private fun buildRootSiteEvent(
        pubkey: String,
        paths: List<Pair<String, String>>,
        servers: List<String>,
    ): RootSiteEvent {
        val pathTags = paths.map { (p, h) -> arrayOf("path", p, h) }
        val serverTags = servers.map { arrayOf("server", it) }
        val tags: Array<Array<String>> = (pathTags + serverTags).toTypedArray()
        return RootSiteEvent(
            id = "0".repeat(64),
            pubKey = pubkey,
            createdAt = 1_700_000_000L,
            tags = tags,
            content = "",
            sig = "0".repeat(128),
        )
    }

    /** Build a `NamedSiteEvent` (kind 35128) with a `d` tag. */
    private fun buildNamedSiteEvent(
        pubkey: String,
        identifier: String,
        paths: List<Pair<String, String>>,
        servers: List<String>,
    ): NamedSiteEvent {
        val dTag = arrayOf("d", identifier)
        val pathTags = paths.map { (p, h) -> arrayOf("path", p, h) }
        val serverTags = servers.map { arrayOf("server", it) }
        val tags: Array<Array<String>> = (listOf(dTag) + pathTags + serverTags).toTypedArray()
        return NamedSiteEvent(
            id = "0".repeat(64),
            pubKey = pubkey,
            createdAt = 1_700_000_000L,
            tags = tags,
            content = "",
            sig = "0".repeat(128),
        )
    }

    /** Build a `BlossomServersEvent` (kind 10063). */
    private fun buildBlossomListEvent(
        pubkey: String,
        servers: List<String>,
    ): BlossomServersEvent {
        val tags: Array<Array<String>> = servers.map { arrayOf("server", it) }.toTypedArray()
        return BlossomServersEvent(
            id = "0".repeat(64),
            pubKey = pubkey,
            createdAt = 1_700_000_000L,
            tags = tags,
            content = "",
            sig = "0".repeat(128),
        )
    }

    // ── Address segment helpers ──────────────────────────────────────────

    /** Encode a hex pubkey as an `npub1...` bech32 string via Quartz. */
    private fun npubFor(pubkeyHex: String): String = NPub.create(pubkeyHex)

    // Keep the unused import live so future tests can use it without needing
    // to re-add the import.
    @Suppress("unused")
    private val unusedNormalizer = RelayUrlNormalizer
}
