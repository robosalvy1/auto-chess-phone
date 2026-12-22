package com.autochess.engine

import android.content.Context
import android.util.Log
import com.autochess.chess.ChessGame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter

/**
 * UCI wrapper around the bundled native Stockfish 19 binary (libstockfish.so in nativeLibraryDir).
 * Uses `position startpos moves ...` when possible so Stockfish has full repetition history.
 */
class StockfishUciEngine(private val context: Context) : ChessEngine {
    companion object {
        private const val TAG = "StockfishUciEngine"
    }

    override var name: String = "Stockfish 19"
        private set

    private val mutex = Mutex()
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private var initialized = false

    fun binaryFile(): File = File(context.applicationInfo.nativeLibraryDir, "libstockfish.so")

    fun isAvailable(): Boolean {
        val file = binaryFile()
        return file.exists() && file.canExecute()
    }

    override suspend fun initialize(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (initialized && process?.isAlive == true) return@withLock true
            shutdownInternal()

            val bin = binaryFile()
            if (!bin.exists()) {
                Log.w(TAG, "Stockfish binary not found at ${bin.absolutePath}")
                return@withLock false
            }

            try {
                val pb = ProcessBuilder(bin.absolutePath)
                pb.redirectErrorStream(true)
                val proc = pb.start()
                val w = BufferedWriter(OutputStreamWriter(proc.outputStream))
                val r = BufferedReader(InputStreamReader(proc.inputStream))

                process = proc
                writer = w
                reader = r

                sendLine("uci")
                var uciOk = false
                val startMs = System.currentTimeMillis()
                while (System.currentTimeMillis() - startMs < 5000) {
                    val line = r.readLine() ?: break
                    if (line.startsWith("id name ")) {
                        name = line.removePrefix("id name ").trim()
                    }
                    if (line.trim() == "uciok") {
                        uciOk = true
                        break
                    }
                }
                if (!uciOk) {
                    Log.e(TAG, "Stockfish did not respond with uciok")
                    shutdownInternal()
                    return@withLock false
                }

                val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
                sendLine("setoption name Threads value $threads")
                sendLine("setoption name Hash value 32")
                sendLine("isready")

                var ready = false
                val readyStart = System.currentTimeMillis()
                while (System.currentTimeMillis() - readyStart < 5000) {
                    val line = r.readLine() ?: break
                    if (line.trim() == "readyok") {
                        ready = true
                        break
                    }
                }
                if (!ready) {
                    Log.e(TAG, "Stockfish did not respond with readyok")
                    shutdownInternal()
                    return@withLock false
                }

                initialized = true
                Log.i(TAG, "Initialized $name with $threads threads")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start Stockfish", e)
                shutdownInternal()
                false
            }
        }
    }

    override suspend fun findBestMove(game: ChessGame, moveTimeMs: Int): EngineResult? =
        withContext(Dispatchers.IO) {
            if (!initialized || process?.isAlive != true) {
                if (!initialize()) return@withContext null
            }

            mutex.withLock {
                val r = reader ?: return@withLock null
                try {
                    val posCmd = if (game.initialFen == ChessGame.START_FEN) {
                        val moves = game.uciMoves()
                        if (moves.isEmpty()) "position startpos"
                        else "position startpos moves ${moves.joinToString(" ")}"
                    } else {
                        "position fen ${game.toFen()}"
                    }

                    sendLine("isready")
                    while (true) {
                        val line = r.readLine() ?: return@withLock null
                        if (line.trim() == "readyok") break
                    }

                    sendLine(posCmd)
                    val clampedTime = moveTimeMs.coerceIn(80, 10_000)
                    sendLine("go movetime $clampedTime")

                    var bestUci: String? = null
                    var lastDepth = 0
                    var lastCp: Int? = null
                    var lastMate: Int? = null

                    val deadline = System.currentTimeMillis() + clampedTime + 5000L
                    while (System.currentTimeMillis() < deadline) {
                        val line = r.readLine() ?: break
                        if (line.startsWith("info ")) {
                            parseInfo(line)?.let { (d, cp, mate) ->
                                if (d > 0) lastDepth = d
                                if (cp != null) {
                                    lastCp = cp
                                    lastMate = null
                                }
                                if (mate != null) {
                                    lastMate = mate
                                    lastCp = null
                                }
                            }
                        } else if (line.startsWith("bestmove ")) {
                            val tokens = line.trim().split(Regex("\\s+"))
                            if (tokens.size >= 2 && tokens[1] != "(none)") {
                                bestUci = tokens[1]
                            }
                            break
                        }
                    }

                    val legal = bestUci?.let { game.findLegalMoveByUci(it) }
                    if (legal == null) {
                        Log.w(TAG, "Stockfish returned invalid/empty move '$bestUci' for ${game.toFen()}")
                        return@withLock null
                    }

                    EngineResult(
                        bestMove = legal,
                        scoreCp = lastCp,
                        mateIn = lastMate,
                        depth = lastDepth,
                        engineName = name
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Error during Stockfish search", e)
                    shutdownInternal()
                    null
                }
            }
        }

    private fun parseInfo(line: String): Triple<Int, Int?, Int?>? {
        val tokens = line.split(Regex("\\s+"))
        var depth = 0
        var cp: Int? = null
        var mate: Int? = null
        var i = 1
        while (i < tokens.size) {
            when (tokens[i]) {
                "depth" -> if (i + 1 < tokens.size) depth = tokens[i + 1].toIntOrNull() ?: 0
                "score" -> {
                    if (i + 2 < tokens.size) {
                        when (tokens[i + 1]) {
                            "cp" -> cp = tokens[i + 2].toIntOrNull()
                            "mate" -> mate = tokens[i + 2].toIntOrNull()
                        }
                    }
                }
            }
            i++
        }
        return if (depth > 0 || cp != null || mate != null) Triple(depth, cp, mate) else null
    }

    override fun stopSearch() {
        try {
            writer?.apply {
                write("stop\n")
                flush()
            }
        } catch (_: Exception) {
        }
    }

    override fun shutdown() {
        shutdownInternal()
    }

    private fun sendLine(cmd: String) {
        val w = writer ?: throw IllegalStateException("Stockfish writer closed")
        w.write(cmd)
        w.newLine()
        w.flush()
    }

    private fun shutdownInternal() {
        initialized = false
        try {
            writer?.write("quit\n")
            writer?.flush()
        } catch (_: Exception) {
        }
        try {
            writer?.close()
        } catch (_: Exception) {
        }
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        try {
            process?.destroy()
        } catch (_: Exception) {
        }
        writer = null
        reader = null
        process = null
    }
}
