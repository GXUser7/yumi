package com.mydrop.vpn.data

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.PowerManager
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.core.model.NodeIdMigration
import com.mydrop.vpn.core.model.VpnState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.mydrop.vpn.pairing.PairingClient
import com.mydrop.vpn.remote.RemoteClient
import com.mydrop.vpn.remote.RemoteProbe
import com.mydrop.vpn.vpn.CrashAndExitRecorder
import com.mydrop.vpn.vpn.XrayCore

/**
 * Manual dependency graph. The object count here is small enough that a DI framework would add
 * build time and indirection without buying anything.
 */
class AppContainer(context: Context) {

    private val appContext = context.applicationContext

    private var reportCoroutineFailure: (CoroutineContext, Throwable) -> Unit = { _, error ->
        runCatching { android.util.Log.e(COROUTINE_TAG, "uncaught coroutine failure", error) }
    }

    private val coroutineExceptionHandler = CoroutineExceptionHandler { coroutineContext, throwable ->
        runCatching { reportCoroutineFailure(coroutineContext, throwable) }
    }

    val applicationScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + coroutineExceptionHandler,
    )

    private val appForegroundCount = AtomicInteger(0)

    private val versionName: String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull()?.substringBefore('-') ?: "0"

    // Order matters here: the journal writes localized lines, so it needs the resolver, and the
    // resolver needs somewhere to read the chosen language from.
    /**
     * Indirection because the journal is built after the first store that reports into it. Writes
     * only ever happen after construction, so by the time this is called it points somewhere.
     */
    private var reportWriteFailure: (Throwable) -> Unit = {}
    private val writeFailure: (Throwable) -> Unit = { reportWriteFailure(it) }

    val settings = SettingsRepository(context.filesDir, applicationScope, writeFailure)
    val installedApps = InstalledApps(appContext, settings)
    val strings = Strings(context) { settings.value.language }
    /**
     * Whether this build is debuggable — the flag Android itself sets, so no build plumbing and
     * no way for a release to switch the leak hunt's instruments on by accident.
     */
    private val debuggable = (appContext.applicationInfo.flags and
        android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /**
     * The journal on disk, in every build.
     *
     * Debug builds only until now, and what changed is the bug reports. Somebody on a release
     * build whose tunnel died in the night has nothing to send in the morning: the in-memory
     * journal no longer reaches back that far, and the save button on the logs screen — which
     * exists for precisely this handover — answered "nothing to send" because the file it copies
     * was never written. A fault nobody can hand over is a fault nobody fixes.
     *
     * The privacy cost that kept it debug-only is real and has not gone away; see [DiagnosticLog].
     * It is answered differently here rather than ignored: the file sits in the app's private
     * directory where no other app can read it, it is bounded and rotated, the screen's own
     * clear button empties it, and it leaves the phone only when its owner saves it and attaches
     * it somewhere by hand.
     *
     * Smaller in release than in debug, because fifty megabytes is a fair price on the phone of
     * somebody hunting a bug and not on everybody's.
     */
    val diagnostics = DiagnosticLog(
        directory = java.io.File(context.filesDir, "diagnostics"),
        enabled = true,
        maxBytes = if (debuggable) DiagnosticLog.MAX_BYTES else DiagnosticLog.RELEASE_MAX_BYTES,
    )

    /**
     * Lines written by cores that should no longer exist, and nothing else.
     *
     * Debug builds only — this is an instrument for finding one fault, not a feature. It stays
     * empty on a healthy phone, which is itself the reading: a file with anything in it is a leak
     * that happened, with the time it started and how old the leaked core was.
     *
     * Separate from [diagnostics] because that journal is the casualty. A leak writes hundreds of
     * lines a second, so a record kept inside the ring it is overflowing is a record that rotates
     * itself away before anybody looks — which is exactly what happened on the third of September,
     * where fifty megabytes of journal covered two minutes and said nothing about the three cores
     * that filled it.
     */
    val coreLeakLog = DiagnosticLog(
        directory = java.io.File(context.filesDir, "diagnostics"),
        enabled = debuggable,
        name = DiagnosticLog.CORES_FILE_NAME,
        maxBytes = 4L * 1024 * 1024,
    )

    /** True in debug builds, where the leak hunt's instruments are allowed to run. */
    val diagnosticBuild: Boolean get() = debuggable

    /** Says out loud what the app would otherwise fix in silence. */
    val alerts = AlertNotifier(appContext, strings, enabled = { kind ->
        settings.value.let {
            when (kind) {
                AlertKind.Server -> it.alertServer
                AlertKind.Dns -> it.alertDns
                AlertKind.Update -> it.alertUpdate
                AlertKind.Lists -> it.alertLists
            }
        }
    })

    val logs = LogRepository(strings, diagnostics)

    init {
        reportCoroutineFailure = ::logCoroutineFailure
        CrashAndExitRecorder.install(appContext, diagnostics, logs)
    }

    val connectionLog = ConnectionLog()
    val profiles = ProfileRepository(context.filesDir, applicationScope, writeFailure)
    val latencyTester = LatencyTester(
        timeoutProvider = { settings.value.probeTimeoutMillis },
        settingsProvider = { settings.value },
        coreProber = CoreProber { nodes, currentSettings, timeoutMillis, concurrency, onResult ->
            XrayCore.probeNodes(
                nodes = nodes,
                settings = currentSettings,
                timeoutMillis = timeoutMillis,
                concurrency = concurrency,
                onTrace = { logs.trace(PROBE_TAG, it) },
                onResult = onResult,
            )
        },
        isTunnelRunning = { XrayCore.running },
        onTrace = { logs.trace(PING_TAG, it) },
    )
    val tunnelHealth = TunnelHealthCheck(
        logs = logs,
        probeUrl = { settings.value.probeUrl },
        timeoutMillis = { settings.value.probeTimeoutMillis },
    )
    val speedTester = SpeedTester(logs, strings)
    val pairingClient = PairingClient(appContext)

    /**
     * What this device calls itself on the local network.
     *
     * The set says so out loud — it is the thing being looked for, and "Yumi TV" beside the model
     * is what somebody picks out of a list on their phone. The phone answers with its model alone,
     * because the only place that name is ever shown is the television's own list of remotes.
     */
    /** Which of the two apps this process is. The remote's two halves are the only users. */
    private val isTelevision = appContext.packageName.startsWith("com.mydrop.vpn.tv")

    private val remoteDeviceName: String =
        if (isTelevision) {
            "Yumi TV · ${android.os.Build.MODEL}"
        } else {
            android.os.Build.MODEL.orEmpty().ifBlank { "Phone" }
        }

    /** Both halves of the remote control live here; only one of them is ever used per app. */
    val remote = RemoteRepository(
        directory = context.filesDir,
        scope = applicationScope,
        deviceName = { remoteDeviceName },
        onWriteFailure = writeFailure,
    )
    val remoteClient = RemoteClient(appContext)
    val remoteProbe = RemoteProbe(appContext)

    /** The phone's end. On a television it is built and never started. */
    val remoteConsole = RemoteConsole(
        scope = applicationScope,
        store = remote,
        client = remoteClient,
        probe = remoteProbe,
        deviceName = { remoteDeviceName },
    )

    /**
     * Identity handed to panels that count devices. Created on first use and kept in settings, so
     * it survives restarts — a panel that saw a new identifier on every refresh would burn through
     * the user's device limit in a week.
     */
    private val appUserAgent = "Yumi/$versionName (Android ${android.os.Build.VERSION.RELEASE}; " +
        "${android.os.Build.MODEL})"

    val subscriptionService = SubscriptionService(
        logs = logs,
        strings = strings,
        // Named like every other client does it — version, platform, model. Panels read the agent
        // to decide which format to emit, and the caching front-ends in front of them key on it
        // too, so a bare "Yumi (Android)" shares one cache entry with every other install and can
        // be served an answer that was refused to somebody else.
        userAgent = appUserAgent,
        identity = { deviceIdentity() },
        allowLocalBillingHttp = debuggable,
    )

    val billingService = BillingService(
        logs = logs,
        strings = strings,
        userAgent = appUserAgent,
        allowLocalHttp = debuggable,
    )

    val tunnelConfigs = TunnelConfigBuilder(
        context = context.applicationContext,
        settings = settings,
        logs = logs,
        selectedDns = { profiles.selectedDnsProfile()?.url },
        switchableGroup = ::switchableGroup,
        // A lambda, so the two can depend on each other: the store needs the tunnel's loopback
        // inbound to download through, and the builder needs to know whether the files are there.
        // Neither is asked until a configuration is actually being built.
        geoAvailable = { geoAssets.available() },
        // Late-bound for the same reason: the guard needs the launcher, which needs the tunnel,
        // which needs this builder.
        ipv6Allowed = { active, members -> ipv6Guard.allows(active, members) },
        providerProfile = { node -> profiles.providerProfileFor(node) },
        geoKnown = { reference -> geoAssets.knows(reference) },
    )

    /**
     * Every server the tunnel may be moved onto without a restart.
     *
     * Deliberately not the whole subscription: each member is an outbound in the document the core
     * parses at startup, and three hundred of them would be paid for on every connect by everyone,
     * to make instant a switch that will never happen. The membership is exactly the places the
     * app itself can decide to go — the chosen server, the mobile list, and the failover pool —
     * and anything outside it still works, just the old expensive way.
     */
    private fun switchableGroup(selected: com.mydrop.vpn.core.model.ProxyNode):
        List<com.mydrop.vpn.core.model.ProxyNode> {
        val currentSettings = settings.value
        if (!currentSettings.autoFailover) return listOf(selected)
        val state = profiles.state.value
        return com.mydrop.vpn.core.model.FailoverGroup.switchable(
            nodes = state.visibleNodes,
            selected = selected,
            latencies = state.latencies,
            settings = currentSettings,
            limit = SWITCHABLE_LIMIT,
        )
    }

    /**
     * The real Xray tunnel. [SimulatedTunnelController] is kept around deliberately: it is the
     * only way to exercise the connect screen's states without a working server, and swapping it
     * back in is a one-line change.
     */
    init {
        // The other half of the id move. The servers live in the profile store and the two lists
        // the user curated live in the settings store, and only this class holds both — so the
        // mapping is computed there and applied here, before anything reads either.
        val moved = profiles.nodeIdMigration
        if (moved.isNotEmpty()) {
            settings.update { current ->
                current.copy(
                    failoverNodeIds = NodeIdMigration.follow(current.failoverNodeIds, moved),
                    mobileNodeIds = NodeIdMigration.follow(current.mobileNodeIds, moved),
                )
            }
            logs.debug(R.string.log_node_ids_migrated, moved.size)
        }
    }

    val tunnel: TunnelController = XrayTunnelController(
        context = context.applicationContext,
        configs = tunnelConfigs,
        logs = logs,
        settings = settings,
        onStartAborted = { tunnelLauncher.clearPendingContinuation("start_aborted") },
    )

    /**
     * Fetches the geo databases the first time a tunnel comes up, and never again while running.
     *
     * After a connection rather than at startup, and the reason is the whole design of the store:
     * the files live on GitHub, the networks that make this app worth having are the ones where
     * GitHub does not answer, and the only road that works there is the tunnel itself. Until it is
     * up there is nothing to fall back to.
     *
     * A failure is not retried in a loop and not surfaced beyond the journal. Without the databases
     * the routing rules that name them are simply left out of the configuration, which the factory
     * already does — the tunnel comes up either way, carrying everything through the proxy.
     */
    val geoAssets: GeoAssetStore =
        GeoAssetStore(context.applicationContext, logs)

    val geoZones: GeoZoneRepository = GeoZoneRepository(
        filesDir = context.filesDir,
        scope = applicationScope,
        onWriteFailure = writeFailure,
        logs = logs,
        saveDebounceMillis = GeoZoneRepository.DEFAULT_SAVE_DEBOUNCE_MILLIS,
    )

    val geoMonitor: GeoLocationMonitor = GeoLocationMonitor(
        context = appContext,
        settings = settings,
        tunnel = tunnel,
        geoZones = geoZones,
        logs = logs,
        scope = applicationScope,
    )

    val mapTiles: MapTileStore =
        MapTileStore(appContext, applicationScope)

    private val geoOnFirstConnection = applicationScope.launch {
        if (!geoAssets.available()) {
            geoAssets.refresh()
        }
        if (!geoAssets.available()) {
            tunnel.state.first { it is VpnState.Connected }
            if (!geoAssets.available()) geoAssets.refresh()
        }
    }

    /**
     * Single-flight ping sweep coordinator shared by phone UI, TV UI, remote host, and post-connect
     * auto-select background continuations so manual pings and background sweeps never overlap and
     * every screen reflects the same live `pingingNodeIds` spinners.
     */
    val pingCoordinator: FilteredPingCoordinator = FilteredPingCoordinator.batched(
        scope = applicationScope,
        recordLatencies = ::recordSurvivingLatencies,
        onTrace = { logs.trace(PING_TAG, it) },
    )

    private val autoSelectContinuation = AutoSelectContinuationCoordinator(
        scope = applicationScope,
        profiles = profiles,
        settings = settings,
        tunnel = tunnel,
        latencyTester = latencyTester,
        pingCoordinator = pingCoordinator,
        logs = logs,
    )

    /**
     * Shared by every entry point that can raise the tunnel: the UI, the Quick Settings tile,
     * the boot receiver and the service's own restart path.
     */
    val tunnelLauncher = TunnelLauncher(
        profiles = profiles,
        settings = settings,
        tunnel = tunnel,
        latencyTester = latencyTester,
        logs = logs,
        strings = strings,
        rulesChangeFor = { node -> tunnelConfigs.rulesChangeFor(node) },
        onContinueSweep = autoSelectContinuation::launch,
        onCancelContinuation = autoSelectContinuation::cancelActive,
    )

    val subscriptionRefresher = SubscriptionRefresher(
        profiles = profiles,
        service = subscriptionService,
        logs = logs,
        strings = strings,
    )

    /**
     * The television's end of the remote control, and nothing at all on a phone.
     *
     * Here rather than in the screen's view model on purpose. The activity dies when somebody
     * presses Home; a running tunnel keeps the process alive through its own foreground service,
     * and this is what lets the phone still switch the set off after the app has been left.
     */
    val remoteHost: RemoteHost? = if (!isTelevision) null else RemoteHost(
        context = appContext,
        scope = applicationScope,
        store = remote,
        profiles = profiles,
        settings = settings,
        tunnel = tunnel,
        launcher = tunnelLauncher,
        latencyTester = latencyTester,
        subscriptionRefresher = subscriptionRefresher,
        installedApps = installedApps,
        pingCoordinator = pingCoordinator,
    )

    /**
     * Moves the tunnel off a server that has stopped answering. Runs for the life of the process
     * and does nothing until a tunnel is up and the setting is on.
     */
    val failoverWatchdog = FailoverWatchdog(
        profiles = profiles,
        settings = settings,
        tunnel = tunnel,
        launcher = tunnelLauncher,
        latencyTester = latencyTester,
        tunnelHealth = tunnelHealth,
        configs = tunnelConfigs,
        logs = logs,
        alerts = alerts,
        scope = applicationScope,
        geoZones = geoZones,
        geoMonitor = geoMonitor,
        isDeviceIdle = {
            runCatching {
                appContext.getSystemService(PowerManager::class.java)?.isDeviceIdleMode == true
            }.getOrDefault(false)
        },
    )

    /** Hands applications IPv6 only through servers that were seen to carry it. */
    val ipv6Guard: Ipv6Guard = Ipv6Guard(
        filesDir = context.filesDir,
        settings = settings,
        profiles = profiles,
        tunnel = tunnel,
        launcher = tunnelLauncher,
        configs = tunnelConfigs,
        logs = logs,
        scope = applicationScope,
        onWriteFailure = writeFailure,
    )

    /**
     * New versions of the app itself. The user agent is the same one subscriptions use — GitHub
     * refuses requests without one outright.
     */
    val updates = UpdateRepository(
        context = context.applicationContext,
        service = UpdateService(
            userAgent = "Yumi/$versionName (Android ${android.os.Build.VERSION.RELEASE}; " +
                "${android.os.Build.MODEL})",
            strings = strings,
            assetPrefix = if (appContext.packageName.startsWith("com.mydrop.vpn.tv")) "yumi-tv" else "yumi",
        ),
        settings = settings,
        logs = logs,
        alerts = alerts,
        strings = strings,
        currentVersion = versionName,
        scope = applicationScope,
    )

    private val updateScheduler = UpdateScheduler(
        settings = settings,
        updates = updates,
        scope = applicationScope,
    )

    /** Re-reads server lists on the cadence chosen in settings, and immediately on app start when enabled. */
    val subscriptionScheduler = SubscriptionScheduler(
        profiles = profiles,
        settings = settings,
        refresher = subscriptionRefresher,
        logs = logs,
        scope = applicationScope,
        // Both phone and TV default AppSettings.subscriptionUpdateOnStart to true and expose an
        // explicit toggle for it, so honoring settings rather than hardcoding TV avoids ignoring
        // the user's switch.
        refreshOnStart = false,
        shouldRunBackgroundTick = {
            isTelevision || tunnel.state.value.isActive || appForegroundCount.get() > 0
        },
    )

    /** Hands a running tunnel a new configuration when a setting it was built from changes. */
    val tunnelSettingsApplier = TunnelSettingsApplier(
        settings = settings,
        installedApps = installedApps,
        profiles = profiles,
        tunnel = tunnel,
        launcher = tunnelLauncher,
        logs = logs,
        scope = applicationScope,
    )

    /** Keeps the failover list free of servers a subscription refresh has taken away. */
    val staleSelectionPruner = StaleSelectionPruner(
        profiles = profiles,
        settings = settings,
        logs = logs,
        alerts = alerts,
        scope = applicationScope,
    )

    private fun recordSurvivingLatencies(results: List<com.mydrop.vpn.core.model.LatencyResult>) {
        if (results.isEmpty()) return
        val currentIds = profiles.allNodes.mapTo(HashSet()) { it.id }
        val surviving = results.filter { it.nodeId in currentIds }
        if (surviving.isNotEmpty()) {
            profiles.recordLatencies(surviving)
        }
    }

    private companion object {
        /** Members past this buy nothing: the app only ever chooses from the lists above. */
        const val SWITCHABLE_LIMIT = com.mydrop.vpn.core.model.FailoverGroup.SWITCHABLE
        const val COROUTINE_TAG = "YumiCoroutine"
        const val PING_TAG = "YumiPing"
        const val PROBE_TAG = "YumiProbe"
        const val MAX_COROUTINE_STACK_CHARS = 8_192
    }

    init {
        // A store that cannot write is losing the user's servers silently; now it says so.
        reportWriteFailure = { error ->
            logs.error(R.string.log_store_write_failed, error.message ?: error::class.simpleName.orEmpty())
        }
        (appContext as? Application)?.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    if (appForegroundCount.incrementAndGet() == 1) {
                        subscriptionScheduler.onBecameActive()
                    }
                }

                override fun onActivityStopped(activity: Activity) {
                    appForegroundCount.updateAndGet { (it - 1).coerceAtLeast(0) }
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
        remoteHost?.start()
        failoverWatchdog.start()
        geoMonitor.start()
        ipv6Guard.start()
        staleSelectionPruner.start()
        installedApps.start()
        tunnelSettingsApplier.start()
        subscriptionScheduler.start()
        updateScheduler.start()
        applicationScope.launch {
            tunnel.state.collect { state ->
                com.mydrop.vpn.vpn.TunnelWidgetProvider.updateAll(appContext, state)
            }
        }
        applicationScope.launch {
            tunnel.state
                .map { it is VpnState.Connected }
                .distinctUntilChanged()
                .collect { connected ->
                    if (connected) subscriptionScheduler.onBecameActive()
                }
        }
        applicationScope.launch {
            geoAssets.state
                .map { it.ready }
                .distinctUntilChanged()
                .collect { ready ->
                    if (ready &&
                        tunnel.state.value is VpnState.Connected &&
                        tunnelConfigs.geoInForce.value == false
                    ) {
                        profiles.selectedNode()?.let { node ->
                            logs.info(R.string.log_settings_reapplied)
                            tunnelLauncher.switchTo(node, reloadConfig = true)
                        }
                    }
                }
        }
    }

    private fun logCoroutineFailure(coroutineContext: CoroutineContext, throwable: Throwable) {
        val name = coroutineContext[CoroutineName]?.name
        val where = if (name != null) "coroutine=$name" else "coroutine"
        val stack = StringWriter().also { writer ->
            throwable.printStackTrace(PrintWriter(writer))
        }.toString().let { raw ->
            if (raw.length > MAX_COROUTINE_STACK_CHARS) {
                raw.take(MAX_COROUTINE_STACK_CHARS) + "\n... (truncated)"
            } else {
                raw
            }
        }
        diagnostics.write('E', COROUTINE_TAG, "uncaught failure on $where: $stack")
        logs.error("Uncaught $where error: ${throwable.message ?: throwable::class.simpleName.orEmpty()}")
        runCatching { android.util.Log.e(COROUTINE_TAG, "uncaught failure on $where", throwable) }
    }

    /** Whether the current connection is metered; see MainViewModel.speedTestIsMetered. */
    fun isActiveNetworkMetered(): Boolean = runCatching {
        appContext.getSystemService(android.net.ConnectivityManager::class.java)
            ?.isActiveNetworkMetered == true
    }.getOrDefault(false)

    private fun deviceIdentity(): DeviceIdentity {
        val stored = settings.value.deviceId.ifEmpty {
            java.util.UUID.randomUUID().toString().also { generated ->
                settings.update { it.copy(deviceId = generated) }
            }
        }
        return DeviceIdentity(
            hwid = stored,
            os = "Android",
            osVersion = android.os.Build.VERSION.RELEASE.orEmpty(),
            model = android.os.Build.MODEL.orEmpty(),
        )
    }
}
