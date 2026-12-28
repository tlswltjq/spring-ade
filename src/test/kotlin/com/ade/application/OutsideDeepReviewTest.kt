package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeCheckRunner
import com.ade.FakeCiRuns
import com.ade.FakeIssueReader
import com.ade.FakePullRequestComments
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.ChangedFile
import com.ade.domain.CiStatus
import com.ade.domain.InquiryChoice
import com.ade.domain.MergeResult
import com.ade.domain.Mergeability
import com.ade.domain.OpenPullRequest
import com.ade.domain.OutsideReview
import com.ade.domain.Project
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.TaskId
import com.ade.domain.Viewer
import com.ade.testAgent
import java.time.Instant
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

// 밖에서 연 PR의 등급과 깊은 리뷰. agent와 GitHub는 가짜다. 설정은 OutsidePullRequestTest와 같아 context를 함께 쓴다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class, TestProjects::class, TestLogin::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7", "ade.worker.enabled=true", "ade.worker.initial-delay=1h", "ade.worker.outage-limit=2s"])
class OutsideDeepReviewTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val chooseOutsideReview: ChooseOutsideReview,
    @param:Autowired private val saveAutoMerge: SaveAutoMerge,
    @param:Autowired private val getAutoMerge: GetAutoMerge,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val trackPullRequests: TrackPullRequests,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val answerInquiry: AnswerInquiry,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val checkRunner: FakeCheckRunner,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val ciRuns: FakeCiRuns,
    @param:Autowired private val issues: FakeIssueReader,
    @param:Autowired private val comments: FakePullRequestComments,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val viewer: Viewer = testProjects.viewer()
    private val prompts: MutableList<String> = mutableListOf()
    private var merged = false

    @AfterEach
    fun forget() {
        listOf("auto_merge", "inquiry").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @BeforeEach
    fun clean() {
        listOf("auto_merge", "inquiry", "project_auto_merge", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "issue_watch", "reply", "pull_request", "task_fix", "task_prior", "task")
            .forEach { jdbcClient.sql("delete from $it").update() }
        jdbcClient.sql("update project set state = 'ARCHIVED'").update()
        agentRunner.reset()
        checkRunner.reset()
        workspaceManager.reset()
        pullRequests.reset()
        ciRuns.reset()
        comments.reset()
        issues.issue = null
        registerAgent.execute(testAgent(name = "kotlin-backend", resource = "claude-main"))
        registerAgent.execute(testAgent(name = REVIEWER, resource = "claude-main", allowedTools = listOf("Read", "Bash(git diff *)")))
        pullRequests.read = {
            PullRequestSnapshot(
                if (merged) PullRequestState.MERGED else PullRequestState.OPEN, HEAD, FakePullRequests.OPENED_AT, endedAt = Instant.now().takeIf { merged }, FakePullRequests.OPENED_AT, conflicted = false, isDraft = false, "main", Mergeability.READY,
                mergeCommit = FakePullRequests.MERGE_COMMIT.takeIf { merged }, title = "로그인 고치기", "로그인 화면을 고친다.", "teammate", isByBot = false,
            )
        }
        pullRequests.merge = { merged = true; MergeResult.Merged(FakePullRequests.MERGE_COMMIT) }
        pullRequests.listed = listOf(OpenPullRequest(12, "https://github.com/octo/sample/pull/12", "로그인 고치기", "fix/login", isFromSameRepository = true, isDraft = false, FakePullRequests.OPENED_AT))
        pullRequests.files = { MANY_FILES }
        ciRuns.status = { CiStatus.PASSED }
        answer("T2", "MERGE")
    }

    @Test
    @DisplayName("큰 PR은 깊은 리뷰까지 통과하면 결정권자에게 묻지 않고 병합한다. 댓글에 등급과 깊은 리뷰를 한 까닭을 적는다")
    fun mergesAfterDeepReview() {
        turnOn(OutsideReview.MERGE)
        val task: TaskId = review()
        assertFalse("# 깊은 리뷰" in prompts.last(), prompts.last())
        track()
        assertEquals("QUEUED WAITING $TOO_MANY $REVIEWER 에이전트가 한 번 더 깊이 리뷰합니다.", state(task))
        answer("T1", "MERGE", "다시 보아도 맞다.")
        runNextTask.execute()
        assertTrue("# 깊은 리뷰" in prompts.last() && TOO_MANY in prompts.last() && "무엇을 바꿨다." in prompts.last(), prompts.last())
        track(3)
        sendReplies.execute()

        assertEquals(listOf("12 $HEAD"), pullRequests.merged)
        assertEquals("MERGED", state(task).split(' ')[1])
        val comment: String = comments.written.single()
        assertTrue("- 등급 T1(설계가 그대로인 수정)" in comment && "- 한 번 더 한 깊은 리뷰. 그렇게 한 까닭: $TOO_MANY" in comment && "다시 보아도 맞다." in comment, comment)
        assertEquals(0, rows("select id from inquiry").size)
    }

    @Test
    @DisplayName("등급이 높거나 사람이 볼 파일을 바꿨으면 깊은 리뷰 없이 결정권자에게 묻는다. 병합한다고 답하면 병합한다")
    fun asksForHighGrades() {
        turnOn(OutsideReview.MERGE)
        answer("T3", "MERGE", "기본값이 달라진다.")
        val task: TaskId = review()
        track(3)
        sendReplies.execute()
        assertTrue(state(task).startsWith("PR_OPENED HELD $TOO_MANY 등급이 T3(쓰던 방식이 바뀜)입니다. 이렇게 바꿀지는 사람이 정합니다."), state(task))
        assertEquals(1, agentRunner.ran.size)
        assertTrue(comments.written.single().let { "지금 코드로 병합할까요?" in it && "- 등급: T3(쓰던 방식이 바뀜)" in it && "기본값이 달라진다." in it }, comments.written.toString())

        answerInquiry.execute(getTask.execute(task, viewer).history.inquiries.single().id, InquiryChoice.Option(1), viewer)
        track(3)
        assertEquals("[12 $HEAD] ${listOf("MERGE_REVIEW APPROVED")}", "${pullRequests.merged} ${fixes(task)}")

        merged = false
        clean()
        turnOn(OutsideReview.MERGE)
        pullRequests.files = { MANY_FILES.drop(1) + ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 2, patch = "+a") }
        val risky: TaskId = review()
        track(3)
        assertTrue(state(risky).startsWith("PR_OPENED HELD $TOO_MANY 사람이 보기로 한 파일을 바꿨습니다: `services/payment/Pay.kt`"), state(risky))
        assertEquals(listOf("MERGE_REVIEW APPROVED"), fixes(risky))
    }

    @Test
    @DisplayName("깊은 리뷰가 넘기거나 끝나지 않으면 병합하지 않고 결정권자에게 묻는다. 끝나지 않은 것은 한 번 더 한다")
    fun asksWhenDeepReviewFails() {
        turnOn(OutsideReview.MERGE)
        val held: TaskId = review()
        track()
        answer("T2", "HOLD", "상관없는 변경이 섞였다.")
        runNextTask.execute()
        track(3)
        assertTrue(state(held).startsWith("PR_OPENED HELD 리뷰한 에이전트가 사람이 정해야 한다고 했습니다."), state(held))

        clean()
        turnOn(OutsideReview.MERGE)
        val unfinished: TaskId = review()
        track()
        agentRunner.behavior = { job: AgentJob ->
            prompts += job.prompt
            AgentResult(AgentOutcome.FAILED, failureReason = "모델이 답하지 않았다")
        }
        runNextTask.execute()
        track()
        assertEquals("PR_OPENED WAITING 리뷰를 끝내지 못했습니다. 잠시 뒤 한 번 더 합니다.", state(unfinished))
        jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
        track()
        assertTrue(state(unfinished).startsWith("QUEUED"), state(unfinished))
        runNextTask.execute()
        assertTrue("# 깊은 리뷰" in prompts.last(), prompts.last())
        track(3)
        assertTrue(state(unfinished).startsWith("PR_OPENED HELD $TOO_MANY 깊은 리뷰를 끝내지 못했습니다."), state(unfinished))
        assertEquals(listOf("MERGE_REVIEW APPROVED", "MERGE_REVIEW HELD", "MERGE_REVIEW HELD"), fixes(unfinished))
        assertEquals(emptyList<String>(), pullRequests.merged)
    }

    @Test
    @DisplayName("판정만 하는 프로젝트에서도 큰 PR은 깊은 리뷰를 한 뒤 한 번만 알린다. 병합하지 않고, 등급이 높으면 직접 볼 것으로 적는다")
    fun reportsAfterDeepReview() {
        turnOn(OutsideReview.REVIEW)
        val task: TaskId = review()
        track()
        sendReplies.execute()
        assertEquals("QUEUED 0", "${state(task).substringBefore(' ')} ${comments.written.size}")
        runNextTask.execute()
        track(3)
        sendReplies.execute()
        assertEquals("PR_OPENED HELD 병합해도 된다고 판정했습니다. 병합은 사람이 합니다.", state(task))
        assertTrue(comments.written.single().let { "- 등급: T2(작은 추가)" in it && "깊은 리뷰까지 했다" in it && "직접 볼 것이 있다" !in it }, comments.written.toString())

        clean()
        turnOn(OutsideReview.REVIEW)
        answer("T4", "MERGE")
        review()
        track(3)
        sendReplies.execute()
        assertTrue("병합하기 전에 직접 볼 것이 있다. $TOO_MANY 등급이 T4(새 개념)입니다." in comments.written.single(), comments.written.toString())
        assertEquals(1, agentRunner.ran.size)
        assertEquals(emptyList<String>(), pullRequests.merged)
    }

    private fun turnOn(outside: OutsideReview): Project = testProjects.create(viewer).also {
        saveAutoMerge.execute(viewer, it.id, getAutoMerge.execute(viewer, it.id).copy(reviewer = REVIEWER))
        chooseOutsideReview.execute(viewer, it.id, outside)
    }

    // 알아채고 CI를 읽은 다음 첫 리뷰까지 한다.
    private fun review(): TaskId {
        track(2)
        assertTrue(runNextTask.execute())
        return TaskId(rows("select id from task").single())
    }

    private fun track(times: Int = 1) = repeat(times + 1) { trackPullRequests.execute() }

    private fun answer(grade: String, verdict: String, report: String = "무엇을 바꿨다.") {
        agentRunner.behavior = { job: AgentJob ->
            prompts += job.prompt
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "$report\nGRADE: $grade\nVERDICT: $verdict", sessionId = "session-1", cliVersion = "1.2.3")
        }
    }

    private fun state(id: TaskId): String = getTask.execute(id, viewer).let { "${it.history.task.status} ${it.autoMerge?.status} ${it.autoMerge?.reason}" }

    private fun fixes(id: TaskId): List<String> = rows("select concat(kind, ' ', coalesce(result, '-')) from task_fix where task_id = '${id.value}' order by fix_number")

    private fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()

    companion object {
        private const val REVIEWER = "reviewer"
        private val HEAD: String = "121".padEnd(40, 'a')

        // 파일 10개까지인 기본 규칙을 넘는다.
        private val MANY_FILES: List<ChangedFile> = List(11) { ChangedFile("src/Name$it.kt", null, removed = false, lines = 2, patch = "+a") }
        private const val TOO_MANY = "바뀐 파일이 11개라 정해 둔 10개를 넘습니다."
    }
}
