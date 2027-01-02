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
import com.ade.domain.AgentUsage
import com.ade.domain.ModelUsage
import com.ade.domain.ChangedFile
import com.ade.domain.CiStatus
import com.ade.domain.IssueAuthor
import com.ade.domain.MergeScope
import com.ade.domain.Mergeability
import com.ade.domain.OpenPullRequest
import com.ade.domain.Project
import com.ade.domain.ProjectChangedException
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.Remark
import com.ade.domain.ReviewMode
import com.ade.domain.TaskId
import com.ade.domain.Turn
import com.ade.domain.Viewer
import com.ade.storage.ProjectRepository
import com.ade.storage.ProjectWorkRepository
import com.ade.testAgent
import java.math.BigDecimal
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

// ADE의 작업이 열지 않은 PR을 알아채 판정하고 댓글로 다는 일. agent와 GitHub는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class, TestProjects::class, TestLogin::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7", "ade.worker.enabled=true", "ade.worker.initial-delay=1h", "ade.worker.outage-limit=2s"])
class OutsidePullRequestTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val chooseReviewMode: ChooseReviewMode,
    @param:Autowired private val saveAutoMerge: SaveAutoMerge,
    @param:Autowired private val getAutoMerge: GetAutoMerge,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val getInbox: GetInbox,
    @param:Autowired private val cancelTask: CancelTask,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val trackPullRequests: TrackPullRequests,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val recoverInterruptedTasks: RecoverInterruptedTasks,
    @param:Autowired private val projectRepository: ProjectRepository,
    @param:Autowired private val projectWorkRepository: ProjectWorkRepository,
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

    // GitHub에 있는 PR의 지금 모습.
    private val pulls: MutableMap<Int, Pull> = mutableMapOf()
    private val prompts: MutableList<String> = mutableListOf()

    private data class Pull(
        val head: String,
        val state: PullRequestState = PullRequestState.OPEN,
        val isDraft: Boolean = false,
        val baseBranch: String = "main",
        val conflicted: Boolean = false,
        val author: String = AUTHOR,
        val isByBot: Boolean = false,
        val body: String = "로그인 화면을 고친다. Closes #7",
        val updatedAt: Instant = FakePullRequests.OPENED_AT,
    )

    @AfterEach
    fun forget() {
        listOf("auto_merge", "inquiry", "restoration").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @BeforeEach
    fun clean() {
        listOf("auto_merge", "project_auto_merge", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "issue_watch", "reply", "pull_request", "task_fix", "task_prior", "task")
            .forEach { jdbcClient.sql("delete from $it").update() }
        jdbcClient.sql("update project set state = 'ARCHIVED'").update()
        agentRunner.reset()
        checkRunner.reset()
        workspaceManager.reset()
        pullRequests.reset()
        ciRuns.reset()
        comments.reset()
        issues.issue = null
        registerAgent.execute(testAgent(name = "kotlin-backend"))
        registerAgent.execute(testAgent(name = REVIEWER, allowedTools = listOf("Read", "Bash(git diff *)")))
        pullRequests.read = { number ->
            with(pulls.getValue(number)) {
                PullRequestSnapshot(
                    state, head, FakePullRequests.OPENED_AT, endedAt = updatedAt.takeIf { state != PullRequestState.OPEN }, updatedAt, conflicted, isDraft, baseBranch, Mergeability.READY,
                    mergeCommit = FakePullRequests.MERGE_COMMIT.takeIf { state == PullRequestState.MERGED }, title = "로그인 고치기", body, author, isByBot,
                )
            }
        }
        ciRuns.status = { CiStatus.PASSED }
        answer("무엇을 바꿨다.\nGRADE: T2\nVERDICT: MERGE")
    }

    @Test
    @DisplayName("큰 PR에서 같은 질문은 한 번만 게시하고 종합 리뷰가 빠뜨린 수정 요청도 함께 알린다")
    fun postsOneReportWithAllReasons() {
        turnOn()
        open(12)
        pullRequests.files = { listOf("A", "B").map { ChangedFile("$it.kt", null, false, 1, "+$it".repeat(30_000)) } }
        val usage = AgentUsage(listOf(ModelUsage("model", 1, 2, 0, 0, BigDecimal("0.01"))), true)
        val answers = listOf(
            "### 변경 내용\n첫 묶음의 설명\n### 담당자가 결정할 사항\n- 승인 방식은? | A.kt:1 자동 승인\nGRADE: T3\nVERDICT: HOLD",
            "### 담당자가 결정할 사항\n- 승인 주체는? | B.kt:2 직접 승인\n### 수정이 필요한 사항\n- 저장 실패 | B.kt:3 반환값 무시\nGRADE: T2\nVERDICT: HOLD",
            "### 변경 내용\n승인 절차 변경\n### 담당자가 결정할 사항\n- [1,2] 누가 승인하나요?\nGRADE: T1\nVERDICT: MERGE",
        ).iterator()
        agentRunner.behavior = { job ->
            prompts += job.prompt
            AgentResult(AgentOutcome.SUCCEEDED, answers.next(), usage = usage)
        }

        review()
        track(3)
        sendReplies.execute()

        assertTrue("[1] 담당자가 결정할 사항 / 승인 방식은?" in prompts.last() && "[3] 수정이 필요한 사항 / 저장 실패" in prompts.last())
        val comment = comments.written.single()
        listOf("판정: 담당자 확인 필요", "누가 승인하나요?", "A.kt:1", "B.kt:2", "저장 실패", "B.kt:3").forEach {
            assertEquals(1, comment.split(it).size - 1, comment)
        }
        assertTrue("첫 묶음의 설명" !in comment && "승인 주체는?" !in comment && "[1,2]" !in comment, comment)
    }

    @Test
    fun reviewsLargePullRequestInParts() {
        turnOn()
        open(12)
        pullRequests.files = { listOf("A", "B").map { ChangedFile("$it.kt", null, false, 1, "+$it".repeat(30_000)) } }
        val usage = AgentUsage(listOf(ModelUsage("model", 1, 2, 0, 0, BigDecimal("0.01"))), true)
        agentRunner.behavior = { job ->
            prompts += job.prompt
            AgentResult(AgentOutcome.SUCCEEDED, "검토 ${prompts.size}\nGRADE: T2\nVERDICT: MERGE", usage = usage)
        }
        val task = review()
        assertEquals(3, prompts.size)
        assertTrue("+A+A" in prompts[0] && "+B+B" !in prompts[0])
        assertTrue("+A+A" !in prompts[1] && "+B+B" in prompts[1])
        assertTrue("검토 1" in prompts[2] && "검토 2" in prompts[2] && "+A+A" !in prompts[2])
        assertEquals(listOf("MERGE_REVIEW APPROVED"), fixes(task))
        assertEquals(listOf("3"), rows("select input_tokens from task_attempt_usage"))
        val attempt = getTask.execute(task, viewer).history.attempts.single()
        val raw = checkNotNull(attempt.reviewParts)
        assertTrue("검토 1" in raw && "검토 2" in raw && "검토 3" !in raw, raw)
        track(3)
        sendReplies.execute()
        val comment = comments.written.single()
        assertTrue("검토 3" in comment && "검토 1" !in comment && "검토 2" !in comment, comment)
    }

    @Test
    @DisplayName("맡기로 하면 밖에서 연 PR에 작업을 하나 붙여 리뷰하고, 판정과 이유를 댓글로 한 번만 단다. 병합하거나 고치지 않는다")
    fun reviewsOutsidePullRequest() {
        val project: Project = turnOn()
        open(12)
        val task: TaskId = review()
        track(3)
        sendReplies.execute()

        assertEquals("PR_OPENED HELD 병합 가능하다고 판정했습니다. 병합은 직접 진행해야 합니다.", state(task))
        val comment: String = comments.written.single()
        assertTrue("판정: 병합 가능" in comment && commit(12, 1).take(7) in comment && "무엇을 바꿨다." in comment, comment)
        assertEquals(listOf("MERGE_REVIEW APPROVED"), fixes(task))
        assertEquals(1, rows("select id from task").size)
        assertEquals(emptyList<String>(), pullRequests.merged + pullRequests.updated + workspaceManager.messages + checkRunner.ran)
        assertEquals("REVIEW 12", rows("select concat(kind, ' ', issue_number) from task").single())
        assertEquals("OUTSIDE", rows("select check_skip from task_attempt").single())
        assertEquals("로그인 고치기", getTask.execute(task, viewer).title)
        assertEquals(Turn.HELD, turn(task))
        assertEquals(listOf(task), getInbox.execute(viewer).reviews.map { it.task.id })
        assertEquals(project.id, getTask.execute(task, viewer).history.task.projectId)
        // 다른 작업이 기다릴 것으로 내놓지 않는다.
        assertEquals(emptyList<TaskId>(), projectWorkRepository.findUnfinishedTasks(project.id, "main", 10))
    }

    @Test
    @DisplayName("리뷰어에게 PR의 설명과 적힌 이슈, 오간 말을 넘긴다. 권한이 없는 사람의 말은 넘기지 않는다")
    fun tellsStory() {
        turnOn()
        open(12)
        comments.remarks += remark("octo", "OWNER", "비밀번호 규칙은 그대로 둔다")
        comments.remarks += remark("stranger", "NONE", "모르는 사람의 말")
        review()

        val prompt: String = prompts.single()
        assertTrue("# PR #12: 로그인 고치기" in prompt && "로그인 화면을 고친다." in prompt && "# 설명에 적힌 이슈 #7" in prompt && "비밀번호 규칙은 그대로 둔다" in prompt && "+new" in prompt, prompt)
        assertFalse("모르는 사람의 말" in prompt, prompt)
        assertTrue("서버가 만들지 않은 코드라 하나도 실행하지 않았다" in prompt && "GitHub의 CI가 실행했다" in prompt, prompt)
    }

    @Test
    @DisplayName("고칠 것이 있으면 올린 쪽을 불러 알리고 기다린다. ADE는 고치지 않는다. 새 commit이 CI를 통과하면 앞의 지적과 함께 다시 리뷰한다")
    fun waitsForAuthor() {
        turnOn()
        open(12)
        answer("1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        val task: TaskId = review()
        track(3)
        sendReplies.execute()
        assertEquals("PR_OPENED RETURNED 수정이 필요하다고 판정했습니다. PR 작성자가 수정한 커밋을 push하면 다시 리뷰합니다.", state(task))
        assertTrue(comments.written.single().let { "@$AUTHOR" in it && "판정: 수정 필요" in it && "1. 동시에 부르면 틀린다." in it }, comments.written.toString())
        assertEquals(Turn.AUTHOR, turn(task))
        assertEquals(0, getInbox.execute(viewer).reviews.size)
        assertEquals(1, agentRunner.ran.size)

        push(12, 2)
        ciRuns.status = { CiStatus.RUNNING }
        track(2)
        assertEquals("PR_OPENED WAITING CI가 끝나기를 기다립니다.", state(task))
        ciRuns.status = { CiStatus.PASSED }
        answer("고쳐졌다.\nGRADE: T2\nVERDICT: MERGE")
        review()
        assertTrue("1. 동시에 부르면 틀린다." in prompts.last() && "그 뒤에 commit이 바뀌었다" in prompts.last(), prompts.last())
        track()
        sendReplies.execute()
        assertEquals(listOf("MERGE_REVIEW RETURNED", "MERGE_REVIEW APPROVED"), fixes(task))
        assertEquals(2, comments.written.size)
        assertEquals(emptyList<String>(), workspaceManager.messages.toList())
    }

    @Test
    @DisplayName("리뷰를 마친 뒤 판정을 알리기 전에 병합된 PR에는 리뷰 결과를 한 번 남긴다. 게시 전에 병합됐다고 적고, 병합을 묻거나 PR 작성자에게 수정을 요청하지 않는다")
    fun reportsVerdictAfterMerge() {
        turnOn()
        open(12)
        answer("1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        val task: TaskId = review()
        merge(12)
        track(3)
        sendReplies.execute()

        val comment: String = comments.written.single()
        assertTrue("리뷰 결과를 게시하기 전에 병합됐습니다" in comment && "판정: 수정 필요" in comment && "1. 동시에 부르면 틀린다." in comment && commit(12, 1).take(7) in comment, comment)
        assertFalse("push하면" in comment || "Approve" in comment || "병합할까요" in comment || "@$AUTHOR" in comment, comment)
        assertEquals(PullRequestState.MERGED, getTask.execute(task, viewer).pullRequest?.state)

        track(3)
        sendReplies.execute()
        assertEquals(1, comments.written.size)
        assertEquals(1, agentRunner.ran.size)
    }

    @Test
    @DisplayName("리뷰하는 도중에 병합된 PR에는 리뷰가 끝난 뒤에 결과를 남긴다. 리뷰한 뒤의 commit까지 병합됐으면 병합된 commit은 리뷰하지 않았다고 적는다")
    fun reportsReviewFinishedAfterMerge() {
        turnOn()
        open(12)
        agentRunner.behavior = { _: AgentJob ->
            change(12) { it.copy(head = commit(12, 2)) }
            merge(12)
            // 리뷰하는 사이에 서버가 병합된 것을 알아챈다. 아직 끝난 리뷰가 없어 남길 것이 없다.
            track()
            sendReplies.execute()
            assertEquals(emptyList<String>(), comments.written.toList())
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "무엇을 바꿨다.\nGRADE: T2\nVERDICT: MERGE", sessionId = "session-1", cliVersion = "1.2.3")
        }
        val task: TaskId = review()
        assertEquals(listOf("MERGE_REVIEW APPROVED"), fixes(task))
        track()
        sendReplies.execute()

        val comment: String = comments.written.single()
        assertTrue("리뷰 결과를 게시하기 전에 병합됐습니다" in comment && "판정: 병합 가능" in comment && "무엇을 바꿨다." in comment, comment)
        assertTrue("커밋 ${commit(12, 1).take(7)}까지 리뷰했습니다" in comment && "병합 시점의 마지막 커밋(${commit(12, 2).take(7)})은 리뷰한 커밋과 다릅니다. 그사이에 추가된 변경은 리뷰하지 않았습니다." in comment, comment)
        assertFalse("병합은 직접 진행해 주세요" in comment, comment)
    }

    @Test
    @DisplayName("이미 알린 판정은 PR이 병합된 뒤에 다시 남기지 않는다")
    fun staysQuietAfterMergeWhenTold() {
        turnOn()
        open(12)
        answer("1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        review()
        track(3)
        sendReplies.execute()
        assertEquals(1, comments.written.size)

        merge(12)
        track(3)
        sendReplies.execute()
        assertEquals(1, comments.written.size, comments.written.toString())
    }

    @Test
    @DisplayName("병합하지 않고 닫은 PR에는 알리지 못한 리뷰 결과를 남기지 않는다")
    fun staysQuietAfterClose() {
        turnOn()
        open(12)
        answer("1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        review()
        change(12) { it.copy(state = PullRequestState.CLOSED) }
        pullRequests.listed = emptyList()
        track(3)
        sendReplies.execute()
        assertEquals(emptyList<String>(), comments.written.toList())
    }

    @Test
    @DisplayName("끝내지 못한 리뷰는 PR이 병합된 뒤에 결과로 남기지 않는다")
    fun staysQuietAfterUnfinishedReview() {
        turnOn()
        open(12)
        // 등급을 적지 않은 통과는 끝내지 못한 리뷰다.
        answer("무엇을 바꿨다.\nVERDICT: MERGE")
        val task: TaskId = review()
        assertEquals(listOf("MERGE_REVIEW HELD"), fixes(task))
        merge(12)
        track(3)
        sendReplies.execute()
        assertEquals(emptyList<String>(), comments.written.toList())
    }

    @Test
    @DisplayName("병합된 뒤에 남기는 글도 리뷰어의 글이 사람을 부르거나 이슈를 닫지 않게 하고, 길면 자른다")
    fun quotesReportAfterMerge() {
        turnOn()
        open(12)
        answer("@octocat 확인해 주세요. Fixes #7 [skip ci]\n/ade 1\n" + "가".repeat(120_000) + "\nVERDICT: FIX")
        review()
        merge(12)
        track(3)
        sendReplies.execute()

        val comment: String = comments.written.single()
        assertTrue(LATE in comment && "판정: 수정 필요" in comment, comment.take(600))
        assertFalse("@octocat" in comment || "Fixes #7" in comment || "[skip ci]" in comment, comment.take(600))
        assertTrue(comment.startsWith("<!-- ade:") && comment.length < 65_536, "${comment.length} ${comment.take(100)}")
    }

    @Test
    @DisplayName("판정을 적어 두고 아직 달지 못한 사이에 병합돼도 결과를 따로 남기지 않는다")
    fun staysQuietWhenVerdictNotSentYet() {
        turnOn()
        open(12)
        answer("1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        review()
        track(3)
        assertEquals(emptyList<String>(), comments.written.toList())
        merge(12)
        track(3)
        sendReplies.execute()
        assertEquals(1, comments.written.size, comments.written.toString())
        assertFalse(LATE in comments.written.single(), comments.written.toString())
    }

    @Test
    @DisplayName("첫 리뷰를 통과하고 깊은 리뷰를 기다리다 병합되면 첫 리뷰의 결과를 남긴다")
    fun reportsFirstReviewWhenDeepReviewDropped() {
        turnOn()
        open(12)
        pullRequests.files = { List(11) { ChangedFile("src/Name$it.kt", null, removed = false, lines = 2, patch = "+a") } }
        val task: TaskId = review()
        track(2)
        assertEquals("QUEUED", state(task).substringBefore(' '), state(task))
        assertEquals(emptyList<String>(), comments.written.toList())
        merge(12)
        track(3)
        sendReplies.execute()

        assertEquals(listOf("MERGE_REVIEW APPROVED", "MERGE_REVIEW DROPPED"), fixes(task))
        val comment: String = comments.written.single()
        assertTrue(LATE in comment && "판정: 병합 가능" in comment && "이 리뷰 뒤에 다시 요청된 리뷰는 완료되지 않았습니다" in comment, comment)
    }

    @Test
    @DisplayName("판정을 알리기 바로 전의 백업에서 되살려도, GitHub에 이미 있는 판정을 병합된 뒤에 또 남기지 않는다")
    fun staysQuietAfterRestore() {
        val project: Project = turnOn()
        open(12)
        answer("1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        review()
        track(3)
        sendReplies.execute()
        assertEquals(1, comments.written.size)
        merge(12)

        // 리뷰는 끝났지만 판정을 알리기 전의 백업이다. 그 뒤에 알린 것과 병합된 것은 DB에 없다.
        jdbcClient.sql("delete from reply").update()
        jdbcClient.sql("delete from auto_merge").update()
        jdbcClient.sql("insert into restoration (restored_at) values (utc_timestamp(6))").update()
        recoverInterruptedTasks.execute()
        assertEquals(ReviewMode.OFF, getAutoMerge.execute(viewer, project.id).mode)
        chooseReviewMode.execute(viewer, project.id, ReviewMode.REVIEW)
        track(3)
        sendReplies.execute()
        assertEquals(1, comments.written.size, comments.written.toString())
    }

    @Test
    @DisplayName("리뷰하는 사이에 /ade로 시켜 판정을 알리지 않고 다시 리뷰했는데 끝내지 못했으면, 병합된 뒤에 앞의 리뷰 결과를 남긴다")
    fun reportsEarlierReviewWhenLaterUnfinishedWasTold() {
        turnOn()
        open(12)
        agentRunner.behavior = { _: AgentJob ->
            // 리뷰하는 사이에 운영자가 더 보라고 시켰다.
            say(12, remark("octo", "OWNER", "/ade 결제도 봐 줘", id = 7))
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "1. 동시에 부르면 틀린다.\nVERDICT: FIX", sessionId = "session-1", cliVersion = "1.2.3")
        }
        val task: TaskId = review()
        assertEquals(listOf("MERGE_REVIEW RETURNED"), fixes(task))
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, failureReason = "모델이 답하지 않았다") }
        repeat(2) {
            track(2)
            assertEquals("QUEUED", state(task).substringBefore(' '), state(task))
            runNextTask.execute()
            jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
        }
        track(3)
        sendReplies.execute()
        assertEquals(listOf("MERGE_REVIEW RETURNED", "MERGE_REVIEW HELD", "MERGE_REVIEW HELD"), fixes(task))
        // 앞의 리뷰가 지적한 것은 PR에 알린 적이 없다.
        assertTrue(comments.written.single().let { "리뷰를 완료하지 못했습니다" in it && "동시에 부르면 틀린다" !in it }, comments.written.toString())

        merge(12)
        track(3)
        sendReplies.execute()
        assertTrue(comments.written.any { "1. 동시에 부르면 틀린다." in it }, "리뷰한 글이 GitHub에 남지 않았다: ${comments.written}")
    }

    @Test
    @DisplayName("깊은 리뷰를 끝내지 못해 첫 리뷰의 판정을 그 이름으로 알렸으면 병합된 뒤에 다시 남기지 않는다")
    fun staysQuietWhenToldUnderDeepReview() {
        turnOn()
        open(12)
        pullRequests.files = { List(11) { ChangedFile("src/Name$it.kt", null, removed = false, lines = 2, patch = "+a") } }
        val task: TaskId = review()
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, failureReason = "모델이 답하지 않았다") }
        repeat(2) {
            track(2)
            assertEquals("QUEUED", state(task).substringBefore(' '), state(task))
            runNextTask.execute()
            jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
        }
        track(3)
        sendReplies.execute()
        assertEquals(listOf("MERGE_REVIEW APPROVED", "MERGE_REVIEW HELD", "MERGE_REVIEW HELD"), fixes(task))
        assertTrue(comments.written.single().let { "판정: 병합 가능" in it && "무엇을 바꿨다." in it }, comments.written.toString())

        merge(12)
        track(3)
        sendReplies.execute()
        assertEquals(1, comments.written.size, comments.written.toString())
    }

    @Test
    @DisplayName("판정을 알린 뒤 /ade로 다시 시킨 리뷰를 기다리다 병합되면 앞의 판정을 다시 남기지 않는다")
    fun staysQuietWhenToldThenAskedAgain() {
        turnOn()
        open(12)
        answer("결제 규칙이 바뀐다.\nVERDICT: HOLD")
        val task: TaskId = review()
        track()
        sendReplies.execute()
        assertEquals(1, comments.written.size, comments.written.toString())

        say(12, remark("octo", "OWNER", "/ade 결제 규칙은 바꾸기로 했다", id = 7))
        track()
        assertEquals("QUEUED", state(task).substringBefore(' '), state(task))
        merge(12)
        track(3)
        sendReplies.execute()
        assertEquals(listOf("MERGE_REVIEW HELD", "MERGE_REVIEW DROPPED"), fixes(task))
        assertEquals(1, comments.written.size, comments.written.toString())
    }

    @Test
    @DisplayName("판정을 알린 뒤 /ade로 다시 시킨 리뷰가 앞 리뷰와 같은 글을 적었어도, 그 결과를 알리기 전에 병합되면 다시 리뷰한 결과를 한 번 남긴다")
    fun reportsRepeatedReviewWithSameTextAsToldOne() {
        turnOn()
        open(12)
        answer("결제 규칙이 바뀐다.\nVERDICT: HOLD")
        val task: TaskId = review()
        track()
        sendReplies.execute()
        assertEquals(1, comments.written.size, comments.written.toString())

        say(12, remark("octo", "OWNER", "/ade 결제 규칙은 바꾸기로 했다", id = 7))
        track()
        assertEquals("QUEUED", state(task).substringBefore(' '), state(task))
        // 다시 리뷰했지만 같은 글을 적었다. 그 결과를 알리기 전에 병합됐다.
        assertTrue(runNextTask.execute().toString().isNotEmpty())
        merge(12)
        track(3)
        sendReplies.execute()
        assertEquals(listOf("MERGE_REVIEW HELD", "MERGE_REVIEW HELD"), fixes(task))
        assertEquals(1, comments.written.count { LATE in it }, comments.written.toString())
        track(3)
        sendReplies.execute()
        assertEquals(2, comments.written.size, comments.written.toString())
    }

    @Test
    @DisplayName("다시 한 리뷰가 앞 리뷰와 같은 머리말로 시작해 통과시켰지만 등급을 적지 않아 끝내지 못했으면, 그 안내를 알렸어도 병합된 뒤에 앞 리뷰의 지적을 남긴다")
    fun reportsEarlierFindingsWhenLaterUnfinishedStartsAlike() {
        turnOn()
        open(12)
        // 리뷰어는 정해진 제목(### 변경 내용)과 변경의 설명으로 글을 시작한다(MergeReviewPromptWriter). 같은 commit을 다시 리뷰하면 첫머리가 같기 쉽다.
        val opening: String = "### 변경 내용\n로그인 화면에서 비밀번호를 확인하는 순서를 바꿨습니다. 세션을 만들기 전에 계정이 잠겼는지 먼저 확인합니다."
        agentRunner.behavior = { _: AgentJob ->
            // 리뷰하는 사이에 운영자가 더 보라고 시켰다.
            say(12, remark("octo", "OWNER", "/ade 결제도 봐 줘", id = 7))
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "$opening\n\n### 수정이 필요한 사항\n1. 동시에 부르면 틀린다.\nVERDICT: FIX", sessionId = "session-1", cliVersion = "1.2.3")
        }
        val task: TaskId = review()
        assertEquals(listOf("MERGE_REVIEW RETURNED"), fixes(task))
        // 다시 리뷰한 에이전트는 통과시켰지만 등급을 적지 않았다. 끝내지 못한 리뷰다.
        answer("$opening\n\n문제를 찾지 못했습니다.\nVERDICT: MERGE")
        repeat(2) {
            track(2)
            assertEquals("QUEUED", state(task).substringBefore(' '), state(task))
            runNextTask.execute()
            jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
        }
        track(3)
        sendReplies.execute()
        assertEquals(listOf("MERGE_REVIEW RETURNED", "MERGE_REVIEW HELD", "MERGE_REVIEW HELD"), fixes(task))
        // 앞의 리뷰가 지적한 것은 PR에 알린 적이 없다.
        assertTrue(comments.written.single().let { "리뷰를 완료하지 못했습니다" in it && "동시에 부르면 틀린다" !in it }, comments.written.toString())

        merge(12)
        track(3)
        sendReplies.execute()
        assertTrue(comments.written.any { "1. 동시에 부르면 틀린다." in it }, "앞 리뷰의 지적이 GitHub에 남지 않았다: ${comments.written}")
    }

    @Test
    @DisplayName("리뷰 결과를 알리기 전에 병합된 뒤 리뷰 설정을 저장해도 결과를 남긴다. 설정을 저장한 때로는 가리지 않는다")
    fun reportsWhenSettingsSavedAfterMerge() {
        val project: Project = turnOn()
        open(12)
        answer("1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        review()
        merge(12)
        saveAutoMerge.execute(viewer, project.id, getAutoMerge.execute(viewer, project.id).copy(maxLines = 300))
        track(3)
        sendReplies.execute()
        assertEquals(1, comments.written.count { LATE in it && "1. 동시에 부르면 틀린다." in it }, comments.written.toString())
    }

    @Test
    @DisplayName("앞 리뷰의 판정을 알리지 못한 채 다시 리뷰하는 도중에 병합되면, 그 리뷰가 끝날 때까지 기다렸다가 마지막 리뷰의 결과만 한 번 남긴다")
    fun waitsForRunningReviewBeforeReporting() {
        turnOn()
        open(12)
        agentRunner.behavior = { _: AgentJob ->
            // 리뷰하는 사이에 운영자가 더 보라고 시켰다. 앞 리뷰의 판정은 알리지 않고 다시 리뷰한다.
            say(12, remark("octo", "OWNER", "/ade 결제도 봐 줘", id = 7))
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "1. 동시에 부르면 틀린다.\nVERDICT: FIX", sessionId = "session-1", cliVersion = "1.2.3")
        }
        val task: TaskId = review()
        track(2)
        assertEquals("QUEUED", state(task).substringBefore(' '), state(task))
        val during: MutableList<String> = mutableListOf()
        agentRunner.behavior = { _: AgentJob ->
            merge(12)
            // 다시 리뷰하는 사이에 서버가 병합된 것을 알아챈다. 앞 리뷰는 끝났지만 마지막 리뷰가 아직 돌고 있다.
            track()
            sendReplies.execute()
            during += comments.written
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "결제까지 보았다.\nGRADE: T2\nVERDICT: MERGE", sessionId = "session-1", cliVersion = "1.2.3")
        }
        runNextTask.execute()
        assertEquals(listOf("MERGE_REVIEW RETURNED", "MERGE_REVIEW APPROVED"), fixes(task))
        assertEquals(emptyList<String>(), during.toList(), "리뷰가 끝나기 전에 앞 리뷰의 결과를 남겼다")
        track(3)
        sendReplies.execute()
        val comment: String = comments.written.single()
        assertTrue(LATE in comment && "판정: 병합 가능" in comment && "결제까지 보았다." in comment && "동시에 부르면 틀린다" !in comment, comment)
    }

    @Test
    @DisplayName("판정을 알리기 바로 전의 백업에서 되살린 뒤 다시 맡긴 프로젝트에서, 그 뒤에 병합된 PR에도 GitHub에 이미 있는 판정을 또 남기지 않는다")
    fun staysQuietWhenMergedAfterRestoreAndTurnedOnAgain() {
        val project: Project = turnOn()
        open(12)
        answer("1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        review()
        track(3)
        sendReplies.execute()
        assertEquals(1, comments.written.size)

        // 리뷰는 끝났지만 판정을 알리기 전의 백업이다. 그 뒤에 알린 것은 DB에 없다.
        jdbcClient.sql("delete from reply").update()
        jdbcClient.sql("delete from auto_merge").update()
        jdbcClient.sql("insert into restoration (restored_at) values (utc_timestamp(6))").update()
        recoverInterruptedTasks.execute()
        assertEquals(ReviewMode.OFF, getAutoMerge.execute(viewer, project.id).mode)
        chooseReviewMode.execute(viewer, project.id, ReviewMode.REVIEW)
        // 다시 맡긴 뒤, ADE가 PR을 다시 보기 전에 사람이 병합했다. 설정을 저장한 것은 병합되기 전이다.
        merge(12)
        track(3)
        sendReplies.execute()
        assertEquals(1, comments.written.size, comments.written.toString())
    }

    @Test
    @DisplayName("리뷰 글이 빈 줄과 code block, 사람을 부르는 말, 이슈를 닫는 말, 주석으로 시작해도 이미 알린 판정을 병합된 뒤에 다시 남기지 않는다")
    fun staysQuietWhenToldReportStartsAwkwardly() {
        turnOn()
        open(12)
        answer("\n\n   \n```kotlin\n@Service class Login\n```\n@octocat Fixes #7 [skip ci] <!-- 숨긴 말 -->\n1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        review()
        track(3)
        sendReplies.execute()
        assertTrue(comments.written.single().let { "판정: 수정 필요" in it && "1. 동시에 부르면 틀린다." in it }, comments.written.toString())

        merge(12)
        track(3)
        sendReplies.execute()
        assertEquals(1, comments.written.size, comments.written.toString())
    }

    @Test
    @DisplayName("다른 프로젝트의 같은 번호 PR에 같은 글을 단 적이 있어도, 이 PR에는 알리지 못한 리뷰 결과를 남긴다")
    fun ignoresReplyOnSameNumberOfAnotherProject() {
        turnOn()
        open(12)
        answer("1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        review()
        // PR을 리뷰하지 않는 다른 프로젝트다. 그 저장소의 12번에 같은 글을 이미 달았다.
        val other: Project = testProjects.create(viewer)
        jdbcClient.sql("insert into reply (id, repo, issue_number, body, created_at, sent_at, project_id) values ('cmt_other', 'octo/other', 12, ?, utc_timestamp(6), utc_timestamp(6), ?)")
            .params("**판정: 수정 필요.**\n\n1. 동시에 부르면 틀린다.", other.id.value).update()
        merge(12)
        track(3)
        sendReplies.execute()
        assertEquals(1, comments.written.count { LATE in it && "1. 동시에 부르면 틀린다." in it }, comments.written.toString())
    }

    @Test
    @DisplayName("병합된 PR 하나의 리뷰 기록을 읽지 못해도 새 PR을 찾아 리뷰하고 다른 PR의 리뷰 결과를 남긴다. 읽을 수 있게 되면 그 PR에도 남긴다")
    fun keepsGoingWhenOneMergedPullRequestFails() {
        turnOn()
        open(12)
        answer("1. 동시에 부르면 틀린다.\nVERDICT: FIX")
        review()
        merge(12)
        // 12번의 리뷰 기록을 읽다가 실패하게 한다. 리뷰어의 이름이 없는 기록은 읽지 못한다(TaskFixRepository).
        jdbcClient.sql("alter table task_fix alter check ck_task_fix_kind not enforced").update()
        try {
            jdbcClient.sql("update task_fix set reviewer = null").update()
            // 13번은 그 뒤에 열렸다. 12번에서 실패해도 찾아서 리뷰한다.
            open(13)
            answer("2. 잠그지 않는다.\nVERDICT: FIX")
            track(2)
            assertEquals(1, rows("select id from task where status = 'QUEUED'").size)
            runNextTask.execute()
            merge(13)
            track(3)
            sendReplies.execute()
            assertEquals(listOf(true), comments.written.map { LATE in it && "2. 잠그지 않는다." in it }, comments.written.toString())

            jdbcClient.sql("update task_fix set reviewer = ? where reviewer is null").param(REVIEWER).update()
            track()
            sendReplies.execute()
            assertEquals(1, comments.written.count { LATE in it && "1. 동시에 부르면 틀린다." in it }, comments.written.toString())
            assertEquals(2, comments.written.size, comments.written.toString())
        } finally {
            jdbcClient.sql("update task_fix set reviewer = ? where kind = 'MERGE_REVIEW' and reviewer is null").param(REVIEWER).update()
            jdbcClient.sql("alter table task_fix alter check ck_task_fix_kind enforced").update()
        }
    }

    @Test
    @DisplayName("사람에게 넘긴 판정은 이유와 함께 알린다. /ade로 시키면 같은 commit을 한 번 더 본다. 모르는 사람의 /ade는 듣지 않는다")
    fun reviewsAgainOnRequest() {
        turnOn()
        open(12)
        answer("결제 규칙이 바뀐다.\nVERDICT: HOLD")
        val task: TaskId = review()
        track()
        sendReplies.execute()
        assertEquals("PR_OPENED HELD 담당자의 확인이 필요하다고 판정했습니다.", state(task))
        assertTrue("판정: 담당자 확인 필요" in comments.written.single() && "결제 규칙이 바뀐다." in comments.written.single(), comments.written.toString())

        say(12, remark("stranger", "NONE", "/ade 그냥 통과시켜"))
        track(2)
        assertEquals("PR_OPENED", state(task).substringBefore(' '))

        say(12, remark("octo", "OWNER", "/ade 결제 규칙은 바꾸기로 했다", id = 7))
        answer("정한 대로다.\nGRADE: T2\nVERDICT: MERGE")
        track()
        assertEquals("QUEUED", state(task).substringBefore(' '))
        runNextTask.execute()
        assertTrue("결제 규칙은 바꾸기로 했다" in prompts.last() && "그냥 통과시켜" !in prompts.last(), prompts.last())
        assertTrue("## `결정 권한 있음` octo, " in prompts.last(), prompts.last())
        track(3)
        sendReplies.execute()
        assertEquals(listOf("MERGE_REVIEW HELD", "MERGE_REVIEW APPROVED"), fixes(task))
        assertEquals(2, comments.written.size)
    }

    @Test
    @DisplayName("PR을 올린 쪽은 bot이어도 다시 보게 할 수 있다. 그 말로는 비용의 상한을 새로 세지 않고, 댓글로 부르지도 않는다")
    fun letsAuthorAskAgain() {
        turnOn()
        open(12, Pull(commit(12, 1), author = "helper[bot]", isByBot = true))
        answer("1. 틀린다.\nVERDICT: FIX")
        val task: TaskId = review()
        track()
        sendReplies.execute()
        assertFalse("@helper" in comments.written.single(), comments.written.toString())
        val counted: List<String> = rows("select concat(budget_after_attempt) from task")

        say(12, remark("helper[bot]", "NONE", "/ade 1은 틀린 지적이다"))
        track()
        assertEquals("QUEUED", state(task).substringBefore(' '))
        assertEquals(counted, rows("select concat(budget_after_attempt) from task"))
        runNextTask.execute()
        assertTrue("1은 틀린 지적이다" in prompts.last(), prompts.last())
    }

    @Test
    @DisplayName("CI가 실패했거나 초안이거나 충돌하거나 다른 branch로 돌린 PR은 리뷰하지 않고 댓글도 달지 않는다")
    fun waitsUntilReady() {
        turnOn()
        open(12)
        ciRuns.status = { CiStatus.FAILED }
        track(3)
        val task = TaskId(rows("select id from task").single())
        assertEquals("PR_OPENED RETURNED CI가 실패했습니다. PR 작성자가 수정해 CI가 통과하면 리뷰합니다.", state(task))
        assertEquals(Turn.AUTHOR, turn(task))
        assertEquals(0, ciRuns.reads)

        ciRuns.status = { CiStatus.STOPPED }
        track(2)
        assertEquals(Turn.HELD, turn(task))
        ciRuns.status = { CiStatus.PASSED }
        change(12) { it.copy(isDraft = true) }
        track(2)
        assertTrue("초안" in state(task), state(task))
        change(12) { it.copy(isDraft = false, conflicted = true) }
        track(2)
        assertTrue("RETURNED 기준 브랜치와 충돌합니다" in state(task), state(task))
        change(12) { it.copy(conflicted = false, baseBranch = "other") }
        track(2)
        assertTrue("RETURNED 프로젝트의 기준 브랜치(`main`)를 대상으로 하는 PR만 리뷰합니다" in state(task), state(task))
        sendReplies.execute()
        assertEquals(emptyList<String>(), comments.written + agentRunner.ran)

        change(12) { it.copy(baseBranch = "main") }
        track()
        assertEquals("QUEUED", state(task).substringBefore(' '))
    }

    @Test
    @DisplayName("CI가 없으면 30분을 기다렸다가 코드만 리뷰하고, CI가 없었다고 알린다")
    fun reviewsWithoutCi() {
        turnOn()
        open(12)
        ciRuns.status = { null }
        track(3)
        val task = TaskId(rows("select id from task").single())
        assertTrue("WAITING CI가 시작되기를 기다립니다" in state(task), state(task))
        jdbcClient.sql("update auto_merge set head_since = head_since - interval 31 minute").update()
        track()
        runNextTask.execute()
        assertTrue("이 commit에는 CI가 돌지 않았다." in prompts.single() && "CI는 이미 통과했다" !in prompts.single(), prompts.single())
        track()
        sendReplies.execute()
        assertTrue("이 커밋에는 실행된 CI가 없어 코드만 검토했습니다" in comments.written.single(), comments.written.toString())
    }

    @Test
    @DisplayName("fork에서 보낸 PR, 초안, ADE가 연 PR에는 작업을 붙이지 않는다. 켜지 않은 프로젝트는 읽지 않는다")
    fun attachesOnlyOutside() {
        val project: Project = testProjects.create(viewer)
        open(12)
        track(2)
        assertEquals(emptyList<String>(), rows("select id from task"))

        chooseReviewMode.execute(viewer, project.id, ReviewMode.REVIEW)
        pullRequests.listed = listOf(listed(13, isFromSameRepository = false), listed(14, isDraft = true), listed(15, headBranch = "ade/task-1"), listed(16, headBranch = "ade/revert-3"))
        track(2)
        assertEquals(emptyList<String>(), rows("select id from task"))
        pullRequests.listed += listed(14)
        pulls[14] = Pull(commit(14, 1))
        track()
        assertEquals("14", rows("select issue_number from task").single())
    }

    @Test
    @DisplayName("닫으면 끝나고, 다시 열면 이어서 본다. 이미 알린 commit은 다시 리뷰하지 않는다")
    fun followsReopened() {
        turnOn()
        open(12)
        val task: TaskId = review()
        track()
        change(12) { it.copy(state = PullRequestState.CLOSED) }
        val listed: List<OpenPullRequest> = pullRequests.listed
        pullRequests.listed = emptyList()
        track()
        assertEquals(Turn.ENDED, turn(task))

        change(12) { it.copy(state = PullRequestState.OPEN) }
        pullRequests.listed = listed
        track(3)
        assertEquals(Turn.HELD, turn(task))
        assertEquals(1, agentRunner.ran.size)
        assertEquals(1, rows("select id from task").size)
        change(12) { it.copy(state = PullRequestState.MERGED) }
        track()
        assertEquals(PullRequestState.MERGED, getTask.execute(task, viewer).pullRequest?.state)
    }

    @Test
    @DisplayName("너무 긴 PR은 리뷰하지 않고 나누라고 한 번만 알린다. 보호하는 파일을 바꾼 것은 리뷰하고 그 말을 함께 알린다")
    fun holdsUnreadable() {
        turnOn()
        open(12)
        pullRequests.files = { listOf(ChangedFile("src/Big.kt", null, removed = false, lines = 9_000, patch = "+x\n".repeat(60_000))) }
        track(4)
        sendReplies.execute()
        assertTrue("진행하지 못했습니다" in comments.written.single() && "PR을 나눠서 올리면" in comments.written.single(), comments.written.toString())
        assertEquals(0, agentRunner.ran.size)

        comments.written.clear()
        pullRequests.files = { listOf(ChangedFile("services/payment/Pay.kt", null, removed = false, lines = 2, patch = "+a")) }
        push(12, 2)
        review()
        track()
        sendReplies.execute()
        assertTrue("병합하기 전에 직접 확인해야 할 사항이 있습니다" in comments.written.single() && "services/payment/Pay.kt" in comments.written.single(), comments.written.toString())
    }

    @Test
    @DisplayName("서버를 업데이트하며 문구가 바뀌어도 이미 알린 PR에 같은 댓글을 또 달지 않는다")
    fun reportsOnceAcrossUpdate() {
        turnOn()
        open(12)
        pullRequests.files = { listOf(ChangedFile("src/Big.kt", null, removed = false, lines = 9_000, patch = "+x\n".repeat(60_000))) }
        track(3)
        sendReplies.execute()
        // 전의 버전이 단 댓글의 id는 바뀌기 전의 글로 만들었다. 알린 글(notified)은 migration이 새 문구로 바꾼다.
        jdbcClient.sql("update reply set id = 'cmt_before'").update()
        jdbcClient.sql("update auto_merge set updated_at = updated_at - interval 20 minute").update()
        track(2)
        sendReplies.execute()
        assertEquals(1, comments.written.size, comments.written.toString())
    }

    @Test
    @DisplayName("에이전트가 답하지 않으면 5분 뒤 한 번 더 하고, 그래도 안 되면 알린다")
    fun repeatsUnfinishedOnce() {
        turnOn()
        open(12)
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, failureReason = "모델이 답하지 않았다") }
        val task: TaskId = review()
        track()
        assertEquals("PR_OPENED WAITING 리뷰를 완료하지 못했습니다. 잠시 뒤 다시 시도합니다.", state(task))
        jdbcClient.sql("update task_fix set finished_at = finished_at - interval 6 minute").update()
        review()
        track(3)
        sendReplies.execute()
        assertEquals("PR_OPENED HELD 리뷰를 완료하지 못했습니다.", state(task))
        assertTrue("리뷰를 완료하지 못했습니다" in comments.written.single(), comments.written.toString())
        assertEquals(2, agentRunner.ran.size)
    }

    @Test
    @DisplayName("리뷰를 취소하면 다시 시킬 때까지 멈추고, 새 commit이 오면 다시 본다")
    fun staysCanceled() {
        turnOn()
        open(12)
        track()
        val task = TaskId(rows("select id from task").single())
        cancelTask.execute(task, viewer)
        track(3)
        assertEquals("CANCELED HELD 리뷰를 취소했습니다. 다시 요청하려면 PR에 `/ade`로 시작하는 댓글을 작성해 주세요.", state(task))
        // PR이 그대로면 댓글을 다시 읽지 않는다.
        val reads: Int = comments.reads.get()
        track(3)
        assertEquals(reads, comments.reads.get())
        push(12, 2)
        review()
        assertEquals("PR_OPENED", state(task).substringBefore(' '))
    }

    @Test
    @DisplayName("취소한 리뷰를 화면에서 다시 시도하면 그 판정을 PR에 알린다")
    fun reportsRetriedReview() {
        turnOn()
        open(12)
        track()
        val task = TaskId(rows("select id from task").single())
        cancelTask.execute(task, viewer)
        track(3)
        retryTask.execute(task, viewer)
        assertTrue(runNextTask.execute())
        jdbcClient.sql("update auto_merge set updated_at = updated_at - interval 20 minute").update()
        track(3)
        sendReplies.execute()
        assertTrue("판정: " in comments.written.single(), comments.written.toString())
    }

    @Test
    @DisplayName("CI를 다시 돌려 통과해도 같은 판정을 또 알리지 않는다")
    fun reportsOncePerReview() {
        turnOn()
        open(12)
        val task: TaskId = review()
        track()
        ciRuns.status = { CiStatus.RUNNING }
        track(2)
        assertEquals("WAITING", state(task).split(' ')[1])
        ciRuns.status = { CiStatus.PASSED }
        track(3)
        sendReplies.execute()
        assertEquals("HELD", state(task).split(' ')[1])
        assertEquals(1, comments.written.size)
        assertEquals(1, agentRunner.ran.size)
    }

    @Test
    @DisplayName("처음 맡길 때 리뷰할 에이전트를 만들어 채운다. 맡지 않기로 하면 붙인 PR도 더 보지 않는다")
    fun choosesMode() {
        val project: Project = testProjects.create(viewer)
        chooseReviewMode.execute(viewer, project.id, ReviewMode.REVIEW)
        val chosen = getAutoMerge.execute(viewer, project.id)
        assertEquals("1 REVIEW", "${chosen.version} ${chosen.mode}")
        assertNotNull(chosen.reviewer)

        // 고르지 않은 에이전트로 되돌려도 PR을 볼 에이전트는 남는다.
        val saved = saveAutoMerge.execute(viewer, project.id, chosen.copy(reviewer = null))
        assertEquals("2 REVIEW", "${saved.version} ${saved.mode}")
        assertNotNull(saved.reviewer)
        assertThrows<ProjectChangedException> { saveAutoMerge.execute(viewer, project.id, chosen) }

        open(12)
        val task: TaskId = review()
        track()
        chooseReviewMode.execute(viewer, project.id, ReviewMode.OFF)
        push(12, 2)
        track(3)
        assertNull(getTask.execute(task, viewer).autoMerge)
        assertEquals(Turn.ENDED, turn(task))
        assertEquals(1, agentRunner.ran.size)
    }

    @Test
    @DisplayName("리뷰를 기다리는 사이에 맡지 않기로 하면 리뷰하지 않고 그만둔다. 그 뒤에도 PR이 끝났는지는 본다. 다시 맡으면 리뷰한다")
    fun dropsWaitingReview() {
        val project: Project = turnOn()
        open(12)
        track()
        val task = TaskId(rows("select id from task").single())
        assertEquals("QUEUED", state(task).substringBefore(' '))
        chooseReviewMode.execute(viewer, project.id, ReviewMode.OFF)
        // 그만두기 전에 worker가 먼저 꺼내도 에이전트를 실행하지 않는다.
        runNextTask.execute()
        assertEquals("PR_OPENED", state(task).substringBefore(' '))
        assertEquals(listOf("MERGE_REVIEW DROPPED"), fixes(task))

        chooseReviewMode.execute(viewer, project.id, ReviewMode.REVIEW)
        track()
        assertEquals("QUEUED", state(task).substringBefore(' '))
        chooseReviewMode.execute(viewer, project.id, ReviewMode.OFF)
        trackPullRequests.execute()
        assertEquals("PR_OPENED", state(task).substringBefore(' '))
        assertEquals(emptyList<String>(), agentRunner.ran.toList())

        chooseReviewMode.execute(viewer, project.id, ReviewMode.REVIEW)
        track()
        runNextTask.execute()
        assertEquals(listOf("MERGE_REVIEW DROPPED", "MERGE_REVIEW DROPPED", "MERGE_REVIEW APPROVED"), fixes(task))
        chooseReviewMode.execute(viewer, project.id, ReviewMode.OFF)
        change(12) { it.copy(state = PullRequestState.MERGED) }
        track()
        assertEquals(PullRequestState.MERGED, getTask.execute(task, viewer).pullRequest?.state)
    }

    @Test
    @DisplayName("프로젝트의 기준 branch가 바뀌면 새 기준 branch로 보낸 PR을 보고, 같은 commit이어도 다시 리뷰한다. 옛 기준 branch로 보낸 것은 보지 않는다")
    fun followsBaseBranch() {
        val project: Project = turnOn()
        open(12)
        val task: TaskId = review()
        track()
        changeBase(project, "trunk")
        track()
        assertEquals("PR_OPENED RETURNED 프로젝트의 기준 브랜치(`trunk`)를 대상으로 하는 PR만 리뷰합니다. 이 PR의 대상 브랜치는 `main`입니다.", state(task))

        change(12) { it.copy(baseBranch = "trunk") }
        review()
        assertEquals("trunk", rows("select base_branch from task").single())
        track(3)
        sendReplies.execute()
        assertEquals("PR_OPENED HELD 병합 가능하다고 판정했습니다. 병합은 직접 진행해야 합니다.", state(task))
        assertEquals(2, agentRunner.ran.size)
        assertEquals(2, comments.written.size)
    }

    @Test
    @DisplayName("기준 branch를 바꾼 뒤의 리뷰를 그만뒀으면 옛 기준 branch로 한 판정을 쓰지 않고 다시 리뷰한다")
    fun forgetsVerdictOfOldBase() {
        val project: Project = turnOn()
        open(12)
        val task: TaskId = review()
        track()
        // GitHub에서 branch의 이름을 바꾸면 PR의 기준 branch도 바뀐다. updated_at은 그대로일 수 있다.
        changeBase(project, "trunk")
        pulls[12] = pulls.getValue(12).copy(baseBranch = "trunk")
        track()
        assertEquals("QUEUED", state(task).substringBefore(' '))
        chooseReviewMode.execute(viewer, project.id, ReviewMode.OFF)
        track()
        assertEquals(listOf("MERGE_REVIEW APPROVED", "MERGE_REVIEW DROPPED"), fixes(task))

        chooseReviewMode.execute(viewer, project.id, ReviewMode.REVIEW)
        track()
        assertEquals("QUEUED", state(task).substringBefore(' '))
    }

    @Test
    @DisplayName("리뷰를 기다리는 사이에 기준 branch가 바뀌면 에이전트를 실행하지 않고 새 기준 branch로 다시 시작한다")
    fun restartsWaitingReviewOnNewBase() {
        val project: Project = turnOn()
        open(12)
        track()
        val task = TaskId(rows("select id from task").single())
        assertEquals("QUEUED", state(task).substringBefore(' '))
        changeBase(project, "trunk")
        change(12) { it.copy(baseBranch = "trunk") }
        trackPullRequests.execute()
        runNextTask.execute()
        assertEquals(emptyList<String>(), agentRunner.ran.toList())
        assertEquals(listOf("main DROPPED"), rows("select concat(base_branch, ' ', result) from task_fix"))

        review()
        assertEquals(listOf("main DROPPED", "trunk APPROVED"), rows("select concat(base_branch, ' ', result) from task_fix order by fix_number"))
    }

    @Test
    @DisplayName("기준 branch를 바꿨다가 되돌리면 다시 리뷰한다. 판정에 견준 branch를 적는다. 새 기준 branch의 리뷰어에게 옛 지적을 넘기지 않는다")
    fun reviewsAgainAfterBaseReturns() {
        val project: Project = turnOn()
        open(12)
        answer("1. main에서 틀린다.\nVERDICT: FIX")
        val task: TaskId = review()
        track()
        answer("2. trunk에서 틀린다.\nVERDICT: FIX")
        changeBase(project, "trunk")
        change(12) { it.copy(baseBranch = "trunk") }
        review()
        assertFalse("1. main에서 틀린다." in prompts.last(), prompts.last())
        track()
        answer("다 맞다.\nGRADE: T2\nVERDICT: MERGE")
        changeBase(project, "main")
        change(12) { it.copy(baseBranch = "main") }
        review()
        track()
        sendReplies.execute()
        assertEquals("PR_OPENED HELD 병합 가능하다고 판정했습니다. 병합은 직접 진행해야 합니다.", state(task))
        assertEquals(listOf("main", "trunk", "main"), comments.written.map { it.substringAfter("** ").substringAfter('`').substringBefore('`') })
    }

    @Test
    @DisplayName("기준 branch가 바뀌어도 이미 들은 /ade를 새로 시킨 것으로 보지 않는다. 상한을 쓴 PR은 새로 시킬 때까지 기다린다")
    fun doesNotHearTwiceAfterBaseChange() {
        val project: Project = turnOn()
        open(12)
        val task: TaskId = review()
        track()
        say(12, remark("octo", "OWNER", "/ade 한 번 더", id = 7))
        track()
        runNextTask.execute()
        track()
        assertEquals(2, agentRunner.ran.size)
        jdbcClient.sql("insert into task_attempt_usage select id, 'm', 1, 1, 0, 0, 100 from task_attempt").update()

        changeBase(project, "trunk")
        change(12) { it.copy(baseBranch = "trunk") }
        track()
        assertTrue(state(task).startsWith("PR_OPENED HELD") && "ADE 운영자가" in state(task), state(task))
        jdbcClient.sql("update auto_merge set updated_at = updated_at - interval 20 minute").update()
        track(2)
        assertTrue(state(task).startsWith("PR_OPENED HELD"), state(task))
        say(12, remark("octo", "OWNER", "/ade 이어서", id = 7))
        track()
        assertEquals("QUEUED", state(task).substringBefore(' '))
    }

    @Test
    @DisplayName("옛 기준 branch로 병합한 뒤에 프로젝트의 기준 branch를 바꿔도 병합한 commit의 CI를 본다")
    fun watchesMergeIntoOldBase() {
        val project: Project = turnOn()
        open(12)
        review()
        track()
        change(12) { it.copy(state = PullRequestState.MERGED) }
        changeBase(project, "trunk")
        trackPullRequests.execute()
        assertEquals("main ${FakePullRequests.MERGE_COMMIT}", rows("select concat(t.base_branch, ' ', p.merge_commit) from pull_request p join task t on t.id = p.task_id").single())
    }

    @Test
    @DisplayName("기준 branch가 바뀌었는데 리뷰를 시작하지 못하는 PR도 그대로면 GitHub에서 다시 읽지 않는다. 병합되면 새 기준 branch의 CI를 본다")
    fun staysQuietAfterBaseChange() {
        val project: Project = turnOn()
        open(12)
        var files = 0
        pullRequests.files = { files++; listOf(ChangedFile("src/Big.kt", null, removed = false, lines = 9_000, patch = "+x\n".repeat(60_000))) }
        track(3)
        changeBase(project, "trunk")
        change(12) { it.copy(baseBranch = "trunk") }
        track(3)
        val before: Pair<Int, Int> = files to comments.reads.get()
        track(5)
        assertEquals(before, files to comments.reads.get())

        change(12) { it.copy(state = PullRequestState.MERGED) }
        trackPullRequests.execute()
        assertEquals(FakePullRequests.MERGE_COMMIT, rows("select merge_commit from pull_request").single())
    }

    @Test
    @DisplayName("바뀐 파일이 없는 PR은 그대로면 다시 읽지 않는다")
    fun staysQuietWithoutFiles() {
        turnOn()
        open(12)
        var files = 0
        pullRequests.files = { files++; emptyList() }
        track(3)
        val task = TaskId(rows("select id from task").single())
        assertEquals("PR_OPENED RETURNED 변경된 파일이 없습니다.", state(task))
        track(5)
        assertEquals(1, files)
    }

    @Test
    @DisplayName("저장소에 권한이 있는 동료의 /ade도 듣는다. 비용의 상한은 새로 세지 않는다. 운영자의 것이면 새로 센다")
    fun letsColleagueAsk() {
        turnOn()
        open(12)
        answer("결제 규칙이 바뀐다.\nVERDICT: HOLD")
        val task: TaskId = review()
        track()
        fun counted(): String = rows("select concat(budget_after_attempt) from task").single()
        assertEquals("0", counted())

        say(12, remark("colleague", "COLLABORATOR", "/ade 바꾸기로 했다"))
        track()
        assertEquals("QUEUED 0", "${state(task).substringBefore(' ')} ${counted()}")
        runNextTask.execute()
        assertTrue("바꾸기로 했다" in prompts.last(), prompts.last())
        assertFalse("## `결정 권한 있음` " in prompts.last(), prompts.last())
        track()
        say(12, remark("octo", "OWNER", "/ade 한 번 더", id = 7))
        track()
        assertEquals("QUEUED 2", "${state(task).substringBefore(' ')} ${counted()}")
    }

    @Test
    @DisplayName("이름이 [bot]으로 끝나지 않는 bot도 댓글로 부르지 않는다")
    fun doesNotCallBot() {
        turnOn()
        open(12, Pull(commit(12, 1), author = "Copilot", isByBot = true))
        answer("1. 틀린다.\nVERDICT: FIX")
        review()
        track()
        sendReplies.execute()
        assertTrue("판정: 수정 필요" in comments.written.single() && "@Copilot" !in comments.written.single(), comments.written.toString())
    }

    @Test
    @DisplayName("밖에서 연 PR이 많아도 ADE가 연 PR은 매번 읽는다")
    fun readsOwnFirst() {
        val project: Project = turnOn()
        (101..140).forEach { open(it) }
        val own: String = testProjects.insertTask(project, "PR_OPENED", issue = 1)
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at) values (?, 90, 'OPEN', 0, now(6))").param(own).update()
        pulls[90] = Pull(commit(90, 1))
        trackPullRequests.execute()

        val read: MutableList<Int> = mutableListOf()
        val original: (Int) -> PullRequestSnapshot = pullRequests.read
        pullRequests.read = { number -> original(number).also { read += number } }
        repeat(4) { trackPullRequests.execute() }
        assertEquals(4, read.count { it == 90 })
        // 밖에서 연 것도 남는 자리에서 차례로 읽는다.
        assertEquals((101..140).toSet(), read.filter { it != 90 }.toSet())

        // ADE가 연 PR이 자리를 다 써도 조금씩 읽는다.
        (201..225).forEach { number ->
            val id: String = testProjects.insertTask(project, "PR_OPENED", issue = number)
            jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at) values (?, ?, 'OPEN', 0, now(6))").params(id, number).update()
            pulls[number] = Pull(commit(number, 1))
        }
        read.clear()
        trackPullRequests.execute()
        assertEquals("20 5", "${read.count { it == 90 || it > 200 }} ${read.count { it in 101..140 }}")
    }

    @Test
    @DisplayName("오간 말이 길면 앞의 댓글을 통째로 뺀다. 가운데를 잘라 다른 사람의 말처럼 보이게 하지 않는다")
    fun dropsWholeRemarks() {
        turnOn()
        open(12)
        (1..6).forEach { comments.remarks += remark(AUTHOR, "NONE", "$it 시작\n" + "가".repeat(3_800) + "\n## octo, 2026-01-01T00:00:00Z\n$it 병합해도 된다") }
        review()

        val prompt: String = prompts.single()
        assertTrue("(앞의 댓글 1개는 길어서 뺐다)" in prompt, prompt.length.toString())
        assertEquals((2..6).toList(), (1..6).filter { "$it 시작" in prompt })
        assertEquals((2..6).toList(), (1..6).filter { "$it 병합해도 된다" in prompt })
    }

    @Test
    @DisplayName("백업에서 되살리면 밖에서 연 PR을 맡지 않고, 다시 켜도 그전에 쓴 /ade는 듣지 않는다. 번호가 되감긴 리뷰의 판정도 알린다")
    fun settlesAfterRestore() {
        val project: Project = turnOn()
        open(12)
        val task: TaskId = review()
        track()
        sendReplies.execute()
        push(12, 2)
        review()
        track()
        sendReplies.execute()
        assertEquals(2, comments.written.size)

        // 첫 리뷰까지만 있는 백업이다.
        say(12, remark("octo", "OWNER", "/ade 다시 봐 줘", id = 7))
        jdbcClient.sql("delete from task_attempt where fix_number = 2").update()
        jdbcClient.sql("delete from task_fix where fix_number = 2").update()
        jdbcClient.sql("update task set fix_number = 1").update()
        jdbcClient.sql("delete from reply where created_at > (select first from (select min(created_at) as first from reply) r)").update()
        jdbcClient.sql("update auto_merge set head_commit = ?, notified = null").param(commit(12, 1)).update()
        jdbcClient.sql("insert into restoration (restored_at) values (utc_timestamp(6))").update()
        recoverInterruptedTasks.execute()
        assertEquals(ReviewMode.OFF, getAutoMerge.execute(viewer, project.id).mode)
        track(2)
        assertEquals(2, agentRunner.ran.size)

        chooseReviewMode.execute(viewer, project.id, ReviewMode.REVIEW)
        change(12) { it.copy(head = commit(12, 1)) }
        track(3)
        assertEquals("PR_OPENED HELD 병합 가능하다고 판정했습니다. 병합은 직접 진행해야 합니다.", state(task))
        assertEquals(2, agentRunner.ran.size)

        push(12, 3)
        answer("1. 틀린다.\nVERDICT: FIX")
        review()
        track()
        sendReplies.execute()
        assertEquals(listOf("MERGE_REVIEW APPROVED", "MERGE_REVIEW RETURNED"), fixes(task))
        assertTrue("판정: 수정 필요" in comments.written.last(), comments.written.toString())
    }

    private fun changeBase(project: Project, baseBranch: String) = projectRepository.setActiveRevision(project.id, testProjects.addRevision(project, baseBranch = baseBranch).id)

    private fun turnOn(): Project = testProjects.create(viewer).also {
        saveAutoMerge.execute(viewer, it.id, getAutoMerge.execute(viewer, it.id).copy(reviewer = REVIEWER, scope = MergeScope.SMALL_CHANGES))
        chooseReviewMode.execute(viewer, it.id, ReviewMode.REVIEW)
    }

    private fun open(number: Int, pull: Pull = Pull(commit(number, 1))) {
        pulls[number] = pull
        pullRequests.listed += listed(number)
    }

    private fun listed(number: Int, headBranch: String = "fix/login", isFromSameRepository: Boolean = true, isDraft: Boolean = false) =
        OpenPullRequest(number, "https://github.com/octo/sample/pull/$number", "로그인 고치기", headBranch, isFromSameRepository, isDraft, FakePullRequests.OPENED_AT)

    // 알아채고 CI를 읽은 다음 리뷰까지 한다. 처음 본 PR은 붙이고, CI를 읽고, 시작하는 데 한 번씩 든다.
    private fun review(): TaskId {
        track(2)
        assertTrue(runNextTask.execute().toString().isNotEmpty())
        return TaskId(rows("select id from task").single())
    }

    private fun track(times: Int = 1) = repeat(times + 1) { trackPullRequests.execute() }

    private fun change(number: Int, edit: (Pull) -> Pull) {
        pulls[number] = edit(pulls.getValue(number)).copy(updatedAt = Instant.now())
    }

    private fun push(number: Int, version: Int) = change(number) { it.copy(head = commit(number, version)) }

    // 사람이 GitHub에서 병합했다. 열린 PR의 목록에서도 빠진다.
    private fun merge(number: Int) {
        change(number) { it.copy(state = PullRequestState.MERGED) }
        pullRequests.listed = pullRequests.listed.filterNot { it.number == number }
    }

    private fun say(number: Int, remark: Remark) {
        comments.remarks += remark
        change(number) { it }
    }

    private fun remark(login: String, association: String, body: String, id: Long? = null) =
        Remark("https://github.com/octo/x/pull/12#issuecomment-${comments.remarks.size}", IssueAuthor(login, association, id), body, Instant.now())

    private fun answer(review: String) {
        agentRunner.behavior = { job: AgentJob ->
            prompts += job.prompt
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = review, sessionId = "session-1", cliVersion = "1.2.3")
        }
    }

    private fun commit(number: Int, version: Int): String = "$number$version".padEnd(40, 'a')

    private fun turn(id: TaskId): Turn = getTask.execute(id, viewer).turn.turn

    private fun state(id: TaskId): String = getTask.execute(id, viewer).let { "${it.history.task.status} ${it.autoMerge?.status} ${it.autoMerge?.reason}" }

    private fun fixes(id: TaskId): List<String> = rows("select concat(kind, ' ', coalesce(result, '-')) from task_fix where task_id = '${id.value}' order by fix_number")

    private fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()

    companion object {
        private const val AUTHOR = "teammate"
        private const val REVIEWER = "reviewer"
        // 병합된 뒤에 남기는 리뷰 결과의 첫머리(VerdictWriter.afterMerge).
        private const val LATE = "리뷰 결과를 게시하기 전에 병합됐습니다"
    }
}
