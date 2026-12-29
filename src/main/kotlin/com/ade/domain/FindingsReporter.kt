package com.ade.domain

import com.ade.storage.ReplyRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component

// 리뷰가 고치라고 한 것이 남은 채로 사람에게 넘어가면, 그 글을 PR의 댓글에 한 번 적는다. 스스로 고치는 동안에는 댓글을 달지 않아 사람은 아직 모른다.
// 알렸는지는 댓글의 id(Reply.once)로 안다. 부르는 쪽의 트랜잭션 안에서 적는다.
@Component
class FindingsReporter(
    private val taskFixReader: TaskFixReader,
    private val replyRepository: ReplyRepository,
    private val pullRequestWriter: PullRequestWriter,
    private val clock: Clock,
) {
    // 스스로 병합하지 않고 넘기는 댓글. mode는 이 PR을 어디까지 맡는지다.
    fun hold(task: Task, number: Int, obstacle: MergeObstacle.Hold, mode: ReviewMode) {
        val findings: TaskFix? = taskFixReader.findAll(task.id).findOpenFindings()
        when {
            findings == null || findings.number != obstacle.review?.number -> append(task, number, pullRequestWriter.mergeHeld(obstacle.reason, obstacle.review, mode))
            isTold(findings) -> replyRepository.append(Reply.of(task.repository, number, "${pullRequestWriter.mergeHeld(obstacle.reason, findings, mode, report = null)} 지적 내용은 이전 댓글에서 확인할 수 있습니다.", Instant.now(clock)))
            else -> replyRepository.append(create(task, number, pullRequestWriter.mergeHeld(obstacle.reason, findings, mode), findings))
        }
    }

    // 남은 지적을 알린 적이 없으면 그것만 단다. 1분마다 불러도 한 번이다. 달지 못해 그만둔 것도 새로 달지 않는다.
    fun remind(task: Task, number: Int) {
        val fixes: List<TaskFix> = taskFixReader.findAll(task.id)
        val review: TaskFix = fixes.findOpenFindings() ?: return
        replyRepository.appendIfAbsent(Reply.once(keyOf(review), task.repository, number, pullRequestWriter.openFindings(review, fixes.isFixedAfter(review)), Instant.now(clock)))
    }

    // 다른 댓글을 달면서, 남은 지적을 아직 알리지 않았으면 뒤에 붙인다.
    fun append(task: Task, number: Int, body: String) {
        val fixes: List<TaskFix> = taskFixReader.findAll(task.id)
        val review: TaskFix? = fixes.findOpenFindings()?.takeUnless { isTold(it) }
        val text: String = listOfNotNull(body, review?.let { pullRequestWriter.openFindings(it, fixes.isFixedAfter(it)) }).joinToString("\n\n")
        replyRepository.append(create(task, number, text, review))
    }

    // 하루 동안 달지 못해 그만둔 댓글은 알린 것이 아니다.
    private fun isTold(review: TaskFix): Boolean = replyRepository.find(idOf(review))?.let { !it.isGivenUp(Instant.now(clock)) } == true

    private fun create(task: Task, number: Int, body: String, review: TaskFix?): Reply {
        val now: Instant = Instant.now(clock)
        return if (review == null || replyRepository.find(idOf(review)) != null) Reply.of(task.repository, number, body, now) else Reply.once(keyOf(review), task.repository, number, body, now)
    }

    private fun idOf(review: TaskFix): String = Reply.idFor(keyOf(review))

    private fun keyOf(review: TaskFix): String = "findings:${review.taskId.value}:${review.number}"
}
