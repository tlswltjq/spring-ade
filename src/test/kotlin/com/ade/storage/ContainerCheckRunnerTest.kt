package com.ade.storage

import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.AttemptId
import com.ade.domain.BillingType
import com.ade.domain.CancelSignal
import com.ade.domain.CheckResult
import com.ade.domain.CheckRun
import com.ade.domain.TaskAttempt
import com.ade.domain.TaskId
import com.ade.domain.Workspace
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

// 명령을 container 없이 바로 실행한다. container로 띄우는 것은 DockerAgentContainersTest가 본다.
class ContainerCheckRunnerTest(
    @param:TempDir private val directory: Path,
) {
    init {
        Files.createFile(directory.resolve("README.md"))
    }

    private val launcher = LocalLauncher()
    private val runner = ContainerCheckRunner(launcher)
    private val workspace = Workspace(directory, "branch", directory)

    @Test
    @DisplayName("그 폴더 안에서 실행하고, exit code로 통과를 정한다. 인증 정보를 넘기지 않는다")
    fun runsInDirectory() {
        Files.createFile(Files.createDirectories(directory.resolve("my module")).resolve("a.txt"))

        val passed: CheckResult = run("pwd; echo error >&2", "my module")
        val failed: CheckResult = run("echo failed test; exit 3", "my module")

        assertTrue(passed.passed)
        assertTrue(passed.output.endsWith("/my module\nerror"), passed.output)
        assertEquals("false exit 3 failed test", "${failed.passed} ${failed.reason} ${failed.output}")
        launcher.started.forEach { assertEquals(emptyMap<String, String>(), it.environment) }
    }

    @Test
    @DisplayName("여러 줄이나 pipe로 적은 명령은 하나만 실패해도 실패다")
    fun failsWhenAnyCommandFails() {
        assertFalse(run("false\necho ok").passed)
        assertFalse(run("false | cat\necho ok").passed)
        assertTrue(run("echo a\necho b | cat").passed)
    }

    @Test
    @DisplayName("폴더에 파일이 없으면 실행하지 않고, 폴더가 다른 것으로 바뀌었으면 실패다")
    fun distinguishesDeletedFromReplaced() {
        Files.writeString(directory.resolve("file"), "")
        Files.createSymbolicLink(directory.resolve("link"), Path.of("nowhere"))

        Files.createDirectories(directory.resolve("empty/src"))

        listOf("gone", "empty").forEach {
            assertNull(runner.run(ATTEMPT, workspace, "some-image", CheckRun(it, "true", Duration.ofSeconds(30)), CancelSignal()), it)
        }
        listOf("file", "link").forEach { assertFalse(run("true", it).passed, it) }
    }

    @Test
    @DisplayName("출력이 많아도 끝부분만 남긴다")
    fun keepsTail() {
        val result: CheckResult = run("head -c 3000000 /dev/zero | tr '\\0' x; echo end; exit 1")

        assertTrue(result.output.length <= 4000)
        assertTrue(result.output.endsWith("end"), result.output.takeLast(50))
    }

    @Test
    @DisplayName("시간을 넘기면 끝내고 실패로 본다. 그때까지의 출력을 남긴다")
    fun stopsOnTimeout() {
        val result: CheckResult = run("echo started; while :; do sleep 0.05; done", timeLimit = Duration.ofSeconds(1))

        assertFalse(result.passed)
        assertEquals("시간 상한(1초)을 넘겼습니다. started", "${result.reason} ${result.output}")
        assertFalse(launcher.started.single().process.isAlive)
    }

    @Test
    @DisplayName("취소하면 시간 상한을 기다리지 않고 끝낸다")
    fun stopsWhenCanceled() {
        val cancel = CancelSignal()
        CompletableFuture.delayedExecutor(500, TimeUnit.MILLISECONDS).execute(cancel::send)

        val result: CheckResult = run("echo started; while :; do sleep 0.05; done", cancel = cancel)

        assertEquals("false 취소했습니다.", "${result.passed} ${result.reason}")
        assertFalse(launcher.started.single().process.isAlive)
    }

    @Test
    @DisplayName("container를 띄우지 못하면 검증의 실패와 구분한다")
    fun failsWhenContainerDoesNotStart() {
        assertThrows(IllegalStateException::class.java) { run("exit 125") }
    }

    private fun run(command: String, path: String = ".", timeLimit: Duration = Duration.ofSeconds(30), cancel: CancelSignal = CancelSignal()): CheckResult =
        checkNotNull(runner.run(ATTEMPT, workspace, "some-image", CheckRun(path, command, timeLimit), cancel))

    companion object {
        private val ATTEMPT = TaskAttempt(
            AttemptId("att_1"), TaskId("tsk_1"), 1,
            AgentProfile("a", AgentExecutor.CLAUDE_CLI, "m", "r", BillingType.API_KEY, null, listOf("Edit"), Duration.ofMinutes(1), BigDecimal.ONE),
            Instant.EPOCH,
        )
    }
}
