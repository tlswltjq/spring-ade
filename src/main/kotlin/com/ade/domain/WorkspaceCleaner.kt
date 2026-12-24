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

    // 서버를 시작할 때, 끊긴 작업을 다시 기다리게 한 뒤에 부른다. 작업 공간을 지우기 전에 서버가 멈췄으면 남는다.
    // agent가 끝났고 아직 push하지 않은 것만 남긴다. 이어 가거나 사람이 볼 수 있다.
    fun cleanUnused() {
        for (id: TaskId in workspaceManager.findAll()) {
            val history: TaskHistory = try {
                taskReader.readHistory(id)
            } catch (e: TaskNotFoundException) {
                // 이 서버가 만든 것이 아니다.
                continue
            }
            val isDelivered: Boolean = history.task.status in setOf(TaskStatus.PUSHED, TaskStatus.PR_OPENED, TaskStatus.NO_CHANGES)
            if (isDelivered || history.attempts.lastOrNull()?.status != AttemptStatus.SUCCEEDED) clean(history.task)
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
