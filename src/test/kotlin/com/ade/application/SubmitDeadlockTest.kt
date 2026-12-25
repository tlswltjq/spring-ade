package com.ade.application

import com.ade.MySqlTestConfiguration
import com.ade.testAgent
import com.ade.testAnalyst
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.Future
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
    fun clean() = listOf("analysis_proposal", "analysis", "issue_request", "reply", "pull_request", "task_fix", "task").forEach { jdbcClient.sql("delete from $it").update() }

    @Test
    @DisplayName("작업의 접수가 deadlock으로 끊기면 다시 넣어 보고, 먼저 들어간 작업을 돌려준다")
    fun submitsTasks() = assertOneCreated(
        "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values ('tsk_0', 'octo/sample', 1, 'develop', 'QUEUED', utc_timestamp(6), utc_timestamp(6))",
        waiting = "insert into task %",
    ) { submitTask.execute("octo/sample", 1, null, null, null, null).run { "$created ${task.id.value}" } }

    @Test
    @DisplayName("분석의 접수도 같다")
    fun submitsAnalyses() = assertOneCreated(
        "insert into analysis (id, repo, issue_number, agent_name, status, created_at) values ('ana_0', 'octo/sample', 1, 'analyst', 'QUEUED', utc_timestamp(6))",
        waiting = "insert into analysis %",
    ) { submitAnalysis.execute("octo/sample", 1, "analyst").run { "$created ${analysis.id.value}" } }

    private fun assertOneCreated(insert: String, waiting: String, submit: () -> String) {
        val answers: List<String> = Executors.newFixedThreadPool(4).use { pool ->
            val submitted: MutableList<Future<String>> = mutableListOf()
            transactionTemplate.executeWithoutResult { transaction ->
                jdbcClient.sql(insert).update()
                repeat(4) { submitted += pool.submit<String>(submit) }
                val deadline: Instant = Instant.now().plusSeconds(10)
                while (jdbcClient.sql("select count(*) from information_schema.processlist where id <> connection_id() and info like ?").param(waiting).query(Int::class.java).single() < 4) {
                    assertTrue(Instant.now().isBefore(deadline), "접수가 앞의 행을 기다리지 않는다")
                    Thread.sleep(20)
                }
                transaction.setRollbackOnly()
            }
            submitted.map { it.get() }
        }
        assertEquals(1, answers.count { it.startsWith("true") }, "$answers")
        assertEquals(1, answers.map { it.substringAfter(' ') }.toSet().size, "$answers")
    }
}
