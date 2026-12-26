package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakePullRequestComments
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.IssueAuthor
import com.ade.domain.PostedComment
import com.ade.domain.Remark
import com.ade.domain.Submission
import com.ade.domain.TargetRepository
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskOrder
import com.ade.domain.TaskSubmitter
import com.ade.testRuntime
import com.ade.testAgent
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 이슈에 댓글로 맡기는 흐름. agent와 GitHub는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class SubmitIssueRequestsTest(
    @param:Autowired private val submitIssueRequests: SubmitIssueRequests,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val submitTask: SubmitTask,
    @param:Autowired private val taskSubmitter: TaskSubmitter,
    @param:Autowired private val cancelTask: CancelTask,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val comments: FakePullRequestComments,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    // 서버가 저장소를 처음 본 때.
    private val startedAt: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(3600)

    @BeforeEach
    fun watch() {
        listOf("task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "issue_watch", "reply", "pull_request", "task_fix", "task")
            .forEach { jdbcClient.sql("delete from $it").update() }
        agentRunner.reset()
        workspaceManager.reset()
        pullRequests.reset()
        comments.reset()
        registerAgent.execute(testAgent(resource = "claude-main"))
        submitIssueRequests.execute()
        // 이 컴퓨터의 시계가 아니라 GitHub의 시계로 적는다.
        assertEquals("2026-01-02 03:04:05", rows("select date_format(started_at, '%Y-%m-%d %H:%i:%s') from issue_watch").single())
        jdbcClient.sql("update issue_watch set started_at = :at, read_until = :at").param("at", startedAt.toString().removeSuffix("Z")).update()
    }

    @Test
    @DisplayName("이슈에 댓글로 맡기면 작업을 하나 만들고 답한다. 같은 댓글을 다시 읽어도 두 번 하지 않고, PR을 열면 그 주소로 답한다")
    fun submitsOnce() {
        post(12, "/ade 이름을 줄인다", minute = 1)

        repeat(3) { submitIssueRequests.execute() }
        assertEquals(listOf("12|-|이름을 줄인다|kotlin-backend|QUEUED"), tasks())
        runNextTask.execute()
        repeat(2) { sendReplies.execute() }

        assertEquals(2, comments.written.size, comments.written.toString())
        assertTrue("맡았다" in comments.written[0], comments.written[0])
        assertTrue(FakePullRequests.PR_URL in comments.written[1], comments.written[1])
    }

    @Test
    @DisplayName("처음 보기 전에 쓴 댓글, 권한이 없는 사람의 댓글, PR의 댓글, /ade로 시작하지 않는 댓글에는 움직이지 않는다")
    fun ignoresOthers() {
        post(1, "/ade", minute = -1, updated = 5)
        post(2, "/ade", minute = 1, association = "NONE")
        post(3, "/ade", minute = 1, isPullRequest = true)
        post(4, "`/ade`라고 쓰면 된다", minute = 1)
        post(5, "/adeline", minute = 1)

        submitIssueRequests.execute()

        assertEquals(emptyList<String>(), tasks())
        assertEquals(emptyList<String>(), rows("select body from reply"))
    }

    @Test
    @DisplayName("읽은 곳부터 이어서 읽는다. 접수하지 못한 댓글이 있으면 다음에 다시 읽고, 나머지는 접수한다")
    fun continuesFromLastRead() {
        post(1, "/ade 가", minute = 1)
        post(2, "/ade 나", minute = 2)
        // 첫 댓글만 접수하지 못하게 한다.
        jdbcClient.sql("alter table task add constraint ck_test check (issue_number <> 1)").update()
        try {
            submitIssueRequests.execute()
        } finally {
            jdbcClient.sql("alter table task drop check ck_test").update()
        }
        assertEquals(listOf("2|-|나|kotlin-backend|QUEUED"), tasks())
        submitIssueRequests.execute()
        assertEquals(listOf("1|-|가|kotlin-backend|QUEUED", "2|-|나|kotlin-backend|QUEUED"), tasks())
        submitIssueRequests.execute()

        // 1분을 겹쳐 읽는다.
        assertEquals(listOf(-1L, -1L, 1L), comments.asked.takeLast(3).map { Duration.between(startedAt, it).toMinutes() })
    }

    @Test
    @DisplayName("같은 이슈를 다른 지시로 맡은 작업이 진행 중이거나 지시가 너무 길면 맡지 않고 이유를 답한다. 같은 지시면 그 작업이 맡는다")
    fun refuses() {
        submitTask.execute("octo/sample", 1, null, "가", null, null)
        post(1, "/ade 나", minute = 1)
        post(1, "/ade 가", minute = 2)
        post(2, "/ade ${"가".repeat(4001)}", minute = 3)

        repeat(2) { submitIssueRequests.execute() }
        sendReplies.execute()

        assertEquals(listOf("1|-|가|kotlin-backend|QUEUED"), tasks())
        assertEquals(3, comments.written.size)
        listOf("다른 지시로 맡은 작업이 진행 중", "맡았다", "4000자까지").forEachIndexed { index, text -> assertTrue(text in comments.written[index], comments.written[index]) }
    }

    @Test
    @DisplayName("연 PR을 고치는 중이면 맡지 않고 그렇게 답한다. 고치기가 끝난 뒤에 쓰면 새 작업이다")
    fun refusesDuringFix() {
        post(1, "/ade", minute = 1)
        submitIssueRequests.execute()
        runNextTask.execute()
        jdbcClient.sql("update task set status = 'QUEUED', fix_number = 1").update()
        post(1, "/ade", minute = 2)
        submitIssueRequests.execute()
        jdbcClient.sql("update task set status = 'PR_OPENED'").update()
        post(1, "/ade", minute = 3)
        repeat(2) { submitIssueRequests.execute() }

        sendReplies.execute()

        assertEquals(listOf("PR_OPENED", "QUEUED"), rows("select status from task order by created_at"))
        assertEquals(4, comments.written.size, comments.written.toString())
        assertTrue("고치는 중이다" in comments.written[2], comments.written[2])
        assertTrue("맡았다" in comments.written[3], comments.written[3])
    }

    @Test
    @DisplayName("진행 중인 작업에 이으려는 순간에 그 작업이 끝나면 새 작업을 만든다")
    fun submitsAgainWhenActiveEnds() {
        val order = TaskOrder(TargetRepository("octo/sample", "develop", testRuntime("none"), checks = emptyList()), 1, scope = null, instruction = null, "kotlin-backend", after = null)
        val first: Task = taskSubmitter.submit(order).task
        var calls = 0

        val again: Submission = taskSubmitter.submit(order, before = {
            // 두 번째는 앞의 작업을 읽은 뒤다. 다른 트랜잭션이 그 작업을 끝낸다.
            if (++calls == 2) Thread.ofVirtual().start { jdbcClient.sql("update task set status = 'NO_CHANGES'").update() }.join()
        })

        assertEquals("true 3", "${again.created} $calls")
        assertEquals(listOf("${first.id.value} NO_CHANGES", "${again.task.id.value} QUEUED"), rows("select concat(id, ' ', status) from task order by created_at"))
    }

    @Test
    @DisplayName("실패, 바꿀 것이 없음, 취소를 이유와 함께 답한다. API로 맡긴 작업에는 답하지 않는다")
    fun reportsEnds() {
        fun run(result: AgentResult) {
            agentRunner.behavior = { result }
            runNextTask.execute()
        }
        post(1, "/ade", minute = 1)
        submitIssueRequests.execute()
        run(AgentResult(AgentOutcome.FAILED, failureReason = "모델이 없다"))
        retryTask.execute(TaskId(rows("select id from task").single()))
        workspaceManager.push = { false }
        run(AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "이미 되어 있다"))
        post(2, "/ade", minute = 2)
        submitIssueRequests.execute()
        cancelTask.execute(TaskId(rows("select id from task where issue_number = 2").single()))
        submitTask.execute("octo/sample", 3, null, null, null, null)
        run(AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "이미 되어 있다"))

        sendReplies.execute()
        assertEquals(5, comments.written.size, comments.written.toString())
        listOf("맡았다", "모델이 없다", "이미 되어 있다", "맡았다", "취소했다").forEachIndexed { index, text -> assertTrue(text in comments.written[index], comments.written[index]) }
    }

    // minute은 서버가 처음 본 뒤로 지난 시간이다.
    private fun post(issue: Int, body: String, minute: Long, updated: Long = minute, association: String = "OWNER", isPullRequest: Boolean = false) {
        val remark = Remark("url-${comments.posted.size}", IssueAuthor("octo", association), body, startedAt.plusSeconds(minute * 60))
        comments.posted += PostedComment(issue, isPullRequest, remark, startedAt.plusSeconds(updated * 60))
    }

    private fun tasks(): List<String> = rows("select concat_ws('|', issue_number, if(scope = '', '-', scope), ifnull(instruction, '-'), agent_name, status) from task order by issue_number")

    private fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()
}
