package com.mydrop.vpn.core.xray

import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.CustomRules
import com.mydrop.vpn.core.model.FragmentMode
import com.mydrop.vpn.core.model.FragmentOptions
import com.mydrop.vpn.core.model.FragmentScope
import com.mydrop.vpn.core.model.LogLevel
import com.mydrop.vpn.core.model.ProbeEndpoint
import com.mydrop.vpn.core.model.ProviderProfile
import com.mydrop.vpn.core.model.ProviderRule
import com.mydrop.vpn.core.model.ProviderTarget
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.dialed
import com.mydrop.vpn.core.model.identified
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.RoutingMode
import com.mydrop.vpn.core.model.TlsOptions
import com.mydrop.vpn.core.model.TransportOptions
import com.mydrop.vpn.core.net.isNumericAddress
import com.mydrop.vpn.core.parse.ProviderProfileParser
import java.net.InetAddress
import java.util.Base64
import com.mydrop.vpn.core.net.splitHostPort
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Turns the user's servers into a document Xray-core will accept.
 *
 * The counterpart to `SingBoxConfigFactory`, and deliberately not a translation of it. The two
 * cores disagree about more than field names, and the differences that matter are the ones that do
 * not fail loudly:
 *
 *  - **The tunnel is not described here.** sing-box is told its addresses, routes and per-app rules
 *    and asks the platform to open a matching interface. Xray is handed a descriptor and asks
 *    nothing, so addresses, routes, DNS servers and split tunnelling all move to
 *    `VpnService.Builder` on the Kotlin side, and the only thing left in this document is the MTU.
 *
 *  - **`autoOutboundsInterface` is never set,** and that is load-bearing rather than an omission.
 *    Setting it makes the TUN inbound register a second dialer controller which binds every socket
 *    with `SO_BINDTODEVICE` (`proxy/tun/handler.go`) — a call that needs `CAP_NET_RAW`, which an
 *    unprivileged Android app does not have. Left empty the whole block is skipped, and outbound
 *    sockets are protected by the controller the binding installs instead, which is what
 *    `VpnService.protect` is for.
 *
 *  - **`encryption` is mandatory on every VLESS user** (`infra/conf/vless.go`). sing-box has no
 *    such field at all, so a document ported field-for-field is rejected outright.
 *
 *  - **Every field belongs to its protocol.** Xray parses each outbound with unknown fields
 *    disallowed, so one field the protocol does not declare refuses the *whole document* rather
 *    than the one outbound. Nothing here is therefore emitted above the `when` that decides the
 *    protocol. The sing-box factory next door does the opposite — it writes `server` and
 *    `server_port` before it knows what it is building — and a `direct` node there stops that core
 *    from starting at all, which is where this rule was paid for.
 *
 * Anything the core cannot speak is refused rather than quietly degraded — see [unsupported].
 * That rule was learned the expensive way too: a transport dropped instead of refused produced
 * servers that connected, showed a plausible latency and carried nothing.
 */
object XrayConfigFactory {

    /**
     * The balancer every routing rule names, and the per-node outbound prefix it selects by.
     *
     * Both are spelled out identically in `core-xray/yumi.go` (`BalancerTag`, `NodeTagPrefix`).
     * The binding matches candidates with `strings.HasPrefix`
     * (`app/proxyman/outbound/outbound.go:177`) and reads the byte counters off the same prefix, so
     * a disagreement between the two files is silent in both directions: no candidates and no
     * counters, with nothing saying why.
     */
    const val BALANCER_TAG = "proxy"
    private const val NODE_TAG_PREFIX = "proxy-"

    const val DIRECT_TAG = "direct"
    const val BLOCK_TAG = "block"
    const val DNS_TAG = "dns-out"
    const val DNS_IN_TAG = "dns-in"
    const val TUN_TAG = "tun-in"
    const val FRAGMENT_TAG = "fragment"

    /** The outbound tag for a node. Stable, because the node id is. */
    fun nodeTag(nodeId: String): String = NODE_TAG_PREFIX + nodeId

    private val json = Json { prettyPrint = true }
    private val compactJson = Json
    private val directOnlyDialerProxyTags = setOf(DIRECT_TAG)

    /**
     * A built configuration and the things the caller cannot read back out of the JSON.
     *
     * [pinnedTag] goes straight to `yumi.Start`, which points the balancer at it before returning:
     * an unpinned balancer chooses for itself, and a core pinned a moment after starting routes
     * whatever it dispatched in between through a server nobody chose.
     */
    data class Document(
        val json: String,
        val pinnedTag: String,
        /** Every node in the document, in the order it appears. What the balancer may move onto. */
        val nodeTags: List<String>,
        /**
         * Names of nodes whose "do not verify the certificate" was dropped on the floor.
         *
         * Xray removed `allowInsecure` in v26.7.28 and the replacement it names is
         * `pinnedPeerCertSha256` / `verifyPeerCertByName` (`infra/conf/transport_security.go:361`)
         * — a pin on one specific certificate, which this app does not have and cannot obtain from
         * a share link. So the flag cannot be honoured, and a node carrying it will fail its
         * handshake if the certificate really was self-signed. Reported so the journal can say
         * that, rather than leaving the user with a server that stopped working after an update.
         */
        val verificationForced: List<String>,
        /** How many of the provider's rules the document holds; zero when none were applied. */
        val providerRules: Int = 0,
        /** Provider rules left out because the core could not have resolved them; see `carry`. */
        val providerRulesDropped: Int = 0,
        /** Whether the resolvers in the document are the provider's rather than the user's. */
        val providerDns: Boolean = false,
        /**
         * The resolver the core asks first for a name that no resolver in the document was given
         * in its own `domains`. The probe's name is one of those, so this is the resolver the
         * watchdog's DNS check is really testing.
         *
         * The provider's when [providerDns] is true (see [primaryResolver]). The fallback when the
         * document was built with `dnsFallback`. Otherwise the user's choice ([chosenResolver]).
         * Written the way it was configured, not the way the core reads it, because the journal
         * shows it to the user. A document built with `dnsFallback` puts
         * `fallbackResolver(resolver)` in its place, using the value from the same document built
         * without the flag.
         */
        val resolver: String,
    )

    /**
     * Why this node cannot be part of an Xray configuration, or null when it can.
     *
     * Returns the offending feature rather than a sentence, because the sentence is a string
     * resource and this file has no business knowing the user's language.
     *
     * Called at import as well as here. A node refused at import never reaches the list, which is
     * the only honest outcome: the alternative is a row that looks like the others, pings like the
     * others and carries nothing.
     */
    fun unsupported(node: ProxyNode): String? {
        when (node.settings) {
            is ProxySettings.Vless,
            is ProxySettings.Vmess,
            is ProxySettings.Trojan,
            is ProxySettings.Shadowsocks,
            is ProxySettings.Hysteria2,
            is ProxySettings.WireGuard,
            is ProxySettings.Http,
            is ProxySettings.Socks,
            ProxySettings.Direct,
            -> Unit
            // Present in sing-box, absent from Xray v26.7.28. Checked against the core's own
            // outbound registry (`infra/conf/xray.go`) rather than from memory: `tuic` and
            // `anytls` do not appear anywhere in the tree, and there is no `proxy/ssh`.
            else -> return node.protocol.label
        }
        // Shadowsocks plugins — obfs, v2ray-plugin and the rest — have no client-side
        // implementation in Xray at all, and the difference is not cosmetic: a server expecting an
        // obfuscated stream and a client speaking plain Shadowsocks do not talk. Emitting the node
        // without its plugin would produce exactly the kind of server that dials, measures well and
        // carries nothing, so it is refused instead.
        (node.settings as? ProxySettings.Shadowsocks)
            ?.plugin
            ?.takeIf { it.isNotBlank() }
            ?.let { return "Shadowsocks + $it" }

        return when (node.transport) {
            // Both removed from the core outright, with an explicit "removed feature" error
            // (`infra/conf/transport_internet.go`). A node carrying one would take the whole
            // document down with it.
            is TransportOptions.Http -> "HTTP/2"
            TransportOptions.Quic -> "QUIC"
            else -> null
        }
    }

    /**
     * [node] as far as the core can carry it: a group without the members it cannot, the lone
     * member of a group that had only one it could, and null when nothing is left to dial.
     *
     * Asked at import in place of [unsupported], which reads a group as its first member and would
     * refuse a whole group for one member it cannot carry — or keep one whose first member it can,
     * with the rest waiting to sink the document the moment the group is selected.
     */
    fun carriable(node: ProxyNode): ProxyNode? {
        val group = node.group ?: return node.takeIf { unsupported(it) == null }
        val members = group.members.filter { unsupported(it) == null }
        return when {
            members.isEmpty() -> null
            members.size == group.members.size -> node
            members.size == 1 -> members.single().copy(name = node.name)
            else -> members.first().copy(
                name = node.name,
                sourceUri = null,
                group = group.copy(members = members),
            ).identified()
        }
    }

    fun usesFragment(node: ProxyNode, settings: AppSettings): Boolean =
        effectiveFragment(node, settings) != null

    /**
     * Minimal outbounds-only Xray document for ephemeral latency probes via `Yumi.startProbe`.
     * Omits `log`, `stats`, `policy`, `dns`, `inbounds`, and `routing` so probe runs never touch
     * the running tunnel's logger, stats, or TUN setup while preserving `salamander`, `REALITY`,
     * `uTLS`, `fragment`, and transport settings.
     */
    fun buildProbeConfig(nodes: List<ProxyNode>, settings: AppSettings): String {
        val seenIds = HashSet<String>(nodes.size * 2)
        val usable = ArrayList<ProxyNode>(nodes.size)
        for (node in nodes) {
            if (unsupported(node) == null && seenIds.add(node.id)) {
                usable.add(node)
            }
        }
        val (resolvedFragments, fragmentTags) = resolveFragments(usable, settings)
        val allowedDialerProxyTags = if (fragmentTags.isEmpty()) {
            directOnlyDialerProxyTags
        } else {
            fragmentTags.values.toSet() + DIRECT_TAG
        }

        val config = buildJsonObject {
            putJsonArray("outbounds") {
                usable.forEachIndexed { index, node ->
                    val dialerProxyTag = resolvedFragments[index]?.let(fragmentTags::get)
                    add(buildOutbound(node, settings, dialerProxyTag, allowedDialerProxyTags))
                }
                fragmentTags.forEach { (opts, tag) ->
                    add(buildFragmentOutbound(tag, opts))
                }
                addJsonObject {
                    put("tag", DIRECT_TAG)
                    put("protocol", "freedom")
                    putJsonObject("settings") { put("domainStrategy", "AsIs") }
                }
            }
        }
        // Compact JSON avoids 2-3x whitespace inflation across JNI and Go unmarshaling for 500-node sweeps.
        return compactJson.encodeToString(JsonObject.serializer(), config)
    }

    /**
     * @param nodes every server the balancer may move onto without the core being rebuilt. The
     *   caller decides what belongs here — the failover group, the mobile list — and anything
     *   [unsupported] rejects is skipped rather than allowed to sink the document.
     * @param selected the server the tunnel starts on. Must be supported; without that there is
     *   nothing to build.
     * @param geoAvailable whether `geoip.dat` and `geosite.dat` are on disk. False keeps every
     *   `geoip:`/`geosite:` reference out of the document, because Xray resolves them while parsing
     *   and one it cannot resolve rejects the whole configuration rather than the single rule
     *   (`common/geodata/geodat_loader.go`). A tunnel that routes everything through the proxy
     *   beats one that will not start.
     * @param provider the routing and DNS [selected]'s provider wrote for it, when the user has
     *   asked for those to be applied. Its rules go ahead of the user's own and its resolvers
     *   replace the user's; see [providerRules]. Ignored in [RoutingMode.Direct], which means no
     *   proxy at all — a provider's "this site through the server" has nowhere to go there.
     * @param geoKnown whether a `geosite:`/`geoip:` reference names a category the databases on
     *   disk actually hold. Asked only of the provider's rules: this file's own references are to
     *   categories every published database has, and the provider's are to whatever its own client
     *   ships with. One the core cannot find rejects the whole configuration, as above.
     * @param dnsFallback builds the document with [fallbackResolver] in place of the resolver it
     *   would otherwise start on ([Document.resolver]), for when the watchdog has found that one
     *   dead. It wins over everything else that names a resolver — the DNS screen's choice and
     *   [provider]'s resolvers alike — because it is only ever set after the resolver in force
     *   stopped answering, and handing the core any of them again is the outage it exists to end.
     *   The provider's rules stay; only its DNS goes.
     */
    @Suppress("DEPRECATION", "UNUSED_PARAMETER")
    fun build(
        nodes: List<ProxyNode>,
        selected: ProxyNode,
        settings: AppSettings,
        probe: ProbeEndpoint? = null,
        dnsOverride: String? = null,
        geoAvailable: Boolean = true,
        provider: ProviderProfile? = null,
        geoKnown: (String) -> Boolean = { true },
        dnsFallback: Boolean = false,
    ): Document {
        unsupported(selected)?.let {
            throw IllegalArgumentException("Xray cannot carry $it, which ${selected.name} needs")
        }

        val usable = usable(nodes, selected)
        val dialed = members(nodes, selected)
        val applied = provider?.takeIf { settings.routingMode != RoutingMode.Direct }
        val offered = applied?.let { carry(it, geoAvailable, geoKnown) }
        // The fallback replaces the resolver this document would otherwise start on: the
        // provider's if it sent any, the user's choice if not. The watchdog found that resolver
        // dead and named it in the alert, and it built the replacement it announced from that same
        // name. Computing the replacement from the user's resolver while the provider's was in
        // force would bring back the same host after a provider's 1.1.1.1 went dead.
        val primary = offered?.dnsServers?.let(::primaryResolver)
            ?: chosenResolver(settings, dnsOverride)
        // Override first, fallback second, both in the field the routing mode queries.
        val resolved = settings.withDnsOverride(dnsOverride).withDnsFallback(dnsFallback, primary)
        // The provider's resolvers have to go too, or the flag does nothing whenever a provider
        // sent some: buildDns hands the core the provider's list and never reads the settings the
        // fallback went into. The provider's rules stay.
        val carried = if (dnsFallback) offered?.withoutDns() else offered

        return Document(
            json = json.encodeToString(
                JsonObject.serializer(),
                buildConfig(dialed, resolved, geoAvailable, geoKnown, carried),
            ),
            pinnedTag = nodeTag(selected.dialed().first().id),
            // The servers, not their members: this is what the tunnel can be moved onto, and a
            // group is moved onto as one (XrayTunnelController.selectOutbound).
            nodeTags = usable.map { nodeTag(it.id) },
            verificationForced = dialed
                .filter { node ->
                    val tls = node.tls
                    // A node that pins its certificate is not one that asked to skip the check —
                    // it asked to check against a specific certificate, which this core does.
                    tls != null && tls.enabled && tls.insecure && tls.reality == null &&
                        tls.pinnedCertSha256.isBlank() && tls.verifyPeerCertByName.isBlank()
                }
                .map { it.name },
            providerRules = carried?.rules?.size ?: 0,
            providerRulesDropped = (applied?.rules?.size ?: 0) - (carried?.rules?.size ?: 0),
            providerDns = carried?.dnsServers?.isNotEmpty() == true,
            resolver = carried?.dnsServers?.let(::primaryResolver) ?: chosenResolver(resolved),
        )
    }

