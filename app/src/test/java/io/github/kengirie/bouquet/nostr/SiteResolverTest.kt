package io.github.kengirie.bouquet.nostr

import com.vitorpamplona.quartz.nip65RelayList.AdvertisedRelayListEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class SiteResolverTest {
    private fun relayList(vararg tags: Array<String>) =
        AdvertisedRelayListEvent("0".repeat(64), "a".repeat(64), 1_700_000_000L, arrayOf(*tags), "", "0".repeat(128))

    @Test
    fun `only relays the author writes to are asked`() {
        val list = relayList(
            arrayOf("r", "wss://both.example.com"),
            arrayOf("r", "wss://write.example.com", "write"),
            arrayOf("r", "wss://read.example.com", "read"),
            arrayOf("p", "wss://other.example.com"),
        )
        assertEquals(listOf("wss://both.example.com/", "wss://write.example.com/"), list.writeRelaysToAsk().map { it.url })
    }

    @Test
    fun `an author cannot send us to the local network`() {
        val local = listOf(
            "ws://127.0.0.1:8080", "ws://localhost", "ws://192.168.1.1", "ws://10.0.2.2", "ws://172.16.0.1",
            "ws://[::1]", "ws://2130706433", "ws://printer.local", "ws://router",
        )
        for (url in local) {
            assertEquals(url, emptyList<Any>(), relayList(arrayOf("r", url)).writeRelaysToAsk())
        }
    }

    @Test
    fun `a list without usable relays is empty`() {
        assertEquals(emptyList<Any>(), relayList().writeRelaysToAsk())
        assertEquals(emptyList<Any>(), relayList(arrayOf("r"), arrayOf("r", "not a url")).writeRelaysToAsk())
    }
}
