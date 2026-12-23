package com.ade.storage

import java.nio.file.Path
import java.time.Duration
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
            val slow: IllegalStateException = assertThrows(IllegalStateException::class.java) {
                CommandLine("sleep", Duration.ofMillis(300)).run(temp, "30")
            }
            assertTrue(slow.message!!.contains("안에 끝나지 않았다"))
        }
        val failed: IllegalStateException = assertThrows(IllegalStateException::class.java) { CommandLine("git", Duration.ofSeconds(10)).run(temp, "status") }
        assertTrue(failed.message!!.contains("not a git repository"))
    }
}
