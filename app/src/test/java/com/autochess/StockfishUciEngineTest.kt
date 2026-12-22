package com.autochess

import com.autochess.chess.ChessGame
import com.autochess.engine.StockfishUciEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Tiny cross-platform mock UCI process: responds to `uci` and `isready`,
 * then hangs indefinitely on `go` so we can verify bounded deadline timeouts,
 * live `stopSearch()` wakeups, and non-blocking `shutdown()` process termination.
 */
object MockHungUciMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val reader = BufferedReader(InputStreamReader(System.`in`))
        while (true) {
            val line = reader.readLine() ?: break
            when {
                line.trim() == "uci" -> {
                    println("id name MockHungStockfish")
                    println("uciok")
                    System.out.flush()
                }
                line.trim() == "isready" -> {
                    println("readyok")
                    System.out.flush()
                }
                line.trim().startsWith("go") -> {
                    Thread.sleep(60_000L)
                }
                line.trim() == "quit" -> break
            }
        }
    }
}

class StockfishUciEngineTest {

    private fun mockCommand(): List<String> {
        val isWin = (System.getProperty("os.name") ?: "").lowercase().contains("win")
        val javaBin = File(System.getProperty("java.home"), if (isWin) "bin/java.exe" else "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")
        return listOf(javaBin, "-cp", classpath, "com.autochess.MockHungUciMain")
    }

    @Test
    fun hungSubprocessRespectsDeadlineAndShutdownIsNonBlocking() = runBlocking {
        val engine = StockfishUciEngine.forCommand(mockCommand())
        assertTrue("Mock UCI engine should complete handshake", engine.initialize())

        val startMs = System.currentTimeMillis()
        val result = engine.findBestMove(ChessGame.startPosition(), 100)
        val elapsedMs = System.currentTimeMillis() - startMs

        assertNull("Timed-out hung engine must return null so EngineManager falls back", result)
        assertTrue("Search should time out well before 15s (took ${elapsedMs}ms)", elapsedMs < 15_000L)

        val shutStart = System.currentTimeMillis()
        engine.shutdown()
        val shutElapsed = System.currentTimeMillis() - shutStart
        assertTrue("Shutdown must be non-blocking (took ${shutElapsed}ms)", shutElapsed < 1_000L)
    }

    @Test
    fun stopSearchAndShutdownWakeInFlightSearchImmediatelyAndKillSubprocess() = runBlocking {
        val engine = StockfishUciEngine.forCommand(mockCommand())
        assertTrue("Mock UCI engine should complete handshake", engine.initialize())
        val proc = engine.lastProcessForTest()
        assertNotNull("Must capture real Process handle", proc)
        assertTrue("Subprocess must be alive after initialize", proc!!.isAlive)

        // Start a long search (10s) on a hung engine
        val searchDeferred = async(Dispatchers.Default) {
            engine.findBestMove(ChessGame.startPosition(), 10_000)
        }

        // Wait briefly so `go movetime 10000` is actively waiting on the queue poll
        delay(250)

        // Call stopSearch() + shutdown() while the search is IN FLIGHT!
        val wakeStart = System.currentTimeMillis()
        engine.stopSearch()
        val shutStart = System.currentTimeMillis()
        engine.shutdown()
        val shutElapsed = System.currentTimeMillis() - shutStart

        val result = searchDeferred.await()
        val wakeElapsed = System.currentTimeMillis() - wakeStart

        assertNull("Cancelled search must return null", result)
        assertTrue("shutdown() during active search must be non-blocking (took ${shutElapsed}ms)", shutElapsed < 500L)
        assertTrue("In-flight search must wake promptly instead of waiting 10s (took ${wakeElapsed}ms)", wakeElapsed < 2_500L)

        // Verify the ACTUAL OS Process exited (not just a cleared reference!)
        val exited = proc.waitFor(2, TimeUnit.SECONDS)
        assertTrue("Actual OS subprocess must exit promptly after shutdown", exited)
        assertFalse("Actual OS subprocess must not survive shutdown", proc.isAlive)
    }
}
