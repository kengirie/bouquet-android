package io.github.kengirie.bouquet.nostr

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.EventAssembler
import com.vitorpamplona.quartz.nip01Core.crypto.EventHasher
import com.vitorpamplona.quartz.nip01Core.crypto.KeyPair
import com.vitorpamplona.quartz.nip01Core.crypto.verifyId
import com.vitorpamplona.quartz.nip01Core.crypto.verifySignature
import com.vitorpamplona.quartz.nip01Core.relay.client.NostrClient
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer
import com.vitorpamplona.quartz.nip01Core.relay.sockets.okhttp.BasicOkHttpWebSocket
import com.vitorpamplona.quartz.nip01Core.signers.NostrSignerSync
import com.vitorpamplona.quartz.nip5aStaticWebsites.NamedSiteEvent
import com.vitorpamplona.quartz.nip5aStaticWebsites.RootSiteEvent
import io.github.kengirie.bouquet.config.Defaults
import io.github.kengirie.bouquet.core.SiteAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.measureTimedValue

/**
 * Checks that events a relay forged, altered or picked wrongly never get past
 * [fetchOne] / [fetchMany], and that a failing relay does not hold them up.
 * Uses really signed events and real WebSocket relays, so it also covers
 * Quartz's parsing, signature check and connection handling.
 */
class RelayFetcherTest {
    private val author = NostrSignerSync(KeyPair())
    private val attacker = NostrSignerSync(KeyPair())

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val http = OkHttpClient()
    private val client = NostrClient(BasicOkHttpWebSocket.Builder { _ -> http }, scope)
    private val relays = mutableListOf<Closeable>()

    private val rootFilter = Filter(kinds = listOf(RootSiteEvent.KIND), authors = listOf(author.pubKey))

    @After
    fun tearDown() {
        scope.cancel()
        http.dispatcher.cancelAll()
        relays.forEach { it.close() }
    }

    // ── isAuthenticAnswerTo ───────────────────────────────────────────────

    @Test
    fun `genuine event is accepted, also after a JSON round trip`() {
        val event = rootSite(author)
        assertTrue(event.isAuthenticAnswerTo(rootFilter))
        assertTrue(Event.fromJson(event.toJson()).isAuthenticAnswerTo(rootFilter))
    }

    @Test
    fun `altered content is rejected`() {
        val event = rootSite(author)
        val altered = event.copy(tags = arrayOf(arrayOf("path", "/index.html", "f".repeat(64))))
        assertFalse(altered.isAuthenticAnswerTo(rootFilter))
    }

    @Test
    fun `altered content with a recomputed id is rejected`() {
        // The id is right for the content, so only the signature gives it away.
        val forged = rootSite(attacker).let { attackers ->
            attackers.copy(pubKey = author.pubKey).withRecomputedId()
        }
        assertFalse(forged.isAuthenticAnswerTo(rootFilter))
    }

    @Test
    fun `malformed id, key and signature are rejected without throwing`() {
        val event = rootSite(author)
        val anyAuthor = Filter(kinds = listOf(RootSiteEvent.KIND))
        // "あ" makes Quartz's hex decoder throw; "z" is silently decoded.
        for (bad in listOf("", "0", "zz", "z".repeat(64), "0".repeat(64), "0".repeat(128), "あ".repeat(64), "あ".repeat(128))) {
            assertFalse("sig=$bad", event.copy(sig = bad).isAuthenticAnswerTo(anyAuthor))
            assertFalse("id=$bad", event.copy(id = bad).isAuthenticAnswerTo(anyAuthor))
            // Recompute the id, or the id check would reject these first.
            val badKey = event.copy(pubKey = bad).withRecomputedId()
            assertFalse("pubKey=$bad", badKey.isAuthenticAnswerTo(anyAuthor))
        }
    }

    @Test
    fun `signed event that spells its public key in uppercase is rejected`() {
        val key = KeyPair()
        val event = EventAssembler.hashAndSign<RootSiteEvent>(
            NostrSignerSync(key).pubKey.uppercase(), 1_700_000_000L, RootSiteEvent.KIND, arrayOf(pathTag), "", key.privKey!!, null,
        )
        assertTrue("signature itself is good", event.verifyId() && event.verifySignature())
        assertFalse(event.isAuthenticAnswerTo(Filter(kinds = listOf(RootSiteEvent.KIND))))
    }

    @Test
    fun `genuine event that does not answer the filter is rejected`() {
        assertFalse("other author", rootSite(attacker).isAuthenticAnswerTo(rootFilter))
        assertFalse("other kind", namedSite(author, "blog").isAuthenticAnswerTo(rootFilter))
        val blog = Filter(
            kinds = listOf(NamedSiteEvent.KIND),
            authors = listOf(author.pubKey),
            tags = mapOf("d" to listOf("blog")),
        )
        assertTrue(namedSite(author, "blog").isAuthenticAnswerTo(blog))
        assertFalse("other d tag", namedSite(author, "shop").isAuthenticAnswerTo(blog))
    }

    // ── Through a relay ───────────────────────────────────────────────────

