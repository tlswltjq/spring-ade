package com.ade.domain

import com.ade.ConditionalOnAppMode
import org.springframework.stereotype.Component

// Goal을 나누는, 읽기만 하는 에이전트를 마련한다.
@Component
@ConditionalOnAppMode
class GoalPlannerRegistrar(
    private val readOnlyAgentRegistrar: ReadOnlyAgentRegistrar,
) {
    // 에이전트의 이름. 없으면 프로젝트의 작업 에이전트를 본떠 만든다. 만들 수 없으면 까닭을 담은 예외를 던진다.
    // 본뜰 에이전트가 없으면 SettingsRejectedException, 그 자원으로 등록할 수 없으면 AgentRejectedException이다.
    fun prepare(project: Project): String = readOnlyAgentRegistrar.prepare(PLANNER, ROLE, readOnlyAgentRegistrar.findAuthor(project))

    companion object {
        const val PLANNER = "goal-planner"
        private const val ROLE = "사람의 지시를 PR 하나로 끝낼 이슈로 나누고, 끝났는지 지금의 코드로 확인한다. 다른 AI가 했다고 한 말을 믿지 않고 코드를 직접 읽는다. 코드를 고치지 않는다."
    }
}
