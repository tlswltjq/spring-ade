package com.ade.storage

import java.nio.file.Path
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class GitCommandTest {
    @Test
    @DisplayName("시간을 넘기면 멈추고, 실패하면 git의 출력을 담은 예외를 던진다")
    fun stopsAndFails(@TempDir temp: Path) {
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            val slow: IllegalStateException = assertThrows(IllegalStateException::class.java) {
                GitCommand(Duration.ofMillis(300)).run(temp, "-c", "alias.slow=!sleep 30", "slow")
            }
            assertTrue(slow.message!!.contains("안에 끝나지 않았다"))
        }
        val failed: IllegalStateException = assertThrows(IllegalStateException::class.java) { GitCommand().run(temp, "status") }
        assertTrue(failed.message!!.contains("not a git repository"))
    }
}
