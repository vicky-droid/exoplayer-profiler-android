package com.exoplayerprofiler.internal.sink

import com.exoplayerprofiler.internal.Health

import android.util.Log
import androidx.media3.common.util.UnstableApi
import com.exoplayerprofiler.internal.json.EventJsonWriter
import com.exoplayerprofiler.internal.model.Aggregates
import com.exoplayerprofiler.internal.model.SchemaV3Event
import com.exoplayerprofiler.internal.model.SessionHeader
import com.exoplayerprofiler.internal.redact.Redactor
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * File sink for the playback profiler. Buffers events during the session and
 * writes a final redacted session.json at session end.
 *
 * Files per session (in appContext.filesDir/playback_profiler/):
 *   - session_<yyyyMMdd_HHmmss>_<id8>.ndjson  (first line = header)
 *   - session_<yyyyMMdd_HHmmss>_<id8>.json    (final, at session end)
 *   - journal_<millis>_<id8>.journal          (while the session runs; every stored event, in arrival
 *                                              order. Deleted once the session is written. If the app
 *                                              stops before the session ends, [SessionJournal] rebuilds
 *                                              the session from it on the next start.)
 *
 * The redacted sink writes the `.json` and `.ndjson` pair and never contains a raw URI. A raw sink
 * ([redacted] false) writes the same pair with the `.raw` suffix, keeps the unredacted URIs and
 * marks the session header as not redacted. The raw sink is only created for a debuggable build
 * that uploads to this machine, so a token never leaves the device.
 */
@UnstableApi
internal class FileSink(
    private val filesDir: File,
    private val redacted: Boolean = true,
    private val maxEvents: Int = 10_000,
    /** False for the raw sink: the redacted sink owns the journal, so a session is recovered once. */
    private val journalEnabled: Boolean = true,
) : EventSink {

    /** Receives the same event and session JSON that is written to the files. */
    interface OutputListener {
        fun onEventJson(eventJson: String)
        fun onSessionJson(sessionId: String, sessionJson: String)
    }

    @Volatile var outputListener: OutputListener? = null

    private var sessionHeader: SessionHeader? = null
    // (tMs, line) pairs. Some events are produced off the player thread (for example the device
    // capability probe), so arrival order is not timeline order; the file is sorted by tMs on write.
    private val eventLines = java.util.concurrent.ConcurrentLinkedQueue<Pair<Long, String>>()
    // Only the writer thread touches these fields.
    private var storedEvents = 0
    private var capDropped = 0
    private val aggregates = AggregateTracker()
    private var journal: BufferedWriter? = null
    private var journalFile: File? = null
    private var journalFailures = 0
    private var journalDisabled = false
    // False from a SessionEnded event until the next SessionStarted. The sink starts open, so a sink that
    // never sees SessionStarted still records its events.
    private var sessionOpen = true
    // Events that arrived outside a session, reported in the next session's header (outOfSessionEvents).
    private var pendingOutOfSession = 0

    override fun onEvent(event: SchemaV3Event) {
        try {
            val isStart = event.category == "SESSION" && event.event == "SessionStarted"
            val isEnd = event.category == "SESSION" && event.event == "SessionEnded"
            if (isStart) sessionOpen = true
            if (!sessionOpen) {
                // After a session's end marker and before the next start: not part of any session (C3).
                pendingOutOfSession++
                return
            }
            val json = EventJsonWriter.eventToJson(event, includeRaw = !redacted)
            // Apply token redaction to ensure no raw token leaks into file sinks
            val lineToWrite = if (redacted) Redactor.redactTokens(json) else json
            if (storedEvents < maxEvents) {
                eventLines.add(event.tMs to lineToWrite)
                storedEvents++
                appendJournal(lineToWrite)
            } else {
                // Over the per-session cap: not written to the file, counted in the header.
                capDropped++
            }
            try { outputListener?.onEventJson(lineToWrite) } catch (e: Exception) { Health.record("FileSink.listener.onEvent", e, Health.Kind.SINK) }
            aggregates.track(event.category, event.event, json)
            if (isEnd) sessionOpen = false
        } catch (e: Exception) {
            Health.record("FileSink.onEvent", e)
        }
    }

    override fun onSessionEnded(sessionId: String, eventCount: Int, header: SessionHeader?) {
        sessionHeader = header
        var wroteSession = false
        try {
            val rawHdr = header ?: return
            // The header count must match the events actually written, including SessionEnded.
            // Stable sort keeps arrival order for events with equal timestamps.
            val ordered = eventLines.sortedBy { it.first }.map { it.second }
            // droppedEvents = queue overflow reported by the engine + events over the cap here.
            // cappedEventsCounted: events past the per-session cap. They are not in the file but are in the aggregates.
            // outOfSessionEvents: events that arrived between the previous session's end and this session's start.
            val counted = rawHdr.copy(
                eventCount = ordered.size,
                droppedEvents = rawHdr.droppedEvents + capDropped,
                cappedEventsCounted = capDropped,
                outOfSessionEvents = pendingOutOfSession,
            )
            val hdr = if (redacted) counted.copy(redacted = true) else counted.copy(redacted = false)
            val suffix = if (redacted) "" else ".raw"
            val json = SessionFiles.write(filesDir, hdr, ordered, aggregates.snapshot(), suffix)
            wroteSession = true
            try { outputListener?.onSessionJson(hdr.sessionId, json) } catch (e: Exception) { Health.record("FileSink.listener.onSession", e, Health.Kind.SINK) }
            Log.d("PlaybackProfiler", "FileSink: wrote session ${hdr.sessionId.take(8)} (${ordered.size} events)")
        } catch (e: Exception) {
            Health.record("FileSink.onSessionEnded", e)
        } finally {
            // The journal is only needed until the session is written. If writing failed, keep it so
            // the session can be recovered on the next start.
            closeJournal(keepFile = !wroteSession)
            resetJournalState()
            pendingOutOfSession = 0
            // One file per playback session: the next session must start with an empty buffer.
            eventLines.clear()
            storedEvents = 0
            capDropped = 0
            aggregates.reset()
        }
    }

    override fun close() {
        sessionHeader = null
        // A session still running keeps its journal, so it can be recovered after a restart.
        closeJournal(keepFile = true)
        resetJournalState()
        pendingOutOfSession = 0
        sessionOpen = true
        eventLines.clear()
        storedEvents = 0
        capDropped = 0
        aggregates.reset()
    }

    private companion object {
        /** Journal writes that fail in one session before journaling stops for that session. */
        const val MAX_JOURNAL_FAILURES = 3
    }

    private fun appendJournal(line: String) {
        if (journalDisabled || !journalEnabled) return
        try {
            val writer = journal ?: openJournal().also { journal = it }
            writer.write(line)
            writer.newLine()
            // Flushed per event so a force-stop loses at most the event being written.
            writer.flush()
        } catch (e: Exception) {
            journalFailures++
            Health.record("FileSink.journal", e)
            // Logged once per session, then journaling stops after a few failures: a full disk must not
            // cost a log line and a failed write per event.
            if (journalFailures == 1) Log.w("PlaybackProfiler", "Journal write failed: ${e.javaClass.simpleName}")
            if (journalFailures >= MAX_JOURNAL_FAILURES) {
                Log.w("PlaybackProfiler", "Journal disabled for this session after $journalFailures failures")
                journalDisabled = true
                closeJournal(keepFile = true)
            }
        }
    }

    private fun openJournal(): BufferedWriter {
        filesDir.mkdirs()
        val file = File(filesDir, "${SessionJournal.PREFIX}${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}${SessionJournal.SUFFIX}")
        journalFile = file
        val stream = FileOutputStream(file, true)
        // The lock is held until the stream closes. Recovery in another process skips a journal that is
        // still locked, so a live session is never rebuilt from its partial journal. A null result means
        // another holder has the lock; journaling continues either way.
        try { stream.channel.tryLock() } catch (_: Exception) {}
        return BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8))
    }

    private fun resetJournalState() {
        journalFailures = 0
        journalDisabled = false
    }

    private fun closeJournal(keepFile: Boolean) {
        try { journal?.close() } catch (_: Exception) {}
        if (!keepFile) journalFile?.delete()
        journal = null
        journalFile = null
    }
}

