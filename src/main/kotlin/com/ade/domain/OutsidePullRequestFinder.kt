package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 밖에서 연 PR(ADE의 작업이 열지 않은 것)을 찾아 작업(TaskKind.REVIEW)을 하나씩 붙인다. 그 뒤에는 ADE가 연 PR과 함께 PullRequestTracker가 읽고, 판정은 OutsidePullRequestReviewer가 한다.
// PR을 리뷰하는 프로젝트(ReviewMode)에서, 프로젝트의 기준 branch로 보낸 PR만 본다.
@Component
@ConditionalOnWorker
class OutsidePullRequestFinder(
    private val coordinator: GateCoordinator,
    private val projectCatalog: ProjectCatalog,
    private val autoMergeRepository: AutoMergeRepository,
    private val pullRequests: PullRequests,
    private val taskRepository: TaskRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val pullRequestTracker: PullRequestTracker,
    private val issueTitles: IssueTitles,
    private val projectGate: ProjectGate,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun find() = projectCatalog.findReady().forEach { repository ->
        try {
            if (repository.projectId != null && autoMergeRepository.findPolicy(repository.projectId).mode != ReviewMode.OFF) find(repository)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("열린 PR을 찾지 못했다. 나중에 다시 한다: repo={}, {}", repository.name, e.toString())
        }
    }

    private fun find(repository: TargetRepository) {
        val (opened, skipped) = pullRequests.findOpen(repository.ref, repository.baseBranch).partition { mayReview(it) }
        issueTitles.remember(repository.ref, opened.associate { it.number to it.title })
        val known: Map<Int, PullRequest> = pullRequestRepository.findAll(repository.ref, (opened + skipped).map { it.number }).associateBy { it.number }
        opened.forEach {
            val recorded: PullRequest? = known[it.number]
            when {
                recorded == null -> attach(repository, it)
                // 닫혔던 것을 다시 열었다. 닫힌 PR은 읽지 않으므로 여기서 알려야 다시 본다.
                recorded.state == PullRequestState.CLOSED -> pullRequestTracker.refresh(recorded.taskId)
            }
        }
        skipped.filter { it.number !in known }.forEach { coordinator.explainSkipped(repository, it) }
    }

    // fork에서 보낸 것은 누구나 열 수 있어 맡지 않는다. 초안은 준비가 끝나면 본다. ADE가 연 것과 되돌리는 것(MergeWatcher)은 저마다의 길이 있다.
    private fun mayReview(found: OpenPullRequest): Boolean = found.isFromSameRepository && !found.isDraft && !found.headBranch.startsWith(SERVER_BRANCHES)

    private fun attach(repository: TargetRepository, found: OpenPullRequest) {
        val now: Instant = Instant.now(clock)
        val task = Task(
            id = TaskId.next(),
            repo = repository.name,
            issueNumber = found.number,
            scope = null,
            instruction = null,
            // 맡은 에이전트가 없다. 리뷰는 규칙에 적은 에이전트가 한다.
            agentName = null,
            baseBranch = repository.baseBranch,
            status = TaskStatus.PR_OPENED,
            cancelRequested = false,
            failureReason = null,
            prUrl = found.url,
            createdAt = now,
            updatedAt = now,
            projectId = repository.projectId,
            revisionId = repository.revisionId,
            kind = TaskKind.REVIEW,
        )
        val attached: Boolean = checkNotNull(
            transactionTemplate.execute {
                // GitHub를 읽는 사이에 프로젝트가 멈추거나 막혔을 수 있다.
                val ready: Boolean = projectGate.lockReady(repository.ref) && taskRepository.findByPullRequest(repository.ref, found.number) == null
                if (ready) {
                    taskRepository.append(task)
                    pullRequestRepository.append(PullRequest.opened(task.id, found.url, found.openedAt))
                }
                ready
            },
        )
        if (attached) log.info("밖에서 연 PR을 맡는다: task={}, pr={}", task.id.value, found.url)
    }

    companion object {
        // 서버가 만드는 branch의 처음(Task.branchName, MergeWatcher).
        private const val SERVER_BRANCHES = "ade/"
    }
}
