package com.ade.domain

import com.ade.storage.TaskFixRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// PR을 고치는 일을 끝내고 작업을 PR_OPENED로 되돌린다. 고치지 못한 작업은 다른 실패처럼 FAILED로 끝난다.
@Component
class FixFinisher(
    private val taskFixRepository: TaskFixRepository,
    private val taskMover: TaskMover,
    private val fixReporter: FixReporter,
    private val runMetrics: RunMetrics,
    private val clock: Clock,
) {
    // 그사이 취소를 받았으면 CANCELED로 끝나고 결과는 적지 않는다.
    @Transactional
    fun finish(task: Task, result: FixResult, report: String? = null, grade: MergeGrade? = null): Task {
        val moved: Task = taskMover.move(task, TaskStatus.PR_OPENED)
        if (moved.status == TaskStatus.PR_OPENED) {
            taskFixRepository.finish(task.id, task.fixNumber, result, Instant.now(clock), report, grade)
            val fix: TaskFix = taskFixRepository.findAll(task.id).single { it.number == task.fixNumber }
            fixReporter.finished(moved, fix, result)
            runMetrics.fixFinished(fix.cause.kind, result)
        }
        return moved
    }
}
