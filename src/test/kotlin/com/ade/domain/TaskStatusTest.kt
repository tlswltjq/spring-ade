package com.ade.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class TaskStatusTest {
    @Test
    @DisplayName("정한 전이만 허용한다. 끝난 상태에서는 FAILED와 CANCELED만 다시 QUEUED로 옮긴다")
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
                TaskStatus.QUEUED to TaskStatus.CANCELED,
                TaskStatus.RUNNING to TaskStatus.CANCELED,
                TaskStatus.FAILED to TaskStatus.QUEUED,
                TaskStatus.CANCELED to TaskStatus.QUEUED,
                // 다시 맡기지 않기로 한다.
                TaskStatus.FAILED to TaskStatus.CANCELED,
                // 사람에게 묻고, 답하면 이어서 한다.
                TaskStatus.RUNNING to TaskStatus.ASKED,
                TaskStatus.ASKED to TaskStatus.QUEUED,
                TaskStatus.ASKED to TaskStatus.FAILED,
                TaskStatus.ASKED to TaskStatus.CANCELED,
                TaskStatus.ASKED to TaskStatus.PR_OPENED,
                // PR의 CI 실패를 고친다.
                TaskStatus.PR_OPENED to TaskStatus.QUEUED,
                TaskStatus.RUNNING to TaskStatus.PR_OPENED,
                TaskStatus.QUEUED to TaskStatus.PR_OPENED,
            ),
            allowed,
        )
    }
}
