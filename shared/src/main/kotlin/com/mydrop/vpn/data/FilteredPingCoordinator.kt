package com.mydrop.vpn.data

import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.PingMode
import com.mydrop.vpn.core.model.ProxyNode
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coordinates single-flight filtered server ping sweeps across mobile and TV view models,
 * enforcing an atomic double-tap guard, empty-list short-circuit, batched latency/[pingingNodeIds]
 * delivery so 500-server sweeps do not trigger 1,000 StateFlow emissions, and scoped
 * [pingingNodeIds] cleanup with full partial-result flush on completion, failure, or cancellation.
 */
class FilteredPingCoordinator private constructor(
    private val scope: CoroutineScope,
    private val recordLatency: (LatencyResult) -> Unit,
    private val recordLatencies: ((List<LatencyResult>) -> Unit)?,
    private val batchWindowMillis: Long,
    private val maxBatchSize: Int,
    private val onTrace: ((String) -> Unit)? = null,
) {
    constructor(
        scope: CoroutineScope,
        recordLatency: (LatencyResult) -> Unit,
    ) : this(
        scope = scope,
        recordLatency = recordLatency,
        recordLatencies = null,
        batchWindowMillis = DEFAULT_BATCH_WINDOW_MILLIS,
        maxBatchSize = DEFAULT_MAX_BATCH_SIZE,
        onTrace = null,
    )
    private val _pingingNodeIds = MutableStateFlow<Set<String>>(emptySet())
    val pingingNodeIds: StateFlow<Set<String>> = _pingingNodeIds.asStateFlow()

    private val lock = Any()

    @Volatile
    private var activeJob: Job? = null

    val isRunning: Boolean
        get() = activeJob?.isActive == true

    /** Cancels any active ping sweep (manual or post-connect background continuation). */
    fun cancel() {
        synchronized(lock) { activeJob }?.cancel()
    }

    fun ping(
        nodes: List<ProxyNode>,
        mode: PingMode,
        measure: suspend (List<ProxyNode>, PingMode, (LatencyResult) -> Unit) -> List<LatencyResult>,
        onComplete: suspend () -> Unit = {},
        followUp: (() -> List<ProxyNode>)? = null,
    ): Job? {
        if (nodes.isEmpty()) return null
        val ids = nodes.mapTo(HashSet(nodes.size * 2)) { it.id }
        val job: Job = synchronized(lock) {
            if (activeJob?.isCompleted == false) {
                trace("coordinator: rejected (already running, requested=${nodes.size}, mode=$mode)")
                return null
            }
            val created = scope.launch(start = CoroutineStart.LAZY) {
                val startedAtNanos = System.nanoTime()
                val deliveredCount = AtomicInteger(0)
                val okCount = AtomicInteger(0)
                val failCount = AtomicInteger(0)
                var totalCount = nodes.size
                var extraIds: Set<String> = emptySet()
                var cancelled = false
                var failure: Throwable? = null
                trace("coordinator: start count=${nodes.size} mode=$mode")
                _pingingNodeIds.update { it + ids }
                val pendingLock = Any()
                val flushLock = Any()
                val useBatching = (nodes.size > 1 || followUp != null) && batchWindowMillis > 0L && maxBatchSize > 1
                val pending = if (useBatching) {
                    ArrayList<LatencyResult>(minOf(maxOf(nodes.size, 8), maxBatchSize))
                } else {
                    null
                }

                fun deliverBatch(batch: List<LatencyResult>) {
                    val batchRecorder = recordLatencies
                    if (batchRecorder != null) {
                        batchRecorder(batch)
                    } else {
                        batch.forEach(recordLatency)
                    }
                    if (batch.size == 1) {
                        val singleId = batch[0].nodeId
                        _pingingNodeIds.update { current ->
                            if (singleId in current) current - singleId else current
                        }
                    } else {
                        val doneIds = batch.mapTo(HashSet(batch.size * 2)) { it.nodeId }
                        _pingingNodeIds.update { current ->
                            if (current.isEmpty()) current else current - doneIds
                        }
                    }
                }

                fun flushPending() {
                    if (pending == null) return
                    synchronized(flushLock) {
                        val batch = synchronized(pendingLock) {
                            if (pending.isEmpty()) return
                            val copy = ArrayList(pending)
                            pending.clear()
                            copy
                        }
                        deliverBatch(batch)
                    }
                }

                val flusher = if (useBatching) {
                    launch {
                        while (isActive) {
                            delay(batchWindowMillis)
                            flushPending()
                        }
                    }
                } else {
                    null
                }

                val deliverResult: (LatencyResult) -> Unit = { result ->
                    deliveredCount.incrementAndGet()
                    if (result.failed) failCount.incrementAndGet() else okCount.incrementAndGet()
                    if (pending == null || totalCount == 1) {
                        synchronized(flushLock) {
                            deliverBatch(listOf(result))
                        }
                    } else {
                        val shouldFlush = synchronized(pendingLock) {
                            pending.add(result)
                            pending.size >= maxBatchSize
                        }
                        if (shouldFlush) {
                            flushPending()
                        }
                    }
                }

                try {
                    measure(nodes, mode, deliverResult)
                    if (followUp != null && isActive) {
                        // Commit pass-1 latencies before inspecting profiles for newly arrived nodes,
                        // and clear pass-1 spinners so only the follow-up rows spin during pass 2.
                        flushPending()
                        _pingingNodeIds.update { it - ids }
                        val extra = followUp()
                        if (extra.isNotEmpty() && isActive) {
                            val followUpIds = extra.mapTo(HashSet(extra.size * 2)) { it.id }
                            extraIds = followUpIds
                            totalCount += extra.size
                            _pingingNodeIds.update { it + followUpIds }
                            trace("coordinator: follow-up count=${extra.size} mode=$mode")
                            measure(extra, mode, deliverResult)
                        }
                    }
                } catch (e: CancellationException) {
                    cancelled = true
                    throw e
                } catch (e: Throwable) {
                    failure = e
                    throw e
                } finally {
                    flusher?.cancel()
                    flushPending()
                    _pingingNodeIds.update { current ->
                        val afterPass1 = current - ids
                        if (extraIds.isEmpty()) afterPass1 else afterPass1 - extraIds
                    }
                    val elapsedMillis = (System.nanoTime() - startedAtNanos) / 1_000_000L
                    trace(
                        "coordinator: end count=$totalCount delivered=${deliveredCount.get()} " +
                            "ok=${okCount.get()} fail=${failCount.get()} cancelled=$cancelled " +
                            "error=${failure?.let { it::class.simpleName } ?: "-"} elapsed=${elapsedMillis}ms",
                    )
                }
                onComplete()
            }
            activeJob = created
            created.invokeOnCompletion {
                synchronized(lock) {
                    if (activeJob === created) {
                        activeJob = null
                    }
                }
            }
            if (created.isCompleted) {
                activeJob = null
            }
            created
        }
        job.start()
        return job
    }

    private fun trace(message: String) {
        runCatching { onTrace?.invoke(message) }
    }

    companion object {
        const val DEFAULT_BATCH_WINDOW_MILLIS = 120L
        const val DEFAULT_MAX_BATCH_SIZE = 32

        fun batched(
            scope: CoroutineScope,
            recordLatencies: (List<LatencyResult>) -> Unit,
            batchWindowMillis: Long = DEFAULT_BATCH_WINDOW_MILLIS,
            maxBatchSize: Int = DEFAULT_MAX_BATCH_SIZE,
            onTrace: ((String) -> Unit)? = null,
        ): FilteredPingCoordinator = FilteredPingCoordinator(
            scope = scope,
            recordLatency = { recordLatencies(listOf(it)) },
            recordLatencies = recordLatencies,
            batchWindowMillis = batchWindowMillis,
            maxBatchSize = maxBatchSize,
            onTrace = onTrace,
        )
    }
}
