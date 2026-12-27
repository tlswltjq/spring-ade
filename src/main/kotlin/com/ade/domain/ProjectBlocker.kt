package com.ade.domain

import com.ade.storage.AnalysisRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.TaskRepository
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 저장소를 볼 권한을 잃은 프로젝트를 막고, 실행 중인 작업과 분석, 설정의 확인을 취소한다. 기다리는 것은 그대로 둔다. 막힌 동안에는 꺼내지 않는다(ProjectGate).
@Component
class ProjectBlocker(
    private val projectMover: ProjectMover,
    private val projectRepository: ProjectRepository,
    private val taskRepository: TaskRepository,
    private val analysisRepository: AnalysisRepository,
    private val taskCanceler: TaskCanceler,
    private val analysisCanceler: AnalysisCanceler,
    // local에는 없다.
    private val verificationQueue: ObjectProvider<VerificationQueue>,
    private val transactionTemplate: TransactionTemplate,
) {
    // 이번에 막았으면 true다. 이미 막혔으면 false지만, 지난번에 취소를 다 하지 못했을 수 있어 실행 중인 것은 다시 취소한다.
    // push를 시작한 작업은 취소를 받지 않는다. push하기 바로 앞에서 스스로 멈춘다(TaskDeliverer).
    fun block(id: ProjectId, reason: String): Boolean {
        val blocked: Boolean = projectMover.block(id, reason)
        if (projectRepository.find(id)?.state == ProjectState.BLOCKED) {
            taskRepository.findRunning(id).forEach { taskCanceler.cancelRunning(it.id) }
            analysisRepository.findRunning(id).forEach { analysisCanceler.cancelRunning(it.id) }
            verificationQueue.ifAvailable { queue -> cancelVerifications(queue, id) }
        }
        return blocked
    }

    private fun cancelVerifications(queue: VerificationQueue, id: ProjectId) = transactionTemplate.executeWithoutResult {
        if (projectRepository.lock(id)?.state == ProjectState.BLOCKED) queue.cancelAll(id, "저장소를 볼 권한을 잃어 그만두었습니다.")
    }
}
