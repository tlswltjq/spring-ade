package com.ade.domain

import com.ade.storage.TaskFixRepository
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
    private val taskFixRepository: TaskFixRepository,
    private val inquiryWithdrawer: InquiryWithdrawer,
    private val fixReporter: FixReporter,
    private val issueReporter: IssueReporter,
    private val runMetrics: RunMetrics,
    private val clock: Clock,
) {
    // 맡은 이슈에 바꿀 것이 없어 NO_CHANGES로 옮기면 noChange를 함께 적는다. 뒤의 작업을 시작해도 되는지가 거기에 있다.
    @Transactional
    fun move(task: Task, to: TaskStatus, failure: TaskFailure? = null, prUrl: String? = null, noChange: NoChange? = null): Task =
        if (to == TaskStatus.FAILED && isMergeReview(task)) endReview(task, failure) else move(task, to, failure, prUrl, task.fixNumber, noChange)

    private fun isMergeReview(task: Task): Boolean = task.fixNumber > 0 && taskFixRepository.findAll(task.id).any { it.number == task.fixNumber && it.cause is FixCause.MergeReview }

    // 병합 전 리뷰를 끝내지 못한 것은 작업의 실패가 아니다. PR은 그대로 병합할 수 있다. 리뷰가 통과하지 않은 것으로 적어, 한 번 더 하거나 사람에게 넘기게 한다(AutoMergeJudge).
    private fun endReview(task: Task, failure: TaskFailure?): Task {
        val moved: Task = move(task, TaskStatus.PR_OPENED, failure = null, prUrl = null, task.fixNumber)
        if (moved.status == TaskStatus.PR_OPENED) {
            taskFixRepository.finish(task.id, task.fixNumber, FixResult.HELD, moved.updatedAt, "${if (failure?.cause in REPEATABLE) FixResult.REVIEW_REPEATABLE else FixResult.REVIEW_NOT_REPEATED} ${failure?.reason.orEmpty()}".trim())
            runMetrics.fixFinished(FixKind.MERGE_REVIEW, FixResult.HELD)
        }
        return moved
    }

    // PR을 연 작업을, 그 PR을 고치는 일로 다시 기다리게 한다. 고치지 못했거나 취소한 작업도 다시 시작할 수 있다.
    @Transactional
    fun startFix(task: Task, fixNumber: Int): Task {
        check(task.prUrl != null && fixNumber == task.fixNumber + 1) { "고치기를 시작할 수 없는 작업입니다: ${task.id.value}" }
        return move(task, TaskStatus.QUEUED, failure = null, prUrl = null, fixNumber)
    }

    private fun move(task: Task, to: TaskStatus, failure: TaskFailure?, prUrl: String?, fixNumber: Int, noChange: NoChange? = null): Task {
        if (!task.status.canMoveTo(to)) {
            throw IllegalTaskTransitionException(task.id, task.status, to)
        }
        // 실패한 작업을 그만둬도 일이 끝난 때는 실패한 때다. 바꾸면 그 뒤에 끝난 작업보다 나중의 것으로 보인다(TaskSequencer).
        val at: Instant = if (task.status == TaskStatus.FAILED && to == TaskStatus.CANCELED) task.updatedAt else Instant.now(clock)
        val moved: Task = task.movedTo(to, failure?.reason, prUrl, at, fixNumber, failure?.cause, noChange)
        val running: Boolean = task.status == TaskStatus.RUNNING
        // DB의 상태가 아직 task.status이고 취소를 받지 않았을 때만 바뀐다. 실행 중인 작업은 취소를 받았을 때만 CANCELED가 된다.
        if (!(running && to == TaskStatus.CANCELED) && taskRepository.update(moved, from = task.status)) {
            // 답해서 이어 가는 것이면 열린 질문이 없다(InquiryDesk). 있으면 답을 받지 않고 끝내는 것이다.
            if (task.status == TaskStatus.ASKED) inquiryWithdrawer.withdraw(InquirySubject.OfTask(task.id), moved.updatedAt)
            count(task, moved, failure)
            report(moved)
            return moved
        }
        if (running && taskRepository.finishCancel(task.id, moved.updatedAt)) {
            return task.movedTo(TaskStatus.CANCELED, null, null, moved.updatedAt).also { count(task, it, failure = null) }.also { report(it) }
        }
        throw IllegalTaskTransitionException(task.id, task.status, to)
    }

    // GitHub에서 시킨 사람은 서버의 API를 보지 않는다. PR을 고쳐 PR_OPENED로 돌아온 것은 FixFinisher가 알린다.
    private fun report(moved: Task) {
        when {
            moved.fixNumber == 0 -> if (moved.status.isEnded) issueReporter.ended(moved)
            moved.status == TaskStatus.FAILED -> fixReporter.failed(moved)
            moved.status == TaskStatus.CANCELED -> fixReporter.canceled(moved)
        }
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
        // 실패한 작업을 그만둔 것은 실패했을 때 이미 세었다.
        TaskStatus.NO_CHANGES, TaskStatus.FAILED, TaskStatus.CANCELED -> if (from.status == TaskStatus.FAILED) Unit else runMetrics.taskEnded(moved.status, failure?.cause)
        TaskStatus.QUEUED, TaskStatus.ASKED, TaskStatus.PUSHED -> {}
    }

    companion object {
        // 같은 commit을 다시 리뷰하면 끝낼 수 있는 까닭. 검증의 실패와 라이브러리를 받지 못한 것은 PREPARATION이다. 금액 상한, 설정, 막힌 프로젝트는 다시 해도 같고, 거듭 끊긴 것은 그 리뷰가 서버를 멈추게 한 것일 수 있다.
        private val REPEATABLE: Set<FailureCause?> = setOf(FailureCause.PREPARATION, FailureCause.AGENT, FailureCause.TIME_LIMIT)
    }
}
