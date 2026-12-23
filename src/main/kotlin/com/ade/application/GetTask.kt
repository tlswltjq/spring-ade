package com.ade.application

import com.ade.domain.TaskHistory
import com.ade.domain.TaskId
import com.ade.domain.TaskReader
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 작업과 그 시도 조회.
@Service
class GetTask(
    private val taskReader: TaskReader,
) {
    @Transactional(readOnly = true)
    fun execute(id: TaskId): TaskHistory = taskReader.readHistory(id)
}
