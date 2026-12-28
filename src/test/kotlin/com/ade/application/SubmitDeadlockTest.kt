package com.ade.application

import com.ade.MySqlTestConfiguration
import com.ade.domain.AnotherTaskActiveException
import com.ade.domain.TaskId
import com.ade.testAgent
import com.ade.testAnalyst
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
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

// 앞의 행이 되돌려지기를 기다리던 접수들은 모두 같은 자리에 공유 잠금을 얻고, 그 자리에 넣으려다 서로를 막는다. MySQL이 하나만 남기고 끊는다.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest
class SubmitDeadlockTest(
    @param:Autowired private val submitTask: SubmitTask,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val submitAnalysis: SubmitAnalysis,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
) {
    @BeforeEach
    fun registerAgents() {
        clean()
        registerAgent.execute(testAgent(resource = "claude-main"))
        registerAgent.execute(testAnalyst())
    }

    @AfterEach
    fun clean() = listOf("analysis_proposal", "analysis", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }

    @Test
    @DisplayName("작업의 접수가 deadlock으로 끊기면 다시 넣어 보고, 먼저 들어간 작업을 돌려준다")
    fun submitsTasks() = assertOneCreated(
        "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values ('tsk_0', 'octo/sample', 1, 'develop', 'QUEUED', utc_timestamp(6), utc_timestamp(6))",
        waiting = "insert into task %",
    ) { submitTask.execute("octo/sample", 1, null, null, null, emptyList()).run { "$created ${task.id.value}" } }

    @Test
    @DisplayName("분석의 접수도 같다")
    fun submitsAnalyses() = assertOneCreated(
        "insert into analysis (id, repo, issue_number, agent_name, status, created_at) values ('ana_0', 'octo/sample', 1, 'analyst', 'QUEUED', utc_timestamp(6))",
        waiting = "insert into analysis %",
    ) { submitAnalysis.execute("octo/sample", 1, "analyst").run { "$created ${analysis.id.value}" } }

    @Test
    @DisplayName("다시 맡기기가 deadlock으로 끊기면 다른 작업이 진행 중인 것으로 거절한다")
    fun retriesTasks() {
        (1..4).forEach { jdbcClient.sql(INSERT_TASK).params("tsk_$it", "FAILED").update() }
        val next = AtomicInteger()

        val answers: List<String> = collide({ jdbcClient.sql(INSERT_TASK).params("tsk_0", "QUEUED").update() }, waiting = "update task %") {
            val id = TaskId("tsk_${next.incrementAndGet()}")
            try {
                retryTask.execute(id).status.name
            } catch (e: AnotherTaskActiveException) {
                "거절"
            }
        }

        assertEquals(mapOf("QUEUED" to 1, "거절" to 3), answers.groupingBy { it }.eachCount())
    }

    private fun assertOneCreated(insert: String, waiting: String, submit: () -> String) {
        val answers: List<String> = collide({ jdbcClient.sql(insert).update() }, waiting, submit)
        assertEquals(1, answers.count { it.startsWith("true") }, "$answers")
        assertEquals(1, answers.map { it.substringAfter(' ') }.toSet().size, "$answers")
    }

    // 앞의 행을 넣은 채로 action 넷이 모두 기다리게 한 뒤, 그 행을 되돌린다.
    private fun collide(insert: () -> Unit, waiting: String, action: () -> String): List<String> = Executors.newFixedThreadPool(4).use { pool ->
        val submitted: MutableList<Future<String>> = mutableListOf()
        transactionTemplate.executeWithoutResult { transaction ->
            insert()
            repeat(4) { submitted += pool.submit<String>(action) }
            val deadline: Instant = Instant.now().plusSeconds(10)
            while (jdbcClient.sql("select count(*) from information_schema.processlist where id <> connection_id() and info like ?").param(waiting).query(Int::class.java).single() < 4) {
                assertTrue(Instant.now().isBefore(deadline), "앞의 행을 기다리지 않는다")
                Thread.sleep(20)
            }
            transaction.setRollbackOnly()
        }
        submitted.map { it.get() }
    }

    companion object {
        private const val INSERT_TASK =
            "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values (?, 'octo/sample', 1, 'develop', ?, utc_timestamp(6), utc_timestamp(6))"
    }
}
