package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeCiRuns
import com.ade.FakePullRequestComments
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.CiStatus
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.IssueAuthor
import com.ade.domain.PostedComment
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.Remark
import com.ade.domain.TaskId
import com.ade.testAgent
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.junit.jupiter.api.AfterEach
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

// DB를 백업에서 되살린 뒤 처음 켜는 흐름. 백업한 뒤의 일은 DB에 없고 GitHub에만 있다. agent와 GitHub는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class RestoreBackupTest(
    @param:Autowired private val recoverInterruptedTasks: RecoverInterruptedTasks,
    @param:Autowired private val confirmRestoredTasks: ConfirmRestoredTasks,
    @param:Autowired private val submitIssueRequests: SubmitIssueRequests,
    @param:Autowired private val trackPullRequests: TrackPullRequests,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val comments: FakePullRequestComments,
    @param:Autowired private val ciRuns: FakeCiRuns,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val restoredAt: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(60)

    @BeforeEach
    fun start() {
        clean()
        agentRunner.reset()
        workspaceManager.reset()
        pullRequests.reset()
        comments.reset()
        ciRuns.reset()
        registerAgent.execute(testAgent(resource = "claude-main"))
    }

    // 되살린 기록이 남으면 같은 DB를 쓰는 다른 테스트의 댓글이 모두 되살리기 전의 것이 된다.
    @AfterEach
    fun clean() {
        listOf(
            "inquiry", "restored_task", "restoration", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "issue_watch",
            "reply", "pull_request", "task_fix", "task_prior", "task", "analysis",
        ).forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("기다리거나 실행 중이던 작업은 다시 실행하지 않는다. 그사이 연 PR이 있으면 그 PR을 잇고, 없으면 FAILED로 끝낸다. 남은 작업 공간은 쓰지 않는다")
    fun doesNotRunAgain() {
        insert("tsk_opened", 1, "QUEUED")
        insert("tsk_lost", 2, "QUEUED")
        insert("tsk_running", 3, "RUNNING")
        // 백업할 때 agent가 끝나 검증하던 작업이다. 작업 공간에는 그 뒤에 다른 시도가 고치다 만 파일이 있을 수 있다.
        insert("tsk_checking", 4, "RUNNING", attempt = "SUCCEEDED")
        workspaceManager.remaining += "tsk_checking"
        // 이번까지 세 번 끊겼어도 PR부터 찾는다.
        insert("tsk_interrupted", 5, "RUNNING")
        (1..3).forEach { insertAttempt("tsk_interrupted", it, if (it < 3) "INTERRUPTED" else "RUNNING") }
        insertAnalysis()
        pullRequests.find = { if (it.id.value in setOf("tsk_opened", "tsk_running", "tsk_interrupted")) "https://github.com/octo/sample/pull/${it.issueNumber}" else null }
        restore()

        recoverInterruptedTasks.execute()
        // GitHub에서 확인하기 전에는 꺼내지 않는다.
        assertFalse(runNextTask.execute())
        assertTrue(checkNotNull(getTask.execute(TaskId("tsk_opened")).wait).isRestored)
        confirmRestoredTasks.execute()
        assertFalse(runNextTask.execute())

        assertEquals(listOf("tsk_checking FAILED -", "tsk_interrupted PR_OPENED 5", "tsk_lost FAILED -", "tsk_opened PR_OPENED 1", "tsk_running PR_OPENED 3"), states())
        assertEquals(emptyList<String>(), agentRunner.ran)
        assertEquals(emptySet<String>(), workspaceManager.remaining)
        assertEquals("FAILED", jdbcClient.sql("select status from analysis").query(String::class.java).single())

        // 사람이 다시 맡기면 새 시도로 처음부터 한다.
        retryTask.execute(TaskId("tsk_checking"))
        runNextTask.execute()
        assertEquals(listOf("tsk_checking"), agentRunner.ran)
        // 다시 켜도 되풀이하지 않는다.
        insert("tsk_new", 6, "QUEUED")
        recoverInterruptedTasks.execute()
        runNextTask.execute()
        assertEquals(listOf("tsk_checking", "tsk_new"), agentRunner.ran)
    }

    @Test
    @DisplayName("사람의 답을 기다리던 작업은 백업한 뒤에 이미 답해 이어 갔을 수 있다. 질문을 거두고 FAILED로 끝낸다")
    fun doesNotAskAgain() {
        insert("tsk_1", 1, "ASKED")
        jdbcClient.sql("insert into inquiry (subject_kind, subject_id, repo, issue_number, question, options, status, asked_at) values ('TASK', 'tsk_1', 'octo/sample', 1, '무엇', '[]', 'OPEN', now(6))").update()
        restore()

        recoverInterruptedTasks.execute()

        assertEquals(listOf("tsk_1 FAILED -"), states())
        assertEquals("WITHDRAWN", jdbcClient.sql("select status from inquiry").query(String::class.java).single())
        assertFalse(runNextTask.execute())
    }

    @Test
    @DisplayName("GitHub에 닿지 않으면 확인할 때까지 기다리고, 그사이 취소한 작업은 취소한 대로 둔다")
    fun waitsForGitHub() {
        insert("tsk_1", 1, "QUEUED")
        insert("tsk_2", 2, "QUEUED")
        restore()
        recoverInterruptedTasks.execute()
        pullRequests.find = { throw GitHubUnavailableException("닿지 않는다") }
        jdbcClient.sql("update task set status = 'CANCELED' where id = 'tsk_2'").update()

        confirmRestoredTasks.execute()
        assertFalse(runNextTask.execute())
        assertEquals(listOf("tsk_1 QUEUED -", "tsk_2 CANCELED -"), states())

        pullRequests.find = { FakePullRequests.PR_URL }
        confirmRestoredTasks.execute()
        assertEquals(listOf("tsk_1 PR_OPENED 1", "tsk_2 CANCELED -"), states())
    }

    @Test
    @DisplayName("Goal을 나누는 작업은 같은 이름의 branch로 연 PR이 있어도 잇지 않고 FAILED로 끝낸다")
    fun doesNotLinkPullRequestToPlan() {
        insert("tsk_1", 1, "QUEUED")
        jdbcClient.sql("update task set kind = 'PLAN'").update()
        restore()
        recoverInterruptedTasks.execute()
        pullRequests.find = { FakePullRequests.PR_URL }

        confirmRestoredTasks.execute()

        assertEquals(listOf("tsk_1 FAILED -"), states())
    }

    @Test
    @DisplayName("저장소가 없어졌거나 token에 권한이 없어 확인할 수 없으면, 기다리지 않고 이유를 적어 FAILED로 끝낸다")
    fun givesUpChecking() {
        insert("tsk_1", 1, "QUEUED")
        restore()
        recoverInterruptedTasks.execute()
        pullRequests.find = { error("권한이 없다") }

        confirmRestoredTasks.execute()

        assertEquals(listOf("tsk_1 FAILED -"), states())
        assertTrue("권한이 없다" in checkNotNull(getTask.execute(TaskId("tsk_1")).history.task.failureReason))
    }

    @Test
    @DisplayName("이슈의 댓글로 맡긴 일은 이미 답했을 수 있어, 실패했다고 하지 않고 위의 답이 맞다고 답한다")
    fun doesNotContradictEarlierReply() {
        insert("tsk_1", 1, "QUEUED")
        insertAnalysis()
        listOf("task_id" to "tsk_1", "analysis_id" to "ana_1").forEach { (column, id) ->
            jdbcClient.sql("insert into issue_request (comment_url, $column, created_at) values (?, ?, utc_timestamp(6))").params("url_$id", id).update()
        }
        restore()

        recoverInterruptedTasks.execute()
        confirmRestoredTasks.execute()
        sendReplies.execute()

        assertEquals(2, comments.written.size)
        assertTrue(comments.written.all { "위에 결과를 답한 것이 있으면 그대로 맞다" in it && "끝내지 못했다" !in it }, "${comments.written}")
    }

    @Test
    @DisplayName("CI 실패를 고치려고 기다리던 PR은, commit이 그대로고 CI가 아직 실패해 있으면 다시 고친다")
    fun fixesCiAgain() {
        insert("tsk_1", 1, "QUEUED")
        runNextTask.execute()
        pullRequests.read = { PullRequestSnapshot(PullRequestState.OPEN, "c1", FakePullRequests.OPENED_AT, endedAt = null, updatedAt = Instant.now()) }
        ciRuns.status = { CiStatus.FAILED }
        trackPullRequests.execute()
        assertEquals(listOf("tsk_1 QUEUED 1"), states())
        restore()

        recoverInterruptedTasks.execute()
        assertEquals(listOf("tsk_1 PR_OPENED 1"), states())
        trackPullRequests.execute()

        assertEquals(listOf("tsk_1 QUEUED 1"), states())
        assertEquals(listOf("DROPPED", "-"), jdbcClient.sql("select ifnull(result, '-') from task_fix order by fix_number").query(String::class.java).list())
    }

    @Test
    @DisplayName("백업에는 실패로 있지만 그 뒤에 다시 맡겨 PR을 연 작업은, 또 맡겨도 agent를 실행하지 않고 그 PR을 잇는다")
    fun linksInsteadOfOverwriting() {
        insert("tsk_1", 1, "FAILED")
        restore()
        recoverInterruptedTasks.execute()
        pullRequests.find = { FakePullRequests.PR_URL }

        retryTask.execute(TaskId("tsk_1"))
        runNextTask.execute()

        assertEquals(listOf("tsk_1 PR_OPENED 1"), states())
        assertEquals(emptyList<String>(), agentRunner.ran)
        assertEquals(emptyList<String>(), pullRequests.bodies)
    }

    @Test
    @DisplayName("되살리기 전에 이슈에 쓴 댓글로는 시작하지 않고 한 번만 그렇게 답한다. 그 뒤에 쓴 댓글은 맡는다")
    fun doesNotSubmitAgain() {
        jdbcClient.sql("insert into issue_watch (repo, started_at, read_until) values ('octo/sample', :at, :at)").param("at", "2026-01-01T00:00:00").update()
        restore()
        post(1, "/ade", -10)
        post(2, "/ade 분석", 0)
        post(3, "/ade", 1)

        repeat(2) {
            submitIssueRequests.execute()
            sendReplies.execute()
        }

        assertEquals(listOf("3"), jdbcClient.sql("select issue_number from task").query(String::class.java).list())
        assertEquals(listOf(true, true, false), comments.written.map { "알 수 없다" in it }, "${comments.written}")
    }

    @Test
    @DisplayName("PR을 고치려고 기다리던 것은 그만둔다. 되살리기 전에 PR에 시킨 것은 하지 않고, 서버의 답이 없는 것만 한 번 알린다. 그 뒤에 시킨 것은 한다")
    fun doesNotFixAgain() {
        insert("tsk_1", 1, "QUEUED")
        runNextTask.execute()
        pullRequests.read = { PullRequestSnapshot(PullRequestState.OPEN, "c1", FakePullRequests.OPENED_AT, endedAt = null, updatedAt = Instant.now()) }
        write("answered", "/ade 이름을 줄인다", -50)
        write("answer", "<!-- ade:cmt_1 -->\n[댓글](answered)로 시킨 것을 고쳐서 commit을 하나 더했다.", -40)
        write("asked", "/ade 테스트를 더한다", -30)
        // 백업에는 이것을 고치려고 기다리는 것으로 있다.
        trackPullRequests.execute()
        assertEquals(listOf("tsk_1 QUEUED 1"), states())
        agentRunner.ran.clear()
        restore()

        recoverInterruptedTasks.execute()
        assertEquals(listOf("tsk_1 PR_OPENED 1"), states())
        repeat(2) {
            trackPullRequests.execute()
            sendReplies.execute()
        }
        assertFalse(runNextTask.execute())
        val notice: String = comments.written.single()
        assertTrue("- asked" in notice && "answered" !in notice, notice)

        write("new", "/ade 주석을 고친다", 10)
        trackPullRequests.execute()
        var prompt = ""
        agentRunner.behavior = {
            prompt = it.prompt
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "고쳤다")
        }
        runNextTask.execute()
        // 답한 것은 끝난 대화로, 답이 없는 것은 새 글로 넘긴다.
        val fresh: String = prompt.substringAfter("## 새 글")
        assertTrue("테스트를 더한다" in fresh && "주석을 고친다" in fresh && "이름을 줄인다" !in fresh, prompt)
        assertEquals(1, agentRunner.ran.size)
    }

    private fun restore() {
        jdbcClient.sql("insert into restoration (restored_at) values (?)").param(restoredAt.toString().removeSuffix("Z")).update()
    }

    private fun post(issue: Int, body: String, second: Long) {
        val at: Instant = restoredAt.plusSeconds(second)
        comments.posted += PostedComment(issue, isPullRequest = false, Remark("https://github.com/octo/sample/issues/$issue#1", IssueAuthor("octo", "OWNER"), body, at), at)
    }

    private fun write(url: String, body: String, second: Long) {
        comments.remarks += Remark(url, IssueAuthor("octo", "OWNER"), body, restoredAt.plusSeconds(second))
    }

    private fun insert(id: String, issue: Int, status: String, attempt: String? = null) {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values " +
                "(?, 'octo/sample', ?, 'develop', ?, utc_timestamp(6), utc_timestamp(6))",
        ).params(id, issue, status).update()
        if (attempt != null) insertAttempt(id, 1, attempt)
    }

    private fun insertAttempt(id: String, number: Int, status: String) {
        jdbcClient.sql(
            "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at, final_response) " +
                "values (?, ?, ?, ?, 'a', 'CLAUDE_CLI', 'm', 'r', 'API_KEY', utc_timestamp(6), '고쳤다')",
        ).params("att_${id}_$number", id, number, status).update()
    }

    private fun insertAnalysis() {
        jdbcClient.sql("insert into analysis (id, repo, issue_number, agent_name, status, created_at) values ('ana_1', 'octo/sample', 9, 'kotlin-backend', 'QUEUED', utc_timestamp(6))").update()
    }

    // 작업의 상태와 연 PR의 번호.
    private fun states(): List<String> = jdbcClient
        .sql("select concat_ws(' ', t.id, t.status, ifnull(p.pr_number, '-')) from task t left join pull_request p on p.task_id = t.id order by t.id").query(String::class.java).list().filterNotNull()
}
