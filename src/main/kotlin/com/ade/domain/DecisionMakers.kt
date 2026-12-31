package com.ade.domain

import com.ade.storage.ProjectRepository
import org.springframework.stereotype.Component

// 밖에서 연 PR을 병합할지 정하는 최종 결정권자. PR에서 이름을 불러 묻고, GitHub에서는 이 사람의 답만 받는다(Inquiry.decider).
@Component
class DecisionMakers(
    private val projectRepository: ProjectRepository,
    private val requestPolicy: RequestPolicy,
) {
    // GitHub의 이름. 규칙에 정해 두었으면 그 사람이고, 아니면 저장소의 주인이다.
    // 주인이 이 프로젝트를 쓰는 사람이 아니면(예: 조직의 저장소) 불러도 답할 수 없을 수 있어, ADE를 운영하는 사람을 부른다.
    fun find(id: ProjectId, repository: RepositoryRef, policy: AutoMergePolicy): String = policy.decisionMaker ?: findDefault(id, repository)

    // PR에서 부르는 결정권자. 판정만 하면 부르지 않는다. 그때는 운영자의 말만 따른다.
    fun findCalled(id: ProjectId, repository: RepositoryRef, policy: AutoMergePolicy): String? = if (policy.modeOutsideGoal == ReviewMode.MERGE) find(id, repository, policy) else null

    // 사람이 정할 것을 PR에 쓴 말로 정할 수 있는 사람인지. ADE를 운영하는 사람과, 부르는 결정권자다.
    fun mayDecide(author: IssueAuthor, called: String?): Boolean = requestPolicy.accepts(author) || (author.trusted && author.login.equals(called, ignoreCase = true))

    // 규칙에 정하지 않았을 때의 사람.
    fun findDefault(id: ProjectId, repository: RepositoryRef): String {
        val owner: String = repository.name.substringBefore('/')
        val members: List<String> = projectRepository.findMembers(id)
        return members.find { it.equals(owner, ignoreCase = true) } ?: members.firstOrNull() ?: owner
    }

    // 이 프로젝트를 쓰는 사람인지. 아니면 PR에서 일을 시킬 수 없다(RequestPolicy). 규칙에 다른 사람을 정해 두었으면 그럴 수 있다.
    fun isMember(id: ProjectId, login: String): Boolean = projectRepository.findMembers(id).any { it.equals(login, ignoreCase = true) }
}
