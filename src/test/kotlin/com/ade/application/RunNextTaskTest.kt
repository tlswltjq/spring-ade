package com.ade.application

import com.ade.FakeAgentContainers
import com.ade.FakeAgentRunner
import com.ade.FakeCheckRunner
import com.ade.FakeIssueReader
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.cutConnections
import com.ade.domain.AgentAssignment
import com.ade.domain.AgentExecutor
import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AgentUsage
import com.ade.domain.CancelSignal
import com.ade.domain.CancelSignals
import com.ade.domain.ChangeRejectedException
import com.ade.domain.CheckResult
import com.ade.domain.ClaimedTask
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.ModelUsage
import com.ade.domain.QuotaUsage
import com.ade.domain.Recovery
import com.ade.domain.RegisteredAgent
import com.ade.domain.ResourceCredentials
import com.ade.domain.ResourceSelection
import com.ade.domain.SelectionMode
import com.ade.domain.Task
import com.ade.domain.TaskClaimer
import com.ade.domain.TaskId
import com.ade.domain.TaskNotCancelableException
import com.ade.domain.TaskPreparationException
import com.ade.domain.TaskStatus
import com.ade.domain.UnavailableReason
import com.ade.domain.UnavailableResource
import com.ade.domain.Verification
import com.ade.domain.Workspace
import com.ade.storage.ClaudeCliAgentRunner
import com.ade.storage.LocalLauncher
import com.ade.storage.TaskRepository
import com.ade.testAgent
import java.math.BigDecimal
import java.nio.file.Path
import java.sql.SQLNonTransientConnectionException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.mysql.MySQLContainer
import tools.jackson.databind.json.JsonMapper

