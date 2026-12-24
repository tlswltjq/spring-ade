package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.PullRequestRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 열린 PR이 어떻게 됐는지 GitHub에서 읽어 저장한다. 서버가 꺼져 있던 사이의 일도 켠 뒤에 읽는다.
@Component
@ConditionalOnWorker
class PullRequestTracker(
    private val pullRequestRepository: PullRequestRepository,
    private val pullRequests: PullRequests,
    private val taskReader: TaskReader,
    private val runMetrics: RunMetrics,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 본 지 오래된 것부터 본다.
    fun track() = pullRequestRepository.findOpen(BATCH).forEach {
        // 읽지 못해도 맨 뒤로 보낸다. 없어진 저장소의 PR이 다른 PR을 막지 않는다.
        transactionTemplate.executeWithoutResult { _ -> pullRequestRepository.markChecked(it.taskId, Instant.now(clock)) }
        try {
            track(it)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("PR을 읽지 못했다. 나중에 다시 한다: task={}, pr={}, {}", it.taskId.value, it.number, e.toString())
        }
    }

    private fun track(known: PullRequest) {
        val repo: String = taskReader.read(known.taskId).repo
        val now: PullRequestSnapshot = pullRequests.read(repo, known.number)
        if (now.state == PullRequestState.OPEN && now.headCommit == known.headCommit) return
        val personCommits: Int = if (now.headCommit == known.headCommit) known.personCommits else pullRequests.countPersonCommits(repo, known.number)
        transactionTemplate.executeWithoutResult {
            pullRequestRepository.update(known.taskId, now, personCommits)
            if (now.endedAt != null) runMetrics.pullRequestEnded(now.state, Duration.between(now.openedAt, now.endedAt), personCommits > 0)
        }
    }

    companion object {
        // 한 번에 읽는 수. 1분마다 읽으면 GitHub의 요청 한도(한 시간에 5,000번)에 한참 못 미친다.
        private const val BATCH = 20
    }
}
