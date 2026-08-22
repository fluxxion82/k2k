package com.k2k

import java.net.Inet4Address
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The address this picks is the one a peer is told to connect to, so getting it wrong does not
 * degrade sync — it prevents it, with no error anywhere. The user reads an address off one screen,
 * types it into another device, and nothing happens.
 *
 * These cases are fixed address sets rather than whatever the test machine enumerates, because the
 * bug this guards against is precisely that the old logic was correct on every development machine
 * and wrong on a handset.
 */
class LocalAddressSelectionTest {
    private fun v4(literal: String): Inet4Address =
        InetAddress.getByName(literal) as Inet4Address

    /**
     * The exact address set from the Pixel 8 that surfaced this, in the order it enumerated them.
     * The CLAT address comes first, which is the whole problem.
     */
    @Test
    fun handsetOnMobileData_prefersTheLanAddressOverTheClatAddress() {
        val enumerated = listOf(
            v4("192.0.0.4"),    // v4-rmnet17, 464XLAT CLAT — enumerated first, routes nowhere on the LAN
            v4("127.0.0.1"),    // lo
            v4("192.168.4.30"), // wlan0 — the address a peer can actually reach
        )

        assertEquals("192.168.4.30", selectLocalAddress(enumerated))
    }

    @Test
    fun loopbackAndLinkLocalAreNeverReturned() {
        assertNull(selectLocalAddress(listOf(v4("127.0.0.1"), v4("169.254.10.1"))))
    }

    /** All three RFC 1918 ranges count as reachable-on-the-LAN. */
    @Test
    fun everySiteLocalRangeIsPreferred() {
        for (siteLocal in listOf("10.1.2.3", "172.16.5.6", "192.168.1.100")) {
            assertEquals(
                siteLocal,
                selectLocalAddress(listOf(v4("192.0.0.4"), v4(siteLocal))),
                "$siteLocal is RFC 1918 and should win over the CLAT address",
            )
        }
    }

    /**
     * A host with only a routable public address should still be reachable. Returning nothing
     * because nothing was site-local would be worse than returning the only address it has.
     */
    @Test
    fun aNonSiteLocalAddressIsUsedWhenNothingBetterExists() {
        assertEquals("203.0.113.7", selectLocalAddress(listOf(v4("203.0.113.7"))))
    }

    /** First non-site-local wins the fallback, so the choice is at least deterministic. */
    @Test
    fun theFallbackIsTheFirstNonSiteLocalCandidate() {
        assertEquals(
            "192.0.0.4",
            selectLocalAddress(listOf(v4("192.0.0.4"), v4("203.0.113.7"))),
        )
    }

    @Test
    fun noCandidatesYieldsNull() {
        assertNull(selectLocalAddress(emptyList()))
    }

    /**
     * "Site-local" is far wider than "on my LAN". Docker's bridge, VirtualBox host-only networks and
     * most VPN tunnels all sit inside 10/8, 172.16/12 or 192.168/16, so preferring site-local alone
     * leaves first-enumerated-wins among exactly the interfaces that are not the LAN. The
     * default-route source address breaks the tie.
     *
     * Scenario table contributed by the moviePicker and passman sessions, who have the machines that
     * reproduce each one. In every case the LAN address is enumerated second.
     */
    @Test
    fun theDefaultRouteBreaksTiesAmongSiteLocalCandidates() {
        val cases = listOf(
            Triple("docker0", "172.17.0.1", "192.168.4.22"),
            Triple("vboxnet0", "192.168.56.1", "192.168.4.22"),
            Triple("utun VPN", "10.8.0.6", "192.168.4.22"),
        )
        for ((label, decoy, lan) in cases) {
            assertEquals(
                lan,
                selectLocalAddress(listOf(v4(decoy), v4(lan)), routeHint = lan),
                "$label ($decoy) enumerates first but the default route is on $lan",
            )
        }
    }

    /** Without a hint the tie is unbroken, which is the documented limitation rather than a bug. */
    @Test
    fun withoutARouteHintTheFirstSiteLocalStillWins() {
        assertEquals(
            "172.17.0.1",
            selectLocalAddress(listOf(v4("172.17.0.1"), v4("192.168.4.22"))),
        )
    }

    /**
     * The hint must only ever promote a site-local candidate, never introduce one. A machine whose
     * default route leaves via a public address still has a LAN address a peer can reach.
     */
    @Test
    fun aNonSiteLocalRouteHintDoesNotBeatALanAddress() {
        assertEquals(
            "192.168.4.22",
            selectLocalAddress(listOf(v4("192.168.4.22"), v4("203.0.113.7")), routeHint = "203.0.113.7"),
        )
    }

    /** A hint naming an address the host does not have must not be returned. */
    @Test
    fun anUnmatchedRouteHintIsIgnored() {
        assertEquals(
            "192.168.4.22",
            selectLocalAddress(listOf(v4("192.168.4.22")), routeHint = "10.99.99.99"),
        )
    }
}
