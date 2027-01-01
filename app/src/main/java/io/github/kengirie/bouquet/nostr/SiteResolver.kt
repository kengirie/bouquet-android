package io.github.kengirie.bouquet.nostr

import com.vitorpamplona.quartz.nip01Core.core.Event
import com.vitorpamplona.quartz.nip01Core.relay.client.NostrClient
import com.vitorpamplona.quartz.nip01Core.relay.filters.Filter
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.NormalizedRelayUrl
import com.vitorpamplona.quartz.nip01Core.relay.normalizer.isDialableFromOthers
import com.vitorpamplona.quartz.nip5aStaticWebsites.NamedSiteEvent
import com.vitorpamplona.quartz.nip5aStaticWebsites.RootSiteEvent
import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import io.github.kengirie.bouquet.core.SiteAddress

/**
 * The relays the author writes to, without those we must not connect to on
 * someone else's word, such as ones in the local network.
 */
internal fun AdvertisedRelayListEvent.writeRelaysToAsk(): List<NormalizedRelayUrl> =
    allWriteRelaysNorm().orEmpty().filter { it.isDialableFromOthers() }

/**
 * Fetch the site manifest event for [address]:
 *  - [SiteAddress.Root]  → kind 15128 (RootSiteEvent)
 *  - [SiteAddress.Named] → kind 35128 (NamedSiteEvent), filtered by `#d`
 *
 * Returns the typed event subclass (a [RootSiteEvent] / [NamedSiteEvent])
 * or `null` if at least one relay answered but none has one.
 *
 * @throws io.github.kengirie.bouquet.core.NoRelayAnsweredException if none answered
 */
suspend fun NostrClient.fetchManifest(
    address: SiteAddress,
    relays: Set<NormalizedRelayUrl>,
): Event? {
    val filter = when (address) {
        is SiteAddress.Root -> Filter(
            kinds = listOf(RootSiteEvent.KIND),
            authors = listOf(address.pubkey),
        )

        is SiteAddress.Named -> Filter(
            kinds = listOf(NamedSiteEvent.KIND),
            authors = listOf(address.pubkey),
            tags = mapOf("d" to listOf(address.identifier)),
        )
    }

    return fetchOneOrThrow(relays, filter)
}
