package io.github.kengirie.bouquet.core

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip5aStaticWebsites.NamedSiteEvent
import com.vitorpamplona.quartz.nip5aStaticWebsites.RootSiteEvent
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import com.vitorpamplona.quartz.nipB7Blossom.BlossomServersEvent
import io.github.kengirie.bouquet.config.Defaults
import io.github.kengirie.bouquet.nostr.writeRelaysToAsk
import java.io.IOException

// ── Public types ──────────────────────────────────────────────────────────

/**
 * Result of [resolveSiteResource]: a fully-resolved blob ready to be served
 * by the loopback HTTP server in Phase 8.
 *
 * `equals` / `hashCode` are overridden because Kotlin's auto-generated
 * versions on a `data class` containing a [ByteArray] use reference
 * equality on the array, which would break test assertions.
 */
class ResolvedSiteResource(
    val status: Int,
    val contentType: String,
    val body: ByteArray,
    val resolvedPath: String,
    val is404: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ResolvedSiteResource) return false
        if (status != other.status) return false
        if (contentType != other.contentType) return false
        if (!body.contentEquals(other.body)) return false
        if (resolvedPath != other.resolvedPath) return false
        if (is404 != other.is404) return false
        return true
    }

    override fun hashCode(): Int {
        var result = status
        result = 31 * result + contentType.hashCode()
        result = 31 * result + body.contentHashCode()
        result = 31 * result + resolvedPath.hashCode()
        result = 31 * result + is404.hashCode()
        return result
    }
}

/**
 * Cache entry for a Blossom blob: the bytes plus the Content-Type they were
 * first served with. [getContentType] has the last word on every cache hit.
 */
class CachedBlob(
    val body: ByteArray,
    val contentType: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CachedBlob) return false
        if (!body.contentEquals(other.body)) return false
        if (contentType != other.contentType) return false
        return true
    }

    override fun hashCode(): Int {
        var result = body.contentHashCode()
        result = 31 * result + contentType.hashCode()
        return result
    }
}

/**
 * Persistence-agnostic event cache. Phase 9 will swap an in-memory
 * implementation for a JSON-on-disk one (`JsonEventCache`).
 *
 * The `allowStale` flag mirrors the desktop cache contract: the gateway
 * uses fresh entries first, then a network fetch, and only falls back to
 * stale entries if the network fails entirely.
 */
interface EventCacheAdapter {
    suspend fun get(key: String, allowStale: Boolean = false): Event?
    suspend fun set(key: String, event: Event)
}

/**
 * Persistence-agnostic blob cache, separate for every author. If authors shared
 * it, a site could name the hash of another site's file, and see from our answer
 * whether the user has been there.
 */
interface BlobCacheAdapter {
    suspend fun get(author: String, sha256: String): CachedBlob?
    suspend fun set(author: String, sha256: String, body: ByteArray, contentType: String)
}

/**
 * Thrown on any non-success outcome of [resolveSiteResource]. The Phase 8
 * loopback HTTP server maps these onto HTTP responses with the same
 * [status] / [statusText] values.
 */
class GatewayError(
    val status: Int,
    val statusText: String,
    message: String,
) : Exception(message)

/**
 * Thrown by `deps.fetchBlob` when no Blossom server gave a complete answer
 * because of network errors (offline, dead host, timeout), as opposed to
 * returning `null` when servers answered but none had the blob.
 */
class BlobServersUnreachableException(cause: IOException) :
    IOException("No Blossom server gave a complete answer", cause)

/**
 * Thrown by the `deps.fetch...` functions for events when no relay could say
 * whether there is such an event, as opposed to returning `null` when at least
 * one relay answered that it has none. The message is shown to the user.
 */
class NoRelayAnsweredException :
    IOException("No relay answered. They may be down, or your connection may be slow or offline.")

/**
 * Result of fetching a blob from a Blossom server: the raw bytes plus the
 * `Content-Type` the server reported (or `null` if it didn't). This is the
 * shape `deps.fetchBlob` returns; `BlossomFetcher.fetchBlob` (Phase 6)
 * returns the closely-related `BlobResult` and a thin adapter at the call
 * site converts between the two.
 */
