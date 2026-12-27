package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.SettingsSuggester
import com.ade.domain.SettingsSuggestion
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 저장소의 기본 branch와 빌드 파일을 읽어 설정을 제안. 명령은 실행하지 않는다.
@Service
@ConditionalOnAppMode
class SuggestProjectSettings(
    private val projectAccess: ProjectAccess,
    private val settingsSuggester: SettingsSuggester,
) {
    fun execute(viewer: Viewer, projectId: ProjectId): SettingsSuggestion = settingsSuggester.suggest(projectAccess.get(viewer, projectId))
}
