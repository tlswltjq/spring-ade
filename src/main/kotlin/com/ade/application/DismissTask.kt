package com.ade.application

import com.ade.domain.RecordAccess
import com.ade.domain.Task
import com.ade.domain.TaskCanceler
import com.ade.domain.TaskId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 실패한 작업을 다시 맡기지 않기로 한다. 취소한 작업이 되어 할 일에서 빠지고, 나중에 다시 맡길 수도 있다.
@Service
class DismissTask(
    private val recordAccess: RecordAccess,
    private val taskCanceler: TaskCanceler,
) {
    fun execute(id: TaskId, viewer: Viewer? = null): Task {
        recordAccess.requireChangeable(viewer, id)
        return taskCanceler.dismiss(id)
    }
}
