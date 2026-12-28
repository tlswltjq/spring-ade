package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.WithoutSubscription
import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.PriorTaskReader
import com.ade.domain.PriorTaskRejectedException
import com.ade.domain.RunKind
import com.ade.domain.Task
import com.ade.domain.TaskDetail
import com.ade.domain.TaskId
import com.ade.domain.Turn
import com.ade.storage.RunStateRepository
import com.ade.storage.TaskRepository
import com.ade.storage.TaskSql
import com.ade.storage.TurnRepository
import com.ade.testAgent
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 작업 하나가 앞의 작업 여럿을 기다린다. 모두 끝나야 시작하고, 하나라도 멈추면 무엇 때문인지 보인다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
@ExtendWith(WithoutSubscription::class)
class WaitForSeveralTest(
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val submitTask: SubmitTask,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val recoverInterruptedTasks: RecoverInterruptedTasks,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val priorTaskReader: PriorTaskReader,
    @param:Autowired private val runStateRepository: RunStateRepository,
    @param:Autowired private val turnRepository: TurnRepository,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    @BeforeEach
    fun prepare() {
        clean()
        // 다섯 개까지 함께 실행하는 자원이다(test의 application.yml).
        registerAgent.execute(testAgent())
        pullRequests.open = { "https://github.com/octo/sample/pull/${it.issueNumber}" }
    }

    @AfterEach
    fun clean() {
        listOf("issue_request", "reply", "pull_request", "task_fix", "task_attempt_usage", "task_attempt_quota", "task_attempt_check", "task_attempt", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        agentRunner.reset()
        workspaceManager.reset()
        pullRequests.reset()
    }

    @Test
    @DisplayName("A와 B는 함께 실행하고, 둘을 기다리는 C는 둘 다 병합된 뒤에 worker가 여럿이어도 한 번만 시작한다")
    fun startsAfterBoth() {
        val a: TaskId = submit(1)
        val b: TaskId = submit(2)
        val c: TaskId = submit(3, listOf(a, b))
        assertEquals(listOf(a, b), task(c).after)
        val together = CyclicBarrier(2)
        // 둘이 만나야 끝난다. 하나씩 실행하면 여기서 시간이 다 된다.
        agentRunner.behavior = { together.await(20, TimeUnit.SECONDS); succeeded() }

        assertEquals(2, runTogether(3).count { it })
        assertEquals(setOf(a.value, b.value), agentRunner.ran.toSet())
        agentRunner.behavior = { succeeded() }

        // PR을 열기만 했다. 하나만 병합해도 시작하지 않는다.
        assertEquals(listOf(a, b), waitsFor(c))
        assertFalse(runNextTask.execute())
        endPullRequest(b, "MERGED")
        assertEquals(listOf(a), waitsFor(c))
        assertEquals(Turn.AFTER, detail(c).turn.turn)
        assertFalse(runNextTask.execute())

        endPullRequest(a, "MERGED")
        assertNull(detail(c).wait)
        assertEquals(1, runTogether(4).count { it })
        assertEquals(listOf(c.value), agentRunner.ran.drop(2))
        assertEquals(1, detail(c).history.attempts.size)
    }

    @Test
    @DisplayName("앞의 하나가 실패하면 C에는 그것 때문에 멈췄다고 보이고, 상관없는 D는 계속한다. 다시 맡겨 병합하면 C를 시작한다")
    fun tellsWhichStopped() {
        val a: TaskId = submit(1)
        val b: TaskId = submit(2)
        val c: TaskId = submit(3, listOf(a, b))
        val behindC: TaskId = submit(4, listOf(c))
        val d: TaskId = submit(5)
        agentRunner.behavior = { job: AgentJob -> if (job.attempt.taskId == b) AgentResult(AgentOutcome.FAILED, failureReason = "틀렸다") else succeeded() }

        repeat(3) { assertTrue(runNextTask.execute()) }
        assertFalse(runNextTask.execute())
        assertEquals(listOf(a.value, b.value, d.value), agentRunner.ran)
        assertEquals("PR_OPENED", task(d).status.name)

        // A는 아직 병합하지 않았을 뿐이라 멈춘 것은 B 하나다. 뒤의 뒤에서도 그렇다.
        listOf(c, behindC).forEach { waiting ->
            assertEquals(listOf(b), stoppedBy(waiting))
            assertEquals(Turn.STUCK, detail(waiting).turn.turn)
        }
        assertEquals(2, detail(b).turn.blocking)
        assertEquals(0, detail(a).turn.blocking)

        // A의 PR까지 닫으면 멈춘 것은 둘이고, 하나를 풀어도 다른 하나가 남는다.
        endPullRequest(a, "CLOSED")
        assertEquals(setOf(a, b), stoppedBy(c).toSet())
        listOf(a, b).forEach {
            assertEquals(2, detail(it).turn.blocking)
            assertEquals(setOf(c, behindC), turnRepository.findBlockedBy(it).toSet())
        }
        jdbcClient.sql("update pull_request set state = 'OPEN', ended_at = null where task_id = ?").param(a.value).update()

        agentRunner.behavior = { succeeded() }
        retryTask.execute(b)
        assertEquals(emptyList<TaskId>(), stoppedBy(c))
        assertTrue(runNextTask.execute())
        listOf(a, b).forEach { endPullRequest(it, "MERGED") }
        assertTrue(runNextTask.execute())
        assertEquals(c.value, agentRunner.ran.last())
    }

    @Test
    @DisplayName("앞의 하나를 실행하다 서버가 멈췄다 켜져도, C는 둘 다 끝나기를 기다린다")
    fun keepsWaitingAfterRestart() {
        val a: TaskId = submit(1)
        val b: TaskId = submit(2)
        val c: TaskId = submit(3, listOf(a, b))
        repeat(2) { assertTrue(runNextTask.execute()) }
        endPullRequest(a, "MERGED")
        // B는 agent를 실행하던 중에 서버가 멈췄다.
        jdbcClient.sql("delete from pull_request where task_id = ?").param(b.value).update()
        jdbcClient.sql("update task set status = 'RUNNING', pr_url = null where id = ?").param(b.value).update()
        jdbcClient.sql("update task_attempt set status = 'RUNNING', finished_at = null where task_id = ?").param(b.value).update()

        recoverInterruptedTasks.execute()

        assertEquals("QUEUED", task(b).status.name)
        assertEquals(listOf(a, b), task(c).after)
        assertEquals(listOf(b), waitsFor(c))
        assertTrue(runNextTask.execute())
        assertEquals(b.value, agentRunner.ran.last())
        assertFalse(runNextTask.execute())
        endPullRequest(b, "MERGED")
        assertTrue(runNextTask.execute())
        assertEquals(listOf(c.value), agentRunner.ran.drop(3))
        assertFalse(runNextTask.execute())
    }

    @Test
    @DisplayName("꺼낼 때와 이유를 보일 때, 셀 때, 누구 차례인지 정할 때가 모두 같은 조건을 쓴다. 앞의 둘이 어떤 상태든 그렇다")
    fun agreesEverywhere() {
        val a: TaskId = submit(1)
        val b: TaskId = submit(2)
        val c: TaskId = submit(3, listOf(a, b))
        val states: List<String> = listOf("RUNNING -", "PR_OPENED OPEN", "PR_OPENED MERGED", "PR_OPENED CLOSED", "FAILED -", "FAILED OPEN", "FAILED MERGED", "CANCELED -", "NO_CHANGES - CONFIRMED", "NO_CHANGES - EXPLAINED", "NO_CHANGES - null")
        states.forEach { first ->
            states.forEach { second ->
                listOf(a to first, b to second).forEach { (id, state) -> put(id, state) }
                val case = "$first, $second"
                val priors: List<Boolean> = priorTaskReader.read(listOf(a, b)).map { it.isDone }
                val stopped: List<TaskId> = priorTaskReader.read(listOf(a, b)).filter { it.isStopped }.map { it.task.id }
                val ready: Boolean = priors.all { it }
                assertEquals(ready, taskRepository.findReady().any { it.id == c }, case)
                assertEquals(!ready, taskRepository.isBlocked(c), case)
                assertEquals(if (ready) 0 else 1, runStateRepository.countBlocked(), case)
                val detail: TaskDetail = detail(c)
                assertEquals(ready, detail.wait == null, case)
                assertEquals(stopped.toSet(), detail.wait?.stoppedBy.orEmpty().map { it.task.id }.toSet(), case)
                assertEquals(stopped, listOf(a, b).filter { turnRepository.findBlockedBy(it) == listOf(c) }, case)
                assertEquals(if (ready) Turn.QUEUE else if (stopped.isEmpty()) Turn.AFTER else Turn.STUCK, detail.turn.turn, case)
            }
        }
    }

    @Test
    @DisplayName("기다린 시간은 앞의 것 가운데 마지막 것이 끝난 때부터 센다")
    fun countsFromLast() {
        val a: TaskId = submit(1)
        val b: TaskId = submit(2)
        val c: TaskId = submit(3, listOf(a, b))
        listOf(a, b).forEach { put(it, "PR_OPENED MERGED") }
        jdbcClient.sql("update task set updated_at = utc_timestamp(6) - interval 10 hour").update()
        jdbcClient.sql("update pull_request set ended_at = utc_timestamp(6) - interval if(task_id = ?, 5, 1) hour").param(a.value).update()

        assertEquals(1, jdbcClient.sql("select timestampdiff(hour, ${TaskSql.READY_SINCE}, utc_timestamp(6)) from ${TaskSql.WAITING}").query(Int::class.java).single())
        assertEquals(1, runStateRepository.readQueue(RunKind.TASK, Instant.now()).longestWait.toHours())
        assertEquals(task(c).after.mapNotNull { taskRepository.findEndedAt(listOf(it)) }.max(), taskRepository.findEndedAt(task(c).after))
    }

    @Test
    @DisplayName("여럿 가운데 하나라도 없는 작업이거나 같은 일이거나 밖에서 연 PR이면 접수하지 않는다. 같은 것을 두 번 적은 것은 한 번 적은 것이다")
    fun rejectsAnyWrong() {
        val a: TaskId = submit(1)
        assertThrows(PriorTaskRejectedException::class.java) { submit(2, listOf(a, TaskId("tsk_none"))) }
        val outside: TaskId = submit(5)
        assertThrows(PriorTaskRejectedException::class.java) { submit(1, listOf(outside, a)) }
        jdbcClient.sql("update task set kind = 'REVIEW' where id = ?").param(outside.value).update()
        assertThrows(PriorTaskRejectedException::class.java) { submit(2, listOf(a, outside)) }
        assertEquals(2, jdbcClient.sql("select count(*) from task").query(Int::class.java).single())
        assertEquals(0, jdbcClient.sql("select count(*) from task_prior").query(Int::class.java).single())

        val b: TaskId = submit(2)
        val c: TaskId = submit(3, listOf(a, a, b))
        assertEquals(listOf(a, b), task(c).after)
        // 적은 차례가 달라도 같은 요청이다.
        assertEquals("false ${c.value}", submitTask.execute("octo/sample", 3, null, null, null, listOf(b, a)).let { "${it.created} ${it.task.id.value}" })
    }

    private fun submit(issue: Int, after: List<TaskId> = emptyList()): TaskId = submitTask.execute("octo/sample", issue, null, null, null, after).task.id

    private fun succeeded() = AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "고쳤다")

    // worker 여럿이 똑같은 때에 하나씩 꺼낸다. 꺼냈는지를 돌려준다.
    private fun runTogether(workers: Int): List<Boolean> {
        val start = CyclicBarrier(workers)
        val pool: ExecutorService = Executors.newFixedThreadPool(workers)
        try {
            return (1..workers).map { pool.submit(Callable { start.await(); runNextTask.execute() }) }.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    // state는 "작업의 상태 PR의 상태 확인한 결과"다. 없으면 -나 null이다.
    private fun put(id: TaskId, state: String) {
        val (status: String, pullRequest: String) = state.split(" ")
        val result: String? = state.split(" ").getOrNull(2)?.takeIf { it != "null" }
        jdbcClient.sql("update task set status = :status, no_change_result = :result where id = :id").param("status", status).param("result", result).param("id", id.value).update()
        jdbcClient.sql("delete from pull_request where task_id = ?").param(id.value).update()
        if (pullRequest == "-") return
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at, ended_at) values (:id, :number, :state, 0, now(6), if(:state = 'OPEN', null, now(6)))")
            .param("id", id.value).param("number", task(id).issueNumber).param("state", pullRequest).update()
    }

    private fun endPullRequest(id: TaskId, state: String) {
        assertEquals(1, jdbcClient.sql("update pull_request set state = ?, ended_at = utc_timestamp(6) where task_id = ?").params(state, id.value).update())
    }

    private fun waitsFor(id: TaskId): List<TaskId> = checkNotNull(detail(id).wait).after.map { it.task.id }

    private fun stoppedBy(id: TaskId): List<TaskId> = checkNotNull(detail(id).wait).stoppedBy.map { it.task.id }

    private fun task(id: TaskId): Task = checkNotNull(taskRepository.find(id))

    private fun detail(id: TaskId): TaskDetail = getTask.execute(id)
}
