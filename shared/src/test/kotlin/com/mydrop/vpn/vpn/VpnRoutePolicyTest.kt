package com.mydrop.vpn.vpn

import com.mydrop.vpn.core.xray.XrayConfigFactory
import java.math.BigInteger
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnRoutePolicyTest {

    private val legacySdks = listOf(26, 29, 32)
    private val modernSdks = listOf(33, 34, 35)
    private val allSdks = legacySdks + modernSdks

    @Test
    fun `bypassLan false or lockdown true always yields exact full-capture routes with zero exclusions`() {
        val cases = listOf(
            false to false,
            false to true,
            true to true,
        )
        for ((bypassLan, lockdown) in cases) {
            for (sdk in allSdks) {
                val plan = VpnRoutePolicy.build(
                    bypassLan = bypassLan,
                    lockdownEnabled = lockdown,
                    sdkInt = sdk,
                )
                assertEquals(
                    "Expected full-capture routes for bypassLan=$bypassLan lockdown=$lockdown sdk=$sdk",
                    listOf("0.0.0.0/0", "::/0"),
                    plan.includeRoutes.map { it.cidr },
                )
                assertTrue(
                    "Expected zero excludeRoutes for bypassLan=$bypassLan lockdown=$lockdown sdk=$sdk",
                    plan.excludeRoutes.isEmpty(),
                )
                for (ip in listOf("10.0.0.1", "26.1.2.3", "100.64.0.1", "192.168.1.1", "172.19.0.2", "1.1.1.1", "fd00::1", "fe80::1", "2001:4860:4860::8888")) {
                    assertTrue(
                        "$ip must route into TUN when bypassLan=$bypassLan lockdown=$lockdown sdk=$sdk",
                        plan.routesToTun(ip),
                    )
                }
            }
        }
    }

    @Test
    fun `api 33+ bypassLan uses default routes plus TUN subnet overrides and explicit exclusions`() {
        for (sdk in modernSdks) {
            val plan = VpnRoutePolicy.build(bypassLan = true, lockdownEnabled = false, sdkInt = sdk)
            assertEquals(
                listOf("0.0.0.0/0", "172.19.0.0/30", "::/0", "fdfe:dcba:9876::/126"),
                plan.includeRoutes.map { it.cidr },
            )
            assertEquals(
                listOf(
                    "10.0.0.0/8",
                    "26.0.0.0/8",
                    "100.64.0.0/10",
                    "169.254.0.0/16",
                    "172.16.0.0/12",
                    "192.168.0.0/16",
                    "224.0.0.0/4",
                    "255.255.255.255/32",
                    "fc00::/7",
                    "fe80::/10",
                    "ff00::/8",
                ),
                plan.excludeRoutes.map { it.cidr },
            )
        }
    }

    @Test
    fun `excluded IPv4 LAN, mesh, Radmin, multicast, and broadcast ranges bypass TUN on all API levels`() {
        val excludedIpv4 = listOf(
            "10.0.0.0",
            "10.0.0.1",
            "10.255.255.255",
            "172.16.0.0",
            "172.16.0.1",
            "172.18.255.255",
            "172.19.0.4",
            "172.31.255.255",
            "192.168.0.0",
            "192.168.1.10",
            "192.168.255.255",
            "169.254.0.0",
            "169.254.1.1",
            "169.254.255.255",
            "100.64.0.0",
            "100.64.0.1",
            "100.127.255.255",
            "26.0.0.0",
            "26.1.2.3",
            "26.255.255.255",
            "224.0.0.0",
            "224.0.0.251",
            "239.255.255.250",
            "239.255.255.255",
            "255.255.255.255",
        )
        for (sdk in allSdks) {
            val plan = VpnRoutePolicy.build(bypassLan = true, lockdownEnabled = false, sdkInt = sdk)
            for (ip in excludedIpv4) {
                assertFalse(
                    "Excluded IPv4 $ip must NOT route to TUN on sdk=$sdk",
                    plan.routesToTun(ip),
                )
            }
        }
    }

    @Test
    fun `TUN IPv4 subnet including TUN_DNS_V4 always routes into TUN on all API levels`() {
        val tunIpv4 = listOf(
            "172.19.0.0",
            XrayConfigFactory.TUN_ADDRESS_V4,
            XrayConfigFactory.TUN_DNS_V4,
            "172.19.0.3",
        )
        for (sdk in allSdks) {
            val plan = VpnRoutePolicy.build(bypassLan = true, lockdownEnabled = false, sdkInt = sdk)
            for (ip in tunIpv4) {
                assertTrue(
                    "TUN IPv4 $ip must ALWAYS route to TUN on sdk=$sdk",
                    plan.routesToTun(ip),
                )
            }
        }
    }

    @Test
    fun `public IPv4 and loopback addresses always route into TUN on all API levels`() {
        val publicIpv4 = listOf(
            "0.0.0.1",
            "1.1.1.1",
            "8.8.8.8",
            "9.255.255.255",
            "11.0.0.1",
            "25.255.255.255",
            "27.0.0.1",
            "99.255.255.255",
            "100.63.255.255",
            "100.128.0.1",
            "127.0.0.1",
            "169.253.255.255",
            "169.255.0.1",
            "172.15.255.255",
            "172.32.0.1",
            "192.167.255.255",
            "192.169.0.1",
            "223.255.255.255",
            "240.0.0.1",
            "255.255.255.254",
        )
        for (sdk in allSdks) {
            val plan = VpnRoutePolicy.build(bypassLan = true, lockdownEnabled = false, sdkInt = sdk)
            for (ip in publicIpv4) {
                assertTrue(
                    "Public/loopback IPv4 $ip must ALWAYS route to TUN on sdk=$sdk",
                    plan.routesToTun(ip),
                )
            }
        }
    }

    @Test
    fun `public IPv6 and TUN IPv6 always route into TUN while LAN and multicast IPv6 are excluded`() {
        val tunAndPublicIpv6 = listOf(
            "2001:4860:4860::8888",
            "2606:4700:4700::1111",
            "::ffff:8.8.8.8",
            "::ffff:192.168.1.1",
            "::1",
            "fbff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            "fe00::1",
            "fe7f:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            "fec0::1",
            "feff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            "fdfe:dcba:9876::",
            XrayConfigFactory.TUN_ADDRESS_V6,
            "fdfe:dcba:9876::2",
            "fdfe:dcba:9876::3",
        )
        val excludedIpv6 = listOf(
            "fc00::",
            "fc00::1",
            "fd00::1",
            "fdfe:dcba:9876::4",
            "fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            "fe80::",
            "fe80::1",
            "febf:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            "ff00::",
            "ff02::1",
            "ff02::fb",
            "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
        )
        for (sdk in allSdks) {
            val plan = VpnRoutePolicy.build(bypassLan = true, lockdownEnabled = false, sdkInt = sdk)
            for (ip in tunAndPublicIpv6) {
                assertTrue(
                    "Public/TUN IPv6 $ip must ALWAYS route to TUN on sdk=$sdk",
                    plan.routesToTun(ip),
                )
            }
            for (ip in excludedIpv6) {
                assertFalse(
                    "Excluded LAN/multicast IPv6 $ip must NOT route to TUN on sdk=$sdk",
                    plan.routesToTun(ip),
                )
            }
        }
    }

    @Test
    fun `legacy API 26-32 complement CIDRs are normalized, non-overlapping, AOSP-valid, and form an exact partition`() {
        val plan = VpnRoutePolicy.build(bypassLan = true, lockdownEnabled = false, sdkInt = 32)
        assertTrue("API < 33 must emit zero excludeRoutes", plan.excludeRoutes.isEmpty())

        val v4Routes = plan.includeRoutes.filter { it.family == VpnRoutePolicy.Family.IPv4 }
        val v6Routes = plan.includeRoutes.filter { it.family == VpnRoutePolicy.Family.IPv6 }
        assertTrue("Expected non-empty IPv4 complement routes", v4Routes.isNotEmpty())
        assertTrue("Expected non-empty IPv6 complement routes", v6Routes.isNotEmpty())

        // Verify IPv4 routes: valid prefix, host bits cleared, non-loopback network address, sorted, disjoint.
        var prevV4End = -1L
        var v4IncludedCount = 0L
        for (route in v4Routes) {
            assertTrue("IPv4 prefix out of bounds: ${route.cidr}", route.prefixLength in 0..32)
            val addr = InetAddress.getByName(route.address)
            assertFalse("AOSP VpnService.Builder rejects loopback route: ${route.cidr}", addr.isLoopbackAddress)

            val raw = bytesToUnsignedBigInt(addr.address).toLong()
            val mask = if (route.prefixLength == 0) 0L else (0xFFFF_FFFFL shl (32 - route.prefixLength)) and 0xFFFF_FFFFL
            assertEquals("Host bits not cleared in ${route.cidr}", raw and mask, raw)

            val size = 1L shl (32 - route.prefixLength)
            val end = raw + size - 1L
            assertTrue("IPv4 complement routes overlap or unsorted at ${route.cidr}", raw > prevV4End)
            prevV4End = end
            v4IncludedCount += size
        }

        // Exact IPv4 cardinality proof: included + excluded - TUN_V4(/30) == 2^32.
        val v4ExcludedCount = VpnRoutePolicy.EXCLUDED_V4_CIDRS.sumOf { cidr ->
            val prefix = cidr.substringAfter('/').toInt()
            1L shl (32 - prefix)
        }
        val tunV4Size = 1L shl (32 - XrayConfigFactory.TUN_PREFIX_V4)
        assertEquals(
            "IPv4 complement + excluded - TUN_V4 must partition all 2^32 addresses exactly",
            1L shl 32,
            v4IncludedCount + v4ExcludedCount - tunV4Size,
        )

        // Verify IPv6 routes: valid prefix, host bits cleared, non-loopback network address, sorted, disjoint.
        val allOnesV6 = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)
        var prevV6End = BigInteger.valueOf(-1)
        var v6IncludedCount = BigInteger.ZERO
        for (route in v6Routes) {
            assertTrue("IPv6 prefix out of bounds: ${route.cidr}", route.prefixLength in 0..128)
            val bytes = VpnRoutePolicy.parseIpv6Bytes(route.address)
            val addr = InetAddress.getByAddress(bytes)
            assertFalse("AOSP VpnService.Builder rejects loopback route: ${route.cidr}", addr.isLoopbackAddress)

            val raw = BigInteger(1, bytes)
            val mask = if (route.prefixLength == 0) {
                BigInteger.ZERO
            } else {
                allOnesV6.shiftLeft(128 - route.prefixLength).and(allOnesV6)
            }
            assertEquals("Host bits not cleared in ${route.cidr}", raw.and(mask), raw)

            val size = BigInteger.ONE.shiftLeft(128 - route.prefixLength)
            val end = raw.add(size).subtract(BigInteger.ONE)
            assertTrue("IPv6 complement routes overlap or unsorted at ${route.cidr}", raw > prevV6End)
            prevV6End = end
            v6IncludedCount = v6IncludedCount.add(size)
        }

        // Exact IPv6 cardinality proof: included + excluded - TUN_V6(/126) == 2^128.
        val v6ExcludedCount = VpnRoutePolicy.EXCLUDED_V6_CIDRS.fold(BigInteger.ZERO) { acc, cidr ->
            val prefix = cidr.substringAfter('/').toInt()
            acc.add(BigInteger.ONE.shiftLeft(128 - prefix))
        }
        val tunV6Size = BigInteger.ONE.shiftLeft(128 - XrayConfigFactory.TUN_PREFIX_V6)
        assertEquals(
            "IPv6 complement + excluded - TUN_V6 must partition all 2^128 addresses exactly",
            BigInteger.ONE.shiftLeft(128),
            v6IncludedCount.add(v6ExcludedCount).subtract(tunV6Size),
        )
    }

    @Test
    fun `legacy API 26-32 and modern API 33+ produce identical routing decisions`() {
        val legacy = VpnRoutePolicy.build(bypassLan = true, lockdownEnabled = false, sdkInt = 32)
        val modern = VpnRoutePolicy.build(bypassLan = true, lockdownEnabled = false, sdkInt = 33)
        val samples = listOf(
            "0.0.0.0", "1.1.1.1", "8.8.8.8", "9.255.255.255", "10.0.0.0", "10.1.2.3", "11.0.0.0",
            "25.255.255.255", "26.0.0.1", "26.255.255.255", "27.0.0.0",
            "100.63.255.255", "100.64.0.1", "100.127.255.255", "100.128.0.0",
            "127.0.0.1", "169.254.1.1", "172.15.255.255", "172.16.0.1",
            "172.19.0.0", "172.19.0.1", "172.19.0.2", "172.19.0.3", "172.19.0.4",
            "172.31.255.255", "172.32.0.0", "192.168.1.1", "192.169.0.1",
            "223.255.255.255", "224.0.0.251", "239.255.255.255", "240.0.0.0",
            "255.255.255.254", "255.255.255.255",
            "::", "::1", "::ffff:8.8.8.8", "::ffff:192.168.1.1",
            "2001:4860:4860::8888", "2606:4700:4700::1111",
            "fbff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            "fc00::1", "fd00::1",
            "fdfe:dcba:9876::", "fdfe:dcba:9876::1", "fdfe:dcba:9876::2", "fdfe:dcba:9876::3", "fdfe:dcba:9876::4",
            "fe00::1", "fe80::1", "fec0::1", "ff02::fb", "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
        )
        for (ip in samples) {
            assertEquals(
                "API 32 vs API 33 mismatch for $ip",
                modern.routesToTun(ip),
                legacy.routesToTun(ip),
            )
        }
    }

    private fun bytesToUnsignedBigInt(bytes: ByteArray): BigInteger = BigInteger(1, bytes)
}