class BlobFetchResult(
    val body: ByteArray,
    val contentType: String?,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BlobFetchResult) return false
        if (!body.contentEquals(other.body)) return false
        if (contentType != other.contentType) return false
        return true
    }

    override fun hashCode(): Int {
        var result = body.contentHashCode()
        result = 31 * result + (contentType?.hashCode() ?: 0)
        return result
    }
}

// Type aliases for fetcher functions — matches the desktop GatewayDeps shape.
typealias FetchRelayListFn = suspend (
    pubkey: String,
    lookupRelays: Set<NormalizedRelayUrl>,
) -> Event?

typealias FetchManifestFn = suspend (
    address: SiteAddress,
    relays: Set<NormalizedRelayUrl>,
) -> Event?

typealias FetchBlossomListFn = suspend (
    pubkey: String,
    relays: Set<NormalizedRelayUrl>,
) -> Event?

typealias FetchBlobFn = suspend (
    sha256: String,
    servers: List<String>,
) -> BlobFetchResult?

/**
 * Bundle of injected dependencies for [resolveSiteResource]. Tests pass an
 * in-memory cache + lambda fetchers; production passes `JsonEventCache` /
 * `FileBlobCache` / `NostrClient`-backed fetchers.
 */
data class GatewayDeps(
    val eventCache: EventCacheAdapter,
    val blobCache: BlobCacheAdapter,
    val fetchRelayList: FetchRelayListFn,
    val fetchManifest: FetchManifestFn,
    val fetchBlossomList: FetchBlossomListFn,
    val fetchBlob: FetchBlobFn,
    val failedLookups: FailedLookups = FailedLookups(),
)

// ── Cache key helpers ─────────────────────────────────────────────────────

internal fun relayListKey(pubkey: String) = "relay:$pubkey"
internal fun blossomListKey(pubkey: String) = "blossom:$pubkey"
internal fun manifestKey(pubkey: String, identifier: String?) =
    if (identifier != null) "manifest:$pubkey:$identifier" else "manifest:$pubkey"

// ── Main entry point ──────────────────────────────────────────────────────

/**
 * Core gateway flow: decode address → find manifest → resolve path → blob
 * cache check → fetch blob → MIME detect → cache blob.
 *
 * Pure service: all IO (event cache, blob cache, relay/blob fetch) is
 * injected via [deps], so the same implementation drives both production
 * and unit tests. Direct port of `resolveSiteResource` from
 * `bouquet-desktop/src/core/gateway.ts`.
 *
 * @throws GatewayError 400 (bad address), 404 (no manifest / no path) or
 *   502 (no relay answered, or blob fetch failed).
 */
