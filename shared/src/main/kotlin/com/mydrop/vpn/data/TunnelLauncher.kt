package com.mydrop.vpn.data

import android.content.Intent
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.PingMode
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ServerFilter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Synchronous, zero-I/O check run by background entry points (home widget, Quick Settings tile,
 * boot receiver) before calling `startForegroundService()`.
 *
 * Catching empty profiles, empty filter matches, and missing VPN consent up front avoids flashing
 * a foreground notification only to tear it down immediately, while letting the entry point open
 * the app inside its original tap window when user interaction is required.
 */
sealed interface ConnectPreflight {
    data object Ready : ConnectPreflight

    /** Consent has never been granted, or was revoked. Only an Activity can ask for it. */
    data object NeedsConsent : ConnectPreflight

    data class Rejected(val reason: String) : ConnectPreflight
}

/** What came of asking for the tunnel. */
sealed interface ConnectOutcome {
    data class Started(val node: ProxyNode) : ConnectOutcome

    /** Consent has never been granted, or was revoked. Only an Activity can ask for it. */
    data class NeedsConsent(val intent: Intent) : ConnectOutcome

    data class Rejected(val reason: String) : ConnectOutcome
}

/** Result of choosing a server to dial. */
sealed interface ResolveOutcome {
    data class Selected(val node: ProxyNode) : ResolveOutcome

    data object NoServers : ResolveOutcome

    data object NoFilteredServers : ResolveOutcome
}

/**
 * The one place that answers "connect" — which server, and whether the tunnel may come up at all.
 *
 * Three callers need that answer and only one of them is the UI: the Quick Settings tile has no
 * ViewModel, and the boot receiver has no screen to report to. Keeping the decision here is what
 * makes "auto-connect on boot" and "pick the fastest" mean the same thing wherever the request
 * comes from, instead of each entry point growing its own half of the rules.
 */
