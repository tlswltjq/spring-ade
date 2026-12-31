package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeBaseMerges
import com.ade.FakeCheckRunner
import com.ade.FakeCiRuns
import com.ade.FakeIssueReader
import com.ade.FakeIssueTracker
import com.ade.FakePullRequestComments
import com.ade.FakePullRequests
import com.ade.FakeRevertBranches
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.CiStatus
import com.ade.domain.InquiryId
import com.ade.domain.IssueAuthor
import com.ade.domain.MergeScope
import com.ade.domain.Mergeability
import com.ade.domain.OpenPullRequest
import com.ade.domain.PostedComment
import com.ade.domain.Project
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.Remark
import com.ade.domain.ReviewState
import com.ade.domain.SubmittedReview
import com.ade.domain.ReviewMode
import com.ade.domain.TaskId
import com.ade.domain.Turn
import com.ade.domain.Viewer
import com.ade.testAgent
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 밖에서 연 PR을 병합까지 맡은 서버. 이것을 상속한 테스트는 서버와 DB, 가짜 GitHub 하나를 함께 쓴다. agent도 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class, TestProjects::class, TestLogin::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7", "ade.worker.enabled=true", "ade.worker.initial-delay=1h", "ade.worker.outage-limit=2s"])
abstract class OutsidePullRequestAppTest {
    @Autowired
    protected lateinit var testProjects: TestProjects

    @Autowired
    protected lateinit var registerAgent: RegisterAgent

    @Autowired
    protected lateinit var chooseReviewMode: ChooseReviewMode

    @Autowired
    protected lateinit var saveAutoMerge: SaveAutoMerge

    @Autowired
    protected lateinit var getAutoMerge: GetAutoMerge

    @Autowired
    protected lateinit var getTask: GetTask

    @Autowired
    protected lateinit var getInbox: GetInbox

    @Autowired
    protected lateinit var runNextTask: RunNextTask

    @Autowired
    protected lateinit var trackPullRequests: TrackPullRequests

    @Autowired
    protected lateinit var submitIssueRequests: SubmitIssueRequests

    @Autowired
    protected lateinit var answerInquiry: AnswerInquiry

    @Autowired
    protected lateinit var cancelTask: CancelTask

    @Autowired
    protected lateinit var sendReplies: SendReplies

    @Autowired
    protected lateinit var agentRunner: FakeAgentRunner

    @Autowired
    protected lateinit var checkRunner: FakeCheckRunner

    @Autowired
    protected lateinit var workspaceManager: FakeWorkspaceManager

    @Autowired
    protected lateinit var pullRequests: FakePullRequests

    @Autowired
    protected lateinit var revertBranches: FakeRevertBranches

    @Autowired
    protected lateinit var baseMerges: FakeBaseMerges

    @Autowired
    protected lateinit var ciRuns: FakeCiRuns

    @Autowired
    protected lateinit var issues: FakeIssueReader

    @Autowired
    protected lateinit var comments: FakePullRequestComments

    @Autowired
    protected lateinit var issueTracker: FakeIssueTracker

    @Autowired
    protected lateinit var jdbcClient: JdbcClient

    protected val viewer: Viewer by lazy { testProjects.viewer() }
    protected val me: String get() = viewer.login

    // GitHub에 있는 PR의 지금 모습.
    protected val pulls: MutableMap<Int, Pull> = mutableMapOf()
    protected val prompts: MutableList<String> = mutableListOf()
    private var commentNumber: Int = 0

    protected data class Pull(val head: String, val state: PullRequestState = PullRequestState.OPEN, val mergeability: Mergeability = Mergeability.READY, val updatedAt: Instant = FakePullRequests.OPENED_AT)

