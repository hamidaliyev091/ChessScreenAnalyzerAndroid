package com.chessscreenanalyzer.android.core.engine

import android.content.Context
import com.chessscreenanalyzer.android.core.chess.ChessBoard
import com.chessscreenanalyzer.android.core.chess.FenValidator
import com.chessscreenanalyzer.android.core.chess.MoveGenerator
import com.chessscreenanalyzer.android.core.chess.MoveList
import com.chessscreenanalyzer.android.core.model.AnalysisLine
import com.chessscreenanalyzer.android.core.model.AnalysisResult
import com.chessscreenanalyzer.android.core.model.ChessConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger

/** Abstracts the engine child process for deterministic JVM unit testing and Android execution. */
interface EngineProcess {
    val inputStream: InputStream
    val outputStream: OutputStream
    val isAlive: Boolean
    fun destroyForcibly()
    fun waitForExit(timeoutMs: Long): Boolean
}

fun interface EngineProcessFactory {
    fun start(): EngineProcess
}

/**
 * Launches `libstockfish.so` via `libsf_reap_wrapper.so` from `applicationInfo.nativeLibraryDir`
 * on a persistent single spawn thread so kernel `PR_SET_PDEATHSIG` never triggers prematurely
 * when `Dispatchers.IO` pool threads retire.
 */
class AndroidStockfishProcessFactory(context: Context) : EngineProcessFactory {
    private val appContext = context.applicationContext ?: context
    private val log = Logger.getLogger("AndroidStockfishProcessFactory")
    private val executorLock = Any()
    private var spawnExecutor: ThreadPoolExecutor? = null

    override fun start(): EngineProcess {
        val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)
        val reaper = File(nativeDir, REAPER_LIB_NAME)
        val stockfish = File(nativeDir, STOCKFISH_LIB_NAME)
        if (!reaper.isFile) {
            throw FileNotFoundException("Missing reaper wrapper binary: ${reaper.absolutePath}")
        }
        if (!stockfish.isFile) {
            throw FileNotFoundException("Missing Stockfish binary: ${stockfish.absolutePath}")
        }

        val executor = getOrCreateExecutor()
        val future = executor.submit<Process> {
            ProcessBuilder(reaper.absolutePath, stockfish.absolutePath)
                .directory(nativeDir)
                .redirectErrorStream(false)
                .start()
        }
        val proc = try {
            future.get()
        } catch (t: Throwable) {
            throw IllegalStateException("Failed to start Stockfish process via reaper wrapper", t)
        }

        // Drain stderr continuously so pipe buffer saturation never blocks the engine.
        val errThread = Thread({
            try {
                BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { br ->
                    while (true) {
                        val errLine = br.readLine() ?: break
                        if (errLine.isNotBlank()) {
                            log.warning("Stockfish stderr: $errLine")
                        }
                    }
                }
            } catch (_: Throwable) {
                // Process closed
            }
        }, "stockfish-stderr-drain").apply {
            isDaemon = true
            start()
        }

        return object : EngineProcess {
            override val inputStream: InputStream get() = proc.inputStream
            override val outputStream: OutputStream get() = proc.outputStream
            override val isAlive: Boolean get() = proc.isAlive
            override fun destroyForcibly() {
                proc.destroyForcibly()
                errThread.interrupt()
            }

            override fun waitForExit(timeoutMs: Long): Boolean =
                proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    fun shutdown() {
        synchronized(executorLock) {
            spawnExecutor?.shutdownNow()
            spawnExecutor = null
        }
    }

    private fun getOrCreateExecutor(): ThreadPoolExecutor = synchronized(executorLock) {
        val existing = spawnExecutor
        if (existing != null && !existing.isShutdown) {
            return existing
        }
        ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            LinkedBlockingQueue(),
        ) { runnable ->
            Thread(runnable, "stockfish-proc-owner").apply { isDaemon = true }
        }.also {
            it.allowCoreThreadTimeOut(false)
            spawnExecutor = it
        }
    }

