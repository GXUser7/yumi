package com.mydrop.vpn.remote

import com.mydrop.vpn.core.model.AppLanguage
import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.CustomRules
import com.mydrop.vpn.core.model.FragmentMode
import com.mydrop.vpn.core.model.FragmentScope
import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.Palette
import com.mydrop.vpn.core.model.PingMode
import com.mydrop.vpn.core.model.ProbeTargets
import com.mydrop.vpn.core.model.Protocol
import com.mydrop.vpn.core.model.RoutingMode
import com.mydrop.vpn.core.model.SettingsMode
import com.mydrop.vpn.core.model.SplitTunnelMode
import com.mydrop.vpn.core.model.SubscriptionUserInfo
import com.mydrop.vpn.core.model.ThemeMode
import com.mydrop.vpn.core.model.TlsFingerprintOverride
import com.mydrop.vpn.core.model.Visualizer
import com.mydrop.vpn.data.RemoteConsoleState
import com.mydrop.vpn.data.RemoteLinkState
import com.mydrop.vpn.data.applyRemoteSettingsPatch
import com.mydrop.vpn.data.mergeRemoteSnapshot
import com.mydrop.vpn.data.sanitizeCustomRules
import com.mydrop.vpn.data.toRemoteSettings
import com.mydrop.vpn.vpn.SplitTunnelUidPolicy
import javax.crypto.AEADBadTagException
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The remote's wire, tested where it is pure.
 *
 * Sockets and the network are not here — those need two devices and a router that behaves. What is
 * here is every claim the protocol makes about who can read what: that a stranger cannot open a
 * frame, that yesterday's frame cannot be played back today, and that a frame the television sent
 * cannot be played back at it as though a phone had sent it.
 */
class RemoteProtocolTest {

    private fun invite(host: PublicPair = keys()) = RemoteInvite(
        version = REMOTE_VERSION,
        host = "192.168.0.14",
        port = REMOTE_PORT,
        code = RemoteCrypto.token(),
        hostPublicKey = RemoteCrypto.encode(host.publicKey),
        hostId = RemoteCrypto.token(12),
        hostName = "Yumi TV · Living room",
    )

    private class PublicPair(val pair: java.security.KeyPair) {
        val publicKey get() = pair.public
        val privateKey get() = pair.private
    }

    private fun keys() = PublicPair(RemoteCrypto.keyPair())

    @Test
    fun inviteRoundTripsThroughQrText() {
        val invite = invite()
        assertEquals(invite, RemoteInvite.decode(invite.encode()))
        // The code is a secret and travels in the QR by necessity; nothing else about the set does.
        assertTrue(invite.encode().startsWith("yumi://remote?"))
    }

    @Test
    fun subscriptionInviteIsNotMistakenForARemoteOne() {
        // The two codes live on two different screens of the same app, and the phone tells them
        // apart by the scheme's host alone — see MainViewModel.importText.
        assertNull(RemoteInvite.decode("yumi://pair?v=1&host=192.168.0.14&port=1&sid=x&key=x"))
        assertNull(RemoteInvite.decode("https://example.com"))
    }

    @Test
    fun futureVersionsAndShortCodesAreRejected() {
        val invite = invite()
        assertNull(RemoteInvite.decode(invite.encode().replace("v=1", "v=2")))
        assertNull(RemoteInvite.decode(invite.copy(code = "c2hvcnQ").encode()))
    }

    @Test
    fun bothEndsDeriveTheSameKeyFromTheCodeAndTheSetsOwnKey() {
        val host = keys()
        val invite = invite(host)
        val phone = keys()
        val sessionId = RemoteCrypto.token()

        val fromPhone = RemoteCrypto.sessionKey(phone.privateKey, host.publicKey, invite.code, sessionId)
        val fromTv = RemoteCrypto.sessionKey(host.privateKey, phone.publicKey, invite.code, sessionId)
        assertTrue(fromPhone.contentEquals(fromTv))
    }