    /** A provider profile reduced to what this core, with these databases, will accept. */
    private class CarriedProvider(
        val rules: List<JsonObject>,
        val dnsServers: List<JsonElement>,
        val queryStrategy: String?,
    ) {
        /** The same rules with none of the resolvers; null when the resolvers were all there was. */
        fun withoutDns(): CarriedProvider? =
            if (rules.isEmpty()) null else CarriedProvider(rules, emptyList(), null)
    }

    /**
     * The address of the resolver the core asks first, out of a provider's [servers], for a name
     * that none of their `domains` match. Null when [servers] is empty.
     *
     * Xray asks for such a name every server in order except those marked `skipFallback`, and asks
     * the first server only if every one of them is marked that way (`sortClients` in
     * `app/dns/dns.go`). It moves to the next server when one fails, so the probe fails only when
     * all of them fail. Naming the first is still honest: every lookup starts with it, and it
     * failed along with the rest.
     */
    private fun primaryResolver(servers: List<JsonElement>): String? =
        (servers.firstOrNull { !skipsFallback(it) } ?: servers.firstOrNull())?.let(::resolverAddress)

    private fun skipsFallback(server: JsonElement): Boolean =
        ((server as? JsonObject)?.get("skipFallback") as? JsonPrimitive)?.booleanOrNull == true

    /** A `dns.servers` entry's address, written either bare or as the object form's `address`. */
    private fun resolverAddress(server: JsonElement): String? = when (server) {
        is JsonPrimitive -> server.takeIf { it.isString }?.content
        is JsonObject -> (server["address"] as? JsonPrimitive)?.content
        else -> null
    }

    /**
     * The provider's rules and resolvers as this document will hold them, or null when nothing in
     * them survives.
     *
     * Narrowed, never widened. A list entry this core cannot resolve is removed from its rule, and
     * a rule left with an empty list is removed whole — an empty `domain` is not "no condition",
     * it is a condition nothing meets, and Xray refuses it outright. The same goes for a resolver
     * whose `domains` lose every entry: kept, it would answer for every name instead of the few it
     * was given.
     */
    private fun carry(
        provider: ProviderProfile,
        geoAvailable: Boolean,
        geoKnown: (String) -> Boolean,
    ): CarriedProvider? {
        val keeps = { entry: String -> keepsEntry(entry, geoAvailable, geoKnown) }
        val rules = provider.rules.mapNotNull { rule -> providerRule(rule, keeps) }
        val servers = provider.dns?.servers.orEmpty().mapNotNull { server -> providerResolver(server, keeps) }
        if (rules.isEmpty() && servers.isEmpty()) return null
        return CarriedProvider(rules, servers, provider.dns?.queryStrategy)
    }

    /**
     * Whether one entry of a provider's list can be carried. Geo references need the databases, and
     * the category to be in them; `ext:` names a file of the provider's own that is not on this
     * phone and never will be.
     */
    private fun keepsEntry(entry: String, geoAvailable: Boolean, geoKnown: (String) -> Boolean): Boolean {
        val lower = entry.trim().lowercase()
        return when {
            lower.startsWith("ext:") -> false
            lower.startsWith("geosite:") || lower.startsWith("geoip:") -> geoAvailable && geoKnown(entry.trim())
            else -> true
        }
    }

    /** The conditions a list can hold geo references in. */
    private val LIST_CONDITIONS = setOf("domain", "ip", "source", "sourceIP")

    private fun providerRule(rule: ProviderRule, keeps: (String) -> Boolean): JsonObject? {
        if (ProviderProfileParser.isCatchAllMatch(rule.match)) return null
        val conditions = LinkedHashMap<String, JsonElement>()
        for ((key, value) in rule.match) {
            if (key !in LIST_CONDITIONS) {
                conditions[key] = value
                continue
            }
            val kept = entriesOf(value)?.filter(keeps) ?: return null
            if (kept.isEmpty()) return null
            conditions[key] = JsonArray(kept.map { JsonPrimitive(it) })
        }
        return buildJsonObject {
            put("type", "field")
            conditions.forEach { (key, value) -> put(key, value) }
            when (rule.target) {
                ProviderTarget.Proxy -> put("balancerTag", BALANCER_TAG)
                ProviderTarget.Direct -> put("outboundTag", DIRECT_TAG)
                ProviderTarget.Block -> put("outboundTag", BLOCK_TAG)
            }
        }
    }

    private fun providerResolver(server: JsonElement, keeps: (String) -> Boolean): JsonElement? {
        if (server !is JsonObject) return server
        val narrowed = LinkedHashMap<String, JsonElement>(server)
        for (key in listOf("domains", "expectIPs")) {
            val value = server[key] ?: continue
            val kept = entriesOf(value)?.filter(keeps) ?: return null
            if (kept.isEmpty()) return null
            narrowed[key] = JsonArray(kept.map { JsonPrimitive(it) })
        }
        return JsonObject(narrowed)
    }

    /** A condition's entries, written either as a list or as a single string; null for anything else. */
    private fun entriesOf(value: JsonElement): List<String>? = when (value) {
        is JsonArray -> value.map { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        }
        is JsonPrimitive -> if (value.isString) listOf(value.content) else null
        else -> null
    }

    /**
     * Every outbound [build] writes for these servers, [selected]'s own first.
     *
     * What the core is given: a group is every one of its members, each under a tag of its own,
     * and the tunnel starts on the provider's first choice. Which member carries it after that is
     * the watchdog's to decide, by measuring them (see GroupSelector).
     *
     * Public because deciding what may go into the document means reasoning about exactly this
     * list — see `Ipv6Policy` — and a second derivation of it is a second chance to disagree.
     */
    fun members(nodes: List<ProxyNode>, selected: ProxyNode): List<ProxyNode> =
        usable(nodes, selected).flatMap { it.dialed() }.filter { unsupported(it) == null }

    /**
     * The selected node first, and the rest behind it. Order matters twice: the first outbound is
     * the core's default for anything no rule matched, and while the catch-all rule below means
     * that should never happen, "should never happen" is a poor thing to have pointing at an
     * arbitrary server.
     */
    private fun usable(nodes: List<ProxyNode>, selected: ProxyNode): List<ProxyNode> = buildList {
        add(selected)
        addAll(nodes.filter { it.id != selected.id && unsupported(it) == null })
    }

    /** See the sing-box factory for why the override lands on whichever server actually answers. */
    private fun AppSettings.withDnsOverride(override: String?): AppSettings = when {
        override.isNullOrBlank() -> this
        routingMode == RoutingMode.Direct -> copy(directDns = override)
        else -> copy(remoteDns = override)
    }

    /**
     * The fallback for [primary], in the same field the override went into and for the same
     * reason. [primary] is not always this field's value: a provider's resolver is replaced here
     * too, once its own list has been taken out of the document.
     */
    private fun AppSettings.withDnsFallback(active: Boolean, primary: String): AppSettings =
        if (active) withDnsOverride(fallbackResolver(primary)) else this

    /**
     * The resolver the user chose for this tunnel: [dnsOverride] — the DNS screen's choice — when
     * there is one, otherwise the settings field the routing mode queries.
     *
     * This is what [Document.resolver] holds while no provider's resolvers are in force, and so
     * the resolver the watchdog names when it declares the user's one dead. [build] works it out
     * here once rather than in two places: computed twice, the two answers could disagree (a
     * blank profile URL means "no override" here), and the user would be told one resolver while
     * the core queried another.
     */
    fun chosenResolver(settings: AppSettings, dnsOverride: String? = null): String =
        settings.withDnsOverride(dnsOverride).let {
            if (it.routingMode == RoutingMode.Direct) it.directDns else it.remoteDns
        }

    private fun buildConfig(
        nodes: List<ProxyNode>,
        settings: AppSettings,
        geoAvailable: Boolean,
        geoKnown: (String) -> Boolean,
        provider: CarriedProvider?,
    ): JsonObject = buildJsonObject {
        putJsonObject("log") { put("loglevel", settings.logLevel.toXrayLevel()) }

        // Byte counters, which the core keeps only when asked. Without both of these the outbound
        // handler registers nothing and the speed shown on the connect screen stays at zero with
        // nothing to explain why.
        putJsonObject("stats") { }
        putJsonObject("policy") {
            // The one timeout the core gets wrong for a phone, spelled out because leaving it out
            // means accepting it.
            //
            // Xray's default for level 0 is a five-minute idle timeout
            // (`features/policy/policy.go`: `ConnectionIdle: 300`), and on this path it is applied
            // twice over — once by the tun stack, which builds its `StackOptions.IdleTimeout` from
            // it (`proxy/tun/handler.go:127`), and again by every outbound's
            // `CancelAfterInactivity`. Five minutes is a reasonable guess for a browser tab and the
            // wrong one for the sockets that matter most here, because the sockets that matter most
            // here are supposed to be silent: a push connection carries nothing between messages,
            // Firebase's heartbeat runs on the order of half an hour, and Android defers even that
            // into a Doze maintenance window.
            //
            // The reap itself is clean — `proxy/tun/handler.go:160` closes the connection, so the
            // phone is told. The cost is what being told sets in motion: Play services schedules a
            // reconnect, and in Doze that alarm waits for a maintenance window. A journal caught
            // the shape of it. The connection to `mtalk.google.com` opened at 17:04:11 and carried
            // nothing afterwards; the phone was idle from 17:06:41; the replacement connection was
            // accepted at 17:30:46, within a second of Doze ending. Twenty-six minutes with no
            // notifications, while the watchdog's own probes kept pulling 204s through the same
            // tunnel and correctly called it healthy.
            //
            // So this is a mitigation and not a proof: what is established is that the core would
            // have reaped that flow around 17:09, and that nothing else in the tunnel was wrong.
            // What is not established — the journal cannot show it — is that a message was sent
            // during those minutes and lost. Confirming that needs a paired test, one message id,
            // VPN on and off, screen on and dozing.
            //
            // Half an hour clears Firebase's heartbeat with room to spare. The trade is memory: an
            // idle flow held for thirty minutes instead of five is a map entry and a goroutine
            // kept six times as long, and a phone whose apps are suspended without closing their
            // sockets will hold more of them. Worth watching if the service starts being killed.
            putJsonObject("levels") {
                putJsonObject("0") {
                    put("connIdle", CONN_IDLE_SECONDS)
                    // The other two halves of the same story, and the ones that actually bite.
                    //
                    // Xray defaults both to one second (`features/policy/policy.go:132-133`), and
                    // they are not idle timeouts — they are what the idle timeout is *replaced*
                    // with the moment one direction of a connection finishes. `postRequest` in the
                    // VLESS outbound ends with `defer timer.SetTimeout(DownlinkOnly)`, so a
                    // connection whose uplink copy returns has one second of life left unless
                    // something arrives.
                    //
                    // Measured on a phone, against the socket this matters most for. Through the
                    // tunnel the push connection to `mtalk.google.com` lived two and a half
                    // minutes, died, was rebuilt, and walked through four different Google servers
                    // in twenty minutes — seven connections where there should have been one. With
                    // the tunnel off, one connection held the whole seventeen-minute window without
                    // a break. The same three-minute cadence shows against ten different servers
                    // across three days of journal, so it is not one proxy misbehaving.
                    //
                    // Thirty seconds is long enough that a connection waiting on a slow answer is
                    // not shot for it, and short enough that a genuinely half-closed connection
                    // does not linger. Zero would be the obvious way to say "no limit" and is the
                    // opposite: `ActivityTimer.SetTimeout` treats zero as "expire now".
                    put("uplinkOnly", HALF_CLOSED_SECONDS)
                    put("downlinkOnly", HALF_CLOSED_SECONDS)
                }
            }
            putJsonObject("system") {
                put("statsOutboundUplink", true)
                put("statsOutboundDownlink", true)
            }
        }

        put("dns", buildDns(settings, provider))

        putJsonArray("inbounds") {
            add(buildTunInbound(settings))
        }

        val (resolvedFragments, fragmentTags) = resolveFragments(nodes, settings)
        val allowedDialerProxyTags = fragmentTags.values.toSet() + DIRECT_TAG

        putJsonArray("outbounds") {
            nodes.forEachIndexed { index, node ->
                val dialerProxyTag = resolvedFragments[index]?.let(fragmentTags::get)
                add(buildOutbound(node, settings, dialerProxyTag, allowedDialerProxyTags))
            }
            addJsonObject {
                put("tag", DIRECT_TAG)
                put("protocol", "freedom")
                putJsonObject("settings") { put("domainStrategy", "UseIP") }
            }
            addJsonObject {
                put("tag", BLOCK_TAG)
                put("protocol", "blackhole")
            }
            addJsonObject {
                put("tag", DNS_TAG)
                put("protocol", "dns")
            }
            fragmentTags.forEach { (opts, tag) ->
                add(buildFragmentOutbound(tag, opts))
            }
        }

        put("routing", buildRouting(settings, geoAvailable, geoKnown, provider))
    }

    // ------------------------------------------------------------------ Inbounds

    /**
     * Everything that described the interface has moved to the Kotlin side; what is left is the one
     * number the core cannot derive from a descriptor it was simply handed.
     *
     * The descriptor itself is not in this document either. Xray reads it from the environment
     * variable `xray.tun.fd` while the inbound is being constructed
     * (`proxy/tun/tun_android.go:27`), which the binding sets before the config is parsed.
     */
    private fun buildTunInbound(settings: AppSettings): JsonObject = buildJsonObject {
        put("tag", TUN_TAG)
        put("protocol", "tun")
        putJsonObject("settings") {
            // Present only to stop the core going looking for a free one. An empty name sends
            // `TunConfig.Build` into `GetAvailableTunName`, which enumerates interfaces through
            // netlink — and Android has refused apps that since 11, so the whole configuration is
            // rejected with "permission denied" before anything else is even looked at.
            //
            // The value itself does nothing here. The interface already exists: it was created by
            // `VpnService.Builder` and handed over as a descriptor, and `AndroidTun` never consults
            // this field. It matters only on the platforms where the core creates the device.
            put("name", "tun0")
            put("mtu", settings.mtu)
            // Deliberately absent: autoOutboundsInterface. See the class comment — leaving it empty
            // is what keeps the core off SO_BINDTODEVICE and on VpnService.protect.
        }
        putJsonObject("sniffing") {
            put("enabled", true)
            // Without a sniffed domain the routing rules below can only match addresses, and every
            // `geosite:` rule silently stops applying to anything that arrives as an IP.
            putJsonArray("destOverride") {
                add("http")
                add("tls")
                add("quic")
            }
            // Sniff in order to route, but leave the destination alone. Rewriting it to the sniffed
            // name breaks connections to any host whose certificate does not match the name it was
            // dialled by, which is most of what sits behind a CDN.
            put("routeOnly", true)
        }
    }

