package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.AutoMergeReader
import com.ade.domain.AutoMergeResults
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트에서 스스로 병합한 PR과 사람에게 넘긴 PR, 그 수를 조회.
@Service
@ConditionalOnAppMode
class GetAutoMergeResults(
    private val projectAccess: ProjectAccess,
    private val autoMergeReader: AutoMergeReader,
) {
    fun execute(viewer: Viewer, projectId: ProjectId): AutoMergeResults = autoMergeReader.readResults(projectAccess.get(viewer, projectId))
}
