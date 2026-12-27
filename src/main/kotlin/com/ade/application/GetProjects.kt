package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.Project
import com.ade.domain.ProjectAccess
import com.ade.domain.Viewer
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 볼 수 있는 프로젝트를 보관한 것까지 등록한 차례로 조회. 맡긴 일의 수가 함께 필요하면 GetProjectBoard를 쓴다.
@Service
@ConditionalOnAppMode
class GetProjects(
    private val projectAccess: ProjectAccess,
) {
    @Transactional(readOnly = true)
    fun execute(viewer: Viewer): List<Project> = projectAccess.findAll(viewer)
}
