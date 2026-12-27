package com.ade.domain

// 작업이 FAILED로 끝난 까닭.
class TaskFailure(
    val cause: FailureCause,
    // 사람이 읽을 이유. 작업의 failureReason이 된다.
    val reason: String,
)

// 실패의 종류. 지표에서 실패를 나눠 세고, Goal이 같은 작업을 다시 할지 정하는 데 쓴다. 작업에 저장한다.
enum class FailureCause {
    // 에이전트를 등록한 뒤에 자원의 설정이 바뀌어 실행할 수 없다.
    RESOURCE_SETTING,
    // 이슈나 저장소를 읽지 못했거나 agent를 띄우지 못했다.
    PREPARATION,
    // agent가 오류로 끝났다.
    AGENT,
    // 시간 상한을 넘겼다.
    TIME_LIMIT,
    // 금액 상한을 넘겼다.
    BUDGET,
    // 검증을 통과하지 못했다.
    CHECK_FAILED,
    // 검증을 실행하지 못했다.
    CHECK_NOT_RUN,
    // 사람에게 물을 수 있는 횟수를 다 썼는데 정하지 못한 것이 남았다.
    QUESTIONS,
    // push하면 안 되는 것이 들었거나 GitHub가 push를 거절했다.
    PUSH_REJECTED,
    // push하지 못했다.
    PUSH_FAILED,
    // GitHub가 PR을 거절했다.
    PULL_REQUEST_REJECTED,
    // 연달아 여러 번 끊겼다.
    INTERRUPTED,
    // agent가 끝난 뒤의 결과를 저장하지 못했다.
    RESULT_NOT_SAVED,
    // 백업에서 되살려, 그 뒤에 어떻게 됐는지 알 수 없다.
    RESTORED,
    // 저장소를 볼 권한을 잃어 GitHub에 쓰지 않고 멈췄다.
    PROJECT_BLOCKED,
    // Goal을 나눈 agent의 답이 정해 둔 형식이 아니다.
    PLAN_UNREADABLE,
}
