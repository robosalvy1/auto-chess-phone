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
import java.util.concurrent.atomic.AtomicReference

/**
 * UCI wrapper around the bundled native Stockfish binary (`libstockfish.so` in `nativeLibraryDir`).
 *
 * Concurrency & timeout safety guarantees:
 * - A single [stateLock] owns process publication and [isShutdown], so [shutdown] racing with
 *   [initialize] can never orphan a newly spawned process.
 * - Every search gets a monotonic [searchGeneration]; [stopSearch] captures the current generation
 *   atomically and advances [cancelledUpToGen] without acquiring ANY lock on the caller thread
 *   (no `stateLock`, `writeLock`, or queue lock on Android's main thread).
 * - Queue wake tokens and off-thread `stop` pipe writes are both tagged with `targetGen`, so a
 *   delayed cancellation for search A can never wake or interrupt search B.
 * - [shutdown] destroys the subprocess and closes pipes strictly off the caller thread.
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
        private const val STOP_WAKE_PREFIX = "\u0000__STOCKFISH_STOP_WAKE__:"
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
        val goSentGen = AtomicLong(0L)

        fun sendLine(cmd: String) {
            synchronized(writeLock) {
                if (closed.get()) throw IllegalStateException("UCI session closed")
                writer.write(cmd)
                writer.newLine()
                writer.flush()
            }
        }

        /**
         * Checks [cancelledUpToGen] under [writeLock] before writing `go`, and marks [goSentGen]
         * under the same lock so an off-thread `stop` is written if and only if `go` was sent.
         */
        fun sendGoIfNotCancelled(gen: Long, goCmd: String, cancelledUpToGen: AtomicLong): Boolean {
            synchronized(writeLock) {
                if (closed.get() || cancelledUpToGen.get() >= gen) {
                    return false
                }
                writer.write(goCmd)
                writer.newLine()
                writer.flush()
                goSentGen.set(gen)
                return true
            }
        }

        fun clearGoSent(gen: Long) {
            goSentGen.compareAndSet(gen, 0L)
        }

        /**
         * Performs both queue wake notification and `stop` pipe write on a background daemon thread
         * so [stopSearch] acquires ZERO locks on the caller (main) thread.
         */
        fun dispatchStopOnBackgroundThread(targetGen: Long) {
            Thread({
                if (closed.get()) return@Thread
                lineQueue.offer("$STOP_WAKE_PREFIX$targetGen")
                try {
                    synchronized(writeLock) {
                        if (!closed.get() && goSentGen.get() == targetGen) {
                            writer.write("stop\n")
                            writer.flush()
                        }
                    }
                } catch (_: Exception) {
                }
            }, "StockfishStop-$targetGen").apply {
                isDaemon = true
                start()
            }
        }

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

        fun terminateAsync() {
            if (!closed.compareAndSet(false, true)) return
            Thread({
                lineQueue.offer(EOF_SENTINEL)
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
    private val activeSessionRef = AtomicReference<ProcessSession?>(null)
    private val searchGeneration = AtomicLong(0L)
    private val cancelledUpToGen = AtomicLong(0L)
    private var lastSpawnedProcess: Process? = null
    private var initialized = false
    @Volatile
    private var isShutdown = false

    /** Visible to unit tests to inspect the actual OS Process handle even after shutdown clears the session. */
    internal fun lastProcessForTest(): Process? = synchronized(stateLock) { lastSpawnedProcess }

    fun isAvailable(): Boolean = commandProvider() != null

    override suspend fun initialize(): Boolean = withContext(Dispatchers.IO) {
        searchMutex.withLock {
            initializeLocked()
        }
    }

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    private fun initializeLocked(activeGen: Long? = null): Boolean {
        synchronized(stateLock) {
            if (isShutdown) return false
            if (activeGen != null && cancelledUpToGen.get() >= activeGen) return false
            val existing = activeSessionRef.get()
            if (initialized && existing != null && !existing.closed.get() && existing.process.isAlive) {
                return true
            }
        }
        teardownSession(markShutdown = false)

        if (activeGen != null && cancelledUpToGen.get() >= activeGen) return false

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

            synchronized(stateLock) {
                lastSpawnedProcess = proc
                if (isShutdown) {
                    session.terminateAsync()
                    return false
                }
                activeSessionRef.set(session)
            }

            session.sendLine("uci")
            var uciOk = false
            val uciDeadline = monotonicMs() + HANDSHAKE_TIMEOUT_MS
            while (!isShutdown && monotonicMs() < uciDeadline) {
                if (activeGen != null && cancelledUpToGen.get() >= activeGen) break
                val line = session.pollLineOrWake(uciDeadline) ?: break
                if (line.startsWith(STOP_WAKE_PREFIX)) {
                    val wakeGen = line.removePrefix(STOP_WAKE_PREFIX).toLongOrNull()
                    if (activeGen != null && wakeGen == activeGen) break
                    continue
                }
                if (line.startsWith("id name ")) {
                    name = line.removePrefix("id name ").trim()
                }
                if (line.trim() == "uciok") {
                    uciOk = true
                    break
                }
            }
            if (!uciOk || isShutdown || (activeGen != null && cancelledUpToGen.get() >= activeGen)) {
                Log.e(TAG, "Stockfish handshake failed or cancelled")
                teardownIfCurrent(session)
                return false
            }

            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            session.sendLine("setoption name Threads value $threads")
            session.sendLine("setoption name Hash value 32")

            if (!awaitReady(session, READY_TIMEOUT_MS, activeGen = activeGen) || isShutdown) {
                Log.e(TAG, "Stockfish timed out or cancelled waiting for readyok")
                teardownIfCurrent(session)
                return false
            }

            synchronized(stateLock) {
                if (isShutdown || activeSessionRef.get() !== session) {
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
                // Allocate generation BEFORE initializeLocked() so a stopSearch() during startup
                // cancels this request cleanly instead of being lost.
                val myGen = searchGeneration.incrementAndGet()
                if (!initializeLocked(activeGen = myGen)) return@withLock null
                if (isShutdown || cancelledUpToGen.get() >= myGen) return@withLock null
                val session = activeSessionRef.get() ?: return@withLock null
                if (session.closed.get()) return@withLock null

                try {
                    val posCmd = if (game.initialFen == ChessGame.START_FEN) {
                        val moves = game.uciMoves()
                        if (moves.isEmpty()) "position startpos"
                        else "position startpos moves ${moves.joinToString(" ")}"
                    } else {
                        "position fen ${game.toFen()}"
                    }

                    session.lineQueue.clear()
                    if (!awaitReady(session, READY_TIMEOUT_MS, activeGen = myGen)) {
                        // Always tear down the session whenever `isready` did not receive its matching
                        // `readyok` (whether timed out or cancelled) so a late `readyok` can never
                        // satisfy the next search's readiness check.
                        Log.w(TAG, "Stockfish readiness check did not complete; restarting session")
                        teardownIfCurrent(session)
                        return@withLock null
                    }

                    if (isShutdown || cancelledUpToGen.get() >= myGen) {
                        return@withLock null
                    }

                    var bestUci: String? = null
                    var lastDepth = 0
                    var lastCp: Int? = null
                    var lastMate: Int? = null
                    var gotBestMoveLine = false

                    try {
                        session.sendLine(posCmd)
                        val clampedTime = moveTimeMs.coerceIn(80, 10_000)
                        if (!session.sendGoIfNotCancelled(myGen, "go movetime $clampedTime", cancelledUpToGen)) {
                            return@withLock null
                        }

                        val hardDeadline = monotonicMs() + clampedTime + 3_500L
                        var stopDrainDeadline: Long? = null

                        while (!isShutdown) {
                            if (cancelledUpToGen.get() >= myGen && stopDrainDeadline == null) {
                                stopDrainDeadline = minOf(hardDeadline, monotonicMs() + STOP_DRAIN_TIMEOUT_MS)
                            }
                            val activeDeadline = stopDrainDeadline ?: hardDeadline
                            if (monotonicMs() >= activeDeadline) break

                            val line = session.pollLineOrWake(activeDeadline) ?: break
                            if (line.startsWith(STOP_WAKE_PREFIX)) {
                                val wakeGen = line.removePrefix(STOP_WAKE_PREFIX).toLongOrNull()
                                if (wakeGen == myGen && stopDrainDeadline == null) {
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
                        session.clearGoSent(myGen)
                    }

                    if (!gotBestMoveLine || isShutdown) {
                        Log.w(TAG, "Stockfish search ended without bestmove; restarting process")
                        teardownIfCurrent(session)
                        return@withLock null
                    }

                    if (cancelledUpToGen.get() >= myGen) {
                        // bestmove consumed cleanly after stop; session remains synchronized.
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

    private fun awaitReady(session: ProcessSession, timeoutMs: Long, activeGen: Long?): Boolean {
        session.sendLine("isready")
        val deadline = monotonicMs() + timeoutMs
        while (!isShutdown && monotonicMs() < deadline) {
            if (activeGen != null && cancelledUpToGen.get() >= activeGen) return false
            val line = session.pollLineOrWake(deadline) ?: return false
            if (line.startsWith(STOP_WAKE_PREFIX)) {
                val wakeGen = line.removePrefix(STOP_WAKE_PREFIX).toLongOrNull()
                if (activeGen != null && wakeGen == activeGen) return false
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

    /**
     * Strictly lock-free on the caller thread: captures the active generation atomically,
     * advances [cancelledUpToGen] to that generation, and dispatches wake + `stop` off-thread.
     * Safe to invoke from Android's main thread during pause/resize callbacks.
     */
    override fun stopSearch() {
        val targetGen = searchGeneration.get()
        if (targetGen <= 0L) return
        cancelledUpToGen.updateAndGet { maxOf(it, targetGen) }
        val session = activeSessionRef.get() ?: return
        session.dispatchStopOnBackgroundThread(targetGen)
    }

    override fun shutdown() {
        val targetGen = searchGeneration.get()
        if (targetGen > 0L) {
            cancelledUpToGen.updateAndGet { maxOf(it, targetGen) }
        }
        teardownSession(markShutdown = true)
    }

    private fun teardownIfCurrent(session: ProcessSession) {
        synchronized(stateLock) {
            if (activeSessionRef.compareAndSet(session, null)) {
                initialized = false
            }
        }
        session.terminateAsync()
    }

    private fun teardownSession(markShutdown: Boolean) {
        val session = synchronized(stateLock) {
            if (markShutdown) isShutdown = true
            initialized = false
            activeSessionRef.getAndSet(null)
        }
        session?.terminateAsync()
    }
}
