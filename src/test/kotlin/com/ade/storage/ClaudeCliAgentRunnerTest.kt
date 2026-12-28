package com.ade.storage

import com.ade.domain.AgentAction
import com.ade.domain.AgentInterruptedException
import com.ade.domain.AgentJob
import com.ade.domain.AgentNotStartedException
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AgentRuntime
import com.ade.domain.CancelSignal
import com.ade.domain.ContainerOwner
import com.ade.domain.Picture
import com.ade.domain.PictureType
import com.ade.domain.ResourceCredentials
import com.ade.domain.ResourceType
import com.ade.domain.Workspace
import com.ade.testRuntime
import com.ade.testAgent
import com.ade.testAssignment
import com.ade.testAttempt
import com.ade.testResource
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper

// 가짜 claude로 실행이 끝나는 모양을 모두 본다. 실제 CLI와 맞는지는 RealClaudeTest가 본다.
class ClaudeCliAgentRunnerTest(
    @param:TempDir private val directory: Path,
) {
    private val launcher = LocalLauncher()
    private val runner = ClaudeCliAgentRunner(launcher, ResourceCredentials(mapOf("resource" to TOKEN)), JsonMapper.builder().build(), grace = Duration.ofMillis(500), shutdownGrace = Duration.ofSeconds(2))

    @Test
    @DisplayName("성공하면 마지막 응답과 모델별 사용량, 한도의 처음 값과 마지막 값을 돌려준다")
    fun succeeds() {
        val result: AgentResult = run("success")

        assertEquals(AgentOutcome.SUCCEEDED, result.outcome)
        assertEquals("fake-claude.txt를 고쳤다", result.finalResponse)
        assertNull(result.failureReason)
        assertTrue(directory.resolve("fake-claude.txt").exists())
        assertEquals("2.1.357", result.cliVersion)
        assertEquals("some-image", result.image)
        assertEquals(listOf("some-model 200/40/60/14 0.0125", "small-model 10/2/0/0 0.0025"), usage(result))
        assertTrue(result.usage!!.complete)
        assertEquals(
            listOf("five_hour 0.41->0.43 allowed 2026-12-23T22:56:18Z", "seven_day 0.17->0.17 allowed 2026-12-28T14:02:58Z"),
            result.quotas.map { "${it.window} ${it.firstUtilization}->${it.lastUtilization} ${it.status} ${it.resetsAt}" },
        )
    }

    @Test
    @DisplayName("대상 저장소의 설정을 막는 인자와 상한을 넘기고, 인증 정보는 환경 변수로만 넘긴다")
    fun passesArguments() {
        val result: AgentResult = run("success")

        val started: LocalLauncher.Started = launcher.started.single()
        assertEquals(
            listOf(
                "claude", "-p", "--output-format", "stream-json", "--verbose", "--setting-sources", "user", "--strict-mcp-config",
                "--disable-slash-commands", "--tools", "Edit,Bash", "--allowedTools", "Edit", "Bash(./gradlew *)", "Bash(git diff *)",
                "--permission-prompts", "none", "--model", "some-model", "--max-budget-usd", "5", "--session-id", result.sessionId,
            ),
            started.command,
        )
        UUID.fromString(result.sessionId)
        // 명령 하나의 상한은 agent의 제한 시간(30초)을 넘지 않는다.
        assertEquals(
            mapOf(
                "CLAUDE_CODE_OAUTH_TOKEN" to TOKEN, "CLAUDE_CODE_DISABLE_BACKGROUND_TASKS" to "1",
                "BASH_DEFAULT_TIMEOUT_MS" to "30000", "BASH_MAX_TIMEOUT_MS" to "30000", "BASH_ENV" to "/opt/no-input.sh", "SHLVL" to "1",
            ),
            started.environment,
        )

        run("success", resource = ResourceType.ANTHROPIC_API_KEY, timeLimit = Duration.ofMinutes(30))
        val environment: Map<String, String> = launcher.started.last().environment
        assertEquals(TOKEN, environment["ANTHROPIC_API_KEY"])
        assertEquals("600000 1800000", "${environment["BASH_DEFAULT_TIMEOUT_MS"]} ${environment["BASH_MAX_TIMEOUT_MS"]}")
    }

    @Test
    @DisplayName("띄우지 못했으면 AgentNotStartedException이다. 띄웠지만 claude가 첫 줄을 내지 못했으면 시작하지 않은 것으로 돌려준다")
    fun tellsWhenAgentDidNotStart() {
        val failing = object : AgentLauncher {
            override fun start(owner: ContainerOwner, workspace: Workspace, runtime: AgentRuntime, command: List<String>, environment: Map<String, String>): RunningAgent =
                throw IllegalStateException("image가 없다")
        }
        val job = AgentJob(testAttempt(), testAssignment(), Workspace(directory, "branch", directory), testRuntime("some-image"), "prompt", CancelSignal())
        assertThrows(AgentNotStartedException::class.java) {
            ClaudeCliAgentRunner(failing, ResourceCredentials(mapOf("resource" to TOKEN)), JsonMapper.builder().build()).run(job)
        }

        assertFalse(run("not-started").agentStarted)
        assertTrue(run("success").agentStarted)
    }

    @Test
    @DisplayName("역할을 prompt의 앞에 붙여 표준 입력으로 넣는다")
    fun writesPrompt() {
        assertEquals("# 역할\n\n\"Kotlin\" 개발자\n\nfake-claude: echo\n이슈를 고친다", run("echo", role = "\"Kotlin\" 개발자", more = "\n이슈를 고친다").finalResponse)
        assertEquals("fake-claude: echo", run("echo").finalResponse)
    }

    @Test
    @DisplayName("그림이 있으면 글과 함께 메시지 하나로 넣는다")
    fun writesPictures() {
        val pictures: List<Picture> = listOf(Picture(1, PictureType.PNG, ByteArray(9) { 1 }), Picture(2, PictureType.WEBP, ByteArray(9) { 2 }))

        assertEquals("본 그림: 그림 1 image/png AQEBAQEB,그림 2 image/webp AgICAgIC", run("sees-pictures", role = "\"Kotlin\" 개발자", pictures = pictures).finalResponse)
        assertEquals(listOf("--input-format", "stream-json"), launcher.started.last().command.let { it.subList(it.indexOf("--input-format"), it.indexOf("--input-format") + 2) })
        assertEquals("본 그림: 없음", run("sees-pictures").finalResponse)
        assertFalse("--input-format" in launcher.started.last().command)
    }

    @Test
    @DisplayName("바꿀 것이 없는 것도 성공이다")
    fun succeedsWithoutChanges() {
        val result: AgentResult = run("no-changes")

        assertEquals(AgentOutcome.SUCCEEDED, result.outcome)
        assertFalse(directory.resolve("fake-claude.txt").exists())
    }

    @Test
    @DisplayName("도구를 쓸 때마다 알린다. 인증 정보는 가려져 있다")
    fun reportsActions() {
        val actions: MutableList<String> = mutableListOf()

        val result: AgentResult = run("uses-tools", onAction = { actions += "${it.kind} ${it.target}" })

        assertEquals("SUCCEEDED 끝", "${result.outcome} ${result.finalResponse}")
        assertEquals(listOf("READ src/Login.kt", "EDIT src/Login.kt", "COMMAND echo ***\n./gradlew test"), actions)
    }

    @Test
    @DisplayName("거절된 명령을 돌려준다. 실행은 계속된다")
    fun reportsDeniedTools() {
        val result: AgentResult = run("denied")

        assertEquals(AgentOutcome.SUCCEEDED, result.outcome)
        assertEquals(listOf("Bash: curl https://example.com"), result.deniedTools)
    }

    @Test
    @DisplayName("agent가 끝난 뒤에 읽는 출력도 잃지 않는다")
    fun readsOutputLeftInPipe() {
        repeat(5) { assertEquals("SUCCEEDED 끝", run("chatty").let { "${it.outcome} ${it.finalResponse}" }) }
    }

    @Test
    @DisplayName("오류와 금액 상한은 실패다. 그때까지의 사용량을 담는다")
    fun failsWithUsage() {
        val error: AgentResult = run("error")
        val budget: AgentResult = run("budget")

        assertEquals("FAILED 에이전트가 오류로 끝났습니다: 무언가 잘못됐다", "${error.outcome} ${error.failureReason}")
        assertEquals("BUDGET_EXCEEDED 비용 상한 5달러를 넘겨 멈췄습니다.", "${budget.outcome} ${budget.failureReason}")
        listOf(error, budget).forEach {
            assertNull(it.finalResponse)
            assertEquals(2, it.usage!!.models.size)
        }
    }

    @Test
    @DisplayName("한도에 걸리면 실패와 구분하고, 언제 풀리는지 담는다")
    fun reportsLimit() {
        val result: AgentResult = run("limit")

        assertEquals(AgentOutcome.LIMIT_EXCEEDED, result.outcome)
        assertEquals("사용 한도에 걸렸습니다: You've hit your 5-hour limit", result.failureReason)
        assertEquals("rejected 2026-12-23T22:56:18Z", result.quotas.first().let { "${it.status} ${it.resetsAt}" })
        assertEquals(
            setOf("five_hour allowed 2026-12-23T22:56:18Z", "seven_day_opus rejected 2026-12-28T14:02:58Z"),
            run("limit-of-model").quotas.map { "${it.window} ${it.status} ${it.resetsAt}" }.toSet(),
        )
        // 잠깐의 요청 제한은 계정의 한도가 아니다.
        assertEquals(AgentOutcome.FAILED, run("too-many-requests").outcome)
    }

    @Test
    @DisplayName("시간을 넘기면 SIGINT로 멈추고, 그때까지의 사용량을 담는다")
    fun interruptsOnTimeout() {
        val result: AgentResult = run("slow", timeLimit = Duration.ofSeconds(1))

        assertEquals(AgentOutcome.TIMED_OUT, result.outcome)
        assertEquals(0, launcher.started.single().process.exitValue())
        assertTrue(result.usage!!.complete)
        assertEquals(2, result.usage.models.size)
    }

    @Test
    @DisplayName("신호를 듣지 않으면 강제로 끝낸다. 중간 메시지의 사용량을 더하고 불완전하다고 표시한다")
    fun killsStuckAgent() {
        val result: AgentResult = run("stuck", timeLimit = Duration.ofSeconds(1))

        assertEquals(AgentOutcome.TIMED_OUT, result.outcome)
        assertFalse(launcher.started.single().process.isAlive)
        // msg_1이 두 줄로 나뉘어 왔다. 한 번만 센다.
        assertEquals(listOf("some-model 200/2/60/14 null"), usage(result))
        assertFalse(result.usage!!.complete)
        assertEquals(2, result.quotas.size)
    }

    @Test
    @DisplayName("도중에 죽으면 실패다. 받은 만큼의 사용량을 담는다")
    fun failsWhenAgentDies() {
        val result: AgentResult = run("dies")

        assertEquals("FAILED 에이전트가 결과를 남기지 않고 끝났습니다.", "${result.outcome} ${result.failureReason}")
        assertEquals(listOf("some-model 100/1/30/7 null"), usage(result))
        assertFalse(result.usage!!.complete)
    }

    @Test
    @DisplayName("성공한 result 뒤에 다시 일하다가 죽으면 실패다")
    fun failsWhenAgentDiesAfterResult() {
        val result: AgentResult = run("dies-after-result")

        assertEquals(AgentOutcome.FAILED, result.outcome)
        assertNull(result.finalResponse)
        assertFalse(result.usage!!.complete)
    }

    @Test
    @DisplayName("값이 빠지거나 모르는 출력이 섞여도 실패하지 않는다. 없는 값은 비워 둔다")
    fun toleratesOddOutput() {
        val result: AgentResult = run("odd-output")

        assertEquals("SUCCEEDED 끝", "${result.outcome} ${result.finalResponse}")
        assertNull(result.cliVersion)
        assertEquals(listOf("some-model 0/0/0/0 null"), usage(result))
        assertFalse(result.usage!!.complete)
        assertEquals("five_hour null null allowed", result.quotas.single().let { "${it.window} ${it.firstUtilization} ${it.lastUtilization} ${it.status}" })
    }

    @Test
    @DisplayName("응답에 섞인 인증 정보는 가린다")
    fun masksCredential() {
        assertEquals("token은 ***다", run("leak").finalResponse)
    }

    @Test
    @DisplayName("서버가 멈추면(interrupt) agent를 끝내고 그때까지의 사용량을 담아 InterruptedException을 던진다. 신호를 듣지 않으면 받은 만큼만 담는다")
    fun stopsWhenInterrupted() {
        fun runAndInterrupt(scenario: String, timeLimit: Duration = Duration.ofSeconds(30), after: Duration = Duration.ZERO): AgentResult {
            val started: Path = directory.resolve("fake-claude.started").apply { deleteIfExists() }
            launcher.started.clear()
            val failure = CompletableFuture<Throwable>()
            val worker: Thread = Thread.ofPlatform().start { failure.complete(runCatching { run(scenario, timeLimit = timeLimit) }.exceptionOrNull()) }
            while (!started.exists()) Thread.sleep(10)
            Thread.sleep(after)
            worker.interrupt()
            return assertInstanceOf(AgentInterruptedException::class.java, failure.get(10, TimeUnit.SECONDS)).result
        }

        val interrupted: AgentResult = runAndInterrupt("slow")
        assertEquals("INTERRUPTED 실행 중에 서버가 멈췄습니다.", "${interrupted.outcome} ${interrupted.failureReason}")
        assertTrue(interrupted.usage!!.complete)
        assertEquals(2, interrupted.usage.models.size)
        assertFalse(launcher.started.single().process.isAlive)

        // 멈추라는 사이에 일을 마쳤으면 다시 하지 않는다.
        assertEquals("SUCCEEDED 마쳤다", runAndInterrupt("finishes-late").let { "${it.outcome} ${it.finalResponse}" })

        // 시간을 넘겨 멈추는 중에 서버가 멈춰도 받은 양을 버리지 않는다.
        assertEquals(listOf("some-model 200/2/60/14 null"), usage(runAndInterrupt("stuck", timeLimit = Duration.ofSeconds(1), after = Duration.ofMillis(1300))))

        val stuck: AgentResult = runAndInterrupt("stuck")
        assertEquals(listOf("some-model 200/2/60/14 null"), usage(stuck))
        assertFalse(stuck.usage!!.complete)
        assertFalse(launcher.started.single().process.isAlive)

        // 신호를 보내지 못한 것은 agent의 실패가 아니다.
        launcher.signalFails = true
        assertFalse(runAndInterrupt("slow").usage!!.complete)
        assertFalse(launcher.started.single().process.isAlive)
    }

    @Test
    @DisplayName("쓴 양을 기다리는 중에 다시 interrupt되면 기다리지 않고 바로 끝낸다")
    fun stopsAtOnceWhenInterruptedTwice() {
        val started: Path = directory.resolve("fake-claude.started").apply { deleteIfExists() }
        val patient = ClaudeCliAgentRunner(launcher, ResourceCredentials(mapOf("resource" to TOKEN)), JsonMapper.builder().build(), shutdownGrace = Duration.ofMinutes(1))
        val failure = CompletableFuture<Throwable>()
        val worker: Thread = Thread.ofPlatform().start { failure.complete(runCatching { run("stuck", runner = patient) }.exceptionOrNull()) }
        while (!started.exists()) Thread.sleep(10)
        worker.interrupt()
        while (worker.isInterrupted) Thread.sleep(10)
        Thread.sleep(200)
        worker.interrupt()

        assertInstanceOf(InterruptedException::class.java, failure.get(10, TimeUnit.SECONDS))
        assertFalse(launcher.started.single().process.isAlive)
    }

    @Test
    @DisplayName("취소하면 시간 상한을 기다리지 않고 멈추고, 그때까지의 사용량을 담는다. 그 전에 끝났으면 성공이다")
    fun stopsWhenCanceled() {
        fun runAndCancel(scenario: String): AgentResult {
            val cancel = CancelSignal()
            // 가짜 claude가 신호를 받을 준비를 할 때까지 기다린다.
            val started: Path = directory.resolve("fake-claude.started").apply { deleteIfExists() }
            thread(isDaemon = true) {
                while (!started.exists()) Thread.sleep(10)
                cancel.send()
            }
            return run(scenario, cancel = cancel)
        }

        val canceled: AgentResult = runAndCancel("slow")
        assertEquals("CANCELED 사람이 취소해 멈췄습니다.", "${canceled.outcome} ${canceled.failureReason}")
        assertEquals(true, canceled.usage?.complete)
        assertFalse(launcher.started.single().process.isAlive)
        assertEquals("SUCCEEDED 마쳤다", runAndCancel("finishes-late").let { "${it.outcome} ${it.finalResponse}" })
    }

    private fun usage(result: AgentResult): List<String> = result.usage!!.models.map {
        "${it.model} ${it.inputTokens}/${it.outputTokens}/${it.cacheReadTokens}/${it.cacheWriteTokens} ${it.estimatedCostUsd}"
    }

    private fun run(
        scenario: String,
        more: String = "",
        role: String? = null,
        resource: ResourceType = ResourceType.CLAUDE_SUBSCRIPTION,
        timeLimit: Duration = Duration.ofSeconds(30),
        cancel: CancelSignal = CancelSignal(),
        runner: ClaudeCliAgentRunner = this.runner,
        onAction: (AgentAction) -> Unit = {},
        pictures: List<Picture> = emptyList(),
    ): AgentResult {
        val agent = testAgent(role = role, allowedTools = listOf("Edit", "Bash(./gradlew *)", "Bash(git diff *)"), timeLimit = timeLimit)
        return runner.run(
            AgentJob(
                testAttempt(),
                testAssignment(agent, testResource(resource)),
                Workspace(directory, "ade/task-tsk_1", directory),
                testRuntime("some-image"),
                "fake-claude: $scenario$more",
                cancel,
                onAction,
                pictures,
            ),
        )
    }

    companion object {
        private const val TOKEN = "secret-token"
    }
}
