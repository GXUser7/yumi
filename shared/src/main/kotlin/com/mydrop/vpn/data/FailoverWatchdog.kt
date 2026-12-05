package com.mydrop.vpn.data

import android.os.SystemClock
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.core.model.FailoverChoice
import com.mydrop.vpn.core.model.FailoverGroup
import com.mydrop.vpn.core.model.FailoverPolicy
import com.mydrop.vpn.core.model.GeoSample
import com.mydrop.vpn.core.model.GeoZoneCluster
import com.mydrop.vpn.core.model.HexCoord
import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.NetworkEnvironment
import com.mydrop.vpn.core.model.NetworkTransport
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.VpnState
import com.mydrop.vpn.core.model.ZoneKind
import com.mydrop.vpn.core.model.ZoneProximity
import com.mydrop.vpn.core.xray.XrayConfigFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Watches the server the tunnel is riding on, and moves off it when it stops answering.
 *
 * This is the app's job rather than the core's, and that is a deliberate reversal. sing-box can do
 * failover itself with a `urltest` group, but that group always dials whichever member is fastest,
 * and it re-chooses only on its probe schedule — a server dying one second after a check leaves
 * every connection failing until the next one. Doing it here buys a reaction time we set, and a
 * choice we control: [FailoverChoice] picks at random among the servers that are keeping pace,
 * instead of piling every client onto the same fastest one.
 *
 * The probe works because the service excludes this app from its own tunnel
 * (`addDisallowedApplication`), so a measurement leaves the phone directly and stays truthful
 * while the tunnel itself is a black hole.
 *
 * What it detects is the server being gone: refusing connections, or no longer routed to. A server
 * that still completes a handshake while its proxy misbehaves looks alive from here and will not
 * trigger a switch.
 *
 * Every switch is provisional. The server the user picked is remembered and kept under probe, and
 * the tunnel returns to it as soon as it answers again — otherwise one bad minute silently became
 * permanent, and the only clue was that the connect screen now named a server nobody had chosen.
 */
