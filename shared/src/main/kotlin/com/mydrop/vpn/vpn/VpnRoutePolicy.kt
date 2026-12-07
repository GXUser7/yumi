package com.mydrop.vpn.vpn

import com.mydrop.vpn.core.xray.XrayConfigFactory
import java.math.BigInteger

/**
 * Pure-JVM route planner for Android's `VpnService.Builder`.
 *
 * Computes the exact include/exclude prefixes for both Android 13+ (API 33+, where
 * `VpnService.Builder.excludeRoute(IpPrefix)` installs `RTN_THROW` rules directly) and
 * Android 8–12 (API 26–32, including most Android TV devices, where `excludeRoute` does not
 * exist and the exact disjoint complement CIDRs must be installed with `addRoute`).
 *
 * Key invariants:
 * - **Always-on Lockdown / `bypassLan = false`**: captures `0.0.0.0/0` and `::/0` with zero
 *   exclusions, matching [LockdownBypassPolicy] so Android Always-on Lockdown never breaks or
 *   leaks traffic.
 * - **TUN subnet preservation**: `172.19.0.0/30` (holding `TUN_DNS_V4 = 172.19.0.2`) lies inside
 *   `172.16.0.0/12`, and `fdfe:dcba:9876::/126` lies inside `fc00::/7`. Both MUST remain routed
 *   into the TUN so application DNS queries reach Xray and TUN broadcast packets never bounce
 *   through the LAN bypass.
 * - **Unconditional public IPv6 capture**: this policy never takes `enableIpv6` as an input.
 *   Every global/public IPv6 range (including `2000::/3` and `::ffff:0:0/96`) stays routed into
 *   TUN even when `enableIpv6 = false`, so Xray's `tun-in -> ::/0 -> block` rule drops it instead
 *   of letting Android leak IPv6 over the physical interface.
 * - **Loopback safety**: `127.0.0.0/8` and `::1/128` are never excluded here (and no generated
 *   complement prefix ever has a loopback network address, which AOSP `VpnService.Builder.check`
 *   would reject with `IllegalArgumentException`).
 */
object VpnRoutePolicy {

    /**
     * Minimum Android SDK exposing `VpnService.Builder.excludeRoute(IpPrefix)` and the public
     * `IpPrefix(InetAddress, int)` constructor (`Build.VERSION_CODES.TIRAMISU`).
     */
    const val EXCLUDE_ROUTE_MIN_SDK = 33

    enum class Family(val bits: Int) {
        IPv4(32),
        IPv6(128),
    }

    data class RoutePrefix(
        val address: String,
        val prefixLength: Int,
        val family: Family,
    ) {
        val cidr: String get() = "$address/$prefixLength"
    }

    data class Plan(
        val includeRoutes: List<RoutePrefix>,
        val excludeRoutes: List<RoutePrefix>,
    ) {
        /**
         * Evaluates Linux/Android longest-prefix-match routing for literal [ip] against this plan.
         *
         * Returns `true` when [ip] enters the TUN (`RTN_UNICAST`), or `false` when it bypasses the
         * TUN (`RTN_THROW` on API 33+, or no matching route on API 26–32).
         */
        fun routesToTun(ip: String): Boolean {
            val trimmed = ip.trim()
            return if (':' in trimmed) {
                val target = bytes16ToBigInt(parseIpv6Bytes(trimmed))
                var bestInclude = -1
                for (route in includeRoutes) {
                    if (route.family != Family.IPv6) continue
                    val cidr = CidrV6.fromRoute(route)
                    if (cidr.contains(target) && cidr.prefixLength > bestInclude) {
                        bestInclude = cidr.prefixLength
                    }
                }
                var bestExclude = -1
                for (route in excludeRoutes) {
                    if (route.family != Family.IPv6) continue
                    val cidr = CidrV6.fromRoute(route)
                    if (cidr.contains(target) && cidr.prefixLength > bestExclude) {
                        bestExclude = cidr.prefixLength
                    }
                }
                bestInclude > bestExclude
            } else {
                val target = parseIpv4ToLong(trimmed)
                var bestInclude = -1
                for (route in includeRoutes) {
                    if (route.family != Family.IPv4) continue
                    val cidr = CidrV4.fromRoute(route)
                    if (cidr.contains(target) && cidr.prefixLength > bestInclude) {
                        bestInclude = cidr.prefixLength
                    }
                }
                var bestExclude = -1
                for (route in excludeRoutes) {
                    if (route.family != Family.IPv4) continue
                    val cidr = CidrV4.fromRoute(route)
                    if (cidr.contains(target) && cidr.prefixLength > bestExclude) {
                        bestExclude = cidr.prefixLength
                    }
                }
                bestInclude > bestExclude
            }
        }
    }

