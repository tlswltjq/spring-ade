package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.ProjectRepository
import org.springframework.stereotype.Component

// 사람이 에이전트를 하나 더 만들지 않아도 되게, 코드를 쓰는 에이전트를 본떠 읽기만 하는 것을 등록한다. 모델, 자원, 상한이 같다.
@Component
@ConditionalOnAppMode
class ReadOnlyAgentRegistrar(
    private val projectRepository: ProjectRepository,
    private val agentReader: AgentReader,
    private val agentRegistrar: AgentRegistrar,
) {
    // 그 프로젝트의 코드를 쓰는 에이전트의 이름. 정하지 않았으면 null이다.
    fun findAuthor(project: Project): String? =
        project.activeRevisionId?.let { projectRepository.findRevision(it) }?.settings?.agent ?: agentReader.defaults.taskFor(project.repository.name)

    // 이미 있으면 사람이 고쳤을 수 있어 그대로 쓴다. 본뜰 에이전트가 없으면 SettingsRejectedException이다.
    fun prepare(name: String, role: String, author: String?): String {
        if (agentReader.findForTask(name) != null) return name
        val profile: AgentProfile = author?.let { agentReader.findForTask(it) }?.profile ?: throw SettingsRejectedException("코드를 쓰는 에이전트를 먼저 등록합니다.")
        // 이어 맡을 에이전트를 두면 코드를 고칠 수 있는 것이 맡을 수 있다.
        return agentRegistrar.register(profile.copy(name = name, role = role, allowedTools = TOOLS, fallback = null)).profile.name
    }

    companion object {
        // Claude Code와 Codex가 모두 알아듣는 것.
        private val TOOLS: List<String> = listOf("Read", "Bash(git diff *)", "Bash(git log *)", "Bash(git show *)", "Bash(ls *)", "Bash(grep *)")
    }
}
