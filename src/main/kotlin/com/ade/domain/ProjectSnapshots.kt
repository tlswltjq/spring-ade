package com.ade.domain

import com.ade.ConditionalOnAppMode
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component

// 프로젝트의 저장소에서 branch의 최신 commit을 읽는다. 사람이 화면에서 기다리므로, 실패하면 다시 하지 않고 이유를 알린다.
@Component
@ConditionalOnAppMode
class ProjectSnapshots(
    // worker를 끈 서버에는 없다.
    private val repositorySnapshots: ObjectProvider<RepositorySnapshots>,
) {
    // branch가 없으면 SettingsRejectedException, GitHub에 닿지 않으면 GitHubUnavailableException이다.
    fun take(repository: TargetRepository): RepositorySnapshot {
        try {
            return reader().take(repository)
        } catch (e: GitHubUnavailableException) {
            throw e
        } catch (e: TaskPreparationException) {
            throw SettingsRejectedException("저장소에서 기준 branch를 받지 못했습니다. branch의 이름과 App의 권한을 확인해 주세요.").apply { initCause(e) }
        }
    }

    fun reader(): RepositorySnapshots = repositorySnapshots.ifAvailable ?: throw WorkerDisabledException()
}
