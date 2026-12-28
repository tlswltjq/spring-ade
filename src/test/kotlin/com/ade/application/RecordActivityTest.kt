package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeCheckRunner
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.WithoutSubscription
import com.ade.domain.ActionKind
import com.ade.domain.AgentAction
import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AttemptActivity
import com.ade.domain.CheckResult
import com.ade.domain.ResourceCredentials
import com.ade.domain.TaskId
import com.ade.domain.Workspace
import com.ade.storage.ClaudeCliAgentRunner
import com.ade.storage.LocalLauncher
import com.ade.testAgent
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper

// 실행 중인 agent가 마지막으로 한 일을 DB에 적고 읽는 것. 적지 못해도 실행은 그대로다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
@ExtendWith(WithoutSubscription::class)
class RecordActivityTest(
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val checkRunner: FakeCheckRunner,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("attempt_activity", "task_attempt_usage", "task_attempt_quota", "task_attempt_check", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task")
            .forEach { jdbcClient.sql("delete from $it").update() }
        registerAgent.execute(testAgent())
        agentRunner.reset()
        pullRequests.reset()
        checkRunner.reset()
        workspaceManager.reset()
    }

    @Test
    @DisplayName("도는 동안에만 마지막으로 한 일과 수가 보인다. 검증하는 동안과 끝난 뒤에는 보이지 않고, 늦게 적히는 것도 없다")
    fun showsOnlyWhileRunning() {
        insertTask("tsk_1")
        var before: AttemptActivity? = null
        var during: AttemptActivity? = null
        var checking: AttemptActivity? = null
        agentRunner.behavior = { job ->
            before = activity("tsk_1")
            job.onAction(AgentAction(ActionKind.READ, "a.kt"))
            job.onAction(AgentAction(ActionKind.COMMAND, "./gradlew test"))
            waitUntil { activity("tsk_1") != null }
            during = activity("tsk_1")
            job.onAction(AgentAction(ActionKind.READ, "late.kt"))
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "고쳤다")
        }
        checkRunner.behavior = {
            checking = activity("tsk_1")
            CheckResult(passed = true)
        }

        assertTrue(runNextTask.execute())

        assertNull(before)
        assertEquals("COMMAND ./gradlew test 2", during?.let { "${it.kind} ${it.target} ${it.count}" })
        assertNull(checking)
        assertEquals("PR_OPENED", status("tsk_1"))
        assertNull(activity("tsk_1"))
        val rows: List<String> = rows()
        Thread.sleep(3500)
        assertEquals(rows, rows())
    }

    @Test
    @DisplayName("Claude Code의 출력에서 읽은 것이 화면에 보일 값까지 이어진다. 비밀 값은 가린다")
    fun readsFromCli(@TempDir workspace: Path) {
        insertTask("tsk_1")
        val claude = ClaudeCliAgentRunner(LocalLauncher(), ResourceCredentials(mapOf("anthropic-key" to "secret-token")), JsonMapper.builder().build(), grace = Duration.ofMillis(200))
        var during: AttemptActivity? = null
        agentRunner.behavior = { job ->
            claude.run(AgentJob(job.attempt, job.assignment, Workspace(workspace, "branch", workspace), job.runtime, "fake-claude: uses-tools", job.cancel, job.onAction)).also {
                waitUntil { activity("tsk_1") != null }
                during = activity("tsk_1")
            }
        }

        runNextTask.execute()

        assertEquals("COMMAND echo *** ./gradlew test 3", during?.let { "${it.kind} ${it.target} ${it.count}" })
    }

    @Test
    @DisplayName("적지 못해도 실행은 성공한다")
    fun succeedsWithoutRecord() {
        insertTask("tsk_1")
        jdbcClient.sql("rename table attempt_activity to attempt_activity_gone").update()
        try {
            agentRunner.behavior = { job ->
                job.onAction(AgentAction(ActionKind.READ, "a.kt"))
                Thread.sleep(3500)
                AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "고쳤다")
            }
            assertTrue(runNextTask.execute())
        } finally {
            jdbcClient.sql("rename table attempt_activity_gone to attempt_activity").update()
        }
        assertEquals("PR_OPENED", status("tsk_1"))
    }

    @Test
    @DisplayName("함께 도는 시도마다 따로 적고, 시도의 행이 잠겨 있어도 기다리지 않는다")
    fun recordsEachAttempt() {
        listOf("tsk_1", "tsk_2").forEachIndexed { index, id -> insertTask(id, issue = index + 1) }
        val release = CountDownLatch(1)
        agentRunner.behavior = { job ->
            job.onAction(AgentAction(ActionKind.READ, job.attempt.taskId.value))
            release.await(30, TimeUnit.SECONDS)
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "고쳤다")
        }
        val pool: ExecutorService = Executors.newFixedThreadPool(2)
        try {
            val runs: List<Future<Boolean>> = List(2) { pool.submit<Boolean> { runNextTask.execute() } }
            waitUntil { agentRunner.ran.size == 2 }
            // 시도를 끝내는 트랜잭션이 잠근 것과 같다.
            transactionTemplate.executeWithoutResult {
                jdbcClient.sql("select id from task_attempt for update").query(String::class.java).list()
                // 이 트랜잭션은 처음 읽은 때의 것만 보므로 다른 연결로 읽는다.
                CompletableFuture.runAsync { waitUntil { rows().size == 2 } }.get(30, TimeUnit.SECONDS)
            }
            assertEquals(listOf("tsk_1", "tsk_2"), listOf("tsk_1", "tsk_2").map { activity(it)?.target })
            release.countDown()
            runs.forEach { assertTrue(it.get(30, TimeUnit.SECONDS)) }
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
        assertEquals(listOf(null, null), listOf("tsk_1", "tsk_2").map { activity(it) })
    }

    private fun activity(id: String): AttemptActivity? = getTask.execute(TaskId(id)).activity

    private fun rows(): List<String> = jdbcClient.sql("select concat_ws('|', attempt_id, kind, target, action_count, acted_at) from attempt_activity order by attempt_id").query(String::class.java).list().filterNotNull()

    private fun status(id: String): String = jdbcClient.sql("select status from task where id = ?").param(id).query(String::class.java).single()

    private fun insertTask(id: String, issue: Int = 1) {
        jdbcClient.sql("insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values (?, 'octo/sample', ?, 'develop', 'QUEUED', utc_timestamp(6), utc_timestamp(6))").params(id, issue).update()
    }

    private fun waitUntil(condition: () -> Boolean) {
        val end: Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!condition()) {
            check(System.nanoTime() < end) { "기다려도 되지 않는다" }
            Thread.sleep(20)
        }
    }
}
