package com.mydrop.vpn.data

import android.content.Context
import android.os.Looper
import com.mydrop.vpn.shared.R
import com.mydrop.vpn.core.model.ProviderProfile
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.RoutingMode
import com.mydrop.vpn.core.model.dialed
import com.mydrop.vpn.core.xray.XrayConfigFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking

/**
 * Turns a chosen server into the document the core reads at startup.
 *
 * This lives apart from [SingBoxTunnelController] because the service needs it too: when Android
 * starts the tunnel by itself — Always-on VPN, or the restart that follows the process being
 * killed — there is no controller call and no intent extras to read the configuration from, so
 * the service rebuilds it from the stored profile through this same path.
 */
class TunnelConfigBuilder(
    private val context: Context,
    private val settings: SettingsRepository,
    private val logs: LogRepository,
    /** Resolver chosen on the DNS screen, if any. Null falls back to the settings field. */
    private val selectedDns: () -> String? = { null },
    /**
     * Every server the tunnel may move onto without being restarted, the chosen one included.
     *
     * A lambda rather than the profile store itself: this class is handed to the service, which
     * has no business reaching into profiles, and the membership question belongs where the
     * failover pool is already decided.
     */
    private val switchableGroup: (ProxyNode) -> List<ProxyNode> = { listOf(it) },
    /**
     * Whether the geo databases are on disk right now.
     *
     * Asked rather than held, and asked at build time: they arrive in the background after the
     * first connection, so a value captured earlier would keep the rules out of the document long
     * after the files landed.
     */
    private val geoAvailable: () -> Boolean = { false },
    /**
     * Whether applications may be handed IPv6 addresses through these servers: the members of the
     * one the tunnel starts on, then every member the document holds. See [Ipv6Guard].
     *
     * Asked only when the setting is on; off is off, whatever any server can do.
     */
    private val ipv6Allowed: (active: List<ProxyNode>, members: List<ProxyNode>) -> Boolean =
        { _, _ -> true },
    /**
     * The routing and DNS a server's provider wrote for it; see [ProviderProfile]. Asked only when
     * the user has switched the provider's routing on.
     */
    private val providerProfile: (ProxyNode) -> ProviderProfile? = { null },
    /** Whether the databases on disk hold a `geosite:`/`geoip:` category; see `GeoAssetStore.knows`. */
    private val geoKnown: (String) -> Boolean = { false },
    /** Optional server-address DoH resolver hook (overridden in unit tests). */
    private val resolveNode: ((ProxyNode, String) -> ProxyNode)? = null,
) {

    /** What the running document decided about IPv6, and the members it decided it for. */
    data class Ipv6InForce(
        /** Whether the resolver in the running core answers `AAAA`. */
        val answers: Boolean,
        /** Every member the running core holds, in the order it holds them. */
        val members: List<ProxyNode>,
    )

    private val _ipv6 = MutableStateFlow<Ipv6InForce?>(null)

    /**
     * Null while no document is in force. Recorded rather than recomputed, for the same reason as
     * [switchable]: what matters is what the core was handed, and the verdicts it was decided from
     * may have moved since.
     */
    val ipv6: StateFlow<Ipv6InForce?> = _ipv6.asStateFlow()

    /** Which resolver the running document starts on, and whose it is. */
    data class DnsInForce(
        /** What the running core asks first; see [XrayConfigFactory.Document.resolver]. */
        val resolver: String,
        /**
         * Whether [resolver] is the provider's (its routing is on and it sent resolvers) rather
         * than one from the user's settings.
         */
        val provider: Boolean,
        /** Whether [resolver] is the fallback, put there because the one before it stopped answering. */
        val fallback: Boolean,
        /** The routing mode the document was built for, which decides what the shipped default is. */
        val mode: RoutingMode,
    ) {
        /**
         * Whether the watchdog's DNS check applies to [resolver]. True for anything except the
         * app's own default, which is not checked (see [XrayConfigFactory.isShippedResolver]).
         *
         * A provider's resolver counts as chosen, whatever it is. The app did not pick it: the
         * provider wrote it, and the user switched the provider's routing on. It is usually plain
         * UDP through the server, which breaks more easily than any other resolver a document can
         * hold, and that outage is what the fallback exists for. Judged by the user's resolver
         * instead, a dead one went unnoticed whenever the user's was the default.
         *
         * The fallback is checked too. It is only ever there because the resolver before it
         * failed, and a dead fallback is reported once and never causes a rebuild.
         */
        val policed: Boolean
            get() = provider || fallback || !XrayConfigFactory.isShippedResolver(resolver, mode)
    }

    private val _dns = MutableStateFlow<DnsInForce?>(null)

    /**
     * Null while no document is in force. Recorded rather than recomputed, like [ipv6]. The
     * resolver to police and to name is the one the core was handed. The DNS screen, the settings
     * field and the provider's profile can all have changed since then. With the provider's
     * routing on, the user's own resolver is not in the document at all.
     */
    val dns: StateFlow<DnsInForce?> = _dns.asStateFlow()

    private val _switchable = MutableStateFlow<Set<String>>(emptySet())

    private val _geoInForce = MutableStateFlow<Boolean?>(null)

    /**
     * Whether the running document was built with `geoip.dat` and `geosite.dat` available on disk.
     * Null while no document is in force.
     */
    val geoInForce: StateFlow<Boolean?> = _geoInForce.asStateFlow()

    private val _dnsFallback = MutableStateFlow(false)

    /**
     * Whether the next document should carry the fallback resolver instead of the chosen one.
     *
     * Kept here rather than in settings because it is a fact about right now, not a preference:
     * it must not survive a restart. A resolver that was down an hour ago is the most likely thing
     * in the world to be up again, and a flag persisted to disk would leave every future tunnel
     * quietly using somebody else's DNS until a human noticed.
     *
     * Read at [build] time, so the switch happens on the next connection — which is what the
     * watchdog asks for immediately after setting it.
     *
     * While it is set the fallback replaces every resolver the document would otherwise name: the
     * DNS screen's choice, the settings field, and a provider's own resolvers when its routing is
     * switched on. The provider's rules still apply. See `XrayConfigFactory.build`.
     */
    val dnsFallback: StateFlow<Boolean> = _dnsFallback.asStateFlow()

    /**
     * Clears the document-scoped metadata when the tunnel carrying it goes away.
     */
    fun forgetDocument() {
        // The group belongs to the same dead tunnel as the document. A stale one would let the
        // watchdog keep choosing from servers the next core has never been told about.
        _switchable.value = emptySet()
        _geoInForce.value = null
        _ipv6.value = null
        _dns.value = null
        _providerInForce.value = null
    }

    @Deprecated("probe-in removed", ReplaceWith("forgetDocument()"))
    fun forgetProbe() = forgetDocument()

    /** The provider profile the running document was built with; null for none, or no document. */
    private val _providerInForce = MutableStateFlow<ProviderProfile?>(null)

    /** What a document built for [node] right now would carry from its provider. */
    private fun providerFor(node: ProxyNode): ProviderProfile? {
        val current = settings.value
        // Direct mode leaves the provider out of the document entirely (see the factory), so two
        // servers with different profiles build the same document there.
        if (!current.providerRouting || current.routingMode == RoutingMode.Direct) return null
        return providerProfile(node)
    }

    /**
     * Whether moving the running tunnel onto [node] needs a new document rather than a pointer swap.
     *
     * A swap keeps the document, and the provider's rules and resolvers are in the document, not in
     * the server. Swapped onto a server whose provider wrote different ones, the tunnel would keep
     * routing by the old server's: a failover from one of Quattro's ordinary servers onto a torrent
     * server would go on sending every torrent around the server that exists to carry them, and
     * the reverse would push torrents through a server whose provider asked for them to be kept off
     * it. Rebuilding costs the open connections; it happens only when the rules really differ,
     * which on that subscription is a few switches in a hundred.
     */
    fun rulesChangeFor(node: ProxyNode): Boolean = providerFor(node) != _providerInForce.value

    fun useDnsFallback(active: Boolean) {
        _dnsFallback.value = active
    }

    /**
     * Ids of every server written into the running core's selector group.
     *
     * Recorded because deriving the same list twice does not reliably produce the same answer —
     * see [FailoverGroup.preferSwitchable] for how the two drifted apart and what it cost. This is
     * what the core was actually handed, so it is the list worth trusting.
     */
    val switchable: StateFlow<Set<String>> = _switchable.asStateFlow()

    /** Null when the configuration could not be built; the reason is already in the log. */
    fun build(node: ProxyNode): XrayConfigFactory.Document? {
        // Asked before the document is built rather than after, because the answer changes what may
        // go into it. Xray resolves every `geoip:`/`geosite:` reference while parsing and refuses
        // the whole configuration when one is missing — so on a phone that has not fetched the
        // databases yet, a document naming them is not a degraded tunnel, it is no tunnel.
        val geoAvailable = geoAvailable()
        if (!geoAvailable) logs.warn(R.string.log_geo_missing)

        val group = switchableGroup(node)

        // Decided here, per document, rather than read from the setting by the factory: the setting
        // says what the user wants, and whether the servers in this document can deliver it is a
        // separate question with its own answer. Switching it off for this document only is what
        // keeps a server without IPv6 from breaking every application that prefers it.
        val members = XrayConfigFactory.members(group, node)
        val activeIds = node.dialed().mapTo(mutableSetOf()) { it.id }
        val wanted = settings.value
        val answersIpv6 = wanted.enableIpv6 &&
            ipv6Allowed(members.filter { it.id in activeIds }, members)
        val effective = if (wanted.enableIpv6 && !answersIpv6) wanted.copy(enableIpv6 = false) else wanted
        // The server the tunnel starts on decides, for the whole document. Moving onto a server
        // whose provider wrote different rules is then not a pointer swap — see [rulesChangeFor].
        val provider = providerFor(node)
        // Read once, so the record below describes the document this call built even if the
        // watchdog changes the flag while the build is running.
        val dnsFallback = _dnsFallback.value
        val (selectedForBuild, groupForBuild) = if (effective.resolveServerAddress) {
            resolveNodesForBuild(node, group, effective.resolveDohUrl, resolveNode)
        } else {
            node to group
        }

        return runCatching {
            XrayConfigFactory.build(
                nodes = groupForBuild,
                selected = selectedForBuild,
                settings = effective,
                dnsOverride = selectedDns(),
                geoAvailable = geoAvailable,
                provider = provider,
                geoKnown = geoKnown,
                dnsFallback = dnsFallback,
            )
        }.onSuccess { document ->
            // Said on every connection that uses them, because a provider's rule is the likeliest
            // explanation for a site going somewhere the user's own settings would not send it.
            if (document.providerRules > 0 || document.providerDns) {
                logs.info(
                    if (document.providerDns) R.string.log_provider_routing_dns else R.string.log_provider_routing,
                    document.providerRules,
                )
            }
            if (document.providerRulesDropped > 0) {
                logs.warn(R.string.log_provider_rules_dropped, document.providerRulesDropped)
            }
            // Said once per connection rather than swallowed: Xray removed the "do not verify the
            // certificate" switch outright, so a server that relied on it will fail its handshake
            // and the journal has to be able to say why.
            document.verificationForced.forEach { name ->
                logs.warn(R.string.log_tls_verification_forced, name)
            }
            // Only what the core is about to be given, and only once the document it goes into
            // exists. A group published for a configuration that was never built would send the
            // watchdog at servers no core holds.
            _switchable.value = document.nodeTags.mapTo(mutableSetOf()) { tag ->
                tag.removePrefix(XrayConfigFactory.nodeTag(""))
            }
            _geoInForce.value = geoAvailable
            _ipv6.value = Ipv6InForce(answers = answersIpv6, members = members)
            _dns.value = DnsInForce(
                resolver = document.resolver,
                provider = document.providerDns,
                fallback = dnsFallback,
                mode = effective.routingMode,
            )
            _providerInForce.value = provider
        }.getOrElse { error ->
            logs.error(R.string.log_config_failed, error.message.orEmpty())
            null
        }
    }
}