    @Test
    fun aPhoneWithoutTheSecretCannotOpenAnything() {
        val host = keys()
        val phone = keys()
        val sessionId = RemoteCrypto.token()
        val real = RemoteCrypto.sessionKey(phone.privateKey, host.publicKey, "the-code", sessionId)
        val guessed = RemoteCrypto.sessionKey(phone.privateKey, host.publicKey, "another-code", sessionId)
        assertFalse(real.contentEquals(guessed))

        val sealed = RemoteCrypto.seal(
            "hello".toByteArray(),
            real,
            RemoteCrypto.aad(sessionId, fromPhone = true, counter = 0),
        )
        assertThrows(AEADBadTagException::class.java) {
            RemoteCrypto.open(sealed, guessed, RemoteCrypto.aad(sessionId, fromPhone = true, counter = 0))
        }
    }

    @Test
    fun anImpostorOnThePortCannotBeTalkedTo() {
        // The set is authenticated by its long-lived key, so somebody answering on 47654 with a key
        // of their own derives a different session key even holding a valid code.
        val real = keys()
        val impostor = keys()
        val phone = keys()
        val sessionId = RemoteCrypto.token()
        val code = RemoteCrypto.token()
        assertFalse(
            RemoteCrypto.sessionKey(phone.privateKey, real.publicKey, code, sessionId)
                .contentEquals(
                    RemoteCrypto.sessionKey(phone.privateKey, impostor.publicKey, code, sessionId),
                ),
        )
    }

    @Test
    fun aFrameCannotBeReplayedOrReordered() {
        val key = ByteArray(32) { it.toByte() }
        val sessionId = RemoteCrypto.token()
        val command = RemoteCrypto.json.encodeToString<RemoteCommand>(RemoteCommand.Disconnect)
        val first = RemoteCrypto.seal(
            command.toByteArray(),
            key,
            RemoteCrypto.aad(sessionId, fromPhone = true, counter = 1),
        )

        // Arriving where it was expected: fine.
        assertEquals(
            command,
            RemoteCrypto.open(first, key, RemoteCrypto.aad(sessionId, fromPhone = true, counter = 1))
                .decodeToString(),
        )
        // The same frame offered again, where the receiver is now expecting the next one.
        assertThrows(AEADBadTagException::class.java) {
            RemoteCrypto.open(first, key, RemoteCrypto.aad(sessionId, fromPhone = true, counter = 2))
        }
        // And the same frame turned around, as though the set had sent it.
        assertThrows(AEADBadTagException::class.java) {
            RemoteCrypto.open(first, key, RemoteCrypto.aad(sessionId, fromPhone = false, counter = 1))
        }
    }

    @Test
    fun yesterdaysConversationDoesNotUnlockTodays() {
        val host = keys()
        val phone = keys()
        val code = RemoteCrypto.token()
        assertFalse(
            RemoteCrypto.sessionKey(phone.privateKey, host.publicKey, code, RemoteCrypto.token())
                .contentEquals(
                    RemoteCrypto.sessionKey(phone.privateKey, host.publicKey, code, RemoteCrypto.token()),
                ),
        )
    }

    @Test
    fun commandsAndSnapshotsSurviveTheWire() {
        val command: RemoteCommand = RemoteCommand.Select("node-17")
        assertEquals(
            command,
            RemoteCrypto.json.decodeFromString<RemoteCommand>(
                RemoteCrypto.json.encodeToString(command),
            ),
        )

        val snapshot = RemoteSnapshot(
            hostName = "Yumi TV",
            state = RemoteTunnelState.On,
            selectedNodeId = "node-17",
            connectedAtEpochMillis = 1_757_000_000_000L,
            downloadBytesPerSecond = 4_096,
            uploadBytesPerSecond = 512,
            nodesRevision = 42,
            nodes = listOf(RemoteNode("node-17", "🇳🇱 Amsterdam", "Provider", 38, false)),
        )
        assertEquals(
            snapshot,
            RemoteCrypto.json.decodeFromString<RemoteSnapshot>(
                RemoteCrypto.json.encodeToString(snapshot),
            ),
        )
    }

    @Test
    fun aSnapshotWithoutItsServerListIsStillASnapshot() {
        // Most snapshots leave the list out — see RemoteServer.pump — and the phone has to be able
        // to tell "no list this time" from "the set has no servers".
        val trimmed = RemoteSnapshot(nodesRevision = 42, nodes = null)
        val decoded = RemoteCrypto.json.decodeFromString<RemoteSnapshot>(
            RemoteCrypto.json.encodeToString(trimmed),
        )
        assertNull(decoded.nodes)
        assertNotEquals(emptyList<RemoteNode>(), decoded.nodes)
    }

