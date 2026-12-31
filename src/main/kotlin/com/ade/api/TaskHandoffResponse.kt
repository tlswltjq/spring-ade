package com.ade.api

import com.ade.domain.TaskDetail
import com.ade.domain.TaskKind
import java.time.Instant

// 다른 세션에 전달할 식별자와 상태만 고른다. 지시문, 명령, 에이전트 응답은 싣지 않는다.
class TaskHandoffResponse(
    val id: String,
    val repo: String,
    val kind: String,
    val issue: Int?,
    val branch: String?,
    val pullRequest: Int?,
    val pullRequestState: String?,
    val headCommit: String?,
    val ciStatus: String?,
    val status: String,
    val failureCause: String?,
    val updatedAt: Instant,
    val cancelRequested: Boolean,
    val turn: String,
    val mover: String,
    val lastAttempt: LastAttempt?,
    val waiting: WaitResponse?,
) {
    class LastAttempt(val number: Int, val status: String, val startedAt: Instant, val finishedAt: Instant?)

    companion object {
        fun from(detail: TaskDetail): TaskHandoffResponse {
            val task = detail.history.task
            val pr = detail.pullRequest
            val turn = detail.turn.turn
            return TaskHandoffResponse(
                id = task.id.value,
                repo = task.repo,
                kind = task.kind.name,
                issue = task.issueNumber.takeUnless { task.kind == TaskKind.REVIEW },
                branch = task.branchName.takeIf { task.kind == TaskKind.CHANGE },
                pullRequest = pr?.number ?: task.issueNumber.takeIf { task.kind == TaskKind.REVIEW },
                pullRequestState = pr?.state?.name,
                headCommit = pr?.headCommit,
                ciStatus = pr?.ciStatus?.name,
                status = task.status.name,
                failureCause = task.failureCause?.name,
                updatedAt = task.updatedAt,
                cancelRequested = task.cancelRequested,
                turn = turn.name,
                mover = turn.mover.name,
                lastAttempt = detail.history.attempts.lastOrNull()?.let {
                    LastAttempt(it.number, it.status.name, it.startedAt, it.finishedAt)
                },
                waiting = detail.wait?.let { WaitResponse.from(it) },
            )
        }
    }
}
