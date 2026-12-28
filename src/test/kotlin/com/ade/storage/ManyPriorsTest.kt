package com.ade.storage

import com.ade.MySqlTestConfiguration
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.Turn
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

// 작업 천 개가 저마다 앞의 작업 셋을 기다릴 때, 읽는 행이 기다리는 작업의 수에 비례하는지. 걸린 시간은 컴퓨터마다 달라 읽은 행으로 본다.
// 많아야 17만 행이었다. 멈춘 작업마다 기다리는 작업을 모두 훑으면 수백만 행이 된다.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest
class ManyPriorsTest(
    @param:Autowired private val taskRepository: TaskRepository,
    @param:Autowired private val turnRepository: TurnRepository,
    @param:Autowired private val taskBoardRepository: TaskBoardRepository,
    @param:Autowired private val runStateRepository: RunStateRepository,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    // 비어 있을 때의 통계를 두고 시작한다. 작업이 갑자기 많아져 MySQL이 행의 수를 잘못 아는 때가 가장 느리다.
    @BeforeEach
    fun prepare() {
        clean()
        jdbcClient.sql("analyze table task, task_prior, pull_request").query().listOfRows()
    }

    @AfterEach
    fun clean() {
        listOf("pull_request", "task_attempt", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("앞의 작업이 천 개 모두 멈췄다")
    fun readsManyStopped() {
        insert(1..1000, "FAILED")
        insert(1001..2000, "QUEUED")
        link("select t.issue_number, (t.issue_number + n) % 1000 + 1 from task t join (select 0 as n union all select 1 union all select 2) numbers where t.issue_number > 1000")

        assertEquals(emptyList<Task>(), read("꺼내기") { taskRepository.findReady() })
        assertEquals(1000, read("세기") { runStateRepository.countBlocked() })
        assertEquals(1000, read("막힌 것") { taskBoardRepository.findBlocked(ids(1001..2000)) }.size)
        val turns: Map<TaskId, Turn> = read("차례") { turnRepository.findAll(ids(1001..1050)) }.mapValues { it.value.turn }
        assertEquals(setOf(Turn.STUCK), turns.values.toSet())
        assertEquals(3, read("막은 것") { turnRepository.findAll(ids(1..1)) }.values.single().blocking)
    }

    @Test
    @DisplayName("스무 줄로 쉰 단계를 이었고 맨 앞이 모두 멈췄다. 뒤의 작업은 길이 여럿이어도 한 번씩만 센다")
    fun readsLayers() {
        insert(1..20, "FAILED")
        insert(21..1020, "QUEUED")
        link("select t.issue_number, (t.issue_number - 1) div 20 * 20 - 19 + (t.issue_number + n) % 20 from task t join (select 0 as n union all select 1 union all select 2) numbers where t.issue_number > 20")

        assertEquals(emptyList<Task>(), read("꺼내기") { taskRepository.findReady() })
        assertEquals(Turn.STUCK, read("차례") { turnRepository.findAll(ids(1020..1020)) }.values.single().turn)
        // 뒤로 갈수록 넓어져, 앞의 몇 단계를 빼면 모두 막힌다.
        val blocking: Int = read("막은 것") { turnRepository.findAll(ids(1..1)) }.values.single().blocking
        assertEquals(blocking, turnRepository.findBlockedBy(ids(1..1).single()).size)
        assertTrue(blocking in 900..1000, "$blocking")
    }

    @Test
    @DisplayName("앞의 작업이 모두 병합돼 천 개를 바로 꺼낼 수 있다")
    fun readsManyReady() {
        insert(1..1000, "PR_OPENED")
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at, ended_at) select id, issue_number, 'MERGED', 0, utc_timestamp(6), utc_timestamp(6) from task").update()
        insert(1001..2000, "QUEUED")
        link("select t.issue_number, (t.issue_number + n) % 1000 + 1 from task t join (select 0 as n union all select 1 union all select 2) numbers where t.issue_number > 1000")

        assertEquals(1000, read("꺼내기") { taskRepository.findReady() }.size)
        assertEquals(0, read("세기") { runStateRepository.countBlocked() })
    }

    private fun <T> read(name: String, action: () -> T): T {
        // 읽은 행의 수는 연결마다 센다. 트랜잭션 안에서는 연결이 하나다.
        return checkNotNull(transactionTemplate.execute {
            val before: Long = reads()
            val result: T = action()
            val rows: Long = reads() - before
            assertTrue(rows < MOST_ROWS, "$name: 행 $rows")
            result
        })
    }

    private fun reads(): Long = jdbcClient.sql("show session status like 'Handler_read%'").query { row, _ -> row.getLong("Value") }.list().sum()

    private fun ids(numbers: IntRange): List<TaskId> = numbers.map { TaskId("tsk_$it") }

    // id는 이슈의 번호로 정한다.
    private fun insert(numbers: IntRange, status: String) {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) with recursive numbers (n) as (select :first union all select n + 1 from numbers where n < :last) " +
                "select concat('tsk_', n), 'octo/sample', n, 'develop', :status, utc_timestamp(6), utc_timestamp(6) from numbers",
        ).param("first", numbers.first).param("last", numbers.last).param("status", status).update()
    }

    // pairs는 기다리는 작업의 이슈와 앞의 작업의 이슈다.
    private fun link(pairs: String) {
        jdbcClient.sql("insert into task_prior (task_id, prior_id) select concat('tsk_', waiting), concat('tsk_', prior) from (select 0 as waiting, 0 as prior where false union all $pairs) pairs").update()
    }

    companion object {
        private const val MOST_ROWS = 500_000L
    }
}
