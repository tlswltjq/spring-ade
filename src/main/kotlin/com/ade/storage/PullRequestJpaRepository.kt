package com.ade.storage

import org.springframework.data.domain.Limit
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

interface PullRequestJpaRepository : JpaRepository<PullRequestEntity, String> {
    // MySQL은 null을 가장 앞에 둔다. 아직 읽지 않은 것이 먼저다.
    // 닫힌 PR도 기다리는 작업이 있으면 읽는다. 다시 열어 병합할 수 있다.
    // exists로 적으면 MySQL이 닫힌 PR마다 기다리는 작업을 모두 훑는다. in이면 한 번만 읽어 둔다.
    @Query(
        "select p from PullRequestEntity p where p.state = 'OPEN' or " +
            "(p.state = 'CLOSED' and p.taskId in (select t.afterTaskId from TaskEntity t where t.status = 'QUEUED')) order by p.checkedAt",
    )
    fun findToTrack(limit: Limit): List<PullRequestEntity>

    @Query("select p.taskId from PullRequestEntity p join TaskEntity t on t.taskId = p.taskId where t.status = 'QUEUED' and t.fixNumber > 0 and p.state <> 'OPEN'")
    fun findEndedInQueue(): List<String>
}