    @AfterEach
    fun forget() {
        listOf("auto_merge", "inquiry", "filed_issue").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @BeforeEach
    fun clean() {
        listOf("auto_merge", "inquiry", "filed_issue", "project_auto_merge", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "issue_watch", "reply", "pull_request", "task_fix", "task_prior", "task")
            .forEach { jdbcClient.sql("delete from $it").update() }
        jdbcClient.sql("update project set state = 'ARCHIVED'").update()
        agentRunner.reset()
        checkRunner.reset()
        workspaceManager.reset()
        pullRequests.reset()
        revertBranches.reset()
        baseMerges.reset()
        ciRuns.reset()
        comments.reset()
        issueTracker.clear()
        issues.issue = null
        registerAgent.execute(testAgent(name = "kotlin-backend"))
        registerAgent.execute(testAgent(name = REVIEWER, allowedTools = listOf("Read", "Bash(git diff *)")))
        pullRequests.read = { number ->
            with(pulls.getValue(number)) {
                PullRequestSnapshot(
                    state, head, FakePullRequests.OPENED_AT, endedAt = updatedAt.takeIf { state != PullRequestState.OPEN }, updatedAt, conflicted = false, isDraft = false, baseBranch = "main", mergeability,
                    mergeCommit = FakePullRequests.MERGE_COMMIT.takeIf { state == PullRequestState.MERGED }, title = "로그인 고치기", body = "로그인 화면을 고친다.", author = AUTHOR,
                )
            }
        }
        ciRuns.status = { CiStatus.PASSED }
        pass()
    }

    protected fun turnOn(outside: ReviewMode = ReviewMode.MERGE, owner: String = me): Project = testProjects.create(viewer, name = "$owner/sample").also {
        saveAutoMerge.execute(viewer, it.id, getAutoMerge.execute(viewer, it.id).copy(reviewer = REVIEWER, scope = MergeScope.SMALL_CHANGES))
        chooseReviewMode.execute(viewer, it.id, outside)
    }

    // PR을 열고 리뷰까지 한다.
    protected fun open(number: Int): TaskId {
        list(number)
        runReview()
        return taskOf(number)
    }

    protected fun list(number: Int) {
        pulls[number] = Pull(commit(number, 1))
        pullRequests.listed += OpenPullRequest(number, "https://github.com/octo/sample/pull/$number", "로그인 고치기", "fix/login", isFromSameRepository = true, isDraft = false, FakePullRequests.OPENED_AT)
    }

    protected fun taskOf(number: Int) = TaskId(rows("select id from task where issue_number = $number").single())

    protected fun runReview() {
        track(2)
        assertEquals(1, rows("select id from task where status = 'QUEUED'").size)
        runNextTask.execute()
    }

    // 댓글로 시킨 것도 읽는다.
    protected fun track(times: Int = 1) = repeat(times + 1) {
        submitIssueRequests.execute()
        trackPullRequests.execute()
        sendReplies.execute()
    }

    // GitHub에서 병합된 것을 알아채고 그 뒤의 CI까지 본다.
    protected fun merged(number: Int) {
        change(number) { it.copy(state = PullRequestState.MERGED) }
        pullRequests.listed = pullRequests.listed.filter { it.number != number }
        track(2)
    }

    protected fun change(number: Int, edit: (Pull) -> Pull) {
        pulls[number] = edit(pulls.getValue(number)).copy(updatedAt = Instant.now())
    }

    protected fun push(number: Int, version: Int) = change(number) { it.copy(head = commit(number, version)) }

    protected fun say(body: String, login: String = "colleague", association: String = "COLLABORATOR") {
        comments.remarks += Remark(nextUrl(), IssueAuthor(login, association, 99), body, Instant.now())
        change(12) { it }
    }

    // PR 12의 댓글로 답한다. 두 가지로 읽힌다.
    protected fun post(body: String, login: String = me, association: String = "OWNER", id: Long = 7) {
        val remark = Remark(nextUrl(), IssueAuthor(login, association, id), body, Instant.now())
        comments.remarks += remark
        comments.posted += PostedComment(12, isPullRequest = true, remark, Instant.now())
        change(12) { it }
    }

    // PR 12를 리뷰한다. 글 없이 Approve만 해도 된다. commit은 리뷰한 것이다.
    protected fun submit(state: ReviewState, body: String = "", login: String = me, association: String = "OWNER", id: Long = 7, commit: String = pulls.getValue(12).head): Remark =
        Remark("https://github.com/octo/x/pull/12#pullrequestreview-${++commentNumber}", IssueAuthor(login, association, id), body, Instant.now(), review = SubmittedReview(state, commit)).also {
            comments.remarks += it
            change(12) { pull -> pull }
        }

    // 리뷰를 취소한다. GitHub는 어떤 리뷰였는지 알려 주지 않는다.
    protected fun dismiss(review: Remark) {
        comments.remarks[comments.remarks.indexOf(review)] = with(review) { Remark(url, author, body, writtenAt, review = SubmittedReview(ReviewState.DISMISSED, this.review?.commit)) }
        change(12) { it }
    }

    // 댓글을 지워도 그 번호를 다시 쓰지 않는다.
    private fun nextUrl(): String = "https://github.com/octo/x/pull/12#issuecomment-${++commentNumber}"

    protected fun question(): InquiryId = InquiryId(rows("select concat(id) from inquiry where status = 'OPEN'").single().toLong())

    // 리뷰어가 사람에게 넘기거나 통과시키게 한다.
    protected fun hold() = review("결제 규칙이 바뀐다.\nVERDICT: HOLD")

    protected fun pass() = review("무엇을 바꿨다.\nGRADE: T2\nVERDICT: MERGE")

    protected fun review(report: String) {
        agentRunner.behavior = { job: AgentJob ->
            prompts += job.prompt
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = report, sessionId = "session-1", cliVersion = "1.2.3")
        }
    }

    protected fun commit(number: Int, version: Int): String = "$number$version".padEnd(40, 'a')

    protected fun turn(id: TaskId): Turn = getTask.execute(id, viewer).turn.turn

    protected fun state(id: TaskId): String = getTask.execute(id, viewer).autoMerge.let { "${it?.status} ${it?.reason}" }

    protected fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()

    companion object {
        const val AUTHOR = "teammate"
        const val REVIEWER = "reviewer"
    }
}
