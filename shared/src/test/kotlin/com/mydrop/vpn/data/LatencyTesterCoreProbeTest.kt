package com.mydrop.vpn.data

import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.FragmentMode
import com.mydrop.vpn.core.model.FragmentScope
import com.mydrop.vpn.core.model.NodeGroup
import com.mydrop.vpn.core.model.PingMode
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.TlsOptions
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LatencyTesterCoreProbeTest {

    private fun vlessNode(
        id: String,
        server: String = "127.0.0.1",
        port: Int = 443,
        tls: TlsOptions? = TlsOptions(enabled = true, serverName = server),
    ) = ProxyNode(
        id = id,
        name = id,
        server = server,
        port = port,
        settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-555555555555"),
        tls = tls,
    )

    private fun hy2Node(id: String, server: String = "hy.example.com", port: Int = 33443) = ProxyNode(
        id = id,
        name = id,
        server = server,
        port = port,
        settings = ProxySettings.Hysteria2(
            password = "pw-$id",
            obfsType = "salamander",
            obfsPassword = "obfs",
        ),
        tls = TlsOptions(enabled = true, serverName = server),
    )

    private fun wireGuardNode(id: String, server: String = "198.51.100.10", port: Int = 51820) = ProxyNode(
        id = id,
        name = id,
        server = server,
        port = port,
        settings = ProxySettings.WireGuard(
            privateKey = "priv",
            peerPublicKey = "pub",
        ),
    )

    @Test
    fun `url test routes all nodes and groups through core prober, streams results, and preserves order`() = runBlocking {
        val m1 = vlessNode("m1")
        val m2 = vlessNode("m2")
        val groupNode = m1.copy(
            id = "grp",
            name = "Group",
            group = NodeGroup(members = listOf(m1, m2), strategy = NodeGroup.STRATEGY_COST, maxDelayMillis = 2_000),
        )
        val plain = hy2Node("hy1")

        val seenConcurrencies = CopyOnWriteArrayList<Int>()
        val seenBatches = CopyOnWriteArrayList<Set<String>>()
        val streamedIds = CopyOnWriteArrayList<String>()
        var tunnelUp = false

        val prober = CoreProber { nodes, _, _, concurrency, onResult ->
            seenConcurrencies.add(concurrency)
            val ids = nodes.map { it.id }.toSet()
            seenBatches.add(ids)
            if ("hy1" in ids) onResult("hy1", 42)
            if ("m1" in ids || "m2" in ids) {
                delay(20)
                if ("m1" in ids) onResult("m1", null)
                if ("m2" in ids) onResult("m2", 85)
            }
        }

        val tester = LatencyTester(
            settingsProvider = { AppSettings(pingMode = PingMode.UrlTest, resolveServerAddress = false) },
            coreProber = prober,
            isTunnelRunning = { tunnelUp },
        )

        val results = tester.measureAll(listOf(groupNode, plain), PingMode.UrlTest) {
            streamedIds.add(it.nodeId)
        }

        assertEquals(setOf("m1", "m2", "hy1"), seenBatches[0])
        assertEquals(listOf("grp", "hy1"), results.map { it.nodeId })
        assertEquals(85, results[0].millis)
        assertFalse(results[0].failed)
        assertEquals(42, results[1].millis)
        assertFalse(results[1].failed)
        assertEquals(listOf("hy1", "grp"), streamedIds)
        assertEquals(listOf(48), seenConcurrencies.toList())

        tunnelUp = true
        val single = tester.measure(plain, PingMode.UrlTest)
        assertEquals(setOf("hy1"), seenBatches[1])
        assertEquals(42, single.millis)
        assertEquals(listOf(48, 24), seenConcurrencies.toList())
    }

    @Test
    fun `tcp and tls modes auto-upgrade hysteria2, wireguard, and fragmented tls to core prober`() = runBlocking {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { tcpSocket ->
            val plainTcp = vlessNode("plain-tcp", server = "127.0.0.1", port = tcpSocket.localPort, tls = null)
            val vlessTls = vlessNode("vless-tls", server = "127.0.0.1", port = tcpSocket.localPort)
            val hy2 = hy2Node("hy2")
            val wg = wireGuardNode("wg")

            val probedInTcp = CopyOnWriteArrayList<String>()
            val prober = CoreProber { nodes, _, _, _, onResult ->
                nodes.forEach {
                    probedInTcp.add(it.id)
                    onResult(it.id, 55)
                }
            }

            val tester = LatencyTester(
                settingsProvider = {
                    AppSettings(
                        pingMode = PingMode.Tcp,
                        fragmentMode = FragmentMode.TcpSegments,
                        fragmentScope = FragmentScope.TlsAndReality,
                        resolveServerAddress = false,
                    )
                },
                coreProber = prober,
            )

            val tcpResults = tester.measureAll(listOf(plainTcp, hy2, wg, vlessTls), PingMode.Tcp)
            assertEquals(listOf("plain-tcp", "hy2", "wg", "vless-tls"), tcpResults.map { it.nodeId })
            assertFalse(tcpResults[0].failed)
            assertEquals(setOf("hy2", "wg"), probedInTcp.toSet())

            probedInTcp.clear()
            val tlsResults = tester.measureAll(listOf(plainTcp, hy2, wg, vlessTls), PingMode.Tls)
            assertEquals(listOf("plain-tcp", "hy2", "wg", "vless-tls"), tlsResults.map { it.nodeId })
            assertEquals(setOf("hy2", "wg", "vless-tls"), probedInTcp.toSet())
        }
    }

    @Test
    fun `doh resolution applies before both core prober and raw socket probes when enabled`() = runBlocking {
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { tcpSocket ->
            val resolvedServers = CopyOnWriteArrayList<String>()
            val resolveHook: (ProxyNode, String) -> ProxyNode = { node, _ ->
                resolvedServers.add(node.id)
                node.copy(
                    server = "127.0.0.1",
                    tls = node.tls?.copy(serverName = node.server),
                )
            }

            val domainTcp = vlessNode(
                id = "domain-tcp",
                server = "blocked-domain.example",
                port = tcpSocket.localPort,
                tls = null,
            )
            val domainHy2 = hy2Node("domain-hy2", server = "hy-domain.example", port = 33443)

            val coreResolvedIps = ConcurrentHashMap<String, String>()
            val prober = CoreProber { nodes, _, _, _, onResult ->
                nodes.forEach {
                    coreResolvedIps[it.id] = it.server
                    onResult(it.id, 33)
                }
            }

            var dohEnabled = true
            val tester = LatencyTester(
                settingsProvider = {
                    AppSettings(
                        pingMode = PingMode.Tcp,
                        resolveServerAddress = dohEnabled,
                    )
                },
                coreProber = prober,
                resolveNode = resolveHook,
            )

            val results = tester.measureAll(listOf(domainTcp, domainHy2), PingMode.Tcp)
            assertFalse(results[0].failed)
            assertFalse(results[1].failed)
            assertEquals("127.0.0.1", coreResolvedIps["domain-hy2"])
            assertEquals(setOf("domain-tcp", "domain-hy2"), resolvedServers.toSet())

            resolvedServers.clear()
            coreResolvedIps.clear()
            dohEnabled = false
            tester.measureAll(listOf(domainHy2), PingMode.Tcp)
            assertTrue(resolvedServers.isEmpty())
            assertEquals("hy-domain.example", coreResolvedIps["domain-hy2"])
        }
    }

    @Test
    fun `measureAll cancels promptly under withTimeoutOrNull even when DoH stalls`() = runBlocking {
        val nodes = (0 until 200).map { i ->
            vlessNode(id = "n-$i", server = "stalled-$i.example.com")
        }
        val probeInvocations = AtomicInteger(0)
        val tester = LatencyTester(
            settingsProvider = { AppSettings(pingMode = PingMode.UrlTest, resolveServerAddress = true) },
            coreProber = CoreProber { _, _, _, _, _ -> probeInvocations.incrementAndGet() },
            resolveNode = { node, _ ->
                Thread.sleep(10_000L)
                node
            },
            dohBatchBudgetMillis = 5_000L,
        )

        val started = System.nanoTime()
        val timedOut = withTimeoutOrNull(250L) {
            tester.measureAll(nodes, PingMode.UrlTest)
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L

        assertNull(timedOut)
        assertTrue("measureAll stalled past cancellation window: ${elapsedMs}ms", elapsedMs < 1_000L)
        assertEquals(0, probeInvocations.get())
    }

    @Test
    fun `measureAll cancels cleanly when CoreProber stalls and preserves partial plain and group results`() = runBlocking {
        val plainFast = (0 until 10).map { i -> vlessNode(id = "fast-$i") }
        val plainSlow = (0 until 10).map { i -> vlessNode(id = "slow-$i") }
        val gm1 = vlessNode("gm1")
        val gm2 = vlessNode("gm2")
        val gm3 = vlessNode("gm3")
        val groupNode = gm1.copy(
            id = "grp-partial",
            name = "Partial Group",
            group = NodeGroup(members = listOf(gm1, gm2, gm3), strategy = NodeGroup.STRATEGY_COST, maxDelayMillis = 2_000),
        )

        val streamed = ConcurrentHashMap<String, Pair<Int, Boolean>>()
        val tester = LatencyTester(
            settingsProvider = { AppSettings(pingMode = PingMode.UrlTest, resolveServerAddress = false) },
            coreProber = CoreProber { _, _, _, _, onResult ->
                plainFast.forEachIndexed { idx, node -> onResult(node.id, 20 + idx) }
                onResult("gm1", null)
                onResult("gm2", 47)
                // Simulate remaining servers stalling until sweep budget cancels.
                awaitCancellation()
            },
        )

        val started = System.nanoTime()
        val timedOut = withTimeoutOrNull(250L) {
            tester.measureAll(plainFast + groupNode + plainSlow, PingMode.UrlTest) { result ->
                streamed[result.nodeId] = result.millis to result.failed
            }
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L

        assertNull(timedOut)
        assertTrue("Cancellation took too long: ${elapsedMs}ms", elapsedMs < 1_000L)
        assertEquals(11, streamed.size)
        plainFast.forEachIndexed { idx, node ->
            assertEquals((20 + idx) to false, streamed[node.id])
        }
        assertEquals(47 to false, streamed["grp-partial"])
        plainSlow.forEach { node ->
            assertFalse("Unprobed node ${node.id} must not be marked failed on cancellation", streamed.containsKey(node.id))
        }
    }

    @Test
    fun `measureAll handles 500-node sweep preserving order, streaming every result once, and passing 48 concurrency`() = runBlocking {
        val nodes = (0 until 500).map { i -> vlessNode(id = "srv-$i", server = "198.51.100.${(i % 250) + 1}") }
        val seenConcurrency = AtomicInteger(0)
        val streamCounts = ConcurrentHashMap<String, AtomicInteger>()

        val prober = CoreProber { batch, _, _, concurrency, onResult ->
            seenConcurrency.set(concurrency)
            // Stream results out-of-order from multiple threads as Go workers do.
            val threads = batch.chunked(50).map { chunk ->
                Thread {
                    for (node in chunk.reversed()) {
                        val idx = node.id.removePrefix("srv-").toInt()
                        onResult(node.id, if (idx % 10 == 0) null else 10 + (idx % 150))
                    }
                }.apply { start() }
            }
            threads.forEach { it.join(5_000) }
        }

        val tester = LatencyTester(
            settingsProvider = { AppSettings(pingMode = PingMode.UrlTest, resolveServerAddress = false) },
            coreProber = prober,
            isTunnelRunning = { false },
        )

        val results = tester.measureAll(nodes, PingMode.UrlTest) { lr ->
            streamCounts.computeIfAbsent(lr.nodeId) { AtomicInteger(0) }.incrementAndGet()
        }

        assertEquals(48, seenConcurrency.get())
        assertEquals(500, results.size)
        assertEquals(500, streamCounts.size)
        assertTrue(streamCounts.values.all { it.get() == 1 })
        results.forEachIndexed { idx, lr ->
            assertEquals("srv-$idx", lr.nodeId)
            if (idx % 10 == 0) {
                assertTrue(lr.failed)
                assertEquals(0, lr.millis)
            } else {
                assertFalse(lr.failed)
                assertEquals(10 + (idx % 150), lr.millis)
            }
        }
    }

    @Test
    fun `measureAll falls back to unresolved hostnames when DoH batch budget expires`() = runBlocking {
        val fast = vlessNode(id = "fast", server = "fast.example.com")
        val slow = vlessNode(id = "slow", server = "slow.example.com")
        val probedServers = ConcurrentHashMap<String, String>()

        val tester = LatencyTester(
            settingsProvider = { AppSettings(pingMode = PingMode.UrlTest, resolveServerAddress = true) },
            coreProber = CoreProber { nodes, _, _, _, onResult ->
                nodes.forEach {
                    probedServers[it.id] = it.server
                    onResult(it.id, 30)
                }
            },
            resolveNode = { node, _ ->
                if (node.id == "fast") {
                    node.copy(server = "203.0.113.7")
                } else {
                    Thread.sleep(10_000L)
                    node.copy(server = "203.0.113.8")
                }
            },
            dohBatchBudgetMillis = 150L,
        )

        val started = System.nanoTime()
        val results = tester.measureAll(listOf(fast, slow), PingMode.UrlTest)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L

        assertTrue("DoH budget fallback took too long: ${elapsedMs}ms", elapsedMs < 1_000L)
        assertEquals(2, results.size)
        assertFalse(results[0].failed)
        assertFalse(results[1].failed)
        assertEquals("203.0.113.7", probedServers["fast"])
        assertEquals("slow.example.com", probedServers["slow"])
    }

    @Test
    fun `buildProbeConfig emits compact valid JSON for 500 nodes`() {
        val nodes = (0 until 500).map { i ->
            vlessNode(id = "n-$i", server = "198.51.100.${(i % 250) + 1}")
        }
        val raw = com.mydrop.vpn.core.xray.XrayConfigFactory.buildProbeConfig(nodes, AppSettings())
        assertFalse("Probe config must be compact (no pretty-print newlines)", raw.contains('\n'))
        val parsed = kotlinx.serialization.json.Json.parseToJsonElement(raw) as kotlinx.serialization.json.JsonObject
        val outbounds = parsed["outbounds"] as kotlinx.serialization.json.JsonArray
        assertEquals(501, outbounds.size)
    }
}
