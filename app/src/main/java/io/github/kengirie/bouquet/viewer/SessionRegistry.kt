package io.github.kengirie.bouquet.viewer

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.newFixedLengthResponse
import io.github.kengirie.bouquet.config.Defaults
import io.github.kengirie.bouquet.core.GatewayDeps
import io.github.kengirie.bouquet.core.GatewayError
import io.github.kengirie.bouquet.core.ResolvedSiteResource
import io.github.kengirie.bouquet.core.SiteAddress
import io.github.kengirie.bouquet.core.resolveSiteResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

private const val MAX_PORT_ATTEMPTS = 10

/**
 * Identity of a single viewer session: an HTTP server on [port] of the
 * loopback addresses that resolves every request through the gateway for
 * the supplied [addressSegment]. It only answers requests for [host].
 */
data class ViewerSession(
    val id: String,
    val addressSegment: String,
    val host: String,
    val port: Int,
) {
    val url: String get() = "http://$host:$port/"
}

/**
 * The host name a site is opened under. Every site needs its own, because
 * browsers share cookies between all ports of a host. They resolve
 * `*.localhost` to the device itself, without asking a DNS server.
 */
private fun hostFor(addressSegment: String): String {
    val outcome = SiteAddress.parse(addressSegment)
    // Without a valid address there is no site, only an error page.
    val label = (outcome as? SiteAddress.ParseOutcome.Success)?.address?.label ?: "invalid"
    return "$label.localhost"
}

/**
 * Per-session loopback HTTP gateway. Direct port of desktop
 * `electron/session-registry.ts` — every viewer window/Activity gets its
 * own listener on an OS-assigned ephemeral port so concurrent sessions
 * don't share state and a closed Activity can fully release its port.
 *
 * Thread-safe: `ConcurrentHashMap` for the session map, and `NanoHTTPD`
 * itself spawns a request thread per connection so [resolveSiteResource]
 * is invoked off-main.
 *
 * Browser sessions (no owning Activity) opt into an idle-timeout sweep by
 * passing `idleTimeout = true` to [createSession]; WebView sessions keep
 * the default and rely on Activity lifecycle to call [closeSession].
 */
class SessionRegistry(
    private val deps: GatewayDeps,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idleTimeoutMs: Long = Defaults.BROWSER_SESSION_IDLE_TIMEOUT_MS,
    sweepIntervalMs: Long = Defaults.BROWSER_SESSION_SWEEP_INTERVAL_MS,
    private val pickPort: () -> Int = { 0 },
) {
    private val sessions = ConcurrentHashMap<String, SessionEntry>()

    private val _browserSessionCount = MutableStateFlow(0)

    /**
     * Number of open browser (idle-timeout) sessions. Drives the lifetime of
     * [BrowserSessionService].
     */
    val browserSessionCount: StateFlow<Int> = _browserSessionCount.asStateFlow()

    // Daemon scheduler so it never blocks JVM shutdown. Disabled (null) when
    // sweepIntervalMs <= 0 so unit tests can drive sweepIdleSessions()
    // deterministically without a background ticker.
    private val scheduler: ScheduledExecutorService? = if (sweepIntervalMs > 0) {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "bouquet-session-sweeper").apply { isDaemon = true }
        }.also {
            it.scheduleWithFixedDelay(
                { runCatching { sweepIdleSessions() } },
                sweepIntervalMs,
                sweepIntervalMs,
                TimeUnit.MILLISECONDS,
            )
        }
    } else {
        null
    }

    fun createSession(addressSegment: String, idleTimeout: Boolean = false): ViewerSession {
        val id = UUID.randomUUID().toString()
        val host = hostFor(addressSegment)
        val server = SessionServer(addressSegment, host, deps, clock)
        server.start(pickPort)
        val session = ViewerSession(id, addressSegment, host, server.port)
        sessions[id] = SessionEntry(server, idleTimeout)
        publishBrowserSessionCount()
        return session
    }

    fun closeSession(id: String) {
        val entry = sessions.remove(id) ?: return
        publishBrowserSessionCount()
        entry.server.stop()
    }

    /** Closes every browser session; WebView sessions are left alone. */
    fun closeBrowserSessions() = closeBrowserSessionsIf { true }

    fun closeAllSessions() {
        val snapshot = sessions.toMap()
        sessions.clear()
        publishBrowserSessionCount()
        snapshot.values.forEach { runCatching { it.server.stop() } }
        scheduler?.shutdownNow()
    }

    /** Test hook: number of sessions currently tracked. */
    internal val activeSessionCount: Int
        get() = sessions.size

    /**
     * Closes any idle-timeout-eligible session whose last request is older
     * than [idleTimeoutMs]. Exposed for tests; the background scheduler
     * calls this on a fixed cadence.
     */
    fun sweepIdleSessions(nowMs: Long = clock()) =
        closeBrowserSessionsIf { nowMs - it.server.lastRequestAtMs > idleTimeoutMs }

    private inline fun closeBrowserSessionsIf(shouldClose: (SessionEntry) -> Boolean) {
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (!entry.idleEligible || !shouldClose(entry)) continue
            iterator.remove()
            runCatching { entry.server.stop() }
        }
        publishBrowserSessionCount()
    }

    /**
     * Call after every change to [sessions]. Counting under the lock means
     * the last caller always publishes a value that includes all changes.
     */
    private fun publishBrowserSessionCount() = synchronized(_browserSessionCount) {
        _browserSessionCount.value = sessions.values.count { it.idleEligible }
    }

    private class SessionEntry(val server: SessionServer, val idleEligible: Boolean)
}

