package com.ade.application

import com.ade.FakeAgentContainers
import com.ade.FakeAgentRunner
import com.ade.FakeCheckRunner
import com.ade.FakePullRequests
import com.ade.FakeRepositorySnapshots
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.CheckResult
import com.ade.domain.NoChangeResult
import com.ade.domain.Task
import com.ade.domain.TaskDetail
import com.ade.domain.TaskId
import com.ade.domain.TaskNotAcceptableException
import com.ade.domain.TaskNotFoundException
import com.ade.domain.TaskNotRetryableException
import com.ade.domain.TaskPreparationException
import com.ade.storage.RunStateRepository
import com.ade.storage.TaskRepository
import com.ade.storage.TaskSql
import com.ade.testAgent
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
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
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// agent가 아무것도 바꾸지 않고 끝냈을 때 어디까지 확인하고, 뒤의 작업을 시작하는지. auth와 order에만 검증이 있다(test의 application.yml).
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class NoChangeTest(
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val submitTask: SubmitTask,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val cancelTask: CancelTask,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val acceptNoChange: AcceptNoChange,
    @param:Autowired private val recoverInterruptedTasks: RecoverInterruptedTasks,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val runStateRepository: RunStateRepository,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val agentContainers: FakeAgentContainers,
    @param:Autowired private val checkRunner: FakeCheckRunner,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val snapshots: FakeRepositorySnapshots,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    @BeforeEach
    fun prepare() {
        clean()
        registerAgent.execute(testAgent())
        workspaceManager.changedFiles = emptyList()
        snapshots.files["auth/Login.kt"] = "class Login\nfun check() {}\n"
        snapshots.files["docs/guide.md"] = "글\n"
    }

    @AfterEach
    fun clean() {
        listOf("issue_request", "reply", "pull_request", "task_fix", "task_attempt_usage", "task_attempt_quota", "task_attempt_check", "task_attempt", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        agentRunner.reset()
        checkRunner.reset()
        workspaceManager.reset()
        pullRequests.reset()
        snapshots.reset()
        agentContainers.onPrepare = {}
    }

    @Test
    @DisplayName("근거로 든 파일이 있고 거기에 맞는 검증이 통과하면 확인한 것이고, 뒤의 작업을 시작한다")
    fun confirms() {
        val (first: TaskId, second: TaskId) = submitTwo()

        run(answer("ALREADY_DONE", "auth/Login.kt:2 이미 확인한다", "auth/Login.kt", "docs/guide.md"))

        val task: Task = task(first)
        assertEquals("NO_CHANGES CONFIRMED 통과한 검증: auth에서 ./gradlew unitTest", describe(task))
        assertEquals(listOf("auth/Login.kt:2 이미 확인한다", "auth/Login.kt", "docs/guide.md"), task.noChange?.evidence)
        assertEquals("까닭", task.noChange?.reason)
        assertEquals(listOf("sample-image auth: ./gradlew unitTest"), checkRunner.ran)
        assertEquals(listOf("auth ./gradlew unitTest"), detail(first).history.attempts.single().checks.map { "${it.directory} ${it.command}" })
        assertEquals(emptySet<String>(), workspaceManager.remaining)
        assertNull(detail(second).wait)
        assertStarts(second)
    }

    @Test
    @DisplayName("맞는 검증이 없으면 확인하지 못했다고 적지만 뒤의 작업은 시작한다")
    fun tellsUnchecked() {
        val (first: TaskId, second: TaskId) = submitTwo()
        run(answer("ALREADY_DONE", "docs/guide.md:1 적혀 있다"))
        assertEquals("NO_CHANGES UNCHECKED 근거로 제시한 파일에 맞는 검증 명령이 프로젝트 설정에 없습니다.", describe(task(first)))
        assertEquals(emptyList<String>(), checkRunner.ran)
        assertStarts(second)

        // 검증할 폴더가 없어 아무것도 실행하지 못했으면 통과한 것이 아니다.
        checkRunner.behavior = { null }
        val gone: TaskId = submit(3)
        run(answer("ALREADY_DONE", "auth/Login.kt"))
        assertEquals("UNCHECKED", task(gone).noChange?.result?.name)
    }

    @Test
    @DisplayName("까닭을 적지 않았거나, 확실하지 않거나, 근거가 저장소에 없으면 확인하지 못한 것이고 뒤의 작업을 시작하지 않는다")
    fun blocksUnconfirmed() {
        listOf(
            "이미 되어 있다" to "정해진 형식으로 작성하지 않았거나",
            "```ade-no-change\n{깨졌다\n```" to "정해진 형식으로 작성하지 않았거나",
            "${answer("ALREADY_DONE", "auth/Login.kt")}\n\n${answer("UNSURE")}" to "서로 다르게 작성했습니다",
            answer("UNSURE", "auth/Login.kt") to "확실하지 않다",
            answer("ALREADY_DONE") to "근거로 제시한 파일이 없습니다",
            // 없는 파일, 밖을 가리키는 경로, 파일의 끝을 넘은 줄, 폴더. 지어낸 것이다.
            answer("ALREADY_DONE", "auth/None.kt:1 있다") to "저장소에 없습니다: auth/None.kt:1 있다",
            answer("ALREADY_DONE", "../auth/Login.kt", "/etc/passwd", "auth/../auth/Login.kt") to "저장소에 없습니다",
            answer("ALREADY_DONE", "auth/Login.kt:3 있다", "auth/Login.kt:0", "auth") to "저장소에 없습니다",
            // 있는 것도 있지만 지어낸 것이 섞였고, 맞는 검증이 없다.
            answer("ALREADY_DONE", "docs/guide.md:1 적혀 있다", "docs/None.md:1 있다") to "저장소에 없는 근거는 제외했습니다: docs/None.md:1 있다",
        ).forEachIndexed { index, (response, note) ->
            val first: TaskId = submit(100 + index)
            val second: TaskId = submit(200 + index, after = first)
            run(response)
            val task: Task = task(first)
            assertEquals("NO_CHANGES UNCONFIRMED", "${task.status} ${task.noChange?.result}", response)
            assertTrue(note in task.noChange!!.note, task.noChange.note)
            assertFalse(runNextTask.execute(), response)
            assertEquals(first, detail(second).wait?.stoppedBy?.singleOrNull()?.task?.id)
            assertEquals(1, detail(first).turn.blocking)
        }
        assertEquals(emptyList<String>(), checkRunner.ran)
        assertEquals(emptySet<String>(), workspaceManager.remaining)
        assertEquals(9, runStateRepository.countBlocked())
    }

    @Test
    @DisplayName("있는 근거와 지어낸 근거를 함께 들었어도 맞는 검증이 통과하면 확인한 것이고, 뺀 것을 적는다")
    fun dropsFakeEvidence() {
        val id: TaskId = submit(1)
        run(answer("ALREADY_DONE", "auth/None.kt", "auth/Login.kt:1"))
        assertEquals("CONFIRMED [auth/Login.kt:1]", task(id).noChange!!.let { "${it.result} ${it.evidence}" })
        assertTrue("제외했습니다: auth/None.kt" in task(id).noChange!!.note)
    }

    @Test
    @DisplayName("근거로 든 파일의 검증이 실패하면 무엇이 실패했는지 적고 끝낸다. 실패한 작업으로 만들거나 agent를 다시 실행하지 않는다")
    fun recordsFailedCheck() {
        val (first: TaskId, second: TaskId) = submitTwo()
        checkRunner.behavior = {
            // 검증이 만든 파일은 agent가 고친 것이 아니다.
            workspaceManager.changedFiles = listOf("auth/crash.log")
            CheckResult(passed = false, reason = "exit 1", output = "LoginTest 실패")
        }
        run(answer("ALREADY_DONE", "auth/Login.kt"))

        assertTrue(describe(task(first)).startsWith("NO_CHANGES UNCONFIRMED"), describe(task(first)))
        listOf("auth에서 ./gradlew unitTest: exit 1", "LoginTest 실패").forEach { assertTrue(it in task(first).noChange!!.note, task(first).noChange!!.note) }
        assertEquals(emptyList<Any>(), detail(first).history.attempts.single().checks)
        assertFalse(runNextTask.execute())
        assertEquals(1, agentRunner.ran.size)
        assertEquals("QUEUED", task(second).status.name)
        assertEquals(emptyList<String>(), pullRequests.bodies)
    }

    @Test
    @DisplayName("검증을 실행하지 못했으면 실패로 끝내고, 다시 맡기면 agent를 실행하지 않고 검증부터 한다. 앞의 검증이 남긴 파일로 PR을 열지 않는다")
    fun resumesFromChecks() {
        val id: TaskId = submit(1)
        agentContainers.onPrepare = { if (agentRunner.ran.isNotEmpty()) throw TaskPreparationException("설치하지 못했습니다.") }
        run(answer("ALREADY_DONE", "auth/Login.kt"))
        assertEquals("FAILED CHECK_NOT_RUN null", task(id).let { "${it.status} ${it.failureCause} ${it.noChange}" })
        agentContainers.onPrepare = {}

        // 이어서 검증하는 도중에 서버가 멈췄다. 작업 공간에는 검증이 만든 파일이 남았다.
        retryTask.execute(id)
        checkRunner.behavior = { throw IllegalStateException("docker가 죽었다") }
        assertTrue(runNextTask.execute())
        workspaceManager.changedFiles = listOf("auth/created-by-test.txt")
        jdbcClient.sql("update task set status = 'RUNNING', failure_reason = null, failure_cause = null").update()
        val discarded: MutableList<List<String>> = mutableListOf()
        workspaceManager.onDiscard = { discarded += it }
        checkRunner.reset()
        recoverInterruptedTasks.execute()
        assertTrue(runNextTask.execute())

        assertEquals("NO_CHANGES CONFIRMED 통과한 검증: auth에서 ./gradlew unitTest", describe(task(id)))
        assertEquals(listOf(emptyList<String>()), discarded)
        assertEquals(1, agentRunner.ran.size)
        assertEquals(emptyList<String>(), pullRequests.bodies)
    }

    @Test
    @DisplayName("검증하는 도중에 취소하면 취소한 것으로 끝난다. 다시 맡기면 검증부터 한다")
    fun cancelsDuringChecks() {
        val id: TaskId = submit(1)
        checkRunner.behavior = {
            cancelTask.execute(id)
            CheckResult(passed = true)
        }
        run(answer("ALREADY_DONE", "auth/Login.kt"))
        assertEquals("CANCELED null", "${task(id).status} ${task(id).noChange}")
        checkRunner.reset()
        retryTask.execute(id)
        assertTrue(runNextTask.execute())
        assertEquals("CONFIRMED", task(id).noChange?.result?.name)
        assertEquals(1, agentRunner.ran.size)
    }

    @Test
    @DisplayName("파일을 고쳤으면 바꿀 것이 없다는 말은 버리고 PR을 연다. 그 모양은 PR 본문에 넣지 않는다")
    fun ignoresClaimWithChanges() {
        val id: TaskId = submit(1)
        workspaceManager.changedFiles = listOf("auth/Login.kt")
        run("${answer("ALREADY_DONE", "auth/Login.kt")}\n\n고쳤다")
        assertEquals("PR_OPENED null", "${task(id).status} ${task(id).noChange}")
        assertTrue(pullRequests.bodies.single().endsWith("보았다.\n\n고쳤다"), pullRequests.bodies.single())
    }

    @Test
    @DisplayName("글로만 답한 것은 사람이 끝난 것으로 해야 뒤의 작업을 시작한다. 두 번 눌러도 같고, 기다린 시간은 그때부터 센다")
    fun acceptsExplained() {
        val (first: TaskId, second: TaskId) = submitTwo()
        run(answer("EXPLAINED", "docs/guide.md"))
        assertEquals("NO_CHANGES EXPLAINED 답변은 마지막 응답에서 확인할 수 있습니다.", describe(task(first)))
        assertFalse(runNextTask.execute())
        jdbcClient.sql("update task set updated_at = updated_at - interval 1 hour, created_at = created_at - interval 1 hour").update()
        val endedAt: String = value("select updated_at from task where id = '${first.value}'")

        val accepted: Task = acceptNoChange.execute(first)
        val again: Task = acceptNoChange.execute(first)

        assertEquals("NO_CHANGES ACCEPTED 답변은 마지막 응답에서 확인할 수 있습니다.", describe(accepted))
        assertEquals(accepted.noChange!!.acceptedAt, again.noChange!!.acceptedAt)
        assertEquals(listOf("docs/guide.md"), again.noChange.evidence)
        assertEquals(endedAt, value("select updated_at from task where id = '${first.value}'"))
        assertEquals("1", value("select ${TaskSql.READY_SINCE} > utc_timestamp(6) - interval 1 minute from ${TaskSql.WAITING}"))
        assertEquals(accepted.noChange.acceptedAt, taskRepository.findEndedAt(listOf(first)))
        assertStarts(second)
        // 끝난 것으로 한 뒤에 맡긴 것도 바로 시작한다.
        assertNull(detail(submit(3, after = first)).wait)
    }

    @Test
    @DisplayName("한꺼번에 눌러도 한 번만 바뀐다. 확인한 것이나 옛 작업, 다른 상태의 작업은 끝난 것으로 할 수 없다")
    fun acceptsOnce() {
        val id: TaskId = submit(1)
        run("모르겠다")
        val barrier = CyclicBarrier(4)
        val pool: ExecutorService = Executors.newFixedThreadPool(4)
        try {
            val times: List<String> = (1..4).map { pool.submit(Callable { barrier.await(); acceptNoChange.execute(id).noChange!!.acceptedAt.toString() }) }.map { it.get() }
            assertEquals(1, times.toSet().size, times.toString())
        } finally {
            pool.shutdownNow()
        }
        assertThrows(TaskNotRetryableException::class.java) { retryTask.execute(id) }

        val other: TaskId = submit(2)
        assertThrows(TaskNotAcceptableException::class.java) { acceptNoChange.execute(other) }
        run(answer("ALREADY_DONE", "docs/guide.md"))
        assertThrows(TaskNotAcceptableException::class.java) { acceptNoChange.execute(other) }
        jdbcClient.sql("update task set no_change_result = null where id = ?").param(other.value).update()
        assertThrows(TaskNotAcceptableException::class.java) { acceptNoChange.execute(other) }
        assertThrows(TaskNotFoundException::class.java) { acceptNoChange.execute(TaskId("tsk_none")) }
    }

    @Test
    @DisplayName("이 결과를 적기 전에 끝난 작업은 전처럼 끝난 것으로 본다. SQL의 조건은 domain과 같다")
    fun matchesDomain() {
        val (first: TaskId, second: TaskId) = submitTwo()
        (listOf(null) + NoChangeResult.entries).forEach { result ->
            jdbcClient.sql("update task set status = 'NO_CHANGES', no_change_result = :result, no_change_accepted_at = if(:result = 'ACCEPTED', utc_timestamp(6), null) where id = :id")
                .param("result", result?.name).param("id", first.value).update()
            val opens: Boolean = result?.opensFollowers != false
            assertEquals(!opens, taskRepository.isBlocked(second), "$result")
            assertEquals(!opens, task(first).isUndecided, "$result")
            assertEquals(opens, taskRepository.findReady().any { it.id == second }, "$result")
            assertEquals(if (opens) null else first, detail(second).wait?.stoppedBy?.singleOrNull()?.task?.id, "$result")
        }
    }

    private fun submit(issue: Int, after: TaskId? = null): TaskId = submitTask.execute("octo/sample", issue, null, null, null, listOfNotNull(after)).task.id

    private fun submitTwo(): Pair<TaskId, TaskId> = submit(1).let { it to submit(2, after = it) }

    private fun run(response: String) {
        agentRunner.behavior = { AgentResult(AgentOutcome.SUCCEEDED, finalResponse = response) }
        assertTrue(runNextTask.execute())
    }

    private fun answer(result: String, vararg evidence: String): String =
        "보았다.\n\n```ade-no-change\n{\"result\": \"$result\", \"evidence\": [${evidence.joinToString { "\"$it\"" }}], \"reason\": \"까닭\"}\n```"

    private fun assertStarts(id: TaskId) {
        assertTrue(runNextTask.execute())
        assertEquals(id.value, agentRunner.ran.last())
    }

    private fun task(id: TaskId): Task = checkNotNull(taskRepository.find(id))

    private fun detail(id: TaskId): TaskDetail = getTask.execute(id)

    private fun describe(task: Task): String = "${task.status} ${task.noChange?.result} ${task.noChange?.note}"

    private fun value(sql: String): String = jdbcClient.sql(sql).query(String::class.java).single()
}
