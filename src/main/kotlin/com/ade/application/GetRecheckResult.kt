package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.RecheckId
import com.ade.domain.RecheckReader
import com.ade.domain.RecheckResult
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 권한을 다시 확인해서 같은 설치의 프로젝트가 어떻게 바뀌었는지 조회.
@Service
@ConditionalOnAppMode
class GetRecheckResult(
    private val projectAccess: ProjectAccess,
    private val recheckReader: RecheckReader,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, id: RecheckId): RecheckResult = recheckReader.readResult(projectAccess.get(viewer, projectId), id)
}
