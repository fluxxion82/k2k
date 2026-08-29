package com.k2k

import java.net.Inet4Address
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
     * One enumerated address, as the platform actual would hand it to the ranking.
     *
     * [prefixLength] defaults to 24 because almost every case here is a home LAN and the field is
     * irrelevant to ranking; the two tests that care pass it explicitly.
     */
    private fun on(interfaceName: String, literal: String, prefixLength: Int = 24): EnumeratedAddress =
        EnumeratedAddress(interfaceName, v4(literal), prefixLength)

    /** The single answer `getLocalAddress()` hands out: the head of the ranking. */
    private fun select(
        candidates: List<EnumeratedAddress>,
        routeHint: String? = null,
    ): String? = rankLocalAddresses(candidates, routeHint).firstOrNull()?.address

    private fun addresses(ranked: List<LocalAddressCandidate>) = ranked.map { it.address }

    // ---- which single address wins -------------------------------------------------------------

    /**
     * The exact address set from the Pixel 8 that surfaced this, in the order it enumerated them.
     * The CLAT address comes first, which is the whole problem.
     */
    @Test
    fun handsetOnMobileData_prefersTheLanAddressOverTheClatAddress() {
        val enumerated = listOf(
            on("v4-rmnet17", "192.0.0.4"), // 464XLAT CLAT — enumerated first, routes nowhere on the LAN
            on("lo", "127.0.0.1"),
            on("wlan0", "192.168.4.30"),   // the address a peer can actually reach
        )

        assertEquals("192.168.4.30", select(enumerated))
    }

    @Test
    fun loopbackAndLinkLocalAreNeverReturned() {
        assertNull(select(listOf(on("lo", "127.0.0.1"), on("eth0", "169.254.10.1"))))
    }

    /** All three RFC 1918 ranges count as reachable-on-the-LAN. */
    @Test
    fun everySiteLocalRangeIsPreferred() {
        for (siteLocal in listOf("10.1.2.3", "172.16.5.6", "192.168.1.100")) {
            assertEquals(
                siteLocal,
                select(listOf(on("v4-rmnet17", "192.0.0.4"), on("wlan0", siteLocal))),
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
        assertEquals("203.0.113.7", select(listOf(on("eth0", "203.0.113.7"))))
    }

    /** First non-site-local wins the fallback, so the choice is at least deterministic. */
    @Test
    fun theFallbackIsTheFirstNonSiteLocalCandidate() {
        assertEquals(
            "192.0.0.4",
            select(listOf(on("v4-rmnet17", "192.0.0.4"), on("eth0", "203.0.113.7"))),
        )
    }

    @Test
    fun noCandidatesYieldsNull() {
        assertNull(select(emptyList()))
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
            Triple("utun4", "10.8.0.6", "192.168.4.22"),
        )
        for ((decoyInterface, decoy, lan) in cases) {
            assertEquals(
                lan,
                select(listOf(on(decoyInterface, decoy), on("en0", lan)), routeHint = lan),
                "$decoyInterface ($decoy) enumerates first but the default route is on $lan",
            )
        }
    }

    /** Without a hint the tie is unbroken, which is the documented limitation rather than a bug. */
    @Test
    fun withoutARouteHintTheFirstSiteLocalStillWins() {
        assertEquals(
            "172.17.0.1",
            select(listOf(on("docker0", "172.17.0.1"), on("en0", "192.168.4.22"))),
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
            select(
                listOf(on("en0", "192.168.4.22"), on("eth1", "203.0.113.7")),
                routeHint = "203.0.113.7",
            ),
        )
    }

    /** A hint naming an address the host does not have must not be returned. */
    @Test
    fun anUnmatchedRouteHintIsIgnored() {
        assertEquals(
            "192.168.4.22",
            select(listOf(on("en0", "192.168.4.22")), routeHint = "10.99.99.99"),
        )
    }

    // ---- the ranked list a pairing screen can show ------------------------------------------------

    /**
     * The winner alone is one guess with no recourse: when it is wrong the user sees a plausible
     * address and sync silently never happens. The full ranking, labelled by interface, lets an
     * application show "192.168.4.22 (en0)" and offer the rest when the guess is wrong.
     */
    @Test
    fun everyUsableAddressIsOfferedInRankOrderWithItsInterface() {
        val ranked = rankLocalAddresses(
            listOf(
                on("docker0", "172.17.0.1"),
                on("lo", "127.0.0.1"),
                on("en0", "192.168.4.22"),
                on("en7", "203.0.113.7"),
                on("vboxnet0", "192.168.56.1"),
            ),
            routeHint = "192.168.4.22",
        )

        assertEquals(
            listOf(
                LocalAddressCandidate("192.168.4.22", "en0", siteLocal = true, onDefaultRoute = true, prefixLength = 24),
                LocalAddressCandidate("172.17.0.1", "docker0", siteLocal = true, onDefaultRoute = false, prefixLength = 24),
                LocalAddressCandidate("192.168.56.1", "vboxnet0", siteLocal = true, onDefaultRoute = false, prefixLength = 24),
                LocalAddressCandidate("203.0.113.7", "en7", siteLocal = false, onDefaultRoute = false, prefixLength = 24),
            ),
            ranked,
        )
    }

    /** Loopback and link-local are not alternatives either; they stay out of the list entirely. */
    @Test
    fun theRankingNeverListsLoopbackOrLinkLocal() {
        val ranked = rankLocalAddresses(
            listOf(on("lo", "127.0.0.1"), on("en0", "169.254.10.1"), on("en0", "192.168.4.22")),
            routeHint = null,
        )
        assertEquals(listOf("192.168.4.22"), addresses(ranked))
    }

    /**
     * The full-tunnel VPN case, documented rather than solved: the default route *is* the tunnel,
     * so the tunnel address ranks first. The library cannot know which interface reaches a peer it
     * has not met, but it can make sure the LAN address is the very next thing offered — and flag
     * which one the route hint chose, so a screen can say why.
     */
    @Test
    fun aFullTunnelVpnRanksFirstButTheLanAddressIsStillOffered() {
        val ranked = rankLocalAddresses(
            listOf(on("utun4", "10.8.0.6"), on("en0", "192.168.4.22")),
            routeHint = "10.8.0.6",
        )

        assertEquals(listOf("10.8.0.6", "192.168.4.22"), addresses(ranked))
        assertTrue(ranked[0].onDefaultRoute)
        assertFalse(ranked[1].onDefaultRoute)
    }

    /**
     * A public default-route source is reported as such even though it does not outrank the LAN
     * address; the flag records a fact about routing, the order records the recommendation.
     */
    @Test
    fun theRouteFlagIsSetOnANonSiteLocalCandidateWithoutPromotingIt() {
        val ranked = rankLocalAddresses(
            listOf(on("en0", "192.168.4.22"), on("eth1", "203.0.113.7")),
            routeHint = "203.0.113.7",
        )

        assertEquals(listOf("192.168.4.22", "203.0.113.7"), addresses(ranked))
        assertFalse(ranked[0].onDefaultRoute)
        assertTrue(ranked[1].onDefaultRoute)
    }

    /** Enumeration order is kept within a tier, so the list is stable across calls. */
    @Test
    fun enumerationOrderIsPreservedWithinATier() {
        val ranked = rankLocalAddresses(
            listOf(on("a", "10.0.0.1"), on("b", "10.0.0.2"), on("c", "10.0.0.3")),
            routeHint = "10.0.0.2",
        )
        assertEquals(listOf("10.0.0.2", "10.0.0.1", "10.0.0.3"), addresses(ranked))
    }

    // ---- prefix length -------------------------------------------------------------------------

    /**
     * The prefix is carried through so a caller can answer "is that stored address on a network I am
     * attached to?". Assuming /24 is not a safe substitute: on a /16 it declares an on-link peer
     * unreachable, which is a fast lie in place of a slow truth.
     */
    @Test
    fun eachCandidateCarriesItsInterfacePrefixLength() {
        val ranked = rankLocalAddresses(
            listOf(on("en0", "192.168.4.22", prefixLength = 24), on("en1", "10.4.1.9", prefixLength = 16)),
            routeHint = null,
        )

        assertEquals(listOf(24, 16), ranked.map { it.prefixLength })
    }

    /**
     * The one assertion that touches the real `interfaceAddresses` → `inetAddresses` lookup rather
     * than a synthetic list. It cannot assert a value — every machine differs — but a wiring mistake
     * there produces a nonsense prefix, and this catches that on whatever host runs it.
     */
    @Test
    fun enumeratedPrefixesAreInRangeOnThisHost() {
        for (candidate in NetInterface.getLocalAddressCandidates()) {
            assertTrue(
                candidate.prefixLength in 0..32,
                "${candidate.interfaceName} reported prefix ${candidate.prefixLength}",
            )
        }
    }

    /** Ranking must not reorder on the new field, only carry it. */
    @Test
    fun prefixLengthDoesNotAffectRankOrder() {
        val ranked = rankLocalAddresses(
            listOf(on("a", "10.0.0.1", prefixLength = 8), on("b", "10.0.0.2", prefixLength = 30)),
            routeHint = "10.0.0.2",
        )

        assertEquals(listOf("10.0.0.2", "10.0.0.1"), addresses(ranked))
    }
}
