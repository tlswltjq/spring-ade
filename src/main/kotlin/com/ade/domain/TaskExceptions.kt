package com.ade.domain

import java.time.Duration

// 설정(ade.repositories)에 없는 저장소다.
class RepositoryNotAllowedException : RuntimeException()

// 그 id의 작업이 없다.
class TaskNotFoundException : RuntimeException()

// 같은 저장소, 이슈, 범위에 진행 중인 작업이 이미 있다. 저장소(TaskRepository)가 유일 제약 위반을 이 예외로 바꾼다.
class ActiveTaskExistsException : RuntimeException()

// 같은 저장소, 이슈, 범위에 진행 중인 작업이 있는데 지시(instruction)가 다르다. 새 지시를 조용히 버리지 않으려고 거절한다.
class DifferentInstructionException : RuntimeException()

// 같은 저장소, 이슈, 범위에 진행 중인 작업을 다른 에이전트가 맡고 있다. 새로 고른 에이전트를 조용히 버리지 않으려고 거절한다.
class DifferentAgentException : RuntimeException()

// 같은 저장소, 이슈, 범위에 진행 중인 작업이 있는데 먼저 끝나야 할 작업(after)이 다르다. 새로 적은 순서를 조용히 버리지 않으려고 거절한다.
class DifferentPriorTaskException : RuntimeException()

// 먼저 끝나야 할 작업으로 적은 것 가운데 적을 수 없는 작업이 있다. 없거나, 저장소나 기준 branch가 다르거나, 이슈와 범위가 같거나, 밖에서 연 PR이다.
class PriorTaskRejectedException : RuntimeException()

// 같은 저장소, 이슈, 범위의 작업이 이미 연 PR을 고치는 중이다. 새로 시킨 것을 조용히 버리지 않으려고 거절한다.
class FixInProgressException : RuntimeException()

// Goal 자신의 이슈다. 서버가 나눈 이슈로 하는 일이라 작업이나 분석으로 맡지 않는다.
class GoalIssueException : RuntimeException()

// 댓글에 적은 번호로는 먼저 끝나야 할 작업을 정할 수 없다. 화면과 API는 id로 고르므로 서로를 기다리게 되는 때(CIRCULAR)만 난다.
// number는 댓글에 적은 번호 가운데 문제가 된 것이다. 하나로 가릴 수 없으면(CIRCULAR) 없다.
class PriorTaskUnclearException(val problem: PriorTaskProblem, val number: Int? = null) : RuntimeException(problem.name)

enum class PriorTaskProblem {
    // 그 이슈에 맡은 작업도, 그 번호의 PR을 연 작업도 없다.
    NOT_FOUND,
    // 끝나지 않은 작업이 둘 이상이다.
    AMBIGUOUS,
    // 맡기려는 이슈 자신이다.
    SAME_ISSUE,
    // 그 작업이 이 이슈를 기다리고 있다.
    CIRCULAR,
    // 목표의 이슈다. 목표를 나눈 작업은 이슈를 나누면 끝나므로, 기다려도 목표가 끝나기를 기다리는 것이 아니다.
    GOAL,
    // 밖에서 연 PR이다. ADE의 작업이 아니라 기다릴 수 없다.
    OUTSIDE,
}

// 그 이름의 에이전트가 없다.
class AgentNotFoundException : RuntimeException()

// 작업을 맡길 에이전트가 등록되어 있지 않다.
class AgentNotRegisteredException : RuntimeException()

// 그 일을 맡지 않는 실행기의 에이전트다. 작업은 CLAUDE_CLI와 CODEX_CLI, 분석은 SPRING_AI만 맡는다.
class AgentNotSuitableException : RuntimeException()

// 등록할 수 없는 에이전트다.
class AgentRejectedException(val rejection: AgentRejection) : RuntimeException(rejection.name)

