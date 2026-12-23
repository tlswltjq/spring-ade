package com.ade.domain

// agent를 한 번 실행하고 결과를 돌려준다. 끝날 때까지 기다린다.
// DB, 작업의 상태, GitHub를 모른다. 구현은 storage에 둔다(#5).
interface AgentRunner {
    fun run(job: AgentJob): AgentResult
}

// agent에 맡길 일. 서버가 준비를 마친 상태다(TaskPreparer).
class AgentJob(
    val attempt: TaskAttempt,
    val workspace: Workspace,
    val prompt: String,
)

class AgentResult(
    val outcome: AgentOutcome,
    // agent의 마지막 응답.
    val finalResponse: String? = null,
    // SUCCEEDED가 아닐 때의 이유.
    val failureReason: String? = null,
    val sessionId: String? = null,
    val cliVersion: String? = null,
)

// 실행이 끝난 모양. attemptStatus는 시도에 남길 상태다.
enum class AgentOutcome(val attemptStatus: AttemptStatus) {
    SUCCEEDED(AttemptStatus.SUCCEEDED),
    FAILED(AttemptStatus.FAILED),
    TIMED_OUT(AttemptStatus.TIMED_OUT),
}
