package com.autochess

import com.autochess.chess.ChessGame
import com.autochess.engine.StockfishUciEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

/**
 * Tiny cross-platform mock UCI process: responds to `uci` and `isready`,
 * then hangs indefinitely on `go` so we can verify bounded deadline timeouts
 * and non-blocking shutdown in StockfishUciEngine.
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
                    // Simulate a wedged engine that never emits `bestmove`
                    Thread.sleep(60_000L)
                }
                line.trim() == "quit" -> break
            }
        }
    }
}

class StockfishUciEngineTest {

    @Test
    fun hungSubprocessRespectsDeadlineAndShutdownIsNonBlocking() = runBlocking {
        val isWin = (System.getProperty("os.name") ?: "").lowercase().contains("win")
        val javaBin = File(System.getProperty("java.home"), if (isWin) "bin/java.exe" else "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val cmd = listOf(javaBin, "-cp", classpath, "com.autochess.MockHungUciMain")

        val engine = StockfishUciEngine.forCommand(cmd)
        val initOk = engine.initialize()
        assertTrue("Mock UCI engine should complete handshake", initOk)

        val startMs = System.currentTimeMillis()
        // Request 100ms search -> deadline is ~3600ms, must return null instead of hanging 60s!
        val result = engine.findBestMove(ChessGame.startPosition(), 100)
        val elapsedMs = System.currentTimeMillis() - startMs

        assertNull("Timed-out hung engine must return null so EngineManager falls back", result)
        assertTrue("Search should time out well before 15s (took ${elapsedMs}ms)", elapsedMs < 15_000L)

        // Verify shutdown returns immediately without blocking
        val shutStart = System.currentTimeMillis()
        engine.shutdown()
        val shutElapsed = System.currentTimeMillis() - shutStart
        assertTrue("Shutdown must be non-blocking (took ${shutElapsed}ms)", shutElapsed < 1_000L)
    }
}
