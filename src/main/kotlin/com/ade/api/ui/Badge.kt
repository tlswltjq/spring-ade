package com.ade.api.ui

import com.ade.domain.AnalysisStatus
import com.ade.domain.AttemptStatus
import com.ade.domain.CiStatus
import com.ade.domain.GitHubSite
import com.ade.domain.PullRequest
import com.ade.domain.PullRequestState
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
                status == TaskStatus.PR_OPENED && pullRequest == PullRequestState.MERGED -> Badge("병합됨", "good")
                status == TaskStatus.PR_OPENED -> Badge("PR 닫힘", "plain")
                status == TaskStatus.NO_CHANGES -> Badge("바꿀 것 없음", "plain")
                else -> Badge("취소됨", "plain")
            }
        }

        fun of(status: AttemptStatus): Badge = when (status) {
            AttemptStatus.RUNNING -> Badge("실행 중", "running")
            AttemptStatus.SUCCEEDED -> Badge("agent가 끝냄", "good")
            AttemptStatus.FAILED -> Badge("실패", "critical")
            AttemptStatus.TIMED_OUT -> Badge("시간 초과", "critical")
            AttemptStatus.LIMIT_EXCEEDED -> Badge("사용 한도에 걸림", "warning")
            AttemptStatus.CANCELED -> Badge("취소됨", "plain")
            AttemptStatus.INTERRUPTED -> Badge("서버가 멈춤", "warning")
        }

        // proposals는 분석이 낸 제안의 수, undecided는 그 가운데 아직 정하지 않은 것이다.
        fun of(status: AnalysisStatus, proposals: Int, undecided: Int): Badge = when (status) {
            AnalysisStatus.QUEUED -> Badge("대기", "plain")
            AnalysisStatus.RUNNING -> Badge("분석 중", "running")
            AnalysisStatus.SUCCEEDED -> when {
                undecided > 0 -> Badge("고를 제안", "warning")
                proposals > 0 -> Badge("다 고름", "good")
                else -> Badge("제안 없음", "plain")
            }
            AnalysisStatus.FAILED -> Badge("실패", "critical")
            AnalysisStatus.INTERRUPTED -> Badge("서버가 멈춤", "warning")
            AnalysisStatus.CANCELED -> Badge("취소됨", "plain")
        }
    }
}

class PullRequestLink(
    val number: Int,
    val href: String,
    // 열려 있는 PR의 CI. 아직 없으면 없다.
    val ci: Badge?,
    // 열려 있는 PR이 기준 branch와 충돌하면 있다.
    val conflict: Badge?,
) {
    companion object {
        fun of(pullRequest: PullRequest, repo: String, site: GitHubSite) = PullRequestLink(
            number = pullRequest.number,
            href = site.pullRequest(repo, pullRequest.number),
            ci = pullRequest.ciStatus?.takeIf { pullRequest.state == PullRequestState.OPEN }?.let {
                when (it) {
                    CiStatus.RUNNING -> Badge("CI 도는 중", "running")
                    CiStatus.PASSED -> Badge("CI 통과", "good")
                    CiStatus.FAILED -> Badge("CI 실패", "critical")
                    CiStatus.STOPPED -> Badge("CI 멈춤", "warning")
                }
            },
            conflict = if (pullRequest.conflicted && pullRequest.state == PullRequestState.OPEN) Badge("충돌", "critical") else null,
        )
    }
}

val TaskStage.label: String
    get() = when (this) {
        TaskStage.WAITING -> "대기"
        TaskStage.RUNNING -> "실행 중"
        TaskStage.QUESTION -> "답할 질문"
        TaskStage.REVIEW -> "검토할 PR"
        TaskStage.FAILED -> "실패"
        TaskStage.ENDED -> "끝남"
    }

val TaskStage.tone: String
    get() = when (this) {
        TaskStage.WAITING, TaskStage.ENDED -> "plain"
        TaskStage.RUNNING -> "running"
        TaskStage.QUESTION, TaskStage.REVIEW -> "warning"
        TaskStage.FAILED -> "critical"
    }
