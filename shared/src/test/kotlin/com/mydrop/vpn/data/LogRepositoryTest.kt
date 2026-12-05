package com.mydrop.vpn.data

import com.mydrop.vpn.core.model.LogEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LogRepositoryTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class TestStrings : Strings() {
        override fun get(id: Int, vararg formatArgs: Any): String = "res#$id(${formatArgs.joinToString(",")})"
        override fun plural(id: Int, count: Int): String = "$count"
    }

    @Test
    fun `restarting LogRepository preloads persisted diagnostic tail and skips trace lines`() {
        val diagnostics = DiagnosticLog(
            directory = folder.root,
            enabled = true,
            name = "yumi.log",
            maxBytes = 64 * 1024L,
        )
        val firstSession = LogRepository(TestStrings(), diagnostics)
        firstSession.info("vpn started")
        firstSession.trace("YumiFailover", "trace-only probe line")
        firstSession.warn("server hiccup")
        firstSession.error("unexpected tunnel drop")
        // Foreign tag entry written directly to disk (e.g. by CrashAndExitRecorder).
        diagnostics.write('W', "YumiExit", "previous process exit: reason=EXCESSIVE_RESOURCE_USAGE(9)")

        // Simulate process restart: brand new LogRepository over the same DiagnosticLog file.
        val restarted = LogRepository(TestStrings(), diagnostics)
        val restored = restarted.entries.value
        assertEquals(4, restored.size)
        assertEquals(LogEntry.Level.Info, restored[0].level)
        assertEquals("vpn started", restored[0].message)
        assertEquals(LogEntry.Level.Warn, restored[1].level)
        assertEquals("server hiccup", restored[1].message)
        assertEquals(LogEntry.Level.Error, restored[2].level)
        assertEquals("unexpected tunnel drop", restored[2].message)
        assertEquals("YumiExit: previous process exit: reason=EXCESSIVE_RESOURCE_USAGE(9)", restored[3].message)

        // New live entries append after preloaded history in chronological order.
        restarted.info("reconnected")
        assertEquals(5, restarted.entries.value.size)
        assertEquals("reconnected", restarted.entries.value.last().message)
    }

    @Test
    fun `preload respects capacity and clear empties both RAM and disk`() {
        val diagnostics = DiagnosticLog(
            directory = folder.root,
            enabled = true,
            name = "yumi.log",
            maxBytes = 64 * 1024L,
        )
        repeat(20) { i ->
            diagnostics.write('I', "Yumi", "line-$i")
        }

        val repo = LogRepository(TestStrings(), diagnostics, capacity = 5)
        assertEquals(5, repo.entries.value.size)
        assertEquals(listOf("line-15", "line-16", "line-17", "line-18", "line-19"), repo.entries.value.map { it.message })

        repo.clear()
        assertTrue(repo.entries.value.isEmpty())
        assertTrue(diagnostics.read().isEmpty())

        val afterClear = LogRepository(TestStrings(), diagnostics, capacity = 5)
        assertTrue(afterClear.entries.value.isEmpty())
    }
}
