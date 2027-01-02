package com.ade.application

import com.ade.domain.GateDesk
import com.ade.domain.GateView
import com.ade.domain.RecordAccess
import com.ade.domain.TaskId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

@Service
class ReadReviewPolicy(private val access: RecordAccess, private val desk: GateDesk) {
    fun execute(id: TaskId, viewer: Viewer?): GateView? {
        access.requireVisible(viewer, id)
        return desk.read(id, viewer)
    }
}

@Service
class DecideReviewPolicy(private val access: RecordAccess, private val desk: GateDesk) {
    fun execute(id: TaskId, viewer: Viewer?, token: String, approve: Boolean, reason: String) {
        access.requireChangeable(viewer, id)
        desk.decide(id, viewer, token, approve, reason)
    }
}
