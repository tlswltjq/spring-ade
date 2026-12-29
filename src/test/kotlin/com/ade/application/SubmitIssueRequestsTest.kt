package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakePullRequestComments
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.IssueAuthor
import com.ade.domain.Mergeability
import com.ade.domain.PostedComment
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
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
        listOf("task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "issue_watch", "reply", "analysis_proposal", "analysis", "pull_request", "task_fix", "task_prior", "task")
            .forEach { jdbcClient.sql("delete from $it").update() }
        agentRunner.reset()
        workspaceManager.reset()
        pullRequests.reset()
        comments.reset()
        registerAgent.execute(testAgent())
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
        assertTrue("작업을 접수했습니다" in comments.written[0], comments.written[0])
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
        submitTask.execute("octo/sample", 1, null, "가", null, emptyList())
        post(1, "/ade 나", minute = 1)
        post(1, "/ade 가", minute = 2)
        post(2, "/ade ${"가".repeat(4001)}", minute = 3)

        repeat(2) { submitIssueRequests.execute() }
        sendReplies.execute()

        assertEquals(listOf("1|-|가|kotlin-backend|QUEUED"), tasks())
        assertEquals(3, comments.written.size)
        listOf("다른 지시로 접수한 작업이 진행 중", "작업을 접수했습니다", "4000자까지").forEachIndexed { index, text -> assertTrue(text in comments.written[index], comments.written[index]) }
    }

    @Test
    @DisplayName("연 PR을 고치는 중이면 맡지 않고 그렇게 답한다. 고치기가 끝난 뒤에 따로 시키면 새 작업이다")
    fun refusesDuringFix() {
        post(1, "/ade", minute = 1)
        submitIssueRequests.execute()
        runNextTask.execute()
        jdbcClient.sql("update task set status = 'QUEUED', fix_number = 1").update()
        post(1, "/ade", minute = 2)
        submitIssueRequests.execute()
        jdbcClient.sql("update task set status = 'PR_OPENED'").update()
        post(1, "/ade 별도 작업", minute = 3)
        repeat(2) { submitIssueRequests.execute() }

        sendReplies.execute()

        assertEquals(listOf("PR_OPENED", "QUEUED"), rows("select status from task order by created_at"))
        assertEquals(4, comments.written.size, comments.written.toString())
        assertTrue("수정하고 있습니다" in comments.written[2], comments.written[2])
        assertTrue("작업을 접수했습니다" in comments.written[3], comments.written[3])
    }

    @Test
    @DisplayName("열린 PR이 있는 이슈에 다시 쓰면 맡지 않고, 그 PR에 쓰거나 따로 맡기는 법을 알린다. 첫 줄이 '/ade 별도 작업'이면 맡고 그 말은 지시에 넣지 않는다")
    fun refusesOverlap() {
        post(1, "/ade", minute = 1)
        submitIssueRequests.execute()
        runNextTask.execute()
        val number: String = rows("select pr_number from pull_request").single()
        post(1, "/ade 문구도 바꾼다", minute = 2)
        repeat(2) { submitIssueRequests.execute() }
        assertEquals(listOf("1 PR_OPENED"), statuses())
        val refusal: String = replies("접수하지 못했습니다").single()
        listOf("열린 PR #$number", "PR에 `/ade`로 시작하는 댓글", "`/ade 별도 작업`").forEach { assertTrue(it in refusal, refusal) }

        post(1, "/ade 별도 작업\r\n문구도 바꾼다", minute = 3)
        submitIssueRequests.execute()
        assertEquals("문구도 바꾼다", rows("select instruction from task where status = 'QUEUED'").single())
        assertEquals(2, replies("작업을 접수했습니다").size)
    }

    @Test
    @DisplayName("PR을 병합하거나 닫고 서버가 알기 전에 쓴 댓글이면 GitHub에서 다시 읽고 맡는다. 닿지 않으면 거절하지 않고 나중에 다시 본다")
    fun rechecksPullRequest() {
        pullRequests.open = { "https://github.com/octo/sample/pull/${it.issueNumber}" }
        listOf(1, 2).forEach { post(it, "/ade", minute = 1) }
        submitIssueRequests.execute()
        repeat(2) { runNextTask.execute() }
        pullRequests.read = { throw GitHubUnavailableException("test") }
        listOf(1, 2).forEach { post(it, "/ade 남은 것도 한다", minute = 2) }
        submitIssueRequests.execute()
        assertEquals(emptyList<String>(), replies("접수하지 못했습니다"))

        pullRequests.read = {
            val state: PullRequestState = if (it == 1) PullRequestState.MERGED else PullRequestState.CLOSED
            PullRequestSnapshot(state, "c1", startedAt, endedAt = startedAt, updatedAt = startedAt, conflicted = false, baseBranch = "main", mergeability = Mergeability.READY)
        }
        repeat(2) { submitIssueRequests.execute() }
        assertEquals(listOf("1 PR_OPENED", "1 QUEUED", "2 PR_OPENED", "2 QUEUED"), statuses())
        assertEquals(listOf("CLOSED", "MERGED"), rows("select state from pull_request order by state"))
        assertEquals(emptyList<String>(), replies("접수하지 못했습니다"))
    }

    @Test
    @DisplayName("따로 맡긴 작업이 멈추면, 다른 일이 남아 있을 때는 그대로 하면 맡는 말로 다시 시키는 법을 알린다")
    fun tellsHowToAskAgain() {
        submitTask.execute("octo/sample", 1, "auth", null, null, emptyList())
        post(1, "/ade 별도 작업", minute = 1)
        post(2, "/ade", minute = 1)
        submitIssueRequests.execute()
        rows("select id from task where scope = ''").forEach { cancelTask.execute(TaskId(it)) }
        val canceled: List<String> = rows("select concat(issue_number, ' ', body) from reply order by issue_number").filter { "취소했습니다" in it }
        assertTrue("첫 줄에 `/ade 별도 작업`만 적은 댓글" in canceled[0] && canceled[1].endsWith("다시 요청하려면 `/ade`로 시작하는 댓글을 새로 작성해 주세요."), canceled.toString())

        post(1, "/ade 별도 작업", minute = 2)
        submitIssueRequests.execute()
        assertEquals(1, rows("select id from task where issue_number = 1 and scope = '' and status = 'QUEUED'").size)
    }

    @Test
    @DisplayName("병합된 PR은 막지 않는다. 범위를 나눠 진행 중인 작업, 도는 분석, 정하지 않은 제안은 막고 무엇인지 알린다")
    fun refusesOnlyUnfinished() {
        post(1, "/ade", minute = 1)
        submitIssueRequests.execute()
        runNextTask.execute()
        merge(1)
        post(1, "/ade 하나 더", minute = 2)
        submitIssueRequests.execute()
        assertEquals(listOf("1 PR_OPENED", "1 QUEUED"), statuses())
        assertEquals(emptyList<String>(), replies("접수하지 못했습니다"))

        val scoped: TaskId = submitTask.execute("octo/sample", 2, "auth", null, null, emptyList()).task.id
        analysis("ana_running", issue = 3, status = "RUNNING")
        analysis("ana_open", issue = 4, status = "SUCCEEDED", proposal = "auth")
        listOf(2, 3, 4).forEach { post(it, "/ade", minute = 3) }
        submitIssueRequests.execute()
        val refusals: List<String> = replies("접수하지 못했습니다")
        assertEquals(3, refusals.size, refusals.toString())
        listOf(scoped.value, "ana_running", "ana_open").forEachIndexed { index, id -> assertTrue(id in refusals[index], refusals[index]) }
        assertTrue("모두 수락하거나 제외하면" in refusals[2], refusals[2])
        assertEquals(listOf("1 PR_OPENED", "1 QUEUED", "2 QUEUED"), statuses())

        // 겹치는 그 작업 뒤에 시작하라고 시켰으면 이미 알고 시킨 것이다.
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at) values (?, 77, 'OPEN', 0, now(6))").param(scoped.value).update()
        jdbcClient.sql("update task set status = 'PR_OPENED' where id = ?").param(scoped.value).update()
        post(2, "/ade #77 뒤에", minute = 4)
        submitIssueRequests.execute()
        assertEquals(scoped.value, rows("select link.prior_id from task_prior link join task t on t.id = link.task_id where issue_number = 2 and scope = ''").single())
    }

    @Test
    @DisplayName("진행 중인 작업에 이으려는 순간에 그 작업이 끝나면 새 작업을 만든다")
    fun submitsAgainWhenActiveEnds() {
        val order = TaskOrder(TargetRepository("octo/sample", "develop", testRuntime("none"), checks = emptyList()), 1, scope = null, instruction = null, "kotlin-backend", after = emptyList())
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
        submitTask.execute("octo/sample", 3, null, null, null, emptyList())
        run(AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "이미 되어 있다"))

        sendReplies.execute()
        assertEquals(5, comments.written.size, comments.written.toString())
        listOf("작업을 접수했습니다", "모델이 없다", "이미 되어 있다", "작업을 접수했습니다", "취소했습니다").forEachIndexed { index, text -> assertTrue(text in comments.written[index], comments.written[index]) }
    }

    @Test
    @DisplayName("순서를 적으면 그 이슈의 작업이 연 PR이 병합된 뒤에 시작한다. 함께 적은 말은 지시가 되고, 무엇을 기다리는지 답한다")
    fun waitsForPrior() {
        post(12, "/ade", minute = 1)
        post(13, "/ade #12 뒤에 화면만 고친다", minute = 2)
        submitIssueRequests.execute()
        assertEquals(listOf("12|-|-|kotlin-backend|QUEUED", "13|-|화면만 고친다|kotlin-backend|QUEUED"), tasks())

        repeat(2) { runNextTask.execute() }
        assertEquals(listOf("12 PR_OPENED", "13 QUEUED"), statuses())
        // PR의 번호로 적어도 그 PR을 연 작업을 기다린다.
        post(14, "/ade\n#${rows("select pr_number from pull_request").single()} 뒤에", minute = 3)
        submitIssueRequests.execute()
        merge(12)
        post(15, "/ade #12 뒤에", minute = 4)
        submitIssueRequests.execute()
        repeat(4) { runNextTask.execute() }

        assertEquals(listOf("12 PR_OPENED", "13 PR_OPENED", "14 PR_OPENED", "15 PR_OPENED"), statuses())
        assertEquals(listOf("13 12", "14 12", "15 12"), priors())
        val replies: List<String> = replies("작업을 접수했습니다")
        assertTrue("먼저" !in replies[0] && "병합된 뒤에" !in replies[0], replies[0])
        assertTrue("#12의 PR이 병합되면 시작합니다. 완료되면" in replies[1], replies[1])
        assertTrue("#12의 PR이 병합되면 시작합니다. ${FakePullRequests.PR_URL} 완료되면" in replies[2], replies[2])
        assertTrue("선행 작업인 #12의 작업은 이미 완료됐습니다." in replies[3], replies[3])
    }

    @Test
    @DisplayName("기다릴 작업이 없거나, 여럿이거나, 같은 이슈의 작업이면 바로 시작하지 않고 어떻게 적을지 답한다")
    fun refusesUnclearPrior() {
        post(1, "/ade #99 뒤에", minute = 1)
        submitTask.execute("octo/sample", 2, "a", null, null, emptyList())
        submitTask.execute("octo/sample", 2, "b", null, null, emptyList())
        post(3, "/ade #2 뒤에", minute = 2)
        submitTask.execute("octo/sample", 4, null, null, null, emptyList())
        post(4, "/ade #4 뒤에", minute = 3)
        // 진행 중인 작업의 순서는 바꾸지 않는다.
        jdbcClient.sql("update task set status = 'NO_CHANGES' where scope = 'a'").update()
        post(4, "/ade #2 뒤에", minute = 4)
        submitIssueRequests.execute()
        val refusals: List<String> = replies("접수하지 못했습니다")
        assertEquals(3, refusals.size, refusals.toString())
        listOf("찾지 못했습니다", "이 이슈의 작업이라", "다른 순서로 접수한").forEachIndexed { index, text -> assertTrue(text in refusals[index], refusals[index]) }
        // b만 남아 하나로 정해졌다.
        assertEquals(listOf("3 2"), priors())

        jdbcClient.sql("update task set status = 'QUEUED' where scope = 'a'").update()
        post(5, "/ade #2 뒤에", minute = 5)
        submitIssueRequests.execute()
        assertEquals(1, replies("PR 번호를 적어").size)
        assertEquals(listOf("3 2"), priors())
    }

    @Test
    @DisplayName("앞의 작업이 멈춰 그 이슈에 다시 시키면, 기다리던 작업은 새 작업을 기다린다")
    fun followsNewTask() {
        post(1, "/ade", minute = 1)
        post(2, "/ade #1 뒤에", minute = 2)
        submitIssueRequests.execute()
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, failureReason = "모델이 없다") }
        runNextTask.execute()
        // 멈춘 작업 뒤에도 맡긴다.
        post(3, "/ade #1 뒤에", minute = 3)
        submitIssueRequests.execute()
        assertEquals(listOf("1 FAILED", "2 QUEUED", "3 QUEUED"), statuses())
        assertTrue("실패해 중단된 상태입니다" in replies("작업을 접수했습니다").last(), replies("작업을 접수했습니다").last())

        // 2가 1을 기다리고 있어 서로를 기다리게 된다.
        post(1, "/ade #2 뒤에", minute = 4)
        submitIssueRequests.execute()
        assertEquals(1, replies("서로를 기다리게 됩니다").size)
        assertEquals(listOf("1 FAILED", "2 QUEUED", "3 QUEUED"), statuses())

        agentRunner.reset()
        post(1, "/ade", minute = 5)
        submitIssueRequests.execute()
        assertTrue("#2, #3의 작업은 이제 이 작업이 끝나면 시작합니다" in replies("작업을 접수했습니다").last(), replies("작업을 접수했습니다").last())
        repeat(3) { runNextTask.execute() }
        assertEquals(listOf("1 FAILED", "1 PR_OPENED", "2 QUEUED", "3 QUEUED"), statuses())
        merge(1)
        repeat(3) { runNextTask.execute() }
        assertEquals(listOf("1 FAILED", "1 PR_OPENED", "2 PR_OPENED", "3 PR_OPENED"), statuses())
    }

    @Test
    @DisplayName("PR이 닫힌 뒤에 다시 시켜도 새 작업을 기다린다. PR이 열려 있으면 그대로 그 PR을 기다린다")
    fun followsOnlyStopped() {
        post(1, "/ade", minute = 1)
        post(2, "/ade #1 뒤에", minute = 2)
        submitIssueRequests.execute()
        runNextTask.execute()
        val first: String = rows("select link.prior_id from task_prior link join task t on t.id = link.task_id where issue_number = 2").single()

        post(1, "/ade 별도 작업\n하나 더", minute = 3)
        submitIssueRequests.execute()
        assertEquals(first, rows("select link.prior_id from task_prior link join task t on t.id = link.task_id where issue_number = 2").single())

        jdbcClient.sql("update task set status = 'CANCELED' where instruction = '하나 더'").update()
        jdbcClient.sql("update pull_request set state = 'CLOSED', ended_at = now(6)").update()
        post(1, "/ade 새로", minute = 4)
        submitIssueRequests.execute()
        assertEquals("새로", rows("select p.instruction from task t join task_prior link on link.task_id = t.id join task p on p.id = link.prior_id where t.issue_number = 2").single())
    }

    @Test
    @DisplayName("앞의 이슈를 아직 접수하지 못했으면 거절하지 않고 함께 미룬다")
    fun postponesWithPrior() {
        post(1, "/ade", minute = 1)
        post(2, "/ade #1 뒤에", minute = 2)
        jdbcClient.sql("alter table task add constraint ck_test check (issue_number <> 1)").update()
        try {
            submitIssueRequests.execute()
        } finally {
            jdbcClient.sql("alter table task drop check ck_test").update()
        }
        assertEquals(emptyList<String>(), tasks())
        submitIssueRequests.execute()
        assertEquals(listOf("2 1"), priors())
        assertEquals(emptyList<String>(), replies("접수하지 못했습니다"))
    }

    @Test
    @DisplayName("멈춘 작업을 나눠서 다시 맡겨 끝냈으면 그 멈춘 작업은 기다리지 않는다. 나눈 것 가운데 하나가 멈춰 있으면 그것을 기다린다")
    fun ignoresReplacedPrior() {
        submitTask.execute("octo/sample", 1, null, null, null, emptyList())
        jdbcClient.sql("update task set status = 'CANCELED'").update()
        listOf("a", "b").forEach { submitTask.execute("octo/sample", 1, it, null, null, emptyList()) }
        jdbcClient.sql("update task set status = 'NO_CHANGES' where scope <> ''").update()
        post(2, "/ade #1 뒤에", minute = 1)
        submitIssueRequests.execute()
        assertTrue("이미 완료됐습니다" in replies("작업을 접수했습니다").single(), replies("작업을 접수했습니다").single())

        jdbcClient.sql("update task set status = 'FAILED' where scope = 'a'").update()
        post(3, "/ade #1 뒤에", minute = 2)
        submitIssueRequests.execute()
        assertEquals("a", rows("select p.scope from task t join task_prior link on link.task_id = t.id join task p on p.id = link.prior_id where t.issue_number = 3").single())

        // 그 뒤에 전체를 맡긴 것도 멈췄고 b만 다시 끝냈다. a는 아직 남아 있다.
        val whole: TaskId = submitTask.execute("octo/sample", 1, null, null, null, emptyList()).task.id
        cancelTask.execute(whole)
        submitTask.execute("octo/sample", 1, "b", null, null, emptyList())
        jdbcClient.sql("update task set status = 'NO_CHANGES', updated_at = now(6) where issue_number = 1 and status = 'QUEUED'").update()
        post(4, "/ade #1 뒤에", minute = 3)
        submitIssueRequests.execute()
        assertEquals("a", rows("select p.scope from task t join task_prior link on link.task_id = t.id join task p on p.id = link.prior_id where t.issue_number = 4").single())
    }

    @Test
    @DisplayName("새로 맡긴 작업도 멈춰 옛 작업을 다시 맡기면 기다리던 작업도 옛 작업으로 돌아온다. 기다리다 취소한 작업도 함께 바뀐다")
    fun followsRetriedTask() {
        val first: TaskId = submitTask.execute("octo/sample", 1, null, null, null, emptyList()).task.id
        val waiting: TaskId = submitTask.execute("octo/sample", 2, null, null, null, listOf(first)).task.id
        cancelTask.execute(waiting)
        jdbcClient.sql("update task set status = 'FAILED' where id = ?").param(first.value).update()
        post(1, "/ade", minute = 1)
        submitIssueRequests.execute()
        val second: String = rows("select id from task where issue_number = 1 and status = 'QUEUED'").single()
        assertEquals(second, rows("select link.prior_id from task_prior link join task t on t.id = link.task_id where issue_number = 2").single())
        assertTrue("이제 이 작업이 끝나면 시작합니다" !in replies("작업을 접수했습니다").single())
        retryTask.execute(waiting)
        // 처음에 적은 순서로 다시 요청해도 같은 작업이다.
        assertEquals("false ${waiting.value}", submitTask.execute("octo/sample", 2, null, null, null, listOf(first)).let { "${it.created} ${it.task.id.value}" })

        jdbcClient.sql("update task set status = 'FAILED' where id = ?").param(second).update()
        retryTask.execute(first)
        assertEquals(first.value, rows("select link.prior_id from task_prior link join task t on t.id = link.task_id where issue_number = 2").single())
        // 나중에 만든 것이 멈춰 있어도 다시 맡긴 옛 작업을 기다린다. 끝난 뒤에도 같다.
        post(3, "/ade #1 뒤에", minute = 2)
        submitIssueRequests.execute()
        jdbcClient.sql("update task set status = 'NO_CHANGES', updated_at = now(6) where id = ?").param(first.value).update()
        post(4, "/ade #1 뒤에", minute = 3)
        submitIssueRequests.execute()
        assertEquals(listOf(first.value, first.value), rows("select link.prior_id from task_prior link join task t on t.id = link.task_id where issue_number in (3, 4)"))
    }

    @Test
    @DisplayName("순서를 읽지 못했거나 번호가 너무 많으면 바로 시작하지 않고 쓰는 법을 답한다. 지시에 나온 번호면 그대로 맡는다")
    fun refusesUnreadOrder() {
        (1..51).forEach { submitTask.execute("octo/sample", it, null, null, null, emptyList()) }
        post(101, "/ade #1이 끝난 뒤에 고친다", minute = 1)
        post(102, "/ade ${(1..51).joinToString { "#$it" }} 뒤에", minute = 2)
        post(103, "/ade ${(1..50).joinToString { "#$it" }} 뒤에", minute = 3)
        post(104, "/ade #1 화면 뒤에 버튼을 넣는다", minute = 4)
        submitIssueRequests.execute()
        assertEquals(listOf("103 QUEUED", "104 QUEUED"), statuses().filter { it.substringBefore(' ').toInt() > 100 })
        assertEquals(50, rows("select link.prior_id from task_prior link join task t on t.id = link.task_id where t.issue_number = 103").size)
        assertEquals(1, replies("`/ade #12, #13 뒤에`처럼").size)
        assertEquals(1, replies("50개까지").size)
    }

    @Test
    @DisplayName("앞의 이슈의 댓글이 늦게 읽혀도 먼저 접수한다. 번호를 둘 적으면 둘 다 기다린다")
    fun submitsPriorFirst() {
        post(2, "/ade #1 뒤에", minute = 2)
        post(1, "/ade", minute = 1, updated = 3)
        post(3, "/ade #1, #2 뒤에", minute = 3)
        submitIssueRequests.execute()
        assertEquals(listOf("2 1", "3 1", "3 2"), priors())
        val accepted: String = replies("모두 끝난 뒤에 시작합니다.").single()
        assertTrue("#1의 PR이 병합되면 시작합니다." in accepted && "#2의 PR이 병합되면 시작합니다." in accepted, accepted)
    }

    // minute은 서버가 처음 본 뒤로 지난 시간이다.
    @Test
    @DisplayName("이슈에 다시 맡기면 바꿀 것이 없는지 확인하지 못한 작업을 기다리던 작업이 새 작업을 기다린다. 댓글에는 확인한 만큼만 말한다")
    fun relinksUnconfirmedPrior() {
        fun run(response: String) {
            agentRunner.behavior = { AgentResult(AgentOutcome.SUCCEEDED, finalResponse = response) }
            assertTrue(runNextTask.execute())
        }
        workspaceManager.changedFiles = emptyList()
        post(1, "/ade", minute = 1)
        submitIssueRequests.execute()
        run("바꿀 것이 없어 보인다")
        val first: String = rows("select id from task").single()
        post(2, "/ade #1 뒤에", minute = 2)
        submitIssueRequests.execute()
        assertEquals(first, rows("select link.prior_id from task_prior link join task t on t.id = link.task_id where issue_number = 2").single())
        assertFalse(runNextTask.execute())
        assertTrue("변경 없이 끝났지만 정말 변경할 내용이 없는지 확인되지 않아 중단된 상태입니다. 완료된 것이 맞다면" in replies("작업을 접수했습니다").last(), replies("작업을 접수했습니다").last())

        post(1, "/ade", minute = 3)
        submitIssueRequests.execute()
        val again: String = rows("select id from task where issue_number = 1 and status = 'QUEUED'").single()
        assertEquals(again, rows("select link.prior_id from task_prior link join task t on t.id = link.task_id where issue_number = 2").single())
        run("보았다\n\n```ade-no-change\n{\"result\": \"ALREADY_DONE\", \"evidence\": [\"README.md:1 @octo 이미 있다\"]}\n```")
        assertTrue(runNextTask.execute())
        assertEquals("2", rows("select t.issue_number from task_attempt a join task t on t.id = a.task_id order by a.started_at desc limit 1").single())

        val unconfirmed: String = replies("바꿀 것이 없어 보인다").single()
        assertTrue("정말 변경할 내용이 없는지 확인하지 못했습니다." in unconfirmed && "`/ui/tasks/$first`에서 \"완료로 처리\"" in unconfirmed, unconfirmed)
        val unchecked: String = replies("이미 구현되어 있다고 판단해").first()
        assertTrue("- README.md:1 @\u200Bocto 이미 있다" in unchecked && "ade-no-change" !in unchecked && "완료로 처리" !in unchecked, unchecked)
    }

    private fun post(issue: Int, body: String, minute: Long, updated: Long = minute, association: String = "OWNER", isPullRequest: Boolean = false) {
        val remark = Remark("url-${comments.posted.size}", IssueAuthor("octo", association), body, startedAt.plusSeconds(minute * 60))
        comments.posted += PostedComment(issue, isPullRequest, remark, startedAt.plusSeconds(updated * 60))
    }

    private fun analysis(id: String, issue: Int, status: String, proposal: String? = null) {
        jdbcClient.sql("insert into analysis (id, repo, issue_number, agent_name, status, created_at) values (?, 'octo/sample', ?, 'kotlin-backend', ?, now(6))").params(id, issue, status).update()
        if (proposal != null) jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, scope, instruction, reason, evidence_files) values (?, 1, ?, '고친다', '이유', '[]')").params(id, proposal).update()
    }

    private fun tasks(): List<String> = rows("select concat_ws('|', issue_number, if(scope = '', '-', scope), ifnull(instruction, '-'), agent_name, status) from task order by issue_number")

    private fun statuses(): List<String> = rows("select concat(issue_number, ' ', status) from task order by issue_number, created_at")

    // 이슈마다 기다리는 작업의 이슈.
    private fun priors(): List<String> = rows("select concat(t.issue_number, ' ', p.issue_number) from task t join task_prior link on link.task_id = t.id join task p on p.id = link.prior_id order by t.issue_number, p.issue_number")

    private fun merge(issue: Int) {
        jdbcClient.sql("update pull_request p join task t on t.id = p.task_id set p.state = 'MERGED', p.ended_at = now(6) where t.issue_number = ?").param(issue).update()
    }

    // 그 글이 든 답. 쓴 차례대로다.
    private fun replies(text: String): List<String> = rows("select body from reply order by created_at").filter { text in it }

    private fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()
}
