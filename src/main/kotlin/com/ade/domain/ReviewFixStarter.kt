package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskFixRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// PR의 댓글로 시킨 것("/ade")이 있으면 그 일을 시작한다. 저장소에 권한이 있는 사람의 글만 본다.
@Component
@ConditionalOnWorker
class ReviewFixStarter(
    private val taskFixRepository: TaskFixRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val pullRequestComments: PullRequestComments,
    private val targetRepositories: TargetRepositories,
    private val fixStarter: FixStarter,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // 시작했으면 true다. 하던 일이 있으면 끝난 뒤에 본다.
    fun start(task: Task, now: PullRequestSnapshot): Boolean {
        // 고치지 못했거나 취소한 작업도 사람이 새로 시키면 다시 한다.
        if (task.status !in setOf(TaskStatus.PR_OPENED, TaskStatus.FAILED, TaskStatus.CANCELED)) return false
        if (targetRepositories.find(task.repo) == null) return false
        val readAt: Instant = Instant.now(clock)
        val lastReadAt: Instant? = pullRequestRepository.findCommentsReadAt(task.id)
        if (lastReadAt != null && !isStale(lastReadAt, now.updatedAt, readAt)) return false

        val number: Int = checkNotNull(pullRequestRepository.find(task.id)).number
        val request: FixCause.ReviewRequest? = findRequest(pullRequestComments.findAll(task.repo, number), taskFixRepository.findAll(task.id))
        if (request != null) return fixStarter.start(task, now.headCommit, request)
        transactionTemplate.executeWithoutResult { pullRequestRepository.markCommentsRead(task.id, readAt) }
        return false
    }

    // PR이 그대로면 다시 읽지 않는다. GitHub의 시각은 초 단위이고 이 컴퓨터와 어긋날 수 있어 1분을 겹쳐 본다.
    // updated_at이 바뀌지 않는 글이 있어도 놓치지 않게 가끔은 그냥 읽는다.
    private fun isStale(lastReadAt: Instant, updatedAt: Instant, now: Instant): Boolean =
        updatedAt.isAfter(lastReadAt.minus(OVERLAP)) || lastReadAt.isBefore(now.minus(READ_ANYWAY))

    // 아직 하지 않은 것을 모아 한 번에 한다. 없으면 null이다.
    private fun findRequest(remarks: List<Remark>, fixes: List<TaskFix>): FixCause.ReviewRequest? {
        fun lastRequestedAt(isCounted: (TaskFix) -> Boolean): Instant =
            fixes.filter(isCounted).mapNotNull { (it.cause as? FixCause.ReviewRequest)?.requestedAt }.maxOrNull() ?: Instant.EPOCH
        // 그만둔 것은 하지 않은 것이다. 그사이 사람이 더한 commit에서 다시 한다.
        val requestedAt: Instant = lastRequestedAt { it.result != FixResult.DROPPED }
        // 실패했거나 취소한 것은 다시 하지 않지만, "다시 해 줘"라고만 시켜도 알 수 있게 함께 넘긴다.
        val finishedAt: Instant = lastRequestedAt { it.result == FixResult.PUSHED || it.result == FixResult.NO_CHANGES }

        val unread: List<Remark> = remarks.filter { it.author.trusted && !it.isFromServer && it.writtenAt.isAfter(finishedAt) }
        val last: Remark = unread.lastOrNull { it.isRequest && it.writtenAt.isAfter(requestedAt) } ?: return null
        // "/ade"만 있고 그때까지 다른 말이 없으면 무엇을 할지 알 수 없다.
        if (unread.none { !it.writtenAt.isAfter(last.writtenAt) && !(it.isRequest && it.text.isEmpty()) }) return null
        return FixCause.ReviewRequest(last.url, last.author.login, last.writtenAt, unread.joinToString("\n") { describe(it) }.takeLast(MAX_TEXT_LENGTH).dropWhile { it.isLowSurrogate() })
    }

    private fun describe(remark: Remark): String = buildString {
        val place: String = remark.line?.let { "`${it.path}`${it.number?.let { number -> " ${number}번째 줄" }.orEmpty()}에 단 댓글" } ?: "PR의 댓글"
        appendLine("## $place: ${remark.author.login}, ${remark.writtenAt}\n")
        // 댓글을 단 줄은 맨 끝이다.
        if (remark.line != null) appendLine("${fenced(remark.line.diff.lines().takeLast(MAX_DIFF_LINES).joinToString("\n"))}\n")
        appendLine(remark.body.trim())
    }

    companion object {
        private val OVERLAP: Duration = Duration.ofMinutes(1)
        private val READ_ANYWAY: Duration = Duration.ofMinutes(10)
        private const val MAX_DIFF_LINES = 20

        // agent의 prompt에 들어간다. 길면 최근 것을 남긴다.
        private const val MAX_TEXT_LENGTH = 50_000
    }
}
