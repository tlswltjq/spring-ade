package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSettings
import com.ade.domain.ProjectSettingsWriter
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 프로젝트의 새 설정을 저장. 활성화하기 전까지 일은 전의 설정을 따른다.
@Service
@ConditionalOnAppMode
class SaveProjectSettings(
    private val projectAccess: ProjectAccess,
    private val projectSettingsWriter: ProjectSettingsWriter,
) {
    fun execute(viewer: Viewer, projectId: ProjectId, settings: ProjectSettings, expectedVersion: Int): ProjectRevision =
        projectSettingsWriter.write(viewer, projectAccess.get(viewer, projectId), settings, expectedVersion)
}
