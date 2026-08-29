package com.k2k

expect object NetInterface {
    // udp, no isLoopback, broadcastAddress is not null
    fun getAddresses(): Set<String>

    /**
     * The single address to hand a peer as "reach me here": the head of [getLocalAddressCandidates],
     * or a last-resort platform default when that list is empty.
     *
     * One guess with no recourse. An application that can show the user a choice should call
     * [getLocalAddressCandidates] instead, because when this guess is wrong the failure is silent:
     * a plausible address on screen, and sync that never happens.
     */
    fun getLocalAddress(): String

    /**
     * Every IPv4 address a peer might reach this host on, best guess first, each labelled with the
     * interface it belongs to so a pairing screen can say `192.168.4.22 (en0)` and offer the rest.
     *
     * Ranking: the site-local address on the default route, then the other site-local addresses,
     * then everything else, enumeration order within a tier. Loopback and link-local are excluded.
     * See `rankLocalAddresses` in `jvmSources` for the reasoning behind each rule and the cases it
     * is pinned against. Empty when the host has no usable IPv4 address at all.
     */
    fun getLocalAddressCandidates(): List<LocalAddressCandidate>
}

/**
 * One address a peer might reach this host on.
 *
 * @property address Dotted-quad IPv4 literal.
 * @property interfaceName The OS interface name (`en0`, `wlan0`, `docker0`, `utun4`). The only label
 *   available on every platform; what it means is for the reader. A `utun`/`tun` prefix is a tunnel
 *   and `docker`/`vbox`/`br-` a virtual bridge on the machines this was written against, but the
 *   library does not classify and an application should not need to.
 * @property siteLocal Whether [address] is RFC 1918 (10/8, 172.16/12, 192.168/16). Candidates that
 *   are not ranked after every one that is.
 * @property onDefaultRoute Whether the OS would source traffic to an off-link destination from this
 *   address. Among site-local candidates this one is ranked first. A fact about routing rather than
 *   a recommendation: with a full-tunnel VPN up the tunnel carries the default route and ranks
 *   first, and this flag is how a screen can say so.
 * @property prefixLength The interface's network prefix length, or **0 when it is not known** — the
 *   native actual has no source for it. Zero is a sentinel a caller must treat as *do not narrow*,
 *   never as a default to substitute for: guessing /24 on a /16 network declares an on-link peer
 *   unreachable, which is a fast lie in place of a slow truth. Only meaningful against [address];
 *   ranking ignores it entirely.
 */
data class LocalAddressCandidate(
    val address: String,
    val interfaceName: String,
    val siteLocal: Boolean,
    val onDefaultRoute: Boolean,
    val prefixLength: Int = 0,
)
