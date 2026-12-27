package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.AutoMergePolicy
import com.ade.domain.AutoMergeWriter
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트의 자동 병합을 끈다. 끝난 뒤에는 하나도 병합하지 않는다. seen이면 서버가 멈춘 이유를 보았고 꺼 두기로 한 것이다.
@Service
@ConditionalOnAppMode
class TurnOffAutoMerge(
    private val projectAccess: ProjectAccess,
    private val autoMergeWriter: AutoMergeWriter,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, seen: Boolean = false): AutoMergePolicy = autoMergeWriter.turnOff(viewer, projectAccess.get(viewer, projectId), seen)
}
