package com.ade.domain

import com.ade.storage.CheckProgressRepository
import org.springframework.stereotype.Component

// 작업에서 서버가 지금 실행하는 검증을 읽는다. 검증하고 있지 않으면 없다.
@Component
class CheckProgressReader(
    private val checkProgressRepository: CheckProgressRepository,
) {
    fun find(id: TaskId): CheckProgress? = findAll(listOf(id))[id]

    fun findAll(ids: Collection<TaskId>): Map<TaskId, CheckProgress> = checkProgressRepository.findRunning(ids)
}
