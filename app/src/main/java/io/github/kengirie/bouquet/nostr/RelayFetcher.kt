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
import io.github.kengirie.bouquet.core.NoRelayAnsweredException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
 * Quartz's own `verify()` is avoided because it logs malformed events, and here
 * a relay decides how many there are.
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
 *
 * @param connected the relays that were connected before we subscribed
 */
private class PendingRelays(
    relays: Set<NormalizedRelayUrl>,
    private val connected: Set<NormalizedRelayUrl>,
) {
    private val pending = relays.toMutableSet()

    /** Relays that were connected and got our REQ. */
    private val asked = mutableSetOf<NormalizedRelayUrl>()
    private val retried = mutableSetOf<NormalizedRelayUrl>()

    /** True once a relay has sent everything it has. */
    @Volatile
    var hasAnswer = false
        private set

    /** Completes at the first EOSE, or with [finished]. */
    val answered = CompletableDeferred<Unit>()

    /** Completes when there is nothing left to wait for. */
    val finished = CompletableDeferred<Unit>()

    @Synchronized
    fun onAsked(relayUrl: String) {
        asked.add(NormalizedRelayUrl(relayUrl))
    }

    fun onEose(relay: NormalizedRelayUrl) {
        hasAnswer = true
        answered.complete(Unit)
        remove(setOf(relay))
    }

    fun onFailed(relay: NormalizedRelayUrl) = remove(setOf(relay))

    /** True, once per relay, if it was a working connection to [relay] that failed. */
    @Synchronized
    fun shouldRetry(relay: NormalizedRelayUrl): Boolean {
        val worked = asked.remove(relay) || relay in connected
        return worked && relay in pending && retried.add(relay)
    }

    /** The relays we still wait for that have not got our REQ yet. */
    @Synchronized
    fun notAsked(): Set<NormalizedRelayUrl> = pending - asked

    /** Stops waiting for those of [relays] that still have not got our REQ. */
    @Synchronized
    fun giveUpOn(relays: Set<NormalizedRelayUrl>) = remove(relays - asked)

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
 * trying a relay for several minutes, without telling later subscriptions.
 * This makes it try again, so that they get an answer or their own
 * onCannotConnect.
 */
private fun NostrClient.reconnectNow() = reconnect(onlyIfChanged = true, ignoreRetryDelays = true)

/** Longer than the 300 ms in which Quartz brings its pool of relays up to date. */
private const val IGNORED_CHECK_MS = 400L

/**
 * Keeps giving up on relays that Quartz will not ask. It remembers relays that
 * refused similar requests and sends them nothing, and makes those that told us
 * to slow down wait, both without telling the subscription. Such a relay is
 * connected but does not get our REQ, or Quartz removes it from its pool. Both
 * can be true of any relay for a moment, so it has to be seen twice in a row.
 */
private suspend fun NostrClient.giveUpOnIgnored(pending: PendingRelays) {
    var before = emptySet<NormalizedRelayUrl>()
    while (true) {
        delay(IGNORED_CHECK_MS)
        val connected = connectedRelaysFlow().value
        val inPool = availableRelaysFlow().value
        val ignored = pending.notAsked().filterTo(mutableSetOf()) { it in connected || it !in inPool }
        pending.giveUpOn(ignored intersect before)
        before = ignored
    }
}

/**
 * Subscribes to [filter] on every relay and hands each event to [onEvent]
 * until it returns true, no relay can still answer, or [timeoutMs] elapses.
 * [onEvent] may be called from several threads at once.
 *
 * A relay is done when it sends EOSE or CLOSED, when its connection fails, or
 * when Quartz will not ask it, see [giveUpOnIgnored]. (Not when it ends the
 * connection with a WebSocket close frame: then Quartz connects and asks again
 * by itself.) A relay whose connection worked before it failed gets one more
 * try: the connection may have been a stale one from an earlier query.
 *
 * One that just never finishes connecting gives no such sign. With
 * [connectGraceMs] set, we give up on those that long after another relay
 * answered in full. That answer shows the network itself works; without one we
 * may just be on a slow network, so we keep waiting.
 *
 * Returns true if at least one relay answered in full.
 */
private suspend fun NostrClient.query(
    relays: Set<NormalizedRelayUrl>,
    filter: Filter,
    timeoutMs: Long,
    connectGraceMs: Long?,
    onEvent: (Event) -> Boolean,
): Boolean {
    val subId = "query-${UUID.randomUUID()}"
    val pending = PendingRelays(relays, connectedRelaysFlow().value)

    val listener = object : SubscriptionListener {
        override fun onSubscriptionStarted(relay: String, forFilters: List<Filter>) =
            pending.onAsked(relay)

        override suspend fun onEvent(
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
            val watching = launch { giveUpOnIgnored(pending) }
            if (connectGraceMs != null) {
                pending.answered.await()
                withTimeoutOrNull(connectGraceMs) { pending.finished.await() }
                    ?: pending.giveUpOn(pending.notAsked())
            }
            pending.finished.await()
            watching.cancel()
        }
    } finally {
        unsubscribe(subId)
    }
    return pending.hasAnswer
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
): Event? = try {
    fetchOneOrThrow(relays, filter, timeoutMs)
} catch (_: NoRelayAnsweredException) {
    null
}

/**
 * Like [fetchOne], but returns `null` only if at least one relay answered that
 * it has no such event, and throws [NoRelayAnsweredException] if none did.
 */
suspend fun NostrClient.fetchOneOrThrow(
    relays: Set<NormalizedRelayUrl>,
    filter: Filter,
    timeoutMs: Long = Defaults.RELAY_TIMEOUT_MS,
): Event? {
    if (relays.isEmpty()) throw NoRelayAnsweredException()

    val found = AtomicReference<Event?>()
    val hasAnswer = query(relays, filter, timeoutMs, connectGraceMs = null) { event ->
        // First authentic event wins; anything else is dropped and we keep
        // waiting for the other relays.
        event.isAuthenticAnswerTo(filter) && found.compareAndSet(null, event)
    }
    return found.get() ?: if (hasAnswer) null else throw NoRelayAnsweredException()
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
