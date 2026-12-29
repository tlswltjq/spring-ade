package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeCiRuns
import com.ade.FakePullRequestComments
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.domain.CiStatus
import com.ade.domain.Inquiry
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryContent
import com.ade.domain.InquiryDesk
import com.ade.domain.InquiryDraft
import com.ade.domain.InquiryId
import com.ade.domain.InquirySubject
import com.ade.domain.IssueAuthor
import com.ade.domain.PostedComment
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.Remark
import com.ade.domain.RepositoryRef
import com.ade.domain.TaskId
import com.ade.testAgent
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CyclicBarrier
import org.junit.jupiter.api.AfterEach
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
import org.springframework.transaction.support.TransactionTemplate

// 사람에게 물은 것에 이슈나 PR의 댓글로 답하는 흐름. 작업 tsk_7은 이슈 7을 하다가, tsk_1은 연 PR 4를 고치다가 묻는다. agent와 GitHub는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class AnswerOnCommentTest(
    @param:Autowired private val submitIssueRequests: SubmitIssueRequests,
    @param:Autowired private val trackPullRequests: TrackPullRequests,
    @param:Autowired private val answerInquiry: AnswerInquiry,
    @param:Autowired private val cancelTask: CancelTask,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val inquiryDesk: InquiryDesk,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val comments: FakePullRequestComments,
    @param:Autowired private val ciRuns: FakeCiRuns,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    // 물은 때.
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)

    @BeforeEach
    fun start() {
        clean()
        agentRunner.reset()
        workspaceManager.reset()
        pullRequests.reset()
        comments.reset()
        ciRuns.reset()
        ciRuns.status = { CiStatus.PASSED }
        registerAgent.execute(testAgent())
        jdbcClient.sql("insert into issue_watch (repo, started_at, read_until) values ('octo/sample', :at, :at)").param("at", now.minusSeconds(3600).toString().removeSuffix("Z")).update()
    }

    @AfterEach
    fun clean() = listOf(
        "inquiry", "restoration", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "issue_watch", "reply", "pull_request", "task_fix", "task_prior", "task",
    ).forEach { jdbcClient.sql("delete from $it").update() }

    @Test
    @DisplayName("번호와 선택지를 적으면 답을 받고 작업이 다시 기다린다. 답한 사람을 적는다. 같은 댓글을 다시 읽어도 한 번만 한다")
    fun answersByNumber() {
        val asked: InquiryId = ask()
        post(7, "/ade ${asked.label.lowercase()} 2")

        repeat(3) { submitIssueRequests.execute() }

        assertEquals("ANSWERED 기한까지 둔다 2 octo", inquiry(asked))
        assertEquals(listOf("7 QUEUED"), tasks())
        assertEquals(1, replies().size)
        assertTrue("${asked.label}에 대한 답변을 확인했습니다" in replies().single(), replies().single())
        assertEquals(1, handled())
    }

    @Test
    @DisplayName("글로도 답한다. 열린 질문이 하나면 번호 없이 숫자만 적어도 된다. 지시(GOAL)가 물은 것도 같다")
    fun answersByTextAndShortForm() {
        val asked: InquiryId = ask()
        post(7, "/ade ${asked.label} 둘 다 아니고\n일주일만 둔다")
        val goal: InquiryId = askGoal(8)
        post(8, "/ade 1")
        submitIssueRequests.execute()

        assertEquals("ANSWERED 둘 다 아니고\n일주일만 둔다 null octo", inquiry(asked))
        assertEquals("ANSWERED 모두 버린다 1 octo", inquiry(goal))
        assertEquals(listOf("7 QUEUED"), tasks())
    }

    @Test
    @DisplayName("권한이 없는 사람의 답은 읽지 않는다")
    fun ignoresStranger() {
        val asked: InquiryId = ask()
        post(7, "/ade ${asked.label} 1", association = "NONE")
        post(7, "/ade 1", association = "CONTRIBUTOR")
        submitIssueRequests.execute()

        assertEquals("OPEN null null null 7 ASKED [] 0", "${inquiry(asked)} ${tasks().single()} ${replies()} ${handled()}")
    }

    @Test
    @DisplayName("한꺼번에 읽은 답이 둘이면 먼저 쓴 것을 받고, 다른 답에는 받은 답을 알린다. 같은 답이면 더 알리지 않는다")
    fun acceptsFirst() {
        val asked: InquiryId = ask()
        post(7, "/ade ${asked.label} 2")
        post(7, "/ade 1")
        post(7, "/ade ${asked.label} 기한까지 둔다")
        repeat(2) { submitIssueRequests.execute() }

        assertEquals("ANSWERED 기한까지 둔다 2 octo", inquiry(asked))
        assertEquals(2, replies().size, replies().toString())
        assertTrue("[댓글](url-1)의 답변을 반영하지 않았습니다" in replies()[1] && "2. 기한까지 둔다" in replies()[1], replies()[1])
        assertEquals("7 QUEUED 3", "${tasks().single()} ${handled()}")
    }

    @Test
    @DisplayName("화면에서 먼저 답했으면 받은 답을 알린다. 글에 섞인 @와 이슈를 닫는 말은 풀어서 옮긴다. 작업을 시작하지 않는다")
    fun answersAfterScreen() {
        val asked: InquiryId = ask()
        answerInquiry.execute(asked, InquiryChoice.Text("@everyone Fixes #3"))
        post(7, "/ade ${asked.label} 2")
        jdbcClient.sql("update task set status = 'PR_OPENED', pr_url = 'https://github.com/octo/sample/pull/4'").update()
        post(7, "/ade 2")
        submitIssueRequests.execute()

        assertEquals("ANSWERED @everyone Fixes #3 null null", inquiry(asked))
        assertEquals(listOf("7 PR_OPENED"), tasks())
        assertEquals(3, replies().size)
        replies().drop(1).forEach { assertTrue("에는 이미 답변을 받았으며" in it && "@everyone" !in it && "Fixes #3" !in it, it) }
    }

    @Test
    @DisplayName("취소한 뒤에 온 답에는 더는 필요 없다고 답하고 작업을 시작하지 않는다")
    fun answersAfterCancel() {
        val asked: InquiryId = ask()
        cancelTask.execute(TaskId("tsk_7"))
        post(7, "/ade ${asked.label} 2")
        post(7, "/ade 2")
        submitIssueRequests.execute()

        assertEquals("WITHDRAWN null null null", inquiry(asked))
        assertEquals(listOf("7 CANCELED"), tasks())
        assertEquals(2, replies().count { "작업이 끝나거나 취소되어 답변하지 않으셔도 됩니다" in it }, replies().toString())
    }

    @Test
    @DisplayName("없는 선택지, 너무 긴 글, 여기에 없는 번호는 받지 않고 이유를 답한다. 다른 이슈의 질문은 있는지도 알리지 않는다. 질문은 열린 채다")
    fun refuses() {
        val asked: InquiryId = ask()
        val elsewhere: InquiryId = askGoal(8, "숨긴 질문")
        post(7, "/ade ${asked.label} 3")
        post(7, "/ade ${asked.label} ${"가".repeat(2001)}")
        post(7, "/ade ${elsewhere.label} 1")
        post(7, "/ade Q${elsewhere.value + 1000} 1")
        submitIssueRequests.execute()

        val refusals: List<String> = replies().map { it.substringAfter("반영하지 않았습니다. ") }
        listOf("선택지는 1번부터 2번까지입니다", "2000자까지 작성할 수 있습니다", "해당 번호의 질문이 여기에 없습니다", "해당 번호의 질문이 여기에 없습니다").forEachIndexed { index, text -> assertTrue(text in refusals[index], refusals[index]) }
        assertEquals(refusals[2], refusals[3])
        assertTrue(elsewhere.label !in refusals[2] && "숨긴" !in refusals[2], refusals[2])
        assertEquals("OPEN null null null OPEN null null null", "${inquiry(asked)} ${inquiry(elsewhere)}")
        assertEquals(listOf("7 ASKED"), tasks())
    }

    @Test
    @DisplayName("열린 질문이 여럿이면 숫자만으로는 받지 않고 번호를 적으라고 한다")
    fun asksForNumber() {
        val first: InquiryId = ask()
        val second: InquiryId = checkNotNull(transactionTemplate.execute { inquiryDesk.ask(draft(InquirySubject.OfTask(TaskId("tsk_7")), 7)) }).also { forgetQuestions() }.id
        post(7, "/ade 1")
        submitIssueRequests.execute()
        assertTrue("어느 질문에 대한 답변인지 확인할 수 없습니다" in replies().single() && "${first.label}, ${second.label}" in replies().single(), replies().single())

        post(7, "/ade ${first.label} 1")
        post(7, "/ade 2")
        submitIssueRequests.execute()
        assertEquals("ANSWERED 모두 버린다 1 octo ANSWERED 기한까지 둔다 2 octo", "${inquiry(first)} ${inquiry(second)}")
        assertEquals(listOf("7 QUEUED"), tasks())
    }

    @Test
    @DisplayName("답을 기다리는 이슈에 답이 아닌 것을 시키면 답하는 법을 알린다. 물은 적이 없는 이슈의 숫자와 Q로 시작하는 말은 전처럼 지시다")
    fun explainsOpenQuestion() {
        val asked: InquiryId = ask()
        post(7, "/ade")
        post(7, "/ade 두 번째로 한다")
        post(7, "/ade #7 뒤에")
        post(9, "/ade 2")
        post(10, "/ade Q3 보고서를 고친다")
        submitIssueRequests.execute()

        assertEquals(listOf("7 ASKED", "9 QUEUED", "10 QUEUED"), tasks())
        assertEquals(listOf("2", "Q3 보고서를 고친다"), rows("select instruction from task where instruction is not null order by issue_number"))
        assertEquals("OPEN null null null", inquiry(asked))
        assertEquals(2, replies().count { "`/ade ${asked.label} 2`처럼" in it && "접수하지 않았습니다" in it }, replies().toString())
        assertEquals(1, replies().count { "이 이슈의 작업이라" in it }, replies().toString())
    }

    @Test
    @DisplayName("PR에 단 답은 어느 쪽이 먼저 읽어도 새로 고치기 시작하지 않는다")
    fun answersOnPullRequest() {
        listOf(true, false).forEach { trackerFirst ->
            start()
            openPullRequest()
            val asked: InquiryId = askInFix()
            post(4, "/ade ${asked.label} 2", isPullRequest = true)
            post(4, "/ade 1", isPullRequest = true)
            val steps: List<() -> Unit> = listOf({ track() }, { submitIssueRequests.execute() })
            repeat(2) { (if (trackerFirst) steps else steps.reversed()).forEach { it() } }
            assertEquals("ANSWERED 기한까지 둔다 2 octo", inquiry(asked))
            assertEquals(listOf("1 QUEUED"), tasks())

            // 고치기가 끝난 뒤에도 답을 새 글로 넘기지 않는다.
            jdbcClient.sql("update task set status = 'PR_OPENED'").update()
            jdbcClient.sql("update task_fix set result = 'PUSHED', finished_at = now(6)").update()
            repeat(2) { track() }
            assertEquals(listOf("1 PR_OPENED"), tasks())
            post(4, "/ade 이름을 줄인다", isPullRequest = true)
            track()
            assertEquals("1 QUEUED url-2", "${tasks().single()} ${rows("select request_remarks from task_fix where fix_number = 2").single()}")
        }
    }

    @Test
    @DisplayName("작업이 멈춰 있지 않아도 PR의 답은 고치라는 것이 아니다. 모두 닫힌 뒤의 숫자도 같다")
    fun neverFixesByAnswer() {
        openPullRequest()
        val asked: InquiryId = askGoal(4)
        post(4, "/ade ${asked.label} 2", isPullRequest = true)
        post(4, "/ade 1", isPullRequest = true)
        track()
        assertEquals("OPEN null null null 1 PR_OPENED", "${inquiry(asked)} ${tasks().single()}")
        submitIssueRequests.execute()
        track()

        assertEquals("ANSWERED 기한까지 둔다 2 octo 1 PR_OPENED", "${inquiry(asked)} ${tasks().single()}")
        assertEquals("0", rows("select count(*) from task_fix").single())
    }

    @Test
    @DisplayName("답을 기다리는 PR에 다른 것을 시키면 댓글마다 한 번 알리고, 시킨 것은 끝난 뒤에 한다. 묻기 전에 시킨 것에는 알리지 않는다")
    fun remindsOnPullRequest() {
        openPullRequest()
        post(4, "/ade 처음 시킨 것", isPullRequest = true, at = now.minusSeconds(600))
        val asked: InquiryId = askInFix(request = "url-0")
        post(4, "/ade 이름도 줄인다", isPullRequest = true)
        repeat(2) { submitIssueRequests.execute() }
        assertTrue("[댓글](url-1)은" in replies().single() && "`/ade ${asked.label} 2`처럼" in replies().single() && "끝난 뒤에 진행합니다" in replies().single(), replies().toString())

        jdbcClient.sql("update task set status = 'PR_OPENED'").update()
        jdbcClient.sql("update task_fix set result = 'PUSHED', finished_at = now(6)").update()
        track()
        assertEquals("1 QUEUED url-1", "${tasks().single()} ${rows("select request_url from task_fix where fix_number = 2").single()}")
    }

    @Test
    @DisplayName("백업에서 되살리기 전에 쓴 답은 받지 않고, PR이면 고치라고 시킨 것으로도 알리지 않는다")
    fun forgetsBeforeRestoration() {
        openPullRequest()
        val asked: InquiryId = askGoal(4)
        post(4, "/ade ${asked.label} 2", isPullRequest = true)
        jdbcClient.sql("insert into restoration (restored_at, settled_at) values (?, now(6))").param(now.plusSeconds(3000).toString().removeSuffix("Z")).update()
        repeat(2) {
            submitIssueRequests.execute()
            track()
        }

        assertEquals("OPEN null null null", inquiry(asked))
        assertTrue("이미 반영한 답변인지 확인할 수 없습니다" in replies().single(), replies().toString())
    }

    @Test
    @DisplayName("답을 적지 못하면 댓글도 처리하지 않은 것으로 두어 다음에 다시 하고, 다른 댓글은 그대로 한다")
    fun retriesFailedAnswer() {
        val asked: InquiryId = ask()
        post(7, "/ade ${asked.label} 2")
        post(9, "/ade")
        // 답은 적히지만 그 답을 알리는 댓글을 적지 못한다.
        jdbcClient.sql("alter table reply add constraint ck_test check (issue_number <> 7)").update()
        try {
            submitIssueRequests.execute()
        } finally {
            jdbcClient.sql("alter table reply drop check ck_test").update()
        }
        assertEquals("OPEN null null null", inquiry(asked))
        assertEquals("[7 ASKED, 9 QUEUED] 1", "${tasks()} ${handled()}")

        submitIssueRequests.execute()
        assertEquals("ANSWERED 기한까지 둔다 2 octo", inquiry(asked))
        assertEquals("[7 QUEUED, 9 QUEUED] 2", "${tasks()} ${handled()}")
    }

    @Test
    @DisplayName("화면의 답과 댓글이 함께 와도 하나만 받고, 댓글은 한 번에 처리한다")
    fun answersWithScreenAtOnce() = repeat(10) {
        start()
        val asked: InquiryId = ask()
        post(7, "/ade ${asked.label} 2")
        val barrier = CyclicBarrier(2)
        val screen: Thread = Thread.ofVirtual().start {
            barrier.await()
            runCatching { answerInquiry.execute(asked, InquiryChoice.Option(1)) }
        }
        barrier.await()
        submitIssueRequests.execute()
        screen.join()

        val byComment: Boolean = inquiry(asked) == "ANSWERED 기한까지 둔다 2 octo"
        assertTrue(byComment || inquiry(asked) == "ANSWERED 모두 버린다 1 null", inquiry(asked))
        assertEquals("7 QUEUED 1 ${if (byComment) 1 else 2}", "${tasks().single()} ${handled()} ${replies().size}")
    }

    private fun ask(): InquiryId {
        insertTask("tsk_7", 7)
        return checkNotNull(transactionTemplate.execute { inquiryDesk.ask(draft(InquirySubject.OfTask(TaskId("tsk_7")), 7)) }).also { forgetQuestions() }.id
    }

    private fun askGoal(number: Int, question: String = "지난 토큰을 어떻게 할까?"): InquiryId =
        checkNotNull(transactionTemplate.execute { inquiryDesk.ask(draft(InquirySubject.Goal("gol_1"), number, question)) }).also { forgetQuestions() }.id

    // 연 PR을 request로 시킨 대로 고치다가 PR에 묻고 멈췄다.
    private fun askInFix(request: String = "url-first"): InquiryId {
        jdbcClient.sql("update task set status = 'ASKED', fix_number = 1").update()
        jdbcClient.sql(
            "insert into task_fix (task_id, fix_number, head_commit, kind, request_url, request_author, request_remarks, request_text, created_at) " +
                "values ('tsk_1', 1, 'c1', 'REVIEW', :request, 'octo', :request, '시킨 것', now(6))",
        ).param("request", request).update()
        return checkNotNull(transactionTemplate.execute { inquiryDesk.ask(draft(InquirySubject.OfTask(TaskId("tsk_1")), 4)) }).also { forgetQuestions() }.id
    }

    // 서버가 질문을 단 댓글은 InquiryTest가 본다. 물은 때를 댓글보다 앞에 둔다.
    private fun forgetQuestions() {
        jdbcClient.sql("delete from reply").update()
        jdbcClient.sql("update inquiry set asked_at = ?").param(now.toString().removeSuffix("Z")).update()
    }

    private fun draft(subject: InquirySubject, number: Int, question: String = "지난 토큰을 어떻게 할까?") =
        InquiryDraft(subject, RepositoryRef("octo/sample"), number, InquiryContent.of(question, options = listOf("모두 버린다", "기한까지 둔다"), recommended = 2))

    private fun insertTask(id: String, issue: Int, status: String = "ASKED") {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values (?, 'octo/sample', ?, 'develop', ?, utc_timestamp(6), utc_timestamp(6))",
        ).params(id, issue, status).update()
    }

    private fun openPullRequest() {
        insertTask("tsk_1", 1, "QUEUED")
        pullRequests.open = { "https://github.com/octo/sample/pull/4" }
        runNextTask.execute()
        assertEquals("1 PR_OPENED 4", "${tasks().single()} ${rows("select pr_number from pull_request").single()}")
        pullRequests.read = { PullRequestSnapshot(PullRequestState.OPEN, "c1", FakePullRequests.OPENED_AT, endedAt = null, updatedAt = Instant.now().plusSeconds(3600), conflicted = false) }
    }

    private fun track() = trackPullRequests.execute()

    // 물은 뒤에 차례로 쓴 것이다. PR의 댓글은 저장소의 댓글에도, PR의 글에도 있다.
    private fun post(number: Int, body: String, association: String = "OWNER", isPullRequest: Boolean = false, at: Instant = now.plusSeconds(60L * (comments.posted.size + 1))) {
        val remark = Remark("url-${comments.posted.size}", IssueAuthor("octo", association), body, at)
        comments.posted += PostedComment(number, isPullRequest, remark, at)
        if (isPullRequest) comments.remarks += remark
    }

    private fun inquiry(id: InquiryId): String {
        val inquiry: Inquiry = inquiryDesk.read(id)
        return "${inquiry.status} ${inquiry.answer?.text} ${inquiry.answer?.option} ${inquiry.answer?.by}"
    }

    private fun tasks(): List<String> = rows("select concat(issue_number, ' ', status) from task order by issue_number, created_at")

    private fun handled(): Int = rows("select comment_url from issue_request").size

    private fun replies(): List<String> = rows("select body from reply order by created_at")

    private fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()
}
