package com.mydrop.vpn.data

import com.mydrop.vpn.core.format.Elapsed
import com.mydrop.vpn.core.format.elapsedSince
import com.mydrop.vpn.core.model.Subscription
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
class SubscriptionSchedulerTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class TestStrings : Strings() {
        override fun get(id: Int, vararg formatArgs: Any): String = "res#$id(${formatArgs.joinToString(",")})"
        override fun plural(id: Int, count: Int): String = "$count"
    }

    private fun startFakeSubscriptionServer(hits: AtomicInteger): HttpServer {
        val body = "vless://11111111-2222-3333-4444-555555555555@198.51.100.1:443?type=tcp&security=tls#TestServer\n"
            .toByteArray()
        return HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            createContext("/sub") { ex ->
                hits.incrementAndGet()
                ex.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
    }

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
    fun `periodic tick skips background fetch when shouldRunBackgroundTick is false and refreshes once active`() = runTest {
        val hits = AtomicInteger(0)
        val server = startFakeSubscriptionServer(hits)
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val schedulerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val dir = folder.newFolder()
            val strings = TestStrings()
            val logs = LogRepository(strings)
            val settings = SettingsRepository(dir, ioScope)
            settings.update {
                it.copy(
                    subscriptionAutoUpdate = true,
                    subscriptionUpdateOnStart = false,
                    subscriptionUpdateMinutes = 30,
                )
            }
            val profiles = ProfileRepository(dir, ioScope)
            profiles.addSubscription(
                Subscription(
                    id = "sub-1",
                    name = "Test",
                    url = "http://127.0.0.1:${server.address.port}/sub",
                    enabled = true,
                    userAgentOverride = "YumiTest/1.0",
                    lastUpdatedEpochMillis = System.currentTimeMillis() - 60 * 60_000L,
                ),
            )
            val service = SubscriptionService(logs = logs, strings = strings)
            val refresher = SubscriptionRefresher(profiles, service, logs, strings)
            val active = AtomicBoolean(false)

            val scheduler = SubscriptionScheduler(
                profiles = profiles,
                settings = settings,
                refresher = refresher,
                logs = logs,
                scope = schedulerScope,
                refreshOnStart = false,
                shouldRunBackgroundTick = { active.get() },
            )
            scheduler.start()

            // Several periodic minute ticks while cached (disconnected & backgrounded) must do zero fetches.
            advanceTimeBy(3 * 60_000L + 5_000L)
            runCurrent()
            Thread.sleep(50)
            assertEquals("cached background ticks must not fetch", 0, hits.get())

            // Becoming active allows the next periodic tick to refresh the overdue subscription.
            active.set(true)
            advanceTimeBy(60_000L)
            runCurrent()
            awaitCondition { hits.get() == 1 && profiles.state.value.nodes.isNotEmpty() }
            assertEquals(1, hits.get())
        } finally {
            schedulerScope.cancel()
            ioScope.cancel()
            server.stop(0)
        }
    }

    @Test
    fun `onBecameActive promptly refreshes overdue subscription without waiting for next tick`() = runTest {
        val hits = AtomicInteger(0)
        val server = startFakeSubscriptionServer(hits)
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val schedulerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val dir = folder.newFolder()
            val strings = TestStrings()
            val logs = LogRepository(strings)
            val settings = SettingsRepository(dir, ioScope)
            settings.update {
                it.copy(
                    subscriptionAutoUpdate = true,
                    subscriptionUpdateOnStart = false,
                    subscriptionUpdateMinutes = 30,
                )
            }
            val profiles = ProfileRepository(dir, ioScope)
            profiles.addSubscription(
                Subscription(
                    id = "sub-1",
                    name = "Test",
                    url = "http://127.0.0.1:${server.address.port}/sub",
                    enabled = true,
                    userAgentOverride = "YumiTest/1.0",
                    lastUpdatedEpochMillis = System.currentTimeMillis() - 45 * 60_000L,
                ),
            )
            val service = SubscriptionService(logs = logs, strings = strings)
            val refresher = SubscriptionRefresher(profiles, service, logs, strings)
            val active = AtomicBoolean(false)

            val scheduler = SubscriptionScheduler(
                profiles = profiles,
                settings = settings,
                refresher = refresher,
                logs = logs,
                scope = schedulerScope,
                refreshOnStart = false,
                shouldRunBackgroundTick = { active.get() },
            )

            // Calling onBecameActive while still inactive does nothing.
            scheduler.onBecameActive()
            runCurrent()
            Thread.sleep(50)
            assertEquals(0, hits.get())

            // Once VPN connects / app opens (active=true), onBecameActive refreshes immediately.
            active.set(true)
            scheduler.onBecameActive()
            runCurrent()
            awaitCondition { hits.get() == 1 && profiles.state.value.nodes.isNotEmpty() }
            assertEquals(1, hits.get())
        } finally {
            schedulerScope.cancel()
            ioScope.cancel()
            server.stop(0)
        }
    }

    @Test
    fun `startup refresh runs immediately even when subscription was updated seconds ago and periodic autoUpdate is off`() =
        runTest {
            val hits = AtomicInteger(0)
            val server = startFakeSubscriptionServer(hits)
            val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val schedulerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            try {
                val dir = folder.newFolder()
                val strings = TestStrings()
                val logs = LogRepository(strings)
                val settings = SettingsRepository(dir, ioScope)
                settings.update {
                    it.copy(
                        subscriptionAutoUpdate = false,
                        subscriptionUpdateOnStart = true,
                        subscriptionUpdateMinutes = 60,
                    )
                }
                val previousUpdatedAt = System.currentTimeMillis() - 10_000L
                val profiles = ProfileRepository(dir, ioScope)
                profiles.addSubscription(
                    Subscription(
                        id = "sub-1",
                        name = "Test",
                        url = "http://127.0.0.1:${server.address.port}/sub",
                        enabled = true,
                        userAgentOverride = "YumiTest/1.0",
                        lastUpdatedEpochMillis = previousUpdatedAt,
                    ),
                )
                val service = SubscriptionService(logs = logs, strings = strings)
                val refresher = SubscriptionRefresher(profiles, service, logs, strings)
                val now = AtomicLong(previousUpdatedAt + 10_000L)

                val scheduler = SubscriptionScheduler(
                    profiles = profiles,
                    settings = settings,
                    refresher = refresher,
                    logs = logs,
                    scope = schedulerScope,
                    refreshOnStart = false,
                    clock = { now.get() },
                )
                scheduler.start()
                runCurrent()

                awaitCondition {
                    hits.get() == 1 &&
                        (profiles.state.value.subscriptions.single().lastUpdatedEpochMillis ?: 0L) > previousUpdatedAt
                }
                val updatedAt = profiles.state.value.subscriptions.single().lastUpdatedEpochMillis
                assertEquals(Elapsed.JustNow, elapsedSince(updatedAt))

                // Periodic tick must NOT fetch while subscriptionAutoUpdate is false.
                advanceTimeBy(2 * 60_000L)
                runCurrent()
                Thread.sleep(50)
                assertEquals(1, hits.get())
            } finally {
                schedulerScope.cancel()
                ioScope.cancel()
                server.stop(0)
            }
        }

    @Test
    fun `cold start plus immediate onAppOpened deduplicates within window but refreshes again after dedupe window`() =
        runTest {
            val hits = AtomicInteger(0)
            val server = startFakeSubscriptionServer(hits)
            val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val schedulerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            try {
                val dir = folder.newFolder()
                val strings = TestStrings()
                val logs = LogRepository(strings)
                val settings = SettingsRepository(dir, ioScope)
                settings.update {
                    it.copy(
                        subscriptionAutoUpdate = false,
                        subscriptionUpdateOnStart = true,
                    )
                }
                val profiles = ProfileRepository(dir, ioScope)
                profiles.addSubscription(
                    Subscription(
                        id = "sub-1",
                        name = "Test",
                        url = "http://127.0.0.1:${server.address.port}/sub",
                        enabled = true,
                        userAgentOverride = "YumiTest/1.0",
                        lastUpdatedEpochMillis = System.currentTimeMillis() - 90_000L,
                    ),
                )
                val service = SubscriptionService(logs = logs, strings = strings)
                val refresher = SubscriptionRefresher(profiles, service, logs, strings)
                val now = AtomicLong(1_000_000L)

                val scheduler = SubscriptionScheduler(
                    profiles = profiles,
                    settings = settings,
                    refresher = refresher,
                    logs = logs,
                    scope = schedulerScope,
                    refreshOnStart = false,
                    clock = { now.get() },
                )
                scheduler.start()
                runCurrent()
                awaitCondition { hits.get() == 1 }

                // Immediate Activity.onCreate -> onAppOpened during the same cold launch must not double-fetch.
                now.addAndGet(500L)
                scheduler.onAppOpened()
                runCurrent()
                Thread.sleep(50)
                assertEquals("Same-launch onAppOpened must deduplicate", 1, hits.get())

                // Reopening the app after the short in-process dedupe window refreshes immediately.
                now.addAndGet(SubscriptionScheduler.STARTUP_DEDUPE_MILLIS)
                scheduler.onAppOpened()
                runCurrent()
                awaitCondition { hits.get() == 2 }
                assertEquals(2, hits.get())
            } finally {
                schedulerScope.cancel()
                ioScope.cancel()
                server.stop(0)
            }
        }

    @Test
    fun `startup refresh stays idle when subscriptionUpdateOnStart and refreshOnStart are both false`() =
        runTest {
            val hits = AtomicInteger(0)
            val server = startFakeSubscriptionServer(hits)
            val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val schedulerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            try {
                val dir = folder.newFolder()
                val strings = TestStrings()
                val logs = LogRepository(strings)
                val settings = SettingsRepository(dir, ioScope)
                settings.update {
                    it.copy(
                        subscriptionAutoUpdate = true,
                        subscriptionUpdateOnStart = false,
                        subscriptionUpdateMinutes = 60,
                    )
                }
                val profiles = ProfileRepository(dir, ioScope)
                profiles.addSubscription(
                    Subscription(
                        id = "sub-1",
                        name = "Test",
                        url = "http://127.0.0.1:${server.address.port}/sub",
                        enabled = true,
                        userAgentOverride = "YumiTest/1.0",
                        lastUpdatedEpochMillis = System.currentTimeMillis() - 10 * 60_000L,
                    ),
                )
                val service = SubscriptionService(logs = logs, strings = strings)
                val refresher = SubscriptionRefresher(profiles, service, logs, strings)

                val scheduler = SubscriptionScheduler(
                    profiles = profiles,
                    settings = settings,
                    refresher = refresher,
                    logs = logs,
                    scope = schedulerScope,
                    refreshOnStart = false,
                )
                scheduler.start()
                scheduler.onAppOpened()
                runCurrent()
                Thread.sleep(50)
                assertEquals(0, hits.get())
            } finally {
                schedulerScope.cancel()
                ioScope.cancel()
                server.stop(0)
            }
        }
}
