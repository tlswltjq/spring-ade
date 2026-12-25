package com.ade.domain

import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 작업을 다음 상태로 옮긴다. 실행하는 사이에 취소를 받은 작업은 어디로 옮기려 했든 CANCELED로 끝낸다. 돌려준 값의 상태를 본다.
// 허용하지 않는 전이와, 그사이 다른 곳에서 상태가 바뀐 작업은 IllegalTaskTransitionException이다.
@Component
class TaskMover(
    private val taskRepository: TaskRepository,
    private val fixReporter: FixReporter,
    private val issueReporter: IssueReporter,
    private val runMetrics: RunMetrics,
    private val clock: Clock,
) {
    @Transactional
    fun move(task: Task, to: TaskStatus, failure: TaskFailure? = null, prUrl: String? = null): Task = move(task, to, failure, prUrl, task.fixNumber)

    // PR을 연 작업을, 그 PR을 고치는 일로 다시 기다리게 한다. 고치지 못했거나 취소한 작업도 다시 시작할 수 있다.
    @Transactional
    fun startFix(task: Task, fixNumber: Int): Task {
        check(task.prUrl != null && fixNumber == task.fixNumber + 1) { "고치기를 시작할 수 없는 작업입니다: ${task.id.value}" }
        return move(task, TaskStatus.QUEUED, failure = null, prUrl = null, fixNumber)
    }

    private fun move(task: Task, to: TaskStatus, failure: TaskFailure?, prUrl: String?, fixNumber: Int): Task {
        if (!task.status.canMoveTo(to)) {
            throw IllegalTaskTransitionException(task.id, task.status, to)
        }
        val moved: Task = task.movedTo(to, failure?.reason, prUrl, Instant.now(clock), fixNumber)
        val running: Boolean = task.status == TaskStatus.RUNNING
        // DB의 상태가 아직 task.status이고 취소를 받지 않았을 때만 바뀐다. 실행 중인 작업은 취소를 받았을 때만 CANCELED가 된다.
        if (!(running && to == TaskStatus.CANCELED) && taskRepository.update(moved, from = task.status)) {
            count(task, moved, failure)
            report(moved)
            return moved
        }
        if (running && taskRepository.finishCancel(task.id, moved.updatedAt)) {
            return task.movedTo(TaskStatus.CANCELED, null, null, moved.updatedAt).also { count(task, it, failure = null) }.also { report(it) }
        }
        throw IllegalTaskTransitionException(task.id, task.status, to)
    }

    // GitHub에서 시킨 사람은 서버의 API를 보지 않는다. PR을 고친 것의 다른 결과는 FixFinisher가 알린다.
    private fun report(moved: Task) {
        if (moved.fixNumber == 0 && moved.status in ENDED) issueReporter.ended(moved)
        if (moved.fixNumber > 0 && moved.status == TaskStatus.FAILED) fixReporter.failed(moved)
    }

    // 기다리는 동안에는 updatedAt이 바뀌지 않는다. 기다리기 시작한 때다. 앞의 작업을 기다린 시간은 넣지 않는다.
    private fun waited(task: Task, now: Instant): Duration {
        val priorEndedAt: Instant = task.after?.let { taskRepository.findEndedAt(it) } ?: task.updatedAt
        return maxOf(Duration.between(maxOf(task.updatedAt, priorEndedAt), now), Duration.ZERO)
    }

    private fun count(from: Task, moved: Task, failure: TaskFailure?) = when (moved.status) {
        TaskStatus.RUNNING -> runMetrics.started(RunKind.TASK, waited(from, moved.updatedAt))
        // PR을 고치고 돌아온 것은 세지 않는다. PR을 열 때 세었다.
        TaskStatus.PR_OPENED -> if (from.fixNumber == 0) runMetrics.taskEnded(moved.status, failure = null) else Unit
        TaskStatus.NO_CHANGES, TaskStatus.FAILED, TaskStatus.CANCELED -> runMetrics.taskEnded(moved.status, failure?.cause)
        TaskStatus.QUEUED, TaskStatus.PUSHED -> {}
    }

    companion object {
        private val ENDED: Set<TaskStatus> = setOf(TaskStatus.PR_OPENED, TaskStatus.NO_CHANGES, TaskStatus.FAILED, TaskStatus.CANCELED)
    }
}
