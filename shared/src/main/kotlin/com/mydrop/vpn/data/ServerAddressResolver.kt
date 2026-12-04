package com.mydrop.vpn.data

import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.TransportOptions
import com.mydrop.vpn.core.net.extractAuthorityHost
import com.mydrop.vpn.core.net.isForbiddenDnsHost
import com.mydrop.vpn.core.net.isNumericAddress
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Resolves VPN server domains via RFC 8484 DNS-over-HTTPS before building Xray configs so
 * operator DNS poisoning/blocking of the server hostname cannot misdirect the tunnel dial.
 */
object ServerAddressResolver {

    const val DEFAULT_DOH = "https://1.1.1.1/dns-query"
    const val DEFAULT_BATCH_CONCURRENCY = 24
    const val DEFAULT_BATCH_BUDGET_MILLIS = 3_000L

    private const val TIMEOUT_MILLIS = 2_000
    private const val IN_FLIGHT_WAIT_MILLIS = 4_500L
    private const val MIN_TTL_SECONDS = 60
    private const val MAX_TTL_SECONDS = 3_600
    private const val NEGATIVE_TTL_MILLIS = 30_000L
    private const val TRANSPORT_FAILURE_THRESHOLD = 4
    private const val ENDPOINT_BACKOFF_MILLIS = 30_000L
    private const val MAX_BATCH_CONCURRENCY = 32

    private data class CacheKey(val dohUrl: String, val host: String)
    private data class Entry(val address: String?, val expiresAtMillis: Long)

    private class EndpointState {
        val consecutiveTransportFailures = AtomicInteger(0)

        @Volatile
        var backoffUntilMillis: Long = 0L
    }

    internal sealed interface QueryOutcome {
        data class Resolved(val address: String, val ttlSeconds: Int) : QueryOutcome

        /** DoH server answered cleanly, but no usable IPv4 A record exists for this host. */
        data object NoRecord : QueryOutcome

        /** Hostname is not a valid RFC 1035 DNS name (e.g. empty/oversized label); no query sent. */
        data object InvalidHost : QueryOutcome

        /** DoH endpoint itself timed out, refused, or returned 5xx/429. */
        data object TransportFailure : QueryOutcome
    }

    private val cache = ConcurrentHashMap<CacheKey, Entry>()
    private val inFlight = ConcurrentHashMap<CacheKey, CompletableFuture<String?>>()
    private val endpointStates = ConcurrentHashMap<String, EndpointState>()
    private val defaultLookup: (host: String, dohUrl: String) -> String? = ::resolve

    // Core pool size matches max with core timeout enabled so bursts spawn up to 32 parallel DoH
    // workers immediately while idling down to zero threads after 30s of inactivity.
    private val dohThreadCounter = AtomicInteger(0)
    private val dohExecutor: ThreadPoolExecutor = ThreadPoolExecutor(
        MAX_BATCH_CONCURRENCY,
        MAX_BATCH_CONCURRENCY,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
    ) { runnable ->
        Thread(runnable, "yumi-doh-${dohThreadCounter.incrementAndGet()}").apply {
            isDaemon = true
        }
    }.apply {
        allowCoreThreadTimeOut(true)
    }

