package com.mydrop.vpn.data

import com.mydrop.vpn.core.model.NodeGroup
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.TlsOptions
import com.mydrop.vpn.core.model.TransportOptions
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ServerAddressResolverTest {

    @Before
    fun setUp() {
        ServerAddressResolver.clearCache()
    }

    @After
    fun tearDown() {
        ServerAddressResolver.clearCache()
    }

    @Test
    fun `isValidDohUrl accepts external https and rejects http and forbidden hosts`() {
        assertTrue(ServerAddressResolver.isValidDohUrl("https://1.1.1.1/dns-query"))
        assertTrue(ServerAddressResolver.isValidDohUrl("https://dns.google/dns-query"))
        assertTrue(ServerAddressResolver.isValidDohUrl("https://[2606:4700:4700::1111]/dns-query"))

        assertFalse(ServerAddressResolver.isValidDohUrl(""))
        assertFalse(ServerAddressResolver.isValidDohUrl("http://1.1.1.1/dns-query"))
        assertFalse(ServerAddressResolver.isValidDohUrl("https://localhost/dns-query"))
        assertFalse(ServerAddressResolver.isValidDohUrl("https://127.0.0.1/dns-query"))
        assertFalse(ServerAddressResolver.isValidDohUrl("https://0.0.0.0/dns-query"))
        assertFalse(ServerAddressResolver.isValidDohUrl("https://[::1]/dns-query"))
        assertFalse(ServerAddressResolver.isValidDohUrl("https://fakedns/dns-query"))
    }

    @Test
    fun `wire format question and answer parsing handles compression and rejects loopback or bad ids`() {
        val q = ServerAddressResolver.buildQuestion(0x1234, "vpn.example.com")
        assertEquals(0x12, q[0].toInt() and 0xFF)
        assertEquals(0x34, q[1].toInt() and 0xFF)
        assertEquals(1, q[5].toInt() and 0xFF) // QDCOUNT = 1

        // Valid A record (203.0.113.42, TTL 300) using compression pointer 0xC00C.
        val okResp = dnsResponse(
            id = 0x1234,
            rcode = 0,
            question = q,
            answers = listOf(byteArrayOf(203.toByte(), 0, 113, 42) to 300),
        )
        assertEquals("203.0.113.42" to 300, ServerAddressResolver.parseFirstAddress(okResp, 0x1234))

        // Mismatched ID is rejected.
        assertNull(ServerAddressResolver.parseFirstAddress(okResp, 0x9999))

        // Non-zero RCODE (NXDOMAIN = 3) is rejected.
        val nxdomain = dnsResponse(
            id = 0x1234,
            rcode = 3,
            question = q,
            answers = listOf(byteArrayOf(203.toByte(), 0, 113, 42) to 300),
        )
        assertNull(ServerAddressResolver.parseFirstAddress(nxdomain, 0x1234))

        // Loopback 127.0.0.1 and unspecified 0.0.0.0 are rejected; skips to next public A record if present.
        val onlyLoopback = dnsResponse(
            id = 0x1234,
            rcode = 0,
            question = q,
            answers = listOf(byteArrayOf(127, 0, 0, 1) to 60, byteArrayOf(0, 0, 0, 0) to 60),
        )
        assertNull(ServerAddressResolver.parseFirstAddress(onlyLoopback, 0x1234))

        val loopbackThenReal = dnsResponse(
            id = 0x1234,
            rcode = 0,
            question = q,
            answers = listOf(
                byteArrayOf(127, 0, 0, 1) to 60,
                byteArrayOf(198.toByte(), 51, 100, 77) to 120,
            ),
        )
        assertEquals("198.51.100.77" to 120, ServerAddressResolver.parseFirstAddress(loopbackThenReal, 0x1234))
    }

    @Test
    fun `resolveNode preserves sni, transport hosts, node id and recurses into node groups`() {
        val lookup: (String, String) -> String? = { host, _ ->
            when (host) {
                "edge.example.com" -> "203.0.113.10"
                "relay.example.com" -> "203.0.113.20"
                else -> null
            }
        }

        val wsNode = ProxyNode(
            id = "n-ws",
            name = "WS",
            server = "edge.example.com",
            port = 443,
            settings = ProxySettings.Vless(uuid = "uuid-1"),
            tls = TlsOptions(enabled = true, serverName = null),
            transport = TransportOptions.WebSocket(path = "/ws"),
        )
        val resolvedWs = ServerAddressResolver.resolveNode(wsNode, ServerAddressResolver.DEFAULT_DOH, lookup)
        assertEquals("n-ws", resolvedWs.id)
        assertEquals("203.0.113.10", resolvedWs.server)
        assertEquals("edge.example.com", resolvedWs.tls?.serverName)
        assertEquals("edge.example.com", (resolvedWs.transport as TransportOptions.WebSocket).headers["Host"])

        val grpcNode = ProxyNode(
            id = "n-grpc",
            name = "gRPC",
            server = "relay.example.com",
            port = 443,
            settings = ProxySettings.Vless(uuid = "uuid-2"),
            tls = TlsOptions(enabled = true, serverName = "custom-sni.example.com"),
            transport = TransportOptions.Grpc(serviceName = "svc", authority = ""),
        )
        val resolvedGrpc = ServerAddressResolver.resolveNode(grpcNode, ServerAddressResolver.DEFAULT_DOH, lookup)
        assertEquals("203.0.113.20", resolvedGrpc.server)
        assertEquals("custom-sni.example.com", resolvedGrpc.tls?.serverName)
        assertEquals("relay.example.com", (resolvedGrpc.transport as TransportOptions.Grpc).authority)

        val groupNode = wsNode.copy(
            id = "n-group",
            group = NodeGroup(members = listOf(wsNode, grpcNode)),
        )
        val resolvedGroup = ServerAddressResolver.resolveNode(groupNode, ServerAddressResolver.DEFAULT_DOH, lookup)
        assertEquals("n-group", resolvedGroup.id)
        assertEquals("203.0.113.10", resolvedGroup.server)
        assertEquals(listOf("203.0.113.10", "203.0.113.20"), resolvedGroup.group!!.members.map { it.server })

        val directNode = ProxyNode(
            id = "n-direct",
            name = "Direct",
            server = "edge.example.com",
            port = 0,
            settings = ProxySettings.Direct,
        )
        assertEquals(
            "edge.example.com",
            ServerAddressResolver.resolveNode(directNode, ServerAddressResolver.DEFAULT_DOH, lookup).server,
        )

        val numericNode = wsNode.copy(server = "198.51.100.5")
        assertEquals(
            "198.51.100.5",
            ServerAddressResolver.resolveNode(numericNode, ServerAddressResolver.DEFAULT_DOH, lookup).server,
        )
    }

    @Test
    fun `resolveWithQuery coalesces concurrent in-flight requests for the same hostname into one query`() {
        val queryCount = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val workerCount = 16
        val ready = CountDownLatch(workerCount)
        val results = arrayOfNulls<String>(workerCount)

        val threads = (0 until workerCount).map { idx ->
            thread(isDaemon = true) {
                ready.countDown()
                ready.await(5, TimeUnit.SECONDS)
                results[idx] = ServerAddressResolver.resolveWithQuery(
                    host = "coalesced.example.com",
                    dohUrl = ServerAddressResolver.DEFAULT_DOH,
                    queryFn = { _, _ ->
                        queryCount.incrementAndGet()
                        started.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        ServerAddressResolver.QueryOutcome.Resolved("203.0.113.55", 120)
                    },
                    mainThreadCheck = { false },
                )
            }
        }

        assertTrue(started.await(5, TimeUnit.SECONDS))
        Thread.sleep(60)
        release.countDown()
        threads.forEach { it.join(5_000) }

        assertEquals(1, queryCount.get())
        assertTrue(results.all { it == "203.0.113.55" })
    }

    @Test
    fun `resolveWithQuery caches negative responses and trips endpoint backoff after transport failures`() {
        val clock = AtomicLong(1_000_000L)
        val calls = AtomicInteger(0)

        // 1. Negative TTL cache for NoRecord avoids hammering the DoH server for NXDOMAIN.
        val firstMiss = ServerAddressResolver.resolveWithQuery(
            host = "missing.example.com",
            dohUrl = ServerAddressResolver.DEFAULT_DOH,
            queryFn = { _, _ ->
                calls.incrementAndGet()
                ServerAddressResolver.QueryOutcome.NoRecord
            },
            nowProvider = clock::get,
            mainThreadCheck = { false },
        )
        assertNull(firstMiss)
        assertEquals(1, calls.get())

        clock.addAndGet(10_000L)
        val cachedMiss = ServerAddressResolver.resolveWithQuery(
            host = "missing.example.com",
            dohUrl = ServerAddressResolver.DEFAULT_DOH,
            queryFn = { _, _ ->
                calls.incrementAndGet()
                ServerAddressResolver.QueryOutcome.Resolved("203.0.113.1", 60)
            },
            nowProvider = clock::get,
            mainThreadCheck = { false },
        )
        assertNull(cachedMiss)
        assertEquals(1, calls.get())

        // After negative TTL expires (>30s), resolution retries and succeeds.
        clock.addAndGet(25_000L)
        val afterExpiry = ServerAddressResolver.resolveWithQuery(
            host = "missing.example.com",
            dohUrl = ServerAddressResolver.DEFAULT_DOH,
            queryFn = { _, _ ->
                calls.incrementAndGet()
                ServerAddressResolver.QueryOutcome.Resolved("203.0.113.1", 60)
            },
            nowProvider = clock::get,
            mainThreadCheck = { false },
        )
        assertEquals("203.0.113.1", afterExpiry)
        assertEquals(2, calls.get())

        // 2. Four consecutive transport failures trip endpoint backoff; 5th unique host skips DoH.
        calls.set(0)
        for (i in 1..4) {
            assertNull(
                ServerAddressResolver.resolveWithQuery(
                    host = "dead-$i.example.com",
                    dohUrl = ServerAddressResolver.DEFAULT_DOH,
                    queryFn = { _, _ ->
                        calls.incrementAndGet()
                        ServerAddressResolver.QueryOutcome.TransportFailure
                    },
                    nowProvider = clock::get,
                    mainThreadCheck = { false },
                ),
            )
        }
        assertEquals(4, calls.get())

        assertNull(
            ServerAddressResolver.resolveWithQuery(
                host = "skipped-during-backoff.example.com",
                dohUrl = ServerAddressResolver.DEFAULT_DOH,
                queryFn = { _, _ ->
                    calls.incrementAndGet()
                    ServerAddressResolver.QueryOutcome.Resolved("203.0.113.9", 60)
                },
                nowProvider = clock::get,
                mainThreadCheck = { false },
            ),
        )
        assertEquals("Host must not query DoH while endpoint is in backoff", 4, calls.get())

        // After endpoint backoff expires (>30s), DoH resumes cleanly.
        clock.addAndGet(31_000L)
        val recovered = ServerAddressResolver.resolveWithQuery(
            host = "recovered.example.com",
            dohUrl = ServerAddressResolver.DEFAULT_DOH,
            queryFn = { _, _ ->
                calls.incrementAndGet()
                ServerAddressResolver.QueryOutcome.Resolved("203.0.113.99", 60)
            },
            nowProvider = clock::get,
            mainThreadCheck = { false },
        )
        assertEquals("203.0.113.99", recovered)
        assertEquals(5, calls.get())
    }

    @Test
    fun `resolveNodes deduplicates 500 nodes across shared domains in parallel and preserves sni and ids`() = runBlocking {
        val lookupCounts = ConcurrentHashMap<String, AtomicInteger>()
        val inFlightNow = AtomicInteger(0)
        val peakParallelism = AtomicInteger(0)

        val nodes = (0 until 500).map { i ->
            val domain = when {
                i % 50 == 0 -> "198.51.100.${(i % 200) + 1}"
                else -> "edge-${i % 5}.example.com"
            }
            ProxyNode(
                id = "node-$i",
                name = "Server $i",
                server = domain,
                port = 443 + (i % 10),
                settings = ProxySettings.Vless(uuid = "uuid-$i"),
                tls = TlsOptions(enabled = true, serverName = null),
                transport = TransportOptions.WebSocket(path = "/ws"),
            )
        }

        val resolved = ServerAddressResolver.resolveNodes(
            nodes = nodes,
            dohUrl = ServerAddressResolver.DEFAULT_DOH,
            maxConcurrency = 8,
            budgetMillis = 5_000L,
        ) { host, _ ->
            lookupCounts.computeIfAbsent(host) { AtomicInteger(0) }.incrementAndGet()
            val active = inFlightNow.incrementAndGet()
            peakParallelism.accumulateAndGet(active, ::maxOf)
            Thread.sleep(40)
            inFlightNow.decrementAndGet()
            val idx = host.substringAfter("edge-").substringBefore(".").toInt()
            "203.0.113.${10 + idx}"
        }

        assertEquals(500, resolved.size)
        assertEquals(5, lookupCounts.size)
        assertTrue(lookupCounts.values.all { it.get() == 1 })
        assertTrue("Expected parallel DoH lookups, got peak=$peakParallelism", peakParallelism.get() > 1)

        resolved.forEachIndexed { i, node ->
            assertEquals("node-$i", node.id)
            if (i % 50 == 0) {
                assertEquals("198.51.100.${(i % 200) + 1}", node.server)
            } else {
                val expectedHost = "edge-${i % 5}.example.com"
                assertEquals("203.0.113.${10 + (i % 5)}", node.server)
                assertEquals(expectedHost, node.tls?.serverName)
                assertEquals(expectedHost, (node.transport as TransportOptions.WebSocket).headers["Host"])
            }
        }
    }

    @Test
    fun `resolveNodes cancels promptly under withTimeoutOrNull and applies partial results on budget expiry`() = runBlocking {
        val slowNodes = (0 until 20).map { i ->
            ProxyNode(
                id = "slow-$i",
                name = "Slow $i",
                server = "slow-$i.example.com",
                port = 443,
                settings = ProxySettings.Vless(uuid = "u-$i"),
            )
        }

        val startCancel = System.nanoTime()
        val cancelledResult = withTimeoutOrNull(200L) {
            ServerAddressResolver.resolveNodes(
                nodes = slowNodes,
                dohUrl = ServerAddressResolver.DEFAULT_DOH,
                maxConcurrency = 4,
                budgetMillis = 5_000L,
            ) { _, _ ->
                Thread.sleep(10_000L)
                "203.0.113.1"
            }
        }
        val cancelElapsedMs = (System.nanoTime() - startCancel) / 1_000_000L
        assertNull(cancelledResult)
        assertTrue("Cancellation stalled for ${cancelElapsedMs}ms", cancelElapsedMs < 1_000L)

        // Budget expiry returns fast hosts resolved and falls back to domain names for slow hosts.
        val mixedNodes = listOf(
            ProxyNode(id = "fast", name = "Fast", server = "fast.example.com", port = 443, settings = ProxySettings.Vless("u1")),
            ProxyNode(id = "hung", name = "Hung", server = "hung.example.com", port = 443, settings = ProxySettings.Vless("u2")),
        )
        val startBudget = System.nanoTime()
        val partial = ServerAddressResolver.resolveNodes(
            nodes = mixedNodes,
            dohUrl = ServerAddressResolver.DEFAULT_DOH,
            maxConcurrency = 4,
            budgetMillis = 180L,
        ) { host, _ ->
            if (host == "fast.example.com") {
                "203.0.113.42"
            } else {
                Thread.sleep(10_000L)
                "203.0.113.99"
            }
        }
        val budgetElapsedMs = (System.nanoTime() - startBudget) / 1_000_000L
        assertTrue("Budget fallback stalled for ${budgetElapsedMs}ms", budgetElapsedMs < 1_000L)
        assertEquals("203.0.113.42", partial[0].server)
        assertEquals("hung.example.com", partial[1].server)
    }

    @Test
    fun `malformed hostnames do not trip or reset DoH endpoint backoff`() {
        val clock = AtomicLong(2_000_000L)
        val calls = AtomicInteger(0)
        val malformedHosts = listOf(
            "a..b",
            "...",
            ".leading.example.com",
            "${"a".repeat(64)}.example.com",
            "bad host.example.com",
            "info.\u00e9.example.com",
        )

        // 1. Six malformed hosts via resolve() and resolveWithQuery() send zero queries and never trip backoff.
        for (bad in malformedHosts) {
            assertNull(ServerAddressResolver.resolve(bad, ServerAddressResolver.DEFAULT_DOH))
            assertNull(
                ServerAddressResolver.resolveWithQuery(
                    host = bad,
                    dohUrl = ServerAddressResolver.DEFAULT_DOH,
                    queryFn = { _, _ ->
                        calls.incrementAndGet()
                        ServerAddressResolver.QueryOutcome.Resolved("203.0.113.1", 60)
                    },
                    nowProvider = clock::get,
                    mainThreadCheck = { false },
                ),
            )
        }
        assertEquals("Malformed hosts must never invoke DoH queryFn", 0, calls.get())

        val resolvedAfterMalformed = ServerAddressResolver.resolveWithQuery(
            host = "valid-after-bad.example.com",
            dohUrl = ServerAddressResolver.DEFAULT_DOH,
            queryFn = { _, _ ->
                calls.incrementAndGet()
                ServerAddressResolver.QueryOutcome.Resolved("203.0.113.77", 120)
            },
            nowProvider = clock::get,
            mainThreadCheck = { false },
        )
        assertEquals("203.0.113.77", resolvedAfterMalformed)
        assertEquals(1, calls.get())

        // 2. Malformed hosts (and IllegalArgumentException from queryFn) between real transport failures
        // neither increment the counter prematurely nor reset it back to 0.
        calls.set(0)
        for (i in 1..3) {
            assertNull(
                ServerAddressResolver.resolveWithQuery(
                    host = "fail-$i.example.com",
                    dohUrl = ServerAddressResolver.DEFAULT_DOH,
                    queryFn = { _, _ ->
                        calls.incrementAndGet()
                        ServerAddressResolver.QueryOutcome.TransportFailure
                    },
                    nowProvider = clock::get,
                    mainThreadCheck = { false },
                ),
            )
        }
        assertEquals(3, calls.get())

        for (bad in malformedHosts) {
            assertNull(ServerAddressResolver.resolve(bad, ServerAddressResolver.DEFAULT_DOH))
        }
        assertNull(
            ServerAddressResolver.resolveWithQuery(
                host = "throws-iae.example.com",
                dohUrl = ServerAddressResolver.DEFAULT_DOH,
                queryFn = { _, _ -> throw IllegalArgumentException("bad DNS label") },
                nowProvider = clock::get,
                mainThreadCheck = { false },
            ),
        )

        // Still below threshold (3 < 4), so the 4th real failure DOES invoke queryFn and trips backoff.
        assertNull(
            ServerAddressResolver.resolveWithQuery(
                host = "fail-4.example.com",
                dohUrl = ServerAddressResolver.DEFAULT_DOH,
                queryFn = { _, _ ->
                    calls.incrementAndGet()
                    ServerAddressResolver.QueryOutcome.TransportFailure
                },
                nowProvider = clock::get,
                mainThreadCheck = { false },
            ),
        )
        assertEquals(4, calls.get())

        // Now backoff IS active (proving malformed hosts did not reset the counter from 3 to 0).
        assertNull(
            ServerAddressResolver.resolveWithQuery(
                host = "blocked-by-backoff.example.com",
                dohUrl = ServerAddressResolver.DEFAULT_DOH,
                queryFn = { _, _ ->
                    calls.incrementAndGet()
                    ServerAddressResolver.QueryOutcome.Resolved("203.0.113.88", 60)
                },
                nowProvider = clock::get,
                mainThreadCheck = { false },
            ),
        )
        assertEquals(4, calls.get())
    }

    private fun dnsResponse(
        id: Int,
        rcode: Int,
        question: ByteArray,
        answers: List<Pair<ByteArray, Int>>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((id ushr 8) and 0xFF)
        out.write(id and 0xFF)
        out.write(0x81) // QR=1, RD=1
        out.write(0x80 or (rcode and 0x0F))
        out.write(0x00)
        out.write(0x01) // QDCOUNT = 1
        out.write((answers.size ushr 8) and 0xFF)
        out.write(answers.size and 0xFF) // ANCOUNT
        repeat(4) { out.write(0x00) } // NSCOUNT, ARCOUNT
        out.write(question, 12, question.size - 12)
        for ((ipBytes, ttl) in answers) {
            out.write(0xC0)
            out.write(0x0C) // pointer to question QNAME
            out.write(0x00)
            out.write(0x01) // TYPE = A
            out.write(0x00)
            out.write(0x01) // CLASS = IN
            out.write((ttl ushr 24) and 0xFF)
            out.write((ttl ushr 16) and 0xFF)
            out.write((ttl ushr 8) and 0xFF)
            out.write(ttl and 0xFF)
            out.write(0x00)
            out.write(ipBytes.size)
            out.write(ipBytes)
        }
        return out.toByteArray()
    }
}