    @Test
    fun `extended commands, subscriptions, settings, and nodes round-trip through wire json`() {
        val commands = listOf<RemoteCommand>(
            RemoteCommand.PingNodes(listOf("n1", "n2")),
            RemoteCommand.PingNode("n1"),
            RemoteCommand.AddSubscription("https://example.com/sub", "Quattro"),
            RemoteCommand.RefreshSubscription("sub-1"),
            RemoteCommand.RemoveSubscription("sub-1"),
            RemoteCommand.SetSubscriptionEnabled("sub-1", false),
            RemoteCommand.UpdateSettings(
                RemoteSettingsPatch(
                    visualizer = Visualizer.Planet,
                    themeMode = ThemeMode.Dark,
                    language = AppLanguage.Russian,
                    palette = Palette.Mint,
                    routingMode = RoutingMode.Global,
                    blockAds = true,
                    mtu = 1400,
                ),
            ),
        )
        for (cmd in commands) {
            val encoded = RemoteCrypto.json.encodeToString<RemoteCommand>(cmd)
            val decoded = RemoteCrypto.json.decodeFromString<RemoteCommand>(encoded)
            assertEquals(cmd, decoded)
        }

        val snapshot = RemoteSnapshot(
            hostName = "Yumi TV · Bedroom",
            state = RemoteTunnelState.On,
            selectedNodeId = "n1",
            nodesRevision = 9,
            nodes = listOf(
                RemoteNode(
                    id = "n1",
                    name = "🇩🇪 Germany",
                    group = "Provider",
                    latencyMillis = 42,
                    latencyFailed = false,
                    protocol = Protocol.HYSTERIA2,
                    badges = listOf("Auto ×3", "TLS", "gRPC"),
                    subscriptionId = "sub-1",
                    memberProtocols = listOf(Protocol.HYSTERIA2, Protocol.VLESS),
                ),
            ),
            pingingNodeIds = setOf("n2"),
            subscriptionsRevision = 5,
            subscriptions = listOf(
                RemoteSubscription(
                    id = "sub-1",
                    name = "Quattro",
                    remoteTitle = "Quattro VPN",
                    urlHost = "example.com",
                    enabled = true,
                    nodeCount = 12,
                    lastUpdatedEpochMillis = 1_757_000_000_000L,
                    userInfo = SubscriptionUserInfo(downloadBytes = 1024L, totalBytes = 4096L),
                    refreshing = false,
                ),
            ),
            settings = RemoteSettings(
                visualizer = Visualizer.Planet,
                palette = Palette.Mint,
                routingMode = RoutingMode.Global,
                blockAds = true,
                mtu = 1400,
            ),
        )
        val encodedSnap = RemoteCrypto.json.encodeToString(snapshot)
        assertEquals(snapshot, RemoteCrypto.json.decodeFromString<RemoteSnapshot>(encodedSnap))
    }

    @Test
    fun `legacy minimal v1 snapshot decodes with safe defaults`() {
        val legacyJson = """{"hostName":"Old TV","state":"On","nodesRevision":1,"nodes":[{"id":"1","name":"DE"}]}"""
        val decoded = RemoteCrypto.json.decodeFromString<RemoteSnapshot>(legacyJson)
        assertEquals("Old TV", decoded.hostName)
        assertEquals(RemoteTunnelState.On, decoded.state)
        assertNull(decoded.settings)
        assertNull(decoded.subscriptions)
        assertEquals(1, decoded.nodes?.size)
        assertEquals(Protocol.VLESS, decoded.nodes?.single()?.protocol)
    }

