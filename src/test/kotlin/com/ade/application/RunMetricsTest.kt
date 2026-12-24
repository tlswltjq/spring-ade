package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeCheckRunner
import com.ade.FakeModelConversations
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AgentUsage
import com.ade.domain.CheckResult
import com.ade.domain.ModelUsage
import com.ade.testAgent
import com.ade.testAnalyst
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 작업을 실행하고 /actuator/prometheus에 나온 값을 읽는다. 다른 테스트와 서버를 함께 쓰지 않아 0부터 센다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // 테스트에서는 Spring Boot가 지표를 내보내지 않게 꺼 둔다.
    properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h", "management.prometheus.metrics.export.enabled=true"],
)
class RunMetricsTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val runNextAnalysis: RunNextAnalysis,
    @param:Autowired private val submitTask: SubmitTask,
    @param:Autowired private val submitAnalysis: SubmitAnalysis,
    @param:Autowired private val recoverInterruptedTasks: RecoverInterruptedTasks,
    @param:Autowired private val reportRunState: ReportRunState,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val checkRunner: FakeCheckRunner,
    @param:Autowired private val model: FakeModelConversations,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    @BeforeEach
    fun clean() {
        listOf("analysis", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "task").forEach { jdbcClient.sql("delete from $it").update() }
        registerAgent.execute(testAgent(resource = "anthropic-key"))
        registerAgent.execute(testAnalyst())
        agentRunner.reset()
        checkRunner.reset()
        model.reset()
    }

    @Test
    @DisplayName("실행의 결과와 실패 원인, 기다린 시간, 쓴 token, 대기열과 자원의 상태를 내보낸다")
    fun exportsRuns() {
        // 처음부터 0으로 보인다. 그래야 첫 실패도 늘어난 것으로 센다.
        assertEquals(0.0, read("ade_tasks_ended_total", "FAILED", "CHECK_FAILED"))

        val usage = AgentUsage(listOf(ModelUsage("some-model", 200, 40, 60, 14, BigDecimal("0.5"))), complete = true)
        agentRunner.behavior = { AgentResult(AgentOutcome.SUCCEEDED, usage = usage) }
        submit(1)
        runNextTask.execute()
        checkRunner.behavior = { CheckResult(passed = false, reason = "실패") }
        submit(2)
        runNextTask.execute()
        agentRunner.behavior = { AgentResult(AgentOutcome.TIMED_OUT, failureReason = "시간", usage = usage) }
        submit(3)
        runNextTask.execute()
        model.endless = { error("답이 없다") }
        submitAnalysis.execute("octo/sample", 1, "analyst")
        runNextAnalysis.execute()
        submit(4)
        reportRunState.execute()

        val actual: Map<String, Double> = mapOf(
            "연 PR" to read("ade_tasks_ended_total", "PR_OPENED"),
            "검증 실패" to read("ade_tasks_ended_total", "FAILED", "CHECK_FAILED"),
            "시간 초과" to read("ade_tasks_ended_total", "FAILED", "TIME_LIMIT"),
            "성공한 시도" to read("ade_runs_seconds_count", "task", "anthropic-key", "SUCCEEDED"),
            "시간을 넘긴 시도" to read("ade_runs_seconds_count", "task", "anthropic-key", "TIMED_OUT"),
            "실패한 분석" to read("ade_runs_seconds_count", "analysis", "anthropic-key", "FAILED"),
            "꺼낸 작업" to read("ade_queue_wait_seconds_count", "task"),
            "꺼낸 분석" to read("ade_queue_wait_seconds_count", "analysis"),
            "찾은 횟수" to read("ade_queue_search_seconds_count", "true"),
            "입력 token" to read("ade_tokens_total", "anthropic-key", "some-model", "input"),
            "기다리는 작업" to read("ade_queue_size", "task"),
            "자원의 자리" to read("ade_resource_slots", "anthropic-key"),
            "예산" to read("ade_resource_budget_usd", "anthropic-key"),
        )
        assertEquals(
            mapOf(
                "연 PR" to 1.0, "검증 실패" to 1.0, "시간 초과" to 1.0, "성공한 시도" to 2.0, "시간을 넘긴 시도" to 1.0, "실패한 분석" to 1.0, "꺼낸 작업" to 3.0,
                "꺼낸 분석" to 1.0, "찾은 횟수" to 3.0, "입력 token" to 600.0, "기다리는 작업" to 1.0, "자원의 자리" to 5.0, "예산" to 100.0,
            ),
            actual,
        )
        assertTrue(read("ade_resource_charged_usd", "anthropic-key") >= 1.5)
    }

    @Test
    @DisplayName("서버를 켤 때 정리한 작업과 지금까지 끊긴 시도의 수를 내보낸다")
    fun exportsRecovery() {
        submit(1)
        jdbcClient.sql("update task set status = 'RUNNING'").update()
        jdbcClient.sql(
            "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at) " +
                "select 'att_1', id, 1, 'RUNNING', 'a', 'CLAUDE_CLI', 'm', 'anthropic-key', 'API_KEY', utc_timestamp(6) from task",
        ).update()

        recoverInterruptedTasks.execute()
        reportRunState.execute()

        assertEquals("1.0 0.0", "${read("ade_startup_recovered", "requeued")} ${read("ade_startup_recovered", "failed")}")
        assertEquals(1.0, read("ade_runs_interrupted_total", "task"))
    }

    private fun submit(issue: Int) = submitTask.execute("octo/sample", issue, null, null, null)

    // 그 이름의 지표 가운데 label의 값이 모두 있는 것 하나.
    private fun read(name: String, vararg labels: String): Double {
        val request: HttpRequest = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/actuator/prometheus")).build()
        val body: String = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).body()
        val lines: List<String> = body.lines().filter { line -> (line.startsWith("$name{") || line.startsWith("$name ")) && labels.all { "=\"$it\"" in line } }
        assertEquals(1, lines.size) { "$name ${labels.toList()}\n${body.lines().filter { it.startsWith("ade_") }.joinToString("\n")}" }
        return lines.single().substringAfterLast(' ').toDouble()
    }
}
