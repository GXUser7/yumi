package com.mydrop.vpn.data

import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.NetworkTransport
import com.mydrop.vpn.core.model.ProbeTargets
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.dialed
import com.mydrop.vpn.core.model.TrafficStats
import com.mydrop.vpn.core.model.VpnState
import com.mydrop.vpn.core.xray.XrayConfigFactory
import com.mydrop.vpn.vpn.MyDropVpnService
import com.mydrop.vpn.vpn.XrayCore
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Drives the real tunnel. State and counters are owned by [MyDropVpnService] — the service is the
 * only component that knows whether the core is actually running, so it publishes and this class
 * merely forwards commands to it.
 */
class XrayTunnelController(
    private val context: Context,
    private val configs: TunnelConfigBuilder,
    private val logs: LogRepository,
    private val settings: SettingsRepository? = null,
    private val onStartAborted: () -> Unit = {},
) : TunnelController {

    override val state: StateFlow<VpnState> = MyDropVpnService.state
    override val traffic: StateFlow<TrafficStats> = MyDropVpnService.traffic

    override val isReal: Boolean = true
    override val handovers: Flow<String> = MyDropVpnService.handovers
    override val wakeups: Flow<Unit> = MyDropVpnService.wakeups
    override val hasNetwork: StateFlow<Boolean> = MyDropVpnService.hasNetwork
    override val transport: StateFlow<NetworkTransport> = MyDropVpnService.transport
    override val screenOn: StateFlow<Boolean> = MyDropVpnService.screenOn

    private val coroutineErrorHandler = CoroutineExceptionHandler { _, throwable ->
        val message = throwable.message ?: throwable::class.simpleName ?: "unknown error"
        runCatching { logs.error(R.string.log_start_failed, message) }
        runCatching { android.util.Log.e(TAG, "uncaught controller coroutine error", throwable) }
    }

    /**
     * Building a configuration reads the settings store and claims a loopback port, and [connect]
     * is called straight from a tap handler — on the main thread, on a screen that is animating.
     * The lock keeps two quick taps in the server list in the order they were made.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + coroutineErrorHandler)
    private val buildLock = Mutex()
    private val disconnectGeneration = AtomicLong(0)

    /**
     * Non-null when the user has not yet granted VPN consent. The returned intent has to be
     * launched from an Activity, so the decision surfaces to the UI rather than being handled here.
     */
    override fun permissionIntent(): Intent? = VpnService.prepare(context)

    override fun connect(node: ProxyNode, reason: String) {
        val generation = disconnectGeneration.get()
        scope.launch { connectInternal(node, reason, generation) }
    }

    override suspend fun connectNow(node: ProxyNode, reason: String) {
        connectInternal(node, reason, disconnectGeneration.get())
    }

    private suspend fun connectInternal(node: ProxyNode, reason: String, requestGeneration: Long) {
        val requiresActive = reason in ACTIVE_ONLY_REASONS
        buildLock.withLock {
            if (requestGeneration != disconnectGeneration.get()) {
                onStartAborted()
                return
            }
            if (requiresActive && !state.value.isActive) {
                logs.trace(TAG, "skipping $reason -> ${node.name}: tunnel no longer active")
                onStartAborted()
                return
            }
            val document = configs.build(node) ?: run {
                onStartAborted()
                return
            }
            // Re-check after potentially blocking DoH resolution in configs.build(): if the
            // tunnel stopped or failed while building, calling startForegroundService() from a
            // background coroutine would throw ForegroundServiceStartNotAllowedException.
            if (requestGeneration != disconnectGeneration.get()) {
                onStartAborted()
                return
            }
            if (requiresActive && !state.value.isActive) {
                logs.trace(TAG, "skipping $reason -> ${node.name} after build: tunnel no longer active")
                onStartAborted()
                return
            }
            logs.trace(TAG, "connect requested by $reason -> ${node.name}")
            logs.info(R.string.log_connecting_to, node.name, node.protocol.label, node.address)
            MyDropVpnService.start(
                context,
                document.json,
                document.pinnedTag,
                node.id,
                node.name,
            ).onFailure { error ->
                onStartAborted()
                val message = error.message ?: error::class.simpleName ?: "Foreground service refused"
                logs.error(R.string.log_start_failed, message)
            }
        }
    }

    /**
     * Points the balancer at another server, which moves the tunnel without rebuilding it.
     *
     * sing-box called this swapping a selector; Xray calls it overriding a balancer, and the effect
     * is the same one that matters — the TUN, the DNS cache and every open connection to a server
     * that is staying up are left alone.
     */
    override fun selectOutbound(node: ProxyNode): Boolean {
        if (state.value !is VpnState.Connected) return false
        // A group is moved onto as one, landing on the provider's first choice; the watchdog
        // measures its members straight after and moves inside it if that one is down.
        val target = node.dialed().first()
        if (!XrayCore.selectOutbound(XrayConfigFactory.nodeTag(target.id))) return false
        // Before returning, so nobody can observe a tunnel that has moved and a screen that has not.
        MyDropVpnService.noteNode(node.id, node.name)
        logs.trace(TAG, "switched to ${node.name} without restarting the core")
        return true
    }

    /**
     * Times a request through each candidate, in parallel, and answers with what came back.
     *
     * The measurement the app cannot make for itself: everything it can reach from the phone
     * describes the port of a server, and a server under interference answers its port cheerfully
     * while carrying nothing.
     *
     * This replaced a considerably larger piece of machinery, and the machinery is gone rather than
     * ported. sing-box streamed its url-test results — the table filled in one server at a time and
     * was republished on each answer — so the caller had to decide when to stop waiting, and
     * deciding it wrongly handed the chooser a pool of one. (It did: a journal caught
     * `core measured 1/7 candidates` twice inside fifteen minutes, and every phone in the
     * subscription then piled onto the same replacement.) The binding measures every candidate at
     * once and returns when they have all answered or timed out, so there is no partial table to
     * mistake for a complete one.
     */
    override fun pinMember(member: ProxyNode): Boolean {
        if (state.value !is VpnState.Connected) return false
        return XrayCore.selectOutbound(XrayConfigFactory.nodeTag(member.id))
    }

    override suspend fun measureThroughTunnel(nodes: List<ProxyNode>): Map<String, Int> {
        if (state.value !is VpnState.Connected || nodes.isEmpty()) return emptyMap()

        // Every outbound the core holds for these nodes, and whose it is: a group has no outbound
        // of its own, only its members', and answers for the best of them — it is as good as the
        // road the watchdog would move it onto.
        val owners = nodes.flatMap { node ->
            node.dialed().map { XrayConfigFactory.nodeTag(it.id) to node.id }
        }.toMap()
        val timeout = effectiveTimeoutMillis()
        val probeUrl = effectiveProbeUrl()
        val delays = withContext(Dispatchers.IO) {
            XrayCore.measureOutbounds(owners.keys, timeout, probeUrl)
        }
        return delays.entries
            .mapNotNull { (tag, millis) ->
                // Negative means asked and did not answer, which is a different fact from not
                // measured — and it has to stay absent rather than become a number, or a server that
                // answered nothing would be chosen for answering instantly.
                owners[tag]?.takeIf { millis > 0 }?.let { it to millis }
            }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, measured) -> measured.min() }
    }

    override suspend fun ipv6Through(members: List<ProxyNode>): Map<String, Boolean> {
        if (state.value !is VpnState.Connected || members.isEmpty()) return emptyMap()

        val owners = members.associateBy { XrayConfigFactory.nodeTag(it.id) }
        val timeout = effectiveTimeoutMillis()
        val probeUrl = effectiveProbeUrl()
        // Both questions at once, each already parallel inside: the pair costs one timeout.
        val (ipv4, ipv6) = coroutineScope {
            val plain = async(Dispatchers.IO) {
                XrayCore.measureOutbounds(owners.keys, timeout, probeUrl)
            }
            val literal = async(Dispatchers.IO) {
                XrayCore.measureOutbounds(owners.keys, timeout, ProbeTargets.IPV6_URL)
            }
            plain.await() to literal.await()
        }
        return owners.mapNotNull { (tag, member) ->
            // Negative is "asked and nothing came back", the same reading as in the method above.
            if ((ipv4[tag] ?: -1) <= 0) return@mapNotNull null
            member.id to ((ipv6[tag] ?: -1) > 0)
        }.toMap()
    }

    private fun effectiveTimeoutMillis(): Int =
        settings?.value?.probeTimeoutMillis?.coerceIn(
            AppSettings.MIN_PROBE_TIMEOUT_MILLIS,
            AppSettings.MAX_PROBE_TIMEOUT_MILLIS,
        ) ?: MEASURE_TIMEOUT_MILLIS

    private fun effectiveProbeUrl(): String =
        settings?.value?.probeUrl?.takeIf(ProbeTargets::isValidProbeUrl) ?: ProbeTargets.DEFAULT_URL

    override fun disconnect() {
        disconnectGeneration.incrementAndGet()
        MyDropVpnService.stop(context)
    }

    private companion object {
        const val TAG = "YumiCore"

        val ACTIVE_ONLY_REASONS = setOf(
            TunnelLauncher.REASON_CONFIG_RELOAD,
            TunnelLauncher.REASON_PROVIDER_RULES,
            TunnelLauncher.REASON_FAILOVER,
        )

        /**
         * Per-candidate budget. They are measured in parallel, so this is how long the whole sweep
         * can take rather than how long it takes times the number of servers.
         *
         * Five seconds, matching what the core's own observatory allows itself for the same
         * request, and comfortably inside the watchdog probe interval that has to contain it.
         */
        const val MEASURE_TIMEOUT_MILLIS = 5_000
    }
}
