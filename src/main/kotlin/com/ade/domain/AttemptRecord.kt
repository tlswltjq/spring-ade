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
    // 그 자원을 고른 이유. 이유를 남기기 전의 시도면 없다.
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
    // 서버가 실행해 통과한 검증. 실행한 순서다.
    val checks: List<PassedCheck>,
    // agent는 끝났지만 검증을 통과하지 못했거나 push하면 안 되는 것이 들어 있었다. 이 결과는 다시 쓰지 않는다.
    val rejected: Boolean,
    // 무슨 일을 한 시도인지. 뜻은 Task.fixNumber와 같다.
    val fixNumber: Int = 0,
) {
    // agent가 끝난 결과를 다시 쓸 수 있다. 고친 파일이 작업 공간에 남아 있어야 한다. 앞의 일을 한 시도면 이미 push한 것이라 쓰지 않는다.
    fun isReusableFor(task: Task): Boolean = status == AttemptStatus.SUCCEEDED && !rejected && fixNumber == task.fixNumber
}

// 작업과 그 작업의 시도들. 시도는 번호 순서다.
class TaskHistory(
    val task: Task,
    val attempts: List<AttemptRecord>,
)
