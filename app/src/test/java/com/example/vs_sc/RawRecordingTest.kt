package com.example.vs_sc

import com.example.vs_sc.data.ble.Advertisement
import com.example.vs_sc.data.history.RawRecorder
import com.example.vs_sc.data.history.RawRecordingStore
import com.example.vs_sc.domain.ParseTrace
import com.google.gson.JsonParser
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.StringWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class RawRecordingTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun stopDrainsRawAndTraceThenExportsAllSegments() = runBlocking {
        val root = temp.newFolder()
        val store = RawRecordingStore(root, segmentBytes = 360)
        val recorder = RawRecorder(store)
        try {
            assertTrue(recorder.start())
            assertFalse(recorder.start())
            val reports = (1L..20).map { recorder.receive(packet(it))!! }
            recorder.scan(mapOf("event" to "STOP", "reason" to "后台停止扫描"))
            recorder.stop()
            assertNull(recorder.receive(packet(21)))
            reports.forEach { it(TRACE) }
            val status = withTimeout(5_000) { recorder.status.first { !it.finishing && it.endedAt != null } }
            assertEquals(20L, status.offered)
            assertEquals(20L, status.written)
            assertTrue(status.complete)
            assertTrue(File(root, status.id!!).listFiles()!!.count { it.extension == "jsonl" } > 1)
            val writer = StringWriter()
            recorder.export(recorder.recordings.value.single(), writer)
            val lines = writer.toString().lineSequence().filter { it.isNotBlank() }
                .map { JsonParser.parseString(it).asJsonObject }.toList()
            val raw = lines.filter { it["type"].asString == "advertisement" }
            assertEquals((1L..20).toList(), raw.map { it["appSequence"].asLong })
            assertTrue(raw.all { it["rawHex"].asString == "02 01 06 00 FF" })
            val traces = lines.filter { it["type"].asString == "parse" }
            assertEquals(raw.map { it["appSequence"] }, traces.map { it["appSequence"] })
            assertEquals(1.0, traces.first()["queueWaitMs"].asDouble, 0.0)
            assertEquals(1.0, traces.first()["parseDurationMs"].asDouble, 0.0)
            assertEquals("STOP", lines.single { it["type"].asString == "scan" }["event"].asString)
            assertTrue(lines.last()["complete"].asBoolean)
        } finally {
            recorder.close()
        }
    }

    @Test
    fun fullRawAndTraceQueuesReportDifferentLosses() = runBlocking {
        val executor = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val gate = CountDownLatch(1)
        executor.executor.execute { gate.await() }
        val recorder = RawRecorder(RawRecordingStore(temp.newFolder()), rawCapacity = 2, traceCapacity = 1, dispatcher = executor)
        try {
            recorder.start()
            recorder.receive(packet(1))!!(TRACE)
            recorder.receive(packet(2))!!(TRACE)
            assertNull(recorder.receive(packet(3)))
            val pending = recorder.snapshot()
            assertEquals(3, pending.pending)
            assertEquals(1L, pending.overflow)
            assertEquals(1L, pending.traceDrops)
            recorder.stop()
            gate.countDown()
            val saved = withTimeout(5_000) { recorder.status.first { !it.finishing && it.endedAt != null } }
            assertEquals(2L, saved.written)
            assertFalse(saved.complete)
        } finally {
            gate.countDown()
            recorder.close()
            executor.close()
        }
    }

    @Test
    fun storageCapAndUnwritableDirectoryFinishWithAnError() = runBlocking {
        val tooSmall = RawRecordingStore(temp.newFolder(), storageBytes = 4_100)
        val blocked = RawRecordingStore(temp.newFile())
        for (store in listOf(tooSmall, blocked)) {
            val recorder = RawRecorder(store)
            try {
                recorder.start()
                recorder.receive(packet(1))?.invoke(TRACE)
                recorder.stop()
                val status = withTimeout(5_000) { recorder.status.first { it.error != null && !it.finishing } }
                assertNotNull(status.error)
                assertTrue(status.writeFailures >= 1)
                assertFalse(status.complete)
            } finally {
                recorder.close()
            }
        }
    }

    @Test
    fun interruptedSessionExportsCompleteLinesAndMarksRecovery() {
        val root = temp.newFolder()
        val store = RawRecordingStore(root)
        val directory = File(root, "interrupted").apply { mkdir() }
        File(directory, "packets-000001.jsonl")
            .writeText("{\"rawHex\":\"02 01 06 00 FF\"}\n{\"rawHex\":\"partial }")
        val file = store.list().single()
        assertTrue(file.recovered)
        val writer = StringWriter()
        store.export(file, writer)
        val lines = writer.toString().lines().filter { it.isNotBlank() }.map { JsonParser.parseString(it).asJsonObject }
        assertEquals(2, lines.size)
        assertEquals("02 01 06 00 FF", lines.first()["rawHex"].asString)
        assertTrue(lines.last()["recovered"].asBoolean)
        assertFalse(lines.last()["complete"].asBoolean)
    }

    private fun packet(sequence: Long) = Advertisement("48:52:01:00:06:3D", -55, 10, 10,
        byteArrayOf(2, 1, 6, 0, -1), appSequence = sequence)

    private companion object {
        val TRACE = ParseTrace("SUCCESS", 2, "MANUFACTURER", 10_000_000, 11_000_000, 12_000_000)
    }
}
