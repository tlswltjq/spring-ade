package com.ade.storage

import java.time.Instant
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

interface ReplyJpaRepository : JpaRepository<ReplyEntity, String> {
    // 아직 열린 질문을 알리는 댓글은 오래됐어도 넣는다. 질문과 그 댓글은 같은 때에 적는다(InquiryDesk).
    @Query(
        """
        select r.* from reply r
         where r.sent_at is null
           and (r.created_at > :since or exists (select 1 from inquiry q where q.status = 'OPEN' and q.issue_number = r.issue_number and q.asked_at = r.created_at))
         order by r.created_at
        """,
        nativeQuery = true,
    )
    fun findUnsent(since: Instant): List<ReplyEntity>

    fun findByIssueNumberAndCreatedAt(issueNumber: Int, createdAt: Instant): List<ReplyEntity>

    fun findByIssueNumberAndCreatedAtGreaterThanEqual(issueNumber: Int, createdAt: Instant): List<ReplyEntity>
}
