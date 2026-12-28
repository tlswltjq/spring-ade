package com.ade.storage

import com.ade.domain.FixCause
import com.ade.domain.FixKind
import com.ade.domain.FixResult
import com.ade.domain.MergeGrade
import com.ade.domain.TaskFix
import com.ade.domain.TaskId
import jakarta.persistence.EntityManager
import java.time.Instant
import org.springframework.stereotype.Repository

// Data Access 레이어. PR을 고치는 일의 저장소다. table task_fix를 읽고 쓴다. 쓰는 것은 부르는 쪽이 연 트랜잭션 안에서 한다.
@Repository
class TaskFixRepository(
    private val taskFixJpaRepository: TaskFixJpaRepository,
    private val entityManager: EntityManager,
) {
    fun append(fix: TaskFix) {
        val failure: FixCause.CiFailure? = fix.cause as? FixCause.CiFailure
        val request: FixCause.ReviewRequest? = fix.cause as? FixCause.ReviewRequest
        val review: FixCause.MergeReview? = fix.cause as? FixCause.MergeReview
        entityManager.persist(
            TaskFixEntity(
                id = TaskFixId(fix.taskId.value, fix.number),
                headCommit = fix.headCommit,
                kind = fix.cause.kind.name,
                failedJobs = failure?.jobs?.take(TaskFixEntity.MAX_FAILED_JOBS_LENGTH),
                failureLog = failure?.log,
                requestUrl = request?.url,
                requestAuthor = request?.author,
                requestRemarks = request?.remarks?.joinToString("\n"),
                requestText = request?.text ?: (fix.cause as? FixCause.Findings)?.text,
                reviewer = review?.reviewer,
                baseBranch = review?.baseBranch,
                deepFor = review?.deepFor?.take(TaskFixEntity.MAX_DEEP_FOR_LENGTH),
                createdAt = fix.createdAt,
                result = fix.result?.name,
                grade = fix.grade?.name,
                finishedAt = fix.finishedAt,
                report = fix.report,
            ),
        )
        entityManager.flush()
    }

    // 그 작업의 고치기. 번호 순서다.
    fun findAll(id: TaskId): List<TaskFix> = taskFixJpaRepository.findByIdTaskIdOrderByIdFixNumber(id.value).map { it.toDomain() }

    fun finish(id: TaskId, number: Int, result: FixResult, finishedAt: Instant, report: String? = null, grade: MergeGrade? = null) {
        val entity: TaskFixEntity = taskFixJpaRepository.findById(TaskFixId(id.value, number)).orElseThrow()
        entity.result = result.name
        entity.finishedAt = finishedAt
        entity.report = report
        entity.grade = grade?.name
        entityManager.flush()
    }

    // kind마다 채우는 column이 다르다. table의 ck_task_fix_kind가 지킨다.
    private fun TaskFixEntity.cause(): FixCause = when (FixKind.valueOf(kind)) {
        FixKind.CI -> FixCause.CiFailure(checkNotNull(failedJobs), checkNotNull(failureLog))
        FixKind.REVIEW -> FixCause.ReviewRequest(checkNotNull(requestUrl), checkNotNull(requestAuthor), checkNotNull(requestRemarks).lines(), checkNotNull(requestText))
        FixKind.MERGE_REVIEW -> FixCause.MergeReview(checkNotNull(reviewer), baseBranch, deepFor)
        FixKind.FINDINGS -> FixCause.Findings(checkNotNull(requestText))
        FixKind.CONFLICT -> FixCause.Conflict
    }

    private fun TaskFixEntity.toDomain() =
        TaskFix(TaskId(id.taskId), id.fixNumber, headCommit, cause(), createdAt, result?.let { FixResult.valueOf(it) }, finishedAt, report, grade?.let { MergeGrade.valueOf(it) })
}
