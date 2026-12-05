package com.mydrop.vpn.vpn

import com.mydrop.vpn.core.model.LogEntry
import com.mydrop.vpn.data.DiagnosticLog
import com.mydrop.vpn.data.LogRepository
import com.mydrop.vpn.data.Strings
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashAndExitRecorderTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class TestStrings : Strings() {
        override fun get(id: Int, vararg formatArgs: Any): String = "res#$id"
        override fun plural(id: Int, count: Int): String = "$count"
    }

    @Test
    fun `uncaught handler writes stack trace to diagnostics and chains to previous handler`() {
        val diagDir = folder.newFolder("diag-crash")
        val diagnostics = DiagnosticLog(diagDir, enabled = true)
        val forwarded = AtomicReference<Pair<String, Throwable>?>(null)
        val previous = Thread.UncaughtExceptionHandler { thread, throwable ->
            forwarded.set(thread.name to throwable)
        }

        val handler = CrashAndExitRecorder.createUncaughtHandler(diagnostics, previous)
        val boom = IllegalStateException("ForegroundServiceStartNotAllowedException test")
        val thread = Thread("worker-doze")
        handler.uncaughtException(thread, boom)

        val content = diagnostics.read()
        assertTrue("Expected E/YumiCrash line, got: $content", content.contains("E/${CrashAndExitRecorder.CRASH_TAG}"))
        assertTrue(content.contains("worker-doze"))
        assertTrue(content.contains("ForegroundServiceStartNotAllowedException test"))
        assertEquals("worker-doze", forwarded.get()?.first)
        assertEquals(boom, forwarded.get()?.second)
    }

    @Test
    fun `recordNewAbnormalExits logs abnormal exits once and persists newest marker timestamp`() {
        val diagDir = folder.newFolder("diag-exits")
        val diagnostics = DiagnosticLog(diagDir, enabled = true)
        val logs = LogRepository(TestStrings(), diagnostics)
        val marker = File(diagDir, CrashAndExitRecorder.MARKER_FILE_NAME)

        val exits = listOf(
            // Newest first, matching ActivityManager.getHistoricalProcessExitReasons order.
            CrashAndExitRecorder.ProcessExitRecord(
                timestampMillis = 3_000L,
                pid = 303,
                reason = CrashAndExitRecorder.REASON_EXCESSIVE_RESOURCE_USAGE,
                status = 0,
                importance = 400,
                rssKb = 192_000L,
                pssKb = 140_000L,
                description = "excessive cpu usage",
                subreason = 25,
            ),
            CrashAndExitRecorder.ProcessExitRecord(
                timestampMillis = 2_000L,
                pid = 202,
                reason = CrashAndExitRecorder.REASON_OTHER,
                status = 0,
                importance = 400,
                rssKb = 90_000L,
                pssKb = 70_000L,
                description = "", // blank REASON_OTHER should be skipped
            ),
            CrashAndExitRecorder.ProcessExitRecord(
                timestampMillis = 1_000L,
                pid = 101,
                reason = CrashAndExitRecorder.REASON_CRASH,
                status = 0,
                importance = 125,
                rssKb = 150_000L,
                pssKb = 110_000L,
                description = "fatal exception",
            ),
        )

        val recordedFirst = CrashAndExitRecorder.recordNewAbnormalExits(
            records = exits,
            markerFile = marker,
            diagnostics = diagnostics,
            logs = logs,
        )
        assertEquals(2, recordedFirst)
        assertEquals("3000", marker.readText().trim())

        val warnEntries = logs.entries.value.filter { it.level == LogEntry.Level.Warn }
        assertEquals(2, warnEntries.size)
        // Oldest first chronological order.
        assertTrue(warnEntries[0].message.contains("reason=CRASH(4)"))
        assertTrue(warnEntries[1].message.contains("reason=EXCESSIVE_RESOURCE_USAGE(9)"))
        assertTrue(warnEntries[1].message.contains("subreason=25"))
        assertTrue(warnEntries[1].message.contains("rss=192000KB"))
        assertTrue(warnEntries[1].message.contains("excessive cpu usage"))

        val diskLog = diagnostics.read()
        assertTrue(diskLog.contains("W/${CrashAndExitRecorder.EXIT_TAG}"))

        // Second run with the same history must not duplicate entries.
        val recordedSecond = CrashAndExitRecorder.recordNewAbnormalExits(
            records = exits,
            markerFile = marker,
            diagnostics = diagnostics,
            logs = logs,
        )
        assertEquals(0, recordedSecond)
        assertEquals(2, logs.entries.value.count { it.level == LogEntry.Level.Warn })
    }

    @Test
    fun `isAbnormalExit filters normal exits and accepts memory limiter and described OTHER`() {
        fun rec(reason: Int, desc: String? = null) = CrashAndExitRecorder.ProcessExitRecord(
            timestampMillis = 1L,
            pid = 1,
            reason = reason,
            status = 0,
            importance = 400,
            rssKb = 100L,
            pssKb = 80L,
            description = desc,
        )

        assertTrue(CrashAndExitRecorder.isAbnormalExit(rec(CrashAndExitRecorder.REASON_CRASH)))
        assertTrue(CrashAndExitRecorder.isAbnormalExit(rec(CrashAndExitRecorder.REASON_CRASH_NATIVE)))
        assertTrue(CrashAndExitRecorder.isAbnormalExit(rec(CrashAndExitRecorder.REASON_ANR)))
        assertTrue(CrashAndExitRecorder.isAbnormalExit(rec(CrashAndExitRecorder.REASON_EXCESSIVE_RESOURCE_USAGE)))
        assertTrue(CrashAndExitRecorder.isAbnormalExit(rec(CrashAndExitRecorder.REASON_LOW_MEMORY)))
        assertTrue(CrashAndExitRecorder.isAbnormalExit(rec(CrashAndExitRecorder.REASON_MEMORY_LIMITER)))
        assertTrue(CrashAndExitRecorder.isAbnormalExit(rec(CrashAndExitRecorder.REASON_OTHER, "killed by policy")))
        assertFalse(CrashAndExitRecorder.isAbnormalExit(rec(CrashAndExitRecorder.REASON_OTHER, "   ")))
        assertFalse(CrashAndExitRecorder.isAbnormalExit(rec(1 /* REASON_EXIT_SELF */, "normal")))
        assertFalse(CrashAndExitRecorder.isAbnormalExit(rec(10 /* REASON_USER_REQUESTED */, "swipe")))
    }
}
