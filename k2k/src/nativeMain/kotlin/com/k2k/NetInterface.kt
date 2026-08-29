package com.k2k

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.refTo
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.darwin.freeifaddrs
import platform.darwin.getifaddrs
import platform.darwin.ifaddrs
import platform.darwin.inet_ntop
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.INET_ADDRSTRLEN
import platform.posix.NI_MAXHOST
import platform.posix.NI_NUMERICHOST
import platform.posix.getnameinfo
import platform.posix.sockaddr_in
import platform.posix.socklen_t

actual object NetInterface {
    @OptIn(ExperimentalForeignApi::class)
    actual fun getAddresses(): Set<String> {
        val addresses = mutableSetOf<String>()
        memScoped {
            val ifaddrs = allocPointerTo<ifaddrs>()
            var ifaPtr: CPointer<ifaddrs>? = ifaddrs.value
            if (getifaddrs(ifaddrs.ptr) == 0) {
                while (ifaPtr != null) {
                    if (ifaPtr.pointed.ifa_addr?.pointed?.sa_family?.toInt() == AF_INET
                        || ifaPtr.pointed.ifa_addr?.pointed?.sa_family?.toInt() == AF_INET6
                    ) {
                        val host = allocArray<ByteVar>(NI_MAXHOST)
                        val res = getnameinfo(
                            ifaPtr.pointed.ifa_addr?.reinterpret(),
                            (ifaPtr.pointed.ifa_addr?.pointed?.sa_len ?: 0) as socklen_t, host,
                            NI_MAXHOST.toUInt(), null, 0u, NI_NUMERICHOST
                        )
                        if (res == 0) {
                            addresses.add(host.toKString())
                        }
                    }
                    ifaPtr = ifaPtr.pointed.ifa_next?.reinterpret()
                }
            }
            freeifaddrs(ifaPtr)
        }
        return addresses
    }

    @OptIn(ExperimentalForeignApi::class)
    actual fun getLocalAddress(): String  {
        return memScoped {
            val ifaddrsPtr = alloc<CPointerVar<ifaddrs>>()
            if (getifaddrs(ifaddrsPtr.ptr) != 0) return ""

            var currentInterface = ifaddrsPtr.value
            while (currentInterface != null) {
                val interfaceName = currentInterface.pointed.ifa_name?.toKString()
                if (interfaceName == "en0") { // Wi-Fi interface
                    val addr = currentInterface.pointed.ifa_addr?.reinterpret<sockaddr_in>()
                    if (addr != null && addr.pointed.sin_family.toInt() == AF_INET) {
                        val ipBytes = ByteArray(INET_ADDRSTRLEN)
                        val ip = inet_ntop(
                            AF_INET,
                            addr.pointed.sin_addr.ptr,
                            ipBytes.refTo(0),
                            ipBytes.size.toUInt()
                        )?.toKString()
                        freeifaddrs(ifaddrsPtr.value)
                        return@memScoped ip.orEmpty()
                    }
                }
                currentInterface = currentInterface.pointed.ifa_next
            }

            freeifaddrs(ifaddrsPtr.value)
            ""
        }
    }

    /**
     * Only the `en0` address [getLocalAddress] already finds, labelled as such. No ranking and no
     * route hint yet: the native actual still hardcodes `en0`, which is right on an iOS handset by
     * luck and wrong on a Mac on Ethernet. Replacing it with the same enumeration-plus-ranking the
     * JVM actuals use is deferred to passman's iOS port; this keeps the two entry points consistent
     * with each other until then.
     */
    actual fun getLocalAddressCandidates(): List<LocalAddressCandidate> {
        val address = getLocalAddress()
        if (address.isEmpty()) return emptyList()
        return listOf(
            LocalAddressCandidate(
                address = address,
                interfaceName = "en0",
                siteLocal = isSiteLocal(address),
                onDefaultRoute = false,
                // Left at the 0 sentinel deliberately: getLocalAddress() reports no netmask, and a
                // guessed /24 on a /16 network would tell a caller an on-link peer is unreachable.
                // Unknown has to stay unknown until this walks ifaddrs properly.
                prefixLength = 0,
            )
        )
    }

    /** RFC 1918: 10/8, 172.16/12, 192.168/16 — the same ranges `Inet4Address.isSiteLocalAddress` reports. */
    private fun isSiteLocal(dottedQuad: String): Boolean {
        val octets = dottedQuad.split('.').map { it.toIntOrNull() ?: return false }
        if (octets.size != 4) return false
        return octets[0] == 10 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168)
    }
}