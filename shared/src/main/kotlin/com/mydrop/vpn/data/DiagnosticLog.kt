package com.mydrop.vpn.data

import com.mydrop.vpn.core.model.LogEntry
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * The journal, on disk.
 *
 * The in-memory journal dies with the process and holds two thousand lines, which is fine for
 * looking at something that just happened and useless for the failures that matter: a tunnel that
 * dropped twenty minutes ago, a handover that happened while the screen was off, anything at all
 * after Android has killed and restarted the service. Reading it over `adb` does not help either —
 * the device's own logcat ring is shared with the whole system and can be flushed by an unrelated
 * component logging a few hundred lines a second, which is exactly how the evidence for one
 * Wi-Fi handover was lost while it was being collected.
 *
 * So: append to a file, rotate it, and let somebody pull it afterwards.
 *
 * **What these lines carry.** Server addresses, the domains requests were made to, the shape of
 * somebody's browsing; [LogRepository] keeps its own ring in memory for exactly that reason. This
 * used to be written in debug builds alone on the strength of it — until the bug reports made the
 * case the other way: a release build that keeps nothing has nobody to blame but itself when a
 * fault from four in the morning cannot be described.
 *
 * So it is written everywhere now, and the containment is where it always should have been rather
 * than in the build type: the app's private directory, which no other app can read; a cap, so it
 * cannot grow without end; and no way out of the phone except its owner saving it and sending it
 * somewhere deliberately. [AppContainer] holds the caps, and the release one is the smaller.
 */
