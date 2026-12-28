package com.ade.application

import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.domain.CancelSignal
import com.ade.domain.CancelSignals
import com.ade.domain.PullRequestRejectedException
import com.ade.domain.TaskId
import com.ade.testAgent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// push했지만 PR이 없는 작업의 PR을 여는 흐름. GitHub는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class OpenPendingPullRequestsTest(
    @param:Autowired private val openPendingPullRequests: OpenPendingPullRequests,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val cancelSignals: CancelSignals,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    @BeforeEach
    fun clean() {
        listOf("task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        pullRequests.reset()
        registerAgent.execute(testAgent(resource = "claude-main"))
    }

    @Test
    @DisplayName("다른 worker가 지금 PR을 여는 작업은 건드리지 않는다")
    fun skipsTaskBeingOpened() {
        insert("tsk_1", 1, "PUSHED")
        val signal: CancelSignal = cancelSignals.open(TaskId("tsk_1"))

        openPendingPullRequests.execute()
        assertEquals("PUSHED", status("tsk_1"))

        cancelSignals.close(TaskId("tsk_1"), signal)
        openPendingPullRequests.execute()
        assertEquals("PR_OPENED", status("tsk_1"))
    }

    private fun status(id: String): String = jdbcClient.sql("select status from task where id = ?").param(id).query(String::class.java).single()

    @Test
    @DisplayName("PR이 있으면 그 주소를 쓰고, 없으면 저장해 둔 검증과 응답으로 연다. GitHub가 거절하면 FAILED, 닿지 않으면 그대로 두고 나머지를 계속한다")
    fun opensPending() {
        listOf("unreachable", "found", "missing", "rejected").forEachIndexed { index, id -> insert(id, index + 1, "PUSHED") }
        insert("running", 5, "RUNNING")
        pullRequests.find = {
            when (it.id.value) {
                "unreachable" -> throw IllegalStateException("GitHub")
                "found" -> FakePullRequests.PR_URL
                else -> null
            }
        }
        pullRequests.open = { if (it.id.value == "rejected") throw PullRequestRejectedException("No commits") else "https://github.com/octo/sample/pull/2" }

        openPendingPullRequests.execute()

        assertEquals("PUSHED|-|-", task("unreachable"))
        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("found"))
        assertEquals("PR_OPENED|-|https://github.com/octo/sample/pull/2", task("missing"))
        assertEquals("FAILED|GitHub가 PR을 거절했습니다(No commits). 변경은 브랜치 ade/task-rejected에 푸시되어 있습니다.|-", task("rejected"))
        // 작업에 적은 이유는 다시 맡기면 지워지므로 시도에도 남긴다.
        assertEquals(
            listOf("att_rejected|GitHub가 PR을 거절했습니다(No commits). 변경은 브랜치 ade/task-rejected에 푸시되어 있습니다."),
            jdbcClient.sql("select concat_ws('|', id, failure_reason) from task_attempt where rejected").query(String::class.java).list(),
        )
        assertEquals("RUNNING|-|-", task("running"))
        assertEquals(listOf("auth: ./gradlew unitTest", "auth: ./gradlew unitTest"), pullRequests.checks)
        assertTrue(pullRequests.bodies.first().endsWith("고쳤다 missing"))
    }

    @Test
    @DisplayName("PR은 열렸는데 응답을 받지 못했으면 다시 열지 않고 그 PR을 찾아 쓴다")
    fun findsPullRequestOpenedWithoutResponse() {
        insert("tsk_1", 1, "QUEUED")
        pullRequests.open = { throw IllegalStateException("응답을 받지 못했다") }
        runNextTask.execute()
        assertEquals("PUSHED|-|-", task("tsk_1"))

        pullRequests.find = { FakePullRequests.PR_URL }
        openPendingPullRequests.execute()

        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
        assertEquals(1, pullRequests.bodies.size)
    }

    @Test
    @DisplayName("작업 공간은 PR을 열기 전에 지운다. PR이 거절돼도 덜 지운 것을 다시 쓰지 않는다")
    fun cleansWorkspaceBeforeOpening() {
        insert("tsk_new", 1, "QUEUED")
        insert("tsk_pending", 2, "PUSHED")
        workspaceManager.remaining += "tsk_pending"
        pullRequests.open = {
            assertFalse(workspaceManager.exists(it))
            throw PullRequestRejectedException("No commits")
        }

        runNextTask.execute()
        openPendingPullRequests.execute()

        listOf("tsk_new", "tsk_pending").forEach { assertTrue(task(it).startsWith("FAILED|GitHub가 PR을 거절했습니다"), task(it)) }
    }

    @Test
    @DisplayName("찾을 때는 없던 PR이 그 사이에 열려 GitHub가 거절하면, 다시 찾아 그 PR을 쓴다")
    fun findsPullRequestOpenedMeanwhile() {
        insert("tsk_1", 1, "PUSHED")
        var opened: String? = null
        pullRequests.find = { opened }
        pullRequests.open = {
            opened = FakePullRequests.PR_URL
            throw PullRequestRejectedException("A pull request already exists for octo:ade/task-tsk_1.")
        }

        openPendingPullRequests.execute()

        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
    }

    private fun insert(id: String, issue: Int, status: String) {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values " +
                "(?, 'octo/sample', ?, 'develop', ?, utc_timestamp(6), utc_timestamp(6))",
        ).params(id, issue, status).update()
        if (status != "PUSHED") return
        jdbcClient.sql(
            "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at, final_response) " +
                "values (?, ?, 1, 'SUCCEEDED', 'a', 'CLAUDE_CLI', 'm', 'r', 'API_KEY', utc_timestamp(6), ?)",
        ).params("att_$id", id, "고쳤다 $id").update()
        jdbcClient.sql("insert into task_attempt_check (attempt_id, check_order, directory, command) values (?, 0, 'auth', './gradlew unitTest')").param("att_$id").update()
    }

    private fun task(id: String): String = jdbcClient
        .sql("select concat_ws('|', status, ifnull(failure_reason, '-'), ifnull(pr_url, '-')) from task where id = ?")
        .param(id).query(String::class.java).single()
}
