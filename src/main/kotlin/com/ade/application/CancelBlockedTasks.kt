package com.ade.application

import com.ade.domain.RecordAccess
import com.ade.domain.TaskCanceler
import com.ade.domain.TaskId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 멈춘 작업 때문에 시작하지 못하는 작업을 한꺼번에 취소한다. 뒤의 뒤까지다.
@Service
class CancelBlockedTasks(
    private val recordAccess: RecordAccess,
    private val taskCanceler: TaskCanceler,
) {
    fun execute(id: TaskId, viewer: Viewer?) {
        recordAccess.requireChangeable(viewer, id)
        taskCanceler.cancelBlockedBy(id)
    }
}
