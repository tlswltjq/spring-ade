package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeCheckRunner
import com.ade.FakeCiRuns
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.CheckResult
import com.ade.domain.CiStatus
import com.ade.domain.FixDroppedException
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.TaskDetail
import com.ade.domain.TaskId
import com.ade.domain.TaskNotRetryableException
import com.ade.testAgent
import io.micrometer.core.instrument.MeterRegistry
import java.time.Instant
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

// CI가 실패한 PR을 스스로 고치는 흐름. agent, git, GitHub는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class FixPullRequestTest(
    @param:Autowired private val trackPullRequests: TrackPullRequests,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val cancelTask: CancelTask,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val checkRunner: FakeCheckRunner,
    @param:Autowired private val ciRuns: FakeCiRuns,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val registry: MeterRegistry,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    // PR의 마지막 commit.
    private var head = "c1"

    @BeforeEach
    fun openPullRequest() {
        listOf("task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "pull_request", "task_fix", "task").forEach { jdbcClient.sql("delete from $it").update() }
        agentRunner.reset()
        checkRunner.reset()
        ciRuns.reset()
        workspaceManager.reset()
        pullRequests.reset()
        pullRequests.read = { snapshot(PullRequestState.OPEN) }
        registerAgent.execute(testAgent(resource = "claude-main"))
        insertTask("tsk_1", issue = 1)
        runNextTask.execute()
        assertEquals("PR_OPENED 0", state())
        ciRuns.status = { CiStatus.FAILED }
    }

    @Test
    @DisplayName("CI가 실패하면 그 commit에서 시작해 agent가 고치고, 같은 PR에 push한 뒤 PR_OPENED로 돌아온다")
    fun fixesFailedCi() {
        val opened: Double = ended("PR_OPENED")
        val pushed: Double = fixes("PUSHED")

        trackPullRequests.execute()
        assertEquals("QUEUED 1", state())
        var prompt = ""
        agentRunner.behavior = {
            prompt = it.prompt
            AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "null을 막았다")
        }
        runNextTask.execute()

        val detail: TaskDetail = detail()
        assertEquals("PR_OPENED 1", state())
        assertEquals(FakePullRequests.PR_URL, detail.history.task.prUrl)
        assertEquals(listOf("1 c1 build PUSHED"), detail.fixes.map { "${it.number} ${it.headCommit} ${it.failedJobs} ${it.result}" })
        assertEquals(listOf(0, 1), detail.history.attempts.map { it.fixNumber })
        assertEquals(listOf("c1"), workspaceManager.startedFrom)
        assertTrue("LoginTest 실패" in prompt, prompt)
        // PR을 새로 열지 않고, PR을 연 것으로 다시 세지도 않는다.
        assertEquals(1, pullRequests.bodies.size)
        assertEquals("0.0 1.0", "${ended("PR_OPENED") - opened} ${fixes("PUSHED") - pushed}")
        assertFalse(workspaceManager.exists(detail.history.task))
    }

    @Test
    @DisplayName("같은 commit의 실패는 한 번만 고치고, PR마다 두 번까지만 고친다")
    fun limitsFixes() {
        fix()
        // GitHub가 새 commit을 아직 보여 주지 않는다. 앞의 실패를 다시 보아도 움직이지 않는다.
        trackPullRequests.execute()
        assertEquals("PR_OPENED 1", state())

        head = "c2"
        ciRuns.status = { if (it == "c1") CiStatus.FAILED else CiStatus.RUNNING }
        trackPullRequests.execute()
        assertEquals("PR_OPENED 1", state())

        ciRuns.status = { CiStatus.FAILED }
        fix()
        assertEquals("PR_OPENED 2", state())

        head = "c3"
        trackPullRequests.execute()
        assertEquals("PR_OPENED 2", state())
        assertEquals(CiStatus.FAILED, detail().pullRequest?.ciStatus)
    }

    @Test
    @DisplayName("agent가 고칠 것이 없다고 보면 push하지 않고 PR_OPENED로 돌아온다. 사람이 CI를 다시 돌려 통과하면 기록한다")
    fun endsWithoutChanges() {
        workspaceManager.push = { false }
        fix()

        assertEquals("PR_OPENED 1", state())
        assertEquals("NO_CHANGES", detail().fixes.single().result?.name)

        ciRuns.status = { CiStatus.PASSED }
        trackPullRequests.execute()
        assertEquals(CiStatus.PASSED, detail().pullRequest?.ciStatus)
    }

    @Test
    @DisplayName("고치기를 기다리는 사이에 PR이 끝났으면 agent를 실행하지 않는다. 서버가 먼저 알아채도, worker가 먼저 꺼내도 같다")
    fun dropsFixOfEndedPullRequest() {
        trackPullRequests.execute()
        pullRequests.read = { snapshot(PullRequestState.MERGED) }
        trackPullRequests.execute()
        assertEquals("PR_OPENED 1 DROPPED", "${state()} ${detail().fixes.single().result}")

        insertTask("tsk_2", issue = 2)
        pullRequests.read = { snapshot(PullRequestState.OPEN) }
        ciRuns.status = { null }
        runNextTask.execute()
        ciRuns.status = { CiStatus.FAILED }
        trackPullRequests.execute()
        assertEquals("QUEUED 1", state("tsk_2"))
        pullRequests.read = { snapshot(PullRequestState.CLOSED) }
        runNextTask.execute()

        val dropped: TaskDetail = detail("tsk_2")
        assertEquals("PR_OPENED 1 DROPPED", "${state("tsk_2")} ${dropped.fixes.single().result}")
        assertEquals("CANCELED PR이 끝나 고치지 않았습니다.", dropped.history.attempts.last().let { "${it.status} ${it.failureReason}" })
        assertEquals(listOf("tsk_1", "tsk_2"), agentRunner.ran)
    }

    @Test
    @DisplayName("고치는 사이에 PR이 끝난 것을 알았고, 그 작업이 사용 한도로 다시 기다리면 바로 그만둔다")
    fun dropsFixQueuedAgain() {
        trackPullRequests.execute()
        agentRunner.behavior = {
            pullRequests.read = { snapshot(PullRequestState.MERGED) }
            trackPullRequests.execute()
            AgentResult(AgentOutcome.LIMIT_EXCEEDED)
        }
        runNextTask.execute()
        assertEquals("QUEUED 1", state())

        trackPullRequests.execute()

        assertEquals("PR_OPENED 1 DROPPED", "${state()} ${detail().fixes.single().result}")
    }

    @Test
    @DisplayName("CI가 통과한 뒤 같은 commit에서 다른 workflow가 실패해도 고친다")
    fun fixesFailureAfterPass() {
        ciRuns.status = { CiStatus.PASSED }
        trackPullRequests.execute()
        assertEquals(CiStatus.PASSED, detail().pullRequest?.ciStatus)

        ciRuns.status = { CiStatus.FAILED }
        trackPullRequests.execute()
        assertEquals("QUEUED 1", state())
    }

    @Test
    @DisplayName("고치는 사이에 사람이 commit을 더했거나 PR이 끝났으면 push한 것으로 적지 않고 작업 공간을 지운다")
    fun dropsFixWhenMoved() {
        workspaceManager.push = { throw FixDroppedException("PR에 다른 commit이 더해져 고치지 않았습니다.") }
        fix()
        assertEquals("PR_OPENED 1 DROPPED", "${state()} ${detail().fixes.single().result}")
        assertFalse(workspaceManager.exists(detail().history.task))

        // 사람의 commit에서도 실패했으면 그 위에서 고친다.
        head = "c2"
        workspaceManager.push = { error("끝난 PR에 push했다") }
        trackPullRequests.execute()
        agentRunner.behavior = {
            pullRequests.read = { snapshot(PullRequestState.MERGED) }
            AgentResult(AgentOutcome.SUCCEEDED)
        }
        runNextTask.execute()
        assertEquals("PR_OPENED 2 DROPPED", "${state()} ${detail().fixes.last().result}")
        assertEquals(listOf("c1", "c2"), workspaceManager.startedFrom)
    }

    @Test
    @DisplayName("고치지 못하면 FAILED로 끝나고 PR의 주소는 남는다. 다시 맡기면 같은 실패를 이어서 고친다")
    fun retriesFailedFix() {
        checkRunner.behavior = { CheckResult(passed = false, reason = "exit 1") }
        fix()
        assertEquals("FAILED 1 ${FakePullRequests.PR_URL}", "${state()} ${detail().history.task.prUrl}")
        trackPullRequests.execute()
        assertEquals("FAILED 1", state())

        checkRunner.reset()
        retryTask.execute(TaskId("tsk_1"))
        runNextTask.execute()

        assertEquals("PR_OPENED 1 PUSHED", "${state()} ${detail().fixes.single().result}")
        assertEquals(listOf("c1", "c1"), workspaceManager.startedFrom)
        assertThrows(TaskNotRetryableException::class.java) { retryTask.execute(TaskId("tsk_1")) }
    }

    @Test
    @DisplayName("앞의 일을 한 시도의 작업 공간이 남아 있어도 이어 쓰지 않고 agent를 새로 실행한다")
    fun ignoresWorkspaceOfEarlierWork() {
        workspaceManager.remaining += "tsk_1"

        fix()

        assertEquals(listOf("tsk_1", "tsk_1"), agentRunner.ran)
        assertEquals("PR_OPENED 1", state())
    }

    @Test
    @DisplayName("고치기도 취소할 수 있다. 취소한 뒤에는 CI가 실패해도 다시 시작하지 않는다")
    fun cancelsFix() {
        trackPullRequests.execute()
        cancelTask.execute(TaskId("tsk_1"))
        trackPullRequests.execute()

        assertEquals("CANCELED 1 null", "${state()} ${detail().fixes.single().result}")
    }

    @Test
    @DisplayName("같은 이슈의 다른 작업이 진행 중이면 끝난 뒤에 고친다")
    fun waitsForAnotherTask() {
        insertTask("tsk_2", issue = 1)
        trackPullRequests.execute()
        assertEquals("PR_OPENED 0", state())
        assertEquals(0, detail().fixes.size)

        jdbcClient.sql("update task set status = 'NO_CHANGES' where id = 'tsk_2'").update()
        trackPullRequests.execute()
        assertEquals("QUEUED 1", state())
    }

    // CI의 실패를 알아채고 끝까지 실행한다.
    private fun fix() {
        trackPullRequests.execute()
        assertTrue(state().startsWith("QUEUED"), state())
        runNextTask.execute()
    }

    private fun snapshot(state: PullRequestState) =
        PullRequestSnapshot(state, head, FakePullRequests.OPENED_AT, endedAt = if (state == PullRequestState.OPEN) null else Instant.parse("2026-01-02T00:00:00Z"))

    private fun detail(id: String = "tsk_1"): TaskDetail = getTask.execute(TaskId(id))

    private fun state(id: String = "tsk_1"): String =
        jdbcClient.sql("select concat(status, ' ', fix_number) from task where id = ?").param(id).query(String::class.java).single()

    private fun ended(status: String): Double = registry.get("ade.tasks.ended").tags("status", status, "cause", "NONE").counter().count()

    private fun fixes(result: String): Double = registry.get("ade.fixes").tags("result", result).counter().count()

    private fun insertTask(id: String, issue: Int) {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values " +
                "(?, 'octo/sample', ?, 'develop', 'QUEUED', utc_timestamp(6), utc_timestamp(6))",
        ).params(id, issue).update()
    }
}