enum class AgentRejection {
    // 설정(ade.resources)에 없는 자원을 적었거나, 고를 수 있는 자원이 하나도 없다.
    RESOURCE_NOT_REGISTERED,
    // 실행기가 쓸 수 없는 종류의 자원이다.
    RESOURCE_NOT_SUPPORTED,
    // 자원의 예산이 한 번 실행할 때 예약하는 금액보다 작다.
    RESOURCE_BUDGET_TOO_SMALL,
    // 실행기에 없는 도구를 적었다.
    TOOL_NOT_SUPPORTED,
    // 서버가 비용을 계산하는 실행기인데, 모델의 가격이 설정(ade.model-prices)에 없다.
    MODEL_PRICE_NOT_REGISTERED,
    // 이미 등록한 이름의 실행기를 바꾸려 했다.
    EXECUTOR_CHANGED,
    // 고치는 화면을 연 뒤에 새 버전이 생겼다.
    VERSION_CHANGED,
    // fallback이 등록되어 있지 않거나, 작업을 맡지 않거나, 돌고 도는 연결이 된다.
    FALLBACK_NOT_SUITABLE,
}

// FAILED나 CANCELED가 아닌 작업은 다시 맡길 수 없다.
class TaskNotRetryableException : RuntimeException()

// push를 시작했거나 이미 끝난 작업은 취소할 수 없다.
class TaskNotCancelableException : RuntimeException()

// 실패한 작업만 그만둘 수 있다. 하고 있는 작업은 취소한다.
class TaskNotDismissibleException : RuntimeException()

// 바꿀 것이 없다고 끝났지만 확인되지 않은 작업만 끝난 것으로 할 수 있다.
class TaskNotAcceptableException : RuntimeException()

// 다시 맡기려는 작업과 같은 저장소, 이슈, 범위에 다른 작업이 진행 중이다.
class AnotherTaskActiveException : RuntimeException()

// agent를 실행할 준비를 하지 못했다. reason은 작업의 실패 이유로 그대로 보여 준다. 경로나 token을 넣지 않는다.
open class TaskPreparationException(val reason: String, message: String = reason, cause: Exception? = null) : RuntimeException(message, cause)

// 이슈를 맡은 첫 일인데 이 작업의 PR이 이미 있다. 백업에서 되살린 기록에는 그 PR이 없다. 다시 실행하면 PR의 branch를 덮어쓴다.
class PullRequestExistsException(val prUrl: String) : RuntimeException("이미 연 PR이 있어 실행하지 않았습니다.")

// GitHub에 닿지 않거나, GitHub가 잠시 답하지 못하거나, 호출 한도에 걸렸다. 기다렸다가 다시 하면 된다(OutageWaiter).
class GitHubUnavailableException(
    // 로그에만 남긴다.
    detail: String,
    // GitHub가 이만큼 기다리라고 했다.
    val retryAfter: Duration? = null,
    cause: Exception? = null,
) : TaskPreparationException("GitHub에 닿지 않거나 호출 한도에 걸려 그만두었습니다. 다시 맡겨 주세요.", detail, cause)

// 검증에 쓸 라이브러리나 Gradle을 받지 못했다. 받는 곳에 닿지 않거나 호출 한도에 걸렸다. 기다렸다가 다시 하면 된다(OutageWaiter).
class DownloadUnavailableException(
    // 작업의 실패 이유. 어느 검증이 어떻게 실패했는지까지 적는다.
    reason: String,
) : RuntimeException(reason)

// agent를 띄우지 못했다. 예: Docker가 꺼졌다. token을 쓰지 않은 것이 확실할 때만 던진다.
class AgentNotStartedException(cause: Exception) : RuntimeException(cause)

// agent가 고친 것을 PR로 내보낼 수 없다. reason은 작업의 실패 이유로 그대로 보여 준다. 경로나 token을 넣지 않는다.
class ChangeRejectedException(val reason: String) : RuntimeException(reason)

// GitHub가 PR을 거절했다. 예: 기준 branch가 없어졌다. reason은 GitHub가 알려 준 이유다. 작업의 실패 이유에 넣는다.
class PullRequestRejectedException(val reason: String) : RuntimeException(reason)

// 허용하지 않는 상태로 옮기려 했거나, 그사이 다른 곳에서 상태가 바뀌었다. 코드의 잘못이라 API 오류 코드를 두지 않는다.
class IllegalTaskTransitionException(id: TaskId, from: TaskStatus, to: TaskStatus) :
    RuntimeException("작업의 상태를 옮길 수 없습니다: ${id.value} $from -> $to")