/**
 * HTTP server for a single [addressSegment]. Bridges the synchronous
 * `serve()` interface to the suspending [resolveSiteResource] via
 * `runBlocking(Dispatchers.IO) { ... }` (NanoHTTPD's default async runner
 * already spawns a thread per request, so blocking here is fine).
 */
private class SessionServer(
    private val addressSegment: String,
    private val host: String,
    private val deps: GatewayDeps,
    private val clock: () -> Long,
) {
    private var listeners = emptyList<Listener>()

    @Volatile
    var port: Int = -1
        private set

    @Volatile
    var lastRequestAtMs: Long = clock()
        private set

    /**
     * Listens on the same port of both loopback addresses. Browsers try `::1`
     * before `127.0.0.1` when they open `*.localhost`, so if Bouquet left the
     * port free there, another app could take it and pose as the site.
     *
     * [pickPort] returns 0 to let the OS choose.
     */
    fun start(pickPort: () -> Int) {
        repeat(MAX_PORT_ATTEMPTS) {
            val ipv6 = listen("::1", pickPort())
            // Without IPv6 no other app can listen there either.
            if (ipv6 == null && hasIpv6Loopback()) return@repeat
            val ipv4 = listen("127.0.0.1", ipv6?.listeningPort ?: 0)
            if (ipv4 != null) {
                port = ipv4.listeningPort
                listeners = listOfNotNull(ipv6, ipv4)
                return
            }
            ipv6?.stop()
        }
        throw IOException("No port is free on both loopback addresses.")
    }

    fun stop() = listeners.forEach { it.stop() }

    private fun listen(address: String, port: Int): Listener? {
        val listener = Listener(address, port)
        return try {
            listener.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            listener
        } catch (_: IOException) {
            listener.stop()
            null
        }
    }

    private fun hasIpv6Loopback(): Boolean = try {
        NetworkInterface.getByInetAddress(InetAddress.getByName("::1")) != null
    } catch (_: IOException) {
        false
    }

    private inner class Listener(address: String, port: Int) : NanoHTTPD(address, port) {
        override fun serve(session: IHTTPSession): Response = this@SessionServer.serve(session)
    }

    private fun serve(session: IHTTPSession): Response {
        // Otherwise a site could open its own pages under another site's host
        // name, by using its own port, and read that site's cookies.
        if (!session.headers["host"].equals("$host:$port", ignoreCase = true)) {
            val html = renderErrorHtml(
                status = 403,
                statusText = "Forbidden",
                detail = "This address does not belong to the site that is open here.",
                hint = hintForStatus(403),
            )
            return errorResponse(Response.Status.FORBIDDEN, html)
        }

        lastRequestAtMs = clock()
        val method = session.method
        val path = session.uri.ifEmpty { "/" }

        if (method != Method.GET && method != Method.HEAD) {
            val html = renderErrorHtml(
                status = 405,
                statusText = "Method Not Allowed",
                detail = "Method ${method?.name ?: "?"} is not supported.",
                hint = hintForStatus(405),
                path = path,
            )
            return errorResponse(Response.Status.METHOD_NOT_ALLOWED, html).apply {
                addHeader("Allow", "GET, HEAD")
            }
        }

        val resource: ResolvedSiteResource = try {
            runBlocking(Dispatchers.IO) {
                resolveSiteResource(addressSegment, path, deps)
            }
        } catch (e: GatewayError) {
            return gatewayErrorResponse(e, path)
        } catch (e: Exception) {
            val html = renderErrorHtml(
                status = 500,
                statusText = "Internal Server Error",
                detail = e.message ?: e.javaClass.simpleName,
                hint = hintForStatus(500),
                path = path,
            )
            return errorResponse(Response.Status.INTERNAL_ERROR, html)
        }

        return successResponse(resource, isHead = method == Method.HEAD)
    }

    private fun successResponse(resource: ResolvedSiteResource, isHead: Boolean): Response {
        val status = Response.Status.lookup(resource.status) ?: Response.Status.OK
        // For HEAD we still send the correct Content-Length but an empty
        // body — NanoHTTPD doesn't strip the body automatically across all
        // versions so we do it explicitly.
        val bodyStream = if (isHead) {
            ByteArrayInputStream(ByteArray(0))
        } else {
            ByteArrayInputStream(resource.body)
        }
        val response = newFixedLengthResponse(
            status,
            resource.contentType,
            bodyStream,
            resource.body.size.toLong(),
        )
        response.addHeader("Cache-Control", "no-store")
        return response
    }

    private fun gatewayErrorResponse(e: GatewayError, path: String): Response {
        // NanoHTTPD's enum lacks some codes we use, notably 502.
        val nanoStatus = Response.Status.lookup(e.status) ?: object : Response.IStatus {
            override fun getRequestStatus() = e.status
            override fun getDescription() = "${e.status} ${e.statusText}"
        }
        val html = renderErrorHtml(
            status = e.status,
            statusText = e.statusText,
            detail = e.message ?: e.statusText,
            hint = hintForStatus(e.status),
            path = path,
        )
        return errorResponse(nanoStatus, html)
    }

    private fun errorResponse(status: Response.IStatus, html: String): Response {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val response = newFixedLengthResponse(
            status,
            "text/html; charset=utf-8",
            ByteArrayInputStream(bytes),
            bytes.size.toLong(),
        )
        response.addHeader("Cache-Control", "no-store")
        // Nothing has read the request's body, and NanoHTTPD would take it for
        // the next request on this connection, with a Host of its own.
        response.closeConnection(true)
        return response
    }
}