    /**
     * Validates a DoH endpoint URL: must be `https://`, carry a valid non-blank host, and must not
     * target loopback, unspecified, `localhost`, or `fakedns` hosts.
     */
    fun isValidDohUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) return false
        val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return false
        if (!parsed.protocol.equals("https", ignoreCase = true) || parsed.host.isNullOrBlank()) return false
        val host = extractAuthorityHost(trimmed) ?: return false
        return !isForbiddenDnsHost(host)
    }

    /**
     * Returns a copy of [node] with its domain `server` replaced by the DoH-resolved IPv4 address
     * while preserving the original hostname in `tls.serverName` and transport Host/authority fields.
     * Group members are resolved recursively, keeping every node `id` untouched.
     */
    fun resolveNode(
        node: ProxyNode,
        dohUrl: String,
        lookup: (host: String, dohUrl: String) -> String? = defaultLookup,
    ): ProxyNode {
        val resolvedGroup = node.group?.let { group ->
            group.copy(members = group.members.map { resolveNode(it, dohUrl, lookup) })
        }
        val baseNode = if (resolvedGroup != null) node.copy(group = resolvedGroup) else node
        if (baseNode.settings is ProxySettings.Direct) return baseNode

        val host = baseNode.server.trim()
        if (host.isEmpty() || isNumericAddress(host)) return baseNode

        val address = lookup(host, dohUrl) ?: return baseNode
        return applyAddress(baseNode, host, address)
    }

    /**
     * Resolves unique non-IP hostnames across [nodes] (and any recursive group members) in parallel
     * with bounded concurrency and an overall [budgetMillis] cap.
     *
     * Cooperatively cancellable: when the calling coroutine is cancelled (for example by
     * `TunnelLauncher.sweep`'s 6s timeout), this returns immediately without blocking on stalled
     * `HttpURLConnection` sockets, and any hosts already resolved before [budgetMillis] expires
     * are still applied while unresolved hosts fall back to their original domain names.
     */
    suspend fun resolveNodes(
        nodes: List<ProxyNode>,
        dohUrl: String,
        maxConcurrency: Int = DEFAULT_BATCH_CONCURRENCY,
        budgetMillis: Long = DEFAULT_BATCH_BUDGET_MILLIS,
        lookup: (host: String, dohUrl: String) -> String? = defaultLookup,
    ): List<ProxyNode> {
        if (nodes.isEmpty()) return nodes
        coroutineContext.ensureActive()

        val uniqueHosts = collectUniqueHosts(nodes)
        if (uniqueHosts.isEmpty()) return nodes

        val effectiveDoh = normalizeDohUrl(dohUrl)
        val useDefaultCache = lookup === defaultLookup
        val resolved = ConcurrentHashMap<String, String>(uniqueHosts.size)
        val pendingHosts = partitionPendingHosts(uniqueHosts, effectiveDoh, useDefaultCache, resolved)

        if (pendingHosts.isNotEmpty()) {
            runCancellablePool(
                count = pendingHosts.size,
                maxConcurrency = maxConcurrency,
                budgetMillis = budgetMillis,
                shouldStop = {
                    useDefaultCache && isEndpointBackedOff(effectiveDoh, System.currentTimeMillis())
                },
            ) { index ->
                val host = pendingHosts[index]
                val address = runCatching { lookup(host, effectiveDoh) }.getOrNull()
                if (address != null) {
                    resolved[host] = address
                }
            }
            coroutineContext.ensureActive()
        }

        if (resolved.isEmpty()) return nodes
        return nodes.map { applyResolvedHosts(it, resolved) }
    }

    /**
     * Blocking parallel counterpart to [resolveNodes] for synchronous callers such as
     * `TunnelConfigBuilder.build`. Deduplicates hostnames across all nodes and group members and
     * respects [budgetMillis] so unreachable DoH endpoints never stall tunnel startup.
     */
    fun resolveNodesBlocking(
        nodes: List<ProxyNode>,
        dohUrl: String,
        maxConcurrency: Int = DEFAULT_BATCH_CONCURRENCY,
        budgetMillis: Long = DEFAULT_BATCH_BUDGET_MILLIS,
        lookup: (host: String, dohUrl: String) -> String? = defaultLookup,
    ): List<ProxyNode> {
        if (nodes.isEmpty()) return nodes

        val uniqueHosts = collectUniqueHosts(nodes)
        if (uniqueHosts.isEmpty()) return nodes

        val effectiveDoh = normalizeDohUrl(dohUrl)
        val useDefaultCache = lookup === defaultLookup
        val resolved = ConcurrentHashMap<String, String>(uniqueHosts.size)
        val pendingHosts = partitionPendingHosts(uniqueHosts, effectiveDoh, useDefaultCache, resolved)

        if (pendingHosts.isNotEmpty()) {
            val workerCount = minOf(maxConcurrency.coerceIn(1, MAX_BATCH_CONCURRENCY), pendingHosts.size)
            val nextIndex = AtomicInteger(0)
            val cancelled = AtomicBoolean(false)
            val latch = CountDownLatch(workerCount)
            val futures = ArrayList<Future<*>>(workerCount)

            repeat(workerCount) {
                futures.add(
                    dohExecutor.submit {
                        try {
                            while (!cancelled.get() && !Thread.currentThread().isInterrupted) {
                                if (useDefaultCache && isEndpointBackedOff(effectiveDoh, System.currentTimeMillis())) {
                                    break
                                }
                                val index = nextIndex.getAndIncrement()
                                if (index >= pendingHosts.size) break
                                val host = pendingHosts[index]
                                val address = runCatching { lookup(host, effectiveDoh) }.getOrNull()
                                if (address != null) {
                                    resolved[host] = address
                                }
                            }
                        } finally {
                            Thread.interrupted()
                            latch.countDown()
                        }
                    },
                )
            }

            try {
                if (budgetMillis > 0L) {
                    latch.await(budgetMillis, TimeUnit.MILLISECONDS)
                } else {
                    latch.await()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                cancelled.set(true)
                if (latch.count > 0L) {
                    for (future in futures) {
                        future.cancel(true)
                    }
                }
            }
        }

        if (resolved.isEmpty()) return nodes
        return nodes.map { applyResolvedHosts(it, resolved) }
    }

    /**
     * Runs [action] over indices `0 until count` on the bounded DoH worker pool with cooperative
     * coroutine cancellation and an optional [budgetMillis] ceiling.
     */
    internal suspend fun runCancellablePool(
        count: Int,
        maxConcurrency: Int,
        budgetMillis: Long,
        shouldStop: () -> Boolean = { false },
        action: (index: Int) -> Unit,
    ) {
        if (count <= 0) return
        coroutineContext.ensureActive()

        val workerCount = minOf(maxConcurrency.coerceIn(1, MAX_BATCH_CONCURRENCY), count)
        val nextIndex = AtomicInteger(0)
        val remainingWorkers = AtomicInteger(workerCount)
        val cancelled = AtomicBoolean(false)
        val done = CompletableDeferred<Unit>()
        val futures = ArrayList<Future<*>>(workerCount)

        repeat(workerCount) {
            futures.add(
                dohExecutor.submit {
                    try {
                        while (!cancelled.get() && !Thread.currentThread().isInterrupted && !shouldStop()) {
                            val index = nextIndex.getAndIncrement()
                            if (index >= count) break
                            runCatching { action(index) }
                        }
                    } finally {
                        Thread.interrupted()
                        if (remainingWorkers.decrementAndGet() == 0) {
                            done.complete(Unit)
                        }
                    }
                },
            )
        }

        try {
            if (budgetMillis > 0L) {
                withTimeoutOrNull(budgetMillis) { done.await() }
            } else {
                done.await()
            }
        } finally {
            cancelled.set(true)
            if (!done.isCompleted) {
                for (future in futures) {
                    future.cancel(true)
                }
            }
        }
    }

    /** Returns an IPv4 address for [host] from the TTL cache or via wire-format DoH; null on failure. */
    fun resolve(host: String, dohUrl: String): String? =
        resolveWithQuery(host, dohUrl, ::query)

    internal fun resolveWithQuery(
        host: String,
        dohUrl: String,
        queryFn: (host: String, dohUrl: String) -> QueryOutcome,
        nowProvider: () -> Long = System::currentTimeMillis,
        mainThreadCheck: () -> Boolean = ::isMainThread,
    ): String? {
        val normalizedHost = normalizeHost(host) ?: return null
        // Reject malformed/placeholder domains before touching endpoint failure counters so
        // provider info rows (e.g. "a..b", "...", >63-char labels) cannot trip DoH backoff.
        if (!isValidDnsHost(normalizedHost)) return null
        val effectiveDoh = normalizeDohUrl(dohUrl)
        val key = CacheKey(effectiveDoh, normalizedHost)
        val now = nowProvider()

        cache[key]?.takeIf { it.expiresAtMillis > now }?.let { return it.address }
        val endpoint = endpointStates.computeIfAbsent(effectiveDoh) { EndpointState() }
        if (endpoint.backoffUntilMillis > now) return null
        if (mainThreadCheck()) return null

        val created = CompletableFuture<String?>()
        val existing = inFlight.putIfAbsent(key, created)
        if (existing != null) {
            return awaitInFlight(existing)
        }

        // Re-check cache and endpoint backoff after claiming the in-flight slot so a predecessor
        // that finished just before putIfAbsent is reused instead of issuing a duplicate query.
        val afterClaimNow = nowProvider()
        cache[key]?.takeIf { it.expiresAtMillis > afterClaimNow }?.let { cached ->
            inFlight.remove(key, created)
            created.complete(cached.address)
            return cached.address
        }
        if (endpoint.backoffUntilMillis > afterClaimNow) {
            inFlight.remove(key, created)
            created.complete(null)
            return null
        }

        var result: String? = null
        try {
            val outcome = try {
                queryFn(normalizedHost, effectiveDoh)
            } catch (_: IllegalArgumentException) {
                QueryOutcome.InvalidHost
            } catch (_: Throwable) {
                QueryOutcome.TransportFailure
            }
            if (Thread.currentThread().isInterrupted) {
                // Cancellation interrupt should not poison negative caches or trip endpoint backoff.
                return null
            }
            val finishedAt = nowProvider()
            when (outcome) {
                is QueryOutcome.Resolved -> {
                    endpoint.consecutiveTransportFailures.set(0)
                    endpoint.backoffUntilMillis = 0L
                    val ttlMillis = outcome.ttlSeconds.coerceIn(MIN_TTL_SECONDS, MAX_TTL_SECONDS) * 1_000L
                    cache[key] = Entry(outcome.address, finishedAt + ttlMillis)
                    result = outcome.address
                }
                QueryOutcome.NoRecord -> {
                    endpoint.consecutiveTransportFailures.set(0)
                    endpoint.backoffUntilMillis = 0L
                    cache[key] = Entry(null, finishedAt + NEGATIVE_TTL_MILLIS)
                    result = null
                }
                QueryOutcome.InvalidHost -> {
                    // Malformed input never contacted the DoH server, so leave endpoint health untouched.
                    result = null
                }
                QueryOutcome.TransportFailure -> {
                    cache[key] = Entry(null, finishedAt + NEGATIVE_TTL_MILLIS)
                    if (endpoint.consecutiveTransportFailures.incrementAndGet() >= TRANSPORT_FAILURE_THRESHOLD) {
                        endpoint.backoffUntilMillis = finishedAt + ENDPOINT_BACKOFF_MILLIS
                    }
                    result = null
                }
            }
            return result
        } finally {
            // Publish into cache before releasing the in-flight slot so latecomers hit the cache.
            inFlight.remove(key, created)
            created.complete(result)
        }
    }

    internal fun clearCache() {
        cache.clear()
        inFlight.clear()
        endpointStates.clear()
    }

    private fun awaitInFlight(future: CompletableFuture<String?>): String? = try {
        future.get(IN_FLIGHT_WAIT_MILLIS, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (_: Throwable) {
        null
    }

    private fun collectUniqueHosts(nodes: List<ProxyNode>): List<String> {
        val hosts = LinkedHashSet<String>()
        fun visit(node: ProxyNode) {
            node.group?.members?.forEach(::visit)
            if (node.settings is ProxySettings.Direct) return
            val host = node.server.trim()
            if (host.isEmpty() || isNumericAddress(host)) return
            normalizeHost(host)?.let(hosts::add)
        }
        nodes.forEach(::visit)
        return hosts.toList()
    }

    private fun partitionPendingHosts(
        uniqueHosts: List<String>,
        effectiveDoh: String,
        useDefaultCache: Boolean,
        resolvedOut: ConcurrentHashMap<String, String>,
    ): List<String> {
        if (!useDefaultCache) return uniqueHosts
        val now = System.currentTimeMillis()
        val backedOff = isEndpointBackedOff(effectiveDoh, now)
        val mainThread = isMainThread()
        val pending = ArrayList<String>(uniqueHosts.size)
        for (host in uniqueHosts) {
            if (!isValidDnsHost(host)) continue
            val cached = cache[CacheKey(effectiveDoh, host)]?.takeIf { it.expiresAtMillis > now }
            if (cached != null) {
                cached.address?.let { resolvedOut[host] = it }
            } else if (!backedOff && !mainThread) {
                pending.add(host)
            }
        }
        return pending
    }

    private fun applyResolvedHosts(node: ProxyNode, resolved: Map<String, String>): ProxyNode {
        val resolvedGroup = node.group?.let { group ->
            var memberChanged = false
            val updatedMembers = group.members.map { member ->
                val updated = applyResolvedHosts(member, resolved)
                if (updated !== member) memberChanged = true
                updated
            }
            if (memberChanged) group.copy(members = updatedMembers) else null
        }
        val baseNode = if (resolvedGroup != null) node.copy(group = resolvedGroup) else node
        if (baseNode.settings is ProxySettings.Direct) return baseNode

        val host = baseNode.server.trim()
        if (host.isEmpty() || isNumericAddress(host)) return baseNode
        val normalized = normalizeHost(host) ?: return baseNode
        val address = resolved[normalized] ?: return baseNode
        return applyAddress(baseNode, host, address)
    }

    private fun applyAddress(node: ProxyNode, originalHost: String, address: String): ProxyNode =
        node.copy(
            server = address,
            tls = node.tls?.let { tls ->
                if (tls.enabled && tls.serverName.isNullOrBlank()) tls.copy(serverName = originalHost) else tls
            },
            transport = node.transport?.withHost(originalHost),
        )

    private fun normalizeHost(raw: String): String? =
        raw.trim().trimEnd('.').lowercase().takeIf(String::isNotEmpty)

    internal fun isValidDnsHost(normalizedHost: String): Boolean {
        if (normalizedHost.isEmpty() || normalizedHost.length > 253) return false
        var labelLen = 0
        for (i in normalizedHost.indices) {
            val ch = normalizedHost[i]
            if (ch == '.') {
                if (labelLen !in 1..63) return false
                labelLen = 0
            } else {
                if (ch.code !in 0x21..0x7E) return false
                labelLen++
                if (labelLen > 63) return false
            }
        }
        return labelLen in 1..63
    }

    private fun normalizeDohUrl(dohUrl: String): String =
        dohUrl.trim().takeIf(::isValidDohUrl) ?: DEFAULT_DOH

    private fun isEndpointBackedOff(effectiveDoh: String, nowMillis: Long): Boolean {
        val state = endpointStates[effectiveDoh] ?: return false
        return state.backoffUntilMillis > nowMillis
    }

    private fun isMainThread(): Boolean = runCatching {
        android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
    }.getOrDefault(false)

    private fun query(host: String, dohUrl: String): QueryOutcome {
        val id = Random.nextInt(0, 0xFFFF)
        val question = runCatching { buildQuestion(id, host) }.getOrNull() ?: return QueryOutcome.InvalidHost
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(question)
        val separator = if ('?' in dohUrl) '&' else '?'
        val url = URL("$dohUrl${separator}dns=$encoded")
        val connection = url.openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = TIMEOUT_MILLIS
        connection.readTimeout = TIMEOUT_MILLIS
        connection.useCaches = false
        connection.setRequestProperty("Accept", "application/dns-message")
        var keepAliveEligible = false
        return try {
            val code = connection.responseCode
            if (code != 200) {
                runCatching { connection.errorStream?.use { it.readBytes() } }
                keepAliveEligible = true
                return if (code in 400..499 && code != 429) {
                    QueryOutcome.NoRecord
                } else {
                    QueryOutcome.TransportFailure
                }
            }
            val body = connection.inputStream.use { it.readBytes() }
            keepAliveEligible = true
            val parsed = parseFirstAddress(body, id)
            if (parsed != null) {
                QueryOutcome.Resolved(parsed.first, parsed.second)
            } else {
                QueryOutcome.NoRecord
            }
        } catch (_: Throwable) {
            QueryOutcome.TransportFailure
        } finally {
            // Leaving a cleanly drained HttpURLConnection undisconnected allows Android's built-in
            // HTTP/2 & keep-alive pool to reuse the TLS socket across a 500-server burst; only
            // disconnect when the exchange aborted or threw.
            if (!keepAliveEligible) {
                runCatching { connection.disconnect() }
            }
        }
    }

    /** Builds a recursive RFC 1035/8484 A-record query packet for [host]. */
    internal fun buildQuestion(id: Int, host: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((id ushr 8) and 0xFF)
        out.write(id and 0xFF)
        out.write(0x01) // RD = 1
        out.write(0x00)
        out.write(0x00)
        out.write(0x01) // QDCOUNT = 1
        repeat(6) { out.write(0x00) } // ANCOUNT, NSCOUNT, ARCOUNT = 0
        host.trimEnd('.').split('.').forEach { label ->
            val bytes = label.toByteArray(Charsets.US_ASCII)
            require(bytes.size in 1..63) { "invalid DNS label in $host" }
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00)
        out.write(0x00)
        out.write(0x01) // QTYPE = A
        out.write(0x00)
        out.write(0x01) // QCLASS = IN
        return out.toByteArray()
    }

    /** Extracts the first non-loopback, non-unspecified IPv4 A record matching [id]. */
    internal fun parseFirstAddress(message: ByteArray, id: Int): Pair<String, Int>? {
        if (message.size < 12 || u16(message, 0) != id) return null
        if (message[3].toInt() and 0x0F != 0) return null
        val questions = u16(message, 4)
        val answers = u16(message, 6)
        var at = 12
        repeat(questions) {
            at = skipName(message, at) ?: return null
            if (at + 4 > message.size) return null
            at += 4
        }
        repeat(answers) {
            at = skipName(message, at) ?: return null
            if (at + 10 > message.size) return null
            val type = u16(message, at)
            val ttl = (u16(message, at + 4) shl 16) or u16(message, at + 6)
            val rdLength = u16(message, at + 8)
            at += 10
            if (at + rdLength > message.size) return null
            if (type == 1 && rdLength == 4) {
                val b0 = message[at].toInt() and 0xFF
                val b1 = message[at + 1].toInt() and 0xFF
                val b2 = message[at + 2].toInt() and 0xFF
                val b3 = message[at + 3].toInt() and 0xFF
                val isLoopback = b0 == 127
                val isUnspecified = b0 == 0 && b1 == 0 && b2 == 0 && b3 == 0
                if (!isLoopback && !isUnspecified) {
                    return "$b0.$b1.$b2.$b3" to ttl
                }
            }
            at += rdLength
        }
        return null
    }

    private fun skipName(message: ByteArray, start: Int): Int? {
        var at = start
        var steps = 0
        while (at < message.size && steps++ < 128) {
            val length = message[at].toInt() and 0xFF
            if (length == 0) return at + 1
            if (length and 0xC0 == 0xC0) {
                return if (at + 2 <= message.size) at + 2 else null
            }
            if (length > 63) return null
            at += length + 1
        }
        return null
    }

    private fun u16(message: ByteArray, at: Int): Int =
        ((message[at].toInt() and 0xFF) shl 8) or (message[at + 1].toInt() and 0xFF)

    private fun TransportOptions.withHost(host: String): TransportOptions = when (this) {
        is TransportOptions.WebSocket ->
            if (headers.keys.none { it.equals("Host", ignoreCase = true) }) {
                copy(headers = headers + ("Host" to host))
            } else {
                this
            }
        is TransportOptions.HttpUpgrade -> if (this.host.isBlank()) copy(host = host) else this
        is TransportOptions.Xhttp -> if (this.host.isBlank()) copy(host = host) else this
        is TransportOptions.Http -> if (this.host.isEmpty()) copy(host = listOf(host)) else this
        is TransportOptions.Grpc -> if (this.authority.isBlank()) copy(authority = host) else this
        else -> this
    }
}