    @Test
    fun `fetchManifest ignores a forged event and waits for the genuine one`() = runBlocking {
        val genuine = rootSite(author)
        val lying = relay(genuine.copy(tags = emptyArray()), rootSite(attacker))
        val honest = relay(genuine, delayMs = 500)
        val got = client.fetchManifest(SiteAddress.Root(author.pubKey), setOf(lying, honest))
        assertEquals(genuine.id, got?.id)
        // The forgery reuses the genuine id, so compare what it altered too.
        assertEquals(1, got?.tags?.size)
        assertTrue(got is RootSiteEvent)
    }

    @Test
    fun `fetchOne returns null when relays only send forged events`() = runBlocking {
        val lying = relay(rootSite(author).copy(sig = "0".repeat(128)), rootSite(attacker))
        assertNull(client.fetchOne(setOf(lying), rootFilter))
    }

    @Test
    fun `fetchMany keeps genuine events even if a forgery reuses their id first`() = runBlocking {
        val root = rootSite(author)
        val named = namedSite(attacker, "blog")
        val got = client.fetchMany(
            setOf(relay(root.copy(tags = emptyArray()), root, root, named.copy(sig = root.sig), named)),
            Filter(kinds = listOf(RootSiteEvent.KIND, NamedSiteEvent.KIND)),
        )
        assertEquals(setOf(root.id, named.id), got.map { it.id }.toSet())
        assertEquals(1, got.first { it.id == root.id }.tags.size)
    }

    @Test
    fun `fetchMany drops genuine events that do not answer the filter`() = runBlocking {
        val root = rootSite(author)
        val got = client.fetchMany(setOf(relay(rootSite(attacker), namedSite(author, "blog"), root)), rootFilter)
        assertEquals(listOf(root.id), got.map { it.id })
    }

    // ── Failing relays ────────────────────────────────────────────────────

    @Test
    fun `fetchMany does not wait for a relay that failed`() = runBlocking {
        val root = rootSite(author)
        val failures = mapOf(
            "HTTP 503" to rejectingRelay(),
            "connection refused" to refusingRelay(),
            "drops the connection after the REQ" to relay { ws, _ -> ws.cancel() },
            "CLOSED" to relay { ws, subId -> ws.send("""["CLOSED","$subId","auth-required: no"]""") },
        )
        for ((name, failing) in failures) {
            // The second query matters too: after a 503 Quartz has stopped
            // trying the relay and would not report the failure again.
            for (attempt in 1..2) {
                val got = assertFasterThan(TIMEOUT_MS / 2, "$name, query $attempt") {
                    client.fetchMany(setOf(failing, relay(root)), rootFilter, TIMEOUT_MS, connectGraceMs = TIMEOUT_MS)
                }
                assertEquals(name, listOf(root.id), got.map { it.id })
            }
        }
    }

    @Test
    fun `fetchOne gives up as soon as every relay has answered or failed`() = runBlocking {
        val all = setOf(relay(), rejectingRelay(), refusingRelay(), relay { ws, _ -> ws.cancel() })
        for (attempt in 1..2) {
            assertNull(assertFasterThan(TIMEOUT_MS / 2, "query $attempt") { client.fetchOne(all, rootFilter, TIMEOUT_MS) })
        }
    }

    @Test
    fun `fetchMany gives up as soon as every relay has failed`() = runBlocking {
        val got = assertFasterThan(TIMEOUT_MS / 2, "all failed") {
            client.fetchMany(setOf(rejectingRelay(), refusingRelay()), rootFilter, TIMEOUT_MS)
        }
        assertEquals(emptyList<Event>(), got)
    }

    @Test
    fun `events sent just before a relay drops the connection are kept`() = runBlocking {
        // Big enough that many are still being processed when the drop is noticed.
        val events = List(30) { namedSite(author, "site$it", paths = 1_000) }
        val dropping = relay { ws, subId ->
            events.forEach { ws.send("""["EVENT","$subId",${it.toJson()}]""") }
            while (ws.queueSize() > 0) Thread.sleep(1)
            ws.cancel()
        }
        val got = assertFasterThan(TIMEOUT_MS / 2, "drop") {
            client.fetchMany(setOf(dropping), Filter(kinds = listOf(NamedSiteEvent.KIND)), TIMEOUT_MS)
        }
        assertEquals(events.map { it.id }.toSet(), got.map { it.id }.toSet())
    }

    @Test
    fun `a relay that drops a reused connection is asked again`() = runBlocking {
        val root = rootSite(author)
        val reqs = AtomicInteger()
        val stale = relay { ws, subId ->
            if (reqs.incrementAndGet() == 2) ws.cancel() else ws.answer(subId, root)
        }
        assertEquals(root.id, client.fetchOne(setOf(stale), rootFilter, TIMEOUT_MS)?.id)
        assertEquals(root.id, client.fetchOne(setOf(stale), rootFilter, TIMEOUT_MS)?.id)
        assertEquals(3, reqs.get())
    }