class DiagnosticLog(
    directory: File,
    private val enabled: Boolean,
    /**
     * Which file this instance owns.
     *
     * A second one is kept for the lines of leaked cores — see [CORES_FILE_NAME]. The point of a
     * separate file is that the main journal is the thing being drowned: a leak writes hundreds of
     * lines a second, so the record of it cannot live in the ring it is overflowing.
     */
    name: String = FILE_NAME,
    private val maxBytes: Long = MAX_BYTES,
) {

    private val file = File(directory, name)
    private val previous = File(directory, "$name.1")
    private val lock = Any()

    /**
     * Only ever touched under [lock].
     *
     * `SimpleDateFormat` keeps a mutable `Calendar` and digit buffer inside it, and this one used to
     * be called *before* the lock was taken. Every journal line in the process comes through here —
     * the main thread, the IO pool, and Go threads delivering the core's own lines through JNI — and
     * a Doze maintenance window or a wake-up is exactly when all of them write at once. Two
     * concurrent `format` calls corrupt each other and throw (`ArrayIndexOutOfBoundsException`,
     * `NumberFormatException`), and nothing above this method catches it: on a coroutine that is an
     * uncaught crash, on a Go thread it is a pending JNI exception and a `SIGABRT`. Either way the
     * process died writing the line that would have explained why.
     */
    private val timestamps = SimpleDateFormat(TIMESTAMP_PATTERN, Locale.US)

    /** Where to find it: `adb shell run-as <package> cat files/diagnostics/yumi.log`. */
    val path: String get() = file.absolutePath

    fun write(level: Char, tag: String, message: String) {
        if (!enabled) return
        // All of it inside the lock and the catch, the formatting included — see [timestamps].
        synchronized(lock) {
            runCatching {
                val line = "${timestamps.format(Date())} $level/$tag $message\n"
                file.parentFile?.mkdirs()
                // Rotated before the write rather than after, so the cap is a cap: checking
                // afterwards lets one long line push the file past it and leaves it there.
                if (file.length() > maxBytes) {
                    previous.delete()
                    file.renameTo(previous)
                }
                file.appendText(line)
            }
            // Deliberately silent on failure. This is a diagnostic; a full disk or a locked file
            // must not take down the thing it is diagnosing, and there is nowhere to report it
            // that would not be this same file.
        }
    }

    /**
     * The last journal lines on disk, parsed back into entries, for the screen to start from.
     *
     * The in-memory journal dies with the process, and the process dying is exactly when somebody
     * opens the logs screen next: a crash, an OS kill overnight, a restart by `START_STICKY`. The
     * file kept everything up to the moment of death and the screen showed an empty list over it.
     *
     * Reads only the tail — at most [maxBytes], seeking rather than reading a twenty-five megabyte
     * file from the start — so it is cheap enough to run while the app starts. Trace lines are left
     * out, as they are from the screen when written live. A line without a timestamp is a
     * continuation of the one before it (a stack trace, a multi-line core message) and is folded
     * into it rather than dropped.
     *
     * Never throws: a journal that cannot be read is an empty one.
     */
    fun readRecentEntries(
        maxEntries: Int = 500,
        maxBytes: Long = 256 * 1024L,
        nowMillis: Long = System.currentTimeMillis(),
    ): List<LogEntry> = runCatching {
        if (maxEntries <= 0 || maxBytes <= 0L) return@runCatching emptyList()
        val text = synchronized(lock) { readTail(maxBytes) }
        if (text.isEmpty()) return@runCatching emptyList()
        parseEntries(text, maxEntries, nowMillis)
    }.getOrDefault(emptyList())

    /** The last [maxBytes] of both halves together, oldest first, starting on a whole line. */
    private fun readTail(maxBytes: Long): String {
        val budget = maxBytes.coerceAtMost(MAX_TAIL_BYTES)
        val currentLength = if (file.isFile) file.length() else 0L
        val fromCurrent = minOf(currentLength, budget)
        val fromPrevious = if (fromCurrent < budget && previous.isFile) {
            minOf(previous.length(), budget - fromCurrent)
        } else {
            0L
        }
        val out = ByteArrayOutputStream((fromPrevious + fromCurrent).toInt())
        var truncated = false
        if (fromPrevious > 0L) {
            truncated = readLast(previous, fromPrevious, out)
        } else if (fromCurrent > 0L) {
            truncated = currentLength > fromCurrent
        }
        if (fromCurrent > 0L) {
            val cut = readLast(file, fromCurrent, out)
            if (fromPrevious == 0L) truncated = cut
        }
        val text = out.toString(Charsets.UTF_8.name())
        // A seek lands mid-line, and possibly mid-character: the partial first line goes.
        return if (truncated) text.substringAfter('\n', "") else text
    }

    /** Appends the last [count] bytes of [source] to [out]; true when that cut the file short. */
    private fun readLast(source: File, count: Long, out: ByteArrayOutputStream): Boolean {
        RandomAccessFile(source, "r").use { raf ->
            val length = raf.length()
            val take = minOf(count, length)
            raf.seek(length - take)
            val buffer = ByteArray(take.toInt())
            raf.readFully(buffer)
            out.write(buffer)
            return length > take
        }
    }

    /** Not thread-safe on its own; only called from [readRecentEntries]. */
    private fun parseEntries(text: String, maxEntries: Int, nowMillis: Long): List<LogEntry> {
        val parser = SimpleDateFormat("yyyy-$TIMESTAMP_PATTERN", Locale.US).apply { isLenient = false }
        val year = Calendar.getInstance().apply { timeInMillis = nowMillis }
            .get(Calendar.YEAR)
        val entries = ArrayDeque<LogEntry>()
        // Whether the last line seen with a timestamp was kept, so its continuations follow it.
        var lastKept = false

        for (raw in text.lineSequence()) {
            if (raw.isEmpty()) continue
            val parsed = parseLine(raw, parser, year, nowMillis)
            if (parsed == null) {
                if (lastKept && entries.isNotEmpty()) {
                    val last = entries.removeLast()
                    // Bounded, so one enormous dump cannot become one enormous entry.
                    val joined = if (last.message.length < MAX_CONTINUATION_CHARS) {
                        last.message + "\n" + raw
                    } else {
                        last.message
                    }
                    entries.addLast(last.copy(message = joined))
                }
                continue
            }
            lastKept = parsed !== SKIPPED
            if (!lastKept) continue
            entries.addLast(parsed)
            while (entries.size > maxEntries) entries.removeFirst()
        }
        return entries.toList()
    }

    /** One line, or null when it is not a journal line, or [SKIPPED] for a trace line. */
    private fun parseLine(line: String, parser: SimpleDateFormat, year: Int, nowMillis: Long): LogEntry? {
        // "MM-dd HH:mm:ss.SSS L/Tag message"
        if (line.length < TIMESTAMP_LENGTH + 4) return null
        if (line[TIMESTAMP_LENGTH] != ' ' || line[TIMESTAMP_LENGTH + 2] != '/') return null
        val stamp = line.substring(0, TIMESTAMP_LENGTH)
        val level = when (line[TIMESTAMP_LENGTH + 1]) {
            'T' -> return SKIPPED
            'D' -> LogEntry.Level.Debug
            'I' -> LogEntry.Level.Info
            'W' -> LogEntry.Level.Warn
            'E' -> LogEntry.Level.Error
            else -> return null
        }
        var millis = parseTimestamp("$year-$stamp", parser)
        // The file carries no year. A line "from the future" (or Feb 29 in a non-leap year) was
        // written last year — a journal that spans New Year's Eve.
        if (millis == null || millis - nowMillis > FUTURE_TOLERANCE_MILLIS) {
            millis = parseTimestamp("${year - 1}-$stamp", parser) ?: return null
        }
        val rest = line.substring(TIMESTAMP_LENGTH + 3)
        val space = rest.indexOf(' ')
        val tag = if (space < 0) rest else rest.substring(0, space)
        val message = if (space < 0) "" else rest.substring(space + 1)
        // The journal's own lines carry the tag "Yumi"; anything else (a crash record, a coroutine
        // failure) keeps its tag so the screen can say where it came from.
        val shown = if (tag == JOURNAL_TAG) message else "$tag: $message"
        return LogEntry(millis, level, shown)
    }

    private fun parseTimestamp(candidate: String, parser: SimpleDateFormat): Long? {
        val pos = ParsePosition(0)
        val date = parser.parse(candidate, pos) ?: return null
        return if (pos.index == candidate.length) date.time else null
    }

    /** Both halves, oldest first, for whoever is reading it off the device. */
    fun read(): String = synchronized(lock) {
        buildString {
            runCatching { if (previous.isFile) append(previous.readText()) }
            runCatching { if (file.isFile) append(file.readText()) }
        }
    }

    fun clear() = synchronized(lock) {
        runCatching { file.delete() }
        runCatching { previous.delete() }
        Unit
    }

    internal companion object {
        const val FILE_NAME = "yumi.log"

        /**
         * The lines of cores that should no longer exist, kept apart from everything else.
         *
         * Smaller than the main journal on purpose: it holds one kind of line, it only fills while
         * a fault is happening, and it is worth nothing if the fault's own noise rotates it away.
         */
        const val CORES_FILE_NAME = "yumi-cores.log"

        /**
         * Two of these at most, so the whole thing is bounded at fifty megabytes.
         *
         * Four used to be the bound, and four megabytes is not a night. Measured on a phone: two
         * megabytes rotated away in three minutes of ordinary evening use — the core logs a line
         * per connection and one video app produced eighteen hundred of them — so a fault that
         * happened while somebody slept was already overwritten by the time they woke up and said
         * so. A log that cannot hold the interval between noticing a problem and being asked about
         * it is not a diagnostic.
         *
         * Fifty is affordable on a phone being debugged, and because the quiet case is the one
         * that matters: with the screen off the core writes almost nothing, so a night costs
         * kilobytes. The cap exists for the loud case.
         *
         * [read] concatenates both halves into one string and has no caller inside the app; if one
         * ever appears, it must stream instead — fifty megabytes of UTF-16 is a hundred in memory.
         */
        const val MAX_BYTES = 25L * 1024 * 1024

        /**
         * The same bound for everybody else: sixteen megabytes across the two halves.
         *
         * Fifty is a debugging expense, agreed to by whoever installed a debug build; it is not
         * something to take from the storage of somebody who only wanted a VPN. Sixteen still
         * covers the case the journal exists for — an evening's ordinary use, or a whole night
         * with the screen off — and gives up only the loudest hours, which are also the ones where
         * the interesting line is a minute old rather than eight hours old.
         */
        const val RELEASE_MAX_BYTES = 8L * 1024 * 1024

        private const val TIMESTAMP_PATTERN = "MM-dd HH:mm:ss.SSS"
        private const val TIMESTAMP_LENGTH = TIMESTAMP_PATTERN.length
        private const val JOURNAL_TAG = "Yumi"
        private const val MAX_CONTINUATION_CHARS = 8_192
        private const val FUTURE_TOLERANCE_MILLIS = 24L * 60 * 60 * 1000
        private const val MAX_TAIL_BYTES = 4L * 1024 * 1024
        private val SKIPPED = LogEntry(0L, LogEntry.Level.Trace, "")
    }
}
