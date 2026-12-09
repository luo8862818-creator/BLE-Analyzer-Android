package com.example.vs_sc.data.history

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.ble.hex
import com.example.vs_sc.domain.ParseTrace
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.Writer
import java.util.UUID

internal data class RecordingStatus(
    val id: String? = null,
    val startedAt: Long = 0,
    val endedAt: Long? = null,
    val accepting: Boolean = false,
    val finishing: Boolean = false,
    val offered: Long = 0,
    val written: Long = 0,
    val overflow: Long = 0,
    val traceDrops: Long = 0,
    val writeFailures: Long = 0,
    val pending: Int = 0,
    val peak: Int = 0,
    val bytes: Long = 0,
    val error: String? = null,
    val startedElapsedMillis: Long = 0,
    val endedElapsedMillis: Long? = null,
) {
    val complete get() = !accepting && !finishing && overflow == 0L && traceDrops == 0L &&
        writeFailures == 0L && offered == written
}

internal data class SavedRecording(val id: String, val recovered: Boolean)

internal class RawRecordingStore(
    private val root: File,
    private val segmentBytes: Long = 4L * 1024 * 1024,
    private val storageBytes: Long = 256L * 1024 * 1024,
) {
    private val json = GsonBuilder().serializeNulls().create()

    fun list(): List<SavedRecording> = root.listFiles().orEmpty()
        .filter { it.isDirectory && segments(it).isNotEmpty() }.sortedByDescending { it.name }
        .map { SavedRecording(it.name, !File(it, SUMMARY).isFile) }

    fun delete(recording: SavedRecording): Boolean {
        val directory = root.listFiles().orEmpty().firstOrNull { it.isDirectory && it.name == recording.id }
        return directory?.deleteRecursively() == true
    }

    fun export(saved: SavedRecording, writer: Writer) {
        val directory = File(root, saved.id)
        val files = segments(directory)
        if (files.isEmpty()) throw IOException("录制文件不存在")
        for (file in files) {
            file.useLines(Charsets.UTF_8) { lines ->
                lines.forEach { line ->
                    if (!saved.recovered || line.endsWith('}') &&
                        runCatching { JsonParser.parseString(line).isJsonObject }.getOrDefault(false)
                    ) writer.appendLine(line)
                }
            }
        }
        val summary = File(directory, SUMMARY)
        if (summary.isFile) writer.appendLine(summary.readText(Charsets.UTF_8).trimEnd())
        else writer.appendLine(json.toJson(mapOf("type" to "summary", "complete" to false, "recovered" to true)))
    }

    private fun segments(directory: File) = directory.listFiles().orEmpty()
        .filter { it.isFile && it.name.startsWith("packets-") && it.extension == "jsonl" }.sortedBy { it.name }

    fun open(id: String): SegmentWriter {
        val used = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val directory = File(root, id)
        if (list().size >= MAX_SESSIONS) throw IOException("录制会话数已达上限，请释放本地空间")
        if (used >= storageBytes) throw IOException("录制已达到存储上限")
        if (!directory.mkdirs()) throw IOException("无法创建录制目录")
        return SegmentWriter(directory, storageBytes - used)
    }

    inner class SegmentWriter(private val directory: File, private val budget: Long) : AutoCloseable {
        private var output: OutputStream? = null
        private var size = 0L
        private var index = 0
        var bytes = 0L
            private set

        fun append(values: Map<String, Any?>) {
            val line = (json.toJson(values) + "\n").toByteArray(Charsets.UTF_8)
            if (line.size > budget - bytes - SUMMARY_RESERVE) throw IOException("录制已达到存储上限")
            if (output == null || (size > 0 && size + line.size > segmentBytes)) {
                close()
                output = File(directory, "packets-${(++index).toString().padStart(6, '0')}.jsonl").outputStream().buffered()
                size = 0
            }
            output!!.write(line)
            size += line.size
            bytes += line.size
        }

        fun flush() = output?.flush()

        fun summarize(status: RecordingStatus) {
            val line = json.toJson(mapOf("type" to "summary", "complete" to status.complete, "recording" to status))
            val temp = File(directory, "$SUMMARY.tmp")
            if (line.toByteArray(Charsets.UTF_8).size > budget - bytes) throw IOException("录制已达到存储上限")
            temp.writeText(line, Charsets.UTF_8)
            if (!temp.renameTo(File(directory, SUMMARY))) throw IOException("无法保存录制摘要")
        }

        override fun close() {
            val stream = output
            output = null
            stream?.close()
        }
    }

    private companion object {
        const val SUMMARY = "summary.json"
        const val SUMMARY_RESERVE = 4_096
        const val MAX_SESSIONS = 128
    }
}

