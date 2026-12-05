package com.mydrop.vpn.ui.screens.remote

import com.mydrop.vpn.core.model.CustomRules
import com.mydrop.vpn.core.model.PingMode
import com.mydrop.vpn.core.model.Protocol
import com.mydrop.vpn.core.model.SettingsMode
import com.mydrop.vpn.core.model.SplitTunnelMode
import com.mydrop.vpn.remote.RemoteApp
import com.mydrop.vpn.remote.RemoteCommand
import com.mydrop.vpn.remote.RemoteNode
import com.mydrop.vpn.remote.RemoteSettingsPatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteSettingsHelpersTest {

    @Test
    fun `filterRemoteApps filters system apps, searches label and package, and sorts user apps first`() {
        val apps = listOf(
            RemoteApp("com.google.android.gms", "Google Play services", system = true),
            RemoteApp("com.google.android.youtube.tv", "YouTube", system = false),
            RemoteApp("com.netflix.ninja", "Netflix", system = false),
            RemoteApp("com.android.vending", "Google Play Store", system = true),
        )

        val userOnly = filterRemoteApps(apps, query = "", showSystem = false)
        assertEquals(listOf("com.netflix.ninja", "com.google.android.youtube.tv"), userOnly.map { it.packageName })

        val withSystem = filterRemoteApps(apps, query = "", showSystem = true)
        assertEquals(
            listOf(
                "com.netflix.ninja",
                "com.google.android.youtube.tv",
                "com.google.android.gms",
                "com.android.vending",
            ),
            withSystem.map { it.packageName },
        )

        val byPackage = filterRemoteApps(apps, query = "vending", showSystem = true)
        assertEquals(listOf("com.android.vending"), byPackage.map { it.packageName })

        val byLabel = filterRemoteApps(apps, query = "tube", showSystem = false)
        assertEquals(listOf("com.google.android.youtube.tv"), byLabel.map { it.packageName })
    }

    @Test
    fun `effectiveSplitTunnelCount intersects with reported apps and falls back when apps list is empty`() {
        val apps = listOf(
            RemoteApp("com.google.android.youtube.tv", "YouTube", system = false),
            RemoteApp("ru.kinopoisk", "Кинопоиск", system = false),
        )
        val selected = setOf("ru.kinopoisk", "com.uninstalled.app")

        assertEquals(1, effectiveSplitTunnelCount(selected, apps))
        assertEquals(2, effectiveSplitTunnelCount(selected, emptyList()))
    }

    @Test
    fun `filterRemoteFailoverNodes and effectiveFailoverPoolCount match name, group, and protocol`() {
        val nodes = listOf(
            RemoteNode("de-1", "Germany Berlin", group = "Primary", protocol = Protocol.VLESS),
            RemoteNode("fi-1", "Finland Helsinki", group = "Edge", protocol = Protocol.HYSTERIA2),
            RemoteNode("nl-1", "Netherlands", group = "Primary", protocol = Protocol.TROJAN),
        )

        assertEquals(listOf("fi-1"), filterRemoteFailoverNodes(nodes, "hysteria").map { it.id })
        assertEquals(listOf("de-1", "nl-1"), filterRemoteFailoverNodes(nodes, "primary").map { it.id })
        assertEquals(1, effectiveFailoverPoolCount(setOf("de-1", "gone-id"), nodes))
        assertEquals(2, effectiveFailoverPoolCount(setOf("de-1", "gone-id"), emptyList()))
    }

    @Test
    fun `addRemoteCustomRule normalizes entries, avoids cross-bucket duplicates, and rejects invalid input`() {
        val step1 = addRemoteCustomRule(CustomRules(), CustomRules.Action.Proxy, "https://YouTube.com/watch?v=1")
        assertNotNull(step1)
        assertEquals(listOf("domain:youtube.com"), step1!!.proxy)

        val step2 = addRemoteCustomRule(step1, CustomRules.Action.Direct, "youtube.com")
        assertNotNull(step2)
        assertTrue(step2!!.proxy.isEmpty())
        assertEquals(listOf("domain:youtube.com"), step2.direct)

        val step3 = addRemoteCustomRule(step2, CustomRules.Action.Block, "geosite:category-ads-all")
        assertNotNull(step3)
        assertEquals(listOf("geosite:category-ads-all"), step3!!.block)

        assertNull(addRemoteCustomRule(step3, CustomRules.Action.Block, "not a valid host"))

        assertEquals(null to "youtube.com", splitRemoteRuleEntry("domain:youtube.com"))
        assertEquals("geosite" to "category-ads-all", splitRemoteRuleEntry("geosite:category-ads-all"))
        assertEquals(null to "1.2.3.0/24", splitRemoteRuleEntry("1.2.3.0/24"))
    }

    @Test
    fun `MTU and probe timeout validators enforce exact bounds`() {
        assertFalse(isValidRemoteMtu("1279"))
        assertTrue(isValidRemoteMtu("1280"))
        assertTrue(isValidRemoteMtu("9000"))
        assertFalse(isValidRemoteMtu("9001"))
        assertFalse(isValidRemoteMtu(""))

        assertFalse(isValidRemoteProbeTimeout("500"))
        assertFalse(isValidRemoteProbeTimeout("999"))
        assertTrue(isValidRemoteProbeTimeout("1000"))
        assertTrue(isValidRemoteProbeTimeout("30000"))
        assertFalse(isValidRemoteProbeTimeout("30001"))
        assertFalse(isValidRemoteProbeTimeout("abc"))
    }

    @Test
    fun `DebugRemoteSandbox applies all new RemoteSettingsPatch fields and caches TV apps`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val sandbox = DebugRemoteSandbox(scope)
            val initial = sandbox.state.value
            assertTrue(initial.apps.isNotEmpty())
            assertTrue(initial.apps.any { it.system })
            assertTrue(initial.apps.any { !it.system })

            val newRules = CustomRules(
                proxy = listOf("domain:example.com"),
                direct = listOf("geosite:category-ru"),
                block = listOf("domain:ads.example"),
            )
            sandbox.send(
                RemoteCommand.UpdateSettings(
                    RemoteSettingsPatch(
                        amoled = false,
                        settingsMode = SettingsMode.Simple,
                        subscriptionUpdateOnStart = false,
                        autoFailover = true,
                        returnHome = false,
                        failoverNodeIds = setOf("demo-de-1", "demo-fi-1"),
                        splitTunnelMode = SplitTunnelMode.AllowList,
                        splitTunnelPackages = setOf("com.google.android.youtube.tv"),
                        customRules = newRules,
                        resolveServerAddress = false,
                        resolveDohUrl = "https://dns.quad9.net/dns-query",
                        mtu = 1400,
                        pingMode = PingMode.Median,
                        probeUrl = "https://connectivitycheck.gstatic.com/generate_204",
                        probeTimeoutMillis = 4500,
                    ),
                ),
            )

            val updated = sandbox.state.value.snapshot?.settings
            assertNotNull(updated)
            assertEquals(false, updated!!.amoled)
            assertEquals(SettingsMode.Simple, updated.settingsMode)
            assertEquals(false, updated.subscriptionUpdateOnStart)
            assertEquals(true, updated.autoFailover)
            assertEquals(false, updated.returnHome)
            assertEquals(setOf("demo-de-1", "demo-fi-1"), updated.failoverNodeIds)
            assertEquals(SplitTunnelMode.AllowList, updated.splitTunnelMode)
            assertEquals(setOf("com.google.android.youtube.tv"), updated.splitTunnelPackages)
            assertEquals(newRules, updated.customRules)
            assertEquals(false, updated.resolveServerAddress)
            assertEquals("https://dns.quad9.net/dns-query", updated.resolveDohUrl)
            assertEquals(1400, updated.mtu)
            assertEquals(PingMode.Median, updated.pingMode)
            assertEquals("https://connectivitycheck.gstatic.com/generate_204", updated.probeUrl)
            assertEquals(4500, updated.probeTimeoutMillis)

            // Invalid MTU / probe timeout / DoH URL / probe URL are rejected, keeping previous values.
            sandbox.send(
                RemoteCommand.UpdateSettings(
                    RemoteSettingsPatch(
                        mtu = 576,
                        probeTimeoutMillis = 500,
                        resolveDohUrl = "http://127.0.0.1/dns-query",
                        probeUrl = "not-a-url",
                    ),
                ),
            )
            val afterInvalid = sandbox.state.value.snapshot!!.settings!!
            assertEquals(1400, afterInvalid.mtu)
            assertEquals(4500, afterInvalid.probeTimeoutMillis)
            assertEquals("https://dns.quad9.net/dns-query", afterInvalid.resolveDohUrl)
            assertEquals("https://connectivitycheck.gstatic.com/generate_204", afterInvalid.probeUrl)
        } finally {
            scope.cancel()
        }
    }
}
