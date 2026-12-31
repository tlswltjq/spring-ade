package com.ade.domain

import java.time.Instant

// 사람이 해야 다음으로 가는 것. 스스로 이어질 것은 넣지 않는다. 묶음마다 오래 기다린 것부터 PAGE_SIZE개까지다.
class Inbox(
    val counts: InboxCounts,
    val questions: List<InboxQuestion>,
    val undecided: List<UndecidedAnalysis>,
    val projects: List<StoppedProject>,
    // 실패했거나, 멈춰서 다른 작업을 막고 있거나, 맡을 에이전트가 없는 작업(Turn.TASKS).
    val tasks: List<TaskSummary>,
    // 사람이 볼 PR을 연 작업(Turn.REVIEWS).
    val reviews: List<TaskSummary>,
    // 끝나지 않았지만 보는 사람의 차례가 아닌 작업. 첫 화면에서만 읽는다. ADE가 하고 있는 것부터, 그 안에서는 마지막으로 바뀐 것부터다.
    val others: List<TaskSummary>,
) {
    companion object {
        const val PAGE_SIZE = 50
    }
}

// 할 일의 수와, 작업마다 누구 차례인지의 수. 할 일은 모두 더하면 total이다.
class InboxCounts(
    val questions: Int,
    val undecided: Int,
    val projects: Int,
    // 끝난 작업(ENDED)은 다 세지 않으므로 쓰지 않는다. ANSWER인 작업은 할 일로는 질문(questions)으로 센다.
    val turns: Map<Turn, Int>,
) {
    val tasks: Int get() = count(Turn.TASKS)

    val reviews: Int get() = count(Turn.REVIEWS)

    val total: Int get() = questions + undecided + projects + tasks + reviews

    // ADE가 하고 있는 작업의 수.
    val working: Int get() = count(Turn.entries.filter { it.isWorking })

    // 차례나 앞의 작업, 프로젝트를 기다리는 작업의 수.
    val waiting: Int get() = count(Turn.entries.filter { it.isWaiting })

    private fun count(chosen: List<Turn>): Int = chosen.sumOf { turns[it] ?: 0 }

    operator fun plus(other: InboxCounts) = InboxCounts(
        questions + other.questions, undecided + other.undecided, projects + other.projects,
        (turns.keys + other.turns.keys).associateWith { (turns[it] ?: 0) + (other.turns[it] ?: 0) },
    )

    companion object {
        val EMPTY = InboxCounts(questions = 0, undecided = 0, projects = 0, turns = emptyMap())
    }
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

    // 병합한 뒤 기준 branch의 CI가 실패해 자동 병합을 멈췄다(MergeWatcher).
    AUTO_MERGE_HALTED,
}
