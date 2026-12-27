package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectTasks
import com.ade.domain.ProjectWorkReader
import com.ade.domain.TaskStage
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 프로젝트의 작업을 한 쪽씩 조회. page는 0부터 센다.
@Service
@ConditionalOnAppMode
class GetProjectTasks(
    private val projectAccess: ProjectAccess,
    private val projectWorkReader: ProjectWorkReader,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer, projectId: ProjectId, stage: TaskStage?, page: Int): ProjectTasks = projectWorkReader.readTasks(projectAccess.get(viewer, projectId), stage, page)
}
