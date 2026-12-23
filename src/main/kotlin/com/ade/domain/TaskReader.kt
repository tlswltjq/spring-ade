package com.ade.domain

import com.ade.storage.TaskAttemptRepository
import com.ade.storage.TaskRepository
import org.springframework.stereotype.Component

// 작업과 그 시도를 읽는다.
@Component
class TaskReader(
    private val taskRepository: TaskRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
) {
    fun read(id: TaskId): Task = taskRepository.find(id) ?: throw TaskNotFoundException()

    // 부르는 쪽이 연 트랜잭션 안에서 부른다. 시도의 사용량을 이어서 읽는다.
    fun readHistory(id: TaskId): TaskHistory = TaskHistory(read(id), taskAttemptRepository.findAll(id))
}