    @Test
    fun `fetchMany stops waiting for an unreachable relay once another has answered`() = runBlocking {
        val root = rootSite(author)
        val got = assertFasterThan(TIMEOUT_MS / 2, "unreachable") {
            client.fetchMany(setOf(unreachableRelay(), relay(root)), rootFilter, TIMEOUT_MS, connectGraceMs = 500)
        }
        assertEquals(listOf(root.id), got.map { it.id })
    }

    @Test
    fun `fetchMany waits for a relay that connected but answers late`() = runBlocking {
        val root = rootSite(author)
        val late = relay(root, delayMs = 2_000)
        val got = client.fetchMany(setOf(relay(), late), rootFilter, TIMEOUT_MS, connectGraceMs = 500)
        assertEquals(listOf(root.id), got.map { it.id })
    }

    @Test
    fun `fetchMany waits for slow connections while no relay has answered`() = runBlocking {
        val root = rootSite(author)
        val slow = relay(root, connectDelayMs = 2_000)
        val got = client.fetchMany(setOf(slow, rejectingRelay()), rootFilter, TIMEOUT_MS, connectGraceMs = 500)
        assertEquals(listOf(root.id), got.map { it.id })
    }

    @Test
    fun `fetchOne waits for a relay that is slow to connect`() = runBlocking {
        val root = rootSite(author)
        val slow = relay(root, connectDelayMs = Defaults.TIMELINE_CONNECT_GRACE_MS + 1_000)
        assertEquals(root.id, client.fetchOne(setOf(relay(), rejectingRelay(), slow), rootFilter)?.id)
    }

    @Test
    fun `timeout still ends a query that nobody answers`() = runBlocking {
        val silent = relay { _, _ -> }
        val got = assertFasterThan(TIMEOUT_MS / 2, "silent") {
            client.fetchMany(setOf(silent, unreachableRelay(), relay(rootSite(author))), rootFilter, timeoutMs = 1_000)
        }
        assertEquals(1, got.size)
        assertNull(assertFasterThan(TIMEOUT_MS / 2, "silent") { client.fetchOne(setOf(silent), rootFilter, timeoutMs = 1_000) })
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private val pathTag = arrayOf("path", "/index.html", "a".repeat(64))

    private fun rootSite(signer: NostrSignerSync): Event =
        signer.sign<RootSiteEvent>(1_700_000_000L, RootSiteEvent.KIND, arrayOf(pathTag), "")

    private fun namedSite(signer: NostrSignerSync, d: String, paths: Int = 1): Event =
        signer.sign<NamedSiteEvent>(1_700_000_000L, NamedSiteEvent.KIND, arrayOf(arrayOf("d", d)) + Array(paths) { pathTag }, "")

    private fun Event.copy(
        id: String = this.id,
        pubKey: String = this.pubKey,
        tags: Array<Array<String>> = this.tags,
        sig: String = this.sig,
    ) = Event(id, pubKey, createdAt, kind, tags, content, sig)

    private fun Event.withRecomputedId() = copy(id = EventHasher.hashId(pubKey, createdAt, kind, tags, content))

    private suspend fun <T> assertFasterThan(limitMs: Long, message: String, block: suspend () -> T): T {
        val (value, took) = measureTimedValue { block() }
        assertTrue("$message: took $took", took < limitMs.milliseconds)
        return value
    }

    /** A relay that answers every REQ with [events] followed by EOSE. */
    private fun relay(vararg events: Event, delayMs: Long = 0, connectDelayMs: Long = 0): NormalizedRelayUrl =
        relay(connectDelayMs) { webSocket, subId ->
            Thread.sleep(delayMs)
            webSocket.answer(subId, *events)
        }

    private fun WebSocket.answer(subId: String, vararg events: Event) {
        events.forEach { send("""["EVENT","$subId",${it.toJson()}]""") }
        send("""["EOSE","$subId"]""")
    }

    /** A relay that handles every REQ with [onReq], given the subscription id. */
    private fun relay(connectDelayMs: Long = 0, onReq: (WebSocket, String) -> Unit): NormalizedRelayUrl {
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val subId = Regex("""^\["REQ","([^"]+)"""").find(text)?.groupValues?.get(1) ?: return
                onReq(webSocket, subId)
            }
        }
        return server {
            Thread.sleep(connectDelayMs)
            MockResponse.Builder().webSocketUpgrade(listener).build()
        }
    }

    /** A server that turns WebSocket connections down. */
    private fun rejectingRelay() = server { MockResponse.Builder().code(503).build() }

    /** Nothing listens on this port any more. */
    private fun refusingRelay() = localRelay(ServerSocket(0).use { it.localPort })

    /** Takes the TCP connection but never says anything. */
    private fun unreachableRelay() = localRelay(ServerSocket(0).also { relays += it }.localPort)

    private fun server(respond: () -> MockResponse): NormalizedRelayUrl {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = respond()
        }
        server.start()
        relays += server
        return localRelay(server.port)
    }

    private fun localRelay(port: Int) = RelayUrlNormalizer.normalize("ws://127.0.0.1:$port/")

    private companion object {
        /** Far longer than any query here should take. */
        const val TIMEOUT_MS = 8_000L
    }
}
