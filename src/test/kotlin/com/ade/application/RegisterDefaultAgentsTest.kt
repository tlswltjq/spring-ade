package com.ade.application

import com.ade.AdeConfiguration
import com.ade.AdeProperties
import com.ade.ProjectAppTest
import com.ade.domain.AdeMode
import com.ade.domain.AgentRegistrar
import com.ade.domain.AgentReader
import com.ade.domain.AgentResources
import com.ade.domain.DefaultAgentRegistrar
import com.ade.domain.DefaultAgents
import com.ade.domain.ModelPrices
import com.ade.domain.RegisteredAgent
import com.ade.domain.ResourceType
import com.ade.storage.AgentRepository
import com.ade.testAgent
import com.ade.testResource
import java.time.Clock
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate

// 서버를 시작할 때 없는 기본 에이전트를 등록한다.
class RegisterDefaultAgentsTest(
    @param:Autowired private val agentRepository: AgentRepository,
    @param:Autowired private val agentReader: AgentReader,
    @param:Autowired private val modelPrices: ModelPrices,
    @param:Autowired private val registerDefaultAgents: RegisterDefaultAgents,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
) : ProjectAppTest() {
    // 다른 테스트가 등록한 것과 겹치지 않는 이름.
    private val task = "t-${UUID.randomUUID()}"
    private val analyst = "a-${UUID.randomUUID()}"

    // 같은 DB를 쓰는 다른 테스트의 에이전트 목록에 나오지 않게 한다.
    @AfterEach
    fun clean() {
        for (table: String in listOf("agent_version where agent_name", "agent where name")) jdbcClient.sql("delete from $table in (?, ?)").params(task, analyst).update()
    }

    @Test
    @DisplayName("없으면 자원에 맞는 실행기로 등록하고, 이미 있으면 건드리지 않는다")
    fun registersOnce() {
        assertEquals("[$task, $analyst] []", register(ResourceType.CLAUDE_SUBSCRIPTION, ResourceType.ANTHROPIC_API_KEY))
        assertEquals("CLAUDE_CLI claude-sonnet-5-6 AUTOMATIC 60 5", describe(task))
        assertEquals("SPRING_AI claude-sonnet-5-6 AUTOMATIC 15 1", describe(analyst))

        assertEquals("[] []", register(ResourceType.OPENAI_API_KEY))
        assertEquals(1, agentRepository.findVersions(task).size)
    }

    @Test
    @DisplayName("OpenAI의 key만 있으면 Codex로 등록하고, 맞는 자원이 없거나 쓸 수 없는 이름이면 알리기만 한다")
    fun fitsResources() {
        assertEquals("[$task] [$analyst]", register(ResourceType.OPENAI_API_KEY))
        assertEquals("CODEX_CLI gpt-6.2-sol AUTOMATIC 60 5", describe(task))
        assertEquals("[] [Not A Name]", register(ResourceType.CLAUDE_SUBSCRIPTION, defaults = DefaultAgents("Not A Name", null)))
        assertEquals("[] [other]", register(defaults = DefaultAgents("other", null)))
    }

    @Test
    @DisplayName("app 모드에서는 기본 에이전트의 이름을 적지 않아도 되고, 분석은 Anthropic의 key가 있을 때만 이름이 있다")
    fun namesDefaults() {
        fun names(mode: AdeMode, type: ResourceType, named: String? = null): String =
            AdeConfiguration().defaultAgents(AdeProperties(mode = mode, defaultAgent = named, resources = listOf(AdeProperties.Resource("one", type, "secret")))).let { "${it.taskFor("octo/any")} ${it.analysis}" }

        assertEquals("basic null", names(AdeMode.APP, ResourceType.CLAUDE_SUBSCRIPTION))
        assertEquals("mine basic-analyst", names(AdeMode.APP, ResourceType.ANTHROPIC_API_KEY, "mine"))
        assertEquals("null null", names(AdeMode.LOCAL, ResourceType.ANTHROPIC_API_KEY))
    }

    @Test
    @DisplayName("서버가 만든 읽기만 하는 에이전트에 새로 더한 도구를 준다. 사람이 도구를 고쳤으면 그대로 두고, 나머지 값은 바꾸지 않는다")
    fun addsMissingTools() {
        val first: List<String> = listOf("Read", "Bash(git diff *)", "Bash(git log *)", "Bash(git show *)", "Bash(ls *)", "Bash(grep *)")
        try {
            registerAgent.execute(testAgent(name = "merge-reviewer", model = "m1", resource = "claude-main", allowedTools = first, role = "사람이 고친 역할"))
            registerAgent.execute(testAgent(name = "goal-planner", resource = "claude-main", allowedTools = first - "Bash(ls *)"))
            repeat(2) { registerDefaultAgents.execute() }

            val reviewer: RegisteredAgent = checkNotNull(agentRepository.findLatest("merge-reviewer"))
            assertEquals("2 m1 사람이 고친 역할", "${reviewer.version} ${reviewer.profile.model} ${reviewer.profile.role}")
            assertEquals(first + listOf("Bash(git ls-files *)", "Bash(git status *)", "Bash(git blame *)"), reviewer.profile.allowedTools)
            assertFalse(reviewer.profile.canChangeCode)
            assertEquals(1, agentRepository.findVersions("goal-planner").size)

            // 준 도구를 사람이 다시 뺐다.
            registerAgent.execute(testAgent(name = "merge-reviewer", resource = "claude-main", allowedTools = first))
            registerDefaultAgents.execute()
            assertEquals(3, agentRepository.findVersions("merge-reviewer").size)
        } finally {
            for (table: String in listOf("agent_version where agent_name", "agent where name")) jdbcClient.sql("delete from $table in ('merge-reviewer', 'goal-planner')").update()
        }
    }

    private fun register(vararg types: ResourceType, defaults: DefaultAgents = DefaultAgents(task, analyst)): String {
        val resources = AgentResources(types.map { testResource(it, it.name) })
        val registrar = AgentRegistrar(agentRepository, agentReader, resources, modelPrices, transactionTemplate, Clock.systemUTC())
        return DefaultAgentRegistrar(agentRepository, registrar, defaults).registerMissing().let { result -> "${result.registered.map { it.profile.name }} ${result.failed}" }
    }

    private fun describe(name: String): String = with(checkNotNull(agentRepository.findLatest(name)).profile) { "$executor $model ${selection.mode} ${timeLimit.toMinutes()} ${budgetUsd.toInt()}" }
}