    // ------------------------------------------------------------------ Outbounds

    /**
     * Every host here is `node.server`, never `node.address`.
     *
     * `ProxyNode.address` is a display string — `"$server:$port"` — and Xray's `Address` accepts
     * any string as a domain name. So `"example.com:443"` in an `address` field is a configuration
     * the core loads without complaint and then cannot resolve: the outbound exists, the tunnel
     * comes up, and nothing crosses it. The check for this is in `XrayConfigFactoryTest`.
     */
    private fun buildOutbound(
        node: ProxyNode,
        settings: AppSettings,
        dialerProxyTag: String?,
        allowedDialerProxyTags: Set<String>,
    ): JsonObject = buildJsonObject {
        put("tag", nodeTag(node.id))
        put("protocol", node.settings.xrayProtocol())
        put("settings", node.settings.xraySettings(node))
        buildStream(node, settings, dialerProxyTag, allowedDialerProxyTags)?.let { put("streamSettings", it) }
    }

    /**
     * Emits a `freedom` outbound with TCP/TLS fragmentation for `dialerProxy`.
     *
     * `domainStrategy` MUST stay `"AsIs"`: using `"UseIP"` routes domain-addressed proxy server
     * lookups through Xray's own DNS (`dns-in -> balancerTag: "proxy"`), deadlocking the tunnel.
     */
    private fun buildFragmentOutbound(tag: String, options: FragmentOptions): JsonObject = buildJsonObject {
        put("tag", tag)
        put("protocol", "freedom")
        putJsonObject("settings") {
            put("domainStrategy", "AsIs")
            putJsonObject("fragment") {
                put("packets", options.packets)
                put("length", options.length)
                put("interval", options.interval)
                if (options.maxSplit.isNotBlank()) put("maxSplit", options.maxSplit)
            }
        }
    }

    private fun resolveFragments(
        nodes: List<ProxyNode>,
        settings: AppSettings,
    ): Pair<List<FragmentOptions?>, LinkedHashMap<FragmentOptions, String>> {
        val resolvedFragments = nodes.map { effectiveFragment(it, settings) }
        val fragmentTags = LinkedHashMap<FragmentOptions, String>()
        resolvedFragments.filterNotNull().forEach { opts ->
            if (opts !in fragmentTags) {
                val tag = if (fragmentTags.isEmpty()) FRAGMENT_TAG else "$FRAGMENT_TAG-${fragmentTags.size + 1}"
                fragmentTags[opts] = tag
            }
        }
        return resolvedFragments to fragmentTags
    }

    private fun effectiveFragment(node: ProxyNode, settings: AppSettings): FragmentOptions? {
        if (!supportsFragment(node)) return null
        if (settings.fragmentMode != FragmentMode.Off) {
            val eligible = when {
                settings.fragmentScope == FragmentScope.TlsOnly ->
                    node.tls?.enabled == true && node.tls.reality == null
                // `tlshello` splits only TLS ClientHello (record byte 0x16); plaintext TCP/SOCKS5
                // gets zero DPI benefit even under AllTcp while still adding dialerProxy overhead.
                settings.fragmentMode == FragmentMode.TlsHello -> node.tls?.enabled == true
                settings.fragmentScope == FragmentScope.TlsAndReality -> node.tls?.enabled == true
                else -> true
            }
            if (!eligible) return null
            val packets = settings.fragmentMode.packets ?: return null
            val length = AppSettings.normalizeRange(
                settings.fragmentLength,
                AppSettings.MIN_FRAGMENT_LENGTH,
                AppSettings.MAX_FRAGMENT_LENGTH,
            ) ?: AppSettings.DEFAULT_FRAGMENT_LENGTH
            val interval = AppSettings.normalizeRange(
                settings.fragmentInterval,
                AppSettings.MIN_FRAGMENT_INTERVAL,
                AppSettings.MAX_FRAGMENT_INTERVAL,
            ) ?: AppSettings.DEFAULT_FRAGMENT_INTERVAL
            val maxSplit = AppSettings.normalizeRange(
                settings.fragmentMaxChunks,
                AppSettings.MIN_FRAGMENT_MAX_CHUNKS,
                AppSettings.MAX_FRAGMENT_MAX_CHUNKS,
            ).orEmpty()
            return FragmentOptions(
                packets = packets,
                length = length,
                interval = interval,
                maxSplit = maxSplit,
            )
        }
        return sanitizeProviderFragment(node.fragment)
    }

    private fun supportsFragment(node: ProxyNode): Boolean {
        if (node.settings is ProxySettings.WireGuard) return false
        if (node.settings is ProxySettings.Hysteria2) return false
        if (node.settings is ProxySettings.Direct) return false
        val isHttp3Xhttp = node.transport is TransportOptions.Xhttp &&
            node.tls?.alpn?.singleOrNull()?.equals("h3", ignoreCase = true) == true
        return !isHttp3Xhttp
    }

    private fun sanitizeProviderFragment(raw: FragmentOptions?): FragmentOptions? {
        raw ?: return null
        val packetsRaw = raw.packets.trim()
        if (!AppSettings.isValidFragmentPackets(packetsRaw)) return null
        val packets = if (packetsRaw.equals("tlshello", ignoreCase = true)) "tlshello" else packetsRaw
        val length = AppSettings.normalizeRange(
            raw.length,
            AppSettings.MIN_FRAGMENT_LENGTH,
            AppSettings.MAX_FRAGMENT_LENGTH,
        ) ?: return null
        val interval = AppSettings.normalizeRange(
            raw.interval,
            AppSettings.MIN_FRAGMENT_INTERVAL,
            AppSettings.MAX_FRAGMENT_INTERVAL,
        ) ?: return null
        val maxSplit = if (raw.maxSplit.isBlank()) {
            ""
        } else {
            AppSettings.normalizeRange(
                raw.maxSplit,
                AppSettings.MIN_FRAGMENT_MAX_CHUNKS,
                AppSettings.MAX_FRAGMENT_MAX_CHUNKS,
            ).orEmpty()
        }
        return FragmentOptions(packets = packets, length = length, interval = interval, maxSplit = maxSplit)
    }

    private fun ProxySettings.xrayProtocol(): String = when (this) {
        is ProxySettings.Vless -> "vless"
        is ProxySettings.Vmess -> "vmess"
        is ProxySettings.Trojan -> "trojan"
        is ProxySettings.Shadowsocks -> "shadowsocks"
        is ProxySettings.Hysteria2 -> "hysteria"
        is ProxySettings.WireGuard -> "wireguard"
        is ProxySettings.Http -> "http"
        is ProxySettings.Socks -> "socks"
        is ProxySettings.Direct -> "freedom"
        // Unreachable: [unsupported] is consulted before anything gets this far, and the branch
        // exists so a new settings type cannot be added without the compiler pointing here.
        else -> throw IllegalArgumentException(
            "Xray has no outbound for " + protocol.name.lowercase(),
        )
    }

    private fun ProxySettings.xraySettings(node: ProxyNode): JsonObject = when (this) {
        is ProxySettings.Vless -> buildJsonObject {
            putJsonArray("vnext") {
                addJsonObject {
                    put("address", node.server)
                    put("port", node.port)
                    putJsonArray("users") {
                        addJsonObject {
                            put("id", uuid)
                            if (flow.isNotBlank()) put("flow", flow)
                            // Mandatory, and the one field with no sing-box counterpart at all.
                            put("encryption", safeVlessEncryption(encryption))
                        }
                    }
                }
            }
        }

        is ProxySettings.Vmess -> buildJsonObject {
            putJsonArray("vnext") {
                addJsonObject {
                    put("address", node.server)
                    put("port", node.port)
                    putJsonArray("users") {
                        addJsonObject {
                            put("id", uuid)
                            put("security", security)
                            if (alterId != 0) put("alterId", alterId)
                        }
                    }
                }
            }
        }

        is ProxySettings.Trojan -> buildJsonObject {
            putJsonArray("servers") {
                addJsonObject {
                    put("address", node.server)
                    put("port", node.port)
                    put("password", password)
                }
            }
        }

        is ProxySettings.Shadowsocks -> buildJsonObject {
            putJsonArray("servers") {
                addJsonObject {
                    put("address", node.server)
                    put("port", node.port)
                    put("method", method)
                    put("password", password)
                }
            }
        }

        // Hysteria2 is split across two objects in Xray where sing-box has one, and the split is
        // not where it looks: the credential does NOT live here. The client-side settings are
        // exactly version, address and port (`infra/conf/hysteria.go`) — `users` belongs to the
        // server config, and putting the password there produces an outbound that dials, completes
        // nothing, and reports no configuration error at all. The password goes into
        // `streamSettings.hysteriaSettings.auth`; see [buildStream].
        is ProxySettings.Hysteria2 -> buildJsonObject {
            put("version", 2)
            put("address", node.server)
            put("port", node.port)
        }

        // Works here, and does not on the sing-box side of this app at all: that factory still
        // emits the pre-1.11 shape with `peer_public_key`, a field the pinned core dropped when
        // WireGuard became an `endpoint` rather than an outbound. In Xray it stayed an outbound, so
        // porting the app is also what fixes it.
        is ProxySettings.WireGuard -> buildJsonObject {
            put("secretKey", privateKey)
            if (localAddresses.isNotEmpty()) {
                putJsonArray("address") { localAddresses.forEach { add(it) } }
            }
            if (mtu > 0) put("mtu", mtu)
            // Cloudflare WARP hands out three bytes that have to be echoed back; anything else
            // leaves this empty and the field out.
            if (reserved.isNotEmpty()) {
                putJsonArray("reserved") { reserved.forEach { add(it) } }
            }
            putJsonArray("peers") {
                addJsonObject {
                    put("publicKey", peerPublicKey)
                    if (preSharedKey.isNotBlank()) put("preSharedKey", preSharedKey)
                    put("endpoint", endpointOf(node))
                    // Everything, because this is a full-tunnel client and the routing decision is
                    // made by the rules above rather than by the peer's allowed range.
                    putJsonArray("allowedIPs") {
                        add("0.0.0.0/0")
                        add("::/0")
                    }
                }
            }
        }

        is ProxySettings.Http -> buildJsonObject {
            putJsonArray("servers") {
                addJsonObject {
                    put("address", node.server)
                    put("port", node.port)
                    if (username.isNotBlank()) {
                        putJsonArray("users") {
                            addJsonObject {
                                put("user", username)
                                put("pass", password)
                            }
                        }
                    }
                }
            }
        }

        is ProxySettings.Socks -> buildJsonObject {
            putJsonArray("servers") {
                addJsonObject {
                    put("address", node.server)
                    put("port", node.port)
                    if (username.isNotBlank()) {
                        putJsonArray("users") {
                            addJsonObject {
                                put("user", username)
                                put("pass", password)
                            }
                        }
                    }
                }
            }
        }

        ProxySettings.Direct -> buildJsonObject { }

        else -> throw IllegalArgumentException(
            "Xray has no settings for " + protocol.name.lowercase(),
        )
    }

    /**
     * WireGuard is the one protocol that wants host and port in one string.
     *
     * Bracketed when the host is an IPv6 literal, because the core cannot tell the address's own
     * colons from the separator otherwise — and the failure is a peer that never comes up rather
     * than a parse error that says so.
     */
    private fun endpointOf(node: ProxyNode): String {
        val bare = splitHostPort(node.server)?.host ?: node.server
        return if (bare.contains(':')) "[$bare]:${node.port}" else "$bare:${node.port}"
    }

    // ------------------------------------------------------------------ Stream

    private fun buildStream(
        node: ProxyNode,
        settings: AppSettings,
        dialerProxyTag: String?,
        allowedDialerProxyTags: Set<String>,
    ): JsonObject? {
        // WireGuard carries its own crypto and has no stream layer at all; giving it one is exactly
        // the unknown-field mistake the class comment is about.
        if (node.settings is ProxySettings.WireGuard) return null

        val network = node.xrayNetwork()
        val tls = node.tls
        val hysteria = node.settings as? ProxySettings.Hysteria2
        val secured = tls != null && tls.enabled
        if (network == null && !secured && hysteria == null && dialerProxyTag == null) return null

        return buildJsonObject {
            network?.let { put("network", it) }
            when {
                // Hysteria2 runs on QUIC and there is no unencrypted form of it. The dialer reads
                // the TLS config out of the stream settings and fails the connection outright with
                // "tls config is nil" when `security` says anything else
                // (`transport/internet/hysteria/dialer.go`), so a link that named no TLS gets it
                // anyway rather than producing a node that cannot dial.
                hysteria != null -> {
                    put("security", "tls")
                    put("tlsSettings", buildTls(tls, node, settings, isHysteria = true))
                }
                tls == null || !tls.enabled -> put("security", "none")
                tls.reality != null -> {
                    put("security", "reality")
                    put("realitySettings", buildReality(tls, node, settings))
                }
                else -> {
                    put("security", "tls")
                    put("tlsSettings", buildTls(tls, node, settings, isHysteria = false))
                }
            }
            node.transport?.let { transport ->
                transportSettings(transport, allowedDialerProxyTags)?.let {
                    put(transport.xraySettingsKey(), it)
                }
            }
            if (hysteria != null) {
                putJsonObject("hysteriaSettings") {
                    put("version", 2)
                    // The credential, and the only place the core looks for it.
                    put("auth", hysteria.password)
                }
                buildFinalMask(hysteria)?.let { put("finalmask", it) }
            }
            if (dialerProxyTag != null) {
                putJsonObject("sockopt") {
                    put("dialerProxy", dialerProxyTag)
                }
            }
        }
    }

