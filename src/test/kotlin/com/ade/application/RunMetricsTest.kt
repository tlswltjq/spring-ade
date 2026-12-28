package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeCheckRunner
import com.ade.FakeIssueReader
import com.ade.FakeModelConversations
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.WithoutSubscription
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AgentUsage
import com.ade.domain.CheckResult
import com.ade.domain.ModelUsage
import com.ade.domain.QuotaUsage
import com.ade.domain.TaskId
import com.ade.testAgent
import com.ade.testAnalyst
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 작업을 실행하고 /actuator/prometheus에 나온 값을 읽는다. 세는 값은 테스트를 시작한 때부터 늘어난 만큼 본다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // 테스트에서는 Spring Boot가 지표를 내보내지 않게 꺼 둔다.
    properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h", "ade.worker.max-fixes=0", "ade.metrics.interval=1h", "management.prometheus.metrics.export.enabled=true"],
)
@ExtendWith(WithoutSubscription::class)
class RunMetricsTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val runNextAnalysis: RunNextAnalysis,
    @param:Autowired private val submitTask: SubmitTask,
    @param:Autowired private val submitAnalysis: SubmitAnalysis,
    @param:Autowired private val recoverInterruptedTasks: RecoverInterruptedTasks,
    @param:Autowired private val recoverAbandonedTasks: RecoverAbandonedTasks,
    @param:Autowired private val cancelTask: CancelTask,
    @param:Autowired private val reportRunState: ReportRunState,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val issueReader: FakeIssueReader,
    @param:Autowired private val checkRunner: FakeCheckRunner,
    @param:Autowired private val model: FakeModelConversations,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    // 테스트를 시작할 때의 지표.
    private var before: List<String> = emptyList()

    @BeforeEach
    fun clean() {
        listOf("analysis", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        registerAgent.execute(testAgent())
        registerAgent.execute(testAnalyst())
        agentRunner.reset()
        checkRunner.reset()
        model.reset()
        issueReader.association = "OWNER"
        before = scrape()
    }

    @Test
    @DisplayName("실행의 결과와 실패 원인, 기다린 시간, 쓴 token, 대기열과 자원의 상태를 내보낸다")
    fun exportsRuns() {
        // 처음부터 0으로 보인다. 그래야 첫 실패도 늘어난 것으로 센다.
        assertEquals(1, find(before, "ade_tasks_ended_total", "FAILED", "CHECK_FAILED").size)
        assertEquals(1, find(before, "ade_runs_seconds_count", "analysis", "anthropic-key", "FAILED").size)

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
            "연 PR" to increase("ade_tasks_ended_total", "PR_OPENED"),
            "검증 실패" to increase("ade_tasks_ended_total", "FAILED", "CHECK_FAILED"),
            "시간 초과" to increase("ade_tasks_ended_total", "FAILED", "TIME_LIMIT"),
            "성공한 시도" to increase("ade_runs_seconds_count", "task", "anthropic-key", "SUCCEEDED"),
            "시간을 넘긴 시도" to increase("ade_runs_seconds_count", "task", "anthropic-key", "TIMED_OUT"),
            "실패한 분석" to increase("ade_runs_seconds_count", "analysis", "anthropic-key", "FAILED"),
            "꺼낸 작업" to increase("ade_queue_wait_seconds_count", "task"),
            "꺼낸 분석" to increase("ade_queue_wait_seconds_count", "analysis"),
            "찾은 횟수" to increase("ade_queue_search_seconds_count", "true"),
            "입력 token" to increase("ade_tokens_total", "anthropic-key", "some-model", "input"),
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

    @Test
    @DisplayName("금액 상한, 준비 실패, 실행 중의 취소를 나눠 세고, 기다린 시간은 다시 기다리기 시작한 때부터 잰다. 할 일이 없던 것도 센다")
    fun exportsCauses() {
        agentRunner.behavior = { AgentResult(AgentOutcome.BUDGET_EXCEEDED, failureReason = "금액") }
        submit(1)
        // 접수한 지는 오래됐고, 다시 기다린 지는 한 시간이다.
        jdbcClient.sql("update task set created_at = utc_timestamp(6) - interval 9 hour, updated_at = utc_timestamp(6) - interval 1 hour").update()
        reportRunState.execute()
        assertEquals(3600.0, read("ade_queue_longest_wait_seconds", "task"), 60.0)
        runNextTask.execute()
        issueReader.association = "NONE"
        submit(2)
        runNextTask.execute()
        issueReader.association = "OWNER"
        agentRunner.behavior = { job ->
            cancelTask.execute(job.attempt.taskId)
            AgentResult(AgentOutcome.CANCELED)
        }
        submit(3)
        runNextTask.execute()
        runNextTask.execute()

        val actual: Map<String, Double> = mapOf(
            "금액 상한" to increase("ade_tasks_ended_total", "FAILED", "BUDGET"),
            "준비 실패" to increase("ade_tasks_ended_total", "FAILED", "PREPARATION"),
            "취소" to increase("ade_tasks_ended_total", "CANCELED"),
            "할 일이 없음" to increase("ade_queue_search_seconds_count", "false"),
        )
        assertEquals(mapOf("금액 상한" to 1.0, "준비 실패" to 1.0, "취소" to 1.0, "할 일이 없음" to 1.0), actual)
        assertEquals(3600.0, increase("ade_queue_wait_seconds_sum", "task"), 60.0)
    }

    @Test
    @DisplayName("앞의 작업을 기다리는 작업은 따로 세고, 기다린 시간은 앞의 작업이 끝난 때부터 잰다")
    fun exportsBlocked() {
        val first: TaskId = submit(1).task.id
        submitTask.execute("octo/sample", 2, null, null, null, listOf(first))
        jdbcClient.sql("update task set updated_at = utc_timestamp(6) - interval 9 hour").update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at) values (?, 3, 'OPEN', 0, utc_timestamp(6))").param(first.value).update()
        jdbcClient.sql("update task set status = 'PR_OPENED' where id = ?").param(first.value).update()
        reportRunState.execute()
        assertEquals("1.0 0.0 0.0", "${read("ade_tasks_blocked")} ${read("ade_queue_size", "task")} ${read("ade_queue_longest_wait_seconds", "task")}")

        jdbcClient.sql("update pull_request set state = 'MERGED', ended_at = utc_timestamp(6) - interval 1 hour").update()
        reportRunState.execute()
        assertEquals("0.0 1.0", "${read("ade_tasks_blocked")} ${read("ade_queue_size", "task")}")
        assertEquals(3600.0, read("ade_queue_longest_wait_seconds", "task"), 60.0)
        runNextTask.execute()
        assertEquals(3600.0, increase("ade_queue_wait_seconds_sum", "task"), 60.0)
    }

    @Test
    @DisplayName("끝을 저장하지 못해 정리한 작업을 센다. 상태를 읽지 못하면 앞의 값을 내보내지 않는다")
    fun exportsAbandonedAndUnknown() {
        submit(1)
        agentRunner.behavior = {
            // 끝을 저장하지 못하게 한다.
            jdbcClient.sql("rename table task_attempt_quota to task_attempt_quota_moved").update()
            AgentResult(AgentOutcome.SUCCEEDED, quotas = listOf(QuotaUsage("five_hour", null, null, null, null)))
        }
        try {
            assertThrows(Exception::class.java) { runNextTask.execute() }
            assertThrows(Exception::class.java) { reportRunState.execute() }
            assertEquals(emptyList<String>(), find(scrape(), "ade_queue_size"))
        } finally {
            jdbcClient.sql("rename table task_attempt_quota_moved to task_attempt_quota").update()
        }
        assertEquals(0.0, increase("ade_tasks_abandoned_total", "requeued"))

        recoverAbandonedTasks.execute()
        reportRunState.execute()

        assertEquals(1.0, increase("ade_tasks_abandoned_total", "requeued"))
        assertEquals(1.0, read("ade_queue_size", "task"))
    }

    private fun submit(issue: Int) = submitTask.execute("octo/sample", issue, null, null, null, emptyList())

    private fun read(name: String, vararg labels: String): Double = valueOf(scrape(), name, *labels)

    // 테스트를 시작한 뒤 늘어난 만큼. 그때 없던 것은 0으로 본다.
    private fun increase(name: String, vararg labels: String): Double =
        read(name, *labels) - if (find(before, name, *labels).isEmpty()) 0.0 else valueOf(before, name, *labels)

    // 그 이름의 지표 가운데 label의 값이 모두 있는 것 하나의 값.
    private fun valueOf(lines: List<String>, name: String, vararg labels: String): Double {
        val found: List<String> = find(lines, name, *labels)
        assertEquals(1, found.size) { "$name ${labels.toList()}" }
        return found.single().substringAfterLast(' ').toDouble()
    }

    private fun find(lines: List<String>, name: String, vararg labels: String): List<String> =
        lines.filter { line -> (line.startsWith("$name{") || line.startsWith("$name ")) && labels.all { "=\"$it\"" in line } }

    private fun scrape(): List<String> {
        val request: HttpRequest = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/actuator/prometheus")).build()
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).body().lines()
    }
}
