package com.ade.application

import com.ade.domain.ConflictDetail
import com.ade.domain.ConflictReader
import com.ade.domain.RecordAccess
import com.ade.domain.TaskId
import com.ade.domain.TaskReader
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 작업의 PR이 기준 branch와 무엇이 부딪혔는지의 조회. 적어 둔 것만 읽는다.
@Service
class GetConflict(
    private val recordAccess: RecordAccess,
    private val taskReader: TaskReader,
    private val conflictReader: ConflictReader,
) {
    @Transactional(readOnly = true)
    fun execute(id: TaskId, viewer: Viewer? = null): ConflictDetail {
        recordAccess.requireVisible(viewer, id)
        return conflictReader.read(taskReader.read(id))
    }
}
