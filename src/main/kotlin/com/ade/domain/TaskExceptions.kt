package com.ade.domain

// 설정(ade.repositories)에 없는 저장소다.
class RepositoryNotAllowedException : RuntimeException()

// 그 id의 작업이 없다.
class TaskNotFoundException : RuntimeException()

// 같은 저장소, 이슈, 범위에 진행 중인 작업이 이미 있다. 저장소(TaskRepository)가 유일 제약 위반을 이 예외로 바꾼다.
class ActiveTaskExistsException : RuntimeException()

// 같은 저장소, 이슈, 범위에 진행 중인 작업이 있는데 지시(instruction)가 다르다. 새 지시를 조용히 버리지 않으려고 거절한다.
class DifferentInstructionException : RuntimeException()
