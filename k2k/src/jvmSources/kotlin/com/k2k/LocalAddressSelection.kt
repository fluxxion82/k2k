package com.k2k

import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Ranks a host's IPv4 addresses by how likely a LAN peer is to reach each one. The head is what
 * [NetInterface.getLocalAddress] hands out; the whole list is [NetInterface.getLocalAddressCandidates].
 *
 * A pure function so the ranking can be tested against fixed address sets. The behaviour depends
 * entirely on what a machine happens to enumerate, which makes it exactly the kind of logic that is
 * correct on every developer's laptop and wrong on a user's device — and wrong *silently*, because
 * an unroutable address produces no error anywhere. It shows on screen, the user types it into
 * another device, and sync simply does not happen. That is also why the full ranking is exposed
 * rather than only the winner: an application that can show the alternatives gives the user a way
 * out of a wrong guess; one that cannot leaves them with nothing to act on.
 *
 * Three tiers, enumeration order within each.
 *
 * **Site-local on the default route.** "Site-local" is not nearly as narrow as it sounds:
 * `isSiteLocalAddress` is 10/8, 172.16/12 and 192.168/16, which also covers Docker's default bridge
 * (172.17/16), VirtualBox host-only networks (192.168.56/24) and most VPN tunnels (10/8). Preferring
 * site-local alone leaves first-enumerated-wins among exactly those, which is the same coin flip with
 * different losers — and a developer machine running Docker is the common case, not an exotic one.
 * [routeHint] comes from [defaultRouteSourceAddress] and promotes a site-local candidate to the top.
 *
 * **Other site-local.** Rejects the 464XLAT CLAT address (192.0.0.0/29, RFC 7335) a handset carries
 * on its cellular interface. Observed on a Pixel 8 where enumeration placed that ahead of `wlan0`,
 * so this returned `192.0.0.4` while the reachable address was `192.168.4.30`.
 *
 * **Everything else.** A host with only a routable public address stays reachable.
 *
 * The route hint is a tiebreaker, never the primary rule. With a full-tunnel VPN the default route
 * *is* the VPN, so as a primary rule this would hand out the VPN address unconditionally, and a
 * non-site-local route source would beat a perfectly good LAN address. Restricting it to promoting
 * an already-site-local candidate avoids both; a non-site-local hint is still reported through
 * [LocalAddressCandidate.onDefaultRoute], since that is a fact about routing, but it does not move.
 *
 * **Known limitation.** With a full-tunnel VPN up, the hint is the VPN's own address and it ranks
 * first. There is no good answer available: the library cannot know which interface reaches a peer
 * it has not met yet. What it can do is put the LAN address second and flag which one routing
 * chose, so an application that offers the user a choice can explain it.
 *
 * Loopback and link-local are excluded outright; they are not alternatives either.
 *
 * Design converged on by the moviePicker and passman sessions, who between them have the machines
 * that reproduce each case.
 *
 * @param candidates enumerated addresses in enumeration order.
 */
internal fun rankLocalAddresses(
    candidates: Iterable<EnumeratedAddress>,
    routeHint: String?,
): List<LocalAddressCandidate> {
    val onRoute = mutableListOf<LocalAddressCandidate>()
    val siteLocal = mutableListOf<LocalAddressCandidate>()
    val other = mutableListOf<LocalAddressCandidate>()

    for ((interfaceName, address, prefixLength) in candidates) {
        if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
        val host = address.hostAddress ?: continue
        val candidate = LocalAddressCandidate(
            address = host,
            interfaceName = interfaceName,
            siteLocal = address.isSiteLocalAddress,
            onDefaultRoute = host == routeHint,
            prefixLength = prefixLength,
        )
        when {
            // The route hint only ever promotes a site-local candidate; it never introduces one.
            candidate.siteLocal && candidate.onDefaultRoute -> onRoute.add(candidate)
            candidate.siteLocal -> siteLocal.add(candidate)
            else -> other.add(candidate)
        }
    }
    return onRoute + siteLocal + other
}

/**
 * Every IPv4 address on an interface that is up and not loopback, labelled with the interface name,
 * in enumeration order — the input [rankLocalAddresses] expects. Shared by the jvm and android
 * actuals, which are otherwise byte-identical.
 */
internal fun enumerateLocalAddresses(): List<EnumeratedAddress> {
    val candidates = mutableListOf<EnumeratedAddress>()
    for (networkInterface in NetworkInterface.getNetworkInterfaces()) {
        try {
            if (networkInterface.isLoopback || !networkInterface.isUp) continue
        } catch (ignored: Exception) {
            continue
        }
        // Still walking `inetAddresses`, with the prefix looked up alongside rather than switching
        // the loop to `interfaceAddresses`. Ranking preserves enumeration order within a tier, and
        // the two APIs promise nothing about matching each other's order - swapping would silently
        // reshuffle ties, which is how this selection got its previous bugs.
        val prefixes = runCatching {
            networkInterface.interfaceAddresses
                .mapNotNull { entry -> entry.address?.let { it to entry.networkPrefixLength.toInt() } }
                .toMap()
        }.getOrElse { emptyMap() }
        for (address in networkInterface.inetAddresses) {
            if (address is Inet4Address) {
                candidates.add(EnumeratedAddress(networkInterface.name, address, prefixes[address] ?: 0))
            }
        }
    }
    return candidates
}

/**
 * One address as the platform enumerated it, before ranking.
 *
 * [prefixLength] is 0 when the platform did not report one; see [LocalAddressCandidate.prefixLength]
 * for why that stays a sentinel rather than becoming a guess.
 */
internal data class EnumeratedAddress(
    val interfaceName: String,
    val address: Inet4Address,
    val prefixLength: Int,
)

/**
 * The source address the OS would use to reach an off-link destination, or null if it cannot be
 * determined.
 *
 * `connect` on a *UDP* socket sends nothing. It only fixes the peer, which makes the kernel resolve a
 * route and pick a source address for it — the same `src` that `ip route get` reports. No permission
 * is required and it works on both JVM and Android.
 *
 * The target is TEST-NET-1 (192.0.2.0/24, RFC 5737), deliberately: it is guaranteed never to be
 * routed or to resolve to a real host, so this cannot be misread as telemetry by someone reading the
 * code or a firewall log. A real address like 1.1.1.1 would work identically and look far worse.
 *
 * Best-effort by design. A machine with no route at all is a normal state for a LAN transport, not an
 * error, so this returns null and lets the caller fall back to enumeration order.
 */
internal fun defaultRouteSourceAddress(): String? = try {
    DatagramSocket().use { socket ->
        socket.connect(InetAddress.getByName("192.0.2.1"), 9)
        val local = socket.localAddress
        if (local is Inet4Address && !local.isAnyLocalAddress) local.hostAddress else null
    }
} catch (ignored: Exception) {
    null
}
