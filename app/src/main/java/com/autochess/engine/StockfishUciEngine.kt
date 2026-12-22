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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * UCI wrapper around the bundled native Stockfish binary (`libstockfish.so` in `nativeLibraryDir`).
 *
 * Concurrency & timeout safety guarantees:
 * - stdout is drained by a dedicated daemon reader thread into a bounded-wait [LinkedBlockingQueue],
 *   so a hung Stockfish subprocess NEVER blocks `readLine()` past its deadline.
 * - All UCI commands share a single serialized owner (`mutex`), and any timeout, stop, or protocol
 *   desync destroys the process immediately so stale `bestmove` output can never corrupt the next search.
 * - [shutdown] destroys the subprocess non-blockingly (`destroyForcibly` + background stream close),
 *   so calling it from Android's main thread (`Service.onDestroy`) never stalls UI teardown.
 */
class StockfishUciEngine private constructor(
    private val commandProvider: () -> List<String>?
) : ChessEngine {

    constructor(context: Context) : this({
        val file = File(context.applicationContext.applicationInfo.nativeLibraryDir, "libstockfish.so")
        if (file.exists() && file.canExecute()) listOf(file.absolutePath) else null
    })

    companion object {
        private const val TAG = "StockfishUciEngine"
        private const val EOF_SENTINEL = "\u0000__STOCKFISH_EOF__\u0000"
        private const val HANDSHAKE_TIMEOUT_MS = 5_000L
        private const val READY_TIMEOUT_MS = 3_000L
        private const val STOP_DRAIN_TIMEOUT_MS = 800L

        /** Internal factory for JVM tests with mock subprocesses. */
        internal fun forCommand(command: List<String>): StockfishUciEngine =
            StockfishUciEngine { command }
    }

    private class ProcessSession(
        val process: Process,
        val writer: BufferedWriter,
        val reader: BufferedReader,
        val lineQueue: LinkedBlockingQueue<String>,
        val readerThread: Thread
    ) {
        val writeLock = Any()
        val closed = AtomicBoolean(false)

        fun sendLine(cmd: String) {
            synchronized(writeLock) {
                if (closed.get()) throw IllegalStateException("UCI session closed")
                writer.write(cmd)
                writer.newLine()
                writer.flush()
            }
        }

        fun trySendLine(cmd: String) {
            try {
                sendLine(cmd)
            } catch (_: Exception) {
            }
        }

        fun pollLine(deadlineMs: Long): String? {
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0L) return null
            val item = try {
                lineQueue.poll(remaining, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } ?: return null
            return if (item === EOF_SENTINEL) null else item
        }

        /**
         * Non-blocking termination safe to invoke from any thread (including Android's main thread).
         * Destroys the subprocess first so any blocked reader immediately gets EOF, then closes
         * pipes on a background daemon thread.
         */
        fun terminateAsync() {
            if (!closed.compareAndSet(false, true)) return
            try {
                process.destroyForcibly()
            } catch (_: Exception) {
            }
            readerThread.interrupt()
            Thread({
                try {
                    writer.close()
                } catch (_: Exception) {
                }
                try {
                    reader.close()
                } catch (_: Exception) {
                }
            }, "StockfishClose").apply {
                isDaemon = true
                start()
            }
        }
    }

    override var name: String = "Stockfish"
        private set

    private val mutex = Mutex()
    private val sessionRef = AtomicReference<ProcessSession?>(null)
    private val stopRequested = AtomicBoolean(false)
    private var initialized = false

    fun isAvailable(): Boolean = commandProvider() != null

    override suspend fun initialize(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            initializeLocked()
        }
    }

    private fun initializeLocked(): Boolean {
        val existing = sessionRef.get()
        if (initialized && existing != null && !existing.closed.get() && existing.process.isAlive) {
            return true
        }
        teardownSession()

        val cmd = commandProvider()
        if (cmd.isNullOrEmpty()) {
            Log.w(TAG, "Stockfish command unavailable")
            return false
        }

        return try {
            val pb = ProcessBuilder(cmd)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val w = BufferedWriter(OutputStreamWriter(proc.outputStream))
            val r = BufferedReader(InputStreamReader(proc.inputStream))
            val queue = LinkedBlockingQueue<String>()
            val readerThread = Thread({
                try {
                    while (true) {
                        val line = r.readLine() ?: break
                        queue.offer(line)
                    }
                } catch (_: Exception) {
                } finally {
                    queue.offer(EOF_SENTINEL)
                }
            }, "StockfishReader").apply {
                isDaemon = true
                start()
            }

            val session = ProcessSession(proc, w, r, queue, readerThread)
            sessionRef.set(session)

            session.sendLine("uci")
            var uciOk = false
            val uciDeadline = System.currentTimeMillis() + HANDSHAKE_TIMEOUT_MS
            while (System.currentTimeMillis() < uciDeadline) {
                val line = session.pollLine(uciDeadline) ?: break
                if (line.startsWith("id name ")) {
                    name = line.removePrefix("id name ").trim()
                }
                if (line.trim() == "uciok") {
                    uciOk = true
                    break
                }
            }
            if (!uciOk) {
                Log.e(TAG, "Stockfish timed out waiting for uciok")
                teardownSession()
                return false
            }

            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            session.sendLine("setoption name Threads value $threads")
            session.sendLine("setoption name Hash value 32")

            if (!awaitReady(session, READY_TIMEOUT_MS)) {
                Log.e(TAG, "Stockfish timed out waiting for readyok")
                teardownSession()
                return false
            }

            initialized = true
            stopRequested.set(false)
            Log.i(TAG, "Initialized $name with $threads threads")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Stockfish", e)
            teardownSession()
            false
        }
    }

    override suspend fun findBestMove(game: ChessGame, moveTimeMs: Int): EngineResult? =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                stopRequested.set(false)
                if (!initializeLocked()) return@withLock null
                val session = sessionRef.get() ?: return@withLock null

                try {
                    val posCmd = if (game.initialFen == ChessGame.START_FEN) {
                        val moves = game.uciMoves()
                        if (moves.isEmpty()) "position startpos"
                        else "position startpos moves ${moves.joinToString(" ")}"
                    } else {
                        "position fen ${game.toFen()}"
                    }

                    // Drain any stale queued lines and verify sync before starting a new search
                    session.lineQueue.clear()
                    if (!awaitReady(session, READY_TIMEOUT_MS)) {
                        Log.w(TAG, "Stockfish failed readyok before search; restarting session")
                        teardownSession()
                        return@withLock null
                    }

                    if (stopRequested.get()) {
                        return@withLock null
                    }

                    session.sendLine(posCmd)
                    val clampedTime = moveTimeMs.coerceIn(80, 10_000)
                    session.sendLine("go movetime $clampedTime")

                    var bestUci: String? = null
                    var lastDepth = 0
                    var lastCp: Int? = null
                    var lastMate: Int? = null
                    var gotBestMoveLine = false

                    val deadline = System.currentTimeMillis() + clampedTime + 3_500L
                    while (System.currentTimeMillis() < deadline) {
                        val waitUntil = if (stopRequested.get()) {
                            minOf(deadline, System.currentTimeMillis() + STOP_DRAIN_TIMEOUT_MS)
                        } else {
                            deadline
                        }
                        val line = session.pollLine(waitUntil) ?: break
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
                            gotBestMoveLine = true
                            val tokens = line.trim().split(Regex("\\s+"))
                            if (tokens.size >= 2 && tokens[1] != "(none)") {
                                bestUci = tokens[1]
                            }
                            break
                        }
                    }

                    if (!gotBestMoveLine) {
                        // Timed out or stopped before bestmove arrived: kill process so no late
                        // bestmove can poison the next search!
                        Log.w(TAG, "Stockfish did not return bestmove before deadline; restarting process")
                        teardownSession()
                        return@withLock null
                    }

                    if (stopRequested.get()) {
                        // We consumed bestmove cleanly after stop, so session remains synchronized.
                        return@withLock null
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
                    teardownSession()
                    null
                }
            }
        }

    private fun awaitReady(session: ProcessSession, timeoutMs: Long): Boolean {
        session.sendLine("isready")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val line = session.pollLine(deadline) ?: return false
            if (line.trim() == "readyok") return true
        }
        return false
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
        stopRequested.set(true)
        sessionRef.get()?.trySendLine("stop")
    }

    override fun shutdown() {
        stopRequested.set(true)
        teardownSession()
    }

    private fun teardownSession() {
        initialized = false
        val session = sessionRef.getAndSet(null)
        session?.terminateAsync()
    }
}