internal class RawRecorder(
    private val store: RawRecordingStore,
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val rawCapacity: Int = 2_048,
    private val traceCapacity: Int = 2_048,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
) {
    private sealed interface Entry {
        class Raw(val ad: Advertisement) : Entry
        class Trace(val sequence: Long, val data: ParseTrace) : Entry
        class Scan(val event: Map<String, Any?>) : Entry
    }

    private inner class Session {
        val startedAt = wallMillis()
        val id = "$startedAt-${UUID.randomUUID()}"
        val queue = Channel<Entry>(rawCapacity + traceCapacity)
        var rawPending = 0
        var tracePending = 0
        var tracing = 0
        var ignoreTraceReports = false
        var status = RecordingStatus(id, startedAt, accepting = true, startedElapsedMillis = elapsedMillis())
    }

    private val lock = Any()
    private val lifetime = SupervisorJob()
    private val scope = CoroutineScope(lifetime + dispatcher)
    private var active: Session? = null
    private val current = MutableStateFlow(RecordingStatus())
    val status = current.asStateFlow()
    private val saved = MutableStateFlow<List<SavedRecording>>(emptyList())
    val recordings = saved.asStateFlow()

    init {
        scope.launch { saved.value = store.list() }
    }

    fun start(): Boolean = synchronized(lock) {
        if (active != null) return@synchronized false
        val session = Session()
        active = session
        current.value = session.status
        scope.launch { write(session) }
        true
    }

    fun stop() = synchronized(lock) {
        val session = active?.takeIf { it.status.accepting } ?: return@synchronized
        session.status = session.status.copy(accepting = false, finishing = true, endedAt = wallMillis(),
            endedElapsedMillis = elapsedMillis())
        current.value = session.status
        closeIfDrained(session)
    }

    private fun closeIfDrained(session: Session) {
        if (!session.status.accepting && session.tracing == 0) session.queue.close()
    }

    fun receive(ad: Advertisement): ((ParseTrace) -> Unit)? = synchronized(lock) {
        val session = active?.takeIf { it.status.accepting } ?: return@synchronized null
        session.status = session.status.copy(offered = session.status.offered + 1)
        if (session.rawPending >= rawCapacity || !session.queue.trySend(Entry.Raw(ad)).isSuccess) {
            session.status = session.status.copy(overflow = session.status.overflow + 1)
            return@synchronized null
        }
        session.tracing++
        session.rawPending++
        updateDepth(session)
        val report: (ParseTrace) -> Unit = { trace ->
            synchronized(lock) {
                if (active === session && !session.ignoreTraceReports) {
                    offerTrace(session, Entry.Trace(ad.appSequence, trace))
                    session.tracing--
                    closeIfDrained(session)
                }
            }
        }
        report
    }

    fun scan(event: Map<String, Any?>) = synchronized(lock) {
        val session = active?.takeIf { it.status.accepting } ?: return@synchronized
        offerTrace(session, Entry.Scan(event))
    }

    private fun offerTrace(session: Session, entry: Entry) {
        if (session.tracePending < traceCapacity && session.queue.trySend(entry).isSuccess) {
            session.tracePending++
            updateDepth(session)
        } else {
            session.status = session.status.copy(traceDrops = session.status.traceDrops + 1)
        }
    }

    private fun updateDepth(session: Session) {
        val pending = session.rawPending + session.tracePending
        session.status = session.status.copy(pending = pending, peak = maxOf(session.status.peak, pending))
    }

    fun export(saved: SavedRecording, writer: Writer) = store.export(saved, writer)

    suspend fun delete(recording: SavedRecording): Boolean = withContext(dispatcher) {
        if (recording !in saved.value || !store.delete(recording)) return@withContext false
        val activeId = synchronized(lock) { active?.id }
        saved.value = store.list().filterNot { it.id == activeId }
        true
    }

    fun close() = synchronized(lock) {
        stop()
        active?.let {
            it.status = it.status.copy(traceDrops = it.status.traceDrops + it.tracing)
            it.ignoreTraceReports = true
            it.queue.close()
        }
        lifetime.complete()
    }

    private suspend fun write(session: Session) {
        var sink: RawRecordingStore.SegmentWriter? = null
        var sinceFlush = 0
        var rawSinceFlush = 0
        try {
            sink = store.open(session.id)
            for (entry in session.queue) {
                val empty = synchronized(lock) {
                    if (entry is Entry.Raw) session.rawPending-- else session.tracePending--
                    updateDepth(session)
                    session.status.pending == 0
                }
                sink.append(serialize(entry))
                if (entry is Entry.Raw) rawSinceFlush++
                if (++sinceFlush >= 32 || empty) {
                    sink.flush()
                    synchronized(lock) {
                        session.status = session.status.copy(
                            written = session.status.written + rawSinceFlush, bytes = sink.bytes,
                        )
                    }
                    sinceFlush = 0
                    rawSinceFlush = 0
                }
            }
            sink.close()
        } catch (error: IOException) {
            fail(session, error)
        }
        try {
            sink?.close()
            val final = synchronized(lock) { session.status.copy(finishing = false) }
            sink?.summarize(final)
        } catch (error: IOException) {
            fail(session, error)
        }
        saved.value = store.list()
        synchronized(lock) {
            session.status = session.status.copy(finishing = false)
            current.value = session.status
            active = null
        }
    }

    private fun fail(session: Session, error: IOException) = synchronized(lock) {
        val status = session.status
        session.status = status.copy(
            accepting = false, finishing = true, endedAt = status.endedAt ?: wallMillis(),
            endedElapsedMillis = status.endedElapsedMillis ?: elapsedMillis(),
            pending = 0, writeFailures = maxOf(1, status.offered - status.overflow - status.written),
            error = error.localizedMessage ?: "录制写入失败",
        )
        session.ignoreTraceReports = true
        session.queue.cancel()
    }

    fun snapshot(): RecordingStatus = synchronized(lock) {
        val snapshot = active?.status ?: current.value
        current.value = snapshot
        snapshot
    }

    private fun serialize(entry: Entry): Map<String, Any?> = when (entry) {
        is Entry.Raw -> entry.ad.let {
            mapOf(
                "type" to "advertisement", "appSequence" to it.appSequence, "deviceAddress" to it.address,
                "deviceName" to it.deviceName, "rssi" to it.rssi, "scanTimestampNanos" to it.scanTimestampNanos,
                "callbackElapsedNanos" to it.callbackElapsedNanos, "callbackWallTimeMillis" to it.callbackWallTimeMillis,
                "rawHex" to it.raw.hex(),
            )
        }
        is Entry.Trace -> entry.data.let {
            mapOf(
                "type" to "parse", "appSequence" to entry.sequence, "parseStatus" to it.status,
                "protocol" to it.protocol, "broadcastFormat" to it.format, "enqueueElapsedNanos" to it.enqueueNanos,
                "processStartElapsedNanos" to it.startNanos, "processEndElapsedNanos" to it.endNanos,
                "queueWaitMs" to it.startNanos?.let { start -> it.enqueueNanos?.let { entered -> (start - entered) / 1e6 } },
                "parseDurationMs" to it.endNanos?.let { end -> it.startNanos?.let { start -> (end - start) / 1e6 } },
            )
        }
        is Entry.Scan -> entry.event + ("type" to "scan")
    }
}
