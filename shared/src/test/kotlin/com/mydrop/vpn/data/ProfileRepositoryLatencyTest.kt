package com.mydrop.vpn.data

import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.Subscription
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileRepositoryLatencyTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun <T> withScope(block: (CoroutineScope) -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            return block(scope)
        } finally {
            scope.cancel()
        }
    }

    private fun awaitFile(file: File, predicate: (String) -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            val content = runCatching { if (file.exists()) file.readText() else null }.getOrNull()
            if (content != null && predicate(content)) return
            Thread.sleep(20)
        }
        val last = runCatching { if (file.exists()) file.readText() else "(missing)" }.getOrDefault("(unreadable)")
        throw AssertionError("file never reached expected state; last=$last")
    }

    private fun node(id: String) = ProxyNode(
        id = id,
        name = id,
        server = "198.51.100.1",
        port = 443,
        settings = ProxySettings.Vless("11111111-2222-3333-4444-555555555555"),
    )

    @Test
    fun `latency writes update in-memory state synchronously while debouncing disk persistence, and structural edits flush immediately`() =
        withScope { scope ->
            val dir = folder.newFolder()
            val file = File(dir, "profiles.json")
            val repo = ProfileRepository(
                filesDir = dir,
                scope = scope,
                saveDebounceMillis = 60_000L,
            )

            // Latency updates are immediately visible in memory (required by TunnelLauncher.fastestNode)
            // without immediately writing profiles.json on every result.
            repo.recordLatency(LatencyResult("n1", 42, 1_000L, false))
            assertEquals(42, repo.state.value.latencies["n1"]?.millis)
            Thread.sleep(100)
            assertFalse("Debounced latency write must not hit disk immediately", file.exists())

            // Empty batch is a true no-op.
            val beforeEmpty = repo.state.value
            repo.recordLatencies(emptyList())
            assertSame(beforeEmpty, repo.state.value)

            // Batched 500-node latency write merges cleanly in memory.
            val batch = (0 until 500).map { i -> LatencyResult("srv-$i", 10 + i, 2_000L, false) }
            repo.recordLatencies(batch)
            assertEquals(501, repo.state.value.latencies.size)
            assertEquals(509, repo.state.value.latencies["srv-499"]?.millis)
            Thread.sleep(100)
            assertFalse("Batched latency write remains debounced until window or flush", file.exists())

            // Structural edit flushes urgently to disk immediately (carrying the accumulated latencies too).
            repo.addNodes(listOf(node("n1")))
            awaitFile(file) { it.contains("\"srv-499\"") && it.contains("\"n1\"") }

            // Explicit flush persists subsequent latency writes immediately.
            repo.recordLatency(LatencyResult("n1", 77, 3_000L, false))
            assertEquals(77, repo.state.value.latencies["n1"]?.millis)
            repo.flush()
            awaitFile(file) { it.contains("\"millis\": 77") }
            assertTrue(file.exists())
        }

    @Test
    fun `applySubscriptionUpdate prunes retired latencies and preserves surviving nodes in O(N)`() =
        withScope { scope ->
            val dir = folder.newFolder()
            val repo = ProfileRepository(
                filesDir = dir,
                scope = scope,
                saveDebounceMillis = 60_000L,
            )
            val subId = "big-sub"
            repo.addSubscription(Subscription(id = subId, name = "Big", url = "https://example.com/big"))

            val initialNodes = (0 until 1_000).map { i ->
                node("srv-$i").copy(subscriptionId = subId)
            }
            repo.applySubscriptionUpdate(subId, initialNodes, null, null, null)
            repo.selectNode("srv-750")
            repo.recordLatencies(
                (0 until 1_000).map { i -> LatencyResult("srv-$i", 20 + i, 1_000L, false) },
            )

            // Replace first 500 nodes with new ids, keep 500..999.
            val refreshedNodes = (500 until 1_500).map { i ->
                node("srv-$i").copy(subscriptionId = subId)
            }
            val (added, removed) = repo.applySubscriptionUpdate(subId, refreshedNodes, null, null, null)

            assertEquals(500, added)
            assertEquals(500, removed)
            assertEquals("srv-750", repo.state.value.selectedNodeId)
            assertEquals(500, repo.state.value.latencies.size)
            assertFalse(repo.state.value.latencies.containsKey("srv-499"))
            assertEquals(520, repo.state.value.latencies["srv-500"]?.millis)
            assertEquals(1019, repo.state.value.latencies["srv-999"]?.millis)
        }
}