    @Test
    fun `remote settings and patch round-trip uTLS and fragment fields with legacy backward compat`() {
        val settings = RemoteSettings(
            tlsFingerprint = TlsFingerprintOverride.Firefox,
            fragmentMode = FragmentMode.TcpSegments,
            fragmentScope = FragmentScope.AllTcp,
            fragmentLength = "1-5",
            fragmentInterval = "2-8",
            fragmentMaxChunks = "12",
        )
        val encoded = RemoteCrypto.json.encodeToString(settings)
        val decoded = RemoteCrypto.json.decodeFromString(RemoteSettings.serializer(), encoded)
        assertEquals(settings, decoded)

        val patch = RemoteSettingsPatch(
            tlsFingerprint = TlsFingerprintOverride.Randomized,
            fragmentMode = FragmentMode.TlsHello,
            fragmentScope = FragmentScope.TlsOnly,
            fragmentLength = "10-20",
            fragmentInterval = "5-10",
            fragmentMaxChunks = "",
        )
        val encodedPatch = RemoteCrypto.json.encodeToString(patch)
        val decodedPatch = RemoteCrypto.json.decodeFromString(RemoteSettingsPatch.serializer(), encodedPatch)
        assertEquals(patch, decodedPatch)

        val legacy = RemoteCrypto.json.decodeFromString(
            RemoteSettings.serializer(),
            """{"routingMode":"Rules","mtu":1500}""",
        )
        assertEquals(TlsFingerprintOverride.Auto, legacy.tlsFingerprint)
        assertEquals(FragmentMode.Off, legacy.fragmentMode)
        assertEquals(FragmentScope.TlsAndReality, legacy.fragmentScope)
        assertEquals("10-20", legacy.fragmentLength)
        assertEquals("10-20", legacy.fragmentInterval)
        assertEquals("", legacy.fragmentMaxChunks)
    }

    @Test
    fun `tv parity remote settings, patch, and apps round-trip with legacy backward compat`() {
        val rules = CustomRules(
            proxy = listOf("domain:youtube.com", "geosite:openai"),
            direct = listOf("domain:gosuslugi.ru", "192.168.10.0/24"),
            block = listOf("geosite:category-ads-all"),
        )
        val settings = RemoteSettings(
            amoled = true,
            settingsMode = SettingsMode.Advanced,
            subscriptionUpdateOnStart = false,
            autoFailover = true,
            returnHome = false,
            failoverNodeIds = setOf("n1", "n2"),
            splitTunnelMode = SplitTunnelMode.AllowList,
            splitTunnelPackages = setOf("com.google.android.youtube.tv", "com.netflix.ninja"),
            customRules = rules,
            resolveServerAddress = false,
            resolveDohUrl = "https://dns.google/dns-query",
            pingMode = PingMode.Median,
            probeUrl = "https://cp.cloudflare.com/generate_204",
            probeTimeoutMillis = 8_000,
        )
        val decodedSettings = RemoteCrypto.json.decodeFromString(
            RemoteSettings.serializer(),
            RemoteCrypto.json.encodeToString(settings),
        )
        assertEquals(settings, decodedSettings)

        val patch = RemoteSettingsPatch(
            amoled = true,
            settingsMode = SettingsMode.Advanced,
            subscriptionUpdateOnStart = false,
            autoFailover = true,
            returnHome = false,
            failoverNodeIds = setOf("n1", "n2"),
            splitTunnelMode = SplitTunnelMode.BlockList,
            splitTunnelPackages = setOf("com.plexapp.android"),
            customRules = rules,
            resolveServerAddress = false,
            resolveDohUrl = "https://dns.google/dns-query",
            pingMode = PingMode.Tls,
            probeUrl = "https://connectivitycheck.gstatic.com/generate_204",
            probeTimeoutMillis = 12_000,
        )
        val decodedPatch = RemoteCrypto.json.decodeFromString(
            RemoteSettingsPatch.serializer(),
            RemoteCrypto.json.encodeToString(patch),
        )
        assertEquals(patch, decodedPatch)

        val apps = listOf(
            RemoteApp(packageName = "com.google.android.youtube.tv", label = "YouTube", system = false),
            RemoteApp(packageName = "com.android.vending", label = "Google Play Store", system = true),
        )
        val snapshot = RemoteSnapshot(
            hostName = "Yumi TV · Living room",
            state = RemoteTunnelState.On,
            appsRevision = 77,
            apps = apps,
            settings = settings,
        )
        val decodedSnapshot = RemoteCrypto.json.decodeFromString<RemoteSnapshot>(
            RemoteCrypto.json.encodeToString(snapshot),
        )
        assertEquals(snapshot, decodedSnapshot)

        val trimmedSnapshot = RemoteCrypto.json.decodeFromString<RemoteSnapshot>(
            RemoteCrypto.json.encodeToString(RemoteSnapshot(appsRevision = 77, apps = null)),
        )
        assertEquals(77, trimmedSnapshot.appsRevision)
        assertNull(trimmedSnapshot.apps)

        val legacySnapshot = RemoteCrypto.json.decodeFromString<RemoteSnapshot>(
            """{"hostName":"Old TV","state":"Off"}""",
        )
        assertEquals(0, legacySnapshot.appsRevision)
        assertNull(legacySnapshot.apps)

        val legacySettings = RemoteCrypto.json.decodeFromString(
            RemoteSettings.serializer(),
            """{"routingMode":"Rules","mtu":1500}""",
        )
        assertFalse(legacySettings.amoled)
        assertEquals(SettingsMode.Simple, legacySettings.settingsMode)
        assertTrue(legacySettings.subscriptionUpdateOnStart)
        assertFalse(legacySettings.autoFailover)
        assertTrue(legacySettings.returnHome)
        assertEquals(emptySet<String>(), legacySettings.failoverNodeIds)
        assertEquals(SplitTunnelMode.Off, legacySettings.splitTunnelMode)
        assertEquals(emptySet<String>(), legacySettings.splitTunnelPackages)
        assertEquals(CustomRules(), legacySettings.customRules)
        assertTrue(legacySettings.resolveServerAddress)
        assertEquals("https://1.1.1.1/dns-query", legacySettings.resolveDohUrl)
        assertEquals(PingMode.UrlTest, legacySettings.pingMode)
        assertEquals(ProbeTargets.DEFAULT_URL, legacySettings.probeUrl)
        assertEquals(LatencyResult.TIMEOUT_MILLIS, legacySettings.probeTimeoutMillis)
    }

