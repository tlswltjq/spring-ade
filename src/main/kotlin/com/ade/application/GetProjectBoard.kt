package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectSummary
import com.ade.domain.ProjectWorkReader
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 볼 수 있는 프로젝트와 저마다 맡긴 일의 수를 조회.
@Service
@ConditionalOnAppMode
class GetProjectBoard(
    private val projectAccess: ProjectAccess,
    private val projectWorkReader: ProjectWorkReader,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer): List<ProjectSummary> = projectWorkReader.summarize(projectAccess.findAll(viewer))
}
