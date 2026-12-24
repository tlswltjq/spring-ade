package com.ade.application

import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// push한 뒤 PR의 주소를 저장하지 못한 작업을 끝내는 흐름. GitHub는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class SettlePushedTasksTest(
    @param:Autowired private val settlePushedTasks: SettlePushedTasks,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    @BeforeEach
    fun clean() {
        listOf("task_attempt_usage", "task_attempt_quota", "task_attempt", "task").forEach { jdbcClient.sql("delete from $it").update() }
        pullRequests.reset()
    }

    @Test
    @DisplayName("PR이 있으면 PR_OPENED, 없으면 FAILED다. GitHub에 닿지 않으면 그대로 두고 나머지를 계속한다")
    fun settlesByPullRequest() {
        listOf("unreachable", "found", "missing").forEachIndexed { index, id -> insert(id, index + 1, "PUSHED", minutesAgo = 6) }
        insert("running", 4, "RUNNING", minutesAgo = 6)
        pullRequests.find = {
            when (it.id.value) {
                "unreachable" -> throw IllegalStateException("GitHub")
                "found" -> FakePullRequests.PR_URL
                else -> null
            }
        }

        settlePushedTasks.execute()

        assertEquals("PUSHED|-|-", task("unreachable"))
        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("found"))
        assertEquals("FAILED|PR을 열지 못했습니다. 변경은 branch ade/task-missing에 push되어 있습니다.|-", task("missing"))
        assertEquals("RUNNING|-|-", task("running"))
    }

    @Test
    @DisplayName("PR은 열렸는데 응답을 받지 못했으면, 다시 열지 않고 그 PR을 찾아 쓴다. push한 직후에는 PR이 없어도 기다린다")
    fun findsPullRequestOpenedWithoutResponse() {
        insert("tsk_1", 1, "QUEUED", minutesAgo = 6)
        pullRequests.open = { throw IllegalStateException("응답을 받지 못했다") }
        runNextTask.execute()
        assertEquals("PUSHED|-|-", task("tsk_1"))

        settlePushedTasks.execute()
        assertEquals("PUSHED|-|-", task("tsk_1"))

        pullRequests.find = { FakePullRequests.PR_URL }
        settlePushedTasks.execute()
        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
        assertEquals(1, pullRequests.bodies.size)
    }

    @Test
    @DisplayName("작업의 branch에 PR이 이미 있으면 새로 열지 않는다")
    fun reusesExistingPullRequest() {
        insert("tsk_1", 1, "QUEUED", minutesAgo = 0)
        pullRequests.find = { FakePullRequests.PR_URL }

        runNextTask.execute()

        assertEquals("PR_OPENED|-|${FakePullRequests.PR_URL}", task("tsk_1"))
        assertEquals(0, pullRequests.bodies.size)
    }

    private fun insert(id: String, issue: Int, status: String, minutesAgo: Int) {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values " +
                "(?, 'octo/sample', ?, 'develop', ?, utc_timestamp(6) - interval ? minute, utc_timestamp(6) - interval ? minute)",
        ).params(id, issue, status, minutesAgo, minutesAgo).update()
    }

    private fun task(id: String): String = jdbcClient
        .sql("select concat_ws('|', status, ifnull(failure_reason, '-'), ifnull(pr_url, '-')) from task where id = ?")
        .param(id).query(String::class.java).single()
}