    @Test
    fun `applyRemoteSettingsPatch enforces MTU 1280-9000, probe, DoH, customRules, failover, and splitTunnel validation`() {
        val base = AppSettings(mtu = 1500)

        // MTU below 1280 (including old lower bound 576) and above 9000 are rejected; 1280 & 9000 accepted.
        assertEquals(1500, applyRemoteSettingsPatch(base, RemoteSettingsPatch(mtu = 576)).mtu)
        assertEquals(1500, applyRemoteSettingsPatch(base, RemoteSettingsPatch(mtu = 1279)).mtu)
        assertEquals(1500, applyRemoteSettingsPatch(base, RemoteSettingsPatch(mtu = 9001)).mtu)
        assertEquals(1280, applyRemoteSettingsPatch(base, RemoteSettingsPatch(mtu = 1280)).mtu)
        assertEquals(9000, applyRemoteSettingsPatch(base, RemoteSettingsPatch(mtu = 9000)).mtu)

        // Probe timeout must be in 1000..30_000.
        assertEquals(base.probeTimeoutMillis, applyRemoteSettingsPatch(base, RemoteSettingsPatch(probeTimeoutMillis = 999)).probeTimeoutMillis)
        assertEquals(base.probeTimeoutMillis, applyRemoteSettingsPatch(base, RemoteSettingsPatch(probeTimeoutMillis = 500)).probeTimeoutMillis)
        assertEquals(base.probeTimeoutMillis, applyRemoteSettingsPatch(base, RemoteSettingsPatch(probeTimeoutMillis = 30_001)).probeTimeoutMillis)
        assertEquals(1_000, applyRemoteSettingsPatch(base, RemoteSettingsPatch(probeTimeoutMillis = 1_000)).probeTimeoutMillis)
        assertEquals(30_000, applyRemoteSettingsPatch(base, RemoteSettingsPatch(probeTimeoutMillis = 30_000)).probeTimeoutMillis)

        // Probe URL & DoH URL validation.
        assertEquals(base.probeUrl, applyRemoteSettingsPatch(base, RemoteSettingsPatch(probeUrl = "   ")).probeUrl)
        assertEquals(base.probeUrl, applyRemoteSettingsPatch(base, RemoteSettingsPatch(probeUrl = "ftp://example.com/204")).probeUrl)
        assertEquals(
            "https://example.com/generate_204",
            applyRemoteSettingsPatch(base, RemoteSettingsPatch(probeUrl = "  https://example.com/generate_204  ")).probeUrl,
        )
        assertEquals(base.resolveDohUrl, applyRemoteSettingsPatch(base, RemoteSettingsPatch(resolveDohUrl = "http://1.1.1.1/dns-query")).resolveDohUrl)
        assertEquals(base.resolveDohUrl, applyRemoteSettingsPatch(base, RemoteSettingsPatch(resolveDohUrl = "https://127.0.0.1/dns-query")).resolveDohUrl)
        assertEquals(base.resolveDohUrl, applyRemoteSettingsPatch(base, RemoteSettingsPatch(resolveDohUrl = "https://localhost/dns-query")).resolveDohUrl)
        assertEquals(
            "https://dns.google/dns-query",
            applyRemoteSettingsPatch(base, RemoteSettingsPatch(resolveDohUrl = "  https://dns.google/dns-query  ")).resolveDohUrl,
        )

        // Full patch application with sanitization of failoverNodeIds, splitTunnelPackages, and customRules.
        val updated = applyRemoteSettingsPatch(
            current = base,
            patch = RemoteSettingsPatch(
                amoled = true,
                settingsMode = SettingsMode.Advanced,
                subscriptionUpdateOnStart = false,
                autoFailover = true,
                returnHome = false,
                failoverNodeIds = setOf("n1", "  n2  ", "ghost", ""),
                splitTunnelMode = SplitTunnelMode.AllowList,
                splitTunnelPackages = setOf(
                    "com.netflix.ninja",
                    "com.mydrop.vpn.tv",
                    SplitTunnelUidPolicy.ALWAYS_OUTSIDE_PACKAGES.first(),
                    "bad package",
                    "",
                ),
                customRules = CustomRules(
                    proxy = listOf("https://YouTube.com/watch?v=1", "domain:youtube.com", "invalid rule with space"),
                    direct = listOf("youtube.com", "10.0.0.0/8", "geosite:ru"),
                    block = listOf("geosite:category-ads-all", "  "),
                ),
                resolveServerAddress = false,
                pingMode = PingMode.Tcp,
            ),
            knownNodeIds = setOf("n1", "n2", "n3"),
            ownPackageName = "com.mydrop.vpn.tv",
        )
        assertTrue(updated.amoled)
        assertEquals(SettingsMode.Advanced, updated.settingsMode)
        assertFalse(updated.subscriptionUpdateOnStart)
        assertTrue(updated.autoFailover)
        assertFalse(updated.returnHome)
        assertEquals(setOf("n1", "n2"), updated.failoverNodeIds)
        assertEquals(SplitTunnelMode.AllowList, updated.splitTunnelMode)
        assertEquals(setOf("com.netflix.ninja"), updated.splitTunnelPackages)
        assertEquals(
            CustomRules(
                proxy = listOf("domain:youtube.com"),
                direct = listOf("10.0.0.0/8", "geosite:ru"),
                block = listOf("geosite:category-ads-all"),
            ),
            updated.customRules,
        )
        assertFalse(updated.resolveServerAddress)
        assertEquals(PingMode.Tcp, updated.pingMode)

        // Empty customRules clears existing rules cleanly.
        assertEquals(
            CustomRules(),
            applyRemoteSettingsPatch(updated, RemoteSettingsPatch(customRules = CustomRules())).customRules,
        )
        assertEquals(
            CustomRules(proxy = listOf("domain:example.org"), direct = listOf("1.2.3.4")),
            sanitizeCustomRules(CustomRules(proxy = listOf("example.org"), direct = listOf("1.2.3.4", "example.org"))),
        )
    }

