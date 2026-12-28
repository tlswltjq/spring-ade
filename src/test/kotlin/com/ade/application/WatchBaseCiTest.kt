package com.ade.application

import com.ade.FakeCiRuns
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.domain.AfterMerge
import com.ade.domain.CiStatus
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.TaskId
import com.ade.storage.BaseCiRepository
import com.ade.storage.PullRequestRepository
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 사람이 병합한 PR의 commit이 기준 branch에서 돈 CI를 따라가는 흐름. GitHub는 가짜다. 서버가 병합한 것은 AutoMergeTest가 본다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class WatchBaseCiTest(
    @param:Autowired private val trackPullRequests: TrackPullRequests,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val ciRuns: FakeCiRuns,
    @param:Autowired private val baseCiRepository: BaseCiRepository,
    @param:Autowired private val pullRequestRepository: PullRequestRepository,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    // CI를 물은 commit.
    private val asked: MutableList<String> = mutableListOf()

    // commit마다의 CI. 여기에 없으면 실행이 없다.
    private val runs: MutableMap<String, CiStatus> = mutableMapOf()
    private var mergedAt: Instant = Instant.now()

    @BeforeEach
    fun clean() {
        listOf("task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        pullRequests.reset()
        ciRuns.reset()
        pullRequests.read = { number -> PullRequestSnapshot(PullRequestState.MERGED, "b".repeat(40), FakePullRequests.OPENED_AT, mergedAt, updatedAt = mergedAt, mergeCommit = "m$number") }
        ciRuns.status = { commit ->
            asked += commit
            runs[commit]
        }
    }

    @Test
    @DisplayName("사람이 병합한 PR의 CI가 도는 중에서 실패로 바뀌고, 기준 branch가 다시 통과하면 풀렸다고 적는다. 그 뒤에는 읽지 않는다")
    fun followsUntilRecovered() {
        listOf(1, 2).forEach { insertOpen(it) }
        // 다른 branch에 병합한 것은 따로다.
        insertOpen(3, baseBranch = "release")
        runs += mapOf("m1" to CiStatus.RUNNING, "m2" to CiStatus.RUNNING, "m3" to CiStatus.RUNNING)
        track()
        assertEquals(List(3) { "WATCHING false" }, listOf(1, 2, 3).map { baseCi(it) })

        runs += mapOf("m1" to CiStatus.FAILED, "m2" to CiStatus.FAILED, "m3" to CiStatus.FAILED, FakePullRequests.BASE to CiStatus.FAILED)
        track()
        assertEquals(List(3) { "FAILED false" }, listOf(1, 2, 3).map { baseCi(it) })
        asked.clear()
        track()
        // 같은 branch는 한 번만 읽는다.
        assertEquals(List(2) { FakePullRequests.BASE }, asked)
        assertEquals("FAILED false", baseCi(1))

        // 기준 branch에서 보지 못한 것은 고쳐진 것이 아니다.
        runs -= FakePullRequests.BASE
        track()
        runs[FakePullRequests.BASE] = CiStatus.STOPPED
        track()
        assertEquals("FAILED false", baseCi(1))
        // release의 것은 아직 볼 때가 아니다.
        runs[FakePullRequests.BASE] = CiStatus.PASSED
        listOf("tsk_1", "tsk_2").forEach { due(it) }
        trackPullRequests.execute()
        assertEquals(listOf("FAILED true", "FAILED true", "FAILED false"), listOf(1, 2, 3).map { baseCi(it) })
        track()
        assertEquals("FAILED true", baseCi(3))
        asked.clear()
        track()
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    @DisplayName("PR 하나의 CI가 풀리면 보기를 그만둔 것도 묻는다. 다른 workflow가 실패한 PR까지 풀린 것으로 적지 않는다")
    fun keepsOthersBroken() {
        listOf(1, 2, 3).forEach { insertOpen(it) }
        runs += mapOf("m1" to CiStatus.FAILED, "m2" to CiStatus.FAILED, "m3" to CiStatus.FAILED, FakePullRequests.BASE to CiStatus.FAILED)
        track()
        assertEquals(List(3) { "FAILED false" }, listOf(1, 2, 3).map { baseCi(it) })

        runs[FakePullRequests.BASE] = CiStatus.PASSED
        ciRuns.unrecovered += "m1"
        // 1과 3은 보기를 그만두었다. 2가 풀려 함께 묻는다.
        jdbcClient.sql("update pull_request set after_next_check_at = null where task_id in ('tsk_1', 'tsk_3')").update()
        due("tsk_2")
        trackPullRequests.execute()
        assertEquals(listOf("FAILED false", "FAILED true", "FAILED true"), listOf(1, 2, 3).map { baseCi(it) })
    }

    @Test
    @DisplayName("CI가 없거나 취소됐거나 끝나지 않거나, 병합한 commit을 모르면 통과로 세지 않는다. 다른 workflow가 시작할 시간을 준다")
    fun neverCountsUnknownAsPassed() {
        (1..4).forEach { insertOpen(it) }
        runs += mapOf("m1" to CiStatus.PASSED, "m2" to CiStatus.STOPPED, "m3" to CiStatus.RUNNING)
        fun after(age: Duration): List<String> {
            jdbcClient.sql("update pull_request set after_since = ?").param(LocalDateTime.now(ZoneOffset.UTC).minus(age)).update()
            track()
            return (1..4).map { baseCi(it).substringBefore(' ') }
        }
        track()

        assertEquals(listOf("WATCHING", "WATCHING", "WATCHING", "WATCHING"), after(Duration.ofMinutes(9)))
        assertEquals(listOf("PASSED", "UNKNOWN", "WATCHING", "WATCHING"), after(Duration.ofMinutes(11)))
        assertEquals(listOf("PASSED", "UNKNOWN", "WATCHING", "UNKNOWN"), after(Duration.ofMinutes(31)))
        assertEquals(listOf("PASSED", "UNKNOWN", "UNKNOWN", "UNKNOWN"), after(Duration.ofHours(25)))

        pullRequests.read = { PullRequestSnapshot(PullRequestState.MERGED, "b".repeat(40), FakePullRequests.OPENED_AT, mergedAt, updatedAt = mergedAt, mergeCommit = null) }
        insertOpen(5)
        track()
        assertEquals("UNKNOWN false", baseCi(5))
    }

    @Test
    @DisplayName("사람이 다른 branch로 돌려 병합한 것은 모르는 것으로 둔다")
    fun leavesRetargeted() {
        insertOpen(1)
        pullRequests.read = { PullRequestSnapshot(PullRequestState.MERGED, "b".repeat(40), FakePullRequests.OPENED_AT, mergedAt, updatedAt = mergedAt, baseBranch = "release", mergeCommit = "m1") }
        track()
        assertEquals("UNKNOWN false", baseCi(1))
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    @DisplayName("전에 병합한 PR은 확인하지 않은 채로 두고 GitHub에 묻지 않는다. 닫힌 PR도 보지 않는다")
    fun leavesOldOnes() {
        insertOpen(1)
        jdbcClient.sql("update pull_request set state = 'MERGED', ended_at = utc_timestamp(6)").update()
        insertOpen(2)
        pullRequests.read = { PullRequestSnapshot(PullRequestState.CLOSED, "b".repeat(40), FakePullRequests.OPENED_AT, mergedAt, updatedAt = mergedAt) }

        repeat(2) { track() }

        assertEquals(emptyList<String>(), asked)
        listOf(1, 2).forEach { assertNull(pullRequestRepository.find(TaskId("tsk_$it"))?.baseCi) }
    }

    @Test
    @DisplayName("GitHub에 닿지 않는 것은 뒤로 미루고 다른 것을 본다. 하루가 지나면 모르는 것으로 둔다")
    fun survivesGitHubFailure() {
        listOf(1, 2).forEach { insertOpen(it) }
        ciRuns.status = { if (it == "m1") throw GitHubUnavailableException("닿지 않는다") else CiStatus.FAILED }
        track()
        track()
        assertEquals(listOf("WATCHING false", "FAILED false"), listOf(1, 2).map { baseCi(it) })
        // 미룬 것은 바로 다시 묻지 않는다.
        ciRuns.status = { CiStatus.FAILED }
        trackPullRequests.execute()
        assertEquals("WATCHING false", baseCi(1))

        ciRuns.status = { throw GitHubUnavailableException("닿지 않는다") }
        jdbcClient.sql("update pull_request set after_failing_since = ?").param(LocalDateTime.now(ZoneOffset.UTC).minusHours(25)).update()
        track()
        // 실패한 것은 실패한 채다.
        assertEquals(listOf("UNKNOWN false", "FAILED false"), listOf(1, 2).map { baseCi(it) })
    }

    @Test
    @DisplayName("실패한 채 일주일이 지나면 더 묻지 않지만 실패로 남는다. 그 뒤에 같은 branch가 고쳐진 것을 보면 함께 풀린다")
    fun stopsAskingAfterWeek() {
        insertOpen(1)
        runs += mapOf("m1" to CiStatus.FAILED, "m2" to CiStatus.FAILED, FakePullRequests.BASE to CiStatus.FAILED)
        track()
        jdbcClient.sql("update pull_request set after_since = ?").param(LocalDateTime.now(ZoneOffset.UTC).minusDays(8)).update()
        track()
        asked.clear()
        trackPullRequests.execute()
        assertEquals(emptyList<String>(), asked)
        assertEquals("FAILED false", baseCi(1))
        assertNull(jdbcClient.sql("select after_next_check_at from pull_request").query(LocalDateTime::class.java).optional().orElse(null))

        insertOpen(2)
        track()
        runs[FakePullRequests.BASE] = CiStatus.PASSED
        due("tsk_2")
        trackPullRequests.execute()
        assertEquals(listOf("FAILED true", "FAILED true"), listOf(1, 2).map { baseCi(it) })
    }

    @Test
    @DisplayName("병합한 것을 나중에 읽어도, 서버가 먼저 끝까지 본 결과를 지우지 않는다")
    fun keepsWhatWasAlreadySeen() {
        insertOpen(1)
        val task = TaskId("tsk_1")
        baseCiRepository.save(task, "m1", AfterMerge.PASSED, mergedAt, nextCheckAt = null)

        track()

        assertEquals("1|MERGED|PASSED|m1", jdbcClient.sql("select concat_ws('|', pr_number, state, after_status, merge_commit) from pull_request").query(String::class.java).single())
        assertEquals(emptyList<String>(), asked)
    }

    // 볼 때가 된 것으로 하고 본다. 처음에는 병합한 것을 알고 바로 그 CI까지 본다.
    private fun track() {
        jdbcClient.sql("update pull_request set after_next_check_at = utc_timestamp(6) - interval 1 second where after_next_check_at is not null").update()
        trackPullRequests.execute()
    }

    private fun due(id: String) = jdbcClient.sql("update pull_request set after_next_check_at = utc_timestamp(6) - interval 1 second where task_id = ?").param(id).update()

    private fun baseCi(number: Int): String = checkNotNull(pullRequestRepository.find(TaskId("tsk_$number"))?.baseCi).let { "${it.status} ${it.isRecovered}" }

    private fun insertOpen(number: Int, baseBranch: String = "develop") {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, base_branch, status, pr_url, created_at, updated_at) values " +
                "(?, 'octo/sample', ?, ?, 'PR_OPENED', ?, utc_timestamp(6), utc_timestamp(6))",
        ).params("tsk_$number", number, baseBranch, "https://github.com/octo/sample/pull/$number").update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at) values (?, ?, 'OPEN', 0, utc_timestamp(6))").params("tsk_$number", number).update()
    }
}
