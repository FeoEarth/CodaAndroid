// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

class DiagnosticLogTest {
    @Test fun lxConsoleStaysOutOfBusinessMessages() {
        val assets = java.io.File(System.getProperty("coda.projectDir", "."), "app/src/main/assets")
        val host = assets.resolve("lx-host.js").readText()
        assertFalse("Console messages must not be part of business IPC",
            "send('console'" in host || "send('log'" in host)
    }

    @get:Rule val files = TemporaryFolder()

    @After fun close() = CodaLogger.setMode(LogMode.OFF)

    private fun entry(index: Long = 1, detail: String = "") = LogEntry(
        System.currentTimeMillis(), LogModule.NETWORK, LogLevel.INFO, "http.response", index,
        "a".repeat(32), "b".repeat(16), "c".repeat(16), detail, 42L,
    )

    @Test fun disabledAndExceptionModeGateAllDiagnosticSources() {
        for (mode in listOf(LogMode.OFF, LogMode.ERRORS)) {
            CodaLogger.setMode(mode)
            assertFalse(CodaLogger.enabled())
            assertFalse(CodaLogger.enabled(LogLevel.WARN))
            assertEquals(mode == LogMode.ERRORS, CodaLogger.enabled(LogLevel.ERROR))
            LxTrace.record("private", "verify", "ok")
            assertTrue(CodaLogger.sourceHistory().isEmpty())
            PlaybackPerformance.startItem("private", 1)
            PlaybackPerformance.onReadBytes(PlaybackReadPath.Network, 100)
            assertNull(PlaybackPerformance.currentItem())
            assertEquals(0L, PlaybackPerformance.snapshot().networkBytes)
            assertFalse(PlaybackPerformance.onAudioOutput(4))
            if (mode == LogMode.OFF) {
                assertNull(CodaLogger.child())
                val neverReadStack = object : Throwable() {
                    override fun getStackTrace(): Array<StackTraceElement> = throw AssertionError("stack accessed")
                }
                LxLog.failure("verify", "private", neverReadStack)
                CodaLogger.event(LogModule.NETWORK, "http.error", LogLevel.ERROR, error = neverReadStack)
                assertTrue(CodaLogger.sourceHistory().isEmpty())
                assertEquals("", LxStacks.capture("private"))
            }
        }
        LxTrace.failure("private", "init", IOException("private"))
        assertEquals(LogLevel.ERROR, CodaLogger.sourceHistory().single().level)
        CodaLogger.setMode(LogMode.OFF)
        assertTrue(CodaLogger.sourceHistory().isEmpty())
    }

    @Test fun modesAndRestorationHaveExplicitBoundaries() {
        val default = LogConfig()
        assertEquals(LogMode.STANDARD, default.mode)
        assertTrue(default.accepts(LogLevel.INFO))
        assertFalse(default.accepts(LogLevel.DEBUG))
        assertEquals(7, default.retentionDays)
        assertEquals(20L shl 20, default.diskBytes)
        assertEquals(1 shl 20, default.bufferBytes)
        for (previous in listOf(LogMode.OFF, LogMode.ERRORS, LogMode.STANDARD)) {
            val timed = default.change(previous, 0, 0).change(LogMode.DETAILED, 1, 200)
            assertEquals(LogMode.DETAILED, timed.modeAt(60_199))
            assertEquals(previous, timed.modeAt(60_200))
            val extended = timed.change(LogMode.DETAILED, 2, 1_000)
            assertEquals(previous, extended.modeAt(121_000))
            assertEquals(LogMode.DETAILED, timed.change(LogMode.DETAILED, 0, 300).modeAt(Long.MAX_VALUE))
        }
    }

