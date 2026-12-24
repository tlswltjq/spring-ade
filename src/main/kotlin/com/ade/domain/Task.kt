package com.ade.domain

import java.time.Instant

// 작업. PR 하나로 끝낼 일이다. 이슈 하나를 통째로 맡기거나, 범위(scope)로 나눠 작업 여럿으로 맡긴다.
class Task(
    val id: TaskId,
    // GitHub의 "owner/name".
    val repo: String,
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
    // PR_OPENED일 때의 PR 주소. 그 밖에는 없다.
    val prUrl: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    // 서버가 이 작업의 변경을 commit하고 push하는 branch.
    val branchName: String = "ade/task-${id.value}"

    // 상태만 옮긴 새 값. 옮겨도 되는지는 TaskMover가 확인한다.
    fun movedTo(status: TaskStatus, failureReason: String?, prUrl: String?, now: Instant): Task = Task(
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
        prUrl = prUrl,
        createdAt = createdAt,
        updatedAt = now,
    )
}

// 작업의 id. "tsk_" + 16진수 32자.
@JvmInline
value class TaskId(val value: String)

// QUEUED -> RUNNING -> PUSHED -> PR_OPENED. 바꿀 것이 없으면 RUNNING -> NO_CHANGES다. 어느 단계에서든 FAILED로 끝날 수 있다.
// 기다리거나 실행 중일 때 사람이 멈추면 CANCELED다.
// 실행 중에 서버가 멈췄거나 사용 한도에 걸렸으면 RUNNING -> QUEUED로, 사람이 다시 맡기면 FAILED나 CANCELED에서 QUEUED로 돌아가 다시 기다린다.
enum class TaskStatus {
    // 접수됐고 worker가 꺼내기를 기다린다.
    QUEUED,
    // worker가 맡아 agent를 실행하거나, 검증하거나, push하고 있다.
    RUNNING,
    // 변경을 push했고 PR은 아직 없다.
    PUSHED,
    // PR이 열렸다. 끝난 상태다.
    PR_OPENED,
    // agent가 정상으로 끝났고 바꿀 것이 없었다. PR은 없다. 끝난 상태다.
    NO_CHANGES,
    // 실패했다. 끝난 상태다. 사람이 다시 맡길 수 있다.
    FAILED,
    // 사람이 멈췄다. 끝난 상태다. 사람이 다시 맡길 수 있다.
    CANCELED,
    ;

    fun canMoveTo(next: TaskStatus): Boolean = when (this) {
        QUEUED -> next == RUNNING || next == FAILED || next == CANCELED
        RUNNING -> next == PUSHED || next == NO_CHANGES || next == FAILED || next == QUEUED || next == CANCELED
        PUSHED -> next == PR_OPENED || next == FAILED
        FAILED, CANCELED -> next == QUEUED
        PR_OPENED, NO_CHANGES -> false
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
) {
    companion object {
        // 길이는 table의 column에 맞춘다.
        val SCOPE = Regex("[a-z0-9-]{1,50}")
        const val MAX_INSTRUCTION_LENGTH = 4000
    }
}