suspend fun resolveSiteResource(
    addressSegment: String,
    path: String,
    deps: GatewayDeps,
): ResolvedSiteResource {
    // 1. Decode the user-provided address segment.
    val address = when (val outcome = SiteAddress.parse(addressSegment)) {
        is SiteAddress.ParseOutcome.Success -> outcome.address
        is SiteAddress.ParseOutcome.Failure -> throw GatewayError(
            status = 400,
            statusText = "Bad Request",
            message = "Invalid address: ${outcome.error.message}",
        )
    }

    // 2. Find the manifest event for this address (cache first, then relays).
    val lookup = SiteLookup(address, deps)
    val manifestEvent = try {
        lookup.manifest()
    } catch (e: NoRelayAnsweredException) {
        throw GatewayError(status = 502, statusText = "Bad Gateway", message = e.message!!)
    } ?: throw GatewayError(
        status = 404,
        statusText = "Not Found",
        message = "Site not found. No manifest event published for this address.",
    )

    // 3. Resolve the requested path against the manifest's path tags.
    val paths = manifestPaths(manifestEvent)
    val resolution = resolvePath(paths, path)
        ?: throw GatewayError(
            status = 404,
            statusText = "Not Found",
            message = "Path not found: $path",
        )

    // 4. Blob cache short-circuit.
    val cached = deps.blobCache.get(address.pubkey, resolution.sha256)
    if (cached != null) {
        return ResolvedSiteResource(
            status = if (resolution.is404) 404 else 200,
            // The same bytes may have been cached for a path with another
            // extension, or by a version that trusted the Blossom header.
            contentType = getContentType(resolution.resolvedPath, cached.contentType),
            body = cached.body,
            resolvedPath = resolution.resolvedPath,
            is404 = resolution.is404,
        )
    }

    // 5. Fetch the blob.
    val blobResult = fetchBlob(resolution.sha256, manifestEvent, lookup, deps)

    // 6. Determine the Content-Type.
    val contentType = getContentType(resolution.resolvedPath, blobResult.contentType)

    // 7. Cache the blob for next time.
    deps.blobCache.set(address.pubkey, resolution.sha256, blobResult.body, contentType)

    // 8. Done.
    return ResolvedSiteResource(
        status = if (resolution.is404) 404 else 200,
        contentType = contentType,
        body = blobResult.body,
        resolvedPath = resolution.resolvedPath,
        is404 = resolution.is404,
    )
}

/**
 * Fetches a blob from the servers the manifest names, and then from those the
 * author publishes. Almost every manifest names some, so we only look up the
 * author's list when we need it: with an unreachable relay that takes long.
 *
 * NIP-5A: if neither source lists any server, the host MUST respond 404 — no
 * built-in default fallback.
 */
private suspend fun fetchBlob(
    sha256: String,
    manifest: Event,
    lookup: SiteLookup,
    deps: GatewayDeps,
): BlobFetchResult {
    var unreachable: BlobServersUnreachableException? = null
    var someServerAnswered = false
    suspend fun fetchFrom(servers: List<String>): BlobFetchResult? {
        if (servers.isEmpty()) return null
        return try {
            deps.fetchBlob(sha256, servers).also { someServerAnswered = true }
        } catch (e: BlobServersUnreachableException) {
            unreachable = e
            null
        }
    }

    val inManifest = deduplicateServers(manifestServerList(manifest))
    fetchFrom(inManifest)?.let { return it }

    val published = try {
        lookup.blossomServers()
    } catch (e: NoRelayAnsweredException) {
        if (inManifest.isEmpty()) {
            throw GatewayError(status = 502, statusText = "Bad Gateway", message = e.message!!)
        }
        emptyList()
    }
    val all = deduplicateServers(inManifest + published)
    if (all.isEmpty()) {
        throw GatewayError(
            status = 404,
            statusText = "Not Found",
            message = "No Blossom servers published for this pubkey " +
                "(no manifest server tags and no kind 10063 event).",
        )
    }
    fetchFrom(all.drop(inManifest.size))?.let { return it }

    throw GatewayError(
        status = 502,
        statusText = "Bad Gateway",
        message = unreachable?.takeIf { !someServerAnswered }?.let {
            "Could not download the file from any Blossom server. The servers may be " +
                "down, or your connection may be slow or offline. " +
                "(${it.cause?.javaClass?.simpleName})"
        } ?: "Could not fetch file from any Blossom server.",
    )
}

// ── Pure typed-event accessors ────────────────────────────────────────────

internal fun parseWriteRelays(event: Event): List<NormalizedRelayUrl> =
    (event as? AdvertisedRelayListEvent)?.writeRelaysToAsk() ?: emptyList()

internal fun parseBlossomServers(event: Event): List<String> =
    (event as? BlossomServersEvent)?.servers() ?: emptyList()

private fun manifestPaths(event: Event) =
    (event as? RootSiteEvent)?.paths()
        ?: (event as? NamedSiteEvent)?.paths()
        ?: emptyList()

internal fun manifestServerList(event: Event): List<String> =
    (event as? RootSiteEvent)?.servers()
        ?: (event as? NamedSiteEvent)?.servers()
        ?: emptyList()
