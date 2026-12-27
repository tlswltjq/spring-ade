package com.ade.application

import com.ade.FakeCiRuns
import com.ade.FakeConflictComparisons
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.domain.CiStatus
import com.ade.domain.ComparedCommits
import com.ade.domain.ComparisonFailedException
import com.ade.domain.ConflictComparison
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.PullRequest
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.TaskId
import com.ade.storage.ConflictComparisonRepository
import com.ade.storage.PullRequestRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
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

// 충돌한 PR을 언제 견주고 언제 견주지 않는지. git으로 견주는 것은 GitConflictComparisonsTest가 본다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class CompareConflictsTest(
    @param:Autowired private val compareConflicts: CompareConflicts,
    @param:Autowired private val trackPullRequests: TrackPullRequests,
    @param:Autowired private val comparisons: FakeConflictComparisons,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val ciRuns: FakeCiRuns,
    @param:Autowired private val repository: ConflictComparisonRepository,
    @param:Autowired private val pullRequestRepository: PullRequestRepository,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task").forEach { jdbcClient.sql("delete from $it").update() }
        pullRequests.reset()
        ciRuns.reset()
        comparisons.reset()
        // PR의 기록을 지우면 함께 지워진다.
        assertEquals(0, jdbcClient.sql("select count(*) from conflict_comparison").query(Int::class.java).single())
    }

    @Test
    @DisplayName("충돌을 알아챈 PR만 견주고, 두 commit 가운데 하나가 바뀌었을 때만 다시 견준다")
    fun comparesOncePerCommits() {
        listOf(1, 2).forEach { insertOpen(it) }
        pullRequests.read = { snapshot(conflicted = it == 1) }
        compareConflicts.execute()
        assertEquals(0, comparisons.compared.size)

        trackPullRequests.execute()
        repeat(3) { compareConflicts.execute() }
        assertEquals(listOf(commits("d", "a")), comparisons.compared)
        assertNotNull(find(1)?.changes)
        assertNull(find(2))
        assertTrue(repository.isCompared(TaskId("tsk_1")))

        // 기준 branch가 앞으로 갔다.
        comparisons.commits = { commits("f", "a") }
        repeat(2) { compareConflicts.execute() }
        assertEquals(listOf(commits("d", "a"), commits("f", "a")), comparisons.compared)

        // 사람이 PR에 commit을 더했다. 새로 견줄 때까지 앞의 것은 지금의 것이 아니다.
        comparisons.commits = { commits("f", "b") }
        pullRequests.read = { snapshot(conflicted = it == 1, head = "b") }
        trackPullRequests.execute()
        assertEquals(false, repository.isCompared(TaskId("tsk_1")))
        compareConflicts.execute()
        assertEquals(commits("f", "b"), find(1)?.commits)
    }

    @Test
    @DisplayName("견주지 못해도 PR을 따라가는 일과 다른 PR의 비교는 이어지고, 같은 두 commit은 세 번까지만 해 본다")
    fun survivesFailure() {
        listOf(1, 2).forEach { insertOpen(it) }
        pullRequests.read = { snapshot(conflicted = true) }
        ciRuns.status = { CiStatus.RUNNING }
        comparisons.compare = { task -> if (task.id.value == "tsk_1") throw ComparisonFailedException("부딪힌 파일이 너무 많아 견주지 않았습니다.") else error("disk") }

        repeat(5) {
            trackPullRequests.execute()
            compareConflicts.execute()
        }

        assertEquals(6, comparisons.compared.size)
        assertEquals(listOf("부딪힌 파일이 너무 많아 견주지 않았습니다. 3", "서버의 저장소에서 두 commit을 견주지 못했습니다. 3"), listOf(1, 2).map { "${find(it)?.failure} ${find(it)?.failures}" })
        assertEquals(listOf("RUNNING", "RUNNING"), jdbcClient.sql("select ci_status from pull_request order by task_id").query(String::class.java).list())

        comparisons.reset()
        comparisons.commits = { commits("f", "a") }
        compareConflicts.execute()
        assertEquals(listOf(null, null), listOf(1, 2).map { find(it)?.failure })
    }

    @Test
    @DisplayName("GitHub에 닿지 않으면 까닭을 적고 다음에 다시 한다. 이미 견준 것은 지우지 않고, 닿지 않는 저장소를 PR마다 기다리지 않는다")
    fun waitsForGitHub() {
        listOf(1, 2).forEach { insertOpen(it) }
        pullRequests.read = { snapshot(conflicted = true) }
        trackPullRequests.execute()
        var asked = 0
        comparisons.commits = { asked++; throw GitHubUnavailableException("502") }
        compareConflicts.execute()
        assertEquals(1, asked)
        assertEquals("GitHub에 닿지 않아 두 branch를 읽지 못했습니다. 1분마다 다시 봅니다.", find(1)?.failure)

        comparisons.reset()
        compareConflicts.execute()
        val compared: ConflictComparison = checkNotNull(find(1))
        assertNotNull(compared.changes)
        comparisons.commits = { throw GitHubUnavailableException("502") }
        compareConflicts.execute()
        assertNotNull(find(1)?.changes)
        assertEquals(compared.checkedAt, find(1)?.checkedAt)
    }

    @Test
    @DisplayName("사람이 PR의 기준 branch를 바꿨으면 엉뚱한 branch와 견주지 않고, 그사이 풀렸으면 적지 않는다")
    fun checksPullRequestAgain() {
        listOf(1, 2).forEach { insertOpen(it) }
        pullRequests.read = { snapshot(conflicted = true) }
        trackPullRequests.execute()
        pullRequests.read = { if (it == 1) snapshot(conflicted = true, base = "release") else snapshot(conflicted = false) }

        compareConflicts.execute()

        assertEquals("PR의 기준 branch가 작업을 맡길 때의 main에서 release로 바뀌었습니다.", find(1)?.failure)
        assertNull(find(2))
        assertEquals(0, comparisons.compared.size)
    }

    private fun find(number: Int): ConflictComparison? = repository.find(TaskId("tsk_$number"))

    private fun commits(base: String, head: String) = ComparedCommits(base.repeat(40), head.repeat(40))

    private fun snapshot(conflicted: Boolean, head: String = "a", base: String = "main") =
        PullRequestSnapshot(PullRequestState.OPEN, head.repeat(40), FakePullRequests.OPENED_AT, endedAt = null, updatedAt = FakePullRequests.OPENED_AT, conflicted, baseBranch = base)

    private fun insertOpen(number: Int) {
        val url = "https://github.com/octo/sample/pull/$number"
        jdbcClient.sql("insert into task (id, repo, issue_number, base_branch, status, pr_url, created_at, updated_at) values (?, 'octo/sample', ?, 'main', 'PR_OPENED', ?, utc_timestamp(6), utc_timestamp(6))")
            .params("tsk_$number", number, url).update()
        transactionTemplate.executeWithoutResult { pullRequestRepository.append(PullRequest.opened(TaskId("tsk_$number"), url, FakePullRequests.OPENED_AT)) }
    }
}