    /**
     * The obfuscator and the congestion controller, which Xray keeps outside the protocol.
     *
     * In a share link and in sing-box, Salamander is a field on the Hysteria2 outbound. Xray has no
     * `obfs` field anywhere: obfuscation is a general packet-masking layer wrapping the raw
     * `net.PacketConn` before QUIC sees it, and Salamander is one of the maskers registered in it
     * (`infra/conf/transport_finalmask.go`). Emitting it as `obfs` would be silently ignored, and
     * the client would speak plain QUIC at a server expecting masked packets — a node that connects
     * and carries nothing.
     *
     * Bandwidth lives here too. The obvious `up`/`down` inside `hysteriaSettings` are read, warned
     * about and discarded; the values the core actually uses are `brutalUp` and `brutalDown`, and
     * they are strings with a unit rather than numbers.
     */
    private fun buildFinalMask(hysteria: ProxySettings.Hysteria2): JsonObject? {
        val obfuscated = hysteria.obfsType.equals("salamander", ignoreCase = true) &&
            hysteria.obfsPassword.isNotBlank()
        val shaped = hysteria.upMbps > 0 || hysteria.downMbps > 0
        if (!obfuscated && !shaped) return null

        return buildJsonObject {
            if (obfuscated) {
                putJsonArray("udp") {
                    addJsonObject {
                        put("type", "salamander")
                        putJsonObject("settings") { put("password", hysteria.obfsPassword) }
                    }
                }
            }
            if (shaped) {
                putJsonObject("quicParams") {
                    // Brutal is the point of declaring a bandwidth at all: it paces to the stated
                    // rate instead of discovering one. Naming a rate and leaving the controller on
                    // its default would make the numbers decorative.
                    put("congestion", "brutal")
                    if (hysteria.upMbps > 0) put("brutalUp", "${hysteria.upMbps}mbps")
                    if (hysteria.downMbps > 0) put("brutalDown", "${hysteria.downMbps}mbps")
                }
            }
        }
    }

    /**
     * The `network` value, or null when the node rides plain TCP and the field can be left out.
     *
     * Hysteria2 is a transport here as well as a protocol, which is the shape Xray chose rather
     * than a quirk of this code.
     */
    private fun ProxyNode.xrayNetwork(): String? = when (settings) {
        is ProxySettings.Hysteria2 -> "hysteria"
        else -> when (val t = transport) {
            null -> null
            is TransportOptions.WebSocket -> "ws"
            is TransportOptions.Grpc -> "grpc"
            is TransportOptions.HttpUpgrade -> "httpupgrade"
            is TransportOptions.Xhttp -> "xhttp"
            // Refused by [unsupported] long before this; the branches exist so the compiler keeps
            // this exhaustive as the model grows.
            is TransportOptions.Http ->
                throw IllegalArgumentException("Xray removed the http/h2 transport")
            TransportOptions.Quic ->
                throw IllegalArgumentException("Xray removed the quic transport")
            else -> throw IllegalArgumentException("unknown transport " + t.label)
        }
    }

    private fun TransportOptions.xraySettingsKey(): String = when (this) {
        is TransportOptions.WebSocket -> "wsSettings"
        is TransportOptions.Grpc -> "grpcSettings"
        is TransportOptions.HttpUpgrade -> "httpupgradeSettings"
        is TransportOptions.Xhttp -> "xhttpSettings"
        else -> throw IllegalArgumentException("no transport settings for " + label)
    }

    private fun transportSettings(
        transport: TransportOptions,
        allowedDialerProxyTags: Set<String> = setOf(DIRECT_TAG),
    ): JsonObject? = when (transport) {
        is TransportOptions.WebSocket -> buildJsonObject {
            put("path", transport.path)
            transport.headers["Host"]?.let { put("host", it) }
            if (transport.headers.isNotEmpty()) {
                putJsonObject("headers") {
                    transport.headers.forEach { (name, value) -> put(name, value) }
                }
            }
        }

        is TransportOptions.Grpc -> buildJsonObject {
            // Note the two spellings, which are the core's and not a slip here: `serviceName` is
            // camelCase and `permit_without_stream` is snake_case in the same struct
            // (`infra/conf/transport_method.go:578-586`). Writing either the other way round is
            // accepted silently and then ignored.
            put("serviceName", transport.serviceName)
            if (transport.permitWithoutStream) put("permit_without_stream", true)
            if (transport.multiMode) put("multiMode", true)
            if (transport.authority.isNotBlank()) put("authority", transport.authority)
        }

        is TransportOptions.HttpUpgrade -> buildJsonObject {
            put("path", transport.path)
            if (transport.host.isNotBlank()) put("host", transport.host)
            if (transport.headers.isNotEmpty()) {
                putJsonObject("headers") {
                    transport.headers.forEach { (name, value) -> put(name, value) }
                }
            }
        }

        is TransportOptions.Xhttp -> buildJsonObject {
            val headerHost = transport.headers.entries
                .firstOrNull { it.key.equals("host", ignoreCase = true) }
                ?.value
                ?.takeIf { it.isNotBlank() }
            val effectiveHost = transport.host.takeIf { it.isNotBlank() } ?: headerHost
            val nonHostHeaders = transport.headers.filterKeys { !it.equals("host", ignoreCase = true) }
            val effectiveMode = normalizeXhttpMode(transport.mode)

            put("path", transport.path)
            if (effectiveHost != null) put("host", effectiveHost)
            // Left out when the link did not name one (or named an unknown/auto mode): the core
            // picks between packet-up, stream-up and stream-one itself, and guessing here would
            // override a server that knows better.
            if (effectiveMode != "auto") put("mode", effectiveMode)
            if (nonHostHeaders.isNotEmpty()) {
                putJsonObject("headers") {
                    nonHostHeaders.forEach { (name, value) -> put(name, value) }
                }
            }
            val parsedExtra = transport.extraJson?.takeIf { it.isNotBlank() }?.let { raw ->
                runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            }?.let {
                sanitizeXhttpExtra(
                    extra = it,
                    effectiveMode = effectiveMode,
                    outerHeaders = nonHostHeaders,
                    allowedDialerProxyTags = allowedDialerProxyTags,
                    downloadDepth = 0,
                )
            }
            if (parsedExtra != null && parsedExtra.isNotEmpty()) {
                put("extra", parsedExtra)
            }
        }

        else -> null
    }

    /**
     * @param tls null when the link named no TLS at all, which Hysteria2 still requires.
     *
     * `allowInsecure` is deliberately absent and cannot be brought back: v26.7.28 answers it with a
     * hard `PrintRemovedFeatureError` (`infra/conf/transport_security.go:361`), so emitting it for
     * one node stops the core from starting for all of them. See [Document.verificationForced] for
     * what happens to a node that asked for it.
     */
    private fun buildTls(
        tls: TlsOptions?,
        node: ProxyNode,
        settings: AppSettings,
        isHysteria: Boolean,
    ): JsonObject = buildJsonObject {
        put("serverName", tls?.serverName?.takeIf { it.isNotBlank() } ?: node.server)
        if (tls != null && tls.alpn.isNotEmpty()) {
            putJsonArray("alpn") { tls.alpn.forEach { add(it) } }
        }
        val overrideFp = if (!isHysteria) settings.tlsFingerprint.xrayValue else null
        val fp = overrideFp ?: tls?.fingerprint?.takeIf { it.isNotBlank() }
        fp?.let { put("fingerprint", safeFingerprint(it)) }
        // The pin, which is what makes a self-signed certificate usable at all now that
        // `allowInsecure` is gone. Emitted verbatim: the core accepts the OpenSSL spelling with
        // colons and checks the length itself, so normalising here could only break a value it
        // would have accepted.
        tls?.pinnedCertSha256?.takeIf { it.isNotBlank() }?.let { put("pinnedPeerCertSha256", it) }
        tls?.verifyPeerCertByName?.takeIf { it.isNotBlank() }?.let { put("verifyPeerCertByName", it) }
        val ech = tls?.echConfigList?.takeIf { it.isNotBlank() }
            ?: tls?.ech?.takeIf { it.enabled }?.config?.firstOrNull()?.takeIf { it.isNotBlank() }
        ech?.let { put("echConfigList", it) }
    }

    private fun buildReality(tls: TlsOptions, node: ProxyNode, settings: AppSettings): JsonObject = buildJsonObject {
        val reality = requireNotNull(tls.reality)
        put("serverName", tls.serverName?.takeIf { it.isNotBlank() } ?: node.server)
        put("publicKey", reality.publicKey)
        if (reality.shortId.isNotBlank()) put("shortId", reality.shortId)
        val spiderX = safeSpiderX(reality.spiderX)
        if (spiderX.isNotEmpty()) put("spiderX", spiderX)
        normalizedMldsa65Verify(reality.mldsa65Verify)?.let { put("mldsa65Verify", it) }
        // REALITY without a fingerprint presents Go's own ClientHello, which is precisely the
        // signature the whole exercise exists to avoid.
        put("fingerprint", safeFingerprint(settings.tlsFingerprint.xrayValue ?: tls.fingerprint))
    }

