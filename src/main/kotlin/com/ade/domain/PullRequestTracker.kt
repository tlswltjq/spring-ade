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

// 열린 PR과 그 CI가 어떻게 됐는지 GitHub에서 읽어 저장하고, CI가 실패했으면 고치기를 시작한다. 서버가 꺼져 있던 사이의 일도 켠 뒤에 읽는다.
@Component
@ConditionalOnWorker
class PullRequestTracker(
    private val pullRequestRepository: PullRequestRepository,
    private val pullRequests: PullRequests,
    private val ciRuns: CiRuns,
    private val taskReader: TaskReader,
    private val fixStarter: FixStarter,
    private val fixFinisher: FixFinisher,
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
        val task: Task = taskReader.read(known.taskId)
        val now: PullRequestSnapshot = pullRequests.read(task.repo, known.number)
        if (now.state != PullRequestState.OPEN || now.headCommit != known.headCommit) save(known, now, task.repo)
        if (now.state == PullRequestState.OPEN) {
            trackCi(task, now.headCommit, known.ciStatus.takeIf { now.headCommit == known.headCommit })
        } else if (task.status == TaskStatus.QUEUED) {
            dropFix(task)
        }
    }

    private fun save(known: PullRequest, now: PullRequestSnapshot, repo: String) {
        val personCommits: Int = if (now.headCommit == known.headCommit) known.personCommits else pullRequests.countPersonCommits(repo, known.number)
        transactionTemplate.executeWithoutResult {
            pullRequestRepository.update(known.taskId, now, personCommits)
            if (now.endedAt != null) runMetrics.pullRequestEnded(now.state, Duration.between(now.openedAt, now.endedAt), personCommits > 0)
        }
    }

    // 지금의 마지막 commit만 본다. 앞의 commit에서 늦게 끝난 CI에는 움직이지 않는다.
    private fun trackCi(task: Task, headCommit: String, known: CiStatus?) {
        if (known == CiStatus.PASSED) return
        val status: CiStatus? = ciRuns.readStatus(task.repo, headCommit)
        if (status != known) transactionTemplate.executeWithoutResult { pullRequestRepository.updateCi(task.id, status) }
        if (status == CiStatus.FAILED) fixStarter.start(task, headCommit)
    }

    // 고치기를 기다리는 사이에 PR이 끝났다. 그대로 두면 자원이 날 때까지 진행 중인 작업으로 남는다. 이미 실행 중이면 그 worker가 끝낸다.
    private fun dropFix(task: Task) {
        try {
            fixFinisher.finish(task, FixResult.DROPPED)
        } catch (e: IllegalTaskTransitionException) {
            log.info("그사이 worker가 꺼냈다: task={}", task.id.value)
        }
    }

    companion object {
        // 한 번에 읽는 수. 1분마다 읽으면 GitHub의 요청 한도(한 시간에 5,000번)를 넘지 않는다. PR마다 많아야 서너 번 부른다.
        private const val BATCH = 20
    }
}
