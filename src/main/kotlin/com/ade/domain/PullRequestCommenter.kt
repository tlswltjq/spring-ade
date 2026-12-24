package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.PullRequestCommentRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 적어 둔 댓글(FixReporter)을 GitHub의 PR에 단다. 닿지 않으면 다음에 다시 한다.
@Component
@ConditionalOnWorker
class PullRequestCommenter(
    private val pullRequestCommentRepository: PullRequestCommentRepository,
    private val pullRequestReader: PullRequestReader,
    private val pullRequestComments: PullRequestComments,
    private val taskReader: TaskReader,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 하루가 지난 것은 그만둔다. 저장소가 없어졌거나 PR의 대화를 잠갔으면 다시 해도 같다.
    fun sendPending() = pullRequestCommentRepository.findUnsent(Instant.now(clock).minus(GIVE_UP_AFTER)).forEach {
        try {
            send(it)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("PR에 댓글을 달지 못했다. 나중에 다시 한다: task={}, {}", it.taskId.value, e.toString())
        }
    }

    private fun send(comment: PullRequestComment) {
        val repo: String = taskReader.read(comment.taskId).repo
        val number: Int = checkNotNull(pullRequestReader.find(comment.taskId)) { "PR이 없는 작업입니다." }.number
        // 단 뒤 저장하기 전에 서버가 멈췄으면 이미 있다.
        if (!pullRequestComments.contains(repo, number, comment.mark)) pullRequestComments.write(repo, number, comment.markedBody)
        transactionTemplate.executeWithoutResult { pullRequestCommentRepository.markSent(comment.id, Instant.now(clock)) }
    }

    companion object {
        private val GIVE_UP_AFTER: Duration = Duration.ofDays(1)
    }
}
