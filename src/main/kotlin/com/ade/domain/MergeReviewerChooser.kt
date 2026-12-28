package com.ade.domain

import com.ade.ConditionalOnAppMode
import org.springframework.stereotype.Component

// 병합 전 리뷰를 맡을 에이전트를 정한다. 규칙에서 고르지 않았으면 코드를 쓰는 에이전트를 본뜬 것을 쓴다.
// 켤 때(AutoMergeWriter)와, 켜질지 미리 말할 때(GoalReader)가 같은 판정을 쓴다.
@Component
@ConditionalOnAppMode
class MergeReviewerChooser(
    private val agentReader: AgentReader,
    private val readOnlyAgentRegistrar: ReadOnlyAgentRegistrar,
) {
    // 리뷰를 맡길 수 없는 이유. 맡길 수 있으면 null이다. 읽기만 한다.
    fun findProblem(project: Project, policy: AutoMergePolicy): String? {
        val author: String? = readOnlyAgentRegistrar.findAuthor(project)
        val reviewer: String = policy.reviewer ?: REVIEWER
        return when {
            reviewer == author -> "코드를 쓰는 에이전트($author)와 다른 에이전트를 고릅니다. 같은 에이전트는 자기가 쓴 것을 리뷰하지 않습니다."
            agentReader.findForTask(reviewer) != null -> null
            policy.reviewer == null -> readOnlyAgentRegistrar.findProblem(REVIEWER, author)?.let { "$it 리뷰할 에이전트를 직접 골라도 됩니다." }
            else -> "검토자($reviewer)가 등록되어 있지 않거나 작업을 맡지 않는 에이전트입니다."
        }
    }

    // 고르지 않았고 아직 없으면 등록한다. 맡길 수 없으면 SettingsRejectedException, 등록이 거절되면 AgentRejectedException이다.
    fun choose(project: Project, policy: AutoMergePolicy): AutoMergePolicy {
        findProblem(project, policy)?.let { throw SettingsRejectedException(it) }
        return policy.copy(reviewer = policy.reviewer ?: readOnlyAgentRegistrar.prepare(REVIEWER, REVIEWER_ROLE, readOnlyAgentRegistrar.findAuthor(project)))
    }

    companion object {
        const val REVIEWER = "merge-reviewer"
        private const val REVIEWER_ROLE = "다른 AI가 쓴 코드를 병합하기 전에 리뷰한다. 코드를 고치지 않는다."
    }
}
