package com.ade.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class TaskStatusTest {
    @Test
    @DisplayName("정한 전이만 허용한다. 끝난 상태에서는 어디로도 옮기지 않는다")
    fun allowsOnlyDefinedTransitions() {
        val allowed: Set<Pair<TaskStatus, TaskStatus>> = TaskStatus.entries
            .flatMap { from -> TaskStatus.entries.map { to -> from to to } }
            .filter { (from, to) -> from.canMoveTo(to) }
            .toSet()

        assertEquals(
            setOf(
                TaskStatus.QUEUED to TaskStatus.RUNNING,
                TaskStatus.QUEUED to TaskStatus.FAILED,
                TaskStatus.RUNNING to TaskStatus.PUSHED,
                TaskStatus.RUNNING to TaskStatus.NO_CHANGES,
                TaskStatus.RUNNING to TaskStatus.FAILED,
                TaskStatus.RUNNING to TaskStatus.QUEUED,
                TaskStatus.PUSHED to TaskStatus.PR_OPENED,
                TaskStatus.PUSHED to TaskStatus.FAILED,
            ),
            allowed,
        )
    }
}
