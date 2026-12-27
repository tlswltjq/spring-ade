package com.ade.application

import com.ade.domain.NoChangeAcceptor
import com.ade.domain.RecordAccess
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 바꿀 것이 없다고 끝났지만 확인되지 않은 작업을 끝난 것으로 한다. 그 작업을 기다리던 작업이 시작한다.
@Service
class AcceptNoChange(
    private val recordAccess: RecordAccess,
    private val noChangeAcceptor: NoChangeAcceptor,
) {
    fun execute(id: TaskId, viewer: Viewer? = null): Task {
        recordAccess.requireChangeable(viewer, id)
        return noChangeAcceptor.accept(id, viewer?.login)
    }
}
