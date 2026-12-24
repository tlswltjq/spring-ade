package com.ade.storage

import java.nio.file.Path
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class CommandLineTest {
    @Test
    @DisplayName("시간을 넘기면 멈추고, 실패하면 오류 출력을 담은 예외를 던진다")
    fun stopsAndFails(@TempDir temp: Path) {
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            val slow: CommandTimeoutException = assertThrows(CommandTimeoutException::class.java) {
                CommandLine("sleep", Duration.ofMillis(300)).run(temp, "30")
            }
            assertTrue(slow.message!!.contains("안에 끝나지 않았다"))
        }
        val failed: IllegalStateException = assertThrows(IllegalStateException::class.java) { CommandLine("git", Duration.ofSeconds(10)).run(temp, "status") }
        assertTrue(failed.message!!.contains("not a git repository"))
    }

    @Test
    @DisplayName("밖에서 온 신호로 끝난 명령은 실패가 아니라 끊긴 것이다")
    fun tellsInterruptedFromFailed(@TempDir temp: Path) {
        // terminal의 Ctrl+C와 Gradle은 서버가 띄운 명령에도 신호를 보낸다.
        listOf("INT", "TERM").forEach {
            assertThrows(InterruptedException::class.java) { CommandLine("bash", Duration.ofSeconds(10)).run(temp, "-c", "kill -$it $$; sleep 5") }
        }
    }

    @Test
    @DisplayName("출력이 상한을 넘으면 끝나지 않는 명령도 멈추고 앞부분만 돌려준다")
    fun stopsAtOutputLimit(@TempDir temp: Path) {
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            val output: CommandOutput = CommandLine("yes", Duration.ofMinutes(1)).runBounded(temp, "가", maxBytes = 100)
            assertTrue(output.cut)
            assertTrue(output.text.length in 1..100)
        }
        assertFalse(CommandLine("echo", Duration.ofMinutes(1)).runBounded(temp, "a", maxBytes = 100).cut)
    }
}
