package com.mydrop.vpn.data

import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.CountryFilterMode
import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.PingMode
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.Subscription
import com.mydrop.vpn.core.model.TrafficStats
import com.mydrop.vpn.core.model.VpnState
import com.mydrop.vpn.core.model.WorldMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AutoSelectContinuationCoordinatorTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class TestTunnelController(
        override val isReal: Boolean = true,
        initialState: VpnState = VpnState.Disconnected,
    ) : TunnelController {
        val mutableState = MutableStateFlow(initialState)
        override val state: StateFlow<VpnState> = mutableState
        override val traffic: StateFlow<TrafficStats> = MutableStateFlow(TrafficStats.Zero)

        override fun connect(node: ProxyNode, reason: String) = Unit
        override suspend fun connectNow(node: ProxyNode, reason: String) = Unit
        override fun disconnect() {
            mutableState.value = VpnState.Disconnected
        }
    }

    private fun node(
        id: String,
        country: String,
        label: String,
        subscriptionId: String = "sub-1",
    ) = ProxyNode(
        id = id,
        name = "${WorldMap.flagOf(country)} $label",
        server = "127.0.0.1",
        port = 443,
        settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-555555555555"),
        subscriptionId = subscriptionId,
    )

    @Test
    fun `disconnect cancels active auto-continuation and rapid reconnect supersedes unwinding job`() = runBlocking {
        val dir = folder.newFolder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val now = AtomicLong(100_000_000L)
            val strings = Strings()
            val diagnostics = DiagnosticLog(dir, enabled = true, name = "yumi-test.log", maxBytes = 256 * 1024L)
            val logs = LogRepository(strings, diagnostics)
            val profiles = ProfileRepository(dir, scope)
            val settings = SettingsRepository(dir, scope)
            val tunnel = TestTunnelController(isReal = true, initialState = VpnState.Disconnected)

            val wave1Started = CompletableDeferred<Unit>()
            val allowWave1Unwind = CompletableDeferred<Unit>()
            val wave2Completed = CompletableDeferred<Unit>()
            val wave1Cancelled = CompletableDeferred<Boolean>()
            val probeCalls = AtomicInteger(0)
            val probedInSecondSweep = CopyOnWriteArrayList<String>()

            val tester = LatencyTester(
                coreProber = CoreProber { probedNodes, _, _, _, onResult ->
                    val call = probeCalls.incrementAndGet()
                    if (call == 1) {
                        wave1Started.complete(Unit)
                        try {
                            awaitCancellation()
                        } catch (e: CancellationException) {
                            wave1Cancelled.complete(true)
                            // Simulate slow native session.await() unwind after cancel so reconnect
                            // arrives while job 1 is still finishing its finally block.
                            allowWave1Unwind.await()
                            throw e
                        }
                    } else {
                        probedNodes.forEachIndexed { idx, candidate ->
                            probedInSecondSweep += candidate.id
                            onResult(candidate.id, 40 + idx)
                        }
                        wave2Completed.complete(Unit)
                    }
                },
                settingsProvider = { settings.value },
            )

            val pingCoordinator = FilteredPingCoordinator.batched(
                scope = scope,
                recordLatencies = profiles::recordLatencies,
                batchWindowMillis = 10L,
                onTrace = { logs.trace("YumiPing", it) },
            )
            val continuation = AutoSelectContinuationCoordinator(
                scope = scope,
                profiles = profiles,
                settings = settings,
                tunnel = tunnel,
                latencyTester = tester,
                pingCoordinator = pingCoordinator,
                logs = logs,
                clock = { now.get() },
            )
            val launcher = TunnelLauncher(
                profiles = profiles,
                settings = settings,
                tunnel = tunnel,
                latencyTester = tester,
                logs = logs,
                strings = strings,
                onContinueSweep = continuation::launch,
                onCancelContinuation = continuation::cancelActive,
                clock = { now.get() },
            )

            val de1 = node("de-1", "DE", "Berlin 1")
            val de2 = node("de-2", "DE", "Berlin 2")
            val nl1 = node("nl-1", "NL", "Amsterdam 1")
            val nl2 = node("nl-2", "NL", "Amsterdam 2")
            profiles.addNodes(listOf(de1, de2, nl1, nl2))
            profiles.selectNode("de-1")
            profiles.recordLatency(LatencyResult("de-1", 25, now.get() - 5_000L, failed = false))
            settings.update {
                it.copy(
                    autoSelectFastest = true,
                    autoFailover = true,
                    pingMode = PingMode.UrlTest,
                    resolveServerAddress = false,
                    serverFilterCountries = setOf("NL"),
                    serverFilterCountryMode = CountryFilterMode.Exclude,
                )
            }

            // Connect #1: cache hit on de-1, queues de-2.
            assertEquals(ConnectOutcome.Started(de1), launcher.connect())
            tunnel.mutableState.value = VpnState.Connected("de-1", 1L)
            launcher.launchPendingContinuation()
            withTimeout(2_000L) { wave1Started.await() }
            assertTrue(pingCoordinator.isRunning)

            // Disconnect cancels job 1, but job 1 is still unwinding inside allowWave1Unwind.
            launcher.disconnect()
            assertTrue(withTimeout(2_000L) { wave1Cancelled.await() })

            // User clears Exclude NL filter and reconnects immediately while job 1 is still unwinding!
            settings.update { it.copy(serverFilterCountries = emptySet()) }
            assertEquals(ConnectOutcome.Started(de1), launcher.connect())
            tunnel.mutableState.value = VpnState.Connected("de-1", 2L)
            launcher.launchPendingContinuation()

            // Release job 1's unwind: replacement continuation must now start and measure de-2, nl-1, nl-2.
            allowWave1Unwind.complete(Unit)
            withTimeout(3_000L) { wave2Completed.await() }

            // Wait briefly for coordinator finally flush.
            withTimeout(2_000L) {
                while (pingCoordinator.isRunning) delay(10L)
            }

            assertEquals(setOf("de-2", "nl-1", "nl-2"), probedInSecondSweep.toSet())
            val latencies = profiles.state.value.latencies
            assertNotNull(latencies["de-2"])
            assertNotNull(latencies["nl-1"])
            assertNotNull(latencies["nl-2"])

            val diag = diagnostics.read()
            assertTrue("Expected cancel trace on disconnect:\n$diag", diag.contains("continuation: cancelled reason=disconnect"))
            assertTrue("Expected supersede trace:\n$diag", diag.contains("continuation: superseding previous auto-continuation"))
            assertTrue("Expected replaced=true trace:\n$diag", diag.contains("replaced=true"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `disconnect does not cancel manual pingAll and continuation does not stomp manual ping`() = runBlocking {
        val dir = folder.newFolder()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val now = 100_000_000L
            val strings = Strings()
            val diagnostics = DiagnosticLog(dir, enabled = true, name = "yumi-test.log", maxBytes = 256 * 1024L)
            val logs = LogRepository(strings, diagnostics)
            val profiles = ProfileRepository(dir, scope)
            val settings = SettingsRepository(dir, scope)
            val tunnel = TestTunnelController(isReal = true, initialState = VpnState.Connected("de-1", 1L))

            val manualStarted = CompletableDeferred<Unit>()
            val releaseManual = CompletableDeferred<Unit>()
            var manualCancelled = false

            val tester = LatencyTester(
                coreProber = CoreProber { probedNodes, _, _, _, onResult ->
                    manualStarted.complete(Unit)
                    try {
                        releaseManual.await()
                    } catch (e: CancellationException) {
                        manualCancelled = true
                        throw e
                    }
                    probedNodes.forEach { onResult(it.id, 33) }
                },
                settingsProvider = { settings.value },
            )
            val pingCoordinator = FilteredPingCoordinator.batched(
                scope = scope,
                recordLatencies = profiles::recordLatencies,
                batchWindowMillis = 10L,
                onTrace = { logs.trace("YumiPing", it) },
            )
            val continuation = AutoSelectContinuationCoordinator(
                scope = scope,
                profiles = profiles,
                settings = settings,
                tunnel = tunnel,
                latencyTester = tester,
                pingCoordinator = pingCoordinator,
                logs = logs,
                clock = { now },
            )

            val de1 = node("de-1", "DE", "Berlin 1")
            val de2 = node("de-2", "DE", "Berlin 2")
            profiles.addNodes(listOf(de1, de2))
            settings.update {
                it.copy(autoSelectFastest = true, pingMode = PingMode.UrlTest, resolveServerAddress = false)
            }

            // Start a manual ping directly through pingCoordinator.
            val manualJob = pingCoordinator.ping(
                nodes = listOf(de1),
                mode = PingMode.UrlTest,
                measure = { list, mode, onResult -> tester.measureAll(list, mode, onResult) },
            )
            assertNotNull(manualJob)
            withTimeout(2_000L) { manualStarted.await() }

            // Auto-continuation cancelActive + launch must leave the manual ping untouched.
            continuation.cancelActive("disconnect")
            continuation.launch(listOf(de2))
            assertFalse("Manual ping must never be cancelled by auto-continuation cancelActive", manualCancelled)
            assertTrue(manualJob!!.isActive)

            releaseManual.complete(Unit)
            withTimeout(2_000L) { manualJob.join() }
            assertEquals(33, profiles.state.value.latencies["de-1"]?.millis)
            assertTrue(diagnostics.read().contains("continuation: skipped (pingCoordinator busy=true"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `follow-up pass probes newly refreshed and newly unmasked stale nodes with live spinners even during failover Connecting reload`() =
        runBlocking {
            val dir = folder.newFolder()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val now = 200_000_000L
                val staleAt = now - TunnelLauncher.FRESH_WINDOW_MILLIS - 10_000L
                val strings = Strings()
                val diagnostics = DiagnosticLog(dir, enabled = true, name = "yumi-test.log", maxBytes = 256 * 1024L)
                val logs = LogRepository(strings, diagnostics)
                val profiles = ProfileRepository(dir, scope)
                val settings = SettingsRepository(dir, scope)
                val tunnel = TestTunnelController(isReal = true, initialState = VpnState.Connected("de-1", 1L))

                val sub = Subscription(id = "sub-1", name = "Main", url = "https://example.invalid/sub")
                profiles.addSubscription(sub)
                val de1 = node("de-1", "DE", "Berlin 1")
                val de2 = node("de-2", "DE", "Berlin 2")
                val deNew = node("de-new", "DE", "Berlin New")
                val nlStale = node("nl-stale", "NL", "Amsterdam Stale")
                profiles.addNodes(listOf(de1, de2, nlStale))
                profiles.recordLatencies(
                    listOf(
                        LatencyResult("de-1", 20, now - 5_000L, failed = false),
                        LatencyResult("nl-stale", 90, staleAt, failed = false),
                    ),
                )
                settings.update {
                    it.copy(
                        autoSelectFastest = true,
                        autoFailover = true,
                        pingMode = PingMode.UrlTest,
                        resolveServerAddress = false,
                        serverFilterCountries = setOf("NL"),
                        serverFilterCountryMode = CountryFilterMode.Exclude,
                    )
                }

                lateinit var pingCoordinator: FilteredPingCoordinator
                val followUpSpinners = CopyOnWriteArrayList<Set<String>>()
                val passCount = AtomicInteger(0)

                val tester = LatencyTester(
                    coreProber = CoreProber { probedNodes, _, _, _, onResult ->
                        val pass = passCount.incrementAndGet()
                        if (pass == 1) {
                            // Mid-pass-1: subscription refresh adds de-new, filter unmasks stale nl-stale,
                            // and failover briefly transitions tunnel to Connecting (still isActive).
                            profiles.applySubscriptionUpdate(
                                subscriptionId = "sub-1",
                                fetchedNodes = listOf(de1, de2, deNew, nlStale),
                                userInfo = null,
                                remoteTitle = null,
                                webPageUrl = null,
                            )
                            settings.update { it.copy(serverFilterCountries = emptySet()) }
                            tunnel.mutableState.value = VpnState.Connecting("de-2", VpnState.Connecting.Phase.Starting)
                            probedNodes.forEach { onResult(it.id, 35) }
                        } else {
                            followUpSpinners += pingCoordinator.pingingNodeIds.value
                            probedNodes.forEachIndexed { idx, n -> onResult(n.id, 55 + idx) }
                        }
                    },
                    settingsProvider = { settings.value },
                )

                pingCoordinator = FilteredPingCoordinator.batched(
                    scope = scope,
                    recordLatencies = profiles::recordLatencies,
                    batchWindowMillis = 10L,
                    onTrace = { logs.trace("YumiPing", it) },
                )
                val continuation = AutoSelectContinuationCoordinator(
                    scope = scope,
                    profiles = profiles,
                    settings = settings,
                    tunnel = tunnel,
                    latencyTester = tester,
                    pingCoordinator = pingCoordinator,
                    logs = logs,
                    clock = { now },
                )

                continuation.launch(listOf(de2))
                withTimeout(3_000L) {
                    while (pingCoordinator.isRunning || passCount.get() < 2) delay(10L)
                }

                assertEquals(2, passCount.get())
                assertEquals(1, followUpSpinners.size)
                assertEquals(
                    "Follow-up nodes must show live spinners in pingingNodeIds while pass-1 ids are cleared",
                    setOf("de-new", "nl-stale"),
                    followUpSpinners.single(),
                )
                assertTrue(pingCoordinator.pingingNodeIds.value.isEmpty())

                val latencies = profiles.state.value.latencies
                assertEquals(35, latencies["de-2"]?.millis)
                assertNotNull(latencies["de-new"])
                assertTrue((latencies["nl-stale"]?.measuredAtEpochMillis ?: 0L) > staleAt)

                val diag = diagnostics.read()
                assertTrue("Expected follow-up trace:\n$diag", diag.contains("coordinator: follow-up count=2"))
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `subscription refresh arriving between resolve and Connected triggers continuation even when initial queue was empty`() =
        runBlocking {
            val dir = folder.newFolder()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val now = 300_000_000L
                val strings = Strings()
                val diagnostics = DiagnosticLog(dir, enabled = true, name = "yumi-test.log", maxBytes = 256 * 1024L)
                val logs = LogRepository(strings, diagnostics)
                val profiles = ProfileRepository(dir, scope)
                val settings = SettingsRepository(dir, scope)
                val tunnel = TestTunnelController(isReal = true, initialState = VpnState.Disconnected)

                val sub = Subscription(id = "sub-1", name = "Main", url = "https://example.invalid/sub")
                profiles.addSubscription(sub)
                val n1 = node("n1", "DE", "Old 1")
                val n2 = node("n2", "DE", "Old 2")
                val n3 = node("n3", "DE", "Rotated 3")
                val n4 = node("n4", "DE", "Rotated 4")
                profiles.addNodes(listOf(n1, n2))
                profiles.recordLatencies(
                    listOf(
                        LatencyResult("n1", 20, now - 5_000L, failed = false),
                        LatencyResult("n2", 40, now - 5_000L, failed = false),
                    ),
                )
                settings.update {
                    it.copy(autoSelectFastest = true, pingMode = PingMode.UrlTest, resolveServerAddress = false)
                }

                val continued = CopyOnWriteArrayList<String>()
                val tester = LatencyTester(
                    coreProber = CoreProber { probedNodes, _, _, _, onResult ->
                        probedNodes.forEach {
                            continued += it.id
                            onResult(it.id, 60)
                        }
                    },
                    settingsProvider = { settings.value },
                )
                val pingCoordinator = FilteredPingCoordinator.batched(
                    scope = scope,
                    recordLatencies = profiles::recordLatencies,
                    batchWindowMillis = 10L,
                    onTrace = { logs.trace("YumiPing", it) },
                )
                val continuation = AutoSelectContinuationCoordinator(
                    scope = scope,
                    profiles = profiles,
                    settings = settings,
                    tunnel = tunnel,
                    latencyTester = tester,
                    pingCoordinator = pingCoordinator,
                    logs = logs,
                    clock = { now },
                )
                val launcher = TunnelLauncher(
                    profiles = profiles,
                    settings = settings,
                    tunnel = tunnel,
                    latencyTester = tester,
                    logs = logs,
                    strings = strings,
                    onContinueSweep = continuation::launch,
                    onCancelContinuation = continuation::cancelActive,
                    clock = { now },
                )

                // Resolve hits cache with ALL current servers fresh (initial remaining = 0).
                assertEquals(ConnectOutcome.Started(n1), launcher.connect())

                // Startup refresh arrives during tunnel startup and adds n3, n4 with latency = null.
                profiles.applySubscriptionUpdate(
                    subscriptionId = "sub-1",
                    fetchedNodes = listOf(n1, n2, n3, n4),
                    userInfo = null,
                    remoteTitle = null,
                    webPageUrl = null,
                )

                tunnel.mutableState.value = VpnState.Connected("n1", 1L)
                launcher.launchPendingContinuation()
                withTimeout(3_000L) {
                    while (pingCoordinator.isRunning || continued.size < 2) delay(10L)
                }

                assertEquals(listOf("n3", "n4"), continued.toList())
                assertEquals(60, profiles.state.value.latencies["n3"]?.millis)
                assertEquals(60, profiles.state.value.latencies["n4"]?.millis)
            } finally {
                scope.cancel()
            }
        }
}
