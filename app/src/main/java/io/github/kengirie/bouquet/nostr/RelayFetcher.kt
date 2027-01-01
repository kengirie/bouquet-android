package io.github.kengirie.bouquet.nostr

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.crypto.verifyId
import com.vitorpamplona.quartz.nip01Core.crypto.verifySignature
import com.vitorpamplona.quartz.nip01Core.relay.client.NostrClient
import com.vitorpamplona.quartz.nip01Core.relay.client.reqs.SubscriptionListener
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.utils.Hex
import io.github.kengirie.bouquet.config.Defaults
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * True if this event answers [filter] and was really signed by its author.
 *
 * Quartz's relay client checks neither, so without this a relay could answer
 * with someone else's event or a forged one. A forged manifest would defeat
 * the per-blob SHA-256 check too, because the expected hashes come from the
 * manifest itself.
 *
 * Quartz's own `verify()` is avoided because it logs the full event JSON when
 * a field is malformed, and here a relay controls that JSON.
 */
internal fun Event.isAuthenticAnswerTo(filter: Filter): Boolean =
    filter.match(this) && try {
        // Quartz decodes keys leniently, but the rest of the app relies on the
        // one lowercase spelling NIP-01 allows.
        Hex.encode(Hex.decode(pubKey)) == pubKey && verifyId() && verifySignature()
    } catch (_: Exception) {
        // Malformed hex or wrong field lengths.
        false
    }

/**
 * Keeps track of which [relays] may still answer one subscription, so that a
 * query can end as soon as none is left. Called from several relay threads.
 */
private class PendingRelays(relays: Set<NormalizedRelayUrl>) {
    private val pending = relays.toMutableSet()

    /** Relays that were connected and got our REQ. */
    private val asked = mutableSetOf<NormalizedRelayUrl>()
    private val retried = mutableSetOf<NormalizedRelayUrl>()

    /** Completes at the first EOSE, or with [finished]. */
    val answered = CompletableDeferred<Unit>()

    /** Completes when there is nothing left to wait for. */
    val finished = CompletableDeferred<Unit>()

    @Synchronized
    fun onAsked(relayUrl: String) {
        asked.add(NormalizedRelayUrl(relayUrl))
    }

    fun onEose(relay: NormalizedRelayUrl) {
        answered.complete(Unit)
        remove(setOf(relay))
    }

    fun onFailed(relay: NormalizedRelayUrl) = remove(setOf(relay))

    /** True, once per relay, if [relay] failed after it had taken our REQ. */
    @Synchronized
    fun shouldRetry(relay: NormalizedRelayUrl): Boolean =
        relay in pending && asked.remove(relay) && retried.add(relay)

    @Synchronized
    fun dropUnreachable() = remove(pending - asked)

    @Synchronized
    private fun remove(relays: Set<NormalizedRelayUrl>) {
        pending.removeAll(relays)
        if (pending.isEmpty()) finish()
    }

    fun finish() {
        finished.complete(Unit)
        answered.complete(Unit)
    }
}

/**
 * Reconnects the relays that are not connected. After a failure Quartz stops
 * trying a relay for up to a day, without telling later subscriptions. This
 * makes it try again, so that they get an answer or their own onCannotConnect.
 */
private fun NostrClient.reconnectNow() = reconnect(onlyIfChanged = true, ignoreRetryDelays = true)

/**
 * Subscribes to [filter] on every relay and hands each event to [onEvent]
 * until it returns true, no relay can still answer, or [timeoutMs] elapses.
 * [onEvent] may be called from several threads at once.
 *
 * A relay is done when it sends EOSE or CLOSED, or when its connection fails.
 * (Not when it only sends a WebSocket close frame: Quartz ignores those.)
 * If the connection fails after the relay took our REQ, it gets one more try:
 * the connection may have been a stale one from an earlier query, and events
 * that arrived just before the failure may not have reached [onEvent] yet.
 *
 * One that just never finishes connecting gives no such sign. With
 * [connectGraceMs] set, we give up on those that long after another relay
 * answered in full. That answer shows the network itself works; without one we
 * may just be on a slow network, so we keep waiting.
 */
