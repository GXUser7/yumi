package com.mydrop.vpn.vpn

import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.VpnState
import com.mydrop.vpn.core.xray.XrayConfigFactory
import com.mydrop.vpn.data.ResolveOutcome
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingConnectCoordinatorTest {

    private fun testNode(id: String = "n1", name: String = "Frankfurt") = ProxyNode(
        id = id,
        name = name,
        server = "203.0.113.10",
        port = 443,
        settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-555555555555"),
    )

    private fun dummyDocument(tag: String = "node-n1") = XrayConfigFactory.Document(
        json = "{}",
        pinnedTag = tag,
        nodeTags = listOf(tag),
        verificationForced = emptyList(),
        resolver = "https://1.1.1.1/dns-query",
    )

    private fun withScope(block: suspend (CoroutineScope) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking { block(scope) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `start enters Connecting synchronously, resolves, builds, and hands off matching request`() = withScope { scope ->
        val state = MutableStateFlow<VpnState>(VpnState.Disconnected)
        val requests = AtomicLong(0)
        val node = testNode()
        val doc = dummyDocument()
        val startedPendingSources = mutableListOf<MyDropVpnService.ConnectSource>()
        val ready = CompletableDeferred<Triple<Long, ProxyNode, MyDropVpnService.ConnectSource>>()
        val aborts = mutableListOf<PendingConnectAbort>()

        val coordinator = PendingConnectCoordinator(
            scope = scope,
            connectRequests = requests,
            currentState = { state.value },
            hasConsent = { true },
            resolveNodeOutcome = { ResolveOutcome.Selected(node) },
            buildConfig = { doc },
            onStartPending = { source ->
                startedPendingSources += source
                state.value = VpnState.Connecting("", VpnState.Connecting.Phase.Starting)
            },
            onConfigReady = { request, resolvedNode, _, source ->
                ready.complete(Triple(request, resolvedNode, source))
            },
            onAbort = { _, _, reason -> aborts += reason },
        )

        val accepted = coordinator.start(MyDropVpnService.ConnectSource.Widget)

        // State must transition to Connecting immediately before any suspend work runs.
        assertTrue(accepted)
        assertEquals(listOf(MyDropVpnService.ConnectSource.Widget), startedPendingSources)
        assertTrue(state.value is VpnState.Connecting)

        val (request, resolvedNode, source) = withTimeout(2_000L) { ready.await() }
        assertEquals(1L, request)
        assertEquals(node, resolvedNode)
        assertEquals(MyDropVpnService.ConnectSource.Widget, source)
        assertTrue(aborts.isEmpty())
    }

    @Test
    fun `duplicate start while sweep is running is rejected without spawning a second sweep`() = withScope { scope ->
        val state = MutableStateFlow<VpnState>(VpnState.Disconnected)
        val requests = AtomicLong(0)
        val sweepStarted = CompletableDeferred<Unit>()
        val releaseSweep = CompletableDeferred<ResolveOutcome>()
        val resolveCalls = AtomicInteger(0)
        val ready = CompletableDeferred<Long>()
        val node = testNode()

        val coordinator = PendingConnectCoordinator(
            scope = scope,
            connectRequests = requests,
            currentState = { state.value },
            hasConsent = { true },
            resolveNodeOutcome = {
                resolveCalls.incrementAndGet()
                sweepStarted.complete(Unit)
                releaseSweep.await()
            },
            buildConfig = { dummyDocument() },
            onStartPending = {
                state.value = VpnState.Connecting("", VpnState.Connecting.Phase.Starting)
            },
            onConfigReady = { request, _, _, _ -> ready.complete(request) },
            onAbort = { _, _, _ -> error("unexpected abort") },
        )

        assertTrue(coordinator.start(MyDropVpnService.ConnectSource.Widget))
        withTimeout(2_000L) { sweepStarted.await() }
        assertTrue(coordinator.isRunning)

        // Second tap arrives while still sweeping: must be ignored.
        assertFalse(coordinator.start(MyDropVpnService.ConnectSource.Widget))
        assertEquals(1L, requests.get())
        assertEquals(1, resolveCalls.get())

        releaseSweep.complete(ResolveOutcome.Selected(node))
        assertEquals(1L, withTimeout(2_000L) { ready.await() })
        assertEquals(1, resolveCalls.get())
    }

    @Test
    fun `ACTION_STOP cancelling mid-sweep aborts resolve cleanly without building config or failing`() =
        withScope { scope ->
            val state = MutableStateFlow<VpnState>(VpnState.Disconnected)
            val requests = AtomicLong(0)
            val sweepEntered = CompletableDeferred<Unit>()
            val sweepCancelled = CompletableDeferred<Unit>()
            val neverFinishes = CompletableDeferred<ResolveOutcome>()
            val buildCalled = AtomicBoolean(false)
            val readyCalled = AtomicBoolean(false)
            val abortCalled = AtomicBoolean(false)

            val coordinator = PendingConnectCoordinator(
                scope = scope,
                connectRequests = requests,
                currentState = { state.value },
                hasConsent = { true },
                resolveNodeOutcome = {
                    sweepEntered.complete(Unit)
                    try {
                        neverFinishes.await()
                    } catch (cancelled: CancellationException) {
                        sweepCancelled.complete(Unit)
                        throw cancelled
                    }
                },
                buildConfig = {
                    buildCalled.set(true)
                    dummyDocument()
                },
                onStartPending = {
                    state.value = VpnState.Connecting("", VpnState.Connecting.Phase.Starting)
                },
                onConfigReady = { _, _, _, _ -> readyCalled.set(true) },
                onAbort = { _, _, _ -> abortCalled.set(true) },
            )

            assertTrue(coordinator.start(MyDropVpnService.ConnectSource.Widget))
            withTimeout(2_000L) { sweepEntered.await() }

            // Simulate MyDropVpnService.stopTunnelWhenIdle (ACTION_STOP arriving mid-sweep).
            requests.incrementAndGet()
            coordinator.cancel()
            state.value = VpnState.Disconnecting

            withTimeout(2_000L) { sweepCancelled.await() }
            assertFalse(coordinator.isRunning)
            assertFalse(buildCalled.get())
            assertFalse(readyCalled.get())
            assertFalse(abortCalled.get())
        }

    @Test
    fun `superseded request during synchronous config build never invokes onConfigReady or onAbort`() =
        withScope { scope ->
            val state = MutableStateFlow<VpnState>(VpnState.Disconnected)
            val requests = AtomicLong(0)
            val buildDone = CompletableDeferred<Unit>()
            val readyCalled = AtomicBoolean(false)
            val abortCalled = AtomicBoolean(false)

            val coordinator = PendingConnectCoordinator(
                scope = scope,
                connectRequests = requests,
                currentState = { state.value },
                hasConsent = { true },
                resolveNodeOutcome = { ResolveOutcome.Selected(testNode()) },
                buildConfig = {
                    // Simulate ACTION_START arriving while config build is running.
                    requests.incrementAndGet()
                    dummyDocument().also { buildDone.complete(Unit) }
                },
                onStartPending = {
                    state.value = VpnState.Connecting("", VpnState.Connecting.Phase.Starting)
                },
                onConfigReady = { _, _, _, _ -> readyCalled.set(true) },
                onAbort = { _, _, _ -> abortCalled.set(true) },
            )

            assertTrue(coordinator.start(MyDropVpnService.ConnectSource.Tile))
            withTimeout(2_000L) { buildDone.await() }
            // Give the coroutine a moment to exit its post-build check.
            val deadline = System.currentTimeMillis() + 1_000L
            while (coordinator.isRunning && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }

            assertFalse(coordinator.isRunning)
            assertFalse(readyCalled.get())
            assertFalse(abortCalled.get())
        }

    @Test
    fun `consent revoked mid-sweep aborts with NeedsConsent without building config`() = withScope { scope ->
        val state = MutableStateFlow<VpnState>(VpnState.Disconnected)
        val requests = AtomicLong(0)
        val consent = AtomicBoolean(true)
        val aborted = CompletableDeferred<PendingConnectAbort>()
        val buildCalled = AtomicBoolean(false)

        val coordinator = PendingConnectCoordinator(
            scope = scope,
            connectRequests = requests,
            currentState = { state.value },
            hasConsent = { consent.get() },
            resolveNodeOutcome = {
                consent.set(false)
                ResolveOutcome.Selected(testNode())
            },
            buildConfig = {
                buildCalled.set(true)
                dummyDocument()
            },
            onStartPending = {
                state.value = VpnState.Connecting("", VpnState.Connecting.Phase.Starting)
            },
            onConfigReady = { _, _, _, _ -> error("must not start without consent") },
            onAbort = { _, _, reason ->
                state.value = VpnState.Disconnected
                aborted.complete(reason)
            },
        )

        assertTrue(coordinator.start(MyDropVpnService.ConnectSource.Widget))
        assertEquals(PendingConnectAbort.NeedsConsent, withTimeout(2_000L) { aborted.await() })
        assertFalse(buildCalled.get())
    }

    @Test
    fun `NoServers, NoFilteredServers, ConfigBuildFailed, and UnexpectedError all abort cleanly`() =
        withScope { scope ->
            val node = testNode()
            val cases: List<Pair<suspend () -> ResolveOutcome, (ProxyNode) -> XrayConfigFactory.Document?>> = listOf(
                Pair<suspend () -> ResolveOutcome, (ProxyNode) -> XrayConfigFactory.Document?>(
                    { ResolveOutcome.NoServers },
                    { dummyDocument() },
                ),
                Pair<suspend () -> ResolveOutcome, (ProxyNode) -> XrayConfigFactory.Document?>(
                    { ResolveOutcome.NoFilteredServers },
                    { dummyDocument() },
                ),
                Pair<suspend () -> ResolveOutcome, (ProxyNode) -> XrayConfigFactory.Document?>(
                    { ResolveOutcome.Selected(node) },
                    { null },
                ),
                Pair<suspend () -> ResolveOutcome, (ProxyNode) -> XrayConfigFactory.Document?>(
                    { throw IllegalStateException("sweep exploded") },
                    { dummyDocument() },
                ),
            )

            val results = mutableListOf<PendingConnectAbort>()
            for ((resolver, builder) in cases) {
                val state = MutableStateFlow<VpnState>(VpnState.Disconnected)
                val aborted = CompletableDeferred<PendingConnectAbort>()
                val coordinator = PendingConnectCoordinator(
                    scope = scope,
                    connectRequests = AtomicLong(0),
                    currentState = { state.value },
                    hasConsent = { true },
                    resolveNodeOutcome = resolver,
                    buildConfig = builder,
                    onStartPending = {
                        state.value = VpnState.Connecting("", VpnState.Connecting.Phase.Starting)
                    },
                    onConfigReady = { _, _, _, _ -> error("must not hand off on abort") },
                    onAbort = { _, _, reason ->
                        state.value = VpnState.Disconnected
                        aborted.complete(reason)
                    },
                )
                assertTrue(coordinator.start(MyDropVpnService.ConnectSource.Boot))
                results += withTimeout(2_000L) { aborted.await() }
            }

            assertEquals(PendingConnectAbort.NoServers, results[0])
            assertEquals(PendingConnectAbort.NoFilteredServers, results[1])
            assertEquals(PendingConnectAbort.ConfigBuildFailed(node), results[2])
            assertTrue(results[3] is PendingConnectAbort.UnexpectedError)
            assertEquals(
                "sweep exploded",
                (results[3] as PendingConnectAbort.UnexpectedError).error.message,
            )
        }
}
