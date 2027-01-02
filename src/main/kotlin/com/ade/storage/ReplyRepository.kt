package com.ade.storage

import com.ade.domain.Inquiry
import com.ade.domain.ProjectId
import com.ade.domain.Reply
import com.ade.domain.RepositoryRef
import jakarta.persistence.EntityManager
import java.time.Instant
import org.springframework.stereotype.Repository

// Data Access 레이어. 서버가 이슈나 PR에 달 댓글의 저장소다. table reply를 읽고 쓴다. 쓰는 것은 부르는 쪽이 연 트랜잭션 안에서 한다.
@Repository
class ReplyRepository(
    private val replyJpaRepository: ReplyJpaRepository,
    private val entityManager: EntityManager,
) {
    fun append(reply: Reply) {
        entityManager.persist(ReplyEntity(reply.id, reply.repository.name, reply.number, reply.body, reply.createdAt, sentAt = null, reply.repository.projectId?.value))
        entityManager.flush()
    }

    // 이미 적었으면 그대로 둔다(Reply.once).
    fun appendIfAbsent(reply: Reply) {
        if (!replyJpaRepository.existsById(reply.id)) append(reply)
    }

    // GitHub의 그 이슈나 PR에서 읽은 글이 서버가 단 답인지. GitHub App으로 달면 글쓴이가 bot이라 저장소에 권한이 없는 사람의 글처럼 보인다.
    // 표시는 누구나 베낄 수 있어, 적어 둔 답과 자리와 글까지 같을 때만 true다.
    fun contains(repository: RepositoryRef, number: Int, body: String): Boolean {
        val reply: Reply = Reply.idOf(body)?.let(::find) ?: return false
        return reply.repository.key == repository.key && reply.number == number && reply.matches(body)
    }

    fun find(id: String): Reply? = replyJpaRepository.findById(id).orElse(null)?.let(::toReply)

    // 질문을 PR이나 이슈에 단 때. 아직 달지 않았으면 없다. 질문과 그 댓글은 같은 때에 적는다(InquiryDesk).
    fun findSentAt(question: Inquiry): Instant? = findQuestion(question)?.sentAt

    // 질문을 알리는 댓글. 이슈 번호가 없는 질문이면 없다.
    fun findQuestion(question: Inquiry): Reply? =
        question.issueNumber?.let { replyJpaRepository.findByIssueNumberAndCreatedAt(it, question.askedAt) }.orEmpty().map(::toReply).let { found -> found.find { it.sentAt != null } ?: found.firstOrNull() }

    // 그 이슈나 PR에 since부터 달았거나 달려고 적어 둔 댓글. 순서는 정해져 있지 않다.
    fun findAll(repository: RepositoryRef, number: Int, since: Instant): List<Reply> =
        replyJpaRepository.findByIssueNumberAndCreatedAtGreaterThanEqual(number, since).map(::toReply).filter { it.repository.key == repository.key }

    // since 뒤에 적었거나 열린 질문을 알리는 것 가운데 아직 달지 않은 것. 적은 차례대로다.
    fun findUnsent(since: Instant): List<Reply> = replyJpaRepository.findUnsent(since)
        .map(::toReply)

    fun markSent(id: String, sentAt: Instant) {
        replyJpaRepository.findById(id).orElseThrow().sentAt = sentAt
        entityManager.flush()
    }

    private fun toReply(entity: ReplyEntity): Reply = Reply(entity.replyId, RepositoryRef(entity.repo, entity.projectId?.let { ProjectId(it) }), entity.issueNumber, entity.body, entity.createdAt, entity.sentAt)
}
