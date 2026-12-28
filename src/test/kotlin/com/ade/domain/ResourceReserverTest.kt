package com.ade.domain

import com.ade.FakeAgentRunner
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.WithoutSubscription
import com.ade.application.RecoverAbandonedTasks
import com.ade.application.RecoverInterruptedTasks
import com.ade.application.RegisterAgent
import com.ade.application.RunNextTask
import com.ade.testAgent
import com.ade.testCodex
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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

// 자원 anthropic-key는 동시에 5개, 예산은 100달러다. 한 번 실행할 때 6달러를 예약한다(상한 5달러의 1.2배).
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
@ExtendWith(WithoutSubscription::class)
class ResourceReserverTest(
    @param:Autowired private val taskClaimer: TaskClaimer,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val recoverInterruptedTasks: RecoverInterruptedTasks,
    @param:Autowired private val recoverAbandonedTasks: RecoverAbandonedTasks,
    @param:Autowired private val cancelSignals: CancelSignals,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    @BeforeEach
    @AfterEach
    fun clean() {
        // 꺼내기만 하고 끝까지 실행하지 않은 테스트가 신호를 열어 둔다. 같은 id의 작업을 다시 넣기 전에 닫는다.
        jdbcClient.sql("select id from task").query(String::class.java).list().filterNotNull().map { TaskId(it) }
            .forEach { id -> cancelSignals.find(id)?.let { cancelSignals.close(id, it) } }
        listOf("task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        agentRunner.reset()
        registerAgent.execute(testAgent())
    }

    @Test
    @DisplayName("100개가 동시에 예약해도 동시 실행 수를 넘기지 않는다")
    fun keepsConcurrency() {
        insertTasks(100)

        assertEquals(5, claimConcurrently(100))

        assertEquals("5|30.000000|0.000000", usage())
        assertEquals("QUEUED 95, RUNNING 5", tasks())
    }

    @Test
    @DisplayName("서로 다른 순서로 이어 맡는 에이전트들이 동시에 예약해도 모두 끝나고, 어느 자원도 동시 실행 수를 넘기지 않는다")
    fun keepsConcurrencyOverResources() {
        jdbcClient.sql("delete from agent_version where agent_name in ('a', 'b', 'c', 'd')").update()
        registerAgent.execute(testAgent(name = "a"))
        registerAgent.execute(testCodex(name = "b"))
        registerAgent.execute(testAgent(name = "c", fallback = "b"))
        registerAgent.execute(testCodex(name = "d").copy(fallback = "a"))
        insertTasks(100)
        jdbcClient.sql("update task set agent_name = if(issue_number % 2 = 0, 'c', 'd')").update()

        assertEquals(6, claimConcurrently(100))

        assertEquals("anthropic-key 5, openai-key 1", jdbcClient.sql("select concat(resource_name, ' ', count(*)) from task_attempt group by resource_name order by resource_name")
            .query(String::class.java).list().joinToString())
    }

    @Test
    @DisplayName("100개가 동시에 예약해도 예산을 넘기지 않는다")
    fun keepsBudget() {
        // 18달러가 남아 세 번만 실행할 수 있다.
        insertFinished(chargedUsd = "82")
        insertTasks(100)

        assertEquals(3, claimConcurrently(100))

        assertEquals("3|18.000000|82.000000", usage())
    }

    @Test
    @DisplayName("끝나면 자리가 돌아오고 실제로 쓴 금액만 예산에서 뺀다. 예산이 모자라면 작업은 기다린다")
    fun settles() {
        insertTasks(3)
        agentRunner.behavior = {
            assertEquals("1|6.000000", usage().substringBeforeLast("|"))
            AgentResult(AgentOutcome.SUCCEEDED, usage = AgentUsage(listOf(ModelUsage("m", 1, 1, 0, 0, "0.25".toBigDecimal())), complete = true))
        }
        assertTrue(runNextTask.execute())
        assertEquals("0|0.000000|0.250000", usage())

        agentRunner.behavior = { AgentResult(AgentOutcome.TIMED_OUT) }
        assertTrue(runNextTask.execute())
        assertEquals("0|0.000000|6.250000", usage())

        insertFinished(chargedUsd = "88")
        assertEquals(false, runNextTask.execute())
        assertEquals("FAILED 1, NO_CHANGES 1, PR_OPENED 1, QUEUED 1", tasks())
    }

    @Test
    @DisplayName("예약한 채 서버가 멈췄으면, 다시 켤 때 자리가 돌아오고 예약한 금액을 쓴 것으로 적는다")
    fun returnsSlotAfterCrash() {
        insertTasks(5)
        assertEquals(5, claimConcurrently(5))

        recoverInterruptedTasks.execute()

        assertEquals("0|0.000000|30.000000", usage())
        assertEquals("QUEUED 5", tasks())
    }

    @Test
    @DisplayName("DB 오류로 끝을 저장하지 못한 시도는 정리하고 자리를 돌려준다. 실행 중인 시도는 그대로 둔다")
    fun returnsSlotOfAbandonedAttempt() {
        insertTasks(1)
        agentRunner.behavior = {
            assertTrue(recoverAbandonedTasks.execute().isEmpty)
            jdbcClient.sql("rename table task_attempt_usage to task_attempt_usage_moved").update()
            AgentResult(AgentOutcome.SUCCEEDED, usage = AgentUsage(listOf(ModelUsage("m", 1, 1, 0, 0, null)), complete = true))
        }
        try {
            assertThrows(Exception::class.java) { runNextTask.execute() }
        } finally {
            jdbcClient.sql("rename table task_attempt_usage_moved to task_attempt_usage").update()
        }
        assertEquals("1|6.000000|0.000000", usage())

        assertEquals(1, recoverAbandonedTasks.execute().resumed)

        assertEquals("0|0.000000|6.000000", usage())
        assertEquals("QUEUED 1", tasks())
        assertTrue(recoverAbandonedTasks.execute().isEmpty)
    }

    @Test
    @DisplayName("agent를 띄우지 못했으면 예산에서 빼지 않는다. 띄운 뒤의 오류는 예약한 만큼 뺀다")
    fun chargesNothingWhenAgentDidNotStart() {
        insertTasks(2)
        agentRunner.behavior = { throw AgentNotStartedException(IllegalStateException("Docker가 꺼졌다")) }
        runNextTask.execute()
        assertEquals("0|0.000000|0.000000", usage())

        agentRunner.behavior = { throw IllegalStateException("읽다가 끊겼다") }
        runNextTask.execute()
        assertEquals("0|0.000000|6.000000", usage())
        assertEquals("FAILED 2", tasks())
    }

    // 동시에 꺼내 보고, 꺼낸 수를 돌려준다.
    private fun claimConcurrently(threads: Int): Int {
        val barrier = CyclicBarrier(threads)
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            return (1..threads).map {
                executor.submit<ClaimedTask?> {
                    barrier.await()
                    taskClaimer.claim()
                }
            }.count { it.get() != null }
        }
    }

    private fun insertTasks(count: Int) = (1..count).forEach { insertTask("tsk_$it", it, "QUEUED") }

    private fun insertTask(id: String, issue: Int, status: String) {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values " +
                "(?, 'octo/sample', ?, 'develop', ?, utc_timestamp(6), utc_timestamp(6))",
        ).params(id, issue, status).update()
    }

    private fun insertFinished(chargedUsd: String) {
        insertTask("tsk_finished", 1000, "NO_CHANGES")
        jdbcClient.sql(
            "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at, reserved_usd, charged_usd) " +
                "values ('att_finished', 'tsk_finished', 1, 'SUCCEEDED', 'a', 'CLAUDE_CLI', 'm', 'anthropic-key', 'API_KEY', utc_timestamp(6), 6, ?)",
        ).param(chargedUsd.toBigDecimal()).update()
    }

    // 실행 중인 수|예약한 금액|쓴 금액
    private fun usage(): String = jdbcClient.sql(
        "select concat_ws('|', sum(status = 'RUNNING'), sum(if(status = 'RUNNING', reserved_usd, 0)), ifnull(sum(charged_usd), 0)) from task_attempt",
    ).query(String::class.java).single()

    private fun tasks(): String = jdbcClient.sql("select concat(status, ' ', count(*)) from task group by status order by status")
        .query(String::class.java).list().joinToString()
}
