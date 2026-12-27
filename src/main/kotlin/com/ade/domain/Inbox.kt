package com.ade.domain

import java.time.Instant

// 사람이 해야 다음으로 가는 것. 스스로 이어질 것은 넣지 않는다. 묶음마다 오래 기다린 것부터 PAGE_SIZE개까지다.
class Inbox(
    val counts: InboxCounts,
    val questions: List<InboxQuestion>,
    val undecided: List<UndecidedAnalysis>,
    val projects: List<StoppedProject>,
    // 실패했거나, 앞의 작업이 멈춰 시작하지 못하는 작업.
    val tasks: List<TaskSummary>,
    // 사람이 검토할 PR을 연 작업.
    val reviews: List<TaskSummary>,
) {
    companion object {
        const val PAGE_SIZE = 50
    }
}

class InboxCounts(
    val questions: Int,
    val undecided: Int,
    val projects: Int,
    val tasks: Int,
    val reviews: Int,
) {
    val total: Int get() = questions + undecided + projects + tasks + reviews
}

class InboxQuestion(
    val inquiry: Inquiry,
    // 물은 작업. 지시(GOAL)가 물은 것이면 없다.
    val task: TaskSummary?,
)

// 사람이 풀어야 다시 움직이는 프로젝트.
class StoppedProject(
    val projectId: ProjectId,
    val stop: ProjectStop,
    val reason: String?,
    val since: Instant,
)

enum class ProjectStop {
    // 저장소를 볼 권한을 잃었다(ProjectState.BLOCKED).
    BLOCKED,

    // 병합한 뒤 기준 branch의 CI가 실패해 자동 병합을 껐다(MergeWatcher).
    AUTO_MERGE_HALTED,
}