    @Test
    fun `AppSettings toRemoteSettings maps all TV remote fields`() {
        val settings = AppSettings(
            visualizer = Visualizer.Planet,
            themeMode = ThemeMode.Dark,
            language = AppLanguage.Russian,
            palette = Palette.Mint,
            amoled = true,
            settingsMode = SettingsMode.Advanced,
            autoConnectOnBoot = true,
            autoSelectFastest = true,
            subscriptionAutoUpdate = false,
            subscriptionUpdateOnStart = false,
            subscriptionUpdateMinutes = 120,
            autoFailover = true,
            returnHome = false,
            failoverNodeIds = setOf("a", "b"),
            routingMode = RoutingMode.Global,
            providerRouting = false,
            bypassLan = false,
            blockAds = true,
            blockQuic = false,
            splitTunnelMode = SplitTunnelMode.BlockList,
            splitTunnelPackages = setOf("com.netflix.ninja"),
            customRules = CustomRules(proxy = listOf("domain:example.com")),
            enableIpv6 = true,
            hijackDns = false,
            dnsFallback = false,
            remoteDns = "https://dns.google/dns-query",
            directDns = "1.1.1.1",
            resolveServerAddress = false,
            resolveDohUrl = "https://dns.quad9.net/dns-query",
            mtu = 1420,
            tlsFingerprint = TlsFingerprintOverride.Firefox,
            fragmentMode = FragmentMode.TlsHello,
            fragmentScope = FragmentScope.AllTcp,
            fragmentLength = "10-20",
            fragmentInterval = "5-10",
            fragmentMaxChunks = "8",
            pingMode = PingMode.Median,
            probeUrl = "https://cp.cloudflare.com/generate_204",
            probeTimeoutMillis = 7_500,
        )
        val remote = settings.toRemoteSettings()
        assertEquals(settings.amoled, remote.amoled)
        assertEquals(settings.settingsMode, remote.settingsMode)
        assertEquals(settings.subscriptionUpdateOnStart, remote.subscriptionUpdateOnStart)
        assertEquals(settings.autoFailover, remote.autoFailover)
        assertEquals(settings.returnHome, remote.returnHome)
        assertEquals(settings.failoverNodeIds, remote.failoverNodeIds)
        assertEquals(settings.splitTunnelMode, remote.splitTunnelMode)
        assertEquals(settings.splitTunnelPackages, remote.splitTunnelPackages)
        assertEquals(settings.customRules, remote.customRules)
        assertEquals(settings.resolveServerAddress, remote.resolveServerAddress)
        assertEquals(settings.resolveDohUrl, remote.resolveDohUrl)
        assertEquals(settings.pingMode, remote.pingMode)
        assertEquals(settings.probeUrl, remote.probeUrl)
        assertEquals(settings.probeTimeoutMillis, remote.probeTimeoutMillis)
        assertEquals(settings.mtu, remote.mtu)
    }

