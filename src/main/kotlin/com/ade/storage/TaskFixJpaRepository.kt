package com.ade.storage

import org.springframework.data.jpa.repository.JpaRepository

interface TaskFixJpaRepository : JpaRepository<TaskFixEntity, TaskFixId> {
    fun findByIdTaskIdOrderByIdFixNumber(taskId: String): List<TaskFixEntity>
}
