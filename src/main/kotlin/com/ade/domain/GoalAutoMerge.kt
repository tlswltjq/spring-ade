package com.ade.domain

import com.ade.ConditionalOnAppMode
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// Goal을 시작할 때 그 프로젝트의 자동 병합을 마련한다.
@Component
@ConditionalOnAppMode
class GoalAutoMerge(
    private val autoMergeWriter: AutoMergeWriter,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 한 번도 저장하지 않았으면 Goal의 PR만 병합하도록 켠다. 사람이 끄거나 서버가 멈춘 것은 그대로 둔다. Goal의 PR을 서버가 병합할지 돌려준다.
    // 트랜잭션 밖에서 부른다. 병합을 시키는 쪽은 AutoMergeLock을 잡은 채로 프로젝트와 Goal을 잠근다. 그것을 잠근 채로 AutoMergeLock을 기다리면 서로를 기다린다.
    fun prepare(viewer: Viewer, project: Project): Boolean = try {
        autoMergeWriter.turnOnForGoals(viewer, project).enabled
    } catch (e: SettingsRejectedException) {
        withoutReviewer(project, e.reason)
    } catch (e: AgentRejectedException) {
        withoutReviewer(project, e.rejection.name)
    }

    // 리뷰를 맡을 에이전트를 만들 수 없다. Goal은 할 수 있고, PR은 사람이 병합한다.
    private fun withoutReviewer(project: Project, reason: String): Boolean {
        log.info("Goal의 PR을 스스로 병합하지 않는다: project={}, {}", project.id.value, reason)
        return false
    }
}
