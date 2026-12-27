package com.ade.storage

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

    fun find(id: String): Reply? = replyJpaRepository.findById(id).orElse(null)?.let(::toReply)

    // since 뒤에 적었고 아직 달지 않은 것. 적은 차례대로다.
    fun findUnsent(since: Instant): List<Reply> = replyJpaRepository.findBySentAtIsNullAndCreatedAtAfterOrderByCreatedAt(since)
        .map(::toReply)

    fun markSent(id: String, sentAt: Instant) {
        replyJpaRepository.findById(id).orElseThrow().sentAt = sentAt
        entityManager.flush()
    }

    private fun toReply(entity: ReplyEntity): Reply = Reply(entity.replyId, RepositoryRef(entity.repo, entity.projectId?.let { ProjectId(it) }), entity.issueNumber, entity.body, entity.createdAt)
}
