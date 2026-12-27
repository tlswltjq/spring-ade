package com.ade.domain

import com.ade.storage.InquiryRepository
import com.ade.storage.TaskAttemptRepository
import com.ade.storage.TaskRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 작업과 그 시도를 읽는다.
@Component
class TaskReader(
    private val taskRepository: TaskRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val inquiryRepository: InquiryRepository,
) {
    fun read(id: TaskId): Task = taskRepository.find(id) ?: throw TaskNotFoundException()

    // 시도의 사용량을 이어서 읽느라 트랜잭션이 필요하다.
    @Transactional(readOnly = true)
    fun readHistory(id: TaskId): TaskHistory = TaskHistory(read(id), taskAttemptRepository.findAll(id), inquiryRepository.findAll(InquirySubject.OfTask(id)))
}