    internal fun safeSpiderX(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith('/')) trimmed else "/$trimmed"
    }

    /**
     * Validates VLESS `encryption` (`"none"` or `mlkem768x25519plus.*` per `infra/conf/vless.go`),
     * falling back to `"none"` so one invalid share link cannot sink the whole configuration.
     */
    internal fun safeVlessEncryption(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.equals("none", ignoreCase = true)) return "none"
        val parts = trimmed.split('.')
        if (parts.size < 4 || parts[0] != "mlkem768x25519plus") return "none"
        if (parts[1] !in setOf("native", "xorpub", "random")) return "none"
        if (parts[2] !in setOf("1rtt", "0rtt")) return "none"
        var hasKey = false
        for (segment in parts.drop(3)) {
            if (segment.length < 20) continue
            if ('=' in segment || '+' in segment || '/' in segment) return "none"
            val decoded = runCatching { Base64.getUrlDecoder().decode(segment) }.getOrNull() ?: return "none"
            if (decoded.size != 32 && decoded.size != 1184) return "none"
            hasKey = true
        }
        return if (hasKey) trimmed else "none"
    }

    private fun normalizedMldsa65Verify(raw: String): String? {
        val trimmed = raw.trim().trimEnd('=')
        if (trimmed.isEmpty()) return null
        if (!trimmed.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '-' || it == '_' }) {
            return null
        }
        val urlSafe = trimmed.replace('+', '-').replace('/', '_')
        val decoded = runCatching { Base64.getUrlDecoder().decode(urlSafe) }.getOrNull() ?: return null
        return if (decoded.size == 1952) urlSafe else null
    }

    private val VALID_XHTTP_MODES = setOf("auto", "packet-up", "stream-up", "stream-one")
    private val VALID_XHTTP_PADDING_PLACEMENTS = setOf("cookie", "header", "query", "queryInHeader")
    private val VALID_XHTTP_PADDING_METHODS = setOf("repeat-x", "tokenish")
    private val VALID_XHTTP_META_PLACEMENTS = setOf("path", "cookie", "header", "query")
    private val VALID_XHTTP_UPLINK_PLACEMENTS_ANY_MODE = setOf("auto", "body")
    private val VALID_XHTTP_UPLINK_PLACEMENTS_PACKET_UP = setOf("auto", "body", "cookie", "header")

    private const val MIN_XHTTP_SESSION_ID_ROOM = 1L shl 31 // 2 << 30 in SplitHTTPConfig.Build()
    private const val MAX_XHTTP_SESSION_ID_LENGTH = 1024
    private const val MAX_XHTTP_DOWNLOAD_DEPTH = 2

    /** Mirrors `splithttp.PredefinedTable` in Xray-core (`transport/internet/splithttp/config.go`). */
    private val XHTTP_PREDEFINED_SESSION_TABLES = mapOf(
        "ALPHABET" to "ABCDEFGHIJKLMNOPQRSTUVWXYZ",
        "Alphabet" to "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz",
        "BASE36" to "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ",
        "Base62" to "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz",
        "HEX" to "0123456789ABCDEF",
        "alphabet" to "abcdefghijklmnopqrstuvwxyz",
        "base36" to "0123456789abcdefghijklmnopqrstuvwxyz",
        "hex" to "0123456789abcdef",
        "number" to "0123456789",
    )

    private val VALID_STREAM_NETWORKS = setOf(
        "raw", "tcp", "xhttp", "splithttp", "kcp", "mkcp", "grpc", "ws", "websocket", "httpupgrade", "hysteria",
    )
    private val REALITY_COMPATIBLE_NETWORKS = setOf("raw", "tcp", "xhttp", "splithttp", "grpc")

    private fun normalizeXhttpMode(raw: String?): String {
        val candidate = raw?.trim()?.lowercase().orEmpty()
        return if (candidate in VALID_XHTTP_MODES) candidate else "auto"
    }

    private fun JsonElement.asJsonStringOrNull(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonElement.asJsonBooleanOrNull(): Boolean? =
        (this as? JsonPrimitive)?.takeIf { !it.isString && this !is JsonNull }?.booleanOrNull

    private fun parseAsciiInt32(raw: String, allowLeadingPlus: Boolean = true): Int? {
        if (raw.isEmpty()) return null
        val start = when {
            raw[0] == '-' -> 1
            raw[0] == '+' && allowLeadingPlus -> 1
            else -> 0
        }
        if (start >= raw.length) return null
        for (i in start until raw.length) {
            if (raw[i] !in '0'..'9') return null
        }
        return raw.toIntOrNull()
    }

    private fun parseAsciiInt64(raw: String): Long? {
        if (raw.isEmpty()) return null
        val start = if (raw[0] == '-') 1 else 0
        if (start >= raw.length) return null
        for (i in start until raw.length) {
            if (raw[i] !in '0'..'9') return null
        }
        return raw.toLongOrNull()
    }

    private fun JsonElement.asJsonInt32OrNull(): Int? {
        val prim = (this as? JsonPrimitive)?.takeIf { !it.isString && this !is JsonNull } ?: return null
        return parseAsciiInt32(prim.content, allowLeadingPlus = false)
    }

    private fun JsonElement.asJsonInt64OrNull(): Long? {
        val prim = (this as? JsonPrimitive)?.takeIf { !it.isString && this !is JsonNull } ?: return null
        return parseAsciiInt64(prim.content)
    }

    /**
     * Mirrors Xray-core's `Int32Range.UnmarshalJSON` (`infra/conf/common.go:313-377`), returning
     * `(from, to)` with `from <= to`, or null if Xray would fail to unmarshal the value.
     */
    private fun parseXrayInt32Range(element: JsonElement): Pair<Int, Int>? {
        val prim = (element as? JsonPrimitive)?.takeIf { element !is JsonNull } ?: return null
        if (!prim.isString) {
            val v = parseAsciiInt32(prim.content, allowLeadingPlus = false) ?: return null
            return v to v
        }
        val str = prim.content
        if (str.isEmpty()) return 0 to 0
        parseAsciiInt32(str)?.let { return it to it }
        val dashIndex = if (str.startsWith('-')) str.indexOf('-', startIndex = 1) else str.indexOf('-')
        if (dashIndex <= 0 || dashIndex >= str.lastIndex) return null
        val left = parseAsciiInt32(str.substring(0, dashIndex)) ?: return null
        val right = parseAsciiInt32(str.substring(dashIndex + 1)) ?: return null
        return if (left <= right) left to right else right to left
    }

    private fun hasSufficientSessionIdRoom(tableSize: Int, from: Int, to: Int): Boolean {
        if (tableSize < 2 || from <= 0 || to < from) return false
        val base = tableSize.toLong()
        var term = 1L
        for (i in 0 until from) {
            if (term >= (MIN_XHTTP_SESSION_ID_ROOM + base - 1) / base) return true
            term *= base
        }
        var sum = term
        if (sum >= MIN_XHTTP_SESSION_ID_ROOM) return true
        for (k in (from + 1)..to) {
            val remaining = MIN_XHTTP_SESSION_ID_ROOM - sum
            if (term >= (remaining + base - 1) / base) return true
            term *= base
            sum += term
            if (sum >= MIN_XHTTP_SESSION_ID_ROOM) return true
        }
        return sum >= MIN_XHTTP_SESSION_ID_ROOM
    }

    private fun isAsciiHexDigit(ch: Char): Boolean =
        ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

    private fun isValidPinnedPeerCertSha256(raw: String): Boolean {
        for (part in raw.split(',')) {
            val v = part.trim()
            if (v.isEmpty()) continue
            val hex = v.replace(":", "")
            if (hex.length != 64 || !hex.all(::isAsciiHexDigit)) return false
        }
        return true
    }

    private fun isValidRealityShortId(raw: String): Boolean =
        raw.length <= 16 && raw.length % 2 == 0 && raw.all(::isAsciiHexDigit)

    private fun JsonObject.findLastIgnoreCase(canonicalKey: String): JsonElement? {
        var matched: JsonElement? = null
        for ((k, v) in this) {
            if (k.equals(canonicalKey, ignoreCase = true)) {
                matched = v
            }
        }
        return matched
    }

    /**
     * Cleans an `xhttpSettings.extra` object before handing it to Xray.
     *
     * `SplitHTTPConfig.Build()` (`infra/conf/transport_method.go:307-510`) replaces its outer
     * receiver with `extra` while copying only `host`, `path`, and `mode`, and rejects the entire
     * Xray configuration (including every other failover server) on any incompatible or malformed
     * XHTTP field (e.g., `uplinkDataPlacement: "header"` outside `packet-up` mode, `GET` outside
     * `packet-up`, `downloadSettings` in `stream-one`, invalid ranges/enums/types, or conflicting
     * `xmux` limits). Dropping offending fields here keeps one broken subscription entry from
     * breaking tunnel startup.
     */
    private fun sanitizeXhttpExtra(
        extra: JsonObject,
        effectiveMode: String,
        outerHeaders: Map<String, String>,
        allowedDialerProxyTags: Set<String>,
        downloadDepth: Int = 0,
    ): JsonObject {
        val out = sanitizeSplitHttpFields(
            raw = extra,
            effectiveMode = effectiveMode,
            includeIdentity = false,
            allowedDialerProxyTags = allowedDialerProxyTags,
            downloadDepth = downloadDepth,
        )
        // Only copy outer headers into `extra` when `extra` actually survives: if every field in
        // `extra` was dropped, omitting `extra` lets Xray read the outer `headers` directly.
        if (out.isNotEmpty() && "headers" !in out && outerHeaders.isNotEmpty()) {
            out["headers"] = buildJsonObject { outerHeaders.forEach { (k, v) -> put(k, v) } }
        }
        return JsonObject(out)
    }

    private fun sanitizeSplitHttpFields(
        raw: JsonObject,
        effectiveMode: String,
        includeIdentity: Boolean,
        allowedDialerProxyTags: Set<String>,
        downloadDepth: Int,
    ): LinkedHashMap<String, JsonElement> {
        val out = LinkedHashMap<String, JsonElement>()
        // Match keys case-insensitively (last key wins), mirroring Go's encoding/json binding onto
        // SplitHTTPConfig fields so mixed-case keys like `UplinkDataPlacement` cannot bypass checks.
        val byLower = LinkedHashMap<String, JsonElement>()
        for ((key, value) in raw) {
            byLower[key.lowercase()] = value
        }

        val allowedUplinkPlacements = if (effectiveMode == "packet-up") {
            VALID_XHTTP_UPLINK_PLACEMENTS_PACKET_UP
        } else {
            VALID_XHTTP_UPLINK_PLACEMENTS_ANY_MODE
        }
        val rawUplinkPlacement = byLower["uplinkdataplacement"]
        val uplinkPlacementIncompatible = rawUplinkPlacement != null &&
            (rawUplinkPlacement.asJsonStringOrNull() !in allowedUplinkPlacements) &&
            effectiveMode != "packet-up"

        val rawSessionTable = byLower["sessionidtable"]?.asJsonStringOrNull()?.takeIf { it.isNotEmpty() }
        val parsedSessionLength = byLower["sessionidlength"]?.let(::parseXrayInt32Range)
        val keepSessionTable = if (rawSessionTable != null) {
            val resolved = XHTTP_PREDEFINED_SESSION_TABLES[rawSessionTable] ?: rawSessionTable
            resolved.all { it.code < 0x80 } &&
                parsedSessionLength != null &&
                parsedSessionLength.first > 0 &&
                parsedSessionLength.second <= MAX_XHTTP_SESSION_ID_LENGTH &&
                hasSufficientSessionIdRoom(resolved.length, parsedSessionLength.first, parsedSessionLength.second)
        } else {
            false
        }
        val keepSessionLength = parsedSessionLength != null && (rawSessionTable == null || keepSessionTable)

        for ((lowerKey, value) in byLower) {
            when (lowerKey) {
                "host" -> if (includeIdentity) {
                    value.asJsonStringOrNull()?.let { out["host"] = value }
                }
                "path" -> if (includeIdentity) {
                    value.asJsonStringOrNull()?.let { out["path"] = value }
                }
                "mode" -> if (includeIdentity) {
                    if (effectiveMode != "auto") out["mode"] = JsonPrimitive(effectiveMode)
                }
                "extra" -> {
                    // Handled explicitly in sanitizeNestedXhttpSettings; ignored inside `extra`
                    // because SplitHTTPConfig.Build() never recurses into extra.Extra.
                }
                "headers" -> (value as? JsonObject)?.let { hdrs ->
                    val filtered = LinkedHashMap<String, JsonElement>()
                    for ((hk, hv) in hdrs) {
                        if (!hk.equals("host", ignoreCase = true) && hv.asJsonStringOrNull() != null) {
                            filtered[hk] = hv
                        }
                    }
                    if (filtered.isNotEmpty()) out["headers"] = JsonObject(filtered)
                }
                "xpaddingbytes" -> parseXrayInt32Range(value)
                    ?.takeIf { (from, to) -> from > 0 && to > 0 }
                    ?.let { out["xPaddingBytes"] = value }
                "xpaddingobfsmode" -> value.asJsonBooleanOrNull()?.let { out["xPaddingObfsMode"] = value }
                "xpaddingkey" -> value.asJsonStringOrNull()?.let { out["xPaddingKey"] = value }
                "xpaddingheader" -> value.asJsonStringOrNull()?.let { out["xPaddingHeader"] = value }
                "xpaddingplacement" -> value.asJsonStringOrNull()
                    ?.takeIf { it in VALID_XHTTP_PADDING_PLACEMENTS }
                    ?.let { out["xPaddingPlacement"] = value }
                "xpaddingmethod" -> value.asJsonStringOrNull()
                    ?.takeIf { it in VALID_XHTTP_PADDING_METHODS }
                    ?.let { out["xPaddingMethod"] = value }
                "uplinkhttpmethod" -> value.asJsonStringOrNull()
                    ?.trim()
                    ?.takeIf { method ->
                        method.isNotEmpty() &&
                            !(method.equals("GET", ignoreCase = true) && effectiveMode != "packet-up")
                    }
                    ?.let { out["uplinkHTTPMethod"] = JsonPrimitive(it) }
                "sessionidplacement" -> value.asJsonStringOrNull()
                    ?.takeIf { it in VALID_XHTTP_META_PLACEMENTS }
                    ?.let { out["sessionIDPlacement"] = value }
                "sessionidkey" -> value.asJsonStringOrNull()?.let { out["sessionIDKey"] = value }
                "sessionidtable" -> if (keepSessionTable) {
                    out["sessionIDTable"] = value
                }
                "sessionidlength" -> if (keepSessionLength) {
                    out["sessionIDLength"] = value
                }
                "seqplacement" -> value.asJsonStringOrNull()
                    ?.takeIf { it in VALID_XHTTP_META_PLACEMENTS }
                    ?.let { out["seqPlacement"] = value }
                "seqkey" -> value.asJsonStringOrNull()?.let { out["seqKey"] = value }
                "uplinkdataplacement" -> value.asJsonStringOrNull()
                    ?.takeIf { it in allowedUplinkPlacements }
                    ?.let { out["uplinkDataPlacement"] = value }
                "uplinkdatakey" -> if (!uplinkPlacementIncompatible) {
                    value.asJsonStringOrNull()?.let { out["uplinkDataKey"] = value }
                }
                "uplinkchunksize" -> if (!uplinkPlacementIncompatible) {
                    parseXrayInt32Range(value)?.let { out["uplinkChunkSize"] = value }
                }
                "nogrpcheader" -> value.asJsonBooleanOrNull()?.let { out["noGRPCHeader"] = value }
                "nosseheader" -> value.asJsonBooleanOrNull()?.let { out["noSSEHeader"] = value }
                "scmaxeachpostbytes" -> parseXrayInt32Range(value)?.let { out["scMaxEachPostBytes"] = value }
                "scminpostsintervalms" -> parseXrayInt32Range(value)?.let { out["scMinPostsIntervalMs"] = value }
                "scmaxbufferedposts" -> value.asJsonInt64OrNull()?.let { out["scMaxBufferedPosts"] = value }
                "scstreamupserversecs" -> parseXrayInt32Range(value)?.let { out["scStreamUpServerSecs"] = value }
                "servermaxheaderbytes" -> value.asJsonInt32OrNull()
                    ?.takeIf { it >= 0 }
                    ?.let { out["serverMaxHeaderBytes"] = value }
                "xmux" -> (value as? JsonObject)?.let { xmuxObj ->
                    val cleaned = sanitizeXhttpXmux(xmuxObj)
                    if (cleaned.isNotEmpty()) out["xmux"] = cleaned
                }
                "downloadsettings" -> if (effectiveMode != "stream-one" && downloadDepth < MAX_XHTTP_DOWNLOAD_DEPTH) {
                    (value as? JsonObject)?.let { ds ->
                        val cleaned = sanitizeXhttpDownloadSettings(ds, allowedDialerProxyTags, downloadDepth + 1)
                        if (cleaned.isNotEmpty()) out["downloadSettings"] = cleaned
                    }
                }
                else -> Unit
            }
        }
        return out
    }

    private fun sanitizeXhttpXmux(xmux: JsonObject): JsonObject {
        val byLower = LinkedHashMap<String, JsonElement>()
        for ((key, value) in xmux) {
            byLower[key.lowercase()] = value
        }
        val maxConnectionsRange = byLower["maxconnections"]?.let(::parseXrayInt32Range)
        val maxConcurrencyRange = byLower["maxconcurrency"]?.let(::parseXrayInt32Range)
        // Xray rejects `maxConnections.To > 0 && maxConcurrency.To > 0`
        // (`infra/conf/transport_method.go:449-451`). Keep maxConnections and drop maxConcurrency.
        val dropMaxConcurrency = maxConnectionsRange != null && maxConnectionsRange.second > 0 &&
            maxConcurrencyRange != null && maxConcurrencyRange.second > 0

        val out = LinkedHashMap<String, JsonElement>()
        for ((lowerKey, value) in byLower) {
            when (lowerKey) {
                "maxconcurrency" -> if (!dropMaxConcurrency && maxConcurrencyRange != null) {
                    out["maxConcurrency"] = value
                }
                "maxconnections" -> if (maxConnectionsRange != null) {
                    out["maxConnections"] = value
                }
                "cmaxreusetimes" -> parseXrayInt32Range(value)?.let { out["cMaxReuseTimes"] = value }
                "hmaxrequesttimes" -> parseXrayInt32Range(value)?.let { out["hMaxRequestTimes"] = value }
                "hmaxreusablesecs" -> parseXrayInt32Range(value)?.let { out["hMaxReusableSecs"] = value }
                "hkeepaliveperiod" -> value.asJsonInt64OrNull()?.let { out["hKeepAlivePeriod"] = value }
                else -> Unit
            }
        }
        return JsonObject(out)
    }

    private fun sanitizeXhttpDownloadSettings(
        stream: JsonObject,
        allowedDialerProxyTags: Set<String>,
        downloadDepth: Int = 1,
    ): JsonObject {
        if (downloadDepth > MAX_XHTTP_DOWNLOAD_DEPTH) return buildJsonObject {}
        val byLower = LinkedHashMap<String, JsonElement>()
        for ((key, value) in stream) {
            byLower[key.lowercase()] = value
        }

        val declaredNetworkElem = byLower["method"] ?: byLower["network"]
        val effectiveNetwork = if (declaredNetworkElem != null) {
            val net = declaredNetworkElem.asJsonStringOrNull()?.lowercase() ?: return buildJsonObject {}
            if (net !in VALID_STREAM_NETWORKS) return buildJsonObject {}
            net
        } else {
            "tcp"
        }

        val declaredSecurityElem = byLower["security"]
        val effectiveSecurity = if (declaredSecurityElem != null) {
            val sec = declaredSecurityElem.asJsonStringOrNull()?.lowercase() ?: return buildJsonObject {}
            if (sec !in setOf("", "none", "tls", "reality")) return buildJsonObject {}
            sec
        } else {
            ""
        }
        if (effectiveSecurity == "reality" && effectiveNetwork !in REALITY_COMPATIBLE_NETWORKS) {
            return buildJsonObject {}
        }

        val out = LinkedHashMap<String, JsonElement>()
        for ((lowerKey, value) in byLower) {
            when (lowerKey) {
                "address" -> value.asJsonStringOrNull()?.let { out["address"] = value }
                "port" -> value.asJsonInt32OrNull()
                    ?.takeIf { it in 0..65535 }
                    ?.let { out["port"] = value }
                "method" -> value.asJsonStringOrNull()
                    ?.takeIf { it.lowercase() in VALID_STREAM_NETWORKS }
                    ?.let { out["method"] = value }
                "network" -> value.asJsonStringOrNull()
                    ?.takeIf { it.lowercase() in VALID_STREAM_NETWORKS }
                    ?.let { out["network"] = value }
                "security" -> value.asJsonStringOrNull()?.let { out["security"] = value }
                "tlssettings" -> (value as? JsonObject)?.let { tlsObj ->
                    out["tlsSettings"] = sanitizeDownloadTlsSettings(tlsObj, allowedDialerProxyTags)
                }
                "realitysettings" -> (value as? JsonObject)?.let { relObj ->
                    sanitizeDownloadRealitySettings(relObj)?.let { out["realitySettings"] = it }
                }
                "sockopt" -> (value as? JsonObject)?.let { sock ->
                    val cleaned = sanitizeDownloadSockopt(sock, allowedDialerProxyTags)
                    if (cleaned.isNotEmpty()) out["sockopt"] = cleaned
                }
                "xhttpsettings" -> (value as? JsonObject)?.let { xh ->
                    out["xhttpSettings"] = sanitizeNestedXhttpSettings(xh, allowedDialerProxyTags, downloadDepth)
                }
                "splithttpsettings" -> (value as? JsonObject)?.let { xh ->
                    out["splithttpSettings"] = sanitizeNestedXhttpSettings(xh, allowedDialerProxyTags, downloadDepth)
                }
                "wssettings" -> (value as? JsonObject)?.let { ws ->
                    out["wsSettings"] = sanitizeDownloadWebSocketOrUpgrade(ws, allowHostHeader = true)
                }
                "httpupgradesettings" -> (value as? JsonObject)?.let { hu ->
                    out["httpupgradeSettings"] = sanitizeDownloadWebSocketOrUpgrade(hu, allowHostHeader = false)
                }
                "grpcsettings" -> (value as? JsonObject)?.let { out["grpcSettings"] = it }
                "rawsettings" -> (value as? JsonObject)?.let { out["rawSettings"] = it }
                "tcpsettings" -> (value as? JsonObject)?.let { out["tcpSettings"] = it }
                "kcpsettings" -> (value as? JsonObject)?.let { kcp ->
                    val cleaned = JsonObject(
                        kcp.filterKeys { !it.equals("header", ignoreCase = true) && !it.equals("seed", ignoreCase = true) },
                    )
                    out["kcpSettings"] = cleaned
                }
                "hysteriasettings" -> (value as? JsonObject)?.let { out["hysteriaSettings"] = it }
                "finalmask" -> (value as? JsonObject)?.let { out["finalmask"] = it }
                else -> Unit
            }
        }
        if (effectiveSecurity == "reality" && "realitySettings" !in out) {
            return buildJsonObject {}
        }
        return JsonObject(out)
    }

    private fun sanitizeDownloadTlsSettings(
        tlsObj: JsonObject,
        allowedDialerProxyTags: Set<String>,
    ): JsonObject {
        val byLower = LinkedHashMap<String, JsonElement>()
        for ((k, v) in tlsObj) {
            byLower[k.lowercase()] = v
        }
        val cleaned = LinkedHashMap<String, JsonElement>()
        for ((lowerKey, tv) in byLower) {
            when (lowerKey) {
                "allowinsecure", "echserverkeys", "masterkeylog" -> Unit
                "fingerprint" -> tv.asJsonStringOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { cleaned["fingerprint"] = JsonPrimitive(safeFingerprint(it)) }
                "alpn" -> sanitizeStringList(tv)?.let { alpn ->
                    val items = when (alpn) {
                        is JsonArray -> alpn.mapNotNull { it.asJsonStringOrNull() }
                        is JsonPrimitive -> alpn.content.split(',')
                        else -> emptyList()
                    }
                    val hasInvalidFromMitm = items.size > 1 &&
                        items.any { it.equals("fromMitm", ignoreCase = true) }
                    if (!hasInvalidFromMitm) cleaned["alpn"] = alpn
                }
                "curvepreferences" -> sanitizeStringList(tv)?.let { cleaned["curvePreferences"] = it }
                "pinnedpeercertsha256" -> tv.asJsonStringOrNull()
                    ?.takeIf(::isValidPinnedPeerCertSha256)
                    ?.let { cleaned["pinnedPeerCertSha256"] = tv }
                "servername" -> tv.asJsonStringOrNull()?.let { cleaned["serverName"] = tv }
                "minversion" -> tv.asJsonStringOrNull()?.let { cleaned["minVersion"] = tv }
                "maxversion" -> tv.asJsonStringOrNull()?.let { cleaned["maxVersion"] = tv }
                "ciphersuites" -> tv.asJsonStringOrNull()?.let { cleaned["cipherSuites"] = tv }
                "verifypeercertbyname" -> tv.asJsonStringOrNull()?.let { cleaned["verifyPeerCertByName"] = tv }
                "echconfiglist" -> tv.asJsonStringOrNull()?.let { cleaned["echConfigList"] = tv }
                "enablesessionresumption" -> tv.asJsonBooleanOrNull()?.let { cleaned["enableSessionResumption"] = tv }
                "disablesystemroot" -> tv.asJsonBooleanOrNull()?.let { cleaned["disableSystemRoot"] = tv }
                "rejectunknownsni" -> tv.asJsonBooleanOrNull()?.let { cleaned["rejectUnknownSni"] = tv }
                "echsockopt" -> (tv as? JsonObject)?.let { sock ->
                    val sanitizedSock = sanitizeDownloadSockopt(sock, allowedDialerProxyTags)
                    if (sanitizedSock.isNotEmpty()) cleaned["echSockopt"] = sanitizedSock
                }
                else -> Unit
            }
        }
        return JsonObject(cleaned)
    }

    private fun sanitizeStringList(element: JsonElement): JsonElement? = when (element) {
        is JsonPrimitive -> element.takeIf { it.isString }
        is JsonArray -> if (element.all { it.asJsonStringOrNull() != null }) element else null
        else -> null
    }

    private fun normalizedRealityPublicKey(raw: String): String? {
        val trimmed = raw.trim().trimEnd('=')
        if (trimmed.length != 43) return null
        if (!trimmed.all {
                it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' ||
                    it == '+' || it == '/' || it == '-' || it == '_'
            }
        ) {
            return null
        }
        val urlSafe = trimmed.replace('+', '-').replace('/', '_')
        val decoded = runCatching { Base64.getUrlDecoder().decode(urlSafe) }.getOrNull() ?: return null
        return if (decoded.size == 32) urlSafe else null
    }

    private fun sanitizeDownloadRealitySettings(relObj: JsonObject): JsonObject? {
        val byLower = LinkedHashMap<String, JsonElement>()
        for ((k, v) in relObj) {
            byLower[k.lowercase()] = v
        }
        val rawPassword = byLower["password"]?.asJsonStringOrNull()?.takeIf { it.isNotBlank() }
        val rawPublicKey = byLower["publickey"]?.asJsonStringOrNull()?.takeIf { it.isNotBlank() }
        val usePasswordField = rawPassword != null
        val publicKey = normalizedRealityPublicKey(rawPassword ?: rawPublicKey ?: return null) ?: return null

        val cleaned = LinkedHashMap<String, JsonElement>()
        val fp = byLower["fingerprint"]?.asJsonStringOrNull()
        cleaned["fingerprint"] = JsonPrimitive(safeFingerprint(fp))
        byLower["servername"]?.asJsonStringOrNull()?.let { cleaned["serverName"] = JsonPrimitive(it) }
        if (usePasswordField) {
            cleaned["password"] = JsonPrimitive(publicKey)
        } else {
            cleaned["publicKey"] = JsonPrimitive(publicKey)
        }
        byLower["shortid"]?.asJsonStringOrNull()
            ?.takeIf(::isValidRealityShortId)
            ?.let { cleaned["shortId"] = JsonPrimitive(it) }
        byLower["spiderx"]?.asJsonStringOrNull()?.let { spx ->
            cleaned["spiderX"] = JsonPrimitive(safeSpiderX(spx).ifEmpty { "/" })
        }
        byLower["mldsa65verify"]?.asJsonStringOrNull()
            ?.let(::normalizedMldsa65Verify)
            ?.let { cleaned["mldsa65Verify"] = JsonPrimitive(it) }
        byLower["show"]?.asJsonBooleanOrNull()?.let { cleaned["show"] = JsonPrimitive(it) }
        return JsonObject(cleaned)
    }

    private fun sanitizeDownloadSockopt(
        sock: JsonObject,
        allowedDialerProxyTags: Set<String>,
    ): JsonObject {
        val cleaned = LinkedHashMap<String, JsonElement>()
        for ((sk, sv) in sock) {
            if (sk.equals("dialerProxy", ignoreCase = true)) {
                val dialer = sv.asJsonStringOrNull()
                if (dialer != null && dialer in allowedDialerProxyTags) {
                    cleaned["dialerProxy"] = sv
                }
            } else {
                cleaned[sk] = sv
            }
        }
        return JsonObject(cleaned)
    }

    private fun sanitizeDownloadWebSocketOrUpgrade(
        obj: JsonObject,
        allowHostHeader: Boolean,
    ): JsonObject {
        val byLower = LinkedHashMap<String, JsonElement>()
        for ((k, v) in obj) {
            byLower[k.lowercase()] = v
        }
        val out = LinkedHashMap<String, JsonElement>()
        for ((lowerKey, v) in byLower) {
            when (lowerKey) {
                "host" -> v.asJsonStringOrNull()?.let { out["host"] = v }
                "path" -> v.asJsonStringOrNull()?.let { out["path"] = v }
                "acceptproxyprotocol" -> v.asJsonBooleanOrNull()?.let { out["acceptProxyProtocol"] = v }
                "heartbeatperiod" -> if (allowHostHeader) {
                    v.asJsonInt32OrNull()?.takeIf { it >= 0 }?.let { out["heartbeatPeriod"] = v }
                }
                "headers" -> (v as? JsonObject)?.let { hdrs ->
                    val filtered = LinkedHashMap<String, JsonElement>()
                    for ((hk, hv) in hdrs) {
                        if ((allowHostHeader || !hk.equals("host", ignoreCase = true)) && hv.asJsonStringOrNull() != null) {
                            filtered[hk] = hv
                        }
                    }
                    if (filtered.isNotEmpty()) out["headers"] = JsonObject(filtered)
                }
                else -> Unit
            }
        }
        return JsonObject(out)
    }

    private fun sanitizeNestedXhttpSettings(
        xh: JsonObject,
        allowedDialerProxyTags: Set<String>,
        downloadDepth: Int,
    ): JsonObject {
        val rawMode = xh.findLastIgnoreCase("mode")?.asJsonStringOrNull()
        val effectiveMode = normalizeXhttpMode(rawMode)
        val nestedNonHostHeaders = LinkedHashMap<String, String>()
        (xh.findLastIgnoreCase("headers") as? JsonObject)?.forEach { (k, v) ->
            if (!k.equals("host", ignoreCase = true)) {
                v.asJsonStringOrNull()?.let { nestedNonHostHeaders[k] = it }
            }
        }
        val out = sanitizeSplitHttpFields(
            raw = xh,
            effectiveMode = effectiveMode,
            includeIdentity = true,
            allowedDialerProxyTags = allowedDialerProxyTags,
            downloadDepth = downloadDepth,
        )
        val rawExtra = xh.findLastIgnoreCase("extra") as? JsonObject
        if (rawExtra != null) {
            val cleanedExtra = sanitizeXhttpExtra(
                extra = rawExtra,
                effectiveMode = effectiveMode,
                outerHeaders = nestedNonHostHeaders,
                allowedDialerProxyTags = allowedDialerProxyTags,
                downloadDepth = downloadDepth,
            )
            if (cleanedExtra.isNotEmpty()) {
                out["extra"] = cleanedExtra
            }
        }
        return JsonObject(out)
    }

    /**
     * A fingerprint the core will accept, substituting `chrome` for anything else.
     *
     * Not tidiness — the alternative is no tunnel. An unknown value is a hard error while the
     * document is being parsed (`infra/conf/transport_security.go:184` for REALITY, `:355` for
     * TLS), and a rejected document is the whole configuration, not the one node that carried the
     * odd spelling. A subscription with forty servers and one typo would otherwise refuse to
     * connect at all, and the message would name a field rather than a server.
     *
     * `unsafe` and `hellogolang` are known to the core and still refused here. The first turns the
     * disguise off, and the second *is* the Go ClientHello that REALITY exists to hide; a share
     * link should not be able to ask for either.
     */
    private fun safeFingerprint(requested: String?): String {
        val wanted = requested?.trim()?.lowercase().orEmpty()
        return if (wanted.isNotEmpty() && wanted in KNOWN_FINGERPRINTS) wanted else "chrome"
    }

    /**
     * What `tls.GetFingerprint` answers to, minus the two that are refused above.
     *
     * Read off the core rather than from documentation, because the list grows with every browser
     * release the maintainers add and a stale copy here would reject fingerprints that work.
     */
    private val KNOWN_FINGERPRINTS = setOf(
        "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq",
        "random", "randomized", "randomizednoalpn",
        "hellofirefox_120", "hellofirefox_148", "hellochrome_120", "hellochrome_131",
        "hellochrome_133", "helloios_13", "helloios_14", "helloedge_106", "hellosafari_26_3",
        "hello360_11_0", "helloqq_11_1", "hellorandomized", "hellorandomizedalpn",
        "hellorandomizednoalpn", "hellofirefox_auto", "hellofirefox_55", "hellofirefox_56",
        "hellofirefox_63", "hellofirefox_65", "hellofirefox_99", "hellofirefox_102",
        "hellofirefox_105", "hellochrome_auto", "hellochrome_58", "hellochrome_62",
        "hellochrome_70", "hellochrome_72", "hellochrome_83", "hellochrome_87",
        "hellochrome_96", "hellochrome_100", "hellochrome_102", "hellochrome_106_shuffle",
        "helloios_auto", "helloios_11_1", "helloios_12_1", "helloandroid_11_okhttp",
        "helloedge_85", "helloedge_auto", "hellosafari_16_0", "hellosafari_auto",
        "hello360_auto", "hello360_7_5", "helloqq_auto", "hellochrome_100_psk",
        "hellochrome_112_psk_shuf", "hellochrome_114_padding_psk_shuf", "hellochrome_115_pq",
        "hellochrome_115_pq_psk", "hellochrome_120_pq",
    )

    // ------------------------------------------------------------------ DNS

    /**
     * The resolver as Xray will read it, or null when Xray has no transport for that scheme.
     *
     * Read off `app/dns/nameserver.go:47-88`, which is the only list that matters — the schemes are
     * matched there by name and anything unrecognised falls through to being treated as a plain UDP
     * address, so `tls://1.1.1.1` becomes a *hostname* called "tls://1.1.1.1" and the resolver
     * silently answers nothing.
     *
     * Notably absent: `tls://`. DNS-over-TLS has no implementation in this core at all. Present but
     * only in local form: `quic+local://`, which bypasses routing and therefore cannot be sent
     * through the tunnel.
     */
    internal fun xrayResolver(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val scheme = trimmed.substringBefore("://", missingDelimiterValue = "").lowercase()
        val normalized = when (scheme) {
            // Dispatched through the routing rules, which is what lets [dnsRules] send it through
            // the proxy.
            "" -> trimmed
            "udp" -> trimmed.substringAfter("://").trim()
            "https", "h2c", "tcp" -> trimmed
            "https+local", "h2c+local", "tcp+local" -> trimmed
            // No DoT anywhere in the core, and `quic+local://` bypasses routing and protector rules
            // so it is refused rather than allowed or silently downgraded.
            else -> return null
        }
        if (normalized.isEmpty()) return null
        val host = hostOf(normalized) ?: return null
        if (com.mydrop.vpn.core.net.isForbiddenDnsHost(host)) return null
        return normalized
    }

    private fun JsonArrayBuilder.addDnsServer(resolved: String) {
        if ("://" !in resolved) {
            val parsed = splitHostPort(resolved)
            if (parsed != null && parsed.port != null && !parsed.host.equals("localhost", ignoreCase = true)) {
                addJsonObject {
                    put("address", parsed.host)
                    put("port", parsed.port)
                }
                return
            }
        }
        add(resolved)
    }

    private fun buildDns(settings: AppSettings, provider: CarriedProvider?): JsonObject = buildJsonObject {
        val remote = xrayResolver(settings.remoteDns)
        val direct = xrayResolver(settings.directDns)
        val providers = provider?.dnsServers.orEmpty()

        if (providers.isNotEmpty()) {
            // Race the provider's resolvers in parallel against the user's remote DoH so a silent
            // resolver in a provider template does not stall DNS lookups for full timeouts.
            val includeUserRemote = remote != null &&
                providers.none { resolverAddress(it).equals(remote, ignoreCase = true) }
            putJsonArray("servers") {
                providers.forEach { element ->
                    if (element is JsonPrimitive && element.isString) {
                        addDnsServer(element.content)
                    } else {
                        add(element)
                    }
                }
                if (includeUserRemote) {
                    addDnsServer(remote)
                }
            }
            put("enableParallelQuery", true)
            // Narrowed, never widened. The tunnel may have switched IPv6 off for servers that were
            // not seen to carry it — see `Ipv6Policy` — and a provider's `UseIP` written for its own
            // client cannot know that. Handing applications AAAA answers a server cannot reach is
            // the outage that policy exists to prevent.
            val strategy = provider?.queryStrategy ?: "UseIP"
            put("queryStrategy", if (settings.enableIpv6) strategy else "UseIPv4")
            put("disableCache", false)
            put("tag", DNS_IN_TAG)
            return@buildJsonObject
        }

        putJsonArray("servers") {
            when (settings.routingMode) {
                RoutingMode.Direct -> direct?.let { addDnsServer(it) }
                else -> {
                    remote?.let { addDnsServer(it) }
                    direct?.let { addDnsServer(it) }
                }
            }
            // A document with no resolver at all leaves the core on its own built-in localhost
            // server, which on Android reads an `/etc/resolv.conf` that does not exist — the same
            // dead end the sing-box factory records at length around DEFAULT_DIRECT_DNS. Better a
            // resolver the user did not pick than a resolver that answers nothing.
            if (remote == null && direct == null) add(FALLBACK_DNS)
        }
        // The only place IPv6 reaches the document, and [settings] here is not always the user's:
        // the builder switches it off for servers that were not seen to carry IPv6 — see
        // `Ipv6Policy` for the journal that made that necessary.
        put("queryStrategy", if (settings.enableIpv6) "UseIP" else "UseIPv4")
        put("disableCache", false)
        put("tag", DNS_IN_TAG)
    }

    /**
     * Where DNS goes when the chosen resolver stops answering, and why it is a constant.
     *
     * It has to be numeric, or the fallback would need the very thing that just failed in order to
     * be reached. It has to be somewhere with no relationship to whoever went down. And it has to
     * be the same on every install, because the point of a fallback is that it is already known to
     * work — a second resolver the user picked is a second thing that can be misconfigured.
     *
     * [FALLBACK_REMOTE_DNS_ALT] exists only so that falling back from 1.1.1.1 goes somewhere else.
     */
    const val FALLBACK_REMOTE_DNS = "https://1.1.1.1/dns-query"
    const val FALLBACK_REMOTE_DNS_ALT = "https://8.8.8.8/dns-query"

    /**
     * Names that only the carrier's own resolver can answer, and that must never ride the proxy.
     *
     * `3gppnetwork.org` is the tree the phone's IMS stack looks in to find the network it places
     * calls through — `pcscf.ims.mnc<NN>.mcc<NNN>.3gppnetwork.org` for the call server,
     * `epdg.epc.…` for Wi-Fi calling. The records live inside the operator's network and exist
     * nowhere else, so no public resolver can return them: 1.1.1.1 and 8.8.8.8 both answer
     * NXDOMAIN, honestly and uselessly.
     *
     * A journal shows the phone asking for `pcscf.ims.mnc002.mcc250.3gppnetwork.org` within
     * twenty milliseconds of every single Wi-Fi/cellular handover — which is exactly when the IMS
     * stack re-registers — and being told the name does not exist, four seconds at a time, after a
     * round trip to a proxy in Germany. Sending these to the proxy is wrong twice over: the answer
     * cannot be there, and the question says which operator the phone is on.
     *
     * What this list can and cannot do, precisely — because the obvious use of it does not work.
     *
     * It keeps a *connection* addressed to one of these names off the proxy. It cannot steer the
     * DNS lookup, and a rule that tries to is silently inert: the router matches a domain with
     * `ctx.GetTargetDomain()` (`app/router/condition.go:64`), which for a query leaving the DNS
     * module is the address of the resolver being asked — `1.1.1.1`, not the name being asked
     * about. Xray does offer per-name resolver selection, as `dns.servers[].domains`, and that is
     * where a fix belongs; but selection is only half of it, and the other half is having a
     * resolver that can answer at all. These records live inside the operator's core network, so
     * the only one that can is the resolver of the network underneath the tunnel, which nothing on
     * this side hands to the core yet. Until it does, the calls bug is not fixed by this file.
     */
    private val CARRIER_INTERNAL_DOMAINS = listOf("domain:3gppnetwork.org")

    /**
     * Names the rules mode sends through the proxy even when their address is Russian.
     *
     * `geoip:ru` decides by where an *address* is registered, and some of what is throttled here
     * is served from inside the country. YouTube's video comes from Google Global Cache nodes that
     * Google places in Russian providers' networks: a journal shows
     * `rr1---sn-4g5ednld.googlevideo.com` resolving to 173.194.182.102, which the database files
     * under RU, and the rule taking it `direct` — where the TLS handshake hung until the player
     * gave up, every retry, because every retry was sent to the same node. Even an open road would
     * not have played: the stream's URL is signed for the address the player asked from, which is
     * the proxy's. The node next to it, 173.194.187.170, went through the proxy and played.
     *
     * `domainStrategy` is `IPIfNonMatch`, so a name that matches here is routed on the name and
     * never resolved for the country rules; with sniffing on, that holds for connections the
     * application opened by address too.
     */
    private val PROXIED_DESPITE_RU_ADDRESS = listOf(
        "domain:googlevideo.com",
        "domain:youtube.com",
        "domain:youtu.be",
        "domain:ytimg.com",
        "domain:ggpht.com",
        "domain:youtube-nocookie.com",
        "domain:youtubei.googleapis.com",
    )

    /**
     * The resolver this tunnel advertises to applications, and the one address the core answers
     * for whatever the hijack setting says.
     *
     * Shared with the service rather than spelled twice, because the two have to agree exactly:
     * the service hands this address to `VpnService.Builder.addDnsServer`, and the rule built from
     * it in [buildRouting] is what makes anything answer there. Spelled in two files, a rename in
     * one of them is a phone with a resolver nobody is listening on.
     */
    const val TUN_DNS_V4 = "172.19.0.2"

    /**
     * The addresses the service gives the tunnel's interface, and their prefixes.
     *
     * Arbitrary and private on purpose — nothing routes to them, and they exist so the interface
     * has a family to install a default route for. The same pair the sing-box configuration used,
     * kept so a phone upgrading across the port sees no change.
     *
     * Here rather than in the service for the reason [TUN_DNS_V4] is: [buildRouting] drops whatever
     * is addressed to the subnet they make, and a subnet spelled in two files drifts.
     */
    const val TUN_ADDRESS_V4 = "172.19.0.1"
    const val TUN_PREFIX_V4 = 30
    const val TUN_ADDRESS_V6 = "fdfe:dcba:9876::1"
    const val TUN_PREFIX_V6 = 126

    /**
     * How long a flow may carry nothing before the core closes it, in seconds.
     *
     * Thirty minutes rather than the core's own five. See the `policy` block in [buildConfig] for
     * what the five cost.
     */
    private const val CONN_IDLE_SECONDS = 1800

    /**
     * How long a connection lives after one of its directions has finished, in seconds.
     *
     * The core's own default is one. See the `policy` block in [buildConfig].
     */
    private const val HALF_CLOSED_SECONDS = 30

    /** Used when everything the user chose turned out to be unexpressible; see [buildDns]. */
    private const val FALLBACK_DNS = FALLBACK_REMOTE_DNS

    /** Matches `AppSettings.remoteDns`, and is what [isShippedResolver] compares against. */
    const val DEFAULT_REMOTE_DNS = "https://1.1.1.1/dns-query"

    /**
     * Not the platform resolver, and that is load-bearing rather than a style choice.
     *
     * The temptation on both cores is to name the system resolver and let Android answer. On
     * sing-box that meant `"local"`, which fell through to a generic Go implementation reading
     * `/etc/resolv.conf`; that file does not exist on Android, its own fallback is `127.0.0.1:53`,
     * and nothing runs a resolver on this device's loopback — so every direct lookup failed
     * outright, on every install. Not a leak: a dead resolver.
     *
     * Xray offers the same trap under a different name. `localhost` in `dns.servers` builds a
     * server backed by Go's `net.DefaultResolver` (`app/dns/nameserver_local.go`), which lands in
     * exactly the same place for exactly the same reason, and additionally cannot follow the DNS of
     * the network the phone moves onto. So the default is a plain address, and the platform
     * resolver stays out of the list until something on this side actually bridges it.
     */
    const val DEFAULT_DIRECT_DNS = "8.8.8.8"

    /**
     * Whether the resolver in force is the one the app ships with rather than one the user chose.
     *
     * The distinction decides whether the watchdog may replace it on its own. Replacing a resolver
     * somebody deliberately configured is not a repair, it is a surprise — and the price of getting
     * it wrong was every open connection on the phone.
     *
     * Matched on the string the tunnel actually queries, so it holds whether the value arrived as
     * the untouched default, as the same URL typed into the field by hand, or as a DNS profile that
     * happens to name it.
     *
     * Only asked about a resolver the user's own settings put in the document. A provider's
     * resolvers are policed whatever they are, because they are not the app's default; see
     * `TunnelConfigBuilder.DnsInForce.policed`.
     */
    fun isShippedResolver(resolver: String, mode: RoutingMode): Boolean =
        resolver == if (mode == RoutingMode.Direct) DEFAULT_DIRECT_DNS else DEFAULT_REMOTE_DNS

    /**
     * The resolver [build] puts in place of [primary] when asked for `dnsFallback`, where [primary]
     * is the [Document.resolver] of the same document built without it. That can be the user's
     * resolver or the provider's. Exposed so the journal can name the replacement before the
     * switch happens, rather than leaving the user to infer it from a working tunnel.
     */
    fun fallbackResolver(primary: String): String =
        if (addressOf(primary) == addressOf(FALLBACK_REMOTE_DNS)) {
            FALLBACK_REMOTE_DNS_ALT
        } else {
            FALLBACK_REMOTE_DNS
        }

    /** The bare host of a resolver written either as an address or as a URL. */
    private fun addressOf(value: String): String =
        hostOf(value.trim().ifEmpty { DEFAULT_REMOTE_DNS }).orEmpty()

    // ------------------------------------------------------------------ Routing

    private fun buildRouting(
        settings: AppSettings,
        geoAvailable: Boolean,
        geoKnown: (String) -> Boolean,
        provider: CarriedProvider?,
    ): JsonObject =
        buildJsonObject {
            put("domainStrategy", "IPIfNonMatch")

            // The balancer is what makes a server switch a pointer move rather than a rebuilt
            // tunnel. Every rule below names it instead of an outbound, and `yumi.SelectOutbound`
            // pins it — see the tag constants at the top for why both sides spell it out.
            putJsonArray("balancers") {
                addJsonObject {
                    put("tag", BALANCER_TAG)
                    putJsonArray("selector") { add(NODE_TAG_PREFIX) }
                }
            }

            putJsonArray("rules") {
                val providerDns = provider?.dnsServers.orEmpty()
                if (providerDns.isNotEmpty()) providerDnsRules(providerDns, settings) else dnsRules(settings)

                // Unconditional, and that is the difference between a setting and a trapdoor.
                //
                // The service advertises [TUN_DNS_V4] to every application in the tunnel, always —
                // it is the resolver they were handed, and they will use it whatever this setting
                // says. Only the rule below made anything answer there, so turning the hijack off
                // used to leave the whole tunnel pointed at an address where nobody was listening:
                // the query fell through to the ordinary rules, matched the private ranges of the
                // LAN bypass — 172.19.0.2 is inside 172.16.0.0/12 — and went out of the physical
                // interface addressed to an interface that only exists inside this phone. Not a
                // weaker setting: no DNS at all.
                //
                // Nor can the service simply stop advertising a resolver when the hijack is off.
                // `netd` falls back to the default network's nameservers for a VPN that declares
                // none (`NetworkController.cpp`, `getNetworkForDnsLocked`), so the tunnel would
                // carry the traffic while the physical network resolved the names — every lookup
                // in the clear, which is the one outcome worse than none.
                //
                // So the core always answers its own resolver, and the setting means what its name
                // says: whether queries addressed *elsewhere* are taken as well.
                addJsonObject {
                    put("type", "field")
                    putJsonArray("ip") { add("$TUN_DNS_V4/32") }
                    put("port", "53")
                    put("outboundTag", DNS_TAG)
                }

                // Everything else addressed to the tunnel's own subnet is dropped, ahead of the LAN
                // bypass, because sending it anywhere sends it round.
                //
                // A /30 has a broadcast address, 172.19.0.3, and the kernel's `local` table — read
                // before any of the rules that honour `VpnService.protect` — routes a packet for it
                // back into the interface it belongs to, protected socket or not. A journal from a
                // friend's phone caught what that costs. Some application there broadcast to every
                // interface it had; the LAN bypass sent the datagram `direct`, freedom sent it from
                // a new port straight back into the tunnel, and the core took that for a new flow
                // and sent it again — thirty-eight thousand journal lines in a few seconds, each
                // turn a UDP port held for [CONN_IDLE_SECONDS]. The second time it happened, twelve
                // minutes later with the first run's ports still held, the phone ran out of them:
                // `bind: address already in use` for every socket the core opened, Hysteria's QUIC
                // and the DNS among them. Every server looked dead, the watchdog measured the
                // spares through the same starved core, found none alive, and stayed put until the
                // tunnel was turned off.
                //
                // The resolver above is the one address in the subnet anything answers at, so
                // nothing that works is lost here.
                addJsonObject {
                    put("type", "field")
                    putJsonArray("ip") {
                        add(subnetOf(TUN_ADDRESS_V4, TUN_PREFIX_V4))
                        add(subnetOf(TUN_ADDRESS_V6, TUN_PREFIX_V6))
                    }
                    put("outboundTag", BLOCK_TAG)
                }

                // Loopback traffic arriving via tun-in must always be blocked ahead of hijackDns,
                // bypassLan, and provider rules so excluded/tunnelled apps cannot reach host loopback
                // services through the tunnel.
                addJsonObject {
                    put("type", "field")
                    putJsonArray("inboundTag") { add(TUN_TAG) }
                    putJsonArray("ip") {
                        add("127.0.0.0/8")
                        add("::1/128")
                    }
                    put("outboundTag", BLOCK_TAG)
                }

                if (settings.hijackDns) {
                    addJsonObject {
                        put("type", "field")
                        put("port", "53")
                        put("outboundTag", DNS_TAG)
                    }
                }

                // Whatever the mode says. A call signalling path that comes out in another
                // country is not a call signalling path; see [CARRIER_INTERNAL_DOMAINS].
                addJsonObject {
                    put("type", "field")
                    putJsonArray("domain") { CARRIER_INTERNAL_DOMAINS.forEach { add(it) } }
                    put("outboundTag", DIRECT_TAG)
                }

                if (settings.blockQuic) {
                    addJsonObject {
                        put("type", "field")
                        put("port", "443")
                        put("network", "udp")
                        put("outboundTag", BLOCK_TAG)
                    }
                }

                if (settings.bypassLan) {
                    addJsonObject {
                        put("type", "field")
                        // Spelled out rather than written as `geoip:private`, so that reaching the
                        // router, the printer, a mesh peer or a phone on the same Wi-Fi does not
                        // depend on a twenty-three megabyte database having finished downloading
                        // (and includes virtual LANs like Tailscale 100.64.0.0/10 and Radmin VPN
                        // 26.0.0.0/8 that geoip:private does not cover).
                        putJsonArray("ip") { PRIVATE_RANGES.forEach { add(it) } }
                        put("outboundTag", DIRECT_TAG)
                    }
                }

                // Fail fast on hardcoded IPv6 literals from apps (after loopback/LAN rules) when
                // IPv6 is disabled or refused by the active exit, without blocking internal probes.
                if (!settings.enableIpv6) {
                    addJsonObject {
                        put("type", "field")
                        putJsonArray("inboundTag") { add(TUN_TAG) }
                        putJsonArray("ip") { add("::/0") }
                        put("outboundTag", BLOCK_TAG)
                    }
                }

                addCustomRules(settings.customRules, geoAvailable, geoKnown)

                // The provider's rules, ahead of everything the user chose below and behind
                // everything above, and both halves of that are the design rather than an accident.
                //
                // Ahead of the user's: the switch that put them here says "my provider's routing
                // first, mine for whatever it does not mention" — Quattro's list sends five hundred
                // Russian domains direct and its torrents around the server, and the rules mode
                // below still catches what the list does not name.
                //
                // Behind the plumbing: the resolver, the probe, the carrier's own names and the
                // local network are how this tunnel works at all, not opinions about where traffic
                // should go. A provider rule placed above the probe would decide where the failover
                // watchdog's health check travels, and one that matched it could make every server
                // look dead or every dead server look alive. A provider's catch-all placed above the
                // LAN bypass would send the printer to Germany.
                provider?.rules?.forEach { add(it) }

                if (settings.blockAds && geoAvailable) {
                    addJsonObject {
                        put("type", "field")
                        putJsonArray("domain") { add("geosite:category-ads-all") }
                        put("outboundTag", BLOCK_TAG)
                    }
                }

                when (settings.routingMode) {
                    RoutingMode.Global -> Unit
                    RoutingMode.Direct -> addJsonObject {
                        put("type", "field")
                        put("network", "tcp,udp")
                        put("outboundTag", DIRECT_TAG)
                    }
                    // Without the databases this is the same as Global: everything goes through the
                    // proxy. Saying so by omission rather than by an unresolvable rule is the whole
                    // point — the alternative is a configuration the core refuses to load.
                    RoutingMode.Rules -> if (geoAvailable) {
                        // Before the country rules, by name, so the address is never asked about;
                        // see [PROXIED_DESPITE_RU_ADDRESS].
                        addJsonObject {
                            put("type", "field")
                            putJsonArray("domain") { PROXIED_DESPITE_RU_ADDRESS.forEach { add(it) } }
                            put("balancerTag", BALANCER_TAG)
                        }
                        addJsonObject {
                            put("type", "field")
                            putJsonArray("domain") { add("geosite:category-ru") }
                            put("outboundTag", DIRECT_TAG)
                        }
                        addJsonObject {
                            put("type", "field")
                            putJsonArray("ip") { add("geoip:ru") }
                            put("outboundTag", DIRECT_TAG)
                        }
                    }
                }

                // Last, and not optional. The core's default for unmatched traffic is the *first
                // outbound*, which is one specific server — so without this the balancer would be
                // bypassed by everything no earlier rule happened to name.
                addJsonObject {
                    put("type", "field")
                    put("network", "tcp,udp")
                    put("balancerTag", BALANCER_TAG)
                }
            }
        }

    private fun JsonArrayBuilder.addCustomRules(
        rules: CustomRules,
        geoAvailable: Boolean,
        geoKnown: (String) -> Boolean,
    ) {
        if (rules.isEmpty) return
        val buckets = listOf(
            rules.block to ("outboundTag" to BLOCK_TAG),
            rules.proxy to ("balancerTag" to BALANCER_TAG),
            rules.direct to ("outboundTag" to DIRECT_TAG),
        )
        for ((entries, target) in buckets) {
            val kept = entries.filter { keepsEntry(it, geoAvailable, geoKnown) }
            if (kept.isEmpty()) continue
            val (ips, domains) = kept.partition(CustomRules::isAddress)
            if (domains.isNotEmpty()) {
                addJsonObject {
                    put("type", "field")
                    putJsonArray("domain") { domains.forEach { add(it) } }
                    put(target.first, target.second)
                }
            }
            if (ips.isNotEmpty()) {
                addJsonObject {
                    put("type", "field")
                    putJsonArray("ip") { ips.forEach { add(it) } }
                    put(target.first, target.second)
                }
            }
        }
    }

    /**
     * Where the core's own DNS traffic goes, split three ways rather than sent one way.
     *
     * The prototype sent everything the DNS app dialled out directly, reasoning that a lookup
     * through a tunnel that is not up yet deadlocks on its own name resolution. That is true of
     * exactly one query — the bootstrap for a resolver named by domain — and false of the rest:
     * sending the *encrypted* query out directly hands the ISP the list of names being asked, which
     * under a censor is the thing DoH was chosen to prevent.
     *
     * So:
     *
     *  1. the direct resolver's own address goes direct, because that is what "direct" means;
     *  2. a remote resolver named by domain gets its bootstrap lookup sent direct, because there is
     *     no tunnel to resolve it through yet;
     *  3. everything else the DNS app dials — which is the encrypted query itself — rides the proxy.
     *
     * `https://` is dispatched through the routing rules and `https+local://` is not
     * (`app/dns/nameserver.go:56-62`), so a user who picks the local form opts out of 3 by choosing
     * it, and no rule here can or should override that.
     */
    private fun JsonArrayBuilder.dnsRules(settings: AppSettings) {
        val directHost = xrayResolver(settings.directDns)?.let(::hostOf)
        if (directHost != null) {
            addJsonObject {
                put("type", "field")
                putJsonArray("inboundTag") { add(DNS_IN_TAG) }
                if (isNumericAddress(directHost)) {
                    putJsonArray("ip") { add(directHost) }
                } else {
                    putJsonArray("domain") { add("full:$directHost") }
                }
                put("outboundTag", DIRECT_TAG)
            }
        }

        if (settings.routingMode == RoutingMode.Direct) {
            // Nothing is proxied in this mode, so there is no third case and no bootstrap: every
            // remaining query follows the same road as the traffic it is resolving for.
            addJsonObject {
                put("type", "field")
                putJsonArray("inboundTag") { add(DNS_IN_TAG) }
                put("outboundTag", DIRECT_TAG)
            }
            return
        }

        val remoteHost = xrayResolver(settings.remoteDns)?.let(::hostOf)
        if (remoteHost != null && !isNumericAddress(remoteHost)) {
            addJsonObject {
                put("type", "field")
                putJsonArray("inboundTag") { add(DNS_IN_TAG) }
                putJsonArray("domain") { add("full:$remoteHost") }
                put("outboundTag", DIRECT_TAG)
            }
        }

        addJsonObject {
            put("type", "field")
            putJsonArray("inboundTag") { add(DNS_IN_TAG) }
            put("balancerTag", BALANCER_TAG)
        }
    }

    /**
     * Where the core's DNS traffic goes when the resolvers are the provider's: through the proxy,
     * every one of them.
     *
     * That is what the provider's own document does with them. Nothing in Quattro's routing names
     * 8.8.8.8 or 1.1.1.1, so in its client the query falls through to the default outbound, which
     * is the server. Splitting them the way [dnsRules] splits the user's — a "direct" resolver out
     * of the physical interface — would send a plain-UDP query for every name past the very
     * filter the provider is routing around, and get back whatever the filter chose to answer.
     *
     * The one exception is the same as there: a resolver named by domain has its own name looked
     * up directly, because there is no tunnel to resolve it through yet.
     */
    private fun JsonArrayBuilder.providerDnsRules(servers: List<JsonElement>, settings: AppSettings) {
        val bootstrapHosts = buildList {
            servers
                .mapNotNull { server -> resolverAddress(server)?.let(::hostOf)?.takeUnless(::isNumericAddress) }
                .forEach(::add)
            xrayResolver(settings.remoteDns)
                ?.let(::hostOf)
                ?.takeUnless(::isNumericAddress)
                ?.let(::add)
        }.distinct()
        bootstrapHosts.forEach { host ->
            addJsonObject {
                put("type", "field")
                putJsonArray("inboundTag") { add(DNS_IN_TAG) }
                putJsonArray("domain") { add("full:$host") }
                put("outboundTag", DIRECT_TAG)
            }
        }
        addJsonObject {
            put("type", "field")
            putJsonArray("inboundTag") { add(DNS_IN_TAG) }
            put("balancerTag", BALANCER_TAG)
        }
    }

    /** The host a resolver address points at, with scheme, userinfo, path and port removed. */
    private fun hostOf(resolver: String): String? =
        com.mydrop.vpn.core.net.extractAuthorityHost(resolver)

    /**
     * Private, link-local, and virtual-LAN address ranges sent `direct` when `bypassLan` is on.
     *
     * Beyond RFC 1918 / RFC 3927 / RFC 4193 / RFC 4291 ranges, two overlay prefixes are included:
     * - `100.64.0.0/10` (RFC 6598 CGNAT): used by Tailscale and carrier-grade NAT peers.
     * - `26.0.0.0/8`: used by Radmin VPN virtual LANs (common for local game streaming such as
     *   Sunshine/Apollo and LAN multiplayer); sending it to a remote proxy breaks direct peer
     *   reachability even though IANA originally assigned 26/8 outside RFC 1918.
     */
    private val PRIVATE_RANGES = listOf(
        "10.0.0.0/8",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "169.254.0.0/16",
        "100.64.0.0/10",
        "26.0.0.0/8",
        "fc00::/7",
        "fe80::/10",
    )

    /**
     * [address]/[prefix] with the host bits cleared: the subnet written the way a routing rule
     * reads it, rather than trusting the core to mask an interface address for us.
     */
    private fun subnetOf(address: String, prefix: Int): String {
        // A literal, so no lookup happens.
        val bytes = InetAddress.getByName(address).address
        for (index in bytes.indices) {
            val kept = (prefix - index * 8).coerceIn(0, 8)
            bytes[index] = (bytes[index].toInt() and (0xFF00 ushr kept)).toByte()
        }
        val formatted = if (bytes.size == 16) {
            formatIpv6Canonical(bytes)
        } else {
            InetAddress.getByAddress(bytes).hostAddress
        }
        return "$formatted/$prefix"
    }

    /** RFC 5952 canonical IPv6 compression so JVM and Android emit identical CIDR strings (e.g. `fdfe:dcba:9876::`). */
    private fun formatIpv6Canonical(bytes: ByteArray): String {
        val hextets = IntArray(8) { i ->
            ((bytes[i * 2].toInt() and 0xFF) shl 8) or (bytes[i * 2 + 1].toInt() and 0xFF)
        }
        var bestStart = -1
        var bestLen = 0
        var curStart = -1
        var curLen = 0
        for (i in 0 until 8) {
            if (hextets[i] == 0) {
                if (curStart < 0) curStart = i
                curLen++
                if (curLen > bestLen) {
                    bestStart = curStart
                    bestLen = curLen
                }
            } else {
                curStart = -1
                curLen = 0
            }
        }
        if (bestLen < 2) {
            return hextets.joinToString(":") { it.toString(16) }
        }
        val sb = StringBuilder()
        var i = 0
        while (i < 8) {
            if (i == bestStart) {
                sb.append("::")
                i += bestLen
                continue
            }
            if (i > 0 && i != bestStart + bestLen) {
                sb.append(':')
            }
            sb.append(hextets[i].toString(16))
            i++
        }
        return sb.toString()
    }

    private fun LogLevel.toXrayLevel(): String = when (this) {
        LogLevel.Trace -> "debug"
        LogLevel.Debug -> "debug"
        LogLevel.Info -> "info"
        LogLevel.Warn -> "warning"
        LogLevel.Error -> "error"
    }
}
