package com.ade.domain

import java.math.BigDecimal
import java.time.Instant

// agent를 한 번 실행하고 결과를 돌려준다. 끝날 때까지 기다린다.
// DB, 작업의 상태, GitHub를 모른다. 구현은 storage에 둔다.
// 서버가 멈추는 중이면 agent를 멈추고 AgentInterruptedException(쓴 양을 받을 새가 없었으면 InterruptedException)을, agent를 띄우지 못했으면 AgentNotStartedException을 던진다.
interface AgentRunner {
    fun run(job: AgentJob): AgentResult
}

// agent에 맡길 일. 서버가 준비를 마친 상태다(TaskPreparer).
class AgentJob(
    val attempt: TaskAttempt,
    val assignment: AgentAssignment,
    val workspace: Workspace,
    val runtime: AgentRuntime,
    val prompt: String,
    // 오면 agent를 멈춘다.
    val cancel: CancelSignal,
    // agent가 도구를 쓸 때마다 부른다. 출력을 읽는 thread에서 부르므로 바로 돌아와야 한다.
    val onAction: (AgentAction) -> Unit = {},
    val reviewParts: List<String> = emptyList(),
) {
    fun reporting(onAction: (AgentAction) -> Unit) = AgentJob(attempt, assignment, workspace, runtime, prompt, cancel, onAction, reviewParts)
}

class AgentResult(
    val outcome: AgentOutcome,
    // agent의 마지막 응답.
    val finalResponse: String? = null,
    // SUCCEEDED가 아닐 때의 이유.
    val failureReason: String? = null,
    val sessionId: String? = null,
    val cliVersion: String? = null,
    // 실행한 Docker image. 이름과 id다.
    val image: String? = null,
    // 허용 목록에 없어 거절된 도구 호출. 예: Bash: curl https://example.com
    val deniedTools: List<String> = emptyList(),
    // 실행하지 못했으면 없다.
    val usage: AgentUsage? = null,
    val quotas: List<QuotaUsage> = emptyList(),
    // false면 agent가 일을 시작하지 않아 token을 쓰지 않은 것이 확실하다.
    val agentStarted: Boolean = true,
    // 분할 리뷰의 묶음별 원문. PR에 게시하는 응답과 분리한다.
    val reviewParts: String? = null,
) {
    fun withResponse(finalResponse: String?) = AgentResult(outcome, finalResponse, failureReason, sessionId, cliVersion, image, deniedTools, usage, quotas, agentStarted, reviewParts)

    companion object {
        const val SERVER_STOPPED = "실행 중에 서버가 멈췄습니다."
    }
}

// 서버가 멈추는 중이라 agent를 끊었다. 그때까지의 결과와 쓴 양을 함께 던진다. 끊는 사이에 일을 마쳤으면 결과는 성공이다. 버리면 얼마를 썼는지 몰라 쓸 수 있던 금액을 모두 쓴 것으로 센다(GoalSpending).
class AgentInterruptedException(val result: AgentResult) : InterruptedException("서버가 멈추는 중이라 agent를 끊었다")

// 한 번 실행하며 쓴 token.
class AgentUsage(
    val models: List<ModelUsage>,
    // false면 실행이 도중에 끊겼거나 값이 빠져 일부만 셌다. 실제로는 더 썼을 수 있다.
    val complete: Boolean,
)

class ModelUsage(
    val model: String,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    // CLI나 서버가 가격표로 계산한 추정이다. 모르면 없다.
    val estimatedCostUsd: BigDecimal?,
)

// 실행에 쓴 계정의 한도. 한도 종류마다 하나다. 모르는 값은 없다.
class QuotaUsage(
    // 예: five_hour, seven_day.
    val window: String,
    // 이번 실행에서 처음 읽은 사용률과 마지막에 읽은 사용률. 1이면 다 썼다.
    val firstUtilization: BigDecimal?,
    val lastUtilization: BigDecimal?,
    // 마지막에 읽은 상태. 예: allowed, rejected.
    val status: String?,
    val resetsAt: Instant?,
)

// 실행이 끝난 모양. attemptStatus는 시도에 남길 상태다.
enum class AgentOutcome(val attemptStatus: AttemptStatus) {
    SUCCEEDED(AttemptStatus.SUCCEEDED),
    FAILED(AttemptStatus.FAILED),
    TIMED_OUT(AttemptStatus.TIMED_OUT),
    // 에이전트의 금액 상한을 넘겨 멈췄다.
    BUDGET_EXCEEDED(AttemptStatus.FAILED),
    LIMIT_EXCEEDED(AttemptStatus.LIMIT_EXCEEDED),
    CANCELED(AttemptStatus.CANCELED),
    // 서버가 멈추면서 끊었다. AgentInterruptedException에만 든다.
    INTERRUPTED(AttemptStatus.INTERRUPTED),
}
