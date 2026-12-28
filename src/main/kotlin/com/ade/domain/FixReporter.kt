package com.ade.domain

import com.ade.storage.PullRequestRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.TaskAttemptRepository
import com.ade.storage.TaskFixRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component

// 고치기가 어떻게 끝났는지 PR에 달 댓글을 적어 둔다. 작업의 상태를 바꾸는 트랜잭션 안에서 부른다. 다는 것은 ReplySender가 한다.
@Component
class FixReporter(
    private val taskFixRepository: TaskFixRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val replyRepository: ReplyRepository,
    private val pullRequestWriter: PullRequestWriter,
    private val findingsReporter: FindingsReporter,
    private val clock: Clock,
) {
    // 고친 것은 사람이 시켰을 때만 답한다. CI 실패나 리뷰의 지적, 충돌을 고친 것은 commit에 있다. 그만둔 것은 PR이 끝났거나 새 commit에서 다시 하므로 답하지 않는다.
    // 병합 전 리뷰의 답은 AutoMerger가 병합하거나 넘길 때 함께 알린다.
    fun finished(task: Task, fix: TaskFix, result: FixResult) {
        if (fix.cause is FixCause.MergeReview) return
        if (result == FixResult.DROPPED || (result == FixResult.PUSHED && fix.cause !is FixCause.ReviewRequest)) return
        append(task, pullRequestWriter.fixReport(fix, result, taskAttemptRepository.findAll(task.id).last().finalResponse))
    }

    // 다른 것을 고치다 실패했어도, 앞의 리뷰가 지적한 것이 남아 있으면 함께 알린다. 실패한 작업은 자동 병합이 더 보지 않는다.
    fun failed(task: Task) {
        val fix: TaskFix = currentFix(task)
        val findings: String? = if (fix.cause is FixCause.Findings) null else findingsReporter.findUntold(task, numberOf(task))
        append(task, listOfNotNull(pullRequestWriter.fixFailure(fix, task.failureReason), findings).joinToString("\n\n"))
    }

    // 취소한 사람과 댓글로 시킨 사람은 다를 수 있다. CI 실패나 리뷰의 지적, 충돌은 시킨 사람이 없어 답하지 않는다.
    fun canceled(task: Task) {
        val fix: TaskFix = currentFix(task)
        if (fix.cause is FixCause.ReviewRequest) append(task, pullRequestWriter.fixCancellation(fix))
    }

    private fun currentFix(task: Task): TaskFix = taskFixRepository.findAll(task.id).single { it.number == task.fixNumber }

    private fun append(task: Task, body: String) =
        replyRepository.append(Reply.of(task.repository, numberOf(task), body, Instant.now(clock)))

    private fun numberOf(task: Task): Int = checkNotNull(pullRequestRepository.find(task.id)).number
}
