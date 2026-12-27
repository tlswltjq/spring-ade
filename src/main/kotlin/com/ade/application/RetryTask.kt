package com.ade.application

import com.ade.domain.RecordAccess
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskRetrier
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 실패했거나 취소한 작업을 다시 맡긴다.
@Service
class RetryTask(
    private val recordAccess: RecordAccess,
    private val taskRetrier: TaskRetrier,
) {
    fun execute(id: TaskId, viewer: Viewer? = null): Task {
        recordAccess.requireChangeable(viewer, id)
        return taskRetrier.retry(id, leavesGoal = true)
    }
}
