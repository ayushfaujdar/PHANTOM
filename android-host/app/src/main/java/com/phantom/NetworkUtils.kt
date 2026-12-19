package com.phantom

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Small network helpers for the control panel. No network access is
 * performed — this only enumerates the device's own interfaces.
 *
 * Address-selection rules (Phase 2 fix — see below):
 * 1. The Tailscale address is the address on the interface NAMED
 *    "tailscale0". The CGNAT range alone is NOT the discriminator:
 *    the mobile-data interface also gets a CGNAT address (100.98.x.x
 *    on this phone's carrier), and the Phase 1 range-only check picked
 *    that cellular address up as the "dashboard address" — it only
 *    works on the phone itself, never from the laptop.
 * 2. The same-Wi-Fi fallback is an RFC1918 private address (10/8,
 *    172.16/12, 192.168/16), preferring wlan0. A CGNAT address is
 *    never shown as a connect address.
 */
object NetworkUtils {

    /** One (interface name, IPv4 address) pair from the device. */
    data class InterfaceAddress(val interfaceName: String, val ipv4: String)

    /**
     * The device's Tailscale IPv4 address, if Tailscale is connected:
     * the address on the "tailscale0" interface. Returns null when
     * Tailscale is not connected — never a cellular CGNAT address.
     */
    fun getTailscaleIpv4(): String? = selectTailscaleIp(getInterfaceAddresses())

    /**
     * The device's Wi-Fi LAN IPv4 address, if it has one: an RFC1918
     * private address, preferring wlan0. Returns null when there is no
     * usable LAN address.
     */
    fun getWifiLanIpv4(): String? = selectLanIp(getInterfaceAddresses())

    /** All non-loopback IPv4 addresses on the device's interfaces. */
    fun getAllIpv4(): List<String> = getInterfaceAddresses().map { it.ipv4 }

    /** All non-loopback interface/address pairs on the device. */
    fun getInterfaceAddresses(): List<InterfaceAddress> {
        val out = mutableListOf<InterfaceAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return out
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        out.add(
                            InterfaceAddress(
                                interfaceName = iface.name,
                                ipv4 = addr.hostAddress ?: continue,
                            ),
                        )
                    }
                }
            }
        } catch (_: Exception) {
            // Interface enumeration can fail on restricted devices; the
            // caller treats an empty list as "no address found".
        }
        return out
    }

    /**
     * Pure selection logic (unit-tested): the Tailscale address is the
     * one on an interface whose name starts with "tailscale".
     */
    fun selectTailscaleIp(addresses: List<InterfaceAddress>): String? =
        addresses.firstOrNull { it.interfaceName.startsWith("tailscale") }?.ipv4

    /**
     * Pure selection logic (unit-tested): an RFC1918 private address,
     * preferring wlan0. CGNAT and public addresses are never selected.
     */
    fun selectLanIp(addresses: List<InterfaceAddress>): String? {
        val private = addresses.filter { isPrivateLan(it.ipv4) }
        return private.firstOrNull { it.interfaceName == "wlan0" }?.ipv4
            ?: private.firstOrNull()?.ipv4
    }

    /** True for 100.64.0.0/10 (CGNAT) — the range Tailscale AND mobile carriers use. */
    fun isCgnat(ipv4: String): Boolean {
        val octets = ipv4.split(".").mapNotNull { it.toIntOrNull() }
        if (octets.size < 2) return false
        return octets[0] == 100 && octets[1] in 64..127
    }

    /** True for RFC1918 private addresses: 10/8, 172.16/12, 192.168/16. */
    fun isPrivateLan(ipv4: String): Boolean {
        val octets = ipv4.split(".").mapNotNull { it.toIntOrNull() }
        if (octets.size < 2) return false
        return when (octets[0]) {
            10 -> true
            172 -> octets[1] in 16..31
            192 -> octets[1] == 168
            else -> false
        }
    }
}
