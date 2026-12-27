package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.AutoMergePolicy
import com.ade.domain.AutoMergeReader
import com.ade.domain.Project
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트의 자동 병합 규칙을 조회.
@Service
@ConditionalOnAppMode
class GetAutoMerge(
    private val projectAccess: ProjectAccess,
    private val autoMergeReader: AutoMergeReader,
) {
    fun execute(viewer: Viewer, projectId: ProjectId): AutoMergePolicy {
        val project: Project = projectAccess.get(viewer, projectId)
        return autoMergeReader.readPolicy(project)
    }
}
