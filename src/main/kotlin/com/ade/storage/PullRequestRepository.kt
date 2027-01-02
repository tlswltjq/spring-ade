package com.ade.storage

import com.ade.domain.AdeMode
import com.ade.domain.AfterMerge
import com.ade.domain.BaseCi
import com.ade.domain.CiStatus
import com.ade.domain.ProjectId
import com.ade.domain.PullRequest
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.RepositoryRef
import com.ade.domain.TaskId
import jakarta.persistence.EntityManager
import java.time.Instant
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Repository

// Data Access 레이어. 작업이 연 PR의 저장소다. table pull_request를 읽고 쓴다. 쓰는 것은 부르는 쪽이 연 트랜잭션 안에서 한다.
@Repository
class PullRequestRepository(
    private val pullRequestJpaRepository: PullRequestJpaRepository,
    private val entityManager: EntityManager,
    private val mode: AdeMode,
) {
    fun append(pullRequest: PullRequest) {
        entityManager.persist(
            PullRequestEntity(
                taskId = pullRequest.taskId.value,
                prNumber = pullRequest.number,
                state = pullRequest.state.name,
                headCommit = pullRequest.headCommit,
                ciStatus = pullRequest.ciStatus?.name,
                conflicted = pullRequest.conflicted,
                personCommits = pullRequest.personCommits,
                openedAt = pullRequest.openedAt,
                endedAt = pullRequest.endedAt,
                checkedAt = null,
                commentsReadAt = null,
            ),
        )
        entityManager.flush()
    }

    fun find(id: TaskId): PullRequest? = pullRequestJpaRepository.findByIdOrNull(id.value)?.toDomain()

    // 그 작업들이 연 PR. 순서는 정해져 있지 않다.
    fun findAll(ids: List<TaskId>): List<PullRequest> = pullRequestJpaRepository.findAllById(ids.map { it.value }).map { it.toDomain() }

    // 그 번호의 PR 가운데 작업이 있는 것. 순서는 정해져 있지 않다.
    fun findAll(repository: RepositoryRef, numbers: Collection<Int>): List<PullRequest> =
        if (numbers.isEmpty()) emptyList() else pullRequestJpaRepository.findAll(repository.key, numbers).map { it.toDomain() }

    // 그 프로젝트의 작업이 연 PR 가운데 아직 열린 것. 먼저 연 것부터다.
    fun findOpen(id: ProjectId): List<PullRequest> = pullRequestJpaRepository.findOpen(id.value).map { it.toDomain() }

    // 열린 PR과, 닫혔지만 그 병합을 기다리는 작업이 있는 PR. 읽은 지 오래된 것부터 limit개까지다.
    fun findToTrack(limit: Int): List<PullRequest> = when (mode) {
        AdeMode.LOCAL -> pullRequestJpaRepository.findToTrack(limit)
        AdeMode.APP -> pullRequestJpaRepository.findOfReadyProjects(limit)
    }.map { it.toDomain() }

    // 밖에서 연 PR(TaskKind.REVIEW) 가운데 열린 것. app에만 있고 findToTrack에는 들지 않는다. 읽은 지 오래된 것부터 limit개까지다.
    fun findOutsideToTrack(limit: Int): List<PullRequest> = if (mode == AdeMode.LOCAL) emptyList() else pullRequestJpaRepository.findOutside(limit).map { it.toDomain() }

    // 고치거나 리뷰하려고 기다리는데 이제 할 까닭이 없는 작업. PR이 이미 끝났거나, 밖에서 연 PR을 맡지 않기로 했다.
    fun findNeedlessInQueue(): List<TaskId> = pullRequestJpaRepository.findNeedlessInQueue().map { TaskId(it) }

    // since 뒤에 병합된 PR 가운데 병합 전 리뷰를 한 적이 있는 것. 설정 파일로 등록한 저장소(local)는 리뷰하지 않아 없다.
    fun findMergedAfterReview(since: Instant): List<PullRequest> = if (mode == AdeMode.LOCAL) emptyList() else pullRequestJpaRepository.findMergedAfterReview(since).map { it.toDomain() }

    // GitHub에서 읽으려 한 때를 적는다.
    fun markChecked(id: TaskId, checkedAt: Instant) {
        pullRequestJpaRepository.findById(id.value).orElseThrow().checkedAt = checkedAt
        entityManager.flush()
    }

    // 댓글을 읽고 할 것이 없음을 마지막으로 확인한 때. 아직 없으면 null이다.
    fun findCommentsReadAt(id: TaskId): Instant? = pullRequestJpaRepository.findByIdOrNull(id.value)?.commentsReadAt

    fun markCommentsRead(id: TaskId, readAt: Instant) {
        pullRequestJpaRepository.findById(id.value).orElseThrow().commentsReadAt = readAt
        entityManager.flush()
    }

    // 마지막 commit이 바뀌었으면 앞의 commit의 CI는 지운다.
    fun update(id: TaskId, snapshot: PullRequestSnapshot, conflicted: Boolean, personCommits: Int) {
        val entity: PullRequestEntity = pullRequestJpaRepository.findById(id.value).orElseThrow()
        entity.state = snapshot.state.name
        if (entity.headCommit != snapshot.headCommit) entity.ciStatus = null
        entity.headCommit = snapshot.headCommit
        entity.conflicted = conflicted
        entity.personCommits = personCommits
        entity.openedAt = snapshot.openedAt
        entity.endedAt = snapshot.endedAt
        entityManager.flush()
    }

    fun updateCi(id: TaskId, status: CiStatus?) {
        pullRequestJpaRepository.findById(id.value).orElseThrow().ciStatus = status?.name
        entityManager.flush()
    }

    private fun PullRequestEntity.toDomain() =
        PullRequest(TaskId(taskId), prNumber, PullRequestState.valueOf(state), headCommit, ciStatus?.let { CiStatus.valueOf(it) }, conflicted, personCommits, openedAt, endedAt, afterStatus?.let { BaseCi(AfterMerge.valueOf(it), isRecovered = afterRecoveredAt != null, checkNotNull(afterSince)) })
}
