package com.mydrop.vpn.ui

import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.mydrop.vpn.BuildConfig
import com.mydrop.vpn.core.model.UpdateState
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.core.model.AddKind
import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.BillingCheckoutRequest
import com.mydrop.vpn.core.model.BillingManifest
import com.mydrop.vpn.core.model.CountryFilterMode
import com.mydrop.vpn.core.model.CustomRules
import com.mydrop.vpn.core.model.DnsProfile
import com.mydrop.vpn.core.model.GeoSample
import com.mydrop.vpn.core.model.GeoZoneCluster
import com.mydrop.vpn.core.model.GeoZoneStoreState
import com.mydrop.vpn.core.model.LatLon
import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.LogEntry
import com.mydrop.vpn.core.model.Protocol
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.RoutingMode
import com.mydrop.vpn.core.model.SpeedPhase
import com.mydrop.vpn.core.model.SpeedTestState
import com.mydrop.vpn.core.model.Subscription
import com.mydrop.vpn.core.model.SubscriptionUpdate
import com.mydrop.vpn.core.model.TrafficStats
import com.mydrop.vpn.core.model.VpnState
import com.mydrop.vpn.core.model.ZoneProximity
import com.mydrop.vpn.core.net.sanitizeBillingUrl
import com.mydrop.vpn.core.net.sanitizePortalUrl
import com.mydrop.vpn.core.parse.DeepLinkParser
import com.mydrop.vpn.core.parse.DeepLinkPayload
import com.mydrop.vpn.core.parse.DnsUriParser
import com.mydrop.vpn.core.parse.ProxyUriParser
import com.mydrop.vpn.data.AppContainer
import com.mydrop.vpn.data.BillingResult
import com.mydrop.vpn.data.ConnectionLog
import com.mydrop.vpn.data.GeoAssetStore
import com.mydrop.vpn.data.Ipv6Guard
import com.mydrop.vpn.data.ConnectOutcome
import com.mydrop.vpn.data.MapTileStore
import com.mydrop.vpn.data.ProfileState
import com.mydrop.vpn.data.RemoteConsoleState
import com.mydrop.vpn.data.describe
import com.mydrop.vpn.pairing.PairingInvite
import com.mydrop.vpn.pairing.SubscriptionTransfer
import com.mydrop.vpn.remote.RemoteCommand
import com.mydrop.vpn.remote.RemoteInvite
import com.mydrop.vpn.ui.screens.remote.DebugRemoteSandbox
import com.mydrop.vpn.ui.screens.servers.ServerFilterState
import com.mydrop.vpn.ui.screens.servers.ServerSort
import com.mydrop.vpn.ui.screens.servers.filteredNodesForPing
import com.mydrop.vpn.vpn.XrayCore
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MainUiState(
    val nodes: List<ProxyNode> = emptyList(),
    val subscriptions: List<Subscription> = emptyList(),
    val selectedNode: ProxyNode? = null,
    val latencies: Map<String, LatencyResult> = emptyMap(),
    val vpnState: VpnState = VpnState.Disconnected,
    val traffic: TrafficStats = TrafficStats.Zero,
    val settings: AppSettings = AppSettings(),
    val dnsProfiles: List<DnsProfile> = emptyList(),
    /** Null means the resolver typed into settings is the one in use. */
    val selectedDnsId: String? = null,
    val pingingNodeIds: Set<String> = emptySet(),
    val refreshingSubscriptionIds: Set<String> = emptySet(),
    val tunnelIsSimulated: Boolean = true,
) {
    val isBusy: Boolean get() = pingingNodeIds.isNotEmpty() || refreshingSubscriptionIds.isNotEmpty()

    /** Servers not attached to any subscription, shown as a synthetic "added manually" group. */
    fun manualNodes(): List<ProxyNode> = nodes.filter { node ->
        node.subscriptionId == null || subscriptions.none { it.id == node.subscriptionId }
    }
}

@Immutable
data class ServersUiState(
    val nodes: List<ProxyNode> = emptyList(),
    val subscriptions: List<Subscription> = emptyList(),
    val selectedNodeId: String? = null,
    val latencies: Map<String, LatencyResult> = emptyMap(),
    val collapsedGroupIds: Set<String> = emptySet(),
    val pingingNodeIds: Set<String> = emptySet(),
    val filter: ServerFilterState = ServerFilterState(),
) {
    /** Servers not attached to any subscription, shown as a synthetic "added manually" group. */
    fun manualNodes(): List<ProxyNode> = nodes.filter { node ->
        node.subscriptionId == null || subscriptions.none { it.id == node.subscriptionId }
    }
}

internal class VisibleNodesCache {
    private var lastNodes: List<ProxyNode>? = null
    private var lastDisabledIds: Set<String> = emptySet()
    private var lastVisibleNodes: List<ProxyNode> = emptyList()

    @Synchronized
    fun resolve(profiles: ProfileState): List<ProxyNode> {
        var disabledIds: MutableSet<String>? = null
        for (sub in profiles.subscriptions) {
            if (!sub.enabled) {
                if (disabledIds == null) disabledIds = HashSet()
                disabledIds.add(sub.id)
            }
        }
        val currentDisabled = disabledIds ?: emptySet()
        if (lastNodes === profiles.nodes && currentDisabled == lastDisabledIds) {
            return lastVisibleNodes
        }
        val resolved = profiles.visibleNodes
        lastNodes = profiles.nodes
        lastDisabledIds = currentDisabled
        lastVisibleNodes = resolved
        return resolved
    }
}

private data class ServersProfileSlice(
    val nodes: List<ProxyNode>,
    val subscriptions: List<Subscription>,
    val selectedNodeId: String?,
    val latencies: Map<String, LatencyResult>,
)

/** What an external link wants to add, and where it says it came from. */
data class PendingImport(
    val payload: DeepLinkPayload,
    val source: String,
)

/** Live state for the in-app subscription plans & checkout modal sheet. */
data class BillingSheetUiState(
    val subscription: Subscription,
    val loading: Boolean = false,
    val manifest: BillingManifest? = null,
    val loadError: String? = null,
    val submitting: Boolean = false,
    val checkoutError: String? = null,
)

private data class TransientState(
    val pingingNodeIds: Set<String> = emptySet(),
    val refreshingSubscriptionIds: Set<String> = emptySet(),
)

class MainViewModel(private val container: AppContainer) : ViewModel() {

    val installedAppsChanges = container.installedApps.changes

    private val transient = MutableStateFlow(TransientState())

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages = _messages.asSharedFlow()

