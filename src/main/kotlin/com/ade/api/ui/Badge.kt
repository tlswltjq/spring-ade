package com.ade.api.ui

import com.ade.domain.AfterMerge
import com.ade.domain.AnalysisStatus
import com.ade.domain.AnswerState
import com.ade.domain.AttemptStatus
import com.ade.domain.BaseCi
import com.ade.domain.CiStatus
import com.ade.domain.GitHubSite
import com.ade.domain.PullRequest
import com.ade.domain.PullRequestState
import com.ade.domain.Task
import com.ade.domain.TaskKind
import com.ade.domain.TaskStage
import com.ade.domain.TaskStatus

// 상태를 한 낱말로 보여 준다. tone은 색이다(style.css). 색만으로 구분하지 않게 늘 글을 함께 둔다.
class Badge(
    val label: String,
    val tone: String,
) {
    companion object {
        fun of(status: TaskStatus, pullRequest: PullRequestState?): Badge {
            val stage: TaskStage = TaskStage.of(status, pullRequest)
            return when {
                stage != TaskStage.ENDED -> Badge(stage.label, stage.tone)
                status == TaskStatus.PR_OPENED && pullRequest == PullRequestState.MERGED -> Badge("Merged", "good")
                status == TaskStatus.PR_OPENED -> Badge("Closed", "plain")
                status == TaskStatus.NO_CHANGES -> Badge("No changes", "plain")
                else -> Badge("Canceled", "plain")
            }
        }

        // 나누는 작업은 고칠 것이 없는 것이 정상이라 No changes라고 하지 않는다.
        fun of(task: Task, pullRequest: PullRequestState?): Badge =
            if (task.kind == TaskKind.PLAN && task.status == TaskStatus.NO_CHANGES) Badge("Done", "good") else of(task.status, pullRequest)

        fun of(status: AttemptStatus): Badge = when (status) {
            AttemptStatus.RUNNING -> Badge("Running", "running")
            AttemptStatus.SUCCEEDED -> Badge("Agent finished", "good")
            AttemptStatus.FAILED -> Badge("Failed", "critical")
            AttemptStatus.TIMED_OUT -> Badge("Timed out", "critical")
            AttemptStatus.LIMIT_EXCEEDED -> Badge("Usage limit", "warning")
            AttemptStatus.CANCELED -> Badge("Canceled", "plain")
            AttemptStatus.INTERRUPTED -> Badge("Interrupted", "warning")
        }

        // proposals는 분석이 낸 제안의 수, undecided는 그 가운데 아직 정하지 않은 것이다. answer는 제안 없이 질문만 낸 분석에만 있다.
        fun of(status: AnalysisStatus, proposals: Int, undecided: Int, answer: AnswerState?): Badge = when (status) {
            AnalysisStatus.QUEUED -> Badge("Queued", "plain")
            AnalysisStatus.RUNNING -> Badge("Running", "running")
            AnalysisStatus.SUCCEEDED -> when {
                undecided > 0 -> Badge("Needs decision", "warning")
                proposals > 0 -> Badge("Decided", "good")
                answer == AnswerState.WAITING -> Badge("답변 필요", "warning")
                answer == AnswerState.DISMISSED -> Badge("그만둠", "plain")
                answer == AnswerState.FOLLOWED_UP -> Badge("대체됨", "plain")
                else -> Badge("No proposals", "plain")
            }
            AnalysisStatus.FAILED -> Badge("Failed", "critical")
            AnalysisStatus.INTERRUPTED -> Badge("Interrupted", "warning")
            AnalysisStatus.CANCELED -> Badge("Canceled", "plain")
        }
    }
}

// 사람에게 보일 범위. 나누는 작업의 범위는 서버가 정한 이름이라 Plan이라고 적는다.
val Task.shownScope: String? get() = if (kind == TaskKind.PLAN) "Plan" else scope

class PullRequestLink(
    val number: Int,
    val href: String,
    // 열려 있는 PR의 CI. 아직 없으면 없다.
    val ci: Badge?,
    // 열려 있는 PR이 기준 branch와 충돌하면 있다.
    val conflict: Badge?,
    // 병합한 PR이면 그 뒤 기준 branch의 CI. 확인한 적이 없으면 없다.
    val base: Badge? = null,
) {
    companion object {
        fun of(pullRequest: PullRequest, repo: String, site: GitHubSite) = PullRequestLink(
            number = pullRequest.number,
            href = site.pullRequest(repo, pullRequest.number),
            ci = pullRequest.ciStatus?.takeIf { pullRequest.state == PullRequestState.OPEN }?.let {
                when (it) {
                    CiStatus.RUNNING -> Badge("CI running", "running")
                    CiStatus.PASSED -> Badge("CI passed", "good")
                    CiStatus.FAILED -> Badge("CI failed", "critical")
                    CiStatus.STOPPED -> Badge("CI stopped", "warning")
                }
            },
            conflict = if (pullRequest.conflicted && pullRequest.state == PullRequestState.OPEN) Badge("Conflict", "critical") else null,
            base = pullRequest.baseCi?.takeIf { pullRequest.state == PullRequestState.MERGED }?.let { badgeOf(it) },
        )

        // 통과한 것을 본 때만 good이다. 없거나 취소된 것은 통과가 아니다.
        private fun badgeOf(ci: BaseCi): Badge = when (ci.status) {
            AfterMerge.WATCHING -> Badge("기준 CI 진행 중", "running")
            AfterMerge.PASSED -> Badge("기준 CI 통과", "good")
            AfterMerge.FAILED -> if (ci.isRecovered) Badge("기준 CI 복구됨", "plain") else Badge("기준 CI 실패", "critical")
            AfterMerge.UNKNOWN -> Badge("기준 CI 알 수 없음", "plain")
        }
    }
}

val TaskStage.label: String
    get() = when (this) {
        TaskStage.WAITING -> "Queued"
        TaskStage.RUNNING -> "Running"
        TaskStage.QUESTION -> "Needs answer"
        TaskStage.REVIEW -> "In review"
        TaskStage.FAILED -> "Failed"
        TaskStage.ENDED -> "Done"
    }

// 화면의 id에 쓴다.
val TaskStage.key: String get() = name.lowercase()

val TaskStage.tone: String
    get() = when (this) {
        TaskStage.WAITING, TaskStage.ENDED -> "plain"
        TaskStage.RUNNING -> "running"
        TaskStage.QUESTION -> "warning"
        TaskStage.REVIEW -> "review"
        TaskStage.FAILED -> "critical"
    }
