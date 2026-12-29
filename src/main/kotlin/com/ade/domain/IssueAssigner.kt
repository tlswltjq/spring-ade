package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.IssueAssignmentRepository
import com.ade.storage.IssueFlowRepository
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// `ade` 라벨이 붙은 이슈를 찾아 작업을 시작하고, 라벨을 뗀 이슈의 작업은 멈춘다. 시작은 이슈 자동 처리를 켠 프로젝트에서만 한다.
// 시작하기를 기다리는 작업은 프로젝트마다 하나만 둔다. 급한 이슈에 나중에 라벨을 붙여도 먼저 시작할 수 있다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class IssueAssigner(
    private val projectCatalog: ProjectCatalog,
    private val issueFlowRepository: IssueFlowRepository,
    private val issueAssignmentRepository: IssueAssignmentRepository,
    private val issueTracker: IssueTracker,
    private val adeLabelReader: AdeLabelReader,
    private val assignmentStarter: AssignmentStarter,
    private val assignmentStopper: AssignmentStopper,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun assignAll() {
        try {
            assignmentStopper.stopReleased()
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("라벨을 뗀 이슈의 작업을 멈추지 못했다. 나중에 다시 한다: {}", e.toString())
        }
        projectCatalog.findReady().forEach { repository ->
            try {
                repository.projectId?.let { assign(repository, it) }
            } catch (e: Exception) {
                rethrowIfInterrupted(e)
                // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
                log.warn("`ade` 라벨이 붙은 이슈를 확인하지 못했다. 나중에 다시 한다: repo={}, {}", repository.name, e.toString())
            }
        }
    }

    private fun assign(repository: TargetRepository, projectId: ProjectId) {
        val policy: IssueFlowPolicy = issueFlowRepository.findPolicy(projectId)
        val since: Instant = policy.since ?: return
        // 버그부터, 먼저 등록한 것부터 한다.
        val labeled: List<OpenIssue> = issueTracker.findOpen(repository.ref, IssueLabel.ADE).filter { it.isForAde }.sortedWith(compareBy({ !it.has(IssueLabel.BUG) }, { it.number }))
        adeLabelReader.keepOnly(projectId, labeled.map { it.number }.toSet())
        val latest: Map<Int, IssueAssignment> = issueAssignmentRepository.findLatest(projectId, labeled.map { it.number })
        forEachIssue(labeled, onFailure = { issue, e -> log.warn("이슈의 작업을 시작하지 못했다. 나중에 다시 한다: repo={}, issue={}, {}", repository.name, issue.number, e.toString()) }) { issue ->
            val label: AdeLabel? = adeLabelReader.read(repository.ref, projectId, issue)
            if (label != null && isDue(label, latest[issue.number], policy, since)) assignmentStarter.start(repository, projectId, issue, label)
        }
    }

    // 같은 라벨로는 한 번만 시작하거나 거절한다. 설정을 켜기 전에 붙인 라벨은 보지 않는다. 백업에서 되살린 뒤 이미 끝낸 이슈를 다시 시작하지 않는다.
    private fun isDue(label: AdeLabel, latest: IssueAssignment?, policy: IssueFlowPolicy, since: Instant): Boolean = when {
        latest != null && !label.at.isAfter(latest.labeledAt) -> false
        label.at.isBefore(since.minus(CLOCK_SKEW)) -> false
        // ADE가 붙인 뒤에 '분류만'으로 바꿨으면 사람이 다시 붙일 때까지 기다린다.
        else -> label.by != null || policy.mode == IssueFlowMode.AUTO
    }

    companion object {
        // 설정을 켠 시각은 이 서버의 시계고 라벨을 붙인 시각은 GitHub의 시계다.
        private val CLOCK_SKEW: Duration = Duration.ofMinutes(1)
    }
}
