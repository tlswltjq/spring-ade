package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.ReplyRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 적어 둔 댓글(FixReporter, IssueReporter, GoalFinisher)을 GitHub의 이슈나 PR에 단다. 닿지 않으면 다음에 다시 한다.
@Component
@ConditionalOnWorker
class ReplySender(
    private val replyRepository: ReplyRepository,
    private val issueComments: IssueComments,
    private val projectGate: ProjectGate,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 하루가 지난 것은 그만둔다. 저장소가 없어졌거나 token에 권한이 없거나 대화를 잠갔으면 다시 해도 같다.
    // 답을 기다리는 질문은 그만두지 않는다. 달지 못하면 사람이 물은 줄 모르고, 작업은 끝없이 기다린다.
    fun sendPending() = replyRepository.findUnsent(Instant.now(clock).minus(GIVE_UP_AFTER)).forEach {
        try {
            send(it)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("댓글을 달지 못했다. 나중에 다시 한다: repo={}, number={}, {}", it.repository.name, it.number, e.toString())
        }
    }

    private fun send(reply: Reply) {
        // 막힌 프로젝트면 권한을 되찾을 때까지 둔다.
        if (!projectGate.isWritable(reply.repository)) return
        // 단 뒤 저장하기 전에 서버가 멈췄으면 이미 있다.
        if (!issueComments.contains(reply.repository, reply.number, reply.mark)) issueComments.write(reply.repository, reply.number, reply.markedBody)
        transactionTemplate.executeWithoutResult { replyRepository.markSent(reply.id, Instant.now(clock)) }
    }

    companion object {
        private val GIVE_UP_AFTER: Duration = Duration.ofDays(1)
    }
}