/**
 * Writes one session as the `.ndjson` (header first) and final `.json` files. Shared by [FileSink] and
 * [SessionJournal] so a recovered session has exactly the same layout as a normal one.
 */
@UnstableApi
internal object SessionFiles {

    /** Base name shared by the `.ndjson` and `.json` files of one session. */
    fun baseName(startedAtEpochMs: Long, sessionId: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(startedAtEpochMs))
        return "session_${stamp}_${sessionId.take(8)}"
    }

    /** Writes both files and returns the final session JSON. */
    fun write(
        filesDir: File,
        hdr: SessionHeader,
        ordered: List<String>,
        aggregates: Aggregates,
        suffix: String,
    ): String {
        val baseName = baseName(hdr.startedAtEpochMs, hdr.sessionId)

        // Write NDJSON file (first line = header)
        val ndjsonFile = File(filesDir, "$baseName$suffix.ndjson")
        ndjsonFile.parentFile?.mkdirs()
        writeAtomically(ndjsonFile) { tmp ->
            tmp.bufferedWriter().use { out ->
                out.write(EventJsonWriter.headerToJson(hdr))
                out.newLine()
                for (line in ordered) {
                    out.write(line)
                    out.newLine()
                }
            }
        }

        // Write final session.json
        val json = StringBuilder()
        json.append("{")
        json.append("\"schemaVersion\":3,")
        json.append("\"session\":")
        json.append(EventJsonWriter.headerToJson(hdr))
        json.append(",\"events\":[")
        json.append(ordered.joinToString(","))
        json.append("],\"aggregates\":")
        json.append(EventJsonWriter.aggregatesToJson(aggregates))
        // Compute hash over everything except the hash field
        val payloadWithoutHash = json.toString()
        val hash = sha256First12(payloadWithoutHash)
        json.append(",\"hash\":\"")
        json.append(hash)
        json.append("\"}")

        val finalFile = File(filesDir, "$baseName$suffix.json")
        writeAtomically(finalFile) { tmp -> tmp.writeText(json.toString()) }
        return json.toString()
    }

    /**
     * Writes [target] through a temporary file and renames it into place, so a crash or a full
     * disk never leaves a truncated session file under the final name. The temporary file is
     * removed on failure and the exception is rethrown to the caller.
     */
    private fun writeAtomically(target: File, write: (File) -> Unit) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            write(tmp)
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) throw java.io.IOException("rename failed for ${target.name}")
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun sha256First12(input: String): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(input.toByteArray(Charsets.UTF_8))
            hash.joinToString("") { "%02x".format(it) }.substring(0, 12)
        } catch (e: Exception) {
            Health.record("FileSink.sha256", e)
            ""
        }
    }
}
