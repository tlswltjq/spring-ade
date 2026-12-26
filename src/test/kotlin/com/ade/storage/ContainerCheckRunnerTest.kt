package com.ade.storage

import com.ade.domain.CancelSignal
import com.ade.domain.CheckOutput
import com.ade.domain.CheckResult
import com.ade.domain.CheckRun
import com.ade.domain.ResourceCredentials
import com.ade.domain.Workspace
import com.ade.testRuntime
import com.ade.testAttempt
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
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
    private val runner = ContainerCheckRunner(launcher, ResourceCredentials(mapOf("a" to "other-secret", "b" to "agent-secret")))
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
            assertNull(runner.run(testAttempt(), workspace, testRuntime("some-image"), CheckRun(it, "true", Duration.ofSeconds(30)), CancelSignal()), it)
        }
        // 위의 폴더가 바뀌었어도 같다. 실행하지 않은 것으로 보면 검증 없이 PR이 열린다.
        listOf("file", "link", "link/src", "file/src").forEach { assertFalse(run("true", it).passed, it) }
    }

    @Test
    @DisplayName("출력이 많아도 끝부분만 남긴다")
    fun keepsTail() {
        val result: CheckResult = run("head -c 3000000 /dev/zero | tr '\\0' x; echo end; exit 1")

        assertTrue(result.output.length <= 200_000)
        assertTrue(result.output.endsWith("end"), result.output.takeLast(50))
    }

    @Test
    @DisplayName("실패한 뒤의 출력이 아주 많아도 실패한 테스트의 이름과 이유는 남긴다")
    fun keepsFailedTests() {
        val log = "seq -f '    [Test worker] INFO log %g' 30000"

        val output: String = run("$log; echo 'OrderTest > pays() FAILED'; echo '    AssertionError: 502'; $log; echo 'OrderTest > cancels() FAILED'; $log; echo '6 tests completed, 2 failed'; exit 1").output

        assertTrue(output.startsWith("OrderTest > pays() FAILED\n    AssertionError: 502\n\nOrderTest > cancels() FAILED\n"), output.take(200))
        assertTrue(output.endsWith("6 tests completed, 2 failed"), output.takeLast(50))
        val summary: String = CheckOutput(output).summary(700)
        assertTrue("OrderTest > pays() FAILED\n    AssertionError: 502" in summary && "OrderTest > cancels() FAILED" in summary, summary)
    }

    @Test
    @DisplayName("실패한 테스트의 이름에서 잘리게 되어도 이유까지 남기고, 이유가 아주 길어도 다른 실패를 밀어내지 않는다")
    fun keepsReasonAtCut() {
        val title = "OrderTest > pays() FAILED\n"
        val reason = "    AssertionError: ${"7".repeat(9_000)}\n"
        val earlier: String = (1..60).joinToString("") { "OrderTest > case$it() FAILED\n$reason" }.take(190_000).substringBeforeLast("OrderTest")
        val rest: String = "    INFO log\n".repeat(20_000).take(200_000 - title.length / 2 - reason.length)
        Files.writeString(directory.resolve("log.txt"), "$earlier$title$reason$rest")

        val output: String = run("cat log.txt; exit 1").output

        assertTrue("OrderTest > case1() FAILED\n    AssertionError: 777" in output, output.take(200))
        assertTrue("$title    AssertionError: 777" in output, output.take(50_000).takeLast(200))
        assertTrue(output.length <= 250_000)
    }

    @Test
    @DisplayName("agent가 파일에 적은 인증 정보가 출력에 나와도 가린다")
    fun masksCredentials() {
        Files.writeString(directory.resolve("leak.txt"), "token은 agent-secret이다")

        assertEquals("token은 ***이다", run("cat leak.txt; exit 1").output)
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
    @DisplayName("신호를 받고 끝난 뒤 곧 서버가 멈추면(interrupt) 검증의 실패가 아니다. 멈추지 않으면 실패다")
    fun tellsStoppedServerFromFailure() {
        val worker: Thread = Thread.currentThread()
        CompletableFuture.delayedExecutor(300, TimeUnit.MILLISECONDS).execute(worker::interrupt)

        assertThrows(InterruptedException::class.java) { run("exit 143") }
        assertEquals("false exit 143", run("exit 143").let { "${it.passed} ${it.reason}" })
    }

    @Test
    @DisplayName("container를 띄우지 못하면 검증의 실패와 구분한다")
    fun failsWhenContainerDoesNotStart() {
        assertThrows(IllegalStateException::class.java) { run("exit 125") }
    }

    private fun run(command: String, path: String = ".", timeLimit: Duration = Duration.ofSeconds(30), cancel: CancelSignal = CancelSignal()): CheckResult =
        checkNotNull(runner.run(testAttempt(), workspace, testRuntime("some-image"), CheckRun(path, command, timeLimit), cancel))
}
