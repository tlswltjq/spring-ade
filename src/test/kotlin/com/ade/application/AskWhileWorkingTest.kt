package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeCheckRunner
import com.ade.FakePullRequestComments
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AttemptRunner
import com.ade.domain.CancelSignals
import com.ade.domain.CheckResult
import com.ade.domain.CiStatus
import com.ade.domain.ClaimedTask
import com.ade.domain.Inquiry
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryStatus
import com.ade.domain.InquiryWithdrawnException
import com.ade.domain.IssueAuthor
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.Remark
import com.ade.domain.TaskClaimer
import com.ade.domain.TaskDetail
import com.ade.domain.TaskId
import com.ade.testAgent
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 작업을 하던 agent가 사람에게 묻고 멈췄다가, 답을 받아 이어 가는 흐름. agent, git, GitHub는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h", "ade.worker.max-questions=2"])
class AskWhileWorkingTest(
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val prepareWorker: PrepareWorker,
    @param:Autowired private val recoverInterruptedTasks: RecoverInterruptedTasks,
    @param:Autowired private val answerInquiry: AnswerInquiry,
    @param:Autowired private val cancelTask: CancelTask,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val trackPullRequests: TrackPullRequests,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val taskClaimer: TaskClaimer,
    @param:Autowired private val attemptRunner: AttemptRunner,
    @param:Autowired private val cancelSignals: CancelSignals,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val checkRunner: FakeCheckRunner,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val comments: FakePullRequestComments,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val prompts: MutableList<String> = mutableListOf()

    @BeforeEach
    fun start() {
        clean()
        prompts.clear()
        agentRunner.reset()
        checkRunner.reset()
        pullRequests.reset()
        comments.reset()
        workspaceManager.reset()
        registerAgent.execute(testAgent(resource = "claude-main"))
        insertTask("tsk_1")
    }

    @AfterEach
    fun clean() {
        listOf("inquiry", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("agent가 물으면 고친 것을 검증도 push도 하지 않고 멈춘다. 다른 작업은 계속하고, 답하면 고친 것과 답을 이어받아 끝낸다")
    fun asksAndContinues() {
        insertTask("tsk_2", issue = 2)
        checkRunner.behavior = { error("물었는데 검증했다") }
        answer("절반을 고쳤다.\n${question("지난 토큰을 어떻게 할까?")}")
        runNextTask.execute()

        assertEquals("ASKED", status())
        assertTrue("# 스스로 정할 수 없을 때" in prompts.last() && "앞으로 2번까지" in prompts.last() && "```ade-question" in prompts.last(), prompts.last())
        val asked: Inquiry = inquiries().single()
        assertEquals("지난 토큰을 어떻게 할까? 1 ${detail().history.attempts.single().id.value}", "${asked.content.question} ${asked.issueNumber} ${asked.attemptId?.value}")
        assertEquals("true 사람에게 물었습니다(${asked.id.label}).", detail().history.attempts.single().let { "${it.rejected} ${it.failureReason}" })
        assertEquals(emptyList<String>(), pullRequests.bodies)
        assertEquals(setOf("tsk_1"), workspaceManager.remaining)

        checkRunner.reset()
        answer("고쳤다")
        assertTrue(runNextTask.execute())
        assertEquals("ASKED PR_OPENED", "${status()} ${status("tsk_2")}")
        assertFalse(runNextTask.execute())

        // 서버를 다시 켜도 질문과 고친 것이 남는다.
        prepareWorker.execute()
        assertEquals("ASKED [tsk_1]", "${status()} ${workspaceManager.remaining}")

        answerInquiry.execute(asked.id, InquiryChoice.Option(2, "일주일만"))
        assertTrue(runNextTask.execute())
        assertEquals("PR_OPENED", status())
        listOf("# 사람이 정한 것", "답: 둔다\n덧붙인 말: 일주일만", "# 이어받을 일", "절반을 고쳤다.", "앞으로 1번까지").forEach { assertTrue(it in prompts.last(), "$it 없음:\n${prompts.last()}") }
        assertEquals("[tsk_1] [tsk_1]", "${workspaceManager.keptChanges} ${workspaceManager.movedBases}")
        assertTrue("## 사람이 정한 것\n\n- ${asked.id.label}. 지난 토큰을 어떻게 할까? → **둔다, 덧붙인 말: 일주일만**\n" in pullRequests.bodies.last(), pullRequests.bodies.last())
    }

    @Test
    @DisplayName("고친 것이 없으면 답을 기다리는 동안 작업 공간을 두지 않는다")
    fun freesEmptyWorkspace() {
        workspaceManager.changedFiles = emptyList()
        answer(question("무엇을 할까?"))
        runNextTask.execute()
        assertEquals("ASKED []", "${status()} ${workspaceManager.remaining}")
    }

    @Test
    @DisplayName("물을 수 있는 횟수를 다 쓰면 더 묻지 말라고 알리고, 그래도 물으면 그 질문을 남기고 FAILED로 끝낸다. 다시 맡기면 고친 것을 이어받고 새로 센다")
    fun limitsQuestions() {
        repeat(2) { number ->
            answer(question("질문 ${number + 1}"))
            runNextTask.execute()
            assertEquals("ASKED", status())
            answerInquiry.execute(inquiries().last().id, InquiryChoice.Text("답 ${number + 1}"))
        }
        answer(question("질문 3"))
        runNextTask.execute()

        assertTrue("이번에는 사람에게 물을 수 없다" in prompts.last() && "```ade-question" !in prompts.last(), prompts.last())
        assertTrue("답: 답 1" in prompts.last() && "답: 답 2" in prompts.last())
        assertEquals("FAILED 2", "${status()} ${inquiries().size}")
        assertTrue(detail().history.task.failureReason.orEmpty().endsWith("남은 질문: 질문 3"), detail().history.task.failureReason)

        retryTask.execute(TaskId("tsk_1"))
        answer(question("질문 4"))
        runNextTask.execute()
        assertTrue("앞으로 2번까지" in prompts.last() && "답: 답 2" in prompts.last(), prompts.last())
        assertTrue("답을 듣지 못했다" in prompts.last() && "질문 3" in prompts.last(), prompts.last())
        assertEquals(3, workspaceManager.keptChanges.size)
        assertEquals("ASKED 3", "${status()} ${inquiries().size}")
    }

    @Test
    @DisplayName("답을 기다리다 취소하면 질문을 거두고 이슈에 알린다. 다시 맡기면 고친 것을 이어받고, 답을 듣지 못했다고 알려 준다")
    fun cancelsWhileWaiting() {
        answer("절반을 고쳤다.\n${question("어떻게 할까?")}")
        runNextTask.execute()
        val asked: Inquiry = inquiries().single()

        cancelTask.execute(TaskId("tsk_1"))
        assertEquals("CANCELED ${InquiryStatus.WITHDRAWN}", "${status()} ${inquiries().single().status}")
        assertEquals(1, replies().count { it.startsWith("${asked.id.label}에는 답하지 않아도 된다.") })
        assertThrows(InquiryWithdrawnException::class.java) { answerInquiry.execute(asked.id, InquiryChoice.Option(1)) }

        retryTask.execute(TaskId("tsk_1"))
        answer("고쳤다")
        runNextTask.execute()
        assertEquals("PR_OPENED", status())
        assertTrue("절반을 고쳤다." in prompts.last() && "답을 듣지 못했다" in prompts.last() && "# 사람이 정한 것" !in prompts.last(), prompts.last())
        assertEquals(listOf("tsk_1"), workspaceManager.keptChanges)
    }

    @Test
    @DisplayName("agent가 도는 사이에 취소를 받았으면 묻지 않고 CANCELED로 끝낸다")
    fun doesNotAskWhenCanceled() {
        agentRunner.behavior = {
            cancelTask.execute(TaskId("tsk_1"))
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = question("어떻게 할까?"))
        }
        runNextTask.execute()
        assertEquals("CANCELED []", "${status()} ${inquiries()}")
    }

    @Test
    @DisplayName("agent가 물은 뒤 적기 전에 서버가 멈췄으면, 다시 켤 때 agent를 부르지 않고 묻는다")
    fun asksAfterRestart() {
        answer(question("어떻게 할까?"))
        val claimed: ClaimedTask = checkNotNull(taskClaimer.claim())
        attemptRunner.run(claimed, checkNotNull(claimed.assignment))
        cancelSignals.close(claimed.task.id, claimed.cancel)
        assertEquals("RUNNING", status())

        recoverInterruptedTasks.execute()
        prepareWorker.execute()
        runNextTask.execute()
        assertEquals("ASKED 1 [tsk_1]", "${status()} ${inquiries().size} ${agentRunner.ran}")
    }

    @Test
    @DisplayName("실패한 검증을 고치다가 물어도, 답을 들은 뒤 실패한 내용을 다시 알려 주고 이어 고친다")
    fun keepsCheckFailure() {
        answer("고쳤다")
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1", output = "LoginTest 실패") }
        runNextTask.execute()
        answer(question("시험이 틀린 것 같은데 바꿀까?"))
        runNextTask.execute()
        assertEquals("ASKED", status())

        answerInquiry.execute(inquiries().single().id, InquiryChoice.Text("바꾼다"))
        checkRunner.reset()
        answer("바꿨다")
        runNextTask.execute()
        assertEquals("PR_OPENED", status())
        assertTrue("LoginTest 실패" in prompts.last() && "답: 바꾼다" in prompts.last(), prompts.last())
        assertEquals(listOf("tsk_1", "tsk_1"), workspaceManager.keptChanges)
    }

    @Test
    @DisplayName("답을 듣고 이어 고친 것이 검증에 실패해도, 기다리는 사이에 앞서간 기준 branch 때문에 처음부터 하지 않는다")
    fun keepsMovedBaseWhileRepairing() {
        answer("절반을 고쳤다.\n${question("어떻게 할까?")}")
        runNextTask.execute()
        answerInquiry.execute(inquiries().single().id, InquiryChoice.Option(1))
        answer("고쳤다")
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1", output = "실패") }
        runNextTask.execute()
        checkRunner.reset()
        runNextTask.execute()
        assertEquals("PR_OPENED [tsk_1, tsk_1]", "${status()} ${workspaceManager.movedBases}")
    }

    @Test
    @DisplayName("하루 넘게 달지 못했어도 열린 질문은 이슈에 단다. 답이 필요 없어진 오래된 질문은 달지 않는다")
    fun postsOldQuestion() {
        answer(question("어떻게 할까?"))
        runNextTask.execute()
        // 물은 때와 댓글을 적은 때는 같다.
        assertEquals(2, jdbcClient.sql("update reply r join inquiry q on q.asked_at = r.created_at set r.created_at = r.created_at - interval 25 hour, q.asked_at = q.asked_at - interval 25 hour").update())
        sendReplies.execute()
        assertEquals(1, comments.written.size)

        jdbcClient.sql("update reply set sent_at = null").update()
        jdbcClient.sql("update inquiry set status = 'WITHDRAWN', closed_at = utc_timestamp(6)").update()
        comments.written.clear()
        sendReplies.execute()
        assertEquals(0, comments.written.size)
    }

    @Test
    @DisplayName("PR을 고치다 물으면 PR에 묻고, 답하면 같은 PR을 이어서 고친다. 이슈를 하며 물은 것은 횟수에 넣지 않는다")
    fun asksWhileFixing() {
        repeat(2) {
            answer(question("이슈의 질문"))
            runNextTask.execute()
            answerInquiry.execute(inquiries().last().id, InquiryChoice.Option(1))
        }
        answer("고쳤다")
        runNextTask.execute()
        assertEquals("PR_OPENED", status())
        assertTrue("답은 이슈나 지시와 어긋나도 따른다" in prompts.last())

        pullRequests.read = { PullRequestSnapshot(PullRequestState.OPEN, "c1", FakePullRequests.OPENED_AT, endedAt = null, FakePullRequests.OPENED_AT, conflicted = false) }
        comments.remarks += Remark("url-1", IssueAuthor("octo", "OWNER"), "/ade 이름을 줄인다", Instant.now().plusSeconds(60), line = null)
        trackPullRequests.execute()
        assertEquals("QUEUED", status())
        answer(question("무엇으로 줄일까?"))
        runNextTask.execute()

        // PR을 만들며 정한 것보다 나중에 시킨 말이 먼저다.
        assertTrue("다르면 나중에 한 말인 이번에 시킨 것을 따른다" in prompts.last() && "답: 버린다" in prompts.last(), prompts.last())
        assertFalse("답은 이슈나 지시와 어긋나도 따른다" in prompts.last())
        assertEquals("ASKED ${detail().pullRequest?.number}", "${status()} ${inquiries().last().issueNumber}")
        answerInquiry.execute(inquiries().last().id, InquiryChoice.Text("name"))
        answer("줄였다")
        runNextTask.execute()
        assertEquals("PR_OPENED", status())
        assertTrue("답: name" in prompts.last() && "# 이어받을 일" in prompts.last(), prompts.last())
    }

    private fun answer(response: String) {
        agentRunner.behavior = {
            prompts += it.prompt
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = response)
        }
    }

    private fun question(text: String): String = "```ade-question\n{\"question\": \"$text\", \"options\": [\"버린다\", \"둔다\"], \"recommended\": 1, \"reason\": \"까닭\"}\n```"

    private fun insertTask(id: String, issue: Int = 1) {
        jdbcClient.sql("insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values (?, 'octo/sample', ?, 'develop', 'QUEUED', utc_timestamp(6), utc_timestamp(6))").params(id, issue).update()
    }

    private fun detail(): TaskDetail = getTask.execute(TaskId("tsk_1"), viewer = null)

    private fun inquiries(): List<Inquiry> = detail().history.inquiries

    private fun status(id: String = "tsk_1"): String = jdbcClient.sql("select status from task where id = ?").param(id).query(String::class.java).single()

    private fun replies(): List<String> = jdbcClient.sql("select body from reply order by created_at").query(String::class.java).list().filterNotNull()
}
