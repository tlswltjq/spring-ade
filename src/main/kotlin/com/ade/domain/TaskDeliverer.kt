package com.ade.domain

import com.ade.ConditionalOnWorker
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 검증을 통과한 작업을 PR로 내보낸다. 단계마다 상태를 저장해, 어디까지 했는지 DB만 보고 알 수 있게 한다.
@Component
@ConditionalOnWorker
class TaskDeliverer(
    private val workspaceManager: WorkspaceManager,
    private val pullRequestWriter: PullRequestWriter,
    private val pullRequestOpener: PullRequestOpener,
    private val taskMover: TaskMover,
    private val workspaceCleaner: WorkspaceCleaner,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun deliver(task: Task) {
        val hasChanges: Boolean = try {
            workspaceManager.push(task, pullRequestWriter.title(task))
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 작업 공간을 지우지 않는다. agent가 고친 파일이 거기에만 있다.
            log.error("변경을 push하지 못했다: task={}", task.id.value, e)
            taskMover.move(task, TaskStatus.FAILED, failureReason = (e as? ChangeRejectedException)?.reason ?: "변경을 push하지 못했습니다.")
            return
        }
        if (!hasChanges) {
            taskMover.move(task, TaskStatus.NO_CHANGES)
        } else {
            pullRequestOpener.open(taskMover.move(task, TaskStatus.PUSHED))
        }
        workspaceCleaner.clean(task)
    }
}
