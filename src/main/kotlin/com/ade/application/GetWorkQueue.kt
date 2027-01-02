package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectWorkReader
import com.ade.domain.Viewer
import com.ade.domain.WorkQueue
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 현재 작업 공간에서 실행 중이거나 대기 중인 일을 한 쪽씩 조회.
@Service
@ConditionalOnAppMode
class GetWorkQueue(
    private val projectAccess: ProjectAccess,
    private val projectWorkReader: ProjectWorkReader,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer, page: Int): WorkQueue = projectWorkReader.readQueue(projectAccess.findAll(viewer), page)
}