    /**
     * IPv4 subnets excluded from TUN when `bypassLan && !lockdownEnabled`.
     *
     * Includes RFC 1918 private LANs, RFC 3927 link-local, RFC 6598 CGNAT (Tailscale),
     * `26.0.0.0/8` (Radmin VPN virtual LAN), multicast (`224.0.0.0/4`, needed for mDNS/SSDP),
     * and limited broadcast (`255.255.255.255/32`, needed for WoL and LAN discovery beacons).
     */
    internal val EXCLUDED_V4_CIDRS: List<String> = listOf(
        "10.0.0.0/8",
        "26.0.0.0/8",
        "100.64.0.0/10",
        "169.254.0.0/16",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "224.0.0.0/4",
        "255.255.255.255/32",
    )

    /**
     * IPv6 subnets excluded from TUN when `bypassLan && !lockdownEnabled`.
     *
     * Only local/multicast prefixes are excluded (`fc00::/7` ULA, `fe80::/10` link-local,
     * `ff00::/8` multicast). Every public/global IPv6 prefix remains routed into TUN.
     */
    internal val EXCLUDED_V6_CIDRS: List<String> = listOf(
        "fc00::/7",
        "fe80::/10",
        "ff00::/8",
    )

    private const val IPV4_ALL_ONES: Long = 0xFFFF_FFFFL
    private val IPV6_ALL_ONES: BigInteger = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)

    private val FULL_V4 = CidrV4(0L, 0)
    private val FULL_V6 = CidrV6(BigInteger.ZERO, 0)

    private val TUN_V4 = CidrV4.of(XrayConfigFactory.TUN_ADDRESS_V4, XrayConfigFactory.TUN_PREFIX_V4)
    private val TUN_V6 = CidrV6.of(XrayConfigFactory.TUN_ADDRESS_V6, XrayConfigFactory.TUN_PREFIX_V6)

    private val EXCLUDED_V4: List<CidrV4> = EXCLUDED_V4_CIDRS.map(CidrV4::parse).sorted()
    private val EXCLUDED_V6: List<CidrV6> = EXCLUDED_V6_CIDRS.map(CidrV6::parse).sorted()

    private val FULL_CAPTURE_PLAN: Plan by lazy {
        Plan(
            includeRoutes = listOf(
                FULL_V4.toRoutePrefix(),
                FULL_V6.toRoutePrefix(),
            ),
            excludeRoutes = emptyList(),
        )
    }

    /**
     * Android 13+ plan using `excludeRoute`.
     *
     * Per AOSP `VpnService.java`, longest-prefix matching lets the more specific `172.19.0.0/30`
     * and `fdfe:dcba:9876::/126` `RTN_UNICAST` routes override `excludeRoute(172.16.0.0/12)` and
     * `excludeRoute(fc00::/7)` (`RTN_THROW`).
     */
    private val BYPASS_LAN_API33_PLAN: Plan by lazy {
        Plan(
            includeRoutes = listOf(
                FULL_V4.toRoutePrefix(),
                TUN_V4.toRoutePrefix(),
                FULL_V6.toRoutePrefix(),
                TUN_V6.toRoutePrefix(),
            ),
            excludeRoutes = EXCLUDED_V4.map(CidrV4::toRoutePrefix) +
                EXCLUDED_V6.map(CidrV6::toRoutePrefix),
        )
    }

    /**
     * Android 8–12 plan using exact disjoint complement CIDRs (`0.0.0.0/0 \ (excludedV4 \ {TUN_V4})`
     * and `::/0 \ (excludedV6 \ {TUN_V6})`) because `VpnService.Builder.excludeRoute` was not
     * introduced until API 33.
     */
    private val BYPASS_LAN_LEGACY_PLAN: Plan by lazy {
        val v4Routes = computeComplementV4(EXCLUDED_V4, listOf(TUN_V4))
            .map(CidrV4::toRoutePrefix)
        val v6Routes = computeComplementV6(EXCLUDED_V6, listOf(TUN_V6))
            .map(CidrV6::toRoutePrefix)
        Plan(
            includeRoutes = v4Routes + v6Routes,
            excludeRoutes = emptyList(),
        )
    }

    fun build(
        bypassLan: Boolean,
        lockdownEnabled: Boolean,
        sdkInt: Int,
    ): Plan = when {
        !bypassLan || lockdownEnabled -> FULL_CAPTURE_PLAN
        sdkInt >= EXCLUDE_ROUTE_MIN_SDK -> BYPASS_LAN_API33_PLAN
        else -> BYPASS_LAN_LEGACY_PLAN
    }

    // --------------------------------------------------------- IPv4 bit-level math (unsigned 32-bit)

    private data class CidrV4(
        val network: Long,
        val prefixLength: Int,
    ) : Comparable<CidrV4> {
        val size: Long get() = 1L shl (32 - prefixLength)
        val end: Long get() = network + size - 1L

        fun contains(ip: Long): Boolean = ip in network..end

        fun overlaps(other: CidrV4): Boolean = network <= other.end && other.network <= end

        fun covers(other: CidrV4): Boolean =
            prefixLength <= other.prefixLength && network <= other.network && other.end <= end

        fun toRoutePrefix(): RoutePrefix = RoutePrefix(
            address = formatIpv4(network),
            prefixLength = prefixLength,
            family = Family.IPv4,
        )

        override fun compareTo(other: CidrV4): Int {
            val cmp = network.compareTo(other.network)
            return if (cmp != 0) cmp else prefixLength.compareTo(other.prefixLength)
        }

        companion object {
            fun mask(prefixLength: Int): Long =
                if (prefixLength == 0) 0L else (IPV4_ALL_ONES shl (32 - prefixLength)) and IPV4_ALL_ONES

            fun of(address: String, prefixLength: Int): CidrV4 {
                require(prefixLength in 0..32) { "Invalid IPv4 prefix length: $prefixLength" }
                val raw = parseIpv4ToLong(address)
                return CidrV4(raw and mask(prefixLength), prefixLength)
            }

            fun parse(cidr: String): CidrV4 {
                val slash = cidr.indexOf('/')
                require(slash > 0) { "Invalid IPv4 CIDR: $cidr" }
                return of(cidr.substring(0, slash), cidr.substring(slash + 1).toInt())
            }

            fun fromRoute(route: RoutePrefix): CidrV4 = of(route.address, route.prefixLength)
        }
    }

    private fun subtractV4(current: CidrV4, exclude: CidrV4): List<CidrV4> {
        if (!current.overlaps(exclude)) return listOf(current)
        if (exclude.covers(current)) return emptyList()
        val nextPrefix = current.prefixLength + 1
        val half = 1L shl (32 - nextPrefix)
        val left = CidrV4(current.network, nextPrefix)
        val right = CidrV4(current.network + half, nextPrefix)
        return subtractV4(left, exclude) + subtractV4(right, exclude)
    }

    private fun computeComplementV4(
        excludes: List<CidrV4>,
        reIncludes: List<CidrV4>,
    ): List<CidrV4> {
        var remaining = listOf(FULL_V4)
        for (exclude in excludes) {
            remaining = remaining.flatMap { subtractV4(it, exclude) }
        }
        // Strip any overlap before re-adding keep-in-TUN subnets so disjointness always holds.
        for (keep in reIncludes) {
            remaining = remaining.flatMap { subtractV4(it, keep) }
        }
        val combined = (remaining + reIncludes).sorted()
        return coalesceV4(combined)
    }

    private fun coalesceV4(sorted: List<CidrV4>): List<CidrV4> {
        val stack = ArrayList<CidrV4>(sorted.size)
        for (entry in sorted) {
            var cur = entry
            while (stack.isNotEmpty()) {
                val prev = stack.last()
                if (prev.prefixLength == cur.prefixLength && prev.prefixLength > 0) {
                    val step = 1L shl (32 - prev.prefixLength)
                    val isAlignedLeft = (prev.network and step) == 0L
                    if (isAlignedLeft && cur.network == prev.network + step) {
                        stack.removeAt(stack.lastIndex)
                        cur = CidrV4(prev.network, prev.prefixLength - 1)
                        continue
                    }
                }
                break
            }
            stack.add(cur)
        }
        return stack
    }

    // --------------------------------------------------------- IPv6 bit-level math (unsigned 128-bit)

    private data class CidrV6(
        val network: BigInteger,
        val prefixLength: Int,
    ) : Comparable<CidrV6> {
        val size: BigInteger get() = BigInteger.ONE.shiftLeft(128 - prefixLength)
        val end: BigInteger get() = network.add(size).subtract(BigInteger.ONE)

        fun contains(ip: BigInteger): Boolean = ip >= network && ip <= end

        fun overlaps(other: CidrV6): Boolean = network <= other.end && other.network <= end

        fun covers(other: CidrV6): Boolean =
            prefixLength <= other.prefixLength && network <= other.network && other.end <= end

        fun toRoutePrefix(): RoutePrefix = RoutePrefix(
            address = formatIpv6Canonical(bigIntToBytes16(network)),
            prefixLength = prefixLength,
            family = Family.IPv6,
        )

        override fun compareTo(other: CidrV6): Int {
            val cmp = network.compareTo(other.network)
            return if (cmp != 0) cmp else prefixLength.compareTo(other.prefixLength)
        }

        companion object {
            fun mask(prefixLength: Int): BigInteger =
                if (prefixLength == 0) {
                    BigInteger.ZERO
                } else {
                    IPV6_ALL_ONES.shiftLeft(128 - prefixLength).and(IPV6_ALL_ONES)
                }

            fun of(address: String, prefixLength: Int): CidrV6 {
                require(prefixLength in 0..128) { "Invalid IPv6 prefix length: $prefixLength" }
                val raw = bytes16ToBigInt(parseIpv6Bytes(address))
                return CidrV6(raw.and(mask(prefixLength)), prefixLength)
            }

            fun parse(cidr: String): CidrV6 {
                val slash = cidr.indexOf('/')
                require(slash > 0) { "Invalid IPv6 CIDR: $cidr" }
                return of(cidr.substring(0, slash), cidr.substring(slash + 1).toInt())
            }

            fun fromRoute(route: RoutePrefix): CidrV6 = of(route.address, route.prefixLength)
        }
    }

    private fun subtractV6(current: CidrV6, exclude: CidrV6): List<CidrV6> {
        if (!current.overlaps(exclude)) return listOf(current)
        if (exclude.covers(current)) return emptyList()
        val nextPrefix = current.prefixLength + 1
        val half = BigInteger.ONE.shiftLeft(128 - nextPrefix)
        val left = CidrV6(current.network, nextPrefix)
        val right = CidrV6(current.network.add(half), nextPrefix)
        return subtractV6(left, exclude) + subtractV6(right, exclude)
    }

    private fun computeComplementV6(
        excludes: List<CidrV6>,
        reIncludes: List<CidrV6>,
    ): List<CidrV6> {
        var remaining = listOf(FULL_V6)
        for (exclude in excludes) {
            remaining = remaining.flatMap { subtractV6(it, exclude) }
        }
        for (keep in reIncludes) {
            remaining = remaining.flatMap { subtractV6(it, keep) }
        }
        val combined = (remaining + reIncludes).sorted()
        return coalesceV6(combined)
    }

    private fun coalesceV6(sorted: List<CidrV6>): List<CidrV6> {
        val stack = ArrayList<CidrV6>(sorted.size)
        for (entry in sorted) {
            var cur = entry
            while (stack.isNotEmpty()) {
                val prev = stack.last()
                if (prev.prefixLength == cur.prefixLength && prev.prefixLength > 0) {
                    val bitIndex = 128 - prev.prefixLength
                    if (!prev.network.testBit(bitIndex) && cur.network == prev.network.setBit(bitIndex)) {
                        stack.removeAt(stack.lastIndex)
                        cur = CidrV6(prev.network, prev.prefixLength - 1)
                        continue
                    }
                }
                break
            }
            stack.add(cur)
        }
        return stack
    }

    // --------------------------------------------------------- Literal parsing & formatting

    private fun parseIpv4ToLong(raw: String): Long {
        val parts = raw.trim().split('.')
        require(parts.size == 4) { "Invalid IPv4 literal: $raw" }
        var acc = 0L
        for (part in parts) {
            require(part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' }) {
                "Invalid IPv4 octet '$part' in $raw"
            }
            val octet = part.toInt()
            require(octet in 0..255) { "IPv4 octet out of range in $raw" }
            acc = (acc shl 8) or octet.toLong()
        }
        return acc
    }

    private fun formatIpv4(value: Long): String =
        "${(value ushr 24) and 0xFF}.${(value ushr 16) and 0xFF}.${(value ushr 8) and 0xFF}.${value and 0xFF}"

    /**
     * Parses an IPv6 literal (including `::` compression and IPv4-mapped tails like
     * `::ffff:8.8.8.8`) strictly as 16 bytes without collapsing IPv4-mapped addresses into IPv4
     * the way `InetAddress.getByName` does on the JVM.
     */
    internal fun parseIpv6Bytes(raw: String): ByteArray {
        val literal = raw.trim()
        require(literal.isNotEmpty() && '%' !in literal) { "Invalid IPv6 literal: $raw" }
        val halves = literal.split("::")
        require(halves.size in 1..2) { "Invalid IPv6 literal (multiple '::'): $raw" }

        val left = parseIpv6Hextets(halves[0], allowIpv4Tail = halves.size == 1, raw = raw)
        val hextets = if (halves.size == 1) {
            require(left.size == 8) { "Invalid IPv6 literal (expected 8 hextets): $raw" }
            left
        } else {
            val right = parseIpv6Hextets(halves[1], allowIpv4Tail = true, raw = raw)
            val missing = 8 - left.size - right.size
            require(missing >= 1) { "Invalid IPv6 literal (too many hextets): $raw" }
            buildList(8) {
                addAll(left)
                repeat(missing) { add(0) }
                addAll(right)
            }
        }

        val bytes = ByteArray(16)
        for (i in 0 until 8) {
            bytes[i * 2] = ((hextets[i] ushr 8) and 0xFF).toByte()
            bytes[i * 2 + 1] = (hextets[i] and 0xFF).toByte()
        }
        return bytes
    }

    private fun parseIpv6Hextets(
        part: String,
        allowIpv4Tail: Boolean,
        raw: String,
    ): List<Int> {
        if (part.isEmpty()) return emptyList()
        val segments = part.split(':')
        val out = ArrayList<Int>(segments.size + 1)
        for ((index, seg) in segments.withIndex()) {
            require(seg.isNotEmpty()) { "Empty hextet in IPv6 literal: $raw" }
            if ('.' in seg) {
                require(allowIpv4Tail && index == segments.lastIndex) {
                    "Unexpected IPv4 tail in IPv6 literal: $raw"
                }
                val v4 = parseIpv4ToLong(seg)
                out.add(((v4 ushr 16) and 0xFFFFL).toInt())
                out.add((v4 and 0xFFFFL).toInt())
            } else {
                require(seg.length <= 4) { "Invalid IPv6 hextet '$seg' in $raw" }
                val value = seg.toIntOrNull(16)
                    ?: throw IllegalArgumentException("Invalid IPv6 hextet '$seg' in $raw")
                require(value in 0..0xFFFF) { "IPv6 hextet out of range in $raw" }
                out.add(value)
            }
        }
        return out
    }

    private fun bytes16ToBigInt(bytes: ByteArray): BigInteger = BigInteger(1, bytes)

    private fun bigIntToBytes16(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(16)
        // BigInteger.toByteArray() may prepend a sign byte (length 17) or omit leading zeros.
        val srcStart = (raw.size - 16).coerceAtLeast(0)
        val copyLen = (raw.size - srcStart).coerceAtMost(16)
        System.arraycopy(raw, srcStart, out, 16 - copyLen, copyLen)
        return out
    }

    /** RFC 5952 canonical IPv6 compression so JVM tests and Android emit identical CIDR strings. */
    private fun formatIpv6Canonical(bytes: ByteArray): String {
        val hextets = IntArray(8) { i ->
            ((bytes[i * 2].toInt() and 0xFF) shl 8) or (bytes[i * 2 + 1].toInt() and 0xFF)
        }
        var bestStart = -1
        var bestLen = 0
        var curStart = -1
        var curLen = 0
        for (i in 0 until 8) {
            if (hextets[i] == 0) {
                if (curStart < 0) curStart = i
                curLen++
                if (curLen > bestLen) {
                    bestStart = curStart
                    bestLen = curLen
                }
            } else {
                curStart = -1
                curLen = 0
            }
        }
        if (bestLen < 2) {
            return hextets.joinToString(":") { it.toString(16) }
        }
        val sb = StringBuilder()
        var i = 0
        while (i < 8) {
            if (i == bestStart) {
                sb.append("::")
                i += bestLen
                continue
            }
            if (i > 0 && i != bestStart + bestLen) {
                sb.append(':')
            }
            sb.append(hextets[i].toString(16))
            i++
        }
        return sb.toString()
    }
}