    private val _permissionRequests = MutableSharedFlow<Intent>(extraBufferCapacity = 1)
    val permissionRequests = _permissionRequests.asSharedFlow()

    private var pendingConnectNodeId: String? = null

    /**
     * An import from outside the app, waiting to be looked at. Null whenever there is nothing
     * pending; see [importFromExternalLink].
     */
    private val _pendingImport = MutableStateFlow<PendingImport?>(null)
    val pendingImport: StateFlow<PendingImport?> = _pendingImport.asStateFlow()

    private val _pairingInvite = MutableStateFlow<PairingInvite?>(null)
    val pairingInvite: StateFlow<PairingInvite?> = _pairingInvite.asStateFlow()
    private val _pairingSending = MutableStateFlow(false)
    val pairingSending: StateFlow<Boolean> = _pairingSending.asStateFlow()

    private val _billingSheet = MutableStateFlow<BillingSheetUiState?>(null)
    val billingSheet: StateFlow<BillingSheetUiState?> = _billingSheet.asStateFlow()

    private val _externalUrls = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val externalUrls = _externalUrls.asSharedFlow()

    private var pendingBillingSubscriptionId: String? = null
    private var billingPollJob: Job? = null

    /* ── The television's remote ─────────────────────────────────────────────────────────── */

    /**
     * Everything about driving a television lives in the console; this only forwards to it.
     *
     * It sits in the container rather than here so that a session survives the screen being left:
     * walking from the remote to the servers tab and back should not cost a reconnection, and a
     * link that has to be rebuilt every time is a remote that spends its life saying "connecting".
     */
    val remote = container.remoteConsole

    private val debugRemoteSandbox: DebugRemoteSandbox? =
        if (BuildConfig.DEBUG) DebugRemoteSandbox(viewModelScope) else null

    private val _debugRemoteDemo = MutableStateFlow(false)
    val debugRemoteDemo: StateFlow<Boolean> = _debugRemoteDemo.asStateFlow()

    /** Whether the tunnel screen should show a door to the remote at all. */
    val remoteState: StateFlow<RemoteConsoleState> = if (BuildConfig.DEBUG && debugRemoteSandbox != null) {
        combine(
            container.remoteConsole.state,
            debugRemoteSandbox.state,
            _debugRemoteDemo,
        ) { live, demo, useDemo ->
            if (useDemo) demo else live
        }.stateIn(viewModelScope, SharingStarted.Eagerly, container.remoteConsole.state.value)
    } else {
        container.remoteConsole.state
    }

    /** Snackbars are user-facing text, so they follow the chosen language like the screens do. */
    private val strings = container.strings

    val logs: StateFlow<List<LogEntry>> = container.logs.entries
    val connections: StateFlow<List<ConnectionLog.Entry>> = container.connectionLog.entries

    val updates: StateFlow<com.mydrop.vpn.core.model.UpdateState> = container.updates.state

    init {
        // The answer to "check for updates" is a fact, not a state: it is read once and then it is
        // in the way. Left on the screen it also pushed the button it belongs to further down, so
        // a second tap landed on whatever had slid underneath the finger. Everything that has
        // nothing left to offer — up to date, or a failure — says so in passing and disappears;
        // only the states with something to do (a version to download, a download to watch, a file
        // to install) keep their place on screen.
        viewModelScope.launch {
            container.updates.state.collect { state ->
                when (state) {
                    is UpdateState.UpToDate -> emit(R.string.settings_update_none, state.version)
                    is UpdateState.Failed -> emit(state.message)
                    else -> Unit
                }
            }
        }
    }

    fun checkForUpdate() = container.updates.check(manual = true)

    fun onAppOpened() = container.subscriptionScheduler.onAppOpened()

    fun downloadUpdate() = container.updates.download()

    /**
     * Needs the activity rather than the application context: the installer is started with
     * [android.content.Intent.FLAG_ACTIVITY_NEW_TASK] either way, but the permission screen it
     * may have to open first belongs on top of the app the user is looking at.
     */
    fun installUpdate(activity: android.content.Context) = container.updates.install(activity)

    fun dismissUpdate() = container.updates.clear()

    private val uiNodesCache = VisibleNodesCache()
    private val serversNodesCache = VisibleNodesCache()
    private val serverQuery = MutableStateFlow("")
    private val pingCoordinator = container.pingCoordinator
    private val transientState = combine(
        transient,
        container.subscriptionRefresher.running,
        pingCoordinator.pingingNodeIds,
    ) { state, running, coordinatorPinging ->
        state.copy(
            pingingNodeIds = state.pingingNodeIds + coordinatorPinging,
            refreshingSubscriptionIds = state.refreshingSubscriptionIds + running,
        )
    }

