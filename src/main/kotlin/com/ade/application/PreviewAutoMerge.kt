package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.AutoMergeForecast
import com.ade.domain.AutoMergePreviewer
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: '판정하고 병합'으로 바꾸면 지금 열린 PR이 어떻게 될지 조회. GitHub를 읽기만 하고 아무것도 바꾸지 않는다.
@Service
@ConditionalOnAppMode
class PreviewAutoMerge(
    private val projectAccess: ProjectAccess,
    private val autoMergePreviewer: AutoMergePreviewer,
) {
    fun execute(viewer: Viewer, projectId: ProjectId): List<AutoMergeForecast> = autoMergePreviewer.preview(projectAccess.get(viewer, projectId))
}
