package com.ade.domain

// 설정(ade.repositories)에 없는 저장소다.
class RepositoryNotAllowedException : RuntimeException()

// 그 id의 작업이 없다.
class TaskNotFoundException : RuntimeException()

// 같은 저장소, 이슈, 범위에 진행 중인 작업이 이미 있다. 저장소(TaskRepository)가 유일 제약 위반을 이 예외로 바꾼다.
class ActiveTaskExistsException : RuntimeException()

// 같은 저장소, 이슈, 범위에 진행 중인 작업이 있는데 지시(instruction)가 다르다. 새 지시를 조용히 버리지 않으려고 거절한다.
class DifferentInstructionException : RuntimeException()

// FAILED나 CANCELED가 아닌 작업은 다시 맡길 수 없다.
class TaskNotRetryableException : RuntimeException()

// push를 시작했거나 이미 끝난 작업은 취소할 수 없다.
class TaskNotCancelableException : RuntimeException()

// 다시 맡기려는 작업과 같은 저장소, 이슈, 범위에 다른 작업이 진행 중이다.
class AnotherTaskActiveException : RuntimeException()

// agent를 실행할 준비를 하지 못했다. reason은 작업의 실패 이유로 그대로 보여 준다. 경로나 token을 넣지 않는다.
class TaskPreparationException(val reason: String) : RuntimeException(reason)

// agent를 띄우지 못했다. 예: Docker가 꺼졌다. token을 쓰지 않은 것이 확실할 때만 던진다.
class AgentNotStartedException(cause: Exception) : RuntimeException(cause)

// agent가 고친 것을 PR로 내보낼 수 없다. reason은 작업의 실패 이유로 그대로 보여 준다. 경로나 token을 넣지 않는다.
class ChangeRejectedException(val reason: String) : RuntimeException(reason)

// GitHub가 PR을 거절했다. 예: 기준 branch가 없어졌다. reason은 GitHub가 알려 준 이유다. 작업의 실패 이유에 넣는다.
class PullRequestRejectedException(val reason: String) : RuntimeException(reason)

// 허용하지 않는 상태로 옮기려 했거나, 그사이 다른 곳에서 상태가 바뀌었다. 코드의 잘못이라 API 오류 코드를 두지 않는다.
class IllegalTaskTransitionException(id: TaskId, from: TaskStatus, to: TaskStatus) :
    RuntimeException("작업의 상태를 옮길 수 없습니다: ${id.value} $from -> $to")