/**
 * Resolves [node] and every unique server in [group] once via [resolveNode].
 *
 * When failover is enabled (`group.size > 1`), resolving off the main thread runs the switchable
 * group's DoH lookups concurrently instead of paying `N × timeout` sequentially when the cache is
 * cold.
 */
internal fun resolveNodesForBuild(
    node: ProxyNode,
    group: List<ProxyNode>,
    dohUrl: String,
    resolveNode: ((ProxyNode, String) -> ProxyNode)? = null,
): Pair<ProxyNode, List<ProxyNode>> {
    if (resolveNode == null) {
        val combined = ArrayList<ProxyNode>(group.size + 1).apply {
            add(node)
            addAll(group)
        }
        val resolved = ServerAddressResolver.resolveNodesBlocking(combined, dohUrl)
        return resolved.first() to resolved.drop(1)
    }

    val unique = LinkedHashMap<ProxyNode, ProxyNode>(group.size + 1)
    unique[node] = node
    group.forEach { unique.putIfAbsent(it, it) }

    val onMainThread = runCatching {
        Looper.myLooper() == Looper.getMainLooper()
    }.getOrDefault(false)

    val resolvedByOriginal: Map<ProxyNode, ProxyNode> =
        if (unique.size <= 1 || onMainThread) {
            unique.keys.associateWith { resolveNode(it, dohUrl) }
        } else {
            val originals = unique.keys.toList()
            val resolved = runBlocking(Dispatchers.IO) {
                originals.map { candidate ->
                    async { resolveNode(candidate, dohUrl) }
                }.awaitAll()
            }
            originals.zip(resolved).toMap()
        }

    val selectedResolved = resolvedByOriginal[node] ?: node
    val groupResolved = group.map { resolvedByOriginal[it] ?: it }
    return selectedResolved to groupResolved
}
