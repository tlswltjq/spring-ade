package com.ade.application

import com.ade.domain.AnalysisBoard
import com.ade.domain.AnalysisFilter
import com.ade.domain.AnalysisReader
import com.ade.domain.Project
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectNotFoundException
import com.ade.domain.RecordAccess
import com.ade.domain.Viewer
import com.ade.domain.WorkspaceId
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 분석의 목록 조회. 프로젝트로 거르면 볼 수 있는 프로젝트여야 한다. ade.mode=local에는 프로젝트가 없어 늘 없는 것과 같다.
@Service
class GetAnalysisBoard(
    private val recordAccess: RecordAccess,
    private val projectAccess: ProjectAccess,
    private val analysisReader: AnalysisReader,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer?, filter: AnalysisFilter): AnalysisBoard {
        val workspaceId: WorkspaceId? = recordAccess.scopeOf(viewer)
        val project: Project? = filter.projectId?.let { projectAccess.get(viewer ?: throw ProjectNotFoundException(), it) }
        return analysisReader.readBoard(workspaceId, filter, project)
    }
}
