package com.mydrop.vpn.vpn

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelShutdownCoordinatorTest {

    private fun withScope(block: suspend (CoroutineScope) -> Unit) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking { block(scope) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `requestStop runs orderly stop when tunnelLock is free`() = withScope { scope ->
        val lock = Mutex()
        val requests = AtomicLong(1)
        val orderly = CompletableDeferred<Pair<Long, Boolean>>()
        val forcedCount = AtomicInteger(0)

        val coordinator = TunnelShutdownCoordinator(
            scope = scope,
            tunnelLock = lock,
            connectRequests = requests,
            stopLockTimeoutMillis = 500L,
            destroyLockTimeoutMillis = 300L,
            onOrderlyStop = { expected, fromDestroy -> orderly.complete(expected to fromDestroy) },
            onForcedTeardown = { _, _ -> forcedCount.incrementAndGet() },
        )

        var queuedRequest = -1L
        val req = coordinator.requestStop("user") { queuedRequest = it }

        assertEquals(2L, req)
        assertEquals(2L, queuedRequest)
        val (expected, fromDestroy) = withTimeout(2_000L) { orderly.await() }
        assertEquals(2L, expected)
        assertFalse(fromDestroy)
        assertEquals(0, forcedCount.get())
        assertFalse(coordinator.isForcedTeardownActive)
    }

    @Test
    fun `requestStop forces non-blocking teardown when tunnelLock stays wedged and skips double wait on destroy`() =
        withScope { scope ->
            val lock = Mutex()
            val requests = AtomicLong(1)
            val forced = CompletableDeferred<Pair<String, Boolean>>()
            val orderlyCount = AtomicInteger(0)
            val forcedCount = AtomicInteger(0)

            // Hold tunnelLock to simulate a wedged native core.
            lock.lock()
            try {
                val coordinator = TunnelShutdownCoordinator(
                    scope = scope,
                    tunnelLock = lock,
                    connectRequests = requests,
                    stopLockTimeoutMillis = 120L,
                    destroyLockTimeoutMillis = 400L,
                    onOrderlyStop = { _, _ -> orderlyCount.incrementAndGet() },
                    onForcedTeardown = { reason, stopService ->
                        forcedCount.incrementAndGet()
                        forced.complete(reason to stopService)
                    },
                )

                assertNotNull(coordinator.requestStop("user_tap") {})
                val (reason, stopService) = withTimeout(2_000L) { forced.await() }
                assertEquals("stop_timeout", reason)
                assertTrue(stopService)
                assertTrue(coordinator.isForcedTeardownActive)
                assertEquals(0, orderlyCount.get())
                assertEquals(1, forcedCount.get())

                // Subsequent onDestroy() must return immediately instead of waiting another 400ms on main thread.
                val startNanos = System.nanoTime()
                var beforeWaitRan = false
                coordinator.teardownOnDestroy { beforeWaitRan = true }
                val elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L

                assertTrue(beforeWaitRan)
                assertTrue("expected instant onDestroy after forced stop, took ${elapsedMillis}ms", elapsedMillis < 150L)
                assertEquals(1, forcedCount.get())
                assertEquals(0, orderlyCount.get())
            } finally {
                lock.unlock()
            }
        }

    @Test
    fun `repeated Disconnect taps while wedged do not reset the stop timeout countdown`() = withScope { scope ->
        val lock = Mutex()
        val requests = AtomicLong(1)
        val forced = CompletableDeferred<String>()
        val duplicateCount = AtomicInteger(0)

        lock.lock()
        try {
            val coordinator = TunnelShutdownCoordinator(
                scope = scope,
                tunnelLock = lock,
                connectRequests = requests,
                stopLockTimeoutMillis = 180L,
                destroyLockTimeoutMillis = 180L,
                onOrderlyStop = { _, _ -> error("must not run while lock is held") },
                onForcedTeardown = { reason, _ -> forced.complete(reason) },
                onStopAlreadyInProgress = { duplicateCount.incrementAndGet() },
            )

            val startedAt = System.nanoTime()
            val firstReq = coordinator.requestStop("tap1") {}
            assertEquals(2L, firstReq)

            delay(60L)
            assertNull(coordinator.requestStop("tap2") {})
            delay(60L)
            assertNull(coordinator.requestStop("tap3") {})

            assertEquals("stop_timeout", withTimeout(1_000L) { forced.await() })
            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L
            assertEquals(2, duplicateCount.get())
            assertTrue("repeated taps reset timeout: took ${elapsedMillis}ms", elapsedMillis < 350L)
        } finally {
            lock.unlock()
        }
    }

    @Test
    fun `superseded stop does not force teardown when a newer connect request arrived`() = withScope { scope ->
        val lock = Mutex()
        val requests = AtomicLong(1)
        val forcedCount = AtomicInteger(0)
        val orderlyCount = AtomicInteger(0)

        lock.lock()
        try {
            val coordinator = TunnelShutdownCoordinator(
                scope = scope,
                tunnelLock = lock,
                connectRequests = requests,
                stopLockTimeoutMillis = 120L,
                destroyLockTimeoutMillis = 120L,
                onOrderlyStop = { _, _ -> orderlyCount.incrementAndGet() },
                onForcedTeardown = { _, _ -> forcedCount.incrementAndGet() },
            )

            assertEquals(2L, coordinator.requestStop("tap_off") {})
            // User taps Connect again before the stop timeout fires.
            requests.incrementAndGet()

            delay(250L)
            assertEquals(0, forcedCount.get())
            assertEquals(0, orderlyCount.get())
            assertFalse(coordinator.isForcedTeardownActive)
        } finally {
            lock.unlock()
        }
    }

    @Test
    fun `teardownOnDestroy forces cleanup promptly when lock is wedged and no prior stop timed out`() =
        withScope { scope ->
            val lock = Mutex()
            val requests = AtomicLong(1)
            val forcedReasons = mutableListOf<Pair<String, Boolean>>()

            lock.lock()
            try {
                val coordinator = TunnelShutdownCoordinator(
                    scope = scope,
                    tunnelLock = lock,
                    connectRequests = requests,
                    stopLockTimeoutMillis = 500L,
                    destroyLockTimeoutMillis = 100L,
                    onOrderlyStop = { _, _ -> error("must not run while lock is held") },
                    onForcedTeardown = { reason, stopService -> forcedReasons += reason to stopService },
                )

                coordinator.teardownOnDestroy {}
                assertEquals(listOf("destroy_timeout" to false), forcedReasons)
                assertTrue(coordinator.isForcedTeardownActive)
            } finally {
                lock.unlock()
            }
        }

    @Test
    fun `runCoreResetRestartAttempts yields immediately when superseded before start or mid-backoff`() = runBlocking {
        val requests = AtomicLong(5)
        val attempts = AtomicInteger(0)
        val sleeps = mutableListOf<Long>()

        // Superseded before first attempt.
        val earlyResult = runCoreResetRestartAttempts(
            maxAttempts = 4,
            backoffMillis = longArrayOf(750L, 1_500L, 3_000L),
            isSuperseded = { true },
            startCore = { attempts.incrementAndGet() },
            onAttemptFailed = { _, _ -> },
            sleep = { sleeps += it },
        )
        assertEquals(CoreResetRestartResult.Superseded(coreStarted = false), earlyResult)
        assertEquals(0, attempts.get())
        assertTrue(sleeps.isEmpty())

        // Superseded during retry backoff after attempt 1 fails.
        val midBackoffResult = runCoreResetRestartAttempts(
            maxAttempts = 4,
            backoffMillis = longArrayOf(750L, 1_500L, 3_000L),
            isSuperseded = { requests.get() != 5L },
            startCore = {
                attempts.incrementAndGet()
                throw IllegalStateException("port still busy")
            },
            onAttemptFailed = { _, _ -> },
            sleep = { delayMs ->
                sleeps += delayMs
                requests.incrementAndGet() // Disconnect arrives during backoff
            },
        )
        assertEquals(CoreResetRestartResult.Superseded(coreStarted = false), midBackoffResult)
        assertEquals(1, attempts.get())
        assertEquals(listOf(750L), sleeps)
    }

    @Test
    fun `runCoreResetRestartAttempts flags coreStarted when superseded while startCore succeeded`() = runBlocking {
        val requests = AtomicLong(10)
        val result = runCoreResetRestartAttempts(
            maxAttempts = 4,
            backoffMillis = longArrayOf(10L),
            isSuperseded = { requests.get() != 10L },
            startCore = {
                // Simulate Disconnect arriving while XrayCore.start() was executing and succeeding.
                requests.incrementAndGet()
            },
            onAttemptFailed = { _, _ -> },
        )
        assertEquals(CoreResetRestartResult.Superseded(coreStarted = true), result)
    }

    @Test
    fun `runCoreResetRestartAttempts succeeds after transient failure and fails after maxAttempts`() = runBlocking {
        val transientAttempts = AtomicInteger(0)
        val sleeps = mutableListOf<Long>()
        val ok = runCoreResetRestartAttempts(
            maxAttempts = 4,
            backoffMillis = longArrayOf(100L, 200L, 400L),
            isSuperseded = { false },
            startCore = {
                if (transientAttempts.incrementAndGet() < 3) {
                    throw IllegalStateException("busy")
                }
            },
            onAttemptFailed = { _, _ -> },
            sleep = { sleeps += it },
        )
        assertEquals(CoreResetRestartResult.Succeeded, ok)
        assertEquals(3, transientAttempts.get())
        assertEquals(listOf(100L, 200L), sleeps)

        val failAttempts = AtomicInteger(0)
        val failed = runCoreResetRestartAttempts(
            maxAttempts = 3,
            backoffMillis = longArrayOf(50L, 100L),
            isSuperseded = { false },
            startCore = {
                failAttempts.incrementAndGet()
                throw IllegalStateException("permanent failure")
            },
            onAttemptFailed = { _, _ -> },
            sleep = {},
        )
        assertTrue(failed is CoreResetRestartResult.Failed)
        assertEquals(3, (failed as CoreResetRestartResult.Failed).attempts)
        assertEquals("permanent failure", failed.error.message)
    }
}
