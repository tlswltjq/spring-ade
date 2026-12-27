package com.ade.storage

import org.springframework.data.domain.Limit
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

interface PullRequestJpaRepository : JpaRepository<PullRequestEntity, String> {
    @Query("select p from PullRequestEntity p join TaskEntity t on t.taskId = p.taskId where t.projectId = :projectId and p.state = 'OPEN' order by p.openedAt, p.prNumber")
    fun findOpen(projectId: String): List<PullRequestEntity>

    // MySQL은 null을 가장 앞에 둔다. 아직 읽지 않은 것이 먼저다.
    // 닫힌 PR도 기다리는 작업이 있으면 읽는다. 다시 열어 병합할 수 있다.
    // exists로 적으면 MySQL이 닫힌 PR마다 기다리는 작업을 모두 훑는다. in이면 한 번만 읽어 둔다.
    @Query(
        "select p from PullRequestEntity p where p.state = 'OPEN' or " +
            "(p.state = 'CLOSED' and p.taskId in (select t.afterTaskId from TaskEntity t where t.status = 'QUEUED')) order by p.checkedAt",
    )
    fun findToTrack(limit: Limit): List<PullRequestEntity>

    // 위와 같되 일을 맡는 프로젝트의 것만이다. 멈추거나 막힌 프로젝트의 PR은 읽지 않는다.
    @Query(
        "select p.* from pull_request p join task owner on owner.id = p.task_id where owner.project_id in (${ProjectSql.READY_IDS}) and (p.state = 'OPEN' or " +
            "(p.state = 'CLOSED' and p.task_id in (select t.after_task_id from task t where t.status = 'QUEUED'))) order by p.checked_at limit :limit",
        nativeQuery = true,
    )
    fun findOfReadyProjects(limit: Int): List<PullRequestEntity>

    @Query("select p.taskId from PullRequestEntity p join TaskEntity t on t.taskId = p.taskId where t.status in ('QUEUED', 'ASKED') and t.fixNumber > 0 and p.state <> 'OPEN'")
    fun findEndedInQueue(): List<String>
}
