package com.mydrop.vpn.tv

import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.CountryFilterMode
import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.PingMode
import com.mydrop.vpn.core.model.Protocol
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.ServerSort
import com.mydrop.vpn.core.model.SettingsMode
import com.mydrop.vpn.data.FilteredPingCoordinator
import com.mydrop.vpn.vpn.SplitTunnelUidPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvServerFilterAndSettingsTest {

    private fun node(
        id: String,
        name: String,
        protocol: Protocol = Protocol.VLESS,
        subscriptionId: String? = "sub-1",
    ): ProxyNode {
        val settings: ProxySettings = when (protocol) {
            Protocol.VLESS -> ProxySettings.Vless("11111111-2222-3333-4444-555555555555")
            Protocol.TROJAN -> ProxySettings.Trojan("secret")
            Protocol.HYSTERIA2 -> ProxySettings.Hysteria2("pass")
            Protocol.WIREGUARD -> ProxySettings.WireGuard(
                privateKey = "priv",
                peerPublicKey = "pub",
                localAddresses = listOf("10.0.0.2/32"),
            )
            else -> ProxySettings.Vless("11111111-2222-3333-4444-555555555555")
        }
        return ProxyNode(
            id = id,
            name = name,
            server = "203.0.113.10",
            port = 443,
            settings = settings,
            subscriptionId = subscriptionId,
        )
    }

    @Test
    fun `TvServerFilter applies protocol and country Include and Exclude filters`() {
        val nodes = listOf(
            node("de-vless", "🇩🇪 Germany #1", Protocol.VLESS),
            node("de-hy2", "🇩🇪 Germany #2", Protocol.HYSTERIA2),
            node("nl-vless", "🇳🇱 Netherlands #1", Protocol.VLESS),
            node("us-trojan", "🇺🇸 USA #1", Protocol.TROJAN),
            node("manual", "Custom Direct", Protocol.VLESS, subscriptionId = null),
        )

        val includeDeVless = AppSettings(
            serverFilterProtocols = setOf(Protocol.VLESS),
            serverFilterCountries = setOf("DE"),
            serverFilterCountryMode = CountryFilterMode.Include,
        )
        assertEquals(
            listOf("de-vless"),
            TvServerFilter.apply(nodes, emptyMap(), includeDeVless).map { it.id },
        )

        val excludeDe = AppSettings(
            serverFilterCountries = setOf("DE"),
            serverFilterCountryMode = CountryFilterMode.Exclude,
        )
        assertEquals(
            listOf("nl-vless", "us-trojan", "manual"),
            TvServerFilter.apply(nodes, emptyMap(), excludeDe).map { it.id },
        )

        // Stale persisted filters that no longer match any available protocol/country dissolve safely.
        val stale = AppSettings(
            serverFilterProtocols = setOf(Protocol.WIREGUARD),
            serverFilterCountries = setOf("JP"),
        )
        val resolved = TvServerFilter.resolve(nodes, stale)
        assertTrue(resolved.activeProtocols.isEmpty())
        assertTrue(resolved.activeCountries.isEmpty())
        assertFalse(resolved.hasActiveFilters)
        assertEquals(nodes.map { it.id }, TvServerFilter.apply(nodes, emptyMap(), stale).map { it.id })
    }

    @Test
    fun `TvServerFilter sorts by Default, Latency, Name, and Protocol`() {
        val nodes = listOf(
            node("n1", "Charlie", Protocol.TROJAN),
            node("n2", "alpha", Protocol.VLESS),
            node("n3", "Bravo", Protocol.HYSTERIA2),
            node("n4", "Delta", Protocol.VLESS),
        )
        val latencies = mapOf(
            "n1" to LatencyResult("n1", 0, 1_000L, failed = true),
            "n2" to LatencyResult("n2", 180, 1_000L, failed = false),
            "n3" to LatencyResult("n3", 45, 1_000L, failed = false),
            // n4 unmeasured
        )

        assertEquals(
            listOf("n1", "n2", "n3", "n4"),
            TvServerFilter.sortNodes(nodes, latencies, ServerSort.Default).map { it.id },
        )
        assertEquals(
            listOf("n3", "n2", "n4", "n1"),
            TvServerFilter.sortNodes(nodes, latencies, ServerSort.Latency).map { it.id },
        )
        assertEquals(
            listOf("n2", "n3", "n1", "n4"),
            TvServerFilter.sortNodes(nodes, latencies, ServerSort.Name).map { it.id },
        )
        assertEquals(
            listOf("n3", "n1", "n2", "n4"),
            TvServerFilter.sortNodes(nodes, latencies, ServerSort.Protocol).map { it.id },
        )
    }

    @Test
    fun `TvServerFilter nextSort cycles Default to Latency to Name to Default`() {
        assertEquals(ServerSort.Latency, TvServerFilter.nextSort(ServerSort.Default))
        assertEquals(ServerSort.Name, TvServerFilter.nextSort(ServerSort.Latency))
        assertEquals(ServerSort.Default, TvServerFilter.nextSort(ServerSort.Name))
        assertEquals(ServerSort.Default, TvServerFilter.nextSort(ServerSort.Protocol))
    }

    @Test
    fun `TvServerFilter extracts protocol and subscription country facets accurately`() {
        val nodes = listOf(
            node("1", "🇩🇪 DE 1", Protocol.VLESS, "sub-1"),
            node("2", "🇩🇪 DE 2", Protocol.HYSTERIA2, "sub-1"),
            node("3", "🇳🇱 NL 1", Protocol.VLESS, "sub-1"),
            node("4", "🇯🇵 Manual JP", Protocol.VLESS, subscriptionId = null),
        )

        val protocols = TvServerFilter.extractProtocolFacets(nodes).associate { it.protocol to it.count }
        assertEquals(mapOf(Protocol.VLESS to 3, Protocol.HYSTERIA2 to 1), protocols)

        val countries = TvServerFilter.extractCountryFacets(nodes)
        assertEquals(listOf("DE", "NL"), countries.map { it.code })
        assertEquals(listOf(2, 1), countries.map { it.count })
        assertTrue(countries.all { it.flag.isNotEmpty() })
    }

    @Test
    fun `TvSettingsValidation enforces MTU 1280 to 9000 and probe timeout 1000 to 30000`() {
        assertNull(TvSettingsValidation.parseMtu("576"))
        assertNull(TvSettingsValidation.parseMtu("1279"))
        assertEquals(1280, TvSettingsValidation.parseMtu("1280"))
        assertEquals(1500, TvSettingsValidation.parseMtu(" 1500 "))
        assertEquals(9000, TvSettingsValidation.parseMtu("9000"))
        assertNull(TvSettingsValidation.parseMtu("9001"))
        assertNull(TvSettingsValidation.parseMtu("abc"))

        assertNull(TvSettingsValidation.parseProbeTimeoutMillis("500"))
        assertNull(TvSettingsValidation.parseProbeTimeoutMillis("999"))
        assertEquals(1000, TvSettingsValidation.parseProbeTimeoutMillis("1000"))
        assertEquals(5000, TvSettingsValidation.parseProbeTimeoutMillis("5000"))
        assertEquals(30000, TvSettingsValidation.parseProbeTimeoutMillis("30000"))
        assertNull(TvSettingsValidation.parseProbeTimeoutMillis("30001"))
        assertNull(TvSettingsValidation.parseProbeTimeoutMillis(""))

        assertTrue(TvSettingsValidation.isValidDohUrl("https://1.1.1.1/dns-query"))
        assertFalse(TvSettingsValidation.isValidDohUrl("http://1.1.1.1/dns-query"))
        assertFalse(TvSettingsValidation.isValidDohUrl("https://127.0.0.1/dns-query"))
        assertFalse(TvSettingsValidation.isValidDohUrl("   "))

        assertTrue(TvSettingsValidation.isValidProbeUrl("http://cp.cloudflare.com/generate_204"))
        assertTrue(TvSettingsValidation.isValidProbeUrl("https://www.gstatic.com/generate_204"))
        assertFalse(TvSettingsValidation.isValidProbeUrl("ftp://example.com"))
        assertFalse(TvSettingsValidation.isValidProbeUrl(""))
    }

    @Test
    fun `SettingsMode defaults to Simple and switches cleanly to Advanced`() {
        val defaults = AppSettings()
        assertEquals(SettingsMode.Simple, defaults.settingsMode)
        val advanced = defaults.copy(settingsMode = SettingsMode.Advanced)
        assertEquals(SettingsMode.Advanced, advanced.settingsMode)
    }

    @Test
    fun `TV split tunnel app filter hides system apps unless enabled or already selected`() {
        val apps = listOf(
            TvInstalledApp("com.example.youtube", "YouTube", isSystem = false),
            TvInstalledApp("com.android.tv.settings", "Settings", isSystem = true),
            TvInstalledApp("com.google.android.katniss", "Assistant", isSystem = true),
        )

        assertEquals(
            listOf("com.example.youtube"),
            filterVisibleTvApps(apps, showSystem = false, selectedPackages = emptySet()).map { it.packageName },
        )
        assertEquals(
            listOf("com.example.youtube", "com.android.tv.settings"),
            filterVisibleTvApps(
                apps,
                showSystem = false,
                selectedPackages = setOf("com.android.tv.settings"),
            ).map { it.packageName },
        )
        assertEquals(
            apps.map { it.packageName },
            filterVisibleTvApps(apps, showSystem = true, selectedPackages = emptySet()).map { it.packageName },
        )

        assertFalse(isTvSplitTunnelSelectable("com.mydrop.vpn.tv", "com.mydrop.vpn.tv"))
        SplitTunnelUidPolicy.ALWAYS_OUTSIDE_PACKAGES.forEach { pkg ->
            assertFalse(isTvSplitTunnelSelectable(pkg, "com.mydrop.vpn.tv"))
        }
        assertTrue(isTvSplitTunnelSelectable("com.example.youtube", "com.mydrop.vpn.tv"))
    }

    @Test
    fun `TvDestination includes Speed tab and preserves Connect first`() {
        assertEquals(
            listOf(
                TvDestination.Connect,
                TvDestination.Servers,
                TvDestination.Speed,
                TvDestination.Subscriptions,
                TvDestination.Settings,
            ),
            TvDestination.entries,
        )
    }

    @Test
    fun `Batched FilteredPingCoordinator flushes partial results and clears pingingNodeIds on cancel`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val recorded = mutableListOf<LatencyResult>()
                val coordinator = FilteredPingCoordinator.batched(
                    scope = scope,
                    recordLatencies = { batch -> recorded += batch },
                    batchWindowMillis = 60_000L,
                    maxBatchSize = 32,
                )
                val n1 = node("tv-a", "🇩🇪 A")
                val n2 = node("tv-b", "🇳🇱 B")
                val firstDone = CompletableDeferred<Unit>()
                val hold = CompletableDeferred<Unit>()

                val job = coordinator.ping(
                    nodes = listOf(n1, n2),
                    mode = PingMode.Tcp,
                    measure = { targets, _, onResult ->
                        onResult(LatencyResult(targets[0].id, 25, 1_000L, false))
                        firstDone.complete(Unit)
                        hold.await()
                        emptyList()
                    },
                )
                assertNotNull(job)
                firstDone.await()
                assertEquals(setOf("tv-a", "tv-b"), coordinator.pingingNodeIds.value)

                job!!.cancel()
                job.join()

                assertEquals(listOf("tv-a"), recorded.map { it.nodeId })
                assertTrue(coordinator.pingingNodeIds.value.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `FilteredPingCoordinator cancel stops active continuation sweep and clears pingingNodeIds`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val coordinator = FilteredPingCoordinator.batched(
                    scope = scope,
                    recordLatencies = {},
                )
                val started = CompletableDeferred<Unit>()
                val hold = CompletableDeferred<Unit>()
                val job = coordinator.ping(
                    nodes = listOf(node("tv-1", "🇩🇪 1"), node("tv-2", "🇳🇱 2")),
                    mode = PingMode.Tcp,
                    measure = { _, _, _ ->
                        started.complete(Unit)
                        hold.await()
                        emptyList()
                    },
                )
                assertNotNull(job)
                started.await()
                assertTrue(coordinator.isRunning)
                assertEquals(setOf("tv-1", "tv-2"), coordinator.pingingNodeIds.value)

                coordinator.cancel()
                job!!.join()

                assertFalse(coordinator.isRunning)
                assertTrue(coordinator.pingingNodeIds.value.isEmpty())
            } finally {
                scope.cancel()
            }
        }
}
