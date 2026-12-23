package com.ade.application

import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskReader
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 작업 조회.
@Service
class GetTask(
    private val taskReader: TaskReader,
) {
    @Transactional(readOnly = true)
    fun execute(id: TaskId): Task = taskReader.read(id)
}