class TunnelLauncher(
    private val profiles: ProfileRepository,
    private val settings: SettingsRepository,
    private val tunnel: TunnelController,
    private val latencyTester: LatencyTester,
    private val logs: LogRepository,
    private val strings: Strings,
    /**
     * Whether the running document would have to change to carry [ProxyNode] — its provider's
     * rules differ from the ones in force. See `TunnelConfigBuilder.rulesChangeFor`.
     */
    private val rulesChangeFor: (ProxyNode) -> Boolean = { false },
    /** Time budget for [sweep] when auto-selecting the fastest server. Overridable in tests. */
    private val sweepBudgetMillis: Long = SWEEP_BUDGET_MILLIS,
    /** Synchronous consent check for [preflightConnect]; defaults to [TunnelController.permissionIntent]. */
    private val needsConsent: () -> Boolean = { tunnel.permissionIntent() != null },
    /**
     * Triggered after a tunnel starts when the budgeted pre-connect auto-select sweep timed out
     * with filtered candidates still unmeasured, or when a cached fast server let connect proceed
     * immediately while other filtered candidates were still unmeasured or stale, so the remaining
     * servers finish measuring in the background without leaving blank rows.
     */
    private val onContinueSweep: ((List<ProxyNode>) -> Unit)? = null,
    /**
     * Cancels any already-launched auto-select continuation sweep (for example on disconnect,
     * tunnel teardown, or before a fresh wave-1 sweep) without disturbing a user's manual ping.
     */
    private val onCancelContinuation: ((String) -> Unit)? = null,
    /** Wall clock for freshness checks. Overridable in tests. */
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class PendingContinuation(val targets: List<ProxyNode>)

    private val pendingContinuation = AtomicReference<PendingContinuation?>(null)

    /**
     * Atomically consumes any pending auto-select continuation, reconciles it against live
     * filtered nodes (catching nodes added by a subscription refresh between resolve and
     * `Connected`), and hands any remaining unmeasured/stale targets to [onContinueSweep].
     * At-most-once across both [connect] and `MyDropVpnService`'s `ACTION_CONNECT` path.
     */
    fun launchPendingContinuation() {
        val pending = pendingContinuation.getAndSet(null) ?: return
        if (!settings.value.autoSelectFastest) {
            logs.trace(TAG, "continuation: launch skipped (autoSelectFastest=false, queued=${pending.targets.size})")
            return
        }
        val liveTargets = reconcileContinuationTargets(
            queued = pending.targets,
            currentFiltered = filteredNodes(),
            latencies = profiles.state.value.latencies,
            nowMillis = clock(),
        )
        logs.trace(
            TAG,
            "continuation: launch count=${liveTargets.size} queued=${pending.targets.size} " +
                "callback=${onContinueSweep != null}",
        )
        if (liveTargets.isEmpty()) return
        onContinueSweep?.invoke(liveTargets)
    }

    /** Discards any queued post-connect sweep continuation (e.g. on disconnect, abort, or consent denial). */
    fun clearPendingContinuation(reason: String = "cleared") {
        val dropped = pendingContinuation.getAndSet(null)
        if (dropped != null && dropped.targets.isNotEmpty()) {
            logs.trace(TAG, "continuation: cleared count=${dropped.targets.size} reason=$reason")
        }
    }

    /** Cancels any already-running auto-select continuation sweep (never touches a manual ping). */
    fun cancelActiveContinuation(reason: String = "cancelled") {
        onCancelContinuation?.invoke(reason)
    }

    /**
     * Synchronous precondition check for callers that must invoke `startForegroundService()`
     * immediately without suspending on latency probes or DoH resolution.
     */
    fun preflightConnect(): ConnectPreflight {
        val nodes = profiles.nodes
        if (nodes.isEmpty()) {
            return ConnectPreflight.Rejected(strings.get(R.string.error_no_server_selected))
        }
        val currentSettings = settings.value
        if (currentSettings.autoSelectFastest && ServerFilter.filterNodes(nodes, currentSettings).isEmpty()) {
            logs.warn(R.string.log_autoselect_no_filtered)
            return ConnectPreflight.Rejected(strings.get(R.string.error_no_filtered_servers))
        }
        if (needsConsent()) return ConnectPreflight.NeedsConsent
        return ConnectPreflight.Ready
    }

    suspend fun connect(): ConnectOutcome {
        val node = when (val resolved = resolveNodeOutcome()) {
            is ResolveOutcome.Selected -> resolved.node
            ResolveOutcome.NoServers -> {
                clearPendingContinuation("no_servers")
                return ConnectOutcome.Rejected(strings.get(R.string.error_no_server_selected))
            }
            ResolveOutcome.NoFilteredServers -> {
                clearPendingContinuation("no_filtered")
                return ConnectOutcome.Rejected(strings.get(R.string.error_no_filtered_servers))
            }
        }

        tunnel.permissionIntent()?.let {
            clearPendingContinuation("needs_consent")
            return ConnectOutcome.NeedsConsent(it)
        }

        // Awaited, not fired off. This is the path the boot receiver and the Quick Settings tile
        // take, and the receiver's permission to start a foreground service lasts only as long as
        // this call does — see TunnelController.connectNow.
        tunnel.connectNow(node, "launcher.connect")
        // On real Android tunnels, MyDropVpnService.startTunnel() calls launchPendingContinuation()
        // immediately after transitioning to VpnState.Connected so we never race a stale Failed or
        // previous Connected state before onStartCommand runs. Non-real controllers (tests /
        // SimulatedTunnelController) have no MyDropVpnService and launch immediately here.
        if (!tunnel.isReal) {
            launchPendingContinuation()
        }
        return ConnectOutcome.Started(node)
    }

    /** Connects to a server the caller has already chosen, e.g. a tap in the server list. */
    fun connectTo(node: ProxyNode, reason: String = "connectTo") {
        clearPendingContinuation("connectTo:$reason")
        tunnel.connect(node, reason)
    }

    /**
     * Moves the tunnel onto [node] and records it as the selection, so the server list, the
     * connect screen and the notification all name the server that is really carrying traffic.
     */
    /**
     * Moves the tunnel onto [node], the cheapest way that works.
     *
     * The selector inside the core can usually do it by swapping a pointer, which leaves the TUN,
     * the DNS cache and every open connection alone. It cannot when the tunnel is down, or when
     * the server is not one of the group's members — a switch to somewhere outside the pool the
     * config was built around. Then the tunnel is rebuilt, which always works and costs the user
     * every connection they had open.
     */
    fun switchTo(node: ProxyNode, reloadConfig: Boolean = false) {
        clearPendingContinuation("switchTo")
        profiles.selectNode(node.id)
        // A pointer swap moves the tunnel between servers the running core already holds. It
        // cannot deliver anything else — and the resolver is not a server, it is baked into the
        // document the core read at startup. Asking the selector to point at the node it is
        // already pointing at succeeds, returns true, and the caller walks away believing a new
        // configuration was installed when nothing was reloaded at all. That is how the fallback
        // resolver came to be announced in the journal on every outage and applied on none of
        // them: the file on disk changed, the core kept querying the resolver that had stopped
        // answering.
        //
        // The provider's routing is the same kind of thing. Its rules and resolvers are written
        // into the document for the server the tunnel started on, so moving onto a server whose
        // provider wrote different ones has to be a rebuild too, or the tunnel keeps routing by
        // the rules of a server it has left.
        val rulesChange = !reloadConfig && rulesChangeFor(node)
        if (!reloadConfig && !rulesChange && tunnel.selectOutbound(node)) return
        // Rebuilding is the fallback for "the pointer could not be moved", and one of the reasons
        // it cannot be moved is that the tunnel is being torn down underneath: the command socket
        // goes away mid-call, the swap reports failure, and the rebuild below would bring back the
        // tunnel the user just asked to stop. A switch has somewhere to go only while there is
        // something to switch.
        if (!tunnel.state.value.isActive) return
        val reason = when {
            reloadConfig -> REASON_CONFIG_RELOAD
            rulesChange -> REASON_PROVIDER_RULES
            else -> REASON_FAILOVER
        }
        tunnel.connect(node, reason)
    }

    fun disconnect() {
        clearPendingContinuation("disconnect")
        cancelActiveContinuation("disconnect")
        tunnel.disconnect()
    }

    /** Servers from enabled subscriptions that pass the current protocol and country filters. */
    fun filteredNodes(): List<ProxyNode> = ServerFilter.filterNodes(profiles.nodes, settings.value)

    /**
     * The server to dial, honouring "pick the fastest" and active server filters. Returns null
     * when there is nothing to dial or no server matches the active filters.
     *
     * The choice is written back to the profile, so the server list and the connect screen show
     * the server that is actually carrying traffic rather than the one the user last tapped.
     */
    suspend fun resolveNode(): ProxyNode? = (resolveNodeOutcome() as? ResolveOutcome.Selected)?.node

    /** Resolves the server to dial, distinguishing an empty profile from an empty filter match. */
    suspend fun resolveNodeOutcome(): ResolveOutcome {
        clearPendingContinuation("resolve")
        val nodes = profiles.nodes
        if (nodes.isEmpty()) return ResolveOutcome.NoServers

        val currentSettings = settings.value
        val chosen = profiles.selectedNode() ?: nodes.first()
        if (!currentSettings.autoSelectFastest) return ResolveOutcome.Selected(chosen)

        val candidates = ServerFilter.filterNodes(nodes, currentSettings)
        if (candidates.isEmpty()) {
            logs.warn(R.string.log_autoselect_no_filtered)
            logs.trace(
                TAG,
                "resolve: no filtered candidates total=${nodes.size} " +
                    "protocols=${currentSettings.serverFilterProtocols.size} " +
                    "countries=${currentSettings.serverFilterCountries.size} " +
                    "countryMode=${currentSettings.serverFilterCountryMode}",
            )
            return ResolveOutcome.NoFilteredServers
        }

        if (candidates.size == 1) {
            val only = candidates.first()
            val staleOrMissing = unmeasuredOrStaleCandidates(candidates, clock())
            pendingContinuation.set(PendingContinuation(staleOrMissing))
            logs.trace(
                TAG,
                "resolve: single candidate fresh=${staleOrMissing.isEmpty()} " +
                    "continuation=${staleOrMissing.size} mode=${currentSettings.pingMode} " +
                    "failover=${currentSettings.autoFailover}",
            )
            if (only.id != chosen.id) {
                logs.info(R.string.log_autoselect, only.name)
                profiles.selectNode(only.id)
            }
            return ResolveOutcome.Selected(only)
        }

        var activeCandidates = candidates
        var activeChosen = chosen
        val resolveNow = clock()
        val cachedFastest = fastestNode(activeCandidates, resolveNow)
        val fastest = if (cachedFastest != null) {
            // A single fresh latency (for example from failover sampling, a single-node ping, a
            // post-consent retry, or a subscription refresh that kept one old node) lets connect
            // start immediately, but must not leave the remaining unmeasured/stale filtered
            // candidates permanently blank in the server list.
            val latencies = profiles.state.value.latencies
            val freshEnough = resolveNow - FRESH_WINDOW_MILLIS
            var freshOk = 0
            var freshFail = 0
            var unmeasured = 0
            var stale = 0
            for (candidate in activeCandidates) {
                val result = latencies[candidate.id]
                when {
                    result == null -> unmeasured++
                    result.measuredAtEpochMillis < freshEnough -> stale++
                    result.failed -> freshFail++
                    else -> freshOk++
                }
            }
            val staleOrMissing = unmeasuredOrStaleCandidates(activeCandidates, resolveNow)
            val remaining = if (staleOrMissing.isNotEmpty()) {
                prioritizeSweepOrder(staleOrMissing, activeChosen)
            } else {
                emptyList()
            }
            pendingContinuation.set(PendingContinuation(remaining))
            logs.trace(
                TAG,
                "resolve: cache-hit picked=${cachedFastest.name} ms=${latencies[cachedFastest.id]?.millis ?: 0} " +
                    "candidates=${activeCandidates.size} freshOk=$freshOk freshFail=$freshFail " +
                    "unmeasured=$unmeasured stale=$stale continuation=${remaining.size} " +
                    "mode=${currentSettings.pingMode} failover=${currentSettings.autoFailover}",
            )
            cachedFastest
        } else {
            // Measuring is worth a few seconds here and nowhere else: this is the one moment the
            // user is already waiting for a tunnel, and picking "the fastest" off numbers from
            // last week is how the setting stops meaning anything.
            cancelActiveContinuation("wave1_start")
            val ordered = prioritizeSweepOrder(activeCandidates, activeChosen)
            logs.trace(
                TAG,
                "resolve: wave1 start candidates=${activeCandidates.size} ordered=${ordered.size} " +
                    "budget=${sweepBudgetMillis}ms mode=${currentSettings.pingMode} " +
                    "failover=${currentSettings.autoFailover}",
            )
            val summary = sweep(ordered)

            // A startup subscription refresh (SubscriptionScheduler) may replace the server list
            // while the sweep is running. Re-reading the current filtered candidates keeps us from
            // selecting or dialling a node that was just rotated out.
            val refreshedNodes = profiles.nodes
            if (refreshedNodes.isEmpty()) return ResolveOutcome.NoServers
            val refreshedCandidates = ServerFilter.filterNodes(refreshedNodes, settings.value)
            if (refreshedCandidates.isEmpty()) {
                logs.warn(R.string.log_autoselect_no_filtered)
                logs.trace(TAG, "resolve: wave1 refreshed candidates became empty total=${refreshedNodes.size}")
                return ResolveOutcome.NoFilteredServers
            }
            activeCandidates = refreshedCandidates
            activeChosen = profiles.selectedNode() ?: refreshedNodes.first()
            // Queue every remaining unmeasured filtered candidate so after the tunnel connects
            // they finish measuring in the background instead of sitting permanently blank.
            val activeIdSet = activeCandidates.mapTo(HashSet(activeCandidates.size * 2)) { it.id }
            val orderedIds = ordered.mapTo(HashSet(ordered.size * 2)) { it.id }
            val remaining = ordered.filter { it.id in activeIdSet && it.id !in summary.measuredIds } +
                activeCandidates.filter { it.id !in orderedIds && it.id !in summary.measuredIds }
            pendingContinuation.set(PendingContinuation(remaining))
            val found = fastestNode(activeCandidates, clock())
            logs.trace(
                TAG,
                "resolve: wave1 done ordered=${ordered.size} measured=${summary.measuredIds.size} " +
                    "ok=${summary.okCount} fail=${summary.failCount} timedOut=${summary.timedOut} " +
                    "elapsed=${summary.elapsedMillis}ms refreshedCandidates=${activeCandidates.size} " +
                    "continuation=${remaining.size} found=${found?.name ?: "none"} " +
                    "mode=${currentSettings.pingMode} failover=${currentSettings.autoFailover}",
            )
            found
        }

        val picked = fastest
            ?: if (activeCandidates.any { it.id == activeChosen.id }) activeChosen else activeCandidates.first()
        if (picked.id != activeChosen.id) {
            logs.info(R.string.log_autoselect, picked.name)
            profiles.selectNode(picked.id)
        }
        return ResolveOutcome.Selected(picked)
    }

    // ----------------------------------------------------------- Internals

    /**
     * Orders candidates for a budgeted sweep so likely-working servers are probed first.
     *
     * On a 500-server subscription, dead servers at the top of the list can otherwise consume the
     * entire [sweepBudgetMillis] window waiting on timeouts. Probing the selected server first,
     * followed by servers that previously succeeded (fastest first, even if past
     * [FRESH_WINDOW_MILLIS]), then unmeasured servers, and previously failed servers last ensures
     * fast working servers answer in the first wave.
     */
    internal fun prioritizeSweepOrder(
        candidates: List<ProxyNode>,
        chosen: ProxyNode?,
    ): List<ProxyNode> {
        if (candidates.size <= 1) return candidates
        val latencies = profiles.state.value.latencies
        val chosenId = chosen?.id
        return candidates.withIndex()
            .sortedWith(
                compareBy<IndexedValue<ProxyNode>>(
                    { item ->
                        val result = latencies[item.value.id]
                        when {
                            item.value.id == chosenId && result?.failed != true -> 0
                            result != null && !result.failed -> 1
                            result == null -> 2
                            else -> 3
                        }
                    },
                    { item ->
                        val result = latencies[item.value.id]
                        if (result != null && !result.failed) result.millis else Int.MAX_VALUE
                    },
                    { item -> item.index },
                ),
            )
            .map { it.value }
    }

    /** Fastest server among [candidates] with a usable, recent measurement, or null when there is none. */
    fun fastestNode(candidates: List<ProxyNode> = filteredNodes()): ProxyNode? =
        fastestNode(candidates, clock())

    internal fun fastestNode(
        candidates: List<ProxyNode>,
        nowMillis: Long,
    ): ProxyNode? {
        if (candidates.isEmpty()) return null
        val latencies = profiles.state.value.latencies
        val freshEnough = nowMillis - FRESH_WINDOW_MILLIS
        return candidates
            .mapNotNull { node ->
                latencies[node.id]
                    ?.takeIf { !it.failed && it.measuredAtEpochMillis >= freshEnough }
                    ?.let { node to it.millis }
            }
            .minByOrNull { it.second }
            ?.first
    }

    /** Filtered candidates that have no latency yet or whose last reading has aged past [FRESH_WINDOW_MILLIS]. */
    internal fun unmeasuredOrStaleCandidates(
        candidates: List<ProxyNode>,
        nowMillis: Long = clock(),
    ): List<ProxyNode> {
        if (candidates.isEmpty()) return emptyList()
        val latencies = profiles.state.value.latencies
        val freshEnough = nowMillis - FRESH_WINDOW_MILLIS
        return candidates.filter { node ->
            val result = latencies[node.id]
            result == null || result.measuredAtEpochMillis < freshEnough
        }
    }

    private data class SweepSummary(
        val measuredIds: Set<String>,
        val okCount: Int,
        val failCount: Int,
        val timedOut: Boolean,
        val elapsedMillis: Long,
    )

    /**
     * Measures [nodes] within [sweepBudgetMillis], flushing partial results live every
     * [SWEEP_FLUSH_INTERVAL_MILLIS] and synchronously in `finally` — even on budget timeout or
     * external cancellation — so UI rows update immediately and [fastestNode] sees every completed
     * probe before returning the set of measured node IDs.
     */
    private suspend fun sweep(nodes: List<ProxyNode>): SweepSummary {
        logs.info(R.string.log_autoselect_measuring, nodes.size)
        val startedAtNanos = System.nanoTime()
        val measuredIds = ConcurrentHashMap.newKeySet<String>(nodes.size)
        val okCount = AtomicInteger(0)
        val failCount = AtomicInteger(0)
        val pendingFlush = ConcurrentLinkedQueue<LatencyResult>()

        fun flushPending() {
            val batch = ArrayList<LatencyResult>()
            while (true) {
                val next = pendingFlush.poll() ?: break
                batch.add(next)
            }
            if (batch.isNotEmpty()) {
                // Drop measurements for nodes retired by a concurrent subscription refresh so
                // stale IDs are never resurrected into ProfileState.latencies.
                val currentIds = profiles.allNodes.mapTo(HashSet()) { it.id }
                val surviving = batch.filter { it.nodeId in currentIds }
                if (surviving.isNotEmpty()) {
                    profiles.recordLatencies(surviving)
                }
            }
        }

        var completedWithinBudget = false
        try {
            val completed = withTimeoutOrNull(sweepBudgetMillis) {
                coroutineScope {
                    val writer = launch {
                        while (isActive) {
                            delay(SWEEP_FLUSH_INTERVAL_MILLIS)
                            flushPending()
                        }
                    }
                    try {
                        latencyTester.measureAll(nodes, settings.value.pingMode) { result ->
                            if (measuredIds.add(result.nodeId)) {
                                if (result.failed) failCount.incrementAndGet() else okCount.incrementAndGet()
                            }
                            pendingFlush.add(result)
                        }
                    } finally {
                        writer.cancel()
                    }
                }
                true
            }
            completedWithinBudget = completed == true
        } finally {
            flushPending()
        }
        val elapsedMillis = (System.nanoTime() - startedAtNanos) / 1_000_000L
        return SweepSummary(
            measuredIds = measuredIds,
            okCount = okCount.get(),
            failCount = failCount.get(),
            timedOut = !completedWithinBudget,
            elapsedMillis = elapsedMillis,
        )
    }

    companion object {
        private const val TAG = "YumiAutoSelect"

        /** Past this, a measurement says more about the last café's Wi-Fi than about the server. */
        const val FRESH_WINDOW_MILLIS = 30 * 60 * 1000L

        const val SWEEP_BUDGET_MILLIS = 6_000L

        internal const val SWEEP_FLUSH_INTERVAL_MILLIS = 200L

        internal const val REASON_CONFIG_RELOAD = "config reload"
        internal const val REASON_PROVIDER_RULES = "provider rules differ"
        internal const val REASON_FAILOVER = "failover"
    }
}

