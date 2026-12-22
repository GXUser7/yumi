package com.mydrop.vpn.data

import com.mydrop.vpn.core.model.LogEntry
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The journal on disk, now that it is written in release builds too.
 *
 * It used to run only on the phone of whoever was debugging, where a mistake in it costs one
 * person an afternoon. It now runs on everybody's, and the two promises it makes there — that it
 * stays inside its cap, and that clearing it clears it — are the ones worth pinning down.
 */
class DiagnosticLogTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun journal(maxBytes: Long = 1024L) = DiagnosticLog(
        directory = folder.root,
        enabled = true,
        name = "test.log",
        maxBytes = maxBytes,
    )

    @Test
    fun `a line written comes back out`() {
        journal().write('I', "Yumi", "tunnel up")

        assertTrue(File(folder.root, "test.log").readText().contains("I/Yumi tunnel up"))
    }

    @Test
    fun `a disabled journal writes nothing at all`() {
        DiagnosticLog(folder.root, enabled = false, name = "test.log").write('I', "Yumi", "x")

        assertFalse(File(folder.root, "test.log").exists())
    }

    /**
     * The cap is the reason this is affordable on somebody else's phone, so it is the cap that is
     * tested rather than the rotation: two halves of a hundred bytes each may never become three.
     */
    @Test
    fun `the journal stays within two halves of its cap`() {
        val log = journal(maxBytes = 100L)
        repeat(500) { log.write('I', "Yumi", "line $it, long enough to push the file over its cap") }

        val halves = folder.root.listFiles().orEmpty().filter { it.name.startsWith("test.log") }
        assertEquals(listOf("test.log", "test.log.1"), halves.map { it.name }.sorted())
        // A rotation happens on the write *after* the cap is passed, so one line may sit above it.
        assertTrue(halves.sumOf { it.length() } < 100L * 2 + 200L)
    }

    /** Both halves, because the half somebody wanted gone is usually the older one. */
    @Test
    fun `clear empties the rotated half as well as the live one`() {
        val log = journal(maxBytes = 100L)
        repeat(50) { log.write('I', "Yumi", "line $it, long enough to push the file over its cap") }
        assertTrue(File(folder.root, "test.log.1").isFile)

        log.clear()

        assertFalse(File(folder.root, "test.log").exists())
        assertFalse(File(folder.root, "test.log.1").exists())
    }

    /** Oldest first, which is the order the save button hands the two halves over in. */
    @Test
    fun `read returns the rotated half before the live one`() {
        val log = journal(maxBytes = 60L)
        log.write('I', "Yumi", "the older line, long enough on its own to fill the whole cap")
        log.write('I', "Yumi", "the newer line")

        val text = log.read()
        assertTrue(text.indexOf("older") < text.indexOf("newer"))
    }

    @Test
    fun `concurrent writes across many threads never throw or corrupt timestamps`() {
        val log = journal(maxBytes = 256 * 1024L)
        val threadCount = 12
        val perThread = 200
        val start = CountDownLatch(1)
        val done = CountDownLatch(threadCount)
        val errors = CopyOnWriteArrayList<Throwable>()

        repeat(threadCount) { t ->
            Thread {
                try {
                    start.await()
                    repeat(perThread) { i ->
                        log.write('I', "Yumi", "thread=$t seq=$i")
                    }
                } catch (e: Throwable) {
                    errors += e
                } finally {
                    done.countDown()
                }
            }.start()
        }

        start.countDown()
        assertTrue("threads timed out", done.await(15, TimeUnit.SECONDS))
        assertTrue("unexpected exceptions during concurrent write: $errors", errors.isEmpty())

        val entries = log.readRecentEntries(maxEntries = threadCount * perThread + 10, maxBytes = 512 * 1024L)
        assertEquals(threadCount * perThread, entries.size)
        assertTrue(entries.all { it.level == LogEntry.Level.Info && it.message.startsWith("thread=") })
    }

    @Test
    fun `readRecentEntries skips trace lines, preserves foreign tags, and folds continuations`() {
        val log = journal(maxBytes = 64 * 1024L)
        log.write('I', "Yumi", "tunnel up")
        log.write('T', "YumiFailover", "probe details\n  trace continuation")
        log.write('W', "YumiExit", "previous process exit: reason=EXCESSIVE_RESOURCE_USAGE(9)")
        log.write('E', "YumiCrash", "uncaught exception on thread=main:\njava.lang.IllegalStateException: boom\n\tat Foo.bar(Foo.kt:1)")
        log.write('D', "Yumi", "debug note")

        val entries = log.readRecentEntries(maxEntries = 10)
        assertEquals(4, entries.size)
        assertEquals(LogEntry.Level.Info, entries[0].level)
        assertEquals("tunnel up", entries[0].message)

        assertEquals(LogEntry.Level.Warn, entries[1].level)
        assertEquals("YumiExit: previous process exit: reason=EXCESSIVE_RESOURCE_USAGE(9)", entries[1].message)

        assertEquals(LogEntry.Level.Error, entries[2].level)
        assertTrue(entries[2].message.startsWith("YumiCrash: uncaught exception on thread=main:"))
        assertTrue(entries[2].message.contains("java.lang.IllegalStateException: boom"))
        assertTrue(entries[2].message.contains("at Foo.bar(Foo.kt:1)"))

        assertEquals(LogEntry.Level.Debug, entries[3].level)
        assertEquals("debug note", entries[3].message)
    }

    @Test
    fun `readRecentEntries reads tail across rotated halves and caps maxEntries and maxBytes`() {
        val log = journal(maxBytes = 200L)
        repeat(40) { i ->
            log.write('I', "Yumi", "entry-$i padding-payload-to-trigger-rotation")
        }
        assertTrue(File(folder.root, "test.log.1").isFile)

        val limitedByEntries = log.readRecentEntries(maxEntries = 3, maxBytes = 64 * 1024L)
        assertEquals(3, limitedByEntries.size)
        assertTrue(limitedByEntries[0].message.startsWith("entry-37"))
        assertTrue(limitedByEntries[1].message.startsWith("entry-38"))
        assertTrue(limitedByEntries[2].message.startsWith("entry-39"))

        // Seeking into the tail drops any partial first line and returns only whole recent lines.
        val limitedByBytes = log.readRecentEntries(maxEntries = 100, maxBytes = 160L)
        assertTrue(limitedByBytes.isNotEmpty())
        assertTrue(limitedByBytes.last().message.startsWith("entry-39"))
    }

    @Test
    fun `readRecentEntries wraps future dates across New Year Eve to the previous year`() {
        val file = File(folder.root, "test.log")
        // Pin "now" to Jan 1 so adding days never crosses Dec 31 and breaks in late December.
        val nowCal = Calendar.getInstance().apply {
            set(2027, Calendar.JANUARY, 1, 0, 5, 0)
            set(Calendar.MILLISECOND, 0)
        }
        file.writeText("12-31 23:59:50.000 W/Yumi rolled over line\n")

        val entries = journal().readRecentEntries(nowMillis = nowCal.timeInMillis)
        assertEquals(1, entries.size)
        val parsedCal = Calendar.getInstance().apply { timeInMillis = entries.single().timestampMillis }
        assertEquals(2026, parsedCal.get(Calendar.YEAR))
        assertEquals(Calendar.DECEMBER, parsedCal.get(Calendar.MONTH))
        assertEquals(31, parsedCal.get(Calendar.DAY_OF_MONTH))
    }

    @Test
    fun `readRecentEntries handles missing or corrupt files without throwing`() {
        assertTrue(journal().readRecentEntries().isEmpty())

        File(folder.root, "test.log").writeText("not a valid log line\n99-99 99:99:99.999 I/Yumi bad\n")
        assertTrue(journal().readRecentEntries().isEmpty())
    }
}
