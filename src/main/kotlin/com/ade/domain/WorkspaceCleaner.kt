package com.ade.domain

import com.ade.ConditionalOnWorker
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 다 쓴 작업 공간을 지운다. 지우지 못해도 작업의 결과는 바뀌지 않는다.
@Component
@ConditionalOnWorker
class WorkspaceCleaner(
    private val workspaceManager: WorkspaceManager,
    private val taskReader: TaskReader,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 서버를 시작할 때 부른다. 작업을 끝낸 뒤 작업 공간을 지우기 전에 서버가 멈췄으면 남는다.
    fun cleanFinished() {
        for (id: TaskId in workspaceManager.findAll()) {
            val history: TaskHistory = try {
                taskReader.readHistory(id)
            } catch (e: TaskNotFoundException) {
                // 이 서버가 만든 것이 아니다.
                continue
            }
            val resultIsUsed: Boolean = history.task.status == TaskStatus.PR_OPENED || history.task.status == TaskStatus.NO_CHANGES
            val hasNoResult: Boolean = history.task.status in setOf(TaskStatus.FAILED, TaskStatus.CANCELED) &&
                history.attempts.lastOrNull()?.status != AttemptStatus.SUCCEEDED
            if (resultIsUsed || hasNoResult) clean(history.task)
        }
    }

    fun clean(task: Task) {
        try {
            workspaceManager.remove(task)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("작업 공간을 지우지 못했다: task={}", task.id.value, e)
        }
    }
}
