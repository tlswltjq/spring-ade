package com.ade.domain

import com.ade.storage.ReplyRepository
import org.springframework.stereotype.Component

// 리뷰가 고치라고 한 것이 남은 채로 사람에게 넘어가면, 그 글을 PR의 댓글에 한 번 적는다. 스스로 고치는 동안에는 댓글을 달지 않아 사람은 아직 모른다.
@Component
class FindingsReporter(
    private val taskFixReader: TaskFixReader,
    private val replyRepository: ReplyRepository,
    private val pullRequestWriter: PullRequestWriter,
) {
    // 스스로 병합하지 않고 넘기는 댓글.
    fun describeHold(task: Task, number: Int, obstacle: MergeObstacle.Hold): String {
        val review: TaskFix? = taskFixReader.findAll(task.id).findOpenFindings()
        return when {
            review == null || review.report != obstacle.detail -> listOfNotNull(pullRequestWriter.mergeHeld(obstacle.reason, obstacle.detail), findUntold(task, number)).joinToString("\n\n")
            isTold(task, number, review) -> "${pullRequestWriter.mergeHeld(obstacle.reason, null)} 지적한 글은 앞의 댓글에 있다."
            else -> pullRequestWriter.mergeHeld(obstacle.reason, obstacle.detail)
        }
    }

    // 다른 댓글의 뒤에 붙일 글. 남은 것이 없거나 이미 알렸으면 null이다.
    fun findUntold(task: Task, number: Int): String? {
        val fixes: List<TaskFix> = taskFixReader.findAll(task.id)
        val review: TaskFix = fixes.findOpenFindings()?.takeUnless { isTold(task, number, it) } ?: return null
        return pullRequestWriter.openFindings(review, fixes.isFixedAfter(review))
    }

    // 댓글마다 자르는 길이가 달라 앞부분으로 찾는다.
    private fun isTold(task: Task, number: Int, review: TaskFix): Boolean = replyRepository.hasWritten(task.repository, number, pullRequestWriter.quote(review.report).take(COMPARED_LENGTH))

    companion object {
        private const val COMPARED_LENGTH = 500
    }
}