    @Test
    fun `RemoteConsole mergeRemoteSnapshot retains cached apps across partial snapshots`() {
        val bond = RemoteBond(
            hostId = "tv-1",
            hostName = "Living Room TV",
            hostPublicKey = "pub",
            peerId = "peer-1",
            secret = "sec",
        )
        val initialApps = listOf(
            RemoteApp("com.netflix.ninja", "Netflix", system = false),
            RemoteApp("com.android.vending", "Play Store", system = true),
        )
        val start = RemoteConsoleState(active = bond)

        val afterFull = mergeRemoteSnapshot(
            start,
            "tv-1",
            RemoteSnapshot(hostName = "Living Room TV", appsRevision = 10, apps = initialApps),
        )
        assertEquals(RemoteLinkState.Online, afterFull.link)
        assertEquals(initialApps, afterFull.apps)
        assertEquals(initialApps, afterFull.cachedApps["tv-1"])

        val afterPartial = mergeRemoteSnapshot(
            afterFull,
            "tv-1",
            RemoteSnapshot(hostName = "Living Room TV", appsRevision = 10, apps = null),
        )
        assertEquals(initialApps, afterPartial.apps)
        assertEquals(initialApps, afterPartial.cachedApps["tv-1"])

        val updatedApps = listOf(RemoteApp("com.plexapp.android", "Plex", system = false))
        val afterUpdate = mergeRemoteSnapshot(
            afterPartial,
            "tv-1",
            RemoteSnapshot(hostName = "Living Room TV", appsRevision = 11, apps = updatedApps),
        )
        assertEquals(updatedApps, afterUpdate.apps)
        assertEquals(updatedApps, afterUpdate.cachedApps["tv-1"])
    }
}