    companion object {
        const val REAPER_LIB_NAME = "libsf_reap_wrapper.so"
        const val STOCKFISH_LIB_NAME = "libstockfish.so"
    }
}

/**
 * Coroutine `Mutex`-serialized UCI actor for Stockfish 19 (`Dispatchers.IO`).
 *
 * Guarantees strict `:core:chess` FEN validation prior to UCI dispatch, White-perspective score
 * and WDL normalization, MultiPV legal-move clamping, generation-scoped cancellation (`stop`),
 * wall-clock timeout watchdog (`destroyForcibly`), 1-shot crash recovery, and deterministic cleanup.
 */
class StockfishUciClient(
    private val processFactory: EngineProcessFactory,
    private val thermalGovernor: ThermalGovernor? = null,
    initialConfig: ChessConfig = ChessConfig(),
    private val analysisGraceMs: Long = DEFAULT_ANALYSIS_GRACE_MS,
    private val stopLockTimeoutMs: Long = DEFAULT_STOP_LOCK_TIMEOUT_MS,
    private val handshakeTimeoutMs: Long = DEFAULT_HANDSHAKE_TIMEOUT_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(
        context: Context,
        thermalGovernor: ThermalGovernor? = null,
        initialConfig: ChessConfig = ChessConfig(),
    ) : this(
        processFactory = AndroidStockfishProcessFactory(context),
        thermalGovernor = thermalGovernor,
        initialConfig = initialConfig,
    )

    private val log = Logger.getLogger("StockfishUciClient")
    private val mutex = Mutex()
    private val writeLock = Any()

    private val generationCounter = AtomicLong(0L)
    private val cancelledUpToGen = AtomicLong(0L)

    @Volatile
    private var currentConfig: ChessConfig = initialConfig.sanitized()

    @Volatile
    private var started = false

    @Volatile
    private var crashed = false

    @Volatile
    private var engineNameValue = "Stockfish 19"

    @Volatile
    private var supportsWdlValue = false

    @Volatile
    private var advertisedOptionsMap: Map<String, UciOptionSpec> = emptyMap()

    @Volatile
    private var activeProcess: EngineProcess? = null

    private var activeReader: BufferedReader? = null
    private var activeWriter: BufferedWriter? = null

    @Volatile
    private var searchInFlightProc: EngineProcess? = null

    @Volatile
    private var searchInFlightGen: Long = 0L

    @Volatile
    private var searchStopSent: Boolean = false

    private var lastSentThreads: Int? = null
    private var lastSentHash: Int? = null
    private var lastSentMultiPv: Int? = null
    private var lastSentSkillLevel: Int? = null
    private var lastSentShowWdl: Boolean? = null

    val isRunning: Boolean
        get() = started && activeProcess?.isAlive == true && !crashed

    val isCrashed: Boolean
        get() = crashed

    val engineName: String
        get() = engineNameValue

    val supportsWdl: Boolean
        get() = supportsWdlValue

    val advertisedOptions: Map<String, UciOptionSpec>
        get() = advertisedOptionsMap

    suspend fun start() = withContext(ioDispatcher) {
        mutex.withLock {
            if (started && activeProcess?.isAlive == true && !crashed) {
                throw IllegalStateException("Engine is already started")
            }
            startUnlocked()
        }
    }

    suspend fun stop() = withContext(NonCancellable + ioDispatcher) {
        cancelActiveAnalysis()
        val acquired = withTimeoutOrNull(stopLockTimeoutMs) {
            mutex.lock()
            true
        } ?: false

        if (!acquired) {
            log.warning("Engine busy during stop; force-killing active engine process")
            forceKillActiveUnlocked(markCrashed = true)
            started = false
            return@withContext
        }

        try {
            gracefulShutdownUnlocked()
            crashed = false
            started = false
        } finally {
            mutex.unlock()
            if (processFactory is AndroidStockfishProcessFactory) {
                processFactory.shutdown()
            }
        }
    }

    suspend fun restart(): Boolean = withContext(ioDispatcher) {
        cancelActiveAnalysis()
        val acquired = withTimeoutOrNull(stopLockTimeoutMs) {
            mutex.lock()
            true
        } ?: false

        if (!acquired) {
            log.warning("Engine restart aborted: mutex held by wedged operation")
            return@withContext false
        }

        try {
            restartUnlocked()
            true
        } catch (t: Throwable) {
            log.severe("Engine restart failed: ${t.message}")
            false
        } finally {
            mutex.unlock()
        }
    }

    suspend fun applyOptions(config: ChessConfig) = withContext(ioDispatcher) {
        val sanitized = config.sanitized()
        currentConfig = sanitized
        mutex.withLock {
            if (activeProcess != null && !crashed) {
                applyOptionsUnlocked(sanitized, force = false)
            }
        }
    }

    /** Requests immediate cancellation of any in-flight `analysePosition` search. */
    fun cancelActiveAnalysis() {
        val currentGen = generationCounter.get()
        cancelledUpToGen.accumulateAndGet(currentGen, ::maxOf)
        sendStopIfSearching()
    }

    suspend fun analysePosition(
        fen: String,
        depth: Int? = null,
        timeLimitMs: Long? = null,
        multipv: Int? = null,
        skillLevel: Int? = null,
    ): AnalysisResult? = withContext(ioDispatcher) {
        val validation = FenValidator.validate(fen)
        if (!validation.isValid) {
            log.warning("Refusing invalid FEN before Stockfish dispatch (${validation.error}): $fen")
            return@withContext null
        }

        val board = try {
            ChessBoard.fromFen(fen)
        } catch (_: IllegalArgumentException) {
            return@withContext null
        }

        val legalMoves = MoveList(128)
        MoveGenerator.generateLegalMoves(board, legalMoves)
        if (legalMoves.size == 0) {
            return@withContext AnalysisResult(fen = fen, lines = emptyList(), elapsedMs = 0L)
        }

        val myGen = generationCounter.incrementAndGet()
        // Interrupt any older active search immediately instead of queueing behind stale work.
        if (searchInFlightProc != null && searchInFlightGen > 0L && searchInFlightGen < myGen) {
            sendStopIfSearching()
        }

        mutex.withLock {
            if (isSupersededOrCancelled(myGen)) {
                return@withContext null
            }

            if (!ensureEngineUnlocked()) {
                return@withContext null
            }

            val cfg = currentConfig
            val budget = thermalGovernor?.budgetFor(cfg)
            val requestedSkill = (skillLevel ?: cfg.skillLevel).coerceIn(0, 20)
            val requestedMultiPv = multipv ?: cfg.multipv
            val effMultiPv = requestedMultiPv.coerceIn(1, MAX_MULTIPV).coerceAtMost(legalMoves.size).coerceAtLeast(1)

            val rawTimeMs = timeLimitMs ?: cfg.analysisTimeMs
            val thermallyCapped = budget != null && budget.level.androidCode >= ThermalLevel.MODERATE.androidCode
            val effTimeMs = when {
                thermallyCapped -> {
                    val baseTime = if (timeLimitMs != null && timeLimitMs > 0L) timeLimitMs else rawTimeMs
                    if (baseTime > 0L) minOf(baseTime, budget!!.analysisTimeMs) else budget!!.analysisTimeMs
                }
                timeLimitMs == null && depth != null && depth > 0 -> null
                rawTimeMs > 0L -> rawTimeMs
                else -> null
            }

            val rawDepth = depth ?: if (timeLimitMs == null) cfg.analysisDepth else null
            val effDepth = when {
                rawDepth != null && rawDepth > 0 && budget != null && budget.level.isSevereOrWorse ->
                    minOf(rawDepth, budget.maxDepth)
                rawDepth != null && rawDepth > 0 -> rawDepth
                budget != null && budget.level.isSevereOrWorse -> budget.maxDepth
                else -> null
            }

            val finalTimeMs = if (effTimeMs == null && effDepth == null) {
                budget?.analysisTimeMs ?: ThermalGovernor.DEFAULT_ANALYSIS_TIME_MS
            } else {
                effTimeMs
            }

            for (attempt in 0..1) {
                if (isSupersededOrCancelled(myGen)) {
                    return@withContext null
                }

                val effectiveConfig = cfg.copy(
                    threads = budget?.threads ?: cfg.threads,
                    multipv = effMultiPv,
                    skillLevel = requestedSkill,
                )
                applyOptionsUnlocked(effectiveConfig, force = false)

                val outcome = runAnalysisOnceUnlocked(
                    fen = fen,
                    sideToMove = board.sideToMove,
                    effDepth = effDepth,
                    effTimeMs = finalTimeMs,
                    myGen = myGen,
                )

                when (outcome) {
                    is SingleRunOutcome.Success -> return@withContext outcome.result
                    is SingleRunOutcome.Cancelled -> return@withContext null
                    is SingleRunOutcome.TimedOut -> return@withContext null
                    is SingleRunOutcome.Terminated -> {
                        if (attempt == 0 && !isSupersededOrCancelled(myGen)) {
                            log.warning("Stockfish terminated unexpectedly during analysis; recovering once")
                            try {
                                restartUnlocked()
                                continue
                            } catch (t: Throwable) {
                                log.severe("Stockfish 1-shot recovery failed: ${t.message}")
                                crashed = true
                                started = false
                                return@withContext null
                            }
                        }
                        return@withContext null
                    }
                }
            }
            null
        }
    }

    private suspend fun startUnlocked() {
        closeActiveStreamsQuietly()
        val proc = processFactory.start()
        val reader = BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(proc.outputStream, StandardCharsets.UTF_8))

        activeProcess = proc
        activeReader = reader
        activeWriter = writer
        crashed = false
        started = true
        resetSentOptionCache()

        try {
            val (name, options) = performUciHandshake(proc, reader, writer)
            engineNameValue = name ?: "Stockfish 19"
            advertisedOptionsMap = options
            supportsWdlValue = options.containsKey("uci_showwdl")

            applyOptionsUnlocked(currentConfig, force = true)
            started = true
            crashed = false
        } catch (t: Throwable) {
            forceKillActiveUnlocked(markCrashed = true)
            started = false
            throw t
        }
    }

    private suspend fun restartUnlocked() {
        gracefulShutdownUnlocked()
        startUnlocked()
    }

    private fun gracefulShutdownUnlocked() {
        val proc = activeProcess
        if (proc != null) {
            try {
                if (proc.isAlive) {
                    writeLineUnlocked("quit")
                    proc.waitForExit(QUIT_WAIT_MS)
                }
            } catch (_: Throwable) {
                // Fall through to force kill if still alive
            } finally {
                if (proc.isAlive) {
                    proc.destroyForcibly()
                }
            }
        }
        closeActiveStreamsQuietly()
        activeProcess = null
        resetSentOptionCache()
    }

    private fun forceKillActiveUnlocked(markCrashed: Boolean) {
        val proc = activeProcess
        if (proc != null) {
            try {
                proc.destroyForcibly()
            } catch (_: Throwable) {
            }
        }
        closeActiveStreamsQuietly()
        activeProcess = null
        resetSentOptionCache()
        if (markCrashed) {
            crashed = true
        }
    }

    private fun closeActiveStreamsQuietly() {
        try {
            activeWriter?.close()
        } catch (_: Throwable) {
        }
        try {
            activeReader?.close()
        } catch (_: Throwable) {
        }
        activeWriter = null
        activeReader = null
    }

    private suspend fun performUciHandshake(
        proc: EngineProcess,
        reader: BufferedReader,
        writer: BufferedWriter,
    ): Pair<String?, Map<String, UciOptionSpec>> = coroutineScope {
        val completed = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val watchdog = launch(ioDispatcher) {
            delay(handshakeTimeoutMs)
            if (!completed.get()) {
                timedOut.set(true)
                proc.destroyForcibly()
            }
        }

        try {
            synchronized(writeLock) {
                writer.write("uci\n")
                writer.flush()
            }
            var parsedName: String? = null
            val opts = LinkedHashMap<String, UciOptionSpec>()
            while (true) {
                val line = readLineSafe(reader)
                    ?: throw IllegalStateException(
                        if (timedOut.get()) "Stockfish UCI handshake timed out" else "Stockfish exited during UCI handshake"
                    )
                UciParser.parseIdName(line)?.let { parsedName = it }
                UciParser.parseOptionLine(line)?.let { spec ->
                    opts[spec.name.lowercase()] = spec
                }
                if (line.trim() == "uciok") {
                    break
                }
            }
            completed.set(true)
            parsedName to opts
        } finally {
            watchdog.cancel()
        }
    }

    private suspend fun applyOptionsUnlocked(config: ChessConfig, force: Boolean) {
        val proc = activeProcess ?: return
        val reader = activeReader ?: return
        val opts = advertisedOptionsMap
        val budget = thermalGovernor?.budgetFor(config)
        val effThreads = (budget?.threads ?: config.threads).coerceAtLeast(1)
        val effHash = config.hashMb.coerceIn(16, 1024)
        val effMultiPv = config.multipv.coerceIn(1, MAX_MULTIPV)
        val effSkill = config.skillLevel.coerceIn(0, 20)
        // Auto-enable UCI_ShowWDL whenever supported unless caller explicitly disabled it.
        val effShowWdl = if (opts.containsKey("uci_showwdl")) config.showWdl else false

        var sentAny = false

        fun maybeSend(keyLower: String, valueStr: String, alreadySent: Boolean) {
            if (alreadySent && !force) return
            val spec = opts[keyLower]
            if (opts.isNotEmpty()) {
                if (spec == null || spec.type == UciOptionType.BUTTON) return
                writeLineUnlocked("setoption name ${spec.name} value $valueStr")
                sentAny = true
            } else {
                // Fallback when mocked engine sent empty option registry before uciok
                writeLineUnlocked("setoption name $keyLower value $valueStr")
                sentAny = true
            }
        }

        if (opts.containsKey("uci_showwdl")) {
            supportsWdlValue = true
            maybeSend("uci_showwdl", effShowWdl.toString(), lastSentShowWdl == effShowWdl)
            lastSentShowWdl = effShowWdl
        } else {
            supportsWdlValue = false
        }

        maybeSend("threads", effThreads.toString(), lastSentThreads == effThreads)
        lastSentThreads = effThreads

        maybeSend("hash", effHash.toString(), lastSentHash == effHash)
        lastSentHash = effHash

        maybeSend("skill level", effSkill.toString(), lastSentSkillLevel == effSkill)
        lastSentSkillLevel = effSkill

        maybeSend("multipv", effMultiPv.toString(), lastSentMultiPv == effMultiPv)
        lastSentMultiPv = effMultiPv

        if (sentAny || force) {
            awaitReadyOkUnlocked(proc, reader)
        }
    }

    private suspend fun awaitReadyOkUnlocked(proc: EngineProcess, reader: BufferedReader) = coroutineScope {
        val completed = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val watchdog = launch(ioDispatcher) {
            delay(handshakeTimeoutMs)
            if (!completed.get()) {
                timedOut.set(true)
                proc.destroyForcibly()
            }
        }
        try {
            writeLineUnlocked("isready")
            while (true) {
                val line = readLineSafe(reader)
                    ?: throw IllegalStateException(
                        if (timedOut.get()) "Stockfish timed out waiting for readyok" else "Stockfish exited during isready"
                    )
                if (line.trim() == "readyok") {
                    break
                }
            }
            completed.set(true)
        } finally {
            watchdog.cancel()
        }
    }

    private suspend fun runAnalysisOnceUnlocked(
        fen: String,
        sideToMove: Int,
        effDepth: Int?,
        effTimeMs: Long?,
        myGen: Long,
    ): SingleRunOutcome {
        val proc = activeProcess ?: return SingleRunOutcome.Terminated
        val reader = activeReader ?: return SingleRunOutcome.Terminated

        val goCmd = buildString {
            append("go")
            if (effDepth != null && effDepth > 0) {
                append(" depth ").append(effDepth)
            }
            if (effTimeMs != null && effTimeMs > 0L) {
                append(" movetime ").append(effTimeMs)
            }
        }

        val budgetMs = (effTimeMs ?: DEFAULT_DEPTH_BUDGET_BASE_MS) * 2L + analysisGraceMs
        val searchDone = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val coroutineCancelled = AtomicBoolean(false)

        val jobHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                coroutineCancelled.set(true)
                sendStopIfSearching()
            }
        }

        return coroutineScope {
            val watchdog = launch(ioDispatcher) {
                delay(budgetMs)
                if (!searchDone.get()) {
                    timedOut.set(true)
                    log.severe("Stockfish analysis wedged after ${budgetMs}ms; force-killing process")
                    proc.destroyForcibly()
                }
            }

            try {
                val t0 = System.nanoTime()
                var abortedBeforeSend = false
                synchronized(writeLock) {
                    if (coroutineCancelled.get() || isSupersededOrCancelled(myGen)) {
                        abortedBeforeSend = true
                    } else {
                        val w = activeWriter ?: throw IllegalStateException("Engine writer is closed")
                        w.write("position fen $fen\n")
                        w.write("$goCmd\n")
                        w.flush()
                        searchInFlightGen = myGen
                        searchStopSent = false
                        searchInFlightProc = proc
                    }
                }
                if (abortedBeforeSend) {
                    if (coroutineCancelled.get()) {
                        throw CancellationException("Analysis coroutine cancelled")
                    }
                    return@coroutineScope SingleRunOutcome.Cancelled
                }

                val byPv = LinkedHashMap<Int, RawUciInfo>()
                var bestMoveToken: String? = null

                while (true) {
                    val staleOrCancelled = coroutineCancelled.get() || isSupersededOrCancelled(myGen)
                    if (staleOrCancelled && !searchStopSent) {
                        sendStopIfSearching()
                    }

                    val line = try {
                        reader.readLine()
                    } catch (t: Throwable) {
                        null
                    }

                    if (line == null) {
                        if (timedOut.get()) {
                            crashed = true
                            started = false
                            activeProcess = null
                            closeActiveStreamsQuietly()
                            return@coroutineScope SingleRunOutcome.TimedOut
                        }
                        if (coroutineCancelled.get()) {
                            throw CancellationException("Analysis coroutine cancelled")
                        }
                        if (isSupersededOrCancelled(myGen)) {
                            crashed = true
                            started = false
                            activeProcess = null
                            closeActiveStreamsQuietly()
                            return@coroutineScope SingleRunOutcome.Cancelled
                        }
                        crashed = true
                        started = false
                        activeProcess = null
                        closeActiveStreamsQuietly()
                        return@coroutineScope SingleRunOutcome.Terminated
                    }

                    UciParser.parseInfoLine(line)?.let { raw ->
                        val prev = byPv[raw.multipv]
                        // Prefer exact score over aspiration bound at identical depth, otherwise keep latest PV.
                        val replace = prev == null ||
                            raw.depth > prev.depth ||
                            !raw.isBound ||
                            prev.isBound
                        if (replace) {
                            byPv[raw.multipv] = raw
                        }
                    }

                    if (line.trimStart().startsWith("bestmove ")) {
                        bestMoveToken = UciParser.parseBestMoveLine(line)
                        break
                    }
                }

                searchDone.set(true)
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

                if (coroutineCancelled.get()) {
                    throw CancellationException("Analysis coroutine cancelled")
                }
                if (isSupersededOrCancelled(myGen) || searchStopSent) {
                    return@coroutineScope SingleRunOutcome.Cancelled
                }

                val lines: MutableList<AnalysisLine> = byPv.keys.sorted()
                    .map { key -> UciParser.toWhitePerspectiveLine(byPv.getValue(key), sideToMove) }
                    .toMutableList()

                if (lines.isEmpty() && bestMoveToken != null) {
                    lines.add(AnalysisLine(multipv = 1, move = bestMoveToken, pv = listOf(bestMoveToken)))
                }

                val threat = lines.firstOrNull()?.pv?.getOrNull(1)
                SingleRunOutcome.Success(
                    AnalysisResult(
                        fen = fen,
                        lines = lines,
                        threatMove = threat,
                        elapsedMs = elapsedMs,
                    )
                )
            } finally {
                searchDone.set(true)
                searchInFlightProc = null
                searchInFlightGen = 0L
                searchStopSent = false
                watchdog.cancel()
                jobHandle?.dispose()
            }
        }
    }

    private fun ensureEngineUnlocked(): Boolean {
        val proc = activeProcess
        return started && proc != null && proc.isAlive && !crashed
    }

    private fun isSupersededOrCancelled(myGen: Long): Boolean =
        generationCounter.get() != myGen || cancelledUpToGen.get() >= myGen

    private fun sendStopIfSearching() {
        val proc = searchInFlightProc ?: return
        synchronized(writeLock) {
            if (searchInFlightProc !== proc || searchStopSent) return
            val w = activeWriter ?: return
            try {
                if (proc.isAlive) {
                    w.write("stop\n")
                    w.flush()
                    searchStopSent = true
                }
            } catch (_: Throwable) {
                // Process already terminating
            }
        }
    }

    private fun writeLineUnlocked(cmd: String) {
        synchronized(writeLock) {
            val w = activeWriter ?: throw IllegalStateException("Engine writer is closed")
            w.write(cmd)
            w.write("\n")
            w.flush()
        }
    }

    private fun writeLinesUnlocked(cmds: List<String>) {
        synchronized(writeLock) {
            val w = activeWriter ?: throw IllegalStateException("Engine writer is closed")
            for (cmd in cmds) {
                w.write(cmd)
                w.write("\n")
            }
            w.flush()
        }
    }

    private fun readLineSafe(reader: BufferedReader): String? = try {
        reader.readLine()
    } catch (_: Throwable) {
        null
    }

    private fun resetSentOptionCache() {
        lastSentThreads = null
        lastSentHash = null
        lastSentMultiPv = null
        lastSentSkillLevel = null
        lastSentShowWdl = null
    }

    private sealed interface SingleRunOutcome {
        data class Success(val result: AnalysisResult) : SingleRunOutcome
        data object Cancelled : SingleRunOutcome
        data object TimedOut : SingleRunOutcome
        data object Terminated : SingleRunOutcome
    }

    companion object {
        const val MAX_MULTIPV = 3
        const val DEFAULT_ANALYSIS_GRACE_MS = 5_000L
        const val DEFAULT_STOP_LOCK_TIMEOUT_MS = 5_000L
        const val DEFAULT_HANDSHAKE_TIMEOUT_MS = 10_000L
        const val DEFAULT_DEPTH_BUDGET_BASE_MS = 10_000L
        const val QUIT_WAIT_MS = 1_500L
    }
}
