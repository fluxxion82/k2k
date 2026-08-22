package com.k2k

import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Chooses which of a host's IPv4 addresses to hand a peer as "reach me here".
 *
 * A pure function so the choice can be tested against fixed address sets. The behaviour depends
 * entirely on what a machine happens to enumerate, which makes it exactly the kind of logic that is
 * correct on every developer's laptop and wrong on a user's device — and wrong *silently*, because
 * an unroutable address produces no error anywhere. It shows on screen, the user types it into
 * another device, and sync simply does not happen.
 *
 * Two rules, in order.
 *
 * **Prefer site-local**, which rejects the 464XLAT CLAT address (192.0.0.0/29, RFC 7335) a handset
 * carries on its cellular interface. Observed on a Pixel 8 where enumeration placed that ahead of
 * `wlan0`, so this returned `192.0.0.4` while the reachable address was `192.168.4.30`.
 *
 * **Then break ties with the default-route source address**, because "site-local" is not nearly as
 * narrow as it sounds: `isSiteLocalAddress` is 10/8, 172.16/12 and 192.168/16, which also covers
 * Docker's default bridge (172.17/16), VirtualBox host-only networks (192.168.56/24) and most VPN
 * tunnels (10/8). Preferring site-local alone leaves first-enumerated-wins among exactly those,
 * which is the same coin flip with different losers — and a developer machine running Docker is the
 * common case, not an exotic one.
 *
 * [routeHint] comes from [defaultRouteSourceAddress] and is used **only** to choose among site-local
 * candidates, never as the primary rule. That distinction matters: with a full-tunnel VPN the default
 * route *is* the VPN, so as a primary rule this would hand out the VPN address unconditionally, and a
 * non-site-local route source would beat a perfectly good LAN address.
 *
 * **Known limitation.** With a full-tunnel VPN up, the hint is the VPN's own address and this returns
 * it. There is no good answer available: the library cannot know which interface reaches a peer it
 * has not met yet. An application that can offer the user a choice should do so rather than rely on
 * this guess.
 *
 * Design converged on by the moviePicker and passman sessions, who between them have the machines
 * that reproduce each case.
 */
internal fun selectLocalAddress(
    candidates: Iterable<Inet4Address>,
    routeHint: String? = null,
): String? {
    var firstSiteLocal: String? = null
    var fallback: String? = null

    for (address in candidates) {
        if (address.isLoopbackAddress || address.isLinkLocalAddress) continue
        val host = address.hostAddress ?: continue
        if (address.isSiteLocalAddress) {
            // The route hint only ever promotes a site-local candidate; it never introduces one.
            if (host == routeHint) return host
            if (firstSiteLocal == null) firstSiteLocal = host
        } else if (fallback == null) {
            fallback = host
        }
    }
    return firstSiteLocal ?: fallback
}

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
