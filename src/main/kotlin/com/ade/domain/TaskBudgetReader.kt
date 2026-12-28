package com.ade.domain

import com.ade.storage.TaskAttemptRepository
import org.springframework.stereotype.Component

// 작업이 새 시도에 쓸 수 있는 금액을 읽는다. 작업을 꺼내는 쪽(TaskClaimer)과 기다리는 이유를 말하는 쪽(WaitReader)이 같은 것을 쓴다.
@Component
class TaskBudgetReader(
    private val taskBudgetPolicy: TaskBudgetPolicy,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val goalSpending: GoalSpending,
) {
    // limiting은 이 작업이 상한을 따를 Goal이다. 없을 수 있다.
    fun read(task: Task, limiting: Goal?): TaskBudget =
        TaskBudget(taskBudgetPolicy.limitUsd, taskAttemptRepository.sumCosts(task.id), limiting?.let { goalSpending.remainingUsd(it) })
}
