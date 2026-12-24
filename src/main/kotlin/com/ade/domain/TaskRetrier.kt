package com.ade.domain

import org.springframework.stereotype.Component

// 실패했거나 취소한 작업을 다시 기다리게 한다. 새 작업을 만들지 않아 branch와 PR이 하나로 유지된다. 어디부터 할지는 꺼낼 때 정한다(TaskClaimer).
@Component
class TaskRetrier(
    private val taskReader: TaskReader,
    private val targetRepositories: TargetRepositories,
    private val taskMover: TaskMover,
) {
    // 동시에 여러 번 와도 하나만 옮긴다. TaskMover가 DB의 상태를 보고 옮긴다.
    fun retry(id: TaskId): Task {
        val task: Task = taskReader.read(id)
        // 실행 중인 작업도 QUEUED로 옮길 수 있다(InterruptedTaskRecoverer). 그래서 여기서 따로 막는다.
        if (task.status != TaskStatus.FAILED && task.status != TaskStatus.CANCELED) throw TaskNotRetryableException()
        // 접수한 뒤 설정에서 뺀 저장소일 수 있다.
        targetRepositories.get(task.repo)
        try {
            return taskMover.move(task, TaskStatus.QUEUED)
        } catch (e: IllegalTaskTransitionException) {
            // 그사이 다른 요청이 먼저 옮겼다.
            throw TaskNotRetryableException()
        } catch (e: ActiveTaskExistsException) {
            throw AnotherTaskActiveException()
        }
    }
}
