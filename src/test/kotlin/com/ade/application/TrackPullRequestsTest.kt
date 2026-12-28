package com.ade.application

import com.ade.FakeCiRuns
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.PullRequestTracker
import com.ade.domain.TaskId
import com.ade.storage.PullRequestRepository
import com.ade.testAgent
import io.micrometer.core.instrument.MeterRegistry
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
import kotlin.concurrent.thread

// 연 PR이 어떻게 됐는지 기록하는 흐름. GitHub는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class TrackPullRequestsTest(
    @param:Autowired private val trackPullRequests: TrackPullRequests,
    @param:Autowired private val pullRequestTracker: PullRequestTracker,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val ciRuns: FakeCiRuns,
    @param:Autowired private val registry: MeterRegistry,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val pullRequestRepository: PullRequestRepository,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
) {
    @BeforeEach
    fun clean() {
        listOf("task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        pullRequests.reset()
        // 앞에 돈 테스트가 CI를 실패로 두었으면 열린 PR을 고치기 시작한다.
        ciRuns.reset()
        registerAgent.execute(testAgent(resource = "claude-main"))
    }

    @Test
    @DisplayName("연 PR을 따라가다가 사람이 commit을 더하고 병합하면 기록하고, 그 뒤에는 읽지 않는다")
    fun followsUntilMerged() {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values " +
                "('tsk_1', 'octo/sample', 1, 'develop', 'QUEUED', utc_timestamp(6), utc_timestamp(6))",
        ).update()
        runNextTask.execute()
        assertEquals("1|OPEN|-|0|-", pullRequest("tsk_1"))

        trackPullRequests.execute()
        assertEquals("1|OPEN|${FakePullRequests.HEAD}|0|-", pullRequest("tsk_1"))

        // commit을 더한 뒤 병합했다. 서버는 병합한 뒤에야 보았다. 걸린 시간은 GitHub가 알려 준 때로 잰다.
        pullRequests.personCommits = 2
        pullRequests.read = { PullRequestSnapshot(PullRequestState.MERGED, "b".repeat(40), FakePullRequests.OPENED_AT, Instant.parse("2026-01-01T03:00:00Z"), updatedAt = FakePullRequests.OPENED_AT) }
        val before: Double = mergedHours()
        trackPullRequests.execute()
        assertEquals("1|MERGED|${"b".repeat(40)}|2|2026-01-01 03:00:00", pullRequest("tsk_1"))
        assertEquals(3.0, mergedHours() - before)

        pullRequests.read = { error("끝난 PR을 읽었다") }
        trackPullRequests.execute()
        assertEquals(3.0, mergedHours() - before)
    }

    @Test
    @DisplayName("이슈의 댓글을 보는 일이 같은 때에 같은 PR을 읽어도 병합을 한 번만 센다")
    fun readsOneByOne() {
        insertOpen(1)
        val reading = CountDownLatch(1)
        pullRequests.read = {
            reading.countDown()
            Thread.sleep(300)
            PullRequestSnapshot(PullRequestState.MERGED, "b".repeat(40), FakePullRequests.OPENED_AT, Instant.parse("2026-01-01T03:00:00Z"), updatedAt = FakePullRequests.OPENED_AT)
        }
        val before: Long = ended("MERGED")
        val tracking: Thread = thread { trackPullRequests.execute() }
        reading.await()
        pullRequestTracker.refresh(TaskId("tsk_1"))
        tracking.join()
        assertEquals(1, ended("MERGED") - before)
    }

    @Test
    @DisplayName("기준 branch와 충돌하는지 적는다. commit이 그대로인데 아직 계산하지 않았으면 앞에서 읽은 것을 둔다")
    fun followsConflict() {
        insertOpen(1)
        fun track(head: String, conflicted: Boolean?): Boolean {
            pullRequests.read = { PullRequestSnapshot(PullRequestState.OPEN, head.repeat(40), FakePullRequests.OPENED_AT, endedAt = null, updatedAt = FakePullRequests.OPENED_AT, conflicted) }
            trackPullRequests.execute()
            return jdbcClient.sql("select conflicted from pull_request where task_id = 'tsk_1'").query(Boolean::class.java).single()
        }

        assertEquals(listOf(false, true, true, false), listOf(null, true, null, false).map { track("b", it) })
        // 새 commit은 아직 모른다.
        assertEquals(listOf(true, false), listOf(track("b", true), track("c", null)))
    }

    @Test
    @DisplayName("닫힌 PR은 그 병합을 기다리는 작업이 있을 때만 다시 읽는다. 다시 열어 병합하면 기다리던 작업을 시작할 수 있다")
    fun followsClosedPullRequestWhileAnotherTaskWaits() {
        listOf(1, 2).forEach { insertOpen(it) }
        jdbcClient.sql("update pull_request set state = 'CLOSED', head_commit = ?, ended_at = '2026-01-01 03:00:00'").param("b".repeat(40)).update()
        jdbcClient.sql("update task set status = 'QUEUED', pr_url = null where id = 'tsk_2'").update()
        jdbcClient.sql("insert into task_prior (task_id, prior_id) values ('tsk_2', 'tsk_1')").update()
        jdbcClient.sql("delete from pull_request where task_id = 'tsk_2'").update()
        insertOpen(3)
        jdbcClient.sql("update pull_request set state = 'CLOSED', ended_at = '2026-01-01 03:00:00' where task_id = 'tsk_3'").update()
        val read: MutableList<Int> = mutableListOf()
        fun answer(state: PullRequestState, endedAt: Instant?) {
            pullRequests.read = { number ->
                read += number
                PullRequestSnapshot(state, "b".repeat(40), FakePullRequests.OPENED_AT, endedAt, updatedAt = FakePullRequests.OPENED_AT)
            }
        }
        val before: Long = ended("CLOSED")

        answer(PullRequestState.CLOSED, Instant.parse("2026-01-01T03:00:00Z"))
        repeat(2) { trackPullRequests.execute() }
        assertEquals(before, ended("CLOSED"))
        answer(PullRequestState.OPEN, endedAt = null)
        trackPullRequests.execute()
        assertEquals("1|OPEN|${"b".repeat(40)}|0|-", pullRequest("tsk_1"))
        answer(PullRequestState.MERGED, Instant.parse("2026-01-01T04:00:00Z"))
        repeat(2) { trackPullRequests.execute() }

        assertEquals("1|MERGED|${"b".repeat(40)}|0|2026-01-01 04:00:00", pullRequest("tsk_1"))
        assertEquals(List(4) { 1 }, read)
        assertTrue(runNextTask.execute())
    }

    @Test
    @DisplayName("PR이 닫히면 그것을 기다리던 작업이, 같은 이슈를 나중에 맡은 작업을 기다린다. 먼저 맡은 것이나 범위가 다른 것, 이미 멈춘 것으로는 옮기지 않는다")
    fun handsOverWhenClosed() {
        // 이슈 5의 작업 넷. tsk_3의 PR이 닫힌다.
        (1..4).forEach { insertOpen(it) }
        jdbcClient.sql("update task set issue_number = 5, created_at = date_add('2026-01-01', interval right(id, 1) hour)").update()
        jdbcClient.sql("update pull_request set state = 'MERGED', ended_at = now(6) where task_id in ('tsk_1', 'tsk_4')").update()
        jdbcClient.sql("insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values ('tsk_9', 'octo/sample', 9, 'develop', 'QUEUED', utc_timestamp(6), utc_timestamp(6))").update()
        jdbcClient.sql("insert into task_prior (task_id, prior_id) values ('tsk_9', 'tsk_3'), ('tsk_9', 'tsk_2')").update()
        fun close(vararg numbers: Int) {
            pullRequests.read = { number ->
                val state: PullRequestState = if (number in numbers) PullRequestState.CLOSED else PullRequestState.OPEN
                PullRequestSnapshot(state, "b".repeat(40), FakePullRequests.OPENED_AT, Instant.parse("2026-01-01T03:00:00Z").takeIf { number in numbers }, updatedAt = FakePullRequests.OPENED_AT)
            }
            trackPullRequests.execute()
        }
        fun priors(): List<String?> = jdbcClient.sql("select prior_id from task_prior where task_id = 'tsk_9' order by prior_id").query(String::class.java).list()

        // 나중에 맡은 tsk_4의 범위가 다르면 대신한 것인지 알 수 없다.
        jdbcClient.sql("update task set scope = 'a' where id = 'tsk_4'").update()
        close(3)
        assertEquals(listOf("tsk_2", "tsk_3"), priors())

        jdbcClient.sql("update task set scope = '' where id = 'tsk_4'").update()
        jdbcClient.sql("update pull_request set state = 'CLOSED' where task_id = 'tsk_4'").update()
        jdbcClient.sql("update pull_request set state = 'OPEN', ended_at = null where task_id = 'tsk_3'").update()
        close(3)
        assertEquals(listOf("tsk_2", "tsk_3"), priors())

        jdbcClient.sql("update pull_request set state = 'MERGED' where task_id = 'tsk_4'").update()
        jdbcClient.sql("update pull_request set state = 'OPEN', ended_at = null where task_id = 'tsk_3'").update()
        close(3)
        // 아직 열린 tsk_2의 PR은 그대로 기다린다.
        assertEquals(listOf("tsk_2", "tsk_4"), priors())
        assertFalse(runNextTask.execute())
        close(2, 3)
        assertEquals(listOf("tsk_4"), priors())
        assertTrue(runNextTask.execute())
    }

    @Test
    @DisplayName("PR 하나를 읽지 못해도 나머지를 읽고, 다음에는 오래 보지 못한 것부터 읽는다")
    fun survivesUnreadablePullRequest() {
        repeat(25) { insertOpen(it + 1) }
        val read: MutableList<Int> = mutableListOf()
        pullRequests.read = { number ->
            read += number
            check(number != 1) { "GitHub" }
            PullRequestSnapshot(PullRequestState.OPEN, "b".repeat(40), FakePullRequests.OPENED_AT, endedAt = null, updatedAt = FakePullRequests.OPENED_AT)
        }

        trackPullRequests.execute()
        assertEquals(20, read.size)
        trackPullRequests.execute()

        // 한 번에 20개까지다. 두 번이면 모두 한 번은 보았다.
        assertEquals((1..25).toSet(), read.toSet())
        assertEquals((1..25).toSet() - read.take(20).toSet(), read.drop(20).take(5).toSet())
        assertEquals(listOf("tsk_1"), jdbcClient.sql("select task_id from pull_request where head_commit is null").query(String::class.java).list())
    }

    @Test
    @DisplayName("읽을 PR을 고를 때, 닫힌 PR마다 기다리는 작업을 모두 훑지 않는다")
    fun findsWithoutScanningQueueForEachClosed() {
        val numbers = "with recursive numbers as (select 1 as n union all select n + 1 from numbers where n < 500)"
        listOf("PR_OPENED" to "tsk_", "QUEUED" to "tsk_later_").forEach { (status, prefix) ->
            jdbcClient.sql(
                "insert into task (id, repo, issue_number, scope, base_branch, status, created_at, updated_at) $numbers " +
                    "select concat('$prefix', n), 'octo/sample', n, '$prefix', 'develop', '$status', utc_timestamp(6), utc_timestamp(6) from numbers",
            ).update()
        }
        jdbcClient.sql("insert into task_prior (task_id, prior_id) values ('tsk_later_500', 'tsk_1')").update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at, ended_at) select id, issue_number, 'CLOSED', 0, updated_at, updated_at from task where status = 'PR_OPENED'").update()
        jdbcClient.sql("analyze table task, task_prior, pull_request").query().listOfRows()

        // 읽은 행의 수는 연결마다 센다. 한 트랜잭션은 한 연결을 쓴다.
        val (found: List<String>, rows: Long) = checkNotNull(
            transactionTemplate.execute {
                val before: Long = readRows()
                pullRequestRepository.findToTrack(20).map { it.taskId.value } to readRows() - before
            },
        )

        assertEquals(listOf("tsk_1"), found)
        // 닫힌 PR 500개와 기다리는 작업 500개를 한 번씩 읽으면 몇 천이고, PR마다 훑으면 25만이다.
        assertTrue(rows < 10_000, "읽은 행: $rows")
    }

    private fun readRows(): Long =
        jdbcClient.sql("show session status like 'Handler_read%'").query { row, _ -> row.getLong("Value") }.list().sum()

    private fun insertOpen(number: Int) {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, status, pr_url, created_at, updated_at) values " +
                "(?, 'octo/sample', ?, 'develop', 'PR_OPENED', ?, utc_timestamp(6), utc_timestamp(6))",
        ).params("tsk_$number", number, "https://github.com/octo/sample/pull/$number").update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at) values (?, ?, 'OPEN', 0, utc_timestamp(6))")
            .params("tsk_$number", number).update()
    }

    private fun pullRequest(id: String): String = jdbcClient
        .sql("select concat_ws('|', pr_number, state, ifnull(head_commit, '-'), person_commits, ifnull(date_format(ended_at, '%Y-%m-%d %H:%i:%s'), '-')) from pull_request where task_id = ?")
        .param(id).query(String::class.java).single()

    private fun ended(state: String): Long = registry.find("ade.pull.requests").tags("state", state).timers().sumOf { it.count() }

    private fun mergedHours(): Double =
        registry.get("ade.pull.requests").tags("state", "MERGED", "helped", "true").timer().totalTime(TimeUnit.SECONDS) / Duration.ofHours(1).seconds
}
