package com.ade.domain

import java.time.Instant

// 실행 시도. 작업을 위해 agent를 한 번 실행한 것이다.
class TaskAttempt(
    val id: AttemptId,
    val taskId: TaskId,
    // 그 작업의 몇 번째 시도인지. 1부터 센다.
    val number: Int,
    val startedAt: Instant,
    // 무슨 일을 하는 시도인지. 뜻은 Task.fixNumber와 같다.
    val fixNumber: Int = 0,
) : ContainerOwner {
    override val containerId: String get() = id.value
    override val containerLabels: List<String> get() = listOf("ade.task=${taskId.value}", "ade.attempt=${id.value}")
}

// 시도를 맡은 에이전트와 자원. 시작할 때 정하고, 이후 에이전트를 고쳐도 이 시도는 그대로다.
class AgentAssignment(
    val agent: RegisteredAgent,
    // 실행에 쓰는 자원과 예약한 금액.
    val reservation: Reservation,
    // 금액 상한이 에이전트에 적은 것보다 작으면, 작업에 쓸 수 있는 것이 그만큼만 남은 까닭. 아니면 없다.
    val budgetNote: String? = null,
)

// 시도의 id. "att_" + 16진수 32자.
@JvmInline
value class AttemptId(val value: String)

enum class AttemptStatus {
    RUNNING,
    // agent가 정상으로 끝났다. 바꿀 것이 없었던 경우도 여기에 든다.
    SUCCEEDED,
    FAILED,
    // 시간 상한을 넘겨 멈췄다.
    TIMED_OUT,
    // 실행에 쓴 계정의 사용 한도에 걸렸다.
    LIMIT_EXCEEDED,
    // 사람이 취소해 멈췄다.
    CANCELED,
    // 실행 중에 서버가 멈췄다.
    INTERRUPTED,
}

// 꺼낸 작업과 그 작업의 시도.
class ClaimedTask(
    val task: Task,
    val attempt: TaskAttempt,
    // 없으면 이 시도의 agent는 이미 끝났고 고친 파일이 작업 공간에 있다. 검증부터 이어서 한다.
    val assignment: AgentAssignment?,
    // 사람이 취소하면 온다.
    val cancel: CancelSignal,
)
