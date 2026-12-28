package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.GoalRepository
import com.ade.storage.ProjectRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// Goal이 만든 이슈 가운데 더 할 것이 없는 것을 GitHub에서 닫고, 멈춘 Goal에 남은 작업을 취소한다. 닫지 못해도 Goal은 나아간다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class GoalCleaner(
    private val goalRepository: GoalRepository,
    private val projectRepository: ProjectRepository,
    private val goalProgressReader: GoalProgressReader,
    private val goalPublisher: GoalPublisher,
    private val goalStopper: GoalStopper,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 끝난 지 하루가 지나면 그만둔다. 저장소가 없어졌거나 권한이 없으면 다시 해도 같다.
    fun cleanAll() = (goalRepository.findUnended() + goalRepository.findToClean(Instant.now(clock).minus(GIVE_UP_AFTER))).forEach {
        try {
            if (it.status.isEnded) goalStopper.cancelTasks(it.id)
            if (projectRepository.findStanding(it.projectId)?.isWritable == true) close(it)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("Goal의 이슈를 정리하지 못했다. 나중에 다시 한다: goal={}, {}", it.id.value, e.toString())
        }
    }

    // 한 번 닿지 않았으면 나머지도 그럴 것이라 다음에 한다.
    private fun close(goal: Goal) {
        val done: Boolean = goalProgressReader.read(goal).filter { it.issue.status != GoalIssueStatus.OPEN && isOpen(it.issue.issue) }
            // 사람이 병합할 수 있는 PR이 남아 있으면 그 이슈도 둔다. 하지 않기로 한 것은 그 이슈의 PR을 모두 닫을 때까지도 둔다. 이슈를 닫은 뒤에는 PR을 닫지 않는다(GoalIssue.isWithdrawing).
            .filter { it.pullRequest?.state != PullRequestState.OPEN && (it.issue.status != GoalIssueStatus.WITHDRAWN || (it.task?.status?.isEnded != false && (goal.revisingSince == null || goal.status.isEnded))) }
            .all { goalPublisher.close(goal, it.issue) }
        if (done && goal.closesIssue && isOpen(goal.issue) && !isTakenOver(goal)) goalPublisher.close(goal)
    }

    // 닫기 전에 사람이 그 이슈에서 새 Goal을 시작했다.
    private fun isTakenOver(goal: Goal): Boolean = goal.isIssueAdopted && goal.issue.number?.let { goalRepository.findByIssue(goal.projectId, it) } != null

    // 만들어졌는지 모르는 것도 든다. 찾아서 닫는다(GoalPublisher).
    private fun isOpen(issue: IssuePublication): Boolean = (issue.number != null || issue.requestedAt != null) && issue.closedAt == null

    companion object {
        private val GIVE_UP_AFTER: Duration = Duration.ofDays(1)
    }
}
