package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeBaseMerges
import com.ade.FakeCheckRunner
import com.ade.FakeCiRuns
import com.ade.FakeIssueReader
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
import com.ade.domain.AutoMergePolicy
import com.ade.domain.ChangedFile
import com.ade.domain.CiStatus
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryId
import com.ade.domain.IssueAuthor
import com.ade.domain.MergeResult
import com.ade.domain.Mergeability
import com.ade.domain.OpenPullRequest
import com.ade.domain.OutsideReview
import com.ade.domain.PostedComment
import com.ade.domain.Project
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.Remark
import com.ade.domain.SettingsRejectedException
import com.ade.domain.TaskId
import com.ade.domain.Turn
import com.ade.domain.Viewer
import com.ade.testAgent
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 밖에서 연 PR을 병합까지 맡았을 때. 판정만 하는 일은 OutsidePullRequestTest가 본다. agent와 GitHub는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class, TestProjects::class, TestLogin::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7", "ade.worker.enabled=true", "ade.worker.initial-delay=1h", "ade.worker.outage-limit=2s"])
class MergeOutsidePullRequestTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val chooseOutsideReview: ChooseOutsideReview,
    @param:Autowired private val saveAutoMerge: SaveAutoMerge,
    @param:Autowired private val getAutoMerge: GetAutoMerge,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val getInbox: GetInbox,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val trackPullRequests: TrackPullRequests,
    @param:Autowired private val submitIssueRequests: SubmitIssueRequests,
    @param:Autowired private val answerInquiry: AnswerInquiry,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val checkRunner: FakeCheckRunner,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val revertBranches: FakeRevertBranches,
    @param:Autowired private val baseMerges: FakeBaseMerges,
    @param:Autowired private val ciRuns: FakeCiRuns,
    @param:Autowired private val issues: FakeIssueReader,
    @param:Autowired private val comments: FakePullRequestComments,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val viewer: Viewer = testProjects.viewer()
    private val me: String = viewer.login

    // GitHub에 있는 PR의 지금 모습.
    private val pulls: MutableMap<Int, Pull> = mutableMapOf()
    private val prompts: MutableList<String> = mutableListOf()

    private data class Pull(val head: String, val state: PullRequestState = PullRequestState.OPEN, val mergeability: Mergeability = Mergeability.READY, val updatedAt: Instant = FakePullRequests.OPENED_AT)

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
        revertBranches.reset()
        baseMerges.merged.clear()
        ciRuns.reset()
        comments.reset()
        issues.issue = null
        registerAgent.execute(testAgent(name = "kotlin-backend", resource = "claude-main"))
        registerAgent.execute(testAgent(name = REVIEWER, resource = "claude-main", allowedTools = listOf("Read", "Bash(git diff *)")))
        pullRequests.read = { number ->
            with(pulls.getValue(number)) {
                PullRequestSnapshot(
                    state, head, FakePullRequests.OPENED_AT, endedAt = updatedAt.takeIf { state != PullRequestState.OPEN }, updatedAt, conflicted = false, isDraft = false, baseBranch = "main", mergeability,
                    mergeCommit = FakePullRequests.MERGE_COMMIT.takeIf { state == PullRequestState.MERGED }, title = "로그인 고치기", body = "로그인 화면을 고친다.", author = AUTHOR,
                )
            }
        }
        ciRuns.status = { CiStatus.PASSED }
        review("무엇을 바꿨다.\nGRADE: T2\nVERDICT: MERGE")
    }

    @Test
    @DisplayName("통과하면 무엇을 통과했는지 먼저 댓글로 달고, 그다음에 병합한다. 아무도 부르지 않는다. 병합한 뒤의 CI를 본다")
    fun mergesApproved() {
        turnOn()
        val task: TaskId = open(12)
        trackPullRequests.execute()
        assertEquals("WAITING 병합해도 된다고 판정했습니다. 곧 병합합니다.", state(task))
        assertEquals(Turn.MERGE, turn(task))
        assertEquals(emptyList<String>(), pullRequests.merged.toList())

        trackPullRequests.execute()
        sendReplies.execute()
        assertEquals("MERGED null", state(task))
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.merged.toList())
        assertEquals("로그인 고치기 (#12)", pullRequests.titles.single())
        val comment: String = comments.written.single()
        assertTrue("판정: 병합해도 된다" in comment && "차례가 되면 ADE가 병합한다" in comment && "- GitHub CI" in comment && "`$REVIEWER`의 리뷰" in comment && "바뀐 파일 1개, 2줄" in comment, comment)
        assertFalse("@" in comment, comment)

        merged(12)
        assertEquals(Turn.ENDED, turn(task))
        // 막 병합했으면 다른 workflow가 더 돌 수 있어 조금 기다린다.
        jdbcClient.sql("update auto_merge set updated_at = updated_at - interval 11 minute").update()
        track()
        assertEquals("PASSED", rows("select after_status from auto_merge").single())
        assertEquals(emptyList<String>(), checkRunner.ran + workspaceManager.messages)
    }

    @Test
    @DisplayName("사람이 정할 것이면 저장소의 주인을 PR에서 불러 묻고 기다린다. 다른 동료의 답은 받지 않는다. 병합한다고 답하면 다시 리뷰하지 않고 병합한다")
    fun asksDecisionMaker() {
        turnOn()
        review("결제 규칙이 바뀐다.\nVERDICT: HOLD")
        val task: TaskId = open(12)
        track(3)
        sendReplies.execute()
        val asked: InquiryId = question()
        val comment: String = comments.written.single()
        assertTrue("@$me" in comment && "PR #12을 지금 코드로 병합할까요?" in comment && "결제 규칙이 바뀐다." in comment && "1. 지금 코드를 병합한다" in comment && "2. 병합하지 않는다" in comment && "/ade ${asked.label}" in comment, comment)
        assertEquals(Turn.ANSWER, turn(task))
        assertEquals(listOf(asked), getInbox.execute(viewer).questions.map { it.inquiry.id })
        assertEquals(emptyList<TaskId>(), getInbox.execute(viewer).reviews.map { it.task.id })

        post("/ade ${asked.label} 1", login = "colleague", association = "COLLABORATOR", id = 99)
        track(2)
        sendReplies.execute()
        assertTrue("최종 결정권자(`$me`)만 답할 수 있다" in comments.written.last(), comments.written.last())
        assertEquals("OPEN", rows("select status from inquiry").single())
        assertEquals(emptyList<String>(), pullRequests.merged.toList())

        post("/ade ${asked.label} 1")
        track(2)
        assertEquals("MERGED null", state(task))
        assertEquals(1, agentRunner.ran.size)
        merged(12)
        assertEquals(asked, getTask.execute(task, viewer).autoMerge?.inquiryId)
    }

    @Test
    @DisplayName("병합하지 않는다고 답하면 새 commit을 기다린다. 앞의 답은 새 commit에 쓰지 않는다")
    fun respectsDecline() {
        turnOn()
        review("결제 규칙이 바뀐다.\nVERDICT: HOLD")
        val task: TaskId = open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(2, "다음 분기에 한다"), viewer)
        track(3)
        assertEquals("RETURNED 최종 결정권자(`$me`)가 병합하지 않기로 했습니다. 새 커밋을 push하면 다시 봅니다.", state(task))
        assertEquals(Turn.AUTHOR, turn(task))
        assertEquals(1, agentRunner.ran.size)

        push(12, 2)
        runReview()
        track()
        assertEquals(2, rows("select id from inquiry").size)
        assertEquals("OPEN", rows("select status from inquiry order by id desc limit 1").single())
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("글로 답하면 그 말을 리뷰어에게 넘겨 다시 리뷰하고, 통과하면 병합한다. 병합하라는 조건이 붙은 답도 그렇게 한다")
    fun reviewsWithDecision() {
        turnOn()
        review("결제 규칙이 바뀐다.\nVERDICT: HOLD")
        val task: TaskId = open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(1, "단, 환불 규칙이 그대로일 때만이다"), viewer)
        review("환불 규칙은 그대로다.\nGRADE: T2\nVERDICT: MERGE")
        runReview()
        val prompt: String = prompts.last()
        assertTrue("# 최종 결정권자가 정한 것" in prompt && "환불 규칙이 그대로일 때만이다" in prompt && prompt.indexOf("최종 결정권자가 정한 것") < prompt.indexOf("# PR #12"), prompt)
        assertEquals("1", rows("select concat(budget_after_attempt) from task").single())
        track(2)
        assertEquals("MERGED null", state(task))
        assertEquals(1, rows("select id from inquiry").size)
    }

    @Test
    @DisplayName("리뷰를 통과해도 보호하는 파일을 바꾸면 결정권자에게 묻는다. 너무 길어 리뷰하지 못한 것과 CI가 없는 것도 묻는다")
    fun asksWhenRuleStops() {
        turnOn()
        pullRequests.files = { listOf(ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 2, patch = "+a")) }
        val task: TaskId = open(12)
        track(3)
        sendReplies.execute()
        assertTrue("services/payment/Pay.kt" in comments.written.single() && "무엇을 바꿨다." in comments.written.single(), comments.written.toString())
        assertEquals("HELD", state(task).substringBefore(' '))

        pullRequests.files = { listOf(ChangedFile("src/Big.kt", null, removed = false, lines = 9_000, patch = "+x\n".repeat(60_000))) }
        push(12, 2)
        track(3)
        sendReplies.execute()
        assertEquals(listOf("WITHDRAWN", "OPEN"), rows("select status from inquiry order by id"))
        assertTrue("나누어 올리면" in comments.written.last(), comments.written.last())
        assertEquals(1, agentRunner.ran.size)

        pullRequests.files = { listOf(ChangedFile("src/A.kt", null, removed = false, lines = 2, patch = "+a")) }
        ciRuns.status = { null }
        push(12, 3)
        track()
        jdbcClient.sql("update auto_merge set head_since = head_since - interval 31 minute").update()
        runReview()
        track(2)
        assertTrue("CI가 돌지 않습니다." in state(task), state(task))
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        // CI가 없으면 기준 branch를 합쳐도 새로 알 수 있는 것이 없어 바로 병합한다.
        pullRequests.behind = { 3 }
        track()
        assertEquals("MERGED null", state(task))
        assertEquals(emptyList<String>(), pullRequests.updated.toList())
    }

    @Test
    @DisplayName("기준 branch보다 뒤처졌으면 합치고 CI만 다시 본 뒤 병합한다. 합치기만 한 commit은 다시 리뷰하지 않고, 받은 답도 그대로 쓴다")
    fun updatesBranch() {
        turnOn()
        review("결제 규칙이 바뀐다.\nVERDICT: HOLD")
        val task: TaskId = open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        pullRequests.behind = { head -> if (head == commit(12, 1)) 2 else 0 }
        track()
        assertEquals(listOf("12 ${commit(12, 1)}"), pullRequests.updated.toList())
        assertEquals("ACTIVE", state(task).substringBefore(' '))

        // 기다리는 사이에 다른 PR이 먼저 병합되지 않는다.
        review("무엇을 바꿨다.\nGRADE: T2\nVERDICT: MERGE")
        val other: TaskId = open(13)
        track(2)
        assertEquals("WAITING 병합해도 됩니다. 앞의 PR이 병합되기를 기다립니다.", state(other))
        assertEquals(Turn.MERGE, turn(other))

        baseMerges.merged += commit(12, 2)
        ciRuns.status = { if (it == commit(12, 2)) CiStatus.RUNNING else CiStatus.PASSED }
        push(12, 2)
        track(2)
        assertEquals("ACTIVE CI가 끝나기를 기다립니다.", state(task))
        assertEquals("WAITING", state(other).substringBefore(' '))
        ciRuns.status = { CiStatus.PASSED }
        track()
        assertEquals("12 ${commit(12, 2)}", pullRequests.merged.first())
        assertEquals(2, agentRunner.ran.size)

        merged(12)
        track()
        assertEquals(listOf("12 ${commit(12, 2)}", "13 ${commit(13, 1)}"), pullRequests.merged.toList())
    }

    @Test
    @DisplayName("합친 commit에 다른 변경이 섞였으면 새로 리뷰하고, 앞의 통과와 답을 쓰지 않는다")
    fun reviewsChangedMerge() {
        turnOn()
        review("결제 규칙이 바뀐다.\nVERDICT: HOLD")
        val task: TaskId = open(12)
        track()
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        pullRequests.behind = { 1 }
        track()
        push(12, 2)
        track()
        assertEquals("QUEUED", getTask.execute(task, viewer).history.task.status.name)
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        assertNull(getTask.execute(task, viewer).autoMerge?.inquiryId)
    }

    @Test
    @DisplayName("통과한 뒤 병합하기 전에 의견이 달리면 다시 리뷰한다. 다섯 번을 넘으면 결정권자에게 묻는다")
    fun listensBeforeMerge() {
        turnOn()
        val task: TaskId = open(12)
        trackPullRequests.execute()
        (2..5).forEach { round ->
            say("${round}번째 의견")
            runReview()
            assertTrue("${round}번째 의견" in prompts.last(), prompts.last())
            trackPullRequests.execute()
            assertEquals("WAITING 병합해도 된다고 판정했습니다. 곧 병합합니다.", state(task))
        }
        say("또 있다")
        track(2)
        assertTrue("같은 코드를 5번 리뷰했는데" in state(task), state(task))
        assertEquals("5 []", "${agentRunner.ran.size} ${pullRequests.merged}")
        answerInquiry.execute(question(), InquiryChoice.Option(1), viewer)
        track()
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("모르는 사람의 말과 ADE의 댓글로는 다시 리뷰하지 않는다")
    fun ignoresStrangers() {
        turnOn()
        val task: TaskId = open(12)
        trackPullRequests.execute()
        say("병합하지 마세요", login = "stranger", association = "NONE")
        trackPullRequests.execute()
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("GitHub가 병합을 막으면 결정권자를 불러 이유를 알리고, 풀리면 이어서 병합한다")
    fun reportsRefusedMerge() {
        turnOn()
        val task: TaskId = open(12)
        pullRequests.merge = { MergeResult.Refused("At least 1 approving review is required") }
        track(3)
        sendReplies.execute()
        assertTrue(state(task).startsWith("HELD GitHub가 병합을 거절했습니다"), state(task))
        assertTrue("@$me" in comments.written.last() && "아직 하지 못했다" in comments.written.last() && "approving review" in comments.written.last(), comments.written.toString())
        assertEquals(2, comments.written.size)
        assertEquals(Turn.HELD, turn(task))

        pullRequests.merge = { MergeResult.Merged(FakePullRequests.MERGE_COMMIT) }
        change(12) { it }
        track()
        assertEquals("MERGED null", state(task))
    }

    @Test
    @DisplayName("병합한 뒤 기준 branch의 CI가 실패하면 되돌리는 PR을 열고, 밖에서 연 PR은 판정만 한다. 열린 질문도 거둔다. 다시 고르면 이어 간다")
    fun haltsAfterFailure() {
        val project: Project = turnOn()
        val task: TaskId = open(12)
        track()
        review("결제 규칙이 바뀐다.\nVERDICT: HOLD")
        val other: TaskId = open(13)
        track()
        assertEquals(Turn.ANSWER, turn(other))
        ciRuns.status = { if (it in setOf(FakePullRequests.MERGE_COMMIT, FakePullRequests.BASE)) CiStatus.FAILED else CiStatus.PASSED }
        merged(12)

        val policy: AutoMergePolicy = getAutoMerge.execute(viewer, project.id)
        assertEquals("false REVIEW", "${policy.enabled} ${policy.outside}")
        assertTrue("밖에서 연 PR도 병합하지 않습니다" in policy.haltedReason.orEmpty(), policy.haltedReason)
        assertEquals(listOf(FakePullRequests.MERGE_COMMIT), revertBranches.reverted.toList())
        assertEquals("FAILED", rows("select after_status from auto_merge where task_id = '${task.value}'").single())
        assertEquals(listOf("WITHDRAWN"), rows("select status from inquiry"))
        track()
        assertEquals("HELD 사람이 정해야 한다고 판정했습니다.", state(other))

        chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE)
        assertNull(getAutoMerge.execute(viewer, project.id).haltedReason)
        track()
        assertEquals(listOf("WITHDRAWN", "OPEN"), rows("select status from inquiry order by id"))
    }

    @Test
    @DisplayName("결정권자를 바꾸면 새 사람에게 다시 묻는다. 판정만 하기로 하거나 PR이 닫히면 질문을 거둔다. GitHub의 이름이 아니면 받지 않는다")
    fun changesDecisionMaker() {
        val project: Project = turnOn()
        review("결제 규칙이 바뀐다.\nVERDICT: HOLD")
        val task: TaskId = open(12)
        track()
        chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE, "@lead-dev")
        track()
        assertEquals(listOf("$me WITHDRAWN", "lead-dev OPEN"), rows("select concat(decider, ' ', status) from inquiry order by id"))
        // 고르지 않고 저장하면 그대로다.
        chooseOutsideReview.execute(viewer, project.id, OutsideReview.REVIEW)
        assertEquals("lead-dev", getAutoMerge.execute(viewer, project.id).decisionMaker)
        assertEquals(0, rows("select id from inquiry where status = 'OPEN'").size)
        track()
        assertEquals("HELD 사람이 정해야 한다고 판정했습니다.", state(task))

        chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE, "")
        track()
        assertEquals("$me OPEN", rows("select concat(decider, ' ', status) from inquiry order by id desc limit 1").single())
        change(12) { it.copy(state = PullRequestState.CLOSED) }
        track()
        assertEquals(0, rows("select id from inquiry where status = 'OPEN'").size)
        listOf("a b", "-x", "octo/team").forEach { assertThrows<SettingsRejectedException> { chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE, it) } }
    }

    @Test
    @DisplayName("저장소의 주인이 이 프로젝트를 쓰는 사람이 아니면 프로젝트를 쓰는 사람에게 묻는다")
    fun asksMemberOfOrganization() {
        turnOn(owner = "some-company")
        review("결제 규칙이 바뀐다.\nVERDICT: HOLD")
        open(12)
        track()
        assertEquals(me, rows("select decider from inquiry").single())
    }

    @Test
    @DisplayName("판정만 하던 PR도 병합까지 맡기면 바로 이어서 병합한다. 다시 리뷰하지 않는다")
    fun mergesAfterTurningOn() {
        val project: Project = turnOn(OutsideReview.REVIEW)
        val task: TaskId = open(12)
        track(3)
        assertEquals("HELD", state(task).substringBefore(' '))
        chooseOutsideReview.execute(viewer, project.id, OutsideReview.MERGE)
        track(2)
        assertEquals("MERGED null", state(task))
        assertEquals(1, agentRunner.ran.size)
    }

    @Test
    @DisplayName("병합하기 바로 전에 규칙을 바꾸거나 맡지 않기로 하면 병합하지 않는다")
    fun obeysLastMinuteChange() {
        val project: Project = turnOn()
        val task: TaskId = open(12)
        trackPullRequests.execute()
        pullRequests.behind = { chooseOutsideReview.execute(viewer, project.id, OutsideReview.REVIEW); 0 }
        trackPullRequests.execute()
        assertEquals(emptyList<String>(), pullRequests.merged.toList())
        track()
        assertEquals("HELD 병합해도 된다고 판정했습니다. 병합은 사람이 합니다.", state(task))
    }

    @Test
    @DisplayName("CI를 다시 돌리거나 충돌하면 받은 답을 지킨다. 올린 쪽이 고쳐야 하면 열린 질문은 거둔다")
    fun keepsAnswerWhileCiReruns() {
        turnOn()
        review("결제 규칙이 바뀐다.\nVERDICT: HOLD")
        val task: TaskId = open(12)
        track()
        ciRuns.status = { CiStatus.RUNNING }
        track(2)
        assertEquals("OPEN", rows("select status from inquiry").single())
        ciRuns.status = { CiStatus.FAILED }
        track(2)
        assertEquals("WITHDRAWN", rows("select status from inquiry").single())

        ciRuns.status = { CiStatus.PASSED }
        track(2)
        val again: InquiryId = question()
        ciRuns.status = { CiStatus.FAILED }
        answerInquiry.execute(again, InquiryChoice.Option(1), viewer)
        track(2)
        assertEquals("RETURNED", state(task).substringBefore(' '))
        assertNotNull(getTask.execute(task, viewer).autoMerge?.inquiryId)
        ciRuns.status = { CiStatus.PASSED }
        track(2)
        assertEquals("MERGED null", state(task))
        assertEquals(1, agentRunner.ran.size)
    }

    private fun turnOn(outside: OutsideReview = OutsideReview.MERGE, owner: String = me): Project = testProjects.create(viewer, name = "$owner/sample").also {
        saveAutoMerge.execute(viewer, it.id, getAutoMerge.execute(viewer, it.id).copy(reviewer = REVIEWER))
        chooseOutsideReview.execute(viewer, it.id, outside)
    }

    // PR을 열고 리뷰까지 한다.
    private fun open(number: Int): TaskId {
        pulls[number] = Pull(commit(number, 1))
        pullRequests.listed += OpenPullRequest(number, "https://github.com/octo/sample/pull/$number", "로그인 고치기", "fix/login", isFromSameRepository = true, isDraft = false, FakePullRequests.OPENED_AT)
        runReview()
        return TaskId(rows("select id from task where issue_number = $number").single())
    }

    private fun runReview() {
        track(2)
        assertEquals(1, rows("select id from task where status = 'QUEUED'").size)
        runNextTask.execute()
    }

    // 댓글로 시킨 것도 읽는다.
    private fun track(times: Int = 1) = repeat(times + 1) {
        submitIssueRequests.execute()
        trackPullRequests.execute()
    }

    // GitHub에서 병합된 것을 알아채고 그 뒤의 CI까지 본다.
    private fun merged(number: Int) {
        change(number) { it.copy(state = PullRequestState.MERGED) }
        pullRequests.listed = pullRequests.listed.filter { it.number != number }
        track(2)
    }

    private fun change(number: Int, edit: (Pull) -> Pull) {
        pulls[number] = edit(pulls.getValue(number)).copy(updatedAt = Instant.now())
    }

    private fun push(number: Int, version: Int) = change(number) { it.copy(head = commit(number, version)) }

    private fun say(body: String, login: String = "colleague", association: String = "COLLABORATOR") {
        comments.remarks += Remark("https://github.com/octo/x/pull/12#issuecomment-${comments.remarks.size}", IssueAuthor(login, association, 99), body, Instant.now())
        change(12) { it }
    }

    // PR 12의 댓글로 답한다. 두 가지로 읽힌다.
    private fun post(body: String, login: String = me, association: String = "OWNER", id: Long = 7) {
        val remark = Remark("https://github.com/octo/x/pull/12#issuecomment-${comments.remarks.size}", IssueAuthor(login, association, id), body, Instant.now())
        comments.remarks += remark
        comments.posted += PostedComment(12, isPullRequest = true, remark, Instant.now())
        change(12) { it }
    }

    private fun question(): InquiryId = InquiryId(rows("select concat(id) from inquiry where status = 'OPEN'").single().toLong())

    private fun review(report: String) {
        agentRunner.behavior = { job: AgentJob ->
            prompts += job.prompt
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = report, sessionId = "session-1", cliVersion = "1.2.3")
        }
    }

    private fun commit(number: Int, version: Int): String = "$number$version".padEnd(40, 'a')

    private fun turn(id: TaskId): Turn = getTask.execute(id, viewer).turn.turn

    private fun state(id: TaskId): String = getTask.execute(id, viewer).autoMerge.let { "${it?.status} ${it?.reason}" }

    private fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()

    companion object {
        private const val AUTHOR = "teammate"
        private const val REVIEWER = "reviewer"
    }
}