class FailoverWatchdog(
    private val profiles: ProfileRepository,
    private val settings: SettingsRepository,
    private val tunnel: TunnelController,
    private val launcher: TunnelLauncher,
    private val latencyTester: LatencyTester,
    private val tunnelHealth: TunnelHealthCheck,
    private val configs: TunnelConfigBuilder?,
    private val logs: LogRepository,
    private val alerts: AlertNotifier?,
    private val scope: CoroutineScope,
    /** Which member of a group carries the tunnel; see [GroupSelector]. */
    private val groups: GroupSelector = GroupSelector(tunnel, logs),
    private val geoZones: GeoZoneRepository? = null,
    private val geoMonitor: GeoLocationMonitor? = null,
    /** Whether the OS is currently in deep Doze (`PowerManager.isDeviceIdleMode`). */
    private val isDeviceIdle: () -> Boolean = { false },
    private val elapsedRealtimeMillis: () -> Long = SystemClock::elapsedRealtime,
) {

    private var watching: Job? = null

    /**
     * The server the user chose, kept from the moment this watchdog moves the tunnel off it until
     * the tunnel is back on it. Null whenever the tunnel is riding on a choice somebody made.
     */
    private var homeNode: ProxyNode? = null

    /** The replacement this watchdog installed, so its own doing is distinguishable from a tap. */
    private var autoChosenId: String? = null

    /**
     * When this watchdog last moved the tunnel, in either direction. Every automatic switch waits
     * out [SWITCH_COOLDOWN_MILLIS] from here — see [restartWatch] for why the rate matters more
     * than the decision.
     *
     * Read from `SystemClock.elapsedRealtime`, not the wall clock, and that is not a detail. The
     * wall clock steps: NTP corrects it, roaming onto a foreign network resets it, the user changes
     * it. A step backwards makes the elapsed time negative, the cooldown never expires, and
     * failover switches itself off silently until real time catches up — minutes or hours of a
     * dead tunnel with nothing in the journal to explain it. `elapsedRealtime` counts from boot,
     * never goes backwards, and keeps counting while the device sleeps.
     */
    private var lastSwitchAtMillis = 0L

    /**
     * How many times the tunnel has been sent back to a given server. A server that needed
     * returning to more than [MAX_FAILBACKS] times is not recovering, it is flapping, and the
     * tunnel stops chasing it.
     */
    private val failbacks = mutableMapOf<String, Int>()

    /**
     * Consecutive [swapAwayFrom] escapes chosen with no core-confirmed candidate — see
     * [FailoverPolicy.BLIND_ESCAPES_BEFORE_HOLD] for why this is capped at all. Reset to zero the
     * moment the core confirms even one candidate, and on every fresh connection alongside
     * [failbacks], for the same reason: this counts something about the current outage, not
     * something about the server.
     */
    private var blindEscapes = 0

    /**
     * The network the tunnel has been arranged for, as opposed to the one the callbacks are
     * shouting about this second. Only changes once a transport has held for its settling time.
     */
    private var confirmedTransport = NetworkTransport.None

    /**
     * Where the tunnel was before it went onto the mobile list, so coming home can be a return
     * rather than a fresh guess. Cleared once it has been used or has stopped existing.
     */
    private var savedOrdinaryNodeId: String? = null

    private var warmedZoneNode: Measured? = null
    private var warmedZoneAtMillis: Long = 0L
    private var warmedClusterId: String? = null
    private var outsideZoneSinceMillis: Long = 0L
    private var lastAutoReturnAttemptAtMillis: Long = 0L
    private var geoSwitchedFromOrdinaryId: String? = null
    private var geoHandledInsideClusterId: String? = null

    /**
     * Moves the tunnel between the ordinary servers and the mobile ones as the phone changes
     * network — but only once the change has held.
     *
     * `collectLatest` is doing the work: a new value cancels the coroutine still waiting out the
     * previous one, so a transport that does not survive its settling time never reaches the
     * bottom of this block. That is the whole debounce, and it is why the firmware storms
     * described in [NetworkEnvironment] cost nothing.
     *
     * The screen gate is the second half. Several firmwares switch Wi-Fi off when the screen goes
     * off and fall back to cellular; without waiting for somebody to be looking, every press of
     * the power button would read as leaving the house and move the tunnel twice.
     *
     * And all of it sits under the failover switch, because that is where the settings screen puts
     * the mobile list: nested under "leave a dead server", hidden together with it, and promising
     * to work only while it is on. This block used to ignore the switch. A journal from the seventh
     * of November has the result: failover off, a mobile list filled in back when it was on and
     * invisible since, and the tunnel still moved onto it — on every network change, and every
     * time the owner picked an ordinary server by hand on LTE, within ten seconds of the tap. Four
     * taps on the same German server in four minutes, four moves back onto the list, and nothing on
     * any screen to say which setting was doing it.
     */
    private fun watchTransport() {
        scope.launch {
            combine(
                tunnel.transport,
                tunnel.screenOn,
                tunnel.state,
                settings.settings.map { it.autoFailover }.distinctUntilChanged(),
            ) { transport, awake, state, failoverOn ->
                TransportInputs(transport, awake, state, failoverOn)
            }
                .collectLatest { (transport, awake, state, failoverOn) ->
                    // Nothing is applied while the tunnel is down, and — the part that was
                    // missing — nothing is *remembered* as applied either. Marking the transport
                    // confirmed on a dead tunnel meant that turning the VPN on afterwards, still
                    // on the same network, matched the remembered value and was skipped: the
                    // mobile list was never consulted for the network the phone was already on.
                    //
                    // The switch being off is the same case for the same reason: turning it on
                    // later, still on LTE, has to be asked about the network the phone is on now.
                    if (state !is VpnState.Connected || !failoverOn) {
                        confirmedTransport = NetworkTransport.None
                        return@collectLatest
                    }
                    if (!awake) return@collectLatest
                    if (!NetworkEnvironment.actionable(transport)) return@collectLatest
                    if (transport == confirmedTransport) return@collectLatest

                    delay(NetworkEnvironment.settleMillis(transport))
                    // Re-checked after the wait: the settle is seconds long and the tunnel can go
                    // down inside it.
                    if (tunnel.state.value !is VpnState.Connected) return@collectLatest
                    retryUntilApplied(transport)
                    // Marked only once the attempts are done with. Marking it first — which is
                    // what this did — meant a switch that could not happen yet was remembered as
                    // one that had, and the guard at the top swallowed every re-evaluation until
                    // the phone found another network.
                    confirmedTransport = transport
                }
        }
    }

    /**
     * Keeps offering to move the tunnel for as long as the answer is "not yet".
     *
     * A journal caught the case on the third of September: cellular at 11:59, one sweep at
     * 12:00:12 with nothing answering, and the tunnel left on an ordinary German server for the
     * whole ten minutes out of the building — while that server carried traffic perfectly well the
     * entire time, so nothing else in the app had any reason to complain. The measurement had run
     * four seconds after the network changed, which is to say inside a lift.
     *
     * So a sweep where nothing answers is a question still open rather than an answer. See
     * [NetworkEnvironment.TRANSPORT_RETRY_WINDOW_MILLIS] for how long it stays open.
     */
    private suspend fun retryUntilApplied(transport: NetworkTransport) {
        val startedAt = elapsedRealtimeMillis()
        var attempt = 0
        while (true) {
            if (tunnel.state.value !is VpnState.Connected) return
            if (applyTransport(transport)) return
            attempt++
            val next = NetworkEnvironment.transportRetryMillis(attempt)
            val elapsed = elapsedRealtimeMillis() - startedAt
            if (elapsed + next > NetworkEnvironment.TRANSPORT_RETRY_WINDOW_MILLIS) {
                logs.warn(R.string.log_mobile_none_answered, attempt)
                return
            }
            delay(next)
        }
    }

    /** @return whether the question is settled — false only when a wanted move could not be made. */
    private suspend fun applyTransport(transport: NetworkTransport): Boolean {
        val current = settings.value
        // Also stopped upstream, in watchTransport; read again here because the switch can go off
        // inside the settle or between two retries, and a move made after it did is still a move
        // nobody allowed.
        if (!current.autoFailover) return true
        if (current.mobileNodeIds.isEmpty()) return true
        if (tunnel.state.value !is VpnState.Connected) return true
        val carrying = profiles.selectedNode() ?: return true

        when {
            // Skipped entirely when the ordinary servers go first: the move onto the list is then
            // the watchdog's to make, and only after they have stopped answering.
            !current.preferOrdinaryOnCellular &&
                NetworkEnvironment.wantsMobileServer(transport, current.mobileNodeIds, carrying.id) -> {
                val pool = FailoverGroup.preferSwitchable(
                    profiles.nodes.filter { it.id in current.mobileNodeIds },
                    configs?.switchable?.value.orEmpty(),
                )
                if (pool.isEmpty()) {
                    // The named servers have gone from the subscription. Nothing to wait for, and
                    // staying put beats guessing: the user said which servers may carry cellular
                    // traffic, and none of the others were on that list.
                    logs.warn(R.string.log_mobile_none_left)
                    return true
                }
                // Told apart from the empty pool above, because the two used to share a message
                // that said the list had emptied — which sent a reading of this exact journal off
                // hunting for a pruning that had never happened. Here the servers are present and
                // simply did not answer, which is a reason to try again rather than to give up.
                val chosen = measureAndPick(pool) ?: return false
                savedOrdinaryNodeId = carrying.id
                logs.info(R.string.log_mobile_switch, chosen.node.name, chosen.millis.toString())
                noteSwitch(chosen.node)
                launcher.switchTo(chosen.node)
            }

            NetworkEnvironment.wantsOrdinaryServer(
                transport,
                current.mobileNodeIds,
                carrying.id,
                current.preferOrdinaryOnCellular,
            ) -> {
                val insideWhitelist = current.geoZonesActive &&
                    (geoMonitor?.proximity?.value as? ZoneProximity.Inside)?.cluster?.kind == ZoneKind.Whitelist
                if (transport == NetworkTransport.Cellular && insideWhitelist) {
                    return true
                }
                val savedOrdinary = savedOrdinaryNodeId
                    ?.let { id -> profiles.nodes.firstOrNull { it.id == id } }
                    ?.takeIf { it.id !in current.mobileNodeIds }
                val remembered = savedOrdinary
                    ?.takeIf { FailoverGroup.isAllowedAutomaticTarget(it, profiles.nodes, current) }
                // The switch says which of two answers to prefer, and both are deliberate.
                //
                // Remembering is predictable: the tunnel comes back to the server it left. Not
                // remembering runs the ordinary choice — over the same pool a failover would use,
                // which is the list the user curated, never the whole subscription.
                //
                // The pool is the point. Choosing "the fastest server that is not on the mobile
                // list" would range over the entire subscription — hundreds of servers the user
                // never nominated for anything — and pick whichever happened to answer quickest.
                // The failover list exists precisely to say which servers are acceptable to be
                // moved onto, and coming home is a move like any other.
                // Only coming home to Wi-Fi. On cellular there is no server to come back to —
                // the tunnel never left one, it is being moved off the list for the first time —
                // and the remembered id is whatever Wi-Fi last had, which is not an answer to
                // "which ordinary server works on this cellular network".
                if (transport == NetworkTransport.Wifi &&
                    current.restoreWifiNodeOnWifi &&
                    remembered != null
                ) {
                    savedOrdinaryNodeId = null
                    // Its own line, without a delay: nothing was measured on this path, and the
                    // shared one printed an empty "( ms)".
                    logs.info(R.string.log_mobile_back_remembered, remembered.name)
                    noteSwitch(remembered)
                    launcher.switchTo(remembered)
                    return true
                }
                // The whole list on cellular, for the same reason the failover path measures it
                // whole there: a sample of seven that happens to be dead would conclude the
                // ordinary servers are unreachable from this network and leave the tunnel on the
                // mobile list for the rest of the trip.
                val whole = current.preferOrdinaryOnCellular &&
                    transport == NetworkTransport.Cellular
                val pool = FailoverGroup.preferSwitchable(
                    ordinaryPoolFor(savedOrdinary ?: carrying, current.mobileNodeIds, whole),
                    configs?.switchable?.value.orEmpty(),
                )
                if (pool.isEmpty()) return true
                val chosen = measureAndPick(pool) ?: return false
                savedOrdinaryNodeId = null
                // Named by the network the phone is on. This branch also runs on cellular, when
                // the ordinary servers go first, and used to say "Wi-Fi is back" there too: a
                // journal from LTE read as if the phone had been on Wi-Fi.
                val line = if (transport == NetworkTransport.Wifi) {
                    R.string.log_mobile_back
                } else {
                    R.string.log_mobile_ordinary_first
                }
                logs.info(line, chosen.node.name, chosen.millis.toString())
                noteSwitch(chosen.node)
                launcher.switchTo(chosen.node)
            }
        }
        return true
    }

    /**
     * Stamps a move so the cooldowns can see it.
     *
     * Moving because the phone changed network is a move like any other, and it used to leave this
     * clock untouched — so the moment the tunnel landed on a cellular server, every cooldown was
     * measured from whenever the last *failover* had been, usually long enough ago to count as
     * expired. The policy would then be free to decide, on the very next probe, that it was time
     * to go home to the Wi-Fi server the phone had just left.
     */
    private fun noteSwitch(node: ProxyNode) {
        lastSwitchAtMillis = elapsedRealtimeMillis()
        // Recorded as this watchdog's own doing. Without it the probe loop compares the server now
        // carrying traffic against the last server a *failover* chose, finds them different, and
        // reads the mismatch as the user having tapped something — then forgets the way home. A
        // move onto the mobile list is not somebody choosing by hand; it is this object choosing.
        autoChosenId = node.id
    }

    /**
     * Which servers are acceptable on an ordinary network, in the order a failover would consider
     * them.
     *
     * The pool is the user's own failover list, or their subscription when they have not named
     * one — the same pool [swapAwayFrom] draws from, and for the same reason: these are the
     * servers they have said they are willing to be on.
     */
    private fun ordinaryPoolFor(
        anchor: ProxyNode,
        mobileIds: Set<String>,
        whole: Boolean = false,
    ): List<ProxyNode> {
        val currentSettings = settings.value
        val eligible = FailoverGroup.candidates(
            nodes = profiles.nodes,
            selected = anchor,
            latencies = profiles.state.value.latencies,
            limit = if (whole) FailoverGroup.NO_LIMIT else FailoverGroup.roomFor(mobileIds.size),
            chosen = currentSettings.failoverNodeIds,
            exclude = mobileIds,
            filterSettings = currentSettings,
        )
        return if (whole) eligible else FailoverGroup.sample(eligible)
    }

    private data class Measured(val node: ProxyNode, val millis: Int)

    /**
     * What the core measured through each candidate, or nothing if it could not be asked.
     *
     * This is the measurement that matches the diagnosis. A server is left because traffic stopped
     * coming back through it, and the replacement used to be chosen by dialling candidates' ports
     * from the phone — a probe the app's own code describes as blind to exactly this failure,
     * since a server under interference answers on its port and carries nothing. Asking the core
     * to pull a page through each member of the group measures the same property the departure was
     * decided on.
     *
     * Falls back rather than fails: without a live tunnel, or when the answers do not arrive in
     * time, the caller measures the old way. A worse number is better than no candidate at all.
     */
    private suspend fun coreMeasured(candidates: List<ProxyNode>): Map<String, LatencyResult> {
        // One call, every candidate, and it returns when they have all answered or timed out.
        //
        // The old core made this the longest method in the file. sing-box streamed its url-test
        // results — the table filled in one server at a time and was republished on every answer —
        // so this side had to decide when to stop waiting, and deciding it wrongly was expensive.
        // Stopping at the first snapshot handed the chooser a pool of one: six candidates with no
        // number are indistinguishable from six that failed, and a random draw from a list of
        // length one is not a draw at all, so a subscription's worth of phones piled onto the same
        // replacement. A journal caught it twice inside fifteen minutes as `core measured 1/7
        // candidates`. Waiting for the table to be *complete* was the opposite mistake, because a
        // server that fails the test never appears in it at all and the wait would spend the whole
        // budget every time.
        //
        // Xray is asked for all of them at once, so there is no partial table to mistake for a
        // complete one and nothing here to get wrong.
        val delays = tunnel.measureThroughTunnel(candidates)
        if (delays.isEmpty()) return emptyMap()

        val now = System.currentTimeMillis()
        val measured = delays.mapValues { (id, millis) ->
            LatencyResult(id, millis, now, failed = false)
        }
        measured.values.forEach(profiles::recordLatency)
        logs.trace(TAG, "core measured ${measured.size}/${candidates.size} candidates through themselves")
        return measured
    }

    /** A pool and what measuring it produced, so the caller can choose without measuring twice. */
    private data class Pool(
        val pool: List<ProxyNode>,
        val measured: Map<String, LatencyResult>,
        /** Whether [measured] came from the core rather than from a handshake. */
        val coreConfirmed: Boolean,
    )

    /**
     * The servers the user nominated for cellular, measured and ready to choose from.
     *
     * Null when there is nothing to fall back to. An empty list is an answer rather than a gap —
     * these and no others may carry cellular traffic — which is the same reading applyTransport
     * gives it, and the reason nothing here reaches for ordinary spares to fill the space.
     *
     * @param blind whether a bare TCP/TLS probe may stand in when the core names nobody. It may on
     *   the ordinary path, which has already spent its core measurement on other servers and has
     *   no other way left to tell a dead list from a slow one. It may not when this is being asked
     *   *because* the core has gone quiet twice running: a handshake is precisely the evidence that
     *   run proved worthless, and answering a blind round with a blind round is how the hold came
     *   to be needed in the first place.
     */
    private suspend fun mobileFallback(dead: ProxyNode, mobileIds: Set<String>, blind: Boolean): Pool? {
        val preferredIds = currentZonePreferredNodeIds()
        val pool = FailoverGroup.preferSwitchable(
            profiles.nodes.filter {
                it.id in mobileIds && it.id != dead.id && it.settings != ProxySettings.Direct
            },
            configs?.switchable?.value.orEmpty(),
        ).let { sortWithPreferredIds(it, preferredIds) }
        if (pool.isEmpty()) return null

        logs.info(R.string.log_cellular_ordinary_dead, pool.size)
        val measured = coreMeasured(pool)
        if (measured.isNotEmpty() || !blind) return Pool(pool, measured, coreConfirmed = measured.isNotEmpty())

        return Pool(
            pool,
            latencyTester.measureAll(pool, settings.value.pingMode) { result ->
                profiles.recordLatency(result)
            }.associateBy { it.nodeId },
            coreConfirmed = false,
        )
    }

    /**
     * Measures a pool from where the phone is standing now, and picks from what answered.
     *
     * The measuring is the point. An earlier version read the stored numbers instead, to save a
     * few handshakes on somebody's paid data — and the numbers it read had been taken on home
     * Wi-Fi, which says nothing whatever about the same servers reached over cellular from a
     * street. Choosing a mobile server by its Wi-Fi latency is choosing by a measurement of a
     * different thing.
     *
     * Selection is [FailoverChoice], exactly as in an ordinary failover: unanswered servers are
     * out, servers half again slower than the pack's median are out, and the winner is drawn at
     * random from the rest rather than being the fastest — so a subscription's worth of phones
     * leaving home at nine in the morning do not all land on the same server.
     */
    private suspend fun measureAndPick(pool: List<ProxyNode>): Measured? {
        val candidates = pool.filter { it.settings != ProxySettings.Direct }
        if (candidates.isEmpty()) return null

        val measured = latencyTester.measureAll(candidates, settings.value.pingMode) { result ->
            profiles.recordLatency(result)
        }
        val fresh = measured.associateBy { it.nodeId }
        val winner = FailoverChoice.pick(candidates, fresh) ?: return null
        return Measured(winner, fresh[winner.id]?.millis ?: 0)
    }

    /** Follows the tunnel: a watch runs for exactly as long as one connection lives. */
    fun start() {
        watchTransport()
        watchGeoZones()
        scope.launch {
            tunnel.state.collectLatest { state ->
                when (state) {
                    is VpnState.Connected -> restartWatch()
                    // A switch passes back through Connecting on its way to Connected. The way
                    // home has to survive that, or the switch this watchdog just made would erase
                    // the very thing it is meant to undo.
                    is VpnState.Connecting -> stopWatch()
                    else -> {
                        stopWatch()
                        forgetHome()
                        // The give-up counter is scoped to one connection, and this object is a
                        // singleton: without clearing it, a server penalised at breakfast was
                        // still barred from being returned to at midnight, across every
                        // disconnect in between, until the process itself died.
                        failbacks.clear()
                        blindEscapes = 0
                        warmedZoneNode = null
                        warmedClusterId = null
                        outsideZoneSinceMillis = 0L
                        geoSwitchedFromOrdinaryId = null
                        geoHandledInsideClusterId = null
                        // The fallback resolver lasts exactly as long as the connection that
                        // needed it. A resolver that was down twenty minutes ago is the likeliest
                        // thing in the world to be up again, and one that stayed swapped until
                        // somebody noticed would be a setting the user never chose.
                        configs?.useDnsFallback(false)
                        configs?.forgetDocument()
                    }
                }
            }
        }
    }

    private fun watchGeoZones() {
        val monitor = geoMonitor ?: return
        scope.launch {
            combine(
                monitor.proximity,
                tunnel.state,
                tunnel.transport,
                settings.settings.map {
                    GeoZoneFlags(it.geoZonesActive, it.geoPreemptiveSwitch, it.geoAutoReturnOrdinary)
                }.distinctUntilChanged(),
            ) { proximity, vpnState, transport, flags ->
                val trigger = when (proximity) {
                    is ZoneProximity.Outside -> GeoTrigger.Outside
                    is ZoneProximity.Approaching -> GeoTrigger.Approaching(
                        clusterId = proximity.cluster.id,
                        workingNodeIds = proximity.cluster.workingNodeIds,
                    )
                    is ZoneProximity.Inside -> GeoTrigger.Inside(
                        clusterId = proximity.cluster.id,
                        kind = proximity.cluster.kind,
                        matchedByCellTower = proximity.matchedByCellTower,
                        workingNodeIds = proximity.cluster.workingNodeIds,
                    )
                }
                GeoWatchState(
                    trigger = trigger,
                    connected = vpnState is VpnState.Connected,
                    cellular = transport == NetworkTransport.Cellular,
                    flags = flags,
                )
            }
                .distinctUntilChanged()
                .collectLatest { watch ->
                    if (!watch.cellular || !watch.flags.enabled) {
                        geoHandledInsideClusterId = null
                    }
                    if (!watch.connected || !watch.cellular || !watch.flags.enabled) {
                        outsideZoneSinceMillis = 0L
                        return@collectLatest
                    }
                    val currentSettings = settings.value
                    val mobileIds = currentSettings.mobileNodeIds
                    val carrying = profiles.selectedNode() ?: return@collectLatest

                    when (val trigger = watch.trigger) {
                        is GeoTrigger.Approaching -> {
                            outsideZoneSinceMillis = 0L
                            geoHandledInsideClusterId = null
                            if (!watch.flags.preemptive || mobileIds.isEmpty()) return@collectLatest
                            if (carrying.id in mobileIds) return@collectLatest
                            monitor.requestHighAccuracyBurst(force = false)
                            val freshWarm = warmedClusterId == trigger.clusterId &&
                                (elapsedRealtimeMillis() - warmedZoneAtMillis) < WARMED_TTL_MILLIS
                            if (freshWarm && warmedZoneNode != null) return@collectLatest

                            logs.trace(
                                TAG,
                                "geozone prewarm start cluster=${trigger.clusterId} " +
                                    "preferred=${trigger.workingNodeIds.size} mobilePool=${mobileIds.size}",
                            )
                            val chosen = measureAndPickMobileForZone(
                                mobileIds = mobileIds,
                                preferredIds = trigger.workingNodeIds,
                            ) ?: run {
                                logs.trace(TAG, "geozone prewarm found no live mobile server")
                                return@collectLatest
                            }
                            warmedZoneNode = chosen
                            warmedClusterId = trigger.clusterId
                            warmedZoneAtMillis = elapsedRealtimeMillis()
                            val distance = (monitor.proximity.value as? ZoneProximity.Approaching)
                                ?.distanceMeters ?: APPROACH_FALLBACK_DISTANCE_M
                            logs.trace(
                                TAG,
                                "geozone prewarm ready cluster=${trigger.clusterId} " +
                                    "node=${chosen.node.name} ms=${chosen.millis} dist=${distance}m",
                            )
                            logs.info(
                                R.string.log_geozone_prewarmed,
                                distance,
                                chosen.node.name,
                                chosen.millis,
                            )
                        }

                        is GeoTrigger.Inside -> {
                            outsideZoneSinceMillis = 0L
                            if (trigger.kind != ZoneKind.Whitelist) return@collectLatest
                            if (!watch.flags.preemptive || mobileIds.isEmpty()) return@collectLatest
                            if (geoHandledInsideClusterId == trigger.clusterId) return@collectLatest
                            if (carrying.id in mobileIds) {
                                geoHandledInsideClusterId = trigger.clusterId
                                return@collectLatest
                            }

                            val cached = warmedZoneNode?.takeIf { warm ->
                                warm.node.id in mobileIds &&
                                    (elapsedRealtimeMillis() - warmedZoneAtMillis) < WARMED_USE_TTL_MILLIS &&
                                    profiles.nodes.any { it.id == warm.node.id }
                            }
                            val chosen = cached ?: measureAndPickMobileForZone(
                                mobileIds = mobileIds,
                                preferredIds = trigger.workingNodeIds,
                            ) ?: run {
                                logs.trace(TAG, "geozone inside ${trigger.clusterId}: no live mobile server")
                                return@collectLatest
                            }

                            warmedZoneNode = null
                            savedOrdinaryNodeId = carrying.id
                            geoSwitchedFromOrdinaryId = carrying.id
                            val logRes = if (trigger.matchedByCellTower) {
                                R.string.log_geozone_switched_tower
                            } else {
                                R.string.log_geozone_switched_in
                            }
                            logs.trace(
                                TAG,
                                "geozone enter switch cluster=${trigger.clusterId} " +
                                    "cached=${cached != null} tower=${trigger.matchedByCellTower} " +
                                    "from=${carrying.name} to=${chosen.node.name} ms=${chosen.millis}",
                            )
                            logs.info(logRes, chosen.node.name, chosen.millis)
                            confirmedTransport = NetworkTransport.Cellular
                            noteSwitch(chosen.node)
                            geoHandledInsideClusterId = trigger.clusterId
                            launcher.switchTo(chosen.node)
                        }

                        GeoTrigger.Outside -> {
                            geoHandledInsideClusterId = null
                            if (!watch.flags.autoReturn || mobileIds.isEmpty()) return@collectLatest
                            if (carrying.id !in mobileIds) return@collectLatest
                            val canReturnOnCellular = currentSettings.preferOrdinaryOnCellular
                            if (!canReturnOnCellular) return@collectLatest

                            val now = elapsedRealtimeMillis()
                            if (outsideZoneSinceMillis == 0L) outsideZoneSinceMillis = now
                            val remaining = OUTSIDE_RETURN_DELAY_MS - (now - outsideZoneSinceMillis)
                            if (remaining > 0L) {
                                logs.trace(TAG, "geozone left zone, waiting ${remaining / 1000}s before testing ordinary servers")
                                delay(remaining)
                            }

                            if (tunnel.state.value !is VpnState.Connected ||
                                tunnel.transport.value != NetworkTransport.Cellular ||
                                !settings.value.geoZonesActive ||
                                !settings.value.geoAutoReturnOrdinary
                            ) {
                                return@collectLatest
                            }
                            if (monitor.proximity.value !is ZoneProximity.Outside) return@collectLatest

                            val sinceLastAttempt = elapsedRealtimeMillis() - lastAutoReturnAttemptAtMillis
                            if (lastAutoReturnAttemptAtMillis != 0L && sinceLastAttempt < AUTO_RETURN_RETRY_COOLDOWN_MS) {
                                return@collectLatest
                            }
                            lastAutoReturnAttemptAtMillis = elapsedRealtimeMillis()

                            val activeCarrying = profiles.selectedNode() ?: return@collectLatest
                            if (activeCarrying.id !in settings.value.mobileNodeIds) return@collectLatest

                            val currentSettings = settings.value
                            val savedOrdinary = (geoSwitchedFromOrdinaryId ?: savedOrdinaryNodeId)
                                ?.let { id -> profiles.nodes.firstOrNull { it.id == id } }
                                ?.takeIf { it.id !in currentSettings.mobileNodeIds && it.settings != ProxySettings.Direct }
                            val remembered = savedOrdinary
                                ?.takeIf { FailoverGroup.isAllowedAutomaticTarget(it, profiles.nodes, currentSettings) }

                            val pool = FailoverGroup.preferSwitchable(
                                buildList {
                                    if (remembered != null) add(remembered)
                                    addAll(ordinaryPoolFor(savedOrdinary ?: activeCarrying, currentSettings.mobileNodeIds, whole = true))
                                }.distinctBy { it.id },
                                configs?.switchable?.value.orEmpty(),
                            )
                            if (pool.isEmpty()) return@collectLatest

                            val measured = coreMeasured(pool)
                            val winner = FailoverChoice.pick(pool, measured) ?: run {
                                logs.trace(TAG, "geozone outside return aborted: ${pool.size} ordinary servers failed core test")
                                return@collectLatest
                            }
                            val latency = measured[winner.id]?.millis ?: 0
                            savedOrdinaryNodeId = null
                            geoSwitchedFromOrdinaryId = null
                            confirmedTransport = NetworkTransport.Cellular
                            logs.trace(TAG, "geozone outside return -> ${winner.name} (${latency}ms)")
                            logs.info(R.string.log_geozone_returned_ordinary, winner.name, latency)
                            noteSwitch(winner)
                            launcher.switchTo(winner)
                        }
                    }
                }
        }
    }

    private suspend fun measureAndPickMobileForZone(
        mobileIds: Set<String>,
        preferredIds: List<String>,
    ): Measured? {
        val rawPool = profiles.nodes.filter {
            it.id in mobileIds && it.settings != ProxySettings.Direct
        }
        if (rawPool.isEmpty()) return null
        val pool = sortWithPreferredIds(
            FailoverGroup.preferSwitchable(rawPool, configs?.switchable?.value.orEmpty()),
            preferredIds,
        )
        val coreResults = coreMeasured(pool)
        val measured = coreResults.ifEmpty {
            latencyTester.measureAll(pool, settings.value.pingMode) { result ->
                profiles.recordLatency(result)
            }.associateBy { it.nodeId }
        }
        val preferredPool = if (preferredIds.isNotEmpty()) {
            val proven = pool.filter { it.id in preferredIds && measured[it.id]?.failed == false }
            if (proven.isNotEmpty()) proven else pool
        } else {
            pool
        }
        val winner = FailoverChoice.pick(preferredPool, measured) ?: return null
        return Measured(winner, measured[winner.id]?.millis ?: 0)
    }

    private fun geoTraceSummary(): String {
        if (!settings.value.geoZonesActive) return ""
        val monitor = geoMonitor ?: return ""
        val coord = monitor.lastValidLatLon.value
        val hex = coord?.let { HexCoord.fromLatLon(it.latitude, it.longitude).key } ?: "no-fix"
        val tower = monitor.currentSample.value?.cellTowerId?.toString() ?: "-"
        val spoof = if (monitor.spoofDetected.value) " spoof=1" else ""
        val prox = when (val p = monitor.proximity.value) {
            ZoneProximity.Outside -> "Outside"
            is ZoneProximity.Approaching -> "Approaching(${p.cluster.id},${p.distanceMeters}m)"
            is ZoneProximity.Inside -> "Inside(${p.cluster.id},${p.cluster.kind},tower=${p.matchedByCellTower})"
        }
        return "geo=[hex=$hex prox=$prox tower=$tower$spoof] "
    }

    private fun currentZonePreferredNodeIds(): List<String> = when (val prox = geoMonitor?.proximity?.value) {
        is ZoneProximity.Inside -> prox.cluster.workingNodeIds
        is ZoneProximity.Approaching -> prox.cluster.workingNodeIds
        else -> emptyList()
    }

    private fun sortWithPreferredIds(pool: List<ProxyNode>, preferredIds: List<String>): List<ProxyNode> {
        if (preferredIds.isEmpty()) return pool
        return pool.sortedBy { node ->
            val index = preferredIds.indexOf(node.id)
            if (index < 0) Int.MAX_VALUE else index
        }
    }

    private fun restartWatch() {
        watching?.cancel()
        watching = scope.launch {
            logs.trace(
                TAG,
                "watch started, grace ${GRACE_MILLIS / 1000}s then probe, then every " +
                    "${FailoverPolicy.PROBE_INTERVAL_MILLIS / 1000}s " +
                    "(${FailoverPolicy.SUSPECT_PROBE_INTERVAL_MILLIS / 1000}s after a failure, " +
                    "autoFailover=${settings.value.autoFailover})",
            )
            // A tunnel that just came up has not had time to break, and the core is still
            // settling. Probing into that only produces a false alarm.
            // Collected into a conflated channel rather than raced against directly, because a
            // handover that arrives *during* a probe would otherwise fall on the floor: the flow
            // has no replay, and between cycles there is no subscriber to buffer it. Conflated
            // because two handovers in a row still only pose one question, and it is the same one.
            val nudges = Channel<Nudge>(Channel.CONFLATED)
            // Children of this watch, so they die with it: cancelling `watching` cancels the
            // collectors too, and there is nothing to unwind by hand.
            launch { tunnel.handovers.collect { nudges.trySend(Nudge.Handover(it)) } }
            launch { tunnel.wakeups.collect { nudges.trySend(Nudge.Awake) } }

            // A group's members are measured straight away rather than after the grace. The core
            // starts on the provider's first choice, and that one being down is exactly what a
            // group exists to route around; the grace is there to spare probes a settling core,
            // and this is not a probe of the tunnel but a choice of road inside it.
            groups.tunnelRestarted()
            profiles.selectedNode()?.takeIf { it.group != null }?.let { groups.choose(it, "connected") }

            // Subscribed before the grace, not after it. These flows have no replay, so fifteen
            // seconds of listening to nothing meant every network change in the first fifteen
            // seconds of a tunnel was lost — and the first fifteen seconds, right after a switch
            // or a reconnect, is exactly when the phone is most likely to be moving between
            // networks. The channel holds whatever arrives during the wait.
            delay(GRACE_MILLIS)

            var failures = 0
            var recoveries = 0
            // Names that failed to resolve in a row, and whether the user has already been told.
            var dnsFailures = 0
            // Cumulative counter read at every probe, so the difference is what arrived between
            // two of them.
            var lastDownloadBytes = tunnel.traffic.value.downloadBytes
            var vetoes = 0
            // Whether the very first thing this tunnel was asked came back a failure.
            //
            // The check below used to read `firstProbe` directly, and could not ever be true:
            // leaving requires two failures in a row, which cannot have happened before the second
            // pass, and by the second pass `firstProbe` is false. So the penalty it guards was
            // dead code, and the round trip it was written to stop — going home to a server that
            // answers on its port and carries nothing, then leaving again seconds later — kept
            // repeating until MAX_FAILBACKS ran out, at the cost of a second outage.
            var firstProbeFailed = false
            var dnsReported = false
            // Only so the hold is announced once per outage rather than every probe.
            var offline = false
            var dozing = false
            // The grace above is the wait before the first probe. Waiting again at the top of the
            // first pass made it the grace *plus* a full interval — thirty-five seconds before the
            // tunnel was asked anything, where the comment on the grace promises fifteen. It cost
            // twenty seconds on every genuine outage, measured on a phone: a server that carried
            // nothing from the moment it came up was left forty seconds later, and twenty of those
            // were this.
            var firstPass = true
            var movedTo: String? = null
            // Wall of its own, so a screen that comes on twice in three seconds does not buy two
            // probes. Monotonic, like everything else here that measures elapsed time.
            var lastProbeAtMillis = 0L
            while (isActive) {
                // Whether this is the first thing asked of the tunnel since it came up. Used to
                // tell a return that was a mistake from a server that worked and then died.
                val firstProbe = firstPass
                // Slow while the server answers, fast once one probe has failed: the wait shrinks
                // exactly when the user is sitting through an outage. See the policy for why.
                //
                // The wait ends early when the ground moves. A handover has just killed every
                // connection pinned to the old interface, so whether this server still works is a
                // question with a fresh answer — waiting out the clock to ask it is up to twenty
                // seconds of an outage the user is already feeling.
                movedTo = null
                if (firstPass) {
                    firstPass = false
                } else {
                    val nudge = withTimeoutOrNull(FailoverPolicy.nextProbeDelayMillis(failures)) {
                        nudges.receive()
                    }
                    when (nudge) {
                        is Nudge.Handover -> {
                            movedTo = nudge.name
                            logs.trace(TAG, "handover to ${nudge.name}, probing early")
                            // Measured after the core has had a moment to re-dial. Probing into
                            // the gap a handover opens measures the handover, not the server, and
                            // that reading would cost a switch every time somebody walked out of
                            // Wi-Fi range.
                            delay(FailoverPolicy.HANDOVER_SETTLE_MILLIS)
                        }

                        // The phone was asleep, so this loop was too — see TunnelController.wakeups
                        // for the measurements. Nothing was reset and nothing needs to settle; the
                        // point is only to have looked before the user does.
                        Nudge.Awake -> {
                            val since = elapsedRealtimeMillis() - lastProbeAtMillis
                            if (since < FailoverPolicy.SUSPECT_PROBE_INTERVAL_MILLIS) continue
                            logs.trace(TAG, "phone is awake after ${since / 1000}s, probing early")
                        }

                        null -> Unit
                    }
                }
                // Deep Doze suspends network access; probing inside it measures Doze rather than
                // the server and can trigger blind failover storms while the phone sleeps. Leaving
                // idle emits a wakeup nudge, so the tunnel is checked promptly once the phone wakes.
                if (isDeviceIdle()) {
                    failures = 0
                    if (!dozing) {
                        dozing = true
                        logs.trace(TAG, "device is in idle mode (Doze), holding failover probes")
                    }
                    continue
                }
                if (dozing) {
                    dozing = false
                    logs.trace(TAG, "device left idle mode, resuming failover probes")
                }

                // Looked at on the provider's schedule whatever the failover switch says: choosing
                // among a group's members is how that one server works, not a move to another one.
                profiles.selectedNode()
                    ?.takeIf { it.group != null && tunnel.hasNetwork.value && groups.due(it) }
                    ?.let { groups.choose(it, "scheduled") }

                if (!settings.value.autoFailover) {
                    failures = 0
                    continue
                }

                // A phone with no working internet of its own says nothing about the server
                // carrying the tunnel, and counting that as the server's failure is how a lift
                // came to read as "this server is dead". A journal caught it exactly: three
                // different servers timing out within two minutes, the tunnel moved off one that
                // was working, every open connection dropped, and the replacement failing a
                // moment later for the same reason.
                //
                // Android's own verdict rather than a request of ours — see the service for why
                // asking a host directly would be worse than useless from this country.
                if (!tunnel.hasNetwork.value) {
                    failures = 0
                    if (!offline) {
                        offline = true
                        logs.trace(TAG, "the phone has no internet of its own, holding")
                    }
                    continue
                }
                if (offline) {
                    offline = false
                    logs.trace(TAG, "internet is back, resuming")
                }
                val current = profiles.selectedNode() ?: continue

                // Choosing a server by hand is the freshest statement of intent there is, and it
                // retires whatever this watchdog was still trying to undo.
                if (autoChosenId != null && current.id != autoChosenId) forgetHome()

                // A subscription refresh retires ids, so the saved server can stop existing. Then
                // there is nowhere to go back to and the memory is only a probe against a ghost.
                val home = homeNode?.let { saved -> profiles.nodes.firstOrNull { it.id == saved.id } }
                    ?.takeIf { FailoverGroup.isAllowedAutomaticTarget(it, profiles.nodes, settings.value) }
                if (homeNode != null && home == null) forgetHome()

                // Probed first, and always: the count of good probes in a row is what the
                // policy weighs against the count of bad ones.
                if (home != null) {
                    val revived = latencyTester.measure(home, settings.value.pingMode)
                    profiles.recordLatency(revived)
                    recoveries = if (revived.failed) 0 else recoveries + 1
                } else {
                    recoveries = 0
                }

                // The server carrying traffic is asked of the tunnel, not of its own port.
                //
                // A direct probe answers "is the port open", and the failure this watchdog exists
                // to catch is a server whose port is open and whose sessions die anyway — the
                // ordinary shape of DPI interference. Only the through-tunnel check sees that.
                // Candidates and the home node keep the direct probe below: there is no tunnel to
                // them to ask through.
                lastProbeAtMillis = elapsedRealtimeMillis()
                val throughTunnel = tunnelHealth.passes()
                val alive = throughTunnel
                    ?: !latencyTester.measure(current, settings.value.pingMode).failed

                // Bytes that arrived through the tunnel outrank the probe's opinion of it.
                //
                // The probe is one plain HTTP request to one host, and it fails for reasons that
                // have nothing to do with the exit: a momentary stall, a slow round trip past the
                // five-second limit, that one host being throttled where everything else is not.
                // Measured on a phone over an evening it failed 13.5% of the time — and eight of
                // the ten servers it condemned were, in the same seconds, carrying the owner's
                // own connections without a single error.
                //
                // Download is the half that cannot be faked. A dead exit still accepts whatever
                // the phone uploads into it; only a live one sends bytes back. So if traffic has
                // been arriving since the last probe, the exit works, whatever the probe says.
                //
                // Bounded, because a server can rot while an old connection keeps trickling: after
                // three vetoes in a row the probe is believed anyway.
                val arrived = tunnel.traffic.value.downloadBytes
                val sinceLastProbe = arrived - lastDownloadBytes
                lastDownloadBytes = arrived
                val vetoed = !alive &&
                    sinceLastProbe >= FailoverPolicy.TRAFFIC_VETO_BYTES &&
                    vetoes < FailoverPolicy.MAX_TRAFFIC_VETOES
                if (vetoed) {
                    vetoes++
                    logs.trace(
                        TAG,
                        "probe failed but $sinceLastProbe bytes arrived since the last one — " +
                            "the exit is carrying traffic " +
                            "(veto $vetoes/${FailoverPolicy.MAX_TRAFFIC_VETOES})",
                    )
                } else if (alive) {
                    vetoes = 0
                    if (throughTunnel == true) {
                        blindEscapes = 0
                    }
                }

                failures = if (alive || vetoed) 0 else failures + 1
                if (failures == 1 &&
                    tunnel.transport.value == NetworkTransport.Cellular &&
                    settings.value.geoZonesActive
                ) {
                    geoMonitor?.requestHighAccuracyBurst(force = true)
                }
                if (alive &&
                    tunnel.transport.value == NetworkTransport.Cellular &&
                    settings.value.geoZonesActive &&
                    tunnel.hasNetwork.value
                ) {
                    val sample = geoMonitor?.freshSampleOrNull()
                    if (sample != null) {
                        val tower = sample.cellTowerId
                        val hex = HexCoord.fromLatLon(sample.latitude, sample.longitude)
                        val mobileIds = settings.value.mobileNodeIds
                        val onMobile = current.id in mobileIds
                        geoZones?.recordBreadcrumb(
                            latitude = sample.latitude,
                            longitude = sample.longitude,
                            onMobileList = onMobile,
                            failed = false,
                        )
                        if (onMobile) {
                            geoZones?.recordMobileOutcome(
                                hex = hex,
                                cellTowerId = tower,
                                nodeId = current.id,
                                millis = profiles.state.value.latencies[current.id]?.millis,
                                passed = true,
                            )
                        } else {
                            geoZones?.recordOrdinaryOutcome(hex = hex, cellTowerId = tower, passed = true)
                        }
                    }
                }
                // A group whose member stopped carrying traffic is not a dead server while another
                // member answers: the road moves inside it, and the count starts again. Only when no
                // member answers does the failure count towards leaving it for another server.
                if (failures > 0 && current.group != null &&
                    groups.choose(current, "probe failed", avoidPinned = true)
                ) {
                    failures = 0
                }
                if (firstProbe) firstProbeFailed = failures > 0
                if (!alive && failures < FailoverPolicy.FAILURES_BEFORE_SWAP) {
                    logs.debug(
                        // Two different diagnoses, and telling them apart is most of the value of
                        // reading this journal: a server that stopped answering is somebody else's
                        // outage, one that answers while carrying nothing is being interfered with.
                        if (throughTunnel == false) {
                            R.string.log_failover_no_traffic
                        } else {
                            R.string.log_failover_no_answer
                        },
                        current.name,
                        failures,
                        FailoverPolicy.FAILURES_BEFORE_SWAP,
                    )
                }

                // Asked only of a tunnel that has just proved it carries traffic. The two
                // probes differ by one routing rule — see ProbeTargets — so a failure here with a
                // pass above means the resolver, and nothing else, has stopped working. Asking it
                // of a broken tunnel would blame DNS for somebody else's outage.
                //
                // And asked only about a resolver somebody chose. The shipped default is not
                // policed at all — see XrayConfigFactory.isShippedResolver for the three
                // rebuilds that bought — so the query is not sent, not merely ignored: it is one
                // DoH round trip every twenty seconds, on somebody's mobile data, to answer a
                // question nothing is allowed to act on.
                //
                // The resolver judged is the one the running core was handed, not the one the
                // settings name. With the provider's routing on they are different resolvers.
                // Judging the user's resolver left a dead provider resolver unpoliced whenever the
                // user's was the default, and blamed the user's resolver when it was not. A
                // provider's resolver counts as chosen; see DnsInForce.policed for why.
                //
                // No document in force means no probe inbound either, so there is nothing to ask.
                val dns = configs?.dns?.value
                val policed = dns?.policed == true
                val resolving =
                    if (alive && policed) tunnelHealth.resolves() else null
                when (resolving) {
                    true -> {
                        dnsFailures = 0
                        dnsReported = false
                    }
                    // The first lookup a new tunnel makes is not evidence of anything, and this
                    // was measured rather than guessed: on three different servers the first DoH
                    // query after a restart came back EOF and every one after it succeeded. The
                    // encrypted resolver has its own connection to open, through a tunnel that is
                    // itself seconds old, and it opens it exactly once.
                    //
                    // Counting it spent one of the two strikes before the resolver had been asked
                    // anything real, which turned "one bad lookup" into a resolver swap on a
                    // resolver that was fine.
                    false -> if (firstProbe) {
                        logs.trace(TAG, "first dns lookup after connect failed, not counting it")
                    } else if (tunnelHealth.passes() == false) {
                        // The tunnel probe that licensed this question is five seconds old, and
                        // five seconds is long enough for a flaky exit to have died in between.
                        // That is not a hypothetical: it swapped a working resolver on a phone
                        // whose server was answering every other probe — the DNS check timed out
                        // for the same reason the tunnel check did thirty seconds later, and only
                        // one of the two carries the word "dns" in its name.
                        //
                        // So the verdict is re-taken at the moment of the failure rather than
                        // inherited from before it. A tunnel that fails right now means the exit
                        // is the fault, and the resolver keeps its record clean.
                        logs.trace(TAG, "dns failed, but so does the tunnel now — not the resolver")
                    } else {
                        dnsFailures++
                    }
                    null -> Unit
                }

                val sinceSwitch = elapsedRealtimeMillis() - lastSwitchAtMillis
                val decision = FailoverPolicy.decide(
                    consecutiveFailures = failures,
                    consecutiveHomeRecoveries = recoveries,
                    hasHome = home != null,
                    failbacksSoFar = failbacks[home?.id] ?: 0,
                    millisSinceLastSwitch = sinceSwitch,
                    afterHandover = movedTo != null,
                )

                // One line per probe cycle, to logcat rather than the journal. Every input the
                // policy saw and the verdict it reached, so a decision that looks wrong on the
                // phone can be read back afterwards instead of guessed at. The journal stays for
                // the user; this is for whoever is holding a cable.
                logs.trace(
                    TAG,
                    "probe current=${current.name} tunnel=${throughTunnel ?: "n/a"} alive=$alive " +
                        "fail=$failures/${FailoverPolicy.FAILURES_BEFORE_SWAP} " +
                        "home=${home?.name ?: "-"} recover=$recoveries/" +
                        "${FailoverPolicy.PROBES_BEFORE_FAILBACK} " +
                        "failbacks=${failbacks[home?.id] ?: 0} " +
                        "sinceSwitch=${if (lastSwitchAtMillis == 0L) "never" else "${sinceSwitch / 1000}s"} " +
                        "dns=${resolving ?: "n/a"}/$dnsFailures " +
                        // Told apart from the `n/a` a dead tunnel produces: same word, opposite
                        // reason, and reading the journal afterwards depends on the difference.
                        (if (!policed) "dns-unpoliced " else "") +
                        (if (dns?.provider == true) "dns-provider " else "") +
                        (if (dns?.fallback == true) "dns-fallback " else "") +
                        (if (movedTo != null) "handover=$movedTo " else "") +
                        geoTraceSummary() +
                        "-> $decision",
                )

                // Failures are only counted while a document is in force (see `policed`), so
                // `dns` describes the document whose resolver just failed.
                if (dns != null && dnsFailures >= FailoverPolicy.DNS_FAILURES_BEFORE_FALLBACK) {
                    dnsFailures = 0
                    // What the core is querying: the provider's resolver when its routing is on and
                    // it sent some, the user's otherwise, the fallback once it has taken over.
                    val resolver = dns.resolver
                    when {
                        // Already on the fallback and it is failing too. There is nothing else to
                        // reach for, and saying so is the only useful thing left: the fault is
                        // almost certainly not the resolver at this point.
                        dns.fallback -> if (!dnsReported) {
                            dnsReported = true
                            // The fallback is what is failing now, and it is the resolver in
                            // force. The line reads "the fallback resolver (…)"; the one before
                            // it was already reported when it was replaced.
                            logs.warn(R.string.log_dns_fallback_also_dead, resolver)
                            alerts?.dnsFallbackDead(resolver)
                        }

                        settings.value.dnsFallback -> {
                            // Worked out from the resolver in force the same way the factory works
                            // out what replaces it, so the name given here is the one the rebuilt
                            // core queries — see XrayConfigFactory.Document.resolver.
                            val replacement = XrayConfigFactory.fallbackResolver(resolver)
                            logs.warn(R.string.log_dns_switching, resolver, replacement)
                            alerts?.dnsReplaced(resolver, replacement)
                            configs?.useDnsFallback(true)
                            // The resolver is baked into the document the core reads at startup,
                            // so changing it means handing the core a new one. Same server, same
                            // everything else — the reconnection is the delivery mechanism.
                            // Reload, not a pointer swap: the resolver lives in the document
                            // the core read at startup, and only handing it a new one changes it.
                            launcher.switchTo(current, reloadConfig = true)
                            continue
                        }

                        !dnsReported -> {
                            dnsReported = true
                            logs.warn(R.string.log_dns_dead, resolver)
                            alerts?.dnsDead(resolver)
                        }
                    }
                }

                when (decision) {
                    // Counters are left standing: whatever the policy is waiting for, it is still
                    // true, and resetting them here would make the wait restart every probe.
                    FailoverPolicy.Decision.Hold -> Unit

                    FailoverPolicy.Decision.AbandonHome -> {
                        home ?: continue
                        recoveries = 0
                        failbacks[home.id] = FailoverPolicy.MAX_FAILBACKS + 1
                        forgetHome()
                        logs.info(R.string.log_failover_home_abandoned, home.name)
                    }

                    FailoverPolicy.Decision.ReturnHome -> {
                        home ?: continue
                        recoveries = 0
                        failbacks[home.id] = (failbacks[home.id] ?: 0) + 1
                        forgetHome()
                        logs.info(R.string.log_failover_home_back, home.name)
                        lastSwitchAtMillis = elapsedRealtimeMillis()
                        // Re-armed for the same reason as in swapAwayFrom: this is the other place
                        // the tunnel moves without anybody choosing, and home is whatever server
                        // the user was on before the outage — which on cellular need not be one
                        // they nominated for it. Usually a no-op, because a watchdog on the mobile
                        // list left a mobile server and comes back to one.
                        confirmedTransport = NetworkTransport.None
                        launcher.switchTo(home)
                    }

                    FailoverPolicy.Decision.LeaveCurrent -> {
                        failures = 0
                        // A server that failed the very first thing asked of it, having just been
                        // returned to, was not worth returning to. The evidence that sent the
                        // tunnel back is a direct probe, and all a direct probe proves is that a
                        // port is open — which is exactly true of a server being interfered with,
                        // and was reproduced on a phone: the tunnel went home to a host that
                        // answered on 443 and carried nothing, sixteen seconds after leaving it.
                        //
                        // Without this the round trip is simply repeated until MAX_FAILBACKS runs
                        // out, and the user pays a second outage to learn what the first one had
                        // already shown.
                        if (firstProbeFailed && (failbacks[current.id] ?: 0) > 0) {
                            failbacks[current.id] = FailoverPolicy.MAX_FAILBACKS + 1
                            logs.trace(TAG, "${current.name} failed on return, not going back")
                        }
                        logs.trace(TAG, "leaving ${current.name}: dead for good")
                        swapAwayFrom(current)
                    }
                }
            }
        }
    }

    /** What [watchGeoZones] reacts to without cancelling on GPS distance jitter. */
    private data class GeoZoneFlags(
        val enabled: Boolean,
        val preemptive: Boolean,
        val autoReturn: Boolean,
    )

    private sealed interface GeoTrigger {
        data object Outside : GeoTrigger
        data class Approaching(val clusterId: String, val workingNodeIds: List<String>) : GeoTrigger
        data class Inside(
            val clusterId: String,
            val kind: ZoneKind,
            val matchedByCellTower: Boolean,
            val workingNodeIds: List<String>,
        ) : GeoTrigger
    }

    private data class GeoWatchState(
        val trigger: GeoTrigger,
        val connected: Boolean,
        val cellular: Boolean,
        val flags: GeoZoneFlags,
    )

    /** What [watchTransport] reacts to, as one value so a change in any of them is one question. */
    private data class TransportInputs(
        val transport: NetworkTransport,
        val awake: Boolean,
        val state: VpnState,
        val failoverOn: Boolean,
    )

    /** Why the wait between probes ended. */
    private sealed interface Nudge {
        /** The tunnel moved between physical networks; [name] is the new interface. */
        data class Handover(val name: String) : Nudge

        /** The screen came on, or the system left idle mode. */
        data object Awake : Nudge
    }

    private fun stopWatch() {
        watching?.cancel()
        watching = null
    }

    private fun forgetHome() {
        homeNode = null
        autoChosenId = null
    }

    /**
     * Starts the leave cooldown even though nothing moved, so a hopeless situation is not retried
     * every few seconds.
     *
     * The cooldown is measured from the last *switch*, and both paths above give up without one —
     * so it stayed expired, `decide` returned `LeaveCurrent` again on the very next probe, and the
     * watchdog went round in a loop: a full measurement sweep of every candidate, an alert, and
     * three seconds of waiting, indefinitely. On a phone whose network says "connected" while
     * carrying nothing — a lift, a hotel portal, a full block — that is the battery gone by
     * lunchtime, and a notification buzzing throughout.
     *
     * Deliberately not a separate timer. Reusing the switch clock means the next attempt comes at
     * the same interval a real switch would allow, which is the interval already tuned in
     * [FailoverPolicy].
     */
    private fun giveUpFor(cooldownMillis: Long) {
        lastSwitchAtMillis = elapsedRealtimeMillis()
        logs.trace(TAG, "nowhere to move; holding for ${cooldownMillis / 1000}s before trying again")
    }

    private suspend fun swapAwayFrom(dead: ProxyNode) {
        if (isDeviceIdle()) {
            logs.trace(TAG, "device entered idle mode, skipping failover swap from ${dead.name}")
            return
        }
        val mobileIds = settings.value.mobileNodeIds
        val currentTransport = tunnel.transport.value
        val wantGeoRecord = currentTransport == NetworkTransport.Cellular &&
            settings.value.geoZonesActive &&
            tunnel.hasNetwork.value &&
            geoZones != null &&
            geoMonitor != null
        val initialSample = if (wantGeoRecord) geoMonitor?.freshSampleOrNull() else null
        val deferredSample = if (wantGeoRecord && initialSample == null) {
            scope.async { geoMonitor?.resolveFreshSample(timeoutMillis = 4_000L) }
        } else {
            null
        }
        var resolvedSample: GeoSample? = initialSample
        var dropRecorded = false

        fun recordDrop(sample: GeoSample) {
            if (dropRecorded) return
            dropRecorded = true
            val hex = HexCoord.fromLatLon(sample.latitude, sample.longitude)
            geoZones?.recordBreadcrumb(
                latitude = sample.latitude,
                longitude = sample.longitude,
                onMobileList = dead.id in mobileIds,
                failed = true,
            )
            if (dead.id !in mobileIds) {
                geoZones?.recordOrdinaryOutcome(hex = hex, cellTowerId = sample.cellTowerId, passed = false)
            }
        }

        suspend fun awaitDropSample(): GeoSample? {
            resolvedSample?.let {
                recordDrop(it)
                return it
            }
            val fresh = deferredSample?.let { withTimeoutOrNull(1_500L) { it.await() } }
            if (fresh != null) {
                resolvedSample = fresh
                recordDrop(fresh)
            }
            return fresh
        }

        if (initialSample != null) recordDrop(initialSample)

        try {
            // Which list is allowed, before which member of it is best.
            //
            // This asked nothing about the network at all, and drew from the ordinary spares on every
            // one of them. On Wi-Fi that is right by accident; on cellular it quietly undid the whole
            // mobile list, because the only other place the list was consulted is applyTransport,
            // which asks whether the tunnel needs *moving* onto it and says no once it is already
            // there. So a mobile server dying under a phone on LTE fell straight through to the
            // Wi-Fi spares — see NetworkEnvironment.restrictsToMobileList for the journal.
            //
            // The exclusion on the other branch is the same rule read backwards, and ordinaryPoolFor
            // has always had it: servers the user nominated for cellular are not ordinary spares to
            // be landed on at home.
            // Ordinary first, when asked for. The mobile list then stops being the pool and becomes
            // the fallback: it is reached below, once the ordinary servers have been measured in full
            // and none of them answered. See AppSettings.preferOrdinaryOnCellular.
            val ordinaryFirst = NetworkEnvironment.triesOrdinaryFirst(
                tunnel.transport.value,
                mobileIds,
                settings.value.preferOrdinaryOnCellular,
            )
            val onMobileList =
                NetworkEnvironment.restrictsToMobileList(tunnel.transport.value, mobileIds) &&
                    !ordinaryFirst
            val drawn = if (onMobileList) {
                // The whole list rather than a sample of it. It is already the user's own short list,
                // and it is in the core's group in full — see AppContainer.switchableGroup — so every
                // member is a switch the core can make without a restart.
                sortWithPreferredIds(
                    profiles.nodes.filter {
                        it.id in mobileIds && it.id != dead.id && it.settings != ProxySettings.Direct
                    },
                    currentZonePreferredNodeIds(),
                )
            } else {
                // The whole group first, then seven of it by lot. Drawing from the group and not from
                // the raw list is what keeps the switch instant: the core can only be pointed at its own
                // members, and everything in here is one.
                val currentSettings = settings.value
                val eligible = FailoverGroup.candidates(
                    nodes = profiles.nodes,
                    selected = dead,
                    latencies = profiles.state.value.latencies,
                    // Everything, when the answer decides whether to abandon the ordinary servers
                    // altogether; seven by lot when it only decides where to go next.
                    limit = if (ordinaryFirst) FailoverGroup.NO_LIMIT else FailoverGroup.roomFor(mobileIds.size),
                    chosen = currentSettings.failoverNodeIds,
                    exclude = mobileIds,
                    filterSettings = currentSettings,
                )
                if (ordinaryFirst) eligible else FailoverGroup.sample(eligible)
            }
            // Narrowed to what the running core actually holds, so the switch stays a pointer swap.
            // Drawing a server the core was never given costs a full restart — and until the reload
            // path stops leaking instances, every restart is another chance to leave one running.
            // Narrowing to the core's group before measuring would undo the point of measuring
            // everything: the group holds a dozen ordinary servers and the user's list can hold two
            // dozen, so the twelve that fit would decide the fate of all of them. On this path the
            // preference is applied to the survivors instead, further down — a reconnect to a server
            // that answers beats a pointer swap to nothing.
            val candidates =
                if (ordinaryFirst) drawn else FailoverGroup.preferSwitchable(drawn, configs?.switchable?.value.orEmpty())
            if (candidates.isEmpty()) {
                awaitDropSample()
                // Sitting on a dead server beats moving the user's exit country without being asked.
                // An empty mobile list is an answer — these and no others may carry cellular traffic —
                // rather than a gap to be filled from somewhere the user did not nominate. Same words
                // applyTransport uses when it finds the list empty, because it is the same finding.
                if (onMobileList) {
                    logs.warn(R.string.log_mobile_none_left)
                } else {
                    logs.warn(R.string.log_failover_nothing_to_swap, dead.name)
                }
                alerts?.serverStranded(dead.name)
                return
            }

            logs.warn(R.string.log_failover_probing, dead.name, candidates.size)
            // Measured now, not read from the profile: what mattered an hour ago says nothing about
            // which servers are up during the outage this is reacting to.
            //
            // Built from what measureAll returns, not collected in its callback along the way. That
            // callback runs on up to sixteen coroutines at once — see LatencyTester.measureAll — and
            // the map it used to fill was an ordinary LinkedHashMap. Concurrent writes to one of those
            // lose entries, and a lost entry is indistinguishable here from a server that never
            // answered: the choice below sees fewer live candidates than there are, picks a slower
            // one, or finds none at all and leaves the tunnel sitting on the dead server it was
            // supposed to be escaping. Worst exactly when it matters most, because the more spares
            // the user has chosen, the more writers there are to collide.
            //
            // The callback stays, but only for the side effect that is already safe.
            val throughCore = coreMeasured(candidates)

            // The core's own silence outranks a handshake, past a point — see
            // FailoverPolicy.BLIND_ESCAPES_BEFORE_HOLD for the field evidence. One or two blind
            // guesses cover a core that just needed another moment to dial; a run past that is the
            // core repeatedly finding nobody while raw TCP/TLS keeps saying yes, which twenty-five
            // switches in ninety-three minutes showed to be the censor answering handshakes and
            // nothing past them, not the next candidate being the one that works.
            val holding = FailoverPolicy.shouldHoldOnBlindRun(throughCore.isEmpty(), blindEscapes)

            // The mobile list gets its turn *before* the hold, not after it, and that ordering is the
            // whole fix rather than a tidy-up.
            //
            // The guard below is right about what it distrusts: a bare TCP/TLS handshake proves nothing
            // about whether a proxy carries traffic, and acting on a run of them is how ninety-three
            // minutes went by in twenty-five switches. But this list is measured with [coreMeasured] —
            // the very evidence the guard is holding out for — so consulting it is not another blind
            // guess, and refusing to consult it buys nothing.
            //
            // While it sat below the guard it could never be reached in the one situation it exists
            // for. On cellular with the ordinary servers blocked, the core names nobody among them
            // *every* round, because that is what the outage is; so the second round running always
            // took the guard's early return, the user's cellular servers were never asked, and the
            // tunnel sat on a server it had itself declared dead — waking every thirty seconds to
            // declare it dead again. Twenty-nine such holds across ten episodes in one journal, every
            // one of them with the last known transport cellular, ended by a handover or by somebody
            // reconnecting by hand. An hour and a quarter of measurable outage; the true figure is
            // larger and unknown, because the journal rotates and two episodes run past its edge.
            val rescue = if (holding && ordinaryFirst) mobileFallback(dead, mobileIds, blind = false) else null
            val rescued = if (rescue == null) null else FailoverChoice.pick(rescue.pool, rescue.measured)

            if (holding && rescued == null) {
                val geoSample = awaitDropSample()
                if (geoSample != null) {
                    geoZones?.recordBlackout(
                        HexCoord.fromLatLon(geoSample.latitude, geoSample.longitude),
                        geoSample.cellTowerId,
                    )
                }
                logs.warn(R.string.log_failover_core_blind, dead.name, blindEscapes)
                alerts?.serverStranded(dead.name)
                giveUpFor(FailoverPolicy.ESCAPE_COOLDOWN_MILLIS)
                return
            }

            var fresh: Map<String, LatencyResult>
            var chosen: ProxyNode?
            var coreConfirmed = throughCore.isNotEmpty()

            if (rescue != null && rescued != null) {
                // Drawn from the core's own measurement of the cellular list, so there is nothing left
                // to ask and no reason to spend a handshake asking it.
                fresh = rescue.measured
                chosen = rescued
                coreConfirmed = rescue.coreConfirmed
            } else {
                fresh = throughCore.ifEmpty {
                    latencyTester.measureAll(candidates, settings.value.pingMode) { result ->
                        profiles.recordLatency(result)
                    }.associateBy { it.nodeId }
                }

                chosen = FailoverChoice.pick(
                    // Group members preferred among the servers that actually answered, rather than
                    // among the ones that were going to be asked.
                    if (ordinaryFirst) {
                        FailoverGroup.preferSwitchable(
                            candidates.filter { fresh[it.id]?.failed == false },
                            configs?.switchable?.value.orEmpty(),
                        ).ifEmpty { candidates }
                    } else {
                        candidates
                    },
                    fresh,
                )

                // The ordinary servers were measured in full and none of them answered, which is the
                // whole condition the mobile list was named for. Nothing here is a guess about which
                // network the phone is on: ordinaryFirst is already that question answered.
                if (chosen == null && ordinaryFirst) {
                    val fallback = mobileFallback(dead, mobileIds, blind = true)
                    if (fallback != null) {
                        fresh = fallback.measured
                        chosen = FailoverChoice.pick(fallback.pool, fallback.measured)
                        if (chosen != null) coreConfirmed = fallback.coreConfirmed
                    }
                }
            }

            if (chosen == null) {
                // Even when no candidate answered, a round where the core confirmed nobody is still
                // a blind round: incrementing here lets FailoverPolicy.shouldHoldOnBlindRun halt
                // futile direct-probe storms during a full blackout instead of looping forever.
                if (!coreConfirmed) {
                    blindEscapes++
                }
                val geoSample = awaitDropSample()
                if (geoSample != null) {
                    geoZones?.recordBlackout(
                        HexCoord.fromLatLon(geoSample.latitude, geoSample.longitude),
                        geoSample.cellTowerId,
                    )
                }
                logs.warn(R.string.log_failover_all_dead, dead.name)
                alerts?.serverStranded(dead.name)
                giveUpFor(FailoverPolicy.ESCAPE_COOLDOWN_MILLIS)
                return
            }

            val geoSample = awaitDropSample()
            if (geoSample != null && chosen.id in mobileIds) {
                geoZones?.recordMobileOutcome(
                    hex = HexCoord.fromLatLon(geoSample.latitude, geoSample.longitude),
                    cellTowerId = geoSample.cellTowerId,
                    nodeId = chosen.id,
                    millis = fresh[chosen.id]?.millis,
                    passed = true,
                )
            }

            // Confirmed by the core: real evidence arrived, so whatever run of blind guesses came
            // before it is over. Reset here rather than only on reconnect, because the run this
            // counts is "since the core last agreed with the raw probe", not "since the tunnel came
            // up" — a courier's ninety-three minutes was one connection throughout.
            // A switch drawn from the mobile list's own core measurement counts as confirmed too, even
            // though the ordinary measurement before it named nobody: what this counts is whether the
            // core vouched for the server being moved to, not which pool it came out of.
            blindEscapes = if (coreConfirmed) 0 else blindEscapes + 1

            logs.info(R.string.log_failover_switching, chosen.name, fresh[chosen.id]?.millis.toString())
            alerts?.serverLeft(dead.name, chosen.name)
            // Recorded before the switch, because moving the tunnel takes this coroutine down with it.
            // Only the first departure counts: hop twice and home is still the server the user chose,
            // not the replacement this watchdog installed on the way.
            // A server already given up on does not become home again; otherwise the give-up counter
            // would reset itself every time the tunnel wandered back past it.
            //
            // And nothing is remembered at all when the user has said a switch is final. Then this
            // watchdog only ever moves away from servers that stopped working, and where it lands is
            // where the tunnel stays until somebody chooses otherwise.
            if (settings.value.returnHome &&
                homeNode == null &&
                (failbacks[dead.id] ?: 0) < FailoverPolicy.MAX_FAILBACKS
            ) {
                homeNode = dead
            }
            // Re-arm the network check against wherever the tunnel is about to land.
            //
            // A pointer swap leaves the tunnel Connected, so watchTransport's guard — "this transport
            // is the one already arranged for" — stays satisfied and applyTransport never runs again.
            // That is the second half of the journal above: having been put on France over LTE, the
            // tunnel stayed there for eight minutes, and came back only because an unrelated config
            // reload happened to restart the core and reset this by the disconnected path. The state
            // flow does re-emit on a swap — selectOutbound notes the new node before returning — so
            // clearing this is enough for the affinity to be asked again about the new server.
            //
            // Belt and braces now that the branch above cannot land wrong on its own. It still earns
            // its place: transport can read Other for a moment, and this is the one place the tunnel
            // moves without anybody having chosen to.
            confirmedTransport = NetworkTransport.None
            noteSwitch(chosen)
            launcher.switchTo(chosen)
        } finally {
            deferredSample?.cancel()
        }
    }

    private companion object {
        /** Filter for the live trace: `adb logcat -s YumiFailover`. */
        const val TAG = "YumiFailover"

        const val GRACE_MILLIS = 15_000L

        const val WARMED_TTL_MILLIS = 60_000L
        const val WARMED_USE_TTL_MILLIS = 90_000L
        const val OUTSIDE_RETURN_DELAY_MS = 45_000L
        const val AUTO_RETURN_RETRY_COOLDOWN_MS = 60_000L
        const val APPROACH_FALLBACK_DISTANCE_M = 250

        // The thresholds themselves live in FailoverPolicy, which is where they are tested.
    }
}