// 작업을 꺼내 끝까지 실행하는 흐름. agent와 GitHub는 가짜다.
// 첫 회차가 늦게 오도록 해 두고(initial-delay) 테스트가 직접 실행한다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class RunNextTaskTest(
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val recoverInterruptedTasks: RecoverInterruptedTasks,
    @param:Autowired private val prepareWorker: PrepareWorker,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val cancelTask: CancelTask,
    @param:Autowired private val recoverAbandonedTasks: RecoverAbandonedTasks,
    @param:Autowired private val cancelSignals: CancelSignals,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val taskClaimer: TaskClaimer,
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val issueReader: FakeIssueReader,
    @param:Autowired private val agentContainers: FakeAgentContainers,
    @param:Autowired private val checkRunner: FakeCheckRunner,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val mysql: MySQLContainer,
) {
    // 다른 테스트가 같은 DB에 먼저 등록했으면 1이 아니다.
    private var agentVersion = 0

    @BeforeEach
    fun clean() {
        // 꺼내기만 하고 끝까지 실행하지 않은 테스트가 신호를 열어 둔다. 같은 id의 작업을 다시 넣기 전에 닫는다.
        jdbcClient.sql("select id from task").query(String::class.java).list().filterNotNull().map { TaskId(it) }
            .forEach { id -> cancelSignals.find(id)?.let { cancelSignals.close(id, it) } }
        // delete로 지우지 않는다. 지운 행의 흔적이 index에 잠시 남아, 같은 id의 시도를 다시 넣는 트랜잭션이
        // 옆 자리까지 잠그고 다른 작업의 시도를 기다리게 한다. 실제로는 id가 겹치지 않고 시도를 지우지 않는다.
        // 외래 키가 가리키는 table은 비어 있어도 truncate하지 못해, 같은 연결에서 그 검사를 잠시 끈다.
        transactionTemplate.executeWithoutResult {
            listOf(
                "set foreign_key_checks = 0", "truncate table task_attempt_usage", "truncate table task_attempt_quota",
                "truncate table task_attempt_check", "truncate table task_attempt", "set foreign_key_checks = 1",
            ).forEach { jdbcClient.sql(it).update() }
        }
        listOf("issue_request", "reply", "pull_request", "task_fix").forEach { jdbcClient.sql("delete from $it").update() }
        jdbcClient.sql("delete from task_prior").update()
        jdbcClient.sql("delete from task").update()
        agentVersion = registerAgent.execute(testAgent(resource = "claude-main")).version
        agentRunner.reset()
        pullRequests.reset()
        issueReader.association = "OWNER"
        issueReader.onFind = {}
        agentContainers.onPrepare = {}
        checkRunner.reset()
        workspaceManager.reset()
    }

    @Test
    @DisplayName("작업을 꺼내 PR까지 열고, 무엇으로 실행했는지 시도에 남긴다")
    fun runsTaskToPullRequest() {
        insertTask("tsk_1")
        var during: String? = null
        agentRunner.behavior = {
            during = task("tsk_1") + " / " + attempt("tsk_1")
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "고쳤다", sessionId = "session-1", cliVersion = "1.2.3", image = "ade-agent@sha256:1")
        }

        assertTrue(runNextTask.execute())

        assertEquals("RUNNING|-|- / 1|RUNNING|-|-", during)
        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
        assertEquals("1|SUCCEEDED|-|고쳤다", attempt("tsk_1"))
        assertTrue(pullRequests.bodies.single().endsWith("고쳤다"))
        assertEquals(
            "kotlin-backend|$agentVersion|CLAUDE_CLI|some-model|claude-main|SUBSCRIPTION|ade-agent@sha256:1|1.2.3|session-1|1",
            jdbcClient.sql(
                "select concat_ws('|', agent_name, agent_version, executor, model, resource_name, billing, image, cli_version, session_id, " +
                    "finished_at >= started_at) from task_attempt",
            ).query(String::class.java).single(),
        )
        assertFalse(runNextTask.execute())
    }

    @Test
    @DisplayName("작업에 적은 에이전트의 마지막 버전으로 실행하고, 시도에 버전을 남긴다. 실행할 수 없는 에이전트면 FAILED로 끝내고 다음 작업을 한다")
    fun runsWithAgentOfTask() {
        registerAgent.execute(testAgent(name = "other", model = "first", resource = "claude-main"))
        registerAgent.execute(testAgent(name = "gone", resource = "claude-main"))
        // 등록한 뒤에 자원의 설정이 빠졌다.
        jdbcClient.sql("""update agent_version set resources = '["removed"]' where agent_name = 'gone'""").update()
        listOf("other", "gone", "other").forEachIndexed { index, agent ->
            insertTask("tsk_$index", issue = index + 1, waitedSeconds = 10 - index)
            jdbcClient.sql("update task set agent_name = ? where id = ?").params(agent, "tsk_$index").update()
        }

        val models: MutableList<String> = mutableListOf()
        agentRunner.behavior = {
            models += it.assignment.agent.profile.model
            AgentResult(AgentOutcome.SUCCEEDED)
        }
        runNextTask.execute()
        val second: Int = registerAgent.execute(testAgent(name = "other", model = "second-${System.nanoTime()}", resource = "claude-main")).version
        repeat(2) { runNextTask.execute() }

        assertEquals("first", models.first())
        assertEquals(2, models.size)
        assertTrue(models.last().startsWith("second-"))
        assertEquals(listOf("tsk_0|other|${second - 1}", "tsk_2|other|$second"), rows("select concat_ws('|', task_id, agent_name, agent_version) from task_attempt order by task_id"))
        assertEquals("FAILED|에이전트(gone)가 쓰는 자원의 설정이 바뀌어 실행할 수 없습니다. 자원의 설정(ade.resources)을 확인해 주세요.|-", task("tsk_1"))
    }

    @Test
    @DisplayName("에이전트를 고를 수 없던 때에 접수한 작업은 기본 에이전트를 등록할 때까지 기다린다")
    fun waitsForDefaultAgent() {
        listOf("agent_version", "agent").forEach { jdbcClient.sql("delete from $it").update() }
        insertTask("tsk_1")

        assertFalse(runNextTask.execute())
        assertEquals("QUEUED|-|-", task("tsk_1"))

        registerAgent.execute(testAgent(resource = "claude-main"))
        assertTrue(runNextTask.execute())
        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
    }

    @Test
    @DisplayName("오래 기다린 작업부터 꺼낸다")
    fun runsOldestFirst() {
        insertTask("tsk_a", issue = 1, waitedSeconds = 10)
        insertTask("tsk_b", issue = 2, waitedSeconds = 30)
        insertTask("tsk_c", issue = 3, waitedSeconds = 20)

        repeat(3) { runNextTask.execute() }

        assertEquals(listOf("tsk_b", "tsk_c", "tsk_a"), agentRunner.ran)
    }

    @Test
    @DisplayName("agent가 실패하거나 시간을 넘기거나 예외를 던지면 시도와 작업에 이유를 남기고 끝낸다")
    fun recordsFailure() {
        insertTask("tsk_1", issue = 1, waitedSeconds = 3)
        insertTask("tsk_2", issue = 2, waitedSeconds = 2)
        insertTask("tsk_3", issue = 3, waitedSeconds = 1)

        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, failureReason = "가".repeat(1500)) }
        runNextTask.execute()
        agentRunner.behavior = { AgentResult(AgentOutcome.TIMED_OUT, failureReason = "시간 초과") }
        runNextTask.execute()
        agentRunner.behavior = { throw IllegalStateException("/home/user/secret") }
        runNextTask.execute()

        assertEquals("FAILED|${"가".repeat(1000)}|-", task("tsk_1"))
        assertEquals("1|FAILED|${"가".repeat(1000)}|-", attempt("tsk_1"))
        assertEquals("FAILED|시간 초과|-", task("tsk_2"))
        assertEquals("1|TIMED_OUT|시간 초과|-", attempt("tsk_2"))
        // 예외 메시지는 남기지 않는다.
        assertEquals("FAILED|에이전트를 실행하지 못했습니다.|-", task("tsk_3"))
        assertEquals("1|FAILED|에이전트를 실행하지 못했습니다.|-", attempt("tsk_3"))
        assertEquals(emptySet<String>(), workspaceManager.remaining)
    }

    @Test
    @DisplayName("한도에 걸린 작업은 다시 맡기지 않아도 다른 자원에서 처음부터 실행한다")
    fun movesToAnotherResourceAfterLimit() {
        registerAgent.execute(testAgent(name = "ordered", selection = ResourceSelection(SelectionMode.ORDERED, listOf("claude-main", "anthropic-key"))))
        insertTask("tsk_1")
        jdbcClient.sql("update task set agent_name = 'ordered'").update()
        agentRunner.behavior = { limited(resetsAt = Instant.now().plusSeconds(3600)) }

        runNextTask.execute()

        assertEquals("QUEUED|-|-", task("tsk_1"))
        assertEquals("1|LIMIT_EXCEEDED|한도|-", attempt("tsk_1"))
        assertEquals(emptySet<String>(), workspaceManager.remaining)

        agentRunner.reset()
        runNextTask.execute()

        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
        assertEquals(listOf("claude-main", "anthropic-key"), rows("select resource_name from task_attempt order by attempt_number"))
    }

    @Test
    @DisplayName("쓸 자원이 하나도 없으면 다음 에이전트(fallback)가 처음부터 이어 맡고, 한도가 풀리면 다음 작업은 다시 원래 에이전트가 맡는다")
    fun handsOverToFallback() {
        registerAgent.execute(testAgent(name = "codex", model = "gpt-6.2-sol", resource = "openai-key", executor = AgentExecutor.CODEX_CLI))
        registerAgent.execute(testAgent(name = "claude", resource = "claude-main", fallback = "codex"))
        listOf("tsk_1", "tsk_2", "tsk_3").forEachIndexed { index, id -> insertTask(id, issue = index + 1, waitedSeconds = 10 - index) }
        jdbcClient.sql("update task set agent_name = 'claude'").update()
        agentRunner.behavior = { limited(resetsAt = Instant.now().plusSeconds(3600)) }
        runNextTask.execute()
        agentRunner.reset()

        runNextTask.execute()

        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
        assertEquals(
            listOf("claude 1 CLAUDE_CLI claude-main", "codex 1 CODEX_CLI openai-key"),
            rows("select concat_ws(' ', agent_name, agent_version, executor, resource_name) from task_attempt order by attempt_number"),
        )
        assertEquals(
            "앞의 에이전트가 실행할 수 없어 이어 맡았습니다. claude(claude-main: 사용 한도에 걸려 초기화를 기다립니다). 에이전트에 적은 자원입니다.",
            rows("select resource_reason from task_attempt where attempt_number = 2").single(),
        )

        // 다음 에이전트의 자리도 찼다. 기다리는 이유는 둘 다 보여 준다.
        assertEquals("codex", taskClaimer.claim()!!.assignment!!.agent.profile.name)
        assertNull(taskClaimer.claim())
        assertEquals(
            listOf("claude-main LIMIT", "openai-key CONCURRENCY"),
            getTask.execute(TaskId("tsk_3")).wait!!.resources.map { "${it.resource.name} ${it.reason}" },
        )

        // 한 시간이 지났다.
        jdbcClient.sql("update task_attempt set finished_at = finished_at - interval 1 hour").update()
        jdbcClient.sql("update task_attempt_quota set resets_at = resets_at - interval 1 hour, finished_at = finished_at - interval 1 hour").update()
        assertNull(getTask.execute(TaskId("tsk_3")).wait)
        assertEquals("claude", taskClaimer.claim()!!.assignment!!.agent.profile.name)
    }

    @Test
    @DisplayName("자원의 설정이 바뀌어 실행할 수 없는 에이전트는 건너뛰고 다음 에이전트가 맡는다. 둘 다 그러면 FAILED로 끝낸다. 돌고 도는 연결이 있어도 멈추지 않는다")
    fun skipsBrokenAgent() {
        registerAgent.execute(testAgent(name = "second", resource = "anthropic-key"))
        registerAgent.execute(testAgent(name = "first", resource = "claude-main", fallback = "second"))
        fun breakAgent(name: String) = jdbcClient.sql("update agent_version set resources = '[\"gone\"]' where agent_name = ?").param(name).update()
        jdbcClient.sql("update agent_version set fallback = 'first' where agent_name = 'second'").update()
        listOf("tsk_1", "tsk_2").forEachIndexed { index, id -> insertTask(id, issue = index + 1, waitedSeconds = 10 - index) }
        jdbcClient.sql("update task set agent_name = 'first'").update()

        breakAgent("first")
        runNextTask.execute()
        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
        assertEquals(listOf("second anthropic-key"), rows("select concat_ws(' ', agent_name, resource_name) from task_attempt"))

        breakAgent("second")
        runNextTask.execute()
        assertEquals("FAILED|에이전트(first, second)가 쓰는 자원의 설정이 바뀌어 실행할 수 없습니다. 자원의 설정(ade.resources)을 확인해 주세요.|-", task("tsk_2"))
        jdbcClient.sql("update agent_version set fallback = null").update()
    }

    @Test
    @DisplayName("다른 자원이 없으면 초기화될 때까지 기다렸다가 실행한다. 시각을 모르면 한 시간이다. 그동안 다른 자원을 쓰는 뒤의 작업은 먼저 실행한다")
    fun waitsForResetAfterLimit() {
        registerAgent.execute(testAgent(name = "api", resource = "anthropic-key"))
        for (resetsAt: Instant? in listOf(Instant.now().plusSeconds(7200), null)) {
            val id = "tsk_$resetsAt".take(36)
            insertTask(id, waitedSeconds = 1)
            agentRunner.behavior = { limited(resetsAt) }
            runNextTask.execute()
            agentRunner.reset()

            assertFalse(runNextTask.execute())
            val waiting: UnavailableResource = getTask.execute(TaskId(id)).wait!!.resources.single()
            assertEquals("claude-main LIMIT", "${waiting.resource.name} ${waiting.reason}")
            assertEquals(if (resetsAt == null) 60L else 120L, Duration.between(Instant.now(), waiting.until).plusSeconds(30).toMinutes())
            insertTask("tsk_later", issue = 2)
            jdbcClient.sql("update task set agent_name = 'api' where id = 'tsk_later'").update()
            runNextTask.execute()
            assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_later"))
            assertEquals("QUEUED|-|-", task(id))

            // 두 시간이 지났다.
            jdbcClient.sql("update task_attempt set finished_at = finished_at - interval 2 hour").update()
            jdbcClient.sql("update task_attempt_quota set resets_at = resets_at - interval 2 hour, finished_at = finished_at - interval 2 hour").update()
            runNextTask.execute()
            assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task(id))
            clean()
            registerAgent.execute(testAgent(name = "api", resource = "anthropic-key"))
        }
    }

    @Test
    @DisplayName("취소를 받은 작업이 한도에 걸리면 다시 기다리지 않고 CANCELED로 끝낸다")
    fun cancelsWhenLimitIsHit() {
        insertTask("tsk_1")
        agentRunner.behavior = {
            cancelTask.execute(TaskId("tsk_1"))
            limited(resetsAt = null)
        }

        runNextTask.execute()

        assertEquals("CANCELED|-|-", task("tsk_1"))
        assertEquals("1|LIMIT_EXCEEDED|한도|-", attempt("tsk_1"))
        assertFalse(runNextTask.execute())
    }

    @Test
    @DisplayName("한도에 걸려 끝나는 순간에 취소해도 CANCELED가 되고, 기다리는 작업으로 남지 않는다")
    fun cancelsWhileLimitIsSaved() {
        val pool: ExecutorService = Executors.newSingleThreadExecutor()
        try {
            repeat(60) { round ->
                val id = "tsk_$round"
                jdbcClient.sql("update task_attempt set finished_at = '2026-01-01 00:00:00'").update()
                jdbcClient.sql("update task_attempt_quota set finished_at = '2026-01-01 00:00:00'").update()
                insertTask(id, issue = round + 1)
                val canceled = CompletableFuture<TaskStatus>()
                agentRunner.behavior = {
                    pool.submit {
                        LockSupport.parkNanos(round * 200_000L)
                        runCatching { cancelTask.execute(TaskId(id)).status }.onSuccess(canceled::complete).onFailure(canceled::completeExceptionally)
                    }
                    limited(resetsAt = null)
                }
                runNextTask.execute()

                assertTrue(canceled.get() in setOf(TaskStatus.CANCELED, TaskStatus.RUNNING), "round $round")
                assertEquals("CANCELED|-|-", task(id), "round $round")
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun limited(resetsAt: Instant?) = AgentResult(
        AgentOutcome.LIMIT_EXCEEDED,
        failureReason = "한도",
        quotas = listOf(QuotaUsage("five_hour", BigDecimal("0.5"), BigDecimal.ONE, "rejected", resetsAt), QuotaUsage("seven_day", null, BigDecimal("0.3"), "allowed", null)),
    )

    @Test
    @DisplayName("쓴 token은 모델별로, 한도는 종류별로 저장한다. 도중에 끊기거나 값이 빠진 시도에는 불완전하다고 표시한다. 저장할 수 없는 값은 비워 둔다")
    fun recordsUsageAndQuota(@TempDir workspace: Path) {
        val scenarios = listOf("success", "stuck", "odd-output", "out-of-range")
        scenarios.forEachIndexed { index, scenario ->
            insertTask("tsk_$scenario", issue = index + 1, waitedSeconds = 10 - index)
        }
        val claude = ClaudeCliAgentRunner(LocalLauncher(), ResourceCredentials(mapOf("claude-main" to "secret-token")), JsonMapper.builder().build(), grace = Duration.ofMillis(200))
        agentRunner.behavior = { job ->
            val scenario: String = job.attempt.taskId.value.removePrefix("tsk_")
            val assignment = with(job.assignment) {
                val timeLimit: Duration = Duration.ofSeconds(if (scenario == "stuck") 1 else 60)
                AgentAssignment(RegisteredAgent(agent.version, agent.profile.copy(timeLimit = timeLimit), agent.registeredAt), reservation)
            }
            claude.run(AgentJob(job.attempt, assignment, Workspace(workspace, "branch", workspace), job.runtime, "fake-claude: $scenario", job.cancel))
        }

        repeat(4) { runNextTask.execute() }

        assertEquals(listOf("PR_OPENED", "FAILED", "PR_OPENED", "PR_OPENED"), scenarios.map { task("tsk_$it").substringBefore("|") })
        assertEquals(
            listOf(
                "success|1|small-model|10|2|0|0|0.002500", "success|1|some-model|200|40|60|14|0.012500",
                "stuck|0|some-model|200|2|60|14|-", "odd-output|0|some-model|0|0|0|0|-",
                "out-of-range|0|some-model|7|0|0|0|-",
            ),
            rows(
                "select concat_ws('|', substr(a.task_id, 5), a.usage_complete, u.model, u.input_tokens, u.output_tokens, u.cache_read_tokens, " +
                    "u.cache_write_tokens, ifnull(u.estimated_cost_usd, '-')) from task_attempt_usage u join task_attempt a on a.id = u.attempt_id " +
                    "join task t on t.id = a.task_id order by t.issue_number, u.model",
            ),
        )
        assertEquals(
            listOf(
                "success|five_hour|0.410000|0.430000|allowed|2026-12-23 22:56:18.000000", "success|seven_day|0.170000|0.170000|allowed|2026-12-28 14:02:58.000000",
                "stuck|five_hour|0.410000|0.410000|allowed|2026-12-23 22:56:18.000000", "stuck|seven_day|0.170000|0.170000|allowed|2026-12-28 14:02:58.000000",
                "odd-output|five_hour|-|-|allowed|2026-12-23 22:56:18.000000",
                "out-of-range|five_hour|-|-|-|-",
            ),
            rows(
                "select concat_ws('|', substr(a.task_id, 5), q.quota_window, ifnull(q.first_utilization, '-'), ifnull(q.last_utilization, '-'), " +
                    "ifnull(q.status, '-'), ifnull(q.resets_at, '-')) from task_attempt_quota q join task_attempt a on a.id = q.attempt_id join task t on t.id = a.task_id " +
                    "order by t.issue_number, q.quota_window",
            ),
        )
        // 한도에 복사해 둔 자원과 끝난 시각은 시도의 것과 같다.
        assertEquals(
            emptyList<String>(),
            rows("select a.id from task_attempt_quota q join task_attempt a on a.id = q.attempt_id where not (q.resource_name <=> a.resource_name and q.finished_at <=> a.finished_at)"),
        )
    }

    @Test
    @DisplayName("맡을 수 없는 이슈면 agent를 실행하지 않고 이유를 남긴다")
    fun recordsPreparationFailure() {
        insertTask("tsk_1")
        issueReader.association = "NONE"

        assertTrue(runNextTask.execute())

        assertEquals(emptyList<String>(), agentRunner.ran)
        assertEquals("FAILED|이슈를 쓴 사람이 저장소의 소유자, 조직 구성원, 협업자가 아닙니다.|-", task("tsk_1"))
        assertEquals("1|FAILED|이슈를 쓴 사람이 저장소의 소유자, 조직 구성원, 협업자가 아닙니다.|-", attempt("tsk_1"))
    }

    @Test
    @DisplayName("서버가 멈추는 중에 난 예외는 실패로 적지 않는다. RUNNING으로 두어 다음에 시작할 때 다시 기다리게 한다")
    fun leavesRunningWhenInterrupted() {
        insertTask("tsk_1")
        agentRunner.behavior = {
            // HTTP client처럼 표시만 남기고 다른 예외를 던진다.
            Thread.currentThread().interrupt()
            throw IllegalStateException("I/O error")
        }

        assertThrows(InterruptedException::class.java) { runNextTask.execute() }

        assertEquals("RUNNING|-|-", task("tsk_1"))
        assertEquals("1|RUNNING|-|-", attempt("tsk_1"))
    }

    @Test
    @DisplayName("agent가 끝나면 바뀐 폴더와 거기에 기대는 폴더의 검증만 실행한다. 맞는 것이 없으면 검증 없이 PR을 연다")
    fun runsMatchingChecks() {
        val ids: List<String> = (1..4).map { "tsk_$it" }
        ids.forEachIndexed { index, id -> insertTask(id, issue = index + 1, waitedSeconds = 4 - index) }

        workspaceManager.changedFiles = listOf("auth/src/A.kt", "auth/src/B.kt", "gateway/C.kt", "authentication/D.kt", "README.md")
        runNextTask.execute()
        assertEquals(listOf("sample-image auth: ./gradlew unitTest", "sample-image gateway: ./gradlew test"), checkRunner.ran)
        assertEquals(listOf("auth: ./gradlew unitTest", "gateway: ./gradlew test"), pullRequests.checks)
        assertEquals(FakeWorkspaceManager.PUSHED, getTask.execute(TaskId("tsk_1")).history.attempts.single().pushedCommit)

        checkRunner.reset()
        pullRequests.reset()
        workspaceManager.changedFiles = listOf("README.md")
        runNextTask.execute()
        assertEquals(emptyList<String>(), checkRunner.ran + pullRequests.checks)

        // agent가 폴더째 지워 실행하지 않은 것은 통과한 검증에 넣지 않는다.
        workspaceManager.changedFiles = listOf("auth/A.kt", "gateway/B.kt")
        checkRunner.behavior = { if (it.directory == "auth") null else CheckResult(passed = true) }
        runNextTask.execute()
        assertEquals(listOf("gateway: ./gradlew test"), pullRequests.checks)

        // gateway는 그대로지만 libs/token에 기댄다.
        workspaceManager.changedFiles = listOf("libs/token/D.kt")
        checkRunner.reset()
        runNextTask.execute()
        assertEquals(listOf("sample-image gateway: ./gradlew test"), checkRunner.ran)

        ids.forEach { assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task(it)) }
        assertEquals(
            listOf(
                "5|-|auth ./gradlew unitTest PASSED -, gateway ./gradlew test PASSED -", "1|NO_MATCH|-",
                "2|-|auth ./gradlew unitTest SKIPPED -, gateway ./gradlew test PASSED -", "1|-|gateway ./gradlew test PASSED -",
            ),
            ids.map { verification(it) },
        )
    }

    @Test
    @DisplayName("검증이 하나라도 실패하면 push하지 않는다. 두 번 이어서 고쳐도 실패하면 FAILED로 끝내고 출력의 끝부분을 남긴다")
    fun failsWhenCheckFails() {
        listOf("tsk_1", "tsk_2").forEachIndexed { index, id -> insertTask(id, issue = index + 1, waitedSeconds = 2 - index) }
        workspaceManager.changedFiles = listOf("auth/A.kt", "gateway/B.kt")
        workspaceManager.push = { throw AssertionError("push하면 안 된다") }

        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1", output = "앞" + "뒤".repeat(700)) }
        repeat(3) { runNextTask.execute() }
        checkRunner.behavior = { throw IllegalStateException("/home/user/secret") }
        runNextTask.execute()

        assertEquals("FAILED|검증에 실패했습니다. auth에서 ./gradlew unitTest: exit 1\n${"뒤".repeat(700)}|-", task("tsk_1"))
        assertEquals("FAILED|검증을 실행하지 못했습니다.|-", task("tsk_2"))
        // agent는 성공했다. 실패한 뒤의 검증은 실행하지 않는다.
        assertEquals(listOf(1, 2, 3).map { "$it|SUCCEEDED|검증에 실패했습니다." }, attempts("tsk_1").map { it.substringBefore(" auth에서") })
        assertEquals("1|SUCCEEDED|-|고쳤다", attempt("tsk_2"))
        assertEquals(4, checkRunner.ran.size)
        // agent가 고친 파일이 거기에만 있다.
        assertEquals(setOf("tsk_1", "tsk_2"), workspaceManager.remaining)
        assertEquals("2|-|auth ./gradlew unitTest FAILED exit 1, gateway ./gradlew test NOT_RUN -", verification("tsk_1"))
        assertEquals("2|-|auth ./gradlew unitTest NOT_RUN -, gateway ./gradlew test NOT_RUN -", verification("tsk_2"))
    }

    @Test
    @DisplayName("검증에 실패하면 실패한 내용을 알려 주고 앞의 시도가 고친 것에서 이어 고친다. 도중에 끝난 시도가 있으면 처음부터 하되 실패한 내용은 알려 준다")
    fun repairsFailedCheck() {
        insertTask("tsk_1")
        val prompts: MutableList<String> = mutableListOf()
        agentRunner.behavior = { job -> AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "고쳤다").also { prompts += job.prompt } }
        val output: String = "LoginTest > 로그인한다 FAILED\n" + "테스트가 남긴 줄\n".repeat(200)
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1", output = output) }
        // 검증이 남긴 파일을 치우지 못해도 실패한 내용은 남긴다.
        val kept: MutableList<List<String>> = mutableListOf()
        workspaceManager.onDiscard = {
            kept += it
            error("지울 수 없다")
        }
        runNextTask.execute()
        assertEquals("QUEUED|-|-", task("tsk_1"))
        assertFalse("지난번에 통과하지 못한 검증" in prompts.single())
        assertEquals(listOf(workspaceManager.changedFiles), kept)

        runNextTask.execute()
        assertEquals("QUEUED|-|-", task("tsk_1"))
        assertEquals(listOf("tsk_1"), workspaceManager.keptChanges)
        // 이유에는 끝부분만 남지만 agent는 모두 본다.
        assertTrue("auth에서 ./gradlew unitTest: exit 1\n${output.trim()}\n```" in prompts.last(), prompts.last())

        // agent가 끝내지 못한 시도의 작업 공간은 치운다.
        checkRunner.reset()
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, failureReason = "실패") }
        runNextTask.execute()
        assertEquals(emptySet<String>(), workspaceManager.remaining)
        retryTask.execute(TaskId("tsk_1"))
        agentRunner.behavior = { job -> AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "고쳤다").also { prompts += job.prompt } }
        runNextTask.execute()

        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
        assertEquals(listOf("tsk_1", "tsk_1"), workspaceManager.keptChanges)
        assertTrue("LoginTest > 로그인한다 FAILED" in prompts.last())
        assertEquals(4, attempts("tsk_1").size)
    }

    @Test
    @DisplayName("작업 하나에 쓰는 금액의 상한에서 남은 만큼만 agent에 넘긴다. 거의 다 썼으면 실행하지 않고 끝낸다. 사람이 다시 맡기면 새로 세어 이어서 고친다")
    fun limitsCostOfTask() {
        insertTask("tsk_1")
        val budgets: MutableList<String> = mutableListOf()
        fun spend(usd: String, outcome: AgentOutcome = AgentOutcome.SUCCEEDED, reason: String? = null) {
            agentRunner.behavior = { job ->
                budgets += job.assignment.agent.profile.budgetUsd.stripTrailingZeros().toPlainString()
                AgentResult(outcome, failureReason = reason, usage = AgentUsage(listOf(ModelUsage("some-model", 1, 1, 0, 0, BigDecimal(usd))), complete = true))
            }
        }
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1", output = "실패") }
        spend("3.004")
        runNextTask.execute()
        spend("1.6")
        runNextTask.execute()
        assertEquals("QUEUED|-|-", task("tsk_1"))

        // 0.4달러가 남았다.
        assertFalse(runNextTask.execute())
        assertEquals("FAILED|작업 하나에 쓰는 금액의 상한 5달러 가운데 4.60달러를 썼습니다. 더 실행하지 않고 멈췄습니다. 검증에 실패했습니다. auth에서 ./gradlew unitTest: exit 1\n실패|-", task("tsk_1"))
        assertEquals(listOf("5", "1.99"), budgets)
        assertEquals(setOf("tsk_1"), workspaceManager.remaining)

        retryTask.execute(TaskId("tsk_1"))
        workspaceManager.keptChanges.clear()
        // 서버가 멈춰 얼마를 썼는지 모르는 시도는 세지 않는다.
        checkNotNull(taskClaimer.claim()).let { cancelSignals.close(it.task.id, it.cancel) }
        recoverInterruptedTasks.execute()
        spend("1")
        runNextTask.execute()
        assertEquals(listOf("5", "1.99", "5"), budgets)
        assertEquals(listOf("SUCCEEDED", "SUCCEEDED", "INTERRUPTED", "SUCCEEDED"), attempts("tsk_1").map { it.split("|")[1] })
    }

    @Test
    @DisplayName("남은 금액을 넘겨 멈췄으면, 상한이 에이전트에 적은 것보다 작은 까닭을 이유에 남긴다")
    fun explainsReducedBudget() {
        insertTask("tsk_1")
        agentRunner.behavior = { AgentResult(AgentOutcome.SUCCEEDED, usage = AgentUsage(listOf(ModelUsage("some-model", 1, 1, 0, 0, BigDecimal(2))), complete = true)) }
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1") }
        runNextTask.execute()
        agentRunner.behavior = { AgentResult(AgentOutcome.BUDGET_EXCEEDED, failureReason = "비용 상한 3.00달러를 넘겨 멈췄습니다.") }
        runNextTask.execute()

        assertEquals("FAILED|비용 상한 3.00달러를 넘겨 멈췄습니다. 실행하기 전까지 작업 하나에 쓰는 금액의 상한 5달러 가운데 2.00달러를 썼습니다.|-", task("tsk_1"))
    }

    @Test
    @DisplayName("바뀐 파일이 없으면 NO_CHANGES, push하지 못하면 FAILED, PR을 열지 못하면 PUSHED로 둔다")
    fun recordsDelivery() {
        insertTask("tsk_1", issue = 1, waitedSeconds = 3)
        insertTask("tsk_2", issue = 2, waitedSeconds = 2)
        insertTask("tsk_3", issue = 3, waitedSeconds = 1)

        workspaceManager.push = { false }
        runNextTask.execute()
        workspaceManager.push = { throw IllegalStateException("push") }
        runNextTask.execute()
        workspaceManager.push = { true }
        pullRequests.open = { throw IllegalStateException("open") }
        runNextTask.execute()

        assertEquals("NO_CHANGES|-|-", task("tsk_1"))
        assertEquals("FAILED|변경을 푸시하지 못했습니다.|-", task("tsk_2"))
        assertEquals("PUSHED|-|-", task("tsk_3"))
        // push하지 못한 작업은 agent가 고친 파일이 작업 공간에만 있어 남겨 둔다.
        assertEquals(setOf("tsk_2"), workspaceManager.remaining)
        // agent는 셋 다 성공했다.
        assertEquals(3, jdbcClient.sql("select count(*) from task_attempt where status = 'SUCCEEDED'").query(Int::class.java).single())
    }

    @Test
    @DisplayName("검증한 뒤 push하지 못한 작업을 다시 맡겨 검증하면 앞의 기록을 대신한다. 다시 검증하지 못했으면 통과했다는 기록이 남지 않는다")
    fun replacesVerification() {
        insertTask("tsk_1")
        workspaceManager.changedFiles = listOf("auth/A.kt", "gateway/B.kt")
        workspaceManager.push = { throw IllegalStateException("push") }
        runNextTask.execute()
        assertEquals("2|-|auth ./gradlew unitTest PASSED -, gateway ./gradlew test PASSED -", verification("tsk_1"))

        checkRunner.behavior = { if (it.directory == "auth") CheckResult(passed = true) else throw IllegalStateException("docker") }
        retryTask.execute(TaskId("tsk_1"))
        runNextTask.execute()
        assertEquals("2|-|auth ./gradlew unitTest PASSED -, gateway ./gradlew test NOT_RUN -", verification("tsk_1"))
        assertEquals(0, getTask.execute(TaskId("tsk_1")).history.attempts.single().checks.size)

        checkRunner.reset()
        workspaceManager.push = { true }
        workspaceManager.changedFiles = listOf("README.md")
        retryTask.execute(TaskId("tsk_1"))
        runNextTask.execute()
        assertEquals("1|NO_MATCH|-", verification("tsk_1"))
        assertEquals(1, attempts("tsk_1").size)
    }

    @Test
    @DisplayName("worker 둘이 동시에 꺼내도 작업마다 한 번만 실행된다")
    fun runsEachTaskOnceWithTwoWorkers() {
        val ids: List<String> = (1..20).map { "tsk_$it" }
        ids.forEachIndexed { index, id -> insertTask(id, issue = index + 1) }
        val barrier = CyclicBarrier(2)
        val pool: ExecutorService = Executors.newFixedThreadPool(2)
        try {
            val ran: List<Int> = (1..2).map {
                pool.submit(Callable {
                    barrier.await()
                    var count = 0
                    while (runNextTask.execute()) count++
                    count
                })
            }.map { it.get() }

            assertEquals(20, ran.sum())
            assertEquals(ids.toSet(), agentRunner.ran.toSet())
            assertEquals(20, agentRunner.ran.size)
            assertEquals(20, jdbcClient.sql("select count(*) from task_attempt").query(Int::class.java).single())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    @DisplayName("다른 worker가 꺼내는 중인 작업은 기다리지 않고 다음 작업을 꺼낸다")
    fun skipsTaskBeingClaimed() {
        insertTask("tsk_1", issue = 1, waitedSeconds = 2)
        insertTask("tsk_2", issue = 2, waitedSeconds = 1)
        val pool: ExecutorService = Executors.newSingleThreadExecutor()
        try {
            transactionTemplate.executeWithoutResult {
                // 첫 트랜잭션이 작업을 잠그고 끝나지 않은 동안 다른 연결이 꺼낸다.
                val first: Task? = taskRepository.lockQueued(TaskId("tsk_1"))
                val second: ClaimedTask? = pool.submit(Callable { taskClaimer.claim() }).get()

                assertEquals("tsk_1", first?.id?.value)
                assertEquals("tsk_2", second?.task?.id?.value)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    @DisplayName("자원이 없는 에이전트의 작업은 기다리게 두고 뒤의 작업을 먼저 꺼낸다. agent가 이미 끝난 작업은 자원이 없어도 꺼낸다")
    fun skipsTaskWithoutResource() {
        registerAgent.execute(testAgent(name = "api", resource = "anthropic-key"))
        listOf("tsk_1", "tsk_2", "tsk_3", "tsk_4").forEachIndexed { index, id -> insertTask(id, issue = index + 1, waitedSeconds = 10 - index) }
        jdbcClient.sql("update task set agent_name = 'api' where id = 'tsk_3'").update()
        insertAttempt("att_4", "tsk_4", number = 1, status = "SUCCEEDED")
        workspaceManager.remaining += "tsk_4"

        // claude-main의 자리는 하나다.
        assertEquals(listOf("tsk_1", "tsk_3", "tsk_4", null), List(4) { taskClaimer.claim()?.task?.id?.value })
        assertEquals("QUEUED|-|-", task("tsk_2"))
    }

    @Test
    @DisplayName("기다리는 이유는 실제로 꺼낼 때처럼 작업에 남은 금액까지 줄인 상한으로 본다. 에이전트의 상한이 커도 바로 실행되는 작업을 예산이 모자라다고 하지 않는다")
    fun tellsWaitWithReducedBudget() {
        registerAgent.execute(testAgent(name = "api", resource = "anthropic-key", budgetUsd = BigDecimal(20)))
        listOf("tsk_0" to "FAILED", "tsk_1" to "QUEUED").forEachIndexed { index, (id, status) -> insertTask(id, issue = index + 1, status = status) }
        jdbcClient.sql("update task set agent_name = 'api'").update()
        insertAttempt("att_0", "tsk_0", number = 1, status = "FAILED")
        fun charge(usd: String) = jdbcClient.sql("update task_attempt set resource_name = 'anthropic-key', charged_usd = ? where id = 'att_0'").param(BigDecimal(usd)).update()
        fun wait(): String? = getTask.execute(TaskId("tsk_1")).wait?.resources?.joinToString { "${it.resource.name} ${it.reason}" }

        // 예산은 100달러다. 작업의 상한이 5달러라 6달러만 예약한다.
        charge("80")
        assertNull(wait())
        charge("95")
        assertEquals("anthropic-key BUDGET", wait())
        assertNull(taskClaimer.claim())

        // 앞에서 3달러를 써 2달러만 더 쓴다.
        insertAttempt("att_1", "tsk_1", number = 1, status = "FAILED")
        jdbcClient.sql("insert into task_attempt_usage values ('att_1', 'm', 1, 1, 0, 0, 3)").update()
        assertNull(wait())
        assertEquals(0, BigDecimal("2.4").compareTo(checkNotNull(taskClaimer.claim()?.assignment?.reservation?.usd)))
    }

    @Test
    @DisplayName("등록한 뒤에 자원의 예산이 에이전트의 상한보다 작아져도, 줄인 상한으로 쓸 수 있는 자원이면 그 자원이 비기를 기다린다고 말한다")
    fun tellsWaitOfSmallResource() {
        registerAgent.execute(testAgent(name = "api", resource = "anthropic-key"))
        jdbcClient.sql("update agent_version set budget_usd = 90 where agent_name = 'api'").update()
        insertTask("tsk_0", issue = 1, status = "FAILED")
        insertTask("tsk_1", issue = 2)
        jdbcClient.sql("update task set agent_name = 'api'").update()
        insertAttempt("att_0", "tsk_0", number = 1, status = "FAILED")
        jdbcClient.sql("update task_attempt set resource_name = 'anthropic-key', charged_usd = 95").update()

        assertEquals(listOf("BUDGET"), getTask.execute(TaskId("tsk_1")).wait?.resources?.map { it.reason.name })
        assertNull(taskClaimer.claim())
        assertEquals("QUEUED|-|-", task("tsk_1"))
    }

    @Test
    @DisplayName("앞의 실행이 아직 끝나지 않은 작업은 다시 맡겨도 그 실행이 끝난 뒤에 꺼낸다")
    fun waitsForPreviousRunOfTask() {
        insertTask("tsk_1")
        val previous: ClaimedTask = checkNotNull(taskClaimer.claim())
        // 앞의 worker가 실패를 저장하고 작업 공간을 지우는 사이에 사람이 다시 맡겼다.
        jdbcClient.sql("update task_attempt set status = 'FAILED'").update()
        jdbcClient.sql("update task set status = 'QUEUED'").update()

        assertNull(taskClaimer.claim())

        cancelSignals.close(TaskId("tsk_1"), previous.cancel)
        val next: ClaimedTask = checkNotNull(taskClaimer.claim())
        assertEquals(2, next.attempt.number)
        // 늦게 닫아도 다음 실행의 신호는 그대로다.
        cancelSignals.close(TaskId("tsk_1"), previous.cancel)
        assertSame(next.cancel, cancelSignals.find(TaskId("tsk_1")))
    }

    @Test
    @DisplayName("작업을 꺼내다가 저장하지 못하면 기다리는 작업으로 남고, 다음에 다시 꺼낸다")
    fun claimsAgainAfterFailedClaim() {
        insertTask("tsk_1")
        jdbcClient.sql("alter table task_attempt add constraint ck_test check (attempt_number < 0)").update()
        try {
            assertThrows(Exception::class.java) { runNextTask.execute() }
        } finally {
            jdbcClient.sql("alter table task_attempt drop check ck_test").update()
        }
        assertEquals("QUEUED|-|-", task("tsk_1"))

        runNextTask.execute()

        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
    }

    @Test
    @DisplayName("이슈를 읽거나 push하다 GitHub에 닿지 않으면 실패로 끝내지 않고 기다렸다가 이어 간다")
    fun waitsForGitHub() {
        insertTask("tsk_1")
        var reads = 0
        issueReader.onFind = { if (reads++ == 0) throw GitHubUnavailableException("502") }
        var pushes = 0
        workspaceManager.push = { if (pushes++ == 0) throw GitHubUnavailableException("502") else true }

        runNextTask.execute()

        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
        assertEquals(listOf("tsk_1"), agentRunner.ran)
        assertEquals("2 2", "$reads $pushes")
    }

    @Test
    @DisplayName("GitHub나 DB를 기다리는 동안 취소하면 agent를 실행하지 않고 끝낸다")
    fun cancelsWhileWaitingForGitHub() {
        mapOf(
            "tsk_1" to GitHubUnavailableException("한도", retryAfter = Duration.ofMinutes(10)),
            "tsk_2" to DataAccessResourceFailureException("끊겼다", SQLNonTransientConnectionException("Communications link failure", "08S01")),
        ).forEach { (id, outage) ->
            insertTask(id)
            issueReader.onFind = {
                cancelTask.execute(TaskId(id))
                throw outage
            }

            runNextTask.execute()

            assertEquals("CANCELED|-|-", task(id))
            assertEquals("1|CANCELED|에이전트를 실행하기 전에 취소했습니다.|-", attempt(id))
        }
        assertEquals(emptyList<String>(), agentRunner.ran)
    }

    @Test
    @DisplayName("agent가 끝난 순간 DB가 끊겼으면 다시 닿을 때 결과를 저장하고, agent를 다시 실행하지 않는다")
    fun savesResultAfterDatabaseOutage() {
        insertTask("tsk_1")
        agentRunner.behavior = {
            mysql.cutConnections()
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "고쳤다")
        }

        runNextTask.execute()

        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
        assertEquals(listOf("1|SUCCEEDED|-|고쳤다"), attempts("tsk_1"))
    }

    @Test
    @DisplayName("DB를 기다렸다가 결과를 저장해도 끝난 때는 agent가 끝난 때다. 그사이 한도가 초기화됐으면 한 시간을 더 쉬지 않고 이어 간다")
    fun keepsEndTimeAfterDatabaseOutage() {
        insertTask("tsk_1")
        lateinit var endedAt: Instant
        agentRunner.behavior = {
            mysql.cutConnections()
            endedAt = Instant.now()
            // 다시 저장하기까지 1초를 기다린다(OutageWaiter).
            limited(resetsAt = endedAt.plusMillis(500))
        }
        runNextTask.execute()
        agentRunner.reset()

        assertEquals("QUEUED|-|-", task("tsk_1"))
        val finishedAt: Instant = checkNotNull(getTask.execute(TaskId("tsk_1")).history.attempts.single().finishedAt)
        assertTrue(finishedAt < endedAt.plusMillis(500)) { "$endedAt $finishedAt" }
        // 끊긴 연결을 바로 알아채 기다리지 않고 저장했을 수 있다. 그래도 초기화는 기다린다.
        Thread.sleep(maxOf(Duration.between(Instant.now(), endedAt.plusMillis(500)).toMillis() + 1, 0))
        assertTrue(runNextTask.execute())
        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
    }

    @Test
    @DisplayName("agent가 끝난 뒤 검증의 결과를 저장하지 못한 작업은 검증부터 다시 한다. 세 번 되풀이되면 FAILED로 끝내고, 다시 맡기면 검증부터 한다")
    fun recoversTaskAbandonedAfterAgent() {
        insertTask("tsk_1")
        fun abandon() {
            checkRunner.behavior = {
                jdbcClient.sql("rename table task_attempt_check to task_attempt_check_moved").update()
                CheckResult(passed = true)
            }
            try {
                assertThrows(Exception::class.java) { runNextTask.execute() }
            } finally {
                jdbcClient.sql("rename table task_attempt_check_moved to task_attempt_check").update()
            }
            assertEquals("RUNNING|-|-", task("tsk_1"))
        }
        repeat(2) {
            abandon()
            assertEquals(1, recoverAbandonedTasks.execute().resumed)
            assertEquals("QUEUED|-|-", task("tsk_1"))
        }

        abandon()
        checkRunner.reset()
        assertEquals(1, recoverAbandonedTasks.execute().failed)
        assertEquals("FAILED|에이전트가 끝난 뒤의 결과를 저장하지 못했습니다. 다시 맡기면 검증부터 합니다.|-", task("tsk_1"))
        retryTask.execute(TaskId("tsk_1"))
        runNextTask.execute()

        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
        assertEquals(listOf("tsk_1"), agentRunner.ran)
    }

    @Test
    @DisplayName("앞의 작업이 끝나야 할 작업은 꺼내지 않고 다음 작업을 한다. 앞의 작업이 실패하면 기다리고, 다시 맡겨 PR이 병합되면 시작한다")
    fun startsAfterPriorTaskIsMerged() {
        insertTask("tsk_first", issue = 1, waitedSeconds = 1)
        insertTask("tsk_second", issue = 2, waitedSeconds = 3)
        insertTask("tsk_other", issue = 3)
        jdbcClient.sql("insert into task_prior (task_id, prior_id) values ('tsk_second', 'tsk_first')").update()
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, failureReason = "실패") }
        assertTrue(runNextTask.execute())
        agentRunner.reset()
        assertTrue(runNextTask.execute())
        assertEquals(listOf("tsk_other"), agentRunner.ran)
        assertFalse(runNextTask.execute())

        retryTask.execute(TaskId("tsk_first"))
        assertTrue(runNextTask.execute())
        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_first"))
        assertFalse(runNextTask.execute())
        jdbcClient.sql("update pull_request set state = 'CLOSED', ended_at = utc_timestamp(6) where task_id = 'tsk_first'").update()
        assertFalse(runNextTask.execute())
        assertEquals("QUEUED|-|-", task("tsk_second"))

        jdbcClient.sql("update pull_request set state = 'MERGED' where task_id = 'tsk_first'").update()
        assertTrue(runNextTask.execute())
        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_second"))
    }

    @Test
    @DisplayName("앞의 작업이 바꿀 것이 없어 끝났으면 다음 작업을 시작한다")
    fun startsAfterPriorTaskWithoutChanges() {
        insertTask("tsk_first", issue = 1, status = "NO_CHANGES")
        insertTask("tsk_second", issue = 2)
        jdbcClient.sql("insert into task_prior (task_id, prior_id) values ('tsk_second', 'tsk_first')").update()

        assertTrue(runNextTask.execute())
        assertEquals(listOf("tsk_second"), agentRunner.ran)
    }

    @Test
    @DisplayName("agent가 끝난 작업이 기다리면, 작업 공간이 남아 있을 때는 이어 가고 지워졌으면 자원을 기다린다고 알린다")
    fun tellsWaitWhenWorkspaceIsGone() {
        listOf("tsk_kept", "tsk_gone").forEachIndexed { index, id ->
            insertTask(id, issue = index + 1)
            insertAttempt("att_$index", id, number = 1, status = "SUCCEEDED")
        }
        insertTask("tsk_running", issue = 3, status = "RUNNING")
        insertAttempt("att_9", "tsk_running", number = 1, status = "RUNNING")
        jdbcClient.sql("update task_attempt set resource_name = 'claude-main'").update()
        workspaceManager.remaining += "tsk_kept"

        assertNull(getTask.execute(TaskId("tsk_kept")).wait)
        assertEquals(UnavailableReason.CONCURRENCY, getTask.execute(TaskId("tsk_gone")).wait?.resources?.single()?.reason)

        assertEquals("tsk_kept", taskClaimer.claim()?.task?.id?.value)
        assertNull(taskClaimer.claim())
    }

    @Test
    @DisplayName("한 작업에 RUNNING 시도를 둘 넣을 수 없다")
    fun rejectsSecondRunningAttempt() {
        insertTask("tsk_1")
        assertNotNull(taskClaimer.claim())

        assertThrows(DuplicateKeyException::class.java) { insertAttempt("att_2", "tsk_1", number = 2, status = "RUNNING") }
        insertAttempt("att_3", "tsk_1", number = 3, status = "FAILED")
    }

    @Test
    @DisplayName("agent를 실행하다 서버가 멈췄으면 새 시도로 처음부터 실행한다. RUNNING이 아닌 작업은 그대로 둔다")
    fun restartsInterruptedAgent() {
        insertTask("tsk_running", issue = 1, status = "RUNNING")
        insertAttempt("att_1", "tsk_running", number = 1, status = "RUNNING")
        listOf("QUEUED", "PUSHED", "FAILED", "NO_CHANGES").forEachIndexed { index, status -> insertTask("tsk_$status", issue = index + 2, status = status) }
        // 하다 만 작업 공간이 남아 있어도 이어서 쓰지 않는다.
        workspaceManager.remaining += "tsk_running"

        val recovery: Recovery = recoverInterruptedTasks.execute()

        assertEquals("1 0", "${recovery.resumed} ${recovery.failed}")
        assertEquals("QUEUED|-|-", task("tsk_running"))
        listOf("QUEUED", "PUSHED", "FAILED", "NO_CHANGES").forEach { assertEquals("$it|-|-", task("tsk_$it")) }
        jdbcClient.sql("delete from task where id = 'tsk_QUEUED'").update()

        runNextTask.execute()

        assertEquals(listOf("tsk_running"), agentRunner.ran)
        assertEquals(listOf("1|INTERRUPTED|실행 중에 서버가 멈췄습니다.|-", "2|SUCCEEDED|-|고쳤다"), attempts("tsk_running"))
        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_running"))
    }

    @Test
    @DisplayName("agent가 끝난 뒤에 서버가 멈췄으면 agent를 다시 실행하지 않고 검증부터 한다. 작업 공간이 없어졌으면 새 시도로 실행한다")
    fun resumesFromVerification() {
        listOf("tsk_kept", "tsk_lost").forEachIndexed { index, id ->
            insertTask(id, issue = index + 1, waitedSeconds = 2 - index, status = "RUNNING")
            insertAttempt("att_$id", id, number = 1, status = "SUCCEEDED")
        }
        workspaceManager.remaining += "tsk_kept"
        recoverInterruptedTasks.execute()

        runNextTask.execute()
        assertEquals(emptyList<String>(), agentRunner.ran)
        assertEquals(listOf("sample-image auth: ./gradlew unitTest"), checkRunner.ran)
        assertEquals(listOf("1|SUCCEEDED|-|-"), attempts("tsk_kept"))
        assertEquals("1|-|auth ./gradlew unitTest PASSED -", verification("tsk_kept"))

        runNextTask.execute()
        assertEquals(listOf("tsk_lost"), agentRunner.ran)
        assertEquals(listOf("1|SUCCEEDED|-|-", "2|SUCCEEDED|-|고쳤다"), attempts("tsk_lost"))

        listOf("tsk_kept", "tsk_lost").forEach { assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task(it)) }
    }

    @Test
    @DisplayName("agent를 실행하는 중에 서버가 연달아 세 번 멈추면 FAILED로 끝낸다. 그 사이에 다르게 끝난 시도가 있으면 거기서부터 다시 센다")
    fun stopsAfterRepeatedInterruptions() {
        listOf("tsk_1" to "INTERRUPTED", "tsk_2" to "FAILED").forEachIndexed { index, (id, second) ->
            insertTask(id, issue = index + 1, status = "RUNNING")
            listOf("INTERRUPTED", second, "INTERRUPTED", "RUNNING").drop(if (index == 0) 1 else 0)
                .forEachIndexed { order, status -> insertAttempt("att_${index}_$order", id, number = order + 1, status = status) }
        }

        recoverInterruptedTasks.execute()

        assertEquals("FAILED|에이전트를 실행하는 중에 연달아 3번 끊겼습니다. 서버가 멈췄거나 실행의 끝을 저장하지 못했습니다.|-", task("tsk_1"))
        assertEquals("QUEUED|-|-", task("tsk_2"))
    }

    @Test
    @DisplayName("실패한 작업을 다시 맡기면 새 시도로 실행한다. 앞의 시도는 그대로 남고 PR은 하나다")
    fun retriesFailedTask() {
        insertTask("tsk_agent", issue = 1, waitedSeconds = 3)
        insertTask("tsk_check", issue = 2, waitedSeconds = 2)
        insertTask("tsk_rejected", issue = 3, waitedSeconds = 1)
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, failureReason = "실패", finalResponse = "처음") }
        runNextTask.execute()
        agentRunner.behavior = { AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "처음") }
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1") }
        repeat(3) { runNextTask.execute() }
        assertTrue(task("tsk_check").startsWith("FAILED|검증에 실패했습니다."))
        checkRunner.behavior = { CheckResult(passed = true) }
        workspaceManager.push = { throw ChangeRejectedException("token") }
        runNextTask.execute()
        assertEquals("FAILED|token|-", task("tsk_rejected"))

        val ids = listOf("tsk_agent", "tsk_check", "tsk_rejected")
        ids.forEach { assertEquals("QUEUED", retryTask.execute(TaskId(it)).status.name) }
        assertEquals("QUEUED|-|-", task("tsk_agent"))
        agentRunner.behavior = { AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "다시") }
        workspaceManager.push = { true }
        workspaceManager.keptChanges.clear()
        repeat(3) { runNextTask.execute() }

        // 검증에 실패한 것은 다시 맡겨도 고친 것에서 이어 간다. push하면 안 되는 것이 들었던 것은 버리고 처음부터 한다.
        assertEquals(listOf("tsk_check"), workspaceManager.keptChanges)
        ids.forEach { assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task(it)) }
        assertEquals(listOf("tsk_agent", "tsk_check", "tsk_check", "tsk_check", "tsk_rejected") + ids, agentRunner.ran)
        assertEquals(listOf("1|FAILED|실패|처음", "2|SUCCEEDED|-|다시"), attempts("tsk_agent"))
        // 버린 이유는 시도에 남는다.
        assertEquals(
            listOf(1, 2, 3).map { "$it|SUCCEEDED|검증에 실패했습니다. auth에서 ./gradlew unitTest: exit 1\n|처음" } + "4|SUCCEEDED|-|다시",
            attempts("tsk_check"),
        )
        assertEquals(listOf("1|SUCCEEDED|token|처음", "2|SUCCEEDED|-|다시"), attempts("tsk_rejected"))
        assertEquals(3, pullRequests.bodies.size)
    }

    @Test
    @DisplayName("검증을 실행하지 못했거나 push하지 못한 작업을 다시 맡기면 agent를 다시 실행하지 않고 남은 결과로 이어 간다")
    fun retriesWithoutAgentWhenResultIsUsable() {
        insertTask("tsk_check", issue = 1, waitedSeconds = 2)
        insertTask("tsk_push", issue = 2, waitedSeconds = 1)
        checkRunner.behavior = { throw IllegalStateException("Docker") }
        runNextTask.execute()
        checkRunner.behavior = { CheckResult(passed = true) }
        workspaceManager.push = { throw IllegalStateException("GitHub") }
        runNextTask.execute()
        workspaceManager.push = { true }

        listOf("tsk_check", "tsk_push").forEach { retryTask.execute(TaskId(it)) }
        repeat(2) { runNextTask.execute() }

        listOf("tsk_check", "tsk_push").forEach {
            assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task(it))
            assertEquals(listOf("1|SUCCEEDED|-|고쳤다"), attempts(it))
        }
        assertEquals(listOf("tsk_check", "tsk_push"), agentRunner.ran)
    }

    @Test
    @DisplayName("agent가 끝난 뒤 검증할 환경을 설치하지 못하면 그 이유로 끝내고, 설치하는 중에 취소하면 검증하지 않는다")
    fun preparesEnvironmentBeforeChecks() {
        val ids = listOf("tsk_broken", "tsk_canceled")
        ids.forEachIndexed { index, id -> insertTask(id, issue = index + 1, waitedSeconds = 2 - index) }
        agentRunner.behavior = {
            val taskId: TaskId = it.attempt.taskId
            agentContainers.onPrepare = { if (taskId.value == "tsk_broken") throw TaskPreparationException("설치하지 못했습니다.") else cancelTask.execute(taskId) }
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "고쳤다")
        }
        ids.forEach { _ ->
            agentContainers.onPrepare = {}
            runNextTask.execute()
        }

        assertEquals("FAILED|검증을 실행하지 못했습니다. 설치하지 못했습니다.|-", task("tsk_broken"))
        assertEquals("CANCELED|-|-", task("tsk_canceled"))
        assertEquals(emptyList<String>(), checkRunner.ran)
    }

    @Test
    @DisplayName("agent를 준비하거나 실행하는 중에 취소하면, agent가 어떻게 끝났든 작업은 CANCELED다. 다시 맡기면 새 시도로 실행한다")
    fun cancelsWhileAgentRuns() {
        val ids = listOf("tsk_prepare", "tsk_stopped", "tsk_failed")
        ids.forEachIndexed { index, id -> insertTask(id, issue = index + 1, waitedSeconds = 3 - index) }

        issueReader.onFind = { cancelTask.execute(TaskId("tsk_prepare")) }
        runNextTask.execute()
        issueReader.onFind = {}
        assertEquals(emptyList<String>(), agentRunner.ran)

        for (outcome: AgentOutcome in listOf(AgentOutcome.CANCELED, AgentOutcome.FAILED)) {
            agentRunner.behavior = { job ->
                assertTrue(cancelTask.execute(job.attempt.taskId).cancelRequested)
                assertTrue(job.cancel.isReceived)
                AgentResult(outcome, failureReason = "멈췄다", usage = AgentUsage(listOf(ModelUsage("m", 1, 2, 3, 4, null)), complete = true))
            }
            runNextTask.execute()
        }

        ids.forEach { assertEquals("CANCELED|-|-", task(it)) }
        assertEquals("1|CANCELED|에이전트를 실행하기 전에 취소했습니다.|-", attempt("tsk_prepare"))
        assertEquals("1|CANCELED|멈췄다|-", attempt("tsk_stopped"))
        assertEquals("1|FAILED|멈췄다|-", attempt("tsk_failed"))
        assertEquals(2, jdbcClient.sql("select count(*) from task_attempt_usage").query(Int::class.java).single())
        assertEquals(emptySet<String>(), workspaceManager.remaining)

        agentRunner.reset()
        retryTask.execute(TaskId("tsk_stopped"))
        runNextTask.execute()
        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_stopped"))
        assertEquals(2, attempts("tsk_stopped").size)
    }

    @Test
    @DisplayName("DB 오류로 끝을 저장하지 못해 RUNNING으로 남은 작업을 취소하고 다시 맡기면, 새 시도로 실행하고 다음 작업도 실행한다")
    fun cancelsTaskLeftRunning() {
        insertTask("tsk_1", issue = 1, waitedSeconds = 2)
        insertTask("tsk_2", issue = 2, waitedSeconds = 1)
        agentRunner.behavior = {
            jdbcClient.sql("rename table task_attempt_usage to task_attempt_usage_moved").update()
            AgentResult(AgentOutcome.SUCCEEDED, usage = AgentUsage(listOf(ModelUsage("m", 1, 2, 3, 4, null)), complete = true))
        }
        try {
            assertThrows(Exception::class.java) { runNextTask.execute() }
        } finally {
            jdbcClient.sql("rename table task_attempt_usage_moved to task_attempt_usage").update()
        }
        assertEquals("RUNNING|-|-", task("tsk_1"))
        agentRunner.reset()

        assertEquals(TaskStatus.RUNNING, cancelTask.execute(TaskId("tsk_1")).status)
        // 다른 연결에서 보아도 끝나 있을 때 지운다. 지우는 동안에는 다시 맡겨도 꺼내지 않게 신호가 열려 있다.
        var seenWhileRemoving = ""
        workspaceManager.onRemove = {
            seenWhileRemoving = CompletableFuture.supplyAsync { "${task("tsk_1")} ${cancelSignals.find(TaskId("tsk_1")) != null}" }.get()
        }
        assertEquals(1, recoverAbandonedTasks.execute().canceled)
        assertEquals("CANCELED|-|- true", seenWhileRemoving)
        assertFalse("tsk_1" in workspaceManager.remaining)
        assertEquals("1|INTERRUPTED|실행의 끝을 저장하지 못했습니다.|-", attempt("tsk_1"))
        retryTask.execute(TaskId("tsk_1"))
        workspaceManager.onRemove = {}
        repeat(2) { runNextTask.execute() }

        listOf("tsk_1", "tsk_2").forEach { assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task(it)) }
        assertEquals(2, attempts("tsk_1").size)
    }

    @Test
    @DisplayName("끝을 저장하지 못한 작업을 다시 기다리게 할 때 작업 공간을 지운다. 기다리다 취소하면 지울 사람이 없다")
    fun removesWorkspaceOfAbandonedTask() {
        insertTask("tsk_1", status = "RUNNING")
        insertAttempt("att_1", "tsk_1", number = 1, status = "RUNNING")
        workspaceManager.remaining += "tsk_1"

        assertEquals(1, recoverAbandonedTasks.execute().resumed)

        assertEquals("QUEUED|-|-", task("tsk_1"))
        assertEquals(emptySet<String>(), workspaceManager.remaining)
    }

    @Test
    @DisplayName("취소를 저장하기를 기다리는 사이에 다음 실행이 시작했으면 그 실행을 멈춘다")
    fun cancelsRunThatIsRunningWhenSaved() {
        val id = TaskId("tsk_1")
        insertTask(id.value, status = "RUNNING")
        val previous: CancelSignal = cancelSignals.open(id)
        val locked = CountDownLatch(1)
        val next: CancelSignal = Executors.newSingleThreadExecutor().use { executor ->
            val canceled: Future<*> = checkNotNull(
                transactionTemplate.execute {
                    taskRepository.lock(id)
                    val canceled: Future<*> = executor.submit {
                        locked.countDown()
                        cancelTask.execute(id)
                    }
                    locked.await()
                    // 취소가 이 잠금을 기다릴 때까지 둔다.
                    Thread.sleep(500)
                    // 앞의 실행이 한도에 걸려 끝나고, 다른 worker가 다시 꺼냈다.
                    cancelSignals.close(id, previous)
                    cancelSignals.open(id)
                    canceled
                },
            )
            canceled.get(10, TimeUnit.SECONDS)
            checkNotNull(cancelSignals.find(id))
        }

        assertFalse(previous.isReceived)
        assertTrue(next.isReceived)
    }

    @Test
    @DisplayName("검증하는 중에 취소하면 push하지 않는다. 다시 맡기면 agent를 다시 실행하지 않고 검증부터 한다")
    fun cancelsWhileChecking() {
        insertTask("tsk_1")
        workspaceManager.push = { throw AssertionError("push하면 안 된다") }
        // 취소와 겹쳐 검증이 통과하기도, 멈추기도 한다.
        for (passed: Boolean in listOf(true, false)) {
            checkRunner.behavior = {
                cancelTask.execute(TaskId("tsk_1"))
                CheckResult(passed, reason = "취소")
            }
            runNextTask.execute()
            assertEquals("CANCELED|-|-", task("tsk_1"))
            retryTask.execute(TaskId("tsk_1"))
        }

        checkRunner.reset()
        workspaceManager.push = { true }
        runNextTask.execute()

        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
        assertEquals("1|SUCCEEDED|-|고쳤다", attempt("tsk_1"))
        assertEquals(1, agentRunner.ran.size)
    }

    @Test
    @DisplayName("push를 시작한 뒤에는 취소를 받지 않고 PR까지 연다")
    fun rejectsCancelAfterPushStarts() {
        insertTask("tsk_1")
        workspaceManager.push = {
            assertThrows(TaskNotCancelableException::class.java) { cancelTask.execute(TaskId("tsk_1")) }
            true
        }

        runNextTask.execute()

        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
    }

    @Test
    @DisplayName("취소가 어느 순간에 와도, 받았으면 CANCELED이고 받지 않았으면 PR이 열린다")
    fun decidesOneOutcomeWhenCancelRaces() {
        // 취소하는 순간을 작업 하나가 걸리는 시간의 두 배까지 고르게 나눈다. 컴퓨터가 바빠도 끝나기 전과 끝난 뒤를 모두 지난다.
        var took = 0L
        repeat(5) { index ->
            insertTask("tsk_warm$index", issue = 100 + index)
            val started: Long = System.nanoTime()
            runNextTask.execute()
            took = System.nanoTime() - started
        }
        val pool: ExecutorService = Executors.newSingleThreadExecutor()
        try {
            val accepted: List<Boolean> = (1..60).map { round ->
                insertTask("tsk_$round", issue = round)
                val canceled = pool.submit(Callable {
                    LockSupport.parkNanos(round * took / 30)
                    runCatching { cancelTask.execute(TaskId("tsk_$round")) }
                        .onFailure { assertEquals(TaskNotCancelableException::class.java, it.javaClass) }.isSuccess
                })
                runNextTask.execute()

                canceled.get().also { assertEquals(if (it) "CANCELED|-|-" else "PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_$round"), "round $round") }
            }
            assertEquals(setOf(true, false), accepted.toSet())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    @DisplayName("취소를 받은 뒤 멈추기 전에 서버가 꺼졌으면, 다시 켤 때 이어 가지 않고 CANCELED로 끝낸다")
    fun finishesCancelAfterRestart() {
        listOf("RUNNING", "SUCCEEDED").forEachIndexed { index, status ->
            insertTask("tsk_$status", issue = index + 1, status = "RUNNING")
            insertAttempt("att_$status", "tsk_$status", number = 1, status = status)
        }
        jdbcClient.sql("update task set cancel_state = 'REQUESTED'").update()

        val recovery: Recovery = recoverInterruptedTasks.execute()

        assertEquals("0 0 2", "${recovery.resumed} ${recovery.failed} ${recovery.canceled}")
        listOf("RUNNING", "SUCCEEDED").forEach { assertEquals("CANCELED|-|-", task("tsk_$it")) }
        assertFalse(runNextTask.execute())
    }

    @Test
    @DisplayName("worker를 켤 때, 다시 쓸 결과가 없는 작업 공간을 지운다")
    fun removesWorkspacesOfFinishedTasks() {
        // 작업의 상태와 마지막 시도의 상태.
        val finished = listOf("PR_OPENED" to "SUCCEEDED", "NO_CHANGES" to "SUCCEEDED", "FAILED" to "TIMED_OUT", "FAILED" to "INTERRUPTED", "CANCELED" to "CANCELED")
        val unusable = listOf("QUEUED" to "INTERRUPTED", "PUSHED" to "SUCCEEDED")
        val usable = listOf("QUEUED" to "SUCCEEDED", "FAILED" to "SUCCEEDED", "CANCELED" to "SUCCEEDED")
        (finished + unusable + usable).forEachIndexed { index, (status, attempt) ->
            insertTask("tsk_$status$attempt", issue = index + 1, status = status)
            insertAttempt("att_$index", "tsk_$status$attempt", number = 1, status = attempt)
            workspaceManager.remaining += "tsk_$status$attempt"
        }
        workspaceManager.remaining += "tsk_unknown"

        prepareWorker.execute()

        assertEquals(usable.map { (status, attempt) -> "tsk_$status$attempt" }.toSet() + "tsk_unknown", workspaceManager.remaining)
    }

    private fun insertTask(id: String, issue: Int = 1, waitedSeconds: Int = 0, status: String = "QUEUED") {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values " +
                "(?, 'octo/sample', ?, 'develop', ?, utc_timestamp(6) - interval ? second, utc_timestamp(6))",
        ).params(id, issue, status, waitedSeconds).update()
    }

    private fun insertAttempt(id: String, taskId: String, number: Int, status: String) {
        jdbcClient.sql(
            "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, " +
                "billing, started_at) values (?, ?, ?, ?, 'a', 'CLAUDE_CLI', 'm', 'r', 'API_KEY', utc_timestamp(6))",
        ).params(id, taskId, number, status).update()
    }

    private fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()

    private fun task(id: String): String = jdbcClient
        .sql("select concat_ws('|', status, ifnull(failure_reason, '-'), ifnull(pr_url, '-')) from task where id = ?")
        .param(id).query(String::class.java).single()

    private fun attempt(taskId: String): String = attempts(taskId).single()

    // 마지막 시도의 검증. 바뀐 파일의 수, 실행하지 않은 이유, 실행하려던 것이다.
    private fun verification(taskId: String): String {
        val verification: Verification = getTask.execute(TaskId(taskId)).history.attempts.last().verification ?: return "-"
        return listOf(
            verification.changedFiles, verification.skip ?: "-",
            verification.checks.joinToString { "${it.directory} ${it.command} ${it.outcome} ${it.reason ?: "-"}" }.ifEmpty { "-" },
        ).joinToString("|")
    }

    private fun attempts(taskId: String): List<String> = jdbcClient
        .sql(
            "select concat_ws('|', attempt_number, status, ifnull(failure_reason, '-'), ifnull(final_response, '-')) " +
                "from task_attempt where task_id = ? order by attempt_number",
        )
        .param(taskId).query(String::class.java).list().filterNotNull()
}
