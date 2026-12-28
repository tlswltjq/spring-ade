package com.ade.domain

import java.time.Instant
import java.util.UUID

// 작업. PR 하나로 끝낼 일이다. 이슈 하나를 통째로 맡기거나, 범위(scope)로 나눠 작업 여럿으로 맡긴다.
class Task(
    val id: TaskId,
    // GitHub의 "owner/name". 접수할 때의 이름이다.
    val repo: String,
    // 맡은 이슈의 번호. 밖에서 연 PR을 판정하는 작업(TaskKind.REVIEW)이면 그 PR의 번호다. GitHub는 이슈와 PR에 번호를 이어 매긴다.
    val issueNumber: Int,
    // 범위의 짧은 이름. 없으면 이슈 전체다.
    val scope: String?,
    // agent에 이슈 내용과 함께 넘길 지시.
    val instruction: String?,
    // 맡을 에이전트의 이름. 버전은 실행할 때의 마지막 것이다. 없으면 에이전트를 고를 수 없던 때에 접수한 작업이고, 기본 에이전트가 맡는다.
    val agentName: String?,
    // 작업 branch를 따고 PR을 보낼 기준 branch. 접수할 때의 설정값이다. 이후 설정이 바뀌어도 이 작업은 그대로 간다.
    val baseBranch: String,
    val status: TaskStatus,
    // 취소를 받아 멈추는 중이다. RUNNING일 때만 true일 수 있다.
    val cancelRequested: Boolean,
    // FAILED일 때의 이유. 그 밖에는 없다.
    val failureReason: String?,
    // 연 PR의 주소. 아직 열지 않았으면 없다.
    val prUrl: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    // 지금 하는(또는 마지막으로 한) 일. 0이면 이슈를 맡은 첫 일이고, 아니면 연 PR을 고치는 몇 번째 일(TaskFix)인지다.
    val fixNumber: Int = 0,
    // 먼저 끝나야 할 작업들. 모두 PR이 병합되거나 바꿀 것이 없었어야(NO_CHANGES) 꺼낸다. 확인하지 못한 것(isUndecided)은 사람이 정할 때까지 기다린다. 없으면 바로 꺼낼 수 있다.
    val after: List<TaskId> = emptyList(),
    // push를 시작해 더는 취소할 수 없다. RUNNING일 때만 true일 수 있다.
    val cancelClosed: Boolean = false,
    // DB에 등록한 프로젝트와, 접수할 때의 설정. 끝날 때까지 이 설정을 따른다. 설정 파일에 적은 저장소면 없다.
    val projectId: ProjectId? = null,
    val revisionId: RevisionId? = null,
    val kind: TaskKind = TaskKind.CHANGE,
    // 이 작업이 속한 Goal. 사람이 따로 맡긴 작업이면 없다.
    val goalId: GoalId? = null,
    // FAILED일 때의 종류. 적기 전에 실패한 것에는 없다.
    val failureCause: FailureCause? = null,
    // NO_CHANGES일 때, 바꿀 것이 없다는 말을 서버가 어디까지 확인했는지. 적기 전에 끝난 작업과 Goal을 나누는 작업에는 없고, 끝난 것으로 본다.
    val noChange: NoChange? = null,
) {
    val repository: RepositoryRef get() = RepositoryRef(repo, projectId)

    val cancelable: Boolean get() = status == TaskStatus.QUEUED || status == TaskStatus.ASKED || (status == TaskStatus.RUNNING && !cancelRequested && !cancelClosed)

    // 바꿀 것이 없다고 끝났지만 확인되지 않아, 뒤의 작업을 시작해도 되는지 사람이 정해야 한다.
    val isUndecided: Boolean get() = noChange != null && !noChange.result.opensFollowers

    // 서버가 이 작업의 변경을 commit하고 push하는 branch.
    val branchName: String = "ade/task-${id.value}"

    // 상태만 옮긴 새 값. 옮겨도 되는지는 TaskMover가 확인한다.
    fun movedTo(status: TaskStatus, failureReason: String?, prUrl: String?, now: Instant, fixNumber: Int = this.fixNumber, failureCause: FailureCause? = null, noChange: NoChange? = null): Task = Task(
        id = id,
        repo = repo,
        issueNumber = issueNumber,
        scope = scope,
        instruction = instruction,
        agentName = agentName,
        baseBranch = baseBranch,
        status = status,
        cancelRequested = false,
        failureReason = failureReason,
        prUrl = prUrl ?: this.prUrl,
        createdAt = createdAt,
        updatedAt = now,
        fixNumber = fixNumber,
        after = after,
        projectId = projectId,
        revisionId = revisionId,
        kind = kind,
        goalId = goalId,
        failureCause = failureCause,
        noChange = noChange,
    )
}

// 작업의 종류.
enum class TaskKind {
    // 이슈를 맡아 코드를 고치고 PR을 연다.
    CHANGE,

