package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeCheckRunner
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.domain.CheckResult
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.testAgent
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 검증에 쓸 라이브러리를 받는 곳이 받아 주지 않을 때. agent가 쓴 token을 버리지 않아야 한다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h", "ade.worker.outage-limit=2s"])
class DownloadOutageTest(
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val cancelTask: CancelTask,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val checkRunner: FakeCheckRunner,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val id = TaskId("tsk_1")

    @BeforeEach
    fun insertTask() {
        clean()
        registerAgent.execute(testAgent(resource = "claude-main"))
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) " +
                "values ('tsk_1', 'octo/sample', 1, 'main', 'QUEUED', utc_timestamp(6), utc_timestamp(6))",
        ).update()
        workspaceManager.changedFiles = listOf("auth/A.kt", "gateway/B.kt")
    }

    @AfterEach
    fun clean() {
        agentRunner.reset()
        checkRunner.reset()
        pullRequests.reset()
        workspaceManager.reset()
        listOf("task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "pull_request", "task_prior", "task")
            .forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("기다렸다가 그 검증만 다시 하고 PR까지 간다")
    fun waits() {
        var downloads = 0
        checkRunner.behavior = { if (it.directory == "gateway" && downloads++ == 0) DOWNLOAD_FAILED else CheckResult(passed = true) }

        runNextTask.execute()

        assertEquals("PR_OPENED null", status())
        assertEquals(listOf("tsk_1"), agentRunner.ran)
        assertEquals(listOf("auth", "gateway", "gateway"), ranDirectories())
        assertEquals(listOf("auth: ./gradlew unitTest", "gateway: ./gradlew test"), pullRequests.checks)
    }

    @Test
    @DisplayName("끝내 받지 못하면 까닭을 적고 FAILED로 끝낸다. 다시 맡기면 agent를 실행하지 않고 검증부터 한다")
    fun givesUp() {
        checkRunner.behavior = { DOWNLOAD_FAILED }
        runNextTask.execute()
        assertEquals(
            "FAILED 검증에 쓸 라이브러리를 받지 못했습니다. 다시 맡기면 검증부터 합니다. auth에서 ./gradlew unitTest: exit 1\n${DOWNLOAD_FAILED.output}",
            status(),
        )
        assertEquals(listOf("auth", "auth"), ranDirectories())

        retry()
    }

    @Test
    @DisplayName("기다리는 동안 취소하면 CANCELED로 끝내고, 다시 맡기면 검증부터 한다")
    fun cancels() {
        checkRunner.behavior = {
            CompletableFuture.delayedExecutor(300, TimeUnit.MILLISECONDS).execute { cancelTask.execute(id) }
            DOWNLOAD_FAILED
        }
        runNextTask.execute()
        assertEquals("CANCELED null", status())
        assertEquals(listOf("auth"), ranDirectories())

        retry()
    }

    private fun retry() {
        checkRunner.reset()
        retryTask.execute(id)
        runNextTask.execute()

        assertEquals("PR_OPENED null", status())
        assertEquals(listOf("tsk_1"), agentRunner.ran)
    }

    private fun status(): String {
        val task: Task = getTask.execute(id).history.task
        return "${task.status} ${task.failureReason}"
    }

    private fun ranDirectories(): List<String> = checkRunner.ran.map { it.substringAfter(" ").substringBefore(":") }

    companion object {
        private val DOWNLOAD_FAILED = CheckResult(
            passed = false,
            reason = "exit 1",
            output = "* What went wrong:\n> Could not GET 'https://repo.maven.apache.org/maven2/a.pom'.\n  > Received status code 429 from server: Too Many Requests",
        )
    }
}