    val uiState: StateFlow<MainUiState> = combine(
        container.profiles.state,
        container.settings.settings,
        container.tunnel.state,
        container.tunnel.traffic,
        transientState,
    ) { profiles, settings, vpnState, traffic, transient ->
        val visibleNodes = uiNodesCache.resolve(profiles)
        MainUiState(
            nodes = visibleNodes,
            subscriptions = profiles.subscriptions,
            selectedNode = visibleNodes.firstOrNull { it.id == profiles.selectedNodeId },
            latencies = profiles.latencies,
            vpnState = vpnState,
            traffic = traffic,
            settings = settings,
            dnsProfiles = profiles.dnsProfiles,
            selectedDnsId = profiles.selectedDnsId,
            pingingNodeIds = transient.pingingNodeIds,
            refreshingSubscriptionIds = transient.refreshingSubscriptionIds,
            tunnelIsSimulated = !container.tunnel.isReal,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MainUiState())

    private fun AppSettings.toServerFilter(query: String): ServerFilterState = ServerFilterState(
        query = query,
        sort = serverSort,
        selectedProtocols = serverFilterProtocols,
        selectedCountries = serverFilterCountries,
        countryMode = serverFilterCountryMode,
    )

    val serversUiState: StateFlow<ServersUiState> = combine(
        container.profiles.state
            .map { profiles ->
                ServersProfileSlice(
                    nodes = serversNodesCache.resolve(profiles),
                    subscriptions = profiles.subscriptions,
                    selectedNodeId = profiles.selectedNodeId,
                    latencies = profiles.latencies,
                )
            }
            .distinctUntilChanged(),
        container.settings.settings
            .map { it.collapsedGroupIds }
            .distinctUntilChanged(),
        transientState
            .map { it.pingingNodeIds }
            .distinctUntilChanged(),
        combine(
            container.settings.settings
                .map { it.toServerFilter(query = "") }
                .distinctUntilChanged(),
            serverQuery,
        ) { persisted, query ->
            persisted.copy(query = query)
        },
    ) { profile, collapsedGroupIds, pingingNodeIds, filter ->
        ServersUiState(
            nodes = profile.nodes,
            subscriptions = profile.subscriptions,
            selectedNodeId = profile.selectedNodeId,
            latencies = profile.latencies,
            collapsedGroupIds = collapsedGroupIds,
            pingingNodeIds = pingingNodeIds,
            filter = filter,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = container.profiles.state.value.let { profiles ->
            val settings = container.settings.value
            ServersUiState(
                nodes = serversNodesCache.resolve(profiles),
                subscriptions = profiles.subscriptions,
                selectedNodeId = profiles.selectedNodeId,
                latencies = profiles.latencies,
                collapsedGroupIds = settings.collapsedGroupIds,
                pingingNodeIds = transient.value.pingingNodeIds,
                filter = settings.toServerFilter(serverQuery.value),
            )
        },
    )

    // --------------------------------------------------------- Speed test

    private val _speedTest = MutableStateFlow(SpeedTestState())
    val speedTest: StateFlow<SpeedTestState> = _speedTest.asStateFlow()

    private var speedTestJob: Job? = null

    /**
     * Measures through the core when a tunnel is up, and straight out when it is not.
     *
     * The probe endpoint is only meaningful while the core it was generated for is running, so a
     * tunnel that is merely connecting — or one whose configuration could not claim a loopback
     * port — measures the phone's own connection and the screen says so.
     */
    /**
     * True when the phone is on a connection somebody pays for by the megabyte.
     *
     * The test opens six streams and moves up to a few hundred megabytes each way inside its
     * budget. On Wi-Fi that is nothing; on a metered plan it is a bill, and the screen used to
     * start moving bytes the instant the button was pressed. The tunnel does not hide this — the
     * measurement leaves through the phone's own connection either way.
     */
    fun speedTestIsMetered(): Boolean = container.isActiveNetworkMetered()

    fun startSpeedTest() {
        if (speedTestJob?.isActive == true) return
        val connected = uiState.value.vpnState is VpnState.Connected
        val throughTunnel = connected && container.tunnel.isReal && XrayCore.running
        val serverName = uiState.value.selectedNode?.name

        speedTestJob = viewModelScope.launch {
            // The traces are kept here rather than in the tester: the tester reports one sample at
            // a time, and how much history a chart wants is a question about the screen.
            val current = mutableListOf<Long>()
            var downloadTrace = emptyList<Long>()
            var uploadTrace = emptyList<Long>()
            var tracedPhase: SpeedPhase? = null

            container.speedTester.measure(throughTunnel, serverName).collect { measured ->
                if (measured.phase != tracedPhase) {
                    // The phase that just ended keeps its trace; the results panel draws it after
                    // the run, so it has to outlive the phase that produced it.
                    when (tracedPhase) {
                        SpeedPhase.Download -> downloadTrace = current.toList()
                        SpeedPhase.Upload -> uploadTrace = current.toList()
                        else -> Unit
                    }
                    current.clear()
                    tracedPhase = measured.phase
                }
                if (measured.running) {
                    current += measured.liveBytesPerSecond
                    while (current.size > TRACE_SAMPLES) current.removeAt(0)
                }

                _speedTest.value = measured.copy(
                    series = current.toList(),
                    downloadSeries = if (measured.phase == SpeedPhase.Download) {
                        current.toList()
                    } else {
                        downloadTrace
                    },
                    uploadSeries = if (measured.phase == SpeedPhase.Upload) {
                        current.toList()
                    } else {
                        uploadTrace
                    },
                )
            }
        }
    }

    fun stopSpeedTest() {
        speedTestJob?.cancel()
        speedTestJob = null
        // Whatever the run managed to measure stays on screen; only the phase goes back to rest.
        _speedTest.update {
            it.copy(phase = SpeedPhase.Idle, liveBytesPerSecond = 0, phaseProgress = 0f)
        }
    }

    // ------------------------------------------------------------- Tunnel

    private var connectJob: Job? = null

    fun toggleConnection() {
        // A tap on a control that is busy stopping is not a request to start again. `isActive` is
        // false while disconnecting, so the tap used to fall through to connect: an impatient
        // second press on "Отключение…" put the tunnel straight back up behind the stop.
        if (uiState.value.vpnState is VpnState.Disconnecting) return
        if (uiState.value.vpnState.isActive) {
            connectJob?.cancel()
            connectJob = null
            container.tunnelLauncher.disconnect()
            return
        }
        // Ignore duplicate taps while wave 1 is sweeping so two concurrent connect() calls never
        // race clearPendingContinuation("resolve") or double-start the core.
        if (connectJob?.isActive == true) return
        connectJob = viewModelScope.launch {
            when (val outcome = container.tunnelLauncher.connect()) {
                is ConnectOutcome.Started -> Unit

                // VPN consent has to be granted through an Activity, so the intent is surfaced to
                // the UI and the connection is retried once the system dialog comes back.
                is ConnectOutcome.NeedsConsent -> {
                    pendingConnectNodeId = container.profiles.selectedNode()?.id
                    _permissionRequests.tryEmit(outcome.intent)
                }

                is ConnectOutcome.Rejected -> emit(outcome.reason)
            }
        }
    }

    /** Called by the Activity once the system VPN consent dialog has been answered. */
    fun onVpnPermissionResult(granted: Boolean) {
        val nodeId = pendingConnectNodeId
        pendingConnectNodeId = null
        if (!granted) {
            emit(R.string.message_no_vpn_permission)
            return
        }
        // When autoSelectFastest is on, route back through TunnelLauncher.connect() instead of
        // connectTo(): the initial NeedsConsent cleared wave-1's pendingContinuation, and
        // connect() now hits the fresh cache immediately while re-queuing all remaining
        // unmeasured/stale filtered servers for post-connect background continuation.
        if (container.settings.value.autoSelectFastest) {
            if (connectJob?.isActive == true) return
            connectJob = viewModelScope.launch {
                when (val outcome = container.tunnelLauncher.connect()) {
                    is ConnectOutcome.Started -> Unit
                    is ConnectOutcome.NeedsConsent -> emit(R.string.message_no_vpn_permission)
                    is ConnectOutcome.Rejected -> emit(outcome.reason)
                }
            }
            return
        }
        // Said rather than swallowed. The node can be gone — nothing was selected when consent
        // was asked for, or the process was killed behind the system dialog and took the pending id
        // with it — and the old code simply returned: the user granted permission and watched
        // nothing happen, with no message and no line in the journal.
        val node = container.profiles.nodes.firstOrNull { it.id == nodeId }
        if (node == null) {
            emit(R.string.message_no_server_after_consent)
            return
        }
        container.tunnelLauncher.connectTo(node, "vpn consent granted")
    }

    /** What the settings screen shows about the routing databases; see [GeoAssetStore]. */
    val geoAssets: StateFlow<GeoAssetStore.State> = container.geoAssets.state

    /** Whether the running tunnel hands out IPv6, and why not; see [Ipv6Guard]. */
    val ipv6: StateFlow<Ipv6Guard.Status> = container.ipv6Guard.status

    val geoZonesState: StateFlow<GeoZoneStoreState> = container.geoZones.state
    val geoClusters: StateFlow<List<GeoZoneCluster>> = container.geoZones.clusters
    val geoProximity: StateFlow<ZoneProximity> = container.geoMonitor.proximity
    val geoLocationSample: StateFlow<GeoSample?> = container.geoMonitor.currentSample
    val geoLastValidCoord: StateFlow<LatLon?> = container.geoMonitor.lastValidLatLon
    val geoHasPermission: StateFlow<Boolean> = container.geoMonitor.hasPermission
    val geoHasBackgroundPermission: StateFlow<Boolean> = container.geoMonitor.hasBackgroundPermission
    val geoSpoofDetected: StateFlow<Boolean> = container.geoMonitor.spoofDetected
    val mapTiles: MapTileStore = container.mapTiles

    fun setGeoMapActive(active: Boolean) = container.geoMonitor.setMapScreenActive(active)

    fun refreshGeoPermission() = container.geoMonitor.refreshPermission()

    fun addManualGeoZone(latitude: Double, longitude: Double) {
        container.geoZones.addManualZone(latitude, longitude)
        emit(R.string.zones_added_manual)
    }

    fun togglePinGeoCluster(clusterId: String) = container.geoZones.togglePinCluster(clusterId)

    fun removeGeoCluster(clusterId: String) = container.geoZones.removeCluster(clusterId)

    fun clearGeoZones() {
        container.geoZones.clearAll()
        emit(R.string.zones_cleared)
    }

    /**
     * Fetches the routing databases again, whether or not they are already there.
     *
     * Asked for by a person rather than by the app, so it re-downloads rather than skipping what is
     * on disk: the reason to press it is a list that has grown stale, and a store that answers
     * "already have them" would make the button do nothing visible and nothing useful.
     */
    fun refreshGeoAssets() {
        viewModelScope.launch { container.geoAssets.refresh(force = true) }
    }

    fun selectNode(nodeId: String) {
        container.profiles.selectNode(nodeId)
        // Switching servers while up should land the user on the new one, not silently keep
        // routing through the old tunnel. Re-dialling the server that is already carrying the
        // traffic is the one case worth skipping: it would drop every open connection to arrive
        // exactly where it started.
        val state = uiState.value.vpnState
        if (!state.isActive || state.activeNodeId == nodeId) return
        connectJob?.cancel()
        connectJob = null
        container.profiles.nodes
            .firstOrNull { it.id == nodeId }
            ?.let { container.tunnelLauncher.connectTo(it, "server tapped") }
    }

    /**
     * Routing mode is baked into the generated configuration, so on a live tunnel it means nothing
     * until the core is handed a new one. The chips sit on the statistics panel of a running
     * tunnel, where a control that quietly does nothing until the next reconnect reads as broken —
     * and now that switching servers reloads the core in place, applying it costs the same.
     */
    fun setRoutingMode(mode: RoutingMode) {
        if (uiState.value.settings.routingMode == mode) return
        container.settings.update { it.copy(routingMode = mode) }

        if (!uiState.value.vpnState.isActive) return
        val node = container.profiles.selectedNode() ?: return
        container.tunnelLauncher.connectTo(node, "routing mode changed")
        emit(R.string.message_routing_applied, strings.get(mode.labelRes))
    }

    /**
     * Flips certificate checking for one server, and rebuilds the tunnel when it is the one
     * carrying traffic — the core was handed the old flag at startup and will not reread it.
     */
    fun setTlsInsecure(nodeId: String, insecure: Boolean) {
        val node = container.profiles.nodes.firstOrNull { it.id == nodeId } ?: return
        val tls = node.tls ?: return
        if (tls.insecure == insecure) return

        container.profiles.setTlsInsecure(nodeId, insecure)
        emit(
            if (insecure) {
                R.string.message_certificate_skipped
            } else {
                R.string.message_certificate_verified
            },
            node.name,
        )

        if (!uiState.value.vpnState.isActive) return
        if (container.profiles.selectedNode()?.id != nodeId) return
        container.tunnelLauncher.connectTo(node.copy(tls = tls.copy(insecure = insecure)), "certificate flag changed")
    }

    // ------------------------------------------------------------ Latency

    fun pingNode(nodeId: String) {
        val node = container.profiles.nodes.firstOrNull { it.id == nodeId } ?: return
        viewModelScope.launch {
            transient.update { it.copy(pingingNodeIds = it.pingingNodeIds + nodeId) }
            val result = container.latencyTester.measure(node, container.settings.value.pingMode)
            container.profiles.recordLatency(result)
            transient.update { it.copy(pingingNodeIds = it.pingingNodeIds - nodeId) }
        }
    }

    private var pingAllJob: Job? = null

    /**
     * Measures every server, one sweep at a time.
     *
     * A second press while a sweep is running is ignored rather than starting another one beside
     * it: the button is a FAB that stays under the thumb, and two sweeps meant twice the probes
     * against every server, results landing out of order, and the first sweep's end clearing the
     * spinners of the second while it was still measuring.
     *
     * Only this sweep's ids are cleared at the end, so a single server being measured from its own
     * menu keeps its spinner until its own answer arrives.
     */
    fun setServerQuery(query: String) {
        serverQuery.value = query
    }

    fun setServerSort(sort: ServerSort) {
        updateSettings { it.copy(serverSort = sort) }
    }

    fun toggleServerProtocol(protocol: Protocol) {
        updateSettings { settings ->
            val updated = if (protocol in settings.serverFilterProtocols) {
                settings.serverFilterProtocols - protocol
            } else {
                settings.serverFilterProtocols + protocol
            }
            settings.copy(serverFilterProtocols = updated)
        }
    }

    fun clearServerProtocols() {
        updateSettings { it.copy(serverFilterProtocols = emptySet()) }
    }

    fun toggleServerCountry(code: String) {
        updateSettings { settings ->
            val updated = if (code in settings.serverFilterCountries) {
                settings.serverFilterCountries - code
            } else {
                settings.serverFilterCountries + code
            }
            settings.copy(serverFilterCountries = updated)
        }
    }

    fun setServerCountryMode(mode: CountryFilterMode) {
        updateSettings { it.copy(serverFilterCountryMode = mode) }
    }

    fun clearServerCountries() {
        updateSettings { it.copy(serverFilterCountries = emptySet()) }
    }

    fun resetServerFilters() {
        updateSettings {
            it.copy(
                serverSort = ServerSort.Default,
                serverFilterProtocols = emptySet(),
                serverFilterCountries = emptySet(),
                serverFilterCountryMode = CountryFilterMode.Include,
            )
        }
    }

    fun pingAll() {
        if (pingAllJob?.isActive == true || pingCoordinator.isRunning) return
        val settings = container.settings.value
        val filter = settings.toServerFilter(serverQuery.value)
        val profileState = container.profiles.state.value
        val nodes = filteredNodesForPing(
            nodes = profileState.visibleNodes,
            subscriptions = profileState.subscriptions,
            latencies = if (filter.sort == ServerSort.Latency) profileState.latencies else emptyMap(),
            filter = filter,
            collapsedGroupIds = settings.collapsedGroupIds,
        )
        if (nodes.isEmpty()) return
        pingAllJob = pingCoordinator.ping(
            nodes = nodes,
            mode = container.settings.value.pingMode,
            measure = { targetNodes, mode, onResult ->
                container.latencyTester.measureAll(targetNodes, mode, onResult)
            },
            onComplete = { emit(R.string.message_latency_done) },
        )
    }

    fun cancelPing() {
        pingAllJob?.cancel()
        pingAllJob = null
        pingCoordinator.cancel()
    }

    fun selectFastest() {
        // Through the launcher rather than a second implementation here. This one used to sort on
        // whatever measurements existed, however old, while the launcher discarded anything past
        // half an hour — so the same button picked different servers depending on which code path
        // reached it.
        if (container.profiles.nodes.isNotEmpty() && container.tunnelLauncher.filteredNodes().isEmpty()) {
            emit(R.string.error_no_filtered_servers)
            return
        }
        val fastest = container.tunnelLauncher.fastestNode()
        if (fastest == null) {
            emit(R.string.message_measure_first)
            return
        }
        selectNode(fastest.id)
        emit(R.string.message_selected, fastest.name)
    }

    // ------------------------------------------------------- Subscriptions

    fun refreshSubscription(subscriptionId: String) {
        val subscription = uiState.value.subscriptions.firstOrNull { it.id == subscriptionId }
            ?: return
        viewModelScope.launch {
            transient.update {
                it.copy(refreshingSubscriptionIds = it.refreshingSubscriptionIds + subscriptionId)
            }
            emit(container.subscriptionRefresher.refresh(subscription))

            transient.update {
                it.copy(refreshingSubscriptionIds = it.refreshingSubscriptionIds - subscriptionId)
            }
        }
    }

    fun refreshAllSubscriptions() {
        uiState.value.subscriptions.filter { it.enabled }.forEach { refreshSubscription(it.id) }
    }

    fun addSubscription(url: String, name: String?) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        if (uiState.value.subscriptions.any { it.url == trimmed }) {
            emit(R.string.message_subscription_exists)
            return
        }
        val subscription = Subscription(
            id = UUID.randomUUID().toString(),
            name = name?.takeIf(String::isNotBlank) ?: guessName(trimmed),
            url = trimmed,
        )
        container.profiles.addSubscription(subscription)
        refreshSubscription(subscription.id)
    }

    fun removeSubscription(subscriptionId: String) {
        container.profiles.removeSubscription(subscriptionId)
        emit(R.string.message_subscription_removed)
    }

    fun setSubscriptionEnabled(subscriptionId: String, enabled: Boolean) =
        container.profiles.setSubscriptionEnabled(subscriptionId, enabled)

    // ------------------------------------------------------------ Billing

    fun openSubscriptionBilling(subscriptionId: String) {
        val sub = uiState.value.subscriptions.firstOrNull { it.id == subscriptionId } ?: return
        when {
            sub.billingManifestUrl != null -> {
                _billingSheet.value = BillingSheetUiState(subscription = sub, loading = true)
                viewModelScope.launch { loadBillingManifest(sub) }
            }
            sub.paymentUrl != null -> {
                val safe = sanitizeBillingUrl(sub.paymentUrl, container.diagnosticBuild)
                if (safe == null) {
                    emit(R.string.billing_error_unsafe_url)
                } else {
                    pendingBillingSubscriptionId = sub.id
                    _externalUrls.tryEmit(safe)
                }
            }
            sub.webPageUrl != null -> openSubscriptionPortal(subscriptionId)
        }
    }

    fun openSubscriptionPortal(subscriptionId: String) {
        val sub = uiState.value.subscriptions.firstOrNull { it.id == subscriptionId } ?: return
        val safe = sanitizePortalUrl(sub.webPageUrl, container.diagnosticBuild)
        if (safe == null) {
            emit(R.string.billing_error_unsafe_url)
        } else {
            _externalUrls.tryEmit(safe)
        }
    }

    fun openExternalBillingUrl(url: String, markPendingForSubscriptionId: String? = null) {
        val safe = sanitizePortalUrl(url, container.diagnosticBuild)
        if (safe == null) {
            emit(R.string.billing_error_unsafe_url)
        } else {
            if (markPendingForSubscriptionId != null) {
                pendingBillingSubscriptionId = markPendingForSubscriptionId
            }
            _billingSheet.value = null
            _externalUrls.tryEmit(safe)
        }
    }

    fun retryBillingManifest() {
        val sub = _billingSheet.value?.subscription ?: return
        _billingSheet.value = BillingSheetUiState(subscription = sub, loading = true)
        viewModelScope.launch { loadBillingManifest(sub) }
    }

    fun dismissBillingSheet() {
        _billingSheet.value = null
    }

    fun clearBillingCheckoutError() {
        _billingSheet.update { it?.copy(checkoutError = null) }
    }

    fun submitBillingCheckout(
        planId: String?,
        addonId: String?,
        paymentMethod: String,
        promoCode: String?,
    ) {
        val current = _billingSheet.value ?: return
        val endpoint = current.manifest?.checkout?.endpoint
        if (endpoint.isNullOrBlank()) {
            _billingSheet.update {
                it?.copy(checkoutError = strings.get(R.string.billing_error_no_checkout))
            }
            return
        }
        _billingSheet.update { it?.copy(submitting = true, checkoutError = null) }
        viewModelScope.launch {
            val request = BillingCheckoutRequest(
                planId = planId,
                addonId = addonId,
                paymentMethod = paymentMethod,
                promoCode = promoCode?.trim()?.takeIf { it.isNotEmpty() },
                returnUrl = "mydrop://billing/return?sub_id=${current.subscription.id}",
            )
            val result = container.billingService.createCheckout(
                endpoint = endpoint,
                request = request,
                acceptLanguage = Locale.getDefault().toLanguageTag(),
            )
            when (result) {
                is BillingResult.Success -> {
                    pendingBillingSubscriptionId = current.subscription.id
                    _billingSheet.value = null
                    _externalUrls.tryEmit(result.value.paymentUrl)
                }
                is BillingResult.Failure -> {
                    _billingSheet.update {
                        if (it?.subscription?.id == current.subscription.id) {
                            it.copy(submitting = false, checkoutError = result.message)
                        } else {
                            it
                        }
                    }
                }
            }
        }
    }

    fun notifyBrowserMissing() {
        emit(R.string.billing_error_browser_missing)
    }

    fun onAppResumed() {
        val targetId = pendingBillingSubscriptionId ?: return
        pendingBillingSubscriptionId = null
        startBillingRefreshPolling(targetId)
    }

    private fun onBillingReturn(subscriptionId: String?) {
        val subs = uiState.value.subscriptions
        val targetId = subscriptionId?.takeIf { id -> subs.any { it.id == id } }
            ?: pendingBillingSubscriptionId
            ?: return
        pendingBillingSubscriptionId = null
        startBillingRefreshPolling(targetId)
    }

    private suspend fun loadBillingManifest(sub: Subscription) {
        val url = sub.billingManifestUrl ?: return
        val result = container.billingService.fetchManifest(
            manifestUrl = url,
            acceptLanguage = Locale.getDefault().toLanguageTag(),
        )
        _billingSheet.update { state ->
            if (state?.subscription?.id != sub.id) {
                state
            } else {
                when (result) {
                    is BillingResult.Success -> state.copy(
                        loading = false,
                        manifest = result.value,
                        loadError = null,
                    )
                    is BillingResult.Failure -> state.copy(
                        loading = false,
                        loadError = result.message,
                    )
                }
            }
        }
    }

    private fun startBillingRefreshPolling(subscriptionId: String) {
        billingPollJob?.cancel()
        val before = uiState.value.subscriptions.firstOrNull { it.id == subscriptionId } ?: return
        val beforeExpire = before.userInfo?.expiresAtEpochSeconds ?: -1L
        val beforeHadError = before.lastError != null
        val beforeCount = before.nodeIds.size

        billingPollJob = viewModelScope.launch {
            emit(R.string.billing_returning_refresh)
            val delays = longArrayOf(1_500L, 3_000L, 5_000L)
            var lastSummary: String? = null
            for (waitMs in delays) {
                delay(waitMs)
                val current = uiState.value.subscriptions.firstOrNull { it.id == subscriptionId }
                    ?: break
                transient.update {
                    it.copy(refreshingSubscriptionIds = it.refreshingSubscriptionIds + subscriptionId)
                }
                lastSummary = try {
                    container.subscriptionRefresher.refresh(current)
                } finally {
                    transient.update {
                        it.copy(refreshingSubscriptionIds = it.refreshingSubscriptionIds - subscriptionId)
                    }
                }
                val after = uiState.value.subscriptions.firstOrNull { it.id == subscriptionId }
                if (after != null) {
                    val afterExpire = after.userInfo?.expiresAtEpochSeconds ?: -1L
                    val recovered = beforeHadError && after.lastError == null && after.nodeIds.isNotEmpty()
                    val extended = afterExpire > beforeExpire
                    val grew = after.nodeIds.size > beforeCount
                    if (recovered || extended || grew) {
                        emit(R.string.billing_renewed_ok)
                        return@launch
                    }
                }
            }
            if (!lastSummary.isNullOrBlank()) emit(lastSummary)
        }
    }

    // ------------------------------------------------------------ Import

    /**
     * The add sheet's entry point, where the user may have said what they are pasting.
     *
     * [AddKind.Auto] falls through to the same detection QR scans and shared text use; the other
     * kinds skip it. Naming a kind and getting silence back would be worse than the guessing it
     * replaced, so each branch says plainly when the text is not what it was called.
     */
    fun addFromText(raw: String, name: String?, kind: AddKind) {
        val text = raw.trim()
        if (text.isEmpty()) return

        when (kind) {
            AddKind.Auto -> importText(text)

            AddKind.Subscription -> {
                if (!text.startsWith("http", ignoreCase = true)) {
                    emit(R.string.message_not_a_subscription)
                    return
                }
                addSubscription(text, name)
            }

            AddKind.Server -> {
                val nodes = ProxyUriParser.parseAll(text)
                if (nodes.isEmpty()) {
                    emit(R.string.message_not_a_server)
                    return
                }
                container.profiles.addNodes(nodes)
                container.logs.info(R.string.log_servers_imported, nodes.size)
                emit(R.string.message_servers_added, nodes.size)
                warnAboutInsecure(nodes)
            }

            AddKind.Dns -> {
                // Named explicitly, so the path convention that keeps a subscription from being
                // read as a resolver is not applied here — the user already answered that.
                val profiles = DnsUriParser.parseAll(text).ifEmpty {
                    listOfNotNull(DnsUriParser.parse(text) ?: dnsFromPlainUrl(text, name))
                }
                if (profiles.isEmpty()) {
                    emit(R.string.message_not_a_dns)
                    return
                }
                container.profiles.addDnsProfiles(profiles)
                container.logs.info(R.string.log_dns_imported, profiles.size)
                emit(R.string.message_dns_added, profiles.first().name)
            }
        }
    }

    /** An https resolver whose path is not the well-known one, taken at the user's word. */
    private fun dnsFromPlainUrl(text: String, name: String?): DnsProfile? {
        if (!text.startsWith("https://", ignoreCase = true) &&
            !text.startsWith("h3://", ignoreCase = true)
        ) {
            return null
        }
        return DnsProfile(
            id = DnsProfile.stableId(text),
            name = name ?: text.substringAfter("://").substringBefore('/'),
            url = text,
        )
    }

    /**
     * Text the user put in themselves: pasted into the add sheet, or read off a QR code they
     * pointed the camera at. They asked for it, so it applies straight away.
     */
    fun importText(raw: String) {
        PairingInvite.decode(raw)?.let {
            _pairingInvite.value = it
            return
        }
        // A television offering itself as something to drive, rather than something to send a
        // subscription to. Two codes on two screens, and the phone can tell them apart without
        // asking which one was pointed at.
        RemoteInvite.decode(raw)?.let { invite ->
            viewModelScope.launch {
                remote.pair(invite)
                    .onSuccess { emit(R.string.remote_paired, it.displayName) }
                    .onFailure { emit(R.string.remote_pair_failed) }
            }
            return
        }
        applyImport(DeepLinkParser.parse(raw))
    }

    private val _remoteServerFilter = MutableStateFlow(ServerFilterState())
    val remoteServerFilter: StateFlow<ServerFilterState> = _remoteServerFilter.asStateFlow()

    private val _remoteCollapsedGroups = MutableStateFlow<Set<String>>(emptySet())
    val remoteCollapsedGroups: StateFlow<Set<String>> = _remoteCollapsedGroups.asStateFlow()

    private fun activeDebugSandbox(): DebugRemoteSandbox? =
        if (BuildConfig.DEBUG && _debugRemoteDemo.value) debugRemoteSandbox else null

    fun setDebugRemoteDemo(enabled: Boolean) {
        if (!BuildConfig.DEBUG) return
        val sandbox = debugRemoteSandbox ?: return
        _debugRemoteDemo.value = enabled
        if (enabled) {
            sandbox.open()
        } else {
            sandbox.close()
        }
    }

    fun openRemote(hostId: String? = null) {
        val sandbox = activeDebugSandbox()
        if (sandbox != null) {
            sandbox.open(hostId)
        } else {
            remote.open(hostId)
        }
    }

    fun closeRemote() {
        val sandbox = activeDebugSandbox()
        if (sandbox != null) {
            sandbox.close()
        } else {
            remote.close()
        }
    }

    fun reconnectRemote() {
        val sandbox = activeDebugSandbox()
        if (sandbox != null) {
            sandbox.reconnect()
        } else {
            remote.reconnect()
        }
    }

    fun lookForTelevisions() {
        if (activeDebugSandbox() != null) return
        remote.look()
    }

    fun sendToRemote(command: RemoteCommand) {
        val sandbox = activeDebugSandbox()
        if (sandbox != null) {
            sandbox.send(command)
        } else {
            remote.send(command)
        }
    }

    fun renameRemote(hostId: String, alias: String) {
        val sandbox = activeDebugSandbox()
        if (sandbox != null) {
            sandbox.rename(hostId, alias)
        } else {
            remote.rename(hostId, alias)
        }
    }

    fun forgetRemote(hostId: String) {
        val sandbox = activeDebugSandbox()
        if (sandbox != null) {
            sandbox.forget(hostId)
        } else {
            remote.forget(hostId)
        }
    }

    fun pairRemoteFromText(raw: String) {
        val invite = RemoteInvite.decode(raw)
        if (invite == null) {
            emit(R.string.remote_pair_failed)
            return
        }
        viewModelScope.launch {
            remote.pair(invite)
                .onSuccess { emit(R.string.remote_paired, it.displayName) }
                .onFailure { emit(R.string.remote_pair_failed) }
        }
    }

    fun setRemoteServerQuery(query: String) {
        _remoteServerFilter.update { it.copy(query = query) }
    }

    fun setRemoteServerSort(sort: ServerSort) {
        _remoteServerFilter.update { it.copy(sort = sort) }
    }

    fun toggleRemoteServerProtocol(protocol: Protocol) {
        _remoteServerFilter.update { cur ->
            val next = if (protocol in cur.selectedProtocols) {
                cur.selectedProtocols - protocol
            } else {
                cur.selectedProtocols + protocol
            }
            cur.copy(selectedProtocols = next)
        }
    }

    fun clearRemoteServerProtocols() {
        _remoteServerFilter.update { it.copy(selectedProtocols = emptySet()) }
    }

    fun toggleRemoteServerCountry(code: String) {
        _remoteServerFilter.update { cur ->
            val next = if (code in cur.selectedCountries) {
                cur.selectedCountries - code
            } else {
                cur.selectedCountries + code
            }
            cur.copy(selectedCountries = next)
        }
    }

    fun setRemoteServerCountryMode(mode: CountryFilterMode) {
        _remoteServerFilter.update { it.copy(countryMode = mode) }
    }

    fun clearRemoteServerCountries() {
        _remoteServerFilter.update { it.copy(selectedCountries = emptySet()) }
    }

    fun resetRemoteServerFilters() {
        _remoteServerFilter.update {
            it.copy(
                sort = ServerSort.Default,
                selectedProtocols = emptySet(),
                selectedCountries = emptySet(),
                countryMode = CountryFilterMode.Include,
            )
        }
    }

    fun toggleRemoteServerGroup(groupId: String) {
        _remoteCollapsedGroups.update { cur ->
            if (groupId in cur) cur - groupId else cur + groupId
        }
    }

    fun notifyRemoteMessage(@StringRes resId: Int) = emit(resId)

    fun dismissPairingInvite() {
        if (!_pairingSending.value) _pairingInvite.value = null
    }

    fun sendSubscriptionToTv(subscriptionId: String) {
        val invite = _pairingInvite.value ?: return
        val subscription = uiState.value.subscriptions.firstOrNull { it.id == subscriptionId } ?: return
        if (_pairingSending.value) return
        viewModelScope.launch {
            _pairingSending.value = true
            runCatching {
                container.pairingClient.send(
                    invite,
                    SubscriptionTransfer(
                        name = subscription.name,
                        url = subscription.url,
                        userAgentOverride = subscription.userAgentOverride,
                        // The TV must get its own per-installation identity. A provider header
                        // entered manually may contain x-hwid, so strip it even though ordinary
                        // Yumi subscriptions keep that identity outside this map.
                        headers = subscription.headers.filterKeys { !it.equals("x-hwid", ignoreCase = true) },
                    ),
                )
            }.onSuccess { result ->
                if (result.accepted) {
                    _pairingInvite.value = null
                    emit(R.string.pairing_sent, result.subscriptionName ?: subscription.name)
                } else {
                    emit(R.string.pairing_rejected)
                }
            }.onFailure {
                emit(R.string.pairing_failed)
            }
            _pairingSending.value = false
        }
    }

    /**
     * Text that arrived from outside — a `happ://` link tapped in a browser, a share from another
     * app — which is a different thing entirely and gets a confirmation first.
     *
     * The schemes are declared `BROWSABLE` in the manifest, so any web page can navigate to
     * `happ://add/<base64 of a subscription url>` and, until this existed, the app would add that
     * subscription and immediately fetch it. From there `addNodes` fills a blank `selectedNodeId`,
     * and with "pick the fastest" or failover on, somebody else's server can end up carrying the
     * traffic. Nothing about that requires the user to have agreed to anything.
     *
     * An unreadable link is reported rather than confirmed: there is nothing to agree to.
     */
    fun importFromExternalLink(raw: String) {
        val payload = DeepLinkParser.parse(raw)
        if (payload is DeepLinkPayload.BillingReturn) {
            onBillingReturn(payload.subscriptionId)
            return
        }
        if (payload is DeepLinkPayload.Unsupported) {
            emit(strings.describe(payload))
            return
        }
        _pendingImport.value = PendingImport(payload = payload, source = originOf(raw))
    }

    fun confirmPendingImport() {
        val pending = _pendingImport.value ?: return
        _pendingImport.value = null
        applyImport(pending.payload)
    }

    fun dismissPendingImport() {
        _pendingImport.value = null
    }

    /** Where a link claims to come from, for the confirmation to show. */
    private fun originOf(raw: String): String {
        val body = raw.trim().substringAfter("://", missingDelimiterValue = "")
        val host = body.substringBefore('/').substringAfter('@').substringBefore('?')
        return host.ifEmpty { raw.trim().take(40) }
    }

    private fun applyImport(payload: DeepLinkPayload) {
        when (payload) {
            is DeepLinkPayload.AddSubscription -> addSubscription(payload.url, payload.name)

            is DeepLinkPayload.AddNodes -> {
                container.profiles.addNodes(payload.nodes)
                container.logs.info(R.string.log_servers_imported, payload.nodes.size)
                emit(R.string.message_servers_added, payload.nodes.size)
                warnAboutInsecure(payload.nodes)
            }

            is DeepLinkPayload.AddDns -> {
                container.profiles.addDnsProfiles(payload.profiles)
                container.logs.info(R.string.log_dns_imported, payload.profiles.size)
                if (payload.profiles.size == 1) {
                    emit(R.string.message_dns_added, payload.profiles.single().name)
                } else {
                    emit(R.string.message_dns_added_many, payload.profiles.size)
                }
            }

            is DeepLinkPayload.BillingReturn -> onBillingReturn(payload.subscriptionId)

            is DeepLinkPayload.Unsupported -> emit(strings.describe(payload))
        }
    }

    /**
     * Names the servers that arrived asking for certificate checking to be skipped.
     *
     * `allowInsecure=1` rides in a link's query string, where nobody reads it, and it decides
     * whether the connection can be read by whoever carries it. Setting it by hand already
     * produces a snackbar; arriving with it set used to produce nothing but a small badge in the
     * list, which is not where somebody looks right after pasting forty servers.
     */
    private fun warnAboutInsecure(nodes: List<ProxyNode>) {
        val count = nodes.count { node ->
            node.tls?.let { it.enabled && it.insecure && it.reality == null } == true
        }
        if (count > 0) {
            container.logs.warn(R.string.log_imported_insecure, count)
            emit(R.string.message_imported_insecure, count)
        }
    }

    fun removeNode(nodeId: String) = container.profiles.removeNode(nodeId)

    // ---------------------------------------------------------- Settings

    fun updateSettings(transform: (AppSettings) -> AppSettings) =
        container.settings.update(transform)

    /** Folds one subscription group on the servers tab shut, or opens it again. */
    fun toggleServerGroup(groupId: String) = updateSettings { settings ->
        settings.copy(
            collapsedGroupIds = if (groupId in settings.collapsedGroupIds) {
                settings.collapsedGroupIds - groupId
            } else {
                settings.collapsedGroupIds + groupId
            },
        )
    }

    /**
     * Null puts the resolver from settings back in charge.
     *
     * Applied to a running tunnel, not just stored. The resolver is baked into the configuration
     * the core is holding, so picking another one and leaving the core alone would show a chosen
     * resolver that nothing resolves through — the same quiet lie the routing chips used to tell
     * before they reloaded. Reloading in place costs about a second and no consent dialog.
     */
    fun selectDns(id: String?) {
        if (uiState.value.selectedDnsId == id) return
        container.profiles.selectDnsProfile(id)
        applyDnsToRunningTunnel(
            container.profiles.selectedDnsProfile()?.name
                ?: strings.get(R.string.message_dns_from_settings),
        )
    }

    fun removeDns(id: String) {
        // Removing the resolver in use falls back to the settings field, which is a change to the
        // running configuration exactly like selecting another one.
        val wasSelected = uiState.value.selectedDnsId == id
        container.profiles.removeDnsProfile(id)
        if (wasSelected) {
            applyDnsToRunningTunnel(strings.get(R.string.message_dns_from_settings))
        }
    }

    private fun applyDnsToRunningTunnel(name: String) {
        if (!uiState.value.vpnState.isActive) return
        val node = container.profiles.selectedNode() ?: return
        container.tunnelLauncher.connectTo(node, "resolver changed")
        emit(R.string.message_dns_applied, name)
    }

    fun clearLogs() = container.logs.clear()

    fun clearConnections() = container.connectionLog.clear()

    fun addCustomRule(action: CustomRules.Action, raw: String): Boolean {
        val entry = CustomRules.normalize(raw)
        if (entry == null) {
            emit(R.string.message_custom_rule_invalid)
            return false
        }
        updateSettings { it.copy(customRules = it.customRules.adding(action, entry)) }
        val bucketRes = when (action) {
            CustomRules.Action.Proxy -> R.string.custom_rules_action_proxy
            CustomRules.Action.Direct -> R.string.custom_rules_action_direct
            CustomRules.Action.Block -> R.string.custom_rules_action_block
        }
        emit(R.string.message_custom_rule_added, strings.get(bucketRes), entry.removePrefix("domain:"))
        return true
    }

    fun removeCustomRule(action: CustomRules.Action, entry: String) {
        updateSettings { it.copy(customRules = it.customRules.removing(action, entry)) }
    }

    // ----------------------------------------------------------- Helpers

    private fun guessName(url: String): String =
        runCatching { java.net.URL(url).host }.getOrNull()?.removePrefix("www.")
            ?: strings.get(R.string.message_default_subscription_name)

    private fun emit(message: String) {
        _messages.tryEmit(message)
    }

    private fun emit(@StringRes id: Int, vararg args: Any) = emit(strings.get(id, *args))

    private companion object {
        /** One phase's worth of 150 ms samples, which is exactly the window the trace shows. */
        const val TRACE_SAMPLES = 60
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            MainViewModel(container) as T
    }
}
