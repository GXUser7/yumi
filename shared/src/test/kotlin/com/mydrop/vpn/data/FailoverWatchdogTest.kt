package com.mydrop.vpn.data

import com.mydrop.vpn.core.model.FailoverPolicy
import com.mydrop.vpn.core.model.NetworkTransport
import com.mydrop.vpn.core.model.PingMode
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.TrafficStats
import com.mydrop.vpn.core.model.VpnState
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.vpn.TunnelBridge
import com.mydrop.vpn.vpn.TunnelHttpResponse
import com.mydrop.vpn.vpn.TunnelStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class FailoverWatchdogTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class TestStrings : Strings() {
        override fun get(id: Int, vararg formatArgs: Any): String = when (id) {
            R.string.log_failover_no_traffic -> "NO_TRAFFIC:${formatArgs.joinToString(",")}"
            R.string.log_failover_all_dead -> "ALL_DEAD:${formatArgs.joinToString(",")}"
            R.string.log_failover_core_blind -> "CORE_BLIND:${formatArgs.joinToString(",")}"
            else -> "res#$id(${formatArgs.joinToString(",")})"
        }

        override fun plural(id: Int, count: Int): String = "$count"
    }

    private class FakeTunnel : TunnelController {
        override val state = MutableStateFlow<VpnState>(VpnState.Disconnected)
        override val traffic = MutableStateFlow(TrafficStats.Zero)
        override val isReal: Boolean = true
        override val hasNetwork = MutableStateFlow(true)
        override val transport = MutableStateFlow(NetworkTransport.Wifi)
        override val screenOn = MutableStateFlow(true)
        override val wakeups = MutableSharedFlow<Unit>(extraBufferCapacity = 4)

        var coreMeasureHandler: (List<ProxyNode>) -> Map<String, Int> = { emptyMap() }
        val coreMeasureCalls = AtomicInteger(0)

        override suspend fun measureThroughTunnel(nodes: List<ProxyNode>): Map<String, Int> {
            coreMeasureCalls.incrementAndGet()
            return coreMeasureHandler(nodes)
        }

        override fun connect(node: ProxyNode, reason: String) {
            state.value = VpnState.Connected(node.id, 1_000L)
        }

        override fun disconnect() {
            state.value = VpnState.Disconnected
        }
    }

    private class FakeBridge(private val statusProvider: () -> Int) : TunnelBridge {
        override val isRunning: Boolean = true
        val probeCalls = AtomicInteger(0)

        override fun probeHTTP(targetURL: String, timeoutMillis: Int, resolveDNS: Boolean): Int {
            probeCalls.incrementAndGet()
            return statusProvider()
        }

        override fun openHTTP(
            method: String,
            targetURL: String,
            headersJSON: String,
            connectTimeoutMillis: Int,
            readTimeoutMillis: Int,
            resolveDNS: Boolean,
        ): TunnelHttpResponse = error("unused")

        override fun dialTunnelTLS(
            host: String,
            port: Int,
            serverName: String,
            timeoutMillis: Int,
        ): TunnelStream = error("unused")
    }

    private fun vlessNode(id: String, server: String = "198.51.100.1") = ProxyNode(
        id = id,
        name = id,
        server = server,
        port = 443,
        settings = ProxySettings.Vless("11111111-2222-3333-4444-555555555555"),
        subscriptionId = "sub-1",
    )

    private fun TestScope.awaitCondition(timeoutMillis: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            runCurrent()
            if (condition()) return
            Thread.sleep(10)
        }
        runCurrent()
        assertTrue("condition not met within ${timeoutMillis}ms", condition())
    }

    @Test
    fun `blindEscapes increments when chosen is null so shouldHoldOnBlindRun stops futile probe storms`() = runTest {
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val watchdogScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val dir = folder.newFolder()
            val strings = TestStrings()
            val logs = LogRepository(strings)
            val settings = SettingsRepository(dir, ioScope)
            settings.update {
                it.copy(
                    autoFailover = true,
                    pingMode = PingMode.UrlTest,
                )
            }
            val profiles = ProfileRepository(dir, ioScope)
            profiles.addNodes(
                listOf(
                    vlessNode("n1", "198.51.100.1"),
                    vlessNode("n2", "198.51.100.2"),
                    vlessNode("n3", "198.51.100.3"),
                ),
            )
            profiles.selectNode("n1")

            val tunnel = FakeTunnel()
            // Tunnel health probe fails (status 0 -> passes() == false).
            val bridge = FakeBridge { 0 }
            val tunnelHealth = TunnelHealthCheck(logs = logs, bridge = bridge)
            // Direct fallback probe also finds zero live candidates (full blackout).
            val fallbackProbeRounds = AtomicInteger(0)
            val latencyTester = LatencyTester(
                settingsProvider = { settings.value },
                coreProber = CoreProber { nodes, _, _, _, onResult ->
                    fallbackProbeRounds.incrementAndGet()
                    nodes.forEach { onResult(it.id, null) }
                },
            )
            val launcher = TunnelLauncher(
                profiles = profiles,
                settings = settings,
                tunnel = tunnel,
                latencyTester = latencyTester,
                logs = logs,
                strings = strings,
            )
            val clock = AtomicLong(100_000L)
            val watchdog = FailoverWatchdog(
                profiles = profiles,
                settings = settings,
                tunnel = tunnel,
                launcher = launcher,
                latencyTester = latencyTester,
                tunnelHealth = tunnelHealth,
                configs = null,
                logs = logs,
                alerts = null,
                scope = watchdogScope,
                isDeviceIdle = { false },
                elapsedRealtimeMillis = { clock.get() },
            )
            watchdog.start()
            tunnel.state.value = VpnState.Connected("n1", 1_000L)
            runCurrent()

            // Round 1: grace (15s) -> fail 1 -> suspect delay (3s) -> fail 2 -> swapAwayFrom (blindEscapes 0 -> 1).
            advanceTimeBy(15_000L)
            awaitCondition { logs.entries.value.count { it.message.startsWith("NO_TRAFFIC:") } == 1 }
            clock.addAndGet(3_000L)
            advanceTimeBy(FailoverPolicy.SUSPECT_PROBE_INTERVAL_MILLIS)
            awaitCondition { logs.entries.value.count { it.message.startsWith("ALL_DEAD:") } == 1 }
            assertEquals(1, fallbackProbeRounds.get())

            // Round 2: advance past ESCAPE_COOLDOWN_MILLIS -> blindEscapes 1 -> 2.
            clock.addAndGet(FailoverPolicy.PROBE_INTERVAL_MILLIS)
            advanceTimeBy(FailoverPolicy.PROBE_INTERVAL_MILLIS)
            awaitCondition { logs.entries.value.count { it.message.startsWith("NO_TRAFFIC:") } == 2 }
            clock.addAndGet(FailoverPolicy.ESCAPE_COOLDOWN_MILLIS)
            advanceTimeBy(FailoverPolicy.SUSPECT_PROBE_INTERVAL_MILLIS)
            awaitCondition { logs.entries.value.count { it.message.startsWith("ALL_DEAD:") } == 2 }
            assertEquals(2, fallbackProbeRounds.get())

            // Round 3: blindEscapes == 2 >= BLIND_ESCAPES_BEFORE_HOLD -> holds without running measureAll!
            clock.addAndGet(FailoverPolicy.PROBE_INTERVAL_MILLIS)
            advanceTimeBy(FailoverPolicy.PROBE_INTERVAL_MILLIS)
            awaitCondition { logs.entries.value.count { it.message.startsWith("NO_TRAFFIC:") } == 3 }
            clock.addAndGet(FailoverPolicy.ESCAPE_COOLDOWN_MILLIS)
            advanceTimeBy(FailoverPolicy.SUSPECT_PROBE_INTERVAL_MILLIS)
            awaitCondition { logs.entries.value.any { it.message.startsWith("CORE_BLIND:") } }
            assertEquals(
                "blind hold must skip direct fallback probe sweep",
                2,
                fallbackProbeRounds.get(),
            )
        } finally {
            watchdogScope.cancel()
            ioScope.cancel()
        }
    }

    @Test
    fun `deep Doze idle mode suppresses failover probes until device leaves idle`() = runTest {
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val watchdogScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val dir = folder.newFolder()
            val strings = TestStrings()
            val logs = LogRepository(strings)
            val settings = SettingsRepository(dir, ioScope)
            settings.update { it.copy(autoFailover = true, pingMode = PingMode.UrlTest) }
            val profiles = ProfileRepository(dir, ioScope)
            profiles.addNodes(
                listOf(
                    vlessNode("n1", "198.51.100.1"),
                    vlessNode("n2", "198.51.100.2"),
                ),
            )
            profiles.selectNode("n1")

            val tunnel = FakeTunnel()
            val bridge = FakeBridge { 0 }
            val tunnelHealth = TunnelHealthCheck(logs = logs, bridge = bridge)
            val latencyTester = LatencyTester(
                settingsProvider = { settings.value },
                coreProber = CoreProber { nodes, _, _, _, onResult ->
                    nodes.forEach { onResult(it.id, null) }
                },
            )
            val launcher = TunnelLauncher(
                profiles = profiles,
                settings = settings,
                tunnel = tunnel,
                latencyTester = latencyTester,
                logs = logs,
                strings = strings,
            )
            val idle = AtomicBoolean(true)
            val clock = AtomicLong(100_000L)
            val watchdog = FailoverWatchdog(
                profiles = profiles,
                settings = settings,
                tunnel = tunnel,
                launcher = launcher,
                latencyTester = latencyTester,
                tunnelHealth = tunnelHealth,
                configs = null,
                logs = logs,
                alerts = null,
                scope = watchdogScope,
                isDeviceIdle = { idle.get() },
                elapsedRealtimeMillis = { clock.get() },
            )
            watchdog.start()
            tunnel.state.value = VpnState.Connected("n1", 1_000L)
            runCurrent()

            // While in deep Doze, multiple probe intervals pass with zero tunnel probes or failover storms.
            advanceTimeBy(15_000L + 3 * FailoverPolicy.PROBE_INTERVAL_MILLIS)
            runCurrent()
            Thread.sleep(50)
            assertEquals("no tunnel probes should run during deep Doze", 0, bridge.probeCalls.get())
            assertEquals(0, tunnel.coreMeasureCalls.get())

            // Leaving Doze + wakeup resumes probing immediately.
            idle.set(false)
            clock.addAndGet(60_000L)
            tunnel.wakeups.tryEmit(Unit)
            runCurrent()
            awaitCondition { bridge.probeCalls.get() >= 1 }
            assertTrue(bridge.probeCalls.get() >= 1)
        } finally {
            watchdogScope.cancel()
            ioScope.cancel()
        }
    }
}
