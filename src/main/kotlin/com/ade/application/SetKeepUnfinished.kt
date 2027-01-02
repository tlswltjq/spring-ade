package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.UnfinishedDesk
import com.ade.domain.UserToken
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트의 미완성 변경분 보관을 켜거나 끈다.
@Service
@ConditionalOnAppMode
class SetKeepUnfinished(
    private val projectAccess: ProjectAccess,
    private val unfinishedDesk: UnfinishedDesk,
) {
    fun execute(viewer: Viewer, token: UserToken, projectId: ProjectId, kept: Boolean) =
        unfinishedDesk.setKept(viewer, token, projectAccess.get(viewer, projectId), kept)
}
