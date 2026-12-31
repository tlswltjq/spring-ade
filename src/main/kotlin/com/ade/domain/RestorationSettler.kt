package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AnalysisRepository
import com.ade.storage.AutoMergeRepository
import com.ade.storage.FiledIssueRepository
import com.ade.storage.GoalRepository
import com.ade.storage.IssueFlowRepository
import com.ade.storage.RestorationRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// DB를 백업에서 되살린 뒤 처음 켤 때, 기다리던 일을 그대로 하지 않게 정리한다. 백업한 뒤에 이미 끝냈거나 취소했을 수 있다.
// 알 수 없는 일은 다시 하지 않고 사람에게 맡긴다. 끊긴 작업을 다시 기다리게 한 뒤(InterruptedTaskRecoverer), 꺼내기 전에 부른다.
@Component
@ConditionalOnWorker
class RestorationSettler(
    private val restorationRepository: RestorationRepository,
    private val taskRepository: TaskRepository,
    private val analysisRepository: AnalysisRepository,
    private val autoMergeRepository: AutoMergeRepository,
    private val issueFlowRepository: IssueFlowRepository,
    private val goalRepository: GoalRepository,
    private val filedIssueRepository: FiledIssueRepository,
    // local에는 없다.
    private val goalDesk: ObjectProvider<GoalDesk>,
    private val fixFinisher: FixFinisher,
    private val taskMover: TaskMover,
    private val inquiryDesk: InquiryDesk,
    private val issueReporter: IssueReporter,
    private val agentContainers: AgentContainers,
    private val workspaceManager: WorkspaceManager,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // 되살린 뒤 처음 켠 것이면 true다. 도중에 서버가 멈추면 다음에 켤 때 처음부터 다시 한다.
    fun settle(): Boolean {
        if (restorationRepository.isSettled()) return false
        // 백업보다 새것이다. 그대로 두면 다른 시도가 고치다 만 파일을 백업에 있는 시도의 결과로 보고 push한다.
        // 강제로 끝난 서버의 container가 아직 거기에 쓰고 있을 수 있어 먼저 멈춘다.
        agentContainers.removeAll()
        workspaceManager.removeAll()
        transactionTemplate.executeWithoutResult {
            taskRepository.find(TaskStatus.QUEUED).forEach { settle(it) }
            taskRepository.find(TaskStatus.ASKED).forEach { settleAsked(it) }
            analysisRepository.find(AnalysisStatus.QUEUED).forEach {
                analysisRepository.reject(it.id, UNKNOWN, Instant.now(clock))
                issueReporter.ended(it.id)
            }
            // 백업한 뒤에 사람이 껐거나 좁혔을 수 있다. 다시 켜는 것은 사람이 한다.
            autoMergeRepository.turnOffAll("서버의 기록을 백업에서 되살려 껐습니다.", Instant.now(clock))
            // 백업한 뒤에 분류한 이슈를 다시 분류해 댓글을 또 달지 않게 한다.
            issueFlowRepository.turnOffAll(Instant.now(clock))
            inquiryDesk.withdrawMergeQuestions()
            // 이슈 자동 처리를 껐으므로 답해도 다시 분류하지 않는다.
            inquiryDesk.withdrawTriageQuestions()
            goalDesk.ifAvailable { desk -> goalRepository.findUnended().forEach { askToContinue(desk, it.id) } }
            // 백업한 뒤에 이미 등록했을 수 있다. GitHub에서 찾아 본 뒤에만 만든다(IssueFiler).
            filedIssueRepository.doubtAll()
            restorationRepository.markSettled(Instant.now(clock))
        }
        return true
    }

    private fun settle(task: Task) {
        // PR을 이미 연 작업이다. 고칠 것이 아직 있으면 PullRequestTracker가 지금의 PR을 보고 다시 시작한다.
        if (task.fixNumber > 0) fixFinisher.finish(task, FixResult.DROPPED)
        // PR을 열었는지는 GitHub에 묻는다. 닿지 않을 수 있어 여기서 하지 않는다(RestoredTaskChecker).
        else restorationRepository.appendUnconfirmed(task.id)
    }

    // 백업한 뒤에 만든 이슈와 병합한 PR이 기록에 없다. 그대로 이어 가면 같은 이슈를 또 만든다.
    // 이미 묻고 있던 것도 백업한 뒤에 답했을 수 있어 거두고 새로 묻는다. 그 질문이 아직 필요하면 이어 간 뒤에 다시 나온다.
    private fun askToContinue(desk: GoalDesk, id: GoalId) {
        val background = "백업한 뒤에 만든 이슈와 병합한 PR은 기록에 없습니다. 이어서 하면 이미 한 일을 다시 나눠 같은 이슈가 생길 수 있습니다. GitHub의 이슈와 PR을 먼저 확인해 주세요."
        desk.ask(checkNotNull(goalRepository.lock(id)), checkNotNull(GoalObstacle.RESTORED.ask(background).ask))
    }

    // 백업한 뒤에 답해 이미 이어 갔을 수 있다. 이어받을 작업 공간도 없다. 연 PR이 있으면 다시 맡길 때 찾는다(TaskPreparer).
    private fun settleAsked(task: Task) {
        if (task.fixNumber > 0) fixFinisher.finish(task, FixResult.DROPPED) else taskMover.move(task, TaskStatus.FAILED, TaskFailure(FailureCause.RESTORED, UNKNOWN))
    }

    companion object {
        const val UNKNOWN = "서버의 기록을 백업에서 되살렸습니다. 백업한 뒤에 이 일이 어떻게 됐는지 알 수 없어 다시 하지 않았습니다. 필요하면 다시 맡겨 주세요."
    }
}
