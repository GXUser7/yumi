package com.mydrop.vpn.data

import com.mydrop.vpn.core.model.LatencyResult
import com.mydrop.vpn.core.model.PingMode
import com.mydrop.vpn.core.model.ProxyNode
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
    ): Job? {
        if (nodes.isEmpty()) return null
        val ids = nodes.mapTo(HashSet(nodes.size * 2)) { it.id }
        val job: Job = synchronized(lock) {
            if (activeJob?.isCompleted == false) return null
            val created = scope.launch(start = CoroutineStart.LAZY) {
                _pingingNodeIds.update { it + ids }
                val pendingLock = Any()
                val flushLock = Any()
                val useBatching = nodes.size > 1 && batchWindowMillis > 0L && maxBatchSize > 1
                val pending = if (useBatching) {
                    ArrayList<LatencyResult>(minOf(nodes.size, maxBatchSize))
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

                try {
                    measure(nodes, mode) { result ->
                        if (pending == null) {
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
                } finally {
                    flusher?.cancel()
                    flushPending()
                    _pingingNodeIds.update { it - ids }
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

    companion object {
        const val DEFAULT_BATCH_WINDOW_MILLIS = 120L
        const val DEFAULT_MAX_BATCH_SIZE = 32

        fun batched(
            scope: CoroutineScope,
            recordLatencies: (List<LatencyResult>) -> Unit,
            batchWindowMillis: Long = DEFAULT_BATCH_WINDOW_MILLIS,
            maxBatchSize: Int = DEFAULT_MAX_BATCH_SIZE,
        ): FilteredPingCoordinator = FilteredPingCoordinator(
            scope = scope,
            recordLatency = { recordLatencies(listOf(it)) },
            recordLatencies = recordLatencies,
            batchWindowMillis = batchWindowMillis,
            maxBatchSize = maxBatchSize,
        )
    }
}
