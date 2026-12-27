package com.ade.application

import com.ade.domain.RecordAccess
import com.ade.domain.Task
import com.ade.domain.TaskCanceler
import com.ade.domain.TaskId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 기다리거나 실행 중인 작업을 취소한다. 실행 중이면 멈추기를 기다리지 않고 돌아온다.
@Service
class CancelTask(
    private val recordAccess: RecordAccess,
    private val taskCanceler: TaskCanceler,
) {
    fun execute(id: TaskId, viewer: Viewer? = null): Task {
        recordAccess.requireChangeable(viewer, id)
        return taskCanceler.cancel(id)
    }
}
