package com.ade.storage

import org.springframework.data.domain.Limit
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

interface PullRequestJpaRepository : JpaRepository<PullRequestEntity, String> {
    // MySQL은 null을 가장 앞에 둔다. 아직 읽지 않은 것이 먼저다.
    fun findByStateOrderByCheckedAt(state: String, limit: Limit): List<PullRequestEntity>

    @Query("select p.taskId from PullRequestEntity p join TaskEntity t on t.taskId = p.taskId where t.status = 'QUEUED' and t.fixNumber > 0 and p.state <> 'OPEN'")
    fun findEndedInQueue(): List<String>
}
