package com.ade.domain

import com.ade.ConditionalOnWorker
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// agent가 끝난 작업을 PR로 내보낸다. 단계마다 상태를 저장해, 어디까지 했는지 DB만 보고 알 수 있게 한다.
@Component
@ConditionalOnWorker
class TaskDeliverer(
    private val changePublisher: ChangePublisher,
    private val taskMover: TaskMover,
    private val workspaceCleaner: WorkspaceCleaner,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun deliver(task: Task, agentResponse: String?, checks: List<CheckRun>) {
        val hasChanges: Boolean = try {
            changePublisher.push(task)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 작업 공간을 지우지 않는다. agent가 고친 파일이 거기에만 있다.
            log.error("변경을 push하지 못했다: task={}", task.id.value, e)
            taskMover.move(task, TaskStatus.FAILED, failureReason = "변경을 push하지 못했습니다.")
            return
        }
        if (!hasChanges) {
            taskMover.move(task, TaskStatus.NO_CHANGES)
        } else {
            openPullRequest(taskMover.move(task, TaskStatus.PUSHED), agentResponse, checks)
        }
        workspaceCleaner.clean(task)
    }

    private fun openPullRequest(pushed: Task, agentResponse: String?, checks: List<CheckRun>) {
        val prUrl: String = try {
            changePublisher.openPullRequest(pushed, agentResponse, checks)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 응답만 받지 못했고 PR은 열렸을 수 있다. PUSHED로 두고 GitHub에서 찾아 정한다(#6).
            log.error("PR을 열지 못했다: task={}", pushed.id.value, e)
            return
        }
        taskMover.move(pushed, TaskStatus.PR_OPENED, prUrl = prUrl)
    }
}
