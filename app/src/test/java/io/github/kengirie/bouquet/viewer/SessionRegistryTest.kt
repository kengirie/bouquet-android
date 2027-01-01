package io.github.kengirie.bouquet.viewer

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip19Bech32.entities.NPub
import com.vitorpamplona.quartz.nip5aStaticWebsites.RootSiteEvent
import io.github.kengirie.bouquet.core.BlobCacheAdapter
import io.github.kengirie.bouquet.core.BlobFetchResult
import io.github.kengirie.bouquet.core.CachedBlob
import io.github.kengirie.bouquet.core.EventCacheAdapter
import io.github.kengirie.bouquet.core.GatewayDeps
import io.github.kengirie.bouquet.core.encodePubkeyB36
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Smoke tests for the loopback gateway listener. Each test spins up a real
 * NanoHTTPD server on a loopback port and exercises it with
 * OkHttp, so we cover the actual `serve()` path including HEAD/GET/POST
 * dispatch and error rendering.
 */
class SessionRegistryTest {

    private val pubkey = "a".repeat(64)
    private val sha256Index = "abcdef0123456789".repeat(4)
    private val httpClient = OkHttpClient.Builder()
        .callTimeout(5, TimeUnit.SECONDS)
        // Browsers resolve *.localhost by themselves; the JVM asks the system.
        .dns { listOf(InetAddress.getByAddress(it, byteArrayOf(127, 0, 0, 1))) }
        .build()

    private fun npubFor(pubkeyHex: String): String = NPub.create(pubkeyHex)

    private class MemEventCache : EventCacheAdapter {
        val store = ConcurrentHashMap<String, Event>()
        override suspend fun get(key: String, allowStale: Boolean): Event? = store[key]
        override suspend fun set(key: String, event: Event) {
            store[key] = event
        }
    }

    private class MemBlobCache : BlobCacheAdapter {
        val store = ConcurrentHashMap<String, CachedBlob>()
        override suspend fun get(author: String, sha256: String): CachedBlob? = store[author + sha256]
        override suspend fun set(author: String, sha256: String, body: ByteArray, contentType: String) {
            store[author + sha256] = CachedBlob(body, contentType)
        }
    }

    private fun buildRootSite(): RootSiteEvent {
        val tags: Array<Array<String>> = arrayOf(
            arrayOf("path", "/index.html", sha256Index),
            arrayOf("server", "https://server.example"),
        )
        return RootSiteEvent(
            id = "0".repeat(64),
            pubKey = pubkey,
            createdAt = 1_700_000_000L,
            tags = tags,
            content = "",
            sig = "0".repeat(128),
        )
    }

    private fun deps(blob: ByteArray): GatewayDeps = GatewayDeps(
        eventCache = MemEventCache(),
        blobCache = MemBlobCache(),
        fetchRelayList = { _, _ -> null },
        fetchManifest = { _, _ -> buildRootSite() },
        fetchBlossomList = { _, _ -> null },
        fetchBlob = { _, _ -> BlobFetchResult(blob, "text/html; charset=utf-8") },
    )