    // 코드를 읽고 Goal을 나누거나 끝났는지 본다. 고치지 않고 PR도 열지 않는다. 끝나면 NO_CHANGES다.
    PLAN,

    // 밖에서 연 PR(ADE의 작업이 열지 않은 것)을 판정한다. 코드를 고치지 않는다. 처음부터 PR_OPENED고, 하는 일은 병합 전 리뷰(FixCause.MergeReview)뿐이다(OutsidePullRequestReviewer).
    REVIEW,
}

// 작업의 id. "tsk_" + 16진수 32자.
@JvmInline
value class TaskId(val value: String) {
    companion object {
        fun next() = TaskId("tsk_" + UUID.randomUUID().toString().replace("-", ""))
    }
}

// QUEUED -> RUNNING -> PUSHED -> PR_OPENED. 바꿀 것이 없으면 RUNNING -> NO_CHANGES다. 어느 단계에서든 FAILED로 끝날 수 있다.
// 기다리거나 실행 중일 때 사람이 멈추면 CANCELED다.
// 스스로 정할 수 없는 것이 있으면 RUNNING -> ASKED로 멈추고, 사람이 답하면 QUEUED로 돌아가 이어서 한다.
// 검증이 실패해 이어서 고치거나, 실행 중에 서버가 멈췄거나, 사용 한도에 걸렸으면 RUNNING -> QUEUED로, 사람이 다시 맡기면 FAILED나 CANCELED에서 QUEUED로 돌아가 다시 기다린다.
// PR의 CI가 실패하거나 사람이 댓글로 시키면 PR_OPENED -> QUEUED로 돌아가 고치고, 끝나면 PUSHED를 거치지 않고 PR_OPENED가 된다. 고칠 필요가 없어졌으면 QUEUED에서 바로 돌아간다.
enum class TaskStatus {
    // 접수됐고 worker가 꺼내기를 기다린다.
    QUEUED,
    // worker가 맡아 agent를 실행하거나, 검증하거나, push하고 있다.
    RUNNING,
    // 사람에게 물었고 답을 기다린다(Inquiry). worker도 자원도 쓰지 않는다.
    ASKED,
    // 변경을 push했고 PR은 아직 없다.
    PUSHED,
    // PR이 열렸다. 끝난 상태지만, CI가 실패하거나 사람이 댓글로 시키면 서버가 다시 기다리게 한다(FixStarter).
    PR_OPENED,
    // agent가 정상으로 끝났고 바꿀 것이 없었다. PR은 없다. 끝난 상태다.
    NO_CHANGES,
    // 실패했다. 끝난 상태다. 사람이 다시 맡길 수 있다.
    FAILED,
    // 사람이 멈췄다. 끝난 상태다. 사람이 다시 맡길 수 있다.
    CANCELED,
    ;

    // 사람이나 서버가 다시 맡기지 않는 한 더 하지 않는다.
    val isEnded: Boolean get() = this == PR_OPENED || this == NO_CHANGES || this == FAILED || this == CANCELED

    fun canMoveTo(next: TaskStatus): Boolean = when (this) {
        QUEUED -> next == RUNNING || next == FAILED || next == CANCELED || next == PR_OPENED
        RUNNING -> next == PUSHED || next == NO_CHANGES || next == FAILED || next == QUEUED || next == CANCELED || next == PR_OPENED || next == ASKED
        ASKED -> next == QUEUED || next == FAILED || next == CANCELED || next == PR_OPENED
        PUSHED -> next == PR_OPENED || next == FAILED
        // 다시 맡기지 않기로 했다.
        FAILED -> next == QUEUED || next == CANCELED
        CANCELED, PR_OPENED -> next == QUEUED
        NO_CHANGES -> false
    }
}

// 작업 접수의 결과. created가 false면 이미 진행 중이던 작업이다.
class Submission(
    val task: Task,
    val created: Boolean,
)

// 접수할 내용. 진행 중인 작업은 저장소, 이슈, 범위마다 하나다.
class TaskOrder(
    val repository: TargetRepository,
    val issueNumber: Int,
    val scope: String?,
    val instruction: String?,
    val agentName: String,
    // 먼저 끝나야 할 작업들. 없으면 비어 있다.
    val after: List<TaskId>,
    val kind: TaskKind = TaskKind.CHANGE,
    // 속한 Goal. 적지 않아도 Goal을 나눈 이슈면 TaskSubmitter가 채운다.
    val goalId: GoalId? = null,
) {
    companion object {
        // 길이는 table의 column에 맞춘다.
        val SCOPE = Regex("[a-z0-9-]{1,50}")
        const val MAX_INSTRUCTION_LENGTH = 4000

        // 화면과 API, 이슈의 댓글에서 한 작업에 적을 수 있는 앞의 작업의 수.
        const val MAX_PRIORS = 50
    }
}
