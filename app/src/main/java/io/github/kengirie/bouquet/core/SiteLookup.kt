package io.github.kengirie.bouquet.core

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import io.github.kengirie.bouquet.config.Defaults
import java.util.concurrent.ConcurrentHashMap

/**
 * Finds the events that belong to the site at [address], in the cache or on
 * relays, and saves what it finds. One that it did not find is not looked up
 * again for a while, because we may need to know for every file of the site.
 *
 * @param refresh ask the relays even for what was looked up a moment ago. For
 *   when the user opens the site: they expect its latest version, and a second
 *   try may succeed.
 */
class SiteLookup(
    private val address: SiteAddress,
    private val deps: GatewayDeps,
    private val refresh: Boolean = false,
) {
    private val relayListKey = relayListKey(address.pubkey)
    private val blossomListKey = blossomListKey(address.pubkey)
    private val manifestKey = manifestKey(address.pubkey, (address as? SiteAddress.Named)?.identifier)

    private var relays: Set<NormalizedRelayUrl>? = null

    /** False if we could not find out which relays the author uses. */
    private var knowsRelays = true

    init {
        if (refresh) deps.failedLookups.forget(relayListKey, blossomListKey, manifestKey)
    }

    /**
     * The relays to ask about this site: those the author writes to. If there are
     * none, or we cannot find out, the defaults.
     */
    suspend fun relays(): Set<NormalizedRelayUrl> {
        relays?.let { return it }
        val defaults = Defaults.DEFAULT_LOOKUP_RELAYS.toSet()
        val list = try {
            findOrUseSaved(relayListKey) { deps.fetchRelayList(address.pubkey, defaults) }
        } catch (_: NoRelayAnsweredException) {
            knowsRelays = false
            null
        }
        return list?.let(::parseWriteRelays).orEmpty().toSet().ifEmpty { defaults }.also { relays = it }
    }

    /**
     * The manifest of the site, or null if there is none.
     *
     * If no relay answers, this is the one we saved, however old. If the relays
     * say there is none, the saved one is still used, so that an open site keeps
     * working, but not if we [refresh].
     *
     * @throws NoRelayAnsweredException if no relay answers and none is saved
     */
    suspend fun manifest(): Event? {
        val fetch = suspend { askAuthorsRelays { deps.fetchManifest(address, it) } }
        if (!refresh) return findOrUseSaved(manifestKey, fetch)
        return try {
            find(manifestKey, fetch)
        } catch (e: NoRelayAnsweredException) {
            saved(manifestKey) ?: throw e
        }
    }

    /**
     * The Blossom servers in the list the author publishes. Many have none.
     *
     * @throws NoRelayAnsweredException if no relay answers and no list is saved
     */
    suspend fun blossomServers(): List<String> =
        findOrUseSaved(blossomListKey) { askAuthorsRelays { deps.fetchBlossomList(address.pubkey, it) } }
            ?.let(::parseBlossomServers)
            .orEmpty()

    /** That other relays have nothing does not mean much if we do not know the author's. */
    private suspend fun askAuthorsRelays(fetch: suspend (Set<NormalizedRelayUrl>) -> Event?): Event? =
        fetch(relays()) ?: if (knowsRelays) null else throw NoRelayAnsweredException()

    /** An old version is better than none. */
    private suspend fun findOrUseSaved(key: String, fetch: suspend () -> Event?): Event? = try {
        find(key, fetch) ?: saved(key)
    } catch (e: NoRelayAnsweredException) {
        saved(key) ?: throw e
    }

    private suspend fun find(key: String, fetch: suspend () -> Event?): Event? {
        if (!refresh) deps.eventCache.get(key)?.let { return it }
        when (deps.failedLookups[key]) {
            Failure.NONE_EXISTS -> return null
            Failure.NO_ANSWER -> throw NoRelayAnsweredException()
            null -> {}
        }
        val fetched = try {
            fetch()
        } catch (e: NoRelayAnsweredException) {
            deps.failedLookups[key] = Failure.NO_ANSWER
            throw e
        }
        if (fetched == null) {
            deps.failedLookups[key] = Failure.NONE_EXISTS
            return null
        }
        // A relay that lags behind must not bring back an old version.
        val newest = saved(key)?.takeIf { it.replaces(fetched) } ?: fetched
        deps.eventCache.set(key, newest)
        return newest
    }

    private suspend fun saved(key: String) = deps.eventCache.get(key, allowStale = true)

    /** NIP-01: the later one counts, and of two with the same date the one with the lower id. */
    private fun Event.replaces(other: Event): Boolean = when {
        // Or a wrong date would keep the author from ever replacing it.
        createdAt > System.currentTimeMillis() / 1000 + MAX_CLOCK_DIFFERENCE_S -> false
        createdAt != other.createdAt -> createdAt > other.createdAt
        else -> id < other.id
    }

    private companion object {
        const val MAX_CLOCK_DIFFERENCE_S = 600
    }
}

/** Why a lookup found nothing. */
enum class Failure { NONE_EXISTS, NO_ANSWER }

/** Remembers for [ttlMs], in memory, which lookups there is no point in repeating. */
class FailedLookups(
    private val ttlMs: Long = Defaults.FAILED_LOOKUP_TTL_MS,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val failures = ConcurrentHashMap<String, Pair<Failure, Long>>()

    operator fun set(key: String, failure: Failure) {
        failures[key] = failure to now()
    }

    fun forget(vararg keys: String) = keys.forEach { failures.remove(it) }

    /** Null if the lookup did not fail, or long enough ago to try again. */
    operator fun get(key: String): Failure? =
        failures[key]?.let { (failure, since) -> failure.takeIf { now() - since < ttlMs } }
}
