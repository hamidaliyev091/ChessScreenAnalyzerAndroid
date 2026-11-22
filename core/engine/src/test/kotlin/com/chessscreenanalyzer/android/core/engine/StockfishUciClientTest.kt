package com.chessscreenanalyzer.android.core.engine

import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.WdlStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class StockfishUciClientTest {

    /**
     * Thread-safe byte pipe without Java `PipedInputStream` writer-thread-death hazards.
     */
    private class QueuePipe {
        private val queue = LinkedBlockingQueue<ByteArray>()
        private val closed = AtomicBoolean(false)
        private val eofMarker = ByteArray(0)

        val inputStream: InputStream = object : InputStream() {
            private var current: ByteArray? = null
            private var pos = 0

            override fun read(): Int {
                val single = ByteArray(1)
                val n = read(single, 0, 1)
                return if (n <= 0) -1 else single[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (true) {
                    var buf = current
                    if (buf == null || pos >= buf.size) {
                        if (closed.get() && queue.isEmpty()) return -1
                        buf = try {
                            queue.take()
                        } catch (_: InterruptedException) {
                            return -1
                        }
                        if (buf === eofMarker) {
                            // Re-enqueue EOF marker for any subsequent reads
                            queue.offer(eofMarker)
                            return -1
                        }
                        current = buf
                        pos = 0
                    }
                    val avail = buf.size - pos
                    val toCopy = minOf(len, avail)
                    System.arraycopy(buf, pos, b, off, toCopy)
                    pos += toCopy
                    return toCopy
                }
            }

            override fun close() {
                closePipe()
            }
        }

        val outputStream: OutputStream = object : OutputStream() {
            private val lineBuf = ByteArrayOutputStream()

            override fun write(b: Int) {
                if (closed.get()) throw IOException("Pipe closed")
                synchronized(lineBuf) {
                    lineBuf.write(b)
                    if (b == '\n'.code) {
                        flushBufferLocked()
                    }
                }
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (closed.get()) throw IOException("Pipe closed")
                synchronized(lineBuf) {
                    lineBuf.write(b, off, len)
                }
            }

            override fun flush() {
                synchronized(lineBuf) {
                    flushBufferLocked()
                }
            }

            override fun close() {
                flush()
                closePipe()
            }

            private fun flushBufferLocked() {
                if (lineBuf.size() > 0) {
                    queue.offer(lineBuf.toByteArray())
                    lineBuf.reset()
                }
            }
        }

        fun writeLine(line: String) {
            if (closed.get()) return
            queue.offer((line + "\n").toByteArray(StandardCharsets.UTF_8))
        }

        fun closePipe() {
            if (closed.compareAndSet(false, true)) {
                queue.offer(eofMarker)
            }
        }
    }

    private class ScriptedFakeUciProcess(
        private val advertisedOptions: List<String> = DEFAULT_STOCKFISH_OPTIONS,
        private val onGo: (cmd: String, lastFen: String?, stopSignal: AtomicBoolean, proc: ScriptedFakeUciProcess) -> Unit,
    ) : EngineProcess {
        private val engineStdout = QueuePipe()
        private val engineStdin = QueuePipe()

        private val reader = BufferedReader(InputStreamReader(engineStdin.inputStream, StandardCharsets.UTF_8))

        private val alive = AtomicBoolean(true)
        private val exitedLatch = CountDownLatch(1)
        private val stopSignal = AtomicBoolean(false)

        val receivedCommands = CopyOnWriteArrayList<String>()
        val forceKillCount = AtomicInteger(0)

        @Volatile
        private var currentFen: String? = null

        @Volatile
        private var searchThread: Thread? = null

        init {
            Thread({
                try {
                    while (alive.get()) {
                        val line = reader.readLine() ?: break
                        receivedCommands.add(line)
                        when {
                            line == "uci" -> {
                                emit("id name Stockfish 19")
                                for (opt in advertisedOptions) emit(opt)
                                emit("uciok")
                            }

                            line == "isready" -> {
                                emit("readyok")
                            }

                            line.startsWith("position fen ") -> {
                                currentFen = line.removePrefix("position fen ").trim()
                            }

                            line.startsWith("go ") -> {
                                stopSignal.set(false)
                                val fenSnapshot = currentFen
                                val t = Thread({
                                    try {
                                        onGo(line, fenSnapshot, stopSignal, this)
                                    } catch (_: Throwable) {
                                        // Process killed or closed
                                    }
                                }, "fake-sf-search").apply {
                                    isDaemon = true
                                    start()
                                }
                                searchThread = t
                            }

                            line == "stop" -> {
                                stopSignal.set(true)
                            }

                            line == "quit" -> {
                                alive.set(false)
                                break
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Closed
                } finally {
                    alive.set(false)
                    engineStdout.closePipe()
                    exitedLatch.countDown()
                }
            }, "fake-sf-loop").apply {
                isDaemon = true
                start()
            }
        }

        fun emit(line: String) {
            engineStdout.writeLine(line)
        }

        fun simulateUnexpectedCrash() {
            alive.set(false)
            engineStdout.closePipe()
            engineStdin.closePipe()
            exitedLatch.countDown()
        }

        override val inputStream: InputStream get() = engineStdout.inputStream
        override val outputStream: OutputStream get() = engineStdin.outputStream
        override val isAlive: Boolean get() = alive.get()

        override fun destroyForcibly() {
            forceKillCount.incrementAndGet()
            alive.set(false)
            stopSignal.set(true)
            searchThread?.interrupt()
            engineStdout.closePipe()
            engineStdin.closePipe()
            exitedLatch.countDown()
        }

        override fun waitForExit(timeoutMs: Long): Boolean =
            exitedLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    @Test
    fun `handshake parses options filters unsupported and auto-enables UCI_ShowWDL`() = runBlocking {
        lateinit var procRef: ScriptedFakeUciProcess
        val client = StockfishUciClient(
            processFactory = {
                ScriptedFakeUciProcess(
                    advertisedOptions = listOf(
                        "option name Threads type spin default 1 min 1 max 1024",
                        "option name Hash type spin default 16 min 1 max 33554432",
                        "option name Clear Hash type button",
                        "option name UCI_ShowWDL type check default false",
                    ),
                    onGo = { _, _, _, p -> p.emit("bestmove e2e4") },
                ).also { procRef = it }
            },
            initialConfig = ChessConfig(threads = 2, hashMb = 64, multipv = 3, skillLevel = 15, showWdl = true),
        )

        client.start()
        try {
            assertTrue(client.isRunning)
            assertFalse(client.isCrashed)
            assertEquals("Stockfish 19", client.engineName)
            assertTrue(client.supportsWdl)

            val cmds = procRef.receivedCommands
            assertTrue(cmds.contains("setoption name UCI_ShowWDL value true"))
            assertTrue(cmds.contains("setoption name Threads value 2"))
            assertTrue(cmds.contains("setoption name Hash value 64"))
            // MultiPV and Skill Level were not advertised by this fake engine -> skipped
            assertFalse(cmds.any { it.contains("MultiPV") })
            assertFalse(cmds.any { it.contains("Skill Level") })
            // Button option Clear Hash must never be sent as setoption
            assertFalse(cmds.any { it.contains("Clear Hash") })
        } finally {
            client.stop()
        }
        assertFalse(client.isRunning)
        assertFalse(client.isCrashed)
    }

    @Test
    fun `strict fen guard rejects invalid fens and short-circuits zero legal moves`() = runBlocking {
        var proc: ScriptedFakeUciProcess? = null
        val client = StockfishUciClient(
            processFactory = {
                ScriptedFakeUciProcess(
                    onGo = { _, _, _, _ ->
                        throw AssertionError("Engine search must never run for invalid FEN or checkmate")
                    }
                ).also { proc = it }
            }
        )
        client.start()
        try {
            val badFens = listOf(
                "8/8/8/8/8/8/8/4K3 w - - 0 1",
                "8/8/8/3kK3/8/8/8/8 w - - 0 1",
                "4k2P/8/8/8/8/8/8/4K3 w - - 0 1",
                "not-a-valid-fen",
            )
            for (bad in badFens) {
                assertNull("Expected null for invalid FEN: $bad", client.analysePosition(bad))
            }

            val mateFen = "7k/6Q1/6K1/8/8/8/8/8 b - - 0 1"
            val mateRes = client.analysePosition(mateFen)
            assertNotNull(mateRes)
            assertTrue(mateRes!!.lines.isEmpty())
            assertFalse(proc!!.receivedCommands.any { it.startsWith("position fen ") || it.startsWith("go ") })
        } finally {
            client.stop()
        }
    }

    @Test
    fun `analysePosition normalizes white perspective multipv wdl and clamps multipv to legal moves`() = runBlocking {
        lateinit var procRef: ScriptedFakeUciProcess
        val client = StockfishUciClient(
            processFactory = {
                ScriptedFakeUciProcess(
                    onGo = { _, fen, _, p ->
                        if (fen?.startsWith("rnbqkbnr/pppppppp/8/8/4P3") == true) {
                            p.emit("info depth 16 seldepth 22 multipv 1 score cp 150 wdl 600 300 100 nodes 50000 nps 500000 pv e7e5 g1f3 b8c6")
                            p.emit("info depth 16 seldepth 20 multipv 2 score cp 90 wdl 450 400 150 nodes 50000 nps 500000 pv c7c5")
                            p.emit("bestmove e7e5 ponder g1f3")
                        } else {
                            p.emit("info depth 12 multipv 1 score mate -2 wdl 0 0 1000 nodes 1000 nps 200000 pv h1h2")
                            p.emit("bestmove h1h2")
                        }
                    }
                ).also { procRef = it }
            },
            initialConfig = ChessConfig(multipv = 3, skillLevel = 20),
        )
        client.start()
        try {
            val afterE4 = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq e3 0 1"
            val res = client.analysePosition(afterE4, depth = 16, multipv = 3, skillLevel = 10)
            assertNotNull(res)
            assertEquals("e7e5", res!!.bestMove)
            assertEquals("g1f3", res.threatMove)
            assertEquals(2, res.lines.size)

            val top = res.lines[0]
            assertEquals(150, top.scoreCp)
            assertEquals(-150, top.scoreWhiteCp)
            assertEquals(WdlStats(100, 300, 600), top.wdl)

            val second = res.lines[1]
            assertEquals(-90, second.scoreWhiteCp)
            assertTrue(procRef.receivedCommands.contains("setoption name Skill Level value 10"))

            // Forced single legal move (Kh1 -> h2 only legal move); Skill Level restores to 20
            val forcedFen = "8/8/8/8/8/1k6/6P1/1r5K w - - 0 1"
            val forcedRes = client.analysePosition(forcedFen, multipv = 3)
            assertNotNull(forcedRes)
            assertEquals(1, forcedRes!!.lines.size)
            assertEquals(-2, forcedRes.mate)
            assertEquals(-2, forcedRes.mateWhite)
            assertTrue(procRef.receivedCommands.contains("setoption name MultiPV value 1"))
            assertTrue(procRef.receivedCommands.contains("setoption name Skill Level value 20"))
        } finally {
            client.stop()
        }
    }

    @Test
    fun `thermal governor severe throttling forces single thread depth 12 and 400ms`() = runBlocking {
        lateinit var procRef: ScriptedFakeUciProcess
        val governor = ThermalGovernor(context = null, availableCores = 8)
        val client = StockfishUciClient(
            processFactory = {
                ScriptedFakeUciProcess(
                    onGo = { _, _, _, p ->
                        p.emit("info depth 12 multipv 1 score cp 20 pv e2e4")
                        p.emit("bestmove e2e4")
                    }
                ).also { procRef = it }
            },
            thermalGovernor = governor,
            initialConfig = ChessConfig(threads = 4, analysisDepth = 16, analysisTimeMs = 800L),
        )
        client.start()
        try {
            governor.updateThermalLevel(ThermalLevel.SEVERE)
            val res = client.analysePosition("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1")
            assertNotNull(res)
            assertTrue(procRef.receivedCommands.contains("setoption name Threads value 1"))
            assertTrue(procRef.receivedCommands.any { it == "go depth 12 movetime 400" })
        } finally {
            client.stop()
        }
    }

    @Test
    fun `generation-scoped cancellation stops active search without crashing engine`() = runBlocking {
        val searchStarted = AtomicBoolean(false)
        val client = StockfishUciClient(
            processFactory = {
                ScriptedFakeUciProcess(
                    onGo = { _, fen, stopSig, p ->
                        if (fen?.startsWith("rnbqkbnr/pppppppp/8/8/8/8") == true) {
                            searchStarted.set(true)
                            val deadline = System.currentTimeMillis() + 5_000L
                            while (!stopSig.get() && System.currentTimeMillis() < deadline) {
                                Thread.sleep(10)
                            }
                            p.emit("info depth 8 multipv 1 score cp 15 pv d2d4")
                            p.emit("bestmove d2d4")
                        } else {
                            p.emit("info depth 10 multipv 1 score cp -20 pv e7e5")
                            p.emit("bestmove e7e5")
                        }
                    }
                )
            }
        )
        client.start()
        try {
            val firstDeferred = async(Dispatchers.Default) {
                client.analysePosition("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1", timeLimitMs = 5000L)
            }
            var waited = 0
            while (!searchStarted.get() && waited < 2000) {
                delay(10)
                waited += 10
            }
            assertTrue("First search did not start in time", searchStarted.get())

            // Second generation supersedes first immediately by sending `stop`
            val secondRes = client.analysePosition("rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq e3 0 1", timeLimitMs = 500L)
            val firstRes = firstDeferred.await()

            assertNull(firstRes)
            assertNotNull(secondRes)
            assertEquals("e7e5", secondRes!!.bestMove)
            assertTrue(client.isRunning)
            assertFalse(client.isCrashed)

            // Also verify explicit cancelActiveAnalysis()
            searchStarted.set(false)
            val job = launch(Dispatchers.Default) {
                val res = client.analysePosition("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1", timeLimitMs = 5000L)
                assertNull(res)
            }
            waited = 0
            while (!searchStarted.get() && waited < 2000) {
                delay(10)
                waited += 10
            }
            assertTrue(searchStarted.get())
            client.cancelActiveAnalysis()
            job.join()
            assertTrue(client.isRunning)
        } finally {
            client.stop()
        }
    }

    @Test
    fun `wall-clock watchdog force-kills wedged engine and marks crashed`() = runBlocking {
        lateinit var procRef: ScriptedFakeUciProcess
        val client = StockfishUciClient(
            processFactory = {
                ScriptedFakeUciProcess(
                    onGo = { _, _, _, _ ->
                        Thread.sleep(10_000L)
                    }
                ).also { procRef = it }
            },
            analysisGraceMs = 150L,
            stopLockTimeoutMs = 300L,
        )
        client.start()
        val t0 = System.currentTimeMillis()
        val res = client.analysePosition(
            "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1",
            timeLimitMs = 50L,
        )
        val elapsed = System.currentTimeMillis() - t0

        assertNull(res)
        assertTrue("Watchdog took too long: ${elapsed}ms", elapsed < 2_500L)
        assertTrue(procRef.forceKillCount.get() >= 1)
        assertTrue(client.isCrashed)
        assertFalse(client.isRunning)

        client.stop()
    }

    @Test
    fun `stop force-kills wedged analysis without deadlocking on mutex`() = runBlocking {
        lateinit var procRef: ScriptedFakeUciProcess
        val searchStarted = AtomicBoolean(false)
        val client = StockfishUciClient(
            processFactory = {
                ScriptedFakeUciProcess(
                    onGo = { _, _, _, _ ->
                        searchStarted.set(true)
                        Thread.sleep(10_000L)
                    }
                ).also { procRef = it }
            },
            analysisGraceMs = 10_000L,
            stopLockTimeoutMs = 200L,
        )
        client.start()

        val searchJob = launch(Dispatchers.Default) {
            client.analysePosition("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1", timeLimitMs = 10_000L)
        }
        var waited = 0
        while (!searchStarted.get() && waited < 2000) {
            delay(10)
            waited += 10
        }
        assertTrue(searchStarted.get())

        val t0 = System.currentTimeMillis()
        client.stop()
        val stopElapsed = System.currentTimeMillis() - t0
        searchJob.join()

        assertTrue("stop() took too long on wedged search: ${stopElapsed}ms", stopElapsed < 2_000L)
        assertTrue(procRef.forceKillCount.get() >= 1)
        assertFalse(client.isRunning)
    }

    @Test
    fun `unexpected engine termination triggers 1-shot auto-restart and succeeds`() = runBlocking {
        val spawns = AtomicInteger(0)
        val client = StockfishUciClient(
            processFactory = {
                val id = spawns.incrementAndGet()
                ScriptedFakeUciProcess(
                    onGo = { _, _, _, p ->
                        if (id == 1) {
                            p.simulateUnexpectedCrash()
                        } else {
                            p.emit("info depth 12 multipv 1 score cp 25 pv e2e4")
                            p.emit("bestmove e2e4")
                        }
                    }
                )
            }
        )
        client.start()
        try {
            val res = client.analysePosition(
                "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1",
                depth = 12,
            )
            assertNotNull(res)
            assertEquals("e2e4", res!!.bestMove)
            assertEquals(2, spawns.get())
            assertTrue(client.isRunning)
            assertFalse(client.isCrashed)
        } finally {
            client.stop()
        }
        assertNull(client.analysePosition("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"))
        assertEquals(2, spawns.get())
    }

    companion object {
        private val DEFAULT_STOCKFISH_OPTIONS = listOf(
            "option name Threads type spin default 1 min 1 max 1024",
            "option name Hash type spin default 16 min 1 max 33554432",
            "option name MultiPV type spin default 1 min 1 max 256",
            "option name Skill Level type spin default 20 min 0 max 20",
            "option name UCI_ShowWDL type check default false",
        )
    }
}
