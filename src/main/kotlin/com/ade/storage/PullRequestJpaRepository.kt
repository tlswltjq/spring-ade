package com.ade.storage

import java.time.Instant
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

interface PullRequestJpaRepository : JpaRepository<PullRequestEntity, String> {
    @Query("select p from PullRequestEntity p join TaskEntity t on t.taskId = p.taskId where t.projectId = :projectId and p.state = 'OPEN' order by p.openedAt, p.prNumber")
    fun findOpen(projectId: String): List<PullRequestEntity>

    @Query("select p from PullRequestEntity p join TaskEntity t on t.taskId = p.taskId where t.repoKey = :repoKey and p.prNumber in :numbers")
    fun findAll(repoKey: String, numbers: Collection<Int>): List<PullRequestEntity>

    // MySQL은 null을 가장 앞에 둔다. 아직 읽지 않은 것이 먼저고, 그 가운데서는 먼저 연 것부터다. 정하지 않으면 실행 계획에 따라 차례가 바뀌어, 자동 병합의 자리를 나중에 연 PR이 먼저 쥔다.
    // 닫힌 PR도 기다리는 작업이 있으면 읽는다. 다시 열어 병합할 수 있다.
    // exists로 적으면 MySQL이 닫힌 PR마다 기다리는 작업을 모두 훑는다. in이면 한 번만 읽어 둔다.
    @Query("select p.* from pull_request p where p.state = 'OPEN' or (p.state = 'CLOSED' and p.task_id in ($WAITED_IDS)) order by p.checked_at, p.opened_at, p.task_id limit :limit", nativeQuery = true)
    fun findToTrack(limit: Int): List<PullRequestEntity>

    // 위와 같되 일을 맡는 프로젝트의 것만이다. 멈추거나 막힌 프로젝트의 PR은 읽지 않는다. 밖에서 연 것은 빼고 따로 읽는다.
    @Query(
        "select p.* from pull_request p join task owner on owner.id = p.task_id where owner.project_id in (${ProjectSql.READY_IDS}) and owner.kind <> 'REVIEW' and (p.state = 'OPEN' or " +
            "(p.state = 'CLOSED' and p.task_id in ($WAITED_IDS))) order by p.checked_at, p.opened_at, p.task_id limit :limit",
        nativeQuery = true,
    )
    fun findOfReadyProjects(limit: Int): List<PullRequestEntity>

    @Query("select p.* from pull_request p join task owner on owner.id = p.task_id where owner.project_id in (${ProjectSql.READY_IDS}) and owner.kind = 'REVIEW' and p.state = 'OPEN' order by p.checked_at, p.opened_at, p.task_id limit :limit", nativeQuery = true)
    fun findOutside(limit: Int): List<PullRequestEntity>

    // 일을 맡는 프로젝트에서 since 뒤에 병합된 PR 가운데 병합 전 리뷰를 한 적이 있는 것. 먼저 병합된 것부터다.
    @Query(
        "select p.* from pull_request p join task owner on owner.id = p.task_id where owner.project_id in (${ProjectSql.READY_IDS}) and p.state = 'MERGED' and p.ended_at > :since " +
            "and exists (select 1 from task_fix f where f.task_id = p.task_id and f.kind = 'MERGE_REVIEW') order by p.ended_at, p.task_id",
        nativeQuery = true,
    )
    fun findMergedAfterReview(since: Instant): List<PullRequestEntity>

    @Query(
        "select p.task_id from pull_request p join task t on t.id = p.task_id left join project_auto_merge rule on rule.project_id = t.project_id " +
            "where t.status in ('QUEUED', 'ASKED') and t.fix_number > 0 and (p.state <> 'OPEN' or (coalesce(rule.mode = 'OFF', true) and exists (select 1 from task_fix f where f.task_id = t.id and f.fix_number = t.fix_number and f.kind in ('MERGE_REVIEW', 'FINDINGS'))))",
        nativeQuery = true,
    )
    fun findNeedlessInQueue(): List<String>

    companion object {
        // 기다리는 작업이 기다리는 것.
        private const val WAITED_IDS = "select link.prior_id from task_prior link join task t on t.id = link.task_id where t.status = 'QUEUED'"
    }
}
