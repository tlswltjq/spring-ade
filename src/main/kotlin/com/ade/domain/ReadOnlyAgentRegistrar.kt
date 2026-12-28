package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.ProjectRepository
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 사람이 에이전트를 하나 더 만들지 않아도 되게, 코드를 쓰는 에이전트를 본떠 읽기만 하는 것을 등록한다. 모델, 자원, 상한이 같다.
@Component
@ConditionalOnAppMode
class ReadOnlyAgentRegistrar(
    private val projectRepository: ProjectRepository,
    private val agentReader: AgentReader,
    private val agentRegistrar: AgentRegistrar,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 그 프로젝트의 코드를 쓰는 에이전트의 이름. 정하지 않았으면 null이다.
    fun findAuthor(project: Project): String? =
        project.activeRevisionId?.let { projectRepository.findRevision(it) }?.settings?.agent ?: agentReader.defaults.taskFor(project.repository.name)

    // 이미 있으면 사람이 고쳤을 수 있어 그대로 쓴다. 본뜰 에이전트가 없거나 이름을 다른 에이전트가 쓰면 SettingsRejectedException, 그 자원으로 등록할 수 없으면 AgentRejectedException이다.
    fun prepare(name: String, role: String, author: String?): String {
        if (agentReader.findForTask(name) != null) return name
        findProblem(name, author)?.let { throw SettingsRejectedException(it) }
        val profile: AgentProfile = checkNotNull(findModel(author)).profile
        // 이어 맡을 에이전트를 두면 코드를 고칠 수 있는 것이 맡을 수 있다.
        return agentRegistrar.register(profile.copy(name = name, role = role, allowedTools = TOOLS, fallback = null)).profile.name
    }

    // 등록할 수 없는 이유. 등록할 수 있으면 null이다. 읽기만 한다.
    fun findProblem(name: String, author: String?): String? = when {
        findModel(author) == null -> "코드를 쓰는 에이전트를 먼저 등록합니다."
        agentReader.findForTask(name) == null && agentReader.readAll().any { it.profile.name == name } -> "분석용 에이전트가 $name 이름을 쓰고 있어, 같은 이름으로 새로 등록할 수 없습니다."
        else -> null
    }

    private fun findModel(author: String?): RegisteredAgent? = author?.let { agentReader.findForTask(it) }

    // 앞의 버전이 만든 것에 그 뒤에 더한 도구를 준다. 서버를 켤 때 한 번 부른다. 사람이 도구를 고쳤으면 그대로 둔다. 새 버전으로 올린 것을 돌려준다.
    fun addMissingTools(): List<RegisteredAgent> = listOf(MergeReviewerChooser.REVIEWER, GoalPlannerRegistrar.PLANNER).mapNotNull { name ->
        val agent: RegisteredAgent = agentReader.findForTask(name)?.takeIf { it.profile.allowedTools == FIRST_TOOLS && !hadNewTools(name) } ?: return@mapNotNull null
        try {
            agentRegistrar.register(agent.profile.copy(allowedTools = TOOLS), expectedVersion = agent.version)
        } catch (e: AgentRejectedException) {
            // 자원을 설정에서 뺐거나 그사이 사람이 고쳤다. 지금의 도구로도 일은 한다.
            log.warn("읽기만 하는 에이전트에 도구를 더하지 못했다: {}, {}", name, e.message)
            null
        }
    }

    // 준 것을 사람이 다시 뺐으면 또 주지 않는다.
    private fun hadNewTools(name: String): Boolean = agentReader.readVersions(name).any { it.profile.allowedTools.containsAll(TOOLS) }

    companion object {
        // 처음에 주던 것.
        private val FIRST_TOOLS: List<String> = listOf("Read", "Bash(git diff *)", "Bash(git log *)", "Bash(git show *)", "Bash(ls *)", "Bash(grep *)")

        // Claude Code와 Codex가 모두 알아듣는 것. Claude Code는 읽기만 하는 git 명령을 스스로 허용하지만, container처럼 .git이 작업 공간 밖을 가리키면 그러지 않아 적어야 한다.
        // 다른 명령을 부르거나 파일을 고치는 option이 있는 것(git grep, find, rg)은 넣지 않는다.
        private val TOOLS: List<String> = FIRST_TOOLS + listOf("Bash(git ls-files *)", "Bash(git status *)", "Bash(git blame *)")
    }
}
