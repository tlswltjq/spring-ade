package com.ade.domain

import com.ade.storage.TaskRepository
import org.springframework.stereotype.Component

// 작업을 읽는다.
@Component
class TaskReader(
    private val taskRepository: TaskRepository,
) {
    fun read(id: TaskId): Task = taskRepository.find(id) ?: throw TaskNotFoundException()
}
