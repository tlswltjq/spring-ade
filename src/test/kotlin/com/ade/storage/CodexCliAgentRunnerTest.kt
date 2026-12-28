package com.ade.storage

import com.ade.domain.AgentExecutor
import com.ade.domain.AgentJob
import com.ade.domain.AgentNotStartedException
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AgentRuntime
import com.ade.domain.CancelSignal
import com.ade.domain.ContainerOwner
import com.ade.domain.ModelPrice
import com.ade.domain.ModelPrices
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
import java.math.BigDecimal
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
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

// 가짜 codex로 실행이 끝나는 모양을 모두 본다. 실제 CLI와 맞는지는 RealCodexTest가 본다.
class CodexCliAgentRunnerTest(
    @param:TempDir private val directory: Path,
) {
    private val launcher = LocalLauncher()
    private val runner = runner(launcher)

    @Test
    @DisplayName("성공하면 마지막 응답과 token을 돌려준다. 비용은 가격표로 계산한다")
    fun succeeds() {
        val result: AgentResult = run("success")

        assertEquals(AgentOutcome.SUCCEEDED, result.outcome, result.failureReason)
        assertEquals("fake-codex.txt를 고쳤다", result.finalResponse)
        assertNull(result.failureReason)
        assertTrue(directory.resolve("fake-codex.txt").exists())
        assertEquals("0.180.0", result.cliVersion)
        assertEquals("some-image", result.image)
        assertEquals("thread_1", result.sessionId)
        // 입력 260개에는 cache에서 읽은 80개와 cache에 쓴 20개가 들어 있다. (160*2 + 40*10 + 80*0.1 + 20*2.5) / 100만
        assertEquals("gpt-6.2-sol 160/40/80/20 0.000778", usage(result))
        assertTrue(result.usage!!.complete)
        assertEquals(emptyList<String>(), result.deniedTools)
        assertEquals(0, launcher.started.single().process.exitValue())
    }

    @Test
    @DisplayName("인증 정보와 허용 목록은 환경 변수로만 넘긴다")
    fun passesEnvironment() {
        run("success")

        val started: LocalLauncher.Started = launcher.started.single()
        assertEquals(listOf("codex", "app-server"), started.command)
        assertEquals(mapOf("CODEX_API_KEY" to KEY, "ADE_ALLOWED_TOOLS" to "Read\nEdit\nBash(./gradlew *)"), started.environment)
    }

    @Test
    @DisplayName("역할을 prompt의 앞에 붙인다")
    fun writesPrompt() {
        assertEquals("# 역할\n\n\"Kotlin\" 개발자\n\nfake-codex: echo\n이슈를 고친다", run("echo", role = "\"Kotlin\" 개발자", more = "\n이슈를 고친다").finalResponse)
    }

    @Test
    @DisplayName("그림은 글 뒤에 붙인다. 도구를 알릴 곳을 바꿔도 그대로다")
    fun writesPictures() {
        val job: AgentJob = job("sees-pictures", pictures = listOf(Picture(1, PictureType.JPEG, byteArrayOf(1, 1, 1)), Picture(2, PictureType.GIF, byteArrayOf(2, 2, 2))))

        assertEquals("그림 1 data:image/jpeg;base64,AQEB,그림 2 data:image/gif;base64,AgIC", runner.run(job.reporting {}).finalResponse)
    }

    @Test
    @DisplayName("띄우지 못했으면 AgentNotStartedException이다. turn을 시작하지 못했거나 가격이 없으면 시작하지 않은 것으로 돌려준다")
    fun tellsWhenAgentDidNotStart() {
        val failing = object : AgentLauncher {
            override fun start(owner: ContainerOwner, workspace: Workspace, runtime: AgentRuntime, command: List<String>, environment: Map<String, String>): RunningAgent =
                throw IllegalStateException("image가 없다")
        }
        assertThrows(AgentNotStartedException::class.java) { runner(failing).run(job("success")) }

        val rejected: AgentResult = run("success", model = "unknown-to-codex")
        assertEquals("FAILED 에이전트가 오류로 끝났습니다: 모르는 모델이다", "${rejected.outcome} ${rejected.failureReason}")
        assertFalse(rejected.agentStarted)
        assertTrue(run("success").agentStarted)

        val started: Int = launcher.started.size
        val unpriced: AgentResult = run("success", model = "unpriced")
        assertEquals("FAILED 모델 unpriced의 가격이 설정(ade.model-prices)에 없습니다.", "${unpriced.outcome} ${unpriced.failureReason}")
        assertFalse(unpriced.agentStarted)
        assertEquals(started, launcher.started.size)
    }

    @Test
    @DisplayName("도구를 쓸 때마다 알린다")
    fun reportsActions() {
        val actions: MutableList<String> = mutableListOf()

        val result: AgentResult = runner.run(job("uses-tools").reporting { actions += "${it.kind} ${it.target}" })

        assertEquals("SUCCEEDED 끝", "${result.outcome} ${result.finalResponse}")
        assertEquals(listOf("READ src/Login.kt", "WRITE src/New.kt"), actions)
    }

    @Test
    @DisplayName("hook이 막은 명령을 돌려준다. 실행은 계속된다")
    fun reportsDeniedTools() {
        val result: AgentResult = run("denied")

        assertEquals(AgentOutcome.SUCCEEDED, result.outcome)
        assertEquals(listOf("Bash: curl https://example.com"), result.deniedTools)
    }

    @Test
    @DisplayName("허용 목록을 확인하지 못한 도구를 쓰면 멈춘다. 멈추기 전에 끝났어도 실패다")
    fun failsWhenToolWasNotChecked() {
        listOf("hook-failed", "unchecked").forEach { scenario ->
            val result: AgentResult = run(scenario)

            assertEquals("FAILED 허용 목록을 확인하지 못한 도구를 써서 멈췄습니다.", "${result.outcome} ${result.failureReason}", scenario)
            assertNull(result.finalResponse)
        }
    }

    @Test
    @DisplayName("쓴 금액이 상한을 넘으면 멈춘다")
    fun stopsOverBudget() {
        val result: AgentResult = run("expensive")

        assertEquals("BUDGET_EXCEEDED 비용 상한 5달러를 넘겨 멈췄습니다.", "${result.outcome} ${result.failureReason}")
        assertEquals("gpt-6.2-sol 2500100/1/0/0 5.00021", usage(result))
        assertFalse(result.usage!!.complete)
    }

    @Test
    @DisplayName("계정의 한도에 걸리면 실패와 구분한다. 잠깐의 요청 제한은 한도가 아니다")
    fun reportsLimit() {
        val limited: AgentResult = run("limit")
        assertEquals("LIMIT_EXCEEDED 사용 한도에 걸렸습니다: You exceeded your current quota", "${limited.outcome} ${limited.failureReason}")
        assertTrue(limited.usage!!.complete)

        assertEquals(AgentOutcome.FAILED, run("too-many-requests").outcome)
    }

    @Test
    @DisplayName("API가 거절한 요청은 token을 쓰지 않는다. 도중에 끊긴 요청은 얼마나 썼는지 모른다")
    fun knowsWhetherUsageIsComplete() {
        val unauthorized: AgentResult = run("unauthorized")
        assertEquals("FAILED 에이전트가 오류로 끝났습니다: Incorrect API key", "${unauthorized.outcome} ${unauthorized.failureReason}")
        assertTrue(unauthorized.usage!!.let { it.complete && it.models.isEmpty() })

        // codex가 다시 시도하는 동안 기다리지 않는다.
        val wrongKey: AgentResult = run("wrong-key")
        assertEquals("FAILED 모델 API가 요청을 거절했습니다: unexpected status 401", "${wrongKey.outcome} ${wrongKey.failureReason}")
        assertTrue(wrongKey.usage!!.let { it.complete && it.models.isEmpty() })

        val disconnected: AgentResult = run("disconnected")
        assertEquals("gpt-6.2-sol 63/1/30/7 0.000157", usage(disconnected))
        assertFalse(disconnected.usage!!.complete)

        // 다시 불러 성공해도 끊긴 호출이 쓴 것은 모른다.
        assertEquals("SUCCEEDED false", run("reconnects").let { "${it.outcome} ${it.usage!!.complete}" })
        // 성공했으면 모델을 불렀다. token을 알려 주지 않았거나 값이 빠졌으면 0이 아니라 모르는 것이다.
        listOf("no-tokens", "odd-output").forEach { assertEquals("SUCCEEDED false", run(it).let { result -> "${result.outcome} ${result.usage!!.complete}" }, it) }
    }

    @Test
    @DisplayName("시간을 넘기면 하던 일을 멈추게 한다. 듣지 않으면 SIGTERM을 보내고, 그래도 듣지 않으면 강제로 끝낸다")
    fun stopsOnTimeout() {
        mapOf("slow" to 0, "deaf" to 143, "stuck" to 137).forEach { (scenario, exit) ->
            val result: AgentResult = run(scenario, timeLimit = Duration.ofSeconds(1))

            assertEquals("TIMED_OUT 제한 시간(1초)을 넘겨 멈췄습니다.", "${result.outcome} ${result.failureReason}", scenario)
            assertEquals(exit, launcher.started.last().process.exitValue(), scenario)
            assertEquals("gpt-6.2-sol 63/1/30/7 0.000157", usage(result), scenario)
            assertFalse(result.usage!!.complete, scenario)
        }
    }

    @Test
    @DisplayName("취소하면 시간 상한을 기다리지 않고 멈춘다. 그 전에 끝났으면 성공이다")
    fun stopsWhenCanceled() {
        fun runAndCancel(scenario: String): AgentResult {
            val cancel = CancelSignal()
            CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS).execute(cancel::send)
            return run(scenario, cancel = cancel)
        }

        assertEquals("CANCELED 사람이 취소해 멈췄습니다.", runAndCancel("slow").let { "${it.outcome} ${it.failureReason}" })
        assertEquals("SUCCEEDED 마쳤다", runAndCancel("finishes-late").let { "${it.outcome} ${it.finalResponse}" })
    }

    @Test
    @DisplayName("도중에 죽으면 실패다. 받은 만큼의 사용량을 담는다")
    fun failsWhenAgentDies() {
        val result: AgentResult = run("dies")

        assertEquals("FAILED 에이전트가 결과를 남기지 않고 끝났습니다.", "${result.outcome} ${result.failureReason}")
        assertEquals("gpt-6.2-sol 63/1/30/7 0.000157", usage(result))
        assertFalse(result.usage!!.complete)
    }

    @Test
    @DisplayName("codex가 사람에게 물으면 거절한다. 답을 기다리며 멈춰 있지 않는다")
    fun rejectsQuestions() {
        assertEquals("SUCCEEDED 거절됐다", run("asks").let { "${it.outcome} ${it.finalResponse}" })
    }

    @Test
    @DisplayName("값이 빠지거나 모르는 출력이 섞여도 실패하지 않는다")
    fun toleratesOddOutput() {
        val result: AgentResult = run("odd-output")

        assertEquals("SUCCEEDED 끝", "${result.outcome} ${result.finalResponse}")
        assertEquals("gpt-6.2-sol 0/0/9/0 0.000001", usage(result))
    }

    @Test
    @DisplayName("응답에 섞인 인증 정보는 가린다")
    fun masksCredential() {
        assertEquals("key는 ***다", run("leak").finalResponse)
    }

    @Test
    @DisplayName("서버가 멈추면(interrupt) agent를 끝내고 InterruptedException을 던진다")
    fun stopsWhenInterrupted() {
        val failure = CompletableFuture<Throwable>()
        val worker: Thread = Thread.ofPlatform().start {
            failure.complete(runCatching { run("stuck") }.exceptionOrNull())
        }
        while (launcher.started.isEmpty()) Thread.sleep(10)

        worker.interrupt()

        assertInstanceOf(InterruptedException::class.java, failure.get(10, TimeUnit.SECONDS))
        assertFalse(launcher.started.single().process.isAlive)
    }

    private fun usage(result: AgentResult): String = result.usage!!.models.single().let {
        "${it.model} ${it.inputTokens}/${it.outputTokens}/${it.cacheReadTokens}/${it.cacheWriteTokens} ${it.estimatedCostUsd!!.stripTrailingZeros().toPlainString()}"
    }

    private fun run(
        scenario: String,
        more: String = "",
        role: String? = null,
        model: String = MODEL,
        timeLimit: Duration = Duration.ofSeconds(30),
        cancel: CancelSignal = CancelSignal(),
    ): AgentResult = runner.run(job(scenario + more, role, model, timeLimit, cancel))

    private fun job(
        scenario: String,
        role: String? = null,
        model: String = MODEL,
        timeLimit: Duration = Duration.ofSeconds(30),
        cancel: CancelSignal = CancelSignal(),
        pictures: List<Picture> = emptyList(),
    ): AgentJob {
        val agent = testAgent(model, role = role, allowedTools = listOf("Read", "Edit", "Bash(./gradlew *)"), timeLimit = timeLimit, executor = AgentExecutor.CODEX_CLI)
        return AgentJob(
            testAttempt(),
            testAssignment(agent, testResource(ResourceType.OPENAI_API_KEY)),
            Workspace(directory, "ade/task-tsk_1", directory),
            testRuntime("some-image"),
            "fake-codex: $scenario",
            cancel,
            pictures = pictures,
        )
    }

    private fun runner(launcher: AgentLauncher): CodexCliAgentRunner {
        val price = ModelPrice(input = BigDecimal("2"), output = BigDecimal("10"), cacheRead = BigDecimal("0.10"), cacheWrite = BigDecimal("2.50"))
        val prices = ModelPrices(mapOf(MODEL to price, "unknown-to-codex" to price))
        return CodexCliAgentRunner(launcher, ResourceCredentials(mapOf("resource" to KEY)), prices, JsonMapper.builder().build(), grace = Duration.ofMillis(500))
    }

    companion object {
        private const val KEY = "secret-key"
        private const val MODEL = "gpt-6.2-sol"
    }
}
