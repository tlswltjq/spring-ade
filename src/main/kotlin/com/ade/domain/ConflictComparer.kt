package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.ConflictComparisonRepository
import com.ade.storage.PullRequestRepository
import java.time.Clock
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 충돌한 PR을 기준 branch와 견줘 적어 둔다. 충돌은 PullRequestTracker가 알아채고, 여기서는 적힌 것만 본다.
// PR을 따라가는 thread에서 하지 않는다. 저장소를 받고 견주는 동안 다른 PR의 CI와 댓글을 보지 못한다.
@Component
@ConditionalOnWorker
class ConflictComparer(
    private val conflictComparisonRepository: ConflictComparisonRepository,
    private val conflictComparisons: ConflictComparisons,
    private val pullRequestRepository: PullRequestRepository,
    private val pullRequests: PullRequests,
    private val taskReader: TaskReader,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 두 branch의 마지막 commit이 바뀐 것만 다시 견준다.
    fun compare() {
        // 닿지 않는 저장소를 PR마다 기다리지 않는다.
        val unreachable: MutableSet<String> = mutableSetOf()
        conflictComparisonRepository.findConflicted().forEach { id ->
            try {
                val task: Task = taskReader.read(id)
                if (task.repository.key !in unreachable) compare(task, unreachable)
            } catch (e: Exception) {
                rethrowIfInterrupted(e)
                log.warn("충돌한 PR을 견주지 못했다. 나중에 다시 한다: task={}, {}", id.value, e.toString())
            }
        }
    }

    private fun compare(task: Task, unreachable: MutableSet<String>) {
        val known: ConflictComparison? = conflictComparisonRepository.find(task.id)
        var commits: ComparedCommits? = null
        try {
            commits = conflictComparisons.readCommits(task)
            if (commits == known?.commits && (known.changes != null || known.isGivenUp)) return conflictComparisonRepository.markChecked(task.id, Instant.now(clock))
            val now: PullRequestSnapshot = pullRequests.read(task.repository, checkNotNull(pullRequestRepository.find(task.id)).number)
            // 그사이 끝났거나 풀렸다. PullRequestTracker가 곧 적는다.
            if (now.state != PullRequestState.OPEN || now.conflicted == false) return
            if (now.baseBranch != null && now.baseBranch != task.baseBranch) throw ComparisonFailedException("PR의 기준 branch가 작업을 맡길 때의 ${task.baseBranch}에서 ${now.baseBranch}로 바뀌었습니다.")
            save(task, commits, conflictComparisons.compare(task, commits), failure = null, failures = 0)
        } catch (e: GitHubUnavailableException) {
            unreachable += task.repository.key
            // 견준 것이 있으면 둔다. 언제 마지막으로 확인했는지는 화면에 나온다.
            if (known == null) save(task, commits = null, changes = null, "GitHub에 닿지 않아 두 branch를 읽지 못했습니다. 1분마다 다시 봅니다.", failures = 0)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("충돌한 PR을 견주지 못했다: task={}, {}", task.id.value, e.toString())
            val reason: String = (e as? ComparisonFailedException)?.reason ?: "서버의 저장소에서 두 commit을 견주지 못했습니다."
            if (commits != null) save(task, commits, changes = null, reason, failures = if (commits == known?.commits) known.failures + 1 else 1)
            else if (known?.changes == null) save(task, commits = null, changes = null, reason, failures = 0)
        }
    }

    private fun save(task: Task, commits: ComparedCommits?, changes: ComparedChanges?, failure: String?, failures: Int) {
        val now: Instant = Instant.now(clock)
        conflictComparisonRepository.save(ConflictComparison(task.id, commits, changes, failure, failures, comparedAt = now, checkedAt = now))
    }
}
