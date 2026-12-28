package com.ade.domain

import com.ade.storage.AttemptActivityRepository
import org.springframework.stereotype.Component

// 지금 도는 agent가 마지막으로 한 일을 읽는다. agent가 돌고 있지 않거나 아직 한 일이 없으면 없다.
@Component
class ActivityReader(
    private val attemptActivityRepository: AttemptActivityRepository,
) {
    fun find(id: TaskId): AttemptActivity? = findAll(listOf(id))[id]

    fun findAll(ids: Collection<TaskId>): Map<TaskId, AttemptActivity> = attemptActivityRepository.findRunning(ids)
}
