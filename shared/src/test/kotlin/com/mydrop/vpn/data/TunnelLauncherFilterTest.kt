package com.mydrop.vpn.data

import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.CountryFilterMode
import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.LogEntry
import com.mydrop.vpn.core.model.PingMode
import com.mydrop.vpn.core.model.Protocol
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.Subscription
import com.mydrop.vpn.core.model.TrafficStats
import com.mydrop.vpn.core.model.VpnState
import com.mydrop.vpn.core.model.WorldMap
import com.mydrop.vpn.shared.R
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TunnelLauncherFilterTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class TestStrings : Strings() {
        override fun get(id: Int, vararg formatArgs: Any): String = when (id) {
            R.string.error_no_server_selected -> "ERR_NO_SERVER"
            R.string.error_no_filtered_servers -> "ERR_NO_FILTERED_SERVERS"
            R.string.log_autoselect_no_filtered -> "LOG_NO_FILTERED"
            else -> "res#$id(${formatArgs.joinToString(",")})"
        }

        override fun plural(id: Int, count: Int): String = "$count"
    }

    private class RecordingTunnelController(
        var consentIntent: android.content.Intent? = null,
        override val isReal: Boolean = false,
        initialState: VpnState = VpnState.Disconnected,
    ) : TunnelController {
        val mutableState = MutableStateFlow(initialState)
        override val state: StateFlow<VpnState> = mutableState
        override val traffic: StateFlow<TrafficStats> = MutableStateFlow(TrafficStats.Zero)

        val connectedNow = mutableListOf<Pair<ProxyNode, String>>()

        override fun permissionIntent(): android.content.Intent? = consentIntent

        override fun connect(node: ProxyNode, reason: String) {
            connectedNow += node to reason
        }

        override suspend fun connectNow(node: ProxyNode, reason: String) {
            connectedNow += node to reason
        }

        override fun disconnect() = Unit
    }

    private data class Harness(
        val profiles: ProfileRepository,
        val settings: SettingsRepository,
        val tunnel: RecordingTunnelController,
        val logs: LogRepository,
        val diagnostics: DiagnosticLog,
        val launcher: TunnelLauncher,
        val scope: CoroutineScope,
    )

    private fun withHarness(
        latencyTester: LatencyTester = LatencyTester(timeoutProvider = { 500 }),
        sweepBudgetMillis: Long = TunnelLauncher.SWEEP_BUDGET_MILLIS,
        needsConsent: () -> Boolean = { false },
        consentIntent: android.content.Intent? = null,
        isRealTunnel: Boolean = false,
        initialTunnelState: VpnState = VpnState.Disconnected,
        onContinueSweep: ((List<ProxyNode>) -> Unit)? = null,
        clock: () -> Long = System::currentTimeMillis,
        block: suspend (Harness) -> Unit,
    ) {
        val dir = folder.newFolder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val strings = TestStrings()
            val profiles = ProfileRepository(dir, scope)
            val settings = SettingsRepository(dir, scope)
            val tunnel = RecordingTunnelController(
                consentIntent = consentIntent,
                isReal = isRealTunnel,
                initialState = initialTunnelState,
            )
            val diagnostics = DiagnosticLog(
                directory = dir,
                enabled = true,
                name = "yumi-test.log",
                maxBytes = 256 * 1024L,
            )
            val logs = LogRepository(strings, diagnostics)
            val launcher = TunnelLauncher(
                profiles = profiles,
                settings = settings,
                tunnel = tunnel,
                latencyTester = latencyTester,
                logs = logs,
                strings = strings,
                sweepBudgetMillis = sweepBudgetMillis,
                needsConsent = needsConsent,
                onContinueSweep = onContinueSweep,
                clock = clock,
            )
            runBlocking {
                block(Harness(profiles, settings, tunnel, logs, diagnostics, launcher, scope))
            }
        } finally {
            scope.cancel()
        }
    }

    private fun node(
        id: String,
        name: String,
        port: Int = 443,
        settings: ProxySettings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-555555555555"),
        subscriptionId: String? = "sub-1",
    ) = ProxyNode(
        id = id,
        name = name,
        server = "127.0.0.1",
        port = port,
        settings = settings,
        subscriptionId = subscriptionId,
    )

    private fun freshLatency(nodeId: String, millis: Int, failed: Boolean = false) = LatencyResult(
        nodeId = nodeId,
        millis = millis,
        measuredAtEpochMillis = System.currentTimeMillis(),
        failed = failed,
    )

    @Test
    fun `autoSelectFastest with Exclude filter skips excluded EU and RU and picks fastest allowed`() =
        withHarness { h ->
            val eu = node("eu", "${WorldMap.flagOf("EU")} Europe")
            val ru = node("ru", "${WorldMap.flagOf("RU")} Moscow")
            val de = node("de", "${WorldMap.flagOf("DE")} Berlin")
            val nl = node("nl", "${WorldMap.flagOf("NL")} Amsterdam")
            h.profiles.addNodes(listOf(eu, ru, de, nl))
            h.profiles.selectNode("eu")
            h.profiles.recordLatencies(
                listOf(
                    freshLatency("eu", 10),
                    freshLatency("ru", 5),
                    freshLatency("de", 40),
                    freshLatency("nl", 80),
                ),
            )
            h.settings.update {
                it.copy(
                    autoSelectFastest = true,
                    serverFilterCountries = setOf("EU", "RU"),
                    serverFilterCountryMode = CountryFilterMode.Exclude,
                )
            }

            val outcome = h.launcher.connect()

            assertEquals(ConnectOutcome.Started(de), outcome)
            assertEquals("de", h.profiles.selectedNode()?.id)
            assertEquals(listOf("de"), h.tunnel.connectedNow.map { it.first.id })
        }

    @Test
    fun `sweep only probes filtered candidates and never dials excluded EU server`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val euAccepts = AtomicInteger(0)
        val deAccepts = AtomicInteger(0)
        val nlAccepts = AtomicInteger(0)
        val deAccepted = CountDownLatch(1)
        val nlAccepted = CountDownLatch(1)
        val running = AtomicBoolean(true)

        ServerSocket(0, 8, loopback).use { euSocket ->
            ServerSocket(0, 8, loopback).use { deSocket ->
                ServerSocket(0, 8, loopback).use { nlSocket ->
                    val threads = listOf(
                        thread(isDaemon = true) {
                            while (running.get() && !euSocket.isClosed) {
                                runCatching { euSocket.accept().use { euAccepts.incrementAndGet() } }
                            }
                        },
                        thread(isDaemon = true) {
                            while (running.get() && !deSocket.isClosed) {
                                runCatching {
                                    deSocket.accept().use {
                                        deAccepts.incrementAndGet()
                                        deAccepted.countDown()
                                    }
                                }
                            }
                        },
                        thread(isDaemon = true) {
                            while (running.get() && !nlSocket.isClosed) {
                                runCatching {
                                    nlSocket.accept().use {
                                        nlAccepts.incrementAndGet()
                                        nlAccepted.countDown()
                                    }
                                }
                            }
                        },
                    )
                    try {
                        withHarness { h ->
                            val eu = node("eu", "${WorldMap.flagOf("EU")} Europe", port = euSocket.localPort)
                            val de = node("de", "${WorldMap.flagOf("DE")} Berlin", port = deSocket.localPort)
                            val nl = node("nl", "${WorldMap.flagOf("NL")} Amsterdam", port = nlSocket.localPort)
                            h.profiles.addNodes(listOf(eu, de, nl))
                            h.profiles.selectNode("eu")
                            // Only excluded EU has a fresh measurement; DE/NL are unmeasured so sweep must run.
                            h.profiles.recordLatency(freshLatency("eu", 3))
                            h.settings.update {
                                it.copy(
                                    autoSelectFastest = true,
                                    serverFilterCountries = setOf("EU"),
                                    serverFilterCountryMode = CountryFilterMode.Exclude,
                                )
                            }

                            val outcome = h.launcher.connect()

                            assertTrue(deAccepted.await(2, TimeUnit.SECONDS))
                            assertTrue(nlAccepted.await(2, TimeUnit.SECONDS))
                            assertTrue(outcome is ConnectOutcome.Started)
                            val dialed = (outcome as ConnectOutcome.Started).node
                            assertTrue(dialed.id == "de" || dialed.id == "nl")
                            assertEquals(0, euAccepts.get())
                            assertTrue(deAccepts.get() > 0)
                            assertTrue(nlAccepts.get() > 0)
                            assertEquals(dialed.id, h.profiles.selectedNode()?.id)
                        }
                    } finally {
                        running.set(false)
                        threads.forEach { it.interrupt() }
                    }
                }
            }
        }
    }

    @Test
    fun `when all allowed probes fail and chosen is excluded, falls back to first allowed candidate`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val deadPort1 = ServerSocket(0, 1, loopback).use { it.localPort }
        val deadPort2 = ServerSocket(0, 1, loopback).use { it.localPort }

        withHarness(latencyTester = LatencyTester(timeoutProvider = { 500 })) { h ->
            val eu = node("eu", "${WorldMap.flagOf("EU")} Europe", port = deadPort1)
            val de = node("de", "${WorldMap.flagOf("DE")} Berlin", port = deadPort1)
            val nl = node("nl", "${WorldMap.flagOf("NL")} Amsterdam", port = deadPort2)
            h.profiles.addNodes(listOf(eu, de, nl))
            h.profiles.selectNode("eu")
            h.profiles.recordLatency(freshLatency("eu", 5))
            h.settings.update {
                it.copy(
                    autoSelectFastest = true,
                    serverFilterCountries = setOf("EU"),
                    serverFilterCountryMode = CountryFilterMode.Exclude,
                )
            }

            val outcome = h.launcher.connect()

            assertEquals(ConnectOutcome.Started(de), outcome)
            assertEquals("de", h.profiles.selectedNode()?.id)
            assertEquals(listOf("de"), h.tunnel.connectedNow.map { it.first.id })
        }
    }

    @Test
    fun `when all allowed probes fail and chosen is allowed, stays on chosen`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val deadPort = ServerSocket(0, 1, loopback).use { it.localPort }

        withHarness(latencyTester = LatencyTester(timeoutProvider = { 500 })) { h ->
            val eu = node("eu", "${WorldMap.flagOf("EU")} Europe", port = deadPort)
            val de = node("de", "${WorldMap.flagOf("DE")} Berlin", port = deadPort)
            val nl = node("nl", "${WorldMap.flagOf("NL")} Amsterdam", port = deadPort)
            h.profiles.addNodes(listOf(eu, de, nl))
            h.profiles.selectNode("nl")
            h.settings.update {
                it.copy(
                    autoSelectFastest = true,
                    serverFilterCountries = setOf("EU"),
                    serverFilterCountryMode = CountryFilterMode.Exclude,
                )
            }

            val outcome = h.launcher.connect()

            assertEquals(ConnectOutcome.Started(nl), outcome)
            assertEquals("nl", h.profiles.selectedNode()?.id)
            assertEquals(listOf("nl"), h.tunnel.connectedNow.map { it.first.id })
        }
    }

    @Test
    fun `when only one allowed node remains and chosen is excluded, switches immediately without dialing excluded socket`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val euAccepts = AtomicInteger(0)
        val running = AtomicBoolean(true)

        ServerSocket(0, 8, loopback).use { euSocket ->
            val euThread = thread(isDaemon = true) {
                while (running.get() && !euSocket.isClosed) {
                    runCatching { euSocket.accept().use { euAccepts.incrementAndGet() } }
                }
            }
            try {
                withHarness { h ->
                    val eu = node("eu", "${WorldMap.flagOf("EU")} Europe", port = euSocket.localPort)
                    val de = node("de", "${WorldMap.flagOf("DE")} Berlin", port = 443)
                    h.profiles.addNodes(listOf(eu, de))
                    h.profiles.selectNode("eu")
                    h.settings.update {
                        it.copy(
                            autoSelectFastest = true,
                            serverFilterCountries = setOf("EU"),
                            serverFilterCountryMode = CountryFilterMode.Exclude,
                        )
                    }

                    val outcome = h.launcher.connect()

                    assertEquals(ConnectOutcome.Started(de), outcome)
                    assertEquals("de", h.profiles.selectedNode()?.id)
                    assertEquals(0, euAccepts.get())
                }
            } finally {
                running.set(false)
                euThread.interrupt()
            }
        }
    }

    @Test
    fun `when filters match zero nodes, connect rejects with filtered error, resolveNode returns null, and warning is logged`() =
        withHarness { h ->
            val eu = node(
                "eu",
                "${WorldMap.flagOf("EU")} Europe",
                settings = ProxySettings.Shadowsocks(method = "aes-128-gcm", password = "p"),
            )
            val nl = node(
                "nl",
                "${WorldMap.flagOf("NL")} Amsterdam",
                settings = ProxySettings.Trojan(password = "p"),
            )
            h.profiles.addNodes(listOf(eu, nl))
            h.profiles.selectNode("eu")
            h.settings.update {
                it.copy(
                    autoSelectFastest = true,
                    serverFilterProtocols = setOf(Protocol.TROJAN),
                    serverFilterCountries = setOf("EU"),
                    serverFilterCountryMode = CountryFilterMode.Include,
                )
            }

            val resolved = h.launcher.resolveNode()
            val outcome = h.launcher.connect()

            assertNull(resolved)
            assertEquals(ConnectOutcome.Rejected("ERR_NO_FILTERED_SERVERS"), outcome)
            assertTrue(h.tunnel.connectedNow.isEmpty())
            assertTrue(
                h.logs.entries.value.any {
                    it.level == LogEntry.Level.Warn && it.message == "LOG_NO_FILTERED"
                },
            )
        }

    @Test
    fun `when autoSelectFastest is false, manual selection is connected even if excluded by filter`() =
        withHarness { h ->
            val eu = node("eu", "${WorldMap.flagOf("EU")} Europe")
            val de = node("de", "${WorldMap.flagOf("DE")} Berlin")
            h.profiles.addNodes(listOf(eu, de))
            h.profiles.selectNode("eu")
            h.profiles.recordLatencies(
                listOf(
                    freshLatency("eu", 50),
                    freshLatency("de", 10),
                ),
            )
            h.settings.update {
                it.copy(
                    autoSelectFastest = false,
                    serverFilterCountries = setOf("EU"),
                    serverFilterCountryMode = CountryFilterMode.Exclude,
                )
            }

            val outcome = h.launcher.connect()

            assertEquals(ConnectOutcome.Started(eu), outcome)
            assertEquals("eu", h.profiles.selectedNode()?.id)
            assertEquals(listOf("eu"), h.tunnel.connectedNow.map { it.first.id })
        }

    @Test
    fun `fastestNode respects Include country and protocol filters directly`() =
        withHarness { h ->
            val deVless = node(
                "de-vless",
                "${WorldMap.flagOf("DE")} Berlin VLESS",
                settings = ProxySettings.Vless(uuid = "u1"),
            )
            val nlTrojan = node(
                "nl-trojan",
                "${WorldMap.flagOf("NL")} Amsterdam Trojan",
                settings = ProxySettings.Trojan(password = "p"),
            )
            val nlVless = node(
                "nl-vless",
                "${WorldMap.flagOf("NL")} Amsterdam VLESS",
                settings = ProxySettings.Vless(uuid = "u2"),
            )
            h.profiles.addNodes(listOf(deVless, nlTrojan, nlVless))
            h.profiles.recordLatencies(
                listOf(
                    freshLatency("de-vless", 5),
                    freshLatency("nl-trojan", 10),
                    freshLatency("nl-vless", 25),
                ),
            )
            h.settings.update {
                it.copy(
                    serverFilterProtocols = setOf(Protocol.VLESS),
                    serverFilterCountries = setOf("NL"),
                    serverFilterCountryMode = CountryFilterMode.Include,
                )
            }

            val fastest = h.launcher.fastestNode()

            assertEquals("nl-vless", fastest?.id)
        }

    @Test
    fun `preflightConnect checks empty profile, filters, and consent synchronously without probing`() {
        val consentNeeded = AtomicBoolean(false)
        val probeCalls = AtomicInteger(0)
        val tester = LatencyTester(
            coreProber = CoreProber { _, _, _, _, _ -> probeCalls.incrementAndGet() },
        )

        withHarness(latencyTester = tester, needsConsent = { consentNeeded.get() }) { h ->
            // 1. Empty profile -> Rejected before consent check.
            consentNeeded.set(true)
            assertEquals(ConnectPreflight.Rejected("ERR_NO_SERVER"), h.launcher.preflightConnect())

            val eu = node("eu", "${WorldMap.flagOf("EU")} Europe")
            val de = node("de", "${WorldMap.flagOf("DE")} Berlin")
            h.profiles.addNodes(listOf(eu, de))

            // 2. autoSelectFastest + zero filtered nodes -> Rejected + warning logged.
            h.settings.update {
                it.copy(
                    autoSelectFastest = true,
                    serverFilterCountries = setOf("EU", "DE"),
                    serverFilterCountryMode = CountryFilterMode.Exclude,
                )
            }
            assertEquals(
                ConnectPreflight.Rejected("ERR_NO_FILTERED_SERVERS"),
                h.launcher.preflightConnect(),
            )

            // 2b. autoSelectFastest = false ignores filters -> proceeds to consent check.
            h.settings.update { it.copy(autoSelectFastest = false) }
            assertEquals(ConnectPreflight.NeedsConsent, h.launcher.preflightConnect())

            // 3. Valid candidates + missing consent -> NeedsConsent without probing.
            h.settings.update {
                it.copy(
                    autoSelectFastest = true,
                    serverFilterCountries = emptySet(),
                )
            }
            assertEquals(ConnectPreflight.NeedsConsent, h.launcher.preflightConnect())

            // 4. Consent granted -> Ready synchronously without probing.
            consentNeeded.set(false)
            assertEquals(ConnectPreflight.Ready, h.launcher.preflightConnect())
            assertEquals(0, probeCalls.get())
        }
    }

    @Test
    fun `sweep timeout flushes partial results and selects fastest measured server among 500 candidates`() {
        val prober = CoreProber { probedNodes, _, _, _, onResult ->
            // Emit 3 fast partial results immediately, then stall forever on the remaining 497.
            onResult(probedNodes[0].id, 85)
            onResult(probedNodes[1].id, 19)
            onResult(probedNodes[2].id, 42)
            delay(30_000L)
        }
        val tester = LatencyTester(
            coreProber = prober,
            settingsProvider = { AppSettings(pingMode = PingMode.UrlTest, resolveServerAddress = false) },
        )

        withHarness(latencyTester = tester, sweepBudgetMillis = 200L) { h ->
            val nodes = (1..500).map { i -> node("n$i", "Server $i") }
            h.profiles.addNodes(nodes)
            h.profiles.selectNode("n1")
            h.settings.update {
                it.copy(
                    autoSelectFastest = true,
                    pingMode = PingMode.UrlTest,
                    resolveServerAddress = false,
                )
            }

            val startedAt = System.currentTimeMillis()
            val outcome = h.launcher.resolveNodeOutcome()
            val elapsed = System.currentTimeMillis() - startedAt

            assertTrue("Expected sweep to return promptly after budget, took ${elapsed}ms", elapsed < 2_000L)
            assertEquals(ResolveOutcome.Selected(nodes[1]), outcome)
            assertEquals("n2", h.profiles.selectedNode()?.id)

            // Partial measurements must be visible in ProfileRepository immediately after sweep.
            val latencies = h.profiles.state.value.latencies
            assertEquals(85, latencies["n1"]?.millis)
            assertEquals(19, latencies["n2"]?.millis)
            assertEquals(42, latencies["n3"]?.millis)
        }
    }

    @Test
    fun `prioritizeSweepOrder puts chosen and previously fast servers ahead of unmeasured and failed`() =
        withHarness { h ->
            val failed1 = node("f1", "Dead 1")
            val unmeasured = node("u1", "Fresh 1")
            val slowPrev = node("s1", "Prev Slow")
            val fastPrev = node("s2", "Prev Fast")
            val chosen = node("c1", "Chosen")
            val all = listOf(failed1, unmeasured, slowPrev, fastPrev, chosen)
            h.profiles.addNodes(all)
            h.profiles.selectNode("c1")

            val staleAt = System.currentTimeMillis() - (TunnelLauncher.FRESH_WINDOW_MILLIS + 60_000L)
            h.profiles.recordLatencies(
                listOf(
                    LatencyResult("f1", 0, staleAt, failed = true),
                    LatencyResult("s1", 180, staleAt, failed = false),
                    LatencyResult("s2", 35, staleAt, failed = false),
                    LatencyResult("c1", 90, staleAt, failed = false),
                ),
            )

            val ordered = h.launcher.prioritizeSweepOrder(all, chosen)

            assertEquals(listOf("c1", "s2", "s1", "u1", "f1"), ordered.map { it.id })
        }

    @Test
    fun `resolveNodeOutcome handles concurrent subscription refresh retiring old fastest node mid-sweep`() {
        var onProbeRunning: (() -> Unit)? = null
        val prober = CoreProber { probedNodes, _, _, _, onResult ->
            onResult(probedNodes[0].id, 12) // old fastest node, will be retired mid-sweep
            onResult(probedNodes[1].id, 45) // survives refresh
            onProbeRunning?.invoke()
        }
        val tester = LatencyTester(
            coreProber = prober,
            settingsProvider = { AppSettings(pingMode = PingMode.UrlTest, resolveServerAddress = false) },
        )

        withHarness(latencyTester = tester, sweepBudgetMillis = 2_000L) { h ->
            val sub = Subscription(id = "sub-1", name = "Main", url = "https://example.invalid/sub")
            h.profiles.addSubscription(sub)
            val retired = node("retired", "Old Fast", subscriptionId = "sub-1")
            val survivor = node("survivor", "Survivor", subscriptionId = "sub-1")
            val added = node("added", "New Server", subscriptionId = "sub-1")
            h.profiles.addNodes(listOf(retired, survivor))
            h.profiles.selectNode("retired")
            h.settings.update {
                it.copy(
                    autoSelectFastest = true,
                    pingMode = PingMode.UrlTest,
                    resolveServerAddress = false,
                )
            }

            onProbeRunning = {
                h.profiles.applySubscriptionUpdate(
                    subscriptionId = "sub-1",
                    fetchedNodes = listOf(survivor, added),
                    userInfo = null,
                    remoteTitle = null,
                    webPageUrl = null,
                )
            }

            val outcome = h.launcher.resolveNodeOutcome()

            assertEquals(ResolveOutcome.Selected(survivor), outcome)
            assertEquals("survivor", h.profiles.selectedNode()?.id)
            assertFalse(
                "Retired node latency must not be resurrected into ProfileState",
                h.profiles.state.value.latencies.containsKey("retired"),
            )
            assertEquals(45, h.profiles.state.value.latencies["survivor"]?.millis)
        }
    }

    @Test
    fun `external cancellation during sweep propagates CancellationException and preserves partial results`() {
        val partialDelivered = CompletableDeferred<Unit>()
        val prober = CoreProber { probedNodes, _, _, _, onResult ->
            onResult(probedNodes[0].id, 27)
            partialDelivered.complete(Unit)
            delay(30_000L)
        }
        val tester = LatencyTester(
            coreProber = prober,
            settingsProvider = { AppSettings(pingMode = PingMode.UrlTest, resolveServerAddress = false) },
        )

        withHarness(latencyTester = tester, sweepBudgetMillis = 10_000L) { h ->
            val n1 = node("n1", "Server 1")
            val n2 = node("n2", "Server 2")
            h.profiles.addNodes(listOf(n1, n2))
            h.settings.update {
                it.copy(
                    autoSelectFastest = true,
                    pingMode = PingMode.UrlTest,
                    resolveServerAddress = false,
                )
            }

            val cancelled = CompletableDeferred<Boolean>()
            val job = h.scope.launch {
                try {
                    h.launcher.resolveNodeOutcome()
                    cancelled.complete(false)
                } catch (e: CancellationException) {
                    cancelled.complete(true)
                    throw e
                }
            }

            withTimeout(2_000L) { partialDelivered.await() }
            job.cancel()
            assertTrue(withTimeout(2_000L) { cancelled.await() })
            assertEquals(27, h.profiles.state.value.latencies["n1"]?.millis)
        }
    }

    @Test
    fun `resolveNodesForBuild deduplicates selected node and resolves failover group in parallel`() {
        val n1 = node("n1", "One").copy(server = "one.example")
        val n2 = node("n2", "Two").copy(server = "two.example")
        val n3 = node("n3", "Three").copy(server = "three.example")
        val calls = AtomicInteger(0)
        val barrier = CountDownLatch(3)

        val (selected, group) = resolveNodesForBuild(
            node = n1,
            group = listOf(n1, n2, n3),
            dohUrl = ServerAddressResolver.DEFAULT_DOH,
            resolveNode = { candidate, _ ->
                calls.incrementAndGet()
                barrier.countDown()
                // Every unique node must enter concurrently; sequential execution would time out.
                assertTrue("Expected parallel resolution", barrier.await(2, TimeUnit.SECONDS))
                candidate.copy(server = "203.0.113.${candidate.id.removePrefix("n")}")
            },
        )

        assertEquals(3, calls.get())
        assertEquals("203.0.113.1", selected.server)
        assertEquals(listOf("203.0.113.1", "203.0.113.2", "203.0.113.3"), group.map { it.server })
    }

    @Test
    fun `budgeted autoSelectFastest sweep streams partial results live and completes remaining filtered servers in background`() {
        val waveCalls = AtomicInteger(0)
        val liveFlushObserved = AtomicBoolean(false)
        lateinit var profilesRef: ProfileRepository
        val continuationDone = CompletableDeferred<Unit>()
        val continuedIds = mutableListOf<String>()
        var continuationJob: kotlinx.coroutines.Job? = null
        lateinit var coordinator: FilteredPingCoordinator
        lateinit var tester: LatencyTester

        val prober = CoreProber { probedNodes, _, _, _, onResult ->
            val wave = waveCalls.incrementAndGet()
            if (wave == 1) {
                // Wave 1: 10 fast alive + 5 fast-failing dead arrive quickly; remaining 25 stall past budget.
                for (i in 0 until 10) {
                    onResult(probedNodes[i].id, 30 + (10 - i) * 5) // index 9 is fastest (35ms)
                }
                for (i in 10 until 15) {
                    onResult(probedNodes[i].id, null)
                }
                // Wait past SWEEP_FLUSH_INTERVAL_MILLIS (200ms) so live periodic flush commits before budget timeout.
                delay(280L)
                if (profilesRef.state.value.latencies.containsKey(probedNodes[9].id)) {
                    liveFlushObserved.set(true)
                }
                delay(30_000L)
            } else {
                // Background continuation: finish all remaining 25 (mix of alive and failed).
                probedNodes.forEachIndexed { idx, candidate ->
                    val ms = if (idx % 3 == 0) null else 70 + idx
                    onResult(candidate.id, ms)
                }
            }
        }
        tester = LatencyTester(
            coreProber = prober,
            settingsProvider = {
                AppSettings(
                    autoSelectFastest = true,
                    autoFailover = true,
                    pingMode = PingMode.UrlTest,
                    resolveServerAddress = false,
                )
            },
        )

        withHarness(
            latencyTester = tester,
            sweepBudgetMillis = 450L,
            onContinueSweep = { remaining ->
                continuedIds += remaining.map { it.id }
                continuationJob = coordinator.ping(
                    nodes = remaining,
                    mode = PingMode.UrlTest,
                    measure = { targets, mode, onResult -> tester.measureAll(targets, mode, onResult) },
                    onComplete = { continuationDone.complete(Unit) },
                )
            },
        ) { h ->
            profilesRef = h.profiles
            coordinator = FilteredPingCoordinator.batched(
                scope = h.scope,
                recordLatencies = h.profiles::recordLatencies,
                batchWindowMillis = 20L,
            )

            val allowed = (1..40).map { i -> node("de-$i", "${WorldMap.flagOf("DE")} Berlin $i") }
            val excluded = (1..10).map { i -> node("ru-$i", "${WorldMap.flagOf("RU")} Moscow $i") }
            h.profiles.addNodes(allowed + excluded)
            h.profiles.selectNode("de-1")
            h.settings.update {
                it.copy(
                    autoSelectFastest = true,
                    autoFailover = true,
                    pingMode = PingMode.UrlTest,
                    resolveServerAddress = false,
                    serverFilterCountries = setOf("RU"),
                    serverFilterCountryMode = CountryFilterMode.Exclude,
                )
            }

            val outcome = h.launcher.connect()

            assertTrue("Partial results should flush live before sweep budget expires", liveFlushObserved.get())
            assertEquals(ConnectOutcome.Started(allowed[9]), outcome)
            assertEquals("de-10", h.profiles.selectedNode()?.id)
            assertEquals(listOf("de-10"), h.tunnel.connectedNow.map { it.first.id })

            // Background continuation receives ONLY the 25 unmeasured allowed servers (never excluded RU or wave-1 15).
            assertEquals(25, continuedIds.size)
            assertTrue(continuedIds.none { it.startsWith("ru-") })
            assertEquals((16..40).map { "de-$it" }, continuedIds)

            withTimeout(5_000L) { continuationDone.await() }
            continuationJob?.join()

            // Every single allowed server now has a real status (latency or failed), zero blank middle rows.
            val latencies = h.profiles.state.value.latencies
            for (candidate in allowed) {
                assertTrue(
                    "Allowed server ${candidate.id} must have a measured status after background continuation",
                    latencies.containsKey(candidate.id),
                )
            }
            for (blocked in excluded) {
                assertFalse(
                    "Excluded server ${blocked.id} must never be probed",
                    latencies.containsKey(blocked.id),
                )
            }
            assertTrue(coordinator.pingingNodeIds.value.isEmpty())
        }
    }

    @Test
    fun `when all candidates complete inside wave 1 budget, background continuation is not triggered`() {
        val continuationCalls = AtomicInteger(0)
        val prober = CoreProber { probedNodes, _, _, _, onResult ->
            probedNodes.forEachIndexed { idx, n -> onResult(n.id, 20 + idx) }
        }
        val tester = LatencyTester(
            coreProber = prober,
            settingsProvider = { AppSettings(pingMode = PingMode.UrlTest, resolveServerAddress = false) },
        )

        withHarness(
            latencyTester = tester,
            sweepBudgetMillis = 2_000L,
            onContinueSweep = { continuationCalls.incrementAndGet() },
        ) { h ->
            val nodes = (1..12).map { i -> node("n$i", "Server $i") }
            h.profiles.addNodes(nodes)
            h.settings.update {
                it.copy(
                    autoSelectFastest = true,
                    pingMode = PingMode.UrlTest,
                    resolveServerAddress = false,
                )
            }

            val outcome = h.launcher.connect()

            assertEquals(ConnectOutcome.Started(nodes[0]), outcome)
            assertEquals(0, continuationCalls.get())
            assertEquals(12, h.profiles.state.value.latencies.size)
        }
    }

    @Test
    fun `NeedsConsent clears pending continuation and ACTION_CONNECT launches it at most once via launchPendingContinuation`() {
        val continuationBatches = mutableListOf<List<String>>()
        val prober = CoreProber { probedNodes, _, _, _, onResult ->
            onResult(probedNodes[0].id, 25)
            delay(30_000L)
        }
        val tester = LatencyTester(
            coreProber = prober,
            settingsProvider = { AppSettings(pingMode = PingMode.UrlTest, resolveServerAddress = false) },
        )

        // 1. NeedsConsent must NOT trigger continuation and must clear queued state.
        withHarness(
            latencyTester = tester,
            sweepBudgetMillis = 150L,
            consentIntent = android.content.Intent(),
            onContinueSweep = { remaining -> continuationBatches += remaining.map { it.id } },
        ) { h ->
            val nodes = (1..5).map { i -> node("c$i", "Server $i") }
            h.profiles.addNodes(nodes)
            h.settings.update {
                it.copy(autoSelectFastest = true, pingMode = PingMode.UrlTest, resolveServerAddress = false)
            }

            val outcome = h.launcher.connect()
            assertTrue(outcome is ConnectOutcome.NeedsConsent)
            assertTrue(continuationBatches.isEmpty())
            h.launcher.launchPendingContinuation()
            assertTrue(continuationBatches.isEmpty())
        }

        // 2. ACTION_CONNECT path: resolveNodeOutcome queues remainder; launchPendingContinuation consumes once.
        withHarness(
            latencyTester = tester,
            sweepBudgetMillis = 150L,
            onContinueSweep = { remaining -> continuationBatches += remaining.map { it.id } },
        ) { h ->
            val nodes = (1..5).map { i -> node("w$i", "Widget $i") }
            h.profiles.addNodes(nodes)
            h.settings.update {
                it.copy(autoSelectFastest = true, pingMode = PingMode.UrlTest, resolveServerAddress = false)
            }

            val resolved = h.launcher.resolveNodeOutcome()
            assertEquals(ResolveOutcome.Selected(nodes[0]), resolved)
            assertTrue("Continuation must wait until service launches tunnel", continuationBatches.isEmpty())

            h.launcher.launchPendingContinuation()
            h.launcher.launchPendingContinuation()
            assertEquals(listOf(listOf("w2", "w3", "w4", "w5")), continuationBatches)
        }
    }

    @Test
    fun `real tunnel retry from Failed waits for service Connected before launching continuation and connectTo or switchTo clears stale continuation`() {
        val continuationBatches = mutableListOf<List<String>>()
        val prober = CoreProber { probedNodes, _, _, _, onResult ->
            onResult(probedNodes[0].id, 18)
            delay(30_000L)
        }
        val tester = LatencyTester(
            coreProber = prober,
            settingsProvider = { AppSettings(pingMode = PingMode.UrlTest, resolveServerAddress = false) },
        )

        // 1. Real tunnel retrying after VpnState.Failed: connect() must NOT consume continuation early.
        withHarness(
            latencyTester = tester,
            sweepBudgetMillis = 150L,
            isRealTunnel = true,
            initialTunnelState = VpnState.Failed("old", "previous error"),
            onContinueSweep = { remaining -> continuationBatches += remaining.map { it.id } },
        ) { h ->
            val nodes = (1..4).map { i -> node("r$i", "Real $i") }
            h.profiles.addNodes(nodes)
            h.settings.update {
                it.copy(autoSelectFastest = true, pingMode = PingMode.UrlTest, resolveServerAddress = false)
            }

            val outcome = h.launcher.connect()
            assertEquals(ConnectOutcome.Started(nodes[0]), outcome)
            assertTrue(
                "Real tunnel must defer continuation until MyDropVpnService reaches Connected",
                continuationBatches.isEmpty(),
            )

            // Service reaches Connected and triggers launchPendingContinuation() once.
            h.tunnel.mutableState.value = VpnState.Connected(nodes[0].id, 1_000L)
            h.launcher.launchPendingContinuation()
            h.launcher.launchPendingContinuation()
            assertEquals(listOf(listOf("r2", "r3", "r4")), continuationBatches)
        }

        continuationBatches.clear()

        // 2. Manual connectTo() and switchTo() must clear any stale queued continuation.
        withHarness(
            latencyTester = tester,
            sweepBudgetMillis = 150L,
            isRealTunnel = true,
            onContinueSweep = { remaining -> continuationBatches += remaining.map { it.id } },
        ) { h ->
            val nodes = (1..4).map { i -> node("s$i", "Switch $i") }
            h.profiles.addNodes(nodes)
            h.settings.update {
                it.copy(autoSelectFastest = true, pingMode = PingMode.UrlTest, resolveServerAddress = false)
            }

            h.launcher.connect()
            h.launcher.connectTo(nodes[1], "manual tap")
            h.launcher.launchPendingContinuation()
            assertTrue("connectTo must clear stale pending continuation", continuationBatches.isEmpty())

            h.profiles.clearLatencies()
            h.launcher.connect()
            h.launcher.switchTo(nodes[2], reloadConfig = true)
            h.launcher.launchPendingContinuation()
            assertTrue("switchTo must clear stale pending continuation", continuationBatches.isEmpty())
        }
    }

    @Test
    fun `cache hit with one fresh server still queues all unmeasured and stale filtered candidates for continuation`() {
        val now = 10_000_000L
        val probeCallsBeforeConnect = AtomicInteger(0)
        val connectedYet = AtomicBoolean(false)
        val continuedIds = mutableListOf<String>()
        val continuationDone = CompletableDeferred<Unit>()
        var continuationJob: kotlinx.coroutines.Job? = null
        lateinit var coordinator: FilteredPingCoordinator
        lateinit var tester: LatencyTester

        val prober = CoreProber { probedNodes, _, _, _, onResult ->
            if (!connectedYet.get()) {
                probeCallsBeforeConnect.incrementAndGet()
            }
            probedNodes.forEachIndexed { idx, candidate ->
                onResult(candidate.id, if (idx % 4 == 0) null else 50 + idx)
            }
        }
        tester = LatencyTester(
            coreProber = prober,
            settingsProvider = {
                AppSettings(
                    autoSelectFastest = true,
                    autoFailover = true,
                    pingMode = PingMode.UrlTest,
                    resolveServerAddress = false,
                )
            },
        )

        withHarness(
            latencyTester = tester,
            clock = { now },
            onContinueSweep = { remaining ->
                connectedYet.set(true)
                continuedIds += remaining.map { it.id }
                continuationJob = coordinator.ping(
                    nodes = remaining,
                    mode = PingMode.UrlTest,
                    measure = { targets, mode, onResult -> tester.measureAll(targets, mode, onResult) },
                    onComplete = { continuationDone.complete(Unit) },
                )
            },
        ) { h ->
            coordinator = FilteredPingCoordinator.batched(
                scope = h.scope,
                recordLatencies = h.profiles::recordLatencies,
                batchWindowMillis = 20L,
            )

            val allowed = (1..30).map { i -> node("de-$i", "${WorldMap.flagOf("DE")} Berlin $i") }
            val excluded = (1..5).map { i -> node("ru-$i", "${WorldMap.flagOf("RU")} Moscow $i") }
            h.profiles.addNodes(allowed + excluded)
            h.profiles.selectNode("de-1")
            h.settings.update {
                it.copy(
                    autoSelectFastest = true,
                    autoFailover = true,
                    pingMode = PingMode.UrlTest,
                    resolveServerAddress = false,
                    serverFilterCountries = setOf("RU"),
                    serverFilterCountryMode = CountryFilterMode.Exclude,
                )
            }

            val freshAt = now - 60_000L
            val staleAt = now - TunnelLauncher.FRESH_WINDOW_MILLIS - 1L
            // 1 fresh alive at top, 5 fresh failed ('нет'), 6 stale (3 previously working + 3 failed), 18 unmeasured.
            h.profiles.recordLatencies(
                listOf(LatencyResult("de-1", 45, freshAt, failed = false)) +
                    (2..6).map { i -> LatencyResult("de-$i", 0, freshAt, failed = true) } +
                    (7..9).map { i -> LatencyResult("de-$i", 80 - i, staleAt, failed = false) } +
                    (10..12).map { i -> LatencyResult("de-$i", 0, staleAt, failed = true) },
            )

            val outcome = h.launcher.connect()

            assertEquals("Connect must use cached fresh fastest server without blocking on wave 1", 0, probeCallsBeforeConnect.get())
            assertEquals(ConnectOutcome.Started(allowed[0]), outcome)
            assertEquals(listOf("de-1"), h.tunnel.connectedNow.map { it.first.id })

            // Continuation must include all 24 unmeasured + stale allowed nodes and skip fresh (de-1..de-6) and excluded (ru-*).
            assertEquals(24, continuedIds.size)
            assertTrue(continuedIds.none { it.startsWith("ru-") })
            assertTrue((1..6).none { "de-$it" in continuedIds })
            // Priority order: stale previously-working (fastest first: de-9, de-8, de-7) -> unmeasured (de-13..de-30) -> stale failed (de-10..de-12).
            assertEquals(listOf("de-9", "de-8", "de-7"), continuedIds.take(3))
            assertEquals((13..30).map { "de-$it" }, continuedIds.subList(3, 21))
            assertEquals(listOf("de-10", "de-11", "de-12"), continuedIds.takeLast(3))

            withTimeout(5_000L) { continuationDone.await() }
            continuationJob?.join()

            val latencies = h.profiles.state.value.latencies
            for (candidate in allowed) {
                assertTrue("Allowed ${candidate.id} must have a measurement after continuation", latencies.containsKey(candidate.id))
            }
            for (blocked in excluded) {
                assertFalse("Excluded ${blocked.id} must never be measured", latencies.containsKey(blocked.id))
            }

            val diag = h.diagnostics.read()
            assertTrue("Expected cache-hit trace in yumi.log, got:\n$diag", diag.contains("T/YumiAutoSelect resolve: cache-hit"))
            assertTrue("Expected continuation=24 in yumi.log, got:\n$diag", diag.contains("continuation=24"))
            assertTrue("Expected continuation launch trace in yumi.log, got:\n$diag", diag.contains("T/YumiAutoSelect continuation: launch count=24"))
        }
    }

    @Test
    fun `freshness boundary treats exact FRESH_WINDOW_MILLIS age as fresh and one ms older as stale`() {
        val now = 20_000_000L
        val exactFresh = now - TunnelLauncher.FRESH_WINDOW_MILLIS
        val justStale = exactFresh - 1L
        val continuedBatches = mutableListOf<List<String>>()

        withHarness(
            clock = { now },
            onContinueSweep = { remaining -> continuedBatches += remaining.map { it.id } },
        ) { h ->
            val n1 = node("n1", "Fresh Ok")
            val n2 = node("n2", "Fresh Fail")
            val n3 = node("n3", "Stale Node")
            h.profiles.addNodes(listOf(n1, n2, n3))
            h.settings.update { it.copy(autoSelectFastest = true, pingMode = PingMode.UrlTest, resolveServerAddress = false) }

            // 1. All 3 at exact boundary -> zero continuation needed.
            h.profiles.recordLatencies(
                listOf(
                    LatencyResult("n1", 30, exactFresh, failed = false),
                    LatencyResult("n2", 0, exactFresh, failed = true),
                    LatencyResult("n3", 50, exactFresh, failed = false),
                ),
            )
            assertEquals(ConnectOutcome.Started(n1), h.launcher.connect())
            assertTrue("Exact boundary must not trigger unnecessary continuation", continuedBatches.isEmpty())

            // 2. Make n3 1ms older than FRESH_WINDOW_MILLIS -> ONLY n3 is queued for continuation.
            h.profiles.recordLatency(LatencyResult("n3", 50, justStale, failed = false))
            assertEquals(ConnectOutcome.Started(n1), h.launcher.connect())
            assertEquals(listOf(listOf("n3")), continuedBatches)
        }
    }

    @Test
    fun `retry connect after NeedsConsent hits fresh wave-1 cache and queues remaining unmeasured servers`() {
        val now = 30_000_000L
        val waveCalls = AtomicInteger(0)
        val continuedBatches = mutableListOf<List<String>>()
        val prober = CoreProber { probedNodes, _, _, _, onResult ->
            waveCalls.incrementAndGet()
            onResult(probedNodes[0].id, 22)
            onResult(probedNodes[1].id, null)
            delay(30_000L)
        }
        val tester = LatencyTester(
            coreProber = prober,
            settingsProvider = { AppSettings(pingMode = PingMode.UrlTest, resolveServerAddress = false) },
        )

        withHarness(
            latencyTester = tester,
            sweepBudgetMillis = 150L,
            consentIntent = android.content.Intent(),
            clock = { now },
            onContinueSweep = { remaining -> continuedBatches += remaining.map { it.id } },
        ) { h ->
            val nodes = (1..8).map { i -> node("s$i", "Server $i") }
            h.profiles.addNodes(nodes)
            h.settings.update { it.copy(autoSelectFastest = true, pingMode = PingMode.UrlTest, resolveServerAddress = false) }

            // First connect asks for VPN consent after wave 1 times out, discarding wave 1's pending continuation.
            val first = h.launcher.connect()
            assertTrue(first is ConnectOutcome.NeedsConsent)
            assertTrue(continuedBatches.isEmpty())
            assertEquals(1, waveCalls.get())
            assertTrue(
                "Expected clear reason logged in diagnostics",
                h.diagnostics.read().contains("continuation: cleared count=6 reason=needs_consent"),
            )

            // User grants VPN consent -> second connect() hits fresh s1 immediately and queues s3..s8.
            h.tunnel.consentIntent = null
            val second = h.launcher.connect()
            assertEquals(ConnectOutcome.Started(nodes[0]), second)
            assertEquals("Second connect must hit wave-1 cache without running wave 1 again", 1, waveCalls.get())
            assertEquals(listOf((3..8).map { "s$it" }), continuedBatches)
        }
    }

    @Test
    fun `reconcileContinuationTargets drops retired and fresh nodes while appending newly refreshed nodes`() {
        val now = 50_000_000L
        val freshAt = now - 30_000L
        val staleAt = now - TunnelLauncher.FRESH_WINDOW_MILLIS - 10_000L

        val retired = node("retired", "Retired")
        val fresh = node("fresh", "Fresh")
        val stale = node("stale", "Stale")
        val queuedUnmeasured = node("q1", "Queued Unmeasured")
        val newlyRefreshed = node("new1", "Newly Refreshed")
        val alreadyAttempted = node("att1", "Already Attempted")

        val reconciled = reconcileContinuationTargets(
            queued = listOf(retired, fresh, queuedUnmeasured, stale, alreadyAttempted),
            currentFiltered = listOf(fresh, stale, queuedUnmeasured, newlyRefreshed, alreadyAttempted),
            latencies = mapOf(
                "fresh" to LatencyResult("fresh", 20, freshAt, failed = false),
                "stale" to LatencyResult("stale", 90, staleAt, failed = false),
            ),
            nowMillis = now,
            alreadyAttemptedIds = setOf("att1"),
        )

        assertEquals(listOf("q1", "stale", "new1"), reconciled.map { it.id })
        assertTrue(reconcileContinuationTargets(listOf(queuedUnmeasured), emptyList(), emptyMap(), now).isEmpty())
    }

    @Test
    fun `FilteredPingCoordinator and LatencyTester emit start, end, rejection, and cancellation traces`() = runBlocking {
        val coordinatorTraces = mutableListOf<String>()
        val testerTraces = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val tester = LatencyTester(
                coreProber = CoreProber { probedNodes, _, _, _, onResult ->
                    started.complete(Unit)
                    gate.await()
                    probedNodes.forEachIndexed { idx, n ->
                        onResult(n.id, if (idx == 0) 25 else null)
                    }
                },
                settingsProvider = { AppSettings(pingMode = PingMode.UrlTest, resolveServerAddress = false) },
                onTrace = { synchronized(testerTraces) { testerTraces += it } },
            )
            val coordinator = FilteredPingCoordinator.batched(
                scope = scope,
                recordLatencies = {},
                batchWindowMillis = 10L,
                onTrace = { synchronized(coordinatorTraces) { coordinatorTraces += it } },
            )

            val nodes = listOf(node("t1", "One"), node("t2", "Two"))
            val job = coordinator.ping(
                nodes = nodes,
                mode = PingMode.UrlTest,
                measure = { list, mode, onResult -> tester.measureAll(list, mode, onResult) },
            )
            assertTrue(job != null)
            withTimeout(2_000L) { started.await() }

            // Overlapping sweep must be rejected and traced.
            val rejected = coordinator.ping(
                nodes = nodes,
                mode = PingMode.UrlTest,
                measure = { list, mode, onResult -> tester.measureAll(list, mode, onResult) },
            )
            assertNull(rejected)

            gate.complete(Unit)
            job?.join()

            assertTrue(coordinatorTraces.any { it.contains("coordinator: start count=2") })
            assertTrue(coordinatorTraces.any { it.contains("coordinator: rejected (already running") })
            assertTrue(coordinatorTraces.any { it.contains("coordinator: end count=2 delivered=2 ok=1 fail=1 cancelled=false") })
            assertTrue(testerTraces.any { it.contains("measureAll: start total=2 core=2 socket=0") })
            assertTrue(testerTraces.any { it.contains("measureAll: end total=2 emitted=2 ok=1 fail=1 cancelled=false") })
        } finally {
            scope.cancel()
        }
    }
}
