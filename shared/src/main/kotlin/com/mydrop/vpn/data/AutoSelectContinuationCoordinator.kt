package com.mydrop.vpn.data

import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ServerFilter
import com.mydrop.vpn.core.model.VpnState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Owns the post-connect auto-select background sweep lifecycle on Android.
 *
 * Separating auto-continuation job ownership from manual `pingAll()` sweeps lets disconnect /
 * tunnel stop / rapid reconnect cancel or supersede an obsolete auto-continuation cleanly without
 * disturbing a user-initiated manual ping, while reconciling against live filtered nodes both at
 * launch and in one bounded follow-up pass after pass-1 results flush.
 */
internal class AutoSelectContinuationCoordinator(
    private val scope: CoroutineScope,
    private val profiles: ProfileRepository,
    private val settings: SettingsRepository,
    private val tunnel: TunnelController,
    private val latencyTester: LatencyTester,
    private val pingCoordinator: FilteredPingCoordinator,
    private val logs: LogRepository,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var generation = 0L
    private var activeJob: Job? = null
    private var pendingReplaceJob: Job? = null

    /**
     * Cancels any active or queued auto-select continuation sweep without disturbing a manual
     * `pingAll()` sweep running in [pingCoordinator].
     */
    fun cancelActive(reason: String) {
        val pending: Job?
        val running: Job?
        synchronized(lock) {
            generation++
            pending = pendingReplaceJob
            pendingReplaceJob = null
            // Keep activeJob referenced until invokeOnCompletion observes full completion so a
            // rapid reconnect while the cancelled sweep is still unwinding (e.g. Xray session.await)
            // still sees it as our own job to join and supersede instead of hitting pingCoordinator busy.
            running = activeJob?.takeIf { it.isActive }
        }
        pending?.cancel()
        if (running != null) {
            running.cancel()
            logs.trace(TAG, "continuation: cancelled reason=$reason")
        }
    }

    /**
     * Reconciles [queued] against live filtered nodes and launches a background continuation sweep.
     * If a previous auto-select continuation is still unwinding (for example after a rapid
     * disconnect -> reconnect), it is superseded cleanly rather than dropped as busy.
     */
    fun launch(queued: List<ProxyNode>) {
        val currentState = tunnel.state.value
        if (tunnel.isReal && currentState !is VpnState.Connected) {
            logs.trace(
                TAG,
                "continuation: skipped (tunnel not connected, state=${currentState::class.simpleName}, " +
                    "queued=${queued.size})",
            )
            return
        }
        val currentSettings = settings.value
        if (!currentSettings.autoSelectFastest) {
            logs.trace(TAG, "continuation: skipped (autoSelectFastest=false, queued=${queued.size})")
            return
        }
        val currentFiltered = ServerFilter.filterNodes(profiles.nodes, currentSettings)
        val targets = reconcileContinuationTargets(
            queued = queued,
            currentFiltered = currentFiltered,
            latencies = profiles.state.value.latencies,
            nowMillis = clock(),
        )
        if (targets.isEmpty()) {
            logs.trace(
                TAG,
                "continuation: skipped (no live unmeasured/stale targets, queued=${queued.size}, " +
                    "filtered=${currentFiltered.size})",
            )
            return
        }

        val myGen: Long
        val previousPending: Job?
        val previousActive: Job?
        synchronized(lock) {
            myGen = ++generation
            previousPending = pendingReplaceJob
            pendingReplaceJob = null
            previousActive = activeJob?.takeIf { !it.isCompleted }
        }
        previousPending?.cancel()

        if (previousActive != null) {
            previousActive.cancel()
            logs.trace(TAG, "continuation: superseding previous auto-continuation targets=${targets.size}")
            lateinit var replaceJob: Job
            replaceJob = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    runCatching { previousActive.join() }
                    if (synchronized(lock) { generation != myGen }) return@launch
                    val stateNow = tunnel.state.value
                    if (tunnel.isReal && stateNow !is VpnState.Connected) {
                        logs.trace(
                            TAG,
                            "continuation: skipped after supersede (state=${stateNow::class.simpleName})",
                        )
                        return@launch
                    }
                    val settingsNow = settings.value
                    if (!settingsNow.autoSelectFastest) return@launch
                    val filteredNow = ServerFilter.filterNodes(profiles.nodes, settingsNow)
                    val reconciledNow = reconcileContinuationTargets(
                        queued = queued,
                        currentFiltered = filteredNow,
                        latencies = profiles.state.value.latencies,
                        nowMillis = clock(),
                    )
                    if (reconciledNow.isEmpty()) {
                        logs.trace(
                            TAG,
                            "continuation: skipped after supersede (no live unmeasured/stale targets)",
                        )
                        return@launch
                    }
                    startSweep(
                        queued = queued,
                        targets = reconciledNow,
                        myGen = myGen,
                        replacedPrevious = true,
                    )
                } finally {
                    synchronized(lock) {
                        if (pendingReplaceJob === replaceJob) {
                            pendingReplaceJob = null
                        }
                    }
                }
            }
            val startReplace = synchronized(lock) {
                if (generation == myGen) {
                    pendingReplaceJob = replaceJob
                    true
                } else {
                    false
                }
            }
            if (startReplace) {
                replaceJob.start()
            } else {
                replaceJob.cancel()
            }
            return
        }

        startSweep(
            queued = queued,
            targets = targets,
            myGen = myGen,
            replacedPrevious = false,
        )
    }

    private fun startSweep(
        queued: List<ProxyNode>,
        targets: List<ProxyNode>,
        myGen: Long,
        replacedPrevious: Boolean,
    ) {
        val queuedIds = queued.mapTo(HashSet(queued.size * 2)) { it.id }
        val addedFromRefresh = targets.count { it.id !in queuedIds }
        val mode = settings.value.pingMode
        val attemptedLock = Any()
        val attemptedIds = HashSet<String>(targets.size * 2)

        val job = pingCoordinator.ping(
            nodes = targets,
            mode = mode,
            measure = { passNodes, pingMode, onResult ->
                // Re-filter against current profiles in case a subscription refresh retired nodes
                // between wave 1 and sweep execution.
                val liveIds = profiles.nodes.mapTo(HashSet()) { it.id }
                val liveTargets = passNodes.filter { it.id in liveIds }
                if (liveTargets.isEmpty()) return@ping emptyList()
                synchronized(attemptedLock) {
                    liveTargets.forEach { attemptedIds.add(it.id) }
                }
                latencyTester.measureAll(liveTargets, pingMode, onResult)
            },
            followUp = {
                val currentSettings = settings.value
                if (!currentSettings.autoSelectFastest) {
                    emptyList()
                } else if (tunnel.isReal && !tunnel.state.value.isActive) {
                    emptyList()
                } else {
                    val refreshedFiltered = ServerFilter.filterNodes(profiles.nodes, currentSettings)
                    val alreadyAttempted = synchronized(attemptedLock) { HashSet(attemptedIds) }
                    val extra = reconcileContinuationTargets(
                        queued = emptyList(),
                        currentFiltered = refreshedFiltered,
                        latencies = profiles.state.value.latencies,
                        nowMillis = clock(),
                        alreadyAttemptedIds = alreadyAttempted,
                    )
                    if (extra.isNotEmpty()) {
                        logs.trace(
                            TAG,
                            "continuation: follow-up probing ${extra.size} newly visible unmeasured/stale nodes",
                        )
                    }
                    extra
                }
            },
        )
        if (job == null) {
            logs.trace(
                TAG,
                "continuation: skipped (pingCoordinator busy=${pingCoordinator.isRunning}, " +
                    "targets=${targets.size})",
            )
            return
        }
        val accepted = synchronized(lock) {
            if (generation == myGen) {
                activeJob = job
                true
            } else {
                false
            }
        }
        if (!accepted) {
            job.cancel()
            return
        }
        job.invokeOnCompletion {
            synchronized(lock) {
                if (activeJob === job) {
                    activeJob = null
                }
            }
        }
        if (job.isCompleted) {
            synchronized(lock) {
                if (activeJob === job) {
                    activeJob = null
                }
            }
        }
        logs.trace(
            TAG,
            "continuation: started queued=${queued.size} targets=${targets.size} " +
                "addedFromRefresh=$addedFromRefresh mode=$mode" +
                if (replacedPrevious) " replaced=true" else "",
        )
    }

    private companion object {
        const val TAG = "YumiPing"
    }
}
