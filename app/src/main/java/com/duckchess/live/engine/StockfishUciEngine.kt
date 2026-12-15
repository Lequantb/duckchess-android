package com.duckchess.live.engine

import android.content.Context
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.EngineLine
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.LinkedHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

/**
 * Native Stockfish 19 UCI engine running directly via ProcessBuilder on libstockfish.so.
 * If native ARM execution is unsupported or crashes (e.g. x86_64 BlueStacks Houdini),
 * automatically switches to WebViewStockfishEngine (Stockfish WASM/ASM.js) and then FallbackTacticalEngine.
 */
class StockfishUciEngine(private val context: Context) {
    private data class AnalysisCacheKey(
        val fen: String,
        val movetimeMs: Int,
        val multipv: Int,
        val elo: Int?
    )

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "duckchess-stockfish").apply { isDaemon = true }
    }
    private val wasmEngine by lazy { WebViewStockfishEngine(context) }
    private val fallback = FallbackTacticalEngine()
    private val generation = AtomicLong(0L)

    private val cacheLock = Any()
    private val analysisCache = object : LinkedHashMap<AnalysisCacheKey, AnalysisSnapshot>(96, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<AnalysisCacheKey, AnalysisSnapshot>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    private var process: Process? = null
    private var reader: BufferedReader? = null
    private var writer: BufferedWriter? = null
    private var nativeFailed = false
    private var configuredElo: Int? = Int.MIN_VALUE
    private var configuredWasmSkill: Int = -1
    private var pendingNativeBestMoves: Int = 0
    private var pendingWasmBestMoves: Int = 0
    private var consecutiveWasmTimeouts: Int = 0
    private val writeLock = Any()

    @Volatile
    private var nativeSearchActive = false

    @Volatile
    private var wasmSearchActive = false

    private fun getCachedAnalysis(key: AnalysisCacheKey): AnalysisSnapshot? {
        synchronized(cacheLock) {
            return analysisCache[key]
        }
    }

    private fun putCachedAnalysis(key: AnalysisCacheKey, snapshot: AnalysisSnapshot) {
        synchronized(cacheLock) {
            analysisCache[key] = snapshot
        }
    }

    fun stopCurrentSearch() {
        generation.incrementAndGet()
        requestActiveSearchStop()
    }

    private fun requestActiveSearchStop() {
        if (nativeSearchActive) {
            sendCommand("stop")
        }
        if (wasmSearchActive) {
            wasmEngine.sendCommand("stop")
        }
    }

    fun analyzeAsync(
        pos: ChessPosition,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        onResult: (AnalysisSnapshot) -> Unit
    ) {
        val reqGen = generation.incrementAndGet()
        requestActiveSearchStop()
        executor.execute {
            if (reqGen != generation.get()) return@execute
            val result = analyzeSync(pos, movetimeMs, multipv, elo, reqGen)
            if (reqGen == generation.get()) {
                onResult(result)
            }
        }
    }

    fun analyzeSync(
        pos: ChessPosition,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        reqGen: Long = generation.get()
    ): AnalysisSnapshot {
        val requestedPv = multipv.coerceAtLeast(1)
        val cacheKey = AnalysisCacheKey(pos.toFen(), movetimeMs, requestedPv, elo)
        getCachedAnalysis(cacheKey)?.let { return it }

        if (!nativeFailed && ensureStarted()) {
            try {
                return runUciSearch(pos, movetimeMs, requestedPv, elo, reqGen, cacheKey)
            } catch (_: Exception) {
                destroyProcess()
                nativeFailed = true
            }
        } else {
            nativeFailed = true
        }

        val wasReady = wasmEngine.isReady
        if (wasmEngine.ensureStarted()) {
            if (!wasReady) {
                configuredWasmSkill = -1
                pendingWasmBestMoves = 0
                consecutiveWasmTimeouts = 0
            }
            try {
                val result = runWasmUciSearch(pos, movetimeMs, requestedPv, elo, reqGen, cacheKey)
                consecutiveWasmTimeouts = 0
                return result
            } catch (e: Exception) {
                consecutiveWasmTimeouts++
                val fatalError = !wasmEngine.isReady || e.message?.startsWith("__error__:") == true
                if (fatalError || consecutiveWasmTimeouts >= 2) {
                    consecutiveWasmTimeouts = 0
                    configuredWasmSkill = -1
                    pendingWasmBestMoves = 0
                    wasmEngine.destroy()
                }
            }
        }
        return fallback.analyze(pos, movetimeMs, requestedPv)
    }

    private fun ensureStarted(): Boolean {
        val existing = process
        if (existing != null) {
            if (existing.isAlive && writer != null && reader != null) {
                return true
            }
            destroyProcess()
        }
        val libDir = context.applicationInfo?.nativeLibraryDir ?: return false
        val bin = File(libDir, "libstockfish.so")
        if (!bin.exists()) return false
        if (!bin.canExecute()) {
            bin.setExecutable(true)
        }
        return try {
            val pb = ProcessBuilder(bin.absolutePath)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val r = BufferedReader(InputStreamReader(proc.inputStream))
            val w = BufferedWriter(OutputStreamWriter(proc.outputStream))
            process = proc
            reader = r
            writer = w
            pendingNativeBestMoves = 0

            sendCommand("uci")
            var gotUciOk = false
            val deadline = System.currentTimeMillis() + 1800L
            while (System.currentTimeMillis() < deadline) {
                val line = r.readLine() ?: break
                if (line.trim() == "uciok") {
                    gotUciOk = true
                    break
                }
            }
            if (!gotUciOk) {
                destroyProcess()
                return false
            }
            sendCommand("setoption name Threads value 2")
            sendCommand("setoption name Hash value 32")
            if (!awaitNativeReady(r, 1500L)) {
                destroyProcess()
                return false
            }
            configuredElo = Int.MIN_VALUE
            true
        } catch (_: Exception) {
            destroyProcess()
            false
        }
    }

    private fun runUciSearch(
        pos: ChessPosition,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        reqGen: Long,
        cacheKey: AnalysisCacheKey
    ): AnalysisSnapshot {
        val legalCount = pos.legalMoves().size
        if (legalCount == 0) {
            val eval = if (pos.isInCheck()) {
                EvalScore(EvalType.MATE, if (pos.whiteToMove) -1 else 1)
            } else {
                EvalScore(EvalType.CP, 0)
            }
            return AnalysisSnapshot(pos.toFen(), null, null, eval, 0, emptyList())
        }

        val r = reader ?: throw IOException("Native Stockfish reader unavailable")
        if (pendingNativeBestMoves > 0) {
            sendCommand("stop")
            val drainDeadline = System.currentTimeMillis() + 1500L
            while (pendingNativeBestMoves > 0 && System.currentTimeMillis() < drainDeadline) {
                val line = r.readLine() ?: throw IOException("Native Stockfish stream closed during drain")
                if (line.startsWith("bestmove ")) {
                    pendingNativeBestMoves = (pendingNativeBestMoves - 1).coerceAtLeast(0)
                }
            }
            if (pendingNativeBestMoves > 0) {
                throw IOException("Native Stockfish failed to drain pending bestmove")
            }
        }

        if (!awaitNativeReady(r, 1500L)) {
            throw IOException("Native Stockfish failed isready sync")
        }

        if (elo != configuredElo) {
            if (elo == null) {
                sendCommand("setoption name UCI_LimitStrength value false")
            } else {
                val clamped = elo.coerceIn(1320, 3190)
                sendCommand("setoption name UCI_LimitStrength value true")
                sendCommand("setoption name UCI_Elo value $clamped")
            }
            configuredElo = elo
        }

        val searchPv = if (multipv >= 1 && legalCount >= 2) {
            max(2, multipv).coerceIn(1, min(6, legalCount))
        } else {
            multipv.coerceIn(1, min(6, legalCount))
        }
        sendCommand("setoption name MultiPV value $searchPv")
        sendCommand("position fen ${pos.toFen()}")
        nativeSearchActive = true
        var sentStop = false
        try {
            pendingNativeBestMoves++
            sendCommand("go movetime ${movetimeMs.coerceIn(50, 30_000)}")

            val pvMap = HashMap<Int, EngineLine>()
            val turnSign = if (pos.whiteToMove) 1 else -1
            var bestMove: String? = null
            var gotBestMove = false
            val timeoutAt = System.currentTimeMillis() + movetimeMs + 2500L

            while (System.currentTimeMillis() < timeoutAt) {
                if (!sentStop && reqGen != generation.get()) {
                    sendCommand("stop")
                    sentStop = true
                }
                val line = r.readLine() ?: break
                if (line.startsWith("info ") && line.contains(" pv ")) {
                    val parsed = parseInfoLine(pos, line, turnSign)
                    if (parsed != null) {
                        pvMap[parsed.rank] = parsed
                    }
                } else if (line.startsWith("bestmove ")) {
                    pendingNativeBestMoves = (pendingNativeBestMoves - 1).coerceAtLeast(0)
                    gotBestMove = true
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 2 && parts[1] != "(none)") {
                        bestMove = parts[1]
                    }
                    break
                }
            }

            if (!gotBestMove && pvMap.isEmpty()) {
                throw IOException("Native Stockfish terminated before producing analysis")
            }

            val snapshot = buildSnapshotFromPvMap(pos, pvMap, bestMove, multipv)
            if (!sentStop && gotBestMove && reqGen == generation.get() && snapshot.bestMove != null) {
                putCachedAnalysis(cacheKey, snapshot)
            }
            return snapshot
        } finally {
            nativeSearchActive = false
        }
    }

    private fun awaitNativeReady(r: BufferedReader, timeoutMs: Long): Boolean {
        sendCommand("isready")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val line = r.readLine() ?: return false
            if (line.startsWith("bestmove ")) {
                pendingNativeBestMoves = (pendingNativeBestMoves - 1).coerceAtLeast(0)
            }
            if (line.trim() == "readyok") return true
        }
        return false
    }

    private fun awaitWasmReady(timeoutMs: Long): Boolean {
        wasmEngine.sendCommand("isready")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val line = wasmEngine.pollLine(100L) ?: continue
            if (line.startsWith("__error__:")) return false
            if (line.startsWith("bestmove ")) {
                pendingWasmBestMoves = (pendingWasmBestMoves - 1).coerceAtLeast(0)
            }
            if (line.trim() == "readyok") return true
        }
        return false
    }

    private fun runWasmUciSearch(
        pos: ChessPosition,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        reqGen: Long,
        cacheKey: AnalysisCacheKey
    ): AnalysisSnapshot {
        val legalCount = pos.legalMoves().size
        if (legalCount == 0) {
            val eval = if (pos.isInCheck()) {
                EvalScore(EvalType.MATE, if (pos.whiteToMove) -1 else 1)
            } else {
                EvalScore(EvalType.CP, 0)
            }
            return AnalysisSnapshot(pos.toFen(), null, null, eval, 0, emptyList())
        }

        // Drain any pending bestmove from a previously interrupted search BEFORE sending isready
        if (pendingWasmBestMoves > 0) {
            wasmEngine.sendCommand("stop")
            val drainDeadline = System.currentTimeMillis() + 1800L
            while (pendingWasmBestMoves > 0 && System.currentTimeMillis() < drainDeadline) {
                val line = wasmEngine.pollLine(80L) ?: continue
                if (line.startsWith("__error__:")) {
                    throw IOException(line)
                }
                if (line.startsWith("bestmove ")) {
                    pendingWasmBestMoves = (pendingWasmBestMoves - 1).coerceAtLeast(0)
                }
            }
            if (pendingWasmBestMoves > 0) {
                throw IOException("WASM Stockfish failed to drain pending bestmove")
            }
        }

        if (!awaitWasmReady(2200L)) {
            throw IOException("WASM Stockfish failed isready sync")
        }
        if (pendingWasmBestMoves == 0) {
            wasmEngine.clearPendingLines()
        }

        // stockfish.wasm supports Skill Level (0..20), NOT UCI_LimitStrength / UCI_Elo
        val targetSkill = if (elo == null) {
            20
        } else {
            (((elo.coerceIn(1320, 3190) - 1320) * 19) / (3190 - 1320)).coerceIn(0, 19)
        }
        if (targetSkill != configuredWasmSkill) {
            wasmEngine.sendCommand("setoption name Skill Level value $targetSkill")
            configuredWasmSkill = targetSkill
        }

        val searchPv = if (multipv >= 1 && legalCount >= 2) {
            max(2, multipv).coerceIn(1, min(6, legalCount))
        } else {
            multipv.coerceIn(1, min(6, legalCount))
        }
        wasmEngine.sendCommand("setoption name MultiPV value $searchPv")
        wasmEngine.sendCommand("position fen ${pos.toFen()}")
        wasmSearchActive = true
        var sentStop = false
        try {
            pendingWasmBestMoves++
            wasmEngine.sendCommand("go movetime ${movetimeMs.coerceIn(80, 30_000)}")

            val pvMap = HashMap<Int, EngineLine>()
            val turnSign = if (pos.whiteToMove) 1 else -1
            var bestMove: String? = null
            var gotBestMove = false
            val timeoutAt = System.currentTimeMillis() + movetimeMs + 2800L

            while (System.currentTimeMillis() < timeoutAt) {
                if (!sentStop && reqGen != generation.get()) {
                    wasmEngine.sendCommand("stop")
                    sentStop = true
                }
                val line = wasmEngine.pollLine(100L) ?: continue
                if (line.startsWith("__error__:")) {
                    throw IOException(line)
                }
                if (line.startsWith("info ") && line.contains(" pv ")) {
                    val parsed = parseInfoLine(pos, line, turnSign)
                    if (parsed != null) {
                        pvMap[parsed.rank] = parsed
                    }
                } else if (line.startsWith("bestmove ")) {
                    pendingWasmBestMoves = (pendingWasmBestMoves - 1).coerceAtLeast(0)
                    gotBestMove = true
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 2 && parts[1] != "(none)") {
                        bestMove = parts[1]
                    }
                    break
                }
            }

            if (!gotBestMove && pvMap.isEmpty()) {
                throw IOException("WASM Stockfish timed out")
            }

            val snapshot = buildSnapshotFromPvMap(pos, pvMap, bestMove, multipv)
            if (!sentStop && gotBestMove && reqGen == generation.get() && snapshot.bestMove != null) {
                putCachedAnalysis(cacheKey, snapshot)
            }
            return snapshot
        } finally {
            wasmSearchActive = false
        }
    }

    private fun buildSnapshotFromPvMap(
        pos: ChessPosition,
        pvMap: Map<Int, EngineLine>,
        bestMove: String?,
        multipv: Int
    ): AnalysisSnapshot {
        val ordered = pvMap.entries.sortedBy { it.key }.map { it.value }
        val suggestions = MoveQualityClassifier.buildMoveSuggestions(pos, ordered)
            .take(multipv.coerceAtLeast(1))
        val top = ordered.firstOrNull()
        val chosenBest = bestMove ?: top?.move
        val chosenSan = chosenBest?.let { uci -> pos.parseUciMove(uci)?.let { pos.toSan(it) } } ?: top?.san

        return AnalysisSnapshot(
            fen = pos.toFen(),
            bestMove = chosenBest,
            bestSan = chosenSan,
            evaluation = top?.evaluation,
            depth = top?.depth ?: 0,
            suggestions = suggestions
        )
    }

    private fun parseInfoLine(pos: ChessPosition, line: String, turnSign: Int): EngineLine? {
        val tokens = line.split(' ')
        var depth = 0
        var multipv = 1
        var eval: EvalScore? = null
        var pvStart = -1
        var i = 1
        while (i < tokens.size) {
            when (tokens[i]) {
                "depth" -> if (i + 1 < tokens.size) {
                    depth = tokens[i + 1].toIntOrNull() ?: depth
                    i++
                }
                "multipv" -> if (i + 1 < tokens.size) {
                    multipv = tokens[i + 1].toIntOrNull() ?: 1
                    i++
                }
                "score" -> if (i + 2 < tokens.size) {
                    val kind = tokens[i + 1]
                    val rawVal = tokens[i + 2].toIntOrNull()
                    if (rawVal != null) {
                        eval = if (kind == "mate") {
                            EvalScore(EvalType.MATE, rawVal * turnSign)
                        } else if (kind == "cp") {
                            EvalScore(EvalType.CP, rawVal * turnSign)
                        } else null
                    }
                    i += 2
                }
                "pv" -> {
                    pvStart = i + 1
                    break
                }
            }
            i++
        }
        if (pvStart < 0 || pvStart >= tokens.size) return null
        val pvMoves = tokens.subList(pvStart, tokens.size).filter { it.length >= 4 }
        if (pvMoves.isEmpty()) return null
        val firstUci = pvMoves[0]
        val moveObj = pos.parseUciMove(firstUci) ?: return null
        return EngineLine(
            rank = multipv,
            move = moveObj.uci(),
            san = pos.toSan(moveObj),
            evaluation = eval,
            depth = depth,
            pv = pvMoves
        )
    }

    private fun sendCommand(cmd: String) {
        synchronized(writeLock) {
            try {
                val w = writer ?: return
                w.write(cmd)
                w.write('\n'.code)
                w.flush()
            } catch (_: Exception) {
            }
        }
    }

    fun destroyProcess() {
        try {
            writer?.write("quit\n")
            writer?.flush()
        } catch (_: Exception) {
        }
        try {
            process?.destroy()
        } catch (_: Exception) {
        }
        process = null
        reader = null
        writer = null
        pendingNativeBestMoves = 0
    }

    fun shutdown() {
        stopCurrentSearch()
        destroyProcess()
        wasmEngine.destroy()
        executor.shutdownNow()
    }

    companion object {
        private const val MAX_CACHE_ENTRIES = 64
    }
}
