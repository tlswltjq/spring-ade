package com.ade.domain

import java.time.Duration

// 서버가 어떻게 도는지 숫자로 남긴다. 구현은 storage에 둔다.
// 트랜잭션 안에서 부르면 그 트랜잭션이 저장된 뒤에 센다. 되돌려진 일은 세지 않는다. 남기지 못해도 예외를 던지지 않는다.
interface RunMetrics {
    // 기다리던 것을 꺼냈다. waited는 기다리기 시작한 때부터 잰 시간이다.
    fun started(kind: RunKind, waited: Duration)

    // 꺼낼 것을 한 번 찾아보았다. found가 false면 지금 실행할 수 있는 작업이 없었다.
    fun searched(took: Duration, found: Boolean)

    // 시도나 분석이 끝났다. 서버가 멈춰 끊긴 것은 여기에 들지 않는다(RunState.interrupted).
    fun finished(run: FinishedRun)

    // 작업이 끝난 상태가 됐다. failure는 FAILED일 때만 있다.
    fun taskEnded(status: TaskStatus, failure: FailureCause?)

    // PR이 병합됐거나 닫혔다. took은 연 때부터 잰 시간이고, helped는 사람이 commit을 더했는지다.
    fun pullRequestEnded(state: PullRequestState, took: Duration, helped: Boolean)

    // CI 실패를 고치는 일이 끝났다. 고치지 못한 것은 taskEnded가 센다.
    fun fixFinished(kind: FixKind, result: FixResult)

    // 끊긴 작업을 정리했다.
    fun recovered(moment: RecoveryMoment, recovery: Recovery)

    // 지금의 상태를 보여 준다. 읽지 못했으면 null이다.
    fun show(state: RunState?)
}

// 자원을 쓰는 실행의 종류.
enum class RunKind {
    TASK,
    ANALYSIS,
}

// 끝난 시도나 분석.
class FinishedRun(
    val kind: RunKind,
    val resource: AgentResource,
    val outcome: AgentOutcome,
    val took: Duration,
    val usage: AgentUsage?,
)

enum class RecoveryMoment {
    // 서버를 켤 때.
    STARTUP,

    // 서버가 도는 중에. 실행의 끝을 저장하지 못한 작업이다.
    RUNNING,
}

// 어느 때의 상태. DB에서 읽는다.
class RunState(
    val queues: Map<RunKind, QueueState>,
    // push했고 PR은 아직 없는 작업의 수.
    val pushed: Int,
    // 먼저 끝나야 할 작업을 기다리는 작업의 수. queues의 기다리는 수에는 들지 않는다.
    val blocked: Int,
    val resources: List<ResourceState>,
)

class QueueState(
    val waiting: Int,
    // 가장 오래 기다린 것이 기다린 시간. 기다리는 것이 없으면 0이다.
    val longestWait: Duration,
    val running: Int,
    // 지금까지 끊긴 시도나 분석의 수. DB에 남은 것을 모두 세어, 서버를 다시 켜도 이어진다.
    val interrupted: Long,
)
