package com.phantom

import com.phantom.NetworkUtils.InterfaceAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the pure address-selection logic in [NetworkUtils].
 * (Interface enumeration itself needs a device; the selection over a
 * given list of interfaces is pure and fully testable here.)
 *
 * Regression coverage for the Phase 1 bug: the old range-only check
 * picked the phone's mobile-data CGNAT address (100.100.100.200) as the
 * "Tailscale address", because both Tailscale and the carrier hand out
 * 100.64.0.0/10 addresses. Selection must use the interface NAME.
 */
class NetworkUtilsTest {

    @Test
    fun `tailscale address comes from the tailscale interface`() {
        val addresses = listOf(
            // Cellular data comes first in enumeration order — the old
            // code picked this one by mistake.
            InterfaceAddress("rmnet_data0", "100.100.100.200"),
            InterfaceAddress("tailscale0", "100.100.100.100"),
            InterfaceAddress("wlan0", "192.168.1.42"),
        )
        assertEquals("100.100.100.100", NetworkUtils.selectTailscaleIp(addresses))
    }

    @Test
    fun `no tailscale interface means no tailscale address`() {
        val addresses = listOf(
            InterfaceAddress("rmnet_data0", "100.100.100.200"),
            InterfaceAddress("wlan0", "192.168.1.42"),
        )
        assertNull(NetworkUtils.selectTailscaleIp(addresses))
    }

    @Test
    fun `lan address prefers wlan0 and never cgnat`() {
        val addresses = listOf(
            InterfaceAddress("rmnet_data0", "100.100.100.200"),
            InterfaceAddress("tailscale0", "100.100.100.100"),
            InterfaceAddress("wlan0", "192.168.1.42"),
        )
        assertEquals("192.168.1.42", NetworkUtils.selectLanIp(addresses))
    }

    @Test
    fun `lan address falls back to any rfc1918 address`() {
        val addresses = listOf(
            InterfaceAddress("eth0", "10.0.2.15"),
            InterfaceAddress("rmnet_data0", "100.100.100.200"),
        )
        assertEquals("10.0.2.15", NetworkUtils.selectLanIp(addresses))
    }

    @Test
    fun `lan address is null when only cgnat and public exist`() {
        val addresses = listOf(
            InterfaceAddress("rmnet_data0", "100.100.100.200"),
            InterfaceAddress("tailscale0", "100.100.100.100"),
        )
        assertNull(NetworkUtils.selectLanIp(addresses))
    }

    @Test
    fun `isCgnat matches the 100-64-0-0 slash 10 range`() {
        assertTrue(NetworkUtils.isCgnat("100.64.0.1"))
        assertTrue(NetworkUtils.isCgnat("100.100.100.200"))
        assertTrue(NetworkUtils.isCgnat("100.127.255.255"))
        assertFalse(NetworkUtils.isCgnat("100.63.0.1"))
        assertFalse(NetworkUtils.isCgnat("100.128.0.1"))
        assertFalse(NetworkUtils.isCgnat("192.168.1.1"))
        assertFalse(NetworkUtils.isCgnat("not-an-ip"))
    }

    @Test
    fun `isPrivateLan matches rfc1918 only`() {
        assertTrue(NetworkUtils.isPrivateLan("10.0.2.15"))
        assertTrue(NetworkUtils.isPrivateLan("172.16.0.1"))
        assertTrue(NetworkUtils.isPrivateLan("172.31.255.255"))
        assertTrue(NetworkUtils.isPrivateLan("192.168.1.42"))
        assertFalse(NetworkUtils.isPrivateLan("172.15.0.1"))
        assertFalse(NetworkUtils.isPrivateLan("172.32.0.1"))
        assertFalse(NetworkUtils.isPrivateLan("100.100.100.100"))
        assertFalse(NetworkUtils.isPrivateLan("8.8.8.8"))
    }
}
