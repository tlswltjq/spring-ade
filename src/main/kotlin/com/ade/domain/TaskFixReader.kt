package com.ade.domain

import com.ade.storage.TaskFixRepository
import org.springframework.stereotype.Component

// CI 실패를 고친 기록을 읽는다.
@Component
class TaskFixReader(
    private val taskFixRepository: TaskFixRepository,
) {
    // 이 작업이 지금 하는 고치기. 이슈를 맡은 첫 일이면 null이다.
    fun findCurrent(task: Task): TaskFix? = if (task.fixNumber == 0) null else taskFixRepository.findAll(task.id).single { it.number == task.fixNumber }

    // 번호 순서다.
    fun findAll(id: TaskId): List<TaskFix> = taskFixRepository.findAll(id)
}