    @Test
    fun `happy path serves resolved blob bytes`() {
        val expected = "<html>hi</html>".toByteArray()
        val registry = SessionRegistry(deps(expected))
        val session = registry.createSession(npubFor(pubkey))
        try {
            val request = Request.Builder()
                .url(session.url)
                .get()
                .build()
            httpClient.newCall(request).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("text/html; charset=utf-8", resp.header("Content-Type"))
                assertEquals("no-store", resp.header("Cache-Control"))
                val body = resp.body.bytes()
                assertEquals(String(expected), String(body))
            }
        } finally {
            registry.closeAllSessions()
        }
    }

    @Test
    fun `every site gets its own host, whatever way its address is written`() {
        val registry = SessionRegistry(deps("x".toByteArray()), sweepIntervalMs = 0L)
        val npub = npubFor(pubkey)
        val named = encodePubkeyB36(pubkey)!! + "blog"
        try {
            for ((input, label) in listOf(
                npub to npub,
                " nostr:$npub\n" to npub,
                npubFor("b".repeat(64)) to npubFor("b".repeat(64)),
                named to named,
                named + "2" to named + "2",
                "not an address" to "invalid",
            )) {
                val session = registry.createSession(input)
                assertEquals("http://$label.localhost:${session.port}/", session.url)
            }
        } finally {
            registry.closeAllSessions()
        }
    }

    @Test
    fun `requests for another host are refused`() {
        val lookups = AtomicInteger()
        val registry = SessionRegistry(
            deps("secret".toByteArray()).copy(
                fetchManifest = { _, _ ->
                    lookups.incrementAndGet()
                    buildRootSite()
                },
            ),
            sweepIntervalMs = 0L,
        )
        val session = registry.createSession(npubFor(pubkey))
        val host = "${npubFor(pubkey)}.localhost"
        try {
            for (other in listOf(
                "127.0.0.1:${session.port}",
                "localhost:${session.port}",
                "${npubFor("b".repeat(64))}.localhost:${session.port}",
                "www.$host:${session.port}",
                "$host.:${session.port}",
                "$host.example:${session.port}",
                "$host:${session.port + 1}",
                host,
                "",
                null,
            )) {
                val response = rawGet(session.port, other)
                assertTrue("Host: $other → $response", response.startsWith("HTTP/1.1 403 "))
                assertFalse(response.contains("secret"))
                assertFalse(response.contains(npubFor(pubkey)))
            }
            assertEquals(0, lookups.get())

            // Host names are case-insensitive.
            val own = rawGet(session.port, "${host.uppercase()}:${session.port}")
            assertTrue(own, own.startsWith("HTTP/1.1 200 "))
        } finally {
            registry.closeAllSessions()
        }
    }

    // Browsers try ::1 first for *.localhost. If Bouquet did not hold the port
    // there, another app could, and pose as the site.
    @Test
    fun `a session also answers on the IPv6 loopback address`() {
        val fakeNow = AtomicLong(0L)
        val registry = SessionRegistry(
            deps = deps("x".toByteArray()),
            clock = { fakeNow.get() },
            idleTimeoutMs = 1_000L,
            sweepIntervalMs = 0L,
        )
        val session = registry.createSession(npubFor(pubkey), idleTimeout = true)
        try {
            fakeNow.set(900L)
            val own = rawGet(session.port, "${session.host}:${session.port}", "::1")
            assertTrue(own, own.startsWith("HTTP/1.1 200 "))
            val other = rawGet(session.port, "[::1]:${session.port}", "::1")
            assertTrue(other, other.startsWith("HTTP/1.1 403 "))

            // Requests there keep the session open, and closing it ends both.
            fakeNow.set(1_800L)
            registry.sweepIdleSessions()
            assertEquals(1, registry.activeSessionCount)
            registry.closeSession(session.id)
            for (address in listOf("::1", "127.0.0.1")) {
                assertThrows(IOException::class.java) { Socket(address, session.port).close() }
            }
        } finally {
            registry.closeAllSessions()
        }
    }

    @Test
    fun `a port that is taken on one of the addresses is not used on the other`() {
        for ((takenOn, other) in listOf("127.0.0.1" to "::1", "::1" to "127.0.0.1")) {
            ServerSocket(0, 1, InetAddress.getByName(takenOn)).use { taken ->
                val ports = ArrayDeque(listOf(taken.localPort))
                val registry = SessionRegistry(
                    deps("x".toByteArray()),
                    sweepIntervalMs = 0L,
                    pickPort = { ports.removeFirstOrNull() ?: 0 },
                )
                val session = registry.createSession(npubFor(pubkey))
                try {
                    assertTrue("the taken port was not tried", ports.isEmpty())
                    assertNotEquals(taken.localPort, session.port)
                    assertThrows(IOException::class.java) { Socket(other, taken.localPort).close() }
                    for (address in listOf("::1", "127.0.0.1")) {
                        val own = rawGet(session.port, "${session.host}:${session.port}", address)
                        assertTrue(own, own.startsWith("HTTP/1.1 200 "))
                    }
                } finally {
                    registry.closeAllSessions()
                }
            }
        }
    }

    @Test
    fun `refused requests do not keep a browser session open`() {
        val fakeNow = AtomicLong(0L)
        val registry = SessionRegistry(
            deps = deps("x".toByteArray()),
            clock = { fakeNow.get() },
            idleTimeoutMs = 1_000L,
            sweepIntervalMs = 0L,
        )
        val session = registry.createSession(npubFor(pubkey), idleTimeout = true)
        try {
            fakeNow.set(900L)
            rawGet(session.port, "127.0.0.1:${session.port}")
            fakeNow.set(1_001L)
            registry.sweepIdleSessions()
            assertEquals(0, registry.activeSessionCount)
        } finally {
            registry.closeAllSessions()
        }
    }

    @Test
    fun `an invalid address still gets an error page`() {
        val registry = SessionRegistry(deps("x".toByteArray()), sweepIntervalMs = 0L)
        val session = registry.createSession("not an address")
        try {
            val request = Request.Builder().url(session.url).build()
            httpClient.newCall(request).execute().use { assertEquals(400, it.code) }
        } finally {
            registry.closeAllSessions()
        }
    }

    // The listener does not read request bodies. If the connection stayed open,
    // the body would be taken for the next request, and a site could get its own
    // page delivered under another site's host name.
    @Test
    fun `the body of a refused request is not taken for a request`() {
        val registry = SessionRegistry(deps("secret".toByteArray()), sweepIntervalMs = 0L)
        val session = registry.createSession(npubFor(pubkey))
        val own = "${session.host}:${session.port}"
        val body = "GET / HTTP/1.1\r\nHost: $own\r\nConnection: close\r\n\r\n"
        try {
            for ((host, status) in listOf("other.localhost:${session.port}" to 403, own to 405)) {
                val response = rawRequest(
                    session.port,
                    "POST / HTTP/1.1\r\nHost: $host\r\nContent-Length: ${body.length}\r\n\r\n$body",
                )
                assertTrue(response, response.startsWith("HTTP/1.1 $status "))
                assertEquals(1, Regex("HTTP/1\\.1 \\d").findAll(response).count())
                assertFalse(response.contains("secret"))
            }
        } finally {
            registry.closeAllSessions()
        }
    }

    /** Sends exactly this Host header (none if null), which OkHttp would not. */
    private fun rawGet(port: Int, host: String?, address: String = "127.0.0.1"): String {
        val hostLine = if (host == null) "" else "Host: $host\r\n"
        return rawRequest(port, "GET / HTTP/1.1\r\n${hostLine}Connection: close\r\n\r\n", address)
    }

    /** Returns everything the server sends until it closes the connection. */
    private fun rawRequest(port: Int, request: String, address: String = "127.0.0.1"): String =
        Socket(address, port).use { socket ->
            socket.soTimeout = 10_000
            socket.getOutputStream().write(request.toByteArray())
            val received = ByteArrayOutputStream()
            try {
                socket.getInputStream().copyTo(received)
            } catch (_: SocketException) {
                // Closing with unread data resets the connection.
            }
            received.toString("UTF-8")
        }

    @Test
    fun `POST returns 405 with Allow header`() {
        val registry = SessionRegistry(deps("x".toByteArray()))
        val session = registry.createSession(npubFor(pubkey))
        try {
            val request = Request.Builder()
                .url(session.url)
                .post(okhttp3.RequestBody.create(null, ByteArray(0)))
                .build()
            httpClient.newCall(request).execute().use { resp ->
                assertEquals(405, resp.code)
                val allow = resp.header("Allow")
                assertNotNull(allow)
                assertTrue(allow!!.contains("GET"))
                assertTrue(allow.contains("HEAD"))
                val ct = resp.header("Content-Type") ?: ""
                assertTrue(ct.startsWith("text/html"))
            }
        } finally {
            registry.closeAllSessions()
        }
    }

    @Test
    fun `gateway 404 returns html error page`() {
        val noManifestDeps = GatewayDeps(
            eventCache = MemEventCache(),
            blobCache = MemBlobCache(),
            fetchRelayList = { _, _ -> null },
            fetchManifest = { _, _ -> null }, // → 404
            fetchBlossomList = { _, _ -> null },
            fetchBlob = { _, _ -> null },
        )
        val registry = SessionRegistry(noManifestDeps)
        val session = registry.createSession(npubFor(pubkey))
        try {
            val request = Request.Builder()
                .url(session.url)
                .get()
                .build()
            httpClient.newCall(request).execute().use { resp ->
                assertEquals(404, resp.code)
                val ct = resp.header("Content-Type") ?: ""
                assertTrue("expected text/html, got $ct", ct.startsWith("text/html"))
                val body = resp.body.string()
                assertTrue(body.contains("404"))
            }
        } finally {
            registry.closeAllSessions()
        }
    }

    @Test
    fun `idle session is closed after timeout elapses`() {
        val fakeNow = AtomicLong(0L)
        val timeoutMs = 600_000L // 10 minutes
        val registry = SessionRegistry(
            deps = deps("x".toByteArray()),
            clock = { fakeNow.get() },
            idleTimeoutMs = timeoutMs,
            sweepIntervalMs = 0L, // disable background ticker; drive manually
        )
        val session = registry.createSession(npubFor(pubkey), idleTimeout = true)
        try {
            // At the boundary — must NOT close.
            fakeNow.set(timeoutMs)
            registry.sweepIdleSessions()
            assertEquals(1, registry.activeSessionCount)

            // Past the timeout — sweep should close.
            fakeNow.set(timeoutMs + 1)
            registry.sweepIdleSessions()
            assertEquals(0, registry.activeSessionCount)
            assertSessionGone(session.port)
        } finally {
            registry.closeAllSessions()
        }
    }

    @Test
    fun `requests reset the idle timer`() {
        val fakeNow = AtomicLong(0L)
        val timeoutMs = 600_000L
        val registry = SessionRegistry(
            deps = deps("hello".toByteArray()),
            clock = { fakeNow.get() },
            idleTimeoutMs = timeoutMs,
            sweepIntervalMs = 0L,
        )
        val session = registry.createSession(npubFor(pubkey), idleTimeout = true)
        try {
            // Advance partway through the window, then hit the listener so
            // serve() updates lastRequestAtMs to the current fake clock.
            val requestAt = timeoutMs - 1
            fakeNow.set(requestAt)
            val request = Request.Builder()
                .url(session.url)
                .get()
                .build()
            httpClient.newCall(request).execute().use { resp ->
                assertEquals(200, resp.code)
            }

            // Advance another full window from the request. Without the
            // reset this would be past the timeout-from-creation by far;
            // with the reset, we're exactly at the boundary → still alive.
            fakeNow.set(requestAt + timeoutMs)
            registry.sweepIdleSessions()
            assertEquals(1, registry.activeSessionCount)

            // One more tick crosses the threshold relative to the request.
            fakeNow.set(requestAt + timeoutMs + 1)
            registry.sweepIdleSessions()
            assertEquals(0, registry.activeSessionCount)
        } finally {
            registry.closeAllSessions()
        }
    }

    @Test
    fun `webview sessions are not affected by the idle sweep`() {
        val fakeNow = AtomicLong(0L)
        val timeoutMs = 1_000L
        val registry = SessionRegistry(
            deps = deps("x".toByteArray()),
            clock = { fakeNow.get() },
            idleTimeoutMs = timeoutMs,
            sweepIntervalMs = 0L,
        )
        // idleTimeout defaults to false — this is the WebView path.
        registry.createSession(npubFor(pubkey))
        try {
            fakeNow.set(timeoutMs * 100)
            registry.sweepIdleSessions()
            assertEquals(1, registry.activeSessionCount)
        } finally {
            registry.closeAllSessions()
        }
    }

    @Test
    fun `browserSessionCount tracks only browser sessions`() {
        val fakeNow = AtomicLong(0L)
        val registry = SessionRegistry(
            deps = deps("x".toByteArray()),
            clock = { fakeNow.get() },
            idleTimeoutMs = 1_000L,
            sweepIntervalMs = 0L,
        )
        try {
            assertEquals(0, registry.browserSessionCount.value)
            registry.createSession(npubFor(pubkey))
            assertEquals(0, registry.browserSessionCount.value)
            val first = registry.createSession(npubFor(pubkey), idleTimeout = true)
            registry.createSession(npubFor(pubkey), idleTimeout = true)
            assertEquals(2, registry.browserSessionCount.value)

            registry.closeSession(first.id)
            registry.closeSession(first.id) // closing twice is harmless
            assertEquals(1, registry.browserSessionCount.value)

            fakeNow.set(1_001L)
            registry.sweepIdleSessions()
            assertEquals(0, registry.browserSessionCount.value)
            assertEquals(1, registry.activeSessionCount)
        } finally {
            registry.closeAllSessions()
        }
    }

    @Test
    fun `closeBrowserSessions leaves webview sessions running`() {
        val registry = SessionRegistry(deps("x".toByteArray()), sweepIntervalMs = 0L)
        val webView = registry.createSession(npubFor(pubkey))
        val browser = registry.createSession(npubFor(pubkey), idleTimeout = true)
        try {
            registry.closeBrowserSessions()
            assertEquals(0, registry.browserSessionCount.value)
            assertSessionGone(browser.port)
            val request = Request.Builder().url(webView.url).build()
            httpClient.newCall(request).execute().use { assertEquals(200, it.code) }
        } finally {
            registry.closeAllSessions()
        }
    }

    @Test
    fun `blob failure is sent as a real 502`() {
        val registry = SessionRegistry(
            deps("x".toByteArray()).copy(fetchBlob = { _, _ -> null }),
            sweepIntervalMs = 0L,
        )
        val session = registry.createSession(npubFor(pubkey))
        try {
            val request = Request.Builder().url(session.url).build()
            httpClient.newCall(request).execute().use { resp ->
                assertEquals(502, resp.code)
                // NanoHTTPD pads every status line with a trailing space.
                assertEquals("Bad Gateway", resp.message.trim())
            }
        } finally {
            registry.closeAllSessions()
        }
    }

    @Test
    fun `browserSessionCount drops to zero on a single close and on closeAll`() {
        val registry = SessionRegistry(deps("x".toByteArray()), sweepIntervalMs = 0L)
        val only = registry.createSession(npubFor(pubkey), idleTimeout = true)
        registry.closeSession(only.id)
        assertEquals(0, registry.browserSessionCount.value)

        registry.createSession(npubFor(pubkey), idleTimeout = true)
        registry.closeAllSessions()
        assertEquals(0, registry.browserSessionCount.value)
    }

    private fun assertSessionGone(port: Int) {
        val request = Request.Builder()
            .url("http://127.0.0.1:$port/")
            .get()
            .build()
        try {
            httpClient.newCall(request).execute().use { resp ->
                // Same caveat as `closeSession releases the listener`: a
                // closed socket may briefly accept and then fail. The
                // important thing is we no longer get a 200 from the
                // resolved-blob path.
                assertNotEquals(200, resp.code)
            }
        } catch (_: IOException) {
            // Connection refused — listener is gone.
        }
    }

    @Test
    fun `closeSession releases the listener`() {
        val registry = SessionRegistry(deps("x".toByteArray()))
        val session = registry.createSession(npubFor(pubkey))
        registry.closeSession(session.id)

        val request = Request.Builder()
            .url(session.url)
            .get()
            .build()
        try {
            httpClient.newCall(request).execute().use { resp ->
                // Some platforms may briefly accept the connection during
                // socket teardown; if so, we should at least not be hitting
                // a fully-functional session.
                assertNotEquals(200, resp.code)
            }
            // Either a non-IOException response (acceptable per the comment
            // above) or an IOException both prove we're no longer being
            // served by the closed session.
        } catch (_: IOException) {
            // Connection refused — the listener is gone. This is the
            // expected outcome on most platforms.
        } catch (e: Exception) {
            fail("unexpected exception type after close: $e")
        }
    }
}
