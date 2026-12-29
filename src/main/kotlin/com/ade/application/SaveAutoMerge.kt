package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.AutoMergePolicy
import com.ade.domain.AutoMergeWriter
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트의 자동 병합 규칙을 저장. 이미 연 PR도 바로 새 규칙을 따른다.
@Service
@ConditionalOnAppMode
class SaveAutoMerge(
    private val projectAccess: ProjectAccess,
    private val autoMergeWriter: AutoMergeWriter,
) {
    // policy의 version은 화면을 열 때의 것이다. 병합할 PR이나 범위를 정하지 않은 요청이면 keepsGoalOnly와 keepsScope로 지금의 값을 지킨다.
    fun execute(viewer: Viewer, projectId: ProjectId, policy: AutoMergePolicy, keepsGoalOnly: Boolean = false, keepsScope: Boolean = false): AutoMergePolicy =
        autoMergeWriter.write(viewer, projectAccess.get(viewer, projectId), policy, keepsGoalOnly, keepsScope)
}
