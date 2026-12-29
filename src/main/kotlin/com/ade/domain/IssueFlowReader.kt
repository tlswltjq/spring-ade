package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.InquiryRepository
import com.ade.storage.IssueAssignmentRepository
import com.ade.storage.IssueFlowRepository
import com.ade.storage.IssueTriageRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component

// 이슈 자동 처리의 설정과, 최근에 분류했거나 `ade` 라벨로 맡긴 이슈를 읽는다. 볼 수 있는 프로젝트인지는 부르는 쪽이 ProjectAccess로 먼저 확인한다.
@Component
@ConditionalOnAppMode
class IssueFlowReader(
    private val issueFlowRepository: IssueFlowRepository,
    private val issueTriageRepository: IssueTriageRepository,
    private val issueAssignmentRepository: IssueAssignmentRepository,
    private val inquiryRepository: InquiryRepository,
    private val issueTitles: IssueTitles,
    private val triageAgentChooser: TriageAgentChooser,
    private val triageLimits: TriageLimits,
    private val clock: Clock,
) {
    fun read(project: Project): IssueFlow {
        val assignedNumbers: List<Int> = issueAssignmentRepository.findRecentNumbers(project.id, IssueFlow.MAX_RECENT)
        val triages: Map<Int, IssueTriage> = issueTriageRepository.findRecent(project.id, IssueFlow.MAX_RECENT).associateBy { it.issueNumber }
        val numbers: List<Int> = (triages.keys + assignedNumbers).sortedDescending().take(IssueFlow.MAX_RECENT)
        val titles: Map<Int, String> = issueTitles.findAll(project.ref, numbers)
        val assignments: Map<Int, IssueAssignment> = issueAssignmentRepository.findLatest(project.id, numbers)
        val questions: Map<Int?, InquiryId> = inquiryRepository.findOpenTriages(project.id).associate { it.issueNumber to it.id }
        val tasks: Map<Int, TaskId> = issueAssignmentRepository.findLatestTasks(project.id, numbers)
        return IssueFlow(
            project = project,
            policy = issueFlowRepository.findPolicy(project.id),
            obstacle = triageAgentChooser.findObstacle(project),
            recent = numbers.map { TriagedIssue(it, triages[it], titles[it], assignments[it], tasks[it], questions[it]) },
            startedLastDay = issueTriageRepository.countStartedSince(project.id, Instant.now(clock).minus(DAY)),
            perDay = triageLimits.perDay,
        )
    }

    companion object {
        private val DAY: Duration = Duration.ofDays(1)
    }
}
