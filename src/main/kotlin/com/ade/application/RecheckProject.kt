package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectRechecker
import com.ade.domain.RecheckId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 막힌 프로젝트의 권한을 GitHub에서 다시 확인한다. 되찾았으면 멈춘 상태가 된다. 무엇이 바뀌었는지는 GetRecheckResult로 읽는다.
@Service
@ConditionalOnAppMode
class RecheckProject(
    private val projectAccess: ProjectAccess,
    private val projectRechecker: ProjectRechecker,
) {
    fun execute(viewer: Viewer, projectId: ProjectId): RecheckId = projectRechecker.recheck(viewer, projectAccess.get(viewer, projectId))
}
