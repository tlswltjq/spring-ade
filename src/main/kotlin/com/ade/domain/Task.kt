package com.ade.domain

import java.time.Instant

// 작업. 이슈의 한 범위를 PR 하나로 만드는 일이다. PR은 최대 하나다. 이슈 하나에 작업이 여럿일 수 있다.
class Task(
    val id: TaskId,
    // GitHub의 "owner/name".
    val repo: String,
    val issueNumber: Int,
    // 이슈에서 맡은 범위의 짧은 이름. 없으면 이슈 전체다. 범위끼리 겹치는지는 확인하지 않는다.
    val scope: String?,
    // agent에 이슈 내용과 함께 넘길 지시. 없을 수 있다.
    val instruction: String?,
    // 작업 branch를 따고 PR을 보낼 기준 branch. 접수할 때의 설정값이다. 이후 설정이 바뀌어도 이 작업은 그대로 간다.
    val baseBranch: String,
    val status: TaskStatus,
    // FAILED일 때의 이유. 그 밖에는 없다.
    val failureReason: String?,
    // PR_OPENED일 때의 PR 주소. 그 밖에는 없다.
    val prUrl: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

// 작업의 id. "tsk_" + 16진수 32자.
@JvmInline
value class TaskId(val value: String)

// QUEUED -> RUNNING -> PUSHED -> PR_OPENED. 바꿀 것이 없으면 RUNNING에서 NO_CHANGES로, 어느 단계에서든 FAILED로 끝날 수 있다.
enum class TaskStatus {
    // 접수됐고 worker가 꺼내기를 기다린다.
    QUEUED,
    // agent가 실행 중이다.
    RUNNING,
    // 변경을 push했고 PR은 아직 없다.
    PUSHED,
    // PR이 열렸다. 끝난 상태다.
    PR_OPENED,
    // agent가 정상으로 끝났고 바꿀 것이 없었다. 끝난 상태다.
    NO_CHANGES,
    // 실패했다. 끝난 상태다.
    FAILED,
}

// 작업 접수의 결과. created가 false면 이미 진행 중이던 작업이다.
class Submission(
    val task: Task,
    val created: Boolean,
)
