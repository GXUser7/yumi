package com.mydrop.vpn.vpn

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import com.mydrop.vpn.data.DiagnosticLog
import com.mydrop.vpn.data.LogRepository
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Persists uncaught JVM exceptions and Android historical process exit reasons (`ApplicationExitInfo`)
 * into [DiagnosticLog] / [LogRepository] so overnight crashes, ANRs, or OS kills leave an exact
 * record inside `yumi.log` and the in-app journal.
 */
object CrashAndExitRecorder {

    internal const val CRASH_TAG = "YumiCrash"
    internal const val EXIT_TAG = "YumiExit"
    internal const val MARKER_FILE_NAME = "last_exit_ts"
    private const val MAX_EXIT_HISTORY = 5
    private const val MAX_STACK_TRACE_CHARS = 8_192

    // Numeric exit reason constants for SDK levels above minSdk/compileSdk so unit tests and
    // Android 14–17 exit reasons work without version-gated references.
    internal const val REASON_LOW_MEMORY = 3
    internal const val REASON_CRASH = 4
    internal const val REASON_CRASH_NATIVE = 5
    internal const val REASON_ANR = 6
    internal const val REASON_EXCESSIVE_RESOURCE_USAGE = 9
    internal const val REASON_OTHER = 13
    internal const val REASON_FREEZER = 14
    internal const val REASON_MEMORY_LIMITER = 17

    private val installed = AtomicBoolean(false)

    internal data class ProcessExitRecord(
        val timestampMillis: Long,
        val pid: Int,
        val reason: Int,
        val status: Int,
        val importance: Int,
        val rssKb: Long,
        val pssKb: Long,
        val description: String?,
        val subreason: Int? = null,
    )

    fun install(context: Context, diagnostics: DiagnosticLog, logs: LogRepository) {
        if (!installed.compareAndSet(false, true)) return

        runCatching {
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler(createUncaughtHandler(diagnostics, previous))
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val appContext = context.applicationContext ?: context
                val records = readHistoricalProcessExitsApi30(appContext)
                val markerFile = File(File(appContext.filesDir, "diagnostics"), MARKER_FILE_NAME)
                recordNewAbnormalExits(
                    records = records,
                    markerFile = markerFile,
                    diagnostics = diagnostics,
                    logs = logs,
                )
            }
        }
    }

    internal fun createUncaughtHandler(
        diagnostics: DiagnosticLog,
        previous: Thread.UncaughtExceptionHandler?,
    ): Thread.UncaughtExceptionHandler = Thread.UncaughtExceptionHandler { thread, throwable ->
        runCatching {
            diagnostics.write('E', CRASH_TAG, formatUncaughtCrash(thread.name, throwable))
        }
        previous?.uncaughtException(thread, throwable)
    }

    internal fun formatUncaughtCrash(threadName: String, throwable: Throwable): String {
        val stack = StringWriter().also { writer ->
            throwable.printStackTrace(PrintWriter(writer))
        }.toString().let { raw ->
            if (raw.length > MAX_STACK_TRACE_CHARS) {
                raw.take(MAX_STACK_TRACE_CHARS) + "\n... (truncated)"
            } else {
                raw
            }
        }
        return "uncaught exception on thread=$threadName: $stack"
    }

    internal fun isAbnormalExit(record: ProcessExitRecord): Boolean = when (record.reason) {
        REASON_CRASH,
        REASON_CRASH_NATIVE,
        REASON_ANR,
        REASON_EXCESSIVE_RESOURCE_USAGE,
        REASON_LOW_MEMORY,
        REASON_FREEZER,
        REASON_MEMORY_LIMITER,
        -> true
        REASON_OTHER -> !record.description.isNullOrBlank()
        else -> false
    }

    internal fun reasonName(reason: Int): String = when (reason) {
        REASON_LOW_MEMORY -> "LOW_MEMORY"
        REASON_CRASH -> "CRASH"
        REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        REASON_ANR -> "ANR"
        REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        REASON_OTHER -> "OTHER"
        REASON_FREEZER -> "FREEZER"
        REASON_MEMORY_LIMITER -> "MEMORY_LIMITER"
        else -> "REASON_$reason"
    }

    internal fun formatExitSummary(record: ProcessExitRecord): String {
        val sub = record.subreason?.let { " subreason=$it" }.orEmpty()
        val desc = record.description?.trim().orEmpty().ifEmpty { "(none)" }
        return "previous process exit: reason=${reasonName(record.reason)}(${record.reason}) " +
            "status=${record.status}$sub importance=${record.importance} " +
            "rss=${record.rssKb}KB pss=${record.pssKb}KB pid=${record.pid} desc=$desc"
    }

    internal fun recordNewAbnormalExits(
        records: List<ProcessExitRecord>,
        markerFile: File,
        diagnostics: DiagnosticLog,
        logs: LogRepository,
    ): Int {
        if (records.isEmpty()) return 0
        val lastRecordedTs = readMarkerTimestamp(markerFile)
        val unseen = records
            .filter { it.timestampMillis > lastRecordedTs }
            .sortedBy { it.timestampMillis }
        if (unseen.isEmpty()) return 0

        var recordedCount = 0
        for (record in unseen) {
            if (!isAbnormalExit(record)) continue
            val summary = formatExitSummary(record)
            diagnostics.write('W', EXIT_TAG, summary)
            logs.warn(summary)
            recordedCount++
        }

        val newestTs = unseen.maxOf { it.timestampMillis }
        writeMarkerTimestamp(markerFile, newestTs)
        return recordedCount
    }

    private fun readMarkerTimestamp(markerFile: File): Long = runCatching {
        if (!markerFile.isFile) 0L else markerFile.readText().trim().toLongOrNull() ?: 0L
    }.getOrDefault(0L)

    private fun writeMarkerTimestamp(markerFile: File, timestampMillis: Long) {
        runCatching {
            markerFile.parentFile?.mkdirs()
            markerFile.writeText(timestampMillis.toString())
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun readHistoricalProcessExitsApi30(context: Context): List<ProcessExitRecord> {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
        val exits: List<ApplicationExitInfo> =
            manager.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXIT_HISTORY)
        return exits.map { info ->
            val subreason = runCatching {
                info.javaClass.getMethod("getSubreason").invoke(info) as? Int
            }.getOrNull()
            ProcessExitRecord(
                timestampMillis = info.timestamp,
                pid = info.pid,
                reason = info.reason,
                status = info.status,
                importance = info.importance,
                rssKb = info.rss,
                pssKb = info.pss,
                description = info.description,
                subreason = subreason,
            )
        }
    }
}
