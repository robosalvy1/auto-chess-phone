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
import java.util.concurrent.atomic.AtomicLong

/**
 * UCI wrapper around the bundled native Stockfish binary (`libstockfish.so` in `nativeLibraryDir`).
 *
 * Concurrency & timeout safety guarantees:
 * - A single [stateLock] owns process publication and [isShutdown], so [shutdown] racing with
 *   [initialize] can never orphan a newly spawned process.
 * - stdout is drained by a dedicated daemon reader thread into a bounded-wait [LinkedBlockingQueue];
 *   [stopSearch] offers [STOP_WAKE_SENTINEL] to wake any blocked poll immediately and dispatches
 *   `"stop"` off the caller thread.
 * - [shutdown] never performs blocking pipe I/O or waits on the caller thread (safe from `onDestroy`).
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
        private const val STOP_WAKE_SENTINEL = "\u0000__STOCKFISH_STOP_WAKE__\u0000"
        private const val HANDSHAKE_TIMEOUT_MS = 5_000L
        private const val READY_TIMEOUT_MS = 3_000L
        private const val STOP_DRAIN_TIMEOUT_MS = 350L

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
        @Volatile
        var activeSearchId: Long = 0L

        fun sendLine(cmd: String) {
            synchronized(writeLock) {
                if (closed.get()) throw IllegalStateException("UCI session closed")
                writer.write(cmd)
                writer.newLine()
                writer.flush()
            }
        }

        fun sendGoForSearch(searchId: Long, goCmd: String) {
            synchronized(writeLock) {
                if (closed.get()) throw IllegalStateException("UCI session closed")
                activeSearchId = searchId
                writer.write(goCmd)
                writer.newLine()
                writer.flush()
            }
        }

        fun clearActiveSearch(searchId: Long) {
            synchronized(writeLock) {
                if (activeSearchId == searchId) {
                    activeSearchId = 0L
                }
            }
        }

        /**
         * Scopes the asynchronous `stop` write to the currently active [targetSearchId] so a delayed
         * stop thread from a finished search can NEVER interrupt the next search on the same process.
         */
        fun sendStopForActiveSearchAsync() {
            val targetSearchId = synchronized(writeLock) { activeSearchId }
            if (targetSearchId == 0L) return
            lineQueue.offer(STOP_WAKE_SENTINEL)
            Thread({
                try {
                    synchronized(writeLock) {
                        if (!closed.get() && activeSearchId == targetSearchId) {
                            writer.write("stop\n")
                            writer.flush()
                        }
                    }
                } catch (_: Exception) {
                }
            }, "StockfishStop-$targetSearchId").apply {
                isDaemon = true
                start()
            }
        }

        /**
         * Returns the next line, [STOP_WAKE_SENTINEL] if woken by stop/shutdown,
         * or `null` on EOF or deadline expiry.
         */
        fun pollLineOrWake(deadlineMs: Long): String? {
            val remaining = deadlineMs - System.nanoTime() / 1_000_000L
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
         * Fully off-thread process termination and pipe closure (never blocks caller/main thread).
         */
        fun terminateAsync() {
            if (!closed.compareAndSet(false, true)) return
            lineQueue.offer(EOF_SENTINEL)
            Thread({
                try {
                    process.destroyForcibly()
                } catch (_: Exception) {
                }
                readerThread.interrupt()
                try {
                    writer.close()
                } catch (_: Exception) {
                }
                try {
                    reader.close()
                } catch (_: Exception) {
                }
            }, "StockfishTerminate").apply {
                isDaemon = true
                start()
            }
        }
    }

    override var name: String = "Stockfish"
        private set

    private val searchMutex = Mutex()
    private val stateLock = Any()
    private val searchIdGen = AtomicLong(0L)
    private var currentSession: ProcessSession? = null
    private var lastSpawnedProcess: Process? = null
    private var initialized = false
    @Volatile
    private var isShutdown = false
    private val stopRequested = AtomicBoolean(false)

    /** Visible to unit tests to inspect the actual OS Process handle even after shutdown clears `currentSession`. */
    internal fun lastProcessForTest(): Process? = synchronized(stateLock) { lastSpawnedProcess }

    fun isAvailable(): Boolean = commandProvider() != null

    override suspend fun initialize(): Boolean = withContext(Dispatchers.IO) {
        searchMutex.withLock {
            initializeLocked()
        }
    }

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    private fun initializeLocked(): Boolean {
        synchronized(stateLock) {
            if (isShutdown) return false
            val existing = currentSession
            if (initialized && existing != null && !existing.closed.get() && existing.process.isAlive) {
                return true
            }
        }
        teardownSession(markShutdown = false)

        val cmd = commandProvider()
        if (cmd.isNullOrEmpty()) {
            Log.w(TAG, "Stockfish command unavailable")
            return false
        }

        var localSession: ProcessSession? = null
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
            localSession = session

            // Publish under stateLock; if shutdown raced while ProcessBuilder.start() ran,
            // kill the process immediately instead of publishing an orphan.
            synchronized(stateLock) {
                lastSpawnedProcess = proc
                if (isShutdown) {
                    session.terminateAsync()
                    return false
                }
                currentSession = session
            }

            session.sendLine("uci")
            var uciOk = false
            val uciDeadline = monotonicMs() + HANDSHAKE_TIMEOUT_MS
            while (!isShutdown && monotonicMs() < uciDeadline) {
                val line = session.pollLineOrWake(uciDeadline) ?: break
                if (line === STOP_WAKE_SENTINEL) continue
                if (line.startsWith("id name ")) {
                    name = line.removePrefix("id name ").trim()
                }
                if (line.trim() == "uciok") {
                    uciOk = true
                    break
                }
            }
            if (!uciOk || isShutdown) {
                Log.e(TAG, "Stockfish handshake failed or cancelled")
                teardownIfCurrent(session)
                return false
            }

            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            session.sendLine("setoption name Threads value $threads")
            session.sendLine("setoption name Hash value 32")

            if (!awaitReady(session, READY_TIMEOUT_MS) || isShutdown) {
                Log.e(TAG, "Stockfish timed out waiting for readyok")
                teardownIfCurrent(session)
                return false
            }

            synchronized(stateLock) {
                if (isShutdown || currentSession !== session) {
                    session.terminateAsync()
                    return false
                }
                initialized = true
            }
            Log.i(TAG, "Initialized $name with $threads threads")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Stockfish", e)
            localSession?.let { teardownIfCurrent(it) }
            false
        }
    }

    override suspend fun findBestMove(game: ChessGame, moveTimeMs: Int): EngineResult? =
        withContext(Dispatchers.IO) {
            searchMutex.withLock {
                if (isShutdown) return@withLock null
                stopRequested.set(false)
                if (!initializeLocked()) return@withLock null
                val session = synchronized(stateLock) {
                    if (isShutdown) null else currentSession
                } ?: return@withLock null

                try {
                    val posCmd = if (game.initialFen == ChessGame.START_FEN) {
                        val moves = game.uciMoves()
                        if (moves.isEmpty()) "position startpos"
                        else "position startpos moves ${moves.joinToString(" ")}"
                    } else {
                        "position fen ${game.toFen()}"
                    }

                    session.lineQueue.clear()
                    if (!awaitReady(session, READY_TIMEOUT_MS)) {
                        Log.w(TAG, "Stockfish failed readyok before search; restarting session")
                        teardownIfCurrent(session)
                        return@withLock null
                    }

                    if (stopRequested.get() || isShutdown) {
                        return@withLock null
                    }

                    session.sendLine(posCmd)
                    val clampedTime = moveTimeMs.coerceIn(80, 10_000)
                    val mySearchId = searchIdGen.incrementAndGet()
                    session.sendGoForSearch(mySearchId, "go movetime $clampedTime")

                    var bestUci: String? = null
                    var lastDepth = 0
                    var lastCp: Int? = null
                    var lastMate: Int? = null
                    var gotBestMoveLine = false

                    val hardDeadline = monotonicMs() + clampedTime + 3_500L
                    var stopDrainDeadline: Long? = null

                    try {
                        while (!isShutdown) {
                            val activeDeadline = stopDrainDeadline ?: hardDeadline
                            if (monotonicMs() >= activeDeadline) break

                            val line = session.pollLineOrWake(activeDeadline) ?: break
                            if (line === STOP_WAKE_SENTINEL) {
                                if (stopDrainDeadline == null) {
                                    stopDrainDeadline = minOf(hardDeadline, monotonicMs() + STOP_DRAIN_TIMEOUT_MS)
                                }
                                continue
                            }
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
                    } finally {
                        session.clearActiveSearch(mySearchId)
                    }

                    if (!gotBestMoveLine || isShutdown) {
                        // Timed out, stopped without prompt bestmove, or shut down: destroy process
                        // cleanly off-thread so no late bestmove can poison a future search.
                        Log.w(TAG, "Stockfish search ended without bestmove; restarting process")
                        teardownIfCurrent(session)
                        return@withLock null
                    }

                    if (stopRequested.get()) {
                        // bestmove was consumed cleanly after stop; session remains synchronized.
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
                    teardownIfCurrent(session)
                    null
                }
            }
        }

    private fun awaitReady(session: ProcessSession, timeoutMs: Long): Boolean {
        session.sendLine("isready")
        val deadline = monotonicMs() + timeoutMs
        while (!isShutdown && monotonicMs() < deadline) {
            val line = session.pollLineOrWake(deadline) ?: return false
            if (line === STOP_WAKE_SENTINEL) {
                if (stopRequested.get() || isShutdown) return false
                continue
            }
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
        val session = synchronized(stateLock) { currentSession }
        session?.sendStopForActiveSearchAsync()
    }

    override fun shutdown() {
        stopRequested.set(true)
        teardownSession(markShutdown = true)
    }

    private fun teardownIfCurrent(session: ProcessSession) {
        synchronized(stateLock) {
            if (currentSession === session) {
                currentSession = null
                initialized = false
            }
        }
        session.terminateAsync()
    }

    private fun teardownSession(markShutdown: Boolean) {
        val session = synchronized(stateLock) {
            if (markShutdown) isShutdown = true
            initialized = false
            val s = currentSession
            currentSession = null
            s
        }
        session?.terminateAsync()
    }
}