private suspend fun NostrClient.query(
    relays: Set<NormalizedRelayUrl>,
    filter: Filter,
    timeoutMs: Long,
    connectGraceMs: Long?,
    onEvent: (Event) -> Boolean,
) {
    val subId = "query-${UUID.randomUUID()}"
    val pending = PendingRelays(relays)

    val listener = object : SubscriptionListener {
        override fun onSubscriptionStarted(relay: String, forFilters: List<Filter>) =
            pending.onAsked(relay)

        override fun onEvent(
            event: Event,
            isLive: Boolean,
            relay: NormalizedRelayUrl,
            forFilters: List<Filter>?,
        ) {
            if (!pending.finished.isCompleted && onEvent(event)) pending.finish()
        }

        override fun onEose(relay: NormalizedRelayUrl, forFilters: List<Filter>?) =
            pending.onEose(relay)

        override fun onClosed(message: String, relay: NormalizedRelayUrl, forFilters: List<Filter>?) =
            pending.onFailed(relay)

        override fun onCannotConnect(relay: NormalizedRelayUrl, message: String, forFilters: List<Filter>?) {
            // Quartz sends the REQ again by itself once reconnected.
            if (pending.shouldRetry(relay)) reconnectNow() else pending.onFailed(relay)
        }
    }

    try {
        subscribe(subId, relays.associateWith { listOf(filter) }, listener)
        reconnectNow()

        withTimeoutOrNull(timeoutMs) {
            if (connectGraceMs != null) {
                pending.answered.await()
                withTimeoutOrNull(connectGraceMs) { pending.finished.await() }
                    ?: pending.dropUnreachable()
            }
            pending.finished.await()
        }
    } finally {
        unsubscribe(subId)
    }
}

/**
 * One-shot subscribe-then-cancel helper, equivalent to nostr-tools'
 * `SimplePool.get()`: returns the first authentic event matching [filter]
 * from any of the given relays (see [isAuthenticAnswerTo]), or `null` once
 * every relay has answered or failed without producing one (or `timeoutMs`
 * elapses, whichever comes first).
 *
 * A relay that is slow to connect gets the full [timeoutMs], because it may
 * be the only one that has the event.
 */
suspend fun NostrClient.fetchOne(
    relays: Set<NormalizedRelayUrl>,
    filter: Filter,
    timeoutMs: Long = Defaults.RELAY_TIMEOUT_MS,
): Event? {
    if (relays.isEmpty()) return null

    val found = AtomicReference<Event?>()
    query(relays, filter, timeoutMs, connectGraceMs = null) { event ->
        // First authentic event wins; anything else is dropped and we keep
        // waiting for the other relays.
        event.isAuthenticAnswerTo(filter) && found.compareAndSet(null, event)
    }
    return found.get()
}

/**
 * Aggregate one-shot fetch: open a subscription against every [relays] entry
 * with [filter], collect every authentic event delivered (see
 * [isAuthenticAnswerTo]; deduped by `event.id`), and complete when
 * **all relays** have answered or failed, or when [timeoutMs] elapses.
 *
 * Differs from [fetchOne] in four ways: returns the full set rather than
 * "first wins", dedupes on the way in so duplicate deliveries from
 * overlapping relays collapse, on timeout returns whatever was already
 * collected rather than `null`, and stops waiting for relays it still cannot
 * reach [connectGraceMs] after another one answered. Intended for
 * discovery-style queries (e.g. timeline of all `kind=35128` events) where
 * partial results beat no results.
 *
 * The returned list is sorted by `createdAt` descending — callers expect
 * "newest first" semantics.
 */
suspend fun NostrClient.fetchMany(
    relays: Set<NormalizedRelayUrl>,
    filter: Filter,
    timeoutMs: Long = Defaults.TIMELINE_TIMEOUT_MS,
    connectGraceMs: Long = Defaults.TIMELINE_CONNECT_GRACE_MS,
): List<Event> {
    if (relays.isEmpty()) return emptyList()

    // ConcurrentHashMap because Quartz can deliver onEvent callbacks from
    // multiple relay reader threads simultaneously.
    val collected = ConcurrentHashMap<String, Event>()
    query(relays, filter, timeoutMs, connectGraceMs) { event ->
        if (!collected.containsKey(event.id) && event.isAuthenticAnswerTo(filter)) {
            collected.putIfAbsent(event.id, event)
        }
        false
    }
    return collected.values.sortedByDescending { it.createdAt }
}
