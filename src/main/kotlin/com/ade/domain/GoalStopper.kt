package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.GoalRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 사람이 Goal을 멈춘다. 이미 연 PR은 그대로 둔다.
@Component
@ConditionalOnAppMode
class GoalStopper(
    private val goalRepository: GoalRepository,
    private val goalDesk: GoalDesk,
    private val taskCanceler: TaskCanceler,
    private val taskReader: TaskReader,
    private val taskFixReader: TaskFixReader,
    private val transactionTemplate: TransactionTemplate,
) {
    // 이미 멈췄으면 그대로 돌려준다. 끝났으면 GoalEndedException이다. note는 멈춘 Goal에 남길 말이다.
    fun stop(id: GoalId, note: String? = null): Goal {
        val stopped: Goal = checkNotNull(
            transactionTemplate.execute {
                val goal: Goal = goalRepository.lock(id) ?: throw GoalNotFoundException()
                if (goal.status == GoalStatus.STOPPED) goal else goalDesk.end(goal, GoalStatus.STOPPED, note)
            },
        )
        // 멈춘 것을 저장한 뒤에 취소한다. 그사이 새 작업이 생기거나 시작하지 않고, Goal을 잠근 채 작업을 잠그지 않는다. 여기서 서버가 멈추면 GoalCleaner가 이어서 한다.
        cancelTasks(id)
        return stopped
    }

    // Goal의 기다리거나 실행 중이거나 사람에게 물어 둔 작업을 취소한다. 사람이 PR의 댓글로 따로 시킨 것은 둔다.
    fun cancelTasks(id: GoalId) = goalRepository.findActiveTasks(id).forEach {
        if (taskFixReader.findCurrent(taskReader.read(it))?.cause !is FixCause.ReviewRequest) cancel(it)
    }

    fun cancel(id: TaskId) {
        try {
            taskCanceler.cancel(id)
        } catch (_: TaskNotCancelableException) {
            // 이미 push를 시작했거나 그사이 끝났다.
        }
    }
}
