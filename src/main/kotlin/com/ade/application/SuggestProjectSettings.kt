package com.ade.application

import com.ade.ConditionalOnAppMode
import com.ade.domain.ProjectAccess
import com.ade.domain.ProjectId
import com.ade.domain.SettingsSuggester
import com.ade.domain.SettingsSuggestion
import com.ade.domain.Viewer
import org.springframework.stereotype.Service

// 기능: 저장소의 빌드 파일을 읽어 설정을 제안. 명령은 실행하지 않는다.
@Service
@ConditionalOnAppMode
class SuggestProjectSettings(
    private val projectAccess: ProjectAccess,
    private val settingsSuggester: SettingsSuggester,
) {
    // branch가 없으면 저장한 설정의 기준 branch, 그것도 없으면 저장소의 기본 branch를 읽는다.
    fun execute(viewer: Viewer, projectId: ProjectId, branch: String?): SettingsSuggestion = settingsSuggester.suggest(projectAccess.get(viewer, projectId), branch?.trim()?.ifEmpty { null })
}
