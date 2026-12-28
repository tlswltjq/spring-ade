package com.ade.domain

import java.time.Instant

// 사람이 볼 일로 묶은 작업의 단계. 작업의 상태(TaskStatus)와 PR의 상태를 함께 본다. DB에서 찾는 조건(TaskBoardRepository)과 같아야 한다.
enum class TaskStage {
    // 실행되기를 기다린다. PR을 고치려고 기다리는 것도 든다.
    WAITING,
    // 실행하거나 검증하거나 push하고 있다.
    RUNNING,
    // 사람에게 물었다. 사람이 답할 차례다.
    QUESTION,
    // PR이 열려 있다. 사람이 검토할 차례다.
    REVIEW,
    // 실패했다. 사람이 다시 맡기거나 그만둘 차례다.
    FAILED,
    // PR이 병합됐거나 닫혔거나, 바꿀 것이 없었거나, 취소했다.
    ENDED,
    ;

    companion object {
        fun of(status: TaskStatus, pullRequest: PullRequestState?): TaskStage = when (status) {
            TaskStatus.QUEUED -> WAITING
            TaskStatus.RUNNING, TaskStatus.PUSHED -> RUNNING
            TaskStatus.ASKED -> QUESTION
            TaskStatus.PR_OPENED -> if (pullRequest == PullRequestState.OPEN) REVIEW else ENDED
            TaskStatus.FAILED -> FAILED
            TaskStatus.NO_CHANGES, TaskStatus.CANCELED -> ENDED
        }
    }
}

// 끝나지 않은 작업의 단계를 프로젝트의 화면에 늘어놓는 차례. 지금 도는 것, 사람이 볼 것, 기다리는 것의 차례다.
object OngoingStages {
    val ORDER: List<TaskStage> = listOf(TaskStage.QUESTION, TaskStage.RUNNING, TaskStage.REVIEW, TaskStage.FAILED, TaskStage.WAITING)
}

// 저장소마다 그 단계인 작업의 수. 하나도 없는 것은 나오지 않는다.
class StageCount(
    val repo: String,
    val stage: TaskStage,
    val count: Int,
)

// 목록에 보여 줄 작업 하나.
class TaskSummary(
    val task: Task,
    // 아직 열지 않았으면 없다.
    val pullRequest: PullRequest?,
    // 이 작업을 막고 있는 작업들(PriorTaskReader). 사람이 먼저 볼 것부터다. 다른 작업을 기다리지 않으면 비어 있다.
    val blockers: List<PriorTask>,
    // 프로젝트의 화면에서만 채운다(AutoMergeReader).
    val autoMerge: AutoMergeState?,
    // 이슈의 제목. 아직 읽지 않았거나 GitHub에 없으면 없다.
    val title: String?,
    val turn: TaskTurn,
    // Turn.AGENT면 등록해야 하는 에이전트. 아니면 없다.
    val missingAgent: MissingAgent? = null,
) {
    val stage: TaskStage get() = TaskStage.of(task.status, pullRequest?.state)

    // 사람을 기다리기 시작한 때. 사람의 차례가 아니면 작업이 마지막으로 바뀐 때다. TurnSql.turnsOf와 같아야 한다.
    val since: Instant
        get() = when (turn.turn) {
            Turn.BROKEN -> pullRequest?.baseCi?.since ?: task.updatedAt
            in Turn.REVIEWS -> pullRequest?.openedAt ?: task.updatedAt
            Turn.BLOCKS -> pullRequest?.endedAt ?: task.updatedAt
            else -> task.updatedAt
        }
}

// 목록에서 볼 것. 없는 조건은 거르지 않는다.
class TaskFilter(
    val repo: String?,
    val stage: TaskStage?,
    // 0부터 센다.
    val page: Int,
) {
    init {
        require(page >= 0) { "page는 0 이상이어야 합니다." }
    }
}

class TaskBoard(
    // 등록한 저장소와, 등록에서 뺐지만 작업이 남은 저장소. 이름 순서다.
    val repos: List<String>,
    // 거르지 않고 센 것이다.
    val counts: List<StageCount>,
    // 조건에 맞는 작업의 한 쪽. 마지막으로 바뀐 것부터다.
    val tasks: List<TaskSummary>,
    // 디스크가 모자라 새 작업을 시작하지 않는다. 아니면 null이다.
    val diskShortage: DiskShortage?,
) {
    companion object {
        const val PAGE_SIZE = 50
    }
}
