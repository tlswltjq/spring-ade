package com.ade.domain

import java.time.Instant

// 저장된 시도. 실행 중이면 끝나야 알 수 있는 값이 없다.
class AttemptRecord(
    val id: AttemptId,
    val number: Int,
    val status: AttemptStatus,
    val agentName: String,
    // 에이전트를 설정 파일에 적던 때의 시도면 없다.
    val agentVersion: Int?,
    val executor: AgentExecutor,
    val model: String,
    val resourceName: String,
    // 앞의 에이전트 대신 이어 맡았으면 그 이유. V56 전의 시도에는 자원을 고른 이유가 있다.
    val resourceReason: String?,
    val billing: BillingType,
    val image: String?,
    val cliVersion: String?,
    val sessionId: String?,
    val startedAt: Instant,
    val finishedAt: Instant?,
    val failureReason: String?,
    val finalResponse: String?,
    // 읽지 못했으면 없다. 예: 실행 중이거나, 실행 중에 서버가 멈췄다.
    val usage: AgentUsage?,
    val quotas: List<QuotaUsage>,
    // 서버가 실행해 통과한 검증. 실행한 순서다. 하나라도 통과하지 못했으면 비어 있다. 실행하지 않은 것까지는 verification에 있다.
    val checks: List<PassedCheck>,
    // agent는 끝났지만 검증을 통과하지 못했거나 push하면 안 되는 것이 들어 있었다. 이 결과로는 PR을 열지 않는다. 검증에 실패한 것이면 고친 파일만 다음 시도가 이어받는다.
    val rejected: Boolean,
    // 통과하지 못한 검증과 그 출력. 검증에 실패한 시도에만 있다.
    val checkFailure: String?,
    // 무슨 일을 한 시도인지. 뜻은 Task.fixNumber와 같다.
    val fixNumber: Int = 0,
    // 서버가 검증한 기록. 아직 검증하지 않았거나, 이 기록을 남기기 전의 시도면 없다.
    val verification: Verification? = null,
    // 이 시도의 결과를 push한 commit. push하지 않았거나, 이 기록을 남기기 전의 시도면 없다.
    val pushedCommit: String? = null,
    // agent가 바꾼 파일이 없는 것을 보고 검증을 시작했다. 작업 공간에 바뀐 파일이 있으면 검증이 만든 것이다.
    val foundNoChanges: Boolean = false,
    // 모델을 부르기 전에 끝나 쓴 것이 없다. 이것을 남기기 전의 시도면 알 수 없어 false다.
    val isUnused: Boolean = false,
    val reviewParts: String? = null,
) {
    // agent가 끝난 결과를 다시 쓸 수 있다. 고친 파일이 작업 공간에 남아 있어야 한다. 앞의 일을 한 시도면 이미 push한 것이라 쓰지 않는다.
    fun isReusableFor(task: Task): Boolean = status == AttemptStatus.SUCCEEDED && !rejected && fixNumber == task.fixNumber

    // 사람에게 묻고 멈춘 것(TaskInquirer).
    val isAsking: Boolean get() = status == AttemptStatus.SUCCEEDED && rejected && checkFailure == null && AgentQuestion.isIn(finalResponse)

    // 고친 것이 작업 공간에 있다. 묻고 멈췄거나 검증을 통과하지 못한 때다. 그 밖에는 도중에 끝나 작업 공간을 치웠다.
    val keepsWorkspace: Boolean get() = isAsking || checkFailure != null
}

// 작업과 그 작업의 시도들. 시도는 번호 순서다.
class TaskHistory(
    val task: Task,
    val attempts: List<AttemptRecord>,
    // 이 작업이 사람에게 물은 것. 물은 차례다.
    val inquiries: List<Inquiry> = emptyList(),
) {
    // 이 시도가 이어서 고칠 실패. 같은 일을 한 앞의 시도에서 agent가 마지막으로 끝낸 것이 검증을 통과하지 못했을 때만 있다.
    fun findCheckFailureBefore(attempt: TaskAttempt): CheckFailure? {
        // 실패한 검증을 고치다가 물었으면 답을 듣고 마저 고친다.
        val output: String = findSameWorkBefore(attempt).lastOrNull { it.status == AttemptStatus.SUCCEEDED && !it.isAsking }?.checkFailure ?: return null
        return CheckFailure(output)
    }

    // 앞의 시도가 고친 것이 작업 공간에 있다.
    fun isWorkspaceKeptBefore(attempt: TaskAttempt): Boolean = findSameWorkBefore(attempt).lastOrNull()?.keepsWorkspace == true

    // 지금 새 시도를 시작하면 앞의 시도가 고친 것을 이어받는지. isWorkspaceKeptBefore와 같다.
    val isWorkspaceKept: Boolean get() = attempts.lastOrNull { it.fixNumber == task.fixNumber }?.keepsWorkspace == true

    // 바로 앞에서 사람에게 묻고 멈춘 시도. 횟수를 다 써 묻지 못했거나 답하지 않고 취소한 것도 있다.
    fun findAskedBefore(attempt: TaskAttempt): AttemptRecord? = findSameWorkBefore(attempt).lastOrNull()?.takeIf { it.isAsking }

    // 이 일을 하다가 물은 적이 있다. 기다리는 사이에 기준 branch가 앞서갔을 수 있다.
    fun hasAskedBefore(attempt: TaskAttempt): Boolean = findSameWorkBefore(attempt).any { it.isAsking }

    private fun findSameWorkBefore(attempt: TaskAttempt): List<AttemptRecord> = attempts.filter { it.number < attempt.number && it.fixNumber == attempt.fixNumber }
}

// 앞의 시도에서 통과하지 못한 검증.
class CheckFailure(
    // 어느 폴더의 무슨 명령이었는지와 그 출력.
    val output: String,
)
