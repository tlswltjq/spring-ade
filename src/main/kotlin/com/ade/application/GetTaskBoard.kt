package com.ade.application

import com.ade.domain.RecordAccess
import com.ade.domain.TaskBoard
import com.ade.domain.TaskBoardReader
import com.ade.domain.TaskFilter
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 보는 사람의 작업을 단계마다 세고, 조건에 맞는 작업의 목록을 조회.
@Service
class GetTaskBoard(
    private val recordAccess: RecordAccess,
    private val taskBoardReader: TaskBoardReader,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer?, filter: TaskFilter): TaskBoard = taskBoardReader.read(recordAccess.scopeOf(viewer), filter)
}