/**
 * Reconciles queued continuation candidates against the current live filtered node list and
 * freshness window.
 *
 * Keeps surviving queued candidates that are still unmeasured or stale in their prioritized order,
 * and appends any newly arrived unmeasured/stale filtered nodes (for example from a startup or
 * post-connect subscription refresh that rotated node IDs between wave 1 and `Connected`).
 */
internal fun reconcileContinuationTargets(
    queued: List<ProxyNode>,
    currentFiltered: List<ProxyNode>,
    latencies: Map<String, LatencyResult>,
    nowMillis: Long,
    freshWindowMillis: Long = TunnelLauncher.FRESH_WINDOW_MILLIS,
    alreadyAttemptedIds: Set<String> = emptySet(),
): List<ProxyNode> {
    if (currentFiltered.isEmpty()) return emptyList()
    val freshEnough = nowMillis - freshWindowMillis
    val filteredById = currentFiltered.associateBy { it.id }
    val seen = HashSet<String>(currentFiltered.size * 2)
    val result = ArrayList<ProxyNode>(currentFiltered.size)

    fun needsProbe(nodeId: String): Boolean {
        if (nodeId in alreadyAttemptedIds) return false
        val existing = latencies[nodeId]
        return existing == null || existing.measuredAtEpochMillis < freshEnough
    }

    for (node in queued) {
        val live = filteredById[node.id] ?: continue
        if (needsProbe(live.id) && seen.add(live.id)) {
            result.add(live)
        }
    }
    for (node in currentFiltered) {
        if (needsProbe(node.id) && seen.add(node.id)) {
            result.add(node)
        }
    }
    return result
}