    @Test fun traceContextFollowsCoroutinesAndRestoresThreadsAfterExceptions() = runBlocking {
        CodaLogger.setMode(LogMode.STANDARD)
        val root = checkNotNull(CodaLogger.child())
        assertTrue(root.valid())
        val pool = Executors.newSingleThreadExecutor()
        try {
            withContext(CodaLogger.context(root)) {
                val span = withContext(Dispatchers.IO) { checkNotNull(CodaLogger.child()) }
                assertEquals(root.traceId, span.traceId)
                assertEquals(root.spanId, span.parentId)
                assertTrue(root.spanId != span.spanId)
                pool.submit {
                    assertNull(CodaLogger.current())
                    assertThrows(IOException::class.java) {
                        CodaLogger.withTrace(span) {
                            assertSame(span, CodaLogger.current())
                            throw IOException()
                        }
                    }
                    assertNull(CodaLogger.current())
                }.get()
                assertSame(root, CodaLogger.current())
                CodaLogger.clear()
                assertNull(CodaLogger.child())
                LxTrace.record("stale", "init", "ok")
                assertTrue(CodaLogger.sourceHistory().isEmpty())
            }
            assertNull(CodaLogger.current())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun freeTextNeverSurvivesSourceOrExceptionProcessing() {
        CodaLogger.setMode(LogMode.DETAILED)
        val raw = "https://person.example/album?a=123 Authorization: Bearer private-key\nCookie: id=short; other=value\n" +
            "function secret() { return 'private song' }"
        LxTrace.record("person@example.test", raw, "fail", raw, raw)
        LxTrace.failure("source", "music-url", IOException(raw, IllegalStateException(raw)))
        val records = CodaLogger.sourceHistory()
        assertEquals(2, records.size)
        val all = LxTrace.section() + records.joinToString { it.json() }
        for (piece in listOf("person", "Bearer", "secret", "private song", "short", "function", "Authorization")) {
            assertFalse(piece, piece in all)
        }
        assertTrue("java.io.IOException" in all && "java.lang.IllegalStateException" in all)
        assertTrue(records.all { LogEntry.parse(it.json()) != null })
        assertTrue("private-key" !in redactSecrets(raw) && "other=value" !in redactSecrets(raw))
        assertTrue("sensitive" !in redactSecrets("""{"password": "sensitive text", "token":"sensitive"}"""))
        assertEquals("redacted", LogEntry.safeKey(raw))
        assertEquals("redacted", LogEntry.safeKey("api_key.value"))
        assertNull(LogEntry.parse(entry(detail = "password=mysecret").json()))
        assertNull(LogEntry.parse(entry().json().dropLast(2)))
    }

    @Test fun capacityIncludesInflightAndSourceHistoryAndThrottlingReservesErrors() {
        val queue = LogQueue()
        val limit = 64 * 1024
        val config = LogConfig()
        repeat(500) { queue.offer(entry(it.toLong()), limit, remember = true, write = true) }
        assertTrue(queue.bytes <= limit && queue.dropped > 0)
        assertTrue(queue.history().size <= LxTrace.EVENT_LIMIT)
        val batch = queue.take(0)
        queue.reset()
        assertEquals(batch.weight, queue.bytes)
        repeat(500) { queue.offer(entry(it.toLong()), limit, remember = true, write = true) }
        assertTrue(queue.bytes <= limit)
        queue.complete(batch)
        assertTrue(queue.bytes <= limit - batch.weight)
        val allowed = (1..500).count { queue.allow(config, LogModule.NETWORK, "http.ok", LogLevel.INFO, 0) }
        assertTrue(allowed in 1..64)
        repeat(150) {
            queue.allow(config, LogModule.NETWORK, "http.$it", LogLevel.INFO, 0)
            queue.allow(config, LogModule.AUTO, "children.$it", LogLevel.INFO, 0)
        }
        assertTrue(queue.allow(config, LogModule.AUTO, "play.voice.start", LogLevel.INFO, 0))
        repeat(100) { queue.allow(config, LogModule.MEDIA, "command.$it", LogLevel.INFO, 0) }
        assertTrue(queue.allow(config, LogModule.AUTO, "unbind.legacy", LogLevel.INFO, 0))
        assertTrue(queue.allow(config, LogModule.NETWORK, "http.error", LogLevel.ERROR, 0))
        assertTrue(queue.allow(config, LogModule.NETWORK, "http.ok", LogLevel.INFO, 1_000_000_000L))
    }

    @Test fun storageRollsByAgeAndSizeAndExportsSearchResultsOnly() {
        val store = LogStorage(files.newFolder())
        val config = LogConfig(diskMiB = 1)
        store.append(listOf(entry()), config) { false }
        assertTrue(store.snapshot().isEmpty())
        repeat(220) { batch ->
            store.append(List(LogQueue.BATCH) { entry((it + batch * LogQueue.BATCH).toLong()) }, config) { true }
        }
        val snapshot = store.snapshot()
        assertTrue(snapshot.size > 1 && snapshot.all { it.bytes <= LogStorage.SEGMENT_BYTES })
        assertTrue(snapshot.sumOf { it.bytes } <= config.diskBytes - LogStorage.CRASH_RESERVED)
        val filter = LogFilter(module = LogModule.NETWORK, traceId = "a".repeat(32), performanceOnly = true)
        val page = LogStorage.page(snapshot, filter, 3, 2) { true }
        assertEquals(listOf(7037L, 7036L, 7035L), page.map { it.value })
        val one = filter.copy(query = "value=7039")
        for (format in LogFormat.entries) {
            val output = ByteArrayOutputStream()
            assertEquals(1, LogStorage.export(snapshot, one, format, output) { true })
            when (format) {
                LogFormat.TXT -> assertTrue("value=7039" in output.toString("UTF-8"))
                LogFormat.JSONL -> assertEquals(7039L, JSONObject(output.toString("UTF-8")).getLong("value"))
                LogFormat.ZIP -> ZipInputStream(output.toByteArray().inputStream()).use { zip ->
                    assertEquals("coda.jsonl", zip.nextEntry.name)
                    assertEquals(7039L, JSONObject(zip.bufferedReader().readText()).getLong("value"))
                }
            }
        }
        assertTrue(LogStorage.page(snapshot, filter, 1, 0) { false }.isEmpty())
        assertThrows(IOException::class.java) {
            LogStorage.export(snapshot, filter, LogFormat.TXT, ByteArrayOutputStream()) { false }
        }
        store.prune(config, System.currentTimeMillis() + 8 * 86_400_000L)
        assertTrue(store.snapshot().isEmpty())
    }

    @Test fun mappedMarkerIsImportedOnceAndHonorsTheLastClear() {
        CodaLogger.setMode(LogMode.ERRORS)
        val file = files.newFile()
        CrashMarker.open(file).write(IllegalStateException("sensitive content"))
        assertEquals(LogStorage.CRASH_RESERVED, file.length())
        assertTrue("sensitive" !in file.readText())
        assertNotNull(CrashMarker.open(file).consume(0L, Long.MAX_VALUE))
        assertTrue(file.readBytes().all { it == 0.toByte() })
        assertNull(CrashMarker.open(file).consume(0L, Long.MAX_VALUE))
        CrashMarker.open(file).write(OutOfMemoryError())
        assertNull(CrashMarker.open(file).consume(Long.MAX_VALUE, Long.MAX_VALUE))
    }

    @Test fun crashMarkerPreservesOriginalHandlerAndNeverWritesMessages() {
        val page = ByteBuffer.allocate(LogStorage.CRASH_RESERVED.toInt())
        val stamp = CrashMarker(page)
        val forwarded = mutableListOf<Throwable>()
        val handler = CrashHandler({ thread, problem ->
            assertSame(Thread.currentThread(), thread)
            forwarded.add(problem)
        }, stamp)
        val error = RuntimeException("sensitive content")
        CodaLogger.setMode(LogMode.OFF)
        handler.uncaughtException(Thread.currentThread(), error)
        assertTrue(page.array().all { it == 0.toByte() })
        CodaLogger.setMode(LogMode.STANDARD)
        handler.uncaughtException(Thread.currentThread(), error)
        assertTrue("sensitive" !in String(page.array()))
        assertNotNull(stamp.consume(0L, Long.MAX_VALUE))
        assertNull(stamp.consume(0L, Long.MAX_VALUE))
        val oom = OutOfMemoryError("sensitive content")
        handler.uncaughtException(Thread.currentThread(), oom)
        assertEquals(1, page.getInt(12))
        assertEquals(0, page.getInt(16))
        assertEquals(listOf(error, error, oom), forwarded)
    }

    @Test fun tvLogModuleLiveWindowAndZipAttachments() {
        val queue = LogQueue()
        val limit = 64 * 1024
        val config = LogConfig()
        val tvEntry = LogEntry(
            System.currentTimeMillis(), LogModule.TV, LogLevel.INFO, "connect.server.start", 41890L,
            "a".repeat(32), "b".repeat(16), null, "", null,
        )
        queue.offer(tvEntry, limit, remember = false, write = true)
        val snap = queue.liveSnapshot(20, LogFilter())
        assertEquals(1, snap.size)
        assertEquals(LogModule.TV, snap.first().module)
        val batch = queue.take(0)
        queue.reset()
        assertEquals(batch.weight, queue.bytes)
        assertTrue(queue.liveSnapshot(20, LogFilter()).isEmpty())

        // TV connect/control quotas stay independent and bounded.
        val allowed = (1..200).count { queue.allow(config, LogModule.TV, "connect.pair.ok", LogLevel.INFO, 0) }
        assertTrue(allowed in 1..64)

        // ZIP export keeps coda.jsonl as the first entry and appends diagnostic attachments.
        val store = LogStorage(files.newFolder())
        store.append(listOf(tvEntry), config) { true }
        val output = ByteArrayOutputStream()
        val exported = LogStorage.export(
            store.snapshot(),
            LogFilter(module = LogModule.TV),
            LogFormat.ZIP,
            output,
            attachments = linkedMapOf("environment.json" to """{"tvActive":"true"}"""),
        ) { true }
        assertEquals(1, exported)
        val names = mutableListOf<String>()
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                names += e.name
            }
        }
        assertEquals(listOf("coda.jsonl", "environment.json"), names)
    }
}
